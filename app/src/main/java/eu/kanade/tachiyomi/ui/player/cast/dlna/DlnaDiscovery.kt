package eu.kanade.tachiyomi.ui.player.cast.dlna

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.StringReader
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.URL
import java.util.concurrent.TimeUnit

/**
 * Finds the TVs on the local network that can be cast to.
 *
 * A DLNA renderer answers an SSDP search on the multicast address with the address of a description
 * file. That file names the two services a cast uses and where to call them, so a device that has no
 * AVTransport service is not a TV that can be sent an episode and is dropped.
 */
object DlnaDiscovery {

    private const val SSDP_HOST = "239.255.255.250"
    private const val SSDP_PORT = 1900
    private const val MX_SECONDS = 2
    private const val SOCKET_TIMEOUT_MS = 400
    /**
     * How many receives may fail before the window is given up.
     *
     * Each failure is one socket timeout, so eight of them ended the listen after about 3.2s of a
     * 3.5s window - a set that answered late was never heard. The window is the bound that matters.
     */
    private const val MAX_RECEIVE_FAILURES = 16

    /** When the search is sent a second time: a lost packet must not cost the whole picker. */
    private const val RESEND_AFTER_MS = 700L

    /** What a device is called when its description names neither a name nor a model. */
    private const val UNNAMED_DEVICE = "TV"

    /**
     * How long the whole describing phase may take. It used to be a count of thirty, which cut
     * whichever devices happened to answer last rather than the slow ones; a time bound cuts the
     * ones that are not answering, which is the thing worth cutting.
     */
    private const val DESCRIBE_BUDGET_MS = 6_000L
    private const val DESCRIPTION_BYTES = 512L * 1024L

    private val RENDERER_TARGETS = listOf(
        "urn:schemas-upnp-org:device:MediaRenderer:1",
        "urn:schemas-upnp-org:service:AVTransport:1",
    )

    /**
     * Its own client, with short timeouts: the app's general client waits thirty seconds for a
     * connect and two minutes for a call, and a device that answers the search and then serves no
     * description would hold the sheet open for that long, one device at a time.
     */
    private val describeClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(3, TimeUnit.SECONDS)
        .callTimeout(4, TimeUnit.SECONDS)
        .build()

    suspend fun discover(client: OkHttpClient, timeoutMs: Long = 3_500L): List<DlnaDevice> =
        withContext(Dispatchers.IO) {
            // One window, both searches. The general one was asked only when the first came back
            // empty, so a network with one set that answers MediaRenderer:1 and one that does not
            // listed only the first. Asking for everything at once costs no extra time.
            val locations = search(RENDERER_TARGETS + "ssdp:all", timeoutMs)
            val deadline = System.currentTimeMillis() + DESCRIBE_BUDGET_MS
            // The descriptions are fetched side by side, not one after another: a device that
            // answers the search and then serves no description cost its full four second call
            // timeout, and the old loop then broke on the budget - so one slow set, or two, and
            // every television after them was never described and never appeared in the picker.
            val described = locations.map { location ->
                async {
                    // Dismissing the sheet cancels this, and it stops here rather than finishing the
                    // list first: runCatching stops an exception, not a wait.
                    currentCoroutineContext().ensureActive()
                    if (System.currentTimeMillis() > deadline) return@async null
                    runCatching { describe(describeClient, location) }.getOrNull()
                }
            }.awaitAll().filterNotNull()
            described.distinctBy { it.udn }.sortedBy { it.friendlyName.lowercase() }
        }

    /** The description addresses that answered [targets], in the order they arrived. */
    private fun search(targets: List<String>, timeoutMs: Long): List<String> {
        val locations = LinkedHashSet<String>()
        DatagramSocket().use { socket ->
            socket.soTimeout = SOCKET_TIMEOUT_MS
            val address = InetAddress.getByName(SSDP_HOST)
            fun sendAll() {
                targets.forEach { target ->
                    val message = buildString {
                        append("M-SEARCH * HTTP/1.1\r\n")
                        append("HOST: ").append(SSDP_HOST).append(':').append(SSDP_PORT).append("\r\n")
                        append("MAN: \"ssdp:discover\"\r\n")
                        append("MX: ").append(MX_SECONDS).append("\r\n")
                        append("ST: ").append(target).append("\r\n")
                        append("\r\n")
                    }.toByteArray()
                    runCatching { socket.send(DatagramPacket(message, message.size, address, SSDP_PORT)) }
                }
            }
            sendAll()
            var resendAt = System.currentTimeMillis() + RESEND_AFTER_MS
            val deadline = System.currentTimeMillis() + timeoutMs
            val buffer = ByteArray(4_096)
            var failures = 0
            while (System.currentTimeMillis() < deadline) {
                // Sent once more inside the same window: one lost packet, or a set that was busy when
                // the first search went out, used to mean an empty picker and a rescan.
                if (System.currentTimeMillis() >= resendAt) {
                    resendAt = Long.MAX_VALUE
                    sendAll()
                }
                val packet = DatagramPacket(buffer, buffer.size)
                val received = runCatching {
                    socket.receive(packet)
                    true
                }.getOrDefault(false)
                if (!received) {
                    // A receive that throws at once, rather than timing out, used to spin this loop
                    // at full CPU for the whole window.
                    failures += 1
                    if (failures >= MAX_RECEIVE_FAILURES) break
                    continue
                }
                failures = 0
                val text = String(packet.data, 0, packet.length)
                headerOf(text, "location")?.let { locations.add(it) }
            }
        }
        return locations.toList()
    }

