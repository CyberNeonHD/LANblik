package be.lanblik.app

import java.security.MessageDigest

/** Signing-certificate comparison result shown in the About this build panel. */
enum class SigningStatus(val label: String) {
    VERIFIED("Verified match"),
    MISMATCH("Different signature"),
    UNCONFIGURED("Expected signature not set"),
    UNAVAILABLE("Signature unavailable")
}

/** Values and status rendered by the About this build panel. */
data class AboutBuildInfo(
    val versionName: String,
    val versionCode: String,
    val commit: String,
    val timestamp: String,
    val installedSignature: String,
    val expectedSignature: String,
    val status: SigningStatus
) {
    val makerCredit: String get() = BuildInfo.MAKER_CREDIT
}

/**
 * Pure helpers for build metadata, certificate fingerprints and update identity.
 * Runtime package/signing reads happen in the Activity; nothing here touches
 * the network or needs Android framework classes.
 */
object BuildInfo {
    const val ENTRY_TITLE = "About this build"
    const val UNAVAILABLE = "Unavailable"
    const val NOT_CONFIGURED = "Not configured"
    const val MAKER_NAME = "Kobibyte"
    const val MAKER_CREDIT = "Made by $MAKER_NAME"
    const val MAKER_CREDIT_DESCRIPTION = "LANblik is made by $MAKER_NAME"

    const val UPDATE_IDENTITY_EXPLANATION =
        "Android treats a different signature as a different app identity: updates must use " +
            "the same signature or be reinstalled. This build makes no network or auto-update calls."

    const val SIGNING_CAVEAT =
        "A matching fingerprint proves this APK matches the expected signing certificate; " +
            "it does not prove authenticity. Shared development or debug keys do not prove official provenance."

    private const val HEX = "0123456789ABCDEF"

    /** SHA-256 of certificate bytes in uppercase colon-separated form. */
    fun certificateFingerprint(certificate: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(certificate)
        return digest.joinToString(":") { byte ->
            val value = byte.toInt() and 0xFF
            "${HEX[(value shr 4) and 0xF]}${HEX[value and 0xF]}"
        }
    }

    /**
     * Normalizes a SHA-256 fingerprint to uppercase colon-separated bytes.
     * Returns an empty string for blank, malformed or non-SHA-256 input.
     */
    fun normalizeFingerprint(raw: String?): String {
        val clean = raw.orEmpty().trim()
        if (clean.isEmpty()) return ""
        val hex = clean.filterNot { it.isWhitespace() || it == ':' || it == '-' }.uppercase()
        if (hex.length != 64 || hex.any { it !in '0'..'9' && it !in 'A'..'F' }) return ""
        return hex.chunked(2).joinToString(":")
    }

    fun signingStatus(installed: String?, expected: String?): SigningStatus {
        val expectedFingerprint = normalizeFingerprint(expected)
        val installedFingerprint = normalizeFingerprint(installed)
        return when {
            expectedFingerprint.isEmpty() -> SigningStatus.UNCONFIGURED
            installedFingerprint.isEmpty() -> SigningStatus.UNAVAILABLE
            installedFingerprint == expectedFingerprint -> SigningStatus.VERIFIED
            else -> SigningStatus.MISMATCH
        }
    }

    fun statusDescription(status: SigningStatus): String = when (status) {
        SigningStatus.VERIFIED -> "The installed APK matches the expected signing certificate."
        SigningStatus.MISMATCH ->
            "The installed APK was signed with a different certificate than this build expected. " +
                "Updates signed with a different key need a reinstall or the matching build."
        SigningStatus.UNCONFIGURED ->
            "No expected signing fingerprint was compiled into this build, so the signature could not be checked."
        SigningStatus.UNAVAILABLE ->
            "The installed APK signing certificate could not be read on this device."
    }

    fun about(
        versionName: String?,
        versionCode: Long?,
        commit: String?,
        timestamp: String?,
        installedSignature: String?,
        expectedSignature: String?
    ): AboutBuildInfo = AboutBuildInfo(
        versionName = text(versionName),
        versionCode = versionCode?.toString() ?: UNAVAILABLE,
        commit = text(commit),
        timestamp = text(timestamp),
        installedSignature = normalizeFingerprint(installedSignature).ifEmpty { UNAVAILABLE },
        expectedSignature = normalizeFingerprint(expectedSignature).ifEmpty { NOT_CONFIGURED },
        status = signingStatus(installedSignature, expectedSignature)
    )

    fun entryDescription(versionName: String?): String {
        val version = versionName.orEmpty().trim()
        return if (version.isEmpty()) ENTRY_TITLE else "$ENTRY_TITLE, version $version"
    }

    private fun text(value: String?): String {
        val clean = value.orEmpty().trim()
        return if (clean.isEmpty()) UNAVAILABLE else clean
    }
}
