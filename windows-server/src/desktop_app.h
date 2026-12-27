#pragma once

#include "clipboard_sync.h"
#include "desktop_helpers.h"
#include "network_server.h"
#include "qr_console.h"
#include "sfr_osd.h"

#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>
#include <d2d1.h>
#include <dwrite.h>
#include <shellapi.h>
#include <wincodec.h>

#include <array>
#include <atomic>
#include <chrono>
#include <cstdint>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

namespace apexpad {

struct DesktopLaunchOptions {
    ServerConfig serverCfg;
    bool         startMinimized = false;
};

// Native Win32 + Direct2D + DirectWrite Desktop Application with System Tray,
// Zero-Overhead Minimized Background Server, Vector QR Renderer, and
// Hardware-Grade Interpolated Phone Battery Micro-Animation.
class DesktopApp {
public:
    DesktopApp() = default;
    ~DesktopApp();

    DesktopApp(const DesktopApp&) = delete;
    DesktopApp& operator=(const DesktopApp&) = delete;

    int run(HINSTANCE hInstance, const DesktopLaunchOptions& opts);

private:
    enum class HitAction : uint8_t {
        None = 0,
        ConnectUsb,
        ToggleAutoUsb,
        CopyIp,
        AllowFirewall,
        InstallVigem,
        RefreshNetwork,
        RunAsAdmin,
        ToggleAutoElevate,
        ToggleAutoClipboard,
        ToggleAutoProfile,
        OpenRulesMacros,
        ToggleDsuServer,
        ToggleStartup,
        ToggleTheme,
        DismissAlert,
        ApprovePairing,
        DenyPairing,
        ToggleLanAuth,
        OpenV25Tools,
        OpenAudioBroadcast,
        OpenWindowMirror,
        CancelSleepTimer,
        SelectNavTab,
        SelectStandMetric,
        TransferAuthority,
        DisconnectPeer,
        StartDiceGame,
        StartRpsGame,
        AcceptMiniGame,
        DeclineMiniGame,
        SubmitPcRpsMove,
        CycleAudioCaptureApp,
        RefreshAudioApps,
        QuitApp,
        SelectInterface,
        SwitchSlotMode
    };

    enum class AlertSeverity : uint8_t {
        None = 0,
        Info,
        Warning,
        Critical
    };

    struct DesktopAlertState {
        AlertSeverity severity    = AlertSeverity::None;
        std::wstring  message;
        std::string   key;
        uint64_t      shownAtMs   = 0;
        uint64_t      expiresAtMs = 0;
        float         animAlpha   = 0.0f;
    };

    struct HitZone {
        D2D1_RECT_F rect = {};
        HitAction   action = HitAction::None;
        int         param  = 0;
    };

    struct BatteryAnimState {
        bool  initialized = false;
        float displayPct  = 0.0f;
    };

    bool initDirect2D();
    bool createDeviceResources();
    void discardDeviceResources();
    void loadEmbeddedIconBitmap();
    void buildProceduralMicroTextures();
    void applyWindowTitleBarTheme();
    void triggerDesktopAlert(const std::string& key, AlertSeverity sev, const std::wstring& msg,
                             uint64_t nowMs, uint64_t cooldownMs = 15000, uint64_t autoDismissMs = 4500);
    void evaluateLiveAlerts(const NetworkEnvironmentReport& env,
                            const std::array<SlotSnapshot, kMaxPlayerSlots>& slots,
                            bool uipiBlocked, uint64_t nowMs);
    void drawThemeMorphIcon(const D2D1_RECT_F& r, float morphT, bool hovered);
    void drawTopRightAlertPill(float w, float dtSec, uint64_t nowMs);
    void drawPendingPairingBanner(float pad, float topY, float w);
    void drawSleepTimerBanner(float pad, float topY, float w, const SleepTimerController::Status& st);
    void showPairingTrayBalloon(const PendingPairingInfo& info);
    void drawTabularText(const std::wstring& txt, const D2D1_RECT_F& r,
                         IDWriteTextFormat* fmt, const D2D1_COLOR_F& col);

    bool createMainWindow(bool startMinimized);
    void installTrayIcon();
    void removeTrayIcon();
    void updateTrayTooltip();
    void showTrayContextMenu();

