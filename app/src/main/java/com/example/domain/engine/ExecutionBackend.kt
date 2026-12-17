package com.example.domain.engine

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import com.example.data.bridge.TermuxBridgeClient
import com.example.data.bridge.TermuxRunResultReceiver
import com.example.data.room.AppDatabase
import com.example.data.security.KeyVault
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

enum class ExecutionBackendKind {
    TERMUX_SIDECAR,
    TERMUX_INTENT,
    REMOTE_BRIDGE,
    INTERNAL_SANDBOX
}

enum class RemoteBridgeDriver {
    HERMES_HTTP,
    SSH_VIA_TERMUX,
    DOCKER_ENGINE,
    MODAL_DAYTONA
}

data class ShellExecResult(
    val stdout: String,
    val stderr: String,
    val exitCode: Int,
    val timedOut: Boolean = false,
    val durationMs: Long = 0L,
    val backend: ExecutionBackendKind,
    val note: String? = null
) {
    val success: Boolean get() = !timedOut && exitCode == 0

    fun formatForAgent(): String = buildString {
        appendLine("[backend=${backend.name} exitCode=$exitCode timedOut=$timedOut durationMs=$durationMs]")
        if (!note.isNullOrBlank()) appendLine("note: $note")
        if (stdout.isNotBlank()) {
            appendLine("--- stdout ---")
            appendLine(stdout.trimEnd())
        }
        if (stderr.isNotBlank()) {
            appendLine("--- stderr ---")
            appendLine(stderr.trimEnd())
        }
    }.trim()
}

data class ShellJobHandle(
    val jobId: String,
    val backend: ExecutionBackendKind,
    val command: String
)

data class ShellJobStatus(
    val jobId: String,
    val running: Boolean,
    val exitCode: Int?,
    val stdout: String,
    val stderr: String
)

interface ExecutionBackend {
    val kind: ExecutionBackendKind
    fun describeCapabilities(): String
    suspend fun isHealthy(): Boolean
    suspend fun exec(
        command: String,
        workdir: File?,
        timeoutMs: Long = 120_000L,
        env: Map<String, String> = emptyMap()
    ): ShellExecResult

    suspend fun startJob(
        command: String,
        workdir: File?,
        env: Map<String, String> = emptyMap()
    ): ShellJobHandle

    suspend fun readJob(jobId: String): ShellJobStatus
    suspend fun killJob(jobId: String): Boolean
}

/**
 * Sandbox process backend on Android with bounded async stdout/stderr drainers,
 * real waitFor(timeout) + destroyForcibly(), and background job management (P8).
 */
