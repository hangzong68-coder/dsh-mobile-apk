# 可行性调查：applicationId 改成 `com.dsharnessmobile.shell.pet`

基线：`kelai141/dsh-mobile-apk` tag `v0.15.0-preview`（commit `5a0e302`）。
只读调查，未修改任何 applicationId / Gradle / Manifest 值。

## 0. 搜索方法

搜索范围：`app/src/main`、`app/build.gradle.kts`、`build.gradle.kts`、`gradle.properties`、
`settings.gradle.kts`、`scripts/`（含快照构建脚本 `build-snapshot-013.mjs`、`fix-shebang.py`、
`relocate-snapshot.py`、`scripts/lib/*`）；不包含 `docs/`、`vendor/`、`.git/`、`base/`。

| 模式 | 命中行数 | 原始清单 |
|---|---|---|
| `com\.dsharnessmobile\.shell` | 841 | `investigation/grep-appid.txt`（含每个文件的 `package` 声明） |
| 同上，过滤包声明/import | 598 | `investigation/grep-appid-key.txt` |
| `/data/data/` | 96 | `investigation/grep-data-data.txt` |
| `termux` / `com.termux` | 757 | `investigation/grep-termux.txt` |

> 完整逐行清单在上述 4 个文件；下面只列**与 applicationId 相关**的判定性位置。

## 1. 结论（先给判决）

**把 applicationId 改成 `com.dsharnessmobile.shell.pet`，不能只靠 Gradle/Manifest 构建补丁完成。**
最关键的一条：内嵌快照里的文本 shebang 会被运行期重写逻辑按 `context.packageName` 匹配，
而快照构建期烧的是原包名；改包名后匹配不到，所有文本 shim 会继续指向
`/data/user/0/com.dsharnessmobile.shell/files/usr`（原 App 的数据目录）→ exec 失败。

因此本轮**没有**加 `applicationIdSuffix ".pet"`，也没有改 app 名（按“不要硬改”的要求）。
要真正做，需要下列**源码补丁**（不是构建补丁），并重新验证；同时运行的端口冲突另见 §4。

## 2. 分项判定

| 关注面 | 结论 | 依据（文件:行号） |
|---|---|---|
| **内嵌快照文本 shim / shebang** | **会失效（阻断项）** | `SnapshotPrefixRewrite.kt:301-306` 的 context 入口把 `context.packageName` 传给 `runOnce`；`SnapshotPrefixRewrite.kt:59` 的 `BAKED_PREFIX` 与 `bakedPrefixRegex(pkg)`（第 57 行）都用构建期原包名。`.pet` 包名匹配不到 baked 前缀 → 不改写 → shim 指向原 App 目录 |
| 快照构建脚本里的前缀 | 构建期硬编码原包名 | `scripts/build-snapshot-013.mjs:74`（`NEW_PREFIX`）、`:1098`（`PKG_PREFIX`）；`scripts/fix-shebang.py:37`（默认 new_prefix）；`scripts/relocate-snapshot.py:26-28`；`scripts/lib/symlink-sanitize.mjs:46`（`APP_DEVICE_PREFIX`） |
| 快照运行期 env | 部分硬编码 | `EngineManager.kt:3051`：`TERMUX_APP__LEGACY_DATA_DIR` = `/data/data/com.dsharnessmobile.shell`；同段 3048-3050 的 `TERMUX__ROOTFS/PREFIX/APP_DATA_DIR` 是动态的，ELF 运行路径靠 env 兜底 |
| **SAF / FileProvider 桥** | **不失效** | Manifest `AndroidManifest.xml:194` 用 `${applicationId}.fileprovider`；代码全部用 `activity.packageName`/`packageName`：`FileIncoming.kt:77`、`FileIncoming.kt:733`、`LegacyAttachmentPicker.kt:214`、`LogShare.kt:397`。无 `com.dsharnessmobile.shell` 硬编码 authority |
| **EngineAuth** | **不失效** | `EngineAuth.kt:186-192` 初始化用 `context`；`:218-228` cookie 用 `applicationContext.getSharedPreferences`；`:412-430` 凭据文件用 `context.filesDir/home/.dsh/.credentials.yaml`；cookie authority 取 `EngineEndpoint.authority`（`:48-49`），随端口动态 |
| **服务 Intent action** | 显式类 Intent 不失效；3 处硬编码字符串需处理 | 服务启动用显式类/`context.packageName`：`ShizukuTransport.kt:250` 是 `ComponentName(context.packageName, …)`；`EngineService`/`OverlayService` 均由显式类启动。硬编码项：`NotifyActionReceiver.kt:28` + `AndroidManifest.xml:108`（action 字符串）、`OAuthReturnLink.kt:18` + `AndroidManifest.xml:146`（OAuth scheme）、`MainActivity.kt:916`（scheme 比较）。Notify action 的 receiver `exported=false` 且 PendingIntent 显式，同字符串不会跨 App 串扰；OAuth scheme 两个 App 同时注册会弹选择器 |
| Shizuku 授权 | 不失效但需重授权 | `ShizukuTransport.kt:250` 用本包 ComponentName；Shizuku 授权按包名记录 → `.pet` 需用户重新授权 |
| Root 数据锚点 | **会失效** | `OwnershipRepair.kt:29` 常量 `PACKAGE_NAME = "com.dsharnessmobile.shell"`，`:35-37` 用它与 `/data/user/<u>/<pkg>`、`/data/data/<pkg>` 比较；`.pet` 包会被判 `invalid-app-data-anchor`，root 目录修复失效 |
| 更新检查 | 行为错误（不崩溃） | `UpdateChecker.assetNameCandidates`（`:211-224`）固定发布资产名；`:1104` 用 `context.packageName` 校验已安装签名；`.pet` 里点更新会下载**原包名 APK**，安装后变成原 App，而不是更新 `.pet` |
| 公共导出目录 | 两个 App 会互相踩 | `EngineManager.kt:43-51` 把导出仓库固定为 `/storage/emulated/0/Documents/dshdata`；诊断包 `:2001` 也写同一目录。两个 App 同时运行会共享/覆盖导出、诊断、日志 |
| 进程内 `PACKAGE_NAME` 之外 | 无其他阻断 | 大量命中只是 Kotlin `package` 声明或同包 import（`grep-appid.txt` 841 行里绝大多数） |

