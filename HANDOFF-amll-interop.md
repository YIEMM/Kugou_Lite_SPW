# 交接文档：Kugou-Lite 适配 AMLL into SPW

> 生成时间：2026-11-28 15:50（Asia/Shanghai）
> 用途：新会话续接本任务。**先读这一份，再读账本 `.superpowers/sdd/amll-interop/progress.md`。**

---

## 0. 一句话现状

阶段一（逐字歌词精度）的**转换器已完成并提交**，但审查发现**一个生产常态路径的真实缺陷待修**；阶段二的桥接代码**已写完但从未编译、未跑测试、未提交**。

| 项目 | 状态 |
|---|---|
| 分支 | `feature/amll-interop`（自 `cfc2e64` 切出） |
| HEAD | `f5b1bd1` |
| 工作树 | 4 项未提交（见 §4） |
| Task 1（TtmlCodec） | ✅ 已提交 `ce22d3d`，7/7 测试通过 |
| Task 1 缺陷修复 | ❌ **未做**（审查发现，见 §5.1） |
| Task 2（AmllBridge） | ⚠️ 代码已写（485+444 行），**零编译零测试** |
| Task 3（装配） | ⬜ 未开始 |
| Task 4（真机） | ⬜ 未开始 |

---

## 1. 任务目标（两阶段）

**阶段一（用户中途插入的关键约束）**：先解决逐字歌词精度问题。
用户原话：「等一下，我可能好像需要先获取更为精确的逐字歌词」

**阶段二**：把 Kugou-Lite 的歌词通过 JMX 投给 AMLL，参照上游
https://github.com/GaBoron/AMLL-into-SPW

**精度结论（已查证，不要再重复调研）**：rust sidecar 的 `/lyric` 直连 `lyrics.kugou.com/download`，配合 `KugouApi.lyric(fmt="krc")` 已提供**毫秒级 KRC**。精度丢失**只发生在 Kotlin 层**——`KrcLyrics.toEnhancedLrc` 用厘秒截断（`%02d:%02d.%02d`），`PlaybackBridge` 写入的是 `.lrc`。所以 TTML 必须从 **KRC 原始字符串**转换，不能从增强 LRC 转。

---

## 2. 已完成的工作

### Task 1：TtmlCodec（提交 `ce22d3d`）

`src/main/kotlin/cn/spw/kugou/lite/sidecar/TtmlCodec.kt`（202 行）
`src/test/kotlin/cn/spw/kugou/lite/sidecar/TtmlCodecTest.kt`（224 行，7 用例）

`object TtmlCodec { fun toTtml(raw: String): String? }` —— KRC 走 Word 模式（毫秒逐字），LRC 走 Line 模式；无有效行返回 null。

**已实现的关键规则**：
- 根元素四属性 + `itunes:timing` 与金样本逐字一致
- 时间戳 `%02d:%02d:%02d.%03d`，`Locale.ROOT`，允许 >1 小时
- 转义 `& < > " '` 全量，**`&` 必须最先**（否则二次转义）
- **词元 end 规则**：末词元恒 = 行起点+行时长；非末词元 = `dur>0 ? 起点+dur : 下一词元起点`。`when` 分支**顺序是语义的一部分**，末词判断必须放前面（写错会得到 857 而非 2709，这个 bug 真发生过一次）
- 空文本词元参与边界计算但输出跳过

**证据**：TDD 日志在 `.superpowers/sdd/amll-interop/`：`t1-red.log`（编译失败）→ `t1-green3.log`/`t1-green4.log`（BUILD SUCCESSFUL）。

> ⚠️ **实现者说明**：Task 1 由 lead 接管完成（原 agent-1 卡死 30 分钟后才响应）。审查由两个独立 agent 做过——agent-2 只看 diff 判「通过」，review-t1 深读到链路判「需要修复」。**采信 review-t1**（它给了可验证的证据链）。

---

## 3. 待办任务

### 3.1 立即做：修 `fromLrc` 重复时间戳缺陷（Important，必须先做）

详见 §5.1。这是进入 Task 2 收尾前的硬前提。

### 3.2 Task 2：AmllBridge —— 跑测试、修编译错误、提交

代码已由子代理写完（**未编译过**），文件：
- `src/main/kotlin/cn/spw/kugou/lite/host/AmllBridge.kt`（485 行，未跟踪）
- `src/test/kotlin/cn/spw/kugou/lite/host/AmllBridgeTest.kt`（444 行，未跟踪）
- `.superpowers/sdd/amll-interop/task-2-report.md`（154 行）

