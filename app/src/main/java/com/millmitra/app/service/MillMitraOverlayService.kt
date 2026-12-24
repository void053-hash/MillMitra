package com.millmitra.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.provider.Settings
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import com.millmitra.app.MillMitraApp
import com.millmitra.app.R
import com.millmitra.app.ui.MainActivity
import com.millmitra.app.util.MillAudioRecorder
import com.millmitra.app.util.TextSanitizer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Foreground Service hosting the MillMitra floating draggable bubble
 * and response card overlay.
 */
class MillMitraOverlayService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var windowManager: WindowManager

    // Overlay Views
    private var bubbleView: View? = null
    private var cardView: View? = null

    // WindowManager LayoutParams
    private lateinit var bubbleParams: WindowManager.LayoutParams
    private lateinit var cardParams: WindowManager.LayoutParams

    // Card UI references
    private var tvModeBadge: TextView? = null
    private var tvInputPreview: TextView? = null
    private var scrollOutputContainer: View? = null
    private var tvOutputText: EditText? = null
    private var btnCornerCopy: ImageButton? = null
    private var tvVerifyBanner: TextView? = null
    private var layoutVerifyChanges: View? = null
    private var layoutVerifyItemsContainer: android.widget.LinearLayout? = null
    private var progressBar: ProgressBar? = null
    private var btnCopyClipboard: Button? = null
    private var btnShareWhatsApp: Button? = null
    private var btnLaunchSystemVoice: Button? = null
    private var layoutVocabulary: View? = null
    private var tvVocabContent: TextView? = null
    private var layoutDecodeInput: View? = null
    private var etInputText: EditText? = null
    private var btnPasteClipboard: View? = null
    private var btnClearInput: View? = null
    private var btnTranslateAction: Button? = null

    private enum class InputBoxMode { DECODE, VERIFY }
    private var currentInputBoxMode = InputBoxMode.DECODE

    // Unlimited Recording Studio UI references
    private var layoutRecordingStudio: View? = null
    private var tvRecordingTimer: TextView? = null
    private var pbMicLevel: ProgressBar? = null
    private var btnCancelRecording: Button? = null
    private var btnStopRecording: Button? = null

    // Direct MediaRecorder engine (eliminates 5-10s speech dialog timeout)
    private val audioRecorder by lazy { MillAudioRecorder(applicationContext ?: this) }
    private var recordingTickerJob: Job? = null
    private var recordingStartTimeMs: Long = 0L

    private var isCardShowing = false

    private val hideDismissRunnable = Runnable {
        bubbleView?.findViewById<ImageButton>(R.id.btnDismissOverlay)?.let { dismissView ->
            dismissView.animate().alpha(0f).setDuration(200).withEndAction {
                dismissView.visibility = View.GONE
            }.start()
        }
    }

    // App repository & settings
    private val app by lazy { MillMitraApp.instance }
    private val repository by lazy { app.repository }
    private val clipboardManager by lazy {
        getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        try {
            // Must start foreground notification immediately to satisfy Android foreground service policy
            createNotificationChannel()
            startForegroundServiceWithNotification()

            windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager

            // Guard against missing overlay permission to prevent BadTokenException crash
            if (!Settings.canDrawOverlays(this)) {
                Toast.makeText(this, "Please allow 'Display over other apps' in Settings first.", Toast.LENGTH_LONG).show()
                stopSelf()
                return
            }

            isRunning = true

            initBubbleView()
            initCardView()
        } catch (e: Exception) {
            android.util.Log.e("MillMitra", "Critical error in onCreate", e)
            Toast.makeText(this, "Service start error: ${e.localizedMessage}", Toast.LENGTH_LONG).show()
            stopSelf()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_SERVICE -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_OPEN_DECODE -> {
                openDecodeMode()
            }
            ACTION_OPEN_VERIFY -> {
                openVerifyMode()
            }
            ACTION_START_DICTATE -> {
                handleDictateAction()
            }
            ACTION_PROCESS_VOICE_TEXT -> {
                val spokenText = intent.getStringExtra(EXTRA_VOICE_TEXT)
                if (!spokenText.isNullOrBlank()) {
                    processRecognizedVoiceText(spokenText)
                }
            }
        }
        return START_STICKY
    }

    /**
     * Initializes the floating draggable bubble widget.
     */
    private fun initBubbleView() {
        try {
            val themedContext = androidx.appcompat.view.ContextThemeWrapper(this, R.style.Theme_MillMitra)
            val layoutInflater = LayoutInflater.from(themedContext)
            bubbleView = layoutInflater.inflate(R.layout.overlay_bubble, null)

            val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            }

            val displayMetrics = resources.displayMetrics
            val screenHeight = displayMetrics.heightPixels

            bubbleParams = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                overlayType,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = 16
                // Center vertically on the left edge of the screen so thumb can easily reach it
                y = (screenHeight / 2) - (45 * displayMetrics.density).toInt()
            }

            val ivDragHandle = bubbleView?.findViewById<ImageView>(R.id.ivDragHandle)
            val btnTranslate = bubbleView?.findViewById<ImageButton>(R.id.btnActionTranslate)
            val btnMic = bubbleView?.findViewById<ImageButton>(R.id.btnActionMic)
            val btnVerify = bubbleView?.findViewById<ImageButton>(R.id.btnActionVerify)
            val btnDismiss = bubbleView?.findViewById<ImageButton>(R.id.btnDismissOverlay)

            // Cohesive Executive Slate Palette for floating capsule dock
            ivDragHandle?.setColorFilter(android.graphics.Color.parseColor("#94A3B8"))
            btnTranslate?.setColorFilter(android.graphics.Color.parseColor("#60A5FA"))
            btnMic?.setColorFilter(android.graphics.Color.parseColor("#34D399"))
            btnVerify?.setColorFilter(android.graphics.Color.parseColor("#FBBF24"))
            btnDismiss?.setColorFilter(android.graphics.Color.WHITE)

            // Reveal dismiss button on tap & hold (long press)
            val showDismissAction = {
                btnDismiss?.let { dismissView ->
                    if (dismissView.visibility != View.VISIBLE) {
                        dismissView.visibility = View.VISIBLE
                        dismissView.alpha = 0f
                        dismissView.animate().alpha(1f).setDuration(200).start()
                        Toast.makeText(this, "Tap ✕ to close floating assistant", Toast.LENGTH_SHORT).show()

                        dismissView.removeCallbacks(hideDismissRunnable)
                        dismissView.postDelayed(hideDismissRunnable, 5000)
                    }
                }
            }

            // Setup drag-and-snap gesture handling across the entire floating capsule dock
            val draggableBubble = bubbleView as? com.millmitra.app.ui.view.DraggableBubbleLayout
            draggableBubble?.setup(windowManager, bubbleParams)
            draggableBubble?.setOnClickListener {
                toggleCardVisibility()
            }
            draggableBubble?.setOnBubbleLongClickListener {
                showDismissAction()
            }

            ivDragHandle?.setOnClickListener {
                toggleCardVisibility()
            }
            ivDragHandle?.setOnLongClickListener {
                showDismissAction()
                true
            }

            // Dismiss Button Action
            btnDismiss?.setOnClickListener {
                Toast.makeText(this, "MillMitra assistant closed", Toast.LENGTH_SHORT).show()
                stopSelf()
            }

            // Translate / Decode Action
            btnTranslate?.setOnClickListener {
                openDecodeMode()
            }

            // Dictate / Unlimited Voice Recording Action
            btnMic?.setOnClickListener {
                handleDictateAction()
            }

            // Check & Verify Shift Report Action (Math + Spelling + Grammar)
            btnVerify?.setOnClickListener {
                openVerifyMode()
            }

            windowManager.addView(bubbleView, bubbleParams)
        } catch (e: Exception) {
            android.util.Log.e("MillMitra", "Failed to initBubbleView", e)
            Toast.makeText(this, "Failed to display overlay: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    /**
     * Initializes the floating dismissible pop-up card.
     */
    private fun initCardView() {
        try {
            val themedContext = androidx.appcompat.view.ContextThemeWrapper(this, R.style.Theme_MillMitra)
            val layoutInflater = LayoutInflater.from(themedContext)
            cardView = layoutInflater.inflate(R.layout.overlay_popup_card, null)

            val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            }

            val displayMetrics = resources.displayMetrics
            val maxAllowedWidth = (380 * displayMetrics.density).toInt()
            val screenTargetWidth = (displayMetrics.widthPixels * 0.92f).toInt()
            val cardWidth = screenTargetWidth.coerceAtMost(maxAllowedWidth)

            cardParams = WindowManager.LayoutParams(
                cardWidth,
                WindowManager.LayoutParams.WRAP_CONTENT,
                overlayType,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.CENTER
            }

            tvModeBadge = cardView?.findViewById(R.id.tvModeBadge)
            tvInputPreview = cardView?.findViewById(R.id.tvInputPreview)
            scrollOutputContainer = cardView?.findViewById(R.id.scrollOutputContainer)
            tvOutputText = cardView?.findViewById(R.id.tvOutputText)
            btnCornerCopy = cardView?.findViewById(R.id.btnCornerCopy)
            tvVerifyBanner = cardView?.findViewById(R.id.tvVerifyBanner)
            layoutVerifyChanges = cardView?.findViewById(R.id.layoutVerifyChanges)
            layoutVerifyItemsContainer = cardView?.findViewById(R.id.layoutVerifyItemsContainer)
            progressBar = cardView?.findViewById(R.id.progressBar)
            btnCopyClipboard = cardView?.findViewById(R.id.btnCopyClipboard)
            btnShareWhatsApp = cardView?.findViewById(R.id.btnShareWhatsApp)
            btnLaunchSystemVoice = cardView?.findViewById(R.id.btnLaunchSystemVoice)
            btnLaunchSystemVoice?.setOnClickListener {
                handleDictateAction()
            }
            layoutVocabulary = cardView?.findViewById(R.id.layoutVocabulary)
            tvVocabContent = cardView?.findViewById(R.id.tvVocabContent)
            layoutDecodeInput = cardView?.findViewById(R.id.layoutDecodeInput)
            etInputText = cardView?.findViewById(R.id.etInputText)
            btnPasteClipboard = cardView?.findViewById(R.id.btnPasteClipboard)
            btnClearInput = cardView?.findViewById(R.id.btnClearInput)
            btnTranslateAction = cardView?.findViewById(R.id.btnTranslateAction)

            // Explicitly tint the corner Copy icon in royal indigo so it never renders white-on-white in Service overlays
            btnCornerCopy?.setColorFilter(android.graphics.Color.parseColor("#4F46E5"))

            val copyOutputAction = {
                val textToCopy = tvOutputText?.text?.toString()
                if (!textToCopy.isNullOrBlank()) {
                    val sanitized = TextSanitizer.sanitizeForDisplay(textToCopy)
                    val clip = ClipData.newPlainText("MillMitra", sanitized)
                    clipboardManager.setPrimaryClip(clip)
                    Toast.makeText(this, getString(R.string.copied), Toast.LENGTH_SHORT).show()

                    // Delightful 1.2s emerald confirmation flash on the corner copy icon
                    btnCornerCopy?.let { btn ->
                        btn.setImageResource(R.drawable.ic_check_shield)
                        btn.setColorFilter(android.graphics.Color.parseColor("#059669"))
                        btn.postDelayed({
                            btn.setImageResource(R.drawable.ic_copy)
                            btn.setColorFilter(android.graphics.Color.parseColor("#4F46E5"))
                        }, 1200L)
                    }
                }
            }
            btnCornerCopy?.setOnClickListener { copyOutputAction() }

            layoutRecordingStudio = cardView?.findViewById(R.id.layoutRecordingStudio)
            tvRecordingTimer = cardView?.findViewById(R.id.tvRecordingTimer)
            pbMicLevel = cardView?.findViewById(R.id.pbMicLevel)
            btnCancelRecording = cardView?.findViewById(R.id.btnCancelRecording)
            btnStopRecording = cardView?.findViewById(R.id.btnStopRecording)

            btnCancelRecording?.setOnClickListener {
                cancelActiveRecording()
                hideCard()
            }
            btnStopRecording?.setOnClickListener {
                stopAndConvertRecording()
            }

            val btnClose = cardView?.findViewById<ImageButton>(R.id.btnCloseCard)

            btnClose?.setOnClickListener {
                hideCard()
            }

            btnPasteClipboard?.setOnClickListener {
                try {
                    val clip = clipboardManager.primaryClip
                    val clipText = if (clip != null && clip.itemCount > 0) {
                        clip.getItemAt(0)?.text?.toString()?.trim()
                    } else null

                    if (!clipText.isNullOrBlank()) {
                        etInputText?.setText(clipText)
                        etInputText?.setSelection(clipText.length)
                        Toast.makeText(this, "Message pasted!", Toast.LENGTH_SHORT).show()
                    } else {
                        Toast.makeText(this, "Clipboard is empty. Copy a message in WhatsApp first!", Toast.LENGTH_SHORT).show()
                    }
                } catch (e: Exception) {
                    Toast.makeText(this, "Could not access clipboard: ${e.message}", Toast.LENGTH_SHORT).show()
                }
            }

            btnClearInput?.setOnClickListener {
                etInputText?.setText("")
                tvOutputText?.setText("")
                scrollOutputContainer?.visibility = View.GONE
                btnCornerCopy?.visibility = View.GONE
                tvVerifyBanner?.visibility = View.GONE
                layoutVerifyChanges?.visibility = View.GONE
                layoutVerifyItemsContainer?.removeAllViews()
                layoutVocabulary?.visibility = View.GONE
                tvVocabContent?.text = ""
                btnCopyClipboard?.visibility = View.GONE
                btnShareWhatsApp?.visibility = View.GONE
            }

            btnTranslateAction?.setOnClickListener {
                when (currentInputBoxMode) {
                    InputBoxMode.DECODE -> executeDecodeTranslation()
                    InputBoxMode.VERIFY -> executeVerifyReport()
                }
            }

            btnCopyClipboard?.setOnClickListener {
                val textToCopy = tvOutputText?.text?.toString()
                if (!textToCopy.isNullOrBlank()) {
                    val sanitized = TextSanitizer.sanitizeForDisplay(textToCopy)
                    val clip = ClipData.newPlainText("MillMitra", sanitized)
                    clipboardManager.setPrimaryClip(clip)
                    Toast.makeText(this, getString(R.string.copied), Toast.LENGTH_SHORT).show()
                }
            }

            btnShareWhatsApp?.setOnClickListener {
                val textToShare = tvOutputText?.text?.toString()
                if (!textToShare.isNullOrBlank()) {
                    val sanitized = TextSanitizer.sanitizeForDisplay(textToShare)
                    val sendIntent = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_TEXT, sanitized)
                        setPackage("com.whatsapp")
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK
                    }
                    try {
                        startActivity(sendIntent)
                        hideCard()
                    } catch (e: Exception) {
                        val chooser = Intent.createChooser(
                            Intent(Intent.ACTION_SEND).apply {
                                type = "text/plain"
                                putExtra(Intent.EXTRA_TEXT, sanitized)
                            },
                            "Share via WhatsApp"
                        ).apply {
                            flags = Intent.FLAG_ACTIVITY_NEW_TASK
                        }
                        startActivity(chooser)
                        hideCard()
                    }
                }
            }
        } catch (e: Exception) {
            android.util.Log.e("MillMitra", "Failed to initCardView", e)
        }
    }

    /**
     * Action 1: Opens Decode Mode in the overlay card allowing user to paste or type an English mill message.
     */
    private fun openDecodeMode() {
        val apiKey = app.getApiKey()
        if (apiKey.isBlank() || apiKey == "YOUR_GEMINI_API_KEY_HERE") {
            showCard(
                modeTitle = "Setup Required",
                inputPreview = "Gemini API Key missing",
                initialOutput = "Please open the MillMitra app to configure your Gemini API Key.",
                showProgress = false,
                isDecodeMode = false
            )
            return
        }

        if (currentInputBoxMode != InputBoxMode.DECODE) {
            etInputText?.setText("")
        }
        // Auto pre-fill if clipboard currently has English text and input is empty
        try {
            val clip = clipboardManager.primaryClip
            val clipboardText = if (clip != null && clip.itemCount > 0) {
                clip.getItemAt(0)?.text?.toString()?.trim()
            } else null

            if (!clipboardText.isNullOrBlank() && etInputText?.text.isNullOrBlank()) {
                etInputText?.setText(clipboardText)
                etInputText?.setSelection(clipboardText.length)
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }

        currentInputBoxMode = InputBoxMode.DECODE
        etInputText?.hint = "Paste or type English message here..."
        btnTranslateAction?.text = "Decode (अर्थ)"
        btnTranslateAction?.setBackgroundResource(R.drawable.bg_button)

        showCard(
            modeTitle = "Decode: English ➔ Hindi",
            inputPreview = "",
            initialOutput = "",
            showProgress = false,
            isDecodeMode = true
        )
    }

    /**
     * Action 3: Opens Report Check Mode so Dad can paste a draft shift report and verify
     * spelling, grammar, paper mill terminology, and exact 3-shift math totals.
     */
    private fun openVerifyMode() {
        val apiKey = app.getApiKey()
        if (apiKey.isBlank() || apiKey == "YOUR_GEMINI_API_KEY_HERE") {
            showCard(
                modeTitle = "Setup Required",
                inputPreview = "Gemini API Key missing",
                initialOutput = "Please open the MillMitra app to configure your Gemini API Key.",
                showProgress = false,
                isDecodeMode = false
            )
            return
        }

        // Always open Check Shift Report with a clean empty box (user taps Paste when ready)
        etInputText?.setText("")
        currentInputBoxMode = InputBoxMode.VERIFY
        etInputText?.hint = "Tap Paste below or type your draft shift report..."
        btnTranslateAction?.text = "Check (जाँचें)"
        btnTranslateAction?.setBackgroundResource(R.drawable.bg_button_amber)

        showCard(
            modeTitle = "Check: Math & Spelling",
            inputPreview = "",
            initialOutput = "",
            showProgress = false,
            isDecodeMode = true
        )
    }

    /**
     * Runs contextual spelling, grammar, shorthand & deterministic BigDecimal math verification.
     */
    private fun executeVerifyReport() {
        val draftReport = etInputText?.text?.toString()?.trim()
        if (draftReport.isNullOrBlank()) {
            Toast.makeText(this, "Please paste or type your draft report first", Toast.LENGTH_SHORT).show()
            return
        }

        val apiKey = app.getApiKey()
        if (apiKey.isBlank() || apiKey == "YOUR_GEMINI_API_KEY_HERE") {
            Toast.makeText(this, "Please configure your Gemini API Key in MillMitra", Toast.LENGTH_SHORT).show()
            return
        }

        hideKeyboard()
        progressBar?.visibility = View.VISIBLE
        tvVerifyBanner?.visibility = View.GONE
        layoutVerifyChanges?.visibility = View.GONE
        layoutVerifyItemsContainer?.removeAllViews()
        layoutVocabulary?.visibility = View.GONE
        btnCornerCopy?.visibility = View.GONE
        btnCopyClipboard?.visibility = View.GONE
        btnShareWhatsApp?.visibility = View.GONE
        scrollOutputContainer?.visibility = View.VISIBLE
        tvOutputText?.setText("Checking shift totals, spelling & grammar...")

        serviceScope.launch {
            val result = repository.verifyShiftReport(draftReport, apiKey)
            progressBar?.visibility = View.GONE

            result.onSuccess { verified ->
                tvOutputText?.setText(verified.correctedMessage)
                scrollOutputContainer?.visibility = View.VISIBLE
                btnCornerCopy?.visibility = View.VISIBLE
                btnCopyClipboard?.text = getString(R.string.copy_to_clipboard)
                btnCopyClipboard?.visibility = View.VISIBLE
                btnShareWhatsApp?.visibility = View.VISIBLE

                if (verified.isAllGood) {
                    tvModeBadge?.text = "Report Verified ✓"
                    tvVerifyBanner?.text = "✅ सब सही है! कोई गलती नहीं मिली।"
                    tvVerifyBanner?.setTextColor(android.graphics.Color.parseColor("#065F46"))
                    tvVerifyBanner?.setBackgroundResource(R.drawable.bg_verify_ok_banner)
                    tvVerifyBanner?.visibility = View.VISIBLE
                } else {
                    val count = verified.totalFixesCount.coerceAtLeast(1)
                    tvModeBadge?.text = "Corrections Ready"
                    tvVerifyBanner?.text = if (verified.hasMathErrors) {
                        "⚠️ गणित व टेक्स्ट में $count सुधार मिले — नीचे जाँचें"
                    } else {
                        "⚠️ $count छोटे सुधार मिले — नीचे जाँचें"
                    }
                    tvVerifyBanner?.setTextColor(android.graphics.Color.parseColor("#92400E"))
                    tvVerifyBanner?.setBackgroundResource(R.drawable.bg_verify_warn_banner)
                    tvVerifyBanner?.visibility = View.VISIBLE
                }

                renderVerifyChanges(verified)
            }.onFailure { error ->
                tvVerifyBanner?.visibility = View.GONE
                layoutVerifyChanges?.visibility = View.GONE
                btnCornerCopy?.visibility = View.GONE
                scrollOutputContainer?.visibility = View.VISIBLE
                tvOutputText?.setText("Error: ${error.localizedMessage ?: "Failed to check report."}")
            }
        }
    }

    private fun renderVerifyChanges(verified: com.millmitra.app.util.ReportVerifier.VerifiedReportResult) {
        val container = layoutVerifyItemsContainer ?: return
        container.removeAllViews()

        val hasAnyLine = verified.mathLines.isNotEmpty() ||
                verified.textChangesHi.isNotEmpty() ||
                verified.contextNotesHi.isNotEmpty()

        if (!hasAnyLine) {
            layoutVerifyChanges?.visibility = View.GONE
            return
        }

        val density = resources.displayMetrics.density
        val padH = (11 * density).toInt()
        val padV = (7 * density).toInt()
        val marginB = (6 * density).toInt()

        fun addRow(text: String, bgRes: Int, textColorHex: String) {
            val tv = TextView(container.context).apply {
                this.text = text
                textSize = 13f
                setTextColor(android.graphics.Color.parseColor(textColorHex))
                setBackgroundResource(bgRes)
                setPadding(padH, padV, padH, padV)
                setLineSpacing(2 * density, 1f)
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = marginB
                }
            }
            container.addView(tv)
        }

        // Math lines first so calculation mismatches pop immediately
        for (math in verified.mathLines) {
            if (!math.isCorrect) {
                addRow("🧮 ${math.hindiText}", R.drawable.bg_math_error_pill, "#991B1B")
            } else {
                addRow("✅ ${math.hindiText}", R.drawable.bg_verify_ok_banner, "#065F46")
            }
        }

        // Spelling & grammar fixes
        for (change in verified.textChangesHi) {
            addRow("✏️ $change", R.drawable.bg_verify_warn_banner, "#78350F")
        }

        // Context / missing unit tips
        for (note in verified.contextNotesHi) {
            addRow("ℹ️ $note", R.drawable.bg_vocab_box, "#1E3A8A")
        }

        layoutVerifyChanges?.visibility = View.VISIBLE
    }

    /**
     * Executes translation of the message currently inside etInputText.
     */
    private fun executeDecodeTranslation() {
        val textToTranslate = etInputText?.text?.toString()?.trim()
        if (textToTranslate.isNullOrBlank()) {
            Toast.makeText(this, "Please paste or type an English message first", Toast.LENGTH_SHORT).show()
            return
        }

        val apiKey = app.getApiKey()
        if (apiKey.isBlank() || apiKey == "YOUR_GEMINI_API_KEY_HERE") {
            Toast.makeText(this, "Please configure your Gemini API Key in MillMitra", Toast.LENGTH_SHORT).show()
            return
        }

        hideKeyboard()
        progressBar?.visibility = View.VISIBLE
        scrollOutputContainer?.visibility = View.VISIBLE
        tvOutputText?.setText("Decoding message with mill terms preserved...")
        layoutVocabulary?.visibility = View.GONE
        tvVocabContent?.text = ""

        serviceScope.launch {
            val result = repository.translateEnglishToHinglish(textToTranslate, apiKey)
            progressBar?.visibility = View.GONE
            result.onSuccess { translatedText ->
                val parsed = TextSanitizer.splitReportAndVocab(translatedText)
                scrollOutputContainer?.visibility = View.VISIBLE
                tvOutputText?.setText(parsed.reportText)
                btnCopyClipboard?.text = getString(R.string.copy_to_clipboard)
                btnCopyClipboard?.visibility = View.VISIBLE
                btnShareWhatsApp?.visibility = View.VISIBLE
                if (!parsed.vocabText.isNullOrBlank()) {
                    tvVocabContent?.text = parsed.vocabText
                    layoutVocabulary?.visibility = View.VISIBLE
                } else {
                    layoutVocabulary?.visibility = View.GONE
                }
            }.onFailure { error ->
                btnCopyClipboard?.visibility = View.GONE
                btnShareWhatsApp?.visibility = View.GONE
                layoutVocabulary?.visibility = View.GONE
                scrollOutputContainer?.visibility = View.VISIBLE
                tvOutputText?.setText("Error: ${error.localizedMessage ?: "Failed to decode message."}")
            }
        }
    }

    /**
     * Action 2: Unlimited in-overlay audio recording sent directly to multimodal Gemini models.
     * Eliminates Android SpeechRecognizer 5-10s cutoffs and stays right over the current app.
     */
    private fun handleDictateAction() {
        if (audioRecorder.isRecording) {
            stopAndConvertRecording()
            return
        }

        val apiKey = app.getApiKey()
        if (apiKey.isBlank() || apiKey == "YOUR_GEMINI_API_KEY_HERE") {
            showCard(
                modeTitle = "Setup Required",
                inputPreview = "Gemini API Key missing",
                initialOutput = "Please open the MillMitra app to configure your Gemini API Key.",
                showProgress = false
            )
            return
        }

        if (androidx.core.content.ContextCompat.checkSelfPermission(this, android.Manifest.permission.RECORD_AUDIO)
            != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            showCard(
                modeTitle = "Microphone Permission Required",
                inputPreview = "Permission required for voice notes",
                initialOutput = "Please open the MillMitra app and tap 'Enable' for Microphone Access.",
                showProgress = false
            )
            return
        }

        startUnlimitedRecording()
    }

    private fun startUnlimitedRecording() {
        val startResult = audioRecorder.startRecording()
        if (startResult.isFailure) {
            val err = startResult.exceptionOrNull()?.localizedMessage ?: "Mic busy"
            showCard(
                modeTitle = "Microphone Notice",
                inputPreview = "Could not start recording",
                initialOutput = "Microphone could not be opened ($err). Close any other recording/call app and try again.",
                showProgress = false
            )
            btnLaunchSystemVoice?.text = "🎙️ Try Recording Again"
            btnLaunchSystemVoice?.visibility = View.VISIBLE
            return
        }

        recordingStartTimeMs = System.currentTimeMillis()
        updateDockRecordingVisual(true)

        (bubbleView as? com.millmitra.app.ui.view.DraggableBubbleLayout)?.setRecordingActive(true)
        tvModeBadge?.text = "Dictate: Unlimited Voice Note"
        tvInputPreview?.visibility = View.GONE
        tvVerifyBanner?.visibility = View.GONE
        layoutVerifyChanges?.visibility = View.GONE
        layoutVerifyItemsContainer?.removeAllViews()
        btnCornerCopy?.visibility = View.GONE
        layoutDecodeInput?.visibility = View.GONE
        scrollOutputContainer?.visibility = View.GONE
        layoutVocabulary?.visibility = View.GONE
        progressBar?.visibility = View.GONE
        btnCopyClipboard?.visibility = View.GONE
        btnShareWhatsApp?.visibility = View.GONE
        btnLaunchSystemVoice?.visibility = View.GONE
        layoutRecordingStudio?.visibility = View.VISIBLE
        tvRecordingTimer?.text = "00:00"
        pbMicLevel?.progress = 10

        cardParams.gravity = Gravity.CENTER
        cardParams.y = 0
        cardParams.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        cardParams.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_UNSPECIFIED
        showCardIfNotShowing()

        recordingTickerJob?.cancel()
        recordingTickerJob = serviceScope.launch {
            while (isActive && audioRecorder.isRecording) {
                val elapsedSec = ((System.currentTimeMillis() - recordingStartTimeMs) / 1000L).toInt()
                val mins = elapsedSec / 60
                val secs = elapsedSec % 60
                tvRecordingTimer?.text = String.format(java.util.Locale.US, "%02d:%02d", mins, secs)
                pbMicLevel?.progress = audioRecorder.getNormalizedAmplitude()
                delay(100L)
            }
        }
    }

    private fun cancelActiveRecording() {
        recordingTickerJob?.cancel()
        recordingTickerJob = null
        audioRecorder.cancelRecording()
        updateDockRecordingVisual(false)
        (bubbleView as? com.millmitra.app.ui.view.DraggableBubbleLayout)?.setRecordingActive(false)
        layoutRecordingStudio?.visibility = View.GONE
    }

    private fun stopAndConvertRecording() {
        recordingTickerJob?.cancel()
        recordingTickerJob = null
        updateDockRecordingVisual(false)
        (bubbleView as? com.millmitra.app.ui.view.DraggableBubbleLayout)?.setRecordingActive(false)

        val audioFile = audioRecorder.stopRecording()
        layoutRecordingStudio?.visibility = View.GONE

        if (audioFile == null) {
            showCard(
                modeTitle = "Recording Too Short",
                inputPreview = "No audio captured",
                initialOutput = "Tap the button below and speak your shift note, then tap 'Stop & Convert' when finished.",
                showProgress = false
            )
            btnLaunchSystemVoice?.text = "🎙️ Record Shift Note (No Time Limit)"
            btnLaunchSystemVoice?.visibility = View.VISIBLE
            return
        }

        tvModeBadge?.text = "Converting Shift Report..."
        tvInputPreview?.visibility = View.VISIBLE
        tvInputPreview?.text = "Processing your recorded voice note with Gemini..."
        scrollOutputContainer?.visibility = View.VISIBLE
        tvOutputText?.setText("Understanding your Hindi/Hinglish note and formatting clean English...")
        progressBar?.visibility = View.VISIBLE
        btnCopyClipboard?.visibility = View.GONE
        btnShareWhatsApp?.visibility = View.GONE
        btnLaunchSystemVoice?.visibility = View.GONE
        layoutVocabulary?.visibility = View.GONE
        layoutDecodeInput?.visibility = View.GONE
        showCardIfNotShowing()

        serviceScope.launch {
            val base64Audio = try {
                withContext(Dispatchers.IO) {
                    MillAudioRecorder.encodeFileToBase64AndDelete(audioFile)
                }
            } catch (e: Exception) {
                progressBar?.visibility = View.GONE
                tvOutputText?.setText("Could not read audio recording: ${e.localizedMessage}")
                btnLaunchSystemVoice?.text = "🎙️ Record Again"
                btnLaunchSystemVoice?.visibility = View.VISIBLE
                return@launch
            }

            val apiKey = app.getApiKey()
            val reportResult = repository.convertAudioToReport(
                base64Audio = base64Audio,
                mimeType = "audio/mp4",
                apiKey = apiKey,
                onTranscriptReady = { transcript ->
                    tvInputPreview?.visibility = View.VISIBLE
                    tvInputPreview?.text = "Heard: \"$transcript\""
                    tvOutputText?.setText("Formatting crisp English shift report...")
                }
            )
            progressBar?.visibility = View.GONE

            reportResult.onSuccess { rawReport ->
                val parsed = TextSanitizer.splitReportAndVocab(rawReport)
                tvModeBadge?.text = "Shift Report Ready"
                tvInputPreview?.visibility = View.VISIBLE
                tvInputPreview?.text = if (!parsed.heardText.isNullOrBlank()) {
                    "Heard: \"${parsed.heardText}\""
                } else {
                    "Generated from voice shift recording"
                }
                scrollOutputContainer?.visibility = View.VISIBLE
                tvOutputText?.setText(parsed.reportText)
                btnCopyClipboard?.text = getString(R.string.copy_to_clipboard)
                btnCopyClipboard?.visibility = View.VISIBLE
                btnShareWhatsApp?.visibility = View.VISIBLE
                btnLaunchSystemVoice?.text = "🎙️ Record Another Note"
                btnLaunchSystemVoice?.visibility = View.VISIBLE

                if (!parsed.vocabText.isNullOrBlank()) {
                    tvVocabContent?.text = parsed.vocabText
                    layoutVocabulary?.visibility = View.VISIBLE
                } else {
                    layoutVocabulary?.visibility = View.GONE
                }

                // Allow quick manual edits in the output card without deprecated ADJUST_RESIZE
                cardParams.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                cardParams.y = (56 * resources.displayMetrics.density).toInt()
                cardParams.flags = WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                cardParams.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN or
                        WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN
                showCardIfNotShowing()
            }.onFailure { error ->
                tvModeBadge?.text = "Conversion Failed"
                btnCopyClipboard?.visibility = View.GONE
                btnShareWhatsApp?.visibility = View.GONE
                layoutVocabulary?.visibility = View.GONE
                scrollOutputContainer?.visibility = View.VISIBLE
                tvOutputText?.setText("Error: ${error.localizedMessage ?: "Failed to convert voice note."}")
                btnLaunchSystemVoice?.text = "🎙️ Try Recording Again"
                btnLaunchSystemVoice?.visibility = View.VISIBLE
            }
        }
    }

    private fun updateDockRecordingVisual(recording: Boolean) {
        val btnMic = bubbleView?.findViewById<ImageButton>(R.id.btnActionMic) ?: return
        if (recording) {
            btnMic.setBackgroundResource(R.drawable.bg_dock_btn_recording)
            btnMic.setColorFilter(android.graphics.Color.WHITE)
        } else {
            btnMic.setBackgroundResource(R.drawable.bg_dock_tile_emerald)
            btnMic.setColorFilter(android.graphics.Color.parseColor("#34D399"))
        }
    }

    /**
     * Common processing pipeline for text-based voice notes if invoked via intent.
     */
    private fun processRecognizedVoiceText(spokenText: String) {
        (bubbleView as? com.millmitra.app.ui.view.DraggableBubbleLayout)?.cancelDim()
        tvModeBadge?.text = "Shift Report Ready"
        tvInputPreview?.visibility = View.VISIBLE
        tvInputPreview?.text = "Voice note: \"$spokenText\""
        scrollOutputContainer?.visibility = View.VISIBLE
        tvOutputText?.setText("Generating clean, simple English shift report...")
        progressBar?.visibility = View.VISIBLE
        btnCopyClipboard?.visibility = View.GONE
        btnShareWhatsApp?.visibility = View.GONE
        btnLaunchSystemVoice?.visibility = View.GONE
        layoutVocabulary?.visibility = View.GONE
        layoutDecodeInput?.visibility = View.GONE
        layoutRecordingStudio?.visibility = View.GONE
        showCardIfNotShowing()

        serviceScope.launch {
            val apiKey = app.getApiKey()
            val reportResult = repository.convertSpeechToReport(spokenText, apiKey)
            progressBar?.visibility = View.GONE
            reportResult.onSuccess { report ->
                val parsed = TextSanitizer.splitReportAndVocab(report)
                scrollOutputContainer?.visibility = View.VISIBLE
                tvOutputText?.setText(parsed.reportText)
                btnCopyClipboard?.text = getString(R.string.copy_to_clipboard)
                btnCopyClipboard?.visibility = View.VISIBLE
                btnShareWhatsApp?.visibility = View.VISIBLE
                btnLaunchSystemVoice?.text = "🎙️ Record Another Note"
                btnLaunchSystemVoice?.visibility = View.VISIBLE
                if (!parsed.vocabText.isNullOrBlank()) {
                    tvVocabContent?.text = parsed.vocabText
                    layoutVocabulary?.visibility = View.VISIBLE
                } else {
                    layoutVocabulary?.visibility = View.GONE
                }
            }.onFailure { error ->
                btnCopyClipboard?.visibility = View.GONE
                btnShareWhatsApp?.visibility = View.GONE
                layoutVocabulary?.visibility = View.GONE
                scrollOutputContainer?.visibility = View.VISIBLE
                tvOutputText?.setText("Error: ${error.localizedMessage ?: "Failed to generate report."}")
                btnLaunchSystemVoice?.text = "🎙️ Record Shift Note"
                btnLaunchSystemVoice?.visibility = View.VISIBLE
            }
        }
    }

    private fun showCardIfNotShowing() {
        cardView?.let { view ->
            view.visibility = View.VISIBLE
            if (!isCardShowing || view.parent == null) {
                try {
                    if (view.parent != null) {
                        windowManager.removeView(view)
                    }
                    view.alpha = 0f
                    view.scaleX = 0.96f
                    view.scaleY = 0.96f
                    windowManager.addView(view, cardParams)
                    isCardShowing = true
                    view.animate()
                        .alpha(1f)
                        .scaleX(1f)
                        .scaleY(1f)
                        .setDuration(170L)
                        .setInterpolator(android.view.animation.DecelerateInterpolator())
                        .start()
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            } else {
                try {
                    windowManager.updateViewLayout(view, cardParams)
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }
        }
    }

    private fun showCard(
        modeTitle: String,
        inputPreview: String,
        initialOutput: String,
        showProgress: Boolean,
        isDecodeMode: Boolean = false
    ) {
        (bubbleView as? com.millmitra.app.ui.view.DraggableBubbleLayout)?.cancelDim()
        layoutRecordingStudio?.visibility = View.GONE
        tvVerifyBanner?.visibility = View.GONE
        layoutVerifyChanges?.visibility = View.GONE
        layoutVerifyItemsContainer?.removeAllViews()
        btnCornerCopy?.visibility = View.GONE
        tvModeBadge?.text = modeTitle
        tvInputPreview?.text = inputPreview
        tvOutputText?.setText(initialOutput)
        scrollOutputContainer?.visibility = if (initialOutput.isBlank()) View.GONE else View.VISIBLE
        layoutVocabulary?.visibility = View.GONE
        tvVocabContent?.text = ""
        progressBar?.visibility = if (showProgress) View.VISIBLE else View.GONE

        if (isDecodeMode) {
            layoutDecodeInput?.visibility = View.VISIBLE
            tvInputPreview?.visibility = View.GONE
            btnCopyClipboard?.visibility = View.GONE
            btnShareWhatsApp?.visibility = View.GONE
            btnLaunchSystemVoice?.visibility = View.GONE
            // Anchor near top so keyboard NEVER covers Paste, Clear, Check or Decode buttons on Android 12–16!
            cardParams.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            cardParams.y = (56 * resources.displayMetrics.density).toInt()
            cardParams.flags = WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
            cardParams.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN or
                    WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN
        } else {
            layoutDecodeInput?.visibility = View.GONE
            tvInputPreview?.visibility = if (inputPreview.isBlank()) View.GONE else View.VISIBLE
            val hasResult = modeTitle.contains("Ready", ignoreCase = true) ||
                    modeTitle.contains("Generated", ignoreCase = true) ||
                    modeTitle.contains("Decode", ignoreCase = true)
            btnCopyClipboard?.text = getString(R.string.copy_to_clipboard)
            btnCopyClipboard?.visibility = if (hasResult) View.VISIBLE else View.GONE
            btnShareWhatsApp?.visibility = if (hasResult) View.VISIBLE else View.GONE
            btnLaunchSystemVoice?.visibility = if (!hasResult && modeTitle == "MillMitra Assistant") View.VISIBLE else View.GONE
            if (btnLaunchSystemVoice?.visibility == View.VISIBLE) {
                btnLaunchSystemVoice?.text = "🎙️ Record Shift Note (No Time Limit)"
            }
            cardParams.gravity = Gravity.CENTER
            cardParams.y = 0
            cardParams.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
            cardParams.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_UNSPECIFIED
        }

        showCardIfNotShowing()
    }

    private fun hideCard() {
        cancelActiveRecording()
        hideKeyboard()
        cardView?.let { view ->
            if (isCardShowing && view.parent != null) {
                try {
                    windowManager.removeView(view)
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }
            view.visibility = View.GONE
        }
        isCardShowing = false
    }

    private fun hideKeyboard() {
        try {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            etInputText?.let { imm?.hideSoftInputFromWindow(it.windowToken, 0) }
            tvOutputText?.let { imm?.hideSoftInputFromWindow(it.windowToken, 0) }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun toggleCardVisibility() {
        if (isCardShowing) {
            hideCard()
        } else {
            showCard(
                modeTitle = "MillMitra Assistant",
                inputPreview = "Ready for mill actions",
                initialOutput = "• Paper-Pen: Decode English messages into Hindi.\n• Mic: Record unlimited Hinglish shift notes (~2.5s).\n• Shield ✓: Check 3-shift math, spelling & grammar.",
                showProgress = false,
                isDecodeMode = false
            )
        }
    }

    private fun startForegroundServiceWithNotification() {
        val openAppIntent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this, 0, openAppIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val stopIntent = Intent(this, MillMitraOverlayService::class.java).apply {
            action = ACTION_STOP_SERVICE
        }
        val stopPendingIntent = PendingIntent.getService(
            this, 1, stopIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("MillMitra Assistant Active")
            .setContentText("Tap 'Turn Off' to close floating assistant")
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentIntent(pendingIntent)
            .addAction(R.drawable.ic_close, "Turn Off", stopPendingIntent)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_SECRET)
            .setShowWhen(false)
            .build()

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val hasMicPermission = androidx.core.content.ContextCompat.checkSelfPermission(
                    this,
                    android.Manifest.permission.RECORD_AUDIO
                ) == android.content.pm.PackageManager.PERMISSION_GRANTED
                val fgsType = if (hasMicPermission) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                } else {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                }
                startForeground(NOTIFICATION_ID, notification, fgsType)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (e: Exception) {
            android.util.Log.e("MillMitra", "startForeground with microphone type failed, falling back", e)
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
                } else {
                    startForeground(NOTIFICATION_ID, notification)
                }
            } catch (e2: Exception) {
                try {
                    startForeground(NOTIFICATION_ID, notification)
                } catch (e3: Exception) {
                    android.util.Log.e("MillMitra", "startForeground fallback failed", e3)
                }
            }
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_MIN
            ).apply {
                description = "Keeps MillMitra floating overlay running silently"
                setShowBadge(false)
                enableLights(false)
                enableVibration(false)
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        isRunning = false
        isCardShowing = false
        recordingTickerJob?.cancel()
        audioRecorder.cancelRecording()
        serviceScope.cancel()

        bubbleView?.let {
            try {
                if (it.parent != null) {
                    windowManager.removeView(it)
                }
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }

        cardView?.let {
            try {
                if (it.parent != null) {
                    windowManager.removeView(it)
                }
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    companion object {
        const val CHANNEL_ID = "millmitra_overlay_channel"
        const val NOTIFICATION_ID = 2026
        const val ACTION_STOP_SERVICE = "com.millmitra.app.ACTION_STOP_SERVICE"
        const val ACTION_OPEN_DECODE = "com.millmitra.app.ACTION_OPEN_DECODE"
        const val ACTION_OPEN_VERIFY = "com.millmitra.app.ACTION_OPEN_VERIFY"
        const val ACTION_START_DICTATE = "com.millmitra.app.ACTION_START_DICTATE"
        const val ACTION_PROCESS_VOICE_TEXT = "com.millmitra.app.ACTION_PROCESS_VOICE_TEXT"
        const val EXTRA_VOICE_TEXT = "extra_voice_text"

        @Volatile
        var isRunning = false
    }
}
