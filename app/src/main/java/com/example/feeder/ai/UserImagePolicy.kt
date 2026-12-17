package com.example.feeder.ai

import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Every rule that keeps the user image bounded, deterministic and safe (2.9b).
 *
 * Pure JVM: no Android, no network, no model, no watchtime. The heuristic and
 * (later) LLM engines only propose observations; this policy owns weights,
 * caps, hierarchy, merges, suppression and summaries.
 *
 * Weight model: an ABSOLUTE 0..1 evidence strength, not a share that shrinks
 * as the profile grows:
 *   weight = saturation(eats) * recency(lastSeen)
 *   saturation(n) = n / (n + 2)       (1 eat = 0.33, 10 eats = 0.83)
 *   recency = 0.5 ^ (ageDays / 180)   (180-day half life)
 * Confidence saturates separately: 1 - e^(-eats/4).
 */
object UserImagePolicy {

    const val FORMAT: String = "feeder-user-image"
    const val VERSION: Int = 2

    const val MAX_DOMAINS: Int = 12
    const val MAX_ACTIVE_FACETS: Int = 160
    const val MAX_DEPTH: Int = 4
    const val MAX_ALIASES: Int = 6
    const val MAX_EXEMPLARS: Int = 3
    const val MAX_SIGNATURES: Int = 40
    const val MAX_LABEL_CHARS: Int = 60
    const val MAX_SUMMARY_CHARS: Int = 1200
    const val MAX_SUPPRESSED: Int = 50
    const val MAX_DISTRIBUTION_KEYS: Int = 16
    const val MAX_EATS: Int = 1_000_000
    const val MAX_DURATION_SEC: Int = 24 * 60 * 60

    /** A model proposal can contribute at most this much weight (3.1b). */
    const val MAX_MODEL_WEIGHT: Double = 0.25

    const val HALF_LIFE_DAYS: Double = 180.0
    const val DORMANT_AFTER_DAYS: Long = 180
    const val DORMANT_WEIGHT: Double = 0.05

    private const val DAY_MS: Long = 24L * 60L * 60L * 1000L
    private const val WHITESPACE = "\\s+"

    // ------------------------------------------------------------------
    // Identity and scalar helpers
    // ------------------------------------------------------------------

    /** Stable id: same kind+label always yields the same facet id. */
    fun facetId(kind: String, label: String): String =
        "f_" + StableHash.short("${kind.lowercase()}|${canonicalLabel(label)}", 12)

    /** Case/whitespace-insensitive label used for matching and dedupe. */
    fun canonicalLabel(raw: String): String =
        raw.lowercase()
            .replace(Regex(WHITESPACE), " ")
            .trim()
            .removePrefix("#")

    fun saturation(eats: Int): Double {
        val n = eats.coerceAtLeast(0).toDouble()
        return n / (n + 2.0)
    }

    /** Exponential recency; unknown timestamps are treated as fresh. */
    fun recency(lastSeen: Long, nowMs: Long): Double {
        if (lastSeen <= 0) return 1.0
        val ageMs = (nowMs - lastSeen).coerceAtLeast(0)
        val ageDays = ageMs.toDouble() / DAY_MS
        return 0.5.pow(ageDays / HALF_LIFE_DAYS)
    }

    fun weightOf(eats: Int, lastSeen: Long, nowMs: Long): Double =
        (saturation(eats) * recency(lastSeen, nowMs)).coerceIn(0.0, 1.0)

    /**
     * Evidence weight or the decayed model-proposal weight, whichever is
     * stronger. A model topic therefore survives sanitize but can never beat a
     * topic the user actually ate.
     */
    fun effectiveWeight(
        eats: Int,
        lastSeen: Long,
        modelWeight: Double,
        nowMs: Long,
    ): Double = maxOf(
        weightOf(eats, lastSeen, nowMs),
        modelWeight.coerceIn(0.0, MAX_MODEL_WEIGHT) * recency(lastSeen, nowMs),
    ).coerceIn(0.0, 1.0)

    fun confidenceOf(eats: Int): Double =
        (1.0 - exp(-eats.coerceAtLeast(0) / 4.0)).coerceIn(0.0, 1.0)

