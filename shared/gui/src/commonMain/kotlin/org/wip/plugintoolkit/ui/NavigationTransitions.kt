package org.wip.plugintoolkit.ui

import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.navigation3.runtime.NavEntry
import androidx.navigation3.scene.Scene

/**
 * Standard smooth desktop transition (100ms crossfade with incoming content on top).
 */
fun <T : Any> desktopNavTransitionSpec(): AnimatedContentTransitionScope<Scene<T>>.() -> ContentTransform = {
    ContentTransform(
        targetContentEnter = fadeIn(animationSpec = tween(100)),
        initialContentExit = fadeOut(animationSpec = tween(100)),
        targetContentZIndex = 1f
    )
}

/**
 * Composable container color provider matching the standard detail-pane background surface
 * ([MaterialTheme.colorScheme.surfaceContainerLowest]), evaluated dynamically inside [opaqueNavEntry].
 */
val detailPaneSurfaceColor: @Composable () -> Color = {
    MaterialTheme.colorScheme.surfaceContainerLowest
}

/**
 * Creates a [NavEntry] with an opaque background to prevent visual bleed-through and ghosting.
 * Defaults to [MaterialTheme.colorScheme.surface] (matching the content canvas tray), and accepts
 * a composable [containerColor] provider evaluated inside the entry's composition so nested routes
 * inside rounded detail panes stay reactive to live theme changes even when Navigation 3 caches
 * the [NavEntry].
 */
fun <T : Any> opaqueNavEntry(
    key: T,
    containerColor: @Composable () -> Color = { MaterialTheme.colorScheme.surface },
    content: @Composable () -> Unit
): NavEntry<T> = NavEntry(key) {
    Surface(
        modifier = Modifier.fillMaxSize(),
        color = containerColor()
    ) {
        content()
    }
}
