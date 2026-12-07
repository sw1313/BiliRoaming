package me.custom.biliextras.sponsorblock

import java.util.concurrent.ConcurrentHashMap

object SponsorBlockCache {
    private const val MAX_ENTRIES = 48

    private data class CacheKey(
        val server: String,
        val bvid: String,
        val cid: Long,
    )

    private val cache = ConcurrentHashMap<CacheKey, List<SponsorSegment>>()

    fun peek(bvid: String, cid: Long, categories: Set<String>): List<SponsorSegment>? {
        if (bvid.isBlank() || cid <= 0L) return null
        val key = CacheKey(SponsorBlockPrefs.server, bvid, cid)
        cache[key]?.let { return it }
        val disk = SponsorBlockDiskCache.load(key.server, bvid, cid) ?: return null
        cache[key] = disk
        return disk
    }

    fun getOrFetch(
        bvid: String,
        cid: Long,
        categories: Set<String>,
    ): Result<List<SponsorSegment>> {
        if (bvid.isBlank() || cid <= 0L) {
            return Result.success(emptyList())
        }
        val key = CacheKey(SponsorBlockPrefs.server, bvid, cid)
        cache[key]?.let { return Result.success(it) }
        SponsorBlockDiskCache.load(key.server, bvid, cid)?.let { disk ->
            cache[key] = disk
            return Result.success(disk)
        }
        return SponsorBlockApi.getSkipSegments(bvid, cid, categories, key.server).onSuccess { segments ->
            if (cache.size >= MAX_ENTRIES) {
                cache.keys.firstOrNull()?.let { cache.remove(it) }
            }
            cache[key] = segments
            SponsorBlockDiskCache.save(key.server, bvid, cid, segments)
        }
    }

    fun clear() {
        cache.clear()
    }

    fun invalidate(bvid: String, cid: Long) {
        val server = SponsorBlockPrefs.server
        cache.remove(CacheKey(server, bvid, cid))
        SponsorBlockDiskCache.remove(server, bvid, cid)
    }
}
