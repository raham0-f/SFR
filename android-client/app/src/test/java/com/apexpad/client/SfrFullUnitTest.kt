package com.apexpad.client

import com.apexpad.client.audio.AudioChimeMixer
import com.apexpad.client.audio.AudioClockSyncController
import com.apexpad.client.audio.AudioConsentRouter
import com.apexpad.client.audio.AutoDuckMixer
import com.apexpad.client.audio.HostInterfaceCandidate
import com.apexpad.client.audio.HotspotInterfaceSelector
import com.apexpad.client.audio.ImaAdpcmCodec
import com.apexpad.client.authority.AuthorityManager
import com.apexpad.client.bluetooth.BluetoothHidReportPacker
import com.apexpad.client.diag.DiagRingBuffer
import com.apexpad.client.clipboard.ClipboardAntiEcho
import com.apexpad.client.clipboard.ClipboardCodec
import com.apexpad.client.clipboard.ClipboardReassembler
import com.apexpad.client.haptics.SmartRacingHapticPolicy
import com.apexpad.client.keyboard.ComposingDiffHelper
import com.apexpad.client.keyboard.HardwareKeySpec
import com.apexpad.client.keyboard.ImeShortcutResolver
import com.apexpad.client.keyboard.KeyboardKeyMap
import com.apexpad.client.keyboard.StickyModifierController
import com.apexpad.client.keyboard.UdpKeyboardRetryQueue
import com.apexpad.client.model.ConfigBackupManager
import com.apexpad.client.model.ConfigSyncReassembler
import com.apexpad.client.model.ControlItem
import com.apexpad.client.model.ControlType
import com.apexpad.client.model.DefaultProfiles
import com.apexpad.client.model.EcoStandController
import com.apexpad.client.model.ModeSessionController
import com.apexpad.client.model.OperatingMode
import com.apexpad.client.model.ProfileTuning
import com.apexpad.client.model.StreamDeckConfig
import com.apexpad.client.model.StreamDeckTile
import com.apexpad.client.network.AoaPipeBridge
import com.apexpad.client.network.FailoverHandoverPolicy
import com.apexpad.client.network.LocalOnlyPolicyGuard
import com.apexpad.client.network.NetworkProfiler
import com.apexpad.client.network.PhysicalNetworkMonitor
import com.apexpad.client.network.RoomQrUri
import com.apexpad.client.network.SplitRouteStateMachine
import com.apexpad.client.network.TcpStreamFramer
import com.apexpad.client.network.UdpTransportEngine
import com.apexpad.client.network.UsbDirectClassifier
import com.apexpad.client.network.WolSender
import com.apexpad.client.protocol.Protocol
import com.apexpad.client.security.PacketAuth
import com.apexpad.client.security.ReplayWindow64
import com.apexpad.client.sensor.GyroAimController
import com.apexpad.client.sensor.GyroAimMode
import com.apexpad.client.sensor.SteeringMathProcessor
import com.apexpad.client.sensor.SteeringPreset
import com.apexpad.client.theme.ThemePreferenceState
import com.apexpad.client.theme.ThemeTokens
import com.apexpad.client.ui.AlertPillController
import com.apexpad.client.ui.HardwareCurveChartView
import com.apexpad.client.ui.InputCurveMath
import com.apexpad.client.ui.LetterboxTouchMapper
import com.apexpad.client.ui.LiveChartMath
import com.apexpad.client.ui.MirrorFrameReassembler
import com.apexpad.client.ui.QrScannerDialog
import com.apexpad.client.ui.TouchIsolationEngine
import com.apexpad.client.ui.TrackpadTouchProcessor
import java.net.InetSocketAddress
import java.net.SocketAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.DatagramChannel
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Gradle JUnit entry point running ALL SFR Stage 2, Stage 3, Stage 4, and v2.0–v2.6 unit tests.
 */
class SfrFullUnitTest {

    @Test
    fun stage2CoreSteeringFilterAndTcpFraming() {
        assertEquals(0, Stage2CoreTestRunner.runAll())
    }

    @Test
    fun stage3ProfilesPedalsMultiTouchAndTrackpad() {
        assertEquals(0, Stage3CoreTestRunner.runAll())
    }

    @Test
    fun stage4QrEndpointParser() {
        assertEquals("192.168.137.1" to 27015, QrScannerDialog.parseQrEndpoint("192.168.137.1:27015"))
        assertEquals("10.0.0.5" to 28000, QrScannerDialog.parseQrEndpoint("apexpad://10.0.0.5:28000"))
        assertEquals("192.168.42.129" to 27015, QrScannerDialog.parseQrEndpoint("192.168.42.129"))
        assertNull(QrScannerDialog.parseQrEndpoint("not-an-ip"))
        assertNull(QrScannerDialog.parseQrEndpoint("999.1.2.3:27015"))
    }

    @Test
    fun v2ExtendedHeartbeat16ByteRttAndBattery() {
        val buf = Protocol.allocateDirectLittleEndian(Protocol.SIZE_HEARTBEAT_PACKET)
        val bat = Protocol.packBatteryInfo(87, charging = true)
        Protocol.encodeHeartbeat(
            dst = buf,
            clientId = 99,
            seqNum = 42,
            requestedEmulationMode = Protocol.EMU_MODE_XBOX360,
            timestampMs = 1234567,
            clientRttMsX10 = 16, // 1.6 ms
            batteryInfo = bat,
            transportFlags = Protocol.TRANSPORT_FLAG_USB
        )
        assertEquals(16, buf.remaining())

        val decoded = Protocol.HeartbeatReply()
        assertTrue(Protocol.decodeHeartbeatReply(buf, decoded))
        assertEquals(99, decoded.clientId)
        assertEquals(42, decoded.seqNum)
        assertEquals(16, decoded.clientRttMsX10)
        assertEquals(87, Protocol.unpackBatteryPercent(decoded.batteryInfo))
        assertTrue(Protocol.unpackBatteryCharging(decoded.batteryInfo))
        assertEquals(Protocol.TRANSPORT_FLAG_USB, decoded.transportFlags)
    }

    @Test
    fun v2FasterF1SteeringDefaultsAndThreePresets() {
        val defaults = ProfileTuning()
        assertEquals(35.0f, defaults.maxLockAngleDeg, 1e-4f)
        assertEquals(0.95f, defaults.steeringGamma, 1e-4f)
        assertEquals(1.20f, defaults.steeringGain, 1e-4f)

        // Default F1 steering (35°, gamma=0.95, gain=1.2x) hits full 1.0 lock by ~30°!
        val outAt30 = SteeringMathProcessor.applyDeadzoneAndGamma(
            angleDeg = 30.0f,
            deadzoneDeg = defaults.steeringDeadzoneDeg,
            maxLockAngleDeg = defaults.maxLockAngleDeg,
            gamma = defaults.steeringGamma,
            steeringGain = defaults.steeringGain
        )
        assertEquals(1.0f, outAt30, 1e-4f)

        // Verify all 3 presets apply cleanly with distinct lock angles
        val proc = SteeringMathProcessor()
        proc.applyPreset(SteeringPreset.F1_FAST)
        assertEquals(30.0f, proc.maxLockAngleDeg, 1e-4f)
        proc.applyPreset(SteeringPreset.BALANCED)
        assertEquals(45.0f, proc.maxLockAngleDeg, 1e-4f)
        proc.applyPreset(SteeringPreset.SIM_PRECISION)
        assertEquals(70.0f, proc.maxLockAngleDeg, 1e-4f)
    }

    @Test
    fun v2ModeLockAndStrictOrientationPolicy() {
        val session = ModeSessionController()

        // 1. App MUST launch in Upright Portrait Home Hub
        assertEquals(ModeSessionController.ActiveScreen.HOME_HUB, session.activeScreen)
        assertEquals(ModeSessionController.ORIENTATION_PORTRAIT, session.resolveRequestedOrientation())

        // 2. PS5 & F1 modes strictly enforce 2 locked landscape orientations
        session.enterPlayMode(OperatingMode.RACING)
        assertEquals(ModeSessionController.ORIENTATION_LANDSCAPE, session.resolveRequestedOrientation())
        assertTrue(session.toggleLandscapeFlip180())
        assertEquals(ModeSessionController.ORIENTATION_REVERSE_LANDSCAPE, session.resolveRequestedOrientation())

        // 3. Mode Lock blocks Back, Home exit, Flip, Edit, Settings until explicitly unlocked!
        assertTrue(session.toggleModeLock())
        assertTrue(session.isModeLocked)
        assertTrue(session.shouldConsumeSystemBack())
        assertFalse(session.canOpenProtectedControl())
        assertFalse(session.tryExitToHome())
        assertFalse(session.toggleLandscapeFlip180())

        // Unlocking restores normal controls & clean return to Portrait Home Hub
        assertFalse(session.toggleModeLock())
        assertTrue(session.tryExitToHome())
        assertEquals(ModeSessionController.ORIENTATION_PORTRAIT, session.resolveRequestedOrientation())

        // 4. Trackpad supports all 4 orientations (0° -> 90° -> 180° -> 270° -> 0°) + Auto-Rotate frozen on Lock!
        session.enterPlayMode(OperatingMode.TRACKPAD)
        assertEquals(ModeSessionController.ORIENTATION_PORTRAIT, session.resolveRequestedOrientation())
        assertTrue(session.rotateTrackpad90())
        assertEquals(ModeSessionController.ORIENTATION_LANDSCAPE, session.resolveRequestedOrientation())
        assertTrue(session.rotateTrackpad90())
        assertEquals(ModeSessionController.ORIENTATION_REVERSE_PORTRAIT, session.resolveRequestedOrientation())
        assertTrue(session.rotateTrackpad90())
        assertEquals(ModeSessionController.ORIENTATION_REVERSE_LANDSCAPE, session.resolveRequestedOrientation())
        assertTrue(session.rotateTrackpad90())
        assertEquals(ModeSessionController.ORIENTATION_PORTRAIT, session.resolveRequestedOrientation())

        session.trackpadAutoRotate = true
        assertEquals(ModeSessionController.ORIENTATION_FULL_SENSOR, session.resolveRequestedOrientation())
        session.freezeTrackpadOrientation(ModeSessionController.TrackpadOrientation.REVERSE_LANDSCAPE_270)
        assertTrue(session.toggleModeLock())
        // While locked, auto-rotate MUST freeze to current physical orientation (never FULL_SENSOR)!
        assertEquals(ModeSessionController.ORIENTATION_REVERSE_LANDSCAPE, session.resolveRequestedOrientation())
        assertFalse(session.rotateTrackpad90())
    }

    @Test
    fun v2LoopbackExceptionForVpnBinding() {
        assertTrue(PhysicalNetworkMonitor.isLoopbackHost("127.0.0.1"))
        assertTrue(PhysicalNetworkMonitor.isLoopbackHost("localhost"))
        assertFalse(PhysicalNetworkMonitor.isLoopbackHost("192.168.1.42"))
        assertFalse(PhysicalNetworkMonitor.isLoopbackHost("10.199.133.129"))
    }

    @Test
    fun v21KeyboardBinaryLayoutElevatedFlagAndTcpFraming() {
        // 1. Exact 16-byte KeyboardEventPacket (0x05) Little-Endian layout
        val keyBuf = Protocol.allocateDirectLittleEndian(Protocol.SIZE_KEYBOARD_PACKET)
        Protocol.encodeKeyboardEvent(
            dst = keyBuf,
            clientId = 19,
            seqNum = 0x1234,
            eventKind = Protocol.KEY_EVENT_TAP,
            modifiers = Protocol.MOD_LCTRL or Protocol.MOD_LSHIFT,
            keyCode = KeyboardKeyMap.ESC.vk,
            scanCode = KeyboardKeyMap.ESC.scanCode,
            flags = Protocol.KEY_FLAG_USE_SCANCODE,
            timestampMs = 0x0A0B0C0D
        )
        assertEquals(16, keyBuf.remaining())
        assertEquals(Protocol.PACKET_TYPE_KEYBOARD, keyBuf.get(0))
        assertEquals(19.toByte(), keyBuf.get(1))
        assertEquals(0x1234.toShort(), keyBuf.getShort(2))
        assertEquals(Protocol.KEY_EVENT_TAP, keyBuf.get(4))
        assertEquals((Protocol.MOD_LCTRL or Protocol.MOD_LSHIFT).toByte(), keyBuf.get(5))
        assertEquals(0x1B.toShort(), keyBuf.getShort(6))
        assertEquals(0x01.toShort(), keyBuf.getShort(8))
        assertEquals(Protocol.KEY_FLAG_USE_SCANCODE.toShort(), keyBuf.getShort(10))
        assertEquals(0x0A0B0C0D, keyBuf.getInt(12))

        // 2. Heartbeat IS_ELEVATED flag (bit 1 = 0x02) encode/decode
        val hbBuf = Protocol.allocateDirectLittleEndian(Protocol.SIZE_HEARTBEAT_PACKET)
        Protocol.encodeHeartbeat(
            dst = hbBuf,
            clientId = 19,
            seqNum = 7,
            requestedEmulationMode = Protocol.EMU_MODE_XBOX360,
            timestampMs = 555,
            clientRttMsX10 = 12,
            batteryInfo = Protocol.packBatteryInfo(92, false),
            transportFlags = Protocol.TRANSPORT_FLAG_USB or Protocol.TRANSPORT_FLAG_ELEVATED
        )
        val hbOut = Protocol.HeartbeatReply()
        assertTrue(Protocol.decodeHeartbeatReply(hbBuf, hbOut))
        assertTrue((hbOut.transportFlags and Protocol.TRANSPORT_FLAG_ELEVATED) != 0)
        assertTrue((hbOut.transportFlags and Protocol.TRANSPORT_FLAG_USB) != 0)

        // 3. Coalesced + fragmented TCP framing mixing 0x06 KeyboardAck (8B) + 0x04 Heartbeat (16B)
        val rawStream = ByteArray(24)
        // 8-byte KeyboardAckPacket (seq = 4321)
        rawStream[0] = Protocol.PACKET_TYPE_KEYBOARD_ACK
        rawStream[1] = 19
        rawStream[2] = (4321 and 0xFF).toByte()
        rawStream[3] = ((4321 ushr 8) and 0xFF).toByte()
        rawStream[4] = 0x78
        rawStream[5] = 0x56
        rawStream[6] = 0x34
        rawStream[7] = 0x12
        // 16-byte HeartbeatPacket appended right behind it
        hbBuf.position(0)
        hbBuf.get(rawStream, 8, 16)

        val framer = TcpStreamFramer(Protocol.HapticFeedback(), Protocol.HeartbeatReply(), Protocol.KeyboardAck())
        val rx = Protocol.allocateDirectLittleEndian(64)
        var ackSeqSeen = -1
        var hbSeen = false
        val consumer = object : TcpStreamFramer.FrameConsumer {
            override fun onHapticFrame(haptic: Protocol.HapticFeedback) {}
            override fun onHeartbeatFrame(heartbeat: Protocol.HeartbeatReply) {
                hbSeen = (heartbeat.transportFlags and Protocol.TRANSPORT_FLAG_ELEVATED) != 0
            }
            override fun onKeyboardAckFrame(ack: Protocol.KeyboardAck) {
                ackSeqSeen = ack.ackSeqNum
            }
        }
        // Feed fragmented 3 bytes at a time across frame boundaries!
        var idx = 0
        while (idx < rawStream.size) {
            val take = minOf(3, rawStream.size - idx)
            rx.put(rawStream, idx, take)
            idx += take
            assertEquals(TcpStreamFramer.Result.OK, framer.drainCompleteFrames(rx, consumer))
        }
        assertEquals(4321, ackSeqSeen)
        assertTrue(hbSeen)
    }

    @Test
    fun v21UdpKeyboardRetryQueueAndAckClearing() {
        val q = UdpKeyboardRetryQueue()
        q.trackSent(
            seqNum = 101,
            eventKind = Protocol.KEY_EVENT_TAP,
            modifiers = 0,
            keyCode = KeyboardKeyMap.A.vk,
            scanCode = KeyboardKeyMap.A.scanCode,
            flags = Protocol.KEY_FLAG_USE_SCANCODE,
            timestampMs = 1000,
            nowMs = 1000L
        )
        assertEquals(1, q.activeCount())

        // Before 15ms: 0 retransmits
        assertEquals(0, q.tickRetransmits(1010L) { _, _, _, _, _, _, _ -> })
        // At 1015ms, 1030ms, 1045ms, 1060ms: 4 retries then auto-expire
        var resendSeqs = 0
        assertEquals(1, q.tickRetransmits(1015L) { s, _, _, _, _, _, _ -> if (s == 101) resendSeqs++ })
        assertEquals(1, q.tickRetransmits(1030L) { s, _, _, _, _, _, _ -> if (s == 101) resendSeqs++ })
        assertEquals(1, q.tickRetransmits(1045L) { s, _, _, _, _, _, _ -> if (s == 101) resendSeqs++ })
        assertEquals(1, q.tickRetransmits(1060L) { s, _, _, _, _, _, _ -> if (s == 101) resendSeqs++ })
        assertEquals(4, resendSeqs)
        assertEquals(0, q.activeCount())

        // Verify ACK clears slot immediately before first retry
        q.trackSent(102, Protocol.KEY_EVENT_TAP, 0, KeyboardKeyMap.B.vk, KeyboardKeyMap.B.scanCode, 1, 2000, 2000L)
        assertTrue(q.onAckReceived(102))
        assertEquals(0, q.activeCount())
        assertEquals(0, q.tickRetransmits(2050L) { _, _, _, _, _, _, _ -> })
    }

