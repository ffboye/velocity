package com.example.myapplication.updates

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInstaller
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Hands a verified APK to Android through a PackageInstaller session, the supported replacement for
 * the deprecated ACTION_INSTALL_PACKAGE intent. Every terminal outcome reports through [onResult]
 * exactly once, so the journey/installer gate is always released.
 */
class SessionInstaller(
    context: Context,
    private val onResult: (success: Boolean, cancelled: Boolean) -> Unit,
) {
    private val app = context.applicationContext
    private val installer = app.packageManager.packageInstaller
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var sessionId: Int? = null
    private val action = "${app.packageName}.UPDATE_STATUS"

    private val receiver =
        object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val id = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)
                if (id != sessionId) return
                when (
                    intent.getIntExtra(
                        PackageInstaller.EXTRA_STATUS,
                        PackageInstaller.STATUS_FAILURE,
                    )
                ) {
                    PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                        val confirm =
                            IntentCompat.getParcelableExtra(
                                intent,
                                Intent.EXTRA_INTENT,
                                Intent::class.java,
                            )
                        try {
                            app.startActivity(
                                requireNotNull(confirm).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            )
                        } catch (_: RuntimeException) {
                            finish(id, success = false, cancelled = false)
                        }
                    }
                    PackageInstaller.STATUS_SUCCESS -> finish(id, success = true, cancelled = false)
                    PackageInstaller.STATUS_FAILURE_ABORTED ->
                        finish(id, success = false, cancelled = true)
                    else -> finish(id, success = false, cancelled = false)
                }
            }
        }

    init {
        ContextCompat.registerReceiver(
            app,
            receiver,
            IntentFilter(action),
            // The status PendingIntent is ours, so the broadcast is not from another app.
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }

    /** Starts installation. Called on the main thread while the installer gate is held. */
    fun install(file: File) {
        scope.launch {
            var id: Int? = null
            try {
                id =
                    withContext(Dispatchers.IO) {
                        val params =
                            PackageInstaller.SessionParams(
                                    PackageInstaller.SessionParams.MODE_FULL_INSTALL
                                )
                                .apply {
                                    setAppPackageName(app.packageName)
                                    setSize(file.length())
                                    // Android 12+ lets an app update itself without the extra
                                    // confirmation screen; Android falls back to asking when
                                    // its conditions are not met.
                                    if (Build.VERSION.SDK_INT >= 31)
                                        setRequireUserAction(
                                            PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED
                                        )
                                }
                        val created = installer.createSession(params)
                        installer.openSession(created).use { session ->
                            file.inputStream().use { input ->
                                session.openWrite("velocity.apk", 0, file.length()).use { output ->
                                    input.copyTo(output)
                                    session.fsync(output)
                                }
                            }
                        }
                        created
                    }
                sessionId = id
                val status =
                    PendingIntent.getBroadcast(
                        app,
                        id,
                        Intent(action).setPackage(app.packageName),
                        PendingIntent.FLAG_UPDATE_CURRENT or
                            (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0),
                    )
                installer.openSession(id).use { it.commit(status.intentSender) }
            } catch (_: Exception) {
                id?.let { abandon(it) }
                sessionId = null
                onResult(false, false)
            }
        }
    }

    /**
     * Releases the gate if Android dropped the session without reporting a status, for example when
     * the installer was dismissed in a way that sent no callback.
     */
    fun checkAbandoned() {
        val id = sessionId ?: return
        if (installer.getSessionInfo(id) == null) finish(id, success = false, cancelled = true)
    }

    private fun finish(id: Int, success: Boolean, cancelled: Boolean) {
        if (sessionId != id) return
        sessionId = null
        if (!success) abandon(id)
        onResult(success, cancelled)
    }

    private fun abandon(id: Int) {
        try {
            installer.abandonSession(id)
        } catch (_: RuntimeException) {
            /* Already finished or removed. */
        }
    }
}
