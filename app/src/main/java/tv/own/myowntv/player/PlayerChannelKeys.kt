package tv.own.myowntv.player

import tv.own.owntv.core.settings.PlayerRemoteOptions

/**
 * The zap step for the D-pad in the player: by default Up is channel+1 and Down channel−1 — the
 * channel-number convention CH+ / CH− have always used. "Swap channel up/down" flips these two for
 * those who read the D-pad like a list (Up = the row above); it is a D-pad setting.
 */
fun dpadZapDirection(up: Boolean, options: PlayerRemoteOptions): Int =
    if (up != options.swapChannelKeys) 1 else -1

/**
 * The zap step for the dedicated CH+/CH− keys: CH+ is always channel+1 and CH− channel−1. These
 * keys name the channel number, not the list row, so the D-pad swap setting deliberately leaves
 * them alone (the split 9a0d00f made; only the D-pad default direction is reverted here).
 */
fun channelKeyDirection(up: Boolean): Int = if (up) 1 else -1

/** Whether number keys type a channel number: the Channel numbers setting and "Number keys tune channels" both on. */
fun numberKeysTune(channelNumbersOn: Boolean, options: PlayerRemoteOptions): Boolean =
    channelNumbersOn && options.numberKeysTune
