package dev.celldroid.kit.ui.screens.connect

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.view.Window
import android.view.WindowManager
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Router
import androidx.compose.material.icons.rounded.SportsEsports
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material.icons.rounded.WifiOff
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ContainedLoadingIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.celldroid.core.net.ConsoleWebmanClient
import dev.celldroid.kit.R
import dev.celldroid.kit.console.ConnectTestStage
import dev.celldroid.kit.console.ConsoleConnectionManager
import dev.celldroid.kit.console.DiscoveredConsole
import dev.celldroid.kit.console.NetworkScanOutcome
import dev.celldroid.kit.console.NetworkScanProgress
import dev.celldroid.kit.data.PkgPreferencesStore
import dev.celldroid.kit.model.ConsoleProfile
import dev.celldroid.kit.model.defaultConsoleNameForHost
import dev.celldroid.kit.ui.theme.ExpressiveWavyProgress
import dev.celldroid.kit.ui.theme.MdSpacing
import dev.celldroid.kit.ui.theme.PkgStudioMotion
import dev.celldroid.kit.ui.theme.rememberReducedMotion
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private sealed interface ConnectTestResult {
    data class Success(val message: String) : ConnectTestResult
    data class Error(val message: String) : ConnectTestResult
}

/**
 * Réplica fiel da tela e do fluxo de conexão `ConnectScreen` + `ConnectViewModel` do wMANdroid.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun ConnectConsoleScreen(
    editingProfile: ConsoleProfile?,
    connectionManager: ConsoleConnectionManager,
    preferencesStore: PkgPreferencesStore,
    onConnected: () -> Unit,
    onCancel: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val isEditing = editingProfile != null
    val sessionKey = editingProfile?.id ?: "new"

    var host by rememberSaveable(sessionKey) { mutableStateOf(editingProfile?.host ?: "") }
    var name by rememberSaveable(sessionKey) { mutableStateOf(editingProfile?.name ?: "") }
    var portText by rememberSaveable(sessionKey) {
        mutableStateOf((editingProfile?.port ?: ConsoleProfile.DEFAULT_PORT).toString())
    }
    var adminPassword by rememberSaveable(sessionKey) { mutableStateOf(editingProfile?.adminPassword ?: "") }
    var showAdvanced by rememberSaveable(sessionKey) {
        mutableStateOf(
            editingProfile != null &&
                (editingProfile.port != ConsoleProfile.DEFAULT_PORT || editingProfile.adminPassword.isNotBlank()),
        )
    }
    var hostError by rememberSaveable(sessionKey) { mutableStateOf<String?>(null) }
    var portError by rememberSaveable(sessionKey) { mutableStateOf<String?>(null) }
    var isTesting by remember { mutableStateOf(false) }
    var testingStatus by remember { mutableStateOf("") }
    var testResult by remember { mutableStateOf<ConnectTestResult?>(null) }
    var passwordVisible by remember(sessionKey) { mutableStateOf(false) }

    var isScanning by remember(sessionKey) { mutableStateOf(false) }
    var scanProgress by remember(sessionKey) { mutableStateOf<NetworkScanProgress?>(null) }
    var discoveredConsoles by remember(sessionKey) { mutableStateOf<List<DiscoveredConsole>>(emptyList()) }
    var scanFinished by remember(sessionKey) { mutableStateOf(false) }
    var wifiRequired by remember(sessionKey) { mutableStateOf(false) }
    var scanJob by remember(sessionKey) { mutableStateOf<Job?>(null) }

    fun stopNetworkScan() {
        scanJob?.cancel()
        scanJob = null
        isScanning = false
    }

    fun startNetworkScan() {
        stopNetworkScan()
        scanFinished = false
        wifiRequired = false
        discoveredConsoles = emptyList()
        scanProgress = null
        isScanning = true
        val scanPort = portText.toIntOrNull()?.takeIf { it in 1..65535 } ?: ConsoleProfile.DEFAULT_PORT
        scanJob = scope.launch {
            val currentJob = coroutineContext[Job]
            try {
                when (
                    val outcome = connectionManager.scanLocalNetwork(
                        port = scanPort,
                        onProgress = { progress -> scanProgress = progress },
                        onFound = { found ->
                            if (discoveredConsoles.none { it.host == found.host && it.port == found.port }) {
                                discoveredConsoles = discoveredConsoles + found
                            }
                        },
                    )
                ) {
                    NetworkScanOutcome.WifiRequired -> {
                        wifiRequired = true
                        scanFinished = true
                    }
                    is NetworkScanOutcome.Completed -> {
                        discoveredConsoles = outcome.consoles
                        scanFinished = true
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } finally {
                if (scanJob === currentJob) {
                    isScanning = false
                    scanJob = null
                }
            }
        }
    }

    LaunchedEffect(sessionKey, isEditing) {
        if (!isEditing) startNetworkScan()
    }
    DisposableEffect(sessionKey) {
        onDispose { stopNetworkScan() }
    }

    SecureScreenFlagEffect(showAdvanced && passwordVisible)
    HideSensitiveOnBackgroundEffect {
        passwordVisible = false
        stopNetworkScan()
    }

    val reducedMotion = rememberReducedMotion()
    val motionScheme = MaterialTheme.motionScheme
    val chevronRotation by animateFloatAsState(
        targetValue = if (showAdvanced) 180f else 0f,
        animationSpec = if (reducedMotion) snap() else PkgStudioMotion.pagerSnapSpec(),
        label = "connectAdvancedChevron",
    )

    fun buildValidatedProfile(): ConsoleProfile? {
        val rawTrimmed = host.trim()
        val hasInternalSpaces = rawTrimmed.any { it.isWhitespace() }
        val cleanedHost = ConsoleWebmanClient.sanitizeHost(rawTrimmed)
        val parsedPort = if (portText.isBlank()) {
            ConsoleProfile.DEFAULT_PORT
        } else {
            portText.toIntOrNull()
        }

        val resolvedHostError = when {
            rawTrimmed.isEmpty() -> context.getString(R.string.connect_field_ip_error_empty)
            hasInternalSpaces || cleanedHost.isEmpty() -> context.getString(R.string.connect_field_ip_error_spaces)
            else -> null
        }
        val resolvedPortError = if (parsedPort == null || parsedPort !in 1..65535) {
            context.getString(R.string.connect_field_port_error)
        } else {
            null
        }

        if (resolvedHostError != null || resolvedPortError != null) {
            hostError = resolvedHostError
            portError = resolvedPortError
            return null
        }

        val defaultFallbackName = context.getString(R.string.connect_field_name_default)
        return ConsoleProfile(
            id = editingProfile?.id ?: UUID.randomUUID().toString(),
            name = name.trim().ifBlank { defaultConsoleNameForHost(cleanedHost, defaultFallbackName) },
            host = cleanedHost,
            port = parsedPort ?: ConsoleProfile.DEFAULT_PORT,
            adminPassword = adminPassword.trim(),
            isActive = true,
        )
    }

    fun testAndConnect() {
        if (isTesting) return
        stopNetworkScan()
        val userEnteredBlankName = name.isBlank()
        val initialProfile = buildValidatedProfile() ?: return
        scope.launch {
            isTesting = true
            testingStatus = context.getString(R.string.connect_testing_connecting)
            testResult = null

            val outcome = try {
                connectionManager.testAndConnectProfile(
                    initialProfile = initialProfile,
                    readDeviceNameWhenBlank = userEnteredBlankName,
                    notifyMessage = context.getString(R.string.console_tv_connected_msg),
                    onStageChange = { stage ->
                        testingStatus = when (stage) {
                            ConnectTestStage.CONNECTING -> context.getString(R.string.connect_testing_connecting)
                            ConnectTestStage.READING_NAME -> context.getString(R.string.connect_testing_reading_name)
                            ConnectTestStage.LOADING_STATUS -> context.getString(R.string.connect_testing_loading_status)
                        }
                    },
                    onPersistConsole = { resolved ->
                        preferencesStore.upsertConsole(resolved)
                        preferencesStore.setActiveConsole(resolved.id)
                    },
                )
            } catch (ce: CancellationException) {
                throw ce
            }

            outcome.onFailure { err ->
                isTesting = false
                testingStatus = ""
                testResult = ConnectTestResult.Error(ConsoleConnectionManager.friendlyConnectionError(err))
            }.onSuccess { result ->
                val resolved = result.profile
                val status = result.status
                val versionText = status?.webmanVersion?.takeIf { it.isNotBlank() } ?: "webMAN MOD"
                val tempSuffix = status?.cpuTempC?.let { " • CPU ${it}°C" } ?: ""
                name = resolved.name
                isTesting = false
                testingStatus = ""
                testResult = ConnectTestResult.Success(
                    context.getString(R.string.connect_result_success_msg, resolved.name, "$versionText$tempSuffix"),
                )
                delay(650L)
                onConnected()
            }
        }
    }

    fun saveWithoutTesting() {
        if (isTesting) return
        stopNetworkScan()
        val profile = buildValidatedProfile() ?: return
        scope.launch {
            preferencesStore.upsertConsole(profile)
            preferencesStore.setActiveConsole(profile.id)
            connectionManager.selectProfile(profile)
            onConnected()
        }
    }

    val scrollBehavior = TopAppBarDefaults.pinnedScrollBehavior()
    Scaffold(
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        containerColor = MaterialTheme.colorScheme.background,
        contentColor = MaterialTheme.colorScheme.onBackground,
        topBar = {
            if (onCancel != null || isEditing) {
                TopAppBar(
                    scrollBehavior = scrollBehavior,
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = Color.Transparent,
                        scrolledContainerColor = MaterialTheme.colorScheme.surfaceContainer,
                    ),
                    title = {
                        Text(
                            text = stringResource(
                                if (isEditing) R.string.connect_screen_edit_title else R.string.connect_screen_add_title,
                            ),
                        )
                    },
                    navigationIcon = {
                        if (onCancel != null) {
                            IconButton(
                                onClick = onCancel,
                                modifier = Modifier.size(MdSpacing.minTouchTarget),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Close,
                                    contentDescription = stringResource(R.string.action_close),
                                )
                            }
                        }
                    },
                )
            }
        },
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .imePadding(),
            contentAlignment = Alignment.TopCenter,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 560.dp)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = MdSpacing.lg, vertical = MdSpacing.md),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(MdSpacing.md),
            ) {
                if (!isEditing) {
                    Spacer(modifier = Modifier.height(MdSpacing.xs))
                    Surface(
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.primaryContainer,
                        modifier = Modifier.size(56.dp),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = Icons.Rounded.SportsEsports,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                modifier = Modifier.size(28.dp),
                            )
                        }
                    }

                    Text(
                        text = stringResource(R.string.connect_header_title),
                        style = MaterialTheme.typography.headlineMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        textAlign = TextAlign.Center,
                    )

                    Text(
                        text = stringResource(R.string.connect_header_subtitle),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                }

                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.large,
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainer,
                    ),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(MdSpacing.md),
                        verticalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                        ) {
                            if (isScanning) {
                                LoadingIndicator(modifier = Modifier.size(22.dp))
                            } else {
                                Icon(
                                    imageVector = if (wifiRequired) Icons.Rounded.WifiOff else Icons.Rounded.Wifi,
                                    contentDescription = null,
                                    tint = if (wifiRequired) {
                                        MaterialTheme.colorScheme.error
                                    } else {
                                        MaterialTheme.colorScheme.primary
                                    },
                                    modifier = Modifier.size(22.dp),
                                )
                            }
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = stringResource(R.string.connect_scan_title),
                                    style = MaterialTheme.typography.titleSmall,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                val scanSubtitle = when {
                                    isScanning -> {
                                        val p = scanProgress
                                        if (p?.subnetPrefix != null && p.total > 0) {
                                            val pct = ((p.scanned * 100) / p.total).coerceIn(0, 100)
                                            stringResource(R.string.connect_scan_scanning_subnet, p.subnetPrefix, pct)
                                        } else {
                                            stringResource(R.string.connect_scan_scanning)
                                        }
                                    }
                                    wifiRequired -> stringResource(R.string.connect_scan_wifi_required)
                                    discoveredConsoles.isNotEmpty() -> {
                                        if (discoveredConsoles.size == 1) {
                                            stringResource(R.string.connect_scan_found_one, 1)
                                        } else {
                                            stringResource(R.string.connect_scan_found_many, discoveredConsoles.size)
                                        }
                                    }
                                    scanFinished -> stringResource(R.string.connect_scan_empty)
                                    else -> stringResource(R.string.connect_scan_idle_hint)
                                }
                                Text(
                                    text = scanSubtitle,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            TextButton(
                                onClick = {
                                    if (isScanning) stopNetworkScan() else startNetworkScan()
                                },
                                enabled = !isTesting,
                                shapes = ButtonDefaults.shapes(),
                            ) {
                                Text(
                                    text = stringResource(
                                        if (isScanning) R.string.connect_scan_action_stop else R.string.connect_scan_action_start,
                                    ),
                                )
                            }
                        }

                        AnimatedVisibility(
                            visible = isScanning,
                            enter = PkgStudioMotion.revealEnter(reducedMotion, motionScheme),
                            exit = PkgStudioMotion.revealExit(reducedMotion, motionScheme),
                        ) {
                            val progress = scanProgress
                            if (progress != null && progress.total > 0) {
                                val fraction = (progress.scanned.toFloat() / progress.total.toFloat()).coerceIn(0f, 1f)
                                ExpressiveWavyProgress(
                                    progress = fraction,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            } else {
                                ExpressiveWavyProgress(
                                    progress = null,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        }

                        AnimatedVisibility(
                            visible = discoveredConsoles.isNotEmpty(),
                            enter = PkgStudioMotion.revealEnter(reducedMotion, motionScheme),
                            exit = PkgStudioMotion.revealExit(reducedMotion, motionScheme),
                        ) {
                            Column(verticalArrangement = Arrangement.spacedBy(MdSpacing.xs)) {
                                discoveredConsoles.forEach { console ->
                                    Surface(
                                        onClick = {
                                            host = console.host
                                            name = console.name
                                            portText = console.port.toString()
                                            hostError = null
                                            portError = null
                                            testResult = null
                                            stopNetworkScan()
                                            testAndConnect()
                                        },
                                        enabled = !isTesting,
                                        shape = MaterialTheme.shapes.medium,
                                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(horizontal = MdSpacing.sm, vertical = MdSpacing.sm),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                                        ) {
                                            Icon(
                                                imageVector = Icons.Rounded.Router,
                                                contentDescription = null,
                                                tint = MaterialTheme.colorScheme.primary,
                                            )
                                            Column(modifier = Modifier.weight(1f)) {
                                                Text(
                                                    text = console.name,
                                                    style = MaterialTheme.typography.titleSmall,
                                                    color = MaterialTheme.colorScheme.onSurface,
                                                )
                                                val details = buildList {
                                                    add(
                                                        if (console.port == ConsoleProfile.DEFAULT_PORT) {
                                                            console.host
                                                        } else {
                                                            "${console.host}:${console.port}"
                                                        },
                                                    )
                                                    console.webmanVersion?.takeIf { it.isNotBlank() }?.let { add("webMAN $it") }
                                                    console.cpuTempC?.let { add("${it}°C") }
                                                }.joinToString(" · ")
                                                Text(
                                                    text = details,
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                )
                                            }
                                            Text(
                                                text = stringResource(R.string.connect_scan_item_connect),
                                                style = MaterialTheme.typography.labelLarge,
                                                color = MaterialTheme.colorScheme.primary,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.large,
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainer,
                    ),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(MdSpacing.md),
                        verticalArrangement = Arrangement.spacedBy(MdSpacing.md),
                    ) {
                        OutlinedTextField(
                            value = host,
                            onValueChange = { value ->
                                host = value
                                hostError = null
                                testResult = null
                            },
                            label = { Text(stringResource(R.string.connect_field_ip_label)) },
                            placeholder = { Text(stringResource(R.string.connect_field_ip_placeholder)) },
                            supportingText = {
                                Text(text = hostError ?: stringResource(R.string.connect_field_ip_hint))
                            },
                            isError = hostError != null,
                            singleLine = true,
                            enabled = !isTesting,
                            shape = MaterialTheme.shapes.small,
                            keyboardOptions = KeyboardOptions(
                                keyboardType = KeyboardType.Uri,
                                imeAction = ImeAction.Next,
                            ),
                            modifier = Modifier.fillMaxWidth(),
                        )

                        OutlinedTextField(
                            value = name,
                            onValueChange = { name = it },
                            label = { Text(stringResource(R.string.connect_field_name_label)) },
                            placeholder = { Text(stringResource(R.string.connect_field_name_placeholder)) },
                            supportingText = {
                                Text(stringResource(R.string.connect_field_name_hint))
                            },
                            singleLine = true,
                            enabled = !isTesting,
                            shape = MaterialTheme.shapes.small,
                            keyboardOptions = KeyboardOptions(
                                imeAction = if (showAdvanced) ImeAction.Next else ImeAction.Done,
                            ),
                            keyboardActions = KeyboardActions(
                                onDone = {
                                    if (!isTesting) testAndConnect()
                                },
                            ),
                            modifier = Modifier.fillMaxWidth(),
                        )

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = MdSpacing.minTouchTarget)
                                .clip(MaterialTheme.shapes.small)
                                .clickable(enabled = !isTesting) {
                                    passwordVisible = false
                                    showAdvanced = !showAdvanced
                                }
                                .padding(horizontal = MdSpacing.xs),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = stringResource(R.string.connect_advanced_header),
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                            Icon(
                                imageVector = Icons.Rounded.ExpandMore,
                                contentDescription = stringResource(
                                    if (showAdvanced) R.string.connect_advanced_hide_desc else R.string.connect_advanced_show_desc,
                                ),
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.graphicsLayer {
                                    rotationZ = if (reducedMotion) {
                                        if (showAdvanced) 180f else 0f
                                    } else {
                                        chevronRotation
                                    }
                                },
                            )
                        }

                        AnimatedVisibility(
                            visible = showAdvanced,
                            enter = PkgStudioMotion.revealEnter(reducedMotion, motionScheme),
                            exit = PkgStudioMotion.revealExit(reducedMotion, motionScheme),
                        ) {
                            Column(verticalArrangement = Arrangement.spacedBy(MdSpacing.md)) {
                                OutlinedTextField(
                                    value = portText,
                                    onValueChange = { value ->
                                        portText = value.filter { it.isDigit() }.take(5)
                                        portError = null
                                        testResult = null
                                    },
                                    label = { Text(stringResource(R.string.connect_field_port_label)) },
                                    placeholder = { Text("80") },
                                    supportingText = {
                                        Text(portError ?: stringResource(R.string.connect_field_port_hint))
                                    },
                                    isError = portError != null,
                                    singleLine = true,
                                    enabled = !isTesting,
                                    shape = MaterialTheme.shapes.small,
                                    keyboardOptions = KeyboardOptions(
                                        keyboardType = KeyboardType.Number,
                                        imeAction = ImeAction.Next,
                                    ),
                                    modifier = Modifier.fillMaxWidth(),
                                )

                                OutlinedTextField(
                                    value = adminPassword,
                                    onValueChange = { value ->
                                        adminPassword = value.take(20)
                                        testResult = null
                                    },
                                    label = { Text(stringResource(R.string.connect_field_password_label)) },
                                    supportingText = {
                                        Text(stringResource(R.string.connect_field_password_hint))
                                    },
                                    singleLine = true,
                                    enabled = !isTesting,
                                    shape = MaterialTheme.shapes.small,
                                    visualTransformation = if (passwordVisible) {
                                        VisualTransformation.None
                                    } else {
                                        PasswordVisualTransformation()
                                    },
                                    trailingIcon = {
                                        IconButton(
                                            enabled = !isTesting,
                                            onClick = { passwordVisible = !passwordVisible },
                                            modifier = Modifier.size(MdSpacing.minTouchTarget),
                                        ) {
                                            Icon(
                                                imageVector = if (passwordVisible) {
                                                    Icons.Rounded.VisibilityOff
                                                } else {
                                                    Icons.Rounded.Visibility
                                                },
                                                contentDescription = stringResource(
                                                    if (passwordVisible) R.string.connect_password_hide else R.string.connect_password_show,
                                                ),
                                            )
                                        }
                                    },
                                    keyboardOptions = KeyboardOptions(
                                        keyboardType = KeyboardType.Password,
                                        imeAction = ImeAction.Done,
                                    ),
                                    keyboardActions = KeyboardActions(
                                        onDone = {
                                            if (!isTesting) testAndConnect()
                                        },
                                    ),
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        }
                    }
                }

                AnimatedVisibility(
                    visible = isTesting,
                    enter = PkgStudioMotion.revealEnter(reducedMotion, motionScheme),
                    exit = PkgStudioMotion.revealExit(reducedMotion, motionScheme),
                ) {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = MaterialTheme.shapes.medium,
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                        ),
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(MdSpacing.md),
                            verticalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(MdSpacing.md),
                            ) {
                                ContainedLoadingIndicator()
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = testingStatus.ifBlank { stringResource(R.string.connect_testing_connecting) },
                                        style = MaterialTheme.typography.titleSmall,
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                    Text(
                                        text = stringResource(R.string.connect_testing_sub),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                            ExpressiveWavyProgress(
                                progress = null,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }

                AnimatedVisibility(
                    visible = testResult != null && !isTesting,
                    enter = PkgStudioMotion.revealEnter(reducedMotion, motionScheme),
                    exit = PkgStudioMotion.revealExit(reducedMotion, motionScheme),
                ) {
                    when (val result = testResult) {
                        is ConnectTestResult.Success -> {
                            Card(
                                modifier = Modifier.fillMaxWidth(),
                                shape = MaterialTheme.shapes.medium,
                                colors = CardDefaults.cardColors(
                                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                                ),
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(MdSpacing.md),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.CheckCircle,
                                        contentDescription = stringResource(R.string.connect_result_success_desc),
                                    )
                                    Text(
                                        text = result.message,
                                        style = MaterialTheme.typography.bodyMedium,
                                    )
                                }
                            }
                        }

                        is ConnectTestResult.Error -> {
                            Card(
                                modifier = Modifier.fillMaxWidth(),
                                shape = MaterialTheme.shapes.medium,
                                colors = CardDefaults.cardColors(
                                    containerColor = MaterialTheme.colorScheme.errorContainer,
                                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                                ),
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(MdSpacing.md),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.WifiOff,
                                        contentDescription = stringResource(R.string.connect_result_error_desc),
                                    )
                                    Text(
                                        text = result.message,
                                        style = MaterialTheme.typography.bodyMedium,
                                    )
                                }
                            }
                        }

                        null -> Unit
                    }
                }

                Button(
                    onClick = ::testAndConnect,
                    enabled = !isTesting && host.isNotBlank(),
                    shapes = ButtonDefaults.shapes(),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 52.dp),
                ) {
                    if (isTesting) {
                        LoadingIndicator(
                            modifier = Modifier.size(22.dp),
                            color = MaterialTheme.colorScheme.onPrimary,
                        )
                        Spacer(modifier = Modifier.width(MdSpacing.sm))
                        Text(text = stringResource(R.string.connect_btn_testing))
                    } else {
                        Text(
                            text = stringResource(
                                if (testResult is ConnectTestResult.Error) {
                                    R.string.connect_btn_retry
                                } else {
                                    R.string.connect_btn_test_connect
                                },
                            ),
                        )
                    }
                }

                if ((isEditing || testResult is ConnectTestResult.Error) && !isTesting) {
                    TextButton(
                        onClick = ::saveWithoutTesting,
                        enabled = host.isNotBlank(),
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier.heightIn(min = MdSpacing.minTouchTarget),
                    ) {
                        Text(text = stringResource(R.string.connect_btn_save_offline))
                    }
                }
            }
        }
    }
}

private fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.takeUnless { it === this }?.findActivity()
    else -> null
}

private data class SecureWindowState(var references: Int, val wasSecure: Boolean)
private val secureWindows = mutableMapOf<Window, SecureWindowState>()

@Composable
private fun SecureScreenFlagEffect(enabled: Boolean) {
    val window = LocalContext.current.findActivity()?.window
    DisposableEffect(window, enabled) {
        if (!enabled || window == null) return@DisposableEffect onDispose {}

        val state = secureWindows.getOrPut(window) {
            val wasSecure = window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            SecureWindowState(references = 0, wasSecure = wasSecure)
        }
        state.references++

        onDispose {
            state.references--
            if (state.references == 0) {
                secureWindows.remove(window)
                if (!state.wasSecure) window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            }
        }
    }
}

@Composable
private fun HideSensitiveOnBackgroundEffect(onHide: () -> Unit) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val currentOnHide = rememberUpdatedState(onHide)
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) currentOnHide.value()
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            currentOnHide.value()
        }
    }
}