class InternalSandboxBackend(
    private val defaultWorkdir: File
) : ExecutionBackend {

    override val kind = ExecutionBackendKind.INTERNAL_SANDBOX

    private data class BgJob(
        val id: String,
        val process: Process,
        val outBuf: StringBuilder,
        val errBuf: StringBuilder
    )

    private val bgJobs = ConcurrentHashMap<String, BgJob>()

    override fun describeCapabilities(): String =
        "Android app sandbox (/system/bin/sh + basic utilities; no root, no apt/pip/python unless Termux sidecar or Remote Bridge is configured)."

    override suspend fun isHealthy(): Boolean = true

    override suspend fun exec(
        command: String,
        workdir: File?,
        timeoutMs: Long,
        env: Map<String, String>
    ): ShellExecResult = withContext(Dispatchers.IO) {
        val started = System.currentTimeMillis()
        val effectiveDir = (workdir ?: defaultWorkdir).apply { if (!exists()) mkdirs() }
        val boundedTimeout = timeoutMs.coerceIn(1_000L, 600_000L)

        runCatching {
            val pb = ProcessBuilder("sh", "-c", command).directory(effectiveDir)
            if (env.isNotEmpty()) pb.environment().putAll(env)
            val proc = pb.start()

            coroutineScope {
                val outDeferred = async(Dispatchers.IO) {
                    proc.inputStream.bufferedReader().use { it.readText() }
                }
                val errDeferred = async(Dispatchers.IO) {
                    proc.errorStream.bufferedReader().use { it.readText() }
                }

                val finished = proc.waitFor(boundedTimeout, TimeUnit.MILLISECONDS)
                if (!finished) {
                    proc.destroyForcibly()
                }
                val stdout = withTimeoutOrNull(1_500L) { outDeferred.await() }.orEmpty()
                val stderr = withTimeoutOrNull(1_500L) { errDeferred.await() }.orEmpty()
                val exitCode = if (finished) proc.exitValue() else -1
                val duration = (System.currentTimeMillis() - started).coerceAtLeast(0L)
                ShellExecResult(
                    stdout = stdout,
                    stderr = if (!finished && stderr.isBlank()) "Process timed out after ${boundedTimeout}ms and was terminated." else stderr,
                    exitCode = exitCode,
                    timedOut = !finished,
                    durationMs = duration,
                    backend = kind
                )
            }
        }.getOrElse { ex ->
            ShellExecResult(
                stdout = "",
                stderr = "InternalSandbox error: ${ex.message ?: ex::class.simpleName}",
                exitCode = -1,
                timedOut = false,
                durationMs = (System.currentTimeMillis() - started).coerceAtLeast(0L),
                backend = kind
            )
        }
    }

    override suspend fun startJob(command: String, workdir: File?, env: Map<String, String>): ShellJobHandle =
        withContext(Dispatchers.IO) {
            val effectiveDir = (workdir ?: defaultWorkdir).apply { if (!exists()) mkdirs() }
            val pb = ProcessBuilder("sh", "-c", command).directory(effectiveDir)
            if (env.isNotEmpty()) pb.environment().putAll(env)
            val proc = pb.start()
            val id = "sbjob_${UUID.randomUUID().toString().take(8)}"
            val outBuf = StringBuilder()
            val errBuf = StringBuilder()
            val job = BgJob(id, proc, outBuf, errBuf)
            bgJobs[id] = job

            Thread {
                runCatching {
                    proc.inputStream.bufferedReader().forEachLine { line ->
                        synchronized(outBuf) {
                            if (outBuf.length < 150_000) outBuf.appendLine(line)
                        }
                    }
                }
            }.start()
            Thread {
                runCatching {
                    proc.errorStream.bufferedReader().forEachLine { line ->
                        synchronized(errBuf) {
                            if (errBuf.length < 150_000) errBuf.appendLine(line)
                        }
                    }
                }
            }.start()

            ShellJobHandle(jobId = id, backend = kind, command = command)
        }

    override suspend fun readJob(jobId: String): ShellJobStatus {
        val job = bgJobs[jobId] ?: return ShellJobStatus(jobId, running = false, exitCode = -1, stdout = "", stderr = "Unknown background job '$jobId'")
        val running = job.process.isAlive
        val code = if (running) null else runCatching { job.process.exitValue() }.getOrNull()
        val out = synchronized(job.outBuf) { job.outBuf.toString() }
        val err = synchronized(job.errBuf) { job.errBuf.toString() }
        return ShellJobStatus(jobId, running, code, out, err)
    }

    override suspend fun killJob(jobId: String): Boolean {
        val job = bgJobs.remove(jobId) ?: return false
        job.process.destroyForcibly()
        return true
    }
}

/**
 * Loopback Termux Python sidecar client (`http://127.0.0.1:8643`, R12 & P7).
 */
