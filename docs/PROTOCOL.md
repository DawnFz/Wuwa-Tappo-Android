# 协议与接口说明

本文整理当前客户端使用的 HTTP API、房间 WebSocket 协议及由代码和测试固化的边界行为。

## 1. HTTP 基础

- 默认 API origin：`https://api-mc-wuwatappo.kurogames-global.com`（可通过 `AppContainer` 的 `apiBaseUrl` 覆盖，单测指向本地 MockWebServer）。
- 默认 User-Agent：`WuwaTappo/1.0.0`；可选的 PC 浏览器风格头（`Origin` / `Referer` / `Accept-Language` / `X-BLM-*`）默认关闭。
- `HeaderInterceptor` 仅对主机和端口与配置 API origin 一致的请求附带 `Authorization: Bearer <token>`；CDN 和公开 JSON 请求不携带 Token。
- 响应统一按 `{ "code": int, "message": string?, "data": ... }` 信封解析，成功码为 `0` 或 `200`。先解析信封再结合 HTTP 状态映射错误，因为业务失败可能返回 HTTP 200，HTTP 错误也可能包含信封。
- `ApiError` 保留错误类型、服务端 `code`、`message` 与 request id（响应头或体内的 `request_id` / `x-request-id`），未知业务码保持原样展示。

## 2. HTTP 接口

| 方法 | 路径 | 认证 | 说明 |
| --- | --- | --- | --- |
| POST | `/api/auth/uid-send-code` | 无 | `{"playerId": <long>}`，发送游戏内邮箱验证码 |
| POST | `/api/auth/uid-login` | 无 | `{"playerId": <long>, "code": <int>}`，返回 Token 与过期时间 |
| GET | `/api/frontend/user/me` | Session | 获取玩家资料、外观、所在房间、点击累计/消费及左右宝箱冷却时间戳（`left_treasure_chest` / `right_treasure_chest`） |
| GET | `/api/frontend/user/renew-token` | 显式 Token | 续期 Token，返回新的过期时间 |
| PUT | `/api/frontend/user/me/appearance` | Session | 提交角色/配件/表情，返回更新后的完整 profile |
| POST | `/api/frontend/bags/list` | Session | 背包列表 |
| GET | `/api/frontend/presets` | Session | 预设列表 |
| POST | `/api/frontend/presets` | Session | 从当前外观创建预设 |
| PUT | `/api/frontend/presets` | Session | 按 `preset_id` 覆盖预设 |
| DELETE | `/api/frontend/presets` | Session | 按 `preset_id` 删除预设 |
| POST | `/api/frontend/assets/favorites` | Session | `{"asset_id": <int>}`，收藏 |
| POST | `/api/frontend/assets/favorites/cancel` | Session | `{"asset_id": <int>}`，取消收藏 |
| POST | `/api/frontend/assets/synthesis` | Session | `{"asset_ids": [...]}`，升阶合成 |
| POST | `/api/frontend/assets/synthesis/same-level` | Session | `{"asset_ids": [...]}`，平阶合成 |
| POST | `/api/frontend/chests/open` | Session | `{"place": "left" \| "right", "click_num": <gross>}`，开启宝箱（不自动重试） |
| POST | `/api/frontend/redeems/use` | Session | `{"code": "<兑换码>"}`，兑换码 |
| POST | `/api/frontend/rooms` | Session | 创建房间，返回房号 |
| POST | `/api/frontend/rooms/join` | Session | `{"room_no": "<房号>"}`，加入房间 |
| POST | `/api/frontend/rooms/random-join` | Session | 随机加入公开房间，返回房号 |
| POST | `/api/frontend/rooms/public` | Session | `{"room_no": "...", "is_public": <bool>}`，切换公开状态 |

公开目录与素材（未认证请求）：

- `/api/common/activity-config`：活动配置、素材主机地址与服务器时间（`server_time`，毫秒时间戳）。
- `/api/common/atlas`：图鉴、套装与外观元数据。
- 配置主机下的 `app/json-host/appearance_asset_host.json` 与 `app/json-host/dict_host.json` 提供外观与字典地址，之后经 `PublicJsonClient` 拉取公开 JSON（不带认证头）。

## 3. 错误与重试

- 认证失败码：`10002`、`10003`、`90002`，不重试，并直接使当前登录失效。
- 限流码：`10007`（实测为 HTTP 403 + `10007 / Access forbidden`）及 HTTP 429，透传原始错误码和信息。
- 宝箱业务码：`70003`（客户端点击数异常）、`70004`（暂无可开启的宝箱）、`70005`（剩余点击数不足）、`70006`（宝箱冷却中）、`70008`（活动未开始）。开箱提交累计点击总数 `click_num`（含本机待上报点击），返回 `asset_id`、`asset_name`、`asset_type`、`rarity_type`、`click_consume` 及可选 `left_next_time` / `right_next_time`（缺失时按 30 分钟本地单调冷却兜底）；每次开箱消耗 `1000` 可用点击，悬浮窗仅在可用点击 ≥ `2000` 时允许同时显示两个宝箱位。
- `RetryPolicy` 默认最多 3 次尝试：网络/超时/瞬时错误基础退避 750ms，限流基础退避 5000ms，指数增长且单次封顶 20s；仅作用于标记为 `retryable` 的调用，不对未知业务错误、认证错误或非瞬时写错误自动重试。
- 写操作经共享 `WriteGate` 串行化；结果未知的非幂等写操作不盲目重试。

