# t4 验收证据（安卓 App：粘贴 → 解析 → 选档 → 下载 → 历史）

本目录里**每一张图、每一个文件都是当前二进制（app-debug.apk，见下方版本锚点）的产物**。
历史产物已删除，不留在目录里，避免 verifier 拿错文件。

## 版本锚点（t5/t8 用）

```
applicationId = com.shortvideo.downloader
versionName   = 1.0.0
versionCode   = 2
minSdk 26 / targetSdk 36 / compileSdk 36
apk_bytes     = 7,265,075
apk_sha256    = 7958ad4ed5d6e280e849ae88a1138828a00af5d7e1b3450652ea37cd0cd1a3ac
lastUpdateTime= 2026-12-09 15:25:00
adb serial    = adb-afa99023-q6q7Cb._adb-tls-connect._tcp（由 tools/android/device.ps1 动态解析，未硬编码）
```

## 构建与测试

```
gradlew :app:assembleDebug      → BUILD SUCCESSFUL
gradlew :app:testDebugUnitTest  → 43 tests, 0 failures
    ContractParityTest  19   契约语料双实现一致性（正例 2 + 负例 6 + 不变式 11）
    ResponseTextTest    24   输入归一化（实体单层解码 / ASCII 白名单 / 分隔符 / DIRECT-EMBEDDED）
```

## 端到端（抖音，真实分享文本）

输入用**真实分享产物**，不是干净链接：

```
5.89 复制打开抖音，看看【The wang的作品】大肥鱼AI助力，一张图就能画PCB✨ https://v.douyin.com/wbFtQ58c5NI/ :6pm 05/26 Q@K.Ji kcN:/
```

因为本机 ROM 禁掉 `input text` / `input keyevent`（tap 与 uiautomator dump 正常），
入口走 `ACTION_SEND`（也是真实功能："分享到下载器"），详见 `e2e.ps1`：

```
adb shell am start -a android.intent.action.SEND -t text/plain \
  --es android.intent.extra.TEXT '<blob>' -n com.shortvideo.downloader/.MainActivity
```

实测结果：

| 项 | 值 |
|---|---|
| 输入框 | `https://v.douyin.com/wbFtQ58c5NI/`（从整段分享文本抽出，尾部 ` :6pm 05/26 Q@K.Ji kcN:/` 未被吞） |
| 解析 | `平台 douyin · 时长 30.0s · 3 个档位 · 由 tikvideo.api/ajaxSearch 解析 · 2 条提示` |
| 档位 | `Download MP4 [1]`（720×1280, 2.4 MB）/ `Download MP4 HD`（576×1024, 2.0 MB）/ `Download MP3`（471 KB） |
| 落地 | 9 s 后 `/sdcard/Download/TikVideo.App_7716565742293000379.mp4`，2,532,434 B |
| ffprobe | `h264` 720×1280 + `aac`，`30.000000 s`，`mov,mp4,m4a,3gp,3g2,mj2` |
| sha256 | `ea1dff29e848dd2ab60aa5a3e5fe5c00670e12be88eb59c60975ef084659118b` ← **与 fixtures/measurements.json 逐字节一致** |

三条设计要害在截图里可见：

1. **3 个档位，不是 4**：`source_url` 精确去重把 4 个媒体锚点收敛成 3 个（`ASSET_DEDUPED`）。
2. **720×1280 排在 HD 576×1024 之前**：排序只看 `quality`（短边 measured），不看 `is_hd_hint`。
3. **`(3050p)` 显示为「由 URL 推导 2160p」**：标签用长边、契约用短边，两者背离被如实展示（见 `08-x-resolved.png`）。

## 文件清单

| 文件 | 内容 |
|---|---|
| `01-idle.png` | 空态：输入框 + 空态文案 + 网络自检 |
| `02-resolved.png` | 抖音解析结果：3 档位、排序、实测证据、时效 |
| `07-final-complete.png` | **主证据**：标题不被状态栏遮挡 + 3 档位 + 下载完成记录（MediaStore URI） |
| `08-x-resolved.png` | 第二平台 x：6 档位、(1524p)→1080p、(1016p)→720p、(676p)→实测 480×676 |
| `05-negative.png` | 负例：`链接不合法或不受支持` + 上游原文 + 完整链路 `xdown(error) → tikvideo(skipped)` |
| `douyin_720p.mp4` | 实机下载后 `adb pull` 的原始文件（2,532,434 B，sha256 见上） |
| `e2e.ps1` | 可复现的端到端脚本（SEND → 解析 → 下载 → 等落地），序列号动态解析 |

## 负例

| 输入 | 结果 |
|---|---|
| 纯中文、无链接 | `链接不合法或不受支持` + `输入为空，没有发起任何请求`，**0 请求**（预检拦下，单测证明） |
| 有链接但不可解析（example.com） | `INVALID_URL`，`retryable=false`，保留上游原文与完整 `provider_chain` |

## 与契约的对照点

- `statusCode` 判错而非 `status`（`status:"ok"` + `statusCode:404` 仍报 NOT_FOUND）
- 实体解码**单层**且只认 `&amp;`/`&nbsp;` 及其数字形式，其余原样（不复用递归的 `Text.decodeEntities`）
- `quality` 只来自 `measured` / `derived-url`，`null` 不补全
- 去重按 `source_url` 精确匹配；`labels` 合并
- `suggested_filename` 白名单净化（含 Windows 保留名、≤120）
- 下载前 `assertFresh`；403/410 只重解析不重试死 URL
- 只持久化元数据与**页面 URL**，绝不落签名 URL（重试必然重解析）
- `provider_chain` 含 skipped（`xdown(error) → tikvideo(skipped)` 在负例截图里可见）
