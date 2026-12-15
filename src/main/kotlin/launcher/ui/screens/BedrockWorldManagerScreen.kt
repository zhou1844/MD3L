package launcher.ui.screens

import androidx.compose.foundation.Image
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import launcher.core.BedrockLaunchEngine
import launcher.core.BedrockPackAndWorldManager
import launcher.core.BedrockPackAndWorldManager.ScannedWorldInfo
import launcher.ui.layout.Navigator
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BedrockWorldManagerScreen(versionId: String, versionDir: String) {
    val scope = rememberCoroutineScope()
    val isEn = launcher.ui.theme.ThemeState.language == "en"

    var worlds by remember { mutableStateOf<List<ScannedWorldInfo>>(emptyList()) }
    var searchQuery by remember { mutableStateOf("") }
    var isLoading by remember { mutableStateOf(true) }
    var statusMessage by remember { mutableStateOf("") }
    var statusIsError by remember { mutableStateOf(false) }
    var confirmDeleteTarget by remember { mutableStateOf<ScannedWorldInfo?>(null) }
    var renameTarget by remember { mutableStateOf<ScannedWorldInfo?>(null) }
    var renameText by remember { mutableStateOf("") }
    var busyWorldFolder by remember { mutableStateOf<String?>(null) }

    val vDirFile = remember(versionDir) { File(versionDir) }
    val minecraftDir = remember(versionDir) { vDirFile.parentFile?.parentFile?.absolutePath.orEmpty() }
    val dateFormat = remember { SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()) }

    fun resolveProfile(): File {
        val canonical = BedrockPackAndWorldManager.resolveComMojangDir(minecraftDir, versionId, vDirFile)
        val worldsSub = File(canonical, "minecraftWorlds")
        if (!worldsSub.isDirectory || worldsSub.listFiles().isNullOrEmpty()) {
            val junctionTarget = BedrockLaunchEngine().resolveActiveJunctionTarget()
            if (junctionTarget != null && File(junctionTarget, "minecraftWorlds").listFiles()?.isNotEmpty() == true) {
                return junctionTarget
            }
        }
        return canonical
    }

    fun refresh() {
        isLoading = true
        scope.launch(Dispatchers.IO) {
            val scanned = BedrockPackAndWorldManager.scanWorlds(resolveProfile())
            withContext(Dispatchers.Main) {
                worlds = scanned
                isLoading = false
            }
        }
    }

    LaunchedEffect(versionId) { refresh() }

    val displayedWorlds = remember(worlds, searchQuery) {
        val q = searchQuery.trim().lowercase()
        if (q.isBlank()) worlds
        else worlds.filter {
            it.levelName.lowercase().contains(q) || it.folderName.lowercase().contains(q)
        }
    }

    fun triggerImportWorld() {
        scope.launch(Dispatchers.IO) {
            val (msg, isErr, importedCount) = doImportWorlds(
                versionDir = vDirFile,
                versionId = versionId,
                minecraftDir = minecraftDir,
                comMojang = resolveProfile(),
                isEn = isEn,
            )
            withContext(Dispatchers.Main) {
                statusMessage = msg
                statusIsError = isErr
                if (importedCount > 0) refresh()
            }
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        // 顶部栏
        Row(verticalAlignment = Alignment.CenterVertically) {
            FilledTonalIconButton(
                onClick = { Navigator.back() },
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.size(40.dp),
            ) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回", modifier = Modifier.size(20.dp))
            }
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(if (isEn) "World Manager" else "地图管理", style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold))
                Text(
                    if (isEn) "Version: $versionId  ·  ${worlds.size} worlds (${formatWorldSize(worlds.sumOf { it.sizeBytes })})"
                    else "版本: $versionId  ·  共 ${worlds.size} 个地图 (${formatWorldSize(worlds.sumOf { it.sizeBytes })})",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            OutlinedTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                placeholder = { Text(if (isEn) "Search worlds..." else "搜索地图...", style = MaterialTheme.typography.bodySmall) },
                leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null, modifier = Modifier.size(18.dp)) },
                trailingIcon = {
                    if (searchQuery.isNotEmpty()) {
                        IconButton(onClick = { searchQuery = "" }, modifier = Modifier.size(28.dp)) {
                            Icon(Icons.Filled.Close, contentDescription = null, modifier = Modifier.size(16.dp))
                        }
                    }
                },
                singleLine = true,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.width(200.dp),
            )
            Spacer(Modifier.width(8.dp))
            FilledTonalButton(
                onClick = { triggerImportWorld() },
                shape = RoundedCornerShape(12.dp),
            ) {
                Icon(Icons.Filled.FileDownload, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text(if (isEn) "Import" else "导入地图")
            }
            Spacer(Modifier.width(4.dp))
            IconButton(onClick = { refresh() }) {
                Icon(Icons.Filled.Refresh, contentDescription = "刷新", tint = MaterialTheme.colorScheme.primary)
            }
        }
        Spacer(Modifier.height(10.dp))

        if (statusMessage.isNotBlank()) {
            Surface(
                shape = RoundedCornerShape(8.dp),
                color = if (!statusIsError) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.4f)
                else MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.4f),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    statusMessage,
                    modifier = Modifier.padding(10.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (!statusIsError) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                )
            }
            Spacer(Modifier.height(8.dp))
        }

        if (isLoading) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
        } else if (displayedWorlds.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(
                        Icons.Filled.Public,
                        contentDescription = null,
                        modifier = Modifier.size(56.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.3f),
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        if (worlds.isEmpty()) (if (isEn) "No worlds found" else "暂无地图存档")
                        else (if (isEn) "No matching worlds" else "没有匹配的地图"),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(8.dp))
                    FilledTonalButton(
                        onClick = { triggerImportWorld() },
                        shape = RoundedCornerShape(10.dp),
                    ) {
                        Icon(Icons.Filled.FileDownload, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(if (isEn) "Import World (.mcworld)" else "导入地图 (.mcworld)")
                    }
                }
            }
        } else {
            val listState = rememberLazyListState()
            Box(modifier = Modifier.fillMaxSize()) {
                LazyColumn(
                    state = listState,
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.fillMaxSize().padding(end = 8.dp),
                ) {
                    items(displayedWorlds, key = { it.folderName }) { world ->
                        ElevatedCard(
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.fillMaxWidth(),
                            colors = CardDefaults.elevatedCardColors(
                                containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                            ),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                val worldIconBitmap: ImageBitmap? = remember(world.iconFile?.absolutePath) {
                                    world.iconFile?.let { f ->
                                        runCatching {
                                            org.jetbrains.skia.Image.makeFromEncoded(f.readBytes()).toComposeImageBitmap()
                                        }.getOrNull()
                                    }
                                }
                                Box(
                                    modifier = Modifier
                                        .size(48.dp)
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(MaterialTheme.colorScheme.secondaryContainer),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    if (worldIconBitmap != null) {
                                        Image(
                                            bitmap = worldIconBitmap,
                                            contentDescription = null,
                                            modifier = Modifier.fillMaxSize().clip(RoundedCornerShape(10.dp)),
                                            contentScale = ContentScale.Crop,
                                        )
                                    } else {
                                        Icon(
                                            Icons.Filled.Public,
                                            contentDescription = null,
                                            modifier = Modifier.size(24.dp),
                                            tint = MaterialTheme.colorScheme.onSecondaryContainer,
                                        )
                                    }
                                }
                                Spacer(Modifier.width(12.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        Text(
                                            world.levelName,
                                            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f, fill = false),
                                        )
                                        if (world.hasEditor) {
                                            Surface(
                                                shape = RoundedCornerShape(6.dp),
                                                color = MaterialTheme.colorScheme.tertiaryContainer,
                                            ) {
                                                Text(
                                                    "Editor",
                                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.onTertiaryContainer,
                                                )
                                            }
                                        }
                                    }
                                    Text(
                                        buildString {
                                            append(formatWorldSize(world.sizeBytes))
                                            append("  ·  ${dateFormat.format(Date(world.lastModified))}")
                                            if (world.folderName != world.levelName) {
                                                append("  ·  ${world.folderName}")
                                            }
                                        },
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }

                                val isBusy = busyWorldFolder == world.folderName
                                // 重命名按钮
                                IconButton(
                                    onClick = {
                                        renameTarget = world
                                        renameText = world.levelName
                                    },
                                    enabled = !isBusy,
                                    modifier = Modifier.size(36.dp),
                                ) {
                                    Icon(
                                        Icons.Filled.Edit,
                                        contentDescription = if (isEn) "Rename" else "重命名",
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                                // 备份到 MD3L 数据目录
                                IconButton(
                                    onClick = {
                                        if (!isBusy) {
                                            busyWorldFolder = world.folderName
                                            scope.launch(Dispatchers.IO) {
                                                val res = runCatching {
                                                    BedrockPackAndWorldManager.backupWorldToMd3l(world.dir, world.levelName)
                                                }
                                                withContext(Dispatchers.Main) {
                                                    busyWorldFolder = null
                                                    res.onSuccess { out ->
                                                        statusIsError = false
                                                        statusMessage = if (isEn) "✓ Backed up to ${out.absolutePath}"
                                                        else "✓ 已备份到 MD3L 存档库: ${out.absolutePath}"
                                                    }.onFailure { err ->
                                                        statusIsError = true
                                                        statusMessage = if (isEn) "Backup failed: ${err.message}" else "备份失败: ${err.message}"
                                                    }
                                                }
                                            }
                                        }
                                    },
                                    enabled = !isBusy,
                                    modifier = Modifier.size(36.dp),
                                ) {
                                    if (isBusy) {
                                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                                    } else {
                                        Icon(
                                            Icons.Filled.Backup,
                                            contentDescription = if (isEn) "Backup to MD3L" else "备份到 MD3L",
                                            tint = MaterialTheme.colorScheme.secondary,
                                            modifier = Modifier.size(18.dp),
                                        )
                                    }
                                }
                                // 导出按钮
                                IconButton(
                                    onClick = {
                                        if (!isBusy) {
                                            busyWorldFolder = world.folderName
                                            scope.launch(Dispatchers.IO) {
                                                val (msg, isErr) = doExportWorld(world.dir, world.levelName, isEn)
                                                withContext(Dispatchers.Main) {
                                                    busyWorldFolder = null
                                                    statusMessage = msg
                                                    statusIsError = isErr
                                                }
                                            }
                                        }
                                    },
                                    enabled = !isBusy,
                                    modifier = Modifier.size(36.dp),
                                ) {
                                    Icon(
                                        Icons.Filled.FileUpload,
                                        contentDescription = if (isEn) "Export .mcworld" else "导出为 .mcworld",
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                                // 删除按钮
                                IconButton(
                                    onClick = { confirmDeleteTarget = world },
                                    enabled = !isBusy,
                                    modifier = Modifier.size(36.dp),
                                ) {
                                    Icon(
                                        Icons.Filled.DeleteOutline,
                                        contentDescription = "删除",
                                        tint = MaterialTheme.colorScheme.error,
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                            }
                        }
                    }
                }
                VerticalScrollbar(
                    adapter = rememberScrollbarAdapter(listState),
                    modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight(),
                )
            }
        }
    }

    // 重命名对话框
    val renaming = renameTarget
    if (renaming != null) {
        AlertDialog(
            onDismissRequest = { renameTarget = null },
            title = { Text(if (isEn) "Rename World" else "重命名地图") },
            text = {
                OutlinedTextField(
                    value = renameText,
                    onValueChange = { renameText = it },
                    label = { Text(if (isEn) "World Name" else "地图显示名称") },
                    singleLine = true,
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                Button(
                    enabled = renameText.trim().isNotBlank(),
                    onClick = {
                        val nextName = renameText.trim()
                        renameTarget = null
                        scope.launch(Dispatchers.IO) {
                            val res = runCatching { BedrockPackAndWorldManager.renameWorld(renaming.dir, nextName) }
                            withContext(Dispatchers.Main) {
                                res.onSuccess {
                                    statusIsError = false
                                    statusMessage = if (isEn) "✓ Renamed to $nextName" else "✓ 已重命名为「$nextName」"
                                    refresh()
                                }.onFailure { err ->
                                    statusIsError = true
                                    statusMessage = if (isEn) "Rename failed: ${err.message}" else "重命名失败: ${err.message}"
                                }
                            }
                        }
                    },
                ) { Text(if (isEn) "Save" else "保存") }
            },
            dismissButton = {
                TextButton(onClick = { renameTarget = null }) { Text(if (isEn) "Cancel" else "取消") }
            },
        )
    }

    // 删除确认对话框
    val target = confirmDeleteTarget
    if (target != null) {
        AlertDialog(
            onDismissRequest = { confirmDeleteTarget = null },
            title = { Text(if (isEn) "Delete \"${target.levelName}\"?" else "删除「${target.levelName}」？") },
            text = { Text(if (isEn) "This action is irreversible and will permanently delete the world folder." else "此操作不可恢复，将永久删除该地图存档目录。") },
            confirmButton = {
                Button(
                    onClick = {
                        confirmDeleteTarget = null
                        scope.launch(Dispatchers.IO) {
                            val deleted = target.dir.deleteRecursively()
                            withContext(Dispatchers.Main) {
                                statusIsError = !deleted
                                statusMessage = if (deleted) (if (isEn) "Deleted: ${target.levelName}" else "已删除: ${target.levelName}") else (if (isEn) "Delete failed" else "删除失败")
                                refresh()
                            }
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                ) { Text(if (isEn) "Delete" else "删除") }
            },
            dismissButton = {
                TextButton(onClick = { confirmDeleteTarget = null }) { Text(if (isEn) "Cancel" else "取消") }
            },
        )
    }
}

private fun doImportWorlds(
    versionDir: File,
    versionId: String,
    minecraftDir: String,
    comMojang: File,
    isEn: Boolean,
): Triple<String, Boolean, Int> {
    return try {
        val chooser = javax.swing.JFileChooser()
        chooser.dialogTitle = if (isEn) "Select World Files (.mcworld / .mctemplate / .zip)" else "选择地图文件 (.mcworld / .mctemplate / .zip)"
        chooser.isMultiSelectionEnabled = true
        chooser.fileFilter = javax.swing.filechooser.FileNameExtensionFilter(
            "Minecraft 地图文件", "mcworld", "mctemplate", "zip",
        )
        if (chooser.showOpenDialog(null) != javax.swing.JFileChooser.APPROVE_OPTION) {
            return Triple(if (isEn) "Cancelled" else "已取消", false, 0)
        }
        val files = chooser.selectedFiles ?: return Triple(if (isEn) "No file selected" else "未选择文件", false, 0)

        var importedCount = 0
        val names = mutableListOf<String>()
        val failed = mutableListOf<String>()
        for (f in files) {
            runCatching {
                val res = BedrockPackAndWorldManager.analyzeAndImportArchive(
                    archiveFile = f,
                    versionId = versionId,
                    versionDir = versionDir,
                    minecraftDir = minecraftDir,
                    contentTypeHint = "map",
                )
                importedCount += res.items.size
                res.items.forEach { names += it.name }
            }.onFailure { failed.add(f.name) }
        }
        if (importedCount > 0) {
            BedrockLaunchEngine().syncComMojangJunctionsForImport(comMojang, versionId)
        }
        when {
            failed.isEmpty() -> Triple(
                if (isEn) "✓ Imported $importedCount world(s): ${names.joinToString()}"
                else "✓ 成功导入 $importedCount 个地图: ${names.joinToString("、")}",
                false,
                importedCount,
            )
            importedCount == 0 -> Triple(
                if (isEn) "Import failed: ${failed.joinToString()}" else "导入失败: ${failed.joinToString()}",
                true,
                0,
            )
            else -> Triple(
                if (isEn) "Partial import ($importedCount succeeded, ${failed.size} failed)"
                else "部分成功：$importedCount 个成功，${failed.size} 个失败（${failed.joinToString()}）",
                true,
                importedCount,
            )
        }
    } catch (e: Exception) {
        Triple(if (isEn) "Import error: ${e.message}" else "导入失败: ${e.message}", true, 0)
    }
}

private fun doExportWorld(worldDir: File, levelName: String, isEn: Boolean): Pair<String, Boolean> {
    return try {
        val safeFileName = levelName.replace(Regex("[\\\\/:*?\"<>|]"), "_").ifBlank { worldDir.name }
        val chooser = javax.swing.JFileChooser()
        chooser.dialogTitle = if (isEn) "Export world as .mcworld" else "导出地图为 .mcworld"
        chooser.selectedFile = File("$safeFileName.mcworld")
        chooser.fileFilter = javax.swing.filechooser.FileNameExtensionFilter("Minecraft 地图文件", "mcworld")
        if (chooser.showSaveDialog(null) != javax.swing.JFileChooser.APPROVE_OPTION) {
            return (if (isEn) "Cancelled" else "已取消") to false
        }
        var dest = chooser.selectedFile ?: return (if (isEn) "No path selected" else "未选择保存路径") to true
        if (!dest.name.endsWith(".mcworld", ignoreCase = true)) dest = File(dest.parent, "${dest.name}.mcworld")
        BedrockPackAndWorldManager.exportDirectoryAsZip(worldDir, dest)
        (if (isEn) "✓ Exported to ${dest.absolutePath}" else "✓ 已导出到 ${dest.absolutePath}") to false
    } catch (e: Exception) {
        (if (isEn) "Export failed: ${e.message}" else "导出失败: ${e.message}") to true
    }
}

private fun formatWorldSize(bytes: Long): String = when {
    bytes >= 1_048_576 -> "${"%.1f".format(bytes / 1_048_576.0)} MB"
    bytes >= 1_024 -> "${"%.0f".format(bytes / 1_024.0)} KB"
    else -> "$bytes B"
}
