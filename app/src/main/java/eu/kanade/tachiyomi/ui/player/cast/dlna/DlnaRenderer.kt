package eu.kanade.tachiyomi.ui.player.cast.dlna

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/**
 * The calls one DLNA renderer accepts: play, pause, seek, stop, where it is, and its volume.
 *
 * Everything is asked of the TV and answered by the TV; nothing here assumes a position or a state,
 * so the cast bar shows what the set is really doing.
 */
class DlnaRenderer(private val device: DlnaDevice, private val client: OkHttpClient) {

    /**
     * The control path gets its own timeouts. Every renderer call went through the app's general
     * client, which waits thirty seconds for a connect and two minutes for a call, so one volume
     * press on a set that had gone away froze the bar for half a minute, and the support probe made
     * two such calls back to back.
     */
    private val controlClient: OkHttpClient = client.newBuilder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(4, TimeUnit.SECONDS)
        .callTimeout(6, TimeUnit.SECONDS)
        .build()

    private val xmlType = "text/xml; charset=\"utf-8\"".toMediaType()

    /**
     * The set's own words the last time it refused a call, for the screen that reports it.
     *
     * Written on an IO thread and read on the UI thread, so it is volatile: a plain var can be seen
     * stale there, and the screen would report the refusal before last.
     */
    @Volatile
    var lastError: String? = null
        private set

    /**
     * The set's own description of its RenderingControl service, read once.
     *
     * It was fetched over HTTP on every volume read, and the bar reads the volume every four seconds
     * while it is open, so a cast made one description request after another for as long as it ran.
     * The description of a set does not change during a cast. A failed read is not kept, so a set
     * that did not answer once is asked again rather than being written off.
     */
    private var scpd: String? = null

    /** The volume range the description gave, once it has been read out of it. */
    private var volumeRange: IntRange? = null

    val hasVolume: Boolean get() = device.renderingControlControlUrl != null

    /** Hands the TV a stream to play, with the title its own screen shows. */
    suspend fun setStream(url: String, mimeType: String, title: String, sizeBytes: Long? = null): Boolean {
        // A strict set refuses a new URI while it is still playing one (701), so it is stopped
        // first; the caller's retry then re-sends the URI rather than only Play.
        stop()
        val arguments = "<InstanceID>0</InstanceID>" +
            "<CurrentURI>${DlnaSoap.escape(url)}</CurrentURI>" +
            "<CurrentURIMetaData>${DlnaSoap.escape(didl(url, mimeType, title, sizeBytes))}</CurrentURIMetaData>"
        return call(device.avTransportControlUrl, DlnaSoap.AV_TRANSPORT, "SetAVTransportURI", arguments)
    }

    suspend fun play(): Boolean =
        call(device.avTransportControlUrl, DlnaSoap.AV_TRANSPORT, "Play", "<InstanceID>0</InstanceID><Speed>1</Speed>")

    suspend fun pause(): Boolean =
        call(device.avTransportControlUrl, DlnaSoap.AV_TRANSPORT, "Pause", "<InstanceID>0</InstanceID>")

    suspend fun stop(): Boolean =
        call(device.avTransportControlUrl, DlnaSoap.AV_TRANSPORT, "Stop", "<InstanceID>0</InstanceID>")

    suspend fun seekTo(positionMs: Long): Boolean {
        val arguments = "<InstanceID>0</InstanceID><Unit>REL_TIME</Unit>" +
            "<Target>${DlnaSoap.formatTime(positionMs)}</Target>"
        return call(device.avTransportControlUrl, DlnaSoap.AV_TRANSPORT, "Seek", arguments)
    }

    /** What the set is doing, in the words this app branches on, or null when it did not answer. */
    suspend fun transport(): DlnaTransport? {
        val body =
            query(device.avTransportControlUrl, DlnaSoap.AV_TRANSPORT, "GetTransportInfo", "<InstanceID>0</InstanceID>")
                ?: return null
        return DlnaTransport.of(DlnaSoap.valuesOf(body, setOf("CurrentTransportState"))["CurrentTransportState"])
    }

