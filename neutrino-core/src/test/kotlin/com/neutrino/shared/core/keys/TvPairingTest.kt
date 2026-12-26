package com.neutrino.shared.core.keys

import com.neutrino.shared.core.FakeServer
import com.neutrino.shared.core.MemorySessionStore
import com.neutrino.shared.core.api.ApiException
import com.neutrino.shared.core.api.AuthClient
import com.neutrino.shared.core.api.NeutrinoApi
import com.neutrino.shared.core.api.NeutrinoApps
import com.neutrino.shared.core.api.RetryPolicy
import com.neutrino.shared.core.crypto.B64
import com.neutrino.shared.core.crypto.FileCrypto
import com.neutrino.shared.core.crypto.Sodium
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** The TV's half of setup, over real sockets and against [FakeServer]. The phone's half is played here by hand. */
class TvPairingTest {

    private lateinit var fake: FakeServer
    private val opened = LinkedBlockingQueue<TvPairing.Opened>()
    private lateinit var listener: TvPairingListener
    private val http = OkHttpClient()
    private val pair = Sodium.boxKeyPair()

    @Before
    fun setUp() {
        fake = FakeServer()
        fake.publishedKeys[fake.userId] = mutableListOf(FakeServer.Published(B64.encode(pair.publicKey), 1))
        listener = TvPairingListener { opened += it }
    }

    @After
    fun tearDown() {
        listener.close()
        fake.shutdown()
    }

    private fun offer() = listener.offer(NeutrinoApps.photosTv.oauthClientId, "Den TV", listOf("127.0.0.1"))

    private fun ring(userId: String = fake.userId, version: Int = 1, secret: ByteArray = pair.secretKey) = Keyring.fromKeyPair(userId, secret, version)

    private fun sealed(offer: TvPairing.Offer, keyring: Keyring = ring(), nonce: String = offer.n): String {
        val body = """{"v":1,"n":"$nonce","server":"${fake.url}","code":"the-code","keyring":${KeyringCodec.encodeJson(keyring)}}"""
        val ct = B64.encode(Sodium.boxSeal(body.toByteArray(), B64.decode(offer.pk)!!))
        return """{"t":"neutrino-tv-response","v":1,"ct":"$ct"}"""
    }

    private fun post(offer: TvPairing.Offer, body: String, path: String = "/pair"): Int =
        http.newCall(Request.Builder().url("http://${offer.addr.single()}$path").post(body.toRequestBody("application/json".toMediaType())).build())
            .execute().use { it.code }

    private fun received() = opened.poll(5, TimeUnit.SECONDS)!!

    private inner class Tv {
        val sessions = MemorySessionStore()
        val auth = AuthClient(NeutrinoApps.photosTv, http, sessions, "https://elsewhere.example") { "Den TV — Neutrino Photos TV" }
        val api = NeutrinoApi(http, auth)
        val rings = InMemoryKeyringStore()
        val keys = KeyManager(api, rings, DeviceKeyCheck(api, rings))
    }

    private suspend fun signIn(o: TvPairing.Opened) = TvPairing.signIn(o, NeutrinoApps.photosTv, http) { "Den TV — Neutrino Photos TV" }

    @Test
    fun aPhonesReplySetsUpTheTvOnlyOnceConfirmed() = runBlocking {
        val offer = offer()
        assertEquals(204, post(offer, sealed(offer)))
        val pending = signIn(received())
        assertEquals(fake.email, pending.email)
        assertEquals("Den TV - Neutrino Photos TV", fake.tokenDeviceName)

        val tv = Tv()
        assertFalse(tv.auth.isSignedIn)
        pending.confirm(tv.auth, tv.keys)
        assertEquals(fake.userId, tv.auth.userId)
        assertEquals(fake.url, tv.auth.serverUrl)
        assertTrue(tv.rings.load(fake.userId)!!.active!!.secretKey.contentEquals(pair.secretKey))
        assertTrue(fake.revokedRefreshTokens.isEmpty())
    }

    @Test
    fun theOfferCarriesTheChallengeForAVerifierThatStaysOnTheTv() {
        val offer = offer()
        post(offer, sealed(offer))
        val o = received()
        assertEquals(offer.cc, FileCrypto.pkceChallenge(o.codeVerifier))
        assertFalse(TvPairing.encode(offer).contains(o.codeVerifier))
    }

