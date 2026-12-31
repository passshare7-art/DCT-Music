package dct.music

import java.util.Locale
import kotlin.math.abs

/**
 * Smart track matcher for mapping YouTube playlist entries to authorized music sources
 * (enabled HTTP add-ons, custom catalog, Audius, and Archive.org).
 *
 * Scoring goals:
 * - Prefer exact original studio recordings matching title, artist, album, and duration.
 * - Strongly penalize covers, remixes, slowed/reverb, nightcore, sped-up, karaoke, live,
 *   instrumental, acoustic, demo, 8D, mashup, and tribute versions UNLESS the original
 *   YouTube track title explicitly requests that edition.
 * - Support manual per-track [MatchOverride] selections stored in [AddonStore].
 * - Respect add-on HTTP 429 cooldowns automatically.
 */
object TrackMatcher {

    const val MIN_MATCH_SCORE = 0.45

    private val FEAT_REGEX = Regex("""\s*[\(\[]?(?:feat\.?|ft\.?|featuring)\s+[^\)\]]+[\)\]]?""", RegexOption.IGNORE_CASE)
    private val NOISE_REGEX = Regex(
        """\s*[\(\[](?:official\s*(?:music\s*)?(?:video|audio|lyric|lyrics|visualizer|hd|4k)|lyrics?|lyric\s*video|hd|4k|hq|mv|audio|video|explicit|clean|remaster(?:ed)?(?:\s*\d{4})?|full\s*song|original)[\)\]]""",
        RegexOption.IGNORE_CASE,
    )
    private val EDITION_MARKERS = listOf(
        "cover", "remix", "slowed", "reverb", "nightcore", "sped up", "speed up",
        "karaoke", "instrumental", "live", "acoustic", "demo", "8d", "mashup",
        "tribute", "parody", "lofi", "lo-fi", "bootleg", "rework", "piano version",
        "guitar cover", "tv size", "acapella", "a cappella", "radio edit",
    )

    /**
     * Normalized match score (0.0..1.0+) comparing a target playlist entry against a candidate.
     * Higher is better; scores below [MIN_MATCH_SCORE] are considered unmatched.
     */
    fun scoreCandidate(
        targetTitle: String,
        targetArtist: String,
        targetAlbum: String = "",
        targetDurationSec: Int = 0,
        targetRawTitle: String = targetTitle,
        candTitle: String,
        candArtist: String,
        candAlbum: String = "",
        candDurationSec: Double = 0.0,
    ): Double {
        val cleanTargetTitle = stripNoise(targetTitle)
        val cleanCandTitle = stripNoise(candTitle)
        val tTokens = tokenize(cleanTargetTitle)
        val cTokens = tokenize(cleanCandTitle)
        if (tTokens.isEmpty() || cTokens.isEmpty()) return 0.0

        val titleJaccard = tTokens.intersect(cTokens).size.toDouble() / tTokens.union(cTokens).size.toDouble()
        val exactTitleBonus = if (normalizeSimple(cleanTargetTitle) == normalizeSimple(cleanCandTitle)) 0.14 else 0.0

        val aTarget = tokenize(targetArtist)
        val aCand = tokenize(candArtist)
        val artistScore = when {
            aTarget.isEmpty() || aCand.isEmpty() -> 0.50
            else -> {
                val inter = aTarget.intersect(aCand).size.toDouble()
                val union = aTarget.union(aCand).size.toDouble()
                val jaccard = inter / union
                val contained = aTarget.all { it in aCand } || aCand.all { it in aTarget }
                if (contained && inter > 0) maxOf(jaccard, 0.85) else jaccard
            }
        }

        var score = (titleJaccard * 0.62) + (artistScore * 0.30) + exactTitleBonus

        // Album similarity boost when both metadata fields exist
        val albT = tokenize(targetAlbum)
        val albC = tokenize(candAlbum)
        if (albT.isNotEmpty() && albC.isNotEmpty()) {
            val albJaccard = albT.intersect(albC).size.toDouble() / albT.union(albC).size.toDouble()
            score += albJaccard * 0.10
        }

        // Duration match check when both durations are known
        if (targetDurationSec > 0 && candDurationSec > 0.0) {
            val delta = abs(targetDurationSec.toDouble() - candDurationSec)
            score += when {
                delta <= 3.0 -> 0.16
                delta <= 8.0 -> 0.10
                delta <= 15.0 -> 0.04
                delta <= 25.0 -> -0.05
                delta <= 60.0 -> -0.22
                else -> -0.38
            }
        }

        // Edition guard: penalize unwanted covers/remixes/slowed/live versions
        val targetContext = "$targetRawTitle $targetTitle $targetArtist".lowercase(Locale.ROOT)
        val candContext = "$candTitle $candArtist $candAlbum".lowercase(Locale.ROOT)
        var penalty = 0.0
        for (marker in EDITION_MARKERS) {
            val inTarget = containsMarker(targetContext, marker)
            val inCand = containsMarker(candContext, marker)
            if (inCand && !inTarget) {
                penalty += 0.32
            } else if (inCand && inTarget) {
                score += 0.06
            }
        }
        score -= minOf(penalty, 0.60)
        return score.coerceAtLeast(0.0)
    }

