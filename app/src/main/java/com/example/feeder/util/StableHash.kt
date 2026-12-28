package com.example.feeder.util

import java.security.MessageDigest

/**
 * Deterministic short hashes for stable ids (menu item ids, event keys).
 * Pure JVM; the same input always yields the same id across runs and devices.
 */
internal object StableHash {

    private const val HEX = "0123456789abcdef"

    fun sha256(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
        return buildString(digest.size * 2) {
            for (byte in digest) {
                val value = byte.toInt() and 0xFF
                append(HEX[value ushr 4])
                append(HEX[value and 0x0F])
            }
        }
    }

    /** First [chars] hex characters of the SHA-256 of [text]. */
    fun short(text: String, chars: Int = 12): String =
        sha256(text).take(chars.coerceIn(1, 64))
}
