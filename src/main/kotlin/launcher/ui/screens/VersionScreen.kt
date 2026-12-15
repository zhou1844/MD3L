package launcher.ui.screens

import launcher.ui.layout.NavBarScrollState
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import launcher.core.*
import launcher.ui.components.VersionIcon
import java.awt.Desktop
import java.io.File
import kotlin.text.Charsets

@Composable
private fun VersionPill(label: String, selected: Boolean, onClick: () -> Unit) {
    val bg = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerHigh
    val fg = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant
    Box(
        modifier = Modifier.clip(RoundedCornerShape(20.dp)).background(bg).clickable(onClick = onClick).padding(horizontal = 14.dp, vertical = 7.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, style = MaterialTheme.typography.labelMedium.copy(fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal), color = fg)
    }
}

private object VersionScreenState {
    var filterBedrock by androidx.compose.runtime.mutableStateOf(false)
    var filterType by androidx.compose.runtime.mutableStateOf<LoaderType?>(null)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VersionScreen() {
    val scope = rememberCoroutineScope()
    val isEn = launcher.ui.theme.ThemeState.language == "en"
    val repoVersions by VersionRepository.versions.collectAsState()
    var isLoading by remember { mutableStateOf(true) }
    var filterType by VersionScreenState::filterType
    var filterBedrock by VersionScreenState::filterBedrock
    var searchQuery by remember { mutableStateOf("") }
    var bedrockVersions by remember { mutableStateOf<List<LocalVersion>>(emptyList()) }
    val bedrockDownloading by BedrockDownloadManager.downloadingVersions.collectAsState()
    val bedrockDownloadResults by BedrockDownloadManager.downloadResults.collectAsState()

    // BottomSheet 状态
    var selectedVersion by remember { mutableStateOf<LocalVersion?>(null) }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var showSheet by remember { mutableStateOf(false) }
    var sheetMessage by remember { mutableStateOf("") }
    var renameText by remember { mutableStateOf("") }

    fun refresh() {
        isLoading = true
        scope.launch {
            val settings = AppSettings.load()
            VersionRepository.invalidateCache(settings.minecraftDir)
            bedrockVersions = VersionScanner.scanBedrock(settings.minecraftDir)
            isLoading = false
        }
    }

    LaunchedEffect(Unit) { refresh() }
    LaunchedEffect(bedrockDownloading, bedrockDownloadResults) {
        if (bedrockDownloading.isNotEmpty() || bedrockDownloadResults.isEmpty()) return@LaunchedEffect
        refresh()
    }
    // 监听所有下载任务完成，当 Java 版本安装完成时自动刷新版本列表
    val downloadTasks by DownloadHub.tasks.collectAsState()
    LaunchedEffect(downloadTasks) {
        val hasJustCompletedJava = downloadTasks.any { t ->
            t.type == DownloadHub.TaskType.JavaVersion &&
            (t.status == DownloadHub.TaskStatus.Done || t.status == DownloadHub.TaskStatus.Error)
        }
        if (hasJustCompletedJava) {
            refresh()
        }
    }

    // 使用 derivedStateOf 缓存过滤结果，避免每次重组都重新计算
    val filteredVersions by remember {
        derivedStateOf {
            val allVersions = when {
                filterBedrock -> bedrockVersions
                filterType == null -> repoVersions + bedrockVersions
                else -> repoVersions
            }
            allVersions.filter { v ->
                (filterBedrock || filterType == null || v.loaderType == filterType) &&
                        (searchQuery.isBlank() || v.id.contains(searchQuery, ignoreCase = true))
            }
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        // 标题区
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier.size(44.dp).clip(RoundedCornerShape(14.dp))
                    .background(MaterialTheme.colorScheme.primaryContainer),
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Filled.Storage, null, modifier = Modifier.size(24.dp), tint = MaterialTheme.colorScheme.onPrimaryContainer)
            }
            Spacer(Modifier.width(12.dp))
            Column {
                Text(if (isEn) "Version Manager" else "本地版本管理", style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold))
                Text(if (isEn) "${repoVersions.size + bedrockVersions.size} versions · tap to manage" else "共 ${repoVersions.size + bedrockVersions.size} 个版本 · 点击卡片管理", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Spacer(Modifier.height(16.dp))

        // 搜索栏
        OutlinedTextField(
            value = searchQuery,
            onValueChange = { searchQuery = it },
            placeholder = { Text(if (isEn) "Search version…" else "搜索版本名称…") },
            leadingIcon = { Icon(Icons.Filled.Search, null, modifier = Modifier.size(20.dp)) },
            trailingIcon = { if (searchQuery.isNotBlank()) IconButton(onClick = { searchQuery = "" }) { Icon(Icons.Filled.Clear, null, modifier = Modifier.size(18.dp)) } },
            singleLine = true,
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth(),
            textStyle = MaterialTheme.typography.bodyMedium,
        )
        Spacer(Modifier.height(10.dp))

        // 过滤 Pills + 操作按钮
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            val filterTypes = listOf(null to "全部", LoaderType.Vanilla to "原版", LoaderType.Forge to "Forge", LoaderType.NeoForge to "NeoForge", LoaderType.Fabric to "Fabric", null to "基岩版")
            LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.weight(1f)) {
                filterTypes.forEach { (type, label) ->
                    item(key = label) {
                        val isBedrock = label == "基岩版"
                        VersionPill(
                            label = label,
                            selected = if (isBedrock) filterBedrock else filterType == type && !filterBedrock,
                        ) {
                            if (isBedrock) { filterBedrock = !filterBedrock; if (filterBedrock) filterType = null }
                            else { filterType = type; filterBedrock = false }
                        }
                    }
                }
            }
            Spacer(Modifier.width(8.dp))
            FilledTonalButton(
                onClick = {
                    scope.launch {
                        val file = withContext(Dispatchers.IO) {
                            chooseFileDialog("导入整合包 / 基岩版包", "*.zip;*.mrpack;*.md3l;*.md3lbackup;*.appx;*.msixvc;*.msixbundle;*.appxbundle;*.msix", load = true)
                        }
                        if (file != null) {
                            val settings = withContext(Dispatchers.IO) { AppSettings.load() }
                            val ext = file.extension.lowercase()
                            if (ext == "md3lbackup") {
                                val importTaskId = "bedrock_restore_${file.absolutePath.hashCode()}_${System.currentTimeMillis()}"
                                DownloadHub.upsert(DownloadHub.HubTask(id = importTaskId, name = "恢复基岩版备份 ${file.name}", type = DownloadHub.TaskType.ResourceDownload, step = "准备恢复备份", fraction = 0f))
                                val importScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO + kotlinx.coroutines.SupervisorJob())
                                importScope.launch {
                                    val result = BedrockExportManager.restoreBackup(file, settings.minecraftDir) { msg ->
                                        DownloadHub.upsert(DownloadHub.HubTask(id = importTaskId, name = "恢复基岩版备份 ${file.name}", type = DownloadHub.TaskType.ResourceDownload, step = msg, fraction = 0.5f))
                                    }
                                    DownloadHub.upsert(DownloadHub.HubTask(id = importTaskId, name = "恢复基岩版备份 ${file.name}", type = DownloadHub.TaskType.ResourceDownload, status = if ("成功" in result) DownloadHub.TaskStatus.Done else DownloadHub.TaskStatus.Error, step = result, fraction = if ("成功" in result) 1f else 0f, error = if ("成功" in result) "" else result))
                                    runCatching { refresh() }
                                }
                            } else if (ext == "md3l") {
                                // .md3l 需要目标版本：弹出提示让用户先选中版本后从版本管理面板导入
                                sheetMessage = "请在版本管理面板中选择目标基岩版版本后使用导入功能，或将 .md3l 文件拖入版本列表"
                            } else if (ext in setOf("appx", "msixvc", "msixbundle", "appxbundle", "msix")) {
                                // 直接导入基岩版包文件 — 解压至 bedrock_versions/<version>
                                val versionName = file.nameWithoutExtension
                                    .replace(Regex("^Minecraft[-.]"), "")
                                    .replace(Regex("^Microsoft\\.MinecraftUWP[-_]"), "")
                                    .replace(Regex("_(?:x64|x86|arm64|neutral)__[0-9a-fA-F]+\$"), "")
                                sheetMessage = "正在导入基岩版包 $versionName ..."
                                // installFromFile 内部通过 emit() 自动更新 DownloadHub 进度（含逐文件百分比提示）
                                val result = BedrockDownloadManager.installFromFile(file, versionName)
                                sheetMessage = result
                                runCatching { refresh() }
                            } else {
                                val importTaskId = "manual_modpack_import_${file.absolutePath.hashCode()}_${System.currentTimeMillis()}"
                                DownloadHub.upsert(DownloadHub.HubTask(id = importTaskId, name = "导入整合包 ${file.name}", type = DownloadHub.TaskType.ResourceDownload, step = "准备导入整合包", fraction = 0f))
                                val importScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO + kotlinx.coroutines.SupervisorJob())
                                importScope.launch {
                                    val result = ModpackManager.importMrpack(file, settings.minecraftDir) { step, fraction ->
                                        runCatching { sheetMessage = step }
                                        DownloadHub.upsert(DownloadHub.HubTask(id = importTaskId, name = "导入整合包 ${file.name}", type = DownloadHub.TaskType.ResourceDownload, step = step, fraction = fraction.coerceIn(0f, 1f)))
                                    }
                                    DownloadHub.upsert(DownloadHub.HubTask(id = importTaskId, name = "导入整合包 ${file.name}", type = DownloadHub.TaskType.ResourceDownload, status = if ("成功" in result) DownloadHub.TaskStatus.Done else DownloadHub.TaskStatus.Error, step = result, fraction = if ("成功" in result) 1f else 0f, error = if ("成功" in result) "" else result))
                                    runCatching { sheetMessage = result }
                                    runCatching { refresh() }
                                }
                            }
                        }
                    }
                },
                shape = RoundedCornerShape(14.dp),
            ) {
                Icon(Icons.Filled.UploadFile, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(4.dp))
                Text(if (isEn) "Import" else "导入")
            }
            Spacer(Modifier.width(4.dp))
            FilledTonalIconButton(onClick = { refresh() }, shape = RoundedCornerShape(14.dp)) {
                Icon(Icons.Filled.Refresh, contentDescription = "刷新", modifier = Modifier.size(18.dp))
            }
        }
        Spacer(Modifier.height(12.dp))

        // 版本列表
        if (isLoading) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    CircularProgressIndicator(modifier = Modifier.size(36.dp), strokeWidth = 3.dp)
                    Text(if (isEn) "Loading versions…" else "加载版本列表…", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        } else if (filteredVersions.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Box(Modifier.size(80.dp).clip(RoundedCornerShape(28.dp)).background(MaterialTheme.colorScheme.surfaceContainerHighest), contentAlignment = Alignment.Center) {
                        Icon(Icons.Filled.Inbox, null, modifier = Modifier.size(40.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f))
                    }
                    Text(if (isEn) "No versions found" else "没有找到匹配的版本", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(if (isEn) (if (searchQuery.isBlank()) "Download or import a version to get started" else "Try different keywords") else (if (searchQuery.isBlank()) "下载或导入版本后将在此显示" else "试试其他关键词"), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f))
                }
            }
        } else {
            val gridState = rememberLazyGridState()
            // 监听网格滚动位置，更新底栏淡出隐藏状态
            LaunchedEffect(gridState) {
                snapshotFlow {
                    val canScrollForward = gridState.canScrollForward
                    val layoutInfo = gridState.layoutInfo
                    val firstVisible = layoutInfo.visibleItemsInfo.firstOrNull()
                    val totalItems = layoutInfo.totalItemsCount
                    Triple(canScrollForward, firstVisible?.index ?: 0, totalItems)
                }.collect { (canScrollForward, firstIdx, totalItems) ->
                    NavBarScrollState.scrollFraction.value = when {
                        totalItems == 0 -> 0f
                        // 内容太少不足以滚动 → 保持导航栏可见
                        !canScrollForward && firstIdx == 0 -> 0f
                        !canScrollForward -> 1f
                        else -> (firstIdx.toFloat() / totalItems.toFloat()).coerceIn(0f, 0.99f)
                    }
                }
            }
            Box(modifier = Modifier.fillMaxSize()) {
                LazyVerticalGrid(
                    columns = GridCells.Adaptive(minSize = 280.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    state = gridState,
                    modifier = Modifier.fillMaxSize().padding(end = 8.dp),
                ) {
                    items(filteredVersions, key = { it.id }) { version ->
                        VersionCard(
                            version = version,
                            onClick = {
                                selectedVersion = version
                                renameText = version.id
                                sheetMessage = ""
                                showSheet = true
                            },
                        )
                    }
                }
                VerticalScrollbar(
                    adapter = rememberScrollbarAdapter(gridState),
                    modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight(),
                )
            }
        }
    }

    // ModalBottomSheet: 版本管理面板
    if (showSheet && selectedVersion != null) {
        val ver = selectedVersion!!
        ModalBottomSheet(
            onDismissRequest = { showSheet = false },
            sheetState = sheetState,
            shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp),
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        ) {
            val sheetScrollState = rememberScrollState()
            Column(modifier = Modifier.fillMaxWidth().verticalScroll(sheetScrollState).padding(horizontal = 24.dp, vertical = 8.dp)) {
                // 标题
                Text(ver.id, style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold))
                Text("${ver.loaderType.name} · ${ver.type}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(20.dp))

                // 重命名（仅 Java 版支持）
                if (ver.type != "bedrock") {
                    Text(if (isEn) "Rename Version" else "重命名版本", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold))
                    Spacer(Modifier.height(8.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(
                            value = renameText,
                            onValueChange = { renameText = it },
                            singleLine = true,
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.weight(1f),
                            label = { Text(if (isEn) "New name" else "新名称") },
                        )
                        Spacer(Modifier.width(8.dp))
                        FilledTonalButton(
                            onClick = {
                                if (renameText.isNotBlank() && renameText.trim() != ver.id) {
                                    scope.launch {
                                        val settings = AppSettings.load()
                                        sheetMessage = VersionRepository.atomicRename(ver, renameText.trim(), settings.minecraftDir)
                                        if ("成功" in sheetMessage) {
                                            showSheet = false
                                            selectedVersion = null
                                            refresh()
                                        }
                                    }
                                } else {
                                    sheetMessage = "名称相同，无需重命名"
                                }
                            },
                            shape = RoundedCornerShape(12.dp),
                        ) {
                            Icon(Icons.Filled.Check, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(if (isEn) "Confirm" else "确认")
                        }
                    }
                    Spacer(Modifier.height(16.dp))
                }

                // 自定义 Java 路径（仅 Java 版支持）
                if (ver.type != "bedrock") {
                    Text(if (isEn) "Custom Java Path (optional)" else "自定义 Java 路径（可选）", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold))
                    Spacer(Modifier.height(8.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(
                            value = ver.customJavaPath,
                            onValueChange = { newPath ->
                                selectedVersion = ver.copy(customJavaPath = newPath)
                                // 自动保存到 .md3l_java 文件
                                scope.launch(Dispatchers.IO) {
                                    val javaCfgFile = File(ver.versionDir, ".md3l_java")
                                    if (newPath.isBlank()) {
                                        javaCfgFile.delete()
                                    } else {
                                        javaCfgFile.writeText(newPath, Charsets.UTF_8)
                                    }
                                }
                            },
                            singleLine = true,
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.weight(1f),
                            label = { Text(if (isEn) "Java executable path" else "Java 可执行文件路径") },
                            placeholder = { Text(if (isEn) "Leave empty to use global setting" else "留空则使用全局设置") },
                        )
                        Spacer(Modifier.width(8.dp))
                        FilledTonalIconButton(
                            onClick = {
                                scope.launch {
                                    val chosen = withContext(Dispatchers.IO) {
                                        val chooser = javax.swing.JFileChooser()
                                        chooser.dialogTitle = if (isEn) "Select Java Executable" else "选择 Java 可执行文件"
                                        chooser.fileFilter = object : javax.swing.filechooser.FileFilter() {
                                            override fun accept(f: File?): Boolean =
                                                f != null && (f.isDirectory || f.name.endsWith(".exe", ignoreCase = true))
                                            override fun getDescription(): String = "Java 可执行文件 (*.exe)"
                                        }
                                        if (chooser.showOpenDialog(null) == javax.swing.JFileChooser.APPROVE_OPTION) {
                                            chooser.selectedFile.absolutePath
                                        } else null
                                    }
                                    if (chosen != null) {
                                        selectedVersion = ver.copy(customJavaPath = chosen)
                                        // 自动保存
                                        withContext(Dispatchers.IO) {
                                            File(ver.versionDir, ".md3l_java").writeText(chosen, Charsets.UTF_8)
                                        }
                                        sheetMessage = if (isEn) "Custom Java path saved" else "自定义 Java 路径已保存"
                                    }
                                }
                            },
                            shape = RoundedCornerShape(12.dp),
                        ) {
                            Icon(Icons.Filled.FolderOpen, contentDescription = "浏览", modifier = Modifier.size(20.dp))
                        }
                        Spacer(Modifier.width(8.dp))
                        if (ver.customJavaPath.isNotBlank()) {
                            FilledTonalIconButton(
                                onClick = {
                                    selectedVersion = ver.copy(customJavaPath = "")
                                    // 自动清除
                                    scope.launch(Dispatchers.IO) {
                                        File(ver.versionDir, ".md3l_java").delete()
                                    }
                                    sheetMessage = if (isEn) "Custom Java path cleared" else "已清除自定义 Java 路径"
                                },
                                shape = RoundedCornerShape(12.dp),
                            ) {
                                Icon(Icons.Filled.Clear, contentDescription = "清除", modifier = Modifier.size(20.dp))
                            }
                        }
                    }
                    Spacer(Modifier.height(16.dp))
                }

                // 操作按钮
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    FilledTonalButton(
                        onClick = {
                            scope.launch(Dispatchers.IO) {
                                val dir = File(ver.versionDir)
                                if (dir.exists() && Desktop.isDesktopSupported()) {
                                    Desktop.getDesktop().open(dir)
                                }
                            }
                        },
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(Icons.Filled.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(if (isEn) "Open Folder" else "打开文件夹")
                    }

                    Button(
                        onClick = {
                            scope.launch {
                                val settings = AppSettings.load()
                                sheetMessage = VersionRepository.deleteVersion(ver, settings.minecraftDir)
                                showSheet = false
                                selectedVersion = null
                                refresh()
                            }
                        },
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.error,
                            contentColor = MaterialTheme.colorScheme.onError,
                        ),
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(Icons.Filled.DeleteForever, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(if (isEn) "Delete" else "彻底删除")
                    }
                }

                // Java 模组管理
                if (ver.type != "bedrock") {
                    Spacer(Modifier.height(16.dp))
                    FilledTonalButton(
                        onClick = {
                            showSheet = false
                            launcher.ui.layout.Navigator.navigate(
                                launcher.ui.nav.Route.JavaModManager(ver.id, ver.versionDir)
                            )
                        },
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(Icons.Filled.Extension, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(if (isEn) "Mod Management" else "模组管理")
                    }
                }

                if (ver.type != "bedrock") {
                    Spacer(Modifier.height(12.dp))
                    FilledTonalButton(
                        onClick = {
                            scope.launch(Dispatchers.IO) {
                                val target = chooseFileDialog("导出整合包", "*.zip", load = false, defaultName = "${ver.id}.zip")
                                if (target != null) {
                                    sheetMessage = ModpackManager.exportMrpack(ver, target)
                                }
                            }
                        },
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(Icons.Filled.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(if (isEn) "Export Modpack" else "导出整合包")
                    }
                }

                // 基岩版: 包管理
                if (ver.type == "bedrock") {
                    Spacer(Modifier.height(16.dp))
                    Text(if (isEn) "Pack Management" else "包管理", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold))
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        FilledTonalButton(
                            onClick = {
                                showSheet = false
                                launcher.ui.layout.Navigator.navigate(
                                    launcher.ui.nav.Route.BedrockPackManager(ver.id, ver.versionDir, "behavior_packs")
                                )
                            },
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.weight(1f),
                        ) {
                            Icon(Icons.Filled.Code, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(if (isEn) "Behavior Packs" else "行为包管理")
                        }
                        FilledTonalButton(
                            onClick = {
                                showSheet = false
                                launcher.ui.layout.Navigator.navigate(
                                    launcher.ui.nav.Route.BedrockPackManager(ver.id, ver.versionDir, "resource_packs")
                                )
                            },
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.weight(1f),
                        ) {
                            Icon(Icons.Filled.Image, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(if (isEn) "Resource Packs" else "资源包管理")
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    FilledTonalButton(
                        onClick = {
                            showSheet = false
                            launcher.ui.layout.Navigator.navigate(
                                launcher.ui.nav.Route.BedrockWorldManager(ver.id, ver.versionDir)
                            )
                        },
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(Icons.Filled.Public, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(if (isEn) "World Manager" else "地图管理")
                    }
                    Spacer(Modifier.height(8.dp))
                    FilledTonalButton(
                        onClick = {
                            showSheet = false
                            launcher.ui.layout.Navigator.navigate(
                                launcher.ui.nav.Route.BedrockModManager(ver.id, ver.versionDir)
                            )
                        },
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(Icons.Filled.Memory, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(if (isEn) "DLL & LeviLamina Mods" else "DLL / LeviLamina 模组管理")
                    }

                    Spacer(Modifier.height(16.dp))
                    Text(if (isEn) "Export / Backup" else "导出 / 备份", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold))
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        FilledTonalButton(
                            onClick = {
                                scope.launch(Dispatchers.IO) {
                                    val settings = AppSettings.load()
                                    val target = chooseFileDialog("导出 Addon", "*.mcaddon", load = false, defaultName = "${ver.id}.mcaddon")
                                    if (target != null) {
                                        val outFile = if (target.extension.isBlank()) File("${target.absolutePath}.mcaddon") else target
                                        val taskId = "bedrock_export_addon_${ver.id}_${System.currentTimeMillis()}"
                                        DownloadHub.upsert(DownloadHub.HubTask(id = taskId, name = "导出 Addon · ${ver.id}", type = DownloadHub.TaskType.ResourceDownload, step = "正在打包行为包和资源包…", fraction = 0f))
                                        showSheet = false
                                        val exportScope = kotlinx.coroutines.CoroutineScope(Dispatchers.IO + kotlinx.coroutines.SupervisorJob())
                                        exportScope.launch {
                                            val result = BedrockExportManager.exportAddon(ver.id, ver.versionDir, settings.minecraftDir, outFile)
                                            DownloadHub.upsert(DownloadHub.HubTask(id = taskId, name = "导出 Addon · ${ver.id}", type = DownloadHub.TaskType.ResourceDownload, status = if ("成功" in result) DownloadHub.TaskStatus.Done else DownloadHub.TaskStatus.Error, step = result, fraction = if ("成功" in result) 1f else 0f, error = if ("成功" in result) "" else result))
                                        }
                                    }
                                }
                            },
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.weight(1f),
                        ) {
                            Icon(Icons.Filled.Extension, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(if (isEn) "Export Addon" else "导出 Addon")
                        }
                        FilledTonalButton(
                            onClick = {
                                scope.launch(Dispatchers.IO) {
                                    val settings = AppSettings.load()
                                    val target = chooseFileDialog("导出整合包", "*.md3l", load = false, defaultName = "${ver.id}.md3l")
                                    if (target != null) {
                                        val outFile = if (target.extension.equals("md3l", ignoreCase = true)) target else File("${target.absolutePath}.md3l")
                                        val taskId = "bedrock_export_md3l_${ver.id}_${System.currentTimeMillis()}"
                                        DownloadHub.upsert(DownloadHub.HubTask(id = taskId, name = "导出整合包 · ${ver.id}", type = DownloadHub.TaskType.ResourceDownload, step = "正在打包整合包…", fraction = 0f))
                                        showSheet = false
                                        val exportScope = kotlinx.coroutines.CoroutineScope(Dispatchers.IO + kotlinx.coroutines.SupervisorJob())
                                        exportScope.launch {
                                            val result = BedrockExportManager.exportMd3lPack(ver.id, ver.versionDir, settings.minecraftDir, outFile)
                                            DownloadHub.upsert(DownloadHub.HubTask(id = taskId, name = "导出整合包 · ${ver.id}", type = DownloadHub.TaskType.ResourceDownload, status = if ("成功" in result) DownloadHub.TaskStatus.Done else DownloadHub.TaskStatus.Error, step = result, fraction = if ("成功" in result) 1f else 0f, error = if ("成功" in result) "" else result))
                                        }
                                    }
                                }
                            },
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.weight(1f),
                        ) {
                            Icon(Icons.Filled.Inventory2, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(if (isEn) "Export Modpack" else "导出整合包")
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    FilledTonalButton(
                        onClick = {
                            scope.launch(Dispatchers.IO) {
                                val settings = AppSettings.load()
                                val target = chooseFileDialog("备份版本", "*.md3lbackup", load = false, defaultName = "${ver.id}.md3lbackup")
                                if (target != null) {
                                    val outFile = if (target.extension.equals("md3lbackup", ignoreCase = true)) target else File("${target.absolutePath}.md3lbackup")
                                    val taskId = "bedrock_backup_${ver.id}_${System.currentTimeMillis()}"
                                    DownloadHub.upsert(DownloadHub.HubTask(id = taskId, name = "备份版本 · ${ver.id}", type = DownloadHub.TaskType.ResourceDownload, step = "正在备份版本文件…", fraction = 0.1f))
                                    showSheet = false
                                    val exportScope = kotlinx.coroutines.CoroutineScope(Dispatchers.IO + kotlinx.coroutines.SupervisorJob())
                                    exportScope.launch {
                                        val result = BedrockExportManager.backupVersion(ver.id, ver.versionDir, settings.minecraftDir, outFile) { msg ->
                                            DownloadHub.upsert(DownloadHub.HubTask(id = taskId, name = "备份版本 · ${ver.id}", type = DownloadHub.TaskType.ResourceDownload, step = msg, fraction = 0.5f))
                                        }
                                        DownloadHub.upsert(DownloadHub.HubTask(id = taskId, name = "备份版本 · ${ver.id}", type = DownloadHub.TaskType.ResourceDownload, status = if ("成功" in result) DownloadHub.TaskStatus.Done else DownloadHub.TaskStatus.Error, step = result, fraction = if ("成功" in result) 1f else 0f, error = if ("成功" in result) "" else result))
                                    }
                                }
                            }
                        },
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(Icons.Filled.Backup, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(if (isEn) "Backup (.md3lbackup)" else "备份版本 (.md3lbackup)")
                    }
                }

                // 消息
                if (sheetMessage.isNotBlank()) {
                    Spacer(Modifier.height(12.dp))
                    Text(sheetMessage, style = MaterialTheme.typography.bodySmall,
                        color = if ("成功" in sheetMessage) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error)
                }

                Spacer(Modifier.height(32.dp))
            }
        }
    }
}

/**
 * 版本卡片——使用自定义 interactionSource + ripple 消除桌面端白色 Focus Ring。
 */
@Composable
private fun VersionCard(version: LocalVersion, onClick: () -> Unit) {
    val interactionSource = remember { MutableInteractionSource() }

    ElevatedCard(
        shape = RoundedCornerShape(14.dp),
        elevation = CardDefaults.elevatedCardElevation(defaultElevation = 2.dp),
        colors = CardDefaults.elevatedCardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 90.dp)
            .clip(RoundedCornerShape(14.dp))
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                onClick = onClick,
            ),
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                VersionIcon(loaderType = version.loaderType, versionType = version.type, size = 38)
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(version.id, style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        SuggestionChip(
                            onClick = {},
                            label = { Text(version.loaderType.name, style = MaterialTheme.typography.labelSmall) },
                            shape = RoundedCornerShape(6.dp),
                            modifier = Modifier.height(22.dp),
                        )
                        SuggestionChip(
                            onClick = {},
                            label = { Text(version.type, style = MaterialTheme.typography.labelSmall) },
                            shape = RoundedCornerShape(6.dp),
                            modifier = Modifier.height(22.dp),
                        )
                    }
                }
                Icon(Icons.Filled.MoreVert, contentDescription = "管理", tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f), modifier = Modifier.size(20.dp))
            }
            if (version.inheritsFrom != null) {
                Spacer(Modifier.height(6.dp))
                Text("继承自: ${version.inheritsFrom}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

// 重命名和删除操作已委托给 VersionRepository，
// 使用 java.nio.file.Files.move 原子操作 + invalidateCache() 驱动 UI 重组。

/**
 * 选择并导入基岩版包文件（行为包/资源包/addon）到版本目录。
 * @param versionDir 基岩版版本目录
 * @param subFolder  子目录名: behavior_packs / resource_packs / addon
 * @param extension  文件扩展名: mcpack / mcaddon
 * @param label      显示名
 */
private fun importBedrockPack(
    versionDir: String,
    versionId: String,
    subFolder: String,
    extension: String,
    label: String,
): String {
    return try {
        val chooser = javax.swing.JFileChooser()
        chooser.dialogTitle = "选择${label}文件 (.$extension)"
        chooser.isMultiSelectionEnabled = true
        chooser.fileFilter = object : javax.swing.filechooser.FileFilter() {
            override fun accept(f: File?): Boolean =
                f != null && (f.isDirectory || f.name.endsWith(".$extension", ignoreCase = true))
            override fun getDescription(): String = "$label (*.$extension)"
        }
        if (chooser.showOpenDialog(null) != javax.swing.JFileChooser.APPROVE_OPTION) {
            return "已取消"
        }
        val files = chooser.selectedFiles
        if (files.isNullOrEmpty()) return "未选择文件"

        val versionFolder = File(versionDir)
        val minecraftDir = versionFolder.parentFile?.parentFile?.absolutePath
            ?: throw RuntimeException("无法解析 Minecraft 根目录")

        val engine = BedrockLaunchEngine()
        // 通过引擎获取正确的 profile 路径（与 UWP 包同盘，避免跨盘 junction 配额问题）
        val profileDir = engine.resolveVersionProfilePublic(minecraftDir, versionId)
        var success = 0
        val failed = mutableListOf<String>()
        for (f in files) {
            val result = runCatching {
                engine.injectAddon(f.absolutePath, profileDir)
            }
            if (result.isSuccess) {
                success++
            } else {
                failed.add(f.name)
                println("[BedrockPackImport] 导入失败: ${f.name} - ${result.exceptionOrNull()?.message}")
            }
        }

        if (failed.isEmpty()) {
            "成功导入 $success 个${label}（已注入至版本存档目录）"
        } else {
            "部分导入成功：成功 $success 个，失败 ${failed.size} 个\n失败文件：${failed.take(3).joinToString("、")}" +
                if (failed.size > 3) " 等" else ""
        }
    } catch (e: Exception) {
        "导入失败: ${e.message}"
    }
}

private fun chooseFileDialog(title: String, pattern: String, load: Boolean, defaultName: String = ""): File? {
    return try {
        val dialog = java.awt.FileDialog(null as java.awt.Frame?, title, if (load) java.awt.FileDialog.LOAD else java.awt.FileDialog.SAVE)
        dialog.file = defaultName.ifBlank { pattern }
        dialog.isVisible = true
        val dir = dialog.directory ?: return null
        val file = dialog.file ?: return null
        File(dir, file)
    } catch (_: Exception) {
        null
    }
}

// 模组管理面板（Java 版 + 基岩版通用）
@Composable
private fun ModToggleSection(ver: LocalVersion, isEn: Boolean, scope: kotlinx.coroutines.CoroutineScope, sheetMessage: (String) -> Unit) {
    var mods by remember { mutableStateOf<List<ModToggleManager.ModItem>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var message by remember { mutableStateOf("") }

    LaunchedEffect(ver.versionDir) {
        loading = true
        mods = if (ver.type == "bedrock") {
            ModToggleManager.scanBedrockPacks(ver.versionDir)
        } else {
            ModToggleManager.scanJavaMods(ver.versionDir)
        }
        loading = false
    }

    val label = if (isEn) "Mod Management" else "模组管理"
    val emptyText = if (isEn) "No mods found" else "未找到模组"

    Text(label, style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold))
    Spacer(Modifier.height(8.dp))

    if (loading) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
            Spacer(Modifier.width(8.dp))
            Text(if (isEn) "Scanning…" else "扫描中…", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    } else if (mods.isEmpty()) {
        Text(emptyText, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    } else {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            mods.forEach { mod ->
                val isChecked = remember(mod.filePath, mod.isEnabled) { mutableStateOf(mod.isEnabled) }
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.5f),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    ) {
                        Checkbox(
                            checked = isChecked.value,
                            onCheckedChange = { checked ->
                                isChecked.value = checked
                                scope.launch {
                                    val ok = if (ver.type == "bedrock") {
                                        ModToggleManager.toggleBedrockPack(ver.versionDir, mod.filePath, checked)
                                    } else {
                                        ModToggleManager.toggleJavaMod(ver.versionDir, mod.filePath, checked)
                                    }
                                    if (ok) {
                                        // 重新扫描
                                        mods = if (ver.type == "bedrock") {
                                            ModToggleManager.scanBedrockPacks(ver.versionDir)
                                        } else {
                                            ModToggleManager.scanJavaMods(ver.versionDir)
                                        }
                                    }
                                }
                            },
                            modifier = Modifier.size(20.dp),
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(
                            mod.name,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (isChecked.value) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                            modifier = Modifier.weight(1f),
                        )
                        if (!isChecked.value) {
                            Spacer(Modifier.width(4.dp))
                            Text(
                                if (isEn) "Disabled" else "已禁用",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.error.copy(alpha = 0.7f),
                            )
                        }
                    }
                }
            }
        }
    }

    if (message.isNotBlank()) {
        Spacer(Modifier.height(6.dp))
        Text(message, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary, maxLines = 1)
    }
}
