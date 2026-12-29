package tv.own.owntv.core.database

import tv.own.owntv.core.database.entity.ChannelEntity

/**
 * The manual (Move) order of the whole catalogue ("All channels"), planned without materializing
 * every row: only the pinned rows from content_order are held in memory, and the untouched base
 * order is read from SQL in the slices a page actually needs.
 *
 * The placement rule is exactly [ManualOrdering.order]'s for rows with `mp = 0`: moved rows get
 * dense slots (`pos − rank`), the rest fill the gaps in the chosen base order, and a tie at a slot
 * puts a moved row before an unmoved one. Keeping this separate from [ManualOrdering] matters for
 * the huge All list (170k channels is a realistic playlist): sorting every channel in Kotlin per
 * page would be neither fast nor small.
 */
class AllManualOrderPlan(movedRows: List<ManualOrderRow>, val unmovedCount: Int) {
    /** One saved-position channel and the exact index it occupies in the merged list. */
    data class Pin(val channel: ChannelEntity, val index: Int)

    private val moved = movedRows.filter { it.pos != null }

    val pins: List<Pin>

    val total: Int

    init {
        val keyed = moved
            .sortedWith(compareBy({ it.pos }, { it.channel.id }))
            .mapIndexed { i, row ->
                val pos = row.pos!!
                Triple(row.channel, pos - i, pos)
            }
            // Same final order as ManualOrdering.order's (slot, grp, tie): all these rows are
            // moved, so grp is 0 and the stable sort breaks ties by the original (pos, id) order.
            .sortedWith(compareBy({ it.second }, { it.third }))
        pins = keyed.mapIndexed { movedRank, (channel, slot, _) ->
            Pin(channel, movedRank + slot.coerceIn(0, unmovedCount))
        }
        total = moved.size + unmovedCount
    }

    /**
     * Builds final indices `[start, end)` (clamped to the list). [loadUnmoved] reads untouched
     * channels by their offset/limit in the base order; only the gaps between pins are read.
     */
    suspend fun page(
        start: Int,
        end: Int,
        loadUnmoved: suspend (offset: Int, limit: Int) -> List<ChannelEntity>,
    ): List<ChannelEntity> {
        val from = start.coerceIn(0, total)
        val to = end.coerceIn(from, total)
        if (from >= to) return emptyList()
        val out = ArrayList<ChannelEntity>(to - from)
        var pos = from
        // Index of the first pin at or after [pos] — also the number of pins before [pos].
        var pinAt = firstPinAtOrAfter(from)
        while (pos < to) {
            val pin = pins.getOrNull(pinAt)?.takeIf { it.index < to }
            if (pin == null) {
                out.addAll(loadUnmoved(pos - pinAt, to - pos))
                pos = to
            } else {
                val gap = pin.index - pos
                if (gap > 0) {
                    out.addAll(loadUnmoved(pos - pinAt, gap))
                    pos = pin.index
                }
                out.add(pin.channel)
                pos++
                pinAt++
            }
        }
        return out
    }

    private fun firstPinAtOrAfter(index: Int): Int {
        var lo = 0
        var hi = pins.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (pins[mid].index < index) lo = mid + 1 else hi = mid
        }
        return lo
    }
}
