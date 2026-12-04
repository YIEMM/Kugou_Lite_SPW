package cn.spw.kugou.lite.ui

/**
 * 「加入歌单」弹层的纯逻辑部分（SDD T3 / T1#1 转正）。
 *
 * ## 为什么逻辑要和 Composable 分开
 *
 * 这个弹层真正会伤到用户的地方不是长什么样，而是**发出哪些写请求**：
 * - 多一次 add：上游写接口有频控，重复收藏会失败甚至触发风控；
 * - 多一次 remove：可能把用户手动放进歌单的歌删掉，属于不可逆操作。
 *
 * 幂等判断放进 Composable 的 lambda 里既测不到也守不住（R16 要求先红后绿），
 * 所以这里提供纯函数/纯状态机 [planPlaylistSubmit] + [PlaylistPickerState]，
 * Compose 侧（[PlaylistPickerSheet]）只负责渲染与发请求。
 *
 * ## 幂等矩阵（唯一事实来源）
 *
 * | 已勾选 | 歌单里已含此曲 | 动作 |
 * |---|---|---|
 * | 是 | 是 | 不动（重复确认不能重复 add） |
 * | 是 | 否 | add |
 * | 否 | 是 | remove（取消收藏） |
 * | 否 | 否 | 不动（没勾又本来没有，不该发删除） |
 */

/** 新建歌单名的规则常量。 */
object PlaylistNameRules {
    /**
     * 名字长度上限（UTF-16 计数，与 Kotlin String.length 一致）。
     *
     * 取 40：酷狗客户端对歌单名的实际上限在 30~60 之间浮动且会随端变化，
     * 这里取中间值并在 [checkPlaylistName] 里**截断而不是拒绝** —— 用户从
     * 别处粘贴一个带尾巴的名字时，报错让人重打一遍比直接截断更烦。
     */
    const val MAX_LENGTH: Int = 40
}

/**
 * 歌单名校验结果。
 *
 * @param name 规整后可直接提交的名字（去首尾空白、按 code point 截断）
 * @param error 不通过时的提示文案；通过时为 null
 */
data class PlaylistNameCheck(
    val name: String,
    val error: String? = null,
) {
    val ok: Boolean get() = error == null
}

/**
 * 规整并校验新建歌单名。
 *
 * ## 为什么按 code point 截断
 *
 * String.take(n) 按 UTF-16 code unit 切，遇到 emoji/生僻字会切在代理对中间，
 * 留下半个字符 —— 显示成方块，提交给上游也是坏数据。这里用
 * codePointCount + offsetByCodePoints 保证只落在字符边界上。
 */
fun checkPlaylistName(raw: String): PlaylistNameCheck {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) {
        return PlaylistNameCheck(name = "", error = "歌单名不能为空")
    }
    if (trimmed.length <= PlaylistNameRules.MAX_LENGTH) {
        return PlaylistNameCheck(name = trimmed)
    }
    // 超长：按字符（code point）截断到上限以内，绝不劈开代理对。
    // 上限按 UTF-16 数计；代理对占 2，因此实际可容纳的 code point 更少，
    // 这里每退一个 code point 就重算一次结束下标，直到不超过上限。
    var keep = trimmed.codePointCount(0, trimmed.length)
    var end = trimmed.offsetByCodePoints(0, keep)
    while (end > PlaylistNameRules.MAX_LENGTH) {
        keep -= 1
        end = trimmed.offsetByCodePoints(0, keep)
    }
    return PlaylistNameCheck(name = trimmed.substring(0, end))
}

/**
 * 一次提交要发出的写请求清单。
 *
 * @param toAdd 需要加入的歌单 listid（顺序跟随歌单列表顺序）
 * @param toRemove 需要移除的歌单 listid
 * @param newName 需要先新建的歌单名（规整后）；不需要新建时为 null
 */
data class PlaylistSubmitPlan(
    val toAdd: List<String> = emptyList(),
    val toRemove: List<String> = emptyList(),
    val newName: String? = null,
) {
    /** 没有任何写请求（新建也算一次写）。 */
    val isEmpty: Boolean
        get() = toAdd.isEmpty() && toRemove.isEmpty() && newName == null
}

/**
 * 计算提交计划（纯函数，幂等性的唯一事实来源，见文件头矩阵）。
 *
 * @param selected 界面上勾选的歌单 listid
 * @param containsByList 各歌单是否已含当前曲；**迭代顺序决定 toAdd/toRemove 顺序**，
 *        调用方传 LinkedHashMap 即可保持界面顺序
 */