## 3. 如果要继续：需要的源码补丁清单（本轮未实施）

1. `SnapshotPrefixRewrite.kt`：新增“快照构建期包名”常量/`BuildConfig` 字段，`runOnce(context…)`
   用它而不是 `context.packageName`；`BAKED_PREFIX` 同步改为该常量。
   （或改 `bakedPrefixRegex` 接受构建期包名参数。）
2. `EngineManager.kt:3051`：`TERMUX_APP__LEGACY_DATA_DIR` 改为 `"/data/data/" + context.packageName`。
3. `OwnershipRepair.kt:29`：`PACKAGE_NAME` 改为 `BuildConfig.APPLICATION_ID`（或把包名参数化）。
4. `OAuthReturnLink.kt:18` + `AndroidManifest.xml:146` + `MainActivity.kt:916`：scheme 改为
   `${applicationId}` 派生值；同时确认引擎侧登录回跳页使用的 scheme 是否可配置（本仓未找到该页面生成点，
   **这是未验证项**）。
5. `NotifyActionReceiver.kt:28` + `AndroidManifest.xml:108`：action 字符串改为 `${applicationId}` 前缀
   （可选；因为 receiver 不导出，跨 App 不串扰，但不是绝对必要）。
6. 公共目录：`EngineManager.kt:43-51` 的 `Documents/dshdata` 加包名子目录，避免两 App 互相覆盖。
7. 更新器：`.pet` 变体禁用应用内更新，或提供独立 release 资产（否则会装成原 App）。
8. Gradle：`applicationIdSuffix ".pet"` + 独立 `app_name`（若上面 1-7 都改好）。

若不想改运行期源码，另一条路是**用 `.pet` 包名重建快照**：需要改
`scripts/build-snapshot-013.mjs`、`scripts/fix-shebang.py`、`scripts/relocate-snapshot.py`、
`scripts/lib/symlink-sanitize.mjs` 的所有前缀常量，并在 CI 改走 tree 档；影响面更大，
且当前 `tree` 档有既有门禁红（`docs/AGENTS/build-and-env.md`），不建议。

## 4. 两个 App 同时运行的端口问题

- 两个 App 的引擎默认端口都是 **4145**：`EngineEndpoint.kt:12` `DEFAULT_PORT = 4145`，
  `EngineManager.startEngine(port = EngineEndpoint.preferredPort)`（`:1507`）；
  preferred 来自各自 App 数据里的 `.engine-endpoint.json`（`EngineEndpoint.kt:24-33`）。
- 第二个 App 启动时 4145 已被第一个 App 的引擎占用；壳的归属探针不会把“另一个 App 的引擎”
  当成本进程/本包所有，启动会被判 `REFUSAL_PORT_FOREIGN`（`EngineManager.kt:3132`；
  处理点 `EngineStartFlow.kt:65`、`:81`、`:1086`），界面进入“端口被占用”错误页，
  **没有自动换端口的回退实现**（搜索 `4145` 只得到默认值与注释，无端口递增/扫描）。
- 结论：**当前代码两个 App 不能同时运行引擎**。如果要共存，必须给 `.pet` 变体换默认端口
  （例如 4146，走 `buildConfigField` + `EngineEndpoint.DEFAULT_PORT` 改为读该字段），
  并确认所有依赖 `EngineEndpoint.authority` 的链路自动跟随（`EngineAuth`、`EngineProbe`、
  WebView URL 都是动态的，源码上看可行）；这仍属源码补丁，不是纯构建配置。

## 5. 本轮处置

- 未改 `applicationId`、未加 `applicationIdSuffix`、未改 app 名——因为仅靠构建补丁会
  直接破坏内嵌快照的文本 shim，属于“硬改”。
- 如确认要做，建议单独分支，按 §3 清单逐项改 + 重建/重验快照；本轮 fork 保持
  `com.dsharnessmobile.shell` 不变，只保留 pet-overlay 宿主补丁与 CI 修复。
