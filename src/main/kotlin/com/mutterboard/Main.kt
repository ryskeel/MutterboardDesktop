package com.mutterboard

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.LocalScrollbarStyle
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.unit.Density
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.key.nativeKeyCode
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.platform.Font
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Tray
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberTrayState
import androidx.compose.ui.window.rememberWindowState
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection

enum class Status { IDLE, RECORDING, TRANSCRIBING, DONE, ERROR }

/**
 * A chat line doesn't end with a period. Only a lone one goes; "?", "!" and an
 * ellipsis are meant. Identical to the Android app's DictationSession helper.
 */
internal fun dropFinalPeriod(text: String): String =
    if (text.endsWith(".") && !text.endsWith("..")) text.dropLast(1).trimEnd() else text

/** Where dictation runs. Cloud always cleans up; local makes it optional. */
enum class Engine { CLOUD, LOCAL }

/**
 * Owns the whole record -> Parakeet -> refiner -> clipboard flow and exposes it
 * as observable Compose state. Callbacks arrive on OkHttp threads and write
 * snapshot state directly, which Compose marshals to a recomposition.
 */
class DictationController {
    private val settings = Settings()
    private val recorder = AudioRecorder()
    private val sounds = SoundPlayer(settings.cacheDir)
    private val store = RecordingStore {
        RecordingStore.Retention(settings.historyMaxTakes, settings.historyMaxDays)
    }

    var offlineReady by mutableStateOf(OfflinePaths.allReady())
        private set
    /**
     * Whether the cleanup model is resident on the GPU. Drives the tray's
     * load/unload item — the RTX card is shared with games, and a few GB of
     * VRAM sitting idle between dictations is worth handing back.
     */
    var modelLoaded by mutableStateOf(false)
        private set
    /** Non-null while the model download runs; 0..1 across all artifacts. */
    var downloadProgress by mutableStateOf<Float?>(null)
        private set
    var downloadMessage by mutableStateOf<String?>(null)
        private set
    var soundEnabled by mutableStateOf(settings.soundEnabled)
        private set
    var soundVolume by mutableStateOf(settings.soundVolume)
        private set
    var launchAtStartup by mutableStateOf(settings.launchAtStartup)
        private set
    var cleanupEnabled by mutableStateOf(settings.cleanupEnabled)
        private set
    var engine by mutableStateOf(
        when (settings.engine) {
            "cloud" -> Engine.CLOUD
            "local" -> Engine.LOCAL
            else -> if (OfflinePaths.allReady()) Engine.LOCAL else Engine.CLOUD
        },
    )
        private set
    var apiKey by mutableStateOf(settings.apiKey)
        private set
    var customWords by mutableStateOf(parseWords(settings.vocabulary))
        private set
    var shortcut by mutableStateOf(settings.shortcut)
        private set
    var status by mutableStateOf(Status.IDLE)
        private set
    var message by mutableStateOf<String?>(null)
        private set
    /** Every retained dictation, newest first — the History card's model. */
    var takes by mutableStateOf<List<Take>>(emptyList())
        private set
    /** Ids currently being re-transcribed from the History card. */
    var retrying by mutableStateOf<Set<String>>(emptySet())
        private set
    var historyBytes by mutableStateOf(0L)
        private set
    var historyMaxTakes by mutableStateOf(settings.historyMaxTakes)
        private set
    var historyMaxDays by mutableStateOf(settings.historyMaxDays)
        private set
    var hotkeyStatus by mutableStateOf("Setting up shortcut…")
        private set
    val appVersion = Updater.currentVersion
    var updateState by mutableStateOf<UpdateState>(UpdateState.Idle)
        private set

    /** Id of the take being recorded, so the WAV is indexed under the right one. */
    private var pendingId: String? = null

    /** The take the user is waiting on — the only one allowed to drive the UI. */
    @Volatile
    private var liveTakeId: String? = null

    init {
        // Publish every history change back into snapshot state; the store is
        // written from OkHttp threads, worker threads, and the UI alike.
        store.onChange = { list ->
            takes = list
            historyBytes = store.bytesOnDisk()
        }
        // Recover anything the last run left mid-flight: takes stuck PENDING
        // become retryable, orphan WAVs get adopted back into the index.
        store.reconcile()

        // Warm the engines at startup (autostart, typically) so even the first
        // dictation is fast.
        if (engine == Engine.LOCAL && OfflinePaths.allReady()) warmOffline()
        // Quiet startup check so the About card can offer an update without a
        // click; failures stay silent here.
        checkForUpdates(silent = true)
    }

    fun checkForUpdates(silent: Boolean = false) {
        when (updateState) {
            UpdateState.Checking, is UpdateState.Downloading, UpdateState.Installing -> return
            else -> {}
        }
        if (!silent) updateState = UpdateState.Checking
        Updater.checkLatest { release, err ->
            updateState = when {
                err != null -> if (silent) UpdateState.Idle else UpdateState.Failed(err)
                release != null && Updater.isNewer(release.version) -> UpdateState.Available(release)
                else -> if (silent) UpdateState.Idle else UpdateState.UpToDate
            }
        }
    }

    fun installUpdate() {
        val release = (updateState as? UpdateState.Available)?.release ?: return
        updateState = UpdateState.Downloading(0f)
        Updater.downloadAndInstall(
            release = release,
            cacheDir = settings.cacheDir,
            onProgress = { updateState = UpdateState.Downloading(it) },
            onInstalling = { updateState = UpdateState.Installing },
            onDone = { err ->
                updateState =
                    if (err != null) UpdateState.Failed(err)
                    else UpdateState.Installed(release.version)
            },
        )
    }

    fun reportHotkeyStatus(v: String) { hotkeyStatus = v }

    /** True when the desktop won't let the app register a shortcut at all. */
    var hotkeyManual by mutableStateOf(false)
        private set
    fun reportHotkeyManual() { hotkeyManual = true }

    fun currentLevel(): Float = recorder.level

    fun updateCustomWords(words: List<String>) {
        customWords = words
        // Stored newline-separated like the Android app's custom_words pref.
        settings.vocabulary = words.joinToString("\n")
    }
    fun updateShortcut(v: String) { shortcut = v; settings.shortcut = v }
    fun updateSoundEnabled(v: Boolean) { soundEnabled = v; settings.soundEnabled = v }
    fun updateSoundVolume(v: Float) { soundVolume = v }
    fun commitSoundVolume() {
        settings.soundVolume = soundVolume
        // Preview the cue at the new volume so the slider is tunable by ear.
        if (soundEnabled) sounds.playStart(soundVolume)
    }
    /**
     * Turning cleanup off stops llama-server outright so its memory goes back
     * to whatever else is running; turning it on warms it again if the models
     * are present.
     */
    fun updateCleanupEnabled(v: Boolean) {
        cleanupEnabled = v
        settings.cleanupEnabled = v
        if (v) {
            if (engine == Engine.LOCAL && OfflinePaths.allReady()) warmOffline()
        } else if (status != Status.TRANSCRIBING) {
            LlamaServer.stop()
            modelLoaded = false
        }
    }

    fun updateApiKey(v: String) { apiKey = v; settings.apiKey = v }

    /**
     * Switching to cloud hands the local models' memory straight back — on a
     * Steam Deck that memory is the game's. Switching to local warms them.
     * Refused mid-dictation so the take in flight keeps the engine it began on.
     */
    fun updateEngine(v: Engine) {
        if (status == Status.RECORDING || status == Status.TRANSCRIBING) return
        engine = v
        settings.engine = if (v == Engine.CLOUD) "cloud" else "local"
        message = null
        if (v == Engine.CLOUD) {
            LlamaServer.stop()
            WarmParakeet.unload()
            modelLoaded = false
        } else if (OfflinePaths.allReady()) {
            warmOffline()
        }
    }

    fun updateLaunchAtStartup(v: Boolean) {
        launchAtStartup = v
        settings.launchAtStartup = v
        Autostart.sync(v)
    }

    /**
     * Bring the offline engines up off the UI thread: Parakeet into this
     * process, llama-server as a child, then one prime request so the big
     * cleanup prompt is prefix-cached before the first real dictation.
     */
    private fun warmOffline() {
        val cleanup = cleanupEnabled
        if (cleanup) LlamaServer.ensureRunning()
        modelLoaded = LlamaServer.isRunning()
        Thread {
            WarmParakeet.ensureLoaded()
            if (cleanup && LlamaServer.awaitHealthy(60_000) && LlamaServer.shouldPrime()) {
                Refiner().prime()
            }
            modelLoaded = LlamaServer.isRunning()
        }.apply { isDaemon = true }.start()
    }

    /**
     * Hand the GPU back to whatever else wants it (a game, typically). Nothing
     * is deleted: the next dictation calls [warmOffline] again and pays the
     * ~2s warm-up once. Refused mid-dictation — pulling the model out from
     * under a take in flight is exactly the kind of loss 1.3.0 exists to stop.
     */
    fun unloadModels() {
        if (status == Status.RECORDING || status == Status.TRANSCRIBING) return
        LlamaServer.unload()
        WarmParakeet.unload()
        modelLoaded = false
    }

