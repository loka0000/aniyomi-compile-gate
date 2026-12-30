package eu.kanade.tachiyomi.ui.player.cast.dlna

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns

/** A file on the phone, described the way the TV has to be told about it. */
data class CastFile(val mimeType: String, val sizeBytes: Long?)

/** What a stream is, read from its address, for the TV that has to decode it. */
object CastStreams {

    /** A file on the phone rather than a link the TV can fetch by itself. */
    fun isLocal(url: String): Boolean = !url.startsWith("http")

    /**
     * A link that only answers on this phone: the server that serves a download while it grows and
     * the playlist it makes for an HLS download both listen on the loopback address. A TV handed
     * that address asks its own loopback, so it has to be published through the relay first - the
     * receiver is given this phone's address on the network, not 127.0.0.1.
     */
    fun isLoopback(url: String): Boolean = runCatching {
        val host = java.net.URI(url).host.orEmpty().lowercase()
        host == "localhost" || host == "::1" || host == "[::1]" || host.startsWith("127.")
    }.getOrDefault(false)

    fun mimeOf(url: String): String {
        val clean = url.substringBefore('?').substringBefore('#').lowercase()
        return when {
            clean.endsWith(".m3u8") -> "application/vnd.apple.mpegurl"
            clean.endsWith(".mpd") -> "application/dash+xml"
            clean.endsWith(".mkv") -> "video/x-matroska"
            clean.endsWith(".webm") -> "video/webm"
            clean.endsWith(".ts") -> "video/mp2t"
            clean.endsWith(".avi") -> "video/avi"
            else -> "video/mp4"
        }
    }

    /**
     * What the download behind [url] actually is.
     *
     * A content:// address carries no extension, so reading the type off the address answered
     * video/mp4 for every download, whatever it was: a Matroska episode was handed to the TV as mp4,
     * and the set was asked to decode it with the wrong pipeline. The file's own name and the
     * resolver's own type are asked instead.
     */
    fun fileInfo(context: Context, url: String): CastFile {
        val uri = Uri.parse(url)
        val resolver = context.contentResolver
        val declared = runCatching { resolver.getType(uri) }.getOrNull()
        val name = fileName(context, uri)
        val extension = name
            .substringAfterLast('.', "")
            .lowercase()
            .takeIf { it.length in 2..5 && it.all(Char::isLetter) }
        val mimeType = declared?.takeIf { it.contains('/') && !it.endsWith("/octet-stream") }
            ?: extension?.let { mimeOfExtension(it) }
            ?: "video/mp4"
        val size = runCatching {
            resolver.openAssetFileDescriptor(uri, "r")?.use { it.length }?.takeIf { it > 0L }
                ?: resolver.openFileDescriptor(uri, "r")?.use { it.statSize }?.takeIf { it > 0L }
        }.getOrNull()
        return CastFile(mimeType, size)
    }

    /** The file's own name, from the resolver when it says, otherwise from the address. */
    private fun fileName(context: Context, uri: Uri): String {
        val fromResolver = runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
        }.getOrNull()
        if (!fromResolver.isNullOrBlank()) return fromResolver
        return Uri.decode(uri.lastPathSegment.orEmpty()).substringAfterLast('/')
    }

    /** The type a set expects for an extension, so the link and the bytes agree. */
    private fun mimeOfExtension(extension: String): String = when (extension.lowercase()) {
        "m3u8" -> "application/vnd.apple.mpegurl"
        "mpd" -> "application/dash+xml"
        "mkv" -> "video/x-matroska"
        "webm" -> "video/webm"
        "ts" -> "video/mp2t"
        "avi" -> "video/avi"
        "mov" -> "video/quicktime"
        "m4v" -> "video/x-m4v"
        else -> "video/mp4"
    }

    /** The extension that goes with a type, for the address the relay publishes. */
    fun extensionOf(mimeType: String): String = when (mimeType) {
        "application/vnd.apple.mpegurl" -> "m3u8"
        "application/dash+xml" -> "mpd"
        "video/x-matroska" -> "mkv"
        "video/webm" -> "webm"
        "video/mp2t" -> "ts"
        "video/avi" -> "avi"
        "video/quicktime" -> "mov"
        "video/x-m4v" -> "m4v"
        "text/vtt" -> "vtt"
        else -> "mp4"
    }
}
