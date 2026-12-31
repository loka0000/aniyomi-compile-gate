package eu.kanade.tachiyomi.ui.player

import eu.kanade.tachiyomi.animesource.model.Video
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * What a source said its link is, when it said anything.
 *
 * A provider can hand over an HLS or DASH manifest on an address with no extension at all, and the
 * player and the cast both used to decide what a link was from its name alone: such a link became a
 * progressive file that read an "#EXTM3U" body and failed to open, and went to a Chromecast as
 * video/mp4. The type travels in the video's memo, which is the field the model already has for
 * extra data - a new property on Video would change a constructor every installed extension is
 * built against.
 */
fun Video.declaredMimeType(): String? =
    runCatching { memo[MIME_TYPE_KEY]?.jsonPrimitive?.contentOrNull }.getOrNull()
        ?.takeIf { it.isNotBlank() }

/** The key the CloudStream bridge writes the type under. */
private const val MIME_TYPE_KEY = "aniyomi:mimeType"
