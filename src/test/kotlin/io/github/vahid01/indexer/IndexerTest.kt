package io.github.vahid01.indexer

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.SplittableRandom
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail

class IndexerTest {
    private val directory: Path = Files.createTempDirectory("evm-indexer-test")
    private val database = directory.resolve("test.db").toString()
    private val stores = ArrayList<Store>()

    @AfterTest
    fun cleanUp() {
        stores.forEach { runCatching { it.close() } }
        Files.walk(directory).sorted(Comparator.reverseOrder()).forEach { runCatching { Files.delete(it) } }
    }

    private fun store() = Store(database).also { stores += it }

    private fun config(startBlock: Long = 1, reorgWindow: Int = 16, maxRange: Int = 50, confirmations: Int = 0) =
        IndexerConfig(listOf(SimulatedChain.TOKEN), startBlock, confirmations, reorgWindow, maxRange)

    /** The one property every scenario must end with: the database equals the canonical chain. */
    private fun assertMatchesChain(store: Store, chain: SimulatedChain, fromBlock: Long = 1, toBlock: Long = chain.head) {
        val expected = chain.canonicalTransfers(fromBlock, toBlock)
        val actual = store.allTransfers()
        if (expected != actual) {
            // Whole lists are unreadable in a failure message; point at the first difference.
            val at = (0 until maxOf(expected.size, actual.size)).first { expected.getOrNull(it) != actual.getOrNull(it) }
            fail(
                "database differs from the chain at position $at of ${expected.size} (database has ${actual.size}), " +
                    "next block ${store.nextBlock()}, head ${chain.head}; " +
                    "chain has ${expected.getOrNull(at)}; database has ${actual.getOrNull(at)}",
            )
        }
        assertEquals(toBlock + 1, store.nextBlock())
        val tip = store.tip()
        if (tip != null) assertEquals(chain.headerAt(tip.number), tip)
    }

    @Test
    fun `indexes a chain from the start block to the head`() {
        val chain = SimulatedChain().apply { mine(120) }
        val store = store()
        val steps = ArrayList<Step>()
        Indexer(chain, store, config()).catchUp(steps::add)

        assertMatchesChain(store, chain)
        assertEquals(360, store.transferCount())
        assertEquals(listOf(1L to 50L, 51L to 100L, 101L to 120L), steps.filterIsInstance<Step.Indexed>().map { it.fromBlock to it.toBlock })
        // Headers are kept only for the last 16 blocks; older ones are final.
        assertEquals((105L..120L).toList().reversed(), store.headers(100).map { it.number })
    }

    @Test
    fun `stays the configured number of blocks behind the head`() {
        val chain = SimulatedChain().apply { mine(40) }
        val store = store()
        val indexer = Indexer(chain, store, config(confirmations = 5))
        indexer.catchUp()
        assertMatchesChain(store, chain, toBlock = 35)
        chain.mine(1)
        indexer.catchUp()
        assertMatchesChain(store, chain, toBlock = 36)
    }

    @Test
    fun `continues where it stopped after a restart, without duplicates`() {
        val chain = SimulatedChain().apply { mine(70) }
        store().use { store ->
            val indexer = Indexer(chain, store, config())
            assertIs<Step.Indexed>(indexer.step()) // blocks 1..50, then the process "dies"
        }
        chain.mine(30)
        val store = store()
        val steps = ArrayList<Step>()
        Indexer(chain, store, config()).catchUp(steps::add)
        assertEquals(51L, steps.filterIsInstance<Step.Indexed>().first().fromBlock)
        assertMatchesChain(store, chain)
    }

    @Test
    fun `a one-block reorg replaces the orphaned block's transfers`() {
        val chain = SimulatedChain().apply { mine(30) }
        val store = store()
        val indexer = Indexer(chain, store, config())
        indexer.catchUp()
        val orphaned = chain.canonicalTransfers(30, 30)

        chain.reorg(depth = 1)
        val steps = ArrayList<Step>()
        indexer.catchUp(steps::add)

        assertEquals(Step.RolledBack(commonAncestor = 29, droppedBlocks = 1, droppedTransfers = 3), steps.first())
        assertMatchesChain(store, chain)
        assertTrue(orphaned.none { it in store.allTransfers() })
    }

