package org.wip.plugintoolkit.features.flows.ui

import androidx.compose.ui.platform.Clipboard

internal expect suspend fun readClipboardText(clipboard: Clipboard): String?
