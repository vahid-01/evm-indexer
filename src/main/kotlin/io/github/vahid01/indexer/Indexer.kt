package io.github.vahid01.indexer

/** The chain reorganised below everything the indexer still has headers for. */
class ReorgTooDeepException(message: String) : IllegalStateException(message)

data class IndexerConfig(
    /** Token contracts to follow, lower-case. */
    val tokens: List<String>,
    /** Block to start from when the database is new. */
    val startBlock: Long,
    /** Stay this many blocks behind the node's head. 0 follows the head itself. */
    val confirmations: Int = 0,
    /**
     * How far back a reorg can reach. Headers are kept for this many blocks behind the head;
     * anything deeper is treated as final.
     */
    val reorgWindow: Int = 64,
    /** Largest block range asked for in one `eth_getLogs` call. */
    val maxRange: Int = 2_000,
)

sealed interface Step {
    /** Blocks [fromBlock]..[toBlock] were stored. */
    data class Indexed(val fromBlock: Long, val toBlock: Long, val transfers: Int, val head: Long) : Step

    /** The stored chain no longer matched the node's; blocks above [commonAncestor] were dropped. */
    data class RolledBack(val commonAncestor: Long, val droppedBlocks: Long, val droppedTransfers: Int) : Step

    /** The node refused the range; the next attempt asks for [newRange] blocks. */
    data class RangeReduced(val newRange: Int) : Step

    /** What the node returned did not fit together (the chain moved mid-request). Nothing was stored. */
    data class Inconsistent(val reason: String) : Step

    /** Nothing to do until the chain grows. */
    data class CaughtUp(val head: Long) : Step
}

/**
 * Follows a chain and keeps the store equal to what the canonical chain contains.
 *
 * Each [step] does one small, safe thing and reports it. The loop around it is trivial, and
 * every step is safe to repeat: stopping the process between any two steps, or in the middle of
 * one, loses nothing and duplicates nothing.
 *
 * Reorg handling. For blocks within [IndexerConfig.reorgWindow] of the head, the indexer stores
 * the block hash. Before each step it asks the node for the hash at its own tip. If the node's
 * differs, the chain was reorganised: the indexer walks back through its stored headers to the
 * newest block both sides agree on, deletes everything above it, and indexes forward again.
 *
 * A reorg can also happen between the requests of a single step. A range query cannot be
 * trusted there: the node may answer it from one fork and the headers from another, and when the
 * dead fork's blocks happen to contain no matching logs, nothing in the answer gives it away.
 * So inside the reorg window the indexer never asks for logs by block number. It reads the
 * headers, checks that they link to each other and to the stored tip, and then asks for the logs
 * of each block by its hash. A block hash names one exact block, so the logs cannot come from
 * anywhere else. If a block has vanished in the meantime, nothing is stored.
 *
 * Below the window, blocks are final and one range query covers many of them.
 */
