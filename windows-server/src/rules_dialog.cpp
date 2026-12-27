#include "rules_dialog.h"
#include "desktop_helpers.h"

#include <dwmapi.h>

#include <algorithm>
#include <string>
#include <vector>

namespace apexpad {

namespace {

constexpr int kIdRulesList     = 101;
constexpr int kIdRunningCombo  = 102;
constexpr int kIdRefreshApps   = 103;
constexpr int kIdModeCombo     = 104;
constexpr int kIdEmuCombo      = 105;
constexpr int kIdProfileEdit   = 106;
constexpr int kIdRuleEnableChk = 107;
constexpr int kIdRuleAddBtn    = 108;
constexpr int kIdRuleDelBtn    = 109;
constexpr int kIdRuleToggleBtn = 110;

constexpr int kIdAllowList     = 201;
constexpr int kIdAllowIdEdit   = 202;
constexpr int kIdAllowTgtEdit  = 203;
constexpr int kIdAllowAddBtn   = 204;
constexpr int kIdAllowDelBtn   = 205;
constexpr int kIdCloseBtn      = 301;

const wchar_t* modeNameW(uint8_t mode) noexcept {
    switch (mode) {
        case kHintModeController: return L"PS5 Controller";
        case kHintModeRacing:     return L"F1 Racing";
        case kHintModeTrackpad:   return L"Trackpad";
        case kHintModeKeyboard:   return L"Keyboard";
        case kHintModeMonitor:    return L"PC Monitor";
        case kHintModeStreamDeck: return L"Stream Deck";
        default:                  return L"No Change";
    }
}

const wchar_t* emuNameW(uint8_t emu) noexcept {
    switch (emu) {
        case kEmuModeDs4:     return L"DS4";
        case kEmuModeXbox360: return L"Xbox 360";
        default:              return L"Keep";
    }
}

std::string getWindowTextUtf8(HWND ctrl) {
    const int len = GetWindowTextLengthW(ctrl);
    if (len <= 0) return {};
    std::wstring ws(static_cast<std::size_t>(len + 1), L'\0');
    GetWindowTextW(ctrl, ws.data(), len + 1);
    ws.resize(static_cast<std::size_t>(len));
    const int needed = WideCharToMultiByte(CP_UTF8, 0, ws.data(), static_cast<int>(ws.size()),
                                           nullptr, 0, nullptr, nullptr);
    if (needed <= 0) return {};
    std::string out(static_cast<std::size_t>(needed), '\0');
    WideCharToMultiByte(CP_UTF8, 0, ws.data(), static_cast<int>(ws.size()),
                        out.data(), needed, nullptr, nullptr);
    return out;
}

struct DialogState {
    ActiveWindowWatcher* watcher   = nullptr;
    MacroExecutor*       macroExec = nullptr;
    HFONT                font      = nullptr;
    HFONT                boldFont  = nullptr;
    bool                 done      = false;

    HWND hRulesList    = nullptr;
    HWND hRunningCombo = nullptr;
    HWND hModeCombo    = nullptr;
    HWND hEmuCombo     = nullptr;
    HWND hProfileEdit  = nullptr;
    HWND hRuleEnChk    = nullptr;

