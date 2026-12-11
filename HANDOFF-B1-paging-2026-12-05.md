# 批次进度 B1 — P2 分页两项（历史 bp 游标 / userPlaylists 翻页）

> 生成于 2026-12-05 03:15，**11:25 事故后恢复并更新**（经过见第十二节）。对应 worktree `F:/out_git/Slat_Player_Connect_Kugou_Plugin/Kugou_Lite_SPW-b1`，
> 分支 `feature/p2-paging-b1`，基底 **`27c2cd5`（main）**——11:09 从 main 重建；原基底 `a8f3fc8` 已并入 main，8 个文件与丢失前逐字节一致，未改一行代码。
> **状态（2026-12-06 01:50 更新，见第十六、十七、十八节）：分页两项 + 封面修复（4b/4c/4d）+ 写标签竞态修复 + 队列地址回填 + 播放栏缓冲胶囊（23:24 换成宿主玻璃版）+ 缓存文件改叫「曲名 - 歌手」（01:37 装机，旧缓存已改名 397 个）全部落盘，全量全绿（168 / 1239 / 0），新包 `e3a04a6e…` 已装机；还有 92 个旧命名文件等换队列 / 播到时自动改（第十八节）；仍未提交、未合并、未 push。常驻调试开关仍开着。**

---

## 一、完成表

| 任务 | 提交 | 修复 | 根因 | 测试类（用例数） |
|---|---|---|---|---|
| 19b 历史 bp 游标 | **待提交** | 播放历史只能看到第一页 → 按 `bp` 游标翻页 + 触底自动加载 | Kotlin 传的 `page`/`pagesize` 被边车 `handle_history`（`user.rs:1256`）丢弃，它只转发 userid/token/bp；UI 也只调一次 | `HistoryPagingTest`（18，新）、`ExploreApiTest`（7 → 16） |
| 19a userPlaylists 翻页 | **待提交** | 歌单超过 30 个时「我的音乐」只显示前 30 个 → 分页拉全 | `/user/playlist` 不传分页参数，边车默认 `pagesize=30`（`user.rs:1308`） | `UserPlaylistPagingTest`（35，新）；既有 6 类 60 项不红 |

### 改动文件（8 个，均在 b1 worktree）

| 线 | 文件 | 行数 | 说明 |
|---|---|---|---|
| 历史 | `sidecar/ExploreApi.kt` | 354 | 新增 `historyPage(bp)` / `parseHistoryPage` / `historyNextBp` / `groupHistoryDays`；`parseHistory` 委托新实现，签名不变 |
| 历史 | `ui/SquarePage.kt` | 419 | 仅 `HistoryPage()` 与 import；`SquarePage()` 函数体与 HEAD 逐字节一致 |
| 历史 | `ui/HistoryPaging.kt` | 105 | 新，纯逻辑：合并去重、翻页判定、footer 几何 |
| 历史 | `sidecar/ExploreApiTest.kt` | 254 | 7 → 16 用例 |
| 历史 | `ui/HistoryPagingTest.kt` | 223 | 新，18 用例 |
| 歌单 | `sidecar/KugouApi.kt` | 2445 | `userPlaylists()` 签名不变、内部循环拉全；新增 `userPlaylistPage`；`firstString`/`firstInt`/`firstLong`/`MY_FAVORITES_LIST_ID` 四处 private → internal |
| 歌单 | `sidecar/UserPlaylistPaging.kt` | 226 | 新，纯逻辑：解析、排序、续拉判定、去重、触顶判定 |
| 歌单 | `sidecar/UserPlaylistPagingTest.kt` | 642 | 新，35 用例 |

已跟踪 4 文件 +523 / −72；新文件 4 个。未改 UI 调用点（`BrowsePages.kt`、`PlaylistPickerSheet.kt` 自动受益）。未动 `sidecar/rust`、未重编 DLL。

---

## 二、测试基线

| 时点 | 类 / 项 / 失败 | 说明 |
|---|---|---|
| 批前 `1480379`（旧宿主） | 147 / 950 / 0 | DSH 提交说明；由第一次全量反推复核 |
| 01:55 第一次全量（旧宿主，修复轮前） | 149 / 1005 / 0 | `lead-b1-full1` |
| 02:39、02:46 第二、三次全量（新宿主） | 149 / 1012 / **8** | 8 项全在 `HostTargetsTest`(3) / `HostSaltAbiTest`(5)，见第三节 |
| 02:50 对照：干净 `1480379` + 新宿主 | 17 项中 **8 败** | 同样的 8 项，证明与本批无关 |
| 03:12 全量（`a8f3fc8` + 本批） | 150 / 1019 / 0 | `lead-b1-full4`，BUILD SUCCESSFUL in 1m 5s |
| **11:12 恢复后全量（`27c2cd5` main + 本批）** | **152 / 1028 / 0** | `lead-b1-restore-full1`，BUILD SUCCESSFUL in 2m 4s（新 worktree 冷编译） |

本批净增：+2 类、+62 用例（18 + 9 + 35）。`a8f3fc8` 基底为 148 / 957；现基底 `27c2cd5`（main）为 150 / 966（= 152 − 2 / 1028 − 62，与 `6b5c5a6` 提交说明一致）。

### 各测试类 XML（03:12 全量；11:12 恢复后全量里本批各类数字相同）

| 类 | tests | failures | errors |
|---|---|---|---|
| `ui.HistoryPagingTest` | 18 | 0 | 0 |
| `sidecar.ExploreApiTest` | 16 | 0 | 0 |
| `audit.Audit20261115ProbeTest` | 15 | 0 | 0 |
| `sidecar.UserPlaylistPagingTest` | 35 | 0 | 0 |
| `sidecar.PlaylistGidTest` / `PlaylistGroupTest` / `PlaylistSourceTest` / `FavoritesTest` | 5 / 6 / 8 / 4 | 0 | 0 |
| `ui.PlaylistPagingTest` / `ui.PlaylistPickerStateTest` | 16 / 21 | 0 | 0 |
| `host.HostTargetsTest` / `HostSaltAbiTest` / `SaltEntryNameTest` | 9 / 8 / 7 | 0 | 0 |

### 红绿证据

- 历史线：修复轮前 `red1`（34 跑 2 败，正是 A-1 / A-1b 两条新用例）；两次定向变异（`mut-a1`、`mut-a1b`）各 1 败；首轮用例靠「定向变异 → 红 → 还原 → sha1 核对 → 绿」补证，20/26 新用例观察到红。
- 歌单线：`p2plist-fix2-red` 断言级红（35 跑 5 败 = B-1 两条 + B-3 三条）。

---

## 三、环境事件：SPW 在批次中途被 Steam 更新

- `E:/steam/logs/content_log.txt`：`[2026-12-05 02:14:58] AppID 3009140 finished update, 1 mounted depots (BuildID 27144218)`。
- 宿主升级到 **1.20.0**：混淆类名与 SaltUI 签名全变，`app/ffmpeg-x64.dll` 换为新构建（sha256 `b84d89e4…`，130428457 字节）。
- 后果一：宿主反射测试 8 项变红。本批对 `host/` 零改动；干净 `1480379` 对照运行同样 8 败。
- 后果二：DSH 会话在 02:45:34 提交 `a8f3fc8 fix(host)`——1.20.0 把 @Composable 入口名改成 value-class 哈希后缀，插件 SaltUI 全部注入失败；该提交改 `HostSalt.kt` 与两个宿主测试、新增 `SaltEntryNameTest`。
- 本批处理：03:11 把 b1 基底快进到 `a8f3fc8`（与本批 8 个文件无重叠），重跑全量回到全绿并重新构建。**此前 02:45 的那个 spmod 不含宿主适配，已作废。**

---

## 四、代理编制、复查与修复轮

| 代理 | 角色 | 文件集 |
|---|---|---|
| impl-p2-history | 实现者 | `SquarePage.kt`（仅 `HistoryPage`）、`ExploreApi.kt`、`ExploreApiTest.kt`；新建 `HistoryPaging*.kt` |
| impl-p2-playlist | 实现者 | `KugouApi.kt`（仅 `userPlaylists` 及兄弟函数）；新建 `UserPlaylistPaging*.kt` |
| review-b1 | 只读复查（模板 C） | 不写文件、不跑 gradle；报告 `.dsh-import-tmp/review-b1.report.md` |

交叉复查结论与处理：

| 线 | 复查结论 | Important | 已修（含顺手改） | 延后（lead 裁决） |
|---|---|---|---|---|
| 历史 | 需修复 → 修掉 F-1 后可提交 | A-1 空页不判底（`songs` 空但带游标仍返回 `nextBp`，会无人值守打到 20 页上限；上游 MD3 有此守卫） | A-1；A-1b 无新增即停（lead 追加，覆盖 A-4 游标震荡）；F-1 首页回填去重归一；A-2 KDoc；A-5 恒真用例；A-6 弱断言；A-8 可点区域；A-9 effect key 加窗口高度；A-10 复用 `discoverSongKey` | A-3 `mergedTick` 写法（SearchPage 线上同款，多预取一页，真机后再定）；A-7 记账抽 reducer；A-10 footer 判定三份拷贝与多重排序；A-11 `HistoryPage` 数据类与 Composable 同名 |
| 歌单 | 可提交 | B-1 无「无新增即停」（上游若忽略 `page`，每次调用 20 个请求，有频控风险；`ArtistPaging.kt:49-52` 有实测教训） | B-1；B-2 触顶告警条件（另加「失败页不计页数」「`lastPageStalled`」防双报）；B-3 去重身份改 `type + listId`（自建歌单与其收藏副本同 gid 不再被并）；复制件删除（4 个成员放宽为 internal）；B-4 断言级红证据 | B-5 `MAX_PAGES` 借用 `FavoritePaging`；B-6 每页排序后再全局排序 |

lead 的合并裁决：两线独立复查 + 我逐项审读后放行；红线 R17 / R22 / R15 / R13 逐条通过。

---

## 五、行为变化（需知悉）

1. **播放历史**：滚到底自动加载下一页；失败保留已加载内容并显示「加载失败，点击重试」（不自动重试）。首页失败不再一律显示「还没有播放记录」：未登录 → 「需要登录酷狗账号」，其它 → 「加载失败，点击重试」。
2. **我的音乐**：歌单超过 30 个时全部显示（上限 20 页）。歌单很多时首屏要等 ⌈N ÷ 30⌉ 次串行请求；长按加歌单弹层同样，且会对每个自建歌单各发一次查询。
3. **日志**：新增 tag `history`（「播放历史第 N 页 → X 条（nextBp=…），新增 Y 条」）、`explore` 的翻页日志、`KugouApi` 的「用户歌单第 N 页 → X 条（累计 Y / 声明 Z）」。

---

## 六、构建产物

| 项 | 值 |
|---|---|
| spmod（当前） | `F:/out_git/Slat_Player_Connect_Kugou_Plugin/.dsh-import-tmp/b1-build/plugin-cn.spw.kugou.lite-0.3.0.spmod`（原件在 `Kugou_Lite_SPW-b1/build/libs/`，11:11:45 生成） |
| 大小 / sha256 | 3886304 字节 / `c5066a637ad76a42ccecdb6abe160906438984a79aedf19f21b2170bc82265ba` |
| build-info | `commit=27c2cd5e branch=feature/p2-paging-b1 state=dirty builtAt=2026-12-05 11:10` |
| 内容 | `27c2cd5`（main：含宿主 1.20.0 的结构性适配——dev25 / compose 1.13.0 / SaltUI 直接调用、标题栏按钮开关）+ 本批未提交改动。已核对包内含 `HistoryPagingKt`、`UserPlaylistPagingKt`、`ExploreApi$HistoryPage` 等本批类 |
| 已作废 | 03:11 的构建（3888155 字节，sha256 `776a0eee55767c671169eb7a76719e2e31472263c6f963a88c0bd39a1bb68796`，基底 `a8f3fc8`）已被新包取代，备份在归档时被覆盖，不再存在 |

安装按 R2：`close_spw.ps1` → 删除插件解压目录 → 拷入 spmod → `start_spw.ps1`。关于页会显示 `27c2cd5` 且 state 为 dirty，这是正常的（本批尚未提交）。

---

## 七、真机验证清单（本批只做到单测，以下均未真机验证）

日志位置：`%APPDATA%\Salt Player for Windows\workshop\data\cn.spw.kugou.lite\logs\kugou-lite.log`。

1. **播放历史滚到底**：每页日志的 `nextBp` 非空且逐页不同；到底后自然停止，请求总数不超过预期。
2. **历史第 2 页起失败**（断网）：已加载内容保留，出现「加载失败，点击重试」，点击后恢复，没有连环请求。
3. **首页失败三种文案**：需要登录 / 其它失败可点重试 / 真正的空历史。
4. **歌单超过 30 个的账号**：「我的音乐」数量等于真实数量；请求次数等于 ⌈N ÷ 30⌉，至多再加 1。
5. **同一账号打开长按弹层**：耗时可接受、歌单齐全。
6. **自建歌单多的账号**：弹层打开耗时、是否触发频控。

