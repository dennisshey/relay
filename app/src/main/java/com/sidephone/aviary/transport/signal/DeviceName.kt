package com.sidephone.aviary.transport.signal

import com.sidephone.aviary.transport.signal.MiniProto.Writer
import org.signal.libsignal.protocol.ecc.ECKeyPair
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Signal encrypts a linked device's display name so the server never sees it.
 * Scheme (matches Signal's DeviceNameCipher): ECDH(ephemeral, identityPublic) →
 * nested HMAC-derived synthetic IV + cipher key → AES-256-CTR. Serialized as the
 * DeviceName proto { ephemeralPublic=1, syntheticIv=2, ciphertext=3 }.
 */
object DeviceName {

    fun encryptBase64(name: String, identityKeyPair: org.signal.libsignal.protocol.IdentityKeyPair): String {
        val ephemeral: ECKeyPair = ECKeyPair.generate()
        val identityPublic = identityKeyPair.publicKey.publicKey // ECPublicKey
        val masterSecret = ephemeral.privateKey.calculateAgreement(identityPublic)
        return encryptWithSecretBase64(name, ephemeral.publicKey.serialize(), masterSecret)
    }

    internal fun encryptWithSecretBase64(
        name: String,
        ephemeralPublicSerialized: ByteArray,
        masterSecret: ByteArray,
    ): String {
        val plaintext = name.encodeToByteArray()

        val authKey = hmac(masterSecret, "auth".encodeToByteArray())
        val syntheticIv = hmac(authKey, plaintext).copyOf(16)

        val cipherKeyKey = hmac(masterSecret, "cipher".encodeToByteArray())
        val cipherKey = hmac(cipherKeyKey, syntheticIv)

        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(cipherKey, "AES"),
            IvParameterSpec(ByteArray(16)),
        )
        val ciphertext = cipher.doFinal(plaintext)

        val proto = Writer()
            .bytes(1, ephemeralPublicSerialized)
            .bytes(2, syntheticIv)
            .bytes(3, ciphertext)
            .toByteArray()
        return Base64.getEncoder().encodeToString(proto)
    }

    private fun hmac(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }
}
