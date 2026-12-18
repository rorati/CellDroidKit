package dev.celldroid.kit.service

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import dev.celldroid.kit.R
import dev.celldroid.kit.ui.i18n.CellDroidLocale
import java.util.concurrent.atomic.AtomicInteger

enum class SystemNotificationCategory {
    GENERAL,
    UPDATE,
    CONSOLE,
}

/** Notificações normais expansíveis e canais dedicados do CellDroidKit. */
class CompactNotificationManager(
    private val context: Context,
) {
    private val nextNotificationId = AtomicInteger(BASE_NOTIFICATION_ID)

    private val notificationManager: NotificationManager?
        get() = runCatching {
            context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        }.getOrNull()

    fun ensureChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = notificationManager ?: return
        val localized = CellDroidLocale.wrapContext(context)

        createOrUpdateChannel(
            nm = nm,
            id = CHANNEL_ALERTS,
            name = localized.getString(R.string.channel_alerts_name),
            description = localized.getString(R.string.channel_alerts_desc),
            importance = NotificationManager.IMPORTANCE_DEFAULT,
        )
        createOrUpdateChannel(
            nm = nm,
            id = CHANNEL_ALERTS_SILENT,
            name = localized.getString(R.string.channel_alerts_silent_name),
            description = localized.getString(R.string.channel_alerts_desc),
            importance = NotificationManager.IMPORTANCE_LOW,
        )
        createOrUpdateChannel(
            nm = nm,
            id = CHANNEL_UPDATES,
            name = localized.getString(R.string.channel_updates_name),
            description = localized.getString(R.string.channel_updates_desc),
            importance = NotificationManager.IMPORTANCE_DEFAULT,
        )
        createOrUpdateChannel(
            nm = nm,
            id = CHANNEL_CONSOLE,
            name = localized.getString(R.string.channel_console_name),
            description = localized.getString(R.string.channel_console_desc),
            importance = NotificationManager.IMPORTANCE_DEFAULT,
        )
    }

    private fun createOrUpdateChannel(
        nm: NotificationManager,
        id: String,
        name: String,
        description: String,
        importance: Int,
    ) {
        val existing = nm.getNotificationChannel(id)
        val effectiveImportance = existing?.importance ?: importance
        nm.createNotificationChannel(
            NotificationChannel(id, name, effectiveImportance).apply {
                this.description = description
                setShowBadge(effectiveImportance >= NotificationManager.IMPORTANCE_DEFAULT)
            },
        )
    }

    fun notifySystem(
        title: String,
        body: String,
        category: SystemNotificationCategory = SystemNotificationCategory.GENERAL,
        silent: Boolean,
        enabled: Boolean,
    ) {
        if (!enabled) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) return
        }
        runCatching {
            ensureChannels()
            val nm = notificationManager ?: return
            val channelId = if (silent) {
                CHANNEL_ALERTS_SILENT
            } else {
                when (category) {
                    SystemNotificationCategory.GENERAL -> CHANNEL_ALERTS
                    SystemNotificationCategory.UPDATE -> CHANNEL_UPDATES
                    SystemNotificationCategory.CONSOLE -> CHANNEL_CONSOLE
                }
            }
            val launchIntent = context.packageManager.getLaunchIntentForPackage(context.packageName)?.apply {
                addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            val pendingIntent = launchIntent?.let {
                PendingIntent.getActivity(
                    context,
                    REQUEST_LAUNCH,
                    it,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                )
            }
            val notification = NotificationCompat.Builder(context, channelId)
                .setSmallIcon(R.drawable.ic_stat_celldroidkit)
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .setAutoCancel(true)
                .setOngoing(false)
                .setSilent(silent)
                .setPriority(if (silent) NotificationCompat.PRIORITY_LOW else NotificationCompat.PRIORITY_DEFAULT)
                .setContentIntent(pendingIntent)
                .build()
            val notificationId = if (category == SystemNotificationCategory.CONSOLE) {
                CONSOLE_NOTIFICATION_ID
            } else {
                nextNotificationId.getAndIncrement()
            }
            nm.notify(notificationId, notification)
        }
    }

    fun notifyCompact(
        title: String,
        body: String,
        silent: Boolean,
        enabled: Boolean,
    ) {
        notifySystem(
            title = title,
            body = body,
            category = SystemNotificationCategory.GENERAL,
            silent = silent,
            enabled = enabled,
        )
    }

    companion object {
        const val CHANNEL_ALERTS = "celldroid_alerts"
        const val CHANNEL_ALERTS_SILENT = "celldroid_alerts_silent"
        const val CHANNEL_UPDATES = "celldroid_updates"
        const val CHANNEL_CONSOLE = "celldroid_console"
        private const val REQUEST_LAUNCH = 42
        private const val CONSOLE_NOTIFICATION_ID = 0x51FF
        private const val BASE_NOTIFICATION_ID = 0x5200
    }
}
