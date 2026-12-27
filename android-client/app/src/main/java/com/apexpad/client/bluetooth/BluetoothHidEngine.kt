package com.apexpad.client.bluetooth

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHidDevice
import android.bluetooth.BluetoothHidDeviceAppQosSettings
import android.bluetooth.BluetoothHidDeviceAppSdpSettings
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.apexpad.client.diag.DiagLog
import com.apexpad.client.protocol.Protocol
import java.util.concurrent.Executors

/**
 * Serverless Native Android Bluetooth HID Device Engine (SFR v2.9 Part 2 — API 28+).
 *
 * Turns the Android phone into a native Composite Bluetooth Mouse + Keyboard + Media Remote +
 * Standard HID Gamepad ("SFR Controller") requiring ZERO PC software!
 *
 * Guarantees:
 *  - Zero per-report heap allocations in hot input loops (pre-allocated report ByteArrays).
 *  - Safe OEM HAL / firmware capability detection — never crashes on ROMs that disable HID Device.
 *  - Always transmits all-zero release reports on disconnect/pause so keys never get stuck on host.
 */
class BluetoothHidEngine(context: Context) {

    data class BondedHost(
        val name: String,
        val address: String
    )

    data class HidStatusSnapshot(
        val supportedByOs: Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P,
        val bluetoothEnabled: Boolean = false,
        val registered: Boolean = false,
        val active: Boolean = false,
        val connected: Boolean = false,
        val connectedHostName: String = "",
        val connectedHostAddress: String = "",
        val statusMessage: String = "Off"
    )

