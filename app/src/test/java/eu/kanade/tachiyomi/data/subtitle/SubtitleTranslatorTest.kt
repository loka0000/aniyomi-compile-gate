package eu.kanade.tachiyomi.data.subtitle

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The timing has to come out exactly as it went in.
 *
 * A translated track that drifts by a few hundred milliseconds reads as broken subtitles, and the
 * way that drift arrives is a timing line that is parsed into a duration and formatted back. These
 * tests hold the line to the characters it was read as, across the three formats a track arrives in.
 */
class SubtitleTranslatorTest {

    @Test
    fun subRipTimingIsCopiedVerbatim() {
        val body = """
            1
            00:00:01,000 --> 00:00:04,500
            Hello there

            2
            00:01:02,250 --> 00:01:05,001
            How are you?
        """.trimIndent()

        val cues = SubtitleTranslator.cues(SubtitleTranslator.Format.SubRip, body)
        assertEquals(listOf("00:00:01,000 --> 00:00:04,500", "00:01:02,250 --> 00:01:05,001"), cues.map { it.timing })
        assertEquals(listOf("Hello there", "How are you?"), cues.map { it.text })

        val rendered = SubtitleTranslator.render(cues, listOf("أهلاً", "إزيك؟"))
        val timings = rendered.lines().filter { it.contains("-->") }
        assertEquals(cues.map { it.timing }, timings)
    }

    @Test
    fun webVttKeepsItsOwnSeparator() {
        val body = """
            WEBVTT

            00:00:01.000 --> 00:00:04.500
            <v Speaker>Hello there
        """.trimIndent()

        val cues = SubtitleTranslator.cues(SubtitleTranslator.Format.WebVtt, body)
        assertEquals(listOf("00:00:01.000 --> 00:00:04.500"), cues.map { it.timing })
        assertEquals(listOf("Hello there"), cues.map { it.text })
    }

    @Test
    fun assDialogueBecomesSubRipTimingWithTheSameMilliseconds() {
        val body = """
            [Script Info]
            ScriptType: v4.00+

            [Events]
            Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
            Dialogue: 0,0:00:01.00,0:00:04.50,Default,,0,0,0,,{\i1}Hello{\i0} there
        """.trimIndent()

        val cues = SubtitleTranslator.cues(SubtitleTranslator.Format.Ass, body)
        assertEquals(listOf("00:00:01,000 --> 00:00:04,500"), cues.map { it.timing })
        assertEquals(listOf("Hello there"), cues.map { it.text })
    }

    @Test
    fun aBlankTranslationKeepsTheOriginalLine() {
        val cues = listOf(SubtitleTranslator.Cue("00:00:01,000 --> 00:00:02,000", "Hello"))
        val rendered = SubtitleTranslator.render(cues, listOf(""))
        assertEquals(true, rendered.contains("Hello"))
    }
}
