package com.drfxai.maximus.desktop.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import com.example.ui.theme.AppTheme

/**
 * A modal layer over the whole window, in place of the Android Dialog / ModalBottomSheet: a dimmed scrim that closes
 * it on click or Esc, and the content animated in the Android way. [Kind.DIALOG] fades and scales in from 92 % (the
 * Material dialog); [Kind.SHEET] slides up from the bottom edge (the bottom sheet). The content takes its own clicks.
 */
enum class OverlayKind { DIALOG, SHEET }

@Composable
fun ModalOverlay(
    visible: Boolean,
    onDismiss: () -> Unit,
    kind: OverlayKind = OverlayKind.DIALOG,
    dismissOnScrim: Boolean = true,
    content: @Composable BoxScope.() -> Unit,
) {
    val dark = AppTheme.colors.isDark
    AnimatedVisibility(visible, enter = fadeIn(tween(220)), exit = fadeOut(tween(180))) {
        val focus = remember { FocusRequester() }
        LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
        Box(
            Modifier.fillMaxSize()
                .background(Color.Black.copy(alpha = if (dark) 0.6f else 0.35f))
                .clickable(remember { MutableInteractionSource() }, indication = null) { if (dismissOnScrim) onDismiss() }
                .focusRequester(focus).focusable()
                .onPreviewKeyEvent { if (it.type == KeyEventType.KeyDown && it.key == Key.Escape) { onDismiss(); true } else false },
            contentAlignment = if (kind == OverlayKind.SHEET) Alignment.BottomCenter else Alignment.Center
        ) {
            val enter = if (kind == OverlayKind.SHEET) slideInVertically(tween(320, easing = FastOutSlowInEasing)) { it }
                else scaleIn(tween(260, easing = FastOutSlowInEasing), initialScale = 0.92f) + fadeIn(tween(220))
            val exit = if (kind == OverlayKind.SHEET) slideOutVertically(tween(240)) { it } else scaleOut(tween(180), targetScale = 0.95f) + fadeOut(tween(160))
            // Clicks inside the content never reach the scrim.
            androidx.compose.animation.AnimatedVisibility(visibleState = remember { androidx.compose.animation.core.MutableTransitionState(false) }.apply { targetState = true },
                enter = enter, exit = exit) {
                Box(Modifier.clickable(remember { MutableInteractionSource() }, indication = null) {}, content = content)
            }
        }
    }
}
