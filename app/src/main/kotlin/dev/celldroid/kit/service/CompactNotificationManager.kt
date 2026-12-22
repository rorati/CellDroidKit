package dev.celldroid.kit.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import dev.celldroid.kit.MainActivity
import dev.celldroid.kit.R
import dev.celldroid.kit.ui.i18n.CellDroidLocale
import java.util.ArrayList
import java.util.concurrent.atomic.AtomicInteger

enum class SystemNotificationCategory {
    GENERAL,
    UPDATE,
    CONSOLE,
}

/** Notificações normais expansíveis e canais dedicados do CellDroidKit. */
class CompactNotificationManager internal constructor(
    private val context: Context?,
    private val sdkIntProvider: () -> Int,
    private val hasNotificationServiceProvider: (NotificationManager?) -> Boolean,
    private val appNotificationsEnabledProvider: (NotificationManager?) -> Boolean,
    private val permissionGrantedProvider: () -> Boolean,
    private val channelImportanceProvider: (NotificationManager?, String) -> Int?,
    private val testNotifyIntercept: ((notificationId: Int, channelId: String, title: String, body: String, silent: Boolean) -> Unit)? = null,
) {
    constructor(context: Context) : this(
        context = context,
        sdkIntProvider = { Build.VERSION.SDK_INT },
        hasNotificationServiceProvider = { nm -> nm != null },
        appNotificationsEnabledProvider = { nm ->
            nm != null && (Build.VERSION.SDK_INT < Build.VERSION_CODES.N || nm.areNotificationsEnabled())
        },
        permissionGrantedProvider = {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.POST_NOTIFICATIONS,
                ) == PackageManager.PERMISSION_GRANTED
            } else {
                true
            }
        },
        channelImportanceProvider = { nm, channelId ->
            if (nm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                nm.getNotificationChannel(channelId)?.importance
            } else {
                null
            }
        },
    )

    private val nextNotificationId = AtomicInteger(BASE_NOTIFICATION_ID)

    private val notificationManager: NotificationManager?
        get() = runCatching {
            context?.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        }.getOrNull()

    private fun canPostNotifications(): Boolean {
        val nm = notificationManager
        if (!hasNotificationServiceProvider(nm)) return false
        if (!appNotificationsEnabledProvider(nm)) return false
        return permissionGrantedProvider()
    }

    internal fun isChannelBlocked(nm: NotificationManager?, channelId: String): Boolean {
        if (sdkIntProvider() < Build.VERSION_CODES.O) return false
        return channelImportanceProvider(nm, channelId) == NotificationManager.IMPORTANCE_NONE
    }

    fun ensureChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val ctx = context ?: return
        val nm = notificationManager ?: return
        val localized = CellDroidLocale.wrapContext(ctx)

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

    private fun resolveChannelId(category: SystemNotificationCategory, silent: Boolean): String =
        if (silent) {
            CHANNEL_ALERTS_SILENT
        } else {
            when (category) {
                SystemNotificationCategory.GENERAL -> CHANNEL_ALERTS
                SystemNotificationCategory.UPDATE -> CHANNEL_UPDATES
                SystemNotificationCategory.CONSOLE -> CHANNEL_CONSOLE
            }
        }

    private fun buildDestinationPendingIntent(
        requestCode: Int,
        destination: String? = null,
        highlightModuleIds: Set<String> = emptySet(),
    ): PendingIntent? {
        val ctx = context ?: return null
        val intent = Intent(ctx, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            if (!destination.isNullOrBlank()) {
                putExtra(EXTRA_NAV_DESTINATION, destination)
            }
            if (highlightModuleIds.isNotEmpty()) {
                putStringArrayListExtra(EXTRA_HIGHLIGHT_MODULE_IDS, ArrayList(highlightModuleIds))
            }
        }
        return PendingIntent.getActivity(
            ctx,
            requestCode,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    private fun postPrivateNotification(
        notificationId: Int,
        channelId: String,
        title: String,
        body: String,
        silent: Boolean,
        pendingIntent: PendingIntent?,
        onlyAlertOnce: Boolean = true,
    ): Boolean {
        val nm = notificationManager
        if (!hasNotificationServiceProvider(nm) || !canPostNotifications() || isChannelBlocked(nm, channelId)) {
            return false
        }
        val safeTitle = PkgTaskService.sanitizeTaskNotificationText(title)
        val safeBody = PkgTaskService.sanitizeTaskNotificationText(body)
        val intercept = testNotifyIntercept
        if (intercept != null) {
            intercept(notificationId, channelId, safeTitle, safeBody, silent)
            return true
        }
        val realNm = nm ?: return false
        val ctx = context ?: return false
        val notification = NotificationCompat.Builder(ctx, channelId)
            .setSmallIcon(R.drawable.ic_stat_celldroidkit)
            .setContentTitle(safeTitle)
            .setContentText(safeBody)
            .setStyle(NotificationCompat.BigTextStyle().bigText(safeBody))
            .setAutoCancel(true)
            .setOngoing(false)
            .setOnlyAlertOnce(onlyAlertOnce)
            .setSilent(silent)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(buildPublicLockscreenNotification(ctx, channelId, silent))
            .setPriority(if (silent) NotificationCompat.PRIORITY_LOW else NotificationCompat.PRIORITY_DEFAULT)
            .setContentIntent(pendingIntent)
            .build()
        realNm.notify(notificationId, notification)
        return true
    }

    fun notifySystem(
        title: String,
        body: String,
        category: SystemNotificationCategory = SystemNotificationCategory.GENERAL,
        silent: Boolean,
        enabled: Boolean,
    ) {
        if (!enabled || !canPostNotifications()) return
        runCatching {
            ensureChannels()
            val channelId = resolveChannelId(category, silent)
            val pendingIntent = buildDestinationPendingIntent(REQUEST_LAUNCH)
            val notificationId = if (category == SystemNotificationCategory.CONSOLE) {
                CONSOLE_NOTIFICATION_ID
            } else {
                nextNotificationId.getAndIncrement()
            }
            postPrivateNotification(
                notificationId = notificationId,
                channelId = channelId,
                title = title,
                body = body,
                silent = silent,
                pendingIntent = pendingIntent,
                onlyAlertOnce = false,
            )
        }
    }

    fun notifyAppUpdateAvailable(
        versionName: String,
        silent: Boolean,
        enabled: Boolean,
    ): Boolean {
        val cleanVersion = versionName.trim().filterNot { it < ' ' || it == '\u007F' }
        if (cleanVersion.isEmpty() || !enabled || !canPostNotifications()) return false
        return runCatching {
            ensureChannels()
            val localized = context?.let(CellDroidLocale::wrapContext)
            val channelId = resolveChannelId(SystemNotificationCategory.UPDATE, silent)
            val title = localized?.getString(R.string.notif_app_update_title) ?: "CellDroidKit"
            val body = localized?.getString(R.string.notif_app_update_body, cleanVersion) ?: cleanVersion
            postPrivateNotification(
                notificationId = APP_UPDATE_NOTIFICATION_ID,
                channelId = channelId,
                title = title,
                body = body,
                silent = silent,
                pendingIntent = buildDestinationPendingIntent(
                    requestCode = REQUEST_APP_UPDATE,
                    destination = DEST_APP_UPDATE,
                ),
            )
        }.getOrDefault(false)
    }

    fun notifyModuleUpdatesAvailable(
        moduleTitles: List<String>,
        highlightIds: Set<String>,
        silent: Boolean,
        enabled: Boolean,
    ): Boolean {
        val localized = context?.let(CellDroidLocale::wrapContext)
        val content = buildModuleUpdatesNotificationContent(
            moduleTitles = moduleTitles,
            highlightIds = highlightIds,
            oneTitle = localized?.getString(R.string.notif_module_updates_title_one),
            manyTitleFormatter = localized?.let { ctx ->
                { count -> ctx.getString(R.string.notif_module_updates_title_many, count) }
            },
        ) ?: run {
            cancelModuleUpdatesNotification()
            return false
        }
        if (!enabled || !canPostNotifications()) return false
        return runCatching {
            ensureChannels()
            val channelId = resolveChannelId(SystemNotificationCategory.UPDATE, silent)
            postPrivateNotification(
                notificationId = MODULE_UPDATES_NOTIFICATION_ID,
                channelId = channelId,
                title = content.title,
                body = content.body,
                silent = silent,
                pendingIntent = buildDestinationPendingIntent(
                    requestCode = REQUEST_MODULE_UPDATES,
                    destination = DEST_MODULES,
                    highlightModuleIds = content.highlightIds,
                ),
            )
        }.getOrDefault(false)
    }

    fun isModuleUpdatesNotificationActive(): Boolean {
        val nm = notificationManager ?: return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            return runCatching {
                nm.activeNotifications.any { it.id == MODULE_UPDATES_NOTIFICATION_ID }
            }.getOrDefault(false)
        }
        return false
    }

    fun cancelModuleUpdatesNotification() {
        runCatching { notificationManager?.cancel(MODULE_UPDATES_NOTIFICATION_ID) }
    }

    fun notifyPs3Disconnected(
        silent: Boolean,
        enabled: Boolean,
    ) {
        if (!enabled || !canPostNotifications()) return
        val ctx = context ?: return
        runCatching {
            ensureChannels()
            val localized = CellDroidLocale.wrapContext(ctx)
            val channelId = resolveChannelId(SystemNotificationCategory.CONSOLE, silent)
            val title = localized.getString(R.string.notif_ps3_disconnected_title)
            val body = localized.getString(R.string.notif_ps3_disconnected_body)
            postPrivateNotification(
                notificationId = CONSOLE_NOTIFICATION_ID,
                channelId = channelId,
                title = title,
                body = body,
                silent = silent,
                pendingIntent = buildDestinationPendingIntent(
                    requestCode = REQUEST_CONSOLE_CONNECT,
                    destination = DEST_CONSOLE_CONNECT,
                ),
            )
        }
    }

    fun cancelPs3DisconnectedNotification() {
        runCatching { notificationManager?.cancel(CONSOLE_NOTIFICATION_ID) }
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

    internal data class PendingModuleUpdateItem(
        val id: String,
        val versionCode: Int,
        val title: String,
    )

    internal data class ModuleUpdatesNotificationContent(
        val count: Int,
        val isPlural: Boolean,
        val title: String,
        val body: String,
        val highlightIds: Set<String>,
    )

    internal data class ModuleUpdatesReconcileOutcome(
        val persistedNotified: Set<String>,
        val activeNotificationMarkers: Set<String>,
        val publishedShadeMarkers: Set<String> = activeNotificationMarkers,
        val pendingSilentRebuildMarkers: Set<String> = emptySet(),
    )

    companion object {
        const val CHANNEL_ALERTS = "celldroid_alerts"
        const val CHANNEL_ALERTS_SILENT = "celldroid_alerts_silent"
        const val CHANNEL_UPDATES = "celldroid_updates"
        const val CHANNEL_CONSOLE = "celldroid_console"

        const val EXTRA_NAV_DESTINATION = "dev.celldroid.kit.extra.NAV_DESTINATION"
        const val DEST_APP_UPDATE = "app_update"
        const val DEST_MODULES = "modules"
        const val DEST_CONSOLE_CONNECT = "console_connect"
        const val EXTRA_HIGHLIGHT_MODULE_IDS = "dev.celldroid.kit.extra.HIGHLIGHT_MODULE_IDS"

        const val APP_UPDATE_NOTIFICATION_ID = 0x51FD
        const val MODULE_UPDATES_NOTIFICATION_ID = 0x51FE
        const val CONSOLE_NOTIFICATION_ID = 0x51FF

        private const val REQUEST_LAUNCH = 42
        private const val REQUEST_APP_UPDATE = 43
        private const val REQUEST_MODULE_UPDATES = 44
        private const val REQUEST_CONSOLE_CONNECT = 45
        private const val BASE_NOTIFICATION_ID = 0x5200

        internal fun buildModuleUpdatesNotificationContent(
            moduleTitles: List<String>,
            highlightIds: Set<String>,
            oneTitle: String? = null,
            manyTitleFormatter: ((Int) -> String)? = null,
        ): ModuleUpdatesNotificationContent? {
            val cleanTitles = moduleTitles.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            if (cleanTitles.isEmpty()) return null
            val safeHighlightIds = highlightIds.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
            val count = if (safeHighlightIds.isNotEmpty()) {
                safeHighlightIds.size
            } else {
                moduleTitles.count { it.trim().isNotEmpty() }
            }
            val isPlural = count > 1
            val title = if (!isPlural) {
                oneTitle ?: cleanTitles.first()
            } else {
                manyTitleFormatter?.invoke(count) ?: "$count"
            }
            return ModuleUpdatesNotificationContent(
                count = count,
                isPlural = isPlural,
                title = title,
                body = cleanTitles.joinToString(", "),
                highlightIds = safeHighlightIds,
            )
        }

        fun buildPublicLockscreenNotification(
            context: Context,
            channelId: String,
            silent: Boolean = true,
        ): Notification {
            val localized = CellDroidLocale.wrapContext(context)
            return NotificationCompat.Builder(context, channelId)
                .setSmallIcon(R.drawable.ic_stat_celldroidkit)
                .setContentTitle(localized.getString(R.string.notif_lockscreen_public_title))
                .setContentText(localized.getString(R.string.notif_lockscreen_public_body))
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setSilent(silent)
                .build()
        }

        /**
         * Publica a notificação de atualização do app somente fora da tela de atualização em
         * primeiro plano e retorna a nova versão persistida em `lastNotifiedAppVersion` APENAS se
         * [postFn] retornar `true`.
         */
        internal fun reconcileAppUpdateNotification(
            latestVersion: String,
            lastNotifiedVersion: String?,
            isViewingAppUpdateInForeground: Boolean,
            silent: Boolean,
            enabled: Boolean,
            postFn: (versionName: String, silent: Boolean, enabled: Boolean) -> Boolean,
        ): String? {
            val clean = latestVersion.trim()
            if (clean.isEmpty() || isViewingAppUpdateInForeground || lastNotifiedVersion == clean) {
                return lastNotifiedVersion
            }
            val posted = postFn(clean, silent, enabled)
            return if (posted) clean else lastNotifiedVersion
        }

        private fun latestMarkerPerModule(markers: Set<String>): Set<String> {
            if (markers.isEmpty()) return emptySet()
            val highestByModule = LinkedHashMap<String, Pair<Int, String>>()
            for (marker in markers) {
                val modId = marker.substringBeforeLast(':').trim()
                val verCode = marker.substringAfterLast(':').toIntOrNull() ?: continue
                if (modId.isEmpty()) continue
                val existing = highestByModule[modId]
                if (existing == null || verCode >= existing.first) {
                    highestByModule[modId] = verCode to marker
                }
            }
            return highestByModule.values.mapTo(LinkedHashSet()) { it.second }
        }

        /**
         * Reconcilia notificações agrupadas de atualizações de módulos:
         * - Cancela quando não há atualizações ativas pendentes;
         * - Separa `persistedNotified` (deduplicação histórica) de `publishedShadeMarkers`
         *   (marcadores exatos visíveis na gaveta do sistema);
         * - Quando uma reconstrução silenciosa falha (`postFn` retorna `false`), cancela imediatamente
         *   a notificação desatualizada e preserva `pendingSilentRebuildMarkers` para recuperação.
         */
        internal fun reconcileModuleUpdateNotifications(
            updatableActive: List<PendingModuleUpdateItem>,
            installedVersions: Map<String, Int>,
            persistedNotified: Set<String>,
            previousActiveMarkers: Set<String> = emptySet(),
            publishedShadeMarkers: Set<String> = previousActiveMarkers,
            pendingSilentRebuildMarkers: Set<String> = emptySet(),
            isViewingModulesTabInForeground: Boolean,
            hasActiveShadeNotification: Boolean,
            silent: Boolean,
            enabled: Boolean,
            postFn: (titles: List<String>, highlightIds: Set<String>, silent: Boolean, enabled: Boolean) -> Boolean,
            cancelFn: () -> Unit,
        ): ModuleUpdatesReconcileOutcome {
            val prunedNotified = persistedNotified.filter { marker ->
                val modId = marker.substringBeforeLast(':')
                val verCode = marker.substringAfterLast(':').toIntOrNull()
                val instVer = installedVersions[modId]
                instVer != null && verCode != null && instVer < verCode
            }.toSet()

            if (updatableActive.isEmpty()) {
                cancelFn()
                return ModuleUpdatesReconcileOutcome(
                    persistedNotified = prunedNotified,
                    activeNotificationMarkers = emptySet(),
                    publishedShadeMarkers = emptySet(),
                    pendingSilentRebuildMarkers = emptySet(),
                )
            }

            val activeMarkers = updatableActive.map { "${it.id}:${it.versionCode}" }.toSet()
            val titles = updatableActive.map { it.title }
            val highlightIds = updatableActive.map { it.id }.toSet()
            val effectiveShadeMarkers = when {
                !hasActiveShadeNotification -> emptySet()
                publishedShadeMarkers.isNotEmpty() -> publishedShadeMarkers
                else -> latestMarkerPerModule(persistedNotified)
            }
            val effectivePendingRebuild = pendingSilentRebuildMarkers.intersect(activeMarkers)
            val newlyDiscovered = activeMarkers - prunedNotified

            if (!enabled) {
                if (hasActiveShadeNotification) {
                    cancelFn()
                }
                val preservedPending = if (hasActiveShadeNotification) {
                    effectiveShadeMarkers.intersect(activeMarkers) + effectivePendingRebuild
                } else {
                    effectivePendingRebuild
                }
                return ModuleUpdatesReconcileOutcome(
                    persistedNotified = prunedNotified,
                    activeNotificationMarkers = emptySet(),
                    publishedShadeMarkers = emptySet(),
                    pendingSilentRebuildMarkers = preservedPending,
                )
            }

            if (newlyDiscovered.isNotEmpty()) {
                if (isViewingModulesTabInForeground) {
                    if (!hasActiveShadeNotification && effectivePendingRebuild.isEmpty()) {
                        return ModuleUpdatesReconcileOutcome(
                            persistedNotified = prunedNotified,
                            activeNotificationMarkers = emptySet(),
                            publishedShadeMarkers = emptySet(),
                            pendingSilentRebuildMarkers = emptySet(),
                        )
                    }
                    val notifiedPending = updatableActive.filter { "${it.id}:${it.versionCode}" in prunedNotified }
                    val notifiedPendingMarkers = notifiedPending.map { "${it.id}:${it.versionCode}" }.toSet()
                    if (notifiedPending.isEmpty()) {
                        if (hasActiveShadeNotification) {
                            cancelFn()
                        }
                        return ModuleUpdatesReconcileOutcome(
                            persistedNotified = prunedNotified,
                            activeNotificationMarkers = emptySet(),
                            publishedShadeMarkers = emptySet(),
                            pendingSilentRebuildMarkers = emptySet(),
                        )
                    }
                    if (effectiveShadeMarkers != notifiedPendingMarkers) {
                        val rebuilt = postFn(
                            notifiedPending.map { it.title },
                            notifiedPending.map { it.id }.toSet(),
                            true,
                            enabled,
                        )
                        return if (rebuilt) {
                            ModuleUpdatesReconcileOutcome(
                                persistedNotified = prunedNotified,
                                activeNotificationMarkers = notifiedPendingMarkers,
                                publishedShadeMarkers = notifiedPendingMarkers,
                                pendingSilentRebuildMarkers = emptySet(),
                            )
                        } else {
                            cancelFn()
                            ModuleUpdatesReconcileOutcome(
                                persistedNotified = prunedNotified,
                                activeNotificationMarkers = emptySet(),
                                publishedShadeMarkers = emptySet(),
                                pendingSilentRebuildMarkers = notifiedPendingMarkers,
                            )
                        }
                    }
                    return ModuleUpdatesReconcileOutcome(
                        persistedNotified = prunedNotified,
                        activeNotificationMarkers = notifiedPendingMarkers,
                        publishedShadeMarkers = notifiedPendingMarkers,
                        pendingSilentRebuildMarkers = emptySet(),
                    )
                }

                val posted = postFn(titles, highlightIds, silent, enabled)
                return if (posted) {
                    ModuleUpdatesReconcileOutcome(
                        persistedNotified = prunedNotified + activeMarkers,
                        activeNotificationMarkers = activeMarkers,
                        publishedShadeMarkers = activeMarkers,
                        pendingSilentRebuildMarkers = emptySet(),
                    )
                } else if (hasActiveShadeNotification && (effectiveShadeMarkers - activeMarkers).isNotEmpty()) {
                    cancelFn()
                    ModuleUpdatesReconcileOutcome(
                        persistedNotified = prunedNotified,
                        activeNotificationMarkers = emptySet(),
                        publishedShadeMarkers = emptySet(),
                        pendingSilentRebuildMarkers = effectiveShadeMarkers.intersect(activeMarkers) + effectivePendingRebuild,
                    )
                } else {
                    val keptShade = if (hasActiveShadeNotification) effectiveShadeMarkers else emptySet()
                    ModuleUpdatesReconcileOutcome(
                        persistedNotified = prunedNotified,
                        activeNotificationMarkers = keptShade,
                        publishedShadeMarkers = keptShade,
                        pendingSilentRebuildMarkers = effectivePendingRebuild,
                    )
                }
            }

            if (!hasActiveShadeNotification && effectivePendingRebuild.isEmpty()) {
                return ModuleUpdatesReconcileOutcome(
                    persistedNotified = prunedNotified,
                    activeNotificationMarkers = emptySet(),
                    publishedShadeMarkers = emptySet(),
                    pendingSilentRebuildMarkers = emptySet(),
                )
            }

            val rebuildMarkers = if (hasActiveShadeNotification) {
                activeMarkers
            } else {
                effectivePendingRebuild
            }
            val rebuildItems = if (rebuildMarkers.size == activeMarkers.size) {
                updatableActive
            } else {
                updatableActive.filter { "${it.id}:${it.versionCode}" in rebuildMarkers }
            }

            if (effectiveShadeMarkers != rebuildMarkers) {
                val rebuilt = postFn(
                    rebuildItems.map { it.title },
                    rebuildItems.map { it.id }.toSet(),
                    true,
                    enabled,
                )
                return if (rebuilt) {
                    ModuleUpdatesReconcileOutcome(
                        persistedNotified = prunedNotified,
                        activeNotificationMarkers = rebuildMarkers,
                        publishedShadeMarkers = rebuildMarkers,
                        pendingSilentRebuildMarkers = emptySet(),
                    )
                } else {
                    cancelFn()
                    ModuleUpdatesReconcileOutcome(
                        persistedNotified = prunedNotified,
                        activeNotificationMarkers = emptySet(),
                        publishedShadeMarkers = emptySet(),
                        pendingSilentRebuildMarkers = rebuildMarkers,
                    )
                }
            }

            return ModuleUpdatesReconcileOutcome(
                persistedNotified = prunedNotified,
                activeNotificationMarkers = rebuildMarkers,
                publishedShadeMarkers = rebuildMarkers,
                pendingSilentRebuildMarkers = emptySet(),
            )
        }

        internal fun reconcileModuleUpdatesOnResume(
            updatableActive: List<PendingModuleUpdateItem>,
            installedVersions: Map<String, Int>,
            persistedNotified: Set<String>,
            publishedShadeMarkers: Set<String>,
            pendingSilentRebuildMarkers: Set<String>,
            isViewingModulesTabInForeground: Boolean,
            hasActiveShadeNotification: Boolean,
            silent: Boolean,
            enabled: Boolean,
            postFn: (titles: List<String>, highlightIds: Set<String>, silent: Boolean, enabled: Boolean) -> Boolean,
            cancelFn: () -> Unit,
        ): ModuleUpdatesReconcileOutcome = reconcileModuleUpdateNotifications(
            updatableActive = updatableActive,
            installedVersions = installedVersions,
            persistedNotified = persistedNotified,
            previousActiveMarkers = publishedShadeMarkers,
            publishedShadeMarkers = publishedShadeMarkers,
            pendingSilentRebuildMarkers = pendingSilentRebuildMarkers,
            isViewingModulesTabInForeground = isViewingModulesTabInForeground,
            hasActiveShadeNotification = hasActiveShadeNotification,
            silent = silent,
            enabled = enabled,
            postFn = postFn,
            cancelFn = cancelFn,
        )
    }
}
