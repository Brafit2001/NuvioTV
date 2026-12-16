package com.nuvio.tv.ui.screens.stream

import com.nuvio.tv.core.debrid.DirectDebridStreamFilter
import com.nuvio.tv.core.player.StreamAutoPlaySelector
import com.nuvio.tv.data.local.CachedStreamLink
import com.nuvio.tv.domain.model.DebridSettings
import com.nuvio.tv.domain.model.DebridStreamQuality
import com.nuvio.tv.domain.model.Stream
import com.nuvio.tv.domain.model.StreamDebridCacheState
import com.nuvio.tv.ui.screens.player.PlayerSubtitleUtils
import java.util.Locale

internal data class MovieAudioChoice(
    val language: String,
    val resolution: Int,
    val streams: List<Stream>,
)

private val lowQuality = setOf(
    DebridStreamQuality.CAM, DebridStreamQuality.TS, DebridStreamQuality.TC, DebridStreamQuality.SCR,
)

internal fun readyPlaybackSources(streams: List<Stream>, settings: DebridSettings, p2pEnabled: Boolean): List<Stream> =
    streams.filter { stream ->
        StreamAutoPlaySelector.isPlayable(stream) && (!stream.isTorrent() || p2pEnabled ||
            (settings.canResolvePlayableLinks && stream.debridCacheStatus?.state == StreamDebridCacheState.CACHED))
    }.distinctBy { it.getStreamUrl() ?: it.stableKey() }

internal fun CachedStreamLink.matches(stream: Stream): Boolean =
    (url.isNotBlank() && url == stream.getStreamUrl()) ||
        (!infoHash.isNullOrBlank() && infoHash == stream.getEffectiveInfoHash() && fileIdx == stream.getEffectiveFileIdx()) ||
        (addonName == stream.addonName && (
            (!filename.isNullOrBlank() && filename == stream.behaviorHints?.filename) ||
            (!streamDescription.isNullOrBlank() && streamDescription.lineSequence().first().isNotBlank() &&
                streamDescription.lineSequence().first() == stream.description?.lineSequence()?.first())
        ))

internal fun resumePlaybackSources(
    ready: List<Stream>,
    previous: CachedStreamLink?,
    language: String?,
    settings: DebridSettings,
    title: String
): List<Stream> {
    val same = previous?.let { saved ->
        ready.firstOrNull { saved.url.isNotBlank() && saved.url == it.getStreamUrl() }
            ?: ready.firstOrNull(saved::matches)
    }
    val matching = if (language == null) emptyList() else {
        movieAudioChoices(ready, settings, title).firstOrNull { it.language == language }?.streams.orEmpty()
    }
    return (listOfNotNull(same) + matching + ready).distinct()
}

internal fun movieAudioChoices(
    ready: List<Stream>,
    settings: DebridSettings,
    movieTitle: String
): List<MovieAudioChoice> {
    val ranked = ready.map { it to DirectDebridStreamFilter.facts(it, settings) }
        .sortedWith(compareBy({ it.second.quality in lowQuality }, { it.second.resolutionRank },
            { it.second.qualityRank }, { it.first.getStreamUrl() == null }))
    val titlePattern = titlePattern(movieTitle)
    val choices = linkedMapOf<String, MutableList<Stream>>()
    val resolutions = mutableMapOf<String, Int>()
    for ((stream, facts) in ranked) {
        for (code in stream.audioLanguages(titlePattern)) {
            choices.getOrPut(code) {
                resolutions[code] = facts.resolution.value
                mutableListOf()
            }.add(stream)
        }
    }
    return choices.map { (code, sources) -> MovieAudioChoice(code, resolutions.getValue(code), sources) }
        .sortedBy { when (it.language) {
            "en" -> 0
            "es" -> 1
            "es-419" -> 2
            else -> 3
        } }
}

private val wordSeparator = Regex("""[^\p{L}\d]+""")

// One screen asks for the same title on every stream update; keep its compiled pattern.
@Volatile
private var lastTitlePattern: Pair<String, Regex?>? = null

private fun titlePattern(movieTitle: String): Regex? {
    lastTitlePattern?.let { (title, pattern) -> if (title == movieTitle) return pattern }
    val pattern = movieTitle.split(wordSeparator).filter(String::isNotEmpty)
        .takeIf { it.isNotEmpty() }?.let { words ->
            Regex(
                words.joinToString(wordSeparator.pattern, prefix = """(?<![\p{L}\d])""", postfix = """(?![\p{L}\d])"""),
                RegexOption.IGNORE_CASE,
            )
        }
    lastTitlePattern = movieTitle to pattern
    return pattern
}