    private fun headerOf(message: String, name: String): String? = message.lineSequence()
        .firstOrNull { it.substringBefore(':').trim().equals(name, ignoreCase = true) }
        ?.substringAfter(':')
        ?.trim()
        ?.takeIf { it.isNotEmpty() }

    /** Reads one description and turns it into a device, or null when it is not a renderer. */
    private fun describe(client: OkHttpClient, location: String): DlnaDevice? {
        val xml = client.newCall(Request.Builder().url(location).build()).execute().use { response ->
            if (!response.isSuccessful) return null
            response.peekBody(DESCRIPTION_BYTES).string()
        }
        if (xml.isBlank()) return null

        val parser = XmlPullParserFactory.newInstance().newPullParser()
        parser.setInput(StringReader(xml))
        var event = parser.eventType
        var current: String? = null
        var friendlyName: String? = null
        var modelName: String? = null
        var udn: String? = null
        var urlBase: String? = null
        var serviceType: String? = null
        var controlUrl: String? = null
        var scpdUrl: String? = null
        val services = mutableListOf<Triple<String, String, String?>>()

        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> current = parser.name
                XmlPullParser.TEXT -> {
                    val text = parser.text?.trim().orEmpty()
                    if (text.isNotEmpty()) {
                        when (current) {
                            "friendlyName" -> if (friendlyName == null) friendlyName = text
                            "modelName" -> if (modelName == null) modelName = text
                            "UDN" -> if (udn == null) udn = text
                            "URLBase" -> if (urlBase == null) urlBase = text
                            "serviceType" -> serviceType = text
                            "controlURL" -> controlUrl = text
                            "SCPDURL" -> scpdUrl = text
                        }
                    }
                }
                XmlPullParser.END_TAG -> {
                    if (parser.name == "service") {
                        val type = serviceType
                        val control = controlUrl
                        if (type != null && control != null) services.add(Triple(type, control, scpdUrl))
                        serviceType = null
                        controlUrl = null
                        scpdUrl = null
                    }
                    current = null
                }
            }
            event = parser.next()
        }

        val avTransport = services.firstOrNull { it.first.contains(":service:AVTransport:") } ?: return null
        val renderingControl = services.firstOrNull { it.first.contains(":service:RenderingControl:") }
        return DlnaDevice(
            udn = udn ?: location,
            // The parse only carries the first friendlyName in the document, which is the root
            // device's: an embedded renderer is listed under its parent's name, and getting its own
            // would need a second request per device inside a six-second budget. So the name is the
            // root's, the model when the document names nothing, and a word a person recognises
            // rather than a URL when there is nothing at all.
            friendlyName = friendlyName?.takeIf { it.isNotBlank() }
                ?: modelName?.takeIf { it.isNotBlank() }
                ?: UNNAMED_DEVICE,
            modelName = modelName,
            location = location,
            // A set that publishes a URLBase has its control URLs relative to that, not to the
            // description's own address: resolving against the location sent every control call to
            // the wrong place.
            avTransportControlUrl = absolute(urlBase ?: location, avTransport.second) ?: return null,
            renderingControlControlUrl = renderingControl?.let { absolute(urlBase ?: location, it.second) },
            renderingControlScpdUrl = renderingControl
                ?.third
                ?.let { absolute(urlBase ?: location, it) },
        )
    }

    /** Control URLs are often relative to the description's own address. */
    private fun absolute(location: String, controlUrl: String): String? = runCatching {
        URL(URL(location), controlUrl).toString()
    }.getOrNull()
}
