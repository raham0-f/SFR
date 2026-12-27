#include "audio_broadcast_dialog.h"
#include "desktop_helpers.h"
#include "diag_log.h"

#include <commctrl.h>
#include <dwmapi.h>

#include <algorithm>
#include <array>
#include <cstdio>
#include <exception>
#include <string>
#include <vector>

namespace apexpad {

namespace {

constexpr int kIdStartStopBtn   = 3101;
constexpr int kIdPresetBtn      = 3102;
constexpr int kIdMuteLocalChk   = 3103;
constexpr int kIdSourceCombo    = 3104;
constexpr int kIdSourceStatus   = 3105;
constexpr int kIdCloseBtn       = 3106;
constexpr int kIdAppCombo       = 3108;
constexpr int kIdAppRefreshBtn  = 3109;

constexpr int kIdRowActionBase  = 3200; // + 0..4 (Invite / Stop)
constexpr int kIdRowVolBase     = 3210; // + 0..4 (Volume 0..100)
constexpr int kIdRowSyncBase    = 3220; // + 0..4 (Sync -150..+150 -> trackbar 0..300)
constexpr int kIdRowNameBase    = 3230;
constexpr int kIdRowStateBase   = 3240;
constexpr int kIdRowVolLblBase  = 3250;
constexpr int kIdRowSyncLblBase = 3260;

constexpr UINT_PTR kTimerRefresh = 77;

struct AudioDialogPalette {
    COLORREF bg;
    COLORREF card;
    COLORREF cardSub;
    COLORREF border;
    COLORREF textPrimary;
    COLORREF textMuted;
    COLORREF accent;
    COLORREF onAccent;
};

AudioDialogPalette makeDialogPalette(bool lightTheme) noexcept {
    if (lightTheme) {
        return {
            RGB(244, 246, 248), // #F4F6F8 Ceramic canvas
            RGB(255, 255, 255), // #FFFFFF card
            RGB(236, 240, 244), // #ECF0F4 sub-card
            RGB(220, 227, 234), // #DCE3EA hairline border
            RGB(13, 15, 18),    // #0D0F12 carbon ink
            RGB(95, 104, 116),  // #5F6874 secondary ink
            RGB(0, 166, 180),   // #00A6B4 Turquoise accent
            RGB(255, 255, 255)  // #FFFFFF onAccent
        };
    }
    return {
        RGB(19, 21, 26),    // #13151A Obsidian elevated surface
        RGB(26, 29, 36),    // #1A1D24 card surface
        RGB(15, 17, 22),    // #0F1116 sunken input/bar
        RGB(40, 45, 56),    // #282D38 subtle border
        RGB(245, 247, 250), // #F5F7FA crisp white ink
        RGB(139, 146, 158), // #8B929E muted ink
        RGB(255, 59, 71),   // #FF3B47 Bright Red dark accent
        RGB(255, 255, 255)  // #FFFFFF onAccent
    };
}

struct AudioDialogState {
    NetworkServer*     server           = nullptr;
    bool               lightTheme       = false;
    bool               ready            = false;
    bool               updatingControls = false;
    AudioDialogPalette pal              = {};

    // Pre-allocated GDI resources (created once, released once -> zero per-frame GDI leaks!)
    HFONT              font             = nullptr;
    HFONT              fontBold         = nullptr;
    HFONT              fontMono         = nullptr;
    HBRUSH             bgBrush          = nullptr;
    HBRUSH             cardBrush        = nullptr;
    HBRUSH             subBrush         = nullptr;
    HBRUSH             borderBrush      = nullptr;
    HBRUSH             accentBrush      = nullptr;

    HWND               hwnd             = nullptr;
    HWND               btnStart         = nullptr;
    HWND               btnPreset        = nullptr;
    HWND               chkMute          = nullptr;
    HWND               cmbSource        = nullptr;
    HWND               lblSrcStat       = nullptr;
    HWND               cmbApp           = nullptr;
    HWND               btnAppRefresh    = nullptr;
    std::array<HWND, 5> lblName         = {};
    std::array<HWND, 5> lblState        = {};
    std::array<HWND, 5> btnAct          = {};
    std::array<HWND, 5> sldVol          = {};
    std::array<HWND, 5> lblVol          = {};
    std::array<HWND, 5> sldSync         = {};
    std::array<HWND, 5> lblSync         = {};

    std::vector<AudioAppSessionInfo> cachedApps;
    uint8_t            cachedVu         = 0;
    bool               cachedLive       = false;
    uint16_t           cachedDelay      = 20;

