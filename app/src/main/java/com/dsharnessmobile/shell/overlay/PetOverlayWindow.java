package com.dsharnessmobile.shell.overlay;

import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import com.dsharnessmobile.shell.EngineAuth;

import org.json.JSONObject;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

/**
 * 一个透明 WebView 悬浮窗。
 *
 * <p>窗口类型 {@link WindowManager.LayoutParams#TYPE_APPLICATION_OVERLAY}，
 * 半透明像素格式、不可聚焦但可触摸。
 *
 * <p>三个由本轮任务引入的行为：
 * <ol>
 *   <li><b>几何变化防抖</b>：{@code moveTo}/{@code resize}/首次显示都不直接通知
 *       {@link Listener}，而是 300ms 内合并成一次回调（停止移动后才回写状态文件），
 *       避免拖动时每帧都写盘、也避免插件拿到中间坐标。</li>
 *   <li><b>拖动时间戳</b>：只有 {@code moveTo}（用户拖动）更新
 *       {@link #lastUserMoveAt()}；{@code PetOverlayService} 用它在 3 秒内忽略
 *      请求文件里的旧 x/y，防止拖动时被陈旧位置弹回。</li>
 *   <li><b>面板可聚焦</b>：页面调用 {@code DshOverlayHost.setFocusMode(true)} 时临时去掉
 *       {@code FLAG_NOT_FOCUSABLE}、允许输入法，让内嵌的 DSH 面板能直接打字；收起面板后
 *       恢复不可聚焦的桌宠窗口（BACK 键转给页面收起面板）。</li>
 *   <li><b>cookie 读取走壳现有鉴权类</b>：{@link EngineAuth#cookie(Context)}（Kotlin
 *      object，Java 侧为 {@code EngineAuth.INSTANCE}）优先；返回 null 时在后台线程调用
 *      {@link EngineAuth#refresh(Context)}（源码注释要求不得在主线程调用，含同步 HTTP），
 *      仍失败才回落读取与 EngineAuth 同源的 SharedPreferences。取 cookie 与
 *      {@code loadUrl} 都不依赖主线程 fsync。</li>
 * </ol>
 */
final class PetOverlayWindow {

    private static final String TAG = "PetOverlayWindow";

    /** 几何变化合并窗口：停止移动 300ms 后才通知宿主写状态。 */
    private static final long GEOMETRY_DEBOUNCE_MS = 300L;

    interface Listener {
        /** 窗口位置/尺寸稳定后回调，宿主据此刷新 pet-overlay.state.json。 */
        void onGeometryChanged();
    }

    private final Context context;
    private final String id;
    private final WindowManager windowManager;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Listener listener;
    private final ExecutorService cookieExecutor;

    private volatile WebView webView;
    private volatile WindowManager.LayoutParams params;
    private String loadedUrl;

    /** 最近一次用户拖动窗口的时间（epoch ms）；0 = 从未拖动。 */
    private volatile long lastUserMoveAt;

    /* ── 原生拖动（本轮要求：不依赖页面 screenX/clientX，由宿主 OnTouchListener 处理） ── */
    /** 16dp 触摸 slop：未超过它视为点击，交给 WebView 页面处理。 */
    private final float dragSlopPx;
    private boolean touchDragging;
    /** 菜单打开时由页面关掉原生拖动，避免滑块/按钮手势被窗口拖动吞掉。 */
    private volatile boolean dragEnabled = true;
    /** 面板模式：可聚焦、可弹输入法（页面 setFocusMode 切换；默认 false = 桌宠不可聚焦）。 */
    private volatile boolean focusMode = false;
    private float touchDownRawX;
    private float touchDownRawY;
    private int dragStartX;
    private int dragStartY;

    /** 防抖后的几何通知：主线程执行，300ms 内重复调度只保留最后一次。 */
    private final Runnable geometryNotifier = new Runnable() {
        @Override
        public void run() {
            Listener current = listener;
            if (current != null) current.onGeometryChanged();
        }
    };

