package eu.kanade.tachiyomi.ui.player.cast

import android.content.Context
import androidx.core.net.toUri
import androidx.media3.common.MimeTypes
import com.google.android.gms.cast.MediaInfo
import com.google.android.gms.cast.MediaLoadOptions
import com.google.android.gms.cast.MediaMetadata
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.common.images.WebImage
import eu.kanade.tachiyomi.animesource.model.Video

/**
 * One way to put a stream on the cast device, used by the player and by the episode sheet so both
 * send exactly the same thing.
 */
object CastSender {

    /**
     * The type the cast device is told to expect, or null for formats the receiver cannot play.
     *
     * [kind] is what the file's own bytes named. When it names a container it decides, because every
     * download is called ".mkv" whatever the source served; when it names nothing the address is
     * used, which is all there is for a link on the internet.
     */
    fun contentTypeOf(url: String, kind: VideoContainer.Kind? = null): String? {
        when (kind) {
            VideoContainer.Kind.MP4 -> return MimeTypes.VIDEO_MP4
            VideoContainer.Kind.WEBM -> return MimeTypes.VIDEO_WEBM
            VideoContainer.Kind.MATROSKA,
            VideoContainer.Kind.AVI,
            VideoContainer.Kind.FLV,
            -> return null

            null -> Unit
        }
        val clean = url.substringBefore('?').substringBefore('#').lowercase()
        return when {
            clean.endsWith(".m3u8") -> MimeTypes.APPLICATION_M3U8
            clean.endsWith(".mpd") -> MimeTypes.APPLICATION_MPD
            clean.endsWith(".webm") -> MimeTypes.VIDEO_WEBM
            clean.endsWith(".mkv") ||
                clean.endsWith(".avi") ||
                clean.endsWith(".flv") ||
                clean.endsWith(".wmv") -> null
            else -> MimeTypes.VIDEO_MP4
        }
    }

    /** The cast session that is connected right now, or null when nothing is casting. */
    fun currentSession(context: Context) = runCatching {
        CastContext.getSharedInstance(context).sessionManager.currentCastSession
    }.getOrNull()

    /**
     * Sends [video] to the connected cast device at [positionMs]. Returns false when nothing is
     * connected or the receiver cannot play the stream.
     */
    fun send(
        context: Context,
        video: Video,
        title: String,
        subtitle: String?,
        posterUrl: String?,
        positionMs: Long,
    ): Boolean {
        val session = currentSession(context) ?: return false
        val client = session.remoteMediaClient ?: return false
        val contentType = contentTypeOf(video.videoUrl) ?: return false

        val metadata = MediaMetadata(MediaMetadata.MEDIA_TYPE_MOVIE).apply {
            putString(MediaMetadata.KEY_TITLE, title)
            subtitle?.takeIf { it.isNotBlank() }?.let { putString(MediaMetadata.KEY_SUBTITLE, it) }
            posterUrl?.let { addImage(WebImage(it.toUri())) }
        }
        val mediaInfo = MediaInfo.Builder(video.videoUrl)
            .setStreamType(MediaInfo.STREAM_TYPE_BUFFERED)
            .setContentType(contentType)
            .setMetadata(metadata)
            .build()

        client.load(
            mediaInfo,
            MediaLoadOptions.Builder()
                .setPlayPosition(positionMs)
                .build(),
        )
        return true
    }
}