**下一步命令**：
```bash
cd "F:/out_git/Slat_Player_Connect_Kugou_Plugin/Kugou_Lite_SPW"
export JAVA_HOME='C:\Users\Y.I\AppData\Roaming\.hmcl\java\windows-x86_64\graalvm-25.0.3-jdk'
export GRADLE_USER_HOME='F:\out_git\Slat_Player_Connect_Kugou_Plugin\Kugou_Lite_SPW\.gradle-home'
./gradlew.bat test --tests "cn.spw.kugou.lite.host.AmllBridgeTest" --console=plain
```

**已知高概率编译错误点**（实现者自己列的，逐条核对）：
1. `MBeanOperationInfo.signature` 是 `MBeanParameterInfo[]`，必须取 `.type` 再比
2. 测试里的假接收器接口必须是 `public`（否则 `NotCompliantMBeanException`，全部用例一起红）
3. `synchronized` 是 inline，里面不能给 `val` 赋值
4. `arrayOf<Any>` 而非 `arrayOf<Any?>`
5. `close()` 先 `shutdownNow` 再撤回

**实现要点（已按契约写，审查时照此核对）**：
- `object AmllBridge : AutoCloseable`，包 `cn.spw.kugou.lite.host`，**JDK-only 零新依赖**
- API：`offer(trackId, rawLyrics)` / `clear(trackId)` / `configure(provider: HostIdentityProvider?)` / `close()`
- ⚠️ **对简报的裁定**：简报要求 `configure(identityProvider: () -> TrackWatcher.HostIdentity?)`，但 `TrackWatcher.HostIdentity` 当时不存在会导致编译失败。实现改为**自带** `HostIdentityProvider` + `HostIdentity(trackId, audioPath)`。理由写在 `AmllBridge.kt:15-27`。**Task 3 接线时把 lambda 转成该接口即可。**
- 单守护线程 500ms reconcile，**所有 MBean 调用只在 worker**；状态全在 `synchronized(lock)`
- 可用性 = `isRegistered && ProtocolVersion==1 && Active==true`
- 不重试轰炸：同 `(revision, audioPath)` 不重发

### 3.3 Task 3：装配（未开始）

简报：`.superpowers/sdd/amll-interop/task-3-brief.md`

要接线的地方：`LyricsRegistry` / `TrackWatcher` / `Settings`（`amllBridge` 开关归 Task 3）/ `KugouLitePlugin`。

⚠️ **分派 Task 3 前必须重查 `git status`**：`TrackWatcher.kt` 可能有并行会话的 WIP 修改。若 WIP 仍在，改走「新建独立 TrackIdentityProvider 文件」路线，不要动 `TrackWatcher.kt`。

### 3.4 Task 4：构建 + 真机（未开始，建议 lead 亲做）

`./gradlew.bat test plugin` → 产物 `build/libs/plugin-cn.spw.kugou.lite-0.3.0.spmod` → 按 R2 流程安装 → 真机验证 → 对照日志。

---

## 4. 当前工作树（4 项未提交）

```
 M src/main/kotlin/cn/spw/kugou/lite/ui/DiscoverPage.kt          ← 并行会话的 WIP，不要动
?? src/main/kotlin/cn/spw/kugou/lite/host/AmllBridge.kt          ← Task 2 产物
?? src/test/kotlin/cn/spw/kugou/lite/host/AmllBridgeTest.kt      ← Task 2 产物
?? src/test/kotlin/cn/spw/kugou/lite/ui/DiscoverSessionTest.kt   ← 并行会话的 WIP，不要动
```

**铁律**：提交时一律显式 `git add <指定文件>`，**禁止 `-A` / `.`**——会把并行会话的 WIP 卷进来。

---

## 5. 已知缺陷与待修项

### 5.1 【Important，必修】fromLrc 重复时间戳导致主副文本倒置

**证据链（全部已核实）**：
1. `KrcLyrics.kt:293` — 译文行用 `formatTime(lineStart)`，与原文行**时间戳完全相同**（R6 的历史修复，注释写明曾因加 10ms 被改坏）
2. `AudioCache.kt:523` — 写 `.lrc` 用的正是 `KrcLyrics.toEnhancedLrc(lyrics)`（含译文）
3. `PlaybackBridge.kt:305-311` — 注册表未命中时把该 `.lrc` 原样读回
4. 该 `.lrc` 不含 KRC 词元 → `isKrc` 为 false → 必然进入 `fromLrc`
5. `TtmlCodec.kt:142-148` — 同时间戳两条各建一行，`end` 取「下一条起点」→ **主行 `begin == end`（零时长）**，译文行占满整段

