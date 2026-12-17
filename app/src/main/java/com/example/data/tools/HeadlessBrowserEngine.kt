package com.example.data.tools

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import com.example.data.files.DefaultFileValidator
import com.example.data.files.FileValidator
import com.example.data.room.AppDatabase
import com.example.data.security.KeyVault
import com.example.data.security.ProviderUrlValidator
import com.example.data.security.ThreatScanner
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.ByteArrayOutputStream
import java.util.UUID

@Serializable
data class BrowserLinkItem(
    val text: String,
    val href: String
)

@Serializable
data class BrowserVaultEntry(
    val domain: String,
    val username: String,
    val password: String
)

data class BrowserDialogPolicy(
    val accept: Boolean = true,
    val promptText: String = ""
)

/**
 * Abstraction over Android WebView so headless DOM & JS execution can run cleanly
 * on Android devices and be deterministically tested in unit tests.
 */
interface BrowserBackend {
    val currentUrl: String?
    suspend fun open(url: String, timeoutMs: Long = 20_000L): Result<String>
    suspend fun extractText(): Result<String>
    suspend fun extractLinks(): Result<List<BrowserLinkItem>>
    suspend fun click(selector: String): Result<String>
    suspend fun type(selector: String, text: String): Result<String>
    suspend fun eval(script: String): Result<String>
    suspend fun captureScreenshotPng(): Result<ByteArray>
    fun setDialogPolicy(policy: BrowserDialogPolicy)
}