    /** Put the engines back without waiting for a dictation to do it. */
    fun loadModels() {
        if (engine != Engine.LOCAL || !OfflinePaths.allReady()) return
        warmOffline()
    }

    /**
     * Deletes the local engine from disk. Local dictation is unavailable until
     * the models are downloaded again; the cloud engine is unaffected.
     */
    fun removeOfflineModels() {
        LlamaServer.stop()
        WarmParakeet.unload()
        modelLoaded = false
        offlineReady = false
        downloadMessage = null
        Thread {
            with(OfflinePaths) {
                listOf(
                    sherpaDir, llamaDir, llamaVulkanDir,
                    java.io.File(dataDir, "models"),
                    java.io.File(dataDir, "downloads"),
                ).forEach { it.deleteRecursively() }
            }
            offlineReady = OfflinePaths.allReady()
        }.apply { isDaemon = true }.start()
    }

    fun downloadOfflineModels() {
        if (downloadProgress != null) return
        downloadProgress = 0f
        downloadMessage = null
        OfflineDownloader(
            onProgress = { p, label ->
                downloadProgress = p
                downloadMessage = label
            },
            onDone = { err ->
                downloadProgress = null
                downloadMessage = err
                offlineReady = OfflinePaths.allReady()
                if (err == null && engine == Engine.LOCAL) warmOffline()
            },
        ).start()
    }

    private var lastToggleAt = 0L

    /** Set while the shortcut box is recording a new combo; toggles are ignored. */
    @Volatile private var capturingShortcut = false
    fun setCapturingShortcut(v: Boolean) { capturingShortcut = v }

    fun toggle() {
        // Covers paths the app can't suspend, like a desktop shortcut running --toggle.
        if (capturingShortcut) {
            println("[dictation] toggle ignored while setting the shortcut")
            return
        }
        // One key press can arrive twice: the app's own grab plus a desktop
        // shortcut running --toggle (the old advice on Cinnamon), both bound to
        // the same key. Start-then-stop in a few ms would lose the take.
        val now = System.currentTimeMillis()
        if (now - lastToggleAt < TOGGLE_DEBOUNCE_MS) {
            println("[dictation] duplicate toggle ignored")
            return
        }
        lastToggleAt = now
        when (status) {
            Status.RECORDING -> stopAndProcess()
            Status.TRANSCRIBING -> {} // busy; ignore
            else -> startRecording()
        }
    }

    private fun startRecording() {
        if (engine == Engine.CLOUD && apiKey.isBlank()) {
            status = Status.ERROR
            message = "Add your Groq API key first."
            return
        }
        if (engine == Engine.LOCAL && !OfflinePaths.allReady()) {
            status = Status.ERROR
            message = "Download the speech models first."
            return
        }
        // Load the local models (or open the connection to Groq) while the
        // user is still speaking.
        if (engine == Engine.LOCAL) warmOffline() else GroqWhisperClient(apiKey).run { warmUp(); close() }
        if (!recorder.isSupported()) {
            status = Status.ERROR
            message = "No microphone input line is available."
            return
        }
        try {
            // Straight into the recordings directory, not a temp file: from
            // here on the audio exists on disk and outlives anything that can
            // go wrong downstream.
            pendingId = store.newId()
            recorder.start(store.newAudioFile(pendingId!!))
            status = Status.RECORDING
            message = null
            if (soundEnabled) sounds.playStart(soundVolume)
        } catch (e: Exception) {
            pendingId = null
            status = Status.ERROR
            message = "Could not open the microphone: ${e.message}"
        }
    }

    private fun stopAndProcess() {
        val capture = recorder.stop()
        val id = pendingId ?: store.newId()
        pendingId = null
        // After the mic closes (so the pop can't bleed into the take), and
        // including the too-short case — the ear always hears recording end.
        if (soundEnabled) sounds.playStop(soundVolume)

        val (wav, durationMs) = when (capture) {
            is AudioRecorder.Capture.TooShort -> {
                status = Status.IDLE
                message = "That was too short — hold on a bit longer."
                return
            }
            // Kept, indexed, and offered for retry: a take that reads as silent
            // is far more likely a wrong input device than a wasted press, and
            // guessing wrong here is exactly how a recording used to vanish.
            is AudioRecorder.Capture.Silent -> {
                store.add(
                    newTake(id, capture.wav, capture.durationMs).copy(
                        status = TakeStatus.FAILED,
                        error = "Nothing above the noise floor — check your microphone.",
                    ),
                )
                status = Status.ERROR
                message = "Didn't hear anything — check your microphone. The recording was kept."
                Notifier.notify(
                    "Mutterboard heard silence",
                    "Check your input device. The recording is saved in your history.",
                )
                return
            }
            is AudioRecorder.Capture.Ok -> capture.wav to capture.durationMs
        }

        // Indexed as PENDING *before* transcription starts, so a crash, a hang,
        // or a hard kill still leaves a recoverable entry pointing at real audio.
        store.add(newTake(id, wav, durationMs))
        liveTakeId = id
        status = Status.TRANSCRIBING
        message = null
        transcribe(id, wav)
    }

    private fun newTake(id: String, wav: java.io.File, durationMs: Long) = Take(
        id = id,
        at = System.currentTimeMillis(),
        durationMs = durationMs,
        audio = wav.name,
        status = TakeStatus.PENDING,
        engine = if (engine == Engine.CLOUD) "cloud" else "offline",
    )

    /**
     * Run a take through transcribe -> refine, recording every outcome against
     * its history entry.
     *
     * Both engines and both entry points land here — a live dictation and a
     * re-transcribe from the History card differ only in whether the take owns
     * the UI ([liveTakeId]). The audio is never deleted on any path through
     * this function; that is the whole point of it.
     */
    private fun transcribe(id: String, wav: java.io.File) {
        armWatchdog(id)
        // A re-transcribe runs on whatever engine is selected now, not the
        // one the take was first recorded on — that's what makes "retry with
        // the cloud" work for a take the Deck choked on.
        val cloud = engine == Engine.CLOUD
        if (cloud && apiKey.isBlank()) {
            fail(id, "add your Groq API key to transcribe")
            return
        }
        if (!cloud && !OfflinePaths.allReady()) {
            fail(id, "download the speech models to transcribe")
            return
        }
        val key = apiKey
        val cleanup = cloud || cleanupEnabled
        if (!cloud && cleanup) LlamaServer.ensureRunning()
        modelLoaded = LlamaServer.isRunning()
        val transcriber: Transcriber =
            if (cloud) {
                GroqWhisperClient(key).apply {
                    vocabularyPrompt = customWords.joinToString(", ").ifBlank { null }
                }
            } else {
                ParakeetTranscriber()
            }
        // Opened alongside the upload so the cleanup call skips the handshake.
        val cloudRefiner = if (cloud) Refiner(key).also { it.warmUp() } else null
        val t0 = System.currentTimeMillis()

        transcriber.transcribe(wav, guard(id) { result ->
            val tTranscribed = System.currentTimeMillis()
            when (result) {
                is Transcription.Failed -> {
                    transcriber.close()
                    cloudRefiner?.close()
                    fail(id, result.reason)
                }
                is Transcription.Text -> {
                    // Parakeet can't be biased toward the vocabulary the way
                    // Whisper's prompt is, so fuzzy-correct its output instead —
                    // the phone does the same on its on-device path.
                    val words = customWords
                    val raw = if (!cloud && words.isNotEmpty()) {
                        TextCorrector.apply(result.value, words)
                    } else {
                        result.value
                    }
                    // Stored before refinement, so even a crash during cleanup
                    // leaves the user's words on disk.
                    store.update(id) { it.copy(raw = raw) }
                    if (raw.isBlank()) {
                        transcriber.close()
                        cloudRefiner?.close()
                        fail(id, "no speech was recognized in the recording")
                        return@guard
                    }
                    if (!cleanup) {
                        println("[timing] parakeet=${tTranscribed - t0}ms refine=off")
                        transcriber.close()
                        succeed(id, raw, raw)
                        return@guard
                    }
                    // Refinement is best-effort by design: any failure falls
                    // back to the raw transcript rather than losing the take.
                    if (!cloud && !LlamaServer.awaitHealthy()) {
                        println("[timing] parakeet=${tTranscribed - t0}ms refine=skipped (server down)")
                        transcriber.close()
                        succeed(id, raw, raw)
                        return@guard
                    }
                    val refiner = cloudRefiner ?: Refiner()
                    refiner.refine(raw, guard(id) { refined ->
                        refiner.close()
                        transcriber.close()
                        println(
                            "[timing] transcribe=${tTranscribed - t0}ms " +
                                "refine=${System.currentTimeMillis() - tTranscribed}ms",
                        )
                        succeed(id, raw, refined ?: raw)
                    })
                }
            }
        })
    }

    /**
     * Wraps a pipeline callback so it can't escape without resolving the take.
     * An exception on an OkHttp or worker thread used to strand the dictation
     * in TRANSCRIBING forever with the transcript lost; now it lands as a
     * failed, retryable take with the audio still on disk.
     */
    private fun <T> guard(id: String, body: (T) -> Unit): (T) -> Unit = { value ->
        try {
            body(value)
        } catch (e: Throwable) {
            println("[dictation] $id threw: ${e.stackTraceToString()}")
            fail(id, "something went wrong handling the result")
        }
    }

