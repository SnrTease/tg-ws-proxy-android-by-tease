package com.tgwsproxy.android.core

import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.math.abs

/** Streaming AES-CTR (128-bit big-endian counter), equivalent to cryptography's CTR encryptor. */
class AesCtr(key: ByteArray, iv: ByteArray) {
    private val cipher: Cipher = Cipher.getInstance("AES/CTR/NoPadding").apply {
        init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
    }

    fun update(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): ByteArray {
        if (length == 0) return EMPTY
        val out = ByteArray(length)
        val n = cipher.update(data, offset, length, out, 0)
        check(n == length) { "AES-CTR returned $n of $length bytes" }
        return out
    }

    /** Decrypts/encrypts bytes directly in [data] without allocating a new array. */
    fun updateInPlace(data: ByteArray, offset: Int = 0, length: Int = data.size - offset) {
        if (length == 0) return
        val n = cipher.update(data, offset, length, data, offset)
        check(n == length) { "AES-CTR returned $n of $length bytes" }
    }

    companion object {
        private val EMPTY = ByteArray(0)
    }
}

/** Port of bridge.CryptoCtx. */
class CryptoCtx(
    val cltDec: AesCtr, // decrypt from client
    val cltEnc: AesCtr, // encrypt to client
    val tgEnc: AesCtr,  // encrypt to telegram
    val tgDec: AesCtr,  // decrypt from telegram
)

class HandshakeResult(
    val dc: Int,
    val isMedia: Boolean,
    val protoTag: Int,
    val decPrekeyAndIv: ByteArray,
)

/** Port of the obfuscated2 handshake helpers from proxy/tg_ws_proxy.py. */
object Obfuscation {
    private val rng = SecureRandom()

    private fun sha256(vararg parts: ByteArray): ByteArray {
        val md = MessageDigest.getInstance("SHA-256")
        for (p in parts) md.update(p)
        return md.digest()
    }

    fun randomBytes(n: Int): ByteArray = ByteArray(n).also { rng.nextBytes(it) }

    fun tryHandshake(handshake: ByteArray, secret: ByteArray): HandshakeResult? {
        require(handshake.size == Mtproto.HANDSHAKE_LEN)
        val s = Mtproto.SKIP_LEN
        val prekeyAndIv = handshake.copyOfRange(s, s + Mtproto.PREKEY_LEN + Mtproto.IV_LEN)
        val decKey = sha256(prekeyAndIv.copyOfRange(0, Mtproto.PREKEY_LEN), secret)
        val decIv = prekeyAndIv.copyOfRange(Mtproto.PREKEY_LEN, Mtproto.PREKEY_LEN + Mtproto.IV_LEN)
        val decrypted = AesCtr(decKey, decIv).update(handshake)

        val tag = readIntBE(decrypted, Mtproto.PROTO_TAG_POS)
        if (tag !in Mtproto.PROTO_TAGS) return null

        val p = Mtproto.DC_IDX_POS
        val dcIdx = (((decrypted[p + 1].toInt() and 0xFF) shl 8) or (decrypted[p].toInt() and 0xFF)).toShort().toInt()
        return HandshakeResult(abs(dcIdx), dcIdx < 0, tag, prekeyAndIv)
    }

    fun generateRelayInit(protoTag: Int, dcIdx: Int): ByteArray {
        var rnd: ByteArray
        while (true) {
            rnd = randomBytes(Mtproto.HANDSHAKE_LEN)
            if ((rnd[0].toInt() and 0xFF) == Mtproto.RESERVED_FIRST_BYTE) continue
            if (readIntBE(rnd, 0) in Mtproto.RESERVED_STARTS) continue
            if (readIntBE(rnd, 4) == 0) continue
            break
        }
        val s = Mtproto.SKIP_LEN
        val encKey = rnd.copyOfRange(s, s + Mtproto.PREKEY_LEN)
        val encIv = rnd.copyOfRange(s + Mtproto.PREKEY_LEN, s + Mtproto.PREKEY_LEN + Mtproto.IV_LEN)
        val encryptedFull = AesCtr(encKey, encIv).update(rnd)

        val tailPlain = ByteArray(8)
        writeIntBE(tailPlain, 0, protoTag)
        tailPlain[4] = dcIdx.toByte()
        tailPlain[5] = (dcIdx shr 8).toByte()
        val r2 = randomBytes(2)
        tailPlain[6] = r2[0]
        tailPlain[7] = r2[1]

        val result = rnd.copyOf()
        for (i in 0 until 8) {
            val keystream = (encryptedFull[56 + i].toInt() xor rnd[56 + i].toInt())
            result[Mtproto.PROTO_TAG_POS + i] = (tailPlain[i].toInt() xor keystream).toByte()
        }
        return result
    }

