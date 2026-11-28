package cn.spw.kugou.lite.host

// =====================================================================================
// B-2（agent-23 扫描配方）：PiscesMediaMonitor.getProgress() 采样结果的语义分拣。
//
// Progress 数据类的 long 字段在两次采样（700ms 间隔）中：变化的必是 position、
// 恒定的必是 duration——引擎层播放位置连续推进，总时长不变。这是**语义特征**
//（R20：不依赖可变字段名，不依赖混淆符号）。分拣失败宁可不采样（快照保持
// 旧值），绝不猜。
// =====================================================================================

/** Progress 实例上的一个非静态 long 字段快照。 */
data class LongFieldSnapshot(val name: String, val value: Long)

/** 分拣结果：毫秒。 */
data class PiscesProgress(val positionMs: Long, val durationMs: Long)

object PiscesProgressSorter {

    /**
     * 双采样分拣。
     *
     * @return null = 无法可靠区分（字段数≠2 / 双变 / 双恒定 / 名字对不上），调用方放弃本轮
     */
    fun sort(sample1: List<LongFieldSnapshot>, sample2: List<LongFieldSnapshot>): PiscesProgress? {
        if (sample1.size != 2 || sample2.size != 2) return null
        // 按字段名配对（同一 Progress 类字段表稳定）
        val byName1 = sample1.associateBy { it.name }
        val byName2 = sample2.associateBy { it.name }
        if (byName1.keys != byName2.keys) return null
        val changed = sample1.mapNotNull { f1 ->
            val f2 = byName2[f1.name] ?: return@mapNotNull null
            if (f1.value != f2.value) f1.name to f2.value else null
        }
        if (changed.size != 1) return null  // 双变或双恒定：无法区分
        val (posName, posValue) = changed.first()
        val durName = sample1.map { it.name }.firstOrNull { it != posName } ?: return null
        val durValue = byName2[durName]?.value ?: return null
        // duration 必须大于 position（进度总在总长之内），否则形态可疑
        if (durValue <= posValue) return null
        return PiscesProgress(posValue, durValue)
    }
}
