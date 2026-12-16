package be.lanblik.app

import kotlin.math.abs

enum class SignalRating(val label: String) {
    EXCELLENT("Excellent"),
    GOOD("Good"),
    WEAK("Weak"),
    VERY_WEAK("Very weak"),
    UNAVAILABLE("Unavailable")
}

object SignalHealth {
    const val EXCELLENT_MIN = -55
    const val GOOD_MIN = -67
    const val WEAK_MIN = -80
    const val MIN_VALID = -126
    const val MAX_VALID = -1

    fun isValid(dbm: Int?): Boolean = dbm != null && dbm in MIN_VALID..MAX_VALID

    fun rating(dbm: Int?): SignalRating = when {
        !isValid(dbm) -> SignalRating.UNAVAILABLE
        dbm!! >= EXCELLENT_MIN -> SignalRating.EXCELLENT
        dbm >= GOOD_MIN -> SignalRating.GOOD
        dbm >= WEAK_MIN -> SignalRating.WEAK
        else -> SignalRating.VERY_WEAK
    }

    fun ratingLabel(dbm: Int?): String = rating(dbm).label

    fun format(dbm: Int?): String =
        if (isValid(dbm)) "$dbm dBm · ${ratingLabel(dbm)}" else "Unavailable"
}

enum class SignalTrend(val label: String) {
    RISING("rising"),
    STABLE("stable"),
    FALLING("falling"),
    UNKNOWN("unavailable")
}

data class SparkPoint(val x: Float, val y: Float)

data class SparklineData(
    val samples: List<Int?>,
    val validCount: Int,
    val points: List<SparkPoint?>,
    val segments: List<List<SparkPoint>>,
    val min: Int?,
    val max: Int?,
    val latest: Int?,
    val trend: SignalTrend,
    val summary: String
) {
    val hasEnough: Boolean get() = validCount >= 2

    companion object {
        const val TREND_STEP_DB = 3
        const val NOT_ENOUGH = "Scan twice to see trend."

        fun fromSignals(signalsNewestFirst: List<Int?>): SparklineData {
            val chronological = signalsNewestFirst.asReversed()
            val validValues = chronological.filter { SignalHealth.isValid(it) }.map { it!! }
            val validCount = validValues.size
            val min = validValues.minOrNull()
            val max = validValues.maxOrNull()
            val latest = validValues.lastOrNull()
            val trend = when {
                validCount < 2 || min == null || max == null || latest == null -> SignalTrend.UNKNOWN
                latest - validValues.first() >= TREND_STEP_DB -> SignalTrend.RISING
                validValues.first() - latest >= TREND_STEP_DB -> SignalTrend.FALLING
                else -> SignalTrend.STABLE
            }

            val points = chronological.mapIndexed { index, value ->
                if (!SignalHealth.isValid(value)) {
                    null
                } else {
                    val x = if (chronological.size <= 1) 0.5f else index.toFloat() / (chronological.size - 1)
                    val y = when {
                        min == null || max == null -> 0.5f
                        min == max -> 0.5f
                        else -> 1f - (value!! - min).toFloat() / (max - min).toFloat()
                    }
                    SparkPoint(x, y.coerceIn(0f, 1f))
                }
            }

            val segments = mutableListOf<List<SparkPoint>>()
            var current = mutableListOf<SparkPoint>()
            for (point in points) {
                if (point == null) {
                    if (current.isNotEmpty()) {
                        segments += current.toList()
                        current = mutableListOf()
                    }
                } else {
                    current += point
                }
            }
            if (current.isNotEmpty()) segments += current.toList()

            val summary = if (validCount >= 2 && latest != null) {
                "Signal trend, ${trend.label}, latest $latest dBm"
            } else {
                "Signal trend unavailable. $NOT_ENOUGH"
            }

            return SparklineData(
                samples = chronological,
                validCount = validCount,
                points = points,
                segments = segments,
                min = min,
                max = max,
                latest = latest,
                trend = trend,
                summary = summary
            )
        }
    }
}

object SignalTrendMath {
    fun isFlat(data: SparklineData): Boolean =
        data.min != null && data.max != null && abs(data.max - data.min) < SparklineData.TREND_STEP_DB
}
