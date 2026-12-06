package com.mutterboard

import com.sun.jna.Callback
import com.sun.jna.Function
import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.NativeLong
import com.sun.jna.Pointer

/**
 * A system-wide shortcut on an X11 session, the way Handy and every other X11
 * app gets one: XGrabKey on the root window, on a private display connection
 * polled from its own thread.
 *
 * Used where there is no GlobalShortcuts portal to ask — Cinnamon, MATE, Xfce,
 * GNOME on Xorg. Not under XWayland: there a root-window grab only sees keys
 * while an X11 window has focus, so Wayland sessions stay on the portal.
 */
class X11Hotkey(private val onActivated: () -> Unit) {

    @Suppress("FunctionName")
    private interface Xlib : Library {
        fun XOpenDisplay(name: String?): Pointer?
        fun XDefaultRootWindow(display: Pointer): NativeLong
        fun XStringToKeysym(name: String): NativeLong
        fun XKeysymToKeycode(display: Pointer, keysym: NativeLong): Byte
        fun XGrabKey(
            display: Pointer, keycode: Int, modifiers: Int, grabWindow: NativeLong,
            ownerEvents: Int, pointerMode: Int, keyboardMode: Int,
        ): Int
        fun XUngrabKey(display: Pointer, keycode: Int, modifiers: Int, grabWindow: NativeLong): Int
        fun XPending(display: Pointer): Int
        fun XNextEvent(display: Pointer, event: Pointer): Int
        fun XSync(display: Pointer, discard: Int): Int
        fun XCloseDisplay(display: Pointer): Int
        fun XSetErrorHandler(handler: ErrorHandler?): Pointer?
    }

    private fun interface ErrorHandler : Callback {
        fun invoke(display: Pointer, event: Pointer): Int
    }

    @Volatile private var worker: Thread? = null

    /** Grab [combo] (e.g. "Ctrl+Space"), replacing any earlier grab. */
    fun register(combo: String, onStatus: (String) -> Unit) {
        stop()
        val parsed = parse(combo) ?: run {
            onStatus("Can't use \"$combo\" as a shortcut — try another combo")
            return
        }
        val t = Thread({ run(parsed, combo, onStatus) }, "x11-hotkey").apply { isDaemon = true }
        worker = t
        t.start()
    }

    fun stop() {
        val t = worker ?: return
        worker = null
        t.interrupt()
        t.join(1000)
    }

    private fun run(parsed: Parsed, combo: String, onStatus: (String) -> Unit) {
        val x = runCatching { Native.load("libX11.so.6", Xlib::class.java) }.getOrElse {
            onStatus("Shortcut error: can't load X11 (${it.message})")
            return
        }
        val display = x.XOpenDisplay(null) ?: run {
            onStatus("Shortcut error: can't open the X display")
            return
        }
        val root = x.XDefaultRootWindow(display)
        try {
            val keysym = x.XStringToKeysym(parsed.keysym)
            val keycode = x.XKeysymToKeycode(display, keysym).toInt() and 0xFF
            if (keysym.toLong() == 0L || keycode == 0) {
                onStatus("Can't use \"$combo\" — this keyboard has no such key")
                return
            }
            if (!grab(x, display, root, keycode, parsed.modifiers)) {
                onStatus("$combo is already used by another app or a system shortcut — pick a different one")
                return
            }
            onStatus("Shortcut active — $combo")

            val event = Memory(XEVENT_SIZE)
            var lastFire = 0L
            while (!Thread.currentThread().isInterrupted) {
                if (x.XPending(display) == 0) {
                    try { Thread.sleep(POLL_MS) } catch (_: InterruptedException) { break }
                    continue
                }
                x.XNextEvent(display, event)
                if (event.getInt(0) != KEY_PRESS) continue
                if (event.getInt(KEYCODE_OFFSET) != keycode) continue
                // Held keys auto-repeat as a stream of presses; one toggle per hold.
                val now = System.currentTimeMillis()
                if (now - lastFire < REPEAT_GUARD_MS) { lastFire = now; continue }
                lastFire = now
                println("[hotkey] pressed")
                onActivated()
            }
            for (extra in IGNORED_MASKS) x.XUngrabKey(display, keycode, parsed.modifiers or extra, root)
        } finally {
            x.XCloseDisplay(display)
        }
    }

