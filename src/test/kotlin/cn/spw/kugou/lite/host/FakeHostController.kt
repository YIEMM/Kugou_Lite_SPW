package cn.spw.kugou.lite.host

/**
 * 假的宿主播放控制器：方法名与参数形状照着宿主 1.20.0 的 `PlaybackController` 抄
 * （`javap` 核对过），只记录调用。用来单测 [HostQueueOps] 的反射接线 ——
 * 真宿主的类不在单测 classpath 上。
 */
internal class FakeHostController {
    val calls = ArrayList<String>()

    fun setPlaybackQueue(items: List<Any>, index: Int) {
        calls += "set:${items.size}:$index"
    }

    fun removeMediaItems(vararg items: Any) {
        calls += "remove:" + items.joinToString(",") { it.toString() }
    }

    fun seekTo(position: Long) {
        calls += "seek:$position"
    }

    fun play() {
        calls += "play"
    }

    /** 宿主的 `prepare()` 在播放器层就是 `seek(0)`；重建后调它会把歌按停在 0 秒（F1）。 */
    fun prepare() {
        calls += "prepare"
    }
}

/** 没有增量删除、也没有 seekTo 的旧宿主。 */
internal class LegacyHostController {
    val calls = ArrayList<String>()

    fun setPlaybackQueue(items: List<Any>, index: Int) {
        calls += "set:${items.size}:$index"
    }

    fun play() {
        calls += "play"
    }

    fun prepare() {
        calls += "prepare"
    }
}

/**
 * 调 `removeMediaItems` 就抛异常的宿主（比如队列被远程会话接管了）；其余方法齐全。
 * 抛在记录之前，所以 `calls` 里不会出现这次 `remove`。
 */
internal class BrokenRemoveHostController {
    val calls = ArrayList<String>()

    fun setPlaybackQueue(items: List<Any>, index: Int) {
        calls += "set:${items.size}:$index"
    }

    fun removeMediaItems(vararg items: Any) {
        throw IllegalStateException("Local queue was taken over by a remote session")
    }

    fun seekTo(positionMs: Long) {
        calls += "seek:$positionMs"
    }

    fun play() {
        calls += "play"
    }
}

/**
 * 同 [BrokenRemoveHostController]，但**有 `prepare()`**（2026-12-13）。
 *
 * 桥接层只从同时有 `prepare()` / `play()` 的控制器上解析方法句柄；用没有 prepare 的假宿主时
 * `prepareMethod` 是空的，「回退重建不调 prepare」就成了空话 —— 有人把它加回去也没有用例会红。
 */
internal class ThrowingRemoveHostController {
    val calls = ArrayList<String>()

    fun setPlaybackQueue(items: List<Any>, index: Int) {
        calls += "set:${items.size}:$index"
    }

    fun removeMediaItems(vararg items: Any) {
        throw IllegalStateException("Local queue was taken over by a remote session")
    }

    fun seekTo(positionMs: Long) {
        calls += "seek:$positionMs"
    }

    fun play() {
        calls += "play"
    }

    fun prepare() {
        calls += "prepare"
    }
}

/** 有 `seekTo` / `play` / `prepare`、唯独没有 `setPlaybackQueue` 的宿主（确认「队列没换成就不恢复」）。 */
internal class NoSetQueueHostController {
    val calls = ArrayList<String>()

    fun seekTo(positionMs: Long) {
        calls += "seek:$positionMs"
    }

    fun play() {
        calls += "play"
    }

    fun prepare() {
        calls += "prepare"
    }
}