    fun lengthBucket(durationSec: Int): String = when {
        durationSec <= 0 -> ""
        durationSec < 60 -> LengthBuckets.BITE
        durationSec < 5 * 60 -> LengthBuckets.SMALL
        durationSec < 20 * 60 -> LengthBuckets.MEDIUM
        durationSec < 60 * 60 -> LengthBuckets.LONG
        else -> LengthBuckets.FEAST
    }

    // ------------------------------------------------------------------
    // Learning one eat
    // ------------------------------------------------------------------

    /**
     * Folds one eat into [image]. Chronological order matters: callers replay
     * the eat log oldest-first, then [decayTo] the present.
     */
    fun applyEat(
        image: UserImage,
        observation: EatObservation,
        nowMs: Long,
    ): UserImage {
        val at = nowMs.coerceAtLeast(0)
        val base = decayTo(image, at)
        // Suppression with until == 0 is indefinite; a positive until expires.
        val suppressed = base.suppressed.filter { it.until == 0L || it.until > at }
        val facets = base.facets.toMutableList()
        // One eat must never increment the same facet twice (e.g. "Blender"
        // extracted both as a title phrase and as the creator).
        val touchedThisEat = HashSet<String>()

        val labelIndex = HashMap<String, Int>()
        facets.forEachIndexed { index, facet ->
            labelIndex[canonicalLabel(facet.label)] = index
            facet.aliases.forEach { alias -> labelIndex.putIfAbsent(canonicalLabel(alias), index) }
        }

        for (candidate in observation.observations) {
            val label = cleanLabel(candidate.label)
            if (label.isEmpty()) continue
            val canonical = canonicalLabel(label)
            if (suppressed.any { it.matches(label, canonical) && !it.expired(at) }) continue

            val existingIndex = labelIndex[canonical]
            if (existingIndex != null) {
                val existing = facets[existingIndex]
                if (!touchedThisEat.add(existing.id)) continue
                val aliases = (existing.aliases + label)
                    .filterNot { canonicalLabel(it) == canonicalLabel(existing.label) }
                    .distinctBy { canonicalLabel(it) }
                    .take(MAX_ALIASES)
                facets[existingIndex] = existing.copy(
                    eats = (existing.eats + 1).coerceAtMost(MAX_EATS),
                    lastSeen = at,
                    aliases = aliases,
                    exemplars = (listOf(observation.exemplar).filter { it.isNotBlank() } +
                        existing.exemplars).distinct().take(MAX_EXEMPLARS),
                    state = FacetState.ACTIVE,
                )
            } else {
                val proposed = UserFacet(
                    id = facetId(candidate.kind, label),
                    kind = candidate.kind.takeIf { it in FacetKind.all } ?: FacetKind.TOPIC,
                    label = label,
                    eats = 1,
                    lastSeen = at,
                    exemplars = listOf(observation.exemplar).filter { it.isNotBlank() },
                )
                val unique = uniqueFacetId(proposed, facets)
                if (!touchedThisEat.add(unique.id)) continue
                facets += unique
                labelIndex[canonical] = facets.lastIndex
            }
        }

        // A signature needs at least two touched facets; confidence decides
        // which ones represent this eat when there are more.
        val touchedIds = observation.observations
            .sortedByDescending { it.confidence }
            .mapNotNull { candidate ->
                facets.firstOrNull {
                    canonicalLabel(it.label) == canonicalLabel(candidate.label)
                }?.id
            }
            .distinct()
            .take(3)

        val signatures = if (touchedIds.size >= 2) {
            updateSignatures(base.signatures, touchedIds, at)
        } else {
            base.signatures
        }

        val updated = base.copy(
            facets = facets,
            signatures = signatures,
            formats = bumpDistribution(base.formats, observation.format, 0.20),
            length = applyLength(base.length, observation.durationSec),
            languages = bumpDistribution(base.languages, observation.language.lowercase(), 0.15),
            platforms = bumpDistribution(base.platforms, observation.platform, 0.10),
            suppressed = suppressed,
            builtFrom = ProfileCursor(
                eats = (base.builtFrom.eats + 1).coerceAtMost(Int.MAX_VALUE),
                lastEatAt = maxOf(base.builtFrom.lastEatAt, at),
            ),
            generation = base.generation + 1,
            updatedAt = at,
        )
        val sanitized = sanitize(updated)
        return sanitized.copy(
            summary = summarize(sanitized),
            summarySource = UserImage.SUMMARY_HEURISTIC,
        )
    }

