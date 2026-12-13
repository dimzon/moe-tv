package tv.own.myowntv.features.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.em
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.Text
import org.koin.androidx.compose.koinViewModel
import tv.own.myowntv.R
import tv.own.myowntv.ui.components.MyOwnTVIcon
import tv.own.myowntv.ui.components.trapVerticalFocusExit
import tv.own.myowntv.ui.theme.StageColors
import tv.own.myowntv.ui.theme.mpx
import tv.own.myowntv.ui.theme.mpxSp
import tv.own.myowntv.ui.theme.stageText
import tv.own.owntv.core.sync2.Sync2Found
import tv.own.owntv.core.sync2.Sync2FoundKind
import tv.own.owntv.core.sync2.Sync2Peer
import tv.own.owntv.core.sync2.Sync2Protocol

/**
 * More → Local sync, rewritten stack. The listener runs while peers exist (engine-side); this
 * screen shows the pairing PIN for the ceremony, scans/adds devices, and edits each paired TV's
 * own give/read ticks. UI is deliberately plain — the protocol and merging carry the weight here.
 */
@Composable
fun Sync2Screen(
    onBack: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    entry: FocusRequester? = null,
) {
    val vm: Sync2ViewModel = koinViewModel()
    val peers by vm.peers.collectAsStateWithLifecycle()
    val found by vm.found.collectAsStateWithLifecycle()
    val scanning by vm.scanning.collectAsStateWithLifecycle()
    val busyPeer by vm.busyPeer.collectAsStateWithLifecycle()
    val pin by vm.pin.collectAsStateWithLifecycle()
    val message by vm.message.collectAsStateWithLifecycle()

    val defaultGapMs by vm.defaultGapMs.collectAsStateWithLifecycle()
    val focusManager = androidx.compose.ui.platform.LocalFocusManager.current
    var pairFor by remember { mutableStateOf<Sync2Found?>(null) }
    var freqFor by remember { mutableStateOf<Sync2Peer?>(null) }
    var addressText by remember { mutableStateOf("") }
    val scrollState = rememberScrollState()
    val ownFocus = remember { FocusRequester() }
    val firstFocus = entry ?: ownFocus

    LaunchedEffect(Unit) {
        vm.newPin()
        runCatching { firstFocus.requestFocus() }
    }
    DisposableEffect(Unit) { onDispose { vm.closePinSession() } }
    BackHandler(enabled = pairFor != null || onBack != null) {
        if (pairFor != null) pairFor = null else onBack?.invoke()
    }

    Column(
        modifier = modifier
            .verticalScroll(scrollState)
            .focusGroup()
            .trapVerticalFocusExit(),
    ) {
        Text(stringResource(R.string.local_sync_title), style = stageText(42, 800, (-1).mpxSp), color = StageColors.Text, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
        Text(
            stringResource(R.string.more_sync_description),
            style = stageText(18, 500),
            color = StageColors.Muted,
            modifier = Modifier.padding(top = 10.mpx),
        )

        message?.let { msg ->
            Text(
                when {
                    msg == "paired" -> stringResource(R.string.sync2_paired_ok)
                    msg == "pass:SUCCESS" -> stringResource(R.string.sync2_pass_ok)
                    msg.startsWith("pass:") -> stringResource(R.string.sync2_pass_failed)
                    msg == "no-sync2-device" -> stringResource(R.string.sync2_no_devices)
                    else -> msg
                },
                style = stageText(18, 600),
                color = StageColors.Muted,
                modifier = Modifier.padding(top = 16.mpx),
            )
        }

        // The pairing PIN: shown on this TV, typed on the other one. A session PIN only.
        Text(
            stringResource(R.string.sync2_pin_title),
            style = stageText(21, 700),
            color = StageColors.Text,
            modifier = Modifier.padding(top = 26.mpx),
        )
        pin?.let { p ->
            Text(p, style = stageText(42, 800, (-1).mpxSp), color = StageColors.Text, modifier = Modifier.padding(top = 6.mpx))
        }
        Text(
            stringResource(R.string.sync2_pin_hint),
            style = stageText(15.5f, 500),
            color = StageColors.Muted,
            modifier = Modifier.padding(top = 6.mpx),
        )

        StageSettingRow(
            icon = MyOwnTVIcon.SEARCH,
            title = stringResource(if (scanning) R.string.sync2_scanning else R.string.sync2_scan),
            desc = null,
            value = SettingValue.Opens(""),
            onClick = { vm.scan() },
            modifier = Modifier.padding(top = 18.mpx),
        )
        Text(
            stringResource(R.string.sync2_add_address),
            style = stageText(18, 600),
            color = StageColors.Text,
            modifier = Modifier.padding(top = 18.mpx),
        )
        androidx.compose.foundation.text.BasicTextField(
            value = addressText,
            onValueChange = { addressText = it },
            singleLine = true,
            keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = KeyboardType.Uri),
            textStyle = stageText(20, 500),
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 6.mpx)
                .background(StageColors.Ink, androidx.compose.foundation.shape.RoundedCornerShape(12.mpx))
                .padding(horizontal = 16.mpx, vertical = 12.mpx)
                // A text field swallows DPAD_DOWN for its own cursor; without this the remote can
                // never leave the field for the rows below (measured on a physical box).
                .onPreviewKeyEvent { e ->
                    if (e.key == androidx.compose.ui.input.key.Key.DirectionDown && e.type == androidx.compose.ui.input.key.KeyEventType.KeyDown) {
                        focusManager.moveFocus(androidx.compose.ui.focus.FocusDirection.Down)
                        true
                    } else {
                        false
                    }
                },
        )
        StageSettingRow(
            icon = MyOwnTVIcon.PHONE,
            title = stringResource(R.string.sync2_add_address),
            desc = addressText.takeIf { it.isNotBlank() },
            value = SettingValue.Opens(""),
            onClick = { vm.addByAddress(addressText) },
        )

        if (found.isNotEmpty()) {
            found.forEach { f ->
                val (desc, action) = when (f.kind) {
                    Sync2FoundKind.KNOWN -> f.address to stringResource(R.string.sync2_known)
                    Sync2FoundKind.KNOWN_UNVERIFIED -> f.address to stringResource(R.string.local_sync_pair)
                    Sync2FoundKind.STRANGER -> f.address to stringResource(R.string.local_sync_pair)
                    Sync2FoundKind.UNSUPPORTED -> stringResource(R.string.sync2_unsupported) to ""
                }
                StageSettingRow(
                    icon = MyOwnTVIcon.PHONE,
                    title = f.name.ifBlank { f.address },
                    desc = desc,
                    value = SettingValue.Opens(action),
                    onClick = {
                        if (f.kind == Sync2FoundKind.STRANGER || f.kind == Sync2FoundKind.KNOWN_UNVERIFIED) {
                            pairFor = f
                        }
                    },
                )
            }
        } else if (!scanning) {
            Text(
                stringResource(R.string.sync2_no_devices),
                style = stageText(16, 500),
                color = StageColors.Muted,
                modifier = Modifier.padding(top = 14.mpx),
            )
        }

        Text(
            stringResource(R.string.local_sync_paired_devices),
            style = stageText(24, 700),
            color = StageColors.Text,
            modifier = Modifier.padding(top = 30.mpx),
        )
        peers.forEach { peer ->
            PeerBlock(
                peer = peer,
                busy = busyPeer == peer.id,
                defaultGapMs = defaultGapMs,
                onToggleGive = { vm.toggleGive(peer, it) },
                onToggleRead = { vm.toggleRead(peer, it) },
                onPickFrequency = { freqFor = peer },
                onSyncNow = { vm.syncNow(peer) },
                onUnpair = { vm.unpair(peer) },
            )
        }
    }

    pairFor?.let { target ->
        PairPinDialog(
            deviceName = target.name.ifBlank { target.address },
            onConfirm = { pin ->
                vm.pair(target, pin)
                pairFor = null
            },
            onDismiss = { pairFor = null },
        )
    }

    freqFor?.let { peer ->
        val options = listOf(
            "0" to stringResource(R.string.local_auto_sync_timing_immediately),
            "21600000" to stringResource(R.string.sync2_freq_6h),
            "86400000" to stringResource(R.string.local_auto_sync_timing_daily),
            "604800000" to stringResource(R.string.local_auto_sync_timing_weekly),
        )
        val effective = if (peer.pullGapMs >= 0) peer.pullGapMs else defaultGapMs
        PickerDialog(
            title = stringResource(R.string.local_auto_sync_when),
            options = options,
            selected = effective.toString(),
            onSelect = { picked ->
                picked.toLongOrNull()?.let { vm.setPullGap(peer, it) }
                freqFor = null
            },
            onDismiss = { freqFor = null },
        )
    }
}

