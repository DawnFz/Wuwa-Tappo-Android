# 架构说明

本文说明当前源码的分层结构、核心流程与实现约定。构建命令见 [DEVELOPMENT.md](DEVELOPMENT.md)，协议细节见 [PROTOCOL.md](PROTOCOL.md)。

## 1. 总体结构

单模块 Android 应用，包名/namespace 为 `cn.ogay.wta`。入口 `WtaApplication` 通过 `AppContainer` 做轻量手动依赖注入；UI 使用 Kotlin + XML/ViewBinding + 自定义 View（不引入 Compose、Flutter、React Native 或 WebView），状态使用协程 `StateFlow` / `SharedFlow`。

```text
app/src/main/java/cn/ogay/wta/
├── app/                 启动、MainActivity、MainViewModel、AppContainer、生命周期辅助
├── core/
│   ├── network/         OkHttp 客户端、请求信封、错误模型、重试、Header 注入
│   ├── data/            会话、目录、收集物、外观、房间、点击同步、DataStore 持久化
│   ├── model/           API/目录/收集物/资料/房间/桌宠配置模型与纯判定规则
│   ├── media/           图片采样、内存/磁盘缓存
│   └── ui/              纸张背景、分段控件、开关、参考布局、遮罩布局等共享 View
├── feature/
│   ├── login/           登录 Activity/ViewModel
│   ├── bag/             背包与换装/预设
│   ├── atlas/           图鉴列表与筛选
│   ├── synthesis/       合成、材料选择器、结果动画、兑换码
│   ├── room/            联机页与成员列表
│   ├── history/         最近房号
│   ├── settings/        设置、触摸设置、数据维护、诊断导出
│   └── common/          通用卡片、对话框、筛选与纸张提示条
├── input/               触摸计数绑定、窗口触摸、外部事件读取服务
└── overlay/             自桌宠/成员桌宠窗口、动画、表情、几何与启动恢复
```

- XML 布局位于 `app/src/main/res/layout/`；UI 位图、字体与启动图标位于 `res/drawable-nodpi/`、`res/font/`、`res/drawable/ic_launcher_background.xml`、`res/mipmap-*/ic_launcher_foreground.png`，由 `tools/ui-assets.sha256` 校验。
- 游戏角色、配件和表情立绘不进入 `res/` 或 `assets/`，仅在运行时从服务返回的地址下载到 `ImageStore`。
- `app/src/test/` 为纯 JVM 单元测试；`app/src/main/assets/licenses/` 存放随 APK 分发的第三方许可文本。

## 2. 启动、会话与生命周期

- `LoginActivity` 是启动入口；`MainActivity` 是登录后的唯一主界面 Activity，内含背包、图鉴、合成、联机、设置五个页面。
- `AppContainer` 在进程级持有网络客户端、`SessionManager`、目录/收集物/外观仓库、`RoomManager`、`ClickSync`、图片缓存以及桌宠/房间 Overlay 偏好存储；`AppInitializer` 串行完成资料校验、目录加载、背包与预设加载。登录后的新主界面会重置收集物与初始化状态，但保留目录缓存。
- `SessionManager` 将会话读写和状态转换串行化，并提供带 3 分钟冷却及失败/限流退避（`2m` / `10m`）的静默资料同步入口 `syncProfileSilently()`，供解锁恢复桌宠、主界面 `onResume`、点击上报成功回执与亮屏可开箱对账共用同一套时钟与单飞锁。冷启动只有在存有当前登录 Token 时才调用资料接口；仅有快速登录缓存时不会自动登录。`logout()` 结束当前登录并保留快速登录缓存，彻底清除使用 `forgetLocalSession()`；认证失败会使当前会话失效。
- `MainActivity` 的返回键经 `backgroundMainOnBack` 调用 `moveTaskToBack` 将任务移到后台，保持房间连接、悬浮窗与已启用计数存活；上滑结束任务后再次进入会走会话恢复。
- `LoginActivity` 在 `SessionState.SignedIn` 时直接跳转 `MainActivity`，避免从后台重新打开时闪现登录页或重复请求资料。

## 3. 网络与数据层

