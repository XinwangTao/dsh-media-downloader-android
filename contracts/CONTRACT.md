# 解析契约 v1（ResolveResult）

> 本文件是 Node（DSH 插件）与 Kotlin（安卓 App）两套实现的**唯一共同依据**。
> 两边不共享代码，只共享：这份契约 + `fixtures/` 语料 + 一套一致性检查。
> 任何一方改变行为，必须先改本文件与语料，再改实现。

- 契约版本：`resolve-result/v1`（`schema_version` 字段）
- 机器可读定义：[`resolve-result.schema.json`](resolve-result.schema.json)、[`resolve-error.schema.json`](resolve-error.schema.json)
- 语料：`../fixtures/`（正向 2 条 + 负向 5 条 + 7 份上游原始字节快照 + 1 份 ffprobe 实测证据）
- 参考实现：`../tools/probe/`（Node，无第三方依赖）

---

## 0. 一句话

解析 = 把「用户给的链接」变成「一组带签名的、有寿命的媒体 URL + 元数据」。
**解析不下载；下载不重解析。** 两者之间只传 `ResolveResult`。

---

## 1. 五段式流水线与契约边界

```
输入链接
  │
  ├─ ① resolve  链接 → ResolveResult（本契约）        ← contracts/ 与 tools/probe/
  ├─ ② transfer HTTP GET + UA/Referer/Range            ← 下载引擎（另一 owner）
  ├─ ③ land     魔数校验 / 命名 / .part 原子改名        ← 下载引擎
  └─ ④ present  DSH 插件 UI ｜ 安卓 App UI             ← 两个壳
```

契约只管 ①，但**必须**为 ②③ 提供三样东西：可用的 `url`、`headers`、`expires_at`。
①与②之间**不缓存 URL**（见 §5.3）。

---

## 2. 两个产物

`resolve()` 只会返回二者之一，**永不抛出未分类异常**：

| 产物 | 判别 | Schema |
|---|---|---|
| `ResolveResult` | `ok: true` | [resolve-result.schema.json](resolve-result.schema.json) |
| `ResolveError` | `ok: false` | [resolve-error.schema.json](resolve-error.schema.json) |

### 2.1 ResolveResult 字段

| 字段 | 类型 | 必有 | 语义与约束 |
|---|---|---|---|
| `schema_version` | `"resolve-result/v1"` | ✓ | 常量 |
| `ok` | `true` | ✓ | 常量 |
| `source_url` | string | ✓ | **实际被解析的链接**，即 §11 从 `raw` 提取出的 `extracted_url`。用户粘的是裸链接时它与原文逐字节相同；粘的是分享原文时它是提取结果，原文由 `input_raw` 承载（见下） |
| `input_raw` | string \| null | – | **用户原样输入**，不 trim、不解码、不改写。仅当它与 `source_url` 不同（即发生了 §11 归一化）时出现；相同则省略以免重复 |
| `platform` | `x\|douyin\|tiktok\|unknown` | ✓ | 由 `source_url` 主机名推导；`unknown` 是合法终值不是错误 |
| `id` | string \| null | ✓ | 平台原生内容 id。URL 里有就取 URL；抖音短链 `v.douyin.com/<code>` **没有** id，取 provider 给出的 `filename` 里的 `_<awemeId>`。禁止用哈希伪造 |
| `title` | string \| null | ✓ | 上游文案，已 entity 解码、空白折叠。上游本身会截断，截断不算错 |
| `author` | string \| null | ✓ | 两个 P1 站点都**不暴露**作者，正常值就是 `null` |
| `duration_s` | number \| null | ✓ | 页面声明的时长（`<p>0:30</p>`）。**声明值**，不是探测值；探测值在 `assets[].measures.duration_s` |
| `cover` | string \| null | ✓ | 封面 URL，已 entity 解码。通常也带签名 |
| `assets` | Asset[] | ✓ | ≥1，按来源 URL 去重，**顺序无意义** |
| `provider` | enum | ✓ | 实际产出结果的 provider id |
| `provider_chain` | Attempt[] | ✓ | **所有**尝试过的 provider（含失败与跳过），成败审计与离线复放的入口 |
| `resolved_at` | date-time | ✓ | 产出时刻。文档里唯一的易变时间戳 |
| `expires_at` | date-time \| null | ✓ | 全部 asset 中**最早**的过期时刻。过了它整份结果作废 |
| `ttl_s` | integer \| null | ✓ | 签名 URL 的寿命（token `exp - iat`）。实测恒为 `3600` |
| `assets_stats` | object | – | 解析审计计数（锚点总数 / 媒体锚点数 / 去重数 / 被解码的 href 数） |
| `warnings` | Warning[] | ✓ | 非致命信号，可忽略但可断言 |

### 2.2 Asset 字段

| 字段 | 类型 | 必有 | 语义与约束 |
|---|---|---|---|
| `quality` | int \| null | ✓ | **短边**分辨率：`720x1280→720`、`2160x3050→2160`。无证据则 `null`。**绝不由标签文本推导** |
| `quality_source` | `measured\|derived-url\|provider-metadata\|unknown\|not_applicable` | ✓ | `quality` 的证据来源，二者必须自洽（见 §4.1 不变式）。严格优先级：`measured` > `derived-url` > `provider-metadata` > `unknown` |
| `label` | string | ✓ | 站点原文标签（entity 解码后）。**仅供展示** |
| `labels` | string[] | ✓ | 指向同一来源 URL 的所有标签，`[0] === label` |
| `ext` | `mp4\|mp3\|jpg\|webm\|m4a\|png\|webp` | ✓ | 容器/扩展名 |
| `bytes` | int \| null | ✓ | 精确字节数。**下载过才有值，绝不估算** |
| `url` | string | ✓ | 真正要 GET 的 URL：有网关就用网关 URL，否则用源 URL |
| `source_url` | string | ✓ | 源媒体 URL（JWT claim 里的 `url`，或直链 href）。**去重与实测匹配的身份键** |
| `gateway_url` | string \| null | ✓ | `via=gateway` 时非 null |
| `via` | `gateway\|direct` | ✓ | 网关间接 or CDN 直链 |
| `filename` | string \| null | ✓ | 上游声称的文件名，**原样保留、不可直接落盘** |
| `suggested_filename` | string | ✓ | 白名单净化后的可落盘名（§5.2） |
| `headers` | object | ✓ | GET `url` 所需头，`User-Agent` 必有 |
| `is_hd_hint` | bool | ✓ | 标签里出现 HD/FHD/4K/1080p/高清… **仅提示，禁止据此排序或默认选中** |
| `label_quality_hint` | int \| null | ✓ | 从标签里抠出的数字（`(3050p)→3050`），纯粹用来记录「标签与实测的背离」 |
| `expires_at` | date-time \| null | ✓ | 该 asset 自己的 `exp`；直链无 claim 时为 null |
| `ttl_s` | int \| null | ✓ | 该 asset token 的 `exp - iat` |
| `measures` | object \| null | ✓ | 容器探测结果（width/height/quality/codec/container/duration_s/bit_rate/has_audio）。**下载过才有** |
| `verified` | object \| null | ✓ | 下载验证证据（http_status/bytes/sha256/magic/playable）。**下载过才有** |

### 2.3 ResolveError 字段

| 字段 | 类型 | 语义 |
|---|---|---|
| `schema_version` / `ok` | `"resolve-error/v1"` / `false` | 常量 |
| `source_url` | string | 原样输入 |
| `failure_stage` | `resolve\|download\|verify\|write\|present` | 失败发生在哪一段；解析层恒为 `resolve` |
| `error.code` | enum | 见 §3 |
| `error.message` | string | 人类可读，尽量透传上游原文 |
| `error.retryable` | bool | 见 §3.3，**必须**由 code 推导，不允许自由填 |
| `error.hint` | string \| null | 粗粒度 code 装不下的细节，如 `private_or_deleted` |
| `error.details` | object \| null | 结构化补充（如上游状态码、复放来源） |
| `attempts` | Attempt[] | ≥1，最后一次的 `error_code` 必须等于 `error.code` |
| `failed_at` | date-time | 失败时刻 |

`Attempt` = `{provider, host, endpoint, outcome: ok|error|unreachable|skipped, error_code, elapsed_ms, snapshot_ref, note}`。
`snapshot_ref` 指向产生该尝试的**上游原始字节**（工作区相对路径），是离线复放的依据。

关于 `snapshot_ref` 的两级要求，必须分清（否则会按一个不存在的约束去实现）：

| 层面 | 要求 | 理由 |
|---|---|---|
| **Schema** | `ProviderAttempt` 的**可选**字段，类型 `string \| null`；`required` 只有 `["provider","outcome"]` | 线上运行时快照写盘可能失败或被 `--no-snapshot` 关闭，此时 `null` 是合法结果 |
| **正向语料（fixtures/positive/）** | ok 尝试**必须**带非空 `snapshot_ref` | 没有它 parity 就无法重新推导，这条语料随即失去回归价值 |

判定一律用**真值**而非存在性：字段缺省与显式 `null` 等价，二者都表示"没有快照"。
合成语料（`synthetic: true`）豁免第二条，但反过来被禁止声称任何快照。

---

## 3. 错误码

### 3.1 枚举与含义

| code | 含义 | 典型来源 |
|---|---|---|
| `INVALID_URL` | 链接本身不合法，或该 provider **就是**这个平台的负责方却不认它 | 上游 `statusCode: 326` **且 host 属于该 provider 的覆盖**（§3.4.1 / §6.4.2）；本地预检非 http(s) |
| `NOT_FOUND` | 内容不存在 | 上游 `statusCode: 404` |
| `PRIVATE` | 上游明确拒绝访问，且**换一次解析也不会好** | 解析阶段 `statusCode: 403`；登录墙；内容确属受限 |
| `NETWORK_UNREACHABLE` | 某一跳传输失败 | DNS `ENOTFOUND`、TLS reset、超时 |
| `RATE_LIMITED` | 被限流 | HTTP 429 / `statusCode: 429` |
| `EXTRACTION_FAILED` | 上游有响应但页面形状不认识 | 无媒体锚点、响应非 JSON、JWT 解不开 |
| `URL_EXPIRED` | 签名 URL 已失效或已被拒，**重新解析是唯一正确动作** | 解析阶段：`assertFresh()` 预检（`failure_stage: "resolve"`）。下载阶段：HTTP **403 / 410**（`failure_stage: "download"`）。两处都记 `details.detected_by` |

### 3.2 上游映射（实测，2026-12-09）

两个站点都返回 HTTP **200**：

```json
{"status":"ok","statusCode":326,"msg":"Invalid link. Enter the Twitter url and try again!"}
{"status":"ok","statusCode":404,"msg":"Video not found. Maybe the video is private or blocked."}
```

> **坑**：两种失败里 `status` 都是 `"ok"`。
> 只判 `status === "ok"` 的实现会把非法链接当成功。**`statusCode` 才是唯一可靠判据。**

404 的文案把「已删除」和「私密」混在一起，上游无法区分。
因此契约保留粗粒度 `NOT_FOUND`，用 `hint: "private_or_deleted"` 记录这层模糊，
**不要**为了好看把 404 拆成两个 code——那是在编造上游没有的信息。

### 3.3 retryable 矩阵（强制）

**`retryable` 的语义（唯一权威，先看这里再看矩阵）**

> `retryable` 回答的是：**"重新跑一遍整个事务（重新解析 → 取新的签名 URL → 再下载）有没有可能成功？"**
>
> 它**不是**在问"能不能把刚才那个失败请求原样再发一次"。

这个区分是审查单 H1 的根因：插件与安卓对下载阶段 403 都判对了动作（重新解析），
却因为契约没写清 `retryable` 指什么，一个填 `true`、一个填 `false`。
**凡是"重新解析可能让它变好"的失败，一律 `retryable: true`**——即使那个具体的 URL 已经彻底死了。

