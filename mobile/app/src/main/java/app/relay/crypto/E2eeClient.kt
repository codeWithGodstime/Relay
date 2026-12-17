package app.relay.crypto

import android.content.Context
import app.relay.data.MessageEnvelope
import app.relay.data.api.ApiBundle
import app.relay.data.api.ApiIdentityUpload
import app.relay.data.api.ApiKeyStatus
import app.relay.data.api.ApiOneTimePreKey
import app.relay.data.api.ApiSignedPreKey
import app.relay.data.api.RelayApi
import org.signal.libsignal.protocol.IdentityKey
import org.signal.libsignal.protocol.IdentityKeyPair
import org.signal.libsignal.protocol.InvalidKeyException
import org.signal.libsignal.protocol.SessionBuilder
import org.signal.libsignal.protocol.SessionCipher
import org.signal.libsignal.protocol.SignalProtocolAddress
import org.signal.libsignal.protocol.UntrustedIdentityException
import org.signal.libsignal.protocol.ecc.ECKeyPair
import org.signal.libsignal.protocol.fingerprint.NumericFingerprintGenerator
import org.signal.libsignal.protocol.ecc.ECPublicKey
import org.signal.libsignal.protocol.kem.KEMKeyPair
import org.signal.libsignal.protocol.kem.KEMKeyType
import org.signal.libsignal.protocol.kem.KEMPublicKey
import org.signal.libsignal.protocol.message.CiphertextMessage
import org.signal.libsignal.protocol.message.PreKeySignalMessage
import org.signal.libsignal.protocol.message.SignalMessage
import org.signal.libsignal.protocol.state.KyberPreKeyRecord
import org.signal.libsignal.protocol.state.PreKeyBundle
import org.signal.libsignal.protocol.state.PreKeyRecord
import org.signal.libsignal.protocol.state.SignedPreKeyRecord
import org.signal.libsignal.protocol.util.KeyHelper
import java.nio.charset.StandardCharsets

/** A send or read that cannot be done with end-to-end encryption. The message is for the user. */
class E2eeException(message: String) : Exception(message)

/**
 * Signal Protocol for 1:1 chats, built on libsignal. The server relays and stores ciphertext only.
 *
 * Every public method runs under one lock. A session is read, advanced and saved in several steps,
 * and two threads doing that together would corrupt it.
 *
 * Key set on this phone (see [PersistentSignalStore]):
 *  - Identity key pair (long-term, private): made once per install.
 *  - Registration id: a random 14-bit number that names this install.
 *  - Signed pre-key (medium-term): rotated about every 7 days. Signed by the identity key.
 *  - Last-resort Kyber pre-key: rotated with the signed pre-key. Makes X3DH post-quantum (PQXDH).
 *  - One-time EC pre-keys: many, each used once. Topped up when the server reports `low`.
 *
 * Rotation: a new signed pre-key and Kyber key are made, uploaded to `keys/signed-prekey/`, and the
 * old ones stay on the phone for [OLD_KEY_KEEP_MS]. A message that was sent before the rotation can
 * still be opened with the old key.
 */
class E2eeClient(context: Context, private val api: RelayApi) {

    private val store = PersistentSignalStore(context.applicationContext)

    /** Serialises key uploads without blocking message encryption behind their network calls. */
    private val keysLock = Any()

    /**
     * Makes sure this phone has an identity, that the server has its public keys, that the signed
     * pre-key is not older than [SIGNED_PRE_KEY_MAX_AGE_MS], and that there are enough one-time
     * pre-keys. Safe to call often: it does nothing when everything is in place. Call on sign-in,
     * on app start, and on a timer.
     */
    fun syncKeys(): Unit = synchronized(keysLock) {
        // A new local identity must always be published. The server may still hold the keys of a
        // previous install, and senders would be handed pre-keys this phone can no longer open.
        val created = !store.hasIdentity()
        if (created) createIdentity()
        var status = api.keyStatus()
        if (created || !status.identityUploaded) {
            publishIdentity()
            status = api.keyStatus() // the server has dropped the old one-time keys; read the fresh count
        }
        rotateSignedPreKeyIfDue(status)
        if (status.low) {
            val room = status.maxOneTimePreKeys - status.oneTimePreKeys
            val count = minOf(TOP_UP_TARGET, room)
            if (count > 0) uploadNewPreKeys(count)
        }
    }

    /**
     * Encrypts [plaintext] for the account with [peerPhone]. The first message of a session fetches the
     * peer's bundle and builds the session (X3DH + PQXDH). Later messages use the ratchet. Returns the
     * envelope string to store on the server.
     */
    fun encrypt(peerPhone: String, plaintext: String): String {
        val address = SignalProtocolAddress(peerPhone, DEVICE_ID)
        // The network call happens outside the lock, so a slow server never holds up other crypto work.
        val bundle = if (synchronized(this) { store.containsSession(address) }) null else api.preKeyBundle(peerPhone)
        synchronized(this) {
            if (bundle != null && !store.containsSession(address)) startSession(address, bundle)
            val message = try {
                SessionCipher(store, address).encrypt(plaintext.toByteArray(StandardCharsets.UTF_8))
            } catch (e: UntrustedIdentityException) {
                throw untrusted(peerPhone)
            }
            return MessageEnvelope.wrap(message.type, message.serialize())
        }
    }

