package com.dsharnessmobile.shell.overlay;

import android.content.Context;
import android.graphics.Insets;
import android.graphics.Rect;
import android.os.Build;
import android.util.DisplayMetrics;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.WindowMetrics;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * pet-overlay 文件契约 v1 的最小宿主实现辅助类。
 *
 * <p>插件侧（dsh-bigfish-overlay）写：
 * <pre>{@code
 * /sdcard/.dsh-phone/pet-overlay.json
 * { "v": 1, "enabled": true, "baseUrl": "http://127.0.0.1:4145/dsh-bigfish-overlay/overlay.html",
 *   "windows": [ { "id": "auto", "url": "...", "anchor": "bottom-right",
 *                  "marginX": 24, "marginY": 120, "x": 640, "y": 900 } ],
 *   "gen": 2, "ts": 1795830308830 }
 * }</pre>
 *
 * <p>宿主回写：
 * <pre>{@code
 * /sdcard/.dsh-phone/pet-overlay.state.json
 * { "v": 1, "gen": 2, "applied": true, "error": null,
 *   "screen": { "w": 1440, "h": 3168, "top": 0, "bottom": 0, "density": 3.5 },
 *   "windows": [ { "id": "auto", "x": 640, "y": 900, "w": 420, "h": 420 } ],
 *   "ts": 1795830310000 }
 * }</pre>
 *
 * <p>插件每 2 秒读一次状态文件，把 {@code windows[0].x/y/w/h} 与 {@code screen.density}
 * 折算成窗口大小/位置保存到自己的配置，下次启动时写回请求文件。
 */
public final class PetOverlayContract {

    /** 与 dsh-pet-android /docs/HOST-CONTRACT.md 一致的共享通道目录。 */
    public static final String CHANNEL_DIR = "/sdcard/.dsh-phone";
    public static final String REQUEST_FILE = CHANNEL_DIR + "/pet-overlay.json";
    public static final String STATE_FILE = CHANNEL_DIR + "/pet-overlay.state.json";

    /** 默认窗口边长（CSS px）；请求 URL 的 ?size= 覆盖它。 */
    public static final int DEFAULT_SIZE_CSS = 150;

    private PetOverlayContract() {}

    /** 屏幕物理像素信息，回写进状态文件的 screen 字段。 */
    public static final class ScreenInfo {
        public final int w;
        public final int h;
        public final int top;
        public final int bottom;
        public final float density;

        ScreenInfo(int w, int h, int top, int bottom, float density) {
            this.w = w;
            this.h = h;
            this.top = top;
            this.bottom = bottom;
            this.density = density;
        }

        public JSONObject toJson() throws Exception {
            JSONObject o = new JSONObject();
            o.put("w", w);
            o.put("h", h);
            o.put("top", top);
            o.put("bottom", bottom);
            o.put("density", density);
            return o;
        }
    }

    public static ScreenInfo screenInfo(Context context) {
        WindowManager wm = (WindowManager) context.getSystemService(Context.WINDOW_SERVICE);
        DisplayMetrics dm = context.getResources().getDisplayMetrics();
        int w;
        int h;
        int top = 0;
        int bottom = 0;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && wm != null) {
            WindowMetrics metrics = wm.getCurrentWindowMetrics();
            Rect bounds = metrics.getBounds();
            w = bounds.width();
            h = bounds.height();
            WindowInsets insets = metrics.getWindowInsets();
            Insets bars = insets.getInsetsIgnoringVisibility(
                    WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            top = bars.top;
            bottom = bars.bottom;
        } else if (wm != null) {
            DisplayMetrics real = new DisplayMetrics();
            //noinspection deprecation
            wm.getDefaultDisplay().getRealMetrics(real);
            w = real.widthPixels;
            h = real.heightPixels;
        } else {
            w = dm.widthPixels;
            h = dm.heightPixels;
        }
        return new ScreenInfo(w, h, top, bottom, dm.density);
    }

    public static boolean channelReady() {
        return new File(CHANNEL_DIR).isDirectory();
    }

    /** 读取请求文件；不存在/解析失败返回 null。 */
    public static JSONObject readRequest() {
        return readJson(new File(REQUEST_FILE));
    }

    public static JSONObject readJson(File file) {
        try (FileInputStream in = new FileInputStream(file)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return new JSONObject(out.toString(StandardCharsets.UTF_8.name()));
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** 原子写状态文件（先写 .tmp 再 rename，宿主与插件都按完整快照读取）。 */
    public static boolean writeState(JSONObject state) {
        File tmp = new File(STATE_FILE + ".tmp");
        File target = new File(STATE_FILE);
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(state.toString().getBytes(StandardCharsets.UTF_8));
            out.write('\n');
            out.getFD().sync();
        } catch (Throwable error) {
            tmp.delete();
            return false;
        }
        if (!tmp.renameTo(target)) {
            // rename 在 FAT/exFAT 共享目录上偶尔失败，退化为直接覆盖写。
            try (FileOutputStream out = new FileOutputStream(target)) {
                out.write(state.toString().getBytes(StandardCharsets.UTF_8));
                out.write('\n');
            } catch (IOException ignored) {
                tmp.delete();
                return false;
            }
        }
        return true;
    }

    /** 状态文件的最小构造器；gen 单调递增由调用方维护。 */
    public static JSONObject state(long gen, boolean applied, String error, ScreenInfo screen) throws Exception {
        JSONObject o = new JSONObject();
        o.put("v", 1);
        o.put("gen", gen);
        o.put("applied", applied);
        o.put("error", error == null ? JSONObject.NULL : error);
        if (screen != null) o.put("screen", screen.toJson());
        else o.put("screen", JSONObject.NULL);
        o.put("windows", new JSONArray());
        o.put("ts", System.currentTimeMillis());
        return o;
    }

    /**
     * 从窗口 URL 里取 CSS 边长（?size=120），乘 density 得到宿主窗口的物理像素边长。
     * 取不到时回落到 {@link #DEFAULT_SIZE_CSS}。
     */
    public static int sizePxFromUrl(String url, float density) {
        int css = DEFAULT_SIZE_CSS;
        try {
            if (url != null) {
                int q = url.indexOf('?');
                if (q >= 0) {
                    for (String pair : url.substring(q + 1).split("&")) {
                        int eq = pair.indexOf('=');
                        if (eq <= 0) continue;
                        if (!"size".equals(pair.substring(0, eq))) continue;
                        css = (int) Math.round(Double.parseDouble(pair.substring(eq + 1)));
                        break;
                    }
                }
            }
        } catch (Throwable ignored) {
            css = DEFAULT_SIZE_CSS;
        }
        css = Math.max(48, Math.min(600, css));
        return Math.round(css * Math.max(1f, density));
    }
}
