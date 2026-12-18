package dev.celldroid.kit.ui.components

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.rememberTransition
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import dev.celldroid.kit.R
import dev.celldroid.kit.ui.theme.PkgStudioMotion
import dev.celldroid.kit.ui.theme.rememberReducedMotion
import java.util.concurrent.atomic.AtomicLong

private val nextModalDialogId = AtomicLong(0L)

@Stable
class CellDroidModalOverlayHost {
    internal val entries = mutableStateListOf<ModalOverlayEntry>()

    internal fun contains(id: String): Boolean = entries.any { it.id == id }

    internal fun upsert(
        id: String,
        visible: Boolean,
        dismissOnClickOutside: Boolean,
        onDismissRequest: () -> Unit,
        modifier: Modifier,
        icon: (@Composable () -> Unit)?,
        title: (@Composable () -> Unit)?,
        text: (@Composable () -> Unit)?,
        dismissButton: (@Composable () -> Unit)?,
        confirmButton: @Composable () -> Unit,
    ) {
        val existing = entries.firstOrNull { it.id == id }
        if (existing != null) {
            existing.visible = visible
            existing.dismissOnClickOutside = dismissOnClickOutside
            existing.onDismissRequest = onDismissRequest
            existing.modifier = modifier
            existing.icon = icon
            existing.title = title
            existing.text = text
            existing.dismissButton = dismissButton
            existing.confirmButton = confirmButton
        } else if (visible) {
            entries += ModalOverlayEntry(
                id = id,
                visible = true,
                dismissOnClickOutside = dismissOnClickOutside,
                onDismissRequest = onDismissRequest,
                modifier = modifier,
                icon = icon,
                title = title,
                text = text,
                dismissButton = dismissButton,
                confirmButton = confirmButton,
            )
        }
    }

    internal fun remove(id: String) {
        entries.removeAll { it.id == id }
    }
}

internal class ModalOverlayEntry(
    val id: String,
    visible: Boolean,
    dismissOnClickOutside: Boolean,
    onDismissRequest: () -> Unit,
    modifier: Modifier,
    icon: (@Composable () -> Unit)?,
    title: (@Composable () -> Unit)?,
    text: (@Composable () -> Unit)?,
    dismissButton: (@Composable () -> Unit)?,
    confirmButton: @Composable () -> Unit,
) {
    var visible by mutableStateOf(visible)
    var dismissOnClickOutside by mutableStateOf(dismissOnClickOutside)
    var onDismissRequest by mutableStateOf(onDismissRequest)
    var modifier by mutableStateOf(modifier)
    var icon by mutableStateOf(icon)
    var title by mutableStateOf(title)
    var text by mutableStateOf(text)
    var dismissButton by mutableStateOf(dismissButton)
    var confirmButton by mutableStateOf(confirmButton)
}

val LocalModalOverlayHost = staticCompositionLocalOf<CellDroidModalOverlayHost?> { null }

/**
 * Renderiza os diálogos ativos na própria árvore Compose da Activity, evitando a latência
 * de criação de janela Android separada e iniciando o zoom no primeiro frame.
 */
@Composable
fun CellDroidModalOverlayLayer(
    host: CellDroidModalOverlayHost,
    modifier: Modifier = Modifier,
) {
    if (host.entries.isEmpty()) return
    Box(modifier = modifier.fillMaxSize()) {
        host.entries.forEach { entry ->
            key(entry.id) {
                ModalOverlayDialogItem(host = host, entry = entry)
            }
        }
    }
}

@Composable
private fun ModalOverlayDialogItem(
    host: CellDroidModalOverlayHost,
    entry: ModalOverlayEntry,
) {
    val reducedMotion = rememberReducedMotion()
    val transitionState = remember(entry.id) { MutableTransitionState(false) }
    transitionState.targetState = entry.visible

    BackHandler(enabled = entry.visible) {
        entry.onDismissRequest()
    }

    LaunchedEffect(
        entry.id,
        entry.visible,
        transitionState.currentState,
        transitionState.isIdle,
    ) {
        if (!entry.visible && !transitionState.currentState && transitionState.isIdle) {
            host.remove(entry.id)
        }
    }

    CellDroidDialogOverlayContent(
        transitionState = transitionState,
        reducedMotion = reducedMotion,
        dismissOnClickOutside = entry.dismissOnClickOutside,
        onDismissRequest = entry.onDismissRequest,
        modifier = entry.modifier,
        icon = entry.icon,
        title = entry.title,
        text = entry.text,
        dismissButton = entry.dismissButton,
        confirmButton = entry.confirmButton,
    )
}

/**
 * Mantém o último valor não nulo exibido em um diálogo enquanto ele anima o fade-out,
 * evitando que o conteúdo pisque vazio antes do fechamento completo.
 */
@Composable
fun <T : Any> rememberHeldValue(visible: Boolean, value: T?): T? {
    val holder = remember { HeldDialogValue<T>() }
    if (visible && value != null) {
        holder.value = value
    }
    return if (visible) value else holder.value
}

private class HeldDialogValue<T : Any> {
    var value: T? = null
}

/**
 * Diálogo Material 3 com entrada aumentativa (scale-in) e saída com fade-out completo.
 * Por padrão usa a camada in-tree [LocalModalOverlayHost] para abrir no frame 1; quando
 * exibido acima de uma ModalBottomSheet, passe `useWindowDialog = true`.
 */