class AndroidWebViewBrowserBackend(
    private val context: Context,
    private val urlValidator: (String) -> Result<String>
) : BrowserBackend {

    private var webView: WebView? = null
    private var activeUrl: String? = null
    private var dialogPolicy = BrowserDialogPolicy()

    override val currentUrl: String?
        get() = activeUrl

    override fun setDialogPolicy(policy: BrowserDialogPolicy) {
        dialogPolicy = policy
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun ensureWebView(): WebView {
        webView?.let { return it }
        val wv = WebView(context).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            settings.userAgentString = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 AI-Company-Headless/1.0"
            layout(0, 0, 1080, 1920)
            webChromeClient = object : WebChromeClient() {
                override fun onJsAlert(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                    if (dialogPolicy.accept) result?.confirm() else result?.cancel()
                    return true
                }

                override fun onJsConfirm(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                    if (dialogPolicy.accept) result?.confirm() else result?.cancel()
                    return true
                }

                override fun onJsPrompt(
                    view: WebView?,
                    url: String?,
                    message: String?,
                    defaultValue: String?,
                    result: JsPromptResult?
                ): Boolean {
                    if (dialogPolicy.accept) {
                        result?.confirm(dialogPolicy.promptText.ifBlank { defaultValue.orEmpty() })
                    } else {
                        result?.cancel()
                    }
                    return true
                }
            }
        }
        webView = wv
        return wv
    }

    override suspend fun open(url: String, timeoutMs: Long): Result<String> = withContext(Dispatchers.Main) {
        runCatching {
            val validated = urlValidator(url).getOrThrow()
            val wv = ensureWebView()
            val done = CompletableDeferred<Unit>()
            wv.webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    val target = request?.url?.toString().orEmpty()
                    val check = urlValidator(target)
                    return if (check.isFailure) {
                        done.completeExceptionally(check.exceptionOrNull()!!)
                        true
                    } else {
                        false
                    }
                }

                override fun onPageFinished(view: WebView?, loadedUrl: String?) {
                    activeUrl = loadedUrl ?: validated
                    if (!done.isCompleted) done.complete(Unit)
                }
            }
            wv.loadUrl(validated)
            withTimeout(timeoutMs) { done.await() }
            val title = evaluateJsInternal(wv, "document.title || ''").getOrDefault("").trim('"')
            activeUrl = wv.url ?: validated
            "Opened $activeUrl${if (title.isNotBlank()) " — Title: $title" else ""}"
        }
    }

    override suspend fun extractText(): Result<String> = withContext(Dispatchers.Main) {
        runCatching {
            val wv = webView ?: throw IllegalStateException("No page is open. Call browser.open first.")
            val raw = evaluateJsInternal(wv, "(document.body && document.body.innerText) ? document.body.innerText : ''").getOrThrow()
            unescapeJsString(raw)
        }
    }

    override suspend fun extractLinks(): Result<List<BrowserLinkItem>> = withContext(Dispatchers.Main) {
        runCatching {
            val wv = webView ?: throw IllegalStateException("No page is open. Call browser.open first.")
            val script = """
                (function(){
                    var out=[];
                    var links=document.querySelectorAll('a[href]');
                    for(var i=0;i<Math.min(links.length,60);i++){
                        var a=links[i];
                        var h=a.href||'';
                        if(h.indexOf('http')===0){
                            out.push({text:(a.innerText||'').trim().slice(0,120), href:h});
                        }
                    }
                    return JSON.stringify(out);
                })();
            """.trimIndent()
            val raw = unescapeJsString(evaluateJsInternal(wv, script).getOrThrow())
            val arr = Json.parseToJsonElement(raw).jsonArray
            arr.mapNotNull { el ->
                val obj = runCatching { el.jsonObject }.getOrNull() ?: return@mapNotNull null
                val href = obj["href"]?.jsonPrimitive?.content.orEmpty()
                if (href.isBlank()) null else BrowserLinkItem(
                    text = obj["text"]?.jsonPrimitive?.content.orEmpty(),
                    href = href
                )
            }
        }
    }

    override suspend fun click(selector: String): Result<String> = withContext(Dispatchers.Main) {
        runCatching {
            val wv = webView ?: throw IllegalStateException("No page is open. Call browser.open first.")
            val escaped = Json.encodeToString(selector)
            val script = """
                (function(){
                    var el=document.querySelector($escaped);
                    if(!el) return 'NOT_FOUND';
                    el.click();
                    return 'CLICKED';
                })();
            """.trimIndent()
            val res = unescapeJsString(evaluateJsInternal(wv, script).getOrThrow())
            require(res == "CLICKED") { "Element matching '$selector' was not found on page." }
            activeUrl = wv.url ?: activeUrl
            "Clicked element '$selector'."
        }
    }

    override suspend fun type(selector: String, text: String): Result<String> = withContext(Dispatchers.Main) {
        runCatching {
            val wv = webView ?: throw IllegalStateException("No page is open. Call browser.open first.")
            val selJson = Json.encodeToString(selector)
            val txtJson = Json.encodeToString(text)
            val script = """
                (function(){
                    var el=document.querySelector($selJson);
                    if(!el) return 'NOT_FOUND';
                    el.focus();
                    el.value=$txtJson;
                    el.dispatchEvent(new Event('input',{bubbles:true}));
                    el.dispatchEvent(new Event('change',{bubbles:true}));
                    return 'TYPED';
                })();
            """.trimIndent()
            val res = unescapeJsString(evaluateJsInternal(wv, script).getOrThrow())
            require(res == "TYPED") { "Input element matching '$selector' was not found." }
            "Typed text into '$selector'."
        }
    }

    override suspend fun eval(script: String): Result<String> = withContext(Dispatchers.Main) {
        runCatching {
            val wv = webView ?: throw IllegalStateException("No page is open. Call browser.open first.")
            unescapeJsString(evaluateJsInternal(wv, script).getOrThrow())
        }
    }

    override suspend fun captureScreenshotPng(): Result<ByteArray> = withContext(Dispatchers.Main) {
        runCatching {
            val wv = webView ?: throw IllegalStateException("No page is open. Call browser.open first.")
            val width = wv.width.coerceAtLeast(1080)
            val height = wv.height.coerceAtLeast(1440)
            val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            wv.draw(canvas)
            val baos = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.PNG, 100, baos)
            bmp.recycle()
            baos.toByteArray()
        }
    }

    private suspend fun evaluateJsInternal(wv: WebView, script: String): Result<String> {
        val deferred = CompletableDeferred<String>()
        wv.evaluateJavascript(script) { value ->
            deferred.complete(value ?: "null")
        }
        return runCatching { withTimeout(10_000L) { deferred.await() } }
    }

    private fun unescapeJsString(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed == "null" || trimmed == "undefined") return ""
        return if (trimmed.startsWith("\"") && trimmed.endsWith("\"")) {
            runCatching { Json.parseToJsonElement(trimmed).jsonPrimitive.content }.getOrDefault(trimmed.trim('"'))
        } else {
            trimmed
        }
    }
}

/**
 * Headless WebView browser controller enforcing SSRF, cleartext, origin-scoped vault credentials,
 * ThreatScanner validation, and workspace PNG screenshot persistence (T11, P11).
 */
