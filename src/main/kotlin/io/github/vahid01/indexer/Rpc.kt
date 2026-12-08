package io.github.vahid01.indexer

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.ObjectNode
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ProxySelector
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/** The node answered with a JSON-RPC error. */
open class RpcException(val code: Int, message: String) : IOException("RPC error $code: $message")

/** The node refused an `eth_getLogs` call because the block range or the result is too big. */
class RangeTooLargeException(code: Int, message: String) : RpcException(code, message)

/** What the indexer needs from an Ethereum node. The tests implement this with a simulated chain. */
interface EthRpc {
    /** Number of the newest block the node knows. */
    fun blockNumber(): Long

    /** Headers of the given blocks, in the same order; null where the node has no such block. */
    fun headers(numbers: List<Long>): List<BlockHeader?>

    /** Logs with [topic0] emitted by any of [addresses] in blocks [fromBlock]..[toBlock], inclusive. */
    fun logs(fromBlock: Long, toBlock: Long, addresses: List<String>, topic0: String): List<RawLog>

    /**
     * The same filter, but for exactly the blocks with these hashes (EIP-234). One list per
     * hash, in order; null where the node does not know a block with that hash.
     */
    fun logsByBlockHash(blockHashes: List<String>, addresses: List<String>, topic0: String): List<List<RawLog>?>

    /** `eth_call` at the latest block; returns the raw hex result. */
    fun call(to: String, data: String): String
}

/**
 * JSON-RPC over HTTP with the JDK's own client.
 *
 * Transient failures (network errors, HTTP 429 and 5xx, rate-limit errors) are retried with
 * exponential back-off. Public nodes limit how many calls one batch may hold, and the limit
 * differs by provider, so the batch size shrinks by itself when a node complains.
 */