class TermuxSidecarBackend(
    private val database: AppDatabase,
    private val keyVault: KeyVault,
    private val httpClient: OkHttpClient
) : ExecutionBackend {

    companion object {
        const val KEY_SIDECAR_URL = "v5_termux_sidecar_url"
        const val ALIAS_SIDECAR_TOKEN = "v5_termux_sidecar_token"
        const val DEFAULT_SIDECAR_URL = "http://127.0.0.1:8643"
    }

    override val kind = ExecutionBackendKind.TERMUX_SIDECAR
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    override fun describeCapabilities(): String =
        "Termux Linux userspace via local HTTP sidecar (Python, Node, Git, compilers, background job process-groups)."

    private suspend fun baseUrl(): String =
        (database.storageDao().getSetting(KEY_SIDECAR_URL)?.ifBlank { null } ?: DEFAULT_SIDECAR_URL).trimEnd('/')

    private suspend fun token(): String? =
        keyVault.getKey(ALIAS_SIDECAR_TOKEN) ?: keyVault.getKey(TermuxBridgeClient.ALIAS_BRIDGE_TOKEN)

    override suspend fun isHealthy(): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder()
                .url("${baseUrl()}/health")
                .apply { token()?.takeIf { it.isNotBlank() }?.let { header("Authorization", "Bearer $it") } }
                .get()
                .build()
            httpClient.newCall(req).execute().use { resp -> resp.isSuccessful }
        }.getOrDefault(false)
    }

    override suspend fun exec(command: String, workdir: File?, timeoutMs: Long, env: Map<String, String>): ShellExecResult =
        withContext(Dispatchers.IO) {
            val started = System.currentTimeMillis()
            runCatching {
                val payload = buildJsonObject {
                    put("command", command)
                    put("workdir", workdir?.absolutePath ?: TermuxBridgeClient.DEFAULT_WORKDIR)
                    put("timeout_sec", (timeoutMs / 1000L).coerceIn(1L, 600L))
                    if (env.isNotEmpty()) {
                        put("env", buildJsonObject { env.forEach { (k, v) -> put(k, v) } })
                    }
                }.toString()
                val req = Request.Builder()
                    .url("${baseUrl()}/exec")
                    .post(payload.toRequestBody(jsonMedia))
                    .apply { token()?.takeIf { it.isNotBlank() }?.let { header("Authorization", "Bearer $it") } }
                    .build()
                httpClient.newCall(req).execute().use { resp ->
                    val raw = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) throw IllegalStateException("Sidecar HTTP ${resp.code}: ${raw.take(240)}")
                    val obj = json.parseToJsonElement(raw).jsonObject
                    ShellExecResult(
                        stdout = obj["stdout"]?.jsonPrimitive?.content.orEmpty(),
                        stderr = obj["stderr"]?.jsonPrimitive?.content.orEmpty(),
                        exitCode = obj["exitCode"]?.jsonPrimitive?.intOrNull ?: 0,
                        timedOut = obj["timedOut"]?.jsonPrimitive?.booleanOrNull ?: false,
                        durationMs = obj["durationMs"]?.jsonPrimitive?.intOrNull?.toLong()
                            ?: (System.currentTimeMillis() - started),
                        backend = kind
                    )
                }
            }.getOrElse { ex ->
                ShellExecResult("", "TermuxSidecar error: ${ex.message}", -1, false, System.currentTimeMillis() - started, kind)
            }
        }

    override suspend fun startJob(command: String, workdir: File?, env: Map<String, String>): ShellJobHandle =
        withContext(Dispatchers.IO) {
            val payload = buildJsonObject {
                put("command", command)
                put("workdir", workdir?.absolutePath ?: TermuxBridgeClient.DEFAULT_WORKDIR)
            }.toString()
            val req = Request.Builder()
                .url("${baseUrl()}/jobs")
                .post(payload.toRequestBody(jsonMedia))
                .apply { token()?.takeIf { it.isNotBlank() }?.let { header("Authorization", "Bearer $it") } }
                .build()
            val jobId = httpClient.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) throw IllegalStateException("Sidecar startJob HTTP ${resp.code}: $raw")
                json.parseToJsonElement(raw).jsonObject["jobId"]?.jsonPrimitive?.content
                    ?: throw IllegalStateException("Missing jobId from sidecar")
            }
            ShellJobHandle(jobId, kind, command)
        }

    override suspend fun readJob(jobId: String): ShellJobStatus = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url("${baseUrl()}/jobs/$jobId")
            .apply { token()?.takeIf { it.isNotBlank() }?.let { header("Authorization", "Bearer $it") } }
            .get()
            .build()
        httpClient.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) return@use ShellJobStatus(jobId, false, -1, "", "HTTP ${resp.code}: $raw")
            val obj = json.parseToJsonElement(raw).jsonObject
            ShellJobStatus(
                jobId = jobId,
                running = obj["running"]?.jsonPrimitive?.booleanOrNull ?: false,
                exitCode = obj["exitCode"]?.jsonPrimitive?.intOrNull,
                stdout = obj["stdout"]?.jsonPrimitive?.content.orEmpty(),
                stderr = obj["stderr"]?.jsonPrimitive?.content.orEmpty()
            )
        }
    }

    override suspend fun killJob(jobId: String): Boolean = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url("${baseUrl()}/jobs/$jobId")
            .apply { token()?.takeIf { it.isNotBlank() }?.let { header("Authorization", "Bearer $it") } }
            .delete()
            .build()
        runCatching { httpClient.newCall(req).execute().use { it.isSuccessful } }.getOrDefault(false)
    }
}

