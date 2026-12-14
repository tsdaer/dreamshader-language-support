package com.github.tsdaer.dreamshaderlanguagesupport.language.bridge

import com.github.tsdaer.dreamshaderlanguagesupport.language.preview.DreamShaderPreviewListener
import com.intellij.codeInsight.daemon.DaemonCodeAnalyzer
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.psi.PsiManager
import com.intellij.util.Alarm
import com.intellij.util.messages.Topic

internal fun interface BridgeRefreshListener {
    fun updated(snapshot: DreamShaderBridgeDiagnosticsSnapshot, status: DreamShaderBridgeStatus.Liveness)

    companion object {
        val TOPIC = Topic.create("DreamShader Bridge refresh", BridgeRefreshListener::class.java)
    }
}

/** Read off the UI thread, then publish a single snapshot to the status bar, tool window and daemon. */
@Service(Service.Level.PROJECT)
internal class DreamShaderBridgeRefresh(private val project: Project) {
    private val repository = project.getService(DreamShaderBridgeDiagnosticsRepository::class.java)
    private var published = repository.getSnapshot()
    private var revisions: BridgeRevisions? = null
    private var lastStatus: DreamShaderBridgeStatus.Liveness? = null

    fun currentStatus() = lastStatus ?: DreamShaderBridgeStatus.Liveness(false, false, null)

    fun request(
        file: VirtualFile?, force: Boolean = true, legacyEvent: Boolean = false, previewEvent: Boolean = false,
        done: (DreamShaderBridgeDiagnosticsSnapshot) -> Unit = {}
    ) {
        val app = ApplicationManager.getApplication()
        if (app.isUnitTestMode) {
            done(repository.refresh(file, force))
            return
        }
        app.executeOnPooledThread {
            if (project.isDisposed) return@executeOnPooledThread
            val snapshot = repository.refresh(file, force)
            val layout = DreamShaderBridgePathResolver.layout(project, file)
            val versions = layout?.database?.let { project.getService(DreamShaderBridgeStore::class.java).revisions(it) }
            val status = DreamShaderBridgeStatus.resolveLiveness(layout?.directory)
            app.invokeLater {
                if (project.isDisposed) return@invokeLater
                if (snapshot === repository.getSnapshot()) {
                    publish(snapshot, status, versions, legacyEvent, previewEvent)
                }
                done(repository.getSnapshot())
            }
        }
    }

    private fun publish(
        snapshot: DreamShaderBridgeDiagnosticsSnapshot, status: DreamShaderBridgeStatus.Liveness,
        next: BridgeRevisions?, legacyEvent: Boolean, previewEvent: Boolean
    ) {
        val previous = published
        val changedRoot = revisions?.path != next?.path
        val documentsChanged = legacyEvent || changedRoot || revisions?.manifests != next?.manifests
        val previewChanged = previewEvent || changedRoot || revisions?.documents != next?.documents
        val symbolsChanged = documentsChanged || revisions?.index != next?.index
        val statusChanged = lastStatus?.alive != status.alive || lastStatus?.status?.pluginVersion != status.status?.pluginVersion
        published = snapshot
        revisions = next
        lastStatus = status
        if (documentsChanged) project.getService(DreamShaderBridgeSettingsRepository::class.java).invalidate()
        if (symbolsChanged || previous !== snapshot) {
            val psiManager = PsiManager.getInstance(project)
            val daemon = DaemonCodeAnalyzer.getInstance(project)
            for (file in FileEditorManager.getInstance(project).openFiles) {
                if (file.extension?.lowercase() !in SOURCE_EXTENSIONS) continue
                if (!symbolsChanged && previous.forPath(file.path) == snapshot.forPath(file.path)) continue
                psiManager.findFile(file)?.let { daemon.restart(it, "DreamShader Bridge data changed") }
            }
        }
        if (previous !== snapshot || statusChanged) {
            project.messageBus.syncPublisher(BridgeRefreshListener.TOPIC).updated(snapshot, status)
        }
        if (previewChanged) {
            project.messageBus.syncPublisher(DreamShaderPreviewListener.TOPIC).previewBridgeChanged()
        }
    }

    companion object {
        val SOURCE_EXTENSIONS = setOf("dsm", "dsf", "dsh", "dss", "dsi")
    }
}

internal class DreamShaderBridgeFileWatcher : ProjectActivity {
    override suspend fun execute(project: Project) {
        val app = ApplicationManager.getApplication()
        if (project.isDisposed || app.isUnitTestMode) return
        val service = project.getService(DreamShaderBridgeRefresh::class.java)
        val alarm = Alarm(Alarm.ThreadToUse.SWING_THREAD, project)
        val poll = Alarm(Alarm.ThreadToUse.SWING_THREAD, project)
        val pending = mutableSetOf<String>()
        project.messageBus.connect().subscribe(VirtualFileManager.VFS_CHANGES, object : BulkFileListener {
            override fun after(events: List<VFileEvent>) {
                if (project.isDisposed) return
                val changes = events.asSequence().map { it.path }.filter(DreamShaderBridgeEventFilter::isBridgeFileEvent)
                if (!pending.addAll(changes)) return
                alarm.cancelAllRequests()
                alarm.addRequest({
                    val legacy = pending.any { it.endsWith(".json") && !it.endsWith("status.json") &&
                        !it.endsWith("diagnostics.json") && !it.endsWith("preview.json") }
                    val preview = pending.any { it.endsWith("preview.json") || it.endsWith(".png", true) }
                    pending.clear()
                    service.request(FileEditorManager.getInstance(project).selectedFiles.firstOrNull(),
                        legacyEvent = legacy, previewEvent = preview)
                }, 250)
            }
        })

        // Unreal's Intermediate directory is often excluded from project VFS events.
        fun check() {
            if (project.isDisposed) return
            val active = FileEditorManager.getInstance(project).selectedFiles.firstOrNull()
                ?.takeIf { it.extension?.lowercase() in DreamShaderBridgeRefresh.SOURCE_EXTENSIONS }
            service.request(active, force = false) {
                if (!project.isDisposed) poll.addRequest(::check, 3000)
            }
        }
        app.invokeLater { check() }
    }
}
