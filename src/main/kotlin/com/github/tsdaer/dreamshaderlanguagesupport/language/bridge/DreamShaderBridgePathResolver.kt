package com.github.tsdaer.dreamshaderlanguagesupport.language.bridge

import com.github.tsdaer.dreamshaderlanguagesupport.language.settings.DreamShaderProjectSettings
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Key
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.VirtualFile
import java.io.File

/**
 * Bridge 路径解析器。
 *
 * 负责解析 DreamShader 诊断与相关集成所使用的项目根与 Bridge 目录。
 *
 * 项目根回退顺序：
 * 1. 设置项 `projectRoot`
 * 2. 从活动文件（其次 `project.basePath`）向上查找含 `*.uproject` 的目录
 * 3. 当活动文件位于项目内时使用 `project.basePath`
 * 4. 活动文件路径中 `/DShader/` 之前的前缀
 * 5. `project.basePath`
 * 6. 活动文件父目录
 */
internal object DreamShaderBridgePathResolver {
    fun layout(project: Project, activeFile: VirtualFile?): DreamShaderBridgeLayout? =
        resolveProjectRoot(project, activeFile)?.let(::DreamShaderBridgeLayout)

    fun resolveSourceDirectory(project: Project, activeFile: VirtualFile?): String {
        val settings = project.getService(DreamShaderProjectSettings::class.java)?.state
        val configured = settings?.sourceDirectory?.trim().orEmpty().trimStart('/').trimEnd('/')
        if (configured.isNotBlank()) {
            return configured
        }
        if (activeFile != null) {
            val path = normalizePath(activeFile.path)
            for (pattern in listOf(DreamShaderLayout.SOURCE, DreamShaderLayout.LEGACY_SOURCE, "Shaders", "Source")) {
                val idx = path.indexOf("/$pattern/")
                if (idx > 0) return pattern
            }
        }
        return DreamShaderLayout.SOURCE
    }

    fun resolveProjectRoot(project: Project, activeFile: VirtualFile?): String? {
        val settings = project.getService(DreamShaderProjectSettings::class.java)?.state
        val configuredRoot = settings?.projectRoot?.trim().orEmpty()
        if (configuredRoot.isNotBlank()) {
            return normalizePath(configuredRoot)
        }

        return resolveProjectRootAutoFallback(project, activeFile)
    }

    /**
     * Resolve project root using automatic fallback logic only, ignoring configured settings.
     */
    fun resolveProjectRootAutoFallback(project: Project, activeFile: VirtualFile?): String? {
        return resolveProjectRootWithoutConfigured(project, activeFile)
    }

    private data class RootCache(val base: String?, val stamp: Long, val root: String?)
    private val rootKey = Key.create<RootCache>("dreamshader.uproject.root")

    private fun projectUprojectRoot(project: Project, base: String?): String? {
        val stamp = VirtualFileManager.VFS_STRUCTURE_MODIFICATIONS.modificationCount
        project.getUserData(rootKey)?.let { if (it.base == base && it.stamp == stamp) return it.root }
        val root = findUprojectRoot(base)
        project.putUserData(rootKey, RootCache(base, stamp, root))
        return root
    }

    private fun resolveProjectRootWithoutConfigured(project: Project, activeFile: VirtualFile?): String? {

        val projectBase = project.basePath?.takeIf { it.isNotBlank() }
        val activePath = activeFile?.path?.takeIf { it.isNotBlank() }

        val baseRoot = projectUprojectRoot(project, projectBase)
        if (activePath != null && (baseRoot == null || !activePath.startsWith("$baseRoot/"))) {
            findUprojectRoot(activePath)?.let { return it }
        }
        if (baseRoot != null) return baseRoot

        if (projectBase != null && activePath != null) {
            val normalizedBase = normalizePath(projectBase)
            val normalizedActive = normalizePath(activePath)
            if (normalizedActive.startsWith("$normalizedBase/") || normalizedActive == normalizedBase) {
                return normalizedBase
            }
        }

        if (activePath != null) {
            val normalizedActive = normalizePath(activePath)
            val sourceDir = resolveSourceDirectory(project, activeFile)
            val sourceIndex = normalizedActive.indexOf("/$sourceDir/")
            if (sourceIndex > 0) {
                return normalizedActive.substring(0, sourceIndex)
            }
        }

        if (projectBase != null) {
            return normalizePath(projectBase)
        }

        if (activePath != null) {
            return normalizePath(File(activePath).parent ?: activePath)
        }

        return null
    }

    /**
     * 从给定路径（文件则取其父目录）逐级向上查找含 `*.uproject` 文件的目录，
     * 命中即返回该目录的规范化路径；到达文件系统根仍未命中返回 null。
     */
    private fun findUprojectRoot(startPath: String?): String? {
        val raw = startPath?.takeIf { it.isNotBlank() } ?: return null
        var dir: File? = File(raw).let { if (it.isFile) it.parentFile else it }
        while (dir != null) {
            val hasUproject = runCatching {
                dir.listFiles { file -> file.isFile && file.name.endsWith(".uproject", ignoreCase = true) }
                    ?.isNotEmpty() == true
            }.getOrDefault(false)
            if (hasUproject) {
                return normalizePath(dir.path)
            }
            dir = dir.parentFile
        }
        return null
    }

    fun resolveBridgeDirectory(project: Project, activeFile: VirtualFile?): String? =
        layout(project, activeFile)?.directory

    fun resolvePreviewDirectory(project: Project, activeFile: VirtualFile?): String? =
        layout(project, activeFile)?.preview

    fun resolveRequestDirectory(project: Project, activeFile: VirtualFile?): String? {
        val bridge = resolveBridgeDirectory(project, activeFile) ?: return null
        return normalizePath(File(bridge, "Requests").path)
    }

    private fun normalizePath(path: String): String {
        return path.replace('\\', '/').trimEnd('/')
    }
}