    /** Where the TV is and how long the stream is; either can be null when the set does not say. */
    suspend fun position(): DlnaPosition? {
        val body =
            query(device.avTransportControlUrl, DlnaSoap.AV_TRANSPORT, "GetPositionInfo", "<InstanceID>0</InstanceID>")
                ?: return null
        // RelTime only. AbsTime is broadcast time, not where the set is, so falling back to it put
        // a number that is not the position into the bar, the resume point and the end-of-episode
        // check. Null is the honest answer.
        val values = DlnaSoap.valuesOf(body, setOf("RelTime", "TrackDuration"))
        val position = DlnaSoap.parseTime(values["RelTime"])
        return DlnaPosition(positionMs = position, durationMs = DlnaSoap.parseTime(values["TrackDuration"]))
    }

    /** The TV's volume from 0 to 1, or null when the set has no volume control or did not answer. */
    suspend fun volume(): Float? {
        val control = device.renderingControlControlUrl ?: return null
        val body =
            query(
                control,
                DlnaSoap.RENDERING_CONTROL,
                "GetVolume",
                "<InstanceID>0</InstanceID><Channel>Master</Channel>",
            )
                ?: return null
        val value = DlnaSoap.valuesOf(body, setOf("CurrentVolume"))["CurrentVolume"]?.toIntOrNull() ?: return null
        // The set's own declared range, not an assumed 0 to 100: a set that runs 0 to 40 was scaled
        // wrongly on the slider and in what gets recorded and put back.
        val range = volumeRange()
        val min = range?.first ?: 0
        val max = range?.last ?: 100
        if (max <= min) return null
        return (value.coerceIn(min, max) - min).toFloat() / (max - min).toFloat()
    }

    /** True when the set is muted, or null when it has no volume control or did not answer. */
    suspend fun muted(): Boolean? {
        val control = device.renderingControlControlUrl ?: return null
        val body =
            query(
                control,
                DlnaSoap.RENDERING_CONTROL,
                "GetMute",
                "<InstanceID>0</InstanceID><Channel>Master</Channel>",
            )
                ?: return null
        return DlnaSoap.valuesOf(body, setOf("CurrentMute"))["CurrentMute"]?.let {
            it == "1" || it.equals("true", ignoreCase = true)
        }
    }

    /**
     * Mutes or unmutes the set itself.
     *
     * This is what silence has to use: a set whose own range starts at one does not go quiet at a
     * volume of zero, it clamps back to one, so asking for zero can never silence it.
     */
    suspend fun setMuted(muted: Boolean): Boolean {
        val control = device.renderingControlControlUrl ?: return false
        val arguments = "<InstanceID>0</InstanceID><Channel>Master</Channel>" +
            "<DesiredMute>${if (muted) 1 else 0}</DesiredMute>"
        return call(control, DlnaSoap.RENDERING_CONTROL, "SetMute", arguments)
    }

    /**
     * Whether this set has a volume under its own volume steps, and where that volume may go.
     *
     * Two questions, both optional in the protocol: the set's description states the range its
     * volume may take, and GetVolumeDBRange states the range of the dB volume that sits under it.
     * A set that answers neither, or answers the description but not the range, gets null here and
     * the two extra buttons simply never exist.
     */
    suspend fun volumeSupport(): DlnaVolumeSupport? {
        val range = volumeDbRange() ?: return null
        val floor = volumeFloor() ?: DEFAULT_VOLUME_FLOOR
        // A set that already goes down to zero has nothing under its own floor to reach.
        if (floor <= 0) return null
        return DlnaVolumeSupport(floor = floor, dbMin = range.first, dbMax = range.last)
    }

    /**
     * The lowest volume the set says it takes, from its own RenderingControl description.
     *
     * A set whose floor is above zero cannot be silenced by volume at all, and one whose floor is
     * zero has nothing under it to reach, so the dB buttons are only worth having above zero.
     */
    private suspend fun volumeFloor(): Int? {
        val xml = scpd() ?: return null
        // The state variable is named Volume; VolumeDB is a different one and must not match.
        val block = STATE_VARIABLE.findAll(xml)
            .map { it.groupValues[1] }
            .firstOrNull { it.contains("<name>Volume</name>") }
            ?: return null
        return MINIMUM.find(block)?.groupValues?.get(1)?.toIntOrNull()
    }