    /** Commit a finished take, and deliver it if it's the one the user is waiting on. */
    private fun succeed(id: String, raw: String, text: String) {
        // Same as the Android IME's commit: no message ends with a lone
        // period (a chat line doesn't), and a trailing space so the next
        // dictation doesn't run into this one.
        val finished = dropFinalPeriod(text.trimEnd()) + " "
        store.update(id) {
            it.copy(status = TakeStatus.DONE, raw = raw, text = finished, error = "")
        }
        retrying = retrying - id
        if (claimLive(id)) deliver(finished)
    }

    /**
     * Record a failure against the take. The audio stays on disk and the entry
     * stays in the History card with a Re-transcribe button, so "it failed" is
     * never the same as "it's gone".
     */
    private fun fail(id: String, reason: String) {
        println("[dictation] $id failed: $reason")
        store.update(id) { it.copy(status = TakeStatus.FAILED, error = reason) }
        retrying = retrying - id
        if (!claimLive(id)) return
        status = Status.ERROR
        message = "Transcription failed: $reason. The recording is saved in your history."
        Notifier.notify(
            "Transcription failed",
            "$reason.\nThe recording was saved — retry it from Mutterboard's history.",
        )
    }

    /**
     * True if [id] is the take the user is currently waiting on, releasing the
     * claim as it answers. A background re-transcribe, or a watchdog firing
     * late on an abandoned take, must not repaint the UI for a newer dictation.
     */
    private fun claimLive(id: String): Boolean = synchronized(this) {
        if (liveTakeId != id) return false
        liveTakeId = null
        true
    }

    /**
     * Backstop for a pipeline that stops responding entirely. If a take is
     * still unresolved when this fires, it's marked failed so the user gets
     * told — and gets the retry button — instead of watching a spinner forever.
     */
    private fun armWatchdog(id: String) {
        Thread {
            Thread.sleep(WATCHDOG_MS)
            if (store.get(id)?.status != TakeStatus.PENDING) return@Thread
            fail(id, "the engine stopped responding")
        }.apply { isDaemon = true; name = "dictation-watchdog" }.start()
    }

    /** Re-run transcription for a stored take, from the History card. */
    fun retranscribe(id: String) {
        if (id in retrying) return
        val take = store.get(id) ?: return
        val wav = take.audioFile(store) ?: run {
            store.update(id) { it.copy(error = "The audio for this take is gone.") }
            return
        }
        if (engine == Engine.CLOUD && apiKey.isBlank()) {
            store.update(id) { it.copy(error = "Add your Groq API key first.") }
            return
        }
        if (engine == Engine.LOCAL && !OfflinePaths.allReady()) {
            store.update(id) { it.copy(error = "Download the speech models first.") }
            return
        }
        retrying = retrying + id
        val engineName = if (engine == Engine.CLOUD) "cloud" else "offline"
        store.update(id) { it.copy(status = TakeStatus.PENDING, error = "", engine = engineName) }
        transcribe(id, wav)
    }

    fun copyTake(take: Take) {
        val text = take.text.ifBlank { take.raw }
        if (text.isNotBlank()) {
            Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(text), null)
        }
    }

    fun deleteTake(id: String) = store.delete(id)

    fun clearHistory() = store.clear()

    /** Open the recordings folder in the file manager (portal-routed under Flatpak). */
    fun openRecordingsFolder() {
        store.audioDir.mkdirs()
        runCatching {
            ProcessBuilder("xdg-open", store.audioDir.absolutePath).start()
        }.onFailure { println("[history] could not open folder: ${it.message}") }
    }

    fun updateHistoryMaxTakes(v: Int) {
        historyMaxTakes = v
        settings.historyMaxTakes = v
        // Apply the tighter window now rather than at the next take.
        store.applyRetention()
    }

    fun updateHistoryMaxDays(v: Int) {
        historyMaxDays = v
        settings.historyMaxDays = v
        store.applyRetention()
    }

    /**
     * Put a finished dictation where the user expects it. Called only after the
     * text is already committed to the history on disk, so a clipboard that
     * gets overwritten or a paste that lands in the wrong window is an
     * annoyance rather than a loss.
     */
    private fun deliver(text: String) {
        Toolkit.getDefaultToolkit().systemClipboard
            .setContents(StringSelection(text), null)
        status = Status.DONE
        message = null
        autoPaste()
    }

    /**
     * Synthesize Ctrl+V into whatever app currently has focus, so the text is
     * pasted as one block (not typed key-by-key). Uses java.awt.Robot, which
     * injects through XWayland. Runs off the caller's thread with a small delay
     * so clipboard ownership has settled first.
     */
    private val portalPaste: PortalPaste? =
        if (PortalPaste.wanted) {
            PortalPaste(loadToken = { settings.remoteDesktopToken }, saveToken = { settings.remoteDesktopToken = it })
        } else {
            null
        }

    private fun autoPaste() {
        Thread {
            try {
                Thread.sleep(150)
                // GNOME and other non-KDE Wayland desktops: Robot's XTest only
                // reaches X11 windows, so go through the RemoteDesktop portal.
                if (portalPaste?.paste() == true) {
                    println("[paste] sent Ctrl+V via portal")
                    return@Thread
                }
                val r = java.awt.Robot()
                r.keyPress(java.awt.event.KeyEvent.VK_CONTROL)
                r.keyPress(java.awt.event.KeyEvent.VK_V)
                r.keyRelease(java.awt.event.KeyEvent.VK_V)
                r.keyRelease(java.awt.event.KeyEvent.VK_CONTROL)
                println("[paste] sent Ctrl+V")
            } catch (e: Exception) {
                println("[paste] failed: ${e.message}")
            }
        }.apply { isDaemon = true }.start()
    }

    companion object {
        /**
         * How long a live dictation may sit unresolved before the watchdog
         * calls it. Comfortably past the worst honest case — a half-hour
         * recording uploading as several segments — so it only ever fires on
         * a pipeline that has genuinely stopped.
         */
        private const val WATCHDOG_MS = 10 * 60 * 1000L

        private const val TOGGLE_DEBOUNCE_MS = 500L

        /**
         * Parses the stored vocabulary into a clean, de-duplicated word list.
         * Also splits on commas so blobs saved by the old free-text field
         * migrate cleanly.
         */
        fun parseWords(raw: String): List<String> =
            raw.split('\n', ',')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinct()
    }
}

fun main(args: Array<String>) {
    // Filled in once the UI is up; a second launch's "show" knock lands here.
    val showFromOutside = java.util.concurrent.atomic.AtomicReference<() -> Unit>()
    val toggleFromOutside = java.util.concurrent.atomic.AtomicReference<() -> Unit>()
    // --toggle starts/stops dictation in the running instance. It's the hook for
    // desktops without the GlobalShortcuts portal (Cinnamon, XFCE, ...): bind a
    // desktop shortcut to `flatpak run io.github.ryskeel.Mutterboard --toggle`.
    val toggle = args.contains("--toggle")
    val acquired = SingleInstance.acquire(knock = if (toggle) "toggle" else "show") { msg ->
        if (msg == "toggle") toggleFromOutside.get()?.invoke() else showFromOutside.get()?.invoke()
    }
    if (!acquired) {
        println(
            if (toggle) "[instance] Mutterboard is already running — told it to toggle dictation"
            else "[instance] Mutterboard is already running — told it to open its window",
        )
        return
    }
    runApp(args, showFromOutside, toggleFromOutside)
}

