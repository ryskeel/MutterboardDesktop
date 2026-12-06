package com.mutterboard

import java.io.File
import java.util.Properties

/**
 * Persists preferences to a plain properties file under the user's XDG config
 * dir (~/.config/mutterboard/settings.properties). The desktop analogue of the
 * Android app's SharedPreferences.
 *
 * The Groq API key lives here in plain text, like the Android app's prefs; the
 * file is in the user's own config dir (the Flatpak's private one when
 * sandboxed).
 */
class Settings {
    private val configDir: File = run {
        val xdg = System.getenv("XDG_CONFIG_HOME")
        val base = if (!xdg.isNullOrBlank()) File(xdg) else File(System.getProperty("user.home"), ".config")
        File(base, "mutterboard")
    }
    private val file = File(configDir, "settings.properties")
    private val props = Properties().apply {
        if (file.exists()) file.inputStream().use { load(it) }
    }

    /** Where recorded WAVs are staged for the local recognizer. */
    val cacheDir: File = File(configDir, "cache")

    var vocabulary: String
        get() = props.getProperty("vocabulary", "")
        set(value) { props.setProperty("vocabulary", value); save() }

    /**
     * The dictation shortcut, stored as a human-readable combo like "Ctrl+Alt+D".
     * The setting persists now; global capture of it is wired up with the
     * OS-level hotkey work (it does not yet trigger dictation while other apps
     * are focused).
     */
    var shortcut: String
        get() = props.getProperty("shortcut", "Ctrl+Space")
        set(value) { props.setProperty("shortcut", value); save() }

    /** Play the start/stop pop cues when recording toggles. */
    var soundEnabled: Boolean
        get() = props.getProperty("soundEnabled", "true").toBoolean()
        set(value) { props.setProperty("soundEnabled", value.toString()); save() }

    /** Cue volume, linear 0..1. */
    var soundVolume: Float
        get() = props.getProperty("soundVolume", "0.7").toFloatOrNull()?.coerceIn(0f, 1f) ?: 0.7f
        set(value) { props.setProperty("soundVolume", value.coerceIn(0f, 1f).toString()); save() }

    /**
     * "cloud" (Groq Whisper + Qwen, needs [apiKey]) or "local" (Parakeet +
     * optional Qwen on this machine). Null until the user has chosen; the
     * controller then picks local if the models are already on disk, since
     * that is what every install before the cloud engine came back was using.
     */
    var engine: String?
        get() = props.getProperty("engine")
        set(value) { if (value == null) props.remove("engine") else props.setProperty("engine", value); save() }

    var apiKey: String
        get() = props.getProperty("apiKey", "")
        set(value) { props.setProperty("apiKey", value); save() }

    /**
     * Local engine only: run the Qwen cleanup pass after Parakeet. Off pastes the raw transcript
     * and never starts llama-server, which keeps the GPU/RAM free on weaker
     * machines (a Steam Deck sharing memory with a game).
     */
    var cleanupEnabled: Boolean
        get() = props.getProperty("cleanupEnabled", "true").toBoolean()
        set(value) { props.setProperty("cleanupEnabled", value.toString()); save() }

    /** RemoteDesktop portal restore token, so the paste permission is asked once. */
    var remoteDesktopToken: String
        get() = props.getProperty("remoteDesktopToken", "")
        set(value) { props.setProperty("remoteDesktopToken", value); save() }

    /** Start Mutterboard (hidden, tray only) at login. */
    var launchAtStartup: Boolean
        get() = props.getProperty("launchAtStartup", "true").toBoolean()
        set(value) { props.setProperty("launchAtStartup", value.toString()); save() }

    /**
     * How many dictations to keep, audio and all. 0 means no limit; pruning
     * then rests on [historyMaxDays] alone.
     */
    var historyMaxTakes: Int
        get() = props.getProperty("historyMaxTakes", "200").toIntOrNull() ?: 200
        set(value) { props.setProperty("historyMaxTakes", value.toString()); save() }

    /** Days of history to keep. 0 means forever. */
    var historyMaxDays: Int
        get() = props.getProperty("historyMaxDays", "30").toIntOrNull() ?: 30
        set(value) { props.setProperty("historyMaxDays", value.toString()); save() }

    private fun save() {
        configDir.mkdirs()
        file.outputStream().use { props.store(it, "Mutterboard desktop settings") }
    }
}
