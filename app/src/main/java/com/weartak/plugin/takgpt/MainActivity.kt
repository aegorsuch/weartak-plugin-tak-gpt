package com.weartak.plugin.takgpt

import android.Manifest
import android.app.PendingIntent
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.IntentSender
import android.content.res.ColorStateList
import android.location.LocationManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONException
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.android.RecognitionListener as VoskRecognitionListener
import org.vosk.android.SpeechService
import com.weartak.plugin.sdk.commands.v1.VoiceCommandArgumentV1
import com.weartak.plugin.sdk.commands.v1.VoiceCommandContractV1
import com.weartak.plugin.sdk.commands.v1.VoiceCommandRequestV1
import com.weartak.plugin.sdk.commands.v1.VoiceCommandResultV1
import com.weartak.plugin.sdk.commands.v1.VoiceCommandV1
import com.weartak.plugin.sdk.logshare.v1.LogShareContractV1 as LogShare
import com.weartak.plugin.template.service.TemplatePluginRuntime
import com.weartak.plugin.template.service.TemplatePluginSnapshotObserver
import java.io.IOException
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.Executors
import kotlin.concurrent.thread

class MainActivity : AppCompatActivity() {

    private data class PendingVoiceCommand(
        val catalogRevision: String,
        val command: VoiceCommandV1,
        val spec: VoiceCommandSpec,
        val diagnosticId: String? = null,
        val arguments: LinkedHashMap<String, VoiceCommandArgumentV1> = linkedMapOf(),
    )

    private data class PendingLogShare(
        val client: VoiceLogShareClient,
        val requestId: String,
        var reviewLaunched: Boolean = false,
        var reviewPromptShown: Boolean = false,
        var lastPollAt: Long = -LogShare.MIN_POLL_INTERVAL_MS,
        var polling: Boolean = false,
    )

    private lateinit var transcriptView: TextView
    private lateinit var transcriptScroll: ScrollView
    private lateinit var titleView: TextView
    private lateinit var bridgeStatusView: TextView
    private lateinit var statusView: TextView
    private lateinit var composer: EditText
    private lateinit var draftPreview: TextView
    private lateinit var micButton: Button
    private lateinit var keyboardSendButton: Button
    private lateinit var voiceLogButton: Switch
    private lateinit var keyboardPanel: LinearLayout
    private lateinit var voicePanel: LinearLayout

