# 自定义发现页小组件开发指南

酷狗 Lite 插件支持两种热插拔自定义发现页小组件，放入插件数据目录的 `widgets/` 文件夹后，在发现页点右侧「编辑 → 重载」即可立即生效：

1. **纯声明式 `.json`**（零代码、零编译）：`widgets/<name>.json`
2. **自定义代码 `.zip` 包**（`widget.json` + Kotlin 编译后的 `widget.jar`）：`widgets/<name>.zip`，支持实现 `KugouDataWidget`（纯 Kotlin 逻辑）或 `KugouCustomWidget`（完整 Compose UI）

自定义小组件是一等公民，自动支持：
- 自由切换 **自动 / 1栏 / 2栏 / 3栏 / 4栏** 高度均衡瀑布流
- 长按拖拽排序、点击 `×` 隐藏/重新添加
- 拖拽右下角圆弧自由缩放 **4 档卡片尺寸（标准 / 加长 / 宽幅 / 大号）**

## 放置位置

在发现页点击右侧「编辑」→ 展开抽屉 → 点击 **「自定义小组件 → 目录」** 即可一键打开 `widgets/` 文件夹。

- 仅加载 `.json` / `.zip` 后缀且**不以下划线 `_` 开头**的文件（例如 `vocaloid.json`、`time_mood_dj.zip`）。
- 文件夹内默认附带 `_example.json.disabled` 示例模板，去掉开头 `_` 和 `.disabled` 后点「重载」即可体验。
- 完整 Kotlin `.zip` SDK 接口、编译打包脚本与 AI 技能规范请查看 [`docs/skills/kugou-widget-builder/SKILL.md`](skills/kugou-widget-builder/SKILL.md)。

## 支持的 5 种小组件类型（`type`）

### 1. `shortcuts` —— 自定义快捷瓷贴网格

```json
{
  "type": "shortcuts",
  "title": "我的音乐传送门",
  "description": "常用歌单、歌手与搜索一键直达",
  "action": "tab:playlists",
  "items": [
    {
      "title": "术力口精选",
      "subtitle": "搜 VOCALOID",
      "action": "search:VOCALOID",
      "accent": true
    },
    {
      "title": "酷狗 TOP500",
      "subtitle": "热门总榜",
      "action": "rank:8888"
    }
  ]
}
```

### 2. `playlist` —— 固定歌单歌曲卡片（支持一键播放）

```json
{
  "type": "playlist",
  "title": "深夜写代码专用",
  "description": "直接把指定歌单摆在发现页",
  "playlistId": "collection_3_xxx_xxx",
  "listId": ""
}
```

### 3. `rank` —— 固定榜单歌曲卡片（支持一键播放）

```json
{
  "type": "rank",
  "title": "飙升榜",
  "rankId": "6666"
}
```

### 4. `search` —— 动态关键词歌曲流卡片（支持一键播放）

```json
{
  "type": "search",
  "title": "初音未来精选",
  "keyword": "初音未来"
}
```

### 5. `note` —— 自定义备忘 / 公告 / 导航卡片

```json
{
  "type": "note",
  "title": "本周听歌清单",
  "action": "tab:history",
  "lines": [
    "1. 听完新收藏的日系摇滚歌单",
    "2. 整理本地 FLAC 缓存"
  ]
}
```

## 支持的 `action` 动作协议

| 协议 | 示例 | 说明 |
| --- | --- | --- |
| `playlist:<id>` | `playlist:collection_3_...` | 打开指定歌单详情 |
| `rank:<id>` | `rank:8888` | 打开指定榜单详情 |
| `artist:<id>` | `artist:3060` | 打开指定歌手页 |
| `album:<id>` | `album:976865` | 打开指定专辑页 |
| `search:<词>` | `search:周杰伦` | 跳转到搜索页并自动搜索 |
| `tab:<页面>` | `tab:queuelattice` | 跳转内置页（`playlists` / `ranks` / `daily` / `square` / `history` / `welfare` / `userstats` / `audiobook` / `recognize` / `queuelattice` / `cachemanage` / `settings`） |
| `url:<网址>` | `url:https://...` | 用默认浏览器打开网页 |

## 使用 AI 助手自动生成（Agent Skill）

仓库内置了标准 Agent Skill 文档，可直接交给 Gemini、Claude Code、Codex、Cursor 等 AI 助手加载，用自然语言生成符合规范的 `widgets/*.json`：

- Skill 入口：[`skills/kugou-widget-builder/SKILL.md`](skills/kugou-widget-builder/SKILL.md)
- 示例模板库：[`skills/kugou-widget-builder/references/examples.md`](skills/kugou-widget-builder/references/examples.md)
