package com.sidephone.aviary.transport.signal

import org.signal.libsignal.protocol.UntrustedIdentityException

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