无法离线核实、只能真机确认的点：服务端真实游标键名是否落在 `bp`/`next_bp`/`nextBp`/`cursor` 之内；末页形态；游标是否逐页前进；`/user/playlist` 是否带 `data.total`；footer 几何判定在宿主页框里的表现。

---

## 八、新增踩坑（接 HANDOFF 的 1~5）

6. **两个会话共用一个工作树会互相破坏。** 对方 lead 会把「让它的全量编译不过」的文件挪走（未跟踪文件移到 `stash-*/`）或还原（已跟踪文件 `git checkout`），且不放回。对策：并行会话各用独立 worktree 与分支；实现者自行复制文件迁移并记录哈希；主工作树残留由 lead 按哈希核对后清理。
7. **模型服务端在「主会话 + 2 个并行代理」下频繁「请求繁忙」中断**（本批 4 次）。对策：从断点原位唤回（SendMessage）；实现者勤落盘、断点干净；lead 等待期间少发请求。
8. **宿主 SPW 会被 Steam 自动更新。** 本批 02:14:58 升到 1.20.0，宿主反射测试立刻变红，插件 SaltUI 注入整体失效。对策：全量突然只在宿主类变红时先查 `E:/steam/logs/content_log.txt`；用干净 HEAD 做对照运行；构建真机包前确认基底含最新宿主适配。
9. **带 `--tests` 的过滤运行会清掉 `build/test-results` 里其它全部 XML。** 实现者必须跑完立刻抄数字。
10. **`gradlew.bat` 在 WMI 启动下结尾固定输出「拒绝访问 ×2 + EXITCODE=1」**，与成败无关。看 `BUILD SUCCESSFUL/FAILED`；lead 的启动器直接给 `RESULT=`。
11. **同一工作树多个实现者并发跑 gradle 会互抢 build 目录。** 已预置带互斥锁的启动器 `.dsh-import-tmp/launch-test.ps1`（只接受 `--tests` 具体类，`-Repo` 指定 worktree）；lead 用 `lead-launch-full.ps1`。
12. **native 产物被 `.gitignore`。** 新 worktree 必须手工拷入 `src/main/resources/native/`（两个 dll + `verify_helper.exe`），首次构建加 `-x buildVerifyHelper`，否则触发冷 cargo 编译。
13. **PowerShell 数组字面量里逗号优先级高于 `+`**：`'a' + $x + 'b'` 必须加括号，或改用 `List[string].Add`。
14. **广场与历史同在 `SquarePage.kt`**，两条线不能并行。
15. **T1#3「每日推荐历史回看」已在 `DailyPage` 实现**（`BrowsePages.kt:457` 的「历史」Tab），剩余清单应核减。
16. **实现者的编辑工具在 Windows 上写出 CRLF。** `.gitattributes` 会在 `git add` 时归一为 LF；提交后核对入库 blob。
17. **lead 会话的工作目录落在会被清理的 worktree 里，目录一删命令行就整体失效。** 报错是 `spawn E:\Git\bin\bash.exe ENOENT`，极易误判成 Git 坏了。对策：命令结尾 `cd` 回稳定目录，或全程用 `git -C` / 绝对路径；真发生了，用写文件工具在该路径落一个占位文件把目录重建出来，命令行即恢复。
18. **未跟踪的交付物（批次 md）只放在 worktree 里就是单点。** 这次靠 `.dsh-import-tmp/b1-final/_snapshot-b1-worktree/` 里的全文副本原样找回。对策：批次 md 每次写完同步一份到仓库外的备份目录。
19. **统计行尾别用 `grep -c $'\r$'`**：Git Bash 下对纯 LF 文件也会报「每行都是 CRLF」（这次 10 个文件全中）。用 `tr -cd '\r' < 文件 | wc -c` 或 `git ls-files --eol`。

---

## 九、待用户决定

1. **提交与并回**：在 b1 上做两笔 R14 提交（历史 / 歌单）加一笔文档提交，再 ff 并回 **`main`**（b1 现从 main `27c2cd5` 拉出，可无冲突 ff；`feature/amll-interop` 等旧分支已被你合并清理，不存在了）。main 若又前进，先在 b1 rebase 并重跑全量。不 push。
2. **真机验证**：用第六节的 spmod 按第七节清单验证（装机需关 SPW，要你点头）。
3. ~~未推送 99 笔是否 push~~ **已消解**：11:08 核实本地 `main` 与 `origin/main` 同在 `27c2cd5`，历史积压已全部推送，未推送 0 笔。本批产生的提交按 R12 仍不自动 push。
4. **T1#3 是否从剩余清单核减。**
5. **`PlaylistPage` 登录失败显示成「暂无歌单」**：既有缺陷（`BrowsePages.kt:112-116`，「需要登录 / 加载失败」分支挂在 `list == null` 上，而 `userPlaylists()` 失败返回空列表），本批未改，是否立项。
6. **延后的 Minor**（A-3 / A-7 / A-10 其余 / A-11 / B-5 / B-6）是否排期。
7. **第二波是否继续**：广场滚动加载。
8. **b1 worktree 去留**（含未提交改动，建议提交并回后再删）。它已被误删过一次：提交并回前请不要再清理 `feature/p2-paging-b1` 分支与 `Kugou_Lite_SPW-b1` 目录。
9. **封面修复与写标签竞态修复的提交**（第十三、十四节）：建议各自单独成笔 `fix(playback)`，与分页两笔分开；是否随本批一起 ff 并回 main。
10. ~~预载下载完成后是否回填队列项地址~~ **已做**（用户 18:40 选「做第一步」）：`host/QueueBackfill.kt` + `PreloadScheduler.backfillQueuePaths()`，预载每下好一首回填一次；见第十七节「未载入歌曲」。用户同时明确**不做**占位音频与按播放模式预载（「那算了，都不做」），随机播放下的同类提示仍在。
11. **SPW 重启后插件不接管宿主恢复的队列**：切歌监听只在点开插件页后启动，恢复的队列里空占位的歌播不了、无封面无歌词。既有缺陷，是否立项。（缓冲条也受它影响：重启后没点过歌之前缓冲条不会出现。）
12. **单元测试写线上插件日志**：只写日志，不影响播放，但会污染真机日志。是否让测试改用独立日志文件。
13. **删除 `.dsh-import-tmp/host-120-classes/`**（宿主 1.20.0 全量解包，约 300 MB，仓库外）：**先别删**——第十七节的 Salt UI 符号核对（`.dsh-import-tmp/salt-abi-check.py`）与 `material()` 字节码核对都在用它；结论都写进了本文件与代码注释，缓冲条提交并回后可删，`javap/*.txt` 文本转储很小可留。
14. **酷狗风控提示**：`/song/url` 返回「本次请求需要验证」（`needsLoginBody`：errcode 20028 / error_code 20017、20018 / HTTP 502）时插件显示成「登录已失效」，实际是要在官方客户端过验证码（用户 19:0x 实测，过完即恢复）。是否把两种情况分开提示、并把上游回复原文记入日志（需确认日志里不含 token）。
15. **封面修复里 2.5 秒「等待宿主应用队列项」的上限**是否压到约 600ms（`CoverRefreshWaiter`）；压短后要复跑 `CoverRefreshWaiterTest`。
16. **`File.renameTo` 的同类回退写法**（踩坑 25）：`NativeLibExtractor`、`FollowStore`、`StorageMover` 未改，是否另立一笔。
17. **缓冲胶囊的样式与位置**（第十七节）：23:24 换成宿主玻璃版，背景**已实测真的模糊**（截图里胶囊后面的开关变成模糊色块），光带贴边、不乱飘。还等你看两样：去掉乳白之后只剩玻璃本身色调的样子能不能接受；位置（浮在播放栏上沿靠右，下沿与播放栏重叠 4dp）合不合适。你确认后我把常驻调试开关关掉重新装机。
18. **测试依赖新增 Skiko 运行时**（`ui-skiko-desktop` + `skiko-awt-runtime-all`，仅 `testImplementation`，不进插件包）：为离屏像素测试而加，是否接受。
19. **胶囊的玻璃与播放栏共用**：宿主没给播放栏开玻璃时（播放栏切回经典样式、或关掉「背景效果」），胶囊退回半透明底色，与播放栏保持一致。另一个选择是改读「内容层来源」那个 Local——它在任何样式下都有，但没被提供时读它会抛（组合期抛 = 宿主进程终止），我没有走。要不要维持现在的做法（建议维持）。
20. **缓存改名后剩下的 92 个旧命名文件**（第十八节）：30 个被宿主恢复的队列引用着，换队列后 3 秒自动改；62 个没有内嵌标签，播到才改。要不要对没标签的走接口查曲名歌手一次性改完——我建议不要（启动期连发接口有频控风险），让它们播到自然改。
21. **`cover-cache` 里 2045 个旧缩略图**（约 25MB）只能等浏览到才改成歌名。要不要升级时直接清掉（按需重下）。
22. **歌手分隔符两种写法并存**：按内嵌标签改名的用 `／`（标签原文如此），播放时收编与新下载用接口的 `、`。要不要统一成接口写法（要统一得重读标签或查接口，我建议先不动）。
23. **缓存改名的提交**（第十八节）：建议第 8 笔 `feat(cache)`；是否随本批一起 ff 并回 main。

---

## 十、lead 裁决清单（错了可撤）

| # | 裁决 | 代价 |
|---|---|---|
| 1 | 本批取 P2「历史 + 歌单」，广场放第二波 | 广场晚一批 |
| 2 | 迁到独立 worktree（用户裁决），实现者各自复制文件迁移 | 冷编译多几分钟；多一步 ff 合并 |
| 3 | 不动 `sidecar/rust`、不重编 DLL（`bp` 转发已存在） | 游标键名只能按上游多候选口径防御式提取，待真机 |
| 4 | `PlaylistPage` 的 `list == null` 缺陷本批不改 | 该显示问题继续存在 |
| 5 | 歌单线复制件不保留：4 个成员 private → internal | `KugouApi.kt` 多 4 行可见性改动 |
| 6 | A-1、B-1 构建前必修；A-1b、F-1 同批修 | 各多一轮修复 |
| 7 | A-3 `mergedTick` 写法保持不动 | 每次触底多预取一页，真机后再定 |
| 8 | 首页失败文案变化保留 | 边车未就绪进历史页时需手动点一次重试 |
| 9 | B-3 去重身份改 `type + listId`；B-2 两处额外改动保留 | 无 |
| 10 | 基底快进到 `a8f3fc8` 后重新构建（否则 spmod 在 1.20.0 上 SaltUI 注入失败） | 02:45 的构建作废 |

---

## 十一、下一批起点

- 先完成第九节的 1（提交并回），再开第二波。
- **第二波：P2 广场滚动加载**——`SquarePage()` 现为手动「加载更多」按钮（`SquarePage.kt` 广场段），改成触底自动加载；顺带处理切 Tab 时迟到响应、失败静默。文件：`SquarePage.kt`（仅 `SquarePage()`）、`SquareApi.kt`、新建纯逻辑与测试。在 b1 worktree 内进行。
- 可并行的搭档（文件集互斥）需另行核实：T1#4 新歌速递完整页，或 P2 其余（专辑链路统一 / 常量上调 / FM 兜底）。

---

## 十二、事故与恢复（2026-12-05 10:57–11:25）

**发生了什么**：你清理不需要的分支时，b1 worktree 目录与分支 `feature/p2-paging-b1` 被一并删除，本批**未提交的改动从磁盘消失**，未跟踪的批次 md 随之丢失。lead 的命令行同时失效（`spawn E:\Git\bin\bash.exe ENOENT`）——根因不是 Git 坏了，而是 lead 会话的工作目录正是被删的 b1 目录；用写文件工具把目录重建后恢复。

**期间仓库的变化**（非本批造成，已逐项核对）：

- 全部功能分支被并入 `main`，现 `main` = `27c2cd5`，工作树干净；`origin/main` 同在 `27c2cd5`。
- 仓库只剩 `main` 一个分支、一个工作树。
- `a8f3fc8..main` 共 9 笔提交（宿主 1.20.0 结构性适配、标题栏按钮开关、token 刷新合并），改动 15 个文件，**没有一个**是本批的 4 个已跟踪文件或 `HANDOFF-2026-12-migration.md`；全树也没有新增对旧 `ExploreApi.history(` 的调用。

**备份核对**（`.dsh-import-tmp/b1-final/`，仓库外，全部完好）：

| 备份 | 内容 | 核对结果 |
|---|---|---|
| `history/`、`playlist/` | 8 个终稿文件，按仓库相对路径存放 | 行数 354 / 254 / 105 / 223 / 419 / 2445 / 226 / 642，恢复后逐字节比对一致 |
| `_snapshot-b1-worktree/` | 丢失前的 HEAD、status、已跟踪文件补丁、批次 md 全文（189 行） | status 与恢复后一致；HANDOFF T3 行与批次 md 由此原样找回 |

**恢复步骤**（11:08–11:12）：

