# 交接：2026-12-12 缺陷修复批（「查看交接文档，修复所有 bug」）

> 写这份文档时所有改动**都没有提交**，也没有装机。工作区在 `Kugou_Lite_SPW/`（真正的 git 仓库），分支 `main`，基线 `a9fc773`。
> 上一批交接见 `HANDOFF-2026-12-migration.md`、`HANDOFF-2026-12-migration.b1.md`（外层目录）、`HANDOFF-amll-interop.md`；本文只记这一批动了什么、没动什么、哪里没验证。
>
> **本文按第二轮结束时的状态整体重写过。** 第一轮（上一个会话，被中断）修了 2.1 – 2.5 与第 3 节的大项，但停手时播放链路的代码还没编译过、全量没跑过、第 6 节是空的。
> 第二轮接手：把构建和全量跑绿，修掉全量暴露的问题，又新修了 10 项（2.6 节，标「二轮」），补做了变异验证与压测。**整批仍然没有上过真机。**

## 0. 一句话状态

- 交接文档里列的缺陷，**能算「缺陷」的都修了**：第一轮 25 项（2.1 – 2.5、3.3）+ 第二轮 10 项（2.6）。属于功能取舍、或要你拍板的没动（第 5 节）。
- 全量 `./gradlew.bat test plugin`：**195 个测试类 / 1502 项 / 0 失败 / 0 跳过，`BUILD SUCCESSFUL`**（基线是 175 类 / 1294 项）。
- **没有任何一项修后在真机上验证过。** 最大风险仍是「重启接管宿主恢复的队列」（第 3 节）：它改了播放链路的核心。它带总开关 `TrackWatcher.takeoverEnabled`，真机出问题先关它（3.4 节）。
- 验证做到哪一步（第 6 节）：全量绿；时序用例压测通过；**变异验证**（把每处修复单独改回去，确认对应用例变红）第二轮 17 处全杀、第一轮 27 处全杀。

## 1. 怎么跑

```bash
# 仓库：F:/out_git/Slat_Player_Connect_Kugou_Plugin/Kugou_Lite_SPW
export JAVA_HOME='C:\Users\Y.I\AppData\Roaming\.hmcl\java\windows-x86_64\graalvm-25.0.3-jdk'
export GRADLE_USER_HOME='F:\out_git\Slat_Player_Connect_Kugou_Plugin\Kugou_Lite_SPW\.gradle-home'
./gradlew.bat test plugin --console=plain
```

- 基线（改动前）：175 个测试类 / 1294 项 / 0 失败。
- 现在：**195 个测试类 / 1502 项 / 0 失败 / 0 跳过，`BUILD SUCCESSFUL`**。
- 产物：`build/libs/plugin-cn.spw.kugou.lite-0.3.0.spmod`，5098947 字节，sha256 `e962ebc158cb6c300a76b9dd18773301611697fd31849894f6d7a7cdf9d48833`；build-info：`commit=a9fc7738 branch=main state=dirty builtAt=2026-12-12 19:49`。已核对：包里是最终代码（426 个插件类，含本轮新加的 `roundAlive` / `duringPick` / `scheduleEnrich` / `needsFill` / `waitingForSidecar`），不含测试类。
- **测试日志现在写到 `build/test-logs/kugou-lite.log`**，不再写进 `%APPDATA%/…/cn.spw.kugou.lite/logs/`。那个线上日志文件里有 2026-12-12 12:14 – 12:20 的一段是旧测试写的（`[exec] 后台任务异常：boom`、`回填炸了`、`读队列状态失败：ClassNotFoundException`），拿它当证据时要排掉。
- 原生库（`src/main/resources/native/*.dll`）被 `.gitignore` 忽略，新 worktree 里要手工拷。
- 辅助脚本在外层目录 `.dsh-import-tmp/bugfix2/`（不在仓库里，可能被清）：
  `rungradle.sh <日志名> [gradle 参数…]`、`targeted.sh <日志名>`（按 `targeted-tests.txt` 跑定向集）、`failures.py <结果目录> [--all]`、
  `mutate.py` / `mutate1.py`（变异：`list | verify | apply [编号…] | restore | check`）、`mutrun.sh` / `mutrun1.sh`（逐个变异跑测试）、`stale_rebind.py`（扫日志里的迟到重绑）。

## 2. 这一批修了什么（按主题）

「验证」一栏是证据等级：**单测** = 只有单元测试；**日志** = 另有线上日志佐证缺陷存在（不等于修后上过真机）；**变异** = 把这处修复单独改回去，对应用例会变红（第 6 节有表）。**没有任何一项修后在真机上验证过。**

### 2.1 解析与标签

| 缺陷 | 修法 | 测试 | 验证 |
| --- | --- | --- | --- |
| `JsonLite` 尾随多余内容被静默接受、15 位以上整数 id 读成科学计数法 | 文档级 `parseDocument()`（BOM 容忍、尾随内容报 `Malformed`）；整数返回 `Long`，`asString` 吐纯数字 | `JsonStrictParseTest`；probe04/05/11 翻转 | 单测；变异 R1 / R2 / R3 |
| 自建歌单 `timelen` 被当成秒（100 秒以下的歌全部放大 1000 倍） | 一律按毫秒换算，`time_length` 秒作兜底 | probe02 翻转 | 单测；变异 R4 |
| 歌手名里的 `&` 被当成多歌手分隔符切开 | 分隔符去掉 `&` | probe07 翻转 | 单测 |
| ID3v2.4 标签按 v2.3 读（syncsafe 尺寸、扩展头、unsync）→ 封面帧被破坏或整段丢 | 按标签自己的主版本解析与重写；扩展头 / footer / unsync 都处理；编码全部成功才清空文件；v2.2 与未知版本原样不动 | `Id3CoverWriterV24Test`；probe06 翻转 | 单测；变异 R24 / R25 |

### 2.2 文件写入

| 缺陷 | 修法 | 测试 | 验证 |
| --- | --- | --- | --- |
| `renameTo` 失败后的回退是「删掉目标再改名」，目标文件是好的也会被删 | 原子替换失败就放弃并报错，**绝不删已有目标** | `NativeLibAtomicWriteTest`、`FollowStoreTest`、`StorageMoverTest` 各加用例 | 单测；变异 R7 / R8 |
| 涉及 | `NativeLibExtractor`、`FollowStore`、`StorageMover`（后者一个文件失败不再中断其余） | | |

### 2.3 网络与缓存（根因：sidecar 把任何 200 响应按「域名 + URL」缓存 120 秒，不分 GET/POST）

| 缺陷 | 修法 | 测试 | 验证 |
| --- | --- | --- | --- |
| 写请求（POST、建/删歌单、加减歌、关注/取关）命中缓存，结果不可靠或读到旧状态 | 所有写请求带 `x-apicache-bypass` | `KugouApiWriteCacheBypassTest` | 单测 + 读 `sidecar/rust/src/server.rs` 确认缓存逻辑；变异 R16 / R5 |
| 写完立刻读拿到旧数据（删了歌单还在列表里、加了歌看不到） | 「脏标记」：写成功后 125 秒内相关读取也绕过缓存 | 同上 | 单测；变异 R17 |
| 历史页第一页是旧的 | 第一页绕缓存 | 同上 | 单测；变异 R6 |
| 风控（errcode 20028 / 「本次请求需要验证」）被当成登录失效，触发刷新 token、换音质重试，风控期间挨更多请求 | `classifyAuthBody` 区分 `LoginExpired` / `RiskControl`；风控时不刷新、不换档；`lastRiskControl` 与提示文案；日志里的上游响应脱敏 | 同上；`StreamRetryClassificationTest` | 单测；变异 R19 |
| 歌单列表接口失败显示成「暂无歌单」（b1 九-5） | `UserPlaylistsResult(playlists, failed)`；`PlaylistPage` 与 `PlaylistPickerSheet` 区分失败与空，失败可点重试 | 同上 | 单测；变异 R18 |

### 2.4 界面

| 缺陷 | 修法 | 测试 | 验证 |
| --- | --- | --- | --- |
| 删除歌单后列表不更新 | 本地先隐藏 → 后台 `verifyGone` → 强制重拉；服务端未确认时提示 | `KugouApiWriteCacheBypassTest` | 单测（`verifyGone` 本身没做变异） |
| 广场：接口失败显示成空；分类标签失败无提示；「加载更多」的迟到回包落到新列表上 | `SquarePage.failed` / `TagsPage.failed`；翻页带 `listToken`，过期回包丢弃 | `SquarePagingTest` | 单测（没做变异） |
| 搜索：旧关键词的翻页失败落到新关键词上 | `searchPageIsStale` | `SearchPagingTest` | 单测；变异 R26 |

### 2.5 播放链路（小项）

| 缺陷 | 修法 | 测试 | 验证 |
| --- | --- | --- | --- |
| `BufferIndicator.ALWAYS_ON = true` 带着上线（每 700ms 一条日志、缓冲条常驻） | 改回 `false`（交接文档明令「提交前必须改回」）；【二轮】加一条用例盯着 | `BufferAlwaysOnGuardTest` | 变异 R15 |
| 封面等待上限 2.5 秒（b1 九-15） | 压到 600ms。依据：线上日志 79 次等待，最小 100、中位 104、p90 171ms，只有 2 次超过 600ms。**代价**：宿主卡顿超过 600ms 的那次切换，封面重读可能落空（暂时占位图）。不认可就把 `CoverRefreshGate.HOST_APPLY_TIMEOUT_MS` 改回 `2_500L` | `CoverRefreshGateTest`、`CoverRefreshWaiterTest` | 单测 + 日志；变异 R14 |
| `removeFromQueue` 重建队列时当前曲目的地址只取缓存路径；当前曲目在流式播放（无本地文件）且邻位有不可播曲目时，正在播的歌当场断掉 | 抽出 `PlaybackBridge.planQueueRebuild`，与 `appendToQueue` 同一套 `QueueIndexPolicy.pathFor` | `PlaybackBridgeQueueRebuildTest` | 单测；变异 R21 |
| `TrackWatcher` 停止后无法再启动（`RejectedExecutionException`） | 每次 `start` 新建执行器并带代际号；旧循环醒来发现代际不符就退出 | `TrackWatcherRestartTest`；probe13 翻转 | 单测；变异 R11 |
| 队列项文本「取到下一个单引号」，歌名或路径带 `'` 被截断 | `PiscesItemText` 按模板顺序解析 | `PiscesItemTextTest` | 单测；变异 R12；【二轮】`PiscesMediaItemTemplateAbiTest` 对着真宿主归档锚定模板 |
| 「切到未知曲目」每 700ms 一条 | 同一首只记一次 | — | 单测（只是日志，没有用例守着） |
| 点歌后旧歌从头再响一下（日志 292 次点歌里有 2 次「点歌 X」后紧跟「检测到切歌：Y」） | `PickHandover`：登记新队列后、宿主换过去前，按住被取代的旧曲目 | `PickHandoverTest`、`TrackWatcherTakeoverTest` 末例 | 单测 + 日志；变异 R22 |
| TTML：只有行首时间戳、没有词元的 KRC 行产出空 `<p>`，整份为空时不返回 null（amll-interop §5.2） | 空行不渲染 `<p>`，但仍占住译文的行序下标（**不能**直接 `continue`，否则后面的译文错位一行） | `TtmlCodecTest` 用例 21 | 单测；变异 R13a / R13b |

### 2.6 【二轮】第二轮新修的 10 项

前三项是照着第一轮文档自己留下的「残余风险 / 没改」清单做的；中间两项是把「宿主还没换过去、监听先处理了」这类时序问题系统排查一遍找出来的；后五项是跑全量、压测、读代码时发现的。

| # | 缺陷 | 修法 | 测试 | 验证 |
| --- | --- | --- | --- | --- |
| 1 | 续拉队列时每次都对邻位最多 3 首重新取流，不看它们是不是已经有本地文件（原 3.6 节） | `QueueIndexPolicy.needsFill`：有缓存路径，或登记的本地文件还在，就不补 | `QueueFillNeedsTest`（5 条） | 单测；变异 M1 |
| 2 | 启动后固定 10 秒的旧缓存扫描不等宿主恢复队列：宿主恢复得晚，旧哈希文件先被改名，恢复的当前曲目变成「文件已不在」而重新下载（原 3.6 节） | `AudioCache.startupSweepDecision`：队列还是空的就 3 秒后再看，最多 10 次（约 30 秒） | `LegacySweepStartupTest`（10 条） | 单测；变异 M2 |
| 3 | 恢复的曲目没有 mixsongid / 封面 / 时长：hash 型曲目永远不进播放历史，AMLL 封面是空的（原 3.6 节） | `RestoredQueuePolicy.enrich`：它真的在播之后按「歌名 + 歌手」搜一次，只认 hash 完全相同的那条，补上 id / 封面 / 时长 / 专辑；补出来之前不喂上报（否则会被永久标成「跳过」） | `RestoredQueuePolicyTest`（+6）、`TrackWatcherTakeoverTest`（+3） | 单测；变异 M4a / M4b |
| 4 | **点歌流程「建宿主队列 → 登记队列」之间的空档**：监听恰好在这几毫秒轮询到，点选的那首又在旧队列里（同一歌单换歌，最常见），就被当成「切到了另一首」走完整条绑定链 —— 更新队列项打断刚开始的播放、补 play、延迟补 play | `TrackWatcher.duringPick(点选的曲目) { 建队; 登记 }`：这段时间轮询不碰点选的那首，别的曲目照常；`BrowsePages` 两处点歌入口都包上了 | `TrackWatcherPickWindowTest`（5 条，含「不守卫时会重做」的对照） | 单测 + 日志（278 次建队里 1 次：`15:39:44.907 已建立播放队列…「Rabbit Hole」` → `.909 检测到切歌「Rabbit Hole」` → `.911 已登记队列`，随后「已更新队列项」打断了刚开始的播放）；变异 M3 / M3b / M3c |
| 5 | **切歌处理途中用户又切走了**：取歌词 / 下载可能要几秒，做完之后的重绑落到「现在这首」上 —— 队列项被改写、`play()` 把新歌从头放 | `TrackStartPolicy.switchedAway`；`rebindCurrent` 重建之前确认宿主还停在这一首上（与 `CoverRefreshGate` 的「已切歌 → 取消」同一条口径） | `SwitchedAwayGuardTest`（4 条） | 单测 + 日志（132151 行里 1116 次重绑 / 补 play，1 次迟到：`17:12:53.811` 宿主已换到「あの夏が飽和する」，`17:12:54.601` 仍对「银河与星斗」补启动播放）；变异 M6 |
| 6 | ExploreApi 无取流键的条目仍进列表（probe10，原第 5 节） | `parseSongEntry` 认 `album_audio_id` / `mixsongid` 这些别名；两个取流键都没有就不收（与 `KugouApi.parseSong` 同口径） | probe10 翻转 | 单测；变异 M5 |
| 7 | TTML 不剔除 XML 1.0 非法字符：歌词里混进一个控制字符（或落单的代理项），整份 TTML 就不是合法 XML，AMLL 解析失败、**整首拒收**，重试 3 次后这首歌没有歌词（amll-interop §5.3 第一条，原文标「可不改」） | `TtmlCodec.escape` 按码点丢掉非法字符（`\t \n \r` 与合法的 emoji 代理对保留）；顺带在 KDoc 里写明 `[offset:]` 不参与计算 | `TtmlCodecTest`（+2，改前先红：`SAXParseException 无效的 XML 字符`） | 单测；变异 M7 |
| 8 | **边车起不来的时候补流永远续不上**：① 接管恢复的队列时边车没起来，`fillRestoredCurrent` 直接返回、**没有登记重试** —— 日志写「到点重试」，其实没有「到点」这一说，这首一直停在空占位；② 普通切歌把它当普通失败：3 次重试（5 秒一次）全落在边车 30 秒启动冷却里，一次都没真正取到流就「用尽，放弃」 | `StreamRetryPolicy` 加「等边车」语义（`onFailure(waitForSidecar)`）：不占用重试次数、不判用尽、边车可用（在跑或冷却已过）才到点；`fillRestoredCurrent` 边车没起来时登记重试；`registerStreamFailure` 认 `KugouApi.SIDECAR_DOWN_ERROR` | `StreamRetryPolicyTest`（+6）、`StreamRetryClassificationTest`（+1）、`TrackWatcherTakeoverTest`（+2） | 单测；变异 M8a / M8b / M9 – M12 |
| 9 | 接管先发布队列、后建地址登记与补全名单：别的线程会读到「队列有了、名单还没建好」的中间态（压测连跑时撞上：采样直接把恢复的曲目按「跳过」处理了） | `tryTakeover` 把可能停顿的读取与判定放前面，**一次性提交**，`queueMap` / `queueList` 放最后 | 由下面第 10 项的用例与压测覆盖 | 压测发现 |
| 10 | **监听停止后在途的那一轮还会继续**：`stop()` 只是让循环下一轮不再开始，正在跑的这一轮会把手上的事做完 —— 下载完照样去改宿主的音频源；读宿主队列停顿期间停了，还会在 `stop` 清空之后又登记半截队列 | 代际号传进 `pollOnce`：阻塞之后、动宿主之前先问 `roundAlive(gen)`，失效就到此为止；接管的提交前也查 | `TrackWatcherTakeoverTest`「读宿主队列的途中监听停了…」 | 单测；变异 M8c |

