package com.apexpad.client.model

import com.apexpad.client.protocol.Protocol
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

/**
 * Versioned `.apexpad` Portable Backup Manager + Chunked Local Sync Codec/Reassembler (v2.5 Part 4).
 *
 * SECURITY GUARANTEE:
 *  - Exported `.apexpad` JSON NEVER includes private device pairing keys
 *    (`auth_shared_key_hex`, `auth_device_id_hex`, `trusted_devices`) so users
 *    can safely share profile packs with friends.
 *  - Import strictly validates `schema_version` and clamps all numeric tuning values
 *    via `ProfileTuning.fromJson` / `ControlItem.fromJson` / `StreamDeckConfig.fromJsonString`.
 */
object ConfigBackupManager {

    const val SCHEMA_VERSION: Int = 1

    data class MobileBackupBundle(
        val schemaVersion: Int = SCHEMA_VERSION,
        val activeProfileId: String,
        val profiles: List<ControllerProfile>,
        val streamDeck: StreamDeckConfig,
        val lightTheme: Boolean,
        val flipped180: Boolean
    )

    fun exportToJson(bundle: MobileBackupBundle): String {
        val root = JSONObject().apply {
            put("schema_version", SCHEMA_VERSION)
            put("format", "apexpad_mobile_backup")
            put("active_profile_id", bundle.activeProfileId)
            put("preferences", JSONObject().apply {
                put("light_theme", bundle.lightTheme)
                put("flipped_180", bundle.flipped180)
            })
            put("profiles", JSONArray().apply {
                for (p in bundle.profiles) put(p.toJson())
            })
            put("stream_deck", JSONObject(bundle.streamDeck.toJsonString()))
        }
        return root.toString(2)
    }

    /**
     * Parses and validates a `.apexpad` JSON bundle (supports both mobile backups and
     * Windows desktop backups that carry a `stream_deck` section).
     * Returns null if JSON is invalid or `schema_version` is unsupported.
     */
    fun importFromJson(rawJson: String): MobileBackupBundle? {
        return try {
            val root = JSONObject(rawJson)
            val ver = root.optInt("schema_version", -1)
            if (ver < 1 || ver > 10) return null

            val profiles = ArrayList<ControllerProfile>()
            val profArr = root.optJSONArray("profiles")
            if (profArr != null) {
                for (i in 0 until profArr.length()) {
                    profArr.optJSONObject(i)?.let {
                        profiles.add(ControllerProfile.fromJson(it))
                    }
                }
            }

            val deckObj = root.optJSONObject("stream_deck")
            val deck = if (deckObj != null) {
                StreamDeckConfig.fromJsonString(deckObj.toString())
            } else {
                StreamDeckConfig()
            }

            val prefsObj = root.optJSONObject("preferences") ?: root.optJSONObject("desktop_prefs")
            val lightTheme = prefsObj?.optBoolean("light_theme", false) ?: false
            val flipped180 = prefsObj?.optBoolean("flipped_180", false) ?: false
            val activeId = root.optString("active_profile_id", profiles.firstOrNull()?.id ?: "")

            if (profiles.isEmpty() && deckObj == null) return null

            MobileBackupBundle(
                schemaVersion = ver,
                activeProfileId = activeId,
                profiles = profiles,
                streamDeck = deck,
                lightTheme = lightTheme,
                flipped180 = flipped180
            )
        } catch (_: Throwable) {
            null
        }
    }

    /** Splits UTF-8 JSON (<= 64 KB) into `<= 1024 B` chunks for `ConfigSyncChunkPacket (0x11)`. */
    fun splitUtf8Chunks(utf8Text: String): List<ByteArray> {
        val raw = utf8Text.toByteArray(StandardCharsets.UTF_8)
        if (raw.isEmpty()) return emptyList()
        val limit = minOf(raw.size, Protocol.CONFIG_SYNC_MAX_TOTAL_BYTES)
        val totalChunks = ((limit + Protocol.CONFIG_SYNC_MAX_CHUNK_PAYLOAD - 1) / Protocol.CONFIG_SYNC_MAX_CHUNK_PAYLOAD)
            .coerceIn(1, Protocol.CONFIG_SYNC_MAX_CHUNKS)
        val out = ArrayList<ByteArray>(totalChunks)
        for (i in 0 until totalChunks) {
            val start = i * Protocol.CONFIG_SYNC_MAX_CHUNK_PAYLOAD
            val end = minOf(limit, start + Protocol.CONFIG_SYNC_MAX_CHUNK_PAYLOAD)
            if (start < end) {
                out.add(raw.copyOfRange(start, end))
            }
        }
        return out
    }
}

/**
 * Pure JVM-testable reassembler for incoming `ConfigSyncChunkPacket (0x11)` frames.
 * Enforces the hard 64 KB cap and suppresses duplicate chunk retransmissions cleanly.
 */
class ConfigSyncReassembler {

    data class CompletedTransfer(
        val transferId: Int,
        val flags: Int,
        val jsonUtf8: String
    )

    private var activeTransferId: Int = -1
    private var activeTotalChunks: Int = 0
    private var activeFlags: Int = 0
    private var receivedCount: Int = 0
    private var completedTransferId: Int = -1
    private var gotMask: BooleanArray = BooleanArray(0)
    private var chunks: Array<ByteArray?> = emptyArray()

    fun reset() {
        activeTransferId = -1
        activeTotalChunks = 0
        activeFlags = 0
        receivedCount = 0
        completedTransferId = -1
        gotMask = BooleanArray(0)
        chunks = emptyArray()
    }

    fun feedChunk(chunk: Protocol.ConfigSyncChunk): CompletedTransfer? {
        val total = chunk.totalChunks
        val idx = chunk.chunkIndex
        val len = chunk.payloadLen
        if (total <= 0 || total > Protocol.CONFIG_SYNC_MAX_CHUNKS) return null
        if (idx < 0 || idx >= total) return null
        if (len < 0 || len > Protocol.CONFIG_SYNC_MAX_CHUNK_PAYLOAD) return null
        if (chunk.transferId == completedTransferId) return null

        if (chunk.transferId != activeTransferId || total != activeTotalChunks) {
            activeTransferId = chunk.transferId
            activeTotalChunks = total
            activeFlags = chunk.flags
            receivedCount = 0
            gotMask = BooleanArray(total)
            chunks = arrayOfNulls(total)
        }

        if (gotMask[idx]) return null
        gotMask[idx] = true
        chunks[idx] = chunk.payload.copyOf(len)
        receivedCount++

        if (receivedCount == activeTotalChunks) {
            var totalBytes = 0
            for (part in chunks) totalBytes += part?.size ?: 0
            if (totalBytes > Protocol.CONFIG_SYNC_MAX_TOTAL_BYTES) {
                reset()
                return null
            }
            val baos = ByteArrayOutputStream(totalBytes)
            for (part in chunks) {
                if (part != null) baos.write(part)
            }
            val result = CompletedTransfer(
                transferId = activeTransferId,
                flags = activeFlags,
                jsonUtf8 = String(baos.toByteArray(), StandardCharsets.UTF_8)
            )
            completedTransferId = activeTransferId
            activeTransferId = -1
            activeTotalChunks = 0
            receivedCount = 0
            gotMask = BooleanArray(0)
            chunks = emptyArray()
            return result
        }
        return null
    }
}
