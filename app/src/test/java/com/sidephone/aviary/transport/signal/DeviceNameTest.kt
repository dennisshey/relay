package com.sidephone.aviary.transport.signal

import org.bouncycastle.crypto.agreement.X25519Agreement
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PublicKeyParameters
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.signal.libsignal.protocol.IdentityKeyPair
import org.signal.libsignal.protocol.ecc.ECPublicKey
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

class DeviceNameTest {

    @Test
    fun encryptBase64RoundTripsWithSignalDeviceNameCipherDecryption() {
        val expectedName = "Relay (SP-01)"
        val libsignalPair = runCatching { IdentityKeyPair.generate() }.getOrNull()

        val encoded: String
        val computeMasterSecret: (ByteArray) -> ByteArray
        if (libsignalPair != null) {
            encoded = DeviceName.encryptBase64(expectedName, libsignalPair)
            computeMasterSecret = { ephemeralPublicBytes ->
                libsignalPair.privateKey.calculateAgreement(ECPublicKey(ephemeralPublicBytes))
            }
        } else {
            val rng = SecureRandom()
            val identityPrivate = X25519PrivateKeyParameters(rng)
            val identityPublic = identityPrivate.generatePublicKey()
            val ephemeralPrivate = X25519PrivateKeyParameters(rng)
            val ephemeralPublic = ephemeralPrivate.generatePublicKey()
            val masterSecret = x25519Agreement(ephemeralPrivate, identityPublic.encoded)
            val ephemeralSerialized = byteArrayOf(0x05) + ephemeralPublic.encoded

            encoded = DeviceName.encryptWithSecretBase64(expectedName, ephemeralSerialized, masterSecret)
            computeMasterSecret = { ephemeralPublicBytes ->
                x25519Agreement(identityPrivate, ephemeralPublicBytes.copyOfRange(1, 33))
            }
        }

        // Standard Base64 without line breaks.
        assertFalse(encoded.contains('\n'))
        assertFalse(encoded.contains('\r'))

        val protoBytes = Base64.getDecoder().decode(encoded)
        val fields = MiniProto.parse(protoBytes)

        val ephemeralPublic = MiniProto.bytesField(fields, 1)
        val syntheticIv = MiniProto.bytesField(fields, 2)
        val ciphertext = MiniProto.bytesField(fields, 3)

        assertNotNull(ephemeralPublic)
        assertNotNull(syntheticIv)
        assertNotNull(ciphertext)

        assertEquals(33, ephemeralPublic!!.size)
        assertEquals(0x05.toByte(), ephemeralPublic[0])
        assertEquals(16, syntheticIv!!.size)
        assertTrue(ciphertext!!.isNotEmpty())

        // Signal Android DeviceNameCipher decryption algorithm:
        val masterSecret = computeMasterSecret(ephemeralPublic)
        val cipherKeyKey = hmacSha256(masterSecret, "cipher".encodeToByteArray())
        val cipherKey = hmacSha256(cipherKeyKey, syntheticIv)

        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(cipherKey, "AES"),
            IvParameterSpec(ByteArray(16)),
        )
        val plaintext = cipher.doFinal(ciphertext)

        val authKey = hmacSha256(masterSecret, "auth".encodeToByteArray())
        val computedSyntheticIv = hmacSha256(authKey, plaintext).copyOf(16)
        assertTrue(
            "Computed nested-HMAC syntheticIv did not match encoded syntheticIv",
            MessageDigest.isEqual(computedSyntheticIv, syntheticIv),
        )
        assertEquals(expectedName, plaintext.decodeToString())

        // Sanity check: the old single-HMAC derivation must NOT match the syntheticIv.
        val legacySingleHmacIv = Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(masterSecret, "HmacSHA256"))
            update("auth".encodeToByteArray())
            update(plaintext)
            doFinal().copyOf(16)
        }
        assertFalse(MessageDigest.isEqual(legacySingleHmacIv, syntheticIv))
    }

    private fun x25519Agreement(
        privateKey: X25519PrivateKeyParameters,
        publicKeyRaw32: ByteArray,
    ): ByteArray {
        val shared = ByteArray(32)
        X25519Agreement().apply { init(privateKey) }
            .calculateAgreement(X25519PublicKeyParameters(publicKeyRaw32, 0), shared, 0)
        return shared
    }

    private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }
}
