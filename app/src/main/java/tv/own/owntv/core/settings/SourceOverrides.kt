package tv.own.owntv.core.settings

import tv.own.owntv.core.database.entity.SourceEntity

/**
 * The v44 per-playlist overrides, read the same way everywhere.
 *
 * Every column is nullable and `null` means "follow the global setting", so each function here returns
 * null for "no override" and the caller falls back to its own global value. An unreadable stored value
 * (a name from a newer build, say) also reads as no override rather than as a guess.
 */
object SourceOverrides {

    /** [source]'s own "Give up after" in seconds (0 = never), or null when it follows the global one. */
    fun liveTuneTimeoutSecsOf(source: SourceEntity?): Int? =
        source?.liveTuneTimeoutSecs?.coerceIn(0, MAX_TUNE_TIMEOUT_SECS)

    /** Same upper bound as the global "Give up after" (see `SettingsRepository.liveTuneTimeoutSecs`). */
    const val MAX_TUNE_TIMEOUT_SECS = 60
}
