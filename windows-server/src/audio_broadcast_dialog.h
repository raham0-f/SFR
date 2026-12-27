#pragma once

#include "network_server.h"

#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#include <windows.h>

namespace apexpad {

// Opens the dedicated 4-Color Dual-Accent "Audio Broadcast & Intercom Console" (SFR v2.9.1):
//  - Dark Mode:  #090A0D canvas, #13151A cards, #F5F7FA ink, #FF3B47 Bright Red accent
//  - Light Mode: #F4F6F8 canvas, #FFFFFF cards, #0D0F12 ink, #00A6B4 Turquoise accent
//  - Reference Source selector (This PC or any connected phone P1..P4)
//  - Per-App Windows Audio Capture selector (WASAPI Process Loopback + Refresh)
//  - Participants & Opt-In Consent Matrix (Listening / Invited / Declined / Source Active / Off)
//  - Per-device Invite / Stop, Volume (0..100%), Sync Offset (-150..+150 ms) & live VU bar
void showAudioBroadcastDialog(HWND ownerHwnd,
                              HINSTANCE hInstance,
                              NetworkServer& server,
                              bool lightTheme);

// Automated hidden/off-screen UI smoke test exercising WM_CREATE, child population,
// WM_ERASEBKGND, WM_CTLCOLOR*, WM_PAINT, multiple WM_TIMER cycles, Per-App Refresh,
// and clean WM_DESTROY with GDI handle leak checking (zero focus theft).
bool runAudioBroadcastDialogSmokeTest(HINSTANCE hInstance,
                                      NetworkServer& server,
                                      bool lightTheme);

} // namespace apexpad
