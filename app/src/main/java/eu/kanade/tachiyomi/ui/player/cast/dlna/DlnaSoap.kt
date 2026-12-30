package eu.kanade.tachiyomi.ui.player.cast.dlna

import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.StringReader
import java.util.Locale

/**
 * The messages a DLNA renderer understands, and the answers it gives back.
 *
 * Every action is the same shape: an envelope naming the service and the action with its arguments,
 * posted to the service's control URL. The answer is another envelope holding the action's outputs
 * as plain elements, which [valuesOf] reads by name.
 */
object DlnaSoap {

    const val AV_TRANSPORT = "urn:schemas-upnp-org:service:AVTransport:1"
    const val RENDERING_CONTROL = "urn:schemas-upnp-org:service:RenderingControl:1"

    fun envelope(service: String, action: String, arguments: String): String = buildString {
        append("<?xml version=\"1.0\" encoding=\"utf-8\"?>")
        append("<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" ")
        append("s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">")
        append("<s:Body>")
        append("<u:").append(action).append(" xmlns:u=\"").append(service).append("\">")
        append(arguments)
        append("</u:").append(action).append(">")
        append("</s:Body></s:Envelope>")
    }

    /** Escapes text so it can sit inside an element, and inside an argument that holds XML. */
    fun escape(text: String): String = text
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&apos;")

    /** The first value of each requested element in an answer, by element name. */
    fun valuesOf(xml: String, names: Set<String>): Map<String, String> = runCatching {
        readValues(xml, names)
    }.getOrDefault(emptyMap())

    private fun readValues(xml: String, names: Set<String>): Map<String, String> {
        val values = mutableMapOf<String, String>()
        val parser = XmlPullParserFactory.newInstance().newPullParser()
        parser.setInput(StringReader(xml))
        var event = parser.eventType
        var current: String? = null
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> current = parser.name
                XmlPullParser.TEXT -> {
                    val name = current
                    if (name != null && name in names && values[name].isNullOrEmpty()) {
                        values[name] = parser.text.orEmpty().trim()
                    }
                }
                XmlPullParser.END_TAG -> current = null
            }
            event = parser.next()
        }
        return values
    }

    /** True when the answer is an error rather than the action's outputs. */
    fun isFault(xml: String): Boolean = xml.contains(":Fault") || xml.contains("UPnPError")

    /**
     * What the set said when it refused, as its own error code and description.
     *
     * A fault used to look exactly like a set that did not answer, so every refusal reached the
     * screen as the same sentence. The set's own words are what say why it would not take it.
     */
    fun faultOf(xml: String): String? {
        if (!isFault(xml)) return null
        val values = valuesOf(xml, setOf("errorCode", "errorDescription"))
        val code = values["errorCode"]?.trim().orEmpty()
        val description = values["errorDescription"]?.trim().orEmpty()
        return when {
            code.isNotEmpty() && description.isNotEmpty() -> "$code $description"
            code.isNotEmpty() -> code
            description.isNotEmpty() -> description
            else -> null
        }
    }

    /** `01:02:03`, the form every renderer takes. */
    fun formatTime(positionMs: Long): String {
        val total = (positionMs / 1000L).coerceAtLeast(0L)
        val hours = total / 3600L
        val minutes = (total % 3600L) / 60L
        val seconds = total % 60L
        // Locale.ROOT, not the default locale: %d in the default locale writes the locale's own
        // digits, and an Arabic-locale phone sent «٠١:٠٢:٠٣» to the set, which no renderer can
        // parse, so every seek was refused and the bar snapped back.
        return String.format(Locale.ROOT, "%02d:%02d:%02d", hours, minutes, seconds)
    }

    /** A time from a renderer; null when it says it does not know or does not support one. */
    fun parseTime(value: String?): Long? {
        val text = value?.trim().orEmpty()
        if (text.isEmpty() || text.equals("NOT_IMPLEMENTED", ignoreCase = true)) return null
        val parts = text.split(':')
        if (parts.size < 3) return null
        val hours = parts[parts.size - 3].toDoubleOrNull() ?: return null
        val minutes = parts[parts.size - 2].toDoubleOrNull() ?: return null
        val seconds = parts[parts.size - 1].toDoubleOrNull() ?: return null
        return ((hours * 3600.0) + (minutes * 60.0) + seconds).times(1000.0).toLong()
    }
}
