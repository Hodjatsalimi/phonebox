package net.oxog.phonebox.deskpanel

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings
import java.io.File
import java.util.concurrent.Executors

/**
 * Updates this app over the paired link (#1274), for a phone whose USB port only charges: the agent installs the app
 * over adb only while USB carries data. The agent hands over the release APK it checked against SHA256SUMS
 * (GET /api/app/apk, which serves nothing else), and Android's package installer asks the user to confirm.
 *
 * Android installs it only over an app signed with the same key; before handing it over, this also checks that the
 * file is this app and a newer version of it, so a wrong file never reaches the installer's dialog.
 *
 * States go to the panel through [onState]: "downloading", "permission" (the "Install unknown apps" screen was opened:
 * allow it and tap again), "none" (the computer has no newer app), "failed", and "idle" (the user cancelled).
 */
class AppUpdate(context: Context, private val link: AgentLink) {

    private val context: Context = context.applicationContext

    private val worker = Executors.newSingleThreadExecutor()

    /** Starts the update unless one is running. Returns at once; the outcome arrives through [onState]. */
    fun start() {
        synchronized(lock) {
            // an installer dialog left without an answer may never report back: a later tap starts over
            val now = System.currentTimeMillis()
            if (startedAt != 0L && now - startedAt < STALE_MS) return
            startedAt = now
        }
        try {
            worker.execute {
                val state = try { run() } catch (_: Exception) { "failed" }
                // "installing": the installer owns it now and reports through [Receiver]
                if (state != "installing") finish(state)
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) { finish("idle") }
    }

    fun close() { worker.shutdownNow() }

    private fun run(): String {
        // Android 8+: installing needs the user's per-app "Install unknown apps" switch. Opening it here (and not in the
        // middle of the install) lets the user come back to the panel and tap the update again.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !context.packageManager.canRequestPackageInstalls()) {
            val settings = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            return try { context.startActivity(settings); "permission" } catch (_: Exception) { "failed" }
        }
        onState?.invoke("downloading")
        val file = File(context.cacheDir, APK_NAME)
        // the session holds its own copy once written: the file goes, whatever happens
        try {
            val reply = link.request("GET", "/api/app/apk", DOWNLOAD_TIMEOUT_MS)
            reply.body.use { body ->
                if (reply.code == 404) return "none"
                if (reply.code != 200) return "failed"
                var total = 0L
                file.outputStream().use { out ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val n = body.read(buffer)
                        if (n < 0) break
                        total += n
                        if (total > MAX_APK_BYTES) return "failed"
                        out.write(buffer, 0, n)
                    }
                }
            }
            if (!isNewerSelf(file)) return "failed"
            install(file)
            return "installing"
        } finally {
            file.delete()
        }
    }

    /** The file is this app (same package name) and a newer version than the one running. */
    private fun isNewerSelf(file: File): Boolean {
        val pm = context.packageManager
        @Suppress("DEPRECATION")
        val archive = pm.getPackageArchiveInfo(file.path, 0) ?: return false
        val installed = pm.getPackageInfo(context.packageName, 0)
        return archive.packageName == context.packageName && versionCode(archive) > versionCode(installed)
    }

    private fun install(file: File) {
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
            .apply { setAppPackageName(context.packageName) }
        val id = installer.createSession(params)
        installer.openSession(id).use { session ->
            try {
                file.inputStream().use { input ->
                    session.openWrite(APK_NAME, 0, file.length()).use { out ->
                        input.copyTo(out)
                        session.fsync(out)
                    }
                }
                // mutable from Android 12: the installer adds its status and the confirmation intent to it
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0)
                val status = PendingIntent.getBroadcast(context, id, Intent(context, Receiver::class.java).setAction(ACTION_STATUS), flags)
                session.commit(status.intentSender)
            } catch (e: Exception) {
                session.abandon()
                throw e
            }
        }
    }

    /** The installer's answer for a committed session (declared in the manifest, not exported). */
    class Receiver : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != ACTION_STATUS) return
            when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
                PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                    @Suppress("DEPRECATION")
                    val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                    if (confirm == null) { finish("failed"); return }
                    try { context.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Exception) { finish("failed") }
                }
                // on success Android replaces the app and ends this process; nothing to show
                PackageInstaller.STATUS_SUCCESS -> finish("idle")
                PackageInstaller.STATUS_FAILURE_ABORTED -> finish("idle") // the user said no in the installer's dialog
                else -> finish("failed")
            }
        }
    }

    companion object {
        private const val APK_NAME = "PhoneBox-update.apk"
        private const val ACTION_STATUS = "net.oxog.phonebox.deskpanel.APP_UPDATE_STATUS"
        private const val DOWNLOAD_TIMEOUT_MS = 120_000
        /** The release APK is about 3 MB; a body far larger than any release is no APK of ours. */
        private const val MAX_APK_BYTES = 100L * 1024 * 1024

        /** How long a started update keeps a second tap from starting another one. */
        private const val STALE_MS = 120_000L

        /** Set by the panel's activity; called on any thread. */
        @Volatile var onState: ((String) -> Unit)? = null

        // per process: the installer's answer can arrive after the activity that started it is gone
        private val lock = Any()
        private var startedAt = 0L

        private fun finish(state: String) {
            synchronized(lock) { startedAt = 0L }
            onState?.invoke(state)
        }

        @Suppress("DEPRECATION")
        private fun versionCode(info: PackageInfo): Long =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode else info.versionCode.toLong()
    }
}