1. 核实现状（见上）。
2. `git worktree add -b feature/p2-paging-b1 <同路径> main`；拷入 `src/main/resources/native/` 3 件。
3. 8 个文件按字节回填。基底里这 4 个已跟踪文件与 `a8f3fc8` 相同，所以直接覆盖等价于无冲突的三方合并，**未改一行代码**。HANDOFF 第三节 T3 行用快照补丁 `git apply --include` 重放；批次 md 从快照复制。
4. 验收：status 为 5 改 + 5 新、+524 / −73，与丢失前一致；10 个文件全是 LF（R13）。
5. 新基底重跑全量：**152 / 1028 / 0**；spmod 重建并核对包内类。

**恢复过程中的一次二次失误**（lead）：归档旧 spmod 时 `mv -p` 在本机 Git Bash 不被支持，移动失败后紧跟的拷贝把 03:11 的旧包覆盖了。该包基底已过期、已被新包取代，大小与 sha256 留在第六节，无实际损失，但它不可恢复。

**净结果**：零代码差异；损失的只有时间。

---

## 附：相关文件

- 实现报告：`.dsh-import-tmp/impl-p2-history.report.md`、`.dsh-import-tmp/impl-p2-playlist.report.md`
- 复查报告：`.dsh-import-tmp/review-b1.report.md`
- 终稿副本：`.dsh-import-tmp/b1-final/{history,playlist}/`
- 丢失前快照（恢复依据）：`.dsh-import-tmp/b1-final/_snapshot-b1-worktree/`
- 账本：`.superpowers/sdd/g3-plan/progress.md`（git 忽略）
- 全量日志：`.dsh-import-tmp/lead-b1-full{1,2,3,4}.log`、`.dsh-import-tmp/lead-b1-restore-full1.log`

---

## 十三、封面修复（计划外；用户 11:42 报「宿主收不到当前曲目的封面」，13:12 追加「有封面还重读、多一次切歌动画」）

> 与分页无关，但改在同一个 b1 工作树里，**同样未提交**。实现者单一（原位唤回 10 余次），lead 负责反汇编宿主取证与验收。

### 症状与根因（宿主 1.20.0，反汇编 `app/ffmpeg-x64.dll` 查实）

- 插件给宿主补上队列项地址靠 `updateMediaItems`，它是**异步排队命令**。旧实现补完立刻重读封面，抢在命令处理前读到的还是空占位 → 占位永久停留（快速连切必现，单独切歌正常）。
- 宿主 `onPlayerSet$1.onLoaded(item)`：`managed = sourceSwitchObserver.onLoaded(item)`；协程体 `applyReplayGain; if (managed) return; updateImageBitmap(item); updateJMTC(item)`。**托管加载不读封面**。插件重建音源（`setPlaybackAudioSource` → `MusicVideoAudioSwitcher.select`）的三个子路径键都匹配 `pendingSource`/`activeSource`，全是托管加载。
- 宿主内 `refreshCurrentCover` 的调用方只有 `PlaybackController`（给插件用）和 `RepoService$rereadTracks`。它每次执行都经 `PlaybackMonitorKt.updateImageBitmap` → `mutableImageBitmap.tryEmit(PlaybackCoverContent)` 向 UI 发一条新内容，**UI 因此播一次切歌过渡动画**。
- `updateImageBitmap` 读不到图把 `PlaybackService.imageBitmapOwner`（private volatile）置 null，读到时非空 → 「宿主有没有封面」可经反射读（`getService$Voxzen_composeApp()` → 字段）。

### 轮次

| 轮 | 做法 | 结果 |
|---|---|---|
| 1（12:08） | 按时间窗口决定「要不要重读」 | 被用户手动复现推翻（别怕变老）：请求了重读但宿主仍是占位 |
| 2（12:55） | `CoverRefreshGate`：等宿主应用队列项再重读；读地址走 WorkshopApi | 真机每次等满 2.5 s（地址读法在真机上永远不匹配） |
| 3（13:08） | 改读宿主队列状态 `(id, path)`；新增 `CoverRefreshWaiter` | 等待 99–113 ms，封面都能出来；**已装机 `6c5baef9…`**。用户反馈：几乎每次切歌都重读，多一次动画 |
| 4（13:25） | 探针：宿主已有封面就不重读；重建前先等宿主应用 | lead 验收时发现前提错误：重建是托管加载，宿主不会自读；探针会白等 1.2 s，且可能把上一首的封面当成「已有」永不重读 |
| 4b（13:51） | 重建路径改为**重建后由插件直接重读**；探针只用于「地址原本有效」的普通切歌；探针截止 1200 → 600 ms；没有封面可重读就不等 | 单测全绿（Policy 23 / Plan 7 / Gate 12 / Waiter 7 / TrackStart 8 / QueueIndex 10）。**未构建** |
| 4c / 4d（14:05 派出，进行中） | 见第十五节 | — |

新增/改动文件（`src/main/kotlin/cn/spw/kugou/lite/host/`）：`CoverRefreshPolicy.kt`（改）、`PlaybackBridge.kt`（改，仅 `rebindCurrent` 一带与新增私有函数）、`TrackWatcher.kt`（相对 HEAD 仅 `readIdentityFromQueueState()` private → internal 一行）、新增 `CoverRefreshGate.kt`、`CoverRefreshWaiter.kt`、`CoverEnsurePlan.kt`；测试 `CoverRefreshPolicyTest`（改）、新增 `CoverRefreshGateTest`、`CoverRefreshWaiterTest`、`CoverEnsurePlanTest`。

### 接手时必须知道的三条

1. **4c 是装机前置条件。** 4b 里「文件有没有封面」用的是 `Id3CoverWriter.hasApicFrame`，它只认 ID3 头，对 FLAC 恒为 false → 无损在空占位重建路径上封面永远占位。这是 lead 第四轮规格的错，不是实现偏差。
2. **4d 的快照不能省。** `rebindCurrent` 里的「切歌时这一项的地址」实际是执行时才读 `lastQueuedPath`，后台补齐线程可能已抢先登记成有效地址 → 误判「宿主已加载」只补 play → 静音（全日志 226 次只补 play 里出现 1 次：夏空 13:53:30）。第十四节的每文件锁加上后这个竞态会从偶发变成必现。
3. **真机判据**（日志行）：普通切歌 → `宿主已有封面，无需重读「X」（约 400 ms）`，极少 `封面兜底重读`；空占位重建 → `等待宿主应用队列项 ~100 ms` → `已重建音频源并播放` → `重建音源后重读封面「X」`，之后不应再出现「宿主已有封面」；无封面帧的歌没有任何封面日志；不应出现 `读不到宿主封面状态`；目视无多余动画。若出现 `补 play 无效，改为重建音源`，说明兜底触发，请把那段日志交给 lead。

---

## 十四、「夏空不能播放」：写标签竞态删缓存文件（用户 13:54 报，既有缺陷）

### 事实

- 缓存文件此刻完好（ffmpeg 完整解码 175 s）。lead 中途一度判断「文件损坏」，是误判：文件尾的 `invalid sync code` 是酷狗源文件自带的，能正常播的歌也有。
- 根因：用户切到一首**正被后台补齐线程下载**的 FLAC。下载落盘后，下载持有者与等待方（`awaitPeerDownload` 返回后同样调 `ensureMetadata`）及预载线程同时进入 `FlacTagWriter.writeTags`。该方法无锁、所有线程共用固定临时名 `<名>.flactmp`、rename 失败时回退 `file.delete()`（Windows 上宿主正打开目标时 rename 必失败）→ **刚下好的文件被删**，宿主加载失败。12 秒后下一轮补齐重新下载。
- 证据：`元数据写回失败（rename）` 今天 7 次（13:16:24 / 13:16:33 / 13:17:06 / 13:19:12 / 13:20:24 / 13:53:30 ×2），每次紧跟同一文件一次成功写入，随后同一文件被重新下载。
- 与封面修复无关：下载路径 11-28 已按「每线程独立 `.part`、绝不删对端文件」加固过，写标签这条路漏了。今天用户在 FM 里连切新下载的大 FLAC，反复踩中窗口。
- 次要：同一次里启动判定也误选了「只补 play」（见第十三节第 2 条）。

### 修复（14:05 派给新实现者，进行中）

`AudioCache.ensureMetadata` 每文件一把锁（FLAC 标签、MP3 封面、`.lrc` 都罩住，锁顺序文件锁在外）；`FlacTagWriter.writeTags` 临时文件名每次唯一、收尾复查目标、**rename 失败绝不删除完好的目标**、任何路径不留 `.flactmp`；审计全部写标签调用点。

---

## 十五、进行中的三项（14:11 快照；已于 15:05 由新会话接手做完，结果见第十六节）

两位实现者并行，文件集不相交：

| 任务 | 实现者 | 范围 | 状态 |
|---|---|---|---|
| 4c FLAC 封面判定 | 封面实现者 | 新增 `sidecar/EmbeddedCover.kt` + 测试；改 `host/PlaybackBridge.kt`、`host/TrackWatcher.kt` | 进行中 |
| 4d 启动判定快照 + 兜底升级重建 | 封面实现者（4c 之后） | `host/PlaybackBridge.kt`、`host/TrackWatcher.kt`、`host/TrackStartPolicy.kt` + 测试 | 进行中 |
| A 写标签竞态 | 新实现者 | `sidecar/AudioCache.kt`、`sidecar/FlacTagWriter.kt`、必要时 `sidecar/Id3CoverWriter.kt` + `sidecar` 测试 | 进行中 |

报告位置：`.dsh-import-tmp/impl-cover-refresh.report.md`（封面，第 9–12 节）、`.dsh-import-tmp/impl-tagwrite-race.report.md`（写标签竞态）。

**接手步骤**：

1. 先 `git -C <b1> status` 看落盘，再读上面两份报告，确认三项都已完成并各自 `--tests` 全绿。若实现者中断，用其 agentId 原位唤回，不要另起实现者重做同一任务。
2. lead 验收要点：4c 的 FLAC 判定必须**遍历块链**找 PICTURE（真机文件里 PICTURE 在末尾，不能只看位置）；4d 的 `hadValidPath` 与 `coverAction` 必须同源于快照，兜底升级不能复用 `ensurePlaying`（3 秒冷却已被占用）且不递归排延迟补 play；A 的任何路径不得 `delete` 完好目标，`.flactmp` 后缀仍以 `.flactmp` 结尾（启动清扫按此匹配）。R13 全部 LF，工作树不得出现上表以外的文件。
3. lead 全量：`powershell -NoProfile -ExecutionPolicy Bypass -File F:/out_git/Slat_Player_Connect_Kugou_Plugin/.dsh-import-tmp/lead-launch-full.ps1 -Name lead-cover-full4`，短轮询日志末行 `RESULT=`，从 `build/test-results/test/*.xml` 抄类数/用例数/失败数。产物复制到 `.dsh-import-tmp/b1-cover-build/` 并记 sha256。
4. 装机：`powershell -NoProfile -ExecutionPolicy Bypass -File F:/out_git/Slat_Player_Connect_Kugou_Plugin/.dsh-import-tmp/install_kugou_lite_b1.ps1 -BuildLog <上面那份 log>`（直接运行，不要放进 WMI 启动的 cmd）。会关闭并重启 SPW。
5. 真机：需要用户从酷狗插件页点歌（切歌监听只在点开插件页后启动）。按第十三节判据看日志；再做脚本快速连切 + SMTC 对图（`.dsh-import-tmp/smtc-verify.sh`）；重点复现「切到正在下载的歌」：日志不应再有 `元数据写回失败（rename）`，该首要能起播。
6. 全绿后回到第九节的提交计划：封面修复与写标签竞态各自单独成笔（`fix(playback)`），不与分页混笔。

**线上现状**：装机仍是第三轮包 `6c5baef9…`（13:08），含「多余重读动画」与写标签竞态；工作树里的 4b/4c/4d/A 都还没进包。SPW 在 13:54:25 之后被关闭，原因未知（日志正常结束，未见崩溃痕迹）。

**本会话新增踩坑**（接第八节）：

20. **字节截断会把整段输出变成乱码**：Git Bash 下 `cut -c` / `grep -a` 碰到多字节字符截半，工具链会把整段输出按 GBK 解码。读日志用 python 按字符截断（`sys.stdout` 包成 UTF-8），不要用 `cut -c`。
21. **日志没有日期**：按行号定位，不要按时间过滤（会带出前几天同一时刻的行）。单测会往线上日志写「切歌监听已启动/已停止」成对行，`watcher_state.py` 负责过滤。
22. **缓存命中会更新 mtime**（`touchLastUsed`，LRU 续命），文件 mtime 不等于下载/写标签时间；被删后 15 秒内重建的文件经 NTFS 隧道保留原 CreationTime。
23. **判断「文件是否损坏」要对照**：同一检查跑一遍已知能播的文件，否则会把源文件自带的尾部数据当成损坏。

---

## 十六、新会话接手执行结果（2026-12-05 14:25–15:05）

