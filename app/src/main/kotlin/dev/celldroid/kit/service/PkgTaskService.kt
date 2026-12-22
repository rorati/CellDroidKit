package dev.celldroid.kit.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import dev.celldroid.kit.CellDroidKitApp
import dev.celldroid.kit.MainActivity
import dev.celldroid.kit.R
import dev.celldroid.kit.model.PkgTaskState
import dev.celldroid.kit.model.PkgTaskUi
import dev.celldroid.kit.model.formatByteSize
import dev.celldroid.kit.ui.i18n.CellDroidLocale
import dev.celldroid.core.service.TaskStage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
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
        buildOpenTasksPendingIntent(this)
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
                val coord = coordinator
                coord?.cancelActiveTask()
                if (!inForeground || coord == null || (coord.activeTask.value == null && coord.queuedCount.value == 0)) {
                    stopIdle()
                    return START_NOT_STICKY
                }
            }
            else -> {
                // Requisito do sistema: entrar em primeiro plano logo após startForegroundService.
                val coord = coordinator
                promoteToForeground(buildNotification(coord?.activeTask?.value, null))
                if (coord == null || (coord.activeTask.value == null && coord.queuedCount.value == 0)) {
                    stopIdle()
                    return START_NOT_STICKY
                }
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
                        if (queued > 0) return@collectLatest
                        stopIdle()
                    }
                }
            } finally {
                releaseWakeLock()
            }
        }
    }

    private fun stopIdle() {
        isRunning.set(false)
        releaseWakeLock()
        runCatching { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
        runCatching { notifManager.cancel(NOTIFICATION_ID) }
        inForeground = false
        observeJob?.cancel()
        observeJob = null
        if (lastStartId != 0) {
            stopSelfResult(lastStartId)
        } else {
            stopSelf()
        }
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
        isRunning.set(false)
        releaseWakeLock()
        runCatching { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
        runCatching { notifManager.cancel(NOTIFICATION_ID) }
        inForeground = false
        observeJob?.cancel()
        observeJob = null
        stopSelf()
    }

    override fun onDestroy() {
        isRunning.set(false)
        releaseWakeLock()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun buildNotification(task: PkgTaskUi?, metrics: ActiveTaskMetrics?): Notification {
        val localized = CellDroidLocale.wrapContext(this)
        val publicNotification = CompactNotificationManager.buildPublicLockscreenNotification(
            context = this,
            channelId = CHANNEL_ID,
            silent = true,
        )
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_celldroidkit)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicNotification)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(contentPendingIntent)

        if (task == null) {
            return builder
                .setContentTitle(localized.getString(R.string.app_name))
                .setContentText(localized.getString(R.string.notif_task_preparing))
                .setProgress(0, 0, true)
                .build()
        }
        val itemProgress = metrics?.takeIf { task.totalBytes <= 0 && it.totalItems > 0 }
        val indeterminate = task.totalBytes <= 0 && itemProgress == null
        val percent = when {
            itemProgress != null -> (100L * itemProgress.itemsProcessed / itemProgress.totalItems).toInt().coerceIn(0, 100)
            task.totalBytes > 0L -> (task.progressFraction * 100f).toInt().coerceIn(0, 100)
            else -> 0
        }
        val fileName = sanitizeLeafItemName(task.detail).takeIf { it.isNotBlank() }
        val currentItemName = metrics?.currentItem?.let(::sanitizeLeafItemName)?.takeIf { it.isNotBlank() }
        val speed = if (task.speedMbPerSec > 0.05f) {
            String.format(Locale.ROOT, "%.1f MB/s", task.speedMbPerSec)
        } else {
            null
        }
        val stageText = stageLabel(localized, task.stage)
        val eta = metrics?.etaSeconds?.let { formatEta(it) }
        val itemCount = metrics?.takeIf { it.totalItems > 0 }?.let { "${it.itemsProcessed}/${it.totalItems}" }
        val compactSummary = when {
            itemProgress != null -> listOfNotNull(fileName, "$percent%", itemCount).joinToString(" · ")
            indeterminate -> listOfNotNull(fileName, stageText, currentItemName).joinToString(" · ")
            else -> listOfNotNull(fileName, "$percent%", speed, eta).joinToString(" · ")
        }
        val expandedLines = buildList {
            fileName?.let { add(it) }
            val progressLine = listOfNotNull(
                stageText + (itemCount?.let { c -> " $c" } ?: ""),
                if (!indeterminate) "$percent%" else null,
                speed,
                eta,
            ).joinToString(" · ")
            if (progressLine.isNotBlank()) add(progressLine)
        }.joinToString("\n")

        return builder
            .setContentTitle(sanitizeTaskNotificationText(task.title).ifBlank { localized.getString(R.string.app_name) })
            .setContentText(compactSummary.ifBlank { stageText })
            .setSubText(if (!indeterminate) "$percent%" else null)
            .setStyle(NotificationCompat.BigTextStyle().bigText(expandedLines.ifBlank { compactSummary }))
            .setProgress(if (indeterminate) 0 else 100, if (indeterminate) 0 else percent, indeterminate)
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                localized.getString(R.string.action_cancel),
                cancelPendingIntent,
            )
            .build()
    }

    companion object {
        const val CHANNEL_ID = "pkg_studio_tasks"
        const val ACTION_START = "dev.celldroid.kit.action.START_TASK_SERVICE"
        const val ACTION_CANCEL_TASK = "dev.celldroid.kit.action.CANCEL_TASK"
        const val EXTRA_OPEN_TASKS_PANEL = "dev.celldroid.kit.extra.OPEN_TASKS_PANEL"
        const val NOTIFICATION_ID = 0x504B
        const val COMPLETION_NOTIFICATION_ID = 0x504C
        private const val REQUEST_CANCEL = 1
        private const val REQUEST_OPEN = 2
        private const val WAKE_LOCK_TAG = "CellDroidKit:TaskWakeLock"
        private const val WAKE_LOCK_TIMEOUT_MS = 2L * 60L * 60L * 1000L
        private const val NOTIFICATION_THROTTLE_MS = 350L

        fun buildOpenTasksPendingIntent(context: Context): PendingIntent {
            val intent = Intent(context, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                putExtra(EXTRA_OPEN_TASKS_PANEL, true)
            }
            return PendingIntent.getActivity(
                context,
                REQUEST_OPEN,
                intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
        }

        fun notifyTaskFinished(
            context: Context,
            task: PkgTaskUi,
            silent: Boolean,
            enabled: Boolean,
            suppressSystemNotification: Boolean = false,
        ) {
            if (task.state == PkgTaskState.RUNNING) return
            val nm = runCatching {
                context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            }.getOrNull()
            // Sempre remove a notificação de progresso antes de qualquer resultado final.
            runCatching { nm?.cancel(NOTIFICATION_ID) }

            // Cancelamento voluntário pelo usuário não gera nova notificação de conclusão/cancelamento.
            if (task.state == PkgTaskState.CANCELLED) return
            if (suppressSystemNotification || !enabled || nm == null) return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && !nm.areNotificationsEnabled()) return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val granted = ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.POST_NOTIFICATIONS,
                ) == PackageManager.PERMISSION_GRANTED
                if (!granted) return
            }
            runCatching {
                val localized = CellDroidLocale.wrapContext(context)
                CompactNotificationManager(context).ensureChannels()
                val channelId = if (silent) {
                    CompactNotificationManager.CHANNEL_ALERTS_SILENT
                } else {
                    CompactNotificationManager.CHANNEL_ALERTS
                }
                val statusTitle = when (task.state) {
                    PkgTaskState.COMPLETED -> localized.getString(R.string.notif_task_done_title)
                    PkgTaskState.FAILED -> localized.getString(R.string.notif_task_failed_title)
                    PkgTaskState.CANCELLED, PkgTaskState.RUNNING -> return
                }
                val cleanTaskTitle = sanitizeTaskNotificationText(task.title)
                val title = if (cleanTaskTitle.isNotBlank()) "$statusTitle · $cleanTaskTitle" else statusTitle
                val durationPart = formatDurationCompact(task.durationMillis)
                val sizePart = task.totalBytes.takeIf { it > 0L }?.let(::formatByteSize)
                val cleanDetail = when (task.state) {
                    PkgTaskState.FAILED -> sanitizeTaskNotificationText(task.detail)
                    else -> sanitizeLeafItemName(task.detail)
                }
                val body = listOfNotNull(
                    cleanDetail.takeIf { it.isNotBlank() },
                    durationPart,
                    sizePart,
                ).joinToString(" · ").ifBlank { statusTitle }
                val openTasksIntent = buildOpenTasksPendingIntent(context)
                val builder = NotificationCompat.Builder(context, channelId)
                    .setSmallIcon(R.drawable.ic_stat_celldroidkit)
                    .setContentTitle(title)
                    .setContentText(body)
                    .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                    .setAutoCancel(true)
                    .setOngoing(false)
                    .setOnlyAlertOnce(true)
                    .setSilent(silent)
                    .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                    .setPublicVersion(
                        CompactNotificationManager.buildPublicLockscreenNotification(
                            context = context,
                            channelId = channelId,
                            silent = silent,
                        ),
                    )
                    .setPriority(if (silent) NotificationCompat.PRIORITY_LOW else NotificationCompat.PRIORITY_DEFAULT)
                    .setContentIntent(openTasksIntent)
                if (task.state == PkgTaskState.FAILED) {
                    builder.addAction(
                        0,
                        localized.getString(R.string.push_open_action),
                        openTasksIntent,
                    )
                }
                nm.notify(COMPLETION_NOTIFICATION_ID, builder.build())
            }
        }

        /** Extrai apenas o nome final do item quando [raw] for um caminho ou URI, sem vazar IPs ou tokens. */
        internal fun sanitizeLeafItemName(raw: String): String {
            val cleaned = raw.trim().filterNot { it < ' ' || it == '\u007F' }
            if (cleaned.isEmpty()) return ""
            if (" · " in cleaned) {
                return cleaned.split(" · ")
                    .map(::sanitizeTaskNotificationText)
                    .filter { it.isNotBlank() }
                    .joinToString(" · ")
            }
            if ("://" in cleaned) {
                val isContentUri = cleaned.startsWith("content://", ignoreCase = true)
                val decoded = decodePercentSafeUtf8(cleaned)
                val withoutQuery = decoded.substringBefore('?').substringBefore('#').trimEnd('/', '\\')
                val afterSlash = withoutQuery.substringAfterLast('/').substringAfterLast('\\')
                val leaf = afterSlash.substringAfterLast(':').trim()
                val isOpaqueContentId = isContentUri && (
                    leaf.equals("document", ignoreCase = true) ||
                        leaf.equals("tree", ignoreCase = true) ||
                        leaf.equals("downloads", ignoreCase = true) ||
                        ('.' !in leaf && leaf.all { it.isDigit() })
                    )
                return if (leaf.isNotEmpty() && !isOpaqueContentId && !looksLikeHostOrIpToken(leaf)) {
                    sanitizeTaskNotificationText(leaf)
                } else {
                    ""
                }
            }
            if ('/' in cleaned || '\\' in cleaned) {
                val trimmedSlashes = cleaned.trimEnd('/', '\\')
                val leaf = trimmedSlashes.substringAfterLast('/').substringAfterLast('\\').trim()
                if (!cleaned.contains(' ') || (cleaned.startsWith('/') && leaf.isNotEmpty() && !leaf.contains(' '))) {
                    return sanitizeTaskNotificationText(leaf)
                }
            }
            return sanitizeTaskNotificationText(cleaned)
        }

        private fun decodePercentSafeUtf8(input: String): String {
            if ('%' !in input) return input
            val bytes = java.io.ByteArrayOutputStream(input.length)
            var i = 0
            while (i < input.length) {
                val c = input[i]
                if (c == '%' && i + 2 < input.length) {
                    val hi = Character.digit(input[i + 1], 16)
                    val lo = Character.digit(input[i + 2], 16)
                    if (hi >= 0 && lo >= 0) {
                        bytes.write((hi shl 4) or lo)
                        i += 3
                        continue
                    }
                }
                val utf = c.toString().toByteArray(Charsets.UTF_8)
                bytes.write(utf, 0, utf.size)
                i++
            }
            return String(bytes.toByteArray(), Charsets.UTF_8)
        }

        /** Remove caminhos completos, URIs, IPs e tokens de textos exibidos em notificações. */
        internal fun sanitizeTaskNotificationText(raw: String): String {
            val cleaned = raw.trim().replace('\n', ' ').replace('\r', ' ').filterNot { it < ' ' || it == '\u007F' }
            if (cleaned.isEmpty()) return ""
            val tokens = cleaned.split(' ')
            val out = ArrayList<String>(tokens.size)
            var redactNextSecret = false
            for (token in tokens) {
                if (token.isEmpty()) continue
                if (redactNextSecret) {
                    redactNextSecret = false
                    continue
                }
                val lower = token.lowercase(Locale.ROOT)
                if (lower == "bearer" || lower == "token" || lower == "token:") {
                    redactNextSecret = true
                    continue
                }
                val (prefix, core, suffix) = splitSurroundingPunctuation(token)
                if (core.isEmpty()) {
                    out += token
                    continue
                }
                val coreLower = core.lowercase(Locale.ROOT)
                if (coreLower.startsWith("ghp_") ||
                    coreLower.startsWith("github_pat_") ||
                    coreLower.startsWith("glpat-") ||
                    coreLower.startsWith("bearer=") ||
                    coreLower.startsWith("token=") ||
                    coreLower.startsWith("pwd=") ||
                    coreLower.startsWith("password=")
                ) {
                    continue
                }
                if ("://" in core) {
                    val leaf = sanitizeLeafItemName(core)
                    if (leaf.isNotEmpty()) out += "$prefix$leaf$suffix"
                    continue
                }
                if (core.startsWith('/') || (core.count { it == '/' } >= 2 && !core.all { it.isDigit() || it == '/' })) {
                    val leaf = core.trimEnd('/').substringAfterLast('/')
                    if (leaf.isNotEmpty() && !looksLikeHostOrIpToken(leaf)) {
                        out += "$prefix$leaf$suffix"
                    }
                    continue
                }
                if (looksLikeHostOrIpToken(core)) {
                    out += "${prefix}PS3$suffix"
                    continue
                }
                out += token
            }
            return out.joinToString(" ").trim()
        }

        private fun splitSurroundingPunctuation(token: String): Triple<String, String, String> {
            var start = 0
            var end = token.length
            while (start < end && token[start] in "([\"'") start++
            while (end > start && token[end - 1] in ").,;!?\"']") end--
            return Triple(token.substring(0, start), token.substring(start, end), token.substring(end))
        }

        private fun looksLikeHostOrIpToken(core: String): Boolean {
            val hostPart = if (core.startsWith('[')) {
                core.substringAfter('[').substringBefore(']')
            } else if (core.count { it == ':' } == 1) {
                val after = core.substringAfter(':')
                if (after.isNotEmpty() && after.all { it.isDigit() }) core.substringBefore(':') else core
            } else {
                core
            }
            if (hostPart.isEmpty()) return false
            // IPv4 a.b.c.d
            val parts = hostPart.split('.')
            if (parts.size == 4 && parts.all { p -> p.length in 1..3 && p.all { it.isDigit() } && (p.toIntOrNull() ?: 999) <= 255 }) {
                return true
            }
            // IPv6 literal (pelo menos dois ':' e apenas dígitos hexadecimais / ':')
            if (hostPart.count { it == ':' } >= 2 && hostPart.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' || it == ':' }) {
                return true
            }
            return false
        }

        internal fun formatDurationCompact(durationMillis: Long): String? {
            if (durationMillis <= 0L) return null
            val totalSeconds = (durationMillis / 1000L).coerceAtLeast(1L)
            val hours = totalSeconds / 3600L
            val mins = (totalSeconds % 3600L) / 60L
            val secs = totalSeconds % 60L
            return when {
                hours > 0L -> String.format(Locale.ROOT, "%dh %02dm", hours, mins)
                mins > 0L -> String.format(Locale.ROOT, "%dm %02ds", mins, secs)
                else -> "${secs}s"
            }
        }

        fun ensureChannel(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val localized = CellDroidLocale.wrapContext(context)
            val existing = nm.getNotificationChannel(CHANNEL_ID)
            val importance = existing?.importance ?: NotificationManager.IMPORTANCE_LOW
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    localized.getString(R.string.notif_task_channel_name),
                    importance,
                ).apply {
                    description = localized.getString(R.string.notif_task_channel_desc)
                    setShowBadge(false)
                },
            )
        }

        val isRunning = AtomicBoolean(false)

        /** Inicia ou atualiza o serviço. Uma falha permite nova tentativa no próximo progresso. */
        fun ensureStarted(context: Context): Boolean = runCatching {
            ContextCompat.startForegroundService(context, Intent(context, PkgTaskService::class.java).setAction(ACTION_START))
        }.isSuccess

        fun stageLabel(context: Context, stage: TaskStage): String = when (stage) {
            TaskStage.PREPARING -> context.getString(R.string.stage_preparing)
            TaskStage.INSPECTING -> context.getString(R.string.stage_inspecting)
            TaskStage.VERIFYING -> context.getString(R.string.stage_verifying)
            TaskStage.UNPACKING -> context.getString(R.string.stage_unpacking)
            TaskStage.PACKING -> context.getString(R.string.stage_packing)
            TaskStage.SIGNING -> context.getString(R.string.stage_signing)
            TaskStage.SPLITTING -> context.getString(R.string.stage_splitting)
            TaskStage.JOINING -> context.getString(R.string.stage_joining)
            TaskStage.FINALIZING -> context.getString(R.string.stage_finalizing)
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
