#include "desktop_app.h"
#include "audio_broadcast_dialog.h"
#include "diag_log.h"
#include "resource.h"
#include "rules_dialog.h"
#include "v25_tools_dialog.h"
#include "window_mirror_dialog.h"

#include <dbt.h>
#include <dwmapi.h>
#include <mmsystem.h>

#include <algorithm>
#include <cmath>
#include <cstdio>
#include <iomanip>
#include <sstream>

namespace apexpad {

namespace {

constexpr UINT kTrayMenuOpen    = 40001;
constexpr UINT kTrayMenuUsb     = 40002;
constexpr UINT kTrayMenuRefresh = 40003;
constexpr UINT kTrayMenuExit    = 40004;
constexpr UINT kTrayMenuAdmin   = 40005;
constexpr UINT kTrayMenuAudio   = 40006;
constexpr UINT kTrayMenuMirror  = 40007;

// ============================================================================
// SFR v2.8 Strict 4-Color Dual-Accent Palette (White, Black, Turquoise, Bright Red)
//  - Light ("Ceramic White + Black + Turquoise"): #F4F6F8, #FFFFFF, #0D0F12, #00A6B4
//  - Dark  ("Obsidian Black + White + Bright Red"): #090A0D, #13151A, #F5F7FA, #FF3B47
// ============================================================================
D2D1_COLOR_F colRgb(uint8_t r, uint8_t g, uint8_t b, float a = 1.0f) noexcept {
    return D2D1::ColorF(r / 255.0f, g / 255.0f, b / 255.0f, a);
}

D2D1_COLOR_F lerpColor(const D2D1_COLOR_F& a, const D2D1_COLOR_F& b, float t) noexcept {
    return D2D1::ColorF(
        a.r + (b.r - a.r) * t,
        a.g + (b.g - a.g) * t,
        a.b + (b.b - a.b) * t,
        a.a + (b.a - a.a) * t);
}

struct DesktopPalette {
    D2D1_COLOR_F bg;
    D2D1_COLOR_F card;
    D2D1_COLOR_F cardHover;
    D2D1_COLOR_F cardSub;
    D2D1_COLOR_F border;
    D2D1_COLOR_F borderBright;
    D2D1_COLOR_F textPrimary;
    D2D1_COLOR_F textMuted;
    D2D1_COLOR_F accent;       // Light: Turquoise #00A6B4 | Dark: Bright Red #FF3B47
    D2D1_COLOR_F accentGlow;   // Light: #00C4D0 | Dark: #FF545F
    D2D1_COLOR_F accentTint;   // Light: 12% Turquoise | Dark: 14% Bright Red
    D2D1_COLOR_F onAccent;     // High-contrast white ink on accent buttons
    D2D1_COLOR_F alertAmber;   // Strict 4-color: monochrome contrast warning edge
    D2D1_COLOR_F alertCrimson; // Bright Red #FF3B47 critical edge
    D2D1_COLOR_F alertFill;    // Matte frosted pill background
    D2D1_COLOR_F qrPaper;
    D2D1_COLOR_F qrInk;
};

DesktopPalette makeDesktopPalette(bool light) noexcept {
    if (light) {
        return {
            colRgb(244, 246, 248),        // #F4F6F8 Ceramic White canvas
            colRgb(255, 255, 255),        // #FFFFFF Elevated Card
            colRgb(234, 240, 245),        // Hover
            colRgb(237, 241, 245),        // Sub surface
            colRgb(226, 231, 236),        // #E2E7EC 1px border
            colRgb(203, 212, 222),        // Bright border
            colRgb(13,  15,  18),         // #0D0F12 Deep Carbon Black ink
            colRgb(95,  104, 116),        // #5F6874 Secondary ink
            colRgb(0,   166, 180),        // #00A6B4 Exclusive Turquoise accent
            colRgb(0,   196, 208),        // #00C4D0 Active Turquoise
            colRgb(0,   166, 180, 0.12f), // Soft tint
            colRgb(255, 255, 255),        // Crisp white on Turquoise
            colRgb(13,  15,  18),         // Carbon warning hairline
            colRgb(255, 59,  71),         // #FF3B47 Bright Red critical
            colRgb(255, 255, 255, 0.96f), // Alert pill fill
            colRgb(255, 255, 255),        // QR paper
            colRgb(13,  15,  18)          // QR ink
        };
    }
    return {
        colRgb(9,   10,  13),          // #090A0D Obsidian Black canvas
        colRgb(19,  21,  26),          // #13151A Elevated Card
        colRgb(34,  38,  48),          // Hover
        colRgb(26,  29,  36),          // #1A1D24 Secondary sheet
        colRgb(255, 255, 255, 0.07f),  // Subtle 7% top-rim / border
        colRgb(255, 255, 255, 0.16f),  // Bright edge
        colRgb(245, 247, 250),         // #F5F7FA Crisp White ink
        colRgb(139, 146, 158),         // #8B929E Secondary ink
        colRgb(255, 59,  71),          // #FF3B47 Exclusive Bright Red accent
        colRgb(255, 84,  95),          // #FF545F Active Bright Red
        colRgb(255, 59,  71,  0.14f),  // Soft tint
        colRgb(255, 255, 255),         // Crisp white on Bright Red
        colRgb(245, 247, 250),         // White warning edge
        colRgb(255, 59,  71),          // #FF3B47 Bright Red critical
        colRgb(19,  21,  26,  0.96f),  // Alert pill fill
        colRgb(245, 247, 250),         // QR paper
        colRgb(9,   10,  13)           // QR ink
    };
}

DesktopPalette makeBlendedDesktopPalette(float morphT) noexcept {
    if (morphT <= 0.001f) return makeDesktopPalette(false);
    if (morphT >= 0.999f) return makeDesktopPalette(true);
    const auto d = makeDesktopPalette(false);
    const auto l = makeDesktopPalette(true);
    return {
        lerpColor(d.bg, l.bg, morphT),
        lerpColor(d.card, l.card, morphT),
        lerpColor(d.cardHover, l.cardHover, morphT),
        lerpColor(d.cardSub, l.cardSub, morphT),
        lerpColor(d.border, l.border, morphT),
        lerpColor(d.borderBright, l.borderBright, morphT),
        lerpColor(d.textPrimary, l.textPrimary, morphT),
        lerpColor(d.textMuted, l.textMuted, morphT),
        lerpColor(d.accent, l.accent, morphT),
        lerpColor(d.accentGlow, l.accentGlow, morphT),
        lerpColor(d.accentTint, l.accentTint, morphT),
        lerpColor(d.onAccent, l.onAccent, morphT),
        lerpColor(d.alertAmber, l.alertAmber, morphT),
        lerpColor(d.alertCrimson, l.alertCrimson, morphT),
        lerpColor(d.alertFill, l.alertFill, morphT),
        lerpColor(d.qrPaper, l.qrPaper, morphT),
        lerpColor(d.qrInk, l.qrInk, morphT)
    };
}

template <typename T>
void safeRelease(T*& ptr) noexcept {
    if (ptr) {
        ptr->Release();
        ptr = nullptr;
    }
}

uint64_t nowMonotonicMs() noexcept {
    using namespace std::chrono;
    return static_cast<uint64_t>(duration_cast<milliseconds>(steady_clock::now().time_since_epoch()).count());
}

std::wstring formatRttW(uint16_t rttMsX10) {
    if (rttMsX10 == 0) return L"-- ms";
    wchar_t buf[32];
    std::swprintf(buf, 32, L"%.1f ms", rttMsX10 / 10.0);
    return buf;
}

std::wstring formatLossW(uint16_t lossPerMille) {
    wchar_t buf[32];
    std::swprintf(buf, 32, L"%.1f%%", lossPerMille / 10.0);
    return buf;
}

} // namespace

DesktopApp::~DesktopApp() {
    exiting_ = true;
    osdOverlay_.stop();
    serverRunning_.store(false, std::memory_order_release);
    if (serverThread_.joinable()) {
        serverThread_.join();
    }
    server_.stop();
    removeTrayIcon();
    discardDeviceResources();
    safeRelease(fmtTitle_);
    safeRelease(fmtSection_);
    safeRelease(fmtBody_);
    safeRelease(fmtBodyBold_);
    safeRelease(fmtSmall_);
    safeRelease(fmtSmallCenter_);
    safeRelease(fmtMono_);
    safeRelease(fmtLargeNum_);
    safeRelease(tabularTypo_);
    safeRelease(wicFactory_);
    safeRelease(dwFactory_);
    safeRelease(d2dFactory_);
    CoUninitialize();
}

int DesktopApp::run(HINSTANCE hInstance, const DesktopLaunchOptions& opts) {
    hInstance_ = hInstance;
    opts_      = opts;
    wakeMsgId_ = SingleInstanceGuard::showWindowMessageId();

    CoInitializeEx(nullptr, COINIT_APARTMENTTHREADED);

        // Enable Per-Monitor V2 DPI awareness for crisp vector typography & QR code
    using SetDpiCtxFn = BOOL(WINAPI*)(DPI_AWARENESS_CONTEXT);
    if (HMODULE user32 = GetModuleHandleW(L"user32.dll")) {
        void* rawSym = reinterpret_cast<void*>(GetProcAddress(user32, "SetProcessDpiAwarenessContext"));
        auto fn = reinterpret_cast<SetDpiCtxFn>(rawSym);
        if (fn) fn(DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE_V2);
    }

    // Initialize 64KB diagnostic ring-buffer + 256KB rotating sfr_diag.log & crash handler (v2.7)
    DiagLog::instance().initializeFileBesideExe("sfr_diag.log");
    DiagLog::instance().installCrashHandler();
    DiagLog::instance().info("App", "SFR v2.9.1 Desktop starting");

    // Optimize Windows timer resolution & scheduler priority for <2ms jitter
    timeBeginPeriod(1);
    SetPriorityClass(GetCurrentProcess(), HIGH_PRIORITY_CLASS);

    // Repair HKCU startup path automatically if .exe was moved, then sync checkbox accurately
    StartupRegistry::repairPathIfMoved();
    startupEnabled_ = StartupRegistry::isEnabled();
    lightTheme_     = ThemeRegistry::loadLightTheme();
    themeMorphT_    = lightTheme_ ? 1.0f : 0.0f;

    // Detect current Admin elevation state (manifest remains asInvoker for silent startup)
    const bool elevated = isProcessElevated();
    elevationCtrl_.isElevated = elevated;
    opts_.serverCfg.isElevated = elevated;

    if (!initDirect2D()) {
        timeEndPeriod(1);
        return 1;
    }

    // Start low-latency UDP/TCP + ViGEmBus server on dedicated background thread
    if (!server_.start(opts_.serverCfg)) {
        MessageBoxW(nullptr, L"Failed to bind SFR server sockets (port may be in use).",
                    L"SFR", MB_ICONERROR | MB_OK);
        timeEndPeriod(1);
        return 1;
    }
    if (elevated) {
        server_.appendLog("Running in Admin Mode (elevated keyboard input active).");
    }

    serverRunning_.store(true, std::memory_order_release);
    serverThread_ = std::thread([this]() {
        server_.runLoop(serverRunning_);
    });

    if (!createMainWindow(opts_.startMinimized)) {
        serverRunning_.store(false, std::memory_order_release);
        if (serverThread_.joinable()) serverThread_.join();
        server_.stop();
        timeEndPeriod(1);
        return 1;
    }

    // Start sleek click-through Mic Mute / UIPI Volume fallback OSD overlay (0% idle CPU!)
    osdOverlay_.start(lightTheme_);
    server_.mediaHandler().setOsdCallback([this](MediaHandler::OsdEventKind kind, bool muted, uint8_t volPct) {
        if (kind == MediaHandler::OsdEventKind::MicMute) {
            osdOverlay_.showMicStatus(muted);
        } else {
            osdOverlay_.showVolumeStatus(muted, volPct);
        }
    });

    // Route on-demand keyboard elevation requests cleanly to the Win32 UI thread
    const HWND mainHwnd = hwnd_;
    server_.setElevationCallback([mainHwnd](ElevationTrigger trigger) {
        if (mainHwnd && IsWindow(mainHwnd)) {
            PostMessageW(mainHwnd, kElevateReqMsg, static_cast<WPARAM>(trigger), 0);
        }
    });

    // Route incoming Phone -> PC clipboard sync cleanly to the Win32 UI thread
    server_.setClipboardReceivedCallback([this, mainHwnd](const std::string& utf8) {
        {
            std::lock_guard<std::mutex> lk(rxClipMtx_);
            pendingRxClipUtf8_ = utf8;
        }
        if (mainHwnd && IsWindow(mainHwnd)) {
            PostMessageW(mainHwnd, kClipboardRxMsg, 0, 0);
        }
    });

    // v2.5: Route LAN pairing prompts & incoming Stream Deck sync cleanly
    server_.setPairingPromptCallback([mainHwnd](const PendingPairingInfo&) {
        if (mainHwnd && IsWindow(mainHwnd)) {
            PostMessageW(mainHwnd, kPairingPromptMsg, 0, 0);
        }
    });
    desktopDeck_ = ConfigBackupManager::loadDesktopDeck();
    server_.setConfigSyncReceivedCallback([this](const std::string& json, uint16_t) {
        DesktopDeckConfig parsed;
        if (ConfigBackupManager::parseStreamDeckSyncJson(json, parsed)) {
            desktopDeck_ = std::move(parsed);
            ConfigBackupManager::saveDesktopDeck(desktopDeck_);
            server_.appendLog("Stream Deck layout synced from phone.");
        }
    });

    // v2.6: Route Audio Broadcast consent/leave/DRM alerts cleanly to Top-Right Alert Pill
    server_.setAudioAlertCallback([this, mainHwnd](const std::string& key, int severity, const std::string& msg) {
        {
            std::lock_guard<std::mutex> lk(audioAlertMtx_);
            if (pendingAudioAlerts_.size() < 8) {
                pendingAudioAlerts_.push_back({key, severity, msg});
            }
        }
        if (mainHwnd && IsWindow(mainHwnd)) {
            PostMessageW(mainHwnd, kAudioAlertMsg, 0, 0);
        }
    });

    installTrayIcon();
    refreshHealthChecksAsync();

    // Background tray hover tooltip update (every 2 seconds, tiny cost)
    SetTimer(hwnd_, kTrayTimerId, 2000, nullptr);

    // If NOT launched with --minimized, show window and start smooth GUI timer
    if (!opts_.startMinimized) {
        restoreFromTray();
    } else {
        windowVisible_ = false;
    }

    // Standard Win32 message loop (completely idle at 0% GPU/CPU when hidden in tray!)
    MSG msg = {};
    while (GetMessageW(&msg, nullptr, 0, 0) > 0) {
        TranslateMessage(&msg);
        DispatchMessageW(&msg);
    }

    exiting_ = true;
    osdOverlay_.stop();
    serverRunning_.store(false, std::memory_order_release);
    if (serverThread_.joinable()) {
        serverThread_.join();
    }
    server_.stop();
    removeTrayIcon();
    timeEndPeriod(1);
    return static_cast<int>(msg.wParam);
}

bool DesktopApp::initDirect2D() {
    if (FAILED(D2D1CreateFactory(D2D1_FACTORY_TYPE_SINGLE_THREADED, &d2dFactory_))) {
        return false;
    }
    if (FAILED(DWriteCreateFactory(DWRITE_FACTORY_TYPE_SHARED, __uuidof(IDWriteFactory),
                                   reinterpret_cast<IUnknown**>(&dwFactory_)))) {
        return false;
    }
    CoCreateInstance(CLSID_WICImagingFactory, nullptr, CLSCTX_INPROC_SERVER,
                     __uuidof(IWICImagingFactory), reinterpret_cast<void**>(&wicFactory_));

    auto makeFmt = [&](const wchar_t* face, float size, DWRITE_FONT_WEIGHT weight,
                       DWRITE_TEXT_ALIGNMENT align, IDWriteTextFormat** out) {
        dwFactory_->CreateTextFormat(face, nullptr, weight, DWRITE_FONT_STYLE_NORMAL,
                                     DWRITE_FONT_STRETCH_NORMAL, size, L"en-us", out);
        if (*out) {
            (*out)->SetTextAlignment(align);
            (*out)->SetParagraphAlignment(DWRITE_PARAGRAPH_ALIGNMENT_CENTER);
            (*out)->SetWordWrapping(DWRITE_WORD_WRAPPING_NO_WRAP);
        }
    };

    makeFmt(L"Segoe UI", 20.0f, DWRITE_FONT_WEIGHT_BOLD,      DWRITE_TEXT_ALIGNMENT_LEADING, &fmtTitle_);
    makeFmt(L"Segoe UI", 13.5f, DWRITE_FONT_WEIGHT_SEMI_BOLD, DWRITE_TEXT_ALIGNMENT_LEADING, &fmtSection_);
    makeFmt(L"Segoe UI", 12.5f, DWRITE_FONT_WEIGHT_NORMAL,    DWRITE_TEXT_ALIGNMENT_LEADING, &fmtBody_);
    makeFmt(L"Segoe UI", 12.5f, DWRITE_FONT_WEIGHT_SEMI_BOLD, DWRITE_TEXT_ALIGNMENT_CENTER,  &fmtBodyBold_);
    makeFmt(L"Segoe UI", 11.0f, DWRITE_FONT_WEIGHT_NORMAL,    DWRITE_TEXT_ALIGNMENT_LEADING, &fmtSmall_);
    makeFmt(L"Segoe UI", 11.0f, DWRITE_FONT_WEIGHT_SEMI_BOLD, DWRITE_TEXT_ALIGNMENT_CENTER,  &fmtSmallCenter_);
    makeFmt(L"Consolas", 13.0f, DWRITE_FONT_WEIGHT_SEMI_BOLD, DWRITE_TEXT_ALIGNMENT_LEADING, &fmtMono_);
    makeFmt(L"Segoe UI", 16.0f, DWRITE_FONT_WEIGHT_BOLD,      DWRITE_TEXT_ALIGNMENT_LEADING, &fmtLargeNum_);

    // Tabular figures (tnum) so live RTT, Loss %, and Battery % digits never jitter horizontally!
    if (SUCCEEDED(dwFactory_->CreateTypography(&tabularTypo_)) && tabularTypo_) {
        DWRITE_FONT_FEATURE tnum = {};
        tnum.nameTag   = DWRITE_FONT_FEATURE_TAG_TABULAR_FIGURES;
        tnum.parameter = 1;
        tabularTypo_->AddFontFeature(tnum);
    }
    return true;
}

bool DesktopApp::createDeviceResources() {
    if (rt_) return true;
    RECT rc = {};
    GetClientRect(hwnd_, &rc);
    D2D1_SIZE_U sz = D2D1::SizeU(
        static_cast<UINT32>(std::max<LONG>(1, rc.right - rc.left)),
        static_cast<UINT32>(std::max<LONG>(1, rc.bottom - rc.top)));

    D2D1_RENDER_TARGET_PROPERTIES rtProps = D2D1::RenderTargetProperties();
    rtProps.dpiX = 96.0f * dpiScale_;
    rtProps.dpiY = 96.0f * dpiScale_;

    if (FAILED(d2dFactory_->CreateHwndRenderTarget(
            rtProps, D2D1::HwndRenderTargetProperties(hwnd_, sz), &rt_))) {
        return false;
    }
    rt_->SetTextAntialiasMode(D2D1_TEXT_ANTIALIAS_MODE_CLEARTYPE);
    rt_->CreateSolidColorBrush(colRgb(244, 246, 248), &brush_);
    loadEmbeddedIconBitmap();
    buildProceduralMicroTextures();
    return true;
}

void DesktopApp::discardDeviceResources() {
    safeRelease(darkGrainBrush_);
    safeRelease(lightGrainBrush_);
    safeRelease(darkGrainBmp_);
    safeRelease(lightGrainBmp_);
    safeRelease(iconBitmap_);
    safeRelease(brush_);
    safeRelease(rt_);
}

void DesktopApp::buildProceduralMicroTextures() {
    safeRelease(darkGrainBrush_);
    safeRelease(lightGrainBrush_);
    safeRelease(darkGrainBmp_);
    safeRelease(lightGrainBmp_);
    if (!rt_) return;

    // Procedurally generate 64x64 tileable micro-textures once at startup (ZERO PNG bloat, ZERO per-frame GC):
    //  - Dark: Anodized brushed aluminum horizontal streak + micro-grain (3-4% subtle alpha)
    //  - Light: Matte DualSense ceramic micro-grain speckle (2-3% subtle alpha)
    constexpr UINT kTex = 64;
    std::vector<uint32_t> darkPx(kTex * kTex, 0);
    std::vector<uint32_t> lightPx(kTex * kTex, 0);

    uint32_t rng = 0xA9E47B31u;
    auto nextByte = [&]() -> uint8_t {
        rng ^= rng << 13;
        rng ^= rng >> 17;
        rng ^= rng << 5;
        return static_cast<uint8_t>(rng & 0xFFu);
    };

    for (UINT y = 0; y < kTex; ++y) {
        const int rowStreak = static_cast<int>(nextByte() % 7) - 3; // Horizontal brushed feel
        for (UINT x = 0; x < kTex; ++x) {
            const int n1 = static_cast<int>(nextByte() % 11) - 5;
            // Premultiplied BGRA (B, G, R, A)
            const int dAlpha = std::clamp(6 + rowStreak + (n1 / 2), 0, 12);
            const uint8_t dVal = static_cast<uint8_t>(dAlpha); // Subtle white highlight grain on obsidian
            darkPx[y * kTex + x] = (static_cast<uint32_t>(dAlpha) << 24) |
                                   (static_cast<uint32_t>(dVal) << 16) |
                                   (static_cast<uint32_t>(dVal) << 8) |
                                   static_cast<uint32_t>(dVal);

            const int lAlpha = std::clamp(3 + ((nextByte() % 7) == 0 ? 5 : 0), 0, 9);
            // Subtle dark ceramic speckle on matte white
            lightPx[y * kTex + x] = (static_cast<uint32_t>(lAlpha) << 24);
        }
    }

    D2D1_BITMAP_PROPERTIES props = D2D1::BitmapProperties(
        D2D1::PixelFormat(DXGI_FORMAT_B8G8R8A8_UNORM, D2D1_ALPHA_MODE_PREMULTIPLIED));
    D2D1_BITMAP_BRUSH_PROPERTIES bProps = D2D1::BitmapBrushProperties(
        D2D1_EXTEND_MODE_WRAP, D2D1_EXTEND_MODE_WRAP, D2D1_BITMAP_INTERPOLATION_MODE_NEAREST_NEIGHBOR);

    if (SUCCEEDED(rt_->CreateBitmap(D2D1::SizeU(kTex, kTex), darkPx.data(), kTex * 4, props, &darkGrainBmp_))) {
        rt_->CreateBitmapBrush(darkGrainBmp_, bProps, &darkGrainBrush_);
    }
    if (SUCCEEDED(rt_->CreateBitmap(D2D1::SizeU(kTex, kTex), lightPx.data(), kTex * 4, props, &lightGrainBmp_))) {
        rt_->CreateBitmapBrush(lightGrainBmp_, bProps, &lightGrainBrush_);
    }
}

void DesktopApp::applyWindowTitleBarTheme() {
    if (!hwnd_) return;
    BOOL dark = lightTheme_ ? FALSE : TRUE;
    DwmSetWindowAttribute(hwnd_, 20, &dark, sizeof(dark));
}

void DesktopApp::loadEmbeddedIconBitmap() {
    safeRelease(iconBitmap_);
    if (!rt_ || !wicFactory_ || !appIcon_) return;

    IWICBitmap* wicBmp = nullptr;
    if (FAILED(wicFactory_->CreateBitmapFromHICON(appIcon_, &wicBmp)) || !wicBmp) return;

    IWICFormatConverter* conv = nullptr;
    if (SUCCEEDED(wicFactory_->CreateFormatConverter(&conv)) && conv) {
        if (SUCCEEDED(conv->Initialize(wicBmp, GUID_WICPixelFormat32bppPBGRA,
                                       WICBitmapDitherTypeNone, nullptr, 0.0,
                                       WICBitmapPaletteTypeCustom))) {
            rt_->CreateBitmapFromWicBitmap(conv, nullptr, &iconBitmap_);
        }
        conv->Release();
    }
    wicBmp->Release();
}

bool DesktopApp::createMainWindow(bool startMinimized) {
    appIcon_ = static_cast<HICON>(LoadImageW(
        hInstance_, MAKEINTRESOURCEW(IDI_APP_ICON), IMAGE_ICON, 48, 48, LR_DEFAULTCOLOR));
    appIconSmall_ = static_cast<HICON>(LoadImageW(
        hInstance_, MAKEINTRESOURCEW(IDI_APP_ICON), IMAGE_ICON, 16, 16, LR_DEFAULTCOLOR));

    WNDCLASSEXW wc = {};
    wc.cbSize        = sizeof(wc);
    wc.style         = CS_HREDRAW | CS_VREDRAW;
    wc.lpfnWndProc   = &DesktopApp::staticWndProc;
    wc.hInstance     = hInstance_;
    wc.hIcon         = appIcon_;
    wc.hIconSm       = appIconSmall_;
    wc.hCursor       = LoadCursorW(nullptr, IDC_ARROW);
    wc.hbrBackground = nullptr;
    wc.lpszClassName = L"ApexPadDesktopWndClass";

    if (!RegisterClassExW(&wc)) return false;

    // Query primary monitor DPI cleanly
    HDC screenDc = GetDC(nullptr);
    if (screenDc) {
        dpiScale_ = GetDeviceCaps(screenDc, LOGPIXELSX) / 96.0f;
        ReleaseDC(nullptr, screenDc);
    }

    const int initW = static_cast<int>(1020.0f * dpiScale_);
    const int initH = static_cast<int>(650.0f * dpiScale_);

    // Always create window hidden initially so --minimized NEVER flashes on screen!
    hwnd_ = CreateWindowExW(
        0,
        wc.lpszClassName,
        L"SFR",
        WS_OVERLAPPEDWINDOW,
        CW_USEDEFAULT, CW_USEDEFAULT, initW, initH,
        nullptr, nullptr, hInstance_, this);

    if (!hwnd_) return false;

    // Allow non-elevated second-instance launches to wake this Admin window through Windows UIPI!
    if (wakeMsgId_ != 0) {
        ChangeWindowMessageFilterEx(hwnd_, wakeMsgId_, MSGFLT_ALLOW, nullptr);
    }

    applyWindowTitleBarTheme();

    // Register event-driven Windows clipboard listener (WM_CLIPBOARDUPDATE, zero polling!)
    clipListenerAdded_ = (AddClipboardFormatListener(hwnd_) == TRUE);

    (void)startMinimized;
    return true;
}

void DesktopApp::installTrayIcon() {
    if (trayAdded_ || !hwnd_) return;
    trayData_                  = {};
    trayData_.cbSize           = sizeof(NOTIFYICONDATAW);
    trayData_.hWnd             = hwnd_;
    trayData_.uID              = 1;
    trayData_.uFlags           = NIF_ICON | NIF_MESSAGE | NIF_TIP;
    trayData_.uCallbackMessage = kTrayCallbackMsg;
    trayData_.hIcon            = appIconSmall_ ? appIconSmall_ : appIcon_;
    wcsncpy(trayData_.szTip, L"SFR — Ready", 127);
    trayAdded_ = Shell_NotifyIconW(NIM_ADD, &trayData_) == TRUE;
    updateTrayTooltip();
}

void DesktopApp::removeTrayIcon() {
    if (!trayAdded_) return;
    Shell_NotifyIconW(NIM_DELETE, &trayData_);
    trayAdded_ = false;
}

void DesktopApp::updateTrayTooltip() {
    if (!trayAdded_) return;
    const auto slots = server_.getSlotSnapshots();

    int connectedCount = 0;
    const SlotSnapshot* first = nullptr;
    for (const auto& s : slots) {
        if (s.occupied) {
            ++connectedCount;
            if (!first) first = &s;
        }
    }

    std::wstring tip;
    if (connectedCount == 0) {
        tip = L"SFR — Listening on port " + std::to_wstring(server_.port()) + L" (Idle)";
    } else if (connectedCount == 1 && first) {
        tip = L"SFR — P" + std::to_wstring(first->slotNumber) + L" Connected (" +
              (first->isUsb ? L"USB, " : L"Wi-Fi, ") + formatRttW(first->rttMsX10) + L")";
    } else {
        tip = L"SFR — " + std::to_wstring(connectedCount) + L" Players Connected (P" +
              std::to_wstring(first->slotNumber) + L": " + formatRttW(first->rttMsX10) + L")";
    }

    wcsncpy(trayData_.szTip, tip.c_str(), 127);
    trayData_.szTip[127] = L'\0';
    trayData_.uFlags = NIF_TIP;
    Shell_NotifyIconW(NIM_MODIFY, &trayData_);
}

void DesktopApp::showTrayContextMenu() {
    HMENU menu = CreatePopupMenu();
    if (!menu) return;

    AppendMenuW(menu, MF_STRING, kTrayMenuOpen,    L"Open Dashboard");
    AppendMenuW(menu, MF_STRING, kTrayMenuAudio,   L"Audio Broadcast...");
    AppendMenuW(menu, MF_STRING, kTrayMenuMirror,  L"Smart Window Mirror...");
    AppendMenuW(menu, MF_STRING, kTrayMenuUsb,     L"Auto-Connect USB");
    AppendMenuW(menu, MF_STRING, kTrayMenuRefresh, L"Refresh Network / Re-bind LAN");
    if (!elevationCtrl_.isElevated) {
        AppendMenuW(menu, MF_STRING, kTrayMenuAdmin, L"Run as Admin (Enable Live FPS)");
    }
    AppendMenuW(menu, MF_SEPARATOR, 0, nullptr);
    AppendMenuW(menu, MF_STRING, kTrayMenuExit,    L"Exit SFR");
    SetMenuDefaultItem(menu, kTrayMenuOpen, FALSE);

    POINT pt = {};
    GetCursorPos(&pt);
    SetForegroundWindow(hwnd_);
    TrackPopupMenu(menu, TPM_RIGHTBUTTON | TPM_BOTTOMALIGN | TPM_LEFTALIGN, pt.x, pt.y, 0, hwnd_, nullptr);
    PostMessageW(hwnd_, WM_NULL, 0, 0);
    DestroyMenu(menu);
}

void DesktopApp::hideToTray() {
    if (!hwnd_) return;
    windowVisible_ = false;
    KillTimer(hwnd_, kRenderTimerId); // 0% GPU/CPU GUI overhead while hidden in tray!
    ShowWindow(hwnd_, SW_HIDE);
    updateTrayTooltip();
}

void DesktopApp::restoreFromTray() {
    if (!hwnd_) return;
    windowVisible_ = true;
    ShowWindow(hwnd_, SW_RESTORE);
    SetForegroundWindow(hwnd_);
    lastFrameTime_ = std::chrono::steady_clock::now();
    // 33ms (~30Hz) smooth UI + battery micro-animation refresh ONLY while window is visible
    SetTimer(hwnd_, kRenderTimerId, 33, nullptr);
    InvalidateRect(hwnd_, nullptr, FALSE);
}

void DesktopApp::requestCleanExit() {
    exiting_ = true;
    osdOverlay_.stop();
    server_.releaseAllKeyboardKeys();
    if (clipListenerAdded_ && hwnd_) {
        RemoveClipboardFormatListener(hwnd_);
        clipListenerAdded_ = false;
    }
    KillTimer(hwnd_, kRenderTimerId);
    KillTimer(hwnd_, kTrayTimerId);
    KillTimer(hwnd_, kUsbPlugTimerId);
    removeTrayIcon();
    DestroyWindow(hwnd_);
}

void DesktopApp::requestElevationAsync(ElevationTrigger trigger) {
    if (!elevationCtrl_.beginAttempt(trigger)) return;

    server_.appendLog(trigger == ElevationTrigger::Manual
                          ? "Requesting Administrator privileges (UAC)..."
                          : "Phone requested Admin keyboard elevation (UAC)...");
    if (windowVisible_) InvalidateRect(hwnd_, nullptr, FALSE);

    const HWND targetHwnd   = hwnd_;
    const HWND ownerHwnd    = windowVisible_ ? hwnd_ : nullptr;
    const DWORD currentPid  = GetCurrentProcessId();
    const bool startMin     = !windowVisible_;

    std::thread([targetHwnd, ownerHwnd, currentPid, startMin]() {
        const ElevationLaunchResult res = launchElevatedSelfHandoff(ownerHwnd, currentPid, startMin);
        if (targetHwnd && IsWindow(targetHwnd)) {
            PostMessageW(targetHwnd, kElevateDoneMsg, res.started ? 1 : 0, res.cancelled ? 1 : 0);
        }
    }).detach();
}

void DesktopApp::triggerUsbConnectAsync(bool quietIfNotFound) {
    if (usbBusy_.exchange(true)) return;
    {
        std::lock_guard<std::mutex> lk(usbStatusMtx_);
        usbStatusText_ = "Checking USB RNDIS & ADB reverse...";
    }
    if (windowVisible_) InvalidateRect(hwnd_, nullptr, FALSE);

    const uint16_t port = server_.port();
    std::thread([this, port, quietIfNotFound]() {
        server_.requestNetworkRebind("USB check");
        const auto env = inspectNetworkEnvironment();
        bool hasRndis = false;
        std::string rndisIp;
        for (const auto& ep : env.physicalEndpoints) {
            if (ep.isUsbTethering) {
                hasRndis = true;
                rndisIp = ep.ip;
                break;
            }
        }

        const AdbReverseResult adbRes = runAdbReverseSilent(port);
        std::string status;
        if (hasRndis && adbRes.success) {
            status = "USB Ready: RNDIS (" + rndisIp + ") + ADB (127.0.0.1:" + std::to_string(port) + ")";
        } else if (hasRndis) {
            status = "USB Tethering Active (" + rndisIp + ":" + std::to_string(port) + ")";
        } else if (adbRes.success) {
            status = adbRes.message;
        } else if (quietIfNotFound) {
            status = "Ready — Plug USB Tethering or click Connect via USB";
        } else {
            status = adbRes.message;
        }

        {
            std::lock_guard<std::mutex> lk(usbStatusMtx_);
            usbStatusText_ = status;
        }
        if (!quietIfNotFound || hasRndis || adbRes.success) {
            server_.appendLog(status);
        }
        usbBusy_.store(false);
        if (hwnd_ && windowVisible_) PostMessageW(hwnd_, WM_APP + 200, 0, 0);
    }).detach();
}

void DesktopApp::refreshHealthChecksAsync() {
    const uint16_t port = server_.port();
    std::thread([this, port]() {
        vigemInstalled_.store(checkViGEmBusDriverInstalled() || server_.isVigemReady());
        firewallAllowed_.store(checkFirewallRulePresent(port));
        if (hwnd_ && windowVisible_) PostMessageW(hwnd_, WM_APP + 200, 0, 0);
    }).detach();
}

void DesktopApp::rebuildQrIfNeeded() {
    const uint32_t gen = server_.networkGeneration();
    const auto env = server_.getNetworkReport();
    if (gen != lastNetworkGen_) {
        lastNetworkGen_ = gen;
        if (selectedEndpointIdx_ >= static_cast<int>(env.physicalEndpoints.size())) {
            selectedEndpointIdx_ = 0;
        }
    }

    std::string ip = "127.0.0.1";
    if (!env.physicalEndpoints.empty()) {
        int idx = std::clamp(selectedEndpointIdx_, 0, static_cast<int>(env.physicalEndpoints.size()) - 1);
        ip = env.physicalEndpoints[static_cast<std::size_t>(idx)].ip;
    }

    cachedDisplayEndpoint_ = ip + ":" + std::to_string(server_.port());
    // Embed rotating 128-bit QR Fast-Trust secret so scanning QR authorizes the phone immediately!
    const std::string payload = cachedDisplayEndpoint_ + "?k=" + server_.packetAuth().qrSecretHex();
    if (payload != cachedQrPayload_) {
        cachedQrPayload_ = payload;
        generateQrCode(payload, cachedQr_);
    }
}

void DesktopApp::onPaint() {
    if (!windowVisible_) {
        PAINTSTRUCT ps;
        BeginPaint(hwnd_, &ps);
        EndPaint(hwnd_, &ps);
        return;
    }

    if (!createDeviceResources()) return;

    const auto now = std::chrono::steady_clock::now();
    float dtSec = std::chrono::duration<float>(now - lastFrameTime_).count();
    dtSec = std::clamp(dtSec, 0.001f, 0.1f);
    lastFrameTime_ = now;
    const float elapsedSec = std::chrono::duration<float>(now - startTime_).count();

    rebuildQrIfNeeded();

    const D2D1_SIZE_F size = rt_->GetSize();
    rt_->BeginDraw();
    renderDashboard(size.width, size.height, dtSec, elapsedSec);
    HRESULT hr = rt_->EndDraw();
    if (hr == static_cast<HRESULT>(D2DERR_RECREATE_TARGET)) {
        discardDeviceResources();
    }

    ValidateRect(hwnd_, nullptr);
}

void DesktopApp::fillRoundRect(const D2D1_RECT_F& r, float radius, const D2D1_COLOR_F& col) {
    brush_->SetColor(col);
    rt_->FillRoundedRectangle(D2D1::RoundedRect(r, radius, radius), brush_);
}

void DesktopApp::strokeRoundRect(const D2D1_RECT_F& r, float radius, const D2D1_COLOR_F& col, float strokeW) {
    brush_->SetColor(col);
    rt_->DrawRoundedRectangle(D2D1::RoundedRect(r, radius, radius), brush_, strokeW);
}

void DesktopApp::drawText(const std::wstring& txt, const D2D1_RECT_F& r,
                          IDWriteTextFormat* fmt, const D2D1_COLOR_F& col) {
    if (!fmt) return;
    brush_->SetColor(col);
    rt_->DrawTextW(txt.c_str(), static_cast<UINT32>(txt.size()), fmt, r, brush_,
                   D2D1_DRAW_TEXT_OPTIONS_CLIP);
}

void DesktopApp::drawTabularText(const std::wstring& txt, const D2D1_RECT_F& r,
                                 IDWriteTextFormat* fmt, const D2D1_COLOR_F& col) {
    if (!fmt || !dwFactory_) {
        drawText(txt, r, fmt, col);
        return;
    }
    const float maxW = std::max(1.0f, r.right - r.left);
    const float maxH = std::max(1.0f, r.bottom - r.top);
    IDWriteTextLayout* layout = nullptr;
    if (SUCCEEDED(dwFactory_->CreateTextLayout(
            txt.c_str(), static_cast<UINT32>(txt.size()), fmt, maxW, maxH, &layout)) && layout) {
        if (tabularTypo_) {
            DWRITE_TEXT_RANGE fullRange = {0, static_cast<UINT32>(txt.size())};
            layout->SetTypography(tabularTypo_, fullRange);
        }
        brush_->SetColor(col);
        rt_->DrawTextLayout(D2D1::Point2F(r.left, r.top), layout, brush_, D2D1_DRAW_TEXT_OPTIONS_CLIP);
        layout->Release();
    } else {
        drawText(txt, r, fmt, col);
    }
}

void DesktopApp::triggerDesktopAlert(const std::string& key, AlertSeverity sev, const std::wstring& msg,
                                     uint64_t nowMs, uint64_t cooldownMs, uint64_t autoDismissMs) {
    (void)cooldownMs;
    if (activeAlert_.severity != AlertSeverity::None &&
        static_cast<uint8_t>(sev) < static_cast<uint8_t>(activeAlert_.severity) &&
        (activeAlert_.expiresAtMs == 0 || nowMs < activeAlert_.expiresAtMs)) {
        return;
    }
    if (activeAlert_.key != key || activeAlert_.severity == AlertSeverity::None) {
        activeAlert_.animAlpha = 0.0f;
    }
    activeAlert_.key         = key;
    activeAlert_.severity    = sev;
    activeAlert_.message     = msg;
    activeAlert_.shownAtMs   = nowMs;
    activeAlert_.expiresAtMs = (autoDismissMs > 0) ? (nowMs + autoDismissMs) : 0;
}

void DesktopApp::evaluateLiveAlerts(const NetworkEnvironmentReport& env,
                                    const std::array<SlotSnapshot, kMaxPlayerSlots>& slots,
                                    bool uipiBlocked, uint64_t nowMs) {
    if (uipiBlocked && (lastUipiAlertMs_ == 0 || nowMs - lastUipiAlertMs_ > 18000)) {
        lastUipiAlertMs_ = nowMs;
        triggerDesktopAlert("uipi", AlertSeverity::Warning,
                            L"Admin needed for elevated window — click Run as Admin", nowMs, 18000, 6000);
    }
    if (env.tunVpnDetected && env.routeHijackedByTun && (lastVpnAlertMs_ == 0 || nowMs - lastVpnAlertMs_ > 25000)) {
        lastVpnAlertMs_ = nowMs;
        triggerDesktopAlert("vpn", AlertSeverity::Warning,
                            L"VPN TUN is intercepting LAN traffic — enable Local LAN Bypass", nowMs, 25000, 6000);
    }
    for (const auto& s : slots) {
        if (s.occupied && s.batteryPercent <= 15 && !s.batteryCharging) {
            if (lastBattAlertMs_ == 0 || nowMs - lastBattAlertMs_ > 45000) {
                lastBattAlertMs_ = nowMs;
                triggerDesktopAlert("batt", AlertSeverity::Warning,
                                    L"P" + std::to_wstring(s.slotNumber) + L" phone battery low (" +
                                    std::to_wstring(s.batteryPercent) + L"%)", nowMs, 45000, 5000);
            }
            break;
        }
    }
    if (server_.systemMonitor().isSubscribed()) {
        const auto tel = server_.systemMonitor().latestSnapshot();
        const int maxTemp = std::max(
            (tel.flags & kTelemetryFlagCpuTempOk) ? static_cast<int>(tel.cpu_temp_c) : 0,
            (tel.flags & kTelemetryFlagGpuTempOk) ? static_cast<int>(tel.gpu_temp_c) : 0);
        if (maxTemp >= 85 && (lastThermalAlertMs_ == 0 || nowMs - lastThermalAlertMs_ > 20000)) {
            lastThermalAlertMs_ = nowMs;
            const bool crit = (maxTemp >= 92);
            triggerDesktopAlert("thermal", crit ? AlertSeverity::Critical : AlertSeverity::Warning,
                                (crit ? L"Critical PC Thermal: " : L"High PC Temperature: ") +
                                std::to_wstring(maxTemp) + L"°C", nowMs, 20000, 5500);
        }
    }
    const uint64_t blockedNow = server_.packetAuth().blockedUntrustedCount();
    if (blockedNow > lastUntrustedCount_) {
        lastUntrustedCount_ = blockedNow;
        if (lastUntrustedAlertMs_ == 0 || nowMs - lastUntrustedAlertMs_ > 15000) {
            lastUntrustedAlertMs_ = nowMs;
            triggerDesktopAlert("untrusted_lan", AlertSeverity::Warning,
                                L"Blocked untrusted LAN request — approve pairing or scan QR",
                                nowMs, 15000, 5000);
        }
    }
}

void DesktopApp::showPairingTrayBalloon(const PendingPairingInfo& info) {
    if (!trayAdded_ || !info.active) return;
    NOTIFYICONDATAW nid = trayData_;
    nid.uFlags      = NIF_INFO;
    nid.dwInfoFlags = NIIF_INFO;
    std::wstring title = L"SFR — Pair New Device";
    std::wstring pinFmt = (info.pinCode.size() == 6)
        ? utf8ToWide(info.pinCode.substr(0, 3) + "-" + info.pinCode.substr(3, 3))
        : utf8ToWide(info.pinCode);
    std::wstring body = L"Allow \"" + utf8ToWide(info.deviceName) + L"\"? Code: " + pinFmt;
    wcsncpy(nid.szInfoTitle, title.c_str(), 63);
    nid.szInfoTitle[63] = L'\0';
    wcsncpy(nid.szInfo, body.c_str(), 255);
    nid.szInfo[255] = L'\0';
    Shell_NotifyIconW(NIM_MODIFY, &nid);
}

void DesktopApp::drawPendingPairingBanner(float pad, float topY, float w) {
    const auto p = server_.packetAuth().pendingPairing();
    if (!p.active) return;

    const auto pal = makeDesktopPalette(lightTheme_);
    D2D1_RECT_F r = D2D1::RectF(pad, topY, w - pad, topY + 42.0f);
    fillRoundRect(r, 10.0f, pal.card);
    strokeRoundRect(r, 10.0f, pal.accent, 1.4f);

    std::string pinDisp = (p.pinCode.size() == 6)
        ? (p.pinCode.substr(0, 3) + "-" + p.pinCode.substr(3, 3))
        : p.pinCode;
    std::wstring prompt = L"Allow \"" + utf8ToWide(p.deviceName) + L"\" (" +
                          utf8ToWide(p.sourceIp) + L")?    Code: " + utf8ToWide(pinDisp);
    drawTabularText(prompt, D2D1::RectF(r.left + 16.0f, r.top + 11.0f, r.right - 196.0f, r.bottom - 6.0f),
                    fmtBodyBold_, pal.textPrimary);

    D2D1_RECT_F denyBtn = D2D1::RectF(r.right - 90.0f, r.top + 7.0f, r.right - 12.0f, r.bottom - 7.0f);
    fillRoundRect(denyBtn, 7.0f, isHovered(denyBtn) ? pal.cardHover : pal.cardSub);
    strokeRoundRect(denyBtn, 7.0f, isHovered(denyBtn) ? pal.alertCrimson : pal.borderBright, 1.0f);
    drawText(L"Deny", denyBtn, fmtSmallCenter_, isHovered(denyBtn) ? pal.alertCrimson : pal.textPrimary);
    addHit(denyBtn, HitAction::DenyPairing);

    D2D1_RECT_F allowBtn = D2D1::RectF(denyBtn.left - 86.0f, r.top + 7.0f, denyBtn.left - 8.0f, r.bottom - 7.0f);
    fillRoundRect(allowBtn, 7.0f, isHovered(allowBtn) ? pal.accentGlow : pal.accent);
    drawText(L"Allow", allowBtn, fmtSmallCenter_, pal.onAccent);
    addHit(allowBtn, HitAction::ApprovePairing);
}

void DesktopApp::drawSleepTimerBanner(float pad, float topY, float w, const SleepTimerController::Status& st) {
    if (!st.active) return;
    const auto pal = makeDesktopPalette(lightTheme_);
    D2D1_RECT_F r = D2D1::RectF(pad, topY, w - pad, topY + 38.0f);
    fillRoundRect(r, 10.0f, pal.card);
    strokeRoundRect(r, 10.0f, st.warning60s ? pal.alertCrimson : pal.alertAmber, 1.4f);

    const uint16_t mins = static_cast<uint16_t>(st.remainingSec / 60u);
    const uint16_t secs = static_cast<uint16_t>(st.remainingSec % 60u);
    wchar_t tBuf[96] = {};
    std::swprintf(tBuf, 96, L"Remote %ls Timer Active  •  %02u:%02u remaining",
                  st.shutdownMode ? L"Shutdown" : L"Sleep",
                  static_cast<unsigned>(mins), static_cast<unsigned>(secs));
    drawTabularText(tBuf, D2D1::RectF(r.left + 16.0f, r.top + 9.0f, r.right - 134.0f, r.bottom - 6.0f),
                    fmtBodyBold_, st.warning60s ? pal.alertCrimson : pal.textPrimary);

    D2D1_RECT_F cancelBtn = D2D1::RectF(r.right - 122.0f, r.top + 6.0f, r.right - 12.0f, r.bottom - 6.0f);
    fillRoundRect(cancelBtn, 7.0f, isHovered(cancelBtn) ? pal.alertCrimson : pal.cardSub);
    strokeRoundRect(cancelBtn, 7.0f, pal.alertCrimson, 1.1f);
    drawText(L"Cancel Sleep", cancelBtn, fmtSmallCenter_, isHovered(cancelBtn) ? pal.onAccent : pal.alertCrimson);
    addHit(cancelBtn, HitAction::CancelSleepTimer);
}

void DesktopApp::drawThemeMorphIcon(const D2D1_RECT_F& r, float morphT, bool hovered) {
    // STRICT RULE: Icon-Only Sun <-> Moon morphing vector glyph (ZERO text labels!)
    const auto pal = makeDesktopPalette(lightTheme_);
    fillRoundRect(r, 8.0f, hovered ? pal.cardHover : pal.cardSub);
    strokeRoundRect(r, 8.0f, hovered ? pal.accent : pal.border, 1.0f);

    const float cx = (r.left + r.right) * 0.5f;
    const float cy = (r.top + r.bottom) * 0.5f;
    const float angleDeg = morphT * 180.0f;

    D2D1_MATRIX_3X2_F oldXf;
    rt_->GetTransform(&oldXf);
    rt_->SetTransform(D2D1::Matrix3x2F::Rotation(angleDeg, D2D1::Point2F(cx, cy)) * oldXf);

    brush_->SetColor(hovered ? pal.accent : pal.textPrimary);
    const float bodyR = 5.2f + (1.0f - morphT) * 1.6f; // Slightly larger crescent in Moon mode
    rt_->DrawEllipse(D2D1::Ellipse(D2D1::Point2F(cx, cy), bodyR, bodyR), brush_, 1.6f);

    if (morphT < 0.65f) {
        // Moon crescent cutout
        const float cutA = 1.0f - (morphT / 0.65f);
        brush_->SetColor(hovered ? pal.cardHover : pal.cardSub);
        const float cutR = bodyR * (0.78f * cutA);
        rt_->FillEllipse(D2D1::Ellipse(D2D1::Point2F(cx + 3.4f, cy - 2.4f), cutR, cutR), brush_);
        brush_->SetColor(hovered ? pal.accent : pal.textPrimary);
        rt_->DrawEllipse(D2D1::Ellipse(D2D1::Point2F(cx + 3.4f, cy - 2.4f), cutR, cutR), brush_, 1.1f * cutA);
    }
    if (morphT > 0.25f) {
        // Sun rays fade & expand smoothly as morphT -> 1.0
        const float rayScale = (morphT - 0.25f) / 0.75f;
        D2D1_COLOR_F rayCol = hovered ? pal.accent : pal.textPrimary;
        rayCol.a = rayScale;
        brush_->SetColor(rayCol);
        constexpr float kPi = 3.14159265f;
        for (int i = 0; i < 8; ++i) {
            const float rad = i * (kPi * 0.25f);
            const float r1 = 7.4f;
            const float r2 = 7.4f + 2.6f * rayScale;
            rt_->DrawLine(
                D2D1::Point2F(cx + std::cos(rad) * r1, cy + std::sin(rad) * r1),
                D2D1::Point2F(cx + std::cos(rad) * r2, cy + std::sin(rad) * r2),
                brush_, 1.5f);
        }
    }
    rt_->SetTransform(oldXf);
}

void DesktopApp::drawTopRightAlertPill(float w, float dtSec, uint64_t nowMs) {
    if (activeAlert_.severity == AlertSeverity::None) return;
    if (activeAlert_.expiresAtMs != 0 && nowMs >= activeAlert_.expiresAtMs) {
        activeAlert_.animAlpha = std::max(0.0f, activeAlert_.animAlpha - dtSec * 6.0f);
        if (activeAlert_.animAlpha <= 0.01f) {
            activeAlert_.severity = AlertSeverity::None;
            return;
        }
    } else {
        // Smooth 180ms slide-in / fade-in
        activeAlert_.animAlpha = std::min(1.0f, activeAlert_.animAlpha + dtSec / 0.18f);
    }

    const auto pal = makeDesktopPalette(lightTheme_);
    const float slideOffset = (1.0f - activeAlert_.animAlpha) * 20.0f;
    const float pillW = std::clamp(static_cast<float>(activeAlert_.message.size()) * 7.2f + 46.0f, 220.0f, 440.0f);
    const float pillH = 34.0f;
    D2D1_RECT_F r = D2D1::RectF(w - 18.0f - pillW + slideOffset, 76.0f, w - 18.0f + slideOffset, 76.0f + pillH);

    D2D1_COLOR_F edgeCol = (activeAlert_.severity == AlertSeverity::Critical) ? pal.alertCrimson
                         : (activeAlert_.severity == AlertSeverity::Warning)  ? pal.alertAmber
                                                                              : pal.accent;
    D2D1_COLOR_F fillCol = pal.alertFill;
    fillCol.a *= activeAlert_.animAlpha;
    edgeCol.a *= activeAlert_.animAlpha;
    D2D1_COLOR_F txtCol = pal.textPrimary;
    txtCol.a *= activeAlert_.animAlpha;

    fillRoundRect(r, 10.0f, fillCol);
    strokeRoundRect(r, 10.0f, edgeCol, 1.2f);

    // Refined small geometric semantic dot/exclamation glyph
    brush_->SetColor(edgeCol);
    rt_->FillEllipse(D2D1::Ellipse(D2D1::Point2F(r.left + 16.0f, (r.top + r.bottom) * 0.5f), 4.0f, 4.0f), brush_);

    drawText(activeAlert_.message, D2D1::RectF(r.left + 28.0f, r.top, r.right - 22.0f, r.bottom), fmtSmall_, txtCol);
    drawText(L"×", D2D1::RectF(r.right - 22.0f, r.top, r.right - 6.0f, r.bottom), fmtSmallCenter_, pal.textMuted);
    addHit(r, HitAction::DismissAlert);
}

void DesktopApp::addHit(const D2D1_RECT_F& r, HitAction action, int param) {
    hitZones_.push_back({r, action, param});
}

bool DesktopApp::isHovered(const D2D1_RECT_F& r) const noexcept {
    return mouseDipX_ >= r.left && mouseDipX_ <= r.right &&
           mouseDipY_ >= r.top  && mouseDipY_ <= r.bottom;
}

void DesktopApp::renderDashboard(float w, float h, float dtSec, float elapsedSec) {
    hitZones_.clear();

    // Smooth 240ms Sun <-> Moon morph & 4-Color Dual-Accent cross-dissolve transition
    const float morphTarget = lightTheme_ ? 1.0f : 0.0f;
    if (std::abs(themeMorphT_ - morphTarget) > 0.001f) {
        const float step = dtSec / 0.24f;
        themeMorphT_ = (themeMorphT_ < morphTarget)
            ? std::min(morphTarget, themeMorphT_ + step)
            : std::max(morphTarget, themeMorphT_ - step);
    }

    const auto pal = makeBlendedDesktopPalette(themeMorphT_);
    const uint64_t nowMs = nowMonotonicMs();

    rt_->Clear(pal.bg);
    // Procedural tileable micro-texture overlay (cached bitmap brush, ZERO per-frame allocation)
    if (ID2D1BitmapBrush* grain = lightTheme_ ? lightGrainBrush_ : darkGrainBrush_) {
        rt_->FillRectangle(D2D1::RectF(0.0f, 0.0f, w, h), grain);
    }

    const auto env   = server_.getNetworkReport();
    const auto slots = server_.getSlotSnapshots();
    const auto logs  = server_.getRecentLogs();

    const bool isAdmin     = elevationCtrl_.isElevated;
    const bool uipiBlocked = !isAdmin && server_.isUipiRecentlyBlocked();
    evaluateLiveAlerts(env, slots, uipiBlocked, nowMs);

    const float pad = 18.0f;

    // ========================================================================
    // 1. HEADER BAR (Official Icon + Title + Icon-Only Theme Toggle + Health Pills)
    // ========================================================================
    const float headerH = 56.0f;
    D2D1_RECT_F headerRect = D2D1::RectF(pad, 12.0f, w - pad, 12.0f + headerH);
    fillRoundRect(headerRect, 12.0f, pal.card);
    strokeRoundRect(headerRect, 12.0f, pal.border, 1.0f);

    if (iconBitmap_) {
        D2D1_RECT_F iconDst = D2D1::RectF(headerRect.left + 12.0f, headerRect.top + 10.0f,
                                          headerRect.left + 48.0f, headerRect.top + 46.0f);
        rt_->DrawBitmap(iconBitmap_, iconDst, 1.0f, D2D1_BITMAP_INTERPOLATION_MODE_LINEAR);
    }

    drawText(L"SFR", D2D1::RectF(headerRect.left + 58.0f, headerRect.top + 8.0f, headerRect.left + 190.0f, headerRect.top + 34.0f),
             fmtTitle_, pal.textPrimary);
    drawText(L"v2.9  •  Per-App Audio, No-ADB USB, Authority Games & Live Charts",
             D2D1::RectF(headerRect.left + 58.0f, headerRect.top + 33.0f, headerRect.left + 420.0f, headerRect.top + 50.0f),
             fmtSmall_, pal.textMuted);

    // Right-to-left header actions: [Icon-Only Theme Toggle] [Re-bind] [Firewall] [ViGEmBus] [Admin]
    float rx = headerRect.right - 12.0f;
    const float pillY1 = headerRect.top + 14.0f;
    const float pillY2 = headerRect.top + 42.0f;

    // Icon-Only Sun <-> Moon Theme Toggle (ZERO text labels!)
    D2D1_RECT_F themeBtn = D2D1::RectF(rx - 30.0f, pillY1, rx, pillY2);
    drawThemeMorphIcon(themeBtn, themeMorphT_, isHovered(themeBtn));
    addHit(themeBtn, HitAction::ToggleTheme);
    rx = themeBtn.left - 8.0f;

    // Refresh / Re-bind LAN button
    D2D1_RECT_F refreshBtn = D2D1::RectF(rx - 90.0f, pillY1, rx, pillY2);
    fillRoundRect(refreshBtn, 7.0f, isHovered(refreshBtn) ? pal.cardHover : pal.cardSub);
    strokeRoundRect(refreshBtn, 7.0f, isHovered(refreshBtn) ? pal.accent : pal.border, 1.0f);
    drawText(L"Re-bind LAN", refreshBtn, fmtSmallCenter_, pal.textPrimary);
    addHit(refreshBtn, HitAction::RefreshNetwork);
    rx = refreshBtn.left - 6.0f;

    // Firewall pill (90/10 monochrome + turquoise active)
    const bool fwOk = firewallAllowed_.load();
    const float fwW = fwOk ? 88.0f : 114.0f;
    D2D1_RECT_F fwPill = D2D1::RectF(rx - fwW, pillY1, rx, pillY2);
    fillRoundRect(fwPill, 7.0f, fwOk ? pal.accentTint : (isHovered(fwPill) ? pal.cardHover : pal.cardSub));
    strokeRoundRect(fwPill, 7.0f, fwOk ? pal.accent : pal.alertAmber, 1.0f);
    drawText(fwOk ? L"Firewall: OK" : L"Allow Firewall", fwPill, fmtSmallCenter_,
             fwOk ? pal.accent : pal.textPrimary);
    if (!fwOk) addHit(fwPill, HitAction::AllowFirewall);
    rx = fwPill.left - 6.0f;

    // ViGEmBus pill
    const bool vigemOk = vigemInstalled_.load() || server_.isVigemReady();
    const float vgW = vigemOk ? 94.0f : 112.0f;
    D2D1_RECT_F vgPill = D2D1::RectF(rx - vgW, pillY1, rx, pillY2);
    fillRoundRect(vgPill, 7.0f, vigemOk ? pal.accentTint : pal.cardSub);
    strokeRoundRect(vgPill, 7.0f, vigemOk ? pal.accent : pal.alertCrimson, 1.0f);
    drawText(vigemOk ? L"ViGEmBus: OK" : L"Install ViGEm", vgPill, fmtSmallCenter_,
             vigemOk ? pal.accent : pal.textPrimary);
    if (!vigemOk) addHit(vgPill, HitAction::InstallVigem);
    rx = vgPill.left - 6.0f;

    // Admin Elevation pill
    const float admW = isAdmin ? 88.0f : (uipiBlocked ? 116.0f : 98.0f);
    D2D1_RECT_F admPill = D2D1::RectF(rx - admW, pillY1, rx, pillY2);
    if (isAdmin) {
        fillRoundRect(admPill, 7.0f, pal.accentTint);
        strokeRoundRect(admPill, 7.0f, pal.accent, 1.0f);
        drawText(L"Admin Mode", admPill, fmtSmallCenter_, pal.accent);
    } else {
        const bool hov = isHovered(admPill);
        fillRoundRect(admPill, 7.0f, hov ? pal.accent : pal.cardSub);
        strokeRoundRect(admPill, 7.0f, hov ? pal.accent : (uipiBlocked ? pal.alertCrimson : pal.borderBright), 1.0f);
        drawText(elevationCtrl_.inFlight ? L"Waiting UAC..." : L"Run as Admin",
                 admPill, fmtSmallCenter_, hov ? pal.onAccent : pal.textPrimary);
        addHit(admPill, HitAction::RunAsAdmin);
    }
    rx = admPill.left - 6.0f;

    // VPN TUN subtle monochrome pill when active
    if (env.tunVpnDetected) {
        const bool hijacked = env.routeHijackedByTun;
        const float vpnW = 122.0f;
        if (rx - vpnW > headerRect.left + 335.0f) {
            D2D1_RECT_F vpnPill = D2D1::RectF(rx - vpnW, pillY1, rx, pillY2);
            fillRoundRect(vpnPill, 7.0f, pal.cardSub);
            strokeRoundRect(vpnPill, 7.0f, hijacked ? pal.alertAmber : pal.accent, 1.0f);
            drawText(hijacked ? L"VPN: Check LAN" : L"VPN: Bypass",
                     vpnPill, fmtSmallCenter_, hijacked ? pal.alertAmber : pal.accent);
            rx = vpnPill.left - 6.0f;
        }
    }

    // ========================================================================
    // 2. MAIN TWO-COLUMN LAYOUT (Shifts smoothly if Pairing or Sleep Timer Banner is active!)
    // ========================================================================
    const bool hasPendingPair = server_.packetAuth().pendingPairing().active;
    const auto sleepSt        = server_.systemStateMonitor().currentSleepStatus(nowMs);
    float bannerY = headerRect.bottom + 10.0f;
    if (hasPendingPair) {
        drawPendingPairingBanner(pad, bannerY, w);
        bannerY += 48.0f;
    }
    if (sleepSt.active) {
        drawSleepTimerBanner(pad, bannerY, w, sleepSt);
        bannerY += 44.0f;
    }
    const float bodyTop = (hasPendingPair || sleepSt.active) ? (bannerY + 4.0f) : (headerRect.bottom + 14.0f);
    const float bodyBot = h - pad;
    const float leftW   = std::clamp((w - pad * 3.0f) * 0.42f, 340.0f, 430.0f);
    const float leftX1  = pad;
    const float leftX2  = pad + leftW;
    const float rightX1 = leftX2 + 14.0f;
    const float rightX2 = w - pad;

    // ---- LEFT COLUMN: CONNECTION HUB CARD ----
    D2D1_RECT_F connCard = D2D1::RectF(leftX1, bodyTop, leftX2, bodyBot);
    fillRoundRect(connCard, 12.0f, pal.card);
    strokeRoundRect(connCard, 12.0f, pal.border, 1.0f);

    float cy = connCard.top + 14.0f;
    const float cx1 = connCard.left + 16.0f;
    const float cx2 = connCard.right - 16.0f;

    // Wired USB Section
    drawText(L"WIRED USB CONNECTION  (< 2 ms)", D2D1::RectF(cx1, cy, cx2, cy + 18.0f), fmtSection_, pal.textPrimary);
    cy += 24.0f;

    // Signature Turquoise primary CTA
    D2D1_RECT_F usbBtn = D2D1::RectF(cx1, cy, cx1 + 168.0f, cy + 34.0f);
    const bool usbBusy = usbBusy_.load();
    fillRoundRect(usbBtn, 8.0f, isHovered(usbBtn) ? pal.accentGlow : pal.accent);
    drawText(usbBusy ? L"Connecting USB..." : L"Connect via USB", usbBtn, fmtBodyBold_, pal.onAccent);
    addHit(usbBtn, HitAction::ConnectUsb);

    // Auto-Detect USB Plug Checkbox
    D2D1_RECT_F autoUsbHit = D2D1::RectF(usbBtn.right + 12.0f, cy + 4.0f, cx2, cy + 30.0f);
    D2D1_RECT_F autoUsbBox = D2D1::RectF(autoUsbHit.left, cy + 9.0f, autoUsbHit.left + 16.0f, cy + 25.0f);
    fillRoundRect(autoUsbBox, 4.0f, autoDetectUsb_ ? pal.accent : pal.cardSub);
    strokeRoundRect(autoUsbBox, 4.0f, autoDetectUsb_ ? pal.accent : pal.borderBright, 1.2f);
    drawText(L"Auto-Detect USB Plug", D2D1::RectF(autoUsbBox.right + 8.0f, cy + 4.0f, cx2, cy + 30.0f),
             fmtSmall_, pal.textPrimary);
    addHit(autoUsbHit, HitAction::ToggleAutoUsb);
    cy += 40.0f;

    std::string usbTextCopy;
    {
        std::lock_guard<std::mutex> lk(usbStatusMtx_);
        usbTextCopy = usbStatusText_;
    }
    const auto usbDirectList = server_.detectUsbDirectAdapters();
    const auto aoaStatus = server_.usbAoaTransport().getStatus();
    if (aoaStatus.connected) {
        usbTextCopy = "USB AOA 2.0 Connected (No ADB)";
    } else if (!usbDirectList.empty()) {
        usbTextCopy = "USB Direct (No ADB) • " + usbDirectList.front().ipv4;
    } else if (aoaStatus.mtpLockDetected) {
        usbTextCopy = "USB MTP active — Enable USB Tethering (No ADB), use ADB, or Zadig WinUSB";
    }
    drawText(utf8ToWide(usbTextCopy), D2D1::RectF(cx1, cy, cx2, cy + 18.0f), fmtSmall_,
             (aoaStatus.connected || !usbDirectList.empty()) ? pal.accent : pal.textMuted);
    cy += 24.0f;

    // Divider
    brush_->SetColor(pal.border);
    rt_->DrawLine(D2D1::Point2F(cx1, cy), D2D1::Point2F(cx2, cy), brush_, 1.0f);
    cy += 12.0f;

    // Wireless Section + Interface Picker + Sharp Vector QR Code
    drawText(L"WIRELESS & QR PAIRING  (Auto-Discovery)", D2D1::RectF(cx1, cy, cx2, cy + 18.0f),
             fmtSection_, pal.textPrimary);
    cy += 24.0f;

    if (!env.physicalEndpoints.empty()) {
        float px = cx1;
        for (int i = 0; i < static_cast<int>(env.physicalEndpoints.size()) && i < 3; ++i) {
            const auto& ep = env.physicalEndpoints[static_cast<std::size_t>(i)];
            std::wstring lbl = ep.isUsbTethering ? L"USB-RNDIS" : (ep.isWifi ? L"Wi-Fi" : L"Ethernet");
            const float pw = 88.0f;
            D2D1_RECT_F ifacePill = D2D1::RectF(px, cy, std::min(px + pw, cx2), cy + 24.0f);
            const bool sel = (i == selectedEndpointIdx_);
            fillRoundRect(ifacePill, 6.0f, sel ? pal.accentTint : pal.cardSub);
            strokeRoundRect(ifacePill, 6.0f, sel ? pal.accent : pal.border, 1.0f);
            drawText(lbl, ifacePill, fmtSmallCenter_, sel ? pal.accent : pal.textMuted);
            addHit(ifacePill, HitAction::SelectInterface, i);
            px = ifacePill.right + 6.0f;
        }
        cy += 32.0f;
    }

    // Crisp Vector QR Code (left) + Copyable IP:Port details (right)
    const float availQrH = std::max(108.0f, (connCard.bottom - 174.0f) - cy);
    const float qrBoxSize = std::clamp(std::min(availQrH, 158.0f), 112.0f, 158.0f);
    D2D1_RECT_F qrPlate = D2D1::RectF(cx1, cy, cx1 + qrBoxSize, cy + qrBoxSize);
    fillRoundRect(qrPlate, 10.0f, pal.qrPaper);
    strokeRoundRect(qrPlate, 10.0f, pal.border, 1.0f);

    if (cachedQr_.size > 0) {
        const float quiet = 12.0f;
        const float cell  = (qrBoxSize - quiet * 2.0f) / static_cast<float>(cachedQr_.size);
        brush_->SetColor(pal.qrInk);
        for (int y = 0; y < cachedQr_.size; ++y) {
            for (int x = 0; x < cachedQr_.size; ++x) {
                if (cachedQr_.isDark(x, y)) {
                    float mx = qrPlate.left + quiet + x * cell;
                    float my = qrPlate.top  + quiet + y * cell;
                    rt_->FillRectangle(D2D1::RectF(mx, my, mx + cell + 0.35f, my + cell + 0.35f), brush_);
                }
            }
        }
    }

    const float infoX1 = qrPlate.right + 14.0f;
    float iy = cy + 6.0f;
    drawText(L"Server Endpoint", D2D1::RectF(infoX1, iy, cx2, iy + 16.0f), fmtSmall_, pal.textMuted);
    iy += 20.0f;
    D2D1_RECT_F ipBox = D2D1::RectF(infoX1, iy, cx2, iy + 30.0f);
    fillRoundRect(ipBox, 6.0f, pal.cardSub);
    strokeRoundRect(ipBox, 6.0f, pal.border, 1.0f);
    drawTabularText(utf8ToWide(cachedDisplayEndpoint_), D2D1::RectF(ipBox.left + 8.0f, ipBox.top + 6.0f, ipBox.right - 6.0f, ipBox.bottom),
                    fmtMono_, pal.textPrimary);
    iy += 38.0f;

    const bool copiedNow = nowMs < copiedToastUntilMs_;
    D2D1_RECT_F copyBtn = D2D1::RectF(infoX1, iy, std::min(infoX1 + 110.0f, cx2), iy + 28.0f);
    fillRoundRect(copyBtn, 6.0f, copiedNow ? pal.accentTint : (isHovered(copyBtn) ? pal.cardHover : pal.cardSub));
    strokeRoundRect(copyBtn, 6.0f, copiedNow ? pal.accent : pal.borderBright, 1.0f);
    drawText(copiedNow ? L"Copied!" : L"Copy IP:Port", copyBtn, fmtSmallCenter_, copiedNow ? pal.accent : pal.textPrimary);
    addHit(copyBtn, HitAction::CopyIp);
    iy += 38.0f;

    drawText(L"Scan with SFR", D2D1::RectF(infoX1, iy, cx2, iy + 16.0f), fmtSmall_, pal.textMuted);
    iy += 16.0f;
    drawText(L"or Auto-Discover LAN", D2D1::RectF(infoX1, iy, cx2, iy + 16.0f), fmtSmall_, pal.textMuted);

    // Prominent Dual Feature Bar: Audio Broadcast (v2.6/v2.7 PTT) + Smart Window Mirror (v2.7 H.264)
    const float audioBarY = connCard.bottom - 160.0f;
    {
        const float halfGap = 4.0f;
        const float midBtnX = cx1 + (cx2 - cx1) * 0.50f;

        const auto aSnap = server_.audioBroadcast().getSnapshot();
        int listeners = 0;
        for (int idx = 0; idx < 5; ++idx) {
            if (aSnap.devices[static_cast<std::size_t>(idx)].state == kAudioStateAccepted) ++listeners;
        }
        D2D1_RECT_F audioBtn = D2D1::RectF(cx1, audioBarY, midBtnX - halfGap, audioBarY + 30.0f);
        fillRoundRect(audioBtn, 7.0f,
                      aSnap.broadcastActive ? pal.accentTint : (isHovered(audioBtn) ? pal.cardHover : pal.cardSub));
        strokeRoundRect(audioBtn, 7.0f,
                        aSnap.broadcastActive ? pal.accent : (isHovered(audioBtn) ? pal.accent : pal.borderBright), 1.1f);
        std::wstring audioLbl = aSnap.broadcastActive
            ? (L"Audio • LIVE (" + std::to_wstring(listeners) + L")")
            : L"Audio Broadcast";
        drawText(audioLbl, audioBtn, fmtSmallCenter_,
                 aSnap.broadcastActive ? pal.accent : pal.textPrimary);
        addHit(audioBtn, HitAction::OpenAudioBroadcast);

        const auto mSnap = server_.windowMirror().getSnapshot();
        D2D1_RECT_F mirrorBtn = D2D1::RectF(midBtnX + halfGap, audioBarY, cx2, audioBarY + 30.0f);
        fillRoundRect(mirrorBtn, 7.0f,
                      mSnap.active ? pal.accentTint : (isHovered(mirrorBtn) ? pal.cardHover : pal.cardSub));
        strokeRoundRect(mirrorBtn, 7.0f,
                        mSnap.active ? pal.accent : (isHovered(mirrorBtn) ? pal.accent : pal.borderBright), 1.1f);
        drawText(mSnap.active ? L"Mirror • LIVE" : L"Window Mirror", mirrorBtn, fmtSmallCenter_,
                 mSnap.active ? pal.accent : pal.textPrimary);
        addHit(mirrorBtn, HitAction::OpenWindowMirror);
    }

    // Bottom Settings Footer inside Left Card
    const float footerY = connCard.bottom - 122.0f;
    brush_->SetColor(pal.border);
    rt_->DrawLine(D2D1::Point2F(cx1, footerY), D2D1::Point2F(cx2, footerY), brush_, 1.0f);

    // Row 1: Start with Windows
    D2D1_RECT_F startupHit = D2D1::RectF(cx1, footerY + 6.0f, cx2, footerY + 26.0f);
    D2D1_RECT_F startupBox = D2D1::RectF(cx1, footerY + 8.0f, cx1 + 16.0f, footerY + 24.0f);
    fillRoundRect(startupBox, 4.0f, startupEnabled_ ? pal.accent : pal.cardSub);
    strokeRoundRect(startupBox, 4.0f, startupEnabled_ ? pal.accent : pal.borderBright, 1.2f);
    drawText(L"Start with Windows (Minimized to Tray)",
             D2D1::RectF(startupBox.right + 8.0f, footerY + 6.0f, cx2, footerY + 26.0f),
             fmtSmall_, pal.textPrimary);
    addHit(startupHit, HitAction::ToggleStartup);

    // Row 2: Auto-Elevate UAC + Auto-Sync Clipboard
    const float midFooterX = cx1 + (cx2 - cx1) * 0.50f;
    D2D1_RECT_F autoElevHit = D2D1::RectF(cx1, footerY + 31.0f, midFooterX - 4.0f, footerY + 51.0f);
    D2D1_RECT_F autoElevBox = D2D1::RectF(cx1, footerY + 33.0f, cx1 + 16.0f, footerY + 49.0f);
    const bool autoElevOn = elevationCtrl_.autoElevateOnType;
    fillRoundRect(autoElevBox, 4.0f, autoElevOn ? pal.accent : pal.cardSub);
    strokeRoundRect(autoElevBox, 4.0f, autoElevOn ? pal.accent : pal.borderBright, 1.2f);
    drawText(isAdmin ? L"Auto-Admin (Active)" : L"Auto-Elevate UAC",
             D2D1::RectF(autoElevBox.right + 7.0f, footerY + 31.0f, midFooterX - 4.0f, footerY + 51.0f),
             fmtSmall_, pal.textPrimary);
    addHit(autoElevHit, HitAction::ToggleAutoElevate);

    D2D1_RECT_F autoClipHit = D2D1::RectF(midFooterX + 4.0f, footerY + 31.0f, cx2, footerY + 51.0f);
    D2D1_RECT_F autoClipBox = D2D1::RectF(midFooterX + 4.0f, footerY + 33.0f, midFooterX + 20.0f, footerY + 49.0f);
    fillRoundRect(autoClipBox, 4.0f, autoSyncClipboard_ ? pal.accent : pal.cardSub);
    strokeRoundRect(autoClipBox, 4.0f, autoSyncClipboard_ ? pal.accent : pal.borderBright, 1.2f);
    drawText(L"Auto-Sync Clipboard",
             D2D1::RectF(autoClipBox.right + 7.0f, footerY + 31.0f, cx2, footerY + 51.0f),
             fmtSmall_, pal.textPrimary);
    addHit(autoClipHit, HitAction::ToggleAutoClipboard);

    // Row 3: Auto-Profile Switching toggle + Rules & Macros Config button
    const bool autoProfOn = server_.windowWatcher().isEnabled();
    D2D1_RECT_F autoProfHit = D2D1::RectF(cx1, footerY + 56.0f, midFooterX + 8.0f, footerY + 78.0f);
    D2D1_RECT_F autoProfBox = D2D1::RectF(cx1, footerY + 59.0f, cx1 + 16.0f, footerY + 75.0f);
    fillRoundRect(autoProfBox, 4.0f, autoProfOn ? pal.accent : pal.cardSub);
    strokeRoundRect(autoProfBox, 4.0f, autoProfOn ? pal.accent : pal.borderBright, 1.2f);
    drawText(L"Auto-Profile Switching",
             D2D1::RectF(autoProfBox.right + 7.0f, footerY + 56.0f, midFooterX + 8.0f, footerY + 78.0f),
             fmtSmall_, pal.textPrimary);
    addHit(autoProfHit, HitAction::ToggleAutoProfile);

    D2D1_RECT_F rulesBtn = D2D1::RectF(cx2 - 134.0f, footerY + 55.0f, cx2, footerY + 79.0f);
    fillRoundRect(rulesBtn, 6.0f, isHovered(rulesBtn) ? pal.cardHover : pal.cardSub);
    strokeRoundRect(rulesBtn, 6.0f, isHovered(rulesBtn) ? pal.accent : pal.borderBright, 1.0f);
    drawText(L"Rules & Macros...", rulesBtn, fmtSmallCenter_, pal.textPrimary);
    addHit(rulesBtn, HitAction::OpenRulesMacros);

    // Row 4: DSU Motion Server pill + LAN Auth + v2.5 Security/Racing/Diag/Backup + Quit
    const bool dsuOn = server_.isDsuRunning();
    D2D1_RECT_F dsuBtn = D2D1::RectF(cx1, footerY + 86.0f, cx1 + 106.0f, footerY + 112.0f);
    fillRoundRect(dsuBtn, 6.0f, dsuOn ? pal.accentTint : (isHovered(dsuBtn) ? pal.cardHover : pal.cardSub));
    strokeRoundRect(dsuBtn, 6.0f, dsuOn ? pal.accent : pal.borderBright, 1.0f);
    drawText(dsuOn ? L"DSU: ON" : L"DSU: OFF", dsuBtn, fmtSmallCenter_, dsuOn ? pal.accent : pal.textMuted);
    addHit(dsuBtn, HitAction::ToggleDsuServer);

    const bool lanAuthOn = server_.packetAuth().requireAuthOnLan();
    D2D1_RECT_F authBtn = D2D1::RectF(dsuBtn.right + 5.0f, footerY + 86.0f, dsuBtn.right + 87.0f, footerY + 112.0f);
    fillRoundRect(authBtn, 6.0f, lanAuthOn ? pal.accentTint : (isHovered(authBtn) ? pal.cardHover : pal.cardSub));
    strokeRoundRect(authBtn, 6.0f, lanAuthOn ? pal.accent : pal.alertAmber, 1.0f);
    drawText(lanAuthOn ? L"Auth: ON" : L"Auth: OFF", authBtn, fmtSmallCenter_, lanAuthOn ? pal.accent : pal.alertAmber);
    addHit(authBtn, HitAction::ToggleLanAuth);

    D2D1_RECT_F toolsBtn = D2D1::RectF(authBtn.right + 5.0f, footerY + 86.0f, cx2 - 64.0f, footerY + 112.0f);
    fillRoundRect(toolsBtn, 6.0f, isHovered(toolsBtn) ? pal.cardHover : pal.cardSub);
    strokeRoundRect(toolsBtn, 6.0f, isHovered(toolsBtn) ? pal.accent : pal.borderBright, 1.0f);
    drawText(L"Security & Sync", toolsBtn, fmtSmallCenter_, pal.textPrimary);
    addHit(toolsBtn, HitAction::OpenV25Tools);

    D2D1_RECT_F quitBtn = D2D1::RectF(cx2 - 58.0f, footerY + 86.0f, cx2, footerY + 112.0f);
    fillRoundRect(quitBtn, 6.0f, isHovered(quitBtn) ? pal.cardHover : pal.cardSub);
    strokeRoundRect(quitBtn, 6.0f, isHovered(quitBtn) ? pal.alertCrimson : pal.borderBright, 1.0f);
    drawText(L"Quit", quitBtn, fmtSmallCenter_, isHovered(quitBtn) ? pal.alertCrimson : pal.textPrimary);
    addHit(quitBtn, HitAction::QuitApp);

    // ========================================================================
    // 3. RIGHT COLUMN: v2.8 4-CATEGORY NAVIGATION BAR + 4 DISTINCT LIVE CHARTS & ROSTER
    // ========================================================================
    sampleDesktopCharts(nowMs, elapsedSec);

    // Sleek 4-Category Segmented Navigation Bar matching Android (`Play | Stand | Audio | Settings`)
    const float navH = 36.0f;
    D2D1_RECT_F navBar = D2D1::RectF(rightX1, bodyTop, rightX2, bodyTop + navH);
    fillRoundRect(navBar, 18.0f, pal.card);
    strokeRoundRect(navBar, 18.0f, pal.border, 1.0f);
    static const wchar_t* kTabNames[4] = {L"Play", L"Stand", L"Audio", L"Settings"};
    const float tabW = (navBar.right - navBar.left - 8.0f) / 4.0f;
    for (int t = 0; t < 4; ++t) {
        D2D1_RECT_F tr = D2D1::RectF(navBar.left + 4.0f + t * tabW, navBar.top + 4.0f,
                                     navBar.left + 4.0f + (t + 1) * tabW, navBar.bottom - 4.0f);
        const bool isAct = (activeNavTab_ == t);
        if (isAct) {
            fillRoundRect(tr, 14.0f, pal.accent);
        } else if (isHovered(tr)) {
            fillRoundRect(tr, 14.0f, pal.cardHover);
        }
        drawText(kTabNames[t], tr, fmtSmallCenter_, isAct ? pal.onAccent : pal.textMuted);
        addHit(tr, HitAction::SelectNavTab, t);
    }

    const float tabTop = navBar.bottom + 12.0f;
    const float tabH   = std::max(160.0f, bodyBot - tabTop);

    if (activeNavTab_ == 0) {
        // ---- TAB 0 (PLAY): Dual-Track Telemetry Ribbon + 4-Player Slots + Compact Authority Strip ----
        const float chartH = 112.0f;
        drawPlayTraceChart(D2D1::RectF(rightX1, tabTop, rightX2, tabTop + chartH));

        const float slotsTop = tabTop + chartH + 10.0f;
        const float authStripH = 74.0f;
        const float playersAreaH = std::max(140.0f, (bodyBot - slotsTop) - authStripH - 10.0f);
        const float slotGap = 8.0f;
        const float slotH   = std::max(58.0f, (playersAreaH - slotGap * 3.0f) / 4.0f);

        for (int i = 0; i < static_cast<int>(kMaxPlayerSlots); ++i) {
            const auto& s = slots[static_cast<std::size_t>(i)];
            const float sy1 = slotsTop + i * (slotH + slotGap);
            const float sy2 = sy1 + slotH;
            D2D1_RECT_F card = D2D1::RectF(rightX1, sy1, rightX2, sy2);

            fillRoundRect(card, 16.0f, pal.card);
            strokeRoundRect(card, 16.0f, s.occupied ? pal.accent : pal.border, 1.0f);
            fillRoundRect(D2D1::RectF(card.left + 8.0f, card.top + 10.0f, card.left + 12.0f, card.bottom - 10.0f),
                          2.0f, s.occupied ? pal.accent : pal.border);

            const float tx = card.left + 22.0f;
            drawText(L"P" + std::to_wstring(s.slotNumber),
                     D2D1::RectF(tx, card.top + 8.0f, tx + 38.0f, card.top + 32.0f),
                     fmtLargeNum_, s.occupied ? pal.textPrimary : pal.textMuted);

            if (!s.occupied) {
                drawText(L"Waiting for phone connection...",
                         D2D1::RectF(tx + 44.0f, card.top + 12.0f, card.right - 20.0f, card.top + 34.0f),
                         fmtBody_, pal.textMuted);
                batteryAnims_[static_cast<std::size_t>(i)].initialized = false;
                continue;
            }

            D2D1_RECT_F linkPill = D2D1::RectF(tx + 42.0f, card.top + 10.0f, tx + 96.0f, card.top + 30.0f);
            fillRoundRect(linkPill, 10.0f, pal.accentTint);
            strokeRoundRect(linkPill, 10.0f, pal.accent, 1.0f);
            drawText(s.isUsb ? L"USB" : L"Wi-Fi", linkPill, fmtSmallCenter_, pal.accent);

            const std::wstring metrics =
                L"RTT " + formatRttW(s.rttMsX10) + L"   •   Loss " + formatLossW(s.packetLossPerMille);
            drawTabularText(metrics, D2D1::RectF(linkPill.right + 10.0f, card.top + 11.0f, card.right - 165.0f, card.top + 32.0f),
                            fmtBody_, pal.textPrimary);

            drawText(utf8ToWide(s.endpointLabel) + (s.isNeutralized ? L"  •  Idle" : L"  •  Active"),
                     D2D1::RectF(tx, card.top + 34.0f, card.right - 215.0f, card.bottom - 6.0f),
                     fmtSmall_, pal.textMuted);

            const bool isX360 = (s.mode == EmulationMode::Xbox360);
            D2D1_RECT_F modeBtn = D2D1::RectF(card.right - 206.0f, card.top + 30.0f, card.right - 114.0f, card.top + 54.0f);
            fillRoundRect(modeBtn, 12.0f, isHovered(modeBtn) ? pal.cardHover : pal.cardSub);
            strokeRoundRect(modeBtn, 12.0f, isHovered(modeBtn) ? pal.accent : pal.borderBright, 1.0f);
            drawText(isX360 ? L"Xbox 360 ⇄" : L"DS4 ⇄", modeBtn, fmtSmallCenter_, pal.textPrimary);
            addHit(modeBtn, HitAction::SwitchSlotMode, i);

            drawBatteryWidget(card.right - 98.0f, card.top + 14.0f, 82.0f, 34.0f,
                              s.batteryPercent, s.batteryCharging,
                              batteryAnims_[static_cast<std::size_t>(i)], dtSec, elapsedSec);
        }

        // Docked Compact Authority & Mini-Game Strip at bottom of Tab 0
        drawAuthorityRosterPanel(D2D1::RectF(rightX1, bodyBot - authStripH, rightX2, bodyBot), slots);
    } else if (activeNavTab_ == 1) {
        // ---- TAB 1 (STAND): Glowing Bezier Area Curve + Window Mirror & Hardware Summary ----
        const float curveH = std::max(200.0f, tabH * 0.56f);
        drawStandBezierChart(D2D1::RectF(rightX1, tabTop, rightX2, tabTop + curveH));

        D2D1_RECT_F standCard = D2D1::RectF(rightX1, tabTop + curveH + 12.0f, rightX2, bodyBot);
        fillRoundRect(standCard, 20.0f, pal.card);
        strokeRoundRect(standCard, 20.0f, pal.border, 1.0f);

        const auto tel = server_.systemMonitor().latestSnapshot();
        const auto mSnap = server_.windowMirror().getSnapshot();
        drawText(L"LAPTOP DESK STAND & SMART WINDOW MIRROR",
                 D2D1::RectF(standCard.left + 18.0f, standCard.top + 16.0f, standCard.right - 18.0f, standCard.top + 36.0f),
                 fmtSection_, pal.textPrimary);

        wchar_t hwLine[160] = {};
        std::swprintf(hwLine, 160, L"CPU %u%%   •   GPU %u%% (%u°C)   •   RAM %u%%   •   VRAM %u/%u MB",
                      static_cast<unsigned>(tel.cpu_usage_pct),
                      static_cast<unsigned>(tel.gpu_usage_pct),
                      static_cast<unsigned>(tel.gpu_temp_c == 255 ? 0 : tel.gpu_temp_c),
                      static_cast<unsigned>(tel.ram_usage_pct),
                      static_cast<unsigned>(tel.gpu_vram_used_mb),
                      static_cast<unsigned>(tel.gpu_vram_total_mb));
        drawTabularText(hwLine,
                        D2D1::RectF(standCard.left + 18.0f, standCard.top + 44.0f, standCard.right - 18.0f, standCard.top + 68.0f),
                        fmtBody_, pal.textMuted);

        D2D1_RECT_F openMirrorBtn = D2D1::RectF(standCard.left + 18.0f, standCard.top + 82.0f, standCard.left + 250.0f, standCard.top + 120.0f);
        fillRoundRect(openMirrorBtn, 16.0f, isHovered(openMirrorBtn) ? pal.accentGlow : pal.accent);
        drawText(mSnap.active ? L"Window Mirror • LIVE (Configure)" : L"Open Smart Window Mirror...",
                 openMirrorBtn, fmtBodyBold_, pal.onAccent);
        addHit(openMirrorBtn, HitAction::OpenWindowMirror);

        if (!elevationCtrl_.isElevated) {
            D2D1_RECT_F adminFpsBtn = D2D1::RectF(openMirrorBtn.right + 12.0f, standCard.top + 82.0f,
                                                  std::min(standCard.right - 18.0f, openMirrorBtn.right + 252.0f), standCard.top + 120.0f);
            fillRoundRect(adminFpsBtn, 16.0f, isHovered(adminFpsBtn) ? pal.cardHover : pal.cardSub);
            strokeRoundRect(adminFpsBtn, 16.0f, isHovered(adminFpsBtn) ? pal.accent : pal.borderBright, 1.0f);
            drawText(L"Run as Admin (Enable Live FPS)", adminFpsBtn, fmtSmallCenter_, pal.textPrimary);
            addHit(adminFpsBtn, HitAction::RunAsAdmin);
        }

        if (!mSnap.pipelineReadout.empty()) {
            drawTabularText(utf8ToWide(mSnap.pipelineReadout),
                            D2D1::RectF(standCard.left + 18.0f, standCard.top + 126.0f, standCard.right - 18.0f, standCard.top + 146.0f),
                            fmtSmall_, mSnap.zeroCopyGpu ? pal.accent : pal.textMuted);
        }
    } else if (activeNavTab_ == 2) {
        // ---- TAB 2 (AUDIO): Symmetric Breathing Soundwave + Per-App Capture Source + Roster ----
        const float waveH = 142.0f;
        drawAudioWaveChart(D2D1::RectF(rightX1, tabTop, rightX2, tabTop + waveH), elapsedSec);

        // v2.9 Per-App Windows Audio Capture Selector Strip (WASAPI Process Loopback)
        if (cachedAudioApps_.empty() || (nowMs - lastAudioAppsRefreshMs_) > 4000ULL) {
            cachedAudioApps_ = server_.audioBroadcast().enumerateActiveAudioApps();
            lastAudioAppsRefreshMs_ = nowMs;
        }
        const auto aSnapTab = server_.audioBroadcast().getSnapshot();
        const float appRowY = tabTop + waveH + 8.0f;
        D2D1_RECT_F appPickBtn = D2D1::RectF(rightX1, appRowY, rightX2 - 86.0f, appRowY + 32.0f);
        fillRoundRect(appPickBtn, 12.0f, isHovered(appPickBtn) ? pal.cardHover : pal.card);
        strokeRoundRect(appPickBtn, 12.0f,
                        (aSnapTab.selectedCapturePid != 0) ? pal.accent : pal.borderBright, 1.0f);
        std::wstring capLbl = L"Capture Source: " + utf8ToWide(aSnapTab.selectedCaptureAppName) +
            (aSnapTab.processLoopbackSupported ? L"  ▾" : L" (Win10 20348+ needed)");
        drawText(capLbl, D2D1::RectF(appPickBtn.left + 12.0f, appPickBtn.top, appPickBtn.right - 8.0f, appPickBtn.bottom),
                 fmtSmall_, (aSnapTab.selectedCapturePid != 0) ? pal.accent : pal.textPrimary);
        addHit(appPickBtn, HitAction::CycleAudioCaptureApp);

        D2D1_RECT_F appRefBtn = D2D1::RectF(rightX2 - 78.0f, appRowY, rightX2, appRowY + 32.0f);
        fillRoundRect(appRefBtn, 12.0f, isHovered(appRefBtn) ? pal.cardHover : pal.cardSub);
        strokeRoundRect(appRefBtn, 12.0f, pal.borderBright, 1.0f);
        drawText(L"Refresh", appRefBtn, fmtSmallCenter_, pal.textPrimary);
        addHit(appRefBtn, HitAction::RefreshAudioApps);

        D2D1_RECT_F audioCta = D2D1::RectF(rightX1, appRowY + 38.0f, rightX2, appRowY + 74.0f);
        fillRoundRect(audioCta, 16.0f, isHovered(audioCta) ? pal.accentGlow : pal.accent);
        drawText(L"Open Multi-Device Audio Broadcast & PTT Intercom Console...", audioCta, fmtBodyBold_, pal.onAccent);
        addHit(audioCta, HitAction::OpenAudioBroadcast);

        drawAuthorityRosterPanel(D2D1::RectF(rightX1, audioCta.bottom + 10.0f, rightX2, bodyBot), slots);
    } else {
        // ---- TAB 3 (SETTINGS): Link Stability Oscilloscope + Activity Log ----
        const float oscH = 166.0f;
        drawLinkCorridorChart(D2D1::RectF(rightX1, tabTop, rightX2, tabTop + oscH));

        D2D1_RECT_F logCard = D2D1::RectF(rightX1, tabTop + oscH + 12.0f, rightX2, bodyBot);
        fillRoundRect(logCard, 20.0f, pal.card);
        strokeRoundRect(logCard, 20.0f, pal.border, 1.0f);

        drawText(L"RECENT ACTIVITY & DIAGNOSTICS",
                 D2D1::RectF(logCard.left + 16.0f, logCard.top + 12.0f, logCard.right - 16.0f, logCard.top + 32.0f),
                 fmtSection_, pal.textPrimary);

        const std::size_t maxShow = 10;
        const std::size_t startIdx = (logs.size() > maxShow) ? (logs.size() - maxShow) : 0;
        float ly = logCard.top + 38.0f;
        for (std::size_t i = startIdx; i < logs.size() && ly + 20.0f < logCard.bottom - 10.0f; ++i) {
            drawText(L"•  " + utf8ToWide(logs[i]),
                     D2D1::RectF(logCard.left + 16.0f, ly, logCard.right - 16.0f, ly + 20.0f),
                     fmtSmall_, pal.textMuted);
            ly += 20.0f;
        }
    }

    // ========================================================================
    // 4. TOP-RIGHT IN-APP ALERT NOTIFICATION PILL (Rendered cleanly on top!)
    // ========================================================================
    drawTopRightAlertPill(w, dtSec, nowMs);
}

void DesktopApp::sampleDesktopCharts(uint64_t nowMs, float elapsedSec) {
    if (lastChartSampleMs_ != 0 && (nowMs - lastChartSampleMs_) < 220ULL) return;
    lastChartSampleMs_ = nowMs;

    const auto prof  = server_.getProfilerSnapshot();
    const auto tel   = server_.systemMonitor().latestSnapshot();
    const auto aSnap = server_.audioBroadcast().getSnapshot();

    // Tab 0 Play Dual-Track Ribbon
    const float hzNorm = std::clamp(static_cast<float>(prof.rxHz) / 250.0f, 0.0f, 1.0f);
    chartPlayPri_[static_cast<std::size_t>(chartPlayHead_)] = hzNorm > 0.01f ? hzNorm : (0.18f + 0.08f * std::sin(elapsedSec * 1.4f));
    chartPlaySec_[static_cast<std::size_t>(chartPlayHead_)] = 0.35f;
    chartPlayHead_ = (chartPlayHead_ + 1) % 60;
    if (chartPlayCount_ < 60) ++chartPlayCount_;

    // Tab 1 Stand Bezier Curve (never inject fake 60 FPS or fake 48°C when unavailable!)
    const float fpsVal = ((tel.extra_flags & kTelemetryExtraFpsValid) != 0 && tel.fps_x10 != kTelemetryFpsUnavailable)
        ? (tel.fps_x10 / 10.0f) : 0.0f;
    const float gpuT   = ((tel.flags & kTelemetryFlagGpuTempOk) != 0 && tel.gpu_temp_c != 255)
        ? static_cast<float>(tel.gpu_temp_c) : 0.0f;
    const float cpuP   = static_cast<float>(tel.cpu_usage_pct);
    chartStandFps_[static_cast<std::size_t>(chartStandHead_)] = fpsVal;
    chartStandGpu_[static_cast<std::size_t>(chartStandHead_)] = gpuT;
    chartStandCpu_[static_cast<std::size_t>(chartStandHead_)] = cpuP;
    chartStandHead_ = (chartStandHead_ + 1) % 48;
    if (chartStandCount_ < 48) ++chartStandCount_;

    // Tab 2 Audio Symmetric 36-Capsule Envelope
    chartAudioPhase_ += 0.38f;
    const float rmsNorm = std::clamp(static_cast<float>(aSnap.sourceVuPct) / 100.0f, 0.0f, 1.0f);
    for (int i = 0; i < 36; ++i) {
        const float dist = std::fabs(i - 17.5f) / 17.5f;
        const float env  = 0.22f + 0.78f * (0.5f + 0.5f * std::cos(dist * 3.14159265f));
        const float wave = 0.55f + 0.45f * std::sin(chartAudioPhase_ + i * 0.52f);
        const float target = (rmsNorm > 0.02f)
            ? std::clamp(0.06f + rmsNorm * env * wave, 0.04f, 1.0f)
            : std::clamp((0.05f + 0.03f * std::sin(chartAudioPhase_ * 0.6f + i * 0.25f)) * env, 0.03f, 0.14f);
        chartAudioBars_[static_cast<std::size_t>(i)] += (target - chartAudioBars_[static_cast<std::size_t>(i)]) * 0.28f;
    }

    // Tab 3 Settings Link Stability Oscilloscope
    chartRtt_[static_cast<std::size_t>(chartRttHead_)] = (prof.liveRttMs > 0.01f) ? prof.liveRttMs : 2.1f;
    chartRttHead_ = (chartRttHead_ + 1) % 90;
    if (chartRttCount_ < 90) ++chartRttCount_;
}

void DesktopApp::drawPlayTraceChart(const D2D1_RECT_F& r) {
    const auto pal = makeBlendedDesktopPalette(themeMorphT_);
    fillRoundRect(r, 20.0f, pal.card);
    strokeRoundRect(r, 20.0f, pal.border, 1.0f);
    drawText(L"Session Trace", D2D1::RectF(r.left + 16.0f, r.top + 10.0f, r.left + 180.0f, r.top + 28.0f), fmtSection_, pal.textPrimary);

    const auto prof = server_.getProfilerSnapshot();
    const std::wstring peakTxt = (prof.rxHz > 0) ? (std::to_wstring(prof.rxHz) + L" Hz") : L"Standby";
    D2D1_RECT_F pRect = D2D1::RectF(r.right - 92.0f, r.top + 8.0f, r.right - 14.0f, r.top + 28.0f);
    fillRoundRect(pRect, 10.0f, pal.accentTint);
    drawTabularText(peakTxt, pRect, fmtSmallCenter_, pal.accent);

    const float x1 = r.left + 16.0f, x2 = r.right - 16.0f;
    const float y1 = r.top + 36.0f, y2 = r.bottom - 14.0f;
    brush_->SetColor(pal.border);
    rt_->DrawLine(D2D1::Point2F(x1, y1), D2D1::Point2F(x2, y1), brush_, 0.8f);
    rt_->DrawLine(D2D1::Point2F(x1, (y1 + y2) * 0.5f), D2D1::Point2F(x2, (y1 + y2) * 0.5f), brush_, 0.8f);
    rt_->DrawLine(D2D1::Point2F(x1, y2), D2D1::Point2F(x2, y2), brush_, 0.8f);

    if (chartPlayCount_ < 2) return;
    const int start = (chartPlayCount_ < 60) ? 0 : chartPlayHead_;
    const float stepX = (x2 - x1) / static_cast<float>(chartPlayCount_ - 1);
    const float h = y2 - y1;

    D2D1_COLOR_F secCol = pal.textPrimary;
    secCol.a = 0.45f;
    for (int i = 1; i < chartPlayCount_; ++i) {
        const int i0 = (start + i - 1) % 60;
        const int i1 = (start + i) % 60;
        const float px0 = x1 + (i - 1) * stepX;
        const float px1 = x1 + i * stepX;
        brush_->SetColor(secCol);
        rt_->DrawLine(D2D1::Point2F(px0, y2 - chartPlaySec_[static_cast<std::size_t>(i0)] * h),
                      D2D1::Point2F(px1, y2 - chartPlaySec_[static_cast<std::size_t>(i1)] * h), brush_, 1.3f);
        brush_->SetColor(pal.accent);
        rt_->DrawLine(D2D1::Point2F(px0, y2 - chartPlayPri_[static_cast<std::size_t>(i0)] * h),
                      D2D1::Point2F(px1, y2 - chartPlayPri_[static_cast<std::size_t>(i1)] * h), brush_, 2.2f);
    }
}

void DesktopApp::drawStandBezierChart(const D2D1_RECT_F& r) {
    const auto pal = makeBlendedDesktopPalette(themeMorphT_);
    fillRoundRect(r, 20.0f, pal.card);
    strokeRoundRect(r, 20.0f, pal.border, 1.0f);
    drawText(L"Live Hardware Curve", D2D1::RectF(r.left + 16.0f, r.top + 12.0f, r.left + 210.0f, r.top + 32.0f), fmtSection_, pal.textPrimary);

    static const wchar_t* kMetricLabels[3] = {L"FPS", L"GPU °C", L"CPU %"};
    const float segW = 62.0f;
    for (int m = 0; m < 3; ++m) {
        D2D1_RECT_F mr = D2D1::RectF(r.right - 16.0f - (3 - m) * segW, r.top + 10.0f,
                                     r.right - 20.0f - (2 - m) * segW, r.top + 32.0f);
        const bool sel = (standChartMetric_ == m);
        fillRoundRect(mr, 11.0f, sel ? pal.accent : pal.cardSub);
        drawText(kMetricLabels[m], mr, fmtSmallCenter_, sel ? pal.onAccent : pal.textMuted);
        addHit(mr, HitAction::SelectStandMetric, m);
    }

    const auto telNow = server_.systemMonitor().latestSnapshot();
    if (standChartMetric_ == 0 && (telNow.extra_flags & kTelemetryExtraFpsValid) == 0) {
        const wchar_t* msg = ((telNow.extra_flags & kTelemetryExtraFpsNeedsAdminOrRtss) != 0 || !elevationCtrl_.isElevated)
            ? L"N/A — Run as Admin (Enable Live FPS) or open RTSS"
            : L"N/A — Waiting for active 3D / game frames";
        drawText(msg, D2D1::RectF(r.left + 16.0f, r.top + 60.0f, r.right - 16.0f, r.bottom - 16.0f), fmtSmallCenter_, pal.textMuted);
        return;
    }

    if (chartStandCount_ < 2) return;
    const auto& ring = (standChartMetric_ == 0) ? chartStandFps_ : (standChartMetric_ == 1 ? chartStandGpu_ : chartStandCpu_);
    const int start = (chartStandCount_ < 48) ? 0 : chartStandHead_;
    const float x1 = r.left + 18.0f, x2 = r.right - 18.0f;
    const float y1 = r.top + 70.0f, y2 = r.bottom - 18.0f;
    const float stepX = (x2 - x1) / static_cast<float>(chartStandCount_ - 1);
    const float h = std::max(24.0f, y2 - y1);

    float minVal = 9999.0f;
    float peakVal = 0.0f;
    for (int i = 0; i < chartStandCount_; ++i) {
        const float v = ring[static_cast<std::size_t>((start + i) % 48)];
        if (v < minVal) minVal = v;
        if (v > peakVal) peakVal = v;
    }

    // Sensible padded bounds (v2.8.1 Fix 2): GPU Temp minimum 20°C span; CPU % fixed 0..100%; FPS 0..max(60, peak*1.15)
    float rangeLo = 0.0f;
    float rangeHi = 100.0f;
    if (standChartMetric_ == 0) {
        rangeLo = 0.0f;
        rangeHi = std::max(60.0f, peakVal * 1.15f);
    } else if (standChartMetric_ == 1) {
        rangeLo = std::max(20.0f, minVal - 6.0f);
        rangeHi = std::min(100.0f, peakVal + 6.0f);
        if (rangeHi - rangeLo < 20.0f) {
            const float mid = (minVal + peakVal) * 0.5f;
            rangeLo = std::clamp(mid - 10.0f, 20.0f, 80.0f);
            rangeHi = std::min(100.0f, rangeLo + 20.0f);
        }
    }
    const float span = std::max(1.0f, rangeHi - rangeLo);
    auto normY = [&](float val) { return y2 - std::clamp((val - rangeLo) / span, 0.03f, 0.98f) * h; };

    // Muted historical Peak readout in header (separate from Live dot!)
    const wchar_t* unit = (standChartMetric_ == 0) ? L"FPS" : (standChartMetric_ == 1 ? L"°C" : L"%");
    wchar_t peakHdr[64] = {};
    std::swprintf(peakHdr, 64, L"Peak %.0f %ls  •  %.0f–%.0f%ls", peakVal, unit, rangeLo, rangeHi, unit);
    drawTabularText(peakHdr, D2D1::RectF(r.left + 16.0f, r.top + 32.0f, r.left + 260.0f, r.top + 48.0f), fmtSmall_, pal.textMuted);

    D2D1_COLOR_F areaCol = pal.accent;
    areaCol.a = 0.16f;
    for (int i = 1; i < chartStandCount_; ++i) {
        const float v0 = ring[static_cast<std::size_t>((start + i - 1) % 48)];
        const float v1 = ring[static_cast<std::size_t>((start + i) % 48)];
        const float px0 = x1 + (i - 1) * stepX;
        const float px1 = x1 + i * stepX;
        const float py0 = normY(v0);
        const float py1 = normY(v1);
        brush_->SetColor(areaCol);
        rt_->FillRectangle(D2D1::RectF(px0, std::min(py0, py1), px1 + 0.5f, y2), brush_);
        brush_->SetColor(pal.accent);
        rt_->DrawLine(D2D1::Point2F(px0, py0), D2D1::Point2F(px1, py1), brush_, 2.5f);
    }

    // Active Live Right-Edge Glowing Dot + Vertical Drop-Line + Elevated Floating Callout Pill!
    const int liveI = chartStandCount_ - 1;
    const float liveVal = ring[static_cast<std::size_t>((start + liveI) % 48)];
    const float fx = x1 + liveI * stepX;
    const float fy = normY(liveVal);
    D2D1_COLOR_F dropCol = pal.textPrimary; dropCol.a = 0.35f;
    brush_->SetColor(dropCol);
    rt_->DrawLine(D2D1::Point2F(fx, fy + 6.0f), D2D1::Point2F(fx, y2), brush_, 1.0f);

    D2D1_COLOR_F haloCol = pal.accent; haloCol.a = 0.28f;
    brush_->SetColor(haloCol);
    rt_->FillEllipse(D2D1::Ellipse(D2D1::Point2F(fx, fy), 10.0f, 10.0f), brush_);
    brush_->SetColor(pal.accent);
    rt_->FillEllipse(D2D1::Ellipse(D2D1::Point2F(fx, fy), 4.0f, 4.0f), brush_);

    wchar_t callout[48] = {};
    std::swprintf(callout, 48, L"Live %.0f %ls", liveVal, unit);
    const float pw = 92.0f;
    const float pcx = std::clamp(fx, r.left + 16.0f + pw * 0.5f, r.right - 16.0f - pw * 0.5f);
    D2D1_RECT_F cPill = D2D1::RectF(pcx - pw * 0.5f, std::max(r.top + 42.0f, fy - 36.0f), pcx + pw * 0.5f, std::max(r.top + 64.0f, fy - 14.0f));
    fillRoundRect(cPill, 11.0f, pal.cardSub);
    strokeRoundRect(cPill, 11.0f, pal.accent, 1.0f);
    drawTabularText(callout, cPill, fmtSmallCenter_, pal.textPrimary);
}

void DesktopApp::drawAudioWaveChart(const D2D1_RECT_F& r, float elapsedSec) {
    const auto pal = makeBlendedDesktopPalette(themeMorphT_);
    fillRoundRect(r, 20.0f, pal.card);
    strokeRoundRect(r, 20.0f, pal.border, 1.0f);
    drawText(L"Audio Envelope", D2D1::RectF(r.left + 16.0f, r.top + 10.0f, r.left + 180.0f, r.top + 28.0f), fmtSection_, pal.textPrimary);

    const auto aSnap = server_.audioBroadcast().getSnapshot();
    const bool pttOn = !aSnap.activePttSpeaker.empty();
    drawText(pttOn ? (L"PTT: " + utf8ToWide(aSnap.activePttSpeaker)) : (aSnap.broadcastActive ? L"LIVE 48 kHz" : L"STANDBY"),
             D2D1::RectF(r.right - 170.0f, r.top + 10.0f, r.right - 16.0f, r.top + 28.0f),
             fmtSmall_, pttOn ? pal.textPrimary : pal.accent);

    const float x1 = r.left + 20.0f, x2 = r.right - 20.0f;
    const float cy = r.top + 32.0f + (r.bottom - r.top - 42.0f) * 0.5f;
    const float maxHalf = std::max(14.0f, (r.bottom - r.top - 48.0f) * 0.48f);

    brush_->SetColor(pal.border);
    rt_->DrawLine(D2D1::Point2F(x1, cy), D2D1::Point2F(x2, cy), brush_, 1.0f);

    const float stepX = (x2 - x1) / 35.0f;
    for (int i = 0; i < 36; ++i) {
        const float cx = x1 + i * stepX;
        const float dist = std::fabs(i - 17.5f) / 17.5f;
        D2D1_COLOR_F c = pal.accent;
        c.a = std::clamp(0.35f + 0.65f * (1.0f - dist * 0.65f), 0.25f, 1.0f);
        const float halfH = std::max(2.0f, chartAudioBars_[static_cast<std::size_t>(i)] * maxHalf);
        fillRoundRect(D2D1::RectF(cx - 2.0f, cy - halfH, cx + 2.0f, cy + halfH), 2.0f, c);
    }
    if (pttOn) {
        brush_->SetColor(pal.textPrimary);
        for (int i = 1; i < 36; ++i) {
            const float px0 = x1 + (i - 1) * stepX;
            const float px1 = x1 + i * stepX;
            const float o0 = std::sin(elapsedSec * 9.0f + (i - 1) * 0.6f) * maxHalf * 0.4f;
            const float o1 = std::sin(elapsedSec * 9.0f + i * 0.6f) * maxHalf * 0.4f;
            rt_->DrawLine(D2D1::Point2F(px0, cy - o0), D2D1::Point2F(px1, cy - o1), brush_, 1.6f);
        }
    }
}

void DesktopApp::drawLinkCorridorChart(const D2D1_RECT_F& r) {
    const auto pal = makeBlendedDesktopPalette(themeMorphT_);
    fillRoundRect(r, 20.0f, pal.card);
    strokeRoundRect(r, 20.0f, pal.border, 1.0f);
    drawText(L"Link Stability Oscilloscope", D2D1::RectF(r.left + 16.0f, r.top + 10.0f, r.left + 230.0f, r.top + 28.0f), fmtSection_, pal.textPrimary);

    const auto prof = server_.getProfilerSnapshot();
    const bool optimal = (prof.p95RttMs <= 12.0f && prof.jitterMs <= 4.0f);
    D2D1_RECT_F stRect = D2D1::RectF(r.right - 92.0f, r.top + 8.0f, r.right - 14.0f, r.top + 28.0f);
    fillRoundRect(stRect, 10.0f, optimal ? pal.accentTint : pal.cardSub);
    drawText(optimal ? L"Optimal" : L"Elevated", stRect, fmtSmallCenter_, optimal ? pal.accent : pal.textPrimary);

    const float x1 = r.left + 16.0f, x2 = r.right - 16.0f;
    const float y1 = r.top + 36.0f, y2 = r.bottom - 26.0f;
    const float h = std::max(24.0f, y2 - y1);

    if (chartRttCount_ >= 2) {
        const int start = (chartRttCount_ < 90) ? 0 : chartRttHead_;
        float sum = 0.0f, peak = 10.0f;
        for (int i = 0; i < chartRttCount_; ++i) {
            const float v = chartRtt_[static_cast<std::size_t>((start + i) % 90)];
            sum += v;
            if (v > peak) peak = v;
        }
        const float avg = sum / static_cast<float>(chartRttCount_);
        const float bandLow = std::max(0.0f, avg - prof.jitterMs);
        const float bandHigh = std::max(avg + prof.jitterMs, prof.p95RttMs);
        const float yScale = std::max(10.0f, std::max(peak * 1.15f, bandHigh * 1.25f));
        auto toY = [&](float ms) { return y2 - std::clamp(ms / yScale, 0.0f, 1.0f) * h; };

        D2D1_COLOR_F corrCol = pal.accent; corrCol.a = 0.10f;
        fillRoundRect(D2D1::RectF(x1, toY(bandHigh), x2, toY(bandLow)), 4.0f, corrCol);

        const float stepX = (x2 - x1) / static_cast<float>(chartRttCount_ - 1);
        D2D1_COLOR_F lineCol = pal.textPrimary; lineCol.a = 0.72f;
        for (int i = 1; i < chartRttCount_; ++i) {
            const float v0 = chartRtt_[static_cast<std::size_t>((start + i - 1) % 90)];
            const float v1 = chartRtt_[static_cast<std::size_t>((start + i) % 90)];
            brush_->SetColor(lineCol);
            rt_->DrawLine(D2D1::Point2F(x1 + (i - 1) * stepX, toY(v0)),
                          D2D1::Point2F(x1 + i * stepX, toY(v1)), brush_, 1.5f);
            if (prof.p95RttMs > 0.1f && v1 > prof.p95RttMs) {
                brush_->SetColor(pal.accent);
                rt_->FillEllipse(D2D1::Ellipse(D2D1::Point2F(x1 + i * stepX, toY(v1)), 3.0f, 3.0f), brush_);
            }
        }
    }

    wchar_t foot[96] = {};
    std::swprintf(foot, 96, L"RTT %.1f ms   •   Jitter %.1f ms   •   P95 %.1f ms",
                  prof.liveRttMs, prof.jitterMs, prof.p95RttMs);
    drawTabularText(foot, D2D1::RectF(x1, r.bottom - 20.0f, x2, r.bottom - 4.0f), fmtSmall_, pal.textMuted);
}

void DesktopApp::drawAuthorityRosterPanel(const D2D1_RECT_F& r, const std::array<SlotSnapshot, kMaxPlayerSlots>& slots) {
    const auto pal = makeBlendedDesktopPalette(themeMorphT_);
    fillRoundRect(r, 20.0f, pal.card);
    strokeRoundRect(r, 20.0f, pal.border, 1.0f);

    const uint8_t authId = server_.authorityManager().authorityDeviceId();
    const bool pcIsAuth  = (authId == 0);
    const auto gameSnap  = server_.authorityManager().getActiveMiniGame();

    const std::wstring authName = utf8ToWide(server_.authorityManager().deviceDisplayName(authId));
    drawText(L"REFERENCE AUTHORITY:  " + authName + (pcIsAuth ? L"  (This PC)" : L"  (Phone)"),
             D2D1::RectF(r.left + 16.0f, r.top + 10.0f, r.right - 260.0f, r.top + 30.0f),
             fmtSection_, pcIsAuth ? pal.accent : pal.textPrimary);

    // Mini-game challenge buttons (both Reference & peers can request; Reference approval ALWAYS required!)
    if (!gameSnap.consentPending && !gameSnap.active) {
        D2D1_RECT_F diceBtn = D2D1::RectF(r.right - 248.0f, r.top + 8.0f, r.right - 152.0f, r.top + 34.0f);
        fillRoundRect(diceBtn, 12.0f, isHovered(diceBtn) ? pal.cardHover : pal.cardSub);
        strokeRoundRect(diceBtn, 12.0f, isHovered(diceBtn) ? pal.accent : pal.borderBright, 1.0f);
        drawText(L"Roll Dice", diceBtn, fmtSmallCenter_, pal.textPrimary);
        addHit(diceBtn, HitAction::StartDiceGame);

        D2D1_RECT_F rpsBtn = D2D1::RectF(r.right - 144.0f, r.top + 8.0f, r.right - 14.0f, r.top + 34.0f);
        fillRoundRect(rpsBtn, 12.0f, isHovered(rpsBtn) ? pal.accentGlow : pal.accent);
        drawText(L"Rock · Paper · Scissors", rpsBtn, fmtSmallCenter_, pal.onAccent);
        addHit(rpsBtn, HitAction::StartRpsGame);
    }

    // Inline Consent Banner (AWAITING_CONSENT — mandatory explicit Reference / peer approval before any roll!)
    float rowY = r.top + 40.0f;
    if (gameSnap.consentPending) {
        const uint64_t nowMs = nowMonotonicMs();
        const uint64_t secLeft = (gameSnap.deadlineMs > nowMs) ? ((gameSnap.deadlineMs - nowMs + 999ULL) / 1000ULL) : 0ULL;
        const bool pcAccepted = ((gameSnap.consentAcceptedMask & 1u) != 0);
        const bool pcInvited  = ((gameSnap.targetMask & 1u) != 0);
        const std::wstring gName = (gameSnap.gameType == kAuthGameDice) ? L"Dice Roll" : L"Rock-Paper-Scissors";
        const std::wstring reqW  = utf8ToWide(gameSnap.requesterName.empty() ? "Peer" : gameSnap.requesterName);

        D2D1_RECT_F cBox = D2D1::RectF(r.left + 14.0f, rowY, r.right - 14.0f, rowY + 36.0f);
        fillRoundRect(cBox, 12.0f, pal.accentTint);
        strokeRoundRect(cBox, 12.0f, pal.accent, 1.2f);

        if (pcInvited && !pcAccepted) {
            const std::wstring prompt = reqW + L" wants to play " + gName + L" for Reference (" + std::to_wstring(secLeft) + L"s)";
            drawText(prompt, D2D1::RectF(cBox.left + 12.0f, cBox.top + 8.0f, cBox.right - 178.0f, cBox.bottom - 6.0f),
                     fmtSmall_, pal.textPrimary);

            D2D1_RECT_F accBtn = D2D1::RectF(cBox.right - 170.0f, cBox.top + 5.0f, cBox.right - 92.0f, cBox.bottom - 5.0f);
            fillRoundRect(accBtn, 12.0f, isHovered(accBtn) ? pal.accentGlow : pal.accent);
            drawText(L"Accept", accBtn, fmtSmallCenter_, pal.onAccent);
            addHit(accBtn, HitAction::AcceptMiniGame, gameSnap.roundId);

            D2D1_RECT_F decBtn = D2D1::RectF(cBox.right - 84.0f, cBox.top + 5.0f, cBox.right - 10.0f, cBox.bottom - 5.0f);
            fillRoundRect(decBtn, 12.0f, isHovered(decBtn) ? pal.cardHover : pal.cardSub);
            strokeRoundRect(decBtn, 12.0f, pal.borderBright, 1.0f);
            drawText(L"Decline", decBtn, fmtSmallCenter_, pal.textPrimary);
            addHit(decBtn, HitAction::DeclineMiniGame, gameSnap.roundId);
        } else {
            const std::wstring waitMsg = L"Awaiting consent for " + gName + L" (" + std::to_wstring(secLeft) + L"s)...";
            drawText(waitMsg, D2D1::RectF(cBox.left + 12.0f, cBox.top + 8.0f, cBox.right - 96.0f, cBox.bottom - 6.0f),
                     fmtSmall_, pal.textPrimary);
            D2D1_RECT_F canBtn = D2D1::RectF(cBox.right - 86.0f, cBox.top + 5.0f, cBox.right - 10.0f, cBox.bottom - 5.0f);
            fillRoundRect(canBtn, 12.0f, pal.cardSub);
            strokeRoundRect(canBtn, 12.0f, pal.borderBright, 1.0f);
            drawText(L"Cancel", canBtn, fmtSmallCenter_, pal.textPrimary);
            addHit(canBtn, HitAction::DeclineMiniGame, gameSnap.roundId);
        }
        rowY += 42.0f;
    } else if (gameSnap.active && gameSnap.gameType == kAuthGameRps) {
        drawText(L"Pick your hand:", D2D1::RectF(r.left + 16.0f, rowY + 4.0f, r.left + 130.0f, rowY + 26.0f), fmtSmall_, pal.accent);
        static const wchar_t* kMoves[3] = {L"Rock", L"Paper", L"Scissors"};
        for (int m = 0; m < 3; ++m) {
            D2D1_RECT_F mb = D2D1::RectF(r.left + 136.0f + m * 86.0f, rowY, r.left + 214.0f + m * 86.0f, rowY + 26.0f);
            fillRoundRect(mb, 13.0f, isHovered(mb) ? pal.accent : pal.accentTint);
            strokeRoundRect(mb, 13.0f, pal.accent, 1.0f);
            drawText(kMoves[m], mb, fmtSmallCenter_, isHovered(mb) ? pal.onAccent : pal.accent);
            addHit(mb, HitAction::SubmitPcRpsMove, m + 1);
        }
        rowY += 34.0f;
    } else if (!gameSnap.statusLabel.empty()) {
        drawText(utf8ToWide(gameSnap.statusLabel),
                 D2D1::RectF(r.left + 16.0f, rowY, r.right - 16.0f, rowY + 20.0f), fmtSmall_, pal.textMuted);
        rowY += 24.0f;
    }

    // Peer rows (Transfer & Drop buttons strictly visible ONLY when PC holds Reference Authority!)
    for (int i = 0; i < static_cast<int>(kMaxPlayerSlots); ++i) {
        const auto& s = slots[static_cast<std::size_t>(i)];
        if (!s.occupied || rowY + 28.0f > r.bottom - 6.0f) continue;
        const bool isSlotAuth = (authId == s.slotNumber);
        const std::wstring name = L"P" + std::to_wstring(s.slotNumber) + L"  •  " + utf8ToWide(s.endpointLabel) +
                                  (isSlotAuth ? L"  [Reference]" : L"");
        drawText(name, D2D1::RectF(r.left + 16.0f, rowY + 4.0f, r.right - 170.0f, rowY + 24.0f),
                 fmtSmall_, isSlotAuth ? pal.accent : pal.textPrimary);

        if (pcIsAuth) {
            D2D1_RECT_F trBtn = D2D1::RectF(r.right - 160.0f, rowY, r.right - 84.0f, rowY + 24.0f);
            fillRoundRect(trBtn, 12.0f, pal.accentTint);
            strokeRoundRect(trBtn, 12.0f, pal.accent, 1.0f);
            drawText(L"Transfer", trBtn, fmtSmallCenter_, pal.accent);
            addHit(trBtn, HitAction::TransferAuthority, s.slotNumber);

            D2D1_RECT_F drBtn = D2D1::RectF(r.right - 76.0f, rowY, r.right - 14.0f, rowY + 24.0f);
            fillRoundRect(drBtn, 12.0f, isHovered(drBtn) ? pal.cardHover : pal.cardSub);
            strokeRoundRect(drBtn, 12.0f, pal.borderBright, 1.0f);
            drawText(L"Drop", drBtn, fmtSmallCenter_, pal.textPrimary);
            addHit(drBtn, HitAction::DisconnectPeer, s.slotNumber);
        }
        rowY += 30.0f;
    }
}

void DesktopApp::drawBatteryWidget(float x, float y, float w, float h,
                                   uint8_t batteryPct, bool charging,
                                   BatteryAnimState& anim, float dtSec, float elapsedSec) {
    const auto pal = makeDesktopPalette(lightTheme_);
    const bool known = (batteryPct <= 100);
    const float target = known ? static_cast<float>(batteryPct) : 0.0f;

    if (!anim.initialized) {
        anim.displayPct  = target;
        anim.initialized = true;
    } else {
        const float alpha = std::min(1.0f, dtSec * 8.0f);
        anim.displayPct += (target - anim.displayPct) * alpha;
    }

    const float capW   = 4.0f;
    const float bodyW  = w - capW - 2.0f;
    const float bodyH  = 18.0f;
    const float bodyY  = y;

    D2D1_RECT_F bodyRect = D2D1::RectF(x, bodyY, x + bodyW, bodyY + bodyH);
    D2D1_RECT_F capRect  = D2D1::RectF(bodyRect.right + 1.5f, bodyY + 5.0f,
                                       bodyRect.right + 1.5f + capW, bodyY + bodyH - 5.0f);

    float pulseAlpha = 1.0f;
    if (known && !charging && batteryPct <= 15) {
        const float wave = 0.5f + 0.5f * std::sin(elapsedSec * 2.0f * 3.14159265f * 0.6f);
        pulseAlpha = 0.55f + 0.45f * wave;
    }

    D2D1_COLOR_F fillCol = !known            ? pal.border
                         : (batteryPct <= 15) ? pal.alertCrimson
                         : (batteryPct <= 25) ? pal.alertAmber
                                              : pal.accent;
    fillCol.a = pulseAlpha;

    fillRoundRect(bodyRect, 4.0f, pal.cardSub);
    strokeRoundRect(bodyRect, 4.0f, known ? pal.borderBright : pal.border, 1.2f);
    fillRoundRect(capRect, 1.5f, known ? pal.borderBright : pal.border);

    const float innerPad = 2.5f;
    const float maxFillW = (bodyW - innerPad * 2.0f);
    const float curFillW = known ? std::max(2.0f, maxFillW * (anim.displayPct / 100.0f)) : 0.0f;
    if (curFillW > 0.5f) {
        D2D1_RECT_F fillRect = D2D1::RectF(
            bodyRect.left + innerPad, bodyRect.top + innerPad,
            bodyRect.left + innerPad + curFillW, bodyRect.bottom - innerPad);
        fillRoundRect(fillRect, 2.2f, fillCol);

        if (charging && curFillW > 8.0f) {
            rt_->PushAxisAlignedClip(fillRect, D2D1_ANTIALIAS_MODE_PER_PRIMITIVE);
            const float cycle = std::fmod(elapsedSec * 0.42f, 1.0f);
            const float sheenCenter = fillRect.left - 18.0f + cycle * (curFillW + 36.0f);
            const float sheenHalfW  = 16.0f;

            D2D1_GRADIENT_STOP stops[3] = {
                {0.0f, D2D1::ColorF(1.0f, 1.0f, 1.0f, 0.00f)},
                {0.5f, D2D1::ColorF(1.0f, 1.0f, 1.0f, 0.30f)},
                {1.0f, D2D1::ColorF(1.0f, 1.0f, 1.0f, 0.00f)}
            };
            ID2D1GradientStopCollection* stopCol = nullptr;
            if (SUCCEEDED(rt_->CreateGradientStopCollection(stops, 3, &stopCol)) && stopCol) {
                ID2D1LinearGradientBrush* sheenBrush = nullptr;
                if (SUCCEEDED(rt_->CreateLinearGradientBrush(
                        D2D1::LinearGradientBrushProperties(
                            D2D1::Point2F(sheenCenter - sheenHalfW, fillRect.top),
                            D2D1::Point2F(sheenCenter + sheenHalfW, fillRect.top)),
                        stopCol, &sheenBrush)) && sheenBrush) {
                    rt_->FillRectangle(fillRect, sheenBrush);
                    sheenBrush->Release();
                }
                stopCol->Release();
            }
            rt_->PopAxisAlignedClip();
        }
    }

    std::wstring label = !known
        ? L"--%"
        : (charging ? (L"\x26A1 " + std::to_wstring(batteryPct) + L"%")
                    : (std::to_wstring(batteryPct) + L"%"));
    D2D1_COLOR_F txtCol = (!known) ? pal.textMuted : (batteryPct <= 15 && !charging ? fillCol : pal.textPrimary);
    drawTabularText(label, D2D1::RectF(x - 4.0f, bodyRect.bottom + 2.0f, x + w + 4.0f, y + h),
                    fmtSmallCenter_, txtCol);
}

void DesktopApp::onMouseMove(float dipX, float dipY) {
    mouseDipX_ = dipX;
    mouseDipY_ = dipY;
    bool overClickable = false;
    for (const auto& hz : hitZones_) {
        if (isHovered(hz.rect)) {
            overClickable = true;
            break;
        }
    }
    SetCursor(LoadCursorW(nullptr, overClickable ? IDC_HAND : IDC_ARROW));
}

void DesktopApp::onLeftClick(float dipX, float dipY) {
    mouseDipX_ = dipX;
    mouseDipY_ = dipY;

    for (auto it = hitZones_.rbegin(); it != hitZones_.rend(); ++it) {
        const auto& hz = *it;
        if (!isHovered(hz.rect)) continue;
        switch (hz.action) {
            case HitAction::ConnectUsb:
                triggerUsbConnectAsync(false);
                break;
            case HitAction::ToggleAutoUsb:
                autoDetectUsb_ = !autoDetectUsb_;
                break;
            case HitAction::CopyIp:
                if (copyUtf8ToClipboard(hwnd_, cachedDisplayEndpoint_)) {
                    copiedToastUntilMs_ = nowMonotonicMs() + 1800;
                }
                break;
            case HitAction::AllowFirewall:
                if (launchElevatedFirewallAllow(hwnd_, server_.port())) {
                    server_.appendLog("Firewall rule elevation triggered...");
                    // Re-check rule cleanly after netsh finishes
                    std::thread([this]() {
                        Sleep(1600);
                        refreshHealthChecksAsync();
                    }).detach();
                }
                break;
            case HitAction::InstallVigem:
                ShellExecuteW(hwnd_, L"open", L"https://github.com/nefarius/ViGEmBus/releases",
                              nullptr, nullptr, SW_SHOWNORMAL);
                break;
            case HitAction::RefreshNetwork:
                server_.requestNetworkRebind("Manual refresh");
                refreshHealthChecksAsync();
                break;
            case HitAction::RunAsAdmin:
                requestElevationAsync(ElevationTrigger::Manual);
                break;
            case HitAction::ToggleAutoElevate:
                elevationCtrl_.autoElevateOnType = !elevationCtrl_.autoElevateOnType;
                if (elevationCtrl_.autoElevateOnType) {
                    elevationCtrl_.declinedThisSession = false;
                }
                server_.appendLog(elevationCtrl_.autoElevateOnType
                                      ? "Auto-Elevate on Typing enabled."
                                      : "Auto-Elevate on Typing disabled.");
                break;
            case HitAction::ToggleAutoClipboard:
                autoSyncClipboard_ = !autoSyncClipboard_;
                server_.appendLog(autoSyncClipboard_
                                      ? "Auto-Sync Clipboard (PC <-> Phone) enabled."
                                      : "Auto-Sync Clipboard paused.");
                break;
            case HitAction::ToggleAutoProfile: {
                const bool nextState = !server_.windowWatcher().isEnabled();
                server_.windowWatcher().setEnabled(nextState);
                server_.appendLog(nextState
                                      ? "Auto-Profile Switching enabled."
                                      : "Auto-Profile Switching paused.");
                break;
            }
            case HitAction::OpenRulesMacros:
                showRulesAndMacrosDialog(hwnd_, hInstance_, server_.windowWatcher(), server_.macroExecutor());
                break;
            case HitAction::ToggleDsuServer:
                server_.requestDsuToggle(!server_.isDsuRunning());
                break;
            case HitAction::ToggleStartup:
                if (StartupRegistry::setEnabled(!startupEnabled_)) {
                    startupEnabled_ = StartupRegistry::isEnabled();
                    server_.appendLog(startupEnabled_
                                          ? "Start with Windows enabled (Minimized to Tray)."
                                          : "Start with Windows disabled.");
                }
                break;
            case HitAction::ToggleTheme:
                lightTheme_ = !lightTheme_;
                ThemeRegistry::saveLightTheme(lightTheme_);
                applyWindowTitleBarTheme();
                osdOverlay_.setLightTheme(lightTheme_);
                break;
            case HitAction::DismissAlert:
                activeAlert_.severity = AlertSeverity::None;
                activeAlert_.animAlpha = 0.0f;
                break;
            case HitAction::ApprovePairing:
                if (server_.resolvePendingPairing(true)) {
                    triggerDesktopAlert("pair_ok", AlertSeverity::Info,
                                        L"Device paired & saved to trusted_devices.json", nowMonotonicMs(), 1000, 3500);
                }
                break;
            case HitAction::DenyPairing:
                if (server_.resolvePendingPairing(false)) {
                    triggerDesktopAlert("pair_deny", AlertSeverity::Warning,
                                        L"Pairing request denied", nowMonotonicMs(), 1000, 3500);
                }
                break;
            case HitAction::ToggleLanAuth: {
                const bool next = !server_.packetAuth().requireAuthOnLan();
                server_.packetAuth().setRequireAuthOnLan(next);
                server_.appendLog(next ? "LAN Device Pairing & SipHash-2-4 Auth enabled."
                                       : "LAN Device Auth disabled (open mode).");
                break;
            }
            case HitAction::OpenV25Tools: {
                DesktopUiPrefHooks hooks;
                hooks.buildBackupBundle = [this]() -> DesktopBackupBundle {
                    DesktopBackupBundle b;
                    b.autoProfileEnabled = server_.windowWatcher().isEnabled();
                    b.autoProfileRules   = server_.windowWatcher().getRules();
                    b.macroAllowlist     = server_.macroExecutor().getAllowlist();
                    b.streamDeck         = desktopDeck_;
                    b.racingTelemetry    = server_.racingTelemetry().getConfig();
                    b.lightTheme         = lightTheme_;
                    b.autoSyncClipboard  = autoSyncClipboard_;
                    b.autoDetectUsb      = autoDetectUsb_;
                    b.requireLanAuth     = server_.packetAuth().requireAuthOnLan();
                    return b;
                };
                hooks.applyBackupBundle = [this](const DesktopBackupBundle& b) {
                    server_.windowWatcher().setEnabled(b.autoProfileEnabled);
                    server_.windowWatcher().setRules(b.autoProfileRules, true);
                    server_.macroExecutor().setAllowlist(b.macroAllowlist, true);
                    desktopDeck_ = b.streamDeck;
                    ConfigBackupManager::saveDesktopDeck(desktopDeck_);
                    server_.racingTelemetry().setConfig(b.racingTelemetry);
                    lightTheme_ = b.lightTheme;
                    ThemeRegistry::saveLightTheme(lightTheme_);
                    applyWindowTitleBarTheme();
                    osdOverlay_.setLightTheme(lightTheme_);
                    autoSyncClipboard_ = b.autoSyncClipboard;
                    autoDetectUsb_     = b.autoDetectUsb;
                    server_.packetAuth().setRequireAuthOnLan(b.requireLanAuth);
                    const std::string deckJson = ConfigBackupManager::serializeStreamDeckSyncJson(desktopDeck_);
                    server_.sendConfigSyncToClients(deckJson, kConfigSyncFlagPcToPhone | kConfigSyncFlagStreamDeck);
                };
                hooks.getDeckConfig = [this]() -> DesktopDeckConfig { return desktopDeck_; };
                hooks.saveAndSyncDeck = [this](const DesktopDeckConfig& d) {
                    desktopDeck_ = d;
                    ConfigBackupManager::saveDesktopDeck(desktopDeck_);
                };
                showV25ToolsDialog(hwnd_, hInstance_, server_, hooks);
                break;
            }
            case HitAction::OpenAudioBroadcast:
                showAudioBroadcastDialog(hwnd_, hInstance_, server_, lightTheme_);
                break;
            case HitAction::OpenWindowMirror:
                showWindowMirrorDialog(hwnd_, hInstance_, server_, lightTheme_);
                break;
            case HitAction::CancelSleepTimer:
                server_.systemStateMonitor().cancelSleepTimerFromDesktop();
                triggerDesktopAlert("sleep_cancel", AlertSeverity::Info,
                                    L"Remote sleep timer cancelled", nowMonotonicMs(), 1000, 3500);
                break;
            case HitAction::SelectNavTab:
                activeNavTab_ = std::clamp(hz.param, 0, 3);
                break;
            case HitAction::SelectStandMetric:
                standChartMetric_ = std::clamp(hz.param, 0, 2);
                break;
            case HitAction::TransferAuthority:
                server_.requestAuthorityTransferFromPc(static_cast<uint8_t>(hz.param));
                break;
            case HitAction::DisconnectPeer:
                server_.requestDisconnectPeerFromPc(static_cast<uint8_t>(hz.param));
                break;
            case HitAction::StartDiceGame:
                if (!server_.requestStartMiniGameFromPc(kAuthGameDice, 0)) {
                    triggerDesktopAlert("game_need2", AlertSeverity::Warning,
                                        L"Connect at least 1 phone to request Dice for Reference", nowMonotonicMs(), 1000, 3500);
                }
                break;
            case HitAction::StartRpsGame:
                if (!server_.requestStartMiniGameFromPc(kAuthGameRps, 0)) {
                    triggerDesktopAlert("game_need2", AlertSeverity::Warning,
                                        L"Connect at least 1 phone to request Rock-Paper-Scissors", nowMonotonicMs(), 1000, 3500);
                }
                break;
            case HitAction::AcceptMiniGame:
                server_.requestAcceptMiniGameFromPc(static_cast<uint16_t>(hz.param));
                break;
            case HitAction::DeclineMiniGame:
                server_.requestDeclineMiniGameFromPc(static_cast<uint16_t>(hz.param));
                break;
            case HitAction::SubmitPcRpsMove:
                server_.requestSubmitPcRpsMove(static_cast<uint8_t>(hz.param));
                break;
            case HitAction::RefreshAudioApps:
                cachedAudioApps_ = server_.audioBroadcast().enumerateActiveAudioApps();
                lastAudioAppsRefreshMs_ = nowMonotonicMs();
                server_.audioBroadcast().broadcastAudioAppsSnapshotToAll();
                triggerDesktopAlert("audio_apps_ref", AlertSeverity::Info,
                                    L"Refreshed active Windows audio apps (" +
                                        std::to_wstring(cachedAudioApps_.size()) + L")",
                                    nowMonotonicMs(), 500, 2500);
                break;
            case HitAction::CycleAudioCaptureApp: {
                cachedAudioApps_ = server_.audioBroadcast().enumerateActiveAudioApps();
                lastAudioAppsRefreshMs_ = nowMonotonicMs();
                if (!cachedAudioApps_.empty()) {
                    const uint32_t curPid = server_.audioBroadcast().getSnapshot().selectedCapturePid;
                    std::size_t nextIdx = 0;
                    for (std::size_t i = 0; i < cachedAudioApps_.size(); ++i) {
                        if (cachedAudioApps_[i].pid == curPid) {
                            nextIdx = (i + 1) % cachedAudioApps_.size();
                            break;
                        }
                    }
                    const auto& pick = cachedAudioApps_[nextIdx];
                    server_.audioBroadcast().selectCaptureProcess(pick.pid, pick.appName);
                    triggerDesktopAlert("audio_cap_pick", AlertSeverity::Info,
                                        L"Audio Capture: " + utf8ToWide(pick.appName),
                                        nowMonotonicMs(), 500, 2800);
                }
                break;
            }
            case HitAction::SelectInterface:
                selectedEndpointIdx_ = hz.param;
                cachedQrPayload_.clear();
                rebuildQrIfNeeded();
                break;
            case HitAction::SwitchSlotMode: {
                const auto slots = server_.getSlotSnapshots();
                if (hz.param >= 0 && hz.param < static_cast<int>(kMaxPlayerSlots)) {
                    const auto cur = slots[static_cast<std::size_t>(hz.param)].mode;
                    const auto next = (cur == EmulationMode::Xbox360)
                                          ? EmulationMode::DualShock4
                                          : EmulationMode::Xbox360;
                    server_.requestSlotModeSwitch(static_cast<uint8_t>(hz.param), next);
                }
                break;
            }
            case HitAction::QuitApp:
                requestCleanExit();
                return;
            default:
                break;
        }
        InvalidateRect(hwnd_, nullptr, FALSE);
        return;
    }
}

LRESULT CALLBACK DesktopApp::staticWndProc(HWND hwnd, UINT msg, WPARAM wParam, LPARAM lParam) {
    DesktopApp* app = nullptr;
    if (msg == WM_NCCREATE) {
        auto* cs = reinterpret_cast<CREATESTRUCTW*>(lParam);
        app = static_cast<DesktopApp*>(cs->lpCreateParams);
        SetWindowLongPtrW(hwnd, GWLP_USERDATA, reinterpret_cast<LONG_PTR>(app));
        app->hwnd_ = hwnd;
    } else {
        app = reinterpret_cast<DesktopApp*>(GetWindowLongPtrW(hwnd, GWLP_USERDATA));
    }
    if (app) return app->handleMessage(hwnd, msg, wParam, lParam);
    return DefWindowProcW(hwnd, msg, wParam, lParam);
}

LRESULT DesktopApp::handleMessage(HWND hwnd, UINT msg, WPARAM wParam, LPARAM lParam) {
    if (msg == wakeMsgId_ && wakeMsgId_ != 0) {
        restoreFromTray();
        return 0;
    }

    switch (msg) {
        case WM_CLOSE:
            // Clicking X minimizes cleanly to System Tray without disconnecting players!
            if (!exiting_) {
                hideToTray();
                return 0;
            }
            break;

        case WM_SIZE:
            if (wParam == SIZE_MINIMIZED) {
                hideToTray();
                return 0;
            }
            if (rt_) {
                D2D1_SIZE_U sz = D2D1::SizeU(
                    std::max<UINT32>(1, LOWORD(lParam)),
                    std::max<UINT32>(1, HIWORD(lParam)));
                rt_->Resize(sz);
            }
            return 0;

        case WM_GETMINMAXINFO: {
            auto* mmi = reinterpret_cast<MINMAXINFO*>(lParam);
            mmi->ptMinTrackSize.x = static_cast<LONG>(900.0f * dpiScale_);
            mmi->ptMinTrackSize.y = static_cast<LONG>(580.0f * dpiScale_);
            return 0;
        }

        case WM_DPICHANGED: {
            dpiScale_ = HIWORD(wParam) / 96.0f;
            if (rt_) rt_->SetDpi(96.0f * dpiScale_, 96.0f * dpiScale_);
            auto* suggested = reinterpret_cast<const RECT*>(lParam);
            SetWindowPos(hwnd, nullptr, suggested->left, suggested->top,
                         suggested->right - suggested->left, suggested->bottom - suggested->top,
                         SWP_NOZORDER | SWP_NOACTIVATE);
            return 0;
        }

        case WM_PAINT:
            onPaint();
            return 0;

        case WM_ERASEBKGND:
            return 1; // Direct2D paints full client area -> zero GDI flicker

        case WM_TIMER:
            if (wParam == kRenderTimerId && windowVisible_) {
                InvalidateRect(hwnd, nullptr, FALSE);
            } else if (wParam == kTrayTimerId) {
                updateTrayTooltip();
            } else if (wParam == kUsbPlugTimerId) {
                KillTimer(hwnd, kUsbPlugTimerId);
                if (autoDetectUsb_) triggerUsbConnectAsync(true);
            }
            return 0;

        case WM_MOUSEMOVE:
            onMouseMove(static_cast<short>(LOWORD(lParam)) / dpiScale_,
                        static_cast<short>(HIWORD(lParam)) / dpiScale_);
            return 0;

        case WM_LBUTTONDOWN:
            onLeftClick(static_cast<short>(LOWORD(lParam)) / dpiScale_,
                        static_cast<short>(HIWORD(lParam)) / dpiScale_);
            return 0;

        case WM_DEVICECHANGE:
            if (autoDetectUsb_ && wParam == DBT_DEVNODES_CHANGED) {
                // Debounce USB plug-in burst (700ms) then silently set up RNDIS / ADB reverse
                SetTimer(hwnd, kUsbPlugTimerId, 700, nullptr);
            }
            return 0;

        case kUiRefreshMsg:
            if (windowVisible_) InvalidateRect(hwnd, nullptr, FALSE);
            return 0;

        case WM_CLIPBOARDUPDATE: {
            if (autoSyncClipboard_ && !exiting_) {
                std::string utf8;
                if (readWindowsClipboardUtf8(hwnd, utf8) &&
                    !clipAntiEcho_.shouldSuppressLocalUpdate(utf8, nowMonotonicMs())) {
                    const int sentTo = server_.sendClipboardTextToClients(utf8, true);
                    if (sentTo > 0) {
                        server_.appendLog(sentTo == 1
                                              ? "Clipboard sent to P1 (" + std::to_string(utf8.size()) + " B)"
                                              : "Clipboard sent to " + std::to_string(sentTo) + " phones");
                        if (windowVisible_) InvalidateRect(hwnd, nullptr, FALSE);
                    }
                }
            }
            return 0;
        }

        case kClipboardRxMsg: {
            std::string incoming;
            {
                std::lock_guard<std::mutex> lk(rxClipMtx_);
                incoming = std::move(pendingRxClipUtf8_);
                pendingRxClipUtf8_.clear();
            }
            if (!incoming.empty()) {
                clipAntiEcho_.markInjectedFromRemote(incoming, nowMonotonicMs());
                if (writeWindowsClipboardUtf8(hwnd, incoming)) {
                    server_.appendLog("Clipboard synced from phone (" + std::to_string(incoming.size()) + " B)");
                }
                if (windowVisible_) InvalidateRect(hwnd, nullptr, FALSE);
            }
            return 0;
        }

        case kPairingPromptMsg: {
            const auto p = server_.packetAuth().pendingPairing();
            if (p.active) {
                if (!windowVisible_) {
                    showPairingTrayBalloon(p);
                    restoreFromTray();
                } else {
                    InvalidateRect(hwnd, nullptr, FALSE);
                }
            }
            return 0;
        }

        case kAudioAlertMsg: {
            std::vector<PendingAudioAlert> batch;
            {
                std::lock_guard<std::mutex> lk(audioAlertMtx_);
                batch.swap(pendingAudioAlerts_);
            }
            const uint64_t nowMs = nowMonotonicMs();
            for (const auto& a : batch) {
                AlertSeverity sev = (a.severity >= 3) ? AlertSeverity::Critical
                                  : (a.severity == 2) ? AlertSeverity::Warning
                                                      : AlertSeverity::Info;
                triggerDesktopAlert(a.key, sev, utf8ToWide(a.message), nowMs, 1000, 4500);
            }
            if (windowVisible_) InvalidateRect(hwnd, nullptr, FALSE);
            return 0;
        }

        case kElevateReqMsg:
            requestElevationAsync(static_cast<ElevationTrigger>(wParam));
            return 0;

        case kElevateDoneMsg:
            if (wParam != 0) {
                elevationCtrl_.onSucceeded();
                server_.appendLog("Elevated instance started — handing off cleanly...");
                requestCleanExit();
            } else {
                elevationCtrl_.onDeclined();
                server_.appendLog(lParam != 0
                                      ? "Admin elevation declined — typing works in standard apps."
                                      : "Admin elevation unavailable — typing works in standard apps.");
                if (windowVisible_) InvalidateRect(hwnd, nullptr, FALSE);
            }
            return 0;

        case kTrayCallbackMsg:
            if (lParam == WM_LBUTTONDBLCLK || lParam == WM_LBUTTONUP) {
                restoreFromTray();
            } else if (lParam == WM_RBUTTONUP || lParam == WM_CONTEXTMENU) {
                showTrayContextMenu();
            }
            return 0;

        case WM_COMMAND:
            switch (LOWORD(wParam)) {
                case kTrayMenuOpen:    restoreFromTray(); break;
                case kTrayMenuAudio:
                    restoreFromTray();
                    showAudioBroadcastDialog(hwnd_, hInstance_, server_, lightTheme_);
                    break;
                case kTrayMenuMirror:
                    restoreFromTray();
                    showWindowMirrorDialog(hwnd_, hInstance_, server_, lightTheme_);
                    break;
                case kTrayMenuUsb:     triggerUsbConnectAsync(false); break;
                case kTrayMenuRefresh: server_.requestNetworkRebind("Tray refresh"); break;
                case kTrayMenuAdmin:   requestElevationAsync(ElevationTrigger::Manual); break;
                case kTrayMenuExit:    requestCleanExit(); break;
            }
            return 0;

        case WM_DESTROY:
            PostQuitMessage(0);
            return 0;
    }
    return DefWindowProcW(hwnd, msg, wParam, lParam);
}

} // namespace apexpad