| code | retryable | 重试动作 |
|---|---|---|
| `INVALID_URL` | false | 无。换链接 |
| `NOT_FOUND` | false | 无。换链接 |
| `PRIVATE` | false | 无。换链接 |
| `NETWORK_UNREACHABLE` | true | 退避后重试，或换下一个 provider |
| `RATE_LIMITED` | true | 退避（≥ 数秒），降低并发 |
| `EXTRACTION_FAILED` | true | 换下一个 provider；全链失败则重试一次 |
| `URL_EXPIRED` | true | **只能重新解析**，禁止重试死 URL（见下表） |

**`URL_EXPIRED` 的两个触发阶段（审查单 M7）**

| 阶段 | `failure_stage` | 判定 | `retryable` | 唯一合法动作 |
|---|---|---|---|---|
| 解析（预检） | `resolve` | `assertFresh()`：`now >= expires_at` | `true` | 重新解析 |
| 下载（响应） | `download` | 对 `asset.url` 的 GET 返回 **403 或 410** | `true` | 重新解析 |

**下载阶段 403/410 一律归 `URL_EXPIRED`，不归 `PRIVATE`。** 理由（契约内部，不引实现）：

1. **`PRIVATE` 的语义是"换一次解析也不会好"**，而签名 URL 的 403/410 恰恰"重新解析就好了"——
   这是签名网关最常见的行为（`exp` 到期、token 被轮换、CDN 节点拒绝旧 token）。
   把可恢复的失败报成终态 `PRIVATE`，会让上层**永久放弃**一个本来能成功的链接。
2. `PRIVATE` 必须在解析阶段才能判——只有那时我们才有"这是不是受限内容"的上游信号
   （`statusCode: 403/404` + `msg`）。下载阶段我们只拿到一个来自 CDN 的裸 403，**没有能力**
   区分"过期"与"受限"，此时选可恢复的那个码，是唯一不丢信息的选择。
3. 两侧会因此在同一条路径上报同一个码、同一个 `retryable`，实现无需各自解释。

> 反例（**不要这样做**）：下载 403 → `PRIVATE` + `retryable: false`。它把一个
> "再解析一次就能拿到新 URL"的场景判成死局，用户看到"内容私密"而实际只是链接过了一小时。

#### 3.3.1 单个 provider 的重试（强制）

**准则**：P1 遇到 `NETWORK_UNREACHABLE` / `RATE_LIMITED`，**必须先退避重试一次，再考虑换 provider**。
§3.3 矩阵 `NETWORK_UNREACHABLE` 一行的「退避后重试，**或**换下一个 provider」，
其中「或」在本节被收紧为**先后关系**：重试是必做项，换 provider 是重试失败之后的动作。
只写「或」而不写次数与时长，结果就是两套实现都只做了后半句——这条缺口正是抖音解析失败的
直接原因（证据见下）。

**规则（逐条可检查）**

1. **适用范围只有 P1。** 本节只约束站点 API `POST /api/ajaxSearch`（§6.3）。
   P2（yt-dlp 子进程）与 P3（原生抓页）**不适用**——它们在本机必然失败（§8），
   重试它们只是把「必然失败」乘以 2。
2. **可重试的码只有两个**：`NETWORK_UNREACHABLE`、`RATE_LIMITED`。其余码一律不进本节。
3. **退避时长写死**：`NETWORK_UNREACHABLE` → **1100 ms**；`RATE_LIMITED` → **≥ 3000 ms**
   （与 §3.3 矩阵「退避 ≥ 数秒」同源）。
   `1100` 不是新数字，就是 §7 的 `MIN_GAP_MS`。退避若另立一个更小的值（例如 700），
   条文与实跑就会对不上：请求层照样强制 1100，而下一个读合同的人会照 700 去实现，
   于是**同一件事有了两个真相源** —— 这正是本项目反复吃亏的模式。
   所以「退避时长」与「最小请求间隔」共用同一个**数值**（1100），但机制按实现而定，
   不能假定「请求层已有节流，所以退避可以省」：
   - **进程内**实现（Kotlin `Resolver`）——节流状态与重试同进程，复用它即可。
   - **跨进程**实现（Node 侧 `probe()` 每次尝试 `spawn` 一个全新的
     `node tools/probe/resolve.mjs`）——子进程里 `http.mjs` 的模块级
     `lastRequestAt` **每次都重置为 0**，节流根本看不到上一次尝试。
     此时**必须显式等待 1100 ms**，否则 §7 在重试这一步上是失效的。
   判据：重试的两次请求发起时刻之差 ≥ 1100 ms，无论节流在哪一层。
   数值同源、机制可不同 —— 但禁止出现两个不同的数字。
4. **最多重试 1 次**：P1 单个 provider 合计 **2 次尝试**（首发 + 重试），不得更多。
   第 2 次仍失败 → 按 §3.4 继续降级，且降级后**不再**对该 provider 重试。
5. **绝不重试** `INVALID_URL` / `NOT_FOUND` / `PRIVATE`。它们是关于**链接本身**的终止性判定
   （§3.4 规则 1）：重试不会让链接变合法，只会多花一次请求，并把真实原因**掩盖**成「超时」。
6. **审计：两次尝试都必须进 `attempts[]`，第一次的失败记录不得被第二次覆盖。**
   判据：`attempts` 里出现 2 条同 `provider` + 同 `endpoint` 的记录；第 1 条保留其**原始**
   `outcome`/`error_code`（`unreachable` 或 `error`），用 `note` 标一声（如 `"attempt 1/2"`），
   两条各有自己的 `snapshot_ref`。§2.3 的不变量不变：末条 `error_code` 仍等于 `error.code`。
   理由：契约的可审计性来自「**发生过什么**」，不是「最后是什么」。只留最后一次，
   事后无法区分「重试后成功」与「从来就没失败过」。
7. **为什么必须重试，而不是失败即降级**（本节的核心洞察）。抖音走 `tikvideo`（§6.4），
   P1 一挂，链条立刻降到 P2/P3——而这两条在本网络**必然失败**（`v.douyin.com` 直连超时，§8）。
   此时「换下一个 provider」是**空动作**：不产生任何新信息，只是把**最后一个 provider 更差的错误**
   报给用户（`TimeoutError` / `skipped`），而不是「P1 稍后重试就能成功」这个事实。
   对瞬时失败（网络抖动、瞬时 429）做一次 1100 ms 退避重试，成功率远高于降级到两条已知不可用的路径。
   **重试在这里不是优化，是唯一起作用的动作。**

**与既有条文的关系**

- §3.3 矩阵：本节只把 `NETWORK_UNREACHABLE` 的「或」限定为先重试、后降级，矩阵文字**一字未改**。
- §3.4 规则 3 与 §7 的「不自动重试」：这两条已同时改为**分层表述**，而不是在这里开一个例外口子。
  - §3.4 规则 3 → 「provider 自身不做内部重试；跨尝试的重试由调用方按 §3.3.1 / §3.3.2 决定」。
  - §7 → 「请求层不做内部重试；跨请求的重试由 §3.3.1 / §3.3.2 决定，且必须满足 1100 ms 间隔」。
  两条原文都**指向本节**，因此本节不需要「以本节为准」这类元语句。
  理由：一处规则若靠「以 X 为准」来消解与 Y 的冲突，Y 就永远留在原地，
  下一个人读到 Y 还会照着 Y 实现 —— 冲突要在冲突处修掉，不要在别处声明胜利。
  P2/P3 及其它阶段仍按原文不重试。

**实测证据（手机侧 / PC 侧分别记录）**

| # | 观测 | 结果 | 说明 |
|---|---|---|---|
| 1 | 手机 `curl -X POST https://tikvideo.app/api/ajaxSearch`（抖音链接） | HTTP **200**，**0.89 s** | P1 通路本身没问题 |
| 2 | 手机 `curl https://tikvideo.app/` | **301**；DNS 0.09 s / connect 0.30 s / TLS 0.52 s | 链路可达，握手正常 |
| 3 | PC 连续 3 次解析同一抖音链接 | **3/3 成功**，`provider=tikvideo.api/ajaxSearch` | 不是「站点拒绝 PC」 |
| 4 | 同站点 5 次快速连发 | **2 次** nginx `429 Too Many Requests` | 限流真实存在 ⇒ `RATE_LIMITED` 必须退避 ≥ 3 s |
| 5 | 冷启动首次 **4.9 s**，热请求 **0.7–0.9 s** | — | 退避只需覆盖「换一条连接」的成本，无需更长 |

结论：链路可用（1/2/3），失败来自**瞬时**因素（4 的 429、网络抖动）。瞬时失败正是退避重试能修的。
**缺的不是 provider，是重试。**

**根因：连接池污染（通用教训，不指某个文件）**

某实现把 HTTP 客户端的 `retryOnConnectionFailure` 设成 `false`，本意是「别偷偷重试」。
后果相反：服务端关闭的 keep-alive 连接被**复用**后，客户端不做任何补救，请求一直挂到**读超时**
——实测 **30022 ms** 后报 `SocketTimeoutException`。而同一时刻 `curl` 对同一 URL 只要 **0.9 s**，
因为 `curl` 每次新建连接、不复用。

这两个观测互相矛盾（30 s 超时 vs 0.9 s 成功），**矛盾本身就是诊断线索**：一个复用连接，一个不复用。
教训：**「关闭自动重试」不是安全默认值。** 它把「连接被对端关掉」这种本可自愈的失败变成读超时，
而读超时会伪装成「站点不可达」，把排查引向错误方向。所以 P1 的重试必须**显式实现**
（规则 3 / 4），既不能指望 HTTP 客户端的默认行为，也不能指望「关掉它就没事」。

**这个缺陷不止一处：每个独立的 HTTP 客户端都要单独查。**

实测第二次踩到（2026-12-15，同一条抖音帖）：解析阶段修好之后，**下载阶段仍然中招**——
下载是另一条代码路径、另一个客户端实例，同一个开关也是 `false`。
症状与解析阶段不同，更难认：

```
同一帖子的两个资源一起下载：
  mp4  720x1280  2.4 MB   → 完成
  mp3  纯音频    471 KB   → 失败 · 网络不可达，请检查手机网络后重试（timeout）
```

**两个资源共用一个连接池**：先发出的一路拿到新连接、成功；后发出的一路复用了
对端已关闭的那条，等满 `readTimeout(30s)` 后失败。471 KB 的音频当然不是「太大」，
也不是「网关挂了」——它只是抽到了那条死连接。

判据（审查单，可检查）：

1. **每个 HTTP 客户端实例单独检查**，不要因为「解析阶段改过了」就认为改完了。
   典型有两个：解析用的、下载用的。它们在代码里通常相距很远，且各自 `build`。
2. **同一批并发请求里「有的成功、有的超时」是强信号**：共用池 + 死连接，
   而不是网络整体不可达（整体不可达会全失败）。
3. **文件小却读超时**同样是指向连接而非带宽的证据。
4. 下载阶段的重试是**传输层**的，只在响应到达前发生，不会把重复字节追加进文件——
   所以这里的「不许重试」没有任何安全上的正当理由。

#### 3.3.2 全链失败的重试（强制）

**准则**：§3.3 矩阵 `EXTRACTION_FAILED` 一行的「换下一个 provider；**全链失败则重试一次**」，
后半句同样是被长期忽略的一半——两套实现都只做了「换下一个 provider」。
本节把它写成可检查的规则。

**规则（逐条可检查）**

1. **触发条件是整条链跑完且全败。** 不是某个 provider 失败就触发；必须等
   `order` 里所有 stage 都试过、都没有产出结果。
