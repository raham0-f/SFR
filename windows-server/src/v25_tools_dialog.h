#pragma once

#include "config_backup.h"
#include "network_server.h"

#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>

#include <functional>

namespace apexpad {

struct DesktopUiPrefHooks {
    std::function<DesktopBackupBundle()>               buildBackupBundle;
    std::function<void(const DesktopBackupBundle&)>    applyBackupBundle;
    std::function<DesktopDeckConfig()>                 getDeckConfig;
    std::function<void(const DesktopDeckConfig&)>      saveAndSyncDeck;
};

// Lightweight native Win32 modal dialog for v2.5 Desktop management:
//  1. Trusted Devices (list + 1-click Revoke + Require LAN Pairing + Strict USB toggle)
//  2. Live F1 / Forza UDP Racing Telemetry config (enable, F1 20777 / Forza 5300)
//  3. Network & RFC 3550 Jitter Diagnostics (live RTT/P95/Jitter/Hz/Loss/OOO + Reset + Copy)
//  4. Unified `.apexpad` Export / Import & 1-Click Sync Deck to Phone Now
void showV25ToolsDialog(HWND ownerHwnd,
                        HINSTANCE hInstance,
                        NetworkServer& server,
                        const DesktopUiPrefHooks& hooks);

} // namespace apexpad
