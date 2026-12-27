package tv.own.myowntv.ui.format

import tv.own.owntv.core.i18n.firstLocaleCompat
import android.content.Context
import android.text.format.DateFormat
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

internal data class DateFormatterKey(
    val locale: Locale,
    val skeleton: String,
    val timeZoneId: String,
)

@Composable
fun rememberSystemTimeFormatter(): (Long) -> String {
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val formatter = remember(context, configuration) {
        systemTimeFormat(context)
    }
    return remember(formatter) {
        val date = Date(0L)
        val format: (Long) -> String = { ms ->
            date.time = ms
            formatter.format(date)
        }
        format
    }
}

fun formatSystemTime(context: Context, ms: Long): String {
    return systemTimeFormat(context).format(Date(ms))
}

/**
 * `DateFormat.getTimeFormat(context)` asks the Settings provider for the 24-hour setting. On some
 * old devices that provider is transiently unavailable (seen on LGE Android 6 under memory
 * pressure: NPE in `Settings$NameValueCache.getStringForUser`), so fall back to the locale's own
 * short time pattern instead of taking the clock and every EPG time label down with it.
 */
internal fun systemTimeFormat(context: Context): java.text.DateFormat =
    try {
        DateFormat.getTimeFormat(context)
    } catch (_: RuntimeException) {
        java.text.DateFormat.getTimeInstance(
            java.text.DateFormat.SHORT,
            context.resources.configuration.firstLocaleCompat(),
        )
    }

/** Same Settings-provider fallback as [systemTimeFormat], for the hour-cycle choice. */
internal fun is24HourFormatCompat(context: Context): Boolean =
    try {
        DateFormat.is24HourFormat(context)
    } catch (_: RuntimeException) {
        val locale = context.resources.configuration.firstLocaleCompat()
        is24HourPattern(DateFormat.getBestDateTimePattern(locale, "jm"))
    }

/** True when [pattern] carries a 24-hour field (`H` or `k`) outside quoted literals. */
internal fun is24HourPattern(pattern: String): Boolean {
    var quoted = false
    var i = 0
    while (i < pattern.length) {
        when (val c = pattern[i]) {
            '\'' -> {
                if (i + 1 < pattern.length && pattern[i + 1] == '\'') {
                    i += 2
                    continue
                }
                quoted = !quoted
            }
            'H', 'k' -> if (!quoted) return true
        }
        i++
    }
    return false
}

@Composable
fun rememberBestDateFormatter(
    skeleton: String,
): (Long) -> String {
    val configuration = LocalConfiguration.current
    val locale = configuration.firstLocaleCompat()
    val timeZone = TimeZone.getDefault()
    val key = DateFormatterKey(locale, skeleton, timeZone.id)
    val formatter = remember(key) {
        bestDateFormatter(locale, skeleton, timeZone)
    }
    return remember(formatter) { { ms -> formatter.format(Date(ms)) } }
}

/** Year, abbreviated month, day — the shortest form that still identifies a specific broadcast. */
private const val AIR_DATE_SKELETON = "yMMMd"

fun formatBestDate(
    context: Context,
    skeleton: String,
    ms: Long,
): String {
    val locale = context.resources.configuration.firstLocaleCompat()
    return bestDateFormatter(locale, skeleton, TimeZone.getDefault()).format(Date(ms))
}

fun formatBestDateTime(
    context: Context,
    dateSkeleton: String,
    ms: Long,
): String {
    val skeleton = combinedDateTimeSkeleton(dateSkeleton, is24HourFormatCompat(context))
    return formatBestDate(context, skeleton, ms)
}

/** The date part of [dateSkeleton] plus the time in the device's own hour cycle. Any time fields the
 *  caller left in are dropped first: two hour fields ("jm" + "Hm") make getBestDateTimePattern throw. */
internal fun combinedDateTimeSkeleton(dateSkeleton: String, is24Hour: Boolean): String =
    dateSkeleton.filterNot { it in TIME_FIELDS } + if (is24Hour) "Hm" else "hm"

/** Skeleton letters for hour, minute, second and day period. */
private const val TIME_FIELDS = "hHkKjJCmsabB"

private fun bestDateFormatter(
    locale: Locale,
    skeleton: String,
    timeZone: TimeZone,
): SimpleDateFormat {
    val pattern = DateFormat.getBestDateTimePattern(locale, skeleton)
    return SimpleDateFormat(pattern, locale).apply { this.timeZone = timeZone }
}
