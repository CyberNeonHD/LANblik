package be.lanblik.app

import org.json.JSONArray
import org.json.JSONObject

enum class BackupError {
    TOO_LARGE,
    MALFORMED,
    UNKNOWN_SCHEMA,
    EMPTY
}

sealed class BackupParse {
    data class Success(
        val profiles: List<JSONObject>,
        val exportedAt: Long,
        val appVersion: String
    ) : BackupParse()

    data class Failure(val error: BackupError, val message: String) : BackupParse()
}

/** Versioned JSON backup envelope and inventory CSV export. */
object BackupFormat {
    const val SCHEMA = 1
    const val MAX_BYTES = 10 * 1024 * 1024
    const val MIME_JSON = "application/json"
    const val MIME_CSV = "text/csv"

    fun serialize(profiles: List<JSONObject>, exportedAt: Long, appVersion: String): String {
        val array = JSONArray()
        for (profile in profiles) array.put(JSONObject(profile.toString()))
        return JSONObject()
            .put("schema", SCHEMA)
            .put("exportedAt", exportedAt)
            .put("appVersion", appVersion)
            .put("profiles", array)
            .toString(2)
    }

    fun parse(raw: String?): BackupParse {
        if (raw == null) return BackupParse.Failure(BackupError.MALFORMED, "Not a valid LANblik backup.")
        if (raw.toByteArray(Charsets.UTF_8).size > MAX_BYTES) {
            return BackupParse.Failure(BackupError.TOO_LARGE, "Backup file is too large (limit 10 MB).")
        }
        return parseText(raw)
    }

    fun parse(bytes: ByteArray): BackupParse {
        if (bytes.size > MAX_BYTES) {
            return BackupParse.Failure(BackupError.TOO_LARGE, "Backup file is too large (limit 10 MB).")
        }
        val raw = try {
            String(bytes, Charsets.UTF_8)
        } catch (e: Exception) {
            return BackupParse.Failure(BackupError.MALFORMED, "Not a valid LANblik backup.")
        }
        return parseText(raw)
    }

    private fun parseText(raw: String): BackupParse {
        if (raw.isBlank()) return BackupParse.Failure(BackupError.MALFORMED, "Not a valid LANblik backup.")
        val root = try {
            JSONObject(raw)
        } catch (e: Exception) {
            return BackupParse.Failure(BackupError.MALFORMED, "Not a valid LANblik backup.")
        }
        val schemaValue = root.opt("schema")
        if (schemaValue !is Number || schemaValue.toDouble() != schemaValue.toInt().toDouble()) {
            return BackupParse.Failure(BackupError.MALFORMED, "Not a valid LANblik backup.")
        }
        if (schemaValue.toInt() != SCHEMA) {
            return BackupParse.Failure(
                BackupError.UNKNOWN_SCHEMA,
                "This backup needs a newer LANblik version."
            )
        }
        val array = root.optJSONArray("profiles")
            ?: return BackupParse.Failure(BackupError.MALFORMED, "Not a valid LANblik backup.")
        if (array.length() == 0) {
            return BackupParse.Failure(BackupError.EMPTY, "Backup contains no profiles.")
        }
        val profiles = mutableListOf<JSONObject>()
        for (position in 0 until array.length()) {
            val item = array.optJSONObject(position)
                ?: return BackupParse.Failure(BackupError.MALFORMED, "Not a valid LANblik backup.")
            val normalized = ProfileSafety.normalize(item).profile
                ?: return BackupParse.Failure(BackupError.MALFORMED, "Not a valid LANblik backup.")
            profiles += normalized
        }
        return BackupParse.Success(
            profiles = profiles,
            exportedAt = root.optLong("exportedAt", 0L),
            appVersion = root.optString("appVersion", "")
        )
    }
}

data class NameChange(val original: String, val imported: String, val collided: Boolean = true)

data class ImportPlan(
    val profiles: List<JSONObject>,
    val renamed: List<NameChange>,
    val regeneratedIds: Int
) {
    val profileCount: Int get() = profiles.size
    val deviceCount: Int get() = profiles.sumOf { it.optJSONObject("devices")?.length() ?: 0 }
    val scanCount: Int get() = profiles.sumOf { it.optJSONArray("scans")?.length() ?: 0 }
}

/** Plans a non-destructive import: unique names, non-colliding profile ids. */
object BackupImport {
    private const val MAX_NAME = 40

