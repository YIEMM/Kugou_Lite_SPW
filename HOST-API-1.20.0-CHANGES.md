# 宿主 1.20.0 API 变更报告（2026-12-04）

> 宿主从 **1.19.3** 升级到 **1.20.0**。本报告记录实测到的 API 变化、对插件的影响、以及已做的适配。

---

## 一、宿主基本信息

| 项 | 值 |
|---|---|
| 版本 | **1.20.0**（`.jpackage.xml` 的 `app-version`） |
| jpackage 版本 | 25.0.4.1 |
| 主类 | `MainKt` |
| 可执行文件时间 | 2026-12-04 16:06 |
| 类归档位置 | `app/ffmpeg-x64.dll`（**扩展名是 .dll，实际是 ZIP/JAR**，45199 个条目） |
| AOT 缓存 | `app/voxzen.aot`（115.8 MB，非 ZIP，含编译产物） |
| 运行时 | `runtime/`（jlink，仅 20 个 JDK 标准模块，不含宿主类） |

> **探查要点**：宿主自己的类**不在** `runtime/lib/modules`（那里只有 JDK），也不在独立 jar 里，而是打包进 `app/ffmpeg-x64.dll` 这个伪装成动态库的归档。验证方法：读文件头，`504b0304` = ZIP。

---

## 二、API 变更清单

### 2.1 【重大】`@Composable` 入口命名规则变了

**这是本次升级影响最大的一项，直接导致插件 5 个 SaltUI 组件全部解析失败。**

旧宿主把所有顶层 `@Composable` 函数统一重命名成**同一个码位 U+037F**，插件因此用等值比较 `m.name == "\u037F"` 找入口。

新宿主改成了 **Kotlin 对 value class 的名称改写后缀**：`<源名>-<base62哈希>`。

javap 实测（提取自 `app/ffmpeg-x64.dll`）：

| 类 | 新宿主实际方法名 | 形态 |
|---|---|---|
| `com/moriafly/salt/ui/CardKt` | `Card-T042LqI` | 源名 + 单横线 + 7 位哈希 |
| `com/moriafly/salt/ui/TextKt` | `Text--4IGK_g` | 源名 + 双横线 + 7 位哈希（哈希本身以 `-` 开头时的转义） |
| `com/moriafly/salt/ui/ItemKt` | `Item-aXRzq64` | 源名 + 哈希 |
| `com/moriafly/salt/ui/ItemOuterKt` | `ItemOuterTitle` | **未改写**（单函数文件不触发） |

> **为什么这不是混淆**：`-hash` 后缀是 Kotlin/JVM 编译器的**稳定行为**——只要函数签名里出现 value class（`TextUnit`、`Color`、`Dp` 等），编译器就一定会加上这个后缀，用来区分 JVM 擦除后签名相同的重载。宿主每个版本都会重新生成，但**形态不变**。

**影响**：插件 `HostSalt.ENTRY` 的单一码位判定失效 → `Card`/`Text`/`Item`/`ItemOuterTitle` 全部「匹配 0 个」→ 日志 `[inject] 宿主原生组件不完整，放弃注入` → 插件 UI 整块不注入。

### 2.2 `Item` 第 13 个参数类型变了

| 版本 | 第 13 参数 |
|---|---|
| 1.19.3 | 混淆类型（插件用 `ANY` 通配，只校验非基本类型） |
| 1.20.0 | `com.moriafly.salt.ui.ItemArrowType`（**有名字的类**） |

插件原本用 `ANY` 通配，兼容（`ItemArrowType` 是引用类型）。**但这是个隐患**：一旦它变回基本类型，通配会失败。

### 2.3 【不影响插件】其余混淆码点全部变化

`HostTargets` 用「LDC 源码标记反查」的方式定位混淆类（R18/R19/R20），宿主重新混淆后**自动跟随**，无需改代码。实测变化：

| 目标 | 1.19.3 | 1.20.0 |
|---|---|---|
| CaptionButtons 调用方 | `androidx.compose.ui.ୡ` (U+0B61) | `androidx.compose.ui.ҹ` |
| AppNavigation 兜底点 | `androidx.compose.ui.Ɏ` (U+024E) | `androidx.compose.ui.Ƽ` |
| DebugCaptionButton | `androidx.compose.ui.ઈ` (U+0A88) | `androidx.compose.ui.ʅ` |
| MainWindow | `com.xuncorp.voxzen.desktop.Ԩ` (U+0528) | 已变化 |

**这正是 R18 预判的场景**：插件生产逻辑没受损（日志里的类名照常解析出来了），但**测试里写死的码点断言全部过期**。

---

## 三、插件反射定位点逐项状态