原实现者随上一会话结束而不可唤回，三项由本会话 lead 亲自接手。改动全部留在 b1 工作树，**未做任何 git 写操作**。

### 接手时的现场

| 项 | 现场核实结果 |
|---|---|
| 4c | 停在变异测试中途：最后一轮 `cover-j5-mut1` 按预期 2 败之后**没还原**，`EmbeddedCover.kt:89` 留着 `// MUT1：只看带 last 标志的那一块`。其余 10 个封面文件 sha1 与实现者报告 10.4 节一致 |
| 4d | 零落盘（`TrackStartPolicy.kt`、`TrackStartPolicyTest.kt` 未改），报告没有第 11 节 |
| 写标签竞态 | 零落盘、无报告；只有 `.dsh-import-tmp/tagwrite-probe/RenameProbe{,2,3}.java` 三个探针 |

### 做了什么

**4c（FLAC 封面判定）**
- 还原变异：遍历块链，任一块是 PICTURE 且完整即判有封面。
- 接线：`PlaybackBridge.rebindCurrent` 的 `coverRefreshable` 改用 `EmbeddedCover.hasEmbeddedCover`。
- **未改** `TrackWatcher.backfillMetadata` 那处 `hasApicFrame`：FLAC 走进 `ensureMetadata` 会顺带刷新 `LyricsRegistry.putMeta`，改成提前返回会丢掉这步刷新。

**4d（启动判定快照 + 兜底升级重建）**
- `TrackWatcher.pollOnce` 在「检测到切歌」之后、补元数据 / 下载**之前**读一次宿主队列状态 `(id, path)`，定格为 `SwitchPathSnapshot`，作为参数传给 `rebindCurrent`。
- `pathBeforeRebind(snapshot, trackId, registeredPath)`：快照是当前曲目的就用快照，否则退回 `lastQueuedPath`（旧做法）。`hadValidPath` 与 `coverAction` 都只用它的返回值。
- 误判成立时打一条 `切歌时「X」还是空占位（事后才登记了地址），按重建处理`。
- `decideDelayedPlay`：延迟补 play 到点后 PLAY / REBUILD / SKIP 三选一。**只补 play 路径的最后一次**、宿主明确 `isPlaying == false` 时升级为重建音源（日志 `补 play 无效，改为重建音源「X」`，WARN 级）。状态未知（null）仍只补 play；已重建过的不重复。
- 兜底重建直接执行，不走 `ensurePlaying`（它的 3 秒冷却已被占用），也不再排延迟补 play。
- `rebindCurrent` 由 public 收为 internal（唯一调用方是 `TrackWatcher`；`SwitchPathSnapshot` 是 internal 类型）。

**写标签竞态**
- 新增 `sidecar/MetadataFileLock.kt`：每文件一把可重入锁。`AudioCache.ensureMetadata` 在外层持锁（罩住 FLAC 标签、MP3 封面、`.lrc`），`FlacTagWriter.writeTags` 与 `Id3CoverWriter.writeCover` 各自也持同一把锁。锁顺序：文件锁在外，`.lrc` 写入锁在内，内层不再拿文件锁。
- `FlacTagWriter.writeTags`：临时文件名每次唯一（`<名>.<线程 id>-<纳秒>.flactmp`，后缀仍以 `.flactmp` 结尾）；改名失败**不删目标**，改为复查目标（已是想要的内容就算成功，否则如实报失败）；`finally` 清临时文件，任何路径不留 `.flactmp`。
- **改名改用 `java.nio.file.Files.move(REPLACE_EXISTING)`**（抽成 `replaceByMove`），见下方「新发现」第 2 条。`.lrc` 的 `atomicWriteText` 也优先用它，失败才走旧的「删目标再改名」回退（歌词可再生，保留回退无害）。
- 下载收尾 `finalizeDownload` 未动：那条路上目标要么不存在、要么已校验为损坏。

### 红绿证据

| 轮 | Name | 结果 |
|---|---|---|
| 4c | `cover-k6-green` | 7 类 / 77 项 / 0 失败 |
| 4d 红 | `cover-l8-red` | `TrackStartPolicyTest` 19 跑 3 败（占位实现 = 旧行为） |
| 4d 绿 | `cover-l9-green` | Policy 19 / 23，0 失败 |
| 4d 接线 | `cover-l11-wire` | 5 类 / 66 项 / 0 失败 |
| A 红 | `tag-a1-red` | `TagWriteRaceTest` 5 跑 4 败（旧实现 + 行为中立的测试钩子） |
| A 绿 | `tag-a4-green` | 6 类 / 34 项 / 0 失败 |
| **全量** | **`lead-b1-full5`** | **157 类 / 1098 项 / 0 失败 / 0 错误**，BUILD SUCCESSFUL in 1m 9s |

本批相对 11:12 基线净增：+5 类（`EmbeddedCoverTest` 10、`TagWriteRaceTest` 5、`CoverEnsurePlanTest` 7、`CoverRefreshGateTest` 12、`CoverRefreshWaiterTest` 7）、`CoverRefreshPolicyTest` +18、`TrackStartPolicyTest` +11。

### 产物与装机

| 项 | 值 |
|---|---|
| spmod | `.dsh-import-tmp/b1-cover-build/plugin-cn.spw.kugou.lite-0.3.0.spmod`（原件 `Kugou_Lite_SPW-b1/build/libs/`，14:57:45 生成） |
| 大小 / sha256 | 3919377 字节 / `a4abdb88d83adb4008d7f728bad126d18a4c301f31eca914e515662ab1462158` |
| build-info | `commit=27c2cd5e branch=feature/p2-paging-b1 state=dirty builtAt=2026-12-05 14:57` |
| 内容 | `27c2cd5` + 分页两项 + 封面修复 4b/4c/4d + 写标签竞态修复 |
| 旧包备份 | `.dsh-import-tmp/b1-cover-build/plugin-cn.spw.kugou.lite-0.3.0.round3-6c5baef9.spmod`（第三轮，线上 13:08–15:00 的那个） |
| 装机 | 15:00 完成。**安装时 SPW 未在运行**，没有关任何东西；脚本装完启动了 SPW |
| 启动确认 | 日志 15:00:08 `=== start 完成 ===`，15:00:23 页面替换、标题栏、侧栏注入均注册成功 |

### 新发现

1. **SPW 在 13:53:11 是 JVM 崩溃退出的**，不是「原因未知、未见崩溃痕迹」。证据：`%APPDATA%\Salt Player for Windows\workshop\plugins\jvm-crash-session.properties`（首行 `#Sat Dec 05 13:53:11 CST 2026`，`candidate.0=…\hs_err_pid25404.log`）。那是宿主崩溃报告器写的会话记录，不是崩溃原因；`hs_err_pid25404.log` 的两个候选路径（SPW 安装目录、`%LOCALAPPDATA%\Temp`）现在都不存在，崩溃帧查不到。时间点落在写标签竞态反复删文件的时段（13:53:30 夏空那次），**是否相关未知**。
2. **本机 JDK 25（GraalVM 25.0.3）上 `File.renameTo` 覆盖已存在的目标一律返回 false**，与文件名、句柄无关（探针 `.dsh-import-tmp/tagwrite-probe2/RenameName.java`：三种临时名全部 false；`Files.move(REPLACE_EXISTING)` 全部成功）。所以旧 `writeTags` **平时每一次**都在走「改名失败 → `file.delete()` → 再改名」。`RenameProbe3` 进一步实测：目标被 NIO 通道 / `FileChannel` 占着时，`Files.move` 被拒而 `delete` **成功**——这正是事故里完好的缓存被删掉的机制。
3. 启动时 `缓存容量 5GB：LRU 淘汰 252 个文件`（音频 252 个含随附歌词）。容量达标后的正常淘汰，记一笔备查。

### 真机验证判据（在第十三节第 3 条基础上增补）

- 快照生效：`检测到切歌` 之后若出现 `切歌时「X」还是空占位（事后才登记了地址），按重建处理`，随后应是 `已重建音频源并播放`，不是 `只补 play`。
- 兜底升级：`补 play 无效，改为重建音源「X」` 应极少出现；出现了说明快照没覆盖到的情形，请把那段日志交出来。
- 写标签：不应再有 `元数据写回失败（rename）：`（旧措辞）。新措辞 `元数据写回失败（改名被拒，目标文件保持原样；宿主可能正开着它）：` 出现是**无害**的（文件没被动，下次补），但请记下出现的频率。
- 重点复现「切到正在下载的歌」：该首要能起播，缓存目录里该文件一直在、没有变小或消失，没有 `*.flactmp` 残留。

### 提交建议（待你确认后执行）

四笔，按 R14 中文格式，均在 b1 上，然后 ff 并回 `main`，不 push：

| # | 范围 | 文件 |
|---|---|---|
| 1 | 历史 bp 游标 | `ExploreApi.kt`、`SquarePage.kt`、`HistoryPaging.kt` 及两份测试 |
| 2 | userPlaylists 翻页 | `KugouApi.kt`、`UserPlaylistPaging.kt` 及测试 |
| 3 | `fix(playback)` 封面修复（含 4d） | `host/Cover*.kt`、`CoverEnsurePlan.kt`、`PlaybackBridge.kt`、`TrackWatcher.kt`、`TrackStartPolicy.kt`、`sidecar/EmbeddedCover.kt` 及测试 |
| 4 | `fix(cache)` 写标签竞态 | `sidecar/AudioCache.kt`、`FlacTagWriter.kt`、`Id3CoverWriter.kt`、`MetadataFileLock.kt`、`TagWriteRaceTest.kt` |
| 5 | 文档 | 两份 HANDOFF |

`PlaybackBridge.kt` 同时含封面修复与 4d 的改动，两者都在第 3 笔，不需要拆。

### 本会话新增踩坑（接第八节）

24. **接手中断的实现者，先查变异残留**：最后一轮若是 `*-mut*`，代码里可能还留着故意改坏的实现。核对实现者报告里的 sha1 表，对不上的文件逐行看 `MUT` 标记。
25. **别信 `File.renameTo` 的返回语义**：本机 JDK 25 上覆盖已存在的目标恒为 false。任何「改名失败就删目标再改名」的回退，在这台机器上等于每次都删。全仓还有同类写法：`NativeLibExtractor`、`FollowStore`、`StorageMover`（未改，不在本批范围）。
26. **日志按时间筛行时要带上日期判断的失败模式**：日志行没有日期，`'15:00:00' <= '23:55:05'` 会把前几天深夜的行全带出来。直接取末尾 N 行更稳。

---

## 十七、播放栏缓冲条（用户 15:10 新增需求；23:24 装机宿主玻璃版，样式等你确认）

**需求**（用户原话与确认）：当前歌曲卡住时显示，「切歌后不出声」和「播到一半停住」都算；位置在宿主底部播放栏。显示方案：下载时显示真实百分比，等宿主时光带沿胶囊边缘跑，不卡时消失。

**样式与行为是按用户一路反馈改过来的**：

1. 细线叠在进度线上（16:45 装）→ 17:05「我看不到啊，先常驻显示进度条」→ 加常驻调试开关。
2. 「等歌曲有声音了才显示」→ 进度条组件没开始播放时高度为 0，胶囊改用 `requiredSize`。
3. 「点击了一首歌不会显示」→ 点歌流程不经过轮询，加 `BufferIndicator.begin / end / download`。
4. 「切歌为什么没有真实百分比」→ 等「别人」下载的那条路原来没有进度，加下载进度登记表。
5. 用户给了示例 HTML（亚克力加载胶囊 148×44）→ 改成胶囊样式。
6. 「Salt Player 不是有亚克力吗」→ 先试 `Modifier.glass(rememberGlassSource())`，用户反馈「乱飘，而且背景没有真的模糊，能不能把乳白这些颜色全去掉，让宿主自绘」→ 20:09 那版：底交给宿主 `Modifier.material()`，不画乳白 / 边框 / 高光 / 投影；光带改为虚线沿边缘跑；文字色跟随宿主主题。用户：「没有模糊」。
7. **现在这版（23:24 装机）**：查清 `material()` 跟的是宿主「壁纸材质」设置（按截图推断用户没开，读不到设置原文），宿主的亚克力其实是 `Modifier.glass()` 那一套。胶囊改为**与播放栏共用同一块玻璃来源**：从播放栏自己的字节码里反查它读哪个 Local、调持有者的哪个方法（见下面「宿主玻璃」）。光带、文字不变。

### 实现

