package com.neutrino.shared.core.keys

import com.neutrino.shared.core.api.AuthClient
import com.neutrino.shared.core.api.NeutrinoApi
import com.neutrino.shared.core.api.NeutrinoAppConfig
import com.neutrino.shared.core.api.PublicKeyDto
import com.neutrino.shared.core.api.Session
import com.neutrino.shared.core.api.SessionStore
import com.neutrino.shared.core.crypto.B64
import com.neutrino.shared.core.crypto.FileCrypto
import com.neutrino.shared.core.crypto.Sodium
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient

/**
 * Setting up a TV from a phone, in one scan (`neutrino/agent_docs/photos-tv.md`).
 *
 * [Pairing] needs both devices to scan and a TV has no camera, so only the first code is shown; the
 * reply comes back over the local network to [TvPairingListener]. This is the TV's half. The phone's
 * is `TVPairing.swift`, and `tv_pairing_vectors.json` holds packages it sealed.
 *
 * 1. the TV shows an [Offer]: a one-time public key, a nonce, a PKCE challenge and its address
 * 2. the phone asks the server for a code for that challenge, and seals it with the keyring
 * 3. the TV opens the package, redeems the code, and asks the user to confirm the account
 *
 * There is no 6-digit code. The phone reads the public key off the TV's own screen, so nothing sits
 * between them to expose, and the nonce, which travels only on the screen and inside the sealed
 * package, shows that whoever answered could see the screen.
 */
object TvPairing {
    const val OFFER_TYPE = "neutrino-tv-offer"
    const val RESPONSE_TYPE = "neutrino-tv-response"
    private const val NONCE_BYTES = 16

    private val json = Json { ignoreUnknownKeys = true }

    /** The QR code. Nothing in it is secret. */
    @Serializable
    data class Offer(
        val t: String, val v: Int,
        /** base64url one-time X25519 public key. */
        val pk: String,
        /** base64url, 16 random bytes. */
        val n: String,
        /** PKCE S256 challenge. */
        val cc: String,
        /** The OAuth client the code is for. */
        val cid: String,
        /** `ip:port` of the listener, private IPv4 only. */
        val addr: List<String>,
        val name: String,
    )

    @Serializable
    internal data class Response(val t: String, val v: Int, val ct: String)

    /** What [Response.ct] seals. */
    @Serializable
    internal data class Package(val v: Int, val n: String, val server: String, val code: String, val keyring: JsonObject)

    sealed class TvPairingException(message: String) : Exception(message) {
        class NotForThisCode : TvPairingException("That reply was not for the code on this screen.")
        class KeyNotCurrent : TvPairingException(
            "The key on your phone is not your account's current key. Check Settings › Encryption in Photos on your phone, then try again.",
        )
    }

    /** One code on screen: the offer, and the two secrets that never leave the TV. */
    class Offered internal constructor(val offer: Offer, private val secretKey: ByteArray, internal val codeVerifier: String) {
        internal fun open(sealed: ByteArray): ByteArray? = Sodium.boxSealOpen(sealed, secretKey)
        fun close() = secretKey.fill(0)
    }

    /** A package that opened. The code is not yet redeemed and the keyring not yet stored. */
    class Opened internal constructor(val serverUrl: String, internal val code: String, internal val codeVerifier: String, val keyring: Keyring)

    fun offer(clientId: String, addresses: List<String>, name: String): Offered {
        val pair = Sodium.boxKeyPair()
        val verifier = B64.encode(Sodium.randomBytes(32))
        val offer = Offer(
            OFFER_TYPE, 1, B64.encode(pair.publicKey), B64.encode(Sodium.randomBytes(NONCE_BYTES)),
            FileCrypto.pkceChallenge(verifier), clientId, addresses, name,
        )
        return Offered(offer, pair.secretKey, verifier)
    }

    internal fun offeredForTest(offer: Offer, secretKey: ByteArray, verifier: String) = Offered(offer, secretKey, verifier)

