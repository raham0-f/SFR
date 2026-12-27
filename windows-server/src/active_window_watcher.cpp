#include "active_window_watcher.h"

#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>

#include <algorithm>
#include <cctype>
#include <cstring>
#include <fstream>
#include <set>
#include <sstream>

namespace apexpad {

namespace {

std::string wideToUtf8(const std::wstring& ws) {
    if (ws.empty()) return {};
    const int needed = WideCharToMultiByte(CP_UTF8, 0, ws.data(), static_cast<int>(ws.size()),
                                           nullptr, 0, nullptr, nullptr);
    if (needed <= 0) return {};
    std::string out(static_cast<std::size_t>(needed), '\0');
    WideCharToMultiByte(CP_UTF8, 0, ws.data(), static_cast<int>(ws.size()),
                        out.data(), needed, nullptr, nullptr);
    return out;
}

std::string jsonEscape(const std::string& s) {
    std::string out;
    out.reserve(s.size() + 8);
    for (char c : s) {
        switch (c) {
            case '\"': out += "\\\""; break;
            case '\\': out += "\\\\"; break;
            case '\n': out += "\\n";  break;
            case '\r': out += "\\r";  break;
            case '\t': out += "\\t";  break;
            default:
                if (static_cast<unsigned char>(c) >= 0x20) out.push_back(c);
                break;
        }
    }
    return out;
}

bool extractJsonString(const std::string& obj, const std::string& key, std::string& out) {
    const std::string needle = "\"" + key + "\"";
    std::size_t pos = obj.find(needle);
    if (pos == std::string::npos) return false;
    pos = obj.find(':', pos + needle.size());
    if (pos == std::string::npos) return false;
    pos = obj.find('\"', pos + 1);
    if (pos == std::string::npos) return false;
    ++pos;
    std::string val;
    while (pos < obj.size()) {
        char c = obj[pos++];
        if (c == '\\' && pos < obj.size()) {
            char esc = obj[pos++];
            switch (esc) {
                case '\"': val.push_back('\"'); break;
                case '\\': val.push_back('\\'); break;
                case 'n':  val.push_back('\n'); break;
                case 'r':  val.push_back('\r'); break;
                case 't':  val.push_back('\t'); break;
                default:   val.push_back(esc);  break;
            }
        } else if (c == '\"') {
            out = std::move(val);
            return true;
        } else {
            val.push_back(c);
        }
    }
    return false;
}

bool extractJsonInt(const std::string& obj, const std::string& key, int& out) {
    const std::string needle = "\"" + key + "\"";
    std::size_t pos = obj.find(needle);
    if (pos == std::string::npos) return false;
    pos = obj.find(':', pos + needle.size());
    if (pos == std::string::npos) return false;
    ++pos;
    while (pos < obj.size() && std::isspace(static_cast<unsigned char>(obj[pos]))) ++pos;
    if (pos >= obj.size()) return false;
    char* endPtr = nullptr;
    long v = std::strtol(obj.c_str() + pos, &endPtr, 10);
    if (endPtr == obj.c_str() + pos) return false;
    out = static_cast<int>(v);
    return true;
}

bool extractJsonBool(const std::string& obj, const std::string& key, bool& out) {
    const std::string needle = "\"" + key + "\"";
    std::size_t pos = obj.find(needle);
    if (pos == std::string::npos) return false;
    pos = obj.find(':', pos + needle.size());
    if (pos == std::string::npos) return false;
    ++pos;
    while (pos < obj.size() && std::isspace(static_cast<unsigned char>(obj[pos]))) ++pos;
    if (obj.compare(pos, 4, "true") == 0) { out = true; return true; }
    if (obj.compare(pos, 5, "false") == 0) { out = false; return true; }
    return false;
}

std::string basenameFromWidePath(const std::wstring& fullPath) {
    const std::size_t slash = fullPath.find_last_of(L"\\/");
    const std::wstring base = (slash == std::wstring::npos) ? fullPath : fullPath.substr(slash + 1);
    return wideToUtf8(base);
}

BOOL CALLBACK enumVisibleWindowsProc(HWND hwnd, LPARAM lParam) {
    auto* exeSet = reinterpret_cast<std::set<std::string>*>(lParam);
    if (!IsWindowVisible(hwnd)) return TRUE;
    if (GetWindowTextLengthW(hwnd) <= 0) return TRUE;

    DWORD pid = 0;
    GetWindowThreadProcessId(hwnd, &pid);
    if (pid == 0) return TRUE;

    HANDLE hProc = OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, FALSE, pid);
    if (!hProc) return TRUE;