| 文件 | 要点 |
|---|---|
| `host/BufferDetector.kt`（新） | 纯判定 `onPoll / onDownload / onDownloadEnd / reset` → `BufferShow.{None, Downloading(f), Waiting}`；`BufferDetectorTest` 16 项 |
| `host/BufferBarInjection.kt`（新） | `BufferIndicator`（快照状态：`begin(trackId)` 定时器 800ms 后显示等待、`download(trackId, fraction)`、`end(trackId)` 留一个宽限期、`poll(...)`、`clear()`）与注入：`replaceComposable` 挂 `MiniTimeSeekbar`，Hook 内容先原样画宿主进度条，`show != None` 时叠 `BufferCapsule`（`requiredSize(148dp, 44dp)`，`TopEnd` 对齐，右移 16dp、上移 40dp = 下沿压住播放栏上沿 4dp） |
| `ui/BufferCapsule.kt`（新） | 胶囊本体。底 = `Modifier.glass(来源, 形状, SaltTheme.glassEffect).clip(形状)`，来源来自 `miniPlayerGlassSource()`；拿不到宿主玻璃时退回 `SaltTheme.colors.background` × 0.55；左侧呼吸圆点 + 「加载中」+ 右侧百分比 / 三个跳动点；`drawCapsuleEdge` 画边缘细环（轨道线 + 亮线） |
| `ui/CapsuleMotion.kt`（新） | 纯动画函数：`capsuleDotScale / capsuleDotAlpha`（1100ms）、`capsuleSpinDegrees / capsuleTravel`（1300ms 一圈）、`capsuleDotBlink / capsuleDotLift`（1200ms，依次延后 160ms）、`capsulePercent`；`CapsuleMotionTest` 8 项（浮点用 `assertClose`） |
| `host/TrackWatcher.kt` | 每轮轮询 `BufferIndicator.poll`（距切歌时间取 `lastBoundAt`，播放位置取 `sampleProgress` 的采样值，`isPlaying` 走 `WorkshopApi.playback.isPlaying()`）；切歌慢路径 `begin` → `ensureLocal(…, onProgress)` → `end`；非酷狗曲目与 `stop()` 时 `clear()` |
| `ui/BrowsePages.kt` | `playSongsFromQueue`：`begin(pickedTrackId)` → 取流 / `ensureLocal(onProgress)` → `finally { end }`；失败 `clear()` |
| `sidecar/AudioCache.kt` | `ensureLocal / download / awaitPeerDownload` 加 `onProgress`；下载线程把「已下 / 总长」登记到 `downloadProgress`（`ConcurrentHashMap<String, LongArray>`，每 120ms 一次，`finally` 清掉），等的一方自己读；`DownloadProgressTest` 2 项 |
| `host/PageInjection.kt` | 第 5 步安装 / 卸载 `BufferBarInjection` |
| `host/MiniPlayerGlass.kt`（新，23:24 版） | 与播放栏共用玻璃。`localReads`：扫描播放栏类里「取 Local → 存变量 → `Composer.consume` → 强转成持有者」的读取；`pureSourceGetters`：持有者上「公有、非静态、无参、返回 GlassSource，且函数体只是读自己一个字段」的取值器；`locate`：路径必须唯一；`bind`：反射核对 getter、默认值不抛、取值器返回类型是同一个 Class。`BufferBarInjection.install` 在解析出进度条目标之后、注册替换**之前**调 `MiniPlayerGlass.install(idx.archive, target.inClass, loader)`，`uninstall` 时 `reset()`。`miniPlayerGlassSource()` 是组合期唯一的入口（读 Local → 判空 → 调取值器）；`MiniPlayerGlassTest` 23 项 |
| `host/HostTargets.kt` | 新增 `classBytesOf(archive, 类名)`：按内部名定点读一个类的字节，逐条比对条目名（混淆名含非 ASCII 也行） |
| `ui/BufferCapsuleEdgeTest.kt`（新） | 离屏像素测试 7 项，见下 |
| `build.gradle.kts`、`gradle/libs.versions.toml` | 测试依赖加 `compose-ui-skiko`（`ui-skiko-desktop` 1.13.0）与 `skiko-runtime-all`（`skiko-awt-runtime-all` 0.156.1），仅 `testImplementation`，不进插件包 |

### 【调试开关，提交前必须改回】

`BufferIndicator.ALWAYS_ON = true`（`BufferBarInjection.kt`）：常驻显示，并把每轮判定的输入与真实结论写进日志（`[buffer] 判定 sinceSwitch=… isPlaying=… position=… → 真实结论=…`）。用户确认样式后改回 `false`，重新全量 + 装机。

### 判定规则（务必知道）

- **宽限期 800ms**：切歌后不到 800ms 一律不显示（轮询 700ms，实际最早在第 2 轮出现）。
- **还没开播过**：没在播（`isPlaying == false`）或位置连续 2 轮不动 → 等待。
- **开播过之后**：没在播 = 用户暂停，不显示；说在播但位置连续 2 轮不动 → 等待。
- `isPlaying` 查不到（null）只看位置；位置也读不到则不显示。
- 下载进度只认**当前曲目**的。
- 点歌那一次不走轮询：`begin` 起 800ms 还没准备完就显示等待，下载进度过了宽限期直接推给界面。

### 「未载入歌曲」与队列地址回填（用户 18:2x 报，选「做第一步」）

**现象**：切歌时宿主提示「未载入歌曲，请选择一首歌曲播放」，不管有没有缓存；只有点的那首和后面两首不提示。

**根因**：建队列时只有已缓存的歌有真实地址，其余是空壳，之后靠两条路补。队列补齐线程只补 3 首（`QUEUE_FILL_AHEAD`）并回填地址；预载线程往后下十几首，**却从不回填地址**。于是第 4 首之后，缓存里有没有文件都一样，在宿主队列里永远是空壳——切过去宿主拿到空地址就提示，要等切歌监听发现「其实有缓存」再重建音源。

**做法**：

| 文件 | 要点 |
|---|---|
| `host/QueueBackfill.kt`（新） | `QueueBackfillPolicy.select(songs, currentTrackId, registeredPath, cachedPath)`：跳过当前曲目（更新它会打断播放）、登记地址非空跳过、无缓存跳过、保持顺序；`QueueBackfillPolicyTest` 5 项 |
| `host/PlaybackBridge.kt` | `internal fun backfillCachedPaths(): Int`：一次 `updateMediaItems` 合并下发，下发后登记 `lastQueuedPath`，日志 `队列地址回填 N 首（预载后，已缓存但队列里还是空壳）` |
| `host/PreloadScheduler.kt` | `backfillQueuePaths()`：预载每下好一首调一次（失败只记日志）；`backfillForTest` 钩子；`PreloadSchedulerTest` +2 |

**没做**（用户明确「都不做」）：给空壳放占位音频；按宿主播放模式决定预载顺序。所以**随机播放**时切到没预载过的歌仍可能提示一次。

### 宿主玻璃（Salt UI）怎么用的、核对过什么

**2026-12-05 23:00 的更正**：上一版这里写的「宿主最外层已用 `MaterialSource` 把整个界面登记成 `material()` 的模糊来源」是没核实宿主代码就下的结论，**错了**，作废。事实是：

- **`Modifier.material()` 跟的是宿主「壁纸材质」设置**：宿主主题入口（`SaltTheme(...)` 的调用处）传的是 `SaltMaterial.default(AppConfig.wallpaperMaterialType)`。用户没开壁纸材质时它就是「无」→ `SaltTheme.material.type == None` → 胶囊走半透明底色的退路。20:09 那版的截图是「文字被压暗但没模糊」，与走这条退路吻合（宿主设置没有明文存放，这一步是推断）。
- **宿主的亚克力是 `Modifier.glass(来源, 形状, 效果)` 这一套**，效果是宿主自己配的 `GlassEffect.Regular(...)`（经 `SaltTheme.glassEffect` 下发）。它模糊的是登记进同一个 `GlassSource` 的内容，所以必须拿到宿主那块来源，不能自己 `rememberGlassSource()`。

**宿主 1.20.0 的链路**（归档反汇编；混淆名每版都变，这里记原始名）：

| 位置 | 做了什么 |
|---|---|
| `MiniPlayerGlass.kt`（混淆到 `androidx.compose.ui` 下） | 两个顶层属性：`LocalMiniPlayerGlassSource`（默认工厂**抛** `IllegalStateException`）、`LocalMiniPlayerGlassState`（默认 `null`）；持有者 `MiniPlayerGlassState(val source: GlassSource, val interaction: GlassInteractionState)` |
| `MainWindowContent.kt:233` `MultilayerBlur` | `rememberGlassSource()` 两个（壁纸层、内容层），**无条件**给主窗口内容提供 `LocalMiniPlayerGlassSource = 内容层`，内容层用 `glassSource(...)` 登记 |
| `MainSurface.kt` | 桌面端且 `MiniPlayerCapsuleGeometry.isFloatingTarget` 且 `PlaybackChromeAppearance.backdropEffectsEnabled` 时建持有者 `MiniPlayerGlassState(LocalMiniPlayerGlassSource.current, 交互状态)`，否则为 `null`；提供 `LocalMiniPlayerGlassState` |
| `MiniPlayerContent.kt:76`（进度线 `MiniTimeSeekbar` 的调用方） | 读 `LocalMiniPlayerGlassState.current`，非空时 `Modifier.glass(持有者.source, RoundedCornerShape, SaltTheme.glassEffect, 持有者.interaction)` |

**我们怎么做的**（`host/MiniPlayerGlass.kt`）：

- 锚定在**播放栏类自己的字节码**上：它 `consume` 了哪个 Local、强转成哪种持有者、持有者哪个方法返回来源，我们照做。不能按类型找：返回 `GlassSource` 的 Local 宿主有两个（壁纸层、内容层）。
- 走「持有者」那条路，不直接读 `LocalMiniPlayerGlassSource`：后者没被提供时读它会抛，而**组合期抛异常 = 宿主进程终止**（`HostSalt` 头注释的铁律）；持有者 Local 的默认值是 `null`。
- 安装期核对（都过了才打 `[buffer-glass] 播放栏的玻璃：Local=… → 持有者.取值器`）：路径唯一；getter 是静态无参、返回 `CompositionLocal`；这个 Local 的默认工厂不抛（反射读 `getDefaultValueHolder*` 再 `readValue`，都是 Compose 运行时的内部成员，找不到就当用不了）；取值器是非静态无参、返回类型与插件看到的 `GlassSource` 是同一个 Class。
- 组合期只剩：读 Local（最坏 `null`）→ 判空 → 调纯字段取值器（外面还包着 `runCatching`）。拿不到玻璃时胶囊用半透明的主题背景色。
- **与播放栏一致**：宿主没给播放栏开玻璃（经典样式 / 背景效果关）时胶囊也没有玻璃（第九节第 19 项）。

**链接核对**（`.dsh-import-tmp/salt-abi-check-classes.py`，原脚本的逐类版本，字段引用与类引用分开核对）：`BufferCapsuleKt` 引用的 10 个 Salt UI 成员 + `MiniPlayerGlassKt` 引用的 `GlassSource` 类，**11 / 11 在宿主自带的库里名字与描述符一致**；其中 `GlassKt.glass(Modifier, GlassSource, RoundedCornerShape, GlassEffect, GlassInteractionState, Set, boolean, Composer, int, int)` 与播放栏自己调用的一字不差。

**反查规则的结构性依据**：Compose 1.13 的 `CompositionLocal.getCurrent` 字节码就是一条 `composer.consume(this)`，所以宿主编译产物里读 Local 的形状是固定的 `invokestatic getter → checkcast CompositionLocal → astore → aload composer; aload → invokeinterface Composer.consume → checkcast`。

### 离屏像素测试（`BufferCapsuleEdgeTest`，新）

绘制期抛异常宿主会直接终止进程，所以新画法必须先在测试里真的用 Skia 画一遍。做法：`CanvasDrawScope` 画到 `ImageBitmap`，`toPixelMap()` 读像素；「亮色」= 主描边画实（α ≥ 0.9）且蓝明显多于红（光晕 α 0.22、白色轨道线靠透明度排除）。

1. 等待光带任何时刻都贴着胶囊轮廓（有向距离 ≤ 描边半宽 + 1px）。
2. 旧画法（把描边形状整个旋转）会被「贴着轮廓」检查抓出来——检查本身的辨别力。
3. 等待光带沿边缘跑，0 / 325 / 650ms 三帧都各有一段约 28% 且互不重叠。
4. 等待光带绕满一圈：每八分之一圈都有一段约 28%，顶边底边左右两端都轮得到。
5. 下载时亮线只亮到进度为止，且都在轮廓上。
6. 下载时亮线和轨道线一样粗：轮廓外侧的半边也要亮。
7. 下载到 60% 时左端顶边底边已亮、右端不亮；100% 时整圈都亮。

