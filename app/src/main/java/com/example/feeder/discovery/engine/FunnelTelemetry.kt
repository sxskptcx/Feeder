package com.example.feeder.discovery.engine

/**
 * Structured per-platform discovery funnel:
 * queried → raw → filtered_by_reason → deduped → staged.
 * Pure and serializable so logs, tests and UI diagnostics show exactly where
 * candidates were lost (upstream exhaustion vs filtering vs dedupe).
 */
data class FunnelTelemetry(
    val platform: String,
    val round: Int = 1,
    val queries: List<String> = emptyList(),
    val subreddits: List<String> = emptyList(),
    val raw: Int = 0,
    val filteredByReason: Map<String, Int> = emptyMap(),
    val deduped: Int = 0,
    val staged: Int = 0,
    val upstreamError: String? = null,
    val extra: Map<String, String> = emptyMap(),
) {
    val filteredTotal: Int get() = filteredByReason.values.sum()
    val queried: Int get() = queries.size

    fun toJson(): String {
        val sb = StringBuilder(256)
        sb.append('{')
        sb.append("\"platform\":").append(jstr(platform))
        sb.append(",\"round\":").append(round)
        sb.append(",\"queried\":").append(queried)
        sb.append(",\"queries\":").append(jarr(queries))
        if (subreddits.isNotEmpty()) sb.append(",\"subreddits\":").append(jarr(subreddits))
        sb.append(",\"raw\":").append(raw)
        sb.append(",\"filtered_by_reason\":{")
        val sorted = filteredByReason.toSortedMap().filterValues { it > 0 }
        sorted.entries.forEachIndexed { i, (k, v) ->
            if (i > 0) sb.append(',')
            sb.append(jstr(k)).append(':').append(v)
        }
        sb.append('}')
        sb.append(",\"filtered_total\":").append(filteredTotal)
        sb.append(",\"deduped\":").append(deduped)
        sb.append(",\"staged\":").append(staged)
        if (!upstreamError.isNullOrBlank()) sb.append(",\"upstream_error\":").append(jstr(upstreamError))
        if (extra.isNotEmpty()) {
            sb.append(",\"extra\":{")
            extra.entries.forEachIndexed { i, (k, v) ->
                if (i > 0) sb.append(',')
                sb.append(jstr(k)).append(':').append(jstr(v))
            }
            sb.append('}')
        }
        sb.append('}')
        return sb.toString()
    }

    fun toLogLine(): String = "ENGINE_FUNNEL ${toJson()}"

    private fun jstr(value: String): String {
        val sb = StringBuilder(value.length + 2)
        sb.append('"')
        for (c in value) {
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (c.code < 0x20) sb.append("\\u%04x".format(c.code)) else sb.append(c)
            }
        }
        sb.append('"')
        return sb.toString()
    }

    private fun jarr(values: List<String>): String =
        values.joinToString(prefix = "[", postfix = "]", separator = ",") { jstr(it) }
}

/** Tiny in-memory accumulator used while a platform fetch runs. */
class FunnelBuilder(private val platform: String, private val round: Int) {
    private val queries = LinkedHashSet<String>()
    private val subreddits = LinkedHashSet<String>()
    private val filtered = LinkedHashMap<String, Int>()
    private var raw = 0
    private var deduped = 0
    private var staged = 0
    private var upstreamError: String? = null
    private val extra = LinkedHashMap<String, String>()

    fun addQuery(text: String) { if (text.isNotBlank()) queries += text }
    fun addQueries(texts: Collection<String>) { texts.forEach(::addQuery) }
    fun addSubreddit(sub: String) { if (sub.isNotBlank()) subreddits += sub }
    fun raw(count: Int) { raw += count }
    fun filtered(reason: String, count: Int = 1) {
        if (count <= 0) return
        filtered[reason] = (filtered[reason] ?: 0) + count
    }
    fun deduped(count: Int) { deduped += count }
    fun staged(count: Int) { staged = count }
    fun error(message: String?) { upstreamError = message }
    fun extra(key: String, value: String) { extra[key] = value }

    fun build(): FunnelTelemetry = FunnelTelemetry(
        platform = platform,
        round = round,
        queries = queries.toList(),
        subreddits = subreddits.toList(),
        raw = raw,
        filteredByReason = filtered.toMap(),
        deduped = deduped,
        staged = staged,
        upstreamError = upstreamError,
        extra = extra.toMap(),
    )
}