2. **只有矩阵明确承诺「全链重试」的码才触发。** 这一条**不是**「只要非终止就重试」——
   按 §3.3 矩阵逐行读，承诺整链重跑的只有两个码：

   | 最终码 | 矩阵原文 | 触发整链重跑？ | 理由 |
   |---|---|---|---|
   | `EXTRACTION_FAILED` | 「换下一个 provider；**全链失败则重试一次**」 | **是** | 矩阵直接承诺 |
   | `URL_EXPIRED` | 「**只能重新解析**」 | **是** | 重新解析就是重跑整条链 |
   | `NETWORK_UNREACHABLE` | 「退避后重试，**或**换下一个 provider」 | 否 | 已由 §3.3.1 在单 provider 层兑现 |
   | `RATE_LIMITED` | 「退避（≥ 数秒），降低并发」 | 否 | 矩阵没承诺重跑整链 |
   | `INVALID_URL` / `NOT_FOUND` / `PRIVATE` | 「无。换链接」 | 否 | 关于链接本身的终止判定 |

   **为什么不能图省事写成「非终止码就重试」**：那会让 `NETWORK_UNREACHABLE` 多跑一整轮。
   而该码已经在 §3.3.1 拿到过一次退避重试，整链再来一遍等于**第三次尝试同一件事**，
   把最坏等待时间从「2 次尝试」抬到「4 次尝试 × 每个 provider」。
   矩阵没承诺的事就不要顺手送 —— 用户等的是结果，不是重试次数。
3. **至少有一个 provider 真正尝试过，才值得重跑。** 若整条链全是 `skipped`
   （没有任何 provider 试过），第二遍得到的会是**完全相同的 skip 集合**：
   零信息增益，纯浪费一轮请求与 1100 ms。
   判据：`attempts` 里至少有一条 `outcome !== "skipped"`。
   边界案例：`fail()` 在「全是 skip」时合成的 `EXTRACTION_FAILED`
   （`hint: "no_provider_available"`）属于本规则要拦掉的情形 —— 它虽是可重试码，
   但重试它没有意义，因为没有任何东西会因为这第二遍而不同。
4. **最多 1 次，不得递归。** 整条链合计最多跑 **2 遍**。第二遍再失败就结束，
   不允许「再试一次」层层套娃 —— 那会让最坏等待时间不可预测。
5. **退避 1100 ms**，与 §7 的 `MIN_GAP_MS` 是同一个数（见 §3.3.1 规则 3 为什么必须同源）。
6. **离线回放模式绝不重试。** 回放的全部价值在于「零请求、结果可复现」，
   重跑一遍既不产生新信息，又破坏了这条不变量。
7. **审计：两遍的 attempt 全部保留。** 第一遍的失败记录不得被第二遍覆盖，
   且两遍要能区分开（`note` 标注或顶层 `details.chain_attempts` = 1 / 2）。
   理由与 §3.3.1 规则 6 相同：契约的可审计性来自「发生过什么」。
8. **没重试时不留痕。** 单遍成功或单遍失败的结果，不得因为这条规则多出字段 ——
   既有 fixture 的字节稳定性依赖它。

> 为什么这条也值得写死：`retryable: true` 的语义（§3.3 开头）是
> 「**重新跑一遍整个事务有没有可能成功**」。可重试码全都答「有可能」，
> 但没有任何实现真的去跑第二遍 —— 矩阵在语义上承诺了一件事，实现从没兑现。
> 只写「可重试」而不写「谁来重试、重试几次」，就是让每个实现自行解释，
> 而它们一致地选择了「不重试」。

### 3.4 失败升级语义

```
P1 xdown.api ──fail(EXTRACTION_FAILED / NETWORK_UNREACHABLE)──▶ P1 tikvideo.api
                                                                    │
                              ┌──fail(INVALID_URL / NOT_FOUND)──────┘  ← 终止：链接本身的问题，换 provider 也一样
                              ▼
                        P2 yt-dlp（本机不可用，见 §8）
                              ▼
                        P3 native scrape（本机不可达，见 §8）
                              ▼
                        返回 ResolveError（含完整 attempts）
```

规则：

1. **`INVALID_URL` / `NOT_FOUND` / `PRIVATE` 具有终止性**：立即停止升级并返回该错误。
   **后一档的错误绝不能覆盖前一档的终止性错误。**
2. 传输类失败（`NETWORK_UNREACHABLE`）与形状类失败（`EXTRACTION_FAILED`）**必须**继续升级。
3. provider 自身不做内部重试；跨尝试的重试由调用方按 §3.3.1（单个 provider ≤ 2 次）
   与 §3.3.2（全链失败后再跑整链 1 次）决定。
4. `attempts` 必须完整记录降级过程，包括 `skipped` 的档位及跳过原因——否则事后无法解释「为什么没有 P2」。

#### 3.4.1 「不支持的平台」≠「非法链接」（实测踩到过两次）

```json
{"status":"ok","statusCode":326,"p":"twitter",
 "msg":"The link you want to download belongs to Twitter (X). Use <a ...>xdown.app</a> to download this content."}
```

这是「**你走错站了**」，不是「链接非法」。如果把它当 `INVALID_URL` 覆盖回去，
就会出现这种事故（实测复现过）：

```
xdown.app    -> 404 NOT_FOUND          （真实原因：视频不存在/私密）
tikvideo.app -> 326 "belongs to Twitter"
最终返回      -> INVALID_URL           ← 错，把真实原因吃掉了
```

**判据（不解析 `msg`，也不用 `p`）**

`statusCode == 326` 表示「**这个 provider 处理不了这个链接**」。但「处理不了」有两种可能，
必须用**输入 URL 的 host 是否属于该 provider 的平台覆盖**来区分——这是唯一可靠的结构性依据
（平台覆盖已在 §6.4 声明）：

```text
statusCode == 326 时：
  host 属于该 provider 的平台覆盖     → INVALID_URL（终止性）
  host 不属于该 provider 的平台覆盖   → outcome: "skipped"，继续升级
```

| 输入 | provider | 覆盖? | statusCode | 判定 | 依据 |
|---|---|---|---|---|---|
| `youtube.com/shorts/…` | xdown | 否 | 326 | **skipped** | 走错站 |
| `vimeo.com/…` | tikvideo | 否 | 326 | **skipped** | 走错站 |
| `x.com/0xKapri/status/…` | tikvideo | 否 | 326 | **skipped** | 走错站 |
| `x.com/foo` | xdown | **是** | 326 | **INVALID_URL** | 本平台但畸形 |

`p` **永不参与任何判定**。无论它存在、缺失还是取值离谱，一律只在该次尝试的 `note` 里
原样记录。实测依据（2026-12-10，18 条，见
`tools/probe/artifacts/baselines/statuscode-326-matrix.json`）：

- **`p` 经常缺失**：youtube / vimeo 链接在**两个站点**上都返回 `326` 且**没有 `p` 字段**。
  按旧判据（`326 且 p 非空`）这些会掉进 `INVALID_URL`（终止性），
  **把整条 P2 路径断掉**（§6.4.1），用户看到「链接不合法」而链接其实是合法的。
- **`p` 存在时也可能是错的**：Instagram 链接在两个站点上都返回 `p: "twitter"`——
  而该链接不属于 Twitter。所以 `p` 既不能识别目标平台，也不能判断归属。
- **`p` 不是「谁负责」的可靠信号**，只是站点自己的一句附注。

`msg` 同样**不参与判定**，只进 `note`。理由（保留自审查单 L2）：

1. 判据若依赖 `msg` 里的英文散文（例如匹配 `use .*downloader`），**站点一旦本地化就失效**——
   同一个 `326` 会从 `skipped` 变成 `INVALID_URL`，把整条 P2 路径断掉（§6.4.1）。
2. 这是真实风险而非假设：审查过程最初就误判过一次"该模式永不命中"，因为看的是文案而非法结构。
3. `msg` 是给人看的。契约只能约束**数字 + 输入 host + 平台覆盖**这三样。

**判定顺序**（写死，避免两侧各按各的理解）：

1. `statusCode == 326` 且 host **不属于**该 provider 的覆盖 → `outcome: "skipped"`
   （**不设 `lastError`**），继续升级；
2. `statusCode == 326` 且 host **属于**该 provider 的覆盖 → `INVALID_URL`（终止性）：
   "当前 provider 就是该平台的负责方，但它不认这个链接"；
3. 其它 `statusCode`（404 / 403 / 429…）→ 按 §3.2 映射。

> **为什么 326 的语义依赖站点**（实测，不要写成跨站统一）：
> 对 **own-site + 畸形链接**，`xdown` 返回 `326`，而 `tikvideo` 返回 `404`
> （`douyin.com/`、`tiktok.com/`、`v.douyin.com/zzz` 实测均为 404）。
> 所以不能只凭数字判定，必须结合平台覆盖。
>
> **反面教材（已否决）**：「326 一律 skipped」看起来更简单，但会让 `https://x.com/foo`
> 这类**本平台畸形链接**也变成 skipped，一路跳到 P2，用户从「链接不合法」变成
> 「提取失败/可重试」——精确性下降，且多花一次本可避免的 P2 尝试。

**负例语料**：

| 文件 | 场景 | 期望 |
|---|---|---|
| `fixtures/raw/neg_unsupported_no_p.json` | youtube 链接 @ xdown，`326` 且 **无 `p`** | `skipped` |
| `fixtures/raw/neg_unsupported_localized.json` | 非覆盖 host，`326` 且 `p:"twitter"`，`msg` 中文 | `skipped`（`p` 与 `msg` 都不影响判定） |
| `fixtures/raw/neg_own_host_malformed_326.json` | `x.com/foo` @ xdown，`326` 且无 `p` | `INVALID_URL`（终止性） |

同一规则也解释了为什么终止性错误必须**立刻 break**：后续 provider 的 326 天生不可信。

#### 3.4.1.1 「无 host」与「unknown 平台」：结论相同，理由不同（t32 补上）

`326` 的归属判定**先问"有没有 host"，再问"host 归谁"**。这是两个问题：

| 输入 | 解析出 host？ | 326 的判定 | 理由 |
|---|---|---|---|
| `https://unknown-site.com/video` | 是（`unknown-site.com`） | **`skipped`** | host 存在，但没有任何 provider 认领它；yt-dlp 可能支持，必须继续升级 |
| `https://youtube.com/shorts/…` | 是（`youtube.com`） | **`skipped`** | host 存在，不归我管 |
| `https://x.com/foo` | 是（`x.com`） | **`INVALID_URL`** | host 存在**且就是我的覆盖**，链接畸形 —— 有正面证据 |
| `"this is not a url"` | **否** | **`skipped`** | 没有 host 可比对，无从谈起"覆盖"——**没有证据** |
| `""`、`"   "`、`"https://"` | **否** | **`skipped`** | 同上 |

**判据顺序（写死）**：

```text
statusCode == 326 时：
  host 属于该 provider 的覆盖    → INVALID_URL（终止性）   ← 需要正面证据
  其它一切（含 host 缺失）        → skipped，继续升级        ← 证据不足时的默认
```

**`INVALID_URL` 只由「正面证据」触发。** `x.com/foo` 之所以是终止性错误，是因为我们能证明
`x.com` 就在 xdown 的覆盖内；没有 host 时这个证明根本无处着手。

**为什么无 host 判 `skipped` 而不是 `INVALID_URL`**：

1. **「走错站」的前提是有站。** 谈"该 provider 不覆盖"需要 host 作证据，没有 host 就没有证据。
2. **证据不足时不得伪造终止性错误。** 一个错误的 terminal 会吃掉真实原因，让链条当场断掉 ——
   这正是 §3.4.1 整节存在的理由。宁可多试一个 provider（浪费几次请求，可恢复），
   也不要伪造一个"这不是链接"的结论（不可恢复）。
3. **`INVALID_URL` 在这一层会偷换层次。** 「这不是链接」是 **preflight** 的判断，
   判据是"能不能从输入里提取出 http(s) URL"；P1 的 `326` 说的是"这个 provider 处理不了"。
   两者码相同但**证据来源完全不同**，在 P1 层颁一个 preflight 的结论就是越界。

