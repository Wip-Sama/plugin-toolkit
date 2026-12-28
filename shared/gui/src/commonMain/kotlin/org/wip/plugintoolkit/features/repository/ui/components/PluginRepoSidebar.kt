package org.wip.plugintoolkit.features.repository.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CloudDone
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import org.wip.plugintoolkit.shared.components.menu.ToolkitDropdownMenu
import org.wip.plugintoolkit.shared.components.menu.ToolkitDropdownMenuItem
import org.wip.plugintoolkit.shared.components.sidebar.SidebarContainer
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.compose.ui.unit.Dp
import org.jetbrains.compose.resources.stringResource
import org.wip.plugintoolkit.core.theme.ToolkitTheme
import org.wip.plugintoolkit.core.utils.PlatformUtils
import org.wip.plugintoolkit.core.utils.PlatformVerticalScrollbar
import org.wip.plugintoolkit.features.repository.model.ExtensionRepo
import org.wip.plugintoolkit.features.repository.viewmodel.RepoTypeTab
import org.wip.plugintoolkit.shared.components.ToolkitTextField
import plugintoolkit.composeapp.generated.resources.Res
import plugintoolkit.composeapp.generated.resources.action_refresh
import plugintoolkit.composeapp.generated.resources.action_remove
import plugintoolkit.composeapp.generated.resources.repo_action_open_folder
import plugintoolkit.composeapp.generated.resources.repo_btn_add_repository
import plugintoolkit.composeapp.generated.resources.repo_filter_repositories_placeholder
import plugintoolkit.composeapp.generated.resources.repo_refresh_all
import plugintoolkit.composeapp.generated.resources.repo_share_link_desc

