package be.lanblik.app

import org.json.JSONObject

/** One saved previous profile body. */
data class BackupRow(val profileId: String, val body: String, val savedAt: Long)

/** Result of preparing an atomic restore. */
data class RestorePlan(
    val restored: JSONObject,
    val restoredBody: String,
    val backupOfCurrent: String?
)

/** Pure backup and restore policy, separated from SQLite access. */
object ProfileBackups {
    fun shouldStorePrevious(existingBody: String?, newBody: String): Boolean =
        !existingBody.isNullOrEmpty() && existingBody != newBody

    fun decodeBackup(profileId: String, body: String?, savedAt: Long): BackupRow? {
        if (profileId.isBlank() || savedAt <= 0L) return null
        val check = ProfileSafety.parse(body)
        val profile = check.profile ?: return null
        if (profile.optString("id") != profileId) return null
        return BackupRow(profileId, body.orEmpty(), savedAt)
    }

    fun restorePlan(profileId: String, currentBody: String?, backupBody: String?): RestorePlan? {
        val backup = ProfileSafety.parse(backupBody)
        val restored = backup.profile ?: return null
        if (restored.optString("id") != profileId) return null
        val current = ProfileSafety.parse(currentBody)
        val currentValid = current.profile != null && current.profile.optString("id") == profileId
        return RestorePlan(
            restored = restored,
            restoredBody = restored.toString(),
            backupOfCurrent = if (currentValid) currentBody else null
        )
    }
}
