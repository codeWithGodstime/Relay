package app.relay.crypto

import android.content.Context
import android.util.Base64
import org.signal.libsignal.protocol.IdentityKey
import org.signal.libsignal.protocol.IdentityKeyPair
import org.signal.libsignal.protocol.InvalidKeyIdException
import org.signal.libsignal.protocol.NoSessionException
import org.signal.libsignal.protocol.ReusedBaseKeyException
import org.signal.libsignal.protocol.SignalProtocolAddress
import org.signal.libsignal.protocol.ecc.ECPublicKey
import org.signal.libsignal.protocol.groups.state.SenderKeyRecord
import org.signal.libsignal.protocol.groups.state.InMemorySenderKeyStore
import org.signal.libsignal.protocol.state.IdentityKeyStore
import org.signal.libsignal.protocol.state.KyberPreKeyRecord
import org.signal.libsignal.protocol.state.PreKeyRecord
import org.signal.libsignal.protocol.state.SessionRecord
import org.signal.libsignal.protocol.state.SignalProtocolStore
import org.signal.libsignal.protocol.state.SignedPreKeyRecord
import java.util.UUID

/**
 * The libsignal key store, saved in SharedPreferences so keys survive an app restart. Every value is
 * the libsignal serialization, base64 encoded.
 *
 * What is stored, and by which key prefix:
 *  - `identity`, `registration_id`: this phone's long-term identity key pair and registration id (private).
 *  - `prekey/<id>`: one-time EC pre-keys. A pre-key is deleted after the first message that uses it.
 *  - `signed/<id>`: the signed pre-key (private half).
 *  - `kyber/<id>`: the last-resort Kyber pre-key (private half).
 *  - `session/<name>:<device>`: a Double Ratchet session with one peer device.
 *  - `peer/<name>:<device>`: the identity key we trust for that peer (trust on first use).
 *  - `pending/<name>:<device>`: a different key a verified peer presented. Waits for the user to accept it.
 *  - `changed/<name>:<device>`: set when a peer's key was replaced, until the chat has shown a note about it.
 *  - `verified/<name>:<device>`: a copy of the key the user checked in person (safety number).
 *  - `kyber_used/<kyberId>/<signedId>/<base key>`: a Kyber use marker, to refuse a reused base key.
 *  - `next_prekey_id`: counter for new one-time pre-key ids.
 *
 * WARNING: the private keys are plain bytes in app storage. Move them into the Android Keystore
 * (or wrap them with a Keystore key) before release. See CLAUDE.md, "Open decisions".
 */
class PersistentSignalStore(context: Context) : SignalProtocolStore {

    private val prefs = context.getSharedPreferences("relay_signal", Context.MODE_PRIVATE)

    // Sender keys are for group chats, which are not encrypted yet. Kept in memory only.
    private val senderKeys = InMemorySenderKeyStore()

    // ---- Local identity -------------------------------------------------------------------

    fun hasIdentity(): Boolean = prefs.contains(KEY_IDENTITY)

    @Synchronized
    fun saveLocalIdentity(pair: IdentityKeyPair, registrationId: Int) {
        prefs.edit()
            .putString(KEY_IDENTITY, encode(pair.serialize()))
            .putInt(KEY_REGISTRATION_ID, registrationId)
            .putBoolean(KEY_IDENTITY_UNPUBLISHED, true)
            .apply()
    }

    /** True from the moment the identity is made until the server has it. Keys made early may meet an old account. */
    @Synchronized
    fun isIdentityUnpublished(): Boolean = prefs.getBoolean(KEY_IDENTITY_UNPUBLISHED, false)

    @Synchronized
    fun markIdentityPublished() {
        prefs.edit().remove(KEY_IDENTITY_UNPUBLISHED).apply()
    }

    @Synchronized
    override fun getIdentityKeyPair(): IdentityKeyPair {
        val bytes = decode(prefs.getString(KEY_IDENTITY, null) ?: error("No identity key yet"))
        return IdentityKeyPair(bytes)
    }

    @Synchronized
    override fun getLocalRegistrationId(): Int = prefs.getInt(KEY_REGISTRATION_ID, 0)