    /** Recomputes every weight/state at [nowMs] without changing the evidence. */
    fun decayTo(image: UserImage, nowMs: Long): UserImage {
        val now = nowMs.coerceAtLeast(0)
        return image.copy(
            facets = image.facets.map {
                val weight = effectiveWeight(it.eats, it.lastSeen, it.modelWeight, now)
                it.copy(
                    weight = weight,
                    confidence = maxOf(confidenceOf(it.eats), it.modelWeight),
                    state = derivedState(it, now, weight),
                )
            },
            signatures = image.signatures.map {
                it.copy(
                    weight = signatureWeight(it.eats, it.lastSeen, now),
                    confidence = confidenceOf(it.eats),
                )
            },
        )
    }

    // ------------------------------------------------------------------
    // Bounds, hierarchy and caps
    // ------------------------------------------------------------------

    /**
     * Repairs any loaded image: hostile numbers, duplicate ids/labels,
     * missing parents, cycles, depth, caps and inconsistent weights.
     * Deterministic and idempotent.
     */
    fun sanitize(image: UserImage): UserImage {
        val referenceNow = maxOf(
            image.updatedAt.coerceAtLeast(0),
            image.facets.maxOfOrNull { it.lastSeen }?.coerceAtLeast(0) ?: 0L,
            image.signatures.maxOfOrNull { it.lastSeen }?.coerceAtLeast(0) ?: 0L,
        )

        val cleaned = image.facets.map { sanitizeFacet(it) }.filter { it.label.isNotEmpty() }

        // Duplicate ids: strongest evidence wins.
        val byId = LinkedHashMap<String, UserFacet>()
        for (facet in cleaned.sortedWith(compareByDescending<UserFacet> { it.eats }.thenBy { it.id })) {
            byId.putIfAbsent(facet.id, facet)
        }
        // Duplicate labels (corrupt data): strongest survives.
        val byLabel = LinkedHashMap<String, UserFacet>()
        for (facet in byId.values.sortedWith(
            compareByDescending<UserFacet> { it.eats }.thenBy { it.id },
        )) {
            byLabel.putIfAbsent(canonicalLabel(facet.label), facet)
        }

        val hierarchical = fixHierarchy(byLabel.values.toList())
        val weighted = hierarchical.map {
            val weight = effectiveWeight(it.eats, it.lastSeen, it.modelWeight, referenceNow)
            it.copy(
                weight = weight,
                confidence = maxOf(confidenceOf(it.eats), it.modelWeight),
                state = derivedState(it, referenceNow, weight),
            )
        }.sortedWith(compareByDescending<UserFacet> { it.weight }.thenBy { it.id })

        // Domains have their own cap; every other kind shares the rest.
        val domains = weighted.filter { it.kind == FacetKind.DOMAIN }.take(MAX_DOMAINS)
        val others = weighted.filter { it.kind != FacetKind.DOMAIN }
            .take((MAX_ACTIVE_FACETS - domains.size).coerceAtLeast(0))
        val kept = (domains + others)
            .sortedWith(compareByDescending<UserFacet> { it.weight }.thenBy { it.id })
        val keptIds = kept.mapTo(HashSet()) { it.id }

        return image.copy(
            format = FORMAT,
            version = VERSION,
            generation = image.generation.coerceAtLeast(0),
            builtFrom = ProfileCursor(
                eats = image.builtFrom.eats.coerceAtLeast(0),
                lastEatAt = image.builtFrom.lastEatAt.coerceAtLeast(0),
            ),
            summary = cleanText(image.summary, MAX_SUMMARY_CHARS),
            summarySource = if (image.summarySource == UserImage.SUMMARY_MODEL) {
                UserImage.SUMMARY_MODEL
            } else {
                UserImage.SUMMARY_HEURISTIC
            },
            facets = kept,
            signatures = sanitizeSignatures(image.signatures, keptIds, referenceNow),
            formats = sanitizeDistribution(image.formats),
            length = sanitizeLength(image.length),
            languages = sanitizeDistribution(image.languages),
            platforms = sanitizeDistribution(image.platforms),
            suppressed = sanitizeSuppressed(image.suppressed),
            updatedAt = image.updatedAt.coerceAtLeast(0),
        )
    }

