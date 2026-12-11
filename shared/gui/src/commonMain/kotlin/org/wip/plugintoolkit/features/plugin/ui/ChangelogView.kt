package org.wip.plugintoolkit.features.plugin.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SecondaryScrollableTabRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRowDefaults
import androidx.compose.material3.TabRowDefaults.tabIndicatorOffset
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import org.jetbrains.compose.resources.stringResource
import org.wip.plugintoolkit.api.Release
import org.wip.plugintoolkit.core.theme.ToolkitTheme
import org.wip.plugintoolkit.core.ui.MarkdownText
import org.wip.plugintoolkit.core.utils.PlatformVerticalScrollbar
import org.wip.plugintoolkit.shared.components.ToolkitCard
import org.wip.plugintoolkit.shared.components.ToolkitTooltipBox
import org.wip.plugintoolkit.shared.components.menu.ToolkitDropdownMenu
import org.wip.plugintoolkit.shared.components.menu.ToolkitDropdownMenuItem
import plugintoolkit.composeapp.generated.resources.Res
import plugintoolkit.composeapp.generated.resources.action_close
import plugintoolkit.composeapp.generated.resources.changelog_filter_all
import plugintoolkit.composeapp.generated.resources.changelog_filter_general
import plugintoolkit.composeapp.generated.resources.changelog_filter_major
import plugintoolkit.composeapp.generated.resources.changelog_filter_minor
import plugintoolkit.composeapp.generated.resources.changelog_filter_patch
import plugintoolkit.composeapp.generated.resources.changelog_filter_reset
import plugintoolkit.composeapp.generated.resources.changelog_title_prefix
import plugintoolkit.composeapp.generated.resources.changelog_version_title

/**
 * Parsed semantic version segments for cascading Major / Minor / Patch filtering.
 */
internal data class SemverParts(
    val major: String,
    val minor: String?,
    val patch: String?
)

/**
 * Parses a version string (with optional leading `v`) into major, minor, and patch segments.
 */
internal fun parseSemverParts(version: String): SemverParts {
    val clean = version.trim().removePrefix("v").removePrefix("V")
    val parts = clean.split(".", limit = 3)
    return SemverParts(
        major = parts.getOrNull(0).orEmpty(),
        minor = parts.getOrNull(1),
        patch = parts.getOrNull(2)
    )
}

/**
 * State for the three cascading changelog version dropdowns (Major, Minor, Patch).
 * A `null` value for any segment represents "All".
 */
internal data class ChangelogVersionFilterState(
    val selectedMajor: String? = null,
    val selectedMinor: String? = null,
    val selectedPatch: String? = null
) {
    val hasActiveFilter: Boolean
        get() = selectedMajor != null || selectedMinor != null || selectedPatch != null

    fun selectMajor(major: String?): ChangelogVersionFilterState =
        if (major == selectedMajor) this
        else ChangelogVersionFilterState(selectedMajor = major, selectedMinor = null, selectedPatch = null)

    fun selectMinor(major: String, minor: String): ChangelogVersionFilterState =
        ChangelogVersionFilterState(selectedMajor = major, selectedMinor = minor, selectedPatch = null)

    fun clearMinor(): ChangelogVersionFilterState =
        copy(selectedMinor = null, selectedPatch = null)

    fun selectPatch(parts: SemverParts): ChangelogVersionFilterState =
        ChangelogVersionFilterState(
            selectedMajor = parts.major.ifEmpty { null },
            selectedMinor = parts.minor,
            selectedPatch = parts.patch
        )

    fun clearPatch(): ChangelogVersionFilterState =
        copy(selectedPatch = null)
}

/**
 * Filters [versions] according to the active Major / Minor / Patch selections in [filter].
 */
internal fun filterReleasesByVersion(
    versions: List<Release>,
    filter: ChangelogVersionFilterState
): List<Release> {
    if (!filter.hasActiveFilter) return versions
    return versions.filter { release ->
        val parts = parseSemverParts(release.version)
        val matchesMajor = filter.selectedMajor == null || parts.major == filter.selectedMajor
        val matchesMinor = filter.selectedMinor == null || parts.minor == filter.selectedMinor
        val matchesPatch = filter.selectedPatch == null || parts.patch == filter.selectedPatch
        matchesMajor && matchesMinor && matchesPatch
    }
}