第 10 项里「阻塞之后不再动宿主」的另外三处检查（快速路径重绑、慢路径下载后重绑、补地址下载后重绑）没有单独的用例：要造「下载到一半停监听」得把 `AudioCache.ensureLocal` 换成桩，没做。

**测试自身的修改（不是产品缺陷，但全量第一次跑就是它们红的）：**

- `Audit20261115ProbeTest` P09、`BugProbeTest` probe10：断言翻转成「已修」的回归断言（写明原因与日期，用例没删）。
- `AmllRejectRetryTest` 第二条原来靠固定 sleep，负载一高就红：改成可翻转的接收器 + 等条件。
- `TrackWatcherTakeoverTest`：桩的形状写错（`(list, state)` 被写成别的）、一条断言写反、`PlaybackBridge.lastQueuedPath` 是进程级状态在用例间泄漏（setUp / tearDown 清掉）。
- 新增 `PiscesMediaItemTemplateAbiTest`：用 ASM 读宿主归档里 `PiscesMediaItem` 的字节码，确认 `toString` 的模板正是 `PiscesItemText` 解析的那六个字段、那个顺序。宿主被 Steam 自动更新改了模板时会红（找不到宿主归档则跳过；本机的 Gradle `test` 任务已经设好 `-Dspw.host.archive`，这次是真跑的）。
- 时序用例去竞争（压测抓到的，见第 8 节）：`TrackWatcherPickWindowTest` 用 `parkNextRound()` 把轮询停在下一轮开头；`WatcherTestSupport.stopIdle()` 停监听时等轮询线程真正退出。

## 3. 播放链路（大项）：重启接管宿主恢复的队列（b1 九-11）

### 3.1 原来的问题

切歌监听只在点开插件页点歌之后才启动，并且只认**本进程**登记过的队列。SPW 重启后宿主自己恢复了上次的队列，插件一无所知：空占位的歌切过去没声音；缓冲条、邻位淘汰豁免、预载都不工作。

### 3.2 现在的行为

`KugouLitePlugin.start()` 末尾调用 `TrackWatcher.start()`（`takeoverEnabled` 为 true 时）。监听读到「当前曲目是我们的、而本进程还没登记过任何队列」就调用 `tryTakeover`：

1. 读整条宿主队列，每项按 `PiscesMediaItem` 模板解析出 id / 标题 / 歌手 / 专辑 / 地址（`PiscesItemText`）。
2. 还原成 `Song`（`RestoredQueuePolicy`）：id 后缀是纯数字 → `albumAudioId`，否则 → `hash`（大小写原样）。**有一条认不出、或当前曲目不在队列里，整条不接管。**
3. 判定当前曲目的地址可不可用，然后**一次性提交**：登记队列，把每项原本的地址登记进 `PlaybackBridge.lastQueuedPath`（`registerRestoredPaths`），缺上报 id 的曲目进补全名单，当前曲目记为「已处理」。
4. 当前曲目：
   - **地址可用**（本地文件在）：只登记元信息，不动音源、不写文件。歌词只在边车已经在跑时才预取。
   - **没有可用地址**（空占位、http 直链、文件已不在）：取流 → 下载 → `rebindCurrent(startPlayback = false)`。**不起播**，除非宿主此刻在播。失败按 `StreamRetryPolicy` 重试（刚开机网络可能没连上），3 次后放弃；【二轮】边车没起来则一直等到边车可用（2.6 节第 8 项）。
5. 其余曲目不动；切到哪首按普通切歌流程处理。
6. 【二轮】hash 型的恢复曲目在播之后，后台补一次 mixsongid / 封面 / 时长（2.6 节第 3 项）。

### 3.3 为了让它成立，连带改的三处

直接照 3.2 做会带出三个新问题，都已修并有测试：

| 连带问题 | 修法 | 测试 |
| --- | --- | --- |
| **播放时收编旧缓存会毁掉恢复的队列**：`AudioCache.localFileOrNull` 找不到索引就按旧哈希文件名找，找到就改名成「曲名 - 歌手」。它假定「播到它的时候队列正在被重建」，接管后不成立 | 收编前查宿主队列引用名单（`adoptLegacyCache` 的 `protectedPaths`）；在名单里、或读不到队列 → 不改名，旧文件照常交出去 | `AudioCacheAdoptProtectedTest`；变异 R9 |
| **失效地址被当成有效**：宿主队列里记的本地文件已改名/淘汰时，旧逻辑只补 `play()`，整首静音 | `switchPathIsUsable`：本地路径文件不在就不算有效，按空占位重建 | `TrackStartRestoredTest`；变异 R10 |
| **缓冲条误报卡住**：恢复的队列只是停着等用户点播放，判定会当成卡住常驻显示 | `BufferIndicator.restoredIdle`：第一次开播前不显示（下载百分比照常） | `BufferIndicatorRestoredTest`；变异 R20 |

### 3.4 开关与回退

```kotlin
// host/TrackWatcher.kt
@Volatile internal var takeoverEnabled: Boolean = true
```

置为 `false` 后：插件启动不再起监听，也不接管 —— 回到旧行为。其余改动（可重启、文本解析、去重、交接、缓存改名保护、失效地址判定、点歌守卫、切走守卫、等边车重试）不受这个开关影响，它们各自独立成立。

### 3.5 没验证、接手必须上真机看的

**所有宿主交互都是按反汇编与既有代码推出来的，一次都没在真机上跑过。** 按风险从高到低：

1. **启动时会不会自己出声。** 预期不会：`setPlaybackAudioSource(…, playWhenReady=false)`，反汇编 `MusicVideoAudioSwitcher.finishSourceSwitch` 确认该参数为 false 时只会「在播则暂停」。判据：重启后（当前曲目是空占位的情况下）日志应是 `已为队列项重建音频源，等用户点播放「X」`，**不应**出现 `已重建音频源并播放`，也不应有 `延迟补 play`。
2. **补完地址后用户点播放能不能响。** 预期能：换源 + `prepare` 后宿主已加载好文件。
3. **当前曲目有地址时是否真的什么都没动。** 判据：`接管宿主恢复的队列：N 首，当前「X」地址可用，不重建`，之后每首只有一条 `同曲重复检测，跳过绑定`，没有 `已更新队列项` / `已重建音频源`。
4. **缓冲条**：恢复的队列暂停时不应常驻显示「等待」。
5. **按「下一首」切到恢复的其它曲目**：有缓存的直接播（日志 `命中本地缓存，跳过取流` → 只补 play）；是空占位的正常重建并播放。
6. **点歌**：从插件页点同一歌单的另一首，不应出现旧歌从头再响（不应有「点歌 X」后紧跟「检测到切歌：旧歌」）；也不应出现点选的那首被重做（`已建立播放队列` 与 `已登记队列` 之间不应夹着 `检测到切歌「点选的那首」`）。
7. **旧缓存改名**：日志可出现 `旧缓存被宿主队列引用，暂不改名`；恢复的队列里不应出现「文件不存在」。
8. **【二轮】恢复的曲目补全信息**（要登录且开了播放历史上报）：当前曲目是 hash 型的恢复曲目、播起来之后，日志应有 `已为恢复的曲目补全信息「X」（album_audio_id=…）`，随后是 `播放历史上报完成` / `播放历史上传完成`；**不应**再出现 `播放历史上报跳过（无有效 mixsongid…）`。搜不到时是 `恢复的曲目没能补全信息…没有搜到同一首`，之后照旧跳过。
9. **【二轮】快速连切**：切歌后一两秒内再切下一首（尤其是没缓存、要下载的那种），新歌不应被打断从头再来；日志可以出现 `重建前已切歌，放弃重建「上一首」`。
10. **【二轮】续拉队列**：歌单快播完自动续拉之后，已有本地文件的邻位不应再取流（`队列 path 补齐完成（本次 N 首…）` 的 N 应小于以前；紧接着的 `取流成功` 不应是邻位那几首）。
11. **【二轮】边车起不来的情况**（难造，不强求）：文案应是 `补流暂停（边车没起来，边车可用后自动重试）`，边车起来后是 `边车可用了，接着补流「X」`；**不应**出现 `补流重试用尽，放弃`。
12. **【二轮】插件停用**：正在下载 / 切歌的时候停用插件，日志可以出现 `监听已停止，不再绑定「X」`；停用之后不应再有 `已重建音频源` / `已更新队列项`。

相关日志行（TAG `watch` / `play` / `cache` / `buffer`）：`接管宿主恢复的队列…`、`为恢复的队列项取流`、`恢复的队列项已补上地址…（等用户点播放）`、`恢复的队列项还没补上地址，到点重试`、`不接管宿主队列：…`、`边车已由切歌监听启动`、`边车未能启动…`、`宿主队列还是空的（可能还没恢复），旧缓存改名 3 秒后再看`、`已为恢复的曲目补全信息`。

### 3.6 已知的行为变化与残余风险

- **边车会在用户没打开插件页时自动启动**：第一次为恢复的队列取流或取歌词时（`ensureSidecar`）。以前必须打开插件页才起。边车启动失败有 30 秒冷却。【二轮】给恢复的曲目补全信息（一次搜索）也会触发。
- **接管只认「本进程一次都没登记过队列」**。插件停用再启用会重新接管（`stop()` 清空登记）。
- **旧缓存后台扫描【二轮】改为「启动后 10 秒起，队列还是空的就 3 秒后再看，最多 10 次」**（换队列后排的那一轮不等）。残余：宿主要 40 秒以后才恢复队列的话，仍会先改名 → 恢复的当前曲目「文件已不在」→ 重新下载（仍不起播）。
- 【二轮】`fillQueuePathsAsync` 不再对已有本地文件的邻位重复取流。残余：邻位的本地文件在两次续拉之间被淘汰的话，不会在续拉时补回来，播到它时才按普通切歌补。
- 【二轮】hash 型的恢复曲目会补 mixsongid / 封面 / 时长。**代价**：补出来之前的采样不上报（一首歌丢一两秒时长）；搜不到同一首就照旧跳过；只认 hash 完全相同，翻唱 / 重录版不会被错认上来。每首每会话只搜一次。
- 【二轮】「边车没起来」的补流失败**不占用重试次数、不会放弃**：边车一直起不来的话，每 30 秒再试一次启动、一直试（每次三四行日志）。边车坏了的话整个插件本来也用不了。
- 【二轮】监听停止后在途的那一轮不再动宿主。副作用：停了马上又启动（插件停用再启用）时，停用前没做完的那一轮直接作废，由新一代循环从头处理。
- 没改的：`removeFromQueue` 在 `setQueueList` 之后还会 `prepare`（读代码觉得可疑，但没有证据说明它出过问题，没真机也验不了）。

## 4. 顺带发现、这一批没改的 → 【二轮】时序问题的系统排查

第一轮文档写的是「同类『宿主还没换过去、监听先处理了』的时序问题在别的路径上可能还有，没有系统排查」。第二轮把切歌监听里所有「读宿主 → 处理 → 写宿主」的路径过了一遍，一共三个空档，都修了：

| 空档 | 修法 | 在哪 |
| --- | --- | --- |
| 登记新队列之后、宿主换过去之前，旧曲目被当成切歌 | `PickHandover` | 2.5 节 |
| 建宿主队列之后、登记之前，点选的那首被当成切歌 | `duringPick` | 2.6 节第 4 项 |
| 切歌处理途中（取歌词 / 下载要几秒）用户又切走了，迟到的重绑落到新曲目上 | `switchedAway` | 2.6 节第 5 项 |

查过、确认没问题的：`CoverRefreshGate` / `CoverRefreshWaiter` 的「已切歌 → 取消」、`LyricsRegistry` 的过期投喂作废、`AmllBridge` 的身份门禁。

## 5. 没做的（交接文档里列了，但判断为不是缺陷或超出范围）

| 条目 | 为什么没做 |
| --- | --- |
| b1 九-7 广场自动加载「第二波」 | 功能决策 |
| b1 九-20 92 个旧命名文件、九-21 旧缩略图 | 数据迁移取舍，要用户决定删不删（b1 文档里上一任的建议是不要批量动） |
| b1 九-22 文件名里的 `／` 与 `、` | 命名规则取舍，改了会让已缓存文件名对不上 |
| b1 A-3 `mergedTick` 写法、A-7 / A-10 / A-11、B-5 / B-6 | 评审里的 Minor，纯重构或「真机后再定」，b1 文档列在「待用户决定」 |
| probe12（本地取关后服务端 `user_status` 仍为 1） | 裁决 R3 的既定行为 |
| CSCC 首个请求必读超时（线上日志里 448 次 `Read timed out`） | 在 `sidecar/rust` 里，约束是不动 sidecar、不重编 DLL |
| sidecar 仍会缓存没带 bypass 的非 GET 请求 | Kotlin 侧所有写请求都已绕过；改 Rust 需要重编 DLL |
| ID3v2.2 标签不内嵌封面 | 不动未知 / 老版本最安全，需要时可在 `Id3CoverWriter` 里加 v2.2 写入 |
| amll-interop §5.3 另两条（非末词元 `dur` 略超下一词元起点时不钳制） | 文档标「符合简报规则，不改」 |
| 缓冲条胶囊的样式与位置（b1 九-17）、`removeFromQueue` 在 `setQueueList` 之后的 `prepare` | 前者等你看过实物再定；后者读代码觉得可疑，但没有证据说明它出过问题，没真机也验不了（3.6 节末尾） |

~~probe10（无取流键的条目仍进列表）~~ —— 第二轮已修（2.6 节第 6 项）。

## 6. 验证状态

### 6.1 构建

| 范围 | 结果 |
| --- | --- |
| 第一轮停手时 | 测试编译不过（`TrackWatcherTakeoverTest.kt:84` 桩的形状写错）；全量没跑过 |
| 第一轮停手时的代码，修掉编译错误后第一次全量 | 189 个测试类 / 1455 项 / **4 失败**（都是用例自己的问题，见 2.6 节末尾；不是产品缺陷） |
| **最终** `./gradlew.bat test plugin`（第二轮收尾，源码不再改动之后） | **195 个测试类 / 1502 项 / 0 失败 / 0 错误 / 0 跳过，`BUILD SUCCESSFUL in 1m 34s`**。宿主归档锚点用例（`PiscesMediaItemTemplateAbiTest`）是真跑的，没走跳过分支。`spmod` 见第 1 节。 |

第二轮新增或改动的用例类（最终条数）：`TrackWatcherTakeoverTest` 17、`RestoredQueuePolicyTest` 24、`StreamRetryPolicyTest` 11、`StreamRetryClassificationTest` 7、`TtmlCodecTest` 25、`QueueFillNeedsTest` 5、`LegacySweepStartupTest` 10、`TrackWatcherPickWindowTest` 5、`SwitchedAwayGuardTest` 4、`PiscesItemTextTest` 11、`PiscesMediaItemTemplateAbiTest` 1、`BufferAlwaysOnGuardTest` 1；另有测试工具 `WatcherTestSupport`。

### 6.2 压测（时序用例连跑；临时压测文件跑完已删）

| 用例 | 遍数 | 结果 |
| --- | --- | --- |
| `TrackWatcherPickWindowTest` 5 条 | 各 25 遍 | 通过 |
| `TrackWatcherTakeoverTest` 17 条 | 各 12 遍 | 通过 |
| `AmllRejectRetryTest` 2 条 | 各 6 遍 | 通过 |