class HeadlessBrowserEngine(
    private val context: Context?,
    private val database: AppDatabase,
    private val keyVault: KeyVault?,
    private val workspaceManager: WorkspaceManager,
    private val fileValidator: FileValidator = DefaultFileValidator(context),
    backendOverride: BrowserBackend? = null
) {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val lock = Mutex()
    private val backend: BrowserBackend? = backendOverride ?: context?.let { ctx ->
        AndroidWebViewBrowserBackend(ctx) { targetUrl -> validatePublicOrAllowedUrl(targetUrl) }
    }

    private fun validatePublicOrAllowedUrl(rawUrl: String): Result<String> = runCatching {
        val trimmed = rawUrl.trim()
        require(trimmed.isNotEmpty()) { "URL cannot be empty." }
        val lower = trimmed.lowercase()
        require(lower.startsWith("http://") || lower.startsWith("https://")) {
            "Blocked scheme in '$trimmed'. Only http:// and https:// URLs are permitted."
        }
        val parsed = trimmed.toHttpUrlOrNull()
            ?: throw IllegalArgumentException("Malformed URL '$trimmed'.")
        val allowPrivate = kotlinx.coroutines.runBlocking {
            database.storageDao().getSetting(WebReaderTool.KEY_ALLOW_PRIVATE_URLS) == "true"
        }
        if (!allowPrivate && ProviderUrlValidator.isLoopbackOrPrivateHost(parsed.host)) {
            throw SecurityException("Blocked loopback/private SSRF target '${parsed.host}'.")
        }
        if (!parsed.isHttps && !ProviderUrlValidator.isLoopbackOrPrivateHost(parsed.host)) {
            throw SecurityException("Blocked cleartext http:// URL '${parsed.host}'. Use https://.")
        }
        parsed.toString()
    }

    suspend fun open(url: String): Result<String> = lock.withLock {
        val b = backend ?: return Result.failure(IllegalStateException("WebView browser backend unavailable."))
        val validated = validatePublicOrAllowedUrl(url).getOrElse { return Result.failure(it) }
        b.open(validated)
    }

    suspend fun extractText(): Result<String> = lock.withLock {
        val b = backend ?: return Result.failure(IllegalStateException("WebView browser backend unavailable."))
        val res = b.extractText()
        if (res.isFailure) return res
        val text = res.getOrThrow()
        ThreatScanner.scanText(text, ThreatScanner.Scope.TOOL_OUTPUT)?.let { finding ->
            return Result.failure(SecurityException("Blocked unsafe browser page content (${finding.patternId}): ${finding.detail}"))
        }
        Result.success(text)
    }

    suspend fun openAndExtractText(url: String): Result<String> = lock.withLock {
        val b = backend ?: return Result.failure(IllegalStateException("WebView browser backend unavailable."))
        val validated = validatePublicOrAllowedUrl(url).getOrElse { return Result.failure(it) }
        b.open(validated).getOrElse { return Result.failure(it) }
        val text = b.extractText().getOrElse { return Result.failure(it) }
        ThreatScanner.scanText(text, ThreatScanner.Scope.TOOL_OUTPUT)?.let { finding ->
            return Result.failure(SecurityException("Blocked unsafe browser page content (${finding.patternId}): ${finding.detail}"))
        }
        val links = b.extractLinks().getOrDefault(emptyList()).take(10)
        Result.success(
            buildString {
                appendLine("URL: $validated")
                appendLine("Content (JS-rendered):")
                appendLine(text.take(12_000))
                if (links.isNotEmpty()) {
                    appendLine("Links:")
                    links.forEach { appendLine("- ${it.text}: ${it.href}") }
                }
            }.trim()
        )
    }

    suspend fun extractLinks(): Result<List<BrowserLinkItem>> = lock.withLock {
        val b = backend ?: return Result.failure(IllegalStateException("WebView browser backend unavailable."))
        b.extractLinks()
    }

    suspend fun click(selector: String): Result<String> = lock.withLock {
        require(selector.isNotBlank()) { "CSS selector is required." }
        val b = backend ?: return Result.failure(IllegalStateException("WebView browser backend unavailable."))
        b.click(selector)
    }

    suspend fun type(selector: String, text: String): Result<String> = lock.withLock {
        require(selector.isNotBlank()) { "CSS selector is required." }
        val b = backend ?: return Result.failure(IllegalStateException("WebView browser backend unavailable."))
        b.type(selector, text)
    }

    suspend fun eval(script: String): Result<String> = lock.withLock {
        require(script.isNotBlank()) { "JavaScript code is required." }
        val b = backend ?: return Result.failure(IllegalStateException("WebView browser backend unavailable."))
        val res = b.eval(script)
        if (res.isFailure) return res
        val out = res.getOrThrow()
        ThreatScanner.scanText(out, ThreatScanner.Scope.TOOL_OUTPUT)?.let { finding ->
            return Result.failure(SecurityException("Blocked unsafe JS eval result (${finding.patternId}): ${finding.detail}"))
        }
        Result.success(out)
    }

    suspend fun screenshot(
        projectId: String,
        taskId: String?,
        employeeId: String,
        relativePath: String?
    ): Result<String> = lock.withLock {
        val b = backend ?: return Result.failure(IllegalStateException("WebView browser backend unavailable."))
        val bytes = b.captureScreenshotPng().getOrElse { return Result.failure(it) }
        val targetPath = relativePath?.trim()?.takeIf { it.isNotBlank() }
            ?: "screenshots/browser_${UUID.randomUUID().toString().take(8)}.png"
        val check = fileValidator.validate(targetPath, "image/png", bytes)
        if (!check.isValid) {
            return Result.failure(IllegalStateException("Invalid screenshot PNG: ${check.error}"))
        }
        val rec = workspaceManager.writeFile(
            projectId = projectId,
            taskId = taskId,
            relativePath = targetPath,
            mime = "image/png",
            bytes = bytes,
            createdBy = employeeId,
            validateOutput = false
        ).getOrElse { return Result.failure(it) }
        Result.success("Captured screenshot to '${rec.path}' (v${rec.version}, ${bytes.size} bytes, ${check.details}).")
    }

    suspend fun setDialogPolicy(accept: Boolean, promptText: String = ""): Result<String> = lock.withLock {
        val b = backend ?: return Result.failure(IllegalStateException("WebView browser backend unavailable."))
        b.setDialogPolicy(BrowserDialogPolicy(accept, promptText))
        Result.success("Updated browser dialog policy: accept=$accept")
    }

    suspend fun handleVault(
        action: String,
        domain: String,
        username: String,
        password: String,
        usernameSelector: String,
        passwordSelector: String
    ): Result<String> = lock.withLock {
        val vault = keyVault ?: return Result.failure(IllegalStateException("KeyVault unavailable for browser.vault."))
        val cleanDomain = domain.trim().lowercase().removePrefix("https://").removePrefix("http://").substringBefore('/')
        require(cleanDomain.isNotBlank()) { "Domain is required for browser.vault." }
        val alias = "browser_vault_${cleanDomain.replace(Regex("[^a-z0-9._-]"), "_")}"

        when (action.lowercase()) {
            "save" -> {
                require(username.isNotBlank() && password.isNotBlank()) { "Both username and password are required to save credentials." }
                val payload = json.encodeToString(BrowserVaultEntry(cleanDomain, username, password))
                vault.saveKey(alias, payload)
                Result.success("Saved origin-scoped credentials for '$cleanDomain' in AES-GCM KeyVault.")
            }
            "fill" -> {
                val b = backend ?: return Result.failure(IllegalStateException("WebView browser backend unavailable."))
                val activeHost = b.currentUrl?.toHttpUrlOrNull()?.host?.lowercase()
                    ?: return Result.failure(IllegalStateException("Open a page with browser.open before filling credentials."))
                if (activeHost != cleanDomain && !activeHost.endsWith(".$cleanDomain")) {
                    return Result.failure(SecurityException("Origin mismatch: page host '$activeHost' does not match vault domain '$cleanDomain'."))
                }
                val raw = vault.getKey(alias)
                    ?: return Result.failure(IllegalStateException("No saved browser credentials for domain '$cleanDomain'."))
                val entry = runCatching { json.decodeFromString<BrowserVaultEntry>(raw) }.getOrNull()
                    ?: return Result.failure(IllegalStateException("Corrupted vault entry for '$cleanDomain'."))
                val uSel = usernameSelector.ifBlank { "input[type='email'], input[name='username'], input[name='user'], input[type='text']" }
                val pSel = passwordSelector.ifBlank { "input[type='password']" }
                b.type(uSel, entry.username).getOrElse { return Result.failure(it) }
                b.type(pSel, entry.password).getOrElse { return Result.failure(it) }
                Result.success("Filled credentials for '$cleanDomain' on origin '$activeHost' (secrets omitted from tool trace).")
            }
            else -> Result.failure(IllegalArgumentException("Unknown browser.vault action '$action'. Use 'save' or 'fill'."))
        }
    }
}
