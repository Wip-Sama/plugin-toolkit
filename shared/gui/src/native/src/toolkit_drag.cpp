/**
 * toolkit_drag.cpp
 *
 * Native Windows window-dragging, Aero Snap, and DWM integration for
 * Compose Desktop (AWT/JBR) custom title bars.
 *
 * Key architecture:
 *   1. Subclasses GWLP_WNDPROC on the top-level JFrame AND all child windows
 *      (specifically the SkiaLayer / SunAwtCanvas child window).
 *   2. Child window (SunAwtCanvas) intercept: When WM_NCHITTEST occurs within
 *      the custom title bar region (or outer 8px resize border), the child window
 *      returns HTTRANSPARENT (-1). This causes Windows to pass the hit test
 *      directly to the underlying parent JFrame!
 *   3. Parent JFrame intercept: Returns HTCAPTION for the custom title bar.
 *      When the user clicks and drags, Windows directly initiates TrackMoveSize
 *      (the OS modal move loop) on the JFrame. Full native Aero Snap (top-edge
 *      maximize, side-edge split, quarter-screen snap, and drag-to-restore) is
 *      handled 100% natively by Windows!
 *   4. WM_NCCALCSIZE: Returns 0 when floating so the client area fills the full window
 *      rect symmetrically; trims DPI-scaled resize borders on all 4 sides when maximized.
 *   5. Controls area: For the Minimize and Close buttons, the child window returns
 *      HTCLIENT so Compose handles button interactions directly. For the Maximize/Restore
 *      button (when registered via setMaximizeButtonRect), both the child and parent
 *      windows return HTMAXBUTTON so Windows 11 displays the native Snap Layouts flyout,
 *      while non-client mouse messages (WM_NCMOUSEMOVE, WM_NCLBUTTONDOWN, WM_NCLBUTTONUP)
 *      are translated to client coordinates and forwarded to Compose.
 *   6. WS_SYSMENU is cleared during initWindow so DWM collapses legacy native caption
 *      button bounds (enabling floating Snap Layouts), and WM_NCRBUTTONUP on HTCAPTION
 *      temporarily restores WS_SYSMENU to track the native window system menu.
 */

#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#include <dwmapi.h>
#include <jni.h>
#include <mutex>
#include <unordered_map>

#pragma comment(lib, "user32.lib")
#pragma comment(lib, "dwmapi.lib")

#include <vector>

#ifndef GET_X_LPARAM
#define GET_X_LPARAM(lp) ((int)(short)LOWORD(lp))
#endif
#ifndef GET_Y_LPARAM
#define GET_Y_LPARAM(lp) ((int)(short)HIWORD(lp))
#endif

// ── Windows 11 DWM constants ──────────────────────────────────────────────────
#ifndef DWMWA_WINDOW_CORNER_PREFERENCE
#define DWMWA_WINDOW_CORNER_PREFERENCE 33
#endif
#ifndef DWMWA_CAPTION_COLOR
#define DWMWA_CAPTION_COLOR 35
#endif
#ifndef DWMWA_SYSTEMBACKDROP_TYPE
#define DWMWA_SYSTEMBACKDROP_TYPE 38
#endif
#ifndef DWMWA_COLOR_NONE
#define DWMWA_COLOR_NONE 0xFFFFFFFE
#endif

#ifndef DWMWCP_ROUND
typedef enum {
    DWMWCP_DEFAULT    = 0,
    DWMWCP_DONOTROUND = 1,
    DWMWCP_ROUND      = 2,
    DWMWCP_ROUNDSMALL = 3
} DWM_WINDOW_CORNER_PREFERENCE;
#endif

static inline HWND to_hwnd(jlong hwnd) {
    return reinterpret_cast<HWND>(static_cast<LONG_PTR>(hwnd));
}

/**
 * Verifies that [hWnd] is a live Win32 window handle belonging to the current process.
 * Rejects arbitrary/forged HWNDs or windows owned by other processes before subclassing
 * or modifying window state.
 */
static inline bool is_owned_window(HWND hWnd) {
    if (hWnd == nullptr || !IsWindow(hWnd)) {
        return false;
    }
    DWORD pid = 0;
    GetWindowThreadProcessId(hWnd, &pid);
    return pid != 0 && pid == GetCurrentProcessId();
}

// Title bar dimensions and rectangles in density-independent pixels (DIPs)
static int g_titleBarHeightDp = 38;
static int g_rightControlsWidthDp = 138;

struct TitleBarRect {
    int x;
    int y;
    int width;
    int height;
};

struct WindowConfig {
    int titleBarHeightDp = 38;
    int rightControlsWidthDp = 138;
    int leftOffsetDp = 0;
    bool hasMaximizeButtonRect = false;
    TitleBarRect maximizeButtonRect = {0, 0, 0, 0};
    std::vector<TitleBarRect> nonDraggableRects;
    std::vector<TitleBarRect> draggableRects;
};

