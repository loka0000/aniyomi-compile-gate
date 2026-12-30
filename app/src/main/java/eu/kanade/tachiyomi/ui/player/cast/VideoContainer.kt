package eu.kanade.tachiyomi.ui.player.cast

import android.content.Context
import android.net.Uri
import java.io.File
import java.io.InputStream

/**
 * What a video file really is, read from its own first bytes.
 *
 * The name cannot decide what a TV can decode. `AnimeDownloader`'s plain-file road copies the
 * source's bytes across and now names the file after the container it sniffed, but every download
 * made before that is a ".mkv" holding whatever the source served - an MP4 with MP4 bytes under a
 * Matroska name - and the external-downloader road still asks another app for a ".mkv" whatever it
 * ends up writing. The first bytes of the file name the container, so they decide, and the name is kept
 * only as the fallback for a file whose bytes say nothing.
 *
 * Reading stops after [HEADER_BYTES], and one answer per address is kept, so a file is opened once
 * however often a screen asks about it.
 */
object VideoContainer {

    /** The containers a file's own bytes can name. */
    enum class Kind { MATROSKA, WEBM, MP4, AVI, FLV }

    /** Every header below sits inside the first sixteen bytes; sixty-four leaves room for the name. */
    private const val HEADER_BYTES = 64

    /** One answer per address. A null value means the bytes were read and named nothing. */
    private val sniffed = mutableMapOf<String, Kind?>()

    /** The cache is written from a screen and read from the cast coroutines, so it has one lock. */
    private val sniffLock = Any()

    /** How many files' answers are kept before the map is emptied. */
    private const val SNIFF_KEEP = 64

    /**
     * The container of [url]: what its bytes say when they say something, otherwise what its name
     * says. Null when neither does.
     */
    fun of(context: Context, url: String): Kind? = sniff(context, url) ?: fromName(url)

    /** What the file's own bytes say, or null when they do not name a container. */
    fun sniff(context: Context, url: String): Kind? {
        if (url.startsWith("http")) return null
        synchronized(sniffLock) {
            if (sniffed.containsKey(url)) return sniffed[url]
        }
        val kind = runCatching {
            openHeader(context, url)?.use { stream ->
                val header = ByteArray(HEADER_BYTES)
                // One read can return a handful of bytes - a content:// stream often does - and a
                // header that was never filled says nothing, so the name was used instead: every
                // download is named .mkv, and an MP4 was refused on a Chromecast as a Matroska.
                identify(header, fill(stream, header))
            }
        }.getOrNull()
        // Only an answer is kept. A file that could not be read - still being written, a stream
        // that was not there yet - used to be remembered as "nothing", so that file was sniffed
        // never again and the name decided for the rest of the process.
        if (kind != null) {
            synchronized(sniffLock) {
                if (sniffed.size > SNIFF_KEEP) sniffed.clear()
                sniffed[url] = kind
            }
        }
        return kind
    }

    /** Reads into [buffer] until it is full or the stream ends, and answers how much was read. */
    private fun fill(stream: InputStream, buffer: ByteArray): Int {
        var total = 0
        while (total < buffer.size) {
            val read = stream.read(buffer, total, buffer.size - total)
            if (read <= 0) break
            total += read
        }
        return total
    }

    /** What a container is by name, for a file whose bytes were not read. */
    fun fromName(url: String): Kind? = when (extensionOf(url)) {
        "MKV" -> Kind.MATROSKA
        "WEBM" -> Kind.WEBM
        "MP4", "M4V", "MOV" -> Kind.MP4
        "AVI" -> Kind.AVI
        "FLV" -> Kind.FLV
        else -> null
    }

    /** The extension the address ends with, upper case, or null when it has none. */
    fun extensionOf(url: String): String? {
        val name = url.substringBefore('?').substringBefore('#').substringAfterLast('/')
        val extension = name.substringAfterLast('.', "")
        return extension.takeIf { it.length in 2..5 && it.all(Char::isLetter) }?.uppercase()
    }

    /** What to call a container in a message, or null when it has no name. */
    fun label(kind: Kind?): String? = when (kind) {
        Kind.MATROSKA -> "MKV"
        Kind.WEBM -> "WebM"
        Kind.MP4 -> "MP4"
        Kind.AVI -> "AVI"
        Kind.FLV -> "FLV"
        null -> null
    }

    /** The first bytes of the file, however it is addressed. */
    private fun openHeader(context: Context, url: String): java.io.InputStream? {
        return if (url.startsWith("/")) {
            File(url).inputStream()
        } else {
            context.contentResolver.openInputStream(Uri.parse(url))
        }
    }

    /** The container the first [read] bytes name, or null when they name none. */
    private fun identify(header: ByteArray, read: Int): Kind? {
        if (read < 4) return null
        // Matroska and WebM both start with the EBML header: 1A 45 DF A3. The document type follows
        // within the same header, and says which of the two it is.
        if (header[0] == 0x1A.toByte() &&
            header[1] == 0x45.toByte() &&
            header[2] == 0xDF.toByte() &&
            header[3] == 0xA3.toByte()
        ) {
            return if (contains(header, read, "webm")) Kind.WEBM else Kind.MATROSKA
        }
        // MP4 and its relatives carry their box type at offset four: "ftyp".
        if (read >= 8 &&
            header[4] == 'f'.code.toByte() &&
            header[5] == 't'.code.toByte() &&
            header[6] == 'y'.code.toByte() &&
            header[7] == 'p'.code.toByte()
        ) {
            return Kind.MP4
        }
        // AVI is a RIFF file whose form type is "AVI ".
        if (read >= 12 &&
            header[0] == 'R'.code.toByte() &&
            header[1] == 'I'.code.toByte() &&
            header[2] == 'F'.code.toByte() &&
            header[3] == 'F'.code.toByte() &&
            header[8] == 'A'.code.toByte() &&
            header[9] == 'V'.code.toByte() &&
            header[10] == 'I'.code.toByte()
        ) {
            return Kind.AVI
        }
        // FLV starts with its own three letters.
        if (header[0] == 'F'.code.toByte() &&
            header[1] == 'L'.code.toByte() &&
            header[2] == 'V'.code.toByte()
        ) {
            return Kind.FLV
        }
        return null
    }

    /** True when the first [read] bytes hold [text], which is how the EBML document type is read. */
    private fun contains(header: ByteArray, read: Int, text: String): Boolean {
        val needle = text.toByteArray()
        if (read < needle.size) return false
        for (start in 0..(read - needle.size)) {
            var matches = true
            for (index in needle.indices) {
                if (header[start + index] != needle[index]) {
                    matches = false
                    break
                }
            }
            if (matches) return true
        }
        return false
    }
}