    /** Resolves playable candidates for a playlist track (checks manual override first). */
    fun resolveBestCandidates(ref: PlaylistTrackRef, store: AddonStore): Pair<List<AudioSourceCandidate>, Boolean> {
        val tier = store.getQualityTier()
        // 1. User-selected manual override always wins
        store.getMatchOverride(ref.videoId)?.let { ov ->
            val overrideCandidates = resolveOverride(ov, store, tier)
            if (overrideCandidates.isNotEmpty()) {
                return overrideCandidates to true
            }
        }

        val options = findMatchOptions(ref, store, maxPerSource = 3)
        if (options.isEmpty()) return emptyList<AudioSourceCandidate>() to false

        val found = ArrayList<AudioSourceCandidate>()
        // Resolve top matches (limit HTTP stream calls to avoid rate-limit spikes)
        for (opt in options.take(3)) {
            val resolved = if (opt.candidates.isNotEmpty()) {
                opt.candidates
            } else {
                resolveOptionStreams(opt, store, tier)
            }
            resolved.forEach { c ->
                found.add(
                    c.copy(
                        matchedTitle = c.matchedTitle.ifEmpty { opt.title },
                        matchedArtist = c.matchedArtist.ifEmpty { opt.artist },
                        matchScore = opt.score,
                    )
                )
            }
        }
        return found to false
    }

    /**
     * Searches enabled add-ons (plus Audius and Archive.org) and returns ranked
     * alternative matches suitable for automatic selection or manual picker UI.
     */
    fun findMatchOptions(
        ref: PlaylistTrackRef,
        store: AddonStore,
        maxPerSource: Int = 4,
    ): List<AddonMatchOption> {
        val tier = store.getQualityTier()
        val query = listOf(ref.artist, stripNoise(ref.title)).filter(String::isNotBlank).joinToString(" ").trim()
        if (query.isEmpty()) return emptyList()
        val options = ArrayList<AddonMatchOption>()

        // 1. Enabled BitChord / LastWave / BeatBoss / NullBeat add-ons + DCT Catalog
        for (addon in store.enabledAddons()) {
            if (addon.protocol == AddonProtocol.HTTP_ADDON && AddonClient.cooldownRemainingSec(addon.id) > 0L) {
                continue
            }
            runCatching {
                // Direct metadata /resolve endpoint when declared by BeatBoss/NullBeat add-on
                if (addon.hasResolve || addon.hasIsrc) {
                    val resolved = AddonClient.resolveTrackByMetadata(
                        addon = addon,
                        title = stripNoise(ref.title),
                        artist = ref.artist,
                        album = ref.album,
                        durationSec = ref.durationSec.toDouble(),
                        tier = tier,
                    )
                    if (resolved.isNotEmpty()) {
                        val bestStream = resolved.first()
                        val sc = if (bestStream.matchedTitle.isNotBlank()) {
                            scoreCandidate(
                                ref.title, ref.artist, ref.album, ref.durationSec, ref.rawTitle,
                                bestStream.matchedTitle, bestStream.matchedArtist, "", bestStream.declaredDurationSec,
                            )
                        } else 0.80
                        if (sc >= MIN_MATCH_SCORE) {
                            options.add(
                                AddonMatchOption(
                                    sourceKind = "addon",
                                    addonId = addon.id,
                                    originName = addon.name,
                                    trackId = "resolve:${ref.videoId}",
                                    title = bestStream.matchedTitle.ifBlank { ref.title },
                                    artist = bestStream.matchedArtist.ifBlank { ref.artist },
                                    durationSec = bestStream.declaredDurationSec,
                                    score = sc,
                                    candidates = resolved,
                                )
                            )
                        }
                    }
                }

                // Standard /search endpoint
                val hits = AddonClient.searchAddon(addon, query, tier, stripNoise(ref.title), ref.artist)
                val scored = hits.map { hit ->
                    val s = scoreCandidate(
                        ref.title, ref.artist, ref.album, ref.durationSec, ref.rawTitle,
                        hit.title, hit.artist, hit.album, hit.durationSec,
                    )
                    hit to s
                }.filter { it.second >= MIN_MATCH_SCORE }
                    .sortedByDescending { it.second }
                    .take(maxPerSource)

                for ((hit, sc) in scored) {
                    val inlineCandidates = if (addon.protocol == AddonProtocol.DCT_CATALOG) {
                        runCatching { AddonClient.resolveCatalogTrackSources(hit) }.getOrDefault(emptyList())
                    } else {
                        hit.sources
                    }
                    options.add(
                        AddonMatchOption(
                            sourceKind = if (addon.protocol == AddonProtocol.DCT_CATALOG) "catalog" else "addon",
                            addonId = addon.id,
                            originName = addon.name,
                            trackId = hit.id,
                            title = hit.title,
                            artist = hit.artist,
                            album = hit.album,
                            durationSec = hit.durationSec,
                            score = sc,
                            candidates = inlineCandidates,
                        )
                    )
                }
            }
        }

        // 2. Audius public catalog (optional fallback when add-ons have no match)
        runCatching {
            val hits = OnlineCatalogs.searchAudiusTracks(query, limit = 6)
            hits.map { h ->
                val sc = scoreCandidate(
                    ref.title, ref.artist, ref.album, ref.durationSec, ref.rawTitle,
                    h.title, h.subtitle, "", 0.0,
                )
                h to sc
            }.filter { it.second >= MIN_MATCH_SCORE }
                .sortedByDescending { it.second }
                .take(maxPerSource)
                .forEach { (h, sc) ->
                    options.add(
                        AddonMatchOption(
                            sourceKind = "audius",
                            originName = "Audius (Fallback)",
                            trackId = h.id,
                            title = h.title,
                            artist = h.subtitle,
                            score = sc,
                        )
                    )
                }
        }

        // 3. Archive.org lossless FLAC (optional fallback)
        runCatching {
            val albums = OnlineCatalogs.searchArchiveAlbums(query, hiResOnly = false, rows = 3)
            for (alb in albums.take(2)) {
                val (_, _, albumTracks) = OnlineCatalogs.loadArchiveAlbum(alb.id)
                albumTracks.map { t ->
                    val sc = scoreCandidate(
                        ref.title, ref.artist, ref.album, ref.durationSec, ref.rawTitle,
                        t.name, alb.subtitle, alb.title, t.durationSec,
                    )
                    t to sc
                }.filter { it.second >= MIN_MATCH_SCORE + 0.03 }
                    .sortedByDescending { it.second }
                    .take(2)
                    .forEach { (t, sc) ->
                        options.add(
                            AddonMatchOption(
                                sourceKind = "ia",
                                originName = "Archive.org (Fallback)",
                                trackId = "${alb.id}:${t.id}",
                                title = t.name,
                                artist = alb.subtitle,
                                album = alb.title,
                                durationSec = t.durationSec,
                                score = sc,
                                candidates = t.candidates,
                            )
                        )
                    }
            }
        }

        // Prefer higher match score first; on ties within 0.05 prefer add-ons/Archive over lossy fallbacks
        return options.sortedWith(
            compareByDescending<AddonMatchOption> { (it.score * 20.0).toInt() }
                .thenByDescending { sourcePriority(it.sourceKind) }
                .thenByDescending { it.score }
        )
    }