static std::recursive_mutex g_configMutex;
static std::unordered_map<HWND, WindowConfig> g_windowConfigs;

static UINT get_window_dpi(HWND hWnd) {
    typedef UINT (WINAPI *GetDpiForWindowFn)(HWND);
    static GetDpiForWindowFn s_pfn = reinterpret_cast<GetDpiForWindowFn>(
        GetProcAddress(GetModuleHandleA("user32.dll"), "GetDpiForWindow")
    );
    if (s_pfn) {
        UINT dpi = s_pfn(hWnd);
        if (dpi > 0) return dpi;
    }
    HDC hdc = GetDC(hWnd);
    if (hdc) {
        int dpi = GetDeviceCaps(hdc, LOGPIXELSY);
        ReleaseDC(hWnd, hdc);
        if (dpi > 0) return static_cast<UINT>(dpi);
    }
    return 96;
}

// Map storing original WNDPROC per HWND for clean delegation and uninstall
static std::recursive_mutex g_mapMutex;
static std::unordered_map<HWND, WNDPROC> g_wndProcMap;
static std::unordered_map<HWND, HWND> g_childCanvasMap;

// Forward declarations
static LRESULT CALLBACK SubclassWndProc(HWND hWnd, UINT uMsg, WPARAM wParam, LPARAM lParam);
static LRESULT CALLBACK ChildSubclassWndProc(HWND hWndChild, UINT uMsg, WPARAM wParam, LPARAM lParam);
static void hookWindow(HWND h, bool isChild);

static LPARAM screen_lparam_to_client(HWND hWnd, LPARAM lParam) {
    POINT pt = { GET_X_LPARAM(lParam), GET_Y_LPARAM(lParam) };
    ScreenToClient(hWnd, &pt);
    return MAKELPARAM(pt.x, pt.y);
}

static bool is_in_maximize_button(HWND hWnd, POINT ptClient) {
    bool hasRect = false;
    TitleBarRect rect = {0, 0, 0, 0};
    {
        std::lock_guard<std::recursive_mutex> lock(g_configMutex);
        auto it = g_windowConfigs.find(hWnd);
        if (it != g_windowConfigs.end() && it->second.hasMaximizeButtonRect) {
            hasRect = true;
            rect = it->second.maximizeButtonRect;
        }
    }

    if (!hasRect || rect.width <= 0 || rect.height <= 0) {
        return false;
    }

    // maximizeButtonRect is stored in physical client pixels (directly from Compose positionInWindow/size)
    // so it stays exact regardless of Windows DPI or in-app UI scaling.
    return (ptClient.x >= rect.x && ptClient.x < rect.x + rect.width &&
            ptClient.y >= rect.y && ptClient.y < rect.y + rect.height);
}

static bool is_in_controls_area(HWND hWnd, POINT ptClient) {
    int titleHeightDp = g_titleBarHeightDp;
    int rightControlsDp = g_rightControlsWidthDp;
    {
        std::lock_guard<std::recursive_mutex> lock(g_configMutex);
        auto it = g_windowConfigs.find(hWnd);
        if (it != g_windowConfigs.end()) {
            titleHeightDp = it->second.titleBarHeightDp;
            rightControlsDp = it->second.rightControlsWidthDp;
        }
    }

    RECT rc;
    GetClientRect(hWnd, &rc);
    UINT dpi = get_window_dpi(hWnd);
    int titleHeightPx = (titleHeightDp * dpi) / 96;
    int rightControlsWidthPx = (rightControlsDp * dpi) / 96;

    return (ptClient.y >= 0 && ptClient.y < titleHeightPx &&
            ptClient.x >= rc.right - rightControlsWidthPx);
}