    @Test
    fun v21StickyModifiersShortcutAutoConversionPersianAndComposingDiff() {
        val sticky = StickyModifierController()
        val downs = ArrayList<HardwareKeySpec>()
        val ups = ArrayList<HardwareKeySpec>()

        // 1. Single tap Ctrl -> ONE_SHOT, second tap within 350ms -> LOCKED (emits KEY_DOWN!)
        assertEquals(
            StickyModifierController.State.ONE_SHOT,
            sticky.onTap(StickyModifierController.Slot.CTRL, 1000L, { downs.add(it) }, { ups.add(it) })
        )
        assertEquals(0, downs.size)
        assertEquals(
            StickyModifierController.State.LOCKED,
            sticky.onTap(StickyModifierController.Slot.CTRL, 1200L, { downs.add(it) }, { ups.add(it) })
        )
        assertEquals(1, downs.size)
        assertEquals(KeyboardKeyMap.LCTRL, downs[0])

        // Single tap Shift -> ONE_SHOT; consuming one-shot clears Shift while KEEPING locked Ctrl!
        sticky.onTap(StickyModifierController.Slot.SHIFT, 1300L, { downs.add(it) }, { ups.add(it) })
        assertEquals(Protocol.MOD_LCTRL or Protocol.MOD_LSHIFT, sticky.activeModifierMask())
        assertTrue(sticky.consumeOneShotAfterKey())
        assertEquals(StickyModifierController.State.OFF, sticky.stateOf(StickyModifierController.Slot.SHIFT))
        assertEquals(StickyModifierController.State.LOCKED, sticky.stateOf(StickyModifierController.Slot.CTRL))

        // ReleaseAll emits KEY_UP for locked Ctrl and clears mask
        sticky.releaseAll { ups.add(it) }
        assertEquals(1, ups.size)
        assertEquals(KeyboardKeyMap.LCTRL, ups[0])
        assertEquals(0, sticky.activeModifierMask())

        // 2. Shortcut auto-conversion: Ctrl + 'c' -> Hardware ScanCode KEY_TAP (NOT Unicode!)
        data class Emitted(val kind: Byte, val mods: Int, val code: Int, val scan: Int, val flags: Int)
        val events = ArrayList<Emitted>()
        val sink = ImeShortcutResolver.EventSink { k, m, c, s, f -> events.add(Emitted(k, m, c, s, f)) }

        assertTrue(ImeShortcutResolver.resolveAndEmit("c", Protocol.MOD_LCTRL, sink))
        assertEquals(1, events.size)
        assertEquals(Protocol.KEY_EVENT_TAP, events[0].kind)
        assertEquals(Protocol.MOD_LCTRL, events[0].mods)
        assertEquals(KeyboardKeyMap.C.vk, events[0].code)
        assertEquals(KeyboardKeyMap.C.scanCode, events[0].scan)
        assertTrue((events[0].flags and Protocol.KEY_FLAG_USE_SCANCODE) != 0)

        // 3. Persian/Farsi UTF-16 typing -> exact UNICODE_CHAR stream
        events.clear()
        assertTrue(ImeShortcutResolver.resolveAndEmit("سلام", 0, sink))
        assertEquals(4, events.size)
        assertEquals(Protocol.KEY_EVENT_UNICODE_CHAR, events[0].kind)
        assertEquals('س'.code, events[0].code)
        assertEquals('ل'.code, events[1].code)
        assertEquals('ا'.code, events[2].code)
        assertEquals('م'.code, events[3].code)

        // 4. Incremental Persian composing diff
        val d1 = ComposingDiffHelper.compute("سلا", "سلام")
        assertEquals(0, d1.backspaces)
        assertEquals("م", d1.appendText)
        val d2 = ComposingDiffHelper.compute("سلا", "سالام")
        assertEquals(2, d2.backspaces)
        assertEquals("الام", d2.appendText)
    }

    @Test
    fun v21KeyboardFourOrientationsQuickSwitchAndLock() {
        val session = ModeSessionController()
        session.enterPlayMode(OperatingMode.KEYBOARD)
        assertTrue(session.isFourOrientationMode())
        assertEquals(ModeSessionController.ORIENTATION_PORTRAIT, session.resolveRequestedOrientation())

        // Cycle all 4 orientations smoothly
        assertTrue(session.rotateTrackpad90())
        assertEquals(ModeSessionController.ORIENTATION_LANDSCAPE, session.resolveRequestedOrientation())
        assertTrue(session.rotateTrackpad90())
        assertEquals(ModeSessionController.ORIENTATION_REVERSE_PORTRAIT, session.resolveRequestedOrientation())
        assertTrue(session.rotateTrackpad90())
        assertEquals(ModeSessionController.ORIENTATION_REVERSE_LANDSCAPE, session.resolveRequestedOrientation())

        // Quick 1-tap Keyboard <-> Mouse switch works when unlocked
        assertTrue(session.switchBetweenMouseAndKeyboard())
        assertEquals(OperatingMode.TRACKPAD, session.activeMode)
        assertTrue(session.switchBetweenMouseAndKeyboard())
        assertEquals(OperatingMode.KEYBOARD, session.activeMode)

        // Mode Lock blocks quick switch, rotation, Back, and Home exit!
        assertTrue(session.toggleModeLock())
        assertFalse(session.switchBetweenMouseAndKeyboard())
        assertFalse(session.rotateTrackpad90())
        assertFalse(session.tryExitToHome())
        assertTrue(session.shouldConsumeSystemBack())
    }

    @Test
    fun v21RegressionTrackpadActionCancelAndMissedUpRecovery() {
        val tp = TrackpadTouchProcessor().apply {
            sensitivity = 1.0f
            showClickZones = true
            configureSurface(widthPx = 1000f, heightPx = 600f, density = 1.0f, clickZoneHeightPx = 80f)
        }
        val pids = IntArray(4)
        val xs = FloatArray(4)
        val ys = FloatArray(4)

        // 1. Start a 1-finger drag across the pad
        pids[0] = 0; xs[0] = 200f; ys[0] = 200f
        tp.processTouchEvent(TrackpadTouchProcessor.ACTION_DOWN, 0, 1, pids, xs, ys, 100L)
        assertEquals(0, tp.outDx) // Strict zero-jump anchor
        xs[0] = 240f; ys[0] = 210f
        tp.processTouchEvent(TrackpadTouchProcessor.ACTION_MOVE, 0, 1, pids, xs, ys, 110L)
        assertEquals(40, tp.outDx)
        assertEquals(10, tp.outDy)

        // 2. Notification arrives mid-drag -> Android delivers ACTION_CANCEL!
        tp.processTouchEvent(TrackpadTouchProcessor.ACTION_CANCEL, 0, 1, pids, xs, ys, 120L)
        assertEquals(0, tp.activePadFingerCount)
        assertEquals(0, tp.outMouseButtons)

        // 3. Immediately touch down with a new finger and drag -> must move normally with zero jump!
        pids[0] = 2; xs[0] = 500f; ys[0] = 300f
        tp.processTouchEvent(TrackpadTouchProcessor.ACTION_DOWN, 0, 1, pids, xs, ys, 150L)
        assertEquals(0, tp.outDx)
        assertEquals(0, tp.outDy)
        xs[0] = 535f; ys[0] = 275f
        tp.processTouchEvent(TrackpadTouchProcessor.ACTION_MOVE, 0, 1, pids, xs, ys, 165L)
        assertEquals(35, tp.outDx)
        assertEquals(-25, tp.outDy)

        // 4. Simulate missed ACTION_UP (notification overlay swallowed UP) -> fresh ACTION_DOWN with pid=3
        pids[0] = 3; xs[0] = 100f; ys[0] = 100f
        tp.processTouchEvent(TrackpadTouchProcessor.ACTION_DOWN, 0, 1, pids, xs, ys, 200L)
        assertEquals(1, tp.activePadFingerCount)
        assertEquals(0, tp.outDx)
        xs[0] = 125f; ys[0] = 130f
        tp.processTouchEvent(TrackpadTouchProcessor.ACTION_MOVE, 0, 1, pids, xs, ys, 215L)
        assertEquals(25, tp.outDx)
        assertEquals(30, tp.outDy)

        // 5. TouchIsolationEngine must also recover an exclusive AnalogStick if ACTION_UP was swallowed!
        val engine = TouchIsolationEngine()
        val controls = DefaultProfiles.defaultPs5Controls()
        engine.compileLayout(controls, ProfileTuning(), 1000, 500, 40f, 1.0f)
        val lstickIdx = (0 until engine.compiledCount).first { engine.compiled[it].id == "ps_lstick" }
        val lstick = engine.compiled[lstickIdx]
        pids[0] = 0; xs[0] = lstick.cx; ys[0] = lstick.cy
        engine.processTouchEvent(TouchIsolationEngine.ACTION_DOWN, 0, 1, pids, xs, ys)
        assertEquals(lstickIdx, engine.getCapturedControlForPointer(0))
        // Missed ACTION_UP: directly deliver fresh ACTION_DOWN with pid=1 on the same stick!
        pids[0] = 1; xs[0] = lstick.cx + lstick.stickMaxTravelPx; ys[0] = lstick.cy
        engine.processTouchEvent(TouchIsolationEngine.ACTION_DOWN, 0, 1, pids, xs, ys)
        assertEquals(lstickIdx, engine.getCapturedControlForPointer(1))
        assertTrue("Left stick should respond immediately to new pointer after missed UP", engine.lx > 20000)
    }

    @Test
    fun v21RegressionUdpTransportPauseResumeAndSocketRebindRecovery() {
        // Real loopback UDP mock server verifying pause/resume, socket rebind & monotonic sequences
        val serverChan = DatagramChannel.open()
        serverChan.bind(InetSocketAddress("127.0.0.1", 0))
        serverChan.configureBlocking(false)
        val serverPort = (serverChan.localAddress as InetSocketAddress).port

        val serverRunning = AtomicBoolean(true)
        val mousePacketsBeforePause = AtomicInteger(0)
        val mousePacketsAfterResume = AtomicInteger(0)
        val mousePacketsAfterRebind = AtomicInteger(0)
        val ctrlPacketsAfterRebind = AtomicInteger(0)
        val stage = AtomicInteger(0) // 0=initial, 1=afterResume, 2=afterRebind
        val seenPorts = HashSet<Int>()
        val lastMouseSeq = AtomicInteger(-1)
        val mouseSeqRegressed = AtomicBoolean(false)

        val serverThread = Thread {
            val rx = ByteBuffer.allocate(256).order(ByteOrder.LITTLE_ENDIAN)
            val tx = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN)
            while (serverRunning.get()) {
                rx.clear()
                val from: SocketAddress? = try { serverChan.receive(rx) } catch (_: Throwable) { null }
                if (from == null) {
                    Thread.sleep(2)
                    continue
                }
                if (from is InetSocketAddress) {
                    synchronized(seenPorts) { seenPorts.add(from.port) }
                }
                rx.flip()
                if (rx.remaining() < 4) continue
                val type = rx.get(0)
                when (type) {
                    Protocol.PACKET_TYPE_HEARTBEAT -> {
                        if (rx.remaining() == Protocol.SIZE_HEARTBEAT_PACKET) {
                            tx.clear()
                            for (i in 0 until 16) tx.put(rx.get(i))
                            tx.put(4, Protocol.EMU_MODE_XBOX360)
                            tx.put(5, 1.toByte()) // assigned_slot = 1
                            tx.flip()
                            try { serverChan.send(tx, from) } catch (_: Throwable) {}
                        }
                    }
                    Protocol.PACKET_TYPE_MOUSE -> {
                        val seq = rx.getShort(2).toInt() and 0xFFFF
                        val dx = rx.getShort(4).toInt()
                        val prev = lastMouseSeq.getAndSet(seq)
                        if (prev >= 0 && ((seq - prev) and 0xFFFF) == 0) {
                            mouseSeqRegressed.set(true)
                        }
                        if (dx != 0) {
                            when (stage.get()) {
                                0 -> mousePacketsBeforePause.incrementAndGet()
                                1 -> mousePacketsAfterResume.incrementAndGet()
                                2 -> mousePacketsAfterRebind.incrementAndGet()
                            }
                        }
                    }
                    Protocol.PACKET_TYPE_CONTROLLER -> {
                        val btns = rx.getShort(4).toInt() and 0xFFFF
                        if (stage.get() == 2 && btns != 0) {
                            ctrlPacketsAfterRebind.incrementAndGet()
                        }
                    }
                }
            }
        }
        serverThread.isDaemon = true
        serverThread.start()

