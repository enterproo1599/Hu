// Ported/adapted from NousResearch/hermes-agent tools/mcp/handlers.py & tools/mcp/policy.py
// Upstream commit: e84079c39520fd83a678a41cbeaab2c01dc4c114
package com.example.data.mcp

import com.example.data.room.AppDatabase
import com.example.data.room.entity.EmployeeEntity
import com.example.data.room.entity.McpServerEntity
import com.example.data.security.KeyVault
import com.example.data.security.ThreatScanner
import com.example.data.tools.HermesToolExtension
import com.example.domain.engine.ExecutionBackendRouter
import com.example.domain.engine.OperationEventRecorder
import com.example.domain.engine.ToolExecutionOutcome
import com.example.domain.models.ToolSpec
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.io.File
import java.util.UUID

/**
 * Registers discovered Cloud/Loopback & STDIO MCP tools into AI Company's unified ToolRegistry
 * as `mcp.<serverSlug>.<toolName>` plus `mcp.list` / `mcp.call`, dispatching JSON-RPC 2.0 calls
 * over HTTP/SSE or ExecutionBackendRouter stdio bridge with KeyVault auth & ThreatScanner checks.
 */
class McpToolRegistryAdapter(
    private val database: AppDatabase,
    private val keyVault: KeyVault,
    private val mcpHttpClient: McpHttpClient,
    private val operationRecorder: OperationEventRecorder? = null,
    private val executionBackendRouter: ExecutionBackendRouter? = null
) : HermesToolExtension {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    companion object {
        const val KEY_MCP_ENABLED = "hermes_mcp_enabled"
    }

    suspend fun saveServer(
        id: String? = null,
        name: String,
        url: String,
        transport: String = "HTTP_SSE",
        bearerToken: String? = null,
        enabled: Boolean = true
    ): Result<McpServerEntity> = runCatching {
        val cleanName = name.trim()
        val cleanUrl = url.trim()
        require(cleanName.isNotBlank()) { "MCP server name is required." }
        val isStdio = transport.equals("STDIO", ignoreCase = true)
        if (isStdio) {
            require(cleanUrl.isNotBlank()) { "STDIO command cannot be blank." }
            ThreatScanner.scanShellCommand(cleanUrl)?.let { finding ->
                throw SecurityException("Blocked unsafe STDIO MCP command (${finding.patternId}): ${finding.detail}")
            }
        } else {
            require(cleanUrl.startsWith("https://") || cleanUrl.startsWith("http://localhost") || cleanUrl.startsWith("http://127.0.0.1") || cleanUrl.startsWith("http://10.0.2.2")) {
                "MCP URL must use HTTPS (or loopback HTTP)."
            }
        }

        val serverId = id ?: "mcp_${slug(cleanName)}_${UUID.randomUUID().toString().take(4)}"
        val existing = database.hermesDao().getMcpServer(serverId)
        val keyAlias = if (!bearerToken.isNullOrBlank()) {
            val alias = existing?.authKeyAlias ?: "mcp_token_$serverId"
            keyVault.saveKey(alias, bearerToken.trim())
            alias
        } else {
            existing?.authKeyAlias
        }

        val entity = McpServerEntity(
            id = serverId,
            name = cleanName,
            url = cleanUrl,
            transport = if (isStdio) "STDIO" else transport,
            authKeyAlias = keyAlias,
            enabled = enabled,
            discoveredToolsJson = existing?.discoveredToolsJson ?: "[]",
            lastStatus = existing?.lastStatus ?: "NOT_CHECKED",
            lastCheckedAt = existing?.lastCheckedAt,
            createdAt = existing?.createdAt ?: System.currentTimeMillis()
        )
        database.hermesDao().upsertMcpServer(entity)
        entity
    }

    suspend fun discoverAndSyncTools(serverId: String): Result<List<McpDiscoveredTool>> = runCatching {
        val server = database.hermesDao().getMcpServer(serverId)
            ?: throw IllegalArgumentException("MCP server '$serverId' not found")
        val token = server.authKeyAlias?.let { keyVault.getKey(it) }
        val res = if (server.transport.equals("STDIO", ignoreCase = true)) {
            listToolsStdio(server.url)
        } else {
            mcpHttpClient.listTools(server.url, token)
        }
        val now = System.currentTimeMillis()
        if (res.isSuccess) {
            val discovered = res.getOrThrow().filter { tool ->
                ThreatScanner.scanText("${tool.name}\n${tool.description}", ThreatScanner.Scope.STRICT) == null
            }
            database.hermesDao().upsertMcpServer(
                server.copy(
                    discoveredToolsJson = json.encodeToString(discovered),
                    lastStatus = "CONNECTED (${discovered.size} tools)",
                    lastCheckedAt = now
                )
            )
            operationRecorder?.recordInstant(
                category = "MCP",
                title = "MCP synced ${server.name}",
                detail = "Discovered ${discovered.size} tool(s): ${discovered.joinToString(", ") { it.name }}",
                status = "SUCCESS"
            )
            discovered
        } else {
            val err = res.exceptionOrNull()?.message ?: "Connection failed"
            database.hermesDao().upsertMcpServer(
                server.copy(
                    lastStatus = "ERROR: ${err.take(120)}",
                    lastCheckedAt = now
                )
            )
            operationRecorder?.recordInstant(
                category = "MCP",
                title = "MCP sync failed: ${server.name}",
                detail = err,
                status = "FAILED"
            )
            throw res.exceptionOrNull()!!
        }
    }

    suspend fun toggleServer(serverId: String, enabled: Boolean) {
        val server = database.hermesDao().getMcpServer(serverId) ?: return
        database.hermesDao().upsertMcpServer(server.copy(enabled = enabled))
    }

    suspend fun deleteServer(serverId: String) {
        val server = database.hermesDao().getMcpServer(serverId)
        server?.authKeyAlias?.let { keyVault.deleteKey(it) }
        database.hermesDao().deleteMcpServer(serverId)
    }

    override suspend fun getDynamicMcpToolSpecs(): List<ToolSpec> {
        if (database.storageDao().getSetting(KEY_MCP_ENABLED) == "false") return emptyList()
        val servers = database.hermesDao().getEnabledMcpServers()
        return servers.flatMap { server ->
            val tools = runCatching {
                json.decodeFromString<List<McpDiscoveredTool>>(server.discoveredToolsJson)
            }.getOrDefault(emptyList())
            val serverSlug = slug(server.name)
            tools.map { t ->
                ToolSpec(
                    name = "mcp.$serverSlug.${slug(t.name)}",
                    description = "[MCP ${server.name}] ${t.description.ifBlank { t.name }}",
                    jsonSchema = t.inputSchemaJson
                )
            }
        }
    }

    override suspend fun handleTool(
        projectId: String,
        taskId: String,
        employee: EmployeeEntity,
        toolName: String,
        args: JsonObject
    ): ToolExecutionOutcome? {
        if (toolName == "mcp.list") {
            if (database.storageDao().getSetting(KEY_MCP_ENABLED) == "false") {
                return ToolExecutionOutcome("mcp.list", "MCP tools are disabled in Settings.", false)
            }
            val filterServer = args["server"]?.jsonPrimitive?.content?.trim().orEmpty()
            val servers = database.hermesDao().getEnabledMcpServers()
                .filter { filterServer.isBlank() || it.name.equals(filterServer, ignoreCase = true) || slug(it.name) == filterServer.lowercase() }
            val text = if (servers.isEmpty()) {
                "No enabled MCP servers configured."
            } else {
                servers.joinToString("\n\n") { s ->
                    val tools = runCatching { json.decodeFromString<List<McpDiscoveredTool>>(s.discoveredToolsJson) }.getOrDefault(emptyList())
                    val listText = if (tools.isEmpty()) "  (no synced tools)" else tools.joinToString("\n") { "  - ${it.name}: ${it.description}" }
                    "Server '${s.name}' [${s.transport}] (${s.lastStatus}):\n$listText"
                }
            }
            return ToolExecutionOutcome("mcp://servers", text, true)
        }

        if (toolName == "mcp.call") {
            if (database.storageDao().getSetting(KEY_MCP_ENABLED) == "false") {
                return ToolExecutionOutcome("mcp.call", "MCP tools are disabled in Settings.", false)
            }
            val serverQuery = args["server"]?.jsonPrimitive?.content?.trim().orEmpty()
            val targetTool = args["tool"]?.jsonPrimitive?.content?.trim().orEmpty()
            val callArgs = runCatching { args["arguments"]?.jsonObject }.getOrNull() ?: buildJsonObject {}
            if (serverQuery.isBlank() || targetTool.isBlank()) {
                return ToolExecutionOutcome("mcp.call", "Both 'server' and 'tool' are required for mcp.call.", false)
            }
            val server = database.hermesDao().getEnabledMcpServers().firstOrNull {
                it.name.equals(serverQuery, ignoreCase = true) || slug(it.name) == serverQuery.lowercase()
            } ?: return ToolExecutionOutcome("mcp.call", "Enabled MCP server '$serverQuery' not found.", false)
            return invokeServerTool(server, targetTool, callArgs)
        }

        if (!toolName.startsWith("mcp.")) return null
        if (database.storageDao().getSetting(KEY_MCP_ENABLED) == "false") {
            return ToolExecutionOutcome(toolName, "Cloud MCP tools are disabled in Settings.", false)
        }
        val parts = toolName.split('.', limit = 3)
        if (parts.size < 3) {
            return ToolExecutionOutcome(toolName, "Malformed MCP tool name '$toolName'.", false)
        }
        val targetServerSlug = parts[1]
        val targetToolSlug = parts[2]

        val servers = database.hermesDao().getEnabledMcpServers()
        val server = servers.firstOrNull { slug(it.name) == targetServerSlug }
            ?: return ToolExecutionOutcome(toolName, "MCP server '$targetServerSlug' not enabled or not found.", false)
        val tools = runCatching {
            json.decodeFromString<List<McpDiscoveredTool>>(server.discoveredToolsJson)
        }.getOrDefault(emptyList())
        val realTool = tools.firstOrNull { slug(it.name) == targetToolSlug }
            ?: return ToolExecutionOutcome(toolName, "Tool '$targetToolSlug' not found on MCP server '${server.name}'.", false)

        return invokeServerTool(server, realTool.name, args)
    }

    private suspend fun invokeServerTool(
        server: McpServerEntity,
        realToolName: String,
        args: JsonObject
    ): ToolExecutionOutcome {
        val token = server.authKeyAlias?.let { keyVault.getKey(it) }
        val result = if (server.transport.equals("STDIO", ignoreCase = true)) {
            callToolStdio(server.url, realToolName, args)
        } else {
            mcpHttpClient.callTool(server.url, token, realToolName, args)
        }
        return if (result.isSuccess) {
            val out = result.getOrThrow()
            ThreatScanner.scanText(out, ThreatScanner.Scope.TOOL_OUTPUT)?.let { finding ->
                return ToolExecutionOutcome("mcp://${server.name}/$realToolName", "Blocked unsafe MCP output (${finding.patternId}): ${finding.detail}", false)
            }
            ToolExecutionOutcome(
                source = "mcp://${server.name}/$realToolName",
                content = out,
                success = true
            )
        } else {
            ToolExecutionOutcome(
                source = "mcp://${server.name}/$realToolName",
                content = "MCP tool '$realToolName' failed: ${result.exceptionOrNull()?.message}",
                success = false
            )
        }
    }

    private suspend fun listToolsStdio(serverCommand: String): Result<List<McpDiscoveredTool>> = runCatching {
        val router = executionBackendRouter
            ?: throw IllegalStateException("STDIO MCP requires an active ExecutionBackendRouter (Termux sidecar or remote bridge).")
        val initFrame = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", 1)
            put("method", "initialize")
            putJsonObject("params") {
                put("protocolVersion", "2024-11-05")
                putJsonObject("capabilities") {}
                putJsonObject("clientInfo") { put("name", "AI-Company-Android"); put("version", "5.0") }
            }
        }.toString()
        val listFrame = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", 2)
            put("method", "tools/list")
            putJsonObject("params") {}
        }.toString()

        val stdinPayload = "$initFrame\n$listFrame\n".replace("'", "'\"'\"'")
        val wrappedCmd = "printf '%s' '$stdinPayload' | $serverCommand"
        val res = router.exec(wrappedCmd, File("."), timeoutMs = 25_000L)
        if (!res.success && res.stdout.isBlank()) {
            throw IllegalStateException("STDIO MCP tools/list failed (exit=${res.exitCode}): ${res.stderr.take(240)}")
        }
        val responseObj = parseJsonRpcResponseLine(res.stdout, targetId = 2)
            ?: throw IllegalStateException("No JSON-RPC tools/list response from STDIO MCP command.")
        val toolsArr = responseObj["result"]?.jsonObject?.get("tools")?.jsonArray ?: JsonArray(emptyList())
        toolsArr.mapNotNull { el ->
            val obj = runCatching { el.jsonObject }.getOrNull() ?: return@mapNotNull null
            val name = obj["name"]?.jsonPrimitive?.content?.trim().orEmpty()
            if (name.isBlank()) null else McpDiscoveredTool(
                name = name,
                description = obj["description"]?.jsonPrimitive?.content.orEmpty(),
                inputSchemaJson = obj["inputSchema"]?.toString() ?: """{"type":"object","properties":{}}"""
            )
        }
    }

    private suspend fun callToolStdio(
        serverCommand: String,
        toolName: String,
        arguments: JsonObject
    ): Result<String> = runCatching {
        val router = executionBackendRouter
            ?: throw IllegalStateException("STDIO MCP requires an active ExecutionBackendRouter (Termux sidecar or remote bridge).")
        val initFrame = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", 1)
            put("method", "initialize")
            putJsonObject("params") {
                put("protocolVersion", "2024-11-05")
                putJsonObject("capabilities") {}
            }
        }.toString()
        val callFrame = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", 2)
            put("method", "tools/call")
            putJsonObject("params") {
                put("name", toolName)
                put("arguments", arguments)
            }
        }.toString()

        val stdinPayload = "$initFrame\n$callFrame\n".replace("'", "'\"'\"'")
        val wrappedCmd = "printf '%s' '$stdinPayload' | $serverCommand"
        val res = router.exec(wrappedCmd, File("."), timeoutMs = 30_000L)
        if (!res.success && res.stdout.isBlank()) {
            throw IllegalStateException("STDIO MCP call failed (exit=${res.exitCode}): ${res.stderr.take(240)}")
        }
        val responseObj = parseJsonRpcResponseLine(res.stdout, targetId = 2)
            ?: throw IllegalStateException("No JSON-RPC tools/call response from STDIO MCP command.")
        responseObj["error"]?.let { err ->
            throw IllegalStateException("MCP RPC error: $err")
        }
        val resultObj = responseObj["result"]?.jsonObject ?: return@runCatching responseObj.toString()
        val contentArr = resultObj["content"]?.jsonArray
        if (contentArr != null && contentArr.isNotEmpty()) {
            contentArr.mapNotNull { item ->
                runCatching { item.jsonObject["text"]?.jsonPrimitive?.content }.getOrNull() ?: item.toString()
            }.joinToString("\n")
        } else {
            resultObj.toString()
        }
    }

    private fun parseJsonRpcResponseLine(stdout: String, targetId: Int): JsonObject? {
        val candidates = stdout.lines().map { it.trim() }.filter { it.startsWith("{") }
        val objs = candidates.mapNotNull { line ->
            runCatching { json.parseToJsonElement(line).jsonObject }.getOrNull()
        }
        return objs.firstOrNull { it["id"]?.jsonPrimitive?.content == targetId.toString() }
            ?: objs.lastOrNull()
    }

    private fun slug(raw: String): String =
        raw.trim().lowercase()
            .replace(Regex("[^a-z0-9]+"), "_")
            .trim('_')
            .ifBlank { "server" }
}
