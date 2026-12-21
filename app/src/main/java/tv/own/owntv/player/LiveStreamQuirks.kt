package tv.own.owntv.player

import java.util.concurrent.ConcurrentHashMap

/**
 * Live-stream quirks learned at runtime by the live engine.
 *
 * Everything here is **in-memory for the session only** — so a provider that fixes its panel is back
 * to stock behaviour after the next app start. Keyed by `host:port` where the lesson is panel-wide.
 *
 * Tracked here:
 *
 *  1. **A CDN that blocklists the default User-Agent.** A WAF can refuse player identities by name;
 *     once the engine has been refused this way we remember it so every later channel there starts
 *     under [tv.own.owntv.core.network.HttpClient.FALLBACK_USER_AGENT].
 *  2. **A stream whose pre-buffer threshold it can never satisfy** — reopened without a pre-roll.
 *  3. **The panel's own refusal wording**, kept verbatim for the error screen.
 */
object LiveStreamQuirks {

    /**
     * How many distinct live segments a provider must refuse before we stop trying on this load.
     *
     * Two, not one: a single 403 can be a genuine one-off (a segment rolled out of the window mid-flight),
     * and the load-error policy already absorbs that with one quick retry. Two *different* segments
     * refused in the same load is the signature of a URL-signing scheme Media3 structurally cannot
     * satisfy — it can only re-issue the identical URL it resolved from the playlist snapshot, so once
     * a token has aged out the channel can never recover; every further attempt just costs the user
     * another dead spinner. At that count the engine flags the load, the watchdog hands the tune to the
     * ladder, and a panel-wide lesson is recorded for the support log.
     */
    const val REFUSALS_BEFORE_HANDOFF = 2

    /** HTTP statuses a panel uses to refuse a segment outright. Never worth hammering the same URL for. */
    fun isEdgeRefusal(responseCode: Int): Boolean =
        responseCode == 403 || responseCode == 404 || responseCode == 410

    /**
     * Statuses a WAF uses to refuse a request on *who is asking* rather than what was asked for — worth
     * one retry under a different identity before the stream is written off.
     *
     * `403` is a CDN entry refusal that is often transient; `503` is a challenge variant. Only ever
     * consulted **before the first frame** (see the caller): once a channel has played, a mid-stream
     * `403` is a stale segment token, which is [isEdgeRefusal]'s business and a new UA cannot help it.
     */
    fun isIdentityRefusal(responseCode: Int): Boolean = responseCode == 403 || responseCode == 503

    /** `host:port` of [url], lowercased; the whole URL when it can't be parsed (still a stable key). */
    fun hostKey(url: String): String {
        val afterScheme = url.substringAfter("://", url)
        val authority = afterScheme.substringBefore('/').substringBefore('?').substringAfterLast('@')
        return authority.ifBlank { url }.lowercase()
    }

    // --- learned state ---------------------------------------------------------------------------

    /**
     * The most URL-keyed lessons any one of the sets below will hold.
     *
     * Host-keyed sets are naturally bounded — a user has a handful of panels — but a URL-keyed one grows
     * with every channel ever tuned, and nothing here ever evicted. A long zapping session on a big
     * playlist is the case that matters. 512 is far beyond any real session: reaching it means learning
     * a format lesson about five hundred DIFFERENT streams without restarting the app, at which point
     * the oldest are of no further interest anyway.
     */
    private const val MAX_URL_LESSONS = 512

    /**
     * A URL-keyed lesson set that forgets its oldest entries rather than growing without limit.
     *
     * Insertion-ordered, so eviction drops the stream longest ago written off. A lesson recorded during
     * the tune currently on screen is therefore the newest entry in the set and cannot be evicted unless
     * five hundred further streams are written off before the channel is consulted again — which cannot
     * happen inside one tune.
     */
    private fun urlLessonSet(): MutableSet<String> = java.util.Collections.synchronizedSet(
        java.util.Collections.newSetFromMap(
            object : LinkedHashMap<String, Boolean>(64, 0.75f) {
                override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>) =
                    size > MAX_URL_LESSONS
            },
        ),
    )

    private val prerollDefeatedStreams = urlLessonSet()
    private val uaBlockingHosts = java.util.Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
    private val providerMessages = ConcurrentHashMap<String, Pair<Int, String>>()

    /**
     * Record that this stream can never satisfy the "Pre-buffer" threshold, so it must open without one.
     *
     * ExoPlayer's `DefaultLoadControl` starts (and *resumes*) playback once **either** the requested
     * amount of media or the byte cap is reached. On a very high-bitrate feed — a 4K live channel is the
     * traced case — the byte cap is hit long before 10 s of media exists, so the time threshold is
     * unreachable: playback starts on the byte rule, drains a few frames, drops back under the cap, and
     * re-buffers immediately. The result is a `READY`/`BUFFERING` oscillation several times a second that
     * looks exactly like a frozen picture with a stuck spinner — and it defeats every stall watchdog,
     * because each `READY` cancels them before they can fire.
     *
     * Keyed by the **whole URL**: it is a property of one feed's bitrate, not of the panel, and the same
     * provider's HD channels satisfy the pre-roll fine. Session-only.
     */
    fun rememberPrerollDefeated(url: String) { prerollDefeatedStreams += url }

    fun defeatsPreroll(url: String): Boolean = url in prerollDefeatedStreams

    /**
     * Record that this panel refuses [tv.own.owntv.core.network.HttpClient.DEFAULT_USER_AGENT], so every
     * later request to it — any channel — starts on the fallback identity.
     *
     * Panel-wide, because a WAF rule is configured for the site, not per stream. Session-only like the
     * rest: a provider that drops the rule is back to the default identity after the next app start,
     * which matters because the default is the one most panels actually want.
     *
     * Only ever recorded when the user has NOT configured a User-Agent for the source. An explicit
     * setting is the user's decision and is never second-guessed or overwritten.
     */
    fun rememberBlocksDefaultUserAgent(url: String) { uaBlockingHosts += hostKey(url) }

    fun blocksDefaultUserAgent(url: String): Boolean = hostKey(url) in uaBlockingHosts

    /**
     * Keep the panel's own explanation of a refusal, so an error screen can quote it verbatim.
     *
     * "Channel limit has been reached. Stop one of your active streams before opening a new channel."
     * says in one line what a status code can only hint at, and it is the difference between the user
     * closing the TV in the other room and the user assuming the channel is dead. Captured from the
     * response body the engine reads; kept panel-wide so the same status on any later channel there can
     * quote it too.
     *
     * Stored with the status it explained: a stale "channel limit" line quoted under a later 404 would
     * be worse than no message at all.
     */
    fun rememberProviderMessage(url: String, responseCode: Int, message: String) {
        providerMessages[hostKey(url)] = responseCode to message
    }

    /** The panel's own words for [responseCode], if it gave any this session; null otherwise. */
    fun providerMessage(url: String, responseCode: Int): String? =
        providerMessages[hostKey(url)]?.takeIf { it.first == responseCode }?.second

    /** Test hook — clears everything. */
    internal fun clearForTest() {
        prerollDefeatedStreams.clear()
        uaBlockingHosts.clear(); providerMessages.clear()
    }
}
