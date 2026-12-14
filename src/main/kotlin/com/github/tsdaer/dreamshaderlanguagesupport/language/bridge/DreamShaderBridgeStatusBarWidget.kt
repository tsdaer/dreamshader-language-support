package com.github.tsdaer.dreamshaderlanguagesupport.language.bridge

import com.github.tsdaer.dreamshaderlanguagesupport.language.core.DreamShaderBundle
import com.github.tsdaer.dreamshaderlanguagesupport.language.settings.DreamShaderProjectSettings
import com.intellij.icons.AllIcons
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.CustomStatusBarWidget
import com.intellij.openapi.wm.StatusBar
import com.intellij.openapi.wm.StatusBarWidget
import com.intellij.openapi.wm.StatusBarWidgetFactory
import com.intellij.ui.ClickListener
import com.intellij.util.ui.JBUI
import java.awt.event.MouseEvent
import javax.swing.*

internal class DreamShaderBridgeStatusBarWidgetFactory : StatusBarWidgetFactory {
    override fun getId(): String = WIDGET_ID
    override fun getDisplayName(): String = DreamShaderBundle.message("statusbar.widget.dreamshader.bridge.displayName")

    override fun isAvailable(project: Project): Boolean {
        val settings = project.getService(DreamShaderProjectSettings::class.java)?.state ?: return true
        return settings.showStatusBar
    }

    override fun createWidget(project: Project): StatusBarWidget = DreamShaderBridgeStatusBarWidget(project)
    override fun disposeWidget(widget: StatusBarWidget) { widget.dispose() }
    override fun canBeEnabledOn(statusBar: StatusBar): Boolean = true
}

private class DreamShaderBridgeStatusBarWidget(
    private val project: Project
) : CustomStatusBarWidget {
    private val label = JLabel()
    private var statusBar: StatusBar? = null
    private val service = project.getService(DreamShaderBridgeRefresh::class.java)

    init {
        label.border = JBUI.Borders.empty(0, 4)
        object : ClickListener() {
            override fun onClick(e: MouseEvent, clickCount: Int): Boolean {
                if (clickCount == 1) refreshAndRender()
                return true
            }
        }.installOn(label)
        project.messageBus.connect(this).subscribe(BridgeRefreshListener.TOPIC, BridgeRefreshListener(::render))
    }

    override fun ID(): String = WIDGET_ID
    override fun install(statusBar: StatusBar) { this.statusBar = statusBar; refreshAndRender() }
    override fun dispose() { statusBar = null }
    override fun getComponent(): JComponent = label

    private fun refreshAndRender() {
        val active = FileEditorManager.getInstance(project).selectedFiles.firstOrNull()
        service.request(active) { snapshot ->
            if (statusBar != null) render(snapshot, service.currentStatus())
        }
    }

    private fun render(snapshot: DreamShaderBridgeDiagnosticsSnapshot, liveness: DreamShaderBridgeStatus.Liveness) {
        val settings = project.getService(DreamShaderProjectSettings::class.java)?.state
        if (settings != null && !settings.showStatusBar) {
            label.icon = AllIcons.Actions.Cancel
            label.text = DreamShaderBundle.message("bridge.widget.hidden")
            label.toolTipText = null
            return
        }
        val warnings = snapshot.warnings
        val errors = snapshot.errors
        val isDb = snapshot.loadedFromPath?.endsWith(".db") == true
        label.icon = when {
            errors > 0 -> AllIcons.General.Error
            warnings > 0 -> AllIcons.General.Warning
            liveness.alive -> AllIcons.General.InspectionsOK
            else -> AllIcons.General.Information
        }
        label.text = if (errors + warnings > 0) " $errors/$warnings" else ""
        label.toolTipText = buildString {
            append("DreamShader Bridge")
            if (errors + warnings > 0) append(" | $errors errors, $warnings warnings")
            append(" | ")
            append(
                if (liveness.alive) {
                    val version = liveness.status?.pluginVersion
                    if (version.isNullOrBlank()) {
                        DreamShaderBundle.message("bridge.widget.editorOnlinePlain")
                    } else {
                        DreamShaderBundle.message("bridge.widget.editorOnline", "v$version")
                    }
                } else {
                    DreamShaderBundle.message("bridge.widget.editorOffline")
                }
            )
            append(" | ")
            append(if (isDb) "SQLite" else snapshot.loadedFromPath?.let { "JSON" } ?: "no data")
            append(" | click to refresh")
        }
        statusBar?.updateWidget(ID())
    }
}

internal const val WIDGET_ID = "DreamShader.Bridge.StatusWidget"