    /** Next free one-time pre-key id. Ids only go up, so a key id is never reused on this phone. */
    @Synchronized
    fun nextPreKeyId(): Int {
        val next = prefs.getInt(KEY_NEXT_PREKEY_ID, 1)
        prefs.edit().putInt(KEY_NEXT_PREKEY_ID, next + 1).apply()
        return next
    }

    /** Wipes every key and session. Used on sign-out, so the next account starts clean. */
    @Synchronized
    fun clear() {
        prefs.edit().clear().apply()
    }

    // ---- Identity keys of peers (trust on first use) -------------------------------------

    /**
     * libsignal reports the key a peer is using now. It becomes the trusted key. The exception is a peer the user
     * verified in person: their checked key stays until the user accepts the new one (see [acceptPendingIdentity]).
     */
    @Synchronized
    override fun saveIdentity(address: SignalProtocolAddress, identityKey: IdentityKey): IdentityKeyStore.IdentityChange {
        val key = PEER_PREFIX + address.key()
        val encoded = encode(identityKey.serialize())
        val verified = prefs.getString(VERIFIED_PREFIX + address.key(), null)
        if (verified != null && verified != encoded) return IdentityKeyStore.IdentityChange.NEW_OR_UNCHANGED
        val existing = prefs.getString(key, null)
        val replaced = existing != null && existing != encoded
        val editor = prefs.edit().putString(key, encoded).remove(PENDING_PREFIX + address.key())
        if (replaced) editor.putBoolean(CHANGED_PREFIX + address.key(), true)
        editor.apply()
        return if (replaced) {
            IdentityKeyStore.IdentityChange.REPLACED_EXISTING
        } else {
            IdentityKeyStore.IdentityChange.NEW_OR_UNCHANGED
        }
    }

    /**
     * A new key is normally accepted, because people change phones; the chat shows a note about it. A peer the
     * user verified in person is different: their new key is kept as *pending* and nothing is sent to it until the
     * user accepts it. Messages from it can still be read.
     */
    @Synchronized
    override fun isTrustedIdentity(
        address: SignalProtocolAddress,
        identityKey: IdentityKey,
        direction: IdentityKeyStore.Direction,
    ): Boolean {
        val verified = prefs.getString(VERIFIED_PREFIX + address.key(), null) ?: return true
        val encoded = encode(identityKey.serialize())
        if (verified == encoded) return true
        prefs.edit().putString(PENDING_PREFIX + address.key(), encoded).apply()
        return direction == IdentityKeyStore.Direction.RECEIVING
    }

    /** True once after a peer's key was replaced, so the chat shows one note for each change. */
    @Synchronized
    fun takeKeyChange(phone: String): Boolean {
        val key = CHANGED_PREFIX + peerKey(phone)
        if (!prefs.contains(key)) return false
        prefs.edit().remove(key).apply()
        return true
    }

    /** The new key a peer presented that we have not accepted yet, or null. */
    @Synchronized
    fun pendingIdentity(phone: String): IdentityKey? =
        prefs.getString(PENDING_PREFIX + peerKey(phone), null)?.let { IdentityKey(decode(it)) }

    /** The key we trust for [phone], or null when we have never seen one. */
    @Synchronized
    fun trustedIdentity(phone: String): IdentityKey? =
        prefs.getString(PEER_PREFIX + peerKey(phone), null)?.let { IdentityKey(decode(it)) }

    /**
     * The user accepts a verified contact's new key. It becomes the trusted key, no longer marked as verified. A
     * session with the old key is replaced at the next send (see [E2eeClient.encrypt]).
     */
    @Synchronized
    fun acceptPendingIdentity(phone: String): Boolean {
        val pending = prefs.getString(PENDING_PREFIX + peerKey(phone), null) ?: return false
        prefs.edit()
            .putString(PEER_PREFIX + peerKey(phone), pending)
            .remove(PENDING_PREFIX + peerKey(phone))
            .remove(VERIFIED_PREFIX + peerKey(phone))
            .apply()
        return true
    }

    /** Marks [phone]'s current key as checked in person. Clearing removes the mark. */
    @Synchronized
    fun setVerified(phone: String, verified: Boolean) {
        val editor = prefs.edit()
        if (verified) {
            val saved = prefs.getString(PEER_PREFIX + peerKey(phone), null) ?: return
            editor.putString(VERIFIED_PREFIX + peerKey(phone), saved)
        } else {
            editor.remove(VERIFIED_PREFIX + peerKey(phone))
        }
        editor.apply()
    }

