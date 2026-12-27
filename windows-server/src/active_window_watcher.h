#pragma once

#include "protocol.h"

#include <atomic>
#include <cstdint>
#include <functional>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

namespace apexpad {

struct AutoProfileRule {
    std::string processExe;                     // Case-insensitive filename, e.g. "F1_24.exe"
    uint8_t     targetMode    = kHintModeNoChange; // ProfileHintTargetMode (0..6)
    uint8_t     emulationMode = kEmuModeKeep;      // 0=NoChange, 1=DS4, 2=Xbox360
    std::string profileName;                    // Matches Android saved profile name (max 35 UTF-8 bytes)
    bool        enabled       = true;
};

// ============================================================================
// Foreground Windows Application Watcher & Auto-Profile Switcher (Part 4 — v2.3)
//  - Polls GetForegroundWindow() -> QueryFullProcessImageNameW() every 500ms
//    on a low-priority background thread.
//  - Emits ActiveProfileHintPacket (0x0C) ONLY when the matched rule changes.
//  - Persists rules to auto_profile_rules.json alongside apexpad_desktop.exe.
// ============================================================================
class ActiveWindowWatcher {
public:
    using HintCallback = std::function<void(const ActiveProfileHintPacket&, const std::string& matchedExe)>;

    ActiveWindowWatcher() = default;
    ~ActiveWindowWatcher();

    ActiveWindowWatcher(const ActiveWindowWatcher&) = delete;
    ActiveWindowWatcher& operator=(const ActiveWindowWatcher&) = delete;

    void start(const std::wstring& configPath, HintCallback callback);
    void stop();

    void setEnabled(bool enabled) noexcept;
    bool isEnabled() const noexcept { return enabled_.load(std::memory_order_acquire); }

    std::vector<AutoProfileRule> getRules() const;
    void setRules(std::vector<AutoProfileRule> rules, bool saveToDisk = true);
    void addOrUpdateRule(const AutoProfileRule& rule, bool saveToDisk = true);
    void removeRuleByIndex(std::size_t index, bool saveToDisk = true);

    std::string lastForegroundExe() const;

    // Pure testable helpers (used by --self-test and Desktop Rules Dialog)
    static std::vector<AutoProfileRule> defaultRules();
    static bool matchRuleForExe(const std::vector<AutoProfileRule>& rules,
                                const std::string& exeName,
                                AutoProfileRule& outMatched);
    static ActiveProfileHintPacket buildHintPacket(const AutoProfileRule& rule) noexcept;
    static std::string serializeRulesJson(bool enabled, const std::vector<AutoProfileRule>& rules);
    static bool parseRulesJson(const std::string& json,
                               bool& outEnabled,
                               std::vector<AutoProfileRule>& outRules);
    static std::vector<std::string> listRunningWindowExecutables();
    static std::wstring defaultConfigPathBesideExe();

private:
    void workerLoop();
    bool loadConfigFromDisk();
    bool saveConfigToDisk() const;

    static std::string queryForegroundProcessExe();
    static std::string toLowerAscii(std::string s);

    std::wstring         configPath_;
    HintCallback         callback_;
    std::atomic<bool>    running_{false};
    std::atomic<bool>    enabled_{true};
    std::thread          worker_;

    mutable std::mutex           rulesMtx_;
    std::vector<AutoProfileRule> rules_;
    std::string                  lastFgExe_;
    std::string                  lastEmittedKey_;
};

} // namespace apexpad
