package com.github.tsdaer.dreamshaderlanguagesupport.language.bridge

import com.intellij.icons.AllIcons
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.openapi.util.io.FileUtil
import javax.swing.Icon

internal enum class BridgeSeverity(val highlight: HighlightSeverity, val icon: Icon) {
    ERROR(HighlightSeverity.ERROR, AllIcons.General.Error),
    WARNING(HighlightSeverity.WARNING, AllIcons.General.Warning),
    INFO(HighlightSeverity.INFORMATION, AllIcons.General.Information)
}

/**
 * 单条 Bridge 诊断项，映射到源码位置。
 */
internal data class DreamShaderBridgeDiagnostic(
    val sourcePath: String,
    val line: Int,
    val column: Int,
    val severity: String,
    val message: String,
    val code: String? = null,
    val stage: String? = null,
    val detail: String? = null,
    val assetPath: String? = null,
    val source: String? = null,
    val shaderPlatform: String? = null,
    val qualityLevel: String? = null
) {
    val level = when (severity.lowercase()) {
        "warning", "warn" -> BridgeSeverity.WARNING
        "info", "information" -> BridgeSeverity.INFO
        else -> BridgeSeverity.ERROR
    }
}

/**
 * 诊断仓库每次刷新后产出的不可变快照。
 */
internal data class DreamShaderBridgeDiagnosticsSnapshot(
    val diagnostics: List<DreamShaderBridgeDiagnostic>,
    val loadedFromPath: String?
) {
    val errors = diagnostics.count { it.level == BridgeSeverity.ERROR }
    val warnings = diagnostics.count { it.level == BridgeSeverity.WARNING }
    private val byPath = diagnostics.groupBy { key(it.sourcePath) }
    private val byLine = byPath.mapValues { (_, items) ->
        items.groupBy { it.line }.mapValues { (_, line) -> line.minBy { it.level } }
    }

    fun forPath(path: String) = byPath[key(path)].orEmpty()
    fun atLine(path: String, line: Int) = byLine[key(path)]?.get(line)

    private fun key(path: String): String = FileUtil.toCanonicalPath(path).let {
        if (com.intellij.openapi.util.SystemInfo.isFileSystemCaseSensitive) it else it.lowercase()
    }
}
