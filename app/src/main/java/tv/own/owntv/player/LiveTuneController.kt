package tv.own.owntv.player

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.player.contentKey
import tv.own.owntv.core.sync.RutubeCaption
import tv.own.owntv.core.sync.UnavailableReason
import tv.own.owntv.core.settings.LiveBuffer
import tv.own.owntv.core.settings.LiveLatency
import tv.own.owntv.core.settings.SettingsRepository
import tv.own.owntv.core.settings.SourceOverrides
import tv.own.owntv.core.stalker.ReconnectUrlProvider
import tv.own.owntv.core.stalker.ResolvedPlayback
import tv.own.owntv.core.stalker.RuTubeUnavailableException
import tv.own.owntv.core.network.HttpClient
import tv.own.owntv.core.stalker.StreamUrlResolver

/** Everything a live tune hands the engine besides the URL. */
data class LiveRequest(
    val meta: MediaMeta,
    val userAgent: String?,
    val prerollSecs: Int?,
    val liveBuffer: LiveBuffer.Override?,
    /** Sidecar subtitles the feed advertises beside this stream (RuTube `captions[]`); empty for
     *  feeds that carry none. */
    val captions: List<RutubeCaption> = emptyList(),
)

/** Start [url] on the live ExoPlayer engine with everything [request] carries — a tune, or a Multiview tile. */
internal fun LivePreviewEngine.play(url: String, muted: Boolean, request: LiveRequest) = play(
    url,
    muted = muted,
    meta = request.meta,
    userAgent = request.userAgent,
    prerollSecsOverride = request.prerollSecs,
    liveBufferOverride = request.liveBuffer,
    captions = request.captions,
)

private const val RU_TUBE_RESOLVE_ATTEMPTS = 2
private const val RU_TUBE_RESOLVE_RETRY_MS = 600L

/** A channel zap can lose the first play/options race. Retry only a transient NETWORK answer once;
 *  subscription/blocking answers are definitive and must reach the user unchanged. */
internal suspend fun <T> withRuTubeNetworkRetry(
    isCurrent: () -> Boolean,
    onRetry: (attempt: Int) -> Unit,
    resolve: suspend () -> T?,
): T? {
    var attempt = 1
    while (true) {
        if (!isCurrent()) return null
        try {
            return resolve()
        } catch (e: RuTubeUnavailableException) {
            if (!isCurrent()) return null
            if (e.unavailable.reason != UnavailableReason.NETWORK || attempt >= RU_TUBE_RESOLVE_ATTEMPTS) throw e
            onRetry(attempt + 1)
            delay(RU_TUBE_RESOLVE_RETRY_MS)
            attempt++
        }
    }
}

/**
 * One live channel from "tune" to "playing" or "gave up".
 *
 * This is the orchestration the television's `LiveViewModel` and the phone's `LiveTuner` each carried
 * in their own ~600 lines, and which had drifted apart: the tune budget ([LiveLadder]) and its
 * "Give up after" alarm, resolution, one automatic fresh retry and the watchdog. The app
 * keeps only presentation — which channel is on screen, the HUD, history.
 *
 * The app plays live on one engine, [LivePreviewEngine]: each RuTube tune resolves one HLS URL,
 * opens it once, retries the channel at most once automatically before a picture, and then shows the
 * failure if nothing is left to try.
 *
 * **Every tune is one job, and a newer one cancels it** ([launch]). Two quick picks can no longer
 * finish in the wrong order.
 *
 * Everything is main-thread: [scope] must be a Main-dispatched scope, as the engine requires.
 */