    wchar_t pathBuf[MAX_PATH] = {};
    DWORD len = MAX_PATH;
    if (QueryFullProcessImageNameW(hProc, 0, pathBuf, &len) && len > 0) {
        std::string exe = basenameFromWidePath(std::wstring(pathBuf, len));
        if (!exe.empty()) {
            exeSet->insert(exe);
        }
    }
    CloseHandle(hProc);
    return TRUE;
}

} // namespace

ActiveWindowWatcher::~ActiveWindowWatcher() {
    stop();
}

std::string ActiveWindowWatcher::toLowerAscii(std::string s) {
    for (char& c : s) {
        c = static_cast<char>(std::tolower(static_cast<unsigned char>(c)));
    }
    return s;
}

std::wstring ActiveWindowWatcher::defaultConfigPathBesideExe() {
    wchar_t buf[MAX_PATH] = {};
    const DWORD n = GetModuleFileNameW(nullptr, buf, MAX_PATH);
    std::wstring exePath(buf, n);
    const std::size_t slash = exePath.find_last_of(L"\\/");
    std::wstring dir = (slash == std::wstring::npos) ? L"." : exePath.substr(0, slash);
    return dir + L"\\auto_profile_rules.json";
}

std::vector<AutoProfileRule> ActiveWindowWatcher::defaultRules() {
    return {
        {"F1_24.exe",    kHintModeRacing,   kEmuModeXbox360, "F1 Sim", true},
        {"F1_23.exe",    kHintModeRacing,   kEmuModeXbox360, "F1 Sim", true},
        {"F1_22.exe",    kHintModeRacing,   kEmuModeXbox360, "F1 Sim", true},
        {"chrome.exe",   kHintModeTrackpad, kEmuModeKeep,    "",       false},
        {"msedge.exe",   kHintModeTrackpad, kEmuModeKeep,    "",       false},
        {"explorer.exe", kHintModeTrackpad, kEmuModeKeep,    "",       false}
    };
}

bool ActiveWindowWatcher::matchRuleForExe(const std::vector<AutoProfileRule>& rules,
                                          const std::string& exeName,
                                          AutoProfileRule& outMatched) {
    if (exeName.empty()) return false;
    const std::string target = toLowerAscii(exeName);
    for (const auto& r : rules) {
        if (!r.enabled || r.processExe.empty()) continue;
        if (toLowerAscii(r.processExe) == target) {
            outMatched = r;
            return true;
        }
    }
    return false;
}

ActiveProfileHintPacket ActiveWindowWatcher::buildHintPacket(const AutoProfileRule& rule) noexcept {
    ActiveProfileHintPacket pkt = {};
    pkt.packet_type    = kPacketTypeProfileHint;
    pkt.target_mode    = rule.targetMode;
    pkt.emulation_mode = rule.emulationMode;
    pkt.flags          = kProfileHintFlagAutoSwitch;
    if (!rule.profileName.empty()) {
        std::strncpy(pkt.profile_name, rule.profileName.c_str(), sizeof(pkt.profile_name) - 1);
        pkt.profile_name[sizeof(pkt.profile_name) - 1] = '\0';
    }
    return pkt;
}

std::string ActiveWindowWatcher::serializeRulesJson(bool enabled, const std::vector<AutoProfileRule>& rules) {
    std::ostringstream oss;
    oss << "{\n";
    oss << "  \"enabled\": " << (enabled ? "true" : "false") << ",\n";
    oss << "  \"rules\": [\n";
    for (std::size_t i = 0; i < rules.size(); ++i) {
        const auto& r = rules[i];
        oss << "    { \"processExe\": \"" << jsonEscape(r.processExe)
            << "\", \"targetMode\": " << static_cast<int>(r.targetMode)
            << ", \"emulationMode\": " << static_cast<int>(r.emulationMode)
            << ", \"profileName\": \"" << jsonEscape(r.profileName)
            << "\", \"enabled\": " << (r.enabled ? "true" : "false")
            << " }" << (i + 1 < rules.size() ? "," : "") << "\n";
    }
    oss << "  ]\n";
    oss << "}\n";
    return oss.str();
}

