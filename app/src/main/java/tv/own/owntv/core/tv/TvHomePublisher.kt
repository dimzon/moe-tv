package tv.own.owntv.core.tv

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.net.Uri
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.tvprovider.media.tv.Channel
import androidx.tvprovider.media.tv.PreviewChannel
import androidx.tvprovider.media.tv.PreviewChannelHelper
import androidx.tvprovider.media.tv.PreviewProgram
import androidx.tvprovider.media.tv.TvContractCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import tv.own.myowntv.R
import tv.own.owntv.core.CoreBuildInfo
import tv.own.owntv.core.brand.AppIcon
import tv.own.owntv.core.brand.AppIconSwitcher
import tv.own.owntv.core.customize.CustomizationStore
import tv.own.owntv.core.customize.CustomizeKeys
import tv.own.owntv.core.customize.railCategories
import tv.own.owntv.core.database.ChannelCategoryDao
import tv.own.owntv.core.database.ChannelMembership
import tv.own.owntv.core.database.ManualOrdering
import tv.own.owntv.core.database.dao.ChannelDao
import tv.own.owntv.core.database.dao.CategoryDao
import tv.own.owntv.core.database.dao.TvProviderProgramDao
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.database.entity.ContentOrderEntity
import tv.own.owntv.core.database.entity.TvProviderProgramEntity
import tv.own.owntv.core.i18n.AppLocale
import tv.own.owntv.core.i18n.LocaleStore
import tv.own.owntv.core.launcher.LauncherDeepLink
import tv.own.owntv.core.live.LiveKey
import tv.own.owntv.core.live.isChannelVisible
import tv.own.owntv.core.live.serialize
import tv.own.owntv.core.model.MediaType
import tv.own.owntv.core.settings.SettingsRepository
import java.nio.ByteBuffer
import java.security.MessageDigest

/**
 * Mirrors live channels into the Android TV launcher.
 *
 * Three kinds of rows are published, both through `androidx.tvprovider`:
 * - one row of cards the user explicitly pinned from the channel menu ([TvProviderSurface.PINNED_LIVE]);
 * - one row for Live Favorites ([TvProviderSurface.FAVORITES_LIVE]);
 * - one row per TV category ([TvProviderSurface.CATEGORY_ROW]) holding a card for every channel in that
 *   category ([TvProviderSurface.CATEGORY_PROGRAM]) — the same shape SmartRuTube uses for its categories.
 *
 * Every card's intent is a `moetv://play/live` deep link, so a launcher click opens the app straight into
 * that channel. The local [TvProviderProgramDao] table is both the pin list and the bookkeeping of the
 * platform ids, so a row can be refreshed or removed later. The publisher is a leaf: every platform
 * call is guarded with [runCatching], and a TV without a writable launcher provider simply shows no
 * cards. `androidx.tvprovider` is minSdk 21 and its `requestChannelBrowsable` no-ops below API 26.
 */