    /**
     * Deterministic human-readable summary anchor. The LLM later rewrites it
     * (summarySource = "model"), but the image always has a useful fallback.
     */
    fun summarize(image: UserImage): String {
        val active = image.facets
            .filter { it.state != FacetState.MERGED }
            .sortedWith(compareByDescending<UserFacet> { it.weight }.thenBy { it.label })
        if (active.isEmpty()) return "No taste profile yet - eat videos to build one."

        val byKind = active.groupBy { it.kind }
        fun top(kind: String, count: Int): List<String> =
            byKind[kind].orEmpty().take(count).map { it.label }

        val eats = image.builtFrom.eats
        val parts = mutableListOf<String>()
        parts += "Profile from $eats eat${if (eats == 1) "" else "s"}."
        top(FacetKind.SUBJECT, 3).takeIf { it.isNotEmpty() }?.let {
            parts += "Subjects: ${it.joinToString(", ")}."
        }
        top(FacetKind.TOPIC, 4).takeIf { it.isNotEmpty() }?.let {
            parts += "Topics: ${it.joinToString(", ")}."
        }
        top(FacetKind.FORM, 2).takeIf { it.isNotEmpty() }?.let {
            parts += "Forms: ${it.joinToString(", ")}."
        }
        top(FacetKind.CREATOR, 2).takeIf { it.isNotEmpty() }?.let {
            parts += "Creators: ${it.joinToString(", ")}."
        }
        dominant(image.formats)?.let { form ->
            if ((image.formats[form] ?: 0.0) >= 0.35) {
                parts += "Usually ${form.replace('_', ' ')}."
            }
        }
        dominant(image.languages)?.let { parts += "Language: $it." }
        if (image.length.total > 0) {
            parts += "Typical length: ${humanDuration(image.length.averageSec)}."
        }
        return cleanText(parts.joinToString(" "), MAX_SUMMARY_CHARS)
    }

    // ------------------------------------------------------------------
    // Explicit user control (used by the 2.9d viewer; policy lives here)
    // ------------------------------------------------------------------

    /** Removes matching facets and vetoes them for [until] (0 = indefinite). */
    fun suppress(
        image: UserImage,
        target: String,
        reason: String = "user_removed",
        until: Long = 0,
    ): UserImage {
        val canonical = canonicalLabel(target)
        val matches = image.facets.filter {
            it.id == target || canonicalLabel(it.label) == canonical
        }
        val label = matches.firstOrNull()?.label ?: cleanLabel(target)
        if (label.isEmpty()) return image
        val ids = matches.mapTo(HashSet()) { it.id }
        val suppression = SuppressedFacet(
            facetId = matches.firstOrNull()?.id.orEmpty(),
            label = label,
            reason = cleanToken(reason, 40),
            until = until.coerceAtLeast(0),
        )
        return sanitize(
            image.copy(
                facets = image.facets.filterNot { it.id in ids },
                suppressed = image.suppressed + suppression,
            ),
        )
    }

    /** Removes a veto so the topic can be learned again. */
    fun unsuppress(image: UserImage, target: String): UserImage {
        val canonical = canonicalLabel(target)
        return sanitize(
            image.copy(
                suppressed = image.suppressed.filterNot {
                    it.facetId == target || canonicalLabel(it.label) == canonical
                },
            ),
        )
    }

    // ------------------------------------------------------------------
    // Distribution helpers (also used by the engine)
    // ------------------------------------------------------------------

