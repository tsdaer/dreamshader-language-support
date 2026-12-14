package com.github.tsdaer.dreamshaderlanguagesupport.language.bridge

import com.github.tsdaer.dreamshaderlanguagesupport.language.core.DreamShaderBundle
import com.github.tsdaer.dreamshaderlanguagesupport.language.settings.DreamShaderProjectSettings
import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.text.StringUtil
import java.io.File
import java.util.concurrent.TimeUnit
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import com.intellij.openapi.progress.ProcessCanceledException
import java.util.concurrent.FutureTask
import kotlin.concurrent.thread

/** Keep action context access, dialogs and notifications on the EDT. */
internal fun <T : Any> runBridgeTask(project: Project, title: String, work: () -> T, done: (T) -> Unit) {
    if (ApplicationManager.getApplication().isUnitTestMode) {
        done(work())
        return
    }
    object : Task.Backgroundable(project, title, true) {
        private var result: T? = null
        override fun run(indicator: ProgressIndicator) {
            result = work()
        }
        override fun onSuccess() {
            if (!project.isDisposed) result?.let(done)
        }
    }.queue()
}

private val DSC_EXTENSIONS = setOf("dsm", "dsf", "dsh", "dss", "dsi")

/** One finished `dsc` invocation. */
data class DreamShaderDscResult(
    val exitCode: Int,
    val output: String
) {
    val success: Boolean get() = exitCode == 0
}

/**
 * `dsc` 动作测试钩子（A8）：替换进程执行与迁移确认对话框。
 */
internal object DreamShaderDscActionTestHooks {
    @Volatile
    var commandRunner: ((command: List<String>, workingDir: String?) -> DreamShaderDscResult)? = null

    /** 迁移预演通过后的确认；返回 null 走真实对话框。 */
    @Volatile
    var migrateConfirmer: ((project: Project, filePath: String) -> Boolean)? = null

    fun reset() {
        commandRunner = null
        migrateConfirmer = null
    }
}

/**
 * `dsc` 命令执行器（A8）。
 *
 * 路径可以是 `dsc.exe` 一类可执行文件，也可以是上游的 `dsc.ps1`（自动经 PowerShell 包装）。
 * 输出截断到通知可读的长度。
 */
internal object DreamShaderDscCommandRunner {
    private const val TIMEOUT_SECONDS = 120L
    private const val MAX_OUTPUT_CHARS = 4000

    fun commandFor(dscPath: String, args: List<String>): List<String> {
        val normalized = dscPath.trim()
        return if (normalized.endsWith(".ps1", ignoreCase = true)) {
            listOf("powershell", "-NoProfile", "-ExecutionPolicy", "Bypass", "-File", normalized) + args
        } else {
            listOf(normalized) + args
        }
    }

    fun run(project: Project, dscPath: String, args: List<String>): DreamShaderDscResult {
        val command = commandFor(dscPath, args)
        val hooked = DreamShaderDscActionTestHooks.commandRunner
        if (hooked != null) {
            return hooked(command, DreamShaderLayout.root(project))
        }
        return execute(command, DreamShaderLayout.root(project)?.let(::File))
    }

    internal fun execute(
        command: List<String>, workingDir: File?, timeoutSeconds: Long = TIMEOUT_SECONDS,
        checkCanceled: () -> Unit = { ProgressManager.checkCanceled() }
    ): DreamShaderDscResult {
        return try {
            checkCanceled()
            val process = ProcessBuilder(command)
                .redirectErrorStream(true)
                .apply { workingDir?.takeIf { it.isDirectory }?.let { directory(it) } }
                .start()
            try {
                process.outputStream.close()
                // Drain concurrently even after reaching the notification limit.
                val output = FutureTask {
                    process.inputStream.bufferedReader().use { reader ->
                        val buffer = CharArray(8192)
                        val text = StringBuilder()
                        while (true) {
                            val count = reader.read(buffer)
                            if (count < 0) break
                            text.append(buffer, 0, minOf(count, MAX_OUTPUT_CHARS + 1 - text.length))
                        }
                        StringUtil.shortenTextWithEllipsis(text.toString(), MAX_OUTPUT_CHARS, 0)
                    }
                }
                thread(name = "DreamShader dsc output", isDaemon = true) { output.run() }
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds)
                while (!process.waitFor(100, TimeUnit.MILLISECONDS)) {
                    checkCanceled()
                    if (System.nanoTime() >= deadline) {
                        return DreamShaderDscResult(-1, DreamShaderBundle.message("dsc.notification.timedOut", timeoutSeconds))
                    }
                }
                DreamShaderDscResult(process.exitValue(), output.get(2, TimeUnit.SECONDS))
            } finally {
                if (process.isAlive) {
                    process.descendants().use { children -> children.forEach { it.destroyForcibly() } }
                    process.destroyForcibly()
                }
            }
        } catch (cancel: ProcessCanceledException) {
            throw cancel
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            throw ProcessCanceledException(interrupted)
        } catch (error: Exception) {
            DreamShaderDscResult(-1, DreamShaderBundle.message("dsc.notification.launchFailed", error.message ?: ""))
        }
    }
}

