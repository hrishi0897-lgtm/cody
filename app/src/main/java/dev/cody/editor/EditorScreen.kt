package dev.cody.editor

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EditorScreen(viewModel: EditorViewModel = viewModel()) {
    val drawerState = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()

    val openFileLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            viewModel.openFile(uri)
        }
    }

    val openFolderLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree(),
    ) { uri ->
        if (uri != null) {
            viewModel.openFolder(uri)
        }
    }

    val activeTab = viewModel.tabs.active
    val activeUri = viewModel.tabs.activeUri
    val syntaxTransformation = remember(activeUri, viewModel.highlightSpans) {
        SyntaxHighlightTransformation(viewModel.highlightSpans)
    }

    ModalNavigationDrawer(
        drawerState = drawerState,
        drawerContent = {
            ModalDrawerSheet {
                ExplorerDrawer(
                    viewModel = viewModel,
                    onOpenFile = { uri, name ->
                        viewModel.openFile(uri, name)
                        scope.launch { drawerState.close() }
                    },
                    onOpenFolder = { openFolderLauncher.launch(null) },
                    onOpenFilePicker = {
                        scope.launch { drawerState.close() }
                        openFileLauncher.launch(arrayOf("*/*"))
                    },
                )
            }
        },
    ) {
        Scaffold(
            topBar = {
                Column {
                    TopAppBar(
                        navigationIcon = {
                            IconButton(onClick = { scope.launch { drawerState.open() } }) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_menu),
                                    contentDescription = "Open file explorer",
                                )
                            }
                        },
                        title = {
                            Text(
                                text = activeTab?.let {
                                    it.name + if (it.dirty) " •" else ""
                                } ?: "Cody Editor",
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                    )
                    TabBar(
                        tabs = viewModel.tabs,
                        onSelect = viewModel::selectTab,
                        onClose = viewModel::requestClose,
                    )
                    HorizontalDivider()
                }
            },
            bottomBar = { StatusBar(viewModel) },
        ) { innerPadding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .imePadding(),
            ) {
                EditorToolbar(
                    onOpen = { openFileLauncher.launch(arrayOf("*/*")) },
                    onSave = viewModel::saveActive,
                    onUndo = viewModel::undo,
                    onRedo = viewModel::redo,
                    canSave = activeUri != null && !viewModel.isBusy,
                    canUndo = viewModel.canUndo,
                    canRedo = viewModel.canRedo,
                )
                HorizontalDivider()

                if (activeUri == null) {
                    EmptyEditor()
                } else {
                    EditorBody(
                        viewModel = viewModel,
                        activeUri = activeUri,
                        transformation = syntaxTransformation,
                    )
                }
            }
        }
    }

    EditorDialogs(viewModel)
}

@Composable
private fun TabBar(
    tabs: TabList,
    onSelect: (String) -> Unit,
    onClose: (String) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .background(MaterialTheme.colorScheme.surfaceVariant),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        tabs.tabs.forEach { tab ->
            val active = tab.uri == tabs.activeUri
            Row(
                modifier = Modifier
                    .clickable { onSelect(tab.uri) }
                    .background(
                        if (active) {
                            MaterialTheme.colorScheme.surface
                        } else {
                            MaterialTheme.colorScheme.surfaceVariant
                        },
                    )
                    .padding(start = 10.dp, end = 2.dp, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (tab.dirty) {
                    Text("●", fontSize = 8.sp, color = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.width(4.dp))
                }
                Text(
                    text = tab.name,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.labelLarge,
                    modifier = Modifier.widthIn(max = 150.dp),
                )
                Box(
                    modifier = Modifier
                        .size(26.dp)
                        .clickable { onClose(tab.uri) },
                    contentAlignment = Alignment.Center,
                ) {
                    Text("×", fontSize = 16.sp)
                }
            }
            Box(
                modifier = Modifier
                    .width(1.dp)
                    .height(28.dp)
                    .background(MaterialTheme.colorScheme.outline),
            )
        }
    }
}

@Composable
private fun StatusBar(viewModel: EditorViewModel) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant,
        modifier = Modifier.navigationBarsPadding(),
    ) {
        Text(
            text = "Lines: ${viewModel.lineCount}  ·  ${viewModel.languageName}  ·  ${viewModel.status}",
            style = MaterialTheme.typography.labelMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 6.dp),
        )
    }
}

@Composable
private fun EditorToolbar(
    onOpen: () -> Unit,
    onSave: () -> Unit,
    onUndo: () -> Unit,
    onRedo: () -> Unit,
    canSave: Boolean,
    canUndo: Boolean,
    canRedo: Boolean,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 8.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        OutlinedButton(onClick = onOpen) { Text("Open") }
        OutlinedButton(onClick = onSave, enabled = canSave) { Text("Save") }
        OutlinedButton(onClick = onUndo, enabled = canUndo) { Text("Undo") }
        OutlinedButton(onClick = onRedo, enabled = canRedo) { Text("Redo") }
    }
}

