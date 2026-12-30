package org.wip.plugintoolkit.features.flows.ui

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.platform.Clipboard
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable

@OptIn(ExperimentalComposeUiApi::class)
internal actual suspend fun readClipboardText(clipboard: Clipboard): String? {
    val transferable = clipboard.getClipEntry()?.nativeClipEntry as? Transferable ?: return null
    if (!transferable.isDataFlavorSupported(DataFlavor.stringFlavor)) return null
    return runCatching {
        transferable.getTransferData(DataFlavor.stringFlavor) as? String
    }.getOrNull()
}
