package com.neutrino.shared.core.api

import com.neutrino.shared.core.FakeServer
import com.neutrino.shared.core.crypto.B64
import com.neutrino.shared.core.crypto.FileCrypto
import com.neutrino.shared.core.crypto.Sodium
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

/**
 * Fan-out after an encrypted upload (neutrino#321, #361): the DEK is sealed to every key recipient
 * the server names for the file's folder, and nothing about it can fail the upload.
 */
class FolderKeyRecipientsTest {
    private lateinit var fake: FakeServer
    private lateinit var api: NeutrinoApi

    @Before
    fun setUp() = runBlocking {
        fake = FakeServer()
        api = fake.client()
        api.auth.login(fake.email, fake.password)
    }

    @After
    fun tearDown() = fake.shutdown()

    private fun storeFile(id: String, folderId: String?) {
        fake.files[id] = FakeServer.StoredFile(
            id = id, name = "$id.txt", folderId = folderId, mimeType = "text/plain", blob = ByteArray(0),
            encryptedMetadata = "m", thumbnail = null, importSource = null, createdAt = null,
        )
    }

    @Test
    fun sealsTheDekToEachRecipientSoEachCanOpenIt() = runBlocking {
        val agent = Sodium.boxKeyPair()
        val link = Sodium.boxKeyPair()
        fake.keyRecipients["reports"] = listOf(
            Triple("pat:t1", "agent", B64.encode(agent.publicKey)),
            Triple("guest:l1", "link", B64.encode(link.publicKey)),
        )
        storeFile("f1", "reports")
        val dek = FileCrypto.generateDek()

        assertEquals(2, api.sealToFolderRecipients("f1", dek, "reports"))

        val agentCopy = fake.keyRefs["f1"]!!["pat:t1"]!!
        assertEquals(1, agentCopy.second)
        assertArrayEquals(dek, FileCrypto.openSealedDek(agentCopy.first, agent.secretKey))
        assertArrayEquals(dek, FileCrypto.openSealedDek(fake.keyRefs["f1"]!!["guest:l1"]!!.first, link.secretKey))
    }

    @Test
    fun aRefusedRecipientDoesNotStopTheOthers() = runBlocking {
        val ok = Sodium.boxKeyPair()
        fake.keyRecipients["reports"] = listOf(
            Triple("pat:bad", "agent", "not-a-key"),
            Triple("pat:ok", "agent", B64.encode(ok.publicKey)),
        )
        storeFile("f1", "reports")
        assertEquals(1, api.sealToFolderRecipients("f1", FileCrypto.generateDek(), "reports"))
        assertNull(fake.keyRefs["f1"]!!["pat:bad"])
    }

    @Test
    fun nothingIsAskedForAFileAtTheRootAndABatchAsksOncePerFolder() = runBlocking {
        assertEquals(0, api.sealToFolderRecipients("f0", FileCrypto.generateDek(), null))
        fake.keyRecipients["reports"] = emptyList()
        repeat(3) { api.sealToFolderRecipients("f$it", FileCrypto.generateDek(), "reports") }
        assertEquals(1, fake.requestLog.count { it.contains("/key-recipients") })

        api.clock = { System.currentTimeMillis() + 61_000 }
        api.sealToFolderRecipients("f9", FileCrypto.generateDek(), "reports")
        assertEquals(2, fake.requestLog.count { it.contains("/key-recipients") })
    }

    @Test
    fun aServerErrorIsNotFatal() = runBlocking {
        fake.shutdown()
        assertEquals(0, api.sealToFolderRecipients("f1", FileCrypto.generateDek(), "reports"))
    }
}
