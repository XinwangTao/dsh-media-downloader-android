# fixtures/ — 契约语料

这里是 Node 与 Kotlin 两套实现共同的**事实来源**。谁改实现，谁就得让这套语料继续通过。

```
fixtures/
├── measurements.json          ffprobe 实测证据（唯一能授权 quality:"measured" 的文件）
├── input/                     输入归一化语料（CONTRACT.md §11），39 条，每条都承重
├── raw/                       上游原始字节，逐字保存，永不手工编辑
│   ├── a_x_xdown.json               X 样本（xdown.app 响应）
│   ├── b_douyin_tikvideo.json       抖音样本（tikvideo.app 响应）
│   ├── neg_invalid_xdown.json       非法链接
│   ├── neg_notfound_xdown.json      不存在/私密
│   ├── neg_api_unreachable.json     provider 主机不可解析
│   ├── neg_unreachable_douyin_direct.json  直连 v.douyin.com 超时
│   └── neg_unreachable_bogus_tld.json      DNS 不可解析
├── positive/                  期望结果（ResolveResult v1）
│   ├── a_x.json                     X：6 个 asset（5 视频 + 1 图）
│   ├── b_douyin.json                抖音：3 个 asset（去重后）
│   └── c_p2_provider_metadata.synthetic.json   ⚠️ 合成样本：provider-metadata 档
└── negative/                  期望错误（ResolveError v1）
    ├── neg_001_invalid_url.json            INVALID_URL
    ├── neg_002_not_found.json              NOT_FOUND（hint: private_or_deleted）
    ├── neg_003_unreachable_direct.json     NETWORK_UNREACHABLE（超时）
    ├── neg_004_unreachable_dns.json        NETWORK_UNREACHABLE（ENOTFOUND）
    └── neg_005_unreachable_provider.json   NETWORK_UNREACHABLE（provider 主机）
```

## 三类文件的读取方式

| 目录 | 判别字段 | 用途 |
|---|---|---|
| `raw/` | `kind: "raw_snapshot"` | 上游原始字节 + 请求元数据；离线复放的输入 |
| `positive/` | `ok: true` | `ResolveResult` 期望值 |
| `positive/*.synthetic.json` | `ok: true` + `synthetic: true` | **合成的**期望值，见下节 |
| `negative/` | `ok: false` | `ResolveError` 期望值 |
| `measurements.json` | `measurement_version` | ffprobe 证据，`quality` 的唯一合法性来源 |
| `input/` | `input_case_version: "input-case/v1"` | 分享原文 → 链接的提取期望值（§11） |

## 关于合成样本（`c_p2_provider_metadata.synthetic.json`）

P2（yt-dlp）与 P3（原生抓取）在本机网络下不可达（`v.douyin.com` 超时、`x.com` TLS 10054），
**因此不存在真实的 `provider-metadata` 样本**。为了让「第三档 quality」有语料覆盖，
这份文件是**手写的**，并在文件内用三个字段自我声明：

| 字段 | 作用 |
|---|---|
| `synthetic: true` | 门禁据此跳过 parity（没有上游字节可复放），并豁免「ok 尝试必须有 snapshot_ref」 |
| `provenance.why` / `provenance.not_real` / `provenance.shape_from` | 逐条说明哪些是真的、哪些是编的 |
| 顶层 `SYNTHETIC_FIXTURE` 警告 | 消费方一眼可见 |

门禁对合成样本的额外约束（`lib/invariants.mjs`）：

- `bytes` / `measures` / `verified` **必须全为 null**，`quality_source` 不得为 `measured`；
- `provider_chain[].snapshot_ref` **必须缺省或为 null**（不能声称有上游快照；两者等价，
  门禁用真值判断而非存在性判断，所以「字段不在」和「字段为 null」都判过）；
- 缺 `provenance` 直接判失败。