    /** The set's own volume range from its description, or null when it does not state one. */
    private suspend fun volumeRange(): IntRange? {
        volumeRange?.let { return it }
        val xml = scpd() ?: return null
        val block = STATE_VARIABLE.findAll(xml)
            .map { it.groupValues[1] }
            .firstOrNull { it.contains("<name>Volume</name>") }
            ?: return null
        val min = MINIMUM.find(block)?.groupValues?.get(1)?.toIntOrNull() ?: return null
        val max = MAXIMUM.find(block)?.groupValues?.get(1)?.toIntOrNull() ?: return null
        if (max <= min) return null
        val range = min..max
        volumeRange = range
        return range
    }

    /** The set's RenderingControl description, fetched once and kept when it arrives. */
    private suspend fun scpd(): String? {
        scpd?.let { return it }
        val url = device.renderingControlScpdUrl ?: return null
        val xml = withContext(Dispatchers.IO) {
            runCatching {
                controlClient.newCall(Request.Builder().url(url).build()).execute().use { response ->
                    if (!response.isSuccessful) return@use null
                    response.peekBody(SCPD_BYTES).string()
                }
            }.getOrNull()
        }
        if (!xml.isNullOrBlank()) scpd = xml
        return xml
    }

    /** The range of the dB volume, in 1/256 dB, or null when the set does not implement it. */
    private suspend fun volumeDbRange(): IntRange? {
        val control = device.renderingControlControlUrl ?: return null
        val body = query(
            control,
            DlnaSoap.RENDERING_CONTROL,
            "GetVolumeDBRange",
            "<InstanceID>0</InstanceID><Channel>Master</Channel>",
        ) ?: return null
        val values = DlnaSoap.valuesOf(body, setOf("MinValue", "MaxValue"))
        val min = values["MinValue"]?.toIntOrNull() ?: return null
        val max = values["MaxValue"]?.toIntOrNull() ?: return null
        return if (min < max) min..max else null
    }

    /** The set's dB volume right now, in 1/256 dB, or null when it does not say. */
    suspend fun volumeDb(): Int? {
        val control = device.renderingControlControlUrl ?: return null
        val body = query(
            control,
            DlnaSoap.RENDERING_CONTROL,
            "GetVolumeDB",
            "<InstanceID>0</InstanceID><Channel>Master</Channel>",
        ) ?: return null
        return DlnaSoap.valuesOf(body, setOf("CurrentVolume"))["CurrentVolume"]?.toIntOrNull()
    }

    /** Sets the dB volume, which is the only volume that goes below the set's own floor. */
    suspend fun setVolumeDb(value: Int): Boolean {
        val control = device.renderingControlControlUrl ?: return false
        val arguments = "<InstanceID>0</InstanceID><Channel>Master</Channel>" +
            "<DesiredVolume>$value</DesiredVolume>"
        return call(control, DlnaSoap.RENDERING_CONTROL, "SetVolumeDB", arguments)
    }

    suspend fun setVolume(volume: Float): Boolean {
        val control = device.renderingControlControlUrl ?: return false
        // The same declared range volume() reads it through. A set that states 0 to 40 was sent 0 to
        // 100, so every press overshot and the slider never agreed with the set. Truncating 0.55 to
        // 54 also put every press a unit away from the one asked for, which is why it rounds.
        val range = volumeRange()
        val min = range?.first ?: 0
        val max = range?.last ?: 100
        val level = (min + volume.coerceIn(0f, 1f) * (max - min)).roundToInt().coerceIn(min, max)
        val arguments = "<InstanceID>0</InstanceID><Channel>Master</Channel><DesiredVolume>$level</DesiredVolume>"
        return call(control, DlnaSoap.RENDERING_CONTROL, "SetVolume", arguments)
    }

    private suspend fun call(url: String, service: String, action: String, arguments: String): Boolean =
        query(url, service, action, arguments) != null