private const val DROPDOWN_CHEVRON_EXPANDED_DEGREES = 180f
private const val DROPDOWN_CHEVRON_COLLAPSED_DEGREES = 0f

@Composable
fun ChangelogView(
    pluginName: String,
    versions: List<Release>,
    onClose: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(ToolkitTheme.spacing.large),
        verticalArrangement = Arrangement.spacedBy(ToolkitTheme.spacing.medium)
    ) {
        // Header matching UpdateDialog
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Surface(
                modifier = Modifier.size(ToolkitTheme.dimensions.updateIconContainerSize),
                shape = ToolkitTheme.shapes.large,
                color = MaterialTheme.colorScheme.primaryContainer
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        Icons.Default.History,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.size(ToolkitTheme.dimensions.iconMediumLarge)
                    )
                }
            }

            Spacer(modifier = Modifier.width(ToolkitTheme.spacing.medium))

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(Res.string.changelog_title_prefix, pluginName),
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    fontWeight = FontWeight.Bold
                )
                versions.firstOrNull()?.let { latest ->
                    Spacer(modifier = Modifier.height(ToolkitTheme.spacing.extraSmall))
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(ToolkitTheme.spacing.small)
                    ) {
                        Text(
                            text = stringResource(Res.string.changelog_version_title, latest.version),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.primary,
                            fontWeight = FontWeight.SemiBold
                        )
                        if (latest.date.isNotBlank()) {
                            Surface(
                                color = MaterialTheme.colorScheme.secondaryContainer,
                                shape = ToolkitTheme.shapes.small
                            ) {
                                Text(
                                    text = latest.date,
                                    modifier = Modifier.padding(
                                        horizontal = ToolkitTheme.spacing.small,
                                        vertical = ToolkitTheme.spacing.extraSmall
                                    ),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }
                    }
                }
            }

            val closeLabel = stringResource(Res.string.action_close)
            ToolkitTooltipBox(tooltip = closeLabel) {
                IconButton(onClick = onClose) {
                    Icon(
                        Icons.Default.Close,
                        contentDescription = closeLabel,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        // Tonal well containing filters & changelog release cards
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            shape = ToolkitTheme.shapes.large,
            color = MaterialTheme.colorScheme.surfaceContainerLowest
        ) {
            ChangelogContent(
                versions = versions,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(top = ToolkitTheme.spacing.small),
                showLevelFilter = true
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun ChangelogContent(
    versions: List<Release>,
    modifier: Modifier = Modifier,
    showLevelFilter: Boolean = true,
    useCards: Boolean = true,
    showVersionHeader: Boolean = true
) {
    var versionFilter by remember(versions) { mutableStateOf(ChangelogVersionFilterState()) }
    var selectedCategory by remember { mutableStateOf("General") }

    val parsedVersions = remember(versions) {
        versions.map { it to parseSemverParts(it.version) }
    }
    val availableMajors = remember(parsedVersions) {
        parsedVersions.mapNotNull { (_, parts) -> parts.major.ifEmpty { null } }.distinct()
    }
    val availableMinors = remember(parsedVersions, versionFilter.selectedMajor) {
        parsedVersions
            .filter { (_, parts) ->
                (versionFilter.selectedMajor == null || parts.major == versionFilter.selectedMajor) &&
                    parts.minor != null
            }
            .map { (_, parts) -> parts.major to parts.minor!! }
            .distinct()
    }
    val availablePatches = remember(parsedVersions, versionFilter.selectedMajor, versionFilter.selectedMinor) {
        parsedVersions
            .filter { (_, parts) ->
                (versionFilter.selectedMajor == null || parts.major == versionFilter.selectedMajor) &&
                    (versionFilter.selectedMinor == null || parts.minor == versionFilter.selectedMinor) &&
                    parts.patch != null
            }
    }

    val filteredByLevel = remember(versions, versionFilter) {
        filterReleasesByVersion(versions, versionFilter)
    }

    // Category Logic
    val allCategories = remember(filteredByLevel) {
        val cats = mutableSetOf<String>()
        filteredByLevel.forEach { v -> cats.addAll(v.categories.keys) }
        listOf("General") + cats.toList().sorted()
    }

    if (selectedCategory !in allCategories) {
        selectedCategory = "General"
    }

    val shouldShowLevelFilter = showLevelFilter && versions.size > 1
    val shouldShowCategoryFilter = allCategories.size > 1

    val allLabel = stringResource(Res.string.changelog_filter_all)

    Column(modifier = modifier) {
        if (shouldShowLevelFilter || shouldShowCategoryFilter) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = ToolkitTheme.spacing.extraSmall)
            ) {
                if (shouldShowLevelFilter) {
                    FlowRow(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = ToolkitTheme.spacing.medium),
                        horizontalArrangement = Arrangement.spacedBy(ToolkitTheme.spacing.small),
                        verticalArrangement = Arrangement.spacedBy(ToolkitTheme.spacing.small),
                        itemVerticalAlignment = Alignment.CenterVertically
                    ) {
                        VersionFilterDropdown(
                            label = stringResource(Res.string.changelog_filter_major),
                            selectedText = versionFilter.selectedMajor?.let { "v$it" } ?: allLabel,
                            isActive = versionFilter.selectedMajor != null,
                            enabled = availableMajors.isNotEmpty(),
                            options = listOf(allLabel to null) + availableMajors.map { major -> "v$major" to major },
                            onSelect = { selected ->
                                versionFilter = versionFilter.selectMajor(selected)
                            }
                        )

                        VersionFilterDropdown(
                            label = stringResource(Res.string.changelog_filter_minor),
                            selectedText = if (versionFilter.selectedMajor != null && versionFilter.selectedMinor != null) {
                                "v${versionFilter.selectedMajor}.${versionFilter.selectedMinor}"
                            } else {
                                allLabel
                            },
                            isActive = versionFilter.selectedMinor != null,
                            enabled = availableMinors.isNotEmpty(),
                            options = listOf(allLabel to null) + availableMinors.map { pair ->
                                "v${pair.first}.${pair.second}" to pair
                            },
                            onSelect = { selected ->
                                versionFilter = if (selected == null) {
                                    versionFilter.clearMinor()
                                } else {
                                    versionFilter.selectMinor(selected.first, selected.second)
                                }
                            }
                        )

                        VersionFilterDropdown(
                            label = stringResource(Res.string.changelog_filter_patch),
                            selectedText = if (versionFilter.selectedMajor != null && versionFilter.selectedMinor != null && versionFilter.selectedPatch != null) {
                                "v${versionFilter.selectedMajor}.${versionFilter.selectedMinor}.${versionFilter.selectedPatch}"
                            } else {
                                allLabel
                            },
                            isActive = versionFilter.selectedPatch != null,
                            enabled = availablePatches.isNotEmpty(),
                            options = listOf(allLabel to null) + availablePatches.map { (release, parts) ->
                                val display = if (!release.versionName.isNullOrBlank()) {
                                    "v${release.version} (${release.versionName})"
                                } else {
                                    "v${release.version}"
                                }
                                display to parts
                            },
                            onSelect = { selected ->
                                versionFilter = if (selected == null) {
                                    versionFilter.clearPatch()
                                } else {
                                    versionFilter.selectPatch(selected)
                                }
                            }
                        )

                        if (versionFilter.hasActiveFilter) {
                            TextButton(
                                onClick = { versionFilter = ChangelogVersionFilterState() }
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Refresh,
                                    contentDescription = null,
                                    modifier = Modifier.size(ToolkitTheme.dimensions.iconSmall)
                                )
                                Spacer(modifier = Modifier.width(ToolkitTheme.spacing.extraSmall))
                                Text(stringResource(Res.string.changelog_filter_reset))
                            }
                        }
                    }
                }

                if (shouldShowLevelFilter && shouldShowCategoryFilter) {
                    Spacer(modifier = Modifier.height(ToolkitTheme.spacing.small))
                }

                // Filters Row 2: Categories
                if (shouldShowCategoryFilter) {
                    SecondaryScrollableTabRow(
                        selectedTabIndex = allCategories.indexOf(selectedCategory).coerceAtLeast(0),
                        edgePadding = ToolkitTheme.spacing.none,
                        containerColor = ToolkitTheme.colors.transparent,
                        divider = {
                            HorizontalDivider(
                                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = ToolkitTheme.opacity.divider)
                            )
                        },
                        indicator = {
                            val index = allCategories.indexOf(selectedCategory).coerceAtLeast(0)
                            TabRowDefaults.SecondaryIndicator(
                                modifier = Modifier.tabIndicatorOffset(index),
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                    ) {
                        allCategories.forEach { category ->
                            Tab(
                                selected = selectedCategory == category,
                                onClick = { selectedCategory = category },
                                text = {
                                    Text(
                                        if (category == "General") stringResource(Res.string.changelog_filter_general) else category,
                                        style = MaterialTheme.typography.labelLarge,
                                        color = if (selectedCategory == category) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            )
                        }
                    }
                }
            }
        }

        // Changelog List
        val displayVersions = filteredByLevel.filter { v ->
            selectedCategory == "General" || v.categories.containsKey(selectedCategory)
        }

        val motion = MaterialTheme.motionScheme
        AnimatedContent(
            targetState = Triple(versionFilter, selectedCategory, displayVersions.size),
            transitionSpec = {
                fadeIn(motion.fastEffectsSpec()) togetherWith fadeOut(motion.fastEffectsSpec())
            },
            modifier = Modifier.weight(1f).fillMaxWidth(),
            label = "changelogContentFilter"
        ) {
            val listState = rememberLazyListState()
            val scrollbarReserve = if (listState.canScrollForward || listState.canScrollBackward) {
                ToolkitTheme.dimensions.sduiScrollbarEndPadding
            } else {
                ToolkitTheme.spacing.none
            }
            Box(modifier = Modifier.fillMaxSize()) {
                SelectionContainer(modifier = Modifier.fillMaxSize()) {
                    val horizontalPadding = if (useCards) ToolkitTheme.spacing.medium else ToolkitTheme.spacing.none
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(
                            start = horizontalPadding,
                            end = horizontalPadding + scrollbarReserve,
                            top = ToolkitTheme.spacing.medium,
                            bottom = ToolkitTheme.spacing.large
                        ),
                        verticalArrangement = Arrangement.spacedBy(ToolkitTheme.spacing.medium)
                    ) {
                        items(displayVersions, key = { it.version }) { version ->
                            if (useCards) {
                                VersionCard(version, selectedCategory)
                            } else {
                                VersionContent(version, selectedCategory, showVersionHeader = showVersionHeader)
                            }
                        }
                    }
                }
                PlatformVerticalScrollbar(
                    lazyListState = listState,
                    modifier = Modifier
                        .align(Alignment.CenterEnd)
                        .fillMaxHeight()
                )
            }
        }
    }
}

@Composable
fun VersionCard(
    version: Release,
    selectedCategory: String
) {
    ToolkitCard(
        modifier = Modifier.fillMaxWidth(),
        shape = ToolkitTheme.shapes.large,
        containerColor = MaterialTheme.colorScheme.surfaceContainer
    ) {
        VersionContent(version, selectedCategory, showVersionHeader = true)
    }
}

@Composable
fun VersionContent(
    version: Release,
    selectedCategory: String,
    showVersionHeader: Boolean = true
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        if (showVersionHeader) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(ToolkitTheme.spacing.small),
                    modifier = Modifier.weight(1f, fill = false)
                ) {
                    Text(
                        stringResource(Res.string.changelog_version_title, version.version),
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.ExtraBold,
                        color = MaterialTheme.colorScheme.primary
                    )
                    if (!version.versionName.isNullOrBlank()) {
                        Text(
                            "— \"${version.versionName}\"",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.secondary
                        )
                    }
                }
                if (version.date.isNotBlank()) {
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        shape = ToolkitTheme.shapes.small
                    ) {
                        Text(
                            version.date,
                            modifier = Modifier.padding(horizontal = ToolkitTheme.spacing.small, vertical = ToolkitTheme.spacing.extraSmall),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(ToolkitTheme.spacing.medium))
        }

        if (selectedCategory == "General") {
            version.categories.forEach { (tag, voices) ->
                CategoryGroup(tag, voices)
                Spacer(modifier = Modifier.height(ToolkitTheme.spacing.mediumSmall))
            }
        } else {
            version.categories[selectedCategory]?.let { voices ->
                CategoryGroup(selectedCategory, voices, showHeader = false)
            }
        }
    }
}