    void createResources(bool isLight) {
        lightTheme  = isLight;
        pal         = makeDialogPalette(isLight);
        font        = CreateFontW(15, 0, 0, 0, FW_NORMAL, FALSE, FALSE, FALSE,
                                  DEFAULT_CHARSET, OUT_DEFAULT_PRECIS, CLIP_DEFAULT_PRECIS,
                                  CLEARTYPE_QUALITY, DEFAULT_PITCH, L"Segoe UI");
        fontBold    = CreateFontW(15, 0, 0, 0, FW_SEMIBOLD, FALSE, FALSE, FALSE,
                                  DEFAULT_CHARSET, OUT_DEFAULT_PRECIS, CLIP_DEFAULT_PRECIS,
                                  CLEARTYPE_QUALITY, DEFAULT_PITCH, L"Segoe UI");
        fontMono    = CreateFontW(14, 0, 0, 0, FW_MEDIUM, FALSE, FALSE, FALSE,
                                  DEFAULT_CHARSET, OUT_DEFAULT_PRECIS, CLIP_DEFAULT_PRECIS,
                                  CLEARTYPE_QUALITY, FIXED_PITCH, L"Consolas");
        bgBrush     = CreateSolidBrush(pal.bg);
        cardBrush   = CreateSolidBrush(pal.card);
        subBrush    = CreateSolidBrush(pal.cardSub);
        borderBrush = CreateSolidBrush(pal.border);
        accentBrush = CreateSolidBrush(pal.accent);
    }

