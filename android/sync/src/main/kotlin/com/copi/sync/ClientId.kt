package com.copi.sync

import java.security.SecureRandom
import java.util.Random

/**
 * Identifies this client to the copi server so it can recognise (and drop) its own messages when the
 * server broadcasts them back. Same `<os>-<unique>` shape as the Rust client's (`macos-1766400000123456`).
 *
 * Purely random: no device identifier, account or any other personal data goes into it. One id per
 * process/service run is enough, the server keeps no state about it.
 */
public object ClientId {
    public const val PREFIX: String = "android-"

    private const val RANDOM_BYTES = 8

    private val secureRandom = SecureRandom()

    /** `android-` followed by 64 random bits as 16 lowercase hex digits. */
    public fun generate(random: Random = secureRandom): String {
        val bytes = ByteArray(RANDOM_BYTES).also(random::nextBytes)
        return PREFIX + bytes.joinToString("") { "%02x".format(it) }
    }
}