@Composable
fun CategoryGroup(name: String, voices: List<String>, showHeader: Boolean = true) {
    Column(modifier = Modifier.fillMaxWidth()) {
        if (showHeader) {
            Surface(
                color = MaterialTheme.colorScheme.primary.copy(alpha = ToolkitTheme.opacity.textFieldContainer),
                shape = ToolkitTheme.shapes.small,
                modifier = Modifier.padding(bottom = ToolkitTheme.spacing.small)
            ) {
                Text(
                    text = name,
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(
                        horizontal = ToolkitTheme.spacing.small,
                        vertical = ToolkitTheme.spacing.extraSmall
                    )
                )
            }
        }
        voices.forEach { voice ->
            Row(
                modifier = Modifier.padding(
                    start = ToolkitTheme.spacing.extraSmall,
                    bottom = ToolkitTheme.spacing.small
                )
            ) {
                Text(
                    text = "•",
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(end = ToolkitTheme.spacing.small)
                )
                MarkdownText(
                    text = voice,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun <T> VersionFilterDropdown(
    label: String,
    selectedText: String,
    isActive: Boolean,
    enabled: Boolean,
    options: List<Pair<String, T>>,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier
) {
    var expanded by remember { mutableStateOf(false) }
    val chevronRotation by animateFloatAsState(
        targetValue = if (expanded) DROPDOWN_CHEVRON_EXPANDED_DEGREES else DROPDOWN_CHEVRON_COLLAPSED_DEGREES,
        animationSpec = MaterialTheme.motionScheme.fastSpatialSpec(),
        label = "versionDropdownChevronRotation"
    )
    val containerColor = when {
        !enabled -> MaterialTheme.colorScheme.surfaceContainerLow
        isActive -> MaterialTheme.colorScheme.secondaryContainer
        else -> MaterialTheme.colorScheme.surfaceContainerHigh
    }
    val contentColor = when {
        !enabled -> MaterialTheme.colorScheme.onSurface.copy(alpha = ToolkitTheme.opacity.disabled)
        isActive -> MaterialTheme.colorScheme.onSecondaryContainer
        else -> MaterialTheme.colorScheme.onSurface
    }
    val labelColor = when {
        !enabled -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = ToolkitTheme.opacity.disabled)
        isActive -> MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = ToolkitTheme.opacity.high)
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }

    Box(modifier = modifier) {
        Surface(
            onClick = { if (enabled) expanded = true },
            enabled = enabled,
            modifier = Modifier.width(ToolkitTheme.dimensions.versionDropdownWidth),
            shape = ToolkitTheme.shapes.medium,
            color = containerColor,
            contentColor = contentColor
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(
                        horizontal = ToolkitTheme.spacing.mediumSmall,
                        vertical = ToolkitTheme.spacing.small
                    ),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = label,
                        style = MaterialTheme.typography.labelSmall,
                        color = labelColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = selectedText,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = if (isActive) FontWeight.SemiBold else FontWeight.Medium,
                        color = contentColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Icon(
                    imageVector = Icons.Default.ArrowDropDown,
                    contentDescription = null,
                    tint = contentColor,
                    modifier = Modifier
                        .size(ToolkitTheme.dimensions.iconMediumSmall)
                        .rotate(chevronRotation)
                )
            }
        }

        ToolkitDropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            minWidth = ToolkitTheme.dimensions.versionDropdownWidth,
            maxHeight = ToolkitTheme.dimensions.menuMaxHeight
        ) {
            options.forEach { (optionText, optionValue) ->
                val isSelected = optionText == selectedText ||
                    (isActive && optionText.startsWith("$selectedText "))
                ToolkitDropdownMenuItem(
                    text = {
                        Text(
                            text = optionText,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    },
                    isSelected = isSelected,
                    onClick = {
                        onSelect(optionValue)
                        expanded = false
                    }
                )
            }
        }
    }
}