bool ActiveWindowWatcher::parseRulesJson(const std::string& json,
                                         bool& outEnabled,
                                         std::vector<AutoProfileRule>& outRules) {
    outRules.clear();
    bool en = true;
    if (extractJsonBool(json, "enabled", en)) {
        outEnabled = en;
    }

    const std::size_t arrPos = json.find("\"rules\"");
    if (arrPos == std::string::npos) return false;
    const std::size_t bracketStart = json.find('[', arrPos);
    const std::size_t bracketEnd   = json.rfind(']');
    if (bracketStart == std::string::npos || bracketEnd == std::string::npos || bracketEnd <= bracketStart) {
        return false;
    }

    std::size_t cursor = bracketStart + 1;
    while (cursor < bracketEnd) {
        const std::size_t objStart = json.find('{', cursor);
        if (objStart == std::string::npos || objStart >= bracketEnd) break;
        const std::size_t objEnd = json.find('}', objStart + 1);
        if (objEnd == std::string::npos || objEnd > bracketEnd) break;

        const std::string obj = json.substr(objStart, objEnd - objStart + 1);
        AutoProfileRule rule;
        if (extractJsonString(obj, "processExe", rule.processExe) && !rule.processExe.empty()) {
            int tm = 0, em = 0;
            if (extractJsonInt(obj, "targetMode", tm) && tm >= 0 && tm <= 6) {
                rule.targetMode = static_cast<uint8_t>(tm);
            }
            if (extractJsonInt(obj, "emulationMode", em) && em >= 0 && em <= 2) {
                rule.emulationMode = static_cast<uint8_t>(em);
            }
            (void)extractJsonString(obj, "profileName", rule.profileName);
            bool rEn = true;
            if (extractJsonBool(obj, "enabled", rEn)) {
                rule.enabled = rEn;
            }
            outRules.push_back(std::move(rule));
        }
        cursor = objEnd + 1;
    }
    return true;
}

std::vector<std::string> ActiveWindowWatcher::listRunningWindowExecutables() {
    std::set<std::string> exeSet;
    EnumWindows(&enumVisibleWindowsProc, reinterpret_cast<LPARAM>(&exeSet));
    return std::vector<std::string>(exeSet.begin(), exeSet.end());
}

std::string ActiveWindowWatcher::queryForegroundProcessExe() {
    HWND fg = GetForegroundWindow();
    if (!fg) return {};
    DWORD pid = 0;
    GetWindowThreadProcessId(fg, &pid);
    if (pid == 0) return {};

    HANDLE hProc = OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, FALSE, pid);
    if (!hProc) return {};

    wchar_t pathBuf[MAX_PATH] = {};
    DWORD len = MAX_PATH;
    std::string exe;
    if (QueryFullProcessImageNameW(hProc, 0, pathBuf, &len) && len > 0) {
        exe = basenameFromWidePath(std::wstring(pathBuf, len));
    }
    CloseHandle(hProc);
    return exe;
}

void ActiveWindowWatcher::start(const std::wstring& configPath, HintCallback callback) {
    stop();
    configPath_ = configPath.empty() ? defaultConfigPathBesideExe() : configPath;
    callback_   = std::move(callback);

    if (!loadConfigFromDisk()) {
        std::lock_guard<std::mutex> lk(rulesMtx_);
        rules_ = defaultRules();
        saveConfigToDisk();
    }

    running_.store(true, std::memory_order_release);
    worker_ = std::thread([this]() { workerLoop(); });
}

void ActiveWindowWatcher::stop() {
    if (!running_.exchange(false, std::memory_order_acq_rel)) return;
    if (worker_.joinable()) {
        worker_.join();
    }
}

void ActiveWindowWatcher::setEnabled(bool enabled) noexcept {
    enabled_.store(enabled, std::memory_order_release);
    {
        std::lock_guard<std::mutex> lk(rulesMtx_);
        lastEmittedKey_.clear();
        saveConfigToDisk();
    }
}

std::vector<AutoProfileRule> ActiveWindowWatcher::getRules() const {
    std::lock_guard<std::mutex> lk(rulesMtx_);
    return rules_;
}

void ActiveWindowWatcher::setRules(std::vector<AutoProfileRule> rules, bool saveToDisk) {
    std::lock_guard<std::mutex> lk(rulesMtx_);
    rules_ = std::move(rules);
    lastEmittedKey_.clear();
    if (saveToDisk) saveConfigToDisk();
}