    private suspend fun query(url: String, service: String, action: String, arguments: String): String? =
        withContext(Dispatchers.IO) {
            // Cleared before the call, not after a good answer: a call that never landed - the set
            // went away, the connection was refused - left the refusal from minutes before standing,
            // and the screen sent him after a fault the set had never just given.
            lastError = null
            val request = Request.Builder()
                .url(url)
                .header("SOAPACTION", "\"$service#$action\"")
                .header("Content-Type", "text/xml; charset=\"utf-8\"")
                .post(DlnaSoap.envelope(service, action, arguments).toRequestBody(xmlType))
                .build()
            runCatching {
                controlClient.newCall(request).execute().use { response ->
                    val text = response.peekBody(64L * 1024L).string()
                    // The status decides, in both branches. A 500 carrying an HTML page used to
                    // count as success because only a SOAP fault was looked at, and a set that
                    // answered 200 with nothing in it was read as a refusal.
                    if (!response.isSuccessful) {
                        lastError = DlnaSoap.faultOf(text) ?: "HTTP ${response.code}"
                        return@use null
                    }
                    if (text.isBlank()) {
                        // An empty 200 is an answer: the set took it and said nothing.
                        return@use ""
                    }
                    if (DlnaSoap.isFault(text)) {
                        lastError = DlnaSoap.faultOf(text) ?: "the TV refused the request"
                        return@use null
                    }
                    lastError = null
                    text
                }
            }.getOrNull()
        }

    /** The metadata a renderer needs before it will show a title and play a link. */
    private fun didl(url: String, mimeType: String, title: String, sizeBytes: Long?): String = buildString {
        append("<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\" ")
        append("xmlns:dc=\"http://purl.org/dc/elements/1.1/\" ")
        append("xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\">")
        append("<item id=\"0\" parentID=\"-1\" restricted=\"1\">")
        append("<dc:title>").append(DlnaSoap.escape(title)).append("</dc:title>")
        append("<upnp:class>object.item.videoItem</upnp:class>")
        append("<res protocolInfo=\"http-get:*:").append(mimeType).append(":*\"")
        sizeBytes?.takeIf { it > 0L }?.let { append(" size=\"").append(it).append('"') }
        append(">")
        append(DlnaSoap.escape(url))
        append("</res></item></DIDL-Lite>")
    }
}

/** What the TV says about the stream it is playing. */
data class DlnaPosition(
    val positionMs: Long?,
    val durationMs: Long?,
)

/** A set that states no volume floor is taken to keep one, which is the common case. */
private const val DEFAULT_VOLUME_FLOOR = 1

/** The RenderingControl description is a few kilobytes; nothing here should read more. */
private const val SCPD_BYTES = 256L * 1024L

private val STATE_VARIABLE = Regex("<stateVariable[^>]*>(.*?)</stateVariable>", RegexOption.DOT_MATCHES_ALL)
private val MINIMUM = Regex("<minimum>\\s*(-?\\d+)\\s*</minimum>")
private val MAXIMUM = Regex("<maximum>\\s*(-?\\d+)\\s*</maximum>")

/**
 * What a set is doing, as one small set of words.
 *
 * The transport state arrives as a UPnP string, and the strings are not the ones this app reasoned
 * about: a paused set answers PAUSED_PLAYBACK, not PAUSED. Comparing the raw string to "PAUSED" was
 * therefore never true, so a cast paused from the television's own remote was read as a set that had
 * stopped producing - and twenty seconds later the recovery put it back on the source link at 100%
 * and it played on by itself. One place maps the answer, and everything else asks this.
 */
enum class DlnaTransport {
    PLAYING,
    PAUSED,
    STOPPED,
    NO_MEDIA,
    TRANSITIONING,

    /** An answer this app does not know. It is an answer: the set is there. */
    UNKNOWN,
    ;

    companion object {
        /** Null only when the set did not answer at all. */
        fun of(raw: String?): DlnaTransport? = when (raw?.trim()?.uppercase()) {
            null -> null
            "PLAYING" -> PLAYING
            // Both paused states a renderer can report. PAUSED on its own is not in the spec, but a set
            // that sends it means the same thing and was the only one this app used to know.
            "PAUSED_PLAYBACK", "PAUSED_RECORDING", "PAUSED" -> PAUSED
            "STOPPED" -> STOPPED
            "NO_MEDIA_PRESENT" -> NO_MEDIA
            "TRANSITIONING" -> TRANSITIONING
            else -> UNKNOWN
        }
    }
}