    /**
     * Exponential-moving-average share update: bounded key count, always
     * normalized, never grows with the number of eats.
     */
    fun bumpDistribution(
        current: Map<String, Double>,
        key: String,
        alpha: Double = 0.2,
    ): Map<String, Double> {
        val safeKey = cleanToken(key, 40)
        if (safeKey.isEmpty()) return sanitizeDistribution(current)
        val safeAlpha = if (alpha.isFinite()) alpha.coerceIn(0.01, 1.0) else 0.2
        val decayed = LinkedHashMap<String, Double>()
        for ((name, value) in sanitizeDistribution(current)) {
            val next = value * (1.0 - safeAlpha)
            if (next > 1e-6) decayed[name] = next
        }
        decayed[safeKey] = (decayed[safeKey] ?: 0.0) + safeAlpha
        return sanitizeDistribution(decayed)
    }

    fun sanitizeDistribution(raw: Map<String, Double>): Map<String, Double> {
        val cleaned = LinkedHashMap<String, Double>()
        for ((key, value) in raw) {
            if (cleaned.size >= MAX_DISTRIBUTION_KEYS) break
            val name = cleanToken(key, 40)
            if (name.isEmpty() || !value.isFinite() || value <= 0.0) continue
            cleaned[name] = (cleaned[name] ?: 0.0) + value
        }
        val sum = cleaned.values.sum()
        if (sum <= 0.0) return emptyMap()
        // Avoid re-normalizing an already-normalized map: sanitize must be
        // exactly idempotent (floating-point division would drift).
        if (kotlin.math.abs(sum - 1.0) < 1e-9) return cleaned
        return cleaned.mapValues { (_, value) -> value / sum }
    }

    fun applyLength(length: LengthProfile, durationSec: Int): LengthProfile {
        if (durationSec <= 0) return sanitizeLength(length)
        val bucket = lengthBucket(durationSec)
        if (bucket.isEmpty()) return sanitizeLength(length)
        val nextTotal = length.total.toLong() + 1L
        val average = if (nextTotal <= 1L) {
            durationSec.toDouble()
        } else {
            length.averageSec + (durationSec - length.averageSec) / nextTotal.toDouble()
        }
        val buckets = length.buckets.toMutableMap()
        buckets[bucket] = (buckets[bucket] ?: 0) + 1
        return sanitizeLength(
            LengthProfile(
                total = nextTotal.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                averageSec = average,
                buckets = buckets,
            ),
        )
    }

    // ------------------------------------------------------------------
    // Private helpers
    // ------------------------------------------------------------------

    private fun SuppressedFacet.matches(label: String, canonical: String): Boolean =
        facetId == facetId(FacetKind.TOPIC, label) ||
            canonicalLabel(this.label) == canonical

    private fun SuppressedFacet.expired(nowMs: Long): Boolean =
        until > 0 && until <= nowMs

    private fun uniqueFacetId(proposed: UserFacet, existing: List<UserFacet>): UserFacet {
        var candidate = proposed
        var suffix = 2
        while (existing.any {
                it.id == candidate.id &&
                    canonicalLabel(it.label) != canonicalLabel(candidate.label)
            }
        ) {
            candidate = candidate.copy(id = "${proposed.id}-$suffix")
            suffix++
            if (suffix > 100) break
        }
        return candidate
    }

    private fun sanitizeFacet(raw: UserFacet): UserFacet {
        val label = cleanLabel(raw.label)
        val kind = raw.kind.takeIf { it in FacetKind.all } ?: FacetKind.TOPIC
        val id = cleanToken(raw.id, 80).ifEmpty { facetId(kind, label) }
        return UserFacet(
            id = id,
            kind = kind,
            label = label,
            aliases = sanitizeLabels(raw.aliases, MAX_ALIASES, MAX_LABEL_CHARS),
            parent = cleanToken(raw.parent, 80),
            weight = 0.0,
            confidence = 0.0,
            modelWeight = if (raw.modelWeight.isFinite()) {
                raw.modelWeight.coerceIn(0.0, MAX_MODEL_WEIGHT)
            } else {
                0.0
            },
            eats = raw.eats.coerceIn(0, MAX_EATS),
            negative = raw.negative.coerceIn(0, MAX_EATS),
            lastSeen = raw.lastSeen.coerceAtLeast(0),
            state = raw.state.takeIf { it in FacetState.all } ?: FacetState.ACTIVE,
            exemplars = sanitizeLabels(raw.exemplars, MAX_EXEMPLARS, 120),
            embeddingKey = cleanToken(raw.embeddingKey, 120),
            userEdited = raw.userEdited,
        )
    }