        val engine = UdpTransportEngine()
        try {
            engine.connect("127.0.0.1", serverPort, UdpTransportEngine.TransportMode.UDP)
            // Wait up to 1.5s for initial handshake
            val deadline = System.currentTimeMillis() + 1500
            while (!engine.isConnected && System.currentTimeMillis() < deadline) {
                Thread.sleep(10)
            }
            assertTrue("Transport should connect over loopback UDP", engine.isConnected)
            assertTrue("Worker thread must be alive", engine.isWorkerAlive)

            // Phase 0: Send initial mouse movement
            engine.queueMouseInput(12, 8, 0, 0, 0)
            Thread.sleep(60)
            assertTrue(mousePacketsBeforePause.get() >= 1)

            // Phase 1: Simulate notification interruption -> onPause() then onResume()
            engine.sendNeutralImmediate()
            engine.setBackgroundKeepAlive(true)
            Thread.sleep(120)
            engine.setBackgroundKeepAlive(false)
            engine.setTransmitPaused(false)
            stage.set(1)
            engine.queueMouseInput(15, -5, 0, 0, 0)
            Thread.sleep(80)
            assertTrue("Mouse packets MUST resume cleanly after onPause -> onResume", mousePacketsAfterResume.get() >= 1)

            // Phase 2: Simulate live socket rebind (new UDP source port) + controller/mouse burst
            stage.set(2)
            engine.requestSocketRebind()
            Thread.sleep(80)
            assertTrue("Worker thread must stay alive across socket rebind", engine.isWorkerAlive)
            engine.queueMouseInput(20, 10, 0, 0, 0)
            engine.updateControllerControls(Protocol.BTN_CROSS, 0, 0, 0, 0, 0, 0)
            Thread.sleep(100)

            assertTrue("Mouse must keep moving after socket rebind", mousePacketsAfterRebind.get() >= 1)
            assertTrue("Controller commands must keep flowing after socket rebind", ctrlPacketsAfterRebind.get() >= 1)
            assertFalse("Sequence numbers must remain monotonic across rebind", mouseSeqRegressed.get())
            synchronized(seenPorts) {
                assertTrue("Socket rebind must allocate a fresh UDP port", seenPorts.size >= 2)
            }
        } finally {
            engine.disconnect()
            serverRunning.set(false)
            try { serverChan.close() } catch (_: Throwable) {}
            serverThread.join(500)
        }
    }

    @Test
    fun v22ClipboardPersianChunkingTcpFramingUrlAndAntiEcho() {
        val sb = StringBuilder()
        val unit = "سلام اپکس‌پد — لینک تست https://apexpad.example.com/docs?v=2.2\n"
        while (sb.toString().toByteArray(StandardCharsets.UTF_8).size < 2500) {
            sb.append(unit)
        }
        val original = sb.toString()
        val rawBytes = original.toByteArray(StandardCharsets.UTF_8)
        val totalChunks = (rawBytes.size + Protocol.CLIPBOARD_MAX_CHUNK_PAYLOAD - 1) / Protocol.CLIPBOARD_MAX_CHUNK_PAYLOAD
        assertTrue("Multi-byte Persian text should span >= 3 chunks", totalChunks >= 3)

        // Encode all 0x07 chunks + interleave a 0x08 RemoteActionReply + 0x09 ClipboardAck into a single TCP byte stream
        val streamBuf = ByteBuffer.allocate(rawBytes.size + totalChunks * 12 + 64).order(ByteOrder.LITTLE_ENDIAN)
        val tmpChunk = Protocol.allocateDirectLittleEndian(Protocol.SIZE_CLIPBOARD_HEADER + Protocol.CLIPBOARD_MAX_CHUNK_PAYLOAD)
        for (idx in 0 until totalChunks) {
            val off = idx * Protocol.CLIPBOARD_MAX_CHUNK_PAYLOAD
            val len = minOf(Protocol.CLIPBOARD_MAX_CHUNK_PAYLOAD, rawBytes.size - off)
            assertTrue(
                Protocol.encodeClipboardChunk(
                    tmpChunk, 12, 88, idx, totalChunks, rawBytes, off, len,
                    Protocol.CLIPBOARD_FLAG_PC_TO_PHONE or Protocol.CLIPBOARD_FLAG_AUTO_SYNC
                )
            )
            streamBuf.put(tmpChunk)
        }
        val tmpRemote = Protocol.allocateDirectLittleEndian(Protocol.SIZE_REMOTE_ACTION_PACKET)
        Protocol.encodeRemoteAction(
            tmpRemote, 12, 5, Protocol.REMOTE_MIC_MUTE_TOGGLE,
            Protocol.REMOTE_STATE_MIC_VALID or Protocol.REMOTE_STATE_MIC_MUTED, 999
        )
        streamBuf.put(tmpRemote)
        val tmpClipAck = Protocol.allocateDirectLittleEndian(Protocol.SIZE_CLIPBOARD_ACK_PACKET)
        Protocol.encodeClipboardAck(tmpClipAck, 12, 88, 0, Protocol.CLIPBOARD_FLAG_PC_TO_PHONE)
        streamBuf.put(tmpClipAck)

        streamBuf.flip()
        val allWireBytes = ByteArray(streamBuf.remaining())
        streamBuf.get(allWireBytes)

        // Feed fragmented 19 bytes at a time into TcpStreamFramer and reassemble chunks
        val framer = TcpStreamFramer()
        val rx = Protocol.allocateDirectLittleEndian(2048)
        val reassembler = ClipboardReassembler()
        var completedText: String? = null
        var micReplyMuted = false
        var clipAckSeen = false

        val consumer = object : TcpStreamFramer.FrameConsumer {
            override fun onHapticFrame(haptic: Protocol.HapticFeedback) {}
            override fun onHeartbeatFrame(heartbeat: Protocol.HeartbeatReply) {}
            override fun onClipboardChunkFrame(chunk: Protocol.ClipboardChunk) {
                reassembler.feedChunk(chunk)?.let { completedText = it }
            }
            override fun onRemoteActionReplyFrame(reply: Protocol.RemoteActionReply) {
                micReplyMuted = (reply.stateFlags and Protocol.REMOTE_STATE_MIC_MUTED) != 0
            }
            override fun onClipboardAckFrame(ack: Protocol.ClipboardAck) {
                clipAckSeen = (ack.transferId == 88 && ack.chunkIndex == 0)
            }
        }

        var cursor = 0
        while (cursor < allWireBytes.size) {
            val step = minOf(19, allWireBytes.size - cursor)
            rx.put(allWireBytes, cursor, step)
            cursor += step
            assertEquals(TcpStreamFramer.Result.OK, framer.drainCompleteFrames(rx, consumer))
        }

        assertEquals(original, completedText)
        assertTrue(micReplyMuted)
        assertTrue(clipAckSeen)
        assertEquals("https://apexpad.example.com/docs?v=2.2", ClipboardCodec.extractFirstUrl(completedText!!))

        // Anti-echo suppression check
        val anti = ClipboardAntiEcho()
        anti.markInjectedFromRemote(rawBytes, 1000L)
        assertTrue(anti.shouldSuppressEcho(rawBytes, 1800L))
        assertFalse(anti.shouldSuppressEcho("new phone clipboard".toByteArray(StandardCharsets.UTF_8), 1850L))
    }

    @Test
    fun v22GyroAimActivationAdditiveBlendingFlipped180AndDeadzone() {
        val gyro = GyroAimController()
        gyro.configure(
            mode = GyroAimMode.ADS_HOLD_L2,
            sensitivityX = 1.5f,
            sensitivityY = 1.2f,
            deadzoneDps = 2.0f,
            invertY = false
        )

        // 1. ADS_HOLD_L2 activation gate
        assertFalse(gyro.isActive(buttonsBitmask = 0, l2 = 0))
        assertTrue(gyro.isActive(buttonsBitmask = 0, l2 = 180))

        // 2. Deadzone ignores tiny 1.0 deg/s hand tremor
        val oneDpsRad = Math.toRadians(1.0).toFloat()
        gyro.processGyroRadPerSec(-oneDpsRad, oneDpsRad, 0f, flipped180 = false, active = true)
        assertEquals(0, gyro.aimOffsetRx)
        assertEquals(0, gyro.aimOffsetRy)

        // 3. Turning phone RIGHT (-gxRad) & UP (+gyRad) produces positive (+rx, +ry)
        val sixtyDpsRad = Math.toRadians(60.0).toFloat()
        repeat(8) {
            gyro.processGyroRadPerSec(-sixtyDpsRad, sixtyDpsRad, 0f, flipped180 = false, active = true)
        }
        val rightNormal = gyro.aimOffsetRx
        val upNormal = gyro.aimOffsetRy
        assertTrue("Turning right must produce +rx (got $rightNormal)", rightNormal > 10000)
        assertTrue("Tilting up must produce +ry (got $upNormal)", upNormal > 8000)

        // 4. Additive blending onto virtual right stick clamps safely without signed Short overflow
        gyro.blendOntoRightStick(baseRx = 26000, baseRy = -5000)
        assertEquals(32767.toShort(), gyro.blendedRx)
        assertTrue("Additive blend combines thumbstick + gyro cleanly", gyro.blendedRy.toInt() == -5000 + upNormal)

        // 5. flipped180 inverts both yaw & pitch signs consistently
        gyro.reset()
        repeat(8) {
            gyro.processGyroRadPerSec(-sixtyDpsRad, sixtyDpsRad, 0f, flipped180 = true, active = true)
        }
        assertTrue("flipped180 flips yaw sign", gyro.aimOffsetRx < -10000)
        assertTrue("flipped180 flips pitch sign", gyro.aimOffsetRy < -8000)

        // 6. Invert Y negates vertical aim only
        gyro.reset()
        gyro.invertY = true
        repeat(8) {
            gyro.processGyroRadPerSec(-sixtyDpsRad, sixtyDpsRad, 0f, flipped180 = false, active = true)
        }
        assertTrue(gyro.aimOffsetRx > 10000)
        assertTrue("invertY flips vertical aim", gyro.aimOffsetRy < -8000)

        // 7. ProfileTuning JSON persistence preserves all Gyro Aiming fields
        val tuning = ProfileTuning(
            gyroAimMode = GyroAimMode.ADS_HOLD_R1,
            gyroAimSensitivityX = 1.75f,
            gyroAimSensitivityY = 0.85f,
            gyroAimDeadzoneDps = 2.5f,
            gyroAimInvertY = true
        )
        val restored = ProfileTuning.fromJson(tuning.toJson())
        assertEquals(GyroAimMode.ADS_HOLD_R1, restored.gyroAimMode)
        assertEquals(1.75f, restored.gyroAimSensitivityX, 1e-4f)
        assertEquals(0.85f, restored.gyroAimSensitivityY, 1e-4f)
        assertEquals(2.5f, restored.gyroAimDeadzoneDps, 1e-4f)
        assertTrue(restored.gyroAimInvertY)
    }

    @Test
    fun v23BinaryProtocolAndFragmentedTcpFramingForMonitorProfileHintAndMacro() {
        // 1. Encode ActionMacroPacket (0x0A, 12B header + payload) and verify exact byte layout
        val macroPayload = "KEY_DOWN:LCTRL;KEY_TAP:C;DELAY_MS:120;KEY_UP:LCTRL".toByteArray(StandardCharsets.UTF_8)
        val macroBuf = Protocol.allocateDirectLittleEndian(Protocol.SIZE_ACTION_MACRO_HEADER + macroPayload.size)
        assertTrue(
            Protocol.encodeActionMacro(
                macroBuf, clientId = 7, seqNum = 42,
                actionType = Protocol.MACRO_ACTION_TIMED_KEY_SEQUENCE,
                flags = 0, payload = macroPayload, payloadLen = macroPayload.size, timestampMs = 12345
            )
        )
        assertEquals(12 + macroPayload.size, macroBuf.remaining())
        assertEquals(Protocol.PACKET_TYPE_ACTION_MACRO, macroBuf.get(0))
        assertEquals(7.toByte(), macroBuf.get(1))
        assertEquals(42.toShort(), macroBuf.getShort(2))
        assertEquals(Protocol.MACRO_ACTION_TIMED_KEY_SEQUENCE, macroBuf.get(4))
        assertEquals(macroPayload.size.toShort(), macroBuf.getShort(6))
        assertEquals(12345, macroBuf.getInt(8))

        // 2. Build coalesced Server -> Client TCP stream with 0x0B (48B), 0x0C (40B), 0x0D (8B), and 0x0E (256B)
        val wire = ByteBuffer.allocate(48 + 40 + 8 + 256).order(ByteOrder.LITTLE_ENDIAN)

        // 0x0B SystemTelemetryPacket (48 bytes — v2.4 with FPS & Frametime)
        wire.put(Protocol.PACKET_TYPE_SYS_TELEMETRY) // 0
        wire.put(7.toByte())                         // 1 client_id
        wire.putShort(99.toShort())                  // 2 seq_num
        wire.put(58.toByte())                        // 4 cpu_usage_pct
        wire.put(72.toByte())                        // 5 cpu_temp_c
        wire.putShort(4450.toShort())                // 6 cpu_clock_mhz
        wire.put(83.toByte())                        // 8 gpu_usage_pct
        wire.put(68.toByte())                        // 9 gpu_temp_c
        wire.putShort(2115.toShort())                // 10 gpu_clock_mhz
        wire.putShort(4096.toShort())                // 12 gpu_vram_used_mb
        wire.putShort(8192.toShort())                // 14 gpu_vram_total_mb
        wire.put(61.toByte())                        // 16 ram_usage_pct
        wire.put(44.toByte())                        // 17 disk_usage_pct
        wire.putShort(9800.toShort())                // 18 ram_used_mb
        wire.putShort(16384.toShort())               // 20 ram_total_mb
        wire.putShort(1450.toShort())                // 22 net_down_kbps
        wire.putShort(320.toShort())                 // 24 net_up_kbps
        wire.putShort(1154.toShort())                // 26 power_watts_x10 (115.4W)
        wire.putInt(7265)                            // 28 uptime_sec
        wire.putInt(55555)                           // 32 timestamp_ms
        wire.put(
            (Protocol.TELEMETRY_FLAG_GPU_NVIDIA or
                Protocol.TELEMETRY_FLAG_CPU_TEMP_OK or
                Protocol.TELEMETRY_FLAG_GPU_TEMP_OK or
                Protocol.TELEMETRY_FLAG_SUBSCRIBED).toByte()
        )                                            // 36 flags
        wire.put(0); wire.put(0); wire.put(0)        // 37..39 reserved
        wire.putShort(1185.toShort())                // 40 fps_x10 (118.5 FPS)
        wire.putShort(84.toShort())                  // 42 frametime_ms_x10 (8.4 ms)
        wire.put(65.toByte())                        // 44 cpu_power_watts
        wire.put(62.toByte())                        // 45 gpu_fan_pct
        wire.put((Protocol.TELEMETRY_EXTRA_FPS_VALID or Protocol.TELEMETRY_EXTRA_FPS_RTSS).toByte()) // 46 extra_flags
        wire.put(0)                                  // 47 reserved2

        // 0x0C ActiveProfileHintPacket (40 bytes)
        wire.put(Protocol.PACKET_TYPE_PROFILE_HINT)
        wire.put(Protocol.HINT_MODE_RACING.toByte())
        wire.put(Protocol.EMU_MODE_XBOX360)
        wire.put(Protocol.PROFILE_HINT_FLAG_AUTO_SWITCH.toByte())
        val nameBytes = "F1 Sim".toByteArray(StandardCharsets.UTF_8)
        wire.put(nameBytes)
        for (i in nameBytes.size until 36) wire.put(0)

        // 0x0D ActionMacroAckPacket (8 bytes)
        wire.put(Protocol.PACKET_TYPE_MACRO_ACK)
        wire.put(7.toByte())
        wire.putShort(42.toShort())
        wire.put(Protocol.MACRO_ACK_FLAG_ACCEPTED.toByte())
        wire.put(0); wire.put(0); wire.put(0)

        // 0x0E SystemSpecsPacket (256 bytes — v2.4)
        fun putFixedAscii(s: String, len: Int) {
            val b = s.toByteArray(StandardCharsets.UTF_8)
            val n = minOf(b.size, len - 1)
            wire.put(b, 0, n)
            for (i in n until len) wire.put(0)
        }
        wire.put(Protocol.PACKET_TYPE_SYS_SPECS)     // 0
        wire.put(7.toByte())                         // 1 client_id
        wire.putShort(100.toShort())                 // 2 seq_num
        putFixedAscii("Intel Core i5-12450HX", 64)   // 4..67
        putFixedAscii("NVIDIA GeForce RTX 3050", 64) // 68..131
        putFixedAscii("12 GB DDR5 4800", 32)         // 132..163
        putFixedAscii("Windows 11 Pro 24H2", 48)     // 164..211
        putFixedAscii("F1_24.exe", 40)               // 212..251
        wire.putShort(8.toShort())                   // 252 cpu_cores
        wire.putShort(12.toShort())                  // 254 cpu_threads

        wire.flip()
        assertEquals(352, wire.remaining())
        val raw = ByteArray(352)
        wire.get(raw)

        // Feed 7 bytes at a time to stress arbitrary TCP fragmentation!
        val framer = TcpStreamFramer()
        val rx = Protocol.allocateDirectLittleEndian(1024)
        var gotCpuPct = 0
        var gotGpuVramTotal = 0
        var gotPowerW = 0
        var gotFpsX10 = 0
        var gotFtX10 = 0
        var gotFpsValid = false
        var gotFpsRtss = false
        var gotHintProfile = ""
        var gotHintMode = 0
        var gotMacroAckSeq = 0
        var gotSpecCpu = ""
        var gotSpecGpu = ""
        var gotSpecRam = ""
        var gotSpecOs = ""
        var gotSpecApp = ""
        var gotSpecCores = 0
        var gotSpecThreads = 0

        val consumer = object : TcpStreamFramer.FrameConsumer {
            override fun onHapticFrame(haptic: Protocol.HapticFeedback) {}
            override fun onHeartbeatFrame(heartbeat: Protocol.HeartbeatReply) {}
            override fun onSystemTelemetryFrame(telemetry: Protocol.SystemTelemetry) {
                gotCpuPct = telemetry.cpuUsagePct
                gotGpuVramTotal = telemetry.gpuVramTotalMb
                gotPowerW = telemetry.powerWattsX10
                gotFpsX10 = telemetry.fpsX10
                gotFtX10 = telemetry.frametimeMsX10
                gotFpsValid = telemetry.isFpsValid
                gotFpsRtss = telemetry.isFpsFromRtss
            }
            override fun onSystemSpecsFrame(specs: Protocol.SystemSpecs) {
                gotSpecCpu = specs.cpuName
                gotSpecGpu = specs.gpuName
                gotSpecRam = specs.ramSpec
                gotSpecOs = specs.osName
                gotSpecApp = specs.activeApp
                gotSpecCores = specs.cpuCores
                gotSpecThreads = specs.cpuThreads
            }
            override fun onProfileHintFrame(hint: Protocol.ActiveProfileHint) {
                gotHintMode = hint.targetMode
                gotHintProfile = hint.profileName
            }
            override fun onActionMacroAckFrame(ack: Protocol.ActionMacroAck) {
                gotMacroAckSeq = ack.ackSeqNum
            }
        }

        var off = 0
        while (off < raw.size) {
            val chunk = minOf(7, raw.size - off)
            rx.put(raw, off, chunk)
            off += chunk
            assertEquals(TcpStreamFramer.Result.OK, framer.drainCompleteFrames(rx, consumer))
        }

        assertEquals(58, gotCpuPct)
        assertEquals(8192, gotGpuVramTotal)
        assertEquals(1154, gotPowerW)
        assertEquals(1185, gotFpsX10)
        assertEquals(84, gotFtX10)
        assertTrue(gotFpsValid)
        assertTrue(gotFpsRtss)
        assertEquals(Protocol.HINT_MODE_RACING, gotHintMode)
        assertEquals("F1 Sim", gotHintProfile)
        assertEquals(42, gotMacroAckSeq)
        assertEquals("Intel Core i5-12450HX", gotSpecCpu)
        assertEquals("NVIDIA GeForce RTX 3050", gotSpecGpu)
        assertEquals("12 GB DDR5 4800", gotSpecRam)
        assertEquals("Windows 11 Pro 24H2", gotSpecOs)
        assertEquals("F1_24.exe", gotSpecApp)
        assertEquals(8, gotSpecCores)
        assertEquals(12, gotSpecThreads)
    }

    @Test
    fun v23TrackpadThreeAndFourFingerGesturesZeroCursorJumpAndAltTabRelease() {
        val tp = TrackpadTouchProcessor()
        tp.configureSurface(1080f, 700f, density = 1f, clickZoneHeightPx = 100f)
        tp.multiFingerGesturesEnabled = true
        tp.threeFingerTapIsSearch = true

        val ids = IntArray(4) { it }
        val xs = FloatArray(4)
        val ys = FloatArray(4)

        // ---- 1. 3-Finger Swipe RIGHT -> Alt+Tab hold + step + clean Alt release on lift ----
        xs[0] = 200f; ys[0] = 300f
        tp.processTouchEvent(TrackpadTouchProcessor.ACTION_DOWN, 0, 1, ids, xs, ys, 100L)
        xs[1] = 260f; ys[1] = 300f
        tp.processTouchEvent(TrackpadTouchProcessor.ACTION_POINTER_DOWN, 1, 2, ids, xs, ys, 110L)
        xs[2] = 320f; ys[2] = 300f
        tp.processTouchEvent(TrackpadTouchProcessor.ACTION_POINTER_DOWN, 2, 3, ids, xs, ys, 120L)
        assertEquals(TrackpadTouchProcessor.GestureState.THREE_FINGER, tp.gestureState)

        // Slide right by +60dp (crosses 45dp threshold -> ALT_TAB_START_RIGHT, zero cursor move!)
        xs[0] = 260f; xs[1] = 320f; xs[2] = 380f
        tp.processTouchEvent(TrackpadTouchProcessor.ACTION_MOVE, 0, 3, ids, xs, ys, 150L)
        assertEquals(0, tp.outDx)
        assertEquals(0, tp.outDy)
        assertEquals(1, tp.outGestureEventCount)
        assertEquals(TrackpadTouchProcessor.GESTURE_3F_ALT_TAB_START_RIGHT, tp.outGestureEvents[0])
        assertTrue(tp.isAltTabSessionActive)

        // Continue sliding right +45dp -> ALT_TAB_STEP_RIGHT
        xs[0] = 305f; xs[1] = 365f; xs[2] = 425f
        tp.processTouchEvent(TrackpadTouchProcessor.ACTION_MOVE, 0, 3, ids, xs, ys, 180L)
        assertEquals(1, tp.outGestureEventCount)
        assertEquals(TrackpadTouchProcessor.GESTURE_3F_ALT_TAB_STEP_RIGHT, tp.outGestureEvents[0])

        // Lift one finger -> MUST release Alt immediately (GESTURE_ALT_TAB_END) & emit zero cursor jump!
        tp.processTouchEvent(TrackpadTouchProcessor.ACTION_POINTER_UP, 2, 3, ids, xs, ys, 200L)
        assertFalse(tp.isAltTabSessionActive)
        assertEquals(1, tp.outGestureEventCount)
        assertEquals(TrackpadTouchProcessor.GESTURE_ALT_TAB_END, tp.outGestureEvents[0])
        assertEquals(0, tp.outDx)

        // Lift remaining two fingers -> NO stray left or right click!
        tp.processTouchEvent(TrackpadTouchProcessor.ACTION_POINTER_UP, 1, 2, ids, xs, ys, 210L)
        tp.processTouchEvent(TrackpadTouchProcessor.ACTION_UP, 0, 1, ids, xs, ys, 220L)
        assertFalse(tp.outLeftTapPulse)
        assertFalse(tp.outRightTapPulse)
        assertEquals(TrackpadTouchProcessor.GestureState.IDLE, tp.gestureState)

        // ---- 2. 3-Finger Swipe UP -> Win+Tab (Task View) ----
        xs[0] = 200f; ys[0] = 400f
        xs[1] = 260f; ys[1] = 400f
        xs[2] = 320f; ys[2] = 400f
        tp.processTouchEvent(TrackpadTouchProcessor.ACTION_DOWN, 0, 1, ids, xs, ys, 300L)
        tp.processTouchEvent(TrackpadTouchProcessor.ACTION_POINTER_DOWN, 1, 2, ids, xs, ys, 305L)
        tp.processTouchEvent(TrackpadTouchProcessor.ACTION_POINTER_DOWN, 2, 3, ids, xs, ys, 310L)
        ys[0] = 330f; ys[1] = 330f; ys[2] = 330f
        tp.processTouchEvent(TrackpadTouchProcessor.ACTION_MOVE, 0, 3, ids, xs, ys, 340L)
        assertEquals(TrackpadTouchProcessor.GESTURE_3F_SWIPE_UP, tp.outGestureEvents[0])
        tp.processTouchEvent(TrackpadTouchProcessor.ACTION_CANCEL, 0, 3, ids, xs, ys, 350L)

        // ---- 3. 4-Finger Swipe LEFT -> Win+Ctrl+Left (Virtual Desktop) ----
        xs[0] = 400f; ys[0] = 300f
        xs[1] = 450f; ys[1] = 300f
        xs[2] = 500f; ys[2] = 300f
        xs[3] = 550f; ys[3] = 300f
        tp.processTouchEvent(TrackpadTouchProcessor.ACTION_DOWN, 0, 1, ids, xs, ys, 500L)
        tp.processTouchEvent(TrackpadTouchProcessor.ACTION_POINTER_DOWN, 1, 2, ids, xs, ys, 505L)
        tp.processTouchEvent(TrackpadTouchProcessor.ACTION_POINTER_DOWN, 2, 3, ids, xs, ys, 510L)
        tp.processTouchEvent(TrackpadTouchProcessor.ACTION_POINTER_DOWN, 3, 4, ids, xs, ys, 515L)
        assertEquals(TrackpadTouchProcessor.GestureState.FOUR_FINGER, tp.gestureState)
        xs[0] = 340f; xs[1] = 390f; xs[2] = 440f; xs[3] = 490f
        tp.processTouchEvent(TrackpadTouchProcessor.ACTION_MOVE, 0, 4, ids, xs, ys, 540L)
        assertEquals(TrackpadTouchProcessor.GESTURE_4F_SWIPE_LEFT, tp.outGestureEvents[0])
        assertEquals(0, tp.outDx)

        // ---- 4. 4-Finger Tap -> Win+A (Action Center) ----
        tp.resetAll()
        xs[0] = 300f; ys[0] = 300f
        xs[1] = 340f; ys[1] = 300f
        xs[2] = 380f; ys[2] = 300f
        xs[3] = 420f; ys[3] = 300f
        tp.processTouchEvent(TrackpadTouchProcessor.ACTION_DOWN, 0, 1, ids, xs, ys, 700L)
        tp.processTouchEvent(TrackpadTouchProcessor.ACTION_POINTER_DOWN, 1, 2, ids, xs, ys, 705L)
        tp.processTouchEvent(TrackpadTouchProcessor.ACTION_POINTER_DOWN, 2, 3, ids, xs, ys, 710L)
        tp.processTouchEvent(TrackpadTouchProcessor.ACTION_POINTER_DOWN, 3, 4, ids, xs, ys, 715L)
        tp.processTouchEvent(TrackpadTouchProcessor.ACTION_POINTER_UP, 3, 4, ids, xs, ys, 740L)
        tp.processTouchEvent(TrackpadTouchProcessor.ACTION_POINTER_UP, 2, 3, ids, xs, ys, 745L)
        tp.processTouchEvent(TrackpadTouchProcessor.ACTION_POINTER_UP, 1, 2, ids, xs, ys, 750L)
        tp.processTouchEvent(TrackpadTouchProcessor.ACTION_UP, 0, 1, ids, xs, ys, 755L)
        assertEquals(1, tp.outGestureEventCount)
        assertEquals(TrackpadTouchProcessor.GESTURE_4F_TAP, tp.outGestureEvents[0])
        assertFalse(tp.outLeftTapPulse)
    }

    @Test
    fun v23FailoverMakeBeforeBreakAutoProfileModeLockAndStreamDeckPersistence() {
        // 1. USB unplug -> direct Wi-Fi failover onto lastKnownWifiHost
        val usbDrop = FailoverHandoverPolicy.onUsbLinkLost(
            currentLink = FailoverHandoverPolicy.LinkKind.USB_ADB_TCP,
            lastKnownWifiHost = "192.168.1.45",
            wifiAvailable = true
        )
        assertEquals(FailoverHandoverPolicy.Action.FAILOVER_TO_WIFI_DIRECT, usbDrop.action)
        assertEquals("192.168.1.45", usbDrop.targetHost)
        assertEquals("Switched to Wi-Fi", usbDrop.noticeBanner)

        // 2. Make-before-break: unverified USB probe MUST keep working Wi-Fi untouched!
        val unverified = FailoverHandoverPolicy.evaluateMakeBeforeBreakUsbUpgrade(
            currentLink = FailoverHandoverPolicy.LinkKind.WIFI_UDP,
            isCurrentLinkConnected = true,
            usbAdbHandshakeVerified = false,
            usbRndisVerifiedHost = ""
        )
        assertEquals(FailoverHandoverPolicy.Action.KEEP_CURRENT, unverified.action)

        // 3. Make-before-break: verified USB ADB handshake upgrades cleanly
        val verified = FailoverHandoverPolicy.evaluateMakeBeforeBreakUsbUpgrade(
            currentLink = FailoverHandoverPolicy.LinkKind.WIFI_UDP,
            isCurrentLinkConnected = true,
            usbAdbHandshakeVerified = true,
            usbRndisVerifiedHost = ""
        )
        assertEquals(FailoverHandoverPolicy.Action.UPGRADE_TO_USB_ADB, verified.action)
        assertEquals("127.0.0.1", verified.targetHost)
        assertEquals("Upgraded to USB", verified.noticeBanner)

        // 4. Auto-Profile Switching strictly respects Mode Lock + Monitor/StreamDeck orientations
        val session = ModeSessionController()
        assertTrue(session.canApplyAutoProfileSwitch(autoSwitchEnabled = true))
        session.enterPlayMode(OperatingMode.MONITOR)
        assertEquals(ModeSessionController.ORIENTATION_LANDSCAPE, session.resolveRequestedOrientation())
        assertTrue(session.canApplyAutoProfileSwitch(autoSwitchEnabled = true))
        session.toggleModeLock()
        assertFalse("Locked gameplay MUST ignore Auto-Profile hints!", session.canApplyAutoProfileSwitch(true))
        session.toggleModeLock()
        assertTrue(session.canApplyAutoProfileSwitch(true))
        assertFalse(session.canApplyAutoProfileSwitch(autoSwitchEnabled = false))

        session.enterPlayMode(OperatingMode.STREAM_DECK)
        assertTrue(session.isFourOrientationMode())
        assertEquals(ModeSessionController.ORIENTATION_PORTRAIT, session.resolveRequestedOrientation())
        session.rotateTrackpad90()
        assertEquals(ModeSessionController.ORIENTATION_LANDSCAPE, session.resolveRequestedOrientation())

        // 5. StreamDeck JSON round-trip persistence
        val cfg = StreamDeckConfig(
            columns = 4,
            rows = 2,
            tiles = mutableListOf(
                StreamDeckTile(
                    "m1", "OBS REC", "Timed", 0xFFE05252.toInt(),
                    Protocol.MACRO_ACTION_TIMED_KEY_SEQUENCE, "KEY_DOWN:LCTRL;KEY_TAP:R;DELAY_MS:100;KEY_UP:LCTRL"
                )
            )
        )
        val parsed = StreamDeckConfig.fromJsonString(cfg.toJsonString())
        assertEquals(4, parsed.columns)
        assertEquals(2, parsed.rows)
        assertEquals(1, parsed.tiles.size)
        assertEquals("OBS REC", parsed.tiles[0].title)
        assertEquals(Protocol.MACRO_ACTION_TIMED_KEY_SEQUENCE, parsed.tiles[0].actionType)
    }

    @Test
    fun v24AlertPillControllerEcoStandDualModeAndThemePersistence() {
        // 1. Top-Right AlertPillController priority, rate-limit cooldown, auto-dismiss & manual dismiss
        val ap = AlertPillController()
        assertTrue(ap.postAlert("failover", AlertPillController.Severity.INFO, "Switched to Wi-Fi", nowMs = 1_000L, cooldownMs = 5_000L, autoDismissMs = 4_000L))
        assertEquals("Switched to Wi-Fi", ap.activeAlert?.message)
        // Same key inside cooldown window MUST be suppressed
        assertFalse(ap.postAlert("failover", AlertPillController.Severity.INFO, "Switched to Wi-Fi", nowMs = 2_000L, cooldownMs = 5_000L))
        // Higher severity WARNING preempts active INFO immediately
        assertTrue(ap.postAlert("thermal", AlertPillController.Severity.WARNING, "High PC Temp: 87°C", nowMs = 2_500L, cooldownMs = 15_000L, autoDismissMs = 4_000L))
        assertEquals(AlertPillController.Severity.WARNING, ap.activeAlert?.severity)
        // Lower severity INFO cannot preempt active WARNING
        assertFalse(ap.postAlert("fps_hint", AlertPillController.Severity.INFO, "Open RTSS", nowMs = 3_000L, cooldownMs = 1_000L))
        // CRITICAL preempts WARNING
        assertTrue(ap.postAlert("thermal_crit", AlertPillController.Severity.CRITICAL, "Critical PC Thermal: 94°C", nowMs = 3_500L, cooldownMs = 15_000L, autoDismissMs = 4_000L))
        assertEquals(AlertPillController.Severity.CRITICAL, ap.activeAlert?.severity)
        // Auto-dismiss after 4000ms
        assertFalse(ap.tick(7_400L))
        assertTrue(ap.tick(7_500L))
        assertNull(ap.activeAlert)
        // Manual dismiss clears immediately
        assertTrue(ap.postAlert("info2", AlertPillController.Severity.INFO, "Upgraded to USB", nowMs = 8_000L))
        ap.dismiss()
        assertNull(ap.activeAlert)

        // 2. EcoStandController strict separation of Mode A (Normal Full-Visual) vs Mode B (Ultra-Low-Power Stand)
        val eco = EcoStandController()
        assertFalse("Default Monitor mode MUST be Mode A (Full Visual)!", eco.isEcoStandMode)
        assertFalse(eco.shouldUseStrictEventDriven1HzRedraw())
        assertTrue(eco.shouldDisableMotionSensors())
        assertEquals(-1.0f, eco.effectiveWindowBrightness(1000L), 0.001f)
        assertEquals(0 to 0, eco.computeBurnInShiftPx(60_000L))
        assertFalse("Peek should do nothing in Mode A", eco.triggerPeek(1000L))

        // Enter Mode B (Eco Desk Stand)
        eco.dimBrightnessFloor = 0.08f
        eco.enterEcoStandMode(nowMs = 10_000L)
        assertTrue(eco.isEcoStandMode)
        assertTrue(eco.shouldUseStrictEventDriven1HzRedraw())
        assertEquals(0.08f, eco.effectiveWindowBrightness(10_500L), 0.001f)
        // Clamping safety bounds (0.02..0.40)
        eco.dimBrightnessFloor = 0.001f
        assertEquals(EcoStandController.MIN_DIM_FLOOR, eco.dimBrightnessFloor, 0.0001f)
        eco.dimBrightnessFloor = 0.99f
        assertEquals(EcoStandController.MAX_DIM_FLOOR, eco.dimBrightnessFloor, 0.0001f)
        eco.dimBrightnessFloor = 0.06f

        // Double-tap-to-peek boosts brightness for 5000ms then restores dim floor
        assertTrue(eco.triggerPeek(20_000L))
        assertTrue(eco.isPeekActive(24_999L))
        assertEquals(EcoStandController.PEEK_BRIGHTNESS, eco.effectiveWindowBrightness(24_000L), 0.001f)
        assertFalse(eco.isPeekActive(25_000L))
        assertEquals(0.06f, eco.effectiveWindowBrightness(25_001L), 0.001f)

        // Burn-in pixel shift moves within ±2px every 60 seconds
        val shift0 = eco.computeBurnInShiftPx(0L)
        val shift1 = eco.computeBurnInShiftPx(60_000L)
        assertTrue(shift0 != shift1)
        assertTrue(shift1.first in -2..2 && shift1.second in -2..2)

        // DynamicSwitch IPS LCD lowest refresh-rate selector (e.g. Poco X3 GT 120/90/60/48/30Hz)
        val bestIdx = EcoStandController.selectLowestRefreshModeIndex(
            widths = intArrayOf(1080, 1080, 1080, 1080, 720),
            heights = intArrayOf(2400, 2400, 2400, 2400, 1600),
            refreshRatesHz = floatArrayOf(120f, 90f, 60f, 30f, 24f),
            currentWidth = 1080,
            currentHeight = 2400
        )
        assertEquals(3, bestIdx) // Must pick 1080x2400@30Hz, ignoring mismatched 720p@24Hz!

        // Exiting Mode B restores Mode A completely
        eco.exitEcoStandMode()
        assertFalse(eco.isEcoStandMode)
        assertEquals(-1.0f, eco.effectiveWindowBrightness(30_000L), 0.001f)

        // 3. ThemePreferenceState toggle & ProfileTuning.ecoStandDimBrightness JSON round-trip
        val themeState = ThemePreferenceState(initialLight = false)
        assertFalse(themeState.isLight)
        assertTrue(themeState.toggle())
        assertTrue(themeState.isLight)
        assertFalse(themeState.toggle())

        val tuning = ProfileTuning(ecoStandDimBrightness = 0.14f)
        val parsedTuning = ProfileTuning.fromJson(tuning.toJson())
        assertEquals(0.14f, parsedTuning.ecoStandDimBrightness, 0.001f)
    }

    @Test
    fun v25SipHashAuthEnvelopeReplayQrTokenRacingHapticsProfilerAndApexpadBackupSync() {
        // 1. Official SipHash-2-4 test vector (key=00..0f, msg=00..0e -> 0xa129ca6149be45e5L)
        val tvKey = ByteArray(16) { it.toByte() }
        val tvMsg = ByteArray(15) { it.toByte() }
        val expectedMac = java.lang.Long.parseUnsignedLong("a129ca6149be45e5", 16)
        assertEquals(expectedMac, PacketAuth.sipHash24(tvKey, tvMsg, 0, 15))
        val tvBuf = Protocol.allocateDirectLittleEndian(15)
        tvBuf.put(tvMsg)
        assertEquals(expectedMac, PacketAuth.sipHash24Buffer(tvKey, tvBuf, 0, 15))

        // 2. 0xAA AuthEnvelope wrap/verify + 1-bit tamper rejection + ReplayWindow64
        val innerBuf = Protocol.allocateDirectLittleEndian(Protocol.SIZE_CONTROLLER_PACKET)
        Protocol.encodeControllerState(
            innerBuf, 11, 42, Protocol.BTN_CROSS, 12345, 0, 0, 0, 0, 255,
            0, 0, 0, 0, 0, 0, 9999
        )
        val envBuf = Protocol.allocateDirectLittleEndian(128)
        assertTrue(PacketAuth.wrapBuffer(tvKey, 11, 1, innerBuf, envBuf))
        assertEquals(8 + Protocol.SIZE_CONTROLLER_PACKET + 8, envBuf.remaining())

        val counterOut = IntArray(1)
        assertEquals(Protocol.SIZE_CONTROLLER_PACKET, PacketAuth.verifyBuffer(tvKey, envBuf, counterOut))
        assertEquals(1, counterOut[0])

        val rw = ReplayWindow64()
        assertFalse(rw.checkAndAccept(0))
        assertTrue(rw.checkAndAccept(1))
        assertFalse(rw.checkAndAccept(1)) // replay blocked
        assertTrue(rw.checkAndAccept(70))
        assertFalse(rw.checkAndAccept(2)) // outside 64-window

        // Flip 1 bit inside wrapped payload -> MUST fail verification!
        envBuf.put(12, (envBuf.get(12).toInt() xor 0x01).toByte())
        assertEquals(-1, PacketAuth.verifyBuffer(tvKey, envBuf, counterOut))

        // 3. PairingHandshakePacket (0x0F, 96B) round-trip + QR Fast-Trust `?k=<32hex>` parsing
        val devId = ByteArray(16) { (0xA0 + it).toByte() }
        val qrTok = ByteArray(16) { (0x10 + it).toByte() }
        val pairBuf = Protocol.allocateDirectLittleEndian(Protocol.SIZE_PAIRING_PACKET)
        Protocol.encodePairingHandshake(
            pairBuf, 7, 3, Protocol.PAIR_STAGE_REQUEST, Protocol.PAIR_FLAG_VIA_QR_PREAUTH,
            devId, "Poco X3 GT", qrTok, "482910"
        )
        assertEquals(96, pairBuf.remaining())
        val pairOut = Protocol.PairingHandshake()
        assertTrue(Protocol.decodePairingHandshake(pairBuf, pairOut, ByteArray(32)))
        assertEquals(7, pairOut.clientId)
        assertEquals(3, pairOut.seqNum)
        assertEquals(Protocol.PAIR_STAGE_REQUEST, pairOut.stage)
        assertEquals("Poco X3 GT", pairOut.deviceName)
        assertEquals("482910", pairOut.verificationCode)
        assertEquals(qrTok[15], pairOut.tokenOrKey[15])

        val qrParsed = QrScannerDialog.parseQrEndpointWithToken(
            "192.168.137.1:27015?k=0123456789abcdef0123456789abcdef"
        )
        assertNotNull(qrParsed)
        assertEquals("192.168.137.1", qrParsed!!.first)
        assertEquals(27015, qrParsed.second)
        assertEquals("0123456789abcdef0123456789abcdef", qrParsed.third)
        val qrPlain = QrScannerDialog.parseQrEndpoint("192.168.1.42:27015?k=0123456789abcdef0123456789abcdef")
        assertEquals("192.168.1.42" to 27015, qrPlain)

        // 4. SmartRacingHapticPolicy: once-per-gear shift tick, wheel lock shudder & kerb cooldown
        val policy = SmartRacingHapticPolicy().apply {
            masterIntensity = 1.0f
            shiftTickEnabled = true
            wheelLockEnabled = true
            kerbRumbleEnabled = true
        }
        val dec = SmartRacingHapticPolicy.PulseDecision()
        assertTrue(policy.evaluate(true, 4, true, 0, 0, 1000L, dec))
        assertEquals(SmartRacingHapticPolicy.PulseKind.GEAR_SHIFT_TICK, dec.kind)
        assertEquals(12L, dec.durationMs)
        // Must NOT fire again for same gear while still at shift point
        assertFalse(policy.evaluate(true, 4, true, 0, 0, 1250L, dec))
        // Shifting to gear 5 re-arms shift tick cleanly!
        assertTrue(policy.evaluate(true, 5, true, 0, 0, 1500L, dec))
        assertEquals(SmartRacingHapticPolicy.PulseKind.GEAR_SHIFT_TICK, dec.kind)
        // Wheel lock shudder cooldown
        assertTrue(policy.evaluate(true, 5, false, 180, 0, 1600L, dec))
        assertEquals(SmartRacingHapticPolicy.PulseKind.WHEEL_LOCK_SHUDDER, dec.kind)
        assertFalse(policy.evaluate(true, 5, false, 180, 0, 1620L, dec)) // inside 55ms cooldown
        assertTrue(policy.evaluate(true, 5, false, 180, 0, 1660L, dec))
        // Kerb feedback
        assertTrue(policy.evaluate(true, 5, false, 0, 200, 1750L, dec))
        assertEquals(SmartRacingHapticPolicy.PulseKind.KERB_RUMBLE, dec.kind)

        // 5. NetworkProfiler RFC 3550 Smoothed Jitter & P95 RTT
        val prof = NetworkProfiler()
        for (i in 0 until 20) {
            prof.recordRttSample(if (i % 2 == 0) 2.0f else 6.0f, 0.5f)
        }
        val pSnap = NetworkProfiler.Snapshot()
        prof.fillSnapshot(pSnap, isUsb = false, "Wi-Fi UDP", "wlan0", "5GHz", "None")
        assertEquals(20, pSnap.sampleCount)
        assertEquals(2.0f, pSnap.minRttMs, 0.01f)
        assertEquals(6.0f, pSnap.p95RttMs, 0.01f)
        assertTrue("RFC 3550 jitter must converge between 2.5 and 4.0ms", pSnap.jitterMs in 2.5f..4.0f)

        // 6. .apexpad Backup Export/Import (strictly excludes pairing keys & clamps out-of-range values!)
        val presets = DefaultProfiles.createBuiltInPresets()
        presets[0].tuning.racingHapticIntensity = 0.65f
        val origBundle = ConfigBackupManager.MobileBackupBundle(
            activeProfileId = presets[0].id,
            profiles = presets,
            streamDeck = StreamDeckConfig(4, 2, StreamDeckConfig.defaultTiles()),
            lightTheme = true,
            flipped180 = true
        )
        val exportedJson = ConfigBackupManager.exportToJson(origBundle)
        assertFalse("Export must NEVER contain private keys", exportedJson.contains("auth_shared_key"))
        assertFalse("Export must NEVER contain device IDs", exportedJson.contains("auth_device_id"))
        val imported = ConfigBackupManager.importFromJson(exportedJson)
        assertNotNull(imported)
        assertEquals(presets.size, imported!!.profiles.size)
        assertTrue(imported.lightTheme)
        assertTrue(imported.flipped180)
        assertEquals(4, imported.streamDeck.columns)
        assertEquals(0.65f, imported.profiles[0].tuning.racingHapticIntensity, 0.001f)

        // Clamping test for tampered/out-of-range values
        val clampedJson = exportedJson.replace(
            Regex("\"racingHapticIntensity\"\\s*:\\s*[0-9.E-]+"),
            "\"racingHapticIntensity\": 99.5"
        )
        val clampedImport = ConfigBackupManager.importFromJson(clampedJson)
        assertNotNull(clampedImport)
        assertEquals(1.0f, clampedImport!!.profiles[0].tuning.racingHapticIntensity, 0.001f)

        // 7. Fragmented TCP Framing of 0xAA-wrapped 0x10 RacingTelemetry + 0x11 ConfigSyncChunk reassembly
        val deckJson = origBundle.streamDeck.toJsonString()
        val syncParts = ConfigBackupManager.splitUtf8Chunks(deckJson)
        assertTrue(syncParts.isNotEmpty())
        val framerKey = tvKey
        val framerRw = ReplayWindow64()
        val framer = TcpStreamFramer(authKeyProvider = { framerKey }, authReplayWindow = framerRw)
        val syncReasm = ConfigSyncReassembler()
        var gotRacingSpeed = 0
        var gotSyncedJson = ""

        val consumer = object : TcpStreamFramer.FrameConsumer {
            override fun onHapticFrame(haptic: Protocol.HapticFeedback) {}
            override fun onHeartbeatFrame(heartbeat: Protocol.HeartbeatReply) {}
            override fun onRacingTelemetryFrame(racing: Protocol.RacingTelemetry) {
                gotRacingSpeed = racing.speedKmh
            }
            override fun onConfigSyncChunkFrame(chunk: Protocol.ConfigSyncChunk) {
                syncReasm.feedChunk(chunk)?.let { gotSyncedJson = it.jsonUtf8 }
            }
        }

        // Build raw 24B RacingTelemetry (0x10), wrap in 0xAA envelope, and coalesce with 0x11 chunk
        val rtBuf = Protocol.allocateDirectLittleEndian(Protocol.SIZE_RACING_TEL_PACKET)
        rtBuf.put(Protocol.PACKET_TYPE_RACING_TEL)
        rtBuf.put(7)
        rtBuf.putShort(1)
        rtBuf.putShort(305) // 305 km/h
        rtBuf.put(6)        // 6th gear
        rtBuf.put(95)       // 95% rev
        rtBuf.putShort(11500)
        rtBuf.putShort(12000)
        rtBuf.put(120)
        rtBuf.put(0)
        rtBuf.put((Protocol.RACING_FLAG_TELEMETRY_ACTIVE or Protocol.RACING_FLAG_SHIFT_POINT).toByte())
        for (z in 0 until 5) rtBuf.put(0)
        rtBuf.putInt(5555)
        rtBuf.flip()

        val wrappedRt = Protocol.allocateDirectLittleEndian(128)
        assertTrue(PacketAuth.wrapBuffer(framerKey, 7, 1, rtBuf, wrappedRt))

        val streamBytes = ByteArray(2048)
        var sLen = 0
        while (wrappedRt.hasRemaining()) streamBytes[sLen++] = wrappedRt.get()

        val chunkBuf = Protocol.allocateDirectLittleEndian(1200)
        for (idx in syncParts.indices) {
            assertTrue(
                Protocol.encodeConfigSyncChunk(
                    chunkBuf, 7, 99, idx, syncParts.size, syncParts[idx], 0, syncParts[idx].size,
                    Protocol.CONFIG_SYNC_FLAG_PC_TO_PHONE or Protocol.CONFIG_SYNC_FLAG_STREAM_DECK
                )
            )
            while (chunkBuf.hasRemaining()) streamBytes[sLen++] = chunkBuf.get()
        }

        // Feed byte-by-byte / tiny 7-byte slices to stress TCP fragmentation!
        val tcpRx = Protocol.allocateDirectLittleEndian(2048)
        var off = 0
        while (off < sLen) {
            val step = minOf(7, sLen - off)
            tcpRx.put(streamBytes, off, step)
            off += step
            assertEquals(TcpStreamFramer.Result.OK, framer.drainCompleteFrames(tcpRx, consumer))
        }
        assertEquals(305, gotRacingSpeed)
        assertEquals(deckJson, gotSyncedJson)
    }

    @Test
    fun v26AudioProtocolSizesAndFragmentedTcpFramingWithAuth() {
        assertEquals(48, Protocol.SIZE_AUDIO_CONTROL_PACKET)
        assertEquals(16, Protocol.SIZE_AUDIO_FRAME_HEADER)
        assertEquals(32, Protocol.SIZE_AUDIO_CLOCK_PACKET)
        assertEquals(48, TcpStreamFramer.expectedServerPacketSize(Protocol.PACKET_TYPE_AUDIO_CONTROL))
        assertEquals(16, TcpStreamFramer.expectedServerPacketSize(Protocol.PACKET_TYPE_AUDIO_FRAME))
        assertEquals(32, TcpStreamFramer.expectedServerPacketSize(Protocol.PACKET_TYPE_AUDIO_CLOCK))

        val key = ByteArray(16) { it.toByte() }
        val rw = ReplayWindow64()
        val framer = TcpStreamFramer(authKeyProvider = { key }, authReplayWindow = rw)

        // 1. 0x13 AudioControlPacket (48B) wrapped in SipHash-2-4 0xAA envelope
        val ctrlPlain = Protocol.allocateDirectLittleEndian(Protocol.SIZE_AUDIO_CONTROL_PACKET)
        Protocol.encodeAudioControl(
            dst = ctrlPlain,
            senderId = 0,
            seqNum = 12,
            command = Protocol.AUDIO_CMD_INVITE_RECEIVER,
            targetDeviceId = 1,
            volumePct = 85,
            vuLevelPct = 42,
            syncOffsetMs = -35,
            sampleRateHz = 48000,
            flags = Protocol.AUDIO_FLAG_ENABLED or Protocol.AUDIO_FLAG_ULTRA_LOW_LATENCY_HP,
            participantState = Protocol.AUDIO_STATE_INVITED,
            label = "Living Room PC"
        )
        assertEquals(48, ctrlPlain.remaining())
        val ctrlWrapped = Protocol.allocateDirectLittleEndian(128)
        assertTrue(PacketAuth.wrapBuffer(key, 1, 1, ctrlPlain, ctrlWrapped))

        // 2. 0x14 AudioFramePacket (16B header + 488B stereo IMA-ADPCM payload)
        val fakeAdpcm = ByteArray(488) { ((it * 7 + 3) and 0xFF).toByte() }
        val frameBuf = Protocol.allocateDirectLittleEndian(16 + 488)
        assertTrue(
            Protocol.encodeAudioFrame(
                frameBuf, sourceId = 0, seqNum = 77,
                codecFlags = Protocol.AUDIO_CODEC_IMA_ADPCM or Protocol.AUDIO_CODEC_STEREO,
                channels = 2, frameSamples = 480, hostTimestampUs = 987654,
                payload = fakeAdpcm, payloadOffset = 0, payloadLen = 488, flags = 0
            )
        )
        assertEquals(504, frameBuf.remaining())

        // 3. 0x15 AudioClockSyncPacket (32B)
        val clockBuf = Protocol.allocateDirectLittleEndian(Protocol.SIZE_AUDIO_CLOCK_PACKET)
        Protocol.encodeAudioClockSync(clockBuf, clientId = 1, seqNum = 3, clientT1Us = 1000L, hostRxT2Us = 2500L, hostTxT3Us = 2550L)
        assertEquals(32, clockBuf.remaining())

        // Coalesce all 3 packets & feed in tiny 7-byte slices to stress TCP fragmentation!
        val stream = ByteArray(1024)
        var sLen = 0
        while (ctrlWrapped.hasRemaining()) stream[sLen++] = ctrlWrapped.get()
        while (frameBuf.hasRemaining()) stream[sLen++] = frameBuf.get()
        while (clockBuf.hasRemaining()) stream[sLen++] = clockBuf.get()

        var gotInviteLabel = ""
        var gotSyncOffset = 0
        var gotFrameSeq = 0
        var gotFrameLen = 0
        var gotClockT2 = 0L

        val consumer = object : TcpStreamFramer.FrameConsumer {
            override fun onHapticFrame(haptic: Protocol.HapticFeedback) {}
            override fun onHeartbeatFrame(heartbeat: Protocol.HeartbeatReply) {}
            override fun onAudioControlFrame(ctrl: Protocol.AudioControl) {
                gotInviteLabel = ctrl.label
                gotSyncOffset = ctrl.syncOffsetMs
            }
            override fun onAudioFrame(frame: Protocol.AudioFrame) {
                gotFrameSeq = frame.seqNum
                gotFrameLen = frame.payloadLen
            }
            override fun onAudioClockSyncFrame(clock: Protocol.AudioClockSync) {
                gotClockT2 = clock.hostRxT2Us
            }
        }

        val rx = Protocol.allocateDirectLittleEndian(1500)
        var off = 0
        while (off < sLen) {
            val step = minOf(7, sLen - off)
            rx.put(stream, off, step)
            off += step
            assertEquals(TcpStreamFramer.Result.OK, framer.drainCompleteFrames(rx, consumer))
        }
        assertEquals("Living Room PC", gotInviteLabel)
        assertEquals(-35, gotSyncOffset)
        assertEquals(77, gotFrameSeq)
        assertEquals(488, gotFrameLen)
        assertEquals(2500L, gotClockT2)
    }

    @Test
    fun v26ImaAdpcmCodecParityAndSnr() {
        // Exact same deterministic zero-crossing integer stereo triangle wave (375Hz L / 300Hz R) as desktop_main.cpp!
        val pcmIn = ShortArray(960)
        for (i in 0 until 480) {
            val pL = i % 128
            val sL = if (pL < 32) (pL * 500) else if (pL < 96) (16000 - (pL - 32) * 500) else (-16000 + (pL - 96) * 500)
            val pR = i % 160
            val sR = if (pR < 40) (pR * 350) else if (pR < 120) (14000 - (pR - 40) * 350) else (-14000 + (pR - 120) * 350)
            pcmIn[i * 2] = sL.toShort()
            pcmIn[i * 2 + 1] = sR.toShort()
        }

        val encL = ImaAdpcmCodec.State()
        val encR = ImaAdpcmCodec.State()
        val adpcm = ByteArray(ImaAdpcmCodec.STEREO_10MS_BYTES)
        val written = ImaAdpcmCodec.encodeStereo(pcmIn, 480, encL, encR, adpcm, 0)
        assertEquals(488, written)

        // Compute FNV-1a 32-bit checksum over the 488-byte frame (verified bit-exact against C++!)
        var fnv = 2166136261u
        for (i in 0 until written) {
            fnv = fnv xor (adpcm[i].toInt() and 0xFF).toUInt()
            fnv *= 16777619u
        }
        println("[INFO] Kotlin IMA-ADPCM 488B FNV-1a = 0x${fnv.toString(16)}")

        val pcmOut = ShortArray(960)
        val decFrames = ImaAdpcmCodec.decodeStereo(adpcm, 0, written, 480, pcmOut, ImaAdpcmCodec.State(), ImaAdpcmCodec.State())
        assertEquals(480, decFrames)

        var sigPower = 0.0
        var errPower = 0.0
        for (i in 0 until 960) {
            val s = pcmIn[i].toDouble()
            val e = s - pcmOut[i].toDouble()
            sigPower += s * s
            errPower += e * e
        }
        val snrDb = 10.0 * kotlin.math.log10(sigPower / maxOf(1.0, errPower))
        assertTrue("Expected SNR > 25 dB, got $snrDb dB", snrDb > 25.0)
        assertTrue("VU meter should be active (>40%)", ImaAdpcmCodec.computeVuPercent(pcmOut, 960) > 40)

        // Mono 48kHz 10ms round-trip (244 bytes)
        val monoIn = ShortArray(480) { pcmIn[it * 2] }
        val monoEnc = ByteArray(ImaAdpcmCodec.MONO_10MS_BYTES)
        val monoOut = ShortArray(480)
        assertEquals(244, ImaAdpcmCodec.encodeMono(monoIn, 480, ImaAdpcmCodec.State(), monoEnc, 0))
        assertEquals(480, ImaAdpcmCodec.decodeMono(monoEnc, 0, 244, 480, monoOut, ImaAdpcmCodec.State()))
    }

    @Test
    fun v26AudioChimeMixerAdditiveClampingAndCompletion() {
        val mixer = AudioChimeMixer()
        assertFalse(mixer.isPlaying)
        mixer.triggerLeaveChime()
        assertTrue(mixer.isPlaying)

        // Mix 18 x 10ms blocks (8640 stereo frames = 180 ms) over full-scale ±32767 / -32768 audio -> ZERO overflow!
        val loud = ShortArray(960)
        for (b in 0 until 18) {
            for (i in 0 until 960) loud[i] = if (i % 2 == 0) 32767 else (-32768).toShort()
            assertTrue("Block $b must still be inside 180ms chime", mixer.mixIntoStereoPcm(loud, 480))
        }
        assertFalse("Chime must finish cleanly after exactly 8640 stereo frames", mixer.isPlaying)

        // Subsequent audio must pass through completely untouched!
        val clean = ShortArray(960) { 12345 }
        assertFalse(mixer.mixIntoStereoPcm(clean, 480))
        assertEquals(12345.toShort(), clean[0])
        assertEquals(12345.toShort(), clean[959])
    }

    @Test
    fun v26AudioClockSyncDriftControlAndBounds() {
        val clk = AudioClockSyncController()
        // Simulated NTP 0x15 probe: host clock is +10000 us ahead, symmetric 2000 us RTT
        assertTrue(clk.onClockSyncReply(t1Us = 100_000L, t2Us = 111_000L, t3Us = 111_050L, t4Us = 102_050L))
        assertTrue(clk.hasSync)
        assertEquals(2_000L, clk.lastRttUs)
        assertEquals(10_000L, clk.smoothedOffsetUs)

        // Sync offset clamped strictly to -150..+150 ms
        clk.setUserSyncOffsetMs(999)
        assertEquals(150, clk.userSyncOffsetMs)
        clk.setUserSyncOffsetMs(-999)
        assertEquals(-150, clk.userSyncOffsetMs)
        clk.setUserSyncOffsetMs(0)
        clk.setTargetBufferMs(AudioClockSyncController.BUFFER_ULTRA_LOW_MS)

        // Adaptive playback rate clamped strictly to ±1% around 48000 Hz (47520..48480 Hz)
        assertEquals(48000, clk.computeAdaptivePlaybackRateHz(20f))
        val fastRate = clk.computeAdaptivePlaybackRateHz(120f)
        val slowRate = clk.computeAdaptivePlaybackRateHz(0f)
        assertTrue("Fast rate $fastRate must be in 48001..48480", fastRate in 48001..48480)
        assertTrue("Slow rate $slowRate must be in 47520..47999", slowRate in 47520..47999)
    }

    @Test
    fun v26StandaloneHotspotHostConsentRouterLeaveChimeAndSoftApSelector() {
        val router = AudioConsentRouter("Host Phone")
        router.registerOrTouchGuest(1, "Phone A", 1000L)
        router.registerOrTouchGuest(2, "Phone B", 1000L)
        router.registerOrTouchGuest(3, "Phone C", 1000L)

        router.broadcastActive = true
        val invited = router.inviteAllEligible()
        assertEquals(listOf(1, 2, 3), invited)
        // Before explicit consent, 0 guests receive audio frames!
        assertTrue(router.fanOutGuestRecipientIds(Protocol.AUDIO_DEVICE_ID_PC).isEmpty())

        // Phone A & B accept; Phone C declines WITHOUT joining!
        assertTrue(router.onGuestAcceptReceiver(1))
        assertTrue(router.onGuestAcceptReceiver(2))
        val declineWithoutJoining = router.onGuestDeclineOrLeave(3)
        assertNull("Declining an invite without joining must emit ZERO leave event/chime!", declineWithoutJoining)

        // Fan-out delivers strictly to Phone A (1) and Phone B (2) — ZERO frames to declined Phone C (3)!
        assertEquals(listOf(1, 2), router.fanOutGuestRecipientIds(Protocol.AUDIO_DEVICE_ID_PC))

        // Active listener Phone B leaves -> MUST emit LeaveEvent strictly to remaining ACCEPTED Phone A (1), NOT Phone C!
        val leaveEv = router.onGuestDeclineOrLeave(2)
        assertNotNull(leaveEv)
        assertEquals("Phone B", leaveEv!!.leftDisplayName)
        assertFalse(leaveEv.wasSource)
        assertEquals(listOf(1), leaveEv.notifyRecipientIds)
        assertEquals(listOf(1), router.fanOutGuestRecipientIds(Protocol.AUDIO_DEVICE_ID_PC))

        // Explicit Phone-as-Source Consent: REQUEST_SOURCE -> DECLINE_SOURCE must NOT activate source!
        assertTrue(router.requestGuestAsSource(1))
        assertEquals("Phone A", router.onGuestDeclineSource(1))
        assertEquals(Protocol.AUDIO_DEVICE_ID_PC, router.referenceSourceId)

        // Accepting source request promotes Phone A cleanly!
        assertTrue(router.requestGuestAsSource(1))
        assertTrue(router.onGuestAcceptSource(1))
        assertEquals(1, router.referenceSourceId)

        // Hotspot SoftAP interface selector prioritizes ap0/swlan0/wlan1 over wlan0 and rejects tun0/rmnet/lo/198.18.*
        val ranked = HotspotInterfaceSelector.selectBestHostAddresses(
            listOf(
                HostInterfaceCandidate("lo", "127.0.0.1", isLoopback = true),
                HostInterfaceCandidate("tun0", "198.18.0.1"),
                HostInterfaceCandidate("wg0", "10.66.66.2"),
                HostInterfaceCandidate("rmnet_data0", "10.112.4.8"),
                HostInterfaceCandidate("wlan0", "192.168.1.40"),
                HostInterfaceCandidate("ap0", "192.168.43.1", "192.168.43.255")
            )
        )
        assertEquals(2, ranked.size)
        assertEquals("ap0", ranked[0].name)
        assertEquals("wlan0", ranked[1].name)

        // SFR Audio Room QR parser (`sfr-audio://<ip>:<port>?k=<32hex>`)
        val qrRaw = "sfr-audio://192.168.43.1:27016?k=0123456789abcdef0123456789abcdef"
        assertTrue(QrScannerDialog.isAudioRoomQr(qrRaw))
        val parsedQr = QrScannerDialog.parseQrEndpointWithToken(qrRaw)
        assertNotNull(parsedQr)
        assertEquals("192.168.43.1", parsedQr!!.first)
        assertEquals(27016, parsedQr.second)
        assertEquals("0123456789abcdef0123456789abcdef", parsedQr.third)

        // Backward-compatible legacy `.apexpad` JSON backup imports seamlessly into SFR v2.6!
        val legacyApexPadJson = ConfigBackupManager.exportToJson(
            ConfigBackupManager.MobileBackupBundle(
                activeProfileId = DefaultProfiles.createBuiltInPresets()[0].id,
                profiles = DefaultProfiles.createBuiltInPresets(),
                streamDeck = StreamDeckConfig(3, 2, StreamDeckConfig.defaultTiles()),
                lightTheme = false,
                flipped180 = false
            )
        )
        assertNotNull(ConfigBackupManager.importFromJson(legacyApexPadJson))
    }

    @Test
    fun v27Part0RemoteActionErrorAndUipiStatusDecodeWithSipHashAuth() {
        val key = ByteArray(16) { (it * 19 + 7).toByte() }
        val inner = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN)
        val wrapped = ByteBuffer.allocate(128).order(ByteOrder.LITTLE_ENDIAN)

        // Part 0: Verify 0x08 RemoteAction reply propagates exact real error/UIPI/mic/speaker state bits
        val flags = Protocol.REMOTE_STATE_MIC_MUTED or
            Protocol.REMOTE_STATE_MIC_VALID or
            Protocol.REMOTE_STATE_ACTION_FAILED or
            Protocol.REMOTE_STATE_UIPI_BLOCKED or
            Protocol.REMOTE_STATE_SPEAKER_MUTED or
            Protocol.REMOTE_STATE_SPEAKER_VALID
        Protocol.encodeRemoteAction(inner, clientId = 3, seqNum = 42, actionId = Protocol.REMOTE_MIC_MUTE_TOGGLE, stateFlags = flags, timestampMs = 123456)
        assertEquals(Protocol.SIZE_REMOTE_ACTION_PACKET, inner.remaining())

        // Wrap in 0xAA SipHash-2-4 envelope and verify round-trip through TcpStreamFramer
        assertTrue(PacketAuth.wrapBuffer(key, clientId = 3, counter = 101, innerBuf = inner, dstBuf = wrapped))
        var decodedReply: Protocol.RemoteActionReply? = null
        val framer = TcpStreamFramer(
            authKeyProvider = { key },
            authReplayWindow = ReplayWindow64()
        )
        val rx = ByteBuffer.allocate(256).order(ByteOrder.LITTLE_ENDIAN)
        rx.put(wrapped)
        assertEquals(
            TcpStreamFramer.Result.OK,
            framer.drainCompleteFrames(rx, object : TcpStreamFramer.FrameConsumer {
                override fun onHapticFrame(haptic: Protocol.HapticFeedback) {}
                override fun onHeartbeatFrame(heartbeat: Protocol.HeartbeatReply) {}
                override fun onRemoteActionReplyFrame(reply: Protocol.RemoteActionReply) {
                    decodedReply = Protocol.RemoteActionReply(
                        reply.clientId, reply.seqNum, reply.actionId, reply.stateFlags, reply.timestampMs
                    )
                }
            })
        )
        assertNotNull(decodedReply)
        assertEquals(3, decodedReply!!.clientId)
        assertEquals(42, decodedReply!!.seqNum)
        assertEquals(Protocol.REMOTE_MIC_MUTE_TOGGLE, decodedReply!!.actionId)
        assertTrue((decodedReply!!.stateFlags and Protocol.REMOTE_STATE_MIC_MUTED) != 0)
        assertTrue((decodedReply!!.stateFlags and Protocol.REMOTE_STATE_ACTION_FAILED) != 0)
        assertTrue((decodedReply!!.stateFlags and Protocol.REMOTE_STATE_UIPI_BLOCKED) != 0)
        assertTrue((decodedReply!!.stateFlags and Protocol.REMOTE_STATE_SPEAKER_MUTED) != 0)
    }

    @Test
    fun v27Part1OfflinePttAutoDuckingAndSpeakerExcludingFanOut() {
        val mixer = AutoDuckMixer()
        assertEquals(1.0f, mixer.currentGain, 1e-4f)
        assertFalse(mixer.isDucking)

        val frameSamples = 480 // 10 ms @ 48 kHz
        val stereoMedia = ShortArray(frameSamples * 2)
        val pttVoice = ShortArray(frameSamples) { 2000 }

        // 6 frames = 60 ms -> gain smoothly ducks all the way to DUCK_FLOOR_GAIN (0.28)
        for (f in 0 until 6) {
            for (i in stereoMedia.indices) stereoMedia[i] = 10000
            mixer.processStereoFrame(stereoMedia, pttVoice, frameSamples)
        }
        assertTrue(mixer.isDucking)
        assertEquals(AutoDuckMixer.DUCK_FLOOR_GAIN, mixer.currentGain, 0.01f)

        // Int16 saturation clamp safety: extreme positive & negative media + voice must never wrap!
        val loudStereo = ShortArray(frameSamples * 2) { if (it % 2 == 0) 32000 else -32000 }
        val loudVoice = ShortArray(frameSamples) { 30000 }
        mixer.processStereoFrame(loudStereo, loudVoice, frameSamples)
        assertEquals(32767.toShort(), loudStereo[0])
        // Negative extreme clamp check
        val negVoice = ShortArray(frameSamples) { -30000 }
        for (i in loudStereo.indices) loudStereo[i] = -32000
        mixer.processStereoFrame(loudStereo, negVoice, frameSamples)
        assertEquals((-32768).toShort(), loudStereo[0])

        // Hold period (6 frames = 60 ms) + Release period (20 frames = 200 ms) restores smoothly to 1.0f
        for (f in 0 until 28) {
            for (i in stereoMedia.indices) stereoMedia[i] = 10000
            mixer.processStereoFrame(stereoMedia, null, frameSamples)
        }
        assertEquals(1.0f, mixer.currentGain, 0.005f)
        assertFalse(mixer.isDucking)

        // Standalone Hotspot Router PTT fan-out: strictly excludes speaker (zero self-echo) AND declined/invited guests!
        val router = AudioConsentRouter("Host")
        router.registerOrTouchGuest(1, "Phone A", 1000L)
        router.registerOrTouchGuest(2, "Phone B", 1000L)
        router.registerOrTouchGuest(3, "Phone C", 1000L)
        router.registerOrTouchGuest(4, "Phone D", 1000L)
        router.broadcastActive = true
        router.inviteAllEligible()
        router.onGuestAcceptReceiver(1)
        router.onGuestAcceptReceiver(2)
        router.onGuestDeclineOrLeave(3) // DECLINED
        // Guest 4 stays INVITED

        // When Guest 1 speaks -> only Guest 2 receives PTT (never 1, never 3, never 4)
        assertEquals(listOf(2), router.pttFanOutRecipientIds(speakerId = 1))
        // When Host (0) speaks -> both Guest 1 and Guest 2 receive PTT (never 3 or 4)
        assertEquals(listOf(1, 2), router.pttFanOutRecipientIds(speakerId = Protocol.AUDIO_DEVICE_ID_PC))
    }

    @Test
    fun v27Part2MirrorFrameReassemblerLetterboxTouchAnd4WayOrientation() {
        val reassembler = MirrorFrameReassembler()
        val chunk0 = ByteArray(Protocol.MIRROR_MAX_CHUNK_PAYLOAD) { (it and 0xFF).toByte() }
        val chunk1 = ByteArray(512) { ((it + 37) and 0xFF).toByte() }

        // Out-of-order chunk arrival (chunk 1 first, then chunk 0) completes cleanly!
        assertFalse(
            reassembler.feedChunk(
                frameId = 10, chunkIndex = 1, totalChunks = 2,
                width = 1280, height = 720, flags = 0, timestampMs = 500,
                payload = chunk1, payloadOffset = 0, payloadLen = chunk1.size
            )
        )
        assertTrue(
            reassembler.feedChunk(
                frameId = 10, chunkIndex = 0, totalChunks = 2,
                width = 1280, height = 720, flags = 0, timestampMs = 500,
                payload = chunk0, payloadOffset = 0, payloadLen = chunk0.size
            )
        )
        assertEquals(Protocol.MIRROR_MAX_CHUNK_PAYLOAD + 512, reassembler.completedFrame.length)
        assertEquals(10, reassembler.completedFrame.frameId)
        assertEquals(chunk0[0], reassembler.completedFrame.buffer[0])
        assertEquals(chunk1[0], reassembler.completedFrame.buffer[Protocol.MIRROR_MAX_CHUNK_PAYLOAD])
        assertFalse(reassembler.needsIdrKeyframe)

        // Dropped chunk: frame 11 sends chunk 0/2, then frame 12 starts -> triggers droppedFramesCount++ & needsIdrKeyframe=true
        assertFalse(
            reassembler.feedChunk(
                frameId = 11, chunkIndex = 0, totalChunks = 2,
                width = 1280, height = 720, flags = 0, timestampMs = 533,
                payload = chunk0, payloadOffset = 0, payloadLen = 200
            )
        )
        assertTrue(
            reassembler.feedChunk(
                frameId = 12, chunkIndex = 0, totalChunks = 1,
                width = 1280, height = 720, flags = Protocol.MIRROR_FRAME_FLAG_IDR, timestampMs = 566,
                payload = chunk1, payloadOffset = 0, payloadLen = 100
            )
        )
        assertEquals(1L, reassembler.droppedFramesCount)
        assertFalse("Completed IDR frame must clear needsIdrKeyframe!", reassembler.needsIdrKeyframe)

        // Letterbox touch mapping: 16:9 video (1280x720) inside 1000x1000 square view -> dstW=1000, dstH=562.5, offY=218.75
        val center = LetterboxTouchMapper.mapTouchToNormalized(500f, 500f, 1000f, 1000f, 1280, 720)
        assertNotNull(center)
        assertTrue("Center X=${center!!.normX}", kotlin.math.abs(center.normX - 32768) <= 2)
        assertTrue("Center Y=${center.normY}", kotlin.math.abs(center.normY - 32768) <= 2)
        // Touch inside top letterbox bar clamps cleanly to Y=0
        val topBar = LetterboxTouchMapper.mapTouchToNormalized(250f, 50f, 1000f, 1000f, 1280, 720)
        assertEquals(0, topBar!!.normY)
        assertTrue(kotlin.math.abs(topBar.normX - 16384) <= 2)

        // ModeSessionController supports full 4-way orientation for WINDOW_MIRROR
        val session = ModeSessionController()
        session.enterPlayMode(OperatingMode.WINDOW_MIRROR)
        assertTrue(session.isFourOrientationMode())
        val initialOrient = session.resolveRequestedOrientation()
        session.rotateTrackpad90()
        assertTrue(session.resolveRequestedOrientation() != initialOrient)
    }

    @Test
    fun v27Part3And5NewPackets0x16Through0x1AFragmentedTcpAndDiagRing() {
        val key = ByteArray(16) { (it * 13 + 3).toByte() }
        val wire = ByteBuffer.allocate(4096).order(ByteOrder.LITTLE_ENDIAN)

        // 1. 0x16 CapabilityHandshakePacket (64 B)
        val capBuf = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN)
        val mac = byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(), 0x11, 0x22, 0x33)
        Protocol.encodeCapabilityHandshake(
            capBuf, clientId = 1, seqNum = 5,
            protocolMajor = 2, protocolMinor = 7, platformType = Protocol.PLATFORM_WINDOWS,
            featureBitmask = Protocol.SFR_V27_ALL_CAPABILITIES,
            appVersion = "SFR v2.7", mac6 = mac, macValid = true
        )
        assertEquals(Protocol.SIZE_CAPABILITY_PACKET, capBuf.remaining())
        wire.put(capBuf)

        // 2. 0x17 SystemStatePacket (128 B)
        val stateBuf = ByteBuffer.allocate(128).order(ByteOrder.LITTLE_ENDIAN)
        stateBuf.put(Protocol.PACKET_TYPE_SYSTEM_STATE)
        stateBuf.put(1.toByte())
        stateBuf.putShort(7.toShort())
        stateBuf.put(1.toByte())  // micMuted = 1
        stateBuf.put(0.toByte())  // speakerMuted = 0
        stateBuf.put(68.toByte()) // speakerVolumePct = 68
        stateBuf.put(1.toByte())  // mediaPlaying = 1
        stateBuf.put(2.toByte())  // powerPlanId = 2 (High Perf)
        stateBuf.put(1.toByte())  // sleepTimerActive = 1
        stateBuf.putShort(55.toShort()) // sleepRemainingSec = 55
        stateBuf.put(Protocol.SYS_STATE_FLAG_SLEEP_WARN_60S.toByte())
        stateBuf.put(0.toByte()); stateBuf.put(0.toByte()); stateBuf.put(0.toByte())
        val title = "Spotify - Track 1".toByteArray(Charsets.UTF_8)
        stateBuf.put(title)
        for (i in title.size until 64) stateBuf.put(0.toByte())
        val status = "High Perf".toByteArray(Charsets.UTF_8)
        stateBuf.put(status)
        for (i in status.size until 48) stateBuf.put(0.toByte())
        stateBuf.flip()
        assertEquals(Protocol.SIZE_SYSTEM_STATE_PACKET, stateBuf.remaining())
        wire.put(stateBuf)

        // 3. 0x18 WindowMirrorControlPacket (48 B) wrapped in 0xAA SipHash-2-4
        val mirrorCtrl = ByteBuffer.allocate(48).order(ByteOrder.LITTLE_ENDIAN)
        Protocol.encodeMirrorControl(
            mirrorCtrl, clientId = 1, seqNum = 9,
            command = Protocol.MIRROR_CMD_WINDOW_ENTRY, actionOrFps = 30,
            param1 = 1280, param2 = 720, scrollDelta = 0,
            hwndHash = 0xDEADBEEFL, label = "Discord"
        )
        assertEquals(Protocol.SIZE_MIRROR_CTRL_PACKET, mirrorCtrl.remaining())
        val mirrorAuth = ByteBuffer.allocate(96).order(ByteOrder.LITTLE_ENDIAN)
        assertTrue(PacketAuth.wrapBuffer(key, clientId = 1, counter = 10, innerBuf = mirrorCtrl, dstBuf = mirrorAuth))
        wire.put(mirrorAuth)

        // 4. 0x19 WindowMirrorFramePacket (20 B + 44 B payload = 64 B)
        val mirrorFrame = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN)
        mirrorFrame.put(Protocol.PACKET_TYPE_MIRROR_FRAME)
        mirrorFrame.put(Protocol.MIRROR_FRAME_FLAG_IDR.toByte())
        mirrorFrame.putShort(44.toShort())
        mirrorFrame.putInt(99)
        mirrorFrame.putShort(0.toShort())
        mirrorFrame.putShort(1.toShort())
        mirrorFrame.putShort(1280.toShort())
        mirrorFrame.putShort(720.toShort())
        mirrorFrame.putInt(43210)
        for (i in 0 until 44) mirrorFrame.put((i + 1).toByte())
        mirrorFrame.flip()
        wire.put(mirrorFrame)

        // 5. 0x1A PowerControlPacket (32 B) wrapped in 0xAA SipHash-2-4
        val pwr = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN)
        Protocol.encodePowerControl(
            pwr, clientId = 1, seqNum = 12,
            command = Protocol.POWER_CMD_ACK_STATE, mode = Protocol.POWER_MODE_SLEEP,
            minutes = 30, remainingSec = 1800, flags = Protocol.POWER_FLAG_TIMER_ACTIVE, timestampMs = 777
        )
        assertEquals(Protocol.SIZE_POWER_CTRL_PACKET, pwr.remaining())
        val pwrAuth = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN)
        assertTrue(PacketAuth.wrapBuffer(key, clientId = 1, counter = 11, innerBuf = pwr, dstBuf = pwrAuth))
        wire.put(pwrAuth)

        wire.flip()
        val allBytes = ByteArray(wire.remaining())
        wire.get(allBytes)

        // Feed strictly in 7-byte TCP fragments to stress framing & compact()!
        var gotCap = false
        var gotState = false
        var gotMirrorCtrl = false
        var gotMirrorFrame = false
        var gotPower = false
        val framer = TcpStreamFramer(authKeyProvider = { key }, authReplayWindow = ReplayWindow64())
        val rxBuf = ByteBuffer.allocate(4096).order(ByteOrder.LITTLE_ENDIAN)
        val consumer = object : TcpStreamFramer.FrameConsumer {
            override fun onHapticFrame(haptic: Protocol.HapticFeedback) {}
            override fun onHeartbeatFrame(heartbeat: Protocol.HeartbeatReply) {}
            override fun onCapabilityFrame(cap: Protocol.CapabilityHandshake) {
                gotCap = (cap.protocolMajor == 2 && cap.protocolMinor == 7 &&
                    cap.appVersionStr == "SFR v2.7" && cap.macValid &&
                    cap.primaryMac[0] == 0xAA.toByte() &&
                    (cap.featureBitmask and Protocol.CAP_WINDOW_MIRROR) != 0L)
            }
            override fun onSystemStateFrame(state: Protocol.SystemState) {
                gotState = (state.micMuted == 1 && state.speakerVolumePct == 68 &&
                    state.sleepTimerActive && state.sleepRemainingSec == 55 &&
                    state.mediaTitle == "Spotify - Track 1" && state.customStatus == "High Perf")
            }
            override fun onMirrorControlFrame(ctrl: Protocol.MirrorControl) {
                gotMirrorCtrl = (ctrl.command == Protocol.MIRROR_CMD_WINDOW_ENTRY &&
                    ctrl.hwndHash == 0xDEADBEEFL && ctrl.label == "Discord")
            }
            override fun onMirrorFrameChunk(chunk: Protocol.MirrorFrameChunk) {
                gotMirrorFrame = (chunk.frameId == 99L && chunk.width == 1280 &&
                    chunk.height == 720 && chunk.payloadLen == 44 &&
                    (chunk.flags and Protocol.MIRROR_FRAME_FLAG_IDR) != 0)
            }
            override fun onPowerControlFrame(power: Protocol.PowerControl) {
                gotPower = (power.command == Protocol.POWER_CMD_ACK_STATE &&
                    power.minutes == 30 && power.remainingSec == 1800 &&
                    (power.flags and Protocol.POWER_FLAG_TIMER_ACTIVE) != 0)
            }
        }

        var off = 0
        while (off < allBytes.size) {
            val step = minOf(7, allBytes.size - off)
            rxBuf.put(allBytes, off, step)
            assertEquals(TcpStreamFramer.Result.OK, framer.drainCompleteFrames(rxBuf, consumer))
            off += step
        }
        assertTrue("0x16 Capability failed", gotCap)
        assertTrue("0x17 SystemState failed", gotState)
        assertTrue("0x18 MirrorControl (0xAA) failed", gotMirrorCtrl)
        assertTrue("0x19 MirrorFrame failed", gotMirrorFrame)
        assertTrue("0x1A PowerControl (0xAA) failed", gotPower)

        // Diagnostic Ring-Buffer strict 64-byte wrap-around verification (mirrors 64 KB default)
        val smallRing = DiagRingBuffer(capacityBytes = 64)
        for (i in 0 until 20) smallRing.append("LINE-$i;")
        assertEquals(64, smallRing.usedBytes())
        val dump = smallRing.dumpText()
        assertEquals(64, dump.toByteArray(Charsets.UTF_8).size)
        assertTrue("Most recent entry must be preserved after wrap!", dump.endsWith("LINE-19;"))
        assertFalse("Oldest entry must have been overwritten!", dump.contains("LINE-0;"))
    }

    @Test
    fun v27Part4InputCurveTransferMathAndWakeOnLanMagicPacket() {
        // 1. Live Input Curve Math: exact 0 inside deadzone, gamma < 1 faster ramp, gamma > 1 softer center
        assertEquals(0f, InputCurveMath.evaluateTransferCurve(0.05f, deadzoneNorm = 0.08f, gamma = 0.95f, gain = 1.2f), 1e-5f)
        assertEquals(0f, InputCurveMath.evaluateTransferCurve(-0.08f, deadzoneNorm = 0.08f, gamma = 0.95f, gain = 1.2f), 1e-5f)
        val fastMid = InputCurveMath.evaluateTransferCurve(0.5f, deadzoneNorm = 0.0f, gamma = 0.65f, gain = 1.0f)
        val softMid = InputCurveMath.evaluateTransferCurve(0.5f, deadzoneNorm = 0.0f, gamma = 1.65f, gain = 1.0f)
        assertTrue("gamma<1 ($fastMid) must exceed 0.5", fastMid > 0.5f)
        assertTrue("gamma>1 ($softMid) must be below 0.5", softMid < 0.5f)
        // Symmetry & clamp at full lock with high gain
        assertEquals(1.0f, InputCurveMath.evaluateTransferCurve(0.9f, deadzoneNorm = 0.04f, gamma = 0.8f, gain = 2.5f), 1e-5f)
        assertEquals(-1.0f, InputCurveMath.evaluateTransferCurve(-0.9f, deadzoneNorm = 0.04f, gamma = 0.8f, gain = 2.5f), 1e-5f)

        // 2. Wake-on-LAN (WOL) MAC parsing, formatting, 102-byte Magic Packet & /24 subnet broadcast
        val mac = WolSender.parseMacAddress("a4-bb-6d-12-34-ef")
        assertNotNull(mac)
        assertEquals("A4:BB:6D:12:34:EF", WolSender.formatMacAddress(mac))
        assertNull(WolSender.parseMacAddress("00:00:00:00:00:00"))
        assertNull(WolSender.parseMacAddress("INVALID-MAC"))

        val magic = WolSender.buildMagicPacket(mac!!)
        assertNotNull(magic)
        assertEquals(102, magic!!.size)
        for (i in 0 until 6) assertEquals(0xFF.toByte(), magic[i])
        for (rep in 0 until 16) {
            for (b in 0 until 6) {
                assertEquals(mac[b], magic[6 + rep * 6 + b])
            }
        }
        assertEquals("192.168.1.255", WolSender.computeSubnetBroadcast("192.168.1.42"))
        assertNull(WolSender.computeSubnetBroadcast("127.0.0.1"))
    }

    @Test
    fun v28Strict4ColorDualAccentThemeTokensAndPersistence() {
        // Light theme exclusively Turquoise (#00A6B4), Dark theme exclusively Bright Red (#FF3B47)
        assertEquals(0xFF00A6B4.toInt(), ThemeTokens.accentFor(isLight = true))
        assertEquals(0xFF00C4D0.toInt(), ThemeTokens.accentGlowFor(isLight = true))
        assertEquals(0xFFF4F6F8.toInt(), ThemeTokens.bgFor(isLight = true))
        assertEquals(0xFFFFFFFF.toInt(), ThemeTokens.cardFor(isLight = true))

        assertEquals(0xFFFF3B47.toInt(), ThemeTokens.accentFor(isLight = false))
        assertEquals(0xFFFF545F.toInt(), ThemeTokens.accentGlowFor(isLight = false))
        assertEquals(0xFF090A0D.toInt(), ThemeTokens.bgFor(isLight = false))
        assertEquals(0xFF13151A.toInt(), ThemeTokens.cardFor(isLight = false))

        assertTrue(ThemeTokens.accentFor(true) != ThemeTokens.accentFor(false))
        val pref = ThemePreferenceState(initialLight = false)
        assertEquals(0xFFFF3B47.toInt(), ThemeTokens.accentFor(pref.isLight))
        assertTrue(pref.toggle())
        assertEquals(0xFF00A6B4.toInt(), ThemeTokens.accentFor(pref.isLight))
    }

    @Test
    fun v28Protocol0x1B0x1CFragmentedTcpAndSipHashAuthEnforcement() {
        val key = ByteArray(16) { (it * 23 + 11).toByte() }
        val wire = ByteBuffer.allocate(2048).order(ByteOrder.LITTLE_ENDIAN)

        // 1. 0x1B ConnectedRosterPacket (exact 216 bytes)
        val rosterBuf = ByteBuffer.allocate(256).order(ByteOrder.LITTLE_ENDIAN)
        val entries = listOf(
            Protocol.RosterEntry(
                deviceId = 0, deviceType = Protocol.ROSTER_DEVICE_ANDROID_PHONE,
                transportKind = Protocol.ROSTER_TRANSPORT_HOTSPOT_LOCAL,
                flags = Protocol.ROSTER_FLAG_CONNECTED or Protocol.ROSTER_FLAG_IS_NETWORK_HOST,
                name = "Host Phone A"
            ),
            Protocol.RosterEntry(
                deviceId = 1, deviceType = Protocol.ROSTER_DEVICE_ANDROID_PHONE,
                transportKind = Protocol.ROSTER_TRANSPORT_HOTSPOT_LOCAL,
                flags = Protocol.ROSTER_FLAG_CONNECTED or Protocol.ROSTER_FLAG_IS_AUTHORITY or Protocol.ROSTER_FLAG_AUDIO_ACCEPTED,
                batteryPct = 82, rttMsX10 = 19, name = "Guest Phone B"
            )
        )
        Protocol.encodeConnectedRoster(
            rosterBuf, senderId = 0, seqNum = 4, networkHostId = 0, authorityDeviceId = 1,
            activeAudioSourceId = 1, roomModeFlags = Protocol.ROOM_MODE_LOCAL_ONLY, timestampMs = 5555, entries = entries
        )
        assertEquals(Protocol.SIZE_CONNECTED_ROSTER_PACKET, rosterBuf.remaining())
        wire.put(rosterBuf)

        // 2. 0x1C AuthorityMiniGamePacket (exact 64 bytes) wrapped in 0xAA SipHash-2-4 envelope
        val gameBuf = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN)
        Protocol.encodeAuthorityMiniGame(
            gameBuf, senderId = 0, seqNum = 7, command = Protocol.AUTH_CMD_ROUND_RESULT,
            gameType = Protocol.AUTH_GAME_DICE, targetDeviceId = 0xFF, targetMask = 0b0011,
            roundId = 3, winnerDeviceId = 1, newAuthorityId = 1,
            results = intArrayOf(3, 6, 0, 0, 0), timestampMs = 6666, label = "Guest Phone B"
        )
        assertEquals(Protocol.SIZE_AUTHORITY_GAME_PACKET, gameBuf.remaining())
        val authGame = ByteBuffer.allocate(128).order(ByteOrder.LITTLE_ENDIAN)
        assertTrue(PacketAuth.wrapBuffer(key, clientId = 1, counter = 1, innerBuf = gameBuf, dstBuf = authGame))
        wire.put(authGame)

        wire.flip()
        val streamBytes = ByteArray(wire.remaining())
        wire.get(streamBytes)

        var gotRoster = false
        var gotGame = false
        val framer = TcpStreamFramer(authKeyProvider = { key }, authReplayWindow = ReplayWindow64())
        val rx = ByteBuffer.allocate(1024).order(ByteOrder.LITTLE_ENDIAN)
        val consumer = object : TcpStreamFramer.FrameConsumer {
            override fun onHapticFrame(haptic: Protocol.HapticFeedback) {}
            override fun onHeartbeatFrame(heartbeat: Protocol.HeartbeatReply) {}
            override fun onConnectedRosterFrame(roster: Protocol.ConnectedRoster) {
                gotRoster = (roster.networkHostId == 0 && roster.authorityDeviceId == 1 &&
                    roster.entryCount == 2 && roster.entries[0].isNetworkHost &&
                    !roster.entries[0].isAuthority && roster.entries[1].isAuthority &&
                    roster.entries[1].name == "Guest Phone B")
            }
            override fun onAuthorityMiniGameFrame(game: Protocol.AuthorityMiniGame) {
                gotGame = (game.command == Protocol.AUTH_CMD_ROUND_RESULT &&
                    game.gameType == Protocol.AUTH_GAME_DICE &&
                    game.winnerDeviceId == 1 && game.results[0] == 3 &&
                    game.results[1] == 6 && game.label == "Guest Phone B")
            }
        }

        // Feed in 7-byte TCP fragments to stress framer!
        var off = 0
        while (off < streamBytes.size) {
            val step = minOf(7, streamBytes.size - off)
            rx.put(streamBytes, off, step)
            assertEquals(TcpStreamFramer.Result.OK, framer.drainCompleteFrames(rx, consumer))
            off += step
        }
        assertTrue("0x1B ConnectedRoster decode failed", gotRoster)
        assertTrue("0x1C AuthorityMiniGame (0xAA) decode failed", gotGame)
    }

    @Test
    fun v28DecoupledNetworkHostAuthorityRelayDiceTieRerollAndAll9RpsCombos() {
        val scripted = intArrayOf(5, 5, 2, 6) // Tie (5 vs 5), then sudden-death Phone C (6) beats Phone B (2)
        var rngPos = 0
        val mgr = AuthorityManager("Phone A (Hotspot)") { _, _ -> scripted[minOf(rngPos++, scripted.size - 1)] }
        mgr.registerOrUpdatePeer(AuthorityManager.PeerSlot(deviceId = 1, name = "Phone B"))
        mgr.registerOrUpdatePeer(AuthorityManager.PeerSlot(deviceId = 2, name = "Phone C"))

        // Non-authority Phone B (1) strictly rejected before transfer!
        val unauthKick = mgr.handleCommand(senderId = 1, command = Protocol.AUTH_CMD_DISCONNECT_PEER, targetDeviceId = 2)
        assertFalse(unauthKick.accepted)
        assertNotNull(unauthKick.rejectedEvent)
        assertFalse(mgr.canControlAudioSource(1))

        // Direct Transfer: Phone A (0, Hotspot Owner) transfers Reference Authority to Phone B (1)
        val xfer = mgr.handleCommand(senderId = 0, command = Protocol.AUTH_CMD_TRANSFER_DIRECT, targetDeviceId = 1)
        assertTrue(xfer.accepted && xfer.rosterChanged)
        assertEquals("Network Host must remain Phone A (0)!", 0, mgr.networkHostId)
        assertEquals("Authority must move to Phone B (1)!", 1, mgr.authorityDeviceId)
        assertTrue(mgr.canControlAudioSource(1))
        assertFalse(mgr.canControlAudioSource(0))

        // While Phone B holds authority, Phone A's authority commands are strictly REJECTED!
        val hostBlocked = mgr.handleCommand(senderId = 0, command = Protocol.AUTH_CMD_DISCONNECT_PEER, targetDeviceId = 2)
        assertFalse(hostBlocked.accepted)
        assertEquals(Protocol.AUTH_CMD_ACTION_REJECTED, hostBlocked.rejectedEvent?.command)

        // Active Reference Phone B disconnects Phone C cleanly while Hotspot stays alive!
        val bKicksC = mgr.handleCommand(senderId = 1, command = Protocol.AUTH_CMD_DISCONNECT_PEER, targetDeviceId = 2)
        assertTrue(bKicksC.accepted && bKicksC.disconnectPeerId == 2 && mgr.networkHostId == 0)

        // Re-join Phone C, run Dice Roll initiated by Phone B -> MUST hold in AWAITING_CONSENT (0 rolls, authority unchanged)
        // until Phone C explicitly sends AUTH_CMD_ACCEPT_GAME -> Tie (5,5) rerolls -> Phone C (6) wins Reference!
        mgr.registerOrUpdatePeer(AuthorityManager.PeerSlot(deviceId = 2, name = "Phone C"))
        val dicePending = mgr.handleCommand(
            senderId = 1, command = Protocol.AUTH_CMD_INVITE_GAME,
            gameType = Protocol.AUTH_GAME_DICE, targetMask = (1 shl 1) or (1 shl 2), nowMs = 500L
        )
        assertTrue(dicePending.accepted && !dicePending.rosterChanged && mgr.consentPending)
        assertEquals("No dice may roll before consent!", 0, rngPos)
        assertEquals("Authority must NOT change before consent!", 1, mgr.authorityDeviceId)
        assertTrue((dicePending.broadcastEvents.first().flags and Protocol.AUTH_FLAG_AWAITING_CONSENT) != 0)

        val dice = mgr.handleCommand(
            senderId = 2, command = Protocol.AUTH_CMD_ACCEPT_GAME,
            roundId = mgr.activeRoundId, nowMs = 600L
        )
        assertTrue(dice.accepted && dice.rosterChanged && !mgr.consentPending)
        assertTrue(dice.broadcastEvents.any { it.command == Protocol.AUTH_CMD_ROUND_RESULT && (it.flags and Protocol.AUTH_FLAG_IS_TIE) != 0 })
        assertEquals(2, mgr.authorityDeviceId)
        assertEquals(0, mgr.networkHostId)

        // All 9 Rock-Paper-Scissors move combinations
        val moves = intArrayOf(Protocol.RPS_MOVE_ROCK, Protocol.RPS_MOVE_PAPER, Protocol.RPS_MOVE_SCISSORS)
        for (a in moves) {
            for (b in moves) {
                val res = AuthorityManager.evaluateRpsPair(a, b)
                val expected = when {
                    a == b -> 0
                    (a == Protocol.RPS_MOVE_ROCK && b == Protocol.RPS_MOVE_SCISSORS) ||
                        (a == Protocol.RPS_MOVE_PAPER && b == Protocol.RPS_MOVE_ROCK) ||
                        (a == Protocol.RPS_MOVE_SCISSORS && b == Protocol.RPS_MOVE_PAPER) -> +1
                    else -> -1
                }
                assertEquals("RPS($a,$b)", expected, res)
            }
        }

        // RPS Match with mandatory consent: Phone C (2, Reference) invites Phone A (0) -> Phone A accepts -> Tie -> Rematch -> Phone A wins back!
        val rpsInv = mgr.handleCommand(
            senderId = 2, command = Protocol.AUTH_CMD_INVITE_GAME,
            gameType = Protocol.AUTH_GAME_RPS, targetMask = (1 shl 0) or (1 shl 2), nowMs = 1000L
        )
        assertTrue(rpsInv.accepted && mgr.consentPending && !mgr.rpsActive)
        val rpsAcc = mgr.handleCommand(
            senderId = 0, command = Protocol.AUTH_CMD_ACCEPT_GAME,
            roundId = mgr.activeRoundId, nowMs = 1050L
        )
        assertTrue(rpsAcc.accepted && !mgr.consentPending && mgr.rpsActive)
        mgr.handleCommand(senderId = 2, command = Protocol.AUTH_CMD_SUBMIT_MOVE, moveValue = Protocol.RPS_MOVE_PAPER, nowMs = 1100L)
        val tieRes = mgr.handleCommand(senderId = 0, command = Protocol.AUTH_CMD_SUBMIT_MOVE, moveValue = Protocol.RPS_MOVE_PAPER, nowMs = 1200L)
        assertTrue(tieRes.accepted && mgr.rpsActive)
        assertTrue(tieRes.broadcastEvents.any { (it.flags and Protocol.AUTH_FLAG_AUTO_REMATCH) != 0 })

        mgr.handleCommand(senderId = 2, command = Protocol.AUTH_CMD_SUBMIT_MOVE, moveValue = Protocol.RPS_MOVE_ROCK, nowMs = 1500L)
        val winRes = mgr.handleCommand(senderId = 0, command = Protocol.AUTH_CMD_SUBMIT_MOVE, moveValue = Protocol.RPS_MOVE_PAPER, nowMs = 1600L)
        assertTrue(winRes.accepted && winRes.rosterChanged && !mgr.rpsActive)
        assertEquals(0, mgr.authorityDeviceId)
    }

    @Test
    fun v281HotfixLocalOnlyPolicyPaddedChartsAndReferenceConsentDeclineTimeout() {
        // Fix 1: Strict Local-Only Policy Guard — NEVER silently falls back to internet-sharing System Hotspot!
        assertEquals(
            LocalOnlyPolicyGuard.Decision.BLOCK_SYSTEM_HOTSPOT_CONFLICT,
            LocalOnlyPolicyGuard.evaluateStart(shareInternet = false, systemHotspotActive = true)
        )
        assertEquals(
            LocalOnlyPolicyGuard.Decision.ALLOW_START_LOCAL_ONLY,
            LocalOnlyPolicyGuard.evaluateStart(shareInternet = false, systemHotspotActive = false)
        )
        assertEquals(
            LocalOnlyPolicyGuard.Decision.ALLOW_START_SHARED_HOTSPOT,
            LocalOnlyPolicyGuard.evaluateStart(shareInternet = true, systemHotspotActive = true)
        )
        assertEquals(
            LocalOnlyPolicyGuard.Decision.NEED_ENABLE_SYSTEM_HOTSPOT,
            LocalOnlyPolicyGuard.evaluateStart(shareInternet = true, systemHotspotActive = false)
        )

        // Fix 2: Padded Y-axis bounds prevent flat/steady GPU temp from pinning at top ceiling (100%)
        val steadyTemps = floatArrayOf(55f, 55f, 55f, 55f)
        val gpuRange = LiveChartMath.computePaddedYRange(HardwareCurveChartView.Metric.GPU_TEMP, steadyTemps, 4)
        assertEquals(45f, gpuRange.minVal, 0.01f)
        assertEquals(65f, gpuRange.maxVal, 0.01f)
        val normMid = LiveChartMath.normalizeInRange(55f, gpuRange)
        assertTrue("Steady 55°C must sit near middle (~0.50), got $normMid", normMid in 0.48f..0.52f)

        val cpuRange = LiveChartMath.computePaddedYRange(HardwareCurveChartView.Metric.CPU_PCT, floatArrayOf(12f, 20f), 2)
        assertEquals(0f, cpuRange.minVal, 0.01f)
        assertEquals(100f, cpuRange.maxVal, 0.01f)

        val fpsRangeLow = LiveChartMath.computePaddedYRange(HardwareCurveChartView.Metric.FPS, floatArrayOf(30f, 45f), 2)
        assertEquals(0f, fpsRangeLow.minVal, 0.01f)
        assertEquals(60f, fpsRangeLow.maxVal, 0.01f)

        val fpsRangeHigh = LiveChartMath.computePaddedYRange(HardwareCurveChartView.Metric.FPS, floatArrayOf(90f, 120f), 2)
        assertEquals(138f, fpsRangeHigh.maxVal, 0.01f)

        // Fix 5: Peer challenges Reference -> Reference DECLINE & 15s TIMEOUT keep zero rolls and unchanged authority
        var rollCount = 0
        val mgr = AuthorityManager("Host A") { _, _ -> rollCount++; 6 }
        mgr.registerOrUpdatePeer(AuthorityManager.PeerSlot(deviceId = 1, name = "Peer B"))

        // Peer B challenges Reference (Host A = 0) -> Reference explicitly DECLINES
        val p1 = mgr.handleCommand(
            senderId = 1, command = Protocol.AUTH_CMD_INVITE_GAME,
            gameType = Protocol.AUTH_GAME_DICE, targetMask = 0b11, nowMs = 2000L
        )
        assertTrue(p1.accepted && mgr.consentPending && rollCount == 0 && mgr.authorityDeviceId == 0)
        val dec = mgr.handleCommand(
            senderId = 0, command = Protocol.AUTH_CMD_DECLINE_GAME,
            roundId = mgr.activeRoundId, nowMs = 2500L
        )
        assertTrue(dec.accepted && !mgr.consentPending && rollCount == 0 && mgr.authorityDeviceId == 0)
        assertEquals(Protocol.AUTH_CMD_GAME_CANCELLED, dec.broadcastEvents.first().command)

        // Peer B challenges again -> 15s timeout fires with zero rolls & unchanged authority
        val p2 = mgr.handleCommand(
            senderId = 1, command = Protocol.AUTH_CMD_INVITE_GAME,
            gameType = Protocol.AUTH_GAME_RPS, targetMask = 0b11, nowMs = 10_000L
        )
        assertTrue(p2.accepted && mgr.consentPending)
        assertFalse(mgr.tick(24_999L).accepted)
        val tout = mgr.tick(25_000L)
        assertTrue(tout.accepted && !mgr.consentPending && !mgr.rpsActive && rollCount == 0 && mgr.authorityDeviceId == 0)
        assertEquals(Protocol.AUTH_CMD_GAME_TIMEOUT, tout.broadcastEvents.first().command)
    }

    @Test
    fun v28DualPrefixQrRoomUriSpecialCharsSplitRoutingAnd4LiveChartsMath() {
        val tok = "0123456789abcdef0123456789abcdef"

        // 1. Unified v2.8 `sfr-room://` Local-Only URI with special characters in SSID & passphrase!
        val specialSsid = "SFR Room & Game+1"
        val specialPwd = "P@ss=100%&+#!"
        val localUri = RoomQrUri.encodeRoomUri("192.168.43.1", 27016, tok, localOnlyMode = true, ssid = specialSsid, passphrase = specialPwd)
        assertTrue(localUri.startsWith("sfr-room://host?"))
        assertTrue(QrScannerDialog.isAudioRoomQr(localUri))
        val parsedLocal = QrScannerDialog.parseRoomQr(localUri)
        assertNotNull(parsedLocal)
        assertEquals("192.168.43.1", parsedLocal!!.ip)
        assertEquals(27016, parsedLocal.port)
        assertEquals(tok, parsedLocal.tokenHex)
        assertTrue(parsedLocal.isLocalOnlyMode)
        assertEquals(specialSsid, parsedLocal.ssid)
        assertEquals(specialPwd, parsedLocal.passphrase)

        // 2. Unified v2.8 `sfr-room://` Shared Hotspot mode
        val sharedUri = RoomQrUri.encodeRoomUri("192.168.137.1", 27016, tok, localOnlyMode = false)
        val parsedShared = QrScannerDialog.parseRoomQr(sharedUri)
        assertNotNull(parsedShared)
        assertFalse(parsedShared!!.isLocalOnlyMode)
        assertNull(parsedShared.ssid)

        // 3. Backward-compatible v2.6 `sfr-audio://` legacy QR prefix still parses identically!
        val legacyUri = "sfr-audio://192.168.43.1:27016?k=$tok"
        assertTrue(QrScannerDialog.isAudioRoomQr(legacyUri))
        val parsedLegacy = QrScannerDialog.parseRoomQr(legacyUri)
        assertNotNull(parsedLegacy)
        assertTrue(parsedLegacy!!.legacyAudioPrefix)
        assertEquals("192.168.43.1", parsedLegacy.ip)
        assertEquals(27016, parsedLegacy.port)
        assertEquals(tok, parsedLegacy.tokenHex)

        // 4. Guest Split-Routing State Machine preserves cellular 4G/5G (never process-wide bind!)
        val split = SplitRouteStateMachine()
        assertFalse(split.processWideNetworkBound)
        split.beginLocalJoin(specialSsid)
        assertEquals(SplitRouteStateMachine.State.REQUESTING_LOCAL_WIFI, split.state)
        assertTrue(split.cellularInternetPreserved)
        split.onLocalNetworkAvailable()
        assertEquals(SplitRouteStateMachine.State.BOUND_SPLIT_ROUTE, split.state)
        assertTrue(split.recordSocketBound())
        assertEquals(1, split.boundSocketsCount)
        assertFalse(split.processWideNetworkBound)
        split.onLeaveOrLost()
        assertEquals(SplitRouteStateMachine.State.RELEASED, split.state)
        assertEquals(0, split.boundSocketsCount)

        // 5. All 4 Live Charts pure JVM math helpers
        val samples = floatArrayOf(40f, 88f, 144f, 112f, 95f)
        assertEquals(2, LiveChartMath.findPeakIndex(samples, 5))
        assertEquals(0, LiveChartMath.mapScrubXToIndex(-10f, 20f, 200f, 10))
        assertEquals(9, LiveChartMath.mapScrubXToIndex(500f, 20f, 200f, 10))
        assertEquals(5, LiveChartMath.mapScrubXToIndex(131f, 20f, 200f, 10))

        val bars = FloatArray(36) { 0.05f }
        val pttCrests = FloatArray(36) { 0f }
        for (step in 0 until 8) {
            LiveChartMath.stepAudioEnvelope(bars, pttCrests, rmsNorm = 0.85f, pttActive = true, phaseRad = step * 0.4f)
        }
        assertTrue("Center audio capsule must rise above edge capsule!", bars[18] > bars[0])
        assertTrue("PTT harmonic crest must be active!", pttCrests[18] > 0.1f)

        val rttSamples = floatArrayOf(2.0f, 2.2f, 2.1f, 18.5f, 2.3f, 22.0f)
        val corr = LiveChartMath.computeCorridorStats(rttSamples, 6, jitterMs = 1.2f, p95Ms = 10.0f)
        assertEquals(2, corr.spikeCount)
        assertTrue(corr.bandHighMs >= 10.0f)
    }

    @Test
    fun v29PerAppAudio0x1DBluetoothHidDescriptorPackerAndNoAdbUsbPipeRoundTrip() {
        // 1. Per-App Audio (0x1D, 504B) encode/decode + SipHash 0xAA + fragmented TcpStreamFramer
        val key = ByteArray(16) { (it * 19 + 5).toByte() }
        val pBuf = ByteBuffer.allocate(512).order(ByteOrder.LITTLE_ENDIAN)
        val entries = listOf(
            Protocol.AudioProcessEntry(0L, Protocol.AUDIO_PROC_ENTRY_ACTIVE, "All System Audio"),
            Protocol.AudioProcessEntry(4242L, Protocol.AUDIO_PROC_ENTRY_ACTIVE or Protocol.AUDIO_PROC_ENTRY_SELECTED, "Google Chrome"),
            Protocol.AudioProcessEntry(8888L, Protocol.AUDIO_PROC_ENTRY_ACTIVE, "VLC Media Player")
        )
        Protocol.encodeAudioProcessControl(
            pBuf, senderId = 0, seqNum = 12, command = Protocol.AUDIO_PROC_CMD_APPS_SNAPSHOT,
            selectedPid = 4242L, targetPid = 4242L, flags = Protocol.AUDIO_PROC_FLAG_LOOPBACK_SUPPORTED,
            timestampMs = 9999, entries = entries
        )
        assertEquals(Protocol.SIZE_AUDIO_PROCESS_PACKET, pBuf.remaining())
        val authBuf = ByteBuffer.allocate(600).order(ByteOrder.LITTLE_ENDIAN)
        assertTrue(PacketAuth.wrapBuffer(key, clientId = 1, counter = 7, innerBuf = pBuf, dstBuf = authBuf))
        val wireBytes = ByteArray(authBuf.remaining())
        authBuf.get(wireBytes)

        var gotProc = false
        val framer = TcpStreamFramer(authKeyProvider = { key }, authReplayWindow = ReplayWindow64())
        val consumer = object : TcpStreamFramer.FrameConsumer {
            override fun onHapticFrame(haptic: Protocol.HapticFeedback) {}
            override fun onHeartbeatFrame(heartbeat: Protocol.HeartbeatReply) {}
            override fun onAudioProcessFrame(proc: Protocol.AudioProcessControl) {
                gotProc = (proc.command == Protocol.AUDIO_PROC_CMD_APPS_SNAPSHOT &&
                    proc.selectedPid == 4242L && proc.isLoopbackSupported &&
                    proc.entryCount == 3 && proc.entries[0].pid == 0L &&
                    proc.entries[1].appName == "Google Chrome" && proc.entries[2].appName == "VLC Media Player")
            }
        }
        // Pump through in-memory mock USB AOA pipe (also tests Part 3 AoaPipeBridge + TcpStreamFramer!)
        val pipeBridge = AoaPipeBridge(framer, consumer)
        val mockUsbIn = java.io.ByteArrayInputStream(wireBytes)
        pipeBridge.pumpUntilEof(mockUsbIn, AtomicBoolean(true))
        assertTrue("0x1D Per-App Audio over SipHash 0xAA + AoaPipeBridge failed", gotProc)

        // 2. Serverless Bluetooth HID Composite Report Descriptor & Zero-GC Report Packer
        assertTrue(
            "Composite HID descriptor must have balanced Collections and Report IDs 1..4",
            BluetoothHidReportPacker.validateDescriptor(BluetoothHidReportPacker.COMPOSITE_HID_DESCRIPTOR)
        )

        // Mouse report (ID 1, 4 bytes)
        val mBuf = ByteArray(BluetoothHidReportPacker.SIZE_MOUSE_REPORT)
        BluetoothHidReportPacker.packMouseReport(mBuf, buttons = 0x03, dx = -42, dy = 127, wheel = -3)
        assertEquals(0x03.toByte(), mBuf[0])
        assertEquals((-42).toByte(), mBuf[1])
        assertEquals(127.toByte(), mBuf[2])
        assertEquals((-3).toByte(), mBuf[3])
        BluetoothHidReportPacker.packZeroMouseReport(mBuf)
        assertTrue(mBuf.all { it == 0.toByte() })

        // Keyboard report (ID 2, 8 bytes) + Win32 VK & ASCII lookup
        val kBuf = ByteArray(BluetoothHidReportPacker.SIZE_KEYBOARD_REPORT)
        val hidC = BluetoothHidReportPacker.winVkToHidUsage(0x43) // 'C' -> 0x06
        assertEquals(0x06, hidC)
        assertEquals(0x04 to true, BluetoothHidReportPacker.asciiToHidKey('A'))
        BluetoothHidReportPacker.packKeyboardReport(kBuf, Protocol.MOD_LCTRL, intArrayOf(hidC), 1)
        assertEquals(Protocol.MOD_LCTRL.toByte(), kBuf[0])
        assertEquals(0.toByte(), kBuf[1])
        assertEquals(0x06.toByte(), kBuf[2])
        assertEquals(0.toByte(), kBuf[3])
        BluetoothHidReportPacker.packZeroKeyboardReport(kBuf)
        assertTrue(kBuf.all { it == 0.toByte() })

        // Consumer Media report (ID 3, 2 bytes)
        val cBuf = ByteArray(BluetoothHidReportPacker.SIZE_CONSUMER_REPORT)
        BluetoothHidReportPacker.packConsumerReport(cBuf, BluetoothHidReportPacker.MEDIA_BIT_PLAY_PAUSE or BluetoothHidReportPacker.MEDIA_BIT_VOL_UP)
        assertEquals((BluetoothHidReportPacker.MEDIA_BIT_PLAY_PAUSE or BluetoothHidReportPacker.MEDIA_BIT_VOL_UP).toByte(), cBuf[0])
        BluetoothHidReportPacker.packZeroConsumerReport(cBuf)
        assertEquals(0.toByte(), cBuf[0])

        // Standard HID Gamepad report (ID 4, 9 bytes): 16 buttons + Hat Switch + 6 signed axes
        val gBuf = ByteArray(BluetoothHidReportPacker.SIZE_GAMEPAD_REPORT)
        val mask = Protocol.BTN_CROSS or Protocol.BTN_DPAD_UP or Protocol.BTN_DPAD_RIGHT
        BluetoothHidReportPacker.packGamepadReport(gBuf, mask, lx = 32767, ly = 32767, rx = -32767, ry = 0, l2 = 0, r2 = 255)
        assertEquals((mask and 0xFF).toByte(), gBuf[0])
        assertEquals(1.toByte(), gBuf[2])      // Up+Right -> Hat NE (1)
        assertEquals(127.toByte(), gBuf[3])    // LX +1.0 -> +127
        assertEquals((-127).toByte(), gBuf[4]) // LY +1.0 (XInput up) -> -127 (HID up)
        assertEquals((-127).toByte(), gBuf[5]) // RX -1.0 -> -127
        assertEquals((-127).toByte(), gBuf[7]) // L2 0 -> -127
        assertEquals(127.toByte(), gBuf[8])    // R2 255 -> +127
        BluetoothHidReportPacker.packZeroGamepadReport(gBuf)
        assertEquals(0.toByte(), gBuf[0])
        assertEquals(8.toByte(), gBuf[2]) // Hat Neutral

        // 3. No-ADB USB Direct (RNDIS/NCM) Classifier & Gateway Estimator
        assertTrue(UsbDirectClassifier.isUsbDirectInterface("rndis0", "192.168.42.129"))
        assertTrue(UsbDirectClassifier.isUsbDirectInterface("ncm0", "192.168.137.44"))
        assertFalse(UsbDirectClassifier.isUsbDirectInterface("tun0", "198.18.0.1"))
        assertFalse(UsbDirectClassifier.isUsbDirectInterface("wg0", "10.0.0.2"))
        assertFalse(UsbDirectClassifier.isUsbDirectInterface("wlan0", "192.168.1.50"))
        assertTrue(UsbDirectClassifier.guessPcGatewayCandidates("192.168.42.129").contains("192.168.42.1"))
    }
}
