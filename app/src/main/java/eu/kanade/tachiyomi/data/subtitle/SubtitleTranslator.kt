package eu.kanade.tachiyomi.data.subtitle

import kotlin.coroutines.cancellation.CancellationException

/**
 * A subtitle file as cues, so the text can be replaced while the file's own timing is kept.
 *
 * The timing line is held as the characters that were read, never as a parsed number and never
 * re-formatted: a translated track that drifts by a few hundred milliseconds reads as broken
 * subtitles, and a number that goes through a duration type and back is exactly how that drift
 * arrives. The line is copied in and copied out unchanged, position settings included - with one
 * exception, a WebVTT cue's separator, which becomes the comma the written SubRip file needs while
 * every digit stays the digit that was read.
 *
 * The text is the cue's plain words. Styling is dropped on the way in - ASS override blocks, HTML
 * tags - because a translated line is written by a translator that knows nothing about the original
 * markup, and half a tag left in place is worse than no styling at all.
 */
object SubtitleTranslator {

    /** One cue: the line that was read, the text in it, and the timing line untouched. */
    data class Cue(
        val timing: String,
        val text: String,
    )

    /** The subtitle formats a track can arrive in. */
    enum class Format {
        SubRip,
        WebVtt,
        Ass,
        Unknown,
        ;

        companion object {
            /** Guessed from the name, and from the first line when the name says nothing. */
            fun of(name: String, head: String): Format {
                val lower = name.lowercase()
                return when {
                    lower.endsWith(".srt") -> SubRip
                    lower.endsWith(".vtt") -> WebVtt
                    lower.endsWith(".ass") || lower.endsWith(".ssa") -> Ass
                    head.contains("-->") && head.contains("WEBVTT") -> WebVtt
                    head.contains("-->") -> SubRip
                    head.contains("[Script Info]") || head.contains("Dialogue:") -> Ass
                    else -> Unknown
                }
            }
        }
    }

    /**
     * Reads a subtitle file into cues.
     *
     * Everything that is not a cue is dropped: headers, numbering, comments, ASS style sections and
     * the WebVTT header block. A file this cannot make sense of comes back empty, and the caller
     * treats that as "nothing to translate" rather than as an error.
     */
    fun cues(format: Format, body: String): List<Cue> = when (format) {
        Format.Ass -> assCues(body)
        // A WebVTT cue is read into the SubRip timing line the translated file is written with: that
        // file is always a .srt, and Media3's own SubRip reader takes the milliseconds only after a
        // comma, so a line copied through with its dot parsed as no cue at all and a translated track
        // from a .vtt source drew nothing.
        Format.WebVtt -> timingCues(body, comma = false).map { it.copy(timing = subRipTiming(it.timing)) }
        Format.SubRip -> timingCues(body, comma = true)
        Format.Unknown -> emptyList()
    }

    /**
     * Writes the cues back with [translated] in place of their text, timing lines untouched.
     *
     * A cue whose translation came back blank keeps its own text: a line that vanished is a hole in
     * the episode, and the original at least says what was said.
     */
    fun render(cues: List<Cue>, translated: List<String>): String = buildString {
        cues.forEachIndexed { index, cue ->
            append(index + 1)
            append('\n')
            append(cue.timing)
            append('\n')
            append(translated.getOrNull(index)?.takeIf { it.isNotBlank() } ?: cue.text)
            append('\n')
            append('\n')
        }
    }

    /**
     * Translates every cue, in order.
     *
     * The cue before is handed to [translate] as context: a subtitle line is half a sentence more
     * often than not, and a translator given one line at a time answers the fragment. Each answer is
     * asked for once, and the cues are translated one after another rather than all at once - the
     * model is on the device and the caller shows progress by how many are done.
     */
    suspend fun translate(
        cues: List<Cue>,
        translate: suspend (text: String, previous: String?) -> String,
    ): List<String> {
        val answers = ArrayList<String>(cues.size)
        cues.forEachIndexed { index, cue ->
            val previous = cues.getOrNull(index - 1)?.text
            // A cancelled run must not come back as a track of blanks: render() keeps the original
            // line for a blank answer, so swallowing the cancellation produced a whole untranslated
            // track that looked finished.
            answers += runCatching { translate(cue.text, previous) }
                .getOrElse { if (it is CancellationException) throw it else "" }
        }
        return answers
    }