    PetOverlayWindow(Context context, String id, Listener listener) {
        this.context = context.getApplicationContext();
        this.id = id;
        this.listener = listener;
        this.windowManager = (WindowManager) this.context.getSystemService(Context.WINDOW_SERVICE);
        ThreadFactory factory = runnable -> {
            Thread thread = new Thread(runnable, "pet-overlay-cookie");
            thread.setDaemon(true);
            return thread;
        };
        this.cookieExecutor = Executors.newSingleThreadExecutor(factory);
        this.dragSlopPx = 16f * context.getResources().getDisplayMetrics().density;
    }

    String id() {
        return id;
    }

    int x() {
        return params == null ? 0 : params.x;
    }

    int y() {
        return params == null ? 0 : params.y;
    }

    int width() {
        return params == null ? 0 : params.width;
    }

    int height() {
        return params == null ? 0 : params.height;
    }

    long lastUserMoveAt() {
        return lastUserMoveAt;
    }

    boolean isShown() {
        WebView view = webView;
        return params != null && view != null && view.getParent() != null;
    }

    /**
     * 显示或更新窗口。
     *
     * @param url    要加载的页面（引擎上的 overlay.html，带 ?size=）
     * @param x      物理像素 x；null 由锚点计算
     * @param y      物理像素 y；null 由锚点计算
     * @param width  物理像素宽
     * @param height 物理像素高
     * @param anchor "bottom-right" 等
     * @param marginX 锚点边距（物理像素）
     * @param marginY 锚点边距（物理像素）
     */
    void show(String url, Integer x, Integer y, int width, int height,
              String anchor, int marginX, int marginY) {
        main.post(() -> {
            try {
                ensureWebView(width, height);
                PetOverlayContract.ScreenInfo screen = PetOverlayContract.screenInfo(context);
                int w = clamp(width, 1, Math.max(1, screen.w));
                int h = clamp(height, 1, Math.max(1, screen.h));
                int px = x != null ? x : anchorX(anchor, screen, w, marginX);
                int py = y != null ? y : anchorY(anchor, screen, h, marginY);
                px = clamp(px, 0, Math.max(0, screen.w - w));
                py = clamp(py, 0, Math.max(0, screen.h - h));
                params.width = w;
                params.height = h;
                params.x = px;
                params.y = py;
                if (webView.getParent() == null) {
                    windowManager.addView(webView, params);
                } else {
                    windowManager.updateViewLayout(webView, params);
                }
                if (url != null && !url.equals(loadedUrl)) {
                    loadedUrl = url;
                    loadWithEngineCookie(url);
                }
                scheduleGeometry();
            } catch (Throwable error) {
                Log.w(TAG, "show window " + id + " failed", error);
            }
        });
    }

    void destroy() {
        main.post(() -> {
            main.removeCallbacks(geometryNotifier);
            try {
                if (webView != null && webView.getParent() != null) windowManager.removeView(webView);
            } catch (Throwable ignored) {
                /* already detached */
            }
            try {
                if (webView != null) {
                    webView.removeJavascriptInterface("DshOverlayHost");
                    webView.destroy();
                }
            } catch (Throwable ignored) {
                /* WebView may be destroyed twice on teardown */
            }
            webView = null;
            params = null;
            loadedUrl = null;
            focusMode = false;
            cookieExecutor.shutdownNow();
        });
    }

    /* ─────────────────────────── 内部实现 ─────────────────────────── */

    /** 300ms 内多次几何变化合并为一次通知（主线程）。 */
    private void scheduleGeometry() {
        main.removeCallbacks(geometryNotifier);
        main.postDelayed(geometryNotifier, GEOMETRY_DEBOUNCE_MS);
    }

    private void ensureWebView(int width, int height) {
        if (webView != null) return;
        WebView view = new WebView(context);
        view.setBackgroundColor(Color.TRANSPARENT);
        view.setVerticalScrollBarEnabled(false);
        view.setHorizontalScrollBarEnabled(false);
        view.setOverScrollMode(View.OVER_SCROLL_NEVER);
        WebSettings settings = view.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setCacheMode(WebSettings.LOAD_NO_CACHE);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            settings.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        }
        view.setWebViewClient(new WebViewClient());
        view.addJavascriptInterface(new Bridge(), "DshOverlayHost");
        view.setOnTouchListener((v, event) -> handleDragTouch(event));
        view.setOnKeyListener((v, keyCode, event) -> handlePanelKey(keyCode, event));

