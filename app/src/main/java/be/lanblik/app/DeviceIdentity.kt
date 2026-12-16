package be.lanblik.app

import org.json.JSONObject
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.helpers.DefaultHandler
import java.io.StringReader
import java.net.URL
import javax.xml.parsers.SAXParserFactory

/** Optional identity metadata advertised by a device on the local network. */
data class DeviceIdentity(
    val manufacturer: String = "",
    val model: String = "",
    val modelNumber: String = "",
    val serial: String = "",
    val firmware: String = "",
    val presentationUrl: String = ""
) {
    val isEmpty: Boolean
        get() = manufacturer.isEmpty() && model.isEmpty() && modelNumber.isEmpty() &&
            serial.isEmpty() && firmware.isEmpty() && presentationUrl.isEmpty()

    /** Keeps values already present and fills only empty fields from [other]. */
    fun fillMissing(other: DeviceIdentity): DeviceIdentity = DeviceIdentity(
        manufacturer = manufacturer.ifEmpty { other.manufacturer },
        model = model.ifEmpty { other.model },
        modelNumber = modelNumber.ifEmpty { other.modelNumber },
        serial = serial.ifEmpty { other.serial },
        firmware = firmware.ifEmpty { other.firmware },
        presentationUrl = presentationUrl.ifEmpty { other.presentationUrl }
    )

    fun clean(): DeviceIdentity = DeviceIdentity(
        manufacturer = sanitize(manufacturer),
        model = sanitize(model),
        modelNumber = sanitize(modelNumber),
        serial = sanitize(serial),
        firmware = sanitize(firmware),
        presentationUrl = cleanUrl(presentationUrl)
    )

    fun writeTo(target: JSONObject, onlyMissing: Boolean) {
        val values = linkedMapOf(
            "manufacturer" to manufacturer,
            "model" to model,
            "modelNumber" to modelNumber,
            "serial" to serial,
            "firmware" to firmware,
            "presentationUrl" to presentationUrl
        )
        for ((key, value) in values) {
            if (value.isEmpty()) continue
            if (!onlyMissing || target.optString(key).isEmpty()) target.put(key, value)
        }
    }

    companion object {
        val KEYS = listOf(
            "manufacturer",
            "model",
            "modelNumber",
            "serial",
            "firmware",
            "presentationUrl"
        )

        private const val MAX_TEXT = 120
        private const val MAX_URL = 300
        private val WHITESPACE = Regex("\\s+")

        fun sanitize(value: String?, max: Int = MAX_TEXT): String {
            val text = value.orEmpty().map { if (it.isISOControl()) ' ' else it }.joinToString("")
            return text.replace(WHITESPACE, " ").trim().take(max)
        }

        fun cleanUrl(value: String?, base: String = ""): String {
            val raw = value.orEmpty().trim()
            if (raw.isEmpty() || raw.length > MAX_URL * 2) return ""
            if (raw.any { it.isWhitespace() || it.isISOControl() }) return ""
            if (raw.startsWith("//")) return ""
            val resolved = when {
                raw.contains("://") -> raw
                base.isNotEmpty() -> runCatching { URL(URL(base), raw).toExternalForm() }.getOrDefault("")
                else -> return ""
            }
            val url = runCatching { URL(resolved) }.getOrNull() ?: return ""
            val scheme = url.protocol.lowercase()
            if (scheme != "http" && scheme != "https") return ""
            if (url.host.isNullOrEmpty() || url.userInfo != null) return ""
            val clean = url.toExternalForm()
            if (clean.length > MAX_URL || clean.any { it.isISOControl() || it.isWhitespace() }) return ""
            return clean
        }

        fun fromJson(json: JSONObject?): DeviceIdentity {
            if (json == null) return DeviceIdentity()
            fun text(key: String): String =
                if (!json.has(key) || json.isNull(key)) "" else json.optString(key)
            return DeviceIdentity(
                manufacturer = sanitize(text("manufacturer")),
                model = sanitize(text("model")),
                modelNumber = sanitize(text("modelNumber")),
                serial = sanitize(text("serial")),
                firmware = sanitize(text("firmware")),
                presentationUrl = cleanUrl(text("presentationUrl"))
            )
        }

        fun fromAnnouncement(item: Announcement): DeviceIdentity = DeviceIdentity(
            manufacturer = item.manufacturer,
            model = item.model,
            modelNumber = item.modelNumber,
            serial = item.serial,
            firmware = item.firmware.ifEmpty { item.server },
            presentationUrl = item.presentationUrl
        ).clean()
    }
}

/** Parses common DNS-SD / mDNS TXT keys into optional device identity fields. */
object TxtMetadata {
    private const val MAX_BYTES = 512

