#pragma once

#include "protocol.h"

#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#include <windows.h>

#include <cstdint>
#include <string>

namespace apexpad {

// ============================================================================
// Single-Instance Guard (Named Mutex + Cross-Instance Window Activation)
// ============================================================================
class SingleInstanceGuard {
public:
    static constexpr const wchar_t* kMutexNameGlobal = L"Global\\ApexPadDesktopSingleInstance";
    static constexpr const wchar_t* kMutexNameLocal  = L"Local\\ApexPadDesktopSingleInstance";
    static constexpr const wchar_t* kShowMsgName     = L"ApexPadDesktopShowExistingWindow_v2";

    SingleInstanceGuard() = default;
    ~SingleInstanceGuard();

    SingleInstanceGuard(const SingleInstanceGuard&) = delete;
    SingleInstanceGuard& operator=(const SingleInstanceGuard&) = delete;

    // Attempts to acquire the single-instance mutex. Returns false if another instance
    // is already running (and signals that existing instance to restore its window).
    bool acquireOrSignalExisting();

    static UINT showWindowMessageId();

private:
    HANDLE mutex_ = nullptr;
};

// ============================================================================
// Bug-Free "Start with Windows (Minimized to Tray)" Registry Manager
// Uses HKCU\Software\Microsoft\Windows\CurrentVersion\Run (never needs UAC).
// ============================================================================
namespace StartupRegistry {
    inline constexpr const wchar_t* kRunSubKey       = L"Software\\Microsoft\\Windows\\CurrentVersion\\Run";
    inline constexpr const wchar_t* kValueName       = L"SfrDesktop";
    inline constexpr const wchar_t* kLegacyValueName = L"ApexPadDesktop";

    std::wstring getCurrentExePath();
    std::wstring formatStartupCommand(const std::wstring& exePath);

    bool isEnabled();
    bool setEnabled(bool enabled);
    // If enabled in registry and the .exe was moved to a new path, repairs/migrates automatically.
    bool repairPathIfMoved();
}

// Persists Dark/Light theme choice in HKCU\Software\SFR (migrates legacy HKCU\Software\ApexPad seamlessly)
namespace ThemeRegistry {
    inline constexpr const wchar_t* kAppSubKey       = L"Software\\SFR";
    inline constexpr const wchar_t* kLegacyAppSubKey = L"Software\\ApexPad";
    inline constexpr const wchar_t* kValueName       = L"LightTheme";

    bool loadLightTheme();
    bool saveLightTheme(bool lightTheme);
}

// ============================================================================
// Zero-PowerShell Environment, Firewall & System ADB Helpers
// (Does NOT bundle adb.exe; detects user's existing PATH / Android SDK adb.exe)
// ============================================================================
struct AdbReverseResult {
    bool        adbFound = false;
    bool        success  = false;
    std::string message;
};

bool checkViGEmBusDriverInstalled();
bool checkFirewallRulePresent(uint16_t port);
bool launchElevatedFirewallAllow(HWND ownerHwnd, uint16_t port);

std::wstring detectSystemAdbPath();
AdbReverseResult runAdbReverseSilent(uint16_t port);

// ============================================================================
// On-Demand UAC ("Run as Administrator") Elevation & Race-Free Handoff Helpers
// Keeps `asInvoker` manifest so Start with Windows (Minimized) never blocks!
// ============================================================================
struct ElevationController {
    bool isElevated          = false;
    bool autoElevateOnType   = true;
    bool declinedThisSession = false;
    bool inFlight            = false;

    bool beginAttempt(ElevationTrigger trigger) noexcept {
        if (isElevated || inFlight) return false;
        switch (trigger) {
            case ElevationTrigger::TypingPassive:
                if (!autoElevateOnType || declinedThisSession) return false;
                break;
            case ElevationTrigger::PhoneRequest:
                // Phone explicitly re-requested Admin elevation (e.g. re-entered Keyboard Mode):
                // re-prompt on laptop even if the user declined an earlier UAC prompt!
                if (!autoElevateOnType) return false;
                break;
            case ElevationTrigger::Manual:
                break;
        }
        inFlight = true;
        return true;
    }

    void onDeclined() noexcept {
        inFlight            = false;
        declinedThisSession = true;
    }

    void onLaunchFailed() noexcept {
        inFlight = false;
    }

    void onSucceeded() noexcept {
        inFlight = true; // Keep locked while current process hands off and exits cleanly
    }
};

struct ElevationLaunchResult {
    bool  started   = false;
    bool  cancelled = false;
    DWORD errorCode = 0;
};

bool isProcessElevated();
bool parseElevateHandoffPid(int argc, const wchar_t* const* argv, DWORD& outParentPid);
std::wstring formatElevateHandoffArgs(DWORD currentPid, bool startMinimized);
bool waitForParentExit(DWORD parentPid, DWORD timeoutMs = 5000);
ElevationLaunchResult launchElevatedSelfHandoff(HWND ownerHwnd, DWORD currentPid, bool startMinimized);

bool copyUtf8ToClipboard(HWND ownerHwnd, const std::string& text);
std::wstring utf8ToWide(const std::string& utf8);
std::string  wideToUtf8(const std::wstring& wide);

} // namespace apexpad