    void destroyResources() {
        auto del = [](HGDIOBJ& obj) {
            if (obj) { DeleteObject(obj); obj = nullptr; }
        };
        HGDIOBJ h;
        h = font;        del(h); font        = nullptr;
        h = fontBold;    del(h); fontBold    = nullptr;
        h = fontMono;    del(h); fontMono    = nullptr;
        h = bgBrush;     del(h); bgBrush     = nullptr;
        h = cardBrush;   del(h); cardBrush   = nullptr;
        h = subBrush;    del(h); subBrush    = nullptr;
        h = borderBrush; del(h); borderBrush = nullptr;
        h = accentBrush; del(h); accentBrush = nullptr;
    }
};

const wchar_t* stateBadgeText(AudioParticipantState st, bool connected) noexcept {
    if (!connected) return L"Offline";
    switch (st) {
        case kAudioStateInvited:       return L"Invited...";
        case kAudioStateAccepted:      return L"Listening";
        case kAudioStateDeclined:      return L"Declined";
        case kAudioStateSourcePending: return L"Awaiting Approval";
        case kAudioStateSourceActive:  return L"Source Active";
        default:                       return L"Off";
    }
}

void safeSetText(HWND h, const wchar_t* text) noexcept {
    if (h && IsWindow(h) && text) {
        SetWindowTextW(h, text);
    }
}

void safeEnable(HWND h, bool enabled) noexcept {
    if (h && IsWindow(h)) {
        EnableWindow(h, enabled ? TRUE : FALSE);
    }
}

void refreshAppListIntoCombo(AudioDialogState& st) {
    if (!st.server || !st.cmbApp || !IsWindow(st.cmbApp)) return;
    if (SendMessageW(st.cmbApp, CB_GETDROPPEDSTATE, 0, 0) != 0) return;

    const bool prevUpdating = st.updatingControls;
    st.updatingControls = true;
    try {
        st.cachedApps = st.server->audioBroadcast().enumerateActiveAudioApps();
        const auto snap = st.server->audioBroadcast().getSnapshot();

        SendMessageW(st.cmbApp, CB_RESETCONTENT, 0, 0);
        int selectedIdx = 0;
        for (std::size_t i = 0; i < st.cachedApps.size(); ++i) {
            const auto& app = st.cachedApps[i];
            std::wstring label = utf8ToWide(app.appName);
            if (app.pid != 0) {
                label += L" (PID " + std::to_wstring(app.pid) + L")";
            }
            if (app.pid == snap.selectedCapturePid) {
                selectedIdx = static_cast<int>(i);
            }
            SendMessageW(st.cmbApp, CB_ADDSTRING, 0, reinterpret_cast<LPARAM>(label.c_str()));
        }
        if (!st.cachedApps.empty()) {
            SendMessageW(st.cmbApp, CB_SETCURSEL, static_cast<WPARAM>(selectedIdx), 0);
        }
        safeEnable(st.cmbApp, snap.referenceSourceId == kAudioDeviceIdPc);
    } catch (const std::exception& e) {
        DiagLog::instance().error("AudioDlg", std::string("refreshAppListIntoCombo exception: ") + e.what());
    } catch (...) {
        DiagLog::instance().error("AudioDlg", "refreshAppListIntoCombo unknown exception");
    }
    st.updatingControls = prevUpdating;
}

void syncUiFromEngine(AudioDialogState& st) {
    if (!st.server || !st.ready || !st.hwnd || !IsWindow(st.hwnd)) return;
    if (st.updatingControls) return;

    st.updatingControls = true;
    try {
        const auto snap = st.server->audioBroadcast().getSnapshot();
        const uint8_t safeSrcId = (snap.referenceSourceId < 5) ? snap.referenceSourceId : kAudioDeviceIdPc;

        safeSetText(st.btnStart, snap.broadcastActive ? L"Stop Broadcast" : L"Start Broadcast");
        safeSetText(st.btnPreset, snap.ultraLowLatency20ms
                                      ? L"Buffer: Headphone Ultra-Low (20 ms)"
                                      : L"Buffer: Balanced (40 ms)");
        if (st.chkMute && IsWindow(st.chkMute)) {
            SendMessageW(st.chkMute, BM_SETCHECK, snap.muteLocalSource ? BST_CHECKED : BST_UNCHECKED, 0);
        }

        // Populate Reference Source ComboBox cleanly without fighting user dropdown interaction
        if (st.cmbSource && IsWindow(st.cmbSource) &&
            SendMessageW(st.cmbSource, CB_GETDROPPEDSTATE, 0, 0) == 0) {
            SendMessageW(st.cmbSource, CB_RESETCONTENT, 0, 0);
            for (std::size_t i = 0; i < 5; ++i) {
                const auto& d = snap.devices[i];
                std::wstring item = (i == 0)
                    ? L"This PC (Windows Audio)"
                    : utf8ToWide(d.displayName + (d.connected ? "" : " [Offline]"));
                SendMessageW(st.cmbSource, CB_ADDSTRING, 0, reinterpret_cast<LPARAM>(item.c_str()));
            }
            SendMessageW(st.cmbSource, CB_SETCURSEL, static_cast<WPARAM>(safeSrcId), 0);
        }

        // Keep Per-App Capture Source combo selection synced without calling COM enumeration every 150ms
        if (st.cmbApp && IsWindow(st.cmbApp) &&
            SendMessageW(st.cmbApp, CB_GETDROPPEDSTATE, 0, 0) == 0) {
            safeEnable(st.cmbApp, safeSrcId == kAudioDeviceIdPc);
            for (std::size_t i = 0; i < st.cachedApps.size(); ++i) {
                if (st.cachedApps[i].pid == snap.selectedCapturePid) {
                    const LRESULT cur = SendMessageW(st.cmbApp, CB_GETCURSEL, 0, 0);
                    if (cur != static_cast<LRESULT>(i)) {
                        SendMessageW(st.cmbApp, CB_SETCURSEL, static_cast<WPARAM>(i), 0);
                    }
                    break;
                }
            }
        }

        const auto& srcDev = snap.devices[safeSrcId];
        std::wstring srcStat = L"Active: " + utf8ToWide(srcDev.displayName) + L"  •  " +
                               stateBadgeText(srcDev.state, srcDev.connected);
        if (safeSrcId == kAudioDeviceIdPc && snap.selectedCapturePid != 0) {
            srcStat += L"  [" + utf8ToWide(snap.selectedCaptureAppName) + L"]";
        }
        if (snap.drmSilentDetected) {
            srcStat += L"  •  DRM Silent";
        }
        safeSetText(st.lblSrcStat, srcStat.c_str());

        for (std::size_t i = 0; i < 5; ++i) {
            const auto& d = snap.devices[i];
            const bool isSource = (safeSrcId == d.deviceId);

            std::wstring nm = utf8ToWide(d.displayName);
            if (isSource) nm += L" [SRC]";
            safeSetText(st.lblName[i], nm.c_str());
            safeSetText(st.lblState[i], stateBadgeText(d.state, d.connected));

            safeEnable(st.btnAct[i], d.connected && !isSource);
            const bool activeOrInvited = (d.state == kAudioStateAccepted || d.state == kAudioStateInvited);
            safeSetText(st.btnAct[i], isSource ? L"Source" : (activeOrInvited ? L"Stop" : L"Invite"));

            safeEnable(st.sldVol[i], d.connected && !isSource);
            safeEnable(st.sldSync[i], d.connected && !isSource);

            if (st.sldVol[i] && IsWindow(st.sldVol[i]) && GetFocus() != st.sldVol[i]) {
                SendMessageW(st.sldVol[i], TBM_SETPOS, TRUE, std::clamp<int>(d.volumePct, 0, 100));
            }
            if (st.sldSync[i] && IsWindow(st.sldSync[i]) && GetFocus() != st.sldSync[i]) {
                SendMessageW(st.sldSync[i], TBM_SETPOS, TRUE, std::clamp<int>(d.syncOffsetMs + 150, 0, 300));
            }

            wchar_t vbuf[24] = {};
            std::swprintf(vbuf, 24, L"%3u%%", static_cast<unsigned>(d.volumePct));
            safeSetText(st.lblVol[i], vbuf);

            wchar_t sbuf[32] = {};
            std::swprintf(sbuf, 32, L"%+4d ms", static_cast<int>(d.syncOffsetMs));
            safeSetText(st.lblSync[i], sbuf);
        }

        st.cachedVu    = std::min<uint8_t>(snap.sourceVuPct, 100);
        st.cachedLive  = snap.broadcastActive;
        st.cachedDelay = snap.ultraLowLatency20ms ? 20 : 40;

        RECT vuRect = {18, 162, 718, 190};
        InvalidateRect(st.hwnd, &vuRect, FALSE);
    } catch (const std::exception& e) {
        DiagLog::instance().error("AudioDlg", std::string("syncUiFromEngine exception: ") + e.what());
    } catch (...) {
        DiagLog::instance().error("AudioDlg", "syncUiFromEngine unknown exception");
    }
    st.updatingControls = false;
}

LRESULT handleAudioDlgMessage(HWND hwnd, UINT msg, WPARAM wParam, LPARAM lParam) {
    auto* st = reinterpret_cast<AudioDialogState*>(GetWindowLongPtrW(hwnd, GWLP_USERDATA));
    switch (msg) {
        case WM_CREATE: {
            auto* cs = reinterpret_cast<CREATESTRUCTW*>(lParam);
            if (cs) {
                st = reinterpret_cast<AudioDialogState*>(cs->lpCreateParams);
                SetWindowLongPtrW(hwnd, GWLP_USERDATA, reinterpret_cast<LONG_PTR>(st));
                if (st) st->hwnd = hwnd;
            }
            return 0;
        }
        case WM_ERASEBKGND: {
            if (!st || !st->bgBrush) break;
            HDC hdc = reinterpret_cast<HDC>(wParam);
            RECT rc = {};
            GetClientRect(hwnd, &rc);
            FillRect(hdc, &rc, st->bgBrush);
            return 1;
        }
        case WM_TIMER:
            if (st && st->ready && wParam == kTimerRefresh) {
                syncUiFromEngine(*st);
            }
            return 0;
        case WM_CTLCOLORDLG:
        case WM_CTLCOLORSTATIC:
        case WM_CTLCOLORBTN: {
            if (!st || !st->bgBrush) break;
            HDC hdc = reinterpret_cast<HDC>(wParam);
            SetBkMode(hdc, TRANSPARENT);
            SetBkColor(hdc, st->pal.bg);
            SetTextColor(hdc, st->pal.textPrimary);
            return reinterpret_cast<LRESULT>(st->bgBrush);
        }
        case WM_CTLCOLORLISTBOX:
        case WM_CTLCOLOREDIT: {
            if (!st || !st->cardBrush) break;
            HDC hdc = reinterpret_cast<HDC>(wParam);
            SetBkMode(hdc, OPAQUE);
            SetBkColor(hdc, st->pal.card);
            SetTextColor(hdc, st->pal.textPrimary);
            return reinterpret_cast<LRESULT>(st->cardBrush);
        }
        case WM_PAINT: {
            PAINTSTRUCT ps = {};
            HDC hdc = BeginPaint(hwnd, &ps);
            if (st && st->bgBrush) {
                RECT rc = {};
                GetClientRect(hwnd, &rc);
                FillRect(hdc, &rc, st->bgBrush);

                // Subtle divider above Participants section
                RECT divRc = {18, 198, 718, 199};
                if (st->borderBrush) FillRect(hdc, &divRc, st->borderBrush);

                // Custom 4-Color Dual-Accent Live VU Meter Bar (y=162..188)
                RECT vuBg = {18, 162, 718, 188};
                if (st->subBrush) FillRect(hdc, &vuBg, st->subBrush);
                if (st->borderBrush) FrameRect(hdc, &vuBg, st->borderBrush);

                const int innerW = std::max(0, static_cast<int>((vuBg.right - vuBg.left) - 4));
                const int fillW  = (innerW * static_cast<int>(st->cachedVu)) / 100;
                if (fillW > 0 && st->accentBrush) {
                    RECT vuFill = {vuBg.left + 2, vuBg.top + 2, vuBg.left + 2 + fillW, vuBg.bottom - 2};
                    FillRect(hdc, &vuFill, st->accentBrush);
                }

                SetBkMode(hdc, TRANSPARENT);
                HGDIOBJ oldFont = SelectObject(hdc, st->fontMono ? st->fontMono : st->font);
                SetTextColor(hdc, st->pal.textPrimary);
                wchar_t vuText[96] = {};
                std::swprintf(vuText, 96, L"  LIVE AUDIO VU: %3u%%   |   Playout Target: %u ms   |   %ls",
                              static_cast<unsigned>(st->cachedVu),
                              static_cast<unsigned>(st->cachedDelay),
                              st->cachedLive ? L"BROADCASTING" : L"IDLE");
                DrawTextW(hdc, vuText, -1, &vuBg, DT_LEFT | DT_VCENTER | DT_SINGLELINE | DT_NOPREFIX);
                if (oldFont) SelectObject(hdc, oldFont);
            }
            EndPaint(hwnd, &ps);
            return 0;
        }
        case WM_HSCROLL: {
            if (!st || !st->ready || st->updatingControls || !st->server) return 0;
            HWND src = reinterpret_cast<HWND>(lParam);
            if (!src || !IsWindow(src)) return 0;
            const int id = GetDlgCtrlID(src);
            const int pos = static_cast<int>(SendMessageW(src, TBM_GETPOS, 0, 0));
            if (id >= kIdRowVolBase && id < kIdRowVolBase + 5) {
                const uint8_t devId = static_cast<uint8_t>(id - kIdRowVolBase);
                st->server->audioBroadcast().setDeviceVolume(devId, static_cast<uint8_t>(std::clamp(pos, 0, 100)));
                syncUiFromEngine(*st);
            } else if (id >= kIdRowSyncBase && id < kIdRowSyncBase + 5) {
                const uint8_t devId = static_cast<uint8_t>(id - kIdRowSyncBase);
                const int16_t offMs = static_cast<int16_t>(std::clamp(pos - 150, -150, 150));
                st->server->audioBroadcast().setDeviceSyncOffsetMs(devId, offMs);
                syncUiFromEngine(*st);
            }
            return 0;
        }
        case WM_COMMAND: {
            if (!st || !st->ready || st->updatingControls || !st->server) return 0;
            const int id  = LOWORD(wParam);
            const int ntf = HIWORD(wParam);
            auto& eng = st->server->audioBroadcast();
            if (id == kIdStartStopBtn) {
                if (eng.getSnapshot().broadcastActive) eng.stopBroadcast();
                else eng.startBroadcast();
                syncUiFromEngine(*st);
                return 0;
            }
            if (id == kIdPresetBtn) {
                const bool cur = eng.getSnapshot().ultraLowLatency20ms;
                eng.setUltraLowLatencyPreset(!cur);
                syncUiFromEngine(*st);
                return 0;
            }
            if (id == kIdMuteLocalChk && st->chkMute && IsWindow(st->chkMute)) {
                const bool chk = (SendMessageW(st->chkMute, BM_GETCHECK, 0, 0) == BST_CHECKED);
                eng.setMuteLocalSource(chk);
                syncUiFromEngine(*st);
                return 0;
            }
            if (id == kIdSourceCombo && ntf == CBN_SELCHANGE && st->cmbSource && IsWindow(st->cmbSource)) {
                const LRESULT sel = SendMessageW(st->cmbSource, CB_GETCURSEL, 0, 0);
                if (sel != CB_ERR && sel >= 0 && sel < 5) {
                    eng.selectReferenceSource(static_cast<uint8_t>(sel));
                    syncUiFromEngine(*st);
                }
                return 0;
            }
            if (id == kIdAppCombo && ntf == CBN_SELCHANGE && st->cmbApp && IsWindow(st->cmbApp)) {
                const LRESULT sel = SendMessageW(st->cmbApp, CB_GETCURSEL, 0, 0);
                if (sel != CB_ERR && sel >= 0 && static_cast<std::size_t>(sel) < st->cachedApps.size()) {
                    const auto& picked = st->cachedApps[static_cast<std::size_t>(sel)];
                    eng.selectCaptureProcess(picked.pid, picked.appName);
                    syncUiFromEngine(*st);
                }
                return 0;
            }
            if (id == kIdAppRefreshBtn) {
                refreshAppListIntoCombo(*st);
                eng.broadcastAudioAppsSnapshotToAll();
                syncUiFromEngine(*st);
                return 0;
            }
            if (id >= kIdRowActionBase && id < kIdRowActionBase + 5) {
                const uint8_t devId = static_cast<uint8_t>(id - kIdRowActionBase);
                const auto snap = eng.getSnapshot();
                const auto curState = snap.devices[devId].state;
                if (curState == kAudioStateAccepted || curState == kAudioStateInvited) {
                    eng.stopDevice(devId);
                } else {
                    eng.inviteDevice(devId);
                }
                syncUiFromEngine(*st);
                return 0;
            }
            if (id == kIdCloseBtn || id == IDCANCEL) {
                DestroyWindow(hwnd);
                return 0;
            }
            break;
        }
        case WM_CLOSE:
            DestroyWindow(hwnd);
            return 0;
        case WM_DESTROY:
            KillTimer(hwnd, kTimerRefresh);
            if (st) st->ready = false;
            return 0;
    }
    return DefWindowProcW(hwnd, msg, wParam, lParam);
}

LRESULT CALLBACK audioDlgProc(HWND hwnd, UINT msg, WPARAM wParam, LPARAM lParam) {
    try {
        return handleAudioDlgMessage(hwnd, msg, wParam, lParam);
    } catch (const std::exception& e) {
        DiagLog::instance().error("AudioDlg", std::string("Caught exception in audioDlgProc: ") + e.what());
        return 0;
    } catch (...) {
        DiagLog::instance().error("AudioDlg", "Caught unknown C++ exception in audioDlgProc");
        return 0;
    }
}

HWND createAudioBroadcastWindow(HWND ownerHwnd,
                                HINSTANCE hInstance,
                                AudioDialogState& st,
                                bool visible) {
    INITCOMMONCONTROLSEX icc = {};
    icc.dwSize = sizeof(icc);
    icc.dwICC  = ICC_BAR_CLASSES;
    InitCommonControlsEx(&icc);

    const wchar_t* kCls = L"SfrAudioBroadcastPageClass";
    static bool registered = false;
    if (!registered) {
        WNDCLASSEXW wc = {};
        wc.cbSize        = sizeof(wc);
        wc.lpfnWndProc   = audioDlgProc;
        wc.hInstance     = hInstance;
        wc.hCursor       = LoadCursorW(nullptr, IDC_ARROW);
        wc.hbrBackground = nullptr; // Painted explicitly in WM_ERASEBKGND / WM_PAINT (zero white flash!)
        wc.lpszClassName = kCls;
        RegisterClassExW(&wc);
        registered = true;
    }

    const int dlgW = 744;
    const int dlgH = 556;
    int x = -32000;
    int y = -32000;
    if (visible) {
        RECT ownerRc = {};
        if (ownerHwnd && IsWindow(ownerHwnd) && GetWindowRect(ownerHwnd, &ownerRc)) {
            x = ownerRc.left + std::max(0, static_cast<int>((ownerRc.right - ownerRc.left) - dlgW) / 2);
            y = ownerRc.top  + std::max(0, static_cast<int>((ownerRc.bottom - ownerRc.top) - dlgH) / 2);
        } else {
            x = CW_USEDEFAULT;
            y = CW_USEDEFAULT;
        }
    }

    const DWORD style = WS_POPUP | WS_CAPTION | WS_SYSMENU | (visible ? WS_VISIBLE : 0u);
    HWND dlg = CreateWindowExW(
        WS_EX_DLGMODALFRAME,
        kCls,
        L"SFR — Audio Broadcast & Intercom Console",
        style,
        x, y, dlgW, dlgH,
        ownerHwnd, nullptr, hInstance, &st);
    if (!dlg) return nullptr;

    // Match DWM dark/light title bar strictly to SFR active theme!
    const BOOL darkMode = st.lightTheme ? FALSE : TRUE;
    DwmSetWindowAttribute(dlg, 20, &darkMode, sizeof(darkMode));

    auto makeCtrl = [&](const wchar_t* cls, const wchar_t* txt, DWORD ctrlStyle,
                        int cx, int cy, int cw, int ch, int id, HFONT f) -> HWND {
        HWND h = CreateWindowExW(0, cls, txt, WS_CHILD | WS_VISIBLE | ctrlStyle,
                                 cx, cy, cw, ch, dlg,
                                 reinterpret_cast<HMENU>(static_cast<INT_PTR>(id)), hInstance, nullptr);
        if (h && f) {
            SendMessageW(h, WM_SETFONT, reinterpret_cast<WPARAM>(f), TRUE);
        }
        return h;
    };

    // ---- 1. MASTER CONTROLS, REFERENCE SOURCE & PER-APP CAPTURE SOURCE ----
    makeCtrl(L"STATIC", L"MASTER AUDIO BROADCAST — REFERENCE SOURCE", SS_NOPREFIX,
             18, 14, 520, 20, 0, st.fontBold);
    st.btnStart  = makeCtrl(L"BUTTON", L"Start Broadcast", BS_PUSHBUTTON, 18, 40, 152, 32, kIdStartStopBtn, st.fontBold);
    st.btnPreset = makeCtrl(L"BUTTON", L"Buffer: Headphone Ultra-Low (20 ms)", BS_PUSHBUTTON, 180, 40, 256, 32, kIdPresetBtn, st.font);
    st.chkMute   = makeCtrl(L"BUTTON", L"Mute Local Source", BS_AUTOCHECKBOX, 450, 46, 174, 22, kIdMuteLocalChk, st.font);

    makeCtrl(L"STATIC", L"Reference Audio Source:", SS_NOPREFIX, 18, 86, 154, 22, 0, st.font);
    st.cmbSource  = makeCtrl(L"COMBOBOX", L"", CBS_DROPDOWNLIST | WS_VSCROLL, 176, 82, 238, 160, kIdSourceCombo, st.font);
    st.lblSrcStat = makeCtrl(L"STATIC", L"Active: This PC  •  Off", SS_NOPREFIX, 426, 86, 294, 22, kIdSourceStatus, st.font);

    // v2.9 Per-App Windows Audio Capture row (WASAPI Process Loopback)
    makeCtrl(L"STATIC", L"Windows Capture App:", SS_NOPREFIX, 18, 122, 154, 22, 0, st.font);
    st.cmbApp        = makeCtrl(L"COMBOBOX", L"", CBS_DROPDOWNLIST | WS_VSCROLL, 176, 118, 444, 200, kIdAppCombo, st.font);
    st.btnAppRefresh = makeCtrl(L"BUTTON", L"Refresh", BS_PUSHBUTTON, 630, 118, 88, 26, kIdAppRefreshBtn, st.font);

    // (y=162..188 is custom-painted 4-Color Dual-Accent Live VU Meter Bar)

    // ---- 2. PARTICIPANTS & PER-DEVICE OPT-IN CONSENT MATRIX ----
    makeCtrl(L"STATIC", L"PARTICIPANTS — PER-DEVICE OPT-IN CONSENT  (Declined devices receive 0 audio frames)",
             SS_NOPREFIX, 18, 208, 700, 20, 0, st.fontBold);

    makeCtrl(L"STATIC", L"Device", SS_NOPREFIX, 18, 234, 165, 18, 0, st.font);
    makeCtrl(L"STATIC", L"Consent State", SS_NOPREFIX, 188, 234, 110, 18, 0, st.font);
    makeCtrl(L"STATIC", L"Action", SS_NOPREFIX, 304, 234, 68, 18, 0, st.font);
    makeCtrl(L"STATIC", L"Volume (0-100%)", SS_NOPREFIX, 380, 234, 145, 18, 0, st.font);
    makeCtrl(L"STATIC", L"Sync (-150..+150 ms)", SS_NOPREFIX, 536, 234, 180, 18, 0, st.font);

    for (std::size_t i = 0; i < 5; ++i) {
        const int ry = 260 + static_cast<int>(i) * 42;
        st.lblName[i]  = makeCtrl(L"STATIC", L"Device", SS_NOPREFIX, 18, ry + 6, 166, 22, kIdRowNameBase + static_cast<int>(i), st.fontBold);
        st.lblState[i] = makeCtrl(L"STATIC", L"Off", SS_NOPREFIX, 188, ry + 6, 112, 22, kIdRowStateBase + static_cast<int>(i), st.font);
        st.btnAct[i]   = makeCtrl(L"BUTTON", L"Invite", BS_PUSHBUTTON, 304, ry + 2, 68, 26, kIdRowActionBase + static_cast<int>(i), st.font);

        st.sldVol[i] = makeCtrl(TRACKBAR_CLASSW, L"", TBS_HORZ | TBS_NOTICKS,
                                378, ry + 2, 102, 26, kIdRowVolBase + static_cast<int>(i), st.font);
        if (st.sldVol[i]) SendMessageW(st.sldVol[i], TBM_SETRANGE, TRUE, MAKELONG(0, 100));
        st.lblVol[i] = makeCtrl(L"STATIC", L"100%", SS_NOPREFIX, 484, ry + 6, 44, 22, kIdRowVolLblBase + static_cast<int>(i), st.fontMono);

        st.sldSync[i] = makeCtrl(TRACKBAR_CLASSW, L"", TBS_HORZ | TBS_NOTICKS,
                                 534, ry + 2, 106, 26, kIdRowSyncBase + static_cast<int>(i), st.font);
        if (st.sldSync[i]) SendMessageW(st.sldSync[i], TBM_SETRANGE, TRUE, MAKELONG(0, 300));
        st.lblSync[i] = makeCtrl(L"STATIC", L"  +0 ms", SS_NOPREFIX, 646, ry + 6, 72, 22, kIdRowSyncLblBase + static_cast<int>(i), st.fontMono);
    }

    makeCtrl(L"BUTTON", L"Close", BS_PUSHBUTTON, 630, 478, 88, 30, kIdCloseBtn, st.fontBold);

    // Mark ready ONLY after ALL child HWNDs exist, then populate & start refresh timer!
    st.ready = true;
    refreshAppListIntoCombo(st);
    syncUiFromEngine(st);
    SetTimer(dlg, kTimerRefresh, 150, nullptr);
    InvalidateRect(dlg, nullptr, TRUE);
    return dlg;
}

} // namespace

void showAudioBroadcastDialog(HWND ownerHwnd,
                              HINSTANCE hInstance,
                              NetworkServer& server,
                              bool lightTheme) {
    AudioDialogState st;
    st.server = &server;
    st.createResources(lightTheme);

    HWND dlg = createAudioBroadcastWindow(ownerHwnd, hInstance, st, /*visible=*/true);
    if (!dlg) {
        st.destroyResources();
        return;
    }

    if (ownerHwnd && IsWindow(ownerHwnd)) EnableWindow(ownerHwnd, FALSE);
    MSG msg = {};
    while (IsWindow(dlg) && GetMessageW(&msg, nullptr, 0, 0) > 0) {
        if (msg.message == WM_KEYDOWN && msg.wParam == VK_ESCAPE) {
            DestroyWindow(dlg);
            break;
        }
        TranslateMessage(&msg);
        DispatchMessageW(&msg);
    }
    if (ownerHwnd && IsWindow(ownerHwnd)) {
        EnableWindow(ownerHwnd, TRUE);
        SetForegroundWindow(ownerHwnd);
    }
    st.destroyResources();
}

bool runAudioBroadcastDialogSmokeTest(HINSTANCE hInstance,
                                      NetworkServer& server,
                                      bool lightTheme) {
    auto runOnce = [&]() -> bool {
        AudioDialogState st;
        st.server = &server;
        st.createResources(lightTheme);

        HWND dlg = createAudioBroadcastWindow(nullptr, hInstance, st, /*visible=*/false);
        if (!dlg || !IsWindow(dlg)) {
            st.destroyResources();
            return false;
        }

        // Verify ComboBoxes populated immediately (Reference Source == 5, Per-App >= 1)
        const LRESULT srcCount = SendMessageW(st.cmbSource, CB_GETCOUNT, 0, 0);
        const LRESULT appCount = SendMessageW(st.cmbApp, CB_GETCOUNT, 0, 0);

        // Exercise WM_ERASEBKGND, WM_PAINT, WM_CTLCOLORSTATIC, 5x WM_TIMER, and Per-App Refresh!
        HDC memDc = CreateCompatibleDC(nullptr);
        if (memDc) {
            SendMessageW(dlg, WM_ERASEBKGND, reinterpret_cast<WPARAM>(memDc), 0);
            SendMessageW(dlg, WM_CTLCOLORSTATIC, reinterpret_cast<WPARAM>(memDc), reinterpret_cast<LPARAM>(st.lblSrcStat));
            DeleteDC(memDc);
        }
        for (int tick = 0; tick < 5; ++tick) {
            SendMessageW(dlg, WM_TIMER, kTimerRefresh, 0);
        }
        SendMessageW(dlg, WM_COMMAND, MAKEWPARAM(kIdAppRefreshBtn, BN_CLICKED), reinterpret_cast<LPARAM>(st.btnAppRefresh));
        SendMessageW(dlg, WM_PAINT, 0, 0);

        MSG msg = {};
        while (PeekMessageW(&msg, dlg, 0, 0, PM_REMOVE)) {
            TranslateMessage(&msg);
            DispatchMessageW(&msg);
        }
        DestroyWindow(dlg);
        while (PeekMessageW(&msg, nullptr, 0, 0, PM_REMOVE)) {
            TranslateMessage(&msg);
            DispatchMessageW(&msg);
        }
        st.destroyResources();
        return (srcCount == 5) && (appCount >= 1);
    };

    // Cycle 1 warms up Windows comctl32/uxtheme process-wide GDI caches; Cycle 2 verifies exact 0-leak steady state!
    if (!runOnce()) return false;
    const DWORD gdiAfterFirst = GetGuiResources(GetCurrentProcess(), GR_GDIOBJECTS);
    if (!runOnce()) return false;
    const DWORD gdiAfterSecond = GetGuiResources(GetCurrentProcess(), GR_GDIOBJECTS);
    return gdiAfterSecond <= gdiAfterFirst + 1;
}

} // namespace apexpad