- `core/network/ApiClient` 统一发送 HTTP 请求并解析 `{code, message, data}` 信封，保留服务端 `code`、`message` 和请求标识，不用本地文案覆盖未知业务码。`HeaderInterceptor` 仅向配置的 API origin 附加 `Authorization: Bearer <token>`，CDN 与公开请求不携带账号 Token；PC 浏览器风格头默认关闭。
- 公开目录走 `PublicJsonClient`，账号接口走 `ApiClient`。写操作共享 `WriteGate` 串行执行；外观 `PUT` 返回完整 profile，`SessionManager.replaceProfileAfterWrite` 直接更新缓存，不额外请求 `/user/me`。
- `CatalogRepository` 拉取活动配置、图鉴与外观/字典映射，构建 `CatalogIndex`（角色、系列、稀有度、物品信息），提供文件缓存与自动/手动刷新冷却。`ServerClock` 以 `/api/common/activity-config` 的 `server_time` 配合单调时钟维护服务器时间锚点。`CollectionRepository` 管理背包、预设、收藏、合成和兑换，并按账号保存新物品提示。
- `ChestRepository` 与 `ChestRules` 管理左右宝箱状态、本地单调冷却、开启与奖励解析；开箱时先推进 `ClickSync` 外部确认水位再更新 `SessionManager` 资料，防止并发触摸重复计入。`AutoChestOpener` 在进程级按需运行（默认关闭，开启前二次确认），锁屏期间借助 `AlarmManager.setAndAllowWhileIdle`（`AutoChestAlarmReceiver`）与 `5~30s` 随机延迟尽量定时唤醒，重启/覆盖安装后经 `PetOverlayBootReceiver` 补设闹钟，遇限流与错误指数退避，无需 `Service`、前台通知或额外权限。
- `AppUpdateChecker` 与 `AppUpdateRules` 经 `PublicJsonClient`（不携带账号 Token）优先请求 `https://wta.ogay.cn/update`（Cloudflare Worker 边缘缓存）并回退 GitHub Releases API；仅做版本检测与原生 `Spannable` 更新日志弹窗，点击跳转系统浏览器，不提供内置 APK 下载。
- `AppearanceRepository` 通过 `AppearanceRules` 过滤不兼容表情（切换角色时只保留通用或目标角色表情，最多 5 个），并通过 `OutfitRandomizer` 支持整套/角色/配件随机换装。`PresetAutoRotator` 在进程级管理定时预设自动轮换（默认关闭，与本机随机轮换互斥），支持「顺序 / 随机」和「分钟（5~60，步进 5）/ 小时（1~24）」两档自定义时长，持久化下次轮换时间戳并在到点后调用 `AppearanceRepository.applyPreset` 同步账号与联机房间；息屏暂停、解锁到点自动补换一次。
- `SynthesisRules` 集中定义升阶 10 材料、平阶 5 材料、收藏保护及按品类/稀有度分组的校验规则。
- `ImageStore` 负责远程图片采样解码与内存/磁盘缓存；`RemoteImageLoader` 绑定目标 View，避免主线程解码与重复请求。
- 固定 UI 遮罩由 `LocalArtCache` 按需解码；放入独立 `Dialog` 的 View 根需要显式设置 `ViewTreeLifecycleOwner`，否则未命中的遮罩无法启动后台解码。
- `RoomManager` 组合 REST 房间接口、Socket 连接、状态机与成员桌宠同步；`RoomOverlayStore` 保存显示偏好与成员位置，`RoomHistoryStore` 按账号保存最近房号与置顶项（默认关闭记录）。
- `ClickSync` 从触摸读取 Flow 接收 `Ready/Paused/Down` 信号，按账号维护本机累计、已确认值与已尝试水位，通过房间连接或个人大厅连接提交绝对累计数，待确认状态保存在 `ClickStore`。

## 4. UI 约定

- 主界面使用 include 页面切换显隐并由 `TabSwipeLayout` 支持左右滑动跟手切换与双页过渡动效，各页由 `*PageController` 绑定；列表使用 `RecyclerView` + 稳定 id 的 `ListAdapter` / `DiffUtil`。
- 共享自绘组件包括 `PaperBackgroundDrawable`、`SegmentedControlView`、`TappoSwitch`、`ReferenceLayout`、`MaskedLayout`、`CollectionCardView` 等。在 XML 中使用的自定义 View/ViewGroup 必须保留 `(Context, AttributeSet, int)` 构造器并转发参数——例如 `ReferenceLayout` 若丢失 `AttributeSet`，子 View 的 `android:id` 会消失并导致 ViewBinding 崩溃。
- 避免整页 `removeAllViews()` 重建；不在主线程做网络或图片解码；不在 `onDraw` 中分配对象；保持列表 View 复用。
- 默认保持 `clipChildren=true`、`clipToPadding=true`，仅对确实需要内容探出的局部容器放开裁剪，不把 `RecyclerView` / `ScrollView` 视口放在 `clipChildren=false` 的父容器下。
- 文案集中在 `res/values/strings*.xml`，页面提示使用纸张提示条，诊断导出使用系统文件选择器。

## 5. 悬浮窗与触摸子系统

### 桌宠窗口

