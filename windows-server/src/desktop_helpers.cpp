#include "desktop_helpers.h"

#include <objbase.h>
#include <shellapi.h>
#include <shlobj.h>

#include <array>
#include <cstring>
#include <vector>

namespace apexpad {

namespace {

std::string runProcessCaptureSilent(const std::wstring& cmdLine, DWORD timeoutMs, DWORD& outExitCode) {
    outExitCode = 1;

    SECURITY_ATTRIBUTES sa = {};
    sa.nLength        = sizeof(sa);
    sa.bInheritHandle = TRUE;

    HANDLE readPipe = nullptr;
    HANDLE writePipe = nullptr;
    if (!CreatePipe(&readPipe, &writePipe, &sa, 0)) {
        return {};
    }
    SetHandleInformation(readPipe, HANDLE_FLAG_INHERIT, 0);

    // Restrict handle inheritance strictly to `writePipe` via PROC_THREAD_ATTRIBUTE_HANDLE_LIST
    // so long-lived child daemons (like adb.exe) can NEVER inherit sockets or mutexes!
    SIZE_T attrSize = 0;
    InitializeProcThreadAttributeList(nullptr, 1, 0, &attrSize);
    std::vector<uint8_t> attrBuf(attrSize);
    auto* attrList = reinterpret_cast<LPPROC_THREAD_ATTRIBUTE_LIST>(attrBuf.data());
    bool hasAttrList = false;
    if (attrSize > 0 && InitializeProcThreadAttributeList(attrList, 1, 0, &attrSize)) {
        HANDLE inheritHandles[1] = {writePipe};
        if (UpdateProcThreadAttribute(attrList, 0, PROC_THREAD_ATTRIBUTE_HANDLE_LIST,
                                      inheritHandles, sizeof(inheritHandles), nullptr, nullptr)) {
            hasAttrList = true;
        } else {
            DeleteProcThreadAttributeList(attrList);
        }
    }

    STARTUPINFOEXW siEx = {};
    siEx.StartupInfo.cb          = hasAttrList ? sizeof(STARTUPINFOEXW) : sizeof(STARTUPINFOW);
    siEx.StartupInfo.dwFlags     = STARTF_USESTDHANDLES | STARTF_USESHOWWINDOW;
    siEx.StartupInfo.wShowWindow = SW_HIDE;
    siEx.StartupInfo.hStdOutput  = writePipe;
    siEx.StartupInfo.hStdError   = writePipe;
    siEx.StartupInfo.hStdInput   = nullptr;
    siEx.lpAttributeList         = hasAttrList ? attrList : nullptr;

    PROCESS_INFORMATION pi = {};
    std::wstring mutableCmd = cmdLine;

    DWORD createFlags = CREATE_NO_WINDOW | (hasAttrList ? EXTENDED_STARTUPINFO_PRESENT : 0);
    BOOL ok = CreateProcessW(
        nullptr,
        mutableCmd.data(),
        nullptr,
        nullptr,
        TRUE,
        createFlags,
        nullptr,
        nullptr,
        &siEx.StartupInfo,
        &pi);

    if (hasAttrList) {
        DeleteProcThreadAttributeList(attrList);
    }

    CloseHandle(writePipe);

    std::string output;
    if (ok) {
        WaitForSingleObject(pi.hProcess, timeoutMs);
        DWORD exitCode = 1;
        if (GetExitCodeProcess(pi.hProcess, &exitCode)) {
            outExitCode = exitCode;
        }

        char buf[512];
        DWORD bytesAvail = 0;
        while (PeekNamedPipe(readPipe, nullptr, 0, nullptr, &bytesAvail, nullptr) && bytesAvail > 0) {
            DWORD bytesRead = 0;
            if (!ReadFile(readPipe, buf, sizeof(buf) - 1, &bytesRead, nullptr) || bytesRead == 0) break;
            buf[bytesRead] = '\0';
            output.append(buf, bytesRead);
            if (output.size() > 4096) break;
        }

        CloseHandle(pi.hThread);
        CloseHandle(pi.hProcess);
    }

    CloseHandle(readPipe);
    return output;
}

bool fileExistsW(const std::wstring& path) {
    if (path.empty()) return false;
    DWORD attr = GetFileAttributesW(path.c_str());
    return attr != INVALID_FILE_ATTRIBUTES && (attr & FILE_ATTRIBUTE_DIRECTORY) == 0;
}

std::wstring getEnvVarW(const wchar_t* name) {
    DWORD needed = GetEnvironmentVariableW(name, nullptr, 0);
    if (needed == 0) return {};
    std::wstring out(needed, L'\0');
    DWORD written = GetEnvironmentVariableW(name, out.data(), needed);
    out.resize(written);
    return out;
}

} // namespace

// ============================================================================
// String Conversions & Clipboard
// ============================================================================

std::wstring utf8ToWide(const std::string& utf8) {
    if (utf8.empty()) return {};
    int needed = MultiByteToWideChar(CP_UTF8, 0, utf8.data(), static_cast<int>(utf8.size()), nullptr, 0);
    if (needed <= 0) return {};
    std::wstring out(static_cast<std::size_t>(needed), L'\0');
    MultiByteToWideChar(CP_UTF8, 0, utf8.data(), static_cast<int>(utf8.size()), out.data(), needed);
    return out;
}

std::string wideToUtf8(const std::wstring& wide) {
    if (wide.empty()) return {};
    int needed = WideCharToMultiByte(CP_UTF8, 0, wide.data(), static_cast<int>(wide.size()), nullptr, 0, nullptr, nullptr);
    if (needed <= 0) return {};
    std::string out(static_cast<std::size_t>(needed), '\0');
    WideCharToMultiByte(CP_UTF8, 0, wide.data(), static_cast<int>(wide.size()), out.data(), needed, nullptr, nullptr);
    return out;
}

namespace ThemeRegistry {

bool loadLightTheme() {
    auto readFrom = [](const wchar_t* subKey, bool& outLight) -> bool {
        HKEY hKey = nullptr;
        if (RegOpenKeyExW(HKEY_CURRENT_USER, subKey, 0, KEY_READ, &hKey) != ERROR_SUCCESS) {
            return false;
        }
        DWORD val = 0;
        DWORD sz  = sizeof(val);
        DWORD typ = 0;
        const LSTATUS st = RegQueryValueExW(hKey, kValueName, nullptr, &typ,
                                            reinterpret_cast<LPBYTE>(&val), &sz);
        RegCloseKey(hKey);
        if (st == ERROR_SUCCESS && typ == REG_DWORD) {
            outLight = (val != 0);
            return true;
        }
        return false;
    };

    bool light = false;
    if (readFrom(kAppSubKey, light)) return light;
    // Graceful migration from legacy HKCU\Software\ApexPad
    if (readFrom(kLegacyAppSubKey, light)) {
        (void)saveLightTheme(light);
        return light;
    }
    return false; // Default Dark (Anodized Obsidian)
}

bool saveLightTheme(bool lightTheme) {
    HKEY hKey = nullptr;
    if (RegCreateKeyExW(HKEY_CURRENT_USER, kAppSubKey, 0, nullptr, 0,
                        KEY_SET_VALUE, nullptr, &hKey, nullptr) != ERROR_SUCCESS) {
        return false;
    }
    const DWORD val = lightTheme ? 1u : 0u;
    const LSTATUS st = RegSetValueExW(hKey, kValueName, 0, REG_DWORD,
                                      reinterpret_cast<const BYTE*>(&val), sizeof(val));
    RegCloseKey(hKey);
    return st == ERROR_SUCCESS;
}

} // namespace ThemeRegistry

bool copyUtf8ToClipboard(HWND ownerHwnd, const std::string& text) {
    std::wstring w = utf8ToWide(text);
    if (!OpenClipboard(ownerHwnd)) return false;
    EmptyClipboard();
    const std::size_t bytes = (w.size() + 1) * sizeof(wchar_t);
    HGLOBAL mem = GlobalAlloc(GMEM_MOVEABLE, bytes);
    if (!mem) {
        CloseClipboard();
        return false;
    }
    void* ptr = GlobalLock(mem);
    if (ptr) {
        std::memcpy(ptr, w.c_str(), bytes);
        GlobalUnlock(mem);
        SetClipboardData(CF_UNICODETEXT, mem);
    } else {
        GlobalFree(mem);
    }
    CloseClipboard();
    return true;
}

// ============================================================================
// SingleInstanceGuard
// ============================================================================

SingleInstanceGuard::~SingleInstanceGuard() {
    if (mutex_) {
        ReleaseMutex(mutex_);
        CloseHandle(mutex_);
        mutex_ = nullptr;
    }
}

UINT SingleInstanceGuard::showWindowMessageId() {
    static const UINT msg = RegisterWindowMessageW(kShowMsgName);
    return msg;
}

bool SingleInstanceGuard::acquireOrSignalExisting() {
    bool alreadyRunning = false;

    mutex_ = CreateMutexW(nullptr, TRUE, kMutexNameGlobal);
    DWORD err = GetLastError();
    if (!mutex_ && err == ERROR_ACCESS_DENIED) {
        // Elevated Admin instance already owns the Global mutex!
        alreadyRunning = true;
    } else if (mutex_ && err == ERROR_ALREADY_EXISTS) {
        alreadyRunning = true;
    } else if (!mutex_) {
        mutex_ = CreateMutexW(nullptr, TRUE, kMutexNameLocal);
        err = GetLastError();
        if ((!mutex_ && err == ERROR_ACCESS_DENIED) || (mutex_ && err == ERROR_ALREADY_EXISTS)) {
            alreadyRunning = true;
        }
    }

    // Secondary cross-elevation check: if an SFR window already exists, never spawn a 2nd instance!
    HWND existing = FindWindowW(L"ApexPadDesktopWndClass", nullptr);
    if (!alreadyRunning && existing != nullptr) {
        alreadyRunning = true;
    }

    if (alreadyRunning) {
        if (mutex_) {
            CloseHandle(mutex_);
            mutex_ = nullptr;
        }
        // Wake the existing tray/minimized instance cleanly to the foreground (allowed through UIPI!)
        const UINT wakeMsg = showWindowMessageId();
        if (existing) {
            PostMessageW(existing, wakeMsg, 0, 0);
        } else {
            PostMessageW(HWND_BROADCAST, wakeMsg, 0, 0);
        }
        return false;
    }
    return true;
}

// ============================================================================
// StartupRegistry (HKCU\Software\Microsoft\Windows\CurrentVersion\Run)
// ============================================================================

namespace StartupRegistry {

std::wstring getCurrentExePath() {
    std::wstring buf(MAX_PATH, L'\0');
    for (;;) {
        DWORD len = GetModuleFileNameW(nullptr, buf.data(), static_cast<DWORD>(buf.size()));
        if (len == 0) return {};
        if (len < buf.size() - 1) {
            buf.resize(len);
            return buf;
        }
        buf.resize(buf.size() * 2);
    }
}

std::wstring formatStartupCommand(const std::wstring& exePath) {
    return L"\"" + exePath + L"\" --minimized";
}

bool isEnabled() {
    HKEY key = nullptr;
    if (RegOpenKeyExW(HKEY_CURRENT_USER, kRunSubKey, 0, KEY_QUERY_VALUE, &key) != ERROR_SUCCESS) {
        return false;
    }
    auto hasVal = [&](const wchar_t* name) -> bool {
        DWORD type = 0, size = 0;
        LONG res = RegQueryValueExW(key, name, nullptr, &type, nullptr, &size);
        return (res == ERROR_SUCCESS) && (type == REG_SZ || type == REG_EXPAND_SZ) && (size > sizeof(wchar_t));
    };
    const bool ok = hasVal(kValueName) || hasVal(kLegacyValueName);
    RegCloseKey(key);
    return ok;
}

bool setEnabled(bool enabled) {
    HKEY key = nullptr;
    LONG openRes = RegCreateKeyExW(
        HKEY_CURRENT_USER, kRunSubKey, 0, nullptr, 0,
        KEY_SET_VALUE | KEY_QUERY_VALUE, nullptr, &key, nullptr);
    if (openRes != ERROR_SUCCESS) return false;

    bool ok = false;
    if (enabled) {
        const std::wstring exePath = getCurrentExePath();
        if (!exePath.empty()) {
            const std::wstring cmd = formatStartupCommand(exePath);
            const DWORD byteLen = static_cast<DWORD>((cmd.size() + 1) * sizeof(wchar_t));
            LONG setRes = RegSetValueExW(
                key, kValueName, 0, REG_SZ,
                reinterpret_cast<const BYTE*>(cmd.c_str()), byteLen);
            ok = (setRes == ERROR_SUCCESS);
            // Clean up legacy ApexPadDesktop entry so there is never a duplicate startup launch
            if (ok) (void)RegDeleteValueW(key, kLegacyValueName);
        }
    } else {
        (void)RegDeleteValueW(key, kLegacyValueName);
        LONG delRes = RegDeleteValueW(key, kValueName);
        if (delRes == ERROR_SUCCESS || delRes == ERROR_FILE_NOT_FOUND) {
            DWORD type = 0, size = 0;
            LONG verify = RegQueryValueExW(key, kValueName, nullptr, &type, nullptr, &size);
            ok = (verify == ERROR_FILE_NOT_FOUND);
        }
    }

    RegCloseKey(key);
    return ok;
}

bool repairPathIfMoved() {
    HKEY key = nullptr;
    if (RegOpenKeyExW(HKEY_CURRENT_USER, kRunSubKey, 0, KEY_QUERY_VALUE | KEY_SET_VALUE, &key) != ERROR_SUCCESS) {
        return false;
    }

    DWORD type = 0;
    DWORD byteSize = 0;
    const wchar_t* foundName = kValueName;
    LONG res = RegQueryValueExW(key, kValueName, nullptr, &type, nullptr, &byteSize);
    if (res != ERROR_SUCCESS || (type != REG_SZ && type != REG_EXPAND_SZ) || byteSize <= sizeof(wchar_t)) {
        // Migrate legacy ApexPadDesktop Run value cleanly to SfrDesktop!
        res = RegQueryValueExW(key, kLegacyValueName, nullptr, &type, nullptr, &byteSize);
        if (res != ERROR_SUCCESS || (type != REG_SZ && type != REG_EXPAND_SZ) || byteSize <= sizeof(wchar_t)) {
            RegCloseKey(key);
            return false;
        }
        foundName = kLegacyValueName;
    }

    std::wstring stored(byteSize / sizeof(wchar_t), L'\0');
    res = RegQueryValueExW(key, foundName, nullptr, &type,
                           reinterpret_cast<LPBYTE>(stored.data()), &byteSize);
    if (res == ERROR_SUCCESS) {
        while (!stored.empty() && stored.back() == L'\0') stored.pop_back();
        const std::wstring expected = formatStartupCommand(getCurrentExePath());
        if (!expected.empty() && (foundName == kLegacyValueName || stored != expected)) {
            const DWORD newBytes = static_cast<DWORD>((expected.size() + 1) * sizeof(wchar_t));
            RegSetValueExW(key, kValueName, 0, REG_SZ,
                           reinterpret_cast<const BYTE*>(expected.c_str()), newBytes);
            if (foundName == kLegacyValueName) {
                (void)RegDeleteValueW(key, kLegacyValueName);
            }
            RegCloseKey(key);
            return true;
        }
    }
    RegCloseKey(key);
    return false;
}

} // namespace StartupRegistry

// ============================================================================
// Environment & ADB Helpers
// ============================================================================

bool checkViGEmBusDriverInstalled() {
    SC_HANDLE scm = OpenSCManagerW(nullptr, nullptr, SC_MANAGER_CONNECT);
    if (!scm) return false;
    SC_HANDLE svc = OpenServiceW(scm, L"ViGEmBus", SERVICE_QUERY_STATUS);
    bool ready = false;
    if (svc) {
        SERVICE_STATUS_PROCESS ssp = {};
        DWORD needed = 0;
        if (QueryServiceStatusEx(svc, SC_STATUS_PROCESS_INFO,
                                 reinterpret_cast<LPBYTE>(&ssp), sizeof(ssp), &needed)) {
            ready = (ssp.dwCurrentState == SERVICE_RUNNING);
        } else {
            ready = true; // Service exists
        }
        CloseServiceHandle(svc);
    }
    CloseServiceHandle(scm);
    return ready;
}

bool checkFirewallRulePresent(uint16_t port) {
    DWORD exitCode = 1;
    std::wstring cmd = L"netsh advfirewall firewall show rule name=\"ApexPad Server (UDP " +
                       std::to_wstring(port) + L" In)\"";
    std::string out = runProcessCaptureSilent(cmd, 2500, exitCode);
    if (exitCode == 0 && out.find("ApexPad Server") != std::string::npos) {
        return true;
    }
    return false;
}

bool launchElevatedFirewallAllow(HWND ownerHwnd, uint16_t port) {
    const std::wstring p = std::to_wstring(port);
    // Single UAC prompt configuring clean LocalSubnet UDP + TCP rules across all profiles
    std::wstring params =
        L"/C "
        L"netsh advfirewall firewall delete rule name=\"ApexPad Server (UDP " + p + L" In)\" & "
        L"netsh advfirewall firewall delete rule name=\"ApexPad Server (UDP " + p + L" Out)\" & "
        L"netsh advfirewall firewall delete rule name=\"ApexPad Server (TCP " + p + L" In)\" & "
        L"netsh advfirewall firewall delete rule name=\"ApexPad Server (TCP " + p + L" Out)\" & "
        L"netsh advfirewall firewall add rule name=\"ApexPad Server (UDP " + p + L" In)\" dir=in action=allow protocol=UDP localport=" + p + L" remoteip=localsubnet profile=any & "
        L"netsh advfirewall firewall add rule name=\"ApexPad Server (UDP " + p + L" Out)\" dir=out action=allow protocol=UDP localport=" + p + L" remoteip=localsubnet profile=any & "
        L"netsh advfirewall firewall add rule name=\"ApexPad Server (TCP " + p + L" In)\" dir=in action=allow protocol=TCP localport=" + p + L" remoteip=localsubnet profile=any & "
        L"netsh advfirewall firewall add rule name=\"ApexPad Server (TCP " + p + L" Out)\" dir=out action=allow protocol=TCP localport=" + p + L" remoteip=localsubnet profile=any";

    HINSTANCE res = ShellExecuteW(ownerHwnd, L"runas", L"cmd.exe", params.c_str(), nullptr, SW_HIDE);
    return reinterpret_cast<INT_PTR>(res) > 32;
}

std::wstring detectSystemAdbPath() {
    // 1. Check PATH first
    wchar_t foundPath[MAX_PATH] = {};
    if (SearchPathW(nullptr, L"adb.exe", nullptr, MAX_PATH, foundPath, nullptr) > 0) {
        return std::wstring(foundPath);
    }

    // 2. Check standard Android SDK environment variables & LocalAppData paths
    std::vector<std::wstring> candidates;
    const std::wstring androidHome = getEnvVarW(L"ANDROID_HOME");
    if (!androidHome.empty()) candidates.push_back(androidHome + L"\\platform-tools\\adb.exe");

    const std::wstring androidSdkRoot = getEnvVarW(L"ANDROID_SDK_ROOT");
    if (!androidSdkRoot.empty()) candidates.push_back(androidSdkRoot + L"\\platform-tools\\adb.exe");

    const std::wstring localAppData = getEnvVarW(L"LOCALAPPDATA");
    if (!localAppData.empty()) candidates.push_back(localAppData + L"\\Android\\Sdk\\platform-tools\\adb.exe");

    const std::wstring userProfile = getEnvVarW(L"USERPROFILE");
    if (!userProfile.empty()) candidates.push_back(userProfile + L"\\scoop\\shims\\adb.exe");

    for (const auto& c : candidates) {
        if (fileExistsW(c)) return c;
    }
    return {};
}

AdbReverseResult runAdbReverseSilent(uint16_t port) {
    AdbReverseResult result;
    const std::wstring adbPath = detectSystemAdbPath();
    if (adbPath.empty()) {
        result.adbFound = false;
        result.success  = false;
        result.message  = "adb.exe not found in PATH/SDK (USB Tethering RNDIS works without ADB).";
        return result;
    }

    result.adbFound = true;
    const std::wstring p = std::to_wstring(port);
    const std::wstring cmd = L"\"" + adbPath + L"\" reverse tcp:" + p + L" tcp:" + p;

    DWORD exitCode = 1;
    std::string out = runProcessCaptureSilent(cmd, 3500, exitCode);
    if (exitCode == 0) {
        result.success = true;
        result.message = "USB ADB reverse ready on 127.0.0.1:" + std::to_string(port);
    } else {
        result.success = false;
        if (out.find("no devices") != std::string::npos || out.find("not found") != std::string::npos) {
            result.message = "No ADB device detected (enable USB Debugging or USB Tethering).";
        } else if (out.find("unauthorized") != std::string::npos) {
            result.message = "Phone USB Debugging unauthorized — tap Allow on phone.";
        } else {
            result.message = "ADB reverse returned error (USB Tethering still available).";
        }
    }
    return result;
}

// ============================================================================
// On-Demand UAC ("Run as Administrator") Elevation & Race-Free Handoff
// ============================================================================

bool isProcessElevated() {
    HANDLE token = nullptr;
    if (!OpenProcessToken(GetCurrentProcess(), TOKEN_QUERY, &token)) {
        return false;
    }
    TOKEN_ELEVATION elev = {};
    DWORD retLen = 0;
    bool elevated = false;
    if (GetTokenInformation(token, TokenElevation, &elev, sizeof(elev), &retLen)) {
        elevated = (elev.TokenIsElevated != 0);
    }
    CloseHandle(token);
    return elevated;
}

bool parseElevateHandoffPid(int argc, const wchar_t* const* argv, DWORD& outParentPid) {
    outParentPid = 0;
    if (argc <= 1 || argv == nullptr) return false;
    for (int i = 1; i < argc; ++i) {
        if (argv[i] && wcscmp(argv[i], L"--elevate-handoff") == 0) {
            if (i + 1 >= argc || argv[i + 1] == nullptr) return false;
            wchar_t* endPtr = nullptr;
            unsigned long parsed = wcstoul(argv[i + 1], &endPtr, 10);
            if (endPtr == argv[i + 1] || *endPtr != L'\0' || parsed == 0) {
                return false;
            }
            outParentPid = static_cast<DWORD>(parsed);
            return true;
        }
    }
    return false;
}

std::wstring formatElevateHandoffArgs(DWORD currentPid, bool startMinimized) {
    std::wstring args = L"--elevate-handoff " + std::to_wstring(currentPid);
    if (startMinimized) {
        args += L" --minimized";
    }
    return args;
}

bool waitForParentExit(DWORD parentPid, DWORD timeoutMs) {
    if (parentPid == 0 || parentPid == GetCurrentProcessId()) return true;
    HANDLE hParent = OpenProcess(SYNCHRONIZE, FALSE, parentPid);
    if (!hParent) {
        // Parent process already terminated (or handle unavailable)
        return true;
    }
    DWORD res = WaitForSingleObject(hParent, timeoutMs);
    CloseHandle(hParent);
    return (res == WAIT_OBJECT_0);
}

ElevationLaunchResult launchElevatedSelfHandoff(HWND ownerHwnd, DWORD currentPid, bool startMinimized) {
    ElevationLaunchResult result;
    const std::wstring exePath = StartupRegistry::getCurrentExePath();
    if (exePath.empty()) {
        result.errorCode = ERROR_FILE_NOT_FOUND;
        return result;
    }

    const std::wstring params = formatElevateHandoffArgs(currentPid, startMinimized);

    // Initialize STA COM cleanly on worker thread before ShellExecuteExW
    HRESULT comHr = CoInitializeEx(nullptr, COINIT_APARTMENTTHREADED | COINIT_DISABLE_OLE1DDE);

    SHELLEXECUTEINFOW sei = {};
    sei.cbSize       = sizeof(sei);
    sei.fMask        = SEE_MASK_NOCLOSEPROCESS | SEE_MASK_NOASYNC;
    sei.hwnd         = ownerHwnd;
    sei.lpVerb       = L"runas";
    sei.lpFile       = exePath.c_str();
    sei.lpParameters = params.c_str();
    sei.nShow        = startMinimized ? SW_HIDE : SW_SHOWNORMAL;

    if (ShellExecuteExW(&sei)) {
        if (sei.hProcess) {
            CloseHandle(sei.hProcess);
        }
        result.started = true;
    } else {
        DWORD err = GetLastError();
        result.started   = false;
        result.errorCode = err;
        result.cancelled = (err == ERROR_CANCELLED);
    }

    if (SUCCEEDED(comHr)) {
        CoUninitialize();
    }
    return result;
}

} // namespace apexpad
