package me.custom.biliextras.hook

import me.custom.biliextras.utils.ePrefs
import org.json.JSONArray
import org.json.JSONObject

internal enum class LiveBlockKind(val title: String, val inputHint: String) {
    UP("UP 主", "UP 主 UID"),
    AREA("分区", "子分区 ID 或完整名称"),
    ROOM("直播间", "房间号"),
}

internal data class LiveRoomIdentity(
    val roomId: Long,
    val uid: Long = 0,
    val areaId: Long = 0,
    val areaName: String = "",
    val shortId: Long = 0,
    val anchorName: String = "",
)

internal data class LiveBlockRule(
    val kind: LiveBlockKind,
    val value: String,
    val label: String = "",
    val resolveShortId: Boolean = false,
) {
    val displayText: String get() {
        val name = when {
            label.isBlank() || label == value -> value
            kind == LiveBlockKind.AREA -> label
            else -> "$label（$value）"
        }
        return "${kind.title}：$name"
    }

    val needsAreaName: Boolean get() =
        kind == LiveBlockKind.AREA && label.isBlank() && value.toLongOrNull() != null

    val needsMetadata: Boolean get() = kind != LiveBlockKind.ROOM || resolveShortId

    fun needsMetadataWithAreaId(areaId: Long): Boolean =
        needsMetadata && (kind != LiveBlockKind.AREA || value.toLongOrNull() == null || areaId <= 0)

    fun matches(room: LiveRoomIdentity): Boolean = when (kind) {
        LiveBlockKind.UP -> room.uid > 0 && room.uid.toString() == value
        LiveBlockKind.AREA -> if (value.all { it in '0'..'9' }) {
            room.areaId > 0 && room.areaId.toString() == value
        } else {
            room.areaName == value
        }
        LiveBlockKind.ROOM -> room.roomId.toString() == value ||
            (resolveShortId && room.shortId > 0 && room.shortId.toString() == value)
    }

    companion object {
        fun manual(kind: LiveBlockKind, input: String): LiveBlockRule? {
            val value = input.trim()
            if (value.isEmpty()) return null
            if (kind == LiveBlockKind.AREA && !value.all { it in '0'..'9' }) {
                return LiveBlockRule(kind, value)
            }
            val id = value.takeIf { it.all { char -> char in '0'..'9' } }
                ?.toLongOrNull()?.takeIf { it > 0 } ?: return null
            return LiveBlockRule(kind, id.toString(), resolveShortId = kind == LiveBlockKind.ROOM)
        }
    }
}

internal object LiveRoomBlockRules {
    const val PREF_KEY = "live_room_block_list"
    const val ALSO_BLOCK_KEY = "live_room_feedback_also_block"
    private const val STORAGE_KEY = "live_room_block_rules"

    private var lastJson: String? = null
    private var rules = emptyList<LiveBlockRule>()

    @Synchronized
    fun all(): List<LiveBlockRule> {
        val json = ePrefs.getString(STORAGE_KEY, null) ?: "[]"
        if (json == lastJson) return rules
        rules = runCatching {
            val entries = JSONArray(json)
            (0 until entries.length()).mapNotNull { index ->
                val entry = entries.optJSONObject(index) ?: return@mapNotNull null
                val kind = LiveBlockKind.entries.firstOrNull { it.name == entry.optString("kind") }
                    ?: return@mapNotNull null
                LiveBlockRule.manual(kind, entry.optString("value"))?.copy(
                    label = entry.optString("label"),
                    resolveShortId = entry.optBoolean("short"),
                )
            }
        }.getOrDefault(emptyList())
        lastJson = json
        return rules
    }

    @Synchronized
    fun add(rule: LiveBlockRule): Boolean {
        val current = all()
        if (current.any { it.kind == rule.kind && it.value == rule.value }) return false
        save(current + rule)
        return true
    }

    @Synchronized
    fun remove(rule: LiveBlockRule) = save(all().filterNot { it.kind == rule.kind && it.value == rule.value })

    @Synchronized
    fun updateAreaNames(names: Map<String, String>) {
        val current = all()
        val updated = current.map { rule ->
            val name = names[rule.value]
            if (rule.needsAreaName && name != null) rule.copy(label = name) else rule
        }
        if (updated != current) save(updated)
    }

    private fun save(updated: List<LiveBlockRule>) {
        val json = JSONArray()
        updated.forEach { rule ->
            json.put(JSONObject().put("kind", rule.kind.name).put("value", rule.value)
                .put("label", rule.label).put("short", rule.resolveShortId))
        }
        lastJson = json.toString()
        rules = updated
        ePrefs.edit().putString(STORAGE_KEY, lastJson).apply()
    }
}
