#pragma once

#include "media_handler.h"
#include "protocol.h"

#include <array>
#include <atomic>
#include <condition_variable>
#include <cstdint>
#include <deque>
#include <functional>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

namespace apexpad {

struct MacroAllowlistEntry {
    std::string id;     // Friendly key or name, e.g. "spotify", "discord", "f1", or exact URL/path
    std::string target; // Local executable path or https:// URL approved by PC user
};

struct TimedMacroStep {
    enum class Kind : uint8_t {
        KeyDown = 0,
        KeyUp   = 1,
        KeyTap  = 2,
        DelayMs = 3
    };

    Kind        kind     = Kind::DelayMs;
    uint16_t    vk       = 0;
    uint16_t    scanCode = 0;
    bool        extended = false;
    uint32_t    delayMs  = 0;
    std::string rawToken;
};

// ============================================================================
// Stream Deck Mini & Timed Action Macro Executor (Part 5 — v2.3)
//  - Dedicated cancellable worker thread so timed macros NEVER block WSAPoll!
//  - SECURITY: LAUNCH_APP_OR_URL executes ONLY entries explicitly configured in
//    the local PC macro_allowlist.json (prevents arbitrary LAN RCE!).
//  - Supports TIMED_KEY_SEQUENCE, TYPE_TEXT_SNIPPET (UTF-16 Unicode), and
//    MEDIA_SYSTEM_ACTION (delegating to MediaHandler).
//  - Per-client 16-entry duplicate suppression ring prevents double-fire on UDP retries.
// ============================================================================
class MacroExecutor {
public:
    using LogCallback = std::function<void(const std::string&)>;

    MacroExecutor() = default;
    ~MacroExecutor();

    MacroExecutor(const MacroExecutor&) = delete;
    MacroExecutor& operator=(const MacroExecutor&) = delete;

    void start(const std::wstring& allowlistPath,
               MediaHandler* mediaHandler,
               LogCallback logCb = nullptr);
    void stop();

    void setDryRun(bool dryRun) noexcept { dryRun_ = dryRun; }
    void setUipiBlockedCallback(std::function<void()> cb) { uipiBlockedCb_ = std::move(cb); }

    // Processes an incoming 0x0A ActionMacroHeader + UTF-8 payload.
    // Returns kMacroAckFlagAccepted or kMacroAckFlagBlocked for immediate 0x0D ACK.
    uint8_t handlePacket(const ActionMacroHeader& hdr,
                         const char* payloadUtf8,
                         uint64_t nowMs,
                         bool& outWasDuplicate);

    // Local PC Allowlist management (thread-safe, persisted to macro_allowlist.json)
    std::vector<MacroAllowlistEntry> getAllowlist() const;
    void setAllowlist(std::vector<MacroAllowlistEntry> entries, bool saveToDisk = true);
    void addOrUpdateAllowlistEntry(const MacroAllowlistEntry& entry, bool saveToDisk = true);
    void removeAllowlistEntry(std::size_t index, bool saveToDisk = true);

    // Pure testable helpers (used by --self-test)
    static std::vector<TimedMacroStep> parseTimedKeySequence(const std::string& spec);
    static bool resolveKeyName(const std::string& name, uint16_t& outVk, uint16_t& outScan, bool& outExt);
    static bool matchAllowlistTarget(const std::vector<MacroAllowlistEntry>& allowlist,
                                     const std::string& requested,
                                     std::string& outResolvedTarget);
    static uint8_t parseMediaActionToken(const std::string& token);
    static std::string serializeAllowlistJson(const std::vector<MacroAllowlistEntry>& entries);
    static bool parseAllowlistJson(const std::string& json, std::vector<MacroAllowlistEntry>& outEntries);
    static std::wstring defaultAllowlistPathBesideExe();

    // Diagnostics for --self-test
    std::vector<std::string> takeDryRunExecutedSteps();
    uint64_t blockedLaunchCount() const noexcept { return blockedCount_.load(std::memory_order_acquire); }

private:
    static constexpr std::size_t kDedupSize = 16;

    struct ClientDedupState {
        bool     active   = false;
        uint8_t  clientId = 0;
        uint64_t lastMs   = 0;
        uint8_t  head     = 0;
        uint8_t  count    = 0;
        std::array<uint16_t, kDedupSize> seenSeqs = {};
    };

    struct QueuedTask {
        uint8_t     actionType = 0;
        std::string payload;
    };

    bool checkDuplicate(uint8_t clientId, uint16_t seqNum, uint64_t nowMs) noexcept;
    void workerLoop();
    void executeTimedKeySequence(const std::string& spec);
    void executeTypeTextSnippet(const std::string& utf8);
    void executeMediaAction(const std::string& token);
    void executeAllowlistedLaunch(const std::string& target);
    void injectInputBatch(const INPUT* inputs, UINT count);
    void releaseHeldMacroKeys(const std::vector<TimedMacroStep>& held);
    bool loadAllowlistFromDisk();
    bool saveAllowlistToDisk() const;
    void emitLog(const std::string& msg) const;

    std::wstring                     allowlistPath_;
    MediaHandler*                    mediaHandler_ = nullptr;
    LogCallback                      logCb_;
    std::function<void()>            uipiBlockedCb_;
    bool                             dryRun_       = false;

    std::atomic<bool>                running_{false};
    std::atomic<bool>                cancelCurrent_{false};
    std::atomic<uint64_t>            blockedCount_{0};
    std::thread                      worker_;

    std::mutex                       queueMtx_;
    std::condition_variable          queueCv_;
    std::deque<QueuedTask>           taskQueue_;

    mutable std::mutex               allowMtx_;
    std::vector<MacroAllowlistEntry> allowlist_;

    std::mutex                       dedupMtx_;
    std::array<ClientDedupState, kMaxPlayerSlots> dedupClients_ = {};

    std::mutex                       dryRunMtx_;
    std::vector<std::string>         dryRunLog_;
};

} // namespace apexpad
