#include "macro_executor.h"

#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>
#include <shellapi.h>

#include <algorithm>
#include <cctype>
#include <cstdlib>
#include <cstring>
#include <sstream>

namespace apexpad {

namespace {

std::string trimAscii(std::string s) {
    std::size_t a = 0;
    while (a < s.size() && std::isspace(static_cast<unsigned char>(s[a]))) ++a;
    std::size_t b = s.size();
    while (b > a && std::isspace(static_cast<unsigned char>(s[b - 1]))) --b;
    return s.substr(a, b - a);
}

std::string toUpperAscii(std::string s) {
    for (char& c : s) c = static_cast<char>(std::toupper(static_cast<unsigned char>(c)));
    return s;
}

std::string toLowerAscii(std::string s) {
    for (char& c : s) c = static_cast<char>(std::tolower(static_cast<unsigned char>(c)));
    return s;
}

std::wstring utf8ToWide(const std::string& utf8) {
    if (utf8.empty()) return {};
    const int needed = MultiByteToWideChar(CP_UTF8, 0, utf8.data(), static_cast<int>(utf8.size()), nullptr, 0);
    if (needed <= 0) return {};
    std::wstring out(static_cast<std::size_t>(needed), L'\0');
    MultiByteToWideChar(CP_UTF8, 0, utf8.data(), static_cast<int>(utf8.size()), out.data(), needed);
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

bool extractJsonStr(const std::string& obj, const std::string& key, std::string& out) {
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

INPUT makeScanInput(uint16_t vk, uint16_t scan, bool ext, bool up) noexcept {
    INPUT in = {};
    in.type = INPUT_KEYBOARD;
    // Windows Explorer/Shell hotkeys (Win+D, Win+Shift+S, Win+Tab) require real wVk for Win keys!
    if (vk == VK_LWIN || vk == VK_RWIN) {
        in.ki.wVk     = vk;
        in.ki.wScan   = static_cast<WORD>(MapVirtualKeyW(vk, MAPVK_VK_TO_VSC));
        in.ki.dwFlags = KEYEVENTF_EXTENDEDKEY | (up ? KEYEVENTF_KEYUP : 0u);
    } else if (scan != 0) {
        in.ki.wVk     = 0;
        in.ki.wScan   = scan;
        in.ki.dwFlags = KEYEVENTF_SCANCODE | (ext ? KEYEVENTF_EXTENDEDKEY : 0u) | (up ? KEYEVENTF_KEYUP : 0u);
    } else {
        in.ki.wVk     = vk;
        in.ki.wScan   = static_cast<WORD>(MapVirtualKeyW(vk, MAPVK_VK_TO_VSC));
        in.ki.dwFlags = (ext ? KEYEVENTF_EXTENDEDKEY : 0u) | (up ? KEYEVENTF_KEYUP : 0u);
    }
    return in;
}

} // namespace

MacroExecutor::~MacroExecutor() {
    stop();
}

std::wstring MacroExecutor::defaultAllowlistPathBesideExe() {
    wchar_t buf[MAX_PATH] = {};
    const DWORD n = GetModuleFileNameW(nullptr, buf, MAX_PATH);
    std::wstring exePath(buf, n);
    const std::size_t slash = exePath.find_last_of(L"\\/");
    std::wstring dir = (slash == std::wstring::npos) ? L"." : exePath.substr(0, slash);
    return dir + L"\\macro_allowlist.json";
}

bool MacroExecutor::resolveKeyName(const std::string& name, uint16_t& outVk, uint16_t& outScan, bool& outExt) {
    const std::string u = toUpperAscii(trimAscii(name));
    outExt = false;

    if (u.size() == 1) {
        const char ch = u[0];
        if (ch >= 'A' && ch <= 'Z') {
            static constexpr uint16_t kAlphaScan[26] = {
                0x1E, 0x30, 0x2E, 0x20, 0x12, 0x21, 0x22, 0x23, 0x17, 0x24, 0x25, 0x26, 0x32,
                0x31, 0x18, 0x19, 0x10, 0x13, 0x1F, 0x14, 0x16, 0x2F, 0x11, 0x2D, 0x15, 0x2C
            };
            outVk   = static_cast<uint16_t>(ch);
            outScan = kAlphaScan[ch - 'A'];
            return true;
        }
        if (ch >= '0' && ch <= '9') {
            static constexpr uint16_t kDigitScan[10] = {
                0x0B, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, 0x09, 0x0A
            };
            outVk   = static_cast<uint16_t>(ch);
            outScan = kDigitScan[ch - '0'];
            return true;
        }
    }

    if (u == "LCTRL" || u == "CTRL")   { outVk = VK_LCONTROL; outScan = 0x1D; return true; }
    if (u == "RCTRL")                  { outVk = VK_RCONTROL; outScan = 0x1D; outExt = true; return true; }
    if (u == "LSHIFT" || u == "SHIFT") { outVk = VK_LSHIFT;   outScan = 0x2A; return true; }
    if (u == "RSHIFT")                 { outVk = VK_RSHIFT;   outScan = 0x36; return true; }
    if (u == "LALT" || u == "ALT")     { outVk = VK_LMENU;    outScan = 0x38; return true; }
    if (u == "RALT")                   { outVk = VK_RMENU;    outScan = 0x38; outExt = true; return true; }
    if (u == "LWIN" || u == "WIN")     { outVk = VK_LWIN;     outScan = 0x5B; outExt = true; return true; }
    if (u == "RWIN")                   { outVk = VK_RWIN;     outScan = 0x5C; outExt = true; return true; }
    if (u == "ESC" || u == "ESCAPE")   { outVk = VK_ESCAPE;   outScan = 0x01; return true; }
    if (u == "TAB")                    { outVk = VK_TAB;      outScan = 0x0F; return true; }
    if (u == "ENTER" || u == "RETURN") { outVk = VK_RETURN;   outScan = 0x1C; return true; }
    if (u == "SPACE")                  { outVk = VK_SPACE;    outScan = 0x39; return true; }
    if (u == "BACK" || u == "BKSP")    { outVk = VK_BACK;     outScan = 0x0E; return true; }
    if (u == "DEL" || u == "DELETE")   { outVk = VK_DELETE;   outScan = 0x53; outExt = true; return true; }
    if (u == "UP")                     { outVk = VK_UP;       outScan = 0x48; outExt = true; return true; }
    if (u == "DOWN")                   { outVk = VK_DOWN;     outScan = 0x50; outExt = true; return true; }
    if (u == "LEFT")                   { outVk = VK_LEFT;     outScan = 0x4B; outExt = true; return true; }
    if (u == "RIGHT")                  { outVk = VK_RIGHT;    outScan = 0x4D; outExt = true; return true; }
    if (u == "HOME")                   { outVk = VK_HOME;     outScan = 0x47; outExt = true; return true; }
    if (u == "END")                    { outVk = VK_END;      outScan = 0x4F; outExt = true; return true; }
    if (u == "PGUP")                   { outVk = VK_PRIOR;    outScan = 0x49; outExt = true; return true; }
    if (u == "PGDN")                   { outVk = VK_NEXT;     outScan = 0x51; outExt = true; return true; }

    if (u.size() >= 2 && u[0] == 'F') {
        int fNum = std::atoi(u.c_str() + 1);
        if (fNum >= 1 && fNum <= 10) {
            outVk   = static_cast<uint16_t>(VK_F1 + (fNum - 1));
            outScan = static_cast<uint16_t>(0x3B + (fNum - 1));
            return true;
        }
        if (fNum == 11) { outVk = VK_F11; outScan = 0x57; return true; }
        if (fNum == 12) { outVk = VK_F12; outScan = 0x58; return true; }
    }
    return false;
}

std::vector<TimedMacroStep> MacroExecutor::parseTimedKeySequence(const std::string& spec) {
    std::vector<TimedMacroStep> steps;
    std::size_t start = 0;
    while (start < spec.size() && steps.size() < 64) {
        std::size_t sep = spec.find_first_of(",;\n", start);
        if (sep == std::string::npos) sep = spec.size();
        const std::string token = trimAscii(spec.substr(start, sep - start));
        start = sep + 1;
        if (token.empty()) continue;

        const std::size_t colon = token.find(':');
        if (colon == std::string::npos) continue;
        const std::string op  = toUpperAscii(trimAscii(token.substr(0, colon)));
        const std::string arg = trimAscii(token.substr(colon + 1));
        if (arg.empty()) continue;

        TimedMacroStep step;
        step.rawToken = op + ":" + toUpperAscii(arg);
        if (op == "DELAY_MS" || op == "DELAY") {
            const long ms = std::strtol(arg.c_str(), nullptr, 10);
            step.kind    = TimedMacroStep::Kind::DelayMs;
            step.delayMs = static_cast<uint32_t>(std::clamp<long>(ms, 0, 10000));
            steps.push_back(std::move(step));
        } else {
            uint16_t vk = 0, sc = 0;
            bool ext = false;
            if (!resolveKeyName(arg, vk, sc, ext)) continue;
            if (op == "KEY_DOWN")      step.kind = TimedMacroStep::Kind::KeyDown;
            else if (op == "KEY_UP")   step.kind = TimedMacroStep::Kind::KeyUp;
            else if (op == "KEY_TAP")  step.kind = TimedMacroStep::Kind::KeyTap;
            else continue;
            step.vk       = vk;
            step.scanCode = sc;
            step.extended = ext;
            steps.push_back(std::move(step));
        }
    }
    return steps;
}

bool MacroExecutor::matchAllowlistTarget(const std::vector<MacroAllowlistEntry>& allowlist,
                                         const std::string& requested,
                                         std::string& outResolvedTarget) {
    const std::string req = toLowerAscii(trimAscii(requested));
    if (req.empty()) return false;
    for (const auto& entry : allowlist) {
        if (entry.target.empty()) continue;
        if (toLowerAscii(trimAscii(entry.id)) == req ||
            toLowerAscii(trimAscii(entry.target)) == req) {
            outResolvedTarget = entry.target;
            return true;
        }
    }
    return false;
}

uint8_t MacroExecutor::parseMediaActionToken(const std::string& token) {
    const std::string u = toUpperAscii(trimAscii(token));
    if (u.empty()) return 0;
    // Accept numeric action ID ("4", "8", "15", etc.) or symbolic name
    if (std::isdigit(static_cast<unsigned char>(u[0]))) {
        int id = std::atoi(u.c_str());
        if (id >= 1 && id <= 17) return static_cast<uint8_t>(id);
    }
    if (u == "VOL_UP")             return kRemoteVolUp;
    if (u == "VOL_DOWN")           return kRemoteVolDown;
    if (u == "VOL_MUTE")           return kRemoteVolMute;
    if (u == "PLAY_PAUSE")         return kRemoteMediaPlayPause;
    if (u == "NEXT_TRACK")         return kRemoteMediaNext;
    if (u == "PREV_TRACK")         return kRemoteMediaPrev;
    if (u == "STOP")               return kRemoteMediaStop;
    if (u == "MIC_MUTE")           return kRemoteMicMuteToggle;
    if (u == "SLIDE_NEXT")         return kRemoteSlideNext;
    if (u == "SLIDE_PREV")         return kRemoteSlidePrev;
    if (u == "SLIDE_START")        return kRemoteSlideStart;
    if (u == "SLIDE_START_CURR")   return kRemoteSlideStartCurrent;
    if (u == "SLIDE_EXIT")         return kRemoteSlideExit;
    if (u == "SLIDE_BLACK")        return kRemoteSlideBlackScreen;
    if (u == "SCREENSHOT")         return kRemoteScreenshotClip;
    if (u == "LOCK_PC")            return kRemoteLockPc;
    if (u == "DESKTOP")            return kRemoteToggleDesktop;
    return 0;
}

std::string MacroExecutor::serializeAllowlistJson(const std::vector<MacroAllowlistEntry>& entries) {
    std::ostringstream oss;
    oss << "{\n  \"allowlist\": [\n";
    for (std::size_t i = 0; i < entries.size(); ++i) {
        oss << "    { \"id\": \"" << jsonEscape(entries[i].id)
            << "\", \"target\": \"" << jsonEscape(entries[i].target) << "\" }"
            << (i + 1 < entries.size() ? "," : "") << "\n";
    }
    oss << "  ]\n}\n";
    return oss.str();
}

bool MacroExecutor::parseAllowlistJson(const std::string& json, std::vector<MacroAllowlistEntry>& outEntries) {
    outEntries.clear();
    const std::size_t arrPos = json.find("\"allowlist\"");
    if (arrPos == std::string::npos) return false;
    const std::size_t start = json.find('[', arrPos);
    const std::size_t end   = json.rfind(']');
    if (start == std::string::npos || end == std::string::npos || end <= start) return false;

    std::size_t cur = start + 1;
    while (cur < end) {
        const std::size_t objStart = json.find('{', cur);
        if (objStart == std::string::npos || objStart >= end) break;
        const std::size_t objEnd = json.find('}', objStart + 1);
        if (objEnd == std::string::npos || objEnd > end) break;
        const std::string obj = json.substr(objStart, objEnd - objStart + 1);
        MacroAllowlistEntry e;
        if (extractJsonStr(obj, "id", e.id) && extractJsonStr(obj, "target", e.target) && !e.target.empty()) {
            outEntries.push_back(std::move(e));
        }
        cur = objEnd + 1;
    }
    return true;
}

void MacroExecutor::start(const std::wstring& allowlistPath,
                          MediaHandler* mediaHandler,
                          LogCallback logCb) {
    stop();
    allowlistPath_ = allowlistPath.empty() ? defaultAllowlistPathBesideExe() : allowlistPath;
    mediaHandler_  = mediaHandler;
    logCb_         = std::move(logCb);

    if (!loadAllowlistFromDisk()) {
        std::lock_guard<std::mutex> lk(allowMtx_);
        // Safe local defaults only — user can add custom local apps/URLs in Desktop GUI!
        allowlist_ = {
            {"notepad",    "notepad.exe"},
            {"calculator", "calc.exe"},
            {"taskmgr",    "taskmgr.exe"}
        };
        saveAllowlistToDisk();
    }

    cancelCurrent_.store(false, std::memory_order_release);
    running_.store(true, std::memory_order_release);
    worker_ = std::thread([this]() { workerLoop(); });
}

void MacroExecutor::stop() {
    cancelCurrent_.store(true, std::memory_order_release);
    if (!running_.exchange(false, std::memory_order_acq_rel)) return;
    {
        std::lock_guard<std::mutex> lk(queueMtx_);
        taskQueue_.clear();
    }
    queueCv_.notify_all();
    if (worker_.joinable()) {
        worker_.join();
    }
}

bool MacroExecutor::checkDuplicate(uint8_t clientId, uint16_t seqNum, uint64_t nowMs) noexcept {
    if (clientId == 0) return false;
    std::lock_guard<std::mutex> lk(dedupMtx_);

    ClientDedupState* st = nullptr;
    ClientDedupState* freeSlot = nullptr;
    for (auto& c : dedupClients_) {
        if (c.active && c.clientId == clientId) { st = &c; break; }
        if (!c.active && !freeSlot) freeSlot = &c;
    }
    if (!st) {
        st = freeSlot ? freeSlot : &dedupClients_[0];
        *st = {};
        st->active   = true;
        st->clientId = clientId;
    }
    if (st->count > 0 && nowMs >= st->lastMs && (nowMs - st->lastMs) > 5000) {
        st->count = 0;
        st->head  = 0;
    }
    st->lastMs = nowMs;

    for (uint8_t i = 0; i < st->count; ++i) {
        if (st->seenSeqs[i] == seqNum) return true;
    }
    st->seenSeqs[st->head] = seqNum;
    st->head = static_cast<uint8_t>((st->head + 1) % kDedupSize);
    if (st->count < kDedupSize) ++st->count;
    return false;
}

uint8_t MacroExecutor::handlePacket(const ActionMacroHeader& hdr,
                                    const char* payloadUtf8,
                                    uint64_t nowMs,
                                    bool& outWasDuplicate) {
    outWasDuplicate = checkDuplicate(hdr.client_id, hdr.seq_num, nowMs);
    if (outWasDuplicate) {
        return kMacroAckFlagAccepted;
    }

    const std::size_t safeLen = std::min<std::size_t>(hdr.payload_len, kMacroMaxPayloadBytes);
    std::string payload = (payloadUtf8 && safeLen > 0) ? std::string(payloadUtf8, safeLen) : std::string();

    if (hdr.action_type == kMacroLaunchAppOrUrl) {
        std::string resolved;
        {
            std::lock_guard<std::mutex> lk(allowMtx_);
            if (!matchAllowlistTarget(allowlist_, payload, resolved)) {
                blockedCount_.fetch_add(1, std::memory_order_relaxed);
                emitLog("Blocked non-allowlisted launcher macro: \"" + payload + "\"");
                return kMacroAckFlagBlocked;
            }
        }
        payload = std::move(resolved);
    } else if (hdr.action_type < kMacroLaunchAppOrUrl || hdr.action_type > kMacroMediaSystemAction) {
        return kMacroAckFlagBlocked;
    }

    if (dryRun_ && !running_.load(std::memory_order_acquire)) {
        // Synchronous execution path for deterministic unit tests without background thread
        if (hdr.action_type == kMacroTimedKeySequence)      executeTimedKeySequence(payload);
        else if (hdr.action_type == kMacroTypeTextSnippet)  executeTypeTextSnippet(payload);
        else if (hdr.action_type == kMacroMediaSystemAction) executeMediaAction(payload);
        else if (hdr.action_type == kMacroLaunchAppOrUrl)   executeAllowlistedLaunch(payload);
        return kMacroAckFlagAccepted;
    }

    {
        std::lock_guard<std::mutex> lk(queueMtx_);
        if (taskQueue_.size() >= 16) taskQueue_.pop_front();
        taskQueue_.push_back({hdr.action_type, std::move(payload)});
    }
    queueCv_.notify_one();
    return kMacroAckFlagAccepted;
}

void MacroExecutor::workerLoop() {
    while (running_.load(std::memory_order_acquire)) {
        QueuedTask task;
        {
            std::unique_lock<std::mutex> lk(queueMtx_);
            queueCv_.wait(lk, [this]() {
                return !running_.load(std::memory_order_acquire) || !taskQueue_.empty();
            });
            if (!running_.load(std::memory_order_acquire)) break;
            task = std::move(taskQueue_.front());
            taskQueue_.pop_front();
        }

        cancelCurrent_.store(false, std::memory_order_release);
        switch (task.actionType) {
            case kMacroLaunchAppOrUrl:    executeAllowlistedLaunch(task.payload); break;
            case kMacroTimedKeySequence:  executeTimedKeySequence(task.payload);  break;
            case kMacroTypeTextSnippet:   executeTypeTextSnippet(task.payload);   break;
            case kMacroMediaSystemAction: executeMediaAction(task.payload);       break;
            default: break;
        }
    }
}

void MacroExecutor::injectInputBatch(const INPUT* inputs, UINT count) {
    if (dryRun_ || count == 0) return;
    const UINT sent = SendInput(count, const_cast<INPUT*>(inputs), sizeof(INPUT));
    if (sent == 0 && uipiBlockedCb_) {
        uipiBlockedCb_();
    }
}

void MacroExecutor::releaseHeldMacroKeys(const std::vector<TimedMacroStep>& held) {
    for (auto it = held.rbegin(); it != held.rend(); ++it) {
        if (dryRun_) {
            std::lock_guard<std::mutex> lk(dryRunMtx_);
            dryRunLog_.push_back("AUTO_UP:" + it->rawToken);
        } else {
            INPUT up = makeScanInput(it->vk, it->scanCode, it->extended, true);
            injectInputBatch(&up, 1);
        }
    }
}

void MacroExecutor::executeTimedKeySequence(const std::string& spec) {
    const auto steps = parseTimedKeySequence(spec);
    if (steps.empty()) return;

    std::vector<TimedMacroStep> heldKeys;
    for (const auto& step : steps) {
        if (cancelCurrent_.load(std::memory_order_acquire) || (!dryRun_ && !running_.load(std::memory_order_acquire))) {
            releaseHeldMacroKeys(heldKeys);
            return;
        }

        switch (step.kind) {
            case TimedMacroStep::Kind::KeyDown: {
                if (dryRun_) {
                    std::lock_guard<std::mutex> lk(dryRunMtx_);
                    dryRunLog_.push_back(step.rawToken);
                } else {
                    INPUT in = makeScanInput(step.vk, step.scanCode, step.extended, false);
                    injectInputBatch(&in, 1);
                }
                heldKeys.push_back(step);
                break;
            }
            case TimedMacroStep::Kind::KeyUp: {
                if (dryRun_) {
                    std::lock_guard<std::mutex> lk(dryRunMtx_);
                    dryRunLog_.push_back(step.rawToken);
                } else {
                    INPUT in = makeScanInput(step.vk, step.scanCode, step.extended, true);
                    injectInputBatch(&in, 1);
                }
                for (auto it = heldKeys.begin(); it != heldKeys.end(); ++it) {
                    if (it->vk == step.vk && it->scanCode == step.scanCode) {
                        heldKeys.erase(it);
                        break;
                    }
                }
                break;
            }
            case TimedMacroStep::Kind::KeyTap: {
                if (dryRun_) {
                    std::lock_guard<std::mutex> lk(dryRunMtx_);
                    dryRunLog_.push_back(step.rawToken);
                } else {
                    INPUT batch[2] = {
                        makeScanInput(step.vk, step.scanCode, step.extended, false),
                        makeScanInput(step.vk, step.scanCode, step.extended, true)
                    };
                    injectInputBatch(batch, 2);
                }
                break;
            }
            case TimedMacroStep::Kind::DelayMs: {
                if (dryRun_) {
                    std::lock_guard<std::mutex> lk(dryRunMtx_);
                    dryRunLog_.push_back(step.rawToken);
                } else {
                    uint32_t remaining = step.delayMs;
                    while (remaining > 0 &&
                           !cancelCurrent_.load(std::memory_order_acquire) &&
                           running_.load(std::memory_order_acquire)) {
                        const uint32_t chunk = std::min<uint32_t>(remaining, 25u);
                        Sleep(chunk);
                        remaining -= chunk;
                    }
                }
                break;
            }
        }
    }

    // Fail-safe: automatically release any key left down by an unbalanced user macro
    if (!heldKeys.empty()) {
        releaseHeldMacroKeys(heldKeys);
    }
}

void MacroExecutor::executeTypeTextSnippet(const std::string& utf8) {
    if (utf8.empty()) return;
    if (dryRun_) {
        std::lock_guard<std::mutex> lk(dryRunMtx_);
        dryRunLog_.push_back("TYPE:" + utf8);
        return;
    }

    const std::wstring w = utf8ToWide(utf8);
    for (wchar_t ch : w) {
        if (cancelCurrent_.load(std::memory_order_acquire) || !running_.load(std::memory_order_acquire)) break;
        if (ch == L'\n') {
            INPUT enter[2] = {
                makeScanInput(VK_RETURN, 0x1C, false, false),
                makeScanInput(VK_RETURN, 0x1C, false, true)
            };
            injectInputBatch(enter, 2);
            continue;
        }
        if (ch == L'\r') continue;
        INPUT pair[2] = {};
        pair[0].type       = INPUT_KEYBOARD;
        pair[0].ki.wScan   = static_cast<WORD>(ch);
        pair[0].ki.dwFlags = KEYEVENTF_UNICODE;
        pair[1].type       = INPUT_KEYBOARD;
        pair[1].ki.wScan   = static_cast<WORD>(ch);
        pair[1].ki.dwFlags = KEYEVENTF_UNICODE | KEYEVENTF_KEYUP;
        injectInputBatch(pair, 2);
    }
}

void MacroExecutor::executeMediaAction(const std::string& token) {
    const uint8_t actionId = parseMediaActionToken(token);
    if (actionId == 0) return;
    if (dryRun_) {
        std::lock_guard<std::mutex> lk(dryRunMtx_);
        dryRunLog_.push_back("MEDIA:" + std::to_string(actionId));
        return;
    }
    if (!mediaHandler_) return;
    RemoteActionPacket rp = {};
    rp.packet_type = kPacketTypeRemoteAction;
    rp.client_id   = 0;
    rp.action_id   = actionId;
    uint8_t state  = 0;
    bool dup       = false;
    mediaHandler_->handlePacket(rp, GetTickCount64(), state, dup);
}

void MacroExecutor::executeAllowlistedLaunch(const std::string& target) {
    if (target.empty()) return;
    if (dryRun_) {
        std::lock_guard<std::mutex> lk(dryRunMtx_);
        dryRunLog_.push_back("LAUNCH:" + target);
        return;
    }
    const std::wstring wTarget = utf8ToWide(target);
    ShellExecuteW(nullptr, L"open", wTarget.c_str(), nullptr, nullptr, SW_SHOWNORMAL);
    emitLog("Launched allowlisted macro: " + target);
}

std::vector<MacroAllowlistEntry> MacroExecutor::getAllowlist() const {
    std::lock_guard<std::mutex> lk(allowMtx_);
    return allowlist_;
}

void MacroExecutor::setAllowlist(std::vector<MacroAllowlistEntry> entries, bool saveToDisk) {
    std::lock_guard<std::mutex> lk(allowMtx_);
    allowlist_ = std::move(entries);
    if (saveToDisk) saveAllowlistToDisk();
}

void MacroExecutor::addOrUpdateAllowlistEntry(const MacroAllowlistEntry& entry, bool saveToDisk) {
    if (entry.id.empty() || entry.target.empty()) return;
    std::lock_guard<std::mutex> lk(allowMtx_);
    const std::string key = toLowerAscii(trimAscii(entry.id));
    bool updated = false;
    for (auto& existing : allowlist_) {
        if (toLowerAscii(trimAscii(existing.id)) == key) {
            existing = entry;
            updated = true;
            break;
        }
    }
    if (!updated) allowlist_.push_back(entry);
    if (saveToDisk) saveAllowlistToDisk();
}

void MacroExecutor::removeAllowlistEntry(std::size_t index, bool saveToDisk) {
    std::lock_guard<std::mutex> lk(allowMtx_);
    if (index < allowlist_.size()) {
        allowlist_.erase(allowlist_.begin() + static_cast<std::ptrdiff_t>(index));
        if (saveToDisk) saveAllowlistToDisk();
    }
}

bool MacroExecutor::loadAllowlistFromDisk() {
    if (allowlistPath_.empty()) return false;
    HANDLE hFile = CreateFileW(allowlistPath_.c_str(), GENERIC_READ, FILE_SHARE_READ,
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

    std::vector<MacroAllowlistEntry> parsed;
    if (!parseAllowlistJson(content, parsed)) return false;
    std::lock_guard<std::mutex> lk(allowMtx_);
    allowlist_ = std::move(parsed);
    return true;
}

bool MacroExecutor::saveAllowlistToDisk() const {
    if (allowlistPath_.empty()) return false;
    const std::string json = serializeAllowlistJson(allowlist_);
    HANDLE hFile = CreateFileW(allowlistPath_.c_str(), GENERIC_WRITE, 0, nullptr,
                               CREATE_ALWAYS, FILE_ATTRIBUTE_NORMAL, nullptr);
    if (hFile == INVALID_HANDLE_VALUE) return false;
    DWORD written = 0;
    const BOOL ok = WriteFile(hFile, json.data(), static_cast<DWORD>(json.size()), &written, nullptr);
    CloseHandle(hFile);
    return ok != FALSE && written == json.size();
}

std::vector<std::string> MacroExecutor::takeDryRunExecutedSteps() {
    std::lock_guard<std::mutex> lk(dryRunMtx_);
    auto out = std::move(dryRunLog_);
    dryRunLog_.clear();
    return out;
}

void MacroExecutor::emitLog(const std::string& msg) const {
    if (logCb_) logCb_(msg);
}

} // namespace apexpad
