package com.millmitra.app.util

import android.content.Context
import android.media.MediaRecorder
import android.os.Build
import android.util.Base64
import java.io.File
import kotlin.math.ln

/**
 * Direct MediaRecorder wrapper for MillMitra's unlimited-duration dictation.
 * Records compressed AAC (.m4a, audio/mp4) locally inside the foreground service
 * so speech is never cut off during pauses or longer 10s-120s shift walkthroughs.
 */
class MillAudioRecorder(private val context: Context) {

    private var recorder: MediaRecorder? = null
    private var outputFile: File? = null
    var isRecording: Boolean = false
        private set

    fun startRecording(): Result<File> {
        cleanupInternal()

        val tempFile = File(context.cacheDir, "mill_note_${System.currentTimeMillis()}.m4a")
        val audioSources = listOf(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC
        )

        var lastError: Exception? = null
        for (source in audioSources) {
            try {
                val mediaRecorder = createMediaRecorder().apply {
                    setAudioSource(source)
                    setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                    setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                    setAudioChannels(1)
                    setAudioSamplingRate(16000)
                    setAudioEncodingBitRate(32000)
                    setOutputFile(tempFile.absolutePath)
                    prepare()
                    start()
                }
                recorder = mediaRecorder
                outputFile = tempFile
                isRecording = true
                return Result.success(tempFile)
            } catch (e: Exception) {
                lastError = e
                try {
                    recorder?.release()
                } catch (_: Exception) {}
                recorder = null
            }
        }

        if (tempFile.exists()) {
            tempFile.delete()
        }
        return Result.failure(lastError ?: IllegalStateException("Unable to initialize microphone"))
    }

    /**
     * Returns smoothed mic level on a 0..100 scale for live UI feedback.
     */
    fun getNormalizedAmplitude(): Int {
        if (!isRecording) return 0
        return try {
            val raw = recorder?.maxAmplitude ?: 0
            if (raw <= 1) return 4
            // Logarithmic scale maps typical voice amplitudes (200..25000) into 10..100 cleanly
            val db = 20.0 * ln(raw.toDouble()) / ln(10.0)
            (((db - 40.0) / 50.0) * 90.0 + 10.0).toInt().coerceIn(6, 100)
        } catch (_: Exception) {
            8
        }
    }

    /**
     * Stops active recording and returns the recorded file if valid, or null if too short/empty.
     */
    fun stopRecording(): File? {
        val currentRecorder = recorder
        val file = outputFile
        recorder = null
        isRecording = false

        if (currentRecorder != null) {
            try {
                currentRecorder.stop()
            } catch (_: RuntimeException) {
                // Happens if stopped immediately (< ~300ms) before any audio frame is flushed
                file?.delete()
                outputFile = null
                try {
                    currentRecorder.release()
                } catch (_: Exception) {}
                return null
            } catch (_: Exception) {
                file?.delete()
                outputFile = null
                try {
                    currentRecorder.release()
                } catch (_: Exception) {}
                return null
            }

            try {
                currentRecorder.release()
            } catch (_: Exception) {}
        }

        outputFile = null
        return if (file != null && file.exists() && file.length() > 512) file else {
            file?.delete()
            null
        }
    }

    fun cancelRecording() {
        val file = stopRecording()
        file?.delete()
    }

    private fun cleanupInternal() {
        if (recorder != null) {
            cancelRecording()
        }
        outputFile?.delete()
        outputFile = null
        isRecording = false
    }

    @Suppress("DEPRECATION")
    private fun createMediaRecorder(): MediaRecorder {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            MediaRecorder(context)
        } else {
            MediaRecorder()
        }
    }

    companion object {
        fun encodeFileToBase64AndDelete(file: File): String {
            return try {
                val bytes = file.readBytes()
                Base64.encodeToString(bytes, Base64.NO_WRAP)
            } finally {
                file.delete()
            }
        }
    }
}