private fun runApp(
    args: Array<String>,
    showFromOutside: java.util.concurrent.atomic.AtomicReference<() -> Unit>,
    toggleFromOutside: java.util.concurrent.atomic.AtomicReference<() -> Unit>,
) = application {
    // --hidden is what the autostart entry passes: tray + shortcut come up,
    // but the settings window stays closed until asked for.
    // A --toggle launch with nothing running just starts Mutterboard in the tray.
    val startHidden = remember { args.contains("--hidden") || args.contains("--toggle") }
    val controller = remember { DictationController() }
    SideEffect {
        toggleFromOutside.set { javax.swing.SwingUtilities.invokeLater { controller.toggle() } }
    }
    // Keep the login entry in step with the setting (also repairs the Exec
    // path after the app is moved or reinstalled).
    LaunchedEffect(Unit) { Autostart.sync(controller.launchAtStartup) }
    val hotkey = remember {
        GlobalHotkey(
            onActivated = { javax.swing.SwingUtilities.invokeLater { controller.toggle() } },
            onUnavailable = { controller.reportHotkeyManual() },
        )
    }
    // Register the global shortcut once at startup. KDE shows an approval dialog
    // the first time; editing the combo in-app takes effect on the next launch.
    LaunchedEffect(Unit) {
        hotkey.register(controller.shortcut) { controller.reportHotkeyStatus(it) }
    }
    val trayState = rememberTrayState()
    val appIcon = painterResource("mutterboard-icon.png")
    val trayIcon = painterResource("tray-icon.png")

    // Native tray via the StatusNotifierItem D-Bus protocol. The AWT tray
    // reaches Plasma through XEmbed, which paints the transparent background
    // as a white box and drops clicks; SNI fixes both. AWT stays as the
    // fallback for desktops without a StatusNotifierWatcher.
    var sniFailed by remember { mutableStateOf(false) }
    // Closing the window only hides it: the app keeps running (hotkey and tray
    // stay live) and quits from the tray menu. "Settings" un-hides the window.
    var windowVisible by remember { mutableStateOf(!startHidden) }
    val windowRef = remember { java.util.concurrent.atomic.AtomicReference<javax.swing.JFrame?>(null) }
    val showSettings = {
        javax.swing.SwingUtilities.invokeLater {
            windowVisible = true
            windowRef.get()?.apply {
                state = java.awt.Frame.NORMAL
                toFront()
                requestFocus()
            }
        }
    }
    // Re-launching the app (icon click, `mutterboard` in a terminal) lands in
    // the single-instance socket and surfaces this window instead.
    SideEffect { showFromOutside.set(showSettings) }
    val sniTray = remember {
        SniTray(
            onToggle = { javax.swing.SwingUtilities.invokeLater { controller.toggle() } },
            onToggleModel = {
                javax.swing.SwingUtilities.invokeLater {
                    if (controller.modelLoaded) controller.unloadModels() else controller.loadModels()
                }
            },
            onSettings = { showSettings() },
            onQuit = { javax.swing.SwingUtilities.invokeLater { exitApplication() } },
        )
    }
    LaunchedEffect(Unit) {
        sniTray.start { ok -> if (!ok) sniFailed = true }
    }
    LaunchedEffect(controller.status, controller.modelLoaded) {
        sniTray.update(
            recording = controller.status == Status.RECORDING,
            transcribing = controller.status == Status.TRANSCRIBING,
            modelLoaded = controller.modelLoaded,
            statusText = controller.status.name.lowercase(),
        )
    }
    DisposableEffect(Unit) {
        onDispose { sniTray.close() }
    }

    if (sniFailed) {
        Tray(
            icon = trayIcon,
            state = trayState,
            tooltip = "Mutterboard — ${controller.status.name.lowercase()}",
            menu = {
                Item(
                    if (controller.status == Status.RECORDING) "Stop & transcribe" else "Record",
                ) { controller.toggle() }
                Item(if (controller.modelLoaded) "Unload model (free VRAM)" else "Load model") {
                    if (controller.modelLoaded) controller.unloadModels() else controller.loadModels()
                }
                Item("Settings") { showSettings() }
                Separator()
                Item("Quit") { exitApplication() }
            },
        )
    }

    Window(
        onCloseRequest = { windowVisible = false },
        visible = windowVisible,
        title = "Mutterboard",
        icon = appIcon,
        // The content below renders at UI_SCALE density (see the density override
        // in the content lambda), but WindowState sizes are in the JVM's own
        // units, which carry only the scale the JVM applied itself: 1x under
        // XWayland, where it can't see a fractional scale, but the full 2x on an
        // integer-scaled X11 desktop like Cinnamon. So scale by what the JVM
        // left over — otherwise the window is ~UI_SCALE too small on KDE, or
        // double-scaled to fill the screen on Cinnamon. 440x820 is the design
        // size in logical dp — deliberately phone-shaped, matching the Android
        // settings screen — with the height capped so it never swamps the
        // screen (see fittedWindowHeight); the content scrolls.
        state = rememberWindowState(
            width = (440 * UI_SCALE / jvmScale()).dp,
            height = fittedWindowHeight().dp,
        ),
    ) {
        SideEffect { windowRef.set(window) }
        // Skiko renders at 1x here — the JVM's X11 HiDPI path is integer-only,
        // so a fractional compositor scale (1.5, 1.7, 2.25) reads as 1 and the
        // UI comes out tiny. Override Compose's density directly, which
        // reliably scales every dp and sp. See UI_SCALE for where the number
        // comes from.
        CompositionLocalProvider(LocalDensity provides Density(UI_SCALE, 1f)) {
            MutterboardTheme {
                MainScreen(
                    controller = controller,
                    onShortcutCaptured = { combo ->
                        controller.updateShortcut(combo)
                        // X11 re-grabs when capture ends (below); elsewhere apply
                        // now — via kglobalaccel on KDE, the portal otherwise.
                        if (!GlobalHotkey.isX11Session) {
                            hotkey.rebind(combo) { controller.reportHotkeyStatus(it) }
                        }
                    },
                    // While the box waits for keys, the shortcut must do nothing:
                    // pressing the current key to re-enter it shouldn't dictate.
                    onShortcutCapturing = { active ->
                        controller.setCapturingShortcut(active)
                        if (active) {
                            hotkey.suspend()
                        } else {
                            hotkey.resume(controller.shortcut) { controller.reportHotkeyStatus(it) }
                        }
                    },
                    onRestart = {
                        Updater.relaunch()
                        exitApplication()
                    },
                )
            }
        }
    }
}

// Display scale for the density override above. Under XWayland KWin scales the
// X server up by [Xwayland] Scale and expects clients to render that much
// bigger themselves; nothing in the JVM does that for us (AWT's HiDPI path is
// integer-only on X11, so a 1.7 scale reads as 1), hence the manual override.
//
// Sources, best first: MUTTERBOARD_SCALE; on KDE, kwinrc's [Xwayland] Scale
// (exactly the factor we have to match) then KWin's output config; then
// XSETTINGS, which is how GNOME, Cinnamon, MATE and XFCE publish their scale
// to X11 clients: Xft/DPI already folds in Gdk/WindowScalingFactor and the
// text-scaling factor, so 192 at a 2x setting reads as 2.0. KDE files are
// only consulted under KDE — a home directory that once ran Plasma keeps a
// stale kwinrc that says nothing about the current desktop.
//
// Whatever we land on is remembered on disk, and a bare 1.0 never overwrites a
// remembered scale: 1.0 is also what every failed probe returns, and shipping
// a 1x UI on a 1.7x display is far worse than being one session stale. That
// case is not hypothetical — KWin rewrites kwinoutputconfig.json during login,
// and the Flatpak bind-mounts that file by inode, so an autostarted Mutterboard
// could read a transient 1.0 and stay tiny for the whole session.
//
// Lazy so it can't initialize AWT before main() has set sun.java2d.uiScale.
private val UI_SCALE: Float by lazy {
    val env = System.getenv("MUTTERBOARD_SCALE")?.toFloatOrNull()
    val toolkit = java.awt.Toolkit.getDefaultToolkit()
    val xftDpi = runCatching {
        (toolkit.getDesktopProperty("gnome.Xft/DPI") as? Int)?.takeIf { it > 0 }
            ?.let { it / 1024f }
    }.getOrNull()
    val awtDpi = runCatching { toolkit.screenResolution }.getOrDefault(96)
    val kde = System.getenv("XDG_CURRENT_DESKTOP").orEmpty()
        .split(':').any { it.equals("KDE", ignoreCase = true) }
    val xwayland = if (kde) xwaylandScale() else null
    val outputs = if (kde) kwinScale() else null
    val remembered = rememberedScale()
    val detected = (xwayland ?: outputs ?: ((xftDpi ?: awtDpi.toFloat()) / 96f)).coerceIn(1f, 3f)
    val scale = when {
        env != null -> env.coerceIn(1f, 3f)
        detected > 1.05f -> detected.also { rememberScale(it) }
        remembered != null -> remembered
        else -> detected
    }
    println(
        "[ui] scale=$scale (kde=$kde, xwayland=$xwayland, kwin=$outputs, xftDpi=$xftDpi, " +
            "awtDpi=$awtDpi, remembered=$remembered, env=${env ?: "unset"})",
    )
    scale
}

/** The scale the JVM's own HiDPI path already applies (integer-only on X11). */
private fun jvmScale(): Float = runCatching {
    java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment().defaultScreenDevice
        .defaultConfiguration.defaultTransform.scaleX.toFloat()
}.getOrNull()?.takeIf { it >= 1f } ?: 1f

/**
 * Window height in the JVM's units: the 820dp design height, capped at 70%
 * of the usable screen height. At KDE's 1.7 on a 4K panel the design height
 * fits under the cap untouched; at Cinnamon's integer 2x it would otherwise
 * cover most of the screen.
 */
private fun fittedWindowHeight(): Float {
    val design = 820 * UI_SCALE / jvmScale()
    val usable = runCatching {
        java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment().maximumWindowBounds.height
    }.getOrNull()?.takeIf { it > 0 } ?: return design
    val height = minOf(design, usable * 0.7f)
    println("[ui] window height=${height.toInt()} (design=${design.toInt()}, usable=$usable, jvmScale=${jvmScale()})")
    return height
}

/** Last scale we were confident about, so a failed probe can fall back to it. */
private fun rememberedScale(): Float? = runCatching {
    uiScaleCache().takeIf { it.canRead() }?.readText()?.trim()?.toFloatOrNull()
        ?.takeIf { it in 1.05f..3f }
}.getOrNull()

