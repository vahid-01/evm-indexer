# evm-indexer

An indexer for ERC-20 transfers on Ethereum and other EVM chains, in Kotlin. It follows a chain
over JSON-RPC, stores every transfer of the tokens you name in SQLite, and keeps the database
equal to the canonical chain through reorganisations, restarts, and flaky public nodes.

The interesting part of an indexer is not reading logs. It is being right when the chain changes
its mind while you are reading, and that is what most of this code and its tests are about.

[![tests](https://github.com/vahid-01/evm-indexer/actions/workflows/ci.yml/badge.svg)](https://github.com/vahid-01/evm-indexer/actions/workflows/ci.yml)

## Try it

Requires JDK 21. Any Ethereum JSON-RPC endpoint works; the examples use a public one.

```bash
./gradlew installDist
alias evm-indexer=build/install/evm-indexer/bin/evm-indexer

# USDT, starting 200 blocks behind the head
evm-indexer index --rpc https://ethereum.public.blockpi.network/v1/rpc/public \
    --tokens 0xdAC17F958D2ee523a2206206994597C13D831ec7 --from -200
```

```text
tokens: USDT (6 decimals)
starting at block 26588010
blocks 26588010..26588210: 16749 transfers, 0 behind head
blocks 26588211..26588213: 179 transfers, 0 behind head
caught up at block 26588213: 16928 transfers stored, 38 HTTP requests, 28.7 s
```

Run it again and it continues from where it stopped. Add `--follow` to keep it running.

```bash
evm-indexer stats
evm-indexer largest --limit 3
evm-indexer flows --limit 3
evm-indexer address --address 0x690c3eebf6ee237f00fc96f9766282f096c191cc
```

```text
blocks indexed:   26588010..26588213 (204 blocks)
transfers:        16928
headers kept:     64 (blocks 26588150..26588213, for reorg detection)

26588131           35000000 USDT  0x5a52e9...efcb -> 0x690c3e...91cc  tx 0x2aaa9d...
26588020    31190593.421572 USDT  0xbbbbbb...ffcb -> 0xd1c6ac...c7eb  tx 0xdef843...
26588020    31190593.421572 USDT  0xd1c6ac...c7eb -> 0xbbbbbb...ffcb  tx 0xdef843...

net flow over blocks 26588010..26588213 (not balances: earlier history is not indexed)
largest net receivers:
  0x690c3eebf6ee237f00fc96f9766282f096c191cc  +30390275.473742 USDT
  ...
check: all flows add up to 0
```

(Addresses shortened here; the tool prints them in full.)

## How it stays correct

### Two kinds of blocks

Blocks deeper than the **reorg window** (64 blocks by default) below the head are treated as
final. Blocks inside the window can still be replaced.

- **Final blocks** are read with one `eth_getLogs` range query covering many blocks.
- **Recent blocks** are read one by one, **by block hash** (EIP-234), after their headers.

### Why recent blocks are read by hash

The obvious design is: ask for the logs of blocks N..M, ask for the headers of N..M, and check
that every log's block hash matches the header at its height. I built that first, and a
randomised test broke it.

The case: the node answers the log query from fork A, the chain reorganises, and the node answers
the header query from fork B. If fork A's blocks happen to contain **no** matching logs, there is
nothing to compare. The check passes, and the indexer records "no transfers" for blocks that, on
fork B, have some. It is now silently wrong, and since its stored headers are fork B's, no later
check will ever notice.

A block hash names one exact block. So for recent blocks the indexer:

1. reads the headers and checks that each one's `parentHash` is the hash of the one before, and
   that the first one builds on the tip already in the database;
2. asks for the logs of each block **by that block's hash**;
3. stores headers and transfers in one database transaction, or nothing at all.

If a block has vanished between steps 1 and 2, nothing is stored and the step is repeated.

### Detecting a reorg after the fact

Before every step the indexer asks the node for the header at its own tip. If the hash differs
from the stored one, it walks back through its stored headers to the newest block both sides
agree on, deletes everything above it in one transaction, and indexes forward again.

Some nodes keep serving an orphaned block by hash for a while. Then step 2 above succeeds on a
dead fork. That is fine: what gets stored is self-consistent, and the next step's tip check
rolls it back.

A reorg deeper than the window is not repaired. The indexer stops with an error rather than
guess, because blocks below the window were stored without headers and it cannot tell which of
them are still true. The window is measured from the highest head the indexer has seen.

### Crash safety

The position (`next_block`) is updated in the same SQLite transaction as the data it covers.
After a crash the database is at a block boundary: a range is either fully stored with the
position past it, or not stored at all. Restarting never duplicates and never skips.

### Living with public nodes

Every limit below was hit while running this against free endpoints:

| Problem | What the client does |
|---|---|
| Log query too wide or too large | Halves the block range and retries; grows it again after each success. Nodes word this error in many ways and share no error code, so it is recognised by message. |
| Batch too large (limits of 3 and 5 calls seen) | Halves the batch size. Nodes report this as a JSON-RPC error in every element, as one error object, or as an HTTP 503 with an error body; all three are handled. |
| HTTP 429 / 5xx / rate-limit errors | Retries with exponential back-off, up to a limit. |
| Hammering the endpoint | `--max-rps` paces requests (default 5 per second). |
| Batch responses in a different order than the requests | Matched by `id`, as the JSON-RPC spec requires. |
| Unknown block hash | Reported as "block is gone", not as a failure, so the step is simply repeated. |

### Decoding

The `Transfer(address,address,uint256)` event is decoded by hand from topics and data; there is
no ABI library. Logs with the same signature but another shape are skipped: ERC-721 transfers
(the token id is a third indexed topic), tokens that do not index both addresses, and malformed
data. `symbol()` is accepted both as a `string` and as the `bytes32` a few old tokens return.

### Amounts

A `uint256` does not fit SQLite's 64-bit integers, and decimal strings sort wrongly
(`"9" > "10"`). Amounts are stored as 32-byte big-endian blobs, which SQLite compares byte by
byte, so `ORDER BY value` is a correct numeric sort and can use an index.

## Tests

```bash
./gradlew test
```

36 tests. The indexer tests run against `SimulatedChain`, an in-memory chain that implements the
same RPC interface as the HTTP client and can fork, shrink, limit queries, fail, and reorganise
at an exact point inside a step. Every scenario ends with the same assertion: the database
equals the simulated chain's canonical transfers.

| Group | What it covers |
|---|---|
| `IndexerTest` (19) | Catch-up; confirmations; restart; reorgs of depth 1, onto a longer fork, onto a shorter fork; a reorg between the header and log requests; headers that do not build on the stored tip; orphaned blocks still served by hash; an empty dead fork hiding the new fork's transfers; a reorg deeper than the window; shrinking and regrowing the query range; a failure at each request of a step; non-ERC-20 logs; and 400 random rounds of growth, reorgs, mid-step reorgs and restarts. |
| `HttpEthRpcTest` (10) | The HTTP client against a local server that answers the way real nodes do: out-of-order batches, the three forms of batch refusal, the wordings of range refusal, rate limits, unknown blocks. |
| `CodecTest` (7) | Transfer decoding, amount formatting, symbol decoding, and numeric ordering of amounts in the database up to 2^256 - 1. |

To check that the tests can fail, I broke the indexer on purpose in five ways: no parent-hash
check, no comparison of the tip hash, a rollback that keeps one orphaned block, a vanished block
treated as empty, and (by accident, as described above) range queries for recent blocks. Each
turned the suite red.

### Checked against a second node

After indexing 204 blocks through one public endpoint, I fetched the same blocks' logs from a
different provider with a separate script and compared them row by row: 16,928 transfers,
identical block hash, transaction hash, sender, recipient and amount in every row.

## Limits

- **One process, one chain, sequential.** No parallel back-fill; a long history through a public
  node is slow (about 7 blocks per second in the run above, dominated by a 7 MB response).
- **Transfers only, and flows, not balances.** `flows` is net movement inside the indexed range.
  True balances need the full history from the token's deployment.
- **SQLite.** Right for one writer on one machine. Several readers and writers would call for
  PostgreSQL.
- **No WebSocket subscription.** It polls. On Ethereum's 12-second blocks that costs little.
- **Finality is a depth, not the consensus layer's `finalized` tag.** A fixed window is simple and
  works on any EVM chain; on Ethereum mainnet the `finalized` block would be the precise answer.
- **The token list is fixed per database.** Adding a token later would need a back-fill of the
  blocks already indexed; the tool refuses rather than leave a gap.

## Related

- [crypto-market-data-pipeline](https://github.com/vahid-01/crypto-market-data-pipeline): exchange order-book feeds → Kafka → gRPC
- [matching-engine](https://github.com/vahid-01/matching-engine): limit order book and matching engine with a recovery journal

## License

MIT
