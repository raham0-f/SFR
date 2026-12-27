#include "config_backup.h"

#include <commdlg.h>

#include <algorithm>
#include <cstring>
#include <fstream>
#include <sstream>

namespace apexpad {

namespace {

std::string jsonEsc(const std::string& in) {
    std::string out;
    out.reserve(in.size() + 8);
    for (char c : in) {
        switch (c) {
            case '\\': out += "\\\\"; break;
            case '"':  out += "\\\""; break;
            case '\n': out += "\\n";  break;
            case '\r': out += "\\r";  break;
            case '\t': out += "\\t";  break;
            default:
                if (static_cast<unsigned char>(c) >= 0x20u) out.push_back(c);
                break;
        }
    }
    return out;
}

bool findJsonValuePos(const std::string& src, const std::string& key, std::size_t& outPos) {
    const std::string pat = "\"" + key + "\"";
    std::size_t pos = src.find(pat);
    if (pos == std::string::npos) return false;
    pos = src.find(':', pos + pat.size());
    if (pos == std::string::npos) return false;
    ++pos;
    while (pos < src.size() && (src[pos] == ' ' || src[pos] == '\t' || src[pos] == '\r' || src[pos] == '\n')) {
        ++pos;
    }
    outPos = pos;
    return pos < src.size();
}

bool readJsonStr(const std::string& src, const std::string& key, std::string& out) {
    std::size_t pos = 0;
    if (!findJsonValuePos(src, key, pos) || src[pos] != '"') return false;
    ++pos;
    std::string res;
    while (pos < src.size()) {
        char c = src[pos++];
        if (c == '\\' && pos < src.size()) {
            char esc = src[pos++];
            if (esc == 'n') res.push_back('\n');
            else if (esc == 'r') res.push_back('\r');
            else if (esc == 't') res.push_back('\t');
            else res.push_back(esc);
        } else if (c == '"') {
            out = std::move(res);
            return true;
        } else {
            res.push_back(c);
        }
    }
    return false;
}

bool readJsonInt(const std::string& src, const std::string& key, int64_t& out) {
    std::size_t pos = 0;
    if (!findJsonValuePos(src, key, pos)) return false;
    bool neg = false;
    if (src[pos] == '-') { neg = true; ++pos; }
    if (pos >= src.size() || src[pos] < '0' || src[pos] > '9') return false;
    int64_t v = 0;
    while (pos < src.size() && src[pos] >= '0' && src[pos] <= '9') {
        v = v * 10 + (src[pos] - '0');
        ++pos;
    }
    out = neg ? -v : v;
    return true;
}

bool readJsonBool(const std::string& src, const std::string& key, bool& out) {
    std::size_t pos = 0;
    if (!findJsonValuePos(src, key, pos)) return false;
    if (src.compare(pos, 4, "true") == 0) { out = true; return true; }
    if (src.compare(pos, 5, "false") == 0) { out = false; return true; }
    return false;
}

bool extractJsonSection(const std::string& src, const std::string& key, char openCh, char closeCh, std::string& out) {
    std::size_t pos = 0;
    if (!findJsonValuePos(src, key, pos) || src[pos] != openCh) return false;
    int depth = 0;
    bool inStr = false;
    const std::size_t start = pos;
    for (; pos < src.size(); ++pos) {
        char c = src[pos];
        if (inStr) {
            if (c == '\\' && pos + 1 < src.size()) { ++pos; continue; }
            if (c == '"') inStr = false;
            continue;
        }
        if (c == '"') { inStr = true; continue; }
        if (c == openCh) ++depth;
        else if (c == closeCh) {
            --depth;
            if (depth == 0) {
                out = src.substr(start, pos - start + 1);
                return true;
            }
        }
    }
    return false;
}

std::string wideToUtf8Str(const wchar_t* ws) {
    if (!ws || !*ws) return {};
    const int n = WideCharToMultiByte(CP_UTF8, 0, ws, -1, nullptr, 0, nullptr, nullptr);
    if (n <= 1) return {};
    std::string out(static_cast<std::size_t>(n - 1), '\0');
    WideCharToMultiByte(CP_UTF8, 0, ws, -1, out.data(), n, nullptr, nullptr);
    return out;
}

} // namespace

DesktopDeckConfig ConfigBackupManager::defaultDesktopDeck() {
    DesktopDeckConfig cfg;
    cfg.columns = 3;
    cfg.rows    = 2;
    cfg.tiles   = {
        {"tile_mic",     "MIC MUTE",   "Core Audio", 0xFF00C2C7u, kMacroMediaSystemAction, "MIC_MUTE"},
        {"tile_play",    "PLAY/PAUSE", "Media",      0xFF00C2C7u, kMacroMediaSystemAction, "PLAY_PAUSE"},
        {"tile_shot",    "SCREENSHOT", "Win+Shift+S",0xFF00C2C7u, kMacroMediaSystemAction, "SCREENSHOT"},
        {"tile_switch",  "ALT+TAB",    "Switch App", 0xFF00C2C7u, kMacroTimedKeySequence,  "KEY_DOWN:LALT;KEY_TAP:TAB;DELAY_MS:60;KEY_UP:LALT"},
        {"tile_desktop", "DESKTOP",    "Win+D",      0xFF00C2C7u, kMacroMediaSystemAction, "TOGGLE_DESKTOP"},
        {"tile_lock",    "LOCK PC",    "Win Lock",   0xFFD94B57u, kMacroMediaSystemAction, "LOCK_PC"}
    };
    return cfg;
}

std::string ConfigBackupManager::serializeStreamDeckSyncJson(const DesktopDeckConfig& deck) {
    std::ostringstream oss;
    oss << "{\n  \"columns\": " << std::clamp(deck.columns, 2, 4)
        << ",\n  \"rows\": " << std::clamp(deck.rows, 2, 4)
        << ",\n  \"tiles\": [\n";
    for (std::size_t i = 0; i < deck.tiles.size(); ++i) {
        const auto& t = deck.tiles[i];
        oss << "    {\"id\": \"" << jsonEsc(t.id)
            << "\", \"title\": \"" << jsonEsc(t.title)
            << "\", \"subtitle\": \"" << jsonEsc(t.subtitle)
            << "\", \"accentColor\": " << static_cast<int32_t>(t.accentColor)
            << ", \"actionType\": " << static_cast<int>(t.actionType)
            << ", \"payload\": \"" << jsonEsc(t.payload) << "\"}";
        if (i + 1 < deck.tiles.size()) oss << ",";
        oss << "\n";
    }
    oss << "  ]\n}";
    return oss.str();
}

bool ConfigBackupManager::parseStreamDeckSyncJson(const std::string& json, DesktopDeckConfig& out) {
    out = defaultDesktopDeck();
    int64_t cols = 3, rows = 2;
    if (readJsonInt(json, "columns", cols)) out.columns = static_cast<int>(std::clamp<int64_t>(cols, 2, 4));
    if (readJsonInt(json, "rows", rows))    out.rows    = static_cast<int>(std::clamp<int64_t>(rows, 2, 4));

    std::string tilesArr;
    if (!extractJsonSection(json, "tiles", '[', ']', tilesArr)) return false;

    std::vector<DesktopDeckTile> parsed;
    std::size_t pos = 1;
    while (pos < tilesArr.size()) {
        const std::size_t ob = tilesArr.find('{', pos);
        if (ob == std::string::npos) break;
        const std::size_t oe = tilesArr.find('}', ob);
        if (oe == std::string::npos) break;
        const std::string obj = tilesArr.substr(ob, oe - ob + 1);
        pos = oe + 1;

        DesktopDeckTile t;
        (void)readJsonStr(obj, "id", t.id);
        (void)readJsonStr(obj, "title", t.title);
        (void)readJsonStr(obj, "subtitle", t.subtitle);
        int64_t acc = static_cast<int32_t>(0xFF00C2C7u);
        if (readJsonInt(obj, "accentColor", acc)) t.accentColor = static_cast<uint32_t>(acc);
        int64_t act = kMacroMediaSystemAction;
        if (readJsonInt(obj, "actionType", act)) {
            t.actionType = static_cast<uint8_t>(std::clamp<int64_t>(act, 1, 4));
        }
        (void)readJsonStr(obj, "payload", t.payload);
        if (t.id.empty()) t.id = "tile_" + std::to_string(parsed.size());
        if (t.title.empty()) t.title = "MACRO";
        parsed.push_back(std::move(t));
        if (parsed.size() >= 16) break;
    }
    if (!parsed.empty()) {
        out.tiles = std::move(parsed);
        return true;
    }
    return false;
}

std::string ConfigBackupManager::serializeBundleJson(const DesktopBackupBundle& b) {
    // SECURITY GUARANTEE: Strictly excludes trusted_devices / shared_key_hex!
    std::ostringstream oss;
    oss << "{\n"
        << "  \"schema_version\": 1,\n"
        << "  \"format\": \"apexpad_backup\",\n"
        << "  \"auto_profile_enabled\": " << (b.autoProfileEnabled ? "true" : "false") << ",\n"
        << "  \"auto_profile_rules\": [\n";
    for (std::size_t i = 0; i < b.autoProfileRules.size(); ++i) {
        const auto& r = b.autoProfileRules[i];
        oss << "    {\"exe\": \"" << jsonEsc(r.processExe)
            << "\", \"mode\": " << static_cast<int>(r.targetMode)
            << ", \"emu\": " << static_cast<int>(r.emulationMode)
            << ", \"profile\": \"" << jsonEsc(r.profileName)
            << "\", \"enabled\": " << (r.enabled ? "true" : "false") << "}";
        if (i + 1 < b.autoProfileRules.size()) oss << ",";
        oss << "\n";
    }
    oss << "  ],\n  \"macro_allowlist\": [\n";
    for (std::size_t i = 0; i < b.macroAllowlist.size(); ++i) {
        const auto& e = b.macroAllowlist[i];
        oss << "    {\"id\": \"" << jsonEsc(e.id)
            << "\", \"target\": \"" << jsonEsc(e.target) << "\"}";
        if (i + 1 < b.macroAllowlist.size()) oss << ",";
        oss << "\n";
    }
    oss << "  ],\n  \"stream_deck\": " << serializeStreamDeckSyncJson(b.streamDeck) << ",\n"
        << "  \"racing_telemetry\": {\n"
        << "    \"enabled\": " << (b.racingTelemetry.enabled ? "true" : "false") << ",\n"
        << "    \"source\": " << static_cast<int>(b.racingTelemetry.source) << ",\n"
        << "    \"f1_port\": " << b.racingTelemetry.f1Port << ",\n"
        << "    \"forza_port\": " << b.racingTelemetry.forzaPort << "\n"
        << "  },\n"
        << "  \"desktop_prefs\": {\n"
        << "    \"light_theme\": " << (b.lightTheme ? "true" : "false") << ",\n"
        << "    \"auto_sync_clipboard\": " << (b.autoSyncClipboard ? "true" : "false") << ",\n"
        << "    \"auto_detect_usb\": " << (b.autoDetectUsb ? "true" : "false") << ",\n"
        << "    \"require_lan_auth\": " << (b.requireLanAuth ? "true" : "false") << "\n"
        << "  }\n"
        << "}\n";
    return oss.str();
}

bool ConfigBackupManager::parseBundleJson(const std::string& json, DesktopBackupBundle& out) {
    int64_t ver = 0;
    if (!readJsonInt(json, "schema_version", ver) || ver < 1 || ver > 10) return false;
    out = {};
    out.schemaVersion = static_cast<int>(ver);
    (void)readJsonBool(json, "auto_profile_enabled", out.autoProfileEnabled);

    std::string rulesArr;
    if (extractJsonSection(json, "auto_profile_rules", '[', ']', rulesArr)) {
        std::string wrapped = "{\"enabled\":true,\"rules\":" + rulesArr + "}";
        bool dummy = true;
        ActiveWindowWatcher::parseRulesJson(wrapped, dummy, out.autoProfileRules);
    }

    std::string allowArr;
    if (extractJsonSection(json, "macro_allowlist", '[', ']', allowArr)) {
        std::size_t pos = 1;
        while (pos < allowArr.size()) {
            const std::size_t ob = allowArr.find('{', pos);
            if (ob == std::string::npos) break;
            const std::size_t oe = allowArr.find('}', ob);
            if (oe == std::string::npos) break;
            const std::string obj = allowArr.substr(ob, oe - ob + 1);
            pos = oe + 1;
            MacroAllowlistEntry e;
            if (readJsonStr(obj, "id", e.id) && readJsonStr(obj, "target", e.target) &&
                !e.id.empty() && !e.target.empty()) {
                out.macroAllowlist.push_back(std::move(e));
            }
        }
    }

    std::string deckObj;
    if (extractJsonSection(json, "stream_deck", '{', '}', deckObj)) {
        (void)parseStreamDeckSyncJson(deckObj, out.streamDeck);
    } else {
        out.streamDeck = defaultDesktopDeck();
    }

    std::string rtObj;
    if (extractJsonSection(json, "racing_telemetry", '{', '}', rtObj)) {
        (void)readJsonBool(rtObj, "enabled", out.racingTelemetry.enabled);
        int64_t src = 0, f1p = kDefaultF1UdpPort, fzp = kDefaultForzaPort;
        if (readJsonInt(rtObj, "source", src)) {
            out.racingTelemetry.source = (src == 1) ? RacingTelemetrySource::ForzaDataOut
                                                    : RacingTelemetrySource::F1Udp;
        }
        if (readJsonInt(rtObj, "f1_port", f1p)) {
            out.racingTelemetry.f1Port = static_cast<uint16_t>(std::clamp<int64_t>(f1p, 1024, 65535));
        }
        if (readJsonInt(rtObj, "forza_port", fzp)) {
            out.racingTelemetry.forzaPort = static_cast<uint16_t>(std::clamp<int64_t>(fzp, 1024, 65535));
        }
    }

    std::string prefObj;
    if (extractJsonSection(json, "desktop_prefs", '{', '}', prefObj)) {
        (void)readJsonBool(prefObj, "light_theme", out.lightTheme);
        (void)readJsonBool(prefObj, "auto_sync_clipboard", out.autoSyncClipboard);
        (void)readJsonBool(prefObj, "auto_detect_usb", out.autoDetectUsb);
        (void)readJsonBool(prefObj, "require_lan_auth", out.requireLanAuth);
    }

    return true;
}

std::string ConfigBackupManager::defaultDeckFilePath() {
    wchar_t exePath[MAX_PATH] = {};
    const DWORD n = GetModuleFileNameW(nullptr, exePath, MAX_PATH);
    std::wstring dir = (n > 0) ? std::wstring(exePath, n) : std::wstring(L".");
    const std::size_t slash = dir.find_last_of(L"\\/");
    dir = (slash != std::wstring::npos) ? dir.substr(0, slash) : std::wstring(L".");
    return wideToUtf8Str((dir + L"\\sfr_deck.json").c_str());
}

DesktopDeckConfig ConfigBackupManager::loadDesktopDeck(const std::string& path) {
    const std::string p = path.empty() ? defaultDeckFilePath() : path;
    std::ifstream ifs(p, std::ios::binary);
    if (ifs.is_open()) {
        std::ostringstream ss;
        ss << ifs.rdbuf();
        DesktopDeckConfig cfg;
        if (parseStreamDeckSyncJson(ss.str(), cfg)) return cfg;
    }
    // Seamless fallback to legacy apexpad_deck.json if sfr_deck.json does not exist yet
    if (path.empty()) {
        const std::size_t pos = p.rfind("sfr_deck.json");
        if (pos != std::string::npos) {
            std::string legacy = p.substr(0, pos) + "apexpad_deck.json";
            std::ifstream lifs(legacy, std::ios::binary);
            if (lifs.is_open()) {
                std::ostringstream ss;
                ss << lifs.rdbuf();
                DesktopDeckConfig cfg;
                if (parseStreamDeckSyncJson(ss.str(), cfg)) {
                    saveDesktopDeck(cfg, p);
                    return cfg;
                }
            }
        }
    }
    return defaultDesktopDeck();
}

bool ConfigBackupManager::saveDesktopDeck(const DesktopDeckConfig& deck, const std::string& path) {
    const std::string p = path.empty() ? defaultDeckFilePath() : path;
    std::ofstream ofs(p, std::ios::binary | std::ios::trunc);
    if (!ofs.is_open()) return false;
    ofs << serializeStreamDeckSyncJson(deck) << "\n";
    return true;
}

bool ConfigBackupManager::promptExportBundleDialog(HWND ownerHwnd,
                                                   const DesktopBackupBundle& bundle,
                                                   std::string& outPath) {
    wchar_t fileBuf[MAX_PATH] = L"SFR_Backup.sfr";
    OPENFILENAMEW ofn = {};
    ofn.lStructSize = sizeof(ofn);
    ofn.hwndOwner   = ownerHwnd;
    ofn.lpstrFilter = L"SFR Backup (*.sfr;*.apexpad)\0*.sfr;*.apexpad\0JSON Files (*.json)\0*.json\0All Files (*.*)\0*.*\0";
    ofn.lpstrFile   = fileBuf;
    ofn.nMaxFile    = MAX_PATH;
    ofn.lpstrDefExt = L"sfr";
    ofn.Flags       = OFN_OVERWRITEPROMPT | OFN_PATHMUSTEXIST;
    if (!GetSaveFileNameW(&ofn)) return false;

    outPath = wideToUtf8Str(fileBuf);
    std::ofstream ofs(outPath, std::ios::binary | std::ios::trunc);
    if (!ofs.is_open()) return false;
    ofs << serializeBundleJson(bundle);
    return ofs.good();
}

bool ConfigBackupManager::promptImportBundleDialog(HWND ownerHwnd,
                                                   DesktopBackupBundle& outBundle,
                                                   std::string& outPath) {
    wchar_t fileBuf[MAX_PATH] = {};
    OPENFILENAMEW ofn = {};
    ofn.lStructSize = sizeof(ofn);
    ofn.hwndOwner   = ownerHwnd;
    ofn.lpstrFilter = L"SFR Backup (*.sfr;*.apexpad;*.json)\0*.sfr;*.apexpad;*.json\0All Files (*.*)\0*.*\0";
    ofn.lpstrFile   = fileBuf;
    ofn.nMaxFile    = MAX_PATH;
    ofn.Flags       = OFN_FILEMUSTEXIST | OFN_PATHMUSTEXIST;
    if (!GetOpenFileNameW(&ofn)) return false;

    outPath = wideToUtf8Str(fileBuf);
    std::ifstream ifs(outPath, std::ios::binary);
    if (!ifs.is_open()) return false;
    std::ostringstream ss;
    ss << ifs.rdbuf();
    return parseBundleJson(ss.str(), outBundle);
}

std::vector<std::vector<uint8_t>> ConfigBackupManager::chunkConfigSyncUtf8(const std::string& utf8,
                                                                           uint8_t clientId,
                                                                           uint16_t transferId,
                                                                           uint16_t flags) {
    std::vector<std::vector<uint8_t>> out;
    if (utf8.empty()) return out;

    const std::size_t totalBytes = std::min<std::size_t>(utf8.size(), kConfigSyncMaxTotalBytes);
    const uint16_t totalChunks = static_cast<uint16_t>(
        (totalBytes + kConfigSyncMaxChunkPayload - 1) / kConfigSyncMaxChunkPayload);
    if (totalChunks == 0 || totalChunks > kConfigSyncMaxChunks) return out;

    out.reserve(totalChunks);
    for (uint16_t i = 0; i < totalChunks; ++i) {
        const std::size_t offset = static_cast<std::size_t>(i) * kConfigSyncMaxChunkPayload;
        const uint16_t chunkLen = static_cast<uint16_t>(
            std::min<std::size_t>(kConfigSyncMaxChunkPayload, totalBytes - offset));
        std::vector<uint8_t> pkt(sizeof(ConfigSyncChunkHeader) + chunkLen);
        ConfigSyncChunkHeader hdr = {};
        hdr.packet_type  = kPacketTypeConfigSync;
        hdr.client_id    = clientId;
        hdr.transfer_id  = transferId;
        hdr.chunk_index  = i;
        hdr.total_chunks = totalChunks;
        hdr.payload_len  = chunkLen;
        hdr.flags        = flags;
        std::memcpy(pkt.data(), &hdr, sizeof(hdr));
        std::memcpy(pkt.data() + sizeof(hdr), utf8.data() + offset, chunkLen);
        out.push_back(std::move(pkt));
    }
    return out;
}

void ConfigSyncReassembler::reset() {
    activeTransferId_    = 0;
    activeTotalChunks_   = 0;
    activeFlags_         = 0;
    receivedCount_       = 0;
    completedTransferId_ = 0;
    hasCompleted_        = false;
    gotMask_.clear();
    chunks_.clear();
}

bool ConfigSyncReassembler::feedChunk(const uint8_t* raw,
                                      std::size_t rawLen,
                                      std::string& outUtf8,
                                      uint16_t& outFlags,
                                      bool& outWasDuplicate) {
    outWasDuplicate = false;
    if (!raw || rawLen < sizeof(ConfigSyncChunkHeader)) return false;
    ConfigSyncChunkHeader hdr = {};
    std::memcpy(&hdr, raw, sizeof(hdr));
    if (hdr.packet_type != kPacketTypeConfigSync) return false;
    if (hdr.total_chunks == 0 || hdr.total_chunks > kConfigSyncMaxChunks) return false;
    if (hdr.chunk_index >= hdr.total_chunks) return false;
    if (hdr.payload_len > kConfigSyncMaxChunkPayload) return false;
    if (rawLen != sizeof(ConfigSyncChunkHeader) + hdr.payload_len) return false;

    if (hasCompleted_ && hdr.transfer_id == completedTransferId_) {
        outWasDuplicate = true;
        return false;
    }

    if (hdr.transfer_id != activeTransferId_ || hdr.total_chunks != activeTotalChunks_) {
        activeTransferId_  = hdr.transfer_id;
        activeTotalChunks_ = hdr.total_chunks;
        activeFlags_       = hdr.flags;
        receivedCount_     = 0;
        gotMask_.assign(hdr.total_chunks, false);
        chunks_.assign(hdr.total_chunks, {});
    }

    if (gotMask_[hdr.chunk_index]) {
        outWasDuplicate = true;
        return false;
    }

    gotMask_[hdr.chunk_index] = true;
    chunks_[hdr.chunk_index].assign(raw + sizeof(ConfigSyncChunkHeader), raw + rawLen);
    ++receivedCount_;

    if (receivedCount_ == activeTotalChunks_) {
        std::size_t totalSize = 0;
        for (const auto& c : chunks_) totalSize += c.size();
        if (totalSize > kConfigSyncMaxTotalBytes) {
            reset();
            return false;
        }
        outUtf8.clear();
        outUtf8.reserve(totalSize);
        for (const auto& c : chunks_) {
            outUtf8.append(reinterpret_cast<const char*>(c.data()), c.size());
        }
        outFlags             = activeFlags_;
        completedTransferId_ = activeTransferId_;
        hasCompleted_        = true;
        activeTransferId_    = 0;
        activeTotalChunks_   = 0;
        receivedCount_       = 0;
        gotMask_.clear();
        chunks_.clear();
        return true;
    }
    return false;
}

} // namespace apexpad