## 4. 房间 WebSocket

### 连接与帧格式

- Engine.IO v3 / Socket.IO v2 文本 WebSocket，路径 `/socket.io/`，查询参数携带 `token`、`rm`、`EIO=3&transport=websocket`（未入房的个人大厅连接以当前用户 id 作为 `rm`）。
- 示例：`wss://api-mc-wuwatappo.kurogames-global.com/socket.io/?token=<token>&rm=<roomOrUid>&EIO=3&transport=websocket`（因查询参数含凭据和房号/用户 id，调试日志需脱敏）。
- 帧语义：服务端 `0` 为 Engine.IO OPEN，客户端发 `40` 连接默认命名空间；`2` ping 回 `3` pong；`42...` 为事件帧；`43<id>[...]` 为带 id 的 ack；`41` 为断开。

### 订阅与快照

| 方向 | 名称 | 说明 |
| --- | --- | --- |
| C → S | `rm` | `{r: <roomNo>}`（带 ack id），拉取成员名单快照 |
| C → S | `rd` | `{r: <roomNo>}`（带 ack id），拉取成员桌面外观 |
| S → C | `rm` 等回执 | 信封 `{c, d, message?, request_id?}`；名单数据含房间号、公开标志与成员行 `m` |
| S → C | `rd` ack | 可直接在顶层用 `l` 数组携带桌面行（如 `{c:0,l:[{a,n,b,c,d}]}`），不必包在 `d` 内；`a`=uid，`n`=昵称，`b`=角色，`c`=配件，`d`=兼容附加字段 |

- 省略字段与名单行兼容解析位于 `RoomProtocol`；`rd` 行只更新外观与在线状态，不覆盖名单归属。
- `rm` 与 `rd` 独立追踪就绪/失败/重试；实时 `rd` 事件也可满足待处理的桌面查询。房号不匹配、无效快照或空成员名单视为未成功。
- 离开房间通过当前房间 socket 发送 `rl`（socket 已断开时建临时 socket），且必须携带记录的真实房号。

### 事件与命令

| 方向 | 名称 | 载荷 / 说明 |
| --- | --- | --- |
| S → C | `rj` | 成员加入，参数为成员行 |
| S → C | `rl` | 成员离开（与主动离房命令同名），参数为目标 uid |
| S → C | `ro` | 成员离线，参数为 uid |
| S → C | `rk` | 成员被移出，含 `u: [uid...]` 目标列表 |
| S → C | `rt` | 房主转移，`a` 为操作者、`o` 为新房主 uid |
| S → C | `rs` | 房间关闭 |
| S → C | `rd` | 成员外观/桌面补丁（数组或对象，可能含 `a/n/b/c/l/o`） |
| S → C | `rc` | 状态事件：字符串 `a` 为 `|` 分隔的被点成员 uid；对象 `a` 为目标成员，或 `a` 为数值并附成员补丁 |
| S → C | `ru` | 成员表情，`u`/`a` 为 uid，`e` 为表情 id |
| S → C | `fd` | 强制断开，`c`/`code` 为原因码 |
| C → S | `rl` | `{"r": <roomNo>}`，主动离开房间并等待 ack |
| C → S | `cr` | `{"num": <gross>}`，上报账号累计点击总数 |
| C → S | `rk` | `{"u": <targetUid>}`，房主移出成员 |
| C → S | `rt` | `{"u": <targetUid>}`，转让房主 |
| C → S | `rc` | 无载荷点宠，或 `{"b": <roleId>, "c": <accessoryId>?}` 外观动作；每 socket 节流 50ms |
| C → S | `re` | `{"e": <emoteId>}`，发送表情；自动发送经 `RoomEmoteGate` 限流至 1 次/秒，手动发送不限 |

同一 socket 上同时只允许一个非幂等写命令等待 ack；迟到或旧连接代际的 ack 不生效。成员管理命令不乐观修改本地名单，以服务器快照/事件为准。

### 断线与错误码

- `80007`（房间不存在）：结束连接并清除房间状态（`RoomGone`）。
- `fd` 原因码：`90001` 停止自动重连但保留房间供手动重连；`90002` 或认证失败码触发重新登录；其他原因报告错误并停止自动重连。
- 普通断线按 `5 / 10 / 20 / 40 / 60 / 120s` 退避重连，之后维持 120s；仅在已登录且网络可用时触发。

## 5. 点击同步

- 仅在用户显式启用触摸方式后运行；房内复用当前房间 socket 发 `cr`，离房时使用个人大厅连接（`rm` 为当前用户 id，不订阅房间或发 `rl`）。
- 本机按账号分别记录已确认值、最新累计值和已尝试值，约每 30 秒检查一次并提交绝对累计总数（非增量或消费后余额）。
- 仅在收到成功 ack 后推进已确认值；认证失败使会话失效。未知业务错误（如 `80013`）不当作成功或认证失败，也不会立即重放同一累计快照，需出现更高累计数或资料对账后才再次提交。
- 连续 `10007` 限流会将间隔拉长到 60s / 120s，持续超限时暂停上报并保留本地待确认记录。锁屏/暂停时停止发起新上报，但已发出请求的回执仍会处理。