**后果**：上游 `TtmlReader.kt:168` 用 `maxOf(start+1, end)` 兜底 → 原文行只剩 1ms、**译文被当成正式歌词行显示整个时长**。主副文本倒置 + 原文闪一下。

**触发条件**：任何有译文的已缓存曲目，**App 重启后播放就触发**。是生产常态，不是边角。

**修法**：`fromLrc` 建 entry 后按时间戳去重——同一 `ts` 的第一条作正文，其余合并成行内 `x-translation` span（复用 `render` 的 `translation` 参数，把现在硬传的 `emptyList()` 换掉）；`end` 改取「下一个**严格大于**本行起点的时间戳」。

**必须补测试**：直接把 `KrcLyrics.toEnhancedLrc` 的真实输出喂给 `toTtml`，断言主行时长正常 + 译文是 `x-translation` span。

### 5.2 【次要】KRC 分支「全空返回 null」不成立

`TtmlCodec.kt:91-94`：`toks.isEmpty()` 且 body 空白时仍 `lines.add`，产出空 `<p>` 并返回非 null。LRC 分支满足该语义，KRC 不满足。修法：建 `Line` 前 `if (words.isEmpty()) continue`。

### 5.3 【次要，可不改】其他

- `escape` 未剔除 XML 1.0 非法控制字符（金样本同样缺口，对齐既有行为）
- `[offset:]` 未参与计算（与 `toEnhancedLrc` 口径一致，建议 KDoc 记一句）
- 非末词元 `dur` 略超下一词元起点时未钳制（符合简报字面规则，不改）

---

## 6. 关键契约（照抄，不要改）

**JMX 端点**（AMLL 启用时注册，平台 MBeanServer，**进程内无网络**）：
- ObjectName：`io.github.gaboron.amllspw:type=TtmlReceiver,version=1`
- 可用判定：`isRegistered && getAttribute("ProtocolVersion")==1 && getAttribute("Active")==true`
- 方法签名串（已对上游源码核实）：
  - `submitTtml` → `["java.lang.String","java.lang.String","java.lang.String","long"]`
  - `selectLyrics` → 同上（**可选**，用 `getMBeanInfo(...).operations.any { it.name == "selectLyrics" }` 探测，不存在则回退 submitTtml）
  - `clearTtml` → `["java.lang.String","java.lang.String"]`
- 底部信息栏：`io.github.gaboron.amllspw:type=FooterReceiver,version=1` 的 `submitFooter(...)`

**TTML 根元素**：
```xml
<tt xmlns="http://www.w3.org/ns/ttml" xmlns:ttm="http://www.w3.org/ns/ttml#metadata" xmlns:itunes="http://music.apple.com/lyric-ttml-internal" itunes:timing="Word|Line">
```
译文 `ttm:role="x-translation"`、罗马音 `ttm:role="x-roman"`，都是**行内 span，无独立时间轴**。

---

## 7. 环境与工具坑（这些会浪费你很多时间）

### 7.1 子代理会卡死 —— 最严重的问题

本会话有 4 个子代理，**全部出现过长时间无响应**：
- agent-1：写出测试文件后卡死 30 分钟，收到 STOP 才回「ok」
- agent-2：跑了 45 分钟才出报告
- review-t1 / impl-amll：分别卡了 20+ / 25+ 分钟后才产出

**有效规避手段**（已验证）：
- 提示词里写死「**你绝对不能运行任何 shell / gradle / git 命令，只许 write/read 文件，测试由 lead 跑**」——这条让 impl-amll 成功产出（虽然慢）
- 卡住时发一条明确的 STOP / 硬指令，通常能唤醒

**不建议**：指望子代理跑 gradle（gradle daemon 被并行会话抢占，一跑就卡）。

### 7.2 zcode 子代理不可用

用户要求「审查子代理用 GLM-5.3-Flash」。实测：
- `zcode_start_plan_status` **能查到**账户池：4 个账户全启用，模型 `GLM-5.3` / `GLM-5.3-Flash`。用户问的 `1d7109d3-b033-449a-8ea1-b8e27d09ff54` 是 **#4，昵称 yiemm**
- 但 `list_subagent_models` 对本会话**只放行 `workbuddy`**；`zcode-start-plan` 与 `zcode-start-plan-acct-<ID>` 均报 `not allowed for this Session`

**结论**：需在 DSH 设置里为子代理放行 zcode，且多半要**重开会话**才生效。放行前子代理只能跑 `workbuddy/deepseek-v4.1-flash`。

