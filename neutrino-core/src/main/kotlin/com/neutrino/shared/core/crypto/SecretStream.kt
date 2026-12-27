package com.neutrino.shared.core.crypto

import org.bouncycastle.crypto.engines.ChaCha7539Engine
import org.bouncycastle.crypto.macs.Poly1305
import org.bouncycastle.crypto.modes.ChaCha20Poly1305
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.KeyParameter
import org.bouncycastle.crypto.params.ParametersWithIV
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.PushbackInputStream
import java.security.MessageDigest

/**
 * libsodium's `crypto_secretstream_xchacha20poly1305`, restricted to what Neutrino uses: a stream
 * of exactly **one** message, serialised as `[24-byte header][tag byte][ciphertext][16-byte MAC]`.
 *
 * Every client writes file content, encrypted metadata and the search snapshot this way (one push
 * tagged `FINAL`), and reads it ignoring the tag. One writer differs: Neutrino Photos on iOS writes
 * large files as a run of pushes of a fixed plaintext size, the last tagged `FINAL`, and records
 * that size as `chunkSize` in the encrypted metadata. [decryptChunked] reads those, as the shared
 * iOS `DriveFileCrypto.decrypt(_:dek:chunkSize:)` does.
 *
 * Unlike the other clients this works on streams. One message still means one MAC over the whole
 * file, but nothing about the construction needs the plaintext in memory at once: encryption
 * writes ciphertext as it goes, and decryption holds back the last 16 bytes (the MAC) and verifies
 * at the end. A phone uploading a 2 GB video therefore never holds 2 GB. **Decrypted output is
 * untrusted until [decrypt] returns true** — callers write it somewhere temporary and discard it
 * on failure.
 *
 * NEB1 (`neutrino/agent_docs/chunked-file-encryption.md`, #318) is the chunked format other
 * clients write: a 20-byte prefix, then a stream whose every message carries that prefix as
 * additional data. [decryptNeb1] reads it and [encryptNeb1] writes it; the AD is authenticated
 * exactly as libsodium does — `AD ‖ pad16(AD)` before the tag block, `le64(adlen)` in the lengths.
 * Its seekable form, `alg 0x02` (#352, spec §3.7), seals every chunk as its own
 * XChaCha20-Poly1305-IETF message instead, so any chunk opens alone; [Neb1Alg] picks which.
 *
 * One libsodium quirk is reproduced on purpose: the padding after the ciphertext is
 * `(0x10 - 64 + mlen) & 0xf` bytes, i.e. `mlen mod 16`, not the usual `-mlen mod 16`. It is what
 * libsodium does and therefore what the wire format is.
 */
object SecretStream {

    const val KEY_BYTES = 32
    const val HEADER_BYTES = 24
    /** Tag byte + Poly1305 MAC. */
    const val ABYTES = 17
    const val TAG_MESSAGE: Byte = 0
    const val TAG_REKEY: Byte = 2
    const val TAG_FINAL: Byte = 3

    private const val BUFFER = 64 * 1024

    fun ciphertextLength(plaintextLength: Long): Long = HEADER_BYTES + ABYTES + plaintextLength

    /** `[header][one FINAL-tagged message]` of `plaintext`. */
    fun encrypt(plaintext: ByteArray, key: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(plaintext.size + HEADER_BYTES + ABYTES)
        encrypt(ByteArrayInputStream(plaintext), out, key)
        return out.toByteArray()
    }

    /** Inverse of [encrypt], or `null` when the data does not authenticate under `key`. */
    fun decrypt(data: ByteArray, key: ByteArray): ByteArray? {
        if (data.size < HEADER_BYTES + ABYTES) return null
        val out = ByteArrayOutputStream(data.size)
        return if (decrypt(ByteArrayInputStream(data), out, key)) out.toByteArray() else null
    }

