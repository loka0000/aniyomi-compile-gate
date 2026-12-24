package eu.kanade.tachiyomi.ui.entries.anime.track

import tachiyomi.domain.entries.anime.model.Anime

/**
 * The text to hand a tracker's search for an entry his source titles in Arabic: no tracker can find
 * an Arabic name, and these sources almost always carry the English one somewhere. Nothing is
 * translated - the Latin text is taken from the entry itself, in this order:
 *  1. the entry's own title, when it carries no Arabic at all;
 *  2. the longest Latin run inside the title, for a title that mixes the two;
 *  3. its URL, whose slug is the English title on these sources ("/anime/black-clover-2nd-season");
 *  4. the longest Latin run inside the description, which the sources fill with the English name.
 * When none of them carries Latin text the result is blank and the search field is left empty for
 * him to type in: an empty box is better than a wrong name.
 */
internal fun trackerSearchTitle(anime: Anime): String {
    val title = anime.title.trim()
    if (title.isNotEmpty() && title.none { it in ARABIC }) return title
    latinRun(anime.title)?.let { return it }
    urlTitle(anime.url)?.let { return it }
    latinRun(anime.description.orEmpty())?.let { return it }
    return ""
}

/** The Arabic script, so a title that is entirely in it is not taken as the search text. */
private val ARABIC = '\u0600'..'\u06FF'

/** A run of Latin words inside a text, ignoring single short tokens such as «AR» or «HD». */
private val LATIN_RUN = Regex("[A-Za-z0-9][A-Za-z0-9'&:!.\\-]*(?: [A-Za-z0-9][A-Za-z0-9'&:!.\\-]*)*")

/** Source-side words that are not part of a title, so a slug ending in them still searches clean. */
private val NOISE = setOf(
    "dub", "dubbed", "sub", "subbed", "hindi", "urdu", "english", "arabic", "indo", "indonesia",
    "bangla", "tamil", "telugu", "malayalam", "multi", "audio", "watch", "online", "free", "full",
)

private fun latinRun(text: String): String? {
    return LATIN_RUN.findAll(text)
        .map { it.value.trim().trim('.', '!', ':', '&', '-') }
        .filter { run -> run.any { it.isLetter() } && run.count { it == ' ' } >= 1 }
        .maxByOrNull { it.length }
        ?.takeIf { it.length >= 4 }
}

/** The English title carried in a source URL's last segment, when that segment is words. */
private fun urlTitle(url: String): String? {
    val slug = url.substringBefore('?').substringAfterLast('/', "")
    if (slug.isBlank()) return null
    val words = slug.replace('-', ' ')
        .replace('_', ' ')
        .split(' ')
        .map { it.trim() }
        .filter { word ->
            word.length > 1 &&
                word.any { it.isLetter() } &&
                word.any { !it.isDigit() }
        }
    // A slug often ends in the language it was dubbed in: the title is what comes before it.
    val clean = words.takeWhile { it.lowercase() !in NOISE }
    val title = if (clean.size >= 2) clean else words
    if (title.size < 2) return null
    return title.joinToString(" ")
}
