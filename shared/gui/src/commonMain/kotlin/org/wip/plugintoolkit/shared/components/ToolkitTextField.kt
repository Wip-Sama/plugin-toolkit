package org.wip.plugintoolkit.shared.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicSecureTextField
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActionScope
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.KeyboardActionHandler
import androidx.compose.foundation.text.input.TextFieldDecorator
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.TextFieldColors
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.flow.distinctUntilChanged
import org.wip.plugintoolkit.core.theme.ToolkitTheme

@Composable
fun ToolkitTextField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    label: @Composable (() -> Unit)? = null,
    placeholder: @Composable (() -> Unit)? = null,
    singleLine: Boolean = true,
    enabled: Boolean = true,
    readOnly: Boolean = false,
    isError: Boolean = false,
    textStyle: TextStyle = MaterialTheme.typography.bodyMedium,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
    isSecret: Boolean = false,
    leadingIcon: @Composable (() -> Unit)? = null,
    trailingIcon: @Composable (() -> Unit)? = null,
    supportingText: @Composable (() -> Unit)? = null,
    shape: Shape = RoundedCornerShape(ToolkitTheme.dimensions.textFieldCornerRadius),
    colors: TextFieldColors = OutlinedTextFieldDefaults.colors(
        focusedBorderColor = MaterialTheme.colorScheme.primary,
        unfocusedBorderColor = MaterialTheme.colorScheme.outline.copy(alpha = ToolkitTheme.opacity.textFieldUnfocusedBorder),
        unfocusedContainerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = ToolkitTheme.opacity.textFieldContainer),
        focusedContainerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = ToolkitTheme.opacity.textFieldContainer),
        errorBorderColor = MaterialTheme.colorScheme.error,
        errorContainerColor = MaterialTheme.colorScheme.errorContainer.copy(alpha = ToolkitTheme.opacity.textFieldContainer),
        errorLabelColor = MaterialTheme.colorScheme.error,
        errorSupportingTextColor = MaterialTheme.colorScheme.error
    ),
    compact: Boolean = false
) {
    val textFieldState = rememberTextFieldState(initialText = value)
    val currentValue by rememberUpdatedState(value)
    val currentOnValueChange by rememberUpdatedState(onValueChange)

    LaunchedEffect(value) {
        if (textFieldState.text.toString() != value) {
            textFieldState.setTextAndPlaceCursorAtEnd(value)
        }
    }

    LaunchedEffect(textFieldState) {
        snapshotFlow { textFieldState.text.toString() }
            .distinctUntilChanged()
            .collect { newText ->
                if (newText != currentValue) {
                    currentOnValueChange(newText)
                }
            }
    }

    val keyboardActionHandler: KeyboardActionHandler? = remember(keyboardActions) {
        if (keyboardActions == KeyboardActions.Default) {
            null
        } else {
            KeyboardActionHandler { performDefaultAction ->
                val scope = object : KeyboardActionScope {
                    override fun defaultKeyboardAction(imeAction: ImeAction) {
                        performDefaultAction()
                    }
                }
                val done = keyboardActions.onDone
                val go = keyboardActions.onGo
                val next = keyboardActions.onNext
                val search = keyboardActions.onSearch
                val send = keyboardActions.onSend
                when {
                    done != null -> done.invoke(scope)
                    go != null -> go.invoke(scope)
                    next != null -> next.invoke(scope)
                    search != null -> search.invoke(scope)
                    send != null -> send.invoke(scope)
                    else -> performDefaultAction()
                }
            }
        }
    }

    if (compact) {
        var isFocused by remember { mutableStateOf(false) }
        val borderColor = when {
            isError -> MaterialTheme.colorScheme.error
            isFocused -> MaterialTheme.colorScheme.primary
            else -> MaterialTheme.colorScheme.outline.copy(alpha = ToolkitTheme.opacity.textFieldUnfocusedBorder)
        }
        val containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = ToolkitTheme.opacity.textFieldContainer)
        val textColor = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurface.copy(alpha = ToolkitTheme.opacity.disabled)

        val compactModifier = modifier
            .height(ToolkitTheme.dimensions.textFieldHeightCompact)
            .onFocusChanged { isFocused = it.isFocused }
            .background(containerColor, shape)
            .border(
                BorderStroke(ToolkitTheme.dimensions.strokeWidthThin, borderColor),
                shape
            )
            .padding(horizontal = ToolkitTheme.spacing.small, vertical = ToolkitTheme.spacing.none)

        val compactTextStyle = MaterialTheme.typography.bodySmall.copy(
            color = textColor,
            fontSize = 11.sp,
            lineHeight = 13.sp
        )

        val compactDecorator = TextFieldDecorator { innerTextField ->
            Row(
                modifier = Modifier.fillMaxSize(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (leadingIcon != null) {
                    leadingIcon()
                    Spacer(modifier = Modifier.width(ToolkitTheme.spacing.extraSmall))
                }
                Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                    if (textFieldState.text.isEmpty() && placeholder != null) {
                        CompositionLocalProvider(
                            LocalTextStyle provides MaterialTheme.typography.bodySmall.copy(
                                fontSize = 11.sp,
                                lineHeight = 13.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = ToolkitTheme.opacity.disabled)
                            )
                        ) {
                            placeholder()
                        }
                    }
                    innerTextField()
                }
                if (trailingIcon != null) {
                    Spacer(modifier = Modifier.width(ToolkitTheme.spacing.extraSmall))
                    trailingIcon()
                }
            }
        }

        if (isSecret) {
            BasicSecureTextField(
                state = textFieldState,
                modifier = compactModifier,
                enabled = enabled,
                readOnly = readOnly,
                textStyle = compactTextStyle,
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                keyboardOptions = keyboardOptions,
                onKeyboardAction = keyboardActionHandler,
                textObfuscationMode = TextObfuscationMode.Hidden,
                decorator = compactDecorator
            )
        } else {
            BasicTextField(
                state = textFieldState,
                modifier = compactModifier,
                enabled = enabled,
                readOnly = readOnly,
                lineLimits = if (singleLine) TextFieldLineLimits.SingleLine else TextFieldLineLimits.MultiLine(),
                textStyle = compactTextStyle,
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                keyboardOptions = keyboardOptions,
                onKeyboardAction = keyboardActionHandler,
                decorator = compactDecorator
            )
        }
    } else if (isSecret && !readOnly) {
        OutlinedSecureTextField(
            state = textFieldState,
            modifier = modifier,
            label = label?.let { { it() } },
            placeholder = placeholder,
            enabled = enabled,
            isError = isError,
            textStyle = textStyle,
            keyboardOptions = keyboardOptions,
            onKeyboardAction = keyboardActionHandler,
            textObfuscationMode = TextObfuscationMode.Hidden,
            leadingIcon = leadingIcon,
            trailingIcon = trailingIcon,
            supportingText = supportingText,
            shape = shape,
            colors = colors
        )
    } else {
        OutlinedTextField(
            state = textFieldState,
            modifier = modifier,
            label = label?.let { { it() } },
            placeholder = placeholder,
            lineLimits = if (singleLine) TextFieldLineLimits.SingleLine else TextFieldLineLimits.MultiLine(),
            enabled = enabled,
            readOnly = readOnly,
            isError = isError,
            textStyle = textStyle,
            keyboardOptions = keyboardOptions,
            onKeyboardAction = keyboardActionHandler,
            leadingIcon = leadingIcon,
            trailingIcon = trailingIcon,
            supportingText = supportingText,
            shape = shape,
            colors = colors
        )
    }
}
