package com.mutterboard

import org.freedesktop.dbus.DBusPath
import org.freedesktop.dbus.annotations.DBusInterfaceName
import org.freedesktop.dbus.connections.impl.DBusConnection
import org.freedesktop.dbus.connections.impl.DBusConnectionBuilder
import org.freedesktop.dbus.interfaces.DBusInterface
import org.freedesktop.dbus.interfaces.DBusSigHandler
import org.freedesktop.dbus.types.UInt32
import org.freedesktop.dbus.types.Variant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Presses Ctrl+V through the XDG RemoteDesktop portal, for Wayland desktops
 * where java.awt.Robot can't reach native apps (GNOME: XTest from XWayland only
 * lands in other X11 windows). The desktop asks the user once; with
 * persist_mode 2 it hands back a restore token, saved so later launches start
 * the session without asking again.
 *
 * Every failure returns false and the caller falls back to Robot, so on a
 * desktop without this portal nothing is worse than before.
 */
class PortalPaste(
    private val loadToken: () -> String,
    private val saveToken: (String) -> Unit,
) {
    @Suppress("FunctionName")
    @DBusInterfaceName("org.freedesktop.portal.RemoteDesktop")
    interface RemoteDesktop : DBusInterface {
        fun CreateSession(options: Map<String, Variant<*>>): DBusPath
        fun SelectDevices(session: DBusPath, options: Map<String, Variant<*>>): DBusPath
        fun Start(session: DBusPath, parentWindow: String, options: Map<String, Variant<*>>): DBusPath
        fun NotifyKeyboardKeysym(session: DBusPath, options: Map<String, Variant<*>>, keysym: Int, state: UInt32)
    }

    private var conn: DBusConnection? = null
    private var session: DBusPath? = null
    private val tokens = AtomicInteger()

    /** Ctrl+V into the focused window. True if the portal took it. */
    @Synchronized
    fun paste(): Boolean {
        repeat(2) { attempt ->
            try {
                val (portal, s) = ensureSession() ?: return false
                val none = emptyMap<String, Variant<*>>()
                portal.NotifyKeyboardKeysym(s, none, KEYSYM_CONTROL_L, PRESSED)
                portal.NotifyKeyboardKeysym(s, none, KEYSYM_V, PRESSED)
                portal.NotifyKeyboardKeysym(s, none, KEYSYM_V, RELEASED)
                portal.NotifyKeyboardKeysym(s, none, KEYSYM_CONTROL_L, RELEASED)
                return true
            } catch (e: Exception) {
                // The desktop can close a session at any time (screen lock,
                // user revoked it); start a fresh one once, then give up.
                println("[paste] portal attempt ${attempt + 1} failed: ${e.message}")
                session = null
            }
        }
        return false
    }

    private fun ensureSession(): Pair<RemoteDesktop, DBusPath>? {
        val c = conn ?: DBusConnectionBuilder.forSessionBus().build().also { conn = it }
        val portal = c.getRemoteObject(
            "org.freedesktop.portal.Desktop",
            "/org/freedesktop/portal/desktop",
            RemoteDesktop::class.java,
        )
        session?.let { return portal to it }

        val sessionToken = "mb_rd_sess_${tokens.incrementAndGet()}"
        val createToken = "mb_rd_${tokens.incrementAndGet()}"
        val created = request(c, createToken) {
            portal.CreateSession(
                mapOf(
                    "handle_token" to Variant(createToken),
                    "session_handle_token" to Variant(sessionToken),
                ),
            )
        } ?: return null
        val handle = DBusPath(created["session_handle"]?.value as? String ?: return null)

        val selectToken = "mb_rd_${tokens.incrementAndGet()}"
        val selectOptions = mutableMapOf<String, Variant<*>>(
            "handle_token" to Variant(selectToken),
            "types" to Variant(UInt32(KEYBOARD)),
            "persist_mode" to Variant(UInt32(PERSIST_UNTIL_REVOKED)),
        )
        loadToken().takeIf { it.isNotBlank() }?.let { selectOptions["restore_token"] = Variant(it) }
        request(c, selectToken) { portal.SelectDevices(handle, selectOptions) } ?: return null

        val startToken = "mb_rd_${tokens.incrementAndGet()}"
        val started = request(c, startToken) {
            portal.Start(handle, "", mapOf("handle_token" to Variant(startToken)))
        } ?: return null
        (started["restore_token"]?.value as? String)?.let(saveToken)
        println("[paste] remote-desktop session started")
        session = handle
        return portal to handle
    }

    /** Fire a portal method and block until its Response signal arrives. */
    private fun request(c: DBusConnection, token: String, call: () -> DBusPath): Map<String, Variant<*>>? {
        val sender = c.uniqueName.removePrefix(":").replace(".", "_")
        val expected = "/org/freedesktop/portal/desktop/request/$sender/$token"
        val latch = CountDownLatch(1)
        val ref = AtomicReference<Map<String, Variant<*>>?>(null)
        val handler = DBusSigHandler<GlobalHotkey.Request.Response> { sig ->
            if (sig.path == expected) {
                ref.set(if (sig.response.toInt() == 0) sig.results else null)
                latch.countDown()
            }
        }
        c.addSigHandler(GlobalHotkey.Request.Response::class.java, handler)
        try {
            call()
            // Long: Start waits on the user's one-time approval dialog.
            latch.await(120, TimeUnit.SECONDS)
        } finally {
            c.removeSigHandler(GlobalHotkey.Request.Response::class.java, handler)
        }
        return ref.get()
    }

    companion object {
        private const val KEYBOARD = 1L
        private const val PERSIST_UNTIL_REVOKED = 2L
        private const val KEYSYM_CONTROL_L = 0xffe3
        private const val KEYSYM_V = 0x0076
        private val PRESSED = UInt32(1)
        private val RELEASED = UInt32(0)

        /**
         * Wayland outside KDE. KWin lets XWayland's XTest reach Wayland apps,
         * so Robot already works there and needs no permission prompt.
         */
        val wanted: Boolean =
            System.getenv("XDG_SESSION_TYPE").equals("wayland", ignoreCase = true) &&
                !System.getenv("XDG_CURRENT_DESKTOP").orEmpty().contains("KDE", ignoreCase = true)
    }
}