    /**
     * Clears missing parents, cycles and chains deeper than [MAX_DEPTH].
     * Processing by id makes the outcome independent of list order.
     */
    private fun fixHierarchy(facets: List<UserFacet>): List<UserFacet> {
        if (facets.isEmpty()) return emptyList()
        val byId = facets.associateBy { it.id }
        val result = ArrayList<UserFacet>(facets.size)
        for (facet in facets.sortedBy { it.id }) {
            var parent = facet.parent
            if (parent.isNotEmpty()) {
                val seen = HashSet<String>()
                seen += facet.id
                var cursor = parent
                var depth = 0
                var invalid = false
                while (cursor.isNotEmpty()) {
                    depth++
                    if (depth > MAX_DEPTH || !seen.add(cursor)) {
                        invalid = true
                        break
                    }
                    val parent = byId[cursor]
                    if (parent == null) {
                        invalid = true
                        break
                    }
                    cursor = parent.parent
                }
                if (invalid) parent = ""
            }
            result += facet.copy(parent = parent)
        }
        return result
    }

    private fun sanitizeSignatures(
        raw: List<InterestSignature>,
        knownIds: Set<String>,
        nowMs: Long,
    ): List<InterestSignature> {
        val grouped = LinkedHashMap<String, InterestSignature>()
        for (signature in raw) {
            val ids = signature.facets
                .mapNotNull { cleanToken(it, 80).takeIf { id -> id in knownIds } }
                .distinct()
                .sorted()
            if (ids.size < 2) continue
            val key = ids.joinToString("|")
            val eats = signature.eats.coerceIn(0, MAX_EATS)
            val lastSeen = signature.lastSeen.coerceAtLeast(0)
            val existing = grouped[key]
            grouped[key] = if (existing == null) {
                InterestSignature(ids, eats = eats, lastSeen = lastSeen)
            } else {
                existing.copy(
                    eats = (existing.eats + eats).coerceAtMost(MAX_EATS),
                    lastSeen = maxOf(existing.lastSeen, lastSeen),
                )
            }
        }
        return grouped.values.map {
            it.copy(
                weight = signatureWeight(it.eats, it.lastSeen, nowMs),
                confidence = confidenceOf(it.eats),
            )
        }.sortedWith(
            compareByDescending<InterestSignature> { it.weight }
                .thenBy { it.facets.joinToString("|") },
        ).take(MAX_SIGNATURES)
    }

    private fun updateSignatures(
        existing: List<InterestSignature>,
        ids: List<String>,
        nowMs: Long,
    ): List<InterestSignature> {
        val sorted = ids.distinct().sorted()
        if (sorted.size < 2) return existing
        val key = sorted.joinToString("|")
        val found = existing.firstOrNull { it.facets.sorted().joinToString("|") == key }
        val updated = if (found == null) {
            InterestSignature(sorted, eats = 1, lastSeen = nowMs)
        } else {
            found.copy(
                eats = (found.eats + 1).coerceAtMost(MAX_EATS),
                lastSeen = nowMs,
            )
        }
        return (existing.filterNot {
            it.facets.sorted().joinToString("|") == key
        } + updated)
            .map {
                it.copy(
                    weight = signatureWeight(it.eats, it.lastSeen, nowMs),
                    confidence = confidenceOf(it.eats),
                )
            }
            .sortedWith(
                compareByDescending<InterestSignature> { it.weight }
                    .thenBy { it.facets.joinToString("|") },
            )
            .take(MAX_SIGNATURES)
    }