    @Test
    fun `a deeper reorg onto a longer fork rolls back to the common ancestor`() {
        val chain = SimulatedChain().apply { mine(40) }
        val store = store()
        val indexer = Indexer(chain, store, config())
        indexer.catchUp()

        chain.reorg(depth = 6, newBlocks = 9)
        val steps = ArrayList<Step>()
        indexer.catchUp(steps::add)

        assertEquals(Step.RolledBack(commonAncestor = 34, droppedBlocks = 6, droppedTransfers = 18), steps.first())
        assertMatchesChain(store, chain)
        assertEquals(43, chain.head)
    }

    @Test
    fun `a reorg onto a shorter fork is handled even though the old tip no longer exists`() {
        val chain = SimulatedChain().apply { mine(40) }
        val store = store()
        val indexer = Indexer(chain, store, config())
        indexer.catchUp()

        chain.reorg(depth = 5, newBlocks = 2)
        indexer.catchUp()
        assertMatchesChain(store, chain)
        assertEquals(37, chain.head)
    }

    @Test
    fun `a reorg in the middle of a step stores nothing from the dead fork`() {
        val chain = SimulatedChain().apply { mine(20) }
        val store = store()
        val indexer = Indexer(chain, store, config())
        indexer.catchUp()

        chain.mine(3)
        // The node hands out the headers of blocks 21..23, then reorganises before their logs are read.
        chain.beforeNextLogsByHash = { chain.reorg(depth = 2) }
        assertIs<Step.Inconsistent>(indexer.step())
        assertMatchesChain(store, chain, toBlock = 20) // untouched

        indexer.catchUp()
        assertMatchesChain(store, chain)
    }

    @Test
    fun `dead-fork blocks that the node still serves by hash are rolled back on the next step`() {
        val chain = SimulatedChain().apply { mine(20) }
        chain.servesOrphansByHash = true
        val store = store()
        val indexer = Indexer(chain, store, config())
        indexer.catchUp()

        chain.mine(3)
        chain.beforeNextLogsByHash = { chain.reorg(depth = 2) }
        // The step stores a self-consistent picture of the old fork...
        assertEquals(Step.Indexed(21, 23, 9, head = 23), indexer.step())
        // ...and the tip check of the next step notices that it is no longer the chain.
        val steps = ArrayList<Step>()
        indexer.catchUp(steps::add)
        assertEquals(Step.RolledBack(commonAncestor = 21, droppedBlocks = 2, droppedTransfers = 6), steps.first())
        assertMatchesChain(store, chain)
    }

    @Test
    fun `an empty dead fork cannot hide the new fork's transfers`() {
        // The case a range query gets wrong: the old blocks hold no transfers, so nothing in the
        // logs shows that they came from another fork than the headers.
        val chain = SimulatedChain().apply { mine(20) }
        val store = store()
        val indexer = Indexer(chain, store, config())
        indexer.catchUp()

        chain.mine(3, transfersPerBlock = 0)
        chain.beforeNextLogsByHash = { chain.reorg(depth = 3, transfersPerBlock = 4) }
        indexer.step()
        indexer.catchUp()
        assertMatchesChain(store, chain)
        assertEquals(12, store.allTransfers().count { it.blockNumber > 20 })
    }

    @Test
    fun `new headers that do not build on the stored tip are not stored`() {
        val chain = SimulatedChain().apply { mine(20) }
        val store = store()
        val indexer = Indexer(chain, store, config())
        indexer.catchUp()

        chain.mine(2)
        // The tip check (header request 1) still sees the old chain. The reorg lands before the
        // new headers are read (request 2), so they belong to a fork that replaced blocks 18..20.
        chain.beforeHeaderRequest = 2 to { chain.reorg(depth = 5, newBlocks = 6) }
        assertEquals(Step.Inconsistent("block 21 does not build on block 20"), indexer.step())
        assertEquals(21, store.nextBlock())

        val steps = ArrayList<Step>()
        indexer.catchUp(steps::add)
        assertEquals(Step.RolledBack(commonAncestor = 17, droppedBlocks = 3, droppedTransfers = 9), steps.first())
        assertMatchesChain(store, chain)
        // Every stored header must link to the one below it.
        store.headers(100).zipWithNext { upper, lower -> assertEquals(lower.hash, upper.parentHash) }
    }

    @Test
    fun `a reorg that also removes the stored tip mid-step is repaired on the next step`() {
        val chain = SimulatedChain().apply { mine(20) }
        val store = store()
        val indexer = Indexer(chain, store, config())
        indexer.catchUp()

        chain.mine(2)
        chain.beforeNextLogsByHash = { chain.reorg(depth = 5, newBlocks = 6) } // reaches below the stored tip (20)
        assertIs<Step.Inconsistent>(indexer.step())
        val steps = ArrayList<Step>()
        indexer.catchUp(steps::add)
        assertEquals(Step.RolledBack(commonAncestor = 17, droppedBlocks = 3, droppedTransfers = 9), steps.first())
        assertMatchesChain(store, chain)
    }

