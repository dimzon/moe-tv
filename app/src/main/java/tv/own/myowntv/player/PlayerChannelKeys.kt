package tv.own.myowntv.player

import tv.own.owntv.core.settings.PlayerRemoteOptions

/**
 * The zap step for the D-pad in the player: Up goes to the previous channel (−1) and Down to the next
 * (+1) — the same direction as the channel list, where Up is the row above. "Swap channel up/down"
 * flips these two; it is a D-pad setting.
 */
fun dpadZapDirection(up: Boolean, options: PlayerRemoteOptions): Int =
    if (up != options.swapChannelKeys) -1 else 1

/**
 * The zap step for the dedicated CH+/CH− keys: CH+ is always the next channel (+1) and CH− the
 * previous one (−1). These keys name the channel number, not the list row, so the D-pad swap setting
 * deliberately leaves them alone.
 */
fun channelKeyDirection(up: Boolean): Int = if (up) 1 else -1

/** Whether number keys type a channel number: the Channel numbers setting and "Number keys tune channels" both on. */
fun numberKeysTune(channelNumbersOn: Boolean, options: PlayerRemoteOptions): Boolean =
    channelNumbersOn && options.numberKeysTune