> ### 这类输入在 live 里根本到不了 P1
>
> 实测（2026-12-10）：
> - `resolve("this is not a url")` → `INVALID_URL` + `hint: "preflight"`，**0 请求**
> - `extractFirstUrl("this is not a url")` → `null`，`reason: "no http(s) scheme in the input"`
> - 更硬的一条：`extractFirstUrl("https://")` → `null`，`reason: "the scheme is not followed by a host"`
>   ⇒ **凡能过 preflight 的 URL，结构上必然有 host**
>
> 所以「无 host 的 326」只可能在 **replay** 里被走到。它是"如何解释离线快照"的规则，
> **不是用户路径**。用户看到的「这不是链接」由 preflight 负责，那是另一层的 `INVALID_URL`。
>
> 因此不必担心"判 skipped 会给用户误导读性可重试" —— 那条路径不存在。

**两实现判定是否等价（2026-12-10 实测，19 个形态逐一比对）**：Node 的 `hostOf()` 与 Kotlin 的
`Text.parseUrl()?.host` 在 **null-ness**（唯一影响本分支的量）上 17/19 一致；残余 2 个分歧是
`https:x.com/a` 与 `http:/x.com/a` —— WHATWG 会把缺 `//` 的形态折叠出 host，而 Kotlin 手工解析
要求字面 `://`。**这两种形态都会被 §11 的 `extractFirstUrl()` 拒绝**
（`reason: "no http(s) scheme in the input"`），所以 `request.url` / `extracted_url` 永远不是它们，
**在可达域内两实现等价**。若将来放宽提取规则，这里会成为真分歧点。

**`reachability` 标记（防一次可预见的误读）**

无 host 的快照必须标 `"reachability": "replay-only"`。含义：

> 这条 fixture 记录的是**上游对某种输入的真实回答**，而**不是用户路径的预期结果**。

具体的误读风险：有人看到 `neg_invalid_xdown.json` 写着「326 → skipped」，会推断
「用户粘一段垃圾文本会得到 `skipped`」。**实际上他会得到 preflight 的 `INVALID_URL`，0 请求。**
两张码不同、层次不同，唯一相同的是输入字符串。

标记的取值：

| 值 | 含义 |
|---|---|
| `replay-only` | 只可能在离线复放里走到；live 路径结构上无法产生（需在 `reachability_why` 写明理由） |
| 缺省 | 普通用例，live 与 replay 都会走到 |

门禁 `replay-only-marker` 强制：**凡 `statusCode: 326` 且 `request.url` 解析不出 host 的快照，
必须声明 `reachability: "replay-only"`**。理由与 `declare-outcome` 相同 —— 让「该标而没标」
本身成为失败，而不是靠人记得。

**实现提示**：`detectPlatform()` 把「解析不出 host」与「host 认不出」都收敛成 `unknown`，
所以 326 判定**不能只调 `detectPlatform`**，必须先看 host 是否存在
（Node 侧 `hostOf()`，Kotlin 侧 `Text.parseUrl(url)?.host`）。

**边界语料**：`fixtures/raw/neg_invalid_xdown.json`（`request.url = "this is not a url"`，
`expect_outcome: "skipped"`）。这条快照曾长期没有 `expect_outcome`，因此**从未被门禁校验** ——
Node 判 `skipped`、Kotlin 判 `INVALID_URL`，两实现分歧而 295 条全绿。现在门禁强制
**凡带 `statusCode: 326` 的 raw 快照都必须声明 `expect_outcome`**（见 `declare-outcome` 检查）。

**跨实现现状（2026-12-10 重读文件后确认）**：两侧**已经一致**，均判 `skipped`：
- Node：`lib/errors.mjs` 的 `if (hostOf(sourceUrl) === null) return true;`
- Kotlin：`Contract.kt:223` 的 `if (Text.parseUrl(url)?.host.isNullOrBlank()) return true`

> 记录一次踩坑：本节初稿曾写「Kotlin 侧还是 `return false`，待改」——那是**引用了更早读到的旧内容**。
> 实际 `Contract.kt` 在此前已被改为 `return true`。**「声称文件内容是 X」之前必须重读文件**，
> 不要用记忆里的版本，尤其是别人作用域里的文件。

## 4. 三条铁律（每一条都有实测证据）

### 4.1 标签不可信 → `quality` 只能由证据推导

实测（`fixtures/positive/b_douyin.json`）：

| 标签 | 实测分辨率 | 契约 `quality` |
|---|---|---|
| `Download MP4 [1]` | 720×1280 | **720** |
| `Download MP4 HD` | 576×1024 | **576** |
| `Download MP3 …` | 纯音频 | **null**（`not_applicable`） |

**「HD」标签的实测分辨率比不带 HD 的更低。** 任何按标签文本排序/择优的实现都会选错文件。

推导顺序（`quality_source` 随之变化）。**严格优先级，能取高就绝不取低**：

| 档 | `quality_source` | 证据形态 | 何时可用 | 必须伴随 |
|---|---|---|---|---|
| 1 | `measured` | 我们自己下载的字节 + 容器探测给出的 `width/height` | 有 `measures`（ffprobe 级） | — |
| 2 | `derived-url` | 源 URL **路径**里的 `WxH` 段（X：`.../vid/avc1/2160x3050/...`） | 路径含 `/\d+x\d+/` | — |
| 3 | `provider-metadata` | **provider 声明的**帧几何（P2 yt-dlp 的 `format.width/height`；P3 页面内嵌 JSON 的 `width/height`） | 1、2 都不可得，且 provider 明确给了数字 | **`QUALITY_FROM_PROVIDER_METADATA` 警告（强制）** |
| 4 | `unknown` | 无任何证据 | 1–3 都不可得 | `QUALITY_UNKNOWN` 警告（强制） |
| — | `not_applicable` | 非视频（mp3/jpg） | `ext` 不是视频 | — |

取值恒为 `quality = min(width, height)`。

**三者的语义边界（互斥，不能混用）**：

- `measured` —— 我们**观测**到了。字节在手上，容器说多少就是多少。级别最高，任何情况下只要拿到实测就必须改写成 `measured`。
- `derived-url` —— 我们**从 URL 结构推**出来的。不是观测，但也不依赖 provider 的善意：`2160x3050` 就在路径里，provider 改口也改不掉它。
- `provider-metadata` —— provider **说**它是多少。既没实测，URL 里也没有几何信息，只剩下对第三方的信任。P2（yt-dlp）与 P3（内嵌 JSON）属于这一档。

> 为什么必须单列而不是塞进 `derived-url`：两者的**可信度与失效模式完全不同**。
> `derived-url` 的证据就在我们手里；`provider-metadata` 是转述，provider 升级/改口径时会静默失真，
> 而消费方无从察觉。把它们合并，等于让"转述"冒领"可推导"的可信度——
> 这也是 `QUALITY_FROM_PROVIDER_METADATA` 警告必须强制存在的原因：它不是装饰，是这一档的唯一外显信号。

**优先级是强制的，不是建议**：若某 asset 的源 URL 路径已含 `WxH`（档 2 可得），
却标成 `provider-metadata`（档 3），属于**降级使用**，`validate.mjs` 判失败。
同理，已有 `measures` 却仍标 `provider-metadata` 也判失败。

为什么用**短边**：720×1280 的竖屏视频在业界与播放器里都叫 720p，不叫 1280p；
只有短边能让竖屏与横屏可比。

> X 样本还揭示了上游标签的取向：标签 `(3050p)` 对应的其实是 `2160x3050` 的**长边**。
> 契约用短边（2160），标签用长边（3050），两者恒定背离 —— 这就是 `label_quality_hint`
> 与 `LABEL_USES_LONG_SIDE` 警告存在的原因：把背离记录下来，而不是抹平。

### 4.2 HTML 实体与文件名净化

实测两处：

1. 抖音 MP3 的标签原文是 `Download MP3 &nbsp; &nbsp; &nbsp; &nbsp; &nbsp;`
   —— 响应里 `&nbsp;` 出现 **5 次**，实际 U+00A0 出现 **0 次**，即**实体未被上游解码**。
2. 抖音 `Download MP4 [2]` 的 href 里有 **23 个 `&amp;`**。
   直接拿 href 当 URL 用，查询参数会变成 `amp;mime_type=video_mp4`，CDN 会拒绝。
   而它的 JWT 解出来的 `url` claim 与 `Download MP4 [1]` **完全相同**（同一份字节）。

要求：

- 读 HTML 的文本与属性前**先做 entity 解码**（named + 数字实体，且要能处理 `&amp;nbsp;` 这类二次转义）。
- `title` / `label` / `url` / `source_url` / `cover` / `suggested_filename` 里**不允许**残留
  `&amp;` / `&nbsp;` / `&#NNN;` —— `validate.mjs` 会直接判失败。
- `suggested_filename` 走**白名单**：字母、数字、`.` `_` `-` 保留，其余（含空格、`[]`、emoji、控制符）
  折叠成 `_`；再去掉首尾的 `.` 与空格；扩展名保留。Windows 保留设备名
  （`CON` `PRN` `AUX` `NUL` `COM1-9` `LPT1-9`）加 `_` 前缀。上限 200 字符。
- 实测反例：参考脚本把 `&` 替换成 `and`，于是在 `_probe_dl/` 里留下
  `Download_MP3_andnbsp;_andnbsp;…mp3` —— 这种名字就是没先解码、只做了字符替换的后果。

### 4.3 签名 URL 必有寿命 → 过期即重解析

- JWT payload：`{url, filename, nbf, exp, iat}`。
- 实测：**5/5 个 X 渲染 + 3/3 个抖音资源，`exp - iat === 3600`**。契约把 `ttl_s = 3600` 当常量断言。
- 因此：

```
DO    resolve → assertFresh() → 立刻 download → 落盘
DON'T resolve → 存 URL → 一小时后用这个 URL 下载
DON'T 下载 403/410 → 重试同一个 URL
DO   下载 403/410 → 重新 resolve，拿新 URL
```

- **只缓存元数据，绝不缓存 URL**：`bytes`/`sha256`/`measures` 可以长期复用（它们描述的是内容，
  内容不会一小时就变），`url`/`gateway_url` 不行。
- `resolve.mjs` 的 `assertFresh(result)` 就是这条铁律的可执行形式；下载引擎在发第一个字节前必须调用它。

---

## 5. Asset 规范化规则

### 5.1 去重（`ASSET_DEDUPED`）

按 `source_url` **精确字符串**去重，保留首次出现的那个：

- 抖音样本有 **4 个媒体锚点，只有 3 份不同字节**：
  `Download MP4 [2]` 的直链 href 与 `Download MP4 [1]` 的 JWT `url` claim 完全相同。
  不去重会下载两份相同文件，且两套实现的 `assets` 数量会不一致（4 vs 3）。
- 合并后把被吞掉的标签追加进 `labels`，并记一条 `ASSET_DEDUPED` 警告。
- **不**对 URL 做参数排序/裁剪后再比较：签名参数本身就是身份的一部分，过度归一化会把
  不同码率误合并。

### 5.2 `ext` 推导

优先级：`filename` 扩展名 → 源 URL 的 `mime_type` 参数 → 源 URL 路径扩展名 →
路径特征（`/video/tos/` → mp4，`ies-music`/`/music/` → mp3）。

抖音 CDN 路径**没有扩展名**，`mime_type=video_mp4` 是唯一线索；这也是为什么不能只看路径。

### 5.3 `headers`

- `User-Agent` 每个 asset 都必有（两个网关对空 UA 都拒绝）。
- P1 的两个网关**只需 UA**即可取字节：实测 `dl.snapcdn.app` + 仅 UA → HTTP 200 `video/mp4` 1,638,847 B。
  所以 `ResolveResult` 里**不存任何 Cookie / 登录态**。
- 若将来某 provider 需要 `Referer`（P3 原生抓取抖音通常需要 `Referer: https://www.douyin.com/`），
  由该 provider 填进 `headers`，契约结构不变。

---

### 5.4 `group`：资源边界（区分「档位」与「独立资源」）

> 没有这个维度时，UI 只能把 `assets` 当「同一内容的档位」单选 →
> **图集/多视频帖只能下第一个**（用户报告的实际问题）。

| 字段 | 类型 | 缺省 | 含义 |
|---|---|---|---|
| `group` | integer ≥ 0 | `0` | 同一 group = 同一份资源的替代档位 |
| `role` | `"main"` \| `"cover"` | `"main"` | 它在 UI 上放哪 |

