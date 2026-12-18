package tv.own.myowntv.player

import tv.own.myowntv.ui.theme.hudInk
import tv.own.myowntv.ui.theme.hudShade
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import kotlinx.coroutines.delay
import tv.own.myowntv.ui.format.rememberBestDateFormatter
import tv.own.myowntv.ui.format.rememberSystemTimeFormatter

/**
 * The player's compact clock, at the far end of the top strip beside the channel identity.
 *
 * Time and date only — the "current time" caption was a third line earning nothing once the clock
 * moved out of the centre. Minute precision is all that is displayed, so a 10 s tick keeps it
 * honest without waking the frame loop pointlessly.
 */
@Composable
internal fun PlayerClock(modifier: Modifier = Modifier) {
    val formatTime = rememberSystemTimeFormatter()
    val formatDate = rememberBestDateFormatter("EEEdMMM")
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) { while (true) { delay(10_000); nowMs = System.currentTimeMillis() } }

    Column(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(hudShade(0.38f))
            .border(1.dp, hudInk.copy(alpha = 0.10f), RoundedCornerShape(10.dp))
            .padding(horizontal = 14.dp, vertical = 8.dp),
    ) {
        Text(
            formatTime(nowMs),
            style = tv.own.myowntv.ui.theme.stageText(43, 600),
            color = hudInk,
            fontWeight = FontWeight.SemiBold,
        )
        Text(
            formatDate(nowMs).uppercase(),
            style = tv.own.myowntv.ui.theme.stageText(20, 500).copy(letterSpacing = 0.8.sp),
            color = hudInk.copy(alpha = 0.45f),
        )
    }
}