    /**
     * Decrypts one envelope from [peerPhone]. Returns the text, or null when it is not readable here
     * (not an envelope, a key we do not have, or a message that was already decrypted).
     * Callers must cache the result: a message decrypts once.
     */
    @Synchronized
    fun decrypt(peerPhone: String, ciphertext: String): String? {
        val envelope = MessageEnvelope.unwrap(ciphertext) ?: return null
        val address = SignalProtocolAddress(peerPhone, DEVICE_ID)
        val cipher = SessionCipher(store, address)
        val plain = try {
            when (envelope.type) {
                CiphertextMessage.PREKEY_TYPE -> {
                    val message = PreKeySignalMessage(envelope.body)
                    val out = cipher.decrypt(message)
                    // The one-time pre-key that opened this session is used up. Delete it.
                    message.preKeyId.ifPresent { store.removePreKey(it) }
                    out
                }
                CiphertextMessage.WHISPER_TYPE -> cipher.decrypt(SignalMessage(envelope.body))
                else -> return null
            }
        } catch (e: Exception) {
            return null
        }
        return String(plain, StandardCharsets.UTF_8)
    }

    // ---- Safety numbers ------------------------------------------------------------------

    /**
     * What the user compares with the other person: a 60-digit code made from both identity keys and both
     * phone numbers. The two phones show the same code, so a match means no one is in the middle. Null when
     * this phone has no key for [peerPhone] yet (no conversation started).
     */
    @Synchronized
    fun safetyNumber(myPhone: String, peerPhone: String): String? {
        val peerKey = store.trustedIdentity(peerPhone) ?: return null
        return fingerprint(myPhone, peerPhone, peerKey)
    }

    /** The safety number for the new key a peer presented, or null when nothing is pending. */
    @Synchronized
    fun pendingSafetyNumber(myPhone: String, peerPhone: String): String? {
        val pending = store.pendingIdentity(peerPhone) ?: return null
        return fingerprint(myPhone, peerPhone, pending)
    }

    @Synchronized
    fun hasPendingKeyChange(peerPhone: String): Boolean = store.pendingIdentity(peerPhone) != null

    @Synchronized
    fun isVerified(peerPhone: String): Boolean = store.isVerified(peerPhone)

    @Synchronized
    fun setVerified(peerPhone: String, verified: Boolean) = store.setVerified(peerPhone, verified)

    /** The user accepted the new key after comparing codes. Returns false when nothing was pending. */
    @Synchronized
    fun acceptKeyChange(peerPhone: String): Boolean = store.acceptPendingIdentity(peerPhone)

    private fun fingerprint(myPhone: String, peerPhone: String, peerKey: IdentityKey): String =
        NumericFingerprintGenerator(FINGERPRINT_ITERATIONS)
            .createFor(
                FINGERPRINT_VERSION,
                myPhone.toByteArray(StandardCharsets.UTF_8),
                store.identityKeyPair.publicKey,
                peerPhone.toByteArray(StandardCharsets.UTF_8),
                peerKey,
            )
            .displayableFingerprint
            .displayText

    /** Forgets every key and session on this phone. Used on sign-out. */
    @Synchronized
    fun wipe() {
        store.clear()
    }

    // ---- Key creation -------------------------------------------------------------------

    private fun createIdentity() {
        val identity = IdentityKeyPair.generate()
        val registrationId = KeyHelper.generateRegistrationId(false)
        makeSignedKeys(identity, SIGNED_PRE_KEY_FIRST_ID)
        // The identity is written last. Its presence marks the setup as complete, so a crash part-way
        // through leaves no identity and the next sync starts over.
        store.saveLocalIdentity(identity, registrationId)
    }

    /** Makes a signed pre-key and a Kyber pre-key with the same id, both signed by [identity]. */
    private fun makeSignedKeys(identity: IdentityKeyPair, id: Int) {
        val now = System.currentTimeMillis()
        val signedPair = ECKeyPair.generate()
        store.storeSignedPreKey(
            id,
            SignedPreKeyRecord(
                id,
                now,
                signedPair,
                identity.privateKey.calculateSignature(signedPair.publicKey.serialize()),
            ),
        )
        val kyberPair = KEMKeyPair.generate(KEMKeyType.KYBER_1024)
        store.storeKyberPreKey(
            id,
            KyberPreKeyRecord(
                id,
                now,
                kyberPair,
                identity.privateKey.calculateSignature(kyberPair.publicKey.serialize()),
            ),
        )
    }

