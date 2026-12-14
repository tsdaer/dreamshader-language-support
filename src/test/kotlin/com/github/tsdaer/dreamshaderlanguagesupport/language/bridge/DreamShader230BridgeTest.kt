package com.github.tsdaer.dreamshaderlanguagesupport.language.bridge

import com.github.tsdaer.dreamshaderlanguagesupport.language.editor.DreamShaderMaterialExpressionManifest
import com.github.tsdaer.dreamshaderlanguagesupport.language.packages.DreamShaderImportResolver
import com.github.tsdaer.dreamshaderlanguagesupport.language.packages.DreamShaderPackageManager
import com.github.tsdaer.dreamshaderlanguagesupport.language.preview.DreamShaderMaterialPreviewPanel
import com.github.tsdaer.dreamshaderlanguagesupport.language.preview.DreamShaderPreviewRequestWriter
import com.github.tsdaer.dreamshaderlanguagesupport.language.preview.DreamShaderPreviewResultReader
import com.github.tsdaer.dreamshaderlanguagesupport.language.settings.DreamShaderProjectSettings
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import java.io.File
import java.nio.file.Files
import java.sql.Connection
import java.sql.DriverManager

class DreamShader230BridgeTest : BasePlatformTestCase() {
    private lateinit var root: File
    private lateinit var original: DreamShaderProjectSettings.State
    private val settings get() = project.getService(DreamShaderProjectSettings::class.java)
    private val db get() = File(root, DreamShaderLayout.DATABASE)

    override fun setUp() {
        super.setUp()
        original = settings.state
        root = Files.createTempDirectory("DreamShader 2.3 ").toFile()
        settings.loadState(DreamShaderProjectSettings.State(projectRoot = root.invariantSeparatorsPath))
    }

    override fun tearDown() {
        try {
            settings.loadState(original)
            root.deleteRecursively()
        } finally {
            super.tearDown()
        }
    }

    private fun create(path: String, body: String = ""): File = File(root, path).apply {
        parentFile.mkdirs()
        writeText(body)
    }

    private fun source(path: String): VirtualFile =
        requireNotNull(LocalFileSystem.getInstance().refreshAndFindFileByIoFile(create(path)))

    private fun withDatabase(block: (Connection) -> Unit) {
        db.parentFile.mkdirs()
        DriverManager.getConnection("jdbc:sqlite:" + db.path).use { writer ->
            writer.createStatement().use { sql ->
                sql.execute("PRAGMA journal_mode=WAL")
                sql.execute("CREATE TABLE meta(key TEXT PRIMARY KEY, value TEXT NOT NULL)")
                sql.execute("INSERT INTO meta VALUES ('schema','1'),('diagnostics_revision','1'),('documents_revision','1'),('index_revision','1')")
                sql.execute("CREATE TABLE diagnostics(path TEXT PRIMARY KEY, json TEXT NOT NULL, updated_at_utc TEXT NOT NULL)")
                sql.execute("CREATE TABLE documents(name TEXT PRIMARY KEY, json TEXT NOT NULL, updated_utc TEXT NOT NULL)")
                sql.execute("CREATE TABLE source_index(root TEXT, path TEXT, json TEXT, updated_utc TEXT, PRIMARY KEY(root,path)) WITHOUT ROWID")
            }
            block(writer)
        }
    }

    fun testProjectAndPluginChooseOneSourceRootEach() {
        assertEquals("DreamSource/Shader", DreamShaderLayout.source(project))
        val old = source("DShader/Lib.dsh")
        assertEquals("DShader", DreamShaderLayout.source(project))
        val modern = source("DreamSource/Shader/Lib.dsh")
        val plugin = source("Plugins/Extra/DreamSource/Shader/Extra.dsh")
        source("Plugins/Extra/DShader/Obsolete.dsh")
        val legacy = source("Plugins/Older/DShader/Other.dsh")
        val use = source("DreamSource/Shader/Sub/Use.dss")
        fun resolve(path: String) = DreamShaderImportResolver.resolveImport(root.invariantSeparatorsPath, use.parent, path)
        assertEquals(modern, resolve("Lib"))
        assertEquals(plugin, resolve("/Extra"))
        assertEquals(legacy, resolve("/Other"))
        assertNull(resolve("/Obsolete"))
        assertEquals(File(root, "DreamSource/Shader/Packages").toPath(), DreamShaderPackageManager(project).openPackagesFolder())
        settings.state.sourceDirectory = "DShader"
        assertEquals(old.parent.name, DreamShaderLayout.source(project))
    }