压测一开始抓到过两次真实的用例竞争（点歌窗口的一条、接管的一条，都是「测试线程改状态的时候轮询线程正好插进来」）和一次压测夹具自己的毛病，见第 8 节【二轮】5 – 8。

### 6.3 变异验证

做法：把某一处修复**单独**改回缺陷状态（一次只改一处），跑测试，确认有对应用例变红，再按字节还原。全绿说明用例真的守着这处修复。

**第二轮 17 处（定向集 47 个类；补强两条用例之后是 475 项，第一遍跑的时候是 473 项）：**

| 变异 | 改回去的是什么 | 抓到它的用例 |
| --- | --- | --- |
| M1 | 续拉补流：登记的本地文件还在也照旧补 | `QueueFillNeedsTest` |
| M2 | 启动扫描：队列是空的也不等 | `LegacySweepStartupTest`（2 条） |
| M3 | 点歌守卫：轮询不跳过点选的那首 | `TrackWatcherPickWindowTest` |
| M3b | 点歌守卫过宽：按住期间所有曲目都不碰 | `TrackWatcherPickWindowTest`「守卫只管点选的那首」 |
| M3c | 点歌守卫：退出时恢复原值（两个流程交错会留下旧值） | `TrackWatcherPickWindowTest`「两个点歌流程交错退出…」 |
| M4a | 补全不校验 hash 是否同一首 | `RestoredQueuePolicyTest` |
| M4b | 不等补全直接喂上报 | `TrackWatcherTakeoverTest`（3 条） |
| M5 | ExploreApi 无取流键的条目照收 | `BugProbeTest` probe10 |
| M6 | 切走判定永远为否 | `SwitchedAwayGuardTest`（2 条） |
| M7 | TTML 不剔除 XML 非法字符 | `TtmlCodecTest`（2 条） |
| M8a | 边车没起来时不登记重试 | `TrackWatcherTakeoverTest` |
| M8b | 边车没起来的失败不认成「等边车」 | `TrackWatcherTakeoverTest` |
| M8c | 监听停了之后在途的一轮照样提交 | 第一遍**漏网**（用例是空过的，已补强）→ `TrackWatcherTakeoverTest`「读宿主队列的途中监听停了…」 |
| M9 | 等边车的失败照样占用重试次数 | `StreamRetryPolicyTest`（2 条） |
| M10 | 等边车的失败不看边车可不可用 | `StreamRetryPolicyTest` |
| M11 | 等边车的失败也会被判用尽 | 第一遍**漏网**（没有用例覆盖这个序列，已新增）→ `StreamRetryPolicyTest`「等边车期间就算重试次数记满了，也不判用尽」 |
| M12 | 认不出「边车没起来」的文案 | `StreamRetryClassificationTest`、`TrackWatcherTakeoverTest` |

**第一轮 27 处（每处跑全量）——全部被抓到**（括号里是变红的用例条数）：

| 变异 | 改回去的是什么 | 抓到它的用例 |
| --- | --- | --- |
| R1 | JsonLite：顶层值之后的尾随内容照收 | `JsonStrictParseTest`、`BugProbeTest` probe04（2） |
| R2 | JsonLite：整数不按 Long 存 | `JsonStrictParseTest`（3）、probe05（共 4） |
| R3 | JsonLite：整数值的 Double 吐科学计数法 | `JsonStrictParseTest`（2）、`FmSongIdTest`（共 3） |
| R4 | 自建歌单 `timelen` 当成秒 | `BugProbeTest` probe02 |
| R5 | 关注歌手不带 bypass | `KugouApiWriteCacheBypassTest`「关注与取关绕过缓存」 |
| R6 | 播放历史首页不绕缓存 | `KugouApiWriteCacheBypassTest` |
| R7 | 原生库原子写：替换失败先删目标 | `NativeLibAtomicWriteTest`（2） |
| R8 | 关注记录原子写：替换失败先删目标 | `FollowStoreTest`「落盘失败时原文件保持不动」 |
| R9 | 收编旧缓存不看宿主队列引用名单 | `AudioCacheAdoptProtectedTest` |
| R10 | 失效地址被当成有效 | `TrackStartRestoredTest` |
| R11 | 监听循环不核对代际 | `TrackWatcherRestartTest` |
| R12 | 队列项文本按下一个单引号取值 | `PiscesItemTextTest`（2） |
| R13a | TTML：没有词的行照旧产出空段落 | `TtmlCodecTest`（2） |
| R13b | TTML：整份只有空行时不返回 null | `TtmlCodecTest` |
| R14 | 封面等待上限改回 2500 | `CoverRefreshGateTest` |
| R15 | 缓冲条常驻调试开关带着上线 | 【二轮新增】`BufferAlwaysOnGuardTest`；另有 `BufferIndicatorRestoredTest` 3 条跟着红 |
| R16 | POST 写请求不带 bypass | `KugouApiWriteCacheBypassTest` |
| R17 | 写完不标脏（读到旧数据） | `KugouApiWriteCacheBypassTest`（4） |
| R18 | 歌单接口失败显示成空 | `KugouApiWriteCacheBypassTest`（2） |
| R19 | 风控被当成登录失效 | `KugouApiWriteCacheBypassTest`（4）、`LoginRefreshParseTest`（共 5） |
| R20 | 恢复的队列项停着被当成卡住 | `BufferIndicatorRestoredTest` |
| R21 | 移除曲目重建队列：当前曲目不保留在用地址 | `PlaybackBridgeQueueRebuildTest`（3） |
| R22 | 点歌交接不按住旧曲目 | `PickHandoverTest`（3）、`TrackWatcherTakeoverTest`（共 4） |
| R23 | 测试日志写进线上插件日志 | `DiagLogDirTest`（2） |
| R24 | ID3v2.4 标签不内嵌封面 | `Id3CoverWriterV24Test`（8） |
| R25 | ID3v2.4 帧长不按 syncsafe 写 | `Id3CoverWriterV24Test`（6） |
| R26 | 搜索旧关键词的翻页失败落到新关键词上 | `SearchPagingTest`（2） |

R15 说明：第二轮之前没有专门的用例盯着 `ALWAYS_ON`（靠 `BufferIndicatorRestoredTest` 间接守着），所以补了 `BufferAlwaysOnGuardTest`。

### 6.4 没做的验证

- **真机**：3.5 节 12 条，一条都没跑。装机要关 SPW，得你点头。
- 变异只覆盖了「改回去会有人管」这一点；第一轮里 `verifyGone`、广场的 `listToken`、歌手分隔符 `&`、`StorageMover` 的「单个文件失败不中断」、日志去重这几处没有设计变异（用例是有的）。
- 2.6 节第 10 项的三处「阻塞后不再动宿主」的检查没有单独用例。

## 7. 提交

- 没提交。R12：不自动 push；R14：Conventional Commits、中文。显式 `git add <文件>`，不要 `-A`。
- 建议至少拆成：① 解析与标签 ② 文件原子写 ③ 网络缓存与风控 ④ 界面 ⑤ 播放链路小项 ⑥ 重启接管（含三处连带修改）⑦ TTML ⑧【二轮】播放链路补丁（点歌守卫、切走守卫、续拉补流、启动扫描、恢复曲目补全、等边车重试、在途一轮作废）⑨【二轮】测试基建（`WatcherTestSupport`、宿主模板锚点用例、用例翻转与去竞争）。
- ⑥ ⑧ 的提交说明里务必写「未经真机验证」。

## 8. 踩过的坑（接着干之前看一眼）

- Git Bash 里的 `grep` 是 **ugrep**，正则语法不同；用 `grep -a -n -F -e '…'`。读 Gradle 日志一律 `grep -a`。带反斜杠的 Windows 路径别丢给 `for f in $(grep -l …)`（会按反斜杠拆词），用 Python。
- Bash 命令里的 `cd` 会**永久改变会话的工作目录**；用绝对路径或 `git -C`。
- Edit / Write 工具必须先 Read 同一个文件；不要把同一文件的 Edit 和 Read 放在同一批并行调用里。
- Kotlin 源码里**不能写 `\uXXXX` 转义**（kapt 失败），用 `Char(0x…)`；测试里的非法字符也是这么拼（`Char(0x00)`、落单的 `Char(0xD83D)`）。
- Bash heredoc 会改写反斜杠。
- `.dsh-import-tmp/bugfix/`、`.dsh-import-tmp/bugfix2/`（外层目录，不在仓库里）有辅助脚本（见第 1 节）。是临时目录，可能被清。
- 翻转「缺陷锁定」用例的规矩：改断言、写明原因与日期，**不删用例**。这一批翻转了 probe02 / 04 / 05 / 06 / 07 / 10 / 11 / 13、P09 和 `CoverRefreshGateTest` 的超时常量。
- 日志里不能出现 token；`KugouApi.redactForLog` 负责脱敏。
- 【二轮】
  1. **后台跑着 Gradle 的时候不要改源码**（编译到一半读到半截文件，报一些莫名其妙的错）。要并行只能写仓库外的文件。
  2. **Kotlin 里 `Thread { … }.apply { isDaemon = true }.start()` 返回的是 `Unit`**，后面不能 `join`：把 `start()` 单独写一行。犯了两次。
  3. **Gradle 带 `--tests` 的过滤运行会清掉 `build/test-results` 里其它全部 XML**：跑完立刻把结果目录拷走，否则下一次编译失败时读到的是上一次的旧结果（看着像「又失败了」）。
  4. **压测夹具别用 `declaredMethods` 反射枚举用例方法**：带中文的方法名一枚都没匹配到（原因没查），夹具空跑还显示通过。压测里直接写调用。
  5. **压测夹具里每个用例都要各自走一遍 setUp / tearDown**：三个用例共用一轮 setUp，第二个用例读到的是第一个用例留下的队列，必红 —— 而且红得很像产品缺陷。
  6. **时序用例的三种假红**：
     - 固定 `sleep`：负载一高就不够。换成「可翻转的接收器 + 等条件」（`AmllRejectRetryTest`）。
     - 「先切宿主、再按守卫」之间被轮询插了一脚：用 `parkNextRound()` 让轮询线程停在下一轮开头，改完再放行（`TrackWatcherPickWindowTest`）。
     - 用例结束只 `stop()` 不等线程退出：在途的那一轮会调到**下一个用例**的桩（`restoredFillForTest` 这些是 object 上的全局变量）。用 `WatcherTestSupport.stopIdle()`，等 `endedLoopGenerationsForTest` 追上。
  7. **别拿中间态当等待条件**：`snapshot().size == 2` 以前在接管的半截就成立（队列先发布、名单后建）。要么把发布放到最后（已改），要么等最终状态。
  8. **`TrackWatcher.stop()` 会 `shutdownNow()`，在途那一轮里阻塞着的调用会被 interrupt**：想测「停了之后在途一轮做了什么」，桩要把 `InterruptedException` 吞掉接着跑，否则那一轮在更早的地方就退出了，用例空过（变异 M8c 第一遍就是这样漏的）。
  9. **变异脚本的备份要在最后一次改源码之后重取**：改过源码以后 `restore` 会用旧备份把新改动冲掉。`mutate.py rebackup` 先核对全部修复点都在、再丢旧备份。
  10. **「变异片段没出现」不能当作「已还原」的判据**：有的变异片段本来就是原文的一部分。只看原文片段是否恰好出现一次。
  11. **变异会漏网，漏网的两种情况都要处理**：用例空过（补强）或确实没有用例（新增）。`ALWAYS_ON` 是设计变异时发现没有专门用例盯着的。
  12. **前台单条命令上限 10 分钟**：等长任务用 `until grep -q 标记 日志; do sleep 5; done`，超了会被挪到后台并另行通知，别当成失败。
  13. `HostTargets.classBytesOf` 要**点分**类名（`com.xuncorp.pisces.PiscesMediaItem`），不是斜杠名。
  14. 用 ASM 读 Kotlin 字符串模板：`makeConcatWithConstants` 的第一个引导参数是模板，占位符是 `Char(0x01)`。
  15. 这个 Git Bash 里 `javap` / `grep` 直接吐中文会乱码：外面套一层 Python，把 `stdout` 设成 UTF-8。

---

# 【补写】第三轮、第四轮与 12-16 收尾（状态截至 2026-12-16 22:10）

> 上面第 1–9 节保留 12-12 第二轮结束时的原文。12-13 又干了两轮（第三轮、第四轮），但没有写回本文；第四轮的界面域 U/U2 当时还没并入。12-16 的会话把它们接完并补写本段。**本文没有修改上面任何一句。**

## 10. 一句话状态（2026-12-16）

- 真实仓库 `Kugou_Lite_SPW/`（分支 `main`，HEAD `a9fc773`，**未提交**）：工作区 60 个已跟踪文件被修改 + 83 个未跟踪文件（新源码、新测试、本文），包含第二轮、第三轮、第四轮（六域 + U/U2）的全部改动。
- 最终全量 `./gradlew.bat test plugin --console=plain`：**239 个测试类 / 1819 项 / 0 失败 / 0 错误 / 0 跳过，BUILD SUCCESSFUL in 3m 35s**（2026-12-16；日志 `.dsh-import-tmp/bugfix4/logs/r5-full2.log`，JUnit XML 实算）。
- 产物 `build/libs/plugin-cn.spw.kugou.lite-0.3.0.spmod`：**5,187,354 字节**，sha256 `5258c7b5a58a616927a9339304d2f6d42cb9d93c57f023005a093ef91ff84def`，mtime 2026-12-16 22:06；zip 内 489 个条目 / 461 个类，无测试类；build-info：`commit=a9fc7738 branch=main state=dirty builtAt=2026-12-16 22:05 version=0.3.0`。
- **三轮修复都没有真机验证。12-16 没有提交、没有 push、没有关 SPW、没有装机。**
- 第四轮集中变异 53 处：**53 KILLED / 0 SURVIVED / 0 NO_RESULTS**（含 12-16 补的两个存活点 P2c、P2h）；第二轮 17 处、第一轮 27 处见前文。

## 11. 12-13 第三轮（前一会话完成，12-16 回迁核对）

来源：`.dsh-import-tmp/bugfix4/round3-transcript.txt`（压缩转录）与代码。该轮没有单独报告，转录在第 234 条后中断（当时刚发现宿主的 `addToPlayNext`，第四轮 P1 接手实现了它）。

| 项 | 修法 | 主要测试 |
| --- | --- | --- |
| X2 播到一半追加歌曲触发整条重建、当前歌从头再来 | `QueueSyncPolicy`（已播 ≥ 3 秒且宿主有下一首 → 先登记等下次切歌；否则立即）；`QueueResumePolicy` + `HostQueueOps` + `QueueRebuildResume` 在重建后 seek / 补 play 并复查；`PlaybackBridge.appendToQueue / rebuildQueueNow / applyPendingQueueSync` | `PlaybackBridgeHostQueueTest`、`QueueSyncPolicyTest`、`QueueResumePolicyTest`、`QueueRebuildResumeTest` |
| F1 `removeFromQueue` 重建队列会让正在播的歌暂停/从头再来 | 先走宿主 `removeMediaItems` 增量删除（不动当前曲目）；失败才回退整条重建并恢复现场，**任何路径都不调 `prepare()`** | `PlaybackBridgeHostQueueTest` |
| F3 补地址线程的结果落到已更换的新队列上 | `QueueEpoch` 令牌：补齐线程每次要动宿主之前核对；队列换了就丢弃旧队列的补齐结果、停止剔除 | `PlaybackBridgeHostQueueTest`、`QueueEpochTest`、`QueueFillEntryTest` |
| N1 队列两份容器更新不同步；采样把上一首的位置算到新曲目上 | `queueLock` + 原子替换的 `RegisteredQueue`；采样信任规则（切歌后第一轮不采信，`trustedPositionMs` 单独存） | `QueueEpochTest`、`TrackWatcherSampledPositionTest` |
| N2 恢复曲目的补全任务重入 / 重复上报 | `enrichInFlight` 在途标记；补出来之前喂上报会先跳过 | `RestoredQueuePolicyTest`、`TrackWatcherTakeoverTest` |
| N3 恢复队列边车没起来时歌词永远不补 | `lyricsTried` 只在真的取过之后记；边车没起来且在暂停时不强起边车；`ensureLyricsEventually` | `TrackWatcherRestoredLyricsTest` |
| N4 删除歌单后的本地剔除名单被下一次重拉一律清空 | `locallyRemovedAfterReload`（U 域第四轮又加了 `awaitingVerify`，见第 12 节） | `PlaylistLocalRemovalTest`、`PlaylistLocalRemovalFlowTest` |
| N5 队列补齐「没有留下失败文案的」也被当不可播剔除 | `QueueFillEntry` 只剔 `Dead`；`Kept` / `Filled` 不动队列 | `QueueFillEntryTest` |
| 日志：未知曲目每 700ms 一条 | 同一首只记一次，`unknownLogCountForTest` | `TrackWatcherUnknownTrackLogTest` |

