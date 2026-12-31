package com.neutrino.shared.core.crypto

/**
 * A file's cover thumbnail, sealed with the file's own key so the server can't see it
 * (`neutrino/agent_docs/sealed-thumbnails.md`): the letters `NTH1`, then what
 * [FileCrypto.encryptFile] makes of the image.
 */
object SealedThumbnail {
    private val MAGIC = "NTH1".toByteArray(Charsets.US_ASCII)

    /** Whether [bytes] are a sealed thumbnail, not a picture anyone can open. */
    fun isSealed(bytes: ByteArray): Boolean = bytes.size > MAGIC.size && MAGIC.indices.all { bytes[it] == MAGIC[it] }

    fun seal(image: ByteArray, dek: ByteArray): ByteArray = MAGIC + FileCrypto.encryptFile(image, dek)

    /** Throws [FileCrypto.CryptoException] for a thumbnail this key doesn't open. */
    fun open(sealed: ByteArray, dek: ByteArray): ByteArray {
        if (!isSealed(sealed)) throw FileCrypto.CryptoException("Not a sealed thumbnail.")
        return FileCrypto.decryptFile(sealed.copyOfRange(MAGIC.size, sealed.size), dek)
    }
}