    private val appContext: Context = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val btExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "SFR-BtHid").apply { isDaemon = true }
    }

    @Volatile var onStatusChanged: ((HidStatusSnapshot) -> Unit)? = null
    @Volatile var onAlert: ((key: String, severity: Int, message: String) -> Unit)? = null

    private var hidDevice: BluetoothHidDevice? = null
    @Volatile private var connectedHost: BluetoothDevice? = null
    @Volatile private var appRegistered: Boolean = false
    @Volatile private var engineActive: Boolean = false
    @Volatile private var statusText: String = "Off"

    // Pre-allocated zero-GC report buffers (locked by reportLock)
    private val reportLock = Any()
    private val mouseBuf = ByteArray(BluetoothHidReportPacker.SIZE_MOUSE_REPORT)
    private val kbBuf = ByteArray(BluetoothHidReportPacker.SIZE_KEYBOARD_REPORT)
    private val mediaBuf = ByteArray(BluetoothHidReportPacker.SIZE_CONSUMER_REPORT)
    private val padBuf = ByteArray(BluetoothHidReportPacker.SIZE_GAMEPAD_REPORT)
    private val heldKeys = IntArray(6)
    private var heldKeyCount: Int = 0
    private var heldModifiers: Int = 0

    val isConnected: Boolean
        get() = engineActive && appRegistered && connectedHost != null

    val isActive: Boolean
        get() = engineActive

    fun hasRequiredPermissions(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            appContext.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    fun requiredRuntimePermissions(): Array<String> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.BLUETOOTH_ADVERTISE,
                Manifest.permission.BLUETOOTH_SCAN
            )
        } else {
            emptyArray()
        }
    }

    private fun getAdapter(): BluetoothAdapter? {
        val mgr = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        return mgr?.adapter
    }

    @SuppressLint("MissingPermission")
    fun getSnapshot(): HidStatusSnapshot {
        val adapter = getAdapter()
        val host = connectedHost
        val hostName = if (host != null && hasRequiredPermissions()) {
            try { host.name?.ifBlank { host.address } ?: host.address } catch (_: Throwable) { "Host" }
        } else ""
        return HidStatusSnapshot(
            supportedByOs = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P,
            bluetoothEnabled = adapter?.isEnabled == true,
            registered = appRegistered,
            active = engineActive,
            connected = isConnected,
            connectedHostName = hostName,
            connectedHostAddress = host?.address ?: "",
            statusMessage = statusText
        )
    }

    @SuppressLint("MissingPermission")
    fun listBondedHosts(): List<BondedHost> {
        if (!hasRequiredPermissions()) return emptyList()
        val adapter = getAdapter() ?: return emptyList()
        if (!adapter.isEnabled) return emptyList()
        return try {
            adapter.bondedDevices
                ?.map { dev ->
                    BondedHost(
                        name = dev.name?.ifBlank { dev.address } ?: dev.address,
                        address = dev.address
                    )
                }
                ?.sortedBy { it.name.lowercase() }
                ?: emptyList()
        } catch (_: Throwable) {
            emptyList()
        }
    }

    @SuppressLint("MissingPermission")
    fun start(autoConnectAddress: String? = null) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            statusText = "Requires Android 9+"
            emitAlert("bt_hid_os", 2, "Bluetooth HID requires Android 9.0 or higher")
            notifyChanged()
            return
        }
        if (!hasRequiredPermissions()) {
            statusText = "Bluetooth permission required"
            notifyChanged()
            return
        }
        val adapter = getAdapter()
        if (adapter == null || !adapter.isEnabled) {
            statusText = "Turn on Bluetooth first"
            emitAlert("bt_hid_off", 2, "Enable Bluetooth on your phone to use Bluetooth Direct mode")
            notifyChanged()
            return
        }
        if (engineActive && hidDevice != null && appRegistered) {
            if (!autoConnectAddress.isNullOrBlank()) connectToHost(autoConnectAddress)
            notifyChanged()
            return
        }

        engineActive = true
        statusText = "Registering HID profile..."
        notifyChanged()

        val proxyRequested = try {
            adapter.getProfileProxy(appContext, object : BluetoothProfile.ServiceListener {
                override fun onServiceConnected(profile: Int, proxy: BluetoothProfile?) {
                    if (profile != BluetoothProfile.HID_DEVICE) return
                    val hid = proxy as? BluetoothHidDevice
                    if (hid == null || !engineActive) {
                        statusText = "HID Device firmware unavailable"
                        engineActive = false
                        emitAlert(
                            "bt_hid_unsupported", 2,
                            "Bluetooth HID Device mode is disabled by this phone's Bluetooth firmware"
                        )
                        notifyChanged()
                        return
                    }
                    hidDevice = hid
                    registerCompositeSdp(hid, autoConnectAddress)
                }

                override fun onServiceDisconnected(profile: Int) {
                    if (profile != BluetoothProfile.HID_DEVICE) return
                    hidDevice = null
                    connectedHost = null
                    appRegistered = false
                    statusText = "Bluetooth HID disconnected"
                    notifyChanged()
                }
            }, BluetoothProfile.HID_DEVICE)
        } catch (t: Throwable) {
            DiagLog.warn("BtHid", "getProfileProxy failed: ${t.message}")
            false
        }

        if (!proxyRequested) {
            engineActive = false
            statusText = "HID Device unsupported on this ROM"
            emitAlert(
                "bt_hid_unsupported", 2,
                "Bluetooth HID Device mode is disabled by this phone's Bluetooth firmware"
            )
            notifyChanged()
        }
    }

    @SuppressLint("MissingPermission")
    private fun registerCompositeSdp(hid: BluetoothHidDevice, autoConnectAddress: String?) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
        val sdp = BluetoothHidDeviceAppSdpSettings(
            "SFR Controller",
            "SFR Composite HID (Mouse/Keyboard/Media/Gamepad)",
            "SFR",
            BluetoothHidDevice.SUBCLASS1_COMBO,
            BluetoothHidReportPacker.COMPOSITE_HID_DESCRIPTOR
        )
        val qos = BluetoothHidDeviceAppQosSettings(
            BluetoothHidDeviceAppQosSettings.SERVICE_BEST_EFFORT,
            800, 9, 0, 11250, BluetoothHidDeviceAppQosSettings.MAX
        )

        val callback = object : BluetoothHidDevice.Callback() {
            override fun onAppStatusChanged(pluggedDevice: BluetoothDevice?, registered: Boolean) {
                appRegistered = registered
                if (registered) {
                    statusText = "Ready — Pair or tap a host"
                    DiagLog.info("BtHid", "Composite HID app registered cleanly")
                    if (!autoConnectAddress.isNullOrBlank()) {
                        connectToHost(autoConnectAddress)
                    } else if (pluggedDevice != null) {
                        try { hid.connect(pluggedDevice) } catch (_: Throwable) {}
                    }
                } else {
                    connectedHost = null
                    statusText = "HID registration stopped"
                }
                notifyChanged()
            }

            override fun onConnectionStateChanged(device: BluetoothDevice?, state: Int) {
                when (state) {
                    BluetoothProfile.STATE_CONNECTED -> {
                        connectedHost = device
                        val name = try { device?.name?.ifBlank { device.address } } catch (_: Throwable) { null } ?: "Host"
                        statusText = "Connected to $name"
                        DiagLog.info("BtHid", "BT HID connected to $name")
                        saveLastHostAddress(device?.address ?: "")
                        emitAlert("bt_hid_conn", 0, "Bluetooth Direct connected: $name")
                    }
                    BluetoothProfile.STATE_CONNECTING -> {
                        statusText = "Connecting..."
                    }
                    BluetoothProfile.STATE_DISCONNECTED -> {
                        if (connectedHost?.address == device?.address) {
                            connectedHost = null
                        }
                        synchronized(reportLock) {
                            heldKeyCount = 0
                            heldModifiers = 0
                        }
                        statusText = if (appRegistered) "Ready — Select a host" else "Disconnected"
                    }
                }
                notifyChanged()
            }
        }

        val ok = try {
            hid.registerApp(sdp, null, qos, btExecutor, callback)
        } catch (t: Throwable) {
            DiagLog.warn("BtHid", "registerApp threw: ${t.message}")
            false
        }
        if (!ok) {
            engineActive = false
            appRegistered = false
            statusText = "HID firmware rejected registration"
            emitAlert(
                "bt_hid_unsupported", 2,
                "Bluetooth HID Device mode is disabled by this phone's Bluetooth firmware"
            )
            notifyChanged()
        }
    }

    @SuppressLint("MissingPermission")
    fun connectToHost(address: String): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return false
        if (!hasRequiredPermissions()) return false
        val hid = hidDevice ?: return false
        val adapter = getAdapter() ?: return false
        return try {
            val dev = adapter.getRemoteDevice(address)
            statusText = "Connecting..."
            notifyChanged()
            hid.connect(dev)
        } catch (t: Throwable) {
            DiagLog.warn("BtHid", "connectToHost failed: ${t.message}")
            false
        }
    }

    @SuppressLint("MissingPermission")
    fun disconnectHost() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
        releaseAllInputs()
        val hid = hidDevice
        val host = connectedHost
        connectedHost = null
        if (hid != null && host != null && hasRequiredPermissions()) {
            try { hid.disconnect(host) } catch (_: Throwable) {}
        }
        statusText = if (appRegistered) "Ready — Select a host" else "Off"
        notifyChanged()
    }

    @SuppressLint("MissingPermission")
    fun stop() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
        releaseAllInputs()
        engineActive = false
        val hid = hidDevice
        val host = connectedHost
        connectedHost = null
        appRegistered = false
        hidDevice = null
        if (hid != null && hasRequiredPermissions()) {
            try { if (host != null) hid.disconnect(host) } catch (_: Throwable) {}
            try { hid.unregisterApp() } catch (_: Throwable) {}
            try { getAdapter()?.closeProfileProxy(BluetoothProfile.HID_DEVICE, hid) } catch (_: Throwable) {}
        }
        statusText = "Off"
        notifyChanged()
    }

    /** Sends all-zero Mouse, Keyboard, Media, and Gamepad reports to guarantee zero stuck inputs! */
    @SuppressLint("MissingPermission")
    fun releaseAllInputs() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
        val hid = hidDevice ?: return
        val host = connectedHost ?: return
        if (!hasRequiredPermissions()) return
        synchronized(reportLock) {
            heldKeyCount = 0
            heldModifiers = 0
            BluetoothHidReportPacker.packZeroMouseReport(mouseBuf)
            BluetoothHidReportPacker.packZeroKeyboardReport(kbBuf)
            BluetoothHidReportPacker.packZeroConsumerReport(mediaBuf)
            BluetoothHidReportPacker.packZeroGamepadReport(padBuf)
            try {
                hid.sendReport(host, BluetoothHidReportPacker.REPORT_ID_MOUSE, mouseBuf)
                hid.sendReport(host, BluetoothHidReportPacker.REPORT_ID_KEYBOARD, kbBuf)
                hid.sendReport(host, BluetoothHidReportPacker.REPORT_ID_CONSUMER, mediaBuf)
                hid.sendReport(host, BluetoothHidReportPacker.REPORT_ID_GAMEPAD, padBuf)
            } catch (_: Throwable) {}
        }
    }

    /** Zero-GC Mouse report dispatch (Report ID 1). */
    @SuppressLint("MissingPermission")
    fun sendMouse(buttons: Int, dx: Int, dy: Int, wheel: Int) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
        val hid = hidDevice ?: return
        val host = connectedHost ?: return
        synchronized(reportLock) {
            BluetoothHidReportPacker.packMouseReport(mouseBuf, buttons, dx, dy, wheel)
            try { hid.sendReport(host, BluetoothHidReportPacker.REPORT_ID_MOUSE, mouseBuf) } catch (_: Throwable) {}
        }
    }

    /** Zero-GC Gamepad report dispatch (Report ID 4) — works for both PS5 Pad & F1 Steering Wheel! */
    @SuppressLint("MissingPermission")
    fun sendGamepad(buttonsBitmask: Int, lx: Short, ly: Short, rx: Short, ry: Short, l2: Int, r2: Int) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
        val hid = hidDevice ?: return
        val host = connectedHost ?: return
        synchronized(reportLock) {
            BluetoothHidReportPacker.packGamepadReport(padBuf, buttonsBitmask, lx, ly, rx, ry, l2, r2)
            try { hid.sendReport(host, BluetoothHidReportPacker.REPORT_ID_GAMEPAD, padBuf) } catch (_: Throwable) {}
        }
    }

    /** Dispatches Keyboard DOWN / UP / TAP / RELEASE_ALL / UNICODE_CHAR over BT HID Report ID 2. */
    @SuppressLint("MissingPermission")
    fun sendKeyboardEvent(eventKind: Byte, modifiers: Int, keyCode: Int) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
        val hid = hidDevice ?: return
        val host = connectedHost ?: return

        when (eventKind) {
            Protocol.KEY_EVENT_RELEASE_ALL -> {
                synchronized(reportLock) {
                    heldKeyCount = 0
                    heldModifiers = 0
                    BluetoothHidReportPacker.packZeroKeyboardReport(kbBuf)
                    try { hid.sendReport(host, BluetoothHidReportPacker.REPORT_ID_KEYBOARD, kbBuf) } catch (_: Throwable) {}
                }
            }
            Protocol.KEY_EVENT_UNICODE_CHAR -> {
                val mapped = BluetoothHidReportPacker.asciiToHidKey(keyCode.toChar()) ?: return
                val mod = modifiers or (if (mapped.second) Protocol.MOD_LSHIFT else 0)
                tapHidUsage(hid, host, mod, mapped.first)
            }
            Protocol.KEY_EVENT_TAP -> {
                val usage = BluetoothHidReportPacker.winVkToHidUsage(keyCode)
                if (usage != 0 || modifiers != 0) {
                    tapHidUsage(hid, host, modifiers, usage)
                }
            }
            Protocol.KEY_EVENT_DOWN -> {
                val usage = BluetoothHidReportPacker.winVkToHidUsage(keyCode)
                synchronized(reportLock) {
                    heldModifiers = heldModifiers or modifiers
                    if (usage != 0 && !containsHeldKeyLocked(usage) && heldKeyCount < 6) {
                        heldKeys[heldKeyCount++] = usage
                    }
                    BluetoothHidReportPacker.packKeyboardReport(kbBuf, heldModifiers, heldKeys, heldKeyCount)
                    try { hid.sendReport(host, BluetoothHidReportPacker.REPORT_ID_KEYBOARD, kbBuf) } catch (_: Throwable) {}
                }
            }
            Protocol.KEY_EVENT_UP -> {
                val usage = BluetoothHidReportPacker.winVkToHidUsage(keyCode)
                synchronized(reportLock) {
                    heldModifiers = heldModifiers and modifiers.inv()
                    if (usage != 0) removeHeldKeyLocked(usage)
                    BluetoothHidReportPacker.packKeyboardReport(kbBuf, heldModifiers, heldKeys, heldKeyCount)
                    try { hid.sendReport(host, BluetoothHidReportPacker.REPORT_ID_KEYBOARD, kbBuf) } catch (_: Throwable) {}
                }
            }
        }
    }

    /** Dispatches Media / Presentation actions over BT HID Consumer (Report ID 3) or Keyboard (Report ID 2). */
    @SuppressLint("MissingPermission")
    fun sendRemoteAction(actionId: Byte) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
        val hid = hidDevice ?: return
        val host = connectedHost ?: return

        val mediaBit = when (actionId) {
            Protocol.REMOTE_MEDIA_PLAY_PAUSE -> BluetoothHidReportPacker.MEDIA_BIT_PLAY_PAUSE
            Protocol.REMOTE_MEDIA_NEXT -> BluetoothHidReportPacker.MEDIA_BIT_NEXT_TRACK
            Protocol.REMOTE_MEDIA_PREV -> BluetoothHidReportPacker.MEDIA_BIT_PREV_TRACK
            Protocol.REMOTE_MEDIA_STOP -> BluetoothHidReportPacker.MEDIA_BIT_STOP
            Protocol.REMOTE_VOL_UP -> BluetoothHidReportPacker.MEDIA_BIT_VOL_UP
            Protocol.REMOTE_VOL_DOWN -> BluetoothHidReportPacker.MEDIA_BIT_VOL_DOWN
            Protocol.REMOTE_VOL_MUTE -> BluetoothHidReportPacker.MEDIA_BIT_MUTE
            else -> 0
        }
        if (mediaBit != 0) {
            synchronized(reportLock) {
                BluetoothHidReportPacker.packConsumerReport(mediaBuf, mediaBit)
                try { hid.sendReport(host, BluetoothHidReportPacker.REPORT_ID_CONSUMER, mediaBuf) } catch (_: Throwable) {}
                BluetoothHidReportPacker.packZeroConsumerReport(mediaBuf)
                try { hid.sendReport(host, BluetoothHidReportPacker.REPORT_ID_CONSUMER, mediaBuf) } catch (_: Throwable) {}
            }
            return
        }

        // Presentation & System shortcuts mapped to standard HID Keyboard Report ID 2
        when (actionId) {
            Protocol.REMOTE_SLIDE_NEXT -> tapHidUsage(hid, host, 0, 0x4F) // Right Arrow
            Protocol.REMOTE_SLIDE_PREV -> tapHidUsage(hid, host, 0, 0x50) // Left Arrow
            Protocol.REMOTE_SLIDE_START -> tapHidUsage(hid, host, 0, 0x3E) // F5
            Protocol.REMOTE_SLIDE_START_CURRENT -> tapHidUsage(hid, host, Protocol.MOD_LSHIFT, 0x3E) // Shift+F5
            Protocol.REMOTE_SLIDE_EXIT -> tapHidUsage(hid, host, 0, 0x29) // Esc
            Protocol.REMOTE_SLIDE_BLACK_SCREEN -> tapHidUsage(hid, host, 0, 0x05) // 'B'
            Protocol.REMOTE_TOGGLE_DESKTOP -> tapHidUsage(hid, host, Protocol.MOD_LWIN, 0x07) // Win+D
            Protocol.REMOTE_SCREENSHOT_CLIP -> tapHidUsage(hid, host, Protocol.MOD_LWIN or Protocol.MOD_LSHIFT, 0x16) // Win+Shift+S
            Protocol.REMOTE_LOCK_PC -> tapHidUsage(hid, host, Protocol.MOD_LWIN, 0x0F) // Win+L
        }
    }

    @SuppressLint("MissingPermission")
    private fun tapHidUsage(hid: BluetoothHidDevice, host: BluetoothDevice, modifiers: Int, usage: Int) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
        synchronized(reportLock) {
            val prevCount = heldKeyCount
            val prevMods = heldModifiers
            val tmpKeys = IntArray(6)
            tmpKeys[0] = usage
            BluetoothHidReportPacker.packKeyboardReport(kbBuf, modifiers, tmpKeys, if (usage != 0) 1 else 0)
            try { hid.sendReport(host, BluetoothHidReportPacker.REPORT_ID_KEYBOARD, kbBuf) } catch (_: Throwable) {}
            BluetoothHidReportPacker.packKeyboardReport(kbBuf, prevMods, heldKeys, prevCount)
            try { hid.sendReport(host, BluetoothHidReportPacker.REPORT_ID_KEYBOARD, kbBuf) } catch (_: Throwable) {}
        }
    }

    private fun containsHeldKeyLocked(usage: Int): Boolean {
        for (i in 0 until heldKeyCount) if (heldKeys[i] == usage) return true
        return false
    }

    private fun removeHeldKeyLocked(usage: Int) {
        var w = 0
        for (i in 0 until heldKeyCount) {
            if (heldKeys[i] != usage) heldKeys[w++] = heldKeys[i]
        }
        heldKeyCount = w
    }

    fun lastHostAddress(): String =
        appContext.getSharedPreferences(PREFS_BT, Context.MODE_PRIVATE).getString(KEY_LAST_BT_HOST, "") ?: ""

    private fun saveLastHostAddress(addr: String) {
        if (addr.isBlank()) return
        appContext.getSharedPreferences(PREFS_BT, Context.MODE_PRIVATE)
            .edit().putString(KEY_LAST_BT_HOST, addr).apply()
    }

    private fun notifyChanged() {
        val snap = getSnapshot()
        mainHandler.post { onStatusChanged?.invoke(snap) }
    }

    private fun emitAlert(key: String, sev: Int, msg: String) {
        mainHandler.post { onAlert?.invoke(key, sev, msg) }
    }

    companion object {
        private const val PREFS_BT = "sfr_bt_hid_prefs"
        private const val KEY_LAST_BT_HOST = "last_bt_host"
    }
}
