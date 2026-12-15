package launcher.core

import com.sun.jna.*
import com.sun.jna.platform.win32.*
import com.sun.jna.platform.win32.COM.COMUtils
import com.sun.jna.platform.win32.COM.Unknown
import com.sun.jna.platform.win32.WinNT.HRESULT
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.PointerByReference
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.InputStream
import java.util.zip.ZipFile

class BedrockLaunchEngine : ILaunchEngine {

    companion object {
        private val CLSID_AAM = Guid.CLSID("{45BA127D-10A8-46EA-8AB7-56EA9078943C}")
        private val IID_IAAM = Guid.IID("{2E941141-7F97-4756-BA1D-9DECDE894A3D}")

        private var runtimeCheckPassedAt = 0L
        private var packageFamilyCacheAt = 0L
        private var packageFullNameByFamily = emptyMap<String, String>()
        private const val PACKAGE_FAMILY_CACHE_TTL_MS = 20_000L

        // 预热缓存：key = versionDir 绝对路径，value = 已验证的注册槽
        private val prewarmedSlots = java.util.concurrent.ConcurrentHashMap<String, RegisteredSlotCache>()
        private const val PREWARM_TTL_MS = 5 * 60 * 1000L // 5 分钟有效

        internal data class RegisteredSlotCache(
            val slot: RegisteredSlot,
            val cachedAt: Long,
        )

        suspend fun preheat(versionDir: File, minecraftDir: String = "", versionId: String = versionDir.name) = withContext(kotlinx.coroutines.Dispatchers.IO) {
            val key = versionDir.absolutePath
            val existing = prewarmedSlots[key]
            if (existing != null && System.currentTimeMillis() - existing.cachedAt < PREWARM_TTL_MS) {
                println("[Bedrock] 预热命中缓存: $key")
                return@withContext
            }
            println("[Bedrock] 开始预热: $key")
            runCatching {
                val engine = BedrockLaunchEngine()
                // 1. 预热 Get-AppxPackage 缓存（冷启动 PS 最慢的一步）
                engine.getInstalledPackageFullNameByFamily(forceRefresh = true)
                // 2. 提前切换版本存档 junction（版本切换最耗时步骤提前到后台）
                val resolvedDir = minecraftDir.takeIf { it.isNotBlank() }
                    ?: versionDir.parentFile?.parentFile?.absolutePath ?: ""
                runCatching {
                    val targetProfile = engine.resolveBedrockVersionComMojang(resolvedDir, versionId)
                    if (engine.isGdkVersion(versionId)) {
                        engine.switchProfileJunction(targetProfile)
                        engine.switchGdkProfileJunction(targetProfile, versionId)
                    } else {
                        engine.switchProfileJunction(targetProfile)
                    }
                    println("[Bedrock] 预热：存档 Junction 已提前切换至 ${targetProfile.absolutePath}")
                }.onFailure { println("[Bedrock] 预热：Junction 切换失败（不影响启动）: ${it.message}") }
                // 3. 若已有 .installed marker，验证注册状态并缓存结果
                val manifestFile = File(versionDir, "AppxManifest.xml")
                if (manifestFile.isFile) {
                    val packageFile = engine.resolveSelectedVersionPackage(versionDir) ?: manifestFile
                    val slot = engine.resolveInstalledSelectedVersionSlot(versionDir, packageFile)
                    if (slot != null) {
                        prewarmedSlots[key] = RegisteredSlotCache(slot, System.currentTimeMillis())
                        println("[Bedrock] 预热完成，槽位已缓存: ${slot.aumid}")
                    } else {
                        println("[Bedrock] 预热完成，无已注册槽位（首次启动将注册）")
                    }
                }
            }.onFailure { println("[Bedrock] 预热失败（不影响正常启动）: ${it.message}") }
        }

        internal fun getPrewarmedSlot(versionDir: File): RegisteredSlot? {
            val entry = prewarmedSlots[versionDir.absolutePath] ?: return null
            if (System.currentTimeMillis() - entry.cachedAt > PREWARM_TTL_MS) {
                prewarmedSlots.remove(versionDir.absolutePath)
                return null
            }
            return entry.slot
        }

        internal fun invalidatePrewarm(versionDir: File) {
            prewarmedSlots.remove(versionDir.absolutePath)
        }
    }

    private var runtimeChecked = false

    var onProgress: ((Int, String) -> Unit)? = null

    private fun resolveBedrockDataBackupDir(context: LaunchContext): File {
        val root = context.minecraftDir.takeIf { it.isNotBlank() }
            ?: context.version.versionDir.takeIf { it.isNotBlank() }
                ?.let { File(it).parentFile?.parentFile?.absolutePath }
            ?: File("mc").absolutePath
        return File(root, "bedrock_data_backup/com.mojang").apply { mkdirs() }
    }

    private fun findUwpPackageRoots(): Array<out File> {
        val localAppData = System.getenv("LOCALAPPDATA") ?: return emptyArray()
        val packagesDir = File(localAppData, "Packages")
        if (!packagesDir.isDirectory) return emptyArray()
        return packagesDir.listFiles { file ->
            file.isDirectory && (
                file.name.startsWith("Microsoft.MinecraftUWP", ignoreCase = true) ||
                file.name.startsWith("Microsoft.MinecraftWindows", ignoreCase = true)
            )
        }.orEmpty()
    }

    private fun findInstalledMinecraftPackageRoots(): Array<out File> {
        val localAppData = System.getenv("LOCALAPPDATA") ?: return emptyArray()
        val packagesDir = File(localAppData, "Packages")
        if (!packagesDir.isDirectory) return emptyArray()
        return packagesDir.listFiles { file ->
            file.isDirectory && (
                file.name.startsWith("Microsoft.MinecraftUWP", ignoreCase = true) ||
                file.name.startsWith("Microsoft.MinecraftWindows", ignoreCase = true)
            )
        }.orEmpty()
    }

    /**
     * 返回当前 UWP junction 实际指向的 com.mojang 目录。
     * 如果 junction 不存在，回退到 UWP 包根目录下的原始路径。
     * 用于世界/包管理器在版本隔离目录为空时的后备读取。
     */
    fun resolveActiveJunctionTarget(): File? {
        val packageRoots = findInstalledMinecraftPackageRoots()
        if (packageRoots.isEmpty()) return null
        val firstRoot = packageRoots.first()
        val comMojang = File(firstRoot, "LocalState/games/com.mojang")
        if (!comMojang.exists()) return null
        val target = readJunctionTarget(comMojang)
        return target ?: comMojang
    }

    /**
     * 解析 GDK 版 Minecraft 的全部可能 com.mojang 数据目录。
     * 包含 users/ 下所有已登录的 Xbox 用户（XUID 目录）以及 users/shared。
     * 游戏进程可能写入其中任意一个，因此必须全部纳入 junction 隔离。
     */
    private fun resolveGdkFixedComMojangCandidates(versionId: String): List<File> {
        val appData = System.getenv("APPDATA") ?: System.getProperty("user.home")
        val folderName = if (versionId.contains("preview", ignoreCase = true) ||
            versionId.contains("beta", ignoreCase = true)
        ) "Minecraft Bedrock Preview" else "Minecraft Bedrock"
        val baseDir = File(appData, folderName)
        val usersDir = File(baseDir, "users")
        val candidates = mutableListOf<File>()
        if (usersDir.isDirectory) {
            usersDir.listFiles()?.filter { dir ->
                dir.isDirectory && !dir.name.equals("shared", ignoreCase = true)
            }?.sortedBy { it.name }?.forEach { xuidDir ->
                println("[MD3L] 发现 GDK Xbox 用户目录: ${xuidDir.name}")
                candidates.add(File(xuidDir, "games/com.mojang"))
            }
        }
        candidates.add(File(usersDir, "shared/games/com.mojang"))
        return candidates.distinct()
    }

    fun resolveVersionProfilePublic(minecraftDir: String, versionId: String): File =
        resolveVersionProfile(minecraftDir, versionId)

    fun resolveBedrockVersionComMojang(minecraftDir: String, versionId: String): File {
        return resolveVersionProfile(minecraftDir, versionId)
    }

    fun resolveActiveComMojangPublic(minecraftDir: String, versionId: String): File {
        return resolveVersionProfile(minecraftDir, versionId)
    }

    private fun resolveVersionProfile(minecraftDir: String, versionId: String): File {
        val cleanId = BedrockPackAndWorldManager.normalizeVersionId(versionId)
        val mcRoot = minecraftDir.takeIf { it.isNotBlank() } ?: File("mc").absolutePath
        val versionDir = File(mcRoot, "bedrock_versions/$cleanId").takeIf { it.isDirectory }
        return BedrockPackAndWorldManager.resolveComMojangDir(mcRoot, versionId, versionDir)
    }

    /**
     * 导入资源/地图后若游戏未运行，主动刷新 GDK/UWP Junction 指向当前版本存档，确保开游即可看到导入内容。
     */
    fun syncComMojangJunctionsForImport(targetProfile: File, versionId: String) {
        val isRunning = ProcessHandle.allProcesses().anyMatch {
            it.info().command().orElse("").endsWith("Minecraft.Windows.exe", ignoreCase = true)
        }
        if (isRunning) return
        if (isGdkVersion(versionId)) {
            runCatching { switchGdkProfileJunction(targetProfile, versionId) }
        }
        runCatching { switchProfileJunction(targetProfile) }
    }