@Composable
private fun EmptyEditor() {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text("No file open", style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(4.dp))
            Text(
                "Open a file from the explorer or the Open button.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun EditorBody(
    viewModel: EditorViewModel,
    activeUri: String,
    transformation: VisualTransformation,
) {
    val density = LocalDensity.current
    val lineHeightPx = with(density) { 21.sp.toPx() }
    var viewportHeight by remember { mutableIntStateOf(0) }
    val vertical = viewModel.verticalScrollStateFor(activeUri)
    val horizontal = viewModel.horizontalScrollStateFor(activeUri)

    LaunchedEffect(activeUri, vertical, lineHeightPx, viewportHeight) {
        if (viewportHeight <= 0 || lineHeightPx <= 0f) {
            return@LaunchedEffect
        }
        snapshotFlow {
            val first = (vertical.value / lineHeightPx).toInt().coerceAtLeast(0)
            val last = ((vertical.value + viewportHeight) / lineHeightPx).toInt() + 1
            first to last
        }.distinctUntilChanged().collect { (first, last) ->
            viewModel.updateVisibleLines(first, last)
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 8.dp, vertical = 4.dp),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .onSizeChanged { viewportHeight = it.height }
                .verticalScroll(vertical)
                .horizontalScroll(horizontal),
        ) {
            BasicTextField(
                value = viewModel.fieldValue,
                onValueChange = viewModel::onValueChange,
                modifier = Modifier.padding(8.dp),
                textStyle = TextStyle(
                    fontFamily = FontFamily.Monospace,
                    fontSize = 14.sp,
                    lineHeight = 21.sp,
                    color = MaterialTheme.colorScheme.onSurface,
                ),
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                visualTransformation = transformation,
                keyboardOptions = KeyboardOptions(
                    autoCorrectEnabled = false,
                    capitalization = KeyboardCapitalization.None,
                ),
            )
        }
    }
}