class HttpEthRpc(
    private val url: String,
    private var batchSize: Int = 10,
    private val maxAttempts: Int = 6,
    private val firstBackoffMillis: Long = 500,
    /** Shortest pause between two HTTP requests; public nodes cut off clients that hammer them. */
    private val minIntervalMillis: Long = 0,
    private val client: HttpClient = defaultClient(),
) : EthRpc {
    private val json = ObjectMapper()
    private var nextId = 1L
    private var lastRequestAt = 0L

    /** HTTP requests sent so far, including retries. */
    var requests = 0L
        private set

    override fun blockNumber(): Long = Hex.toLong(single("eth_blockNumber", json.createArrayNode()).asText())

    override fun headers(numbers: List<Long>): List<BlockHeader?> {
        val out = ArrayList<BlockHeader?>(numbers.size)
        var at = 0
        while (at < numbers.size) {
            val chunk = numbers.subList(at, minOf(numbers.size, at + batchSize))
            val calls = chunk.map { number ->
                "eth_getBlockByNumber" to json.createArrayNode().add(Hex.fromLong(number)).add(false)
            }
            val results = try {
                batch(calls)
            } catch (e: RpcException) {
                if (chunk.size > 1 && isBatchLimit(e)) {
                    batchSize = maxOf(1, chunk.size / 2)
                    continue
                }
                throw e
            }
            for (node in results) out += if (node.isNull) null else header(node)
            at += chunk.size
        }
        return out
    }

    private fun filter(addresses: List<String>, topic0: String): ObjectNode {
        val filter = json.createObjectNode()
        val addressArray = filter.putArray("address")
        addresses.forEach { addressArray.add(it) }
        filter.putArray("topics").add(topic0)
        return filter
    }

    override fun logs(fromBlock: Long, toBlock: Long, addresses: List<String>, topic0: String): List<RawLog> {
        val filter = filter(addresses, topic0)
        filter.put("fromBlock", Hex.fromLong(fromBlock))
        filter.put("toBlock", Hex.fromLong(toBlock))
        val result = try {
            single("eth_getLogs", json.createArrayNode().add(filter))
        } catch (e: RpcException) {
            if (isRangeLimit(e)) throw RangeTooLargeException(e.code, e.message.orEmpty())
            throw e
        }
        return result.map(::log)
    }

    override fun logsByBlockHash(blockHashes: List<String>, addresses: List<String>, topic0: String): List<List<RawLog>?> {
        val out = ArrayList<List<RawLog>?>(blockHashes.size)
        var at = 0
        while (at < blockHashes.size) {
            val chunk = blockHashes.subList(at, minOf(blockHashes.size, at + batchSize))
            val calls = chunk.map { hash ->
                "eth_getLogs" to json.createArrayNode().add(filter(addresses, topic0).put("blockHash", hash))
            }
            val results = try {
                batch(calls, unknownBlockAsNull = true)
            } catch (e: RpcException) {
                if (chunk.size > 1 && isBatchLimit(e)) {
                    batchSize = maxOf(1, chunk.size / 2)
                    continue
                }
                throw e
            }
            for (node in results) out += if (node.isNull) null else node.map(::log)
            at += chunk.size
        }
        return out
    }

    private fun log(node: JsonNode) = RawLog(
        address = node["address"].asText().lowercase(),
        topics = node["topics"].map { it.asText().lowercase() },
        data = node["data"].asText().lowercase(),
        blockNumber = Hex.toLong(node["blockNumber"].asText()),
        blockHash = node["blockHash"].asText().lowercase(),
        transactionHash = node["transactionHash"].asText().lowercase(),
        logIndex = Hex.toLong(node["logIndex"].asText()).toInt(),
        removed = node["removed"]?.asBoolean() ?: false,
    )

    override fun call(to: String, data: String): String {
        val tx = json.createObjectNode().put("to", to).put("data", data)
        return single("eth_call", json.createArrayNode().add(tx).add("latest")).asText()
    }

    private fun header(node: JsonNode) = BlockHeader(
        number = Hex.toLong(node["number"].asText()),
        hash = node["hash"].asText().lowercase(),
        parentHash = node["parentHash"].asText().lowercase(),
        timestamp = Hex.toLong(node["timestamp"].asText()),
    )

    private fun request(method: String, params: ArrayNode): ObjectNode =
        json.createObjectNode().put("jsonrpc", "2.0").put("id", nextId++).put("method", method).set("params", params)

    private fun single(method: String, params: ArrayNode): JsonNode {
        val request = request(method, params)
        return retrying { resultOf(post(request), request["id"].asLong()) }
    }

    /**
     * Sends several calls in one HTTP request and returns their results in call order.
     * With [unknownBlockAsNull], a call the node rejects because it does not know the block
     * yields a JSON null instead of failing the whole batch.
     */
    private fun batch(calls: List<Pair<String, ArrayNode>>, unknownBlockAsNull: Boolean = false): List<JsonNode> {
        fun one(response: JsonNode, id: Long): JsonNode = try {
            resultOf(response, id)
        } catch (e: RpcException) {
            val unknownBlock = unknownBlockAsNull && !isRateLimit(e) && !isBatchLimit(e) &&
                UNKNOWN_BLOCK_WORDS.containsMatchIn(e.message.orEmpty())
            if (unknownBlock) json.nullNode() else throw e
        }
        val requests = calls.map { request(it.first, it.second) }
        if (requests.size == 1) {
            return retrying { listOf(one(post(requests[0]), requests[0]["id"].asLong())) }
        }
        val body = json.createArrayNode().addAll(requests)
        return retrying {
            val response = post(body)
            if (!response.isArray) {
                // Some nodes answer a refused batch with a single error object.
                resultOf(response, -1)
                throw IOException("expected a batch response")
            }
            // The spec lets a node return batch responses in any order; match them by id.
            val byId = response.associateBy { it["id"]?.asLong() ?: -1 }
            requests.map { request ->
                val id = request["id"].asLong()
                one(byId[id] ?: throw IOException("no response for request $id"), id)
            }
        }
    }

    private fun resultOf(response: JsonNode, id: Long): JsonNode {
        val error = response["error"]
        if (error != null && !error.isNull) {
            throw RpcException(error["code"]?.asInt() ?: 0, error["message"]?.asText() ?: error.toString())
        }
        return response["result"] ?: throw IOException("response $id has neither result nor error")
    }

    private fun post(body: JsonNode): JsonNode {
        val request = HttpRequest.newBuilder(URI.create(url))
            .timeout(Duration.ofSeconds(60))
            .header("content-type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)))
            .build()
        if (minIntervalMillis > 0) {
            val wait = lastRequestAt + minIntervalMillis - System.currentTimeMillis()
            if (wait > 0) Thread.sleep(wait)
            lastRequestAt = System.currentTimeMillis()
        }
        requests++
        val response = try {
            client.send(request, HttpResponse.BodyHandlers.ofString())
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IOException("interrupted", e)
        }
        val status = response.statusCode()
        val busy = status == 429 || status >= 500
        val parsed = try {
            json.readTree(response.body())
        } catch (e: IOException) {
            if (busy) throw TransientException("HTTP $status")
            throw IOException("HTTP $status with a body that is not JSON: ${response.body().take(200)}")
        }
        if (busy) {
            // Some nodes report "too many calls in one batch" with a 5xx status. That is not a
            // reason to wait and retry the same request; let the caller see it and shrink the batch.
            val message = errorMessage(parsed)
            if (message != null && BATCH_WORDS.containsMatchIn(message)) return parsed
            throw TransientException("HTTP $status" + (message?.let { ": $it" } ?: ""))
        }
        if (parsed == null || parsed.isMissingNode) throw IOException("HTTP $status with an empty body")
        return parsed
    }

    private class TransientException(message: String) : IOException(message)

    /** The error text of a response, whether it is one error object or a batch of them. */
    private fun errorMessage(response: JsonNode?): String? {
        val first = if (response != null && response.isArray) response.firstOrNull() else response
        val error = first?.get("error") ?: return null
        return if (error.isObject) error["message"]?.asText() else error.asText()
    }

    private fun <T> retrying(block: () -> T): T {
        var backoff = firstBackoffMillis
        var attempt = 1
        while (true) {
            try {
                return block()
            } catch (e: IOException) {
                // A JSON-RPC error is final unless the node says it is only busy.
                val transient = e !is RpcException || isRateLimit(e)
                if (!transient || attempt >= maxAttempts) throw e
                Thread.sleep(backoff)
                backoff = minOf(backoff * 2, 15_000)
                attempt++
            }
        }
    }

    companion object {
        /**
         * Wording nodes use when a log query is too wide or returns too much. There is no
         * standard error code for it, so the message is all there is to go on.
         */
        private val RANGE_WORDS = Regex(
            "block range|range (is )?too|too (large|wide|many)|more than [0-9]+ results|exceed|limited to|response size|query returned|timeout|timed out",
            RegexOption.IGNORE_CASE,
        )
        private val RATE_LIMIT_WORDS = Regex("rate limit|too many requests|temporar|try again", RegexOption.IGNORE_CASE)

        /** How nodes say they do not have a block with the requested hash. */
        private val UNKNOWN_BLOCK_WORDS =
            Regex("unknown block|not found|could not find|cannot find|no such block|missing", RegexOption.IGNORE_CASE)

        /** Wording nodes use when one HTTP request carries more calls than they allow. */
        private val BATCH_WORDS = Regex("batch|max messages|too many rpc calls", RegexOption.IGNORE_CASE)

        private fun isBatchLimit(e: RpcException): Boolean = BATCH_WORDS.containsMatchIn(e.message.orEmpty())

        private fun isRateLimit(e: RpcException): Boolean = RATE_LIMIT_WORDS.containsMatchIn(e.message.orEmpty())

        private fun isRangeLimit(e: RpcException): Boolean =
            !isRateLimit(e) && RANGE_WORDS.containsMatchIn(e.message.orEmpty())

        /**
         * The JDK client ignores HTTPS_PROXY, which most other tools honour, so read it here.
         * Only plain `http://host:port` proxies are supported.
         */
        fun defaultClient(): HttpClient {
            val builder = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20))
            val proxy = listOf("HTTPS_PROXY", "https_proxy", "HTTP_PROXY", "http_proxy")
                .firstNotNullOfOrNull { System.getenv(it)?.takeIf(String::isNotBlank) }
            if (proxy != null) {
                val uri = runCatching { URI.create(if ("://" in proxy) proxy else "http://$proxy") }.getOrNull()
                if (uri?.host != null && uri.port > 0) {
                    builder.proxy(ProxySelector.of(InetSocketAddress(uri.host, uri.port)))
                }
            }
            return builder.build()
        }
    }
}