    /**
     * Streams `input` through one secretstream push into `output`. Returns the plaintext length.
     * Does not close either stream.
     */
    fun encrypt(input: InputStream, output: OutputStream, key: ByteArray, tag: Byte = TAG_FINAL): Long {
        require(key.size == KEY_BYTES) { "secretstream key must be 32 bytes" }
        val header = Sodium.randomBytes(HEADER_BYTES)
        val state = State(key, header)
        output.write(header)

        val block = ByteArray(64)
        block[0] = tag
        state.engine.processBytes(block, 0, 64, block, 0)
        state.poly.update(block, 0, 64)
        output.write(block[0].toInt())

        var mlen = 0L
        val buf = ByteArray(BUFFER)
        val cipher = ByteArray(BUFFER)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            if (n == 0) continue
            state.engine.processBytes(buf, 0, n, cipher, 0)
            state.poly.update(cipher, 0, n)
            output.write(cipher, 0, n)
            mlen += n
        }
        buf.fill(0)
        output.write(state.finish(mlen))
        return mlen
    }

    /**
     * Streams a one-message secretstream from `input`, writing plaintext to `output` as it goes.
     *
     * Returns true only when the MAC verified. On false, everything written to `output` is
     * unauthenticated and must be discarded. Does not close either stream.
     */
    fun decrypt(input: InputStream, output: OutputStream, key: ByteArray): Boolean {
        if (key.size != KEY_BYTES) return false
        val header = input.readExactly(HEADER_BYTES) ?: return false
        val state = State(key, header)

        val c0 = input.read()
        if (c0 < 0) return false
        val block = ByteArray(64)
        block[0] = c0.toByte()
        state.engine.processBytes(block, 0, 64, block, 0)
        block[0] = c0.toByte()
        state.poly.update(block, 0, 64)

        // Everything up to the last 16 bytes is ciphertext; those 16 are the MAC. The stream's
        // length is not known in advance, so the most recent 16 bytes are always held back.
        val mac = 16
        var held = ByteArray(0)
        var mlen = 0L
        val buf = ByteArray(BUFFER)
        val plain = ByteArray(BUFFER + mac)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            if (n == 0) continue
            val combined = held + buf.copyOf(n)
            val emit = combined.size - mac
            if (emit > 0) {
                state.poly.update(combined, 0, emit)
                state.engine.processBytes(combined, 0, emit, plain, 0)
                output.write(plain, 0, emit)
                mlen += emit
                held = combined.copyOfRange(emit, combined.size)
            } else {
                held = combined
            }
        }
        plain.fill(0)
        if (held.size != mac) return false
        return MessageDigest.isEqual(state.finish(mlen), held)
    }

    /**
     * Opens a stream of several messages, each `chunkSize` bytes of plaintext but the last, which
     * must be tagged `FINAL` and end the data. `null` when any chunk fails to authenticate, or the
     * stream is cut short or runs on past its final chunk.
     *
     * libsodium's `crypto_secretstream_xchacha20poly1305_pull`, message after message: each one's
     * MAC is folded into the nonce and the counter stepped, and a `REKEY` tag (or a counter that
     * wraps) derives a new key, so chunks cannot be reordered, dropped or replayed.
     */
    fun decryptChunked(data: ByteArray, key: ByteArray, chunkSize: Int): ByteArray? {
        if (key.size != KEY_BYTES || chunkSize !in 1..NEB1_MAX_CHUNK_SIZE || data.size < HEADER_BYTES + ABYTES) return null
        var subkey = Sodium.hchacha20(key, data.copyOfRange(0, 16))
        val nonce = initialNonce(data, 16)
        val out = ByteArrayOutputStream(data.size)
        var offset = HEADER_BYTES
        try {
            while (offset < data.size) {
                val end = minOf(offset + chunkSize + ABYTES, data.size)
                if (end - offset < ABYTES) return null
                val (plain, tag, mac) = pullOne(subkey, nonce, data, offset, end) ?: return null
                out.write(plain)
                val full = plain.size == chunkSize
                plain.fill(0)
                offset = end
                subkey = advance(subkey, nonce, mac, tag)
                if (tag == TAG_FINAL) return if (offset == data.size) out.toByteArray() else null
                // A short chunk that isn't the last means a re-framed stream.
                if (!full) return null
            }
            // Every chunk authenticates itself; only a missing FINAL shows a stream cut short.
            return null
        } finally {
            subkey.fill(0)
        }
    }

    // ── NEB1 ───────────────────────────────────────────────────────────────────────────────────

    /** `NEB1`: "Neutrino Encrypted Blob, format 1". */
    val NEB1_MAGIC = byteArrayOf(0x4E, 0x45, 0x42, 0x31)
    const val NEB1_DEFAULT_CHUNK_SIZE = 1 shl 20
    const val NEB1_MIN_CHUNK_SIZE = 4096
    const val NEB1_MAX_CHUNK_SIZE = 16 * 1024 * 1024
    /** The chunk size Neutrino Photos iOS writes its chunked originals with. */
    const val PHOTOS_CHUNK_SIZE = 1 shl 20
    private const val NEB1_PREFIX_BYTES = 20
    private const val NEB1_HEADER_BYTES = 44

    /** How a NEB1 blob's chunks are sealed: its header's `alg` byte (spec §3.2, §3.7). */
    enum class Neb1Alg(val byte: Byte, internal val tagBytes: Int) {
        /** Chunks of one secretstream: chunk k needs chunks 0..k-1 first. */
        SEQUENTIAL(1, ABYTES),
        /** Every chunk an independent XChaCha20-Poly1305-IETF message: any chunk opens alone. */
        SEEKABLE(2, 16);

        companion object {
            fun of(byte: Byte): Neb1Alg? = entries.firstOrNull { it.byte == byte }

            /**
             * The `alg` a writer uses for a body of this MIME type (spec §4.3): seekable for video
             * and audio, which a player scrubs through, sequential for everything else.
             */
            fun forMimeType(mimeType: String?): Neb1Alg {
                val type = mimeType?.trim()?.lowercase().orEmpty()
                return if (type.startsWith("video/") || type.startsWith("audio/")) SEEKABLE else SEQUENTIAL
            }
        }
    }

    /** What reading a NEB1 blob found. Only a malformed header may be tried as another shape. */
    sealed class Neb1Result {
        class Opened(val plaintext: ByteArray) : Neb1Result()
        object BadHeader : Neb1Result()
        object BadAuthentication : Neb1Result()
    }

    fun hasNeb1Magic(data: ByteArray): Boolean =
        data.size >= 4 && (0 until 4).all { data[it] == NEB1_MAGIC[it] }

    /** `NEB1 ‖ version ‖ alg ‖ reserved ‖ be32(chunkSize) ‖ be64(plaintextLength)`. */
    private fun neb1Prefix(chunkSize: Int, plaintextLength: Long, alg: Neb1Alg): ByteArray {
        val prefix = ByteArray(NEB1_PREFIX_BYTES)
        NEB1_MAGIC.copyInto(prefix)
        prefix[4] = 1
        prefix[5] = alg.byte
        for (i in 0 until 4) prefix[8 + i] = (chunkSize ushr (8 * (3 - i))).toByte()
        for (i in 0 until 8) prefix[12 + i] = (plaintextLength ushr (8 * (7 - i))).toByte()
        return prefix
    }

    /** Encrypts `plaintext` as NEB1 (spec §4.1; §3.7 for [Neb1Alg.SEEKABLE]). */
    fun encryptNeb1(
        plaintext: ByteArray,
        key: ByteArray,
        chunkSize: Int = NEB1_DEFAULT_CHUNK_SIZE,
        alg: Neb1Alg = Neb1Alg.SEQUENTIAL,
    ): ByteArray {
        require(key.size == KEY_BYTES) { "secretstream key must be 32 bytes" }
        require(chunkSize in NEB1_MIN_CHUNK_SIZE..NEB1_MAX_CHUNK_SIZE) { "chunk size out of range" }
        if (alg == Neb1Alg.SEEKABLE) {
            val out = ByteArrayOutputStream(NEB1_HEADER_BYTES + plaintext.size + alg.tagBytes * (plaintext.size / chunkSize + 1))
            encryptNeb1(ByteArrayInputStream(plaintext), out, key, plaintext.size.toLong(), chunkSize, alg)
            return out.toByteArray()
        }
        val count = maxOf(1, (plaintext.size + chunkSize - 1) / chunkSize)
        val prefix = neb1Prefix(chunkSize, plaintext.size.toLong(), alg)
        val header = Sodium.randomBytes(HEADER_BYTES)
        var subkey = Sodium.hchacha20(key, header.copyOfRange(0, 16))
        val nonce = initialNonce(header, 16)
        val out = ByteArrayOutputStream(NEB1_HEADER_BYTES + plaintext.size + ABYTES * count)
        out.write(prefix)
        out.write(header)
        try {
            for (index in 0 until count) {
                val from = index * chunkSize
                val chunk = plaintext.copyOfRange(from, minOf(plaintext.size, from + chunkSize))
                val tag = if (index == count - 1) TAG_FINAL else TAG_MESSAGE
                val (message, mac) = pushOne(subkey, nonce, chunk, tag, prefix)
                out.write(message)
                chunk.fill(0)
                subkey = advance(subkey, nonce, mac, tag)
            }
        } finally {
            subkey.fill(0)
        }
        return out.toByteArray()
    }

    /** A NEB1 header's numbers, once its fixed fields have checked out. */
    private class Neb1Header(val alg: Neb1Alg, val chunkSize: Int, val plaintextLength: Long) {
        val chunkCount: Long get() = maxOf(1L, (plaintextLength + chunkSize - 1) / chunkSize)
        val blobLength: Long get() = NEB1_HEADER_BYTES + plaintextLength + alg.tagBytes.toLong() * chunkCount
    }

    /** Spec §4.2 steps 1–7 over the first 44 bytes, or `null` when they are not a NEB1 header. */
    private fun parseNeb1Header(head: ByteArray): Neb1Header? {
        if (head.size < NEB1_HEADER_BYTES || !hasNeb1Magic(head)) return null
        if (head[4].toInt() != 1 || head[6].toInt() != 0 || head[7].toInt() != 0) return null
        val alg = Neb1Alg.of(head[5]) ?: return null
        var chunk = 0L
        for (i in 0 until 4) chunk = (chunk shl 8) or (head[8 + i].toLong() and 0xff)
        var length = 0L
        for (i in 0 until 8) length = (length shl 8) or (head[12 + i].toLong() and 0xff)
        if (chunk !in NEB1_MIN_CHUNK_SIZE.toLong()..NEB1_MAX_CHUNK_SIZE.toLong()) return null
        // Negative is a length over 2⁶³, which no blob can have.
        if (length < 0 || length > Long.MAX_VALUE / 2) return null
        return Neb1Header(alg, chunk.toInt(), length)
    }

    /** Decrypts a NEB1 blob (spec §4.2), checking the whole header and length before any chunk. */
    fun decryptNeb1(data: ByteArray, key: ByteArray): Neb1Result {
        if (key.size != KEY_BYTES) return Neb1Result.BadHeader
        val header = parseNeb1Header(data) ?: return Neb1Result.BadHeader
        // Anything that can't be held in one array can't be read here; the stream reader can.
        if (header.plaintextLength > Int.MAX_VALUE - NEB1_HEADER_BYTES) return Neb1Result.BadHeader
        val chunkSize = header.chunkSize
        val plainLength = header.plaintextLength.toInt()
        val count = maxOf(1, (plainLength + chunkSize - 1) / chunkSize)
        if (data.size.toLong() != header.blobLength) return Neb1Result.BadHeader
        if (header.alg == Neb1Alg.SEEKABLE) {
            val head = data.copyOfRange(0, NEB1_HEADER_BYTES)
            val out = ByteArrayOutputStream(plainLength)
            var offset = NEB1_HEADER_BYTES
            for (index in 0 until count) {
                val want = minOf(chunkSize, plainLength - index * chunkSize)
                val plain = openSeekable(key, head, index.toLong(), index == count - 1,
                    data.copyOfRange(offset, offset + want + Neb1Alg.SEEKABLE.tagBytes), want)
                    ?: return Neb1Result.BadAuthentication
                out.write(plain)
                plain.fill(0)
                offset += want + Neb1Alg.SEEKABLE.tagBytes
            }
            return Neb1Result.Opened(out.toByteArray())
        }
        val prefix = data.copyOfRange(0, NEB1_PREFIX_BYTES)
        var subkey = Sodium.hchacha20(key, data.copyOfRange(NEB1_PREFIX_BYTES, NEB1_PREFIX_BYTES + 16))
        val nonce = initialNonce(data, NEB1_PREFIX_BYTES + 16)
        val out = ByteArrayOutputStream(plainLength)
        var offset = NEB1_HEADER_BYTES
        try {
            for (index in 0 until count) {
                val want = minOf(chunkSize, plainLength - index * chunkSize)
                val (plain, tag, mac) = pullOne(subkey, nonce, data, offset, offset + want + ABYTES, prefix)
                    ?: return Neb1Result.BadAuthentication
                val expected = if (index == count - 1) TAG_FINAL else TAG_MESSAGE
                if (plain.size != want || tag != expected) return Neb1Result.BadAuthentication
                out.write(plain)
                plain.fill(0)
                offset += want + ABYTES
                subkey = advance(subkey, nonce, mac, tag)
            }
        } finally {
            subkey.fill(0)
        }
        return Neb1Result.Opened(out.toByteArray())
    }

    // ── Streaming, any shape ───────────────────────────────────────────────────────────────────

    /**
     * Streams a file body in any shape the platform writes from `input` into `output`, holding one
     * chunk at a time — the stream form of [FileCrypto.decryptFile], for downloads too large to
     * hold. Returns true only when the whole body authenticated; on false everything written to
     * `output` is unauthenticated and must be discarded. Does not close either stream.
     *
     * - **NEB1** when the first 44 bytes are a well-formed NEB1 header and, where `totalLength` is
     *   known (a response's `Content-Length`), it is the length the header implies (spec §4.2 step
     *   8). Anything else falls through to the other shapes, as the in-memory reader does. Without
     *   `totalLength` a wrong length is caught chunk by chunk instead, and fails rather than falls
     *   through — which only a v0 header that is a valid NEB1 header by chance (≈2⁻⁶⁴) could notice.
     * - **Photos-chunked** when `chunkSize` is given (from the file's metadata), or when the first
     *   message's tag is `MESSAGE`: every v0 writer tags its one message `FINAL`, so a stream that
     *   goes on past its first message is chunked, at the only size Photos writes.
     * - **v0** otherwise.
     */
    fun decryptAnyShape(
        input: InputStream,
        output: OutputStream,
        key: ByteArray,
        chunkSize: Int? = null,
        totalLength: Long? = null,
    ): Boolean {
        if (key.size != KEY_BYTES) return false
        val source = PushbackInputStream(input, NEB1_HEADER_BYTES)
        val head = source.readUpTo(NEB1_HEADER_BYTES)
        val neb1 = parseNeb1Header(head)?.takeIf { totalLength == null || totalLength < 0 || it.blobLength == totalLength }
        if (neb1 != null) return decryptNeb1Stream(source, output, key, head, neb1)
        source.unread(head)
        if (chunkSize != null && chunkSize > 0) return decryptChunked(source, output, key, chunkSize)
        if (head.size > HEADER_BYTES && firstTag(key, head) == TAG_MESSAGE) {
            return decryptChunked(source, output, key, PHOTOS_CHUNK_SIZE)
        }
        return decrypt(source, output, key)
    }

    /** The tag of the first message, decrypted without authenticating it: a hint, never a verdict. */
    private fun firstTag(key: ByteArray, head: ByteArray): Byte {
        val state = State(key, head.copyOfRange(0, HEADER_BYTES))
        val block = ByteArray(64)
        block[0] = head[HEADER_BYTES]
        state.engine.processBytes(block, 0, 64, block, 0)
        return block[0]
    }

    /** NEB1 chunk by chunk, after its header: the length check of step 8 becomes "exactly n chunks, then EOF". */
    private fun decryptNeb1Stream(
        input: InputStream,
        output: OutputStream,
        key: ByteArray,
        head: ByteArray,
        header: Neb1Header,
    ): Boolean {
        if (header.alg == Neb1Alg.SEEKABLE) {
            val tagBytes = Neb1Alg.SEEKABLE.tagBytes
            val buf = ByteArray(header.chunkSize + tagBytes)
            try {
                for (index in 0 until header.chunkCount) {
                    val want = minOf(header.chunkSize.toLong(), header.plaintextLength - index * header.chunkSize).toInt()
                    if (input.readUpTo(buf, want + tagBytes) != want + tagBytes) return false
                    val plain = openSeekable(key, head, index, index == header.chunkCount - 1,
                        buf.copyOf(want + tagBytes), want) ?: return false
                    output.write(plain)
                    plain.fill(0)
                }
                return input.read() < 0
            } finally {
                buf.fill(0)
            }
        }
        val prefix = head.copyOfRange(0, NEB1_PREFIX_BYTES)
        var subkey = Sodium.hchacha20(key, head.copyOfRange(NEB1_PREFIX_BYTES, NEB1_PREFIX_BYTES + 16))
        val nonce = initialNonce(head, NEB1_PREFIX_BYTES + 16)
        val buf = ByteArray(header.chunkSize + ABYTES)
        try {
            for (index in 0 until header.chunkCount) {
                val want = minOf(header.chunkSize.toLong(), header.plaintextLength - index * header.chunkSize).toInt()
                if (input.readUpTo(buf, want + ABYTES) != want + ABYTES) return false
                val (plain, tag, mac) = pullOne(subkey, nonce, buf, 0, want + ABYTES, prefix) ?: return false
                val expected = if (index == header.chunkCount - 1) TAG_FINAL else TAG_MESSAGE
                if (plain.size != want || tag != expected) return false
                output.write(plain)
                plain.fill(0)
                subkey = advance(subkey, nonce, mac, tag)
            }
            return input.read() < 0
        } finally {
            subkey.fill(0)
            buf.fill(0)
        }
    }

    /** The stream form of [decryptChunked]: `[header][chunkSize+17]…[≤ chunkSize+17, FINAL]`, then EOF. */
    fun decryptChunked(input: InputStream, output: OutputStream, key: ByteArray, chunkSize: Int): Boolean {
        if (key.size != KEY_BYTES || chunkSize !in 1..NEB1_MAX_CHUNK_SIZE) return false
        val header = input.readExactly(HEADER_BYTES) ?: return false
        var subkey = Sodium.hchacha20(key, header.copyOfRange(0, 16))
        val nonce = initialNonce(header, 16)
        val buf = ByteArray(chunkSize + ABYTES)
        try {
            while (true) {
                val n = input.readUpTo(buf, buf.size)
                if (n < ABYTES) return false
                val (plain, tag, mac) = pullOne(subkey, nonce, buf, 0, n) ?: return false
                output.write(plain)
                val full = plain.size == chunkSize
                plain.fill(0)
                subkey = advance(subkey, nonce, mac, tag)
                if (tag == TAG_FINAL) return input.read() < 0
                // A short chunk that isn't FINAL is a re-framed stream, or one cut short.
                if (!full || n < buf.size) return false
            }
        } finally {
            subkey.fill(0)
            buf.fill(0)
        }
    }

    /**
     * Streams `length` bytes of `input` into `output` as NEB1 (spec §4.1), one chunk at a time.
     * `length` is written into the authenticated header, so the input must supply exactly that
     * many bytes; anything else throws. Returns the ciphertext length. Does not close either stream.
     */
    fun encryptNeb1(
        input: InputStream,
        output: OutputStream,
        key: ByteArray,
        length: Long,
        chunkSize: Int = NEB1_DEFAULT_CHUNK_SIZE,
        alg: Neb1Alg = Neb1Alg.SEQUENTIAL,
    ): Long {
        require(key.size == KEY_BYTES) { "secretstream key must be 32 bytes" }
        require(chunkSize in NEB1_MIN_CHUNK_SIZE..NEB1_MAX_CHUNK_SIZE) { "chunk size out of range" }
        require(length >= 0) { "length must not be negative" }
        val header = Neb1Header(alg, chunkSize, length)
        val prefix = neb1Prefix(chunkSize, length, alg)
        if (alg == Neb1Alg.SEEKABLE) {
            val nonceBase = Sodium.randomBytes(24)
            output.write(prefix)
            output.write(nonceBase)
            val head = prefix + nonceBase
            val buf = ByteArray(chunkSize)
            try {
                for (index in 0 until header.chunkCount) {
                    val want = minOf(chunkSize.toLong(), length - index * chunkSize).toInt()
                    if (input.readUpTo(buf, want) != want) throw java.io.IOException("input ended before $length bytes")
                    output.write(sealSeekable(key, head, index, index == header.chunkCount - 1, buf.copyOf(want)))
                }
                if (input.read() >= 0) throw java.io.IOException("input longer than $length bytes")
            } finally {
                buf.fill(0)
            }
            return header.blobLength
        }
        val ssHeader = Sodium.randomBytes(HEADER_BYTES)
        var subkey = Sodium.hchacha20(key, ssHeader.copyOfRange(0, 16))
        val nonce = initialNonce(ssHeader, 16)
        output.write(prefix)
        output.write(ssHeader)
        val buf = ByteArray(chunkSize)
        try {
            for (index in 0 until header.chunkCount) {
                val want = minOf(chunkSize.toLong(), length - index * chunkSize).toInt()
                if (input.readUpTo(buf, want) != want) throw java.io.IOException("input ended before $length bytes")
                val tag = if (index == header.chunkCount - 1) TAG_FINAL else TAG_MESSAGE
                val (message, mac) = pushOne(subkey, nonce, buf.copyOf(want), tag, prefix)
                output.write(message)
                subkey = advance(subkey, nonce, mac, tag)
            }
            if (input.read() >= 0) throw java.io.IOException("input longer than $length bytes")
        } finally {
            subkey.fill(0)
            buf.fill(0)
        }
        return header.blobLength
    }

    // ── NEB1 alg 0x02: one XChaCha20-Poly1305-IETF message per chunk (spec §3.7) ────────────────

    /** Chunk `index`'s nonce: the header's 24 random bytes with be64(index) XORed into the last 8. */
    private fun seekableNonce(head: ByteArray, index: Long): ByteArray {
        val nonce = head.copyOfRange(NEB1_PREFIX_BYTES, NEB1_HEADER_BYTES)
        for (i in 0 until 8) nonce[16 + i] = (nonce[16 + i].toInt() xor (index ushr (8 * (7 - i))).toInt()).toByte()
        return nonce
    }

    /** Chunk AD: the 20-byte prefix, then 0x01 on the last chunk and 0x00 on every other. */
    private fun seekableAd(head: ByteArray, isFinal: Boolean): ByteArray =
        head.copyOfRange(0, NEB1_PREFIX_BYTES + 1).also { it[NEB1_PREFIX_BYTES] = if (isFinal) 1 else 0 }

    /**
     * libsodium's `crypto_aead_xchacha20poly1305_ietf`: an HChaCha20 subkey from the nonce's first
     * 16 bytes, then RFC 8439 ChaCha20-Poly1305 under `0x00000000 ‖ nonce[16..24]`.
     */
    private fun xchachaAead(forEncryption: Boolean, key: ByteArray, nonce: ByteArray, ad: ByteArray): ChaCha20Poly1305 {
        val subkey = Sodium.hchacha20(key, nonce.copyOfRange(0, 16))
        val iv = ByteArray(12)
        System.arraycopy(nonce, 16, iv, 4, 8)
        return ChaCha20Poly1305().apply { init(forEncryption, AEADParameters(KeyParameter(subkey), 128, iv, ad)) }
            .also { subkey.fill(0) }
    }

    private fun sealSeekable(key: ByteArray, head: ByteArray, index: Long, isFinal: Boolean, plain: ByteArray): ByteArray {
        val aead = xchachaAead(true, key, seekableNonce(head, index), seekableAd(head, isFinal))
        val out = ByteArray(aead.getOutputSize(plain.size))
        val n = aead.processBytes(plain, 0, plain.size, out, 0)
        aead.doFinal(out, n)
        plain.fill(0)
        return out
    }

    /** Opens chunk `index` of an `alg 0x02` blob, which must carry exactly `want` bytes, or `null`. */
    private fun openSeekable(key: ByteArray, head: ByteArray, index: Long, isFinal: Boolean, chunk: ByteArray, want: Int): ByteArray? {
        if (chunk.size != want + Neb1Alg.SEEKABLE.tagBytes) return null
        val aead = xchachaAead(false, key, seekableNonce(head, index), seekableAd(head, isFinal))
        val out = ByteArray(aead.getOutputSize(chunk.size))
        return try {
            val n = aead.processBytes(chunk, 0, chunk.size, out, 0)
            val total = n + aead.doFinal(out, n)
            if (total == want) out.copyOf(total) else null
        } catch (_: org.bouncycastle.crypto.InvalidCipherTextException) {
            null
        } finally {
            out.fill(0)
        }
    }

    /**
     * Any chunk of an `alg 0x02` blob, in any order (spec §3.7), for a player that seeks. Every byte
     * it hands on has been authenticated. [key] is used in place: the caller owns it and clears it.
     */
    class SeekableBlob private constructor(private val head: ByteArray, private val header: Neb1Header, private val key: ByteArray) {
        val chunkSize: Int get() = header.chunkSize
        val plaintextLength: Long get() = header.plaintextLength
        val chunkCount: Long get() = header.chunkCount

        /** Where chunk `index` starts in the blob. */
        fun offsetOf(index: Long): Long = NEB1_HEADER_BYTES + index * (chunkSize.toLong() + Neb1Alg.SEEKABLE.tagBytes)
        fun plaintextLengthOf(index: Long): Int = minOf(chunkSize.toLong(), plaintextLength - index * chunkSize).toInt()
        fun sealedLengthOf(index: Long): Int = plaintextLengthOf(index) + Neb1Alg.SEEKABLE.tagBytes

        /** Chunk `index` from its bytes in the blob, or `null` when they don't authenticate there. */
        fun open(index: Long, sealed: ByteArray): ByteArray? {
            require(index in 0 until chunkCount) { "no chunk $index" }
            return openSeekable(key, head, index, index == chunkCount - 1, sealed, plaintextLengthOf(index))
        }

        companion object {
            /** How much of the blob [of] needs. */
            const val HEADER_BYTES = NEB1_HEADER_BYTES

            /** `null` unless `head` starts a seekable blob that is exactly `totalLength` long. */
            fun of(head: ByteArray, totalLength: Long, key: ByteArray): SeekableBlob? {
                if (key.size != KEY_BYTES) return null
                val header = parseNeb1Header(head) ?: return null
                if (header.alg != Neb1Alg.SEEKABLE || header.blobLength != totalLength) return null
                return SeekableBlob(head.copyOf(NEB1_HEADER_BYTES), header, key)
            }
        }
    }

    // ── One message at a time ──────────────────────────────────────────────────────────────────

    /** Counter 1 (LE32) followed by the header's last 8 bytes, which sit at `data[at, at+8)`. */
    private fun initialNonce(data: ByteArray, at: Int): ByteArray {
        val nonce = ByteArray(12)
        Sodium.putLe32(nonce, 0, 1)
        System.arraycopy(data, at, nonce, 4, 8)
        return nonce
    }

    /**
     * libsodium's state step after each message: the MAC into the nonce, the counter up, and a
     * rekey on a `REKEY` tag or a wrapped counter. Returns the (possibly new) subkey.
     */
    private fun advance(subkey: ByteArray, nonce: ByteArray, mac: ByteArray, tag: Byte): ByteArray {
        for (i in 0 until 8) nonce[4 + i] = (nonce[4 + i].toInt() xor mac[i].toInt()).toByte()
        for (i in 0 until 4) {
            nonce[i] = (nonce[i] + 1).toByte()
            if (nonce[i].toInt() != 0) break
        }
        val counterWrapped = nonce[0].toInt() == 0 && nonce[1].toInt() == 0 && nonce[2].toInt() == 0 && nonce[3].toInt() == 0
        return if (tag.toInt() and TAG_REKEY.toInt() != 0 || counterWrapped) rekey(subkey, nonce) else subkey
    }

    /** Poly1305 over the additional data, padded to 16, as libsodium does before the tag block. */
    private fun authenticateAd(poly: Poly1305, ad: ByteArray) {
        if (ad.isEmpty()) return
        poly.update(ad, 0, ad.size)
        val pad = (0x10 - ad.size) and 0xf
        if (pad > 0) poly.update(ByteArray(pad), 0, pad)
    }

    /** One message: `[tag][ciphertext][MAC]` of `plain`, and its MAC. */
    private fun pushOne(subkey: ByteArray, nonce: ByteArray, plain: ByteArray, tag: Byte, ad: ByteArray): Pair<ByteArray, ByteArray> {
        val engine = ChaCha7539Engine()
        engine.init(true, ParametersWithIV(KeyParameter(subkey), nonce.copyOf()))
        val poly = Poly1305()
        val block0 = ByteArray(64)
        engine.processBytes(ByteArray(64), 0, 64, block0, 0)
        poly.init(KeyParameter(block0.copyOfRange(0, 32)))
        block0.fill(0)
        authenticateAd(poly, ad)

        val block = ByteArray(64)
        block[0] = tag
        engine.processBytes(block, 0, 64, block, 0)
        poly.update(block, 0, 64)

        val cipher = ByteArray(plain.size)
        engine.processBytes(plain, 0, plain.size, cipher, 0)
        poly.update(cipher, 0, cipher.size)
        val pad = cipher.size and 0xf
        if (pad > 0) poly.update(ByteArray(pad), 0, pad)
        val lengths = ByteArray(16)
        putLe64(lengths, 0, ad.size.toLong())
        putLe64(lengths, 8, 64L + cipher.size)
        poly.update(lengths, 0, 16)
        val mac = ByteArray(16).also { poly.doFinal(it, 0) }
        return Pair(byteArrayOf(block[0]) + cipher + mac, mac)
    }

    /** One message of `data[from, to)`: its plaintext, its tag and its MAC, or `null`. */
    private fun pullOne(
        subkey: ByteArray,
        nonce: ByteArray,
        data: ByteArray,
        from: Int,
        to: Int,
        ad: ByteArray = ByteArray(0),
    ): Triple<ByteArray, Byte, ByteArray>? {
        val engine = ChaCha7539Engine()
        engine.init(true, ParametersWithIV(KeyParameter(subkey), nonce.copyOf()))
        val poly = Poly1305()
        val block0 = ByteArray(64)
        engine.processBytes(ByteArray(64), 0, 64, block0, 0)
        poly.init(KeyParameter(block0.copyOfRange(0, 32)))
        block0.fill(0)
        authenticateAd(poly, ad)

        val block = ByteArray(64)
        block[0] = data[from]
        engine.processBytes(block, 0, 64, block, 0)
        val tag = block[0]
        block[0] = data[from]
        poly.update(block, 0, 64)

        val mlen = to - from - ABYTES
        val cStart = from + 1
        poly.update(data, cStart, mlen)
        val pad = (mlen and 0xf)
        if (pad > 0) poly.update(ByteArray(pad), 0, pad)
        val lengths = ByteArray(16)
        putLe64(lengths, 0, ad.size.toLong())
        putLe64(lengths, 8, 64L + mlen)
        poly.update(lengths, 0, 16)
        val mac = ByteArray(16).also { poly.doFinal(it, 0) }
        if (!MessageDigest.isEqual(mac, data.copyOfRange(cStart + mlen, to))) return null

        val plain = ByteArray(mlen)
        engine.processBytes(data, cStart, mlen, plain, 0)
        return Triple(plain, tag, mac)
    }

    /** `crypto_secretstream_xchacha20poly1305_rekey`: a new key and nonce tail from the stream, counter back to 1. */
    private fun rekey(subkey: ByteArray, nonce: ByteArray): ByteArray {
        val material = ByteArray(KEY_BYTES + 8)
        System.arraycopy(subkey, 0, material, 0, KEY_BYTES)
        System.arraycopy(nonce, 4, material, KEY_BYTES, 8)
        val engine = ChaCha7539Engine()
        engine.init(true, ParametersWithIV(KeyParameter(subkey), nonce.copyOf()))
        engine.processBytes(material, 0, material.size, material, 0)
        System.arraycopy(material, KEY_BYTES, nonce, 4, 8)
        Sodium.putLe32(nonce, 0, 1)
        subkey.fill(0)
        return material.copyOfRange(0, KEY_BYTES).also { material.fill(0) }
    }

    /** The per-message state after `init_push` / `init_pull`, positioned at block 1. */
    private class State(key: ByteArray, header: ByteArray) {
        val engine = ChaCha7539Engine()
        val poly = Poly1305()

        init {
            val subkey = Sodium.hchacha20(key, header.copyOfRange(0, 16))
            // nonce = counter (LE32, starts at 1) || header[16..24]
            val nonce = ByteArray(12)
            Sodium.putLe32(nonce, 0, 1)
            System.arraycopy(header, 16, nonce, 4, 8)
            engine.init(true, ParametersWithIV(KeyParameter(subkey), nonce))
            subkey.fill(0)
            // Block 0 of the keystream is the one-time Poly1305 key.
            val block0 = ByteArray(64)
            engine.processBytes(ByteArray(64), 0, 64, block0, 0)
            poly.init(KeyParameter(block0.copyOfRange(0, 32)))
            block0.fill(0)
            // No additional data, so neither it nor its padding is authenticated.
        }

        /** Padding, the two lengths, and the MAC. */
        fun finish(mlen: Long): ByteArray {
            val pad = (mlen and 0xf).toInt()
            if (pad > 0) poly.update(ByteArray(pad), 0, pad)
            val lengths = ByteArray(16)
            putLe64(lengths, 0, 0L)
            putLe64(lengths, 8, 64L + mlen)
            poly.update(lengths, 0, 16)
            return ByteArray(16).also { poly.doFinal(it, 0) }
        }
    }

    private fun putLe64(b: ByteArray, off: Int, v: Long) {
        for (i in 0 until 8) b[off + i] = (v ushr (8 * i)).toByte()
    }

    /** Reads until `n` bytes or EOF; the result is shorter than `n` only at EOF. */
    private fun InputStream.readUpTo(n: Int): ByteArray {
        val out = ByteArray(n)
        return out.copyOf(readUpTo(out, n))
    }

    private fun InputStream.readUpTo(into: ByteArray, n: Int): Int {
        var read = 0
        while (read < n) {
            val r = read(into, read, n - read)
            if (r < 0) break
            read += r
        }
        return read
    }

    private fun InputStream.readExactly(n: Int): ByteArray? {
        val out = ByteArray(n)
        var read = 0
        while (read < n) {
            val r = read(out, read, n - read)
            if (r < 0) return null
            read += r
        }
        return out
    }
}