    /** True when the key we trust for [phone] is the one the user marked as verified. */
    @Synchronized
    fun isVerified(phone: String): Boolean {
        val verified = prefs.getString(VERIFIED_PREFIX + peerKey(phone), null) ?: return false
        return verified == prefs.getString(PEER_PREFIX + peerKey(phone), null)
    }

    @Synchronized
    override fun getIdentity(address: SignalProtocolAddress): IdentityKey? =
        prefs.getString(PEER_PREFIX + address.key(), null)?.let { IdentityKey(decode(it)) }

    // ---- One-time pre-keys ---------------------------------------------------------------

    @Synchronized
    override fun loadPreKey(preKeyId: Int): PreKeyRecord {
        val value = prefs.getString(PREKEY_PREFIX + preKeyId, null)
            ?: throw InvalidKeyIdException("No pre-key with id $preKeyId")
        return PreKeyRecord(decode(value))
    }

    @Synchronized
    override fun storePreKey(preKeyId: Int, record: PreKeyRecord) {
        prefs.edit().putString(PREKEY_PREFIX + preKeyId, encode(record.serialize())).apply()
    }

    @Synchronized
    override fun containsPreKey(preKeyId: Int): Boolean = prefs.contains(PREKEY_PREFIX + preKeyId)

    @Synchronized
    override fun removePreKey(preKeyId: Int) {
        prefs.edit().remove(PREKEY_PREFIX + preKeyId).apply()
    }

    // ---- Signed pre-key ------------------------------------------------------------------

    @Synchronized
    override fun loadSignedPreKey(signedPreKeyId: Int): SignedPreKeyRecord {
        val value = prefs.getString(SIGNED_PREFIX + signedPreKeyId, null)
            ?: throw InvalidKeyIdException("No signed pre-key with id $signedPreKeyId")
        return SignedPreKeyRecord(decode(value))
    }

    @Synchronized
    override fun loadSignedPreKeys(): List<SignedPreKeyRecord> =
        prefs.all.filterKeys { it.startsWith(SIGNED_PREFIX) }.values
            .map { SignedPreKeyRecord(decode(it as String)) }

    @Synchronized
    override fun storeSignedPreKey(signedPreKeyId: Int, record: SignedPreKeyRecord) {
        prefs.edit().putString(SIGNED_PREFIX + signedPreKeyId, encode(record.serialize())).apply()
    }

    @Synchronized
    override fun containsSignedPreKey(signedPreKeyId: Int): Boolean = prefs.contains(SIGNED_PREFIX + signedPreKeyId)

    @Synchronized
    override fun removeSignedPreKey(signedPreKeyId: Int) {
        prefs.edit().remove(SIGNED_PREFIX + signedPreKeyId).apply()
    }

    // ---- Last-resort Kyber pre-key (post-quantum part of X3DH, "PQXDH") -----------------

    @Synchronized
    override fun loadKyberPreKey(kyberPreKeyId: Int): KyberPreKeyRecord {
        val value = prefs.getString(KYBER_PREFIX + kyberPreKeyId, null)
            ?: throw InvalidKeyIdException("No Kyber pre-key with id $kyberPreKeyId")
        return KyberPreKeyRecord(decode(value))
    }

    @Synchronized
    override fun loadKyberPreKeys(): List<KyberPreKeyRecord> =
        prefs.all.filterKeys { it.startsWith(KYBER_PREFIX) }.values
            .map { KyberPreKeyRecord(decode(it as String)) }

    @Synchronized
    override fun storeKyberPreKey(kyberPreKeyId: Int, record: KyberPreKeyRecord) {
        prefs.edit().putString(KYBER_PREFIX + kyberPreKeyId, encode(record.serialize())).apply()
    }

    @Synchronized
    override fun containsKyberPreKey(kyberPreKeyId: Int): Boolean = prefs.contains(KYBER_PREFIX + kyberPreKeyId)