static bool is_in_draggable_titlebar(HWND hWnd, POINT ptClient) {
    WindowConfig cfg;
    {
        std::lock_guard<std::recursive_mutex> lock(g_configMutex);
        auto it = g_windowConfigs.find(hWnd);
        if (it != g_windowConfigs.end()) {
            cfg = it->second;
        } else {
            cfg.titleBarHeightDp = g_titleBarHeightDp;
            cfg.rightControlsWidthDp = g_rightControlsWidthDp;
            cfg.leftOffsetDp = 0;
        }
    }

    UINT dpi = get_window_dpi(hWnd);
    int titleHeightPx = (cfg.titleBarHeightDp * dpi) / 96;
    if (ptClient.y < 0 || ptClient.y >= titleHeightPx) {
        return false;
    }

    RECT rc;
    GetClientRect(hWnd, &rc);
    int rightControlsWidthPx = (cfg.rightControlsWidthDp * dpi) / 96;
    if (ptClient.x >= rc.right - rightControlsWidthPx) {
        return false; // In control buttons area -> HTCLIENT
    }

    // 1. Check non-draggable exclusion rects (interactive buttons, search bar, etc.)
    for (const auto& r : cfg.nonDraggableRects) {
        int rx = (r.x * dpi) / 96;
        int ry = (r.y * dpi) / 96;
        int rw = (r.width * dpi) / 96;
        int rh = (r.height * dpi) / 96;
        if (ptClient.x >= rx && ptClient.x < rx + rw &&
            ptClient.y >= ry && ptClient.y < ry + rh) {
            return false; // Point is inside an interactive component -> HTCLIENT
        }
    }

    // 2. If explicit draggable rects are set, point must be within one of them
    if (!cfg.draggableRects.empty()) {
        for (const auto& r : cfg.draggableRects) {
            int rx = (r.x * dpi) / 96;
            int ry = (r.y * dpi) / 96;
            int rw = (r.width * dpi) / 96;
            int rh = (r.height * dpi) / 96;
            if (ptClient.x >= rx && ptClient.x < rx + rw &&
                ptClient.y >= ry && ptClient.y < ry + rh) {
                return true;
            }
        }
        return false;
    }

    // 3. Fallback: draggable area starting from leftOffsetDp to right control buttons
    int leftOffsetPx = (cfg.leftOffsetDp * dpi) / 96;
    if (ptClient.x >= leftOffsetPx && ptClient.x < rc.right - rightControlsWidthPx) {
        return true;
    }

    return false;
}

static void hookAllChildren(HWND hParent) {
    EnumChildWindows(hParent, [](HWND hChild, LPARAM lp) -> BOOL {
        hookWindow(hChild, true);
        return TRUE;
    }, 0);
}

static void hookWindow(HWND h, bool isChild) {
    if (!h) return;
    std::lock_guard<std::recursive_mutex> lock(g_mapMutex);
    if (g_wndProcMap.find(h) != g_wndProcMap.end()) {
        return; // already hooked
    }

    WNDPROC proc = isChild ? ChildSubclassWndProc : SubclassWndProc;
    WNDPROC oldProc = reinterpret_cast<WNDPROC>(
        SetWindowLongPtr(h, GWLP_WNDPROC, reinterpret_cast<LONG_PTR>(proc))
    );

    if (oldProc) {
        g_wndProcMap[h] = oldProc;
        if (isChild) {
            HWND hParent = GetAncestor(h, GA_ROOT);
            if (hParent && hParent != h) {
                g_childCanvasMap[hParent] = h;
            }
        }
    }
}

static HWND get_child_canvas(HWND hParent) {
    {
        std::lock_guard<std::recursive_mutex> lock(g_mapMutex);
        auto it = g_childCanvasMap.find(hParent);
        if (it != g_childCanvasMap.end() && IsWindow(it->second)) {
            return it->second;
        }
    }
    return FindWindowEx(hParent, nullptr, nullptr, nullptr);
}

/**
 * Child window procedure subclass (for SunAwtCanvas / SkiaLayer).
 * Intercepts WM_NCHITTEST:
 *   - Control buttons area (Minimize, Maximize, Close): strictly kept in client area (HTCLIENT)
 *     so Compose handles clicks, hover animations, and tooltips directly with zero interference.
 *   - Outer 8px resize border: returns HTTRANSPARENT so parent JFrame receives resize handles.
 *   - Title bar draggable region: returns HTTRANSPARENT so parent JFrame receives HTCAPTION
 *     for 100% native Windows window dragging (Aero Snap, top-edge max, half-screen split).
 */