- `overlay/PetOverlays` 管理两组窗口：`PetOverlay`（自己）和 `RoomPetOverlay`（房间成员），均使用 `WindowManager` + `TYPE_APPLICATION_OVERLAY`，没有 `Service`、前台服务或通知，进程结束即释放。`PetOverlayBootReceiver` 在用户启用“开机恢复”且已授予悬浮窗权限时尝试恢复自桌宠。
- 锁屏或息屏时隐藏窗口并暂停计数与新上报，解锁后恢复；权限丢失即关闭对应窗口。`MainActivity.onResume` 会补启已启用的窗口。
- 自己桌宠的配置（`PetOverlayStore`）包含开关、点击穿透、防烧屏微移（默认开启，同样作用于成员桌宠）、悬浮窗总是显示宝箱倒计时、大小、不透明度、横竖屏位置、随机表情概率、随机换装模式、轮换偏好与开机恢复；尺寸与位置由 `PetOverlayGeometry` 按安全区和方向归一化计算，微移轨迹与平滑过渡由 `BurnInShift` / `WindowGlide` 管理且不改写保存位置。
- 点击穿透采用单窗方案且仅作用于自己的桌宠：开启穿透时桌宠与表情气泡/宝箱奖励气泡共窗，避免显隐气泡时改变整个窗口透明度；实际窗口 alpha 受系统 `InputManager.maximumObscuringOpacityForTouch`（缺失时回退 `0.8f`）限制，但不覆盖用户保存的不透明度。非穿透时表情气泡与宝箱奖励气泡使用独立窗口。
- 背包页头部提供宝箱状态栏（`ChestSlotView` 圆角矩形周界进度）与开箱奖励弹窗；自桌宠悬浮窗通过 `PetChestBadges` 在底栏下方绘制紧凑宝箱条（非穿透时可点击开启），奖励气泡由 `ChestRewardBubbleView` 承载。悬浮窗复用 `chestTickJob` 在亮屏且至少存在一个可开启宝箱时按 `SessionManager` 统一 3 分钟冷却对账，两槽均进入冷却或息屏后自动停止。
- 成员桌宠始终可触摸、可拖动，受“仅显示自己”和逐成员显示开关控制；位置按方向与 `uid` 持久化，退房时清理。

### 权限与输入

- Manifest 不声明无障碍服务、输入注入、前台服务或通知权限；`ShizukuProvider` 由 `INTERACT_ACROSS_USERS_FULL` 保护。
- 全局触摸计数默认关闭，用户显式确认/授权后才启用。三种方式互斥且失败不自动降级：`WINDOW`（仅监听系统发给可见悬浮窗的触摸事件，可能漏计）、`SHIZUKU`（Shizuku 用户服务 Binder）、`ROOT`（本机 `su` 启动的受限 `RootTouchService` Binder）。
- `TouchBinding` 负责权限检查、启动、超时与释放；`TouchReader` 仅从兼容的原始触屏事件识别手指按下，传递 `Ready/Down/Unavailable` 脉冲，不保存或上传原始坐标、按键、应用名或逐次时间线。每个解锁周期使用独立回调代际，锁屏/暂停时丢弃迟到事件。
- 判定与边界逻辑优先抽到纯 Kotlin 类并配 JVM 测试，如 `TouchEdges`、`TouchScreen`、`ClickTotals`、`ClickSync`、`PetOverlayGeometry`、`RoomPetOverlayGeometry`、`MemberLayoutCache`、`EmotePress`。

## 6. 持久化存储

| 位置 | 内容 |
| --- | --- |
| DataStore `wta_session` | 当前/缓存 Token、玩家 ID、昵称、过期时间、会话版本、记住的触摸账号与方式 |
| DataStore `wta_app_settings` | 应用通用偏好：后台卡片隐藏、自动开宝箱、预设自动轮换配置与定时锚点、更新检测时间与忽略版本 |
| DataStore `wta_pet_overlay` | 自桌宠开关、大小、不透明度、穿透、防烧屏微移、总是显示宝箱倒计时、位置、表情概率、随机换装/轮换偏好 |
| DataStore `wta_room_overlay` | 房间“仅显示自己”、隐藏成员 uid、按方向和 uid 保存的成员窗口位置 |
| DataStore `wta_room_history` | 按账号保存的最近房号与置顶项（默认关闭记录） |
| DataStore `wta_bag_notices` | 按账号保存的已见物品、未读提示与换角提醒选择 |
| DataStore `wta_clicks` | 按账号保存的已确认、累计和已尝试点击数 |
| SharedPreferences `wta_blm_identity` | 仅在开启可选 PC 风格头时保存的 `X-BLM-CID` |
| `filesDir/catalog/catalog.json` | 公开目录快照缓存 |
| `cacheDir/images` | 运行时下载的图片缓存 |

应用通过 `android:allowBackup="false"` 与 `res/xml/data_extraction_rules.xml` 排除云备份与设备迁移。Token 明文保存在应用私有 DataStore；导出诊断仅含版本、API 级别、悬浮窗权限、目录/背包/预设状态与错误类型，不含账号、Token 或房号。
