package io.github.vahid01.indexer

import java.math.BigInteger
import java.sql.Connection
import java.sql.DriverManager
import java.sql.ResultSet

/**
 * SQLite storage for transfers, the recent block headers, and the indexer's position.
 *
 * Every write that moves the position happens in one transaction together with the data it
 * covers. After a crash the database is therefore always at a block boundary: either a range is
 * fully stored and the position is past it, or neither.
 *
 * Amounts are stored as 32-byte big-endian blobs. SQLite compares blobs byte by byte, so
 * `ORDER BY value` sorts uint256 amounts correctly, which a decimal string or a 64-bit integer
 * column would not.
 */
class Store(path: String) : AutoCloseable {
    private val connection: Connection = DriverManager.getConnection("jdbc:sqlite:$path")

    init {
        connection.createStatement().use { statement ->
            statement.execute("PRAGMA journal_mode = WAL")
            statement.execute("PRAGMA synchronous = NORMAL")
            statement.execute(
                """
                CREATE TABLE IF NOT EXISTS transfers (
                    block_number INTEGER NOT NULL,
                    log_index    INTEGER NOT NULL,
                    block_hash   TEXT    NOT NULL,
                    tx_hash      TEXT    NOT NULL,
                    token        TEXT    NOT NULL,
                    sender       TEXT    NOT NULL,
                    recipient    TEXT    NOT NULL,
                    value        BLOB    NOT NULL,
                    PRIMARY KEY (block_number, log_index)
                ) WITHOUT ROWID
                """.trimIndent(),
            )
            statement.execute("CREATE INDEX IF NOT EXISTS transfers_sender ON transfers (sender, block_number)")
            statement.execute("CREATE INDEX IF NOT EXISTS transfers_recipient ON transfers (recipient, block_number)")
            statement.execute(
                """
                CREATE TABLE IF NOT EXISTS blocks (
                    number      INTEGER PRIMARY KEY,
                    hash        TEXT    NOT NULL,
                    parent_hash TEXT    NOT NULL,
                    timestamp   INTEGER NOT NULL
                )
                """.trimIndent(),
            )
            statement.execute("CREATE TABLE IF NOT EXISTS tokens (address TEXT PRIMARY KEY, symbol TEXT NOT NULL, decimals INTEGER NOT NULL)")
            statement.execute("CREATE TABLE IF NOT EXISTS meta (key TEXT PRIMARY KEY, value TEXT NOT NULL)")
        }
        connection.autoCommit = false
    }

    private inline fun <T> transaction(block: () -> T): T {
        try {
            val result = block()
            connection.commit()
            return result
        } catch (e: Throwable) {
            connection.rollback()
            throw e
        }
    }

    private fun meta(key: String): String? =
        connection.prepareStatement("SELECT value FROM meta WHERE key = ?").use { statement ->
            statement.setString(1, key)
            statement.executeQuery().use { if (it.next()) it.getString(1) else null }
        }

    private fun setMeta(key: String, value: String) {
        connection.prepareStatement("INSERT INTO meta (key, value) VALUES (?, ?) ON CONFLICT (key) DO UPDATE SET value = excluded.value")
            .use { statement ->
                statement.setString(1, key)
                statement.setString(2, value)
                statement.executeUpdate()
            }
    }

    /** First block that has not been indexed yet, or null for a new database. */
    fun nextBlock(): Long? = meta("next_block")?.toLong()

    /** First block this database covers, or null for a new database. */
    fun firstBlock(): Long? = meta("first_block")?.toLong()

    /**
     * The token list this database was built with. A database indexed for one set of tokens
     * must not be continued with another, or the earlier blocks would silently lack the new ones.
     */
    fun tokenFilter(): String? = meta("token_filter")

    fun initialize(firstBlock: Long, tokenFilter: String) = transaction {
        setMeta("first_block", firstBlock.toString())
        setMeta("next_block", firstBlock.toString())
        setMeta("token_filter", tokenFilter)
    }

    /** The newest header kept for reorg detection, or null when none is kept. */
    fun tip(): BlockHeader? = queryHeaders("SELECT number, hash, parent_hash, timestamp FROM blocks ORDER BY number DESC LIMIT 1").firstOrNull()

    /** Kept headers, newest first. */
    fun headers(limit: Int): List<BlockHeader> =
        queryHeaders("SELECT number, hash, parent_hash, timestamp FROM blocks ORDER BY number DESC LIMIT $limit")

    private fun queryHeaders(sql: String): List<BlockHeader> =
        connection.createStatement().use { statement ->
            statement.executeQuery(sql).use { rows ->
                val out = ArrayList<BlockHeader>()
                while (rows.next()) out += BlockHeader(rows.getLong(1), rows.getString(2), rows.getString(3), rows.getLong(4))
                out
            }
        }