- **同 `group`** = 同一资源的替代档位，**互斥选择**（1080p 与 720p 二选一）。
- **不同 `group`** = 独立资源，**可并列、可多选**（图集第 1 张与第 2 张）。
- **`role: "cover"`** = 预览位，**不列为下载档位**。

两个字段都有缺省值，所以**单资源结果不需要写它们**，现有语料零改动。

#### 5.4.1 判据是语义的，不是 URL 特征（实测否决了 URL 反推）

`group` 在**产生处**决定，即「provider 这次响应里的资源边界」：

```text
provider 只给了一条内容（一个视频 + 它的若干档位/附属物） → 全部 asset 同一 group
provider 给了列表（图集、多视频）                        → 列表元素各自一个 group
```

**为什么不能用 URL 相似度反推**（2026-12-10 实测，两个 provider 都验过）：

| 候选判据 | X（xdown） | 抖音（tikvideo） | 结论 |
|---|---|---|---|
| `source_url` 里的 `amplify_video/<id>` | ✅ 5 档 + 封面同 id | ❌ 3 个 asset 无任何公共 id | 不可跨站 |
| `filename` 里的 id | ❌ 每档 slug 不同 | ✅ 但带的是**帖子 id**，不是媒体 id | 语义错 |
| JWT payload `url` 相同 | ❌ 档位之间 url 必然不同（`2160x3050` vs `1080x1524`） | ❌ 同上 | 与「档位」定义自相矛盾 |
| DOM 块（`tw-video` / `tik-video`） | 单块（未观测多块） | 单块 | 见下方限制 |

抖音那三个 asset 分别来自 `v5-dy-ov-experiment.zjcdn.com`（路径哈希）、
`aweme.snssdk.com?video_id=…`、`lf9-music-east.douyinstatic.com/ies-music-hj/<id>.mp3` ——
**三种互不相干的身份编码**。按 URL 反推会得出「3 个独立 group」，而它们是**同一篇作品的两个档位 + 一条音轨**。

> **已知限制**：DOM 块（一个 `tw-video` / `tik-video` 容器 = 一份资源）是**合理但未被验证**的
> 结构信号 —— 现有两条真实抓取都只有一个块，没有多块样本。
> **在拿到真实的多资源抓取之前，不得把它写成判据。** 见 §5.4.3。

#### 5.4.2 `role` 由「族」决定，不由 label

**判据（两个条件必须同时成立）**：

```text
role(asset) = "cover"  iff
      asset.source_url == cover            （逐字节相同）
  AND 该 asset 所在 group 内存在非画面主体    （ext ∈ {mp4, webm, m4a, mp3}）
```

其余一律 `role: "main"`。**禁止用 label 文本判定**（`"Download Photo"` 是英文散文，
站点一改文案就失效，同 §3.4.1 的教训）。

##### 为什么必须有第二个条件（真实抓取踩到的）

`cover` 字段取的是页面第一个 `<img>`。**视频帖**里那个是视频缩略图；但**纯图集没有视频缩略图**，
第一个 `<img>` 就是**第 1 张内容图本身**。

只按「与 cover 同源 ⇒ cover」一刀切，会把第 1 张图移出下载列表：

| 场景 | 一刀切的结果 | 正确结果 |
|---|---|---|
| 视频 + 缩略图（`a_x`） | 缩略图标 cover ⇒ 正确 | 同左 |
| **纯图集 2 张**（真实抓取） | 第 1 张被标 cover ⇒ **用户只拿到第 2 张** | 两张都是 main ⇒ 都能下 |

**用户报的本来就是「只能下载第一个」。这个缺陷会把「只能下第 1 张」恶化成「只能下第 2 张，
第 1 张彻底消失」—— 修复后的行为比修复前更差。**

这与 §5.4.3 的「可互替」判据自洽：封面与视频**不可互替**（一个是缩略图、一个是内容），
所以它是附属品；而图集里两张图**同为内容**，都可下载。

**封面跟随所属资源的 group，不单独成组。** `group` 与 `role` 是正交维度：
- `group` 回答「用户会把它当成几样东西」→ 封面**不是**独立的一样东西
- `role` 回答「它在 UI 上放哪」→ 预览位

若给封面独立 group，UI 会显示「资源 2」，用户以为有两样要下 —— **维度混用会造成这种错**。

**去重要求**：在有非画面主体的 group 里，封面那一项**不得同时**出现在「可选下载档位」与「预览位」。
当前 `a_x` 的实现把同一 URL 既当 `label: "Download Photo"` 的档位、又存进 `cover` —— 标 `role: "cover"` 即可消除重复。

**边界语料**：
- `fixtures/positive/f_xgallery.real.json` —— **真实图集**（2 张独立图，0 个 cover），
  钉住「纯图集不得有 asset 被判 cover」
- `fixtures/positive/a_x.json` —— 视频 + 缩略图（1 个 cover），钉住另一半

> **这条缺陷只有真实语料才能暴露。** 合成语料是按假设造的，假设里没有「纯图集时 cover
> 指向内容图」这种情况 —— 判据在 synthetic 上全绿，在真实数据上会吃掉用户的一张图。
> 这是「合成语料用来测判据、不用来推导判据」的反面教材。

#### 5.4.3 音频归组：判据是「可互替」，不是 URL

| 来源 | 归属 | 理由 |
|---|---|---|
| P2（yt-dlp）的 `ba`（音轨） | **同 group**，算档位 | 它明确是「这个视频的音轨」，与视频互替 |
| P1/P3 站点**独立提供**的 mp3（如抖音背景音乐） | **独立 group** | 有独立 id 与独立时长，是站点单独给的一个文件 |

判据：**选 A 还是选 B，得到的是不是同一个东西？**
- 选 1080p 或 720p → 同一个视频（可互替）→ 同 group
- 选 mp4 或站点给的 mp3 → 内容长度都不同（不可互替）→ 不同 group

用「可互替」而不是 URL 特征，是因为它更本质，也更难被站点改版破坏。

#### 5.4.4 语料史：从「零覆盖」到「真实抓取」

**阶段 1 —— 零覆盖（2026-12-10 上午）**：`fixtures/**/*.json` 中含图集字段的一个都没有，
多资源分支是**从未被任何测试执行过的死代码**，而 §5.4 正是为它而写。
该状态已产生真实后果：某实现对图集图片**硬编码 `ext: 'jpg'`**，而抖音图集实际常是
`.webp` / `.jpeg` —— 因为分支从未执行，一直没暴露。

**阶段 2 —— 合成语料（同日，先补）**：`d_gallery.synthetic.json` / `e_mixed.synthetic.json`。
作用是让分支**被执行**，代价是它们encoding的是我的假设。

**阶段 3 —— 真实抓取（同日 13:21，captain 抓到）**：`f_xgallery.real.json` + 上游
`fixtures/raw/f_xgallery_real_xdown.json`，源 `https://x.com/Jinsheng_0_0/status/2115629625523236971/photo/2`。

**阶段 3 立刻推翻了阶段 2 的一个假设**：合成图集里我没让 `cover` 指向内容图，
而真实的纯图集**必然**如此（第一个 `<img>` 就是第 1 张图）⇒ §5.4.2 的原始判据会吃掉一张图。

> **教训（比结论本身更重要）**：
> 合成语料能证明「判据被实现且自洽」，**但不能证明判据是对的** —— 因为合成语料由同一套
> 假设生成。假设错了，语料和判据会一起错，门禁全绿。
> **真实语料的价值不是"更权威的数据"，而是它由别人（站点）的假设生成，能证伪我的假设。**

**当前覆盖**：

| 语料 | 场景 | 钉住什么 |
|---|---|---|
| `f_xgallery.real.json` | 真实图集 2 张 | 纯图集不得有 cover；两张都可下 |
| `a_x.json` | 视频 5 档 + 缩略图 | 缩略图必须标 cover |
| `b_douyin.json` | 视频 2 档 + 独立音轨 | 音轨独立成组 |
| `d_gallery.synthetic.json` | 4 张图 | 图集各自成组 |
| `e_mixed.synthetic.json` | 视频 + 封面 + 3 图 | 混合场景 |

**仍未验证**：DOM 块（`photo-list` / `tw-video`）作为分组信号、抖音图集的真实 HTML 形状 ——
需要抖音图文帖的真实抓取。

## 6. Provider 接口

### 6.1 签名（Node 参考实现）

```ts
type Platform = 'x' | 'douyin' | 'tiktok' | 'unknown';

interface ResolveInput {
  url: string;              // 用户原样输入
  platform: Platform;       // detectPlatform(url)
  timeoutMs?: number;       // 默认 30000
}

interface Provider {
  readonly id: 'xdown.api/ajaxSearch' | 'tikvideo.api/ajaxSearch' | 'yt-dlp' | 'native.douyin' | 'native.tiktok';
  accepts(platform: Platform): boolean;
  /** 只返回 ResolveResult 或 ResolveError；不抛出未分类异常 */
  resolve(input: ResolveInput): Promise<ResolveResult | ResolveError>;
}

/** 链式执行器：按 §3.4 升级，聚合 attempts */
interface Resolver {
  resolve(url: string): Promise<ResolveResult | ResolveError>;
}
```

### 6.2 签名（Kotlin 侧对应形态）

```kotlin
enum class Platform { X, DOUYIN, TIKTOK, UNKNOWN }

interface Provider {
    val id: String
    fun accepts(platform: Platform): Boolean
    suspend fun resolve(input: ResolveInput): ResolveOutcome
}

sealed interface ResolveOutcome {
    data class Ok(val result: ResolveResult) : ResolveOutcome
    data class Err(val error: ResolveError) : ResolveOutcome
}
```

约定：

- `ResolveResult` / `ResolveError` 的 JSON 字段名与本文一致；Kotlin 用 `@SerialName` 显式绑定，
  **不要**依赖命名策略转换。
- `assets[]` 的顺序**不携带语义**，两侧都不得依赖 `assets[0]` 是最高画质。
- 时间一律 ISO-8601 UTC 带 `Z`。`ttl_s` 是整数秒。

### 6.3 P1 请求契约（实测可复现）

```
POST https://xdown.app/api/ajaxSearch
POST https://tikvideo.app/api/ajaxSearch

Content-Type: application/x-www-form-urlencoded; charset=UTF-8
User-Agent:      Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36
X-Requested-With: XMLHttpRequest
Referer:         https://<host>/en
Origin:          https://<host>
body:            q=<urlencode(链接)>
```

- `X-Requested-With` **必须**带：缺了它服务器返回 HTML 页面而不是 JSON。
- 响应：`{"status":"ok","data":"<HTML 片段>"}` 或 `{"status":"ok","statusCode":326|404,"msg":"…"}`。
- HTML 里的下载锚点：`class` 含 `tw-button-dl`（xdown）/ `tik-button-dl`（tikvideo），
  统一带 `button dl-success`。
- 网关：`https://dl.snapcdn.app/get?token=<JWT>`，JWT 第 2 段 base64url 解出真实源 URL。

### 6.4 优先级链（按**实测能力**排序，不是喜好）

| 平台 | 顺序 | 依据 / 实测状态 |
|---|---|---|
| `x` | `xdown` → `tikvideo` | xdown 实测返回 5 档 + 封面；**tikvideo 不覆盖 X** ⇒ 其 326 判 skipped（§3.4.1 / §6.4.2），实际会被跳过 |
| `douyin` | `tikvideo` → `xdown` | tikvideo 实测返回 3 份资源且全部下载成功；xdown 对抖音未验证 |
| `tiktok` | `tikvideo` → `xdown` | 同源实现，未单独实测（`platform=tiktok` 尚无正向语料） |
| `unknown` | `xdown` → `tikvideo` | 兜底 |

两个 host 遵同一请求契约，但**平台覆盖不同**：它们是"按平台互补"而不是"任意互相兜底"。
把这一点写清楚，比假装两站都能处理所有链接更接近事实——也直接决定了 §3.4.1 的跳过规则。

