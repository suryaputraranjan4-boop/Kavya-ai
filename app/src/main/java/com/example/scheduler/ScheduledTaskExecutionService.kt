package com.example.scheduler

import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.R
import com.example.agent.UnifiedAgentOrchestrator
import com.example.data.AppDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicInteger

/**
 * Dedicated foreground execution service for long-running scheduled agent/workflow tasks.
 * Keeps AlarmReceiver.goAsync() fast (<100ms) to eliminate BroadcastReceiver ANRs while
 * giving UnifiedAgentOrchestrator a proper lifecycle and quiet notification channel.
 */
class ScheduledTaskExecutionService : Service() {

    companion object {
        private const val TAG = "ScheduledTaskExecSvc"
        const val ACTION_EXECUTE_SCHEDULE = "com.example.action.EXECUTE_SCHEDULED_AGENT_TASK"
        const val EXTRA_SCHEDULE_ID = SchedulerEngine.EXTRA_SCHEDULE_ID
        const val AGENT_CHANNEL_ID = "kavya_agent_schedules_channel"
        const val AGENT_CHANNEL_NAME = "Kavya Scheduled Agent Tasks"
        private const val FOREGROUND_NOTIFICATION_ID = 54001

        // Process-level fallback scope when Android 12+ blocks starting a foreground service from background.
        private val fallbackScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        fun ensureAgentNotificationChannel(context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
                if (nm.getNotificationChannel(AGENT_CHANNEL_ID) == null) {
                    val channel = NotificationChannel(
                        AGENT_CHANNEL_ID,
                        AGENT_CHANNEL_NAME,
                        NotificationManager.IMPORTANCE_DEFAULT
                    ).apply {
                        description = "Status and summaries for background scheduled agent tasks and monitors"
                        setSound(null, null)
                        enableVibration(false)
                    }
                    nm.createNotificationChannel(channel)
                }
            }
        }

        fun enqueue(context: Context, scheduleId: String) {
            val appContext = context.applicationContext
            val intent = Intent(appContext, ScheduledTaskExecutionService::class.java).apply {
                action = ACTION_EXECUTE_SCHEDULE
                putExtra(EXTRA_SCHEDULE_ID, scheduleId)
            }
            try {
                ContextCompat.startForegroundService(appContext, intent)
            } catch (e: Exception) {
                val isFgsBlocked = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    e is ForegroundServiceStartNotAllowedException
                Log.w(
                    TAG,
                    if (isFgsBlocked) {
                        "Background FGS start restricted for schedule $scheduleId; offloading to background executor."
                    } else {
                        "Could not start ScheduledTaskExecutionService for $scheduleId (${e.javaClass.simpleName}); offloading to background executor."
                    }
                )
                fallbackScope.launch {
                    executeScheduledTaskById(appContext, scheduleId)
                }
            }
        }

        internal suspend fun executeScheduledTaskById(context: Context, scheduleId: String) {
            val db = AppDatabase.getDatabase(context)
            val schedule = db.taskDao().getScheduledTaskById(scheduleId) ?: return
            val title = schedule.title.ifBlank { "Scheduled Agent Task" }
            val notifId = AlarmReceiver.NOTIFICATION_ID_BASE + (scheduleId.hashCode() and 0x7FFF) + 10
            ensureAgentNotificationChannel(context)

            val openAppIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val openPendingIntent = PendingIntent.getActivity(
                context,
                notifId,
                openAppIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            try {
                val run = UnifiedAgentOrchestrator.getInstance(context).executeScheduledTask(schedule)
                val summaryNotification = NotificationCompat.Builder(context, AGENT_CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_launcher_foreground)
                    .setContentTitle("Kavya Agent Task: $title")
                    .setContentText(run.finalSummary.replace(Regex("\\s+"), " ").take(160))
                    .setStyle(NotificationCompat.BigTextStyle().bigText(run.finalSummary.take(500)))
                    .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                    .setContentIntent(openPendingIntent)
                    .setAutoCancel(true)
                    .build()
                val notificationManager =
                    context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                notificationManager?.notify(notifId, summaryNotification)
            } catch (e: Exception) {
                Log.e(TAG, "Scheduled agent execution failed for ${schedule.id}: ${e.message}", e)
            }
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeTasks = AtomicInteger(0)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val scheduleId = intent?.getStringExtra(EXTRA_SCHEDULE_ID).orEmpty()
        if (scheduleId.isBlank()) {
            stopSelf(startId)
            return START_NOT_STICKY
        }

        if (!promoteToForeground()) {
            val appCtx = applicationContext
            fallbackScope.launch {
                executeScheduledTaskById(appCtx, scheduleId)
            }
            stopSelf(startId)
            return START_NOT_STICKY
        }

        activeTasks.incrementAndGet()
        val appCtx = applicationContext
        serviceScope.launch {
            try {
                executeScheduledTaskById(appCtx, scheduleId)
            } finally {
                if (activeTasks.decrementAndGet() <= 0) {
                    stopSelf()
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun promoteToForeground(): Boolean {
        ensureAgentNotificationChannel(this)
        val notification: Notification = NotificationCompat.Builder(this, AGENT_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("Running scheduled Kavya task")
            .setContentText("Processing automated workflow in the background")
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .build()
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    FOREGROUND_NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else {
                startForeground(FOREGROUND_NOTIFICATION_ID, notification)
            }
            true
        } catch (e: SecurityException) {
            Log.e(TAG, "Missing permission to start ScheduledTaskExecutionService foreground notification", e)
            false
        } catch (e: IllegalStateException) {
            Log.e(TAG, "Cannot promote ScheduledTaskExecutionService to foreground: ${e.message}", e)
            false
        }
    }

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }
}
