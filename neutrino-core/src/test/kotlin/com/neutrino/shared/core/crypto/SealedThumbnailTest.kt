package com.neutrino.shared.core.crypto

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test
import java.util.Base64

class SealedThumbnailTest {
    /** Sealed by the web (`sealed_thumbnail_vectors.json`, copied from neutrino, the only editable copy). */
    @Test
    fun opensWhatTheWebSealed() {
        val text = javaClass.getResource("/sealed_thumbnail_vectors.json")!!.readText()
        val vectors = Json.parseToJsonElement(text).jsonObject.getValue("vectors").jsonArray
        assertEquals(2, vectors.size)
        for (v in vectors) {
            fun bytes(name: String) = Base64.getDecoder().decode(v.jsonObject.getValue(name).jsonPrimitive.content)
            assertArrayEquals(bytes("image"), SealedThumbnail.open(bytes("sealed"), bytes("key")))
            assertThrows(FileCrypto.CryptoException::class.java) { SealedThumbnail.open(bytes("sealed"), FileCrypto.generateDek()) }
        }
    }

    @Test
    fun opensWhatItSealsAndLeavesOtherPicturesAlone() {
        val image = byteArrayOf(-1, -40, -1, 9)
        val dek = FileCrypto.generateDek()
        assertArrayEquals(image, SealedThumbnail.open(SealedThumbnail.seal(image, dek), dek))
        assertFalse(SealedThumbnail.isSealed(image))
    }
}