> 换句话说：合成语料可以编**形状**，但绝不能编**证据**。
> 一旦 P2/P3 在网络可达的环境下跑通，应删掉这个文件、改用 `capture.mjs` + `measure-fixtures.mjs` 产出真实样本。

## `input/`：输入归一化语料（§11）

这一类的来历值得单独写：**44 项门禁全绿，却漏掉了用户最高频的路径**（复制分享 → 整段粘贴）。
因为当时所有语料都是裸链接，任何 `^https?://` 锚定预检都不会被测试触到。

每条用例的字段：

| 字段 | 作用 |
|---|---|
| `id` | 必须等于文件名（不含 `.json`），便于定位 |
| `category` | `share_blob\|bare_url\|whitespace\|no_url\|multi_url\|trailing_punctuation\|entity\|long_text` |
| `provenance` | `captured`（真实采集）或 `synthetic`（按真实形态构造） |
| `provenance_note` | synthetic 必填：说明构造了什么 |
| `input` | 用户原文（逐字符） |
| `expected_extracted_url` | 期望提取结果，`null`= 取不到 |
| `expected_platform` | 期望平台，`null`= 取不到 |
| `must_cover` | 这条用例钉住哪条规则（缺了就是装饰） |

**两类来源要分清**：抖音那条（`01`）是 captain 在真机复现时采集的真实原文；
TikTok / X 的 share blob 是按真实形态构造的 `synthetic`，文件内已标注。

**每条都承重**：`selftest.mjs` 用 13 个 mutant 反证——每个 mutant 至少被 1 条用例判错，
每条用例至少抓住 1 个 mutant。没有 mutant 的语料是装饰，没有语料的 mutant 是空谈。

**实体类的四条要一起看**（§11.2.1 的"两个解码器"规则）：

| 用例 | 钉住的规则 |
|---|---|
| `12-entity-ampersand` | `&amp;` → `&`（否则查询串变成 `amp;c=2`） |
| `22-entity-double-escaped` | `&amp;amp;` → `&amp;`（**只解一层**，不递归） |
| `23-numeric-entities` / `25-entity-hex-variants` | 数字引用 + 大小写十六进制通吃 |
| `24-entity-not-guessed` | `&copy;` `&lt;` **原样保留**（不猜实体，不替用户改写链接） |

**字符集类是「白名单 vs 黑名单」的专项对抗**（`26–34`）：

| 用例 | 字符 | 期望 |
|---|---|---|
| `26-backtick` / `27-backslash` | `` ` `` `\` | 终止 URL |
| `28-section-sign` / `29-copyright-sign` | `§` `©` | 终止 URL |
| `30-emoji` / `31-cyrillic` | `😀` `а` | 终止 URL（CJK 截断区段**覆盖不到**） |
| `32-del-control` | `U+007F` | 终止 URL（控制符但非空白，`\s` 不匹配） |
| `33-tilde` / `34-pipe` | `~` `\|` | **必须保留**（证明白名单没写过头） |

来历：契约写白名单、两个实现写黑名单，两套规则**只在双方都没显式提到的字符上分歧**，
而当时 25 条语料一条都没覆盖这个差集 —— 全绿是假的。emoji 与西里尔文会被整段吞进 URL
发给第三方站点。这类缺陷**不能靠补字符解决**，所以除语料外还有 N3 结构性断言兜底（见下）。

**两侧都跑**：`node tools/probe/crosscheck.mjs` 拿这套语料去跑**实际实现**（插件 / 参考实现），
有分歧即 exit 1。`validate.mjs` 只测"语料 vs 参考实现"，测不出两套实现各自漂移。

**t16 新增的 5 条（来自 t6 审查）**

| 用例 | 钉住的规则 | 来源 |
|---|---|---|
| `35-dotless-host` | host 无点（`localhost`）**必须提取** | B2 |
| `36-empty-authority` | `https:///x.com` → 三斜杠折叠后 host=`x.com`，**必须提取** | B2 |
| `37-trailing-left-paren` | 尾部 `(` **必须保留**（不在剥离表 A） | M8 |
| `38-empty-scheme-then-url` | `https:// https://x.com/a` → **null**（不回溯搜索） | P05 |
| `39-dotless-host-path` | 第二个 dotless 形态（`https://intranet/api`） | B2 |