private fun rememberScale(scale: Float) {
    runCatching {
        uiScaleCache().apply { parentFile?.mkdirs() }.writeText(scale.toString())
    }
}

/** Its own file rather than a key in [Settings], which is written elsewhere. */
private fun uiScaleCache(): java.io.File {
    val xdg = System.getenv("XDG_CONFIG_HOME")
    val base = if (!xdg.isNullOrBlank()) java.io.File(xdg)
    else java.io.File(System.getProperty("user.home"), ".config")
    return java.io.File(base, "mutterboard/ui-scale")
}

/**
 * KWin's XWayland scale — the factor it stretches the X server by, and so
 * exactly what this window has to render at to come out the right size.
 * Unlike the output config, kwinrc is only written when the user changes a
 * setting, so it can't be caught half-written during login.
 */
private fun xwaylandScale(): Float? = runCatching {
    val file = kdeConfig("kwinrc")?.takeIf { it.canRead() } ?: return null
    var inSection = false
    for (raw in file.readLines()) {
        val line = raw.trim()
        if (line.startsWith("[")) {
            inSection = line.equals("[Xwayland]", ignoreCase = true)
        } else if (inSection && line.startsWith("Scale=")) {
            return@runCatching line.removePrefix("Scale=").trim().toFloatOrNull()
        }
    }
    null
}.getOrNull()

/**
 * The compositor scale from KWin's output config, taking the largest across
 * outputs. Checked at the host path first (how the Flatpak sees the RO mount)
 * and then under $XDG_CONFIG_HOME for plain installs.
 */
private fun kwinScale(): Float? = runCatching {
    val file = kdeConfig("kwinoutputconfig.json") ?: return null
    val scales = mutableListOf<Float>()
    fun walk(v: Any?) {
        when (v) {
            is org.json.JSONObject -> {
                v.optDouble("scale").takeIf { !it.isNaN() }?.let { scales.add(it.toFloat()) }
                v.keys().forEach { walk(v.opt(it)) }
            }
            is org.json.JSONArray -> (0 until v.length()).forEach { walk(v.opt(it)) }
        }
    }
    walk(org.json.JSONArray(file.readText()))
    scales.maxOrNull()
}.getOrNull()

/** A KDE config file, at the host path first and $XDG_CONFIG_HOME second. */
private fun kdeConfig(name: String): java.io.File? {
    val home = System.getProperty("user.home")
    val candidates = listOfNotNull(
        java.io.File("$home/.config/$name"),
        System.getenv("XDG_CONFIG_HOME")?.takeIf { it.isNotBlank() }
            ?.let { java.io.File(it, name) },
    )
    return candidates.firstOrNull { it.canRead() }
}

// Brand wordmark font — the same Montserrat Black the Android header uses.
private val BrandFont = FontFamily(Font("montserrat_black.ttf", FontWeight.Black))

@Composable
private fun MainScreen(
    controller: DictationController,
    onShortcutCaptured: (String) -> Unit,
    onShortcutCapturing: (Boolean) -> Unit,
    onRestart: () -> Unit,
) {
    var showRemoveModels by remember { mutableStateOf(false) }
    var showKeyDialog by remember { mutableStateOf(false) }
    var showRemoveKey by remember { mutableStateOf(false) }
    var showClearHistory by remember { mutableStateOf(false) }

    // Compose desktop doesn't drop text-field focus when you click elsewhere,
    // so the whole page clears focus on any click no child claims first.
    val focusManager = LocalFocusManager.current
    val scrollState = rememberScrollState()
    Surface(color = MaterialTheme.colorScheme.background) {
        Box(Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                ) { focusManager.clearFocus() }
                .verticalScroll(scrollState)
                .padding(horizontal = 24.dp, vertical = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            // Cards stop growing at a phone-ish width and stay centered when
            // the window is stretched wide.
            Column(Modifier.widthIn(max = 520.dp).fillMaxWidth()) {
            Header()

            Spacer(Modifier.height(32.dp))
            SectionHeader("Transcription")
            Spacer(Modifier.height(12.dp))
            TranscriptionCard(
                controller = controller,
                onAddKey = { showKeyDialog = true },
                onRequestRemoveKey = { showRemoveKey = true },
                onRequestRemoveModels = { showRemoveModels = true },
            )

            Spacer(Modifier.height(24.dp))
            SectionHeader("Vocabulary")
            Spacer(Modifier.height(12.dp))
            VocabularyCard(
                words = controller.customWords,
                onAdd = { controller.updateCustomWords(controller.customWords + it) },
                onRemove = { word ->
                    controller.updateCustomWords(controller.customWords.filterNot { it == word })
                },
            )

            Spacer(Modifier.height(24.dp))
            SectionHeader("Shortcut")
            Spacer(Modifier.height(12.dp))
            ShortcutCard(controller, onShortcutCaptured, onShortcutCapturing)


            Spacer(Modifier.height(24.dp))
            SectionHeader("Sounds")
            Spacer(Modifier.height(12.dp))
            SoundsCard(controller)

            Spacer(Modifier.height(24.dp))
            SectionHeader("Startup")
            Spacer(Modifier.height(12.dp))
            StartupCard(controller)

            Spacer(Modifier.height(24.dp))
            SectionHeader("History")
            Spacer(Modifier.height(12.dp))
            HistoryCard(controller, onRequestClear = { showClearHistory = true })

            Spacer(Modifier.height(24.dp))
            SectionHeader("About")
            Spacer(Modifier.height(12.dp))
            AboutCard(controller, onRestart)

            controller.message?.let { msg ->
                Spacer(Modifier.height(24.dp))
                Text(
                    msg,
                    style = MaterialTheme.typography.labelMedium,
                    color = if (controller.status == Status.ERROR) MaterialTheme.colorScheme.error
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.align(Alignment.CenterHorizontally),
                )
            }
            }
        }
        VerticalScrollbar(
            adapter = rememberScrollbarAdapter(scrollState),
            modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight()
                .padding(horizontal = 3.dp, vertical = 4.dp),
            style = LocalScrollbarStyle.current.copy(
                unhoverColor = MaterialTheme.colorScheme.outline.copy(alpha = 0.4f),
                hoverColor = MaterialTheme.colorScheme.outline,
            ),
        )
        }
    }

    if (showKeyDialog) {
        ApiKeyDialog(
            initial = controller.apiKey,
            onDismiss = { showKeyDialog = false },
            onSave = { controller.updateApiKey(it.trim()); showKeyDialog = false },
        )
    }
    if (showRemoveKey) {
        RemoveKeyDialog(
            onDismiss = { showRemoveKey = false },
            onConfirm = { controller.updateApiKey(""); showRemoveKey = false },
        )
    }
    if (showRemoveModels) {
        RemoveModelsDialog(
            onDismiss = { showRemoveModels = false },
            onConfirm = { controller.removeOfflineModels(); showRemoveModels = false },
        )
    }
    if (showClearHistory) {
        ClearHistoryDialog(
            count = controller.takes.size,
            onDismiss = { showClearHistory = false },
            onConfirm = { controller.clearHistory(); showClearHistory = false },
        )
    }
}

@Composable
private fun Header() {
    Column {
        Row(verticalAlignment = Alignment.CenterVertically) {
            BrandMark(Modifier.size(40.dp))
            Spacer(Modifier.width(6.dp))
            Text("Mutterboard", fontSize = 30.sp, fontFamily = BrandFont)
        }
        Spacer(Modifier.height(4.dp))
        Text(
            "Voice dictation",
            fontSize = 15.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 46.dp),
        )
    }
}

/**
 * The header mark, as on Android (ic_mutterboard_mark): the app icon's
 * rounded square with the squiggle on it, flipped with the theme — a dark
 * square on light, a light one on dark.
 */