        int type = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                : WindowManager.LayoutParams.TYPE_PHONE;
        int flags = windowFlags(false);
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                width, height, type, flags, PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.START;
        lp.setTitle("dsh-pet-overlay:" + id);
        params = lp;
        webView = view;
    }

    /** 窗口标志：默认不可聚焦（桌宠不吃按键、不弹输入法）；面板模式由 setFocusMode 切到可聚焦。 */
    private static int windowFlags(boolean focusable) {
        int flags = WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED;
        if (!focusable) flags |= WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE;
        return flags;
    }

    /**
     * 面板模式下的 BACK 键：转给页面 {@code window.__dshOverlayBack()}（收起 DSH 面板）。
     * 桌宠窗口不可聚焦，收不到按键，所以这里没有回归风险。
     */
    private boolean handlePanelKey(int keyCode, KeyEvent event) {
        if (!focusMode || keyCode != KeyEvent.KEYCODE_BACK || event.getAction() != KeyEvent.ACTION_UP) return false;
        WebView view = webView;
        if (view == null) return false;
        view.evaluateJavascript(
                "(function(){try{return (window.__dshOverlayBack&&window.__dshOverlayBack())||''}catch(e){return ''}})()",
                null);
        return true;
    }

    /**
     * 原生拖动。
     *
     * <p>规则（与需求一致）：
     * ACTION_DOWN 记录 rawX/rawY 与窗口当前 x/y，返回 false 让页面拿到 DOWN（保留点击）；
     * ACTION_MOVE 超过 16dp slop 才算拖动：此后用「起始窗口位置 + raw 位移」更新
     * params.x/y（按屏幕范围限位），updateViewLayout，同时给 WebView 发 ACTION_CANCEL
     * 终止页面手势，并返回 true 吞掉后续事件；
     * ACTION_UP 若发生过拖动，更新 lastUserMoveAt 并 scheduleGeometry() 落盘位置；
     * 未超过 slop 一律返回 false，点击互动仍由页面处理。
     */
    private boolean handleDragTouch(MotionEvent event) {
        WindowManager.LayoutParams lp = params;
        if (lp == null) return false;
        if (!dragEnabled) return false;
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                touchDownRawX = event.getRawX();
                touchDownRawY = event.getRawY();
                dragStartX = lp.x;
                dragStartY = lp.y;
                touchDragging = false;
                return false;
            case MotionEvent.ACTION_MOVE: {
                float dx = event.getRawX() - touchDownRawX;
                float dy = event.getRawY() - touchDownRawY;
                if (!touchDragging) {
                    if (Math.hypot(dx, dy) < dragSlopPx) return false;
                    touchDragging = true;
                    cancelWebTouch(event);
                }
                PetOverlayContract.ScreenInfo screen = PetOverlayContract.screenInfo(context);
                lp.x = clamp(dragStartX + Math.round(dx), 0, Math.max(0, screen.w - lp.width));
                lp.y = clamp(dragStartY + Math.round(dy), 0, Math.max(0, screen.h - lp.height));
                try {
                    windowManager.updateViewLayout(webView, lp);
                } catch (Throwable error) {
                    Log.w(TAG, "native drag update failed", error);
                }
                return true;
            }
            case MotionEvent.ACTION_UP:
                if (touchDragging) {
                    touchDragging = false;
                    lastUserMoveAt = System.currentTimeMillis();
                    scheduleGeometry();
                    return true;
                }
                return false;
            case MotionEvent.ACTION_CANCEL:
                touchDragging = false;
                return false;
            default:
                return false;
        }
    }

    /** 拖动开始后给 WebView 补一个 ACTION_CANCEL，终止页面已经收到的 DOWN 手势。 */
    private void cancelWebTouch(MotionEvent source) {
        WebView view = webView;
        if (view == null) return;
        try {
            MotionEvent cancel = MotionEvent.obtain(source);
            cancel.setAction(MotionEvent.ACTION_CANCEL);
            view.onTouchEvent(cancel);
            cancel.recycle();
        } catch (Throwable ignored) {
            /* 页面手势取消失败不影响窗口拖动 */
        }
    }

    /**
     * 引擎 localhost 鉴权 cookie：优先调用壳现有 {@code EngineAuth}。
     *
     * <p>源码依据（kelai141/dsh-mobile-apk tag v0.15.0-preview）：
     * <ul>
     *   <li>{@code EngineAuth.kt:46-47} —— SharedPreferences 名 {@code dsh_engine_auth}、键 {@code cookie}；</li>
     *   <li>{@code EngineAuth.kt:218-228} {@code cookie(Context)} —— 校验当前端点已确认、cookie 未过期；</li>
     *   <li>{@code EngineAuth.kt:284-293} {@code refresh(Context)} —— 令牌交换/凭据自铸，注释明确
     *       “禁止在主线程调用”（同步 HTTP，最长约 16s），所以这里放到 cookieExecutor 后台线程。</li>
     * </ul>
     * 本方法在后台线程执行完毕后再回主线程设置 CookieManager 并 loadUrl。
     */
    private void loadWithEngineCookie(String url) {
        if (cookieExecutor.isShutdown()) return;
        cookieExecutor.execute(() -> {
            String cookie = null;
            try {
                cookie = EngineAuth.INSTANCE.cookie(context);
            } catch (Throwable error) {
                Log.w(TAG, "EngineAuth.cookie failed", error);
            }
            if (cookie == null || cookie.isEmpty()) {
                try {
                    cookie = EngineAuth.INSTANCE.refresh(context);
                } catch (Throwable error) {
                    Log.w(TAG, "EngineAuth.refresh failed", error);
                }
            }
            if (cookie == null || cookie.isEmpty()) {
                // 与 EngineAuth 同源的最后兜底（源码 EngineAuth.kt:46-47）；不猜测其他位置。
                try {
                    cookie = context.getSharedPreferences("dsh_engine_auth", Context.MODE_PRIVATE)
                            .getString("cookie", null);
                } catch (Throwable error) {
                    Log.w(TAG, "engine cookie prefs fallback failed", error);
                }
            }
            final String finalCookie = cookie;
            main.post(() -> {
                WebView view = webView;
                if (view == null) return;
                if (finalCookie != null && !finalCookie.isEmpty()) {
                    try {
                        CookieManager manager = CookieManager.getInstance();
                        manager.setAcceptCookie(true);
                        manager.setCookie(originOf(url), finalCookie);
                        manager.flush();
                    } catch (Throwable error) {
                        Log.w(TAG, "set engine cookie failed", error);
                    }
                } else {
                    Log.w(TAG, "no engine cookie available for overlay page");
                }
                view.loadUrl(url);
            });
        });
    }

    private static String originOf(String url) {
        int scheme = url.indexOf("://");
        if (scheme < 0) return url;
        int path = url.indexOf('/', scheme + 3);
        return path < 0 ? url : url.substring(0, path);
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private static int anchorX(String anchor, PetOverlayContract.ScreenInfo screen, int w, int marginX) {
        if (anchor != null && anchor.endsWith("left")) return marginX;
        return screen.w - w - marginX;
    }

    private static int anchorY(String anchor, PetOverlayContract.ScreenInfo screen, int h, int marginY) {
        if (anchor != null && anchor.startsWith("top")) return screen.top + marginY;
        return screen.h - screen.bottom - h - marginY;
    }

    /** 注入到页面的 window.DshOverlayHost。 */
    private final class Bridge {

        /** 页面菜单打开时临时关闭原生拖动（滑块/按钮需要拿到触摸序列）。 */
        @JavascriptInterface
        public void setDragEnabled(boolean enabled) {
            dragEnabled = enabled;
        }

        /**
         * 面板模式：true = 可聚焦 + 允许输入法（悬浮窗内嵌的 DSH 面板可以直接打字）；
         * false = 恢复不可聚焦的桌宠窗口。旧页面不调用时保持默认，行为与之前一致。
         */
        @JavascriptInterface
        public void setFocusMode(boolean enabled) {
            main.post(() -> {
                WindowManager.LayoutParams lp = params;
                WebView view = webView;
                if (lp == null || view == null) return;
                focusMode = enabled;
                try {
                    lp.flags = windowFlags(enabled);
                    lp.softInputMode = enabled
                            ? (WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                                | WindowManager.LayoutParams.SOFT_INPUT_STATE_UNSPECIFIED)
                            : WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN;
                    if (enabled) {
                        view.setFocusable(true);
                        view.setFocusableInTouchMode(true);
                    } else {
                        InputMethodManager imm = (InputMethodManager) context.getSystemService(Context.INPUT_METHOD_SERVICE);
                        if (imm != null) imm.hideSoftInputFromWindow(view.getWindowToken(), 0);
                        view.clearFocus();
                    }
                    if (view.getParent() != null) windowManager.updateViewLayout(view, lp);
                    if (enabled) view.requestFocus();
                } catch (Throwable error) {
                    Log.w(TAG, "setFocusMode failed", error);
                }
            });
        }

        /** 宿主能力表：页面据此判断能否在面板内直接打字（旧壳没有这个方法）。 */
        @JavascriptInterface
        public String capabilities() {
            JSONObject json = new JSONObject();
            try {
                json.put("protocol", 2);
                json.put("focusMode", true);
                json.put("drag", true);
                json.put("openDsh", true);
            } catch (Throwable ignored) {
                /* JSONObject.put 不会失败，兜底 */
            }
            return json.toString();
        }

        /** 页面菜单“回到 DSH”：把宿主 App 带到前台；系统后台启动限制失败时静默。 */
        @JavascriptInterface
        public void openDsh() {
            try {
                Intent launch = context.getPackageManager().getLaunchIntentForPackage(context.getPackageName());
                if (launch == null) return;
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
                context.startActivity(launch);
            } catch (Throwable error) {
                Log.w(TAG, "openDsh failed", error);
            }
        }

        @JavascriptInterface
        public void moveTo(int x, int y) {
            lastUserMoveAt = System.currentTimeMillis();
            main.post(() -> {
                if (params == null) return;
                PetOverlayContract.ScreenInfo screen = PetOverlayContract.screenInfo(context);
                params.x = clamp(x, 0, Math.max(0, screen.w - params.width));
                params.y = clamp(y, 0, Math.max(0, screen.h - params.height));
                try {
                    windowManager.updateViewLayout(webView, params);
                } catch (Throwable error) {
                    Log.w(TAG, "moveTo failed", error);
                }
                scheduleGeometry();
            });
        }

        @JavascriptInterface
        public void resize(int width, int height) {
            main.post(() -> {
                if (params == null || width <= 0 || height <= 0) return;
                PetOverlayContract.ScreenInfo screen = PetOverlayContract.screenInfo(context);
                params.width = clamp(width, 1, screen.w);
                params.height = clamp(height, 1, screen.h);
                params.x = clamp(params.x, 0, Math.max(0, screen.w - params.width));
                params.y = clamp(params.y, 0, Math.max(0, screen.h - params.height));
                try {
                    windowManager.updateViewLayout(webView, params);
                } catch (Throwable error) {
                    Log.w(TAG, "resize failed", error);
                }
                scheduleGeometry();
            });
        }

        /** 当前窗口位置/尺寸（物理像素），供页面拖动时以宿主真实位置为基准。 */
        @JavascriptInterface
        public String position() {
            WindowManager.LayoutParams lp = params;
            if (lp == null) return "{\"x\":0,\"y\":0,\"w\":0,\"h\":0}";
            try {
                JSONObject json = new JSONObject();
                json.put("x", lp.x);
                json.put("y", lp.y);
                json.put("w", lp.width);
                json.put("h", lp.height);
                return json.toString();
            } catch (Throwable error) {
                return "{\"x\":0,\"y\":0,\"w\":0,\"h\":0}";
            }
        }

        @JavascriptInterface
        public String screen() {
            PetOverlayContract.ScreenInfo screen = PetOverlayContract.screenInfo(context);
            return "{\"w\":" + screen.w + ",\"h\":" + screen.h
                    + ",\"top\":" + screen.top + ",\"bottom\":" + screen.bottom
                    + ",\"density\":" + screen.density + "}";
        }
    }
}
