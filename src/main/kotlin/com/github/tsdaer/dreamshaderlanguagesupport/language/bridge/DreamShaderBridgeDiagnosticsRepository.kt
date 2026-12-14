package com.github.tsdaer.dreamshaderlanguagesupport.language.bridge

import com.github.tsdaer.dreamshaderlanguagesupport.language.core.DreamShaderJson
import com.intellij.openapi.components.Service
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import java.io.File
import java.nio.charset.StandardCharsets

/** 单条诊断的反序列化 DTO，字段别名在 [DreamShaderBridgeDiagnosticsRepository.toDiagnostic] 归一化。 */
@Serializable
private data class BridgeDiagnosticDto(
    val sourcePath: String? = null,
    val file: String? = null,
    val path: String? = null,
    val line: Int? = null,
    val lineNumber: Int? = null,
    val column: Int? = null,
    val col: Int? = null,
    val severity: String? = null,
    val level: String? = null,
    val message: String? = null,
    val text: String? = null,
    val msg: String? = null,
    val code: String? = null,
    val stage: String? = null,
    val detail: String? = null,
    val assetPath: String? = null,
    val source: String? = null,
    val shaderPlatform: String? = null,
    val qualityLevel: String? = null
)

/** `{ "files": [ { "path": ..., "diagnostics": [...] } ] }` 中的单个 file 分组。 */
@Serializable
private data class BridgeDiagnosticFileGroupDto(
    val path: String? = null,
    val file: String? = null,
    val sourcePath: String? = null,
    val diagnostics: List<BridgeDiagnosticDto> = emptyList()
)

/** File and line lookups never open the database or scan the project-wide diagnostic list. */
@Service(Service.Level.PROJECT)
class DreamShaderBridgeDiagnosticsRepository(private val project: Project) {
    @Volatile
    private var snapshot = DreamShaderBridgeDiagnosticsSnapshot(emptyList(), null)
    private var lastStamp: String? = null

    @Synchronized
    internal fun refresh(activeFile: VirtualFile?, force: Boolean = true): DreamShaderBridgeDiagnosticsSnapshot {
        val layout = DreamShaderBridgePathResolver.layout(project, activeFile)
            ?: return publish(null, null, emptyList())
        val database = layout.database
        if (database != null) {
            val revisions = project.getService(DreamShaderBridgeStore::class.java).revisions(database, force)
            val stamp = revisions?.diagnostics
            if (stamp != null && snapshot.loadedFromPath == database && stamp == lastStamp) return snapshot
            val rows = DreamShaderBridgeDatabaseReader.queryDiagnostics(database)
            if (rows == null && snapshot.loadedFromPath == database) return snapshot
            return publish(database, if (rows == null) null else stamp, rows.orEmpty(), layout.root)
        }

        val db = File(layout.directory, "bridge.db")
        val json = File(layout.directory, "diagnostics.json")
        val vf = LocalFileSystem.getInstance().findFileByPath(json.invariantSeparatorsPath)
        val stamp = listOf(layout.directory, db.lastModified(), File(db.path + "-wal").lastModified(),
            json.lastModified(), vf?.modificationStamp).joinToString("|")
        if (!force && stamp == lastStamp) return snapshot
        val rows = DreamShaderBridgeDatabaseReader.readDiagnostics(db.path)
        if (rows.isNotEmpty()) return publish(db.invariantSeparatorsPath, stamp, rows, layout.root)
        val text = runCatching { vf?.contentsToByteArray()?.toString(StandardCharsets.UTF_8) }.getOrNull()
        return publish(json.invariantSeparatorsPath, stamp, text?.let(::parseDiagnosticsJson).orEmpty(), layout.root)
    }

