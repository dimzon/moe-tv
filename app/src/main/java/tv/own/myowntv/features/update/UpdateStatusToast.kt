package tv.own.myowntv.features.update

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import org.koin.compose.koinInject
import androidx.tv.material3.Text
import tv.own.myowntv.R
import tv.own.myowntv.ui.components.OwnTVSpinner
import tv.own.myowntv.ui.stage.stageGlass
import tv.own.myowntv.ui.theme.StageColors
import tv.own.myowntv.ui.theme.mpx
import tv.own.myowntv.ui.theme.stageText
import tv.own.owntv.core.update.UpdateManager

/**
 * Small semi-transparent status card (top-right corner) for the automatic startup check:
 * "Checking…" → "You're up to date" / a failure, each auto-hiding after ~2 s. It deliberately takes
 * no focus. The one actionable outcome — a newer version — is shown by the shell as [UpdateDialog],
 * a modal popup whose buttons the D-pad can actually reach. A card over the top-right pills cannot
 * do that reliably: those pills are intentionally not focusable while browsing, and a one-off
 * FocusRequester on a transient card is easy to lose.
 */
@Composable
fun UpdateStatusToast(onDone: () -> Unit, modifier: Modifier = Modifier) {
    val manager: UpdateManager = koinInject()
    val state by manager.state.collectAsStateWithLifecycle()

    // Transient outcomes hide themselves. An available update does not reach this branch: the shell
    // replaces the card with the modal dialog as soon as the check answers.
    LaunchedEffect(state) {
        when (state) {
            UpdateManager.State.UpToDate -> { delay(2_000); manager.reset(); onDone() }
            is UpdateManager.State.Failed -> { delay(2_500); manager.reset(); onDone() }
            UpdateManager.State.Idle -> onDone()
            else -> Unit
        }
    }

    Column(
        modifier = modifier
            // The Stage glass card, as the top-right pills.
            .padding(top = 40.mpx, end = 40.mpx)
            .widthIn(min = 460.mpx, max = 680.mpx)
            .stageGlass(26.mpx, overContent = true)
            .padding(horizontal = 26.mpx, vertical = 20.mpx),
    ) {
        when (val s = state) {
            UpdateManager.State.Idle, UpdateManager.State.Checking -> Row(verticalAlignment = Alignment.CenterVertically) {
                OwnTVSpinner(sizeDp = 18)
                Spacer(Modifier.width(14.mpx))
                Text(stringResource(R.string.update_checking), style = stageText(17, 500), color = StageColors.Muted)
            }
            UpdateManager.State.UpToDate -> Text(
                stringResource(R.string.update_latest, manager.currentVersion),
                style = stageText(17, 500), color = StageColors.Muted,
            )
            is UpdateManager.State.Failed -> Text(
                updateFailureText(s.failure),
                style = stageText(17, 500), color = StageColors.Muted,
            )
            // At most one frame, between the check's answer and the shell opening the dialog.
            is UpdateManager.State.Available ->
                Text(stringResource(R.string.update_available), style = stageText(21, 800), color = StageColors.Text)
            is UpdateManager.State.Downloading -> Row(verticalAlignment = Alignment.CenterVertically) {
                OwnTVSpinner(sizeDp = 18)
                Spacer(Modifier.width(14.mpx))
                Text(stringResource(R.string.update_downloading, s.percent), style = stageText(17, 500), color = StageColors.Muted)
            }
        }
    }
}
