package me.custom.biliextras.sponsorblock

import me.custom.biliextras.utils.ePrefs
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** Persistent segment cache so revisiting a video does not wait for SponsorBlock API. */
object SponsorBlockDiskCache {
    private const val KEY_PREFIX = "sb_seg_v2_"
    private const val MAX_ENTRIES = 64

    fun load(server: String, bvid: String, cid: Long): List<SponsorSegment>? {
        if (bvid.isBlank() || cid <= 0L) return null
        val raw = ePrefs.getString(storageKey(server, bvid, cid), null) ?: return null
        return decode(raw)
    }

    fun save(server: String, bvid: String, cid: Long, segments: List<SponsorSegment>) {
        if (bvid.isBlank() || cid <= 0L) return
        val key = storageKey(server, bvid, cid)
        val editor = ePrefs.edit()
        if (segments.isEmpty()) {
            editor.remove(key).apply()
            return
        }
        editor.putString(key, encode(segments))
        trimOldEntries(editor)
        editor.apply()
    }

    fun remove(server: String, bvid: String, cid: Long) {
        if (bvid.isBlank() || cid <= 0L) return
        ePrefs.edit().remove(storageKey(server, bvid, cid)).apply()
    }

    private fun storageKey(server: String, bvid: String, cid: Long): String {
        val node = UUID.nameUUIDFromBytes(server.toByteArray(Charsets.UTF_8))
        return "$KEY_PREFIX$node/$bvid/$cid"
    }

    private fun encode(segments: List<SponsorSegment>): String {
        val array = JSONArray()
        segments.forEach { segment ->
            array.put(
                JSONObject().apply {
                    put("segment", JSONArray().put(segment.start).put(segment.end))
                    put("category", segment.category)
                    put("UUID", segment.uuid)
                    put("actionType", segment.actionType)
                },
            )
        }
        return array.toString()
    }

    private fun decode(raw: String): List<SponsorSegment>? = runCatching {
        val array = JSONArray(raw)
        buildList {
            for (i in 0 until array.length()) {
                SponsorSegment.fromJson(array.getJSONObject(i))?.let(::add)
            }
        }
    }.getOrNull()?.takeIf { it.isNotEmpty() }

    private fun trimOldEntries(editor: android.content.SharedPreferences.Editor) {
        val keys = ePrefs.all.keys.filter {
            if (it.startsWith("sb_seg_v1_")) editor.remove(it)
            it.startsWith(KEY_PREFIX)
        }
        if (keys.size <= MAX_ENTRIES) return
        keys.sorted().take(keys.size - MAX_ENTRIES).forEach { editor.remove(it) }
    }
}