#### 6.4.1 P2 必须先于 P1 试的顺序（审查单 H2）

上表只覆盖 P1 内部两个 host 的先后。**P2（yt-dlp）在链里的位置**按下表：

| 输入平台 | 完整链 | 首跳 |
|---|---|---|
| **P1 覆盖的平台**（`x` / `douyin` / `tiktok`） | `P1 xdown` → `P1 tikvideo` → `P2 yt-dlp` → `P3 native` | **P1** |
| **P1 不覆盖的一切**（`unknown` 及其它站点） | **`P2 yt-dlp`** → `P1 xdown` → `P1 tikvideo` → `P3 native` | **P2** |

**为什么非 P1 平台必须先试 P2，而不是先问 P1：**

1. **P1 对不覆盖的 host 一律回 `statusCode: 326`**，报文里可能附带一句"这个链接属于 XX 站"
   的提示，也可能什么都不带（实测 youtube / vimeo 链接在两个站点上都没有 `p` 字段，见 §3.4.1）。
   这个回答**不携带**任何关于"内容到底存不存在"的信息。
2. 若先问 P1，且判定规则写错（例如按 `p` 是否存在来判），`326` 会被映射成 `INVALID_URL`
   （**终止性**码，§3.4），链条当场断掉，
   **P2 永远轮不到**——而 P2 恰恰是这些平台唯一可能成功的路径。
3. 所以顺序不是"哪个强先试哪个"，而是**"谁有资格回答先问谁"**：对一个 P1 明确不支持的 host，
   先问 P1 只会得到一个假答案。

> 这条与 §3.4 的终止性规则是**配套**的：终止性码让链条立刻停，因此必须保证"会被误判成
> 终止性码的 provider"排在有能力回答的 provider **之后**。

**过渡状态登记（t15）**：`android-app` 目前对非 P1 平台仍是 `[P1, P2]` 首跳 P1，属**已知过渡差异**，
不是契约许可。t15 的验收要求是"非 P1 平台首跳必须是 P2"。

---

#### 6.4.2 provider → 覆盖平台（§3.4.1 判据的唯一数据源）

§3.4.1 判定 `326` 要看「host 是否属于该 provider 的覆盖」，因此这张表必须是**规范性**的，
两侧实现照抄，不得各自推断：

| provider | id | 覆盖平台 | 对应 host 后缀 |
|---|---|---|---|
| xdown | `xdown.api/ajaxSearch` | `x` | `x.com`、`twitter.com` |
| tikvideo | `tikvideo.api/ajaxSearch` | `douyin`、`tiktok` | `douyin.com`、`iesdouyin.com`、`tiktok.com` |

- **不在表里的平台一律视为「不覆盖」** ⇒ 该 provider 的 `326` 判 `skipped`。
- `unknown` 平台不是任何 provider 的覆盖项，所以它对每个 P1 都是「不覆盖」——
  这与 §6.4.1 的「非 P1 平台先试 P2」是一致的，不是巧合。
- 平台判定用 §11 的 `detectPlatform()`（只看 host），**不看 `p` 字段**（见 §3.4.1）。

> 该表只用于**判定 326**，不改变 §6.4 的尝试顺序。顺序回答"先问谁"，
> 覆盖回答"谁有资格说这链接合法"——两个问题不能混。


## 7. 限流与合规

- **≤ 1 请求/秒**，串行，无并发。**请求层不做内部重试**；跨请求的重试由
  §3.3.1（单个 provider 最多 1 次）与 §3.3.2（全链失败后整链最多再跑 1 遍）决定，
  两处退避都复用本节的 1100 ms，不另立数值。
  `tools/probe/lib/http.mjs` 用模块级单例
  强制 1100ms 间隔，任何 provider/工具都绕不过去。
- 只读第三方站点；不登录、不携带 Cookie、不绕 DRM、不批量抓取。
- 只处理公开内容。
- 每次运行把请求写进 `tools/probe/logs/requests.jsonl`（append-only），
  `validate.mjs` 依据 `started_at`/`epoch_ms` 计算相邻间隔并断言 ≥ 1000ms。
  > 日志同时记录 `started_at` 与 `finished_at`：只记「完成时刻」会让
  > 「8 秒超时后紧接一次快速失败」看起来像 77ms 的违规间隔。间隔一律按**发起时刻**算。

---

## 8. 本机已知不可用路径（如实记录，不要写进默认路径）

| 路径 | 实测结果 | 契约处置 |
|---|---|---|
| `v.douyin.com` 直连 | 8s 超时（`TimeoutError`） | P3 不可用，`outcome: skipped` |
| `x.com` 直连 | TLS 重置 `WinError 10054` | P3 不可用 |
| `yt-dlp 2026.12.06` 抖音短链 | `Read timed out` | P2 不可用 |
| `yt-dlp 2026.12.06` X 链接 | `ConnectionResetError 10054` | P2 不可用 |
| `video.twimg.com` | TLS 重置 | **必须走 `dl.snapcdn.app` 网关**，源 URL 只作 `source_url` 记录 |
| `pbs.twimg.com` | 可达 | 封面可用 |
| `dl.snapcdn.app` | 可达，HTTP 200 `video/mp4` | P1 下载通道 |

结论：**P2/P3 在本机是声明可用、实际不可用**。契约把它们保留在链里并标注
`skipped`，但默认路径必须只依赖 P1；任何把 P2 写成默认的实现，在本机一定失败。
手机侧网络可能与 PC 不同，故安卓侧需先做连通性探针，再决定是否启用 P2/P3。

---

## 9. 可复现性与验收

```bash
# 1) 全量契约检查（离线）：schema + 不变式 + 输入归一化 + 离线复放一致性 + 限流审计 + 预检自检
node tools/probe/validate.mjs

# 1b) 交叉验证：契约语料 × 各 shell 的**实际**实现（发现"两套实现各自漂移"）
node tools/probe/crosscheck.mjs          # 有分歧即 exit 1
node tools/probe/crosscheck.mjs --informational   # 只报告

# 2) 变异自检：故意注入 14 种契约违规，验证检查器真的会拒绝
node tools/probe/selftest.mjs

# 3) 线上解析（每个链接 1 次请求）
node tools/probe/resolve.mjs 'https://x.com/0xKapri/status/2128999229636891005'
node tools/probe/resolve.mjs 'https://v.douyin.com/wbFtQ58c5NI/'

# 4) 离线复放（0 次请求，与线上结果逐字段一致）
node tools/probe/resolve.mjs --replay fixtures/raw/b_douyin_tikvideo.json

# 5) 预检过期（注入时钟，不必真的等一小时）
node tools/probe/resolve.mjs --replay fixtures/raw/a_x_xdown.json --assert-fresh --now 2026-12-09T07:00:00Z
#    -> exit 2 / URL_EXPIRED / retryable=true

# 6) 重新采集 / 重新实测（需要联网 / 已有本地文件）
node tools/probe/capture.mjs --case b_douyin_tikvideo
node tools/probe/measure-fixtures.mjs
```

**离线复放（parity）是本契约的核心保证**：任一正向语料都能由其
`provider_chain[0].snapshot_ref` 指向的原始字节重新推导出**逐字段相同**的结果。
线上运行也会把自己的上游字节写进 `tools/probe/.cache/snapshots/<sha16>.json` 并回填
`snapshot_ref`，所以**任何一次线上失败都可以离线复现**。

> Kotlin 侧要用同一套语料自证：读 `fixtures/raw/*.json` → 跑自己的解析 →
> 与 `fixtures/positive/*.json` 逐字段比对。这就是"双实现一致性"。

`validate.mjs` 的 parity 检查会把每个正向语料**重新推导一遍**再逐字段比对，只忽略
`elapsed_ms`（墙钟噪声，不属于契约）。其余字段——包括 `verified.at`——必须完全一致。

---

## 10. Kotlin 实现检查清单

- [ ] 输入先经 §11 归一化：从原文提取首个 http(s) URL，再跑严格校验；**绝不**用 `^https?://` 锚定预检
- [ ] URL 主体按 §11.2 的 **ASCII 白名单**判定，**不使用 `\s`**（Java 与 JS 的 `\s` 不等价）
- [ ] 提取不到 URL ⇒ `INVALID_URL` 且 **0 网络请求**（不把原文发往第三方）
- [ ] `statusCode` 判错，**不**看 `status`（§3.2 的坑）
- [ ] entity 解码先于一切文本/属性处理，含二次转义
- [ ] `quality` 只来自 `measured` / `derived-url` / `provider-metadata` 三档之一，`null` 不被"补全"
- [ ] `quality_source` 取**可得档位中的最高档**：有实测就 `measured`，有 URL 几何就 `derived-url`，两者皆无才 `provider-metadata`；降级使用判失败
- [ ] 标 `provider-metadata` 的 asset **必须**同时带 `QUALITY_FROM_PROVIDER_METADATA` 警告（provider 声明 ≠ 实测）
- [ ] 不按 `label` / `is_hd_hint` 排序或默认选择
- [ ] `assets` 按 `source_url` 精确去重
- [ ] `suggested_filename` 白名单净化 + Windows 保留名 + ≤200
- [ ] `expires_at`/`ttl_s` 落库；下载前 `assertFresh`
- [ ] 403/410 后**重解析**，不重试原 URL
- [ ] 只存元数据，不存 URL
- [ ] `provider_chain` 完整，含 `skipped`
- [ ] 请求串行且间隔 ≥ 1s
- [ ] 输出能通过 `fixtures/` 的全部检查

---
## 11. 输入归一化（Input Normalization）

> 本节是**唯一权威**的提取规范。Node（DSH 插件）与 Kotlin（安卓 App）必须**逐字符等价**。
> 参考实现：`tools/probe/lib/input.mjs`（`extractFirstUrl`）。
> 语料：`fixtures/input/`（21 条，全部承重——每条都能抓住至少一个真实实现缺陷）。
> 门禁：`validate.mjs` 的 `input-normalization` 类；`selftest.mjs` 用 10 个 mutant 反证语料有牙。

### 11.0 为什么需要这一节

用户复制的是**分享原文**，不是链接：

```
5.89 复制打开抖音，看看【The wang的作品】大肥鱼AI助力，一张图就能画PCB✨ 我用大肥鱼A... https://v.douyin.com/wbFtQ58c5NI/ :6pm 05/26 Q@K.Ji kcN:/
```

它以 `5.89` 开头。任何把预检写成 `^https?://` 的实现，都会在**用户最高频的路径**上直接
判 `INVALID_URL` 并且 0 请求——而 44 项契约门禁全绿，因为**所有语料都是裸链接**。

> 这次要修的不是那个 if，是语料的**类别缺失**。所以本节交付的是「规范 + 语料 + 门禁」三件套，
> 而不是一句"记得先 trim"。

### 11.1 入参与出参

| 方向 | 名称 | 类型 | 语义 |
|---|---|---|---|
| 入 | `raw` | string | 用户原样输入：可能含前后空格、中文、表情、多行、HTML 实体残留 |
| 出 | `raw` | string | **原样回显**。不 trim、不解码、不改写——错误详情要能还原用户到底粘了什么 |
| 出 | `extracted_url` | string \| null | 提取到的第一个 http(s) URL；取不到为 `null` |
| 出 | `platform` | `x\|douyin\|tiktok\|unknown` \| null | **只**由 `extracted_url` 的 host 判定；`extracted_url` 为 null 时也是 null |

### 11.2 提取算法（写死，逐字符）

**第 1 步 · 实体解码（只作用于匹配副本，`raw` 不变）**

把 HTML 实体解码**恰好一层**后再匹配。

**URL 上下文的解码表是白名单，只有五项**（十六进制前缀 `x`/`X`、尾数大小写通吃）：

| 实体 | 解码为 | 作用 |
|---|---|---|
| `&nbsp;` `&#160;` `&#xa0;` | **U+00A0**，或任何**等价的单字符分隔** | 必须让它"不再是可打印 ASCII"，从而天然终止 URL（见第 3 步） |
| `&amp;` `&#38;` `&#x26;` | `&` | 否则查询串变成 `amp;c=2`，那是**另一个资源** |
| **其它一切实体** | **原样保留** | `&copy;` `&lt;` `&gt;` `&quot;` `&apos;` `&#1234;` 都不猜 |