@Composable
fun PluginRepoSidebar(
    repositories: List<ExtensionRepo>,
    selectedRepo: ExtensionRepo?,
    isRefreshing: Boolean,
    repoTypeTab: RepoTypeTab,
    totalRepoCount: Int,
    remoteRepoCount: Int,
    localRepoCount: Int,
    repoSearchQuery: String,
    onRepoTypeTabChange: (RepoTypeTab) -> Unit,
    onRepoSearchQueryChange: (String) -> Unit,
    onRepoSelected: (ExtensionRepo) -> Unit,
    onRemoveRepo: (ExtensionRepo) -> Unit,
    onCopyLink: (String) -> Unit,
    onRefreshRepo: (ExtensionRepo) -> Unit,
    onRefreshAll: () -> Unit,
    onOpenAddDialog: () -> Unit,
    onOpenLocalFolder: (String) -> Unit,
    modifier: Modifier = Modifier,
    fillPaneWidth: Boolean = false
) {
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboard.current
    val searchFocusRequester = remember { FocusRequester() }

    LaunchedEffect(Unit) {
        delay(50)
        runCatching { searchFocusRequester.requestFocus() }
    }

    val repoListState = rememberLazyListState()

    SidebarContainer(
        modifier = modifier.onPreviewKeyEvent { event ->
            if (event.isCtrlPressed && event.key == Key.F && event.type == KeyEventType.KeyDown) {
                searchFocusRequester.requestFocus()
                true
            } else false
        },
        width = if (fillPaneWidth) Dp.Unspecified else ToolkitTheme.dimensions.sidebarExpandedWidth,
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        shape = if (fillPaneWidth) ToolkitTheme.shapes.large else androidx.compose.ui.graphics.RectangleShape,
        topContent = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(ToolkitTheme.spacing.smallMedium)
            ) {
                // Material 3 Segmented Tabs: All, Remote, Local
                RepoSegmentedButton(
                    selectedTab = repoTypeTab,
                    totalCount = totalRepoCount,
                    remoteCount = remoteRepoCount,
                    localCount = localRepoCount,
                    onTabSelected = onRepoTypeTabChange
                )

                // Single Full-Width Add Repository Button
                Button(
                    onClick = onOpenAddDialog,
                    modifier = Modifier.fillMaxWidth(),
                    shape = CircleShape
                ) {
                    Icon(
                        imageVector = Icons.Default.Add,
                        contentDescription = null,
                        modifier = Modifier.size(ToolkitTheme.dimensions.iconSmall)
                    )
                    Spacer(modifier = Modifier.width(ToolkitTheme.spacing.small))
                    Text(
                        stringResource(Res.string.repo_btn_add_repository),
                        style = MaterialTheme.typography.labelMedium
                    )
                }

                // Mini Search Box
                ToolkitTextField(
                    value = repoSearchQuery,
                    onValueChange = onRepoSearchQueryChange,
                    modifier = Modifier.fillMaxWidth().focusRequester(searchFocusRequester),
                    placeholder = {
                        Text(
                            stringResource(Res.string.repo_filter_repositories_placeholder),
                            style = MaterialTheme.typography.bodySmall
                        )
                    },
                    leadingIcon = {
                        Icon(
                            Icons.Default.Search,
                            contentDescription = null,
                            modifier = Modifier.size(ToolkitTheme.dimensions.iconSmall),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    },
                    singleLine = true
                )

                Spacer(modifier = Modifier.height(ToolkitTheme.spacing.extraSmall))
            }
        },
        bodyContent = {
            // Repository List
            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                LazyColumn(
                    state = repoListState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(end = ToolkitTheme.dimensions.sduiScrollbarEndPadding),
                    verticalArrangement = Arrangement.spacedBy(ToolkitTheme.spacing.small)
                ) {
                items(
                    items = repositories,
                    key = { it.url },
                    contentType = { "repo_item" }
                ) { repo ->
                    val isSelected = selectedRepo?.url == repo.url
                    var showMenu by remember(repo.url) { mutableStateOf(false) }

                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(MaterialTheme.shapes.medium)
                            .clickable { onRepoSelected(repo) },
                        shape = MaterialTheme.shapes.medium,
                        color = if (isSelected) {
                            MaterialTheme.colorScheme.surfaceVariant
                        } else {
                            ToolkitTheme.colors.transparent
                        }
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(
                                    horizontal = ToolkitTheme.spacing.smallMedium,
                                    vertical = ToolkitTheme.spacing.small
                                ),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            // Icon Badge (Cloud vs Folder)
                            Surface(
                                shape = MaterialTheme.shapes.small,
                                color = if (isSelected) {
                                    MaterialTheme.colorScheme.primaryContainer
                                } else {
                                    MaterialTheme.colorScheme.surfaceVariant.copy(alpha = ToolkitTheme.opacity.cardBackground)
                                },
                                modifier = Modifier.size(ToolkitTheme.dimensions.progressBoxSize)
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(
                                        imageVector = if (repo.isLocal) Icons.Default.FolderOpen else Icons.Default.CloudDone,
                                        contentDescription = null,
                                        tint = if (isSelected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(ToolkitTheme.dimensions.iconMediumSmall)
                                    )
                                }
                            }

                            Spacer(modifier = Modifier.width(ToolkitTheme.spacing.smallMedium))

                            Column(
                                modifier = Modifier.weight(1f)
                            ) {
                                Text(
                                    text = repo.name,
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Bold,
                                    color = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = repo.url,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = ToolkitTheme.opacity.secondaryText),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }

                            Spacer(modifier = Modifier.width(ToolkitTheme.spacing.extraSmall))

                            Box {
                                IconButton(
                                    onClick = { showMenu = true },
                                    modifier = Modifier.size(ToolkitTheme.dimensions.iconLarge)
                                ) {
                                    Icon(
                                        Icons.Default.MoreVert,
                                        contentDescription = null,
                                        modifier = Modifier.size(ToolkitTheme.dimensions.iconSmall),
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }

                                ToolkitDropdownMenu(
                                    expanded = showMenu,
                                    onDismissRequest = { showMenu = false }
                                ) {
                                    if (repo.isLocal) {
                                        ToolkitDropdownMenuItem(
                                            text = { Text(stringResource(Res.string.repo_action_open_folder)) },
                                            leadingIcon = {
                                                Icon(
                                                    Icons.Default.FolderOpen,
                                                    contentDescription = null,
                                                    modifier = Modifier.size(ToolkitTheme.dimensions.iconSmall)
                                                )
                                            },
                                            onClick = {
                                                showMenu = false
                                                onOpenLocalFolder(repo.url)
                                            }
                                        )
                                    }

                                    ToolkitDropdownMenuItem(
                                        text = { Text(stringResource(Res.string.repo_share_link_desc)) },
                                        leadingIcon = {
                                            Icon(
                                                Icons.Default.ContentCopy,
                                                contentDescription = null,
                                                modifier = Modifier.size(ToolkitTheme.dimensions.iconSmall)
                                            )
                                        },
                                        onClick = {
                                            showMenu = false
                                            scope.launch {
                                                clipboard.setClipEntry(PlatformUtils.clipEntryOf(repo.url))
                                            }
                                            onCopyLink(repo.url)
                                        }
                                    )

                                    ToolkitDropdownMenuItem(
                                        text = { Text(stringResource(Res.string.action_refresh)) },
                                        leadingIcon = {
                                            Icon(
                                                Icons.Default.Refresh,
                                                contentDescription = null,
                                                modifier = Modifier.size(ToolkitTheme.dimensions.iconSmall)
                                            )
                                        },
                                        onClick = {
                                            showMenu = false
                                            onRefreshRepo(repo)
                                        }
                                    )

                                    ToolkitDropdownMenuItem(
                                        text = { Text(stringResource(Res.string.action_remove)) },
                                        leadingIcon = {
                                            Icon(
                                                Icons.Default.Delete,
                                                contentDescription = null,
                                                modifier = Modifier.size(ToolkitTheme.dimensions.iconSmall)
                                            )
                                        },
                                        isDestructive = true,
                                        onClick = {
                                            showMenu = false
                                            onRemoveRepo(repo)
                                        }
                                    )
                                }
                            }
                        }
                    }
                }
                }
                PlatformVerticalScrollbar(
                    lazyListState = repoListState,
                    modifier = Modifier
                        .align(Alignment.CenterEnd)
                        .fillMaxHeight()
                )
            }
        },
        bottomContent = {
            Column(modifier = Modifier.fillMaxWidth()) {
                Spacer(modifier = Modifier.height(ToolkitTheme.spacing.small))

                // Refresh All Button
                OutlinedButton(
                    onClick = onRefreshAll,
                    enabled = !isRefreshing,
                    modifier = Modifier.fillMaxWidth(),
                    shape = CircleShape
                ) {
                    if (isRefreshing) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(ToolkitTheme.dimensions.iconMediumSmall),
                            strokeWidth = ToolkitTheme.dimensions.progressIndicatorStroke,
                            color = MaterialTheme.colorScheme.primary
                        )
                    } else {
                        Icon(
                            Icons.Default.Refresh,
                            contentDescription = null,
                            modifier = Modifier.size(ToolkitTheme.dimensions.iconMediumSmall)
                        )
                    }
                    Spacer(modifier = Modifier.width(ToolkitTheme.spacing.small))
                    Text(stringResource(Res.string.repo_refresh_all))
                }
            }
        }
    )
}
