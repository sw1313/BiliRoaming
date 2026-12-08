package me.custom.biliextras.hook

import android.content.Context
import android.content.SharedPreferences
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.ViewGroup
import me.custom.biliextras.BiliPackageLite.Companion.instance
import me.custom.biliextras.BuildConfig
import me.custom.biliextras.sponsorblock.SponsorBlockController
import me.custom.biliextras.utils.Log
import me.custom.biliextras.utils.ePrefs
import me.custom.biliextras.utils.hookAllConstructors
import me.custom.biliextras.utils.hookMethod
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap

class StoryBackgroundAutoNextHook(classLoader: ClassLoader) : BaseHook(classLoader) {
    private var prefetchEnabled = false
    private var swipeAssistEnabled = false
    private var smoothCompletionEnabled = false
    private var coverRepairEnabled = false
    private val storyOptionListener = SharedPreferences.OnSharedPreferenceChangeListener { prefs, changed ->
        if (changed == null) STORY_OPTIONS.forEach { setStoryOption(it, prefs.getBoolean(it, false)) }
        else if (changed in STORY_OPTIONS) setStoryOption(changed, prefs.getBoolean(changed, false))
    }

    private var nativeForegroundAutoScroll: Method? = null
    private var foregroundNonLoopStory: Any? = null
    private val completingForegroundPager = ThreadLocal<Any>()
    private data class ForegroundCompletion(
        val pager: Any, val story: Any, val index: Int, val identity: String,
        var requestedMore: Boolean = false,
    )
    private var foregroundCompletion: ForegroundCompletion? = null
    private data class StoryFlick(
        val owner: Any, val index: Int, val item: Any?, val x: Float, val y: Float, val height: Int,
        val consecutive: Boolean, val awaitingFirstRow: Boolean, var dragging: Boolean = false,
    )
    private var storyFlick: StoryFlick? = null
    private data class PendingStorySwipe(val owner: Any, val index: Int, val item: Any?, val deadline: Long)
    private var pendingStorySwipe: PendingStorySwipe? = null
    private var refillMainRecommendations: ((Any) -> Unit)? = null
    private var lastMainTailRetry = -LOAD_MORE_COOLDOWN_MS
    private var lastFlickOwnerId = 0
    private var lastFlickEnd = -1L

    private data class IdentityGetters(val bvid: Method?, val cid: Method?)
    private val identityGetters = ConcurrentHashMap<Class<*>, IdentityGetters>()
    private data class RetainedMainTab(
        var rows: List<Any>, var index: Int, var identity: String,
        var positionMs: Long, var paused: Boolean,
        var away: Boolean = false, var returning: Boolean = false,
        var returnPlayer: Any? = null,
        var navigationReleased: Boolean = false,
    )

    companion object {
        const val KEY_PREFETCH = "story_foreground_prefetch"
        const val KEY_SWIPE_ASSIST = "story_foreground_swipe_assist"
        const val KEY_SMOOTH_COMPLETION = "story_foreground_smooth_completion"
        const val KEY_COVER_REPAIR = "story_foreground_cover_repair"
        private val STORY_OPTIONS = setOf(KEY_PREFETCH, KEY_SWIPE_ASSIST, KEY_SMOOTH_COMPLETION, KEY_COVER_REPAIR)
        const val PREF_KEY = "story_background_auto_next"
        const val MEDIA_BUTTON_KEY = "media_button_control"
        const val POLL_INTERVAL_MS = 500L
        const val END_THRESHOLD_MS = 800L
        const val NEXT_COOLDOWN_MS = 3_000L
        private const val MAIN_FEED_LOOKAHEAD = 16
        const val LOAD_MORE_COOLDOWN_MS = 1_500L

        /** Minimum position before seeding official f208480t for bg engine-ahead F2 catch-up. */
        const val BACKGROUND_RESUME_MIN_MS = 500L
        val hookedConcreteClasses = ConcurrentHashMap.newKeySet<String>()
        val hookedStoryAdapterClasses = ConcurrentHashMap.newKeySet<String>()
        val mainHandler = Handler(Looper.getMainLooper())

        @Volatile
        var activeStoryPlayer: Any? = null

        /** Main-feed StoryPagerPlayer; survives activeStoryPlayer pointing at UP-space tab. */
        @Volatile
        var mainFeedStoryPlayer: Any? = null

        /** UP-space StoryPagerPlayer; parallel to mainFeedStoryPlayer. */
        @Volatile
        var upSpaceStoryPlayer: Any? = null

        /** Which tab owns the current background auto-next session (HOST_MAIN / HOST_SPACE). */
        @Volatile
        var backgroundSessionHost: String? = null

        /** StoryVideoActivity outer ViewPager index: 0=main feed, 1=UP space. */
        @Volatile
        var visibleOuterTabIndex = 0

        @Volatile
        var activePlayerCore: Any? = null

        @Volatile
        var activeStoryHost: Any? = null

        @Volatile
        var activeStoryKey: String? = null

        /** bvid/cid of the video the engine is actually playing; survives adapter reloads. */
        @Volatile
        var playingStoryKey: String? = null

        @Volatile
        var polling = false

        @Volatile
        var lastNextAtMs = 0L

        @Volatile
        var lastLoadMoreAtMs = 0L

        @Volatile
        var officialPlayModeTemporarilyForced = false

        @Volatile
        var trackedIndex = -1

        /** Active story host class name; only updated for [activeStoryPlayer], never from the other tab's player. */
        @Volatile
        var trackedIndexHost: String? = null

        /** StoryPagerPlayer.I2 host per player instance (field F); StoryVideoActivity has two players. */
        val playerHostByInstance = ConcurrentHashMap<Int, String>()

        /** Engine index from background auto-next; kept until pager D1 catches up. */
        @Volatile
        var liveEngineIndex = -1

        internal const val HOST_MAIN = "com.bilibili.video.story.StoryVideoFragment"
        internal const val HOST_SPACE = "com.bilibili.video.story.space.StorySpaceFragment"

        @Volatile
        var backgroundLoadActive = false

        /** Only true while our background loadMore callback appends its returned batch via h1(). */
        @Volatile
        var backgroundAppendH1InProgress = false

        @Volatile
        var isInBackground = false

        /** StoryVideoActivity onPause/onResume — false during outer-tab switches while activity stays visible. */
        @Volatile
        var activityPaused = false

        /** A user-paused clip must stay paused through surface rebind and async prepare. */
        var pausedResumeIdentity: String? = null
        var pausedResumeHost: String? = null
        var pausedResumeStoryPlayer: Any? = null
        var pausedResumePositionMs = -1L
        var foregroundPlaybackRecoveryGeneration = 0
        var outerTabRenderRecoveryGeneration = 0
        var foregroundMetadataHealGeneration = 0

        /**
         * Set in u2 when Activity truly pauses (app background). Cleared after w2 handoff finishes
         * or on tab switch / new StoryVideoActivity — gates progress bar retention only to bg→fg.
         */
        @Volatile
        var appBackgroundResumeHandoffEligible = false

        /** True when triggerNextStory/triggerPreviousBackground moved the engine this background session. */
        @Volatile
        var backgroundEngineMoved = false

        /** Last engine index reached by background auto-next; survives D1=0 pager staleness. */
        @Volatile
        var backgroundEngineIndex = -1

        /** Host + player instance that ran the current background session (StoryVideoActivity has two players). */
        @Volatile
        var backgroundEngineHost: String? = null

        @Volatile
        var backgroundEnginePlayerId: Int = -1

        /** Guards syncPagerToEngineIndex ↔ rebindOfficialSurfaceAtD1 reentry on the main thread. */
        @Volatile
        var pagerSyncInProgressPlayerId: Int = -1

        /** Our rebind path invokes x2 — must not be blocked by the i3→x2 guard hook. */
        @Volatile
        var officialX2RebindInProgress: Boolean = false

        /**
         * w2 posted x2 surface rebind not finished yet — keep handoff/eligible until rebind runs
         * (log 065524: completeW2 cleared eligible before deferred x2 → skip f208480t seed / freeze).
         */
        @Volatile
        var pendingPostW2SurfaceRebind: Boolean = false

        /** Cancelled on u2 when a deferred w2 x2 would run while still in bg (log 071837). */
        @Volatile
        var pendingSurfaceRebindRunnable: Runnable? = null

        var surfaceRebindGeneration = 0

        @Volatile
        var cachedAppContext: Context? = null

        // When false (media-button-only), we only capture the player + expose
        // triggerNext()/triggerPrevious(), and never alter looping or auto-advance.
        fun isAutoNextEnabled(): Boolean = ePrefs.getBoolean(PREF_KEY, false)

        // Live instance so MediaButtonControlHook can drive next/previous on demand.
        @Volatile
        var liveInstance: StoryBackgroundAutoNextHook? = null

        @Volatile
        var pendingForegroundHandoffPosMs: Long = -1L

        @Volatile
        var pendingForegroundHandoffId: String? = null

        @Volatile
        var pendingForegroundHandoffPlayerId: Int = -1

        /** StoryPagerPlayer that owns an in-flight bg→fg f208480t seed. */
        @Volatile
        var foregroundHandoffStoryPlayer: Any? = null

        /** Player instance we seeded via StoryPagerPlayer int field t (f208480t). */
        @Volatile
        var nativeStartPositionSeededPlayerId: Int = -1

        /** Last bvid/cid we wrote into f208480t — cleared when pager shows a different item. */
        @Volatile
        var lastNativeStartIdentity: String? = null

        @Volatile
        var postResumeCatchUpRunnable: Runnable? = null

        /** Saved on u2 before official w2 h1 can truncate the feed (log: count=36 → 1 before F2). */
        @Volatile
        var resumeHandoffIndex = -1

        @Volatile
        var resumeHandoffId: String? = null

        @Volatile
        var resumeHandoffCount = -1

        @Volatile
        var resumeHandoffPlayerId = -1

        @Volatile
        var resumeHandoffHost: String? = null

        /** StoryDetail items snapshotted on u2; restored when w2 h1 collapses the chain (log: 39→1). */
        @Volatile
        var resumeFeedSnapshot: List<Any>? = null

        @Volatile
        var spacePageSnapshot: Any? = null

        @Volatile
        var spaceMetaSnapshot: Any? = null

        @Volatile
        var relatedVideoDataSnapshot: Any? = null

        /** Navigation anchor owns page/meta/list snapshots, never the global last visited UP. */
        var spaceSnapshotAnchor: Any? = null
        var spaceSnapshotType = -1
        var spaceSnapshotFragment: Any? = null
        var spaceSnapshotShareData: Any? = null

        @Volatile
        var resumeFeedRestoreInProgress = false
        var resumeFeedRestorePlayer: Any? = null
        private var retainedMainTab: RetainedMainTab? = null
        private var mainTabRestoreOwner: Any? = null
        private val hookedMainRefreshClasses = ConcurrentHashMap.newKeySet<Class<*>>()

        fun isRestoringFeedFor(player: Any): Boolean =
            (resumeFeedRestoreInProgress && resumeFeedRestorePlayer === player) || mainTabRestoreOwner === player

        @Volatile
        var postResumeFeedGuardUntilMs = 0L

        /** Main-feed video identity to carry when switching outer tab to UP space (and reverse). */
        @Volatile
        var outerTabHandoffId: String? = null

        @Volatile
        var outerTabHandoffSourceHost: String? = null

        /** Set on outer tab switch; consumed by the target tab's w2 or a short delayed catch-up. */
        @Volatile
        var outerTabHandoffPending = false

        @Volatile
        var outerTabHandoffSetAtMs = 0L

        @Volatile
        var outerTabHandoffCatchUpRunnable: Runnable? = null

        /** Only apply outer-tab handoff shortly after a visible tab switch (log 02:34:37 stale 26min id). */
        private const val OUTER_TAB_HANDOFF_TTL_MS = 5_000L

        @Volatile
        var endPollingRunnable: Runnable? = null

        fun cancelOuterTabHandoffCatchUp() {
            outerTabHandoffCatchUpRunnable?.let { mainHandler.removeCallbacks(it) }
            outerTabHandoffCatchUpRunnable = null
        }

        fun cancelPostResumeCatchUp() {
            postResumeCatchUpRunnable?.let { mainHandler.removeCallbacks(it) }
            postResumeCatchUpRunnable = null
        }

        fun cancelForegroundResumeHandoff(player: Any? = null) {
            val handoffPlayer = player ?: foregroundHandoffStoryPlayer
            clearNativeStartPositionIfSeeded(handoffPlayer)
            pendingForegroundHandoffPosMs = -1L
            pendingForegroundHandoffId = null
            pendingForegroundHandoffPlayerId = -1
            foregroundHandoffStoryPlayer = null
        }

        fun finishAppBackgroundResumeSession() {
            if (pendingPostW2SurfaceRebind) return
            appBackgroundResumeHandoffEligible = false
            val keepFeedGuard = System.currentTimeMillis() <= postResumeFeedGuardUntilMs
            if (!keepFeedGuard) {
                resumeHandoffIndex = -1
                resumeHandoffId = null
                resumeHandoffCount = -1
                resumeHandoffPlayerId = -1
                resumeHandoffHost = null
                resumeFeedSnapshot = null
                postResumeFeedGuardUntilMs = 0L
            }
            lastNativeStartIdentity = null
        }

        fun clearPostResumeFeedGuard(reason: String) {
            postResumeFeedGuardUntilMs = 0L
            resumeFeedSnapshot = null
            Log.trace { "StoryAutoNext: clear post-resume feed guard ($reason)" }
        }

        /** Drop a posted w2→x2 rebind (Miui brief fg flash then bg again — log 071837). */
        fun cancelPendingSurfaceRebind(reason: String) {
            surfaceRebindGeneration++
            pendingSurfaceRebindRunnable?.let { mainHandler.removeCallbacks(it) }
            pendingSurfaceRebindRunnable = null
            if (pendingPostW2SurfaceRebind) {
                pendingPostW2SurfaceRebind = false
                Log.trace { "StoryAutoNext: cancel pending x2 rebind ($reason)" }
            }
        }

        /** End handoff only when Activity is actually foreground — not mid-bg deferred x2. */
        fun finishAppBackgroundResumeSessionIfForeground() {
            if (activityPaused || isInBackground) return
            finishAppBackgroundResumeSession()
        }

        /** Clear seek-on-prepare seed so the next item does not inherit a stale bg position. */
        fun clearNativeStartPositionIfSeeded(player: Any?) {
            if (player == null) return
            runCatching {
                val field = player.javaClass.declaredFields.firstOrNull {
                    it.name == "t" && it.type == Int::class.javaPrimitiveType
                } ?: return
                field.isAccessible = true
                if (field.getInt(player) == 0 &&
                    nativeStartPositionSeededPlayerId != System.identityHashCode(player)
                ) {
                    return
                }
                field.setInt(player, 0)
                if (nativeStartPositionSeededPlayerId == System.identityHashCode(player)) {
                    nativeStartPositionSeededPlayerId = -1
                }
            }.onFailure { Log.e(it) }
        }

        fun hasActiveStory(): Boolean = activeStoryPlayer != null

        fun currentVisibleStoryPlayer(): Any? =
            if (visibleOuterTabIndex == 1) {
                upSpaceStoryPlayer ?: activeStoryPlayer
            } else {
                mainFeedStoryPlayer ?: activeStoryPlayer
            }

        fun mediaNext(): Boolean = liveInstance?.triggerNext() ?: false

        fun mediaPrevious(): Boolean = liveInstance?.triggerPrevious() ?: false

        fun syncAutoNextFromPrefs() {
            // Kept for callers that expect an explicit sync; pref is read live via isAutoNextEnabled().
        }

        /** Successful Method lookups only — never cache a miss (class may not be ready yet). */
        private val storyMethodCache = ConcurrentHashMap<Pair<Class<*>, String>, Method>()

        internal fun Class<*>.cachedStoryMethod(name: String, vararg paramTypes: Class<*>): Method? {
            val sig = buildString {
                append(name)
                paramTypes.forEach { append('#').append(it.name) }
            }
            val key = this to sig
            storyMethodCache[key]?.let { return it }
            val method = if (paramTypes.isEmpty()) {
                methods.firstOrNull { it.name == name && it.parameterCount == 0 }
            } else {
                methods.firstOrNull { it.name == name && it.parameterTypes.contentEquals(paramTypes) }
            }?.also { it.isAccessible = true }
            if (method != null) storyMethodCache[key] = method
            return method
        }
    }

    private fun setStoryOption(key: String, enabled: Boolean) {
        when (key) {
            KEY_PREFETCH -> {
                prefetchEnabled = enabled
                if (enabled) currentVisibleStoryPlayer()?.let { refillMainRecommendations?.invoke(it) }
            }
            KEY_SWIPE_ASSIST -> {
                swipeAssistEnabled = enabled
                if (!enabled) {
                    pendingStorySwipe = null
                    storyFlick = null
                    lastFlickEnd = -1L
                    lastFlickOwnerId = 0
                }
            }
            KEY_SMOOTH_COMPLETION -> {
                if (smoothCompletionEnabled == enabled) return
                smoothCompletionEnabled = enabled
                if (!enabled) foregroundCompletion = null
                if (!activityPaused && !isInBackground) {
                    (foregroundNonLoopStory ?: currentVisibleStoryPlayer()?.innerStoryPlayer())?.let { armForegroundAutoScroll(it) }
                }
            }
            KEY_COVER_REPAIR -> coverRepairEnabled = enabled
        }
    }

    override fun startHook() {
        liveInstance = this
        val prefs = ePrefs
        prefs.registerOnSharedPreferenceChangeListener(storyOptionListener)
        STORY_OPTIONS.forEach { setStoryOption(it, prefs.getBoolean(it, false)) }
        hookRelatedVideoDataWrapper()
        hookCancelCheck()
        hookStoryVideoActivityTab()
        hookStorySpaceFragmentPageState()
        hookMainTabRetention()
        hookStoryPagerPlayer()
        hookPausedResumePlayback()
        Log.s("startHook: StoryBackgroundAutoNext (module=${BuildConfig.VERSION_NAME} autoNext=${isAutoNextEnabled()} mediaButton=${ePrefs.getBoolean(MEDIA_BUTTON_KEY, false)})")
    }

    /**
     * Related-video StorySpace (opened from the title) stores its title count in helper.y.meta.
     * Official requestFlow reuses the cached related list when a resume request returns empty
     * items, but rebuilds meta with the *empty response* size, producing "0/0" while the list
     * still contains playable cards.
     */
    private fun hookRelatedVideoDataWrapper() {
        val relatedDataClass = runCatching {
            mClassLoader.loadClass("com.bilibili.video.story.helper.y")
        }.getOrNull() ?: return
        relatedDataClass.hookAllConstructors { chain ->
            val meta = chain.args.getOrNull(1)
            val items = chain.args.getOrNull(2) as? List<*>
            val size = items?.size ?: 0
            if (meta != null && size > 0) {
                val getVideoNum = meta.javaClass.methods.firstOrNull {
                    it.name == "getVideoNum" && it.parameterCount == 0
                }
                val setVideoNum = meta.javaClass.methods.firstOrNull {
                    it.name == "setVideoNum" &&
                        it.parameterTypes.contentEquals(arrayOf(Int::class.javaPrimitiveType))
                }
                val videoNum = (getVideoNum?.invoke(meta) as? Number)?.toInt() ?: 0
                if (videoNum <= 0) {
                    setVideoNum?.invoke(meta, size)
                    Log.trace { "StoryAutoNext: fix related video meta count 0->$size" }
                }
            }
            val result = chain.proceed()
            result
        }
    }

    private fun hookStorySpaceFragmentPageState() {
        val spaceClass = runCatching {
            Class.forName(HOST_SPACE, false, mClassLoader)
        }.getOrNull() ?: return
        val shareDataClass = runCatching {
            mClassLoader.loadClass("com.bilibili.video.story.StoryShareData")
        }.getOrNull()
        if (shareDataClass != null) {
            spaceClass.hookMethod("Mc", shareDataClass, String::class.java) { chain ->
                val restore = appBackgroundResumeHandoffEligible && resumeHandoffHost == HOST_SPACE &&
                    visibleOuterTabIndex == 1 && spaceSnapshotShareData != null
                if (restore) {
                    // Recreated outer pager must re-enter the paused space, not the main feed's UP.
                    clearSpaceEntryDialogRequest(spaceSnapshotShareData!!)
                    chain.args[0] = spaceSnapshotShareData
                } else {
                    clearSpaceSnapshots()
                    if (resumeHandoffHost == HOST_SPACE) {
                        resumeFeedSnapshot = null
                        resumeHandoffIndex = -1
                        resumeHandoffId = null
                        resumeHandoffCount = -1
                        resumeHandoffPlayerId = -1
                        resumeHandoffHost = null
                        postResumeFeedGuardUntilMs = 0L
                    }
                    spaceSnapshotShareData = chain.args[0]
                }
                val result = chain.proceed()
                chain.thisObject.captureSpaceSnapshotAnchor()
                result
            }
        }
        spaceClass.hookMethod("p8", String::class.java) { chain ->
            val preserve = activityPaused || appBackgroundResumeHandoffEligible
            if (preserve) {
                chain.thisObject.captureSpacePageSnapshotIfNeeded("onPagerOut")
                chain.thisObject.captureRelatedVideoDataSnapshotIfNeeded()
            }
            val result = chain.proceed()
            if (!preserve) clearSpaceSnapshots()
            result
        }
    }

    /** Called when the in-player menu toggles background auto-next. */
    fun onAutoNextPrefChanged(enabled: Boolean) {
        val player = if (isInBackground) storyPlayerForBackgroundAutoNext() else activeStoryPlayer
        if (player != null && isInBackground) {
            applyBackgroundLoopMode(player, enabled)
        }
        if (enabled) {
            ensurePolling()
            Log.trace { "StoryAutoNext: auto-next ON (background loop off, polling=$polling)" }
        } else {
            Log.trace { "StoryAutoNext: auto-next OFF (single loop restored)" }
        }
    }

    /**
     * Media-button next. Foreground portrait drives a real ViewPager2 page change
     * (smooth scroll); background reuses the engine-level switch.
     */
    fun triggerNext(): Boolean = runOnMain {
        if (isInBackground) triggerNextStory() else triggerForegroundScroll(forward = true)
    }

    /** Media-button previous. Foreground = pager scroll back; background = engine switch. */
    fun triggerPrevious(): Boolean = runOnMain {
        if (isInBackground) triggerPreviousBackground() else triggerForegroundScroll(forward = false)
    }

    /**
     * Foreground portrait next/previous: drive the actual ViewPager2 page change via
     * StoryPagerPlayer.F2(index, smooth=true) — i.e. ViewPager2.setCurrentItem with a
     * smooth scroll. This is the same low-level programmatic scroll the player uses
     * internally; the registered OnPageChangeCallback then switches the video exactly
     * like a user swipe, with no MotionEvent injection. F2() self-bounds-checks
     * (N1() > index), so an out-of-range target is a safe no-op.
     */
    private fun triggerForegroundScroll(forward: Boolean): Boolean = runCatching {
        val root = activeStoryPlayer ?: return@runCatching false
        root.releaseRetainedMainNavigation()
        val current = root.invokeIntGetter("D1", "getIndex") ?: return@runCatching false
        val count = root.invokeIntGetter("N1") ?: 0
        val target = if (forward) current + 1 else current - 1
        if (target < 0) {
            Log.trace { "StoryAutoNext: fg no previous (current=$current)" }
            return@runCatching false
        }
        if (forward && (count <= 0 || target >= count - 1)) {
            // Approaching/at the tail: ask the feed to load more so the page exists.
            root.callOfficialStoryLoadMore(target, force = false)
        }
        var moved = false
        root.withStoryPagerActiveFlag {
            moved = root.callOfficialPagerAdvance(target, smooth = true)
        }
        if (moved) {
            trackedIndex = target
            liveEngineIndex = target
            backgroundEngineMoved = false
            backgroundEngineIndex = -1
            root.captureEnginePlayingIdentity()?.let {
                playingStoryKey = it
                activeStoryKey = it
            } ?: storyIdentityAt(target)?.let {
                playingStoryKey = it
                activeStoryKey = it
            }
            cancelPostResumeCatchUp()
            cancelForegroundResumeHandoff()
            Log.trace { "StoryAutoNext: fg scroll ${if (forward) "next" else "prev"} index=$target (current=$current count=$count)" }
        }
        moved
    }.getOrElse {
        Log.e(it)
        false
    }

    /** Background previous: jump to the prior already-loaded item via the engine. */
    private fun triggerPreviousBackground(): Boolean = runCatching {
        val root = storyPlayerForBackgroundAutoNext() ?: return@runCatching false
        val d1 = root.invokeIntGetter("D1", "getIndex") ?: return@runCatching false
        val current = root.resolveBackgroundCurrentIndex()
        if (current <= 0) {
            Log.trace { "StoryAutoNext: no previous story (current=$current)" }
            return@runCatching false
        }
        val prevIndex = current - 1
        val moved = root.callOfficialStoryNext(prevIndex)
        if (moved) {
            trackedIndex = prevIndex
            liveEngineIndex = prevIndex
            backgroundEngineIndex = prevIndex
            backgroundEngineMoved = true
            rememberBackgroundEnginePlayer(root)
            storyIdentityAt(prevIndex)?.let {
                playingStoryKey = it
                activeStoryKey = it
            }
            Log.trace { "StoryAutoNext: moved to previous index=$prevIndex (d1=$d1)" }
        }
        moved
    }.getOrElse {
        Log.e(it)
        false
    }

    private fun rememberBackgroundEnginePlayer(player: Any) {
        backgroundEnginePlayerId = System.identityHashCode(player)
        backgroundEngineHost = player.storyPagerHostClass()
            ?: playerHostByInstance[backgroundEnginePlayerId]
            ?: trackedIndexHost
    }

    /**
     * StoryVideoActivity binds two StoryPagerPlayers (main feed + UP space). After a long pause
     * activeStoryPlayer can point at the wrong instance while w2 on the main-feed player still
     * needs F2 sync (see log active=false skip F2 engine=10).
     */
    private fun Any.shouldRunW2PagerSync(pendingIndex: Int, pagerBefore: Int): Boolean {
        if (pendingIndex < 0) return false
        val pagerBehindEngine = pendingIndex > pagerBefore
        val playingId = captureEnginePlayingIdentity() ?: playingStoryKey ?: activeStoryKey
        val pagerId = if (pagerBefore >= 0) storyIdentityAt(pagerBefore) else null
        val identityMismatch = playingId != null && pagerId != null && !identitiesMatch(playingId, pagerId)
        if (!backgroundEngineMoved && !pagerBehindEngine && !identityMismatch) return false
        val playerId = System.identityHashCode(this)
        val host = storyPagerHostClass() ?: playerHostByInstance[playerId]
        if (!ownsActiveBackgroundResumeSession()) {
            Log.trace {
                "StoryAutoNext: w2 skip F2 sync foreign handoff host=$host " +
                    "resumeHost=$resumeHandoffHost bgHost=$backgroundEngineHost"
            }
            return false
        }
        if (backgroundEngineHost != null && host != null && host != backgroundEngineHost) {
            return false
        }
        if (host == HOST_SPACE && storyPagerTag() == "StorySpaceFragment" && pagerBehindEngine &&
            visibleSessionHost() != HOST_SPACE &&
            backgroundEngineHost != HOST_SPACE
        ) {
            return false
        }
        if (host != null && backgroundSessionHost != null && host != backgroundSessionHost) {
            return false
        }
        if (host != null && trackedIndexHost != null && host != trackedIndexHost &&
            !backgroundEngineMoved &&
            backgroundEngineHost == null &&
            resumeHandoffHost == null
        ) {
            Log.trace {
                "StoryAutoNext: w2 skip F2 sync foreign tracked host=$host trackedHost=$trackedIndexHost"
            }
            return false
        }
        if (resumeHandoffPlayerId > 0 && playerId == resumeHandoffPlayerId) {
            captureActiveStoryPlayer(this)
            Log.trace { "StoryAutoNext: w2 adopt resume-handoff player for F2 sync" }
            return true
        }
        if (host == HOST_SPACE && resumeHandoffHost == HOST_SPACE && appBackgroundResumeHandoffEligible) {
            captureActiveStoryPlayer(this)
            Log.trace { "StoryAutoNext: w2 adopt space player for resume handoff" }
            return true
        }
        if (this === activeStoryPlayer) return true
        if (backgroundEnginePlayerId >= 0 && playerId == backgroundEnginePlayerId) {
            captureActiveStoryPlayer(this)
            Log.trace { "StoryAutoNext: w2 adopt background-engine player for F2 sync" }
            return true
        }
        if (host == HOST_MAIN && storyPagerTag() == "StoryVideoFragment") {
            if (!backgroundEngineMoved &&
                resumeHandoffHost == null &&
                backgroundEngineHost == null &&
                backgroundSessionHost == null &&
                trackedIndexHost != HOST_MAIN
            ) {
                return false
            }
            captureActiveStoryPlayer(this)
            Log.trace { "StoryAutoNext: w2 adopt main-feed player for F2 sync (stale activeStoryPlayer)" }
            return true
        }
        return false
    }

    private fun Any.playerHostName(): String? =
        storyPagerHostClass() ?: playerHostByInstance[System.identityHashCode(this)]

    private fun Any.ownsResumeHandoffHost(): Boolean {
        val handoffHost = resumeHandoffHost ?: return true
        val host = playerHostName() ?: return true
        return host == handoffHost
    }

    private fun Any.ownsActiveBackgroundResumeSession(): Boolean {
        val host = playerHostName() ?: return true
        if (resumeHandoffHost != null && host != resumeHandoffHost) return false
        if (backgroundEngineHost != null && host != backgroundEngineHost) return false
        if (backgroundSessionHost != null && host != backgroundSessionHost) return false
        return true
    }

    private fun Any.isMainFeedStoryPlayer(): Boolean =
        playerHostName() == HOST_MAIN && storyPagerTag() == "StoryVideoFragment"

    private fun rememberMainFeedStoryPlayer(player: Any) {
        if (player.isMainFeedStoryPlayer()) {
            mainFeedStoryPlayer = player
        }
    }

    private fun rememberUpSpaceStoryPlayer(player: Any) {
        if (player.playerHostName() == HOST_SPACE && player.storyPagerTag() == "StorySpaceFragment") {
            upSpaceStoryPlayer = player
        }
    }

    private fun clearRetainedMainTab(reason: String) {
        retainedMainTab = null
        Log.trace { "StoryAutoNext: clear retained main tab ($reason)" }
    }

    private fun Any.captureRetainedMainTab(): Boolean {
        if (!isMainFeedStoryPlayer() || visibleSessionHost() != HOST_MAIN || activityPaused || isInBackground ||
            readOfficialPagerStateQ() != 3
        ) return false
        val index = invokeIntGetter("D1", "getIndex") ?: return false
        val rows = captureResumeFeedSnapshot() ?: return false
        val id = rows.getOrNull(index)?.storyIdentity() ?: return false
        val sameMedia = identitiesMatch(captureEnginePlayingIdentity(), id)
        val position = if (sameMedia) liveStoryPlayerCoreFrom()
            ?.invokeLongGetter("getCurrentPosition", "getRealCurrentPosition")
            ?: innerStoryPlayer()?.invokeLongGetter("getCurrentPosition") ?: -1L else -1L
        retainedMainTab = RetainedMainTab(ArrayList(rows), index, id, position,
            sameMedia && invokeIntGetter("getState") == 5)
        Log.trace { "StoryAutoNext: retain main tab rows=${rows.size} index=$index" }
        return true
    }

    private fun Any.markRetainedMainTabAway() {
        if (isMainFeedStoryPlayer()) retainedMainTab?.apply { away = true; returning = false }
    }

    private fun Any.hasProtectedMainTab(): Boolean {
        if (!isMainFeedStoryPlayer() || mainTabRestoreOwner === this) return false
        val saved = retainedMainTab ?: return false
        // Keep slow initialization responses out until refresh, a new Story, or app-background handoff.
        return saved.away || (saved.returning && saved.returnPlayer === this)
    }

    private fun hasRetainedMainPrefix(incoming: List<*>): Boolean {
        val saved = retainedMainTab ?: return false
        return incoming.size >= saved.rows.size && saved.rows.indices.all {
            identitiesMatch(incoming[it]?.storyIdentity(), saved.rows[it].storyIdentity())
        }
    }

    private fun Any.shouldBlockRetainedMainReplace(incoming: List<*>): Boolean =
        hasProtectedMainTab() && !hasRetainedMainPrefix(incoming)

    private fun Any.retainedMainReplacementIndex(incoming: List<*>, requestedIndex: Int): Int =
        if (hasProtectedMainTab() && hasRetainedMainPrefix(incoming)) retainedMainTab!!.index else requestedIndex

    private fun Any.retainedMainReturnIndex(): Int {
        val saved = retainedMainTab ?: return -1
        return if ((hasProtectedMainTab() || mainTabRestoreOwner === this) &&
            saved.returning && !saved.navigationReleased) saved.index else -1
    }

    private fun Any.beginRetainedMainReturn(): Boolean {
        if (!isMainFeedStoryPlayer() || visibleSessionHost() != HOST_MAIN || activityPaused || isInBackground) {
            return false
        }
        val saved = retainedMainTab ?: return false
        if (!saved.away) return saved.returning && saved.returnPlayer === this
        saved.away = false
        saved.returning = true
        saved.returnPlayer = this
        saved.navigationReleased = false
        clearPausedResumeIntent("main-tab-return")
        if (saved.paused) {
            pausedResumeIdentity = saved.identity
            pausedResumeHost = HOST_MAIN
            pausedResumeStoryPlayer = innerStoryPlayer()
            pausedResumePositionMs = saved.positionMs
        }
        restoreRetainedMainTabIfNeeded()
        return true
    }

    private fun Any.applyRetainedMainPositionIfNeeded(): Boolean {
        val saved = retainedMainTab ?: return false
        if (retainedMainReturnIndex() < 0 || saved.positionMs <= 0 ||
            !identitiesMatch(storyIdentityAt(invokeIntGetter("D1", "getIndex") ?: -1), saved.identity)
        ) return false
        if (identitiesMatch(captureEnginePlayingIdentity(), saved.identity) && invokeIntGetter("getState") in setOf(4, 5)) {
            return false
        }
        setNativeStartPosition(saved.positionMs, saved.identity)
        return true
    }

    /** Restore the old main chain, never the UP tab's current card or a replacement recommendation batch. */
    private fun Any.restoreRetainedMainTabIfNeeded(): Boolean = runCatching {
        val saved = retainedMainTab ?: return@runCatching false
        if (!hasProtectedMainTab() || !saved.returning || mainTabRestoreOwner != null) return@runCatching false
        val rows = captureResumeFeedSnapshot().orEmpty()
        val replace = !hasRetainedMainPrefix(rows)
        val index = invokeIntGetter("D1", "getIndex") ?: -1
        if (!replace && (index == saved.index || saved.navigationReleased)) return@runCatching false
        mainTabRestoreOwner = this
        try {
            withStoryPagerActiveFlag {
                if (!saved.navigationReleased && saved.positionMs > 0) setNativeStartPosition(saved.positionMs, saved.identity)
                if (replace) {
                    val restore = javaClass.methods.firstOrNull {
                        it.name == "W2" && it.parameterCount == 3 && it.parameterTypes[0] == List::class.java
                    } ?: return@withStoryPagerActiveFlag
                    restore.invoke(this, ArrayList(saved.rows), null, saved.index)
                } else {
                    callOfficialPagerAdvance(saved.index, smooth = false)
                    syncOfficialPagerIndex(saved.index)
                }
            }
        } finally {
            mainTabRestoreOwner = null
        }
        val restored = hasRetainedMainPrefix(captureResumeFeedSnapshot().orEmpty()) &&
            invokeIntGetter("D1", "getIndex") == saved.index
        Log.trace { "StoryAutoNext: restore retained main rows=${saved.rows.size} index=${saved.index} replace=$replace ok=$restored" }
        restored
    }.getOrElse { Log.e(it); false }

    private fun Any.releaseRetainedMainNavigation() {
        if (isMainFeedStoryPlayer() && retainedMainTab?.returning == true) {
            retainedMainTab?.apply { navigationReleased = true; positionMs = -1; paused = false }
        }
    }

    /** Releasing the resume index for a swipe must retain the original recommendation rows. */
    private fun Any.retainMainRowsForForegroundNavigation() {
        if (!isMainFeedStoryPlayer() || playerHostName() != visibleSessionHost() || activityPaused || isInBackground ||
            resumeHandoffHost != HOST_MAIN || System.currentTimeMillis() > postResumeFeedGuardUntilMs
        ) return
        val rows = resumeFeedSnapshot?.takeIf { it.isNotEmpty() } ?: return
        val current = invokeIntGetter("D1", "getIndex") ?: return
        val index = if (identitiesMatch(rows.getOrNull(current)?.storyIdentity(), storyIdentityAt(current))) {
            current
        } else resumeHandoffIndex
        val identity = rows.getOrNull(index)?.storyIdentity() ?: return
        retainedMainTab = RetainedMainTab(ArrayList(rows), index, identity, -1L, false,
            returning = true, returnPlayer = this, navigationReleased = true)
        Log.trace { "StoryAutoNext: retain original main rows for resumed navigation rows=${rows.size} index=$index" }
    }

    private fun Any.noteRetainedMainSelection(index: Int) {
        val saved = retainedMainTab ?: return
        if (!hasProtectedMainTab() || !saved.returning || !saved.navigationReleased) return
        val rows = captureResumeFeedSnapshot() ?: return
        if (!hasRetainedMainPrefix(rows)) return
        val id = rows.getOrNull(index)?.storyIdentity() ?: return
        saved.rows = ArrayList(rows)
        saved.index = index
        saved.identity = id
    }

    private fun Any.prepareRetainedMainSelection(index: Int) {
        val saved = retainedMainTab ?: return
        if (!hasProtectedMainTab() || !saved.returning) return
        if (index != saved.index && (index == saved.index + 1 || invokeIntGetter("getState") == 6)) {
            releaseRetainedMainNavigation()
        }
        noteRetainedMainSelection(index)
    }

    private fun Any.shouldBlockRetainedMainPageChange(index: Int): Boolean {
        val retained = retainedMainReturnIndex()
        return retained >= 0 && index != retained && mainTabRestoreOwner !== this
    }