@Composable
private fun ExplorerDrawer(
    viewModel: EditorViewModel,
    onOpenFile: (Uri, String) -> Unit,
    onOpenFolder: () -> Unit,
    onOpenFilePicker: () -> Unit,
) {
    var actionNode by remember { mutableStateOf<ExplorerNode?>(null) }
    var prompt by remember { mutableStateOf<NamePrompt?>(null) }
    var deleteNode by remember { mutableStateOf<ExplorerNode?>(null) }

    Column(Modifier.fillMaxSize()) {
        Text(
            "Explorer",
            style = MaterialTheme.typography.titleLarge,
            modifier = Modifier.padding(16.dp),
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 4.dp),
        ) {
            TextButton(onClick = onOpenFolder) { Text("Open Folder") }
            TextButton(onClick = onOpenFilePicker) { Text("Open File") }
        }
        HorizontalDivider()

        if (viewModel.folderUri == null) {
            Text(
                "No folder open.\nUse Open Folder to pick a folder. Access is remembered after a restart.",
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(16.dp),
            )
        } else {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 8.dp, top = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = viewModel.folderName ?: "Folder",
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = viewModel::refreshExplorer) { Text("Refresh") }
            }

            val root = viewModel.rootNode()
            if (root != null) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 4.dp),
                ) {
                    TextButton(
                        onClick = { prompt = NamePrompt(NameAction.NewFile, root) },
                    ) {
                        Text("New file")
                    }
                    TextButton(
                        onClick = { prompt = NamePrompt(NameAction.NewFolder, root) },
                    ) {
                        Text("New folder")
                    }
                }
            }
            HorizontalDivider()

            val rows = viewModel.explorerRows()
            val loadingRoot = viewModel.folderKey
                ?.let { it in viewModel.loadingFolders } == true
            if (rows.isEmpty() && loadingRoot) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(24.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator(Modifier.size(24.dp))
                }
            } else if (rows.isEmpty()) {
                Text(
                    "This folder is empty.",
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(16.dp),
                )
            } else {
                LazyColumn(Modifier.weight(1f)) {
                    items(rows, key = { it.node.key }) { row ->
                        ExplorerRowItem(
                            row = row,
                            onClick = {
                                if (row.node.isDirectory) {
                                    viewModel.toggleFolder(row.node)
                                } else {
                                    onOpenFile(row.node.uri, row.node.name)
                                }
                            },
                            onLongClick = { actionNode = row.node },
                        )
                    }
                }
            }
        }
    }

    actionNode?.let { node ->
        ExplorerActionDialog(
            node = node,
            onDismiss = { actionNode = null },
            onNewFile = {
                actionNode = null
                prompt = NamePrompt(NameAction.NewFile, node)
            },
            onNewFolder = {
                actionNode = null
                prompt = NamePrompt(NameAction.NewFolder, node)
            },
            onRename = {
                actionNode = null
                prompt = NamePrompt(NameAction.Rename, node)
            },
            onDelete = {
                actionNode = null
                deleteNode = node
            },
        )
    }

    prompt?.let { current ->
        NameDialog(
            prompt = current,
            onDismiss = { prompt = null },
            onConfirm = { name ->
                prompt = null
                when (current.action) {
                    NameAction.NewFile -> viewModel.createFile(current.node, name)
                    NameAction.NewFolder -> viewModel.createFolder(current.node, name)
                    NameAction.Rename -> viewModel.renameNode(current.node, name)
                }
            },
        )
    }

    deleteNode?.let { node ->
        AlertDialog(
            onDismissRequest = { deleteNode = null },
            title = { Text("Delete") },
            text = { Text("Delete \"${node.name}\"? This cannot be undone.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        deleteNode = null
                        viewModel.deleteNode(node)
                    },
                ) {
                    Text("Delete", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { deleteNode = null }) { Text("Cancel") }
            },
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ExplorerRowItem(
    row: ExplorerRow,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .padding(
                start = (12 + row.depth * 16).dp,
                end = 12.dp,
                top = 10.dp,
                bottom = 10.dp,
            ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (row.node.isDirectory) {
            Text(
                text = if (row.expanded) "▾" else "▸",
                style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.width(16.dp),
            )
        } else {
            Spacer(Modifier.width(16.dp))
        }
        Icon(
            painter = painterResource(
                if (row.node.isDirectory) R.drawable.ic_folder else R.drawable.ic_file,
            ),
            contentDescription = null,
            tint = if (row.node.isDirectory) {
                MaterialTheme.colorScheme.primary
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
            modifier = Modifier.size(20.dp),
        )
        Spacer(Modifier.width(8.dp))
        Text(
            text = row.node.name,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(1f),
        )
        if (row.loading) {
            CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
        }
    }
}

private enum class NameAction { NewFile, NewFolder, Rename }

private data class NamePrompt(val action: NameAction, val node: ExplorerNode)

@Composable
private fun ExplorerActionDialog(
    node: ExplorerNode,
    onDismiss: () -> Unit,
    onNewFile: () -> Unit,
    onNewFolder: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(node.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        text = {
            Column {
                if (node.isDirectory) {
                    TextButton(
                        onClick = onNewFile,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("New File", Modifier.fillMaxWidth())
                    }
                    TextButton(
                        onClick = onNewFolder,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("New Folder", Modifier.fillMaxWidth())
                    }
                }
                TextButton(
                    onClick = onRename,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("Rename", Modifier.fillMaxWidth())
                }
                TextButton(
                    onClick = onDelete,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        "Delete",
                        modifier = Modifier.fillMaxWidth(),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

@Composable
private fun NameDialog(
    prompt: NamePrompt,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var value by remember(prompt) {
        mutableStateOf(if (prompt.action == NameAction.Rename) prompt.node.name else "")
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                when (prompt.action) {
                    NameAction.NewFile -> "New file"
                    NameAction.NewFolder -> "New folder"
                    NameAction.Rename -> "Rename"
                },
            )
        },
        text = {
            OutlinedTextField(
                value = value,
                onValueChange = { value = it },
                singleLine = true,
                label = { Text("Name") },
            )
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(value.trim()) },
                enabled = value.isNotBlank(),
            ) {
                Text(if (prompt.action == NameAction.Rename) "Rename" else "Create")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

@Composable
private fun EditorDialogs(viewModel: EditorViewModel) {
    val closeUri = viewModel.pendingCloseUri
    if (closeUri != null) {
        val name = viewModel.tabs.tabs.firstOrNull { it.uri == closeUri }?.name ?: "this file"
        AlertDialog(
            onDismissRequest = viewModel::cancelPendingClose,
            title = { Text("Unsaved changes") },
            text = { Text("Save changes to $name?") },
            confirmButton = {
                TextButton(
                    onClick = viewModel::savePendingClose,
                    enabled = !viewModel.isBusy,
                ) {
                    Text("Save")
                }
            },
            dismissButton = {
                Row {
                    TextButton(
                        onClick = viewModel::discardPendingClose,
                        enabled = !viewModel.isBusy,
                    ) {
                        Text("Discard")
                    }
                    TextButton(onClick = viewModel::cancelPendingClose) { Text("Cancel") }
                }
            },
        )
    }

    val large = viewModel.pendingLargeOpen
    if (large != null) {
        AlertDialog(
            onDismissRequest = viewModel::cancelLargeOpen,
            title = { Text("Large file") },
            text = {
                Text(
                    "${large.name} is ${DocumentIo.formatBytes(large.size)}. " +
                        "Opening files over 2 MB may be slow on a phone.",
                )
            },
            confirmButton = {
                TextButton(onClick = viewModel::confirmLargeOpen) { Text("Open anyway") }
            },
            dismissButton = {
                TextButton(onClick = viewModel::cancelLargeOpen) { Text("Cancel") }
            },
        )
    }

    val alert = viewModel.alert
    if (alert != null) {
        AlertDialog(
            onDismissRequest = viewModel::dismissAlert,
            title = { Text(alert.title) },
            text = { Text(alert.message) },
            confirmButton = {
                TextButton(onClick = viewModel::dismissAlert) { Text("OK") }
            },
        )
    }
}
