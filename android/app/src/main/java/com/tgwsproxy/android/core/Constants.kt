package com.tgwsproxy.android.core

/** MTProto obfuscated2 constants (port of proxy/utils.py). */
object Mtproto {
    val ZERO_64 = ByteArray(64)
    const val HANDSHAKE_LEN = 64
    const val SKIP_LEN = 8
    const val PREKEY_LEN = 32
    const val KEY_LEN = 32
    const val IV_LEN = 16
    const val PROTO_TAG_POS = 56
    const val DC_IDX_POS = 60

    // Protocol tags, read as big-endian ints from the 4 tag bytes.
    const val PROTO_ABRIDGED = 0xEFEFEFEF.toInt()
    const val PROTO_INTERMEDIATE = 0xEEEEEEEE.toInt()
    const val PROTO_PADDED_INTERMEDIATE = 0xDDDDDDDD.toInt()

    val PROTO_TAGS = setOf(PROTO_ABRIDGED, PROTO_INTERMEDIATE, PROTO_PADDED_INTERMEDIATE)

    const val RESERVED_FIRST_BYTE = 0xEF
    val RESERVED_STARTS = setOf(
        0x48454144, // HEAD
        0x504F5354, // POST
        0x47455420, // "GET "
        0xEEEEEEEE.toInt(),
        0xDDDDDDDD.toInt(),
        0x16030102,
        0x4F505449, // OPTI
    )
}

/** Telegram datacenter addresses (port of proxy/utils.py). */
object TgDc {
    val DEFAULT_IPS: Map<Int, String> = linkedMapOf(
        1 to "149.154.175.50",
        2 to "149.154.167.51",
        3 to "149.154.175.100",
        4 to "149.154.167.91",
        5 to "149.154.171.5",
        203 to "91.105.192.100",
    )

    val TEST_IPS: Map<Int, String> = linkedMapOf(
        1 to "149.154.175.10",
        2 to "149.154.167.40",
        3 to "149.154.175.117",
    )

    const val WS_PATH = "/apiws"
    const val WS_PATH_TEST = "/apiws_test"

    /** SNI used for the domain-fronting attempt when connecting to a DC IP. */
    const val FRONTING_SNI = "sprinthost.ru"

    fun wsDomains(dcIn: Int, isMedia: Boolean): List<String> {
        val dc = if (dcIn == 203) 2 else dcIn
        if (!isMedia) return listOf("kws$dc.web.telegram.org")
        return listOf("kws$dc-1.web.telegram.org", "kws$dc.web.telegram.org")
    }

    val DEFAULT_DC_REDIRECTS: Map<Int, String> = linkedMapOf(
        2 to "149.154.167.220",
        4 to "149.154.167.220",
    )
}

internal fun readIntBE(b: ByteArray, off: Int): Int =
    ((b[off].toInt() and 0xFF) shl 24) or
        ((b[off + 1].toInt() and 0xFF) shl 16) or
        ((b[off + 2].toInt() and 0xFF) shl 8) or
        (b[off + 3].toInt() and 0xFF)

internal fun readIntLE(b: ByteArray, off: Int): Int =
    (b[off].toInt() and 0xFF) or
        ((b[off + 1].toInt() and 0xFF) shl 8) or
        ((b[off + 2].toInt() and 0xFF) shl 16) or
        ((b[off + 3].toInt() and 0xFF) shl 24)

internal fun writeIntBE(b: ByteArray, off: Int, v: Int) {
    b[off] = (v ushr 24).toByte()
    b[off + 1] = (v ushr 16).toByte()
    b[off + 2] = (v ushr 8).toByte()
    b[off + 3] = v.toByte()
}

fun humanBytes(n: Long): String {
    var v = n.toDouble()
    for (unit in arrayOf("B", "KB", "MB", "GB")) {
        if (kotlin.math.abs(v) < 1024) return String.format(java.util.Locale.US, "%.1f%s", v, unit)
        v /= 1024
    }
    return String.format(java.util.Locale.US, "%.1fTB", v)
}

fun ByteArray.toHex(): String {
    val sb = StringBuilder(size * 2)
    for (b in this) {
        val v = b.toInt() and 0xFF
        sb.append("0123456789abcdef"[v ushr 4]).append("0123456789abcdef"[v and 0xF])
    }
    return sb.toString()
}

fun String.hexToBytes(): ByteArray {
    require(length % 2 == 0) { "odd hex length" }
    return ByteArray(length / 2) { i ->
        val hi = Character.digit(this[i * 2], 16)
        val lo = Character.digit(this[i * 2 + 1], 16)
        require(hi >= 0 && lo >= 0) { "invalid hex" }
        ((hi shl 4) or lo).toByte()
    }
}
