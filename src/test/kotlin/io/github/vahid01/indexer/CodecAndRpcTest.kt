package io.github.vahid01.indexer

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.sun.net.httpserver.HttpServer
import java.math.BigInteger
import java.net.InetSocketAddress
import java.net.http.HttpClient
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class CodecTest {
    private val topic = Erc20.TRANSFER_TOPIC

    // A real USDT transfer log shape: two indexed addresses, a 32-byte value.
    private val log = RawLog(
        address = "0xdac17f958d2ee523a2206206994597c13d831ec7",
        topics = listOf(
            topic,
            "0x00000000000000000000000028c6c06298d514db089934071355e5743bf21d60",
            "0x000000000000000000000000a9d1e08c7793af67e9d92fe308d5697fb81d3e43",
        ),
        data = "0x000000000000000000000000000000000000000000000000000000003b9aca00",
        blockNumber = 19_000_000,
        blockHash = "0x" + "11".repeat(32),
        transactionHash = "0x" + "22".repeat(32),
        logIndex = 7,
    )

    @Test
    fun `decodes an ERC-20 transfer`() {
        val transfer = Erc20.decodeTransfer(log)!!
        assertEquals("0x28c6c06298d514db089934071355e5743bf21d60", transfer.from)
        assertEquals("0xa9d1e08c7793af67e9d92fe308d5697fb81d3e43", transfer.to)
        assertEquals(BigInteger.valueOf(1_000_000_000), transfer.value)
        assertEquals("1000", Erc20.format(transfer.value, 6))
    }

    @Test
    fun `decodes the largest possible amount`() {
        val max = log.copy(data = "0x" + "f".repeat(64))
        assertEquals(BigInteger.TWO.pow(256) - BigInteger.ONE, Erc20.decodeTransfer(max)!!.value)
    }

    @Test
    fun `rejects logs that are not ERC-20 transfers`() {
        assertNull(Erc20.decodeTransfer(log.copy(topics = log.topics + log.topics[1]))) // ERC-721
        assertNull(Erc20.decodeTransfer(log.copy(topics = log.topics.take(2))))
        assertNull(Erc20.decodeTransfer(log.copy(topics = listOf("0x" + "00".repeat(32)) + log.topics.drop(1))))
        assertNull(Erc20.decodeTransfer(log.copy(data = "0x")))
        assertNull(Erc20.decodeTransfer(log.copy(topics = listOf(topic, "0x01" + log.topics[1].substring(4), log.topics[2]))))
    }

    @Test
    fun `formats amounts without losing digits`() {
        assertEquals("0", Erc20.format(BigInteger.ZERO, 18))
        assertEquals("0.000000000000000001", Erc20.format(BigInteger.ONE, 18))
        assertEquals("1.5", Erc20.format(BigInteger("1500000000000000000"), 18))
        assertEquals("123456789012345678901234567890.000001", Erc20.format(BigInteger("123456789012345678901234567890000001"), 6))
        assertEquals("42", Erc20.format(BigInteger.valueOf(42), 0))
    }

    @Test
    fun `decodes symbols returned as string and as bytes32`() {
        val asString = "0x" + "20".padStart(64, '0') + "4".padStart(64, '0') + "55534454".padEnd(64, '0')
        assertEquals("USDT", Erc20.decodeSymbol(asString))
        assertEquals("MKR", Erc20.decodeSymbol("0x" + "4d4b52".padEnd(64, '0')))
        assertNull(Erc20.decodeSymbol("0x"))
        // An offset that points outside the data must not crash.
        assertNull(Erc20.decodeSymbol("0x" + "f".repeat(64) + "0".repeat(64)))
        assertEquals(6, Erc20.decodeDecimals("0x" + "6".padStart(64, '0')))
        assertNull(Erc20.decodeDecimals("0x"))
    }

    @Test
    fun `hex helpers round-trip`() {
        assertEquals(26_588_130L, Hex.toLong("0x195b3e2"))
        assertEquals("0x195b3e2", Hex.fromLong(26_588_130L))
        assertEquals("0x00ff10", Hex.fromBytes(Hex.toBytes("0x00FF10")))
        assertEquals("0xdac17f958d2ee523a2206206994597c13d831ec7", Hex.address("0xdAC17F958D2ee523a2206206994597C13D831ec7"))
        assertFailsWith<IllegalArgumentException> { Hex.address("0x1234") }
    }

    @Test
    fun `amounts sort numerically in the database`() {
        val directory = Files.createTempDirectory("evm-indexer-sort")
        try {
            Store(directory.resolve("sort.db").toString()).use { store ->
                store.initialize(1, "t")
                val values = listOf(
                    BigInteger.TEN,
                    BigInteger.TWO.pow(255),
                    BigInteger.valueOf(9),
                    BigInteger.TWO.pow(64), // larger than any 64-bit integer column could hold
                    BigInteger.ZERO,
                    BigInteger.TWO.pow(256) - BigInteger.ONE,
                )
                val transfers = values.mapIndexed { i, value ->
                    Transfer(1, i, "0xb", "0xt$i", "token", "0xa", "0xb", value)
                }
                store.commit(1, transfers, emptyList(), 0)
                assertEquals(values.sortedDescending(), store.largestTransfers("token", 10).map { it.value })
                assertEquals(values.toSet(), store.allTransfers().map { it.value }.toSet())
                val flows = store.netFlows("token")
                assertEquals(BigInteger.ZERO, flows.values.fold(BigInteger.ZERO, BigInteger::add))
            }
        } finally {
            Files.walk(directory).sorted(Comparator.reverseOrder()).forEach { runCatching { Files.delete(it) } }
        }
    }
}

