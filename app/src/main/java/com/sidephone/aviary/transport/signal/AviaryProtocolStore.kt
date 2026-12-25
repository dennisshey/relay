package com.sidephone.aviary.transport.signal

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import org.signal.libsignal.protocol.IdentityKey
import org.signal.libsignal.protocol.IdentityKeyPair
import org.signal.libsignal.protocol.SignalProtocolAddress
import org.signal.libsignal.protocol.ecc.ECPublicKey
import org.signal.libsignal.protocol.groups.state.SenderKeyRecord
import org.signal.libsignal.protocol.state.IdentityKeyStore
import org.signal.libsignal.protocol.state.KyberPreKeyRecord
import org.signal.libsignal.protocol.state.PreKeyRecord
import org.signal.libsignal.protocol.state.SessionRecord
import org.signal.libsignal.protocol.state.SignedPreKeyRecord
import org.signal.libsignal.protocol.state.impl.InMemorySignalProtocolStore

/**
 * A SignalProtocolStore that keeps libsignal's session/identity/pre-key state in
 * memory for speed but persists every write to Keystore-encrypted storage, so the
 * linked device survives restarts. On construction it re-seeds the in-memory store
 * from disk. Nothing leaves the phone.
 *
 * One store instance per identity. The ACI store uses unprefixed keys so an
 * already-linked device keeps its sessions. The PNI store uses [keyPrefix]
 * (`pni.`) in the same file; the two identities must not share prekey ids.
 */
