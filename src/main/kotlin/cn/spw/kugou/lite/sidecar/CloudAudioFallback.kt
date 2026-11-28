package cn.spw.kugou.lite.sidecar

/**
 * 云歌单「未发布音频」回退到官方版本的辅助逻辑。
 *
 * ## 用户反馈
 *
 * 歌单里的「我们的歌」音频不对、没封面；但搜索同名是正常的。
 *
 * ## 实测根因（2026-11）
 *
 * | 来源 | hash | 状态 |
 * |---|---|---|
 * | 歌单（云上传文件） | `68FE9FFA…` | `/song/url` → 31833；`/song/url/new` → `Deny: the audio isn't publish.` |
 * | 搜索（官方版本） | `DF70C2A0…` | 正常播放 |
 *
 * 名字都是「刘大拿 - 我们的歌」，但 hash 不同：歌单里那个是**用户自己上传、
 * 酷狗侧已下架/未发布**的文件，官方版本是另一条资源。
 *
 * 修法：歌单里的 hash 取流失败时，用「歌手 + 歌名」搜索官方版本，
 * 命中后替换 hash 播放（并取其封面）。见 [KugouApi.streamUrl]。
 */

/** 搜索结果的精简表示，用于挑选回退版本。 */
data class SearchHit(val title: String, val singer: String, val hash: String)

/** 去掉 .mp3 等扩展名；若有「歌手 - 歌名」前缀，只取歌名部分。 */
fun normalizeSongTitle(raw: String): String {
    val noExt = raw.replace(Regex("""\.(mp3|flac|m4a|ogg|wav|ape)$""", RegexOption.IGNORE_CASE), "")
    val idx = noExt.indexOf(" - ")
    return if (idx > 0) noExt.substring(idx + 3).trim() else noExt.trim()
}

/** 从「歌手 - 歌名.mp3」里拆出歌手；没有前缀返回空串。 */
fun singerFromComposite(raw: String): String {
    val noExt = raw.replace(Regex("""\.(mp3|flac|m4a|ogg|wav|ape)$""", RegexOption.IGNORE_CASE), "")
    val idx = noExt.indexOf(" - ")
    return if (idx > 0) noExt.substring(0, idx).trim() else ""
}

/** 只有在「新 hash 与原 hash 不同且都非空」时才值得回退。 */
fun canFallback(original: String, found: String): Boolean =
    original.isNotBlank() && found.isNotBlank() && !original.equals(found, ignoreCase = true)

/**
 * 从搜索结果里挑最合适的：精确歌名 > 歌手一致 > 其它。
 * 目的是避免同名串歌（用户反馈「音频不对」）。
 */
fun preferSameSinger(candidates: List<SearchHit>, singer: String, targetTitle: String = ""): SearchHit? {
    // targetTitle：回退搜索用的歌名（规范化后）。singer 为空的挑选判据。
    // 旧调用方（云歌单回退）传 normalizeSongTitle(raw)；不传时退回旧行为
    // （singer 为空只能 null）。
    if (candidates.isEmpty()) return null
    val exact = candidates.filter { !it.title.contains("(") && !it.title.contains("（") }
    val pool = exact.ifEmpty { candidates }
    val bySinger = pool.firstOrNull { it.singer.equals(singer, ignoreCase = true) }
        ?: pool.firstOrNull {
            singer.isNotBlank() && (it.singer.contains(singer) || singer.contains(it.singer))
        }
    if (bySinger != null) return bySinger

    // 歌手为空：按「标题完全相等」挑选，而不是一刀切放弃。
    //
    // N22 修订（真机缺陷 2026-11-28「5:20AM」案）：singer 为空有两种来源——
    // ① 云歌单上传文件（旧保护针对的场景：搜索词来自文件名，第一条可能是
    //    翻唱）；② **普通歌单受版权限制的歌**（回退搜索词就是歌名本身，
    //    标题与搜索词完全相等的候选可信度极高）。旧实现一刀切 return null
    //    让 ② 整首播不出来且重试同路（确定性失败重复 3 次）。
    // 修订：singer 为空时仍要求「标题（规范化后）与搜索目标完全相等」——
    // 这是比歌手匹配更强的相关性证据；多条等价取第一条（上游排序即相关性）；
    // 一个都没有才返回 null（保留 N22「不瞎猜」的底线）。
    if (singer.isBlank()) {
        // R-3（审查）：多条标题全等时必须放弃——云歌单场景搜索词来自文件名，
        // 多个翻唱同名意味着无法确认哪条对，串歌代价高于播不出。普通歌单
        // （回退搜索词=歌名）通常只有一条标题全等的官方版本，singleOrNull
        // 照常命中；多条等价 → null → 走确定性失败放弃，绝不瞎猜。
        return pool.singleOrNull { it.title.trim() == targetTitle }
    }

    // 歌手已知但不匹配：仍接受**唯一**的精确歌名候选。
    //
    // 这是既有设计（见 CloudAudioFallbackTest）：同名不同歌手的官方
    // 版本通常比「完全播不了」更有用，且已由上面「精确歌名优先」过滤掉
    // 了带 (DJ版) 之类后缀的杂项。仅在候选唯一时才这么做，避免在多个
    // 不确定项里瞎猜。
    return pool.singleOrNull()
}
