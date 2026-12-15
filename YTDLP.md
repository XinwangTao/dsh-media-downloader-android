# yt-dlp 集成（P2 Provider）

> 状态：**崩溃已修复并在真机验证；解析链已接通；下载链已接通但真机 E2E 未完成**（设备反复掉线，见文末）。

## 1. 选型（按 t13 结论，未自行另选）

| 项 | 取值 | 依据 |
|---|---|---|
| 库 | `com.github.yausername.youtubedl-android` **0.14.0** | jitpack 从未构建 0.16+（上游 0.18.1）；0.14.0/0.15.0 是唯一可解析版本 |
| 模块 | `library` + `common` + `ffmpeg` | YouTube 1080p+ 是 DASH 分离流，不合并等于只做一半 |
| 引入方式 | `files("libs/*.aar")` | jitpack.io 对本网络返回 **500**（实测），AAR 已本地镜像 |
| ABI | `abiFilters += "arm64-v8a"` | 全 ABI 约 101 MB；单 ABI debug 35.9 MB / release 34.4 MB |

## 2. 三个构建开关（缺一不可）

```kotlin
ndk { abiFilters += listOf("arm64-v8a") }
packaging { jniLibs { useLegacyPackaging = true } }
// 以及 AndroidManifest 的 android:extractNativeLibs="true"
```

**`extractNativeLibs=true` 是硬生命线**：库把 CPython 伪装成 `libpython.so`，靠系统解包到
`nativeLibraryDir` 时自动给 0755 执行位。设 `false` → 初始化直接失败。

## 3. 崩溃修复（t22，已在真机验证）

`Resolver.resolveLive` 曾对链中每个 provider 执行 `providerId.host!!`，而 `YT_DLP("yt-dlp", null, null)`。
→ 任何非 x/抖音/TikTok 的链接（YouTube、Instagram、Vimeo…）**必崩**。

修法：把分派决策抽成纯函数 `planFor(providerId) -> ProviderPlan`，**永不强制解包**：

```kotlin
internal fun planFor(providerId: ProviderId): ProviderPlan = when (providerId) {
    ProviderId.YT_DLP -> ProviderPlan.YtDlp            // 进程，不是 HTTP
    else -> providerId.host?.let { h ->
        providerId.endpoint?.let { e -> ProviderPlan.Http(h, e) }
    } ?: ProviderPlan.Unreachable("…")                 // 有声明但不可达：记录，不崩
}
```

抽成纯函数的原因：null 守卫若留在循环里，YT_DLP 分支先 `continue` 使它**永远不可达**，
突变（改回 `!!`）无法被任何测试抓到。抽出后 `planFor(NATIVE_DOUYIN)` 立刻暴露。

## 4. 真机实测：三个只能上机才发现的缺陷

### 缺陷 1 — 把 yt-dlp 参数当命令行

`YtDlpArgs.buildMergeArgs` 返回的是 **yt-dlp 的参数表**（`[url, --no-playlist, …]`），
因为可执行文件由库管理（`packages/python` + `libpython.so`，不在 PATH）。
直接丢给 `ProcessBuilder` 会尝试执行那个 URL → `yt-dlp 退出码 -1`。

修法：`MergeEngine` 的 `runner` 走库的 `YoutubeDL.execute` + `addCommands`。

### 缺陷 2 — `null` 进度回调让库内部 NPE

```
FATAL EXCEPTION: Thread-7
java.lang.NullPointerException: Attempt to invoke interface method
 'void com.yausername.youtubedl_android.DownloadProgressCallback.onProgressUpdate(float, long, java.lang.String)'
 'on a null object reference
  at StreamProcessExtractor.processOutputLine(StreamProcessExtractor.java:61)
```

`-J` 探测不出 `[download]` 行，所以探测路径侥幸没炸；一旦真下载就崩。
修法：传真实 `DownloadProgressCallback`（顺带拿到进度）。

### 缺陷 3 — ffprobe 报 `libavdevice.so not found`：**不是 AAR 缺能力，是我们没给环境**

第一次的结论是「`libffprobe.so` 是门面，此 AAR 里 ffprobe 不可用」，因此把探测降级成
`ffmpeg -i` + 正则解析 stderr。**这个归因是错的**，三组测量推翻了它：

**测量 1 — 它是能跑的 PIE 可执行文件（不是门面类）**
```
libffprobe.so  e_type=ET_DYN  PT_INTERP=true  PT_LOAD=4  p_align=[4096×4]  size=193,968
libffmpeg.so   同上（同构）
```
（门面是 `classes.jar` 里的 `FFmpeg.class`，不是这个 .so。）