`35/36/39` 对应 3 个 mutant：`host-must-contain-dot`（违约写法：要求 host 含点）、
`reject-empty-authority`（违约写法：自写解析器见 authority 为空即 null，与 WHATWG 不等价）。
`37` 对应 `strip-left-paren`。**每条都能抓住至少一个真实违约写法。**

**N3 结构性断言（不看语料）**：`extracted_url` 的每个字符都必须落在
`U+0021–U+007E` 且不属于 ``"`` ``'`` `<` `>` `` ` `` `\`。`validate.mjs` 与 `crosscheck.mjs`
都执行它——所以**语料没写到的新字符**（希伯来文、泰文、组合符……）同样能被抓住。
实测：插件实现在语料外的 8 个字符上与契约 8/8 一致。

## 凭据脱敏（公开仓库前必读）

**`fixtures/` 里的 JWT 是占位符，不是凭据。**

上游（xdown.app / tikvideo.app）返回的媒体链接形如
`https://dl.snapcdn.app/get?token=<JWT>`，那个 JWT 是**带签名的凭据**。
`fixtures/` 会整包 vendor 进**公开仓库**，所以签名段必须消除。

### 脱敏规则

| 段 | 处理 | 理由 |
|---|---|---|
| segment 1 · header | **保留**（`eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9`） | 结构完整性 |
| segment 2 · payload | **保留**（`url`/`filename`/`nbf`/`iat`/`exp`） | **门禁要用**：quality 推导、过期判定、文件名归一 |
| segment 3 · **signature** | **替换为 43 个 `A`** | 这是秘密本身；HS256 签名 32 字节 → base64url 43 字符 |

另外 `k_token`（上游 HTML `<script>` 里的 64 hex 签名，与 `k_exp` 配对）同样替换为 64 个 `A`，
`k_exp` 保留。

> ### 看到 `eyJ` 不等于泄漏
>
> `fixtures/` 里 `eyJ` 有 **54 处**命中 —— 那是 **27 个 token × 2**：
> JWT 的 header 与 payload 都是 JSON 对象，而**任何** JSON 对象的 base64url 都以 `eyJ` 开头
> （`{"` → `ey` + `J`）。
>
> 所以「`grep eyJ` 为空」是个**错误的代理指标**：只要保留三段结构就永远不可能为零，
> 而为了让它为零去做编码技巧（例如给 JSON 加前导空格让 `eyJ` 变 `IHsi`）只会制造**安全剧场**——
> 扫描通过 ≠ 没有凭据，且会诱导下一个人"把假 token 伪装得更像真的"。
>
> **门禁验的是"签名段是占位符"，不是"文本里没有 eyJ"。**

### `jwt-redaction` 门禁

`tools/probe/validate.mjs` 里的 `jwt-redaction` 检查类，对**全部 57 个** `fixtures/**/*.json` 跑语义断言：

1. 找出所有三段 JWT → **签名段必须等于 43×`A`**，否则报「真实凭据泄漏」
2. 找出所有 `k_token = "…"` → **必须是 64×`A`**
3. 保留 header/payload 不动（claims 仍可解析，证明结构完整）

它抓的是**任何非占位签名**——真实 token、以及任何"看起来真"的假 token，都抓；
不依赖前缀形状，不会被编码技巧绕过。

**位置很关键**：该检查在 `validate.mjs` 里位于 `kind === 'raw'` 等分支 `continue` **之前**。
否则 `fixtures/raw/*.json`（token 最集中的地方，27 个里有 9 个）会被静默跳过。

### 重抓后必须重新脱敏