- **红 → 绿**：第 6 项先红。原因是裁剪框的上、下边界正好压在轮廓中心线上，描边的外半边被裁掉，**亮线只有轨道线的一半粗**（16:45 起就在，肉眼看细线时没发现）。改法：裁剪框盖住外侧半边，右边停在进度线再多伸半根线让线头是平的；进度为 0 时直接不画。
- **变异验证**：把下载亮线和等待光带都裁到只剩上半边 → 7 项里 5 项红（含第 3、4、7 项）。旧版断言「右端也是亮的」「不重叠」对这个缺陷看不出来——650ms 那帧是空的，「不重叠」空过。
- **整圈实测**（临时探针，已删）：轮廓上 72 个采样点 × 一圈 130 帧，每个点都轮到，光带内部经过时主描边不透明度全是 1.00。光带端头扫过的那一两帧 α 约 0.64，是虚线端头的抗锯齿。
- **前置条件**：测试进程里 Compose 的桌面图形实现默认**没注册**（它在 `ui-skiko-desktop` 里），`ImageBitmap(…)` 直接抛 `No Compose UI graphics implementation is registered`。所以加了两个测试依赖，并在测试类里调一次 `registerSkikoComposeImplementation()`（`@OptIn(InternalComposeUiApi::class)`，进程级只注册一次）。附带发现：此前 `probe09` 里 `toComposeImageBitmap()` 在测试进程里一直是抛异常被 `decode` 吞掉返回 null 的，它只断言回调次数，所以照样绿。

### 证据

| 轮 | Name | 结果 |
|---|---|---|
| 红（判定） | `buf-b1-red` | 16 跑 10 败（占位实现一律不显示） |
| 绿（判定） | `buf-b3-green` | 16 / 0 |
| 全量 | `lead-buf-full1` | 158 类 / 1114 项 / 0 失败 |
| 红（像素） | `capsule-edge-red4` | 6 跑 1 败（亮线只有一半粗） |
| 绿（像素） | `capsule-edge-green1` | `BufferCapsuleEdgeTest` 6 / 0 + `CapsuleMotionTest` 8 / 0 |
| 变异 | `capsule-edge-mut2` | 7 跑 5 败（两条线裁到只剩上半边） |
| 绿（补严后） | `capsule-edge-green2` | `BufferCapsuleEdgeTest` 7 / 0 + `CapsuleMotionTest` 8 / 0 |
| 全量 | `lead-material-full5` | **162 类 / 1138 项 / 0 失败 / 0 错误** |
| 装机 | 20:09 | sha256 `3906136e43f89752ebc50b2e4ce669f09a0b1137d5eddd8b5619a23dae54d45d`，3969756 字节；日志 `[buffer-bar] replaceComposable 注册成功` → `进度条组件已接管`，宿主日志无异常 |
| 红（玻璃反查） | `glass-a1-red` | `MiniPlayerGlassTest` 22 跑 17 败（占位实现一律「没找到」） |
| 绿（玻璃反查） | `glass-a7-green` | `MiniPlayerGlassTest` 22 / 0 + 像素 7 / 0 + 动画 8 / 0 |
| 变异（玻璃反查） | `glass-m1-slot` … `glass-m5-static` | 5 个变异全部被杀死（`.dsh-import-tmp/glass-mut.py`，源文件按 sha256 还原）。第一轮 m2 / m5 存活，是测试的盲区：补了「取到之后被别的值顶替」用例与 `staticPure` 形状后杀死，用例由 22 增到 23 |
| 全量 | `lead-glass-full1` | **163 类 / 1161 项 / 0 失败 / 0 错误**，BUILD SUCCESSFUL in 1m 18s |
| 装机 | 23:24 | sha256 `5fccf3ff1bfb162b4d388d1fe34018093b4497d3c82239ab4c1a469131ca1a38`，3993565 字节；日志 `[buffer-glass] 播放栏的玻璃：Local=androidx.compose.ui.ম.Ԩ → androidx.compose.ui.ħ.Ϳ`（解析 36ms） |

装机史：16:45 细线（`40d75efe…`）→ 18:39 `glass` 版胶囊（`3cb98983…`，乱飘、不模糊）→ 19:26 宿主材质版（`lead-material-full4`，`c688f9eb…`）→ 20:09 加裁剪修正（`3906136e…`）→ **23:24 现装：宿主玻璃版（`5fccf3ff…`）**。产物副本：`.dsh-import-tmp/b1-glass-build/`（现装 + 回滚用的 20:09 包 `…pre-glass-3906136e.spmod`）；更早的在 `.dsh-import-tmp/b1-cover-build/`。

**真机日志（21:26，用户点歌，现装版本）**：`[buffer] 收到下载进度 0%…（已开始 423ms → 宽限期内，先不推）` → 800ms 后 `缓冲条：等待宿主起播`（胶囊出现）→ `切歌监听已启动` → 每轮 `判定 …（常驻模式…）`。宿主进程自 20:08:52 起未重启、日志零异常——**宿主材质版的胶囊在真机上组合成功，没有打崩宿主**。同一时段还看到 `收到下载进度 … 当前显示=Downloading(fraction=0.78…)`（真实百分比这条路在工作）与 `[play] 队列地址回填 1 首` ×6（回填在工作）。样式好不好看要用户看过才算，见下面的清单。看这段日志：`python .dsh-import-tmp/log-since.py <kugou-lite.log> 20:08`。

**真机证据（23:24 装机后，现装版本）**：日志 `23:25:01.904 [buffer-glass] 播放栏的玻璃：Local=androidx.compose.ui.ম.Ԩ → androidx.compose.ui.ħ.Ϳ` → `23:25:08 进度条组件已接管` → `23:25:46 缓冲条：等待宿主起播`（用户点歌，胶囊第一次带着玻璃组合）→ `23:25:47 收到下载进度 0%…`（下载态）→ 到 23:29 共 174 轮判定、0 条错误 / 异常。宿主进程自 23:24:38 起未重启，没有新的 `hs_err`。23:27 截图（`.dsh-import-tmp/glass-verify/shot-2330.png`，放大图 `crop-2330-x4.png`）：胶囊「加载中 76%」，**背后的开关在胶囊里是模糊的色块**，边缘亮线贴着轮廓亮到 76%。看这段：`python .dsh-import-tmp/log-since.py <kugou-lite.log> 23:24`。

**全量三次连败的原因（`lead-material-full1/2/3`，都是 `BugProbeTest.probe09`「首个加载应完成」，用例耗时 3.296s）**：不是代码问题，是机器满载。当时 CPU 100%、提交内存 26.4 / 28 GB（播放器常驻胶囊 35–81% 一个核 + 其它应用）。对照：同一份代码单独跑 1.314s 通过、与前一个类一起跑 1.263s 通过、负载降到 57–80% 后全量 `lead-material-full4` 通过。该用例是全量里第一个加载封面的，冷启动开销大，又跑在 `ApiExec` 的低优先级线程上，3 秒余量只有两倍出头。已把等待上限放到 15 秒（只影响失败时等多久，断言不变）。查负载：`.dsh-import-tmp/machine-load.ps1`。

### 酷狗风控（用户 19:0x「为什么不能播放了？」）

`/song/url` 返回「本次请求需要验证」（`needsLoginBody`：errcode 20028 / error_code 20017、20018 / HTTP 502），插件显示成「登录已失效」，实际是要在官方客户端过验证码。用户在官方客户端过完验证码即恢复，代码没动。是否分开提示见第九节第 14 项。

### 真机验证清单

**现在就能看（常驻调试模式）**：打开插件页点一首歌 → 胶囊出现在播放栏右上方，一直显示。

1. 背后是否**真的模糊**——23:27 的截图里已经是了（宿主玻璃）。要你确认的是观感：宿主没有加任何乳白，只剩玻璃本身的色调，能不能接受。
2. 光带是否**贴着胶囊边缘**跑，没有飞出去的碎片。
3. 「加载中」和百分比在当前主题下是否看得清。
4. 位置是否合适（现在浮在播放栏上沿靠右，右留 16dp、下沿压住上沿 4dp）。

**确认样式、关掉常驻开关之后**：

5. 正常切歌（已缓存 / 未缓存）：胶囊**不该闪**。
6. 未缓存的歌：下载期间边缘从左往右亮起并显示百分比，出声后消失；日志 `[buffer] 缓冲条消失`。
7. 点一首没缓存的歌：下载期间就显示，不用等出声。
8. 断网后切歌：光带沿边缘跑，恢复后消失。
9. 播放中手动暂停：**不该**出现。
10. 切到第 4 首之后的歌：不再提示「未载入歌曲」（随机播放除外，见上）。
11. 已知限制：宿主刚重启、还没点过歌时切歌监听不运行（日志里没有「切歌监听已启动」），缓冲条不出现（第九节第 11 项）。
12. 可能要调的参数：宽限期 800ms、位置不动判定 2 轮（约 1.4 秒）、描边 1.7dp、光带占周长 28%、1300ms 一圈。

### 提交建议增补

接第十六节，在 b1 上再做两笔（同样等用户确认）：

| # | 范围 | 文件 |
|---|---|---|
| 6 | `feat(playback)` 缓冲胶囊 | `host/BufferDetector.kt`、`host/BufferBarInjection.kt`、`ui/BufferCapsule.kt`、`ui/CapsuleMotion.kt`、`ui/BufferCapsuleEdgeTest.kt`、`ui/CapsuleMotionTest.kt`、`host/BufferDetectorTest.kt`、`host/MiniPlayerGlass.kt`、`host/MiniPlayerGlassTest.kt`、`sidecar/DownloadProgressTest.kt`、`build.gradle.kts`、`gradle/libs.versions.toml`，以及 `TrackWatcher.kt`、`BrowsePages.kt`、`AudioCache.kt`、`PageInjection.kt`、`HostTargets.kt`（仅 `classBytesOf`）中属于本项的改动 |
| 7 | `fix(playback)` 队列地址回填 | `host/QueueBackfill.kt`、`QueueBackfillPolicyTest.kt`，以及 `PlaybackBridge.kt`、`PreloadScheduler.kt`、`PreloadSchedulerTest.kt` 中属于本项的改动 |

`PlaybackBridge.kt` 同时含封面修复（含 4d）与队列回填的改动，分属第 3 笔和第 7 笔，提交时按块拆。`BugProbeTest.kt` 的等待上限改动可并入第 6 笔或单独一笔 `test`。

### 本会话新增踩坑

27. **宿主把 Compose 框架和自己的界面类一起混淆，并挪了包**：`MiniTimeSeekbar` 的二进制名在 `androidx.lifecycle.<单字符>` 下，`MiniPlayer` 的调用方在 `com.xuncorp.voxzen.ui.player.mini.<单字符>`。按类名字符串搜不到任何东西（常量池里没有 `Slider`）；只能按 LDC 源码标记 `原名 (文件.kt:行号)` 反查。`javap` 输出必须加 `-J-Dstdout.encoding=UTF-8`，否则混淆名全成问号；Git Bash 下给 `javap` 传含非 ASCII 的文件名也会失败，要用 Python 的 `subprocess` 传参。
28. **`replaceComposable` 挂 `MiniTimeSeekbar` 不需要放开默认参数掩码**（与设置页不同）：调用方显式传了 `Modifier`，掩码为 0。
29. **Python 从标准输入读脚本时，含中文的长脚本要加 `# -*- coding: utf-8 -*-`**（否则报 Non-UTF-8 code）。
30. **宿主刚启动、还没点过歌时切歌监听不运行**（`TrackWatcher.start()` 只在点歌流程里调）：缓冲条不出现、日志里没有 `[buffer] 判定`，就是这个情况，不是故障。另外单测的日志也写进同一份真机 `kugou-lite.log`（第九节第 12 项），按时间筛日志时会混进测试进程的行。
31. **全量测试对机器负载敏感**：`probe09` 的 3 秒余量在 CPU 100% 时不够（见上）。全量连败而单独跑通过时，先用 `machine-load.ps1` 看负载，别急着改代码。
32. **测试进程里 Compose 桌面图形实现默认没注册**：`ImageBitmap(…)`、画笔都建不出来，报 `No Compose UI graphics implementation is registered`。要离屏绘制就加 `ui-skiko-desktop` + `skiko-awt-runtime-all` 两个测试依赖，并调 `registerSkikoComposeImplementation()`（Kotlin 顶层函数，按函数名导入；标了 `InternalComposeUiApi`）。注册是进程级的，重复注册抛「已注册了另一个实例」。
33. **离屏预览脚本里 `DrawScope.inset(负数)` 的内层尺寸基于外层 scope 的 `size`**（`translate` 不改 `size`，外层就是整张位图）：我把轮廓画得比采样几何大，底边和右端被切到图外，差点误判成「底边和右侧不亮」。结论要以直接读像素为准（四条边中点各扫一小段）。
34. **断言写「两个集合不重叠」时，空集也满足**：`start.intersect(half).isEmpty()` 在光带整段消失时照样通过。每个集合自己也要有「非空且大小符合预期」的断言。
35. **Git Bash 里调 PowerShell**：`powershell -Command "… $_ …"` 的 `$_` 会被 bash 先展开，稍长的脚本一律写成 `.ps1` 再 `-File` 运行；给 `-File` 传数组参数要拼成一个逗号串。`Offset` 是 value class，不能作 `vararg` 参数类型。
36. **改写文件前先把内容全部算完**（2026-12-05 20:12 事故）：我用一行 `open(doc, "w").write(… body.split(marker, 1)[1])` 替换章节，`open(…, "w")` 先把本文件清成 0 字节，随后取下标才抛异常。靠 `.dsh-import-tmp/b1-final/` 里 16:46 的备份恢复：先核对备份与清空前读到的工作副本一致（行数 464、全部标题行号、抽样 20 行逐字相同），再重做当天的两处改动。规则：新内容先写临时文件，全部成功后再 `os.replace`；每次改完文档立刻同步备份。
37. **Salt UI 的 `material()` 和 `glass()` 是两套材质，绑的宿主设置不同**：前者跟「壁纸材质」，后者才是宿主的亚克力。凭名字想当然会白做一版（20:09 那版）。先查宿主主题入口到底给 `SaltTheme(...)` 传了什么，再选入口。
38. **读宿主的 CompositionLocal 之前先看它的默认值**：默认工厂抛异常的 Local（如 `LocalMiniPlayerGlassSource`）只在没被提供的范围之外才炸，而组合期一炸宿主就退出。要么选默认值为 `null` 的，要么在安装期把「读默认值不抛」验证掉。
39. **「应当拒绝」的用例必须断言拒绝的理由**，fixture 的查找键也要和被测函数的约定（点分 / 斜杠类名）一致：这次定位测试的查找表用了斜杠名，几个「应当拒绝」的用例是因为「读不到播放栏类」而空过的，变异验证一跑才现形（m2 / m5 存活）。`glass-mut.py` 这类脚本比较用例名时记得去掉 XML 里的 `()` 后缀。
40. **Git Bash 里给 Python 传混淆名的 `\uXXXX` 转义必须加单引号**：不加的话反斜杠被 shell 吃掉，变成找 `u0aa7.class`。
41. **`jvm-crash-session.properties` 是会话快照，不是崩溃记录**：宿主启动约 30 秒后写一次，列出已加载的全部插件类（23:04 那份 343 KB、2939 个类）。有没有崩溃看 `hs_err_pid*.log` 和 `logs.txt` 里的启动次数。SPW 有两个进程：主进程与 `--workshop-publisher`。
42. **JUnit XML 里打印过标准输出的用例不是自闭合标签**：判断用例是否失败要看 `<failure>` / `<error>`，不能看「是否自闭合」（`test-summary.py`）。

