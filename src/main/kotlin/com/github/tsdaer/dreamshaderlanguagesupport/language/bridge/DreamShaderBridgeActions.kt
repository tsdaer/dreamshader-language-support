package com.github.tsdaer.dreamshaderlanguagesupport.language.bridge

import com.github.tsdaer.dreamshaderlanguagesupport.language.core.DreamShaderBundle
import com.github.tsdaer.dreamshaderlanguagesupport.language.settings.DreamShaderProjectSettings
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiDocumentManager
import java.awt.Desktop
import java.io.File

private const val DREAMSHADER_NOTIFICATIONS = "DreamShader Notifications"
private val DREAMSHADER_EXTENSIONS = DreamShaderBridgeRefresh.SOURCE_EXTENSIONS

/**
 * Bridge 动作测试钩子。
 *
 * 用于在单元测试中替换通知发送与命令执行行为，避免依赖真实 UI/进程环境。
 */
internal object DreamShaderBridgeActionTestHooks {
    @Volatile
    var notificationSink: ((project: Project, type: NotificationType, title: String, content: String) -> Unit)? = null

    @Volatile
    var commandExecutor: ((
        project: Project,
        commandTemplate: String,
        activeFilePath: String?,
        bridgeDirectoryPath: String?
    ) -> DreamShaderBridgeCommandResult)? = null

    @Volatile
    var directoryOpener: ((directory: File) -> Unit)? = null

    @Volatile
    var fileOpener: ((project: Project, file: VirtualFile) -> Unit)? = null

    @Volatile
    var locationNavigator: ((project: Project, file: VirtualFile, line: Int, column: Int) -> Unit)? = null

    fun reset() {
        notificationSink = null
        commandExecutor = null
        directoryOpener = null
        fileOpener = null
        locationNavigator = null
    }
}

/**
 * Bridge 统一通知入口。
 *
 * 优先走测试钩子；未注入钩子时，回退到 IDE NotificationGroup。
 */
private object DreamShaderBridgeNotifier {
    fun info(project: Project, title: String, content: String) {
        DreamShaderBridgeActionTestHooks.notificationSink?.invoke(project, NotificationType.INFORMATION, title, content)
            ?: NotificationGroupManager.getInstance()
                .getNotificationGroup(DREAMSHADER_NOTIFICATIONS)
                .createNotification(title, content, NotificationType.INFORMATION)
                .notify(project)
    }

    fun warning(project: Project, title: String, content: String) {
        DreamShaderBridgeActionTestHooks.notificationSink?.invoke(project, NotificationType.WARNING, title, content)
            ?: NotificationGroupManager.getInstance()
                .getNotificationGroup(DREAMSHADER_NOTIFICATIONS)
                .createNotification(title, content, NotificationType.WARNING)
                .notify(project)
    }

    fun error(project: Project, title: String, content: String) {
        DreamShaderBridgeActionTestHooks.notificationSink?.invoke(project, NotificationType.ERROR, title, content)
            ?: NotificationGroupManager.getInstance()
                .getNotificationGroup(DREAMSHADER_NOTIFICATIONS)
                .createNotification(title, content, NotificationType.ERROR)
                .notify(project)
    }
}

private fun executeBridgeCommand(
    project: Project,
    commandTemplate: String,
    activeFilePath: String?,
    bridgeDirectoryPath: String?
) {
    val title = DreamShaderBundle.message("bridge.title")
    runBridgeTask(project, title, {
        DreamShaderBridgeActionTestHooks.commandExecutor?.invoke(project, commandTemplate, activeFilePath, bridgeDirectoryPath)
            ?: DreamShaderBridgeCommandExecutor.execute(project, commandTemplate, activeFilePath, bridgeDirectoryPath)
    }) { result ->
        if (result.success) {
            DreamShaderBridgeNotifier.info(project, title, result.message)
        } else {
            DreamShaderBridgeNotifier.error(project, title, result.message)
        }
    }
}

private fun openBridgeDirectory(directory: File) {
    DreamShaderBridgeActionTestHooks.directoryOpener?.invoke(directory) ?: run {
        if (Desktop.isDesktopSupported()) {
            Desktop.getDesktop().open(directory)
        }
    }
}