/**
 * Captures real stdout, stderr, and exitCode from Termux RunCommandService via PendingIntent + BroadcastReceiver (P7).
 */
class TermuxPendingIntentBackend(
    private val context: Context?,
    private val termuxBridgeClient: TermuxBridgeClient,
    private val database: AppDatabase
) : ExecutionBackend {

    override val kind = ExecutionBackendKind.TERMUX_INTENT
    private val reqCounter = AtomicInteger(100)

    override fun describeCapabilities(): String =
        "Termux RUN_COMMAND PendingIntent execution with stdout/stderr/exitCode callback capture."

    override suspend fun isHealthy(): Boolean = termuxBridgeClient.isTermuxInstalled()

    override suspend fun exec(command: String, workdir: File?, timeoutMs: Long, env: Map<String, String>): ShellExecResult =
        withContext(Dispatchers.IO) {
            val started = System.currentTimeMillis()
            val ctx = context ?: return@withContext ShellExecResult(
                "", "Android Context unavailable for Termux PendingIntent.", -1, false, 0L, kind
            )
            if (!termuxBridgeClient.isTermuxInstalled()) {
                return@withContext ShellExecResult(
                    "", "Termux (com.termux) is not installed on this device.", -1, false, 0L, kind
                )
            }

            val cid = UUID.randomUUID().toString()
            val deferred = TermuxRunResultReceiver.registerPending(cid)
            val resultIntent = Intent(ctx, TermuxRunResultReceiver::class.java).apply {
                action = TermuxRunResultReceiver.ACTION_TERMUX_RESULT
                putExtra(TermuxRunResultReceiver.EXTRA_CORRELATION_ID, cid)
            }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            val pendingIntent = PendingIntent.getBroadcast(ctx, reqCounter.incrementAndGet(), resultIntent, flags)

            val effectiveWorkdir = workdir?.absolutePath
                ?: database.storageDao().getSetting(TermuxBridgeClient.KEY_TERMUX_WORKDIR)?.ifBlank { null }
                ?: TermuxBridgeClient.DEFAULT_WORKDIR

            runCatching {
                val cmdIntent = Intent(TermuxBridgeClient.TERMUX_SERVICE_ACTION).apply {
                    setClassName(TermuxBridgeClient.TERMUX_PACKAGE, TermuxBridgeClient.TERMUX_SERVICE_CLASS)
                    putExtra("com.termux.RUN_COMMAND_PATH", "/data/data/com.termux/files/usr/bin/sh")
                    putExtra("com.termux.RUN_COMMAND_ARGUMENTS", arrayOf("-lc", command))
                    putExtra("com.termux.RUN_COMMAND_WORKDIR", effectiveWorkdir)
                    putExtra("com.termux.RUN_COMMAND_BACKGROUND", true)
                    putExtra("com.termux.RUN_COMMAND_PENDING_INTENT", pendingIntent)
                }
                ctx.startService(cmdIntent)

                val captured = withTimeoutOrNull(timeoutMs.coerceIn(5_000L, 600_000L)) {
                    deferred.await()
                }
                TermuxRunResultReceiver.cancelPending(cid)
                val duration = (System.currentTimeMillis() - started).coerceAtLeast(0L)
                if (captured == null) {
                    ShellExecResult(
                        stdout = "",
                        stderr = "Timed out waiting for Termux RUN_COMMAND callback. Ensure allow-external-apps=true in ~/.termux/termux.properties or start the Termux HTTP sidecar.",
                        exitCode = -1,
                        timedOut = true,
                        durationMs = duration,
                        backend = kind
                    )
                } else {
                    val errText = buildString {
                        if (!captured.errorMessage.isNullOrBlank()) appendLine(captured.errorMessage)
                        if (captured.stderr.isNotBlank()) append(captured.stderr)
                    }.trim()
                    ShellExecResult(
                        stdout = captured.stdout,
                        stderr = errText,
                        exitCode = if (captured.errorCode != 0 && captured.exitCode == 0) captured.errorCode else captured.exitCode,
                        timedOut = false,
                        durationMs = duration,
                        backend = kind
                    )
                }
            }.getOrElse { ex ->
                TermuxRunResultReceiver.cancelPending(cid)
                ShellExecResult(
                    stdout = "",
                    stderr = "Termux Intent dispatch failed: ${ex.message}",
                    exitCode = -1,
                    timedOut = false,
                    durationMs = (System.currentTimeMillis() - started).coerceAtLeast(0L),
                    backend = kind
                )
            }
        }

    override suspend fun startJob(command: String, workdir: File?, env: Map<String, String>): ShellJobHandle =
        throw UnsupportedOperationException("Use Termux Sidecar or Internal Sandbox for interactive background jobs.")

    override suspend fun readJob(jobId: String): ShellJobStatus =
        ShellJobStatus(jobId, false, -1, "", "Background jobs require Termux Sidecar or Internal Sandbox.")

    override suspend fun killJob(jobId: String): Boolean = false
}

