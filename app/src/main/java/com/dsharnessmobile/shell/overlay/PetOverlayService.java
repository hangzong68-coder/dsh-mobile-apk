package com.dsharnessmobile.shell.overlay;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * pet-overlay 文件契约 v1 的宿主窗口服务。
 *
 * <p>职责：
 * <ol>
 *   <li>轮询 {@code /sdcard/.dsh-phone/pet-overlay.json}（插件写，内容变化才写）；</li>
 *   <li>按 {@code windows[]} 创建/更新/销毁透明 WebView 悬浮窗（{@link PetOverlayWindow}）；</li>
 *   <li>把 {@code applied / screen / windows[x,y,w,h]} 原子回写到
 *       {@code /sdcard/.dsh-phone/pet-overlay.state.json}（插件读回并保存窗口大小/位置）。</li>
 * </ol>
 *
 * <p>本轮新增两条约束：
 * <ul>
 *   <li><b>拖动保护</b>：窗口在最近 3 秒内被用户拖动过时，{@code applyRequest} 忽略请求文件里的
 *       x/y，只更新 URL/尺寸等其它字段——否则插件每 2 秒回发的旧坐标会把窗口弹回去。</li>
 *   <li><b>状态回写不在主线程</b>：主线程只做窗口快照 JSON，序列化与落盘（含 fsync）全部交给
 *       单线程 {@code stateExecutor}，并且同一时刻最多一次写盘，避免拖动时卡 UI。</li>
 * </ul>
 *
 * <p>权限：需要 {@code android.permission.SYSTEM_ALERT_WINDOW}，由用户手动授予；服务启动时用
 * {@link Settings#canDrawOverlays(Context)} 检查，未授权就写回 error 状态并停止。
 * 本服务不申请权限、不探测权限；引导跳转由 {@link PetOverlayBootstrap} 在 Activity 侧完成。
 */
public final class PetOverlayService extends Service {

    private static final String TAG = "PetOverlayService";
    private static final String CHANNEL_ID = "dsh_pet_overlay";
    private static final int NOTIFICATION_ID = 0xB1F;

    /** 拖动后保护期：这段时间内忽略请求文件里的 x/y（与插件 2s 同步周期配合）。 */
    private static final long DRAG_PROTECT_MS = 3000L;

    /** 插件侧同步周期为 2s，宿主用同样节奏轮询请求文件。 */
    private static final long POLL_MS = 2000L;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final Map<String, PetOverlayWindow> windows = new HashMap<>();
    private final AtomicLong stateGen = new AtomicLong();

    private ScheduledExecutorService poller;
    private ExecutorService stateExecutor;
    private volatile boolean destroyed;
    private String lastRequestText = "";
    private PetOverlayContract.ScreenInfo lastScreen;

    /** 由 Activity/Application 调用；Android 8+ 走 startForegroundService。 */
    public static void start(Context context) {
        Intent intent = new Intent(context, PetOverlayService.class);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent);
            } else {
                context.startService(intent);
            }
        } catch (Throwable error) {
            Log.w(TAG, "start service failed", error);
        }
    }

    public static void stop(Context context) {
        context.stopService(new Intent(context, PetOverlayService.class));
    }

    public static boolean canDrawOverlays(Context context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true;
        return Settings.canDrawOverlays(context);
    }

    @Override
    public void onCreate() {
        super.onCreate();
        destroyed = false;
        createNotificationChannel();
        ThreadFactory factory = runnable -> {
            Thread thread = new Thread(runnable, "pet-overlay-state");
            thread.setDaemon(true);
            return thread;
        };
        stateExecutor = Executors.newSingleThreadExecutor(factory);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        startForegroundCompat();
        if (!canDrawOverlays(this)) {
            reportState(false, "SYSTEM_ALERT_WINDOW is not granted");
            stopSelf();
            return START_NOT_STICKY;
        }
        if (!PetOverlayContract.channelReady()) {
            reportState(false, "channel dir missing: " + PetOverlayContract.CHANNEL_DIR);
            stopSelf();
            return START_NOT_STICKY;
        }
        startPolling();
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        destroyed = true;
        stopPolling();
        for (PetOverlayWindow window : windows.values()) window.destroy();
        windows.clear();
        ExecutorService executor = stateExecutor;
        if (executor != null) executor.shutdownNow();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    /* ─────────────────────────── 轮询与窗口同步 ─────────────────────────── */

    private void startPolling() {
        if (poller != null) return;
        poller = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "pet-overlay-poller");
            thread.setDaemon(true);
            return thread;
        });
        poller.scheduleWithFixedDelay(this::tick, 0L, POLL_MS, TimeUnit.MILLISECONDS);
    }

    private void stopPolling() {
        if (poller != null) {
            poller.shutdownNow();
            poller = null;
        }
    }

    /** 后台线程：读请求文件 → 主线程应用。 */
    private void tick() {
        if (destroyed) return;
        try {
            File file = new File(PetOverlayContract.REQUEST_FILE);
            if (!file.exists()) return;
            String text = readText(file);
            if (text == null || text.isEmpty()) return;
            if (text.equals(lastRequestText)) return;
            lastRequestText = text;
            JSONObject request = new JSONObject(text);
            main.post(() -> {
                if (!destroyed) applyRequest(request);
            });
        } catch (Throwable error) {
            Log.w(TAG, "poll failed", error);
        }
    }

    private static String readText(File file) {
        try (java.io.FileInputStream in = new java.io.FileInputStream(file)) {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) > 0) out.write(buffer, 0, read);
            return out.toString(java.nio.charset.StandardCharsets.UTF_8.name());
        } catch (Throwable error) {
            return null;
        }
    }

    private void applyRequest(JSONObject request) {
        boolean enabled = request.optBoolean("enabled", true);
        JSONArray entries = request.optJSONArray("windows");
        if (!enabled || entries == null || entries.length() == 0) {
            removeAllWindows();
            reportState(false, null);
            return;
        }

        PetOverlayContract.ScreenInfo screen = PetOverlayContract.screenInfo(this);
        lastScreen = screen;
        Map<String, Boolean> seen = new HashMap<>();
        for (int i = 0; i < entries.length(); i++) {
            JSONObject entry = entries.optJSONObject(i);
            if (entry == null) continue;
            String id = entry.optString("id", "auto");
            seen.put(id, Boolean.TRUE);
            String url = entry.optString("url", "");
            if (url.isEmpty()) url = request.optString("baseUrl", "");
            if (url.isEmpty()) continue;
            String anchor = entry.optString("anchor", "bottom-right");
            int marginX = Math.round((float) entry.optDouble("marginX", 24));
            int marginY = Math.round((float) entry.optDouble("marginY", 120));
            int sizePx = PetOverlayContract.sizePxFromUrl(url, screen.density);
            Integer x = entry.has("x") && !entry.isNull("x") ? entry.optInt("x") : null;
            Integer y = entry.has("y") && !entry.isNull("y") ? entry.optInt("y") : null;

            PetOverlayWindow window = windows.get(id);
            if (window == null) {
                window = new PetOverlayWindow(this, id, this::onWindowGeometryChanged);
                windows.put(id, window);
            }
            // 最近 3 秒被拖动过：忽略请求里的位置，保留窗口当前位置，防止插件 2s 同步把窗口弹回。
            if (window.isShown() && window.lastUserMoveAt() > 0
                    && System.currentTimeMillis() - window.lastUserMoveAt() < DRAG_PROTECT_MS) {
                x = window.x();
                y = window.y();
            }
            window.show(url, x, y, sizePx, sizePx, anchor, marginX, marginY);
        }

        // 请求里已经没有的窗口：关掉。
        Iterator<Map.Entry<String, PetOverlayWindow>> iterator = windows.entrySet().iterator();
        while (iterator.hasNext()) {
            Map.Entry<String, PetOverlayWindow> entry = iterator.next();
            if (seen.containsKey(entry.getKey())) continue;
            entry.getValue().destroy();
            iterator.remove();
        }
        reportState(true, null);
    }

    private void removeAllWindows() {
        for (PetOverlayWindow window : windows.values()) window.destroy();
        windows.clear();
    }

    private void onWindowGeometryChanged() {
        if (destroyed) return;
        reportState(!windows.isEmpty(), null);
    }

    /* ─────────────────────────── 状态回写（后台线程） ─────────────────────────── */

    /**
     * 主线程只创建“快照”，真正的序列化 + fsync 交给 stateExecutor。
     * 若上一份还没写完，执行器队列按提交顺序写，最终状态必然是最后一份。
     */
    private void reportState(boolean applied, String error) {
        if (destroyed) return;
        final JSONObject state;
        try {
            PetOverlayContract.ScreenInfo screen = lastScreen != null
                    ? lastScreen
                    : PetOverlayContract.screenInfo(this);
            state = PetOverlayContract.state(stateGen.incrementAndGet(), applied, error, screen);
            JSONArray array = state.getJSONArray("windows");
            for (PetOverlayWindow window : windows.values()) {
                JSONObject item = new JSONObject();
                item.put("id", window.id());
                item.put("x", window.x());
                item.put("y", window.y());
                item.put("w", window.width());
                item.put("h", window.height());
                array.put(item);
            }
        } catch (Throwable snapshotError) {
            Log.w(TAG, "build state snapshot failed", snapshotError);
            return;
        }
        submitStateWrite(state);
    }

    private void submitStateWrite(JSONObject state) {
        ExecutorService executor = stateExecutor;
        if (executor == null || destroyed) return;
        try {
            executor.execute(() -> {
                if (destroyed) return;
                try {
                    PetOverlayContract.writeState(state);
                } catch (Throwable error) {
                    Log.w(TAG, "write state failed", error);
                }
            });
        } catch (RejectedExecutionException ignored) {
            /* 服务正在销毁：最后一份状态不是必须的。 */
        }
    }

    /* ─────────────────────────── 前台通知 ─────────────────────────── */

    private void startForegroundCompat() {
        try {
            Notification.Builder builder = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                    ? new Notification.Builder(this, CHANNEL_ID)
                    : new Notification.Builder(this);
            builder.setContentTitle("大肥鱼悬浮窗 · Bigfish overlay")
                    .setContentText("桌面悬浮窗运行中 · Desktop overlay running")
                    .setSmallIcon(android.R.drawable.stat_notify_more)
                    .setOngoing(true);
            Notification notification = builder.build();
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(NOTIFICATION_ID, notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            } else {
                startForeground(NOTIFICATION_ID, notification);
            }
        } catch (Throwable error) {
            Log.w(TAG, "startForeground failed", error);
        }
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        NotificationManager manager = getSystemService(NotificationManager.class);
        if (manager == null) return;
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID, "桌面悬浮窗 · Bigfish overlay", NotificationManager.IMPORTANCE_MIN);
        channel.setShowBadge(false);
        manager.createNotificationChannel(channel);
    }
}