@Composable
private fun PeerBlock(
    peer: Sync2Peer,
    busy: Boolean,
    defaultGapMs: Long,
    onToggleGive: (String) -> Unit,
    onToggleRead: (String) -> Unit,
    onPickFrequency: () -> Unit,
    onSyncNow: () -> Unit,
    onUnpair: () -> Unit,
) {
    Text(
        peer.name.ifBlank { peer.address },
        style = stageText(22, 700),
        color = StageColors.Text,
        modifier = Modifier.padding(top = 24.mpx),
    )
    val lastSync = if (peer.lastSuccessAt > 0) {
        stringResource(R.string.local_sync_last_synced, formatSyncTime(peer.lastSuccessAt))
    } else {
        null
    }
    Text(
        listOfNotNull(peer.address, lastSync).joinToString(" · "),
        style = stageText(15.5f, 500),
        color = StageColors.Muted,
        modifier = Modifier.padding(top = 4.mpx),
    )
    if (peer.broken) {
        Text(
            stringResource(R.string.sync2_broken),
            style = stageText(16, 600),
            color = StageColors.Danger,
            modifier = Modifier.padding(top = 6.mpx),
        )
    }
    Text(
        stringResource(R.string.sync2_give),
        style = stageText(18, 700),
        color = StageColors.Text,
        modifier = Modifier.padding(top = 16.mpx),
    )
    Sync2Protocol.KINDS.forEach { kind ->
        StageSettingRow(
            icon = MyOwnTVIcon.FAVORITE,
            title = kindLabel(kind),
            desc = if (kind in peer.refusedPush) stringResource(R.string.sync2_refuses) else null,
            value = SettingValue.Switch(kind in peer.give),
            onClick = { onToggleGive(kind) },
        )
    }
    Text(
        stringResource(R.string.sync2_read),
        style = stageText(18, 700),
        color = StageColors.Text,
        modifier = Modifier.padding(top = 14.mpx),
    )
    Sync2Protocol.KINDS.forEach { kind ->
        StageSettingRow(
            icon = MyOwnTVIcon.FAVORITE,
            title = kindLabel(kind),
            desc = if (kind in peer.refusedPull) stringResource(R.string.sync2_not_granted) else null,
            value = SettingValue.Switch(kind in peer.read),
            onClick = { onToggleRead(kind) },
        )
    }
    val effectiveGap = if (peer.pullGapMs >= 0) peer.pullGapMs else defaultGapMs
    StageSettingRow(
        icon = MyOwnTVIcon.REFRESH,
        title = stringResource(R.string.local_auto_sync_when),
        desc = null,
        value = SettingValue.Opens(gapLabel(effectiveGap)),
        onClick = onPickFrequency,
    )
    StageSettingRow(
        icon = MyOwnTVIcon.REFRESH,
        title = stringResource(R.string.sync2_sync_now),
        desc = null,
        value = SettingValue.Opens(if (busy) "..." else ""),
        onClick = onSyncNow,
    )
    StageSettingRow(
        icon = MyOwnTVIcon.PHONE,
        title = stringResource(R.string.local_sync_unpair),
        desc = null,
        value = SettingValue.Opens(""),
        onClick = onUnpair,
    )
    Spacer(Modifier.height(10.mpx))
}