    @Synchronized
    fun removeKyberPreKey(kyberPreKeyId: Int) {
        prefs.edit().remove(KYBER_PREFIX + kyberPreKeyId).apply()
    }

    /**
     * Records that this Kyber key was used with this base key. Using the same pair again is refused,
     * which is the replay protection libsignal expects from the store.
     */
    @Synchronized
    override fun markKyberPreKeyUsed(kyberPreKeyId: Int, signedPreKeyId: Int, baseKey: ECPublicKey) {
        val marker = "$KYBER_USED_PREFIX$kyberPreKeyId/$signedPreKeyId/${encode(baseKey.serialize())}"
        if (prefs.contains(marker)) throw ReusedBaseKeyException("Kyber pre-key $kyberPreKeyId was reused")
        prefs.edit().putString(marker, "1").apply()
    }

    // ---- Sessions ------------------------------------------------------------------------

    @Synchronized
    override fun loadSession(address: SignalProtocolAddress): SessionRecord {
        val value = prefs.getString(SESSION_PREFIX + address.key(), null) ?: return SessionRecord()
        return SessionRecord(decode(value))
    }

    @Synchronized
    override fun loadExistingSessions(addresses: List<SignalProtocolAddress>): List<SessionRecord> =
        addresses.map { address ->
            val value = prefs.getString(SESSION_PREFIX + address.key(), null)
                ?: throw NoSessionException(address, "No session for $address")
            SessionRecord(decode(value))
        }

    @Synchronized
    override fun getSubDeviceSessions(name: String): List<Int> =
        prefs.all.keys
            .filter { it.startsWith(SESSION_PREFIX + name + ":") }
            .map { it.substringAfterLast(':').toInt() }
            .filter { it != DEFAULT_DEVICE_ID }

    @Synchronized
    override fun storeSession(address: SignalProtocolAddress, record: SessionRecord) {
        prefs.edit().putString(SESSION_PREFIX + address.key(), encode(record.serialize())).apply()
    }

    @Synchronized
    override fun containsSession(address: SignalProtocolAddress): Boolean =
        prefs.contains(SESSION_PREFIX + address.key())

    @Synchronized
    override fun deleteSession(address: SignalProtocolAddress) {
        prefs.edit().remove(SESSION_PREFIX + address.key()).apply()
    }

    @Synchronized
    override fun deleteAllSessions(name: String) {
        val editor = prefs.edit()
        prefs.all.keys.filter { it.startsWith(SESSION_PREFIX + name + ":") }.forEach { editor.remove(it) }
        editor.apply()
    }

    // ---- Sender keys (groups, not used yet) ----------------------------------------------

    @Synchronized
    override fun storeSenderKey(sender: SignalProtocolAddress, distributionId: UUID, record: SenderKeyRecord) =
        senderKeys.storeSenderKey(sender, distributionId, record)

    @Synchronized
    override fun loadSenderKey(sender: SignalProtocolAddress, distributionId: UUID): SenderKeyRecord =
        senderKeys.loadSenderKey(sender, distributionId)

    private fun SignalProtocolAddress.key(): String = "$name:$deviceId"

    private fun peerKey(phone: String): String = "$phone:$DEFAULT_DEVICE_ID"

    private fun encode(bytes: ByteArray): String = Base64.encodeToString(bytes, Base64.NO_WRAP)

    private fun decode(text: String): ByteArray = Base64.decode(text, Base64.NO_WRAP)

    private companion object {
        const val KEY_IDENTITY = "identity"
        const val KEY_REGISTRATION_ID = "registration_id"
        const val KEY_IDENTITY_UNPUBLISHED = "identity_unpublished"
        const val KEY_NEXT_PREKEY_ID = "next_prekey_id"
        const val PREKEY_PREFIX = "prekey/"
        const val SIGNED_PREFIX = "signed/"
        const val KYBER_PREFIX = "kyber/"
        const val KYBER_USED_PREFIX = "kyber_used/"
        const val SESSION_PREFIX = "session/"
        const val PEER_PREFIX = "peer/"
        const val PENDING_PREFIX = "pending/"
        const val CHANGED_PREFIX = "changed/"
        const val VERIFIED_PREFIX = "verified/"
        const val DEFAULT_DEVICE_ID = 1
    }
}
