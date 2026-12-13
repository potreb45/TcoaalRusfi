package com.tcoaal.rusfi

import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import com.android.apksig.ApkSigner
import com.android.apksig.KeyConfig
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.FilterOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

object ApkPatcher {

    const val TARGET_PACKAGE = "com.boltledger.fasteners"
    private const val ASSET_CLD_NAME = "russian.cld"
    private const val TARGET_MANIFEST_PATH = "assets/www/payload-manifest.json"
    private const val TARGET_CLD_PATH = "assets/www/languages/Русский.cld"
    private const val MANIFEST_CLD_KEY = "languages/Русский.cld"
    private const val MANIFEST_CLD_ALIAS = "languages/русский.cld"
    private const val MANIFEST_CLD_ALIAS_NO_EXT = "languages/русский"

    data class ProgressUpdate(
        val percent: Int,
        val stage: String,
    )

    data class InstalledGameInfo(
        val packageName: String,
        val versionName: String,
        val apkPaths: List<String>,
        val totalSizeBytes: Long,
        val hasRussianTranslation: Boolean,
        val matchesLocalSignature: Boolean,
    )

    data class PatchResult(
        val patchedApks: List<File>,
        val isSplitBundle: Boolean,
        val gameVersion: String,
        val cldSizeBytes: Long,
    )

    private class CountingOutputStream(out: OutputStream) : FilterOutputStream(out) {
        var bytesWritten: Long = 0L
            private set

        override fun write(b: Int) {
            out.write(b)
            bytesWritten++
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            out.write(b, off, len)
            bytesWritten += len
        }
    }