    private fun readJunctionTarget(dir: File): File? {
        if (!dir.exists()) return null
        return try {
            val escaped = dir.absolutePath.replace("'", "''")
            val script = "\$i = Get-Item -LiteralPath '$escaped' -Force -ErrorAction SilentlyContinue; " +
                "if (\$i -and \$i.LinkType -eq 'Junction') { Write-Output \$i.Target }"
            val proc = ProcessBuilder("powershell", "-NoProfile", "-Command", script)
                .redirectErrorStream(true).start()
            val out = proc.inputStream.bufferedReader().readText().trim().lines()
                .firstOrNull { it.isNotBlank() }
            proc.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)
            if (out != null && File(out).exists()) File(out).canonicalFile else null
        } catch (_: Exception) {
            null
        }
    }

    private fun isReparsePoint(dir: File): Boolean {
        if (!dir.exists()) return false
        return try {
            val escaped = dir.absolutePath.replace("'", "''")
            val script = "\$i = Get-Item -LiteralPath '$escaped' -Force -ErrorAction SilentlyContinue; " +
                "if (\$i -and \$i.LinkType -eq 'Junction') { Write-Output 'JUNCTION' } else { Write-Output 'NO' }"
            val proc = ProcessBuilder("powershell", "-NoProfile", "-Command", script)
                .redirectErrorStream(true).start()
            val out = proc.inputStream.bufferedReader().readText().trim()
            proc.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)
            if (out.isBlank()) {
                // 无法确定时保守视为 junction，绝不触发数据搬移
                return true
            }
            out.contains("JUNCTION", ignoreCase = true)
        } catch (_: Exception) {
            // 读取失败时保守视为 junction，保护存档不被搬移
            true
        }
    }

    private fun switchProfileJunction(targetProfile: File): Boolean {
        val packageRoots = findInstalledMinecraftPackageRoots()
        if (packageRoots.isEmpty()) {
            println("[Bedrock] 未找到 UWP 包目录，跳过 junction 设置")
            return false
        }

        targetProfile.mkdirs()

        var allOk = true
        packageRoots.forEach { root ->
            val gamesDir = File(root, "LocalState/games")
            gamesDir.mkdirs()
            val comMojang = File(gamesDir, "com.mojang")

            val currentTarget = readJunctionTarget(comMojang)
            if (currentTarget != null && currentTarget == targetProfile.canonicalFile) {
                println("[Bedrock] Junction 已正确指向 ${targetProfile.canonicalFile}，零切换")
                return@forEach
            }

            if (!isReparsePoint(comMojang) && comMojang.exists() && currentTarget == null) {
                println("[Bedrock] 首次迁移：/MOVE 方式将数据移动到版本 profile（无文件复制，速度极快）")
                val moved = tryRobocopyMove(comMojang, targetProfile)
                if (moved) {
                    println("[Bedrock] 数据移动完成: ${targetProfile.absolutePath}")
                    // /MOVE 成功后源目录已由 robocopy 清空，直接删除空壳
                    comMojang.deleteRecursively()
                } else {
                    // /MOVE 失败（跨盘符等极端情况）回退到增量复制+删除
                    println("[Bedrock] /MOVE 失败，回退增量复制")
                    val copied = tryRobocopyIncremental(comMojang, targetProfile)
                    if (copied) {
                        val profileHasData = targetProfile.exists() && (targetProfile.listFiles()?.isNotEmpty() == true)
                        if (profileHasData) {
                            comMojang.deleteRecursively()
                            println("[Bedrock] 增量复制迁移完成: ${targetProfile.absolutePath}")
                        } else {
                            println("[Bedrock] 警告：迁移后 profile 目录为空，保留源目录以保护数据")
                            return@forEach
                        }
                    } else {
                        println("[Bedrock] 数据迁移失败，保留原始 com.mojang 目录以防止数据丢失")
                        return@forEach
                    }
                }
            }

            if (comMojang.exists() || currentTarget != null) {
                val rm = ProcessBuilder("cmd", "/c", "rmdir", comMojang.absolutePath)
                    .redirectErrorStream(true).start()
                rm.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)
                if (comMojang.exists() && comMojang.isDirectory && comMojang.listFiles()?.isEmpty() == true) {
                    comMojang.delete()
                }
                if (comMojang.exists()) {
                    throw RuntimeException(
                        "无法移除旧的 com.mojang 目录/junction: ${comMojang.absolutePath}\n" +
                        "请手动删除该目录后重试，或以管理员身份运行启动器。"
                    )
                }
            }

            // AppContainer 沙箱无法跟随 SymbolicLink，必须用 Junction
            val mk = ProcessBuilder(
                "cmd", "/c", "mklink", "/J",
                comMojang.absolutePath,
                targetProfile.canonicalPath
            ).redirectErrorStream(true).start()
            val mkOut = mk.inputStream.bufferedReader().readText().trim()
            mk.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)
            if (mk.exitValue() != 0 && !comMojang.exists()) {
                throw RuntimeException(
                    "版本存档 Junction 建立失败，请以管理员身份运行启动器。\n" +
                    "路径: ${comMojang.absolutePath}\n错误: $mkOut"
                )
            }
            println("[Bedrock] Junction 建立成功: ${comMojang.absolutePath} → ${targetProfile.canonicalPath}")
        }
        return allOk
    }

    private fun switchGdkProfileJunction(targetProfile: File, versionId: String): Boolean {
        val candidates = resolveGdkFixedComMojangCandidates(versionId)
        targetProfile.mkdirs()
        var allOk = true
        candidates.forEach { fixedComMojang ->
            val ok = switchSingleGdkJunction(fixedComMojang, targetProfile)
            if (!ok) allOk = false
        }
        return allOk
    }

    private fun switchSingleGdkJunction(fixedComMojang: File, targetProfile: File): Boolean {
        val parent = fixedComMojang.parentFile
        if (parent != null && !parent.exists()) {
            parent.mkdirs()
        }
        targetProfile.mkdirs()

        val currentTarget = readJunctionTarget(fixedComMojang)
        if (currentTarget != null && currentTarget == targetProfile.canonicalFile) {
            println("[Bedrock] GDK Junction 已正确指向 ${targetProfile.canonicalFile}，零切换")
            return true
        }

        if (!isReparsePoint(fixedComMojang) && fixedComMojang.exists() && currentTarget == null) {
            println("[Bedrock] GDK 首次迁移：/MOVE 方式将数据移动到版本 profile")
            val moved = tryRobocopyMove(fixedComMojang, targetProfile)
            if (moved) {
                println("[Bedrock] GDK 数据移动完成: ${targetProfile.absolutePath}")
                fixedComMojang.deleteRecursively()
            } else {
                println("[Bedrock] GDK /MOVE 失败，回退增量复制")
                val copied = tryRobocopyIncremental(fixedComMojang, targetProfile)
                if (copied) {
                    val profileHasData = targetProfile.exists() && (targetProfile.listFiles()?.isNotEmpty() == true)
                    if (profileHasData) {
                        fixedComMojang.deleteRecursively()
                        println("[Bedrock] GDK 增量复制迁移完成: ${targetProfile.absolutePath}")
                    } else {
                        println("[Bedrock] GDK 警告：迁移后 profile 目录为空，保留源目录以保护数据")
                        return false
                    }
                } else {
                    println("[Bedrock] GDK 数据迁移失败，保留原始 com.mojang 目录以防止数据丢失")
                    return false
                }
            }
        }

        if (fixedComMojang.exists() || currentTarget != null) {
            val rm = ProcessBuilder("cmd", "/c", "rmdir", fixedComMojang.absolutePath)
                .redirectErrorStream(true).start()
            rm.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)
            if (fixedComMojang.exists() && fixedComMojang.isDirectory && fixedComMojang.listFiles()?.isEmpty() == true) {
                fixedComMojang.delete()
            }
            if (fixedComMojang.exists()) {
                throw RuntimeException(
                    "无法移除旧的 GDK com.mojang 目录/junction: ${fixedComMojang.absolutePath}\n" +
                    "请手动删除该目录后重试，或以管理员身份运行启动器。"
                )
            }
        }

        val mk = ProcessBuilder(
            "cmd", "/c", "mklink", "/J",
            fixedComMojang.absolutePath,
            targetProfile.canonicalPath
        ).redirectErrorStream(true).start()
        val mkOut = mk.inputStream.bufferedReader().readText().trim()
        mk.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)
        if (mk.exitValue() != 0 && !fixedComMojang.exists()) {
            throw RuntimeException(
                "GDK 版本存档 Junction 建立失败，请以管理员身份运行启动器。\n" +
                "路径: ${fixedComMojang.absolutePath}\n错误: $mkOut"
            )
        }
        println("[Bedrock] GDK Junction 建立成功: ${fixedComMojang.absolutePath} → ${targetProfile.canonicalPath}")
        return true
    }

    private fun tryRobocopyMove(sourceDir: File, targetDir: File): Boolean {
        return try {
            val proc = ProcessBuilder(
                "robocopy",
                sourceDir.absolutePath,
                targetDir.absolutePath,
                "/MOVE", "/E", "/R:0", "/W:0", "/MT:16",
                "/NFL", "/NDL", "/NJH", "/NJS", "/NP",
            ).redirectErrorStream(true).start()
            proc.inputStream.bufferedReader().readText()
            proc.waitFor()
            proc.exitValue() <= 7
        } catch (_: Exception) {
            false
        }
    }

    private fun tryRobocopyIncremental(sourceDir: File, targetDir: File): Boolean {
        return try {
            val proc = ProcessBuilder(
                "robocopy",
                sourceDir.absolutePath,
                targetDir.absolutePath,
                "/E", "/R:0", "/W:0", "/MT:16",
                "/NFL", "/NDL", "/NJH", "/NJS", "/NP",
            ).redirectErrorStream(true).start()
            proc.inputStream.bufferedReader().readText()
            proc.waitFor()
            proc.exitValue() <= 7
        } catch (_: Exception) {
            false
        }
    }

    private fun backupBedrockDataFromInstalledPackages(backupDir: File) {}
    private fun restoreBedrockDataToInstalledPackages(backupDir: File) {}

    fun checkRuntime(versionDir: File? = null) {
        runtimeChecked = true
        if (versionDir != null && isGdkDirectory(versionDir, versionDir.name)) {
            ensureGdkRuntimeDependencies(versionDir)
        } else if (versionDir != null && versionDir.isDirectory) {
            ensureVCLibsInstalled()
        }
    }

    private fun ensureGdkRuntimeDependencies(versionDir: File) {
        // 1. Check Microsoft Gaming Services (required for Xbox Live / GDK package licensing)
        val gamingServicesOk = runCatching {
            val proc = ProcessBuilder(
                "powershell", "-NoProfile", "-Command",
                "if (Get-AppxPackage -Name 'Microsoft.GamingServices' -ErrorAction SilentlyContinue) { 'OK' }",
            ).redirectErrorStream(true).start()
            val out = proc.inputStream.bufferedReader().readText().trim()
            proc.waitFor(8, java.util.concurrent.TimeUnit.SECONDS)
            out.contains("OK")
        }.getOrDefault(true)
        if (!gamingServicesOk) {
            throw RuntimeException(
                "缺少 Microsoft Gaming Services（Xbox 游戏服务），GDK 基岩版无法激活启动。\n\n" +
                    "请通过 Microsoft Store 安装「游戏服务 (Gaming Services)」：\n" +
                    "ms-windows-store://pdp/?productid=9MWPM2CQNLHN\n" +
                    "或打开 Xbox 应用自动修复服务后重新启动。",
            )
        }

        // 2. Check VC++ x64 Desktop Runtime (vcruntime140.dll)
        val vcDll = File(System.getenv("SystemRoot") ?: "C:\\Windows", "System32/vcruntime140.dll")
        if (!vcDll.exists()) {
            throw RuntimeException(
                "缺少 Visual C++ 2015-2022 Redistributable (x64)。\n" +
                    "请前往 https://aka.ms/vs/17/release/vc_redist.x64.exe 下载安装后重试。",
            )
        }

        // 3. Install bundled GameInputRedist.msi if not yet recorded in MD3L status marker
        val msiFile = File(versionDir, "Installers/GameInputRedist.msi")
        val md3lConfigDir = File(versionDir, "config/md3l").also { it.mkdirs() }
        val gameInputMarker = File(md3lConfigDir, "gameinput.ok")
        if (msiFile.isFile && !gameInputMarker.exists()) {
            val alreadyInstalled = runCatching {
                val p = ProcessBuilder("reg", "query", "HKLM\\SOFTWARE\\Microsoft\\GameInput")
                    .redirectErrorStream(true).start()
                p.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)
                p.exitValue() == 0
            }.getOrDefault(false)
            if (alreadyInstalled) {
                runCatching { gameInputMarker.writeText("system_detected\n", Charsets.UTF_8) }
            } else {
                println("[MD3L] 正在安装 GDK GameInput 组件: ${msiFile.absolutePath}")
                val escapedMsi = msiFile.absolutePath.replace("'", "''")
                val psCmd = "Start-Process -FilePath 'msiexec.exe' -ArgumentList '/i', '\"$escapedMsi\"', '/qb' -Verb RunAs -Wait"
                val proc = runCatching {
                    ProcessBuilder("powershell", "-NoProfile", "-Command", psCmd)
                        .redirectErrorStream(true).start()
                }.getOrNull()
                if (proc != null) {
                    proc.waitFor(120, java.util.concurrent.TimeUnit.SECONDS)
                    if (proc.exitValue() == 0) {
                        runCatching { gameInputMarker.writeText("installed_${System.currentTimeMillis()}\n", Charsets.UTF_8) }
                        println("[MD3L] GameInput 安装完成")
                    } else {
                        println("[MD3L] GameInput 安装返回码 ${proc.exitValue()}，继续尝试启动")
                    }
                }
            }
        }

        // 4. Diagnostic log for Windows App Runtime 8000.* (GDK UI / WinAppSDK)
        runCatching {
            val p = ProcessBuilder(
                "powershell", "-NoProfile", "-Command",
                "@(Get-AppxPackage -Name '*WinAppRuntime*' | Where-Object { \$_.Version -like '8000.*' }).Count",
            ).redirectErrorStream(true).start()
            val cnt = p.inputStream.bufferedReader().readText().trim().toIntOrNull() ?: -1
            p.waitFor(6, java.util.concurrent.TimeUnit.SECONDS)
            if (cnt in 0..2) {
                println("[MD3L] 提示：检测到 WinAppRuntime 8000.* 组件数量=$cnt，若 GDK 启动异常建议安装 Windows App SDK 1.8 运行时")
            }
        }
    }

    /**
     * 清除目标 EXE 的兼容性“以管理员身份运行 (RUNASADMIN)”标记（参照 BedrockBoot FileCompatibilityChecker）。
     * RUNASADMIN 会破坏 UWP/GDK COM 激活、Xbox 权限通道与 PreLoad.NET 注入。
     */
    private fun clearRunAsAdminFlag(exeFile: File) {
        if (!exeFile.isFile) return
        val fullPath = exeFile.absolutePath.replace("'", "''")
        val s = "\$"
        val script = """
            ${s}target = '$fullPath'
            foreach (${s}hive in @('HKCU:\Software\Microsoft\Windows NT\CurrentVersion\AppCompatFlags\Layers', 'HKLM:\Software\Microsoft\Windows NT\CurrentVersion\AppCompatFlags\Layers')) {
                if (Test-Path ${s}hive) {
                    try {
                        ${s}item = Get-ItemProperty -Path ${s}hive -Name ${s}target -ErrorAction SilentlyContinue
                        if (${s}item) {
                            ${s}val = [string]${s}item.${s}target
                            if (${s}val -match 'RUNASADMIN') {
                                ${s}cleaned = (${s}val -replace 'RUNASADMIN', '').Trim()
                                if ([string]::IsNullOrWhiteSpace(${s}cleaned)) {
                                    Remove-ItemProperty -Path ${s}hive -Name ${s}target -ErrorAction SilentlyContinue
                                } else {
                                    Set-ItemProperty -Path ${s}hive -Name ${s}target -Value ${s}cleaned -ErrorAction SilentlyContinue
                                }
                            }
                        }
                    } catch { }
                }
            }
        """.trimIndent()
        runCatching {
            ProcessBuilder("powershell", "-NoProfile", "-Command", script)
                .redirectErrorStream(true).start()
                .waitFor(5, java.util.concurrent.TimeUnit.SECONDS)
        }
    }

    private fun injectSkinAndUsername(context: LaunchContext) {
        val packagesDir = File(System.getenv("LOCALAPPDATA") ?: return, "Packages")
        if (!packagesDir.isDirectory) return
        val packageRoots = packagesDir.listFiles { file ->
            file.isDirectory && (
                file.name.startsWith("Microsoft.MinecraftUWP", ignoreCase = true) ||
                file.name.startsWith("Microsoft.MinecraftWindows", ignoreCase = true)
            )
        }.orEmpty()

        packageRoots.forEach { root ->
            val mojangDir = File(root, "LocalState/games/com.mojang")
            if (!mojangDir.exists()) mojangDir.mkdirs()
            
            val optionsFile = File(mojangDir, "minecraftpe/options.txt")
            if (optionsFile.exists()) {
                val lines = optionsFile.readLines().toMutableList()
                val idx = lines.indexOfFirst { it.startsWith("mp_username:") }
                if (idx >= 0) {
                    lines[idx] = "mp_username:${context.playerName}"
                } else {
                    lines.add("mp_username:${context.playerName}")
                }
                optionsFile.outputStream().use { fos ->
                    fos.write((lines.joinToString("\n") + "\n").toByteArray(Charsets.UTF_8))
                }
            } else {
                optionsFile.parentFile?.mkdirs()
                optionsFile.outputStream().use { fos ->
                    fos.write("mp_username:${context.playerName}\n".toByteArray(Charsets.UTF_8))
                }
            }

            if (context.skinUri.isNotBlank()) {
                val skinFile = File(context.skinUri)
                if (skinFile.exists()) {
                    val packDir = File(mojangDir, "development_resource_packs/MD3LSkinPack")
                    packDir.mkdirs()
                    val manifestObj = buildJsonObject {
                        put("format_version", 2)
                        put("header", buildJsonObject {
                            put("description", "MD3L Auto-injected Skin Pack")
                            put("name", "MD3L Skin Sync")
                            put("uuid", "ee35fa32-0268-45e0-9bc7-60e0fb2eecbe")
                            put("version", buildJsonArray { add(1); add(0); add(0) })
                            put("min_engine_version", buildJsonArray { add(1); add(16); add(0) })
                        })
                        put("modules", buildJsonArray {
                            add(buildJsonObject {
                                put("description", "MD3L Auto-injected Skin Pack")
                                put("type", "resources")
                                put("uuid", "b6a84f3e-52f1-4328-9418-971ef28baeb1")
                                put("version", buildJsonArray { add(1); add(0); add(0) })
                            })
                        })
                    }
                    val manifestStr = Json { prettyPrint = true }.encodeToString(JsonObject.serializer(), manifestObj)
                    val manifestFile = File(packDir, "manifest.json")
                    manifestFile.outputStream().use { fos ->
                        fos.write(manifestStr.toByteArray(Charsets.UTF_8))
                    }
                    val texturesDir = File(packDir, "textures/entity")
                    texturesDir.mkdirs()
                    
                    File(texturesDir, "steve.png").delete()
                    File(texturesDir, "alex.png").delete()
                    
                    skinFile.copyTo(File(texturesDir, "steve.png"), overwrite = true)
                    skinFile.copyTo(File(texturesDir, "alex.png"), overwrite = true)

                    val globalPacksFile = File(mojangDir, "minecraftpe/global_resource_packs.json")
                    try {
                        val packsArray = if (globalPacksFile.exists()) {
                            Json.parseToJsonElement(globalPacksFile.readText()).jsonArray.toMutableList()
                        } else {
                            mutableListOf()
                        }
                        
                        val exists = packsArray.any { it.jsonObject["pack_id"]?.jsonPrimitive?.content == "ee35fa32-0268-45e0-9bc7-60e0fb2eecbe" }
                        if (!exists) {
                            val newPack = buildJsonObject {
                                put("pack_id", "ee35fa32-0268-45e0-9bc7-60e0fb2eecbe")
                                put("version", buildJsonArray { add(1); add(0); add(0) })
                                put("subpack", "")
                            }
                            packsArray.add(newPack)
                            val newGlobalStr = Json { prettyPrint = true }.encodeToString(JsonArray.serializer(), JsonArray(packsArray))
                            globalPacksFile.outputStream().use { fos ->
                                fos.write(newGlobalStr.toByteArray(Charsets.UTF_8))
                            }
                        }
                    } catch (e: Exception) {
                        println("[Bedrock] 更新 global_resource_packs.json 失败: ${e.message}")
                    }
                }
            } else {
                val globalPacksFile = File(mojangDir, "minecraftpe/global_resource_packs.json")
                if (globalPacksFile.exists()) {
                    try {
                        val packsArray = Json.parseToJsonElement(globalPacksFile.readText()).jsonArray
                        val filtered = packsArray.filterNot { it.jsonObject["pack_id"]?.jsonPrimitive?.content == "ee35fa32-0268-45e0-9bc7-60e0fb2eecbe" }
                        if (filtered.size != packsArray.size) {
                            val filteredStr = Json { prettyPrint = true }.encodeToString(JsonArray.serializer(), JsonArray(filtered))
                            globalPacksFile.outputStream().use { fos ->
                                fos.write(filteredStr.toByteArray(Charsets.UTF_8))
                            }
                        }
                    } catch (_: Exception) {}
                }
            }
        }
    }

    private fun injectBedrockGameOptions(comMojangDir: File, context: LaunchContext) {
        runCatching {
            val settings = runBlocking { AppSettings.load() }
            val injections = mutableMapOf<String, String>()
            if (settings.bedrockFpsLimit > 0)           injections["max_framerate"] = settings.bedrockFpsLimit.toString()
            if (settings.bedrockRenderDistance > 0)     injections["gfx_viewdistance"] = (settings.bedrockRenderDistance * 16).toString()
            if (settings.bedrockSimulationDistance > 0) injections["gfx_simulation_distance"] = (settings.bedrockSimulationDistance * 16).toString()
            if (settings.bedrockShowCoordinates)        injections["show_coordinates"] = "1"
            if (settings.bedrockHideHud)                injections["show_hud"] = "0"
            if (settings.bedrockAllowCheats)            injections["allow_cheats"] = "1"
            if (settings.bedrockMuteSounds)             injections["audio_master_volume"] = "0"
            if (injections.isEmpty()) return@runCatching
            val optionsFile = File(comMojangDir, "minecraftpe/options.txt")
            optionsFile.parentFile?.mkdirs()
            val existing = if (optionsFile.exists()) {
                optionsFile.readLines(Charsets.UTF_8).associate { line ->
                    val eq = line.indexOf('=')
                    if (eq > 0) line.substring(0, eq).trim() to line.substring(eq + 1).trim()
                    else line to ""
                }.toMutableMap()
            } else mutableMapOf()
            injections.forEach { (k, v) -> existing[k] = v }
            optionsFile.writeText(existing.entries.joinToString("\n") { (k, v) -> "$k=$v" }, Charsets.UTF_8)
            println("[MD3L] 已注入基岩版游戏选项: ${injections.keys.joinToString()}")
        }.onFailure { println("[MD3L] 注入游戏选项失败: ${it.message}") }
    }

    fun isGdkDirectory(versionDir: File, versionId: String = versionDir.name): Boolean {
        return File(versionDir, "MicrosoftGame.Config").isFile || isGdkVersion(versionId)
    }

    fun isGdkVersion(versionId: String): Boolean {
        val GDK_THRESHOLD = listOf(1, 20, 120, 4)
        val parts = versionId.trim().split(".").mapNotNull { it.toIntOrNull() }
        if (parts.size < 4) return false
        for (i in 0 until 4) {
            val a = parts.getOrElse(i) { 0 }
            val b = GDK_THRESHOLD.getOrElse(i) { 0 }
            if (a != b) return a > b
        }
        return true // 完全相等也算 GDK
    }

    /**
     * 1. 版本隔离（Junction 切换） → 2. COM 激活（注册+启动） → 3. 驻留等待进程退出
     * 移除了窗口句柄检测和超时强杀逻辑。
     */
    override fun execute(context: LaunchContext): Process {
        runtimeChecked = true

        if (context.version.type == "bedrock" && context.version.versionDir.isNotBlank()) {
            val versionDir = File(context.version.versionDir)
            val versionId = versionDir.name

            // 注意：GDK 版本不能裸跑 Minecraft.Windows.exe。
            // 裸进程没有 UWP 包标识（package identity），Xbox 许可证/授权查询会失败，
            // 正版账号也会被判定为「试玩版」。必须先 Add-AppxPackage -Register 注册，
            // 再通过 COM 激活（ActivateApplication），使进程带包标识，正版授权才生效。
            // 因此 GDK + MSA 也统一走下方的 launchViaComActivation 路径

            // 清除 RUNASADMIN 兼容标记，保证 COM 激活与 PreLoad.NET 正常执行
            clearRunAsAdminFlag(File(versionDir, "Minecraft.Windows.exe"))

            // 版本隔离：切换 com.mojang Junction
            onProgress?.invoke(30, "正在切换版本存档…")
            val targetProfile = resolveBedrockVersionComMojang(context.minecraftDir, context.version.id)
            stopRunningMinecraft()
            // GDK 版本通过 -Register 以 UWP 包身份运行，游戏实际读取
            // LocalState/games/com.mojang（UWP 标准路径）；同时也可能读取
            // %APPDATA%\Minecraft Bedrock\users\...（GDK 原生路径）。
            // 两条路径都必须切换到版本隔离目录，否则会出现存档串用。
            if (isGdkDirectory(versionDir, versionId)) {
                val uwpOk = runCatching { switchProfileJunction(targetProfile) }.onFailure {
                    println("[MD3L] GDK UWP Junction 切换失败: ${it.message}")
                }.getOrDefault(false)
                val gdkOk = runCatching { switchGdkProfileJunction(targetProfile, versionId) }.onFailure {
                    println("[MD3L] GDK 固定路径 Junction 切换失败: ${it.message}")
                }.getOrDefault(false)
                if (!uwpOk && !gdkOk) {
                    println("[MD3L] 警告：GDK 版本存档隔离未完全生效，游戏可能读取共享存档")
                }
            } else {
                runCatching { switchProfileJunction(targetProfile) }
            }
            println("[MD3L] 版本存档已隔离: ${targetProfile.absolutePath}")

            runCatching { injectBedrockGameOptions(targetProfile, context) }
            File(versionDir, "config/md3l/crash").mkdirs()

            // COM 注册 + 激活（GDK 通用）
            onProgress?.invoke(35, "正在准备 PreLoad.NET、DLL 模组与 LeviLamina 加载环境…")
            val injectionPlan = kotlinx.coroutines.runBlocking {
                runCatching { BedrockDllModManager.prepareForLaunch(versionDir) }
                    .onFailure { println("[MD3L] 模组预处理警告: ${it.message}") }
                    .getOrNull()
            }
            val startedAt = System.currentTimeMillis()
            val proc = launchViaComActivation(
                versionDir = versionDir,
                versionId = versionId,
                delayedTargets = injectionPlan?.delayedInjectTargets ?: emptyList(),
            )
            kotlin.concurrent.thread(isDaemon = true, name = "md3l-playtime-$versionId") {
                runCatching { proc.waitFor() }
                BedrockPackAndWorldManager.recordSessionPlayTime(versionDir, System.currentTimeMillis() - startedAt)
            }
            return proc
        }

        // 系统已安装的基岩版（未托管版本目录）
        val detectedAumid = detectInstalledMinecraft()
            ?: throw RuntimeException(
                "基岩版启动失败：未检测到已安装的 Minecraft 基岩版。\n" +
                "请确保已通过 Microsoft Store 或下载安装页完成安装。"
            )
        activateUwpApplication(detectedAumid)
        println("[MD3L] COM 系统包激活成功 AUMID=$detectedAumid")
        onProgress?.invoke(95, "已激活，等待游戏进程…")
        return uwpMonitorProcess()
    }

    private fun stopRunningMinecraft() {
        runCatching {
            val script = "Get-Process -Name 'Minecraft.Windows','Minecraft.Windows.exe' -ErrorAction SilentlyContinue | Stop-Process -Force -ErrorAction SilentlyContinue"
            ProcessBuilder("powershell", "-NoProfile", "-Command", script)
                .redirectErrorStream(true).start()
                .waitFor(10, java.util.concurrent.TimeUnit.SECONDS)
            println("[MD3L] 已停止运行中的 Minecraft 进程（确保 Junction 可切换）")
        }.onFailure { println("[MD3L] 停止 Minecraft 进程失败（不影响启动）: ${it.message}") }
    }

    /**
     * GDK + MSA 正版快速启动：直接执行 EXE，不经过 COM 激活。
     */
    private fun launchGdkMsaDirect(versionDir: File, versionId: String): Process {
        onProgress?.invoke(30, "正版账户，GDK 快速启动…")
        val exeFile = File(versionDir, "Minecraft.Windows.exe")
        if (!exeFile.isFile) throw RuntimeException(
            "GDK 版本 $versionId 目录中未找到 Minecraft.Windows.exe。\n目录: ${versionDir.absolutePath}\n\n" +
            "可能的原因与解决方案：\n" +
            "1. XVD 解码器解压失败，MSIXVC 包体可能使用了不同的 CIK 密钥或包体已损坏。\n" +
            "2. 下载的安装包可能不完整，请删除该版本后重新下载安装。\n" +
            "3. 如果问题持续，尝试先通过启动器「设置 → 基岩版设置」切换下载源（自动/MCAPPX）。"
        )
        onProgress?.invoke(80, "正在启动 Minecraft.Windows.exe…")
        println("[MD3L] GDK 正版快速启动: ${exeFile.absolutePath}")
        val beforePids = ProcessHandle.allProcesses()
            .filter { it.info().command().orElse("").endsWith("Minecraft.Windows.exe") }
            .map { it.pid() }.toList()
        val pb = ProcessBuilder(exeFile.absolutePath).directory(versionDir)
        configureVcLibsEnvironment(pb)
        pb.start()
        onProgress?.invoke(95, "已启动，等待游戏进程…")
        return waitForMinecraftProcess(beforePids, timeoutMs = 30_000)
    }

    /**
     * COM 激活通用流程：查找/注册包 → COM 激活 → 驻留监控。
     * GDK 离线版和标准 UWP 版共用此路径，消除冗余代码。
     */
    private fun launchViaComActivation(
        versionDir: File,
        versionId: String,
        delayedTargets: List<Pair<File, Int>> = emptyList(),
    ): Process {
        val manifestFile = File(versionDir, "AppxManifest.xml")
        if (!manifestFile.isFile) throw RuntimeException(
            "版本 $versionId 目录中未找到 AppxManifest.xml。\n目录: ${versionDir.absolutePath}\n\n" +
            "可能的原因与解决方案：\n" +
            "1. GDK/MSIXVC 包体需要专用 Extractor 解压，请确认工具链完整。\n" +
            "2. 尝试删除该版本目录后重新下载安装。\n" +
            "3. UWP 版本建议通过启动器内嵌的下载页面重新获取。"
        )
        val packageFile = resolveSelectedVersionPackage(versionDir) ?: manifestFile
        val prewarmed = getPrewarmedSlot(versionDir)
        val fastSlot = prewarmed ?: resolveInstalledSelectedVersionSlot(versionDir, packageFile)
        val slot = if (fastSlot != null) {
            onProgress?.invoke(75, if (prewarmed != null) "预热命中，准备激活游戏…" else "命中已注册槽位，准备激活游戏…")
            fastSlot
        } else {
            onProgress?.invoke(55, "正在注册 GDK 应用包…")
            installSelectedVersionPackageSlot(versionDir, packageFile, onProgress)
        }

        val isGdk = isGdkDirectory(versionDir, versionId)
        val beforePids = ProcessHandle.allProcesses()
            .filter { it.info().command().orElse("").endsWith("Minecraft.Windows.exe", ignoreCase = true) }
            .map { it.pid() }
            .toList()
            .toSet()

        if (isGdk) {
            onProgress?.invoke(85, "正在通过系统 Shell 启动 GDK 游戏…")
            val launchedPid = launchViaExplorerShell(slot.aumid, beforePids, versionDir, timeoutMs = 10_000L)
            if (launchedPid != null) {
                println("[MD3L] Explorer Shell 启动 GDK 成功: PID=$launchedPid, AUMID=${slot.aumid}")
                if (delayedTargets.isNotEmpty()) {
                    BedrockDllModManager.scheduleDelayedInjections(launchedPid, delayedTargets)
                }
                onProgress?.invoke(96, "游戏已启动，正在建立监控…")
                return monitorMinecraftPid(launchedPid, versionDir)
            }
            println("[MD3L] Explorer Shell 未检测到存活的 Minecraft.Windows.exe，尝试 COM 激活备用通道")
        }

        onProgress?.invoke(90, "正在通过 COM 激活游戏进程…")
        var comActivated = false
        var activatedPid = 0
        try {
            val pid = activateUwpApplication(slot.aumid)
            activatedPid = pid
            println("[MD3L] COM 激活成功: PID=$pid, AUMID=${slot.aumid}")
            comActivated = true
        } catch (e: Exception) {
            println("[MD3L] COM 激活失败，清除 marker 重注册: ${e.message}")
            File(versionDir, ".installed").delete()
            invalidateInstalledPackageFamilyCache()
            invalidatePrewarm(versionDir)
            onProgress?.invoke(60, "槽位失效，重新注册应用包…")
            val newSlot = installSelectedVersionPackageSlot(versionDir, packageFile, onProgress)
            if (isGdk) {
                val retryPid = launchViaExplorerShell(newSlot.aumid, beforePids, versionDir, timeoutMs = 10_000L)
                if (retryPid != null) {
                    if (delayedTargets.isNotEmpty()) {
                        BedrockDllModManager.scheduleDelayedInjections(retryPid, delayedTargets)
                    }
                    onProgress?.invoke(96, "重注册启动成功，正在建立监控…")
                    return monitorMinecraftPid(retryPid, versionDir)
                }
            }
            onProgress?.invoke(90, "重注册完成，正在激活…")
            try {
                val pid2 = activateUwpApplication(newSlot.aumid)
                activatedPid = pid2
                println("[MD3L] 重注册激活成功: PID=$pid2")
                comActivated = true
            } catch (e2: Exception) {
                println("[MD3L] 重注册激活仍然失败: ${e2.message}")
            }
        }

        // 验证 COM 激活是否真的产生了稳定存活的 Minecraft.Windows.exe 进程
        if (comActivated) {
            val deadline = System.currentTimeMillis() + 6000
            while (System.currentTimeMillis() < deadline) {
                val handle = (if (activatedPid > 0) ProcessHandle.of(activatedPid.toLong()).orElse(null) else null)
                    ?.takeIf { it.isAlive }
                    ?: findNewMinecraftProcess(beforePids, versionDir)
                if (handle != null && handle.isAlive) {
                    Thread.sleep(650)
                    if (handle.isAlive) {
                        val livePid = handle.pid()
                        println("[MD3L] COM 激活后检测到稳定游戏进程: PID=$livePid")
                        if (delayedTargets.isNotEmpty()) {
                            BedrockDllModManager.scheduleDelayedInjections(livePid, delayedTargets)
                        }
                        onProgress?.invoke(96, "已激活，等待游戏窗口…")
                        return monitorMinecraftPid(livePid, versionDir)
                    }
                }
                Thread.sleep(200)
            }
            println("[MD3L] COM 激活后进程未保持存活，切换直接启动 EXE 回退")
        } else {
            println("[MD3L] COM 激活失败，切换直接启动 EXE 回退")
        }

        // 回退：直接启动 Minecraft.Windows.exe
        onProgress?.invoke(88, "正在直接启动 Minecraft.Windows.exe…")
        return launchDirectExe(versionDir, versionId, delayedTargets)
    }

    private fun launchViaExplorerShell(
        aumid: String,
        beforePids: Set<Long>,
        versionDir: File,
        timeoutMs: Long,
    ): Long? {
        runCatching {
            ProcessBuilder("explorer.exe", "shell:AppsFolder\\$aumid").start()
        }.onFailure {
            println("[MD3L] Explorer Shell 启动异常: ${it.message}")
            return null
        }

        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val handle = findNewMinecraftProcess(beforePids, versionDir)
            if (handle != null && handle.isAlive) {
                Thread.sleep(650)
                if (handle.isAlive) return handle.pid()
            }
            Thread.sleep(200)
        }
        return null
    }

    private fun findNewMinecraftProcess(beforePids: Set<Long>, versionDir: File?): ProcessHandle? {
        val all = ProcessHandle.allProcesses()
            .filter {
                val cmd = it.info().command().orElse("")
                cmd.endsWith("Minecraft.Windows.exe", ignoreCase = true)
            }
            .filter { !beforePids.contains(it.pid()) && it.isAlive }
            .toList()
        if (all.isEmpty()) return null
        if (versionDir != null) {
            val prefix = versionDir.absolutePath.trimEnd('\\', '/').lowercase()
            all.firstOrNull {
                it.info().command().orElse("").lowercase().startsWith(prefix)
            }?.let { return it }
        }
        return all.first()
    }

    /**
     * 直接启动 Minecraft.Windows.exe 作为 COM 激活失败的回退方案。
     * FullTrust 应用（非纯沙箱 UWP）允许裸 exe 运行。
     */
    private fun launchDirectExe(
        versionDir: File,
        versionId: String,
        delayedTargets: List<Pair<File, Int>> = emptyList(),
    ): Process {
        val exeFile = File(versionDir, "Minecraft.Windows.exe")
        if (!exeFile.isFile) throw RuntimeException(
            "基岩版 $versionId 无法启动：未找到 Minecraft.Windows.exe。\n" +
            "COM 激活失败且无 EXE 可回退。\n目录: ${versionDir.absolutePath}"
        )
        onProgress?.invoke(88, "正在直接启动 Minecraft.Windows.exe…")
        val beforePids = ProcessHandle.allProcesses()
            .filter { it.info().command().orElse("").endsWith("Minecraft.Windows.exe") }
            .map { it.pid() }.toList()
        val pb = ProcessBuilder(exeFile.absolutePath).directory(versionDir)
        configureVcLibsEnvironment(pb)
        pb.start()
        println("[MD3L] 直接启动 EXE 回退完成: ${exeFile.absolutePath}")
        onProgress?.invoke(95, "已启动，等待游戏进程…")
        return waitForMinecraftProcess(beforePids, timeoutMs = 30_000, delayedTargets = delayedTargets)
    }

    private fun monitorMinecraftPid(pid: Long, versionDir: File? = null): Process =
        Win32NativeProcessMonitor(pid, versionDir)

    /**
     * In-JVM Win32 进程监视器（参照 BedrockBoot GameCrashReportWatcher）：
     * 直接持有 Windows 句柄等待真实退出码，彻底消除 PowerShell 冷启动延迟与误报 exit 1。
     */
    private class Win32NativeProcessMonitor(
        private val pid: Long,
        private val versionDir: File?,
    ) : Process() {

        private val pipeOut = java.io.PipedOutputStream()
        private val pipeIn = java.io.PipedInputStream(pipeOut, 16 * 1024)
        private val emptyErr = java.io.ByteArrayInputStream(ByteArray(0))
        private val closedOut = java.io.ByteArrayOutputStream()
        private val doneLatch = java.util.concurrent.CountDownLatch(1)
        @Volatile
        private var exitCodeValue = 0

        init {
            kotlin.concurrent.thread(isDaemon = true, name = "md3l-mc-watch-$pid") {
                val writer = pipeOut.bufferedWriter(Charsets.UTF_8)
                try {
                    writer.appendLine("[MD3L] 正在监视 Minecraft.Windows.exe (PID=$pid)")
                    versionDir?.let { writer.appendLine("[MD3L] 实例目录: ${it.absolutePath}") }
                    writer.flush()

                    val k32 = Kernel32.INSTANCE
                    val access = WinNT.SYNCHRONIZE or WinNT.PROCESS_QUERY_LIMITED_INFORMATION
                    val handle = k32.OpenProcess(access, false, pid.toInt())
                    if (handle != null) {
                        try {
                            k32.WaitForSingleObject(handle, WinBase.INFINITE)
                            val codeRef = IntByReference()
                            exitCodeValue = if (k32.GetExitCodeProcess(handle, codeRef)) codeRef.value else 0
                        } finally {
                            k32.CloseHandle(handle)
                        }
                    } else {
                        // 回退到 ProcessHandle 等待
                        ProcessHandle.of(pid).ifPresent { it.onExit().join() }
                        exitCodeValue = 0
                    }

                    writer.appendLine("[MD3L] 游戏进程已退出 (PID=$pid, exitCode=$exitCodeValue / 0x${Integer.toHexString(exitCodeValue)})")
                    if (exitCodeValue != 0 && versionDir != null) {
                        val crashDirs = listOf(File(versionDir, "config/md3l/crash"), File(versionDir, "logs/crash-reports"))
                        val recentDump = crashDirs.filter { it.isDirectory }
                            .flatMap { it.listFiles()?.toList().orEmpty() }
                            .filter { it.isFile && (it.name.endsWith(".txt", true) || it.name.endsWith(".log", true)) }
                            .maxByOrNull { it.lastModified() }
                        if (recentDump != null && System.currentTimeMillis() - recentDump.lastModified() < 60_000L) {
                            writer.appendLine("[MD3L] 发现崩溃报告: ${recentDump.absolutePath}")
                            runCatching {
                                recentDump.readLines(Charsets.UTF_8).take(20).forEach { writer.appendLine(it) }
                            }
                        }
                    }
                    writer.flush()
                } catch (e: Throwable) {
                    runCatching { writer.appendLine("[MD3L] 进程监视异常: ${e.message}"); writer.flush() }
                } finally {
                    runCatching { writer.close() }
                    doneLatch.countDown()
                }
            }
        }

        override fun getOutputStream(): java.io.OutputStream = closedOut
        override fun getInputStream(): InputStream = pipeIn
        override fun getErrorStream(): InputStream = emptyErr

        override fun waitFor(): Int {
            doneLatch.await()
            return exitCodeValue
        }

        override fun waitFor(timeout: Long, unit: java.util.concurrent.TimeUnit): Boolean =
            doneLatch.await(timeout, unit)

        override fun exitValue(): Int {
            if (doneLatch.count > 0L) throw IllegalThreadStateException("Process still running")
            return exitCodeValue
        }

        override fun destroy() {
            ProcessHandle.of(pid).ifPresent { it.destroy() }
        }

        override fun destroyForcibly(): Process {
            ProcessHandle.of(pid).ifPresent { it.destroyForcibly() }
            return this
        }

        override fun isAlive(): Boolean = doneLatch.count > 0L
    }

    private fun uwpMonitorProcess(): Process {
        // 只等待 Minecraft.Windows 进程出现，不检查窗口句柄
        val script = """
            ${'$'}deadline = (Get-Date).AddSeconds(30)
            do {
                Start-Sleep -Milliseconds 200
                ${'$'}mc = Get-Process -Name 'Minecraft.Windows' -ErrorAction SilentlyContinue | Select-Object -First 1
            } while (-not ${'$'}mc -and (Get-Date) -lt ${'$'}deadline)
            if (-not ${'$'}mc) { exit 1 }
            Wait-Process -Id ${'$'}mc.Id -ErrorAction SilentlyContinue
        """.trimIndent()
        return ProcessBuilder("powershell", "-NoProfile", "-Command", script)
            .redirectErrorStream(true).start()
    }

    private fun waitForMinecraftProcess(
        beforePids: List<Long>,
        timeoutMs: Long,
        delayedTargets: List<Pair<File, Int>> = emptyList(),
    ): Process {
        val deadline = System.currentTimeMillis() + timeoutMs
        var mcHandle: ProcessHandle? = null
        while (System.currentTimeMillis() < deadline) {
            mcHandle = ProcessHandle.allProcesses()
                .filter { it.info().command().orElse("").endsWith("Minecraft.Windows.exe") }
                .filter { !beforePids.contains(it.pid()) }
                .findFirst().orElse(null)
            if (mcHandle != null) break
            Thread.sleep(200)
        }
        val foundHandle = mcHandle
            ?: throw RuntimeException("等待 Minecraft.Windows.exe 超时（${timeoutMs / 1000}s），游戏未能启动。")
        println("[MD3L] 游戏进程已就绪: PID=${foundHandle.pid()}")
        if (delayedTargets.isNotEmpty()) {
            BedrockDllModManager.scheduleDelayedInjections(foundHandle.pid(), delayedTargets)
        }
        onProgress?.invoke(100, "游戏已启动")
        return monitorMinecraftPid(foundHandle.pid(), null)
    }

    suspend fun installBedrockVersion(bundleFile: File, version: String) = withContext(Dispatchers.IO) {
        try {
            val settings = AppSettings.load()
            val targetSlotDir = File(settings.minecraftDir, "bedrock_versions/$version")
            if (targetSlotDir.exists()) targetSlotDir.deleteRecursively()
            targetSlotDir.mkdirs()
            val tempAppxFile = File(targetSlotDir, "temp_payload_x64.appx")
            try {
                val ext = bundleFile.extension.lowercase()
                if (ext == "appxbundle" || ext == "msixbundle") {
                    ZipFile(bundleFile).use { bundleZip ->
                        val payloadEntry = bundleZip.entries().asSequence().firstOrNull { entry ->
                            isTargetArchPayload(entry.name, "x64")
                        } ?: throw RuntimeException("未在 Bundle 中找到 _x64.appx 核心负载: ${bundleFile.absolutePath}")
                        bundleZip.getInputStream(payloadEntry).use { input ->
                            BufferedInputStream(input).use { bufferedInput ->
                                BufferedOutputStream(tempAppxFile.outputStream()).use { output ->
                                    copyStream(bufferedInput, output)
                                }
                            }
                        }
                    }
                    extractZipToDir(tempAppxFile, targetSlotDir)
                } else {
                    extractZipToDir(bundleFile, targetSlotDir)
                }
                deleteAppxSignature(targetSlotDir)
            } finally {
                tempAppxFile.delete()
            }
        } catch (e: Exception) {
            e.printStackTrace()
            throw e
        }
    }

    private fun deleteAppxSignature(dir: File) {
        val signature = File(dir, "AppxSignature.p7x")
        if (signature.exists() && !signature.delete()) {
            println("[Bedrock] AppxSignature.p7x 删除失败: ${signature.absolutePath}")
        }
    }

    private fun resolveSelectedVersionPackage(versionDir: File): File? {
        val marker = File(versionDir, ".installed")
        val sourceFromMarker = if (marker.exists()) marker.readLines().firstOrNull { it.startsWith("source=") }
            ?.substringAfter("source=")
            ?.let(::File)
        else null
        val source = sourceFromMarker ?: File(versionDir.parentFile, "cache/Minecraft-${versionDir.name}.Appx")
        if (!source.isFile) return null
        val ext = source.extension.lowercase()
        return if (ext == "appx" || ext == "appxbundle" || ext == "msixbundle") source else null
    }

    internal data class RegisteredSlot(
        val aumid: String,
        val packageFullName: String,
        val log: String,
    )

    private fun resolveInstalledSelectedVersionSlot(versionDir: File, packageFile: File): RegisteredSlot? {
        val marker = File(versionDir, ".installed")
        if (!marker.isFile) return null
        val lines = runCatching { marker.readLines(Charsets.UTF_8) }.getOrDefault(emptyList())
        val markerSource = lines.firstOrNull { it.startsWith("source=") }?.substringAfter("source=")
        val markerAumid = lines.firstOrNull { it.startsWith("aumid=") }?.substringAfter("aumid=")?.takeIf { it.contains("!") }
        val markerPackageFullName = lines.firstOrNull { it.startsWith("packageFullName=") }
            ?.substringAfter("packageFullName=")
            ?.takeIf { it.isNotBlank() }
        val expectedManifest = File(versionDir, "AppxManifest.xml").absolutePath
        val sourceMatches = markerSource == packageFile.absolutePath ||
            markerSource == expectedManifest ||
            (markerSource != null && File(markerSource).parentFile?.absolutePath == versionDir.absolutePath)
        if (!sourceMatches) return null
        if (markerAumid == null || markerPackageFullName == null) return null

        val currentPkg = runCatching {
            val escapedPath = versionDir.absolutePath.trimEnd('\\', '/').replace("'", "''")
            val script = "Get-AppxPackage | Where-Object { \$_.InstallLocation -ieq '$escapedPath' } | Select-Object -First 1 | ForEach-Object { Write-Output \$_.InstallLocation }"
            val proc = ProcessBuilder("powershell", "-NoProfile", "-Command", script)
                .redirectErrorStream(true).start()
            val out = proc.inputStream.bufferedReader().readText().trim()
            proc.waitFor()
            out
        }.getOrDefault("")
        val expectedPath = versionDir.absolutePath.trimEnd('\\', '/')
        val actualPath = currentPkg.trimEnd('\\', '/')
        if (actualPath.isBlank() || !actualPath.equals(expectedPath, ignoreCase = true)) {
            println("[MD3L] 安装位置不匹配（当前=$actualPath，期望=$expectedPath），强制重注册")
            marker.delete()
            return null
        }
        println("[MD3L] 快速路径命中: $markerAumid @ $actualPath")
        return RegisteredSlot(markerAumid, markerPackageFullName, "FAST_PATH")
    }

    private fun invalidateInstalledPackageFamilyCache() {
        packageFamilyCacheAt = 0L
        packageFullNameByFamily = emptyMap()
    }

    private fun getInstalledPackageFullNameByFamily(forceRefresh: Boolean = false): Map<String, String> {
        val now = System.currentTimeMillis()
        if (!forceRefresh && now - packageFamilyCacheAt < PACKAGE_FAMILY_CACHE_TTL_MS && packageFullNameByFamily.isNotEmpty()) {
            return packageFullNameByFamily
        }
        return try {
                val script = "Get-AppxPackage -Name 'Microsoft.Minecraft*' | ForEach-Object { Write-Output (\"{0}|{1}\" -f \$_.PackageFamilyName, \$_.PackageFullName) }"
            val proc = ProcessBuilder("powershell", "-NoProfile", "-Command", script)
                .redirectErrorStream(true).start()
            val output = proc.inputStream.bufferedReader().readText()
            proc.waitFor()
            val map = output.lineSequence()
                .map { it.trim() }
                .filter { it.isNotBlank() && "|" in it }
                .mapNotNull { line ->
                    val sep = line.indexOf('|')
                    if (sep <= 0 || sep >= line.lastIndex) return@mapNotNull null
                    val family = line.substring(0, sep).trim().lowercase()
                    val fullName = line.substring(sep + 1).trim()
                    if (family.isBlank() || fullName.isBlank()) null else family to fullName
                }
                .toMap()
            if (map.isNotEmpty()) {
                packageFullNameByFamily = map
                packageFamilyCacheAt = now
                map
            } else {
                packageFullNameByFamily
            }
        } catch (_: Exception) {
            packageFullNameByFamily
        }
    }

    private fun queryInstalledPackageFullNameByAumid(aumid: String): String? {
        val family = aumid.substringBefore("!").trim().lowercase()
        if (family.isBlank()) return null
        val cached = packageFullNameByFamily[family]
        if (cached != null) return cached
        return getInstalledPackageFullNameByFamily(forceRefresh = true)[family]
    }

    private fun appendInstallMarkerSlot(versionDir: File, packageFile: File, aumid: String, packageFullName: String) {
        val marker = File(versionDir, ".installed")
        val lines = if (marker.exists()) marker.readLines(Charsets.UTF_8).filterNot {
            it.startsWith("source=") ||
                it.startsWith("aumid=") ||
                it.startsWith("packageFullName=") ||
                it.startsWith("slotUpdatedAt=")
        } else emptyList()
        marker.writeText(
            (lines + listOf(
                "source=${packageFile.absolutePath}",
                "aumid=$aumid",
                "packageFullName=$packageFullName",
                "slotUpdatedAt=${System.currentTimeMillis()}",
            )).joinToString("\n") + "\n",
            Charsets.UTF_8,
        )
    }

    private fun installSelectedVersionPackageSlot(versionDir: File, packageFile: File, onProgress: ((Int, String) -> Unit)? = null): RegisteredSlot {
        invalidateInstalledPackageFamilyCache()

        val manifestFile = File(versionDir, "AppxManifest.xml")
        if (!manifestFile.isFile) {
            throw RuntimeException(
                "基岩版 ${versionDir.name} 目录中未找到 AppxManifest.xml。\n" +
                "目录: ${versionDir.absolutePath}\n\n" +
                "可能的原因与解决方案：\n" +
                "1. 下载的安装包不完整或 XVD 解码器解压失败。\n" +
                "2. 请删除该版本目录，重新下载安装。\n" +
                "3. 通过启动器「设置 → 基岩版设置」尝试切换下载源。\n" +
                "4. 若问题持续，请尝试下载 UWP 旧版本（1.20.x 以下）。"
            )
        }

        val workingManifest = sanitizeManifestForRegister(manifestFile)
        val manifestPath = workingManifest.absolutePath.replace("'", "''")
        val versionDirPath = versionDir.absolutePath.trimEnd('\\', '/').replace("'", "''")
        onProgress?.invoke(55, "正在准备 Appx 清单…")
        val s = "\$"
        val script = """
            ${s}ProgressPreference = 'SilentlyContinue'
            ${s}ErrorActionPreference = 'Stop'
            try { [Console]::OutputEncoding = [System.Text.Encoding]::UTF8 } catch { }
            ${s}log = New-Object System.Collections.Generic.List[string]
            try { Get-Process -Name 'Minecraft.Windows' -ErrorAction SilentlyContinue | Stop-Process -Force -ErrorAction SilentlyContinue; ${s}log.Add('STOP_PROCESS_OK') } catch { ${s}log.Add(('STOP_PROCESS_SKIP {0}' -f ${s}_.Exception.Message)) }
            ${s}targetDir = '$versionDirPath'
            function Register-Slot { Add-AppxPackage -Register '$manifestPath' -ForceApplicationShutdown -ForceUpdateFromAnyVersion -ErrorAction Stop }
            function Remove-Conflicts {
                # 移除安装位置不等于本版本目录的 Minecraft 包（含商店打包版）。仅注销当前用户注册，
                # 不影响微软账号上的购买/许可，用户随时可从商店重新安装。
                Get-AppxPackage -Name 'Microsoft.Minecraft*' -ErrorAction SilentlyContinue | Where-Object { ${s}_.InstallLocation -and (${s}_.InstallLocation.TrimEnd('\','/') -ine ${s}targetDir) } | ForEach-Object {
                    try { Remove-AppxPackage -Package ${s}_.PackageFullName -ErrorAction Stop; ${s}log.Add(('REMOVE_CONFLICT_OK {0}' -f ${s}_.PackageFullName)) }
                    catch { ${s}log.Add(('REMOVE_CONFLICT_FAIL {0} {1}' -f ${s}_.PackageFullName, ${s}_.Exception.Message)) }
                }
            }
            try {
                Register-Slot
                ${s}log.Add('REGISTER_OK')
            } catch {
                ${s}regErr = ${s}_.Exception.Message
                ${s}log.Add(('REGISTER_RETRY {0}' -f ${s}regErr))
                # 0x80073CFB：已安装打包版（商店版），未打包版无法替换 → 先移除冲突包再重试
                if (${s}regErr -match '80073CFB' -or ${s}regErr -match '已安装' -or ${s}regErr -match 'already installed' -or ${s}regErr -match 'packaged version' -or ${s}regErr -match '打包版本') {
                    Remove-Conflicts
                    try { Register-Slot; ${s}log.Add('REGISTER_OK_AFTER_REMOVE') }
                    catch {
                        ${s}log.Add(('REGISTER_FAIL {0}' -f ${s}_.Exception.Message))
                        ${s}log | ForEach-Object { Write-Output ${s}_ }
                        exit 31
                    }
                } else {
                    ${s}log.Add(('REGISTER_FAIL {0}' -f ${s}regErr))
                    ${s}log | ForEach-Object { Write-Output ${s}_ }
                    exit 31
                }
            }
            ${s}pkg = Get-AppxPackage | Where-Object { ${s}_.InstallLocation -ieq '$versionDirPath' } | Select-Object -First 1
            if (-not ${s}pkg) {
                ${s}pkg = Get-AppxPackage -Name 'Microsoft.Minecraft*' -ErrorAction SilentlyContinue | Where-Object { ${s}_.InstallLocation -ieq '$versionDirPath' } | Select-Object -First 1
            }
            if (-not ${s}pkg) {
                ${s}log.Add('VERIFY_FAIL no Minecraft package found at $versionDirPath')
                ${s}log | ForEach-Object { Write-Output ${s}_ }
                exit 32
            }
            ${s}log.Add(('INSTALLED {0} @ {1}' -f ${s}pkg.PackageFullName, ${s}pkg.InstallLocation))
            ${s}log.Add(('FAMILY {0}' -f ${s}pkg.PackageFamilyName))
            ${s}log | ForEach-Object { Write-Output ${s}_ }
        """.trimIndent()

        val scriptFile = File.createTempFile("md3l-bedrock-register-", ".ps1")
        // PowerShell 5.1 对无 BOM 的 UTF-8 文件会按系统 ANSI 解码（中文 Windows = GBK），
        // 导致中文注释乱码破坏语法。必须加 BOM。
        scriptFile.writeText("\uFEFF$script", Charsets.UTF_8)
        try {
            onProgress?.invoke(60, "正在注册应用包…")
            val proc = ProcessBuilder("powershell", "-NoProfile", "-ExecutionPolicy", "Bypass", "-File", scriptFile.absolutePath)
                .redirectErrorStream(true).start()
            val output = proc.inputStream.bufferedReader().readText()
            proc.waitFor()
            onProgress?.invoke(80, "注册完成，正在验证…")
            println("[Bedrock] -Register 注册日志:\n$output")
            if (proc.exitValue() != 0) {
                // 检测是否因系统未开启开发人员模式/侧载导致
                if (output.contains("0x80073CFF") || output.contains("开发者许可证") || output.contains("旁加载")) {
                    throw RuntimeException(
                        "基岩版注册失败：系统未开启开发人员模式（侧载）。\n\n" +
                        "请按以下步骤操作：\n" +
                        "1. 按 Win+I 打开 Windows 设置\n" +
                        "2. 进入「更新和安全」→「开发者选项」\n" +
                        "3. 开启「开发人员模式」\n" +
                        "4. 等待系统安装开发人员模式包\n" +
                        "5. 重启启动器后重试\n\n" +
                        "如果问题依旧，尝试同时开启：\n" +
                        "  - 「设备门户」(Device Portal)\n" +
                        "  - 「Device Discovery」\n\n" +
                        "详细错误原文：\n$output"
                    )
                }
                throw RuntimeException("基岩版 -Register 注册失败 (exit ${proc.exitValue()}):\n$output")
            }
            val packageFullName = output.lineSequence().firstOrNull { it.startsWith("INSTALLED ") }
                ?.substringAfter("INSTALLED ")?.substringBefore(" @ ")?.trim()?.takeIf { it.isNotBlank() }
                ?: throw RuntimeException("基岩版注册成功但未解析到 PackageFullName:\n$output")
            val family = output.lineSequence().firstOrNull { it.startsWith("FAMILY ") }
                ?.substringAfter("FAMILY ")?.trim()?.takeIf { it.isNotBlank() }
                ?: throw RuntimeException("基岩版注册成功但未解析到 PackageFamilyName:\n$output")
            // AUMID = PackageFamilyName!AppId，AppId 直接从 manifest XML 解析，无需再跑 PowerShell
            val appId = parseAppIdFromManifest(manifestFile)
                ?: throw RuntimeException("基岩版注册成功但无法从 manifest 解析 Application Id:\n$output")
            val aumid = "$family!$appId"
            appendInstallMarkerSlot(versionDir, packageFile, aumid, packageFullName)
            invalidateInstalledPackageFamilyCache()
            return RegisteredSlot(aumid, packageFullName, output)
        } finally {
            scriptFile.delete()
            val backup = File(manifestFile.parentFile, "AppxManifest.xml.md3l_bak")
            if (backup.exists()) {
                try { backup.copyTo(manifestFile, overwrite = true) } catch (_: Exception) {}
                backup.delete()
            }
        }
    }

    private fun parseAppIdFromManifest(manifestFile: File): String? {
        return try {
            val content = manifestFile.readText(Charsets.UTF_8)
            Regex("""<Application\s[^>]*\bId="([^"]+)"""").find(content)?.groupValues?.get(1)
        } catch (_: Exception) { null }
    }

    private fun sanitizeManifestForRegister(manifestFile: File): File {
        val content = manifestFile.readText(Charsets.UTF_8)
        // -Register -DevelopmentMode 不兼容这两个 Extension，会报 0x80080204
        val badCategories = listOf(
            "windows.customInstall",
            "windows.loopbackAccessRules",
        )
        var cleaned = content
        for (cat in badCategories) {
            cleaned = cleaned.replace(
                Regex("""<[\w:]+Extension\s[^>]*Category="${Regex.escape(cat)}"[^>]*>.*?</[\w:]+Extension>""",
                    setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)), "")
            cleaned = cleaned.replace(
                Regex("""<[\w:]+Extension\s[^>]*Category="${Regex.escape(cat)}"[^/]*/>""",
                    setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)), "")
        }
        if (cleaned == content) return manifestFile
        val backup = File(manifestFile.parentFile, "AppxManifest.xml.md3l_bak")
        manifestFile.copyTo(backup, overwrite = true)
        manifestFile.writeText(cleaned, Charsets.UTF_8)
        println("[Bedrock] sanitized manifest in-place: removed incompatible extensions")
        return manifestFile  // 路径不变，但内容已清理
    }

    private fun ensureVCLibsInstalled() {
        val now = System.currentTimeMillis()
        if (now - runtimeCheckPassedAt < 24 * 60 * 60 * 1000L) {
            println("[Bedrock] 运行库检查使用缓存")
            return
        }
        val components = listOf(
            Triple(
                "Microsoft.VCLibs.140.00 (UWP 框架)",
                "Microsoft.VCLibs.140.00",
                "https://aka.ms/Microsoft.VCLibs.x64.14.00.Desktop.appx" to "下载 .appx 文件后双击安装"
            ),
            Triple(
                "Microsoft.VCLibs.140.00.UWPDesktop",
                "Microsoft.VCLibs.140.00.UWPDesktop",
                "https://aka.ms/Microsoft.VCLibs.x64.14.00.Desktop.appx" to "下载 .appx 文件后双击安装 (同上)"
            ),
            Triple(
                "Microsoft.Services.Store.Engagement",
                "Microsoft.Services.Store.Engagement",
                "https://store.rg-adguard.net/" to "选择 PackageFamilyName，输入 Microsoft.Services.Store.Engagement_8wekyb3d8bbwe，下载 x64 .appx 后放入 bedrock_versions/cache 或双击安装"
            ),
            Triple(
                "Microsoft.NET.Native.Runtime (UWP)",
                "Microsoft.NET.Native.Runtime",
                "https://www.microsoft.com/store/productId/9NBLGGH4R315" to "从 Microsoft Store 页面点击获取/安装"
            ),
            Triple(
                "Microsoft.NET.Native.Framework (UWP)",
                "Microsoft.NET.Native.Framework",
                "https://www.microsoft.com/store/productId/9NBLGGH4R315" to "从 Microsoft Store 页面点击获取/安装"
            ),
        )

        val targetNames = components.map { it.second }
        val nameFilter = targetNames.joinToString(",") { "'$it'" }
        val installedPackages: Set<String> = try {
            val script = "Get-AppxPackage -Name @($nameFilter) | ForEach-Object { Write-Output \$_.Name }"
            val proc = ProcessBuilder("powershell", "-NoProfile", "-Command", script)
                .redirectErrorStream(true).start()
            val output = proc.inputStream.bufferedReader().readText()
            proc.waitFor(10, java.util.concurrent.TimeUnit.SECONDS)
            output.lines().map { it.trim() }.filter { it.isNotBlank() }.toSet()
        } catch (e: Exception) {
            println("[Bedrock] 获取已安装包列表失败: ${e.message}")
            return // 检查失败不阻止启动
        }

        println("[Bedrock] 已安装 ${installedPackages.size} 个 Appx 包")
        val hasDesktopVCRedist = try {
            val dll = File(System.getenv("SystemRoot") ?: "C:\\Windows", "System32/vcruntime140.dll")
            dll.exists()
        } catch (_: Exception) { true }

        data class MissingItem(val name: String, val url: String, val tip: String)
        val missing = mutableListOf<MissingItem>()

        if (!hasDesktopVCRedist) {
            missing.add(MissingItem(
                "Visual C++ 2015-2022 Redistributable (x64)",
                "https://aka.ms/vs/17/release/vc_redist.x64.exe",
                "下载并运行 vc_redist.x64.exe 安装"
            ))
        } else {
            println("[Bedrock] ✓ vcruntime140.dll 存在")
        }

        val dedupUrls = mutableSetOf<String>()
        for ((displayName, pkgPrefix, urlAndTip) in components) {
            val found = installedPackages.any { it.startsWith(pkgPrefix, ignoreCase = true) }
            if (found) {
                println("[Bedrock] ✓ $displayName 已安装")
            } else {
                println("[Bedrock] ✗ $displayName 缺失")
                if (urlAndTip.first !in dedupUrls) {
                    dedupUrls.add(urlAndTip.first)
                    missing.add(MissingItem(displayName, urlAndTip.first, urlAndTip.second))
                }
            }
        }

        if (missing.isEmpty()) {
            println("[Bedrock] 所有运行库检查通过")
            runtimeCheckPassedAt = System.currentTimeMillis()
            return
        }

        println("[Bedrock] 缺失 ${missing.size} 个组件，打开浏览器下载")
        missing.forEach { item ->
            try {
                ProcessBuilder("rundll32", "url.dll,FileProtocolHandler", item.url)
                    .redirectErrorStream(true).start()
                Thread.sleep(800)
            } catch (e: Exception) {
                println("[Bedrock] 打开失败: ${item.url} - ${e.message}")
            }
        }

        val detail = missing.mapIndexed { i, item ->
            "${i + 1}. ${item.name}\n   → ${item.tip}"
        }.joinToString("\n\n")

        throw RuntimeException(
            "基岩版缺少 ${missing.size} 个运行库组件，已打开浏览器引导安装：\n\n" +
            detail + "\n\n" +
            "全部安装完成后，请重新点击启动游戏。"
        )
    }

    private fun hasCachedDependencyPackage(packageNamePrefix: String): Boolean {
        return try {
            val settings = runBlocking { AppSettings.load() }
            val cacheDir = File(settings.minecraftDir, "bedrock_versions/cache")
            cacheDir.listFiles()?.any { file ->
                file.isFile &&
                    file.extension.equals("appx", ignoreCase = true) &&
                    file.name.startsWith(packageNamePrefix, ignoreCase = true)
            } == true
        } catch (_: Exception) {
            false
        }
    }

    private fun detectInstalledMinecraft(): String? {
        return try {
            val script = """
                ${'$'}pkg = Get-AppxPackage | Where-Object { ${'$'}_.Name -like '*Minecraft*' -and ${'$'}_.Name -notlike '*Education*' -and ${'$'}_.Name -notlike '*Creator*' } | Select-Object -First 1
                if (${'$'}pkg) {
                    ${'$'}appId = (Get-AppxPackageManifest ${'$'}pkg).Package.Applications.Application.Id
                    Write-Output "${'$'}(${'$'}pkg.PackageFamilyName)!${'$'}appId"
                }
            """.trimIndent()
            val proc = ProcessBuilder(
                "powershell", "-NoProfile", "-Command", script
            ).redirectErrorStream(true).start()
            val output = proc.inputStream.bufferedReader().readText().trim()
            proc.waitFor()
            if (output.isNotBlank() && output.contains("!") && !output.contains("error", ignoreCase = true)) {
                println("[Bedrock] 检测到已安装包: $output")
                output
            } else null
        } catch (_: Exception) {
            null
        }
    }

    private fun detectMinecraftFromInstallLocation(installDir: File): String? {
        return try {
            val loc = installDir.absolutePath.replace("'", "''")
            val script = """
                ${'$'}pkg = Get-AppxPackage | Where-Object { ${'$'}_.InstallLocation -ieq '$loc' } | Select-Object -First 1
                if (${'$'}pkg) {
                    ${'$'}appId = (Get-AppxPackageManifest ${'$'}pkg).Package.Applications.Application.Id
                    Write-Output "${'$'}(${'$'}pkg.PackageFamilyName)!${'$'}appId"
                }
            """.trimIndent()
            val proc = ProcessBuilder("powershell", "-NoProfile", "-Command", script)
                .redirectErrorStream(true).start()
            val output = proc.inputStream.bufferedReader().readText().trim()
            proc.waitFor()
            if (output.isNotBlank() && output.contains("!") && !output.contains("error", ignoreCase = true)) {
                println("[Bedrock] 本地包 AUMID: $output")
                output
            } else null
        } catch (_: Exception) {
            null
        }
    }

    // vtable: [0]QueryInterface [1]AddRef [2]Release [3]ActivateApplication [4]ActivateForFile [5]ActivateForProtocol
    private fun activateUwpApplication(aumid: String, arguments: String = ""): Int {
        Ole32.INSTANCE.CoInitializeEx(Pointer.NULL, Ole32.COINIT_APARTMENTTHREADED)
        try {
            val pUnknown = PointerByReference()
            var hr: HRESULT = Ole32.INSTANCE.CoCreateInstance(
                CLSID_AAM,
                null,
                WTypes.CLSCTX_LOCAL_SERVER,
                IID_IAAM,
                pUnknown,
            )
            COMUtils.checkRC(hr)

            val pAAM = pUnknown.value
                ?: throw RuntimeException("CoCreateInstance 返回 null 指针")

            val vtablePtr = pAAM.getPointer(0)
            val activateAppAddr = vtablePtr.getPointer(3L * Native.POINTER_SIZE.toLong())

            val activateApp = com.sun.jna.Function.getFunction(activateAppAddr)

            val pidRef = IntByReference()
            val aumidWStr = WString(aumid)

            hr = HRESULT(
                activateApp.invokeInt(
                    arrayOf(
                        pAAM,           // this 指针
                        aumidWStr,      // appUserModelId
                        WString(arguments), // arguments
                        0,              // ACTIVATEOPTIONS = AO_NONE
                        pidRef.pointer, // out processId
                    )
                )
            )
            COMUtils.checkRC(hr)

            val resultPid = pidRef.value
            if (resultPid <= 0) {
                throw RuntimeException("ActivateApplication 返回无效 PID: $resultPid")
            }

            val releaseAddr = vtablePtr.getPointer(2L * Native.POINTER_SIZE.toLong())
            val release = com.sun.jna.Function.getFunction(releaseAddr)
            release.invokeInt(arrayOf(pAAM))

            return resultPid
        } finally {
            Ole32.INSTANCE.CoUninitialize()
        }
    }

    fun extractAppxBundle(
        bundlePath: String,
        targetDir: File,
        targetArch: String = "x64",
        onProgress: ((current: Int, total: Int, fileName: String) -> Unit)? = null,
    ) {
        targetDir.mkdirs()
        val bundleFile = File(bundlePath)
        val ext = bundleFile.extension.lowercase()

        when (ext) {
            "appx", "msix" -> {
                extractZipToDir(bundleFile, targetDir, onProgress)
            }
            "msixvc" -> {
                // .msixvc = XVD (Xbox Virtual Disk) 容器，必须用专用解码器
                println("[Bedrock] 检测到 MSIXVC 格式，尝试纯 Kotlin XVD 解码器...")
                val xvdProgress = if (onProgress != null) GdkXvdExtractor.ExtractProgress { cur, total, name ->
                    onProgress(cur, total, name)
                } else null
                val ok = GdkXvdExtractor.extract(bundleFile, targetDir, GDK_CIK_GUID, GDK_CIK_KEY, xvdProgress)
                if (!ok) {
                    throw RuntimeException("XVD 解码器解压 .msixvc 失败")
                }
            }
            "msixbundle", "appxbundle" -> {
                ZipFile(bundleFile).use { bundle ->
                    val allEntries = bundle.entries().asSequence().toList()
                    println("[Bedrock] bundle 内容: ${allEntries.map { it.name }}")
                    val targetEntry = allEntries.find { entry ->
                        isTargetArchPayload(entry.name, targetArch)
                    } ?: throw RuntimeException(
                        "未在 bundle 中找到 $targetArch 架构的 .appx 包体，所有条目: ${allEntries.map { it.name }}"
                    )

                    val tempAppx = File.createTempFile("mc_bedrock_", ".appx")
                    try {
                        bundle.getInputStream(targetEntry).use { input ->
                            BufferedInputStream(input).use { bufferedInput ->
                                BufferedOutputStream(tempAppx.outputStream()).use { output ->
                                    copyStream(bufferedInput, output)
                                }
                            }
                        }
                        extractZipToDir(tempAppx, targetDir, onProgress)
                    } finally {
                        tempAppx.delete()
                    }
                }
            }
            else -> throw IllegalArgumentException("不支持的包格式: $ext")
        }
        File(targetDir, "AppxSignature.p7x").takeIf { it.exists() }?.delete()
    }

    private fun extractZipToDir(zipFile: File, targetDir: File, onProgress: ((current: Int, total: Int, fileName: String) -> Unit)? = null) {
        ZipFile(zipFile).use { zip ->
            val entries = zip.entries().asSequence()
                .filter { !it.isDirectory }
                .toList()
            val total = entries.size
            entries.forEachIndexed { idx, entry ->
                if (entry.isDirectory) return@forEachIndexed
                val outFile = File(targetDir, entry.name)
                if (!outFile.canonicalPath.startsWith(targetDir.canonicalPath)) {
                    return@forEachIndexed
                }
                onProgress?.invoke(idx + 1, total, entry.name)
                outFile.parentFile?.mkdirs()
                zip.getInputStream(entry).use { input ->
                    BufferedInputStream(input).use { bufferedInput ->
                        BufferedOutputStream(outFile.outputStream()).use { output ->
                            copyStream(bufferedInput, output)
                        }
                    }
                }
            }
        }
    }

    private fun copyStream(input: InputStream, output: BufferedOutputStream) {
        val buffer = ByteArray(1024 * 1024)
        while (true) {
            val read = input.read(buffer)
            if (read <= 0) break
            output.write(buffer, 0, read)
        }
        output.flush()
    }

    private fun isTargetArchPayload(entryName: String, targetArch: String): Boolean {
        val name = entryName.substringAfterLast('/').substringAfterLast('\\').lowercase()
        val arch = targetArch.lowercase()
        if (!name.endsWith(".appx") && !name.endsWith(".msix")) return false
        if (name.endsWith(".msixbundle") || name.endsWith(".appxbundle")) return false
        return name.endsWith("_$arch.appx") ||
            name.endsWith("_$arch.msix") ||
            "_${arch}_" in name ||
            "_${arch}__" in name ||
            name.contains(arch)
    }

    fun configureVcLibsEnvironment(processBuilder: ProcessBuilder) {
        val programFiles = System.getenv("ProgramFiles") ?: "C:\\Program Files"
        val windowsApps = File("$programFiles\\WindowsApps")

        val dependencyDirs = if (windowsApps.exists()) {
            windowsApps.listFiles()?.filter { dir ->
                if (!dir.isDirectory || !dir.name.contains("x64", ignoreCase = true)) return@filter false
                val name = dir.name.lowercase()
                name.startsWith("microsoft.vclibs") ||
                    name.startsWith("microsoft.net.native.runtime") ||
                    name.startsWith("microsoft.net.native.framework") ||
                    name.startsWith("microsoft.services.store.engagement") ||
                    name.startsWith("microsoft.xbox")
            }?.sortedByDescending { it.name } ?: emptyList()
        } else {
            emptyList()
        }

        val existingPath = processBuilder.environment()["PATH"] ?: ""
        val dependencyPaths = dependencyDirs.joinToString(File.pathSeparator) { it.absolutePath }
        val systemRoot = System.getenv("SystemRoot") ?: "C:\\Windows"
        val systemPaths = listOf(
            File(systemRoot, "System32").absolutePath,
            File(systemRoot, "SysWOW64").absolutePath,
        ).joinToString(File.pathSeparator)
        processBuilder.environment()["PATH"] = listOf(
            processBuilder.directory()?.absolutePath.orEmpty(),
            dependencyPaths,
            systemPaths,
            existingPath,
        ).filter { it.isNotBlank() }.joinToString(File.pathSeparator)
        processBuilder.environment()["MD3L_BEDROCK_EXE_ISOLATED"] = "1"
        processBuilder.environment()["__COMPAT_LAYER"] = "RunAsInvoker"
    }

    fun executeDetachedBedrock(exePath: String): Process {
        val exeFile = File(exePath)
        if (!exeFile.exists()) {
            throw RuntimeException("Minecraft.Windows.exe 不存在: $exePath")
        }

        val pb = ProcessBuilder(exeFile.absolutePath)
            .directory(exeFile.parentFile)
            .redirectErrorStream(true)

        configureVcLibsEnvironment(pb)
        println("[Bedrock] EXE 隔离启动: ${exeFile.absolutePath}")
        return pb.start()
    }

    fun injectAddon(addonPath: String, bedrockDataDir: File) {
        val addonFile = File(addonPath)
        val ext = addonFile.extension.lowercase()

        when (ext) {
            "mcpack" -> injectSinglePack(addonFile, bedrockDataDir)
            "mcaddon", "zip" -> {
                val tempDir = File(System.getProperty("java.io.tmpdir"), "md3l_addon_${System.nanoTime()}")
                tempDir.mkdirs()
                try {
                    extractZipToDir(addonFile, tempDir)
                    val mcpacks = tempDir.walkTopDown().filter {
                        it.isFile && it.extension.lowercase() == "mcpack"
                    }.toList()

                    val rootManifest = File(tempDir, "manifest.json")
                    when {
                        mcpacks.isNotEmpty() -> {
                            mcpacks.forEach { pack -> injectSinglePack(pack, bedrockDataDir) }
                        }
                        rootManifest.exists() -> {
                            val packType = detectPackType(rootManifest)
                            val uuid = readManifestUuid(rootManifest)
                            val packName = uuid?.replace("-", "") ?: addonFile.nameWithoutExtension
                            val targetBase = resolvePackTargetDir(packType, bedrockDataDir)
                            val destDir = File(targetBase, packName)
                            destDir.mkdirs()
                            tempDir.copyRecursively(destDir, overwrite = true)
                        }
                        else -> {
                            tempDir.listFiles()?.filter { it.isDirectory }?.forEach { subDir ->
                                val manifest = File(subDir, "manifest.json")
                                if (manifest.exists()) {
                                    val packType = detectPackType(manifest)
                                    val uuid = readManifestUuid(manifest)
                                    val packName = uuid?.replace("-", "") ?: subDir.name
                                    val targetBase = resolvePackTargetDir(packType, bedrockDataDir)
                                    val destDir = File(targetBase, packName)
                                    subDir.copyRecursively(destDir, overwrite = true)
                                }
                            }
                        }
                    }
                } finally {
                    tempDir.deleteRecursively()
                }
            }
            else -> throw IllegalArgumentException("不支持的 Addon 格式: $ext (仅支持 .mcpack / .mcaddon)")
        }
    }

    private fun injectSinglePack(packFile: File, bedrockDataDir: File) {
        val tempDir = File(System.getProperty("java.io.tmpdir"), "md3l_pack_${System.nanoTime()}")
        tempDir.mkdirs()
        try {
            extractZipToDir(packFile, tempDir)
            val manifest = tempDir.walkTopDown().find { it.name == "manifest.json" }
                ?: throw RuntimeException("Pack 中未找到 manifest.json: ${packFile.name}")

            val packType = detectPackType(manifest)
            val packRootDir = manifest.parentFile!!

            // 优先用 manifest header.uuid 作目录名（LeviLauncher 同款），避免临时目录名污染
            val uuid = readManifestUuid(manifest)
            val packName = uuid?.replace("-", "")
                ?: packFile.nameWithoutExtension

            val targetBase = resolvePackTargetDir(packType, bedrockDataDir)
            val destDir = File(targetBase, packName)
            destDir.mkdirs()
            packRootDir.copyRecursively(destDir, overwrite = true)
            println("[AddonInject] ${packFile.name} -> ${destDir.absolutePath}")
        } finally {
            tempDir.deleteRecursively()
        }
    }

    private fun detectPackType(manifestFile: File): PackType {
        return try {
            val root = Json.parseToJsonElement(manifestFile.readText(Charsets.UTF_8)).jsonObject
            val modules = root["modules"]?.jsonArray
            val firstModuleType = modules?.firstOrNull()?.jsonObject
                ?.get("type")?.jsonPrimitive?.contentOrNull?.lowercase()

            when (firstModuleType) {
                "resources" -> PackType.ResourcePack
                else -> PackType.BehaviorPack
            }
        } catch (e: Exception) {
            PackType.BehaviorPack
        }
    }

    private fun readManifestUuid(manifestFile: File): String? {
        return try {
            val root = Json.parseToJsonElement(manifestFile.readText(Charsets.UTF_8)).jsonObject
            root["header"]?.jsonObject?.get("uuid")?.jsonPrimitive?.contentOrNull
        } catch (_: Exception) { null }
    }

    private fun resolvePackTargetDir(type: PackType, bedrockDataDir: File): File {
        val dirName = when (type) {
            PackType.BehaviorPack -> "behavior_packs"
            PackType.ResourcePack -> "resource_packs"
        }
        val dir = File(bedrockDataDir, dirName)
        dir.mkdirs()
        return dir
    }

    enum class PackType { BehaviorPack, ResourcePack }
}