class Indexer(
    private val rpc: EthRpc,
    private val store: Store,
    private val config: IndexerConfig,
) {
    private var range = config.maxRange

    init {
        require(config.tokens.isNotEmpty()) { "at least one token is required" }
        val filter = config.tokens.sorted().joinToString(",")
        val existing = store.tokenFilter()
        if (existing == null) {
            store.initialize(config.startBlock, filter)
        } else {
            require(existing == filter) {
                "this database was indexed for tokens [$existing]; it cannot be continued for [$filter]"
            }
        }
    }

    fun step(): Step {
        val head = rpc.blockNumber()
        val next = store.nextBlock()!!

        val tip = store.tip()
        if (tip != null) {
            val onNode = rpc.headers(listOf(tip.number)).single()
            if (onNode == null || onNode.hash != tip.hash) return rollBack(next)
        }

        val target = head - config.confirmations
        if (next > target) return Step.CaughtUp(head)
        val to = minOf(target, next + range - 1)

        val trackFrom = maxOf(next, head - config.reorgWindow + 1)

        // Final blocks: one range query.
        val finalLogs = if (next < trackFrom) {
            try {
                rpc.logs(next, minOf(to, trackFrom - 1), config.tokens, Erc20.TRANSFER_TOPIC)
            } catch (e: RangeTooLargeException) {
                if (range == 1) throw e
                range = maxOf(1, range / 2)
                return Step.RangeReduced(range)
            }
        } else {
            emptyList()
        }

        // Blocks that can still be reorganised: headers first, then logs by block hash.
        val headers = ArrayList<BlockHeader>()
        val recentLogs = ArrayList<RawLog>()
        if (to >= trackFrom) {
            var previous = tip
            for ((i, header) in rpc.headers((trackFrom..to).toList()).withIndex()) {
                val number = trackFrom + i
                if (header == null) return Step.Inconsistent("the node has no block $number any more")
                if (header.number != number) return Step.Inconsistent("asked for block $number, got ${header.number}")
                if (previous != null && previous.number == number - 1 && header.parentHash != previous.hash) {
                    return Step.Inconsistent("block $number does not build on block ${number - 1}")
                }
                headers += header
                previous = header
            }
            val perBlock = rpc.logsByBlockHash(headers.map { it.hash }, config.tokens, Erc20.TRANSFER_TOPIC)
            for ((i, logs) in perBlock.withIndex()) {
                val header = headers[i]
                if (logs == null) return Step.Inconsistent("block ${header.number} (${header.hash}) is gone")
                for (log in logs) {
                    if (log.removed || log.blockHash != header.hash || log.blockNumber != header.number) {
                        return Step.Inconsistent("the node returned a log that is not in block ${header.number}")
                    }
                }
                recentLogs += logs
            }
        }

        val transfers = (finalLogs + recentLogs).mapNotNull(Erc20::decodeTransfer)
        store.commit(to, transfers, headers, pruneHeadersBelow = head - config.reorgWindow + 1)
        range = minOf(config.maxRange, range + range / 4 + 1)
        return Step.Indexed(next, to, transfers.size, head)
    }

    private fun rollBack(next: Long): Step {
        val stored = store.headers(config.reorgWindow + 1)
        val onNode = rpc.headers(stored.map { it.number })
        val agreed = stored.indices.firstOrNull { onNode[it]?.hash == stored[it].hash }
        if (agreed == null && stored.last().number == store.firstBlock()) {
            // Every block this database has ever indexed is gone from the chain: start over.
            val restart = stored.last().number - 1
            return Step.RolledBack(restart, next - 1 - restart, store.rollbackTo(restart))
        }
        if (agreed == null) throw ReorgTooDeepException(
                "the chain was reorganised below block ${stored.last().number}, deeper than the " +
                    "${config.reorgWindow}-block window; the database cannot be repaired automatically",
        )
        val ancestor = stored[agreed].number
        val dropped = store.rollbackTo(ancestor)
        return Step.RolledBack(ancestor, next - 1 - ancestor, dropped)
    }

    /** Steps until there is nothing left to index. Returns the last step. */
    fun catchUp(onStep: (Step) -> Unit = {}): Step.CaughtUp {
        var inconsistentInARow = 0
        while (true) {
            val step = step()
            onStep(step)
            when (step) {
                is Step.CaughtUp -> return step
                is Step.Inconsistent -> {
                    // The next step's tip check normally resolves this. If it keeps happening,
                    // the node itself is serving inconsistent data.
                    if (++inconsistentInARow > 20) error("the node keeps returning inconsistent data: ${step.reason}")
                }
                else -> inconsistentInARow = 0
            }
        }
    }

    /** Reads symbol and decimals of each token once and stores them, for display. */
    fun loadTokenInfo() {
        val known = store.tokens()
        for (token in config.tokens) {
            if (token in known) continue
            val decimals = runCatching { Erc20.decodeDecimals(rpc.call(token, Erc20.DECIMALS_SELECTOR)) }.getOrNull()
            val symbol = runCatching { Erc20.decodeSymbol(rpc.call(token, Erc20.SYMBOL_SELECTOR)) }.getOrNull()
            store.saveToken(TokenInfo(token, symbol ?: token.take(10), decimals ?: 0))
        }
    }
}