static LRESULT CALLBACK ChildSubclassWndProc(HWND hWndChild, UINT uMsg, WPARAM wParam, LPARAM lParam) {
    WNDPROC oldProc = nullptr;
    {
        std::lock_guard<std::recursive_mutex> lock(g_mapMutex);
        auto it = g_wndProcMap.find(hWndChild);
        if (it != g_wndProcMap.end()) {
            oldProc = it->second;
        }
    }

    if (!oldProc) {
        return DefWindowProc(hWndChild, uMsg, wParam, lParam);
    }

    switch (uMsg) {
        case WM_NCHITTEST: {
            HWND hParent = GetAncestor(hWndChild, GA_ROOT);
            if (hParent) {
                POINT ptScreen = { GET_X_LPARAM(lParam), GET_Y_LPARAM(lParam) };
                POINT ptParent = ptScreen;
                ScreenToClient(hParent, &ptParent);

                RECT rcParent;
                GetClientRect(hParent, &rcParent);

                // 1. Non-maximized resize border (checked FIRST so corners like top-right
                //    above the Close button always trigger native diagonal resize).
                if (!IsZoomed(hParent)) {
                    UINT dpi = get_window_dpi(hParent);
                    int border = MulDiv(6, static_cast<int>(dpi), 96);
                    if (border < 5) border = 5;
                    if (ptParent.y < border || ptParent.y >= rcParent.bottom - border ||
                        ptParent.x < border || ptParent.x >= rcParent.right - border) {
                        return HTTRANSPARENT;
                    }
                }

                // 2a. Maximize / Restore button: return HTMAXBUTTON directly on the child canvas
                //     and translate NC mouse messages below via SendMessage so Compose hover/click
                //     handling stays responsive while Windows 11 displays Snap Layouts.
                if (is_in_maximize_button(hParent, ptParent)) {
                    return HTMAXBUTTON;
                }

                // 2b. Other control buttons (Minimize, Close):
                //     Keep strictly in client area so Compose handles clicks and hovers directly!
                if (is_in_controls_area(hParent, ptParent)) {
                    return CallWindowProc(oldProc, hWndChild, uMsg, wParam, lParam);
                }

                // 3. If in custom title bar draggable area:
                if (is_in_draggable_titlebar(hParent, ptParent)) {
                    return HTTRANSPARENT;
                }
            }
            break;
        }

        case WM_NCMOUSEMOVE: {
            if (wParam == HTMAXBUTTON) {
                WPARAM moveFlags = (GetKeyState(VK_LBUTTON) & 0x8000) ? MK_LBUTTON : 0;
                LPARAM clientLParam = screen_lparam_to_client(hWndChild, lParam);
                SendMessage(hWndChild, WM_MOUSEMOVE, moveFlags, clientLParam);
                return 0;
            }
            break;
        }

        case WM_NCLBUTTONDOWN:
        case WM_NCLBUTTONDBLCLK: {
            if (wParam == HTMAXBUTTON) {
                LPARAM clientLParam = screen_lparam_to_client(hWndChild, lParam);
                SendMessage(hWndChild, WM_LBUTTONDOWN, MK_LBUTTON, clientLParam);
                return 0;
            }
            break;
        }

        case WM_NCLBUTTONUP: {
            if (wParam == HTMAXBUTTON) {
                LPARAM clientLParam = screen_lparam_to_client(hWndChild, lParam);
                SendMessage(hWndChild, WM_LBUTTONUP, 0, clientLParam);
                return 0;
            }
            break;
        }

        case WM_DESTROY: {
            SetWindowLongPtr(hWndChild, GWLP_WNDPROC, reinterpret_cast<LONG_PTR>(oldProc));
            {
                std::lock_guard<std::recursive_mutex> lock(g_mapMutex);
                g_wndProcMap.erase(hWndChild);
            }
            return CallWindowProc(oldProc, hWndChild, uMsg, wParam, lParam);
        }

        default:
            break;
    }

    return CallWindowProc(oldProc, hWndChild, uMsg, wParam, lParam);
}

/**
 * Top-level JFrame window procedure subclass.
 * Handles WM_NCCALCSIZE (removes native caption while preserving side/bottom borders),
 * WM_NCHITTEST (returns HTCAPTION for title bar, resize handles for outer borders),
 * and routes non-client drag events to DefWindowProc.
 */
