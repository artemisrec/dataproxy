package com.dataproxy.network

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.os.Binder
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.util.Log
import kotlinx.coroutines.delay
import rikka.shizuku.Shizuku

/**
 * Keeps asking for Shizuku while we have no connection to it.
 *
 * Shizuku's server hands its binder to apps when it starts, but a DataProxy
 * that is already running in the background does not get it (seen on Android
 * 17): IP change then stayed unavailable until the app was opened again. So we
 * ask the Shizuku app ourselves, the way its `rish` shell does.
 */
class ShizukuReconnect(
    private val connected: () -> Boolean,
    private val request: () -> Unit,
    /** Called on every round that finds Shizuku there. */
    private val onConnected: () -> Unit = {},
    private val intervalMs: Long = INTERVAL_MS,
) {
    /** Runs until cancelled. A connection that dies is asked for again. */
    suspend fun run() {
        while (true) {
            if (connected()) onConnected() else request()
            delay(intervalMs)
        }
    }

    companion object {
        const val INTERVAL_MS = 30_000L
    }
}

/**
 * The transaction the Shizuku app answers with. Only the Shizuku app may
 * answer: any app could otherwise hand us a binder that we would then send
 * shell commands to. [read] is not even called for anyone else. A null binder
 * means Shizuku's server is not up.
 */
internal fun <T : Any> handleBinderReply(
    code: Int,
    callingUid: Int,
    shizukuUid: Int?,
    read: () -> T?,
    deliver: (T) -> Unit,
): Boolean {
    if (code != REPLY_CODE || shizukuUid == null || callingUid != shizukuUid) return false
    read()?.let(deliver)
    return true
}

internal const val REPLY_CODE = 1

/**
 * One `REQUEST_BINDER` broadcast to the Shizuku app, with our own binder for
 * it to answer on.
 */
object ShizukuBinderRequest {

    private const val TAG = "ShizukuReconnect"
    private const val ACTION = "rikka.shizuku.intent.action.REQUEST_BINDER"

    private var receiver: IBinder? = null

    /** Does nothing when Shizuku is connected already or is not installed. */
    @Synchronized
    fun send(context: Context) {
        if (ShizukuShell.running()) return
        val app = context.applicationContext
        if (ShizukuShell.appUid(app) == null) return
        val data = Bundle()
        data.putBinder("binder", receiver ?: replyReceiver(app).also { receiver = it })
        runCatching {
            app.sendBroadcast(
                Intent(ACTION)
                    .setPackage(ShizukuShell.PACKAGE)
                    .addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
                    .putExtra("data", data),
            )
        }.onFailure { Log.w(TAG, "could not ask the Shizuku app: $it") }
    }

    private fun replyReceiver(app: Context): IBinder = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean =
            handleBinderReply(
                code = code,
                callingUid = getCallingUid(),
                shizukuUid = ShizukuShell.appUid(app),
                read = { data.readStrongBinder() },
                deliver = { attach(app, it) },
            ) || super.onTransact(code, data, reply, flags)
    }

    // Library-restricted, but it is what ShizukuProvider itself calls when the
    // server pushes its binder. On the main thread, as Shizuku's own loader does.
    @SuppressLint("RestrictedApi")
    private fun attach(app: Context, binder: IBinder) {
        Handler(Looper.getMainLooper()).post {
            if (!ShizukuShell.running()) {
                Log.i(TAG, "got Shizuku's binder from the Shizuku app")
                runCatching { Shizuku.onBinderReceived(binder, app.packageName) }
                    .onFailure { Log.w(TAG, "Shizuku's binder was not usable: $it") }
            }
        }
    }
}