class AviaryProtocolStore internal constructor(
    private val prefs: SharedPreferences,
    identityKeyPair: IdentityKeyPair,
    registrationId: Int,
    private val keyPrefix: String = "",
) : InMemorySignalProtocolStore(identityKeyPair, registrationId) {

    constructor(
        context: Context,
        identityKeyPair: IdentityKeyPair,
        registrationId: Int,
        keyPrefix: String = "",
    ) : this(encryptedSignalStore(context), identityKeyPair, registrationId, keyPrefix)

    internal val challenge = SignalChallenge(prefs.getString("verification.challenge", null)) { token ->
        check(prefs.edit().apply {
            if (token == null) remove("verification.challenge") else putString("verification.challenge", token)
        }.commit()) { "Couldn't save Signal verification state" }
    }

    internal fun requireVerification(body: String): Nothing {
        val token = runCatching { org.json.JSONObject(body).getString("token") }.getOrDefault("")
        // Even an unsupported/malformed challenge must stop automatic sending.
        challenge.requireVerification(token)
        throw SignalVerificationRequired()
    }

    init {
        // Re-seed memory from disk without re-persisting (call super, not our overrides).
        for ((key, value) in prefs.all) {
            // The ACI store must not load the PNI namespace, and the PNI store must not
            // load ACI sessions. Metadata rows are plain strings, not records.
            if (keyPrefix.isEmpty()) {
                if (key.startsWith(PNI_PREFIX)) continue
            } else if (!key.startsWith(keyPrefix)) {
                continue
            }
            val logical = key.removePrefix(keyPrefix)
            if (logical.startsWith(META)) continue
            // Decode inside the guard: this store shares its prefs file, and one entry that isn't
            // a base-64 record (or isn't a String at all) used to throw straight out of the
            // constructor and take the whole app down at launch. Skip the row, keep the rest.
            runCatching {
                val bytes = Base64.decode(value as String, Base64.NO_WRAP)
                when {
                    logical.startsWith(PRE) ->
                        super.storePreKey(logical.idAfter(PRE), PreKeyRecord(bytes))
                    logical.startsWith(SIGNED) ->
                        super.storeSignedPreKey(logical.idAfter(SIGNED), SignedPreKeyRecord(bytes))
                    logical.startsWith(KYBER) ->
                        super.storeKyberPreKey(logical.idAfter(KYBER), KyberPreKeyRecord(bytes))
                    logical.startsWith(SESSION) ->
                        super.storeSession(logical.addrAfter(SESSION), SessionRecord(bytes))
                    logical.startsWith(IDENTITY) ->
                        super.saveIdentity(logical.addrAfter(IDENTITY), IdentityKey(bytes))
                    logical.startsWith(SENDERKEY) -> {
                        val rest = logical.removePrefix(SENDERKEY)
                        val uuid = java.util.UUID.fromString(rest.substringAfterLast('.'))
                        val addrPart = rest.substringBeforeLast('.')
                        val device = addrPart.substringAfterLast('.').toInt()
                        val addr = SignalProtocolAddress(addrPart.substringBeforeLast('.'), device)
                        super.storeSenderKey(addr, uuid, SenderKeyRecord(bytes))
                    }
                }
            }
        }
    }

    internal fun hasSignedPreKey(): Boolean =
        runCatching { loadSignedPreKeys().isNotEmpty() }.getOrDefault(false)

    internal fun meta(name: String): String? = prefs.getString(prefKey("$META$name"), null)

    internal fun putMeta(name: String, value: String) {
        check(prefs.edit().putString(prefKey("$META$name"), value).commit()) { "Couldn't persist Signal keys" }
    }

    /** Cache a contact's 32-byte profile key so GroupV2 creation can add them directly. */
    internal fun saveProfileKey(aci: String, key: ByteArray) {
        if (aci.isBlank() || key.size != 32) return
        if (profileKey(aci)?.contentEquals(key) == true) return
        put("$PROFILE_KEY$aci", key)
    }

    internal fun profileKey(aci: String): ByteArray? =
        prefs.getString(prefKey("$PROFILE_KEY$aci"), null)?.let { encoded ->
            runCatching { java.util.Base64.getDecoder().decode(encoded) }.getOrNull()
        }?.takeIf { it.size == 32 }

    /** Persist a full prekey set and its ids before anything is uploaded, so a retry uploads the same keys. */
    internal fun commitIdentityMaterial(keys: IdentityKeys) {
        // Persist all prekey records + metadata in one atomic commit before mutating in-memory state.
        commitIdentityMaterialRecords(stringPrefs(), keyPrefix, keys.toSerializedMaterial())
        super.storeSignedPreKey(keys.signedPreKey.id, keys.signedPreKey)
        super.storeKyberPreKey(keys.lastResortKyberPreKey.id, keys.lastResortKyberPreKey)
        keys.oneTimePreKeys.forEach { super.storePreKey(it.id, it) }
        keys.oneTimeKyberPreKeys.forEach { super.storeKyberPreKey(it.id, it) }
    }

    internal fun loadIdentityMaterial(identity: IdentityKeyPair, registrationId: Int): IdentityKeys? {
        val stored = loadIdentityMaterialRecords(stringPrefs(), keyPrefix) ?: return null
        return runCatching { identityKeysFrom(stored, identity, registrationId) }.getOrNull()
    }

    internal fun identityKeysFrom(
        stored: SerializedIdentityMaterial,
        identity: IdentityKeyPair,
        registrationId: Int,
    ): IdentityKeys = IdentityKeys(
        identityKeyPair = identity,
        registrationId = registrationId,
        signedPreKey = SignedPreKeyRecord(stored.signedRecord),
        lastResortKyberPreKey = KyberPreKeyRecord(stored.lastResortKyberRecord),
        oneTimePreKeys = stored.oneTimePreKeys.map { (_, bytes) -> PreKeyRecord(bytes) },
        oneTimeKyberPreKeys = stored.oneTimeKyberPreKeys.map { (_, bytes) -> KyberPreKeyRecord(bytes) },
    )

    private fun IdentityKeys.toSerializedMaterial() = SerializedIdentityMaterial(
        signedId = signedPreKey.id,
        signedRecord = signedPreKey.serialize(),
        lastResortKyberId = lastResortKyberPreKey.id,
        lastResortKyberRecord = lastResortKyberPreKey.serialize(),
        oneTimePreKeys = oneTimePreKeys.map { it.id to it.serialize() },
        oneTimeKyberPreKeys = oneTimeKyberPreKeys.map { it.id to it.serialize() },
    )

    private fun stringPrefs(): StringPrefs = object : StringPrefs {
        override fun keys() = prefs.all.keys
        override fun get(key: String) = prefs.getString(key, null)
        override fun putAll(entries: Map<String, String>) {
            val edit = prefs.edit()
            entries.forEach { (key, value) -> edit.putString(key, value) }
            check(edit.commit()) { "Couldn't persist Signal keys" }
        }
    }

    override fun storePreKey(id: Int, record: PreKeyRecord) {
        super.storePreKey(id, record); put("$PRE$id", record.serialize())
    }

    override fun removePreKey(id: Int) {
        super.removePreKey(id); prefs.edit().remove(prefKey("$PRE$id")).apply()
    }

    override fun storeSignedPreKey(id: Int, record: SignedPreKeyRecord) {
        super.storeSignedPreKey(id, record); put("$SIGNED$id", record.serialize())
    }

    override fun removeSignedPreKey(id: Int) {
        super.removeSignedPreKey(id); prefs.edit().remove(prefKey("$SIGNED$id")).apply()
    }

    override fun storeKyberPreKey(id: Int, record: KyberPreKeyRecord) {
        super.storeKyberPreKey(id, record); put("$KYBER$id", record.serialize())
    }

    override fun storeSession(address: SignalProtocolAddress, record: SessionRecord) {
        super.storeSession(address, record); put("$SESSION${address.key()}", record.serialize())
    }

    override fun deleteSession(address: SignalProtocolAddress) {
        super.deleteSession(address); prefs.edit().remove(prefKey("$SESSION${address.key()}")).apply()
    }

    override fun isTrustedIdentity(
        address: SignalProtocolAddress,
        identityKey: IdentityKey,
        direction: IdentityKeyStore.Direction,
    ): Boolean = trustedFor(
        direction == IdentityKeyStore.Direction.SENDING,
        getIdentity(address)?.serialize(),
        identityKey.serialize(),
    )

    override fun saveIdentity(
        address: SignalProtocolAddress,
        identityKey: IdentityKey,
    ): IdentityKeyStore.IdentityChange {
        val change = super.saveIdentity(address, identityKey)
        put("$IDENTITY${address.key()}", identityKey.serialize())
        if (change == IdentityKeyStore.IdentityChange.REPLACED_EXISTING) noteSafetyNumberChanged(address.name)
        return change
    }

    private val outgoingGroup = ThreadLocal<String?>()

    internal fun beginOutgoingGroup(groupId: String?) { outgoingGroup.set(groupId) }
    internal fun endOutgoingGroup() { outgoingGroup.remove() }

    /** The ACI string is stored, never logged. */
    internal fun noteSafetyNumberChanged(aci: String) {
        if (aci.isBlank()) return
        val edit = prefs.edit().putString(prefKey("safety.$aci"), "1")
        outgoingGroup.get()?.let { edit.putString(prefKey("safety-group.$it"), "1") }
        edit.apply()
        signalInfo("SignalDelivery", "stage=identity-changed")
    }

    internal fun hasSafetyWarning(externalId: String): Boolean =
        if (externalId.startsWith("group:")) prefs.getString(prefKey("safety-group.$externalId"), null) == "1"
        else prefs.getString(prefKey("safety.$externalId"), null) == "1"

    internal fun savePendingPlaintext(key: String, value: PendingPlaintext) {
        put("pending-plain.$key", value.encode())
    }

    internal fun loadPendingPlaintext(key: String): PendingPlaintext? =
        prefs.getString(prefKey("pending-plain.$key"), null)?.let { encoded ->
            runCatching { PendingPlaintext.decode(android.util.Base64.decode(encoded, android.util.Base64.NO_WRAP)) }.getOrNull()
        }

    internal fun hasPendingPlaintext(key: String): Boolean =
        prefs.getString(prefKey("pending-plain.$key"), null) != null

    internal fun clearPendingPlaintext(key: String) {
        prefs.edit().remove(prefKey("pending-plain.$key")).apply()
    }

    override fun storeSenderKey(
        sender: SignalProtocolAddress,
        distributionId: java.util.UUID,
        record: SenderKeyRecord,
    ) {
        super.storeSenderKey(sender, distributionId, record)
        put("$SENDERKEY${sender.key()}.$distributionId", record.serialize())
    }

    private fun put(key: String, bytes: ByteArray) {
        // java.util.Base64 matches Android's NO_WRAP alphabet, and the Android stub used by
        // JVM unit tests throws on android.util.Base64.
        prefs.edit().putString(prefKey(key), java.util.Base64.getEncoder().encodeToString(bytes)).apply()
    }

    private fun prefKey(key: String) = keyPrefix + key

    // Serialize group attempts, including retries, across all sender instances.
    private val groupSendLocks = Array(64) { Any() }
    internal fun groupSendLock(key: String): Any = groupSendLocks[(key.hashCode() and Int.MAX_VALUE) % groupSendLocks.size]

    internal fun groupDelivery(key: String): GroupDelivery? = prefs.getString(key, null)?.let {
        GroupDelivery.decode(Base64.decode(it, Base64.NO_WRAP))
    }

    internal fun saveGroupDelivery(key: String, delivery: GroupDelivery) {
        check(prefs.edit().putString(key, Base64.encodeToString(delivery.encode(), Base64.NO_WRAP)).commit()) {
            "Couldn't persist group delivery progress"
        }
    }

    // Include the primary device as well as linked devices, including sessions restored at startup.
    @Synchronized
    internal fun sendingDevices(aci: String): List<Int> = prefs.all.keys
        .filter { it.startsWith("$keyPrefix$SESSION$aci.") }
        .mapNotNull { it.removePrefix(keyPrefix).substringAfterLast('.').toIntOrNull() }
        .filter { loadSession(SignalProtocolAddress(aci, it)).hasSenderChain() }

    internal fun checkSendCooldown(aci: String, endpoint: String) {
        val until = prefs.getLong("cooldown.$endpoint.$aci", 0)
        if (until > System.currentTimeMillis())
            throw com.sidephone.aviary.transport.SendDeferredException(until)
    }

    internal fun deferSend(aci: String, endpoint: String, retryAfter: String?): Nothing {
        val now = System.currentTimeMillis()
        val until = retryAfter?.toLongOrNull()?.takeIf { it in 0..31536000 }
            ?.let { now + it * 1000 }
            ?: runCatching { java.time.ZonedDateTime.parse(retryAfter, java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() }.getOrNull()
            ?: (now + 300_000)
        val deadline = maxOf(now + 1_000, until)
        check(prefs.edit().putLong("cooldown.$endpoint.$aci", deadline).commit())
        throw com.sidephone.aviary.transport.SendDeferredException(deadline)
    }

    /** Wipe all persisted key/session state (used when re-linking). */
    fun clear() {
        challenge.state.value?.let { challenge.accepted(it) }
        check(prefs.edit().clear().commit()) { "Couldn't persist Signal keys" }
    }

    private fun String.idAfter(prefix: String) = removePrefix(prefix).toInt()

    private fun String.addrAfter(prefix: String): SignalProtocolAddress {
        val rest = removePrefix(prefix)
        val device = rest.substringAfterLast('.').toInt()
        return SignalProtocolAddress(rest.substringBeforeLast('.'), device)
    }

    private fun SignalProtocolAddress.key() = "$name.$deviceId"

    companion object {
        private const val PRE = PREKEY_PREFIX
        private const val SIGNED = SIGNED_PREFIX
        private const val KYBER = KYBER_PREFIX
        private const val SESSION = "session."
        private const val IDENTITY = "identity."
        private const val SENDERKEY = "senderkey."
        private const val PROFILE_KEY = "profilekey."
        private const val META = META_PREFIX
        private const val PNI_PREFIX = "pni."

        /**
         * Sending trust used by [isTrustedIdentity]. A changed key is not trusted, so
         * SessionBuilder throws once; the sender saves it and builds the session again.
         * Receiving stays trusted so an incoming message is not dropped on the same change.
         * No stored key is trusted (first use).
         */
        internal fun trustedFor(sending: Boolean, stored: ByteArray?, presented: ByteArray): Boolean {
            if (!sending) return true
            return stored == null || stored.contentEquals(presented)
        }
    }
}

private fun encryptedSignalStore(context: Context): SharedPreferences {
    val masterKey = MasterKey.Builder(context)
        .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
        .build()
    return EncryptedSharedPreferences.create(
        context, "aviary_signal_store", masterKey,
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
    )
}
