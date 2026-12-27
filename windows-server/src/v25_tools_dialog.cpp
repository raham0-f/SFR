#include "v25_tools_dialog.h"
#include "desktop_helpers.h"
#include "diag_log.h"

#include <commdlg.h>
#include <dwmapi.h>

#include <algorithm>
#include <cstdio>
#include <sstream>
#include <string>
#include <vector>

namespace apexpad {

namespace {

constexpr int kIdTrustedList   = 401;
constexpr int kIdRevokeBtn     = 402;
constexpr int kIdReqAuthChk    = 403;
constexpr int kIdStrictUsbChk  = 404;

constexpr int kIdRaceEnChk     = 410;
constexpr int kIdRaceSrcCombo  = 411;
constexpr int kIdRacePortEdit  = 412;
constexpr int kIdRaceApplyBtn  = 413;

constexpr int kIdDiagText      = 420;
constexpr int kIdDiagResetBtn  = 421;
constexpr int kIdDiagCopyBtn   = 422;
constexpr int kIdDiagLogCopy   = 423;
constexpr int kIdDiagLogExport = 424;

constexpr int kIdExportBtn     = 430;
constexpr int kIdImportBtn     = 431;
constexpr int kIdSyncDeckBtn   = 432;
constexpr int kIdStatusLabel   = 439;
constexpr int kIdCloseBtn      = 440;

constexpr UINT_PTR kDiagTimerId = 91;

struct ToolsDialogState {
    NetworkServer*            server  = nullptr;
    const DesktopUiPrefHooks* hooks   = nullptr;
    HFONT                     font    = nullptr;
    HFONT                     boldFont = nullptr;
    bool                      done    = false;

    HWND hTrustedList  = nullptr;
    HWND hReqAuthChk   = nullptr;
    HWND hStrictUsbChk = nullptr;
    HWND hRaceEnChk    = nullptr;
    HWND hRaceSrcCombo = nullptr;
    HWND hRacePortEdit = nullptr;
    HWND hDiagText     = nullptr;
    HWND hStatus       = nullptr;

