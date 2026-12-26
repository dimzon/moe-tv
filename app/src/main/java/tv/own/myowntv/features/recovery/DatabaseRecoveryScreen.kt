package tv.own.myowntv.features.recovery

import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Button
import androidx.tv.material3.Text
import androidx.compose.ui.res.stringResource
import tv.own.myowntv.R

/**
 * Shown instead of the shell when the database cannot be opened — a migration that failed, a file
 * SQLite refuses, or a database SQLite reported as corrupt. The app used to wipe itself in this
 * situation (`fallbackToDestructiveMigration`, or Android's DefaultDatabaseErrorHandler deleting a
 * corrupt file); it no longer does, so the user's data is still on the device and the fix is a code
 * fix, not a reinstall. This screen says exactly that and offers a retry, with a clearly-labelled
 * last-resort reset that only happens if the user asks for it twice. When [corrupt] is true the
 * database file was kept on disk and the retry button is hidden: a damaged file needs an explicit
 * reset or a backup restore, not another open attempt.
 */
@Composable
fun DatabaseRecoveryScreen(
    message: String?,
    corrupt: Boolean = false,
    onRetry: () -> Unit,
    onResetData: () -> Unit,
) {
    var confirmingReset by remember { mutableStateOf(false) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }

    Box(Modifier.fillMaxSize().background(Color(0xFF0B0B0D)), contentAlignment = Alignment.Center) {
        Column(
            modifier = Modifier
                .widthIn(max = 760.dp)
                .verticalScroll(rememberScrollState())
                .padding(48.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(
                stringResource(if (corrupt) R.string.recovery_title_corrupt else R.string.recovery_title),
                fontSize = 30.sp,
                fontWeight = FontWeight.Bold,
                color = Color.White,
            )
            Text(
                stringResource(if (corrupt) R.string.recovery_data_corrupt_full else R.string.recovery_data_safe_full),
                fontSize = 18.sp,
                color = Color(0xFFCFCFD6),
            )
            if (!message.isNullOrBlank()) {
                Text(message, fontSize = 14.sp, color = Color(0xFF8A8A94))
            }
            if (!corrupt) {
                Button(onClick = onRetry, modifier = Modifier.focusRequester(focus).focusable()) {
                    Text(stringResource(R.string.recovery_retry))
                }
            }
            Text(
                stringResource(R.string.recovery_backup_hint),
                fontSize = 14.sp,
                color = Color(0xFF8A8A94),
            )
            Button(
                onClick = { if (confirmingReset) onResetData() else confirmingReset = true },
                modifier = if (corrupt) Modifier.focusRequester(focus).focusable() else Modifier,
            ) {
                Text(stringResource(if (confirmingReset) R.string.recovery_confirm_reset else R.string.recovery_reset))
            }
        }
    }
}