@Composable
private fun BrandMark(modifier: Modifier) {
    val dark = androidx.compose.foundation.isSystemInDarkTheme()
    val cap = if (dark) Color(0xFFD4D4D4) else Color(0xFF1A1A1A)
    val ink = if (dark) Color(0xFF1A1A1A) else Color.White
    androidx.compose.foundation.Canvas(modifier) {
        val u = size.minDimension / 108f
        drawRoundRect(
            color = cap,
            topLeft = androidx.compose.ui.geometry.Offset(2 * u, 2 * u),
            size = androidx.compose.ui.geometry.Size(104 * u, 104 * u),
            cornerRadius = androidx.compose.ui.geometry.CornerRadius(24 * u),
        )
        val path = androidx.compose.ui.graphics.Path()
        Squiggle.points(19f * u, 89f * u, 54f * u).forEachIndexed { i, (x, y) ->
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        drawPath(
            path,
            color = ink,
            style = androidx.compose.ui.graphics.drawscope.Stroke(
                width = Squiggle.stroke(70f * u),
                cap = androidx.compose.ui.graphics.StrokeCap.Round,
                join = androidx.compose.ui.graphics.StrokeJoin.Round,
            ),
        )
    }
}

@Composable
private fun SectionHeader(text: String) {
    Text(
        text.uppercase(),
        fontSize = 12.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = 1.sp,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/** White card with a hairline border — the Android app's section card. */
@Composable
private fun BrandCard(content: @Composable ColumnScope.() -> Unit) {
    val shape = RoundedCornerShape(12.dp)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(MaterialTheme.colorScheme.surfaceContainer)
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, shape),
        content = content,
    )
}

/**
 * Engine picker, mirroring the Android app: two radio options in one card,
 * each revealing its own setup inline when selected. Cloud is Groq Whisper +
 * Qwen through the user's key and always cleans up — there's nothing to save
 * by skipping it. Offline is Parakeet on this machine, with cleanup as an
 * opt-in sub-option because the local Qwen pass is the expensive part.
 */
@Composable
private fun TranscriptionCard(
    controller: DictationController,
    onAddKey: () -> Unit,
    onRequestRemoveKey: () -> Unit,
    onRequestRemoveModels: () -> Unit,
) {
    BrandCard {
        Column(Modifier.fillMaxWidth().padding(16.dp)) {
            EngineOption(
                title = "Cloud",
                subtitle = "(Recommended) Fastest, and always cleaned up. Uses your Groq API key.",
                selected = controller.engine == Engine.CLOUD,
                onSelect = { controller.updateEngine(Engine.CLOUD) },
            ) {
                if (controller.apiKey.isBlank()) {
                    FieldButton(text = "Add API key", enabled = true, onClick = onAddKey)
                } else {
                    SavedKeyRow(onRequestEdit = onAddKey, onRequestRemove = onRequestRemoveKey)
                }
            }
            HorizontalDivider(
                modifier = Modifier.padding(start = 48.dp, top = 2.dp, bottom = 2.dp),
                color = MaterialTheme.colorScheme.outlineVariant,
            )
            EngineOption(
                title = "Offline",
                subtitle = "Runs fully on this computer. No internet or key.",
                selected = controller.engine == Engine.LOCAL,
                onSelect = { controller.updateEngine(Engine.LOCAL) },
            ) {
                val progress = controller.downloadProgress
                when {
                    progress != null -> {
                        LinearProgressIndicator(
                            progress = { progress },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Spacer(Modifier.height(6.dp))
                        Text(
                            controller.downloadMessage ?: "Downloading…",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    controller.offlineReady -> {
                        ModelsPill(onRequestRemove = onRequestRemoveModels)
                        Spacer(Modifier.height(12.dp))
                        CleanupRow(controller)
                    }
                    else -> {
                        FieldButton(
                            text = "Download models (5.5 GB)",
                            enabled = true,
                            onClick = { controller.downloadOfflineModels() },
                        )
                        controller.downloadMessage?.let {
                            Spacer(Modifier.height(6.dp))
                            Text(
                                it,
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * One selectable engine: a radio row, with the option's setup content shown
 * inline (indented under the label) only while selected.
 */
@Composable
private fun EngineOption(
    title: String,
    subtitle: String,
    selected: Boolean,
    onSelect: () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
            ) { onSelect() },
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(vertical = 6.dp),
        ) {
            BrandRadio(selected = selected, onClick = onSelect)
            Column {
                Text(title, fontWeight = FontWeight.Medium)
                Text(
                    subtitle,
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (selected) {
            Column(Modifier.padding(start = 48.dp, top = 6.dp, bottom = 8.dp), content = content)
        }
    }
}

/** Offline-only cleanup switch; off pastes Parakeet's raw transcript and keeps the LLM unloaded. */
@Composable
private fun CleanupRow(controller: DictationController) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.weight(1f)) {
            Text("Clean up text", fontWeight = FontWeight.Medium, fontSize = 14.sp)
            Text(
                "Tidies punctuation and filler words. Slower, and needs a strong GPU — " +
                    "turn off on a Steam Deck or laptop.",
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.width(12.dp))
        BrandSwitch(
            checked = controller.cleanupEnabled,
            onCheckedChange = { controller.updateCleanupEnabled(it) },
        )
    }
}

/**
 * Inline saved-key chip, ported from the Android app: an accent pill confirming
 * the key is saved, with edit and delete icons. The raw key is never shown.
 */
@Composable
private fun SavedKeyRow(onRequestEdit: () -> Unit, onRequestRemove: () -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .clip(RoundedCornerShape(12.dp))
            .background(accentContainerColor)
            .padding(start = 12.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
    ) {
        Icon(
            imageVector = Icons.Rounded.Check,
            contentDescription = null,
            tint = onAccentContainerColor,
            modifier = Modifier.size(16.dp),
        )
        Spacer(Modifier.width(6.dp))
        Text("API key saved", fontSize = 12.sp, color = onAccentContainerColor)
        Spacer(Modifier.width(8.dp))
        IconButton(onClick = onRequestEdit, modifier = Modifier.size(32.dp)) {
            Icon(
                imageVector = Icons.Rounded.Edit,
                contentDescription = "Edit key",
                tint = onAccentContainerColor,
                modifier = Modifier.size(20.dp),
            )
        }
        IconButton(onClick = onRequestRemove, modifier = Modifier.size(32.dp)) {
            Icon(
                imageVector = Icons.Rounded.DeleteOutline,
                contentDescription = "Remove key",
                tint = onAccentContainerColor,
                modifier = Modifier.size(20.dp),
            )
        }
    }
}

@Composable
private fun ApiKeyDialog(initial: String, onDismiss: () -> Unit, onSave: (String) -> Unit) {
    var draft by remember { mutableStateOf(initial) }
    var showKey by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Groq API key") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f)) {
                        DesktopField(
                            value = draft,
                            onValueChange = { draft = it },
                            placeholder = "gsk_…",
                            singleLine = true,
                            password = !showKey,
                        )
                    }
                    Spacer(Modifier.width(4.dp))
                    TextButton(onClick = { showKey = !showKey }) {
                        Text(if (showKey) "Hide" else "Show")
                    }
                }
                TextButton(
                    onClick = { openUrl("https://console.groq.com/keys") },
                    contentPadding = PaddingValues(0.dp),
                ) { Text("Need a key? Get one from Groq") }
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(draft) }, enabled = draft.isNotBlank()) { Text("Done") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

@Composable
private fun RemoveKeyDialog(onDismiss: () -> Unit, onConfirm: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Remove the API key?") },
        text = {
            Text(
                "This deletes your saved Groq key from this computer. Cloud dictation " +
                    "won't work until you add one again.",
            )
        },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text("Remove", color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

/** Accent confirmation pill for the downloaded models. */
@Composable
private fun ModelsPill(onRequestRemove: () -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .clip(RoundedCornerShape(12.dp))
            .background(accentContainerColor)
            .padding(start = 12.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
    ) {
        Icon(
            imageVector = Icons.Rounded.Check,
            contentDescription = null,
            tint = onAccentContainerColor,
            modifier = Modifier.size(16.dp),
        )
        Spacer(Modifier.width(6.dp))
        Text("Models downloaded", fontSize = 12.sp, color = onAccentContainerColor)
        Spacer(Modifier.width(8.dp))
        IconButton(onClick = onRequestRemove, modifier = Modifier.size(32.dp)) {
            Icon(
                imageVector = Icons.Rounded.DeleteOutline,
                contentDescription = "Remove models",
                tint = onAccentContainerColor,
                modifier = Modifier.size(20.dp),
            )
        }
    }
}

@Composable
private fun ClearHistoryDialog(count: Int, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Clear your history?") },
        text = {
            Text(
                "This permanently deletes $count " +
                    (if (count == 1) "recording" else "recordings") +
                    " and their transcripts from this computer. It can't be undone.",
            )
        },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text("Clear", color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

@Composable
private fun RemoveModelsDialog(onDismiss: () -> Unit, onConfirm: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Remove the speech models?") },
        text = {
            Text(
                "This frees about 5.5 GB. Offline dictation won't work until you " +
                    "download them again, which you can do anytime.",
            )
        },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text("Remove", color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

/**
 * Custom vocabulary, edited inline (the Handy pattern): an add field with an
 * Add button, and the saved words as removable tag badges below. Words are
 * persisted immediately on add/remove.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun VocabularyCard(
    words: List<String>,
    onAdd: (String) -> Unit,
    onRemove: (String) -> Unit,
) {
    var draft by remember { mutableStateOf("") }
    fun addDraft() {
        val cleaned = draft.trim()
        if (cleaned.isEmpty()) return
        // Case-insensitive de-dupe; newest shows first (list stored oldest-first).
        if (words.none { it.equals(cleaned, ignoreCase = true) }) onAdd(cleaned)
        draft = ""
    }
    BrandCard {
        Column(Modifier.fillMaxWidth().padding(16.dp)) {
            Text(
                "Add words that Mutterboard should remember.",
                fontSize = 13.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(14.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier.weight(1f).onPreviewKeyEvent { e ->
                        if (e.type == KeyEventType.KeyDown && e.key == Key.Enter) {
                            addDraft(); true
                        } else false
                    },
                ) {
                    DesktopField(
                        value = draft,
                        onValueChange = { draft = it },
                        placeholder = "Add a word",
                        singleLine = true,
                    )
                }
                Spacer(Modifier.width(8.dp))
                FieldButton(
                    text = "Add",
                    enabled = draft.isNotBlank(),
                    onClick = { addDraft() },
                )
            }
            if (words.isNotEmpty()) {
                Spacer(Modifier.height(14.dp))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    words.asReversed().forEach { word ->
                        WordBadge(word = word, onRemove = { onRemove(word) })
                    }
                }
            }
        }
    }
}

/** A single custom word as an accent badge with a × to remove it. */
@Composable
private fun WordBadge(word: String, onRemove: () -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .clip(RoundedCornerShape(12.dp))
            .background(accentContainerColor)
            .padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
    ) {
        Text(word, fontSize = 13.sp, color = onAccentContainerColor)
        Spacer(Modifier.width(4.dp))
        IconButton(onClick = onRemove, modifier = Modifier.size(28.dp)) {
            Icon(
                imageVector = Icons.Rounded.Close,
                contentDescription = "Remove $word",
                tint = onAccentContainerColor,
                modifier = Modifier.size(16.dp),
            )
        }
    }
}

@Composable
private fun ShortcutCard(
    controller: DictationController,
    onCapture: (String) -> Unit,
    onCapturingChange: (Boolean) -> Unit,
) {
    BrandCard {
        Column(Modifier.fillMaxWidth().padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "Keyboard shortcut",
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(12.dp))
                ShortcutButton(
                    value = controller.shortcut,
                    onCapture = onCapture,
                    onCapturingChange = onCapturingChange,
                )
            }
            // The button already shows the combo; only surface the status when
            // something needs attention (approval prompt, bind errors).
            if (controller.hotkeyManual) {
                Spacer(Modifier.height(10.dp))
                ManualShortcutHelp()
            } else if (!controller.hotkeyStatus.startsWith("Shortcut active")) {
                Spacer(Modifier.height(10.dp))
                Text(
                    controller.hotkeyStatus,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
                )
            }
        }
    }
}

/**
 * For desktops that won't let an app register a shortcut: one command to copy
 * and where to paste it. Kept to two short lines and a button.
 */
@Composable
private fun ManualShortcutHelp() {
    val command = remember { Autostart.toggleCommand() }
    var copied by remember { mutableStateOf(false) }
    Text(
        "Your desktop doesn't let apps set shortcuts. Add one in your system's " +
            "keyboard settings (Custom Shortcuts) with this command:",
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Spacer(Modifier.height(8.dp))
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(accentContainerColor)
            .padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
    ) {
        Text(
            command,
            fontSize = 12.sp,
            fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
            color = onAccentContainerColor,
            modifier = Modifier.weight(1f),
        )
        TextButton(onClick = {
            Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(command), null)
            copied = true
        }) { Text(if (copied) "Copied" else "Copy") }
    }
}

/**
 * Start/stop cue toggle with an inline volume slider. The volume persists on
 * slider release, which also previews the cue at the new level.
 */
@Composable
private fun SoundsCard(controller: DictationController) {
    BrandCard {
        Column(Modifier.fillMaxWidth().padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Recording sounds", fontWeight = FontWeight.Medium)
                    Spacer(Modifier.height(2.dp))
                    Text(
                        "A pop when recording starts and stops.",
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(Modifier.width(12.dp))
                BrandSwitch(
                    checked = controller.soundEnabled,
                    onCheckedChange = { controller.updateSoundEnabled(it) },
                )
            }
            if (controller.soundEnabled) {
                Spacer(Modifier.height(10.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "Volume",
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.width(14.dp))
                    BrandSlider(
                        value = controller.soundVolume,
                        onValueChange = { controller.updateSoundVolume(it) },
                        onValueChangeFinished = { controller.commitSoundVolume() },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

/** Launch-at-login toggle; the app starts in the tray with the window hidden. */
@Composable
private fun StartupCard(controller: DictationController) {
    BrandCard {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth().padding(16.dp),
        ) {
            Column(Modifier.weight(1f)) {
                Text("Launch at login", fontWeight = FontWeight.Medium)
                Spacer(Modifier.height(2.dp))
                Text(
                    "Starts in the tray without opening this window.",
                    fontSize = 13.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.width(12.dp))
            BrandSwitch(
                checked = controller.launchAtStartup,
                onCheckedChange = { controller.updateLaunchAtStartup(it) },
            )
        }
    }
}

/**
 * Version + self-update at the bottom of the page. The whole flow is inline:
 * check, update (with progress), then restart — no dialogs.
 */
@Composable
private fun AboutCard(controller: DictationController, onRestart: () -> Unit) {
    val state = controller.updateState
    BrandCard {
        Column(Modifier.fillMaxWidth().padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Version ${controller.appVersion}", fontWeight = FontWeight.Medium)
                    val note = when (state) {
                        is UpdateState.Available ->
                            "Version ${state.release.version} is available."
                        is UpdateState.Installed ->
                            "Updated to ${state.version} — restart to finish."
                        is UpdateState.Failed -> state.message
                        UpdateState.UpToDate -> "You're up to date."
                        else -> null
                    }
                    if (note != null) {
                        Spacer(Modifier.height(2.dp))
                        Text(
                            note,
                            fontSize = 13.sp,
                            color = if (state is UpdateState.Failed) {
                                MaterialTheme.colorScheme.error
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                        )
                    }
                }
                Spacer(Modifier.width(12.dp))
                when (state) {
                    UpdateState.Idle, UpdateState.UpToDate ->
                        FieldButton(text = "Check for updates", enabled = true) {
                            controller.checkForUpdates()
                        }
                    is UpdateState.Failed ->
                        FieldButton(text = "Retry", enabled = true) {
                            controller.checkForUpdates()
                        }
                    UpdateState.Checking -> StatusNote("Checking…")
                    is UpdateState.Available ->
                        FieldButton(text = "Update", enabled = true) {
                            controller.installUpdate()
                        }
                    is UpdateState.Downloading -> {}
                    UpdateState.Installing -> StatusNote("Installing…")
                    is UpdateState.Installed ->
                        FieldButton(text = "Restart", enabled = true, onClick = onRestart)
                }
            }
            if (state is UpdateState.Downloading) {
                Spacer(Modifier.height(12.dp))
                LinearProgressIndicator(
                    progress = { state.progress },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

@Composable
private fun StatusNote(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/**
 * Every dictation that's still on disk, newest first — the recovery surface
 * for anything the pipeline couldn't deliver. Shows ten by default because
 * that's the span you'd actually scroll for; the rest is one click away.
 */
@Composable
private fun HistoryCard(controller: DictationController, onRequestClear: () -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    val takes = controller.takes
    val shown = if (expanded) takes else takes.take(HISTORY_PREVIEW)

    BrandCard {
        Column(Modifier.fillMaxWidth()) {
            if (takes.isEmpty()) {
                Text(
                    "Your dictations will be kept here, with the audio, so you can " +
                        "copy or re-transcribe them.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(16.dp),
                )
            }
            shown.forEachIndexed { i, take ->
                if (i > 0) {
                    HorizontalDivider(
                        modifier = Modifier.padding(horizontal = 16.dp),
                        color = MaterialTheme.colorScheme.outlineVariant,
                    )
                }
                TakeRow(
                    take = take,
                    busy = take.id in controller.retrying,
                    onCopy = { controller.copyTake(take) },
                    onRetry = { controller.retranscribe(take.id) },
                    onDelete = { controller.deleteTake(take.id) },
                )
            }
            if (takes.size > HISTORY_PREVIEW) {
                HorizontalDivider(
                    modifier = Modifier.padding(horizontal = 16.dp),
                    color = MaterialTheme.colorScheme.outlineVariant,
                )
                TextButton(
                    onClick = { expanded = !expanded },
                    modifier = Modifier.padding(start = 8.dp),
                ) {
                    Text(if (expanded) "Show fewer" else "Show all ${takes.size}")
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            HistoryFooter(controller, onRequestClear)
        }
    }
}

/** One dictation: when, how long, what it said, and what you can do with it. */
@Composable
private fun TakeRow(
    take: Take,
    busy: Boolean,
    onCopy: () -> Unit,
    onRetry: () -> Unit,
    onDelete: () -> Unit,
) {
    val failed = take.status == TakeStatus.FAILED
    val text = take.text.ifBlank { take.raw }
    Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 12.dp, bottom = 8.dp)) {
        Text(
            "${take.timestamp()} · ${take.duration}",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(4.dp))
        when {
            busy || take.status == TakeStatus.PENDING ->
                Text(
                    "Transcribing…",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            // A failed take still shows whatever text did survive, because a
            // refiner failure with a good raw transcript is worth copying.
            text.isNotBlank() ->
                SelectionContainer {
                    Text(
                        text,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = if (failed) 2 else 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            else ->
                Text(
                    take.error.ifBlank { "No text — the audio is still here." },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                )
        }
        if (failed && text.isNotBlank() && take.error.isNotBlank()) {
            Spacer(Modifier.height(2.dp))
            Text(
                take.error,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (text.isNotBlank()) {
                RowAction(Icons.Rounded.ContentCopy, "Copy text", onCopy)
            }
            if (!busy) {
                RowAction(Icons.Rounded.Refresh, "Re-transcribe", onRetry)
            }
            RowAction(Icons.Rounded.DeleteOutline, "Delete", onDelete)
        }
    }
}

@Composable
private fun RowAction(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    onClick: () -> Unit,
) {
    IconButton(onClick = onClick, modifier = Modifier.size(34.dp)) {
        Icon(
            imageVector = icon,
            contentDescription = label,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(18.dp),
        )
    }
}

/**
 * What's on disk and how long it stays. The retention pills are here rather
 * than buried in a settings screen because the folder is the thing users tidy
 * up by hand, and this is where they'll be looking at its size.
 */
@Composable
private fun HistoryFooter(controller: DictationController, onRequestClear: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Keep recordings for", fontWeight = FontWeight.Medium, fontSize = 14.sp)
                Spacer(Modifier.height(2.dp))
                Text(
                    "${controller.takes.size} saved · ${formatSize(controller.historyBytes)} on disk",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            RetentionPills.forEach { (label, days) ->
                RetentionPill(
                    label = label,
                    selected = controller.historyMaxDays == days,
                    onClick = { controller.updateHistoryMaxDays(days) },
                )
            }
        }
        Spacer(Modifier.height(10.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { controller.openRecordingsFolder() }) { Text("Open folder") }
            if (controller.takes.isNotEmpty()) {
                TextButton(onClick = onRequestClear) {
                    Text("Clear", color = MaterialTheme.colorScheme.error)
                }
            }
        }
    }
}

private val RetentionPills = listOf(
    "7 days" to 7,
    "30 days" to 30,
    "90 days" to 90,
    "Forever" to 0,
)

/** Accent selection chip, matching the vocabulary badges. */
@Composable
private fun RetentionPill(label: String, selected: Boolean, onClick: () -> Unit) {
    val shape = RoundedCornerShape(12.dp)
    Box(
        modifier = Modifier
            .clip(shape)
            .background(if (selected) accentContainerColor else Color.Transparent)
            .border(1.dp, if (selected) accentBorderColor else MaterialTheme.colorScheme.outlineVariant, shape)
            .clickable { onClick() }
            .padding(horizontal = 12.dp, vertical = 6.dp),
    ) {
        Text(
            label,
            fontSize = 12.sp,
            fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
            color = if (selected) onAccentContainerColor else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

private const val HISTORY_PREVIEW = 10

private fun formatSize(bytes: Long): String = when {
    bytes >= 1_073_741_824 -> "%.1f GB".format(bytes / 1_073_741_824.0)
    bytes >= 1_048_576 -> "${bytes / 1_048_576} MB"
    bytes > 0 -> "${(bytes / 1024).coerceAtLeast(1)} KB"
    else -> "nothing"
}

/**
 * Action button shaped exactly like DesktopField — same corner radius, border
 * inset, vertical padding, and text metrics — so field+button rows line up
 * pixel-for-pixel. (Material's Button can't do this: it enforces a 48dp
 * minimum touch target that outgrows the field.) The solid primary fill is
 * what marks it as the action.
 */
@Composable
private fun FieldButton(text: String, enabled: Boolean, onClick: () -> Unit) {
    val shape = RoundedCornerShape(9.dp)
    val fill = MaterialTheme.colorScheme.primary.copy(alpha = if (enabled) 1f else 0.35f)
    Box(
        modifier = Modifier
            .clip(shape)
            .background(fill)
            // Transparent border keeps the content box the same height as the
            // bordered field.
            .border(2.dp, Color.Transparent, shape)
            .clickable(enabled = enabled) { onClick() }
            .padding(horizontal = 18.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text,
            style = MaterialTheme.typography.bodyLarge,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onPrimary,
        )
    }
}

/**
 * Compact, modern input: soft filled background, rounded corners, and a border
 * that animates to the accent color on focus (built on BasicTextField, so it
 * doesn't carry the stock Material floating-label look).
 */
@Composable
private fun DesktopField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    singleLine: Boolean,
    password: Boolean = false,
    maxLines: Int = 1,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val shape = RoundedCornerShape(9.dp)
    val outerShape = RoundedCornerShape(12.dp)
    val glowColor by animateColorAsState(
        if (focused) accentBorderColor.copy(alpha = 0.6f) else Color.Transparent,
    )
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(outerShape)
            .background(glowColor)
            .padding(3.dp)
            .clip(shape)
            .background(inputBackgroundColor)
            .border(2.dp, MaterialTheme.colorScheme.outline, shape)
            .padding(horizontal = 14.dp, vertical = 8.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            modifier = Modifier.fillMaxWidth(),
            singleLine = singleLine,
            maxLines = maxLines,
            interactionSource = interaction,
            textStyle = MaterialTheme.typography.bodyLarge.copy(
                color = onAccentContainerColor,
            ),
            cursorBrush = SolidColor(onAccentContainerColor),
            visualTransformation =
                if (password) PasswordVisualTransformation() else VisualTransformation.None,
            decorationBox = { inner ->
                if (value.isEmpty()) {
                    Text(
                        placeholder,
                        style = MaterialTheme.typography.bodyLarge,
                        color = onAccentContainerColor.copy(alpha = 0.5f),
                    )
                }
                inner()
            },
        )
    }
}

/**
 * Shortcut-capture button, the Handy pattern: click it, hold the keys you
 * want, and the combo commits the moment every key is released (shown live
 * while held). Esc or clicking away cancels.
 *
 * Capturing is simply "the box has focus" — one focus target, requested
 * directly from a tap gesture. (A `clickable` here would add its own internal
 * focus node; focus then hops between the two nodes on click, which read as
 * the capture state flashing on and instantly off.)
 */
@Composable
private fun ShortcutButton(
    value: String,
    onCapture: (String) -> Unit,
    onCapturingChange: (Boolean) -> Unit = {},
) {
    val focusRequester = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    var capturing by remember { mutableStateOf(false) }
    val held = remember { mutableSetOf<Key>() }
    var combo by remember { mutableStateOf(listOf<String>()) }
    val shape = RoundedCornerShape(9.dp)
    val outerShape = RoundedCornerShape(12.dp)

    Box(
        modifier = Modifier
            .clip(outerShape)
            .background(if (capturing) accentBorderColor.copy(alpha = 0.6f) else Color.Transparent)
            .padding(3.dp),
    ) {
        Box(
            modifier = Modifier
                .clip(shape)
                .background(inputBackgroundColor)
                .border(2.dp, MaterialTheme.colorScheme.outline, shape)
                .focusRequester(focusRequester)
                .onFocusChanged { state ->
                    if (capturing != state.isFocused) onCapturingChange(state.isFocused)
                    capturing = state.isFocused
                    if (!state.isFocused) {
                        held.clear()
                        combo = emptyList()
                    }
                }
                .onPreviewKeyEvent { e ->
                    if (!capturing) return@onPreviewKeyEvent false
                    when {
                        e.type == KeyEventType.KeyDown && e.key == Key.Escape -> {
                            focusManager.clearFocus()
                            true
                        }
                        e.type == KeyEventType.KeyDown -> {
                            held.add(e.key)
                            combo = comboOf(held)
                            true
                        }
                        e.type == KeyEventType.KeyUp -> {
                            held.remove(e.key)
                            if (held.isEmpty()) {
                                // Modifiers alone ("Ctrl+Shift") aren't a shortcut:
                                // keep waiting for a combo with a real key in it.
                                val hasKey = combo.any { it !in MODIFIER_NAMES }
                                if (hasKey) {
                                    onCapture(combo.joinToString("+"))
                                    focusManager.clearFocus()
                                } else {
                                    combo = emptyList()
                                }
                            }
                            true
                        }
                        else -> false
                    }
                }
                .focusable()
                .pointerInput(Unit) { detectTapGestures { focusRequester.requestFocus() } }
                .padding(horizontal = 16.dp, vertical = 10.dp),
        ) {
            Text(
                when {
                    capturing && combo.isEmpty() -> "Enter shortcut"
                    capturing -> combo.joinToString("+")
                    else -> value
                },
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                color = onAccentContainerColor,
            )
        }
    }
}

private val MODIFIER_NAMES = setOf("Ctrl", "Alt", "Shift", "Super")

/** The held keys as displayable combo parts: modifiers in a fixed order first. */
private fun comboOf(held: Collection<Key>): List<String> {
    val parts = mutableListOf<String>()
    for (name in listOf("Ctrl", "Alt", "Shift", "Super")) {
        if (held.any { modifierName(it) == name }) parts.add(name)
    }
    held.filter { modifierName(it) == null }.forEach {
        parts.add(java.awt.event.KeyEvent.getKeyText(it.nativeKeyCode))
    }
    return parts
}

private fun modifierName(k: Key): String? = when (k) {
    Key.CtrlLeft, Key.CtrlRight -> "Ctrl"
    Key.AltLeft, Key.AltRight -> "Alt"
    Key.ShiftLeft, Key.ShiftRight -> "Shift"
    Key.MetaLeft, Key.MetaRight -> "Super"
    else -> null
}

/** Opens a URL in the default browser (xdg-open: this is a Linux desktop app). */
private fun openUrl(url: String) {
    runCatching { ProcessBuilder("xdg-open", url).start() }
}