    fun testConfigPriorityAndLegacyFallback() {
        create("Config/DefaultEngine.ini", "[/Script/DreamShader.DreamShaderSettings]\nSourceDirectory=(Path=\"OldCustom\")")
        assertEquals("OldCustom", DreamShaderLayout.source(project))
        create("Config/DefaultDreamSource.ini", """
            [Other]
            SourceDirectory=(Path="IgnoreMe")
            [/Script/DreamShader.DreamShaderSourceSettings]
            SourceDirectory=(Path="Shader/Custom")
        """.trimIndent())
        assertEquals("Shader/Custom", DreamShaderLayout.source(project))
        create("DShader/Main.dss")
        assertEquals("DShader", DreamShaderLayout.source(project))
        create("Shader/Custom/Main.dss")
        assertEquals("Shader/Custom", DreamShaderLayout.source(project))
    }

    fun testWalFileIsolationAndAuthoritativeClear() {
        val a = source("DShader/A/M.dss")
        val b = source("DShader/B/M.dss")
        create("Saved/DreamShader/Bridge/diagnostics.json", """[{"path":"$a","message":"stale"}]""")
        val repo = project.getService(DreamShaderBridgeDiagnosticsRepository::class.java)
        withDatabase { writer ->
            writer.prepareStatement("INSERT INTO diagnostics VALUES (?, ?, '')").use {
                for ((path, severity) in listOf(a.path to "info", b.path to "warning")) {
                    it.setString(1, path)
                    it.setString(2, """{"path":"$path","diagnostics":[{"message":"$severity","severity":"$severity","line":3}]}""")
                    it.executeUpdate()
                }
            }
            val reader = requireNotNull(DreamShaderBridgeDatabaseConnection.connect(db.path))
            reader.use { assertTrue(it.isReadOnly) }
            assertEquals(1, DreamShaderBridgeDatabaseReader.readDiagnostics(db.path, a.path).size)
            val first = repo.refresh(a)
            assertEquals(db.invariantSeparatorsPath, first.loadedFromPath)
            assertEquals(0, first.errors)
            assertEquals(1, first.warnings)
            assertEquals(BridgeSeverity.INFO, repo.diagnosticsForFile(a).single().level)
            assertEquals("warning", first.atLine(b.path, 3)?.message)
            writer.createStatement().use {
                it.execute("UPDATE meta SET value='2' WHERE key='index_revision'")
                assertSame(first, repo.refresh(b))
                it.execute("DELETE FROM diagnostics")
                it.execute("UPDATE meta SET value='2' WHERE key='diagnostics_revision'")
            }
            assertTrue(repo.refresh(a).diagnostics.isEmpty())
            assertTrue(repo.diagnosticsForFile(b).isEmpty())
        }
    }

