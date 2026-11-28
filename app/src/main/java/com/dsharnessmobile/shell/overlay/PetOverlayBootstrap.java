package com.dsharnessmobile.shell.overlay;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.provider.Settings;
import android.util.Log;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Activity 侧的悬浮窗引导与启动入口。
 *
 * <p>集成点（kelai141/dsh-mobile-apk tag v0.15.0-preview）：
 * DSH 没有单独的 “engine ready” 回调；引擎可达后的统一展示汇合点是
 * {@code MainActivity.showWeb()}（MainActivity.kt:428），它由
 * {@code EngineStartFlow} 的三条成功路径调用：
 * EngineStartFlow.kt:833（探到引擎已在跑 + 快照新鲜）、
 * EngineStartFlow.kt:1205（本次启动轮询到 running）与
 * EngineStartFlow.kt:90（前台监控拿到真实 HTTP 应答）。
 * 因此本项目把 {@link #ensureRunning(Activity)} 挂在 showWeb() 末尾，覆盖全部成功路径。
 *
 * <p>权限：没有“显示在其他应用上层”时跳系统设置页；本进程只自动跳一次，避免每次 showWeb()
 * 都打断用户（用户授权后下一次 showWeb/回前台再启动服务）。
 */
public final class PetOverlayBootstrap {

    private static final String TAG = "PetOverlayBootstrap";

    /** 本进程只自动引导一次；进程重启后重新允许一次。 */
    private static final AtomicBoolean PROMPTED_THIS_PROCESS = new AtomicBoolean(false);

    private PetOverlayBootstrap() {}

    /**
     * 引擎页面已确认可达后调用：有权限就拉起悬浮窗服务，没权限就跳系统授权页。
     * 幂等：窗口服务重复 start 不会重复建窗口；设置页每次进程生命周期最多自动跳一次。
     */
    public static void ensureRunning(Activity activity) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        if (PetOverlayService.canDrawOverlays(activity)) {
            PetOverlayService.start(activity);
            return;
        }
        if (!PROMPTED_THIS_PROCESS.compareAndSet(false, true)) return;
        try {
            Intent intent = new Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:" + activity.getPackageName()));
            activity.startActivity(intent);
        } catch (Throwable error) {
            Log.w(TAG, "overlay settings page unavailable", error);
            try {
                activity.startActivity(new Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:" + activity.getPackageName())));
            } catch (Throwable ignored) {
                /* 厂商 ROM 两者都不可用时静默放弃，不阻塞引擎页面。 */
            }
        }
    }
}