### 7.3 其他

- **bash 工具**：本会话已是 danger-full-access + never-ask，bash 可用。syntax 是 bash 不是 PowerShell
- **gradle**：`export JAVA_HOME=...` 后跑 `./gradlew.bat`（不是 `set`，那是 cmd 语法）
- **gradle 卡住**：日志只写「Starting a Gradle Daemon, 9/10 busy daemons」就停 → daemon 被并行会话抢占，重试 + 加长超时
- **睡眠限制**：run_code 里 `setTimeout` >5s 被拒；前台 `sleep >5s` 被拒。要看长任务就轮询日志文件
- **`todo_write`** 不接受 `id`；**`task_brief`** 的 quote 必须**逐字**（包括换行，建议用单行片段）
- **基线非全绿**：536 个测试里 3 个失败（`TrackWatcherReflectCacheTest` ×2、`BugProbeTest.probe09`），归因于并行会话 WIP。**任务验收用聚焦测试**，全量绿门禁推迟到 Task 3 收尾或并行会话静默后

---

## 8. 红线（违反即返工）

| 编号 | 内容 |
|---|---|
| **R5** | 歌词扩展点只按 `MediaItem.id` 精确匹配（id 必须以 `kugou-` 开头），**禁止用「当前曲目」兜底**——会错配到上一首 |
| **R6** | 译文行时间戳必须与原文行**完全相同**，**禁止加偏移**（宿主靠同时间戳合并主副文本） |
| **R13** | 仓库文本 LF（`.gitattributes` 已锁定，编辑时无需手检） |
| **R15** | 关键决策留**中文注释解释「为什么」** |
| **R16** | **TDD**：先写锁定行为的测试再实现 |
| **R17** | 所有酷狗服务端通信只在 `sidecar/rust`，Kotlin 层禁止发请求或复刻签名 |
| **R14** | 提交用 Conventional Commits 中文格式 |

**额外**：`KrcLyrics.kt` 在本计划内**零改动**（Task 1 的硬性要求，已核实未碰）。

---

## 9. 新会话启动指令

直接粘这段给新会话：

```
继续 Kugou-Lite 适配 AMLL into SPW 的任务。
先完整读这两份：
1. F:\out_git\Slat_Player_Connect_Kugou_Plugin\Kugou_Lite_SPW\HANDOFF-amll-interop.md（交接文档）
2. F:\out_git\Slat_Player_Connect_Kugou_Plugin\Kugou_Lite_SPW\.superpowers\sdd\amll-interop\progress.md（完整账本）

仓库：F:\out_git\Slat_Player_Connect_Kugou_Plugin\Kugou_Lite_SPW
分支：feature/amll-interop  HEAD: f5b1bd1

按顺序做：
A. 修 §5.1 的 fromLrc 重复时间戳缺陷（先写测试，TDD），修完跑 TtmlCodecTest 确认 7+N 全绿
B. 跑 AmllBridgeTest（命令在 §3.2），修编译错误直到全绿，然后显式 git add 三个文件提交
C. 继续 Task 3 装配（先查 git status 确认 TrackWatcher.kt 有没有并行 WIP）

铁律：
- 提交只许 git add 指定文件，禁止 -A / .
- 不要动 DiscoverPage.kt 和 DiscoverSessionTest.kt（并行会话 WIP）
- 派子代理时提示词必须写死「不许运行任何 shell/gradle/git 命令，只许读写文件」
- 任务验收用聚焦测试，全量基线目前非全绿（3 个已知失败归因并行 WIP）
```

---

## 11. 真机验证结果（2026-11-28）

### 11.1 已修复：桥从未成功投喂过

`666aaab` 之前，全日志 `grep -c '已提交 TTML'` = **0**，桥一次都没投喂成功。
两个缺陷叠加：

**缺陷 A：身份恒为空。** `readCurrentAudioPath()` 复刻的是
`WorkshopApi.playback().getCurrentMediaItem()`，而后者自己注释写着
「官方 API（常返回 null，仅作兜底）」。真机日志恒为：

```
[amll] 身份未就绪或已切歌，暂不提交：选择=kugou-0207... 当前=无
```

修法（`a283873`）：改从 `PlaybackController` 队列状态取 `(id, path)` 成对返回。
path 必须与宿主逐字符一致，AMLL 侧 `normalized()` 比较才能过。

