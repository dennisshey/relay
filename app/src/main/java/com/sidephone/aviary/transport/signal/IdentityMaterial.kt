package com.sidephone.aviary.transport.signal

import java.util.Base64

internal const val PREKEY_PREFIX = "prekey."
internal const val SIGNED_PREFIX = "signed."
internal const val KYBER_PREFIX = "kyber."
internal const val META_PREFIX = "meta."

/** Prefs rows as already-encoded strings. The protocol store adapts its encrypted prefs to this. */
internal interface StringPrefs {
    fun keys(): Set<String>
    fun get(key: String): String?
    fun putAll(entries: Map<String, String>)
}

/**
 * Private halves of one identity, stored beside their ids so a reload does not have to parse
 * libsignal's native format to tell a last-resort Kyber key from a one-time one.
 */
internal data class SerializedIdentityMaterial(
    val signedId: Int,
    val signedRecord: ByteArray,
    val lastResortKyberId: Int,
    val lastResortKyberRecord: ByteArray,
    val oneTimePreKeys: List<Pair<Int, ByteArray>>,
    val oneTimeKyberPreKeys: List<Pair<Int, ByteArray>>,
)

/**
 * Write one identity's prekeys under [prefix]. Other rows, including the other identity, are left as they are.
 * [AviaryProtocolStore.commitIdentityMaterial] persists through this.
 */
internal fun commitIdentityMaterialRecords(
    prefs: StringPrefs,
    prefix: String,
    material: SerializedIdentityMaterial,
) {
    val entries = linkedMapOf<String, String>()
    fun put(key: String, bytes: ByteArray) {
        entries[prefix + key] = Base64.getEncoder().encodeToString(bytes)
    }
    put("$SIGNED_PREFIX${material.signedId}", material.signedRecord)
    put("$KYBER_PREFIX${material.lastResortKyberId}", material.lastResortKyberRecord)
    material.oneTimePreKeys.forEach { (id, bytes) -> put("$PREKEY_PREFIX$id", bytes) }
    material.oneTimeKyberPreKeys.forEach { (id, bytes) -> put("$KYBER_PREFIX$id", bytes) }
    entries[prefix + META_PREFIX + "signedPreKeyId"] = material.signedId.toString()
    entries[prefix + META_PREFIX + "lastResortKyberId"] = material.lastResortKyberId.toString()
    prefs.putAll(entries)
}

/** Inverse of [commitIdentityMaterialRecords]. Null when the signed id or either repeated-use record is missing. */
internal fun loadIdentityMaterialRecords(prefs: StringPrefs, prefix: String): SerializedIdentityMaterial? {
    val signedId = prefs.get(prefix + META_PREFIX + "signedPreKeyId")?.toIntOrNull() ?: return null
    val kyberId = prefs.get(prefix + META_PREFIX + "lastResortKyberId")?.toIntOrNull() ?: return null
    val signed = decode(prefs.get(prefix + SIGNED_PREFIX + signedId)) ?: return null
    val lastResort = decode(prefs.get(prefix + KYBER_PREFIX + kyberId)) ?: return null
    fun rows(keyPrefix: String, skip: Int? = null) = prefs.keys()
        .asSequence()
        .filter { it.startsWith(prefix + keyPrefix) }
        .mapNotNull { key ->
            val id = key.removePrefix(prefix + keyPrefix).toIntOrNull() ?: return@mapNotNull null
            if (id == skip) return@mapNotNull null
            val bytes = decode(prefs.get(key)) ?: return@mapNotNull null
            id to bytes
        }
        .sortedBy { it.first }
        .toList()
    return SerializedIdentityMaterial(
        signedId = signedId,
        signedRecord = signed,
        lastResortKyberId = kyberId,
        lastResortKyberRecord = lastResort,
        oneTimePreKeys = rows(PREKEY_PREFIX),
        oneTimeKyberPreKeys = rows(KYBER_PREFIX, skip = kyberId),
    )
}

/**
 * What to upload for a PNI repair. A failed reload must not mint a second set: that upload would
 * replace the server's copy, and the private halves of the set already stored would no longer match it.
 * [mint] runs only for [PniRepairAction.GENERATE].
 */
internal fun <T> keysForPniRepair(action: PniRepairAction, stored: T?, mint: () -> T): T? = when (action) {
    PniRepairAction.NONE -> null
    PniRepairAction.GENERATE -> mint()
    PniRepairAction.UPLOAD_STORED -> stored ?: error("Stored PNI prekeys could not be reloaded")
}

private fun decode(value: String?): ByteArray? =
    value?.let { runCatching { Base64.getDecoder().decode(it) }.getOrNull() }