    HWND hAllowList    = nullptr;
    HWND hAllowIdEdit  = nullptr;
    HWND hAllowTgtEdit = nullptr;
};

void populateRulesList(DialogState& st) {
    SendMessageW(st.hRulesList, LB_RESETCONTENT, 0, 0);
    const auto rules = st.watcher->getRules();
    for (const auto& r : rules) {
        std::wstring line = (r.enabled ? L"[ON]  " : L"[OFF] ");
        line += utf8ToWide(r.processExe) + L"  ->  " + modeNameW(r.targetMode);
        if (!r.profileName.empty()) {
            line += L" / \"" + utf8ToWide(r.profileName) + L"\"";
        }
        line += L" (" + std::wstring(emuNameW(r.emulationMode)) + L")";
        SendMessageW(st.hRulesList, LB_ADDSTRING, 0, reinterpret_cast<LPARAM>(line.c_str()));
    }
}

void populateRunningApps(DialogState& st) {
    SendMessageW(st.hRunningCombo, CB_RESETCONTENT, 0, 0);
    const auto apps = ActiveWindowWatcher::listRunningWindowExecutables();
    for (const auto& exe : apps) {
        std::wstring w = utf8ToWide(exe);
        SendMessageW(st.hRunningCombo, CB_ADDSTRING, 0, reinterpret_cast<LPARAM>(w.c_str()));
    }
    if (!apps.empty()) {
        SendMessageW(st.hRunningCombo, CB_SETCURSEL, 0, 0);
    }
}

void populateAllowlist(DialogState& st) {
    SendMessageW(st.hAllowList, LB_RESETCONTENT, 0, 0);
    const auto list = st.macroExec->getAllowlist();
    for (const auto& e : list) {
        std::wstring line = utf8ToWide(e.id) + L"   =>   " + utf8ToWide(e.target);
        SendMessageW(st.hAllowList, LB_ADDSTRING, 0, reinterpret_cast<LPARAM>(line.c_str()));
    }
}

LRESULT CALLBACK rulesDialogProc(HWND hwnd, UINT msg, WPARAM wParam, LPARAM lParam) {
    auto* st = reinterpret_cast<DialogState*>(GetWindowLongPtrW(hwnd, GWLP_USERDATA));
    switch (msg) {
        case WM_NCCREATE: {
            auto* cs = reinterpret_cast<CREATESTRUCTW*>(lParam);
            SetWindowLongPtrW(hwnd, GWLP_USERDATA, reinterpret_cast<LONG_PTR>(cs->lpCreateParams));
            return TRUE;
        }
        case WM_COMMAND: {
            if (!st) break;
            const int id = LOWORD(wParam);
            switch (id) {
                case kIdRefreshApps:
                    populateRunningApps(*st);
                    break;
                case kIdRuleAddBtn: {
                    std::string exe = getWindowTextUtf8(st->hRunningCombo);
                    if (!exe.empty()) {
                        AutoProfileRule r;
                        r.processExe    = exe;
                        const int mSel  = static_cast<int>(SendMessageW(st->hModeCombo, CB_GETCURSEL, 0, 0));
                        const int eSel  = static_cast<int>(SendMessageW(st->hEmuCombo, CB_GETCURSEL, 0, 0));
                        r.targetMode    = (mSel >= 0 && mSel <= 6) ? static_cast<uint8_t>(mSel) : static_cast<uint8_t>(kHintModeNoChange);
                        r.emulationMode = (eSel >= 0 && eSel <= 2) ? static_cast<uint8_t>(eSel) : static_cast<uint8_t>(kEmuModeKeep);
                        r.profileName   = getWindowTextUtf8(st->hProfileEdit);
                        r.enabled       = (SendMessageW(st->hRuleEnChk, BM_GETCHECK, 0, 0) == BST_CHECKED);
                        st->watcher->addOrUpdateRule(r, true);
                        populateRulesList(*st);
                    }
                    break;
                }
                case kIdRuleToggleBtn: {
                    const int sel = static_cast<int>(SendMessageW(st->hRulesList, LB_GETCURSEL, 0, 0));
                    auto rules = st->watcher->getRules();
                    if (sel >= 0 && sel < static_cast<int>(rules.size())) {
                        rules[static_cast<std::size_t>(sel)].enabled = !rules[static_cast<std::size_t>(sel)].enabled;
                        st->watcher->setRules(std::move(rules), true);
                        populateRulesList(*st);
                        SendMessageW(st->hRulesList, LB_SETCURSEL, static_cast<WPARAM>(sel), 0);
                    }
                    break;
                }
                case kIdRuleDelBtn: {
                    const int sel = static_cast<int>(SendMessageW(st->hRulesList, LB_GETCURSEL, 0, 0));
                    if (sel >= 0) {
                        st->watcher->removeRuleByIndex(static_cast<std::size_t>(sel), true);
                        populateRulesList(*st);
                    }
                    break;
                }
                case kIdAllowAddBtn: {
                    MacroAllowlistEntry e;
                    e.id     = getWindowTextUtf8(st->hAllowIdEdit);
                    e.target = getWindowTextUtf8(st->hAllowTgtEdit);
                    if (!e.id.empty() && !e.target.empty()) {
                        st->macroExec->addOrUpdateAllowlistEntry(e, true);
                        populateAllowlist(*st);
                        SetWindowTextW(st->hAllowIdEdit, L"");
                        SetWindowTextW(st->hAllowTgtEdit, L"");
                    }
                    break;
                }
                case kIdAllowDelBtn: {
                    const int sel = static_cast<int>(SendMessageW(st->hAllowList, LB_GETCURSEL, 0, 0));
                    if (sel >= 0) {
                        st->macroExec->removeAllowlistEntry(static_cast<std::size_t>(sel), true);
                        populateAllowlist(*st);
                    }
                    break;
                }
                case kIdCloseBtn:
                case IDCANCEL:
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

void showRulesAndMacrosDialog(HWND ownerHwnd,
                              HINSTANCE hInstance,
                              ActiveWindowWatcher& watcher,
                              MacroExecutor& macroExec) {
    static bool classRegistered = false;
    const wchar_t* kClassName = L"ApexPadRulesMacroDialog";
    if (!classRegistered) {
        WNDCLASSEXW wc = {};
        wc.cbSize        = sizeof(wc);
        wc.lpfnWndProc   = &rulesDialogProc;
        wc.hInstance     = hInstance;
        wc.hCursor       = LoadCursorW(nullptr, IDC_ARROW);
        wc.hbrBackground = reinterpret_cast<HBRUSH>(COLOR_WINDOW + 1);
        wc.lpszClassName = kClassName;
        if (RegisterClassExW(&wc)) classRegistered = true;
    }

    DialogState st;
    st.watcher   = &watcher;
    st.macroExec = &macroExec;
    st.font      = CreateFontW(-13, 0, 0, 0, FW_NORMAL, FALSE, FALSE, FALSE,
                               DEFAULT_CHARSET, OUT_DEFAULT_PRECIS, CLIP_DEFAULT_PRECIS,
                               CLEARTYPE_QUALITY, DEFAULT_PITCH, L"Segoe UI");
    st.boldFont  = CreateFontW(-13, 0, 0, 0, FW_SEMIBOLD, FALSE, FALSE, FALSE,
                               DEFAULT_CHARSET, OUT_DEFAULT_PRECIS, CLIP_DEFAULT_PRECIS,
                               CLEARTYPE_QUALITY, DEFAULT_PITCH, L"Segoe UI");

    const int dlgW = 620;
    const int dlgH = 540;
    RECT ownerRc = {};
    int posX = CW_USEDEFAULT, posY = CW_USEDEFAULT;
    if (ownerHwnd && GetWindowRect(ownerHwnd, &ownerRc)) {
        posX = ownerRc.left + ((ownerRc.right - ownerRc.left) - dlgW) / 2;
        posY = ownerRc.top + ((ownerRc.bottom - ownerRc.top) - dlgH) / 2;
    }

    HWND dlg = CreateWindowExW(
        WS_EX_DLGMODALFRAME,
        kClassName,
        L"SFR — Auto-Profile Rules & Stream Deck Allowlist",
        WS_POPUP | WS_CAPTION | WS_SYSMENU | WS_VISIBLE,
        posX, posY, dlgW, dlgH,
        ownerHwnd, nullptr, hInstance, &st);
    if (!dlg) {
        if (st.font) DeleteObject(st.font);
        if (st.boldFont) DeleteObject(st.boldFont);
        return;
    }

    auto makeCtrl = [&](const wchar_t* cls, const wchar_t* text, DWORD style,
                        int x, int y, int w, int h, int id, bool bold = false, DWORD exStyle = 0) -> HWND {
        HWND c = CreateWindowExW(exStyle, cls, text, WS_CHILD | WS_VISIBLE | style,
                                 x, y, w, h, dlg, reinterpret_cast<HMENU>(static_cast<INT_PTR>(id)),
                                 hInstance, nullptr);
        SendMessageW(c, WM_SETFONT, reinterpret_cast<WPARAM>(bold ? st.boldFont : st.font), TRUE);
        return c;
    };

    // ---- Section 1: Auto-Profile Rules (Foreground App Watcher) ----
    makeCtrl(L"STATIC", L"1. Auto-Profile Rules (switches phone mode/profile when active PC window changes)",
             0, 14, 10, 580, 20, 0, true);

    st.hRulesList = makeCtrl(L"LISTBOX", L"", LBS_NOTIFY | WS_VSCROLL | WS_BORDER,
                             14, 34, 580, 118, kIdRulesList, false, WS_EX_CLIENTEDGE);

    makeCtrl(L"STATIC", L"Pick Running App (.exe):", 0, 14, 160, 145, 20, 0);
    st.hRunningCombo = makeCtrl(L"COMBOBOX", L"", CBS_DROPDOWN | CBS_AUTOHSCROLL | WS_VSCROLL,
                                162, 156, 250, 200, kIdRunningCombo);
    makeCtrl(L"BUTTON", L"Refresh Apps", BS_PUSHBUTTON, 420, 156, 100, 24, kIdRefreshApps);

    makeCtrl(L"STATIC", L"Mode:", 0, 14, 190, 42, 20, 0);
    st.hModeCombo = makeCtrl(L"COMBOBOX", L"", CBS_DROPDOWNLIST | WS_VSCROLL,
                             58, 186, 126, 200, kIdModeCombo);
    for (uint8_t m = 0; m <= 6; ++m) {
        SendMessageW(st.hModeCombo, CB_ADDSTRING, 0, reinterpret_cast<LPARAM>(modeNameW(m)));
    }
    SendMessageW(st.hModeCombo, CB_SETCURSEL, kHintModeRacing, 0);

    makeCtrl(L"STATIC", L"Pad:", 0, 192, 190, 32, 20, 0);
    st.hEmuCombo = makeCtrl(L"COMBOBOX", L"", CBS_DROPDOWNLIST | WS_VSCROLL,
                            226, 186, 86, 140, kIdEmuCombo);
    for (uint8_t e = 0; e <= 2; ++e) {
        SendMessageW(st.hEmuCombo, CB_ADDSTRING, 0, reinterpret_cast<LPARAM>(emuNameW(e)));
    }
    SendMessageW(st.hEmuCombo, CB_SETCURSEL, kEmuModeXbox360, 0);

    makeCtrl(L"STATIC", L"Profile:", 0, 320, 190, 48, 20, 0);
    st.hProfileEdit = makeCtrl(L"EDIT", L"F1 Sim", ES_AUTOHSCROLL | WS_BORDER,
                               370, 186, 136, 24, kIdProfileEdit, false, WS_EX_CLIENTEDGE);

    st.hRuleEnChk = makeCtrl(L"BUTTON", L"Enabled", BS_AUTOCHECKBOX, 514, 188, 78, 20, kIdRuleEnableChk);
    SendMessageW(st.hRuleEnChk, BM_SETCHECK, BST_CHECKED, 0);

    makeCtrl(L"BUTTON", L"Add / Update Rule", BS_PUSHBUTTON, 14, 218, 140, 26, kIdRuleAddBtn);
    makeCtrl(L"BUTTON", L"Toggle Selected ON/OFF", BS_PUSHBUTTON, 162, 218, 164, 26, kIdRuleToggleBtn);
    makeCtrl(L"BUTTON", L"Delete Selected", BS_PUSHBUTTON, 334, 218, 120, 26, kIdRuleDelBtn);

    // ---- Section 2: Stream Deck Launcher Allowlist (Security Boundary) ----
    makeCtrl(L"STATIC", L"2. Stream Deck Launcher Allowlist (ONLY listed IDs/paths can be launched remotely)",
             0, 14, 262, 580, 20, 0, true);

    st.hAllowList = makeCtrl(L"LISTBOX", L"", LBS_NOTIFY | WS_VSCROLL | WS_BORDER,
                             14, 286, 580, 118, kIdAllowList, false, WS_EX_CLIENTEDGE);

    makeCtrl(L"STATIC", L"Macro ID:", 0, 14, 414, 66, 20, 0);
    st.hAllowIdEdit = makeCtrl(L"EDIT", L"", ES_AUTOHSCROLL | WS_BORDER,
                               82, 410, 116, 24, kIdAllowIdEdit, false, WS_EX_CLIENTEDGE);

    makeCtrl(L"STATIC", L"Local App / URL:", 0, 206, 414, 102, 20, 0);
    st.hAllowTgtEdit = makeCtrl(L"EDIT", L"", ES_AUTOHSCROLL | WS_BORDER,
                                310, 410, 284, 24, kIdAllowTgtEdit, false, WS_EX_CLIENTEDGE);

    makeCtrl(L"BUTTON", L"Add Allowlist Entry", BS_PUSHBUTTON, 14, 444, 150, 26, kIdAllowAddBtn);
    makeCtrl(L"BUTTON", L"Remove Selected", BS_PUSHBUTTON, 172, 444, 130, 26, kIdAllowDelBtn);
    makeCtrl(L"BUTTON", L"Close", BS_DEFPUSHBUTTON, 504, 466, 90, 28, kIdCloseBtn, true);

    populateRulesList(st);
    populateRunningApps(st);
    populateAllowlist(st);

    if (ownerHwnd) EnableWindow(ownerHwnd, FALSE);

    MSG msg = {};
    while (!st.done && GetMessageW(&msg, nullptr, 0, 0) > 0) {
        if (!IsDialogMessageW(dlg, &msg)) {
            TranslateMessage(&msg);
            DispatchMessageW(&msg);
        }
    }

    if (ownerHwnd) {
        EnableWindow(ownerHwnd, TRUE);
        SetForegroundWindow(ownerHwnd);
    }
    if (st.font) DeleteObject(st.font);
    if (st.boldFont) DeleteObject(st.boldFont);
}

} // namespace apexpad
