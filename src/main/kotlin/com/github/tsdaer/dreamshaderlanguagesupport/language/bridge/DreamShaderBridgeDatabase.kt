package com.github.tsdaer.dreamshaderlanguagesupport.language.bridge

import com.intellij.openapi.components.Service
import com.intellij.openapi.diagnostic.Logger
import java.io.File
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import java.util.Properties

internal object DreamShaderBridgeDatabaseConnection {
    private val logger = Logger.getInstance(DreamShaderBridgeDatabaseConnection::class.java)
    private var driverLoaded = false

    private fun ensureDriver() {
        if (driverLoaded) return
        try {
            Class.forName("org.sqlite.JDBC")
            driverLoaded = true
        } catch (e: Exception) {
            logger.warn("Failed to load SQLite JDBC driver", e)
        }
    }

    fun connect(dbPath: String): Connection? {
        if (!File(dbPath).isFile) return null
        val normalizedPath = dbPath.replace('\\', '/')
        ensureDriver()
        return try {
            DriverManager.getConnection("jdbc:sqlite:$normalizedPath", Properties().apply {
                setProperty("open_mode", "1") // SQLITE_OPEN_READONLY, including uncheckpointed WAL commits
                setProperty("busy_timeout", "150")
            })
        } catch (e: Exception) {
            logger.warn("Failed to open SQLite database: $normalizedPath", e)
            null
        }
    }

    fun disconnect(conn: Connection?) {
        try { conn?.close() } catch (e: Exception) {
            logger.warn("Failed to close SQLite connection", e)
        }
    }
}

/** The editor owns the database. Never create, migrate or write tables from Rider. */
internal inline fun <T> readBridgeDatabase(path: String, query: (Connection) -> T): T? =
    try {
        DreamShaderBridgeDatabaseConnection.connect(path)?.use(query)
    } catch (_: SQLException) {
        null // A writer may be replacing the schema. Retry on the next refresh.
    }

internal data class BridgeRevisions(
    val path: String, val diagnostics: String, val documents: String, val index: String,
    val manifests: String
)

@Service(Service.Level.PROJECT)
internal class DreamShaderBridgeStore {
    private var lastStamp: String? = null
    private var last: BridgeRevisions? = null

    @Synchronized
    fun revisions(path: String, force: Boolean = false): BridgeRevisions? {
        val file = File(path)
        val wal = File("$path-wal")
        val stamp = "$path:" + file.lastModified() + ":" + file.length() + ":" + wal.lastModified() + ":" + wal.length()
        if (!force && stamp == lastStamp) return last
        val meta = DreamShaderBridgeMetaReader.readMeta(path)
        if (meta.isEmpty() || (meta["schema"] ?: "1") != "1") {
            lastStamp = null
            return null
        }
        fun part(name: String) = meta[name + "_revision"] ?: "0"
        val documents = part("documents")
        // Preview frames share documents_revision with node catalogs. Only invalidate analysis
        // when a non-preview document has actually been replaced.
        val previous = last?.takeIf { it.path == path && it.documents == documents }
        val manifests = previous?.manifests ?: readBridgeDatabase(path) { connection ->
            connection.createStatement().use { stmt ->
                stmt.executeQuery("SELECT name, updated_utc FROM documents WHERE name <> 'preview' ORDER BY name").use { rows ->
                    buildString {
                        while (rows.next()) {
                            append(rows.getString(1)).append('=')
                            append(rows.getString(2).ifBlank { documents }).append('|')
                        }
                    }
                }
            }
        } ?: documents
        val revisions = BridgeRevisions(path, part("diagnostics"), documents, part("index"), manifests)
        lastStamp = stamp
        last = revisions
        return revisions
    }

    fun document(path: String, name: String): String? = readBridgeDatabase(path) { connection ->
        connection.prepareStatement("SELECT json FROM documents WHERE name = ?").use { statement ->
            statement.setString(1, name)
            statement.executeQuery().use { if (it.next()) it.getString(1) else null }
        }
    }

    fun sourceIndex(path: String, root: String, relative: String): String? = readBridgeDatabase(path) { connection ->
        connection.prepareStatement("SELECT json FROM source_index WHERE root = ? AND path = ?").use { statement ->
            statement.setString(1, root)
            statement.setString(2, relative)
            statement.executeQuery().use { if (it.next()) it.getString(1) else null }
        }
    }
}
