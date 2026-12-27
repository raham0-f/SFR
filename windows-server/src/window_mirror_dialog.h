#pragma once

#include "network_server.h"

#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>

namespace apexpad {

// Lightweight native Win32 Window Picker modal for Smart Window Mirror (SFR v2.7)
// Lets the user pick ONE specific Windows application window to stream to P1 (H.264)
// with configurable FPS (15 / 24 / 30), resolution cap (540p / 720p / 900p), and Stop control.
void showWindowMirrorDialog(HWND ownerHwnd,
                            HINSTANCE hInstance,
                            NetworkServer& server,
                            bool lightTheme);

} // namespace apexpad