static LRESULT CALLBACK SubclassWndProc(HWND hWnd, UINT uMsg, WPARAM wParam, LPARAM lParam) {
    WNDPROC oldProc = nullptr;
    {
        std::lock_guard<std::recursive_mutex> lock(g_mapMutex);
        auto it = g_wndProcMap.find(hWnd);
        if (it != g_wndProcMap.end()) {
            oldProc = it->second;
        }
    }

    if (!oldProc) {
        return DefWindowProc(hWnd, uMsg, wParam, lParam);
    }

    switch (uMsg) {
        case WM_NCCALCSIZE: {
            if (wParam == TRUE) {
                NCCALCSIZE_PARAMS* params = reinterpret_cast<NCCALCSIZE_PARAMS*>(lParam);
                if (IsZoomed(hWnd)) {
                    UINT dpi = get_window_dpi(hWnd);
                    typedef int (WINAPI *GetSystemMetricsForDpiFn)(int, UINT);
                    static GetSystemMetricsForDpiFn s_pfnMetrics = reinterpret_cast<GetSystemMetricsForDpiFn>(
                        GetProcAddress(GetModuleHandleA("user32.dll"), "GetSystemMetricsForDpi")
                    );
                    int frameX = s_pfnMetrics ? s_pfnMetrics(SM_CXSIZEFRAME, dpi) : GetSystemMetrics(SM_CXSIZEFRAME);
                    int frameY = s_pfnMetrics ? s_pfnMetrics(SM_CYSIZEFRAME, dpi) : GetSystemMetrics(SM_CYSIZEFRAME);
                    int padded = s_pfnMetrics ? s_pfnMetrics(SM_CXPADDEDBORDER, dpi) : GetSystemMetrics(SM_CXPADDEDBORDER);
                    int borderX = frameX + padded;
                    int borderY = frameY + padded;
                    params->rgrc[0].left += borderX;
                    params->rgrc[0].top += borderY;
                    params->rgrc[0].right -= borderX;
                    params->rgrc[0].bottom -= borderY;
                }
                return 0;
            }
            break;
        }

        case WM_NCHITTEST: {
            POINT pt = { GET_X_LPARAM(lParam), GET_Y_LPARAM(lParam) };
            ScreenToClient(hWnd, &pt);

            RECT rc;
            GetClientRect(hWnd, &rc);

            // 1. On non-maximized windows, provide DPI-aware native resize handles FIRST
            //    so corners (including top-right over the Close button) resize diagonally.
            if (!IsZoomed(hWnd)) {
                UINT dpi = get_window_dpi(hWnd);
                int border = MulDiv(6, static_cast<int>(dpi), 96);
                if (border < 5) border = 5;
                int corner = MulDiv(10, static_cast<int>(dpi), 96);
                if (corner < 8) corner = 8;

                bool onTop = pt.y < border;
                bool onBottom = pt.y >= rc.bottom - border;
                bool onLeft = pt.x < border;
                bool onRight = pt.x >= rc.right - border;

                if (onTop || onBottom || onLeft || onRight) {
                    bool nearTop = pt.y < corner;
                    bool nearBottom = pt.y >= rc.bottom - corner;
                    bool nearLeft = pt.x < corner;
                    bool nearRight = pt.x >= rc.right - corner;

                    if (nearTop && nearLeft) return HTTOPLEFT;
                    if (nearTop && nearRight) return HTTOPRIGHT;
                    if (nearBottom && nearLeft) return HTBOTTOMLEFT;
                    if (nearBottom && nearRight) return HTBOTTOMRIGHT;
                    if (onTop) return HTTOP;
                    if (onBottom) return HTBOTTOM;
                    if (onLeft) return HTLEFT;
                    if (onRight) return HTRIGHT;
                }
            }

            // 2a. Maximize / Restore button: return HTMAXBUTTON for Windows 11 Snap Layouts
            if (is_in_maximize_button(hWnd, pt)) {
                return HTMAXBUTTON;
            }

            // 2b. Other control buttons: keep as HTCLIENT so Compose processes clicks directly
            if (is_in_controls_area(hWnd, pt)) {
                return HTCLIENT;
            }

            // 3. Custom title bar draggable area
            if (is_in_draggable_titlebar(hWnd, pt)) {
                return HTCAPTION;
            }

            return HTCLIENT;
        }

        case WM_NCMOUSEMOVE: {
            if (wParam == HTMAXBUTTON) {
                HWND hChild = get_child_canvas(hWnd);
                if (hChild) {
                    WPARAM moveFlags = (GetKeyState(VK_LBUTTON) & 0x8000) ? MK_LBUTTON : 0;
                    LPARAM clientLParam = screen_lparam_to_client(hChild, lParam);
                    PostMessage(hChild, WM_MOUSEMOVE, moveFlags, clientLParam);
                }
            }
            break;
        }

        case WM_NCMOUSELEAVE: {
            HWND hChild = get_child_canvas(hWnd);
            if (hChild) {
                PostMessage(hChild, WM_MOUSELEAVE, 0, 0);
            }
            break;
        }

        case WM_NCLBUTTONDOWN: {
            if (wParam == HTCAPTION) {
                return DefWindowProc(hWnd, uMsg, wParam, lParam);
            }
            if (wParam == HTMAXBUTTON) {
                HWND hChild = get_child_canvas(hWnd);
                if (hChild) {
                    LPARAM clientLParam = screen_lparam_to_client(hChild, lParam);
                    PostMessage(hChild, WM_LBUTTONDOWN, MK_LBUTTON, clientLParam);
                }
                return 0;
            }
            break;
        }

        case WM_NCLBUTTONUP: {
            if (wParam == HTMAXBUTTON) {
                HWND hChild = get_child_canvas(hWnd);
                if (hChild) {
                    LPARAM clientLParam = screen_lparam_to_client(hChild, lParam);
                    PostMessage(hChild, WM_LBUTTONUP, 0, clientLParam);
                }
                return 0;
            }
            break;
        }

        case WM_NCLBUTTONDBLCLK: {
            if (wParam == HTCAPTION) {
                return DefWindowProc(hWnd, uMsg, wParam, lParam);
            }
            if (wParam == HTMAXBUTTON) {
                HWND hChild = get_child_canvas(hWnd);
                if (hChild) {
                    LPARAM clientLParam = screen_lparam_to_client(hChild, lParam);
                    PostMessage(hChild, WM_LBUTTONDOWN, MK_LBUTTON, clientLParam);
                }
                return 0;
            }
            break;
        }

        case WM_NCRBUTTONUP: {
            if (wParam == HTCAPTION) {
                // Temporarily restore WS_SYSMENU to obtain and track the native window system menu
                // (mirrors Metrolist ComposeWindowProcedure.kt).
                LONG_PTR curStyle = GetWindowLongPtr(hWnd, GWL_STYLE);
                SetWindowLongPtr(hWnd, GWL_STYLE, curStyle | WS_SYSMENU);
                HMENU hMenu = GetSystemMenu(hWnd, FALSE);
                SetWindowLongPtr(hWnd, GWL_STYLE, curStyle);
                if (hMenu) {
                    BOOL zoomed = IsZoomed(hWnd);
                    EnableMenuItem(hMenu, SC_RESTORE, MF_BYCOMMAND | (zoomed ? MF_ENABLED : MF_GRAYED));
                    EnableMenuItem(hMenu, SC_MOVE, MF_BYCOMMAND | (!zoomed ? MF_ENABLED : MF_GRAYED));
                    EnableMenuItem(hMenu, SC_SIZE, MF_BYCOMMAND | (!zoomed ? MF_ENABLED : MF_GRAYED));
                    EnableMenuItem(hMenu, SC_MINIMIZE, MF_BYCOMMAND | MF_ENABLED);
                    EnableMenuItem(hMenu, SC_MAXIMIZE, MF_BYCOMMAND | (!zoomed ? MF_ENABLED : MF_GRAYED));
                    EnableMenuItem(hMenu, SC_CLOSE, MF_BYCOMMAND | MF_ENABLED);

                    int x = GET_X_LPARAM(lParam);
                    int y = GET_Y_LPARAM(lParam);
                    UINT cmd = TrackPopupMenu(hMenu, TPM_RETURNCMD | TPM_RIGHTBUTTON, x, y, 0, hWnd, nullptr);
                    if (cmd != 0) {
                        PostMessage(hWnd, WM_SYSCOMMAND, static_cast<WPARAM>(cmd), 0);
                    }
                    return 0;
                }
            }
            break;
        }

        case WM_SYSCOMMAND: {
            return DefWindowProc(hWnd, uMsg, wParam, lParam);
        }

        case WM_PARENTNOTIFY: {
            if (LOWORD(wParam) == WM_CREATE) {
                HWND hChild = reinterpret_cast<HWND>(lParam);
                hookWindow(hChild, true);
            }
            break;
        }

        case WM_ACTIVATE: {
            hookAllChildren(hWnd);
            break;
        }

        case WM_DESTROY: {
            SetWindowLongPtr(hWnd, GWLP_WNDPROC, reinterpret_cast<LONG_PTR>(oldProc));
            {
                std::lock_guard<std::recursive_mutex> lock(g_mapMutex);
                g_wndProcMap.erase(hWnd);
                g_childCanvasMap.erase(hWnd);
            }
            {
                std::lock_guard<std::recursive_mutex> lock(g_configMutex);
                g_windowConfigs.erase(hWnd);
            }
            return CallWindowProc(oldProc, hWnd, uMsg, wParam, lParam);
        }

        default:
            break;
    }

    return CallWindowProc(oldProc, hWnd, uMsg, wParam, lParam);
}