    private fun sanitizeLength(raw: LengthProfile): LengthProfile {
        val buckets = raw.buckets
            .filterKeys { it in LengthBuckets.all }
            .mapValues { it.value.coerceAtLeast(0) }
            .filterValues { it > 0 }
        val bucketTotal = buckets.values.sumOf { it.toLong() }.coerceAtMost(Int.MAX_VALUE.toLong())
        return LengthProfile(
            total = maxOf(raw.total.coerceAtLeast(0).toLong(), bucketTotal)
                .coerceAtMost(Int.MAX_VALUE.toLong())
                .toInt(),
            averageSec = if (raw.averageSec.isFinite()) {
                raw.averageSec.coerceIn(0.0, MAX_DURATION_SEC.toDouble())
            } else {
                0.0
            },
            buckets = buckets,
        )
    }

    private fun sanitizeSuppressed(raw: List<SuppressedFacet>): List<SuppressedFacet> {
        val seen = HashSet<String>()
        val result = ArrayList<SuppressedFacet>(minOf(raw.size, MAX_SUPPRESSED))
        for (entry in raw) {
            if (result.size >= MAX_SUPPRESSED) break
            val label = cleanLabel(entry.label)
            val id = cleanToken(entry.facetId, 80)
            if (label.isEmpty() && id.isEmpty()) continue
            val key = id.ifEmpty { canonicalLabel(label) }
            if (!seen.add(key)) continue
            result += SuppressedFacet(
                facetId = id,
                label = label,
                reason = cleanToken(entry.reason, 40),
                until = entry.until.coerceAtLeast(0),
            )
        }
        return result
    }

    private fun sanitizeLabels(raw: List<String>, max: Int, maxChars: Int): List<String> {
        val seen = HashSet<String>()
        val result = ArrayList<String>(minOf(raw.size, max))
        for (value in raw) {
            if (result.size >= max) break
            val cleaned = cleanLabel(value).take(maxChars).trim()
            if (cleaned.isEmpty()) continue
            if (seen.add(canonicalLabel(cleaned))) result += cleaned
        }
        return result
    }

    private fun derivedState(facet: UserFacet, nowMs: Long, weight: Double): String {
        if (facet.state == FacetState.MERGED) return FacetState.MERGED
        val old = facet.lastSeen > 0 &&
            (nowMs - facet.lastSeen).coerceAtLeast(0) / DAY_MS >= DORMANT_AFTER_DAYS
        return if (weight < DORMANT_WEIGHT || old) FacetState.DORMANT else FacetState.ACTIVE
    }

    private fun signatureWeight(eats: Int, lastSeen: Long, nowMs: Long): Double =
        (saturation(eats) * recency(lastSeen, nowMs)).coerceIn(0.0, 1.0)

    private fun dominant(map: Map<String, Double>): String? =
        map.entries
            .sortedWith(
                compareByDescending<Map.Entry<String, Double>> { it.value }
                    .thenBy { it.key },
            )
            .firstOrNull()
            ?.key

    private fun humanDuration(seconds: Double): String {
        val safe = if (seconds.isFinite()) seconds.coerceIn(0.0, MAX_DURATION_SEC.toDouble()) else 0.0
        val total = safe.roundToInt()
        return when {
            total < 60 -> "$total s"
            total < 60 * 60 -> "${total / 60} min"
            else -> "${total / 3600}h ${(total % 3600) / 60}m"
        }
    }

    private fun cleanLabel(raw: String): String =
        cleanToken(raw, MAX_LABEL_CHARS).removePrefix("#").trim()

    private fun cleanToken(raw: String, maxChars: Int): String {
        if (maxChars <= 0) return ""
        val text = raw
            .replace(Regex(WHITESPACE), " ")
            .filter { it.code >= 0x20 && it.code != 0x7F }
            .trim()
        return bound(text, maxChars)
    }

    private fun cleanText(raw: String, maxChars: Int): String =
        cleanToken(raw, maxChars)

    private fun bound(text: String, maxChars: Int): String {
        if (maxChars <= 0) return ""
        if (text.length <= maxChars) return text
        var end = maxChars
        if (end > 0 && Character.isHighSurrogate(text[end - 1])) end--
        return text.substring(0, end).trimEnd()
    }
}
