# 实测证据（2026-12-09）

本文件记录**数字是怎么来的**，便于任何人复核。原始字节见 `raw/`，实测数据见 `measurements.json`。

## 1. 测量（ffprobe，离线，0 次请求）

| 标签 | 文件名 | 分辨率 | quality | 字节 | sha256 | 容器/编码 |
|---|---|---|---|---|---|---|
| `Download MP4 (676p)` | `XDown.app_kY3Zzvhg3huy9D-y_676p.mp4` | 480×676 | 480 | 1,638,847 | `aa8641750514109dd5eb783d28ae780c450c7b02d9d6ea3700703b0b3156c91a` | mp4 h264/aac 25.000s |
| `Download MP4 [1]` | `TikVideo.App_7716565742293000379.mp4` | 720×1280 | 720 | 2,532,434 | `ea1dff29e848dd2ab60aa5a3e5fe5c00670e12be88eb59c60975ef084659118b` | mp4 h264/aac 30.000s |
| `Download MP4 HD` | `TikVideo.App_7716565742293000379-hd.mp4` | 576×1024 | 576 | 2,123,729 | `43cbae6b1b6a00de8299da9314e3270a8f06d2de65c72748775dcc6fa6101d99` | mp4 h264/aac 30.000s |
| `Download MP3` | `TikVideo.App_7716565742293000379.mp3` | — | null | 481,892 | `0842abb53370df6af99a5938bc721b490706f91be1d7934d12f282b80c809a28` | mp3 30.041s |

裁定 `quality` 的两条硬事实：

- `Download MP4 HD` = **576×1024** < `Download MP4 [1]` = **720×1280**。
  标签里的 "HD" 与画质无关。`b_douyin.json` 因此带 `HD_HINT_CONTRADICTED` 警告。
- X 的标签 `(3050p)` 对应 `2160x3050`：标签取**长边**，契约取**短边**（2160）。
  5 个渲染全部如此，`a_x.json` 因此带 5 条 `LABEL_USES_LONG_SIDE`。

## 2. 复核 X 676p 档的字节数（跨运行一致性）

本次独立经 `dl.snapcdn.app` 网关重新下载 `(676p)` 档：

```
HTTP 200  content-type: video/mp4  content-length: 1638847
bytes: 1638847   magic: 00000000 66747970 ("ftyp" @4)
sha256: aa8641750514109dd5eb783d28ae780c450c7b02d9d6ea3700703b0b3156c91a
```

与任务书里既有的 `1,638,847 bytes / 首字节 00000020` 完全一致 —— 同一档位两次独立下载字节数相同，
说明网关是稳定透传而非动态转码。首字节 `00000020` 是 `ftyp` box 的 length 字段（大端 0x20=32），
`ftyp` 魔数位于 offset 4，所以校验器读 offset 4 而不是 0。

## 3. 抖音响应稳定性（两次独立采集）

| 采集 | 时刻 | 响应字节 | `data` 长度 | 媒体锚点 | 去重后 asset | 文件名 |
|---|---|---|---|---|---|---|
| 任务书既有 `tik.json` | 12:02 | 7,233 | 6,805 | 4 | 3 | `TikVideo.App_7716565742293000379{,-hd}.mp4` / `.mp3` |
| 本次 `b_douyin_tikvideo.json` | 12:08 | 7,231 | 6,805 | 4 | 3 | 完全相同 |

`data` 长度一致、文件名一致、锚点数一致；差异只在签名参数与时间戳。
结论：该 provider 的 HTML 形状在当前是稳定的，语料可当作回归基线。

## 4. 上游错误形态（逐字）

```json
{"status":"ok","statusCode":326,"msg":"Invalid link. Enter the Twitter url and try again!"}
{"status":"ok","statusCode":404,"msg":"Video not found. Maybe the video is private or blocked."}
```

两条都是 **HTTP 200 + `status:"ok"`**。
任何以 `status` 判成功/失败的实现都会把这两种失败当成功 —— 这是本契约把
`statusCode` 列为唯一判据的原因（CONTRACT.md §3.2）。

### 4.1 平台覆盖差异（实测事故）

`tikvideo.app` 收到 X 链接时返回 326，但语义是「不属于本平台」：

```json
{"status":"ok","statusCode":326,"p":"twitter",
 "msg":"The link you want to download belongs to Twitter (X). Use <a ... xdown.app ...> to download this content."}
```