- 第三轮当时的结果：定向集 40 类 / 367 项全绿；全量 `r3-full1` 207 类 / 1591 项 / 0 失败（之后还有少量小增补）；压测把监听线程相关的 8 个类 36 条用例同进程连跑 8 遍全绿。
- 第三轮变异清单 66 个；12-16 复核时只有 F1d 的「补 prepare」片段被第二轮等价写法替换后仍存活（见 P1 补遗），其余在第四轮用 `mut4.json` 的等价片段重跑。

## 12. 12-13 第四轮：六域并行 + 主线补遗 + 界面 U/U2

第四轮在隔离副本 `bugfix4/work/{P1,L,P2,N,H,C,U}` 里并行修，由主线合入 `work/all`。各域详细报告在 `.dsh-import-tmp/bugfix4/reports/`（临时目录；下表是摘要）。**全部只有单测 / 定向测试，没有真机。**

| 域 | 改了什么 | 测试 / 验证 |
| --- | --- | --- |
| P1 桥接与队列 | ① **原生追加**：`PlaybackBridge.nativeAppendEnabled`（默认 true）优先用宿主 `PlaybackController.addToPlayNext(AtQueueEnd, …)`，不重建、不 seek、不 `play()`、不换队列代际；按方法名 + 参数形状 + 枚举常量名解析（`HostQueueOps.resolveAddToPlayNext`，不写死混淆类名）。先挑掉宿主已有的 / 当前曲 / 同批重复；按 `[0,150,300,600]ms` 读回核对；确认生效清掉登记的追加，没核对到按 `QueueSyncPolicy` 回退（现在重建 / 等下次切歌）。宿主没有入口、模式不对、读不到队列、抛异常、开关关着 → 走旧路径。② 补遗：`applyPendingQueueSync` 清登记 + 读快照 + 领令牌同锁，`rebuildQueueNow` 持队列锁核对代际后再动宿主，补地址线程继承调用方令牌；测试缝 `resolveControllerForTest`、`beforeRebuildForTest`、`scheduleForTest`。 | `QueueNativeAppendTest` 13、`PlaybackBridgeNativeAppendTest` 20、`PlaybackBridgeHostQueueTest`（新增 2 条：动宿主前停用 / 重建后立刻停用）；P1 定向 17 类 / 160 项绿 |
| L 歌词 / TTML / AMLL | L1 `KrcLyrics.isLyricText`：至少一行带时间戳才算歌词（KRC `[毫秒,毫秒]` 或 LRC/增强 LRC 时间戳）；`LyricsRegistry.put` 对提示文本 / 报错体不登记、不投桥，按无歌词让宿主查询立即返回；已有真歌词不被顶掉。`KugouLyricsExtension` 未命中日志区分「已判定无歌词」。L2 `AmllBridge` 转换结果跟版本走（同一原文只转一次，转不出也记），加只包转换的锁。L3 `AmllStaleFeedCleanupTest` 两条改成确定性前提 + `reconcileOnceForTest`。 | `KrcLyricsIsLyricTextTest` 8、`LyricsRegistryNonLyricTest` 7、`AmllBridgeConvertOnceTest` 4；L 相关类全绿 |
| P2 切歌监听 / 预载 | ① `TrackWatcher.stop()` → `PreloadScheduler.cancel()`，排队/在途预载作废（每首之前、下载之后都看代际）。② 轮询轮次带代际：`roundAlive(gen)` / 锁内「判存活 + 写已处理」；阻塞后不再动宿主。③ 接管提交前 `queueEpoch.renew()`；提交与 `stop` 原子。④ 上报未确认日志只给这一拍真的发了上报的曲目（`ListenUnconfirmedLogTest`）。⑤ 12-16 补：`TrackWatcherDeadRoundTest` 新增「同步追加期间停用」用例（P2c）、`PreloadSchedulerStopTest` 新增「最后一首下完就停用不做配额维护」用例（P2h）+ `quotaMaintenanceForTest` 测试缝。 | `PreloadSchedulerStopTest` 3、`TrackWatcherDeadRoundTest` 4、`ListenUnconfirmedLogTest` 等；见第 13 节 |
| N 网络 / 配置 | ① `streamUrl(song, quality)`、`streamUrl(hash, quality)` 第一轮登录失效/风控后直接 return，不再打「收藏页解锁」第二轮。② 幂等读的 5xx 重发收窄为只重发边车 transport_error（HTTP 502 + `{"status":0,"msg":…}` 且无 error_code/errcode），`isTransportErrorBody`；上游确定错误不再重发。③ `WelfareApi.submitVerifyCode` 非 2xx 直接 false。④ 补遗：`YouthResp.hasErrorCode`，`claimDayVipFull` / `upgradeDayVipFull` 判成功改为 `status==1 || (hasErrorCode && errorCode==0)`（缺失字段不再当 0）。 | `NTokenRefreshTest`、`NServerErrorRetryTest`、`WelfareErrorCodePresenceTest` 5、`WelfareSignInTest`（+3）、`NUserPlaylistsCacheTest` 等；N3 绿灯 5 类 / 77 项 |
| H 宿主集成 / 诊断 | H1 `InstallGuard` 加安装号 ticket：`uninstall` 先作废在途号再清场，迟到的安装线程不执行，安装动作里回滚过的也不再当已安装。H2 `Diag.write` 出口统一脱敏（JSON 字段 / 键值对 / Authorization 头；键名口径与 `KugouApi.redactForLog` 对齐并补 5 类），正则用 `patternOrNull` 编译失败不拖垮日志出口。H3 **撤回**：原以为「宿主暂停着切歌误报等待」是缺陷，复查调用链后确认插件切歌总会补起播，按暂停豁免会藏真卡住，实现已还原，只留防误修守卫。 | `InstallGuardStaleInstallTest` 3、`DiagRedactTest` 9（端到端写日志文件再读回）、`BufferIndicatorPausedSwitchGuardTest` 1；H 全部变异 KILLED |
| C 缓存 / 标签 | ① 启动旧缓存扫描：本进程从没登记过队列 → 空看最多 30 次（前 10 次 3 秒、后 20 次 30 秒，最长约 630 秒），登记过或未知 → 原 10 次；换队列后排的扫描照旧不等。② 下载失败日志只记状态码 + 主机名（`urlHostForLog`），不再打带签名地址前 60 字符。③ 补遗：**mp3 标签写入改原子** —— `Id3CoverWriter` 只读原文件后关闭句柄 → 写同目录 `*.id3tmp` → `replaceByMove` 整体替换；失败原文件一字不动、临时文件清掉、替换失败不删目标；`AudioCache.sweepDownloadResidue` 启动回收 `*.id3tmp`。 | `LegacySweepIdleWaitTest` 9、`AudioCacheLogLeakTest` 3、`Id3CoverWriterAtomicWriteTest` 7、`DownloadResidueSweepTest` +1；C 补遗 29 类 / 224 项绿 |
| U 界面（第一棒） | ① 连续删除 / 重试时还在回读确认的歌单被提前解除剔除：`locallyRemovedAfterReload` 增加 `awaitingVerify`，只解除确认已结束的；`BrowsePages` 用并发集合记录。② 详情页续拉某页失败不再当「到底」：`detailPageAfterFailedMore`，页码不动、hasMore 保持真、按钮「第 N 页加载失败，点击重试」（含榜单分支）。③ 歌手页首屏接口失败不再显示「暂无歌曲」：`artistSectionState` 把 `failed=true` 的成功态还原为 `Async.Failure`。④ 签到日历页 `LaunchedEffect` 内阻塞 HTTP 改为 `ApiExec.run`（纯接线，无单测）。 | `PlaylistLocalRemovalFlowTest` 6、`DetailMorePagingTest` 3、`ArtistSectionStateTest` 3；U `U-green-final` 37 类 / 355 项绿；修复 4 仅编译 + 读代码 |
| U2 界面（第二棒，16:04–16:16） | A 歌手页续拉失败：页码不动、`hasMore` 保持真，`artistMoreFailedHint` 提示「点击重试」并真的可点（复用 `detailPageAfterFailedMore`）。B `ExploreApi.AlbumPage.failed`，`artistAlbums` 无响应记日志并置 failed；`ArtistPage` 专辑首屏接 `artistSectionState`。C `DiscoverApi.dailyRecommend/newSongs/newAlbums` 改回 `SectionResult<T>(items, failed, error, needsLogin)`；`discoverSectionList`：失败且非未登录 → 抛错进 Failure 显示「加载失败 + 点击重试」，未登录仍走原登录引导；`DiscoverPage` / `DetailPage` 接线。D 首屏失败重试接线只做了一部分（`DetailPage` / `DiscoverPage` / `BrowsePages` 有 onRetry；`AlbumPage`、`ArtistPage` 首屏失败仍无重试入口）。 | `DiscoverApiTest` 14、`ExploreApiTest` 19、`ArtistPagingFooterTest` 3、`DiscoverSectionResultTest` 4；`U-U2-red1` 7 红 → `U-U2-green1` 4 类 / 40 项绿。并入真实仓库后由最终全量 239 类 / 1819 项覆盖。**U2 的 `reports/U2.md` 不存在（会话中断在写报告前），此表由 `work/U` 的代码、测试和 `tmp/r4/briefs/U2-brief.md` 还原。** |

## 13. 12-16 收尾：做了什么、怎么验证的

1. **核对真实状态**：真实仓库的源码时间戳止于 12-13 11:19（第三轮），第四轮根本没回迁；第四轮六域只合在 `bugfix4/work/all`，U/U2 只在 `work/U` 且 `integrated-all.json` 里没有 U。
2. **变异汇总与补强**：在 `work/all` 用 `MUT4_WORK=all python -I mutsummary4.py` 得 51 KILLED / 2 SURVIVED / 0 NO_RESULTS（原 `runfinal.sh` 把工作副本名 `all` 误当 id 前缀过滤，所以当时日志里显示 killed=0，是汇总参数问题不是结果丢失）。两个存活点都是「阻塞之后核对代际」的守卫没有被用例逼到那个时序：
   - **P2c**（`TrackWatcher.kt` `applyPendingQueueSync(currentId)` 之后的 `if (!roundAlive(gen)) … return`）：`TrackWatcherDeadRoundTest` 新增用例「同步登记的追加做完就停用监听：不再触发预载，也不再往下处理」——用 `pendingSyncApplierForTest` 把这一轮卡住，测试线程 `TrackWatcher.stop()` 后再放行，`PreloadScheduler.queueForTest` + `workerForTest` 观察旧一轮有没有再触发预载。
   - **P2h**（`PreloadScheduler.kt` 批末配额维护之前的 `if (generation.get() != gen) return`）：新增 `internal var quotaMaintenanceForTest: (() -> Unit)?`（`resetForTest()` 清空）；`PreloadSchedulerStopTest` 新增用例「最后一首下完就停用监听：批末的配额维护也不做」——队列两首，预载窗口里只有 h2 要下；唯一一首下完回填时 `WatcherTestSupport.stopIdle()`（`TrackWatcher.stop()` → `PreloadScheduler.cancel()`），循环自然结束，看配额维护替身调用次数为 0。
   - 补强后定向 `TrackWatcherDeadRoundTest` + `PreloadSchedulerStopTest`：**2 类 / 7 项 / 0 失败**（`all-green-p2fix`）；重跑 P2c、P2h（`tmp/r4/runfinal.sh p2fixmut ALL P2c P2h`，先刷新 `all-backup` 14 个文件再跑）两者均 KILLED；全量汇总 **53 KILLED / 0 SURVIVED / 0 NO_RESULTS**；`mutate4.py check` 14 个文件 0 问题。
3. **回迁**：`work/all`（六域）→ 真实仓库 29 个修改 + 28 个新增；`work/U`（U + U2）→ 真实仓库 19 个文件（主代码 8 修改 + 4 新增，测试 2 修改 + 5 新增，与六域无重叠、无冲突）；最终真实仓库 `src` 384 个文件与 `work/all`（含补入的 U）逐个 SHA-256 一致。改的三份文件（`PreloadScheduler.kt`、`TrackWatcherDeadRoundTest.kt`、`PreloadSchedulerStopTest.kt`）为 LF。
4. **两次全量**：仅六域时 `r5-full1` 234 类 / 1792 项 / 0 失败；补入 U/U2 后 **`r5-full2` 239 类 / 1819 项 / 0 失败 / 0 错误 / 0 跳过，BUILD SUCCESSFUL in 3m 35s**（`GRADLE_EXIT=0`）。最终产物见第 10 节。
5. **交接文档**：本段补写到 `Kugou_Lite_SPW/HANDOFF-bugfix-2026-12-12.md`；第二轮原稿备份在 `.dsh-import-tmp/bugfix4/HANDOFF-round2-original-2026-12-16.md`。
6. **没有做的**：commit、push、真机关闭/重启 SPW、装机。

## 14. 未修 / 待用户决定 / 残余风险（三轮新增，按域）

- **P1 / 队列**：① 原生追加默认开着——收益是追加不再把当前歌从头重载、FM 续流不再双起播；代价是宿主每自动追加一次会在自己界面弹一条「已添加到队尾」提示，没有不弹的公开入口。嫌吵可把 `PlaybackBridge.nativeAppendEnabled` 置 false 回退老路径（登记到下次切歌 / 立即重建）。② 「seek 生效了但宿主没起播」现在不补 play（分不清是否用户按的暂停）；重建后 600ms 内用户按暂停会不会被顶掉，是取舍，未改。③ 旧宿主没有 `removeMediaItems` 走回退重建且被剔里含当前曲目 → 从队首起播而非下一首。④ `removeFromQueue` 先扣本地登记再动宿主，增量与回退重建都失败时登记与宿主队列不一致（被剔曲本不可播，影响小）。⑤ 调用方「登记队列 → 调 appendToQueue」几毫秒窗口仍在（彻底修要改签名）。⑥ `rebuildQueueNow` 持队列锁调宿主反射方法，真机未验；补齐线程 `MIN_PRIORITY` 在 Windows 高负载下被饿死（第四轮几次假红来源）。
- **P2 / 监听与预载**：报告中列出但没修的确定时序（都没写用例）：(a) `enrichInFlight.remove` 不分代际，停用后马上启用且重新接管同一首时旧补全任务可能摘掉新会话的在途标记 → 该会话可能漏报；(b) `LyricsRegistry.putMeta/markCurrent/ensureLyricsEventually` 在代际门禁之前，停用后在途轮次仍会写歌词登记表；(c) `PlayHistoryUploader.reset()` 与 `onSample` 无同步；(d) 「未确认成功」日志里的 id 用的是当前曲目，未必是失败那一段；(e) `TrackWatcher.kt` 末尾没有换行（原样）；(f) 采样信任规则用 `lastPolledId`，在「切到本地曲目 / 读不到当前曲目」早退后切回同一首酷狗歌，第一轮会被误当非第一眼，≤700ms 的旧进度可能被采信。
- **L / 歌词**：提示文本仍会被 `lyricByHash` / `AudioCache` 写进 `.lrc` 与内嵌标签，注册表只是不交给宿主；宿主对无时间戳文本的最终显示方式未查证；`AmllBridge.clear()` 无调用方（死代码）。
- **N / 网络**：`lastNeedsLogin` / `lastRiskControl` 是「最近一次调用」全局态，前一次留下失效标记会跳过下一次的收藏页解锁轮；退避清零的用例锁不住；22 秒读超时、重试节拍、预热请求、5xx 重发范围仍待拍板；CSCC 首个请求读超时在 Rust 边车，未动（不动 sidecar 的约束仍在）。
- **H / 诊断**：`installAsync` 接线没有单测（依赖宿主 WorkshopApi）；停用与紧随重新启用撞上进行中安装时 monitor 唤醒顺序无保证；五个执行器（TrackWatcher.reportExecutor、PlaybackBridge.delayedPlayExecutor、PreloadScheduler.executor、LyricsRegistry.deferred、BufferIndicator.timer）从不关闭；`patternOrNull` 与出口占位兜底无单测。
- **C / 缓存**：`CoverLoader.load` 后到等待者可能永远等不到回调（窗口几条指令）；后台扫描保护名单只读一次；两个长度基准都没有的 chunked 下载仍可能把截断文件当完整；FLAC 每次写标签整文件进内存两遍、`skip` 不循环、多值 Vorbis Comment 丢字段（仅记录）；本进程从未登记队列时旧缓存改名最长推迟到约 **630 秒**（10×3 秒 + 20×30 秒，产品取舍待确认）；没有长度基准 / ID3v2.2 等原清单其余项未动。
- **U / U2 界面**：① 首屏失败无重试入口的问题只修了一部分（AlbumPage / ArtistPage 等首屏仍是仅文案；歌手页续拉 U2 已修）。② 删除歌单后的本地剔除名单仍是页面级 `remember`，确认期（约 10 秒）内退出再进可能闪回——要不要做成进程级待决定。③ 发现页 / 歌手专辑等其余失败语义、WelfareVerify / LoginPoll / 播放条等没逐页走查。④ `BrowsePages` 删除回包（线程池）与 `LaunchedEffect`（主线程）对 `locallyRemoved` 的读改写有微秒级理论竞态；`WelfarePage` 的修复 4 与 U2 的部分 Compose 接线只靠读代码确认。⑤ U2 没有报告文件，`reports/U.md` 只到第一棒。
- **全局**：三轮改动全部只经过单测（含变异）与全量测试，**宿主是真机字节码反推、没有一项上过真机**。

