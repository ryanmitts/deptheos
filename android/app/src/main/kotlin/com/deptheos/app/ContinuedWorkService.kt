package com.deptheos.app

import android.app.InvalidForegroundServiceTypeException
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.deptheos.app.model.ContinuedWork
import com.deptheos.app.model.LongWork
import com.deptheos.app.model.stateLog

/**
 * Keeps the process alive while a stack, a batch or an export runs, its
 * ongoing notification showing the work's progress and Cancel. It holds
 * no work: `ContinuedWork` starts and ends it and tells the model.
 *
 * Its type is media processing on Android 15 and later, which the system
 * allows 6 hours in 24 and then ends (`onTimeout`); data sync (local
 * file processing) on Android 14, which has no media processing type; and
 * none on Android 13, which asks for none (ADR-173).
 */
class ContinuedWorkService : Service() {
    private val continued: ContinuedWork get() = (application as DeptheosApp).continued

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            continued.cancel()
            // A notification left from a run already over started it for nothing.
            if (continued.state !is ContinuedWork.State.Held) stopSelf()
            return START_NOT_STICKY
        }
        try {
            startForeground(type())
        } catch (e: IllegalStateException) {
            // Refused: started too late from the background, or the type's time used up.
            continued.refused(e)
            end()
            return START_NOT_STICKY
        } catch (e: SecurityException) {
            continued.refused(e)
            end()
            return START_NOT_STICKY
        }
        if (!continued.started(this)) end()
        return START_NOT_STICKY
    }

    /**
     * In the foreground as `type`; a system that strips media processing
     * (it reaches the system as none) is asked for data sync instead.
     */
    private fun startForeground(type: Int) {
        try {
            ServiceCompat.startForeground(this, NOTIFICATION, continued.notification(), type)
        } catch (e: IllegalStateException) {
            val stripped = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                e is InvalidForegroundServiceTypeException
            if (!stripped || type != ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING) throw e
            stateLog.info { "continued work: media processing refused, data sync instead" }
            startForeground(ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        }
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        continued.timedOut(this)
    }

    override fun onDestroy() {
        continued.gone(this)
        super.onDestroy()
    }

    /** Out of the foreground, the notification gone, and stopped. */
    fun end() {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    companion object {
        const val NOTIFICATION = 1
        private const val ACTION_CANCEL = "com.deptheos.app.action.CANCEL_WORK"

        private fun type(): Int = when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM -> ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            else -> 0
        }

        /** `work`'s title, progress line and bar, opening the app when tapped, with Cancel while it can stop. */
        fun notification(context: Context, work: LongWork): Notification {
            val open = context.packageManager.getLaunchIntentForPackage(context.packageName)
            val builder = NotificationCompat.Builder(context, ContinuedWork.CHANNEL)
                .setSmallIcon(R.drawable.ic_layers)
                .setContentTitle(work.title)
                .setContentText(work.line)
                .setProgress(100, work.percent ?: 0, work.percent == null)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setSilent(true)
                .setCategory(NotificationCompat.CATEGORY_PROGRESS)
                .setContentIntent(open?.let { PendingIntent.getActivity(context, 0, it, PendingIntent.FLAG_IMMUTABLE) })
            if (work.cancelable) {
                val cancel = Intent(context, ContinuedWorkService::class.java).setAction(ACTION_CANCEL)
                builder.addAction(
                    0,
                    context.getString(R.string.cancel),
                    PendingIntent.getService(context, 0, cancel, PendingIntent.FLAG_IMMUTABLE),
                )
            }
            return builder.build()
        }
    }
}
