package com.tcoaal.rusfi

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow

class InstallResultReceiver : BroadcastReceiver() {

    data class InstallEvent(
        val status: Int,
        val message: String,
    )

    companion object {
        private val _events = MutableSharedFlow<InstallEvent>(extraBufferCapacity = 4)
        val events = _events.asSharedFlow()
    }

    override fun onReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, -1)
        val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty()

        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            val confirmIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(Intent.EXTRA_INTENT)
            }
            if (confirmIntent != null) {
                confirmIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(confirmIntent)
                _events.tryEmit(InstallEvent(status, "Ожидание подтверждения установки..."))
                return
            }
        }

        val humanMessage = when (status) {
            PackageInstaller.STATUS_SUCCESS -> "Установка завершена успешно!"
            PackageInstaller.STATUS_FAILURE_ABORTED -> "Установка отменена пользователем."
            PackageInstaller.STATUS_FAILURE_CONFLICT ->
                "Конфликт подписи: на устройстве уже установлена версия игры с другой подписью. Удалите её или сохраните пропатченный APK."
            PackageInstaller.STATUS_FAILURE_INCOMPATIBLE ->
                "Пакет несовместим с этим устройством (проверьте ABI/split-пакеты)."
            PackageInstaller.STATUS_FAILURE_INVALID ->
                "Повреждённый или неполный установочный пакет."
            PackageInstaller.STATUS_FAILURE_STORAGE ->
                "Недостаточно памяти на устройстве."
            PackageInstaller.STATUS_FAILURE_BLOCKED ->
                "Установка заблокирована системой или политикой безопасности."
            else -> "Ошибка установки (код $status): $message"
        }
        _events.tryEmit(InstallEvent(status, humanMessage))
    }
}