    /**
     * Grabs the key under every Caps Lock / Num Lock state (X counts them as
     * modifiers, so a plain grab stops firing when Num Lock is on). Returns
     * false if another client already holds it — X reports that as an async
     * BadAccess, which the default handler would answer by killing the process,
     * so a handler is swapped in just for the grab and its sync.
     */
    private fun grab(x: Xlib, display: Pointer, root: NativeLong, keycode: Int, mods: Int): Boolean {
        var denied = false
        var previous: Pointer? = null
        val handler = ErrorHandler { d, ev ->
            if (d == display) {
                if ((ev.getByte(ERROR_CODE_OFFSET).toInt() and 0xFF) == BAD_ACCESS) denied = true
                0
            } else {
                // Not ours (AWT's own connection): hand it to whoever was there.
                previous?.let { Function.getFunction(it).invokeInt(arrayOf(d, ev)) } ?: 0
            }
        }
        previous = x.XSetErrorHandler(handler)
        try {
            for (extra in IGNORED_MASKS) {
                x.XGrabKey(display, keycode, mods or extra, root, 0, GRAB_MODE_ASYNC, GRAB_MODE_ASYNC)
            }
            x.XSync(display, 0)
        } finally {
            // Put the saved handler back as the raw function pointer it was.
            Function.getFunction("libX11.so.6", "XSetErrorHandler")
                .invoke(Pointer::class.java, arrayOf<Any?>(previous))
            java.lang.ref.Reference.reachabilityFence(handler)
        }
        if (denied) {
            for (extra in IGNORED_MASKS) x.XUngrabKey(display, keycode, mods or extra, root)
            x.XSync(display, 0)
        }
        return !denied
    }

    private data class Parsed(val modifiers: Int, val keysym: String)

    private companion object {
        const val XEVENT_SIZE = 192L       // sizeof(XEvent) on 64-bit: 24 longs
        const val KEY_PRESS = 2
        const val KEYCODE_OFFSET = 84L     // XKeyEvent.keycode on 64-bit
        const val ERROR_CODE_OFFSET = 32L  // XErrorEvent.error_code on 64-bit
        const val BAD_ACCESS = 10
        const val GRAB_MODE_ASYNC = 1
        const val POLL_MS = 25L
        const val REPEAT_GUARD_MS = 350L

        const val SHIFT = 1
        const val LOCK = 2
        const val CONTROL = 4
        const val MOD1 = 8   // Alt
        const val MOD2 = 16  // Num Lock
        const val MOD4 = 64  // Super
        val IGNORED_MASKS = intArrayOf(0, LOCK, MOD2, LOCK or MOD2)

        /**
         * "Ctrl+Alt+Page Down" -> modifier mask + X keysym name. The key part
         * is AWT's KeyEvent.getKeyText, which is what the shortcut button
         * records.
         */
        fun parse(combo: String): Parsed? {
            var mods = 0
            var key: String? = null
            for (raw in combo.split("+").map { it.trim() }.filter { it.isNotEmpty() }) {
                when (raw.lowercase()) {
                    "ctrl", "control" -> mods = mods or CONTROL
                    "shift" -> mods = mods or SHIFT
                    "alt" -> mods = mods or MOD1
                    "super", "meta", "win" -> mods = mods or MOD4
                    else -> key = raw
                }
            }
            return key?.let { Parsed(mods, keysymName(it)) }
        }

        private val NAMED = mapOf(
            "space" to "space", "enter" to "Return", "backspace" to "BackSpace",
            "tab" to "Tab", "escape" to "Escape", "delete" to "Delete",
            "insert" to "Insert", "home" to "Home", "end" to "End",
            "page up" to "Prior", "page down" to "Next",
            "left" to "Left", "right" to "Right", "up" to "Up", "down" to "Down",
            "pause" to "Pause", "scroll lock" to "Scroll_Lock", "print screen" to "Print",
            "back quote" to "grave", "minus" to "minus", "equals" to "equal",
            "comma" to "comma", "period" to "period", "slash" to "slash",
            "semicolon" to "semicolon", "quote" to "apostrophe",
            "open bracket" to "bracketleft", "close bracket" to "bracketright",
            "back slash" to "backslash",
        )

        fun keysymName(key: String): String {
            val k = key.trim()
            NAMED[k.lowercase()]?.let { return it }
            if (k.length == 1) return k.lowercase()
            Regex("(?i)f(\\d{1,2})").matchEntire(k)?.let { return "F${it.groupValues[1]}" }
            Regex("(?i)numpad-(\\d)").matchEntire(k)?.let { return "KP_${it.groupValues[1]}" }
            return k.replace(' ', '_')
        }
    }
}
