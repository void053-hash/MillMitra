package com.millmitra.app.data.repository

import com.millmitra.app.data.local.EntryType
import com.millmitra.app.data.local.MillEntry
import com.millmitra.app.data.local.MillEntryDao
import com.millmitra.app.data.local.MillMitraDatabase
import com.millmitra.app.data.remote.GeminiApiService
import com.millmitra.app.data.remote.RetrofitClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext

import com.millmitra.app.data.remote.GeminiRequest
import org.json.JSONObject
import java.io.IOException

class MillRepository(
    private val millEntryDao: MillEntryDao,
    private val apiService: GeminiApiService = RetrofitClient.apiService
) {

    // Primary active modern models verified with user's key (Flash Lite for sub-second responses, Gemini 4 Hydrogen for frontier fallback)
    private val candidateModels = listOf(
        "gemini-flash-lite-latest",
        "gemini-3.5-flash-lite",
        "gemini-4-hydrogen",
        "gemini-3.1-flash-lite"
    )

    // Multimodal audio fallback models ordered strictly by verified audio speed (Gemini 4 Hydrogen is ~3-6x faster than Flash Lite for audio)
    private val audioCandidateModels = listOf(
        "gemini-4-hydrogen",
        "gemini-3.5-flash-lite",
        "gemini-flash-lite-latest"
    )

    /**
     * Translates English text to pure Devanagari Hindi, transliterating mill terms phonetically.
     */
    suspend fun translateEnglishToHinglish(englishText: String, apiKey: String): Result<String> {
        val request = RetrofitClient.createTranslateRequest(englishText)
        return executeWithFallback(
            apiKey = apiKey,
            request = request,
            entryType = EntryType.TRANSLATE_DECODE,
            inputText = englishText,
            models = candidateModels,
            allowOfflineFallback = true
        )
    }

    /**
     * Converts rough Hinglish speech text to a simple, direct English shift report.
     */
    suspend fun convertSpeechToReport(hinglishVoiceText: String, apiKey: String): Result<String> {
        val request = RetrofitClient.createReportRequest(hinglishVoiceText)
        return executeWithFallback(
            apiKey = apiKey,
            request = request,
            entryType = EntryType.DICTATE_REPORT,
            inputText = hinglishVoiceText,
            models = candidateModels,
            allowOfflineFallback = true
        )
    }

    /**
     * Ultra-fast Audio -> Shift Report pipeline (~3-4.5s total vs ~26s single-shot Flash-Lite audio):
     * Stage 1: gemini-3.5-transcribe (~2s) extracts exact Hinglish/Hindi transcript & notifies UI immediately.
     * Stage 2: gemini-flash-lite-latest (~1.3s) turns transcript into simple English + Hindi Word Meanings.
     * Fallback: gemini-4-hydrogen direct audio if transcription model is unavailable.
     */
    suspend fun convertAudioToReport(
        base64Audio: String,
        mimeType: String = "audio/mp4",
        apiKey: String,
        onTranscriptReady: ((String) -> Unit)? = null
    ): Result<String> {
        return withContext(Dispatchers.IO) {
            try {
                val transcribeReq = RetrofitClient.createTranscribeAudioRequest(base64Audio, mimeType)
                val transcribeResp = apiService.generateContent(
                    model = "gemini-3.5-transcribe",
                    apiKey = apiKey,
                    request = transcribeReq
                )

                if (transcribeResp.isSuccessful && transcribeResp.body() != null) {
                    val transcript = transcribeResp.body()?.extractText()?.trim()
                    if (!transcript.isNullOrBlank()) {
                        onTranscriptReady?.let { cb ->
                            withContext(Dispatchers.Main) { cb(transcript) }
                        }
                        val reportReq = RetrofitClient.createReportRequest(transcript)
                        val reportResult = executeWithFallback(
                            apiKey = apiKey,
                            request = reportReq,
                            entryType = EntryType.DICTATE_REPORT,
                            inputText = transcript,
                            models = candidateModels,
                            allowOfflineFallback = true
                        )
                        if (reportResult.isSuccess) {
                            val raw = reportResult.getOrThrow()
                            return@withContext Result.success("[HEARD]\n$transcript\n[REPORT]\n$raw")
                        }
                    }
                }
            } catch (e: Exception) {
                android.util.Log.w("MillMitra", "Fast transcribe pipeline fallback to Gemini 4 Hydrogen: ${e.message}")
            }

            // Fallback: Direct multimodal audio with Gemini 4 Hydrogen (~4-9s)
            val fallbackRequest = RetrofitClient.createAudioReportRequest(base64Audio, mimeType)
            executeWithFallback(
                apiKey = apiKey,
                request = fallbackRequest,
                entryType = EntryType.DICTATE_REPORT,
                inputText = "Voice Note (Audio)",
                models = audioCandidateModels,
                allowOfflineFallback = false
            )
        }
    }

    /**
     * Audits a draft shift report: Gemini fixes context/spelling/grammar and extracts equations,
     * while ReportVerifier computes exact BigDecimal / HH:MM math locally in Kotlin.
     */
    suspend fun verifyShiftReport(
        draftText: String,
        apiKey: String
    ): Result<com.millmitra.app.util.ReportVerifier.VerifiedReportResult> {
        return withContext(Dispatchers.IO) {
            val request = RetrofitClient.createVerifyReportRequest(draftText)
            var lastErrorMessage = "Failed to verify report."

            for (model in candidateModels) {
                try {
                    val modelRequest = adaptRequestForModel(model, request)
                    val response = apiService.generateContent(
                        model = model,
                        apiKey = apiKey,
                        request = modelRequest
                    )

                    if (response.isSuccessful && response.body() != null) {
                        val rawJson = response.body()?.extractText()
                        if (!rawJson.isNullOrBlank()) {
                            val verified = com.millmitra.app.util.ReportVerifier.parseAndVerify(draftText, rawJson)
                            saveHistoryEntry(
                                entryType = EntryType.VERIFY_REPORT,
                                inputText = draftText,
                                outputText = verified.correctedMessage,
                                detectedTags = if (verified.isAllGood) "ALL_GOOD" else "FIXES_${verified.totalFixesCount}"
                            )
                            return@withContext Result.success(verified)
                        } else {
                            lastErrorMessage = "AI returned an empty verification response."
                        }
                    } else {
                        val code = response.code()
                        val rawError = response.errorBody()?.string()
                        lastErrorMessage = parseUserFriendlyErrorMessage(code, rawError)

                        if (code == 400 && !lastErrorMessage.contains("API Key", ignoreCase = true) ||
                            code == 404 || code == 500 || code == 502 || code == 503 || code == 504) {
                            android.util.Log.w("MillMitra", "Verify model $model returned $code, trying fallback...")
                            continue
                        }
                        if (code == 400 || code == 401 || code == 403 || code == 429) {
                            return@withContext Result.failure(Exception(lastErrorMessage))
                        }
                    }
                } catch (e: IOException) {
                    lastErrorMessage = "Network error: Please check your internet connection and try again."
                } catch (e: Exception) {
                    lastErrorMessage = e.localizedMessage ?: "Unexpected error during report check."
                }
            }
            Result.failure(Exception(lastErrorMessage))
        }
    }

    /**
     * Adjusts thinkingLevel per model family so frontier models (Gemini 4 Hydrogen / 3.6 Flash)
     * never fail with INVALID_ARGUMENT when falling back from Flash Lite models.
     */
    private fun adaptRequestForModel(model: String, request: GeminiRequest): GeminiRequest {
        val requiresLowThinking = model.startsWith("gemini-4") ||
                model.contains("3.6-flash") ||
                model.contains("3.8-flash") ||
                model.contains("3.5-flash") && !model.contains("lite")

        val baseConfig = request.generationConfig ?: return request
        val targetLevel = if (requiresLowThinking) "low" else "minimal"
        val targetMaxTokens = if (requiresLowThinking) baseConfig.maxOutputTokens.coerceAtLeast(850) else baseConfig.maxOutputTokens

        return request.copy(
            generationConfig = baseConfig.copy(
                maxOutputTokens = targetMaxTokens,
                thinkingConfig = com.millmitra.app.data.remote.GeminiThinkingConfig(thinkingLevel = targetLevel)
            )
        )
    }

    /**
     * Executes Gemini API request with automatic model fallback cascade
     * and human-friendly error messages.
     */
    private suspend fun executeWithFallback(
        apiKey: String,
        request: GeminiRequest,
        entryType: EntryType,
        inputText: String,
        models: List<String> = candidateModels,
        allowOfflineFallback: Boolean = true
    ): Result<String> {
        return withContext(Dispatchers.IO) {
            var lastErrorMessage = "Failed to communicate with AI server."

            for (model in models) {
                try {
                    val modelRequest = adaptRequestForModel(model, request)
                    val response = apiService.generateContent(
                        model = model,
                        apiKey = apiKey,
                        request = modelRequest
                    )

                    if (response.isSuccessful && response.body() != null) {
                        val text = response.body()?.extractText()
                        if (!text.isNullOrBlank()) {
                            val parsed = com.millmitra.app.util.TextSanitizer.splitReportAndVocab(text)
                            val resolvedInput = parsed.heardText?.takeIf { it.isNotBlank() } ?: inputText
                            // Automatically record to 7-day local history (save the clean report)
                            saveHistoryEntry(
                                entryType = entryType,
                                inputText = resolvedInput,
                                outputText = parsed.reportText
                            )
                            return@withContext Result.success(text)
                        } else {
                            lastErrorMessage = "AI returned an empty response."
                        }
                    } else {
                        val code = response.code()
                        val rawError = response.errorBody()?.string()
                        lastErrorMessage = parseUserFriendlyErrorMessage(code, rawError)

                        // If model is 400 (unsupported param), 404, 429 (quota on specific preview), or 5xx, try next model
                        if (code == 400 && !lastErrorMessage.contains("API Key", ignoreCase = true) ||
                            code == 404 || code == 500 || code == 502 || code == 503 || code == 504) {
                            android.util.Log.w("MillMitra", "Model $model returned $code ($lastErrorMessage), trying fallback...")
                            continue
                        }

                        // For auth / invalid key errors or hard rate limits, don't retry with other models
                        if (code == 400 || code == 401 || code == 403 || code == 429) {
                            return@withContext Result.failure(Exception(lastErrorMessage))
                        }
                    }
                } catch (e: IOException) {
                    lastErrorMessage = "Network error: Please check your internet connection and try again."
                } catch (e: Exception) {
                    lastErrorMessage = e.localizedMessage ?: "Unexpected error during AI processing."
                }
            }

            if (allowOfflineFallback) {
                // Offline Resilience: If network is unreachable, provide offline paper mill dictionary fallback!
                try {
                    val offlineFallback = when (entryType) {
                        EntryType.TRANSLATE_DECODE -> com.millmitra.app.util.MillOfflineTranslator.decodeEnglishToHindiOffline(inputText)
                        EntryType.DICTATE_REPORT -> com.millmitra.app.util.MillOfflineTranslator.dictateHinglishToEnglishOffline(inputText)
                        EntryType.VERIFY_REPORT -> inputText
                    }
                    saveHistoryEntry(
                        entryType = entryType,
                        inputText = inputText,
                        outputText = offlineFallback
                    )
                    return@withContext Result.success(offlineFallback)
                } catch (e: Exception) {
                    return@withContext Result.failure(Exception(lastErrorMessage))
                }
            } else {
                return@withContext Result.failure(Exception(lastErrorMessage))
            }
        }
    }

    /**
     * Parses raw API error responses into clear, actionable, user-friendly messages.
     */
    private fun parseUserFriendlyErrorMessage(code: Int, rawBody: String?): String {
        var apiMessage = ""
        if (!rawBody.isNullOrBlank()) {
            try {
                val json = JSONObject(rawBody)
                if (json.has("error")) {
                    val errObj = json.getJSONObject("error")
                    apiMessage = errObj.optString("message", "")
                }
            } catch (e: Exception) {
                // Ignore JSON parse errors
            }
        }

        return when (code) {
            400 -> {
                if (apiMessage.contains("API_KEY_INVALID", ignoreCase = true) || 
                    apiMessage.contains("key not valid", ignoreCase = true)) {
                    "Invalid Gemini API Key. Please verify your API key in MillMitra settings."
                } else if (apiMessage.isNotBlank()) {
                    "Request Error: $apiMessage"
                } else {
                    "Request format was not accepted by the AI service."
                }
            }
            401, 403 -> "API Key unauthorized or expired. Please enter a valid Gemini API key in MillMitra settings."
            404 -> "AI model temporarily unavailable. Please try again."
            429 -> "Gemini API rate limit exceeded. Please wait a moment and try again."
            500, 503 -> "Google Gemini service is momentarily busy. Please try again in a few seconds."
            else -> if (apiMessage.isNotBlank()) apiMessage else "Server error ($code). Please try again."
        }
    }

    /**
     * Stores entry in local Room database and triggers an auto-pruning of records older than 7 days.
     */
    suspend fun saveHistoryEntry(
        entryType: EntryType,
        inputText: String,
        outputText: String,
        detectedTags: String? = null
    ): Long {
        return withContext(Dispatchers.IO) {
            // Prune records older than 7 days first
            val cutoff = MillMitraDatabase.getSevenDayCutoffTimestamp()
            millEntryDao.pruneOldRecords(cutoff)

            val entry = MillEntry(
                entryType = entryType,
                inputText = inputText,
                outputText = outputText,
                timestamp = System.currentTimeMillis(),
                detectedTags = detectedTags
            )
            millEntryDao.insertEntry(entry)
        }
    }

    /**
     * Flow of history records strictly within the 7-day retention period.
     */
    fun get7DayHistory(): Flow<List<MillEntry>> {
        val cutoff = MillMitraDatabase.getSevenDayCutoffTimestamp()
        return millEntryDao.getEntriesWithinLast7Days(cutoff)
    }

    /**
     * Manual trigger to prune records older than 7 days.
     */
    suspend fun pruneOldRecords(): Int {
        return withContext(Dispatchers.IO) {
            val cutoff = MillMitraDatabase.getSevenDayCutoffTimestamp()
            millEntryDao.pruneOldRecords(cutoff)
        }
    }

    suspend fun deleteEntryById(id: Long) {
        withContext(Dispatchers.IO) {
            millEntryDao.deleteEntryById(id)
        }
    }

    suspend fun clearAllHistory() {
        withContext(Dispatchers.IO) {
            millEntryDao.clearAllHistory()
        }
    }
}