---

## 十八、缓存文件改叫「曲名 - 歌手」（用户 2026-12-05 深夜新增需求；2026-12-06 01:37 装机，旧缓存已迁移）

> 用户原话：「缓存png，mp3，flac，歌词等等，都改成曲名+格式的形式可以吗」→ 追问用途答「有歌词显示软件需要」→ 我问是哪个软件，答「不需要，你直接按我说的做就行了曲名+歌手」。所以细则全部由我定，列在下面「我定的规则」里，错了可撤。

### 现在的样子

```text
D:\Kugou_Lite_SPW\audio-cache\
    夏空 - 高桥优.flac          音频
    夏空 - 高桥优.lrc / .krc    歌词（与音频同主干；宿主按「同名 .lrc」读）
    夏空 - 高桥优.jpg           封面（写进音频标签用的那份字节）
    夏空 - 高桥优 [128].mp3     同一首歌另一个同为 mp3 的音质
    index.tsv                   「哈希 + 音质 → 文件名」的索引
D:\Kugou_Lite_SPW\cover-cache\  列表缩略图，按第一次请求它的那一行命名（歌是「曲名 - 歌手」，歌单/专辑是标题）
```

**缓存的身份没变**：仍是「哈希 + 请求音质」（BUG-08 的语义不动），文件名只是显示名。查找永远按键走 `index.tsv`，不按曲名算——同一首歌在不同接口里的曲名写法可能不同，按曲名拼路径会时准时不准，不准就重新下载。

### 我定的规则（用户没说细则）

| # | 规则 | 理由 |
|---|---|---|
| 1 | 主干 `曲名 - 歌手`；歌手为空只用曲名；都没有退回哈希 | 按用户原话，不留悬空的 ` - ` |
| 2 | `/ \ : * ? " < > \|` 换成对应全角，控制字符换空格，去首尾空白与末尾的点，主干上限 120 个码元（不劈开代理对），保留设备名加 `_` | Windows 文件名限制；全角比下划线可读（`ハロ／ハワユ`） |
| 3 | 同一首歌多个音质：扩展名不同就共用光杆主干（共用一份歌词）；**同扩展名**才给后来的加 `[音质]` | mp3 与 flac 本来就是两个文件；两个 mp3 不加后缀会互相覆盖 |
| 4 | 不同歌但曲名歌手完全相同：后来的加 `[哈希前 8 位]` | 一个主干只属于一首歌（歌词按主干共用） |
| 5 | 旧缓存不删、不重新下载，原地改名；启动后 10 秒后台扫一轮，按音频**内嵌的**标题/歌手标签改；没标签的等播到那首歌（那时插件知道曲名）再改 | 本机实测 mp3 337/397、flac 71/95 有标签 |
| 6 | **宿主恢复的队列正在引用的文件不动**；每次换队列后 3 秒再扫一轮补上；读不到宿主队列状态时这一轮不改名 | 宿主重启后恢复的队列里记着旧哈希文件名，改了名那些队列项就指向不存在的文件——升级后第一件事就会是「原来的队列播不了」 |
| 7 | `audio-cache` 里的 `cover-哈希.img` 随歌走，扩展名按文件头改成 jpg/png | 同一组文件 |
| 8 | `cover-cache` 的缩略图按**封面网址**缓存，一张专辑图被专辑里所有的歌共用，所以用第一次请求它的那一行的标签命名；旧的 `<网址哈希>.img` 下次用到才改名 | 没有对应关系，无法提前改 |
| 9 | 索引文件 `index.tsv` 永不参与 LRU 淘汰；mp3 与 flac 共用主干时，删掉一个不删歌词，最后一个删了才删 | 索引是全部缓存的归属表；歌词还在被另一个音质用 |

### 实现（TDD，先写测试）

| 文件 | 行数 | 说明 |
|---|---|---|
| `sidecar/CacheNames.kt` | 159 | 新，纯函数：`displayBase`（主干）、`sanitizeFileText`、`limitBase`、`entryStem`（`[标签]`）、`parseLegacyAudioName`（认旧命名）、`qualityRank`、`imageExt`；`CACHE_LYRIC_EXTS` / `CACHE_COVER_EXTS` / `CACHE_SIDECAR_EXTS` |
| `sidecar/CacheIndex.kt` | 226 | 新，`index.tsv` 的读写：`find` / `findByFile`（反查，不分大小写）/ `ownerOfStem` / `allocate`（分配不撞名的主干）/ `put` / `remove` / `clear`，每次改动原子落盘 |
| `sidecar/AudioTags.kt` | 182 | 新，读内嵌标题/歌手：ID3v2.2/2.3/2.4（编码 0/1/2/3、扩展头）与 FLAC Vorbis Comment；只读标签区不整文件读入；任何读不了都返回 null |
| `sidecar/CacheMigration.kt` | 209 | 新，`adoptLegacyCache`（收编：音频 + 歌词 + 封面一起改名）、`sweepLegacyCache`（后台扫描）、`unregisteredStems` / `takenOnDisk`（给未登记的文件让位）、`normalizeCachePath` |
| `sidecar/AudioCache.kt` | 1265 | `configure` 打开索引；`existingFile`：索引 → 旧命名（收编）；`resolveTarget`：新下载起名并登记；`coverBytesOf(song, audioFile)` 封面跟音频走；`cacheEntries` / `deleteCacheEntry` 带索引（`CacheEntry.title`）；`fileNamesFor` / `keyOfCacheFile` / `forgetFile` 供淘汰用；`scheduleLegacySweep` / `runLegacySweep` / `shutdownSweeper` |
| `sidecar/CacheQuota.kt` | 130 | `evictAudioWithSidecars`：索引文件永不淘汰；同主干多音频时歌词留给还活着的那个；封面算 sidecar |
| `host/CacheEvictionGuard.kt` | — | `keepNamesFor` 多一个 `fileNames` 入参（默认问 `AudioCache.fileNamesFor`，曲名命名与旧命名都算）；`unregisterEvicted` 改成索引反查哈希并顺手撤登记 |
| `host/TrackWatcher.kt` | — | `readIdentityFromQueueState` 拆出 `readQueueState` / `currentIndex`；新增 `hostQueueLocalPaths`；`updateQueue` 末尾排一轮扫描 |
| `KugouLitePlugin.kt` | — | 装配 `AudioCache.hostQueuePaths`、启动后排扫描（10 秒）、封面目录配额把 `index.tsv` 放进豁免、`stop` 关扫描线程 |
| `ui/CoverLoader.kt` | — | `load(url, label, onLoaded)` / `rememberCover(url, visible, label)`；磁盘文件按标签命名并记进 `cover-cache/index.tsv`；旧 `.img` 用到时改名 |
| `ui/CacheManagePage.kt` | — | 条目按歌名显示（`cacheLabel`），旧命名只显示哈希前 8 位 |
| `ui/CollectionRow.kt`、`CommonUi.kt`、`AlbumPage.kt`、`DiscoverSectionCard.kt`、`DiscoverPage.kt` | — | 给封面组件传标签（歌 `曲名 - 歌手`，歌单/专辑/歌手卡片 `标题 - 副标题`） |

`AudioCache.kt` 同时含第十七节缓冲胶囊那一笔的改动，提交时按块拆。

### 红绿证据

| 轮次 | 结果 | 说明 |
|---|---|---|
| `names-red1` | 3 类 47 跑 **41 败** | 三个新单元只有桩；6 个「坏情况返回 null」的守卫用例天然过 |
| `names-green1` | 48 跑 **10 败** | 实现写完后测试抓到两个真 bug（见下）；其余转绿 |
| `names-green4` | **48 / 0** | 三个单元全绿 |
| `names-int2` | 11 类 **102 / 0** | 接上 `AudioCache`、`CacheQuota`、`CacheEvictionGuard`，改了 4 个依赖旧文件名的既有测试 |
| `names-int6` | 66 跑 1 败 | 缩略图「不互相覆盖」用例的期望顺序写反（码元排序），改集合断言 |
| `names-full1` | **168 类 / 1239 项 / 0 失败 / 0 错误** | 2026-12-06 01:31；基线 163 / 1161 / 0，+5 类 +78 项 |

**测试抓到的三个真 bug（都是我自己写进去的）**：
1. `CacheIndex.unregisterLocked` 首版无条件删主干归属：同一首歌 mp3 + flac 共用主干，顶掉一个条目后主干成了「无主」，别的歌能趁虚而入、两首歌共用一份歌词。用例「同一主干下顶掉一个条目后主干仍归这首歌」抓到。
2. `AudioTags` 为同时认 `fLaC` 读了 4 字节 magic，而 `ID3` 只有 3 个字符、第 4 个字节已经是版本号：比较要取前 3 个，读版本前要 `seek(3)`。首轮 ID3 相关 9 个用例全红。
3. `AudioTags` 读标签头少读一个字节（6 而不是 7）：数组越界被外层 `catch` 吃掉，表面上是「返回 null」。

新增/改动的测试：`CacheNamesTest`（18）、`CacheIndexTest`（15）、`AudioTagsTest`（16）、`AudioCacheDisplayNameTest`（16，含本地 HTTP 服务器的真实下载）、`CoverLoaderNamingTest`（6）；`CacheQuotaSidecarEvictionTest` 5 → 10、`CacheEvictionGuardTest` 7 → 9；`AudioCacheQualityTest`、`CacheHitLruRenewalTest`、`G7CacheAliveProbeTest` 改成按「收编后的文件」断言（意图不变：BUG-07/08、命中续命、文件被删后失效）。夹具 `TestAudio.kt`（带 ID3 标题/歌手的假音频）。

### 装机与真机证据

- 包：`build/libs/plugin-cn.spw.kugou.lite-0.3.0.spmod`，sha256 `e3a04a6e73d3e957f38f6a248bf61f6620966807b841eb7e1cb7d230fe621e94`（4,048,296 字节，01:31 构建，**01:37 装机**）。归档 `.dsh-import-tmp/b1-names-build/`；**回滚包** `plugin-cn.spw.kugou.lite-0.3.0.pre-rename-5fccf3ff.spmod`（就是上一版玻璃包，sha256 `5fccf3ff…`）同目录。
- 装机前目录快照：`b1-names-build/audio-cache.before.txt`（1912 个文件、5.15GiB，**超了 5GB 上限**）、`cover-cache.before.txt`（2045 个文件、约 25MB）。
- 只读预演 `rename-preview.py`：459 个键 496 个音频 → 可按标签改 428、无标签 68、**目标名 0 撞名**、最长 78 码元。
- 日志（`kugou-lite.log`，段 72192 行起）：

```text
01:37:12.646 [INFO] 缓存根目录=D:\Kugou_Lite_SPW（override）
01:37:17.543 [INFO] 缓存容量 5GB：LRU 淘汰 7 个文件（音频 7 个含随附歌词，封面 0 个）   ← 既有配额维护，先于扫描
01:37:26.416 [INFO] [watch] 队列状态：listSize=30 index=1 …                          ← 宿主恢复了 30 首的队列
01:38:56.346 [INFO] [cache] 旧缓存扫描：改名 397，宿主队列在用暂不动 30，无标签待播放时改 62，改名失败 0
```

