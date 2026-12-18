package tv.own.myowntv.features.shell.components

import tv.own.myowntv.ui.theme.hudInk
import tv.own.myowntv.ui.theme.hudShade
import tv.own.myowntv.ui.theme.mpx
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import kotlinx.coroutines.delay
import tv.own.myowntv.R
import tv.own.myowntv.ui.format.rememberSystemTimeFormatter
import tv.own.owntv.core.live.EpgNowNext

/** Which pair of slots a [LiveEpgCard] is describing: what is on air now, or what was on air
 *  at the moment being replayed out of the archive. */
enum class EpgCardVariant { LIVE, ARCHIVE }

/**
 * Now / Next for the PLAYING live channel: one wide strip laid out above the player's bottom dock.
 * Now takes the left column (title + time, one synopsis line, progress bar); Next is the narrower
 * right column after a hairline separator. Informational only: never focusable, and renders NOTHING
 * when the channel has no guide data — a permanent "no info" block would be noise on every unhide.
 *
 * Widths are in mpx (design pixels) like every Stage surface: dp here rendered 1.8x wider on the
 * box's 320 dpi panel and squeezed the Next column into wrapped letters at the screen edge.
 */
@Composable
fun LiveEpgCard(
    epg: EpgNowNext?,
    modifier: Modifier = Modifier,
    // ARCHIVE renders the same two slots for a programme being replayed: different labels, a teal
    // frame matching the "watching" clock, and progress measured against the replayed instant rather
    // than against now. Two identically-labelled cards a few pixels apart would be unreadable.
    variant: EpgCardVariant = EpgCardVariant.LIVE,
    // ARCHIVE only: the wall-clock instant on screen, which drives the progress bar and "x min left".
    atMs: Long? = null,
) {
    if (epg == null || (epg.now == null && epg.next == null)) return
    val archive = variant == EpgCardVariant.ARCHIVE
    val formatTime = rememberSystemTimeFormatter()
    // Drives the "x min left" text and the progress bar; a slow tick is plenty for minute precision.
    var wallNow by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) { while (true) { delay(20_000); wallNow = System.currentTimeMillis() } }
    // On the archive card every "how far through are we" question is asked about the replayed moment,
    // not about the present — otherwise a programme from yesterday reads as 100% finished.
    val nowMs = if (archive) (atMs ?: wallNow) else wallNow

    val shape = RoundedCornerShape(18.mpx)
    Row(
        modifier = modifier
            .clip(shape)
            .background(if (archive) tv.own.myowntv.ui.theme.stageAccent.accent.copy(alpha = 0.09f) else hudShade(0.55f))
            .border(
                1.mpx,
                if (archive) tv.own.myowntv.ui.theme.stageAccent.accent.copy(alpha = 0.45f)
                else hudInk.copy(alpha = 0.10f),
                shape,
            )
            .padding(horizontal = 22.mpx, vertical = 12.mpx),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(20.mpx),
    ) {
        epg.now?.let { entry ->
            Column(Modifier.weight(1f)) {
                SlotLabel(
                    stringResource(if (archive) R.string.content_archive_playing else R.string.content_live_now),
                    tv.own.myowntv.ui.theme.stageAccent.accent,
                )
                val remaining = ((entry.stopMs - nowMs) / 60_000L).toInt()
                val timeLine = if (remaining in 1..600) {
                    stringResource(
                        R.string.content_live_time_remaining,
                        // The whole slot, not the end alone: beside "Live next" (a start–end range)
                        // a lone end time read as the start.
                        stringResource(
                            R.string.content_live_time_range,
                            formatTime(entry.startMs),
                            formatTime(entry.stopMs),
                        ),
                        remaining,
                    )
                } else {
                    stringResource(
                        R.string.content_live_time_range,
                        formatTime(entry.startMs),
                        formatTime(entry.stopMs),
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        entry.title,
                        style = tv.own.myowntv.ui.theme.stageText(28, 600),
                        color = hudInk,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    Spacer(Modifier.width(14.mpx))
                    Text(
                        timeLine,
                        style = tv.own.myowntv.ui.theme.stageText(19, 500),
                        color = hudInk.copy(alpha = 0.55f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                // What the programme actually IS, not just what it is called. The guide carries this
                // for every stored programme row; one line keeps the strip low over the picture.
                entry.description?.takeIf { it.isNotBlank() }?.let { synopsis ->
                    Spacer(Modifier.height(4.mpx))
                    Text(
                        synopsis,
                        style = tv.own.myowntv.ui.theme.stageText(19, 500),
                        color = hudInk.copy(alpha = 0.62f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                val span = (entry.stopMs - entry.startMs).toFloat()
                if (span > 0f) {
                    val progress = ((nowMs - entry.startMs) / span).coerceIn(0f, 1f)
                    Spacer(Modifier.height(8.mpx))
                    Box(
                        Modifier.fillMaxWidth().height(4.mpx).clip(RoundedCornerShape(2.mpx))
                            .background(hudInk.copy(alpha = 0.18f)),
                    ) {
                        Box(
                            Modifier.fillMaxWidth(progress).height(4.mpx)
                                .clip(RoundedCornerShape(2.mpx)).background(tv.own.myowntv.ui.theme.stageAccent.accent),
                        )
                    }
                }
            }
        }
        // Hairline separator, only when both halves are present.
        if (epg.now != null && epg.next != null) {
            Box(Modifier.width(1.mpx).height(96.mpx).background(hudInk.copy(alpha = 0.18f)))
        }
        epg.next?.let { entry ->
            Column(Modifier.weight(if (epg.now != null) 0.34f else 1f)) {
                SlotLabel(
                    stringResource(if (archive) R.string.content_archive_then else R.string.content_live_next),
                    hudInk.copy(alpha = 0.45f),
                )
                Text(
                    entry.title,
                    style = tv.own.myowntv.ui.theme.stageText(25, 400),
                    color = hudInk.copy(alpha = 0.72f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    stringResource(
                        R.string.content_live_time_range,
                        formatTime(entry.startMs),
                        formatTime(entry.stopMs),
                    ),
                    style = tv.own.myowntv.ui.theme.stageText(19, 500),
                    color = hudInk.copy(alpha = 0.4f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/**
 * The guide lines under the channel-change banner: what is on now, how far through it is, and what
 * comes next. The same labels, time formats and progress bar as [LiveEpgCard], packed to fit the
 * banner's width. Draws nothing for a channel without a guide, so the banner stays name and number.
 */
@Composable
fun ZapGuideLines(epg: EpgNowNext?, modifier: Modifier = Modifier) {
    if (epg == null || (epg.now == null && epg.next == null)) return
    val formatTime = rememberSystemTimeFormatter()
    // The banner is up for a few seconds, so the moment it opened is precise enough.
    val nowMs = remember(epg) { System.currentTimeMillis() }
    Column(modifier.padding(top = 8.dp)) {
        epg.now?.let { entry ->
            SlotLabel(stringResource(R.string.content_live_now), tv.own.myowntv.ui.theme.stageAccent.accent)
            Text(entry.title, style = tv.own.myowntv.ui.theme.stageText(25, 400), color = hudInk, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val remaining = ((entry.stopMs - nowMs) / 60_000L).toInt()
            Text(
                if (remaining in 1..600) stringResource(R.string.content_live_time_remaining, stringResource(R.string.content_live_time_range, formatTime(entry.startMs), formatTime(entry.stopMs)), remaining)
                else stringResource(R.string.content_live_time_range, formatTime(entry.startMs), formatTime(entry.stopMs)),
                style = tv.own.myowntv.ui.theme.stageText(20, 500),
                color = hudInk.copy(alpha = 0.5f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val span = (entry.stopMs - entry.startMs).toFloat()
            if (span > 0f) {
                val progress = ((nowMs - entry.startMs) / span).coerceIn(0f, 1f)
                Spacer(Modifier.height(5.dp))
                Box(Modifier.fillMaxWidth().height(2.dp).clip(RoundedCornerShape(1.dp)).background(hudInk.copy(alpha = 0.18f))) {
                    Box(Modifier.fillMaxWidth(progress).height(2.dp).clip(RoundedCornerShape(1.dp)).background(tv.own.myowntv.ui.theme.stageAccent.accent))
                }
            }
        }
        epg.next?.let { entry ->
            Spacer(Modifier.height(8.dp))
            SlotLabel(stringResource(R.string.content_live_next), hudInk.copy(alpha = 0.45f))
            Text(entry.title, style = tv.own.myowntv.ui.theme.stageText(22, 700), color = hudInk.copy(alpha = 0.72f), maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                stringResource(R.string.content_live_time_range, formatTime(entry.startMs), formatTime(entry.stopMs)),
                style = tv.own.myowntv.ui.theme.stageText(20, 500),
                color = hudInk.copy(alpha = 0.4f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun SlotLabel(text: String, color: Color) {
    Text(
        text.uppercase(),
        style = tv.own.myowntv.ui.theme.stageText(20, 500).copy(letterSpacing = 1.2.sp),
        color = color,
        fontWeight = FontWeight.Bold,
        modifier = Modifier.padding(bottom = 1.dp),
    )
}