## 15. 接手建议

1. **先问用户能否关 SPW 上真机验证**（R10 / 本任务约束：关 SPW 须明确同意）。最高优先级：① 原生追加（播到一半 / 刚起播 / FM 续流 / 详情页翻页时当前歌不应从头响，宿主队列顺序正确、没有重复项；日志关注 `原生追加…`、`已解析播放控制器：… addToPlayNext=true/false`；若看到「原生追加没生效…」或界面弹「已添加到队尾」太烦，可关 `PlaybackBridge.nativeAppendEnabled` 回退）。② 第三条重启接管 12 条（§3.5）。③ U/U2 界面：发现页三区块断网重试、歌手页首屏失败 / 续拉失败点击重试、详情页翻页失败重试、连续删除歌单不闪回、mp3 原子写标签。
2. **提交拆分**（仍不自动 push，R12 / R14，显式 `git add <文件>`，不要 `-A`）：第 7 节的 ①–⑨ 之外，第三轮、第四轮（六域 + U/U2）各自成提交；⑥⑧ 以及第三 / 四轮改动说明里写明「未经真机验证」。提交后问用户是否推 `origin/main`。
3. **临时目录**：`.dsh-import-tmp/bugfix4/`（`work/all`、`work/U`、`reports/`、`mut4-results/`、`logs/r5-full*.log`、`tmp/r5_summary.py`、`HANDOFF-round2-original-2026-12-16.md`）不在仓库里，可能被清；需要长期保留的证据先拷走。

---

## 16. 真机验证记录（2026-12-16 22:22–22:45，Computer Use 操控 SPW）

用户授权：关闭 SPW、安装新包并用 Computer Use 调试；提交推迟到真机验证之后。**本次真机只验证，没有改代码。** 结束时 SPW 保持运行（pid 16984/28184），全屏播放页停在「黄土谣」。

### 16.1 安装与启动

- 旧安装备份：`.dsh-import-tmp/bugfix4/r6-backup/`（旧 `plugin-cn.spw.kugou.lite-0.3.0` 目录 444 个文件 / 约 15.5 MB + 旧 spmod 5,098,947 字节 + enabled.txt/permissions.json）。
- 按 R2 关闭（close_spw.ps1）→ 删除旧解压目录 → 复制新 `build/libs/plugin-cn.spw.kugou.lite-0.3.0.spmod` → start_spw.ps1；安装处与实际运行包哈希 `5258c7b5a58a616927a9339304d2f6d42cb9d93c57f023005a093ef91ff84def` 与构建产物一致。原日志 18,301,378 字节（旧内容含 12-12 测试残留）。三次启动的日志起点分别为 18,301,378 / 18,350,919 / 18,374,848，分析只看起点之后的字节。
- 22:23:31 首次启动日志：`=== start ===`、`pluginVersion=0.3.0`、`spwVersion=1.20.0`、`音质=无损 FLAC … AMLL适配=true 调试日志=true`、`切歌监听已启动（轮询 700ms）`、`=== start 完成 ===`。新代码的启动路径生效。

### 16.2 通过的验证项（对照 §3.5 与第 15 节）

| # | 验证项 | 操作与日志证据 | 结论 |
| --- | --- | --- | --- |
| 1 / 3 | 启动接管、当前曲地址可用时什么都不动、不主动出声 | 首次重启：`接管宿主恢复的队列：8 首，当前「17さいのうた。 (17岁的歌。)」地址可用，不重建` → 之后 `同曲重复检测，跳过绑定「17さいのうた。 (17岁的歌。)」（后续轮询静默早退）`；新日志里没有 `已重建音频源并播放`、没有 `延迟补 play`、没有 `已补启动播放`、没有 `已更新队列项`。底部进度停在 02:18 未走。第二、三次重启同样只出现 `接管宿主恢复的队列：30 首，当前「悟人生」/「黄土谣」地址可用，不重建` + 同曲跳过；后两轮宿主自身恢复了关闭前的播放态（界面为暂停键、进度条在走），不是插件补的播放（无任何插件 bind/play 日志）。 | 通过（插件未主动重建/起播） |
| 8 | 恢复的 hash 型曲目补全信息并上报 | 首次：`已为恢复的曲目补全信息「17さいのうた。 (17岁的歌。)」（album_audio_id=414359092）`、`切歌预取歌词完成…（19675 字符）`、`播放历史上报 start：414359092 → 成功`、`AMLL 已提交 TTML / 底栏`。第二、三次重启：`悟人生 → album_audio_id=994713512`、`黄土谣 → album_audio_id=1002026280`，均随后补词、AMLL 投喂。 | 通过 |
| 5 | 恢复队列下按「下一首」切到其它曲目 | 第二次重启接管 30 首停在「悟人生」；用 Computer Use 悬停底栏胶囊并点击下一首 → `检测到切歌：「黄土谣」` → `命中本地缓存，跳过取流「黄土谣」` → `已解析播放控制器：… removeMediaItems=true seekTo=true addToPlayNext=true` → `已更新队列项「黄土谣」path=本地` → `已补启动播放「黄土谣」（宿主已加载，只补 play 不 prepare）` → `播放历史上报 start：1002026280 → 成功`；标题与全屏页变为黄土谣，进度在走。 | 通过（缓存命中分支；空占位重建分支本次没遇到） |
| — | 启动/切歌的歌词与 AMLL | 一次启动后的日志出现 `宿主查询歌词未命中…等待1500ms后仍无` 两次（边车还在启动），随后 `切歌预取歌词完成「黄土谣」（7818 字符）`、`AMLL 提交 TTML 长度=32833`；点击底栏打开全屏播放页，**歌词正常显示**（「秋天把粮装满筐 / 爷爷歌爹又上…」），进度 0:47 / -3:36。三次重启均为同样的两次早期未命中 → 预取完成后正常。 | 通过，早期 WARN 记为观察项 |
| 6 | 同一歌单换歌点歌（不旧歌重响、不重做点选曲） | 在「发现→每日推荐」点第 1 首 `コンパクトミラー (Compact Mirror)`：`点歌…(1/30)` → `取流成功 请求=flac 实际=无损` → `已解析播放控制器… addToPlayNext=true` → `已建立播放队列：30 首，从第 1 首开始` → `已登记队列 30 首（起始曲目标记为已处理）` → 同曲跳过，标题变为该曲，15 秒后 `播放历史上报 start：574396994 → 成功`。再点同歌单第 4 首 `昔涟`：`点歌「昔涟」(4/30)` → `已建立播放队列：30 首，从第 4 首「昔涟」开始` → `已登记队列 30 首`，**中间没有 `检测到切歌「昔涟」`、没有更新队列项/重建**；15 秒后 `播放历史上传完成：kugou-02D3436CAF1E96BEE00EF53DC6D14269（阈值 15s）`。 | 通过 |
| — | 普通「下一首」走缓存命中 | 在每日推荐 30 首队列点下一首：`检测到切歌：「什么时候告白啊？」` → `命中本地缓存，跳过取流` → `已更新队列项…path=本地` → `已补启动播放（只补 play 不 prepare）` → `延迟补 play 跳过（宿主已在播放）` → `宿主已有封面，无需重读（405 ms）`；AMLL 撤回旧曲并提交新曲 TTML。 | 通过 |
| — | 连续点两首未缓存的歌（新歌速递） | 点第 1 首「不无非」（1/30）：取流、缓存 22,720 KB FLAC、建队 30 首、登记、`播放历史上报 start：1003250422 → 成功`。随后点第 2 首「白日梦醒」（2/30）：取流（第二次命中已有缓存）、建队 30 首从第 2 首开始、登记、旧曲 AMLL 已撤回、新曲 `播放历史上报 start：1002152417 → 成功`，标题变为白日梦醒。两次点击实际间隔约 4.6 秒（系统输入排队），**不是严格的 1–2 秒快速连切**。 | 通过（非严格连切） |
| — | 原生追加（FM 续流） | 点「私人 FM」的播放：`点歌「起风了」(1/5)`、`已建立播放队列：5 首…`、`已登记队列 5 首（续拉=true）`；连按 3 次下一首到「maybe…」，日志：`队列剩余 2 首，触发续拉` → `FM 续流游标 hash=4A0AA02C songId=9274495` → `队列已追加 5 首（当前共 10 首）` → **`原生追加：已交给宿主加到队尾 5 首（第一首「爱的魔法」）；不重建队列，正在播的不受影响`** → `FM 续播：追加 5 首（登记队列共 10 首）` → **`原生追加已生效：宿主队列现共 10 首（第 2 次读回确认）`**；期间当前曲按缓存路径 `已补启动播放…只补 play 不 prepare`，没有 `已建立播放队列` 重建、没有重载当前曲。之后 `队列 path 补齐完成（本次 3 首，剔除 0 首不可播）`。 | 通过（真实宿主 addToPlayNext 可用且生效） |
| 7 | 旧缓存命名保护 | 本机当前缓存均为新命名（曲名 - 歌手），日志没有 `旧缓存被宿主队列引用` 场景，未复现，不计入通过。 | 未覆盖 |
| 4 | 恢复队列暂停时不显示缓冲条 | 首次启动时底部只有正常迷你播放器，没有常驻「等待」胶囊/百分比遮罩；新日志没有 `[buffer]` 相关常驻输出（`ALWAYS_ON=false`）。但未逐帧核对缓冲胶囊内部状态。 | 视觉检查通过（粗粒度） |
| 10 | 续拉队列不重复取流已有本地文件的邻位 | 原生追加后看到 `队列地址回填 N 首`、`队列 path 补齐完成（本次 3 首…）`；没有逐首核对「已缓存邻位没有再次取流」。 | 部分覆盖 |
| — | U/U2 界面正常加载（发现页/我的音乐/排行榜/详情/设置） | Computer Use 点击侧栏「酷狗音乐」→ 发现页：私人 FM、每日推荐、新歌速递、刷歌推荐、新碟上架均显示内容，日志 `新歌速递 → 30 首`、`新碟上架 → 12 张`、`私人 FM → 5 首`、`刷歌推荐 → 8 首`、`FM 续流游标`。点「我的音乐」：`用户歌单第 1 页 → 23 条（累计 23）`、`我的歌单 → 23 个（自建 3，收藏 20）`，界面卡片与计数一致。点「排行榜」：榜单网格显示；点「酷狗 TOP500」：`榜单 8888 第 1 页 → 50 首（声明 500）`、随后自动 `第 2 页 → 50 首，累计 100/500，还有更多=true`，界面显示 `已加载 100/500 首（加载中...）`。设置页正常显示（AMLL 适配开、音质无损 FLAC、自动预载 10 首、缓存 1.30 GB 等）。 | 通过（正常加载路径） |
| — | 原子标签写入 | 新日志出现 `[cache] 已缓存 缺氧 - 西二.mp3（4154 KB）`、`[id3] 已写入封面帧（72307 字节，v2.3，保留原帧 3 个）`，无 JDK 标签失败日志；期间大量 FLAC 写入 `已写入 FLAC 封面 + 歌词 …` 成功（如 起风了、あさひ、问 等）。 | 通过（mp3 实际走到 atomic 路径） |
| — | 日志健康度 | 新版本从 22:23 到 22:45 的日志扫描：无 ERROR、无 Exception、无 `补流重试用尽`、无未知曲目刷屏；WARN 仅 `/user/listen/report 返回 502`（2 次，读响应超时，上报随后重试成功，属已知网络抖动）、`PiscesMediaMonitor 特征探测失败（降级歌词轴采样，不再重试）`（每次启动一次，已知），以及上面说的启动早期两次 `lyricsext` 未命中（随后自愈）。 | 通过 |

### 16.3 本次真机没覆盖的（如实保留，不当作已验）

- §3.5 第 2 项「当前曲目是空占位 → 补流下载 → 用户点播放能响」：三次接管当前曲的地址都可用，没有走到空占位重建分支。
- §3.5 第 9 项严格意义的「切歌后 1–2 秒内再切走、尤其没缓存要下载的新歌不被打断」：CUA 系统输入排队使两次点歌间隔约 4.6 秒；没有做成严格时序。
- §3.5 第 11 项「边车起不来时等边车再重试」：没有模拟边车启动失败（真实边车每次都起来了）。
- §3.5 第 12 项「切歌途中停用插件」：没有在下载/绑定途中停用插件（避免中断当前会话）；只有单测覆盖。
- §3.5 第 7 项旧缓存改名保护、第 10 项不重复取流的逐首核对：没有单独构造场景核对。
- U/U2 的失败重试界面（发现页三区块断网显示加载失败+点击重试、歌手页首屏失败、续拉失败点击重试、我的歌单列表刷新失败/连续删除闪回）：未在真机断网/删除真实歌单（破坏用户数据）来复现，只验证了正常加载路径与 TOP500 自动翻页。
- 原生追加的宿主提示观感（「已添加到队尾」弹条）：日志确认追加成功，但没有在追加瞬间抓屏评估提示是否打扰；要关闭可把 `PlaybackBridge.nativeAppendEnabled` 置 false。

### 16.4 观察项与现状

- 三次启动都会先出现两次 `宿主查询歌词未命中 id=…（等待 1500ms 后仍无）`（宿主在插件边车启动完成前就问歌词，1500ms 超时；边车启动需约 4–11 秒），随后 `切歌预取歌词完成` 且全屏播放页歌词正常显示。暂记为**启动瞬间的已知时序现象**，不是阻断缺陷；如后续发现宿主某处歌词位图未刷新，可优先排查这一窗口（`ensureLyricsEventually` 已把歌词写入注册表，问题只在宿主是否重问）。
- 真机验证完成后没有改任何源码；安装的 spmod 即最终构建产物 `build/libs/plugin-cn.spw.kugou.lite-0.3.0.spmod`（sha256 5258c7b5…）。
- 真机日志：`%APPDATA%` 下线上 `kugou-lite.log`，本次三段起点见 16.1；备份旧包和手写日志分析脚本在 `.dsh-import-tmp/bugfix4/`（临时目录）。

---

## 17. 第七轮（2026-12-17）：P1–P4 清单执行结果与残余

> 本轮用户 `/goal p1p2p3p4全做`；任务卡 v5 已确认。以下只写有验证证据的结果，未做的继续如实列出。

### 17.1 验证基线（2026-12-17）

