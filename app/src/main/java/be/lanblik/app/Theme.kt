package be.lanblik.app

/** Colors resolved from the system light/dark mode, plus contrast math used by tests. */
data class ThemePalette(
    val background: Int,
    val surface: Int,
    val cardTint: Int,
    val chrome: Int,
    val onChrome: Int,
    val text: Int,
    val muted: Int,
    val outline: Int,
    val green: Int,
    val lime: Int,
    val onAccent: Int,
    val warning: Int,
    val navIdle: Int,
    val seenBadge: Int,
    val seenText: Int,
    val returnedBadge: Int,
    val returnedText: Int,
    val absentBadge: Int,
    val absentText: Int,
    val limeSecondaryText: Int,
    val ripple: Int,
    val rippleOnAccent: Int,
    val chromeInactiveRipple: Int
) {
    companion object {
        val LIGHT = ThemePalette(
            background = 0xFFF3F7F5.toInt(),
            surface = 0xFFFFFFFF.toInt(),
            cardTint = 0xFFF7FAF9.toInt(),
            chrome = 0xFF10242E.toInt(),
            onChrome = 0xFFFFFFFF.toInt(),
            text = 0xFF10242E.toInt(),
            muted = 0xFF607870.toInt(),
            outline = 0xFFD8E1DF.toInt(),
            green = 0xFF00695D.toInt(),
            lime = 0xFFACF583.toInt(),
            onAccent = 0xFF10242E.toInt(),
            warning = 0xFF8A5A1C.toInt(),
            navIdle = 0xFFB7CFC6.toInt(),
            seenBadge = 0xFFE1F5EE.toInt(),
            seenText = 0xFF00695D.toInt(),
            returnedBadge = 0xFFFFEEC4.toInt(),
            returnedText = 0xFF785400.toInt(),
            absentBadge = 0xFFEBF1EE.toInt(),
            absentText = 0xFF647870.toInt(),
            limeSecondaryText = 0xFF00695D.toInt(),
            ripple = 0x1E10242E,
            rippleOnAccent = 0x1E10242E,
            chromeInactiveRipple = 0x28FFFFFF
        )

        val DARK = ThemePalette(
            background = 0xFF0E1B21.toInt(),
            surface = 0xFF16282F.toInt(),
            cardTint = 0xFF1B3038.toInt(),
            chrome = 0xFF16282F.toInt(),
            onChrome = 0xFFEDF4F0.toInt(),
            text = 0xFFEDF4F0.toInt(),
            muted = 0xFFB9CFC6.toInt(),
            outline = 0xFF2A4048.toInt(),
            green = 0xFF7FD7C4.toInt(),
            lime = 0xFFACF583.toInt(),
            onAccent = 0xFF10242E.toInt(),
            warning = 0xFFFFD97A.toInt(),
            navIdle = 0xFFB9CFC6.toInt(),
            seenBadge = 0xFF0E3A32.toInt(),
            seenText = 0xFF8FE3CF.toInt(),
            returnedBadge = 0xFF4A3600.toInt(),
            returnedText = 0xFFFFD97A.toInt(),
            absentBadge = 0xFF24373D.toInt(),
            absentText = 0xFFC4D4CC.toInt(),
            limeSecondaryText = 0xFF10242E.toInt(),
            ripple = 0x24EDF4F0,
            rippleOnAccent = 0x1E10242E,
            chromeInactiveRipple = 0x24EDF4F0
        )

        fun forNight(night: Boolean): ThemePalette = if (night) DARK else LIGHT
    }
}

object ThemeContrast {
    const val UI_MODE_NIGHT_MASK = 0x30
    const val UI_MODE_NIGHT_YES = 0x20

    fun isNightMode(uiMode: Int): Boolean = (uiMode and UI_MODE_NIGHT_MASK) == UI_MODE_NIGHT_YES

    fun relativeLuminance(color: Int): Double {
        val red = channel((color shr 16) and 0xFF)
        val green = channel((color shr 8) and 0xFF)
        val blue = channel(color and 0xFF)
        return 0.2126 * red + 0.7152 * green + 0.0722 * blue
    }

    fun contrastRatio(foreground: Int, background: Int): Double {
        val a = relativeLuminance(foreground)
        val b = relativeLuminance(background)
        return (maxOf(a, b) + 0.05) / (minOf(a, b) + 0.05)
    }

    fun meetsBodyText(foreground: Int, background: Int): Boolean =
        contrastRatio(foreground, background) >= 4.5

    private fun channel(value: Int): Double {
        val normalized = value / 255.0
        return if (normalized <= 0.03928) normalized / 12.92
        else Math.pow((normalized + 0.055) / 1.055, 2.4)
    }
}
