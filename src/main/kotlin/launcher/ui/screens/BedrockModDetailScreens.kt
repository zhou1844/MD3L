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

@Composable
internal fun BedrockNetIcon(url: String, size: Int = 48, modifier: Modifier = Modifier) {
    var bmp by remember(url) { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(url) {
        if (url.isBlank()) return@LaunchedEffect
        withContext(Dispatchers.IO) {
            runCatching {
                val bytes = GithubMirrorDownloader.downloadBytes(url, timeoutSec = 10)
                if (bytes.isNotEmpty()) bmp = SkiaImage.makeFromEncoded(bytes).toComposeImageBitmap()
            }
        }
    }
    Box(
        modifier = modifier
            .size(size.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.45f)),
        contentAlignment = Alignment.Center,
    ) {
        val loaded = bmp
        if (loaded != null) {
            Image(
                painter = BitmapPainter(loaded),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            Icon(
                Icons.Filled.Extension,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSecondaryContainer,
                modifier = Modifier.size((size * 0.52f).dp),
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LeviModDetailScreen(mod: BedrockLeviLaminaManager.LeviModSummary) {
    val scope = rememberCoroutineScope()
    val isEn = launcher.ui.theme.ThemeState.language == "en"
    var detail by remember(mod.id) { mutableStateOf<BedrockLeviLaminaManager.LeviModDetail?>(null) }
    var loadingDetail by remember(mod.id) { mutableStateOf(true) }
    var loadError by remember(mod.id) { mutableStateOf("") }

    var installedBedrock by remember { mutableStateOf<List<LocalVersion>>(emptyList()) }
    var selectedInstance by remember { mutableStateOf<LocalVersion?>(null) }
    var instanceExpanded by remember { mutableStateOf(false) }

    var leviInstalled by remember { mutableStateOf(false) }
    var compatibleLeviVersions by remember { mutableStateOf<List<String>>(emptyList()) }
    var autoInstallLevi by remember { mutableStateOf(true) }

    var installingKey by remember { mutableStateOf("") }
    var statusMsg by remember { mutableStateOf("") }
    var statusErr by remember { mutableStateOf("") }
    var installProgress by remember { mutableStateOf(0f) }

    LaunchedEffect(mod.id) {
        loadingDetail = true
        loadError = ""
        withContext(Dispatchers.IO) {
            val s = AppSettings.load()
            val list = VersionScanner.scanBedrock(s.minecraftDir)
            installedBedrock = list
            if (selectedInstance == null) {
                selectedInstance = list.firstOrNull { it.id == s.lastVersionId } ?: list.firstOrNull()
            }
            runCatching {
                detail = BedrockLeviLaminaManager.fetchModDetail(mod.id)
            }.onFailure {
                loadError = it.message ?: "加载模组详情失败"
            }
        }
        loadingDetail = false
    }

    LaunchedEffect(selectedInstance) {
        val inst = selectedInstance ?: return@LaunchedEffect
        withContext(Dispatchers.IO) {
            val dir = File(inst.versionDir)
            leviInstalled = BedrockLeviLaminaManager.isLeviLaminaInstalled(dir)
            val mcVer = dir.name
            compatibleLeviVersions = if (!leviInstalled) {
                runCatching { BedrockLeviLaminaManager.getCompatibleLeviVersions(mcVer) }.getOrDefault(emptyList())
            } else emptyList()
        }
    }

    val listState = rememberLazyListState()

    Column(modifier = Modifier.fillMaxSize()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { Navigator.back() }) {
                Icon(Icons.Filled.ArrowBack, contentDescription = "返回")
            }
            Spacer(Modifier.width(4.dp))
            BedrockNetIcon(mod.logo, size = 44)
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    mod.name,
                    style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    "${mod.owner.ifBlank { "LiteLDev" }} · LeviLamina Mod · ★${mod.stars}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Spacer(Modifier.height(12.dp))

        // Target Bedrock instance selector
        ElevatedCard(
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.elevatedCardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (installedBedrock.isEmpty()) {
                    Text(
                        if (isEn) "No local Bedrock version installed yet. Please download one first."
                        else "未检测到已安装的基岩版实例，请先在下载页安装基岩版。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                } else {
                    ExposedDropdownMenuBox(
                        expanded = instanceExpanded,
                        onExpandedChange = { instanceExpanded = !instanceExpanded },
                    ) {
                        OutlinedTextField(
                            value = selectedInstance?.id ?: "",
                            onValueChange = {},
                            readOnly = true,
                            label = { Text(if (isEn) "Target Bedrock Version" else "安装目标基岩版实例") },
                            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(instanceExpanded) },
                            singleLine = true,
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.menuAnchor().fillMaxWidth(),
                        )
                        ExposedDropdownMenu(
                            expanded = instanceExpanded,
                            onDismissRequest = { instanceExpanded = false },
                        ) {
                            installedBedrock.forEach { ver ->
                                DropdownMenuItem(
                                    text = { Text(ver.id) },
                                    onClick = { selectedInstance = ver; instanceExpanded = false },
                                )
                            }
                        }
                    }

                    if (selectedInstance != null) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                if (leviInstalled) "✓ 已安装 LeviLamina 加载器"
                                else if (compatibleLeviVersions.isNotEmpty())
                                    "⚠ 未安装 LeviLamina（可自动安装 v${compatibleLeviVersions.first()}）"
                                else "⚠ 当前实例未检测到 LeviLamina 且暂无适配版本记录",
                                style = MaterialTheme.typography.labelMedium,
                                color = if (leviInstalled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.tertiary,
                            )
                            if (!leviInstalled && compatibleLeviVersions.isNotEmpty()) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Checkbox(checked = autoInstallLevi, onCheckedChange = { autoInstallLevi = it })
                                    Text("自动安装", style = MaterialTheme.typography.labelSmall)
                                }
                            }
                        }
                    }
                }
            }
        }

        if (installingKey.isNotBlank() || statusMsg.isNotBlank() || statusErr.isNotBlank()) {
            Spacer(Modifier.height(8.dp))
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = if (statusErr.isNotBlank()) MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.4f)
                else MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Text(
                        statusErr.ifBlank { statusMsg },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (statusErr.isNotBlank()) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                    )
                    if (installingKey.isNotBlank()) {
                        Spacer(Modifier.height(6.dp))
                        LinearProgressIndicator(
                            progress = { installProgress.coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(2.dp)),
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(10.dp))

        when {
            loadingDetail -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
            loadError.isNotBlank() -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(loadError, color = MaterialTheme.colorScheme.error)
            }
            else -> {
                val info = detail
                val versions = info?.versions ?: emptyList()
                Box(Modifier.fillMaxSize()) {
                    LazyColumn(
                        state = listState,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxSize().padding(end = 8.dp),
                    ) {
                        if (mod.description.isNotBlank()) {
                            item {
                                Surface(
                                    shape = RoundedCornerShape(12.dp),
                                    color = MaterialTheme.colorScheme.surfaceContainer,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text(
                                        mod.description,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(12.dp),
                                    )
                                }
                            }
                        }

                        items(versions, key = { it.version }) { ver ->
                            ElevatedCard(
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.fillMaxWidth(),
                                colors = CardDefaults.elevatedCardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
                            ) {
                                Row(
                                    modifier = Modifier.padding(12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                            Text(
                                                "v${ver.version}",
                                                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                                            )
                                            if (ver.prerelease) {
                                                Surface(
                                                    shape = RoundedCornerShape(6.dp),
                                                    color = MaterialTheme.colorScheme.tertiaryContainer,
                                                ) {
                                                    Text(
                                                        "Pre",
                                                        style = MaterialTheme.typography.labelSmall,
                                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp),
                                                    )
                                                }
                                            }
                                        }
                                        if (ver.variantLabels.isNotEmpty()) {
                                            Text(
                                                "变体: ${ver.variantLabels.joinToString(", ")}",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                    }

                                    FilledTonalButton(
                                        enabled = selectedInstance != null && installingKey.isBlank(),
                                        onClick = {
                                            val target = selectedInstance ?: return@FilledTonalButton
                                            val targetDir = File(target.versionDir)
                                            installingKey = ver.version
                                            statusErr = ""
                                            statusMsg = "准备安装 ${mod.name} v${ver.version}..."
                                            installProgress = 0.05f
                                            scope.launch {
                                                val taskId = "levi_mod_${mod.id}_${ver.version}"
                                                DownloadHub.upsert(
                                                    DownloadHub.HubTask(
                                                        id = taskId,
                                                        name = "${mod.name} v${ver.version}",
                                                        type = DownloadHub.TaskType.ResourceDownload,
                                                        step = statusMsg,
                                                        fraction = 0.05f,
                                                    )
                                                )
                                                runCatching {
                                                    if (!leviInstalled && autoInstallLevi && compatibleLeviVersions.isNotEmpty()) {
                                                        val llVer = compatibleLeviVersions.first()
                                                        BedrockLeviLaminaManager.installLeviLamina(targetDir, targetDir.name, llVer) { f, msg ->
                                                            installProgress = f * 0.45f
                                                            statusMsg = msg
                                                        }
                                                        leviInstalled = true
                                                    }
                                                    val preferredLabel = ver.variantLabels.firstOrNull {
                                                        it.contains("client", ignoreCase = true)
                                                    } ?: ""
                                                    BedrockLeviLaminaManager.installLeviMod(
                                                        versionDir = targetDir,
                                                        entry = mod,
                                                        versionInfo = ver,
                                                        variantLabel = preferredLabel,
                                                    ) { f, msg ->
                                                        installProgress = if (!leviInstalled) f else 0.45f + f * 0.55f
                                                        statusMsg = msg
                                                        DownloadHub.upsert(
                                                            DownloadHub.HubTask(
                                                                id = taskId,
                                                                name = "${mod.name} v${ver.version}",
                                                                type = DownloadHub.TaskType.ResourceDownload,
                                                                step = msg,
                                                                fraction = f,
                                                            )
                                                        )
                                                    }
                                                }.onSuccess {
                                                    statusMsg = "✓ 已安装 ${mod.name} v${ver.version} 到 ${target.id}"
                                                    DownloadHub.upsert(
                                                        DownloadHub.HubTask(
                                                            id = taskId,
                                                            name = "${mod.name} v${ver.version}",
                                                            type = DownloadHub.TaskType.ResourceDownload,
                                                            status = DownloadHub.TaskStatus.Done,
                                                            step = statusMsg,
                                                            fraction = 1f,
                                                        )
                                                    )
                                                }.onFailure { e ->
                                                    statusErr = "安装失败: ${e.message}"
                                                    DownloadHub.upsert(
                                                        DownloadHub.HubTask(
                                                            id = taskId,
                                                            name = "${mod.name} v${ver.version}",
                                                            type = DownloadHub.TaskType.ResourceDownload,
                                                            status = DownloadHub.TaskStatus.Error,
                                                            step = statusErr,
                                                            error = statusErr,
                                                        )
                                                    )
                                                }
                                                installingKey = ""
                                            }
                                        },
                                        shape = RoundedCornerShape(10.dp),
                                    ) {
                                        Icon(Icons.Filled.Download, null, modifier = Modifier.size(16.dp))
                                        Spacer(Modifier.width(4.dp))
                                        Text("安装")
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
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DllModDetailScreen(mod: BedrockDllModManager.RemoteDllMod) {
    val scope = rememberCoroutineScope()
    val isEn = launcher.ui.theme.ThemeState.language == "en"
    var releases by remember(mod.repo) { mutableStateOf<List<BedrockDllModManager.GithubReleaseInfo>>(emptyList()) }
    var loading by remember(mod.repo) { mutableStateOf(true) }
    var loadError by remember(mod.repo) { mutableStateOf("") }

    var installedBedrock by remember { mutableStateOf<List<LocalVersion>>(emptyList()) }
    var selectedInstance by remember { mutableStateOf<LocalVersion?>(null) }
    var instanceExpanded by remember { mutableStateOf(false) }
    var injectDelayText by remember { mutableStateOf("20000") }

    var installingAsset by remember { mutableStateOf("") }
    var statusMsg by remember { mutableStateOf("") }
    var statusErr by remember { mutableStateOf("") }
    var progress by remember { mutableStateOf(0f) }

    LaunchedEffect(mod.repo) {
        loading = true
        loadError = ""
        withContext(Dispatchers.IO) {
            val s = AppSettings.load()
            val list = VersionScanner.scanBedrock(s.minecraftDir)
            installedBedrock = list
            if (selectedInstance == null) {
                selectedInstance = list.firstOrNull { it.id == s.lastVersionId } ?: list.firstOrNull()
            }
            if (mod.repo.isBlank()) {
                loadError = "该模组未配置 GitHub 仓库地址"
            } else {
                runCatching {
                    releases = BedrockDllModManager.fetchGithubReleases(mod.repo)
                }.onFailure {
                    loadError = "获取 GitHub Releases 失败: ${it.message}"
                }
            }
        }
        loading = false
    }

    val listState = rememberLazyListState()

    Column(modifier = Modifier.fillMaxSize()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { Navigator.back() }) {
                Icon(Icons.Filled.ArrowBack, contentDescription = "返回")
            }
            Spacer(Modifier.width(4.dp))
            BedrockNetIcon(mod.icon, size = 44)
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    mod.name,
                    style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    "${mod.author.ifBlank { "Community" }} · DLL 模组 (PreLoad.NET / 注入)",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Spacer(Modifier.height(12.dp))

        ElevatedCard(
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.elevatedCardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (installedBedrock.isEmpty()) {
                    Text(
                        if (isEn) "No local Bedrock version installed yet." else "未检测到已安装的基岩版实例，请先安装基岩版。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                        ExposedDropdownMenuBox(
                            expanded = instanceExpanded,
                            onExpandedChange = { instanceExpanded = !instanceExpanded },
                            modifier = Modifier.weight(1f),
                        ) {
                            OutlinedTextField(
                                value = selectedInstance?.id ?: "",
                                onValueChange = {},
                                readOnly = true,
                                label = { Text("目标基岩版实例") },
                                trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(instanceExpanded) },
                                singleLine = true,
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.menuAnchor().fillMaxWidth(),
                            )
                            ExposedDropdownMenu(
                                expanded = instanceExpanded,
                                onDismissRequest = { instanceExpanded = false },
                            ) {
                                installedBedrock.forEach { ver ->
                                    DropdownMenuItem(
                                        text = { Text(ver.id) },
                                        onClick = { selectedInstance = ver; instanceExpanded = false },
                                    )
                                }
                            }
                        }

                        OutlinedTextField(
                            value = injectDelayText,
                            onValueChange = { injectDelayText = it.filter { c -> c.isDigit() } },
                            label = { Text("延迟注入(ms)") },
                            singleLine = true,
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.width(130.dp),
                        )
                    }
                }
            }
        }

        if (installingAsset.isNotBlank() || statusMsg.isNotBlank() || statusErr.isNotBlank()) {
            Spacer(Modifier.height(8.dp))
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = if (statusErr.isNotBlank()) MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.4f)
                else MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Text(
                        statusErr.ifBlank { statusMsg },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (statusErr.isNotBlank()) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                    )
                    if (installingAsset.isNotBlank()) {
                        Spacer(Modifier.height(6.dp))
                        LinearProgressIndicator(
                            progress = { progress.coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(2.dp)),
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(10.dp))

        when {
            loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
            loadError.isNotBlank() -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(loadError, color = MaterialTheme.colorScheme.error)
            }
            else -> {
                Box(Modifier.fillMaxSize()) {
                    LazyColumn(
                        state = listState,
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.fillMaxSize().padding(end = 8.dp),
                    ) {
                        if (mod.description.isNotBlank()) {
                            item {
                                Surface(
                                    shape = RoundedCornerShape(12.dp),
                                    color = MaterialTheme.colorScheme.surfaceContainer,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text(
                                        mod.description,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(12.dp),
                                    )
                                }
                            }
                        }

                        items(releases, key = { it.tagName }) { rel ->
                            val dllAssets = rel.assets.filter { it.name.endsWith(".dll", ignoreCase = true) }
                            ElevatedCard(
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.fillMaxWidth(),
                                colors = CardDefaults.elevatedCardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
                            ) {
                                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Text(
                                        "${rel.name} (${rel.tagName})",
                                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                                    )
                                    if (dllAssets.isEmpty()) {
                                        Text(
                                            "此 Release 中无 .dll 产物",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    } else {
                                        dllAssets.forEach { asset ->
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                modifier = Modifier.fillMaxWidth(),
                                            ) {
                                                Icon(
                                                    Icons.Filled.Memory,
                                                    null,
                                                    modifier = Modifier.size(16.dp),
                                                    tint = MaterialTheme.colorScheme.primary,
                                                )
                                                Spacer(Modifier.width(8.dp))
                                                Column(modifier = Modifier.weight(1f)) {
                                                    Text(asset.name, style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium))
                                                    if (asset.size > 0) {
                                                        Text(
                                                            "${asset.size / 1024} KB" + if (asset.name.equals("native.dll", true)) " · PreLoad 原生模式" else "",
                                                            style = MaterialTheme.typography.labelSmall,
                                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                        )
                                                    }
                                                }
                                                FilledTonalButton(
                                                    enabled = selectedInstance != null && installingAsset.isBlank(),
                                                    onClick = {
                                                        val target = selectedInstance ?: return@FilledTonalButton
                                                        val targetDir = File(target.versionDir)
                                                        val delayMs = injectDelayText.toIntOrNull()?.coerceIn(0, 120_000) ?: 20_000
                                                        installingAsset = asset.name
                                                        statusErr = ""
                                                        statusMsg = "正在下载 ${asset.name}..."
                                                        progress = 0.05f
                                                        scope.launch {
                                                            runCatching {
                                                                BedrockDllModManager.installRemoteDllAsset(
                                                                    versionDir = targetDir,
                                                                    asset = asset,
                                                                    mod = mod,
                                                                    versionTag = rel.tagName,
                                                                    injectDelay = delayMs,
                                                                ) { f, msg ->
                                                                    progress = f
                                                                    statusMsg = msg
                                                                }
                                                            }.onSuccess {
                                                                statusMsg = "✓ 已安装 ${asset.name} 到 ${target.id} (config/md3l/mods)"
                                                            }.onFailure { e ->
                                                                statusErr = "安装失败: ${e.message}"
                                                            }
                                                            installingAsset = ""
                                                        }
                                                    },
                                                    shape = RoundedCornerShape(10.dp),
                                                ) {
                                                    Icon(Icons.Filled.Download, null, modifier = Modifier.size(16.dp))
                                                    Spacer(Modifier.width(4.dp))
                                                    Text("安装")
                                                }
                                            }
                                        }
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
    }
}