/** [HttpEthRpc] against a local HTTP server that answers the way real nodes do. */
class HttpEthRpcTest {
    private val json = ObjectMapper()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val received = ArrayList<JsonNode>()

    /** Decides the reply to each HTTP request: status code and body. */
    private var reply: (request: JsonNode, requestNumber: Int) -> Pair<Int, String> = { _, _ -> 200 to "{}" }

    init {
        server.createContext("/") { exchange ->
            val request = json.readTree(exchange.requestBody.readAllBytes())
            val (status, body) = synchronized(received) {
                received.add(request)
                reply(request, received.size)
            }
            val bytes = body.toByteArray()
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
    }

    @AfterTest
    fun stop() = server.stop(0)

    // A plain client: the test server is local, so the environment's proxy must not be used.
    private fun rpc(batchSize: Int = 20) = HttpEthRpc(
        "http://127.0.0.1:${server.address.port}/",
        batchSize = batchSize,
        maxAttempts = 4,
        firstBackoffMillis = 1,
        client = HttpClient.newHttpClient(),
    )

    private fun result(id: Long, value: String) = """{"jsonrpc":"2.0","id":$id,"result":$value}"""

    private fun block(number: Long) =
        """{"number":"${Hex.fromLong(number)}","hash":"0xH$number","parentHash":"0xH${number - 1}","timestamp":"0x10"}"""

    @Test
    fun `reads the block number`() {
        reply = { request, _ -> 200 to result(request["id"].asLong(), "\"0x195b3e2\"") }
        assertEquals(26_588_130L, rpc().blockNumber())
        assertEquals("eth_blockNumber", received.single()["method"].asText())
    }

    @Test
    fun `parses logs and sends the filter the node expects`() {
        reply = { request, _ ->
            200 to result(
                request["id"].asLong(),
                """[{"address":"0xDAC17F958D2ee523a2206206994597C13D831ec7","topics":["0xAA","0xbb","0xcc"],"data":"0x01",
                    "blockNumber":"0x10","blockHash":"0xBEEF","transactionHash":"0xFEED","logIndex":"0x2a","removed":false}]""",
            )
        }
        val logs = rpc().logs(16, 32, listOf("0xdac17f958d2ee523a2206206994597c13d831ec7"), "0xaa")
        assertEquals(
            listOf(RawLog("0xdac17f958d2ee523a2206206994597c13d831ec7", listOf("0xaa", "0xbb", "0xcc"), "0x01", 16, "0xbeef", "0xfeed", 42)),
            logs,
        )
        val filter = received.single()["params"][0]
        assertEquals("0x10", filter["fromBlock"].asText())
        assertEquals("0x20", filter["toBlock"].asText())
        assertEquals("0xaa", filter["topics"][0].asText())
    }

    @Test
    fun `reads logs by block hash and reports a block the node does not know as missing`() {
        reply = { request, _ ->
            val answers = request.map { call ->
                val hash = call["params"][0]["blockHash"].asText()
                if (hash == "0xdead") {
                    """{"jsonrpc":"2.0","id":${call["id"]},"error":{"code":-32000,"message":"unknown block"}}"""
                } else {
                    result(
                        call["id"].asLong(),
                        """[{"address":"0xaa","topics":["0xbb"],"data":"0x","blockNumber":"0x7","blockHash":"$hash",
                            "transactionHash":"0xfe","logIndex":"0x0"}]""",
                    )
                }
            }
            200 to answers.joinToString(",", "[", "]")
        }
        val logs = rpc().logsByBlockHash(listOf("0x01", "0xdead", "0x03"), listOf("0xaa"), "0xbb")
        assertEquals(listOf("0x01", null, "0x03"), logs.map { it?.single()?.blockHash })
        val filter = received.single()[0]["params"][0]
        assertEquals("0x01", filter["blockHash"].asText())
        assertNull(filter["fromBlock"]) // blockHash and a block range must not be combined
    }

    @Test
    fun `matches batch responses by id, whatever order the node returns them in`() {
        reply = { request, _ ->
            val answers = request.map { call ->
                val number = Hex.toLong(call["params"][0].asText())
                result(call["id"].asLong(), if (number == 12L) "null" else block(number))
            }
            200 to answers.reversed().joinToString(",", "[", "]")
        }
        val headers = rpc().headers(listOf(10, 11, 12, 13))
        assertEquals(listOf(10L, 11L, null, 13L), headers.map { it?.number })
        assertEquals(BlockHeader(11, "0xh11", "0xh10", 16), headers[1])
        assertEquals(1, received.size)
    }

    @Test
    fun `shrinks the batch when the node limits batch size`() {
        reply = { request, _ ->
            if (request.isArray && request.size() > 3) {
                200 to request.joinToString(",", "[", "]") {
                    """{"jsonrpc":"2.0","id":${it["id"]},"error":{"code":31,"message":"Batch of more than 3 requests are not allowed on free plan"}}"""
                }
            } else {
                val calls = if (request.isArray) request.toList() else listOf(request)
                val answers = calls.map { result(it["id"].asLong(), block(Hex.toLong(it["params"][0].asText()))) }
                200 to if (request.isArray) answers.joinToString(",", "[", "]") else answers.single()
            }
        }
        val client = rpc(batchSize = 10)
        assertEquals((100L..124L).toList(), client.headers((100L..124L).toList()).map { it!!.number })
        // 10 refused, 5 refused, then batches of 2 work; a later call starts at the size that worked.
        val sizes = received.map { if (it.isArray) it.size() else 1 }
        assertEquals(listOf(10, 5), sizes.take(2))
        assertEquals(2, sizes.drop(2).max())
        received.clear()
        client.headers(listOf(1, 2, 3, 4))
        assertEquals(listOf(2, 2), received.map { it.size() })
    }

    @Test
    fun `understands the other ways nodes refuse a large batch`() {
        // Seen on public nodes: an HTTP 503 with an error body, and a single error object
        // (not an array) with status 200.
        val refusals = listOf(
            503 to """{"jsonrpc":"2.0","error":{"code":-32000,"message":"Max messages exceeded (Limit: 5)."}}""",
            200 to """{"jsonrpc":"2.0","error":{"code":-32014,"message":"too many RPC calls in batch request"},"id":null}""",
        )
        for (refusal in refusals) {
            received.clear()
            reply = { request, _ ->
                if (request.isArray && request.size() > 5) {
                    refusal
                } else {
                    val calls = if (request.isArray) request.toList() else listOf(request)
                    val answers = calls.map { result(it["id"].asLong(), block(Hex.toLong(it["params"][0].asText()))) }
                    200 to if (request.isArray) answers.joinToString(",", "[", "]") else answers.single()
                }
            }
            assertEquals((1L..12L).toList(), rpc(batchSize = 12).headers((1L..12L).toList()).map { it!!.number })
            // Each refused size is tried once (no pointless retries), then halved until it fits.
            assertEquals(listOf(12, 6, 3, 3, 3, 3), received.map { if (it.isArray) it.size() else 1 }, refusal.second)
        }
    }

    @Test
    fun `retries when the node is busy and succeeds once it answers`() {
        reply = { request, n ->
            when (n) {
                1 -> 429 to "slow down"
                2 -> 503 to ""
                3 -> 200 to """{"jsonrpc":"2.0","id":${request["id"]},"error":{"code":-32005,"message":"rate limit exceeded, try again"}}"""
                else -> 200 to result(request["id"].asLong(), "\"0x5\"")
            }
        }
        assertEquals(5, rpc().blockNumber())
        assertEquals(4, received.size)
    }

    @Test
    fun `gives up after the configured number of attempts`() {
        reply = { _, _ -> 503 to "" }
        assertFailsWith<java.io.IOException> { rpc().blockNumber() }
        assertEquals(4, received.size)
    }

    @Test
    fun `turns the different wordings of a too-large log query into one exception, without retrying`() {
        val wordings = listOf(
            -32005 to "query returned more than 10000 results",
            -32602 to "eth_getLogs is limited to a 10,000 range",
            -32000 to "block range is too wide",
            -32600 to "exceed maximum block range: 5000",
            -32000 to "Log response size exceeded",
        )
        for ((code, message) in wordings) {
            received.clear()
            reply = { request, _ -> 200 to """{"jsonrpc":"2.0","id":${request["id"]},"error":{"code":$code,"message":"$message"}}""" }
            assertFailsWith<RangeTooLargeException>(message) { rpc().logs(1, 9_999_999, listOf("0xaa"), "0xbb") }
            assertEquals(1, received.size, message)
        }
    }

    @Test
    fun `other node errors are reported as they are, without retrying`() {
        reply = { request, _ -> 200 to """{"jsonrpc":"2.0","id":${request["id"]},"error":{"code":-32601,"message":"method not found"}}""" }
        val error = assertFailsWith<RpcException> { rpc().call("0xaa", "0x313ce567") }
        assertEquals(-32601, error.code)
        assertEquals(1, received.size)
    }
}
