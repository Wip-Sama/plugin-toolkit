package org.wip.plugintoolkit.core.ui

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.wip.plugintoolkit.api.Release
import org.wip.plugintoolkit.core.model.LocalizedString

class DialogService {
    private val _dialogState = MutableStateFlow<DialogData?>(null)
    val dialogState: StateFlow<DialogData?> = _dialogState.asStateFlow()

    fun showConfirmation(title: String, message: String, onConfirm: () -> Unit) {
        showConfirmation(
            title = LocalizedString.Raw(title),
            message = LocalizedString.Raw(message),
            onConfirm = onConfirm
        )
    }

    fun showConfirmation(title: LocalizedString, message: LocalizedString, onConfirm: () -> Unit) {
        _dialogState.value = DialogData.Confirmation(title, message, onConfirm)
    }

    fun showLocationPicker(
        title: String,
        folders: List<String>,
        onSelected: (String) -> Unit,
        onDismiss: () -> Unit = {}
    ) {
        _dialogState.value = DialogData.LocationPicker(title, folders, onSelected, onDismiss)
    }

    fun showWarning(title: String, message: String, onConfirm: () -> Unit) {
        showWarning(
            title = LocalizedString.Raw(title),
            message = LocalizedString.Raw(message),
            onConfirm = onConfirm
        )
    }

    fun showWarning(title: LocalizedString, message: LocalizedString, onConfirm: () -> Unit) {
        _dialogState.value = DialogData.Warning(title, message, onConfirm)
    }

    fun showChangelog(pluginName: String, versions: List<Release>) {
        _dialogState.value = DialogData.Changelog(pluginName, versions)
    }

    fun dismiss() {
        _dialogState.value = null
    }
}

sealed class DialogData {
    data class Confirmation(
        val title: LocalizedString,
        val message: LocalizedString,
        val onConfirm: () -> Unit
    ) : DialogData()

    data class Warning(
        val title: LocalizedString,
        val message: LocalizedString,
        val onConfirm: () -> Unit
    ) : DialogData()

    data class LocationPicker(
        val title: String,
        val folders: List<String>,
        val onSelected: (String) -> Unit,
        val onDismiss: () -> Unit = {}
    ) : DialogData()

    data class Changelog(val pluginName: String, val versions: List<Release>) : DialogData()
}