    private fun mainRecommendationCheckIndex(index: Int, count: Int, previousIndex: Int): Int? {
        if (!prefetchEnabled || index !in 0 until count || index < previousIndex || count - index - 1 >= MAIN_FEED_LOOKAHEAD) return null
        // wr uses this argument to test its last-three-rows window. Never report a synthetic tail.
        return maxOf(index, count - 3)
    }

    private fun hookMainTabRetention() {
        val mainClass = runCatching { mClassLoader.loadClass(HOST_MAIN) }.getOrNull() ?: return
        fun player(host: Any): Any? = mainClass.declaredFields.firstOrNull {
            it.type.name == "com.bilibili.video.story.player.StoryPagerPlayer"
        }?.apply { isAccessible = true }?.get(host)
        val loaderField = mainClass.declaredFields.firstOrNull {
            it.type.name == "com.bilibili.video.story.StoryVideoLoader"
        }?.apply { isAccessible = true }
        val previousIndex = runCatching { mainClass.getDeclaredField("s").apply { isAccessible = true } }.getOrNull()
        val pageCheck = mainClass.declaredMethods.firstOrNull { it.name == "wr" &&
            it.parameterTypes.contentEquals(arrayOf(Int::class.javaPrimitiveType)) }?.apply { isAccessible = true }
        if (loaderField != null && previousIndex != null && pageCheck != null) {
            fun checkIndex(host: Any, pager: Any, index: Int): Int? {
                if (isInBackground || activityPaused || currentVisibleStoryPlayer() !== pager ||
                    loaderField.get(host)?.javaClass != loaderField.type) return null
                return mainRecommendationCheckIndex(index, pager.officialFeedCountReady(), previousIndex.getInt(host))
            }
            pageCheck.hookMethod { chain ->
                if (!prefetchEnabled) return@hookMethod chain.proceed()
                val index = chain.args[0] as Int
                val host = chain.thisObject
                val target = player(host)?.let { checkIndex(host, it, index) }
                if (target != null && target > index) chain.proceed(arrayOf(target)) else chain.proceed()
            }
            fun refill(pager: Any) {
                val host = pager.storyPagerHost() ?: return
                if (!mainClass.isInstance(host) || player(host) !== pager) return
                val index = pager.invokeIntGetter("D1") ?: return
                val target = checkIndex(host, pager, index) ?: return
                // wr retains the client's initial-load, pagination and in-flight checks.
                pageCheck.invoke(host, target)
            }
            refillMainRecommendations = { pager -> runCatching { refill(pager) }.onFailure { Log.e(it) } }
        }
        mainClass.declaredMethods.firstOrNull {
            it.name == "Bq" && Modifier.isStatic(it.modifiers) && it.parameterCount == 6 &&
                it.parameterTypes[1] == mainClass && it.parameterTypes[5] == List::class.java
        }?.hookMethod { chain ->
            val incoming = chain.args[5] as? List<*> ?: return@hookMethod chain.proceed()
            if (incoming.isEmpty() || (chain.args[0] != true && !prefetchEnabled)) return@hookMethod chain.proceed()
            val fragment = chain.args[1] ?: return@hookMethod chain.proceed()
            val pager = player(fragment) ?: return@hookMethod chain.proceed()
            fun applyResponse(args: Array<Any?>? = null): Any? {
                val count = if (prefetchEnabled) pager.officialFeedCountReady() else -1
                val result = if (args == null) chain.proceed() else chain.proceed(args)
                // Measure accepted rows after filtering. The native loader clears its in-flight
                // flag after this response returns, so dispatch the next check on the main queue.
                if (count >= 0 && pager.officialFeedCountReady() > count && currentVisibleStoryPlayer() === pager) {
                    mainHandler.post { refillMainRecommendations?.invoke(pager) }
                }
                return result
            }
            if (chain.args[0] != true) return@hookMethod applyResponse()
            // Bq reports a missing video and pauses before issuing W2. Reject the stale batch here.
            if (pager.shouldBlockInitialMainFeedResponse(incoming)) {
                pager.restoreRetainedMainTabIfNeeded()
                pager.restoreGuardedResumeFeedBeforeX2()
                pager.hideStaleEmptyFeedPlaceholder()
                pager.scheduleForegroundPlaybackRecovery()
                Log.trace { "StoryAutoNext: ignored initial main response that would replace the restored feed" }
                return@hookMethod null
            }
            val firstRequest = fragment.javaClass.declaredFields.firstOrNull {
                it.name == "r" && it.type == Boolean::class.javaPrimitiveType
            }?.apply { isAccessible = true }?.getBoolean(fragment) == true
            if (!firstRequest || activityPaused || isInBackground || visibleSessionHost() != HOST_MAIN) {
                return@hookMethod applyResponse()
            }
            fun stringField(name: String): String? = fragment.javaClass.declaredFields.firstOrNull {
                it.name == name && it.type == String::class.java
            }?.apply { isAccessible = true }?.get(fragment) as? String
            val ordered = preserveMainEntryVideo(incoming, pager.storyItemAt(0),
                stringField("o")?.toLongOrNull() ?: 0L, stringField("q"), stringField("p")?.toLongOrNull() ?: 0L)
                ?: return@hookMethod applyResponse()
            Log.trace { "StoryAutoNext: kept requested first story card in entry response" }
            val args = chain.args.toTypedArray()
            args[5] = ordered
            applyResponse(args)
        }
        val switchClass = runCatching { mClassLoader.loadClass("com.bilibili.video.story.b") }.getOrNull() ?: return
        mainClass.hookMethod("n8", String::class.java, switchClass) { chain ->
            player(chain.thisObject)?.captureRetainedMainTab()
            chain.proceed()
        }
        mainClass.hookMethod("p8", String::class.java) { chain ->
            player(chain.thisObject)?.markRetainedMainTabAway()
            chain.proceed()
        }
        mainClass.hookMethod("ik") { chain ->
            if (retainedMainTab?.let { !it.away && !it.returning } == true) {
                clearRetainedMainTab("outer-drag-cancelled")
            }
            chain.proceed()
        }
        mainClass.hookMethod("Yk", Bundle::class.java, String::class.java) { chain ->
            val root = player(chain.thisObject)
            val returning = root?.beginRetainedMainReturn() == true
            val result = chain.proceed()
            if (returning) {
                root?.restoreRetainedMainTabIfNeeded()
                root?.ensureOfficialPlayableFeed("main-tab-return")
                root?.scheduleForegroundMetadataHeal("main-tab-return")
            }
            result
        }
        // Read the actual listener after view creation; InnerClasses metadata and setters may be optimized away.
        val refreshListenerType = runCatching {
            mClassLoader.loadClass("com.bilibili.video.story.view.StoryRefreshLayout\$b")
        }.getOrNull() ?: return
        mainClass.hookMethod("onViewCreated", android.view.View::class.java, Bundle::class.java) { chain ->
            val result = chain.proceed()
            val listener = mainClass.declaredFields.firstOrNull { refreshListenerType.isAssignableFrom(it.type) }
                ?.apply { isAccessible = true }?.get(chain.thisObject)
            val method = listener?.javaClass?.methods?.firstOrNull {
                it.name == "onRefresh" && it.parameterCount == 0
            }
            if (method != null && hookedMainRefreshClasses.add(listener.javaClass)) {
                method.hookMethod { refresh ->
                    clearRetainedMainTab("user-main-refresh")
                    refresh.proceed()
                }
                Log.trace { "StoryAutoNext: hooked main refresh callback" }
            }
            result
        }
    }

    private fun Any.shouldBlockInitialMainFeedResponse(incoming: List<*>): Boolean =
        shouldBlockRetainedMainReplace(incoming) || shouldBlockDeferredW2Replace(incoming) ||
            shouldBlockPostResumeW2Replace(incoming) ||
            (isMainFeedStoryPlayer() && isResumeHandoffArmed() && resumeHandoffHost == HOST_MAIN &&
                wouldReplaceSavedResumeChain(incoming))

    /** Keep the route's exact part as the first row so Bq can use its normal same-video update. */
    private fun preserveMainEntryVideo(
        incoming: List<*>, seed: Any?, aid: Long, bvid: String?, cid: Long,
    ): List<Any?>? {
        if (incoming.isEmpty() || (aid <= 0 && bvid.isNullOrBlank())) return null
        fun matches(item: Any?): Boolean {
            item ?: return false
            val itemCid = item.invokeLongGetter("getCid") ?: 0L
            if (cid > 0 && itemCid != cid) return false
            return if (aid > 0) item.invokeLongGetter("getAid") == aid
            else item.javaClass.cachedStoryMethod("getBvid")?.invoke(item) == bvid
        }
        val matchIndex = incoming.indexOfFirst(::matches)
        if (matchIndex == 0) return null
        val entry = if (matchIndex > 0) incoming[matchIndex] else seed?.takeIf {
            matches(it) && (it.invokeLongGetter("getAid") ?: 0L) > 0 &&
                (it.invokeLongGetter("getCid") ?: 0L) > 0 &&
                it.javaClass.cachedStoryMethod("isPlayableVideo")?.invoke(it) == true
        } ?: return null
        return ArrayList<Any?>(incoming.size + 1).apply {
            add(entry)
            incoming.forEachIndexed { index, item -> if (index != matchIndex) add(item) }
        }
    }

    private fun clearOuterTabHandoff() {
        outerTabHandoffId = null
        outerTabHandoffSourceHost = null
        outerTabHandoffPending = false
        outerTabHandoffSetAtMs = 0L
        cancelOuterTabHandoffCatchUp()
    }

    private fun scheduleOuterTabHandoffCatchUp() {
        if (!outerTabHandoffPending) return
        cancelOuterTabHandoffCatchUp()
        val runnable = Runnable {
            outerTabHandoffCatchUpRunnable = null
            if (!outerTabHandoffPending || activityPaused || isInBackground) return@Runnable
            if (System.currentTimeMillis() - outerTabHandoffSetAtMs > OUTER_TAB_HANDOFF_TTL_MS) {
                clearOuterTabHandoff()
                return@Runnable
            }
            val player = when (visibleSessionHost()) {
                HOST_SPACE -> upSpaceStoryPlayer
                else -> mainFeedStoryPlayer
            } ?: activeStoryPlayer ?: run {
                clearOuterTabHandoff()
                return@Runnable
            }
            if (player.playerHostName() != visibleSessionHost()) return@Runnable
            player.finishOuterTabHandoffAfterW2()
            if (outerTabHandoffPending) clearOuterTabHandoff()
        }
        outerTabHandoffCatchUpRunnable = runnable
        mainHandler.postDelayed(runnable, 900L)
    }

    /** Save the leaving tab's playing video before session keys are cleared for the target tab w2(). */
    private fun captureOuterTabHandoffBeforeSwitch() {
        val targetHost = visibleSessionHost()
        val sourcePlayer = when (targetHost) {
            HOST_SPACE -> mainFeedStoryPlayer
            else -> upSpaceStoryPlayer
        }
        val sourceD1 = sourcePlayer?.invokeIntGetter("D1", "getIndex") ?: -1
        outerTabHandoffId = sourcePlayer?.resolveOuterTabHandoffIdentity(sourceD1)
            ?: playingStoryKey?.takeUnless { isWeakStoryIdentity(it) }
            ?: activeStoryKey?.takeUnless { isWeakStoryIdentity(it) }
            ?: playingStoryKey
            ?: activeStoryKey
        outerTabHandoffSourceHost = when (targetHost) {
            HOST_SPACE -> HOST_MAIN
            else -> HOST_SPACE
        }
        if (outerTabHandoffId != null) {
            outerTabHandoffPending = true
            outerTabHandoffSetAtMs = System.currentTimeMillis()
            Log.trace {
                "StoryAutoNext: outer tab handoff from $outerTabHandoffSourceHost " +
                    "id=$outerTabHandoffId -> $targetHost"
            }
        } else {
            outerTabHandoffSourceHost = null
            outerTabHandoffPending = false
            outerTabHandoffSetAtMs = 0L
        }
    }

    private fun Any.shouldSyncOuterTabHandoff(): Boolean {
        if (!outerTabHandoffPending) return false
        if (appBackgroundResumeHandoffEligible) return false
        if (System.currentTimeMillis() - outerTabHandoffSetAtMs > OUTER_TAB_HANDOFF_TTL_MS) {
            Log.trace { "StoryAutoNext: outer tab handoff expired id=$outerTabHandoffId" }
            clearOuterTabHandoff()
            return false
        }
        val handoffId = outerTabHandoffId ?: return false
        val sourceHost = outerTabHandoffSourceHost ?: return false
        val myHost = playerHostName() ?: return false
        if (myHost != visibleSessionHost()) return false
        if (myHost == sourceHost) return false
        return handoffId.isNotBlank()
    }

    /** Best identity to carry across outer tabs — prefer full bvid/cid over engine unknown/cid (log 053810). */
    private fun Any.resolveOuterTabHandoffIdentity(d1: Int): String? {
        val fromF1 = currentStoryIdentity()?.takeUnless { isWeakStoryIdentity(it) }
        val fromAdapter = if (d1 >= 0) storyIdentityAt(d1)?.takeUnless { isWeakStoryIdentity(it) } else null
        val fromEngine = captureEnginePlayingIdentity()?.takeUnless { isWeakStoryIdentity(it) }
        return fromF1 ?: fromAdapter ?: fromEngine
            ?: currentStoryIdentity()
            ?: if (d1 >= 0) storyIdentityAt(d1) else null
            ?: captureEnginePlayingIdentity()
    }

    private fun isWeakStoryIdentity(id: String?): Boolean {
        if (id.isNullOrBlank()) return true
        val parts = id.split('/', limit = 2)
        val bvid = parts.getOrNull(0)
        val cid = parts.getOrNull(1)?.toLongOrNull() ?: 0L
        return bvid.isNullOrBlank() || bvid == "unknown" || cid <= 0L
    }

    /** Resolve unknown/cid handoff to the feed row's full bvid/cid after w2 adapter resume. */
    private fun Any.canonicalHandoffIdentity(handoffId: String): String {
        if (!isWeakStoryIdentity(handoffId)) return handoffId
        val idx = indexOfStoryIdentity(handoffId)
        if (idx < 0) return handoffId
        return storyIdentityAt(idx)?.takeUnless { isWeakStoryIdentity(it) } ?: handoffId
    }

    /**
     * Run only after target tab StoryPagerPlayer.w2() — adapter/F1 are live (log 053810: pre-w2 false match).
     */
    private fun Any.finishOuterTabHandoffAfterW2(): Boolean {
        if (!shouldSyncOuterTabHandoff()) return false
        val rawHandoff = outerTabHandoffId ?: return false
        val handoffId = canonicalHandoffIdentity(rawHandoff)
        val idx = indexOfStoryIdentity(handoffId).takeIf { it >= 0 }
            ?: indexOfStoryIdentity(rawHandoff).takeIf { it >= 0 }
        if (idx == null) {
            Log.trace {
                "StoryAutoNext: outer tab handoff miss id=$rawHandoff count=${invokeIntGetter("N1")}"
            }
            clearOuterTabHandoff()
            return false
        }
        val d1 = invokeIntGetter("D1", "getIndex") ?: -1
        val pagerId = currentStoryIdentity() ?: storyIdentityAt(d1.coerceAtLeast(0))
        // User swiped ahead on this tab — never F2 backward for stale handoff (log 034854).
        if (d1 > idx && pagerId != null &&
            !identitiesMatch(pagerId, handoffId) &&
            !identitiesMatch(pagerId, rawHandoff)
        ) {
            Log.trace {
                "StoryAutoNext: outer tab handoff skip backward F2 d1=$d1 -> $idx " +
                    "current=$pagerId handoff=$handoffId"
            }
            clearOuterTabHandoff()
            return false
        }
        if (d1 != idx) {
            Log.trace { "StoryAutoNext: outer tab handoff F2 d1=$d1 -> $idx id=$handoffId" }
            syncPagerToEngineIndex(idx, handoffId)
        }
        val engineId = captureEnginePlayingIdentity()
        val atIdx = currentStoryIdentity() ?: storyIdentityAt(idx)
        val freshSwitch = System.currentTimeMillis() - outerTabHandoffSetAtMs < 2_500L
        val needsRebind = freshSwitch ||
            isWeakStoryIdentity(rawHandoff) ||
            !enginePlayingAtPager(idx) ||
            atIdx == null || engineId == null ||
            !identitiesMatch(atIdx, engineId) ||
            !identitiesMatch(atIdx, handoffId)
        if (needsRebind) {
            Log.trace {
                "StoryAutoNext: outer tab handoff rebind idx=$idx id=$handoffId " +
                    "pager=$atIdx engine=$engineId fresh=$freshSwitch"
            }
            rebindOuterTabHandoffAt(idx, handoffId)
        }
        playingStoryKey = handoffId
        activeStoryKey = handoffId
        trackedIndex = idx
        liveEngineIndex = idx
        trackedIndexHost = playerHostName()
        clearOuterTabHandoff()
        Log.trace { "StoryAutoNext: outer tab handoff done idx=$idx id=$handoffId" }
        return true
    }

    /** Pager index matches handoff id but StoryPlayer.l() is still on another clip — force x2 at D1. */
    private fun Any.rebindOuterTabHandoffAt(d1: Int, handoffId: String) {
        if (d1 < 0) return
        clearNativeStartPositionField()
        clearOfficialAdapterPlayingMarkerIfNeeded()
        withStoryPagerActiveFlag {
            syncOfficialPagerIndex(d1)
            notifyOfficialPageMetadata(d1)
            syncStoryPlayerDirectorIndex(d1)
            invokeOfficialPlayAtD1(smooth = false)
        }
        captureEnginePlayingIdentity()?.let {
            if (identitiesMatch(it, handoffId)) {
                playingStoryKey = it
                activeStoryKey = it
            }
        }
    }

    /**
     * Outer tab switch while activity is still visible — not true background; stop bg polling.
     * Keep the actual card handoff on the official path:
     * StoryVideoActivity asks the leaving fragment for StoryShareData/Bundle and passes them into
     * the entering fragment's Mc()/Yk(). Forcing our own cross-tab F2/x2 here races the official
     * UP-space refresh and can land on a different video.
     */
    private fun reconcileForegroundOnOuterTabSwitch() {
        foregroundMetadataHealGeneration++
        if (activityPaused) return
        clearOuterTabHandoff()
        if (isInBackground || polling) {
            isInBackground = false
            backgroundSessionHost = null
            stopEndPolling()
            Log.trace {
                "StoryAutoNext: outer tab foreground — stop bg polling host=${visibleSessionHost()}"
            }
        }
        appBackgroundResumeHandoffEligible = false
        clearPausedResumeIntent("outer-tab-switch")
        postResumeFeedGuardUntilMs = 0L
        finishAppBackgroundResumeSession()
        cancelForegroundResumeHandoff()
        mainFeedStoryPlayer?.clearNativeStartPositionField()
        upSpaceStoryPlayer?.clearNativeStartPositionField()
        // Drop cross-tab keys before target tab w2(); log 00:16:36 had main-feed id on UP d1=0.
        playingStoryKey = null
        activeStoryKey = null
        trackedIndex = -1
        liveEngineIndex = -1
        backgroundEngineMoved = false
        backgroundEngineIndex = -1
        trackedIndexHost = visibleSessionHost()
        when (visibleSessionHost()) {
            HOST_SPACE -> upSpaceStoryPlayer?.let { activeStoryPlayer = it }
            else -> mainFeedStoryPlayer?.let { activeStoryPlayer = it }
        }
        // A recreated main adapter may still be empty until Yk restores its retained chain.
        currentVisibleStoryPlayer()?.hideStaleEmptyFeedPlaceholder()
        val host = visibleSessionHost()
        val generation = ++outerTabRenderRecoveryGeneration
        listOf(200L, 600L, 1_200L).forEach { delay ->
            mainHandler.postDelayed({
                if (generation != outerTabRenderRecoveryGeneration || activityPaused || isInBackground ||
                    visibleSessionHost() != host
                ) return@postDelayed
                val player = currentVisibleStoryPlayer() ?: return@postDelayed
                if (player.readOfficialPagerStateQ() != 3) return@postDelayed
                if (!player.isRenderAttachedToCurrentHolder() ||
                    !player.officialAdapterPlayingMarkerBlocksX2AtD1()
                ) {
                    if (!player.rebindOfficialSurfaceAtD1("outer-tab visible render")) {
                        player.postOfficialSurfaceRebindAfterAppBgResume()
                    }
                }
                player.restoreCurrentHolderRenderNotification()
                player.hideStaleEmptyFeedPlaceholder()
                player.scheduleForegroundPlaybackRecovery()
            }, delay)
        }
    }

    private fun Any.syncVisibleTabTrackingAfterW2() {
        if (isInBackground || activityPaused) return
        if (playerHostName() != visibleSessionHost()) return
        if (!backgroundEngineMoved) {
            val d1 = invokeIntGetter("D1", "getIndex") ?: -1
            val engineIdx = captureEnginePlayingIndex()
            val engineId = captureEnginePlayingIdentity() ?: playingStoryKey
            if (engineIdx >= 0 && d1 >= 0 && engineId != null) {
                val pagerId = storyIdentityAt(d1)
                if (!identitiesMatch(engineId, pagerId)) {
                    trackedIndex = engineIdx
                    liveEngineIndex = engineIdx
                    playingStoryKey = engineId
                    activeStoryKey = engineId
                    trackedIndexHost = playerHostName()
                    Log.trace { "StoryAutoNext: w2 tracking from engine=$engineIdx id=$engineId " +
                            "(d1=$d1 preloaded/stale pager)" }
                    scheduleForegroundMetadataHeal("w2-engine-ahead")
                    captureActiveStoryPlayer(this)
                    return
                }
            }
            if (d1 >= 0 && trackedIndex > d1) {
                val pagerId = storyIdentityAt(d1)
                val sessionId = playingStoryKey ?: activeStoryKey
                if (sessionId != null && pagerId != null && !identitiesMatch(sessionId, pagerId)) {
                    Log.trace { "StoryAutoNext: w2 keep session tracked=$trackedIndex live=$liveEngineIndex " +
                            "(d1=$d1 stale pager after recreate)" }
                    captureActiveStoryPlayer(this)
                    return
                }
            }
        }
        // Official w2 only resumes adapter — never realigns indices; refresh metadata only.
        syncPlayerTrackingFromPager("w2-visible", full = false)
        captureActiveStoryPlayer(this)
    }

    /** Outer ViewPager tab → session host (authoritative over stale activeStoryPlayer). */
    private fun visibleSessionHost(): String =
        if (visibleOuterTabIndex == 1) HOST_SPACE else HOST_MAIN

    /** Drop stale companion state only when StoryVideoActivity is finishing — not lock-screen recreate. */
    private fun resetStorySessionOnActivityBoundary(reason: String) {
        clearRetainedMainTab(reason)
        foregroundCompletion = null
        foregroundMetadataHealGeneration++
        clearPausedResumeIntent("activity-boundary")
        isInBackground = false
        activityPaused = false
        backgroundSessionHost = null
        backgroundEngineMoved = false
        backgroundEngineIndex = -1
        backgroundEngineHost = null
        backgroundEnginePlayerId = -1
        appBackgroundResumeHandoffEligible = false
        liveEngineIndex = -1
        trackedIndex = -1
        trackedIndexHost = null
        playingStoryKey = null
        officialPlayModeTemporarilyForced = false
        pagerSyncInProgressPlayerId = -1
        officialX2RebindInProgress = false
        clearOuterTabHandoff()
        resumeHandoffHost = null
        resumeFeedSnapshot = null
        clearSpaceSnapshots()
        cancelPendingSurfaceRebind("activity-boundary")
        cancelPostResumeCatchUp()
        postResumeFeedGuardUntilMs = 0L
        cancelForegroundResumeHandoff()
        stopEndPolling()
        Log.trace { "StoryAutoNext: reset session ($reason)" }
    }

    private fun preferredBackgroundResumeTabIndex(): Int? {
        val host = backgroundEngineHost ?: resumeHandoffHost ?: backgroundSessionHost
        return when (host) {
            HOST_SPACE -> 1
            HOST_MAIN -> 0
            else -> null
        }
    }

    private fun forceActivityOuterTab(activity: Any, index: Int, reason: String) {
        val pager = runCatching {
            activity.javaClass.declaredFields.firstOrNull { f ->
                f.type.name == "com.bilibili.video.story.view.StoryViewPager"
            }?.apply { isAccessible = true }?.get(activity)
        }.getOrNull() ?: return
        runCatching {
            val current = pager.javaClass.methods.firstOrNull {
                it.name == "getCurrentItem" && it.parameterTypes.isEmpty()
            }?.invoke(pager) as? Int
            if (current == index) {
                Log.trace {
                    "StoryAutoNext: keep outer tab index=$index host=${visibleSessionHost()} reason=$reason"
                }
                return
            }
            val method = pager.javaClass.methods.firstOrNull {
                it.name == "setCurrentItem" &&
                    it.parameterTypes.contentEquals(
                        arrayOf(Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType)
                    )
            } ?: pager.javaClass.methods.firstOrNull {
                it.name == "setCurrentItem" &&
                    it.parameterTypes.contentEquals(arrayOf(Int::class.javaPrimitiveType))
            } ?: return
            if (method.parameterTypes.size == 2) {
                method.invoke(pager, index, false)
            } else {
                method.invoke(pager, index)
            }
            Log.trace { "StoryAutoNext: force outer tab index=$index host=${visibleSessionHost()} reason=$reason" }
        }.onFailure { Log.e(it) }
    }

    private fun syncVisibleOuterTabFromActivity(
        activity: Any,
        preferBackgroundSession: Boolean = false,
        forcePreferredTab: Boolean = false,
    ) {
        if (preferBackgroundSession) {
            preferredBackgroundResumeTabIndex()?.let { preferred ->
                if (visibleOuterTabIndex != preferred) {
                    visibleOuterTabIndex = preferred
                    Log.trace {
                        "StoryAutoNext: keep bg resume outer tab index=$preferred " +
                            "host=${visibleSessionHost()}"
                    }
                }
                if (forcePreferredTab) {
                    forceActivityOuterTab(activity, preferred, "bg-resume-post")
                } else {
                    Log.trace {
                        "StoryAutoNext: defer force outer tab on bg-resume index=$preferred " +
                            "host=${visibleSessionHost()}"
                    }
                }
                return
            }
        }
        val pager = runCatching {
            activity.javaClass.declaredFields.firstOrNull { f ->
                f.type.name == "com.bilibili.video.story.view.StoryViewPager"
            }?.apply { isAccessible = true }?.get(activity)
        }.getOrNull() ?: return
        val index = runCatching {
            pager.javaClass.getMethod("getCurrentItem").invoke(pager) as? Int
        }.getOrNull() ?: return
        if (visibleOuterTabIndex != index) {
            visibleOuterTabIndex = index
            Log.trace { "StoryAutoNext: outer tab index=$index host=${visibleSessionHost()}" }
        }
    }

