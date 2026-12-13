package com.tcoaal.rusfi

import com.android.apksig.ApkVerifier
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class ApkPatcherTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun patchInjectsTranslationUpdatesManifestAndSignsValidApk() {
        val workDir = tempFolder.newFolder("work")
        val outDir = tempFolder.newFolder("out")
        val inputApk = tempFolder.newFile("base.apk")

        val fakeManifestXml = "manifest-bytes".toByteArray()
        val fakeDex = ByteArray(1024) { (it % 251).toByte() }
        val fakeArsc = ByteArray(512) { (it % 127).toByte() }
        val fakeSo = ByteArray(2048) { (it % 199).toByte() }
        val initialManifest = JSONObject().apply {
            put("version", "3.0.13")
            put("dirs", JSONArray().put("data"))
            put("files", JSONObject().put("data/9c7050ae76645487", 123))
            put("alias", JSONObject().put("data/9c7050ae76645487", "data/9c7050ae76645487"))
        }.toString().toByteArray(StandardCharsets.UTF_8)

        ZipOutputStream(FileOutputStream(inputApk)).use { zos ->
            writeStored(zos, "AndroidManifest.xml", fakeManifestXml)
            writeDeflated(zos, "classes.dex", fakeDex)
            writeStored(zos, "resources.arsc", fakeArsc)
            writeStored(zos, "lib/arm64-v8a/libtest.so", fakeSo)
            writeDeflated(zos, "assets/www/payload-manifest.json", initialManifest)
            writeDeflated(zos, "META-INF/MANIFEST.MF", "Manifest-Version: 1.0\n".toByteArray())
            writeDeflated(zos, "META-INF/BNDLTOOL.RSA", byteArrayOf(1, 2, 3, 4))
        }

        val fakeCld = "LANGDATA{\"langName\":\"Русский\"}".toByteArray(StandardCharsets.UTF_8)
        val identity = LocalKeyStore.generateIdentity()

        val progressUpdates = mutableListOf<ApkPatcher.ProgressUpdate>()
        val result = ApkPatcher.patchApkListWithDeps(
            apks = listOf(inputApk),
            workDir = workDir,
            outDir = outDir,
            identity = identity,
            cldSize = fakeCld.size.toLong(),
            cldProvider = { ByteArrayInputStream(fakeCld) },
            onProgress = { progressUpdates.add(it) },
        )

        assertTrue(progressUpdates.isNotEmpty())
        assertEquals(100, progressUpdates.last().percent)

        assertEquals(1, result.patchedApks.size)
        assertEquals("3.0.13", result.gameVersion)
        val patchedApk = result.patchedApks.first()

        // Verify APK v2/v3 signatures (API 26+ ignores v1 when v2/v3 are present)
        val verifyResult = ApkVerifier.Builder(patchedApk)
            .setMinCheckedPlatformVersion(26)
            .build()
            .verify()
        assertTrue("APK verification failed: ${verifyResult.allErrors}", verifyResult.isVerified)
        assertTrue(verifyResult.isVerifiedUsingV2Scheme)
        assertTrue(verifyResult.isVerifiedUsingV3Scheme)

        val verifyV1 = ApkVerifier.Builder(patchedApk)
            .setMinCheckedPlatformVersion(21)
            .setMaxCheckedPlatformVersion(23)
            .build()
            .verify()
        assertTrue("APK v1 verification failed: ${verifyV1.allErrors}", verifyV1.isVerified)
        assertTrue(verifyV1.isVerifiedUsingV1Scheme)

        // Verify contents
        ZipFile(patchedApk).use { zf ->
            assertArrayEquals(fakeDex, zf.getInputStream(zf.getEntry("classes.dex")).readBytes())
            assertArrayEquals(fakeManifestXml, zf.getInputStream(zf.getEntry("AndroidManifest.xml")).readBytes())
            assertArrayEquals(
                fakeCld,
                zf.getInputStream(zf.getEntry("assets/www/languages/Русский.cld")).readBytes()
            )
            val updatedJson = JSONObject(
                String(
                    zf.getInputStream(zf.getEntry("assets/www/payload-manifest.json")).readBytes(),
                    StandardCharsets.UTF_8
                )
            )
            val dirs = updatedJson.getJSONArray("dirs")
            val dirList = (0 until dirs.length()).map { dirs.getString(it) }
            assertTrue(dirList.contains("languages"))
            assertEquals(
                fakeCld.size.toLong(),
                updatedJson.getJSONObject("files").getLong("languages/Русский.cld")
            )
            assertEquals(
                "languages/Русский.cld",
                updatedJson.getJSONObject("alias").getString("languages/русский.cld")
            )
        // Ensure old BNDLTOOL signature was stripped
        assertEquals(null, zf.getEntry("META-INF/BNDLTOOL.RSA"))
        }
    }

    @Test
    fun patchRealBaseApkIfPresent() {
        val realBase = File("_research/apk/base.apk").takeIf { it.exists() }
            ?: File("../_research/apk/base.apk").takeIf { it.exists() }
            ?: return
        val realCld = File("app/src/main/assets/russian.cld").takeIf { it.exists() }
            ?: File("src/main/assets/russian.cld").takeIf { it.exists() }
            ?: return

        val workDir = tempFolder.newFolder("real_work")
        val outDir = tempFolder.newFolder("real_out")
        val identity = LocalKeyStore.generateIdentity()

        val result = ApkPatcher.patchApkListWithDeps(
            apks = listOf(realBase),
            workDir = workDir,
            outDir = outDir,
            identity = identity,
            cldSize = realCld.length(),
            cldProvider = { realCld.inputStream() },
            onProgress = {},
        )

        val outApk = result.patchedApks.single()
        val verify = ApkVerifier.Builder(outApk)
            .setMinCheckedPlatformVersion(26)
            .build()
            .verify()
        assertTrue("Real APK verify failed: ${verify.allErrors}", verify.isVerified)
        assertEquals("3.0.13", result.gameVersion)
    }

    private fun writeStored(zos: ZipOutputStream, name: String, data: ByteArray) {
        val crc = CRC32().apply { update(data) }.value
        val e = ZipEntry(name).apply {
            method = ZipEntry.STORED
            size = data.size.toLong()
            compressedSize = data.size.toLong()
            this.crc = crc
        }
        zos.putNextEntry(e)
        zos.write(data)
        zos.closeEntry()
    }

    private fun writeDeflated(zos: ZipOutputStream, name: String, data: ByteArray) {
        val e = ZipEntry(name).apply { method = ZipEntry.DEFLATED }
        zos.putNextEntry(e)
        zos.write(data)
        zos.closeEntry()
    }
}
