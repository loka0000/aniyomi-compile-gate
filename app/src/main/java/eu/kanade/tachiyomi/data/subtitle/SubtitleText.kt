package eu.kanade.tachiyomi.data.subtitle

import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/**
 * A subtitle file's text, read in the charset it is actually written in.
 *
 * The player on the phone reads these files with a detector of its own, so an Arabic .srt saved in
 * Windows-1256 looks right there; the cast and burn paths read the same picked file as UTF-8 and sent
 * the receiver broken letters, with nothing saying why. A byte order mark is the file saying which
 * charset it is in, and after that the answer is which of the two legacy charsets reads as text: the
 * one that comes out as Arabic letters is the one an Arabic subtitle was written in.
 */
object SubtitleText {

    private val UTF8 = Charsets.UTF_8
    private val ARABIC = Charset.forName("windows-1256")
    private val LATIN = Charset.forName("windows-1252")

    /**
     * A subtitle's text and the charset it was read in.
     *
     * The name is the one ffmpeg takes for `charenc`: the burn hands ffmpeg the file's path, and its
     * subtitle reader assumes UTF-8 and refuses anything else unless it is told, so the burn failed
     * outright on a Windows-1256 Arabic file.
     */
    data class Subtitle(val text: String, val charset: String)

    fun read(file: File): Subtitle = decode(file.readBytes())

    /** Only the charset a file is written in, for the burn's filter. */
    fun charsetOf(file: File): String = read(file).charset

    /**
     * Whether what came back is a subtitle at all.
     *
     * A 403 page, a throttle answer or a JSON error saved as a track is read as the track on every
     * later press, so the sheet says «failed» for ever and nothing asks the address again. The
     * formats the translator reads are all here: SubRip and WebVTT by their timing lines, ASS and
     * SSA by their own header or their dialogue lines.
     */
    fun looksLikeTrack(bytes: ByteArray): Boolean {
        if (bytes.isEmpty()) return false
        val head = decode(bytes, minOf(bytes.size, 2048)).text.trimStart()
        if (head.isEmpty() || head.startsWith("<") || head.startsWith("{")) return false
        return head.contains("-->") ||
            head.contains("WEBVTT", ignoreCase = true) ||
            head.contains("[Script Info]", ignoreCase = true) ||
            head.contains("Dialogue:", ignoreCase = true)
    }

    fun decode(bytes: ByteArray, length: Int = bytes.size): Subtitle {
        if (length >= 3 &&
            bytes[0] == 0xEF.toByte() &&
            bytes[1] == 0xBB.toByte() &&
            bytes[2] == 0xBF.toByte()
        ) {
            return Subtitle(String(bytes, 3, length - 3, UTF8), "UTF-8")
        }
        if (length >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) {
            return Subtitle(String(bytes, 2, length - 2, Charsets.UTF_16LE), "UTF-16LE")
        }
        if (length >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
            return Subtitle(String(bytes, 2, length - 2, Charsets.UTF_16BE), "UTF-16BE")
        }
        strictUtf8(bytes, length)?.let { return Subtitle(it, "UTF-8") }
        val arabic = String(bytes, 0, length, ARABIC)
        // A run of Arabic letters, not a share of the file: a bilingual file that is mostly English
        // with two Arabic lines is 4% Arabic, and a share rule read it as Latin and turned those two
        // lines into mojibake. Arabic letters come in words; a Latin file read as Arabic gives single
        // letters between the ones that were already Latin.
        return if (longestArabicRun(arabic) >= 3) {
            Subtitle(arabic, "windows-1256")
        } else {
            Subtitle(String(bytes, 0, length, LATIN), "windows-1252")
        }
    }

    /** The longest stretch of Arabic letters in a text. */
    private fun longestArabicRun(text: String): Int {
        var longest = 0
        var run = 0
        text.forEach { character ->
            if (character in '\u0600'..'\u06FF') {
                run++
                if (run > longest) longest = run
            } else {
                run = 0
            }
        }
        return longest
    }

    /** UTF-8 only when the bytes really are UTF-8: a strict decode, not one that guesses. */
    private fun strictUtf8(bytes: ByteArray, length: Int): String? = runCatching {
        UTF8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes, 0, length))
            .toString()
    }.getOrNull()
}
