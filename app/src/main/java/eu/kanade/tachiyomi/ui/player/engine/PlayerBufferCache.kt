package eu.kanade.tachiyomi.ui.player.engine

import android.content.Context
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import logcat.LogPriority
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import tachiyomi.core.common.util.system.logcat
import java.io.File

/**
 * What the player has already loaded, kept on the phone so that it is still there when the same
 * episode is opened again.
 *
 * Media3 buffers in memory, and its buffer lives and dies with the player object, which the player
 * screen releases when it closes. This is the disk layer under it: everything the player reads from
 * the network is written here, so opening the same episode again reads what was already loaded
 * instead of downloading it a second time, and an episode opened after another one is still here
 * as well.
 *
 * It outlives the app being closed, which is the whole point: an episode left and opened again the
 * next day starts from what was loaded. What it does not do is grow forever - the total is capped
 * at [MAX_BYTES] oldest first, and a file that has not been written for three days is dropped, so
 * the directory does not keep the past. Everything lives in one directory: a day of its own was a
 * buffer that could not be read after midnight, which is the opposite of what it is for.
 */
@UnstableApi
object PlayerBufferCache {

    /** Roughly a few episodes' worth of the part that was loaded ahead of the playhead. */
    private const val MAX_BYTES = 512L * 1024 * 1024

    private const val ROOT_DIR_NAME = "player_buffer"

    /** The one directory everything is kept in. */
    private const val DIR_NAME = "buffer"

    /** What the per-day layout of older builds named its directories with. */
    private const val DIR_PREFIX = "buffer-"

    /** What a signature in a path is replaced with, so the rest of the address still names the file. */
    private const val SIGNATURE_PLACEHOLDER = "_"

    /** How long a buffer file is kept after the last time it was written. */
    private const val KEEP_DAYS_MS = 3L * 24 * 60 * 60 * 1000

    @Volatile
    private var cache: Cache? = null

    /**
     * The cache this run of the app uses, or null when it cannot be opened, in which case the
     * player reads straight from the network instead of failing to play at all.
     */
    @Suppress("DEPRECATION")
    @Synchronized
    fun get(context: Context): Cache? {
        cache?.let { return it }

        val root = File(context.applicationContext.cacheDir, ROOT_DIR_NAME)
        root.mkdirs()
        val session = File(root, DIR_NAME).apply { mkdirs() }

        // The per-day directories of older builds are folded into the one directory before the cache
        // is opened: their files carry the same names, and the index is rebuilt from the files it
        // finds, so nothing that was already loaded is lost.
        foldDayDirectories(root, session)
        // What has not been written for the keep window goes, and the size cap drops the rest oldest
        // first as it fills.
        sweepOldFiles(session)

        val opened = runCatching {
            // The index lives inside the directory itself, so a directory that is kept is a cache
            // that is kept, and one that is deleted takes its entries with it.
            SimpleCache(session, LeastRecentlyUsedCacheEvictor(MAX_BYTES))
        }.getOrNull()

        logcat(LogPriority.INFO) {
            if (opened != null) "player buffer: reading and writing ${session.name}" else "player buffer: no cache"
        }
        cache = opened
        return opened
    }

    /**
     * The key of one item, made from what it is rather than from where it was fetched.
     *
     * The address is the wrong thing to key on: a source re-signs it on every resolve, with a token
     * in the query or a short one in the path, and a CDN may hand out a different host each time.
     * The episode, the server it came from and its quality do not change, and those three are the
     * key. Two episodes can never meet in it, and neither can two qualities of one episode: the
     * episode's own id and the quality's own name are both in the string.
     */
    fun itemKey(episodeId: Long, fromPhone: Boolean, server: String, quality: String): String {
        val role = if (fromPhone) "phone" else "source"
        return "ep$episodeId|$role|${tag(server)}|${tag(quality)}"
    }

    /** The server behind [url] when the source does not name one: its host, never its port. */
    fun serverOf(url: String): String {
        if (url.startsWith("http://127.0.0.1:") || url.startsWith("http://localhost:")) return "phone"
        return runCatching { url.toHttpUrlOrNull()?.host }.getOrNull() ?: "?"
    }

    /**
     * The same key with the other role: an episode that was served from this phone one time and
     * from the source the next still names the same bytes, so the one that is here is found.
     */
    fun otherRole(itemKey: String): String = when {
        "|phone|" in itemKey -> itemKey.replaceFirst("|phone|", "|source|")
        "|source|" in itemKey -> itemKey.replaceFirst("|source|", "|phone|")
        else -> itemKey
    }

