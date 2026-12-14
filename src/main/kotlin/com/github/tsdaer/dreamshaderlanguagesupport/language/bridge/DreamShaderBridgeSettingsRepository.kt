package com.github.tsdaer.dreamshaderlanguagesupport.language.bridge

import com.github.tsdaer.dreamshaderlanguagesupport.language.core.DreamShaderJson
import com.intellij.openapi.components.Service
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import java.nio.charset.StandardCharsets
import java.util.Locale

/**
 * 单条枚举映射项，对应 Bridge `settings.json` 中 `mappings.<Key>[]` 的一个元素。
 */
internal data class DreamShaderSettingMapping(
    val alias: String,
    val value: Int?,
    val name: String?,
    val displayName: String?
)

/** `mappings.<Key>[]` 元素的反序列化 DTO。 */
@Serializable
private data class SettingMappingDto(
    val alias: String? = null,
    val value: Int? = null,
    val name: String? = null,
    val displayName: String? = null
)

/**
 * Bridge 设置仓库（项目级服务）。
 *
 * 读取 shader.db 中的 settings 文档或旧版 settings.json，解析 `mappings` 下按设置键
 * （ShadingModel / BlendMode / MaterialDomain 等）分组的枚举映射。
 * 解析结果按小写键缓存，供补全与诊断作为「优先来源」使用，缺失时回退到硬编码默认值。
 */
@Service(Service.Level.PROJECT)
class DreamShaderBridgeSettingsRepository(private val project: Project) {
    private data class Snapshot(
        val root: String?,
        val path: String?,
        val revision: String?,
        val mappings: Map<String, List<DreamShaderSettingMapping>>
    )

    @Volatile
    private var snapshot: Snapshot? = null

    private fun current(): Map<String, List<DreamShaderSettingMapping>> {
        val cached = snapshot
        return if (cached != null && cached.root == DreamShaderLayout.root(project)) cached.mappings
        else refresh(null)
    }

    /** 按设置键（小写）返回 Bridge 提供的枚举映射，未加载或缺失时为空。 */
    internal fun mappingsForKey(key: String): List<DreamShaderSettingMapping> {
        return current()[key.lowercase(Locale.ROOT)].orEmpty()
    }

    /** 按设置键（小写）返回 Bridge 提供的合法别名集合，未提供时为空。 */
    internal fun allowedAliasesForKey(key: String): Set<String> {
        return mappingsForKey(key).map { it.alias }.filter { it.isNotBlank() }.toSet()
    }

    /** 在指定设置键下按别名（大小写不敏感）查找单条映射，未命中为 null。 */
    internal fun mappingForValue(key: String, alias: String): DreamShaderSettingMapping? {
        if (alias.isBlank()) return null
        return mappingsForKey(key).firstOrNull { it.alias.equals(alias, ignoreCase = true) }
    }

    /** 返回映射列表中包含给定别名（大小写不敏感）的所有设置键（小写）。 */
    internal fun keysContainingAlias(alias: String): List<String> {
        if (alias.isBlank()) return emptyList()
        return current().entries
            .filter { (_, list) -> list.any { it.alias.equals(alias, ignoreCase = true) } }
            .map { it.key }
    }

    @Synchronized
    internal fun invalidate() {
        snapshot = null
    }

    internal fun getLoadedFromPath(): String? = snapshot?.path

    @Synchronized
    internal fun refresh(activeFile: VirtualFile?): Map<String, List<DreamShaderSettingMapping>> {
        val layout = DreamShaderBridgePathResolver.layout(project, activeFile)
        if (layout == null) {
            snapshot = null
            return emptyMap()
        }
        val database = layout.database
        if (database != null) {
            val store = project.getService(DreamShaderBridgeStore::class.java)
            val stamp = store.revisions(database)?.manifests
            val cached = snapshot?.takeIf { it.path == database }
            if (stamp != null && cached?.revision == stamp) return cached.mappings
            val json = store.document(database, "settings")
            val mappings = json?.let(::parseSettingsJson).orEmpty()
            snapshot = if (stamp != null) Snapshot(layout.root, database, stamp, mappings) else null
            return mappings
        }
        val path = "${layout.directory}/settings.json"
        val vf = LocalFileSystem.getInstance().findFileByPath(path)?.takeIf { it.isValid && !it.isDirectory }
        val raw = runCatching { vf?.contentsToByteArray()?.toString(StandardCharsets.UTF_8) }.getOrNull()
        val mappings = raw?.let(::parseSettingsJson).orEmpty()
        snapshot = Snapshot(layout.root, path, null, mappings)
        return mappings
    }

    internal fun parseSettingsJson(rawJson: String): Map<String, List<DreamShaderSettingMapping>> {
        val root = DreamShaderJson.decodeOrNull<JsonObject>(rawJson) ?: return emptyMap()
        val mappingsObject = (root["mappings"] as? JsonObject) ?: return emptyMap()
        val result = linkedMapOf<String, List<DreamShaderSettingMapping>>()
        for ((key, arrayElement) in mappingsObject) {
            val dtos = runCatching {
                DreamShaderJson.lenient.decodeFromJsonElement<List<SettingMappingDto>>(arrayElement)
            }.getOrNull() ?: continue
            val entries = dtos.mapNotNull { dto ->
                val alias = dto.alias?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                DreamShaderSettingMapping(
                    alias = alias,
                    value = dto.value,
                    name = dto.name,
                    displayName = dto.displayName
                )
            }
            if (entries.isNotEmpty()) result[key.lowercase(Locale.ROOT)] = entries
        }
        return result
    }
}