    private var offlineModel: Model? = null
    private var voskRecognizer: Recognizer? = null
    private var speechService: SpeechService? = null
    private val modelExecutor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "tak-gpt-offline-model").apply { isDaemon = true }
    }
    private val recognizedSegments = mutableListOf<String>()
    private var modelLoading = false
    private var activityStarted = false
    @Volatile
    private var activityResumed = false
    @Volatile
    private var activityGeneration = 0
    private var isListening = false
    private var awaitingFinalResult = false
    private var speechSession = 0
    private var lastVoiceDraft: String? = null
    private var voiceDiagnosticId: String? = null
    private var sendingMessage = false
    private var suppressNextVoiceClick = false
    private var pendingVoiceCommand: PendingVoiceCommand? = null
    private var conversationTranscript = ""
    private var localCommandListText: String? = null
    private val voiceDiagnosticLog by lazy { VoiceDiagnosticLog(applicationContext) }
    private val logShareHandler = Handler(Looper.getMainLooper())
    private var pendingLogShare: PendingLogShare? = null
    private var logShareStaging = false
    private val pollLogShare = Runnable { pollVoiceLogShare() }
    private val snapshotObserver = TemplatePluginSnapshotObserver {
        runOnUiThread { renderChatRouteStatus() }
    }

    private val microphonePermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            setStatus(
                if (granted) R.string.chat_permission_granted else R.string.chat_permission_denied,
            )
        }

    private val locationPermissions =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
            if (grants[Manifest.permission.ACCESS_FINE_LOCATION] == true) {
                requestFriendlyMarkerAtCurrentLocation()
            } else {
                setSendingState(false)
                setStatus(R.string.chat_location_permission_denied)
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildUi())
        val appContext = applicationContext
        thread(name = "tak-gpt-log-cleanup") { VoiceLogShareClient.cleanupStaleFiles(appContext) }
        composer.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                updateTranscriptPreview()
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })
        showVoiceMode()
        refreshVoiceLogButton()
    }

    override fun onStart() {
        super.onStart()
        activityStarted = true
        TemplatePluginRuntime.addObserver(snapshotObserver)
        renderChatRouteStatus()
        if (voicePanel.visibility == View.VISIBLE) prepareOfflineSpeech()
    }

    override fun onStop() {
        activityStarted = false
        logShareHandler.removeCallbacks(pollLogShare)
        pendingLogShare?.takeUnless { it.reviewLaunched }?.let { share ->
            pendingLogShare = null
            setStatus(R.string.voice_log_contact_interrupted)
            thread(name = "tak-gpt-log-cancel") {
                if (share.client.cancel(share.requestId) != LogShare.OK) {
                    Log.w(TAG, "Log-share cancellation could not be confirmed")
                }
            }
        }
        recordVoiceOutcome(pendingVoiceCommand?.diagnosticId, R.string.voice_log_cancelled)
        pendingVoiceCommand = null
        releaseOfflineSpeech()
        TemplatePluginRuntime.removeObserver(snapshotObserver)
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        activityResumed = true
        scheduleVoiceLogSharePoll()
    }

    override fun onPause() {
        activityResumed = false
        activityGeneration++
        if (logShareStaging) setStatus(R.string.voice_log_contact_interrupted)
        super.onPause()
    }

    override fun onDestroy() {
        logShareHandler.removeCallbacks(pollLogShare)
        releaseOfflineSpeech()
        modelExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun buildUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(18), dp(12), dp(18), dp(12))
            setBackgroundColor(getColor(R.color.tak_gpt_background))
        }

        titleView = TextView(this).apply {
            text = getString(R.string.plugin_display_name)
            textSize = 21f
            setTextColor(getColor(R.color.tak_gpt_text))
            gravity = Gravity.CENTER
        }
        root.addView(titleView, matchWidth())

        voiceLogButton = Switch(this).apply {
            setText(R.string.voice_log_button)
            setTextColor(getColor(R.color.tak_gpt_text))
            contentDescription = getString(R.string.voice_log_toggle_description)
            minHeight = dp(48)
            setOnClickListener {
                if (accessVoiceLog { voiceDiagnosticLog.setEnabled(isChecked) } == null) {
                    refreshVoiceLogButton()
                }
            }
            setOnLongClickListener {
                showVoiceLogMenu()
                true
            }
        }
        root.addView(voiceLogButton, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            dp(48),
        ))

        bridgeStatusView = TextView(this).apply {
            textSize = 11f
            setTextColor(getColor(R.color.tak_gpt_warning))
            gravity = Gravity.CENTER
            setPadding(dp(4), dp(8), dp(4), dp(8))
        }
        root.addView(bridgeStatusView, matchWidth())

        transcriptView = TextView(this).apply {
            text = getString(R.string.chat_empty)
            textSize = 14f
            setTextColor(getColor(R.color.tak_gpt_secondary))
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }
        transcriptScroll = ScrollView(this).apply {
            isFillViewport = true
            addView(transcriptView)
        }
        root.addView(transcriptScroll, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            0,
            1f,
        ))

        statusView = TextView(this).apply {
            textSize = 12f
            setTextColor(getColor(R.color.tak_gpt_secondary))
            gravity = Gravity.CENTER
            setPadding(0, dp(6), 0, dp(6))
            visibility = View.GONE
        }
        root.addView(statusView, matchWidth())

        keyboardPanel = buildKeyboardPanel()
        voicePanel = buildVoicePanel()
        root.addView(keyboardPanel, matchWidth())
        root.addView(voicePanel, matchWidth())
        return root
    }

    private fun buildKeyboardPanel(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        val inputRow = LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        composer = EditText(this@MainActivity).apply {
            hint = getString(R.string.chat_input_hint)
            setHintTextColor(getColor(R.color.tak_gpt_secondary))
            setTextColor(getColor(R.color.tak_gpt_text))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            imeOptions = EditorInfo.IME_ACTION_SEND
            minLines = 1
            maxLines = 3
            setPadding(dp(8), dp(6), dp(8), dp(6))
            backgroundTintList = ColorStateList.valueOf(getColor(R.color.tak_gpt_accent))
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEND) {
                    sendMessage()
                    true
                } else {
                    false
                }
            }
        }
        inputRow.addView(composer, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        keyboardSendButton = actionButton(R.string.chat_send).apply {
            setOnClickListener { sendMessage() }
        }
        inputRow.addView(keyboardSendButton, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(48)).apply {
            marginStart = dp(6)
        })
        addView(inputRow, matchWidth())
    }

    private fun buildVoicePanel(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        micButton = Button(this@MainActivity).apply {
            setCompoundDrawablesWithIntrinsicBounds(0, R.drawable.ic_microphone, 0, 0)
            backgroundTintList = ColorStateList.valueOf(getColor(R.color.tak_gpt_accent))
            minHeight = dp(58)
            isEnabled = false
            contentDescription = getString(R.string.chat_hint_voice)
            setOnClickListener {
                if (suppressNextVoiceClick) {
                    suppressNextVoiceClick = false
                } else if (isListening) {
                    stopListening()
                } else {
                    startListening()
                }
            }
            setOnTouchListener { view, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        suppressNextVoiceClick = true
                        startListening()
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (isListening) stopListening()
                        view.performClick()
                        suppressNextVoiceClick = false
                        true
                    }
                    MotionEvent.ACTION_CANCEL -> {
                        suppressNextVoiceClick = false
                        cancelListening()
                        true
                    }
                    else -> true
                }
            }
        }
        addView(micButton, LinearLayout.LayoutParams(matchParent(), dp(58)))

        draftPreview = TextView(this@MainActivity).apply {
            visibility = View.GONE
            textSize = 12f
            setTextColor(getColor(R.color.tak_gpt_text))
            gravity = Gravity.CENTER
            setPadding(dp(4), dp(6), dp(4), dp(6))
            maxLines = 2
        }
        addView(draftPreview, matchWidth())
    }

    private fun recognitionListener(session: Int) = object : VoskRecognitionListener {
        private fun active() = activityStarted && speechSession == session

        override fun onPartialResult(hypothesis: String) {
            if (!active() || (!isListening && !awaitingFinalResult)) return
            updateTranscriptPreview(parseRecognitionText(hypothesis, "partial"))
        }

        override fun onResult(hypothesis: String) {
            if (!active() || (!isListening && !awaitingFinalResult)) return
            parseRecognitionText(hypothesis, "text")?.let(recognizedSegments::add)
            updateTranscriptPreview()
        }

        override fun onFinalResult(hypothesis: String) {
            if (!active() || !awaitingFinalResult) return
            awaitingFinalResult = false
            speechSession++
            parseRecognitionText(hypothesis, "text")?.let(recognizedSegments::add)
            val transcript = recognizedSegments.joinToString(" ").trim()
            recognizedSegments.clear()
            isListening = false
            updateMicButton()
            updateMicAvailability()
            if (transcript.isEmpty()) {
                logVoiceEvent("Final recognition: no speech")
                val diagnosticId = accessVoiceLog { voiceDiagnosticLog.record("") }
                recordVoiceOutcome(diagnosticId, R.string.voice_log_no_speech)
                setStatus(R.string.chat_no_speech)
                updateTranscriptPreview()
                return
            }
            lastVoiceDraft = transcript
            voiceDiagnosticId = accessVoiceLog { voiceDiagnosticLog.record(transcript) }
            logVoiceEvent("Final recognition: speech captured; submitting")
            composer.setText(transcript)
            composer.setSelection(composer.text.length)
            sendMessage()
        }

        override fun onError(exception: Exception) {
            Log.e(TAG, "Offline speech recognition failed", exception)
            if (!active()) return
            speechSession++
            isListening = false
            awaitingFinalResult = false
            recognizedSegments.clear()
            updateMicButton()
            updateMicAvailability()
            updateTranscriptPreview()
            setStatus(
                if (exception is SecurityException) {
                    R.string.chat_permission_denied
                } else {
                    R.string.chat_speech_failed
                },
            )
        }

        override fun onTimeout() {
            if (!active()) return
            speechSession++
            isListening = false
            awaitingFinalResult = false
            recognizedSegments.clear()
            updateMicButton()
            updateMicAvailability()
            updateTranscriptPreview()
            setStatus(R.string.chat_no_speech)
        }
    }

    private fun prepareOfflineSpeech() {
        if (offlineModel != null) {
            updateMicAvailability()
            return
        }
        if (modelLoading) return

        modelLoading = true
        micButton.isEnabled = false
        setStatus(R.string.chat_model_loading)
        modelExecutor.execute {
            try {
                val modelDirectory = OfflineSpeechModelInstaller.install(applicationContext)
                val loadedModel = Model(modelDirectory.absolutePath)
                runOnUiThread { finishOfflineModelLoad(loadedModel) }
            } catch (exception: IOException) {
                runOnUiThread { failOfflineModelLoad(exception) }
            } catch (exception: RuntimeException) {
                runOnUiThread { failOfflineModelLoad(exception) }
            } catch (error: LinkageError) {
                runOnUiThread { failOfflineModelLoad(error) }
            }
        }
    }

    private fun finishOfflineModelLoad(loadedModel: Model) {
        modelLoading = false
        if (isDestroyed || !activityStarted || voicePanel.visibility != View.VISIBLE) {
            loadedModel.close()
            return
        }
        offlineModel = loadedModel
        updateMicAvailability()
        if (statusView.text == getText(R.string.chat_model_loading)) setStatus("")
    }

    private fun failOfflineModelLoad(error: Throwable) {
        modelLoading = false
        Log.e(TAG, "Could not load bundled offline speech model", error)
        if (isDestroyed || !activityStarted) return
        micButton.isEnabled = true
        setStatus(R.string.chat_model_load_failed)
    }

    private fun initializeOfflineSpeechService(): SpeechService? {
        speechService?.let { return it }
        val model = offlineModel ?: return null
        val recognizer = Recognizer(model, SAMPLE_RATE_HZ.toFloat())
        return try {
            SpeechService(recognizer, SAMPLE_RATE_HZ.toFloat()).also {
                voskRecognizer = recognizer
                speechService = it
            }
        } catch (exception: IOException) {
            recognizer.close()
            throw exception
        }
    }

    private fun releaseOfflineSpeech() {
        val service = speechService
        speechService = null
        speechSession++
        if (isListening || awaitingFinalResult) service?.cancel()
        isListening = false
        awaitingFinalResult = false
        recognizedSegments.clear()
        service?.shutdown()
        voskRecognizer?.close()
        voskRecognizer = null
        offlineModel?.close()
        offlineModel = null
        if (::micButton.isInitialized) micButton.isEnabled = false
    }

    private fun parseRecognitionText(payload: String, field: String): String? =
        try {
            JSONObject(payload).optString(field).trim().takeIf(String::isNotEmpty)
        } catch (exception: JSONException) {
            Log.w(TAG, "Ignoring malformed offline speech result", exception)
            null
        }

    private fun updateTranscriptPreview(partial: String? = null) {
        val existing = composer.text.toString().trim()
        val recognized = (recognizedSegments + listOfNotNull(partial))
            .filter(String::isNotBlank)
            .joinToString(" ")
        val text = listOf(existing, recognized)
            .filter(String::isNotBlank)
            .joinToString(" ")
        draftPreview.text = text
        draftPreview.visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun startListening() {
        if (sendingMessage || awaitingFinalResult || isListening) return
        val existingDraft = composer.text.toString().trim()
        if (existingDraft.isNotEmpty() && existingDraft != lastVoiceDraft) {
            setStatus(R.string.chat_finish_keyboard_draft)
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            microphonePermission.launch(Manifest.permission.RECORD_AUDIO)
            setStatus(R.string.chat_permission_request)
            return
        }
        if (offlineModel == null) {
            prepareOfflineSpeech()
            return
        }
        try {
            val service = initializeOfflineSpeechService() ?: return
            if (existingDraft.isNotEmpty()) composer.setText("")
            lastVoiceDraft = null
            recognizedSegments.clear()
            voskRecognizer?.reset()
            val session = ++speechSession
            if (!service.startListening(recognitionListener(session))) {
                logVoiceEvent("Microphone start rejected")
                setStatus(R.string.chat_speech_failed)
                return
            }
            isListening = true
            logVoiceEvent("Microphone capture started")
            updateMicButton()
            setStatus("")
        } catch (exception: IOException) {
            Log.e(TAG, "Could not start offline microphone capture", exception)
            isListening = false
            updateMicButton()
            setStatus(R.string.chat_audio_error)
        } catch (exception: IllegalStateException) {
            Log.e(TAG, "Could not start offline microphone capture", exception)
            isListening = false
            updateMicButton()
            setStatus(R.string.chat_audio_error)
        } catch (exception: SecurityException) {
            Log.e(TAG, "Microphone permission was denied during capture", exception)
            isListening = false
            updateMicButton()
            setStatus(R.string.chat_permission_denied)
        }
    }

    private fun stopListening() {
        val service = speechService ?: return
        if (!isListening) return
        isListening = false
        awaitingFinalResult = true
        logVoiceEvent("Microphone released; waiting for final recognition")
        updateMicButton()
        updateMicAvailability()
        setStatus(R.string.chat_transcribing)
        try {
            service.stop()
        } catch (exception: IllegalStateException) {
            Log.e(TAG, "Could not stop offline microphone capture", exception)
            awaitingFinalResult = false
            speechSession++
            updateMicAvailability()
            setStatus(R.string.chat_speech_failed)
        }
    }

    private fun cancelListening() {
        if (!isListening) return
        speechService?.cancel()
        speechSession++
        isListening = false
        recognizedSegments.clear()
        updateMicButton()
        updateTranscriptPreview()
        setStatus(R.string.chat_speech_cancelled)
    }

    private fun sendMessage() {
        val text = composer.text.toString().trim()
        if (text.isEmpty() || sendingMessage) return
        val diagnosticId = voiceDiagnosticId
        voiceDiagnosticId = null
        pendingVoiceCommand?.let {
            collectVoiceCommandInput(text, it, diagnosticId)
            return
        }
        when (LocalVoiceCommandParser.parse(text)) {
            LocalVoiceCommand.LIST_LOCAL_COMMANDS -> {
                showLocalCommands(diagnosticId)
                return
            }
            LocalVoiceCommand.OPEN_MAP ->
                routeTextToLocalCommandOrChat(text, fallback = LocalVoiceCommand.OPEN_MAP, diagnosticId = diagnosticId)
            LocalVoiceCommand.DROP_FRIENDLY_AT_LOCATION ->
                routeTextToLocalCommandOrChat(text, fallback = LocalVoiceCommand.DROP_FRIENDLY_AT_LOCATION, diagnosticId = diagnosticId)
            null -> routeTextToLocalCommandOrChat(text, diagnosticId = diagnosticId)
        }
    }

    private fun routeTextToLocalCommandOrChat(
        text: String,
        fallback: LocalVoiceCommand? = null,
        localOnly: Boolean = false,
        diagnosticId: String? = null,
    ) {
        val generation = activityGeneration
        setSendingState(true)
        setStatus(R.string.chat_local_commands_loading)
        thread(name = "tak-gpt-command-route") {
            when (val loaded = TemplatePluginRuntime.loadVoiceCommandCatalog { isCurrentAction(generation) }) {
                is VoiceCommandCatalogLoad.Ready -> {
                    logVoiceEvent("Host command catalog available")
                    val snapshot = loaded.snapshot
                    when (val selection = VoiceCommandInputParser.select(text, snapshot.localSpecs())) {
                        is VoiceCommandSelection.Selected -> {
                            logVoiceEvent("Local command matched")
                            recordVoiceOutcome(diagnosticId, R.string.voice_log_matched)
                            val command = snapshot.command(selection.command.commandId)
                            runOnUiThread {
                                if (isFinishing || isDestroyed) return@runOnUiThread
                                setSendingState(false)
                                if (!isCurrentAction(generation)) {
                                    recordVoiceOutcome(diagnosticId, R.string.voice_log_cancelled)
                                    setStatus(R.string.chat_local_command_cancelled)
                                } else if (command == null) {
                                    recordVoiceOutcome(diagnosticId, R.string.voice_log_unavailable)
                                    setStatus(R.string.chat_local_command_stale)
                                } else {
                                    beginVoiceCommand(
                                        snapshot.revision,
                                        command,
                                        selection.command,
                                        selection.prefilledInputs,
                                        diagnosticId,
                                    )
                                }
                            }
                        }
                        is VoiceCommandSelection.Disabled -> runOnUiThread {
                            logVoiceEvent("Local command disabled")
                            recordVoiceOutcome(diagnosticId, R.string.voice_log_unavailable)
                            if (isFinishing || isDestroyed) return@runOnUiThread
                            setSendingState(false)
                            setStatus(getString(R.string.chat_local_command_disabled, selection.command.label))
                        }
                        is VoiceCommandSelection.Ambiguous -> runOnUiThread {
                            logVoiceEvent("Local command ambiguous")
                            recordVoiceOutcome(diagnosticId, R.string.voice_log_ambiguous)
                            if (isFinishing || isDestroyed) return@runOnUiThread
                            setSendingState(false)
                            setStatus(R.string.chat_local_command_ambiguous)
                        }
                        VoiceCommandSelection.NotFound -> {
                            recordVoiceOutcome(
                                diagnosticId,
                                when {
                                    localOnly -> R.string.voice_log_commands_listed
                                    fallback == LocalVoiceCommand.OPEN_MAP -> R.string.voice_log_map_requested
                                    else -> R.string.voice_log_not_understood
                                },
                            )
                            if (localOnly) {
                                runOnUiThread {
                                    if (isFinishing || isDestroyed) return@runOnUiThread
                                    setSendingState(false)
                                    displayLocalCommands(snapshot)
                                }
                            } else if (fallback != null) {
                                runOnUiThread {
                                    if (isFinishing || isDestroyed) return@runOnUiThread
                                    setSendingState(false)
                                    if (isCurrentAction(generation)) runLocalFallback(fallback)
                                    else setStatus(R.string.chat_local_command_cancelled)
                                }
                            } else if (VoiceCommandInputParser.looksLikeMarkerCommand(text)) {
                                logVoiceEvent("Marker command not matched; chat fallback blocked")
                                runOnUiThread {
                                    if (isFinishing || isDestroyed) return@runOnUiThread
                                    setSendingState(false)
                                    setStatus(R.string.chat_marker_command_unavailable)
                                }
                            } else if (VoiceCommandInputParser.looksLikeAlertCommand(text)) {
                                logVoiceEvent("Alert command not matched; chat fallback blocked")
                                runOnUiThread {
                                    if (isFinishing || isDestroyed) return@runOnUiThread
                                    setSendingState(false)
                                    setStatus(R.string.chat_alert_command_unavailable)
                                }
                            } else if (VoiceCommandInputParser.looksLikeNavigationCommand(text)) {
                                logVoiceEvent("Navigation command not matched; chat fallback blocked")
                                runOnUiThread {
                                    if (isFinishing || isDestroyed) return@runOnUiThread
                                    setSendingState(false)
                                    setStatus(R.string.chat_navigation_unavailable)
                                }
                            } else if (VoiceCommandInputParser.looksLikeReadOnlyQuery(text)) {
                                logVoiceEvent("Read-only query not matched; chat fallback blocked")
                                runOnUiThread {
                                    if (isFinishing || isDestroyed) return@runOnUiThread
                                    setSendingState(false)
                                    setStatus(R.string.chat_local_command_not_found)
                                }
                            } else {
                                logVoiceEvent("No local command matched; chat unavailable")
                                sendChatOnWorker(text)
                            }
                        }
                    }
                }
                is VoiceCommandCatalogLoad.Failed -> {
                    logVoiceEvent("Host command catalog unavailable; code=${loaded.code}")
                    recordVoiceOutcome(
                        diagnosticId,
                        if (fallback == LocalVoiceCommand.OPEN_MAP) R.string.voice_log_map_requested
                        else R.string.voice_log_unavailable,
                    )
                    if (fallback != null) {
                        runOnUiThread {
                            if (isFinishing || isDestroyed) return@runOnUiThread
                            setSendingState(false)
                            if (isCurrentAction(generation)) runLocalFallback(fallback)
                            else setStatus(R.string.chat_local_command_cancelled)
                        }
                    } else if (localOnly || VoiceCommandInputParser.looksLikeMarkerCommand(text) ||
                        VoiceCommandInputParser.looksLikeAlertCommand(text) ||
                        VoiceCommandInputParser.looksLikeNavigationCommand(text) ||
                        VoiceCommandInputParser.looksLikeReadOnlyQuery(text)
                    ) {
                        runOnUiThread {
                            if (isFinishing || isDestroyed) return@runOnUiThread
                            setSendingState(false)
                            setStatus(loaded.message)
                        }
                    } else {
                        sendChatOnWorker(text)
                    }
                }
            }
        }
    }

    private fun showLocalCommands(diagnosticId: String? = null) {
        routeTextToLocalCommandOrChat(
            text = "",
            localOnly = true,
            diagnosticId = diagnosticId,
        )
    }

    private fun displayLocalCommands(snapshot: VoiceCommandCatalogSnapshot) {
        val commands = snapshot.localSpecs().filter { it.enabled }
        if (commands.isEmpty()) {
            setStatus(R.string.chat_local_commands_empty)
            return
        }
        val visible = commands.joinToString("\n") { command ->
            "${command.sourceLabel}: ${command.label}"
        }
        localCommandListText = getString(R.string.chat_local_commands_list, visible)
        renderTranscript()
        transcriptScroll.visibility = View.VISIBLE
        composer.setText("")
        setStatus(R.string.chat_local_commands_shown)
    }

    private fun renderTranscript() {
        val content = listOfNotNull(
            conversationTranscript.takeIf { it.isNotBlank() },
            localCommandListText,
        ).joinToString("\n\n")
        transcriptView.text = content.ifBlank { getString(R.string.chat_empty) }
    }

    private fun runLocalFallback(command: LocalVoiceCommand) {
        if (!activityResumed) {
            setStatus(R.string.chat_local_command_cancelled)
            return
        }
        when (command) {
            LocalVoiceCommand.OPEN_MAP -> openWearTakMap()
            LocalVoiceCommand.DROP_FRIENDLY_AT_LOCATION -> setStatus(R.string.chat_marker_command_unavailable)
            LocalVoiceCommand.LIST_LOCAL_COMMANDS -> setStatus(R.string.chat_local_commands_empty)
        }
    }

    private fun sendChatOnWorker(text: String) {
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            setStatus(R.string.chat_submitting)
        }
        val outcome = TemplatePluginRuntime.sendChatToTakGpt(text)
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            setSendingState(false)
            if (!outcome.success) {
                setStatus(outcome.message)
                return@runOnUiThread
            }
            val sent = "${getString(R.string.chat_you)}\n$text"
            conversationTranscript = listOf(conversationTranscript, sent)
                .filter { it.isNotBlank() }
                .joinToString("\n\n")
            renderTranscript()
            composer.setText("")
            setStatus(R.string.chat_submitted)
        }
    }

    private fun beginVoiceCommand(
        catalogRevision: String,
        command: VoiceCommandV1,
        spec: VoiceCommandSpec,
        prefilledInputs: Map<String, Any> = emptyMap(),
        diagnosticId: String? = null,
    ) {
        val pending = PendingVoiceCommand(catalogRevision, command, spec, diagnosticId)
        prefilledInputs.forEach { (name, value) ->
            val input = spec.inputs.singleOrNull { it.name == name }
            val argument = input?.let { toVoiceCommandArgument(it, value) }
            if (argument == null) {
                recordVoiceOutcome(diagnosticId, R.string.voice_log_invalid_input)
                setStatus(getString(R.string.chat_local_command_invalid_input, input?.label ?: name))
                return
            }
            pending.arguments[name] = argument
        }
        val firstInput = spec.inputs.firstOrNull {
            it.required && it.name !in pending.arguments
        }
        if (firstInput != null) {
            recordVoiceOutcome(diagnosticId, R.string.voice_log_needs_input)
            pendingVoiceCommand = pending
            composer.setText("")
            setStatus(getString(R.string.chat_local_command_prompt, firstInput.label))
            return
        }
        dispatchVoiceCommand(pending)
    }

    private fun collectVoiceCommandInput(text: String, pending: PendingVoiceCommand, diagnosticId: String?) {
        val input = pending.spec.inputs.firstOrNull {
            it.required && it.name !in pending.arguments
        }
        if (input == null) {
            pendingVoiceCommand = null
            dispatchVoiceCommand(pending)
            return
        }
        val parsed = VoiceCommandInputParser.parseInput(text, input)
        val argument = parsed?.let { toVoiceCommandArgument(input, it) }
        if (argument == null) {
            recordVoiceOutcome(diagnosticId, R.string.voice_log_invalid_input)
            setStatus(getString(R.string.chat_local_command_invalid_input, input.label))
            return
        }
        recordVoiceOutcome(diagnosticId, R.string.voice_log_input_supplied)
        pending.arguments[input.name] = argument
        composer.setText("")
        val nextInput = pending.spec.inputs.firstOrNull {
            it.required && it.name !in pending.arguments
        }
        if (nextInput != null) {
            setStatus(getString(R.string.chat_local_command_prompt, nextInput.label))
            return
        }
        pendingVoiceCommand = null
        dispatchVoiceCommand(pending)
    }

    private fun toVoiceCommandArgument(
        input: VoiceCommandInputSpec,
        value: Any,
    ): VoiceCommandArgumentV1? = when (input.valueType) {
        VoiceCommandValueType.STRING ->
            (value as? String)?.let {
                VoiceCommandArgumentV1(input.name, VoiceCommandContractV1.TYPE_STRING, stringValue = it)
            }
        VoiceCommandValueType.BOOLEAN ->
            (value as? Boolean)?.let {
                VoiceCommandArgumentV1(input.name, VoiceCommandContractV1.TYPE_BOOLEAN, booleanValue = it)
            }
        VoiceCommandValueType.LONG ->
            (value as? Long)?.let {
                VoiceCommandArgumentV1(input.name, VoiceCommandContractV1.TYPE_LONG, longValue = it)
            }
        VoiceCommandValueType.DOUBLE ->
            (value as? Double)?.takeIf { it.isFinite() }?.let {
                VoiceCommandArgumentV1(input.name, VoiceCommandContractV1.TYPE_DOUBLE, doubleValue = it)
            }
    }

    private fun dispatchVoiceCommand(pending: PendingVoiceCommand) {
        val generation = activityGeneration
        val request = VoiceCommandRequestV1(
            requestId = java.util.UUID.randomUUID().toString(),
            catalogRevision = pending.catalogRevision,
            commandId = pending.command.commandId,
            arguments = pending.arguments.values.toList(),
        )
        setSendingState(true)
        setStatus(R.string.chat_local_commands_loading)
        thread(name = "tak-gpt-command-invoke") {
            val outcome = TemplatePluginRuntime.invokeVoiceCommand(request, pending.command) { isCurrentAction(generation) }
            val diagnosticOutcome = when (outcome) {
                is VoiceCommandInvocation.Failed ->
                    if (outcome.outcomeUnknown) R.string.voice_log_outcome_unknown else R.string.voice_log_failed
                is VoiceCommandInvocation.ConfirmationRequired -> R.string.voice_log_confirmation_required
                is VoiceCommandInvocation.Completed -> when (outcome.result.code) {
                    VoiceCommandContractV1.OK -> R.string.voice_log_completed
                    VoiceCommandContractV1.ACCEPTED -> R.string.voice_log_accepted
                    VoiceCommandContractV1.NOT_FOUND -> R.string.voice_log_not_found
                    else -> R.string.voice_log_failed
                }
            }
            recordVoiceOutcome(pending.diagnosticId, diagnosticOutcome)
            when (outcome) {
                is VoiceCommandInvocation.Failed ->
                    logVoiceEvent("Host command failed; outcomeUnknown=${outcome.outcomeUnknown}")
                is VoiceCommandInvocation.Completed ->
                    logVoiceEvent("Host command returned code=${outcome.result.code}")
                is VoiceCommandInvocation.ConfirmationRequired ->
                    logVoiceEvent("Host command requires in-screen confirmation")
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                setSendingState(false)
                composer.setText("")
                when (outcome) {
                    is VoiceCommandInvocation.Failed -> setStatus(
                        if (outcome.outcomeUnknown) {
                            getString(R.string.chat_local_command_unknown)
                        } else {
                            getString(R.string.chat_local_command_failed, outcome.message)
                        },
                    )
                    is VoiceCommandInvocation.Completed -> {
                        setStatus(voiceCommandResultMessage(pending.command, outcome.result, request.arguments))
                    }
                    is VoiceCommandInvocation.ConfirmationRequired -> {
                        launchHostConfirmation(outcome.pendingIntent, outcome.expiresAt, generation)
                    }
                }
            }
        }
    }

    private fun isCurrentAction(generation: Int): Boolean =
        activityResumed && activityGeneration == generation

    private fun launchHostConfirmation(pendingIntent: PendingIntent, expiresAt: Long, generation: Int) {
        if (!isCurrentAction(generation) || SystemClock.elapsedRealtime() >= expiresAt) {
            setStatus(R.string.chat_local_confirmation_unavailable)
            return
        }
        try {
            startIntentSender(pendingIntent.intentSender, null, 0, 0, 0)
            setStatus(R.string.chat_local_confirmation_pending)
        } catch (_: IntentSender.SendIntentException) {
            setStatus(R.string.chat_local_confirmation_unavailable)
        } catch (_: SecurityException) {
            setStatus(R.string.chat_local_confirmation_unavailable)
        }
    }

    private fun voiceCommandResultMessage(
        command: VoiceCommandV1,
        result: VoiceCommandResultV1,
        arguments: List<VoiceCommandArgumentV1>,
    ): CharSequence = when (result.code) {
        VoiceCommandContractV1.OK -> {
            if (command.readOnly) {
                val outputLabels = command.outputs.associate { it.name to it.label }
                val values = result.values.joinToString("\n") { value ->
                    val label = outputLabels[value.name] ?: value.name
                    "$label: ${voiceCommandValue(value)}"
                }
                val sources = result.provenance.joinToString("\n") { source ->
                    "${source.label} (${source.revision})"
                }
                listOf(values, sources).filter { it.isNotBlank() }.joinToString("\n")
                    .ifBlank { getString(R.string.chat_local_command_complete) }
            } else {
                result.message?.takeIf { it.isNotBlank() }
                    ?: getString(R.string.chat_local_command_complete)
            }
        }
        VoiceCommandContractV1.ACCEPTED -> {
            val isPointDrop = command.commandId in setOf(
                "builtin.marker.drop_at_location",
                "builtin.marker.drop_friendly_at_location",
                "marker.drop_at_location",
                "marker.drop_friendly_at_location",
            )
            val type = arguments.singleOrNull { it.name == "type" && it.type == VoiceCommandContractV1.TYPE_STRING }
                ?.stringValue?.takeIf { it.isNotBlank() }
            val title = arguments.singleOrNull { it.name == "title" && it.type == VoiceCommandContractV1.TYPE_STRING }
                ?.stringValue?.takeIf { it.isNotBlank() }
            if (isPointDrop && type != null && title != null) {
                getString(R.string.chat_point_requested, type, title)
            } else {
                getString(R.string.chat_local_command_accepted)
            }
        }
        VoiceCommandContractV1.CONFIRMATION_REQUIRED ->
            result.message?.takeIf { it.isNotBlank() } ?: getString(R.string.chat_local_command_confirm)
        VoiceCommandContractV1.STALE_CATALOG -> getString(R.string.chat_local_command_stale)
        VoiceCommandContractV1.OUTCOME_UNKNOWN -> getString(R.string.chat_local_command_unknown)
        VoiceCommandContractV1.NOT_FOUND -> getString(
            if (command.commandId in setOf("builtin.marker.clear_last", "marker.clear_last", "builtin.marker.clear_by_title"))
                R.string.chat_point_not_found else R.string.chat_local_command_not_found,
        )
        else -> result.message?.takeIf { it.isNotBlank() }
            ?: getString(R.string.chat_local_command_failed, "WearTAK returned code ${result.code}")
    }

    private fun voiceCommandValue(value: VoiceCommandArgumentV1): String = when (value.type) {
        VoiceCommandContractV1.TYPE_STRING -> value.stringValue.orEmpty()
        VoiceCommandContractV1.TYPE_BOOLEAN -> value.booleanValue.toString()
        VoiceCommandContractV1.TYPE_LONG -> value.longValue.toString()
        VoiceCommandContractV1.TYPE_DOUBLE -> value.doubleValue.toString()
        else -> ""
    }

    private fun openWearTakMap() {
        val hostPackage = TemplatePluginRuntime.currentSnapshot().hostPackageName
        if (hostPackage.isNullOrBlank()) {
            setStatus(R.string.chat_host_unavailable)
            return
        }
        val mapIntent = Intent().setClassName(
            hostPackage,
            "$hostPackage.presentation.MapActivity",
        )
        try {
            startActivity(mapIntent)
            composer.setText("")
            setStatus(R.string.chat_map_opening)
        } catch (_: ActivityNotFoundException) {
            setStatus(R.string.chat_map_unavailable)
        } catch (_: SecurityException) {
            setStatus(R.string.chat_map_unavailable)
        }
    }

    private fun requestFriendlyMarker() {
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            requestFriendlyMarkerAtCurrentLocation()
            return
        }
        setSendingState(true)
        setStatus(R.string.chat_location_permission_request)
        locationPermissions.launch(
            arrayOf(
                Manifest.permission.ACCESS_COARSE_LOCATION,
                Manifest.permission.ACCESS_FINE_LOCATION,
            ),
        )
    }

    private fun requestFriendlyMarkerAtCurrentLocation() {
        setSendingState(true)
        setStatus(R.string.chat_getting_location)
        val locationManager = getSystemService(LocationManager::class.java)
        if (!locationManager.allProviders.contains(LocationManager.GPS_PROVIDER) ||
            !locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER)
        ) {
            setSendingState(false)
            setStatus(R.string.chat_gps_unavailable)
            return
        }
        try {
            locationManager.getCurrentLocation(
                LocationManager.GPS_PROVIDER,
                null,
                mainExecutor,
            ) { location ->
                if (isFinishing || isDestroyed) return@getCurrentLocation
                if (location == null ||
                    !location.latitude.isFinite() ||
                    !location.longitude.isFinite()
                ) {
                    setSendingState(false)
                    setStatus(R.string.chat_location_unavailable)
                    return@getCurrentLocation
                }
                val outcome = TemplatePluginRuntime.publishFriendlyMarker(
                    location.latitude,
                    location.longitude,
                )
                setSendingState(false)
                if (outcome.success) {
                    composer.setText("")
                    setStatus(R.string.chat_marker_requested)
                } else {
                    setStatus(outcome.message)
                }
            }
        } catch (_: SecurityException) {
            setSendingState(false)
            setStatus(R.string.chat_location_permission_denied)
        } catch (_: IllegalArgumentException) {
            setSendingState(false)
            setStatus(R.string.chat_gps_unavailable)
        }
    }

    private fun setSendingState(sending: Boolean) {
        sendingMessage = sending
        keyboardSendButton.isEnabled = !sending
        updateMicAvailability()
    }

    private fun updateMicAvailability() {
        micButton.isEnabled = offlineModel != null && !awaitingFinalResult && !sendingMessage
    }

    private fun renderChatRouteStatus() {
        bridgeStatusView.setText(R.string.chat_bridge_unavailable)
        bridgeStatusView.visibility =
            if (keyboardPanel.visibility == View.VISIBLE && !TemplatePluginRuntime.isChatDispatchAvailable()) {
                View.VISIBLE
            } else {
                View.GONE
            }
    }

    private fun setStatus(message: CharSequence) {
        statusView.text = message
        statusView.visibility = if (message.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun setStatus(message: Int) = setStatus(getText(message))

    private fun showVoiceMode() {
        moveStatus(voicePanel, voicePanel.indexOfChild(micButton) + 1)
        titleView.visibility = View.GONE
        bridgeStatusView.visibility = View.GONE
        transcriptScroll.visibility = View.GONE
        keyboardPanel.visibility = View.GONE
        voicePanel.visibility = View.VISIBLE
        updateTranscriptPreview()
        if (activityStarted) prepareOfflineSpeech()
        (getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager)
            ?.hideSoftInputFromWindow(composer.windowToken, 0)
        composer.clearFocus()
    }

    private fun moveStatus(target: LinearLayout, index: Int) {
        val current = statusView.parent as LinearLayout
        if (current === target) return
        current.removeView(statusView)
        target.addView(statusView, index, matchWidth())
    }

    private fun actionButton(label: Int): Button = Button(this).apply {
        text = getString(label)
        setAllCaps(false)
        textSize = 12f
        setTextColor(getColor(R.color.tak_gpt_text))
        backgroundTintList = ColorStateList.valueOf(getColor(R.color.tak_gpt_surface))
        minHeight = dp(48)
    }

    private inline fun <T> accessVoiceLog(block: () -> T): T? = try {
        block()
    } catch (error: IOException) {
        reportVoiceLogError(error)
        null
    } catch (error: JSONException) {
        reportVoiceLogError(error)
        null
    } catch (error: SecurityException) {
        reportVoiceLogError(error)
        null
    }

    private fun reportVoiceLogError(error: Exception) {
        Log.e(TAG, "Voice log storage error: ${error.javaClass.simpleName}")
        runOnUiThread {
            if (!isFinishing && !isDestroyed) {
                voiceLogButton.setText(R.string.voice_log_error_button)
                setStatus(R.string.voice_log_error)
            }
        }
    }

    private fun recordVoiceOutcome(id: String?, outcome: Int) {
        if (id != null) accessVoiceLog { voiceDiagnosticLog.updateOutcome(id, getString(outcome)) }
    }

    private fun refreshVoiceLogButton() {
        val enabled = accessVoiceLog { voiceDiagnosticLog.isEnabled() } ?: return
        voiceLogButton.isChecked = enabled
        voiceLogButton.setText(R.string.voice_log_button)
    }

    private fun showVoiceLogMenu() {
        val enabled = accessVoiceLog { voiceDiagnosticLog.isEnabled() } ?: return
        val actions = arrayOf(
            getString(R.string.voice_log_view),
            getString(R.string.voice_log_share),
            getString(R.string.voice_log_clear),
            getString(R.string.voice_log_share_contact),
        )
        val title = TextView(this).apply {
            setText(if (enabled) R.string.voice_log_title_on else R.string.voice_log_title_off)
            gravity = Gravity.CENTER
            textSize = 12f
            setPadding(dp(40), dp(24), dp(40), dp(4))
        }
        AlertDialog.Builder(this)
            .setCustomTitle(title)
            .setItems(actions) { _, selected ->
                when (selected) {
                    0 -> showVoiceLog()
                    1 -> shareVoiceLog()
                    2 -> confirmClearVoiceLog()
                    3 -> shareVoiceLogToContact()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun voiceLogText(): String? {
        val entries = accessVoiceLog { voiceDiagnosticLog.readEntries() } ?: return null
        if (entries.isEmpty()) return getString(R.string.voice_log_empty)
        val formatter = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM)
        return entries.asReversed().joinToString("\n\n") { entry ->
            val details = if (entry.text.isEmpty()) entry.outcome else "${entry.text}\n${entry.outcome}"
            "${formatter.format(Date(entry.timestamp))}\n$details"
        }
    }

    private fun showVoiceLog() {
        val text = voiceLogText() ?: return
        AlertDialog.Builder(this)
            .setTitle(R.string.voice_log_view)
            .setMessage(text)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun shareVoiceLog() {
        val text = voiceLogText() ?: return
        try {
            startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, text)
            }, getString(R.string.voice_log_share)))
        } catch (_: ActivityNotFoundException) {
            setStatus(R.string.voice_log_share_unavailable)
        }
    }

    private fun shareVoiceLogToContact() {
        if (pendingLogShare != null || logShareStaging) {
            setStatus(R.string.voice_log_share_in_progress)
            return
        }
        val client = TemplatePluginRuntime.voiceLogShareClient()
        if (client == null) {
            setStatus(R.string.voice_log_contact_unavailable)
            return
        }
        val text = voiceLogText() ?: return
        val generation = activityGeneration
        logShareStaging = true
        setStatus(R.string.voice_log_contact_staging)
        thread(name = "tak-gpt-log-stage") {
            val result = client.stage(applicationContext, text) {
                isCurrentAction(generation) && TemplatePluginRuntime.isCurrentVoiceLogShareClient(client)
            }
            val cancelled = result is VoiceLogShareResult.Staged &&
                (!isCurrentAction(generation) || !TemplatePluginRuntime.isCurrentVoiceLogShareClient(client))
            if (cancelled) {
                client.cancel(result.requestId)
            }
            runOnUiThread {
                logShareStaging = false
                if (!isCurrentAction(generation) || !TemplatePluginRuntime.isCurrentVoiceLogShareClient(client)) {
                    if (!cancelled && result is VoiceLogShareResult.Staged) {
                        thread(name = "tak-gpt-log-cancel") { client.cancel(result.requestId) }
                    }
                    return@runOnUiThread
                }
                when (result) {
                    is VoiceLogShareResult.Staged -> {
                        pendingLogShare = PendingLogShare(client, result.requestId)
                        scheduleVoiceLogSharePoll()
                    }
                    is VoiceLogShareResult.Failed -> setStatus(result.message)
                    else -> setStatus(R.string.voice_log_contact_error)
                }
            }
        }
    }

    private fun scheduleVoiceLogSharePoll() {
        val share = pendingLogShare ?: return
        if (!activityResumed || share.polling) return
        logShareHandler.removeCallbacks(pollLogShare)
        val delay = (share.lastPollAt + LogShare.MIN_POLL_INTERVAL_MS - SystemClock.elapsedRealtime()).coerceAtLeast(0)
        logShareHandler.postDelayed(pollLogShare, delay)
    }

    private fun pollVoiceLogShare() {
        val share = pendingLogShare ?: return
        if (!activityResumed || share.polling) return
        if (!TemplatePluginRuntime.isCurrentVoiceLogShareClient(share.client)) {
            pendingLogShare = null
            setStatus(R.string.voice_log_contact_disconnected)
            return
        }
        share.polling = true
        share.lastPollAt = SystemClock.elapsedRealtime()
        thread(name = "tak-gpt-log-status") {
            val result = if (activityResumed && TemplatePluginRuntime.isCurrentVoiceLogShareClient(share.client)) {
                share.client.status(share.requestId)
            } else {
                null
            }
            runOnUiThread {
                share.polling = false
                if (pendingLogShare !== share || !activityResumed) return@runOnUiThread
                if (result == null) {
                    scheduleVoiceLogSharePoll()
                    return@runOnUiThread
                }
                if (!TemplatePluginRuntime.isCurrentVoiceLogShareClient(share.client)) {
                    pendingLogShare = null
                    setStatus(R.string.voice_log_contact_disconnected)
                    return@runOnUiThread
                }
                when (result) {
                    is VoiceLogShareResult.Failed -> {
                        pendingLogShare = null
                        setStatus(result.message)
                    }
                    is VoiceLogShareResult.Status -> when (result.state) {
                        LogShare.STAGING -> setStatus(R.string.voice_log_contact_staging)
                        LogShare.READY -> {
                            if (!share.reviewLaunched && !share.reviewPromptShown) showLogReviewPrompt(share)
                        }
                        LogShare.REVIEWING -> setStatus(R.string.voice_log_contact_reviewing)
                        LogShare.SENDING -> setStatus(R.string.voice_log_contact_sending)
                        LogShare.RECEIVED -> finishVoiceLogShare(R.string.voice_log_contact_received)
                        LogShare.REJECTED -> finishVoiceLogShare(R.string.voice_log_contact_rejected)
                        LogShare.UNCONFIRMED -> finishVoiceLogShare(R.string.voice_log_contact_unconfirmed)
                        LogShare.TRANSFER_FAILED -> finishVoiceLogShare(R.string.voice_log_contact_failed)
                        LogShare.CANCELLED -> finishVoiceLogShare(R.string.voice_log_contact_cancelled)
                        LogShare.STAGE_EXPIRED -> finishVoiceLogShare(R.string.voice_log_contact_expired)
                    }
                    else -> finishVoiceLogShare(R.string.voice_log_contact_error)
                }
                scheduleVoiceLogSharePoll()
            }
        }
    }

    private fun showLogReviewPrompt(share: PendingLogShare) {
        share.reviewPromptShown = true
        AlertDialog.Builder(this)
            .setMessage(R.string.voice_log_contact_ready)
            .setPositiveButton(R.string.voice_log_contact_review) { _, _ -> requestLogReview(share) }
            .setNegativeButton(android.R.string.cancel) { _, _ -> cancelLogShare(share) }
            .setOnCancelListener { cancelLogShare(share) }
            .show()
    }

    private fun requestLogReview(share: PendingLogShare) {
        if (pendingLogShare !== share || !activityResumed) return
        val generation = activityGeneration
        thread(name = "tak-gpt-log-review") {
            val result = if (isCurrentAction(generation) && TemplatePluginRuntime.isCurrentVoiceLogShareClient(share.client)) {
                share.client.review(share.requestId)
            } else {
                null
            }
            runOnUiThread {
                if (pendingLogShare !== share || !isCurrentAction(generation) ||
                    !TemplatePluginRuntime.isCurrentVoiceLogShareClient(share.client)
                ) return@runOnUiThread
                when (result) {
                    is VoiceLogShareResult.Review -> {
                        if (SystemClock.elapsedRealtime() >= result.expiresAt) {
                            finishVoiceLogShare(R.string.voice_log_contact_expired)
                            return@runOnUiThread
                        }
                        try {
                            share.reviewLaunched = true
                            startIntentSender(result.intent.intentSender, null, 0, 0, 0)
                            setStatus(R.string.voice_log_contact_reviewing)
                        } catch (_: IntentSender.SendIntentException) {
                            share.reviewLaunched = false
                            cancelLogShare(share)
                            setStatus(R.string.voice_log_contact_error)
                        } catch (_: SecurityException) {
                            share.reviewLaunched = false
                            cancelLogShare(share)
                            setStatus(R.string.voice_log_contact_error)
                        }
                    }
                    is VoiceLogShareResult.Failed -> {
                        pendingLogShare = null
                        setStatus(result.message)
                    }
                    else -> finishVoiceLogShare(R.string.voice_log_contact_error)
                }
            }
        }
    }

    private fun cancelLogShare(share: PendingLogShare) {
        if (pendingLogShare !== share) return
        pendingLogShare = null
        logShareHandler.removeCallbacks(pollLogShare)
        thread(name = "tak-gpt-log-cancel") {
            val code = share.client.cancel(share.requestId)
            runOnUiThread {
                if (activityResumed && pendingLogShare == null && !logShareStaging) {
                    setStatus(if (code == LogShare.OK) R.string.voice_log_contact_cancelled else R.string.voice_log_contact_disconnected)
                }
            }
        }
    }

    private fun finishVoiceLogShare(message: Int) {
        pendingLogShare = null
        logShareHandler.removeCallbacks(pollLogShare)
        setStatus(message)
    }

    private fun confirmClearVoiceLog() {
        AlertDialog.Builder(this)
            .setTitle(R.string.voice_log_clear)
            .setMessage(R.string.voice_log_clear_confirm)
            .setPositiveButton(R.string.voice_log_clear) { _, _ ->
                accessVoiceLog { voiceDiagnosticLog.clear() } ?: return@setPositiveButton
                setStatus(R.string.voice_log_cleared)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun updateMicButton() {
        micButton.backgroundTintList = ColorStateList.valueOf(
            getColor(if (isListening) R.color.tak_gpt_warning else R.color.tak_gpt_accent),
        )
        micButton.contentDescription = getString(
            if (isListening) R.string.chat_release_to_finish else R.string.chat_hint_voice,
        )
    }

    private fun logVoiceEvent(message: String) {
        if (BuildConfig.DEBUG) Log.i(TAG, message)
    }

    private fun matchWidth() = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT,
        LinearLayout.LayoutParams.WRAP_CONTENT,
    )

    private fun matchParent() = LinearLayout.LayoutParams.MATCH_PARENT

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
        private const val TAG = "TakGptMainActivity"
        private const val SAMPLE_RATE_HZ = 16_000
    }
}
