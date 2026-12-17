package com.example.data.tools

import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.util.Base64
import com.example.data.files.DefaultFileValidator
import com.example.data.files.FileValidator
import com.example.data.room.AppDatabase
import com.example.data.security.KeyVault
import com.example.data.security.ProviderUrlValidator
import com.example.domain.models.ChatMessage
import com.example.domain.models.LlmRequest
import com.example.domain.models.MessageRole
import com.example.domain.models.ModelRoute
import com.example.domain.models.Part
import com.example.domain.models.ProviderType
import com.example.domain.models.StreamEvent
import com.example.domain.repository.ProviderRepository
import com.example.domain.usecases.ProviderRouter
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.Locale
import java.util.UUID

/**
 * Vision inspection (`image.view`, T26), Android TTS/STT (`speech.say`, `speech.listen`, T27),
 * and HTTP image generation (`media.image`, T28) backed by real configured endpoints and device APIs.
 */
class MediaAndSpeechTools(
    private val context: Context?,
    private val database: AppDatabase,
    private val workspaceManager: WorkspaceManager,
    private val providerRepository: ProviderRepository? = null,
    private val providerRouter: ProviderRouter? = null,
    private val keyVault: KeyVault? = null,
    private val httpClient: OkHttpClient = OkHttpClient(),
    private val fileValidator: FileValidator = DefaultFileValidator(context)
) {
    companion object {
        const val KEY_LAST_SPEECH_TRANSCRIPT = "v5_last_speech_transcript"
        const val KEY_IMAGE_GEN_ENDPOINT = "v5_image_gen_endpoint"
        const val KEY_IMAGE_GEN_MODEL = "v5_image_gen_model"
        const val IMAGE_GEN_KEY_ALIAS = "v5_image_gen_api_key"
    }

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val mediaTypeJson = "application/json; charset=utf-8".toMediaType()

    /**
     * `image.view`: Inspects a workspace image file. When a vision-capable ModelRoute is configured,
     * forwards the image + prompt as multimodal `Part.Image` to the vision model; otherwise returns
     * verified image dimensions/format metadata and states clearly that no vision model is configured.
     */
    suspend fun inspectImage(
        projectId: String,
        path: String,
        prompt: String
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            require(path.isNotBlank()) { "Image 'path' is required." }
            val bytes = workspaceManager.readFileBytes(projectId, path).getOrThrow()
            require(bytes.isNotEmpty()) { "Image file '$path' is empty." }

            val mime = when (path.substringAfterLast('.', "").lowercase()) {
                "jpg", "jpeg" -> "image/jpeg"
                "webp" -> "image/webp"
                "gif" -> "image/gif"
                else -> "image/png"
            }

            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            val dimLabel = if (bounds.outWidth > 0 && bounds.outHeight > 0) {
                "${bounds.outWidth}x${bounds.outHeight}"
            } else {
                "unknown dimensions"
            }

            val visionRoute = findEnabledVisionRoute()
            val adapter = if (visionRoute != null) {
                providerRepository?.getProviderAdapter(visionRoute.providerId, visionRoute.modelId)
            } else null
            if (visionRoute == null || adapter == null) {
                return@runCatching "Image metadata for '$path': $mime, $dimLabel, ${bytes.size} bytes. No vision-capable model is currently enabled to inspect visual contents; enable a vision model in Settings -> Providers to analyze images."
            }

            val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
            val req = LlmRequest(
                model = visionRoute.modelId,
                messages = listOf(
                    ChatMessage(
                        role = MessageRole.USER,
                        parts = listOf(
                            Part.Text(prompt.ifBlank { "Describe all visual contents, text, charts, and layout details accurately." }),
                            Part.Image(mimeType = mime, base64Data = b64, uri = "workspace://$projectId/$path")
                        )
                    )
                ),
                temperature = 0.2,
                maxTokens = 2_048
            )
            val sb = StringBuilder()
            var streamErr: String? = null
            adapter.chat(req).collect { ev ->
                when (ev) {
                    is StreamEvent.TextDelta -> sb.append(ev.text)
                    is StreamEvent.Error -> streamErr = ev.message
                    else -> Unit
                }
            }
            if (!streamErr.isNullOrBlank() && sb.isBlank()) {
                throw IOException("Vision model error (${visionRoute.modelId}): $streamErr")
            }
            val analysis = sb.toString().trim().ifBlank { "Vision model returned empty analysis." }
            "Vision inspection via ${visionRoute.modelId} ($mime, $dimLabel, ${bytes.size} bytes):\n$analysis"
        }
    }

    /**
     * `speech.say`: Speaks text via Android `TextToSpeech` engine when available on device.
     */
    suspend fun speakText(text: String, languageTag: String = ""): Result<String> {
        val cleanText = text.trim()
        require(cleanText.isNotEmpty()) { "Text for speech.say cannot be empty." }
        val ctx = context ?: return Result.failure(IllegalStateException("Android Context unavailable for TextToSpeech."))

        return withContext(Dispatchers.Main) {
            runCatching {
                val initDone = CompletableDeferred<Int>()
                var tts: TextToSpeech? = null
                tts = TextToSpeech(ctx) { status ->
                    if (!initDone.isCompleted) initDone.complete(status)
                }
                val status = withTimeout(5_000L) { initDone.await() }
                try {
                    if (status != TextToSpeech.SUCCESS) {
                        throw IllegalStateException("Android TextToSpeech engine failed to initialize (status=$status).")
                    }
                    if (languageTag.isNotBlank()) {
                        tts.language = Locale.forLanguageTag(languageTag)
                    }
                    val utteranceId = "utt_${UUID.randomUUID().toString().take(8)}"
                    val res = tts.speak(cleanText, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
                    if (res == TextToSpeech.ERROR) {
                        throw IllegalStateException("Android TextToSpeech speak() returned ERROR.")
                    }
                    "Spoke ${cleanText.length} chars via Android TextToSpeech (utterance=$utteranceId, locale=${tts.language ?: "default"})."
                } finally {
                    // Leave TTS active briefly if speaking asynchronously in production, or shutdown safely if headless
                    if (status != TextToSpeech.SUCCESS) {
                        tts.shutdown()
                    }
                }
            }
        }
    }

    /**
     * `speech.listen`: Reads recent stored transcript or invokes Android `SpeechRecognizer` when available.
     */
    suspend fun listenSpeech(languageTag: String = ""): Result<String> {
        val ctx = context ?: return Result.failure(IllegalStateException("Android Context unavailable for SpeechRecognizer."))
        val storedTranscript = database.storageDao().getSetting(KEY_LAST_SPEECH_TRANSCRIPT)?.trim().orEmpty()
        val available = runCatching { SpeechRecognizer.isRecognitionAvailable(ctx) }.getOrDefault(false)

        if (!available) {
            return if (storedTranscript.isNotEmpty()) {
                Result.success("Captured speech transcript: $storedTranscript")
            } else {
                Result.failure(IllegalStateException("SpeechRecognizer service is not available on this device and no voice transcript is queued."))
            }
        }

        return withContext(Dispatchers.Main) {
            runCatching {
                val deferred = CompletableDeferred<String>()
                val recognizer = SpeechRecognizer.createSpeechRecognizer(ctx)
                recognizer.setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) = Unit
                    override fun onBeginningOfSpeech() = Unit
                    override fun onRmsChanged(rmsdB: Float) = Unit
                    override fun onBufferReceived(buffer: ByteArray?) = Unit
                    override fun onEndOfSpeech() = Unit
                    override fun onPartialResults(partialResults: Bundle?) = Unit
                    override fun onEvent(eventType: Int, params: Bundle?) = Unit

                    override fun onError(error: Int) {
                        if (!deferred.isCompleted) {
                            deferred.completeExceptionally(
                                IllegalStateException("SpeechRecognizer error code=$error. Grant RECORD_AUDIO permission or hold mic button in chat.")
                            )
                        }
                    }

                    override fun onResults(results: Bundle?) {
                        val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                        val best = matches.firstOrNull()?.trim().orEmpty()
                        if (!deferred.isCompleted) deferred.complete(best)
                    }
                })
                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    if (languageTag.isNotBlank()) {
                        putExtra(RecognizerIntent.EXTRA_LANGUAGE, languageTag)
                    }
                }
                recognizer.startListening(intent)
                try {
                    val transcript = withTimeout(12_000L) { deferred.await() }
                    database.storageDao().setSetting(KEY_LAST_SPEECH_TRANSCRIPT, transcript)
                    "Speech transcript: $transcript"
                } finally {
                    recognizer.destroy()
                }
            }
        }.recoverCatching { err ->
            if (storedTranscript.isNotEmpty()) {
                "Using latest captured transcript: $storedTranscript (live mic note: ${err.message})"
            } else {
                throw err
            }
        }
    }

    /**
     * `media.image`: Calls configured OpenAI-compatible `/v1/images/generations` endpoint
     * and saves the validated PNG deliverable into the project workspace.
     */
    suspend fun generateImage(
        projectId: String,
        taskId: String?,
        employeeId: String,
        prompt: String,
        requestedPath: String?
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val cleanPrompt = prompt.trim()
            require(cleanPrompt.isNotEmpty()) { "Prompt for media.image cannot be empty." }

            val configured = resolveImageGenEndpoint()
                ?: throw IllegalStateException(
                    "No ImageProvider configured. Add an OpenAI / OpenAI-compatible provider or set an image generation endpoint in Settings."
                )

            val (endpointUrl, modelId, apiKey) = configured
            val errUrl = ProviderUrlValidator.validateBaseUrl(endpointUrl)
            require(errUrl == com.example.data.security.UrlValidationStatus.VALID_HTTPS || errUrl == com.example.data.security.UrlValidationStatus.LOCAL_CLEARTEXT_WARNING) {
                "Invalid or blocked image endpoint URL '$endpointUrl' ($errUrl)."
            }

            val payload = buildJsonObject {
                put("model", modelId)
                put("prompt", cleanPrompt)
                put("n", 1)
                put("size", "1024x1024")
                put("response_format", "b64_json")
            }.toString()

            val req = Request.Builder()
                .url(endpointUrl)
                .apply {
                    if (!apiKey.isNullOrBlank()) header("Authorization", "Bearer $apiKey")
                }
                .post(payload.toRequestBody(mediaTypeJson))
                .build()

            val imageBytes = httpClient.newCall(req).execute().use { resp ->
                val bodyStr = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    throw IOException("Image generation failed (HTTP ${resp.code}): ${bodyStr.take(220)}")
                }
                val root = json.parseToJsonElement(bodyStr).jsonObject
                val first = root["data"]?.jsonArray?.firstOrNull()?.jsonObject
                    ?: throw IOException("Image response missing data[0].")
                val b64 = first["b64_json"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
                if (b64 != null) {
                    Base64.decode(b64, Base64.DEFAULT)
                } else {
                    val imgUrl = first["url"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
                        ?: throw IOException("Image response missing b64_json or url.")
                    downloadImageBytes(imgUrl)
                }
            }

            val outPath = requestedPath?.trim()?.takeIf { it.isNotBlank() }
                ?: "media/image_${UUID.randomUUID().toString().take(8)}.png"
            val validation = fileValidator.validate(outPath, "image/png", imageBytes)
            if (!validation.isValid) {
                throw IllegalStateException("Generated image failed PNG validation: ${validation.error}")
            }
            val rec = workspaceManager.writeFile(
                projectId = projectId,
                taskId = taskId,
                relativePath = outPath,
                mime = "image/png",
                bytes = imageBytes,
                createdBy = employeeId,
                validateOutput = false
            ).getOrThrow()
            "Generated and validated image '${rec.path}' (v${rec.version}, ${imageBytes.size} bytes, ${validation.details})."
        }
    }

    private suspend fun findEnabledVisionRoute(): ModelRoute? {
        val repo = providerRepository ?: return null
        val providers = repo.observeProviders().first().filter { it.provider.enabled }
        for (item in providers) {
            val visionModel = item.models.firstOrNull { it.capabilities.vision }
            if (visionModel != null) {
                return ModelRoute(item.provider.id, visionModel.entity.modelId)
            }
        }
        return null
    }

    private suspend fun resolveImageGenEndpoint(): Triple<String, String, String?>? {
        val customEndpoint = database.storageDao().getSetting(KEY_IMAGE_GEN_ENDPOINT)?.trim().orEmpty()
        val customKey = keyVault?.getKey(IMAGE_GEN_KEY_ALIAS)?.takeIf { it.isNotBlank() }
        val customModel = database.storageDao().getSetting(KEY_IMAGE_GEN_MODEL)?.trim().orEmpty().ifBlank { "gpt-image-1" }
        if (customEndpoint.isNotBlank()) {
            val normalized = if (customEndpoint.endsWith("/images/generations")) customEndpoint else "${customEndpoint.trimEnd('/')}/v1/images/generations"
            return Triple(normalized, customModel, customKey)
        }

        val providers = providerRepository?.observeProviders()?.first().orEmpty()
        val candidate = providers.firstOrNull {
            it.provider.enabled && (it.provider.type == ProviderType.OPENAI || it.provider.type == ProviderType.OPENAI_COMPAT)
        } ?: return null
        val apiKey = keyVault?.getKey(candidate.provider.keyAlias)?.takeIf { it.isNotBlank() } ?: return null
        val base = candidate.provider.baseUrl.trim().trimEnd('/')
        val fullUrl = if (base.endsWith("/v1")) "$base/images/generations" else "$base/v1/images/generations"
        return Triple(fullUrl, "gpt-image-1", apiKey)
    }

    private fun downloadImageBytes(url: String): ByteArray {
        val req = Request.Builder().url(url).get().build()
        return httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("Failed downloading generated image (${resp.code})")
            resp.body?.bytes() ?: ByteArray(0)
        }
    }
}