    private fun publish(
        path: String?, stamp: String?, items: List<DreamShaderBridgeDiagnostic>, root: String? = null
    ): DreamShaderBridgeDiagnosticsSnapshot {
        lastStamp = stamp
        val sourceRoot by lazy { root?.let { File(it, DreamShaderLayout.source(project, it)) } }
        val resolved = items.map { item ->
            val source = normalizePath(item.sourcePath)
            if (root == null || source.startsWith('/') || source.getOrNull(1) == ':') item
            else {
                val local = File(root, source)
                val target = if (local.isFile) local else File(sourceRoot, source)
                item.copy(sourcePath = target.invariantSeparatorsPath)
            }
        }
        if (snapshot.loadedFromPath != path || snapshot.diagnostics != resolved) {
            snapshot = DreamShaderBridgeDiagnosticsSnapshot(resolved, path)
        }
        return snapshot
    }

    internal fun getSnapshot() = snapshot
    internal fun diagnosticsForFile(file: VirtualFile) = snapshot.forPath(file.path)

    internal fun parseDiagnosticsJson(rawJson: String): List<DreamShaderBridgeDiagnostic> {
        val root = DreamShaderJson.decodeOrNull<JsonElement>(rawJson) ?: return emptyList()

        // 按文件分组的结构（Bridge 默认产物）：诊断对象不带路径，继承父级 file 的 path。
        if (root is JsonObject && root["files"] is JsonArray) {
            val grouped = parseGroupedByFile(root["files"] as JsonArray)
            if (grouped.isNotEmpty()) return grouped
        }

        val diagnosticElements: List<JsonElement> = when {
            root is JsonArray -> root
            root is JsonObject && root["diagnostics"] is JsonArray -> root["diagnostics"] as JsonArray
            root is JsonObject -> listOf(root)
            else -> emptyList()
        }

        return diagnosticElements.mapNotNull { element ->
            decodeDiagnostic(element)?.let { toDiagnostic(it, fallbackPath = null) }
        }
    }

    /**
     * 解析 `{ "files": [ { "path": "...", "diagnostics": [...] } ] }` 结构。
     * 每个 file 对象提供 `path`，其下诊断对象若自身缺少路径字段则继承之。
     */
    private fun parseGroupedByFile(filesArray: JsonArray): List<DreamShaderBridgeDiagnostic> {
        val result = mutableListOf<DreamShaderBridgeDiagnostic>()
        filesArray.forEach { element ->
            val group = runCatching {
                DreamShaderJson.lenient.decodeFromJsonElement<BridgeDiagnosticFileGroupDto>(element)
            }.getOrNull() ?: return@forEach
            val filePath = group.path ?: group.file ?: group.sourcePath
            group.diagnostics.forEach { dto ->
                toDiagnostic(dto, fallbackPath = filePath)?.let(result::add)
            }
        }
        return result
    }

    private fun decodeDiagnostic(element: JsonElement): BridgeDiagnosticDto? = runCatching {
        DreamShaderJson.lenient.decodeFromJsonElement<BridgeDiagnosticDto>(element)
    }.getOrNull()

    private fun toDiagnostic(dto: BridgeDiagnosticDto, fallbackPath: String?): DreamShaderBridgeDiagnostic? {
        val source = dto.sourcePath ?: dto.file ?: dto.path ?: fallbackPath ?: return null
        val message = dto.message ?: dto.text ?: dto.msg ?: return null
        val line = dto.line ?: dto.lineNumber ?: 1
        val column = dto.column ?: dto.col ?: 1
        val severity = dto.severity ?: dto.level ?: "error"
        return DreamShaderBridgeDiagnostic(
            sourcePath = normalizePath(source),
            line = if (line < 1) 1 else line,
            column = if (column < 1) 1 else column,
            severity = severity.lowercase(),
            message = message,
            code = dto.code,
            stage = dto.stage,
            detail = dto.detail,
            assetPath = dto.assetPath,
            source = dto.source,
            shaderPlatform = dto.shaderPlatform,
            qualityLevel = dto.qualityLevel
        )
    }

    private fun normalizePath(path: String): String {
        return path.replace('\\', '/')
    }
}
