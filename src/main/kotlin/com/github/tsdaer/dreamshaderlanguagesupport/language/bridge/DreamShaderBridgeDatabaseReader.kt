package com.github.tsdaer.dreamshaderlanguagesupport.language.bridge

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.contentOrNull

internal object DreamShaderBridgeDatabaseReader {

    private val jsonParser = Json { ignoreUnknownKeys = true }

    fun readDiagnostics(
        dbPath: String?,
        sourceFileFilter: String? = null
    ): List<DreamShaderBridgeDiagnostic> {
        if (dbPath.isNullOrBlank()) return emptyList()
        return queryDiagnostics(dbPath, sourceFileFilter).orEmpty()
    }

    // null means read failure. A successful empty result clears previous diagnostics.
    fun queryDiagnostics(dbPath: String, sourceFileFilter: String? = null): List<DreamShaderBridgeDiagnostic>? =
        readBridgeDatabase(dbPath) { connection ->
            val sql = "SELECT path, json FROM diagnostics" + if (sourceFileFilter == null) "" else " WHERE path = ?"
            connection.prepareStatement(sql).use { statement ->
                if (sourceFileFilter != null) statement.setString(1, sourceFileFilter.replace('\\', '/'))
                statement.executeQuery().use { rows ->
                    buildList {
                        while (rows.next()) {
                            val json = rows.getString(2) ?: continue
                            addAll(parseDiagnosticsFromJson(json, rows.getString(1)))
                        }
                    }
                }
            }
        }

    private fun parseDiagnosticsFromJson(rawJson: String, rowPath: String): List<DreamShaderBridgeDiagnostic> {
        return try {
            val element = jsonParser.parseToJsonElement(rawJson)
            val filePath = element.jsonObject["path"]?.jsonPrimitive?.contentOrNull ?: rowPath
            element.jsonObject["diagnostics"]?.jsonArray
                ?.mapNotNull { parseDiagnostic(it, filePath) }
                .orEmpty()
        } catch (_: Exception) { emptyList() }
    }

    private fun parseDiagnostic(element: JsonElement, fallbackPath: String): DreamShaderBridgeDiagnostic? {
        val obj = element.jsonObject
        val message = obj["message"]?.jsonPrimitive?.contentOrNull ?: return null
        return DreamShaderBridgeDiagnostic(
            sourcePath = obj["path"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: fallbackPath,
            line = obj["line"]?.jsonPrimitive?.intOrNull ?: 1,
            column = obj["column"]?.jsonPrimitive?.intOrNull ?: 1,
            severity = obj["severity"]?.jsonPrimitive?.contentOrNull ?: "error",
            message = message,
            code = obj["code"]?.jsonPrimitive?.contentOrNull,
            stage = obj["stage"]?.jsonPrimitive?.contentOrNull,
            detail = obj["detail"]?.jsonPrimitive?.contentOrNull,
            assetPath = obj["assetPath"]?.jsonPrimitive?.contentOrNull,
            source = obj["source"]?.jsonPrimitive?.contentOrNull,
            shaderPlatform = obj["shaderPlatform"]?.jsonPrimitive?.contentOrNull,
            qualityLevel = obj["qualityLevel"]?.jsonPrimitive?.contentOrNull
        )
    }
}