    void hideToTray();
    void restoreFromTray();
    void requestCleanExit();

    void triggerUsbConnectAsync(bool quietIfNotFound);
    void requestElevationAsync(ElevationTrigger trigger);
    void refreshHealthChecksAsync();
    void rebuildQrIfNeeded();

    void onPaint();
    void renderDashboard(float w, float h, float dtSec, float elapsedSec);
    void drawBatteryWidget(float x, float y, float w, float h,
                           uint8_t batteryPct, bool charging,
                           BatteryAnimState& anim, float dtSec, float elapsedSec);
    void sampleDesktopCharts(uint64_t nowMs, float elapsedSec);
    void drawPlayTraceChart(const D2D1_RECT_F& r);
    void drawStandBezierChart(const D2D1_RECT_F& r);
    void drawAudioWaveChart(const D2D1_RECT_F& r, float elapsedSec);
    void drawLinkCorridorChart(const D2D1_RECT_F& r);
    void drawAuthorityRosterPanel(const D2D1_RECT_F& r, const std::array<SlotSnapshot, kMaxPlayerSlots>& slots);

    void onMouseMove(float dipX, float dipY);
    void onLeftClick(float dipX, float dipY);

    static LRESULT CALLBACK staticWndProc(HWND hwnd, UINT msg, WPARAM wParam, LPARAM lParam);
    LRESULT handleMessage(HWND hwnd, UINT msg, WPARAM wParam, LPARAM lParam);

    // Helpers
    void fillRoundRect(const D2D1_RECT_F& r, float radius, const D2D1_COLOR_F& col);
    void strokeRoundRect(const D2D1_RECT_F& r, float radius, const D2D1_COLOR_F& col, float strokeW = 1.0f);
    void drawText(const std::wstring& txt, const D2D1_RECT_F& r, IDWriteTextFormat* fmt,
                  const D2D1_COLOR_F& col);
    void addHit(const D2D1_RECT_F& r, HitAction action, int param = 0);
    bool isHovered(const D2D1_RECT_F& r) const noexcept;

    HINSTANCE            hInstance_      = nullptr;
    HWND                 hwnd_           = nullptr;
    HICON                appIcon_        = nullptr;
    HICON                appIconSmall_   = nullptr;
    NOTIFYICONDATAW      trayData_       = {};
    bool                 trayAdded_      = false;
    bool                 windowVisible_  = false;
    bool                 exiting_        = false;
    float                dpiScale_       = 1.0f;
    UINT                 wakeMsgId_      = 0;

    // Direct2D / DirectWrite / WIC resources
    ID2D1Factory*          d2dFactory_   = nullptr;
    IDWriteFactory*        dwFactory_    = nullptr;
    IWICImagingFactory*    wicFactory_   = nullptr;
    ID2D1HwndRenderTarget* rt_             = nullptr;
    ID2D1SolidColorBrush*  brush_          = nullptr;
    ID2D1Bitmap*           iconBitmap_     = nullptr;
    ID2D1Bitmap*           darkGrainBmp_   = nullptr;
    ID2D1Bitmap*           lightGrainBmp_  = nullptr;
    ID2D1BitmapBrush*      darkGrainBrush_ = nullptr;
    ID2D1BitmapBrush*      lightGrainBrush_= nullptr;
    IDWriteTypography*     tabularTypo_    = nullptr;

    IDWriteTextFormat*     fmtTitle_     = nullptr;
    IDWriteTextFormat*     fmtSection_   = nullptr;
    IDWriteTextFormat*     fmtBody_      = nullptr;
    IDWriteTextFormat*     fmtBodyBold_  = nullptr;
    IDWriteTextFormat*     fmtSmall_     = nullptr;
    IDWriteTextFormat*     fmtSmallCenter_ = nullptr;
    IDWriteTextFormat*     fmtMono_      = nullptr;
    IDWriteTextFormat*     fmtLargeNum_  = nullptr;

    // Background Server & Click-Through Native OSD
    DesktopLaunchOptions opts_ = {};
    NetworkServer        server_;
    SfrOsdOverlay        osdOverlay_;
    std::atomic<bool>    serverRunning_{false};
    std::thread          serverThread_;

