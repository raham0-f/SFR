#pragma once

#include "active_window_watcher.h"
#include "macro_executor.h"

#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>

namespace apexpad {

// Opens a lightweight native Win32 modal dialog allowing the user to configure:
//  1. Auto-Profile Rules (with "Pick Running App" dropdown of active desktop windows)
//  2. Local Stream Deck Launcher Allowlist (authorized apps/URLs only!)
void showRulesAndMacrosDialog(HWND ownerHwnd,
                              HINSTANCE hInstance,
                              ActiveWindowWatcher& watcher,
                              MacroExecutor& macroExec);

} // namespace apexpad
