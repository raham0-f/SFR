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

#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstdio>
#include <string>

namespace apexpad {

namespace {

constexpr UINT      kMsgTriggerOsd = WM_APP + 91;
constexpr UINT_PTR  kOsdAnimTimer  = 501;
constexpr int       kOsdWidthPx    = 228;
constexpr int       kOsdHeightPx   = 56;
constexpr uint64_t  kFadeInMs      = 120;
constexpr uint64_t  kHoldMs        = 1120;
constexpr uint64_t  kFadeOutMs     = 200;
constexpr uint64_t  kTotalShowMs   = kFadeInMs + kHoldMs + kFadeOutMs;

uint64_t osdNowMs() noexcept {
    using namespace std::chrono;
    return static_cast<uint64_t>(duration_cast<milliseconds>(steady_clock::now().time_since_epoch()).count());
}

D2D1_COLOR_F rgbHex(uint32_t rgb, float a = 1.0f) noexcept {
    return D2D1::ColorF(
        static_cast<float>((rgb >> 16) & 0xFFu) / 255.0f,
        static_cast<float>((rgb >> 8) & 0xFFu) / 255.0f,
        static_cast<float>(rgb & 0xFFu) / 255.0f,
        a);
}

struct OsdRenderResources {
    ID2D1Factory*        d2dFactory    = nullptr;
    IDWriteFactory*      dwriteFactory = nullptr;
    IDWriteTextFormat*   fontBold      = nullptr;
    ID2D1DCRenderTarget* dcRt          = nullptr;
    ID2D1SolidColorBrush* brush        = nullptr;
    HDC                  memDc         = nullptr;
    HBITMAP              dibBmp        = nullptr;
    HGDIOBJ              oldBmp        = nullptr;

    bool init() {
        if (FAILED(D2D1CreateFactory(D2D1_FACTORY_TYPE_SINGLE_THREADED, &d2dFactory)) || !d2dFactory) {
            return false;
        }
        if (FAILED(DWriteCreateFactory(DWRITE_FACTORY_TYPE_SHARED, __uuidof(IDWriteFactory),
                                       reinterpret_cast<IUnknown**>(&dwriteFactory))) || !dwriteFactory) {
            return false;
        }
        dwriteFactory->CreateTextFormat(
            L"Segoe UI", nullptr, DWRITE_FONT_WEIGHT_SEMI_BOLD, DWRITE_FONT_STYLE_NORMAL,
            DWRITE_FONT_STRETCH_NORMAL, 14.0f, L"en-us", &fontBold);
        if (fontBold) {
            fontBold->SetParagraphAlignment(DWRITE_PARAGRAPH_ALIGNMENT_CENTER);
            fontBold->SetTextAlignment(DWRITE_TEXT_ALIGNMENT_LEADING);
        }

        D2D1_RENDER_TARGET_PROPERTIES props = D2D1::RenderTargetProperties(
            D2D1_RENDER_TARGET_TYPE_DEFAULT,
            D2D1::PixelFormat(DXGI_FORMAT_B8G8R8A8_UNORM, D2D1_ALPHA_MODE_PREMULTIPLIED),
            96.0f, 96.0f, D2D1_RENDER_TARGET_USAGE_NONE, D2D1_FEATURE_LEVEL_DEFAULT);
        if (FAILED(d2dFactory->CreateDCRenderTarget(&props, &dcRt)) || !dcRt) {
            return false;
        }
        if (FAILED(dcRt->CreateSolidColorBrush(D2D1::ColorF(D2D1::ColorF::White), &brush)) || !brush) {
            return false;
        }

        HDC screenDc = GetDC(nullptr);
        memDc = CreateCompatibleDC(screenDc);
        if (screenDc) ReleaseDC(nullptr, screenDc);
        if (!memDc) return false;

        BITMAPINFO bmi = {};
        bmi.bmiHeader.biSize        = sizeof(BITMAPINFOHEADER);
        bmi.bmiHeader.biWidth       = kOsdWidthPx;
        bmi.bmiHeader.biHeight      = -kOsdHeightPx;
        bmi.bmiHeader.biPlanes      = 1;
        bmi.bmiHeader.biBitCount    = 32;
        bmi.bmiHeader.biCompression = BI_RGB;
        void* bits = nullptr;
        dibBmp = CreateDIBSection(memDc, &bmi, DIB_RGB_COLORS, &bits, nullptr, 0);
        if (!dibBmp) return false;
        oldBmp = SelectObject(memDc, dibBmp);
        return true;
    }

