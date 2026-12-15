package launcher.core

import java.util.LinkedHashSet

/**
 * HMCL 风格下载源抽象接口：支持单链接注入、多候选源回退与版本清单地址提供。
 */
interface DownloadProvider {

    fun getVersionListURLs(): List<String> = listOf(
        "https://piston-meta.mojang.com/mc/game/version_manifest_v2.json",
    )

    fun getAssetObjectCandidates(assetObjectLocation: String): List<String> =
        injectURLWithCandidates("https://resources.download.minecraft.net/$assetObjectLocation")

    fun injectURL(baseURL: String): String

    fun injectURLWithCandidates(baseURL: String): List<String> {
        return listOf(injectURL(baseURL))
    }

    fun injectURLsWithCandidates(urls: List<String>): List<String> {
        val result = LinkedHashSet<String>()
        for (url in urls) {
            result.addAll(injectURLWithCandidates(url))
        }
        return result.toList()
    }

    fun getConcurrency(): Int
}

object MojangDownloadProvider : DownloadProvider {

    override fun getVersionListURLs(): List<String> = listOf(
        "https://piston-meta.mojang.com/mc/game/version_manifest_v2.json",
        "https://launchermeta.mojang.com/mc/game/version_manifest_v2.json",
    )

    override fun getAssetObjectCandidates(assetObjectLocation: String): List<String> = listOf(
        "https://resources.download.minecraft.net/$assetObjectLocation",
    )

    override fun injectURL(baseURL: String): String = baseURL

    override fun getConcurrency(): Int = 8
}

/**
 * 参照 HMCL AutoDownloadProvider：主源优先并保留备用源（如 BMCLAPI 失败自动回退 Mojang 官方或反之）。
 */
class AutoDownloadProvider(
    private val primary: DownloadProvider,
    private val fallback: DownloadProvider,
) : DownloadProvider {

    private val providers = listOf(primary, fallback)

    override fun getVersionListURLs(): List<String> {
        val out = LinkedHashSet<String>()
        providers.forEach { out.addAll(it.getVersionListURLs()) }
        return out.toList()
    }

    override fun injectURL(baseURL: String): String = primary.injectURL(baseURL)

    override fun getAssetObjectCandidates(assetObjectLocation: String): List<String> {
        val out = LinkedHashSet<String>()
        providers.forEach { out.addAll(it.getAssetObjectCandidates(assetObjectLocation)) }
        return out.toList()
    }

    override fun injectURLWithCandidates(baseURL: String): List<String> {
        val out = LinkedHashSet<String>()
        providers.forEach { out.addAll(it.injectURLWithCandidates(baseURL)) }
        return out.toList()
    }

    override fun injectURLsWithCandidates(urls: List<String>): List<String> {
        val out = LinkedHashSet<String>()
        providers.forEach { out.addAll(it.injectURLsWithCandidates(urls)) }
        return out.toList()
    }

    override fun getConcurrency(): Int = primary.getConcurrency()
}