**只解一层，不得递归。** `&amp;amp;` 必须解成 `&amp;`，**不是** `&`。

> 为什么这条不能"顺手多解几层"：用户文本里可能字面写着 `&amp;`（他就想表达 `&amp;`）。
> 再解一层会把它改写成 `&`，**改变 URL 语义**，并制造新的等价类问题——
> 同一个 URL 会因为"被转义过几次"而变成多个不同的串，去重与缓存全部失真。
> 递归解码看起来"更彻底"，实际是把不可逆的信息损失伪装成规范化。
>
> 由 `fixtures/input/22-entity-double-escaped.json` 钉住；
> `selftest.mjs` 的 `recursive-entity-decode` mutant 专门反证它。

> **关于 `&nbsp;` 族解码成什么（审查单 M1）**：契约只约束**可观测结果**——
> 解码后该位置必须**不再是可打印 ASCII**（推荐 U+00A0），因而成为 URL 终止符。
> 具体码位在输出里**永不可见**（它一定在 `extracted_url` 之外），
> 所以写死 `U+00A0` 是一条不可观测的约束，只会白白制造实现分歧。
> 实测两侧都解成普通空格 `U+0020`，同样满足可观测要求，**不算违约**。
> 契约应当约束可观测行为，不约束不可观测的中间步骤。

**为什么"不猜"是硬规则**：用户贴的 `…?t=&copy;x` 里 `&copy;` 完全可能是他想要的字面量。
把它猜成 `©`（非 ASCII）会让提取在这一步截断成 `…?t=`，**等于替用户改写链接并指向另一个资源**。
未知实体原样保留，最坏结果是 URL 取错但可预测；猜错则是静默的语义改写。

- 不做 URL 百分号解码（`%26` 保持原样：它属于 URL 本身）。
- 注意：解码后 `extracted_url` 可能**不是** `raw` 的字面子串。这是预期行为。
- 解完仍要跑第 3 步（CJK 截断）与第 4 步（尾部标点剥离），顺序不可颠倒。

#### 11.2.1 两个解码器，规则相反——禁止合并

同一条流水线上有**两个**实体解码器，规则**故意相反**：

| 上下文 | 递归 | 命名实体表 | 目标 | 参考实现 |
|---|---|---|---|---|
| **URL 提取** | **单层** | **白名单**：`amp`/`nbsp` + 数字 `38`/`160`，其余原样 | 精确还原**资源地址** | `tools/probe/lib/input.mjs` |
| **标签/文本归一化** | **可递归**（限次） | **宽表**（`&copy;`→©、`&eacute;`→é…） | 读懂**人类文案** | `tools/probe/lib/entities.mjs` |

两者不是重复代码，是**两种语义**：

- HTML 文本上下文里，上游确实会双重转义（实测 `&amp;nbsp;` 之类），递归解码才是对的；
  那里面对的是给人看的标题，`&copy;` 就该显示成 ©。
- URL 上下文里，目标是"这个字节序列究竟指向哪个资源"。递归会制造新的等价类，
  猜实体则是在替用户改写链接。

> ### ⛔ 禁止把两个解码器合并
>
> 看起来是重复代码，实际是两种语义：**一个在还原资源的地址，一个在还原人类的文字**。
> 合并后必然有一侧被破坏——这已经在审查中出现过：安卓侧 `core/Text.kt` 的
> `decodeEntities` 是宽表 + 3 轮（正确的**标签**语义），若被复用到 URL 提取，
> `&copy;` 会变 ©、`&amp;amp;` 会解到底，链接随即指向别处。
>
> 判据：**函数名里带 `Url`/提取语义的，用白名单单层；带 `Html`/`Text`/标签语义的，用宽表递归。**
> 两条路径必须各自有单元测试，且**不得互相调用**。

**可判定断言（URL 上下文）**：

| 输入片段 | 必须得到 | 不得得到 |
|---|---|---|
| `&amp;amp;` | `&amp;` | `&` |
| `&amp;` | `&` | `&amp;` |
| `&#38;` `&#x26;` `&#X26;` | `&` | 原样 |
| `&#160;` `&#xa0;` `&#XA0;` | **非可打印 ASCII**（U+00A0 或等价分隔符） | 字面 `&#160;` 留在输出里 |
| `&copy;` `&lt;` `&gt;` `&quot;` | **原样保留** | `©` `<` `>` `"` |

对应语料：`22-entity-double-escaped`、`23-numeric-entities`、`24-entity-not-guessed`、
`25-entity-hex-variants`。对应 mutant：`recursive-entity-decode`、`reuse-html-decoder`、
`named-entities-only`。

**第 2 步 · 定位首个 scheme**

在解码后的文本上，找第一个匹配 `https?://`（大小写不敏感）的位置。
**取第一个，不取最后一个**：URL 自身可能带 `?`/`&`/`%2F` 编码的链接，越靠后的"链接"越可能是噪音。

**第 3 步 · 向后消费 URL 主体（核心规则）**

> **URL 主体 = 可打印 ASCII（U+0021–U+007E），去掉 `"` `'` `<` `>` `` ` `` `\` 六个字符。**
>
> 除此之外的**任何**字符都是终止符。**不读"空白清单"，不写 `\s`。**

这一条不是风格选择，是因为 `\s` 在两种语言里不等价（实测，非推断）：

| 字符 | Java 21 `\s` | Node 24 `\s` | 本规则 |
|---|---|---|---|
| U+3000 全角空格 | **不匹配** | 匹配 | 终止符 ✅ |
| U+00A0 nbsp | **不匹配** | 匹配 | 终止符 ✅ |
| U+200B 零宽空格 | 不匹配 | **不匹配** | 终止符 ✅ |
| U+FEFF BOM | 不匹配 | 匹配 | 终止符 ✅ |
| CJK `好` / emoji `😀` | 不匹配 | 不匹配 | 终止符 ✅ |

两侧都写 `\s`，同一段 `…/abc　后面的话` 会得到不同结果：JS 截断正确，Kotlin 把
`　后面的话` 一起吃进 URL——**等于把用户的中文原文发给第三方站点**。
照抄"空白清单"也救不了，因为 JS 的 `\s` 又漏掉 U+200B。

用 ASCII 白名单则**这个问题根本不成立**：`\s` 一词不再出现，上表 15 个字符全部由
"非 ASCII ⇒ 终止"统一覆盖。**规范正文以本规则为准，字符清单只是它的推论。**

> **白名单 vs 黑名单是一类结构性缺陷，不是个别字符的疏漏。**
>
> 实测教训：契约正文写白名单，两个实现却都写成黑名单（`[^\s"'<>]` + 零宽 + CJK 截断）。
> 两套规则**只在"双方都没显式提到"的字符上分歧**——反引号、反斜杠、`§`、`©`、
> emoji（U+1F600）、西里尔文（U+0430）、DEL（U+007F）…… 25 条语料一条都没覆盖，
> 于是 **25/25 全绿却是假的**。最严重的是 emoji 与西里尔文：CJK 截断区段覆盖不到它们，
> 会整段被吞进 URL 发给第三方站点。
>
> 因此采用**两道防线**：
> 1. **语料类 `charset`**：`fixtures/input/26–34`，逐字符钉住分歧带（含必须保留的 `~` 与 `|`）；
> 2. **N3 结构性断言**：不看语料，直接断言任一实现输出的每个字符都在白名单内。
>    `validate.mjs` 与 `crosscheck.mjs` 都执行它，所以语料没写到的新字符也跑不掉。
'

等价的分隔符清单（供 reviewer 核对，不是实现依据）：
`U+0020`、`U+0009`、`U+000A`、`U+000D`、`U+3000`、`U+00A0`、`U+2000–U+200A`、`U+202F`、
`U+205F`、`U+FEFF`、`U+200B`、`"`、`'`、`<`、`>`、`` ` ``、`\`，以及**全部**非 ASCII 字符。

CJK/全角截断（推论）：URL 开始后遇到 `U+2E80–U+303F`、`U+3400–U+4DBF`、`U+4E00–U+9FFF`、
`U+F900–U+FAFF`、`U+FF00–U+FFEF` 中任一字符即截断。ASCII 白名单涵盖这些区间，且**多涵盖**了
emoji 与其它文字系统。

**第 4 步 · 尾部净化（反复剥离直到稳定）**

> 这里有两张**作用域不同**的表。它们回答的不是同一个问题，所以一个字符同时出现在两张表里
> **不构成矛盾**。历史上因为没把作用域写出来，`?` 曾被读成"既该剥又绝不剥"（审查单 M6）。
> 因此下面按作用域命名：

**表 A · `SENTENCE_TRAILING_STRIP`（句子尾巴，只作用于"最后一个字符"）**

当且仅当下列字符出现在**候选 URL 的末尾**时，剥掉它；重复直到末尾不再是这些字符。

- ASCII 句末标点：`.` `,` `;` `:` `!` `?`
- 右括号：`)` `]` `}` `>`
- 引号：`"` `'`（第 3 步已排除，列出仅为完整性）

中文标点 `。，、；：！？）」』】》〉…·` **不需要**列在这里：它们非 ASCII，第 3 步已终止。

**表 B · `URL_BODY_KEEP`（体内合法，决定"何时截断"，与末位无关）**

下列字符出现在 URL **中间**时，**绝不**作为截断依据——它们属于 URL 本身：

`/` `=` `&` `%` `?` `#` `_` `-` `~` `+`

`https://v.douyin.com/wbFtQ58c5NI/` 必须**原样保留结尾 `/`**（`/` 不在表 A 里）；
`?s=20`、`_t=8abc` 这类分享参数是资源身份的一部分，**不得当"追踪参数"净化掉**。

**两张表如何共同决定 `?`（审查单 M6 的裁决点）**

| 位置 | 依据 | 结果 |
|---|---|---|
| `?` 在 URL **中间**（`…/a?b=1`） | 表 B | 保留，不截断 |
| `?` 是**最后一个字符**（`…/a?b=1?` 或 `…/a?`） | 表 A | 剥掉 |

裁决为"末尾剥"的**契约内部理由**：
1. 末尾裸 `?` 表示**空查询串**，剥掉它不丢失任何查询数据（RFC 3986 里 `…/a?` 与 `…/a` 是
   两个 URI，但解析结果、取媒体字节完全一致，本系统不依赖这个区别）；
2. 反过来若规定"`?` 永不在末尾剥"，就必须为它单开一条例外，并解释**为什么 `!` `,` `.` 要剥
   而 `?` 不剥**——三条实现都要多维护一张"结构 vs 句子"的分类表，**分歧面积反而变大**；
3. 规则应当少自由度：表 A 只问"是不是最后一个字符"，表 B 只问"是不是在中间"，两者不重叠。

> 注：**"两个实现当前都剥 `?`"不作为本条的理由**。实现不是契约的依据（团队红线：
> 契约向实现靠是 bug）。此处仅记录"该裁决不产生迁移成本"这一副作用。

> **已知限制 #1：成对括号会被破坏**
>
> 右括号**无条件**剥离，因此 `https://en.wikipedia.org/wiki/Foo_(bar)`
> 会被剥成 `…Foo_(bar`（丢失结尾括号，该 URL 随即不可用）。
>
> 采纳理由：x.com / douyin.com / tiktok.com 的媒体 URL 不以右括号结尾，这条路径到不了；
> 而"无条件剥离"在 Kotlin 里只需一行字符集，**不会写偏**。
> 「两个实现绝不分歧」优先于「覆盖一个到不了的边界」。
>
> **可选规则（记录备查，当前不采纳）**：
> 「闭括号仅在其开括号不在匹配串内时才剥离」——即只剥**不配对**的右括号。
> 它能把 `Foo_(bar)` 判对，且对 `(https://x.com/a)` 的行为不变。
> 若要采纳，必须**同时**改本文件、两侧实现与 `fixtures/input/13-*` 的期望值，缺一不可。
> 单侧"顺手改良"会立刻制造分歧。
>
> 该取舍由 `fixtures/input/13-closing-closer-stripped.json` 钉住；
> `selftest.mjs` 的 `no-closer-strip` mutant（只剥句末标点、不剥括号）反证它确实被约束。

