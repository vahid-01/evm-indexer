package io.github.vahid01.indexer

import java.math.BigInteger

/** The part of a block the indexer needs to follow the chain. */
data class BlockHeader(
    val number: Long,
    val hash: String,
    val parentHash: String,
    val timestamp: Long,
)

/** An event log exactly as the node returns it. Addresses and hashes are lower-case hex. */
data class RawLog(
    val address: String,
    val topics: List<String>,
    val data: String,
    val blockNumber: Long,
    val blockHash: String,
    val transactionHash: String,
    val logIndex: Int,
    val removed: Boolean = false,
)

/** One decoded ERC-20 `Transfer(address indexed from, address indexed to, uint256 value)`. */
data class Transfer(
    val blockNumber: Long,
    val logIndex: Int,
    val blockHash: String,
    val transactionHash: String,
    val token: String,
    val from: String,
    val to: String,
    val value: BigInteger,
)

data class TokenInfo(val address: String, val symbol: String, val decimals: Int)

object Hex {
    private val digits = "0123456789abcdef".toCharArray()

    /** Parses a JSON-RPC quantity such as `0x1b4`. */
    fun toLong(quantity: String): Long = java.lang.Long.parseUnsignedLong(strip(quantity), 16)

    fun fromLong(value: Long): String = "0x" + java.lang.Long.toHexString(value)

    fun toBigInteger(hex: String): BigInteger {
        val body = strip(hex)
        return if (body.isEmpty()) BigInteger.ZERO else BigInteger(body, 16)
    }

    fun toBytes(hex: String): ByteArray {
        val body = strip(hex)
        require(body.length % 2 == 0) { "odd number of hex digits" }
        return ByteArray(body.length / 2) { i ->
            ((Character.digit(body[2 * i], 16) shl 4) or Character.digit(body[2 * i + 1], 16)).toByte()
        }
    }

    fun fromBytes(bytes: ByteArray): String {
        val out = CharArray(2 + bytes.size * 2)
        out[0] = '0'
        out[1] = 'x'
        for (i in bytes.indices) {
            val b = bytes[i].toInt() and 0xff
            out[2 + 2 * i] = digits[b ushr 4]
            out[3 + 2 * i] = digits[b and 0x0f]
        }
        return String(out)
    }

    private fun strip(hex: String): String =
        if (hex.startsWith("0x") || hex.startsWith("0X")) hex.substring(2) else hex

    /** Checks the shape of an address and lower-cases it. */
    fun address(text: String): String {
        val lower = text.lowercase()
        require(lower.matches(Regex("0x[0-9a-f]{40}"))) { "not an address: $text" }
        return lower
    }
}

/** Decoding of the ERC-20 pieces the indexer reads. Written by hand; no ABI library. */
object Erc20 {
    /** keccak256("Transfer(address,address,uint256)") */
    const val TRANSFER_TOPIC = "0xddf252ad1be2c89b69c2b068fc378daa952ba7f163c4a11628f55a4df523b3ef"

    /** First four bytes of keccak256("decimals()") and keccak256("symbol()"). */
    const val DECIMALS_SELECTOR = "0x313ce567"
    const val SYMBOL_SELECTOR = "0x95d89b41"

    /**
     * Returns the transfer in [log], or null when the log is not an ERC-20 transfer.
     *
     * ERC-721 uses the same event signature with the token id as a third indexed argument, so
     * its logs have four topics and no data. Those, and any other shape, are skipped.
     */
    fun decodeTransfer(log: RawLog): Transfer? {
        if (log.topics.size != 3 || log.topics[0] != TRANSFER_TOPIC) return null
        if (log.data.length != 2 + 64) return null
        val from = addressFromWord(log.topics[1]) ?: return null
        val to = addressFromWord(log.topics[2]) ?: return null
        return Transfer(
            blockNumber = log.blockNumber,
            logIndex = log.logIndex,
            blockHash = log.blockHash,
            transactionHash = log.transactionHash,
            token = log.address,
            from = from,
            to = to,
            value = Hex.toBigInteger(log.data),
        )
    }

    /** An address is the low 20 bytes of a 32-byte word; the high 12 must be zero. */
    private fun addressFromWord(word: String): String? {
        if (word.length != 2 + 64) return null
        for (i in 2 until 26) if (word[i] != '0') return null
        return "0x" + word.substring(26)
    }

    fun decodeDecimals(result: String): Int? {
        if (result.length != 2 + 64) return null
        val value = Hex.toBigInteger(result)
        return if (value.bitLength() <= 8) value.toInt() else null
    }

    /**
     * Decodes the result of `symbol()`. The standard says `string`; a few old tokens (MKR, SAI)
     * return a zero-padded `bytes32` instead, so both are accepted.
     */
    fun decodeSymbol(result: String): String? {
        val bytes = try {
            Hex.toBytes(result)
        } catch (_: IllegalArgumentException) {
            return null
        }
        if (bytes.size == 32) return printable(bytes.takeWhile { it != 0.toByte() }.toByteArray())
        if (bytes.size < 64) return null
        val offset = BigInteger(1, bytes.copyOfRange(0, 32))
        if (offset.bitLength() > 31 || offset.toInt() + 32 > bytes.size) return null
        val start = offset.toInt()
        val length = BigInteger(1, bytes.copyOfRange(start, start + 32))
        if (length.bitLength() > 31 || start + 32 + length.toInt() > bytes.size) return null
        return printable(bytes.copyOfRange(start + 32, start + 32 + length.toInt()))
    }

    private fun printable(bytes: ByteArray): String? {
        val text = String(bytes, Charsets.UTF_8).trim()
        return text.takeIf { it.isNotEmpty() && it.length <= 32 && it.all { c -> !c.isISOControl() } }
    }

    /** Formats a raw token amount with [decimals] fractional digits, without trailing zeros. */
    fun format(value: BigInteger, decimals: Int): String {
        if (decimals == 0) return value.toString()
        val text = value.toString().padStart(decimals + 1, '0')
        val whole = text.substring(0, text.length - decimals)
        val fraction = text.substring(text.length - decimals).trimEnd('0')
        return if (fraction.isEmpty()) whole else "$whole.$fraction"
    }
}
