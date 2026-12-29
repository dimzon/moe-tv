package tv.own.owntv.core.database

import androidx.paging.PagingSource
import androidx.paging.PagingState
import tv.own.owntv.core.database.dao.ChannelDao
import tv.own.owntv.core.database.entity.ChannelEntity

/**
 * Paged manual ordering for the All Channels list. Unlike [ManualOrderPagingSource] (used by the
 * comparatively small provider folders and custom categories), this never reads the whole catalogue
 * into memory: [AllManualOrderPlan] holds only the pinned rows and queries the unpinned base order
 * only for the slice of the page being loaded.
 */
class AllManualOrderPagingSource(
    private val channelDao: ChannelDao,
    private val contextKey: String,
    private val alpha: Boolean,
) : PagingSource<Int, ChannelEntity>() {

    private var plan: AllManualOrderPlan? = null

    private suspend fun plan(): AllManualOrderPlan =
        plan ?: AllManualOrderPlan(
            channelDao.movedAllManual(contextKey),
            channelDao.unmovedCountAllManual(contextKey),
        ).also { plan = it }

    override suspend fun load(params: LoadParams<Int>): LoadResult<Int, ChannelEntity> {
        val p = plan()
        val start = (params.key ?: 0).coerceIn(0, p.total)
        val end = (start + params.loadSize).coerceIn(0, p.total)
        val data = p.page(start, end) { offset, limit ->
            channelDao.unmovedAllManualPage(contextKey, alpha, offset, limit)
        }
        return LoadResult.Page(
            data = data,
            prevKey = if (start == 0) null else (start - params.loadSize).coerceAtLeast(0),
            nextKey = if (end >= p.total) null else end,
        )
    }

    override fun getRefreshKey(state: PagingState<Int, ChannelEntity>): Int? =
        state.anchorPosition?.let { anchor ->
            state.closestPageToPosition(anchor)?.prevKey?.plus(1)
                ?: state.closestPageToPosition(anchor)?.nextKey?.minus(1)
        }
}