@Composable
private fun gapLabel(gapMs: Long): String = stringResource(
    when (gapMs) {
        0L -> R.string.local_auto_sync_timing_immediately
        21_600_000L -> R.string.sync2_freq_6h
        604_800_000L -> R.string.local_auto_sync_timing_weekly
        else -> R.string.local_auto_sync_timing_daily
    },
)

private fun formatSyncTime(ts: Long): String =
    java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT, java.text.DateFormat.SHORT)
        .format(java.util.Date(ts))

@Composable
private fun kindLabel(kind: String): String = stringResource(
    when (kind) {
        Sync2Protocol.KINDS[0] -> R.string.sync2_kind_fav
        Sync2Protocol.KINDS[1] -> R.string.sync2_kind_order
        Sync2Protocol.KINDS[2] -> R.string.sync2_kind_his
        else -> R.string.sync2_kind_prog
    },
)

@Composable
private fun PairPinDialog(deviceName: String, onConfirm: (String) -> Unit, onDismiss: () -> Unit) {
    val focusManager = androidx.compose.ui.platform.LocalFocusManager.current
    var pinText by remember { mutableStateOf("") }
    val fieldFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        kotlinx.coroutines.delay(200)
        runCatching { fieldFocus.requestFocus() }
    }
    androidx.compose.ui.window.Dialog(onDismissRequest = onDismiss) {
        Column(
            Modifier
                .background(StageColors.Ink, androidx.compose.foundation.shape.RoundedCornerShape(20.mpx))
                .padding(24.mpx),
        ) {
            Text(deviceName, style = stageText(24, 700), color = StageColors.Text, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
            Text(
                stringResource(R.string.local_sync_enter_pin_description),
                style = stageText(16, 500),
                color = StageColors.Muted,
                modifier = Modifier.padding(top = 10.mpx),
            )
            androidx.compose.foundation.text.BasicTextField(
                value = pinText,
                onValueChange = { pinText = it.filter(Char::isDigit).take(6) },
                singleLine = true,
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                textStyle = stageText(28, 700),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 14.mpx)
                    .focusRequester(fieldFocus)
                    .onPreviewKeyEvent { e ->
                        if (e.key == androidx.compose.ui.input.key.Key.DirectionDown && e.type == androidx.compose.ui.input.key.KeyEventType.KeyDown) {
                            focusManager.moveFocus(androidx.compose.ui.focus.FocusDirection.Down)
                            true
                        } else {
                            false
                        }
                    },
            )
            Row(Modifier.padding(top = 16.mpx)) {
                Text(
                    stringResource(R.string.local_sync_pair),
                    style = stageText(18, 700),
                    color = StageColors.Text,
                    modifier = Modifier.padding(end = 16.mpx),
                )
                // Handled by the stage rows below through the same dialog surface: kept simple with
                // clickable texts so adb/keyboard confirmation stays one tap.
            }
            StageSettingRow(
                icon = MyOwnTVIcon.PHONE,
                title = stringResource(R.string.local_sync_pair),
                desc = null,
                value = SettingValue.Opens(""),
                onClick = { if (pinText.length == 6) onConfirm(pinText) },
            )
            StageSettingRow(
                icon = MyOwnTVIcon.PHONE,
                title = stringResource(R.string.common_cancel),
                desc = null,
                value = SettingValue.Opens(""),
                onClick = onDismiss,
            )
        }
    }
}