    private fun resolveOverride(ov: MatchOverride, store: AddonStore, tier: QualityTier): List<AudioSourceCandidate> =
        runCatching {
            when (ov.sourceKind) {
                "addon", "catalog" -> {
                    val addon = store.getAddon(ov.addonId) ?: return emptyList()
                    AddonClient.resolveAddonStream(addon, ov.trackId, tier)
                }
                "audius" -> OnlineCatalogs.loadAudiusTrack(ov.trackId).sources
                "ia" -> {
                    val sep = ov.trackId.indexOf(':')
                    if (sep <= 0) return emptyList()
                    val identifier = ov.trackId.substring(0, sep)
                    val stem = ov.trackId.substring(sep + 1)
                    OnlineCatalogs.loadArchiveAlbum(identifier).third
                        .firstOrNull { it.id == stem }?.candidates.orEmpty()
                }
                else -> emptyList()
            }
        }.getOrDefault(emptyList())

    private fun resolveOptionStreams(opt: AddonMatchOption, store: AddonStore, tier: QualityTier): List<AudioSourceCandidate> =
        runCatching {
            if (opt.trackId.startsWith("resolve:")) return opt.candidates
            when (opt.sourceKind) {
                "addon", "catalog" -> {
                    val addon = store.getAddon(opt.addonId) ?: return emptyList()
                    AddonClient.resolveAddonStream(addon, opt.trackId, tier)
                }
                "audius" -> OnlineCatalogs.loadAudiusTrack(opt.trackId).sources
                else -> opt.candidates
            }
        }.getOrDefault(emptyList())

    private fun sourcePriority(kind: String): Int = when (kind) {
        "addon" -> 4
        "catalog" -> 3
        "ia" -> 2
        "audius" -> 1
        else -> 0
    }

    private fun stripNoise(s: String): String =
        s.replace(NOISE_REGEX, " ").replace(FEAT_REGEX, " ").replace(Regex("\\s+"), " ").trim()

    private fun normalizeSimple(s: String): String =
        s.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9 ]"), " ").replace(Regex("\\s+"), " ").trim()

    private fun containsMarker(text: String, marker: String): Boolean {
        val escaped = Regex.escape(marker)
        return Regex("""\b$escaped\b""", RegexOption.IGNORE_CASE).containsMatchIn(text)
    }

    private fun tokenize(value: String): Set<String> =
        normalizeSimple(value).split(" ").filter { it.length >= 2 }.toSet()
}