object BedrockVersionCatalog {

    private const val STORE_CATALOG_URL = "https://store.rg-adguard.net/api/GetFiles"
    private const val MINECRAFT_PRODUCT_ID = "9NBLGGH2JHXJ"

    data class BedrockVersionEntry(
        val version: String,
        val downloadUrl: String,
        val fileName: String,
        val fileSize: Long,
        val arch: String,
    )

    suspend fun fetchAvailableVersions(): List<BedrockVersionEntry> {
        return try {
            val client = io.ktor.client.HttpClient(io.ktor.client.engine.cio.CIO) {
                engine { requestTimeout = 30_000 }
            }
            val resp = client.post(STORE_CATALOG_URL) {
                contentType(io.ktor.http.ContentType.Application.FormUrlEncoded)
                setBody("type=ProductId&url=$MINECRAFT_PRODUCT_ID&ring=Retail&lang=en-US")
            }
            val html = resp.bodyAsText()
            parseStoreResponse(html)
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun parseStoreResponse(html: String): List<BedrockVersionEntry> {
        val entries = mutableListOf<BedrockVersionEntry>()
        val regex = Regex("""href="(https?://[^"]+\.(appx|msixbundle|appxbundle))"[^>]*>([^<]+)<""")
        regex.findAll(html).forEach { match ->
            val url = match.groupValues[1]
            val ext = match.groupValues[2]
            val fileName = match.groupValues[3].trim()

            if (fileName.contains("MinecraftUWP", ignoreCase = true) ||
                fileName.contains("Minecraft", ignoreCase = true)
            ) {
                val arch = when {
                    fileName.contains("x64", ignoreCase = true) -> "x64"
                    fileName.contains("x86", ignoreCase = true) -> "x86"
                    fileName.contains("arm", ignoreCase = true) -> "arm64"
                    else -> "x64"
                }

                val version = extractVersionFromFileName(fileName)

                entries.add(
                    BedrockVersionEntry(
                        version = version,
                        downloadUrl = url,
                        fileName = fileName,
                        fileSize = -1,
                        arch = arch,
                    )
                )
            }
        }
        return entries
    }

    private fun extractVersionFromFileName(fileName: String): String {
        val versionRegex = Regex("""(\d+\.\d+\.\d+(?:\.\d+)?)""")
        return versionRegex.find(fileName)?.value ?: "unknown"
    }

    suspend fun downloadAndInstall(
        entry: BedrockVersionEntry,
        minecraftDir: String,
        maxThreads: Int = 64,
    ): File {
        val cacheDir = File(minecraftDir, "bedrock_versions/cache")
        cacheDir.mkdirs()
        val destFile = File(cacheDir, entry.fileName)

        if (!destFile.exists()) {
            val task = DownloadTask(
                url = entry.downloadUrl,
                dest = destFile,
                size = entry.fileSize,
            )
            DownloadManager.downloadAll(listOf(task), maxConcurrency = maxThreads)
        }

        val versionDir = File(minecraftDir, "bedrock_versions/${entry.version}")
        val engine = BedrockLaunchEngine()
        engine.extractAppxBundle(destFile.absolutePath, versionDir, entry.arch)

        return versionDir
    }
}