    @Test
    fun aReplyThatDoesNotFitIsRefusedAndTheAttemptGoesOn() {
        val offer = offer()
        val other = TvPairing.offer("neutrino-photos-tv", emptyList(), "x").offer
        assertEquals(400, post(offer, "not json"))
        assertEquals("sealed to another key", 400, post(offer, sealed(offer.copy(pk = other.pk))))
        assertEquals("the right key without having seen the screen", 400, post(offer, sealed(offer, nonce = other.n)))
        assertEquals(400, post(offer, "x".repeat(TvPairingListener.MAX_BODY + 1)))
        assertEquals(404, post(offer, sealed(offer), path = "/other"))
        assertNull(opened.poll())
        assertEquals(204, post(offer, sealed(offer)))
    }

    @Test
    fun aReplacedCodeStopsWorkingAndOneReplyWins() {
        val old = offer()
        val new = offer()
        assertNotEquals(old.pk, new.pk)
        assertEquals(400, post(old, sealed(old)))
        assertEquals(204, post(new, sealed(new)))
        received()
        assertTrue("it stops listening", runCatching { post(new, sealed(new)) }.isFailure)
    }

    @Test
    fun aSilentConnectionDoesNotBlockThePhone() {
        val offer = offer()
        val idle = List(2) { Socket("127.0.0.1", listener.port) }
        assertEquals(204, post(offer, sealed(offer)))
        idle.forEach { it.close() }
    }

    @Test
    fun aKeyringForAnotherAccountOrAnOldKeyIsRefusedAndTheSessionEnded() = runBlocking {
        for (bad in listOf(ring(userId = "someone-else"), ring(secret = Sodium.boxKeyPair().secretKey))) {
            val l = TvPairingListener { opened += it }
            val offer = l.offer("neutrino-photos-tv", "Den TV", listOf("127.0.0.1"))
            post(offer, sealed(offer, bad))
            val before = fake.revokedRefreshTokens.size
            try {
                signIn(received()); fail()
            } catch (e: Exception) {
                assertTrue("$e", e is KeyringException.WrongAccount || e is TvPairing.TvPairingException.KeyNotCurrent)
            }
            assertEquals(before + 1, fake.revokedRefreshTokens.size)
        }
    }

    @Test
    fun theRightKeyUnderTheWrongNumberTakesTheAccountsNumber() = runBlocking {
        fake.publishedKeys[fake.userId]!!.add(0, FakeServer.Published("old", 1))
        fake.publishedKeys[fake.userId]!![1] = FakeServer.Published(B64.encode(pair.publicKey), 2)
        val offer = offer()
        post(offer, sealed(offer, ring(version = 1)))
        val tv = Tv()
        signIn(received()).confirm(tv.auth, tv.keys)
        assertEquals(2, tv.keys.keyring()!!.active!!.version)
    }

    @Test
    fun cancellingEndsTheSession() = runBlocking {
        val offer = offer()
        post(offer, sealed(offer))
        signIn(received()).cancel()
        assertEquals(1, fake.revokedRefreshTokens.size)
    }

    /** The TV wipes itself when its session ends, so only a refusal may end it. */
    @Test
    fun aRateLimitedRefreshDoesNotSignTheTvOut() = runBlocking {
        val offer = offer()
        post(offer, sealed(offer))
        val tv = Tv()
        tv.api.retryPolicy = RetryPolicy.NONE
        signIn(received()).confirm(tv.auth, tv.keys)
        var signedOut = false
        tv.auth.onSignedOut = { signedOut = true }
        fake.refreshStatus = 429
        runCatching { tv.auth.accessToken(force = true) }
        assertTrue(tv.auth.isSignedIn)
        fake.refreshStatus = 401
        try { tv.auth.accessToken(force = true); fail() } catch (_: ApiException.SessionExpired) { }
        assertTrue(signedOut)
    }

    /** Packages the Swift half sealed: `TVPairingTests.testWriteVectors` in neutrino_shared_ios. */
    @Test
    fun opensWhatTheIPhoneSealed() {
        val file = Json.parseToJsonElement(javaClass.getResource("/tv_pairing_vectors.json")!!.readText()).jsonObject
        for (v in file["vectors"]!!.jsonArray.map { it.jsonObject }) {
            fun s(k: String) = v[k]!!.jsonPrimitive.content
            val o = TvPairing.open(s("response"), TvPairing.offeredForTest(TvPairing.parseOffer(s("offer")), B64.decode(s("secretKey"))!!, "verifier"))
            assertEquals(s("server"), o.serverUrl)
            assertEquals(s("code"), o.code)
            assertEquals(s("userId"), o.keyring.userId)
            assertEquals(v["secretKeys"]!!.jsonArray.map { it.jsonPrimitive.content }, o.keyring.entries.map { B64.encode(it.secretKey) })
            assertEquals(v["activeVersion"]!!.jsonPrimitive.content.toInt(), o.keyring.active!!.version)
        }
    }
}
