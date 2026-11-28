# dsh-bigfish-overlay 宿主补丁（本地试探分支，未推送）

基于 `kelai141/dsh-mobile-apk` tag `v0.15.0-preview`（commit `5a0e302`）的本地改动。
目标：让 DSH 壳读取插件写的 `/sdcard/.dsh-phone/pet-overlay.json`，建透明 WebView
悬浮窗，并回写 `pet-overlay.state.json`（host contract v1）。

## 源码事实（读代码得到，非猜测）

| 事项 | 文件:行号 | 事实 |
|---|---|---|
| 引擎鉴权 cookie 存储 | `app/src/main/java/com/dsharnessmobile/shell/EngineAuth.kt:46-47` | SharedPreferences 名 `dsh_engine_auth`，键 `cookie`（与旧 host-patch 的猜测一致，但读取方式应走 EngineAuth） |
| cookie 读取入口 | `EngineAuth.kt:218-228` | `fun cookie(context): String?`：要求 `EngineEndpoint.confirmed` 且 cookie 未过期 |
| cookie 刷新入口 | `EngineAuth.kt:293-330`（`refresh`）、`301-330`（`internal refresh(force)`） | P0 用 `engine.log` 的 launch token 交换 303 Set-Cookie；P1 用 `.credentials.yaml` 自铸；注释明确“禁止在主线程调用”（同步 HTTP，最长约 16s） |
| 引擎就绪判定 | `app/src/main/java/com/dsharnessmobile/shell/EngineStartFlow.kt:1099-1207` | 启动后轮询 `EngineProbe.check()`，`probe.running` 为真时 `booted=true` |
| 成功路径（1）启动轮询 | `EngineStartFlow.kt:1201-1206` | `if (booted) { … startEngineService(); … activity.showWeb() }` |
| 成功路径（2）引擎已在跑 | `EngineStartFlow.kt:822-833` | 快照新鲜时直接 `activity.showWeb()`（早退） |
| 成功路径（3）前台监控 | `EngineStartFlow.kt:84-91` | 每 3s 探活，`httpAlive` 时 `activity.showWeb()` |
| 统一汇合点 | `MainActivity.kt:428` `fun showWeb()` | 三条成功路径最终都调它；本项目补丁挂在这里 |
| MainActivity 类 | `MainActivity.kt:52` | `class MainActivity : ComponentActivity()` |
| 现有前台服务类 | `EngineService.kt:21`、`BrowserProcessService.kt:75`（:browser 独立进程）、`OverlayService.kt:52`、`DeviceControlService.kt:12`（AccessibilityService） | Manifest 中均声明在 `app/src/main/AndroidManifest.xml:42-66` |
| SYSTEM_ALERT_WINDOW | `AndroidManifest.xml:23` | 仓库已有该权限声明（悬浮球用），无需新增 |
| cleartext | `app/src/main/res/xml/network_security_config.xml:45` | `base-config cleartextTrafficPermitted="true"`；Manifest 通过 `android:networkSecurityConfig` 引用（第 38 行） |
| 前台服务类型 | `AndroidManifest.xml:13` | 已有 `FOREGROUND_SERVICE` + `FOREGROUND_SERVICE_DATA_SYNC`；本轮新增 `FOREGROUND_SERVICE_SPECIAL_USE` + specialUse 服务 |

## 本轮改动

1. `app/src/main/java/com/dsharnessmobile/shell/overlay/` 新增 4 个 Java 文件：
   `PetOverlayContract.java`（契约读写/屏幕信息）、`PetOverlayWindow.java`（透明 WebView +
   JS 接口 + 几何防抖 + cookie）、`PetOverlayService.java`（轮询/窗口管理/后台状态回写/
   拖动保护）、`PetOverlayBootstrap.java`（showWeb 侧权限引导与启动）。
2. `MainActivity.kt:428` `showWeb()` 末尾调用
   `com.dsharnessmobile.shell.overlay.PetOverlayBootstrap.ensureRunning(this)`。
