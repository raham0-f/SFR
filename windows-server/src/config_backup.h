#pragma once

#include "active_window_watcher.h"
#include "macro_executor.h"
#include "protocol.h"
#include "racing_telemetry.h"

#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#include <windows.h>

#include <cstdint>
#include <string>
#include <vector>

namespace apexpad {

// ============================================================================
// Unified Versioned `.apexpad` Backup & Local Stream Deck Sync (v2.5 Part 4)
//  - Exports/Imports Auto-Profile rules, Allowlist, Stream Deck metadata,
//    Racing Telemetry ports, and Desktop UI preferences (schema_version: 1).
//  - SECURITY RULE: NEVER exports private pairing keys (trusted_devices.json)!
//  - Chunks UTF-8 JSON into <=1024 B ConfigSyncChunkPacket (0x11) frames.
// ============================================================================

struct DesktopDeckTile {
    std::string id;
    std::string title;
    std::string subtitle;
    uint32_t    accentColor = 0xFF00C2C7u;
    uint8_t     actionType  = kMacroMediaSystemAction;
    std::string payload;
};

struct DesktopDeckConfig {
    int                          columns = 3;
    int                          rows    = 2;
    std::vector<DesktopDeckTile> tiles;
};

struct DesktopBackupBundle {
    int                              schemaVersion     = 1;
    bool                             autoProfileEnabled = true;
    std::vector<AutoProfileRule>     autoProfileRules;
    std::vector<MacroAllowlistEntry> macroAllowlist;
    DesktopDeckConfig                streamDeck;
    RacingTelemetryConfig            racingTelemetry;
    bool                             lightTheme        = false;
    bool                             autoSyncClipboard = true;
    bool                             autoDetectUsb     = true;
    bool                             requireLanAuth    = true;
};

class ConfigBackupManager {
public:
    static DesktopDeckConfig defaultDesktopDeck();

    // Serialize/deserialize full `.apexpad` bundle (strictly excludes pairing keys & clamps values!)
    static std::string serializeBundleJson(const DesktopBackupBundle& bundle);
    static bool parseBundleJson(const std::string& json, DesktopBackupBundle& out);

    // Compact Stream Deck JSON pushed over `0x11 ConfigSyncChunkPacket` to Android phones!
    static std::string serializeStreamDeckSyncJson(const DesktopDeckConfig& deck);
    static bool parseStreamDeckSyncJson(const std::string& json, DesktopDeckConfig& out);

    // Load/save local apexpad_deck.json next to executable
    static std::string defaultDeckFilePath();
    static DesktopDeckConfig loadDesktopDeck(const std::string& path = {});
    static bool saveDesktopDeck(const DesktopDeckConfig& deck, const std::string& path = {});

    // Native Win32 Save/Open File dialogs for `.apexpad` bundles (zero external deps!)
    static bool promptExportBundleDialog(HWND ownerHwnd, const DesktopBackupBundle& bundle, std::string& outPath);
    static bool promptImportBundleDialog(HWND ownerHwnd, DesktopBackupBundle& outBundle, std::string& outPath);

    // Chunk UTF-8 JSON into `0x11 ConfigSyncChunkPacket` wire frames (<=1024 B each, 64 KB hard cap)
    static std::vector<std::vector<uint8_t>> chunkConfigSyncUtf8(const std::string& utf8,
                                                                 uint8_t clientId,
                                                                 uint16_t transferId,
                                                                 uint16_t flags);
};

// Reassembles incoming `0x11 ConfigSyncChunkPacket` frames with duplicate suppression & 64 KB cap.
class ConfigSyncReassembler {
public:
    void reset();
    bool feedChunk(const uint8_t* raw,
                   std::size_t rawLen,
                   std::string& outUtf8,
                   uint16_t& outFlags,
                   bool& outWasDuplicate);

private:
    uint16_t                         activeTransferId_    = 0;
    uint16_t                         activeTotalChunks_   = 0;
    uint16_t                         activeFlags_         = 0;
    uint16_t                         receivedCount_       = 0;
    uint16_t                         completedTransferId_ = 0;
    bool                             hasCompleted_        = false;
    std::vector<bool>                gotMask_;
    std::vector<std::vector<uint8_t>> chunks_;
};

} // namespace apexpad