    @Test
    fun `a reorg deeper than the window stops the indexer instead of leaving wrong data`() {
        val chain = SimulatedChain().apply { mine(100) }
        val store = store()
        val indexer = Indexer(chain, store, config(reorgWindow = 8))
        indexer.catchUp()
        val before = store.allTransfers()

        chain.reorg(depth = 20)
        assertFailsWith<ReorgTooDeepException> { indexer.catchUp() }
        assertEquals(before, store.allTransfers()) // nothing was changed on the way to the error
    }

    @Test
    fun `a reorg that replaces every indexed block starts the database over`() {
        val chain = SimulatedChain().apply { mine(30) }
        val store = store()
        val indexer = Indexer(chain, store, config(startBlock = 27))
        indexer.catchUp()
        assertMatchesChain(store, chain, fromBlock = 27)

        chain.reorg(depth = 6)
        indexer.catchUp()
        assertMatchesChain(store, chain, fromBlock = 27)
    }

    @Test
    fun `shrinks the block range when the node refuses it, and grows it back`() {
        val chain = SimulatedChain().apply { mine(300) }
        chain.maxLogsPerQuery = 40 // 13 blocks at 3 transfers each
        val store = store()
        val steps = ArrayList<Step>()
        Indexer(chain, store, config(maxRange = 200)).catchUp(steps::add)

        assertMatchesChain(store, chain)
        assertEquals(listOf(100, 50, 25, 12), steps.filterIsInstance<Step.RangeReduced>().take(4).map { it.newRange })
        val sizes = steps.filterIsInstance<Step.Indexed>().map { (it.toBlock - it.fromBlock + 1).toInt() }
        assertTrue(sizes.max() <= 13, "ranges used: $sizes")
        // It probes upward again after each success instead of staying at the first size that worked.
        assertTrue(steps.count { it is Step.RangeReduced } > 4)
    }

    @Test
    fun `gives up with the node's error when even a single block is refused`() {
        // 40 blocks with a 16-block window: the first 24 are final and go through range queries.
        val chain = SimulatedChain().apply { mine(40, transfersPerBlock = 10) }
        chain.maxLogsPerQuery = 5
        val indexer = Indexer(chain, store(), config())
        assertFailsWith<RangeTooLargeException> { indexer.catchUp() }
    }

    @Test
    fun `a failed request stores nothing, and the next attempt completes the range`() {
        val chain = SimulatedChain().apply { mine(30) }
        val store = store()
        val indexer = Indexer(chain, store, config())
        for (failAt in 0..3) { // fail the 1st, 2nd, 3rd, 4th request of a step in turn
            chain.failNextCalls = 0
            var calls = 0
            val flaky = object : EthRpc by chain {
                private fun <T> count(block: () -> T): T {
                    if (calls++ == failAt) throw IOException("simulated network failure")
                    return block()
                }
                override fun blockNumber() = count { chain.blockNumber() }
                override fun headers(numbers: List<Long>) = count { chain.headers(numbers) }
                override fun logs(fromBlock: Long, toBlock: Long, addresses: List<String>, topic0: String) =
                    count { chain.logs(fromBlock, toBlock, addresses, topic0) }
                override fun logsByBlockHash(blockHashes: List<String>, addresses: List<String>, topic0: String) =
                    count { chain.logsByBlockHash(blockHashes, addresses, topic0) }
            }
            val flakyIndexer = Indexer(flaky, store, config())
            val before = store.nextBlock()
            runCatching { flakyIndexer.step() }
            // Either the step failed and nothing moved, or it finished a whole range.
            assertEquals(chain.canonicalTransfers(1, store.nextBlock()!! - 1), store.allTransfers(), "failAt=$failAt, before=$before")
            chain.mine(4)
        }
        indexer.catchUp()
        assertMatchesChain(store, chain)
    }