- **Gradle 全量**：`./gradlew.bat test plugin --console=plain` → `BUILD SUCCESSFUL in 3m 51s`，日志 `.dsh-import-tmp/bugfix4/logs/r7-full2.log`；`build/test-results/test` 共 **244 个测试类 / 1831 项 / 0 失败 / 0 错误 / 0 跳过**（基线 239/1819）。新增的真实 WASAPI 采集用例 `SpectrumCaptureIntegrationTest` 为 **PASSED**（不是 skipped）。
- **Rust**：`cargo test --release`（P1 合并后）日志 `r7-cargo-test2.log`：lib 48 + integration 19 + 63（6 ignored）+ 6 + 2 = **138 passed / 6 ignored / 0 failed**；P3 改动后 `cargo test --release --lib` 成功（`r7-p3-rust-test.log`，含新增 `apicache_only_serves_get_and_head`、`cscc_post_timeout_not_shorter_than_other_stages`）。注：第一次 `cargo test` 失败是 MSVC `ring` 的 `cl D8050`，把 `TMP/TEMP` 指到 `build-research/linktmp`、用 PowerShell 7 调 `build_desktop.ps1` 后解决（不是源码问题）。
- **产物**：`build/libs/plugin-cn.spw.kugou.lite-0.3.0.spmod` 5,514,567 字节，sha256 **F30823A6596AF1CAEC5157560D2509100E1C078663E3ABF4498E2E6174207FF7**；资源 `src/main/resources/native/kugou_server.dll` 4,848,128 字节，sha256 **AB09C075A1DD319A3D3D7EFDA80D06546BD1621E3F5B0CE8188EC4E5B017C0E8**；`kugou_bridge.dll` 173,056 字节（真机解压哈希前缀 `c334486145b3…`）。
- **构建记录**：`r7-rust-build.log` / `r7-rust-build-final.log` / `r7-bridge-build3.log` / `r7-spectrum-test3.log` / `r7-p4-target1.log` / `r7-p3-kotlin-green.log` / `r7-full2.log`（均在 `.dsh-import-tmp/bugfix4/logs/`）。

### 17.2 P1：上游 Rust 频谱 API 合并（已完成）

- 上游 `rust-local-force` tip `c3ceb668` 的 `sidecar/rust/src/lib.rs`、新增 `src/spectrum.rs`、`Cargo.lock` 合并；`Cargo.toml` 只追加 `realfft = "3"`（保留本地 release profile 调整）；本地 5 个补丁文件与 `rust-env.ps1` 未动。4 个文件 LF / 去 BOM。
- 重建 DLL 导出核对（dumpbin）：新增 `spectrum_init/drop_state/reset/feed_pcm/poll_frame`，原 `start_server/stop_server/is_server_running/get_server_port` 仍在；Cargo.lock 多出 realfft 3.5.1 / rustfft 6.4.1 等。
- 上游完整频谱 API 只在 Rust 提供 C ABI（Android JNI 仅 `cfg(target_os="android")`，Windows 不编）；本地上层实现见 17.3。

### 17.3 P2：JNI 桥 + Kotlin 上层频谱拉取 + 真实输入（库级完成，未接 UI）

- `sidecar/bridge/kugou_bridge.c`：`GetProcAddress` 可选解析 5 个 spectrum 导出（旧 DLL 缺符号不拖垮边车），新增 6 个 JNI（available/init/drop/reset/feed/poll）；`src/main/kotlin/.../sidecar/NativeBridge.kt` 同步声明（另暴露 WASAPI 采集 7 个 native）。
- 新增 `sidecar/bridge/spectrum_capture_jni.cpp`：Windows 默认输出设备 **WASAPI 环回采集**（`IMMDeviceEnumerator → eRender/eConsole → IAudioClient(LOOPBACK) → IAudioCaptureClient`），线程内追加环形缓冲（上限 4MB、丢最旧），Kotlin `spectrumCaptureTake()` 取走原始交错 PCM；支持 int16/float32 混合格式，编码/采样率/声道随采集元数据回传。构建 `build_bridge.ps1` 纳入 C++ 源并链接 ole32/oleaut32/uuid，加 `/utf-8` 修复中文注释被 GBK 误读导致的 C2065。
- 新增 `SpectrumEngine.kt`（接口 `SpectrumBackend` 可注入；`open/feedPcm/poll/reset/close`；单槽邮箱取帧即空，返回独立 `SpectrumFrame` 副本）；新增 `SpectrumMonitor.kt`（50ms 守护调度：WASAPI take → feed → poll → `@Volatile latest`，失败降级返回 false、不抛异常）。常量 40 bands f64 / 20 features f32；PCM 编码常量对齐上游。
- 自动化测试：`SpectrumEngineTest` 5 项（假后端：生命周期/幂等/旧库不可用/非法参数/副本）；`SpectrumNativeIntegrationTest` 1 项（**真实 JNI→Rust realfft**：440Hz 16bit 双声道 PCM，频带峰值落 7..13、RMS 0.3–0.7）；`SpectrumCaptureIntegrationTest` 1 项（**真实自播 440Hz → 默认输出设备 → WASAPI 环回 → Rust**，全量测试中 PASSED）。
- **未做/边界**：没有把 `SpectrumMonitor` 接到任何页面或播放消费方（本轮只交付可调用库与服务，未验证 UI 频谱绘制）；采集是**设备环回**（会混入系统其它应用声音），不是 SPW 进程级采集；按上游只取左声道、不重采样；未在真机日志验证 `SpectrumMonitor`（自动化集成测试已在当前机器声卡上验证）。

### 17.4 P3：Rust/上层未修项（已完成）

1. **CSCC `/v2/post` 读超时**：`sidecar/rust/src/modules/listen_report.rs` 定义 `CSCC_POST_TIMEOUT_SECS = 20`（原 `timeout_secs(10)`），与其它 CSCC 段/全局 Agent 一致；Kotlin `KugouApi.REPORT_READ_TIMEOUT_MS` 22_000 → **35_000**（`NReportTimeoutTest` 加常量断言；`readTimeoutMsFor` 仍按路径分流，普通 12 秒）。Rust 加 `cscc_post_timeout_not_shorter_than_other_stages`。**真机 12-16 的 502 `stage=/v2/post … timed out reading response` 修复前日志为证据；本轮新包启动后 `/user/listen/report start` 成功，但未在慢网络下复现 10→20 秒的边界**。
2. **sidecar 非 GET 缓存**：`server.rs` 新增 `method_uses_cache`（只 GET/HEAD），`bypass = !method_uses_cache(&method) || …`；POST/PUT/DELETE/PATCH 一律既不读也不写 120 秒 apicache（此前靠调用方带 bypass 头）；Rust 加 `apicache_only_serves_get_and_head`。
3. **`lastNeedsLogin` / `lastRiskControl` 全局态污染本轮取流**：`KugouApi.get()` 与 `post()` 入口先清零两标记；本轮 IOException/读超时/边车未就绪等绕过 `checkAuth` 的失败不再继承上一轮 true，`streamUrl` 两轮（收藏页解锁）不会被旧标记误跳。新增 `StaleAuthFlagTest` 2 项：先制造真实登录失效/风控、再把第一轮做成 250ms 超时，修复前 2 项红、修复后绿；`NTokenRefreshTest` 全类与 `NReportTimeoutTest` 重跑绿。

### 17.5 P4：已处理的残余（均已过测试）

- **宿主 (P2 报告 (a)/(f))**：`TrackWatcher.enrichInFlight` 改 `ConcurrentHashMap<String,Int>` 按 `generation` 代际，旧任务 finally 用 `remove(trackId, gen)` 只摘自己代际（修“停用→立刻启用→同曲”漏报）。`pollOnce` 读不到当前曲 / 当前非酷狗曲时调用 `clearSamplingOwner()`（清 lastPolledId/sampledForId/trustedPositionMs/sampledPositionMs），并补 `TrackWatcherSampledPositionTest` 用例「切到本地曲目再切回同一首：返回后的第一轮采样不算信任」PASSED。
- **P2 报告 (c)**：`PlayHistoryUploader` 的 `pending` 改 `ConcurrentLinkedDeque`、`current`/`consecutiveFailures` 加 `@Volatile`，`peekFirst/remove(head)/pollFirst` 防 reset 与 onSample 并发时 `NoSuchElementException`/队列损坏；现有 `PlayHistoryUploaderTest` 绿。**残余**：未把 reset 与上传彻底线性化（reset 后一个在途 onSample 仍可能改下一段计数）。
- **P2 报告 (b)，部分**：`pollOnce` 在写 `LyricsRegistry.putMeta/markCurrent/ensureLyricsEventually` 前增加 `if (!roundAlive(gen)) return` 提前门；后面原有原子门禁保留。仍非把三段写入整体放进锁内。
- **P2 报告 (d)/(e) 与 H 多数项**：未改（日志 id 文案/末尾换行等见 17.6；`TrackWatcher.kt` 已确认文件正常）。
- **L（提示文本写盘）**：`KugouApi.lyricByHash` 的 KRC/LRC 结果都过 `KrcLyrics.isLyricText`；`AudioCache.writeLrcSidecar` 对非歌词文本直接返回 false，`.lrc/.krc` 不落盘；新增 `LyricHintNotWrittenTest` 2 项 PASSED（纯音乐提示不生成文件、真正时间戳歌词正常写）。
- **P1 残余（补齐线程饥饿）**：`PlaybackBridge` 的 `kugou-lite-queue-fill` 线程 `Thread.MIN_PRIORITY` → `Thread.NORM_PRIORITY`（Windows 上 Min=Idle 会饿死）；注释说明。
- **C（CoverLoader）**：`waitersLock` 保护 inFlight↔waitersByUrl 交接（owner 判定+加 waiter 与收尾取 waiters+清 inFlight 同锁），修后到等待者永远等不到回调窗口；仍先唤醒 waiters 再回调自己（保持 probe09）。现有 Cover 相关全量测试绿（未新增确定性竞态测试）。
- **C（FLAC skip）**：`FlacTagWriter` 复制音频数据前 `input.skip(audioStart)` 改循环跳过直到字节数或 EOF，防单次 skip 不足把元数据块写入音频；现有标签测试绿。
- **U2（首屏失败重试）**：`AlbumPage` 首屏失败/返回 null 行加 `（点击重试）` 并 `onClick` 递增 `firstScreenRetry` 重跑 `LaunchedEffect`（详情+曲目）；`ArtistPage` 增加 `firstScreenRetry` 重跑 `LaunchedEffect(artistId,firstScreenRetry)`，`ArtistStatus` 支持 `onClick`，歌手页热门歌曲/专辑首屏 `Async.Failure` 均显示可点击「加载失败：…（点击重试）」。Compose 接入只经编译+全量测试，未在真机断网点击验证。

### 17.6 P4 仍未处理 / 保留的残余（不声称已修）

- **P1/队列产品取舍与结构项**：`nativeAppendEnabled` 默认 true、seek 生效但未起播不补 play、重建后 600ms 内用户暂停可能被顶掉（维持尊重用户意图/默认行为，未改）；旧宿主 `removeMediaItems` 回退且剔当前曲时从队首起播；`removeFromQueue` 先登记后宿主两次失败不一致；调用方“登记队列→appendToQueue”窗口；`rebuildQueueNow` 持锁调宿主反射未真机验证；宿主异常 message 原样进日志（部分靠 Diag 出口脱敏）；`activateSource` 死代码。
- **P2/L/H**：`AmllBridge.clear()` 无调用方；无时间戳文本宿主最终显示未查证；`installAsync` 接线无单测、停用+立刻启用与安装中 monitor 唤醒顺序、5 个执行器（TrackWatcher.reportExecutor、PlaybackBridge.delayedPlayExecutor、PreloadScheduler.executor、LyricsRegistry.deferred、BufferIndicator.timer）从未关闭、`patternOrNull` 与出口兜底无确定性用例；日志“未确认成功”id 未必是失败段；`TrackWatcher.kt` 末尾换行已确认不妨碍构建。
- **C**：后台扫描保护名单仍只读一次；两个长度基准都没有的 chunked 截断下载仍可能当完整；FLAC 整文件读内存两遍/多值 Vorbis Comment 丢字段；ID3v2.2 不内嵌封面/封面目录邻位豁免；`AudioCache` 旧缓存改名最长约 630 秒等待维持原产品取舍未改。
- **U/U2**：删歌单后的本地剔除名单仍页面级 `remember`（未改进程级，10 秒确认期内退出再进可能闪回）；`BrowsePages` 删除回包（线程池）与 `LaunchedEffect` 对 `locallyRemoved` 的微秒级理论竞态未改；Welfare 等其余页面未逐页走查；U2 仍无独立报告文件。
- **真机未覆盖**：§16.3 的 §3.5 第 2 空占位补流后点播放能响、第 9 严格 1–2 秒快速连切、第 7 旧缓存改名保护、第 10 续拉不重复取流逐首核对、第 11 边车起不来等待重试、第 12 切歌途中停用插件；U/U2 断网失败重试与连续删歌单闪回；原生追加瞬间宿主“已添加到队尾”观感。本轮只补了启动/恢复队列/歌词/上报成功路径的真机日志验证（见 17.7），不把这些未测项算已验。
- **P2 边界**：未接 UI；设备环回不是进程级捕获；真机未启动 `SpectrumMonitor`（只有当前机器上的自动化采集集成测试 PASSED）。

### 17.7 真机验证（2026-12-17，R2 安装后启动日志）

- 旧安装备份 `.dsh-import-tmp/bugfix4/r7-backup/`；按 R2：`close_spw.ps1` → `CLOSED_OK` → 删除旧解压目录 → 复制新 spmod → `start_spw.ps1`：`LAUNCHED pid=22768`、`STARTED_OK ids=5260,22768`。安装处 spmod sha256 `F30823A6…` 与构建产物一致。
- 日志起点 `18,381,770` 字节；新日志：`12:33:59 === start ===`、`pluginVersion=0.3.0`、`spwVersion=1.20.0`、`12:33:59.752 === start 完成 ===`；`12:34:00.899 接管宿主恢复的队列：30 首，当前「黄土谣」地址可用，不重建`；`12:34:15.135 [native] 已解压 kugou_server.dll（4848128 字节，sha256=ab09c075a1dd…）`、`12:34:15.685 已解压 kugou_bridge.dll（173056 字节，sha256=c334486145b3…）`、`12:34:15.702 桥接初始化完成`、`12:34:15.716 [sidecar] 边车就绪 http://127.0.0.1:34066`；`12:34:16.014 切歌预取歌词完成「黄土谣」（7818 字符）`；`12:34:31.927 播放历史上报 start：1002026280 → 成功`、`12:34:31.990 播放历史上传完成…（阈值 15s）`。
- 已知 WARN：启动早期两次 `[lyricsext] 宿主查询歌词未命中`（§16.4 观察项，随后预取成功）；`[watch] PiscesMediaMonitor 特征探测失败（降级歌词轴采样，不再重试）`（已知每次启动一次）。无 ERROR/Exception。
- **截图未完成**：尝试 `cua.getApp` 获取 SPW 窗口时返回 `APP_ACCESS_TIMED_OUT`（“Application Frame Host”访问审批超时，未获得用户授权），按 skill 未重试、未绕过；因此本轮真机只有日志与进程层证据，没有像素级 UI 截图证据。

---

## 18. 第八轮（2026-12-17 下午）：A4 残余继续收口

> 接任务卡 A4 的未完成项继续做；能修的修复并加确定性测试，产品取舍/宿主不可测项明确记录，不把未验证项标成已修。

### 18.1 本轮已修（均有自动化用例）