    /**
     * Cues from a file whose cues are a timing line and then the text, which is SubRip and WebVTT
     * alike: the only difference is the separator inside the time, and it is kept as it was read.
     */
    private fun timingCues(body: String, comma: Boolean): List<Cue> {
        val lines = body.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        val cues = mutableListOf<Cue>()
        var index = 0
        while (index < lines.size) {
            val line = lines[index]
            if (!isTiming(line, comma)) {
                index++
                continue
            }
            val timing = line.trim()
            index++
            val text = StringBuilder()
            while (index < lines.size && lines[index].isNotBlank() && !isTiming(lines[index], comma)) {
                if (text.isNotEmpty()) text.append('\n')
                text.append(plain(lines[index]))
                index++
            }
            cues += Cue(timing = timing, text = text.toString().trim())
        }
        return cues.filter { it.text.isNotBlank() }
    }

    /**
     * A WebVTT timing line as the SubRip one the translated file needs.
     *
     * Only the separator changes: the numbers are the ones that were read, so the cue stays where it
     * was. Everything after the end time is a WebVTT cue setting - «align:start position:0%» - which
     * SubRip has no place for and which is dropped with it.
     */
    private fun subRipTiming(timing: String): String {
        val parts = timing.split("-->", limit = 2)
        if (parts.size != 2) return timing.replace('.', ',')
        val start = parts[0].trim().replace('.', ',')
        val end = parts[1].trim().substringBefore(' ').replace('.', ',')
        return "$start --> $end"
    }

    /**
     * Cues from an ASS/SSA script: one Dialogue line each, its own start and end turned into a SubRip
     * timing line so the translated file is a format both engines already read.
     *
     * The times are read as written and written back with the same milliseconds; only the separator
     * and the field order change, which is what the format itself asks for.
     */
    private fun assCues(body: String): List<Cue> {
        val cues = mutableListOf<Cue>()
        body.replace("\r\n", "\n").replace('\r', '\n').split('\n').forEach { line ->
            if (!line.startsWith("Dialogue:", ignoreCase = true)) return@forEach
            // The first nine fields are fixed and the text is the rest, commas and all.
            val fields = line.substringAfter(':').split(',', limit = 10)
            if (fields.size < 10) return@forEach
            val start = assTime(fields[1].trim()) ?: return@forEach
            val end = assTime(fields[2].trim()) ?: return@forEach
            val text = plain(fields[9].replace("\\N", "\n").replace("\\n", "\n")).trim()
            if (text.isBlank()) return@forEach
            cues += Cue(timing = "$start --> $end", text = text)
        }
        return cues
    }

    /** `0:00:01.00` as `00:00:01,000`, or null when the field is not a time. */
    private fun assTime(field: String): String? {
        val parts = field.split(':')
        if (parts.size != 3) return null
        val hours = parts[0].toIntOrNull() ?: return null
        val minutes = parts[1].toIntOrNull() ?: return null
        val seconds = parts[2].toDoubleOrNull() ?: return null
        val whole = seconds.toInt()
        val millis = ((seconds - whole) * 1000).toInt().coerceIn(0, 999)
        // Locale.ROOT, not the phone's locale: with the app in Arabic the default locale writes
        // Arabic-Indic digits here, and no subtitle parser reads a timing line written that way - every
        // cue of a translated ASS track died on it.
        return String.format(java.util.Locale.ROOT, "%02d:%02d:%02d,%03d", hours, minutes, whole, millis)
    }

    private fun isTiming(line: String, comma: Boolean): Boolean {
        if (!line.contains("-->")) return false
        val left = line.substringBefore("-->").trim()
        return if (comma) left.contains(',') else left.contains('.')
    }

    /** The words of a line: ASS override blocks, HTML tags and the WebVTT voice spans taken out. */
    private fun plain(text: String): String = text
        .replace(ASS_OVERRIDE, "")
        .replace(HTML_TAG, "")
        .replace(VTT_VOICE, "")
        .trim()

    private val ASS_OVERRIDE = Regex("""\{[^}]*}""")
    private val HTML_TAG = Regex("""<[^>]*>""")
    private val VTT_VOICE = Regex("""^<v [^>]*>""")
}
