package cn.spw.kugou.lite.sidecar

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.Properties
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.AfterEach
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.assertNull
import org.junit.jupiter.api.io.TempDir

/**
 * Properties 文件持久化的健壮性（2026-12-13）：原子写、坏文件回退、清不掉时的兜底。
 *
 * ## 缺陷
 *
 * `AuthStore` / `Settings` / `DiscoverConfig` / `WelfareApi` 存盘都是一句
 * `f.outputStream().use { props.store(it, …) }` —— 直接打开目标文件写。`FileOutputStream`
 * 一打开就把原文件截成 0，然后才慢慢写。进程在这中间被杀（宿主崩溃、关机、杀软拦一下）、
 * 或者磁盘写满，磁盘上留下的是一个空文件或半截文件：
 *
 * - 登录态：下次启动读不回来，用户被迫重新扫码；
 * - 设置：读到一半抛异常，后面的字段全部回落默认值。
 *
 * 仓库里别处的文件写入（NativeLibExtractor / FollowStore / StorageMover）上一批已经改成
 * 「先写临时文件再整体替换，替换失败绝不删已有的目标」，这四处 Properties 落在了外面。
 *
 * ## 改法
 *
 * 四处统一走 [NAtomicProps.store]：同目录临时文件写完再整体替换。单测通过注入
 * [NAtomicProps.streamFactory] 模拟「写了几字节就磁盘满」。
 */
class NPropsPersistenceTest {

    /** 只写前 [head] 个字节就报错的输出流：和真实实现一样一打开就截断文件，模拟写到一半断电 / 写满。 */
    private class FailingStream(private val f: File, private val head: Int = 24) : OutputStream() {
        private val real = FileOutputStream(f)
        private var written = 0

        override fun write(b: Int) {
            if (written++ < head) real.write(b) else throw IOException("模拟磁盘写满")
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            for (i in off until off + len) write(b[i].toInt())
        }

        override fun close() = real.close()
    }

    @AfterEach
    fun tearDown() {
        NAtomicProps.streamFactory = null
        NTestSupport.cleanup()
    }

    private fun dirHasTempLeft(dir: File): Boolean =
        dir.listFiles().orEmpty().any { it.name.endsWith(".tmp") }

    /** 让下一次写盘在写到一半时失败；返回旧文件在失败之后是否原样还在。 */
    private inline fun failingWrite(block: () -> Unit) {
        NAtomicProps.streamFactory = { FailingStream(it) }
        try {
            block()
        } finally {
            NAtomicProps.streamFactory = null
        }
    }

    // ============================================================ NAtomicProps 本身

    @Test
    fun `写到一半失败时旧文件原样还在`(@TempDir dir: File) {
        val target = File(dir, "a.properties")
        val old = Properties().apply { setProperty("k", "旧值") }
        assertTrue(NAtomicProps.store(target, old, "旧"))
        val good = target.readBytes()

        failingWrite { NAtomicProps.store(target, Properties().apply { setProperty("k", "新值") }, "新") }

        assertContentEquals(good, target.readBytes(), "写失败不许动到已有的好文件")
        assertFalse(dirHasTempLeft(dir), "半截的临时文件要清掉")
    }

    @Test
    fun `写成功时整体替换`(@TempDir dir: File) {
        val target = File(dir, "a.properties")
        NAtomicProps.store(target, Properties().apply { setProperty("k", "旧值") }, "旧")
        assertTrue(NAtomicProps.store(target, Properties().apply { setProperty("k", "新值"); setProperty("x", "1") }, "新"))

        val loaded = Properties().also { target.inputStream().use { s -> it.load(s) } }
        assertEquals("新值", loaded.getProperty("k"))
        assertEquals("1", loaded.getProperty("x"))
        assertEquals(2, loaded.size, "整体替换，不残留旧键")
        assertFalse(dirHasTempLeft(dir))
    }

    @Test
    fun `目标文件不存在时直接创建`(@TempDir dir: File) {
        val target = File(dir, "nested/a.properties")
        assertTrue(NAtomicProps.store(target, Properties().apply { setProperty("k", "v") }, "c"))
        assertEquals("v", Properties().also { target.inputStream().use { s -> it.load(s) } }.getProperty("k"))
    }

    @Test
    fun `并发写同一个文件不会写花`(@TempDir dir: File) {
        val target = File(dir, "a.properties")
        val pool = Executors.newFixedThreadPool(2)
        try {
            fun writer(letter: String) = Callable {
                repeat(40) {
                    val p = Properties()
                    (1..9).forEach { p.setProperty("$letter$it", letter) }
                    NAtomicProps.store(target, p, letter)
                }
            }
            pool.invokeAll(listOf(writer("a"), writer("b")), 30, TimeUnit.SECONDS).forEach { it.get() }
        } finally {
            pool.shutdownNow()
        }
        val loaded = Properties().also { target.inputStream().use { s -> it.load(s) } }
        assertEquals(9, loaded.size, "最后一次写入应当是完整的一份：$loaded")
        assertTrue(loaded.keys.asSequence().all { loaded.getProperty(it.toString()) == "a" } ||
            loaded.keys.asSequence().all { loaded.getProperty(it.toString()) == "b" }, "不许两份内容混在一起：$loaded")
    }

    // ============================================================ 接线：登录态