class LiveTuneController(
    private val scope: CoroutineScope,
    private val engine: LivePreviewEngine,
    private val host: Host,
) {

    /** What the controller needs from outside the engine. [CoreHost] is the one the app uses. */
    interface Host {
        /** The one built-in RuTube source. */
        suspend fun sourceOf(sourceId: Long): SourceEntity
        suspend fun resolve(cmd: String): String?
        /** URL and sidecars from one RuTube `play/options` answer. */
        suspend fun resolvePlayback(cmd: String): ResolvedPlayback? {
            val url = resolve(cmd) ?: return null
            return ResolvedPlayback(url, captions(cmd))
        }
        /** Sidecar subtitles the feed advertises beside a resolved stream (RuTube `captions[]`);
         *  empty when the feed advertises none. */
        suspend fun captions(cmd: String): List<RutubeCaption> = emptyList()
        /** Settings → "Give up on a channel after", in seconds; 0 is Never. */
        suspend fun globalBudgetSecs(): Int
        fun meta(channel: ChannelEntity): MediaMeta
        /** Mirror a ladder decision into the user-visible playback error log. */
        fun recordLadderEvent(reason: PlayerFailureReason, detail: String)
        fun nowMs(): Long = android.os.SystemClock.elapsedRealtime()
        /** Whether the TV currently has validated internet; null when the host cannot tell. */
        fun isOnline(): Boolean? = null
    }

    private val _liveOnExo = MutableStateFlow(false)

    /**
     * Whether the controller is holding the engine for a full-screen stream — true from [start] (or
     * [expectPromotion] on a promoted preview) until [detach] or [stop]. False while the engine is the
     * preview pane's, or idle. The pane must not re-tune or re-mute the stream while this is true.
     */
    val liveOnExo: StateFlow<Boolean> = _liveOnExo.asStateFlow()

    private data class RestoreTarget(
        val channel: ChannelEntity,
        val source: SourceEntity,
        val fullscreen: Boolean,
        val muted: Boolean,
    )

    /**
     * The last channel actually handed to the engine, kept while it is merely backgrounded so a
     * foreground return can re-enter the fresh-resolve pipeline instead of replaying an expired
     * signed URL from the saved request.
     */
    private var restoreTarget: RestoreTarget? = null

    init {
        engine.onEngineStopped = ::handleEngineStopped
        engine.onForegroundRestore = ::restoreAfterBackground
        engine.onBackgroundRestoreDiscarded = { restoreTarget = null }
    }

    /** Lifecycle, memory pressure and Multiview can stop the shared engine directly. Drop every
     *  controller-owned marker then, otherwise a later preview is rejected as if fullscreen still
     *  owned the player. A background stop keeps [restoreTarget] for [restoreAfterBackground]. */
    private fun handleEngineStopped(cause: EngineStopCause) {
        tuneJob?.cancel()
        previewJob?.cancel()
        cancelLadderJobs()
        previewRequest = previewRequest.invalidate()
        current = null
        _liveOnExo.value = false
        if (cause == EngineStopCause.BACKGROUND) {
            // The engine snapshot already carries "was playing"; keep the target for the return.
        } else {
            restoreTarget = null
            setReconnect(null)
        }
    }

    /**
     * The app came back to the foreground while the engine held a backgrounded channel. Re-tune it
     * through [start]/[preview] so RuTube mints a fresh URL and the tune keeps its watchdog, retry
     * budget and error-log entry. Returns false when this controller has nothing to restore.
     */
    private fun restoreAfterBackground(): Boolean {
        if (engine.released) return false
        if (scope.coroutineContext[Job]?.isActive != true) return false
        val target = restoreTarget ?: return false
        if (target.fullscreen) {
            launch { start(target.channel, target.source, autoStart = true) }
        } else {
            preview(target.channel, target.muted)
        }
        return true
    }

    private val recall = ChannelRecall()

    /** The channel watched before the one on screen — the "previous channel" key's target. The app
     *  still vets it (profile, playlists, adult filter) before tuning it. */
    val previousChannel: StateFlow<ChannelEntity?> = recall.previous

    /** The channel this controller is tuning or playing full-screen; null when it is not driving one. */
    private var current: ChannelEntity? = null

    private val ladder = LiveLadder()
    private var armedBudgetMs: Long = LiveLadder.NO_BUDGET
    private var tuneStartedAtMs = 0L
    private var openingStage: String? = null
    private var resolveStartedAtMs = 0L
    private var resolveMs: Long? = null
    private var resolveOutcome: String? = null

    private var tuneJob: Job? = null
    private var previewJob: Job? = null
    private var exoResolveJob: Job? = null
    private var exoWatchJob: Job? = null
    private var deadlineJob: Job? = null

    /** Whether this tune already spent its one automatic fresh re-tune (see [TuneAutoRetry]). Reset in [arm]. */
    private var autoRetuned = false

    /** Whether this tune has already reached its terminal failure. A late watchdog handover after
     *  abandon() must not file a second LIVE_NO_FALLBACK for the same tune. Reset in [arm]. */
    private var tuneAbandoned = false

    /** Whether this tune came from automatic startup/restore and may wait out the TV's network bring-up. */
    private var autoStartTune = false
    private var autoStartRetries = 0
    private var autoStartDeadlineAtMs = 0L

    /** Whether the engine is sitting on its error state for the stream it holds. */
    private val engineFailed: Boolean get() = engine.state.value == LivePreviewEngine.State.ERROR

    // --- Entry points -----------------------------------------------------------------------------

    /**
     * Run [block] as the one tune in flight, cancelling whichever was running. Every
     * playback-changing entry point of an app goes through here — a tune, a retune at the live edge —
     * so the last thing asked for is the thing that happens.
     */
    fun launch(block: suspend LiveTuneController.() -> Unit): Job {
        tuneJob?.cancel()
        return scope.launch { block() }.also { tuneJob = it }
    }

    /**
     * Route [channel], arm its ladder and start the engine. Called from inside [launch].
     *
     * [resolved] is a URL already resolved for this tune; it is used directly instead of
     * resolving the same channel again.
     */
    suspend fun start(
        channel: ChannelEntity,
        source: SourceEntity,
        resolved: String? = null,
        /** Automatic startup/restore: keep retrying through the TV's network bring-up instead of
         *  showing the error on the first transient NETWORK answer. */
        autoStart: Boolean = false,
    ) {
        previewJob?.cancel()
        previewRequest = previewRequest.invalidate()
        cancelLadderJobs()
        current = channel
        recall.onWatched(channel)
        engineLog("tune '${channel.name}' -> ExoPlayer")
        arm(channel, source, autoStart)
        startOnExo(channel, source, resolved)
    }

    /** The focus preview currently resolving, and whether it has reached the engine. */
    private var previewRequest = PreviewRequestState()

    /**
     * The user is opening [channel] full screen. When the engine is already previewing it, say so at
     * once, before the full-screen player is first drawn: it then shows the engine's surface from the
     * start instead of building another one and swapping it out when [start] gets there. Measured on a
     * 4K channel: ~4 s of black on opening before this existed. [start] sets this again in any case.
     */
    fun expectPromotion(channel: ChannelEntity) {
        if (previewRequest.isCommitted(channel.id) && engineHasChannel(channel) && !engineFailed) {
            _liveOnExo.value = true
        }
    }

    /**
     * The preview pane: play [channel] on the engine, muted or not, with no ladder.
     *
     * Never while promoted to full-screen — a late preview would re-mute the full-screen stream.
     */
    fun preview(channel: ChannelEntity, muted: Boolean) {
        if (_liveOnExo.value) {
            // A live full-screen tune still owns the engine. A null URL means some external stop path
            // (background, Multiview, relaunch) bypassed detach(); clear that stale ownership so the pane
            // can start again instead of silently dropping every later focus.
            if (current != null && engine.currentUrl != null) return
            current = null
            _liveOnExo.value = false
        }
        val req = previewRequest.begin(channel.id)
        previewRequest = req
        val generation = req.generation
        previewJob?.cancel()
        previewJob = scope.launch {
            val source = host.sourceOf(channel.sourceId)
            currentCoroutineContext().ensureActive()
            if (!previewRequest.isCurrent(generation, channel.id) || _liveOnExo.value) return@launch
            // An engine sitting on this channel's ERROR must be reopened, not unmuted: committing
            // the preview would leave the failure on screen and make the next OK take the
            // "preview had already failed" path instead of retrying the stream.
            if (engineHasChannel(channel) && !engineFailed) {
                engine.setMuted(muted)
                restoreTarget = RestoreTarget(channel, source, fullscreen = false, muted = muted)
                previewRequest = previewRequest.commit()
                return@launch
            }
            val resolved = try {
                host.resolvePlayback(channel.streamUrl)
            } catch (e: RuTubeUnavailableException) {
                if (previewRequest.isCurrent(generation, channel.id)) reportRuTubeUnavailable(channel, e)
                return@launch
            } ?: return@launch
            currentCoroutineContext().ensureActive()
            if (!previewRequest.isCurrent(generation, channel.id) || _liveOnExo.value || engine.released) return@launch
            // No suspension from here through engine.play: the recorded identity must describe the
            // channel actually handed to the player, never a cancelled resolve/caption lookup.
            setReconnect(channel)
            engine.play(resolved.url, muted, request(channel, source, resolved.captions))
            notePlayResult(channel)
            restoreTarget = RestoreTarget(channel, source, fullscreen = false, muted = muted)
            previewRequest = previewRequest.commit()
        }
    }

    /**
     * Tune [channel] into a Multiview tile's own [engine] — same URL, headers, overrides and resolution
     * as a full-screen tune, so the grid can never drift from it. No ladder: a tile that fails
     * shows its failure.
     */
    suspend fun playTile(
        engine: LivePreviewEngine,
        channel: ChannelEntity,
        muted: Boolean,
        isCurrent: () -> Boolean = { true },
    ) {
        if (engine.released) return
        currentCoroutineContext().ensureActive()
        if (!isCurrent()) return
        val source = host.sourceOf(channel.sourceId)
        currentCoroutineContext().ensureActive()
        if (!isCurrent() || engine.released) return
        val playback = try {
            host.resolvePlayback(channel.streamUrl) ?: return
        } catch (e: RuTubeUnavailableException) {
            if (isCurrent()) reportRuTubeUnavailable(channel, e, engine)
            return
        }
        currentCoroutineContext().ensureActive()
        if (!isCurrent() || engine.released) return
        val captions = playback.captions
        currentCoroutineContext().ensureActive()
        // Resolution and caption lookup both suspend. The tile may have been cleared, refilled or
        // released while they ran; only the still-current generation may touch its engine.
        if (!isCurrent() || engine.released) return
        // Tiles have no tune controller of their own; keep their reconnect/background restore on
        // fresh URLs too, since the signed RuTube link expires while the TV sleeps.
        engine.reconnectUrlProvider = ReconnectUrlProvider {
            runCatching { host.resolve(channel.streamUrl) }.getOrNull()
        }
        engine.play(playback.url, muted, request(channel, source, captions))
    }

    /**
     * Stop driving the channel but leave the stream playing — leaving full-screen for the Live screen,
     * where the pane re-takes the engine as a preview. Watchers and the alarm stand down: a preview has
     * no ladder.
     */
    fun detach() {
        previewJob?.cancel()
        previewRequest = previewRequest.invalidate()
        tuneJob?.cancel()
        cancelLadderJobs()
        current = null
        _liveOnExo.value = false
        // The stream keeps playing for the preview pane; a later background restores it as preview.
        restoreTarget = restoreTarget?.copy(fullscreen = false, muted = false)
    }

    /** Stop the engine (the preview, or a stream [detach] left playing). */
    fun stopExo() {
        previewJob?.cancel()
        previewRequest = previewRequest.invalidate()
        exoResolveJob?.cancel()
        exoWatchJob?.cancel()
        current = null
        _liveOnExo.value = false
        setReconnect(null)
        engine.stop()
    }

    /**
     * Stop only the preview request/stream. A full-screen tune promoted on the same engine
     * ([_liveOnExo]) is left alone. Does nothing when the preview is already idle, so stepping
     * focus across the list does not log an engine stop on every press.
     */
    fun stopPreviewStream() {
        if (_liveOnExo.value) return
        val hadWork = previewJob?.isActive == true ||
            engine.currentUrl != null ||
            engine.state.value != LivePreviewEngine.State.IDLE
        previewJob?.cancel()
        previewRequest = previewRequest.invalidate()
        if (!hadWork) return
        current = null
        setReconnect(null)
        engine.stop()
    }

    /** Cancel the tune in flight, from outside [launch]. */
    fun cancelTune() {
        tuneJob?.cancel()
    }

    /** Stop everything: the engine, every watcher, the give-up alarm and the reconnect link. */
    fun stop() {
        cancelTune()
        previewJob?.cancel()
        previewRequest = previewRequest.invalidate()
        cancelLadderJobs()
        current = null
        _liveOnExo.value = false
        setReconnect(null)
        engine.stop()
    }

    // --- Engine -----------------------------------------------------------------------------------

    /**
     * Open [channel] on ExoPlayer and watch it. If the engine already holds this channel — the preview
     * the user just pressed OK on — it is promoted (unmuted) instead of rebuilt.
     */
    private suspend fun startOnExo(
        channel: ChannelEntity,
        source: SourceEntity,
        resolved: String? = null,
        /** Skip the "promote the engine already holding this channel" shortcut: an automatic re-tune
         *  must resolve again and replay, like picking the channel from the list a second time. */
        forceFresh: Boolean = false,
    ) {
        _liveOnExo.value = true
        startOnExoStalker(channel, source, resolved, forceFresh)
    }

    private suspend fun startOnExoStalker(
        channel: ChannelEntity,
        source: SourceEntity,
        resolved: String?,
        forceFresh: Boolean = false,
    ) {
        // An engine sitting on this channel's ERROR is replayed, not promoted, or a retry would only
        // re-present the failure that is already on screen. Falling through also re-mints the signed
        // URL, which is what a RuTube retry needs anyway.
        if (resolved == null && !forceFresh && engineHasChannel(channel) && !engineFailed) {
            engine.setMuted(false) // promote the preview that already holds this command
            restoreTarget = RestoreTarget(channel, source, fullscreen = true, muted = false)
            setReconnect(channel)
            watchExo(channel, source)
            return
        }
        // An automatic re-tune is called from inside the resolve job it replaces, so don't cancel
        // that job underneath ourselves — only a stale job from an earlier step.
        val running = currentCoroutineContext()[Job]
        exoResolveJob?.takeIf { it !== running }?.cancel()
        engine.releaseDecoderForUhd()
        openingStage = "resolve"
        resolveStartedAtMs = host.nowMs()
        resolveMs = null
        resolveOutcome = "pending"
        if (resolved != null) {
            // Already minted by this tune: only the sidecars still need looking up.
            val captions = host.captions(channel.streamUrl)
            currentCoroutineContext().ensureActive()
            if (!isCurrent(channel)) return
            resolveOutcome = "ready"
            resolveMs = (host.nowMs() - resolveStartedAtMs).coerceAtLeast(0L)
            playExoStalker(channel, source, resolved, captions)
            return
        }
        // Detached: minting is a network call, and a ladder step that got here from a watcher must not
        // die with that watcher when [watchExo] replaces it.
        exoResolveJob = scope.launch {
            resolveExoStalker(channel, source)
        }
    }

    private suspend fun resolveExoStalker(channel: ChannelEntity, source: SourceEntity) {
        val playback = try {
            withRuTubeNetworkRetry(
                isCurrent = { isCurrent(channel) },
                onRetry = { attempt ->
                    engineLog("'${channel.name}' — RuTube play/options NETWORK; retry $attempt/$RU_TUBE_RESOLVE_ATTEMPTS")
                },
            ) { host.resolvePlayback(channel.streamUrl) }
        } catch (e: RuTubeUnavailableException) {
            if (!isCurrent(channel)) return
            resolveMs = (host.nowMs() - resolveStartedAtMs).coerceAtLeast(0L)
            resolveOutcome = "unavailable:${e.unavailable.reason.name}"
            val reason = e.unavailable.reason
            // An automatic startup/restore tune waits through the TV's network bring-up (and a
            // provider-side NETWORK burst) for the whole startup budget instead of failing at 1.2 s.
            if (reason == UnavailableReason.NETWORK && autoStartTune) {
                if (scheduleAutoStartRetry(channel, source, "RuTube play/options NETWORK")) return
                if (!isCurrent(channel)) return
                deadlineJob?.cancel()
                exoWatchJob?.cancel()
                reportRuTubeUnavailable(channel, e)
                return
            }
            // A transient NETWORK answer from play/options comes in short bursts; one paused fresh
            // resolve (a new request, like picking the channel again) rides a burst out. The tune's
            // alarm stays armed, so "Give up after" still bounds the whole wait.
            if (reason == UnavailableReason.NETWORK && TuneAutoRetry.shouldRetry(
                    trigger = TuneAutoRetry.Trigger.RESOLVE_NETWORK,
                    alreadyRetried = autoRetuned,
                    budgetExpired = ladder.expired(host.nowMs()),
                    current = isStillExo(channel),
                )
            ) {
                autoRetuned = true
                engineLog("'${channel.name}' — RuTube play/options NETWORK; retrying the channel once in ${TuneAutoRetry.RESOLVE_PAUSE_MS}ms")
                delay(TuneAutoRetry.RESOLVE_PAUSE_MS)
                if (!isCurrent(channel)) return
                startOnExo(channel, source, forceFresh = true)
                return
            }
            deadlineJob?.cancel()
            exoWatchJob?.cancel()
            reportRuTubeUnavailable(channel, e)
            return
        }
        if (!isCurrent(channel)) return // zapped away while minting
        currentCoroutineContext().ensureActive()
        resolveMs = (host.nowMs() - resolveStartedAtMs).coerceAtLeast(0L)
        resolveOutcome = if (playback == null) "null" else "ready"
        if (playback == null) return
        playExoStalker(channel, source, playback.url, playback.captions)
    }

    private fun retryDeadlineReached(nowMs: Long): Boolean =
        ladder.expired(nowMs) || (autoStartTune && nowMs >= autoStartDeadlineAtMs)

    /** Whether the opening failure currently shown by the engine is a connectivity failure. */
    private fun engineFailureIsNetwork(): Boolean {
        if (engine.lastErrorIsNetwork) return true
        val info = engine.errorInfo.value ?: return false
        if (info.reason == PlayerFailureReason.NETWORK) return true
        val raw = info.raw?.lowercase().orEmpty()
        return "unknownhost" in raw || "unable to resolve host" in raw ||
            "no address associated" in raw || "network is unreachable" in raw ||
            "failed to connect" in raw || "unable to connect" in raw
    }

    /**
     * Wait before the next automatic startup attempt. While the TV reports no validated network,
     * poll until it comes up (or the startup grace runs out); once online — or when the host cannot
     * tell — honour the widening delay so a provider-side burst is not hammered.
     */
    private suspend fun waitForAutoStartRetry(channel: ChannelEntity, delayMs: Long): Boolean {
        while (isCurrent(channel)) {
            val now = host.nowMs()
            val left = autoStartDeadlineAtMs - now
            if (left <= 0L) return false
            if (host.isOnline() == false) {
                delay(minOf(TuneAutoRetry.AUTO_START_NETWORK_POLL_MS, left))
                continue
            }
            val wait = minOf(delayMs, left)
            if (wait > 0L) delay(wait)
            if (!isCurrent(channel)) return false
            if (host.nowMs() >= autoStartDeadlineAtMs) return false
            if (host.isOnline() == false) continue
            return true
        }
        return false
    }

    /** Schedule one fresh resolve for an automatic startup/restore tune, or false when out of time. */
    private suspend fun scheduleAutoStartRetry(channel: ChannelEntity, source: SourceEntity, reason: String): Boolean {
        if (!autoStartTune || !isCurrent(channel)) return false
        if (retryDeadlineReached(host.nowMs())) return false
        autoStartRetries++
        val delayMs = TuneAutoRetry.autoStartRetryDelayMs(autoStartRetries)
        engineLog(
            "'${channel.name}' — $reason; waiting for the network and retrying automatically " +
                "(startup attempt $autoStartRetries in ${delayMs}ms)",
        )
        if (!waitForAutoStartRetry(channel, delayMs)) return false
        if (!isCurrent(channel)) return false
        startOnExo(channel, source, forceFresh = true)
        return true
    }

    private fun playExoStalker(channel: ChannelEntity, source: SourceEntity, url: String, captions: List<RutubeCaption>) {
        openingStage = null
        setReconnect(channel)
        engine.play(url, muted = false, request(channel, source, captions))
        restoreTarget = RestoreTarget(channel, source, fullscreen = true, muted = false)
        notePlayResult(channel)
        watchExo(channel, source)
    }

    // --- Watcher ----------------------------------------------------------------------------------

    private fun watchExo(channel: ChannelEntity, source: SourceEntity) {
        exoWatchJob?.cancel()
        exoWatchJob = scope.launch {
            LiveExoWatchdog(
                engine,
                // A watchdog outlives the tune that armed it; firing after that would stop a stream
                // nobody complained about.
                stillOurs = { isStillExo(channel) },
                handOver = { reason -> handleTuneFailure(channel, source, reason) },
                onOpened = ::standDownAlarm,
                // A provider back-off is a wait OwnTV agreed to; it is not charged to the budget.
                postponeDeadline = { ladder.postponeDeadline(it) },
                log = ::engineLog,
            ).watch(channel.name)
        }
    }

    // --- The ladder -------------------------------------------------------------------------------

    private suspend fun arm(channel: ChannelEntity, source: SourceEntity, autoStart: Boolean) {
        autoRetuned = false
        tuneAbandoned = false
        autoStartTune = autoStart
        autoStartRetries = 0
        tuneStartedAtMs = host.nowMs()
        openingStage = null
        resolveStartedAtMs = 0L
        resolveMs = null
        resolveOutcome = null
        val secs = SourceOverrides.liveTuneTimeoutSecsOf(source) ?: host.globalBudgetSecs()
        armedBudgetMs = if (secs <= 0) LiveLadder.NO_BUDGET else secs * 1000L
        autoStartDeadlineAtMs = tuneStartedAtMs + TuneAutoRetry.autoStartWaitMs(armedBudgetMs)
        // A resolver URL (RuTube) has a single ExoPlayer attempt; only the budget and ownership remain.
        ladder.arm(channel.streamUrl, budgetMs = armedBudgetMs, nowMs = host.nowMs())
        startAlarm(channel)
    }

    /**
     * The alarm behind "Give up after", so the budget bounds the black screen rather than only the
     * decision to climb another rung: a rung entered at 24 s with a 35 s timeout of its own would
     * otherwise run to 59 s. The deadline is re-read on each pass, so a postponement moves the alarm.
     * A channel that opens stands the alarm down — later stalls belong to the watchdog.
     */
    private fun startAlarm(channel: ChannelEntity) {
        deadlineJob?.cancel()
        deadlineJob = scope.launch {
            while (ladder.owns(channel.streamUrl)) {
                val left = (ladder.deadlineAt() ?: return@launch) - host.nowMs()
                if (left <= 0) break
                delay(left)
            }
            // Both gates matter: the ladder can still own a channel the user walked away from, and this
            // alarm stops the engine.
            if (!ladder.owns(channel.streamUrl)) return@launch
            if (!isStillExo(channel)) return@launch
            val detail = "no picture within ${armedBudgetMs / 1000}s of tuning"
            engineLog("'${channel.name}' — giving up: $detail")
            exoWatchJob?.cancel()
            exoResolveJob?.cancel()
            abandon(channel, detail, outcome = "timeout")
        }
    }

    private fun standDownAlarm() {
        deadlineJob?.cancel()
        deadlineJob = null
    }

    /**
     * The tune failed before the channel showed a picture. A channel that has not shown a picture yet
     * earns one fresh re-tune — the same thing a viewer does by zapping to a neighbour and back: a new
     * resolve (fresh signed URL) and a new engine.play. Bounded to once per tune and by the same
     * "Give up after" budget; a channel that already played, or whose content was proven unplayable,
     * is left alone.
     */
    private suspend fun handleTuneFailure(channel: ChannelEntity, source: SourceEntity, reason: String) {
        if (tuneAbandoned) return // a second handover for the same tune is already decided
        if (!ladder.owns(channel.streamUrl)) return // a newer tune owns the channel now
        val nowMs = host.nowMs()
        // ExoPlayer played this channel, then found its content unplayable (not a connection problem).
        // The opening budget is long spent by then: give the retry/abandon a fresh one.
        if (_liveOnExo.value && engine.contentBroken) {
            ladder.restartDeadline(nowMs, armedBudgetMs)
            autoStartDeadlineAtMs = nowMs + TuneAutoRetry.autoStartWaitMs(armedBudgetMs)
        }
        val outOfTime = retryDeadlineReached(nowMs)
        val openingNetworkFailure = autoStartTune && !engine.playedThisTune && !engine.contentBroken &&
            (engineFailureIsNetwork() || host.isOnline() == false)
        if (openingNetworkFailure && isStillExo(channel) && !outOfTime) {
            if (scheduleAutoStartRetry(channel, source, "network error before the first frame")) return
            if (!isCurrent(channel) || !ladder.owns(channel.streamUrl)) return
        }
        val retryExpired = retryDeadlineReached(host.nowMs())
        if (TuneAutoRetry.shouldRetry(
                trigger = TuneAutoRetry.Trigger.OPEN_FAILED,
                alreadyRetried = autoRetuned,
                budgetExpired = retryExpired,
                current = isStillExo(channel),
                playedThisTune = engine.playedThisTune,
                contentBroken = engine.contentBroken,
            )
        ) {
            autoRetuned = true
            engineLog("'${channel.name}' — $reason; retrying the channel once")
            startOnExo(channel, source, forceFresh = true)
            return
        }
        val detail = if (outOfTime || retryExpired) "$reason — gave up after ${armedBudgetMs / 1000}s" else reason
        // ExoPlayer is still reconnecting a channel that played. Abandoning here sets its gaveUp flag,
        // which stops those reconnects: measured on an upstream outage of ~50s with the link still up
        // (so no "network restored" to resume on), the next connect failure left a black screen until
        // the user pressed Retry. The engine reports "Lost connection" itself once its ladder is spent.
        if (_liveOnExo.value && engine.stillReconnecting) {
            engineLog("'${channel.name}' — no fallback left ($detail); leaving ExoPlayer's own reconnects running")
            return
        }
        engineLog("'${channel.name}' — no fallback left ($detail)")
        abandon(channel, detail)
    }

    /**
     * Put the failure on screen: a stream that delivers no segment produces no frame AND no error, so
     *  the honest answer is written by whoever decided to stop trying.
     *
     * The persisted event carries the failed URL and the opening snapshot with it. This line also goes
     * to the diagnostics ring, but that ring rotates away days before a user exports a report — an
     * entry that says only "never opened it" cannot say whether the open hung in resolve, on the
     * network, or on an empty buffer, which is exactly what the next report needs to distinguish.
     */
    private fun abandon(channel: ChannelEntity, detail: String, outcome: String = "no_fallback") {
        if (tuneAbandoned) return
        tuneAbandoned = true
        // The tune is decided. The alarm exists to make exactly this decision, so leaving it armed
        // files a second LIVE_NO_FALLBACK for the same tune when the budget runs out later (seen in a
        // mailed report: the watchdog gave up at 6 s, the 30 s alarm repeated it 24 s after).
        standDownAlarm()
        val snapshot = logOpeningTerminal(channel, outcome)
        // The URL the ladder spent itself on. The ring's play() line that names it has rotated out of
        // the mailed report minutes after the failure, and the opening snapshot deliberately carries
        // no URL — without it here a provider 404 is a channel name with nothing to look up.
        val url = engine.currentUrl ?: channel.streamUrl
        host.recordLadderEvent(
            PlayerFailureReason.LIVE_NO_FALLBACK,
            "'${channel.name}': $detail — url=${HttpClient.redactUrl(url)} — $snapshot",
        )
        engine.abandon("'${channel.name}': $detail")
    }

    /** The terminal opening snapshot as one log line, for the engine ring and the persisted event. */
    private fun logOpeningTerminal(channel: ChannelEntity, outcome: String): String {
        val now = host.nowMs()
        val elapsedMs = if (tuneStartedAtMs > 0L) (now - tuneStartedAtMs).coerceAtLeast(0L) else 0L
        val postponedMs = if (armedBudgetMs > 0L) (elapsedMs - armedBudgetMs).coerceAtLeast(0L) else 0L
        val snapshot = engine.openingDiagnostics(
            outcome = outcome,
            stage = openingStage,
            resolveOutcome = resolveOutcome,
            resolveMs = resolveMs,
            elapsedMs = elapsedMs,
            budgetMs = armedBudgetMs,
            postponedMs = postponedMs,
        )
        val line = snapshot.line()
        engineLog("'${channel.name}' $line")
        return line
    }

    private fun cancelLadderJobs() {
        exoResolveJob?.cancel()
        exoWatchJob?.cancel()
        deadlineJob?.cancel()
    }

    // --- Small helpers ----------------------------------------------------------------------------

    private fun isCurrent(channel: ChannelEntity): Boolean = current?.id == channel.id

    /**
     * Say when a tune never reached LOADING. The watchdog would then read whatever ERROR the previous
     * tune left, wrap it again and hand it back as this tune's cause — the nested "error before first
     * frame" chain in the reports. One line at the play() that failed to take names the real problem.
     */
    private fun notePlayResult(channel: ChannelEntity) {
        val state = engine.state.value
        if (state == LivePreviewEngine.State.LOADING) return
        val error = engine.errorInfo.value?.raw
        engineLog("'${channel.name}' — play() did not start loading: state=$state tune=#${engine.tuneNumber} error=${error ?: "-"}")
    }

    /** The engine's metadata is written by the same [play] call that loads the URL, so it cannot
     *  get ahead of a cancelled resolve. */
    private fun engineHasChannel(channel: ChannelEntity): Boolean =
        engine.currentUrl != null && engine.currentMeta.value.contentKey == contentKey(channel.remoteId)

    private fun reportRuTubeUnavailable(
        channel: ChannelEntity,
        error: RuTubeUnavailableException,
        target: LivePreviewEngine = engine,
    ) {
        val reason = error.unavailable.reason.name
        engineLog("'${channel.name}' — RuTube refused playback: $reason")
        // A full-screen tune stops here without reaching abandon(), so persist the failure for
        // "Error log" explicitly. Preview/tile failures stay out: browsing the channel list would
        // otherwise fill the journal with streams the user never opened.
        if (_liveOnExo.value && target === engine) {
            host.recordLadderEvent(
                PlayerFailureReason.LIVE_NO_FALLBACK,
                "'${channel.name}': RuTube play/options $reason — url=${HttpClient.redactUrl(channel.streamUrl)}",
            )
        }
        target.reportFailure(
            failure = PlaybackFailure.RuTubeUnavailable(error.unavailable),
            info = ErrorInfo(null, null, "RuTube play/options: $reason"),
            meta = host.meta(channel),
        )
    }

    private fun isStillExo(channel: ChannelEntity): Boolean = _liveOnExo.value && isCurrent(channel)

    /** Install the source's reconnect URL provider while a channel plays, so a mid-session stream
     *  death can request a fresh URL instead of replaying an expired one; cleared otherwise. */
    private fun setReconnect(channel: ChannelEntity?) {
        if (channel == null) {
            engine.reconnectUrlProvider = null
            return
        }
        engine.reconnectUrlProvider =
            ReconnectUrlProvider {
                runCatching { host.resolve(channel.streamUrl) }
                    .onFailure { android.util.Log.w(ENGINE_TAG, "stalker reconnect re-resolve failed '${channel.name}'", it) }
                    .getOrNull()
            }
    }

    private fun request(
        channel: ChannelEntity,
        source: SourceEntity,
        captions: List<RutubeCaption> = emptyList(),
    ) = LiveRequest(
        meta = host.meta(channel),
        userAgent = source.userAgent,
        prerollSecs = source.livePrerollSecs.takeIf { it >= 0 },
        liveBuffer = source.liveLatencyMode?.let { mode ->
            LiveBuffer.Override(LiveBuffer.effectiveSeconds(LiveLatency.fromName(mode), source.liveLatencyCustomSecs))
        },
        captions = captions,
    )

    /** Routing decisions go to logcat unconditionally (`adb logcat -s LiveEngine`) and to the
     *  diagnostics ring. Channel names only — never a stream URL. */
    private fun engineLog(message: String) {
        android.util.Log.i(ENGINE_TAG, message)
        LiveDiagnosticsLog.event("engine: $message")
    }

    /**
     * The [Host] the app uses: the settings store, the source row and URL resolution through
     * [StreamUrlResolver]. [label] is the line under the channel name (the television's "#123").
     */
    class CoreHost(
        private val context: Context,
        private val settings: SettingsRepository,
        private val resolver: StreamUrlResolver,
        private val connectivity: tv.own.owntv.core.network.ConnectivityObserver,
        private val label: (ChannelEntity) -> String? = { null },
    ) : Host {
        override suspend fun sourceOf(sourceId: Long): SourceEntity =
            tv.own.owntv.core.repository.BuiltInSource.current

        override fun isOnline(): Boolean = connectivity.isOnlineNow()

        override suspend fun resolve(cmd: String): String? =
            try {
                resolver.resolve(cmd)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: RuTubeUnavailableException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.w(ENGINE_TAG, "stalker resolve failed", e)
                null
            }

        override suspend fun resolvePlayback(cmd: String): ResolvedPlayback? =
            try {
                resolver.resolvePlayback(cmd)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: RuTubeUnavailableException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.w(ENGINE_TAG, "stalker resolve failed", e)
                null
            }

        override suspend fun captions(cmd: String): List<RutubeCaption> =
            try {
                resolver.resolveCaptions(cmd)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.w(ENGINE_TAG, "captions resolve failed", e)
                emptyList()
            }

        // Waits for the settings snapshot, so a tune started at a cold start — Last-channel autoplay —
        // is budgeted by the stored settings, never by defaults.
        override suspend fun globalBudgetSecs(): Int = PlaybackSettings.await(settings).liveTuneTimeoutSecs

        override fun meta(channel: ChannelEntity): MediaMeta = MediaMeta(
            title = channel.name,
            subtitle = label(channel),
            logoUrl = channel.logoUrl,
            contentKey = contentKey(channel.remoteId),
        )

        override fun recordLadderEvent(reason: PlayerFailureReason, detail: String) =
            PlaybackErrorLog.event(
                context = context,
                engine = "ExoPlayer",
                reason = reason,
                detail = detail,
            )
    }

    companion object {
        /** Tag for the engine decisions, so a support log can be filtered to just them. */
        const val ENGINE_TAG = "LiveEngine"
    }
}
