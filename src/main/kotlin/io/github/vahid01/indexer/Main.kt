package io.github.vahid01.indexer

import java.math.BigInteger
import kotlin.system.exitProcess

private const val USAGE = """evm-indexer <command> [options]

  index      follow a chain and store ERC-20 transfers
      --rpc URL            JSON-RPC endpoint                       (required)
      --tokens A[,B,...]   token contract addresses                (required)
      --db FILE            SQLite database                         (default transfers.db)
      --from N | -N        first block for a new database; -N means N blocks behind the head (default -50)
      --confirmations N    stay N blocks behind the head           (default 0)
      --reorg-window N     how deep a reorg is handled             (default 64)
      --max-range N        most blocks per eth_getLogs call        (default 2000)
      --max-rps N          most HTTP requests per second           (default 5)
      --follow             keep running and index new blocks as they arrive
      --poll-seconds N     pause between checks with --follow      (default 6)

  stats      --db FILE                               what the database holds
  address    --db FILE --address A [--limit N]       latest transfers of one address
  largest    --db FILE [--token A] [--limit N]       largest transfers
  flows      --db FILE [--token A] [--limit N]       biggest net receivers and senders
"""

private class Options(args: List<String>) {
    private val values = HashMap<String, String>()
    private val flags = HashSet<String>()

    init {
        var i = 0
        while (i < args.size) {
            val name = args[i]
            if (!name.startsWith("--")) fail("unexpected argument: $name")
            if (name == "--follow") {
                flags += name
                i++
            } else {
                values[name] = args.getOrNull(i + 1) ?: fail("$name needs a value")
                i += 2
            }
        }
    }

    fun flag(name: String) = name in flags
    fun text(name: String): String? = values[name]
    fun required(name: String): String = values[name] ?: fail("$name is required")
    fun long(name: String, default: Long): Long = values[name]?.let { it.toLongOrNull() ?: fail("$name must be a number") } ?: default
    fun int(name: String, default: Int): Int = long(name, default.toLong()).toInt()
}

private fun fail(message: String): Nothing {
    System.err.println("error: $message\n")
    System.err.print(USAGE)
    exitProcess(2)
}

fun main(args: Array<String>) {
    val options = Options(args.drop(1))
    try {
        when (args.firstOrNull()) {
            "index" -> index(options)
            "stats" -> open(options).use(::stats)
            "address" -> open(options).use { address(it, options) }
            "largest" -> open(options).use { largest(it, options) }
            "flows" -> open(options).use { flows(it, options) }
            else -> fail("unknown command")
        }
    } catch (e: IllegalArgumentException) {
        System.err.println("error: ${e.message}")
        exitProcess(2)
    } catch (e: java.io.IOException) {
        System.err.println("error: ${e.message}")
        exitProcess(1)
    }
}

private fun open(options: Options) = Store(options.text("--db") ?: "transfers.db")

private fun index(options: Options) {
    val rpc = HttpEthRpc(options.required("--rpc"), minIntervalMillis = 1000 / options.long("--max-rps", 5).coerceIn(1, 1000))
    val tokens = options.required("--tokens").split(',').map { Hex.address(it.trim()) }
    val from = options.long("--from", -50)
    open(options).use { store ->
        val start = store.firstBlock() ?: if (from < 0) rpc.blockNumber() + from else from
        val config = IndexerConfig(
            tokens = tokens,
            startBlock = start,
            confirmations = options.int("--confirmations", 0),
            reorgWindow = options.int("--reorg-window", 64),
            maxRange = options.int("--max-range", 2_000),
        )
        val indexer = Indexer(rpc, store, config)
        indexer.loadTokenInfo()
        println("tokens: " + store.tokens().values.joinToString { "${it.symbol} (${it.decimals} decimals)" })
        println("starting at block ${store.nextBlock()}")

        val report: (Step) -> Unit = { step ->
            when (step) {
                is Step.Indexed -> println(
                    "blocks ${step.fromBlock}..${step.toBlock}: ${step.transfers} transfers, ${step.head - step.toBlock} behind head",
                )
                is Step.RolledBack -> println(
                    "REORG: dropped ${step.droppedBlocks} block(s) and ${step.droppedTransfers} transfer(s) above block ${step.commonAncestor}",
                )
                is Step.RangeReduced -> println("node refused the range; now asking for ${step.newRange} blocks at a time")
                is Step.Inconsistent -> println("chain moved during the request (${step.reason}); retrying")
                is Step.CaughtUp -> {}
            }
        }
        val started = System.nanoTime()
        var caughtUp = indexer.catchUp(report)
        println(
            "caught up at block ${caughtUp.head}: ${store.transferCount()} transfers stored, " +
                "${rpc.requests} HTTP requests, %.1f s".format((System.nanoTime() - started) / 1e9),
        )
        if (options.flag("--follow")) {
            val pause = options.long("--poll-seconds", 6) * 1000
            while (true) {
                Thread.sleep(pause)
                caughtUp = indexer.catchUp(report)
            }
        }
    }
}

private fun stats(store: Store) {
    val first = store.firstBlock() ?: return println("empty database")
    val next = store.nextBlock()!!
    println("blocks indexed:   $first..${next - 1} (${next - first} blocks)")
    println("transfers:        ${store.transferCount()}")
    val headers = store.headers(Int.MAX_VALUE)
    if (headers.isNotEmpty()) {
        println("headers kept:     ${headers.size} (blocks ${headers.last().number}..${headers.first().number}, for reorg detection)")
        println("tip:              ${headers.first().hash}")
    }
    for (token in store.tokens().values) println("token:            ${token.symbol}  ${token.address}  ${token.decimals} decimals")
}

private fun amount(store: Store, transfer: Transfer): String {
    val token = store.tokens()[transfer.token]
    return Erc20.format(transfer.value, token?.decimals ?: 0) + " " + (token?.symbol ?: "")
}

private fun printTransfers(store: Store, transfers: List<Transfer>) {
    for (t in transfers) {
        println("%d  %22s  %s -> %s  tx %s".format(t.blockNumber, amount(store, t), t.from, t.to, t.transactionHash))
    }
    if (transfers.isEmpty()) println("no transfers")
}

private fun address(store: Store, options: Options) =
    printTransfers(store, store.transfersOf(Hex.address(options.required("--address")), options.int("--limit", 20)))

private fun tokenOption(store: Store, options: Options): String =
    options.text("--token")?.let(Hex::address)
        ?: store.tokens().keys.firstOrNull()
        ?: fail("the database has no tokens yet")

private fun largest(store: Store, options: Options) =
    printTransfers(store, store.largestTransfers(tokenOption(store, options), options.int("--limit", 10)))

private fun flows(store: Store, options: Options) {
    val token = tokenOption(store, options)
    val info = store.tokens()[token]
    val limit = options.int("--limit", 5)
    val flows = store.netFlows(token).entries.sortedByDescending { it.value }
    fun show(entries: List<Map.Entry<String, BigInteger>>) {
        for ((address, value) in entries) {
            val sign = if (value.signum() < 0) "-" else "+"
            println("  $address  $sign${Erc20.format(value.abs(), info?.decimals ?: 0)} ${info?.symbol ?: ""}")
        }
    }
    println("net flow over blocks ${store.firstBlock()}..${(store.nextBlock() ?: 1) - 1} (not balances: earlier history is not indexed)")
    println("largest net receivers:")
    show(flows.take(limit))
    println("largest net senders:")
    show(flows.takeLast(limit).reversed())
    println("check: all flows add up to ${flows.fold(BigInteger.ZERO) { sum, e -> sum + e.value }}")
}
