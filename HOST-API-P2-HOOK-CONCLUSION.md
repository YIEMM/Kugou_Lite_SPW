# P2 实测结论：官方 Hook API 早已在用，无需迁移

> 对应验收 A17。宿主 1.20.0 适配 P2。

---

## 结论先行

**不需要迁移。** 本插件从设计之初用的就是官方 `WorkshopApi.hookRegistrar`，
并不是「自研 ASM 注入」。之前的假设（以为用的是 ASM 字节码改写）是错的。

---

## 实测证据

### 1. 页面注入走的是官方 API

`src/main/kotlin/cn/spw/kugou/lite/host/PageInjection.kt`：

```kotlin
// L164：页面替换
pageHandle = WorkshopApi.hookRegistrar.replaceComposable(
    className = page.className,
    methodName = page.methodName,
    inClass = page.inClass,
    parameterTypes = page.parameterTypes,
    priority = 100,
    content = PageHook,
)

// L197：标题栏入口追加
titleHandle = WorkshopApi.hookRegistrar.afterComposable(
    className = title.className,
    methodName = title.methodName,
    inClass = title.inClass,
    parameterTypes = title.parameterTypes,
    priority = 100,
    content = TitleButtonHook,
)
```

### 2. 那 `org.ow2.asm` 依赖是干什么的

只服务于**一个官方 API 覆盖不到的场景**：`HostReplacementDefaults`。

官方 `replaceComposable` 的替换守卫**拒绝非零默认参数掩码**。宿主导航调用
`ModConfigScreen` 时 `viewModel` 走默认值 → `defaultMask=2` → 替换被静默回退，
插件页面根本不显示。

`HostReplacementDefaults.prepare()` 用 ASM 对这个**单一 site** 做最小手术，
把守卫的掩码检查放开。这是对宿主内部实现的适配，不是「用 ASM 做注入」。

### 3. Hook API 在 1.20.0 上可用

官方 API 源码（`_spw-workshop-api/api/.../hook/HookRegistrar.kt`）确认三个方法都在：

| 方法 | 行号 | 签名 |
|---|---|---|
| `hookMethod` | L44/51/57 | `(className, methodName, parameterTypes, priority, hook)` |
| `replaceComposable` | L75/84/91 | `(className, methodName, inClass, parameterTypes, priority, content)` |
| `afterComposable` | L115/124/131 | 同上 |

插件的 `compileOnly(spw-workshop-api:0.1.0-dev25)` 已能在编译期解析这些方法。

---

## 与官方文档的对照

官方文档（saltplayer.com/workshop/hook）写着：

> UI Hook 要求 `inClass` 中存在唯一匹配的目标调用。**目标名称和签名可能随宿主版本变化，
> 应明确插件支持的宿主版本。**

本插件的应对是 `HostTargets.resolveByUniqueCaller`：

- 不写死混淆名（R18）
- 用 LDC 源码标记（`原始全名 (文件.kt:行号)`）反查真实类名（R19/R20）
- 结果缓存（R21）
- 失败有可诊断降级（R22）

本次 1.20.0 升级实测：`HostTargets` 全部解析成功（`HostTargetsTest` 全绿），
说明这套机制**经受住了重混淆**。真正坏掉的只有 `HostSalt` 里对 salt-ui 的反射——
而那是 P1 已修复的问题。

---

## 判定表

| 问题 | 结论 |
|---|---|
| 官方 Hook API 在 1.20.0 可用吗 | **可用**（源码确认 + 编译期解析通过） |
| 插件当前用的是自研 ASM 注入吗 | **不是**，用的是官方 `hookRegistrar` |
| 需要迁移到官方 API 吗 | **不需要**，早就在用 |
| ASM 依赖能删吗 | **不能**，`HostReplacementDefaults` 依赖它处理默认掩码 |
| 本次升级 Hook 相关有失效吗 | **无**（`HostTargetsTest` 全绿） |

---

## 后续可优化项（不在本轮范围）

1. **`HostReplacementDefaults` 是长期技术债**：它靠 ASM 改宿主内部守卫，
   宿主一改实现就会坏。若官方未来支持「带默认参数掩码的替换」，应立刻删掉它。
2. **`priority = 100`** 是硬编码，若其它插件也用高优先级会互相覆盖。
   目前只有本插件用，暂不处理。

---

---

## 实施状态（已交付）

| 项 | 提交 | 状态 |
|---|---|---|
| P0 依赖升级 | `b56c03c` | ✅ 已实施 |
| P1 salt-ui 直连 + 删反射 | `c64e9be` | ✅ 已实施 |
| P2 Hook API 结论 | `a34c124` | ✅ 已实施（无需迁移） |
| P3 isPlaying 补 play | `71ece94` | ✅ 已实施 |
| 合回 + 推送 | `bec4059` | ✅ 已推送 origin |

**字节码级验证**（javap 从装机 spmod 提取）：

```
SaltUiKt       : invokestatic com/moriafly/salt/ui/TextKt."Text--4IGK_g"      ✅
                 invokestatic com/moriafly/salt/ui/CardKt."Card-T042LqI"      ✅
                 invokestatic com/moriafly/salt/ui/ItemKt."Item-aXRzq64"      ✅
                 invokestatic com/moriafly/salt/ui/ItemOuterKt.ItemOuterTitle ✅
                 getstatic    com/moriafly/salt/ui/ItemArrowType.Arrow        ✅
PlaybackBridge : invokeinterface WorkshopApi$Playback.isPlaying:()Z           ✅
HostSalt       : 残留 salt-ui 反射                                            无
```

**测试基线**：149 类 / 962 项 / 0 失败（合并后重跑）。

---

*结论生成于 2026-12-04，宿主 1.20.0，插件 dev25。*