**测量 2 — 它「找不到」的库其实就在包里**
```
libffmpeg.zip.so 解出 usr/lib/:
  libavdevice.so     51,344
  libavcodec.so  22,001,496
  libavformat.so  3,503,880
  libavfilter.so  4,568,616
  libavutil.so      569,344
  libswresample.so   92,712
  libswscale.so     537,872
  libpostproc.so     37,552
```

**测量 3 — 两个二进制都没有 RUNPATH，必须由调用方给搜索路径**
```
libffprobe.so  RUNPATH=None  RPATH=None
               NEEDED=[libm, libz, libavdevice, libavfilter, libavformat,
                       libavcodec, libpostproc, libswresample, libswscale, libavutil, libc]
libffmpeg.so   同上
```

而 youtubedl-android 自己的 `execute()` 恰恰设置了 `LD_LIBRARY_PATH`
（值 = `<python>/usr/lib:<ffmpeg>/usr/lib:<aria2c>/usr/lib`）—— 这就是为什么
**yt-dlp 能跑、`-J` 能出 JSON，而我们的裸 spawn 不能**。

**修法**：`MergeEngine.processRunner(env)` 注入环境变量，路径由 `FfmpegLocator.librarySearchPath()` 推导：

```kotlin
fun librarySearchPath(unpackRoot: File): String = listOf("ffmpeg", "python", "aria2c")
    .joinToString(":") { File(unpackRoot, "youtubedl-android/packages/$it/usr/lib").path }
```

同时把探测顺序改回 **ffprobe 优先、ffmpeg stderr 兜底**（`Probers.preferred`）：
ffprobe 给的是结构化 `codec_type` 字段，且项目本来就有 `FfprobeJson` 的测试；
`ffmpeg -i` 的正则解析只作为「ffprobe 起不来时」的降级，不该是主路径。

> 教训：**「这个组件不可用」和「我没有提供它运行的条件」是两个结论，前者会让人永久放弃一个可用能力。**
> 判断前先看 ELF 的 `NEEDED` 与 `RUNPATH`，不要只凭一行 linker 报错就归因。

## 5. 二进制定位（两处都与我最初的猜测不同）

| 二进制 | 实际位置 | 说明 |
|---|---|---|
| ffmpeg | `<noBackupFilesDir>/youtubedl-android/packages/ffmpeg/ffmpeg` | `initFFmpeg` 先 `deleteQuietly` 再 `mkdirs` 再 unzip `libffmpeg.zip.so`（字节码确认）。**不在 filesDir** |
| ffprobe | `nativeLibraryDir/libffprobe.so` | 真 ELF 但链接缺失库，**不可用** |
| yt-dlp 脚本 | `<noBackupFilesDir>/youtubedl-android/yt-dlp/yt-dlp` | 在 root 下，**不在 `packages/` 下** |

`FfmpegLocator.resolveBinaries(unpackRoots=…)` 按上述顺序解析，并允许配置覆盖。

## 6. 链路对齐

| 平台 | 插件 `chain.mjs` | 安卓 `ProviderId.chainFor` | 一致 |
|---|---|---|---|
| x | `[p1,p2,p3]` | `[XDOWN_API, TIKVIDEO_API]` | ✅ |
| douyin | `[p1,p2,p3]` | `[TIKVIDEO_API, XDOWN_API]` | ✅ |
| tiktok | `[p1,p2,p3]` | `[TIKVIDEO_API, XDOWN_API]` | ✅ |
| **unknown** | **`[p2,p1,p3]`** | **`[YT_DLP, XDOWN_API, TIKVIDEO_API]`** | ✅ |

契约的 `platform` 枚举**没有**新增 `other`：yt-dlp 结果的 `platform` 仍是 `unknown`，
`provider` 为 `yt-dlp`。

## 7. 错误语义（与插件逐条一致）

| 进程结果 | 契约码 | retryable |
|---|---|---|
| 不可用/初始化失败 | **`code = null`（skipped）** | — |
| 超时 | `NETWORK_UNREACHABLE` | ✅ |
| "Unsupported URL" | **`code = null`（skipped）** | — |
| private / login required | `PRIVATE` | ❌ |
| gone / removed / 404 | `NOT_FOUND` | ❌ |
| 其他非零 | `EXTRACTION_FAILED` | ✅ |

`skipped` 带码在 `Classification.init` 里被 `require(!skipped || code == null)` 结构性阻止。