    /**
     * Stores everything found in blocks up to and including [throughBlock] and moves the position
     * past it, atomically. Headers older than [pruneHeadersBelow] are dropped: they are too deep
     * to be reorganised.
     */
    fun commit(throughBlock: Long, transfers: List<Transfer>, headers: List<BlockHeader>, pruneHeadersBelow: Long) = transaction {
        connection.prepareStatement(
            "INSERT INTO transfers (block_number, log_index, block_hash, tx_hash, token, sender, recipient, value) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
        ).use { statement ->
            for (transfer in transfers) {
                statement.setLong(1, transfer.blockNumber)
                statement.setInt(2, transfer.logIndex)
                statement.setString(3, transfer.blockHash)
                statement.setString(4, transfer.transactionHash)
                statement.setString(5, transfer.token)
                statement.setString(6, transfer.from)
                statement.setString(7, transfer.to)
                statement.setBytes(8, word(transfer.value))
                statement.addBatch()
            }
            statement.executeBatch()
        }
        connection.prepareStatement("INSERT INTO blocks (number, hash, parent_hash, timestamp) VALUES (?, ?, ?, ?)").use { statement ->
            for (header in headers) {
                statement.setLong(1, header.number)
                statement.setString(2, header.hash)
                statement.setString(3, header.parentHash)
                statement.setLong(4, header.timestamp)
                statement.addBatch()
            }
            statement.executeBatch()
        }
        connection.prepareStatement("DELETE FROM blocks WHERE number < ?").use { statement ->
            statement.setLong(1, pruneHeadersBelow)
            statement.executeUpdate()
        }
        setMeta("next_block", (throughBlock + 1).toString())
    }

    /** Forgets everything above [lastGoodBlock]; indexing resumes at the block after it. */
    fun rollbackTo(lastGoodBlock: Long): Int = transaction {
        val removed = connection.prepareStatement("DELETE FROM transfers WHERE block_number > ?").use { statement ->
            statement.setLong(1, lastGoodBlock)
            statement.executeUpdate()
        }
        connection.prepareStatement("DELETE FROM blocks WHERE number > ?").use { statement ->
            statement.setLong(1, lastGoodBlock)
            statement.executeUpdate()
        }
        setMeta("next_block", (lastGoodBlock + 1).toString())
        removed
    }

    fun saveToken(token: TokenInfo) = transaction {
        connection.prepareStatement("INSERT OR REPLACE INTO tokens (address, symbol, decimals) VALUES (?, ?, ?)").use { statement ->
            statement.setString(1, token.address)
            statement.setString(2, token.symbol)
            statement.setInt(3, token.decimals)
            statement.executeUpdate()
        }
    }

    fun tokens(): Map<String, TokenInfo> =
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT address, symbol, decimals FROM tokens").use { rows ->
                val out = LinkedHashMap<String, TokenInfo>()
                while (rows.next()) out[rows.getString(1)] = TokenInfo(rows.getString(1), rows.getString(2), rows.getInt(3))
                out
            }
        }

    fun transferCount(): Long =
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT COUNT(*) FROM transfers").use { it.next(); it.getLong(1) }
        }

    private fun transfers(sql: String, bind: (java.sql.PreparedStatement) -> Unit = {}): List<Transfer> =
        connection.prepareStatement(
            "SELECT block_number, log_index, block_hash, tx_hash, token, sender, recipient, value FROM transfers $sql",
        ).use { statement ->
            bind(statement)
            statement.executeQuery().use { rows ->
                val out = ArrayList<Transfer>()
                while (rows.next()) out += read(rows)
                out
            }
        }

    private fun read(rows: ResultSet) = Transfer(
        blockNumber = rows.getLong(1),
        logIndex = rows.getInt(2),
        blockHash = rows.getString(3),
        transactionHash = rows.getString(4),
        token = rows.getString(5),
        from = rows.getString(6),
        to = rows.getString(7),
        value = BigInteger(1, rows.getBytes(8)),
    )

    /** Every stored transfer in chain order. */
    fun allTransfers(): List<Transfer> = transfers("ORDER BY block_number, log_index")

    /** The most recent transfers sent or received by [address], newest first. */
    fun transfersOf(address: String, limit: Int): List<Transfer> =
        transfers("WHERE sender = ?1 OR recipient = ?1 ORDER BY block_number DESC, log_index DESC LIMIT $limit") {
            it.setString(1, address)
        }

    fun largestTransfers(token: String, limit: Int): List<Transfer> =
        transfers("WHERE token = ? ORDER BY value DESC, block_number, log_index LIMIT $limit") { it.setString(1, token) }

    /**
     * Net amount each address received minus sent, for one token, over the indexed blocks.
     * This is a flow over the indexed range, not a balance: history before the first indexed
     * block is not in the database.
     */
    fun netFlows(token: String): Map<String, BigInteger> {
        val flows = HashMap<String, BigInteger>()
        connection.prepareStatement("SELECT sender, recipient, value FROM transfers WHERE token = ?").use { statement ->
            statement.setString(1, token)
            statement.executeQuery().use { rows ->
                while (rows.next()) {
                    val value = BigInteger(1, rows.getBytes(3))
                    flows.merge(rows.getString(1), value.negate(), BigInteger::add)
                    flows.merge(rows.getString(2), value, BigInteger::add)
                }
            }
        }
        return flows
    }

    override fun close() = connection.close()

    private fun word(value: BigInteger): ByteArray {
        require(value.signum() >= 0 && value.bitLength() <= 256) { "not a uint256: $value" }
        val raw = value.toByteArray()
        val out = ByteArray(32)
        val length = minOf(raw.size, 32) // toByteArray may add one leading zero byte for the sign
        System.arraycopy(raw, raw.size - length, out, 32 - length, length)
        return out
    }
}