    /** Uploads the local identity, signed pre-key and Kyber pre-key. Replaces whatever the server had. */
    private fun publishIdentity() {
        val identity = store.identityKeyPair
        val signed = store.loadSignedPreKeys().maxBy { it.id }
        val kyber = store.loadKyberPreKeys().maxBy { it.id }
        api.uploadIdentity(
            ApiIdentityUpload(
                registrationId = store.localRegistrationId,
                identityKey = identity.publicKey.serialize(),
                signedPreKey = signedPreKeyOf(signed),
                kyberPreKey = kyberOf(kyber),
            ),
        )
    }

    // ---- Rotation ------------------------------------------------------------------------

    /**
     * Rotates when the newest signed pre-key is older than [SIGNED_PRE_KEY_MAX_AGE_MS], or when the server
     * serves a different signed pre-key than this phone holds (for example after an interrupted
     * rotation). Old private keys are removed once they are past [OLD_KEY_KEEP_MS].
     */
    private fun rotateSignedPreKeyIfDue(status: ApiKeyStatus) {
        val newest = store.loadSignedPreKeys().maxByOrNull { it.id } ?: return
        val due = System.currentTimeMillis() - newest.timestamp >= SIGNED_PRE_KEY_MAX_AGE_MS
        if (due) makeSignedKeys(store.identityKeyPair, newest.id + 1)
        val current = store.loadSignedPreKeys().maxBy { it.id }
        if (due || status.signedPreKeyId != current.id) {
            val kyber = store.loadKyberPreKeys().maxBy { it.id }
            api.rotateSignedPreKey(signedPreKeyOf(current), kyberOf(kyber))
        }
        pruneOldSignedKeys(current.id)
    }

    private fun pruneOldSignedKeys(currentId: Int) {
        val cutoff = System.currentTimeMillis() - OLD_KEY_KEEP_MS
        store.loadSignedPreKeys()
            .filter { it.id != currentId && it.timestamp < cutoff }
            .forEach { store.removeSignedPreKey(it.id) }
        store.loadKyberPreKeys()
            .filter { it.id != currentId && it.timestamp < cutoff }
            .forEach { store.removeKyberPreKey(it.id) }
    }

    /** Makes [count] one-time pre-keys, keeps the private halves locally, and uploads the public halves. */
    private fun uploadNewPreKeys(count: Int) {
        val records = List(count) {
            val id = store.nextPreKeyId()
            PreKeyRecord(id, ECKeyPair.generate()).also { store.storePreKey(id, it) }
        }
        api.uploadPreKeys(
            records.map { ApiOneTimePreKey(it.id, it.keyPair.publicKey.serialize()) },
        )
    }

    private fun signedPreKeyOf(record: SignedPreKeyRecord) =
        ApiSignedPreKey(record.id, record.keyPair.publicKey.serialize(), record.signature)

    private fun kyberOf(record: KyberPreKeyRecord) =
        ApiSignedPreKey(record.id, record.keyPair.publicKey.serialize(), record.signature)

    // ---- Session setup -----------------------------------------------------------------

    /**
     * Builds the sender side of a session from the peer's bundle. libsignal checks the signatures on
     * the signed and Kyber pre-keys here, so a forged bundle is refused.
     *
     * The ephemeral key is made here, inside libsignal. It is the "base key" of the session. It goes into
     * the first PreKey message, and the receiver uses it to derive the same shared secret.
     */
    private fun startSession(address: SignalProtocolAddress, bundle: ApiBundle) {
        val oneTime = bundle.oneTimePreKey
        val preKeyBundle = try {
            PreKeyBundle(
                bundle.registrationId,
                bundle.deviceId,
                oneTime?.id ?: PreKeyBundle.NULL_PRE_KEY_ID,
                oneTime?.let { ECPublicKey(it.publicKey) },
                bundle.signedPreKey.id,
                ECPublicKey(bundle.signedPreKey.publicKey),
                bundle.signedPreKey.signature,
                IdentityKey(bundle.identityKey),
                bundle.kyberPreKey.id,
                KEMPublicKey(bundle.kyberPreKey.publicKey),
                bundle.kyberPreKey.signature,
            )
        } catch (e: InvalidKeyException) {
            throw E2eeException("This contact's encryption keys are damaged. Ask them to update Relay.")
        }
        try {
            SessionBuilder(store, address).process(preKeyBundle)
        } catch (e: UntrustedIdentityException) {
            throw untrusted(address.name)
        } catch (e: InvalidKeyException) {
            throw E2eeException("This contact's encryption keys could not be verified.")
        }
    }

    private fun untrusted(phone: String) = E2eeException(
        "The encryption key for $phone changed. Their new key needs checking before you can message them.",
    )

    private companion object {
        const val DEVICE_ID = 1
        const val SIGNED_PRE_KEY_FIRST_ID = 1
        const val TOP_UP_TARGET = 100
        // Same parameters as Signal's numeric safety number: version 2, 5200 hash iterations.
        const val FINGERPRINT_VERSION = 2
        const val FINGERPRINT_ITERATIONS = 5200
        const val SIGNED_PRE_KEY_MAX_AGE_MS = 7L * 24 * 60 * 60 * 1000
        const val OLD_KEY_KEEP_MS = 30L * 24 * 60 * 60 * 1000
    }
}
