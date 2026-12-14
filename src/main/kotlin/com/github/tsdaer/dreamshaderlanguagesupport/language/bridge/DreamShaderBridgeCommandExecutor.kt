package com.github.tsdaer.dreamshaderlanguagesupport.language.bridge

import com.github.tsdaer.dreamshaderlanguagesupport.language.core.DreamShaderBundle
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.CapturingProcessHandler
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.SystemInfo
import java.io.File
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.ProcessCanceledException

/**
 * Bridge 命令执行结果。
 */
internal data class DreamShaderBridgeCommandResult(
    val success: Boolean,
    val message: String,
    val exitCode: Int? = null
)

/**
 * Bridge 命令执行器。
 *
 * 负责占位符替换、平台命令封装、超时控制和结果归一化。
 */
internal object DreamShaderBridgeCommandExecutor {
    private const val PLACEHOLDER_FILE = "%file%"
    private const val PLACEHOLDER_PROJECT = "%projectRoot%"
    private const val PLACEHOLDER_BRIDGE = "%bridgeDir%"

    fun execute(
        project: Project,
        commandTemplate: String,
        activeFilePath: String?,
        bridgeDirectoryPath: String?
    ): DreamShaderBridgeCommandResult {
        val command = commandTemplate.trim()
        if (command.isBlank()) {
            return DreamShaderBridgeCommandResult(false, DreamShaderBundle.message("bridge.command.empty"))
        }

        val projectRoot = DreamShaderLayout.root(project)?.replace('\\', '/').orEmpty()
        val substituted = command
            .replace(PLACEHOLDER_FILE, activeFilePath.orEmpty())
            .replace(PLACEHOLDER_PROJECT, projectRoot)
            .replace(PLACEHOLDER_BRIDGE, bridgeDirectoryPath.orEmpty())

        return runCatching {
            val cmd = if (SystemInfo.isWindows) {
                GeneralCommandLine("cmd", "/c", substituted)
            } else {
                GeneralCommandLine("sh", "-lc", substituted)
            }
            val workDir = projectRoot.takeIf { it.isNotBlank() }?.let { File(it) }
            if (workDir != null && workDir.exists() && workDir.isDirectory) {
                cmd.withWorkDirectory(workDir)
            }
            val handler = CapturingProcessHandler(cmd)
            val indicator = ProgressManager.getInstance().progressIndicator
            val output = if (indicator == null) handler.runProcess(300_000)
                else handler.runProcessWithProgressIndicator(indicator, 300_000)
            indicator?.checkCanceled()
            if (output.isTimeout) {
                DreamShaderBridgeCommandResult(false, DreamShaderBundle.message("bridge.command.timeout"), null)
            } else if (output.exitCode == 0) {
                DreamShaderBridgeCommandResult(
                    true,
                    output.stdout.trim().ifBlank { DreamShaderBundle.message("bridge.command.successDefault") },
                    output.exitCode
                )
            } else {
                val stderr = output.stderr.trim()
                val stdout = output.stdout.trim()
                DreamShaderBridgeCommandResult(
                    false,
                    stderr.ifBlank { stdout.ifBlank { DreamShaderBundle.message("bridge.command.failedDefault") } },
                    output.exitCode
                )
            }
        }.getOrElse {
            if (it is ProcessCanceledException) throw it
            DreamShaderBridgeCommandResult(
                false,
                it.message ?: DreamShaderBundle.message("bridge.command.executeFailed"),
                null
            )
        }
    }
}
