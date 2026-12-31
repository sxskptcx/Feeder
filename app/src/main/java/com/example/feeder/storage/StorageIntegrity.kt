package com.example.feeder.storage

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.security.MessageDigest

/**
 * Phase 2.7 - integrity envelope for every JSON document Feeder persists.
 *
 * Each logical file is stored as one envelope object:
 *
 * ```json
 * {
 *   "format": "feeder-storage",
 *   "schema": 1,
 *   "generation": 42,
 *   "savedAt": 1797359875818,
 *   "sha256": "<hex digest of payload>",
 *   "payload": "<the original JSON document as a string>"
 * }
 * ```
 *
 * Why an envelope instead of raw JSON:
 *  - a truncated/corrupted file is detected by the checksum and can be
 *    recovered from the previous generation instead of silently reading as
 *    "empty" (which used to lose the whole pool/menu on a bad write);
 *  - `schema` lets future versions migrate old data instead of guessing;
 *  - a file written by a NEWER app version is refused instead of being
 *    overwritten with older, lossier data (downgrade protection);
 *  - `generation` makes the newest valid copy unambiguous.
 *
 * This object is pure JVM code (no Android imports) so every corruption /
 * legacy / downgrade case is unit-testable (StorageIntegrityTest).
 */
object StorageIntegrity {

    const val FORMAT = "feeder-storage"

    /** Current on-disk schema. Bump together with a migration in [FeedStorage]. */
    const val SCHEMA = 1

    /**
     * Defensive bound: a corrupted length header must never make the app
     * allocate/parse gigabytes. Real documents stay far below this - played and
     * rejected candidate rows are compacted to identity + flags (Phase 2.8),
     * eat logs are monthly shards and derived caches are prunable - so the
     * bound is a corruption guard, not a feed-content limit.
     */
    const val MAX_PAYLOAD_CHARS = 32 * 1024 * 1024

    @Serializable
    data class Envelope(
        val format: String = FORMAT,
        val schema: Int = SCHEMA,
        val generation: Long = 1L,
        val savedAt: Long = 0L,
        val sha256: String = "",
        val payload: String = "",
    )

    /** A validated document read from disk. */
    data class StoredDocument(
        val payload: String,
        val schema: Int,
        val generation: Long,
        val savedAt: Long,
        val sha256: String,
    )

    /** Result of decoding one file. */
    sealed interface Decoded {
        /** Valid current-format envelope. */
        data class Current(val document: StoredDocument) : Decoded

        /** Pre-2.7 raw JSON file: accepted once, rewritten in envelope form. */
        data class Legacy(val payload: String) : Decoded

        /** Written by a newer app version: never overwrite or downgrade it. */
        data class NewerSchema(val schema: Int) : Decoded

        /** Unparseable or checksum mismatch. */
        data object Corrupt : Decoded

        /** File does not exist / is blank. */
        data object Missing : Decoded
    }

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    /**
     * Replaces unpaired UTF-16 surrogates with U+FFFD so UTF-8 disk writes and
     * checksum verification stay deterministic (a title truncated at an emoji
     * boundary must never make a document unverifiable).
     */
    fun sanitizeUnicode(text: String): String {
        var needsFix = false
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (Character.isHighSurrogate(c)) {
                if (i + 1 < text.length && Character.isLowSurrogate(text[i + 1])) {
                    i += 2
                    continue
                }
                needsFix = true
                break
            }
            if (Character.isLowSurrogate(c)) {
                needsFix = true
                break
            }
            i++
        }
        if (!needsFix) return text
        val sb = StringBuilder(text.length)
        i = 0
        while (i < text.length) {
            val c = text[i]
            if (Character.isHighSurrogate(c) &&
                i + 1 < text.length &&
                Character.isLowSurrogate(text[i + 1])
            ) {
                sb.append(c).append(text[i + 1])
                i += 2
            } else if (Character.isSurrogate(c)) {
                sb.append('\uFFFD')
                i++
            } else {
                sb.append(c)
                i++
            }
        }
        return sb.toString()
    }

    /** Stable SHA-256 hex digest used to detect truncation/bit rot. */
    fun sha256(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        return digest.digest(text.toByteArray(Charsets.UTF_8))
            .joinToString(separator = "") { byte -> "%02x".format(byte) }
    }

    /** Wraps [payload] into a self-describing, checksummed envelope. */
    fun encode(
        payload: String,
        generation: Long,
        savedAt: Long = System.currentTimeMillis(),
        schema: Int = SCHEMA,
    ): String {
        val envelope = Envelope(
            format = FORMAT,
            schema = schema,
            generation = generation.coerceAtLeast(1L),
            savedAt = savedAt,
            sha256 = sha256(payload),
            payload = payload,
        )
        return json.encodeToString(Envelope.serializer(), envelope)
    }

    /**
     * Decodes [text] without touching the filesystem:
     *  - envelope with matching checksum -> [Decoded.Current]
     *  - envelope with bad checksum/short payload -> [Decoded.Corrupt]
     *  - envelope from a newer schema -> [Decoded.NewerSchema]
     *  - anything else that is valid JSON -> [Decoded.Legacy]
     *  - invalid JSON -> [Decoded.Corrupt]
     */
    fun decode(text: String?): Decoded {
        if (text.isNullOrBlank()) return Decoded.Missing
        val element = try {
            json.parseToJsonElement(text)
        } catch (_: Exception) {
            return Decoded.Corrupt
        }
        // Legacy documents are always a JSON object or array. A bare
        // primitive/string is garbage, not a document (kotlinx parses
        // unquoted junk as a primitive, so this distinction matters).
        val obj = element as? JsonObject
            ?: return if (element is kotlinx.serialization.json.JsonArray) {
                Decoded.Legacy(text)
            } else {
                Decoded.Corrupt
            }
        val format = (obj["format"] as? JsonPrimitive)?.contentOrNull
        if (format != FORMAT) return Decoded.Legacy(text)
        val envelope = try {
            json.decodeFromJsonElement(Envelope.serializer(), obj)
        } catch (_: Exception) {
            return Decoded.Corrupt
        }
        if (envelope.schema > SCHEMA) return Decoded.NewerSchema(envelope.schema)
        if (envelope.payload.length > MAX_PAYLOAD_CHARS) return Decoded.Corrupt
        if (envelope.sha256.isEmpty() || envelope.sha256 != sha256(envelope.payload)) {
            return Decoded.Corrupt
        }
        return Decoded.Current(
            StoredDocument(
                payload = envelope.payload,
                schema = envelope.schema,
                generation = envelope.generation,
                savedAt = envelope.savedAt,
                sha256 = envelope.sha256,
            ),
        )
    }

    /** True when [text] is a valid Feeder document (current or legacy). */
    fun isFeederDocument(text: String?): Boolean = when (decode(text)) {
        is Decoded.Current, is Decoded.Legacy -> true
        else -> false
    }

    /** Payload of a valid document, or null (corrupt/missing/newer). */
    fun payloadOrNull(text: String?): String? = when (val decoded = decode(text)) {
        is Decoded.Current -> decoded.document.payload
        is Decoded.Legacy -> decoded.payload
        else -> null
    }
}
