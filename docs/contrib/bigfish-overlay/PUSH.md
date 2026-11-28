# PUSH.md — 在你自己的 fork 上推送并触发 GitHub Actions

前置：Termux 里装好 `git`、`gh`（GitHub CLI）。Token 由你自己 `gh auth login` 输入，本文件不包含任何 token。
若没有 `gh`，也可用 `pkg install gh`，或网页端上传/触发。

## 1. clone 你自己的 fork

```sh
# 把 <你的账号> 换成你的 GitHub 用户名
git clone https://github.com/<你的账号>/dsh-mobile-apk.git
cd dsh-mobile-apk
```

## 2. 应用补丁

补丁在交付 zip 的 `fork-changes-v0.15.0-preview.patch`（或 `PATCH-NOTES.md` 同目录）：

```sh
git apply /sdcard/Download/dsh-mobile-apk-fork-pet-overlay-v0.15.0-preview.zip   # 先解压再 apply，见下
# 实际步骤：
mkdir -p /sdcard/Download/fork-patch
unzip -o /sdcard/Download/bigfish-overlay/fork-pet-overlay-host.zip 'fork-changes-v0.15.0-preview.patch' -d /sdcard/Download/fork-patch
git apply /sdcard/Download/fork-patch/fork-changes-v0.15.0-preview.patch
git status --short          # 应看到 overlay/、MainActivity.kt、AndroidManifest.xml、两个 workflow、docs/
```

## 3. 提交并推送到自己的分支

```sh
git switch -c pet-overlay
git add -A
git commit -m "feat: pet-overlay host patch (transparent WebView overlay) + build.yml"
git push -u origin pet-overlay
```

## 4. 触发 Actions 编译 arm64 debug APK

仓库要在网页里启用 Actions（fork 首次需要点一次 “I understand my workflows, go ahead and enable them”）。

```sh
# 默认从上游 kelai141/dsh-mobile-apk 的 v0.15.0-preview release 下载 arm64 快照
gh workflow run build.yml \
  --repo <你的账号>/dsh-mobile-apk \
  --ref pet-overlay \
  -f release_tag=v0.15.0-preview \
  -f upstream_repo=kelai141/dsh-mobile-apk \
  -f snapshot_source=release

gh run list --repo <你的账号>/dsh-mobile-apk --workflow build.yml
gh run watch <run-id> --repo <你的账号>/dsh-mobile-apk
```

也可以在网页 Actions → `构建ARM64调试包` → Run workflow（release_tag 默认已填 `v0.15.0-preview`）。

## 5. 下载 APK

```sh
# 查看本次 run 的 artifact 名（形如 debug-apk-arm64-0.15.0-XXXXXXXX-dev）
gh run view <run-id> --repo <你的账号>/dsh-mobile-apk

mkdir -p ~/storage/downloads/dsh-pet-apk
gh run download <run-id> \
  --repo <你的账号>/dsh-mobile-apk \
  -n debug-apk-arm64-0.15.0-XXXXXXXX-dev \
  -D ~/storage/downloads/dsh-pet-apk
ls -lh ~/storage/downloads/dsh-pet-apk
```

没有 `gh` 时：网页打开 run → 底部 Artifacts → 下载 zip → 解压得到 APK。

## 6. 安装并测试

```sh
adb install -r -t ~/storage/downloads/dsh-pet-apk/dsh-mobile-apk-v0.15.0-XXXXXXXX-dev-arm64.apk
# 或在手机文件管理器里点 APK 安装
```

启动 App → 首次进入会显示浏览器界面；悬浮窗服务会在引擎页面就绪后启动。
若系统未授予「显示在其他应用上层」，会跳转设置页；授权后重新进入 App 即可。
调试日志：`adb logcat -s PetOverlayService PetOverlayWindow`；状态文件在
`/sdcard/.dsh-phone/pet-overlay.state.json`。

## 注意

- 本补丁不修改 applicationId；APK 会覆盖安装同包名的官方 App（签名相同 debug keystore 才可覆盖）。
- 两个 App 同时运行需要改 applicationId 与引擎端口，可行性结论见
  `docs/contrib/bigfish-overlay/APPLICATION-ID-FEASIBILITY.md`（当前未实施）。
- 构建失败时优先看 Actions 日志里的“取上游 release tag / 构建调试包”两步；release 档需要能访问
  上游 release 资产（公开仓库，`gh`/GITHUB_TOKEN 只读即可）。
