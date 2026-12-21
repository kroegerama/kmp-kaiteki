package com.kroegerama.kmp.kaiteki.compose.formatting

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Grid
import androidx.compose.foundation.layout.GridTrackSize.Companion.Auto
import androidx.compose.foundation.layout.columns
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocal
import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.State
import androidx.compose.runtime.compositionLocalWithComputedDefaultOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLocale
import androidx.compose.ui.text.intl.Locale
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.kroegerama.kmp.kaiteki.InternalKaitekiApi
import com.kroegerama.kmp.kaiteki.compose.asPlatformLocale
import com.kroegerama.kmp.kaiteki.formatting.CapitalizationMode
import com.kroegerama.kmp.kaiteki.formatting.FormatStyle
import com.kroegerama.kmp.kaiteki.formatting.LocalizedDateTimeFormatter
import com.kroegerama.kmp.kaiteki.formatting.LocalizedDateTimeFormatter.Companion.DEFAULT_SWITCH_MIN_TO_TIME
import com.kroegerama.kmp.kaiteki.formatting.LocalizedDateTimeFormatter.Companion.DEFAULT_SWITCH_NOW_TO_SEC
import com.kroegerama.kmp.kaiteki.formatting.LocalizedDateTimeFormatter.Companion.DEFAULT_SWITCH_SEC_TO_MIN
import com.kroegerama.kmp.kaiteki.formatting.defaultLocalizedDateTimeFormatter
import com.kroegerama.kmp.kaiteki.formatting.formatFancyInternal
import com.kroegerama.kmp.kaiteki.locale.PlatformLocale
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.datetime.TimeZone
import kotlinx.datetime.TimeZoneContext
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * Remembers a [LocalizedDateTimeFormatter] configured for the given [locale] and styles, recomputed
 * whenever any argument changes.
 *
 * @param locale Locale used for formatting.
 * @param dateStyle Length of the formatted date.
 * @param timeStyle Length of the formatted time.
 * @param capitalizationMode Capitalization applied to the output.
 * @param zone Time zone the instants are formatted in.
 */
@Composable
public fun rememberLocalizedDateTimeFormatter(
    locale: Locale = LocalLocale.current,
    dateStyle: FormatStyle = FormatStyle.MEDIUM,
    timeStyle: FormatStyle = FormatStyle.SHORT,
    capitalizationMode: CapitalizationMode = CapitalizationMode.NONE,
    zone: TimeZone = TimeZoneContext.System.currentTimeZone()
): LocalizedDateTimeFormatter = remember(locale, dateStyle, timeStyle, capitalizationMode, zone) {
    defaultLocalizedDateTimeFormatter(
        locale = locale.asPlatformLocale(),
        dateStyle = dateStyle,
        timeStyle = timeStyle,
        capitalizationMode = capitalizationMode,
        zone = zone
    )
}

/** [CompositionLocal] providing a [LocalizedDateTimeFormatter] derived from the current locale. */
public val LocalLocalizedDateTimeFormatter: ProvidableCompositionLocal<LocalizedDateTimeFormatter> = compositionLocalWithComputedDefaultOf {
    defaultLocalizedDateTimeFormatter(
        locale = LocalLocale.currentValue.asPlatformLocale()
    )
}

/**
 * Formats [instant] as a relative, self-updating "fancy" string (e.g. "now", "5 minutes ago"),
 * emitting a new value each time the wording is due to change and eventually switching to an
 * absolute date/time.
 *
 * @param instant Instant to format relative to the current time.
 * @param dateTimeDivider Separator inserted between date and time in the absolute representation.
 * @param switchNowToSeconds Age (seconds) below which the value reads as "now".
 * @param switchSecondsToMinutes Age (seconds) at which the value switches from seconds to minutes.
 * @param switchMinutesToTime Age (seconds) at which the value switches to an absolute time.
 */
@OptIn(InternalKaitekiApi::class)
@Composable
public fun LocalizedDateTimeFormatter.formatFancyAsState(
    instant: Instant,
    dateTimeDivider: (PlatformLocale) -> String = LocalizedDateTimeFormatter::defaultTimeDivider,
    switchNowToSeconds: Long = DEFAULT_SWITCH_NOW_TO_SEC,
    switchSecondsToMinutes: Long = DEFAULT_SWITCH_SEC_TO_MIN,
    switchMinutesToTime: Long = DEFAULT_SWITCH_MIN_TO_TIME
): State<String> = produceState(
    initialValue = remember {
        formatFancyInternal(
            instant = instant,
            dateTimeDivider = dateTimeDivider,
            switchNowToSeconds = switchNowToSeconds,
            switchSecondsToMinutes = switchSecondsToMinutes,
            switchMinutesToTime = switchMinutesToTime
        ).first
    },
    this,
    instant,
    dateTimeDivider,
    switchNowToSeconds,
    switchSecondsToMinutes,
    switchMinutesToTime
) {
    while (isActive) {
        val (formatted, delay) = formatFancyInternal(
            instant = instant,
            dateTimeDivider = dateTimeDivider,
            switchNowToSeconds = switchNowToSeconds,
            switchSecondsToMinutes = switchSecondsToMinutes,
            switchMinutesToTime = switchMinutesToTime
        )
        value = formatted
        delay(delay)
    }
}

@Preview(locale = "en")
@Preview(locale = "de")
@Preview(locale = "fr")
@Preview(locale = "ar")
@Preview(locale = "fa")
@Composable
private fun FancyDateTimeFormatterPreview() {
    MaterialTheme {
        Surface {
            Column(
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier
                    .safeDrawingPadding()
                    .padding(16.dp)
            ) {
                val formatter = rememberLocalizedDateTimeFormatter()
                val now = remember { Clock.System.now() }
                val dates = remember(now) {
                    listOf(
                        now.minus(3.days),
                        now.minus(2.days),
                        now.minus(1.days),
                        now.minus(1.hours),
                        now.minus(5.minutes),
                        now.minus(30.seconds),
                        now,
                        now.plus(30.seconds),
                        now.plus(5.minutes),
                        now.plus(1.hours),
                        now.plus(1.days),
                        now.plus(2.days),
                        now.plus(3.days),
                    )
                }

                dates.forEach {
                    val formatted by formatter.formatFancyAsState(it)
                    Text(text = formatted)
                }

                HorizontalDivider()

                Grid(
                    {
                        gap(8.dp)
                        columns(Auto, Auto)
                    }
                ) {
                    Text("formatDate")
                    Text(formatter.formatDate(now))
                    Text("formatTime")
                    Text(formatter.formatTime(now))
                    Text("formatDateTime")
                    Text(formatter.formatDateTime(now))
                }
            }
        }
    }
}