    /** The JSON the QR code carries. */
    fun encode(offer: Offer): String = json.encodeToString(Offer.serializer(), offer)

    internal fun parseOffer(raw: String): Offer = json.decodeFromString(Offer.serializer(), raw)

    /** Opens the phone's reply, or throws without saying which check failed: the sender may be anyone on the network. */
    fun open(body: String, offered: Offered): Opened {
        try {
            val response = json.decodeFromString(Response.serializer(), body)
            if (response.t != RESPONSE_TYPE || response.v != 1) throw TvPairingException.NotForThisCode()
            val opened = B64.decode(response.ct)?.let(offered::open) ?: throw TvPairingException.NotForThisCode()
            val pkg = try {
                json.decodeFromString(Package.serializer(), opened.decodeToString())
            } finally {
                opened.fill(0)
            }
            val server = pkg.server.toHttpUrlOrNull()
            if (pkg.v != 1 || pkg.n != offered.offer.n || pkg.code.isEmpty() || server == null) throw TvPairingException.NotForThisCode()
            return Opened(pkg.server.trimEnd('/'), pkg.code, offered.codeVerifier, KeyringCodec.decodeJson(pkg.keyring.toString()))
        } catch (e: TvPairingException) {
            throw e
        } catch (_: Exception) {
            throw TvPairingException.NotForThisCode()
        }
    }

    /**
     * Redeems the code and checks the keyring against the account, holding everything in memory:
     * nothing is stored on the TV until [Pending.confirm].
     */
    suspend fun signIn(opened: Opened, config: NeutrinoAppConfig, http: OkHttpClient, deviceName: () -> String): Pending {
        val auth = AuthClient(config, http, MemoryOnly(), opened.serverUrl, deviceName)
        auth.signInWithCode(opened.code, opened.codeVerifier)
        try {
            if (auth.userId != opened.keyring.userId) throw KeyringException.WrongAccount()
            val published = NeutrinoApi(http, auth).publishedKey(opened.keyring.userId)
            return Pending(auth, current(opened.keyring, published))
        } catch (e: Exception) {
            auth.revoke()
            throw e
        }
    }

    /**
     * The keyring, once its active key is known to be the one the account publishes. A phone can have
     * filed the right key under the wrong number; the directory's number wins, as in
     * [KeyManager.restoreRecoveryKit].
     */
    private fun current(keyring: Keyring, published: PublicKeyDto?): Keyring {
        val active = keyring.active ?: throw KeyringException.Empty()
        if (published == null || B64.decode(published.publicKey)?.contentEquals(active.publicKey) != true) throw TvPairingException.KeyNotCurrent()
        if (published.version == active.version) return keyring
        if (keyring.entry(published.version) != null) throw TvPairingException.KeyNotCurrent()
        return keyring.copy(entries = keyring.entries.map {
            if (it.isActive) KeyringEntry(published.version, it.secretKey, it.createdAt, null) else it
        }.sortedBy { it.version })
    }

    /** Signed in, checked, and waiting for the person at the TV to say it is their account. */
    class Pending internal constructor(private val auth: AuthClient, private val keyring: Keyring) {
        val email: String? get() = auth.email
        val userId: String get() = keyring.userId
        val serverUrl: String get() = auth.serverUrl

        /**
         * Stores the session and the keyring. The older keys in the account's key file are fetched
         * too, but a TV that could not reach it is still set up: launch tries again.
         */
        suspend fun confirm(target: AuthClient, keys: KeyManager) {
            target.adoptSession(auth)
            try {
                keys.adopt(keyring)
            } catch (e: Exception) {
                if (!keys.hasKey) {
                    target.revoke()
                    target.logout()
                    throw e
                }
            }
        }

        /** Signs the session out again and forgets it. */
        suspend fun cancel() {
            auth.revoke()
            auth.logout()
        }
    }

    private class MemoryOnly : SessionStore {
        private var session: Session? = null
        override fun load() = session
        override fun save(session: Session) { this.session = session }
        override fun clear() { session = null }
    }
}
