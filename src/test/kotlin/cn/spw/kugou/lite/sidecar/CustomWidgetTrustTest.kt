package cn.spw.kugou.lite.sidecar

import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CustomWidgetTrustTest {

    private fun writeCodeWidgetZip(target: File, jarPayload: ByteArray) {
        ZipOutputStream(target.outputStream()).use { zos ->
            zos.putNextEntry(ZipEntry("widget.json"))
            zos.write(
                """
                {
                  "id": "demo_code",
                  "type": "kotlin",
                  "title": "测试代码小组件",
                  "entry": "demo.NonExistentWidget"
                }
                """.trimIndent().toByteArray(Charsets.UTF_8),
            )
            zos.closeEntry()

            zos.putNextEntry(ZipEntry("widget.jar"))
            zos.write(jarPayload)
            zos.closeEntry()
        }
    }

    @Test
    fun `未信任的 Kotlin 代码小组件不会自动解压或加载且篡改后需重新确认`() {
        val tempRoot = Files.createTempDirectory("kugou-widget-trust-").toFile()
        try {
            val widgetsDir = File(tempRoot, "widgets").apply { mkdirs() }
            val zipFile = File(widgetsDir, "demo_code.zip")
            val jarV1 = "fake-jar-bytes-v1".toByteArray(Charsets.UTF_8)
            writeCodeWidgetZip(zipFile, jarV1)

            CustomWidgetStore.configure(tempRoot)
            val specV1 = CustomWidgetStore.find("custom:demo_code")
            assertNotNull(specV1)
            assertTrue(specV1.requiresTrust, "未信任代码小组件必须被拦截等待确认")
            assertNull(specV1.kotlinWidget)
            assertNull(specV1.dataWidget)
            assertEquals(CustomWidgetStore.sha256Hex(jarV1), specV1.codeSha256)

            val runtimeDir = File(widgetsDir, ".runtime")
            val extractedJars = runtimeDir.listFiles()?.filter { it.name.endsWith(".jar") }.orEmpty()
            assertTrue(extractedJars.isEmpty(), "未信任前不应向 .runtime 解压任何 jar")

            // 用户显式信任 v1 指纹后，v1 被标记为已信任
            assertTrue(CustomWidgetStore.trustCodeWidget(specV1.id, specV1.codeSha256))
            assertTrue(CustomWidgetStore.isCodeWidgetTrusted(specV1.id, specV1.codeSha256))

            // 若 zip 内的 jar 内容被替换（v2），指纹变化后必须再次要求信任
            val jarV2 = "fake-jar-bytes-v2-tampered".toByteArray(Charsets.UTF_8)
            writeCodeWidgetZip(zipFile, jarV2)
            CustomWidgetStore.reload()

            val specV2 = CustomWidgetStore.find("custom:demo_code")
            assertNotNull(specV2)
            assertTrue(specV2.requiresTrust, "jar 内容变更后必须重新要求用户信任")
            assertFalse(CustomWidgetStore.isCodeWidgetTrusted(specV2.id, specV2.codeSha256))
        } finally {
            CustomWidgetStore.resetForTest()
            tempRoot.deleteRecursively()
        }
    }
}
