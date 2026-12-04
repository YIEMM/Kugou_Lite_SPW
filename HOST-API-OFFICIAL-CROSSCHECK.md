# 官方 Workshop API 对照报告（补遗：1.20.0 变更）

> 依据：https://github.com/Moriafly/spw-workshop-api（官方源码）+ https://saltplayer.com/workshop/
> 补充上一份 `HOST-API-1.20.0-CHANGES.md` 的逆向结论。

---

## 一、版本对照（关键发现）

| 项 | 插件当前 | 官方仓库（最新） | 宿主 1.20.0 要求 |
|---|---|---|---|
| `spw-workshop-api` | **0.1.0-dev23** | **0.1.0-dev25** | ≥ dev24（`Playback.isPlaying` 起） |
| Gradle 插件 `com.xuncorp.spw.workshop` | **0.1.0-dev23** | **0.1.0-dev25** | 同上 |
| `compose-multiplatform` | **1.12.1** | **1.13.0** | — |
| `salt-ui` (`io.github.moriafly:salt-ui`) | **未引入** | **3.1.0** | — |
| Kotlin | 见 `libs.versions.toml` | 2.4.20 | — |
| Java / JVM Target | 见构建 | **25** | — |

**最重要的一条：插件从未把 `salt-ui` 作为依赖引入**，而是一直靠反射调宿主 `com.moriafly.salt.ui.*`。
这正是本次宿主升级后 `Card`/`Text`/`Item` 全部解析失败的结构性原因 ——
官方 API 本来就允许 `compileOnly(salt-ui)` 直接编译调用，不需要反射。

---

## 二、宿主 1.20.0 新增/变化的公开 API

以下均来自官方 `WorkshopApi.kt` 的 `@SinceApi` 标注：

### 2.1 新增：`Playback.isPlaying()`

```kotlin
@SinceApi("1.20.0", "0.1.0-dev24")
fun isPlaying(): Boolean
```

**对本插件有直接价值**：
- 现在的「歌曲卡住不动」判断只能靠 `getCurrentMediaItem()` 变化推测，拿不到真实播放状态。
- 有了 `isPlaying()` 就能在切歌后主动确认「到底播了没」，把 G10/G11 的补 play 逻辑从「盲补」变成「确认后补」。

### 2.2 新增：`HookRegistrar`（0.1.0-dev22 起，`@UnstableSpwWorkshopApi`）

```kotlin
@SinceApi("1.19.0", "0.1.0-dev22")
val hookRegistrar: HookRegistrar
```

官方文档（saltplayer.com/workshop/hook）说明的核心能力：

| 方法 | 用途 |
|---|---|
| `hookMethod(className, methodName, parameterTypes) { before/replace/after }` | Hook 普通方法 |
| `replaceComposable(className, methodName, inClass) { }` | **替换**宿主某个 Composable |
| `afterComposable(className, methodName, inClass) { }` | 在宿主 Composable 后**追加**内容 |

**这是页面注入的官方正道**。当前插件用 `CLASS_TRANSFORM` 权限 + 自研 ASM 字节码改写来注入页面，
而官方早就提供了 `replaceComposable`/`afterComposable`。

⚠️ 官方文档明确指出：
> UI Hook 要求 `inClass` 中存在唯一匹配的目标调用。**目标名称和签名可能随宿主版本变化，应明确插件支持的宿主版本。**

也就是说：即使改用官方 Hook API，**目标 Composable 的名字仍可能变**（本次就是 `Card` → `Card-T042LqI`）。
但 `replaceComposable` 的定位由**宿主自己**完成，插件只需传字符串，不需要自己反射匹配 —— 出错时是宿主报错，比插件静默失败可诊断。

### 2.3 已有但插件未用：`Manager.isPermissionGranted()`

```kotlin
@SinceApi("1.19.0", "0.1.0-dev21")
fun isPermissionGranted(permission: PluginPermission): Boolean = false
```

插件现在靠「调用失败抛 `PluginPermissionDeniedException`」来判断权限，可以改成提前查询。

### 2.4 已有但插件未用：`Library` 分页查询

