package tv.own.myowntv.features.live

import tv.own.myowntv.player.wrappedZapIndex
import tv.own.owntv.core.database.entity.ChannelEntity

/**
 * The CH+/- target from the global live list when the active zap context has no neighbour.
 *
 * A context can legitimately contain one channel (a one-entry category, a short Favourites rail), and
 * a failed tune can leave its playing id outside that list. In both cases [LiveZapList.next] has
 * nobody to go to — but an ordinary TV never strands the viewer on a broken channel, so the remote's
 * channel keys step through all live channels instead. Returns null only when there is no other
 * channel at all.
 */
internal fun fallbackZapTarget(
    channels: List<ChannelEntity>,
    currentChannelId: String?,
    delta: Int,
): ChannelEntity? {
    if (channels.size < 2) return null
    val currentIndex = if (currentChannelId == null) -1 else channels.indexOfFirst { it.id == currentChannelId }
    // A channel outside the global list (filtered out, renamed, just removed): still give the key a
    // destination rather than treating the press as dead.
    if (currentIndex < 0) return if (delta < 0) channels.first() else channels.last()
    val nextIndex = wrappedZapIndex(currentIndex, delta, channels.size) ?: return null
    return channels[nextIndex]
}
