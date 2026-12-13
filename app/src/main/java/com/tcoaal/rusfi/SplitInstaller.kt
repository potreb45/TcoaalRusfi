package com.tcoaal.rusfi

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import java.io.File
import java.io.FileInputStream

object SplitInstaller {

    fun install(context: Context, apks: List<File>) {
        require(apks.isNotEmpty()) { "Нет файлов APK для установки" }
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(
            PackageInstaller.SessionParams.MODE_FULL_INSTALL
        )
        val totalBytes = apks.sumOf { it.length() }
        params.setSize(totalBytes)

        val sessionId = installer.createSession(params)
        val session = installer.openSession(sessionId)
        try {
            val buf = ByteArray(64 * 1024)
            apks.forEachIndexed { idx, apk ->
                session.openWrite("apk_$idx", 0, apk.length()).use { out ->
                    FileInputStream(apk).use { input ->
                        while (true) {
                            val r = input.read(buf)
                            if (r <= 0) break
                            out.write(buf, 0, r)
                        }
                    }
                    session.fsync(out)
                }
            }

            val intent = Intent(context, InstallResultReceiver::class.java)
            val pendingIntent = PendingIntent.getBroadcast(
                context,
                sessionId,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            )
            session.commit(pendingIntent.intentSender)
        } catch (t: Throwable) {
            session.abandon()
            throw t
        } finally {
            session.close()
        }
    }
}