- 逐文件核对（`rename-verify.py`，对照装机前快照）：397 个目标都在、旧文件 0 残留、**大小 0 变化**；歌词 `.lrc` 397/397、`.krc` 393/393 随音频挪走；孤立旧歌词 0；当前曲（`7EBAF463…`）的文件原样未动；`index.tsv` 397 行。带 `[音质]` 的 12 个条目里 11 个是同一首歌的第二个 mp3、1 个是 `[哈希前 8 位]`（与另一首同名同歌手）；它们的歌词与音频同名（抽查 `Thank you for dears - GET IN THE RING [128].mp3` → 同名 `.lrc` / `.krc`），封面在光杆主干下那一张。
- 封面（装机前 450 个 `cover-*.img`）：357 个挪到歌名下（`.jpg` / `.png`，同一首歌的两个音质共用一张），85 个留给还没迁移的歌，**8 个没了**。缓存装机前超了上限，启动期既有的配额 LRU（`01:37:17`）在扫描开始前约 6 秒淘汰了最旧的条目：7 个 flac（其中 3 首整个没了，另 4 首没了的是一个音质），连带 2 张封面；**另有 6 张封面属于还活着的歌**（`LETTING GO - 蔡健雅`、`Sunshine Girl - moumoon`、`不潮不用花钱 - 林俊杰`、`沉溺 - 邹沛沛／Pank`、`可愛くてごめん - HoneyWorks`、`花曇り - 佐藤千亜妃`）：它们的修改时间最旧（18:30–18:31），旧命名下 `cover-*.img` 是独立的 LRU 条目。这 6 首的封面早已内嵌在音频里，界面上没有区别；下次需要封面字节（如 FLAC 补元数据）时会重新下载。新命名下封面是 sidecar，随音频同生共死，不会再被单独淘汰。
- 目录现状：音频 489 = 曲名命名 397 + 旧命名 92（30 受保护 + 62 无标签）。扫描耗时 94 秒（每文件约 240ms：低优先级线程、启动期抢 CPU）。
- 重启后 **0 条 ERROR**；4 条 WARN 都是既有启动噪声（边车未就绪 ×2、恢复队列的当前曲目查歌词未命中 ×2）。`cover-cache` 暂时没变（2045 个 `.img`、约 25MB，要浏览到才改，`cover-cache/index.tsv` 也还没生成）。`audio-cache` 现在 1854 个文件、4.98GiB。
- **还没真机验证**：点歌后的「命中本地缓存」——装机后宿主是空闲的，到 01:50 日志一行没新增，没人点歌。判据（日志）：已迁移的歌 `[watch] 命中本地缓存，跳过取流`；没标签的旧文件播到时 `[cache] 旧缓存已改名为曲名`；新歌 `[cache] 已缓存 曲名 - 歌手.mp3`。

### 出问题怎么恢复

- **回滚**：用回滚包覆盖回去。旧插件不认曲名命名的文件，那 397 首会重新下载一遍（旧命名的 92 首照常能播）。要彻底回退再删 `audio-cache/index.tsv`。
- **索引丢了**（`index.tsv` 被删）：歌不丢，但会重新下载（新文件给未登记的旧文件让位，加后缀）。
- **想恢复旧命名**：没有自动工具。`index.tsv` 每行是 `哈希 / 音质 / 主干 / 扩展名`，可据此写脚本改回 `<哈希>-<音质>.<扩展名>`。

### 待用户决定（已并入第九节第 20–23 项）

- **92 个旧命名文件**（30 个等下次换队列后自动改；62 个没有内嵌标签，播到才改）。要不要对没标签的走接口查曲名歌手一次性改完——我建议不要（启动期连发接口有频控风险）。
- **`cover-cache` 里 2045 个旧缩略图**（约 25MB）只能等浏览到才改名。要不要升级时直接清掉（按需重下）。
- **歌手分隔符两种写法并存**：按内嵌标签改名的用 `／`（标签里是 `/`），播放时收编与新下载用接口的 `、`。要不要统一成接口写法。
- **提交**：建议第 8 笔 `feat(cache)`，见下。

### 提交建议增补

| # | 范围 | 文件 |
|---|---|---|
| 8 | `feat(cache)` 缓存文件改叫曲名 | 新：`sidecar/CacheNames.kt`、`CacheIndex.kt`、`AudioTags.kt`、`CacheMigration.kt`；改：`sidecar/AudioCache.kt`、`CacheQuota.kt`、`host/CacheEvictionGuard.kt`、`host/TrackWatcher.kt`、`KugouLitePlugin.kt`、`ui/CoverLoader.kt`、`CacheManagePage.kt`、`CollectionRow.kt`、`CommonUi.kt`、`AlbumPage.kt`、`DiscoverSectionCard.kt`、`DiscoverPage.kt`；测试：新 `CacheNamesTest`、`CacheIndexTest`、`AudioTagsTest`、`AudioCacheDisplayNameTest`、`CoverLoaderNamingTest`、`TestAudio.kt`，改 `AudioCacheQualityTest`、`CacheHitLruRenewalTest`、`G7CacheAliveProbeTest`、`CacheQuotaSidecarEvictionTest`、`CacheEvictionGuardTest` |

### 本会话新增踩坑（接第十七节的 27–42）

43. **「改完源码再跑构建」两次编译到的不是最新内容**（我的推断，没有复现）：同一批工具调用里先改文件再启动构建，两者可能并行。现象是「明明修了还是红」，看编译产物的时间戳和内容才发现是旧的。改完源码后的构建放到下一批发，启动前 `sleep 2`。
44. **轮询循环的预算必须小于工具超时**：循环跑到超时，工具用 Ctrl+C 结束命令，会连带打断 WMI 起的那个 `cmd`（日志末尾出现 `^C`），锁目录 `gradle-Kugou_Lite_SPW-b1.lock` 不释放，之后的启动全在等锁。现在的做法：循环 36 × 5 秒、工具超时 290 秒；发现残留锁，先确认没有 Gradle 客户端在跑（看 `java.exe` 命令行里有没有 `gradlew` 的 wrapper）再删。
45. **Gradle 日志要 `grep -a`**：当成二进制文件时 grep 不输出匹配行，`e:` 开头的编译错误会被漏看，误判成「编译过了、测试红」。
46. **Bash 工具一条命令有长度上限**：长 heredoc 被截断（Python 报 `EOL while scanning string literal`）。大段内容用写文件工具落盘，再用短命令拼接。
47. **带尾随 lambda 的函数不要把新参数加在最后**：`CoverLoader.load(url, onLoaded)` 把 `label` 加在末尾后，既有的 `load(url) { … }` 调用把 lambda 传给了 `String?`。lambda 永远放最后一个参数。
48. **`sorted()` 按码元比较**：`X.png` 与 `X [tag].png`，空格（0x20）排在 `.`（0x2E）前面，想当然写出的顺序是反的。无序集合的断言用 `toSet()`。
49. **Git Bash 的 `ls -la --time-style=full-iso` 每行 9 段**（日期、时间、时区各一段），文件名在下标 8；按 10 段解析会得到空表，后面的断言全部空过（这次核对脚本先犯了这个错）。逐行读文本时行尾的 `\n` 还留在最后一段上，要先 `rstrip` —— 不去掉的话文件名全带着换行，按扩展名筛出来是空的，同样空过。**解析结果先打一行计数**（这次是 `before=0` 才看出来）。
50. **`catch (Throwable) { null }` 会把越界也吃掉**：读 ID3 头少读一个字节，表现是「所有 ID3 用例返回 null」而不是异常。读不出来的原因靠临时在入口/各早退点打日志定位，定位完记得全部删掉。
51. **启动期既有配额 LRU 先于旧缓存扫描约 6 秒**：缓存超限的话，这一轮先按修改时间淘汰最旧的条目。旧命名下 `cover-*.img` 是独立条目，这次 6 首还活着的歌的封面文件被单独淘汰（内嵌封面不受影响，用到时重下）。新命名下封面是 sidecar，随音频同生共死，不会再这样。这是一次性的升级现象，没有为它改代码。
52. **Kotlin 非空智能转换不看 `?:` 的左值**：`val read = readQueueState(); val list = read?.list ?: return null` 之后 `read` 仍是可空，要写成 `val read = readQueueState() ?: return null`。

## 十九、TTML 行尾时间被舍去（用户 2026-12-06 上午报「转换成 TTML 疑似舍去了行尾部时间」；2026-12-06 11:46 装机）

### 问题与修法

- 用户反馈 AMLL 的 TTML 里行尾时间不对。查实两条路径都错了：
  1. **缓存重放路径**（增强 LRC → TTML）：缓存的增强 `.lrc` 每行末尾带行结束时间戳（`…dewdrop<00:02.67>`），`fromLrc` 没用它，`<p end>` 直接取「下一行的开始」。
  2. **KRC 路径**：`<p end>` 取「行时长加到行起点」，而不是「末词唱完的时刻」，带间奏的行会拖长。
- 修法：`fromLrc` 优先用行尾时间戳（缺了才退回下一行起点）；`fromKrc` 用末词结束时刻。两条路径现在同源语义：**行结束 = 末词唱完**。
- TDD：先写 `TtmlCodecTest`（红阶段 20 项 6 败，败的正是这两条路径 + 同一首歌两路径时刻不一致），再修。全量 **168 类 / 1245 项 / 0 失败**（基线 1239，新增 6 项）。

### 装机与真机证据

- 新包 `864f4609…` 于 2026-12-06 11:46 装机（回滚包：上一版 `e3a04a6e…` 在 `.dsh-import-tmp/b1-names-build/`，TTML 修复版归档在 `.dsh-import-tmp/b1-ttml-build/`）。
- 装机后 11:46:14 新会话启动：插件正常加载，宿主恢复的队列直接命中曲名缓存出声；11:46:29 起 3 次「已提交 TTML（selectLyrics）」。日志里的「AMLL 拒绝真实 path 与空 path」是已知上游缺陷（AMLL 侧 currentIdentity 为 null），与本次改动无关。
- 行尾时间的逐字正确性由单元测试覆盖；真机上 AMLL 渲染效果未人工核对（需要用户看一眼歌词是否与演唱同步、间奏不再拖行）。

### 提交建议增补

| # | 范围 | 文件 |
|---|---|---|
| 9 | `fix(lyrics)` TTML 行尾时间 | 改：`sidecar/TtmlCodec.kt`；测试：改 `TtmlCodecTest` |

## 二十、播放历史「上报成功但历史里看不到」（用户 2026-12-06 中午报；2026-12-06 12:01 装机，待用户确认）

### 诊断

- 旧实现只发孤 `end`（攒够阈值 60s 发一次），服务端回成功、插件记「上报完成」，但不进播放历史。
- 对照 MD3（`build-research/md3src-full/.../listen_report_service.dart`，实证能进历史）：它**切歌先报 `start`、结束再报 `end`**，`/user/listen/report` 是成对的播放会话。
- id：MD3 传的是 `albumAudioId`；我们传 `mixSongId`，缺失时直接跳过。

### 改动

- `ListenReporter` 新增 `startFn`：每曲**首个出声采样**发一次 `start`，失败不重试（MD3 同款）；`skip` 过的、禁用的不发。
- `KugouApi.reportListenStart`（`reportListenEnd` 加 `event` 参数，start 不带 duration/state）。
- `TrackWatcher.feedListenReporter`：`mixSongId` 缺失时退 `albumAudioId`，两者都没有才跳过。
- start 结果加一条 INFO：`播放历史上报 start：<id> → 成功/未确认`。

### 真机证据（新包 `871fce44…`，回滚包 `864f4609…` 在 `.dsh-import-tmp/b1-ttml-build/`）

```
12:04:19.118  /user/listen/report 网络错误：Read timed out      ← start（客户端 10s 读超时）
12:04:19.119  播放历史上报 start：324516457 → 未确认
12:05:18.241  播放历史上报完成：kugou-F9B45F75…（阈值 60s）      ← end 第一次就成功
```

旧包的规律是每首 end「先超时、重试才成功」；新包 start 之后 end 一次过，说明 start 已被服务端收下。**历史页里是否真的出现这一首，还没核对**（需要用户刷新播放历史页）。

### 遗留

- 这个接口每首的**第一个请求**必读超时（约 10s，卡住轮询线程；期间切歌监听延迟）。可以查 rust 边车的超时与 CDN/代理，或把上报挪出轮询线程。
- 日志「播放历史上报未确认成功（保留累计值…重试）」在**时长还没攒够**时也会打一条（旧逻辑，只要没触发上报就打），有误导，应改成只在真正失败后打。
- 测试：全量 168 类 / 1251 项 / 0 失败（新增 6 项 start 契约）。提交并入第 10 笔 `fix(history)`：`host/ListenReporter.kt`、`sidecar/KugouApi.kt`、`host/TrackWatcher.kt`、`host/ListenReporterTest.kt`。
