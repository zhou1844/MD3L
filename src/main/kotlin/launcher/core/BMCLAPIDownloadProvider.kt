package launcher.core

import java.util.LinkedHashSet

/**
 * 参照 HMCL 3.15.3 BMCLAPIDownloadProvider 规则。
 * 与 AutoDownloadProvider 组合时，主源请求失败（404 / 超时 / 连接重置）会自动回退官方源。
 */
object BMCLAPIDownloadProvider : DownloadProvider {

    private const val DEFAULT_API_ROOT = "https://bmclapi2.bangbang93.com"

    @Volatile
    var apiRoot: String = DEFAULT_API_ROOT

    private val baseReplacement: List<Pair<String, String>> = listOf(
        "https://bmclapi2.bangbang93.com" to DEFAULT_API_ROOT,
        "https://launchermeta.mojang.com" to DEFAULT_API_ROOT,
        "https://piston-meta.mojang.com" to DEFAULT_API_ROOT,
        "https://piston-data.mojang.com" to DEFAULT_API_ROOT,
        "https://launcher.mojang.com" to DEFAULT_API_ROOT,
        "https://libraries.minecraft.net" to "$DEFAULT_API_ROOT/libraries",
        "http://files.minecraftforge.net/maven" to "$DEFAULT_API_ROOT/maven",
        "https://files.minecraftforge.net/maven" to "$DEFAULT_API_ROOT/maven",
        "https://maven.minecraftforge.net" to "$DEFAULT_API_ROOT/maven",
        "https://maven.neoforged.net/releases/" to "$DEFAULT_API_ROOT/maven/",
        "http://dl.liteloader.com/versions/versions.json" to "$DEFAULT_API_ROOT/maven/com/mumfrey/liteloader/versions.json",
        "http://dl.liteloader.com/versions" to "$DEFAULT_API_ROOT/maven",
        "https://meta.fabricmc.net" to "$DEFAULT_API_ROOT/fabric-meta",
        "https://maven.fabricmc.net" to "$DEFAULT_API_ROOT/maven",
        "https://meta.quiltmc.org" to "$DEFAULT_API_ROOT/quilt-meta",
        "https://maven.quiltmc.org/repository/release" to "$DEFAULT_API_ROOT/maven",
        "https://authlib-injector.yushi.moe" to "$DEFAULT_API_ROOT/mirrors/authlib-injector",
        "https://repo1.maven.org/maven2" to "https://mirrors.cloud.tencent.com/nexus/repository/maven-public",
        "https://repo.maven.apache.org/maven2" to "https://mirrors.cloud.tencent.com/nexus/repository/maven-public",
        "https://hmcl.glavo.site/metadata/cleanroom" to "https://alist.8mi.tech/d/mirror/HMCL-Metadata/Auto/cleanroom",
        "https://hmcl.glavo.site/metadata/fmllibs" to "https://alist.8mi.tech/d/mirror/HMCL-Metadata/Auto/fmllibs",
        "https://zkitefly.github.io/unlisted-versions-of-minecraft" to "https://alist.8mi.tech/d/mirror/unlisted-versions-of-minecraft/Auto",
        "https://resources.download.minecraft.net" to "$DEFAULT_API_ROOT/assets",
    )

    private val fallbackReplacement: List<Pair<String, String>> = listOf(
        "https://api.modrinth.com" to "https://mod.mcimirror.top/modrinth",
        "https://cdn.modrinth.com" to "https://mod.mcimirror.top",
        "https://api.curseforge.com" to "https://mod.mcimirror.top/curseforge",
        "https://edge.forgecdn.net" to "https://mod.mcimirror.top",
        "https://mediafilez.forgecdn.net" to "https://mod.mcimirror.top",
        "https://media.forgecdn.net" to "https://mod.mcimirror.top",
    )

    private fun currentReplacements(): List<Pair<String, String>> {
        val root = apiRoot.trimEnd('/').ifBlank { DEFAULT_API_ROOT }
        return if (root == DEFAULT_API_ROOT) baseReplacement
        else baseReplacement.map { (k, v) -> k to v.replace(DEFAULT_API_ROOT, root) }
    }

    private fun injectURL(replacement: List<Pair<String, String>>, baseURL: String): String {
        for ((key, value) in replacement) {
            if (baseURL.startsWith(key)) {
                return value + baseURL.substring(key.length)
            }
        }
        return baseURL
    }

    override fun getVersionListURLs(): List<String> {
        val root = apiRoot.trimEnd('/').ifBlank { DEFAULT_API_ROOT }
        return listOf("$root/mc/game/version_manifest_v2.json")
    }

    override fun getAssetObjectCandidates(assetObjectLocation: String): List<String> {
        val root = apiRoot.trimEnd('/').ifBlank { DEFAULT_API_ROOT }
        return listOf("$root/assets/$assetObjectLocation")
    }

    override fun injectURL(baseURL: String): String {
        return injectURL(currentReplacements(), baseURL)
    }

    override fun injectURLWithCandidates(baseURL: String): List<String> {
        val injected = injectURL(currentReplacements(), baseURL)
        val candidates = LinkedHashSet<String>()
        candidates.add(injected)

        val fallbackInjected = injectURL(fallbackReplacement, baseURL)
        if (fallbackInjected != baseURL) {
            candidates.add(fallbackInjected)
        }
        if (injected == baseURL) {
            candidates.add(baseURL)
        }
        return candidates.toList()
    }

    override fun getConcurrency(): Int {
        return maxOf(Runtime.getRuntime().availableProcessors() * 2, 6).coerceAtMost(16)
    }
}
