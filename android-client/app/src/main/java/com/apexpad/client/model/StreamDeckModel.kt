package com.apexpad.client.model

import com.apexpad.client.protocol.Protocol
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Pure Kotlin Stream Deck Mini tile model & org.json persistence (v2.3 Part 5).
 * Zero third-party JSON or UI dependencies.
 */
data class StreamDeckTile(
    val id: String,
    var title: String,
    var subtitle: String = "",
    var accentColor: Int = 0xFF24C4E6.toInt(),
    var actionType: Byte = Protocol.MACRO_ACTION_MEDIA_SYSTEM_ACTION,
    var payload: String = ""
) {
    fun deepCopy(): StreamDeckTile = copy()

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("title", title)
        put("subtitle", subtitle)
        put("accentColor", accentColor)
        put("actionType", actionType.toInt())
        put("payload", payload)
    }

    companion object {
        fun fromJson(obj: JSONObject): StreamDeckTile = StreamDeckTile(
            id = obj.optString("id", "tile_${System.nanoTime()}"),
            title = obj.optString("title", "Macro"),
            subtitle = obj.optString("subtitle", ""),
            accentColor = obj.optInt("accentColor", 0xFF24C4E6.toInt()),
            actionType = obj.optInt("actionType", Protocol.MACRO_ACTION_MEDIA_SYSTEM_ACTION.toInt())
                .coerceIn(1, 4).toByte(),
            payload = obj.optString("payload", "")
        )

        fun actionTypeLabel(actionType: Byte): String = when (actionType) {
            Protocol.MACRO_ACTION_LAUNCH_APP_OR_URL -> "Launch App/URL"
            Protocol.MACRO_ACTION_TIMED_KEY_SEQUENCE -> "Timed Key Macro"
            Protocol.MACRO_ACTION_TYPE_TEXT_SNIPPET -> "Type Text"
            else -> "Media / System"
        }
    }
}

data class StreamDeckConfig(
    var columns: Int = 3,
    var rows: Int = 2,
    val tiles: MutableList<StreamDeckTile> = defaultTiles()
) {
    fun toJsonString(): String = JSONObject().apply {
        put("schemaVersion", 1)
        put("columns", columns.coerceIn(2, 4))
        put("rows", rows.coerceIn(2, 4))
        put("tiles", JSONArray().apply {
            for (t in tiles) put(t.toJson())
        })
    }.toString(2)

    companion object {
        fun fromJsonString(json: String): StreamDeckConfig {
            val obj = JSONObject(json)
            val cols = obj.optInt("columns", 3).coerceIn(2, 4)
            val rows = obj.optInt("rows", 2).coerceIn(2, 4)
            val arr = obj.optJSONArray("tiles")
            val list = ArrayList<StreamDeckTile>()
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.let { list.add(StreamDeckTile.fromJson(it)) }
                }
            }
            if (list.isEmpty()) list.addAll(defaultTiles())
            return StreamDeckConfig(cols, rows, list)
        }

        fun defaultTiles(): MutableList<StreamDeckTile> = mutableListOf(
            StreamDeckTile(
                id = "t_mic",
                title = "MUTE MIC",
                subtitle = "System Mic",
                accentColor = 0xFFE05252.toInt(),
                actionType = Protocol.MACRO_ACTION_MEDIA_SYSTEM_ACTION,
                payload = "MIC_MUTE"
            ),
            StreamDeckTile(
                id = "t_play",
                title = "PLAY / PAUSE",
                subtitle = "Media",
                accentColor = 0xFF2CC97E.toInt(),
                actionType = Protocol.MACRO_ACTION_MEDIA_SYSTEM_ACTION,
                payload = "PLAY_PAUSE"
            ),
            StreamDeckTile(
                id = "t_shot",
                title = "SCREENSHOT",
                subtitle = "Win+Shift+S",
                accentColor = 0xFF24C4E6.toInt(),
                actionType = Protocol.MACRO_ACTION_MEDIA_SYSTEM_ACTION,
                payload = "SCREENSHOT"
            ),
            StreamDeckTile(
                id = "t_task",
                title = "TASK VIEW",
                subtitle = "Win+Tab",
                accentColor = 0xFF5694F6.toInt(),
                actionType = Protocol.MACRO_ACTION_TIMED_KEY_SEQUENCE,
                payload = "KEY_DOWN:LWIN;KEY_TAP:TAB;KEY_UP:LWIN"
            ),
            StreamDeckTile(
                id = "t_copypaste",
                title = "COPY & DUPL",
                subtitle = "Timed 120ms",
                accentColor = 0xFFE8A838.toInt(),
                actionType = Protocol.MACRO_ACTION_TIMED_KEY_SEQUENCE,
                payload = "KEY_DOWN:LCTRL;KEY_TAP:C;KEY_UP:LCTRL;DELAY_MS:120;KEY_DOWN:LCTRL;KEY_TAP:V;KEY_UP:LCTRL"
            ),
            StreamDeckTile(
                id = "t_lock",
                title = "LOCK PC",
                subtitle = "System",
                accentColor = 0xFFB068E8.toInt(),
                actionType = Protocol.MACRO_ACTION_MEDIA_SYSTEM_ACTION,
                payload = "LOCK_PC"
            )
        )
    }
}

class StreamDeckManager(private val configFile: File) {
    fun load(): StreamDeckConfig {
        return try {
            if (!configFile.exists()) {
                val def = StreamDeckConfig()
                save(def)
                def
            } else {
                StreamDeckConfig.fromJsonString(configFile.readText(Charsets.UTF_8))
            }
        } catch (_: Throwable) {
            StreamDeckConfig()
        }
    }

    fun save(config: StreamDeckConfig): Boolean {
        return try {
            configFile.parentFile?.mkdirs()
            configFile.writeText(config.toJsonString(), Charsets.UTF_8)
            true
        } catch (_: Throwable) {
            false
        }
    }
}
