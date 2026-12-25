# Wuwa Tappo Android

Wuwa Tappo Android（`cn.ogay.wta`）是一个面向 Wuwa Tappo 服务的非官方原生 Android 客户端，基于 Kotlin 与 Android Views 编写，用于个人学习与日常使用。

## 功能

- **账号**：玩家 ID + 游戏内邮箱验证码登录、手动输入 Token、缓存 Token 快速登录、到期前续期、退出登录与凭据清理。
- **收集与装扮**：背包分类、图鉴筛选与拥有状态、收藏、预设管理（应用/覆盖/删除）、角色/配件/表情换装与随机换装。
- **合成与兑换**：升阶（10 合 1）与平阶（5 合 1）合成、材料选择器、一键选择、结果展示与兑换码。
- **桌面桌宠**：悬浮窗桌宠、表情菜单与气泡、大小/不透明度/位置调节、随机换装、单窗点击穿透（仅作用于自己）。
- **联机房间**：创建、按房号加入、随机加入、公开状态切换、成员列表与成员桌宠、房主移出与转让、断线重连及可选的最近房号记录。
- **可选全局触摸计数**：支持悬浮窗、Shizuku、ROOT 三种互斥方式，默认关闭；仅按账号累计数同步，不注入触摸事件。
- **数据维护**：仅清图片缓存、刷新素材目录、导出脱敏诊断信息、停止计数并取消自动恢复。

## 技术栈

- Kotlin 2.5.0，Android Views / ViewBinding 与自定义 View，列表使用 `RecyclerView`（不含 Compose、Flutter、React Native 或 WebView）。
- 单模块 `app`，手动依赖注入（`AppContainer`），协程 + Flow，DataStore Preferences，OkHttp，kotlinx.serialization。
- `minSdk 31`、`compileSdk 37`（minor 2）、`targetSdk 37`；构建基线为 JDK 21、AGP 9.5.3、Gradle Wrapper 9.6.0。

## 快速构建

准备好 JDK 21、Android SDK `android-37.2` 与 `build-tools 37.0.0`，通过 `ANDROID_SDK_ROOT` 或仓库根目录的 `local.properties`（`sdk.dir=...`）指定 SDK 路径，然后在仓库根目录执行：

```powershell
.\gradlew.bat testDebugUnitTest lintDebug assembleDebug
```

版本标签、未签名 Release、本机 R8 压缩烟测、`tools/verify-local.py` 核验脚本和 JVM 基线见 [docs/DEVELOPMENT.md](docs/DEVELOPMENT.md)。

## 文档

| 文档 | 说明 |
| --- | --- |
| [docs/DEVELOPMENT.md](docs/DEVELOPMENT.md) | 本地环境、构建标签、R8 烟测、核验脚本与 JVM 基线 |
| [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) | 包结构、生命周期、数据层、UI 约定、悬浮窗与触摸子系统 |
| [docs/PROTOCOL.md](docs/PROTOCOL.md) | HTTP 接口、Socket.IO 房间协议、错误码与点击同步细节 |
| [CHANGELOG.md](CHANGELOG.md) | 版本变更记录 |

## 隐私与权限

- 无统计埋点或第三方崩溃上报，联网仅用于访问 Wuwa Tappo 服务（默认 `api-mc-wuwatappo.kurogames-global.com`）与官方素材 CDN。
- 登录 Token 与应用设置保存在私有 DataStore 中（明文保存，未做应用层加密，已禁用系统云备份）；「退出登录」会保留用于快速登录的缓存 Token，可在登录页单独清除。
- 桌宠使用 `SYSTEM_ALERT_WINDOW` 悬浮窗权限，不包含 `Service`、前台服务、通知、无障碍或输入注入权限。
- 全局触摸计数默认关闭，悬浮窗 / Shizuku / ROOT 三种方式互斥且需用户手动确认授权；仅识别按下事件并上报账号累计总数，不保存或上传触摸坐标、按键内容或应用名称。
- 导出的诊断文本仅包含版本、API 级别、悬浮窗权限与目录/背包/预设状态等脱敏信息，不含账号、Token 或房号。

## 致谢与许可

- 本项目自身编写的源码、构建配置、测试与文档采用 [MIT License](LICENSE)。
- 本项目为个人学习作品，与库洛游戏无关。
- 部分界面位图、图标与字体来自 [lliooly/wuwa-tappo-assets](https://github.com/lliooly/wuwa-tappo-assets)；角色、配件与表情立绘不随 APK 打包，仅在运行时从官方接口下载并缓存，相关素材权属归原权利人所有。
- 主要第三方依赖：Kotlin / kotlinx（Apache-2.0）、AndroidX & Material Components（Apache-2.0）、OkHttp & Okio（Apache-2.0）、Shizuku API（MIT）、libsu（Apache-2.0）；随包许可文本位于 `app/src/main/assets/licenses/`。
