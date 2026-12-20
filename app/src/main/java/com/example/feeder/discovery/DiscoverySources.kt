package com.example.feeder.discovery

/**
 * Static endpoint seeds for YouTube discovery.
 *
 * Queries themselves come only from [QueryMixPolicy] (menu/AI seeds/fallback);
 * no hardcoded keyword bank lives here. Invidious and Piped instances are
 * raced/hedged by [PlatformFetchers.fetchYouTube]; dynamic instance refresh is
 * governed by [EndpointRegistryPolicy] (24 h TTL, never wipes working seeds).
 */
object DiscoverySources {

    /** Invidious bases, tried in order as fast-path YouTube search. */
    val INVIDIOUS_BASES = listOf(
        "https://yt.chocolatemoo53.com",
        "https://invidious.f5.si",
        "https://invidious.tiekoetter.com",
        "https://invidious.nerdvpn.de",
        "https://inv.nadeko.net",
    )

    /** Maps endpoint pool ids to the actual Invidious base they represent. */
    fun invidiousBaseFor(endpointId: String): String? = when (endpointId) {
        "invidious-1" -> INVIDIOUS_BASES[0]
        "invidious-2" -> INVIDIOUS_BASES[1]
        "invidious-3" -> INVIDIOUS_BASES[2]
        "invidious-4" -> INVIDIOUS_BASES[3]
        "invidious-5" -> INVIDIOUS_BASES[4]
        else -> null
    }

    /** Keyless Piped API instances used as YouTube search backups. */
    val PIPED_BASES = listOf(
        "https://api.piped.private.coffee",
        "https://pipedapi.ducks.party",
        "https://pipedapi.kavin.rocks",
        "https://pipedapi.leptons.xyz",
        "https://pipedapi.adminforge.de",
    )

    fun pipedBaseFor(endpointId: String): String? = when (endpointId) {
        "piped-1" -> PIPED_BASES[0]
        "piped-2" -> PIPED_BASES[1]
        "piped-3" -> PIPED_BASES[2]
        "piped-4" -> PIPED_BASES[3]
        "piped-5" -> PIPED_BASES[4]
        else -> null
    }
}
