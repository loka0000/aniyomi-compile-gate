package eu.kanade.tachiyomi.ui.player.cast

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

    fun read(file: File): String = decode(file.readBytes())

    fun decode(bytes: ByteArray, length: Int = bytes.size): String {
        if (length >= 3 &&
            bytes[0] == 0xEF.toByte() &&
            bytes[1] == 0xBB.toByte() &&
            bytes[2] == 0xBF.toByte()
        ) {
            return String(bytes, 3, length - 3, UTF8)
        }
        if (length >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) {
            return String(bytes, 2, length - 2, Charsets.UTF_16LE)
        }
        if (length >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
            return String(bytes, 2, length - 2, Charsets.UTF_16BE)
        }
        strictUtf8(bytes, length)?.let { return it }
        val arabic = String(bytes, 0, length, ARABIC)
        val letters = arabic.count { it in '\u0600'..'\u06FF' }
        val drawn = arabic.count { !it.isWhitespace() }
        return if (letters * 10 >= drawn) arabic else String(bytes, 0, length, LATIN)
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