    /**
     * The key whose bytes are really here: the item's own, or the other role's when only that has
     * anything. A stream that switched between the phone and the source then still starts from what
     * was loaded instead of from the network.
     */
    fun resolve(itemKey: String): String {
        if (itemKey.isEmpty() || hasContent(itemKey)) return itemKey
        val other = otherRole(itemKey)
        return if (other != itemKey && hasContent(other)) other else itemKey
    }

    /** A name that is safe inside a key and the same every time: no spaces, no dots, not too long. */
    private fun tag(text: String): String {
        val clean = buildString {
            text.lowercase().forEach { character ->
                append(if (character.isLetterOrDigit()) character else '-')
            }
        }.trim('-').replace(Regex("-+"), "-")
        return clean.take(24).ifEmpty { "?" }
    }

    /**
     * The key of one segment of a playlist: the item it belongs to and the segment's own name.
     *
     * A playlist's segments are signed one by one, and their links change with every resolve. The
     * item key and the segment's file name do not, so a segment kept from the first opening is found
     * again on the second.
     */
    fun segmentKey(itemKey: String, uri: String): String {
        val name = uri.substringBefore('?').substringAfterLast('/')
        // A segment whose own name is a signature keeps a digest of it, not one shared placeholder:
        // with the placeholder every such segment of the playlist got the same key, and the buffer
        // then answered the first segment's bytes for all of the rest. The digest is not the token
        // and cannot be used to fetch anything, and it still tells two segments apart.
        val part = if (looksLikeSignature(name)) digestOf(name) else name
        return "$itemKey#$part"
    }

    /** A short, stable digest of a name that must not appear in the key as it is. */
    private fun digestOf(value: String): String = runCatching {
        java.security.MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray())
            .joinToString("") { "%02x".format(it) }
            .take(16)
    }.getOrDefault(SIGNATURE_PLACEHOLDER)

    fun keyOf(uri: String): String {
        val address = uri.substringBefore('?').trim()
        if (address.isEmpty()) return uri.trim()
        // A token in the path changes the key just as surely as one in the query, and a source that
        // signs its links does it in both places. A segment that looks like a signature - long, and
        // only the characters a signature uses - is dropped from the key, so the same file keeps
        // the same key however it was signed.
        // The port of this app's own server changes every session and is not part of what the
        // address names - the path carries the episode. Kept, an episode played from a download in
        // progress got a new key every session, so its subtitle was fetched again every time.
        val stable = address
            .replace(Regex("^http://127\\.0\\.0\\.1:\\d+"), "http://127.0.0.1")
            .replace(Regex("^http://localhost:\\d+"), "http://localhost")
        val parts = stable.split('/')
        val cleaned = parts.map { part -> if (looksLikeSignature(part)) SIGNATURE_PLACEHOLDER else part }
        return cleaned.joinToString("/")
    }

    /**
     * Whether anything at all is already kept for this link.
     *
     * A link that is already in the buffer was a file when it was written, so it does not need to be
     * asked again what it answers with: the question costs a network round trip, and the answer is
     * already on the disk.
     */
    fun hasContent(itemKey: String): Boolean {
        if (itemKey.isEmpty()) return false
        val opened = cache ?: return false
        return runCatching { opened.getCachedBytes(itemKey, 0L, 1L) > 0L }.getOrDefault(false)
    }

    /** Whether one path segment is a signature rather than a name: long, and base64url or hex. */
    private fun looksLikeSignature(segment: String): Boolean {
        if (segment.length < 24) return false
        return segment.all { it.isLetterOrDigit() || it == '-' || it == '_' || it == '=' }
    }

    /** Moves what the per-day directories of older builds hold into the one directory. */
    private fun foldDayDirectories(root: File, session: File) {
        val days = root.listFiles()?.filter { it.isDirectory && it.name.startsWith(DIR_PREFIX) }.orEmpty()
        days.forEach { day ->
            day.listFiles()?.forEach { file ->
                runCatching {
                    val target = File(session, file.name)
                    // A file that is already there names the same bytes: the older one goes with the
                    // directory it came from.
                    if (!target.exists()) file.renameTo(target)
                }
            }
            runCatching { day.deleteRecursively() }
        }
    }

    /** Drops what has not been written for the keep window, so the directory does not keep the past. */
    private fun sweepOldFiles(session: File) {
        val files = session.listFiles() ?: return
        val now = System.currentTimeMillis()
        files.forEach { file ->
            if (now - file.lastModified() > KEEP_DAYS_MS) runCatching { file.delete() }
        }
    }
}