    std::vector<std::string> trustedIdOrder;
};

void setStatus(ToolsDialogState& st, const std::wstring& msg) {
    if (st.hStatus) SetWindowTextW(st.hStatus, msg.c_str());
}

void refreshTrustedList(ToolsDialogState& st) {
    SendMessageW(st.hTrustedList, LB_RESETCONTENT, 0, 0);
    st.trustedIdOrder.clear();
    const auto list = st.server->packetAuth().listTrustedDevices();
    if (list.empty()) {
        SendMessageW(st.hTrustedList, LB_ADDSTRING, 0,
                     reinterpret_cast<LPARAM>(L"(No paired LAN devices yet — scan QR or approve on connect)"));
        return;
    }
    for (const auto& d : list) {
        std::string shortId = (d.deviceIdHex.size() >= 8) ? d.deviceIdHex.substr(0, 8) : d.deviceIdHex;
        std::wstring line = utf8ToWide(d.deviceName) + L"   [ID: " + utf8ToWide(shortId) + L"...]";
        SendMessageW(st.hTrustedList, LB_ADDSTRING, 0, reinterpret_cast<LPARAM>(line.c_str()));
        st.trustedIdOrder.push_back(d.deviceIdHex);
    }
}

std::wstring buildDiagnosticsSummaryW(NetworkServer& server) {
    const auto snap = server.getProfilerSnapshot();
    const auto env  = server.getNetworkReport();
    wchar_t buf[512] = {};
    std::swprintf(
        buf, 512,
        L"Live RTT: %.1f ms   |   Min: %.1f ms   |   Avg: %.1f ms   |   P95: %.1f ms\r\n"
        L"RFC 3550 Jitter: %.2f ms   |   RX: %u Hz   |   TX: %u Hz   |   Loss: %.1f%%   |   OOO: %llu\r\n"
        L"VPN TUN: %ls   |   Blocked Untrusted LAN: %llu   |   Hint: %ls",
        snap.liveRttMs, snap.minRttMs, snap.avgRttMs, snap.p95RttMs,
        snap.jitterMs, snap.rxHz, snap.txHz, snap.packetLossPct,
        static_cast<unsigned long long>(snap.outOfOrderCount),
        env.tunVpnDetected ? (env.routeHijackedByTun ? L"Intercepting LAN!" : L"Bypassed OK") : L"None",
        static_cast<unsigned long long>(server.packetAuth().blockedUntrustedCount()),
        utf8ToWide(snap.hint).c_str());
    return buf;
}

void refreshDiagnostics(ToolsDialogState& st) {
    if (!st.hDiagText) return;
    const std::wstring text = buildDiagnosticsSummaryW(*st.server);
    SetWindowTextW(st.hDiagText, text.c_str());
}

LRESULT CALLBACK toolsDialogProc(HWND hwnd, UINT msg, WPARAM wParam, LPARAM lParam) {
    auto* st = reinterpret_cast<ToolsDialogState*>(GetWindowLongPtrW(hwnd, GWLP_USERDATA));
    switch (msg) {
        case WM_NCCREATE: {
            auto* cs = reinterpret_cast<CREATESTRUCTW*>(lParam);
            SetWindowLongPtrW(hwnd, GWLP_USERDATA, reinterpret_cast<LONG_PTR>(cs->lpCreateParams));
            return TRUE;
        }
        case WM_TIMER:
            if (st && wParam == kDiagTimerId) {
                refreshDiagnostics(*st);
            }
            return 0;

        case WM_COMMAND: {
            if (!st) break;
            const int id = LOWORD(wParam);
            switch (id) {
                case kIdReqAuthChk: {
                    const bool req = (SendMessageW(st->hReqAuthChk, BM_GETCHECK, 0, 0) == BST_CHECKED);
                    st->server->packetAuth().setRequireAuthOnLan(req);
                    setStatus(*st, req ? L"LAN Device Pairing & SipHash-2-4 Auth enabled."
                                       : L"Warning: LAN Auth disabled (open mode).");
                    break;
                }
                case kIdStrictUsbChk: {
                    const bool strict = (SendMessageW(st->hStrictUsbChk, BM_GETCHECK, 0, 0) == BST_CHECKED);
                    st->server->packetAuth().setStrictUsbAuth(strict);
                    setStatus(*st, strict ? L"Strict Auth enabled for USB loopback too."
                                          : L"USB ADB loopback remains frictionless.");
                    break;
                }
                case kIdRevokeBtn: {
                    const int sel = static_cast<int>(SendMessageW(st->hTrustedList, LB_GETCURSEL, 0, 0));
                    if (sel >= 0 && sel < static_cast<int>(st->trustedIdOrder.size())) {
                        if (st->server->packetAuth().revokeTrustedDevice(st->trustedIdOrder[static_cast<std::size_t>(sel)])) {
                            refreshTrustedList(*st);
                            setStatus(*st, L"Revoked trusted device & cleared its session key.");
                        }
                    }
                    break;
                }
                case kIdRaceSrcCombo: {
                    if (HIWORD(wParam) == CBN_SELCHANGE) {
                        const int sel = static_cast<int>(SendMessageW(st->hRaceSrcCombo, CB_GETCURSEL, 0, 0));
                        const auto cfg = st->server->racingTelemetry().getConfig();
                        const uint16_t p = (sel == 1) ? cfg.forzaPort : cfg.f1Port;
                        SetWindowTextW(st->hRacePortEdit, std::to_wstring(p).c_str());
                    }
                    break;
                }
                case kIdRaceApplyBtn: {
                    auto cfg = st->server->racingTelemetry().getConfig();
                    cfg.enabled = (SendMessageW(st->hRaceEnChk, BM_GETCHECK, 0, 0) == BST_CHECKED);
                    const int sel = static_cast<int>(SendMessageW(st->hRaceSrcCombo, CB_GETCURSEL, 0, 0));
                    cfg.source = (sel == 1) ? RacingTelemetrySource::ForzaDataOut : RacingTelemetrySource::F1Udp;
                    wchar_t pBuf[16] = {};
                    GetWindowTextW(st->hRacePortEdit, pBuf, 16);
                    int p = _wtoi(pBuf);
                    if (p >= 1024 && p <= 65535) {
                        if (cfg.source == RacingTelemetrySource::ForzaDataOut) cfg.forzaPort = static_cast<uint16_t>(p);
                        else cfg.f1Port = static_cast<uint16_t>(p);
                    }
                    st->server->racingTelemetry().setConfig(cfg);
                    setStatus(*st, cfg.enabled
                                       ? (cfg.source == RacingTelemetrySource::ForzaDataOut
                                              ? L"Forza Data Out UDP telemetry saved (active in F1 Mode)."
                                              : L"F1 Series UDP telemetry saved (active in F1 Mode).")
                                       : L"Racing UDP telemetry disabled.");
                    break;
                }
                case kIdDiagResetBtn:
                    st->server->networkProfiler().reset();
                    refreshDiagnostics(*st);
                    setStatus(*st, L"Network & Jitter Profiler statistics reset.");
                    break;

                case kIdDiagCopyBtn: {
                    const std::wstring wsum = buildDiagnosticsSummaryW(*st->server);
                    const int n = WideCharToMultiByte(CP_UTF8, 0, wsum.c_str(), -1, nullptr, 0, nullptr, nullptr);
                    std::string utf8(n > 1 ? static_cast<std::size_t>(n - 1) : 0, '\0');
                    if (n > 1) WideCharToMultiByte(CP_UTF8, 0, wsum.c_str(), -1, utf8.data(), n, nullptr, nullptr);
                    if (copyUtf8ToClipboard(hwnd, utf8)) {
                        setStatus(*st, L"Diagnostic summary copied to clipboard.");
                    }
                    break;
                }
                case kIdDiagLogCopy: {
                    const std::string dump = DiagLog::instance().dumpRingText();
                    if (copyUtf8ToClipboard(hwnd, dump.empty() ? "(Diagnostic ring buffer empty)" : dump)) {
                        setStatus(*st, L"Copied full SFR Diagnostic Ring Log (64 KB) to clipboard.");
                    }
                    break;
                }
                case kIdDiagLogExport: {
                    wchar_t pathBuf[MAX_PATH] = L"sfr_diag_export.log";
                    OPENFILENAMEW ofn = {};
                    ofn.lStructSize = sizeof(ofn);
                    ofn.hwndOwner   = hwnd;
                    ofn.lpstrFilter = L"SFR Diagnostic Log (*.log)\0*.log\0Text Files (*.txt)\0*.txt\0";
                    ofn.lpstrFile   = pathBuf;
                    ofn.nMaxFile    = MAX_PATH;
                    ofn.lpstrDefExt = L"log";
                    ofn.Flags       = OFN_OVERWRITEPROMPT | OFN_PATHMUSTEXIST;
                    if (GetSaveFileNameW(&ofn)) {
                        const int n = WideCharToMultiByte(CP_UTF8, 0, pathBuf, -1, nullptr, 0, nullptr, nullptr);
                        std::string outPath(n > 1 ? static_cast<std::size_t>(n - 1) : 0, '\0');
                        if (n > 1) WideCharToMultiByte(CP_UTF8, 0, pathBuf, -1, outPath.data(), n, nullptr, nullptr);
                        if (DiagLog::instance().exportToFile(outPath)) {
                            setStatus(*st, L"Exported diagnostic log cleanly.");
                        } else {
                            setStatus(*st, L"Failed to write diagnostic log file.");
                        }
                    }
                    break;
                }
                case kIdExportBtn: {
                    if (st->hooks && st->hooks->buildBackupBundle) {
                        std::string outPath;
                        const auto bundle = st->hooks->buildBackupBundle();
                        if (ConfigBackupManager::promptExportBundleDialog(hwnd, bundle, outPath)) {
                            setStatus(*st, L"Exported .apexpad backup (pairing keys excluded).");
                            st->server->appendLog("Exported .apexpad backup: " + outPath);
                        }
                    }
                    break;
                }
                case kIdImportBtn: {
                    if (st->hooks && st->hooks->applyBackupBundle) {
                        DesktopBackupBundle bundle;
                        std::string inPath;
                        if (ConfigBackupManager::promptImportBundleDialog(hwnd, bundle, inPath)) {
                            st->hooks->applyBackupBundle(bundle);
                            refreshTrustedList(*st);
                            setStatus(*st, L"Imported .apexpad backup & synced Stream Deck.");
                            st->server->appendLog("Imported .apexpad backup: " + inPath);
                        } else if (!inPath.empty()) {
                            setStatus(*st, L"Invalid or unsupported .apexpad backup file.");
                        }
                    }
                    break;
                }
                case kIdSyncDeckBtn: {
                    if (st->hooks && st->hooks->getDeckConfig && st->hooks->saveAndSyncDeck) {
                        const auto deck = st->hooks->getDeckConfig();
                        st->hooks->saveAndSyncDeck(deck);
                        const std::string json = ConfigBackupManager::serializeStreamDeckSyncJson(deck);
                        const int sent = st->server->sendConfigSyncToClients(
                            json, kConfigSyncFlagPcToPhone | kConfigSyncFlagStreamDeck);
                        setStatus(*st, sent > 0
                                           ? L"Stream Deck metadata synced to connected phone(s)."
                                           : L"Saved apexpad_deck.json (no phone connected right now).");
                    }
                    break;
                }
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

void showV25ToolsDialog(HWND ownerHwnd,
                        HINSTANCE hInstance,
                        NetworkServer& server,
                        const DesktopUiPrefHooks& hooks) {
    static bool sClassReg = false;
    const wchar_t* kCls = L"ApexPadV25ToolsDlgClass";
    if (!sClassReg) {
        WNDCLASSEXW wc = {};
        wc.cbSize        = sizeof(wc);
        wc.lpfnWndProc   = toolsDialogProc;
        wc.hInstance     = hInstance;
        wc.hCursor       = LoadCursorW(nullptr, IDC_ARROW);
        wc.hbrBackground = reinterpret_cast<HBRUSH>(COLOR_WINDOW + 1);
        wc.lpszClassName = kCls;
        sClassReg = (RegisterClassExW(&wc) != 0);
    }

    ToolsDialogState st;
    st.server = &server;
    st.hooks  = &hooks;
    st.font   = CreateFontW(-13, 0, 0, 0, FW_NORMAL, FALSE, FALSE, FALSE,
                            DEFAULT_CHARSET, OUT_DEFAULT_PRECIS, CLIP_DEFAULT_PRECIS,
                            CLEARTYPE_QUALITY, DEFAULT_PITCH | FF_SWISS, L"Segoe UI");
    st.boldFont = CreateFontW(-13, 0, 0, 0, FW_SEMIBOLD, FALSE, FALSE, FALSE,
                              DEFAULT_CHARSET, OUT_DEFAULT_PRECIS, CLIP_DEFAULT_PRECIS,
                              CLEARTYPE_QUALITY, DEFAULT_PITCH | FF_SWISS, L"Segoe UI");

    const int W = 680;
    const int H = 560;
    RECT rc = {};
    GetWindowRect(ownerHwnd, &rc);
    const int x = rc.left + std::max(20, static_cast<int>((rc.right - rc.left) - W) / 2);
    const int y = rc.top  + std::max(20, static_cast<int>((rc.bottom - rc.top) - H) / 2);

    HWND dlg = CreateWindowExW(
        WS_EX_DLGMODALFRAME, kCls,
        L"SFR v2.7 — Security, Racing Telemetry, Diagnostics & .sfr Backup",
        WS_OVERLAPPED | WS_CAPTION | WS_SYSMENU | WS_VISIBLE,
        x, y, W, H, ownerHwnd, nullptr, hInstance, &st);
    if (!dlg) {
        if (st.font) DeleteObject(st.font);
        if (st.boldFont) DeleteObject(st.boldFont);
        return;
    }

    auto makeCtrl = [&](const wchar_t* cls, const wchar_t* txt, DWORD style,
                        int cx, int cy, int cw, int ch, int id, bool bold = false) -> HWND {
        HWND h = CreateWindowExW(0, cls, txt, WS_CHILD | WS_VISIBLE | style,
                                 cx, cy, cw, ch, dlg,
                                 reinterpret_cast<HMENU>(static_cast<INT_PTR>(id)), hInstance, nullptr);
        if (h) SendMessageW(h, WM_SETFONT, reinterpret_cast<WPARAM>(bold ? st.boldFont : st.font), TRUE);
        return h;
    };

    // 1. Trusted Devices & Packet Auth
    makeCtrl(L"STATIC", L"1. Trusted Devices & Packet Security (SipHash-2-4)", 0, 16, 12, 500, 20, 0, true);
    st.hTrustedList = makeCtrl(L"LISTBOX", L"", WS_BORDER | WS_VSCROLL | LBS_NOTIFY, 16, 36, 480, 96, kIdTrustedList);
    makeCtrl(L"BUTTON", L"Revoke / Unpair", 0, 508, 36, 146, 28, kIdRevokeBtn);
    st.hReqAuthChk = makeCtrl(L"BUTTON", L"Require Pairing on LAN", BS_AUTOCHECKBOX, 508, 72, 152, 22, kIdReqAuthChk);
    SendMessageW(st.hReqAuthChk, BM_SETCHECK, server.packetAuth().requireAuthOnLan() ? BST_CHECKED : BST_UNCHECKED, 0);
    st.hStrictUsbChk = makeCtrl(L"BUTTON", L"Strict Auth on USB", BS_AUTOCHECKBOX, 508, 98, 152, 22, kIdStrictUsbChk);
    SendMessageW(st.hStrictUsbChk, BM_SETCHECK, server.packetAuth().strictUsbAuth() ? BST_CHECKED : BST_UNCHECKED, 0);
    refreshTrustedList(st);

    // 2. Live F1 / Forza UDP Telemetry
    const auto rCfg = server.racingTelemetry().getConfig();
    makeCtrl(L"STATIC", L"2. Live Racing UDP Telemetry (Active only in F1 Steering Mode)", 0, 16, 146, 520, 20, 0, true);
    st.hRaceEnChk = makeCtrl(L"BUTTON", L"Enable Racing Telemetry", BS_AUTOCHECKBOX, 16, 170, 180, 24, kIdRaceEnChk);
    SendMessageW(st.hRaceEnChk, BM_SETCHECK, rCfg.enabled ? BST_CHECKED : BST_UNCHECKED, 0);
    st.hRaceSrcCombo = makeCtrl(L"COMBOBOX", L"", CBS_DROPDOWNLIST | WS_VSCROLL, 206, 170, 190, 100, kIdRaceSrcCombo);
    SendMessageW(st.hRaceSrcCombo, CB_ADDSTRING, 0, reinterpret_cast<LPARAM>(L"EA / Codemasters F1 (20777)"));
    SendMessageW(st.hRaceSrcCombo, CB_ADDSTRING, 0, reinterpret_cast<LPARAM>(L"Forza Data Out (5300)"));
    SendMessageW(st.hRaceSrcCombo, CB_SETCURSEL, rCfg.source == RacingTelemetrySource::ForzaDataOut ? 1 : 0, 0);
    makeCtrl(L"STATIC", L"UDP Port:", 0, 408, 174, 62, 20, 0);
    const uint16_t curPort = (rCfg.source == RacingTelemetrySource::ForzaDataOut) ? rCfg.forzaPort : rCfg.f1Port;
    st.hRacePortEdit = makeCtrl(L"EDIT", std::to_wstring(curPort).c_str(), WS_BORDER | ES_NUMBER, 472, 170, 74, 24, kIdRacePortEdit);
    makeCtrl(L"BUTTON", L"Save Telemetry", 0, 554, 169, 100, 26, kIdRaceApplyBtn);

    // 3. Network & RFC 3550 Jitter Profiler
    makeCtrl(L"STATIC", L"3. Network & RFC 3550 Jitter Profiler (Last 120 Samples)", 0, 16, 212, 460, 20, 0, true);
    st.hDiagText = makeCtrl(L"EDIT", L"", WS_BORDER | ES_MULTILINE | ES_READONLY, 16, 236, 638, 92, kIdDiagText);
    makeCtrl(L"BUTTON", L"Reset Stats", 0, 16, 336, 110, 26, kIdDiagResetBtn);
    makeCtrl(L"BUTTON", L"Copy Summary", 0, 134, 336, 126, 26, kIdDiagCopyBtn);
    makeCtrl(L"BUTTON", L"Copy Diag Log", 0, 268, 336, 130, 26, kIdDiagLogCopy);
    makeCtrl(L"BUTTON", L"Export sfr_diag.log...", 0, 406, 336, 160, 26, kIdDiagLogExport);
    refreshDiagnostics(st);
    SetTimer(dlg, kDiagTimerId, 400, nullptr);

    // 4. Unified `.apexpad` Backup & Local Stream Deck Sync
    makeCtrl(L"STATIC", L"4. Unified .apexpad Backup & Desktop -> Phone Deck Sync (Excludes Pairing Keys)", 0, 16, 378, 620, 20, 0, true);
    makeCtrl(L"BUTTON", L"Export .apexpad...", 0, 16, 404, 152, 30, kIdExportBtn);
    makeCtrl(L"BUTTON", L"Import .apexpad...", 0, 178, 404, 152, 30, kIdImportBtn);
    makeCtrl(L"BUTTON", L"Sync Deck to Phone Now", 0, 340, 404, 180, 30, kIdSyncDeckBtn);

    st.hStatus = makeCtrl(L"STATIC", L"Ready — QR Code includes a one-time fast-trust token.", 0, 16, 450, 638, 22, kIdStatusLabel);
    makeCtrl(L"BUTTON", L"Close", BS_DEFPUSHBUTTON, 554, 480, 100, 30, kIdCloseBtn);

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
}

} // namespace apexpad
