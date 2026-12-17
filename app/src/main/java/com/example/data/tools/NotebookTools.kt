package com.example.data.tools

import com.example.domain.engine.ExecutionBackendRouter
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.nio.charset.StandardCharsets

/**
 * Real Jupyter `.ipynb` (NBFormat v4) cell editor and Python execution manager (T38).
 * Reads, creates, edits, adds, deletes, and executes notebook cells through [ExecutionBackendRouter],
 * writing real stdout/stderr outputs and execution_count back into the versioned workspace file.
 */
object NotebookTools {

    private val prettyJson = Json {
        ignoreUnknownKeys = true
        isLenient = true
        prettyPrint = true
    }

    suspend fun handleNotebookEdit(
        projectId: String,
        taskId: String?,
        employeeId: String,
        workspaceManager: WorkspaceManager,
        executionBackendRouter: ExecutionBackendRouter?,
        path: String,
        operation: String,
        cellIndex: Int? = null,
        cellType: String = "code",
        source: String = ""
    ): Result<String> = runCatching {
        val cleanPath = path.trim().let { if (it.endsWith(".ipynb", ignoreCase = true)) it else "$it.ipynb" }
        val op = operation.trim().lowercase().ifBlank { "read" }

        if (op == "create") {
            val initialCells = if (source.isNotBlank()) {
                listOf(newCellJson(cellType, source))
            } else {
                emptyList()
            }
            val nb = buildNotebookJson(initialCells)
            val saved = workspaceManager.writeFile(
                projectId = projectId,
                taskId = taskId,
                relativePath = cleanPath,
                mime = "application/x-ipynb+json",
                bytes = prettyJson.encodeToString(JsonObject.serializer(), nb).toByteArray(StandardCharsets.UTF_8),
                createdBy = employeeId,
                validateOutput = true
            ).getOrThrow()
            return@runCatching "Created notebook '${saved.path}' (v${saved.version}) with ${initialCells.size} cell(s)."
        }

        val existingBytes = workspaceManager.readFileBytes(projectId, cleanPath).getOrElse {
            if (op == "add_cell" || op == "edit_cell") {
                val nb = buildNotebookJson(emptyList())
                prettyJson.encodeToString(JsonObject.serializer(), nb).toByteArray(StandardCharsets.UTF_8)
            } else {
                throw it
            }
        }
        val root = prettyJson.parseToJsonElement(String(existingBytes, StandardCharsets.UTF_8)).jsonObject
        val cells = root["cells"]?.jsonArray?.map { it.jsonObject }?.toMutableList() ?: mutableListOf()

        when (op) {
            "read" -> {
                if (cells.isEmpty()) return@runCatching "Notebook '$cleanPath' has 0 cells."
                return@runCatching buildString {
                    appendLine("Notebook: $cleanPath (${cells.size} cells)")
                    cells.forEachIndexed { idx, cell ->
                        val cType = cell["cell_type"]?.jsonPrimitive?.content ?: "code"
                        val execCount = cell["execution_count"]?.jsonPrimitive?.intOrNull
                        val srcText = extractSourceText(cell["source"])
                        appendLine("--- Cell [$idx] ($cType${if (execCount != null) ", In[$execCount]" else ""}) ---")
                        appendLine(srcText)
                        val outputs = cell["outputs"]?.jsonArray.orEmpty()
                        if (outputs.isNotEmpty()) {
                            appendLine("[Outputs: ${outputs.size}]")
                            outputs.forEach { outEl ->
                                val outObj = outEl.jsonObject
                                val textVal = extractSourceText(outObj["text"])
                                if (textVal.isNotBlank()) appendLine(textVal.trimEnd())
                                val ename = outObj["ename"]?.jsonPrimitive?.content
                                val evalue = outObj["evalue"]?.jsonPrimitive?.content
                                if (!ename.isNullOrBlank()) appendLine("$ename: ${evalue.orEmpty()}")
                            }
                        }
                    }
                }.trim()
            }

            "add_cell" -> {
                val newCell = newCellJson(cellType, source)
                val insertAt = cellIndex?.coerceIn(0, cells.size) ?: cells.size
                cells.add(insertAt, newCell)
                val updated = updateNotebookCells(root, cells)
                val saved = saveNotebook(projectId, taskId, employeeId, cleanPath, updated, workspaceManager)
                "Added $cellType cell at index $insertAt in '${saved.path}' (v${saved.version}, total ${cells.size} cells)."
            }

            "edit_cell" -> {
                val targetIdx = cellIndex ?: 0
                require(targetIdx in cells.indices) { "Cell index $targetIdx out of bounds (0..${cells.lastIndex})." }
                val old = cells[targetIdx]
                val effectiveType = cellType.ifBlank { old["cell_type"]?.jsonPrimitive?.content ?: "code" }
                val edited = JsonObject(
                    old.toMutableMap().apply {
                        put("cell_type", JsonPrimitive(effectiveType))
                        put("source", sourceToJsonArray(source))
                    }
                )
                cells[targetIdx] = edited
                val updated = updateNotebookCells(root, cells)
                val saved = saveNotebook(projectId, taskId, employeeId, cleanPath, updated, workspaceManager)
                "Edited cell [$targetIdx] in '${saved.path}' (v${saved.version})."
            }

            "delete_cell" -> {
                val targetIdx = cellIndex ?: throw IllegalArgumentException("Missing 'cell_index' for delete_cell.")
                require(targetIdx in cells.indices) { "Cell index $targetIdx out of bounds (0..${cells.lastIndex})." }
                cells.removeAt(targetIdx)
                val updated = updateNotebookCells(root, cells)
                val saved = saveNotebook(projectId, taskId, employeeId, cleanPath, updated, workspaceManager)
                "Deleted cell [$targetIdx] from '${saved.path}' (v${saved.version}, remaining ${cells.size} cells)."
            }

            "execute" -> {
                val router = executionBackendRouter
                    ?: throw IllegalStateException("ExecutionBackendRouter is required to execute notebook cells.")
                val workdir = workspaceManager.getProjectRoot(projectId)
                val indicesToRun = if (cellIndex != null) {
                    require(cellIndex in cells.indices) { "Cell index $cellIndex out of bounds." }
                    listOf(cellIndex)
                } else {
                    cells.indices.filter {
                        (cells[it]["cell_type"]?.jsonPrimitive?.content ?: "code") == "code"
                    }
                }
                if (indicesToRun.isEmpty()) {
                    return@runCatching "No code cells found to execute in '$cleanPath'."
                }

                // Combine preceding code context if executing a single cell or sequence cleanly
                val executedSummaries = mutableListOf<String>()
                var execCounter = cells.mapNotNull { it["execution_count"]?.jsonPrimitive?.intOrNull }.maxOrNull() ?: 0
                val cumulativeScript = StringBuilder()

                for (i in 0..indicesToRun.max()) {
                    val cell = cells[i]
                    val cType = cell["cell_type"]?.jsonPrimitive?.content ?: "code"
                    if (cType != "code") continue
                    val codeText = extractSourceText(cell["source"])
                    if (i in indicesToRun) {
                        val combined = buildString {
                            if (cumulativeScript.isNotEmpty()) {
                                appendLine(cumulativeScript.toString())
                            }
                            appendLine("print('__AI_COMP_CELL_START__')")
                            appendLine(codeText)
                        }
                        val escaped = combined.replace("'", "'\"'\"'")
                        val cmd = "python3 -c '$escaped'"
                        val res = router.exec(cmd, workdir, timeoutMs = 60_000L)
                        val marker = "__AI_COMP_CELL_START__\n"
                        val cellStdout = if (res.stdout.contains(marker)) {
                            res.stdout.substringAfter(marker)
                        } else {
                            res.stdout
                        }
                        execCounter++
                        val newOutputs = buildJsonArray {
                            if (cellStdout.isNotEmpty()) {
                                add(buildJsonObject {
                                    put("output_type", "stream")
                                    put("name", "stdout")
                                    put("text", sourceToJsonArray(cellStdout))
                                })
                            }
                            if (res.stderr.isNotBlank()) {
                                add(buildJsonObject {
                                    put("output_type", if (res.exitCode == 0) "stream" else "error")
                                    if (res.exitCode == 0) {
                                        put("name", "stderr")
                                        put("text", sourceToJsonArray(res.stderr))
                                    } else {
                                        put("ename", "ExecutionError")
                                        put("evalue", "exitCode=${res.exitCode}")
                                        put("traceback", sourceToJsonArray(res.stderr))
                                    }
                                })
                            }
                        }
                        cells[i] = JsonObject(
                            cell.toMutableMap().apply {
                                put("execution_count", JsonPrimitive(execCounter))
                                put("outputs", newOutputs)
                            }
                        )
                        executedSummaries.add(
                            "Cell [$i] (exit=${res.exitCode}, backend=${res.backend.name}): ${cellStdout.ifBlank { res.stderr }.take(300)}"
                        )
                        if (res.exitCode != 0) {
                            break
                        }
                    }
                    cumulativeScript.appendLine(codeText)
                }

                val updated = updateNotebookCells(root, cells)
                val saved = saveNotebook(projectId, taskId, employeeId, cleanPath, updated, workspaceManager)
                buildString {
                    appendLine("Executed notebook '${saved.path}' (saved v${saved.version}):")
                    executedSummaries.forEach { appendLine("- $it") }
                }.trim()
            }

            else -> throw IllegalArgumentException("Unsupported notebook operation '$op'. Use create, read, add_cell, edit_cell, delete_cell, or execute.")
        }
    }