/**
 * Multi-driver Remote Execution Backend (T39):
 * Supports Hermes HTTP/ACP, SSH-via-Termux, Docker Engine HTTP API, and Modal/Daytona sandbox HTTP API.
 */
class RemoteBridgeBackend(
    private val database: AppDatabase,
    private val keyVault: KeyVault,
    private val httpClient: OkHttpClient,
    private val termuxSidecarBackend: TermuxSidecarBackend? = null
) : ExecutionBackend {

    companion object {
        const val KEY_REMOTE_DRIVER = "v5_remote_backend_driver" // HERMES_HTTP, SSH_VIA_TERMUX, DOCKER_ENGINE, MODAL_DAYTONA
        const val KEY_REMOTE_ENDPOINT = "v5_remote_backend_endpoint"
        const val KEY_SSH_TARGET = "v5_remote_ssh_target" // user@host
        const val KEY_SSH_PORT = "v5_remote_ssh_port"
        const val KEY_DOCKER_IMAGE = "v5_remote_docker_image"
        const val ALIAS_REMOTE_TOKEN = "v5_remote_backend_token"
    }

    override val kind = ExecutionBackendKind.REMOTE_BRIDGE
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    private suspend fun activeDriver(): RemoteBridgeDriver {
        val raw = database.storageDao().getSetting(KEY_REMOTE_DRIVER).orEmpty()
        return runCatching { RemoteBridgeDriver.valueOf(raw) }.getOrDefault(RemoteBridgeDriver.HERMES_HTTP)
    }

    override fun describeCapabilities(): String =
        "Remote execution bridge supporting Hermes HTTP/ACP, SSH-via-Termux, Docker Engine API, and Modal/Daytona HTTP sandboxes."

    override suspend fun isHealthy(): Boolean = withContext(Dispatchers.IO) {
        when (activeDriver()) {
            RemoteBridgeDriver.SSH_VIA_TERMUX -> {
                val target = database.storageDao().getSetting(KEY_SSH_TARGET).orEmpty()
                target.isNotBlank() && (termuxSidecarBackend?.isHealthy() == true)
            }
            RemoteBridgeDriver.DOCKER_ENGINE -> {
                val endpoint = database.storageDao().getSetting(KEY_REMOTE_ENDPOINT).orEmpty().trimEnd('/')
                if (endpoint.isBlank()) return@withContext false
                runCatching {
                    httpClient.newCall(Request.Builder().url("$endpoint/_ping").get().build()).execute().use { it.isSuccessful }
                }.getOrDefault(false)
            }
            RemoteBridgeDriver.HERMES_HTTP, RemoteBridgeDriver.MODAL_DAYTONA -> {
                val endpoint = (database.storageDao().getSetting(KEY_REMOTE_ENDPOINT)?.ifBlank { null }
                    ?: database.storageDao().getSetting(TermuxBridgeClient.KEY_BRIDGE_URL))?.trimEnd('/').orEmpty()
                if (endpoint.isBlank()) return@withContext false
                val token = keyVault.getKey(ALIAS_REMOTE_TOKEN) ?: keyVault.getKey(TermuxBridgeClient.ALIAS_BRIDGE_TOKEN)
                runCatching {
                    val req = Request.Builder()
                        .url("$endpoint/health")
                        .apply { if (!token.isNullOrBlank()) header("Authorization", "Bearer $token") }
                        .get()
                        .build()
                    httpClient.newCall(req).execute().use { it.isSuccessful }
                }.getOrDefault(false)
            }
        }
    }

    override suspend fun exec(command: String, workdir: File?, timeoutMs: Long, env: Map<String, String>): ShellExecResult =
        withContext(Dispatchers.IO) {
            val started = System.currentTimeMillis()
            when (activeDriver()) {
                RemoteBridgeDriver.SSH_VIA_TERMUX -> {
                    val sidecar = termuxSidecarBackend ?: return@withContext ShellExecResult(
                        "", "SSH-via-Termux requires Termux HTTP sidecar running.", -1, false, 0L, kind
                    )
                    val target = database.storageDao().getSetting(KEY_SSH_TARGET).orEmpty().trim()
                    if (target.isBlank()) {
                        return@withContext ShellExecResult("", "Configure Remote SSH Target (user@host) in Settings first.", -1, false, 0L, kind)
                    }
                    val port = database.storageDao().getSetting(KEY_SSH_PORT)?.toIntOrNull()?.coerceIn(1, 65535) ?: 22
                    val escapedCmd = command.replace("'", "'\"'\"'")
                    val sshCmd = "ssh -p $port -o BatchMode=yes -o ConnectTimeout=10 $target '$escapedCmd'"
                    sidecar.exec(sshCmd, null, timeoutMs, env).copy(backend = kind, note = "SSH target=$target:$port")
                }
                RemoteBridgeDriver.DOCKER_ENGINE -> execViaDockerEngine(command, timeoutMs, started)
                RemoteBridgeDriver.MODAL_DAYTONA -> execViaModalDaytona(command, timeoutMs, env, started)
                RemoteBridgeDriver.HERMES_HTTP -> execViaHermesHttp(command, workdir, timeoutMs, started)
            }
        }

    private suspend fun execViaHermesHttp(command: String, workdir: File?, timeoutMs: Long, started: Long): ShellExecResult {
        val baseUrl = (database.storageDao().getSetting(KEY_REMOTE_ENDPOINT)?.ifBlank { null }
            ?: database.storageDao().getSetting(TermuxBridgeClient.KEY_BRIDGE_URL)
            ?: TermuxBridgeClient.DEFAULT_BRIDGE_URL).trimEnd('/')
        val token = keyVault.getKey(ALIAS_REMOTE_TOKEN) ?: keyVault.getKey(TermuxBridgeClient.ALIAS_BRIDGE_TOKEN)
        val payload = buildJsonObject {
            put("command", command)
            put("workdir", workdir?.absolutePath ?: "/workspace")
            put("timeout_sec", (timeoutMs / 1000L).coerceIn(1L, 600L))
        }.toString()
        val req = Request.Builder()
            .url("$baseUrl/v1/tools/terminal")
            .post(payload.toRequestBody(jsonMedia))
            .apply { if (!token.isNullOrBlank()) header("Authorization", "Bearer $token") }
            .build()
        return runCatching {
            httpClient.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) throw IllegalStateException("Hermes bridge HTTP ${resp.code}: ${raw.take(240)}")
                val obj = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull()
                if (obj != null && (obj.containsKey("stdout") || obj.containsKey("exitCode"))) {
                    ShellExecResult(
                        stdout = obj["stdout"]?.jsonPrimitive?.content.orEmpty(),
                        stderr = obj["stderr"]?.jsonPrimitive?.content.orEmpty(),
                        exitCode = obj["exitCode"]?.jsonPrimitive?.intOrNull ?: 0,
                        durationMs = System.currentTimeMillis() - started,
                        backend = kind
                    )
                } else {
                    ShellExecResult(stdout = raw, stderr = "", exitCode = 0, durationMs = System.currentTimeMillis() - started, backend = kind)
                }
            }
        }.getOrElse { ex ->
            ShellExecResult("", "Remote Hermes HTTP error: ${ex.message}", -1, false, System.currentTimeMillis() - started, kind)
        }
    }

    private suspend fun execViaModalDaytona(command: String, timeoutMs: Long, env: Map<String, String>, started: Long): ShellExecResult {
        val baseUrl = database.storageDao().getSetting(KEY_REMOTE_ENDPOINT)?.trim()?.trimEnd('/').orEmpty()
        if (baseUrl.isBlank()) {
            return ShellExecResult("", "Configure Modal/Daytona endpoint URL in Settings > Remote Bridge first.", -1, false, 0L, kind)
        }
        val token = keyVault.getKey(ALIAS_REMOTE_TOKEN)
        val payload = buildJsonObject {
            put("command", command)
            put("timeout_ms", timeoutMs)
            if (env.isNotEmpty()) put("env", buildJsonObject { env.forEach { (k, v) -> put(k, v) } })
        }.toString()
        val req = Request.Builder()
            .url("$baseUrl/v1/sandboxes/exec")
            .post(payload.toRequestBody(jsonMedia))
            .apply { if (!token.isNullOrBlank()) header("Authorization", "Bearer $token") }
            .build()
        return runCatching {
            httpClient.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) throw IllegalStateException("Sandbox API HTTP ${resp.code}: ${raw.take(240)}")
                val obj = json.parseToJsonElement(raw).jsonObject
                ShellExecResult(
                    stdout = obj["stdout"]?.jsonPrimitive?.content.orEmpty(),
                    stderr = obj["stderr"]?.jsonPrimitive?.content.orEmpty(),
                    exitCode = obj["exit_code"]?.jsonPrimitive?.intOrNull
                        ?: obj["exitCode"]?.jsonPrimitive?.intOrNull ?: 0,
                    durationMs = System.currentTimeMillis() - started,
                    backend = kind,
                    note = "Modal/Daytona sandbox"
                )
            }
        }.getOrElse { ex ->
            ShellExecResult("", "Modal/Daytona error: ${ex.message}", -1, false, System.currentTimeMillis() - started, kind)
        }
    }

    private suspend fun execViaDockerEngine(command: String, timeoutMs: Long, started: Long): ShellExecResult {
        val baseUrl = database.storageDao().getSetting(KEY_REMOTE_ENDPOINT)?.trim()?.trimEnd('/').orEmpty()
        if (baseUrl.isBlank()) {
            return ShellExecResult("", "Configure Docker Engine API endpoint (e.g. https://docker.host:2376) in Settings first.", -1, false, 0L, kind)
        }
        val image = database.storageDao().getSetting(KEY_DOCKER_IMAGE)?.ifBlank { null } ?: "python:3.12-slim"
        val token = keyVault.getKey(ALIAS_REMOTE_TOKEN)
        return runCatching {
            val createBody = buildJsonObject {
                put("Image", image)
                put("Cmd", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive("sh")); add(kotlinx.serialization.json.JsonPrimitive("-c")); add(kotlinx.serialization.json.JsonPrimitive(command)) })
                put("Tty", false)
            }.toString()
            val createReq = Request.Builder()
                .url("$baseUrl/containers/create")
                .post(createBody.toRequestBody(jsonMedia))
                .apply { if (!token.isNullOrBlank()) header("Authorization", "Bearer $token") }
                .build()
            val containerId = httpClient.newCall(createReq).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) throw IllegalStateException("Docker create HTTP ${resp.code}: $raw")
                json.parseToJsonElement(raw).jsonObject["Id"]?.jsonPrimitive?.content
                    ?: throw IllegalStateException("Docker create returned no container Id")
            }
            try {
                httpClient.newCall(
                    Request.Builder().url("$baseUrl/containers/$containerId/start")
                        .post("".toRequestBody(jsonMedia))
                        .apply { if (!token.isNullOrBlank()) header("Authorization", "Bearer $token") }
                        .build()
                ).execute().close()

                val exitCode = httpClient.newCall(
                    Request.Builder().url("$baseUrl/containers/$containerId/wait")
                        .post("".toRequestBody(jsonMedia))
                        .apply { if (!token.isNullOrBlank()) header("Authorization", "Bearer $token") }
                        .build()
                ).execute().use { resp ->
                    val raw = resp.body?.string().orEmpty()
                    json.parseToJsonElement(raw).jsonObject["StatusCode"]?.jsonPrimitive?.intOrNull ?: 0
                }

                val logs = httpClient.newCall(
                    Request.Builder().url("$baseUrl/containers/$containerId/logs?stdout=true&stderr=true")
                        .apply { if (!token.isNullOrBlank()) header("Authorization", "Bearer $token") }
                        .get()
                        .build()
                ).execute().use { it.body?.string().orEmpty() }

                ShellExecResult(
                    stdout = logs,
                    stderr = "",
                    exitCode = exitCode,
                    timedOut = (System.currentTimeMillis() - started) > timeoutMs,
                    durationMs = System.currentTimeMillis() - started,
                    backend = kind,
                    note = "Docker container ($image)"
                )
            } finally {
                runCatching {
                    httpClient.newCall(
                        Request.Builder().url("$baseUrl/containers/$containerId?force=true").delete().build()
                    ).execute().close()
                }
            }
        }.getOrElse { ex ->
            ShellExecResult("", "Docker Engine error: ${ex.message}", -1, false, System.currentTimeMillis() - started, kind)
        }
    }

    override suspend fun startJob(command: String, workdir: File?, env: Map<String, String>): ShellJobHandle {
        if (activeDriver() == RemoteBridgeDriver.SSH_VIA_TERMUX && termuxSidecarBackend != null) {
            val target = database.storageDao().getSetting(KEY_SSH_TARGET).orEmpty().trim()
            val escaped = command.replace("'", "'\"'\"'")
            return termuxSidecarBackend.startJob("ssh -o BatchMode=yes $target '$escaped'", workdir, env).copy(backend = kind)
        }
        throw UnsupportedOperationException("Background jobs over remote bridge currently supported via SSH-via-Termux sidecar.")
    }

    override suspend fun readJob(jobId: String): ShellJobStatus =
        termuxSidecarBackend?.readJob(jobId) ?: ShellJobStatus(jobId, false, -1, "", "Remote job handle unavailable")

    override suspend fun killJob(jobId: String): Boolean =
        termuxSidecarBackend?.killJob(jobId) ?: false
}

