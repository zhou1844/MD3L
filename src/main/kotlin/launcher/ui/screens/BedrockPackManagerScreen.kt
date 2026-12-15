package launcher.ui.screens

import androidx.compose.foundation.Image
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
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
import launcher.core.BedrockPackAndWorldManager.BedrockPackKind
import launcher.core.BedrockPackAndWorldManager.ScannedPackInfo
import launcher.ui.layout.Navigator
import java.io.File

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BedrockPackManagerScreen(versionId: String, versionDir: String, packType: String) {
    val scope = rememberCoroutineScope()
    val isEn = launcher.ui.theme.ThemeState.language == "en"

    val initialFilter: BedrockPackKind? = remember(packType) {
        when (packType) {
            "behavior_packs" -> BedrockPackKind.Behavior
            "resource_packs" -> BedrockPackKind.Resource
            "skin_packs" -> BedrockPackKind.Skin
            "world_templates" -> BedrockPackKind.WorldTemplate
            else -> null
        }
    }

    var activeFilter by remember(packType) { mutableStateOf<BedrockPackKind?>(initialFilter) }
    var searchQuery by remember { mutableStateOf("") }
    var packs by remember { mutableStateOf<List<ScannedPackInfo>>(emptyList()) }
    var isLoading by remember { mutableStateOf(true) }
    var statusMessage by remember { mutableStateOf("") }
    var statusIsError by remember { mutableStateOf(false) }
    var confirmDeleteTarget by remember { mutableStateOf<ScannedPackInfo?>(null) }
    var exportingPackPath by remember { mutableStateOf<String?>(null) }

    val vDirFile = remember(versionDir) { File(versionDir) }
    val minecraftDir = remember(versionDir) { vDirFile.parentFile?.parentFile?.absolutePath.orEmpty() }

    fun resolveProfileDir(): File {
        val canonical = BedrockPackAndWorldManager.resolveComMojangDir(minecraftDir, versionId, vDirFile)
        val hasAny = listOf("behavior_packs", "resource_packs", "skin_packs", "world_templates")
            .any { File(canonical, it).listFiles()?.isNotEmpty() == true }
        if (!hasAny) {
            val junctionTarget = BedrockLaunchEngine().resolveActiveJunctionTarget()
            if (junctionTarget != null && junctionTarget.isDirectory) {
                val junctionHasAny = listOf("behavior_packs", "resource_packs", "skin_packs", "world_templates")
                    .any { File(junctionTarget, it).listFiles()?.isNotEmpty() == true }
                if (junctionHasAny) return junctionTarget
            }
        }
        return canonical
    }

    fun refresh() {
        isLoading = true
        scope.launch(Dispatchers.IO) {
            val comMojang = resolveProfileDir()
            val scanned = BedrockPackAndWorldManager.scanPacks(comMojang, kindFilter = null)
            withContext(Dispatchers.Main) {
                packs = scanned
                isLoading = false
            }
        }
    }

    LaunchedEffect(versionId, packType) { refresh() }

    val displayedPacks = remember(packs, activeFilter, searchQuery) {
        val q = searchQuery.trim().lowercase()
        packs.filter { p ->
            (activeFilter == null || p.kind == activeFilter) &&
                (q.isBlank() ||
                    p.displayName.lowercase().contains(q) ||
                    p.description.lowercase().contains(q) ||
                    p.folderName.lowercase().contains(q) ||
                    p.uuid.lowercase().contains(q))
        }
    }

    val title = if (isEn) {
        when (activeFilter) {
            BedrockPackKind.Behavior -> "Behavior Packs"
            BedrockPackKind.Resource -> "Resource Packs"
            BedrockPackKind.Skin -> "Skin Packs"
            BedrockPackKind.WorldTemplate -> "World Templates"
            else -> "Addon & Pack Manager"
        }
    } else {
        when (activeFilter) {
            BedrockPackKind.Behavior -> "行为包管理"
            BedrockPackKind.Resource -> "资源包管理"
            BedrockPackKind.Skin -> "皮肤包管理"
            BedrockPackKind.WorldTemplate -> "世界模板管理"
            else -> "Addon 与资源包管理"
        }
    }

    fun triggerImport() {
        scope.launch(Dispatchers.IO) {
            val (msg, isErr, importedCount) = doSmartImportPacks(
                versionDir = vDirFile,
                versionId = versionId,
                minecraftDir = minecraftDir,
                comMojang = resolveProfileDir(),
                kindHint = activeFilter,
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
                Text(title, style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold))
                Text(
                    (if (isEn) "Version: $versionId  ·  ${displayedPacks.size}/${packs.size} packs"
                    else "版本: $versionId  ·  显示 ${displayedPacks.size}/${packs.size} 项"),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            FilledTonalButton(
                onClick = { triggerImport() },
                shape = RoundedCornerShape(12.dp),
            ) {
                Icon(Icons.Filled.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text(if (isEn) "Smart Import" else "智能导入")
            }
            Spacer(Modifier.width(6.dp))
            IconButton(onClick = { refresh() }) {
                Icon(Icons.Filled.Refresh, contentDescription = "刷新", tint = MaterialTheme.colorScheme.primary)
            }
        }

        Spacer(Modifier.height(10.dp))

        // 分类筛选 + 搜索栏
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            LazyRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.weight(1f),
            ) {
                val chips = listOf(
                    null to (if (isEn) "All (${packs.size})" else "全部 (${packs.size})"),
                    BedrockPackKind.Resource to (if (isEn) "Resource (${packs.count { it.kind == BedrockPackKind.Resource }})" else "资源包 (${packs.count { it.kind == BedrockPackKind.Resource }})"),
                    BedrockPackKind.Behavior to (if (isEn) "Behavior (${packs.count { it.kind == BedrockPackKind.Behavior }})" else "行为包 (${packs.count { it.kind == BedrockPackKind.Behavior }})"),
                    BedrockPackKind.Skin to (if (isEn) "Skins (${packs.count { it.kind == BedrockPackKind.Skin }})" else "皮肤 (${packs.count { it.kind == BedrockPackKind.Skin }})"),
                    BedrockPackKind.WorldTemplate to (if (isEn) "Templates (${packs.count { it.kind == BedrockPackKind.WorldTemplate }})" else "模板 (${packs.count { it.kind == BedrockPackKind.WorldTemplate }})"),
                )
                items(chips) { (kind, label) ->
                    FilterChip(
                        selected = activeFilter == kind,
                        onClick = { activeFilter = kind },
                        label = { Text(label, style = MaterialTheme.typography.labelMedium) },
                        shape = RoundedCornerShape(10.dp),
                    )
                }
            }
            OutlinedTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                placeholder = { Text(if (isEn) "Search name / UUID..." else "搜索名称 / UUID...", style = MaterialTheme.typography.bodySmall) },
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
                modifier = Modifier.width(230.dp),
            )
        }

        Spacer(Modifier.height(8.dp))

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
        } else if (displayedPacks.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(Icons.Filled.Inbox, contentDescription = null, modifier = Modifier.size(56.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.3f))
                    Spacer(Modifier.height(8.dp))
                    Text(
                        if (packs.isEmpty()) (if (isEn) "No packs installed" else "当前版本暂无资源/行为/皮肤包")
                        else (if (isEn) "No matching packs" else "没有匹配的包"),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(8.dp))
                    FilledTonalButton(
                        onClick = { triggerImport() },
                        shape = RoundedCornerShape(10.dp),
                    ) {
                        Icon(Icons.Filled.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(if (isEn) "Import (.mcpack / .mcaddon / .zip)" else "导入 (.mcpack / .mcaddon / .zip)")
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
                    items(displayedPacks, key = { "${it.kind.folderName}/${it.folderName}" }) { pack ->
                        ElevatedCard(
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.fillMaxWidth(),
                            colors = CardDefaults.elevatedCardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                val packIconBitmap: ImageBitmap? = remember(pack.iconFile?.absolutePath) {
                                    pack.iconFile?.let { f ->
                                        runCatching {
                                            org.jetbrains.skia.Image.makeFromEncoded(f.readBytes()).toComposeImageBitmap()
                                        }.getOrNull()
                                    }
                                }
                                val (containerColor, contentColor, fallbackIcon) = when (pack.kind) {
                                    BedrockPackKind.Behavior -> Triple(
                                        MaterialTheme.colorScheme.primaryContainer,
                                        MaterialTheme.colorScheme.onPrimaryContainer,
                                        Icons.Filled.Code,
                                    )
                                    BedrockPackKind.Skin -> Triple(
                                        MaterialTheme.colorScheme.secondaryContainer,
                                        MaterialTheme.colorScheme.onSecondaryContainer,
                                        Icons.Filled.Face,
                                    )
                                    BedrockPackKind.WorldTemplate -> Triple(
                                        MaterialTheme.colorScheme.surfaceVariant,
                                        MaterialTheme.colorScheme.onSurfaceVariant,
                                        Icons.Filled.Map,
                                    )
                                    else -> Triple(
                                        MaterialTheme.colorScheme.tertiaryContainer,
                                        MaterialTheme.colorScheme.onTertiaryContainer,
                                        Icons.Filled.Image,
                                    )
                                }
                                Box(
                                    modifier = Modifier.size(44.dp).clip(RoundedCornerShape(10.dp)).background(containerColor),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    if (packIconBitmap != null) {
                                        Image(
                                            bitmap = packIconBitmap,
                                            contentDescription = null,
                                            modifier = Modifier.fillMaxSize().clip(RoundedCornerShape(10.dp)),
                                            contentScale = ContentScale.Crop,
                                        )
                                    } else {
                                        Icon(fallbackIcon, contentDescription = null, modifier = Modifier.size(22.dp), tint = contentColor)
                                    }
                                }
                                Spacer(Modifier.width(12.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        Text(
                                            pack.displayName,
                                            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f, fill = false),
                                        )
                                        Surface(
                                            shape = RoundedCornerShape(6.dp),
                                            color = containerColor.copy(alpha = 0.7f),
                                        ) {
                                            Text(
                                                if (isEn) pack.kind.name else pack.kind.label,
                                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                                style = MaterialTheme.typography.labelSmall,
                                                color = contentColor,
                                            )
                                        }
                                        if (pack.version.isNotBlank()) {
                                            Text(
                                                "v${pack.version}",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.primary,
                                            )
                                        }
                                    }
                                    if (pack.description.isNotBlank()) {
                                        Text(
                                            pack.description,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    Text(
                                        buildString {
                                            append(formatSize(pack.sizeBytes))
                                            append("  ·  ${pack.folderName}")
                                            if (pack.uuid.isNotBlank()) append("  ·  ${pack.uuid.take(8)}")
                                        },
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.75f),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }

                                val isExporting = exportingPackPath == pack.dir.absolutePath
                                IconButton(
                                    onClick = {
                                        if (!isExporting) {
                                            exportingPackPath = pack.dir.absolutePath
                                            scope.launch(Dispatchers.IO) {
                                                val (msg, isErr) = doExportPack(pack, isEn)
                                                withContext(Dispatchers.Main) {
                                                    exportingPackPath = null
                                                    statusMessage = msg
                                                    statusIsError = isErr
                                                }
                                            }
                                        }
                                    },
                                    modifier = Modifier.size(36.dp),
                                ) {
                                    if (isExporting) {
                                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                                    } else {
                                        Icon(
                                            Icons.Filled.FileUpload,
                                            contentDescription = if (isEn) "Export .mcpack" else "导出为 .mcpack",
                                            tint = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.size(18.dp),
                                        )
                                    }
                                }
                                IconButton(
                                    onClick = { confirmDeleteTarget = pack },
                                    modifier = Modifier.size(36.dp),
                                ) {
                                    Icon(Icons.Filled.DeleteOutline, contentDescription = "删除", tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(18.dp))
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

    // 删除确认对话框
    val target = confirmDeleteTarget
    if (target != null) {
        AlertDialog(
            onDismissRequest = { confirmDeleteTarget = null },
            title = { Text(if (isEn) "Delete ${target.displayName}?" else "删除「${target.displayName}」？") },
            text = { Text(if (isEn) "This action is irreversible and will remove the pack from ${target.kind.folderName}." else "此操作不可恢复，将从 ${target.kind.folderName} 目录中永久删除该包。") },
            confirmButton = {
                Button(
                    onClick = {
                        confirmDeleteTarget = null
                        scope.launch(Dispatchers.IO) {
                            val deleted = if (target.dir.isDirectory) target.dir.deleteRecursively() else target.dir.delete()
                            withContext(Dispatchers.Main) {
                                statusIsError = !deleted
                                statusMessage = if (deleted) (if (isEn) "Deleted: ${target.displayName}" else "已删除: ${target.displayName}")
                                else (if (isEn) "Delete failed" else "删除失败")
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

private fun doSmartImportPacks(
    versionDir: File,
    versionId: String,
    minecraftDir: String,
    comMojang: File,
    kindHint: BedrockPackKind?,
    isEn: Boolean,
): Triple<String, Boolean, Int> {
    return try {
        val chooser = javax.swing.JFileChooser()
        chooser.dialogTitle = if (isEn) "Select Bedrock Packages" else "选择基岩版资源/行为包 (.mcpack / .mcaddon / .zip / .mcworld)"
        chooser.isMultiSelectionEnabled = true
        chooser.fileFilter = javax.swing.filechooser.FileNameExtensionFilter(
            "Bedrock Packages (.mcpack, .mcaddon, .mcworld, .mctemplate, .zip)",
            "mcpack", "mcaddon", "mcworld", "mctemplate", "zip",
        )
        if (chooser.showOpenDialog(null) != javax.swing.JFileChooser.APPROVE_OPTION) {
            return Triple(if (isEn) "Cancelled" else "已取消", false, 0)
        }
        val files = chooser.selectedFiles ?: return Triple(if (isEn) "No file selected" else "未选择文件", false, 0)
        val hint = when (kindHint) {
            BedrockPackKind.Resource -> "texture_pack"
            BedrockPackKind.Behavior -> "addon"
            BedrockPackKind.Skin -> "skin"
            BedrockPackKind.WorldTemplate -> "map"
            else -> ""
        }
        val importedItems = mutableListOf<String>()
        val failed = mutableListOf<String>()
        for (f in files) {
            runCatching {
                val res = BedrockPackAndWorldManager.analyzeAndImportArchive(
                    archiveFile = f,
                    versionId = versionId,
                    versionDir = versionDir,
                    minecraftDir = minecraftDir,
                    contentTypeHint = hint,
                )
                res.items.forEach { importedItems += "${it.name}(${it.kind.label})" }
            }.onFailure {
                failed += "${f.name}: ${it.message}"
            }
        }
        if (importedItems.isNotEmpty()) {
            BedrockLaunchEngine().syncComMojangJunctionsForImport(comMojang, versionId)
        }
        when {
            failed.isEmpty() -> Triple(
                if (isEn) "✓ Imported ${importedItems.size} item(s): ${importedItems.joinToString(", ")}"
                else "✓ 成功自动识别并导入 ${importedItems.size} 项: ${importedItems.joinToString("、")}",
                false,
                importedItems.size,
            )
            importedItems.isEmpty() -> Triple(
                if (isEn) "Import failed: ${failed.joinToString()}" else "导入失败: ${failed.joinToString()}",
                true,
                0,
            )
            else -> Triple(
                if (isEn) "Partial import (${importedItems.size} succeeded, ${failed.size} failed): ${failed.joinToString()}"
                else "部分成功 (${importedItems.size} 项成功，${failed.size} 个失败): ${failed.joinToString()}",
                true,
                importedItems.size,
            )
        }
    } catch (e: Exception) {
        Triple(if (isEn) "Import error: ${e.message}" else "导入异常: ${e.message}", true, 0)
    }
}

private fun doExportPack(pack: ScannedPackInfo, isEn: Boolean): Pair<String, Boolean> {
    return try {
        val ext = if (pack.kind == BedrockPackKind.WorldTemplate) "mctemplate" else "mcpack"
        val safeName = pack.displayName.replace(Regex("[\\\\/:*?\"<>|]"), "_").ifBlank { pack.folderName }
        val chooser = javax.swing.JFileChooser()
        chooser.dialogTitle = if (isEn) "Export as .$ext" else "导出为 .$ext"
        chooser.selectedFile = File("$safeName.$ext")
        chooser.fileFilter = javax.swing.filechooser.FileNameExtensionFilter("Bedrock Pack (.$ext)", ext)
        if (chooser.showSaveDialog(null) != javax.swing.JFileChooser.APPROVE_OPTION) {
            return (if (isEn) "Cancelled" else "已取消") to false
        }
        var dest = chooser.selectedFile ?: return (if (isEn) "No destination selected" else "未选择保存路径") to true
        if (!dest.name.endsWith(".$ext", ignoreCase = true)) {
            dest = File(dest.parent, "${dest.name}.$ext")
        }
        BedrockPackAndWorldManager.exportDirectoryAsZip(pack.dir, dest)
        (if (isEn) "✓ Exported to ${dest.absolutePath}" else "✓ 已导出到 ${dest.absolutePath}") to false
    } catch (e: Exception) {
        (if (isEn) "Export failed: ${e.message}" else "导出失败: ${e.message}") to true
    }
}

private fun formatSize(bytes: Long): String = when {
    bytes >= 1_048_576 -> "${"%.1f".format(bytes / 1_048_576.0)} MB"
    bytes >= 1_024 -> "${"%.0f".format(bytes / 1_024.0)} KB"
    else -> "$bytes B"
}
