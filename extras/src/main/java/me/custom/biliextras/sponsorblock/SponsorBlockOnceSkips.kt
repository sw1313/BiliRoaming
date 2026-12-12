package me.custom.biliextras.sponsorblock

import java.util.concurrent.ConcurrentHashMap

/** Owns automatic "once" skips for the current video part. */
internal class SponsorBlockOnceSkips {
    @Volatile
    private var playback: Playback? = null

    @Synchronized
    fun bind(bvid: String, cid: Long) {
        if (current(bvid, cid) == null) playback = Playback(bvid, cid)
    }

    fun current(bvid: String, cid: Long): Playback? =
        playback?.takeIf { it.bvid == bvid && it.cid == cid }

    class Playback(val bvid: String, val cid: Long) {
        private val skipped = ConcurrentHashMap.newKeySet<String>()

        fun contains(key: String): Boolean = key in skipped

        fun skip(key: String, seek: () -> Boolean): Boolean {
            if (!skipped.add(key)) return false
            var succeeded = false
            try {
                succeeded = seek()
                return succeeded
            } finally {
                if (!succeeded) skipped.remove(key)
            }
        }
    }
}