## 8. 真机验证结果（Release 版，arm64）

### ✅ 已验证

**崩溃修复** —— YouTube 链接（`https://www.youtube.com/watch?v=aqz-KE-bpKQ`）：

```
界面：内容受保护，无法访问
      内容为私密/需登录：ERROR: [youtube] aqz-KE-bpKQ: Sign in to confirm you're not a bot
      failure_stage=resolve · hint=ytdlp_private · retryable=false
      yt-dlp(error) → xdown.api/ajaxSearch(skipped) → tikvideo.api/ajaxSearch(skipped)
进程：存活（无 FATAL，crash buffer 为空）
```

这条同时证明三件事：**不崩**、**yt-dlp 真的跑了**（拿到 YouTube 真实响应）、
**错误映射正确**（`Sign in to confirm` → PRIVATE，terminal，链在此断）。

**init 成功**（日志）：`I YtDlp: init: reusing cached state (stage=done)`
→ 之前长期悬置的「`init()` 到底行不行」有了答案：**能行**。

**直链解析** —— `https://www.w3schools.com/html/mov_bbb.mp4`：

```
界面：平台 unknown · 1 个档位 · 由 yt-dlp 解析 · 1 条提示
      Download Video (mp4) / mp4 · CDN 直链
```

### ❌ 未完成

**下载 → 合并 → 落地 → ffprobe 双流** 的端到端未跑通。真机在最后一次重试时掉线
（`ping <phone-lan-ip>` False、`adb devices` 空），未能取得最终结果。
已修复到「ffmpeg 定位」这一步，但**没有证据**表明合并产物同时含视频与音频。

## 9. 待续（设备回来后）

```powershell
adb install -r android-app\app\build\outputs\apk\release\app-release.apk
adb logcat -c
adb shell "am start -a android.intent.action.SEND -t text/plain \
  --es android.intent.extra.TEXT 'https://www.w3schools.com/html/mov_bbb.mp4' \
  -n com.shortvideo.downloader/.MainActivity"
# uiautomator 取 button_resolve 坐标点击 → 取「下载选中档位」点击
adb shell "ls -l /sdcard/Download/ | tail -3"
adb pull <file>  &&  ffprobe -v error -show_entries stream=codec_type -of json <file>
```

合格标准：`ffprobe` 输出**同时含 `video` 与 `audio`**，且 `size > 0`。

## 10. 六条元教训（都来自本模块的真实翻车）

### 10.1 纠正一个错误结论时，必须清点它散布的所有位置

缺陷 3 的错误结论（「`libffprobe.so` 是门面，此 AAR 不可用」）被写下之后，
**代码改了、`YTDLP.md` 改了，但 `StreamProber.kt` 的文件头 KDoc 里还留着旧结论** ——
而那段 KDoc 就在 `fun interface StreamProber` 正上方，是下一个人最先读到的地方。

| 载体 | 谁读它 | 当时状态 |
|---|---|---|
| 对话 / 报告 | 队长 | 已更正 |
| `YTDLP.md` §4 | 主动查文档的人 | 已更正 |
| `StreamProber.kt` KDoc | **顺代码找过来的人** | **仍是错的** |

**留着旧结论的注释比没有注释更糟**，因为它带着作者权威。纠正结论时要问：
「这个结论还在哪些地方以陈述句出现？」—— 文档、注释、测试名、提交说明、任务描述。

### 10.2 `?:` 兜底本身就是一条编造通道

进度显示出现过**同一个谎的两种形态**：

```
原来：total = 10_000（硬编码）      → "45%  4.4 KB/9.8 KB"    假的大数字
兜底：total = p.total ?: task.totalBytes
      percent-only 时 total=null   → "0 B / 50 MB" 冻结 0%     不动的假分母
```

两者都是把**另一个时刻的知识**当成**当前时刻的事实**。

**规则：兜底值必须来自同一时刻、同一信息源。** 跨时刻兜底 = 编造。

### 10.3 作者归属也是归因的一部分

本轮队长直接改过一次 `android-app/` 的代码（`StreamProber.kt` 的 KDoc，仅注释、无逻辑）。
> **captain 直接改（2026-12-10）：** `StreamProber.kt` 文件头 KDoc 重写 ——
> 补文件搬家指针、修正「ffprobe 不可用」的错误结论、写明 `LD_LIBRARY_PATH` 要求。
> 只改注释，未触碰逻辑；改后 163 tests / 0 failures，assembleRelease 成功。

不标出来，下次追责就看不出这行是谁写的。「归因到不可复用的地方等于放弃改进」——
**作者归属同样是归因**。