    /**
     * Track StoryVideoActivity outer tab (main feed vs UP space).
     * onPause runs before fragment u2/w2 so bg session picks the visible tab.
     */
    private fun hookStoryVideoActivityTab() {
        val activityClass = runCatching {
            Class.forName("com.bilibili.video.story.StoryVideoActivity", false, mClassLoader)
        }.getOrNull() ?: return
        activityClass.hookMethod("dispatchTouchEvent", MotionEvent::class.java) { chain ->
            val event = chain.args[0] as? MotionEvent ?: return@hookMethod chain.proceed()
            if (!activityClass.isInstance(chain.thisObject)) return@hookMethod chain.proceed()
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    pendingStorySwipe = null
                    if (!activityPaused && !isInBackground && pausedResumeIdentity != null) clearPausedResumeIntent("user-touch")
                    if (!swipeAssistEnabled && !prefetchEnabled) return@hookMethod chain.proceed()
                    val owner = currentVisibleStoryPlayer()
                    val height = (chain.thisObject as? android.app.Activity)?.window?.decorView?.height ?: 0
                    storyFlick = if (!activityPaused && !isInBackground && owner != null && height > 0) {
                        val index = owner.invokeIntGetter("D1", "getIndex") ?: -1
                        val item = owner.storyItemAt(index)
                        val awaitingFirstRow = item == null && index in -1..0 && owner.officialFeedCountReady() <= 0
                        StoryFlick(owner, if (awaitingFirstRow) 0 else index, item, event.x, event.y, height,
                            System.identityHashCode(owner) == lastFlickOwnerId && event.downTime - lastFlickEnd in 0..300L,
                            awaitingFirstRow)
                    } else null
                    lastFlickEnd = -1L
                    lastFlickOwnerId = 0
                }
                MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> storyFlick = null
            }
            val result = chain.proceed()
            if (event.actionMasked == MotionEvent.ACTION_UP) {
                val flick = storyFlick
                storyFlick = null
                if (flick != null) finishStoryFlick(flick, event)
            }
            result
        }
        activityClass.hookMethod("onDestroy") { chain ->
            val finishing = runCatching {
                chain.thisObject.javaClass.getMethod("isFinishing").invoke(chain.thisObject) as? Boolean
            }.getOrNull() == true
            if (finishing) {
                resetStorySessionOnActivityBoundary("onDestroy finishing")
            }
            chain.proceed()
        }
        activityClass.hookMethod("onCreate", Bundle::class.java) { chain ->
            if (chain.args[0] == null) clearRetainedMainTab("new-story-activity")
            chain.proceed()
        }
        activityClass.hookMethod("onPause") { chain ->
            pendingStorySwipe = null
            foregroundCompletion = null
            storyFlick = null
            lastFlickEnd = -1L
            lastFlickOwnerId = 0
            if (!activityPaused) currentVisibleStoryPlayer()?.capturePausedResumeIntent()
            activityPaused = true
            foregroundNonLoopStory?.let { story ->
                foregroundNonLoopStory = null
                if (!isAutoNextEnabled() && story.readOfficialPlayMode() != 2) {
                    story.javaClass.cachedStoryMethod("setLooping", Boolean::class.javaPrimitiveType!!)?.invoke(story, true)
                }
            }
            syncVisibleOuterTabFromActivity(chain.thisObject)
            chain.proceed()
        }
        activityClass.hookMethod("onWindowFocusChanged", Boolean::class.javaPrimitiveType!!) { chain ->
            val result = chain.proceed()
            if (chain.args[0] == true) currentVisibleStoryPlayer()?.retryForegroundCompletion()
            result
        }
        activityClass.hookMethod("onResume") { chain ->
            val wasBackgroundResume = activityPaused || isInBackground ||
                appBackgroundResumeHandoffEligible || backgroundEngineMoved
            activityPaused = false
            syncVisibleOuterTabFromActivity(chain.thisObject, preferBackgroundSession = wasBackgroundResume)
            chain.proceed()
            if (wasBackgroundResume && isAutoNextEnabled()) {
                syncVisibleOuterTabFromActivity(
                    chain.thisObject,
                    preferBackgroundSession = true,
                    forcePreferredTab = true,
                )
                mainHandler.post {
                    currentVisibleStoryPlayer()?.restoreOfficialForegroundChainAfterBackground("activity-onResume")
                }
            }
        }
        val storySwitchParamClass = runCatching {
            Class.forName("com.bilibili.video.story.b", false, mClassLoader)
        }.getOrNull()
        if (storySwitchParamClass != null) {
            activityClass.hookMethod(
                "i9",
                Int::class.javaPrimitiveType!!,
                Boolean::class.javaPrimitiveType!!,
                storySwitchParamClass,
            ) { chain ->
                val before = visibleOuterTabIndex
                val result = chain.proceed()
                val preferBg = activityPaused || isInBackground ||
                    appBackgroundResumeHandoffEligible || backgroundEngineMoved
                syncVisibleOuterTabFromActivity(chain.thisObject, preferBackgroundSession = preferBg)
                if (visibleOuterTabIndex != before) {
                    Log.trace {
                        "StoryAutoNext: outer tab selected index=$visibleOuterTabIndex " +
                            "host=${visibleSessionHost()} source=i9"
                    }
                    reconcileForegroundOnOuterTabSwitch()
                }
                result
            }
        }
        val pagerListenerClass = runCatching {
            Class.forName("com.bilibili.video.story.u", false, mClassLoader)
        }.getOrNull() ?: return
        pagerListenerClass.hookMethod("onPageSelected", Int::class.javaPrimitiveType!!) { chain ->
            val index = chain.args[0] as Int
            preferredBackgroundResumeTabIndex()?.let { preferred ->
                if ((activityPaused || isInBackground || appBackgroundResumeHandoffEligible || backgroundEngineMoved) &&
                    index != preferred
                ) {
                    Log.trace {
                        "StoryAutoNext: ignore transient outer tab index=$index during bg resume, " +
                            "prefer=$preferred host=${if (preferred == 1) HOST_SPACE else HOST_MAIN}"
                    }
                    return@hookMethod chain.proceed()
                }
            }
            if (visibleOuterTabIndex != index) {
                visibleOuterTabIndex = index
                Log.trace { "StoryAutoNext: outer tab selected index=$index host=${visibleSessionHost()}" }
                reconcileForegroundOnOuterTabSwitch()
            }
            chain.proceed()
        }
        Log.s("StoryAutoNext: hooked StoryVideoActivity tab tracking")
    }

    /** Tab that owns bg auto-next: explicit session, visible tab, then fallbacks. */
    private fun currentBackgroundSessionHost(): String? =
        backgroundSessionHost
            ?: visibleSessionHost().takeIf { isInBackground }
            ?: activeStoryPlayer?.playerHostName()
            ?: trackedIndexHost

    /** Player that owns background auto-next for the visible tab. */
    private fun storyPlayerForBackgroundAutoNext(): Any? {
        when (visibleSessionHost()) {
            HOST_SPACE -> {
                upSpaceStoryPlayer?.let { return it }
                activeStoryPlayer?.takeIf { it.playerHostName() == HOST_SPACE }?.let { return it }
            }
            else -> {
                mainFeedStoryPlayer?.let { return it }
                activeStoryPlayer?.takeIf { it.isMainFeedStoryPlayer() }?.let { return it }
            }
        }
        if (backgroundEngineHost == HOST_SPACE) {
            return upSpaceStoryPlayer ?: activeStoryPlayer
        }
        return mainFeedStoryPlayer ?: activeStoryPlayer
    }

    /** UP space tab is idle while main-feed outer tab is visible. */
    private fun isUpSpacePlayerWithoutBgSession(host: String?): Boolean =
        host == HOST_SPACE && visibleSessionHost() != HOST_SPACE

    /** Only the player on the visible outer tab should toggle bg loop / polling. */
    private fun Any.shouldManageBackgroundLoopMode(): Boolean {
        val host = playerHostName() ?: return false
        val visible = visibleSessionHost()
        if (host == HOST_SPACE && storyPagerTag() == "StorySpaceFragment") {
            return visible == HOST_SPACE
        }
        if (isMainFeedStoryPlayer()) {
            return visible == HOST_MAIN
        }
        return false
    }

    /** StoryPagerPlayer tag, e.g. "StoryVideoFragment" / "StorySpaceFragment" (field f208454a). */
    private fun Any.storyPagerTag(): String? = runCatching {
        javaClass.declaredFields.firstOrNull { f ->
            if (f.type != String::class.java) return@firstOrNull false
            f.isAccessible = true
            val v = f.get(this) as? String
            v == "StoryVideoFragment" || v == "StorySpaceFragment"
        }?.apply { isAccessible = true }?.get(this) as? String
    }.getOrNull()

    /** Host fragment bound via I2(host) -> StoryPagerPlayer field F (action.f). */
    private fun Any.storyPagerHost(): Any? = runCatching {
        val actionHostType = runCatching {
            Class.forName("com.bilibili.video.story.action.f", false, javaClass.classLoader)
        }.getOrNull()
        val field = javaClass.declaredFields.firstOrNull { f ->
            f.name == "F" || (actionHostType != null && actionHostType.isAssignableFrom(f.type))
        } ?: return@runCatching null
        field.isAccessible = true
        field.get(this)
    }.getOrNull()

    private fun Any.storyPagerHostClass(): String? = storyPagerHost()?.javaClass?.name

    private fun rememberStoryPlayerHost(player: Any, host: Any?) {
        if (host == null) return
        val hostName = host.javaClass.name
        if (hostName !in setOf(HOST_MAIN, HOST_SPACE)) return
        playerHostByInstance[System.identityHashCode(player)] = hostName
        if (hostName == HOST_MAIN) {
            mainFeedStoryPlayer = player
        }
        if (hostName == HOST_SPACE) {
            upSpaceStoryPlayer = player
            host.captureSpacePageSnapshotIfNeeded("remember-player")
            host.captureRelatedVideoDataSnapshotIfNeeded()
        }
        if (player === activeStoryPlayer) {
            activeStoryHost = host
            trackedIndexHost = hostName
        }
    }

    /**
     * Sync story keys from this player's pager. [full]=true also realigns tracked/live indices
     * (required on outer-tab switch — log 220906: playingStoryKey=UP video, trackedIndex=13).
     */
    private fun Any.syncPlayerTrackingFromPager(source: String, full: Boolean = false) {
        val d1 = invokeIntGetter("D1", "getIndex") ?: return
        val host = playerHostName()
        // F1() = adapter.Z0(D1); prefer over storyIdentityAt when outer tab just resumed.
        val pagerId = currentStoryIdentity() ?: storyIdentityAt(d1)
        if (pagerId == null) {
            if (host != null) {
                trackedIndexHost = host
            }
            if (full) {
                trackedIndex = d1
                liveEngineIndex = d1
            }
            Log.trace { "StoryAutoNext: defer sync — F1 not ready d1=$d1 host=$host source=$source" }
            scheduleForegroundMetadataHeal("sync-$source")
            return
        }
        playingStoryKey = pagerId
        activeStoryKey = pagerId
        if (host != null) {
            trackedIndexHost = host
        }
        if (full) {
            val engineIdx = captureEnginePlayingIndex()
            val engineId = captureEnginePlayingIdentity() ?: playingStoryKey
            val d1Authoritative = engineId != null &&
                identitiesMatch(engineId, pagerId)
            if (!d1Authoritative && trackedIndex > d1 &&
                (engineIdx < 0 || engineIdx <= d1)
            ) {
                // Activity recreate: pager restarts at D1=0 while bg audio/session index is preserved.
                engineId?.let {
                    playingStoryKey = it
                    activeStoryKey = it
                }
            } else if (d1Authoritative || engineIdx <= d1) {
                trackedIndex = d1
                liveEngineIndex = d1
            } else {
                // D1 preloaded ahead of the engine — do not pull tracking to stale pager tail.
                trackedIndex = engineIdx
                liveEngineIndex = engineIdx
                engineId?.let {
                    playingStoryKey = it
                    activeStoryKey = it
                }
            }
            backgroundEngineIndex = -1
            if (!isInBackground) {
                backgroundEngineMoved = false
            }
        }
        SponsorBlockController.rebindStoryFromPager(this)
        Log.trace { "StoryAutoNext: sync tracking d1=$d1 host=$host full=$full source=$source " +
                "(live=$liveEngineIndex tracked=$trackedIndex id=$playingStoryKey)" }
    }

    private fun captureActiveStoryPlayer(player: Any) {
        activeStoryPlayer = player
        rememberMainFeedStoryPlayer(player)
        rememberUpSpaceStoryPlayer(player)
        player.storyPagerHostClass()?.let { hostName ->
            playerHostByInstance[System.identityHashCode(player)] = hostName
            trackedIndexHost = hostName
        }
    }

    /** Do not let the secondary UP-space player replace main-feed tracking during bg playback. */
    private fun captureActiveStoryPlayerIfDominant(player: Any) {
        if (isUpSpacePlayerWithoutBgSession(player.playerHostName())) {
            val activeHost = activeStoryPlayer?.playerHostName()
            if (activeHost == HOST_MAIN && (
                    isInBackground || backgroundEngineMoved || backgroundEngineHost == HOST_MAIN ||
                    backgroundSessionHost == HOST_MAIN
                )
            ) {
                return
            }
        }
        captureActiveStoryPlayer(player)
    }

    /** Direct F2 fallback — prefer [callOfficialPagerAdvance] (D2→F2) which matches official j1/j3 paths. */
    private fun Any.callPagerScroll(index: Int, smooth: Boolean = true): Boolean = runCatching {
        val m = javaClass.methods.firstOrNull {
            it.name == "F2" && it.parameterTypes.size == 2 &&
                it.parameterTypes[0] == Int::class.javaPrimitiveType &&
                it.parameterTypes[1] == Boolean::class.javaPrimitiveType
        } ?: return@runCatching false
        m.isAccessible = true
        m.invoke(this, index, smooth)
        true
    }.getOrElse {
        Log.e(it)
        false
    }

    /**
     * After background engine advance, align ViewPager2/D1 via official D2→F2 + J2.
     * Never W2 (truncates feed). Never forcePlayAtIndex here — h2 without F2 breaks swipe chain.
     */
    private fun Any.syncPagerToEngineIndex(
        preferredIndex: Int,
        targetId: String?,
        attempt: Int = 0,
    ) {
        val playerId = System.identityHashCode(this)
        if (pagerSyncInProgressPlayerId == playerId) {
            Log.trace { "StoryAutoNext: F2 sync reentry blocked preferred=$preferredIndex " +
                    "id=$targetId d1=${invokeIntGetter("D1", "getIndex")}" }
            return
        }
        pagerSyncInProgressPlayerId = playerId
        try {
            syncPagerToEngineIndexInner(preferredIndex, targetId, attempt)
        } finally {
            if (pagerSyncInProgressPlayerId == playerId) {
                pagerSyncInProgressPlayerId = -1
            }
        }
    }

    private fun Any.syncPagerToEngineIndexInner(
        preferredIndex: Int,
        targetId: String?,
        attempt: Int = 0,
    ) {
        if (!ownsActiveBackgroundResumeSession()) {
            Log.trace {
                "StoryAutoNext: skip F2 sync foreign handoff preferred=$preferredIndex id=$targetId " +
                    "host=${playerHostName()} resumeHost=$resumeHandoffHost bgHost=$backgroundEngineHost"
            }
            return
        }
        val isSpaceEmptyBeforeSync = playerHostName() == HOST_SPACE &&
            (invokeIntGetter("N1") ?: 0) <= 0
        if (attempt == 0 && !isSpaceEmptyBeforeSync) {
            restoreResumeFeedSnapshotIfNeeded()
        }
        var resolved = resolveCatchUpIndex(preferredIndex, targetId)
        if (resolved < 0 && attempt == 0 &&
            tryRecoverHandoffPager(preferredIndex, targetId, "F2 sync")
        ) {
            finishForegroundResumeHandoffIfPending(this)
            finishAppBackgroundResumeSession()
            return
        }
        if (resolved < 0) {
            restoreResumeFeedSnapshotIfNeeded()
            resolved = resolveCatchUpIndex(preferredIndex, targetId)
        }
        if (resolved < 0) {
            val count = invokeIntGetter("N1") ?: 0
            if (count <= 0 && playerHostName() == HOST_SPACE) {
                requestOfficialPagerInForVisibleHost("F2-sync-space-empty")
                if (attempt < 8) {
                    mainHandler.postDelayed({
                        runCatching {
                            syncPagerToEngineIndexInner(preferredIndex, targetId, attempt + 1)
                        }.onFailure { Log.e(it) }
                    }, 250L)
                    Log.trace {
                        "StoryAutoNext: wait official space feed before F2 preferred=$preferredIndex " +
                            "id=$targetId attempt=$attempt"
                    }
                    return
                }
            }
            if (count <= 0 && (resumeHandoffId != null || resumeFeedSnapshot != null)) {
                restoreResumeFeedSnapshotIfNeeded()
                val restored = resolveCatchUpIndex(preferredIndex, targetId)
                if (restored >= 0) {
                    syncPagerToEngineIndexInner(restored, targetId, attempt)
                    return
                }
                if (attempt < 8) {
                    mainHandler.postDelayed({
                        runCatching {
                            syncPagerToEngineIndexInner(preferredIndex, targetId, attempt + 1)
                        }.onFailure { Log.e(it) }
                    }, 250L)
                    Log.trace {
                        "StoryAutoNext: keep handoff on empty feed preferred=$preferredIndex " +
                            "id=$targetId attempt=$attempt"
                    }
                    return
                }
                Log.trace {
                    "StoryAutoNext: keep handoff session after empty-feed F2 failure " +
                        "preferred=$preferredIndex id=$targetId"
                }
                scheduleForegroundMetadataHeal("F2-empty-feed-keep-handoff")
                return
            }
            if (attempt < 4) {
                val delayMs = when (attempt) {
                    0 -> 16L
                    1 -> 50L
                    2 -> 120L
                    else -> 250L
                }
                mainHandler.postDelayed({
                    runCatching {
                        syncPagerToEngineIndexInner(preferredIndex, targetId, attempt + 1)
                    }.onFailure { Log.e(it) }
                }, delayMs)
                return
            }
            Log.trace { "StoryAutoNext: F2 sync failed preferred=$preferredIndex " +
                    "count=${invokeIntGetter("N1")} id=$targetId" }
            reconcileEngineToVisiblePagerOnSyncFailure(preferredIndex, targetId)
            finishForegroundResumeHandoffIfPending(this)
            finishAppBackgroundResumeSession()
            return
        }
        val d1Before = invokeIntGetter("D1", "getIndex") ?: -1
        val pagerIdBefore = if (d1Before >= 0) storyIdentityAt(d1Before) else null
        if (d1Before == resolved && (targetId == null || identitiesMatch(pagerIdBefore, targetId))) {
            applyOfficialResumePosition()
            clearBackgroundSession(resolved, targetId)
            if (readOfficialPagerStateQ() == 3) {
                if (!rebindOfficialSurfaceAtD1("x2 after F2 align skip")) {
                    postOfficialSurfaceRebindAfterAppBgResume()
                }
            } else {
                postOfficialSurfaceRebindAfterAppBgResume()
            }
            Log.trace { "StoryAutoNext: pager already at index=$resolved id=$targetId" }
            finishForegroundResumeHandoffIfPending(this)
            finishAppBackgroundResumeSession()
            return
        }
        Log.trace { "StoryAutoNext: F2 sync start engine=$resolved pager=$d1Before id=$targetId" }
        applyOfficialPagerAlign(resolved, targetId, attempt = 0)
    }

    /** Official D2→F2 + J2; retry until D1 matches — same stack as official w2 resume catch-up. */
    private fun Any.applyOfficialPagerAlign(resolved: Int, targetId: String?, attempt: Int) {
        withStoryPagerActiveFlag {
            applyOfficialResumePosition()
            callOfficialPagerAdvance(resolved, smooth = false)
            syncOfficialPagerIndex(resolved)
            trackedIndex = resolved
            liveEngineIndex = resolved
            targetId?.let { playingStoryKey = it }
        }
        val d1 = invokeIntGetter("D1", "getIndex") ?: -1
        val pagerId = if (d1 >= 0) storyIdentityAt(d1) else null
        val f1Id = this.currentStoryIdentity()
        // F1() = adapter.Z0(D1) drives title/author; D1 alone is not enough (log: d1=16 F1=other).
        val identityOk = targetId == null ||
            (identitiesMatch(pagerId, targetId) && identitiesMatch(f1Id, targetId))
        if (d1 == resolved && identityOk) {
            syncStoryPlayerDirectorIndex(resolved)
            // jadx i3→x2 binds holder after F2; F2 alone leaves frozen frame + audio (log 00:17:19).
            if (readOfficialPagerStateQ() == 3) {
                if (!rebindOfficialSurfaceAtD1("x2 after F2 sync ok")) {
                    postOfficialSurfaceRebindAfterAppBgResume()
                }
            } else {
                postOfficialSurfaceRebindAfterAppBgResume()
            }
            clearBackgroundSession(resolved, targetId)
            Log.trace { "StoryAutoNext: F2 sync ok index=$resolved id=$targetId d1=$d1 F1=$f1Id" }
            finishForegroundResumeHandoffIfPending(this)
            finishAppBackgroundResumeSession()
            return
        }
        if (attempt < 4) {
            val delayMs = when (attempt) {
                0 -> 16L
                1 -> 50L
                2 -> 120L
                else -> 250L
            }
            mainHandler.postDelayed({
                runCatching {
                    applyOfficialPagerAlign(resolved, targetId, attempt + 1)
                }.onFailure { Log.e(it) }
            }, delayMs)
            return
        }
        Log.trace { "StoryAutoNext: F2 sync incomplete index=$resolved id=$targetId " +
                "d1=$d1 F1=$f1Id attempt=$attempt" }
        if (reconcileEngineToVisiblePagerOnSyncFailure(resolved, targetId)) {
            return
        }
        finishForegroundResumeHandoffIfPending(this)
        finishAppBackgroundResumeSession()
    }

    /**
     * When F2 retries exhaust: prefer visible F1 in foreground (fixes empty title/cover after
     * bg handoff). Background may still force engine h2 when pager cannot catch up.
     */
    private fun Any.reconcileEngineToVisiblePagerOnSyncFailure(
        preferredIndex: Int,
        targetId: String?,
    ): Boolean {
        restoreResumeFeedSnapshotIfNeeded()
        val d1 = invokeIntGetter("D1", "getIndex") ?: 0
        val count = invokeIntGetter("N1") ?: 0
        val f1Id = currentStoryIdentity()
        val syncIndex = preferredIndex.coerceAtLeast(0)
        val visibleId = storyIdentityAt(syncIndex) ?: f1Id
        if (targetId != null && identitiesMatch(visibleId, targetId) &&
            identitiesMatch(f1Id, targetId)
        ) {
            clearBackgroundSession(syncIndex.coerceAtMost(maxOf(count - 1, 0)), targetId)
            Log.trace { "StoryAutoNext: F2 sync skipped — pager already shows target id=$targetId d1=$d1" }
            return false
        }
        Log.trace { "StoryAutoNext: F2 sync gave up — official pager metadata index=$syncIndex " +
                "id=$targetId d1=$d1 count=$count F1=$f1Id" }
        val f1Mismatch = targetId != null && f1Id != null && !identitiesMatch(f1Id, targetId)
        val targetNotInFeed = targetId != null && indexOfStoryIdentity(targetId) < 0
        val feedTooShort = syncIndex >= count
        if (!isInBackground && (f1Mismatch || targetNotInFeed || feedTooShort || count <= 0)) {
            if (count <= 0 && (resumeHandoffId != null || resumeFeedSnapshot != null)) {
                restoreResumeFeedSnapshotIfNeeded()
                Log.trace {
                    "StoryAutoNext: keep handoff session on empty feed after F2 gave up " +
                        "engine=$syncIndex id=$targetId d1=$d1"
                }
                scheduleForegroundMetadataHeal("F2-gave-up-empty-feed")
                return true
            }
            if (tryRecoverHandoffPager(syncIndex, targetId, "F2 gave up")) {
                clearBackgroundSession(
                    resumeHandoffIndex.coerceAtLeast(0),
                    targetId ?: resumeHandoffId ?: f1Id,
                )
                return false
            }
            if (resumeHandoffId != null || resumeFeedSnapshot != null) {
                Log.trace {
                    "StoryAutoNext: keep handoff session engine=$syncIndex id=$targetId " +
                        "d1=$d1 count=$count targetInFeed=${!targetNotInFeed} " +
                        "(skip adopt visible)"
                }
                scheduleForegroundMetadataHeal("F2-gave-up-handoff")
                return true
            }
            if (adoptVisiblePagerAsEngineTruth("F2 gave up")) {
                clearBackgroundSession(
                    (invokeIntGetter("D1", "getIndex") ?: d1).coerceAtLeast(0),
                    currentStoryIdentity() ?: f1Id,
                )
                return false
            }
            if (feedTooShort || targetNotInFeed) {
                Log.trace {
                    "StoryAutoNext: drop stale bg session engine=$syncIndex id=$targetId " +
                        "d1=$d1 count=$count"
                }
                realignEngineTrackingToPager("F2 gave up drop stale", force = true)
            }
        } else if (feedTooShort && targetId != null &&
            identitiesMatch(captureEnginePlayingIdentity(), targetId) &&
            identitiesMatch(f1Id, targetId)
        ) {
            seedNativeStartFromEngineIfNeeded()
            trackedIndex = syncIndex
            liveEngineIndex = syncIndex
            playingStoryKey = targetId
            activeStoryKey = targetId
            Log.trace { "StoryAutoNext: feed truncated — keep engine session id=$targetId idx=$syncIndex" }
        } else if (syncIndex < count) {
            syncOfficialPagerMetadata(syncIndex, smooth = false, targetId)
        }
        if (isInBackground) {
            val engineId = captureEnginePlayingIdentity()
            if (targetId == null || !identitiesMatch(engineId, targetId)) {
                forceEnginePlayAtIndex(syncIndex)
            }
        }
        clearBackgroundSession(
            (invokeIntGetter("D1", "getIndex") ?: syncIndex).coerceAtLeast(0),
            targetId ?: f1Id ?: visibleId,
        )
        return false
    }

    /**
     * Foreground fallback when engine index/id cannot map onto the rebuilt pager.
     * Binds title/cover via f.a + x2 at the visible holder (F1), not stale bg session slot.
     */
    private fun Any.adoptVisiblePagerAsEngineTruth(source: String): Boolean {
        if (isInBackground) return false
        val d1 = invokeIntGetter("D1", "getIndex") ?: -1
        if (d1 < 0) return false
        val f1Id = currentStoryIdentity()
        if (f1Id == null && resumeHandoffId != null) {
            ensureHandoffFeedRestored()
            indexOfStoryIdentity(resumeHandoffId).takeIf { it >= 0 }?.let { idx ->
                return applyHandoffPagerRecovery(idx, resumeHandoffId, source)
            }
        }
        if (!isActiveSameVideoHandoff(f1Id ?: storyIdentityAt(d1))) {
            val engineId = captureEnginePlayingIdentity()
            val visibleId = f1Id ?: storyIdentityAt(d1)
            if (engineId == null || visibleId == null || !identitiesMatch(engineId, visibleId)) {
                clearNativeStartPositionField()
            }
        }
        val atD1 = storyIdentityAt(d1)
        if (atD1 == null) return false
        val engineId = captureEnginePlayingIdentity()
        val visibleId = sequenceOf(f1Id, atD1, engineId, playingStoryKey, activeStoryKey)
            .filterNotNull()
            .firstOrNull { !it.startsWith("unknown/") }
            ?: f1Id ?: atD1 ?: return false
        val visibleIndex = indexOfStoryIdentity(visibleId).takeIf { it >= 0 } ?: d1
        Log.trace {
            "StoryAutoNext: adopt visible pager idx=$visibleIndex id=$visibleId d1=$d1 ($source)"
        }
        trackedIndex = visibleIndex
        liveEngineIndex = visibleIndex
        backgroundEngineIndex = -1
        backgroundEngineMoved = false
        playingStoryKey = visibleId
        activeStoryKey = visibleId
        resumeHandoffIndex = visibleIndex
        resumeHandoffId = visibleId
        clearPostResumeFeedGuard(source)
        withStoryPagerActiveFlag {
            if (visibleIndex != d1) {
                callOfficialPagerAdvance(visibleIndex, smooth = false)
                syncOfficialPagerIndex(visibleIndex)
            }
            notifyOfficialPageMetadata(visibleIndex)
            syncStoryPlayerDirectorIndex(visibleIndex)
        }
        clearOfficialAdapterPlayingMarkerIfNeeded()
        invokeOfficialRecyclerAlignToD1()
        if (readOfficialPagerStateQ() == 3) {
            clearNativeStartPositionField()
            invokeOfficialPlayAtD1(smooth = false)
            scheduleForegroundMetadataHeal("adopt-$source")
        }
        return true
    }

    /** Metadata belongs to the selected card; an old or preloaded engine item cannot select it. */
    private fun Any.refreshForegroundStoryMetadataIfNeeded(source: String): Boolean {
        if (isInBackground || activityPaused) return false
        if (playerHostName() != visibleSessionHost()) return false
        if (!shouldManageBackgroundLoopMode()) return false
        if (System.identityHashCode(this) == pagerSyncInProgressPlayerId) return false
        if (readOfficialPagerStateQ() != 3 || readOfficialPagerScrollState() != 0) return false
        val d1 = invokeIntGetter("D1", "getIndex") ?: -1
        if (d1 !in 0 until officialFeedCountReady()) return false
        val pagerId = storyIdentityAt(d1) ?: return false
        if (appBackgroundResumeHandoffEligible && backgroundEngineMoved &&
            resumeHandoffId != null && identitiesMatch(pagerId, resumeHandoffId)
        ) {
            return false
        }
        val officialPageEvent = source == "page-selected" || source == "pager-idle"
        val lastSelected = runCatching {
            javaClass.getDeclaredField("s").apply { isAccessible = true }.getInt(this)
        }.getOrDefault(-1)
        // onPageSelected normally delivered f.a already; avoid repeating its reports and callbacks.
        if (!officialPageEvent || lastSelected != d1) notifyOfficialPageMetadata(d1)
        val ready = refreshCurrentHolderMetadataIfNeeded()
        val engineId = captureEnginePlayingIdentity()
        if (engineId != null && !identitiesMatch(engineId, pagerId)) {
            Log.trace { "StoryAutoNext: keep selected metadata index=$d1 while engine changes source=$source" }
            return false
        }
        if (engineId != null && !appBackgroundResumeHandoffEligible && !pendingPostW2SurfaceRebind &&
            !backgroundEngineMoved
        ) {
            trackedIndex = d1
            liveEngineIndex = d1
            trackedIndexHost = playerHostName()
            playingStoryKey = pagerId
            activeStoryKey = pagerId
            backgroundEngineIndex = -1
        }
        if (ready) refreshOfficialMediaSessionMetadata()
        return ready
    }

    /** Publish through the bound official session only after the native item matches this card. */
    private fun Any.refreshOfficialMediaSessionMetadata(): Boolean = runCatching {
        if (activityPaused || isInBackground || currentVisibleStoryPlayer() !== this ||
            playerHostName() != visibleSessionHost() || readOfficialPagerStateQ() != 3 ||
            readOfficialPagerScrollState() != 0
        ) return@runCatching false
        val index = invokeIntGetter("D1", "getIndex") ?: return@runCatching false
        val selectedId = storyIdentityAt(index) ?: return@runCatching false
        if (!identitiesMatch(selectedId, captureEnginePlayingIdentity())) return@runCatching false
        val story = innerStoryPlayer() ?: return@runCatching false
        if (story.invokeIntGetter("getState") !in setOf(4, 5)) return@runCatching false
        val handler = story.javaClass.declaredFields.firstOrNull {
            it.type.name == "com.bilibili.video.story.player.StoryVideoPlayHandler"
        }?.apply { isAccessible = true }?.get(story) ?: return@runCatching false
        if (handler.javaClass.cachedStoryMethod("G")?.invoke(handler) != true) return@runCatching false
        val sessionService = story.javaClass.declaredFields.asSequence().mapNotNull { field ->
            runCatching {
                field.isAccessible = true
                val client = field.get(story) ?: return@runCatching null
                client.javaClass.cachedStoryMethod("getService")?.invoke(client)
            }.getOrNull()
        }.firstOrNull { it.javaClass.name == "su1.g" } ?: return@runCatching false
        val refresh = sessionService.javaClass.cachedStoryMethod("G") ?: return@runCatching false
        refresh.invoke(sessionService)
        true
    }.getOrElse {
        Log.e(it)
        false
    }

    private fun Any.readOfficialPagerScrollState(): Int = runCatching {
        javaClass.getDeclaredField("R").apply { isAccessible = true }.getInt(this)
    }.getOrDefault(0)

    /** Rebind only a reused holder whose model still belongs to another card. No feed reload. */
    private fun Any.refreshCurrentHolderMetadataIfNeeded(): Boolean = runCatching {
        val index = invokeIntGetter("D1", "getIndex") ?: return@runCatching false
        val item = storyItemAt(index) ?: return@runCatching false
        val adapter = getStoryVideoAdapter() ?: return@runCatching false
        val holder = adapter.javaClass.getMethod("Y0", Int::class.javaPrimitiveType).invoke(adapter, index)
            ?: return@runCatching false
        val controller = holder.javaClass.cachedStoryMethod("x1")?.invoke(holder) ?: return@runCatching false
        if (controller.javaClass.cachedStoryMethod("isAttachedToWindow")?.invoke(controller) != true) {
            return@runCatching false
        }
        val readData = controller.javaClass.cachedStoryMethod("getMData") ?: return@runCatching false
        if (!identitiesMatch(readData.invoke(controller)?.storyIdentity(), item.storyIdentity())) {
            val rebind = holder.javaClass.methods.firstOrNull {
                it.name == "N1" && it.parameterCount == 1 && it.parameterTypes[0].isInstance(item)
            }?.apply { isAccessible = true } ?: return@runCatching false
            // Official N1 updates the controller and sends onDataChanged to its widgets.
            rebind.invoke(holder, item)
            Log.trace { "StoryAutoNext: rebound selected holder metadata index=$index" }
        }
        identitiesMatch(readData.invoke(controller)?.storyIdentity(), item.storyIdentity())
    }.getOrElse {
        Log.e(it)
        false
    }

    private fun Any.isForegroundMetadataTargetCurrent(index: Int, id: String?, generation: Int): Boolean =
        generation == foregroundMetadataHealGeneration && !activityPaused && !isInBackground &&
            currentVisibleStoryPlayer() === this && playerHostName() == visibleSessionHost() &&
            invokeIntGetter("D1", "getIndex") == index &&
            (id == null || identitiesMatch(storyIdentityAt(index), id))

    private fun Any.scheduleForegroundMetadataHeal(source: String) {
        if (activityPaused || isInBackground || playerHostName() != visibleSessionHost()) return
        val generation = ++foregroundMetadataHealGeneration
        val index = invokeIntGetter("D1", "getIndex") ?: return
        scheduleForegroundMetadataHealAttempt(source, index, storyIdentityAt(index), generation, 0)
    }

    private fun Any.scheduleForegroundMetadataHealAttempt(
        source: String, index: Int, id: String?, generation: Int, attempt: Int,
    ) {
        if (attempt > 3) return
        val delayMs = when (attempt) {
            0 -> 0L
            1 -> 32L
            2 -> 96L
            else -> 200L
        }
        mainHandler.postDelayed({
            if (!isForegroundMetadataTargetCurrent(index, id, generation)) return@postDelayed
            runCatching {
                if (!refreshForegroundStoryMetadataIfNeeded(source)) {
                    if (attempt == 3) {
                        repairSettledForegroundPlaybackIfNeeded()
                    } else {
                        scheduleForegroundMetadataHealAttempt(source, index, id, generation, attempt + 1)
                    }
                }
            }.onFailure { Log.e(it) }
        }, delayMs)
    }

    /** After bounded metadata retries, repair only a ready core still playing another settled card. */
    private fun Any.repairSettledForegroundPlaybackIfNeeded(): Boolean = runCatching {
        if (activityPaused || isInBackground || currentVisibleStoryPlayer() !== this ||
            playerHostName() != visibleSessionHost() || readOfficialPagerStateQ() != 3 ||
            readOfficialPagerScrollState() != 0 || isForegroundSeekHandoffActive() || backgroundEngineMoved
        ) return@runCatching false
        val index = invokeIntGetter("D1", "getIndex") ?: return@runCatching false
        val selectedId = storyIdentityAt(index) ?: return@runCatching false
        val engineId = captureEnginePlayingIdentity() ?: return@runCatching false
        if (identitiesMatch(selectedId, engineId)) return@runCatching false
        val story = innerStoryPlayer() ?: return@runCatching false
        if (story.invokeIntGetter("getState") !in setOf(4, 5)) return@runCatching false
        val handler = story.javaClass.declaredFields.firstOrNull {
            it.type.name == "com.bilibili.video.story.player.StoryVideoPlayHandler"
        }?.apply { isAccessible = true }?.get(story) ?: return@runCatching false
        // A pending resource resolve can legitimately show the old frame for a moment.
        if (handler.javaClass.cachedStoryMethod("G")?.invoke(handler) != true ||
            !refreshCurrentHolderMetadataIfNeeded() || !ensureOfficialPlayableFeed("settled-page")
        ) return@runCatching false
        clearOfficialAdapterPlayingMarkerIfNeeded()
        invokeOfficialPlayAtD1(smooth = false)
        Log.trace { "StoryAutoNext: rebound mismatched settled playback index=$index" }
        true
    }.getOrElse {
        Log.e(it)
        false
    }

    /**
     * Official programmatic page change: D2 -> F2 (adapter.m1 + ViewPager2.setCurrentItem).
     * Foreground auto-next uses smooth=true; background uses smooth=false (no fake swipe anim).
     */
    private fun Any.callOfficialPagerAdvance(index: Int, smooth: Boolean): Boolean = runCatching {
        if (index < 0) return@runCatching false
        val d2 = javaClass.methods.firstOrNull {
            it.name == "D2" && it.parameterCount == 2 &&
                it.parameterTypes[0] == Int::class.javaPrimitiveType &&
                it.parameterTypes[1] == Boolean::class.javaPrimitiveType
        }
        if (d2 != null) {
            d2.isAccessible = true
            d2.invoke(this, index, smooth)
        } else {
            callPagerScroll(index, smooth)
        }
        true
    }.getOrElse {
        Log.e(it)
        false
    }

    /** StoryVideoFragment.f.a(index) — refresh title/author when onPageSelected did not run. */
    private fun Any.notifyOfficialPageMetadata(index: Int) {
        runCatching {
            val field = javaClass.declaredFields.firstOrNull {
                it.type.name == "com.bilibili.video.story.player.f"
            } ?: return@runCatching
            field.isAccessible = true
            val listener = field.get(this) ?: return@runCatching
            val method = listener.javaClass.methods.firstOrNull {
                it.name == "a" && it.parameterCount == 1 &&
                    it.parameterTypes[0] == Int::class.javaPrimitiveType
            } ?: return@runCatching
            method.isAccessible = true
            method.invoke(listener, index)
        }.onFailure { Log.e(it) }
    }

    /**
     * jadx F2/D2 + K2/J2: adapter.m1 + setCurrentItem, PlayHandler.T(index,-1,null).
     * M2 (director.play) is W2 bulk-reload only — not part of j1/G2 per-step advance.
     */
    private fun Any.syncOfficialPagerPosition(index: Int, smooth: Boolean) {
        callOfficialPagerAdvance(index, smooth)
        syncOfficialPagerIndex(index)
    }

    /** Foreground programmatic advance (j1 uses D2 smooth=true; report path uses G2/F2 smooth=false). */
    private fun Any.syncOfficialPagerMetadata(index: Int, smooth: Boolean, targetId: String? = null) {
        syncOfficialPagerPosition(index, smooth)
        val f1Id = currentStoryIdentity()
        if (targetId != null && !identitiesMatch(f1Id, targetId)) {
            notifyOfficialPageMetadata(index)
        }
    }

    /** jadx StoryPagerPlayer.v1: scroll inner RecyclerView to D1 (t2 when Q=4 && N1>1). */
    private fun Any.invokeOfficialRecyclerAlignToD1() {
        runCatching {
            val v1 = javaClass.declaredMethods.firstOrNull {
                it.name == "v1" && it.parameterCount == 0
            } ?: return@runCatching
            v1.isAccessible = true
            v1.invoke(this)
        }.onFailure { Log.e(it) }
    }

    /**
     * StoryPagerPlayer.I must be true for D2/h2()-gated paths; u2 clears I while Q=4 inactive.
     * jadx h2(): return I || Q==2; j3 unregisters OnPageChangeCallback so setCurrentItem won't
     * fire onPageSelected/x2/f.a — must call J2 + f.a manually after F2.
     */
    private fun Any.withStoryPagerActiveFlag(block: () -> Unit) {
        val fieldI = javaClass.declaredFields.firstOrNull {
            it.name == "I" && it.type == Boolean::class.javaPrimitiveType
        }
        if (fieldI == null) {
            block()
            return
        }
        fieldI.isAccessible = true
        val wasI = fieldI.getBoolean(this)
        if (!wasI) fieldI.setBoolean(this, true)
        try {
            block()
        } finally {
            if (!wasI) fieldI.setBoolean(this, wasI)
        }
    }

    /**
     * Background per-episode pager sync — mirror official j1: D2→F2→J2→f.a (I=true for h2 gate).
     * j3 unregisters OnPageChangeCallback; engine h2 is separate while Q=4 blocks x2 at D1.
     */
    private fun Any.syncBackgroundPagerStep(index: Int, targetId: String?) {
        withStoryPagerActiveFlag {
            syncOfficialPagerPosition(index, smooth = false)
            notifyOfficialPageMetadata(index)
            syncStoryPlayerDirectorIndex(index)
        }
        var d1 = invokeIntGetter("D1", "getIndex") ?: -1
        if (d1 != index) {
            callOfficialPagerAdvance(index, smooth = false)
            syncOfficialPagerIndex(index)
            notifyOfficialPageMetadata(index)
            syncStoryPlayerDirectorIndex(index)
            d1 = invokeIntGetter("D1", "getIndex") ?: -1
        }
        if (d1 != index) {
            invokeOfficialRecyclerAlignToD1()
            d1 = invokeIntGetter("D1", "getIndex") ?: -1
        }
        if (d1 != index) {
            Log.trace { "StoryAutoNext: bg pager step incomplete expected=$index d1=$d1 id=$targetId" }
        }
    }

    /** StoryPagerPlayer.J2(index, -1, null) -> StoryPlayer.t2 -> PlayHandler.T (official page index). */
    private fun Any.syncOfficialPagerIndex(index: Int) {
        runCatching {
            val j2 = javaClass.methods.firstOrNull {
                it.name == "J2" && it.parameterCount == 3 &&
                    it.parameterTypes[0] == Int::class.javaPrimitiveType &&
                    it.parameterTypes[1] == Int::class.javaPrimitiveType
            } ?: return@runCatching
            j2.isAccessible = true
            j2.invoke(this, index, -1, null)
        }.onFailure { Log.e(it) }
    }

    /** StoryPlayer.M2(index) — jadx W2 only: setCurrentItem(f208481u,false) then M2 (not j1/G2). */
    private fun Any.syncStoryPlayerDirectorIndex(index: Int) {
        runCatching {
            val storyPlayer = javaClass.declaredFields.firstOrNull {
                it.type.name == "com.bilibili.video.story.player.StoryPlayer"
            }?.apply { isAccessible = true }?.get(this) ?: return@runCatching
            val m2 = storyPlayer.javaClass.methods.firstOrNull {
                it.name == "M2" && it.parameterCount == 1 &&
                    it.parameterTypes[0] == Int::class.javaPrimitiveType
            } ?: return@runCatching
            m2.isAccessible = true
            m2.invoke(storyPlayer, index)
        }.onFailure { Log.e(it) }
    }

    private fun clearBackgroundSession(index: Int, targetId: String?) {
        armPostResumeFeedGuard("clear-background-session")
        backgroundEngineMoved = false
        backgroundEngineIndex = -1
        backgroundEngineHost = null
        backgroundEnginePlayerId = -1
        trackedIndex = index
        liveEngineIndex = index
        targetId?.let {
            playingStoryKey = it
            activeStoryKey = it
        }
        cancelPostResumeCatchUp()
    }

    private fun armPostResumeFeedGuard(reason: String) {
        if (isInBackground) return
        if (resumeHandoffCount < 2) return
        if (resumeFeedSnapshot == null && resumeHandoffId == null) return
        postResumeFeedGuardUntilMs = System.currentTimeMillis() + 12_000L
        Log.trace {
            "StoryAutoNext: arm post-resume feed guard reason=$reason " +
                "saved=$resumeHandoffCount idx=$resumeHandoffIndex id=$resumeHandoffId"
        }
    }

    private fun Any.shouldBlockPostResumePagerReset(index: Int): Boolean {
        if (System.currentTimeMillis() > postResumeFeedGuardUntilMs) return false
        if (!ownsResumeHandoffHost()) return false
        val targetIndex = resumeHandoffIndex
        if (targetIndex < 0 || index >= targetIndex) return false
        // After the handoff has restored the correct page, the user may immediately swipe to
        // the previous item. Only block obvious official resets back toward the list head.
        if (targetIndex - index <= 1) return false
        return resumeHandoffCount > targetIndex || resumeHandoffId != null
    }

    private fun Any.alignBeforePostResumeX2IfNeeded(source: String): Boolean {
        if (officialX2RebindInProgress) return true
        if (isInBackground || activityPaused) return true
        if (System.currentTimeMillis() > postResumeFeedGuardUntilMs) return true
        if (!ownsResumeHandoffHost()) return true
        val d1 = invokeIntGetter("D1", "getIndex") ?: return true
        val targetIndex = resumeHandoffIndex
        if (targetIndex <= d1 || targetIndex < 0) return true
        if (targetIndex - d1 <= 1) {
            clearPostResumeFeedGuard("$source-adjacent-page")
            return true
        }
        val targetId = resumeHandoffId ?: storyIdentityAt(targetIndex) ?: playingStoryKey
        val sessionId = playingStoryKey ?: activeStoryKey ?: captureEnginePlayingIdentity()
        if (targetId != null && sessionId != null && !identitiesMatch(targetId, sessionId)) {
            clearPostResumeFeedGuard("x2-target-mismatch")
            return true
        }
        val resolved = resolveCatchUpIndex(targetIndex, targetId)
        if (resolved < 0) {
            Log.trace {
                "StoryAutoNext: block $source x2 reset d1=$d1 target=$targetIndex " +
                    "count=${invokeIntGetter("N1")} id=$targetId"
            }
            return false
        }
        withStoryPagerActiveFlag {
            callOfficialPagerAdvance(resolved, smooth = false)
            syncOfficialPagerIndex(resolved)
            trackedIndex = resolved
            liveEngineIndex = resolved
            targetId?.let {
                playingStoryKey = it
                activeStoryKey = it
            }
        }
        Log.trace {
            "StoryAutoNext: align before $source x2 d1=$d1 -> $resolved " +
                "target=$targetIndex id=$targetId count=${invokeIntGetter("N1")}"
        }
        return true
    }

    private fun Any.resolveGuardedW2TargetIndex(incoming: List<*>, requestedIndex: Int): Int {
        if (resumeFeedRestoreInProgress) return requestedIndex
        if (!shouldBlockPostResumePagerReset(requestedIndex.coerceAtLeast(0))) return requestedIndex
        val handoffId = resumeHandoffId
        val byId = if (handoffId != null) {
            incoming.indexOfFirst { item -> identitiesMatch(item?.storyIdentity(), handoffId) }
        } else {
            -1
        }
        return when {
            byId >= 0 -> byId
            resumeHandoffIndex in incoming.indices -> resumeHandoffIndex
            else -> requestedIndex
        }
    }

    /**
     * Seed f208480t only when bg engine ran ahead and w2 will F2 catch-up.
     * Simple bg pause: official inactive (Q=4) already saves position into f208480t — do not touch.
     */
    private fun Any.shouldCaptureForegroundResumeHandoff(runSync: Boolean, @Suppress("UNUSED_PARAMETER") managesBg: Boolean): Boolean {
        if (!isAutoNextEnabled()) return false
        if (!appBackgroundResumeHandoffEligible) return false
        if (!backgroundEngineMoved || !runSync) return false
        val host = playerHostName()
        if (backgroundSessionHost != null && host != null && host != backgroundSessionHost) {
            return false
        }
        return true
    }

    /** Capture engine position; f208480t is written in applyOfficialResumePosition() right before F2→x2. */
    private fun Any.beginForegroundResumeHandoff(targetId: String?, runSync: Boolean) {
        val pos = liveStoryPlayerCoreFrom()
            ?.invokeLongGetter("getCurrentPosition", "getRealCurrentPosition") ?: 0L
        if (pos < BACKGROUND_RESUME_MIN_MS) return
        pendingForegroundHandoffPosMs = pos
        pendingForegroundHandoffId = targetId
        pendingForegroundHandoffPlayerId = System.identityHashCode(this)
        foregroundHandoffStoryPlayer = this
        Log.trace { "StoryAutoNext: capture bg resume pos=$pos id=$targetId runSync=$runSync" }
    }

    /**
     * Official resume: StoryPlayer.d.onStateChanged(3) seeks f208480t once then clears it.
     * w2/i3() may zero t (jadx i3 J-branch); must re-write immediately before F2→x2→h2.
     */
    private fun Any.applyOfficialResumePosition(): Boolean {
        if (!appBackgroundResumeHandoffEligible) return false
        if (pendingForegroundHandoffPlayerId != System.identityHashCode(this)) return false
        val pos = pendingForegroundHandoffPosMs
        if (pos < BACKGROUND_RESUME_MIN_MS) return false
        val d1 = invokeIntGetter("D1", "getIndex") ?: -1
        val pagerId = if (d1 >= 0) currentStoryIdentity() ?: storyIdentityAt(d1) else null
        val handoffId = pendingForegroundHandoffId
        if (handoffId != null && pagerId != null && !identitiesMatch(handoffId, pagerId)) {
            return false
        }
        val clamped = clampSeekPosition(pos, storyDurationAt(d1))
        setNativeStartPosition(clamped, handoffId ?: pagerId)
        Log.trace { "StoryAutoNext: apply f208480t=$clamped before F2→x2 (official seek-on-prepare)" }
        return true
    }

    /** jadx StoryPagerPlayer.Q — 3=active; x2/d2() no-op when Q!=3. */
    private fun Any.readOfficialPagerStateQ(): Int? = runCatching {
        javaClass.declaredFields.firstOrNull {
            it.name == "Q" && it.type == Int::class.javaPrimitiveType
        }?.apply { isAccessible = true }?.getInt(this)
    }.getOrNull()

    /**
     * jadx StoryVideoAdapter.w1 returns null when storyDetail == f206257h ("+++has play").
     * App bg (u2 only, Q stays 3) keeps f206257h; j3(FALSE) clears via L1(null, 1).
     */
    private fun Any.getStoryVideoAdapter(): Any? = runCatching {
        javaClass.declaredFields.firstOrNull {
            it.type.name == "com.bilibili.video.story.StoryVideoAdapter"
        }?.apply { isAccessible = true }?.get(this)
    }.getOrNull()

    /** True when adapter playing marker equals Z0(D1) — official x2/w1 would no-op ("+++has play"). */
    private fun Any.officialAdapterPlayingMarkerBlocksX2AtD1(): Boolean = runCatching {
        val adapter = getStoryVideoAdapter() ?: return false
        val d1 = invokeIntGetter("D1", "getIndex") ?: return false
        if (d1 < 0) return false
        val z0 = adapter.javaClass.methods.firstOrNull {
            it.name == "Z0" && it.parameterCount == 1 &&
                it.parameterTypes[0] == Int::class.javaPrimitiveType
        } ?: return false
        z0.isAccessible = true
        val atD1 = z0.invoke(adapter, d1) ?: return false
        val atD1Id = atD1.storyIdentity()
        generateSequence<Class<*>>(adapter.javaClass) { it.superclass }
            .flatMap { it.declaredFields.asSequence() }.any { field ->
            // The other StoryDetail field (i) is the previously detached card, not a bound surface.
            if (field.name !in setOf("h", "f206257h") ||
                field.type.name != "com.bilibili.video.story.StoryDetail"
            ) return@any false
            field.isAccessible = true
            val marker = field.get(adapter) ?: return@any false
            identitiesMatch(marker.storyIdentity(), atD1Id)
        }
    }.getOrDefault(false)

    private fun Any.clearOfficialAdapterPlayingMarkerIfNeeded() {
        if (!officialAdapterPlayingMarkerBlocksX2AtD1()) return
        runCatching {
            val adapter = getStoryVideoAdapter() ?: return@runCatching
            val l1 = adapter.javaClass.methods.firstOrNull {
                it.name == "L1" && it.parameterCount == 2
            } ?: return@runCatching
            l1.isAccessible = true
            // jadx j3(FALSE): StoryVideoAdapter.L1(null, 1)
            l1.invoke(adapter, null, 1)
        }.onFailure { Log.e(it) }
    }

    /** True when the live engine is actually playing the item at [d1], not just stale index equality. */
    private fun Any.enginePlayingAtPager(d1: Int): Boolean {
        if (d1 < 0) return false
        val atD1 = storyIdentityAt(d1) ?: currentStoryIdentity() ?: return false
        val liveId = captureEnginePlayingIdentity() ?: return false
        if (!identitiesMatch(liveId, atD1)) return false
        val engineIdx = captureEnginePlayingIndex()
        if (engineIdx == d1) return true
        return indexOfStoryIdentity(liveId) == d1
    }

    /** When i3 J-branch zeroed f208480t, re-seed from live engine before x2 seek-on-prepare. */
    private fun Any.seedNativeStartFromEngineIfNeeded() {
        if (applyOfficialResumePosition()) return
        if (applyRetainedMainPositionIfNeeded()) return
        if (applyPausedResumePositionIfNeeded()) return
        if (outerTabHandoffPending) {
            clearNativeStartPositionField()
            return
        }
        val d1 = invokeIntGetter("D1", "getIndex") ?: -1
        val pagerId = if (d1 >= 0) currentStoryIdentity() ?: storyIdentityAt(d1) else null
        val engineId = captureEnginePlayingIdentity() ?: playingStoryKey ?: activeStoryKey
        if (pagerId == null || engineId == null || !identitiesMatch(pagerId, engineId)) {
            if (shouldClearStaleNativeStartOnPageBind(pagerId ?: "")) {
                clearNativeStartPositionField()
            }
            Log.trace {
                "StoryAutoNext: skip f208480t seed pager=$pagerId engine=$engineId d1=$d1"
            }
            return
        }
        if (!enginePlayingAtPager(d1)) {
            clearNativeStartPositionField()
            Log.trace {
                "StoryAutoNext: skip f208480t seed — engine idx=${captureEnginePlayingIndex()} " +
                    "!= d1=$d1 id=$pagerId"
            }
            return
        }
        if (!isActiveSameVideoHandoff(pagerId) &&
            !pendingPostW2SurfaceRebind &&
            !(backgroundEngineMoved && !isInBackground && !activityPaused)
        ) {
            Log.trace {
                "StoryAutoNext: skip f208480t seed — not same-video handoff pager=$pagerId"
            }
            return
        }
        val pos = liveStoryPlayerCoreFrom()
            ?.invokeLongGetter("getCurrentPosition", "getRealCurrentPosition") ?: return
        if (pos < BACKGROUND_RESUME_MIN_MS) {
            clearNativeStartPositionField()
            return
        }
        val clamped = clampSeekPosition(pos, storyDurationAt(d1))
        setNativeStartPosition(clamped, pagerId)
        Log.trace { "StoryAutoNext: seed f208480t=$clamped id=$pagerId before x2 rebind" }
    }

    private fun Any.isActiveSameVideoHandoff(pagerId: String?): Boolean {
        if (pagerId == null) return false
        pendingForegroundHandoffId?.let { handoffId ->
            if (pendingForegroundHandoffPosMs >= BACKGROUND_RESUME_MIN_MS &&
                identitiesMatch(handoffId, pagerId)
            ) {
                return true
            }
        }
        if (appBackgroundResumeHandoffEligible || pendingPostW2SurfaceRebind) {
            resumeHandoffId?.let { if (identitiesMatch(it, pagerId)) return true }
            val engineId = captureEnginePlayingIdentity() ?: playingStoryKey ?: activeStoryKey
            if (engineId != null && identitiesMatch(engineId, pagerId)) return true
        }
        if (outerTabHandoffPending) return false
        return false
    }

    /** Foreground swipe to a new item — drop stale seek-on-prepare from the previous clip only. */
    private fun Any.shouldClearStaleNativeStartOnPageBind(pagerId: String): Boolean {
        if (isInBackground || activityPaused) return false
        if (pendingPostW2SurfaceRebind) return false
        val engineId = captureEnginePlayingIdentity() ?: playingStoryKey ?: activeStoryKey
        if (engineId != null && !identitiesMatch(engineId, pagerId)) return true
        lastNativeStartIdentity?.let { if (!identitiesMatch(it, pagerId)) return true }
        return false
    }

    /** True during bg→fg resume when f208480t must be preserved through F2/x2. */
    private fun Any.isForegroundSeekHandoffActive(): Boolean {
        if (appBackgroundResumeHandoffEligible || pendingPostW2SurfaceRebind) return true
        if (pendingForegroundHandoffPlayerId == System.identityHashCode(this) &&
            pendingForegroundHandoffPosMs >= BACKGROUND_RESUME_MIN_MS
        ) {
            return true
        }
        return false
    }

    /** Foreground pager page change — clear stale seek unless resuming the same clip after background. */
    private fun Any.shouldClearNativeStartOnForegroundPageChange(targetIndex: Int): Boolean {
        if (isInBackground || activityPaused) return false
        if (isForegroundSeekHandoffActive()) return false
        val currentD1 = invokeIntGetter("D1", "getIndex") ?: -1
        return targetIndex != currentD1
    }

    private fun clampSeekPosition(posMs: Long, durationMs: Long): Long {
        if (durationMs <= 0L) return posMs
        val maxSeek = (durationMs - END_THRESHOLD_MS).coerceAtLeast(0L)
        return posMs.coerceIn(0L, maxSeek)
    }

    private fun Any.storyDurationAt(index: Int): Long {
        liveStoryPlayerCoreFrom()?.invokeLongGetter("getDuration", "getRealDuration")
            ?.takeIf { it > 0L }?.let { return it }
        val raw = runCatching {
            val item = storyItemAt(index) ?: return 0L
            (item.javaClass.getDeclaredMethod("getDuration").apply { isAccessible = true }
                .invoke(item) as? Number)?.toLong() ?: 0L
        }.getOrDefault(0L)
        if (raw <= 0L) return 0L
        // StoryDetail.duration is usually seconds; f208480t and player core use ms.
        return if (raw < 100_000L) raw * 1000L else raw
    }

    /** Zero StoryPagerPlayer.f208480t so the next prepare does not inherit a stale seek. */
    private fun Any.clearNativeStartPositionField() {
        val d1 = invokeIntGetter("D1", "getIndex") ?: -1
        clearNativeStartPositionIfSeeded(this)
        lastNativeStartIdentity = null
        Log.trace { "StoryAutoNext: clear f208480t d1=$d1" }
    }

    /**
     * Drop stale seek-on-prepare when F1/D1 is not the video the engine (or handoff) is resuming.
     * Log 06:04:35 seeded f208480t=487598 at d1=8 while engine still held the previous item.
     */
    private fun Any.guardNativeStartPositionForPagerItem() {
        if (applyOfficialResumePosition()) return
        if (applyRetainedMainPositionIfNeeded()) return
        // The old core may already be gone while the restored card still owns a user pause.
        if (applyPausedResumePositionIfNeeded()) return
        val d1 = invokeIntGetter("D1", "getIndex") ?: -1
        val pagerId = if (d1 >= 0) currentStoryIdentity() ?: storyIdentityAt(d1) else null
        val handoffId = pendingForegroundHandoffId
        val handoffPending = handoffId != null &&
            pendingForegroundHandoffPosMs >= BACKGROUND_RESUME_MIN_MS &&
            pendingForegroundHandoffPlayerId == System.identityHashCode(this) &&
            pagerId != null &&
            identitiesMatch(handoffId, pagerId)
        if (handoffPending) return
        val engineId = captureEnginePlayingIdentity() ?: playingStoryKey ?: activeStoryKey
        // Same-video bg→fg: keep seeded f208480t through x2 (log 071435 cleared → freeze).
        if (pagerId != null && engineId != null && identitiesMatch(pagerId, engineId) &&
            enginePlayingAtPager(d1) &&
            (appBackgroundResumeHandoffEligible || pendingPostW2SurfaceRebind)
        ) {
            return
        }
        if (pagerId == null || engineId == null || !identitiesMatch(pagerId, engineId)) {
            clearNativeStartPositionField()
        }
    }

    /** StoryPagerPlayer.x2 — bind holder + h2 at D1; triggers official f208480t consume on prepare. */
    private fun Any.invokeOfficialPlayAtD1(smooth: Boolean = false) {
        guardNativeStartPositionForPagerItem()
        runCatching {
            val x2 = javaClass.declaredMethods.firstOrNull {
                it.name == "x2" && it.parameterCount == 1 &&
                    it.parameterTypes[0] == Boolean::class.javaPrimitiveType
            } ?: return@runCatching
            x2.isAccessible = true
            officialX2RebindInProgress = true
            try {
                x2.invoke(this, smooth)
            } finally {
                officialX2RebindInProgress = false
            }
        }.onFailure { Log.e(it) }
    }

    /**
     * i3→x2 runs on onPagerIn before w2. Block only during bg-resume handoff when D1 does not
     * match the engine slot (stale D1=0 or preloaded ahead). After w2 clears eligible, user swipes
     * are never blocked — see finishAppBackgroundResumeSession in completeW2ResumeHandoffCycle.
     */
    private fun Any.shouldBlockOfficialX2ForBgResume(): Boolean {
        if (officialX2RebindInProgress) return false
        if (retainedMainReturnIndex() >= 0) return false
        // Background auto-next needs official x2 to bind/play the newly selected holder.
        // Only suppress stale x2 during the foreground resume handoff window.
        if (isInBackground || activityPaused) return false
        if (!appBackgroundResumeHandoffEligible) return false
        if (playerHostName() != visibleSessionHost()) return false
        if (!backgroundEngineMoved && shouldRetainPausedResume()) return false
        val d1 = invokeIntGetter("D1", "getIndex") ?: -1
        if (d1 < 0) return false
        val engineId = captureEnginePlayingIdentity() ?: playingStoryKey ?: activeStoryKey
        val pagerId = storyIdentityAt(d1)
        if (engineId != null && pagerId != null && identitiesMatch(engineId, pagerId)) {
            return false
        }
        val pending = resolvePendingEngineIndex(d1)
        if (pending > d1) return true
        if (engineId != null && pagerId != null && !identitiesMatch(engineId, pagerId)) {
            return true
        }
        return false
    }

    /**
     * Force w1 bind after bg: clear stale f206257h, align RecyclerView, then x2 at D1.
     * Official i3→x2 may run before w2 but w1 no-ops on "+++has play" — must clear first.
     */
    private fun Any.rebindOfficialSurfaceAtD1(logTag: String): Boolean {
        val q = readOfficialPagerStateQ()
        if (q != 3) {
            Log.trace { "StoryAutoNext: $logTag skipped inactive Q=$q" }
            return false
        }
        val d1 = invokeIntGetter("D1", "getIndex") ?: -1
        val count = officialFeedCountReady()
        if (d1 !in 0 until count || storyItemAt(d1) == null) {
            Log.trace { "StoryAutoNext: $logTag wait for playable list d1=$d1 count=$count" }
            return false
        }
        if (!ensureOfficialPlayableFeed(logTag)) return false
        val pending = resolvePendingEngineIndex(d1)
        if (pending > d1) {
            Log.trace { "StoryAutoNext: $logTag skip rebind — F2 pending engine=$pending d1=$d1 " +
                    "(w2 will sync)" }
            return false
        }
        if (d1 >= 0 && trackedIndex > d1 && !backgroundEngineMoved) {
            val sessionId = playingStoryKey ?: activeStoryKey
            val pagerId = storyIdentityAt(d1)
            if (sessionId != null && pagerId != null && !identitiesMatch(sessionId, pagerId)) {
                Log.trace { "StoryAutoNext: $logTag skip rebind — d1=$d1 stale vs tracked=$trackedIndex" }
                return false
            }
        }
        seedNativeStartFromEngineIfNeeded()
        clearOfficialAdapterPlayingMarkerIfNeeded()
        invokeOfficialRecyclerAlignToD1()
        invokeOfficialPlayAtD1(smooth = false)
        val bound = officialAdapterPlayingMarkerBlocksX2AtD1() && isRenderAttachedToCurrentHolder()
        Log.trace { "StoryAutoNext: $logTag (d1=$d1, Q=$q bound=$bound)" }
        if (!bound) Log.trace {
            val markers = getStoryVideoAdapter()?.let { adapter ->
                generateSequence<Class<*>>(adapter.javaClass) { it.superclass }
                    .flatMap { it.declaredFields.asSequence() }.filter {
                    it.type.name == "com.bilibili.video.story.StoryDetail"
                }.joinToString { field ->
                    field.isAccessible = true
                    "${field.name}=${field.get(adapter)?.storyIdentity()}"
                }
            }
            "StoryAutoNext: rebind state pager=${storyIdentityAt(d1)} " +
                "engine=${captureEnginePlayingIdentity()} markers=$markers"
        }
        if (bound && (appBackgroundResumeHandoffEligible ||
                System.currentTimeMillis() <= postResumeFeedGuardUntilMs)
        ) scheduleForegroundPlaybackRecovery()
        return bound
    }

    private fun Any.currentOfficialStoryController(): Any? = runCatching {
        val adapter = getStoryVideoAdapter() ?: return@runCatching null
        val index = invokeIntGetter("D1", "getIndex") ?: return@runCatching null
        val holder = adapter.javaClass.getMethod("Y0", Int::class.javaPrimitiveType).invoke(adapter, index)
            ?: return@runCatching null
        holder.javaClass.cachedStoryMethod("x1")?.invoke(holder)
    }.getOrNull()

    private fun Any.hasPendingRetainedMainContent(): Boolean {
        if (!isMainFeedStoryPlayer()) return false
        val saved = retainedMainTab ?: return false
        if (!saved.away && !(saved.returning && saved.returnPlayer === this)) return false
        return identitiesMatch(saved.rows.getOrNull(saved.index)?.storyIdentity(), saved.identity)
    }

    /** A retained original chain is content even before Yk/W2 has refilled the adapter. */
    private fun Any.hideStaleEmptyFeedPlaceholder(): Boolean = runCatching {
        if (activityPaused || isInBackground || playerHostName() != visibleSessionHost()) {
            return@runCatching false
        }
        val index = invokeIntGetter("D1", "getIndex") ?: return@runCatching false
        if ((index !in 0 until officialFeedCountReady() || storyItemAt(index) == null) &&
            !hasPendingRetainedMainContent()
        ) {
            return@runCatching false
        }
        val host = storyPagerHost() ?: return@runCatching false
        val root = host.javaClass.cachedStoryMethod("getView")?.invoke(host) ?: return@runCatching false
        val resources = root.javaClass.cachedStoryMethod("getResources")?.invoke(root)
            ?: return@runCatching false
        val id = resources.javaClass.cachedStoryMethod("getIdentifier",
            String::class.java, String::class.java, String::class.java)
            ?.invoke(resources, "emptyView", "id", "tv.danmaku.bili") as? Int
            ?: return@runCatching false
        if (id == 0) return@runCatching false
        val empty = root.javaClass.cachedStoryMethod("findViewById", Int::class.javaPrimitiveType!!)
            ?.invoke(root, id) ?: return@runCatching false
        if (empty.javaClass.cachedStoryMethod("getVisibility")?.invoke(empty) != 0) {
            return@runCatching false
        }
        val setVisibility = empty.javaClass.cachedStoryMethod("setVisibility", Int::class.javaPrimitiveType!!)
            ?: return@runCatching false
        setVisibility.invoke(empty, 8)
        Log.trace { "StoryAutoNext: reconciled restored nonempty feed placeholder index=$index" }
        true
    }.getOrElse {
        Log.e(it)
        false
    }

    /** StoryPlayer's shared render view lives beside the cards, in the active Activity window. */
    private fun Any.isRenderAttachedToCurrentHolder(): Boolean = runCatching {
        val controller = currentOfficialStoryController() ?: return@runCatching false
        val render = innerStoryPlayer()?.let { it.javaClass.cachedStoryMethod("G1")?.invoke(it) }
            ?: return@runCatching false
        if (render.javaClass.cachedStoryMethod("isAttachedToWindow")?.invoke(render) != true ||
            controller.javaClass.cachedStoryMethod("isAttachedToWindow")?.invoke(controller) != true
        ) return@runCatching false
        val renderWindow = render.javaClass.cachedStoryMethod("getRootView")?.invoke(render)
            ?: return@runCatching false
        val controllerWindow = controller.javaClass.cachedStoryMethod("getRootView")?.invoke(controller)
        renderWindow === controllerWindow
    }.getOrDefault(false)

    /** A RecyclerView bind can show the cover again after the native first-frame callback. */
    private fun hookStoryCoverBind() {
        val holderClass = runCatching { mClassLoader.loadClass("com.bilibili.video.story.s0") }.getOrNull() ?: return
        holderClass.declaredMethods.firstOrNull { method ->
            method.name == "G1" && method.parameterTypes.singleOrNull()?.name == "com.bilibili.video.story.StoryDetail"
        }?.hookMethod { chain ->
            if (!coverRepairEnabled) return@hookMethod chain.proceed()
            val result = chain.proceed()
            val item = chain.args.firstOrNull()
            val pager = currentVisibleStoryPlayer()
            if (item != null && pager != null && !activityPaused && !isInBackground) {
                val index = pager.invokeIntGetter("D1") ?: -1
                if (pager.storyItemAt(index) === item) mainHandler.post {
                    if (coverRepairEnabled && currentVisibleStoryPlayer() === pager && pager.invokeIntGetter("D1") == index &&
                        pager.storyItemAt(index) === item
                    ) pager.restoreCurrentHolderRenderNotification()
                }
            }
            result
        }
    }

    private fun Any.restoreCoverAfterPlaybackBind() {
        if (coverRepairEnabled || officialX2RebindInProgress || isForegroundSeekHandoffActive()) {
            restoreCurrentHolderRenderNotification()
        }
    }

    /** Replay a missed holder notification only after this native item has really rendered. */
    private fun Any.restoreCurrentHolderRenderNotification(): Boolean = runCatching {
        if (activityPaused || isInBackground || playerHostName() != visibleSessionHost() ||
            readOfficialPagerStateQ() != 3 || readOfficialPagerScrollState() != 0
        ) return@runCatching false
        val story = innerStoryPlayer() ?: return@runCatching false
        val state = story.invokeIntGetter("getState") ?: return@runCatching false
        if (state != 4 && state != 5) return@runCatching false
        val adapter = getStoryVideoAdapter() ?: return@runCatching false
        val index = invokeIntGetter("D1", "getIndex") ?: return@runCatching false
        val isCoverHidden = adapter.javaClass.cachedStoryMethod("d1", Int::class.javaPrimitiveType!!)
            ?: return@runCatching false
        if (isCoverHidden.invoke(adapter, index) != false || !isRenderAttachedToCurrentHolder()) return@runCatching false
        val cid = storyItemAt(index)?.invokeLongGetter("getCid") ?: return@runCatching false
        val playing = story.javaClass.cachedStoryMethod("l")?.invoke(story)
        if (cid <= 0 || playing?.invokeLongGetter("getCid") != cid) return@runCatching false
        val rendered = story.javaClass.declaredFields.firstOrNull {
            it.name == "b1" && it.type == Boolean::class.javaPrimitiveType
        }?.apply { isAccessible = true }?.getBoolean(story) ?: false
        if (!rendered || !officialAdapterPlayingMarkerBlocksX2AtD1()) return@runCatching false
        val handler = story.javaClass.declaredFields.firstOrNull {
            it.type.name == "com.bilibili.video.story.player.StoryVideoPlayHandler"
        }?.apply { isAccessible = true }?.get(story) ?: return@runCatching false
        if (handler.javaClass.cachedStoryMethod("G")?.invoke(handler) != true) return@runCatching false
        // Notify the holder currently mapped to this page. K1 looks up the original playing row,
        // which can be a different object after the entry response replaces the adapter rows.
        val holder = adapter.javaClass.cachedStoryMethod("Y0", Int::class.javaPrimitiveType!!)
            ?.invoke(adapter, index) ?: return@runCatching false
        val notifyRender = holder.javaClass.cachedStoryMethod("H1") ?: return@runCatching false
        notifyRender.invoke(holder)
        if (isCoverHidden.invoke(adapter, index) != true) return@runCatching false
        Log.trace { "StoryAutoNext: restored rendered holder notification index=$index state=$state" }
        true
    }.getOrElse {
        Log.e(it)
        false
    }

    /** Late paging callbacks can clear/repopulate an adapter without going through W2. */
    private fun Any.restoreGuardedResumeFeedBeforeX2(): Boolean {
        if (resumeFeedRestoreInProgress || activityPaused || isInBackground ||
            System.currentTimeMillis() > postResumeFeedGuardUntilMs || !ownsResumeHandoffHost()
        ) return false
        return officialFeedCountReady() in 0 until resumeHandoffCount && restoreResumeFeedSnapshotIfNeeded()
    }

    /** Adapter restoration can precede core readiness; publish the same rows to the live director too. */
    private fun Any.ensureOfficialPlayableFeed(source: String): Boolean = runCatching {
        if (playerHostName() != visibleSessionHost() || isInBackground || activityPaused) return@runCatching false
        val story = innerStoryPlayer() ?: return@runCatching false
        val ready = story.javaClass.declaredFields.firstOrNull {
            it.name == "G" && it.type == Boolean::class.javaPrimitiveType
        }?.apply { isAccessible = true }?.getBoolean(story) ?: return@runCatching false
        if (!ready) return@runCatching false
        val handler = story.javaClass.declaredFields.firstOrNull {
            it.type.name == "com.bilibili.video.story.player.StoryVideoPlayHandler"
        }?.apply { isAccessible = true }?.get(story) ?: return@runCatching false
        val provider = handler.javaClass.cachedStoryMethod("y")?.invoke(handler) ?: return@runCatching false
        val alive = provider.javaClass.declaredFields.firstOrNull {
            it.name == "h" && it.type == Boolean::class.javaPrimitiveType
        }?.apply { isAccessible = true }?.getBoolean(provider) ?: return@runCatching false
        if (!alive) {
            Log.trace { "StoryAutoNext: playable provider released source=$source state=${invokeIntGetter("getState")}" }
            return@runCatching false
        }
        val tag = storyPagerTag() ?: return@runCatching false
        val read = story.javaClass.cachedStoryMethod("j", String::class.java, Int::class.javaPrimitiveType!!)
            ?: return@runCatching false
        val count = provider.javaClass.cachedStoryMethod("z", String::class.java) ?: return@runCatching false
        val activeTagBefore = provider.javaClass.cachedStoryMethod("u")?.invoke(provider) as? String
        // A normal bind only consumes the selected slot. Full queue repair is still required
        // during a handoff, or when the selected item, tag or feed length disagree.
        if (source == "official-x2" && activeTagBefore == tag && !appBackgroundResumeHandoffEligible &&
            !resumeFeedRestoreInProgress && System.currentTimeMillis() > postResumeFeedGuardUntilMs
        ) {
            val index = invokeIntGetter("D1", "getIndex") ?: -1
            val size = officialFeedCountReady()
            if (index in 0 until size && (count.invoke(provider, tag) as? Number)?.toInt() == size) {
                val selectedCid = storyItemAt(index)?.invokeLongGetter("getCid")
                val playableCid = read.invoke(story, tag, index)?.invokeLongGetter("getCid")
                if (selectedCid != null && selectedCid > 0 && selectedCid == playableCid) return@runCatching true
            }
        }
        val rows = captureResumeFeedSnapshot() ?: return@runCatching false
        val convert = javaClass.declaredMethods.firstOrNull {
            it.name == "l3" && it.parameterTypes.contentEquals(arrayOf(List::class.java))
        }?.apply { isAccessible = true } ?: return@runCatching false
        val params = convert.invoke(this, ArrayList(rows)) as? List<*> ?: return@runCatching false
        if (params.size != rows.size) return@runCatching false
        fun matches(): Boolean = (count.invoke(provider, tag) as? Number)?.toInt() == params.size &&
            params.indices.all { index ->
                val expected = params[index]
                val actual = read.invoke(story, tag, index)
                if (expected == null || actual == null) expected == null && actual == null
                else {
                    val cid = expected.invokeLongGetter("getCid") ?: 0L
                    if (cid > 0) cid == actual.invokeLongGetter("getCid")
                    else identitiesMatch(expected.storyIdentity(), actual.storyIdentity())
                }
            }
        val alreadyMatched = matches()
        if (!alreadyMatched) {
            story.javaClass.getMethod("R", String::class.java, List::class.java).invoke(story, tag, params)
            Log.trace {
                "StoryAutoNext: republish original playable feed rows=${rows.size} source=$source " +
                    "tag=$tag active=$activeTagBefore state=${invokeIntGetter("getState")}"
            }
        }
        if (activeTagBefore != tag && readOfficialPagerStateQ() == 3) {
            story.javaClass.getMethod("t", String::class.java, Boolean::class.javaPrimitiveType)
                .invoke(story, tag, true)
            Log.trace { "StoryAutoNext: activate playable feed tag=$tag source=$source" }
        }
        alreadyMatched || matches()
    }.getOrElse {
        Log.e(it)
        false
    }

    /** i3 can exit early after a handoff, leaving the official seek-on-prepare observer detached. */
    private fun Any.restoreOfficialPlaybackStateObserver() {
        if (activityPaused || isInBackground || currentVisibleStoryPlayer() !== this ||
            playerHostName() != visibleSessionHost() || readOfficialPagerStateQ() != 3
        ) return
        runCatching {
            val observer = javaClass.declaredFields.firstOrNull {
                it.name == "p0" || it.type.name == "${javaClass.name}\$i"
            }?.also { it.isAccessible = true }?.get(this) ?: return@runCatching
            val register = javaClass.methods.firstOrNull {
                it.name == "x" && it.parameterCount == 1 && it.parameterTypes[0].isInstance(observer)
            } ?: return@runCatching
            register.invoke(this, observer)
        }.onFailure { Log.e(it) }
    }

    /** A pause arriving during the prepared seek can leave the recreated core at zero. */
    private fun Any.restorePausedResumePositionIfNeeded(): Boolean = runCatching {
        if (!shouldRetainPausedResume() || pausedResumePositionMs <= 0 ||
            !identitiesMatch(captureEnginePlayingIdentity(), pausedResumeIdentity)
        ) return@runCatching false
        val story = innerStoryPlayer() ?: return@runCatching false
        if (story.invokeIntGetter("getState") != 5) return@runCatching false
        val position = story.invokeLongGetter("getCurrentPosition") ?: return@runCatching false
        if (kotlin.math.abs(position - pausedResumePositionMs) <= 500L) return@runCatching false
        val seek = story.javaClass.cachedStoryMethod("seekTo",
            Int::class.javaPrimitiveType!!, Boolean::class.javaPrimitiveType!!) ?: return@runCatching false
        seek.invoke(story, pausedResumePositionMs.toInt(), false)
        Log.trace { "StoryAutoNext: restored paused core position $position->$pausedResumePositionMs" }
        true
    }.getOrElse { Log.e(it); false }

    /** A bound holder and matching queue do not prove that a recreated core has a media source. */
    private fun Any.reloadUnpreparedPlayableItem(index: Int, positionMs: Long): Boolean = runCatching {
        if (activityPaused || isInBackground || playerHostName() != visibleSessionHost()) return@runCatching false
        if (invokeIntGetter("D1", "getIndex") != index || readOfficialPagerStateQ() != 3) return@runCatching false
        val story = innerStoryPlayer() ?: return@runCatching false
        val before = story.invokeIntGetter("getState") ?: return@runCatching false
        Log.trace { "StoryAutoNext: resumed core check index=$index state=$before" }
        if (before == 5) return@runCatching restorePausedResumePositionIfNeeded()
        if (before != 0 && before != 7) return@runCatching false
        if (!ensureOfficialPlayableFeed("unprepared-core")) return@runCatching false
        restoreOfficialPlaybackStateObserver()
        val handler = story.javaClass.declaredFields.firstOrNull {
            it.type.name == "com.bilibili.video.story.player.StoryVideoPlayHandler"
        }?.apply { isAccessible = true }?.get(story) ?: return@runCatching false
        val provider = handler.javaClass.cachedStoryMethod("y")?.invoke(handler) ?: return@runCatching false
        val tag = storyPagerTag() ?: return@runCatching false
        if (provider.javaClass.cachedStoryMethod("u")?.invoke(provider) != tag) return@runCatching false
        // Re-enter the official director before forcing a fresh resolve for its current item.
        if (positionMs > 0) setNativeStartPosition(positionMs, storyIdentityAt(index))
        story.javaClass.methods.firstOrNull {
            it.name == "M2" && it.parameterTypes.contentEquals(arrayOf(Int::class.javaPrimitiveType))
        }?.invoke(story, index)
        val afterDirector = story.invokeIntGetter("getState") ?: return@runCatching false
        if (afterDirector != 0 && afterDirector != 7) {
            Log.trace { "StoryAutoNext: restored current core via director index=$index state=$afterDirector" }
            return@runCatching true
        }
        // T reloads the provider's current pointer, not the pager's index passed to M2.
        if (provider.invokeIntGetter("w") != index ||
            provider.javaClass.cachedStoryMethod("u")?.invoke(provider) != tag
        ) return@runCatching false
        val reload = provider.javaClass.methods.firstOrNull {
            it.name == "T" && it.parameterCount == 3 &&
                it.parameterTypes[0] == Int::class.javaObjectType &&
                it.parameterTypes[1] == Long::class.javaObjectType
        } ?: return@runCatching false
        reload.invoke(provider, null, positionMs.takeIf { it >= 0 }, null)
        Log.trace {
            "StoryAutoNext: reload current playable resource index=$index state=$before " +
                "position=${positionMs.coerceAtLeast(0)} retainPause=${shouldRetainPausedResume()}"
        }
        true
    }.getOrElse {
        Log.e(it)
        false
    }

    private fun Any.createForegroundPlaybackRecoveryTask(generation: Int): Runnable? {
        if (activityPaused || isInBackground || playerHostName() != visibleSessionHost() ||
            currentVisibleStoryPlayer() !== this
        ) return null
        val player = this
        val index = invokeIntGetter("D1", "getIndex") ?: return null
        val identity = storyIdentityAt(index) ?: return null
        val story = innerStoryPlayer()
        return Runnable {
            if (generation != foregroundPlaybackRecoveryGeneration || activityPaused || isInBackground ||
                player.playerHostName() != visibleSessionHost() || currentVisibleStoryPlayer() !== player ||
                player.readOfficialPagerScrollState() != 0 ||
                (story != null && player.innerStoryPlayer() !== story) ||
                player.invokeIntGetter("D1", "getIndex") != index ||
                !identitiesMatch(player.storyIdentityAt(index), identity)
            ) return@Runnable
            val position = if (player.shouldRetainPausedResume()) pausedResumePositionMs else -1L
            player.restoreCoverAfterPlaybackBind()
            player.reloadUnpreparedPlayableItem(index, position)
        }
    }

    /** Re-arm after a visible page bind or settled drag, including a drag that keeps the same page. */
    private fun Any.scheduleForegroundPlaybackRecovery() {
        val generation = foregroundPlaybackRecoveryGeneration + 1
        val recovery = createForegroundPlaybackRecoveryTask(generation) ?: return
        foregroundPlaybackRecoveryGeneration = generation
        listOf(2_000L, 5_000L).forEach { delay ->
            mainHandler.postDelayed(recovery, delay)
        }
    }

    private fun finishForegroundResumeHandoffIfPending(player: Any? = null) {
        if (player != null && pendingForegroundHandoffPlayerId > 0 &&
            pendingForegroundHandoffPlayerId != System.identityHashCode(player)
        ) {
            return
        }
        pendingForegroundHandoffPosMs = -1L
        pendingForegroundHandoffId = null
        pendingForegroundHandoffPlayerId = -1
        foregroundHandoffStoryPlayer = null
    }

    /** End w2 handoff for the visible-tab player only — hidden-tab w2 must not touch global bg state. */
    private fun Any.completeW2ResumeHandoffCycle() {
        if (!shouldManageBackgroundLoopMode()) return
        if (pendingPostW2SurfaceRebind) return
        if (pendingForegroundHandoffPosMs >= BACKGROUND_RESUME_MIN_MS &&
            pendingForegroundHandoffPlayerId == System.identityHashCode(this)
        ) {
            finishForegroundResumeHandoffIfPending(this)
        } else {
            cancelForegroundResumeHandoff(this)
        }
        if (!isInBackground) {
            if (appBackgroundResumeHandoffEligible) {
                val engineId = resumeHandoffId ?: playingStoryKey ?: activeStoryKey
                    ?: captureEnginePlayingIdentity()
                val f1Id = currentStoryIdentity()
                if (engineId != null && f1Id != null && !identitiesMatch(engineId, f1Id)) {
                    val d1 = invokeIntGetter("D1", "getIndex") ?: -1
                    val count = invokeIntGetter("N1") ?: 0
                    val visibleUsable = d1 >= 0 && count > d1 && indexOfStoryIdentity(f1Id) >= 0
                    val pending = resolvePendingEngineIndex(d1).takeIf { it >= 0 }
                        ?: resumeHandoffIndex.takeIf { !visibleUsable && it >= 0 }
                    if (backgroundEngineMoved || !visibleUsable) {
                        Log.trace {
                            "StoryAutoNext: keep bg handoff on w2 mismatch pending=$pending " +
                                "engine=$engineId f1=$f1Id visibleUsable=$visibleUsable"
                        }
                        pending?.let { syncPagerToEngineIndex(it, engineId) }
                        scheduleForegroundMetadataHeal("w2-mismatch-keep-handoff")
                        return
                    }
                    adoptVisiblePagerAsEngineTruth("w2 handoff mismatch")
                }
            }
            backgroundEngineMoved = false
            backgroundEngineIndex = -1
            backgroundEngineHost = null
            if (!pendingPostW2SurfaceRebind) {
                finishAppBackgroundResumeSessionIfForeground()
                restoreOfficialStoryPlayModeAfterBackground()
            }
        }
        scheduleForegroundMetadataHeal("w2-complete")
    }

    /**
     * Post surface rebind until all StoryPagerPlayer.w2 hooks finish (UP space w2 used to clear
     * appBackgroundResumeHandoffEligible before main-feed rebind — log 22:34:31 / 22:34:56).
     */
    private fun Any.postOfficialSurfaceRebindAfterAppBgResume() {
        cancelPendingSurfaceRebind("reschedule")
        pendingPostW2SurfaceRebind = true
        val runnable = Runnable { scheduleOfficialSurfaceRebindAfterW2() }
        pendingSurfaceRebindRunnable = runnable
        mainHandler.post(runnable)
    }

    /**
     * Bg auto-next uses StoryPlayer.h2 without w1 card bind — fg w2 must rebind holder surface.
     * Gated on Activity foreground, NOT appBackgroundResumeHandoffEligible (cleared by mid-bg x2 — log 071837).
     */
    private fun Any.maybeRebindSurfaceAfterOfficialW2(
        managesBg: Boolean,
        runSync: Boolean,
        appBgResume: Boolean,
    ) {
        if (!managesBg || runSync) return
        if (playerHostName() != visibleSessionHost()) return
        if (!appBgResume && !backgroundEngineMoved && !appBackgroundResumeHandoffEligible) {
            return
        }
        if (shouldSyncOuterTabHandoff()) {
            Log.trace { "StoryAutoNext: w2 skip bg x2 rebind — outer tab handoff pending" }
            return
        }
        if (isInBackground || activityPaused) {
            Log.trace { "StoryAutoNext: w2 skip x2 rebind — still background/paused" }
            return
        }
        val d1 = invokeIntGetter("D1", "getIndex") ?: -1
        val pagerId = if (d1 >= 0) currentStoryIdentity() ?: storyIdentityAt(d1) else null
        val engineId = captureEnginePlayingIdentity() ?: playingStoryKey ?: activeStoryKey
        val adapterBlock = officialAdapterPlayingMarkerBlocksX2AtD1()
        val idMismatch = pagerId != null && engineId != null && !identitiesMatch(pagerId, engineId) &&
            (backgroundEngineMoved || !shouldRetainPausedResume())
        Log.trace {
            "StoryAutoNext: w2 schedule x2 surface rebind d1=$d1 moved=$backgroundEngineMoved " +
                "adapterBlock=$adapterBlock idMismatch=$idMismatch id=$pagerId"
        }
        if (idMismatch) {
            val targetIdx = indexOfStoryIdentity(engineId ?: "").takeIf { it >= 0 } ?: d1
            Log.trace {
                "StoryAutoNext: w2 id mismatch — F2 to engine idx=$targetIdx before x2 d1=$d1"
            }
            syncPagerToEngineIndex(targetIdx, engineId)
        }
        postOfficialSurfaceRebindAfterAppBgResume()
    }

    /** Wait for Q=3 (i3 from onPagerIn) then rebind; w2 runs after adapter.onResume(). */
    private fun Any.scheduleOfficialSurfaceRebindAfterW2(
        attempt: Int = 0,
        generation: Int = surfaceRebindGeneration,
    ) {
        if (generation != surfaceRebindGeneration) return
        if (playerHostName() != visibleSessionHost() || currentVisibleStoryPlayer() !== this) {
            cancelPendingSurfaceRebind("hidden-or-replaced-player")
            return
        }
        if (activityPaused || isInBackground) {
            Log.trace { "StoryAutoNext: x2 rebind aborted — back in bg (attempt=$attempt)" }
            pendingPostW2SurfaceRebind = false
            pendingSurfaceRebindRunnable = null
            return
        }
        // A long screen-off can destroy the adapter without moving the engine index.
        // Restore the list even when runSync was false; Q=3 alone says nothing about its data.
        if (officialFeedCountReady() in 0 until resumeHandoffCount) {
            restoreResumeFeedSnapshotIfNeeded()
        }
        val q = readOfficialPagerStateQ()
        val d1 = invokeIntGetter("D1", "getIndex") ?: -1
        val feedReady = d1 in 0 until officialFeedCountReady() && storyItemAt(d1) != null
        if (attempt == 2 && (q != 3 || !feedReady)) {
            requestOfficialPagerInForVisibleHost("x2-rebind-wait-q$q-feed-$feedReady")
        }
        if (q != 3 || !feedReady) {
            if (attempt < 12) {
                val delayMs = when (attempt) {
                    0 -> 0L
                    1 -> 16L
                    2 -> 50L
                    3 -> 120L
                    4 -> 250L
                    else -> 500L
                }
                val retry = Runnable { scheduleOfficialSurfaceRebindAfterW2(attempt + 1, generation) }
                pendingSurfaceRebindRunnable = retry
                mainHandler.postDelayed(retry, delayMs)
            } else {
                Log.trace { "StoryAutoNext: x2 rebind exhausted Q=$q feedReady=$feedReady (release playback guard)" }
                pendingPostW2SurfaceRebind = false
                pendingSurfaceRebindRunnable = null
                restoreOfficialStoryPlayModeAfterBackground()
                finishAppBackgroundResumeSessionIfForeground()
            }
            return
        }
        var bound = false
        try {
            bound = rebindOfficialSurfaceAtD1("x2 rebind after bg resume (no F2 gap, attempt=$attempt)")
            restoreOfficialStoryPlayModeAfterBackground()
        } finally {
            if (!bound && attempt < 12) {
                val retry = Runnable { scheduleOfficialSurfaceRebindAfterW2(attempt + 1, generation) }
                pendingSurfaceRebindRunnable = retry
                mainHandler.postDelayed(retry, 250L)
            } else {
                pendingPostW2SurfaceRebind = false
                pendingSurfaceRebindRunnable = null
                // A failed rebind must not indefinitely block the user's subsequent page changes.
                finishAppBackgroundResumeSessionIfForeground()
            }
        }
    }

    /**
     * Official foreground activation is Fragment.Yk(onPagerIn) -> StoryPagerPlayer.Q2(3) -> i3/Eq/x2.
     * If w2 runs while the tab is visible but Q is still 1, a raw F2 only moves ViewPager2 and
     * leaves playback stopped. Re-enter the host's official onPagerIn path once, then wait for Q=3.
     */
    private fun Any.requestOfficialPagerInForVisibleHost(reason: String): Boolean = runCatching {
        if (activityPaused || isInBackground) return@runCatching false
        val hostName = playerHostName() ?: return@runCatching false
        if (hostName != visibleSessionHost()) return@runCatching false
        val host = resolveStoryHostFromPlayer() ?: return@runCatching false
        if (host.javaClass.name != hostName) return@runCatching false
        host.restoreSpaceSessionContextIfNeeded()
        host.restoreSpacePageSnapshotIfNeeded()
        host.restoreRelatedVideoDataSnapshotIfNeeded(rebind = true)
        if (hostName == HOST_SPACE && host.spaceAnchor() == null) {
            Log.trace { "StoryAutoNext: skip onPagerIn without space anchor reason=$reason" }
            return@runCatching false
        }
        val onPagerIn = host.javaClass.methods.firstOrNull { method ->
            method.name == "Yk" &&
                method.parameterCount == 2 &&
                Bundle::class.java.isAssignableFrom(method.parameterTypes[0]) &&
                method.parameterTypes[1] == String::class.java
        } ?: return@runCatching false
        onPagerIn.isAccessible = true
        onPagerIn.invoke(host, Bundle(), null)
        Log.trace { "StoryAutoNext: request official onPagerIn host=$hostName reason=$reason" }
        true
    }.getOrElse {
        Log.e(it)
        false
    }

    /** Keep u2 handoff aligned when the user swipes or bg auto-next moves ahead of the pause snapshot. */
    private fun Any.refreshResumeHandoffFromVisiblePager(index: Int, source: String) {
        if (!appBackgroundResumeHandoffEligible || index < 0) return
        if (!shouldManageBackgroundLoopMode()) return
        val id = currentStoryIdentity() ?: storyIdentityAt(index) ?: return
        resumeHandoffIndex = index
        resumeHandoffId = id
        resumeHandoffPlayerId = System.identityHashCode(this)
        resumeHandoffHost = playerHostName()
        invokeIntGetter("N1")?.takeIf { it >= 2 }?.let { resumeHandoffCount = it }
        Log.trace {
            "StoryAutoNext: refresh handoff idx=$index id=$id host=$resumeHandoffHost ($source)"
        }
    }

    /** Engine index pending F2 sync after official w2(); independent of isInBackground flag. */
    private fun Any.resolvePendingEngineIndex(pagerIndex: Int): Int {
        if (!isAutoNextEnabled()) return -1
        if (isUpSpacePlayerWithoutBgSession(playerHostName())) return -1
        val host = playerHostName()
        if (!ownsActiveBackgroundResumeSession()) {
            return -1
        }
        if (host != null && trackedIndexHost != null && host != trackedIndexHost && !backgroundEngineMoved) {
            return -1
        }
        resolvePausedResumeTargetIndex().takeIf { it >= 0 }?.let {
            return if (it == pagerIndex) -1 else it
        }
        retainedMainReturnIndex().takeIf { it >= 0 }?.let { return if (it == pagerIndex) -1 else it }
        val playingId = captureEnginePlayingIdentity() ?: playingStoryKey ?: activeStoryKey
        val pagerId = if (pagerIndex >= 0) storyIdentityAt(pagerIndex) else null
        if (playingId != null && pagerId != null && identitiesMatch(playingId, pagerId)) {
            return -1
        }
        resolveStalePagerCatchUpIndex(pagerIndex).takeIf { it >= 0 }?.let { return it }
        val feedCount = invokeIntGetter("N1") ?: 0
        val engineIdx = captureEnginePlayingIndex()
        // Pager ahead of stale u2 snapshot — foreground resume should follow visible item, not rewind.
        if (pagerIndex >= 0 && resumeHandoffIndex >= 0 && pagerIndex > resumeHandoffIndex &&
            pagerId != null &&
            (resumeHandoffId == null || !identitiesMatch(resumeHandoffId, pagerId))
        ) {
            if (backgroundEngineMoved && backgroundEngineIndex >= pagerIndex) {
                return -1
            }
            if (!backgroundEngineMoved || pagerIndex >= maxOf(backgroundEngineIndex, engineIdx)) {
                return pagerIndex
            }
        }
        if (resumeHandoffIndex >= 0 && resumeHandoffIndex > pagerIndex &&
            (resumeHandoffCount < 0 || resumeHandoffCount > pagerIndex)
        ) {
            if (!backgroundEngineMoved && pagerId != null && feedCount > pagerIndex) {
                return -1
            }
            if (resumeHandoffIndex >= feedCount) {
                resumeHandoffId?.let { handoffId ->
                    indexOfStoryIdentity(handoffId).takeIf { it >= 0 }?.let { return it }
                }
            } else {
                if (resumeHandoffId == null || pagerId == null ||
                    !identitiesMatch(resumeHandoffId, pagerId)
                ) {
                    return resumeHandoffIndex
                }
                if (resumeHandoffIndex >= resumeHandoffCount) {
                    return resumeHandoffIndex
                }
            }
        }
        val identityMismatch = playingId != null && pagerId != null && !identitiesMatch(playingId, pagerId)
        val preferred = when {
            backgroundEngineMoved && backgroundEngineIndex >= 0 -> backgroundEngineIndex
            identityMismatch && pagerIndex > engineIdx && engineIdx >= 0 ->
                pagerIndex
            identityMismatch -> maxOf(
                liveEngineIndex,
                trackedIndex,
                backgroundEngineIndex,
                engineIdx,
            ).coerceAtLeast(0)
            backgroundEngineMoved && liveEngineIndex > pagerIndex ->
                maxOf(liveEngineIndex, trackedIndex, backgroundEngineIndex).coerceAtLeast(0)
            else -> -1
        }
        if (preferred < 0) return -1
        if (preferred <= pagerIndex && !identityMismatch) return -1
        return preferred
    }

    /** Media-button callbacks may arrive off the main thread; pager work needs the UI thread. */
    private fun runOnMain(block: () -> Boolean): Boolean {
        return if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post { runCatching { block() }.onFailure { Log.e(it) } }
            true
        }
    }

    /**
     * Hook u.c(Context) to return false when background auto-next is loading.
     * This prevents BiliApiCallback.isCancel() from discarding API responses
     * when the Activity is finishing/destroyed during background playback.
     */
    private fun hookCancelCheck() {
        val helperU = runCatching {
            Class.forName("com.bilibili.video.story.helper.u", false, mClassLoader)
        }.getOrNull() ?: return
        helperU.hookMethod("c", Context::class.java) { chain ->
            if (backgroundLoadActive) {
                return@hookMethod false
            }
            chain.proceed()
        }
        Log.s("StoryAutoNext: hooked u.c(Context) cancel check bypass")
    }

    private fun hookStoryPagerPlayer() {
        val addVideo = instance.addVideoMethod()?.name ?: run {
            Log.w { "StoryAutoNext: addVideo method not found" }
            return
        }
        val playerClass = instance.storyPagerPlayerClass ?: return
        runCatching {
            Class.forName("com.bilibili.video.story.StoryVideoAdapter", false, mClassLoader)
        }.getOrNull()?.let { hookStoryVideoAdapterClass(it) }
        hookStoryCoverBind()
        hookStoryHostCapture(playerClass)
        playerClass.hookMethod("setLooping", Boolean::class.javaPrimitiveType!!) { chain ->
            val requested = chain.args.firstOrNull() as? Boolean
            if (requested == true && isInBackground && isAutoNextEnabled()) {
                return@hookMethod null
            }
            chain.proceed()
        }
        nativeForegroundAutoScroll = playerClass.declaredMethods.firstOrNull {
            it.name == "j1" && it.parameterCount == 0 && it.returnType == Void.TYPE
        }?.apply { isAccessible = true }
        hookStoryPlayerLooping()
        hookForegroundSync(playerClass)
        playerClass.hookMethod("h1", List::class.java) { chain ->
            val incoming = chain.args.firstOrNull() as? List<*>
            val player = chain.thisObject
            if (incoming != null && player.shouldBlockPostResumeHugeH1(incoming)) {
                return@hookMethod null
            }
            if (incoming != null && player.consumeBackgroundDeferredH1(incoming)) {
                return@hookMethod null
            }
            // Official h1 appends; a small page cannot shrink the existing adapter list.
            // Replacement guards belong exclusively to W2 / StoryVideoAdapter.F1.
            chain.proceed().also { player.onStorySwipeRowsChanged() }
        }
        playerClass.declaredMethods.firstOrNull {
            it.name == "W2" && it.parameterCount == 3 &&
                it.parameterTypes[0] == List::class.java
        }?.hookMethod { chain ->
            val incoming = chain.args[0] as? List<*> ?: return@hookMethod chain.proceed()
            val player = chain.thisObject
            if (player.shouldBlockRetainedMainReplace(incoming)) {
                Log.trace { "StoryAutoNext: keep retained main chain over W2 rows=${incoming.size}" }
                return@hookMethod null
            }
            if (player.shouldBlockDeferredW2Replace(incoming)) {
                return@hookMethod null
            }
            if (player.shouldBlockPostResumeW2Replace(incoming)) {
                return@hookMethod null
            }
            val requestedIndex = chain.args.getOrNull(2) as? Int ?: -1
            val guardedIndex = player.retainedMainReplacementIndex(incoming,
                player.resolveGuardedW2TargetIndex(incoming, requestedIndex))
            val result = if (guardedIndex != requestedIndex) {
                Log.trace {
                    "StoryAutoNext: guard W2 reset target $requestedIndex -> $guardedIndex " +
                        "size=${incoming.size} saved=$resumeHandoffCount id=$resumeHandoffId"
                }
                val args = chain.args.toTypedArray()
                args[2] = guardedIndex
                runCatching { chain.proceed(args) }
            } else {
                runCatching { chain.proceed() }
            }
            result.onSuccess { player.onStorySwipeRowsChanged() }.getOrElse { error ->
                if (error.isRecyclerViewLayoutBusy()) {
                    Log.trace {
                        "StoryAutoNext: skip W2 during RecyclerView layout size=${incoming.size} " +
                            "idx=$requestedIndex guarded=$guardedIndex"
                    }
                    return@hookMethod null
                }
                throw error
            }
        }
        playerClass.hookMethod(addVideo, List::class.java) { chain ->
            val firstItem = (chain.args[0] as? List<*>)?.firstOrNull()
            val player = chain.thisObject
            if (backgroundLoadActive) {
                val result = chain.proceed()
                val deferred = player.clearDeferredFeedQueue()
                if (deferred > 0) {
                    Log.trace { "StoryAutoNext: cleared deferred queue after bg addVideo size=$deferred" }
                }
                captureActiveStoryPlayerIfDominant(player)
                // Do not overwrite playingStoryKey from append batch head — engine may still
                // be at backgroundEngineIndex while firstItem is at tail (see log engine=4 -> 17).
                reconcileTrackedIndexOnAddVideo(player, backgroundLoadActive = true)
                hookRuntimeTargets(player)
                ensurePolling()
                return@hookMethod result
            }
            val result = chain.proceed()
            captureActiveStoryPlayerIfDominant(player)
            if (trackedIndex < 0) {
                activeStoryKey = firstItem?.storyIdentity()
                playingStoryKey = activeStoryKey
            }
            reconcileTrackedIndexOnAddVideo(player, backgroundLoadActive = false)
            // w2 discovers runtime hook classes. Ordinary recommendation appends reuse them
            // and can arrive in the middle of a fling on the UI thread.
            player.liveStoryPlayerCoreFrom()?.let { activePlayerCore = it }
            player.storyVideoAdapterOrNull()?.javaClass?.let { hookStoryVideoAdapterClass(it) }
            player.innerStoryPlayer()?.let { armForegroundAutoScroll(it) }
            ensurePolling()
            result
        }
        Log.s("StoryAutoNext: hooked ${playerClass.name}#$addVideo and setLooping")
    }

    private fun hookStoryHostCapture(playerClass: Class<*>) {
        val actionHostClass = runCatching {
            Class.forName("com.bilibili.video.story.action.f", false, mClassLoader)
        }.getOrNull() ?: return
        playerClass.hookMethod("I2", actionHostClass) { chain ->
            val player = chain.thisObject
            val host = chain.args.firstOrNull()
            val prevHost = player.storyPagerHostClass()
                ?: playerHostByInstance[System.identityHashCode(player)]
            if (host != null && host.javaClass.name == HOST_SPACE &&
                player === activeStoryPlayer &&
                (prevHost == HOST_MAIN || prevHost == null) &&
                backgroundEngineMoved && backgroundEngineHost == HOST_MAIN
            ) {
                player.ensurePagerAlignedForNavigation()
            }
            val result = chain.proceed()
            rememberStoryPlayerHost(player, host)
            if (host != null && host.javaClass.name in setOf(HOST_MAIN, HOST_SPACE) && cachedAppContext == null) {
                runCatching {
                    val ctx = host.javaClass.getMethod("getContext").invoke(host) as? Context
                    cachedAppContext = ctx?.applicationContext
                }
            }
            result
        }
    }

    private fun clearPausedResumeIntent(reason: String) {
        pausedResumeStoryPlayer?.setPausedPrepareFlag(false)
        pausedResumeIdentity = null
        pausedResumeHost = null
        pausedResumeStoryPlayer = null
        pausedResumePositionMs = -1L
        Log.trace { "StoryAutoNext: clear paused resume intent ($reason)" }
    }

    private fun Any.applyPausedResumePositionIfNeeded(): Boolean {
        if (pausedResumePositionMs <= 0 || !shouldRetainPausedResume()) return false
        setNativeStartPosition(pausedResumePositionMs, pausedResumeIdentity)
        return true
    }

    /** Capture before Activity.onPause lets the official lifecycle pause a playing core. */
    private fun Any.capturePausedResumeIntent() {
        val state = invokeIntGetter("getState") ?: return
        val id = captureEnginePlayingIdentity()
            ?: storyIdentityAt(invokeIntGetter("D1", "getIndex") ?: -1)
        if (state == 5 && id != null) {
            pausedResumeIdentity = id
            pausedResumeHost = playerHostName()
            pausedResumeStoryPlayer = innerStoryPlayer()
            pausedResumePositionMs = liveStoryPlayerCoreFrom()
                ?.invokeLongGetter("getCurrentPosition", "getRealCurrentPosition")
                ?: innerStoryPlayer()?.invokeLongGetter("getCurrentPosition") ?: -1L
            Log.trace { "StoryAutoNext: retain user pause id=$id host=$pausedResumeHost state=$state pos=$pausedResumePositionMs" }
        } else {
            clearPausedResumeIntent("background-state-$state")
        }
    }

    private fun Any.shouldRetainPausedResume(): Boolean {
        val id = pausedResumeIdentity ?: return false
        if (playerHostName() != pausedResumeHost) return false
        val visibleId = storyIdentityAt(invokeIntGetter("D1", "getIndex") ?: -1)
            ?: captureEnginePlayingIdentity()
        return identitiesMatch(id, visibleId)
    }

    private fun pausedResumeOwner(storyPlayer: Any): Any? =
        currentVisibleStoryPlayer()?.takeIf {
            it.innerStoryPlayer() === storyPlayer && it.shouldRetainPausedResume()
        }

    /** Official one-shot flag: StoryPlayer.q skips automatic core.resume() on prepared. */
    private fun Any.setPausedPrepareFlag(paused: Boolean) {
        runCatching {
            generateSequence<Class<*>>(javaClass) { it.superclass }
                .flatMap { it.declaredFields.asSequence() }.firstOrNull {
                    it.name == "p0" && it.type == Boolean::class.javaPrimitiveType
                }?.also { it.isAccessible = true }?.setBoolean(this, paused)
        }.onFailure { Log.e(it) }
    }

    private fun Any.pauseRetainedResumeIfReady() {
        if (invokeIntGetter("getState") !in setOf(3, 4)) return
        javaClass.cachedStoryMethod("pause")?.invoke(this)
        Log.trace { "StoryAutoNext: preserved paused state after foreground rebind" }
    }

    private fun hookPausedResumePlayback() {
        val storyClass = runCatching {
            Class.forName("com.bilibili.video.story.player.StoryPlayer", false, mClassLoader)
        }.getOrNull() ?: return
        storyClass.hookMethod(
            "h2", Int::class.javaPrimitiveType!!, Boolean::class.javaPrimitiveType!!,
            Boolean::class.javaPrimitiveType!!, Boolean::class.javaPrimitiveType!!,
        ) { chain ->
            if (pausedResumeOwner(chain.thisObject) == null) return@hookMethod chain.proceed()
            pausedResumeStoryPlayer = chain.thisObject
            chain.thisObject.setPausedPrepareFlag(true)
            val args = chain.args.toTypedArray()
            args[2] = true // Official h2's no-resume flag; holder and metadata still bind normally.
            val result = chain.proceed(args)
            chain.thisObject.pauseRetainedResumeIfReady()
            result
        }
        val observerClass = runCatching {
            Class.forName("${storyClass.name}\$q", false, mClassLoader)
        }.getOrNull() ?: return
        observerClass.hookMethod("onPlayerStateChanged", Int::class.javaPrimitiveType!!) { chain ->
            val story = observerClass.declaredFields.firstOrNull { it.type == storyClass }
                ?.also { it.isAccessible = true }?.get(chain.thisObject)
                ?: return@hookMethod chain.proceed()
            val pausedOwner = pausedResumeOwner(story)
            val state = chain.args[0] as Int
            if (pausedOwner != null && state == 3) story.setPausedPrepareFlag(true)
            val result = chain.proceed()
            // Delayed lifecycle resumes can arrive after w2's handoff ended. Only real input
            // releases the pause intent, rather than treating a PLAYING callback as user intent.
            if (pausedOwner != null && (state == 3 || state == 4)) story.pauseRetainedResumeIfReady()
            if (state == 3 || state == 4) {
                // A manual replay or the next source replaces the previous completion.
                if (foregroundCompletion?.story === story) foregroundCompletion = null
                armForegroundAutoScroll(story)
            }
            if (state == 6) advanceCompletedForegroundStory(story)
            if ((state == 4 || state == 5) && !activityPaused && !isInBackground) {
                currentVisibleStoryPlayer()?.takeIf { it.innerStoryPlayer() === story }
                    ?.scheduleForegroundMetadataHeal("native-item-ready")
            }
            result
        }
        runCatching {
            Class.forName("${storyClass.name}\$v", false, mClassLoader)
        }.getOrNull()?.hookMethod("D") { chain ->
            if (pausedResumeIdentity != null) clearPausedResumeIntent("media-play")
            chain.proceed()
        }
        Log.s("StoryAutoNext: hooked paused-state retention for h2 and prepared callback")
    }

    /** Leave the decoder on its last frame while the native pager scrolls to the next item. */
    private fun foregroundAutoScrollPager(story: Any): Any? {
        if (!smoothCompletionEnabled || nativeForegroundAutoScroll == null || activityPaused || isInBackground) return null
        val pager = currentVisibleStoryPlayer() ?: return null
        if (pager.innerStoryPlayer() !== story || pager.readOfficialPagerStateQ() != 3 ||
            pager.readOfficialPlayMode() != 1) return null
        val layout = story.javaClass.cachedStoryMethod("i")?.invoke(story) as? Enum<*> ?: return null
        if (layout.name != "VERTICAL_FULLSCREEN" ||
            pager.javaClass.cachedStoryMethod("Q1")?.invoke(pager) != null) return null
        val index = pager.invokeIntGetter("D1") ?: return null
        return pager.takeIf { index in 0 until pager.officialFeedCountReady() }
    }

    private fun armForegroundAutoScroll(story: Any) {
        val eligible = foregroundAutoScrollPager(story) != null
        if (eligible || foregroundNonLoopStory === story) {
            // Go through the regular setter so changes of mode or layout release our override.
            story.javaClass.cachedStoryMethod("setLooping", Boolean::class.javaPrimitiveType!!)
                ?.invoke(story, story.readOfficialPlayMode() != 2)
        }
    }

    private fun advanceCompletedForegroundStory(story: Any) {
        if (story.invokeIntGetter("getState") != 6) return
        val pager = foregroundAutoScrollPager(story) ?: return
        val index = pager.invokeIntGetter("D1") ?: return
        val identity = pager.storyIdentityAt(index) ?: return
        if (!identitiesMatch(identity, pager.captureEnginePlayingIdentity())) return
        val pending = foregroundCompletion
        if (pending == null || pending.pager !== pager || pending.story !== story ||
            pending.index != index || pending.identity != identity
        ) foregroundCompletion = ForegroundCompletion(pager, story, index, identity)
        pager.retryForegroundCompletion()
    }

    private fun Any.retryForegroundCompletion() {
        val pending = foregroundCompletion ?: return
        if (pending.pager !== this || completingForegroundPager.get() === this) return
        val index = invokeIntGetter("D1")
        if (foregroundAutoScrollPager(pending.story) !== this || index != pending.index ||
            pending.story.invokeIntGetter("getState") != 6 ||
            !identitiesMatch(storyIdentityAt(pending.index), pending.identity) ||
            !identitiesMatch(captureEnginePlayingIdentity(), pending.identity)
        ) {
            foregroundCompletion = null
            return
        }
        if (readOfficialPagerScrollState() != 0) return
        if (pending.index + 1 >= officialFeedCountReady()) {
            if (!pending.requestedMore) {
                pending.requestedMore = true
                requestForegroundCompletionRows(pending.index)
                Log.trace { "StoryAutoNext: waiting at completed story index=${pending.index} for the next row" }
            }
            return
        }
        completingForegroundPager.set(this)
        try {
            nativeForegroundAutoScroll?.invoke(this)
        } finally {
            completingForegroundPager.remove()
        }
        val next = invokeIntGetter("D1")
        if (next != pending.index) {
            if (foregroundCompletion === pending) foregroundCompletion = null
            Log.trace { "StoryAutoNext: foreground completion index=${pending.index} next=$next" }
        }
    }

    private fun Any.requestForegroundCompletionRows(index: Int) {
        val host = storyPagerHost() ?: return
        runCatching {
            when (host.javaClass.name) {
                HOST_MAIN -> host.javaClass.getDeclaredMethod("wr", Int::class.javaPrimitiveType)
                    .apply { isAccessible = true }.invoke(host, index)
                HOST_SPACE -> {
                    val loader = host.javaClass.declaredFields
                        .firstOrNull { it.type.name == "com.bilibili.video.story.space.j" }
                        ?.apply { isAccessible = true }?.get(host) ?: return@runCatching
                    if (loader.javaClass.getMethod("c").invoke(loader) != true) return@runCatching
                    host.javaClass.declaredMethods.firstOrNull { it.name == "Cq" && it.parameterCount == 7 }
                        ?.apply { isAccessible = true }?.invoke(host, false, true, false, false, null, null, null)
                }
            }
        }.onFailure { Log.e(it) }
    }

    private fun hookStoryPlayerLooping() {
        val storyPlayerClass = "com.bilibili.video.story.player.StoryPlayer".let {
            runCatching { Class.forName(it, false, mClassLoader) }.getOrNull()
        } ?: return
        storyPlayerClass.hookMethod("setLooping", Boolean::class.javaPrimitiveType!!) { chain ->
            val requested = chain.args.firstOrNull() as? Boolean
            if (requested == true && isInBackground && isAutoNextEnabled()) {
                return@hookMethod null
            }
            if (requested == true && foregroundAutoScrollPager(chain.thisObject) != null) {
                val result = chain.proceed(arrayOf<Any>(false))
                foregroundNonLoopStory = chain.thisObject
                return@hookMethod result
            }
            if (foregroundNonLoopStory === chain.thisObject) foregroundNonLoopStory = null
            chain.proceed()
        }
        Log.s("StoryAutoNext: hooked ${storyPlayerClass.name}.setLooping")
    }

    /**
     * When the engine ran ahead in background (D1 still 0), align ViewPager2 before in-app
     * navigation (e.g. opening UP space) so Bilibili picks the currently playing video.
     */
    private fun Any.ensurePagerAlignedForNavigation(): Boolean = runCatching {
        val d1 = invokeIntGetter("D1", "getIndex") ?: -1
        val preferred = trackedIndex
            .coerceAtLeast(liveEngineIndex)
            .coerceAtLeast(backgroundEngineIndex)
        if (preferred <= d1 || preferred < 0) return@runCatching false
        val targetId = playingStoryKey ?: activeStoryKey ?: storyIdentityAt(preferred)
        Log.trace { "StoryAutoNext: align pager for navigation d1=$d1 -> $preferred id=$targetId" }
        syncPagerToEngineIndex(preferred, targetId)
        invokeIntGetter("D1", "getIndex") == preferred
    }.getOrElse {
        Log.e(it)
        false
    }

    /**
     * Official-aligned lifecycle hooks (jadx StoryPagerPlayer 8.39):
     *
     * - **App 进后台（仍在 Story 页）**：Fragment.onPause → u2() 仅 I=false + adapter.onPause；
     *   Q 保持 3，不写 f208480t。
     * - **App 回前台**：Fragment.onResume → w2()；后台播场景需 w2 后 x2 重绑 surface（seed f208480t）。
     * - **Q=4 / f208480t**：仅 Pager 切走 (p8→Q2(4))，不是 u2/w2；我们不在此 hook Q2。
     *
     * 扩展点（最小侵入）：
     * 1. u2/w2 — 后台连播、feed 快照、engine/pager 对齐（仅 engine 领先或 id 不一致时 F2→x2）
     * 2. F2 — 官方切页 API；后台刷新 handoff、前台跨片清 stale f208480t
     * 3. x2 — 仅 defer：handoff 期间 D1 与 engine 不一致时阻止 i3 抢先 x2
     * 4. h1/W2 — 防止 w2 冲刷把 feed 压成 1 条
     */
    private fun hookForegroundUserDrag(playerClass: Class<*>) {
        val callback = runCatching {
            Class.forName("${playerClass.name}\$h", false, mClassLoader)
        }.getOrNull() ?: playerClass.declaredClasses.firstOrNull { klass ->
            klass.declaredMethods.any { method ->
                method.name == "onPageScrollStateChanged" &&
                    method.parameterTypes.contentEquals(arrayOf(Int::class.javaPrimitiveType))
            }
        } ?: return
        // A newly attached recycler can accept a swipe before emitting its first DRAGGING
        // transition. Only accept an UP actually handled by this story pager's inner recycler.
        val pagerField = playerClass.declaredFields.firstOrNull {
            it.type.name == "androidx.viewpager2.widget.ViewPager2"
        }?.apply { isAccessible = true }
        val recycler = runCatching { mClassLoader.loadClass("androidx.viewpager2.widget.ViewPager2\$k") }.getOrNull()
        if (pagerField != null) recycler?.hookMethod("onTouchEvent", MotionEvent::class.java) { chain ->
            val result = chain.proceed()
            val flick = storyFlick
            if (flick != null && !flick.dragging && result == true &&
                (chain.args[0] as? MotionEvent)?.actionMasked == MotionEvent.ACTION_UP &&
                pagerField.get(flick.owner)?.let { it === (chain.thisObject as android.view.View).parent } == true
            ) flick.dragging = true
            result
        }
        callback.hookMethod("onPageScrollStateChanged", Int::class.javaPrimitiveType!!) { chain ->
            val owner = callback.declaredFields.firstOrNull { it.type == playerClass }
                ?.also { it.isAccessible = true }?.get(chain.thisObject)
            if (chain.args[0] == 1) { // ViewPager2.SCROLL_STATE_DRAGGING: a real touch gesture.
                storyFlick?.takeIf { it.owner === owner }?.dragging = true
                owner?.releaseForegroundResumeForUserDrag()
            }
            val result = chain.proceed()
            if (chain.args[0] == 0 && !activityPaused && !isInBackground) {
                owner?.retryForegroundCompletion()
                owner?.scheduleForegroundMetadataHeal("pager-idle")
                owner?.scheduleForegroundPlaybackRecovery()
            }
            result
        }
        callback.hookMethod("onPageSelected", Int::class.javaPrimitiveType!!) { chain ->
            val owner = callback.declaredFields.firstOrNull { it.type == playerClass }
                ?.also { it.isAccessible = true }?.get(chain.thisObject)
            val index = chain.args[0] as Int
            pendingStorySwipe?.let { if (it.owner === owner && it.index != index) pendingStorySwipe = null }
            foregroundCompletion?.let { if (it.pager === owner && it.index != index) foregroundCompletion = null }
            owner?.prepareRetainedMainSelection(index)
            val result = chain.proceed()
            if (!activityPaused && !isInBackground) {
                owner?.scheduleForegroundMetadataHeal("page-selected")
            }
            result
        }
        Log.s("StoryAutoNext: hooked ${callback.name} user drag resume release")
    }

    /** Keep a second fast flick from settling back onto the preceding flick's destination. */
    private fun finishStoryFlick(flick: StoryFlick, event: MotionEvent) {
        if (!flick.dragging || activityPaused || isInBackground || currentVisibleStoryPlayer() !== flick.owner) return
        val dy = event.y - flick.y
        val maxDuration = if (flick.awaitingFirstRow) 700L else 300L
        if (event.eventTime - event.downTime !in 1..maxDuration || kotlin.math.abs(dy) < flick.height * 0.15f ||
            kotlin.math.abs(dy) < kotlin.math.abs(event.x - flick.x) * 2f || flick.index < 0) return
        settleStorySwipe(flick.owner, flick.index, flick.item, dy < 0, flick.consecutive, event.eventTime,
            flick.awaitingFirstRow)
    }

    private fun settleStorySwipe(
        owner: Any, index: Int, anchor: Any?, forward: Boolean, consecutive: Boolean,
        endTime: Long, awaitingFirstRow: Boolean,
    ) {
        val count = owner.officialFeedCountReady()
        val target = index + if (forward) 1 else -1
        val current = owner.invokeIntGetter("D1", "getIndex") ?: return
        if (anchor == null && !(awaitingFirstRow && index == 0 && forward)) return
        val item = anchor ?: owner.storyItemAt(0)
        if (item != null && !owner.sameSwipeAnchor(index, item)) return
        if (target !in 0 until count) {
            if (forward && ((current == index && index == count - 1) ||
                    (awaitingFirstRow && count <= 0 && current in -1..0))) {
                if (swipeAssistEnabled) pendingStorySwipe = PendingStorySwipe(owner, index, item, endTime + 1500L)
                // An empty or failed batch does not select another page and therefore cannot
                // trigger wr again. A new forward gesture at the actual tail can retry it.
                if (prefetchEnabled && count > 0 && owner.isMainFeedStoryPlayer() && endTime - lastMainTailRetry >= LOAD_MORE_COOLDOWN_MS) {
                    lastMainTailRetry = endTime
                    refillMainRecommendations?.invoke(owner)
                }
            }
            return
        }
        // A native drag that already crossed several cards owns its actual destination.
        if (!swipeAssistEnabled || (current != target && current != index)) return
        lastFlickOwnerId = System.identityHashCode(owner)
        lastFlickEnd = endTime
        if (current != target || (consecutive && owner.readOfficialPagerScrollState() != 0)) {
            owner.callOfficialPagerAdvance(target, smooth = !consecutive)
            Log.trace { "StoryAutoNext: settle user flick start=$index target=$target consecutive=$consecutive" }
        }
    }

    private fun Any.sameSwipeAnchor(index: Int, item: Any): Boolean {
        val row = storyItemAt(index) ?: return false
        return row === item || ((item.invokeLongGetter("getCid") ?: 0L) > 0 && row.storyIdentity() == item.storyIdentity())
    }

    private fun Any.onStorySwipeRowsChanged() {
        val swipe = pendingStorySwipe?.takeIf { it.owner === this }
        val completion = foregroundCompletion?.takeIf { it.pager === this }
        if (swipe == null && completion == null) return
        mainHandler.post {
            if (swipe != null && pendingStorySwipe === swipe) consumePendingStorySwipe(android.os.SystemClock.uptimeMillis())
            if (completion != null && foregroundCompletion === completion) retryForegroundCompletion()
        }
    }

    private fun consumePendingStorySwipe(now: Long) {
        val swipe = pendingStorySwipe ?: return
        val owner = swipe.owner
        if (now > swipe.deadline || activityPaused || isInBackground || currentVisibleStoryPlayer() !== owner ||
            owner.invokeIntGetter("D1", "getIndex") != swipe.index ||
            (swipe.item != null && !owner.sameSwipeAnchor(swipe.index, swipe.item))
        ) {
            pendingStorySwipe = null
            return
        }
        val target = swipe.index + 1
        if (target >= owner.officialFeedCountReady() || owner.storyItemAt(target) == null) return
        pendingStorySwipe = null
        owner.callOfficialPagerAdvance(target, smooth = true)
        Log.trace { "StoryAutoNext: complete pending swipe target=$target" }
    }

    /** User navigation supersedes an unfinished automatic resume, including its saved index. */
    private fun Any.releaseForegroundResumeForUserDrag(): Boolean {
        retainMainRowsForForegroundNavigation()
        releaseRetainedMainNavigation()
        foregroundPlaybackRecoveryGeneration++
        foregroundMetadataHealGeneration++
        if (activityPaused || isInBackground || !shouldManageBackgroundLoopMode()) return false
        clearPausedResumeIntent("foreground-user-drag")
        if (!appBackgroundResumeHandoffEligible && !pendingPostW2SurfaceRebind &&
            System.currentTimeMillis() > postResumeFeedGuardUntilMs
        ) return false
        cancelPendingSurfaceRebind("foreground-user-drag")
        cancelPostResumeCatchUp()
        cancelForegroundResumeHandoff(this)
        clearPostResumeFeedGuard("foreground-user-drag")
        finishAppBackgroundResumeSession()
        backgroundEngineMoved = false
        backgroundEngineIndex = -1
        backgroundEngineHost = null
        backgroundEnginePlayerId = -1
        val d1 = invokeIntGetter("D1", "getIndex") ?: -1
        trackedIndex = d1
        liveEngineIndex = d1
        storyIdentityAt(d1)?.let {
            playingStoryKey = it
            activeStoryKey = it
        }
        Log.trace { "StoryAutoNext: released resume for user drag d1=$d1 count=${invokeIntGetter("N1")}" }
        return true
    }

    private fun hookForegroundSync(playerClass: Class<*>) {
        hookForegroundUserDrag(playerClass)
        val layoutObserver = runCatching { mClassLoader.loadClass("${playerClass.name}\$j") }.getOrNull()
        layoutObserver?.declaredMethods?.firstOrNull {
            it.name == "a" && it.parameterTypes.singleOrNull()?.name == "tv.danmaku.biliplayerv2.ControlContainerType"
        }?.hookMethod { chain ->
            val result = chain.proceed()
            currentVisibleStoryPlayer()?.innerStoryPlayer()?.let { armForegroundAutoScroll(it) }
            result
        }
        val u2PauseMethod = playerClass.declaredMethods.firstOrNull {
            it.name == "u2" && it.parameterCount == 0
        }
        if (u2PauseMethod != null) {
            u2PauseMethod.hookMethod { chain ->
                val player = chain.thisObject
                if (player.shouldManageBackgroundLoopMode() && activityPaused) {
                    if (player.isMainFeedStoryPlayer() && retainedMainTab?.returning == true) {
                        clearRetainedMainTab("main-app-background")
                    }
                    cancelPendingSurfaceRebind("u2-bg")
                    clearOuterTabHandoff()
                    cancelForegroundResumeHandoff()
                    appBackgroundResumeHandoffEligible = true
                    backgroundSessionHost = visibleSessionHost()
                    isInBackground = true
                    captureActiveStoryPlayer(player)
                    player.resolveStoryHostFromPlayer()?.let { host ->
                        host.captureSpacePageSnapshotIfNeeded("u2")
                        host.captureRelatedVideoDataSnapshotIfNeeded()
                    }
                    val d1OnPause = player.invokeIntGetter("D1", "getIndex") ?: -1
                    player.captureResumeHandoffIfNeeded(d1OnPause)
                    if (backgroundEngineMoved) {
                        player.realignEngineTrackingToPager("u2")
                    } else if (d1OnPause >= 0 &&
                        (liveEngineIndex > d1OnPause || trackedIndex > d1OnPause)
                    ) {
                        if (player.isStalePagerVersusSession(d1OnPause) ||
                            resumeHandoffIndex > d1OnPause ||
                            trackedIndex > d1OnPause ||
                            liveEngineIndex > d1OnPause
                        ) {
                            Log.trace {
                                "StoryAutoNext: u2 keep session tracked=$trackedIndex live=$liveEngineIndex " +
                                    "(d1=$d1OnPause stale pager after recreate)"
                            }
                        } else {
                            player.realignEngineTrackingToPager("u2-stale-track", force = true)
                        }
                    }
                    if (isAutoNextEnabled()) {
                        applyBackgroundLoopMode(player, autoNext = true)
                    }
                    ensurePolling()
                    Log.trace { "StoryAutoNext: bg pause tab=$visibleOuterTabIndex " +
                            "host=$backgroundSessionHost tag=${player.storyPagerTag()}" }
                }
                chain.proceed()
            }
        }

        val w2ResumeMethod = playerClass.declaredMethods.firstOrNull {
            it.name == "w2" && it.parameterCount == 0
        }
        if (w2ResumeMethod != null) {
            w2ResumeMethod.hookMethod { chain ->
                val player = chain.thisObject
                val playerHost = player.playerHostName()
                val upSpaceEntry = isUpSpacePlayerWithoutBgSession(playerHost)
                val managesBg = player.shouldManageBackgroundLoopMode()
                val pagerBefore = player.invokeIntGetter("D1", "getIndex") ?: -1
                val pendingIndex = player.resolvePendingEngineIndex(pagerBefore)
                val appBgResume = appBackgroundResumeHandoffEligible
                val pagerIdBefore = if (pagerBefore >= 0) player.storyIdentityAt(pagerBefore) else null
                val engineIdBefore = player.captureEnginePlayingIdentity()
                    ?: playingStoryKey ?: activeStoryKey
                val pendingId = when {
                    pagerIdBefore != null && engineIdBefore != null &&
                        identitiesMatch(pagerIdBefore, engineIdBefore) ->
                        pagerIdBefore
                    resumeHandoffIndex > pagerBefore && resumeHandoffId != null &&
                        (pagerIdBefore == null || !identitiesMatch(resumeHandoffId, pagerIdBefore)) ->
                        resumeHandoffId
                    appBgResume && resumeHandoffId != null -> resumeHandoffId
                    else -> engineIdBefore ?: resumeHandoffId
                }
                val catchUpIndex = when {
                    pendingIndex >= 0 -> pendingIndex
                    else -> player.resolveStalePagerCatchUpIndex(pagerBefore)
                }
                if (catchUpIndex >= 0) {
                    Log.trace { "StoryAutoNext: w2 pending F2 sync engine=$catchUpIndex " +
                            "pager=$pagerBefore id=$pendingId moved=$backgroundEngineMoved " +
                            "host=$playerHost tag=${player.storyPagerTag()} active=${player === activeStoryPlayer}" }
                }
                val runSync = catchUpIndex >= 0 && player.shouldRunW2PagerSync(catchUpIndex, pagerBefore)
                if (player.shouldCaptureForegroundResumeHandoff(runSync, managesBg)) {
                    player.beginForegroundResumeHandoff(pendingId, runSync)
                }
                if (managesBg) {
                    isInBackground = false
                    backgroundSessionHost = null
                    stopEndPolling()
                    captureActiveStoryPlayer(player)
                }
                if (managesBg && appBgResume) player.resolveStoryHostFromPlayer()?.let { host ->
                    host.restoreSpaceSessionContextIfNeeded()
                    host.restoreSpacePageSnapshotIfNeeded()
                    host.restoreRelatedVideoDataSnapshotIfNeeded(rebind = true)
                }
                if (managesBg && appBgResume && player.officialFeedCountReady() == 0) {
                    player.restoreResumeFeedSnapshotIfNeeded()
                }
                val preW2Synced = if (runSync) {
                    player.trySyncPagerBeforeW2Proceed(catchUpIndex, pendingId, pagerBefore)
                } else {
                    false
                }
                if (appBgResume) {
                    player.guardOfficialW2FeedFlushBeforeResume()
                }
                // Official w2: I=true, adapter.onResume(), flush f208484w via h1 (never W2 here).
                chain.proceed()
                val postW2Synced = if (runSync && appBgResume && !preW2Synced) {
                    player.finishW2BgPagerSyncAfterProceed(catchUpIndex, pendingId, pagerBefore)
                } else {
                    false
                }
                val w2PagerSynced = preW2Synced || postW2Synced
                when {
                    w2PagerSynced -> {
                        player.syncVisibleTabTrackingAfterW2()
                        player.syncStoryPlayerDirectorIndex(catchUpIndex)
                        clearBackgroundSession(catchUpIndex, pendingId)
                        if (player.readOfficialPagerStateQ() == 3) {
                            if (!player.rebindOfficialSurfaceAtD1("x2 after pre-w2 F2")) {
                                player.postOfficialSurfaceRebindAfterAppBgResume()
                            }
                        } else {
                            player.postOfficialSurfaceRebindAfterAppBgResume()
                        }
                        player.completeW2ResumeHandoffCycle()
                    }
                    runSync -> {
                        cancelPostResumeCatchUp()
                        runCatching {
                            player.syncPagerToEngineIndex(catchUpIndex, pendingId)
                        }.onFailure {
                            Log.e(it)
                            player.completeW2ResumeHandoffCycle()
                        }
                    }
                    else -> {
                        val outerHandoffSynced = if (!runSync && !appBgResume) {
                            player.finishOuterTabHandoffAfterW2()
                        } else {
                            false
                        }
                        player.syncVisibleTabTrackingAfterW2()
                        if (!outerHandoffSynced && upSpaceEntry && !isInBackground) {
                            player.syncPlayerTrackingFromPager("w2-space", full = false)
                        }
                        if (!runSync && catchUpIndex >= 0) {
                            Log.trace { "StoryAutoNext: w2 skip F2 sync host=$playerHost " +
                                    "tag=${player.storyPagerTag()} engine=$catchUpIndex " +
                                    "bgHost=$backgroundEngineHost active=${player === activeStoryPlayer}" }
                        }
                        if (!outerHandoffSynced && !player.shouldSyncOuterTabHandoff()) {
                            player.maybeRebindSurfaceAfterOfficialW2(managesBg, runSync, appBgResume)
                        }
                        player.completeW2ResumeHandoffCycle()
                    }
                }
                hookRuntimeTargets(player)
                if (managesBg && appBgResume && !pendingPostW2SurfaceRebind) {
                    player.scheduleForegroundPlaybackRecovery()
                }
                if (upSpaceEntry && !managesBg && !isInBackground) {
                    captureActiveStoryPlayerIfDominant(player)
                }
            }
            Log.s("StoryAutoNext: hooked ${playerClass.name}.w2 for post-official F2 sync")
        }

        val x2Method = playerClass.declaredMethods.firstOrNull {
            it.name == "x2" && it.parameterCount == 1 &&
                it.parameterTypes[0] == Boolean::class.javaPrimitiveType
        }
        if (x2Method != null) {
            // Official x2: w1(D1)→h2. Hook only defers i3→x2 during w2 F2 catch-up — no mutate f208480t.
            x2Method.hookMethod { chain ->
                val player = chain.thisObject
                // Programmatic selection can bind the new source before the first scroll pixel,
                // exposing the previous card's cover. Use the pager's own bind-on-idle flag.
                if (completingForegroundPager.get() === player && player.readOfficialPagerScrollState() == 2) {
                    val deferred = runCatching {
                        val callback = playerClass.declaredFields.first { it.type.name == "${playerClass.name}\$h" }
                            .apply { isAccessible = true }.get(player)
                        callback.javaClass.getDeclaredField("a").apply { isAccessible = true }.setBoolean(callback, true)
                    }.isSuccess
                    if (deferred) {
                        Log.trace { "StoryAutoNext: bind completed story's successor at scroll idle" }
                        return@hookMethod null
                    }
                }
                player.restoreRetainedMainTabIfNeeded()
                player.restoreGuardedResumeFeedBeforeX2()
                if (!player.alignBeforePostResumeX2IfNeeded("official")) {
                    return@hookMethod null
                }
                if (player.shouldBlockOfficialX2ForBgResume()) {
                    val d1 = player.invokeIntGetter("D1", "getIndex") ?: -1
                    val pending = player.resolvePendingEngineIndex(d1)
                    Log.trace {
                        "StoryAutoNext: defer official x2 d1=$d1 pending=$pending " +
                            "moved=$backgroundEngineMoved (w2 F2→x2)"
                    }
                    return@hookMethod null
                }
                if (!player.shouldBlockOfficialX2ForBgResume()) {
                    if (!isInBackground && !activityPaused && !player.isForegroundSeekHandoffActive()) {
                        if (!player.applyOfficialResumePosition() && !player.applyRetainedMainPositionIfNeeded() &&
                            !player.applyPausedResumePositionIfNeeded()) {
                            player.clearNativeStartPositionField()
                        }
                    }
                }
                player.ensureOfficialPlayableFeed("official-x2")
                player.restoreOfficialPlaybackStateObserver()
                if (!activityPaused && !isInBackground && player.playerHostName() == visibleSessionHost() &&
                    !player.isRenderAttachedToCurrentHolder()
                ) player.clearOfficialAdapterPlayingMarkerIfNeeded()
                val result = chain.proceed()
                player.restoreCoverAfterPlaybackBind()
                player.hideStaleEmptyFeedPlaceholder()
                player.scheduleForegroundPlaybackRecovery()
                result
            }
            Log.s("StoryAutoNext: hooked ${playerClass.name}.x2 defer-only")
        }

        // Official F2 = ViewPager setCurrentItem; mirror pager intent for handoff + stale seek guard.
        val f2Method = playerClass.declaredMethods.firstOrNull {
            it.name == "F2" && it.parameterCount == 2 &&
                it.parameterTypes[0] == Int::class.javaPrimitiveType &&
                it.parameterTypes[1] == Boolean::class.javaPrimitiveType
        }
        if (f2Method != null) {
            f2Method.hookMethod { chain ->
                val player = chain.thisObject
                val index = chain.args[0] as Int
                player.prepareRetainedMainSelection(index)
                if (player.shouldBlockRetainedMainPageChange(index)) {
                    Log.trace { "StoryAutoNext: block retained main page reset index=$index" }
                    return@hookMethod null
                }
                if (player.shouldBlockPostResumePagerReset(index)) {
                    Log.trace {
                        "StoryAutoNext: block post-resume F2 reset idx=$index " +
                            "target=$resumeHandoffIndex saved=$resumeHandoffCount id=$resumeHandoffId"
                    }
                    return@hookMethod null
                }
                if (player.shouldClearNativeStartOnForegroundPageChange(index)) {
                    player.clearNativeStartPositionField()
                    Log.trace { "StoryAutoNext: clear f208480t before F2 idx=$index" }
                }
                chain.proceed()
                if (!isInBackground && !activityPaused &&
                    System.currentTimeMillis() <= postResumeFeedGuardUntilMs
                ) {
                    val target = resumeHandoffIndex
                    if (target >= 0 && index != target && kotlin.math.abs(index - target) <= 1) {
                        clearPostResumeFeedGuard("foreground-adjacent-F2")
                    }
                }
                when {
                    isInBackground && activityPaused && player.shouldManageBackgroundLoopMode() ->
                        player.refreshResumeHandoffFromVisiblePager(index, "bg-F2")
                    !isInBackground && !activityPaused && !pendingPostW2SurfaceRebind -> {
                        player.storyIdentityAt(index)?.let { pagerId ->
                            if (player.shouldClearStaleNativeStartOnPageBind(pagerId)) {
                                player.clearNativeStartPositionField()
                                Log.trace {
                                    "StoryAutoNext: clear stale f208480t on F2 id=$pagerId idx=$index"
                                }
                            }
                        }
                    }
                }
            }
            Log.s("StoryAutoNext: hooked ${playerClass.name}.F2 pager sync")
        }

        val seekToMethod = playerClass.declaredMethods.firstOrNull {
            it.name == "seekTo" && it.parameterCount == 2 &&
                it.parameterTypes[0] == Int::class.javaPrimitiveType &&
                it.parameterTypes[1] == Boolean::class.javaPrimitiveType
        }
        if (seekToMethod != null) {
            // Progress-bar scrub in foreground — drop stale f208480t (official only sets t on Q→4).
            seekToMethod.hookMethod { chain ->
                val player = chain.thisObject
                if (!isInBackground && !activityPaused) foregroundPlaybackRecoveryGeneration++
                if (!isInBackground && !appBackgroundResumeHandoffEligible) {
                    cancelForegroundResumeHandoff(player)
                    player.clearNativeStartPositionField()
                }
                chain.proceed()
            }
        }
    }

    /**
     * Seed StoryPagerPlayer's native "seek-to on prepare" field (the int field "t",
     * f208480t). The app sets this to the current position when going inactive (Q2 state 4)
     * and, in its StoryPlayer.d.onStateChanged, seeks to it once the player reaches the
     * prepared state (3), then clears it. Reusing it lets the rebuild's reopen resume at the
     * background position natively, instead of starting at 0:00 and visibly jumping.
     */
    private fun Any.setNativeStartPosition(posMs: Long, forIdentity: String? = null) {
        if (posMs <= 0L) return
        runCatching {
            val field = javaClass.declaredFields.firstOrNull {
                it.name == "t" && it.type == Int::class.javaPrimitiveType
            } ?: return
            field.isAccessible = true
            field.setInt(this, posMs.toInt())
            nativeStartPositionSeededPlayerId = System.identityHashCode(this)
            forIdentity?.let { lastNativeStartIdentity = it }
            Log.trace { "StoryAutoNext: write f208480t=$posMs id=${forIdentity.orEmpty()}" }
        }.onFailure { Log.e(it) }
    }

    /** Clear seek-on-prepare seed for this player instance. */
    private fun Any.clearNativeStartPositionIfSeeded() {
        clearNativeStartPositionField()
    }

    /** Identity (bvid/cid) of the story item currently shown by this pager player (F1). */
    private fun Any.currentStoryIdentity(): String? = runCatching {
        val item = javaClass.methods.firstOrNull { it.name == "F1" && it.parameterCount == 0 }
            ?.invoke(this) ?: return null
        item.storyIdentity()
    }.getOrNull()

    /** Identity (bvid/cid) of the adapter item at the given index (V1). */
    private fun Any.storyItemAt(index: Int): Any? = runCatching {
        if (index < 0) return null
        val v1 = javaClass.cachedStoryMethod("V1", Int::class.javaPrimitiveType!!) ?: return null
        v1.invoke(this, index)
    }.getOrNull()

    /** Cards filtered from the story feed should not become bg auto-next resume anchors. */
    private fun isBackgroundAutoNextUnsafeCard(item: Any): Boolean {
        val type = item.javaClass
        fun bool(name: String) = runCatching {
            type.getDeclaredMethod(name).apply { isAccessible = true }.invoke(item) as? Boolean
        }.getOrNull() == true
        return bool("isAd") || bool("isLive") ||
            (StoryUpFilter.enabled() && StoryUpFilter.isBlockedUp(item)) ||
            (StoryBoostFilter.enabled() && StoryBoostFilter.isBoostMarked(item))
    }

    private fun Any.isUnsafeStoryIndex(index: Int): Boolean {
        val item = storyItemAt(index) ?: return false
        return isBackgroundAutoNextUnsafeCard(item)
    }

    /** Prefer BV-backed UGC when pause/resume lands on ad/live (unknown/cid). */
    private fun Any.preferredResumeIdentity(d1: Int): String? {
        resumeHandoffId?.let { return it }
        captureEnginePlayingIdentity()?.let { return it }
        playingStoryKey?.let { return it }
        activeStoryKey?.let { return it }
        if (d1 >= 0 && !isUnsafeStoryIndex(d1)) {
            storyIdentityAt(d1)?.let { return it }
        }
        val count = invokeIntGetter("N1") ?: 0
        if (d1 >= 0) {
            for (i in d1 downTo 0) {
                if (!isUnsafeStoryIndex(i)) return storyIdentityAt(i)
            }
            for (i in (d1 + 1) until count) {
                if (!isUnsafeStoryIndex(i)) return storyIdentityAt(i)
            }
        }
        return null
    }

    /** Identity (bvid/cid) of the adapter item at the given index (V1). */
    private fun Any.storyIdentityAt(index: Int): String? = storyItemAt(index)?.storyIdentity()

    private fun storyIdentityAt(index: Int): String? = activeStoryPlayer?.storyIdentityAt(index)

    private fun currentStoryIdentity(): String? = activeStoryPlayer?.currentStoryIdentity()

    /**
     * After Activity recreate, ViewPager D1 resets to 0 while the engine/session stayed on a
     * later item (log: w2 keep session tracked=22 d1=0, then u2-stale-track wrongly realigned to 0).
     */
    private fun Any.isStalePagerVersusSession(d1: Int): Boolean {
        if (d1 < 0) return false
        val sessionIdx = maxOf(
            liveEngineIndex,
            trackedIndex,
            backgroundEngineIndex,
            resumeHandoffIndex,
        ).coerceAtLeast(-1)
        return sessionIdx > d1
    }

    private fun Any.resolveStalePagerCatchUpIndex(pagerIndex: Int): Int {
        if (pagerIndex < 0) return -1
        retainedMainReturnIndex().takeIf { it >= 0 }?.let { return if (it == pagerIndex) -1 else it }
        resolvePausedResumeTargetIndex().takeIf { it >= 0 }?.let {
            return if (it == pagerIndex) -1 else it
        }
        if (!isStalePagerVersusSession(pagerIndex)) return -1
        val host = playerHostName()
        if (host != null && trackedIndexHost != null && host != trackedIndexHost &&
            !backgroundEngineMoved &&
            backgroundEngineHost == null &&
            resumeHandoffHost == null
        ) {
            return -1
        }
        if (!ownsActiveBackgroundResumeSession()) return -1
        return maxOf(
            liveEngineIndex,
            trackedIndex,
            backgroundEngineIndex,
            resumeHandoffIndex,
            captureEnginePlayingIndex(),
        ).coerceAtLeast(0)
    }

    /** A retained user pause cannot advance to an older tracked maximum or a recreated core's default. */
    private fun Any.resolvePausedResumeTargetIndex(): Int {
        if (backgroundEngineMoved || playerHostName() != pausedResumeHost) return -1
        val id = pausedResumeIdentity ?: return -1
        indexOfStoryIdentity(id).takeIf { it >= 0 }?.let { return it }
        if (identitiesMatch(resumeHandoffId, id) && resumeHandoffIndex >= 0 &&
            resumeFeedSnapshot?.getOrNull(resumeHandoffIndex)?.let {
                identitiesMatch(it.storyIdentity(), id)
            } == true
        ) return resumeHandoffIndex
        return -1
    }

    /** Map session index onto the current feed; prefer identity when the feed was truncated. */
    private fun Any.resolveHandoffIndexForFeed(
        feedCount: Int,
        d1OnPause: Int,
        sessionIdx: Int,
        currentId: String?,
    ): Int {
        if (feedCount <= 0) return -1
        if (sessionIdx > d1OnPause && sessionIdx in 0 until feedCount) {
            val idIndex = currentId?.let { indexOfStoryIdentity(it) } ?: -1
            if (idIndex < 0 || idIndex <= d1OnPause || identitiesMatch(storyIdentityAt(sessionIdx), currentId)) {
                return sessionIdx
            }
        }
        currentId?.let { id ->
            indexOfStoryIdentity(id).takeIf { it >= 0 }?.let { return it }
        }
        if (sessionIdx in 0 until feedCount) return sessionIdx
        if (d1OnPause in 0 until feedCount) return d1OnPause
        resumeHandoffId?.let { id ->
            indexOfStoryIdentity(id).takeIf { it >= 0 }?.let { return it }
        }
        return -1
    }

    private fun Any.ensureHandoffFeedRestored(): Boolean {
        restoreResumeFeedSnapshotIfNeeded()
        return (invokeIntGetter("N1") ?: 0) > 0
    }

    /** Rebuild pager at [index] and bind title/cover after bg feed collapse. */
    private fun Any.applyHandoffPagerRecovery(
        index: Int,
        targetId: String?,
        source: String,
    ): Boolean = runCatching {
        withStoryPagerActiveFlag {
            applyOfficialResumePosition()
            callOfficialPagerAdvance(index, smooth = false)
            syncOfficialPagerIndex(index)
            notifyOfficialPageMetadata(index)
            trackedIndex = index
            liveEngineIndex = index
            resumeHandoffIndex = index
            resumeHandoffHost = playerHostName()
            targetId?.let {
                playingStoryKey = it
                activeStoryKey = it
                resumeHandoffId = it
            }
        }
        syncStoryPlayerDirectorIndex(index)
        rebindOfficialSurfaceAtD1("x2 after handoff recovery")
        scheduleForegroundMetadataHeal("recover-$source")
        Log.trace {
            "StoryAutoNext: handoff pager recovery idx=$index id=$targetId source=$source"
        }
        true
    }.getOrElse {
        Log.e(it)
        false
    }

    /** Restore u2 snapshot and realign pager to the saved video id/index. */
    private fun Any.tryRecoverHandoffPager(
        preferredIndex: Int,
        targetId: String?,
        source: String,
    ): Boolean {
        ensureHandoffFeedRestored()
        val resolved = resolveCatchUpIndex(preferredIndex, targetId)
        if (resolved >= 0) {
            return applyHandoffPagerRecovery(resolved, targetId, source)
        }
        val id = targetId ?: resumeHandoffId ?: return false
        val byId = indexOfStoryIdentity(id)
        if (byId >= 0) {
            return applyHandoffPagerRecovery(byId, id, source)
        }
        return false
    }

    /** u2: save feed size + session before official w2 h1 can replace the list with a single item. */
    private fun Any.captureResumeHandoffIfNeeded(d1OnPause: Int) {
        val feedCount = invokeIntGetter("N1") ?: -1
        if (System.currentTimeMillis() <= postResumeFeedGuardUntilMs &&
            feedCount in 1 until resumeHandoffCount
        ) {
            Log.trace {
                "StoryAutoNext: keep guarded resume snapshot on pause count=$feedCount " +
                    "saved=$resumeHandoffCount idx=$resumeHandoffIndex id=$resumeHandoffId"
            }
            return
        }
        // A new pause belongs to the current engine, even after an earlier handoff or backward swipe.
        val engineId = captureEnginePlayingIdentity()
        val engineIndex = engineId?.let { indexOfStoryIdentity(it) } ?: -1
        val sessionIdx = engineIndex.takeIf { it >= 0 } ?: maxOf(
            liveEngineIndex,
            trackedIndex,
            backgroundEngineIndex,
            captureEnginePlayingIndex(),
        ).coerceAtLeast(-1)
        val stalePager = isStalePagerVersusSession(d1OnPause)
        var currentId = engineId ?: if (sessionIdx > d1OnPause || stalePager) {
            playingStoryKey ?: activeStoryKey ?: captureEnginePlayingIdentity()
                ?: if (feedCount > 0 && sessionIdx in 0 until feedCount) {
                    storyIdentityAt(sessionIdx)
                } else {
                    null
                }
        } else {
            preferredResumeIdentity(d1OnPause)
                ?: playingStoryKey ?: activeStoryKey ?: captureEnginePlayingIdentity()
        }
        if (engineId == null && (sessionIdx > d1OnPause || stalePager) &&
            feedCount > 0 && sessionIdx in 0 until feedCount
        ) {
            val sessionId = storyIdentityAt(sessionIdx)
            val currentIndex = currentId?.let { indexOfStoryIdentity(it) } ?: -1
            if (sessionId != null && (currentIndex < 0 || currentIndex <= d1OnPause)) {
                if (currentIndex in 0 until sessionIdx) {
                    Log.trace {
                        "StoryAutoNext: ignore stale pager identity idx=$currentIndex " +
                            "session=$sessionIdx id=$currentId -> $sessionId"
                    }
                }
                currentId = sessionId
            }
        }
        if (feedCount >= 1) {
            resumeHandoffCount = feedCount
            resumeHandoffPlayerId = System.identityHashCode(this)
            resumeHandoffHost = playerHostName()
            if (currentId != null) resumeHandoffId = currentId
            val handoffIdx = resolveHandoffIndexForFeed(feedCount, d1OnPause, sessionIdx, currentId)
            if (handoffIdx >= 0) resumeHandoffIndex = handoffIdx
            captureResumeFeedSnapshot()?.let { snap ->
                resumeFeedSnapshot = snap
                if (snap.size > resumeHandoffCount) resumeHandoffCount = snap.size
                currentId?.let { id ->
                    snap.indexOfFirst { item ->
                        identitiesMatch(item.storyIdentity(), id)
                    }.takeIf { it >= 0 }?.let { resumeHandoffIndex = it }
                }
                Log.trace {
                    "StoryAutoNext: snapshot feed size=${snap.size} idx=$resumeHandoffIndex id=$currentId"
                }
            }
        }
        if (sessionIdx < 0 && d1OnPause < 0) return
        if (sessionIdx <= d1OnPause && !isStalePagerVersusSession(d1OnPause)) {
            if (feedCount >= 1) {
                val idx = resolveHandoffIndexForFeed(feedCount, d1OnPause, sessionIdx, currentId)
                    .takeIf { it >= 0 } ?: maxOf(sessionIdx, d1OnPause).coerceAtLeast(0)
                resumeHandoffIndex = idx
                resumeHandoffHost = playerHostName()
                Log.trace {
                    "StoryAutoNext: capture resume handoff idx=$idx count=$feedCount " +
                        "id=$currentId host=$resumeHandoffHost (h1-guard)"
                }
            }
            return
        }
        val idx = resolveHandoffIndexForFeed(feedCount, d1OnPause, sessionIdx, currentId)
            .takeIf { it >= 0 } ?: maxOf(sessionIdx, d1OnPause).coerceAtLeast(0)
        resumeHandoffIndex = idx
        resumeHandoffId = currentId
        resumeHandoffCount = feedCount
        resumeHandoffPlayerId = System.identityHashCode(this)
        resumeHandoffHost = playerHostName()
        Log.trace {
            "StoryAutoNext: capture resume handoff idx=$idx count=$resumeHandoffCount " +
                "id=$resumeHandoffId host=$resumeHandoffHost"
        }
    }

    /** Snapshot the actual chain without re-filtering the currently admitted/playing card. */
    private fun Any.captureResumeFeedSnapshot(): List<Any>? = runCatching {
        val count = invokeIntGetter("N1") ?: return@runCatching null
        if (count < 1) return@runCatching null
        val v1 = javaClass.methods.firstOrNull {
            it.name == "V1" && it.parameterTypes.contentEquals(arrayOf(Int::class.javaPrimitiveType))
        } ?: return@runCatching null
        val items = ArrayList<Any>(count)
        for (i in 0 until count) {
            v1.invoke(this, i)?.let { items.add(it) }
        }
        items.takeIf { it.isNotEmpty() }
    }.getOrNull()

    private fun Any.refreshResumeFeedSnapshotAfterBackgroundAppend(source: String) {
        if (!isResumeHandoffArmed()) return
        if (!ownsResumeHandoffHost()) return
        val snapshot = captureResumeFeedSnapshot() ?: return
        if (snapshot.size <= (resumeFeedSnapshot?.size ?: 0)) return
        resumeFeedSnapshot = snapshot
        resumeHandoffCount = maxOf(resumeHandoffCount, snapshot.size)
        resumeHandoffHost = playerHostName()
        resumeHandoffId?.let { id ->
            snapshot.indexOfFirst { item ->
                identitiesMatch(item.storyIdentity(), id)
            }.takeIf { it >= 0 }?.let { resumeHandoffIndex = it }
        }
        Log.trace {
            "StoryAutoNext: refresh feed snapshot after $source size=${snapshot.size} " +
                "resumeIdx=$resumeHandoffIndex id=$resumeHandoffId"
        }
    }

    private fun Any.canUseResumeFeedSnapshotForPlayer(): Boolean {
        if (resumeFeedSnapshot == null || resumeHandoffCount < 1) return false
        if (!ownsResumeHandoffHost()) return false
        if (resumeHandoffPlayerId > 0 &&
            resumeHandoffPlayerId != System.identityHashCode(this) &&
            resumeHandoffHost == null
        ) {
            return false
        }
        return true
    }

    private fun Any.storyVideoAdapterOrNull(): Any? = runCatching {
        javaClass.declaredFields.firstOrNull {
            it.type.name == "com.bilibili.video.story.StoryVideoAdapter"
        }?.apply { isAccessible = true }?.get(this)
    }.getOrNull()

    /** N1 when adapter exists; -1 if adapter not bound yet (w2 onResume has not run). */
    private fun Any.officialFeedCountReady(): Int {
        if (storyVideoAdapterOrNull() == null) return -1
        return invokeIntGetter("N1") ?: -1
    }

    private fun Any.syncPagerIndexForW2Resume(
        preferredIndex: Int,
        targetId: String?,
        pagerBefore: Int,
        logPrefix: String,
    ): Boolean {
        val count = officialFeedCountReady()
        if (count < 0) return false
        val idIndex = if (targetId != null) indexOfStoryIdentity(targetId) else -1
        if (count <= preferredIndex && idIndex < 0) {
            Log.trace {
                "StoryAutoNext: $logPrefix F2 skipped — count=$count need>$preferredIndex id=$targetId"
            }
            return false
        }
        val resolved = resolveCatchUpIndex(preferredIndex, targetId)
        if (resolved < 0) return false
        Log.trace {
            "StoryAutoNext: $logPrefix F2 sync engine=$resolved pager=$pagerBefore count=$count id=$targetId"
        }
        applyOfficialResumePosition()
        withStoryPagerActiveFlag {
            callOfficialPagerAdvance(resolved, smooth = false)
            syncOfficialPagerIndex(resolved)
            trackedIndex = resolved
            liveEngineIndex = resolved
            targetId?.let {
                playingStoryKey = it
                activeStoryKey = it
            }
        }
        val d1 = invokeIntGetter("D1", "getIndex") ?: -1
        val pagerId = if (d1 >= 0) storyIdentityAt(d1) else null
        val ok = d1 == resolved &&
            (targetId == null || identitiesMatch(pagerId, targetId))
        if (ok) {
            Log.trace { "StoryAutoNext: $logPrefix F2 ok index=$resolved id=$targetId d1=$d1" }
        }
        return ok
    }

    /**
     * Re-apply saved feed when w2/h1 left N1 truncated (not just wrong D1).
     * Last resort only — prefer F2 when the official chain is still intact (log 085002).
     */
    private fun Any.restoreResumeFeedSnapshotIfNeeded(): Boolean {
        if (resumeFeedRestoreInProgress) return false
        if (!canUseResumeFeedSnapshotForPlayer()) return false
        val snapshot = resumeFeedSnapshot ?: return false
        if (snapshot.isEmpty() || resumeHandoffCount < 1) return false
        val countBefore = officialFeedCountReady()
        if (countBefore < 0) {
            Log.trace { "StoryAutoNext: skip feed restore — adapter not ready" }
            return false
        }
        if (countBefore >= resumeHandoffCount) {
            if (System.currentTimeMillis() > postResumeFeedGuardUntilMs) {
                resumeFeedSnapshot = null
            }
            return false
        }
        return runCatching {
            resumeFeedRestoreInProgress = true
            resumeFeedRestorePlayer = this
            val w2 = javaClass.methods.firstOrNull {
                it.name == "W2" && it.parameterCount == 3 &&
                    List::class.java.isAssignableFrom(it.parameterTypes[0])
            } ?: return@runCatching false
            val batch = ArrayList(snapshot)
            val restoredIndex = resumeHandoffId?.let { id ->
                batch.indexOfFirst { item -> identitiesMatch(item.storyIdentity(), id) }
            } ?: resumeHandoffIndex.coerceIn(0, batch.size - 1)
            if (restoredIndex < 0) {
                Log.trace {
                    "StoryAutoNext: incomplete original snapshot — cannot replace paused clip with another item"
                }
                return@runCatching false
            }
            withStoryPagerActiveFlag {
                if (pausedResumePositionMs > 0 && identitiesMatch(resumeHandoffId, pausedResumeIdentity)) {
                    setNativeStartPosition(pausedResumePositionMs, pausedResumeIdentity)
                }
                w2.invoke(this, batch, null, restoredIndex)
            }
            val countAfter = invokeIntGetter("N1") ?: 0
            val restored = countAfter == batch.size || countAfter > countBefore
            Log.trace {
                "StoryAutoNext: restore feed snapshot items=${batch.size} " +
                    "(raw=${snapshot.size}) count $countBefore->$countAfter " +
                    "resumeIdx=$resumeHandoffIndex->$restoredIndex ok=$restored"
            }
            if (restored) {
                hideStaleEmptyFeedPlaceholder()
                resumeHandoffIndex = restoredIndex
                resumeHandoffCount = batch.size
                resumeFeedSnapshot = batch
                armPostResumeFeedGuard("restore-feed-snapshot")
                if (System.currentTimeMillis() > postResumeFeedGuardUntilMs) {
                    resumeFeedSnapshot = null
                }
            }
            restored
        }.getOrElse {
            Log.e(it)
            false
        }.also {
            resumeFeedRestoreInProgress = false
            resumeFeedRestorePlayer = null
        }
    }

    private fun Throwable.isRecyclerViewLayoutBusy(): Boolean {
        var current: Throwable? = this
        while (current != null) {
            if (current is IllegalStateException) {
                val message = current.message
                if (message?.contains("RecyclerView", ignoreCase = true) == true &&
                    message.contains("computing a layout", ignoreCase = true)
                ) {
                    return true
                }
            }
            current = current.cause
        }
        return false
    }

    /**
     * F2 while the adapter still holds the full fg chain — official w2 h1 flush runs in proceed()
     * and can collapse N1 to 1 before post-proceed F2 (log 175335: engine=35 count=1).
     */
    private fun Any.trySyncPagerBeforeW2Proceed(
        preferredIndex: Int,
        targetId: String?,
        pagerBefore: Int,
    ): Boolean {
        if (preferredIndex < 0 || !shouldRunW2PagerSync(preferredIndex, pagerBefore)) return false
        if (!canUseResumeFeedSnapshotForPlayer()) {
            resumeFeedSnapshot = null
        }
        val count = officialFeedCountReady()
        if (count < 0) {
            Log.trace { "StoryAutoNext: pre-w2 defer F2 — adapter not ready" }
            return false
        }
        if (count == 0) {
            Log.trace {
                "StoryAutoNext: pre-w2 defer F2 count=0 — wait for official w2 onResume (no h1 rebuild)"
            }
            return false
        }
        if (count >= resumeHandoffCount) {
            return syncPagerIndexForW2Resume(preferredIndex, targetId, pagerBefore, "pre-w2")
        }
        if (canUseResumeFeedSnapshotForPlayer()) {
            Log.trace {
                "StoryAutoNext: pre-w2 partial shrink count=$count saved=$resumeHandoffCount — restore"
            }
            restoreResumeFeedSnapshotIfNeeded()
            return syncPagerIndexForW2Resume(preferredIndex, targetId, pagerBefore, "pre-w2-restore")
        }
        return syncPagerIndexForW2Resume(preferredIndex, targetId, pagerBefore, "pre-w2")
    }

    /** After official w2 onResume when pre-w2 deferred (adapter was empty or F2 failed). */
    private fun Any.finishW2BgPagerSyncAfterProceed(
        catchUpIndex: Int,
        pendingId: String?,
        pagerBefore: Int,
    ): Boolean {
        if (catchUpIndex < 0 || !shouldRunW2PagerSync(catchUpIndex, pagerBefore)) return false
        if (!canUseResumeFeedSnapshotForPlayer()) {
            resumeFeedSnapshot = null
        }
        var count = officialFeedCountReady()
        if (count < 0) {
            Log.trace { "StoryAutoNext: post-w2 defer F2 — adapter not ready" }
            return false
        }
        val idIndex = if (pendingId != null) indexOfStoryIdentity(pendingId) else -1
        if (count >= resumeHandoffCount && (count > catchUpIndex || idIndex >= 0)) {
            return syncPagerIndexForW2Resume(catchUpIndex, pendingId, pagerBefore, "post-w2")
        }
        if (count in 1 until resumeHandoffCount && canUseResumeFeedSnapshotForPlayer()) {
            Log.trace {
                "StoryAutoNext: post-w2 partial shrink count=$count saved=$resumeHandoffCount — restore"
            }
            restoreResumeFeedSnapshotIfNeeded()
            count = officialFeedCountReady()
            if (count > catchUpIndex || (pendingId != null && indexOfStoryIdentity(pendingId) >= 0)) {
                return syncPagerIndexForW2Resume(catchUpIndex, pendingId, pagerBefore, "post-w2-restore")
            }
        }
        if (count == 0 && playerHostName() == HOST_SPACE) {
            Log.trace {
                "StoryAutoNext: post-w2 wait official space list saved=$resumeHandoffCount " +
                    "idx=$catchUpIndex"
            }
            requestOfficialPagerInForVisibleHost("post-w2-space-empty")
            return false
        }
        if (count == 0 && canUseResumeFeedSnapshotForPlayer()) {
            Log.trace { "StoryAutoNext: post-w2 restore last resort count=0 saved=$resumeHandoffCount" }
            if (restoreResumeFeedSnapshotIfNeeded()) {
                return syncPagerIndexForW2Resume(catchUpIndex, pendingId, pagerBefore, "post-w2-empty")
            }
        }
        return false
    }

    /**
     * When the user swipes back in foreground (pager index drops) but a prior background session
     * left liveEngineIndex ahead, the next background auto-next must start from the pager — not
     * continue from stale engine index (see log d1=0 advanced to index=5).
     */
    private fun Any.indexOfStoryIdentity(targetId: String?): Int {
        if (targetId == null) return -1
        val count = invokeIntGetter("N1") ?: 0
        for (i in 0 until count) {
            if (identitiesMatch(storyIdentityAt(i), targetId)) return i
        }
        return -1
    }

    /** Index the engine is actually playing — not ViewPager D1 which can preload ahead. */
    private fun Any.captureEnginePlayingIndex(): Int {
        val engineId = captureEnginePlayingIdentity() ?: playingStoryKey ?: activeStoryKey
        indexOfStoryIdentity(engineId).takeIf { it >= 0 }?.let { return it }
        val d1 = invokeIntGetter("D1", "getIndex") ?: -1
        if (liveEngineIndex >= 0) return liveEngineIndex
        if (trackedIndex >= 0) return trackedIndex
        return d1
    }

    /**
     * Reset companion indices to pager D1 after the user swipes in foreground or re-enters
     * background on an earlier item. [force] skips guards that keep engine-ahead during bg play.
     */
    private fun Any.reconcileForegroundPageFromPager(source: String) {
        if (isInBackground || activityPaused) return
        if (System.identityHashCode(this) == pagerSyncInProgressPlayerId) return
        if (officialX2RebindInProgress || appBackgroundResumeHandoffEligible) return
        if (playerHostName() != visibleSessionHost()) return
        val d1 = invokeIntGetter("D1", "getIndex") ?: return
        if (liveEngineIndex == d1 && trackedIndex == d1 && !backgroundEngineMoved) return
        realignEngineTrackingToPager(source, force = true)
    }

    private fun Any.realignEngineTrackingToPager(source: String, force: Boolean = false) {
        val d1 = invokeIntGetter("D1", "getIndex") ?: return
        if (force && d1 <= 0 && (resumeHandoffId != null || resumeFeedSnapshot != null)) {
            val preferred = maxOf(
                resumeHandoffIndex,
                liveEngineIndex,
                trackedIndex,
                backgroundEngineIndex,
            ).coerceAtLeast(0)
            if (tryRecoverHandoffPager(preferred, resumeHandoffId, source)) {
                return
            }
        }
        val host = playerHostName()
        val upSpaceOwnFeed = isUpSpacePlayerWithoutBgSession(host)
        if (!force) {
            // D1 can preload the next page while audio still plays the current item — never pull engine up.
            if (source == "u2" && liveEngineIndex >= 0 && d1 > liveEngineIndex && !upSpaceOwnFeed) {
                return
            }
            if (backgroundEngineMoved && liveEngineIndex > d1) {
                if (!upSpaceOwnFeed) return
            }
            // w2 adapter flush / u2 pause can report D1=0 while engine is still at the paused index.
            if (liveEngineIndex > d1 && source in setOf("addVideo", "resolve", "u2") && !upSpaceOwnFeed) {
                return
            }
        }
        if (liveEngineIndex == d1 && trackedIndex == d1 && !backgroundEngineMoved) return
        Log.trace { "StoryAutoNext: realign engine to pager d1=$d1 " +
                "(live=$liveEngineIndex tracked=$trackedIndex source=$source)" }
        trackedIndex = d1
        liveEngineIndex = d1
        backgroundEngineIndex = -1
        backgroundEngineMoved = false
        storyIdentityAt(d1)?.let {
            playingStoryKey = it
            activeStoryKey = it
        }
    }

    /** Current engine slot for background auto-next / media-button previous. */
    private fun Any.resolveBackgroundCurrentIndex(): Int {
        val engineIdx = captureEnginePlayingIndex()
        val d1 = invokeIntGetter("D1", "getIndex") ?: 0
        val engineId = captureEnginePlayingIdentity() ?: playingStoryKey ?: activeStoryKey
        val pagerIdAtD1 = if (d1 >= 0) storyIdentityAt(d1) else null
        val d1MatchesEngine = engineId != null && pagerIdAtD1 != null &&
            identitiesMatch(engineId, pagerIdAtD1)
        // Pager and engine agree — D1 is canonical (covers fg swipe-back before u2 realign).
        if (d1MatchesEngine && d1 >= 0) {
            return d1
        }
        val engineIdIndex = engineId?.let { indexOfStoryIdentity(it) } ?: -1
        if (engineIdIndex >= 0 && (engineIdIndex > d1 || pagerIdAtD1 == null ||
                !identitiesMatch(engineId, pagerIdAtD1))
        ) {
            return engineIdIndex
        }
        if (backgroundEngineMoved) {
            return maxOf(
                trackedIndex.takeIf { it >= 0 } ?: engineIdx,
                liveEngineIndex,
                backgroundEngineIndex,
                engineIdx,
            )
        }
        // Ignore preload-ahead D1 and stale tracked indices left from bg→fg w2 sync.
        var current = engineIdx
        trackedIndex.takeIf { it >= 0 && it <= engineIdx }?.let { current = maxOf(current, it) }
        liveEngineIndex.takeIf { it >= 0 && it <= engineIdx }?.let { current = maxOf(current, it) }
        return current
    }

    /**
     * Map engine index to pager index. Prefer the canonical engine slot when identity matches
     * there; otherwise pick the duplicate closest to [preferredIndex] (not global firstAny tail).
     * After bg feed refresh the same id may sit at a lower index than [preferredIndex] — still
     * follow identity (official nq() uses aid/cid only).
     */
    private fun Any.resolveCatchUpIndex(preferredIndex: Int, targetId: String?): Int {
        val count = invokeIntGetter("N1") ?: 0
        if (count <= 0) return -1
        if (preferredIndex in 0 until count && targetId != null) {
            val atPreferred = storyIdentityAt(preferredIndex)
            if (identitiesMatch(atPreferred, targetId)) {
                return preferredIndex
            }
        }
        if (preferredIndex >= count &&
            resumeHandoffIndex == preferredIndex &&
            resumeHandoffId != null &&
            targetId != null &&
            identitiesMatch(resumeHandoffId, targetId)
        ) {
            return -1
        }
        if (preferredIndex >= count && targetId != null && resumeHandoffId != null &&
            identitiesMatch(resumeHandoffId, targetId)
        ) {
            Log.trace {
                "StoryAutoNext: keep out-of-range engine preferred=$preferredIndex " +
                    "count=$count id=$targetId (skip stale id resolve)"
            }
            return -1
        }
        if (targetId != null) {
            var best = -1
            var bestDist = Int.MAX_VALUE
            for (i in 0 until count) {
                if (!identitiesMatch(storyIdentityAt(i), targetId)) continue
                val dist = if (preferredIndex >= 0) kotlin.math.abs(i - preferredIndex) else i
                if (best < 0 || dist < bestDist || (dist == bestDist && i < best)) {
                    best = i
                    bestDist = dist
                }
            }
            if (best >= 0) {
                if (best != preferredIndex) {
                    Log.trace {
                        "StoryAutoNext: resolve by id $targetId preferred=$preferredIndex -> $best count=$count"
                    }
                }
                return best
            }
        }
        if (preferredIndex in 0 until count) return preferredIndex
        return -1
    }

    /** Match full bvid/cid keys; cid-only when bvid is unknown (StoryPlayer.l vs adapter V1). */
    private fun identitiesMatch(a: String?, b: String?): Boolean {
        if (a == null || b == null) return false
        if (a == b) return true
        val aParts = a.split('/', limit = 2)
        val bParts = b.split('/', limit = 2)
        val aBvid = aParts.getOrNull(0)?.takeIf { it.isNotBlank() && it != "unknown" }
        val bBvid = bParts.getOrNull(0)?.takeIf { it.isNotBlank() && it != "unknown" }
        val aCid = aParts.getOrNull(1)?.toLongOrNull()?.takeIf { it > 0L }
        val bCid = bParts.getOrNull(1)?.toLongOrNull()?.takeIf { it > 0L }
        if (aCid != null && bCid != null && aCid == bCid) return true
        if (aBvid != null && bBvid != null && aBvid == bBvid) return true
        return false
    }

    private fun Any.uniqueStoryAppendItems(incoming: List<*>): List<Any> {
        val count = invokeIntGetter("N1") ?: 0
        val known = ArrayList<String>(count + incoming.size)
        for (i in 0 until count) {
            storyIdentityAt(i)?.let { known.add(it) }
        }
        val result = ArrayList<Any>(incoming.size)
        incoming.forEach { item ->
            val story = item ?: return@forEach
            val id = story.storyIdentity()
            val duplicate = known.any { identitiesMatch(it, id) }
            if (!duplicate) {
                result.add(story)
                known.add(id)
            }
        }
        return result
    }

    /** StoryPagerPlayer.h1 defer buffer (f208484w / field `w`); clear after bg append to avoid w2 double-flush. */
    private fun Any.clearDeferredFeedQueue(): Int = runCatching {
        val field = javaClass.declaredFields.firstOrNull { it.name == "w" }
            ?: return@runCatching 0
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val list = field.get(this) as? ArrayList<Any?> ?: return@runCatching 0
        if (list.isEmpty()) return@runCatching 0
        val first = list.firstOrNull() ?: return@runCatching 0
        if (!first.javaClass.name.contains("StoryDetail")) return@runCatching 0
        val n = list.size
        field.set(this, null)
        runCatching {
            javaClass.getDeclaredField("x").apply { isAccessible = true }.setBoolean(this, false)
        }
        n
    }.getOrElse {
        Log.e(it)
        0
    }

    /** jadx StoryPagerPlayer.h2(): I || Q==2 — when false, W2/h1 defer into field `w`. */
    private fun Any.isOfficialPagerActive(): Boolean {
        val resumed = runCatching {
            javaClass.getDeclaredField("I").apply { isAccessible = true }.getBoolean(this)
        }.getOrNull() ?: false
        val q = invokeIntGetter("Q") ?: 0
        return resumed || q == 2
    }

    private fun isResumeHandoffArmed(): Boolean =
        resumeHandoffCount >= 2 &&
            (appBackgroundResumeHandoffEligible || isInBackground || activityPaused ||
                System.currentTimeMillis() <= postResumeFeedGuardUntilMs)

    private fun Any.officialDeferredFeedQueueSize(): Int = runCatching {
        javaClass.getDeclaredField("w").apply { isAccessible = true }
            .get(this)?.let { (it as? List<*>)?.size } ?: 0
    }.getOrDefault(0)

    private fun Any.officialDeferredFeedIsFullReplace(): Boolean = runCatching {
        javaClass.getDeclaredField("x").apply { isAccessible = true }.getBoolean(this)
    }.getOrDefault(false)

    /** Drop f208484w before w2(); official w2 with f208485x=true calls W2/F1 and wipes the chain. */
    private fun Any.clearOfficialDeferredFeedQueue() {
        runCatching {
            javaClass.getDeclaredField("w").apply { isAccessible = true }.set(this, null)
            javaClass.getDeclaredField("x").apply { isAccessible = true }.setBoolean(this, false)
        }.onFailure { Log.e(it) }
    }

    private fun Any.consumeBackgroundDeferredH1(incoming: List<*>): Boolean {
        if (!isInBackground || !activityPaused) return false
        if (backgroundAppendH1InProgress || resumeFeedRestoreInProgress) return false
        if (!shouldManageBackgroundLoopMode()) return false
        if (isOfficialPagerActive()) return false
        val batch = uniqueStoryAppendItems(incoming)
        val queued = clearDeferredFeedQueue()
        if (batch.isEmpty()) {
            Log.trace {
                "StoryAutoNext: drop duplicate bg deferred h1 size=${incoming.size} queued=$queued"
            }
            return true
        }
        scheduleDeferredH1Append(batch, "bg-deferred-h1", queued)
        Log.trace {
            "StoryAutoNext: schedule bg deferred h1 ${incoming.size}->${batch.size}, queued=$queued"
        }
        return true
    }

    private fun Any.scheduleDeferredH1Append(batch: List<Any>, source: String, queued: Int, attempt: Int = 0) {
        val player = this
        mainHandler.postDelayed({
            runCatching {
                val fieldI = player.javaClass.declaredFields.firstOrNull {
                    it.name == "I" && it.type == Boolean::class.javaPrimitiveType
                }
                fieldI?.isAccessible = true
                val wasI = fieldI?.getBoolean(player) ?: true
                val h1 = player.javaClass.methods.firstOrNull {
                    it.name == "h1" && it.parameterTypes.size == 1 &&
                        List::class.java.isAssignableFrom(it.parameterTypes[0])
                } ?: return@runCatching
                backgroundAppendH1InProgress = true
                try {
                    if (!wasI) fieldI?.setBoolean(player, true)
                    h1.invoke(player, batch)
                } catch (e: InvocationTargetException) {
                    val cause = e.cause
                    val layoutBusy = cause is IllegalStateException &&
                        cause.message?.contains("computing a layout", ignoreCase = true) == true
                    if (layoutBusy && attempt < 5) {
                        Log.trace { "StoryAutoNext: defer $source append retry=${attempt + 1}" }
                        player.scheduleDeferredH1Append(batch, source, queued, attempt + 1)
                        return@runCatching
                    }
                    throw e
                } finally {
                    backgroundAppendH1InProgress = false
                    if (!wasI) fieldI?.setBoolean(player, wasI)
                }
                val deferred = player.clearDeferredFeedQueue()
                player.refreshResumeFeedSnapshotAfterBackgroundAppend(source)
                Log.trace {
                    "StoryAutoNext: consume $source ${batch.size} items, " +
                        "queued=$queued/$deferred new count=${player.invokeIntGetter("N1")}"
                }
            }.onFailure { Log.e(it) }
        }, if (attempt == 0) 80L else 120L)
    }

    private fun Any.shouldBlockPostResumeHugeH1(incoming: List<*>): Boolean {
        if (System.currentTimeMillis() > postResumeFeedGuardUntilMs) return false
        if (!ownsResumeHandoffHost()) return false
        val saved = resumeHandoffCount
        if (saved < 2) return false
        val threshold = maxOf(saved * 4, 200)
        if (incoming.size <= threshold) return false
        Log.trace {
            "StoryAutoNext: block post-resume huge h1 size=${incoming.size} " +
                "saved=$saved idx=$resumeHandoffIndex id=$resumeHandoffId"
        }
        return true
    }

    /**
     * jadx w2(): flush f208484w — if f208485x then W2/F1 (clear+replace), else h1/P0 (append).
     * Background API often queues a 1-card W2 while I=false; w2 then replaces 39 items with 1.
     */
    private fun Any.guardOfficialW2FeedFlushBeforeResume() {
        if (!isResumeHandoffArmed()) return
        if (!ownsResumeHandoffHost()) return
        // A pending official batch may be the only data left after a long background release.
        if (officialFeedCountReady() <= 0 || !hasRecoverableResumeAnchor()) return
        val queued = officialDeferredFeedQueueSize()
        if (queued <= 0) return
        if (!officialDeferredFeedIsFullReplace() && queued <= 200) return
        Log.trace {
            "StoryAutoNext: drop deferred ${if (officialDeferredFeedIsFullReplace()) "W2" else "h1"} " +
                "queue size=$queued saved=$resumeHandoffCount (official w2 would flush stale bg queue)"
        }
        clearOfficialDeferredFeedQueue()
    }

    /** Only protect a handoff if its clip still exists in the adapter or its saved chain. */
    private fun Any.hasRecoverableResumeAnchor(): Boolean {
        val id = resumeHandoffId ?: return false
        return indexOfStoryIdentity(id) >= 0 ||
            resumeFeedSnapshot?.any { identitiesMatch(it.storyIdentity(), id) } == true
    }

    private fun wouldReplaceSavedResumeChain(incoming: List<*>): Boolean {
        val saved = resumeFeedSnapshot ?: return false
        if (saved.size != resumeHandoffCount ||
            saved.none { identitiesMatch(it.storyIdentity(), resumeHandoffId) }
        ) return false
        return incoming.size != saved.size || incoming.indices.any {
            !identitiesMatch(incoming[it]?.storyIdentity(), saved[it].storyIdentity())
        }
    }

    /** Block W2 while I=false from queueing a shrink-replace batch into f208484w. */
    private fun Any.shouldBlockDeferredW2Replace(incoming: List<*>): Boolean {
        if (resumeFeedRestoreInProgress) return false
        if (!isResumeHandoffArmed()) return false
        if (!ownsResumeHandoffHost()) return false
        if (isOfficialPagerActive()) return false
        if (!hasRecoverableResumeAnchor() && resumeFeedSnapshot.isNullOrEmpty()) return false
        if (wouldReplaceSavedResumeChain(incoming)) return true
        val handoffId = resumeHandoffId
        val containsHandoff = handoffId != null &&
            incoming.any { item -> identitiesMatch(item?.storyIdentity(), handoffId) }
        if (incoming.size >= resumeHandoffCount && containsHandoff) return false
        Log.trace {
            "StoryAutoNext: block deferred W2 size=${incoming.size} saved=$resumeHandoffCount " +
                "tag=${storyPagerTag()}"
        }
        return true
    }

    /**
     * Once a full snapshot has been restored, a foreground W2 with a small API page can replace
     * the adapter before onContainerCreated/x2 binds the surface. That leaves the engine playing
     * the handoff item while the visible holder belongs to the new small list.
     */
    private fun Any.shouldBlockPostResumeW2Replace(incoming: List<*>): Boolean {
        if (resumeFeedRestoreInProgress) return false
        if (System.currentTimeMillis() > postResumeFeedGuardUntilMs) return false
        if (resumeHandoffCount < 2) return false
        if (!ownsResumeHandoffHost()) return false
        val currentCount = invokeIntGetter("N1") ?: -1
        if (!hasRecoverableResumeAnchor() && resumeFeedSnapshot.isNullOrEmpty()) return false
        if (wouldReplaceSavedResumeChain(incoming)) return true
        val handoffId = resumeHandoffId
        val containsHandoff = handoffId != null &&
            incoming.any { item -> identitiesMatch(item?.storyIdentity(), handoffId) }
        val destructive = incoming.size < maxOf(currentCount, resumeHandoffCount) ||
            (handoffId != null && !containsHandoff)
        if (!destructive) return false
        Log.trace {
            "StoryAutoNext: block post-resume W2 replace size=${incoming.size} old=$currentCount " +
                "saved=$resumeHandoffCount idx=$resumeHandoffIndex id=$handoffId " +
                "tag=${storyPagerTag()}"
        }
        return true
    }

    private fun Any.storyAdapterOwnerPlayer(): Any? {
        val adapter = this
        return listOfNotNull(activeStoryPlayer, mainFeedStoryPlayer, upSpaceStoryPlayer)
            .firstOrNull { player ->
                runCatching { player.getStoryVideoAdapter() === adapter }.getOrDefault(false)
            }
    }

    private fun Any.shouldBlockAdapterFullReplace(incoming: List<*>, requestedIndex: Int): Boolean {
        if (resumeFeedRestoreInProgress) return false
        if (!isResumeHandoffArmed()) return false
        val owner = storyAdapterOwnerPlayer() ?: return false
        if (!owner.ownsResumeHandoffHost()) return false
        val currentCount = runCatching {
            javaClass.methods.firstOrNull { it.name == "getItemCount" && it.parameterCount == 0 }
                ?.invoke(this) as? Int
        }.getOrNull() ?: -1
        if (!owner.hasRecoverableResumeAnchor() && resumeFeedSnapshot.isNullOrEmpty()) {
            return false
        }
        if (wouldReplaceSavedResumeChain(incoming)) return true
        val handoffId = resumeHandoffId
        val containsHandoff = handoffId != null &&
            incoming.any { item -> identitiesMatch(item?.storyIdentity(), handoffId) }
        val destructive = incoming.size < maxOf(currentCount, resumeHandoffCount) ||
            (handoffId != null && !containsHandoff)
        if (!destructive) return false
        Log.trace {
            "StoryAutoNext: block adapter F1 replace size=${incoming.size} old=$currentCount " +
                "saved=$resumeHandoffCount idx=$requestedIndex id=$handoffId"
        }
        return true
    }

    /** Identity of the video StoryPlayer is actually playing (not stale adapter index). */
    private fun Any.captureEnginePlayingIdentity(): String? = runCatching {
        val storyPlayer = javaClass.declaredFields.firstOrNull {
            it.type.name == "com.bilibili.video.story.player.StoryPlayer"
        }?.apply { isAccessible = true }?.get(this) ?: return@runCatching null
        val params = storyPlayer.javaClass.methods.firstOrNull {
            it.name == "l" && it.parameterCount == 0
        }?.invoke(storyPlayer) ?: return@runCatching null
        params.storyIdentity()
    }.getOrNull()

    /**
     * The live IPlayerCoreService that StoryPlayer actually plays through (StoryPlayer field
     * b, concrete type == playerCoreMethods.serviceClass / vd3.p0). This is the authoritative
     * position/seek target for both background and foreground; the reflection-scanned
     * activePlayerCore can resolve to an unrelated object that reports position 0.
     */
    private fun liveStoryPlayerCore(): Any? =
        foregroundHandoffStoryPlayer?.liveStoryPlayerCoreFrom()
            ?: (if (isInBackground) storyPlayerForBackgroundAutoNext() else activeStoryPlayer)
                ?.liveStoryPlayerCoreFrom()

    /** IPlayerCoreService bound to a specific StoryPagerPlayer (not global activeStoryPlayer). */
    private fun Any.liveStoryPlayerCoreFrom(): Any? = runCatching {
        val serviceClass = instance.playerCoreMethods?.serviceClass ?: return@runCatching null
        val storyPlayer = javaClass.declaredFields.firstOrNull {
            it.type.name == "com.bilibili.video.story.player.StoryPlayer"
        }?.apply { isAccessible = true }?.get(this) ?: return@runCatching null
        storyPlayer.javaClass.declaredFields.asSequence()
            .mapNotNull { f -> runCatching { f.isAccessible = true; f.get(storyPlayer) }.getOrNull() }
            .firstOrNull { serviceClass.isInstance(it) }
    }.getOrNull()

    private fun hookRuntimeTargets(root: Any?) {
        if (root == null) return
        val targets = collectReachableObjects(root, 4)
        activePlayerCore = targets.firstOrNull { it.javaClass.hasPlaybackPositionMethods() }
        targets.filter { it.javaClass.isStoryLoopingTarget() }.forEach { target ->
            hookConcreteLoopingClass(target.javaClass)
        }
        targets.filter { it.javaClass.hasStoryAdapterReplaceMethod() }.forEach { target ->
            hookStoryVideoAdapterClass(target.javaClass)
        }
    }

    /**
     * Background playback: auto-next OFF = native single-loop; ON = loop disabled so end-of-play can advance.
     */
    private fun applyBackgroundLoopMode(root: Any, autoNext: Boolean) {
        if (autoNext) {
            forceLoopingOffPlayer(root)
        } else {
            forceLoopingOnPlayer(root)
        }
        invokeRootSetLooping(root, loop = !autoNext)
        Log.trace { "StoryAutoNext: background loop mode autoNext=$autoNext singleLoop=${!autoNext}" }
    }

    /** Disable looping so playback-end can trigger auto-next. */
    private fun forceLoopingOffPlayer(root: Any) {
        collectReachableObjects(root, 4)
            .filter { it.javaClass.isStoryLoopingTarget() }
            .forEach { forceLoopingOff(it) }
    }

    /** Restore native single-loop when auto-next is off. */
    private fun forceLoopingOnPlayer(root: Any) {
        collectReachableObjects(root, 4)
            .filter { it.javaClass.isStoryLoopingTarget() }
            .forEach { forceLoopingOn(it) }
    }

    private fun invokeRootSetLooping(root: Any, loop: Boolean) {
        runCatching {
            root.javaClass.methods.firstOrNull { it.isLoopingSetter() }?.let { method ->
                method.isAccessible = true
                method.invoke(root, loop)
            }
        }.onFailure { Log.e(it) }
    }

    private fun collectReachableObjects(root: Any?, maxDepth: Int): List<Any> {
        val visited = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
        return collectReachableObjects(root, visited, 0, maxDepth)
    }

    private fun collectReachableObjects(
        obj: Any?,
        visited: MutableSet<Any>,
        depth: Int,
        maxDepth: Int,
    ): List<Any> {
        if (obj == null || depth > maxDepth || !visited.add(obj)) return emptyList()
        val clazz = obj.javaClass
        if (clazz.isPrimitiveLike()) return emptyList()
        val out = mutableListOf<Any>()
        out.add(obj)
        if (obj is ViewGroup) {
            repeat(obj.childCount) { index ->
                out.addAll(collectReachableObjects(obj.getChildAt(index), visited, depth + 1, maxDepth))
            }
        }
        var current: Class<*>? = clazz
        while (current != null && current != Any::class.java) {
            current.declaredFields.forEach { field ->
                if (Modifier.isStatic(field.modifiers)) return@forEach
                runCatching {
                    field.isAccessible = true
                    field.get(obj)
                }.getOrNull()?.let { value ->
                    if (value.javaClass.isStoryCandidateContainer()) {
                        out.addAll(collectReachableObjects(value, visited, depth + 1, maxDepth))
                    }
                }
            }
            current = current.superclass
        }
        return out.distinctBy { System.identityHashCode(it) }
    }

    private fun Class<*>.isStoryCandidateContainer(): Boolean {
        val name = name
        return name.startsWith("com.bilibili.video.story.") ||
            name.startsWith("tv.danmaku.biliplayerv2.") ||
            name.startsWith("com.bilibili.playerbizcommon.") ||
            name.startsWith("tv.danmaku.videoplayer.") ||
            name.startsWith("vd3.") ||
            name.startsWith("androidx.viewpager.") ||
            name.startsWith("androidx.recyclerview.") ||
            name.startsWith("android.view.") ||
            interfaces.any { it.name == "com.bilibili.video.story.player.t" } ||
            declaredMethods.any {
                it.isLoopingSetter() || it.hasPlaybackPositionSignature() || it.isPageControllerMethod()
            }
    }

    private fun Class<*>.isStoryLoopingTarget(): Boolean =
        !isInterface &&
            !Modifier.isAbstract(modifiers) &&
            declaredMethods.any { it.isLoopingSetter() || it.isIndexedLoopingSetter() }

    private fun Class<*>.isPrimitiveLike(): Boolean =
        isPrimitive ||
            name.startsWith("java.lang.") ||
            name.startsWith("java.util.") ||
            name.startsWith("kotlin.")

    private fun Method.isLoopingSetter(): Boolean =
        name == "setLooping" &&
            parameterTypes.contentEquals(arrayOf(Boolean::class.javaPrimitiveType)) &&
            !Modifier.isAbstract(modifiers)

    private fun Method.isIndexedLoopingSetter(): Boolean =
        parameterTypes.size == 2 &&
            parameterTypes[0] == Int::class.javaPrimitiveType &&
            parameterTypes[1] == Boolean::class.javaPrimitiveType &&
            returnType == Void.TYPE &&
            !Modifier.isAbstract(modifiers) &&
            name.contains("loop", ignoreCase = true)

    private fun Method.hasPlaybackPositionSignature(): Boolean =
        parameterCount == 0 &&
            (returnType == Int::class.javaPrimitiveType || returnType == Long::class.javaPrimitiveType) &&
            name in setOf("getCurrentPosition", "getRealCurrentPosition", "getDuration", "getRealDuration")

    private fun Class<*>.hasPlaybackPositionMethods(): Boolean =
        declaredMethods.any {
            it.parameterCount == 0 && it.name in setOf("getCurrentPosition", "getRealCurrentPosition")
        } &&
            declaredMethods.any {
                it.parameterCount == 0 && it.name in setOf("getDuration", "getRealDuration")
            }

    private fun Class<*>.hasStoryAdapterReplaceMethod(): Boolean =
        methods.any { method ->
            method.name == "F1" &&
                method.parameterCount == 2 &&
                method.parameterTypes[0] == List::class.java &&
                method.parameterTypes[1] == Int::class.javaPrimitiveType
        }

    private fun Method.isPageControllerMethod(): Boolean =
        (name == "setCurrentItem" && parameterTypes.size in 1..2 && parameterTypes[0] == Int::class.javaPrimitiveType) ||
            (name == "smoothScrollToPosition" && parameterTypes.contentEquals(arrayOf(Int::class.javaPrimitiveType)))

    private fun hookConcreteLoopingClass(clazz: Class<*>) {
        if (!hookedConcreteClasses.add(clazz.name)) return
        val methods = clazz.declaredMethods.filter { it.isLoopingSetter() || it.isIndexedLoopingSetter() }
        if (methods.isEmpty()) return
        methods.forEach { method ->
            method.isAccessible = true
            method.hookMethod { chain ->
                val boolIndex = chain.args.indexOfLast { it is Boolean }
                val requested = chain.args.getOrNull(boolIndex) as? Boolean
                if (boolIndex >= 0 && requested == true && isInBackground && isAutoNextEnabled()) {
                    return@hookMethod null
                }
                chain.proceed()
            }
        }
        Log.s("StoryAutoNext: hooked runtime looping class ${clazz.name} methods=${methods.joinToString { it.name }}")
    }

    private fun hookStoryVideoAdapterClass(clazz: Class<*>) {
        val replaceMethod = clazz.methods.firstOrNull { method ->
            method.name == "F1" &&
                method.parameterCount == 2 &&
                method.parameterTypes[0] == List::class.java &&
                method.parameterTypes[1] == Int::class.javaPrimitiveType
        } ?: return
        if (!hookedStoryAdapterClasses.add(replaceMethod.declaringClass.name)) return
        replaceMethod.isAccessible = true
        replaceMethod.hookMethod { chain ->
            val incoming = chain.args[0] as? List<*> ?: return@hookMethod chain.proceed()
            val requestedIndex = chain.args[1] as? Int ?: -1
            val adapter = chain.thisObject
            val owner = adapter.storyAdapterOwnerPlayer()
            if (owner?.shouldBlockRetainedMainReplace(incoming) == true) {
                Log.trace { "StoryAutoNext: keep retained main chain over adapter replace rows=${incoming.size}" }
                return@hookMethod null
            }
            if (adapter.shouldBlockAdapterFullReplace(incoming, requestedIndex)) {
                return@hookMethod null
            }
            val index = owner?.retainedMainReplacementIndex(incoming, requestedIndex) ?: requestedIndex
            if (index == requestedIndex) chain.proceed() else {
                val args = chain.args.toTypedArray()
                args[1] = index
                chain.proceed(args)
            }
        }
        Log.s("StoryAutoNext: hooked ${replaceMethod.declaringClass.name}.F1 replace guard")
    }

    private fun forceLoopingOff(target: Any) {
        target.javaClass.declaredMethods.firstOrNull { it.isLoopingSetter() }?.let { method ->
            runCatching {
                method.isAccessible = true
                method.invoke(target, false)
            }.onFailure { Log.e(it) }
        }
    }

    private fun forceLoopingOn(target: Any) {
        target.javaClass.declaredMethods.firstOrNull { it.isLoopingSetter() }?.let { method ->
            runCatching {
                method.isAccessible = true
                method.invoke(target, true)
            }.onFailure { Log.e(it) }
        }
    }

    private fun ensurePolling() {
        if (!isAutoNextEnabled() || !isInBackground || !activityPaused) return
        if (polling) return
        polling = true
        val runnable = object : Runnable {
            override fun run() {
                if (!isAutoNextEnabled() || !isInBackground || !activityPaused) {
                    stopEndPolling()
                    return
                }
                runCatching { checkPlaybackEndAndNext() }.onFailure { Log.e(it) }
                if (polling && isInBackground) {
                    mainHandler.postDelayed(this, POLL_INTERVAL_MS)
                }
            }
        }
        endPollingRunnable = runnable
        mainHandler.post(runnable)
        Log.trace { "StoryAutoNext: started end polling" }
    }

    private fun stopEndPolling() {
        endPollingRunnable?.let { mainHandler.removeCallbacks(it) }
        endPollingRunnable = null
        polling = false
    }

    /**
     * Keep trackedIndex aligned with the pager on addVideo. In background the engine runs ahead
     * of ViewPager2/D1(); never pull trackedIndex down to stale D1=0 during loadMore h1().
     */
    private fun reconcileTrackedIndexOnAddVideo(player: Any, backgroundLoadActive: Boolean) {
        if (isInBackground || backgroundEngineMoved) return
        if (isUpSpacePlayerWithoutBgSession(player.playerHostName())) {
            player.syncPlayerTrackingFromPager("addVideo-space", full = false)
            return
        }
        // Foreground: follow pager metadata, not engine — engine can lag during auto-next/swipe.
        player.currentStoryIdentity()?.let {
            playingStoryKey = it
            activeStoryKey = it
        }
        val currentD1 = player.invokeIntGetter("D1", "getIndex") ?: 0
        if (!backgroundLoadActive && trackedIndex >= 0 && currentD1 < trackedIndex) {
            if (liveEngineIndex <= currentD1) {
                trackedIndex = currentD1
                liveEngineIndex = currentD1
            }
        } else if (trackedIndex < currentD1 && liveEngineIndex <= currentD1) {
            trackedIndex = currentD1
            liveEngineIndex = currentD1
        }
    }

    private fun checkPlaybackEndAndNext() {
        if (!isAutoNextEnabled() || !isInBackground || !activityPaused) return
        val root = storyPlayerForBackgroundAutoNext() ?: return
        if (root.shouldRetainPausedResume()) return
        val core = liveStoryPlayerCore() ?: return
        val position = core.invokeLongGetter("getCurrentPosition", "getRealCurrentPosition") ?: return
        val duration = core.invokeLongGetter("getDuration", "getRealDuration") ?: return
        prefetchOfficialStoryListIfNeeded()
        if (duration <= 0L || position <= 0L || duration - position > END_THRESHOLD_MS) return
        val now = System.currentTimeMillis()
        if (now - lastNextAtMs < NEXT_COOLDOWN_MS) return
        Log.trace { "StoryAutoNext: playback ended key=$activeStoryKey, position=$position, duration=$duration, " +
                "core=${core.javaClass.name}#${System.identityHashCode(core)} bg=$isInBackground" }
        if (triggerNextStory()) {
            lastNextAtMs = now
        }
    }

    private fun prefetchOfficialStoryListIfNeeded() {
        // Background auto-next only consumes existing feed slots; prefetch would append
        // extra recommendation batches and mix them with the A→B→C→D chain.
        if (isInBackground) return
        val root = activeStoryPlayer ?: return
        val d1 = root.invokeIntGetter("D1", "getIndex") ?: return
        val current = if (trackedIndex >= d1) trackedIndex else d1
        val count = root.invokeIntGetter("N1") ?: return
        if (count <= 0 || current < count - 3) return
        root.callOfficialStoryLoadMore(current, force = false, prefetch = true)
    }

    private fun triggerNextStory(): Boolean = runCatching {
        val root = storyPlayerForBackgroundAutoNext() ?: return@runCatching false
        val d1 = root.invokeIntGetter("D1", "getIndex") ?: return false
        val current = root.resolveBackgroundCurrentIndex()
        val count = root.invokeIntGetter("N1") ?: 0
        if (count <= current + 1) {
            root.requestOfficialStoryTailLoadMore(current)
            Log.trace { "StoryAutoNext: waiting official loadMore current=$current count=$count" }
            return false
        }
        var nextIndex = current + 1
        var skippedSkippable = 0
        while (nextIndex < count && skippedSkippable < 8 && root.isUnsafeStoryIndex(nextIndex)) {
            nextIndex++
            skippedSkippable++
        }
        if (skippedSkippable > 0) {
            Log.trace {
                "StoryAutoNext: skipped $skippedSkippable ad/live card(s) before index=$nextIndex"
            }
        }
        if (nextIndex >= count) {
            root.requestOfficialStoryTailLoadMore(current)
            Log.trace { "StoryAutoNext: waiting official loadMore current=$current count=$count" }
            return false
        }
        // Only fetch when the next adapter slot does not exist yet (official tail behaviour).
        // Unconditional loadMore on every step was appending fresh API batches at the tail
        // while the engine walked indices 1,2,3… — mixing EFG with the original BCD chain.
        val moved = root.callOfficialStoryNext(nextIndex)
        if (moved) {
            trackedIndex = nextIndex
            backgroundEngineIndex = nextIndex
            backgroundEngineMoved = true
            liveEngineIndex = nextIndex
            rememberBackgroundEnginePlayer(root)
            val identity = root.captureEnginePlayingIdentity()
                ?: root.storyIdentityAt(nextIndex)
            activeStoryKey = identity ?: activeStoryKey
            playingStoryKey = identity ?: playingStoryKey
            root.refreshResumeHandoffFromVisiblePager(nextIndex, "bg-auto-next")
            applyBackgroundLoopMode(root, autoNext = true)
            val d1After = root.invokeIntGetter("D1", "getIndex") ?: -1
            Log.trace { "StoryAutoNext: advanced engine to index=$nextIndex " +
                    "(d1=$d1After was=$d1 id=$playingStoryKey)" }
        }
        return moved
    }.getOrElse {
        Log.e(it)
        false
    }

    /** Tail / media-next: next slot missing — loadMore immediately, do not wait. */
    private fun Any.requestOfficialStoryTailLoadMore(currentIndex: Int) {
        callOfficialStoryLoadMore(currentIndex, force = true)
        callOfficialStoryPlayModeNextIfNeeded()
    }

    private fun Any.resolveStoryHostFromPlayer(): Any? = runCatching {
        val hostFromPlayer = runCatching {
            javaClass.declaredFields.firstOrNull { it.name == "F" }
                ?.also { it.isAccessible = true }
                ?.get(this)
        }.getOrNull()
        var resolved = hostFromPlayer?.takeIf { it.isStoryHost() }
            ?: activeStoryHost?.takeIf { it.isStoryHost() }
            ?: findStoryHost()
        if (resolved == null) return@runCatching null
        if (isMainFeedStoryPlayer() && visibleSessionHost() == HOST_MAIN &&
            resolved.javaClass.name == HOST_SPACE
        ) {
            resolved = findStoryHost()?.takeIf { it.javaClass.name == HOST_MAIN } ?: resolved
            Log.trace { "StoryAutoNext: loadMore rerouted from UP-space host to main feed" }
        }
        resolved
    }.getOrNull()

    private fun clearSpaceSnapshots() {
        spacePageSnapshot = null
        spaceMetaSnapshot = null
        relatedVideoDataSnapshot = null
        spaceSnapshotAnchor = null
        spaceSnapshotType = -1
        spaceSnapshotFragment = null
        spaceSnapshotShareData = null
    }

    private fun Any.spaceAnchor(): Any? = runCatching {
        if (javaClass.name != HOST_SPACE) return@runCatching null
        javaClass.declaredFields.firstOrNull {
            it.type.name == "com.bilibili.video.story.StoryDetail"
        }?.also { it.isAccessible = true }?.get(this)
    }.getOrNull()

    private fun Any.captureSpaceSnapshotAnchor() {
        val anchor = spaceAnchor() ?: return
        if (spaceSnapshotAnchor != null &&
            (spaceSnapshotType != relatedSpaceType() ||
                !identitiesMatch(spaceSnapshotAnchor?.storyIdentity(), anchor.storyIdentity()))
        ) {
            spacePageSnapshot = null
            spaceMetaSnapshot = null
            relatedVideoDataSnapshot = null
        }
        spaceSnapshotAnchor = anchor
        spaceSnapshotType = relatedSpaceType()
        spaceSnapshotFragment = this
    }

    private fun Any.ownsSpaceSnapshot(): Boolean =
        javaClass.name == HOST_SPACE && spaceSnapshotFragment === this &&
            spaceSnapshotType == relatedSpaceType() &&
            identitiesMatch(spaceSnapshotAnchor?.storyIdentity(), spaceAnchor()?.storyIdentity())

    /** Entry dialogs are one-shot requests; restored FragmentManager state owns any open panel. */
    private fun clearSpaceEntryDialogRequest(shareData: Any) {
        runCatching {
            val setter = shareData.javaClass.methods.firstOrNull {
                it.name == "setStorySpaceShowDialog" && it.parameterCount == 1
            } ?: return@runCatching
            val none = setter.parameterTypes[0].getField("None").get(null)
            setter.invoke(shareData, none)
        }.onFailure { Log.e(it) }
    }

    /** Rebuild the official navigation context before asking an empty space to fetch its list. */
    private fun Any.restoreSpaceSessionContextIfNeeded() {
        if (javaClass.name != HOST_SPACE || !appBackgroundResumeHandoffEligible ||
            resumeHandoffHost != HOST_SPACE || visibleOuterTabIndex != 1
        ) return
        if (spaceAnchor() != null) return
        val shareData = spaceSnapshotShareData ?: return
        runCatching {
            val restoreContext = javaClass.declaredMethods.firstOrNull {
                it.name == "oq" && it.parameterCount == 1 &&
                    it.parameterTypes[0].isInstance(shareData)
            }?.also { it.isAccessible = true } ?: return@runCatching
            clearSpaceEntryDialogRequest(shareData)
            restoreContext.invoke(this, shareData)
            spaceSnapshotFragment = this
            Log.trace { "StoryAutoNext: restored space navigation context type=$spaceSnapshotType" }
        }.onFailure { Log.e(it) }
    }

    private fun relatedVideoDataSize(data: Any?): Int = runCatching {
        val list = data?.javaClass?.methods?.firstOrNull {
            it.name == "d" && it.parameterCount == 0
        }?.invoke(data) as? List<*>
        list?.size ?: 0
    }.getOrDefault(0)

    private fun relatedVideoMetaCount(data: Any?): Int = runCatching {
        val meta = data?.javaClass?.methods?.firstOrNull {
            it.name == "b" && it.parameterCount == 0
        }?.invoke(data) ?: return@runCatching 0
        (meta.javaClass.methods.firstOrNull {
            it.name == "getVideoNum" && it.parameterCount == 0
        }?.invoke(meta) as? Number)?.toInt() ?: 0
    }.getOrDefault(0)

    private fun fixRelatedVideoMetaCount(data: Any?): Boolean = runCatching {
        val size = relatedVideoDataSize(data)
        if (size <= 0 || relatedVideoMetaCount(data) > 0) return@runCatching false
        val meta = data?.javaClass?.methods?.firstOrNull {
            it.name == "b" && it.parameterCount == 0
        }?.invoke(data) ?: return@runCatching false
        val setter = meta.javaClass.methods.firstOrNull {
            it.name == "setVideoNum" &&
                it.parameterTypes.contentEquals(arrayOf(Int::class.javaPrimitiveType))
        } ?: return@runCatching false
        setter.invoke(meta, size)
        Log.trace { "StoryAutoNext: fix related cached meta count 0->$size" }
        true
    }.getOrDefault(false)

    private fun Any.relatedSpaceType(): Int = runCatching {
        javaClass.declaredFields.firstOrNull { it.name == "y" || it.name == "f209127y" }
            ?.also { it.isAccessible = true }
            ?.getInt(this) ?: -1
    }.getOrDefault(-1)

    private fun Any.relatedVideoDataField(): java.lang.reflect.Field? = runCatching {
        javaClass.declaredFields.firstOrNull {
            it.type.name == "com.bilibili.video.story.helper.y"
        }?.also { it.isAccessible = true }
    }.getOrNull()

    private fun Any.spaceDataSource(): Any? = runCatching {
        if (javaClass.name != HOST_SPACE) return@runCatching null
        javaClass.declaredFields.firstOrNull {
            it.type.name == "com.bilibili.video.story.space.j"
        }?.also { it.isAccessible = true }?.get(this)
    }.getOrNull()

    private fun Any.spacePageTotal(): Int = runCatching {
        (javaClass.methods.firstOrNull { it.name == "getTotal" && it.parameterCount == 0 }
            ?.invoke(this) as? Number)?.toInt() ?: 0
    }.getOrDefault(0)

    private fun Any.captureSpacePageSnapshotIfNeeded(source: String) {
        captureSpaceSnapshotAnchor()
        if (!ownsSpaceSnapshot() || relatedSpaceType() == 4) return
        val dataSource = spaceDataSource() ?: return
        val page = runCatching {
            dataSource.javaClass.methods.firstOrNull { it.name == "f" && it.parameterCount == 0 }
                ?.invoke(dataSource)
        }.getOrNull()
        val meta = runCatching {
            dataSource.javaClass.methods.firstOrNull { it.name == "e" && it.parameterCount == 0 }
                ?.invoke(dataSource)
        }.getOrNull()
        if (page != null && page.spacePageTotal() > 0) {
            spacePageSnapshot = page
            spaceMetaSnapshot = meta
            Log.trace { "StoryAutoNext: snapshot space page total=${page.spacePageTotal()} source=$source" }
        }
    }

    private fun Any.restoreSpacePageSnapshotIfNeeded(): Boolean = runCatching {
        if (!ownsSpaceSnapshot() || relatedSpaceType() == 4) return@runCatching false
        val snapshot = spacePageSnapshot ?: return@runCatching false
        val snapshotTotal = snapshot.spacePageTotal()
        if (snapshotTotal <= 0) return@runCatching false
        val dataSource = spaceDataSource() ?: return@runCatching false
        val currentPage = dataSource.javaClass.methods.firstOrNull {
            it.name == "f" && it.parameterCount == 0
        }?.invoke(dataSource)
        if (currentPage != null && currentPage.spacePageTotal() > 0) {
            spacePageSnapshot = currentPage
            spaceMetaSnapshot = dataSource.javaClass.methods.firstOrNull {
                it.name == "e" && it.parameterCount == 0
            }?.invoke(dataSource)
            return@runCatching false
        }
        dataSource.javaClass.methods.firstOrNull {
            it.name == "k" && it.parameterCount == 1
        }?.invoke(dataSource, snapshot)
        dataSource.javaClass.methods.firstOrNull {
            it.name == "j" && it.parameterCount == 1
        }?.invoke(dataSource, spaceMetaSnapshot)
        Log.trace { "StoryAutoNext: restore space page total=$snapshotTotal" }
        true
    }.getOrElse {
        Log.e(it)
        false
    }

    private fun Any.captureRelatedVideoDataSnapshotIfNeeded() {
        captureSpaceSnapshotAnchor()
        if (!ownsSpaceSnapshot() || relatedSpaceType() != 4) return
        val data = relatedVideoDataField()?.get(this) ?: return
        if (relatedVideoDataSize(data) > 0) {
            relatedVideoDataSnapshot = data
            Log.trace { "StoryAutoNext: snapshot related data size=${relatedVideoDataSize(data)}" }
        }
    }

    private fun Any.restoreRelatedVideoDataSnapshotIfNeeded(rebind: Boolean): Boolean = runCatching {
        if (!ownsSpaceSnapshot() || relatedSpaceType() != 4) return@runCatching false
        val snapshot = relatedVideoDataSnapshot ?: return@runCatching false
        val snapshotSize = relatedVideoDataSize(snapshot)
        if (snapshotSize <= 0) return@runCatching false
        val field = relatedVideoDataField() ?: return@runCatching false
        val current = field.get(this)
        if (relatedVideoDataSize(current) > 0) {
            fixRelatedVideoMetaCount(current)
            relatedVideoDataSnapshot = current
            restoreRelatedVideoModelCache(current)
            if (rebind) {
                Log.trace { "StoryAutoNext: keep existing related data size=${relatedVideoDataSize(current)}" }
                return@runCatching true
            }
            return@runCatching false
        }
        field.set(this, snapshot)
        fixRelatedVideoMetaCount(snapshot)
        restoreRelatedVideoModelCache(snapshot)
        Log.trace { "StoryAutoNext: restore related data source size=$snapshotSize rebind=$rebind" }
        true
    }.getOrElse {
        Log.e(it)
        false
    }

    private fun Any.restoreRelatedVideoModelCache(data: Any) {
        val aid = runCatching {
            (data.javaClass.methods.firstOrNull { it.name == "a" && it.parameterCount == 0 }
                ?.invoke(data) as? Number)?.toLong()
        }.getOrNull() ?: return
        val viewModel = runCatching {
            javaClass.declaredMethods.firstOrNull { it.name == "xq" && it.parameterCount == 0 }
                ?.also { it.isAccessible = true }
                ?.invoke(this)
        }.getOrNull() ?: return
        runCatching {
            val cache = viewModel.javaClass.declaredFields.firstOrNull { field ->
                Map::class.java.isAssignableFrom(field.type)
            }?.also { it.isAccessible = true }?.get(viewModel) as? MutableMap<Any?, Any?>
            cache?.put(aid, data)
        }.onFailure { Log.e(it) }
    }

    private fun Any.callOfficialStoryLoadMore(
        index: Int,
        force: Boolean,
        prefetch: Boolean = false,
    ): Boolean = runCatching {
        if (!force) {
            val count = invokeIntGetter("N1") ?: return@runCatching false
            if (prefetch) {
                if (count <= 0 || index < count - 3) return@runCatching false
            } else if (index + 1 < count) {
                Log.trace { "StoryAutoNext: skip loadMore index=$index count=$count (next slot exists)" }
                return@runCatching false
            }
        }
        var host = resolveStoryHostFromPlayer() ?: return@runCatching false
        val now = System.currentTimeMillis()
        if (!force && now - lastLoadMoreAtMs < LOAD_MORE_COOLDOWN_MS) return@runCatching false
        backgroundLoadActive = true
        try {
            if (host.javaClass.name == "com.bilibili.video.story.StoryVideoFragment") {
                return@runCatching host.callVideoFeedLoadMore(this, index, force)
            }
            if (host.javaClass.name == "com.bilibili.video.story.space.StorySpaceFragment") {
                if (force) {
                    host.forceStorySpaceHasMore()
                }
                if (host.callLoaderDirectly(this, force)) {
                    lastLoadMoreAtMs = now
                    return@runCatching true
                }
                if (host.callStorySpaceLoadMoreDirect()) {
                    lastLoadMoreAtMs = now
                    return@runCatching true
                }
                return@runCatching false
            }
            val videoFragment = collectReachableObjects(this, 6).firstOrNull {
                it.javaClass.name == "com.bilibili.video.story.StoryVideoFragment"
            }
            if (videoFragment != null) {
                activeStoryHost = videoFragment
                host = videoFragment
                return@runCatching host.callVideoFeedLoadMore(this, index, force)
            }
            false
        } finally {
            mainHandler.postDelayed({ backgroundLoadActive = false }, 3_000L)
        }
    }.getOrElse {
        Log.e(it)
        false
    }

    /**
     * For StoryVideoFragment: directly call StoryVideoLoader.i() with our cached
     * context, bypassing xq()'s getContext()==null check that blocks background loads.
     * Creates a w0 proxy callback that directly calls h1() on the player.
     */
    private fun Any.callVideoFeedLoadMore(player: Any, index: Int, force: Boolean): Boolean {
        val ctx = runCatching {
            javaClass.getMethod("getContext").invoke(this) as? Context
        }.getOrNull() ?: cachedAppContext ?: return false

        val loaderField = javaClass.declaredFields.firstOrNull {
            it.type.name.contains("StoryVideoLoader")
        } ?: return false
        loaderField.isAccessible = true
        val loader = loaderField.get(this) ?: return false

        if (force) {
            runCatching {
                loader.javaClass.getMethod("k", Boolean::class.javaPrimitiveType).invoke(loader, false)
            }
        }

        val a0Field = javaClass.declaredFields.firstOrNull {
            it.type.name == "com.bilibili.video.story.player.a0"
        }
        a0Field?.isAccessible = true
        val a0Var = a0Field?.get(this) ?: return false

        val dMethod = player.javaClass.methods.firstOrNull {
            it.name == "D" && it.parameterCount == 0 && it.returnType == Int::class.javaPrimitiveType
        }
        val dValue = runCatching { dMethod?.invoke(player) as? Int }.getOrNull() ?: 0

        val currentDetail = runCatching {
            player.javaClass.methods.firstOrNull { it.name == "F1" && it.parameterCount == 0 }
                ?.invoke(player)
        }.getOrNull()
        val aid = runCatching {
            currentDetail?.javaClass?.getMethod("getAid")?.invoke(currentDetail)?.toString()
        }.getOrNull() ?: "0"
        val cid = runCatching {
            currentDetail?.javaClass?.getMethod("getCid")?.invoke(currentDetail)?.toString()
        }.getOrNull() ?: "0"

        val w0Class = runCatching {
            Class.forName("com.bilibili.video.story.w0", false, mClassLoader)
        }.getOrNull() ?: return false

        val w0Proxy = java.lang.reflect.Proxy.newProxyInstance(
            mClassLoader,
            arrayOf(w0Class),
        ) { _, method, args ->
            when (method.name) {
                "w1" -> {
                    val items = args?.firstOrNull() as? List<*>
                    if (items != null && items.isNotEmpty()) {
                        mainHandler.post {
                            runCatching {
                                val fieldI = player.javaClass.declaredFields.firstOrNull {
                                    it.name == "I" && it.type == Boolean::class.javaPrimitiveType
                                }
                                fieldI?.isAccessible = true
                                val wasI = fieldI?.getBoolean(player) ?: true
                                if (!wasI) fieldI?.setBoolean(player, true)
                                val h1 = player.javaClass.methods.firstOrNull {
                                    it.name == "h1" && it.parameterTypes.size == 1 &&
                                        List::class.java.isAssignableFrom(it.parameterTypes[0])
                                }
                                backgroundAppendH1InProgress = true
                                try {
                                    h1?.invoke(player, items)
                                } finally {
                                    backgroundAppendH1InProgress = false
                                    if (!wasI) fieldI?.setBoolean(player, wasI)
                                }
                                val deferred = player.clearDeferredFeedQueue()
                                if (deferred > 0) {
                                    Log.trace { "StoryAutoNext: cleared deferred queue after bg h1 size=$deferred" }
                                }
                                player.refreshResumeFeedSnapshotAfterBackgroundAppend("bg-h1")
                                Log.trace { "StoryAutoNext: video feed added ${items.size} items, new count=${player.invokeIntGetter("N1")}" }
                                backgroundLoadActive = false
                            }.onFailure { Log.e(it) }
                        }
                    }
                    Unit
                }
                "v1" -> Unit
                "onError" -> Unit
                else -> Unit
            }
        }

        val iMethod = loader.javaClass.declaredMethods.firstOrNull {
            it.name == "i" && it.parameterTypes.size == 16
        } ?: return false
        iMethod.isAccessible = true

        return runCatching {
            iMethod.invoke(
                loader, ctx, a0Var, null, dValue,
                aid, cid, "", 0L,
                false, false, false, 0, 0L, "", 0L, w0Proxy,
            )
            Log.trace { "StoryAutoNext: called StoryVideoLoader.i() directly for recommendation feed" }
            true
        }.getOrElse {
            Log.e(it)
            false
        }
    }

    /**
     * Directly call j.g() on the loader with application context,
     * bypassing Fragment.getContext() which may return null in background.
     * The aProxy returns FRESH player data each time so the pagination cursor advances.
     * The bProxy updates the loader's page state after receiving response data.
     */
    private fun Any.callLoaderDirectly(player: Any, isRefresh: Boolean): Boolean {
        if (javaClass.name != "com.bilibili.video.story.space.StorySpaceFragment") return false
        val loaderField = javaClass.declaredFields.firstOrNull {
            it.type.name == "com.bilibili.video.story.space.j"
        } ?: return false
        loaderField.isAccessible = true
        val loader = loaderField.get(this) ?: return false
        val ctx = runCatching {
            javaClass.getMethod("getContext").invoke(this) as? Context
        }.getOrNull() ?: cachedAppContext ?: return false
        val initialCount = player.invokeIntGetter("N1") ?: return false
        if (initialCount <= 0) return false
        val v1Method = player.javaClass.methods.firstOrNull {
            it.name == "V1" && it.parameterTypes.contentEquals(arrayOf(Int::class.javaPrimitiveType))
        } ?: return false
        val fragment = this
        val ownerFallback = runCatching {
            javaClass.declaredMethods.firstOrNull { it.name == "vq" && it.parameterCount == 0 }
                ?.also { it.isAccessible = true }?.invoke(this)
        }.getOrNull()
        val loaderAClass = runCatching {
            Class.forName("com.bilibili.video.story.space.j\$a", false, mClassLoader)
        }.getOrNull() ?: return false
        val loaderBClass = runCatching {
            Class.forName("com.bilibili.video.story.space.j\$b", false, mClassLoader)
        }.getOrNull() ?: return false
        val aProxy = java.lang.reflect.Proxy.newProxyInstance(
            mClassLoader,
            arrayOf(loaderAClass),
        ) { _, method, args ->
            when (method.name) {
                "a" -> player.invokeIntGetter("N1") ?: 0
                "b" -> {
                    val idx = args?.firstOrNull() as? Int ?: -1
                    val currentCount = player.invokeIntGetter("N1") ?: 0
                    if (idx >= 0) {
                        runCatching { v1Method.invoke(player, idx) }.getOrNull()
                    } else {
                        runCatching { v1Method.invoke(player, (currentCount - 1).coerceAtLeast(0)) }.getOrNull()
                    }
                }
                "getOwner" -> {
                    val currentCount = player.invokeIntGetter("N1") ?: 0
                    val lastItem = runCatching { v1Method.invoke(player, (currentCount - 1).coerceAtLeast(0)) }.getOrNull()
                    runCatching { lastItem?.javaClass?.getMethod("getOwner")?.invoke(lastItem) }.getOrNull()
                        ?: ownerFallback
                }
                else -> null
            }
        }
        val loaderKMethod = loader.javaClass.methods.firstOrNull { it.name == "k" && it.parameterCount == 1 }
        val loaderJMethod = loader.javaClass.methods.firstOrNull { it.name == "j" && it.parameterCount == 1 }
        val bProxy = java.lang.reflect.Proxy.newProxyInstance(
            mClassLoader,
            arrayOf(loaderBClass),
        ) { _, method, args ->
            when (method.name) {
                "a" -> {
                    val data = args?.firstOrNull() ?: return@newProxyInstance Unit
                    val page = runCatching { data.javaClass.getMethod("getPage").invoke(data) }.getOrNull()
                    if (page != null) {
                        runCatching { loaderKMethod?.invoke(loader, page) }
                    }
                    val meta = runCatching { data.javaClass.getMethod("getMeta").invoke(data) }.getOrNull()
                    if (meta != null) {
                        runCatching { loaderJMethod?.invoke(loader, meta) }
                    }
                    val items = runCatching {
                        data.javaClass.getMethod("getItems").invoke(data) as? List<*>
                    }.getOrNull()
                    if (items != null && items.isNotEmpty()) {
                        mainHandler.post {
                            runCatching {
                                val fieldI = player.javaClass.declaredFields.firstOrNull {
                                    it.name == "I" && it.type == Boolean::class.javaPrimitiveType
                                }
                                fieldI?.isAccessible = true
                                val wasI = fieldI?.getBoolean(player) ?: true
                                if (!wasI) fieldI?.setBoolean(player, true)
                                val h1 = player.javaClass.methods.firstOrNull {
                                    it.name == "h1" && it.parameterTypes.size == 1 &&
                                        List::class.java.isAssignableFrom(it.parameterTypes[0])
                                }
                                h1?.invoke(player, items)
                                if (!wasI) fieldI?.setBoolean(player, wasI)
                                val deferred = player.clearDeferredFeedQueue()
                                if (deferred > 0) {
                                    Log.trace { "StoryAutoNext: cleared deferred queue after loader h1 size=$deferred" }
                                }
                                player.refreshResumeFeedSnapshotAfterBackgroundAppend("loader-h1")
                                Log.trace { "StoryAutoNext: loader direct added ${items.size} items, new count=${player.invokeIntGetter("N1")}" }
                            }.onFailure { Log.e(it) }
                        }
                    }
                    Unit
                }
                "onError" -> {
                    Log.trace { "StoryAutoNext: loader direct onError" }
                    Unit
                }
                else -> Unit
            }
        }
        val gMethod = loader.javaClass.declaredMethods.firstOrNull {
            it.name == "g" && it.parameterTypes.size == 8
        } ?: return false
        val maskField = runCatching {
            val playerField = javaClass.declaredFields.firstOrNull {
                it.type.name == "com.bilibili.video.story.player.StoryPagerPlayer"
            }
            playerField?.isAccessible = true
            val pagerPlayer = playerField?.get(this) ?: player
            pagerPlayer.javaClass.methods.firstOrNull {
                it.name == "D" && it.parameterCount == 0 && it.returnType == Int::class.javaPrimitiveType
            }?.invoke(pagerPlayer) as? Int
        }.getOrNull() ?: 0
        return runCatching {
            gMethod.isAccessible = true
            gMethod.invoke(loader, ctx, maskField, isRefresh, true, null, false, aProxy, bProxy)
            Log.trace { "StoryAutoNext: called loader.g() directly, refresh=$isRefresh" }
            true
        }.getOrElse {
            Log.e(it)
            false
        }
    }

    private fun Any.invokeIntGetter(vararg names: String): Int? {
        names.forEach { name ->
            val method = javaClass.cachedStoryMethod(name) ?: return@forEach
            val value = runCatching { method.invoke(this) as? Number }.getOrNull()
            if (value != null) return value.toInt()
        }
        return null
    }

    private fun Any.invokeLongGetter(vararg names: String): Long? {
        names.forEach { name ->
            val method = javaClass.cachedStoryMethod(name) ?: return@forEach
            val value = runCatching { method.invoke(this) as? Number }.getOrNull()
            if (value != null) return value.toLong()
        }
        return null
    }

    private fun Any.callOfficialStoryNext(index: Int): Boolean = runCatching {
        forcePlayAtIndex(index)
        true
    }.getOrElse {
        Log.e(it)
        false
    }

    /**
     * Advance to [index]. Always runs official F2/D2 first so D1 + adapter metadata stay aligned
     * (StoryPagerPlayer.F1 = adapter.Z0(D1)). Background still needs StoryPlayer.h2 after F2
     * because ViewPager2 won't bind/play while inactive — but naked h2 alone caused "video switched,
     * no official swipe, metadata stuck on previous" (engine ahead of D1).
     */
    private fun Any.forcePlayAtIndex(index: Int) {
        if (!isInBackground) {
            Log.trace { "StoryAutoNext: foreground advance via official F2 index=$index (no naked h2)" }
            syncOfficialPagerMetadata(index, smooth = true)
            return
        }
        val targetId = playingStoryKey ?: storyIdentityAt(index)
        syncBackgroundPagerStep(index, targetId)
        scheduleBackgroundEnginePlayFallback(index, targetId)
    }

    private fun Any.scheduleBackgroundEnginePlayFallback(index: Int, targetId: String?) {
        val player = this
        mainHandler.postDelayed({
            runCatching {
                if (!isInBackground || !activityPaused) return@runCatching
                val d1 = player.invokeIntGetter("D1", "getIndex") ?: -1
                if (d1 != index) return@runCatching
                val engineId = player.captureEnginePlayingIdentity() ?: playingStoryKey ?: activeStoryKey
                if (targetId != null && engineId != null && identitiesMatch(engineId, targetId)) {
                    Log.trace { "StoryAutoNext: skip fallback h2 index=$index id=$targetId engine=$engineId" }
                    return@runCatching
                }
                player.forceEnginePlayAtIndex(index)
            }.onFailure { Log.e(it) }
        }, 180L)
    }

    /** Background-only engine switch fallback after official F2; avoid calling on the normal path. */
    private fun Any.forceEnginePlayAtIndex(index: Int) {
        if (!isInBackground) return
        runCatching {
            val storyPlayerField = javaClass.declaredFields.firstOrNull {
                it.type.name == "com.bilibili.video.story.player.StoryPlayer"
            } ?: return
            storyPlayerField.isAccessible = true
            val storyPlayer = storyPlayerField.get(this) ?: return

            val playHandlerField = storyPlayer.javaClass.declaredFields.firstOrNull {
                it.type.name.contains("StoryVideoPlayHandler")
            }
            playHandlerField?.isAccessible = true
            val playHandler = playHandlerField?.get(storyPlayer)

            val i2Method = storyPlayer.javaClass.declaredMethods.firstOrNull {
                it.name == "i2" &&
                    it.parameterTypes.contentEquals(arrayOf(Int::class.javaPrimitiveType))
            }
            i2Method?.isAccessible = true
            i2Method?.invoke(storyPlayer, index)

            if (playHandler != null) {
                val resetMethod = playHandler.javaClass.declaredMethods.firstOrNull {
                    it.name == "Y" && it.parameterCount == 0
                }
                resetMethod?.isAccessible = true
                resetMethod?.invoke(playHandler)
            }

            val h2Method = storyPlayer.javaClass.declaredMethods.firstOrNull {
                it.name == "h2" &&
                    it.parameterTypes.size == 4 &&
                    it.parameterTypes[0] == Int::class.javaPrimitiveType
            }
            if (h2Method != null) {
                h2Method.isAccessible = true
                h2Method.invoke(storyPlayer, index, true, false, true)
                Log.trace { "StoryAutoNext: forced StoryPlayer.h2($index) after PlayHandler reset" }
            }
        }.onFailure { Log.e(it) }
    }

    /**
     * Tail loadMore may need a temporary NEXT play mode (official StorySpaceFragment.lq).
     * S2(1,false) sets StoryPlayer.f208517a1 and hides auto-scroll menu rows until cleared.
     */
    private fun Any.callOfficialStoryPlayModeNextIfNeeded(): Boolean {
        if (officialPlayModeTemporarilyForced || isOfficialForcePlayModeActive()) return false
        return callOfficialStoryPlayModeNext()
    }

    private fun Any.callOfficialStoryPlayModeNext(): Boolean = runCatching {
        val method = javaClass.methods.firstOrNull {
            it.name == "S2" &&
                it.parameterTypes.contentEquals(arrayOf(Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType))
        } ?: return@runCatching false
        method.isAccessible = true
        method.invoke(this, 1, false)
        officialPlayModeTemporarilyForced = true
        Log.trace { "StoryAutoNext: switched official play mode to next (temporary)" }
        true
    }.getOrElse {
        Log.e(it)
        false
    }

    /** StorySpaceFragment.br() — drop temporary override so menu auto-scroll row returns. */
    private fun Any.callOfficialStoryPlayModeClear(): Boolean = runCatching {
        val method = javaClass.methods.firstOrNull {
            it.name == "S2" &&
                it.parameterTypes.contentEquals(arrayOf(Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType))
        } ?: return@runCatching false
        method.isAccessible = true
        method.invoke(this, -1, false)
        officialPlayModeTemporarilyForced = false
        Log.trace { "StoryAutoNext: cleared temporary official play mode override" }
        true
    }.getOrElse {
        Log.e(it)
        false
    }

    private fun Any.isOfficialForcePlayModeActive(): Boolean = runCatching {
        javaClass.methods.firstOrNull { it.name == "g2" && it.parameterCount == 0 }
            ?.invoke(this) as? Boolean
            ?: innerStoryPlayer()?.javaClass?.methods
                ?.firstOrNull { it.name == "P1" && it.parameterCount == 0 }
                ?.invoke(innerStoryPlayer()) as? Boolean
            ?: false
    }.getOrDefault(false)

    private fun Any.readOfficialPlayMode(): Int = runCatching {
        javaClass.methods.firstOrNull {
            it.name == "n" &&
                it.parameterTypes.contentEquals(arrayOf(Int::class.javaPrimitiveType))
        }?.invoke(this, 0) as? Int ?: 0
    }.getOrDefault(0)

    private fun Any.innerStoryPlayer(): Any? = runCatching {
        javaClass.declaredFields.firstOrNull {
            it.type.name == "com.bilibili.video.story.player.StoryPlayer"
        }?.apply { isAccessible = true }?.get(this)
    }.getOrNull()

    /** After bg handoff: restore persisted play mode + looping so fg auto-scroll works again. */
    private fun Any.restoreOfficialStoryPlayModeAfterBackground() {
        val hadTempOverride = officialPlayModeTemporarilyForced || isOfficialForcePlayModeActive()
        if (hadTempOverride) {
            callOfficialStoryPlayModeClear()
        }
        restoreOfficialLoopObserver()
        syncLoopingFromOfficialPlayMode()
        if (hadTempOverride) {
            Log.trace {
                "StoryAutoNext: restored official play mode=${readOfficialPlayMode()} " +
                    "autoScroll=${readOfficialPlayMode() == 1}"
            }
        }
    }

    /** Restore the official foreground end-of-play path: Z0 -> o() -> j1() -> D2(next). */
    private fun Any.restoreOfficialForegroundChainAfterBackground(reason: String) {
        if (!shouldManageBackgroundLoopMode()) return
        isInBackground = false
        backgroundSessionHost = null
        stopEndPolling()
        stopOfficialBackgroundPlayIfRunning()
        restoreOfficialStoryPlayModeAfterBackground()
        scheduleForegroundMetadataHeal(reason)
    }

    /**
     * Official StoryPagerPlayer.o()/j1() refuses auto-scroll while StoryPlayer.O1() says the
     * BackgroundPlayService is still running. Stop only that running state, not the user's setting.
     */
    private fun Any.stopOfficialBackgroundPlayIfRunning() {
        runCatching {
            val storyPlayer = innerStoryPlayer() ?: return@runCatching
            val service = storyPlayer.javaClass.declaredFields.asSequence()
                .mapNotNull { field ->
                    runCatching {
                        field.isAccessible = true
                        val client = field.get(storyPlayer) ?: return@mapNotNull null
                        val getService = client.javaClass.methods.firstOrNull {
                            it.name == "getService" && it.parameterCount == 0
                        } ?: return@mapNotNull null
                        getService.invoke(client)
                    }.getOrNull()
                }
                .firstOrNull {
                    it?.javaClass?.name == "com.bilibili.playerbizcommon.features.background.BackgroundPlayService"
                } ?: return@runCatching
            val isRunning = service.javaClass.methods.firstOrNull {
                it.name == "isBackgroundRunning" && it.parameterCount == 0
            }?.invoke(service) as? Boolean ?: false
            if (!isRunning) return@runCatching
            service.javaClass.methods.firstOrNull {
                it.name == "stopMusicService\$playerbizcommon_apinkRelease" && it.parameterCount == 0
            }?.apply { isAccessible = true }?.invoke(service)
            Log.trace { "StoryAutoNext: stopped official background play running state on foreground" }
        }.onFailure { Log.e(it) }
    }

    /** Official i3()/container-created path registers Z0; re-add it after bg h2/x2 handoff. */
    private fun Any.restoreOfficialLoopObserver() {
        runCatching {
            val observer = javaClass.declaredFields.firstOrNull { it.name == "Z0" }
                ?.apply { isAccessible = true }
                ?.get(this) ?: return@runCatching
            val method = javaClass.methods.firstOrNull { m ->
                m.name == "addPlayerLoopObserver" &&
                    m.parameterCount == 1 &&
                    m.parameterTypes[0].isInstance(observer)
            } ?: return@runCatching
            method.isAccessible = true
            method.invoke(this, observer)
            Log.trace { "StoryAutoNext: restored official loop observer after bg handoff" }
        }.onFailure { Log.e(it) }
    }

    private fun Any.syncLoopingFromOfficialPlayMode() {
        val mode = readOfficialPlayMode()
        val looping = mode != 2
        if (looping) {
            forceLoopingOnPlayer(this)
        } else {
            forceLoopingOffPlayer(this)
        }
        invokeRootSetLooping(this, loop = looping)
        Log.trace { "StoryAutoNext: official foreground loop mode mode=$mode looping=$looping" }
    }


    private fun Any.callStorySpaceLoadMoreDirect(): Boolean {
        if (javaClass.name != "com.bilibili.video.story.space.StorySpaceFragment") return false
        val method = javaClass.declaredMethods.firstOrNull {
            it.name == "Cq" &&
                it.parameterTypes.size == 7 &&
                it.parameterTypes[0] == Boolean::class.javaPrimitiveType &&
                it.parameterTypes[1] == Boolean::class.javaPrimitiveType &&
                it.parameterTypes[2] == Boolean::class.javaPrimitiveType &&
                it.parameterTypes[3] == Boolean::class.javaPrimitiveType
        } ?: return false
        return runCatching {
            forceStorySpaceHasMore()
            method.isAccessible = true
            method.invoke(this, false, true, false, true, null, null, null)
            Log.trace { "StoryAutoNext: requested direct StorySpaceFragment.Cq loadMore" }
            true
        }.getOrElse {
            Log.e(it)
            false
        }
    }

    private fun Any.forceStorySpaceHasMore() {
        if (javaClass.name != "com.bilibili.video.story.space.StorySpaceFragment") return
        runCatching {
            val loader = javaClass.declaredFields.firstOrNull {
                it.type.name == "com.bilibili.video.story.space.j"
            } ?: return
            loader.isAccessible = true
            val loaderInstance = loader.get(this) ?: return
            loaderInstance.javaClass.methods.firstOrNull { it.name == "i" && it.parameterCount == 0 }
                ?.invoke(loaderInstance)
        }.onFailure { Log.e(it) }
    }

    private fun Any.findStoryHost(): Any? {
        val candidates = collectReachableObjects(this, 6).filter { it.isStoryHost() }
        val preferred = candidates.firstOrNull {
            it.javaClass.name == "com.bilibili.video.story.StoryVideoFragment"
        } ?: candidates.firstOrNull()
        if (preferred != null) activeStoryHost = preferred
        return preferred
    }

    private fun Any.isStoryHost(): Boolean =
        javaClass.name == HOST_MAIN || javaClass.name == HOST_SPACE

    private fun Any.storyIdentity(): String {
        // PlayableParams can expose only a cid. Cache absent optional getters as well.
        val getters = identityGetters.getOrPut(javaClass) {
            IdentityGetters(javaClass.cachedStoryMethod("getBvid") ?: javaClass.cachedStoryMethod("getBvId"),
                javaClass.cachedStoryMethod("getCid"))
        }
        val bvid = runCatching { getters.bvid?.invoke(this) as? String }.getOrNull()
        val cid = runCatching { getters.cid?.invoke(this) as? Number }.getOrNull()?.toLong()
        return "${bvid ?: "unknown"}/${cid ?: 0L}"
    }
}
