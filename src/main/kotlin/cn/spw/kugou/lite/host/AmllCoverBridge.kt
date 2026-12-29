package cn.spw.kugou.lite.host

import cn.spw.kugou.lite.diag.Diag
import java.io.File
import java.lang.management.ManagementFactory
import java.net.URI
import javax.management.MBeanServer
import javax.management.ObjectName

/**
 * AMLL into SPW 动态封面接收器（`CoverReceiver v1`）进程内 JMX 客户端。
 *
 * 对齐上游 `docs/动态封面接口.md`：
 * - ObjectName：`io.github.gaboron.amllspw:type=CoverReceiver,version=1`
 * - 属性：`ProtocolVersion == 1`、`Active == true`
 * - 支持宿主曲目（`submitCover` / `submitCoverWithMode` / `clearCover`）与外部播放曲目
 *   （`submitExternalCover` / `submitExternalCoverWithMode` / `clearExternalCover`）
 * - 通过 `getMBeanInfo` 探测可选的 `*WithMode` 操作；接收器不可用时清空探测缓存。
 */
internal object AmllCoverBridge {

    private const val TAG = "amll-cover"
    private const val PROVIDER_ID = "cn.spw.kugou.lite"

    private val COVER_NAME: ObjectName? = runCatching {
        ObjectName("io.github.gaboron.amllspw:type=CoverReceiver,version=1")
    }.getOrNull()

    private val SIG_SUBMIT = arrayOf(
        "java.lang.String", "java.lang.String", "java.lang.String", "java.lang.String",
    )
    private val SIG_SUBMIT_MODE = arrayOf(
        "java.lang.String", "java.lang.String", "java.lang.String", "java.lang.String", "java.lang.String",
    )
    private val SIG_CLEAR = arrayOf(
        "java.lang.String", "java.lang.String", "java.lang.String",
    )
    private val SIG_EXT_SUBMIT = arrayOf(
        "java.lang.String", "java.lang.String", "java.lang.String", "java.lang.String",
        "long", "java.lang.String", "java.lang.String",
    )
    private val SIG_EXT_SUBMIT_MODE = arrayOf(
        "java.lang.String", "java.lang.String", "java.lang.String", "java.lang.String",
        "long", "java.lang.String", "java.lang.String", "java.lang.String",
    )
    private val SIG_EXT_CLEAR = arrayOf(
        "java.lang.String", "java.lang.String", "java.lang.String",
        "java.lang.String", "long", "java.lang.String",
    )

    private val lock = Any()
    private var hostModeSupported: Boolean? = null
    private var extModeSupported: Boolean? = null

    private fun server(): MBeanServer = ManagementFactory.getPlatformMBeanServer()

    private fun usable(s: MBeanServer, target: ObjectName): Boolean = runCatching {
        s.isRegistered(target) &&
            (s.getAttribute(target, "ProtocolVersion") as? Int) == 1 &&
            (s.getAttribute(target, "Active") as? Boolean) == true
    }.getOrDefault(false)

    private fun resetProbeLocked() {
        hostModeSupported = null
        extModeSupported = null
    }

    /** 在 AMLL 停用或插件关闭时清空探测缓存，避免升级后沿用旧结论。 */
    fun resetProbe() {
        synchronized(lock) { resetProbeLocked() }
    }

    private fun supportsOp(s: MBeanServer, target: ObjectName, name: String, sig: Array<String>): Boolean =
        runCatching {
            s.getMBeanInfo(target).operations.any { op ->
                op.name == name && op.signature.map { it.type } == sig.toList()
            }
        }.getOrDefault(false)

    private fun isValidReadableFile(videoPath: String): Boolean {
        val trimmed = videoPath.trim()
        if (trimmed.isEmpty()) return false
        return runCatching {
            val f = if (trimmed.startsWith("file:", ignoreCase = true)) File(URI(trimmed)) else File(trimmed)
            f.isAbsolute && f.isFile && f.canRead()
        }.getOrDefault(false)
    }

