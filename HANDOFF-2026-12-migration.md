# 交接文档 — MD3Music 功能迁移与分页补全（2026-11-29 ~ 12-05）

> 面向接手的新会话。读完这一份即可继续，不需要回看历史对话。

---

## 一、当前状态速览

| 项 | 值 |
|---|---|
| 仓库 | `F:/out_git/Slat_Player_Connect_Kugou_Plugin/Kugou_Lite_SPW` |
| 分支 | `feature/amll-interop` |
| HEAD | `main` = `27c2cd5`（与 `origin/main` 相同）。**当前工作不在 main**：在 worktree `Kugou_Lite_SPW-b1`（分支 `feature/p2-paging-b1`，自 `27c2cd5` 拉出），先读 `HANDOFF-B1-paging-2026-12-05.md` |
| 工作树 | main **clean**；b1 **未提交**（37 个已跟踪文件有改动 + 37 个新文件：分页两项 + 封面修复 4b/4c/4d + 写标签竞态修复 + 队列地址回填 + 播放栏缓冲胶囊 + 缓存文件改叫「曲名 - 歌手」，全部完成，见批次 md 第十六、十七、十八节） |
| 测试基线 | 最近一次 lead 全量（b1，含全部未提交改动）：**168 个测试类 / 1239 项 / 0 失败 / 0 错误**（`names-full1`，2026-12-06 01:31） |
| 产物 | 线上装机 = `.dsh-import-tmp/b1-names-build/plugin-cn.spw.kugou.lite-0.3.0.spmod`（sha256 `e3a04a6e…`，2026-12-06 01:37 装机，含分页 + 封面修复 + 写标签竞态修复 + 队列地址回填 + 缓冲胶囊 + 缓存改名；缓存改名在真机上已迁移 397 个文件、逐文件核对通过，**点歌命中缓存的路径还没真机验证**）；**回滚包** `…pre-rename-5fccf3ff.spmod` 同目录（上一版，缓存还是旧命名）；分批单独产物 `.dsh-import-tmp/b1-build/`（sha256 `c5066a63…`） |
| 未推送 | **0 笔**（main 与 origin/main 同在 `27c2cd5`）；b1 上的改动尚未提交，按 R12 不自动 push |
| 账本 | `.superpowers/sdd/g3-plan/progress.md`（每任务完成有 `## Task N: complete` 记录） |
| 计划 | `.superpowers/sdd/g3-plan/plan.md`（Task 1-33 清单） |

**构建**（必须带这两个环境变量）：
```cmd
set JAVA_HOME=C:\Users\Y.I\AppData\Roaming\.hmcl\java\windows-x86_64\graalvm-25.0.3-jdk
set GRADLE_USER_HOME=F:/out_git/Slat_Player_Connect_Kugou_Plugin/Kugou_Lite_SPW/.gradle-home
cd /d F:/out_git/Slat_Player_Connect_Kugou_Plugin/Kugou_Lite_SPW
call gradlew.bat test plugin
```

---

## 二、已完成项（15 笔功能提交 + 1 笔本文档）

### 分页完整性（用户报告项）

| 提交 | 修复 | 根因 |
|---|---|---|
| `de1f443` | 刷歌推荐滚到底不追加 | **三重根因**：①游标按上游批条数而非新增数推进；②整批重复一次就判干涸且补批 pagesize=4 装不满一屏；③详情页渲染本地 allSongs 不跟随会话 |
| `fe148d2` | 搜索单曲只能看 30 首 | 无任何翻页逻辑；页码按「已请求页数+1」记账（不能用本地条数整除，服务端 pagesize 少回会错位重拉） |
| `cce7641` | 歌手页只显示第一页 30 条 | `artistSongs`/`artistAlbums` 一次性 load；改分页循环拉全，上限 10 页/300 首 |
| `4b0781f` | 榜单只显示前 50 首（TOP500 少 450） | `rankSongs` 只调一次；榜单**无可信 total**，改「满页续拉 + cap 由 songcount 推导」 |

### 功能迁移