/**
 * Selects and routes execution to the best active backend:
 * explicit mode or auto-detect (Remote Bridge -> Termux Sidecar -> Termux Intent -> Internal Sandbox).
 */
class ExecutionBackendRouter(
    val internalSandbox: InternalSandboxBackend,
    val termuxSidecar: TermuxSidecarBackend,
    val termuxPendingIntent: TermuxPendingIntentBackend,
    val remoteBridge: RemoteBridgeBackend,
    private val database: AppDatabase
) {
    private val jobRegistry = ConcurrentHashMap<String, ExecutionBackend>()

    suspend fun selectBackend(preferredMode: String? = null): ExecutionBackend {
        val mode = preferredMode?.takeIf { it.isNotBlank() }
            ?: database.storageDao().getSetting(TermuxBridgeClient.KEY_TERMUX_MODE)?.ifBlank { null }
            ?: "AUTO"

        return when (mode.uppercase()) {
            "TERMUX_SIDECAR", "SIDECAR" -> if (termuxSidecar.isHealthy()) termuxSidecar else internalSandbox
            "TERMUX_INTENT" -> if (termuxSidecar.isHealthy()) termuxSidecar else if (termuxPendingIntent.isHealthy()) termuxPendingIntent else internalSandbox
            "REMOTE_BRIDGE", "HTTP_BRIDGE" -> remoteBridge
            "INTERNAL", "LOCAL" -> internalSandbox
            else -> when {
                remoteBridge.isHealthy() -> remoteBridge
                termuxSidecar.isHealthy() -> termuxSidecar
                termuxPendingIntent.isHealthy() -> termuxPendingIntent
                else -> internalSandbox
            }
        }
    }

    suspend fun exec(
        command: String,
        workdir: File?,
        timeoutMs: Long = 120_000L,
        preferredMode: String? = null,
        env: Map<String, String> = emptyMap()
    ): ShellExecResult {
        val backend = selectBackend(preferredMode)
        return backend.exec(command, workdir, timeoutMs, env)
    }

    suspend fun startJob(
        command: String,
        workdir: File?,
        preferredMode: String? = null,
        env: Map<String, String> = emptyMap()
    ): ShellJobHandle {
        val candidate = selectBackend(preferredMode)
        val backend = if (candidate == termuxPendingIntent) internalSandbox else candidate
        val handle = backend.startJob(command, workdir, env)
        jobRegistry[handle.jobId] = backend
        return handle
    }

    suspend fun readJob(jobId: String): ShellJobStatus {
        val backend = jobRegistry[jobId] ?: return ShellJobStatus(jobId, false, -1, "", "Unknown job '$jobId'")
        return backend.readJob(jobId)
    }

    suspend fun killJob(jobId: String): Boolean {
        val backend = jobRegistry.remove(jobId) ?: return false
        return backend.killJob(jobId)
    }
}