- **队列移除事务与旧宿主下一首回退（P1）**：`PlaybackBridge.removeFromQueue` 改为先在锁内计算剩余、操作宿主（增量删除或回退重建），**宿主确认成功后才** `TrackWatcher.dropFromQueue`；两种宿主手段都不可用时登记队列保持原样（新增 `NoSetQueueHostController` 失败用例）。`planQueueRebuild` 新增 `fallbackStartIndex`：当前曲被剔除/不在剩余列表时取「原队列中下一首仍存活的曲目」，不再一律回退队首（`LegacyHostController` 用例断言 `set:2:1`）。旧「先 drop 再动宿主」的不一致已消除。
- **进程级删歌单剔除名单（U）**：新增 `PlaylistLocalRemovalStore`（单例、所有读改写同一把锁，`locallyRemoved`/`unhideOnFresh` 为 Compose 状态，`awaitingVerify` 只在锁内访问）；`BrowsePages.PlaylistPage` 不再用页面 `remember`，退出再进沿用；删除回调（线程池）、确认线程与重拉回调的读改写竞态一并消除。新增 `PlaylistLocalRemovalStoreTest` 3 项（页面重建保留、确认后只解除已结束确认项、40 并发标记不丢失）。
- **五个执行器生命周期（H）**：新增 `ResettableExecutor` / `ResettableScheduledExecutor`：shutdown 后下次提交自动懒重建守护线程执行器。`TrackWatcher.reportExecutor`、`PlaybackBridge.delayedPlayExecutor`、`PreloadScheduler.executor`、`LyricsRegistry.deferred`、`BufferIndicator.timer` 全部换用；`KugouLitePlugin.stop()` 逐一调用 `shutdown*ForUnload()`（旧实现从不关闭，插件的 stop 里也无从收走）。新增 `ResettableExecutorsTest` 2 项（关后提交三轮均正常）。
- **安装唤醒顺序与 installAsync 接线（H）**：`InstallGuard` 引入 `pendingUninstalls` + `stateLock`：卸载在锁外状态区原子地 epoch++/pending++，`ticket()` 等所有在途卸载清场后才发新号；修复「旧安装持锁 → 停用改号等锁 → 紧随启用领新号抢先装好 → 卸载线程随后把它拆掉」的顺序。`PageInjection.installAsync` 的「先领号再起线程」抽成可测 `startWithInstallTicket` 并接入。新增 `InstallGuardWakeOrderTest` 2 项（安装持锁时停用再启用：新号必须等卸载清场，最终 installed=true；延迟执行的安装号在停用后作废）。
- **上传未确认日志（P2 (d)）**：`PlayHistoryUploader` 增加每拍真实失败标记 `lastSampleAttemptFailed()` 与失败段 id `lastFailedTrackId()`；`tryUpload` 真实失败时才置位，未达阈值/退避窗口内没发不算。`TrackWatcher` 日志改用这两个查询，切歌结账上一段失败时打印的是上一段 id 而不是当前采样曲目。`PlayHistoryUploaderTest` 新增「失败 id 指向上一段、窗口内未发不算失败」用例。
- **扫描保护名单刷新（C）**：`sweepLegacyCache` 新增可选 `protectedPathsProvider`，每个文件改名之前重新读取当前宿主队列保护名单（provider 抛错/返回 null 时按受保护处理，宁可不改）；`AudioCache.runLegacySweep` 传入实时 provider。新增 `LegacySweepStartupTest` 用例：首读为空、扫描到 B 时名单含 B → A 改名、B 保留，provider 读取次数 ≥3。
- **FLAC 流式与多值 Vorbis Comment（C）**：`FlacTagReader.readBlocks` / `audioDataStart` 改 `BufferedInputStream` 逐块读，不再 `file.readBytes()` 两遍整文件；新增 `parseVorbisCommentEntries` / `buildVorbisCommentEntries` 保留重复键（多值 ARTIST 等），写标签时仅替换/追加 `LYRICS` 条目、其它条目原样保留（`lyrics == null` 时 VC 块原字节保留）。旧 `parseVorbisComment(Map)` 入口保持兼容。`FlacTagWriterTest` 新增多值字段保留用例。
- **封面邻位主干豁免（C）**：`CacheQuota.enforce` 新增 `keepStems` + `coverStemKey`（小写、去扩展名、去末尾 `[128]` 音质后缀）；插件封面目录调用传入邻位音频主干，使 `曲名 - 歌手 [128].jpg` 这类封面与邻位音频一起免于 LRU。新增 `CacheQuotaCoverStemTest` 2 项（邻位封面保留、其余按 LRU 淘汰；主干比较规则）。
- **Diag 兜底可测（H）**：`Diag.patternOrNull` 改 internal；`write()` 增加仅测试注入的 `redactForTest`（生产默认仍 `redact`）。新增 `DiagRobustnessTest` 2 项：非法正则返回 null 不拖垮类初始化、脱敏函数抛异常时整条输出占位且原始敏感文本不落盘。
- **死代码清理**：删除无人调用的 `AmllBridge.clear(trackId)`；删除 `PlaybackBridge` 的 `activateSource` / `clearSource` / `sourceRegistry` / 对宿主 `MusicVideoAudioSourceRegistry` 的硬编码反射（功能已废弃，避免违反 R18 的混淆类硬编码残留）。

### 18.2 本轮新增测试清单

`PlaybackBridgeHostQueueTest`（+2）、`PlaylistLocalRemovalStoreTest`（3）、`ResettableExecutorsTest`（2）、`InstallGuardWakeOrderTest`（2）、`PlayHistoryUploaderTest`（+1）、`LegacySweepStartupTest`（+1）、`FlacTagWriterTest`（+1）、`CacheQuotaCoverStemTest`（2）、`DiagRobustnessTest`（2）；外加前轮已通过的 `StaleAuthFlagTest`、`PlaylistLocalRemovalFlowTest`、`LegacySweepIdleWaitTest`、`TrackWatcherRestoredLyricsTest`、`ListenUnconfirmedLogTest`、`InstallGuardStaleInstallTest` 等作为回归。定向测试日志：`.dsh-import-tmp/bugfix4/logs/r8-target4.log`（63 项仅 1 个新测试配额期望错，已修）、`r8-target5.log`（该测试 PASSED）。

### 18.3 仍未改 / 明确接受的风险（与 §17.6 的差值）

- **已从上轮残余中移除**：队列事务与旧宿主下一首回退、进程级本地剔除、BrowsePages 本地剔除竞态、五个执行器不关闭、InstallGuard 唤醒顺序、installAsync 领号接线单测、`AmllBridge.clear()` 死代码、上传未确认日志 id、扫描保护名单只读一次、FLAC 内存两遍/多值 comment、封面邻位豁免、`activateSource` 死代码、`patternOrNull`/出口兜底无单测。
- **产品取舍保持不变（明确接受，不再声称待修）**：① `nativeAppendEnabled` 默认 true（原生追加不重载当前歌，代价是宿主弹「已添加到队尾」提示；嫌吵可置 false）。② seek 生效但宿主没起播不补 play（分不清用户按的暂停，宁可尊重暂停）。③ 重建后 600ms 内用户按暂停可能被首查补一次 play：仅发生在「原曲位置不可 seek（刚起播）」的场景；`QueueResumePolicy.shouldReplay` 对位置已恢复到位且停着一律不补。④ `AudioCache` 旧缓存改名最长约 630 秒（10×3s + 20×30s）等待维持原设计。
- **纯结构性/不可靠宿主侧，仍未改**：调用方「登记队列 → 调 appendToQueue」几毫秒窗口（彻底修需要改 API 签名，涉及多个调用点）；`rebuildQueueNow` 持 `TrackWatcher.queueLock` 调宿主反射方法（改锁粒度会引入与换队列的竞态，保留原设计，真机旧宿主路径仍未验证）；宿主异常 message 原样进日志（仍由 Diag 出口脱敏 token/键值；保留异常类型+原因对 R22 诊断必要）。
- **下载/标签的已知边界（未改）**：HTTP 既无 `Content-Length` 也无取流侧声明长度的 chunked 响应无法判定是否截断（退回 `isPlausibleAudio` 的 ≥8KB/无损≥1MB + 魔数校验；这是协议层不可判定，不是可修逻辑）；ID3v2.2 的 `PIC` 帧仍只认作「已有封面」、不写入（v2.2 帧头 3 字符与 v2.3 APIC 不兼容，重写需全量转帧，保留旧版本文件原样）；无时间戳的真实非同步歌词被 `isLyricText` 判为非歌词不登记/不落盘（L1 既定规则；宿主对这类文本的显示未查证）。
- **纯 UI 走查/历史文档**：WelfareVerify / LoginPoll / 播放条等页面仍只做了已有单测与编译，未逐页走查；U2 的 `reports/U2.md` 历史文件仍缺（其行为已由代码、测试与 HANDOFF 表格记录）。
- **真机未覆盖（仍如实保留）**：CUA 捕获 SPW 窗口需用户对 Application Frame Host 的访问授权，上一轮审批超时后按 skill 未再尝试；因此 §16.3 的严格 1–2 秒快速连切、空占位补流后点播放能响、旧缓存命名保护、续拉不重复取流逐首核对、边车起不来等待重试、切歌途中停用、U/U2 断网失败重试与连续删歌单视觉闪回、原生追加弹条观感均**未做真机 UI 复现**。其中：旧缓存保护（单元+本文 provider 刷新用例）、严格切换/停用的死轮与预载取消、续拉不重复取流策略（`QueueBackfillPolicyTest` 等）、边车失败按退避等待（`StreamRetryPolicy`/TrackWatcher 重试单测）、空占位地址补齐相关策略（CoverRefresh/QueueResume 等）已有自动化覆盖，不是真机证据。
- **P2 频谱边界未变**：仍为库/服务级交付，未接 UI；设备环回非进程级；真机未启动 `SpectrumMonitor`；真实 WASAPI 采集集成测试在本机 PASSED。

### 18.4 全量验证与再次真机启动（2026-12-17 13:19–13:23）

- **全量 Gradle**：`./gradlew.bat test plugin --console=plain` → `BUILD SUCCESSFUL in 2m 40s`，日志 `.dsh-import-tmp/bugfix4/logs/r8-full3.log`；`build/test-results/test` 共 **249 个测试类 / 1847 项 / 0 失败 / 0 错误 / 0 跳过**（§17 为 244 / 1831；本轮 +5 类 / +16 项）。中间两次失败都是测试/工具问题、已修：第一次 `kaptKotlin` 报生成的 `PlaybackBridge.java` 上重复 `@Volatile`（删死字段时留下一个孤立注解，已删）；第二次 `InstallGuardWakeOrderTest` 在全量负载下测试线程抢在卸载线程 `pending++` 之前领号（测试加了 `pendingUninstallsForTest()` 等 pending==1 的同步，单类重跑与全量均绿）。
- **产物**：`build/libs/plugin-cn.spw.kugou.lite-0.3.0.spmod` 5,526,552 字节，sha256 **499AF4E630B787009F1D098825FDA4EEEEBCFAEAB672F3959B700057E42FE571**；`src/main/resources/native/kugou_server.dll` 未变（`AB09C075…`）。代码/测试变更尚未提交（下一节提交）。
- **R2 再次安装与启动**：备份当前旧安装到 `.dsh-import-tmp/bugfix4/r8-backup/` → `close_spw.ps1`（CloseMainWindow 3 秒内未退出，脚本 kill，日志无 `=== stop ===`；本轮关闭钩子因此未能在这次进程上实际验证，只经过单测 `ResettableExecutorsTest`）→ 删除旧解压目录 → 复制新 spmod（安装处哈希 `499AF4E6…` 与构建产物一致）→ `start_spw.ps1`：`LAUNCHED pid=15984`、`STARTED_OK ids=10712,15984`。日志偏移 `18,388,783` 之后的启动段：`13:23:21.171 === start ===`、`pluginVersion=0.3.0`、`spwVersion=1.20.0`、`13:23:21.470 === start 完成 ===`、`13:23:22.420 接管宿主恢复的队列：30 首，当前「黄土谣」地址可用，不重建`、`13:23:25.454 [native] 已加载桥接库 …kugou_bridge.dll`、`13:23:25.456 桥接初始化完成，上游 dll=…kugou_server.dll`、`13:23:25.482 [sidecar] 边车就绪 http://127.0.0.1:35115`、`13:23:26.249 切歌预取歌词完成「黄土谣」（7818 字符）`；该段日志扫描无 ERROR/Exception。
- **真机边界**：本轮没有再次尝试 CUA 截图（上一轮 `APP_ACCESS_TIMED_OUT` 后按 skill 需用户先授权）；没有逐项走查 §16.3 的视觉/断网/快速连切场景，仍按 18.3 记为未真机覆盖。新增的 16 项自动化用例与既有关联回归在 18.1/18.2 已列明；其中 `SpectrumCaptureIntegrationTest` 仍为 PASSED。

---

## 19. 缓存/缓冲进度条不显示：即日热修（2026-12-18）

> 用户反馈：「我的缓存条呢」，并确认所指为「播放时显示缓存进度或“等待/缓冲百分比”的那条」。任务卡 v8 确认范围为排查并修复、全量测试、R2 装机、CUA 真机验证；不自动 push。

### 19.1 根因（真机日志 + 调用链）

- **现场**：旧安装包（`499AF4E6…`）日志 14:20:18 点歌「夏天的风」、14:20:25 点歌「妄想感傷代償連盟」：`[buffer] 收到下载进度 0%「kugou-…」（已开始 -1ms，当前显示=None → 宽限期内，先不推）`；随后 58%/88% 同样 `-1ms` 全被压制，从未显示。
- `BrowsePages` 点歌时先 `BufferIndicator.begin(pickedTrackId)`；此时**上一首的切歌监听线程仍在跑**。它的下一轮 `poll(旧曲)` 在 [BufferIndicator] 顶部执行 `if (pendingTrackId != null && pendingTrackId != trackId) end(pendingTrackId)`，把新点歌的 pending 当成「上一首遗留」结束并清掉宽限期起点。若旧曲是非酷狗本地文件，`pollOnce` 的非酷狗早退分支还会直接 `BufferIndicator.clear()` 再清一次。
- 结果：`end(新曲)` 后 `pendingTrackId == null`，后续 `download()` 计算 `sinceBegin = -1ms`，`visible = switched || sinceBegin >= 800 || show != None` 恒为假（show 仍 None），整个下载期间一条百分比都推不到界面；`end()` 也因 `show` 不是 Downloading 而不补 100% 终帧。

### 19.2 修复（TDD：先写红用例再改）

- `BufferIndicator` 增加 `pendingIsPick`：点歌流程用新的 **`beginPicked(trackId)`**（`BrowsePages` 改为调用它），表示 pending 是「用户已点、宿主还没切过去的新曲」。
- `poll(trackId)`：若 `pendingIsPick && pendingTrackId != null && pendingTrackId != trackId` 直接 return——旧曲监听既不能 `end` 新点歌，也不能用旧曲的检测结论 `publish(None)` 覆盖新曲已显示的百分比。普通 `begin()`（非点歌）的 pending 仍按旧契约被其它曲目 poll 结束。
- 新增 `onNonKugouCurrent()`：旧曲监听读到本地/非酷狗曲时，若正在点歌（`pendingIsPick`）则保留 pending 与显示，否则保持旧行为 `clear()`；`TrackWatcher.pollOnce` 的非酷狗分支改调它。
- `end()`/`clear()` 负责清 `pendingIsPick`；800ms 定时器改为仅在 `show.value == None` 时推 Waiting，不再把已显示的下载百分比覆盖回等待态。
- 同步修正两处：`BrowsePages` 点歌入口 `BufferIndicator.begin` → `beginPicked`；`TrackWatcher` 非酷狗早退的 `BufferIndicator.clear()` → `onNonKugouCurrent()`。

### 19.3 自动化测试

- 新增 `src/test/kotlin/cn/spw/kugou/lite/host/BufferIndicatorPickRaceTest.kt` 3 项：① `beginPicked(新)` 后 `poll(旧)`，等 900ms 后 `download(新, 58%)` 必须显示 `Downloading(0.58)`；② `beginPicked(新)` + `download(新, 30%)` 已显示后，`onNonKugouCurrent()` 不得清掉；③ 普通 `begin(旧)` 仍会被另一个曲目的 `poll` 结束（保持旧契约）。首轮 2 项红、1 项测试前提修正后 3 项全绿。
- 相关回归：`BufferDetectorTest`、`BufferIndicatorCompletionTest`、`BufferIndicatorPausedSwitchGuardTest`、`BufferIndicatorRestoredTest`、`BufferIndicatorPickRaceTest` 共 29 项全绿（`r9-buffer-green2.log` 及前次运行）。
- **全量 Gradle**：`./gradlew.bat test plugin --console=plain` → `BUILD SUCCESSFUL in 2m 38s`，日志 `.dsh-import-tmp/bugfix4/logs/r9-full1.log`；`build/test-results/test` 共 **250 个测试类 / 1850 项 / 0 失败 / 0 错误 / 0 跳过**。
- **产物**：`build/libs/plugin-cn.spw.kugou.lite-0.3.0.spmod` 5,526,778 字节，sha256 **869153E6512A11715C00F032EF8DB673F5E81EADCFC16F9A549FAAF102F1759B**。

### 19.4 真机验证（2026-12-18 19:43–20:14，R2 安装 + CUA）