| 提交 | 功能 | 关键点 |
|---|---|---|
| `bc8a969` | vip_status 移植福利页 | 多条 VIP 记录取最晚到期（上游真实 bug：签到短期会员会顶掉长期会员） |
| `7986ec4` + `bf92bf9` | 歌曲成绩单弹层 + 详情页接线 | `/song/ranking` 纯透传；DataTableRow 可选 `onRanking` 参数（不影响现有调用点） |
| `67ede18` | 歌单收藏按钮转正 | 长按弹歌单选择器；`planPlaylistSubmit` 幂等矩阵（多一次 add 就是一次上游写操作、多一次 remove 可能删掉用户自己的歌） |

### 缓存与稳定性

| 提交 | 修复 | 根因 |
|---|---|---|
| `9de755f` | 队列歌曲被 LRU 淘汰后播放失败/歌词丢失 | **三件套原子化**：淘汰时音频+同名 lrc/krc+登记同生共死；+邻位 ±4 首豁免；+死登记现场重取流；+G15 上报日志状态门 |
| `3cc45f7` | **下载一半停止→文件损坏无法播放** | `download()` 只判 `total > 0`，网络中断时 `read` 返回 -1 让循环**正常** break，截断文件被当完整缓存（`isPlausibleAudio` 只查 8KB+魔数，半截 mp3 完全通过）→ 永久坏缓存、永不重下。改 `downloadLooksComplete` 与 Content-Length 严格比对 |
| `968d38d` | **无缓存时偶发不加载封面** | ①`load()` 里 `if (!inFlight.add(url)) return` —— 后来者直接返回**且不回调**，先到者失败则永久空白；②`rememberCover` 失败后 key 不变永不重试。改 waiters 广播 + 指数退避重试（3 次上限） |

### 收藏分页

| 提交 | 修复 | 根因 |
|---|---|---|
| `5d4f02e` | 收藏 500+ 后红心误判 | `isFavorite` 只拉第一页 500 条，第 501+ 首永远判未收藏。三处判定改循环拉全 |
| `5794e7b` | 大歌单取消收藏报「找不到这首歌」 | `lookupFileId`/`songInPlaylist` 走 ownList 数据源，其 `total` 兜底用解析后 `songs.size`（< rawCount）→ `loaded >= total` **提前判底**。统一改走 gid |

### 删除项

| 提交 | 内容 |
|---|---|
| `9c2bbff` → `5ae83f0` | 睡眠定时功能（55 用例 / 1253 行）**已按用户要求 revert**。原因：Kotlin 侧无播放完成事件可挂，只能用切歌事件代理，代价是「手动点下一首会提前暂停」。**不要再实现。** |

---

## 三、未完成项（按用户勾选的 33 项清单）

原始清单在 `.superpowers/sdd/g3-plan/plan.md`，勾选项在 task brief 的 G3。已完成 9 项，剩余：

**T1 剩余（8 项）**：3 每日推荐历史回看 / 4 新歌速递 `/top/song` / 5 曲谱单曲入口 / 6 相关推荐 `/audio/related` / 8 手机验证码登录 / 9 登录设备管理 / 10 黑名单 / 11 外部歌单链接导入 / 12 我的音乐专辑歌手收藏分类

**P2 其余**：广场滚动加载 / 历史 bp 游标 / userPlaylists 翻页 / 专辑链路统一 / 常量上调 / FM 兜底

**T2（11 项）**：16 下一首播放+队列面板 / 15 评论只读 / 17 场景音乐完整页 / 18 编辑精选 IP / 19 听歌排行 / 20 用户中心页 / 21 云盘管理页 / 23 识曲 PCM 指纹 / 26 发删评论 / 28 音质实时切换 / 29 榜单页 UI 增强

**T3（3 项）**：30 一起听完整版 / 32 MV 播放（**依赖 `https://github.com/GaBoron/SPW-Media-Runtime` 接入，不 clone 内嵌**：编译期只引 Maven Central 的 `io.github.gaboron.spwmedia:spw-media-sdk`（可选 `-compose`），运行期依赖用户在创意工坊里导入并启用的独立 Runtime 插件，经其版本化公共 API 调 libmpv；Runtime 缺失须可诊断降级（`DEPENDENCY_MISSING`），不得把 Runtime 源码拷进本仓。2026-12-05 用户更正，原「须先 clone 调研」作废）/ 44 批量版权校验 `/privilege/lite`

