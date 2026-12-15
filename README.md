# 短视频下载器（Android）

把一条公开的短视频/图集链接，解析成可选档位，然后下载。

点击链接 → 解析 → 选档 → 下载。单 Activity，Material 3 深色主题，无广告、无登录、不绕 DRM。

这是 [dsh-plugin-media-downloader](https://github.com/XinwangTao/dsh-plugin-media-downloader) 的安卓客户端：**同一份契约，两套独立实现**。

---

## 支持情况

下表按**实测结果**分档，不是按「代码里写了什么」。

| 平台 | 状态 | 说明 |
|---|---|---|
| **X / Twitter** | ✅ 端到端实测通过 | 视频多档位、图集多张、封面预览 |
| **抖音** | ✅ 端到端实测通过 | 视频档位 + 背景音乐独立成项 |
| **TikTok** | ⚠️ 解析器完整，本网络抖动 | 三路解析齐全；实测 3 次成功 2 次，失败为 `ECONNRESET` |
| **YouTube / Vimeo / 其它 yt-dlp 站点** | ⚠️ 代码支持，本网络连不上 | 失败在 yt-dlp 层，底层 `ConnectionReset`；换可连通的网络即可用 |

「连不上」不等于「不支持」：解析器在该跑的路径上都跑了，只是本机到对端的链路被重置。

## 功能

- **多资源分组**：一条帖子里的多个资源会被识别成「资源 1/2」「资源 2/2」。同一资源的多个画质档位只默认勾最好的那个；不同资源默认全部勾选
- **背景音乐独立**：抖音视频的音轨作为独立资源出现，可单独下载或跳过
- **封面预览**：解析结果卡顶部显示缩略图，下载前就能确认内容对不对
- **Range 续传**：断点续传，不从头再来
- **魔数校验**：下载完检查文件头，防止 CDN 返回的错误页被当成视频存下来
- **前台服务**：下载在通知栏里跑，切走也不中断

## 架构

### 三级解析链

| 层 | 实现 | 覆盖 |
|---|---|---|
| **P1** | 站点 API `POST /api/ajaxSearch` | `xdown.app` → X；`tikvideo.app` → 抖音 / TikTok |
| **P2** | yt-dlp 子进程 | yt-dlp 支持的上千个站点 |
| **P3** | 原生抓页 | 抖音 `_ROUTER_DATA`、TikTok `__UNIVERSAL_DATA_FOR_REHYDRATION__` |

**为什么 P1 优先**：这两个站点是**服务端抓取**。我们的请求只发到它们，由它们的服务器去取内容，再从签名网关（`dl.snapcdn.app`）回给我们。

这带来一个实实在在的能力：**即使原始 CDN 从本机不可达，内容照样能下**。实测 `pbs.twimg.com` 在本机 TLS 握手直接失败，但 X 的图集完整下载成功——因为下载走的是网关地址，而不是源站地址。

### 契约驱动

解析结果的 schema、错误码、`retryable` 语义全部由插件仓库的 `CONTRACT.md` 规定，本实现逐条对齐，并有 parity 测试守着两套实现不漂移。

错误码分两类，这个区分决定了「该等一等」还是「该换链接」：

| 类别 | 码 | 含义 |
|---|---|---|
| 终止性 | `INVALID_URL` / `NOT_FOUND` / `PRIVATE` | 链接本身的问题，重试不会改变判断 |
| 可重试 | `NETWORK_UNREACHABLE` / `RATE_LIMITED` / `EXTRACTION_FAILED` / `URL_EXPIRED` | 可能是这一刻的问题 |

### 重试规则

两处，都按契约实现：

1. **单个 provider**：遇 `NETWORK_UNREACHABLE` 退避 1100 ms、`RATE_LIMITED` 退避 3000 ms，各重试 1 次
2. **整条链**：全链失败后整链再跑 1 遍，仅限 `EXTRACTION_FAILED` / `URL_EXPIRED`，且必须有 provider 真的尝试过（纯 skip 的链重跑只会得到同一组 skip）

1100 ms 不是随手定的数：契约要求请求间隔 ≤ 1 次/秒，退避与限流共用同一个值，避免同一件事有两个数字。

## 构建

```bash
./gradlew :app:assembleRelease
```

产物：`app/build/outputs/apk/release/app-release.apk`

需要：

- JDK 21
- Android SDK（`compileSdk 36` / `build-tools 36.0.0`）
- 在 `local.properties` 里写 `sdk.dir=<你的 SDK 路径>` —— 这个文件是机器相关的，**不入库**

| 项 | 值 |
|---|---|
| `applicationId` | `com.shortvideo.downloader` |
| `minSdk` | 26 |
| `targetSdk` | 36 |
| `compileSdk` | 36 |
| ABI | `arm64-v8a` |

### 签名

`keystore/` 目录**不入库**（`.gitignore` 已排除 `*.jks` 和 `keystore.properties`）。公开仓库只有 debug 构建路径；要出 release 包，自己生成一套签名，在 `keystore/keystore.properties` 里填 `storeFile` / `storePassword` / `keyAlias` / `keyPassword`。

### 先下载 `app/libs/` 的三个 AAR

这三个文件**不在仓库里**，需要从 [Releases](https://github.com/XinwangTao/dsh-media-downloader-android/releases/latest) 下载后放进 `app/libs/`：

```
app/libs/common-0.14.0.aar     15,760 B      44 MB
app/libs/library-0.14.0.aar    46,009,610 B  43.88 MB
app/libs/ffmpeg-0.14.0.aar     62,204,615 B  59.32 MB
```

**建议用支持续传的工具下载**，不要用 `gh release download`：

```bash
aria2c -c -x 8 -s 8 --max-tries=5 --retry-wait=2 \
  https://github.com/XinwangTao/dsh-media-downloader-android/releases/download/v1.0.0/library-0.14.0.aar

# 或 curl（同样可续传）
curl -L -C - -O https://github.com/XinwangTao/dsh-media-downloader-android/releases/download/v1.0.0/ffmpeg-0.14.0.aar
```

实测：`gh release download` 在 35 分钟后以 `stream error: PROTOCOL_ERROR` 失败且不续传；`aria2c -c` 用 21 分钟完整下完，字节数精确一致。

**校验**（SHA256）：

```
4adaaf38c7ba72cd767457c3a1b1b5dcd326cb2359d554a8a616ed468f1ba5d2  common-0.14.0.aar
434f573c9c086301a906007a5cd10bb8f75405e5dec3e79d194d40e436058f86  library-0.14.0.aar
7595b88488c841b7dcded1fb6a1cc62a56fd9b3e9cd3de1784a0f1f418629dbd  ffmpeg-0.14.0.aar
```

它们是 [`youtubedl-android`](https://github.com/yausername/youtubedl-android) 0.14.0 的产物，被 `app/build.gradle.kts` 以 `implementation(files("libs/...aar"))` 本地引用。

**为什么不在仓库里**：103 MB 让 clone 大到实测失败的程度（`fatal: early EOF` on a 106 MB fetch）。一个拉不下来的仓库等于没有。放 Release 后源码只有 3 MB，clone 约 40 秒，需要构建的人多一步下载。

**为什么用本地 AAR 而不是 jitpack**：jitpack.io 在本项目的开发网络上返回 500，拿不到依赖就构建不了。如果你的网络能访问 jitpack，可以删掉 `app/libs/` 并把 `app/build.gradle.kts` 第 144–146 行的 `implementation(files(...))` 换成 jitpack 坐标。

`app/src/main/res/raw/ytdlp`（2.5 MB）不同：它是 yt-dlp 本体，随 App 打包，**已在仓库里**。

### 如果 AAPT2 起不来

部分机器上 Maven 的 aapt2 artifact 启动失败（`AAPT2 ... Daemon #0: Daemon startup failed`）。指向 SDK 自带的 `aapt2.exe` 可解，但那是**机器配置**（含绝对路径），放在用户级 `~/.gradle/gradle.properties`：

```properties
android.aapt2FromMavenOverride=D\:\\<sdk>\\build-tools\\36.0.0\\aapt2.exe
```

不要写进项目里的 `gradle.properties` —— 别人克隆下来会因为那个路径不存在而构建失败。

## 测试

```bash
./gradlew :app:testDebugUnitTest
```

**264 个 JVM 单测**，覆盖：契约错误码映射、解析链升级与重试、纯函数选择逻辑（分组/默认勾选/排序）、封面 URL 选择、下载客户端配置、输入归一化。

不看缓存假绿：怀疑结果时删掉 `app/build/test-results/testDebugUnitTest` 重跑，不要加 `--rerun-tasks`（在部分机器上会触发 AAPT2 守护进程故障）。

## 已知限制

- **抖音封面预览在部分设备上不显示**。抖音的 `cover` 是一张独立的 webp，没有任何 asset 与之对应，只能直接请求源站；而部分手机（实测带 VPN 隧道）把 `douyinpic.com` 解析到 `198.18.0.67`（fake-IP 段）导致连不上。App 侧无法修复，做法是静默不显示，而不是显示一张错图。
- **手机网络间歇性不可达**。实测出现过「ICMP 通、TCP/TLS 超时、几分钟后自愈」的形态（与 VPN 隧道重连把既有连接打成黑洞吻合）。这类失败会被如实报成「网络不可达」，并提供「重试」按钮——连接级的重试也在，但无法覆盖对端长时间不可达。
- **YouTube / Vimeo 在受限网络下不可用**，原因是链路被重置，不是解析器缺失。

## 相关

- [dsh-plugin-media-downloader](https://github.com/XinwangTao/dsh-plugin-media-downloader) —— 同契约的 DSH 插件实现，含 `CONTRACT.md` 与全部实测语料

## 许可证

MIT，见 [LICENSE](LICENSE)。