    private fun normalizeMode(mode: String?): String? = when (mode) {
        null -> null
        "sleeve", "replace" -> mode
        else -> null
    }

    /**
     * 为当前曲目提交本地动态封面视频（自动区分外部播放与宿主曲目）。
     * 应在后台线程调用，且调用前确保不持有音源状态锁。
     */
    fun submit(trackId: String, audioPath: String, videoPath: String, mode: String? = "sleeve"): Boolean {
        val target = COVER_NAME ?: return false
        if (!isValidReadableFile(videoPath)) return false
        val validMode = normalizeMode(mode)
        val s = server()
        if (!usable(s, target)) {
            resetProbe()
            return false
        }

        val ext = AmllExternalPlayback.externalIdentitySnapshot()
        return runCatching {
            if (ext != null) {
                val withMode = validMode != null && (
                    synchronized(lock) { extModeSupported }
                        ?: supportsOp(s, target, "submitExternalCoverWithMode", SIG_EXT_SUBMIT_MODE)
                            .also { synchronized(lock) { extModeSupported = it } }
                    )
                val ok = if (withMode) {
                    s.invoke(
                        target, "submitExternalCoverWithMode",
                        arrayOf<Any>(
                            PROVIDER_ID, ext.endpoint, ext.playbackProvider,
                            ext.sessionId, ext.trackRevision, ext.uri, videoPath, validMode!!,
                        ),
                        SIG_EXT_SUBMIT_MODE,
                    ) as? Boolean == true
                } else {
                    s.invoke(
                        target, "submitExternalCover",
                        arrayOf<Any>(
                            PROVIDER_ID, ext.endpoint, ext.playbackProvider,
                            ext.sessionId, ext.trackRevision, ext.uri, videoPath,
                        ),
                        SIG_EXT_SUBMIT,
                    ) as? Boolean == true
                }
                if (ok) Diag.debug(TAG, "已提交动态封面（external）：${ext.uri}")
                ok
            } else {
                val withMode = validMode != null && (
                    synchronized(lock) { hostModeSupported }
                        ?: supportsOp(s, target, "submitCoverWithMode", SIG_SUBMIT_MODE)
                            .also { synchronized(lock) { hostModeSupported = it } }
                    )
                val ok = if (withMode) {
                    s.invoke(
                        target, "submitCoverWithMode",
                        arrayOf<Any>(PROVIDER_ID, trackId, audioPath, videoPath, validMode!!),
                        SIG_SUBMIT_MODE,
                    ) as? Boolean == true
                } else {
                    s.invoke(
                        target, "submitCover",
                        arrayOf<Any>(PROVIDER_ID, trackId, audioPath, videoPath),
                        SIG_SUBMIT,
                    ) as? Boolean == true
                }
                if (ok) Diag.debug(TAG, "已提交动态封面（host）：$trackId")
                ok
            }
        }.getOrElse {
            Diag.debug(TAG, "提交动态封面失败（忽略）：${it.message}")
            false
        }
    }

    /** 撤回当前曲目的动态封面视频（自动区分外部播放与宿主曲目）。 */
    fun clear(trackId: String, audioPath: String): Boolean {
        val target = COVER_NAME ?: return false
        val s = server()
        if (!usable(s, target)) {
            resetProbe()
            return false
        }
        val ext = AmllExternalPlayback.externalIdentitySnapshot()
        return runCatching {
            if (ext != null) {
                s.invoke(
                    target, "clearExternalCover",
                    arrayOf<Any>(
                        PROVIDER_ID, ext.endpoint, ext.playbackProvider,
                        ext.sessionId, ext.trackRevision, ext.uri,
                    ),
                    SIG_EXT_CLEAR,
                ) as? Boolean == true
            } else {
                s.invoke(
                    target, "clearCover",
                    arrayOf<Any>(PROVIDER_ID, trackId, audioPath),
                    SIG_CLEAR,
                ) as? Boolean == true
            }
        }.getOrElse {
            Diag.debug(TAG, "撤回动态封面失败（忽略）：${it.message}")
            false
        }
    }
}