private val flag = Regex("[\\x{1F1E6}-\\x{1F1FF}]{2}")
private val subtitleSuffix = Regex("""(?i)\b(?:sub(?:s|titles?)?|subtítulos?|subtitulos?|subbed)\b.*""")
private val audioTag = Regex(
    """(?i)(?<![\p{L}\d])(?:es[-_](?:419|la|mx)|latino|latam|castellano|español|espanol|esp|spa|spanish|eng|english|inglés|ingles|fra|fre|french|deu|ger|german|ita|italian|jpn|japanese|rus|russian|kor|korean|hin|hindi|portuguese|pt-br|mandarin|chinese|zho|chi|pol|polish|tur|turkish|ara|arabic)(?![\p{L}\d])|\[([a-z]{2})\]""",
)

private val languageCodes = Locale.getISOLanguages().toSet() + setOf("es-419", "pt-br", "zh-tw", "zh-cn")

internal fun audioCode(value: String): String? {
    val code = when (value.trim().lowercase().replace('_', '-')) {
        "esp", "español", "es-es" -> "es"
        "la", "latino", "latam", "es-mx", "es-419", "es-la" -> "es-419"
        "inglés", "ingles" -> "en"
        "pt-pt" -> "pt"
        else -> PlayerSubtitleUtils.normalizeLanguageCode(value)
    }
    return code.takeIf { it in languageCodes } ?: code.substringBefore('-').takeIf { it in languageCodes }
}

private fun flagLanguage(value: String): String? {
    // Each regional indicator is a UTF-16 surrogate pair, with the same high surrogate.
    fun letter(index: Int) = 'a' + (value[index] - '\uDDE6')
    val country = "${letter(1)}${letter(3)}"
    return when (country) {
        "gb", "us", "au", "ca" -> "en"
        "mx", "ar", "cl", "co", "pe", "ve" -> "es-419"
        "br" -> "pt-br"
        "sa", "eg" -> "ar"
        "bg", "hr", "sk", "id" -> country
        "si" -> "sl"
        "rs" -> "sr"
        "vn" -> "vi"
        "jp" -> "ja"
        "kr" -> "ko"
        "cn" -> "zh"
        "tw" -> "zh-tw"
        "in" -> "hi"
        "cz" -> "cs"
        "dk" -> "da"
        "se" -> "sv"
        "gr" -> "el"
        "il" -> "he"
        "ua" -> "uk"
        "ir" -> "fa"
        "at", "ch" -> "de"
        else -> country
    }.let(::audioCode)
}

private fun Stream.audioLanguages(titlePattern: Regex?): Set<String> {
    val raw = clientResolve?.stream?.raw
    val declared = raw?.parsed?.languages.orEmpty().mapNotNull(::audioCode).toSet()
    if (declared.isNotEmpty()) return declared

    // Add-ons often list audio as flags on a separate line. Never infer audio from external subtitles.
    val text = listOfNotNull(
        name, title, description, behaviorHints?.filename, clientResolve?.filename, clientResolve?.torrentName,
        raw?.filename, raw?.torrentName, debridCacheStatus?.cachedName,
    ).joinToString("\n") {
        val audio = subtitleSuffix.replace(it.take(4096), "")
        titlePattern?.replaceFirst(audio, " ") ?: audio
    }
    val flags = flag.findAll(text).mapNotNull { flagLanguage(it.value) }.toSet()
    return flags.ifEmpty {
        audioTag.findAll(text).mapNotNull { audioCode(it.groupValues[1].ifBlank { it.value }) }.toSet()
    }
}

// Use a representative country where the language and country codes differ.
internal fun movieLanguageFlag(language: String): String {
    val country = when (val code = language.lowercase()) {
        "en", "cy" -> "gb"
        "es-419" -> "mx"
        "pt-br" -> "br"
        "zh", "zh-cn" -> "cn"
        "zh-tw" -> "tw"
        "af", "zu" -> "za"
        "sq" -> "al"
        "am" -> "et"
        "ar" -> "sa"
        "hy" -> "am"
        "eu", "ca", "gl" -> "es"
        "be" -> "by"
        "bn" -> "bd"
        "ba", "bs" -> "ba"
        "my" -> "mm"
        "cs" -> "cz"
        "da" -> "dk"
        "et" -> "ee"
        "tl" -> "ph"
        "ka" -> "ge"
        "el" -> "gr"
        "gu", "hi", "kn", "ml", "mr", "pa", "ta", "te" -> "in"
        "he" -> "il"
        "ga" -> "ie"
        "ja" -> "jp"
        "kk" -> "kz"
        "km" -> "kh"
        "ko" -> "kr"
        "lo" -> "la"
        "ms" -> "my"
        "ne" -> "np"
        "fa" -> "ir"
        "sr" -> "rs"
        "si" -> "lk"
        "sl" -> "si"
        "sw" -> "ke"
        "sv" -> "se"
        "uk" -> "ua"
        "ur" -> "pk"
        "vi" -> "vn"
        else -> code
    }
    return buildString {
        for (letter in country) {
            append('\uD83C')
            append('\uDDE6' + (letter - 'a'))
        }
    }
}