    void shutdown() {
        if (memDc && oldBmp) { SelectObject(memDc, oldBmp); oldBmp = nullptr; }
        if (dibBmp) { DeleteObject(dibBmp); dibBmp = nullptr; }
        if (memDc) { DeleteDC(memDc); memDc = nullptr; }
        if (brush) { brush->Release(); brush = nullptr; }
        if (dcRt) { dcRt->Release(); dcRt = nullptr; }
        if (fontBold) { fontBold->Release(); fontBold = nullptr; }
        if (dwriteFactory) { dwriteFactory->Release(); dwriteFactory = nullptr; }
        if (d2dFactory) { d2dFactory->Release(); d2dFactory = nullptr; }
    }
};

struct OsdWndCtx {
    SfrOsdOverlay*     owner = nullptr;
    OsdRenderResources res;
    bool               visible = false;
};

void drawOsdSurface(OsdRenderResources& r,
                    SfrOsdOverlay::Kind kind,
                    bool muted,
                    uint8_t volPct,
                    bool lightTheme) {
    if (!r.dcRt || !r.brush || !r.memDc) return;

    RECT bindRc = {0, 0, kOsdWidthPx, kOsdHeightPx};
    if (FAILED(r.dcRt->BindDC(r.memDc, &bindRc))) return;

    r.dcRt->BeginDraw();
    r.dcRt->Clear(D2D1::ColorF(0.0f, 0.0f, 0.0f, 0.0f));

    // Strict SFR 4-Color Dual-Accent Theme (Ceramic Light + Turquoise / Obsidian Dark + Bright Red)
    const D2D1_COLOR_F bgCol     = lightTheme ? rgbHex(0xFFFFFF, 0.96f) : rgbHex(0x13151A, 0.95f);
    const D2D1_COLOR_F borderCol = lightTheme ? rgbHex(0xDCE3EA, 1.0f)  : D2D1::ColorF(1.0f, 1.0f, 1.0f, 0.14f);
    const D2D1_COLOR_F inkCol    = lightTheme ? rgbHex(0x0D0F12, 1.0f)  : rgbHex(0xF5F7FA, 1.0f);
    const D2D1_COLOR_F accentCol = lightTheme ? rgbHex(0x00A6B4, 1.0f)  : rgbHex(0xFF3B47, 1.0f);
    const D2D1_COLOR_F muteRed   = rgbHex(0xFF3B47, 1.0f); // Part of SFR's 4-color system for muted alert!
    const D2D1_COLOR_F trackBg   = lightTheme ? rgbHex(0xE6ECF2, 1.0f)  : rgbHex(0x262A34, 1.0f);

    const D2D1_ROUNDED_RECT pill = D2D1::RoundedRect(
        D2D1::RectF(1.5f, 1.5f, static_cast<float>(kOsdWidthPx) - 1.5f, static_cast<float>(kOsdHeightPx) - 1.5f),
        26.0f, 26.0f);

    r.brush->SetColor(bgCol);
    r.dcRt->FillRoundedRectangle(pill, r.brush);
    r.brush->SetColor(muted ? muteRed : borderCol);
    r.dcRt->DrawRoundedRectangle(pill, r.brush, muted ? 1.5f : 1.0f);

    // Left icon badge circle
    const float iconCx = 32.0f;
    const float iconCy = static_cast<float>(kOsdHeightPx) * 0.5f;
    D2D1_COLOR_F badgeBg = muted ? muteRed : accentCol;
    badgeBg.a = 0.14f;
    r.brush->SetColor(badgeBg);
    r.dcRt->FillEllipse(D2D1::Ellipse(D2D1::Point2F(iconCx, iconCy), 16.0f, 16.0f), r.brush);

    const D2D1_COLOR_F iconInk = muted ? muteRed : accentCol;
    r.brush->SetColor(iconInk);

    if (kind == SfrOsdOverlay::Kind::MicMute) {
        // Crisp geometric vector Microphone icon (uniform 1.8px stroke)
        const D2D1_ROUNDED_RECT micBody = D2D1::RoundedRect(
            D2D1::RectF(iconCx - 4.0f, iconCy - 9.0f, iconCx + 4.0f, iconCy + 1.0f), 4.0f, 4.0f);
        r.dcRt->DrawRoundedRectangle(micBody, r.brush, 1.8f);
        // Stand arc (bottom U-shape via clean lines) + stem + base
        r.dcRt->DrawLine(D2D1::Point2F(iconCx - 7.5f, iconCy - 1.5f), D2D1::Point2F(iconCx - 7.5f, iconCy + 2.0f), r.brush, 1.8f);
        r.dcRt->DrawLine(D2D1::Point2F(iconCx + 7.5f, iconCy - 1.5f), D2D1::Point2F(iconCx + 7.5f, iconCy + 2.0f), r.brush, 1.8f);
        r.dcRt->DrawLine(D2D1::Point2F(iconCx - 7.5f, iconCy + 2.0f), D2D1::Point2F(iconCx + 7.5f, iconCy + 2.0f), r.brush, 1.8f);
        r.dcRt->DrawLine(D2D1::Point2F(iconCx, iconCy + 2.0f), D2D1::Point2F(iconCx, iconCy + 8.5f), r.brush, 1.8f);
        r.dcRt->DrawLine(D2D1::Point2F(iconCx - 4.5f, iconCy + 8.5f), D2D1::Point2F(iconCx + 4.5f, iconCy + 8.5f), r.brush, 1.8f);
        if (muted) {
            r.dcRt->DrawLine(D2D1::Point2F(iconCx - 10.0f, iconCy - 9.0f),
                             D2D1::Point2F(iconCx + 10.0f, iconCy + 9.0f), r.brush, 2.2f);
        }

        if (r.fontBold) {
            const wchar_t* lbl = muted ? L"Mic Muted" : L"Mic Live";
            r.brush->SetColor(inkCol);
            r.dcRt->DrawTextW(lbl, static_cast<UINT32>(wcslen(lbl)), r.fontBold,
                              D2D1::RectF(58.0f, 6.0f, static_cast<float>(kOsdWidthPx) - 14.0f,
                                          static_cast<float>(kOsdHeightPx) - 6.0f), r.brush);
        }
    } else {
        // UIPI Volume fallback: crisp speaker glyph + live volume bar + percentage
        r.dcRt->FillRectangle(D2D1::RectF(iconCx - 7.5f, iconCy - 3.5f, iconCx - 2.5f, iconCy + 3.5f), r.brush);
        r.dcRt->DrawLine(D2D1::Point2F(iconCx - 2.5f, iconCy - 3.5f), D2D1::Point2F(iconCx + 3.5f, iconCy - 8.0f), r.brush, 1.8f);
        r.dcRt->DrawLine(D2D1::Point2F(iconCx - 2.5f, iconCy + 3.5f), D2D1::Point2F(iconCx + 3.5f, iconCy + 8.0f), r.brush, 1.8f);
        r.dcRt->DrawLine(D2D1::Point2F(iconCx + 3.5f, iconCy - 8.0f), D2D1::Point2F(iconCx + 3.5f, iconCy + 8.0f), r.brush, 1.8f);
        if (muted) {
            r.dcRt->DrawLine(D2D1::Point2F(iconCx - 9.0f, iconCy - 8.0f),
                             D2D1::Point2F(iconCx + 9.0f, iconCy + 8.0f), r.brush, 2.0f);
        }

        if (r.fontBold) {
            wchar_t lbl[32] = {};
            if (muted) std::swprintf(lbl, 32, L"Muted");
            else std::swprintf(lbl, 32, L"Volume %u%%", static_cast<unsigned>(volPct));
            r.brush->SetColor(inkCol);
            r.dcRt->DrawTextW(lbl, static_cast<UINT32>(wcslen(lbl)), r.fontBold,
                              D2D1::RectF(58.0f, 7.0f, static_cast<float>(kOsdWidthPx) - 14.0f, 30.0f), r.brush);
        }

        // Sleek horizontal volume progress pill bar
        const float barL = 58.0f;
        const float barR = static_cast<float>(kOsdWidthPx) - 18.0f;
        const D2D1_ROUNDED_RECT bgBar = D2D1::RoundedRect(D2D1::RectF(barL, 35.0f, barR, 41.0f), 3.0f, 3.0f);
        r.brush->SetColor(trackBg);
        r.dcRt->FillRoundedRectangle(bgBar, r.brush);

        const float frac = muted ? 0.0f : (static_cast<float>(std::min<uint8_t>(volPct, 100)) / 100.0f);
        if (frac > 0.01f) {
            const D2D1_ROUNDED_RECT fgBar = D2D1::RoundedRect(
                D2D1::RectF(barL, 35.0f, barL + (barR - barL) * frac, 41.0f), 3.0f, 3.0f);
            r.brush->SetColor(accentCol);
            r.dcRt->FillRoundedRectangle(fgBar, r.brush);
        }
    }

    (void)r.dcRt->EndDraw();
}

LRESULT CALLBACK sfrOsdWndProc(HWND hwnd, UINT msg, WPARAM wParam, LPARAM lParam) {
    auto* ctx = reinterpret_cast<OsdWndCtx*>(GetWindowLongPtrW(hwnd, GWLP_USERDATA));
    switch (msg) {
        case WM_NCCREATE: {
            auto* cs = reinterpret_cast<CREATESTRUCTW*>(lParam);
            SetWindowLongPtrW(hwnd, GWLP_USERDATA, reinterpret_cast<LONG_PTR>(cs->lpCreateParams));
            return TRUE;
        }
        case WM_NCHITTEST:
            return HTTRANSPARENT;
        case WM_MOUSEACTIVATE:
            return MA_NOACTIVATE;

        case kMsgTriggerOsd:
            if (ctx) {
                // Re-center cleanly at bottom-center of primary monitor work area (Win11 flyout spot)
                RECT wa = {};
                SystemParametersInfoW(SPI_GETWORKAREA, 0, &wa, 0);
                const int px = wa.left + ((wa.right - wa.left) - kOsdWidthPx) / 2;
                const int py = wa.bottom - kOsdHeightPx - 46;
                SetWindowPos(hwnd, HWND_TOPMOST, px, py, kOsdWidthPx, kOsdHeightPx,
                             SWP_NOACTIVATE | SWP_SHOWWINDOW);
                ctx->visible = true;
                SetTimer(hwnd, kOsdAnimTimer, 16, nullptr);
            }
            return 0;

        case WM_TIMER:
            if (ctx && wParam == kOsdAnimTimer) {
                return 0; // Handled directly via PostMessage/loop tick below
            }
            break;

        case WM_CLOSE:
            DestroyWindow(hwnd);
            return 0;
        case WM_DESTROY:
            PostQuitMessage(0);
            return 0;
    }
    return DefWindowProcW(hwnd, msg, wParam, lParam);
}

} // namespace

SfrOsdOverlay::~SfrOsdOverlay() {
    stop();
}

void SfrOsdOverlay::start(bool lightTheme) {
    lightTheme_.store(lightTheme, std::memory_order_release);
    if (running_.exchange(true, std::memory_order_acq_rel)) return;
    thread_ = std::thread([this]() { uiThreadMain(); });
}

void SfrOsdOverlay::stop() {
    if (!running_.exchange(false, std::memory_order_acq_rel)) return;
    HWND h = nullptr;
    {
        std::lock_guard<std::mutex> lk(stateMtx_);
        h = static_cast<HWND>(hwnd_);
    }
    if (h) {
        PostMessageW(h, WM_CLOSE, 0, 0);
    }
    if (thread_.joinable()) {
        thread_.join();
    }
    {
        std::lock_guard<std::mutex> lk(stateMtx_);
        hwnd_ = nullptr;
    }
}

void SfrOsdOverlay::setLightTheme(bool lightTheme) noexcept {
    lightTheme_.store(lightTheme, std::memory_order_release);
}

void SfrOsdOverlay::showMicStatus(bool muted) noexcept {
    HWND h = nullptr;
    {
        std::lock_guard<std::mutex> lk(stateMtx_);
        activeKind_  = Kind::MicMute;
        activeMuted_ = muted;
        showStartMs_ = osdNowMs();
        h = static_cast<HWND>(hwnd_);
    }
    if (h) {
        PostMessageW(h, kMsgTriggerOsd, 0, 0);
    }
}

void SfrOsdOverlay::showVolumeStatus(bool muted, uint8_t volumePct) noexcept {
    HWND h = nullptr;
    {
        std::lock_guard<std::mutex> lk(stateMtx_);
        activeKind_   = Kind::VolumeFallback;
        activeMuted_  = muted;
        activeVolPct_ = std::min<uint8_t>(volumePct, 100);
        showStartMs_  = osdNowMs();
        h = static_cast<HWND>(hwnd_);
    }
    if (h) {
        PostMessageW(h, kMsgTriggerOsd, 0, 0);
    }
}

void SfrOsdOverlay::uiThreadMain() {
    const HRESULT comHr = CoInitializeEx(nullptr, COINIT_APARTMENTTHREADED);
    const bool uninitCom = SUCCEEDED(comHr);

    const wchar_t* kCls = L"SfrClickThroughOsdClass";
    WNDCLASSEXW wc = {};
    wc.cbSize        = sizeof(wc);
    wc.lpfnWndProc   = sfrOsdWndProc;
    wc.hInstance     = GetModuleHandleW(nullptr);
    wc.lpszClassName = kCls;
    RegisterClassExW(&wc);

    OsdWndCtx ctx;
    ctx.owner = this;
    if (!ctx.res.init()) {
        if (uninitCom) CoUninitialize();
        return;
    }

    const DWORD exStyle = WS_EX_LAYERED | WS_EX_TRANSPARENT | WS_EX_TOPMOST |
                          WS_EX_NOACTIVATE | WS_EX_TOOLWINDOW;
    HWND hwnd = CreateWindowExW(exStyle, kCls, L"", WS_POPUP,
                                0, 0, kOsdWidthPx, kOsdHeightPx,
                                nullptr, nullptr, wc.hInstance, &ctx);
    if (!hwnd) {
        ctx.res.shutdown();
        if (uninitCom) CoUninitialize();
        return;
    }

    {
        std::lock_guard<std::mutex> lk(stateMtx_);
        hwnd_ = hwnd;
    }

    auto presentLayered = [&](uint8_t alphaByte) {
        Kind kind;
        bool muted;
        uint8_t volPct;
        {
            std::lock_guard<std::mutex> lk(stateMtx_);
            kind   = activeKind_;
            muted  = activeMuted_;
            volPct = activeVolPct_;
        }
        drawOsdSurface(ctx.res, kind, muted, volPct, lightTheme_.load(std::memory_order_acquire));

        POINT ptSrc = {0, 0};
        SIZE  sz    = {kOsdWidthPx, kOsdHeightPx};
        BLENDFUNCTION bf = {};
        bf.BlendOp             = AC_SRC_OVER;
        bf.SourceConstantAlpha = alphaByte;
        bf.AlphaFormat         = AC_SRC_ALPHA;
        UpdateLayeredWindow(hwnd, nullptr, nullptr, &sz, ctx.res.memDc, &ptSrc, 0, &bf, ULW_ALPHA);
    };

    MSG msg = {};
    while (GetMessageW(&msg, nullptr, 0, 0) > 0) {
        if (msg.message == kMsgTriggerOsd) {
            TranslateMessage(&msg);
            DispatchMessageW(&msg);
            presentLayered(32);
            continue;
        }
        if (msg.message == WM_TIMER && msg.wParam == kOsdAnimTimer) {
            uint64_t startMs = 0;
            {
                std::lock_guard<std::mutex> lk(stateMtx_);
                startMs = showStartMs_;
            }
            const uint64_t elapsed = (osdNowMs() >= startMs) ? (osdNowMs() - startMs) : 0;
            if (elapsed >= kTotalShowMs) {
                KillTimer(hwnd, kOsdAnimTimer);
                ShowWindow(hwnd, SW_HIDE);
                ctx.visible = false;
            } else {
                float alphaF = 1.0f;
                if (elapsed < kFadeInMs) {
                    alphaF = static_cast<float>(elapsed) / static_cast<float>(kFadeInMs);
                } else if (elapsed > kFadeInMs + kHoldMs) {
                    const uint64_t outElapsed = elapsed - (kFadeInMs + kHoldMs);
                    alphaF = 1.0f - (static_cast<float>(outElapsed) / static_cast<float>(kFadeOutMs));
                }
                const uint8_t aByte = static_cast<uint8_t>(std::clamp(static_cast<int>(std::lround(alphaF * 255.0f)), 0, 255));
                presentLayered(aByte);
            }
            continue;
        }
        TranslateMessage(&msg);
        DispatchMessageW(&msg);
    }

    {
        std::lock_guard<std::mutex> lk(stateMtx_);
        hwnd_ = nullptr;
    }
    ctx.res.shutdown();
    if (uninitCom) CoUninitialize();
}

} // namespace apexpad