    @Test
    fun `stores only ERC-20 transfers of the configured tokens`() {
        val chain = SimulatedChain(tokens = listOf(SimulatedChain.TOKEN, SimulatedChain.OTHER_TOKEN)).apply { mine(20) }
        val word = "0x" + "0".repeat(63) + "7"
        chain.mineWith { number, hash ->
            fun log(index: Int, topics: List<String>, data: String, address: String = SimulatedChain.TOKEN) =
                RawLog(address, topics, data, number, hash, "0x" + "ab".repeat(32), index)
            listOf(
                log(0, listOf(Erc20.TRANSFER_TOPIC, word, word), word), // good
                log(1, listOf(Erc20.TRANSFER_TOPIC, word, word, word), "0x"), // ERC-721: token id is indexed
                log(2, listOf(Erc20.TRANSFER_TOPIC, word), word + "0".repeat(64)), // non-standard: `to` not indexed
                log(3, listOf(Erc20.TRANSFER_TOPIC, "0x" + "f".repeat(64), word), word), // not an address
                log(4, listOf(Erc20.TRANSFER_TOPIC, word, word), "0x1234"), // truncated value
            )
        }
        val store = store()
        Indexer(chain, store, config()).catchUp()

        val stored = store.allTransfers()
        assertEquals(chain.canonicalTransfers(1).filter { it.token == SimulatedChain.TOKEN }, stored)
        assertEquals(1, stored.count { it.blockNumber == 21L })
        assertTrue(chain.canonicalTransfers(1).any { it.token == SimulatedChain.OTHER_TOKEN })
    }

    @Test
    fun `refuses to continue a database with a different token list`() {
        val chain = SimulatedChain().apply { mine(5) }
        val store = store()
        Indexer(chain, store, config()).catchUp()
        val error = assertFailsWith<IllegalArgumentException> {
            Indexer(chain, store, config().copy(tokens = listOf(SimulatedChain.OTHER_TOKEN)))
        }
        assertTrue("cannot be continued" in error.message!!)
    }

    @Test
    fun `survives a long random history of growth, reorgs and restarts`() {
        val random = SplittableRandom(2026)
        val chain = SimulatedChain(seed = 99).apply { mine(30) }
        var store = store()
        var indexer = Indexer(chain, store, config(reorgWindow = 12, maxRange = 7))
        var reorgs = 0
        // The window is measured from the highest head the chain has reached. A fork that is
        // shorter than the chain it replaces, followed by another reorg, can reach further back
        // than that, which is rightly an error. The test keeps every reorg inside the window.
        var highWater = chain.head
        fun reorgWithinWindow(wanted: Int, newBlocks: Int, transfersPerBlock: Int) {
            highWater = maxOf(highWater, chain.head)
            val depth = minOf(wanted.toLong(), chain.head - (highWater - 10)).toInt()
            if (depth < 1) chain.mine(newBlocks, transfersPerBlock) else chain.reorg(depth, newBlocks, transfersPerBlock)
            highWater = maxOf(highWater, chain.head)
        }
        repeat(400) { round ->
            when (random.nextInt(11)) {
                0, 1, 2, 3, 4 -> chain.mine(1 + random.nextInt(4), transfersPerBlock = random.nextInt(5))
                5, 6 -> {
                    reorgWithinWindow(1 + random.nextInt(8), 1 + random.nextInt(10), random.nextInt(5))
                    reorgs++
                }
                7 -> {
                    chain.servesOrphansByHash = random.nextBoolean()
                    chain.beforeNextLogsByHash = {
                        reorgWithinWindow(1 + random.nextInt(4), 1 + random.nextInt(6), random.nextInt(4))
                    }
                }
                8 -> { // restart
                    store.close()
                    store = store()
                    indexer = Indexer(chain, store, config(reorgWindow = 12, maxRange = 7))
                }
                9 -> chain.beforeHeaderRequest = (1 + random.nextInt(2)) to {
                    reorgWithinWindow(1 + random.nextInt(4), 1 + random.nextInt(6), random.nextInt(4))
                }
                else -> chain.maxBlocksPerQuery = if (random.nextBoolean()) 3 else Int.MAX_VALUE
            }
            // Sometimes fall behind for a while instead of catching up after every change.
            if (random.nextInt(4) != 0) {
                indexer.catchUp()
                chain.beforeNextLogsByHash = null
                chain.beforeHeaderRequest = null
                indexer.catchUp()
                assertMatchesChain(store, chain)
                store.headers(100).zipWithNext { upper, lower -> assertEquals(lower.hash, upper.parentHash, "round $round") }
            } else if (random.nextBoolean()) {
                indexer.step()
            }
            assertTrue(store.headers(100).size <= 12 + 10, "round $round keeps ${store.headers(100).size} headers")
        }
        indexer.catchUp()
        assertMatchesChain(store, chain)
        assertTrue(reorgs > 40)
    }
}
