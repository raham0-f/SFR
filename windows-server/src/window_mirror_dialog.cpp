#include "window_mirror_dialog.h"
#include "desktop_helpers.h"
#include "window_mirror.h"

#include <dwmapi.h>

#include <algorithm>
#include <string>
#include <vector>

namespace apexpad {

namespace {

constexpr int kIdWinList     = 601;
constexpr int kIdRefreshBtn  = 602;
constexpr int kIdFpsCombo    = 603;
constexpr int kIdResCombo    = 604;
constexpr int kIdStartBtn    = 605;
constexpr int kIdStopBtn     = 606;
constexpr int kIdStatusTxt   = 607;
constexpr int kIdCloseBtn    = 608;
constexpr int kIdGpuPrefCmb  = 609;
constexpr int kIdPipelineTxt = 610;
constexpr UINT_PTR kMirrorPollTimer = 95;

struct MirrorDlgState {
    NetworkServer* server   = nullptr;
    HFONT          font     = nullptr;
    HFONT          boldFont = nullptr;
    HFONT          monoFont = nullptr;
    bool           done     = false;

    HWND hList     = nullptr;
    HWND hFps      = nullptr;
    HWND hRes      = nullptr;
    HWND hGpuPref  = nullptr;
    HWND hStatus   = nullptr;
    HWND hPipeline = nullptr;