private fun openBridgeFile(project: Project, file: VirtualFile) {
    DreamShaderBridgeActionTestHooks.fileOpener?.invoke(project, file)
        ?: FileEditorManager.getInstance(project).openFile(file, true)
}

private fun navigateToBridgeLocation(project: Project, file: VirtualFile, line: Int, column: Int) {
    DreamShaderBridgeActionTestHooks.locationNavigator?.invoke(project, file, line, column) ?: OpenFileDescriptor(
        project,
        file,
        (line - 1).coerceAtLeast(0),
        (column - 1).coerceAtLeast(0)
    ).navigate(true)
}

private fun activeDreamShaderFile(project: Project, event: AnActionEvent): VirtualFile? {
    val contextFile = event.getData(CommonDataKeys.VIRTUAL_FILE)
    if (contextFile != null && contextFile.extension?.lowercase() in DREAMSHADER_EXTENSIONS) {
        return contextFile
    }

    val selected = FileEditorManager.getInstance(project).selectedFiles.firstOrNull()
    if (selected != null && selected.extension?.lowercase() in DREAMSHADER_EXTENSIONS) return selected

    val editor = EditorFactory.getInstance().allEditors.firstOrNull { it.project == project } ?: return null
    val psiFile = PsiDocumentManager.getInstance(project).getPsiFile(editor.document) ?: return null
    val vf = psiFile.virtualFile ?: return null
    return if (vf.extension?.lowercase() in DREAMSHADER_EXTENSIONS) vf else null
}

/**
 * 刷新 Bridge 诊断动作。
 */
class DreamShaderRefreshBridgeDiagnosticsAction : DumbAwareAction() {
    init {
        templatePresentation.text = DreamShaderBundle.message("action.DreamShader.BridgeTools.RefreshDiagnostics.text")
        templatePresentation.description = DreamShaderBundle.message("action.DreamShader.BridgeTools.RefreshDiagnostics.description")
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val activeFile = activeDreamShaderFile(project, e)
        project.getService(DreamShaderBridgeRefresh::class.java).request(activeFile) { snapshot ->
            showResult(project, snapshot)
        }
    }

    private fun showResult(project: Project, snapshot: DreamShaderBridgeDiagnosticsSnapshot) {
        val path = snapshot.loadedFromPath ?: DreamShaderBundle.message("bridge.toolwindow.unresolvedPath")
        val title = DreamShaderBundle.message("bridge.title")
        if (snapshot.diagnostics.isEmpty()) {
            DreamShaderBridgeNotifier.info(
                project,
                title,
                DreamShaderBundle.message("bridge.notification.refreshedEmpty", path)
            )
            return
        }
        val text = DreamShaderBundle.message("bridge.notification.refreshedCount", path, snapshot.diagnostics.size)
        when {
            snapshot.errors > 0 -> DreamShaderBridgeNotifier.error(project, title, text)
            snapshot.warnings > 0 -> DreamShaderBridgeNotifier.warning(project, title, text)
            else -> DreamShaderBridgeNotifier.info(project, title, text)
        }
    }
}

/**
 * 打开 Bridge 目录动作。
 */
class DreamShaderOpenBridgeDirectoryAction : DumbAwareAction() {
    init {
        templatePresentation.text = DreamShaderBundle.message("action.DreamShader.BridgeTools.OpenBridgeDirectory.text")
        templatePresentation.description = DreamShaderBundle.message("action.DreamShader.BridgeTools.OpenBridgeDirectory.description")
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val title = DreamShaderBundle.message("bridge.title")
        val activeFile = activeDreamShaderFile(project, e)
        val bridgeDir = DreamShaderBridgePathResolver.resolveBridgeDirectory(project, activeFile)
        if (bridgeDir.isNullOrBlank()) {
            DreamShaderBridgeNotifier.error(
                project,
                title,
                DreamShaderBundle.message("bridge.notification.resolveDirFailed")
            )
            return
        }
        val directory = File(bridgeDir)
        if (!directory.exists() || !directory.isDirectory) {
            DreamShaderBridgeNotifier.error(
                project,
                title,
                DreamShaderBundle.message("bridge.notification.dirMissing", directory.path.replace('\\', '/'))
            )
            return
        }
        runCatching {
            openBridgeDirectory(directory)
        }.onFailure {
            DreamShaderBridgeNotifier.error(
                project,
                title,
                DreamShaderBundle.message(
                    "bridge.notification.openDirFailed",
                    it.message ?: DreamShaderBundle.message("common.unknownError")
                )
            )
            return
        }
        DreamShaderBridgeNotifier.info(
            project,
            title,
            DreamShaderBundle.message("bridge.notification.openedDir", directory.path.replace('\\', '/'))
        )
    }
}

