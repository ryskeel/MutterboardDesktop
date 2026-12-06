# Mutterboard Desktop

Voice dictation for Linux (KDE/Wayland). Press a global shortcut, talk, press
again — cleaned-up text is pasted where you were typing. Kotlin + Compose
Multiplatform, one package: `src/main/kotlin/com/mutterboard/`. Ships as a
Flatpak; the user runs the Flatpak, not a local build, so app data lives under
`~/.var/app/io.github.ryskeel.Mutterboard/`.

## Current state: 1.3.0, in testing (shipped 2026-08-11)

**Do not treat the durability work as finished.** 1.3.0 rewrote the recording
pipeline around one requirement: *a recording must never be lost*. The user is
now running it as their daily driver specifically to prove that out. What
they're validating:

- It works **100% of the time** — the old bug hit roughly 1 in 20 dictations.
- It survives being **left running for very long periods**.
- It **never bugs out and leaves them with nothing** — no silent failures, no
  vanished recordings.

If a session opens with a report of a lost or stuck dictation, that is a
regression against the whole point of this release. Treat it as the priority,
and start from the history on disk (below) — a lost take should now always
leave evidence.

### What changed, and why it matters when debugging

Recordings are the source of truth. `pw-record` writes straight into
`data/mutterboard/recordings/audio/`, and `RecordingStore` indexes the take as
`PENDING` in `history.json` **before** transcription starts. No failure path
deletes a WAV. On startup `reconcile()` turns stranded `PENDING` entries into
retryable `FAILED` ones and adopts orphan WAVs that never got indexed.

The three long-recording bugs that were losing takes (all in `AudioRecorder`
unless noted):

1. pw-record got 2s to finalize the WAV header before SIGKILL; a big file that
   missed it claimed ~0 samples and transcribed as nothing. Now 15s, plus
   `repairHeader()` rewrites the length from the file's real size regardless.
2. The silence check averaged RMS over the whole file, so a long take that's
   mostly pauses scored below a short one and was deleted. Now it's the
   loudest 200ms window, streamed. A take that still reads silent is *kept*.
3. Audio past Groq's ~13-minute upload cap failed outright — `WavSplitter` now
   splits at low-energy boundaries and `GroqWhisperClient` uploads in sequence.

Silent hangs: every pipeline callback goes through `guard()` in
`DictationController` so an exception can't strand the state machine on a
worker thread; both OkHttp clients have `callTimeout`; a 10-minute watchdog
resolves anything still `PENDING`. `liveTakeId` decides which take owns the UI,
so a background re-transcribe or a late watchdog can't repaint over a newer
dictation.

Failures raise a desktop notification (`Notifier`, D-Bus
`org.freedesktop.Notifications`) — the app is driven from the tray, so error
messages in the settings window were going unseen. That was the real reason
failures felt like "nothing happened".

### Debugging a reported loss

```bash
# the index and the audio — a lost take should still be here
cat ~/.var/app/io.github.ryskeel.Mutterboard/data/mutterboard/recordings/history.json
ls -la ~/.var/app/io.github.ryskeel.Mutterboard/data/mutterboard/recordings/audio/
```

An entry with `status: FAILED` carries an `error` string and is re-transcribable
from the History card. An orphan WAV with no entry means the app died mid-take.
Neither should ever be *absent* — if the audio is genuinely gone, that's the
serious case.

Run the app in a terminal (`flatpak run io.github.ryskeel.Mutterboard`) to see
`[audio]`, `[split]`, `[dictation]`, `[timing]`, and `[paste]` logging.

## Engines (1.6.0)

Cloud is back (removed in 1.4.0, restored 2026-12-06): `GroqWhisperClient` +
`Refiner(cloudKey)` hitting Groq with the Android app's model
(`qwen/qwen3.8-27b`). Cloud always cleans up; the **Clean up text** switch
belongs to Offline only. Switching to Cloud unloads Parakeet and llama-server.

**Output must match the Android app** (`~/Coding Projects/Mutterboard`):
the `SYSTEM_PROMPT` in `Refiner.kt` is a verbatim copy of `GroqRefiner.kt`'s,
`dropFinalPeriod` mirrors `DictationSession`'s, and `TextCorrector.kt` is a
straight copy. When the phone's prompt or post-processing changes, copy it here.

## Working on this project

- **Verify by running it.** Build with `./gradlew installDesktop` (installs to
  `~/.local/opt` + a menu entry) during iteration, and remove that dev copy at
  ship time. Note the dev copy uses `~/.config/mutterboard` and
  `~/.local/share/mutterboard` — *different data from the Flatpak*, and both
  bind the same global shortcut, so only one can usefully run at a time.
- **Design language mirrors the Mutterboard Android app**
  (`~/Coding Projects/Mutterboard`, the source of truth): greyscale palette,
  the squiggle mark, grey accent pills, white cards with hairline borders,
  inline disclosure over modals, minimal text. Handy is the interaction
  reference.
- **Shortcut backends** (`GlobalHotkey.kt`): X11 sessions (Cinnamon, MATE,
  Xfce, GNOME on Xorg) use `X11Hotkey` — XGrabKey via JNA, no dialog, rebinds
  instantly. Wayland uses the GlobalShortcuts portal (KDE; GNOME 48+); KDE
  rebinds through kglobalaccel, other Wayland desktops re-ask the portal.
  Wayland with no portal shows a copyable `--toggle` command in Settings.
  Muffin's own keybindings don't make XGrabKey fail (XI2 vs core grabs), so a
  desktop shortcut on the same key double-fires; `toggle()` debounces 500ms.
- **Paste:** Robot (XTest) on X11 and KDE Wayland; non-KDE Wayland (GNOME)
  goes through the RemoteDesktop portal (`PortalPaste`, asks once, restore
  token in settings) and falls back to Robot.
- **Audio:** PipeWire tools when `$XDG_RUNTIME_DIR/pipewire-0` exists, else
  parecord/paplay (`AudioBackend` in `AudioRecorder.kt`).
- **Dev runs write autostart too**, as `mutterboard-dev.desktop`, so a test
  build can't clobber the Flatpak's `mutterboard.desktop`.
- **Building:** `./gradlew` and `build-flatpak.sh` need `JAVA_HOME` set on a
  machine with no system Java — point it at `~/.jdks/jdk-21*`. On the Mint
  machine `gradle.properties`' `org.gradle.java.home` (a Bazzite brew path)
  doesn't exist; pass `-Dorg.gradle.java.home=$JAVA_HOME` too.
- **Audio capture must stay on an external recorder** (`pw-record`, or
  `parecord` on PulseAudio hosts). `javax.sound` opens a line in
  this Compose/AWT process but returns digital silence; a bare JVM program
  records fine. Don't "simplify" it back.
- **Never restart the user's system audio to debug**, and don't pin the app to
  a specific input device.

### Shipping

1. Bump `version` and `packageVersion` in `build.gradle.kts`, add a `<release>`
   to `flatpak/*.metainfo.xml`.
2. Commit and push `main`.
3. `./scripts/build-flatpak.sh` → `build/Mutterboard-<version>-x86_64.flatpak`
4. `gh release create v<version> ./build/Mutterboard-<version>-x86_64.flatpak`
5. Install over the user's copy and relaunch; remove the `installDesktop` dev
   copy.