```bash
node tools/probe/capture.mjs <url>      # 抓新快照 → 写入 fixtures/raw/（含新鲜 JWT）
# 脱敏：签名段 → 43×A；k_token → 64×A；其余字节一律不动
node tools/probe/validate.mjs           # jwt-redaction 会拦住忘记脱敏的情况
```

**`fixtures/raw/*.json` 是上游原始响应快照**：脱敏**只替换 token 字符串本身**，
不改 HTML 片段、转义、空格、换行——否则它就不再是"原始响应"，parity（离线复放一致性）也就失去意义。
已逐字节验证：对脱敏前的备份跑同一个脱敏函数，结果与现状**57/57 完全相等**，即除 token 外零字节改动。

### 签名 CDN URL 的状态（报告型检查，永不判失败）

JWT 脱敏保护的是**签名段**，但它保护不到 **JWT payload 里的 CDN 直连 URL**。
实测 `fixtures/` 里有 **1 条**（出现于 2 个文件）带签名参数的 URL：

```
p5-ex-gddgtc-sign.douyinpic.com
  x-expires=2026-12-23T03:00:00Z
  x-signature=2Ij7JV7PpccsIB8cw6v1vr7%2BqTg%3D
  in: fixtures/positive/b_douyin.json, fixtures/raw/b_douyin_tikvideo.json
```

**裁决：保持原样，不脱敏**（三条理由，第一条不是"会过期"）：

1. **内容本身公开** —— 那是抖音上一条公开视频的封面图。泄漏"公开内容的直连地址"不构成凭据泄漏；
   而 JWT 签名能兑换**完整媒体文件**，两者不是一个量级。
2. **部分脱敏更危险** —— 只脱 JWT 却留着 CDN URL 还说"已脱敏"，会让人以为没有可用 URL 从而放弃审计。
3. **动它会破坏语料证明力** —— `parse-ajaxsearch.mjs` 从 payload 解出 `url`/`filename`/`exp`
   来产出 ResolveResult，改 URL 就改了测试基准（违反原则 4：fixtures 不能因为实现改而改）。

**但它是可见的**：`validate.mjs` 每次运行都打印一节

```
---- signed urls in fixtures (report only, never fails) ----
  p5-ex-gddgtc-sign.douyinpic.com   x-expires=2026-12-23T03:00:00Z  [UNEXPIRED  (13.7d left)]
    x-expires, x-signature
    in: fixtures/positive/b_douyin.json, fixtures/raw/b_douyin_tikvideo.json

  1 unexpired signed URL(s) of 1. These point at PUBLIC content (not a credential).
```

规则：扫所有带 `x-expires=`/`x-signature=`/`sig=` 的 URL → 解析 `x-expires`（Unix 秒）
与当前时间比 → **存在未过期项只打印警告与计数，不判失败**；全部过期时打印
`0 unexpired signed URL(s)`。

**为什么是报告不是失败**：该 URL 指向公开内容，不阻塞发布；判失败会逼人去改语料，
而改语料又会破坏证明力。报告把"凭据状态"从**靠人记得查**变成**每次跑门禁都可见**——
下次 `capture.mjs` 重新抓取产生新签名 URL 时，这里会立刻显示，不用等下一个人来发现。

## 语料是怎么产生的（可复现）