    fun parse(attributes: Map<String, ByteArray>?): DeviceIdentity {
        if (attributes.isNullOrEmpty()) return DeviceIdentity()
        val values = HashMap<String, String>()
        for ((rawKey, rawValue) in attributes) {
            val key = rawKey.trim().lowercase()
            if (key.isEmpty()) continue
            val bytes = if (rawValue.size > MAX_BYTES) rawValue.copyOf(MAX_BYTES) else rawValue
            val text = runCatching { String(bytes, Charsets.UTF_8) }.getOrDefault("")
            val clean = DeviceIdentity.sanitize(text, MAX_BYTES)
            if (clean.isNotEmpty()) values[key] = clean
        }
        fun first(vararg keys: String): String = keys.firstNotNullOfOrNull { values[it] }.orEmpty()

        return DeviceIdentity(
            manufacturer = first("manufacturer", "mfg", "usb_mfg"),
            model = first("model", "md", "usb_mdl", "ty"),
            modelNumber = first("modelnumber", "model_number", "mn"),
            serial = first("serialnumber", "serial_number", "serial", "sn", "deviceid"),
            firmware = first("firmware", "fw", "srcvers", "version", "osvers"),
            presentationUrl = DeviceIdentity.cleanUrl(first("presentationurl", "presentation_url"))
        ).clean()
    }
}

/** Parses the first UPnP device description from bounded XML text. */
object UpnpDescription {
    private const val MAX_XML = 128 * 1024
    private const val MAX_FIELD_CHARS = 1024

    fun parse(xml: String?, baseUrl: String = ""): DeviceIdentity {
        val text = xml.orEmpty()
        if (text.isBlank() || text.length > MAX_XML) return DeviceIdentity()
        if (text.contains("<!DOCTYPE", ignoreCase = true) ||
            text.contains("<!ENTITY", ignoreCase = true)
        ) {
            return DeviceIdentity()
        }

        val fields = LinkedHashMap<String, String>()
        val handler = object : DefaultHandler() {
            private var depth = 0
            private var deviceDepth = -1
            private var activeField: String? = null
            private val buffer = StringBuilder()

            override fun startElement(
                uri: String?,
                localName: String?,
                qName: String?,
                attributes: Attributes?
            ) {
                depth++
                val tag = (localName?.takeIf { it.isNotEmpty() } ?: qName.orEmpty())
                    .substringAfter(':')
                    .lowercase()
                if (tag == "device" && deviceDepth == -1) {
                    deviceDepth = depth
                    return
                }
                if (deviceDepth > 0 && depth == deviceDepth + 1) {
                    val field = fieldName(tag)
                    if (field != null && !fields.containsKey(field)) {
                        activeField = field
                        buffer.setLength(0)
                    }
                }
            }

            override fun characters(ch: CharArray, start: Int, length: Int) {
                if (activeField == null) return
                val room = MAX_FIELD_CHARS - buffer.length
                if (room > 0) buffer.append(ch, start, minOf(length, room))
            }

            override fun endElement(uri: String?, localName: String?, qName: String?) {
                if (deviceDepth > 0 && depth == deviceDepth + 1 && activeField != null) {
                    val raw = buffer.toString()
                    val value = if (activeField == "presentationUrl") {
                        DeviceIdentity.sanitize(raw, MAX_FIELD_CHARS)
                    } else {
                        DeviceIdentity.sanitize(raw)
                    }
                    if (value.isNotEmpty()) fields[activeField!!] = value
                    activeField = null
                    buffer.setLength(0)
                }
                if (deviceDepth > 0 && depth == deviceDepth) deviceDepth = -2
                depth--
            }
        }

        val parsed = runCatching {
            val factory = SAXParserFactory.newInstance()
            runCatching { factory.isNamespaceAware = true }
            runCatching { factory.setFeature("http://xml.org/sax/features/external-general-entities", false) }
            runCatching { factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
            runCatching { factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false) }
            val parser = factory.newSAXParser()
            parser.parse(InputSource(StringReader(text)), handler)
        }.isSuccess
        if (!parsed) return DeviceIdentity()

        val firmware = fields["firmwareVersion"].orEmpty().ifEmpty { fields["softwareVersion"].orEmpty() }
        return DeviceIdentity(
            manufacturer = fields["manufacturer"].orEmpty(),
            model = fields["model"].orEmpty(),
            modelNumber = fields["modelNumber"].orEmpty(),
            serial = fields["serial"].orEmpty(),
            firmware = firmware,
            presentationUrl = DeviceIdentity.cleanUrl(fields["presentationUrl"].orEmpty(), baseUrl)
        ).clean()
    }

    private fun fieldName(tag: String): String? = when (tag) {
        "manufacturer" -> "manufacturer"
        "modelname" -> "model"
        "modelnumber" -> "modelNumber"
        "serialnumber" -> "serial"
        "firmwareversion" -> "firmwareVersion"
        "softwareversion" -> "softwareVersion"
        "presentationurl" -> "presentationUrl"
        else -> null
    }
}