    private suspend fun saveNotebook(
        projectId: String,
        taskId: String?,
        employeeId: String,
        path: String,
        notebook: JsonObject,
        workspaceManager: WorkspaceManager
    ) = workspaceManager.writeFile(
        projectId = projectId,
        taskId = taskId,
        relativePath = path,
        mime = "application/x-ipynb+json",
        bytes = prettyJson.encodeToString(JsonObject.serializer(), notebook).toByteArray(StandardCharsets.UTF_8),
        createdBy = employeeId,
        validateOutput = true
    ).getOrThrow()

    private fun buildNotebookJson(cells: List<JsonObject>): JsonObject = buildJsonObject {
        put("nbformat", 4)
        put("nbformat_minor", 5)
        put("metadata", buildJsonObject {
            put("kernelspec", buildJsonObject {
                put("display_name", "Python 3")
                put("language", "python")
                put("name", "python3")
            })
            put("language_info", buildJsonObject {
                put("name", "python")
            })
        })
        put("cells", JsonArray(cells))
    }

    private fun updateNotebookCells(existingRoot: JsonObject, cells: List<JsonObject>): JsonObject {
        return JsonObject(
            existingRoot.toMutableMap().apply {
                if (!containsKey("nbformat")) put("nbformat", JsonPrimitive(4))
                if (!containsKey("nbformat_minor")) put("nbformat_minor", JsonPrimitive(5))
                if (!containsKey("metadata")) put("metadata", buildJsonObject { })
                put("cells", JsonArray(cells))
            }
        )
    }

    private fun newCellJson(cellType: String, source: String): JsonObject {
        val normType = if (cellType.equals("markdown", ignoreCase = true)) "markdown" else "code"
        return buildJsonObject {
            put("cell_type", normType)
            put("metadata", buildJsonObject { })
            put("source", sourceToJsonArray(source))
            if (normType == "code") {
                put("execution_count", kotlinx.serialization.json.JsonNull)
                put("outputs", buildJsonArray { })
            }
        }
    }

    private fun sourceToJsonArray(source: String): JsonArray {
        if (source.isEmpty()) return buildJsonArray { }
        val lines = source.split('\n')
        return buildJsonArray {
            lines.forEachIndexed { idx, line ->
                val suffix = if (idx < lines.lastIndex) "\n" else ""
                add(JsonPrimitive(line + suffix))
            }
        }
    }

    private fun extractSourceText(el: JsonElement?): String {
        return when (el) {
            is JsonArray -> el.joinToString("") { it.jsonPrimitive.content }
            is JsonPrimitive -> el.content
            else -> ""
        }
    }
}