### 10.4 声明改写范围前先 grep，不要反推

本模块两次因为「凭印象列文件清单」而卡住：

| 次数 | 我列的范围 | 实际必须改的 | 怎么发现的 |
|---|---|---|---|
| t24 | `YtDlpMerge.kt` | `StreamProber.kt` | 探测层在 t22 已拆走，我沿用旧布局 |
| t26 | 5 个文件 | 还要 `ui/Adapters.kt`、`ui/MainViewModel.kt` | `Format.errorText` 的 `stage` 有默认值，漏改也能全绿 |

共同点：**从「我改了什么」反推「谁会被影响」，而不是正向 grep「谁在调用」。**

规则：
1. **先 grep 调用点，再声明范围。**
2. **带默认值的参数是重灾区** —— 加了可选参数后，漏改调用点不会编译失败、测试也不覆盖，
   于是「接线没做」静默通过。加可选参数时必须同时 grep 全部调用点并逐个确认。
3. 声明范围时附上 grep 输出，让清单可核对而不是看起来可信。

### 10.5 一个错误结论流出时，论据作者与背书者是两个错

2026-12-10，无 host 的 `326` 该判 `skipped` 还是 `INVALID_URL`：

| 谁 | 错 | 教训 |
|---|---|---|
| android-dev | 用 live 不可达路径的后果论证可达行为 | 先确认路径可达性，再谈后果 |
| captain | 没验证前提就裁定，并用裁定权威确认 | 裁定前必须自己复现前提 |

**为什么必须分开记：** 队长最初的表述是「这是我的错，不是你的」。这看起来是揽责，
实际效果是**让教训失去归属** —— 「不要用不可达路径的后果论证可达行为」这条本来是从
android-dev 流出去的，若归给队长，android-dev 就不需要内化它。**过度揽责和推卸责任
在这一点上等价：都让该改的人没改。**

被采纳的原始论据（android-dev 写在 t30 任务描述里）：

> 对垃圾输入报 skipped，等于让调用方拿着垃圾去试遍所有 provider

核查结果：该路径在 live **不可达**。`Resolver.resolveLive` 在发出任何请求前就拦下：

```
Resolver.kt:231        if (!ResponseText.isHttpUrl(url))  → INVALID_URL + hint=preflight
ResponseText.kt:110    URL_PATTERN.matches(t) && !host.isNullOrEmpty()   ← host 必须非空
```

**后果并不存在，论证因此无效。** 而它被写进两个实现，还带着「已裁决」标签。

规则：
1. **captain 采纳下属论据前必须独立复现其前提。** 下属诚实标注「这是我的解释不是契约原文」时，
   **那不是免责声明，是核查请求** —— 它标的是「此处证据不足，请验证」，不是「我免责了」。
2. **裁定会消灭质疑。** 一条普通错误别人还会怀疑；一条带「已裁决」的错误，下一个人默认它已被验证过。
   这与 §10.1「留着旧结论的注释带着作者权威」是同一机制，只是权威来源从「代码注释」换成了「决策记录」。
3. 归因时**按错的性质拆分**（论据错 / 背书错），不要按人合并。

### 10.6 脑内缓存的文件内容也是跨时刻兜底

并行团队里，**一个事实读一次只在读的那一刻有效。**

实例：android-dev 依据 12:2x 读到的 `fixtures/negative/neg_001_invalid_url.json` 内容，
预测「把无 host 改成 skipped 会让 parity 变红」；实际全绿 —— 因为 prober 在 **12:37**
把该 fixture 改指向 `neg_own_host_malformed_326.json`，并在
`fixtures/raw/neg_invalid_xdown.json` 新增了 `expect_outcome: "skipped"`。

**这不是「预测错了」，是「拿旧内容做新推断」。**

与 §10.2「跨时刻兜底 = 编造」同源 —— 那里兜底的是代码里的变量，这里兜底的是我脑内的副本：

| §10.2 | 本节的镜像 |
|---|---|
| `p.total ?: task.totalBytes` | 「我上次读到的文件内容」 |
| 另一个时刻的知识 | 另一个时刻的文件状态 |
| 当成当前事实使用 | 当成当前事实引用 |

### 同一个下午三处独立踩坑，机制完全相同