// ── JNI exports ───────────────────────────────────────────────────────────────
// Package: org.wip.plugintoolkit.ui.titlebar
// Class:   NativeDrag

extern "C" {

/**
 * Initializes the window for custom title bar rendering with full OS Aero Snap support:
 *   - Enables WS_THICKFRAME | WS_CAPTION | WS_SYSMENU | WS_MAXIMIZEBOX | WS_MINIMIZEBOX.
 *   - Subclasses top-level JFrame and all child windows (SunAwtCanvas) for HTTRANSPARENT fallthrough.
 *   - Preserves left/right/bottom window borders on WM_NCCALCSIZE (for floating and snapped states).
 *   - Applies DWM drop shadow and Windows 11 rounded corners.
 *
 * @param hwnd                 Raw Win32 HWND as jlong.
 * @param titleBarHeightDp     Height of the custom title bar in DP.
 * @param rightControlsWidthDp Total width of the right window controls (min/max/close) in DP.
 * @return JNI_TRUE on success, JNI_FALSE on failure.
 */
JNIEXPORT jboolean JNICALL
Java_org_wip_plugintoolkit_ui_titlebar_NativeDrag_initWindow(
    JNIEnv* env, jclass cls, jlong hwnd, jint titleBarHeightDp, jint rightControlsWidthDp)
{
    if (hwnd == 0) return JNI_FALSE;
    HWND hWnd = to_hwnd(hwnd);
    if (!is_owned_window(hWnd)) return JNI_FALSE;

    if (titleBarHeightDp > 0) {
        g_titleBarHeightDp = titleBarHeightDp;
    }
    if (rightControlsWidthDp > 0) {
        g_rightControlsWidthDp = rightControlsWidthDp;
    }

    {
        std::lock_guard<std::recursive_mutex> lock(g_configMutex);
        auto& cfg = g_windowConfigs[hWnd];
        if (titleBarHeightDp > 0) cfg.titleBarHeightDp = titleBarHeightDp;
        if (rightControlsWidthDp > 0) cfg.rightControlsWidthDp = rightControlsWidthDp;
    }

    // 1. Hook top-level window and all child windows (SunAwtCanvas) first
    hookWindow(hWnd, false);
    hookAllChildren(hWnd);

    // 2. Configure overlapped window style: clear WS_POPUP and WS_SYSMENU so DWM collapses
    //    legacy native caption button bounds and enables Windows 11 Snap Layouts when floating,
    //    while retaining WS_THICKFRAME | WS_CAPTION | WS_MAXIMIZEBOX | WS_MINIMIZEBOX.
    LONG_PTR style = GetWindowLongPtr(hWnd, GWL_STYLE);
    style &= ~static_cast<LONG_PTR>(WS_POPUP | WS_SYSMENU);
    style |= (WS_THICKFRAME | WS_CAPTION | WS_MAXIMIZEBOX | WS_MINIMIZEBOX);
    SetWindowLongPtr(hWnd, GWL_STYLE, style);

    // 3. Configure DWM frame extension & Windows 11 attributes
    MARGINS margins = {0, -1, 0, -1};
    DwmExtendFrameIntoClientArea(hWnd, &margins);

    DWM_WINDOW_CORNER_PREFERENCE pref = DWMWCP_ROUND;
    DwmSetWindowAttribute(hWnd, DWMWA_WINDOW_CORNER_PREFERENCE, &pref, sizeof(pref));

    DWORD captionNone = DWMWA_COLOR_NONE;
    DwmSetWindowAttribute(hWnd, DWMWA_CAPTION_COLOR, &captionNone, sizeof(captionNone));

    DWORD backdropMain = 2; // DWMSBT_MAINWINDOW
    DwmSetWindowAttribute(hWnd, DWMWA_SYSTEMBACKDROP_TYPE, &backdropMain, sizeof(backdropMain));

    // 4. Inform Windows that the window frame changed (triggers WM_NCCALCSIZE)
    SetWindowPos(hWnd, NULL, 0, 0, 0, 0,
                 SWP_NOMOVE | SWP_NOSIZE | SWP_NOZORDER | SWP_NOACTIVATE | SWP_FRAMECHANGED);

    return JNI_TRUE;
}

/**
 * Sets the Maximize/Restore button bounds in physical client pixels for Windows 11 Snap Layouts (HTMAXBUTTON).
 * Passing widthPx <= 0 or heightPx <= 0 clears the registered maximize button region.
 */
JNIEXPORT jboolean JNICALL
Java_org_wip_plugintoolkit_ui_titlebar_NativeDrag_setMaximizeButtonRect(
    JNIEnv* env, jclass cls, jlong hwnd, jint xPx, jint yPx, jint widthPx, jint heightPx)
{
    if (hwnd == 0) return JNI_FALSE;
    HWND hWnd = to_hwnd(hwnd);
    if (!is_owned_window(hWnd)) return JNI_FALSE;
    {
        std::lock_guard<std::recursive_mutex> lock(g_configMutex);
        auto& cfg = g_windowConfigs[hWnd];
        if (widthPx > 0 && heightPx > 0) {
            cfg.hasMaximizeButtonRect = true;
            cfg.maximizeButtonRect = { xPx, yPx, widthPx, heightPx };
        } else {
            cfg.hasMaximizeButtonRect = false;
            cfg.maximizeButtonRect = { 0, 0, 0, 0 };
        }
    }
    return JNI_TRUE;
}

/**
 * Sets the left offset of the draggable title bar in DP.
 * Any area to the left of this offset is treated as HTCLIENT.
 */
JNIEXPORT jboolean JNICALL
Java_org_wip_plugintoolkit_ui_titlebar_NativeDrag_setLeftOffset(
    JNIEnv* env, jclass cls, jlong hwnd, jint leftOffsetDp)
{
    if (hwnd == 0) return JNI_FALSE;
    HWND hWnd = to_hwnd(hwnd);
    if (!is_owned_window(hWnd)) return JNI_FALSE;
    {
        std::lock_guard<std::recursive_mutex> lock(g_configMutex);
        g_windowConfigs[hWnd].leftOffsetDp = leftOffsetDp;
    }
    return JNI_TRUE;
}

/**
 * Sets the non-draggable (interactive) exclusion rectangles in DP.
 * Points inside these rectangles will return HTCLIENT so Compose handles interaction.
 *
 * @param rectsArray Flat array of [x, y, width, height, x, y, width, height, ...] in DP.
 */
JNIEXPORT jboolean JNICALL
Java_org_wip_plugintoolkit_ui_titlebar_NativeDrag_setNonDraggableRects(
    JNIEnv* env, jclass cls, jlong hwnd, jintArray rectsArray)
{
    if (hwnd == 0) return JNI_FALSE;
    HWND hWnd = to_hwnd(hwnd);
    if (!is_owned_window(hWnd)) return JNI_FALSE;

    std::vector<TitleBarRect> rects;
    if (rectsArray != nullptr) {
        jsize len = env->GetArrayLength(rectsArray);
        if (len % 4 == 0) {
            jint* elements = env->GetIntArrayElements(rectsArray, nullptr);
            if (elements) {
                rects.reserve(len / 4);
                for (jsize i = 0; i < len; i += 4) {
                    rects.push_back({ elements[i], elements[i + 1], elements[i + 2], elements[i + 3] });
                }
                env->ReleaseIntArrayElements(rectsArray, elements, JNI_ABORT);
            }
        }
    }

    {
        std::lock_guard<std::recursive_mutex> lock(g_configMutex);
        g_windowConfigs[hWnd].nonDraggableRects = std::move(rects);
    }
    return JNI_TRUE;
}

/**
 * Sets explicit draggable rectangles in DP.
 * When set (non-empty), ONLY points within these rectangles return HTCAPTION.
 *
 * @param rectsArray Flat array of [x, y, width, height, ...] in DP.
 */
JNIEXPORT jboolean JNICALL
Java_org_wip_plugintoolkit_ui_titlebar_NativeDrag_setDraggableRects(
    JNIEnv* env, jclass cls, jlong hwnd, jintArray rectsArray)
{
    if (hwnd == 0) return JNI_FALSE;
    HWND hWnd = to_hwnd(hwnd);
    if (!is_owned_window(hWnd)) return JNI_FALSE;

    std::vector<TitleBarRect> rects;
    if (rectsArray != nullptr) {
        jsize len = env->GetArrayLength(rectsArray);
        if (len % 4 == 0) {
            jint* elements = env->GetIntArrayElements(rectsArray, nullptr);
            if (elements) {
                rects.reserve(len / 4);
                for (jsize i = 0; i < len; i += 4) {
                    rects.push_back({ elements[i], elements[i + 1], elements[i + 2], elements[i + 3] });
                }
                env->ReleaseIntArrayElements(rectsArray, elements, JNI_ABORT);
            }
        }
    }

    {
        std::lock_guard<std::recursive_mutex> lock(g_configMutex);
        g_windowConfigs[hWnd].draggableRects = std::move(rects);
    }
    return JNI_TRUE;
}

/**
 * Initiates the native OS interactive window move loop (Aero Snap enabled).
 * Calls ReleaseCapture() followed by DefWindowProc(hWnd, WM_SYSCOMMAND, 0xF012, 0),
 * directly entering Win32's TrackMoveSize modal move loop without AWT interference.
 *
 * @param hwnd  Raw Win32 HWND as jlong.
 * @return JNI_TRUE on success, JNI_FALSE on failure.
 */
JNIEXPORT jboolean JNICALL
Java_org_wip_plugintoolkit_ui_titlebar_NativeDrag_startWindowMove(
    JNIEnv* env, jclass cls, jlong hwnd)
{
    if (hwnd == 0) return JNI_FALSE;
    HWND hWnd = to_hwnd(hwnd);
    if (!is_owned_window(hWnd)) return JNI_FALSE;

    // Release mouse capture so Windows OS move loop can capture and track the cursor
    ReleaseCapture();

    // Directly trigger DefWindowProc interactive move
    DefWindowProc(hWnd, WM_SYSCOMMAND, 0xF012, 0);
    return JNI_TRUE;
}

/**
 * Enables DWM drop shadow for an undecorated AWT window.
 * @param hwnd  Raw Win32 HWND as jlong.
 */
JNIEXPORT void JNICALL
Java_org_wip_plugintoolkit_ui_titlebar_NativeDrag_enableDropShadow(
    JNIEnv* env, jclass cls, jlong hwnd)
{
    if (hwnd == 0) return;
    HWND hWnd = to_hwnd(hwnd);
    if (!is_owned_window(hWnd)) return;
    MARGINS margins = {1, 1, 1, 1};
    DwmExtendFrameIntoClientArea(hWnd, &margins);
}

/**
 * Enables Windows 11 rounded corners (DWMWCP_ROUND) for the window.
 * @param hwnd  Raw Win32 HWND as jlong.
 */
JNIEXPORT void JNICALL
Java_org_wip_plugintoolkit_ui_titlebar_NativeDrag_enableRoundedCorners(
    JNIEnv* env, jclass cls, jlong hwnd)
{
    if (hwnd == 0) return;
    HWND hWnd = to_hwnd(hwnd);
    if (!is_owned_window(hWnd)) return;
    DWM_WINDOW_CORNER_PREFERENCE pref = DWMWCP_ROUND;
    DwmSetWindowAttribute(hWnd, DWMWA_WINDOW_CORNER_PREFERENCE, &pref, sizeof(pref));
}

} // extern "C"
