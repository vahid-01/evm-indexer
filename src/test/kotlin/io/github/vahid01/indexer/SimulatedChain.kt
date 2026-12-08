package io.github.vahid01.indexer

import java.io.IOException
import java.math.BigInteger
import java.security.MessageDigest
import java.util.SplittableRandom

/**
 * An in-memory chain that speaks [EthRpc], so the indexer can be tested against forks, node
 * limits and failures that a real node produces only rarely and never on request.
 *
 * The chain itself is the source of truth: [canonicalTransfers] is what a correct indexer must
 * end up with, whatever happened on the way.
 */
class SimulatedChain(seed: Long = 1, private val tokens: List<String> = listOf(TOKEN)) : EthRpc {
    private class Block(val header: BlockHeader, val logs: List<RawLog>)

    private val random = SplittableRandom(seed)
    private val blocks = ArrayList<Block>()
    private var salt = 0

    /** `eth_getLogs` fails when a query would return more than this many logs. */
    var maxLogsPerQuery = Int.MAX_VALUE

    /** `eth_getLogs` fails when a query spans more than this many blocks. */
    var maxBlocksPerQuery = Int.MAX_VALUE

    /** The next this-many calls of any kind fail with a network error. */
    var failNextCalls = 0

    /** Runs once, just before the next logs-by-hash request is answered: a reorg mid-step. */
    var beforeNextLogsByHash: (() -> Unit)? = null

    /** Runs once, just before the answer to the Nth header request from now (1 = the next one). */
    var beforeHeaderRequest: Pair<Int, () -> Unit>? = null

    /**
     * Real nodes often keep serving a block by its hash for a while after it was reorganised
     * away. When true, so does this one; when false, an orphaned block is unknown at once.
     */
    var servesOrphansByHash = false

    private val everMined = HashMap<String, Block>()

    var logCalls = 0
        private set

    val head: Long get() = blocks.size - 1L

    init {
        mine(1, transfersPerBlock = 0) // genesis
    }

    private fun hash(vararg parts: Any): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(parts.joinToString("|").toByteArray())
        return Hex.fromBytes(digest)
    }

    private fun address(n: Int): String = "0x" + n.toString(16).padStart(40, '0')

    private fun word(value: BigInteger): String = "0x" + value.toString(16).padStart(64, '0')

    fun mine(count: Int, transfersPerBlock: Int = 3) {
        repeat(count) {
            val number = blocks.size.toLong()
            val parent = blocks.lastOrNull()?.header?.hash ?: ("0x" + "0".repeat(64))
            val blockHash = hash("block", number, parent, salt++)
            val logs = ArrayList<RawLog>()
            repeat(transfersPerBlock) { i ->
                val token = tokens[random.nextInt(tokens.size)]
                logs += RawLog(
                    address = token,
                    topics = listOf(
                        Erc20.TRANSFER_TOPIC,
                        "0x" + "0".repeat(24) + address(1 + random.nextInt(20)).substring(2),
                        "0x" + "0".repeat(24) + address(1 + random.nextInt(20)).substring(2),
                    ),
                    data = word(BigInteger.valueOf(1 + random.nextLong(1_000_000_000_000L))),
                    blockNumber = number,
                    blockHash = blockHash,
                    transactionHash = hash("tx", blockHash, i),
                    // Leave gaps, as on a real chain where other contracts' logs sit in between.
                    logIndex = i * 3 + random.nextInt(3),
                )
            }
            blocks += Block(BlockHeader(number, blockHash, parent, 1_700_000_000L + 12 * number), logs)
            everMined[blockHash] = blocks.last()
        }
    }

    /** Appends one block holding exactly these extra logs (for malformed and non-ERC-20 cases). */
    fun mineWith(build: (number: Long, blockHash: String) -> List<RawLog>) {
        val number = blocks.size.toLong()
        val parent = blocks.last().header.hash
        val blockHash = hash("block", number, parent, salt++)
        blocks += Block(BlockHeader(number, blockHash, parent, 1_700_000_000L + 12 * number), build(number, blockHash))
        everMined[blockHash] = blocks.last()
    }

    /** Replaces the newest [depth] blocks with [newBlocks] different ones. */
    fun reorg(depth: Int, newBlocks: Int = depth, transfersPerBlock: Int = 3) {
        require(depth < blocks.size) { "cannot reorganise the genesis block" }
        repeat(depth) { blocks.removeAt(blocks.size - 1) }
        mine(newBlocks, transfersPerBlock)
    }

    fun canonicalTransfers(fromBlock: Long, toBlock: Long = head): List<Transfer> =
        blocks.filter { it.header.number in fromBlock..toBlock }
            .flatMap { it.logs }
            .mapNotNull(Erc20::decodeTransfer)
            .sortedWith(compareBy({ it.blockNumber }, { it.logIndex }))

    fun headerAt(number: Long): BlockHeader = blocks[number.toInt()].header

    private fun maybeFail() {
        if (failNextCalls > 0) {
            failNextCalls--
            throw IOException("simulated network failure")
        }
    }

    override fun blockNumber(): Long {
        maybeFail()
        return head
    }

    override fun headers(numbers: List<Long>): List<BlockHeader?> {
        maybeFail()
        beforeHeaderRequest?.let { (remaining, action) ->
            beforeHeaderRequest = if (remaining > 1) remaining - 1 to action else null
            if (remaining == 1) action()
        }
        return numbers.map { blocks.getOrNull(it.toInt())?.header }
    }

    override fun logs(fromBlock: Long, toBlock: Long, addresses: List<String>, topic0: String): List<RawLog> {
        maybeFail()
        logCalls++
        if (toBlock - fromBlock + 1 > maxBlocksPerQuery) {
            throw RangeTooLargeException(-32602, "block range is too wide")
        }
        val found = blocks.filter { it.header.number in fromBlock..toBlock }
            .flatMap { it.logs }
            .filter { it.address in addresses && it.topics.firstOrNull() == topic0 }
        if (found.size > maxLogsPerQuery) {
            throw RangeTooLargeException(-32005, "query returned more than $maxLogsPerQuery results")
        }
        return found
    }

    override fun logsByBlockHash(blockHashes: List<String>, addresses: List<String>, topic0: String): List<List<RawLog>?> {
        maybeFail()
        beforeNextLogsByHash?.let {
            beforeNextLogsByHash = null
            it()
        }
        return blockHashes.map { hash ->
            val block = if (servesOrphansByHash) everMined[hash] else blocks.firstOrNull { it.header.hash == hash }
            block?.logs?.filter { it.address in addresses && it.topics.firstOrNull() == topic0 }
        }
    }

    override fun call(to: String, data: String): String = when (data) {
        Erc20.DECIMALS_SELECTOR -> word(BigInteger.valueOf(6))
        Erc20.SYMBOL_SELECTOR ->
            "0x" + "20".padStart(64, '0') + "4".padStart(64, '0') + "54455354".padEnd(64, '0') // "TEST"
        else -> "0x"
    }

    companion object {
        const val TOKEN = "0x00000000000000000000000000000000000000aa"
        const val OTHER_TOKEN = "0x00000000000000000000000000000000000000bb"
    }
}
