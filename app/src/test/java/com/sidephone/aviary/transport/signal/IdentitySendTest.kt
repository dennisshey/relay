package com.sidephone.aviary.transport.signal

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.signal.libsignal.protocol.IdentityKey
import org.signal.libsignal.protocol.IdentityKeyPair
import org.signal.libsignal.protocol.SignalProtocolAddress
import org.signal.libsignal.protocol.UntrustedIdentityException
import org.signal.libsignal.protocol.ecc.ECPrivateKey
import org.signal.libsignal.protocol.state.IdentityKeyStore

class IdentitySendTest {
    @Test fun sendingTrustRejectsAChangedKey() {
        assertFalse(AviaryProtocolStore.trustedFor(sending = true, byteArrayOf(1), byteArrayOf(2)))
        assertTrue(AviaryProtocolStore.trustedFor(sending = false, byteArrayOf(1), byteArrayOf(2)))
        assertTrue(AviaryProtocolStore.trustedFor(sending = true, stored = null, byteArrayOf(2)))
    }

    @Test fun acceptIdentityOnceSavesTheBundleKeyWhenTheExceptionKeyIsNull() {
        val prefs = MemoryPrefs()
        val store = AviaryProtocolStore(prefs, localIdentity, registrationId = 1, keyPrefix = "")
        val address = NamedAddress("member", 1)
        val oldKey = BytesIdentityKey(byteArrayOf(1, 2, 3))
        val bundleKey = BytesIdentityKey(byteArrayOf(9, 9, 9))
        pin += oldKey
        pin += bundleKey
        store.saveIdentity(address, oldKey)
        assertFalse(store.hasSafetyWarning("member"))

        var builds = 0
        acceptIdentityOnce(store, address, bundleKey) {
            builds++
            if (!store.isTrustedIdentity(address, bundleKey, IdentityKeyStore.Direction.SENDING)) {
                val rejected = UntrustedIdentityException("member")
                assertNull(rejected.untrustedIdentity)
                throw rejected
            }
        }

        assertEquals(2, builds)
        assertTrue(bundleKey.serialize().contentEquals(store.getIdentity(address)!!.serialize()))
        assertTrue(store.isTrustedIdentity(address, bundleKey, IdentityKeyStore.Direction.SENDING))
        assertFalse(store.isTrustedIdentity(address, oldKey, IdentityKeyStore.Direction.SENDING))
        assertTrue(store.hasSafetyWarning("member"))
        assertEquals(1, prefs.writes.count { it.startsWith("safety.") })
    }

    @Test fun aSecondRejectionStops() {
        var attempts = 0
        val error = runCatching {
            acceptChangedIdentityOnce(accept = { }) {
                attempts++
                throw UntrustedIdentityException("member")
            }
        }.exceptionOrNull()
        assertTrue(error is UntrustedIdentityException)
        assertEquals(2, attempts)
    }

    /**
     * Identity bytes without the native key parser. [equals] and [serialize] stay in Java so
     * [AviaryProtocolStore.saveIdentity] can record a replacement on the JVM.
     */
    private class BytesIdentityKey(private val bytes: ByteArray) : IdentityKey(1L) {
        override fun serialize(): ByteArray = bytes.copyOf()
        override fun equals(other: Any?): Boolean = other is BytesIdentityKey && bytes.contentEquals(other.bytes)
        override fun hashCode(): Int = bytes.contentHashCode()
    }

    /** Address name and device id without the native protocol-address constructor. */
    private class NamedAddress(private val aci: String, private val device: Int) : SignalProtocolAddress(1L) {
        override fun getName(): String = aci
        override fun getDeviceId(): Int = device
        override fun release(nativeHandle: Long) = Unit
    }

    private class MemoryPrefs : SharedPreferences {
        private val values = linkedMapOf<String, Any>()
        val writes = mutableListOf<String>()

        override fun getAll(): Map<String, *> = values.toMap()
        override fun getString(key: String?, defValue: String?): String? = values[key] as? String ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues
        override fun getInt(key: String?, defValue: Int): Int = values[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = values[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = values[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = values[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = values.containsKey(key)
        override fun edit(): SharedPreferences.Editor = Editor()
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

        private inner class Editor : SharedPreferences.Editor {
            private val pending = linkedMapOf<String, Any?>()
            private val removed = mutableSetOf<String>()
            private var clearing = false

            override fun putString(key: String?, value: String?): SharedPreferences.Editor {
                if (key != null) {
                    pending[key] = value
                    writes += key
                }
                return this
            }

            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor = this
            override fun putInt(key: String?, value: Int): SharedPreferences.Editor = put(key, value)
            override fun putLong(key: String?, value: Long): SharedPreferences.Editor = put(key, value)
            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = put(key, value)
            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = put(key, value)
            override fun remove(key: String?): SharedPreferences.Editor {
                if (key != null) removed += key
                return this
            }

            override fun clear(): SharedPreferences.Editor {
                clearing = true
                return this
            }

            override fun commit(): Boolean {
                flush()
                return true
            }

            override fun apply() {
                flush()
            }

            private fun put(key: String?, value: Any): SharedPreferences.Editor {
                if (key != null) pending[key] = value
                return this
            }

            private fun flush() {
                if (clearing) values.clear()
                removed.forEach { values.remove(it) }
                pending.forEach { (key, value) ->
                    if (value == null) values.remove(key) else values[key] = value
                }
            }
        }
    }

    private companion object {
        val pin = mutableListOf<Any>()
        val localIdentity: IdentityKeyPair = IdentityKeyPair(IdentityKey(1L), ECPrivateKey(1L)).also { pin += it }
    }
}
