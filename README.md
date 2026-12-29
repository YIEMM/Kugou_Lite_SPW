# Kugou Lite

[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)  
[![Sidecar: AGPL-3.0](https://img.shields.io/badge/Sidecar-AGPL--3.0-orange.svg)](sidecar/LICENSE)
[![Platform](https://img.shields.io/badge/Platform-Windows-lightgrey.svg)]()
[![SPW](https://img.shields.io/badge/Salt%20Player-1.20.0-green.svg)]()  
![Version](gemini是小猫娘/badge-version.svg)  
[![](https://img.shields.io/badge/powered_by-Gemini-8E75B2?style=flat&logo=googlegemini&logoColor=white)](gemini是小猫娘/Gemini小猫娘手册.md)  
![](https://img.shields.io/badge/powered_by-dsh-4D6BFE?style=flat&logo=deepseek&logoColor=white)

把**酷狗音乐**的曲库接入 [Salt Player for Windows](https://github.com/Moriafly/SaltPlayerSource)：
在宿主**导航内**用**原生 Salt 控件**渲染二维 Bento 网格发现页（私人 FM / 每日推荐 / 最近播放 / 热插拔自定义小组件），以及搜索、歌单、榜单、歌手、专辑、MV 播放与听歌识曲，点歌即在 SPW 里播放。

> 非官方第三方插件，与酷狗音乐、Salt Player 官方均无关联。仅供学习研究，请支持正版。

---

## 特性

| 能力 | 状态 |
| --- | --- |
| *(图例：✅ 已真机验证 ／ 🧪 代码完成待真机验证)* |  |
| 标题栏入口（原生 caption 按钮） | ✅ |
| 导航内页面（原生 Salt 组件） | ✅ |
| **二维 Bento 网格发现页** | ✅ 1~4 栏独立持久化坐标 + 自由拖拽落位 + 按格缩放 + 默认二栏精简一屏 |
| **自定义小组件热插拔引擎** | ✅ 支持 `.json` / `.jsonc` 声明式与 Kotlin/Compose `.zip` 代码包，多栏自动适配 |
| **历史播放歌单（长期持久化 + 独立搜索页）** | ✅ 同步原子落盘（最多 100 条）+ 站内实时模糊搜索 + 悬停一键播 |
| 私人 FM（4 档位 / 游标 / 去重 / 补货） | ✅ |
| 搜索（热搜 / 联想建议 / 综合 Tab） | ✅ |
| 歌单广场 / 排行榜 / 每日推荐（今日/风格/历史） | ✅ |
| 播放历史（按日期分组） / 听歌数据 / 有声书 | ✅ |
| 无限队列拼接墙（Folia Lattice） / 听歌识曲 | ✅ |
| 内置 MV 播放（`MvPlayerEngine`，零外部运行时依赖） | ✅ |
| 歌手页（热门 / 专辑 / 信息 + 关注） | 🧪 关注按钮待真机（API 已按契约实现） |
| 歌单管理（新建 / 删除） | 🧪 新建/删除已实现待真机；重命名上游 30203 不支持 |
| 收藏到「我喜欢」（♡ 一键切换） | ✅ |
| 扫码登录 / 手机号验证码登录（token 持久化） | ✅ |
| 取流（音质降级链 + 收藏页解锁） | ✅ |
| 逐字歌词 + 中文译文 + 封面内嵌 | ✅ |
| 播放队列 / 切歌自动补流 | ✅ |
| 设置（音质 / 缓存管理 / 福利签到 / 登出） | ✅ |
| 主题（浅色/深色与强调色跟随宿主） | ✅ |

---

## 架构

```
┌─────────────────────────────────────────────┐
│ Salt Player for Windows (GraalVM 25 jlink)  │
│                                             │
│  ┌───────────────────────────────────────┐  │
│  │ Kugou Lite 插件 (Kotlin, MIT)         │  │
│  │  · 运行时字节码解析 → 页面注入         │  │
│  │  · 原生 Salt 控件渲染                  │  │
│  │  · KugouApi (HTTP 客户端)              │  │
│  └──────────────┬────────────────────────┘  │
│                 │ JNI (C ABI)               │
│  ┌──────────────▼────────────────────────┐  │
│  │ kugou_bridge.dll (C, MIT)             │  │
│  │  · 转发 JNI 调用到上游 C 函数          │  │
│  └──────────────┬────────────────────────┘  │
│                 │ LoadLibrary + GetProcAddress│
│  ┌──────────────▼────────────────────────┐  │
│  │ kugou_server.dll (Rust, AGPL-3.0)     │  │
│  │  · tiny_http 本地服务                 │  │
│  │  · rustls + webpki-roots 自带根证书   │  │
│  └───────────────────────────────────────┘  │
└─────────────────────────────────────────────┘
```

**为什么用 Rust 而不是 Node**：早期版本用 pkg 打包的 Node 服务（`app_win.exe`，32.78 MB）。
改成 Rust 动态库后体积降到 **3.98 MB**（1/8），且**自带根证书**——宿主 jlink 运行时的
`cacerts` 不全会导致 JVM 侧 HTTPS 报 `PKIX path building failed`，Rust 侧完全不受影响。

### 许可证分层

| 范围 | 许可证 |
| --- | --- |
| 仓库根目录（Kotlin 插件、构建脚本、文档） | **MIT** |
| `sidecar/`（Rust 服务 + JNI 桥接） | **AGPL-3.0** |

两部分通过**动态库 + 稳定 C ABI** 交互。详见 [`NOTICE.md`](NOTICE.md) 与
[`sidecar/NOTICE.md`](sidecar/NOTICE.md)。

> `sidecar/rust/` 派生自 [zzyoxml/md3Music](https://github.com/zzyoxml/md3Music)（AGPL-3.0），
> 源码零修改，保留上游许可。

---

## 构建

### 前置要求

| 组件 | 版本 | 用途 |
| --- | --- | --- |
| JDK | 25 | 编译 Kotlin 插件 |
| Gradle | 9.8（用 `gradlew` 即可） | 构建 |
| Rust | ≥ 1.85（stable-msvc） | 编译边车 |
| Visual Studio | 2022+，含「使用 C++ 的桌面开发」 | 编译 JNI 桥接层 |

### 1. 构建原生组件

```powershell
cd sidecar
.\build_native.ps1
```

产出到 `src/main/resources/native/`：

```
kugou_server.dll    3.98 MB   Rust 边车（AGPL-3.0）
kugou_bridge.dll     132 KB   JNI 桥接层（MIT）
```

> **首次构建 Rust 可能遇到两个环境问题**（脚本里已处理）：
>
> - `cargo` 装到 `C:\Users\<u>\.cargo` 被安全策略拒绝 → 脚本改用工作区目录
> - MSVC 链接器报 `LNK1104`（`%TEMP%` 不可写）→ 脚本重定向 `TEMP`

### 2. 构建插件

```powershell
$env:JAVA_HOME='<你的 JDK 25>'
$env:GRADLE_USER_HOME="$PWD\.gradle-home"
.\gradlew.bat test plugin
```

产出 `build/libs/plugin-cn.spw.kugou.lite-<version>.spmod`（约 2.2 MB）。

> - `checkNativeLibs` 会校验两个 dll 是否存在，缺失时给出明确提示而不是打出残包。  
> - `buildVerifyHelper` 会 best-effort 构建 `sidecar/webview_helper/`（`verify_helper.exe`），失败仅告警不阻塞主构建。  
> - 日常开发可跑秒级核心回归：`.\gradlew.bat smokeTest`；如需指定宿主归档路径，可设置环境变量 `SPW_HOST_ARCHIVE`。

### 3. 安装

```powershell
$dst = "$env:APPDATA\Salt Player for Windows\workshop\plugins"
Copy-Item build\libs\*.spmod $dst -Force
```

重启 Salt Player，标题栏右侧会出现**频谱图标**，点击进入。

---

## 使用

1. 点击标题栏频谱图标进入 Kugou Lite 页面
2. 首次使用需在「账户」分组扫码登录（token 会持久化，之后免扫码）
3. 「搜索歌曲」输入歌名/歌手回车
4. 点击结果即可试听（P4 接入播放队列）

---

## 技术要点

### 运行时解析，不硬编码混淆名

宿主 UI 类被混淆成 Unicode 码点名的假 `androidx/compose/ui/` 包。插件用**两遍字节码解析**：

```
原始 Kotlin 名 →(LDC 源码标记)→ 声明类+方法+描述符 →(Methodref)→ 调用方 inClass
```

标记形如 `com.xuncorp.voxzen.ui.main.titlebar.MainTitleBar (MainTitleBar.kt:78)`。
不依赖任何版本号表，宿主升级后自动适配。工具在 [`tools/`](tools/)。

### 原生控件

所有可见控件都是宿主自己的 Salt 组件（`Text` / `Card` / `Item` / `ItemOuterTitle` /
`BasicCaptionButton` / `BasicScreenColumn` / `BasicScreenBackButton`），
因此明暗主题、间距、字号与宿主二级页面完全一致。

自宿主 **1.20.0** 升级后，项目已将早期的 537 行反射调用替换为 `compileOnly(libs.salt.ui)`（当前版本 `3.1.0`）编译期直连，
避免方法名哈希变化导致的运行期静默注入失败。

### 已踩过的坑

| 坑 | 现象 | 结论 |
| --- | --- | --- |
| `fillMaxSize()` | 页面不能滚动 | 外框自带滚动容器，内容高度要由内容决定 |
| 外层加水平 padding | 分组标题比卡片文字多缩进 16px | `ItemOuterTitle` 自带 16dp、`Card` 不带，留白要下放到组件 |
| 负 padding 抵消 | `Padding must be non-negative`，宿主 `PLUGIN_FATAL` 终止进程 | 只能调结构，不能抵消 |
| caption 图标不居中 | 图标偏上 7px、小一圈 | 必须 `align(Alignment.Center)` 并填满 `size(18.dp)` |
| kapt 与 `\uXXXX` | 构建报「非法的 Unicode 逃逸」 | kapt 在**词法阶段**处理转义，注释里也不能出现 |
| 取流 `errcode 20028` | 所有曲目取不到 URL | 服务端行为指纹反爬，**必须先登录** |

完整记录见 [`docs/verify-P2.md`](docs/verify-P2.md) 与
[设计规格](docs/superpowers/specs/2026-11-01-kugou-lite-spw-design.md)。

---

## 目录结构

```
Kugou_Lite_SPW/
├── LICENSE                    MIT（主仓）
├── NOTICE.md                  第三方组件与许可合规
├── build.gradle.kts
├── docs/                      设计规格、实现计划、验收记录
├── sidecar/                   AGPL-3.0 子目录
│   ├── LICENSE                AGPL-3.0 全文
│   ├── NOTICE.md              上游来源与修改记录
│   ├── build_native.ps1       构建两个 dll
│   ├── bridge/                JNI 桥接层（MIT）
│   ├── rust/                  上游 Rust 服务（AGPL-3.0，零修改）
│   └── webview_helper/        WebView2 验证窗口 helper（verify_helper.exe，best-effort 构建）
├── src/
│   ├── main/kotlin/cn/spw/kugou/lite/
│   │   ├── host/              宿主 ABI、页面注入、导航桥
│   │   ├── sidecar/           原生库加载、API 客户端、登录态
│   │   ├── ui/                原生控件封装与页面
│   │   ├── mv/                内置 MV 播放引擎（MvPlayerEngine）
│   │   └── diag/              诊断日志
│   └── test/kotlin/           单元测试（200+ 测试类，支持 smokeTest 快速回归）
├── gemini是小猫娘/            Gemini 小猫娘手册、配图与本地 SVG 徽标
└── tools/                     宿主字节码探测脚本
```

---

## 诊断

日志位置：

```
%APPDATA%\Salt Player for Windows\workshop\data\cn.spw.kugou.lite\logs\kugou-lite.log
```

反馈问题时请附上日志。关键前缀：`[host]` `[inject]` `[nav]` `[sidecar]` `[native]` `[api]`。

---

## 致谢

- [Salt Player](https://github.com/Moriafly/SaltPlayerSource) — 宿主播放器
- [zzyoxml/md3Music](https://github.com/zzyoxml/md3Music) — Rust 酷狗 API 服务（AGPL-3.0）
- [MakcRe/KuGouMusicApi](https://github.com/MakcRe/KuGouMusicApi) — 早期 Node 版参考
- [Nieobie/Game-Icon-Pack](https://github.com/Nieobie/Game-Icon-Pack) — 圆角 UI 图标素材（CC0-1.0）
- [chthollyphile/folia-major](https://github.com/chthollyphile/folia-major) — 无限队列拼接墙（Lattice）等视觉与交互设计灵感
- **DSH** & **[Gemini 小猫娘](gemini是小猫娘/Gemini小猫娘手册.md)** — 研发协作与护键盘陪伴

## 许可证

- 主仓：[MIT](LICENSE)
- `sidecar/`：[AGPL-3.0](sidecar/LICENSE)