**已知遗留小补**：
- `QueueIndexPolicy` 路径校验只接了 `appendToQueue`；`fillQueuePathsAsync`/`removeFromQueue` 的 `cachedLocalPath` 未过校验（既有行为，fill 失败兜底）
- `CacheQuota` 的封面目录仍走通用 enforce（无邻位豁免，可接受）

---

## 四、踩坑经验（血泪，务必先读）

### 1. 子代理并发构建会互相毁掉测试结果
**现象**：合并验证报 `in-progress-results-generic.bin` NoSuchFileException，但所有用例都 PASSED。
**原因**：两个 agent（或 agent 与 lead）同时跑 gradle，抢同一个 `build/test-results` 目录。
**对策**：① 给实现者的指令里**明确禁止跑全量 test**（只跑 `--tests` 自己的类）；② lead 跑全量前先确认无 agent 在跑；③ 必要时 `rm -rf build/test-results/test` 再跑。

### 2. 同一任务双分派会互相覆盖文件
**现象**：两个 agent 写同名文件，A 的 `object FavoritePaging` 被 B 的顶层函数版覆盖，全仓编译不过。
**教训**：**一个任务只派一个实现者**。若想要交叉复查，明确另一方**只读**。
**收益**：交叉复查确实抓出了单路自测发现不了的两个高危缺陷（`failed` 标志漏判、ownList total 提前判底）——都是"不抛异常、测试也绿"的类型。若保留复查，务必约定只读。

### 3. 真机日志被单元测试污染
**现象**：`kugou-lite.log` 里出现 `H4-flac.flac`、`等待并发下载超时（400ms）`、`已删除缓存 AAA-128.mp3`、`[exec] boom`。
**原因**：测试运行时 `Diag` 写到了生产日志目录。
**教训**：排查真机问题时，先确认日志条目是否来自测试。`H4-flac.flac` 来自 `AudioCacheSingleFlightTest:105`，`400ms` 来自 `:108`。**改进建议**：测试运行时把 Diag 静音或重定向。

### 4. 修复会撞上"缺陷锁定测试"
**现象**：修好封面并发 bug 后 `BugProbeTest probe09` 红了。
**原因**：该用例是**缺陷锁定测试**，断言"第二个订阅者永远收不到回调"，注释里写着"若有人把去重改成订阅者广播，断言会先红"。
**对策**：这类测试要**翻转断言**（不是删掉），并在注释里写明翻转原因与日期。

### 5. 子代理会卡死 / 断网会中断
**现象**：agent 运行 1 小时零落盘；断网导致 agent 被杀（但**文件已落盘**）。
**对策**：① 提示词里写死「读码 ≤5 分钟必须开始写文件」；② 先写测试文件（编译失败就是红），不要长时间只读；③ agent 中断后先 `git status` 看落盘情况，代码常在，由 lead 接管验证。

---

## 五、可复用的分派提示词模板

### 模板 A：功能实现（标准）

```
# 全局约束（必须遵守）
- 仓库 F:/out_git/Slat_Player_Connect_Kugou_Plugin/Kugou_Lite_SPW，分支 feature/amll-interop，
  HEAD=<当前HEAD>，工作树必须干净（先 git status，脏则停下报告）。
- 构建：JAVA_HOME=C:\Users\Y.I\AppData\Roaming\.hmcl\java\windows-x86_64\graalvm-25.0.3-jdk
       GRADLE_USER_HOME=<repo>\.gradle-home
- 跑测试：.cmd 放 F:/out_git/Slat_Player_Connect_Kugou_Plugin/.dsh-import-tmp/（带你的后缀），
  PowerShell WMI 后台启动：
    powershell -NoProfile -Command "([WMICLASS]\"Win32_Process\").Create('cmd /c <path>.cmd')"
  日志重定向 + 短轮询（单次等待 ≤5 秒）。只跑 --tests 你自己的测试类。
  ⚠️ **严禁跑全量 test**（会和 lead 抢 build/test-results，已多次造成假失败）。
- R16 TDD：先写测试跑出红，再写实现转绿。R15 中文注释写「为什么」。
  R17 红线：所有酷狗通信只在 sidecar/rust，Kotlin 不得直连酷狗域名或复刻签名。
- 改动**留工作树，不提交不 push**。lead 统一合并。

# 时限纪律（重要）
读码分析合计 ≤5 分钟就必须开始写文件。先落测试文件，再落实现，再跑测试。
禁止长时间只读不写、禁止反复大重构。

# 你的任务：<填具体项>
## 已核实事实（lead 已查，直接用，不要重查）
<填 file:line 证据>
## 要做
1. <纯逻辑可测函数>
2. <接线>
3. <UI>
## 验收标准
- 新测试类全绿（--tests 过滤）
- 既有相关测试不红
- 工作树只有你这条线的文件

# 返回报告（必须包含）
1) 改动文件清单 2) 新增/修改测试与用例数 3) 单测 XML 结果（tests/failures/errors）
4) 关键决策 5) 如有裁决：Ruling: 决定 — 理由 — 代价
```