/**
 * 打开 Bridge `diagnostics.json` 文件动作。
 */
class DreamShaderOpenBridgeDiagnosticsFileAction : DumbAwareAction() {
    init {
        templatePresentation.text = DreamShaderBundle.message("action.DreamShader.BridgeTools.OpenDiagnosticsFile.text")
        templatePresentation.description = DreamShaderBundle.message("action.DreamShader.BridgeTools.OpenDiagnosticsFile.description")
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val title = DreamShaderBundle.message("bridge.title")
        val activeFile = activeDreamShaderFile(project, e)
        val bridgeDir = DreamShaderBridgePathResolver.resolveBridgeDirectory(project, activeFile)
        if (bridgeDir.isNullOrBlank()) {
            DreamShaderBridgeNotifier.error(
                project,
                title,
                DreamShaderBundle.message("bridge.notification.resolveDirFailed")
            )
            return
        }

        if (DreamShaderBridgePathResolver.layout(project, activeFile)?.database != null) {
            // Never open a live SQLite file as text. Present its diagnostic rows in the plugin panel.
            com.intellij.openapi.wm.ToolWindowManager.getInstance(project)
                .getToolWindow("DreamShader Bridge Diagnostics")?.activate(null)
            project.getService(DreamShaderBridgeRefresh::class.java).request(activeFile)
            return
        }
        val diagnosticsPath = "${bridgeDir.trimEnd('/', '\\')}/diagnostics.json".replace('\\', '/')
        val vf = LocalFileSystem.getInstance().findFileByPath(diagnosticsPath)
        if (vf == null || !vf.isValid || vf.isDirectory) {
            DreamShaderBridgeNotifier.error(
                project,
                title,
                DreamShaderBundle.message("bridge.notification.diagnosticsMissing", diagnosticsPath)
            )
            return
        }

        openBridgeFile(project, vf)
        DreamShaderBridgeNotifier.info(
            project,
            title,
            DreamShaderBundle.message("bridge.notification.openedDiagnostics", diagnosticsPath)
        )
    }
}

/**
 * 打开首条 Bridge 诊断定位动作。
 */
class DreamShaderOpenFirstBridgeDiagnosticLocationAction : DumbAwareAction() {
    init {
        templatePresentation.text = DreamShaderBundle.message("action.DreamShader.BridgeTools.OpenFirstDiagnosticLocation.text")
        templatePresentation.description = DreamShaderBundle.message("action.DreamShader.BridgeTools.OpenFirstDiagnosticLocation.description")
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val activeFile = activeDreamShaderFile(project, e)
        project.getService(DreamShaderBridgeRefresh::class.java).request(activeFile) { snapshot ->
            showResult(project, snapshot)
        }
    }

    private fun showResult(project: Project, snapshot: DreamShaderBridgeDiagnosticsSnapshot) {
        val title = DreamShaderBundle.message("bridge.title")
        val first = snapshot.diagnostics.firstOrNull()
        if (first == null) {
            DreamShaderBridgeNotifier.info(
                project,
                title,
                DreamShaderBundle.message("bridge.notification.noDiagnostics")
            )
            return
        }

        val sourcePath = first.sourcePath.replace('\\', '/')
        val sourceFile = LocalFileSystem.getInstance().findFileByPath(sourcePath)
        if (sourceFile == null || !sourceFile.isValid || sourceFile.isDirectory) {
            DreamShaderBridgeNotifier.error(
                project,
                title,
                DreamShaderBundle.message("bridge.notification.openSourceFailed", sourcePath)
            )
            return
        }

        navigateToBridgeLocation(project, sourceFile, first.line, first.column)
        DreamShaderBridgeNotifier.info(
            project,
            title,
            DreamShaderBundle.message(
                "bridge.notification.openedLocation",
                sourceFile.path.replace('\\', '/'),
                first.line,
                first.column
            )
        )
    }
}