3. `AndroidManifest.xml`：新增 `FOREGROUND_SERVICE_SPECIAL_USE` 权限与
   `.overlay.PetOverlayService`（`foregroundServiceType="specialUse"`）。
4. `.github/workflows/build.yml`：手动触发，复用 `build-apk-debug-arm64.yml`
   （通过新增的 `workflow_call` 触发器）编译 arm64 debug APK。
5. `.github/workflows/build-apk-debug-arm64.yml`：仅新增 `workflow_call` 及输入声明。

## 行为细节（对应本轮要求）

- PetOverlayWindow 几何变化：`scheduleGeometry()` 300ms 防抖后才通知宿主；
- 状态文件回写：主线程只做 JSON 快照，`PetOverlayService` 的单线程 `stateExecutor`
  做序列化 + `writeState`（含 fsync），主线程不落盘；
- 拖动保护：`applyRequest` 中窗口 `lastUserMoveAt()` 距今 <3000ms 时，
  用窗口当前 x/y 覆盖请求里的 x/y；
- cookie：优先 `EngineAuth.INSTANCE.cookie(context)`，为空再在后台线程
  `EngineAuth.INSTANCE.refresh(context)`，仍为空才读与 EngineAuth 同源的 SharedPreferences；
  取到后才在主线程 `CookieManager.setCookie` + `loadUrl`；
- overlay.html：拖动全部改用 `clientX/clientY` 增量 + `DshOverlayHost.position()` 回传的
  窗口当前位置，不再使用 `screenX/screenY`。

## 未验证

- 未在本机编译（本机无 Android SDK / JDK；Linux 环境未安装）。
- 未在 GitHub Actions 运行过 `build.yml`（未推送仓库；fork 没有 release 时 release 档快照
  下载会失败，见 build.yml 注释）。
- 未在真机/模拟器安装运行，未验证窗口是否真的透明、拖动是否跟手、FGS 通知是否被 ROM 限制。
- Java 调用 Kotlin object（`EngineAuth.INSTANCE.*`）仅按 Kotlin/JVM 互操作常识编写，
  编译期签名（`cookie`/`refresh` public、`EngineEndpoint` internal）未经编译器验证。


## 追加（本轮）：原生拖动 + CI 上游快照

- **拖动改为原生**：`PetOverlayWindow` 给 WebView 设 `OnTouchListener`。
  ACTION_DOWN 记录 rawX/rawY 与窗口当前 x/y 并返回 false（保留页面点击）；
  ACTION_MOVE 超过 8dp 后进入拖动：按“起始窗口位置 + raw 位移”限位更新
  `params.x/y`，`updateViewLayout`，同时给 WebView 发 ACTION_CANCEL 并返回 true 吞事件；
  ACTION_UP 若发生过拖动，更新 `lastUserMoveAt` 并 `scheduleGeometry()`。
  `overlay.html` 已删除全部拖动代码（不再使用 screenX/clientX/pointermove），只保留点击互动。
- **CI 快照来源**：`.github/workflows/build.yml` 复用 `build-apk-debug-arm64.yml`；
  后者新增 `upstream_repo` 输入（默认 `kelai141/dsh-mobile-apk`），在 release 档通过
  `GH_REPO` 让 `scripts/build-apk-debug.mjs` 的 `gh release download` 取上游
  `v0.15.0-preview` 的 `snapshot-arm64.tar.xz` + `MANIFEST.txt`（真实资产名已核实；
  快照 168,206,700 B，MANIFEST sha256 `398739bc…`），并由脚本核对摘要/字节数后
  复制到 `app/src/main/assets/snapshot.tar.xz` + `snapshot.sha256`。
- **未做**：未改 applicationId（可行性结论见 `APPLICATION-ID-FEASIBILITY.md`：
  仅构建补丁不可行）；未编译、未跑 Actions、未上设备。