| 谁 | 场景 |
|---|---|
| android-dev | 依据 12:2x 读到的 `neg_001_invalid_url.json` 预测 parity 会红，实际 prober 在 12:37 改了指向 |
| **captain** | 依据更早读到的 `Contract.kt` 说「安卓还是 `return false`，待改」，实际 android-dev 在 12:46 已改为 `return true` |
| **prober** | 采信 captain 的**转述**而非重读 `Contract.kt`，把「待 android-dev 改为 `return true`」**写进契约正文** |

**第三行最值得记：转述会传播旧状态。**

前两行是「自己的记忆过期」，第三行是「**别人的记忆过期，经由我固化**」：

- 第一手观察者过期 → 他自己错，错误在对话里，会被人纠正
- 转述者照抄 → **错误进入契约正文，带着文档权威，此后无人质疑**

规则：

1. 并行协作中，**声称「文件内容是 X」之前必须重读**；引用他人写作用域内的文件时尤其如此。
   对方正在改，你的缓存一定会过期。
2. **不接受转述作为事实依据。** 别人说「X 还是老样子」，那是他的观察，不是我的证据。
   尤其是「待某人修改」这类断言 —— 它描述的是**状态**，而状态变化最快。
3. 文档里写「待改」时**必须当场重读**。这类句子最容易过期，因为**它预期自己会过期，
   却没人负责回来删它。**

> **写失效条件比写结论更省事 —— 结论会过期，失效条件不会。**（prober）
> 一个只写「当前等价」的契约，半年后没人知道能不能信；
> 写了「放宽提取规则时失效」，读的人自己就能判断还成不成立。

## 11. t33 回滚记录：无 host 的 326 改判 skipped

| 项 | 旧行为 | 新行为 |
|---|---|---|
| `Contract.kt` | `host.isNullOrBlank() → return false` | `host.isNullOrBlank() → return true` |
| 结果 | 落入 `fromUpstreamBody` 的 `326 → INVALID_URL`（**终止性**） | 判 skipped，不认领 |
| 用户可重试 | 否 | 是（`EXTRACTION_FAILED`，`retryable=true`） |
| `attempt.outcome` | `error` | `skipped` |
| replay 的 `error.hint` | `not_a_supported_link` | `provider_skipped` |

**定级：本次改动对 live 行为零影响。** 该分支在 live 不可达（见 §10.5 的 preflight 证据），
所以用户不会观察到任何变化。它修正的是**规则诚实性**（不在 P1 层颁 preflight 的结论）与
**replay 诚实性**（回放不该给出 live 到不了的判定）。

**不要把它当成用户可见的 bug 修复来排期。** 真正的用户可见修复是 yt-dlp 自更新
（`Unable to extract uploader id`，见 §8 未完成项）。

### 11.1 为什么两种「到 skipped」的理由必须分开写

`Contract.kt` 的注释里固定了这句话：

> Both return `true` = "we are not claiming this link", but for **opposite epistemic reasons**:
> (1) knows the link is foreign, (2) does not know.

| 输入 | 我们知道什么 | 别的 provider 该试吗 |
|---|---|---|
| `https://vimeo.com/…` | **知道**是外域（host 存在，`detectPlatform` 不认） | 是 —— 可能它能处理 |
| `"this is not a url"` | **什么都不知道**（连 host 都没有，无从比对覆盖表） | 是，但理由是「不认领」而非「外域」 |

两者结论相同**纯属巧合**。若把注释写成「无 host 也属于不覆盖」，下一个人会以为这是覆盖表的
一条规则，从而在别处做出错误推广 —— 这与 §10.1「留着旧结论的注释」是同一类风险。

### 11.2 三条测试互相独立

| 测试 | 覆盖 | 为什么不能合并 |
|---|---|---|
| `a foreign host is skipped because the provider does not cover it` | vimeo / youtube（**有 host**） | 覆盖表判定的正向证据 |
| `a string with no host is skipped because coverage is unknowable` | 4 种垃圾输入 + vimeo 对照 | 无 host 的**认识论**理由，必须与上一行可区分 |
| `replay of a 326 for an unparseable url is a skip` | 真实快照 `neg_invalid_xdown.json` | 守的是 **replay 路径**，与 `isUnsupportedPlatform` 单测不同层 |

突变反证：`return true` → `return false` 时，**恰好且仅**第 2、3 条变红（第 1 条不动，
因为它走的是覆盖表分支）。三条合并成一条就失去这个区分力。

### 11.3 验收锚点

```
196 tests / 0 failures（ContractParityTest 30 → 32）
assembleRelease → exit=0
app-release.apk  34,412,055 B
sha256           c51bed938cf6bd54636fc57848a776dc79879a70c4479c966a00db9e8d6ce29f
```