@Composable
fun CellDroidAnimatedDialog(
    visible: Boolean,
    onDismissRequest: () -> Unit,
    confirmButton: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    dismissButton: (@Composable () -> Unit)? = null,
    icon: (@Composable () -> Unit)? = null,
    title: (@Composable () -> Unit)? = null,
    text: (@Composable () -> Unit)? = null,
    dismissOnClickOutside: Boolean = true,
    useWindowDialog: Boolean = false,
) {
    val overlayHost = if (useWindowDialog) null else LocalModalOverlayHost.current
    if (overlayHost != null) {
        val entryId = remember { "cdk_dlg_${nextModalDialogId.incrementAndGet()}" }
        SideEffect {
            if (visible || overlayHost.contains(entryId)) {
                overlayHost.upsert(
                    id = entryId,
                    visible = visible,
                    dismissOnClickOutside = dismissOnClickOutside,
                    onDismissRequest = onDismissRequest,
                    modifier = modifier,
                    icon = icon,
                    title = title,
                    text = text,
                    dismissButton = dismissButton,
                    confirmButton = confirmButton,
                )
            }
        }
        DisposableEffect(overlayHost, entryId) {
            onDispose {
                overlayHost.remove(entryId)
            }
        }
        return
    }

    val reducedMotion = rememberReducedMotion()
    val transitionState = remember { MutableTransitionState(false) }
    transitionState.targetState = visible

    if (!visible && !transitionState.currentState && transitionState.isIdle) {
        return
    }

    Dialog(
        onDismissRequest = onDismissRequest,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
            dismissOnClickOutside = false,
        ),
    ) {
        val dialogWindow = (LocalView.current.parent as? DialogWindowProvider)?.window
        SideEffect {
            dialogWindow?.apply {
                setDimAmount(0f)
                setWindowAnimations(0)
            }
        }

        CellDroidDialogOverlayContent(
            transitionState = transitionState,
            reducedMotion = reducedMotion,
            dismissOnClickOutside = dismissOnClickOutside,
            onDismissRequest = onDismissRequest,
            modifier = modifier,
            icon = icon,
            title = title,
            text = text,
            dismissButton = dismissButton,
            confirmButton = confirmButton,
        )
    }
}

@Composable
private fun CellDroidDialogOverlayContent(
    transitionState: MutableTransitionState<Boolean>,
    reducedMotion: Boolean,
    dismissOnClickOutside: Boolean,
    onDismissRequest: () -> Unit,
    modifier: Modifier,
    icon: (@Composable () -> Unit)?,
    title: (@Composable () -> Unit)?,
    text: (@Composable () -> Unit)?,
    dismissButton: (@Composable () -> Unit)?,
    confirmButton: @Composable () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val transition = rememberTransition(transitionState, label = "cellDroidDialog")
    val scrimInteraction = remember { MutableInteractionSource() }
    val closeLabel = stringResource(R.string.action_close)

    Box(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center,
    ) {
        transition.AnimatedVisibility(
            visible = { it },
            enter = PkgStudioMotion.dialogScrimEnter(reducedMotion),
            exit = PkgStudioMotion.dialogScrimExit(reducedMotion),
            modifier = Modifier.fillMaxSize(),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.52f))
                    .clickable(
                        interactionSource = scrimInteraction,
                        indication = null,
                        onClickLabel = if (dismissOnClickOutside) closeLabel else null,
                    ) {
                        if (dismissOnClickOutside) {
                            onDismissRequest()
                        }
                    }
                    .clearAndSetSemantics {
                        if (dismissOnClickOutside) {
                            onClick(label = closeLabel) {
                                onDismissRequest()
                                true
                            }
                        }
                    },
            )
        }

        transition.AnimatedVisibility(
            visible = { it },
            enter = PkgStudioMotion.dialogEnter(reducedMotion),
            exit = PkgStudioMotion.dialogExit(reducedMotion),
        ) {
            Surface(
                shape = RoundedCornerShape(28.dp),
                color = scheme.surfaceContainerHigh,
                contentColor = scheme.onSurface,
                tonalElevation = 6.dp,
                shadowElevation = 8.dp,
                modifier = modifier
                    .systemBarsPadding()
                    .imePadding()
                    .padding(horizontal = 24.dp, vertical = 16.dp)
                    .widthIn(min = 280.dp, max = 560.dp)
                    .pointerInput(Unit) {},
            ) {
                Column(modifier = Modifier.padding(24.dp)) {
                    if (icon != null) {
                        Box(
                            modifier = Modifier.fillMaxWidth(),
                            contentAlignment = Alignment.Center,
                        ) {
                            CompositionLocalProvider(LocalContentColor provides scheme.secondary) {
                                icon()
                            }
                        }
                        Spacer(modifier = Modifier.height(16.dp))
                    }

                    if (title != null) {
                        CompositionLocalProvider(LocalContentColor provides scheme.onSurface) {
                            ProvideTextStyle(MaterialTheme.typography.headlineSmall) {
                                Box(
                                    modifier = Modifier.fillMaxWidth(),
                                    contentAlignment = if (icon != null) Alignment.Center else Alignment.CenterStart,
                                ) {
                                    title()
                                }
                            }
                        }
                        Spacer(modifier = Modifier.height(16.dp))
                    }

                    if (text != null) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f, fill = false)
                                .verticalScroll(rememberScrollState()),
                        ) {
                            CompositionLocalProvider(LocalContentColor provides scheme.onSurfaceVariant) {
                                ProvideTextStyle(MaterialTheme.typography.bodyMedium) {
                                    text()
                                }
                            }
                        }
                        Spacer(modifier = Modifier.height(24.dp))
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        dismissButton?.invoke()
                        confirmButton()
                    }
                }
            }
        }
    }
}