/**
 * 触发“重编译当前文件”Bridge 命令动作。
 */
class DreamShaderRecompileCurrentAction : DumbAwareAction() {
    init {
        templatePresentation.text = DreamShaderBundle.message("action.DreamShader.BridgeTools.RecompileCurrent.text")
        templatePresentation.description = DreamShaderBundle.message("action.DreamShader.BridgeTools.RecompileCurrent.description")
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val title = DreamShaderBundle.message("bridge.title")
        val activeFile = activeDreamShaderFile(project, e)
        if (activeFile == null) {
            DreamShaderBridgeNotifier.error(
                project,
                title,
                DreamShaderBundle.message("bridge.notification.noActiveFile")
            )
            return
        }
        val settings = project.getService(DreamShaderProjectSettings::class.java)
        val template = settings.resolvedBridgeRecompileCurrentCommand().trim()
        if (template.isBlank()) {
            DreamShaderBridgeNotifier.error(
                project,
                title,
                DreamShaderBundle.message("bridge.notification.commandCurrentEmpty")
            )
            return
        }
        val bridgeDir = DreamShaderBridgePathResolver.resolveBridgeDirectory(project, activeFile)
        executeBridgeCommand(
            project = project,
            commandTemplate = template,
            activeFilePath = activeFile.path.replace('\\', '/'),
            bridgeDirectoryPath = bridgeDir
        )
    }
}

/**
 * 触发“重编译全部”Bridge 命令动作。
 */
class DreamShaderRecompileAllAction : DumbAwareAction() {
    init {
        templatePresentation.text = DreamShaderBundle.message("action.DreamShader.BridgeTools.RecompileAll.text")
        templatePresentation.description = DreamShaderBundle.message("action.DreamShader.BridgeTools.RecompileAll.description")
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val title = DreamShaderBundle.message("bridge.title")
        val settings = project.getService(DreamShaderProjectSettings::class.java)
        val template = settings.resolvedBridgeRecompileAllCommand().trim()
        if (template.isBlank()) {
            DreamShaderBridgeNotifier.error(
                project,
                title,
                DreamShaderBundle.message("bridge.notification.commandAllEmpty")
            )
            return
        }
        val bridgeDir = DreamShaderBridgePathResolver.resolveBridgeDirectory(project, activeDreamShaderFile(project, e))
        executeBridgeCommand(
            project = project,
            commandTemplate = template,
            activeFilePath = null,
            bridgeDirectoryPath = bridgeDir
        )
    }
}

/**
 * 触发“清理生成 Shader”Bridge 命令动作。
 */
class DreamShaderCleanGeneratedShadersAction : DumbAwareAction() {
    init {
        templatePresentation.text = DreamShaderBundle.message("action.DreamShader.BridgeTools.CleanGeneratedShaders.text")
        templatePresentation.description = DreamShaderBundle.message("action.DreamShader.BridgeTools.CleanGeneratedShaders.description")
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val title = DreamShaderBundle.message("bridge.title")
        val settings = project.getService(DreamShaderProjectSettings::class.java)
        val template = settings.resolvedBridgeCleanGeneratedShadersCommand().trim()
        if (template.isBlank()) {
            DreamShaderBridgeNotifier.error(
                project,
                title,
                DreamShaderBundle.message("bridge.notification.commandCleanEmpty")
            )
            return
        }
        val bridgeDir = DreamShaderBridgePathResolver.resolveBridgeDirectory(project, activeDreamShaderFile(project, e))
        executeBridgeCommand(
            project = project,
            commandTemplate = template,
            activeFilePath = null,
            bridgeDirectoryPath = bridgeDir
        )
    }
}