```kotlin
fun getTrackById(id: String): CompletionStage<MediaItem?>
fun getCoverById(id: String): CompletionStage<ByteArray?>
fun getAllTracks(): CompletionStage<List<MediaItem>>
fun getTracks(afterId: String?, limit: Int): CompletionStage<List<MediaItem>>
```

`getTracks(afterId, limit)` 是**游标分页**，正好可以用于本插件的分页补全工作（P2 剩余项）。

---

## 三、本次 API 破坏的官方解释

逆向得到的结论（`Card-T042LqI` 等）与官方行为一致，但**官方从未承诺过 SaltUI 的方法名稳定**。

`salt-ui` 是 Moriafly 独立维护的 Compose 组件库（`io.github.moriafly:salt-ui:3.1.0`），
入口名的 `-hash` 后缀是 **Kotlin 对 value class 的 JVM 名称改写**，属于编译器行为，
不是 SPW 的混淆策略 —— 所以它会在**任何** salt-ui 版本变更时改变。

**结论：靠反射调 SaltUI 是不可持续的做法。** 正确做法是 `compileOnly(salt-ui)` 直接编译调用，
让编译器在编译期就锁死方法名；宿主版本不匹配时会在类加载期直接报 `NoSuchMethodError`，
而不是运行到组合期才静默失败。

---

## 四、建议的迁移路线（按优先级）

### P0 — 升级 API 依赖（低风险，立即可做）

```toml
# gradle/libs.versions.toml
spw-workshop-api = "0.1.0-dev25"
compose-multiplatform = "1.13.0"
```

```kotlin
// build.gradle.kts
id("com.xuncorp.spw.workshop") version "0.1.0-dev25"
```

收益：拿到 `isPlaying()`、`isPermissionGranted()`，并为后续 hook API 铺路。

### P1 — 引入 `compileOnly(salt-ui)`，消灭反射（结构性修复）

```kotlin
// gradle/libs.versions.toml
salt-ui = "3.1.0"
salt-ui = { group = "io.github.moriafly", name = "salt-ui", version.ref = "salt-ui" }

// build.gradle.kts
compileOnly(libs.salt.ui)
```

然后把 `HostSalt` 里的反射调用改成直接调用 `com.moriafly.salt.ui.Text(...)` 等。
`HostSalt`（537 行 + 各种签名常量）可以整体删除。

⚠️ 需要确认：宿主运行时提供的 salt-ui 版本必须与 `compileOnly` 的版本一致，否则会 `NoSuchMethodError`。
建议与宿主发布节奏同步升级。

### P2 — 评估迁移到官方 Hook API

用 `replaceComposable` / `afterComposable` 替代自研 ASM 注入。
收益：不用维护 `CLASS_TRANSFORM` 字节码逻辑，官方保证兼容性。
代价：需先验证 `inClass` 定位在 1.20.0 上可用；官方 API 仍标 `UnstableSpwWorkshopApi`。

### P3 — 用 `isPlaying()` 改进 G10/G11 的补 play

当前逻辑是「切歌后延迟补 play，最多 2 次」，属于盲补。改成：

```kotlin
// 伪代码
scheduleDelayedPlay {
    if (!WorkshopApi.playback.isPlaying()) {   // 真的没在播才补
        play.invoke(ctrl)
    }
}
```

这样既能修「卡住」，又不会在正常播放时多余地打断。

---

## 五、与逆向报告的关系

| 结论 | 逆向报告 | 官方对照 |
|---|---|---|
| 入口名变成 `-hash` 后缀 | ✅ 实测 | ✅ 确认是 Kotlin value class 改写，非 SPW 混淆 |
| `Item` 第 13 参数变 `ItemArrowType` | ✅ 实测 | ✅ 官方 salt-ui 3.1.0 确有此类 |
| 已做的兼容判定 | ✅ 已实现并全绿 | ⚠️ 只是**权宜之计**，正确解法是 P1 的 compileOnly |
| 混淆码点每版变 | ✅ 实测 | ✅ 官方文档也提示「应明确插件支持的宿主版本」 |

**当前已提交的 `a8f3fc8` 是有效的应急修复**（让 1.20.0 能跑），
但 P0/P1 才是根治。建议尽快排期。

---

*报告生成于 2026-12-04。官方仓库 clone 在 `_spw-workshop-api/`（临时，可删）。*