> **已知限制 #3：首个 scheme 若无 body，不向后搜索（审查单 P05）**
>
> 输入 `https:// https://x.com/a` 的结果是 **`null`**，不是第二个链接。
> 依据：§11.2 第 2 步"取第一个 scheme"是**确定且有限**的规则，第 5 步的接受条件只作用于
> 那个唯一候选；不引入"候选不合格就继续向后扫"的回溯。
>
> **裁决理由（契约内部，不引用任何实现的行为）**：
> 1. **全函数性**：规则对任意输入都有唯一确定结果，无需定义"最多回溯几次"、"回溯起点在哪"
>    ——每多一个未定义的自由度，就多一处两侧可能写偏的地方；
> 2. **保守优先**：畸形输入得到 `null` ⇒ `INVALID_URL` + **0 请求**（不变量 N1），
>    是最不可能造成意外外发的结局；
> 3. **不是真实输入形态**：用户真实粘贴的是分享文案（`fixtures/input/01`），
>    或裸链接（`04`）。"半截 scheme + 空格 + 链接"不是任何一种实际复制粘贴的产物。
>
> 钉住用例：`fixtures/input/38-empty-scheme-then-url`（expected = `null`）。
> **替代方案（记录备查，当前不采纳）**：允许"候选不合格则从 `schemeIndex + 1` 继续扫描"，
> 结果会是第二个链接。若采纳，必须同时改契约、三侧实现与该用例的期望值——缺一即分歧。

> **已知限制 #2：非 ASCII 路径会被截断**
>
> `…/wiki/中文` 这类未百分号编码的路径会在首个非 ASCII 字符处截断。
> 短视频平台的 URL 全为 ASCII，故接受。需要支持时，必须先把路径百分号编码再进本流程。

**第 5 步 · 接受条件**

`extracted_url` 必须同时满足：

1. 长度 > `len("https://")`；
2. 能被 URL 解析器解析；
3. scheme 是 `http` 或 `https`；
4. host 非空。

> 故意**不要求** host 含 `.`：那会多出一条两侧都要记的规则，而未知域名本来就该落
> UNKNOWN 链由 provider 判定（见 §11.4）。`https://localhost:8080/x` 会被提取，
> 然后在下游被 provider 以 `statusCode:326` 拒绝——这是设计，不是漏洞。

**第 6 步 · 定平台**

`platform = detectPlatform(extracted_url)`（§6.4 的 host 规则）。**绝不看原文。**

### 11.3 不变量（可判定断言）

| # | 断言 | 判定方法 |
|---|---|---|
| N1 | `extracted_url == null` ⇒ 上层必须返回 `INVALID_URL`、`retryable:false`，且**发出 0 个网络请求** | 请求日志条数在调用前后不变 |
| N2 | `extracted_url != null` ⇒ `platform` 只由该 URL 的 host 决定 | 原文含"抖音"但链接是 tiktok.com ⇒ `platform` 必须是 `tiktok` |
| N3 | `extracted_url` 的**每个字符**都落在白名单：`U+0021–U+007E` 且不属于 `"` `'` `<` `>` `` ` `` `\` | 逐字符判定；**与语料无关**，任一实现输出都适用 |
| N4 | `extracted_url` 不得含 HTML 实体残壳 | 不得出现 `&nbsp;` `&amp;` `&#` |
| N5 | 纯文本（无 `https?://`）⇒ `null` | 语料 `06-no-url` |
| N6 | 多个 URL ⇒ 返回**第一个** | 语料 `07-multiple-urls` |
| N7 | 裸 URL ⇒ 原样返回（identity，不做任何"规范化"） | 语料 `04-bare-url`、`21-trailing-slash-preserved` |
| N8 | `raw` 原样回显，不 trim、不解码 | 断言输出 `raw === 输入` |
| N9 | 提取结果与输入长度无关 | 语料 `14-very-long-2000+`（4446 字符） |

**N2 是最容易被"顺手实现"破坏的一条**：从原文里看到"抖音""TikTok"就猜平台，
在抖音分享模板里嵌着 tiktok.com 链接时会判错平台，进而走错 provider 链。
`fixtures/input/02-tiktok-share-blob.json` 就是为此构造的（原文写"复制打开抖音"，链接是 tiktok.com）。

### 11.4 红线：放宽的是「输入形态」，不是「平台白名单」

```
✅ 允许：`看这个https://v.douyin.com/abc/好继续`   → 提取出 v.douyin.com 链接
✅ 允许：`https://unknown-site.example/x`          → 提取出 URL，platform=unknown，走 UNKNOWN 链
❌ 禁止：`这是一段没有链接的中文`                    → 必须 null，0 请求
❌ 禁止：`v.douyin.com/abc`（无 scheme）            → 必须 null（不猜 host、不"补全"）
❌ 禁止：`ftp://x.com/a` / `magnet:?xt=…`          → 必须 null（只认 http/https）
```

提取失败时**绝不允许**把原文当 URL 发给第三方。这条不是洁癖：把任意用户文本 POST 到
`xdown.app/api/ajaxSearch`，等于把用户的聊天内容/隐私文本外泄给第三方站点。

> 可判定形式：`extracted_url == null ⇒ 请求计数增量 == 0`（N1）。
> `validate.mjs` 的 `selfcheck` 类已用 `ftp://nope` 与纯中文实测这条。

### 11.5 两侧对齐自查

两侧都要用同一套语料自证：

```bash
# Node 侧：契约语料 × 实际实现（插件、参考实现），有分歧 exit 1
node tools/probe/crosscheck.mjs

# Kotlin 侧：读 fixtures/input/*.json → 对 input 跑自己的提取 → 逐条比对
#   expected_extracted_url / expected_platform，全等才算通过。
```

> **为什么 `validate.mjs` 不够**：它只验证「契约语料 vs 契约参考实现」。
> 这在结构上无法发现"两套实现各自漂移"——而本次 bug 的根因正是如此。
> 交叉验证必须拿**实际发布的实现**去跑契约语料，这就是 `crosscheck.mjs`。

`selftest.mjs` 里的 10 个 mutant 是**已知会犯的错**，可当作负面样例：

| mutant | 对应的错误写法 |
|---|---|
| `no-trailing-strip` | 不剥尾部标点 |
| `cjk-glued-into-url` | 用 `[^\s"'<>]+`（中文被吞进 URL） |
| `any-text-is-link` | 取不到链接就把整段文本当链接 |
| `last-url-wins` | 多个 URL 取最后一个 |
| `ascii-whitespace-only` | 只把 ASCII 空白当分隔符（U+3000/nbsp/零宽失效） |
| `no-entity-decode` | 不解 HTML 实体（`&nbsp;` 残留、`&amp;` 未转义） |
| `no-closer-strip` | 只剥句末标点、不剥右括号 |
| `strips-trailing-slash` | "清理过度"，把 `/` `=` `&` `%` `#` 也剥掉 |
| `drops-tracking-params` | 把 `?s=20`、`_t=…` 当追踪参数删掉 |
| `platform-from-raw-text` | 从原文关键词猜平台（违反 N2） |

**这 10 个 mutant 每一个都被至少 1 条语料判错；21 条语料每一条都至少抓住 1 个 mutant。**
语料与 mutant 互为对照：没有 mutant 的语料是装饰，没有语料的 mutant 是空谈。

---

## 附录 A：实测数据（`fixtures/measurements.json`）

| 样本 | 标签 | 实测分辨率 | quality | 字节数 | sha256（前 16） | 容器/编码 |
|---|---|---|---|---|---|---|
| A (X) | `Download MP4 (676p)` | 480×676 | 480 | 1,638,847 | `aa8641750514109d` | mp4 / h264 + aac, 25.000s |
| B (抖音) | `Download MP4 [1]` | 720×1280 | 720 | 2,532,434 | 见 measurements | mp4 / h264 + aac, 30.000s |
| B (抖音) | `Download MP4 HD` | 576×1024 | 576 | 2,123,729 | 见 measurements | mp4 / h264 + aac, 30.000s |
| B (抖音) | `Download MP3` | — | null | 481,892 | 见 measurements | mp3, 30.041s |

X 样本的 5 个渲染（`quality` 由 URL 推导，`label_quality_hint` 为标签长边）：

| 标签 | 源路径几何 | `quality` | `label_quality_hint` |
|---|---|---|---|
| `(3050p)` | 2160×3050 | 2160 | 3050 |
| `(1524p)` | 1080×1524 | 1080 | 1524 |
| `(1016p)` | 720×1016 | 720 | 1016 |
| `(676p)` | 480×676 | 480（已实测） | 676 |
| `(450p)` | 320×450 | 320 | 450 |

抖音样本的锚点账目：6 个 `<a>`，其中 4 个是媒体锚点，去重后 **3** 个 asset。

## 附录 B：变更记录

| 版本 | 变更 |
|---|---|
| v1 | 初版。基于 2026-12-09 对 xdown.app / tikvideo.app 的实测：X 6 asset（5 视频 + 1 图）、抖音 4 锚点→3 asset。 |
| v1.1 | `quality_source` 增 `provider-metadata` 档并强制配套警告（t11）。 |
| v1.2 | 新增 §11 输入归一化：分享原文 → 首个 http(s) URL；ASCII 白名单取代 `\s`；`fixtures/input/` 21 条语料 + 10 个 mutant 反证（t12）。 |
| **v1.3** | **修 t6 审查的 4 处契约自身缺陷 + 1 处裁决（t16）**：<br>· **M5** §2.1 `source_url` 改为"实际被解析的链接"（原写"用户原样输入"，与 §11.3 N2 不变量冲突），新增 `input_raw` 承载原文<br>· **M6** §11.2 第 4 步两张表按作用域改名 `SENTENCE_TRAILING_STRIP` / `URL_BODY_KEEP`，`?` 的两种位置各自明确，矛盾消除<br>· **M7** §3.3 写死 `retryable` 语义（"重新跑整个事务能否成功"，非"重放本请求"）；下载阶段 **403/410 一律归 `URL_EXPIRED` + `retryable:true`**，与解析阶段的 `PRIVATE` 划清界限<br>· **L2** §3.4.1 跳过判据改为结构性 `statusCode==326 && p 非空`，`msg` 降为佐证，附本地化负例<br>· **M1** §11.2 第 1 步 `&nbsp;` 族改为约束**可观测结果**（非可打印 ASCII），不再写死不可观测的中间码位<br>· **P05** 裁决保持 `null`，写入"已知限制 #3"并配语料 `38`<br>· **H2** 新增 §6.4.1：非 P1 平台必须**先试 P2**，附理由与 t15 过渡状态登记 |
| **v1.4** | **修 §3.4.1 的 326 判据（t27/t28）**：原判据要求 `326 && p 非空` 才判 skipped，实测 `p` 常缺失（youtube/vimeo 在两个站点上都无 `p`）且存在时也可能是错的（instagram 链接返回 `p:"twitter"`），导致「走错站」被误判成 `INVALID_URL`（终止性），吃掉 yt-dlp 的真实失败原因，用户看到「链接不合法」。<br>· 改为 **host 覆盖判据**：`326` + host 不属于该 provider 的平台覆盖 ⇒ `skipped`；属于 ⇒ `INVALID_URL`（§6.4.2 新增 provider→覆盖平台表）<br>· **`p` 与 `msg` 一律不参与判定**，只进 `note`<br>· 记录实测：326 的语义依赖站点（own-site 畸形链接 xdown→326、tikvideo→404），故不能只看数字<br>· 新增语料 `neg_unsupported_no_p` / `neg_own_host_malformed_326`，并加强门禁：抹掉 p/msg 后判定不得变化 |