    fun inspectInstalledGame(context: Context): InstalledGameInfo? {
        val pm = context.packageManager
        val pkgInfo = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(
                    TARGET_PACKAGE,
                    PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong())
                )
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(TARGET_PACKAGE, PackageManager.GET_SIGNING_CERTIFICATES)
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(TARGET_PACKAGE, PackageManager.GET_SIGNATURES)
            }
        } catch (_: Exception) {
            return null
        }

        val appInfo = pkgInfo.applicationInfo ?: return null
        val paths = buildList {
            add(appInfo.sourceDir)
            appInfo.splitSourceDirs?.let { addAll(it) }
        }
        val totalBytes = paths.sumOf { File(it).length() }
        val hasRus = hasEntry(File(appInfo.sourceDir), TARGET_CLD_PATH)

        val localSha = LocalKeyStore.getExistingCertSha256(context)
        val installedCertBytes = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val si = pkgInfo.signingInfo
            val signers = if (si?.hasMultipleSigners() == true) {
                si.apkContentsSigners
            } else {
                si?.signingCertificateHistory
            }
            signers?.firstOrNull()?.toByteArray()
        } else {
            @Suppress("DEPRECATION")
            pkgInfo.signatures?.firstOrNull()?.toByteArray()
        }
        val sameSig = localSha != null &&
            installedCertBytes != null &&
            localSha.contentEquals(LocalKeyStore.sha256(installedCertBytes))

        return InstalledGameInfo(
            packageName = TARGET_PACKAGE,
            versionName = pkgInfo.versionName ?: "?",
            apkPaths = paths,
            totalSizeBytes = totalBytes,
            hasRussianTranslation = hasRus,
            matchesLocalSignature = sameSig,
        )
    }

    fun patchFromUri(
        context: Context,
        inputUri: Uri,
        displayName: String?,
        onProgress: (ProgressUpdate) -> Unit,
    ): PatchResult {
        val workDir = File(context.cacheDir, "patch_work").apply {
            deleteRecursively()
            mkdirs()
        }
        val inputFile = File(workDir, sanitizeFileName(displayName ?: "input.apk"))
        onProgress(ProgressUpdate(5, "Чтение выбранного файла..."))
        context.contentResolver.openInputStream(inputUri)?.use { input ->
            FileOutputStream(inputFile).use { output ->
                input.copyTo(output, bufferSize = 256 * 1024)
            }
        } ?: error("Не удалось открыть выбранный файл")

        return patchFileOrBundle(context, inputFile, workDir, onProgress)
    }

    fun patchInstalledApks(
        context: Context,
        apkPaths: List<String>,
        onProgress: (ProgressUpdate) -> Unit,
    ): PatchResult {
        val workDir = File(context.cacheDir, "patch_work").apply {
            deleteRecursively()
            mkdirs()
        }
        onProgress(ProgressUpdate(5, "Копирование файлов установленной игры..."))
        val copied = apkPaths.mapIndexed { idx, path ->
            val src = File(path)
            val dst = File(workDir, "in_${idx}_${src.name}")
            src.inputStream().use { input ->
                dst.outputStream().use { output -> input.copyTo(output, 256 * 1024) }
            }
            dst
        }
        return patchApkList(context, copied, workDir, onProgress)
    }

    private fun patchFileOrBundle(
        context: Context,
        inputFile: File,
        workDir: File,
        onProgress: (ProgressUpdate) -> Unit,
    ): PatchResult {
        val lower = inputFile.name.lowercase(Locale.ROOT)
        val apks = mutableListOf<File>()

        if (lower.endsWith(".apk") && hasEntry(inputFile, "AndroidManifest.xml")) {
            apks.add(inputFile)
        } else {
            onProgress(ProgressUpdate(12, "Распаковка архива (${inputFile.name})..."))
            ZipInputStream(FileInputStream(inputFile).buffered(256 * 1024)).use { zis ->
                var idx = 0
                while (true) {
                    val entry = zis.nextEntry ?: break
                    if (!entry.isDirectory && entry.name.lowercase(Locale.ROOT).endsWith(".apk")) {
                        val outApk = File(workDir, "split_${idx++}_${File(entry.name).name}")
                        FileOutputStream(outApk).use { out -> zis.copyTo(out, 256 * 1024) }
                        apks.add(outApk)
                    }
                    zis.closeEntry()
                }
            }
            if (apks.isEmpty() && hasEntry(inputFile, "AndroidManifest.xml")) {
                apks.add(inputFile)
            }
        }

        if (apks.isEmpty()) {
            error("В выбранном файле не найдено ни одного APK.")
        }

        return patchApkList(context, apks, workDir, onProgress)
    }

    private fun patchApkList(
        context: Context,
        apks: List<File>,
        workDir: File,
        onProgress: (ProgressUpdate) -> Unit,
    ): PatchResult {
        val outDir = File(context.cacheDir, "patched_out").apply {
            deleteRecursively()
            mkdirs()
        }
        onProgress(ProgressUpdate(16, "Подготовка локального ключа подписи..."))
        val identity = LocalKeyStore.getOrCreate(context)
        val cldSize = readAssetSize(context, ASSET_CLD_NAME)
        return patchApkListWithDeps(
            apks = apks,
            workDir = workDir,
            outDir = outDir,
            identity = identity,
            cldSize = cldSize,
            cldProvider = { context.assets.open(ASSET_CLD_NAME) },
            onProgress = onProgress,
        )
    }

    internal fun patchApkListWithDeps(
        apks: List<File>,
        workDir: File,
        outDir: File,
        identity: LocalKeyStore.SigningIdentity,
        cldSize: Long,
        cldProvider: () -> InputStream,
        onProgress: (ProgressUpdate) -> Unit,
    ): PatchResult {
        val baseApk = apks.firstOrNull { hasEntry(it, TARGET_MANIFEST_PATH) }
            ?: error("Не найден $TARGET_MANIFEST_PATH. Выберите APK игры The Coffin of Andy and Leyley.")

        val signerConfig = ApkSigner.SignerConfig.Builder(
            "TcoaalRusfi",
            KeyConfig.Jca(identity.privateKey),
            listOf(identity.certificate),
        ).build()

        var detectedVersion = "?"
        val signedOutputs = mutableListOf<File>()
        val totalApks = apks.size

        apks.forEachIndexed { index, apk ->
            val isBase = (apk == baseApk)
            val unsignedFile = File(workDir, "unsigned_${apk.name}")
            val signedFile = File(outDir, apk.name)

            if (isBase) {
                detectedVersion = patchBaseApk(apk, unsignedFile, cldSize, cldProvider) { subFrac ->
                    val pct = 18 + (subFrac * 52).toInt().coerceIn(0, 52)
                    onProgress(ProgressUpdate(pct, "Вшивание перевода в ${apk.name}..."))
                }
            } else {
                val pct = 72 + ((index.toFloat() / totalApks) * 8).toInt()
                onProgress(ProgressUpdate(pct, "Подготовка split-пакета ${apk.name}..."))
                stripSignatureAndCopy(apk, unsignedFile)
            }

            val signPct = 80 + (((index + 1).toFloat() / totalApks) * 18).toInt().coerceIn(0, 18)
            onProgress(ProgressUpdate(signPct, "Подпись ${apk.name} (${index + 1}/$totalApks)..."))
            ApkSigner.Builder(listOf(signerConfig))
                .setInputApk(unsignedFile)
                .setOutputApk(signedFile)
                .setV1SigningEnabled(true)
                .setV2SigningEnabled(true)
                .setV3SigningEnabled(true)
                .setMinSdkVersion(26)
                .build()
                .sign()

            unsignedFile.delete()
            signedOutputs.add(signedFile)
        }

        workDir.deleteRecursively()
        onProgress(ProgressUpdate(100, "Пакет готов к установке."))

        return PatchResult(
            patchedApks = signedOutputs,
            isSplitBundle = signedOutputs.size > 1,
            gameVersion = detectedVersion,
            cldSizeBytes = cldSize,
        )
    }

    fun writeBundleZip(apks: List<File>, outStream: OutputStream) {
        ZipOutputStream(BufferedOutputStream(outStream, 256 * 1024)).use { zos ->
            val buf = ByteArray(256 * 1024)
            for (apk in apks) {
                val entry = ZipEntry(apk.name).apply {
                    method = ZipEntry.STORED
                    size = apk.length()
                    compressedSize = apk.length()
                    crc = crc32File(apk)
                }
                zos.putNextEntry(entry)
                FileInputStream(apk).use { input ->
                    while (true) {
                        val r = input.read(buf)
                        if (r <= 0) break
                        zos.write(buf, 0, r)
                    }
                }
                zos.closeEntry()
            }
        }
    }

    private fun patchBaseApk(
        srcApk: File,
        dstApk: File,
        cldSize: Long,
        cldProvider: () -> InputStream,
        onFraction: (Float) -> Unit,
    ): String {
        var gameVersion = "?"
        ZipFile(srcApk).use { zip ->
            val manifestEntry = zip.getEntry(TARGET_MANIFEST_PATH)
                ?: error("В APK отсутствует $TARGET_MANIFEST_PATH")
            val manifestBytes = zip.getInputStream(manifestEntry).use { it.readBytes() }
            val manifestJson = JSONObject(String(manifestBytes, StandardCharsets.UTF_8))
            gameVersion = manifestJson.optString("version", "?")

            val updatedManifestBytes = updatePayloadManifest(manifestJson, cldSize)

            val totalEntries = zip.size().coerceAtLeast(1)
            var processed = 0
            var lastReportedPct = -1

            val cos = CountingOutputStream(BufferedOutputStream(FileOutputStream(dstApk), 256 * 1024))
            ZipOutputStream(cos).use { zos ->
                val buf = ByteArray(256 * 1024)
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    val e = entries.nextElement()
                    processed++
                    val pct = (processed * 80) / totalEntries
                    if (pct != lastReportedPct && pct % 4 == 0) {
                        lastReportedPct = pct
                        onFraction(pct / 100f)
                    }

                    val name = e.name
                    if (isSignatureArtifact(name)) continue
                    if (name == TARGET_MANIFEST_PATH || name == TARGET_CLD_PATH) continue

                    copyEntry(zip, e, zos, cos, buf)
                }

                onFraction(0.85f)
                val cldEntry = ZipEntry(TARGET_CLD_PATH).apply {
                    method = ZipEntry.DEFLATED
                }
                zos.putNextEntry(cldEntry)
                cldProvider().use { cldIn ->
                    while (true) {
                        val r = cldIn.read(buf)
                        if (r <= 0) break
                        zos.write(buf, 0, r)
                    }
                }
                zos.closeEntry()

                onFraction(0.96f)
                val newManifestEntry = ZipEntry(TARGET_MANIFEST_PATH).apply {
                    method = ZipEntry.DEFLATED
                }
                zos.putNextEntry(newManifestEntry)
                zos.write(updatedManifestBytes)
                zos.closeEntry()
            }
        }
        onFraction(1.0f)
        return gameVersion
    }

    private fun stripSignatureAndCopy(srcApk: File, dstApk: File) {
        ZipFile(srcApk).use { zip ->
            val cos = CountingOutputStream(BufferedOutputStream(FileOutputStream(dstApk), 256 * 1024))
            ZipOutputStream(cos).use { zos ->
                val buf = ByteArray(256 * 1024)
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    val e = entries.nextElement()
                    if (isSignatureArtifact(e.name)) continue
                    copyEntry(zip, e, zos, cos, buf)
                }
            }
        }
    }

    private fun copyEntry(
        zip: ZipFile,
        srcEntry: ZipEntry,
        zos: ZipOutputStream,
        cos: CountingOutputStream,
        buf: ByteArray,
    ) {
        if (srcEntry.isDirectory) {
            val dirEntry = ZipEntry(srcEntry.name)
            zos.putNextEntry(dirEntry)
            zos.closeEntry()
            return
        }

        val outEntry = ZipEntry(srcEntry.name)
        if (srcEntry.method == ZipEntry.STORED) {
            outEntry.method = ZipEntry.STORED
            outEntry.size = srcEntry.size
            outEntry.compressedSize = srcEntry.size
            outEntry.crc = srcEntry.crc

            if (srcEntry.size > 0L) {
                val align = if (srcEntry.name.endsWith(".so")) 16384L else 4L
                val nameBytesLen = srcEntry.name.toByteArray(StandardCharsets.UTF_8).size
                val dataOffset = cos.bytesWritten + 30L + nameBytesLen
                val rem = (dataOffset % align).toInt()
                val pad = if (rem == 0) 0 else (align.toInt() - rem)
                if (pad > 0) {
                    outEntry.extra = ByteArray(pad)
                }
            }
        } else {
            outEntry.method = ZipEntry.DEFLATED
        }

        zos.putNextEntry(outEntry)
        zip.getInputStream(srcEntry).use { input ->
            while (true) {
                val r = input.read(buf)
                if (r <= 0) break
                zos.write(buf, 0, r)
            }
        }
        zos.closeEntry()
    }

    private fun updatePayloadManifest(manifest: JSONObject, cldSize: Long): ByteArray {
        val dirs = manifest.optJSONArray("dirs") ?: JSONArray()
        var hasLanguagesDir = false
        for (i in 0 until dirs.length()) {
            if (dirs.optString(i) == "languages") {
                hasLanguagesDir = true
                break
            }
        }
        if (!hasLanguagesDir) {
            dirs.put("languages")
            manifest.put("dirs", dirs)
        }

        val files = manifest.optJSONObject("files") ?: JSONObject()
        files.put(MANIFEST_CLD_KEY, cldSize)
        manifest.put("files", files)

        val alias = manifest.optJSONObject("alias") ?: JSONObject()
        alias.put(MANIFEST_CLD_ALIAS, MANIFEST_CLD_KEY)
        alias.put(MANIFEST_CLD_ALIAS_NO_EXT, MANIFEST_CLD_KEY)
        manifest.put("alias", alias)

        return manifest.toString().toByteArray(StandardCharsets.UTF_8)
    }

    private fun isSignatureArtifact(name: String): Boolean {
        if (name == "stamp-cert-sha256") return true
        if (!name.startsWith("META-INF/")) return false
        val upper = name.uppercase(Locale.ROOT)
        return upper == "META-INF/MANIFEST.MF" ||
            upper.endsWith(".SF") ||
            upper.endsWith(".RSA") ||
            upper.endsWith(".DSA") ||
            upper.endsWith(".EC")
    }

    private fun hasEntry(apk: File, entryName: String): Boolean {
        return try {
            ZipFile(apk).use { it.getEntry(entryName) != null }
        } catch (_: Exception) {
            false
        }
    }

    private fun readAssetSize(context: Context, assetName: String): Long {
        var total = 0L
        val buf = ByteArray(64 * 1024)
        context.assets.open(assetName).use { input ->
            while (true) {
                val r = input.read(buf)
                if (r <= 0) break
                total += r
            }
        }
        return total
    }

    private fun crc32File(file: File): Long {
        val crc = CRC32()
        val buf = ByteArray(256 * 1024)
        FileInputStream(file).use { input ->
            while (true) {
                val r = input.read(buf)
                if (r <= 0) break
                crc.update(buf, 0, r)
            }
        }
        return crc.value
    }

    private fun sanitizeFileName(name: String): String {
        val clean = name.replace(Regex("[^A-Za-z0-9._-]"), "_")
        return clean.ifBlank { "input.apk" }
    }
}