    fun plan(
        imported: List<JSONObject>,
        existing: List<JSONObject>,
        newProfileId: () -> String
    ): ImportPlan {
        val takenNames = existing.map { it.optString("name", "").trim() }
            .filter { it.isNotEmpty() }
            .toMutableList()
        val usedIds = existing.mapNotNull { it.optString("id", "").trim().takeIf { id -> id.isNotEmpty() } }
            .toMutableSet()
        val result = mutableListOf<JSONObject>()
        val renamed = mutableListOf<NameChange>()
        var regenerated = 0

        for (source in imported) {
            val originalName = source.optString("name", "").trim().ifEmpty { "Profile" }
            val collided = takenNames.any { it.equals(originalName.take(MAX_NAME), ignoreCase = true) }
            val importedName = uniqueName(originalName, takenNames)
            takenNames += importedName
            if (importedName != originalName) renamed += NameChange(originalName, importedName, collided)

            val originalId = source.optString("id", "").trim()
            val importedId = if (originalId.isEmpty() || originalId in usedIds) {
                var candidate = newProfileId()
                var attempts = 0
                while (candidate.isBlank() || candidate in usedIds) {
                    candidate = newProfileId()
                    attempts++
                    if (attempts > 1000) error("Could not allocate a profile id")
                }
                regenerated++
                candidate
            } else {
                originalId
            }
            usedIds += importedId
            val copy = JSONObject(source.toString())
                .put("id", importedId)
                .put("name", importedName)
            result += copy
        }
        return ImportPlan(result, renamed, regenerated)
    }

    fun uniqueName(original: String, taken: Collection<String>): String {
        val base = original.trim().ifEmpty { "Profile" }.take(MAX_NAME)
        if (taken.none { it.equals(base, ignoreCase = true) }) return base
        var counter = 1
        while (true) {
            val suffix = if (counter == 1) " (imported)" else " (imported $counter)"
            val candidate = base.take((MAX_NAME - suffix.length).coerceAtLeast(1)).trimEnd() + suffix
            if (taken.none { it.equals(candidate, ignoreCase = true) }) return candidate
            counter++
        }
    }
}

/** RFC 4180-safe CSV export of the latest scan in one profile. */
object InventoryCsv {
    val HEADER = listOf(
        "Name",
        "Type",
        "Status",
        "IP",
        "MAC",
        "Vendor",
        "Manufacturer",
        "Model",
        "Notes"
    )

    fun escape(value: String): String {
        val needsQuotes = value.any { it == ',' || it == '"' || it == '\n' || it == '\r' }
        if (!needsQuotes) return value
        return "\"" + value.replace("\"", "\"\"") + "\""
    }

    fun export(profile: JSONObject?): String {
        val out = StringBuilder()
        out.append(HEADER.joinToString(",") { escape(it) }).append("\r\n")
        if (profile == null) return out.toString()
        val scans = profile.optJSONArray("scans") ?: return out.toString()
        val latest = scans.optJSONObject(0) ?: return out.toString()
        val rows = latest.optJSONArray("rows") ?: return out.toString()
        val devices = profile.optJSONObject("devices") ?: JSONObject()
        val statuses = Inventory.compare(profile, 0, 1).associate { row ->
            row.data.optString("id", "") to row.status
        }

        for (position in 0 until rows.length()) {
            val row = rows.optJSONObject(position) ?: continue
            val id = row.optString("id", "")
            if (id.isEmpty()) continue
            val device = devices.optJSONObject(id) ?: JSONObject()
            val name = device.optString("label", "").ifEmpty { row.optString("name", "") }
            val kind = device.optString("icon", "").ifEmpty { row.optString("kind", "") }
            val status = statuses[id] ?: "Seen"
            val mac = device.optString("mac", "")
            val vendor = device.optString("vendor", "").ifEmpty { Vendor.vendorOf(mac).orEmpty() }
            val identity = DeviceIdentity.fromJson(device).fillMissing(DeviceIdentity.fromJson(row))
            val columns = listOf(
                name,
                kind,
                status,
                row.optString("ip", ""),
                mac,
                vendor,
                identity.manufacturer,
                identity.model,
                device.optString("note", "")
            )
            out.append(columns.joinToString(",") { escape(it) }).append("\r\n")
        }
        return out.toString()
    }
}
