package dev.celldroid.kit.service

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
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import dev.celldroid.kit.CellDroidKitApp
import dev.celldroid.kit.R
import dev.celldroid.kit.model.PkgTaskUi
import dev.celldroid.kit.model.formatByteSize
import dev.celldroid.core.service.TaskStage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * Serviço em primeiro plano (`dataSync`) que mantém as tarefas do PKG Studio vivas com a tela
 * apagada: notificação persistente com progresso, item atual, velocidade e botão Cancelar,
 * além de um `PARTIAL_WAKE_LOCK` com tempo limite enquanto houver tarefa ativa.
 */
class PkgTaskService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var observeJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var inForeground = false
    private var lastStartId = 0

    private val coordinator: PkgTaskCoordinator?
        get() = (application as? CellDroidKitApp)?.container?.taskCoordinator

    private val notifManager by lazy {
        getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    }

    private val cancelPendingIntent by lazy {
        PendingIntent.getService(
            this,
            REQUEST_CANCEL,
            Intent(this, PkgTaskService::class.java).setAction(ACTION_CANCEL_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    private val contentPendingIntent by lazy {
        packageManager.getLaunchIntentForPackage(packageName)?.let { launch ->
            PendingIntent.getActivity(
                this,
                REQUEST_OPEN,
                launch.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        when (intent?.action) {
            ACTION_CANCEL_TASK -> {
                coordinator?.cancelActiveTask()
                if (!inForeground) {
                    stopSelfResult(lastStartId)
                    return START_NOT_STICKY
                }
            }
            else -> {
                // Requisito do sistema: entrar em primeiro plano logo após startForegroundService.
                promoteToForeground(buildNotification(coordinator?.activeTask?.value, null))
                if (inForeground) startObserving()
            }
        }
        return START_NOT_STICKY
    }

    private fun promoteToForeground(notification: Notification) {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0
        runCatching { ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, type) }
            .onSuccess {
                inForeground = true
                isRunning.set(true)
            }
            .onFailure { stopIdle() }
    }

    private fun startObserving() {
        if (observeJob?.isActive == true) return
        val coord = coordinator ?: run {
            stopIdle()
            return
        }
        observeJob = serviceScope.launch {
            var lastNotifyElapsedMs = 0L
            var lastNotifiedTaskId: String? = null
            var lastNotifiedStage: TaskStage? = null
            try {
                combine(coord.activeTask, coord.activeMetrics, coord.queuedCount) { task, metrics, queued ->
                    Triple(task, metrics, queued)
                }.collectLatest { (task, metrics, queued) ->
                    if (task != null) {
                        acquireWakeLock()
                        val now = SystemClock.elapsedRealtime()
                        if (task.id != lastNotifiedTaskId ||
                            task.stage != lastNotifiedStage ||
                            (now - lastNotifyElapsedMs) >= NOTIFICATION_THROTTLE_MS
                        ) {
                            lastNotifyElapsedMs = now
                            lastNotifiedTaskId = task.id
                            lastNotifiedStage = task.stage
                            notifManager.notify(NOTIFICATION_ID, buildNotification(task, metrics))
                        }
                    } else {
                        lastNotifiedTaskId = null
                        lastNotifiedStage = null
                        releaseWakeLock()
                        // Pequena carência para emendar tarefas enfileiradas em sequência.
                        if (queued > 0) return@collectLatest
                        delay(IDLE_GRACE_MS)
                        if (coord.activeTask.value == null && coord.queuedCount.value == 0) {
                            stopIdle()
                        }
                    }
                }
            } finally {
                releaseWakeLock()
            }
        }
    }

    private fun stopIdle() {
        if (!stopSelfResult(lastStartId)) return
        isRunning.set(false)
        releaseWakeLock()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        inForeground = false
        observeJob?.cancel()
    }

    private fun acquireWakeLock() {
        val current = wakeLock
        if (current?.isHeld == true) return
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG).apply {
            setReferenceCounted(false)
            acquire(WAKE_LOCK_TIMEOUT_MS)
        }
    }

    private fun releaseWakeLock() {
        wakeLock?.let { lock -> runCatching { if (lock.isHeld) lock.release() } }
        wakeLock = null
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        // Android 15+: limite de tempo do tipo dataSync atingido.
        coordinator?.cancelActiveTask()
        stopIdle()
    }

    override fun onDestroy() {
        isRunning.set(false)
        releaseWakeLock()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun buildNotification(task: PkgTaskUi?, metrics: ActiveTaskMetrics?): Notification {
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_celldroidkit)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(contentPendingIntent)

        if (task == null) {
            return builder
                .setContentTitle("CellDroidKit")
                .setContentText("Preparando tarefa…")
                .setProgress(0, 0, true)
                .build()
        }
        val itemProgress = metrics?.takeIf { task.totalBytes <= 0 && it.totalItems > 0 }
        val percent = if (itemProgress != null) {
            (100L * itemProgress.itemsProcessed / itemProgress.totalItems).toInt().coerceIn(0, 100)
        } else (task.progressFraction * 100).toInt()
        val speed = String.format(Locale.ROOT, "%.1f MB/s", task.speedMbPerSec)
        val item = metrics?.currentItem?.takeIf { it.isNotBlank() }
        val eta = metrics?.etaSeconds?.let { formatEta(it) }
        val compactSummary = when {
            itemProgress != null -> "$percent% · ${itemProgress.itemsProcessed}/${itemProgress.totalItems}"
            task.totalBytes <= 0 -> listOfNotNull(stageLabel(task.stage), item).joinToString(" · ")
            else -> listOfNotNull("$percent%", speed, eta).joinToString(" · ")
        }

        return builder
            .setContentTitle(task.title)
            .setContentText(compactSummary)
            .setProgress(100, percent, task.totalBytes <= 0 && itemProgress == null)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Cancelar", cancelPendingIntent)
            .build()
    }

    companion object {
        const val CHANNEL_ID = "pkg_studio_tasks"
        const val ACTION_START = "dev.celldroid.kit.action.START_TASK_SERVICE"
        const val ACTION_CANCEL_TASK = "dev.celldroid.kit.action.CANCEL_TASK"
        const val NOTIFICATION_ID = 0x504B
        private const val REQUEST_CANCEL = 1
        private const val REQUEST_OPEN = 2
        private const val WAKE_LOCK_TAG = "CellDroidKit:TaskWakeLock"
        private const val WAKE_LOCK_TIMEOUT_MS = 2L * 60L * 60L * 1000L
        private const val IDLE_GRACE_MS = 1_500L
        private const val NOTIFICATION_THROTTLE_MS = 350L

        fun ensureChannel(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            if (nm.getNotificationChannel(CHANNEL_ID) != null) return
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Tarefas do CellDroidKit", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Progresso de empacotamento, extração, verificação e divisão de pacotes"
                    setShowBadge(false)
                },
            )
        }

        val isRunning = AtomicBoolean(false)

        /** Inicia ou atualiza o serviço. Uma falha permite nova tentativa no próximo progresso. */
        fun ensureStarted(context: Context): Boolean = runCatching {
            ContextCompat.startForegroundService(context, Intent(context, PkgTaskService::class.java).setAction(ACTION_START))
        }.isSuccess

        fun stageLabel(stage: TaskStage): String = when (stage) {
            TaskStage.PREPARING -> "Preparando"
            TaskStage.INSPECTING -> "Inspecionando"
            TaskStage.VERIFYING -> "Verificando integridade"
            TaskStage.UNPACKING -> "Extraindo"
            TaskStage.PACKING -> "Empacotando"
            TaskStage.SIGNING -> "Assinando"
            TaskStage.SPLITTING -> "Dividindo para FAT32"
            TaskStage.JOINING -> "Juntando partes"
            TaskStage.FINALIZING -> "Finalizando"
        }

        fun formatEta(seconds: Long): String {
            val s = seconds.coerceAtLeast(0L)
            val h = s / 3600
            val m = (s % 3600) / 60
            val sec = s % 60
            return if (h > 0) String.format(Locale.ROOT, "%dh%02dm", h, m) else String.format(Locale.ROOT, "%d:%02d", m, sec)
        }
    }
}
