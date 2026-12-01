package com.sidephone.aviary.transport.signal

import org.signal.libsignal.protocol.UntrustedIdentityException

import org.signal.libsignal.protocol.IdentityKey
import org.signal.libsignal.protocol.SignalProtocolAddress

/**
 * One changed identity key must not fail every retry. Accept it once and try the session again.
 * A second rejection is returned; this does not loop.
 */
internal fun <T> acceptChangedIdentityOnce(accept: () -> Unit, block: () -> T): T {
    try {
        return block()
    } catch (e: UntrustedIdentityException) {
        accept()
        try {
            return block()
        } catch (again: UntrustedIdentityException) {
            throw again
        }
    }
}

/**
 * SessionBuilder throws before it saves a changed identity. libsignal 0.86.5's JNI builds
 * [UntrustedIdentityException] with only the address name, so [UntrustedIdentityException.getUntrustedIdentity]
 * is null and must not be the key that gets stored. [bundleIdentity] is the key on the prekey
 * bundle being processed. Save that and try the session once more.
 */
internal fun acceptIdentityOnce(
    store: AviaryProtocolStore,
    address: SignalProtocolAddress,
    bundleIdentity: IdentityKey,
    process: () -> Unit,
) {
    acceptChangedIdentityOnce(accept = {
        store.saveIdentity(address, bundleIdentity)
    }) {
        process()
    }
}
