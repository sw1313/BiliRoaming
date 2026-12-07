package me.custom.biliextras.hook

import android.net.Uri
import android.os.Handler
import android.os.SystemClock
import android.view.ViewGroup
import me.custom.biliextras.utils.Log
import me.custom.biliextras.utils.hookMethod
import java.lang.ref.WeakReference
import java.util.WeakHashMap
import java.util.concurrent.Executors

/** Filters the native live-room feed, including pages loaded before a rule was added. */
internal class LiveRoomBlockFeed(classLoader: ClassLoader, private val main: Handler) {
    private val service = classLoader.loadClass("com.bilibili.bililive.room.biz.global.feed.LiveGlobalFeedServiceImpl")
    private val frame = classLoader.loadClass("com.bilibili.bililive.room.ui.roommanager.LiveRoomUIFrameManager")
    private val pagerType = frame.getDeclaredMethod("o0").returnType
    private val feedInfo = classLoader.loadClass("com.bilibili.bililive.videoliveplayer.net.beans.room.LiveRoomFeedInfo")
    private val row = classLoader.loadClass("com.bilibili.bililive.videoliveplayer.net.beans.room.LiveRoomFeedData")
    private val roomField = row.getField("roomId")
    private val nameField = row.getField("upName")
    private val linkField = row.getField("link")
    private val recommendationFields = listOf(feedInfo.getField("list"), feedInfo.getField("initializedList"))
    private val itemAt = service.getMethod("A3", Int::class.javaPrimitiveType)
    private val itemId = itemAt.returnType.getMethod("B")
    private val size = service.getMethod("Hb")
    private val currentItem = service.getMethod("getCurrentItem")
    private val currentPosition = service.getMethod("getCurrentPosition")
    private val pagerPosition = pagerType.getMethod("getCurrentPosition")
    private val updatePagerPosition = pagerType.getMethod("n", Int::class.javaPrimitiveType)
    private val settlePager = pagerType.getDeclaredMethod("f", Int::class.javaPrimitiveType)
    private val nativeNext = pagerType.getMethod("j", Int::class.javaPrimitiveType)
    private val serviceByPager = WeakHashMap<ViewGroup, WeakReference<Any>>()
    private val uncheckedSelections = WeakHashMap<Any, FeedSelection>()
    private val metadataRequests = Executors.newFixedThreadPool(2)
    private val metadata = LinkedHashMap<Long, CacheEntry>()
    private val anchorNames = LinkedHashMap<Long, String>()
    private val feedAreas = LinkedHashMap<Long, Long>()

