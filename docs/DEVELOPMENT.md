# 开发构建与验证

以下命令均在 `Wuwa-Tappo-Android` 仓库根目录执行。

## 环境

- Windows + PowerShell 7（其他平台使用对应的 `./gradlew`）。
- JDK 21；Gradle Wrapper 9.6.0（随仓库提供）。
- Android SDK：platform `android-37.2`（API 37 minor 2）、build-tools `37.0.0`、platform-tools。
- 通过 `ANDROID_SDK_ROOT` / `ANDROID_HOME` 或 `local.properties`（`sdk.dir=...`，已被 `.gitignore` 忽略）指定 SDK 路径。
- 依赖已缓存时可加 `--offline`；首次构建或修改依赖时去掉该参数。

## 常规构建与版本标签

每次构建使用 `yyyyMMdd-HHmmss` 标签区分测试包（未传参时取当前时间）：

```powershell
$stamp = Get-Date -Format yyyyMMdd-HHmmss
.\gradlew.bat testDebugUnitTest lintDebug assembleDebug assembleRelease `
  -PwtaBuildStamp=$stamp --offline --console=plain
```

- `versionName`：`0.2.0-test.<stamp>`。
- `versionCode`：`1_000_000 + (当前时间或标签时间 - 2026-01-01)` 的秒数。
- Debug APK：`app/build/outputs/apk/debug/WuwaTappoAndroid-debug-0.2.0-test.<stamp>.apk`（使用本机 debug keystore 签名）。
- 普通 Release APK：`app/build/outputs/apk/release/WuwaTappoAndroid-release-0.2.0-test.<stamp>.apk`（默认**未签名**，未配置生产签名）。

## 本机 R8 压缩烟测

需要验证 R8 混淆与资源压缩并安装到本机时，可显式传入 `-PwtaLocalRelease=true`：

```powershell
$stamp = Get-Date -Format yyyyMMdd-HHmmss
.\gradlew.bat :app:assembleRelease `
  -PwtaBuildStamp=$stamp -PwtaLocalRelease=true --offline --console=plain
```

该模式输出 `WuwaTappoAndroid-release-local-<version>.apk`：

- 开启 `isMinifyEnabled = true` 与 `isShrinkResources = true`；
- `applicationIdSuffix = ".localrelease"`，包名为 `cn.ogay.wta.localrelease`，可与 `cn.ogay.wta` 的 Debug 共存；
- 使用本机 Android debug keystore 签名（仅供本机烟测）。

## 本地核验脚本

脚本依赖 `git` 在 `PATH` 中，并从环境变量或 `local.properties` 定位 `build-tools/37.0.0`：

```powershell
# 执行构建并核验（带本机签名压缩 Release）
python tools/verify-local.py --build --local-release --stamp $stamp

# 仅核验已有产物
python tools/verify-local.py --stamp <stamp>
python tools/verify-local.py --debug-stamp <debug-stamp> --release-stamp <release-stamp>
```

脚本检查项：

1. **JUnit XML**：所有 suite 通过，无 failure / error / skipped / 重复用例，且核心回归用例存在。
2. **Lint**：0 error、0 fatal。
3. **APK 压缩包**：`zipalign -c 4`、ZIP CRC / 重复条目、排除路径（不含截图、参考目录、凭据、嵌套 APK、Markdown 等），并核对随包的两份许可文本（`Shizuku-API.txt`、`libsu.txt`）与源码一致。
4. **Manifest（`aapt2`）**：包名、版本、SDK 31/37、`LoginActivity` 入口、`ShizukuProvider` 权限保护，以及无 `Service` / 前台服务 / 通知 / 无障碍 / 输入注入权限。
5. **签名与 R8**：Debug 及 `--local-release` 为有效 v2 签名，普通 Release 保持未签名；R8 mapping 保留 `TouchReader` 与 `RootTouchService` 类名。
6. **UI 资源与忽略规则**：核对 `tools/ui-assets.sha256` 清单（新增或替换 UI 资源时需同步更新），并在临时 Git 索引中抽查 `.gitignore`。

说明：`--build` 会把 Gradle 日志写入 `build/verify-local-<stamp>.log`；`--local-release` 仅能与 `--build` 同用；单独核对已有普通 Release 时，`app/build/outputs/apk/release/` 下应为未签名包。

## JVM 基线

```powershell
.\gradlew.bat :app:localBaseline --offline --console=plain
```

输出以 `WTA_BASELINE` 开头，测量固定合成工作量下的 median/p90 耗时（目录索引、图鉴页面、房间 `rd` 合并、成员排布冷/热路径）。该任务仅在 JVM 上运行，不测 Android UI、网络或设备渲染性能，代码也不会打进 APK。
