package com.tcoaal.rusfi

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.provider.Settings
import android.view.View
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.tcoaal.rusfi.databinding.ActivityMainBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding

    private sealed class SourceTarget {
        data class DocumentUri(val uri: Uri, val name: String, val sizeBytes: Long) : SourceTarget()
        data class InstalledGame(val info: ApkPatcher.InstalledGameInfo) : SourceTarget()
    }

    private var selectedSource: SourceTarget? = null
    private var installedInfo: ApkPatcher.InstalledGameInfo? = null
    private var cachedPatch: ApkPatcher.PatchResult? = null
    private var cachedPatchSourceKey: String? = null
    private var isBusy: Boolean = false
    private var pendingInstallAfterPermission: Boolean = false
    private var awaitingUninstallForInstall: Boolean = false

    private val logLines = mutableListOf<String>()
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    private val openFileLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            val (name, size) = queryFileMeta(uri)
            selectedSource = SourceTarget.DocumentUri(uri, name, size)
            invalidatePatchCache()
            addLog("Выбран файл: $name (${formatSize(size)})")
            hideFeedback()
            renderState()
        }
    }

    private val saveFileLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { outUri ->
        val result = cachedPatch ?: return@registerForActivityResult
        if (outUri == null) {
            addLog("Сохранение отменено.")
            return@registerForActivityResult
        }
        lifecycleScope.launch {
            setBusy(true, "Сохранение файла...", indeterminate = true)
            try {
                withContext(Dispatchers.IO) {
                    contentResolver.openOutputStream(outUri)?.use { out ->
                        if (result.patchedApks.size == 1) {
                            result.patchedApks.first().inputStream().use { it.copyTo(out, 256 * 1024) }
                        } else {
                            ApkPatcher.writeBundleZip(result.patchedApks, out)
                        }
                    } ?: error("Не удалось открыть выбранное место для записи")
                }
                addLog("Файл сохранён.")
                showFeedback("Готово — файл сохранён.", isOk = true)
            } catch (t: Throwable) {
                val msg = t.localizedMessage ?: t.javaClass.simpleName
                addLog("Ошибка сохранения: $msg")
                showFeedback("Ошибка сохранения: $msg", isOk = false)
            } finally {
                setBusy(false)
            }
        }
    }

    private val unknownSourcesLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        val granted = Build.VERSION.SDK_INT < Build.VERSION_CODES.O ||
            packageManager.canRequestPackageInstalls()
        if (granted && pendingInstallAfterPermission) {
            pendingInstallAfterPermission = false
            addLog("Разрешение на установку выдано.")
            startPatchAndInstallFlow()
        } else {
            pendingInstallAfterPermission = false
            addLog("Разрешение на установку не выдано.")
            showFeedback("Без этого разрешения патчер не сможет сам запустить установку игры.", isOk = false)
        }
    }

    private val uninstallLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        if (!awaitingUninstallForInstall) return@registerForActivityResult
        awaitingUninstallForInstall = false

        val stillInstalled = ApkPatcher.inspectInstalledGame(this)
        installedInfo = stillInstalled
        if (stillInstalled == null) {
            addLog("Старая версия удалена, запуск установки...")
            val ready = cachedPatch
            if (ready != null) {
                launchSystemInstaller(ready)
            } else {
                setBusy(false)
                renderState()
            }
        } else {
            addLog("Удаление отменено.")
            setBusy(false)
            showFeedback(
                "Удаление отменено. Патч уже готов — можете нажать «Продолжить установку» или сохранить APK.",
                isOk = true
            )
            renderState()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.heroVideo.setVideoRawRes(R.raw.hero_loop)

        binding.topAppBar.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.action_log -> {
                    showLogDialog()
                    true
                }
                R.id.action_about -> {
                    showAboutDialog()
                    true
                }
                else -> false
            }
        }

        binding.btnPrimary.setOnClickListener {
            if (selectedSource == null && !hasValidCachedPatch()) {
                openFileLauncher.launch(arrayOf("*/*"))
            } else {
                startPatchAndInstallFlow()
            }
        }

        binding.btnOpenGame.setOnClickListener {
            val launch = packageManager.getLaunchIntentForPackage(ApkPatcher.TARGET_PACKAGE)
            if (launch != null) {
                startActivity(launch)
            } else {
                showFeedback("Не удалось открыть игру.", isOk = false)
            }
        }

        binding.btnPickFile.setOnClickListener {
            openFileLauncher.launch(arrayOf("*/*"))
        }

        binding.btnSaveFile.setOnClickListener {
            startPatchAndSaveFlow()
        }

        lifecycleScope.launch {
            InstallResultReceiver.events.collect { ev ->
                addLog("PackageInstaller [${ev.status}]: ${ev.message}")
                when (ev.status) {
                    PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                        updateProgress(100, "Подтвердите установку...")
                    }
                    PackageInstaller.STATUS_SUCCESS -> {
                        setBusy(false)
                        invalidatePatchCache()
                        refreshInstalledGame(autoSelectIfEmpty = true)
                        showFeedback(
                            "Готово! Запустите игру и выберите «Русский» в настройках языка.",
                            isOk = true
                        )
                    }
                    else -> {
                        setBusy(false)
                        refreshInstalledGame(autoSelectIfEmpty = false)
                        showFeedback(ev.message, isOk = false)
                    }
                }
            }
        }

        refreshInstalledGame(autoSelectIfEmpty = true)
    }

    override fun onResume() {
        super.onResume()
        binding.heroVideo.resumePlayback()
        if (!isBusy && !awaitingUninstallForInstall) {
            refreshInstalledGame(autoSelectIfEmpty = selectedSource == null)
        }
    }

    override fun onPause() {
        binding.heroVideo.pausePlayback()
        super.onPause()
    }

    private fun refreshInstalledGame(autoSelectIfEmpty: Boolean) {
        val info = ApkPatcher.inspectInstalledGame(this)
        installedInfo = info
        if (info != null) {
            if (autoSelectIfEmpty || selectedSource is SourceTarget.InstalledGame) {
                selectedSource = SourceTarget.InstalledGame(info)
            }
        } else if (selectedSource is SourceTarget.InstalledGame) {
            if (cachedPatch == null) {
                selectedSource = null
            }
        }
        renderState()
    }

    private fun renderState() {
        val src = selectedSource
        val inst = installedInfo

        when {
            src is SourceTarget.DocumentUri -> {
                val sizeLabel = if (src.sizeBytes > 0) " (${formatSize(src.sizeBytes)})" else ""
                binding.tvStatusTitle.text = "Выбран файл: ${src.name}$sizeLabel"
                binding.tvStatusHint.text = when {
                    inst == null -> "Патчер вошьёт перевод, подпишет APK и сразу запустит установку."
                    inst.matchesLocalSignature -> "Подпись совпадает с установленной — игра обновится без удаления."
                    else -> "На устройстве стоит версия с другой подписью — перед установкой она будет заменена."
                }
            }
            inst != null -> {
                if (inst.hasRussianTranslation) {
                    binding.tvStatusTitle.text = "Перевод уже установлен (v${inst.versionName})"
                    binding.tvStatusHint.text = if (inst.matchesLocalSignature) {
                        "Если нужно обновить файл перевода, просто нажмите кнопку ниже — сохранения останутся."
                    } else {
                        "Файл Русский.cld уже присутствует в установленной сборке."
                    }
                } else {
                    binding.tvStatusTitle.text =
                        "Игра найдена · v${inst.versionName} (${formatSize(inst.totalSizeBytes)})"
                    binding.tvStatusHint.text = if (inst.matchesLocalSignature) {
                        "Нажмите кнопку ниже — перевод установится поверх без удаления игры."
                    } else {
                        "После сборки патча откроется удаление оригинала, а затем сразу начнётся установка."
                    }
                }
            }
            else -> {
                binding.tvStatusTitle.text = "Игра не найдена на устройстве"
                binding.tvStatusHint.text =
                    "Установите игру заранее или выберите скачанный .apk, .apks или .xapk файл вручную."
            }
        }

        val hasReadyPatch = hasValidCachedPatch()
        binding.btnPrimary.text = when {
            src == null && !hasReadyPatch -> getString(R.string.btn_pick_apk)
            hasReadyPatch -> getString(R.string.btn_continue_install)
            inst != null && inst.hasRussianTranslation && inst.matchesLocalSignature && src is SourceTarget.InstalledGame ->
                getString(R.string.btn_reinstall_rus)
            else -> getString(R.string.btn_install_rus)
        }

        val hasSource = src != null || hasReadyPatch
        binding.secondaryActionsRow.visibility = if (hasSource) View.VISIBLE else View.GONE
        binding.btnOpenGame.visibility = if (inst != null && !isBusy) View.VISIBLE else View.GONE
        binding.btnSaveFile.isEnabled = !isBusy && hasSource
        binding.btnPrimary.isEnabled = !isBusy
        binding.btnPickFile.isEnabled = !isBusy
    }

    private fun startPatchAndInstallFlow() {
        hideFeedback()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !packageManager.canRequestPackageInstalls()) {
            pendingInstallAfterPermission = true
            addLog("Запрос разрешения на установку приложений.")
            val intent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:$packageName")
            )
            unknownSourcesLauncher.launch(intent)
            return
        }

        val existing = getValidCachedPatch()
        if (existing != null) {
            addLog("Используется готовый патч (${existing.patchedApks.size} APK).")
            proceedToInstall(existing)
            return
        }

        val src = selectedSource ?: return
        lifecycleScope.launch {
            setBusy(true, "Подготовка...", indeterminate = false, percent = 2)
            try {
                val result = runPatcher(src)
                cachePatchResult(src, result)
                proceedToInstall(result)
            } catch (t: Throwable) {
                val msg = t.localizedMessage ?: t.javaClass.simpleName
                addLog("Ошибка: $msg")
                setBusy(false)
                showFeedback(msg, isOk = false)
            }
        }
    }

    private fun startPatchAndSaveFlow() {
        hideFeedback()
        val existing = getValidCachedPatch()
        if (existing != null) {
            launchSavePicker(existing)
            return
        }

        val src = selectedSource ?: return
        lifecycleScope.launch {
            setBusy(true, "Сборка файла...", indeterminate = false, percent = 2)
            try {
                val result = runPatcher(src)
                cachePatchResult(src, result)
                setBusy(false)
                launchSavePicker(result)
            } catch (t: Throwable) {
                val msg = t.localizedMessage ?: t.javaClass.simpleName
                addLog("Ошибка: $msg")
                setBusy(false)
                showFeedback(msg, isOk = false)
            }
        }
    }

    private suspend fun runPatcher(src: SourceTarget): ApkPatcher.PatchResult {
        return withContext(Dispatchers.IO) {
            when (src) {
                is SourceTarget.DocumentUri -> ApkPatcher.patchFromUri(
                    this@MainActivity,
                    src.uri,
                    src.name,
                ) { p -> runOnUiThread { updateProgress(p.percent, p.stage) } }

                is SourceTarget.InstalledGame -> ApkPatcher.patchInstalledApks(
                    this@MainActivity,
                    src.info.apkPaths,
                ) { p -> runOnUiThread { updateProgress(p.percent, p.stage) } }
            }
        }.also { res ->
            val cldMb = String.format(Locale.US, "%.2f", res.cldSizeBytes / (1024.0 * 1024.0))
            addLog("Собрано: v${res.gameVersion}, Русский.cld ($cldMb МБ), APK: ${res.patchedApks.size}")
        }
    }

    private fun proceedToInstall(result: ApkPatcher.PatchResult) {
        val currentGame = ApkPatcher.inspectInstalledGame(this)
        installedInfo = currentGame

        if (currentGame != null && !currentGame.matchesLocalSignature) {
            setBusy(false)
            MaterialAlertDialogBuilder(this)
                .setTitle("Замена оригинальной сборки")
                .setMessage(
                    "Текущая игра установлена с другой подписью — Android не позволит обновить её поверх.\n\n" +
                        "Сейчас откроется окно удаления оригинала (сохранения игры очистятся), " +
                        "а сразу после удаления автоматически начнётся установка русифицированной версии."
                )
                .setPositiveButton("Удалить и установить") { _, _ ->
                    awaitingUninstallForInstall = true
                    setBusy(true, "Ожидание удаления оригинала...", indeterminate = true)
                    addLog("Удаление ${ApkPatcher.TARGET_PACKAGE}...")
                    val delIntent = Intent(
                        Intent.ACTION_DELETE,
                        Uri.parse("package:${ApkPatcher.TARGET_PACKAGE}")
                    )
                    uninstallLauncher.launch(delIntent)
                }
                .setNegativeButton("Отмена") { _, _ ->
                    showFeedback(
                        "Патч уже собран. Нажмите «Продолжить установку» когда будете готовы.",
                        isOk = true
                    )
                    renderState()
                }
                .show()
            return
        }

        launchSystemInstaller(result)
    }

    private fun launchSystemInstaller(result: ApkPatcher.PatchResult) {
        setBusy(true, "Запуск установщика...", indeterminate = true)
        addLog("PackageInstaller (${result.patchedApks.size} APK)...")
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    SplitInstaller.install(this@MainActivity, result.patchedApks)
                }
            } catch (t: Throwable) {
                val msg = t.localizedMessage ?: t.javaClass.simpleName
                addLog("Ошибка установщика: $msg")
                setBusy(false)
                showFeedback("Ошибка установщика: $msg", isOk = false)
            }
        }
    }

    private fun launchSavePicker(result: ApkPatcher.PatchResult) {
        val outName = if (result.isSplitBundle) {
            "TCOAAL_rus_patched.apks"
        } else {
            "TCOAAL_rus_patched.apk"
        }
        saveFileLauncher.launch(outName)
    }

    private fun sourceKey(src: SourceTarget?): String? = when (src) {
        is SourceTarget.DocumentUri -> "uri:${src.uri}:${src.sizeBytes}"
        is SourceTarget.InstalledGame -> "inst:${src.info.versionName}:${src.info.totalSizeBytes}:${src.info.matchesLocalSignature}"
        null -> null
    }

    private fun cachePatchResult(src: SourceTarget, result: ApkPatcher.PatchResult) {
        cachedPatch = result
        cachedPatchSourceKey = sourceKey(src)
    }

    private fun hasValidCachedPatch(): Boolean = getValidCachedPatch() != null

    private fun getValidCachedPatch(): ApkPatcher.PatchResult? {
        val res = cachedPatch ?: return null
        if (res.patchedApks.any { !it.exists() }) return null
        val curKey = sourceKey(selectedSource)
        if (curKey != null && cachedPatchSourceKey != null && curKey != cachedPatchSourceKey) {
            return null
        }
        return res
    }

    private fun invalidatePatchCache() {
        cachedPatch = null
        cachedPatchSourceKey = null
    }

    private fun setBusy(
        busy: Boolean,
        stage: String = "",
        indeterminate: Boolean = false,
        percent: Int = 0,
    ) {
        isBusy = busy
        binding.progressContainer.visibility = if (busy) View.VISIBLE else View.GONE
        if (busy) {
            binding.progressBar.isIndeterminate = indeterminate
            if (!indeterminate) {
                binding.progressBar.setProgressCompat(percent, true)
                binding.tvProgressPercent.text = "$percent%"
            } else {
                binding.tvProgressPercent.text = ""
            }
            binding.tvProgressStage.text = stage
        }
        renderState()
    }

    private fun updateProgress(percent: Int, stage: String) {
        binding.progressContainer.visibility = View.VISIBLE
        binding.progressBar.isIndeterminate = false
        binding.progressBar.setProgressCompat(percent, true)
        binding.tvProgressStage.text = stage
        binding.tvProgressPercent.text = "$percent%"
    }

    private fun showFeedback(message: String, isOk: Boolean) {
        binding.feedbackCard.visibility = View.VISIBLE
        binding.tvFeedback.text = message
        val textCol = ContextCompat.getColor(
            this,
            if (isOk) R.color.status_ok_text else R.color.status_err_text
        )
        val bgCol = ContextCompat.getColor(
            this,
            if (isOk) R.color.status_ok_bg else R.color.status_err_bg
        )
        binding.tvFeedback.setTextColor(textCol)
        binding.feedbackCard.setCardBackgroundColor(bgCol)
    }

    private fun hideFeedback() {
        binding.feedbackCard.visibility = View.GONE
    }

    private fun addLog(message: String) {
        val ts = timeFmt.format(Date())
        logLines.add("[$ts] $message")
    }

    private fun showLogDialog() {
        val text = if (logLines.isEmpty()) "Журнал пока пуст." else logLines.joinToString("\n")
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.menu_log)
            .setMessage(text)
            .setPositiveButton("Закрыть", null)
            .setNeutralButton("Копировать") { _, _ ->
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("TcoaalRusfi log", text))
                Toast.makeText(this, "Журнал скопирован", Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    private fun showAboutDialog() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.about_title)
            .setMessage(R.string.about_body)
            .setPositiveButton("Закрыть", null)
            .show()
    }

    private fun queryFileMeta(uri: Uri): Pair<String, Long> {
        var name = "game.apk"
        var size = 0L
        contentResolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
            null,
            null,
            null
        )?.use { c ->
            if (c.moveToFirst()) {
                val nIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sIdx = c.getColumnIndex(OpenableColumns.SIZE)
                if (nIdx >= 0) name = c.getString(nIdx) ?: name
                if (sIdx >= 0 && !c.isNull(sIdx)) size = c.getLong(sIdx)
            }
        }
        return name to size
    }

    private fun formatSize(bytes: Long): String {
        val mb = bytes / (1024.0 * 1024.0)
        return if (mb >= 1.0) {
            String.format(Locale.US, "%.1f МБ", mb)
        } else {
            String.format(Locale.US, "%.0f КБ", bytes / 1024.0)
        }
    }
}