/** 四个 `dsc` 动作共用的骨架：解析路径 → 组参数 → 执行 → 通知。 */
abstract class DreamShaderDscActionBase(
    private val textKey: String,
    private val descriptionKey: String
) : DumbAwareAction() {

    init {
        templatePresentation.text = DreamShaderBundle.message(textKey)
        templatePresentation.description = DreamShaderBundle.message(descriptionKey)
    }

    override fun update(e: AnActionEvent) {
        val project = e.project
        val configured = project != null && project
            .getService(DreamShaderProjectSettings::class.java)
            .resolvedDscExecutablePath()
            .isNotBlank()
        e.presentation.isEnabled = configured
        e.presentation.description = if (configured) {
            DreamShaderBundle.message(descriptionKey)
        } else {
            DreamShaderBundle.message("dsc.action.notConfigured.description")
        }
    }

    protected abstract fun buildArgs(project: Project, e: AnActionEvent): List<String>?

    protected open fun onSuccess(project: Project, args: List<String>, result: DreamShaderDscResult) {
        notify(project, NotificationType.INFORMATION, result.output.ifBlank { DreamShaderBundle.message("dsc.notification.succeeded") })
    }

    protected open fun onFailure(project: Project, args: List<String>, result: DreamShaderDscResult) {
        notify(project, NotificationType.ERROR, result.output.ifBlank { DreamShaderBundle.message("dsc.notification.failed", result.exitCode) })
    }

    protected fun notify(project: Project, type: NotificationType, content: String) {
        DreamShaderBridgeActionTestHooks.notificationSink?.invoke(
            project,
            type,
            DreamShaderBundle.message("dsc.notification.title"),
            content
        ) ?: com.intellij.notification.NotificationGroupManager.getInstance()
            .getNotificationGroup("DreamShader Notifications")
            .createNotification(DreamShaderBundle.message("dsc.notification.title"), content, type)
            .notify(project)
    }

    protected fun dscPath(project: Project): String =
        project.getService(DreamShaderProjectSettings::class.java).resolvedDscExecutablePath().trim()

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val dsc = dscPath(project)
        if (dsc.isBlank()) {
            notify(project, NotificationType.WARNING, DreamShaderBundle.message("dsc.action.notConfigured.description"))
            return
        }
        val args = buildArgs(project, e)
        if (args == null) {
            notify(project, NotificationType.WARNING, DreamShaderBundle.message("dsc.notification.noActiveFile"))
            return
        }
        runDsc(project, dsc, args) { result ->
            if (result.success) onSuccess(project, args, result) else onFailure(project, args, result)
        }
    }

    protected fun runDsc(project: Project, dsc: String, args: List<String>, done: (DreamShaderDscResult) -> Unit) {
        runBridgeTask(project, templatePresentation.text, { DreamShaderDscCommandRunner.run(project, dsc, args) }, done)
    }

    protected fun activeDreamShaderFile(e: AnActionEvent): String? {
        val contextFile = e.getData(CommonDataKeys.VIRTUAL_FILE)
        val candidate = contextFile
            ?: FileEditorManager.getInstance(e.project ?: return null).selectedFiles.firstOrNull()
            ?: EditorFactory.getInstance().allEditors.firstOrNull { it.project == e.project }
                ?.let { com.intellij.psi.PsiDocumentManager.getInstance(it.project!!).getPsiFile(it.document)?.virtualFile }
        return candidate?.takeIf { it.extension?.lowercase() in DSC_EXTENSIONS }?.path?.replace('\\', '/')
    }
}

/** `dsc check <file>`：引擎侧权威诊断刷新。 */
class DreamShaderDscCheckAction : DreamShaderDscActionBase(
    "action.DreamShader.Dsc.Check.text",
    "action.DreamShader.Dsc.Check.description"
) {
    override fun buildArgs(project: Project, e: AnActionEvent): List<String>? {
        val file = activeDreamShaderFile(e) ?: return null
        return listOf("check", file)
    }

    override fun onSuccess(project: Project, args: List<String>, result: DreamShaderDscResult) {
        super.onSuccess(project, args, result)
        refreshDiagnostics(project, args)
    }

    override fun onFailure(project: Project, args: List<String>, result: DreamShaderDscResult) {
        super.onFailure(project, args, result)
        refreshDiagnostics(project, args)
    }

    private fun refreshDiagnostics(project: Project, args: List<String>) {
        val file = com.intellij.openapi.vfs.LocalFileSystem.getInstance().findFileByPath(args.last())
        project.getService(DreamShaderBridgeRefresh::class.java).request(file)
    }
}