    std::vector<MirrorWindowInfo> windows;
};

void refreshWindowList(MirrorDlgState& st) {
    SendMessageW(st.hList, LB_RESETCONTENT, 0, 0);
    st.windows = WindowMirrorSession::enumerateCapturableWindows();
    if (st.windows.empty()) {
        SendMessageW(st.hList, LB_ADDSTRING, 0, reinterpret_cast<LPARAM>(L"(No visible windows found — click Refresh)"));
        return;
    }
    for (const auto& w : st.windows) {
        std::wstring line = utf8ToWide(w.title) + L"   [" + utf8ToWide(w.exeName) + L" • " +
                            std::to_wstring(w.width) + L"x" + std::to_wstring(w.height) + L"]";
        SendMessageW(st.hList, LB_ADDSTRING, 0, reinterpret_cast<LPARAM>(line.c_str()));
    }
    SendMessageW(st.hList, LB_SETCURSEL, 0, 0);
}

void refreshMirrorStatus(MirrorDlgState& st) {
    if (!st.hStatus || !st.server) return;
    const auto snap = st.server->windowMirror().getSnapshot();
    std::wstring txt;
    if (snap.active) {
        txt = L"LIVE: " + utf8ToWide(snap.windowTitle) + L"  (" + utf8ToWide(snap.encoderStatus) +
              L" • " + std::to_wstring(snap.framesSent) + L" frames sent)";
    } else {
        txt = L"Idle — Select one window above and click Start Mirror (streams only that window).";
    }
    SetWindowTextW(st.hStatus, txt.c_str());

    if (st.hPipeline) {
        const std::wstring pipeLine = utf8ToWide(snap.pipelineReadout);
        SetWindowTextW(st.hPipeline, pipeLine.c_str());
    }
}

LRESULT CALLBACK mirrorDlgProc(HWND hwnd, UINT msg, WPARAM wParam, LPARAM lParam) {
    auto* st = reinterpret_cast<MirrorDlgState*>(GetWindowLongPtrW(hwnd, GWLP_USERDATA));
    switch (msg) {
        case WM_NCCREATE: {
            auto* cs = reinterpret_cast<CREATESTRUCTW*>(lParam);
            SetWindowLongPtrW(hwnd, GWLP_USERDATA, reinterpret_cast<LONG_PTR>(cs->lpCreateParams));
            return TRUE;
        }
        case WM_TIMER:
            if (st && wParam == kMirrorPollTimer) refreshMirrorStatus(*st);
            return 0;

        case WM_COMMAND: {
            if (!st || !st->server) break;
            switch (LOWORD(wParam)) {
                case kIdRefreshBtn:
                    refreshWindowList(*st);
                    break;

                case kIdGpuPrefCmb:
                    if (HIWORD(wParam) == CBN_SELCHANGE) {
                        const int gpuSel = static_cast<int>(SendMessageW(st->hGpuPref, CB_GETCURSEL, 0, 0));
                        st->server->windowMirror().setGpuPreference(
                            gpuSel == 1 ? MirrorGpuPreference::DiscreteNvenc
                                        : MirrorGpuPreference::AutoActiveDisplay);
                    }
                    break;

                case kIdStartBtn: {
                    const int sel = static_cast<int>(SendMessageW(st->hList, LB_GETCURSEL, 0, 0));
                    if (sel < 0 || sel >= static_cast<int>(st->windows.size())) break;

                    uint8_t targetClientId = 0;
                    const auto slots = st->server->getSlotSnapshots();
                    for (const auto& s : slots) {
                        if (s.occupied && s.clientId != 0) {
                            targetClientId = s.clientId;
                            break;
                        }
                    }
                    if (targetClientId == 0) {
                        SetWindowTextW(st->hStatus, L"No phone connected yet — connect a phone first.");
                        break;
                    }

                    const int gpuSel = static_cast<int>(SendMessageW(st->hGpuPref, CB_GETCURSEL, 0, 0));
                    st->server->windowMirror().setGpuPreference(
                        gpuSel == 1 ? MirrorGpuPreference::DiscreteNvenc
                                    : MirrorGpuPreference::AutoActiveDisplay);

                    const int fpsSel = static_cast<int>(SendMessageW(st->hFps, CB_GETCURSEL, 0, 0));
                    const uint8_t fps = (fpsSel == 0) ? 15 : ((fpsSel == 2) ? 30 : 24);
                    const int resSel = static_cast<int>(SendMessageW(st->hRes, CB_GETCURSEL, 0, 0));
                    const uint16_t maxW = (resSel == 0) ? 544 : ((resSel == 2) ? 960 : 720);
                    const uint16_t kbps = (resSel == 0) ? 1200 : ((resSel == 2) ? 2600 : 1800);

                    const auto& w = st->windows[static_cast<std::size_t>(sel)];
                    st->server->windowMirror().startMirrorForWindow(targetClientId, w.hwndHash, fps, maxW, kbps);
                    refreshMirrorStatus(*st);
                    break;
                }

                case kIdStopBtn:
                    st->server->windowMirror().stopMirror(true);
                    refreshMirrorStatus(*st);
                    break;

                case kIdCloseBtn:
                    st->done = true;
                    DestroyWindow(hwnd);
                    break;
            }
            return 0;
        }
        case WM_CLOSE:
            if (st) st->done = true;
            DestroyWindow(hwnd);
            return 0;
    }
    return DefWindowProcW(hwnd, msg, wParam, lParam);
}

} // namespace

void showWindowMirrorDialog(HWND ownerHwnd,
                            HINSTANCE hInstance,
                            NetworkServer& server,
                            bool lightTheme) {
    static bool sReg = false;
    const wchar_t* kCls = L"SfrWindowMirrorDlgClass";
    if (!sReg) {
        WNDCLASSEXW wc = {};
        wc.cbSize        = sizeof(wc);
        wc.lpfnWndProc   = mirrorDlgProc;
        wc.hInstance     = hInstance;
        wc.hCursor       = LoadCursorW(nullptr, IDC_ARROW);
        wc.hbrBackground = reinterpret_cast<HBRUSH>(COLOR_WINDOW + 1);
        wc.lpszClassName = kCls;
        sReg = (RegisterClassExW(&wc) != 0);
    }

    MirrorDlgState st;
    st.server   = &server;
    st.font     = CreateFontW(-13, 0, 0, 0, FW_NORMAL, FALSE, FALSE, FALSE,
                              DEFAULT_CHARSET, OUT_DEFAULT_PRECIS, CLIP_DEFAULT_PRECIS,
                              CLEARTYPE_QUALITY, DEFAULT_PITCH | FF_SWISS, L"Segoe UI");
    st.boldFont = CreateFontW(-13, 0, 0, 0, FW_SEMIBOLD, FALSE, FALSE, FALSE,
                              DEFAULT_CHARSET, OUT_DEFAULT_PRECIS, CLIP_DEFAULT_PRECIS,
                              CLEARTYPE_QUALITY, DEFAULT_PITCH | FF_SWISS, L"Segoe UI");
    st.monoFont = CreateFontW(-12, 0, 0, 0, FW_NORMAL, FALSE, FALSE, FALSE,
                              DEFAULT_CHARSET, OUT_DEFAULT_PRECIS, CLIP_DEFAULT_PRECIS,
                              CLEARTYPE_QUALITY, FIXED_PITCH | FF_MODERN, L"Consolas");

    const int W = 640;
    const int H = 456;
    RECT rc = {};
    GetWindowRect(ownerHwnd, &rc);
    const int x = rc.left + std::max(20, static_cast<int>((rc.right - rc.left) - W) / 2);
    const int y = rc.top  + std::max(20, static_cast<int>((rc.bottom - rc.top) - H) / 2);

    HWND dlg = CreateWindowExW(
        WS_EX_DLGMODALFRAME, kCls,
        L"SFR Smart Window Mirror  •  Zero-Copy GPU H.264 Stream",
        WS_OVERLAPPED | WS_CAPTION | WS_SYSMENU | WS_VISIBLE,
        x, y, W, H, ownerHwnd, nullptr, hInstance, &st);
    if (!dlg) {
        if (st.font) DeleteObject(st.font);
        if (st.boldFont) DeleteObject(st.boldFont);
        if (st.monoFont) DeleteObject(st.monoFont);
        return;
    }

    BOOL dark = lightTheme ? FALSE : TRUE;
    DwmSetWindowAttribute(dlg, 20, &dark, sizeof(dark));

    auto makeCtrl = [&](const wchar_t* cls, const wchar_t* txt, DWORD style,
                        int cx, int cy, int cw, int ch, int id, bool bold = false) -> HWND {
        HWND h = CreateWindowExW(0, cls, txt, WS_CHILD | WS_VISIBLE | style,
                                 cx, cy, cw, ch, dlg,
                                 reinterpret_cast<HMENU>(static_cast<INT_PTR>(id)), hInstance, nullptr);
        if (h) SendMessageW(h, WM_SETFONT, reinterpret_cast<WPARAM>(bold ? st.boldFont : st.font), TRUE);
        return h;
    };

    makeCtrl(L"STATIC", L"Select ONE Application Window to Mirror (Zero-Copy GPU Pipeline • Hardware H.264):",
             0, 16, 12, 592, 20, 0, true);
    st.hList = makeCtrl(L"LISTBOX", L"", WS_BORDER | WS_VSCROLL | LBS_NOTIFY, 16, 38, 592, 196, kIdWinList);

    makeCtrl(L"STATIC", L"FPS:", 0, 16, 246, 36, 20, 0);
    st.hFps = makeCtrl(L"COMBOBOX", L"", CBS_DROPDOWNLIST | WS_VSCROLL, 54, 242, 92, 100, kIdFpsCombo);
    SendMessageW(st.hFps, CB_ADDSTRING, 0, reinterpret_cast<LPARAM>(L"15 FPS"));
    SendMessageW(st.hFps, CB_ADDSTRING, 0, reinterpret_cast<LPARAM>(L"24 FPS"));
    SendMessageW(st.hFps, CB_ADDSTRING, 0, reinterpret_cast<LPARAM>(L"30 FPS"));
    SendMessageW(st.hFps, CB_SETCURSEL, 1, 0);

    makeCtrl(L"STATIC", L"Max Width:", 0, 160, 246, 74, 20, 0);
    st.hRes = makeCtrl(L"COMBOBOX", L"", CBS_DROPDOWNLIST | WS_VSCROLL, 236, 242, 134, 100, kIdResCombo);
    SendMessageW(st.hRes, CB_ADDSTRING, 0, reinterpret_cast<LPARAM>(L"544p (Eco)"));
    SendMessageW(st.hRes, CB_ADDSTRING, 0, reinterpret_cast<LPARAM>(L"720p (Balanced)"));
    SendMessageW(st.hRes, CB_ADDSTRING, 0, reinterpret_cast<LPARAM>(L"960p (Sharp)"));
    SendMessageW(st.hRes, CB_SETCURSEL, 1, 0);

    makeCtrl(L"BUTTON", L"Refresh List", 0, 496, 241, 112, 28, kIdRefreshBtn);

    makeCtrl(L"STATIC", L"Prefer GPU:", 0, 16, 284, 78, 20, 0);
    st.hGpuPref = makeCtrl(L"COMBOBOX", L"", CBS_DROPDOWNLIST | WS_VSCROLL, 96, 280, 274, 100, kIdGpuPrefCmb);
    SendMessageW(st.hGpuPref, CB_ADDSTRING, 0, reinterpret_cast<LPARAM>(L"Auto (Active Display — Avoids Waking dGPU)"));
    SendMessageW(st.hGpuPref, CB_ADDSTRING, 0, reinterpret_cast<LPARAM>(L"Discrete (NVENC)"));
    const int curGpuSel = (server.windowMirror().gpuPreference() == MirrorGpuPreference::DiscreteNvenc) ? 1 : 0;
    SendMessageW(st.hGpuPref, CB_SETCURSEL, curGpuSel, 0);

    makeCtrl(L"BUTTON", L"Start Mirror to Phone", BS_DEFPUSHBUTTON, 16, 320, 184, 32, kIdStartBtn);
    makeCtrl(L"BUTTON", L"Stop Mirror", 0, 210, 320, 120, 32, kIdStopBtn);
    makeCtrl(L"BUTTON", L"Close", 0, 508, 320, 100, 32, kIdCloseBtn);

    st.hStatus = makeCtrl(L"STATIC", L"Ready.", 0, 16, 362, 592, 22, kIdStatusTxt);
    st.hPipeline = makeCtrl(L"STATIC", L"Capture: Idle | Adapter: - | Encoder: - | Zero-Copy: NO",
                            0, 16, 388, 592, 22, kIdPipelineTxt);
    if (st.hPipeline && st.monoFont) {
        SendMessageW(st.hPipeline, WM_SETFONT, reinterpret_cast<WPARAM>(st.monoFont), TRUE);
    }

    refreshWindowList(st);
    refreshMirrorStatus(st);
    SetTimer(dlg, kMirrorPollTimer, 400, nullptr);

    EnableWindow(ownerHwnd, FALSE);
    MSG msg = {};
    while (!st.done && GetMessageW(&msg, nullptr, 0, 0) > 0) {
        TranslateMessage(&msg);
        DispatchMessageW(&msg);
    }
    EnableWindow(ownerHwnd, TRUE);
    SetForegroundWindow(ownerHwnd);

    if (st.font) DeleteObject(st.font);
    if (st.boldFont) DeleteObject(st.boldFont);
    if (st.monoFont) DeleteObject(st.monoFont);
}

} // namespace apexpad