**缺陷 B：selection 被队列预取抢占。** `LyricsRegistry.put` 末尾无条件调
`AmllBridge.offer`，但 `put` 不只在切歌时调用——`PlaybackBridge` 建完队列后会
**后台批量预取**整条队列歌词，每次预取完成都 put，每次都覆盖 selection。
于是 selection = 「最后预取完成的那首」，与在播曲目无关：

```
17:26:01 [cache] 已缓存 AE1A3D1E...-flac.flac          ← 预取
17:26:04 [cache] 已写入逐字歌词 573A19A2...-flac.lrc   ← 预取，最后完成
17:27:37 [amll] 已切歌，暂不提交：选择=573A 当前=30C94A
```

修法（`666aaab`）：`put` 改为 `if (trackId == currentTrackId) feedBridge(trackId)`；
`markCurrent` 补一次 feedBridge（歌词常在成为当前曲目**之前**就到）。
新增 `rawById` 存原始 KRC——`byId` 存增强 LRC，AMLL 要吃原始 KRC。

**修完效果（真机）**：`选择` 与 `当前` 首次相等，桥真的调到了 `selectLyrics`。
回归测试 `AmllCurrentGatingTest` 四例，核心用例精确复刻上述时序，改前必红。

### 11.2 未解决：AMLL 侧拒收（上游问题）

桥开始调 `selectLyrics` 后，AMLL 全部返回 false：

```
AMLL 拒收 TTML（selectLyrics）：id=kugou-81A104A5...
    我方path=C:\Users\Y.I\Music\audio-cache\81A104A5...-flac.flac TTML长度=35672
```

`TtmlInbox.accept` 五条拒收条件逐一排除：

| 条件 | 结论 |
|---|---|
| `offsetMs` 越界 | 传 0，排除 |
| `ttml.length > 4,000,000` | 实测 35,672，排除 |
| `parse(ttml) == null` | 产物落盘验证：XML 合法、`http://www.w3.org/ns/ttml` 正确、`HH:MM:SS.mmm` 合法，排除 |
| `current()?.matches(track) != true` | **← 根因** |
| `generation != observed` | 与上一条同源，排除 |

**根因**：`AmllRuntime.kt:335` 用同一个不可靠 API 取当前曲目：

```kotlin
private fun hostMediaItem() = WorkshopApi.playback.getCurrentMediaItem()?.takeIf { ... }
private fun currentIdentity() = currentMediaItem()?.let(::identityFor)
```

真机返回 null → `currentIdentity()` 为空 → `matches` 判假 → 拒收。
**这是缺陷 A 在 AMLL 侧的对称翻版**：两边都依赖那个常返回 null 的 API，
我们这侧已绕开，AMLL 那侧没有。

### 11.3 后续方向

1. **给 AMLL 作者提 issue**（推荐）：证据齐全，确属上游缺陷。
   论据：`WorkshopApi.playback.getCurrentMediaItem()` 在 PF4J 插件环境下不可靠，
   应改由 `PlaybackController` 队列状态兜底。
2. **试投喂空 path**：`matches` 在「两端都空」时只比 id。但 AMLL 侧 path 非空时
   仍拒收，**不保证成功**，需实测。
3. 等上游修复。

### 11.4 本轮提交

| Commit | 内容 |
|---|---|
| `a283873` | 身份改从队列状态取真实 path |
| `666aaab` | 投喂门禁：预取不抢占当前曲目 |
| `710e651` | 拒绝日志补 path 与 TTML 长度（纯诊断） |

全量 `./gradlew.bat test` 586 例全绿。
---

## 10. 参考材料位置

| 材料 | 路径 |
|---|---|
| 完整账本（所有裁决与证据） | `.superpowers/sdd/amll-interop/progress.md` |
| 计划书 | `docs/superpowers/plans/amll-interop-plan.md` |
| 三份任务简报 | `.superpowers/sdd/amll-interop/task-{1,2,3}-brief.md` |
| Task 1/2 报告 | `.superpowers/sdd/amll-interop/task-{1,2}-report.md` |
| Task 1 审查 diff | `.superpowers/sdd/amll-interop/review-cfc2e64..ce22d3d.diff` |
| TDD 日志 | `.superpowers/sdd/amll-interop/t1-{red,green,green2,green3,green4}.log` |
| 基线测试日志 | `.superpowers/sdd/amll-interop/test-baseline.log` |
| AMLL 上游金样本 | `build-research/amll-ref/`（`TtmlWriter.kt` 是 TTML 权威形状，`TtmlReader.kt` 是解析侧） |
| Lyrico 参考插件 | `build-research/lyrico-ref/Lyrico-Plugins/`（词元规则来源） |