void ActiveWindowWatcher::addOrUpdateRule(const AutoProfileRule& rule, bool saveToDisk) {
    if (rule.processExe.empty()) return;
    std::lock_guard<std::mutex> lk(rulesMtx_);
    const std::string key = toLowerAscii(rule.processExe);
    bool updated = false;
    for (auto& existing : rules_) {
        if (toLowerAscii(existing.processExe) == key) {
            existing = rule;
            updated = true;
            break;
        }
    }
    if (!updated) {
        rules_.push_back(rule);
    }
    lastEmittedKey_.clear();
    if (saveToDisk) saveConfigToDisk();
}

void ActiveWindowWatcher::removeRuleByIndex(std::size_t index, bool saveToDisk) {
    std::lock_guard<std::mutex> lk(rulesMtx_);
    if (index < rules_.size()) {
        rules_.erase(rules_.begin() + static_cast<std::ptrdiff_t>(index));
        lastEmittedKey_.clear();
        if (saveToDisk) saveConfigToDisk();
    }
}

std::string ActiveWindowWatcher::lastForegroundExe() const {
    std::lock_guard<std::mutex> lk(rulesMtx_);
    return lastFgExe_;
}

bool ActiveWindowWatcher::loadConfigFromDisk() {
    if (configPath_.empty()) return false;
    HANDLE hFile = CreateFileW(configPath_.c_str(), GENERIC_READ, FILE_SHARE_READ,
                               nullptr, OPEN_EXISTING, FILE_ATTRIBUTE_NORMAL, nullptr);
    if (hFile == INVALID_HANDLE_VALUE) return false;

    DWORD sz = GetFileSize(hFile, nullptr);
    if (sz == INVALID_FILE_SIZE || sz == 0 || sz > 262144) {
        CloseHandle(hFile);
        return false;
    }
    std::string content(sz, '\0');
    DWORD read = 0;
    const BOOL ok = ReadFile(hFile, content.data(), sz, &read, nullptr);
    CloseHandle(hFile);
    if (!ok || read == 0) return false;
    content.resize(read);

    bool en = true;
    std::vector<AutoProfileRule> parsed;
    if (!parseRulesJson(content, en, parsed)) return false;

    enabled_.store(en, std::memory_order_release);
    std::lock_guard<std::mutex> lk(rulesMtx_);
    rules_ = std::move(parsed);
    return true;
}

bool ActiveWindowWatcher::saveConfigToDisk() const {
    if (configPath_.empty()) return false;
    const std::string json = serializeRulesJson(enabled_.load(std::memory_order_acquire), rules_);
    HANDLE hFile = CreateFileW(configPath_.c_str(), GENERIC_WRITE, 0, nullptr,
                               CREATE_ALWAYS, FILE_ATTRIBUTE_NORMAL, nullptr);
    if (hFile == INVALID_HANDLE_VALUE) return false;
    DWORD written = 0;
    const BOOL ok = WriteFile(hFile, json.data(), static_cast<DWORD>(json.size()), &written, nullptr);
    CloseHandle(hFile);
    return ok != FALSE && written == json.size();
}

void ActiveWindowWatcher::workerLoop() {
    SetThreadPriority(GetCurrentThread(), THREAD_PRIORITY_BELOW_NORMAL);

    while (running_.load(std::memory_order_acquire)) {
        const std::string fgExe = queryForegroundProcessExe();
        if (!fgExe.empty()) {
            bool shouldEmit = false;
            AutoProfileRule matched = {};
            const bool autoSwitchOn = enabled_.load(std::memory_order_acquire);
            {
                std::lock_guard<std::mutex> lk(rulesMtx_);
                lastFgExe_ = fgExe;
                if (autoSwitchOn && matchRuleForExe(rules_, fgExe, matched)) {
                    const std::string key = toLowerAscii(matched.processExe) + "|" +
                                            std::to_string(matched.targetMode) + "|" +
                                            std::to_string(matched.emulationMode) + "|" +
                                            matched.profileName;
                    if (key != lastEmittedKey_) {
                        lastEmittedKey_ = key;
                        shouldEmit = true;
                    }
                }
            }
            if (shouldEmit && callback_) {
                callback_(buildHintPacket(matched), fgExe);
            }
        }
        // Sleep in small 50ms slices for instant clean shutdown
        for (int i = 0; i < 10 && running_.load(std::memory_order_acquire); ++i) {
            Sleep(50);
        }
    }
}

} // namespace apexpad