/** `dsc fmt <file>`：上游格式化（refusing-with-diagnostic 语义见 DSH9042-9044）。 */
class DreamShaderDscFormatAction : DreamShaderDscActionBase(
    "action.DreamShader.Dsc.Format.text",
    "action.DreamShader.Dsc.Format.description"
) {
    override fun buildArgs(project: Project, e: AnActionEvent): List<String>? {
        val file = activeDreamShaderFile(e) ?: return null
        return listOf("fmt", file)
    }
}

/** `dsc migrate <file>`：先 `-Check` 预演，确认后真正迁移（备份至 Saved/DreamShader/Migrated/）。 */
class DreamShaderDscMigrateAction : DreamShaderDscActionBase(
    "action.DreamShader.Dsc.Migrate.text",
    "action.DreamShader.Dsc.Migrate.description"
) {
    override fun buildArgs(project: Project, e: AnActionEvent): List<String>? {
        val file = activeDreamShaderFile(e) ?: return null
        return listOf("migrate", file)
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val dsc = dscPath(project)
        if (dsc.isBlank()) {
            notify(project, NotificationType.WARNING, DreamShaderBundle.message("dsc.action.notConfigured.description"))
            return
        }
        val file = activeDreamShaderFile(e)
        if (file == null) {
            notify(project, NotificationType.WARNING, DreamShaderBundle.message("dsc.notification.noActiveFile"))
            return
        }
        val extension = file.substringAfterLast('/').substringAfterLast('.')
        if (extension !in setOf("dsm", "dsf", "dsh")) {
            notify(project, NotificationType.WARNING, DreamShaderBundle.message("dsc.notification.migrateRefusedExtension", extension))
            return
        }

        // 第一步：预演。`-Check` 只证明迁移可行，不写任何文件。
        runDsc(project, dsc, listOf("migrate", file, "-Check")) { checkResult ->
            confirmMigration(project, dsc, file, checkResult)
        }
    }

    private fun confirmMigration(project: Project, dsc: String, file: String, checkResult: DreamShaderDscResult) {
        if (!checkResult.success) {
            notify(
                project,
                NotificationType.ERROR,
                DreamShaderBundle.message("dsc.notification.migrateCheckFailed") + "\n" +
                    checkResult.output.ifBlank { DreamShaderBundle.message("dsc.notification.failed", checkResult.exitCode) }
            )
            return
        }

        val hookConfirmed = DreamShaderDscActionTestHooks.migrateConfirmer?.invoke(project, file)
        val confirmed = hookConfirmed ?: run {
            if (ApplicationManager.getApplication().isUnitTestMode) {
                true
            } else {
                Messages.showYesNoDialog(
                    project,
                    DreamShaderBundle.message("dsc.migrate.confirm.message", file),
                    DreamShaderBundle.message("dsc.migrate.confirm.title"),
                    Messages.getQuestionIcon()
                ) == Messages.YES
            }
        }
        if (!confirmed) {
            notify(project, NotificationType.INFORMATION, DreamShaderBundle.message("dsc.migrate.cancelled"))
            return
        }

        runDsc(project, dsc, listOf("migrate", file)) { result -> reportMigration(project, file, result) }
    }

    private fun reportMigration(project: Project, file: String, result: DreamShaderDscResult) {
        if (result.success) {
            notify(
                project,
                NotificationType.INFORMATION,
                DreamShaderBundle.message("dsc.migrate.succeeded", file) + "\n" + result.output
            )
        } else {
            notify(project, NotificationType.ERROR, result.output.ifBlank { DreamShaderBundle.message("dsc.notification.failed", result.exitCode) })
        }
    }
}

/** `dsc index`：手动刷新符号索引工件。 */
class DreamShaderDscIndexAction : DreamShaderDscActionBase(
    "action.DreamShader.Dsc.Index.text",
    "action.DreamShader.Dsc.Index.description"
) {
    override fun buildArgs(project: Project, e: AnActionEvent): List<String> = listOf("index")

    override fun onSuccess(project: Project, args: List<String>, result: DreamShaderDscResult) {
        super.onSuccess(project, args, result)
        project.getService(DreamShaderBridgeRefresh::class.java).request(null)
    }
}