同一 URL（`status/1000000000000000000`）在一次运行里的完整链路：

```
xdown.app    -> 404  {"msg":"Video not found. Maybe the video is private or blocked."}
tikvideo.app -> 326  {"p":"twitter","msg":"belongs to Twitter (X) ... use xdown.app"}
正确结果：NOT_FOUND（terminal）      错误结果：INVALID_URL（被 fallback 覆盖）
```

契约据此增加两条规则：终止性错误立即停止升级（§3.4）、
「不支持的平台」记为 `skipped` 而不是错误（§3.4.1）。
两份响应都已落盘为快照，可复放。

## 5. 可达性（逐域）

| 目标 | 结果 | 证据 |
|---|---|---|
| `xdown.app` | 可达，`/api/ajaxSearch` HTTP 200 | 6 次成功 |
| `tikvideo.app` | 可达，HTTP 200 | 3 次成功 |
| `dl.snapcdn.app` | 可达，HTTP 200 `video/mp4` | 1,638,847 B |
| `v.douyin.com`（直连） | 8s 超时 | `TimeoutError`，`neg_003` |
| `v.douyin.invalid` | DNS 不解析 | `ENOTFOUND`，`neg_004` |
| `xdown.app.invalid` | DNS 不解析 | `ENOTFOUND`，`neg_005` |

> 直连超时用 8s 预算测出，而不是 30s：只为确认"不可达"，不需要等满默认超时。
> 这条也解释了为什么 P3（原生抓取）在本机是 `skipped` 而不是"待实现"。

## 6. 请求日志（完整，`tools/probe/logs/requests.jsonl`）

全部 13 次请求，含采集、负例、线上验证与媒体下载。间隔按**发起时刻**计算。

| # | 发起时刻 (UTC) | 间隔 ms | 方法 | 主机 | 结果 | 字节 |
|---|---|---|---|---|---|---|
| 1 | 04:06:26.027 | — | POST | xdown.app | 200 | 5,436 |
| 2 | 04:07:47.349 | 81,322 | POST | xdown.app | 200 | 91 (`statusCode:326`) |
| 3 | 04:07:48.447 | 1,098 | POST | xdown.app | 200 | 96 (`statusCode:404`) |
| 4 | 04:07:51.228 | 2,781 | GET | v.douyin.com | TimeoutError | — |
| 5 | 04:07:59.247 | 8,019 | GET | v.douyin.invalid | ENOTFOUND | — |
| 6 | 04:08:27.905 | 28,658 | POST | tikvideo.app | 200 | 7,231 |
| 7 | 04:08:28.911 | 1,006 | POST | xdown.app.invalid | ENOTFOUND | — |
| 8 | 04:08:44.473 | 15,562 | GET | dl.snapcdn.app | 200 | 1,638,847 |
| 9 | 04:15:43.727 | 419,254 | POST | xdown.app | 200 | 5,436 |
| 10 | 04:15:46.105 | 2,378 | POST | tikvideo.app | 200 | 7,231 |
| 11 | 04:16:11.918 | 25,813 | POST | xdown.app | 200 | 5,436 |
| 12 | 04:16:33.293 | 21,375 | POST | xdown.app | 200 | 5,436 |
| 13 | 04:16:34.857 | 1,564 | POST | tikvideo.app | 200 | 7,231 |

**最小间隔 1,006 ms ≥ 1,000 ms**，串行，无并发，无自动重试。

> 日志同时写 `started_at` 与 `finished_at`。只记完成时刻会让
> #4（8.0s 超时）→ #5（0.07s 快速失败）看起来像 77 ms 的违规间隔，
> 实际两次**发起**相隔 8,019 ms。审计一律用 `epoch_ms`（发起时刻）。
> #1 写于字段改名之前，`started_at` 缺失，但 `epoch_ms` 完整。

## 7. 未验证项（不假装验证过）

| 项 | 状态 |
|---|---|
| 手机侧网络对 `xdown.app` / `dl.snapcdn.app` 的可达性 | 未测（属安卓 owner 的连通性探针） |
| 安卓端解析结果与 Node 一致 | 待 Kotlin 侧用同一套 `fixtures/` 自证 |
| tiktok 平台正向链路 | 未测 |
| 429 限流形态 | 未构造（不主动触发第三方限流） |
| `URL_EXPIRED` 真实语料 | 未构造（需等签名自然过期；仅 `assertFresh()` 单测覆盖） |
