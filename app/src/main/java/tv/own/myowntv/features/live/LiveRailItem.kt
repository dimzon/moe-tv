package tv.own.myowntv.features.live

import androidx.compose.runtime.Immutable
import tv.own.myowntv.ui.components.MyOwnTVIcon
import tv.own.owntv.core.live.LiveKey

/** A rail entry. Favorites/History carry an [icon] rendered inline before the title. */
@Immutable
data class LiveRailItem(
    val key: LiveKey,
    val title: String? = null,
    val icon: MyOwnTVIcon? = null,
    /** Behind the Customize PIN (it shows a lock); [sealed] while this session has not opened it. */
    val locked: Boolean = false,
    val sealed: Boolean = false,
)
