package app.relay.crypto

import android.content.Context
import app.relay.data.MessageEnvelope
import app.relay.data.api.ApiBundle
import app.relay.data.api.ApiIdentityUpload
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
 *  - Signed pre-key (medium-term): one, signed by the identity key.
 *  - Last-resort Kyber pre-key: one, signed by the identity key. Makes X3DH post-quantum (PQXDH).
 *  - One-time EC pre-keys: many, each used once. Topped up when the server reports `low`.
 *
 * The matching public keys are uploaded to `keys/identity/` and `keys/prekeys/`.
 */
class E2eeClient(context: Context, private val api: RelayApi) {

    private val store = PersistentSignalStore(context.applicationContext)

    /**
     * Makes sure this phone has an identity and that the server has its public keys with enough
     * one-time pre-keys. Safe to call often: it does nothing when everything is in place. Call on sign-in,
     * on app start, and on a timer.
     */
    @Synchronized
    fun syncKeys() {
        // A new local identity must always be published. The server may still hold the keys of a
        // previous install, and senders would be handed pre-keys this phone can no longer open.
        val created = !store.hasIdentity()
        if (created) createIdentity()
        var status = api.keyStatus()
        if (created || !status.identityUploaded) {
            publishIdentity()
            status = api.keyStatus() // the server has dropped the old one-time keys; read the fresh count
        }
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
    @Synchronized
    fun encrypt(peerPhone: String, plaintext: String): String {
        val address = SignalProtocolAddress(peerPhone, DEVICE_ID)
        if (!store.containsSession(address)) {
            val bundle = api.preKeyBundle(peerPhone)
            startSession(address, bundle)
        }
        val message = try {
            SessionCipher(store, address).encrypt(plaintext.toByteArray(StandardCharsets.UTF_8))
        } catch (e: UntrustedIdentityException) {
            throw untrusted(peerPhone)
        }
        return MessageEnvelope.wrap(message.type, message.serialize())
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

    /** Forgets every key and session on this phone. Used on sign-out. */
    @Synchronized
    fun wipe() {
        store.clear()
    }

    // ---- Key creation -------------------------------------------------------------------

    private fun createIdentity() {
        val identity = IdentityKeyPair.generate()
        val registrationId = KeyHelper.generateRegistrationId(false)
        val now = System.currentTimeMillis()

        val signedId = SIGNED_PREKEY_ID
        val signedPair = ECKeyPair.generate()
        val signed = SignedPreKeyRecord(
            signedId,
            now,
            signedPair,
            identity.privateKey.calculateSignature(signedPair.publicKey.serialize()),
        )

        val kyberId = KYBER_PREKEY_ID
        val kyberPair = KEMKeyPair.generate(KEMKeyType.KYBER_1024)
        val kyber = KyberPreKeyRecord(
            kyberId,
            now,
            kyberPair,
            identity.privateKey.calculateSignature(kyberPair.publicKey.serialize()),
        )

        // The identity is written last. Its presence marks the setup as complete, so a crash part-way
        // through leaves no identity and the next sync starts over.
        store.storeSignedPreKey(signedId, signed)
        store.storeKyberPreKey(kyberId, kyber)
        store.saveLocalIdentity(identity, registrationId)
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
                signedPreKey = ApiSignedPreKey(signed.id, signed.keyPair.publicKey.serialize(), signed.signature),
                kyberPreKey = ApiSignedPreKey(kyber.id, kyber.keyPair.publicKey.serialize(), kyber.signature),
            ),
        )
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

    // ---- Session setup -----------------------------------------------------------------

    /**
     * Builds the sender side of a session from the peer's bundle. libsignal checks the signatures on
     * the signed and Kyber pre-keys here, so a forged bundle is refused.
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
        const val SIGNED_PREKEY_ID = 1
        const val KYBER_PREKEY_ID = 1
        const val TOP_UP_TARGET = 100
    }
}