fun planPlaylistSubmit(
    selected: Set<String>,
    containsByList: Map<String, Boolean>,
): PlaylistSubmitPlan {
    val add = ArrayList<String>()
    val remove = ArrayList<String>()
    for ((listId, contains) in containsByList) {
        val checked = listId in selected
        when {
            checked && !contains -> add += listId
            !checked && contains -> remove += listId
            // 已含且勾选=不动；未勾且未含=不动
            else -> Unit
        }
    }
    return PlaylistSubmitPlan(toAdd = add, toRemove = remove)
}

/**
 * 弹层状态机。
 *
 * 可变字段用 var + 私有 setter：所有迁移都必须经过方法，便于在测试里
 * 精确复现「提交中连点」「失败后重试」这些真实路径。
 */
class PlaylistPickerState {

    /** 界面上勾选的歌单 listid。 */
    var selected: Set<String> = emptySet()
        private set

    /** 新建歌单输入框内容（原始文本，未规整）。 */
    var nameInput: String = ""
        private set

    /** 是否正在提交（同时用于禁用确认按钮，防重复写请求）。 */
    var submitting: Boolean = false
        private set

    /** 上一次失败文案；成功后清空。 */
    var lastError: String? = null
        private set

    /** 各歌单是否已含当前曲（listid → 是否已含）。 */
    var contains: Map<String, Boolean> = emptyMap()
        private set

    /** 已加载的歌单列表（渲染用；逻辑不依赖它）。 */
    var playlists: List<PlaylistRow> = emptyList()
        private set

    /** 规整后、可用于新建的名字；空串视为「不新建」。 */
    private fun normalizedName(): String? =
        checkPlaylistName(nameInput).name.takeIf { it.isNotEmpty() }

    /**
     * 加载「各歌单是否已含」。
     *
     * **已含的自动预勾选**：用户打开弹层应当直接看到「这首歌现在在哪些歌单里」，
     * 而不是面对一屏未勾选、一按确认就把原有收藏全删掉的陷阱。
     */
    fun loadContains(containsByList: Map<String, Boolean>, rows: List<PlaylistRow> = emptyList()) {
        contains = containsByList
        if (rows.isNotEmpty()) playlists = rows
        selected = containsByList.filterValues { it }.keys
    }

    /** 切换勾选。 */
    fun toggle(listId: String) {
        selected = if (listId in selected) selected - listId else selected + listId
    }

    /** 输入框变化。 */
    fun onNameChange(raw: String) {
        nameInput = raw
    }

    /** 新建成功后把新歌单接进候选并自动勾选（新歌单必然不含当前曲）。 */
    fun onCreateSuccess(newListId: String, newName: String = "") {
        contains = contains + (newListId to false)
        selected = selected + newListId
        playlists = playlists + PlaylistRow(
            listId = newListId,
            name = newName.ifBlank { normalizedName() ?: "新歌单" },
        )
        nameInput = ""
    }

    /** 新建失败：保留输入，只记错误。 */
    fun onCreateFailure(message: String) {
        lastError = message
    }

    /** 当前能否提交：提交中一律不行；有勾选或有有效名字才行。 */
    val canSubmit: Boolean
        get() = !submitting && (selected.isNotEmpty() || normalizedName() != null)

    /** 计算当前计划（不改变状态）。 */
    fun plan(): PlaylistSubmitPlan =
        planPlaylistSubmit(selected, contains).copy(newName = normalizedName())

    /**
     * 开始提交：进入提交中并返回计划；不可提交或已在提交中返回 null。
     *
     * 返回 null 是「不要发请求」的唯一信号，UI 侧据此直接 return ——
     * 这样连点确认不会重复写上游。
     */
    fun beginSubmit(): PlaylistSubmitPlan? {
        if (!canSubmit) return null
        val p = plan()
        if (p.isEmpty) return null
        submitting = true
        lastError = null
        return p
    }

    /** 提交成功：解除提交中、清错误与新建名（勾选保留，由调用方按实际结果刷新）。 */
    fun onSubmitSuccess() {
        submitting = false
        lastError = null
        nameInput = ""
    }

    /**
     * 提交失败：**保留勾选与名字**，只记错误。
     *
     * 用户重试时通常只是网络抖动，让他重新勾一遍是最烦的体验。
     */
    fun onSubmitFailure(message: String) {
        submitting = false
        lastError = message
    }

    /** 关闭弹层后重置（避免下次打开带着上次的勾选）。 */
    fun reset() {
        selected = emptySet()
        nameInput = ""
        submitting = false
        lastError = null
        contains = emptyMap()
        playlists = emptyList()
    }
}

/** 弹层列表的一行：只带渲染需要的字段，避免 UI 依赖整个 Playlist 模型。 */
data class PlaylistRow(
    val listId: String,
    val name: String,
)