### 模板 B：只读盘点

```
# 任务：只读盘点 <范围>
## 铁律：**你只能读，不能写任何文件**（不新建、不修改、不提交）。
## 产出
1. 差值表：对照上游 MD3Music（F:/out_git/Slat_Player_Connect_Kugou_Plugin/_md3-upstream-v641/md3）
   逐项列出「上游有什么 / 我们有什么 / 差在哪」，每项带 file:line 证据。
2. 优先级建议：P0（用户报告）/ P1（高频）/ P2（长尾），标注每项预估成本与风险。
3. 不要给实现方案，只给事实与差值。
```

### 模板 C：交叉复查（只读）

```
# 任务：只读复查 <另一个 agent 的改动>
## 铁律：**你只能读，不能写任何文件**。
## 重点查
1. 失败路径是否正确处理（尤其「不抛异常但返回失败标志」的分支）。
2. 数据源选择是否会导致上限/总量提前判定。
3. 既有语义是否被破坏（对照既有测试）。
4. R22：失败时是否有可诊断降级，不静默吞掉。
## 产出：逐条列出「通过 / 有问题（带 file:line + 为什么）」，不要修改代码。
```

---

## 六、下一批建议起点

按用户确认的顺序（分页 → T1 → T2 → T3），建议下一批：

1. **P2 其余分页**（广场滚动 / 历史 bp 游标 / userPlaylists 翻页）——与已完成的分页主线同源，模式可直接复用 `DetailPage`/`SearchPage`/`RankPaging`。
2. **T1#3 每日推荐历史回看** + **T1#4 新歌速递**——都是既有 rust 端点（`/everyday/recommend`、`/top/song`）加 UI，成本低。
3. **T2#16 下一首播放+队列面板**——用户标了「推荐」，但需真机验证宿主插拔。

**每批流程**：分派 1-2 个实现者（**不同任务、文件集互斥**）→ 等回落盘 → lead 跑全量 → 分批 R14 提交 → 继续。

---

## 七、需要用户决定的事

1. **14 笔提交是否 push 到 origin**（R12：不自动推）。
2. **是否继续按序推进剩余 24 项**。
3. 睡眠定时已删除，若用户想换一种实现方式（如「到点降低音量」而非暂停），需要重新设计。
4. **后续会话新增的待决项**在 `HANDOFF-B1-paging-2026-12-05.md` 第九节第 9–23 项：封面修复 / 写标签竞态 / 缓冲胶囊 / 队列地址回填 / 缓存改名的提交与并回、胶囊样式确认（23:24 已换成宿主玻璃，背景实测真的模糊）、胶囊玻璃与播放栏共用、酷狗风控提示、测试依赖、缓存改名剩下的 92 个旧文件与 2045 个旧缩略图、歌手分隔符等。缓冲胶囊的现状在同文件第十七节，缓存改名在第十八节。
   **接手先看**：`host/BufferBarInjection.kt` 里 `BufferIndicator.ALWAYS_ON` 仍是 `true`（用户要求常驻以便看样式），**提交前必须改回 `false`** 并重新全量 + 装机。

---

*文档生成于 2026-12-05，对应 HEAD `968d38d`，测试基线 146 类 / 943 项 / 0 失败；状态表最后更新于 2026-12-06 01:50（b1 未提交改动的基线 168 类 / 1239 项 / 0 失败）。*
