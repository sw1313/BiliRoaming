package me.custom.biliextras.hook

import android.os.Handler
import android.os.Looper
import me.custom.biliextras.utils.Log
import org.json.JSONObject
import java.net.URL
import java.util.concurrent.Executors
import javax.net.ssl.HttpsURLConnection

internal object LiveRoomMetadataApi {
    private const val HOST = "https://api.live.bilibili.com"
    private var areaNames = emptyMap<String, String>()
    private val areaRequests = Executors.newSingleThreadExecutor()

    fun loadAreaNames(onLoaded: (Map<String, String>) -> Unit) {
        areaRequests.execute {
            val names = runCatching { areaNames() }
                .onFailure { Log.trace { "LiveRoomMetadata: area names unavailable" } }
                .getOrDefault(emptyMap())
            Handler(Looper.getMainLooper()).post { onLoaded(names) }
        }
    }

    @Synchronized
    private fun areaNames(): Map<String, String> {
        if (areaNames.isNotEmpty()) return areaNames
        val areas = get("/room/v1/Area/getList", timeout = 1_800).getJSONArray("data")
        areaNames = buildMap {
            for (i in 0 until areas.length()) {
                val children = areas.optJSONObject(i)?.optJSONArray("list") ?: continue
                for (j in 0 until children.length()) {
                    val area = children.optJSONObject(j) ?: continue
                    val id = area.optLong("id")
                    val name = area.optString("name")
                    if (id > 0 && name.isNotBlank()) put(id.toString(), name)
                }
            }
        }
        return areaNames
    }

    fun rooms(ids: List<Long>): Map<Long, LiveRoomIdentity> {
        val query = ids.joinToString("&") { "room_ids=$it" }
        val path = "/xlive/web-room/v1/index/getRoomBaseInfo?req_biz=web_room_componet&$query"
        val rooms = get(path, timeout = 1_000).getJSONObject("data").getJSONObject("by_room_ids")
        return rooms.keys().asSequence().mapNotNull { key ->
            val room = rooms.optJSONObject(key) ?: return@mapNotNull null
            val id = room.optLong("room_id").takeIf { it > 0 } ?: return@mapNotNull null
            val identity = LiveRoomIdentity(
                roomId = id, uid = room.optLong("uid"), areaId = room.optLong("area_id"),
                areaName = room.optString("area_name"), shortId = room.optLong("short_id"),
                anchorName = room.optString("uname"),
            )
            (key.toLongOrNull() ?: id) to identity
        }.toMap()
    }

    private fun get(path: String, timeout: Int): JSONObject {
        val connection = URL(HOST + path).openConnection() as HttpsURLConnection
        try {
            connection.connectTimeout = timeout
            connection.readTimeout = timeout
            connection.setRequestProperty("Referer", "https://live.bilibili.com/")
            connection.setRequestProperty("User-Agent", "Mozilla/5.0")
            val response = connection.inputStream.bufferedReader().use { JSONObject(it.readText()) }
            check(response.optInt("code", -1) == 0)
            return response
        } finally {
            connection.disconnect()
        }
    }
}