    // UI State
    bool                 startupEnabled_    = false;
    bool                 lightTheme_        = false;
    float                themeMorphT_       = 0.0f; // 0.0 = Moon (Dark/Bright Red), 1.0 = Sun (Light/Turquoise), 240ms morph
    int                  activeNavTab_      = 0;    // 0=Play, 1=Stand, 2=Audio, 3=Settings
    int                  standChartMetric_  = 1;    // 0=FPS, 1=GPU C (default!), 2=CPU %
    uint64_t             lastChartSampleMs_ = 0;
    std::array<float, 60> chartPlayPri_     = {};
    std::array<float, 60> chartPlaySec_     = {};
    int                   chartPlayHead_    = 0;
    int                   chartPlayCount_   = 0;
    std::array<float, 48> chartStandFps_    = {};
    std::array<float, 48> chartStandGpu_    = {};
    std::array<float, 48> chartStandCpu_    = {};
    int                   chartStandHead_   = 0;
    int                   chartStandCount_  = 0;
    std::array<float, 36> chartAudioBars_   = {};
    float                 chartAudioPhase_  = 0.0f;
    std::array<float, 90> chartRtt_         = {};
    int                   chartRttHead_     = 0;
    int                   chartRttCount_    = 0;
    DesktopAlertState    activeAlert_       = {};
    uint64_t             lastUipiAlertMs_   = 0;
    uint64_t             lastVpnAlertMs_    = 0;
    uint64_t             lastBattAlertMs_   = 0;
    uint64_t             lastThermalAlertMs_= 0;
    uint64_t             lastUntrustedCount_= 0;
    uint64_t             lastUntrustedAlertMs_ = 0;
    DesktopDeckConfig    desktopDeck_       = {};
    bool                 autoDetectUsb_     = true;
    bool                 autoSyncClipboard_ = true;
    bool                 clipListenerAdded_ = false;
    ClipboardAntiEcho    clipAntiEcho_      = {};
    std::mutex           rxClipMtx_;
    std::string          pendingRxClipUtf8_;
    struct PendingAudioAlert {
        std::string key;
        int         severity = 1;
        std::string message;
    };
    std::mutex           audioAlertMtx_;
    std::vector<PendingAudioAlert> pendingAudioAlerts_;
    ElevationController  elevationCtrl_     = {};
    std::atomic<bool>    vigemInstalled_{false};
    std::atomic<bool>    firewallAllowed_{false};
    std::atomic<bool>    usbBusy_{false};
    mutable std::mutex   usbStatusMtx_;
    std::string          usbStatusText_    = "Plug USB Tethering or click Connect via USB";
    uint64_t             copiedToastUntilMs_ = 0;
    std::vector<AudioAppSessionInfo> cachedAudioApps_;
    uint64_t             lastAudioAppsRefreshMs_ = 0;

    int                  selectedEndpointIdx_ = 0;
    uint32_t             lastNetworkGen_      = 0xFFFFFFFFu;
    std::string          cachedDisplayEndpoint_;
    std::string          cachedQrPayload_;
    QrMatrix             cachedQr_;

    float                mouseDipX_ = -1000.0f;
    float                mouseDipY_ = -1000.0f;
    std::vector<HitZone> hitZones_;

    std::array<BatteryAnimState, kMaxPlayerSlots> batteryAnims_ = {};
    std::chrono::steady_clock::time_point startTime_ = std::chrono::steady_clock::now();
    std::chrono::steady_clock::time_point lastFrameTime_ = std::chrono::steady_clock::now();

    static constexpr UINT_PTR kRenderTimerId   = 1;
    static constexpr UINT_PTR kTrayTimerId     = 2;
    static constexpr UINT_PTR kUsbPlugTimerId  = 3;
    static constexpr UINT     kTrayCallbackMsg = WM_APP + 101;
    static constexpr UINT     kUiRefreshMsg    = WM_APP + 200;
    static constexpr UINT     kElevateReqMsg   = WM_APP + 201;
    static constexpr UINT     kElevateDoneMsg  = WM_APP + 202;
    static constexpr UINT     kClipboardRxMsg  = WM_APP + 203;
    static constexpr UINT     kPairingPromptMsg= WM_APP + 204;
    static constexpr UINT     kAudioAlertMsg   = WM_APP + 205;
};

} // namespace apexpad