// The tvprovider builders' `Builder` supertypes are marked @RestrictTo even though they are the
// documented public API for launcher rows. Same suppression the pre-live-only publisher carried.
@SuppressLint("RestrictedApi")
class TvHomePublisher(
    private val context: Context,
    private val channelDao: ChannelDao,
    private val categoryDao: CategoryDao,
    private val channelCategoryDao: ChannelCategoryDao,
    private val contentOrderDao: tv.own.owntv.core.database.dao.ContentOrderDao,
    private val customCategoryDao: tv.own.owntv.core.database.dao.CustomCategoryDao,
    private val providerDao: TvProviderProgramDao,
    private val settings: SettingsRepository,
    private val customize: CustomizationStore,
    private val localeStore: LocaleStore,
) {
    private val channelHelper = PreviewChannelHelper(context)
    private val resolver get() = context.contentResolver
    private val mutex = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _pinnedIds = MutableStateFlow<Set<String>>(emptySet())
    /** Remote ids of the channels currently pinned, for the long-press menu label. */
    val pinnedIds: StateFlow<Set<String>> = _pinnedIds.asStateFlow()

    init {
        scope.launch { runCatching { reload() } }
        scope.launch {
            runCatching {
                channelDao.observeFavoritesManual(ContentOrderEntity.FAV_CONTEXT)
                    .conflate()
                    .collect { refreshFavorites() }
            }.onFailure { logW("favorites observation failed", it) }
        }
    }

    companion object {
        private const val TAG = "TvHomePublisher"
        /** groupId of the bookkeeping row for the app-owned pinned row. */
        private const val CHANNEL_GROUP_ID = 0L
        private const val CHANNEL_STABLE_KEY = "pinned-live"
        private const val FAVORITES_STABLE_KEY = "favorites-live"
        private const val MAX_PINNED = 30
        /** Channel logo asset size: the launcher scales it down to the round row badge. */
        private const val CHANNEL_LOGO_PX = 240
        /** The adaptive icon's foreground covers 0.76 of its 108 dp canvas. */
        private const val ADAPTIVE_ICON_MARK_SCALE = 0.76f
    }

    private suspend fun enabled(): Boolean =
        CoreBuildInfo.tvHome && settings.androidTvHomeEnabled.first()

    private fun logD(message: String) { Log.d(TAG, message) }
    private fun logW(message: String, tr: Throwable? = null) {
        if (tr == null) Log.w(TAG, message) else Log.w(TAG, message, tr)
    }

    suspend fun reload() = withContext(Dispatchers.IO) {
        _pinnedIds.value = providerDao.getForSurface(TvProviderSurface.PINNED_LIVE)
            .filter { it.groupId != CHANNEL_GROUP_ID }
            .mapTo(LinkedHashSet()) { it.targetItemId }
    }

    suspend fun isPinned(remoteId: String): Boolean =
        providerDao.find(TvProviderSurface.PINNED_LIVE, stableGroupId(remoteId)) != null

    /** Pin or unpin [channel]; a pin also asks the launcher to make the row browsable once. */
    suspend fun toggle(channel: ChannelEntity) = withContext(Dispatchers.IO) {
        if (!enabled()) return@withContext
        val groupId = stableGroupId(channel.id)
        mutex.withLock {
            val existing = providerDao.find(TvProviderSurface.PINNED_LIVE, groupId)
            if (existing == null) {
                val current = providerDao.getForSurface(TvProviderSurface.PINNED_LIVE)
                    .filter { it.groupId != CHANNEL_GROUP_ID }
                if (current.size < MAX_PINNED) {
                    providerDao.upsert(
                        TvProviderProgramEntity(
                            surface = TvProviderSurface.PINNED_LIVE,
                            groupId = groupId,
                            targetItemId = channel.id,
                        ),
                    )
                    syncLocked(requestBrowsable = true)
                } else {
                    logW("toggle pin skipped: already at $MAX_PINNED channels")
                }
            } else {
                deletePlatformRow(existing)
                providerDao.delete(TvProviderSurface.PINNED_LIVE, groupId)
                syncLocked(requestBrowsable = false)
            }
        }
        reload()
    }

    /** Reconcile all launcher rows with the pin list, categories, custom names and the catalog. */
    suspend fun refresh() = withContext(Dispatchers.IO) {
        if (!enabled()) return@withContext
        mutex.withLock { syncLocked(requestBrowsable = false) }
        reload()
    }

    /** Remove every card and app-owned row (Settings → Android TV home off). */
    suspend fun clearAll() = withContext(Dispatchers.IO) {
        mutex.withLock {
            listOf(
                TvProviderSurface.PINNED_LIVE,
                TvProviderSurface.FAVORITES_LIVE,
                TvProviderSurface.CATEGORY_ROW,
                TvProviderSurface.CATEGORY_PROGRAM,
            ).forEach { surface ->
                providerDao.getForSurface(surface).forEach { row ->
                    deletePlatformRow(row)
                    providerDao.delete(surface, row.groupId)
                }
            }
        }
        reload()
    }

    /**
     * Everything the launcher rows must mirror from the browse lists, resolved once per sync: the
     * sort chip (A–Z / playlist), the visible-once customizations (locks folded in), the resolved
     * hidden-category ids, and the folder contexts that carry a manual order.
     */
    private data class ListState(
        val alpha: Boolean,
        val cust: tv.own.owntv.core.customize.SectionCustomizations,
        val hiddenCats: Set<Long>,
        val manualContexts: Set<String>,
        val memberships: Map<String, Set<Long>>,
    )

    private suspend fun listState(): ListState {
        val cust = customize.observeVisible(MediaType.LIVE).first()
        return ListState(
            alpha = settings.sortLive.first() == SettingsRepository.SortMode.ALPHA,
            cust = cust,
            hiddenCats = tv.own.owntv.core.content.AdultCategoryClassifier
                .hiddenCategoryIds(categoryDao.observe().first(), cust.hiddenCategories),
            manualContexts = contentOrderDao.observeContextKeys().first().toSet(),
            memberships = ChannelMembership.mapOf(channelCategoryDao.observeAll().first()),
        )
    }

    private suspend fun syncLocked(requestBrowsable: Boolean) {
        val state = listState()
        syncPinnedLocked(requestBrowsable, state)
        syncFavoritesLocked(state)
        syncCategoriesLocked(state)
    }

    // --- PINNED -------------------------------------------------------------------

    private suspend fun syncPinnedLocked(requestBrowsable: Boolean, state: ListState) {
        val rows = providerDao.getForSurface(TvProviderSurface.PINNED_LIVE)
        val existingChannelRow = rows.firstOrNull { it.groupId == CHANNEL_GROUP_ID }
        if (rows.none { it.groupId != CHANNEL_GROUP_ID }) {
            existingChannelRow?.let {
                deletePlatformRow(it)
                providerDao.delete(TvProviderSurface.PINNED_LIVE, CHANNEL_GROUP_ID)
            }
            return
        }
        val res = renderContext()
        val channelRow = ensureChannelRow(
            surface = TvProviderSurface.PINNED_LIVE,
            groupId = CHANNEL_GROUP_ID,
            existing = existingChannelRow,
            displayName = res.getString(R.string.launcher_pinned_live_title),
            description = res.getString(R.string.launcher_pinned_live_description),
            appLink = LauncherDeepLink.OpenLiveSection.toUri(),
            internalId = "owntv:pinned-live:$CHANNEL_STABLE_KEY",
            requestBrowsable = requestBrowsable,
        )
        val channelId = channelRow?.providerProgramId
        if (channelId == null) {
            logW("syncLocked: no launcher channel available")
            return
        }

        val byId = rows.filter { it.groupId != CHANNEL_GROUP_ID }
            .mapNotNull { row -> channelDao.findByRemote(row.targetItemId)?.let { row to it } }
        // The pinned row mirrors the All list: the current sort chip, and only channels that would
        // survive there (hidden channel, hidden/locked provider folder).
        val ordered = byId
            .filter { (row, channel) ->
                isChannelVisible(channel, state.cust, state.hiddenCats, LiveKey.All, state.memberships)
            }
            .let { list ->
                if (state.alpha) list.sortedWith(compareBy({ it.second.name.lowercase() }))
                else list.sortedWith(compareBy({ it.second.sortOrder }, { it.second.name.lowercase() }))
            }
        val desiredKeys = ordered.mapTo(HashSet()) { it.first.groupId }
        for (row in rows) {
            if (row.groupId == CHANNEL_GROUP_ID) continue
            if (row.groupId !in desiredKeys) {
                deletePlatformRow(row)
                providerDao.delete(TvProviderSurface.PINNED_LIVE, row.groupId)
            }
        }
        ordered.forEachIndexed { index, (row, channel) ->
            publishProgram(
                surface = TvProviderSurface.PINNED_LIVE,
                channelRow = channelRow,
                programGroupId = stableGroupId(channel.id),
                channel = channel,
                row = row,
                label = state.cust.displayName(channel),
                description = channel.name.takeIf { it != state.cust.displayName(channel) }.orEmpty(),
                weight = ordered.size - index,
            )
        }
        logD("syncLocked channelId=$channelId pinned=${ordered.size}")
    }

    // --- FAVORITES -----------------------------------------------------------------

    /** Targeted refresh for favorite add/remove/reorder and restore/sync bursts. */
    private suspend fun refreshFavorites() = withContext(Dispatchers.IO) {
        if (!enabled()) return@withContext
        mutex.withLock { syncFavoritesLocked(listState()) }
    }

    /** Mirrors Live → Favorites, including its manual order and locked-channel visibility. */
    private suspend fun syncFavoritesLocked(state: ListState) {
        val rows = providerDao.getForSurface(TvProviderSurface.FAVORITES_LIVE)
        val existingChannelRow = rows.firstOrNull { it.groupId == CHANNEL_GROUP_ID }
        val favorites = channelDao.observeFavoritesManual(ContentOrderEntity.FAV_CONTEXT).first()
            .filter { isChannelVisible(it, state.cust, state.hiddenCats, LiveKey.Favorites, state.memberships) }
        if (favorites.isEmpty()) {
            rows.forEach { row ->
                deletePlatformRow(row)
                providerDao.delete(TvProviderSurface.FAVORITES_LIVE, row.groupId)
            }
            return
        }

        val res = renderContext()
        val channelRow = ensureChannelRow(
            surface = TvProviderSurface.FAVORITES_LIVE,
            groupId = CHANNEL_GROUP_ID,
            existing = existingChannelRow,
            displayName = res.getString(R.string.content_category_favorites),
            description = res.getString(R.string.launcher_favorites_description),
            appLink = LauncherDeepLink.OpenFavoritesSection.toUri(),
            internalId = "owntv:favorites-live:$FAVORITES_STABLE_KEY",
            requestBrowsable = true,
        ) ?: return
        val channelId = channelRow.providerProgramId ?: return

        val desiredKeys = favorites.mapTo(HashSet()) { stableGroupId(it.id) }
        for (row in rows) {
            if (row.groupId == CHANNEL_GROUP_ID) continue
            if (row.groupId !in desiredKeys) {
                deletePlatformRow(row)
                providerDao.delete(TvProviderSurface.FAVORITES_LIVE, row.groupId)
            }
        }
        favorites.forEachIndexed { index, channel ->
            val programGroupId = stableGroupId(channel.id)
            val row = providerDao.find(TvProviderSurface.FAVORITES_LIVE, programGroupId)
                ?: TvProviderProgramEntity(
                    surface = TvProviderSurface.FAVORITES_LIVE,
                    groupId = programGroupId,
                    targetItemId = channel.id,
                )
            publishProgram(
                surface = TvProviderSurface.FAVORITES_LIVE,
                channelRow = channelRow,
                programGroupId = programGroupId,
                channel = channel,
                row = row,
                label = state.cust.displayName(channel),
                description = channel.name.takeIf { it != state.cust.displayName(channel) }.orEmpty(),
                weight = favorites.size - index,
                zapContext = LiveKey.Favorites,
            )
        }
        logD("syncFavorites channelId=$channelId cards=${favorites.size}")
    }

    // --- CATEGORIES (SmartRuTube-style) -------------------------------------------

    /**
     * Rows mirror the Live rail exactly: the same [railCategories] order (renames, hides, manual
     * moves, A–Z chip), custom categories included, and per row the same channel order and visibility
     * the browse list applies ([isChannelVisible], manual order, moved-out items). Sealed categories
     * are skipped: their channels are behind the PIN, and launcher cards would leak them.
     */
    private suspend fun syncCategoriesLocked(state: ListState) {
        val res = renderContext()
        val categories = runCatching { categoryDao.observe().first() }.getOrDefault(emptyList())
        val rail = runCatching { categories.railCategories(state.cust, alphabetical = state.alpha) }
            .getOrDefault(emptyList())
        val desiredRows = HashSet<Long>()
        val desiredPrograms = HashSet<Long>()

        for (entry in rail) {
            // A PIN-sealed category hides its channels from every list this session; publishing
            // them here would leak what the lock protects. Locked-but-open rows are fine.
            if (entry.sealed) continue
            val listKey: LiveKey
            val channels: List<ChannelEntity> = when {
                entry.categoryId != null -> {
                    listKey = LiveKey.Folder(entry.categoryId)
                    val contextKey = entry.key
                    val base = if (contextKey in state.manualContexts) {
                        ManualOrdering.order(channelDao.baseByCategoryManual(entry.categoryId, contextKey), state.alpha)
                    } else if (state.alpha) channelDao.channelsInCategoryAlpha(entry.categoryId)
                    else channelDao.channelsInCategory(entry.categoryId)
                    base.filter { ch ->
                        isChannelVisible(ch, state.cust, state.hiddenCats, listKey, state.memberships) &&
                            (state.cust.movedFromOrigin[CustomizeKeys.channel(ch)]
                                ?.let { it != contextKey } ?: true)
                    }
                }
                entry.customId != null -> {
                    listKey = LiveKey.Custom(entry.customId)
                    ManualOrdering.order(customCategoryDao.baseChannelsManual(entry.customId), state.alpha)
                        .filter { ch -> isChannelVisible(ch, state.cust, state.hiddenCats, listKey, state.memberships) }
                }
                else -> continue
            }
            if (channels.isEmpty()) continue

            val rowGroup = stableGroupId("catrow:${entry.key}")
            val row = ensureChannelRow(
                surface = TvProviderSurface.CATEGORY_ROW,
                groupId = rowGroup,
                existing = providerDao.find(TvProviderSurface.CATEGORY_ROW, rowGroup),
                displayName = entry.displayName,
                description = res.getString(R.string.launcher_category_description),
                appLink = LauncherDeepLink.OpenLiveSection.toUri(),
                internalId = "owntv:category:${entry.key}",
                requestBrowsable = true,
            ) ?: continue
            desiredRows.add(rowGroup)

            channels.forEachIndexed { index, channel ->
                val programGroup = stableGroupId("catprog:${entry.key}:${channel.id}")
                desiredPrograms.add(programGroup)
                val programRow = providerDao.find(TvProviderSurface.CATEGORY_PROGRAM, programGroup)
                    ?: TvProviderProgramEntity(
                        surface = TvProviderSurface.CATEGORY_PROGRAM,
                        groupId = programGroup,
                        targetItemId = channel.id,
                    )
                publishProgram(
                    surface = TvProviderSurface.CATEGORY_PROGRAM,
                    channelRow = row,
                    programGroupId = programGroup,
                    channel = channel,
                    row = programRow,
                    label = state.cust.displayName(channel),
                    description = channel.name.takeIf { it != state.cust.displayName(channel) }.orEmpty(),
                    weight = channels.size - index,
                    zapContext = listKey,
                )
            }
        }

        for (row in providerDao.getForSurface(TvProviderSurface.CATEGORY_ROW)) {
            if (row.groupId !in desiredRows) {
                deletePlatformRow(row)
                providerDao.delete(TvProviderSurface.CATEGORY_ROW, row.groupId)
            }
        }
        for (row in providerDao.getForSurface(TvProviderSurface.CATEGORY_PROGRAM)) {
            if (row.groupId !in desiredPrograms) {
                deletePlatformRow(row)
                providerDao.delete(TvProviderSurface.CATEGORY_PROGRAM, row.groupId)
            }
        }
        logD("syncCategories categories=${desiredRows.size} cards=${desiredPrograms.size}")
    }

    // --- shared platform helpers ---------------------------------------------------

    private suspend fun ensureChannelRow(
        surface: TvProviderSurface,
        groupId: Long,
        existing: TvProviderProgramEntity?,
        displayName: String,
        description: String,
        appLink: Uri,
        internalId: String,
        requestBrowsable: Boolean,
    ): TvProviderProgramEntity? {
        // Built once: an already published category row is refreshed with the same values (including
        // the input id and TYPE_PREVIEW the launcher needs), not merely left as it was.
        val categoryValues = if (surface == TvProviderSurface.CATEGORY_ROW || surface == TvProviderSurface.FAVORITES_LIVE) {
            Channel.Builder()
                .setType(TvContractCompat.Channels.TYPE_PREVIEW)
                .setDisplayName(displayName)
                .setDescription(description)
                .setInputId(ComponentName(context, tv.own.myowntv.MainActivity::class.java).flattenToString())
                .setAppLinkIntentUri(appLink)
                .setInternalProviderId(internalId)
                .build()
                .toContentValues()
        } else null
        // Same idea for the pinned row: its title and description must follow the current locale and
        // branding, so an existing row is updated rather than left with whatever it was first given.
        // The row icon is not set here: every surface gets it from writeChannelLogo below, because
        // PreviewChannelHelper can only store a decodable bitmap and the banner is the wrong asset.
        val previewChannel = if (surface != TvProviderSurface.CATEGORY_ROW && surface != TvProviderSurface.FAVORITES_LIVE) {
            PreviewChannel.Builder()
                .setDisplayName(displayName)
                .setDescription(description)
                .setAppLinkIntentUri(appLink)
                .setInternalProviderId(internalId)
                .build()
        } else null
        if (existing?.providerProgramId != null) {
            val present = if (surface == TvProviderSurface.CATEGORY_ROW || surface == TvProviderSurface.FAVORITES_LIVE) {
                runCatching {
                    resolver.query(TvContractCompat.buildChannelUri(existing.providerProgramId), null, null, null, null)
                        ?.use { true } ?: false
                }.getOrDefault(false)
            } else {
                runCatching { channelHelper.getPreviewChannel(existing.providerProgramId) }
                    .getOrElse { logW("ensureChannel read failed id=${existing.providerProgramId}", it); null } != null
            }
            if (present) {
                if (categoryValues != null) {
                    runCatching {
                        resolver.update(TvContractCompat.buildChannelUri(existing.providerProgramId), categoryValues, null, null)
                    }
                }
                if (previewChannel != null) {
                    runCatching { channelHelper.updatePreviewChannel(existing.providerProgramId, previewChannel) }
                }
                // Re-assert the row icon on every sync: the logo is an asset, not a column, and it can
                // be missing after a TvProvider reset. `updatePreviewChannel` does not touch it at all
                // now that the logo URI is gone from the PreviewChannel.
                writeChannelLogo(existing.providerProgramId)
                // The launcher hides rows that are not browsable. The compat request is idempotent
                // and no-ops below API 26.
                if (requestBrowsable) requestBrowsable(existing.providerProgramId)
                return existing
            }
            logW("ensureChannel: platform row ${existing.providerProgramId} is gone")
        }

        val channelId = if (surface == TvProviderSurface.CATEGORY_ROW || surface == TvProviderSurface.FAVORITES_LIVE) {
            // SmartRuTube publishes categories as real Channels (TYPE_PREVIEW + input id), not as
            // PreviewChannels; that is the shape the TV launcher treats as a browsable row.
            runCatching {
                val uri = resolver.insert(TvContractCompat.Channels.CONTENT_URI, categoryValues!!)
                if (uri == null) -1L else ContentUris.parseId(uri)
            }.getOrElse { logW("ensureChannel publish failed", it); -1L }
        } else {
            val ownCount = runCatching { channelHelper.getAllChannels().count { it.packageName == context.packageName } }
                .getOrDefault(0)
            runCatching {
                if (ownCount == 0) channelHelper.publishDefaultChannel(previewChannel!!)
                else channelHelper.publishChannel(previewChannel!!)
            }.getOrElse { logW("ensureChannel publish failed", it); -1L }
        }
        if (channelId <= 0L) return null
        // The launcher draws the row header from the channel's logo asset. `PreviewChannelHelper`
        // cannot supply it (the round icon is an adaptive-icon resource, not a bitmap it can decode),
        // so every surface — pinned, favourites and raw category Channels alike — gets it here.
        writeChannelLogo(channelId)

        val row = (existing ?: TvProviderProgramEntity(
            surface = surface,
            groupId = groupId,
            targetItemId = channelId.toString(),
        )).copy(
            surface = surface,
            groupId = groupId,
            targetItemId = channelId.toString(),
            providerProgramId = channelId,
            lastPublishedAt = System.currentTimeMillis(),
        )
        providerDao.upsert(row)
        if (requestBrowsable) requestBrowsable(channelId)
        logD("ensureChannel published id=$channelId browsableRequest=$requestBrowsable")
        return row
    }

    private suspend fun publishProgram(
        surface: TvProviderSurface,
        channelRow: TvProviderProgramEntity,
        programGroupId: Long,
        channel: ChannelEntity,
        row: TvProviderProgramEntity,
        label: String,
        description: String,
        weight: Int,
        /** The launcher row this card sits under, handed to the player so CH±/D-pad zap inside it. */
        zapContext: LiveKey? = null,
    ) {
        val program = PreviewProgram.Builder()
            .setChannelId(channelRow.providerProgramId!!)
            .setType(TvContractCompat.PreviewProgramColumns.TYPE_CHANNEL)
            .setTitle(label)
            .setDescription(description)
            .setInternalProviderId("owntv:${surface.name.lowercase()}:${hex(programGroupId)}")
            .setIntent(
                Intent(Intent.ACTION_VIEW, LauncherDeepLink.Live(remoteId = channel.id, context = zapContext?.serialize()).toUri())
                    .setPackage(context.packageName),
            )
            .setWeight(weight)
            .apply {
                safeLogoUri(channel.logoUrl)?.let {
                    setPosterArtUri(it)
                    setPosterArtAspectRatio(TvContractCompat.PreviewProgramColumns.ASPECT_RATIO_16_9)
                }
            }
            .build()

        val programId = row.providerProgramId
        if (programId != null) {
            val updated = runCatching {
                resolver.update(TvContractCompat.buildPreviewProgramUri(programId), program.toContentValues(), null, null)
            }
                .onFailure { logW("publishProgram update failed ${channel.id}", it) }
                .getOrDefault(0)
            if (updated > 0) {
                providerDao.upsert(row.copy(targetItemId = channel.id, lastPublishedAt = System.currentTimeMillis()))
                return
            }
        }
        val uri = runCatching { resolver.insert(TvContractCompat.PreviewPrograms.CONTENT_URI, program.toContentValues()) }
            .getOrElse { logW("publishProgram insert failed ${channel.id}", it); null }
        if (uri == null) {
            logW("publishProgram insert returned null ${channel.id}")
            return
        }
        val newId = ContentUris.parseId(uri)
        providerDao.upsert(
            row.copy(
                groupId = programGroupId,
                targetItemId = channel.id,
                providerProgramId = newId,
                lastPublishedAt = System.currentTimeMillis(),
            ),
        )
        logD("publishProgram channel=${channel.id} providerId=$newId weight=$weight")
    }

    private suspend fun deletePlatformRow(row: TvProviderProgramEntity) {
        val id = row.providerProgramId ?: return
        runCatching {
            when {
                row.surface == TvProviderSurface.CATEGORY_ROW ||
                    (row.surface == TvProviderSurface.FAVORITES_LIVE && row.groupId == CHANNEL_GROUP_ID) ->
                    resolver.delete(TvContractCompat.buildChannelUri(id), null, null)
                row.surface == TvProviderSurface.PINNED_LIVE && row.groupId == CHANNEL_GROUP_ID ->
                    channelHelper.deletePreviewChannel(id)
                else -> channelHelper.deletePreviewProgram(id)
            }
        }.onFailure { logW("deletePlatformRow failed id=$id", it) }
    }

    /** The compat library no-ops below API 26; calling it is safe on Android 6. */
    private fun requestBrowsable(channelId: Long) {
        runCatching { TvContractCompat.requestChannelBrowsable(context, channelId) }
            .onFailure { logW("requestChannelBrowsable failed", it) }
    }

    /** The launcher renders OwnTV-authored copy; resolve it with the current locale at publish time. */
    private fun renderContext(): Context = AppLocale.wrap(context, localeStore.currentTag.value)

    private fun safeLogoUri(raw: String?): Uri? {
        val value = raw?.trim().orEmpty()
        return if (value.startsWith("http://") || value.startsWith("https://")) value.toUri() else null
    }

    /**
     * Writes the app's round launcher icon into the channel's [TvContractCompat.Channels.Logo] asset —
     * the image the launcher shows in the round badge at the start of the row. This is not a column:
     * the asset lives at `content://android.media.tv/channel/<id>/logo` and is the only app-controlled
     * source of the row icon. It must be [AppIcon.launcher], never [AppIcon.banner]: the banner is the
     * 16:9 app tile and looks wrong inside the row's circle. Failures are logged, never thrown: a TV
     * without a writable logo asset must still get its row.
     */
    private fun writeChannelLogo(channelId: Long) {
        if (channelId <= 0L) return
        val bitmap = channelLogoBitmap() ?: return
        val uri = TvContractCompat.buildChannelLogoUri(channelId)
        // The documented way to write Channels.Logo is an asset file opened "rw". PreviewChannelHelper
        // uses a plain output stream instead; vendor TvProviders implement one or the other, so try
        // both before giving up.
        val written = runCatching {
            resolver.openAssetFileDescriptor(uri, "rw")?.use { fd ->
                fd.createOutputStream()?.use { out -> bitmap.compress(Bitmap.CompressFormat.PNG, 100, out) } ?: false
            } ?: false
        }.getOrElse { false } || runCatching {
            resolver.openOutputStream(uri)?.use { out -> bitmap.compress(Bitmap.CompressFormat.PNG, 100, out) } ?: false
        }.getOrElse { false }
        bitmap.recycle()
        if (written) logD("channel logo written id=$channelId") else logW("channel logo write failed id=$channelId")
    }

    /**
     * The round launcher icon in the applied colour, drawn into a square bitmap with transparent
     * corners — the shape the TV launcher's row badge expects. Above API 26 the framework's
     * AdaptiveIconDrawable paints the adaptive icon; the extra circle only makes vendor implementations
     * that return unmasked layers round. Below API 26 there is no adaptive icon, so the same tile is
     * composed from [AppIcon.tile] and the flat mark.
     */
    private fun channelLogoBitmap(): Bitmap? {
        val icon = AppIconSwitcher.applied(context)
        val size = CHANNEL_LOGO_PX
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val launcher = runCatching { ContextCompat.getDrawable(context, icon.launcher) }.getOrNull()
        if (launcher != null) {
            launcher.setBounds(0, 0, size, size)
            launcher.draw(canvas)
        } else {
            val tile = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ContextCompat.getColor(context, icon.tile) }
            canvas.drawCircle(size / 2f, size / 2f, size / 2f, tile)
            val mark = runCatching { ContextCompat.getDrawable(context, icon.mark) }.getOrNull() ?: return null
            val inset = ((size * (1f - ADAPTIVE_ICON_MARK_SCALE)) / 2f).toInt()
            mark.setBounds(inset, inset, size - inset, size - inset)
            mark.draw(canvas)
        }
        // DST_IN keeps the icon and drops everything outside the circle, so the corners stay
        // transparent whichever mask the framework applied.
        canvas.drawCircle(
            size / 2f,
            size / 2f,
            size / 2f,
            Paint(Paint.ANTI_ALIAS_FLAG).apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN) },
        )
        return bitmap
    }

    private fun stableGroupId(key: String): Long {
        val digest = MessageDigest.getInstance("SHA-256").digest(key.toByteArray(Charsets.UTF_8))
        return ByteBuffer.wrap(digest, 0, 8).getLong()
    }

    private fun hex(value: Long): String = java.lang.Long.toHexString(value)
}