| # | 定位点 | 机制 | 状态 | 说明 |
|---|---|---|---|---|
| 1 | `HostSalt.card` | 签名匹配 + 入口名 | **已修复** | 入口名判定改为兼容两种形态 |
| 2 | `HostSalt.text` | 同上 | **已修复** | 同上 |
| 3 | `HostSalt.item` | 同上（含 `ANY` 通配） | **已修复** | 通配位置正好覆盖 `ItemArrowType` |
| 4 | `HostSalt.outerTitle` | 按源名取 | **已修复** | 新宿主未改写，改按 `Title` 关键字选 |
| 5 | `HostSalt.captionButton` | 签名匹配 | 仍可用 | 未被改写 |
| 6 | `HostSalt.back` | 签名匹配 | 仍可用 | 未被改写 |
| 7 | `HostTargets` 全部 `resolveByUniqueCaller` | LDC 源码标记反查 | 仍可用 | 自动跟随重混淆 |
| 8 | `NavigationBridge` | LDC 反查 | 仍可用 | 同上 |
| 9 | `PlaybackBridge` 的 7 个动作方法 | 结构检索 | 仍可用 | 日志确认「已解析播放控制器」正常 |
| 10 | `WorkshopApi` | 宿主提供接口 | 仍可用 | — |

---

## 四、已实施的修复

### 4.1 入口名判定（`HostSalt.kt`）

新增两个函数：

```kotlin
/** 单个名字是否是入口形态（不看所在类）。 */
internal fun isComposableEntryName(name: String): Boolean

/** 在具体类上下文里判断（解决无后缀业务函数的歧义）。 */
internal fun isEntryIn(name: String, allNamesInClass: Collection<String>): Boolean
```

规则：

1. **纯码位**（`U+037F`）→ 是入口（兼容旧宿主）
2. **`源名-hash`**（横线后 ≥4 位字母数字下划线）→ 是入口
3. **无后缀源名** → **仅当该类里没有任何带哈希后缀的入口时**才算入口

第 3 条是关键：`ItemKt` 里既有 `Item-aXRzq64`（入口）又有 `ItemTitle`/`ItemTip`（业务函数），如果无后缀名一律放行，会按签名误匹配到业务函数、画出错误的控件。`ItemOuterKt` 只有一个函数，无后缀名就是它。

### 4.2 测试与生产走同一判定

`HostSaltAbiTest` 原先自己写死 `val entry = 0x037F...` 复刻匹配逻辑。现在改为调用 `HostSalt.isEntryIn`，避免「生产改对了、测试还用过时假设」的假红。

### 4.3 码点断言改为结构断言

`HostTargetsTest` 里 4 处写死码点的 `assertEquals` 改成断言「落在预期包下 + 是非空具体类名」。理由：码点每版都变，写死会让每次宿主升级都产生假红，把真正的失效信号淹没。

### 4.4 诊断增强

`component()` 匹配失败时，现在会把**宿主实际的方法签名逐条列出**，而不是只说「匹配 0 个」。下次宿主再变，一眼就能看出差在哪。

---

## 五、验证

| 项 | 结果 |
|---|---|
| `SaltEntryNameTest`（新增） | 7 用例全绿 |
| `HostSaltAbiTest` | 8 用例全绿（对真实宿主归档） |
| `HostTargetsTest` | 全绿 |
| 全量 | **148 类 / 957 项 / 0 失败** |

---

## 六、下次宿主升级时的检查清单

1. 读 `app/.jpackage.xml` 拿版本号
2. 提取 `app/ffmpeg-x64.dll`（它是 ZIP）里的 `com/moriafly/salt/ui/*Kt.class`，用 `javap -p -s` 看入口名形态
3. 跑 `./gradlew test --tests "cn.spw.kugou.lite.host.*"` —— `HostSaltAbiTest` 是这道防线
4. 若 `HostSaltAbiTest` 红了，先看异常消息里的「实际候选」签名，与期望逐位对比
5. 若只是 `HostTargetsTest` 的码点断言红，那是假阳性，改结构断言即可
6. **装机后必须看日志有没有 `[inject] 宿主原生组件不完整`** —— 有这一行就是注入失败了

---

---

## 实施状态（已交付）

本文档记录的是**逆向排查阶段的应急修复**（提交 `a8f3fc8`）。
后续的结构性根治已完成，详见 `HOST-API-OFFICIAL-CROSSCHECK.md` 与 `HOST-API-P2-HOOK-CONCLUSION.md`：

| 阶段 | 提交 | 内容 |
|---|---|---|
| 应急 | `a8f3fc8` | 入口名判定兼容「码位 / valueclass 哈希后缀」两种形态 |
| 根治 | `c64e9be` | 引入 compileOnly(salt-ui:3.1.0)，四件套改直接调用，删除反射 |
| 增强 | `71ece94` | 用 isPlaying() 把补 play 从盲补改为确认后补 |

**最终状态**：HostSalt 中已无任何 salt-ui 反射（javap 验证）。

*报告生成于 2026-12-04，宿主 1.20.0。*