```bash
# 采集原始字节（每个 case 1 次请求，串行 ≤1 req/s）
node tools/probe/capture.mjs --case a_x_xdown
node tools/probe/capture.mjs --case b_douyin_tikvideo
node tools/probe/capture.mjs --case neg_invalid_xdown
node tools/probe/capture.mjs --case neg_notfound_xdown
node tools/probe/capture.mjs --case neg_api_unreachable
node tools/probe/capture.mjs --direct          # 两条直连不可达负例

# 实测已下载的渲染（离线，0 次请求）
node tools/probe/measure-fixtures.mjs

# 由 raw + measurements 推导期望值（离线，0 次请求）
node tools/probe/resolve.mjs --replay fixtures/raw/a_x_xdown.json      --out fixtures/positive/a_x.json
node tools/probe/resolve.mjs --replay fixtures/raw/b_douyin_tikvideo.json --out fixtures/positive/b_douyin.json
node tools/probe/resolve.mjs --replay fixtures/raw/neg_invalid_xdown.json --out fixtures/negative/neg_001_invalid_url.json
# …其余负例同理

# URL_EXPIRED 用注入时钟生成（语料签名在采集后 1 小时内仍然有效，不能靠等）
node tools/probe/resolve.mjs --replay fixtures/raw/a_x_xdown.json --assert-fresh \
     --now 2026-12-09T07:00:00Z --out fixtures/negative/neg_006_url_expired.json
```

**`positive/` 与 `negative/` 不是手写的**，是上一条命令的输出。手工修改它们等于改期望值——
真要改期望值，先改契约，再改实现，最后重新生成。

## 为什么 `raw/` 不能手改

`raw/` 是上游在某一刻的真实响应。它包含当时的签名参数与过期时间，因此：

- 里面的 JWT 早已过期 —— 这是**预期**的，语料用于验证解析逻辑，不用于下载。
- `validate.mjs` 因此**不**断言 `expires_at > now`，只断言
  `expires_at - resolved_at ≈ ttl_s`（±600s）以及 `ttl_s == 3600`。
- 想更新语料，只能重新采集（会消耗请求），不能编辑。

## 与 `tools/probe/.cache/snapshots/` 的区别

| | `fixtures/raw/` | `tools/probe/.cache/snapshots/` |
|---|---|---|
| 谁写 | 只有 `capture.mjs` | 每次线上 `resolve.mjs` 自动写 |
| 是否 curated | 是，人工挑选并入库 | 否，按响应 sha 命名，可随时删 |
| 作用 | 契约基线 | 让**任意一次线上运行都可离线复放** |

线上结果同样带 `snapshot_ref`（指向 cache），所以线上失败不需要"再复现一次"就能调试。

## 语料覆盖度

| 场景 | 覆盖 |
|---|---|
| X 多档位 + 封面图 | ✅ `a_x.json`（6 asset，1 个 measured + 4 个 derived-url + 1 个 not_applicable） |
| 抖音 4 锚点 → 3 asset 去重 | ✅ `b_douyin.json`（`ASSET_DEDUPED`） |
| HD 标签与实际画质相反 | ✅ `b_douyin.json`（`HD_HINT_CONTRADICTED`） |
| 标签用长边、契约用短边 | ✅ `a_x.json`（`LABEL_USES_LONG_SIDE` ×5） |
| `&nbsp;` / `&amp;` 实体 | ✅ 抖音 MP3 标签 5 处、MP4[2] href 23 处 |
| 非法链接 | ✅ `neg_001` |
| 不存在 / 私密（上游不可区分） | ✅ `neg_002` |
| 直连超时 | ✅ `neg_003` |
| DNS 不可解析（内容域 / provider 域） | ✅ `neg_004`、`neg_005` |
| 限流 429 | ❌ 未构造（会主动触发第三方限流，不做） |
| `URL_EXPIRED` | ✅ `neg_006`：用 `--now 2026-12-09T07:00:00Z` 越过语料的 `exp` 触发，不依赖真实等待 |
| tiktok 平台（解析链） | ❌ 无正向语料（本机未验证） |
| tiktok/X 的分享原文形态（提取） | ✅ `input/02`、`input/03`（**synthetic**：按真实形态构造，非实测采集） |
| `quality_source=provider-metadata` | ⚠️ **合成**样本 `c_p2_provider_metadata.synthetic.json`；真实样本需 P2/P3 可达 |

未覆盖项如实列在这里，而不是用一条"看起来也过"的假语料充数。
