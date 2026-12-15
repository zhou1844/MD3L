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
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import launcher.core.*
import launcher.ui.layout.Navigator
import org.jetbrains.skia.Image as SkiaImage
import java.io.File
import javax.swing.JFileChooser
import javax.swing.filechooser.FileNameExtensionFilter

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BedrockModManagerScreen(versionId: String, versionDir: String) {
    val scope = rememberCoroutineScope()
    val dir = remember(versionDir) { File(versionDir) }
    val mcVersion = remember(versionDir, versionId) {
        dir.name.ifBlank { versionId.removePrefix("Bedrock ").trim() }
    }

    var selectedTab by remember { mutableStateOf(0) } // 0 = DLL Mods, 1 = LeviLamina

    var preLoadReady by remember { mutableStateOf(PreLoadDllStore.hasLocalDll()) }
    var preLoadVersion by remember { mutableStateOf(PreLoadDllStore.localVersion() ?: "") }
    var updatingPreLoad by remember { mutableStateOf(false) }

    var dllMods by remember { mutableStateOf<List<BedrockDllModManager.InstalledDllMod>>(emptyList()) }

    var leviInstalled by remember { mutableStateOf(false) }
    var leviEnabled by remember { mutableStateOf(false) }
    var leviConfig by remember { mutableStateOf<BedrockLeviLaminaManager.LeviLoaderConfig?>(null) }
    var compatibleVersions by remember { mutableStateOf<List<String>>(emptyList()) }
    var selectedLeviVersion by remember { mutableStateOf("") }
    var leviVersionExpanded by remember { mutableStateOf(false) }
    var installingLevi by remember { mutableStateOf(false) }
    var checkingUpdates by remember { mutableStateOf(false) }
    var llMods by remember { mutableStateOf<List<BedrockLeviLaminaManager.InstalledLeviMod>>(emptyList()) }

    var statusMsg by remember { mutableStateOf("") }
    var statusErr by remember { mutableStateOf("") }
    var opProgress by remember { mutableStateOf(0f) }

    fun reloadAll() {
        scope.launch(Dispatchers.IO) {
            preLoadReady = PreLoadDllStore.hasLocalDll()
            preLoadVersion = PreLoadDllStore.localVersion() ?: ""
            dllMods = BedrockDllModManager.listInstalledMods(dir)
            leviInstalled = BedrockLeviLaminaManager.isLeviLaminaInstalled(dir)
            leviEnabled = BedrockLeviLaminaManager.isLeviLaminaEnabled(dir)
            leviConfig = BedrockLeviLaminaManager.readLoaderConfig(dir)
            llMods = BedrockLeviLaminaManager.listInstalledMods(dir)
            val compat = runCatching { BedrockLeviLaminaManager.getCompatibleLeviVersions(mcVersion) }.getOrDefault(emptyList())
            compatibleVersions = compat
            if (selectedLeviVersion.isBlank() && compat.isNotEmpty()) {
                selectedLeviVersion = compat.first()
            }
        }
    }

    LaunchedEffect(versionDir) {
        reloadAll()
    }

    Column(modifier = Modifier.fillMaxSize()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { Navigator.back() }) {
                Icon(Icons.Filled.ArrowBack, contentDescription = "返回")
            }
            Spacer(Modifier.width(4.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    "基岩版模组管理 · $versionId",
                    style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                )
                Text(
                    "路径: config/md3l/ (DLL & LeviLamina)",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            IconButton(onClick = { reloadAll() }) {
                Icon(Icons.Filled.Refresh, contentDescription = "刷新")
            }
        }

        Spacer(Modifier.height(10.dp))

        TabRow(selectedTabIndex = selectedTab) {
            Tab(
                selected = selectedTab == 0,
                onClick = { selectedTab = 0 },
                text = { Text("DLL 模组 (${dllMods.size})") },
            )
            Tab(
                selected = selectedTab == 1,
                onClick = { selectedTab = 1 },
                text = { Text("LeviLamina (${llMods.size})") },
            )
        }

        if (statusMsg.isNotBlank() || statusErr.isNotBlank()) {
            Spacer(Modifier.height(8.dp))
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = if (statusErr.isNotBlank()) MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.4f)
                else MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            statusErr.ifBlank { statusMsg },
                            style = MaterialTheme.typography.bodySmall,
                            color = if (statusErr.isNotBlank()) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                            modifier = Modifier.weight(1f),
                        )
                        if (installingLevi || updatingPreLoad) {
                            Spacer(Modifier.width(8.dp))
                            Text(
                                "${(opProgress.coerceIn(0f, 1f) * 100).toInt()}%",
                                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                    if (installingLevi || updatingPreLoad) {
                        Spacer(Modifier.height(6.dp))
                        LinearProgressIndicator(
                            progress = { opProgress.coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(2.dp)),
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(10.dp))

        if (selectedTab == 0) {
            // DLL Mods Manager
            ElevatedCard(
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.elevatedCardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
            ) {
                Row(
                    modifier = Modifier.padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        if (preLoadReady) Icons.Filled.CheckCircle else Icons.Filled.CloudDownload,
                        null,
                        tint = if (preLoadReady) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.tertiary,
                        modifier = Modifier.size(20.dp),
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            if (preLoadReady) "PreLoad.NET.dll 已就绪 ${if (preLoadVersion.isNotBlank()) "(v$preLoadVersion)" else ""}"
                            else "PreLoad.NET.dll 尚未缓存",
                            style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.SemiBold),
                        )
                        Text(
                            "存储位置: data/preload/ · 启动时自动注入 PE 导入表",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    FilledTonalButton(
                        enabled = !updatingPreLoad,
                        onClick = {
                            updatingPreLoad = true
                            statusErr = ""
                            statusMsg = "正在更新 PreLoad.NET.dll..."
                            opProgress = 0.4f
                            scope.launch {
                                runCatching { PreLoadDllStore.ensureLatestDll(forceUpdate = true) }
                                    .onSuccess {
                                        preLoadReady = true
                                        preLoadVersion = PreLoadDllStore.localVersion() ?: ""
                                        statusMsg = "✓ PreLoad.NET.dll 更新成功"
                                    }
                                    .onFailure { statusErr = "PreLoad.NET 更新失败: ${it.message}" }
                                updatingPreLoad = false
                            }
                        },
                        shape = RoundedCornerShape(10.dp),
                    ) {
                        Text(if (preLoadReady) "检查更新" else "下载组件", style = MaterialTheme.typography.labelMedium)
                    }
                    FilledTonalButton(
                        onClick = {
                            scope.launch {
                                val picked = withContext(Dispatchers.IO) {
                                    val chooser = JFileChooser()
                                    chooser.dialogTitle = "导入本地 DLL 模组"
                                    chooser.fileFilter = FileNameExtensionFilter("DLL 模组 (*.dll)", "dll")
                                    if (chooser.showOpenDialog(null) == JFileChooser.APPROVE_OPTION) chooser.selectedFile else null
                                }
                                if (picked != null) {
                                    withContext(Dispatchers.IO) {
                                        BedrockDllModManager.importLocalDll(dir, picked)
                                    }
                                    statusErr = ""
                                    statusMsg = "✓ 已导入 ${picked.name}"
                                    reloadAll()
                                }
                            }
                        },
                        shape = RoundedCornerShape(10.dp),
                    ) {
                        Icon(Icons.Filled.Add, null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("导入 DLL", style = MaterialTheme.typography.labelMedium)
                    }
                }
            }

            Spacer(Modifier.height(10.dp))

            if (dllMods.isEmpty()) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("暂无已安装的 DLL 模组", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text("点击右上角「导入 DLL」添加本地 .dll 模组", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.75f))
                    }
                }
            } else {
                val listState = rememberLazyListState()
                Box(Modifier.fillMaxSize()) {
                    LazyColumn(
                        state = listState,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxSize().padding(end = 8.dp),
                    ) {
                        items(dllMods, key = { it.fileName }) { mod ->
                            ElevatedCard(
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.fillMaxWidth(),
                                colors = CardDefaults.elevatedCardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
                            ) {
                                Row(
                                    modifier = Modifier.padding(12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    Icon(Icons.Filled.Memory, null, tint = MaterialTheme.colorScheme.primary)
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(mod.displayName, style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold))
                                        Text(
                                            "${mod.fileName} · " + if (mod.isPreLoad) "PreLoad 原生前置" else "延迟注入 (${mod.injectDelay}ms)",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    FilterChip(
                                        selected = mod.isPreLoad,
                                        onClick = {
                                            scope.launch(Dispatchers.IO) {
                                                BedrockDllModManager.updateModMode(dir, mod.fileName, !mod.isPreLoad, mod.injectDelay)
                                                reloadAll()
                                            }
                                        },
                                        label = { Text(if (mod.isPreLoad) "PreLoad" else "延迟注入", style = MaterialTheme.typography.labelSmall) },
                                    )
                                    Switch(
                                        checked = mod.isEnable,
                                        onCheckedChange = { enabled ->
                                            scope.launch(Dispatchers.IO) {
                                                BedrockDllModManager.setModEnabled(dir, mod.fileName, enabled)
                                                reloadAll()
                                            }
                                        },
                                    )
                                    IconButton(
                                        onClick = {
                                            scope.launch(Dispatchers.IO) {
                                                BedrockDllModManager.removeMod(dir, mod.fileName)
                                                reloadAll()
                                            }
                                        },
                                    ) {
                                        Icon(Icons.Filled.DeleteOutline, contentDescription = "删除", tint = MaterialTheme.colorScheme.error)
                                    }
                                }
                            }
                        }
                    }
                    VerticalScrollbar(rememberScrollbarAdapter(listState), Modifier.align(Alignment.CenterEnd).fillMaxHeight())
                }
            }
        } else {
            // LeviLamina Loader & Mods Manager
            ElevatedCard(
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.elevatedCardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
            ) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                if (leviInstalled) "LeviLamina 加载器 v${leviConfig?.version ?: ""}"
                                else "尚未安装 LeviLamina 加载器",
                                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                            )
                            Text(
                                if (compatibleVersions.isNotEmpty()) "当前游戏 ($mcVersion) 适配版本: ${compatibleVersions.joinToString(", ")}"
                                else "暂未在 version-db 中查询到 $mcVersion 的适配版本",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (leviInstalled) {
                            Switch(
                                checked = leviEnabled,
                                onCheckedChange = { enabled ->
                                    scope.launch(Dispatchers.IO) {
                                        BedrockLeviLaminaManager.setLeviLaminaEnabled(dir, enabled)
                                        leviEnabled = enabled
                                    }
                                },
                            )
                        }
                    }

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        if (compatibleVersions.isNotEmpty()) {
                            ExposedDropdownMenuBox(
                                expanded = leviVersionExpanded,
                                onExpandedChange = { leviVersionExpanded = !leviVersionExpanded },
                                modifier = Modifier.weight(1f),
                            ) {
                                OutlinedTextField(
                                    value = selectedLeviVersion,
                                    onValueChange = {},
                                    readOnly = true,
                                    label = { Text("LeviLamina 版本") },
                                    trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(leviVersionExpanded) },
                                    singleLine = true,
                                    shape = RoundedCornerShape(10.dp),
                                    modifier = Modifier.menuAnchor().fillMaxWidth(),
                                )
                                ExposedDropdownMenu(
                                    expanded = leviVersionExpanded,
                                    onDismissRequest = { leviVersionExpanded = false },
                                ) {
                                    compatibleVersions.forEach { v ->
                                        DropdownMenuItem(text = { Text(v) }, onClick = { selectedLeviVersion = v; leviVersionExpanded = false })
                                    }
                                }
                            }
                        } else {
                            OutlinedTextField(
                                value = selectedLeviVersion,
                                onValueChange = { selectedLeviVersion = it },
                                label = { Text("手动指定版本") },
                                singleLine = true,
                                shape = RoundedCornerShape(10.dp),
                                modifier = Modifier.weight(1f),
                            )
                        }

                        Button(
                            enabled = !installingLevi && selectedLeviVersion.isNotBlank(),
                            onClick = {
                                installingLevi = true
                                statusErr = ""
                                statusMsg = "准备安装 LeviLamina v$selectedLeviVersion..."
                                opProgress = 0.05f
                                scope.launch {
                                    runCatching {
                                        BedrockLeviLaminaManager.installLeviLamina(dir, mcVersion, selectedLeviVersion) { f, msg ->
                                            opProgress = f
                                            statusMsg = msg
                                        }
                                    }.onSuccess {
                                        statusMsg = "✓ LeviLamina v$selectedLeviVersion 安装完成"
                                        reloadAll()
                                    }.onFailure {
                                        statusErr = "安装失败: ${it.message}"
                                    }
                                    installingLevi = false
                                }
                            },
                            shape = RoundedCornerShape(10.dp),
                        ) {
                            Text(if (leviInstalled) "重装/切换" else "安装加载器")
                        }

                        if (leviInstalled) {
                            FilledTonalButton(
                                enabled = !installingLevi && !checkingUpdates,
                                onClick = {
                                    checkingUpdates = true
                                    scope.launch {
                                        llMods = BedrockLeviLaminaManager.checkModUpdates(llMods)
                                        val updateCnt = llMods.count { it.hasUpdate }
                                        statusErr = ""
                                        statusMsg = if (updateCnt > 0) "发现 $updateCnt 个 LeviLamina 模组有新版本" else "所有 LeviLamina 模组均为最新版"
                                        checkingUpdates = false
                                    }
                                },
                                shape = RoundedCornerShape(10.dp),
                            ) {
                                Text(if (checkingUpdates) "检查中..." else "检查更新")
                            }

                            IconButton(
                                enabled = !installingLevi,
                                onClick = {
                                    scope.launch(Dispatchers.IO) {
                                        BedrockLeviLaminaManager.uninstallLeviLamina(dir)
                                        statusMsg = "已卸载 LeviLamina"
                                        reloadAll()
                                    }
                                },
                            ) {
                                Icon(Icons.Filled.DeleteOutline, contentDescription = "卸载 LeviLamina", tint = MaterialTheme.colorScheme.error)
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(10.dp))

            val listState = rememberLazyListState()
            Box(Modifier.fillMaxSize()) {
                LazyColumn(
                    state = listState,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxSize().padding(end = 8.dp),
                ) {
                    items(llMods, key = { it.folderName }) { mod ->
                        ElevatedCard(
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.fillMaxWidth(),
                            colors = CardDefaults.elevatedCardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
                        ) {
                            Row(
                                modifier = Modifier.padding(12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                LocalLeviIcon(mod.iconFile)
                                Column(modifier = Modifier.weight(1f)) {
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        Text(
                                            mod.name,
                                            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        if (mod.version.isNotBlank()) {
                                            Text("v${mod.version}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                                        }
                                        if (mod.hasUpdate) {
                                            Surface(shape = RoundedCornerShape(6.dp), color = MaterialTheme.colorScheme.tertiaryContainer) {
                                                Text(
                                                    "可更新 → v${mod.latestRemoteVersion}",
                                                    style = MaterialTheme.typography.labelSmall,
                                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp),
                                                )
                                            }
                                        }
                                    }
                                    if (mod.description.isNotBlank()) {
                                        Text(
                                            mod.description,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                                if (!mod.isLoaderCore) {
                                    IconButton(
                                        onClick = {
                                            scope.launch(Dispatchers.IO) {
                                                BedrockLeviLaminaManager.removeInstalledMod(mod)
                                                reloadAll()
                                            }
                                        },
                                    ) {
                                        Icon(Icons.Filled.DeleteOutline, contentDescription = "卸载", tint = MaterialTheme.colorScheme.error)
                                    }
                                }
                            }
                        }
                    }
                }
                VerticalScrollbar(rememberScrollbarAdapter(listState), Modifier.align(Alignment.CenterEnd).fillMaxHeight())
            }
        }
    }
}

@Composable
private fun LocalLeviIcon(iconFile: File?) {
    val bmp = remember(iconFile?.absolutePath) {
        if (iconFile != null && iconFile.exists()) {
            runCatching { SkiaImage.makeFromEncoded(iconFile.readBytes()).toComposeImageBitmap() }.getOrNull()
        } else null
    }
    Box(
        modifier = Modifier.size(38.dp).clip(RoundedCornerShape(10.dp)).background(MaterialTheme.colorScheme.secondaryContainer),
        contentAlignment = Alignment.Center,
    ) {
        if (bmp != null) {
            Image(painter = BitmapPainter(bmp), contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
        } else {
            Icon(Icons.Filled.Extension, null, tint = MaterialTheme.colorScheme.onSecondaryContainer, modifier = Modifier.size(20.dp))
        }
    }
}
