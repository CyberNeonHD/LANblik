package be.lanblik.app

data class OnboardingStep(val number: Int, val text: String)

object Onboarding {
    const val PREFS_NAME = "lanblik_ui"
    const val DISMISSED_KEY = "onboarding_dismissed"
    const val HEADING = "Getting started"

    val steps: List<OnboardingStep> = listOf(
        OnboardingStep(1, "LANblik stays on this device."),
        OnboardingStep(2, "Create or pick a profile for this Wi-Fi."),
        OnboardingStep(3, "Run your first scan.")
    )

    fun shouldShow(dismissed: Boolean): Boolean = !dismissed

    fun contentDescription(): String =
        "Getting started, ${steps.size} steps: " + steps.joinToString("; ") { "${it.number}. ${it.text}" }
}

enum class EmptyAction {
    CREATE_PROFILE,
    RUN_SCAN,
    CLEAR_SEARCH,
    OPEN_WIFI_SETTINGS,
    VIEW_ALL_DEVICES,
    GO_OVERVIEW,
    NONE
}

data class EmptyState(
    val icon: String,
    val title: String,
    val body: String,
    val actionLabel: String? = null,
    val action: EmptyAction = EmptyAction.NONE,
    val whyExplainer: List<String> = emptyList()
) {
    val hasAction: Boolean get() = actionLabel != null && action != EmptyAction.NONE
    val showWhyExplainer: Boolean get() = whyExplainer.isNotEmpty()
}

object EmptyStates {
    const val WHY_EXPLAINER_TITLE = "Why am I seeing nothing?"
    const val WHY_EXPLAINER_TEXT =
        "Guest Wi-Fi or client isolation hides devices · VPN routes traffic away · Router AP isolation enabled."

    val whyExplainer: List<String> = listOf(
        "Guest Wi-Fi or client isolation hides devices.",
        "A VPN can route traffic away from the local network.",
        "Router AP isolation blocks device-to-device traffic."
    )

    fun noProfile(): EmptyState = EmptyState(
        icon = "◇",
        title = "Create a profile to begin",
        body = "Profiles keep scans separate for each Wi-Fi network. Everything stays on this device.",
        actionLabel = "Create profile",
        action = EmptyAction.CREATE_PROFILE
    )

    fun noScans(): EmptyState = EmptyState(
        icon = "▦",
        title = "Run your first scan",
        body = "LANblik listens for devices on this Wi-Fi and saves each scan locally. Nothing leaves your phone.",
        actionLabel = "Run scan",
        action = EmptyAction.RUN_SCAN
    )

    fun wifiDisconnected(): EmptyState = EmptyState(
        icon = "⌁",
        title = "Wi-Fi disconnected",
        body = "Connect to your home network to scan and see signal details.",
        actionLabel = "Open Wi-Fi settings",
        action = EmptyAction.OPEN_WIFI_SETTINGS,
        whyExplainer = whyExplainer
    )

    fun noSearchResults(query: String): EmptyState = EmptyState(
        icon = "⌕",
        title = "No matches for '$query'",
        body = "Try a different device name or IP address, or clear the search.",
        actionLabel = "Clear search",
        action = EmptyAction.CLEAR_SEARCH
    )

    fun zeroDevices(): EmptyState = EmptyState(
        icon = "◇",
        title = "No devices found",
        body = "This scan did not see any devices on this Wi-Fi. That can happen on guest or isolated networks.",
        actionLabel = "Scan again",
        action = EmptyAction.RUN_SCAN,
        whyExplainer = whyExplainer
    )

    fun noWatchedDevices(): EmptyState = EmptyState(
        icon = "☆",
        title = "No watched devices yet",
        body = "Tap ☆ on a device to pin it here.",
        actionLabel = "View all devices",
        action = EmptyAction.VIEW_ALL_DEVICES
    )

    fun noFilterMatches(filter: String): EmptyState = EmptyState(
        icon = "◇",
        title = if (filter == "All") "No devices to show" else "No devices match this filter",
        body = "Try another filter or clear the search to see every device in this scan.",
        actionLabel = "View all devices",
        action = EmptyAction.VIEW_ALL_DEVICES
    )

    fun noHistory(): EmptyState = EmptyState(
        icon = "◷",
        title = "No saved scans",
        body = "Run a scan from Overview to start building history for this profile.",
        actionLabel = "Open Overview",
        action = EmptyAction.GO_OVERVIEW
    )

    fun overview(hasProfile: Boolean, hasScan: Boolean, wifiConnected: Boolean): EmptyState? = when {
        !hasProfile -> noProfile()
        !hasScan -> if (wifiConnected) noScans() else wifiDisconnected()
        else -> null
    }

    fun history(hasProfile: Boolean, scanCount: Int): EmptyState? = when {
        !hasProfile -> noProfile()
        scanCount == 0 -> noHistory()
        else -> null
    }

    fun devices(
        hasProfile: Boolean,
        hasScan: Boolean,
        totalDevices: Int,
        filter: String,
        query: String,
        matchingCount: Int,
        wifiConnected: Boolean
    ): EmptyState? = when {
        !hasProfile -> noProfile()
        !hasScan -> if (wifiConnected) noScans() else wifiDisconnected()
        totalDevices == 0 -> zeroDevices()
        query.isNotBlank() && matchingCount == 0 -> noSearchResults(query.trim())
        filter == "Watched" && matchingCount == 0 -> noWatchedDevices()
        matchingCount == 0 -> noFilterMatches(filter)
        else -> null
    }

    fun wifi(networkAvailable: Boolean): EmptyState? =
        if (networkAvailable) null else wifiDisconnected()
}