    fun install() {
        val getService = frame.getDeclaredMethod("b0").apply { isAccessible = true }
        frame.hookMethod("o0") { chain ->
            val pager = chain.proceed() as? ViewGroup
            if (pager != null && serviceByPager[pager]?.get() == null) {
                runCatching {
                    val owner = getService.invoke(chain.thisObject)
                    if (service.isInstance(owner)) serviceByPager[pager] = WeakReference(owner!!)
                }.onFailure { Log.e(it) }
            }
            pager
        }
        service.hookMethod("onDestroy") { chain ->
            uncheckedSelections.remove(chain.thisObject)
            chain.proceed()
        }

        val applyFeed = service.getDeclaredMethod("ye", feedInfo, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
        applyFeed.hookMethod { chain ->
            val info = chain.args[0] ?: return@hookMethod chain.proceed()
            val owner = chain.thisObject ?: return@hookMethod chain.proceed()
            val original = recommendationFields.map { it.get(info) as? List<*> }
            val rows = original.flatMap { it.orEmpty().filterNotNull() }
            val rules = LiveRoomBlockRules.all()
            val hasAreaRule = rules.any { it.kind == LiveBlockKind.AREA }
            rows.forEach { item ->
                val id = roomField.getLong(item)
                val name = nameField.get(item) as? String
                if (!name.isNullOrBlank()) {
                    anchorNames[id] = name
                    if (anchorNames.size > 256) anchorNames.remove(anchorNames.keys.first())
                }
                if (hasAreaRule) {
                    val link = linkField.get(item) as? String
                    val area = link?.let(Uri::parse)?.takeIf { it.isHierarchical }
                        ?.getQueryParameter("area_id")?.toLongOrNull()
                    if (area != null && area > 0) {
                        feedAreas[id] = area
                        if (feedAreas.size > 256) feedAreas.remove(feedAreas.keys.first())
                    }
                }
            }
            if (rules.isEmpty()) return@hookMethod chain.proceed()

            val current = itemId.invoke(currentItem.invoke(owner)) as Long
            val missing = if (rules.any { it.needsMetadata }) {
                rows.map { roomField.getLong(it) }.distinct().filter {
                    it > 0 && it != current && !isCached(it) && needsMetadata(it, rules) && !isBlocked(it, rules)
                }
            } else {
                emptyList()
            }
            val result = try {
                var removed = 0
                recommendationFields.forEachIndexed { index, field ->
                    val list = original[index] ?: return@forEachIndexed
                    val retained = list.filterNot { item ->
                        item != null && roomField.getLong(item).let { it != current && isBlocked(it, rules) }
                    }
                    removed += list.size - retained.size
                    if (retained.size != list.size) field.set(info, retained)
                }
                if (removed > 0) Log.trace { "LiveRoomBlockFeed: removed $removed recommended rooms" }
                chain.proceed()
            } finally {
                recommendationFields.forEachIndexed { index, field -> field.set(info, original[index]) }
            }
            if (missing.isNotEmpty()) {
                Log.trace { "LiveRoomBlockFeed: applied native recommendations; resolving ${missing.size} rooms in background" }
                val ownerRef = WeakReference(owner)
                metadataRequests.execute {
                    resolve(missing)
                    main.post { ownerRef.get()?.let(::checkResolvedSelection) }
                }
            }
            result
        }

        settlePager.hookMethod { chain ->
            if (chain.args[0] != 0) return@hookMethod chain.proceed()
            val rules = LiveRoomBlockRules.all()
            if (rules.isNotEmpty() && skipBlockedSelection(chain.thisObject as ViewGroup, rules)) null
            else chain.proceed()
        }
    }

    fun name(roomId: Long): String =
        anchorNames[roomId] ?: cached(roomId)?.anchorName.orEmpty()

    fun remember(room: LiveRoomIdentity) {
        if (room.uid <= 0 || room.areaId <= 0) return
        val previous = cached(room.roomId)
        remember(room.roomId, room.copy(shortId = previous?.shortId ?: room.shortId))
    }

    fun resolveExisting(pager: ViewGroup, rule: LiveBlockRule, onReady: () -> Unit) {
        val owner = serviceByPager[pager]?.get()
        val missing = if (owner != null && rule.needsMetadata) {
            (0 until (size.invoke(owner) as Int)).map { getRoomAt(owner, it) }
                .distinct().filter { it > 0 && !isCached(it) }
        } else {
            emptyList()
        }
        if (missing.isEmpty()) {
            onReady()
            return
        }
        var delivered = false
        val done = Runnable {
            if (!delivered) {
                delivered = true
                onReady()
            }
        }
        main.postDelayed(done, LOOKUP_BUDGET_MS)
        metadataRequests.execute {
            resolve(missing)
            main.post(done)
        }
    }

    fun advance(pager: ViewGroup): Boolean {
        val owner = serviceByPager[pager]?.get()
        val rules = LiveRoomBlockRules.all()
        if (owner == null || rules.isEmpty()) return nativeNext.invoke(pager, 1) == true
        val current = pagerPosition.invoke(pager) as Int
        val target = allowedPosition(owner, current + 1, 1, rules) ?: return false
        return if (target == current + 1) nativeNext.invoke(pager, 1) == true else scrollTo(pager, target)
    }

    private fun skipBlockedSelection(pager: ViewGroup, rules: List<LiveBlockRule>): Boolean = runCatching {
        val owner = serviceByPager[pager]?.get() ?: return false
        val recycler = pager.getChildAt(0) ?: return false
        val manager = recycler.javaClass.getMethod("getLayoutManager").invoke(recycler) ?: return false
        val selected = manager.javaClass.getMethod("findFirstCompletelyVisibleItemPosition").invoke(manager) as Int
        val previous = currentPosition.invoke(owner) as Int
        if (selected !in 0 until (size.invoke(owner) as Int)) return false
        if (selected == previous) {
            val pending = uncheckedSelections[owner]
            if (pending != null && isBlocked(pending.roomId, rules)) {
                pager.post { checkResolvedSelection(owner) }
            }
            return false
        }
        val id = getRoomAt(owner, selected)
        val direction = if (selected > previous) 1 else -1
        uncheckedSelections.remove(owner)
        if (!isBlocked(id, rules)) {
            if (needsMetadata(id, rules)) {
                uncheckedSelections[owner] = FeedSelection(WeakReference(pager), id, selected, previous, direction)
            }
            return false
        }
        val target = allowedPosition(owner, selected + direction, direction, rules) ?: previous
        Log.trace { "LiveRoomBlockFeed: skipped blocked page ($selected → $target)" }
        // Let the native selection callback restore the live content even if we return
        // to the same room after the gesture detached its player and controls.
        updatePagerPosition.invoke(pager, selected)
        pager.post {
            runCatching {
                if (pager.isAttachedToWindow && pagerPosition.invoke(pager) == selected &&
                    currentPosition.invoke(owner) == previous
                ) scrollTo(pager, target)
            }.onFailure { Log.e(it) }
        }
        true
    }.onFailure { Log.e(it) }.getOrDefault(false)

    private fun checkResolvedSelection(owner: Any) {
        val selection = uncheckedSelections[owner] ?: return
        val rules = LiveRoomBlockRules.all()
        if (!isBlocked(selection.roomId, rules)) return
        runCatching {
            val pager = selection.pager.get() ?: return@runCatching
            if (!pager.isAttachedToWindow ||
                pagerPosition.invoke(pager) != selection.position ||
                currentPosition.invoke(owner) != selection.position ||
                itemId.invoke(currentItem.invoke(owner)) != selection.roomId
            ) return@runCatching
            val recycler = pager.getChildAt(0) ?: return@runCatching
            if (recycler.javaClass.getMethod("getScrollState").invoke(recycler) != 0) return@runCatching
            val target = allowedPosition(owner, selection.position + selection.direction, selection.direction, rules)
                ?: selection.previous.takeIf {
                    it in 0 until (size.invoke(owner) as Int) && !isBlocked(getRoomAt(owner, it), rules)
                }
                ?: return@runCatching
            uncheckedSelections.remove(owner)
            scrollTo(pager, target)
        }.onFailure { Log.e(it) }
    }

    private fun allowedPosition(owner: Any, start: Int, direction: Int, rules: List<LiveBlockRule>): Int? {
        val count = size.invoke(owner) as Int
        var position = start
        while (position in 0 until count) {
            if (!isBlocked(getRoomAt(owner, position), rules)) return position
            position += direction
        }
        return null
    }

    private fun scrollTo(pager: ViewGroup, position: Int): Boolean {
        val recycler = pager.getChildAt(0) ?: return false
        recycler.javaClass.getMethod("smoothScrollToPosition", Int::class.javaPrimitiveType).invoke(recycler, position)
        return true
    }

    private fun getRoomAt(owner: Any, index: Int) = itemId.invoke(itemAt.invoke(owner, index)) as Long

    private fun isBlocked(id: Long, rules: List<LiveBlockRule>): Boolean {
        val room = cached(id) ?: LiveRoomIdentity(id, areaId = feedAreas[id] ?: 0L)
        return rules.any { it.matches(room) }
    }

    private fun needsMetadata(id: Long, rules: List<LiveBlockRule>): Boolean {
        if (cached(id) != null) return false
        val areaId = feedAreas[id] ?: 0L
        return rules.any { it.needsMetadataWithAreaId(areaId) }
    }

    private fun isCached(id: Long) = synchronized(metadata) {
        metadata[id]?.expiresAt?.let { it > SystemClock.elapsedRealtime() } == true
    }

    private fun cached(id: Long) = synchronized(metadata) {
        metadata[id]?.takeIf { it.expiresAt > SystemClock.elapsedRealtime() }?.room
    }

    private fun remember(id: Long, room: LiveRoomIdentity?) = synchronized(metadata) {
        metadata.remove(id)
        val lifetime = if (room == null) 10_000L else 120_000L
        metadata[id] = CacheEntry(room, SystemClock.elapsedRealtime() + lifetime)
        if (metadata.size > 256) metadata.remove(metadata.keys.first())
    }

    private fun resolve(ids: List<Long>) {
        ids.filterNot(::isCached).chunked(20).forEach { batch ->
            val rooms = runCatching { LiveRoomMetadataApi.rooms(batch) }
                .onFailure { Log.trace { "LiveRoomBlockFeed: metadata unavailable" } }
                .getOrDefault(emptyMap())
            batch.forEach { id -> if (!isCached(id)) remember(id, rooms[id]) }
        }
    }

    private data class CacheEntry(val room: LiveRoomIdentity?, val expiresAt: Long)

    private data class FeedSelection(
        val pager: WeakReference<ViewGroup>, val roomId: Long, val position: Int, val previous: Int, val direction: Int,
    )

    private companion object {
        const val LOOKUP_BUDGET_MS = 1_200L
    }
}
