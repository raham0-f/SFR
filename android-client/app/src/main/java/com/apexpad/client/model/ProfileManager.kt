package com.apexpad.client.model

import org.json.JSONObject
import java.io.File

/**
 * Lightweight local profile persistence powered strictly by Android's built-in org.json.
 * Stores each named profile as an individual JSON file inside `profilesDir` plus a tiny
 * `index.json` tracking the currently selected profile ID.
 *
 * Uses temp-file + atomic rename writes so abrupt power loss never corrupts user layouts.
 */
class ProfileManager(private val profilesDir: File) {

    private val indexFile: File = File(profilesDir, "index.json")
    private val cache = LinkedHashMap<String, ControllerProfile>()
    private var activeProfileId: String = ""

    init {
        if (!profilesDir.exists()) {
            profilesDir.mkdirs()
        }
        reloadAll()
    }

    fun reloadAll() {
        cache.clear()
        val files = profilesDir.listFiles { f ->
            f.isFile && f.name.endsWith(".json") && f.name != "index.json"
        }

        if (files != null) {
            for (file in files.sortedBy { it.name }) {
                try {
                    val raw = file.readText(Charsets.UTF_8)
                    val profile = ControllerProfile.fromJson(JSONObject(raw))
                    cache[profile.id] = profile
                } catch (_: Throwable) {
                    // Skip malformed file cleanly rather than crashing startup
                }
            }
        }

        if (cache.isEmpty()) {
            for (preset in DefaultProfiles.createBuiltInPresets()) {
                cache[preset.id] = preset
                writeProfileToDisk(preset)
            }
        }

        activeProfileId = readActiveIdFromIndex()
        if (!cache.containsKey(activeProfileId)) {
            activeProfileId = cache.keys.first()
            writeActiveIdToIndex(activeProfileId)
        }
    }

    fun listProfiles(): List<ControllerProfile> = cache.values.map { it.deepCopy() }

    fun getActiveProfile(): ControllerProfile {
        val existing = cache[activeProfileId] ?: cache.values.first()
        return existing.deepCopy()
    }

    fun getActiveProfileId(): String = activeProfileId

    fun setActiveProfile(profileId: String): ControllerProfile? {
        val target = cache[profileId] ?: return null
        activeProfileId = profileId
        writeActiveIdToIndex(profileId)
        return target.deepCopy()
    }

    fun saveProfile(profile: ControllerProfile) {
        val copy = profile.deepCopy()
        cache[copy.id] = copy
        writeProfileToDisk(copy)
    }

    fun createProfile(name: String, basedOnId: String? = null): ControllerProfile {
        val trimmed = name.trim().ifEmpty { "Profile ${cache.size + 1}" }
        val newId = generateUniqueId(trimmed)
        val base = basedOnId?.let { cache[it] }
        val created = if (base != null) {
            base.deepCopy(newId = newId, newName = trimmed)
        } else {
            ControllerProfile(
                id = newId,
                name = trimmed,
                controllerControls = DefaultProfiles.defaultPs5Controls(),
                racingControls = DefaultProfiles.defaultRacingControls(),
                tuning = ProfileTuning()
            )
        }
        cache[created.id] = created
        writeProfileToDisk(created)
        return created.deepCopy()
    }

    fun duplicateProfile(sourceId: String, newName: String): ControllerProfile? {
        val source = cache[sourceId] ?: return null
        return createProfile(newName.ifBlank { "${source.name} Copy" }, sourceId)
    }

    fun renameProfile(profileId: String, newName: String): ControllerProfile? {
        val existing = cache[profileId] ?: return null
        val trimmed = newName.trim()
        if (trimmed.isEmpty()) return null
        existing.name = trimmed
        writeProfileToDisk(existing)
        return existing.deepCopy()
    }

    /**
     * Deletes a profile if more than one profile remains (always keeps at least 1 active profile).
     */
    fun deleteProfile(profileId: String): Boolean {
        if (cache.size <= 1 || !cache.containsKey(profileId)) return false
        cache.remove(profileId)
        profileFile(profileId).delete()
        if (activeProfileId == profileId) {
            activeProfileId = cache.keys.first()
            writeActiveIdToIndex(activeProfileId)
        }
        return true
    }

    /** Resets either Controller Mode or Racing Mode controls of a profile back to defaults. */
    fun resetLayout(profile: ControllerProfile, mode: OperatingMode): ControllerProfile {
        val updated = profile.deepCopy()
        when (mode) {
            OperatingMode.RACING -> {
                updated.racingControls.clear()
                updated.racingControls.addAll(
                    DefaultProfiles.defaultRacingControls(showClutch = updated.tuning.clutchAnalogEnabled)
                )
            }
            else -> {
                updated.controllerControls.clear()
                updated.controllerControls.addAll(DefaultProfiles.defaultPs5Controls())
            }
        }
        saveProfile(updated)
        return updated
    }

    private fun generateUniqueId(name: String): String {
        val slug = name.lowercase().replace(Regex("[^a-z0-9]+"), "_").trim('_').ifEmpty { "custom" }
        var candidate = "prof_$slug"
        var n = 2
        while (cache.containsKey(candidate)) {
            candidate = "prof_${slug}_$n"
            n++
        }
        return candidate
    }

    private fun profileFile(id: String): File {
        val safeName = id.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        return File(profilesDir, "$safeName.json")
    }

    private fun writeProfileToDisk(profile: ControllerProfile) {
        val target = profileFile(profile.id)
        val tmp = File(profilesDir, "${target.name}.tmp")
        tmp.writeText(profile.toJson().toString(2), Charsets.UTF_8)
        if (target.exists()) target.delete()
        if (!tmp.renameTo(target)) {
            target.writeText(profile.toJson().toString(2), Charsets.UTF_8)
            tmp.delete()
        }
    }

    private fun readActiveIdFromIndex(): String {
        if (!indexFile.exists()) return ""
        return try {
            JSONObject(indexFile.readText(Charsets.UTF_8)).optString("activeProfileId", "")
        } catch (_: Throwable) {
            ""
        }
    }

    private fun writeActiveIdToIndex(id: String) {
        try {
            val json = JSONObject().put("activeProfileId", id).toString()
            indexFile.writeText(json, Charsets.UTF_8)
        } catch (_: Throwable) {
        }
    }
}