    @Test
    fun `登录态写到一半失败时旧文件完好 重启后还是原来的登录`(@TempDir dir: File) {
        NTestSupport.login(dir, token = "TK-KEEP", userId = "UID-KEEP", nickname = "保留")
        val file = File(dir, "auth.properties")
        val good = file.readBytes()

        failingWrite { AuthStore.save("TK-NEW", "UID-NEW", "新") }

        assertContentEquals(good, file.readBytes(), "登录态文件是用户的扫码结果，写坏了就得重扫")
        assertFalse(dirHasTempLeft(dir))
        AuthStore.configure(dir) // 模拟重启
        assertEquals("TK-KEEP", AuthStore.token)
        assertEquals("UID-KEEP", AuthStore.userId)
        assertEquals("保留", AuthStore.nickname)
    }

    @Test
    fun `明文迁移写到一半失败时明文还在 下次启动接着迁`(@TempDir dir: File) {
        // 旧版插件的文件：明文 token 键
        File(dir, "auth.properties").writeText("token=PLAIN-OLD\nuserid=UID-OLD\nnickname=old\n")

        failingWrite { AuthStore.clear(); AuthStore.configure(dir) }

        val text = File(dir, "auth.properties").readText()
        assertTrue(text.contains("token=PLAIN-OLD"), "迁移失败要保留明文（下次再试），文件不许被截坏：$text")

        // 下次启动：盘好了，接着迁，迁完文件里不再有明文。
        // 「重启」只是重新读盘；这里不能调 AuthStore.clear() —— 那是退出登录，会把文件删掉
        // （2026-12-13 接手时修正脚手架：此前就是被它删的，读回来自然是 null）。
        AuthStore.configure(dir)
        assertEquals("PLAIN-OLD", AuthStore.token)
        assertEquals("UID-OLD", AuthStore.userId)
        assertFalse(File(dir, "auth.properties").readText().contains("PLAIN-OLD"))
    }

    @Test
    fun `退出登录时文件删不掉也不许留下可用的登录态`(@TempDir dir: File) {
        NTestSupport.login(dir, token = "TK-KEEP", userId = "UID-KEEP")
        val real = File(dir, "auth.properties")
        assertTrue(real.isFile)
        // 杀软 / 索引服务正占着文件：删不掉
        val undeletable = object : File(dir, "auth.properties") {
            override fun delete(): Boolean = false
        }
        val field = AuthStore::class.java.getDeclaredField("file").apply { isAccessible = true }
        field.set(AuthStore, undeletable)
        try {
            AuthStore.clear()
        } finally {
            field.set(AuthStore, real)
        }

        assertNull(AuthStore.token)
        assertFalse(real.readText().contains("tokenEnc"), "用户点了退出登录，磁盘上就不该再留一份能用的登录态")
        AuthStore.configure(dir)
        assertFalse(AuthStore.isLoggedIn, "下次启动不许又变成已登录")
    }

    // ============================================================ 接线：设置 / 发现页配置 / 福利

    @Test
    fun `设置写到一半失败时旧文件完好`(@TempDir dir: File) {
        Settings.configure(dir)
        Settings.setQuality(Settings.Quality.HIGH)
        val file = File(dir, "settings.properties")
        assertTrue(file.isFile, "改一项设置就该落盘")
        val good = file.readBytes()

        failingWrite { Settings.setQuality(Settings.Quality.LOSSLESS) }

        assertContentEquals(good, file.readBytes())
        assertFalse(dirHasTempLeft(dir))
        Settings.configure(dir) // 模拟重启
        assertEquals(Settings.Quality.HIGH, Settings.quality, "重启后读到的还是失败之前的那一份")
        Settings.resetForTest()
    }

    @Test
    fun `发现页配置写到一半失败时旧文件完好`(@TempDir dir: File) {
        val fileField = DiscoverConfig::class.java.getDeclaredField("file").apply { isAccessible = true }
        val cacheField = DiscoverConfig::class.java.getDeclaredField("cached").apply { isAccessible = true }
        val oldFile = fileField.get(DiscoverConfig)
        val oldCache = cacheField.get(DiscoverConfig)
        try {
            DiscoverConfig.configure(dir)
            val first = DiscoverConfig.default().copy(fmStationIndex = 2)
            DiscoverConfig.save(first)
            val file = dir.listFiles().orEmpty().single { it.extension == "properties" }
            val good = file.readBytes()

            failingWrite { DiscoverConfig.save(first.copy(fmStationIndex = 3)) }

            assertContentEquals(good, file.readBytes())
            assertFalse(dirHasTempLeft(dir))
        } finally {
            fileField.set(DiscoverConfig, oldFile)
            cacheField.set(DiscoverConfig, oldCache)
        }
    }

    @Test
    fun `福利配置写到一半失败时旧文件完好`(@TempDir dir: File) {
        val fileField = WelfareApi::class.java.getDeclaredField("file").apply { isAccessible = true }
        val cacheField = WelfareApi::class.java.getDeclaredField("cache").apply { isAccessible = true }
        val oldFile = fileField.get(WelfareApi)
        val oldCache = cacheField.get(WelfareApi)
        try {
            WelfareApi.configure(dir)
            WelfareApi.lastResult = "第一次"
            val file = File(dir, "welfare.properties")
            assertTrue(file.isFile)
            val good = file.readBytes()

            failingWrite { WelfareApi.lastResult = "第二次" }

            assertContentEquals(good, file.readBytes())
            assertFalse(dirHasTempLeft(dir))
            // 内存里的值照旧更新（与登录态同口径：写不进磁盘时本次会话内仍然生效）
            assertEquals("第二次", WelfareApi.lastResult)
        } finally {
            fileField.set(WelfareApi, oldFile)
            cacheField.set(WelfareApi, oldCache)
        }
    }
}