- **安装**：旧安装备份 `.dsh-import-tmp/bugfix4/r9-backup/`；`close_spw.ps1` → `CLOSED_OK` → 删除旧解压目录 → 复制新 spmod（安装处哈希 `869153E6…` 与产物一致）→ `start_spw.ps1`：`LAUNCHED pid=18660`、`STARTED_OK ids=18192,18660`。日志起点 `18,425,138` 字节；`19:43:38.973 === start ===`、`19:43:44.711 [native] 已加载桥接库`、`19:43:45.096 [sidecar] 边车就绪 http://127.0.0.1:40457`、`19:43:51.772 [buffer-bar] 进度条 target=…MiniTimeSeekbar…`、`19:43:51.864 replaceComposable 注册成功`、`19:43:52.007 进度条组件已接管`；启动段无 ERROR/Exception。
- **修复后的真实日志**（新包，点击未缓存歌曲）：
  - `19:51:20.778 点歌「喜欢」` → `19:51:21.404 下载进度 0%（已开始 622ms，宽限期内）` → `19:51:21.583 缓冲条：等待宿主起播` → `19:51:26.244 下载完成，补推 100% 终帧` → `19:51:26.648 缓冲条消失`。
  - `19:56:56.114 点歌「生」` → `19:56:56.666 0%（已开始 550ms）` → `19:56:56.918 等待宿主起播` → `19:56:58.293 补推 100% 终帧` → `19:56:58.696 消失`。
  - `19:58:22.199 点歌「爱得太深」` → `19:58:23.001 等待宿主起播` → `19:58:23.728 28%（已开始 1525ms，当前显示=Downloading(0.272)→推给界面）` → `19:58:25.614 54%` → `19:58:26.762 90%` → `19:58:28.402 补推 100% 终帧` → `19:58:28.835 消失`。
  - `20:13:19.168 取流成功「劲金K歌」请求=flac 实际=无损（86,696,765 字节）` → `20:13:19.614 0%（已开始 552ms）` → `20:13:19.866 等待宿主起播` → `20:13:20.704 14%（1640ms，Downloading(0.145)→推给界面）` → `29% → 34% → 45% → 53% → 62% → 72%` → `20:13:29.512 补推 100% 终帧` → `20:13:29.916 消失`。
- **截屏证据**（桌面只读截屏脚本连续抓 SPW 窗口区域；CUA 系统点击触发；图在 `.dsh-import-tmp/bugfix4/`，临时目录）：
  - 等待态：`buffer-shots2-20261218/shot_018.png`（20:09:25）底部播放栏悬浮胶囊「蓝点 + 加载中 …」；`shot_024.png`（20:09:27）胶囊消失。
  - 百分比态：`buffer-shots3-20261218/shot_008.png`（「加载中 14%」）、`shot_015.png`（「加载中 46%」）、`shot_018.png`（「加载中 55%」）。
  - 说明：CUA 单次 `getScreenshot` 约 4–10 秒抓不住 1–6 秒瞬态，所以瞬态截图用 Windows `CopyFromScreen` 对 SPW 窗口矩形连拍（只读）；输入/点击仍由 CUA 系统输入完成。
- CUA 还完成了：点开酷狗「发现」页（私人FM/每日推荐/新歌速递/刷歌推荐/新碟上架正常）、设置页、搜索「情歌王 古巨基」结果页，以及多个未缓存点歌下载。结束时 SPW 在搜索页，当前队列为「劲金K歌」等，鼠标键盘已归还。未重新验证的实际真机交互项（断网、连续删歌单等）仍不在本次范围。

---

## 20. 缓存/缓冲进度条出现与消失动画（2026-12-18 晚）

> 用户反馈：「无动画，出现与消失动画」。任务卡 v9 确认：只在既有 BufferCapsule 上增加进场/退场动画与回归验证，不改成常驻显示，不自动 push。

### 20.1 实现

- **根因/缺口**：`BufferBarInjection.Hook.Content` 只有 `if (show != None) BufferCapsule(...)`，`show` 一变成 None 子树立刻移除，退场没有时间；出现也是硬切。
- `CapsuleMotion.kt` 增加纯动画参数：`CAPSULE_ENTER_MS=240`、`CAPSULE_EXIT_MS=280`；`capsuleEnterProgress` 为 ease-out cubic（1-(1-t)^3），`capsuleExitProgress` 为 ease-in（1-t²）；展示函数 `capsulePresenceAlpha(p)=p`、`capsulePresenceScale(p)=0.92+0.08p`、`capsulePresenceOffsetRatio(p)=1-p`（全部越界钳制）。
- `BufferBarInjection.Hook.Content`：`retained`（`mutableStateOf<BufferShow>`）用 `SideEffect` 记住最后一份非空内容；`presence = remember { Animatable(0f) }`，`LaunchedEffect(visible)` 仅在 `visible`（incoming != None）变化时 `animateTo(1f, tween(240ms, FastOutSlowInEasing))` / `animateTo(0f, tween(280ms, LinearOutSlowInEasing))`。展示时 `display = if (visible) incoming else retained`，`visible || p>0` 期间保留 `BufferCapsule`，所以退场 280ms 仍继续画最后内容（含 100% 终帧）。
- 通过 `Modifier.graphicsLayer` 应用 `alpha=capsulePresenceAlpha(p)`、`scaleX/scaleY=capsulePresenceScale(p)`、`translationY=capsulePresenceOffsetRatio(p) * 8dp`：出现为淡入 + 由小放大 + 从下方 8dp 上浮到位；消失为淡出 + 缩小 + 下沉 8dp。`Waiting ↔ Downloading` 切换时 `visible` 不变，`LaunchedEffect` 不重启——不会在等待转百分比时重播进场；`BufferCapsule` 内部呼吸/光带/百分比平滑插值保持不变。
- **时长调整**：首版 220ms/180ms 在真机 15fps 截帧下退场中间帧恰好落在帧间隙（`f_254 == f_255` 哈希相同、随后直接空白）；调到 240ms/280ms 后真机 30fps 截帧清楚看到多帧淡出。调整只改 `CapsuleMotion.kt` 两个常量与测试断言，未改状态机/文字/进度数值。

### 20.2 自动化测试与产物

- `CapsuleMotionTest` 新增 4 项：出现进度 ease-out 边界/中点 0.875/单调/钳制；退场进度 ease-in 边界/中点 0.75/单调/钳制；透明度/缩放/位移比例（0→1、0.92→1、1→0）；进出场时长区间（进场 240ms、退场 280ms）。先写红（函数未实现）→ 实现后绿。
- 定向：`CapsuleMotionTest` + `BufferCapsuleEdgeTest` + `BufferAlwaysOnGuardTest` + `BufferIndicatorPickRaceTest` → `BUILD SUCCESSFUL in 50s`（`r10-anim-test2.log`）。
- **全量 Gradle**：`./gradlew.bat test plugin --console=plain` → `BUILD SUCCESSFUL in 2m 59s`，日志 `.dsh-import-tmp/bugfix4/logs/r10-full2.log`；`build/test-results/test` 共 **250 个测试类 / 1854 项 / 0 失败 / 0 错误 / 0 跳过**（较 §19 +4 项，均在 `CapsuleMotionTest`）。
- **最终产物**：`build/libs/plugin-cn.spw.kugou.lite-0.3.0.spmod` 5,532,211 字节，sha256 **730E60D3B01E02659F7735924F12C5B092A7CDE269FC68094AB11BC5078D3EA7**。

### 20.3 真机验证（R2 安装 + CUA 系统输入 + 高频小区域截屏）

- 首版安装哈希 `22337B0C…`（旧备份 `r10-backup`）→ 调整时长后的最终包哈希 `730E60D3…`（备份 `r10b-backup`），安装处哈希均与构建产物一致；R2 关闭→删旧解压目录→复制→启动。
- **观察项（如实记录）**：两次 R2 安装之间/之后，宿主有一次异常恢复提示「上次运行异常结束——插件导致界面持续无响应…相关插件：io.github.gaboron.amllspw」；点确认后同一构建稳定运行，随后完成了全部点击/搜索/下载/截屏验证；`logs.txt` 无崩溃栈、kugou-lite.log 无 ERROR/Exception；该提示点名的 `io.github.gaboron.amllspw` 是独立 AMLL 插件，不是本插件 id（`cn.spw.kugou.lite`）。未再复现，先记录为宿主/AMLL 兼容性观察，不把它归功或归咎于本动画改动。
- **真机搜索与点歌**：CUA 系统点击酷狗音乐侧栏 → 发现页 → 搜索「浮夸 陈奕迅」→ 点第 1 行「浮夸」（未缓存，FLAC 31.8MB）；后续又搜索/点「下一个远方」。
- **最终包真机日志（21:40，`下一个远方`）**：`21:40:32.558 点歌「下一个远方」- …（1/8）` → `21:40:32.609 取流成功 请求=flac 实际=无损` → `33.240 下载进度 0%（已开始 677ms，宽限期内）` → `33.366 缓冲条：等待宿主起播` → `34.264 77%（已开始 1703ms，当前显示=Downloading→推给界面）` → `35.313 94%` → `36.733 下载完成，补推 100% 终帧…（400ms 后撤下）` → `37.137 缓冲条消失`。
- **进场帧证据**（`.dsh-import-tmp/bugfix4/buffer-anim-shots2-20261218/`，170×80 小区域、约 30fps）：`f_0123.png`（21:40:33.883，几乎空白/极淡）→ `f_0126.png`（34.004，淡入中、较小、0%）→ `f_0128.png`（34.072，14%）→ `f_0133.png`（34.288，69%）文件大小 4085 → 10156 → 10708 → 11287 字节逐步接近完整；视觉上由小到大、由透明到实心。
- **退场帧证据**（同目录，`缓冲条消失` 21:40:37.137 之后）：`f_0212.png`（37.268，完整「加载中 99%」）→ `f_0214.png`（37.356，半透明「加载中 100%」残影）→ `f_0216.png`（37.437，几乎不可见）→ `f_0218.png`（37.511，空白/透明）；文件大小 11788 → 11286 → 6982 → 5126 → 4557 → 3388 字节连续下降。此前 220/180ms 版本在 `buffer-anim-shots-20261218` 中也可看到进场残影 `f_075.png`（半透明）→ `f_077.png`（完整）。
- 真机验证中 CUA 单次 `getScreenshot` 约 4–10 秒抓不到 220–280ms 的过渡帧，所以瞬态帧由 Windows `CopyFromScreen` 只读截取胶囊小区域（普通桌面截屏，不合成输入）；点击/输入仍全部由 CUA 系统输入完成。结束时 SPW 正常运行，鼠标键盘已归还。

## 21. 第十一轮（2026-12-19）：停用竞态收口 + 网络陈旧标记 + 缓存边界（4 子代理并行）

> 执行方式：lead 分派 4 个子代理（OpenYI / yiemm / yi_ip / None），各自独立 Gradle home + 独立 build 目录 + 隔离变异副本；lead 统一做最终权威验证与拆提交。**全部未真机验证，未 push。**

### 21.1 修了什么（提交 a31daca → e044014）
- **a31daca fix(playback)**：`volumeForwarder()` 只读缓存不触发 `ensureController()`，启动后首次在 AMLL 页按播放键全部落进「控制器未就绪」。改为借用时懒解析。测试 +2。
- **233d1b8 fix(playback)**：`PlayHistoryUploader.reset()` 与在途 `onSample` 无同步，上传失败会把旧拍 deltaMs 加到新会话并推进新会话退避。改为会话代际 + 状态锁，网络上传在锁外。测试 +1。
- **fbd7e14 fix(host)**（§14 P2 (b) 及同类）：写歌词登记表前代际判定与写入不在同一把锁；取歌词回来后没再过门禁；`lyricsTried.add` 在门禁外（重新启用后同一首永不补词 = N3）。判定 + 写入同走原子门禁。StopDuringBlockTest 5→8 条。同提交含 §14 P2 (a)(f)：经红验证确认第七轮已修，仅补 `TrackWatcherEnrichSampleTest` 2 条。
- **aa9d77c fix(sidecar)**（§14 N）：`lastNeedsLogin/lastRiskControl` 跨线程竞态——顺序调用下不存在，残留的是另一线程调用插在两步之间 (a) 拦下解锁轮 (b) 抹掉本轮结论。修法：线程本地 `AuthOutcome` + `recordAuthFailure()`。实证「退避清零用例锁不住」= 刷新后换 token、退避键跟着变。新用例 8 条，变异 M1 6 杀 / M2 1 杀 / M3 3 杀 / M4′ 10 杀。
- **bd71e04 feat(cache)**（§18.3 两个边界）：① `StreamEnd` 第三判据（**防御性**：ABORTED 分支当前在 `download()` 内不可达，不是修复当下可复现缺陷）；② ID3v2.2 → v2.3 升级（PIC→APIC，对照表依据 jaudiotagger 3.0.1 逐帧实测，非规范文本）。新用例 6 + 12 条，变异 5 杀 1 等价。
- **e044014 docs**：README 格式。

### 21.2 验证（lead 最终权威，2026-12-19 21:38–21:46，冷构建，期间 16 文件指纹零变化）
- `./gradlew.bat test plugin`（隔离 build，`-Pkotlin.incremental=false`）→ **BUILD SUCCESSFUL in 8m02s**，JUnit XML **254 类 / 1891 项 / 0 失败 / 0 错误 / 0 跳过**。日志 `.dsh-import-tmp/bugfix4/logs/r11-final-verify.log`。
- 三位子代理各自独立全量亦为 1891 / 0（`r11-a-full-iso.log`、`r11-c-full-iso.log`、`r11-d2-final-full.log`）。
- spmod（dirty 版，提交前）：5,544,917 B，sha256 `A9D849628443371BC662CA9D6F5494EEC49C655A13F18F13AE924C34B9808FEC`。**提交后未重新打包**；装机前需在 e044014 上重打。

### 21.3 未做 / 残余（如实）
- **真机全部未验**。重点：`markCurrent→feedBridge→publishExternal` 现在在持锁下执行，AMLL 启用时首次会同步注册 MBean，持锁时长未量（已审计无死锁）；若真机 `stop()` 有可感卡顿先查这里。
- `AuthOutcome` 只包了 3 个 `streamUrl`，未推广到其余 ~30 个公开入口；`lastError` 仍是全局「最近一次请求」，UI 与 `probePlayability` 读它有同类理论竞态。
- `enrichPending` 仍是无代际 Set（未见害处，无专用用例）。`lyricsTriedForTest` 观察钩子未加（第 8 条用例证明门禁生效而非污染后果）。
- ID3v2.2 对照表：POPM/IPLS 帧体不同被丢弃；BUF/EQU/ETC/MLL/STC/REV/SLT/CRM 丢弃。
- 下载失败后索引条目不回滚（既有行为；`existingFile` 会清掉，不会误命中）。
- 新用例 `KugouApiStaleFlagTest` 依赖日志文案片段作拦截点，改文案需同步改用例（以前提断言失败报出，不会假绿）。

### 21.4 过程教训（并行子代理必须遵守，已写入第二阶段计划）
1. **主源集只写当下能编译的代码**：在途中间态（未声明符号、注释未闭合）会让所有人的构建失败，本轮发生 3 次。
2. **变异自检只在隔离副本做**：共享区变异遗留了两个窗口（19:02–19:05 M2、19:09–19:22 M1）。
3. 每个子代理独立 Gradle home + 独立 build（`-I isolate-build.gradle`）+ 独立 mutation-src；隔离 build 偶发增量产物损坏（class 文件缺失 → NoClassDefFoundError）清目录冷跑即恢复。
4. 红用例必须「可编译」（行为断言失败，而非引用不存在的符号）。
5. 单次工具调用 < 10 分钟；长构建用后台任务 + 轮询。

### 21.5 第二阶段（已调研、待用户确认）
计划草案：`.superpowers/sdd/phase2-md3-runtime/plan.md`。结论：Rust 边车与 MD3 `kugou_api_server` 模块一一对应（路由 208 ⊇ 159），**差距 100% 在 Kotlin 承接层**（MD3 `kugou_provider` 89 方法，插件仅接约 35 个）。Runtime 迁移：插件已依赖 spw-media-sdk 0.2.1 但仅用 Playback 做 MV；可迁项为 AudioAnalysis（频谱未接 UI）、Metadata（Id3/Flac 手写标签）、WebEngine（扫码登录）、Processing（转码）。
