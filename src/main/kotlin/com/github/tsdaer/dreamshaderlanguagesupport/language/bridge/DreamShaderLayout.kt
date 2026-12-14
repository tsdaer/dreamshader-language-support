package com.github.tsdaer.dreamshaderlanguagesupport.language.bridge

import com.github.tsdaer.dreamshaderlanguagesupport.language.settings.DreamShaderProjectSettings
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import java.io.File
import java.io.IOException

/** Source and Bridge migrations are independent. DreamShader 2.3 can still compile a DShader tree. */
internal object DreamShaderLayout {
    const val SOURCE = "DreamSource/Shader"
    const val LEGACY_SOURCE = "DShader"
    const val DATABASE = "Intermediate/DreamSource/shader.db"
    const val BRIDGE = "Intermediate/DreamSource/Shader/Bridge"
    const val PREVIEW = "Intermediate/DreamSource/Shader/Preview"
    const val LEGACY_BRIDGE = "Saved/DreamShader/Bridge"

    fun root(project: Project): String? = DreamShaderBridgePathResolver.resolveProjectRoot(project, null)

    fun source(project: Project, base: String? = root(project), virtualRoot: VirtualFile? = null): String {
        val explicit = project.getService(DreamShaderProjectSettings::class.java).state.sourceDirectory
        if (explicit.isNotBlank()) return explicit.trim().replace('\\', '/').trim('/')
        if (virtualRoot != null) return choose(SOURCE) { virtualRoot.findFileByRelativePath(it)?.isDirectory == true }
        return base?.let(::sourceAt) ?: SOURCE
    }

    fun sourceAt(base: String): String {
        val configured = setting(base, "DefaultDreamSource.ini", "DreamShaderSourceSettings")
            ?.takeUnless { it == SOURCE }
            ?: setting(base, "DefaultEngine.ini", "DreamShaderSettings")?.takeUnless { it == LEGACY_SOURCE }
            ?: SOURCE
        return choose(configured) { File(base, it).isDirectory }
    }

    private inline fun choose(configured: String, exists: (String) -> Boolean): String =
        if (!exists(configured) && exists(LEGACY_SOURCE)) LEGACY_SOURCE else configured

    fun pluginSource(plugin: VirtualFile): String? =
        listOf(SOURCE, LEGACY_SOURCE).firstOrNull { plugin.findFileByRelativePath(it)?.isDirectory == true }

    private data class Setting(val time: Long, val length: Long, val value: String?)
    private val settings = object : LinkedHashMap<File, Setting>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<File, Setting>) = size > 32
    }
    private val directory = Regex("""^\s*SourceDirectory\s*=\s*(?:\(\s*Path\s*=\s*)?"?([^");]+)""", RegexOption.IGNORE_CASE)

    private fun setting(base: String, name: String, section: String): String? {
        val file = File(base, "Config/$name")
        val time = file.lastModified()
        if (time == 0L) return null
        val length = file.length()
        synchronized(settings) {
            settings[file]?.let { if (it.time == time && it.length == length) return it.value }
        }
        var active = false
        var value: String? = null
        try {
            file.forEachLine { raw ->
                val line = raw.trim().removePrefix("\uFEFF")
                if (line.startsWith('[')) active = line.equals("[/Script/DreamShader.$section]", true)
                if (active) directory.find(line)?.let {
                    val path = it.groupValues[1].trim().replace('\\', '/').trimEnd('/')
                    value = path.takeIf { p -> p.isNotBlank() && !p.startsWith('/') && ':' !in p &&
                        p.split('/').none { part -> part == ".." || part == "." } }
                }
            }
        } catch (_: IOException) { return null }
        synchronized(settings) { settings[file] = Setting(time, length, value) }
        return value
    }
}

internal data class DreamShaderBridgeLayout(val root: String) {
    private val modern = File(root, DreamShaderLayout.DATABASE).isFile || File(root, DreamShaderLayout.BRIDGE).isDirectory
    val directory = "$root/" + if (modern) DreamShaderLayout.BRIDGE else DreamShaderLayout.LEGACY_BRIDGE
    val database = if (modern) "$root/${DreamShaderLayout.DATABASE}" else null
    val preview = if (modern) "$root/${DreamShaderLayout.PREVIEW}" else "$directory/Preview"
}