    fun testDocumentsSourceKeysAndPreview() {
        val material = source("DreamSource/Shader/M.dss")
        val plugin = source("Plugins/Extra/DreamSource/Shader/M.dss")
        val child = source("DreamSource/Shader/Child.dsi")
        assertTrue(DreamShaderMaterialPreviewPanel.isPreviewFile(material))
        assertTrue(DreamShaderMaterialPreviewPanel.isPreviewFile(child))
        withDatabase { writer ->
            writer.prepareStatement("INSERT INTO documents VALUES (?, ?, '')").use {
                val docs = mapOf(
                    "builtin-catalog" to """{"schema":"dreamshader-builtin-catalog","version":1,"expressions":[{"className":"MaterialExpressionCustom230","shortName":"Custom230"}]}""",
                    "substrate-builtins" to """{"builtins":[{"name":"Slab230"}]}""",
                    "settings" to """{"mappings":{"BlendMode":[{"alias":"Blend230","value":5}]}}""",
                    "preview" to """{"sourceFile":"${material.path}","status":"ready","imagePath":"Preview/M.png"}"""
                )
                for ((key, json) in docs) {
                    it.setString(1, key)
                    it.setString(2, json)
                    it.executeUpdate()
                }
            }
            writer.prepareStatement("INSERT INTO source_index VALUES (?, 'M.dss', ?, '')").use {
                for (key in listOf("Project", "Extra")) {
                    it.setString(1, key)
                    it.setString(2, """{"schema":"dreamshader-symbol-index","version":1,"declarations":[{"name":"$key"}]}""")
                    it.executeUpdate()
                }
            }
            val index = project.getService(DreamShaderSymbolIndexRepository::class.java)
            assertEquals("Project", index.indexForSource(material).data?.declarations?.single()?.name)
            assertEquals("Extra", index.indexForSource(plugin).data?.declarations?.single()?.name)
            val names = DreamShaderMaterialExpressionManifest.catalogEntries(project, null).map { it.ueName }
            assertTrue("Custom230" in names && "Slab230" in names)
            val mappings = project.getService(DreamShaderBridgeSettingsRepository::class.java)
            assertEquals(5, mappings.mappingForValue("BlendMode", "Blend230")?.value)
            settings.state.projectRoot = File(root, "OtherProject").invariantSeparatorsPath
            assertNull(mappings.mappingForValue("BlendMode", "Blend230"))
            assertTrue(mappings.keysContainingAlias("Blend230").isEmpty())
            settings.state.projectRoot = root.invariantSeparatorsPath
            assertEquals(5, mappings.mappingForValue("BlendMode", "Blend230")?.value)
            val preview = DreamShaderPreviewResultReader().readPreviewResult(project, material.path)
            assertEquals(File(root, "Intermediate/DreamSource/Shader/Preview/M.png").invariantSeparatorsPath, preview?.imagePath)
            val request = DreamShaderPreviewRequestWriter().writePreviewMaterialRequest(project, child.path, "sphere", "test")
            assertEquals(File(root, "Intermediate/DreamSource/Shader/Bridge/Requests").toPath(), request?.parent)
        }
    }

    fun testPreviewOnlyChangePreservesAnalysisCaches() {
        withDatabase { writer ->
            val store = project.getService(DreamShaderBridgeStore::class.java)
            val repo = project.getService(DreamShaderBridgeDiagnosticsRepository::class.java)
            writer.createStatement().use { sql ->
                sql.execute("INSERT INTO documents VALUES ('settings','{}','t0')")
                val first = requireNotNull(store.revisions(db.path))
                val diagnostics = repo.refresh(null)
                sql.execute("INSERT INTO documents VALUES ('preview','{}','t1')")
                sql.execute("UPDATE meta SET value='2' WHERE key='documents_revision'")
                val preview = requireNotNull(store.revisions(db.path, true))
                assertFalse(first.documents == preview.documents)
                assertEquals(first.manifests, preview.manifests)
                assertSame(diagnostics, repo.refresh(null))
                sql.execute("UPDATE documents SET updated_utc='t2' WHERE name='settings'")
                sql.execute("UPDATE meta SET value='3' WHERE key='documents_revision'")
                assertFalse(preview.manifests == store.revisions(db.path, true)?.manifests)
            }
        }
    }

    fun testMissingDatabaseDoesNotGetCreatedAndLegacyDirectoryIsNotReused() {
        source("DShader/Main.dss")
        create("Saved/DreamShader/Bridge/status.json", "{}")
        val bridge = File(root, "Intermediate/DreamSource/Shader/Bridge")
        bridge.mkdirs()
        val layout = requireNotNull(DreamShaderBridgePathResolver.layout(project, null))
        assertEquals(bridge.invariantSeparatorsPath, layout.directory)
        assertFalse(DreamShaderBridgeStatus.resolveLiveness(layout.directory).alive)
        assertTrue(project.getService(DreamShaderBridgeDiagnosticsRepository::class.java).refresh(null).diagnostics.isEmpty())
        assertFalse(db.exists())
    }
}