    fun buildCryptoCtx(clientDecPrekeyIv: ByteArray, secret: ByteArray, relayInit: ByteArray): CryptoCtx {
        val P = Mtproto.PREKEY_LEN
        val I = Mtproto.IV_LEN
        val s = Mtproto.SKIP_LEN

        val cltDecKey = sha256(clientDecPrekeyIv.copyOfRange(0, P), secret)
        val cltDecIv = clientDecPrekeyIv.copyOfRange(P, P + I)

        val cltEncPrekeyIv = clientDecPrekeyIv.reversedArray()
        val cltEncKey = sha256(cltEncPrekeyIv.copyOfRange(0, P), secret)
        val cltEncIv = cltEncPrekeyIv.copyOfRange(P, P + I)

        val cltDec = AesCtr(cltDecKey, cltDecIv)
        val cltEnc = AesCtr(cltEncKey, cltEncIv)
        // fast-forward client decryptor past the 64-byte init
        cltDec.update(Mtproto.ZERO_64)

        // relay side: standard obfuscation (no secret hash, raw key)
        val relayEncKey = relayInit.copyOfRange(s, s + P)
        val relayEncIv = relayInit.copyOfRange(s + P, s + P + I)
        val relayDecPrekeyIv = relayInit.copyOfRange(s, s + P + I).reversedArray()
        val relayDecKey = relayDecPrekeyIv.copyOfRange(0, Mtproto.KEY_LEN)
        val relayDecIv = relayDecPrekeyIv.copyOfRange(Mtproto.KEY_LEN, Mtproto.KEY_LEN + I)

        val tgEnc = AesCtr(relayEncKey, relayEncIv)
        val tgDec = AesCtr(relayDecKey, relayDecIv)
        tgEnc.update(Mtproto.ZERO_64)

        return CryptoCtx(cltDec, cltEnc, tgEnc, tgDec)
    }
}

/** Simple growable byte buffer with cheap consumption from the front. */
internal class ByteBuf(initial: Int = 4096) {
    private var buf = ByteArray(initial)
    private var start = 0
    private var end = 0

    val size: Int get() = end - start

    fun append(data: ByteArray) {
        if (end + data.size > buf.size) {
            val len = size
            if (len + data.size <= buf.size) {
                System.arraycopy(buf, start, buf, 0, len)
            } else {
                val nb = ByteArray(maxOf(buf.size * 2, len + data.size))
                System.arraycopy(buf, start, nb, 0, len)
                buf = nb
            }
            start = 0
            end = len
        }
        System.arraycopy(data, 0, buf, end, data.size)
        end += data.size
    }

    operator fun get(i: Int): Int = buf[start + i].toInt() and 0xFF

    fun slice(from: Int, to: Int): ByteArray = buf.copyOfRange(start + from, start + to)

    fun consume(n: Int) {
        start += n
        if (start == end) {
            start = 0
            end = 0
        }
    }

    fun clear() {
        start = 0
        end = 0
    }
}

/**
 * Port of bridge.MsgSplitter: splits the client TCP stream into individual
 * MTProto transport packets so each can be sent as a separate WS frame.
 */
class MsgSplitter(private val proto: Int) {
    private val cipherBuf = ByteBuf()
    private val plainBuf = ByteBuf()
    private var disabled = false

    fun split(chunk: ByteArray, plain: ByteArray): List<ByteArray> {
        if (chunk.isEmpty()) return emptyList()
        if (disabled) return listOf(chunk)

        cipherBuf.append(chunk)
        plainBuf.append(plain)

        val parts = ArrayList<ByteArray>(2)
        var offset = 0
        val bufLen = cipherBuf.size
        while (offset < bufLen) {
            val packetLen = nextPacketLen(offset, bufLen - offset)
            if (packetLen < 0) break
            if (packetLen == 0L) {
                parts.add(cipherBuf.slice(offset, bufLen))
                offset = bufLen
                disabled = true
                break
            }
            val len = packetLen.toInt()
            parts.add(cipherBuf.slice(offset, offset + len))
            offset += len
        }
        if (offset > 0) {
            cipherBuf.consume(offset)
            plainBuf.consume(offset)
        }
        return parts
    }

    fun flush(): List<ByteArray> {
        if (cipherBuf.size == 0) return emptyList()
        val tail = cipherBuf.slice(0, cipherBuf.size)
        cipherBuf.clear()
        plainBuf.clear()
        return listOf(tail)
    }

    /** -1 = need more data, 0 = unparseable (disable splitting), >0 = packet length. */
    private fun nextPacketLen(offset: Int, avail: Int): Long {
        if (avail <= 0) return -1
        return when (proto) {
            Mtproto.PROTO_ABRIDGED -> nextAbridgedLen(offset, avail)
            Mtproto.PROTO_INTERMEDIATE, Mtproto.PROTO_PADDED_INTERMEDIATE -> nextIntermediateLen(offset, avail)
            else -> 0
        }
    }

    private fun nextAbridgedLen(offset: Int, avail: Int): Long {
        val first = plainBuf[offset]
        val payloadLen: Long
        val headerLen: Int
        if (first == 0x7F || first == 0xFF) {
            if (avail < 4) return -1
            payloadLen = (plainBuf[offset + 1].toLong() or
                (plainBuf[offset + 2].toLong() shl 8) or
                (plainBuf[offset + 3].toLong() shl 16)) * 4
            headerLen = 4
        } else {
            payloadLen = (first and 0x7F).toLong() * 4
            headerLen = 1
        }
        if (payloadLen <= 0) return 0
        val packetLen = headerLen + payloadLen
        if (avail < packetLen) return -1
        return packetLen
    }

    private fun nextIntermediateLen(offset: Int, avail: Int): Long {
        if (avail < 4) return -1
        val v = plainBuf[offset].toLong() or
            (plainBuf[offset + 1].toLong() shl 8) or
            (plainBuf[offset + 2].toLong() shl 16) or
            (plainBuf[offset + 3].toLong() shl 24)
        val payloadLen = v and 0x7FFFFFFF
        if (payloadLen <= 0) return 0
        val packetLen = 4 + payloadLen
        if (avail < packetLen) return -1
        return packetLen
    }
}
