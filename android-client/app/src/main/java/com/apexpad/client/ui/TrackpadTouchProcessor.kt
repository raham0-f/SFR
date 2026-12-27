package com.apexpad.client.ui

import com.apexpad.client.protocol.Protocol
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Pure Kotlin, zero-allocation precision touchpad gesture & relative-delta state machine.
 *
 * Guarantees:
 *  - Strict relative-delta tracking: ACTION_DOWN only records (lastX, lastY) and emits ZERO movement.
 *  - Instant Re-Anchoring on every finger-count transition (4 -> 3 -> 2 -> 1 -> 0) so PC cursor NEVER jumps.
 *  - Locked GestureState machine (IDLE -> ONE_FINGER -> TWO_FINGER -> THREE_FINGER -> FOUR_FINGER):
 *      * 1-Finger: cursor move, tap (Left Click), double-tap & hold (Click & Drag)
 *      * 2-Finger: vertical/horizontal scroll, 2-finger tap (Right Click)
 *      * 3-Finger (Windows 11):
 *          - Swipe UP: Task View (Win+Tab)
 *          - Swipe DOWN: Show/Hide Desktop (Win+D)
 *          - Swipe LEFT / RIGHT: Fast App Switcher (hold Alt + cycle Shift+Tab / Tab; release Alt on lift!)
 *          - Quick Tap: Windows Search (Win+S) or Middle Click (configurable)
 *      * 4-Finger (Windows 11):
 *          - Swipe LEFT / RIGHT: Switch Virtual Desktop (Win+Ctrl+Left / Win+Ctrl+Right)
 *          - Swipe UP: Task View (Win+Tab)
 *          - Swipe DOWN: Minimize All Windows (Win+M)
 *          - Quick Tap: Action Center / Quick Settings (Win+A)
 */
class TrackpadTouchProcessor {

    enum class GestureState {
        IDLE,
        ONE_FINGER,
        TWO_FINGER,
        THREE_FINGER,
        FOUR_FINGER
    }

    var sensitivity: Float = 1.35f
    var scrollScale: Float = 0.22f
    var showClickZones: Boolean = true
    var multiFingerGesturesEnabled: Boolean = true
    var threeFingerTapIsSearch: Boolean = true // true => Win+S, false => Middle Click

    private var widthPx: Float = 1000f
    private var heightPx: Float = 600f
    private var clickZoneTopY: Float = 510f
    private var tapSlopPx: Float = 14f
    private var doubleTapSlopPx: Float = 44f
    private var multiSwipeThresholdPx: Float = 45f
    private var altTabStepPx: Float = 40f

    // Fixed per-pointer role table (ZERO allocations)
    private val pointerRole = IntArray(MAX_POINTERS) { ROLE_NONE }

    // Locked multi-finger gesture state
    var gestureState: GestureState = GestureState.IDLE
        private set
    private var peakPadFingers: Int = 0

    // Primary 1-finger tracking state
    private var primaryPadPid: Int = -1
    private var lastX: Float = 0f
    private var lastY: Float = 0f
    private var downX: Float = 0f
    private var downY: Float = 0f
    private var downTimeMs: Long = 0L
    private var singleFingerMoved: Boolean = false
    private var everHadMultiFinger: Boolean = false

    // Fractional sub-pixel cursor & scroll accumulators
    private var remCursorX: Float = 0f
    private var remCursorY: Float = 0f
    private var remScrollX: Float = 0f
    private var remScrollY: Float = 0f

    // Two-finger scroll & tap state
    private var twoFingerActive: Boolean = false
    private var twoFingerMoved: Boolean = false
    private var twoFingerDownMs: Long = 0L
    private var twoFingerDownMidX: Float = 0f
    private var twoFingerDownMidY: Float = 0f
    private var lastMidX: Float = 0f
    private var lastMidY: Float = 0f
    private var pendingRightTap: Boolean = false

    // Three-finger / Four-finger gesture state
    private var multiFingerDownMs: Long = 0L
    private var multiAnchorX: Float = 0f
    private var multiAnchorY: Float = 0f
    private var multiCurX: Float = 0f
    private var multiCurY: Float = 0f
    private var multiMovedBeyondSlop: Boolean = false
    private var multiSwipeFired: Boolean = false
    private var altTabActive: Boolean = false
    private var altTabLastStepX: Float = 0f

    // Double-tap & hold (Click & Drag) state
    private var lastSingleTapUpMs: Long = 0L
    private var lastSingleTapUpX: Float = 0f
    private var lastSingleTapUpY: Float = 0f
    private var clickDragHeld: Boolean = false

    // ---- Outputs read immediately by TrackpadView (zero allocations) ----
    var outDx: Int = 0
        private set
    var outDy: Int = 0
        private set
    var outScrollX: Int = 0
        private set
    var outScrollY: Int = 0
        private set
    var outMouseButtons: Int = 0
        private set
    var outLeftTapPulse: Boolean = false
        private set
    var outRightTapPulse: Boolean = false
        private set
    var outMiddleTapPulse: Boolean = false
        private set
    var isLeftZonePressed: Boolean = false
        private set
    var isRightZonePressed: Boolean = false
        private set
    var activePadFingerCount: Int = 0
        private set

    // Pre-allocated event ring emitted per touch frame (ZERO GC!)
    val outGestureEvents: IntArray = IntArray(MAX_EVENTS_PER_FRAME)
    var outGestureEventCount: Int = 0
        private set

    val isAltTabSessionActive: Boolean
        get() = altTabActive

    fun configureSurface(widthPx: Float, heightPx: Float, density: Float, clickZoneHeightPx: Float) {
        this.widthPx = widthPx.coerceAtLeast(1f)
        this.heightPx = heightPx.coerceAtLeast(1f)
        this.clickZoneTopY = (heightPx - clickZoneHeightPx).coerceAtLeast(0f)
        this.tapSlopPx = 10f * density
        this.doubleTapSlopPx = 36f * density
        this.multiSwipeThresholdPx = 45f * density
        this.altTabStepPx = 40f * density
    }

    fun resetAll() {
        val hadAltTab = altTabActive
        for (i in 0 until MAX_POINTERS) pointerRole[i] = ROLE_NONE
        gestureState = GestureState.IDLE
        peakPadFingers = 0
        primaryPadPid = -1
        lastX = 0f
        lastY = 0f
        downX = 0f
        downY = 0f
        downTimeMs = 0L
        twoFingerActive = false
        twoFingerMoved = false
        twoFingerDownMs = 0L
        pendingRightTap = false
        multiFingerDownMs = 0L
        multiAnchorX = 0f
        multiAnchorY = 0f
        multiCurX = 0f
        multiCurY = 0f
        multiMovedBeyondSlop = false
        multiSwipeFired = false
        altTabActive = false
        altTabLastStepX = 0f
        clickDragHeld = false
        lastSingleTapUpMs = 0L
        singleFingerMoved = false
        everHadMultiFinger = false
        remCursorX = 0f
        remCursorY = 0f
        remScrollX = 0f
        remScrollY = 0f
        clearEventOutputs()
        if (hadAltTab) {
            emitGestureEvent(GESTURE_ALT_TAB_END)
        }
        outMouseButtons = 0
        isLeftZonePressed = false
        isRightZonePressed = false
        activePadFingerCount = 0
    }

    /**
     * Processes one touch frame using pure primitive arrays (ZERO allocations).
     */
    fun processTouchEvent(
        actionMasked: Int,
        actionIndex: Int,
        pointerCount: Int,
        pointerIds: IntArray,
        xs: FloatArray,
        ys: FloatArray,
        eventTimeMs: Long
    ) {
        clearEventOutputs()

        when (actionMasked) {
            ACTION_DOWN -> {
                // Wipe stale roles if an Android notification/overlay swallowed an earlier ACTION_UP!
                if (altTabActive) {
                    altTabActive = false
                    emitGestureEvent(GESTURE_ALT_TAB_END)
                }
                for (i in 0 until MAX_POINTERS) pointerRole[i] = ROLE_NONE
                gestureState = GestureState.IDLE
                peakPadFingers = 0
                primaryPadPid = -1
                twoFingerActive = false
                twoFingerMoved = false
                pendingRightTap = false
                multiMovedBeyondSlop = false
                multiSwipeFired = false
                clickDragHeld = false
                remCursorX = 0f
                remCursorY = 0f
                remScrollX = 0f
                remScrollY = 0f

                if (actionIndex in 0 until pointerCount) {
                    val pid = pointerIds[actionIndex]
                    val x = xs[actionIndex]
                    val y = ys[actionIndex]
                    if (pid in 0 until MAX_POINTERS && x.isFinite() && y.isFinite()) {
                        val role = classifyTouchZone(x, y)
                        pointerRole[pid] = role
                        if (role == ROLE_PAD) {
                            onPadPointerDown(pid, x, y, pointerCount, pointerIds, xs, ys, eventTimeMs)
                        }
                    }
                }
            }

            ACTION_POINTER_DOWN -> {
                if (actionIndex in 0 until pointerCount) {
                    val pid = pointerIds[actionIndex]
                    val x = xs[actionIndex]
                    val y = ys[actionIndex]
                    if (pid in 0 until MAX_POINTERS && x.isFinite() && y.isFinite()) {
                        val role = classifyTouchZone(x, y)
                        pointerRole[pid] = role
                        if (role == ROLE_PAD) {
                            onPadPointerDown(pid, x, y, pointerCount, pointerIds, xs, ys, eventTimeMs)
                        }
                    }
                }
            }

            ACTION_MOVE -> {
                handlePadMove(pointerCount, pointerIds, xs, ys)
            }

            ACTION_UP, ACTION_POINTER_UP -> {
                if (actionIndex in 0 until pointerCount) {
                    val pid = pointerIds[actionIndex]
                    if (pid in 0 until MAX_POINTERS) {
                        val prevRole = pointerRole[pid]
                        pointerRole[pid] = ROLE_NONE
                        if (prevRole == ROLE_PAD) {
                            onPadPointerUp(pid, actionIndex, pointerCount, pointerIds, xs, ys, eventTimeMs)
                        }
                    }
                }
            }

            ACTION_CANCEL -> {
                resetAll()
                return
            }
        }

        recomputeMouseButtonsAndCounts(actionMasked, actionIndex, pointerCount, pointerIds)
    }

    private fun clearEventOutputs() {
        outDx = 0
        outDy = 0
        outScrollX = 0
        outScrollY = 0
        outLeftTapPulse = false
        outRightTapPulse = false
        outMiddleTapPulse = false
        outGestureEventCount = 0
    }

    private fun emitGestureEvent(ev: Int) {
        if (outGestureEventCount < MAX_EVENTS_PER_FRAME) {
            outGestureEvents[outGestureEventCount++] = ev
        }
    }

    private fun classifyTouchZone(x: Float, y: Float): Int {
        if (showClickZones && y >= clickZoneTopY) {
            return if (x < widthPx * 0.5f) ROLE_BTN_LEFT else ROLE_BTN_RIGHT
        }
        return ROLE_PAD
    }

    private fun onPadPointerDown(
        pid: Int,
        x: Float,
        y: Float,
        pointerCount: Int,
        pointerIds: IntArray,
        xs: FloatArray,
        ys: FloatArray,
        nowMs: Long
    ) {
        val padCount = countActivePadPointers(pointerCount, pointerIds, excludeIndex = -1)
        if (padCount > peakPadFingers) peakPadFingers = padCount

        if (padCount == 1) {
            // 0 -> 1 pad finger: record anchor ONLY, emit ZERO movement!
            gestureState = GestureState.ONE_FINGER
            primaryPadPid = pid
            lastX = x
            lastY = y
            downX = x
            downY = y
            downTimeMs = nowMs
            singleFingerMoved = false
            everHadMultiFinger = false
            twoFingerActive = false
            twoFingerMoved = false
            pendingRightTap = false
            remCursorX = 0f
            remCursorY = 0f

            // Double-tap & hold => Click & Drag!
            val sinceLastTap = nowMs - lastSingleTapUpMs
            if (sinceLastTap in 1L..DOUBLE_TAP_WINDOW_MS &&
                hypot(x - lastSingleTapUpX, y - lastSingleTapUpY) <= doubleTapSlopPx
            ) {
                clickDragHeld = true
            }
        } else if (padCount == 2) {
            // 1 -> 2 pad fingers: enter 2-finger gesture mode & anchor midpoint with ZERO cursor jump!
            everHadMultiFinger = true
            clickDragHeld = false
            if (peakPadFingers < 3) {
                gestureState = GestureState.TWO_FINGER
                twoFingerActive = true
                twoFingerMoved = false
                twoFingerDownMs = nowMs
                pendingRightTap = false
                remCursorX = 0f
                remCursorY = 0f
                remScrollX = 0f
                remScrollY = 0f

                if (computePadCentroid(pointerCount, pointerIds, xs, ys, excludeIndex = -1, maxCount = 2)) {
                    twoFingerDownMidX = lastMidX
                    twoFingerDownMidY = lastMidY
                }
            }
        } else if (padCount == 3 && multiFingerGesturesEnabled) {
            // 2 -> 3 pad fingers: lock into THREE_FINGER gesture state (cancel scroll/cursor/click!)
            everHadMultiFinger = true
            clickDragHeld = false
            twoFingerActive = false
            pendingRightTap = false
            remCursorX = 0f
            remCursorY = 0f
            remScrollX = 0f
            remScrollY = 0f
            if (peakPadFingers < 4) {
                gestureState = GestureState.THREE_FINGER
                multiFingerDownMs = nowMs
                multiMovedBeyondSlop = false
                multiSwipeFired = false
                if (computePadCentroid(pointerCount, pointerIds, xs, ys, excludeIndex = -1, maxCount = 3)) {
                    multiAnchorX = lastMidX
                    multiAnchorY = lastMidY
                    multiCurX = lastMidX
                    multiCurY = lastMidY
                    altTabLastStepX = lastMidX
                }
            }
        } else if (padCount >= 4 && multiFingerGesturesEnabled) {
            // 3 -> 4 pad fingers: lock into FOUR_FINGER gesture state (if Alt+Tab was active, end it cleanly!)
            if (altTabActive) {
                altTabActive = false
                emitGestureEvent(GESTURE_ALT_TAB_END)
            }
            everHadMultiFinger = true
            clickDragHeld = false
            twoFingerActive = false
            pendingRightTap = false
            remCursorX = 0f
            remCursorY = 0f
            remScrollX = 0f
            remScrollY = 0f
            gestureState = GestureState.FOUR_FINGER
            multiFingerDownMs = nowMs
            multiMovedBeyondSlop = false
            multiSwipeFired = false
            if (computePadCentroid(pointerCount, pointerIds, xs, ys, excludeIndex = -1, maxCount = 4)) {
                multiAnchorX = lastMidX
                multiAnchorY = lastMidY
                multiCurX = lastMidX
                multiCurY = lastMidY
            }
        }
    }

    private fun handlePadMove(
        pointerCount: Int,
        pointerIds: IntArray,
        xs: FloatArray,
        ys: FloatArray
    ) {
        val padCount = countActivePadPointers(pointerCount, pointerIds, excludeIndex = -1)

        // ---- 4-Finger Windows 11 Gestures ----
        if (multiFingerGesturesEnabled && gestureState == GestureState.FOUR_FINGER) {
            if (padCount >= 4 && computePadCentroid(pointerCount, pointerIds, xs, ys, excludeIndex = -1, maxCount = 4)) {
                multiCurX = lastMidX
                multiCurY = lastMidY
                val dx = multiCurX - multiAnchorX
                val dy = multiCurY - multiAnchorY
                if (!multiMovedBeyondSlop && hypot(dx, dy) >= tapSlopPx) {
                    multiMovedBeyondSlop = true
                }
                if (!multiSwipeFired) {
                    val ax = abs(dx)
                    val ay = abs(dy)
                    if (ax >= multiSwipeThresholdPx && ax >= ay * 1.15f) {
                        multiSwipeFired = true
                        emitGestureEvent(if (dx > 0f) GESTURE_4F_SWIPE_RIGHT else GESTURE_4F_SWIPE_LEFT)
                    } else if (ay >= multiSwipeThresholdPx && ay >= ax * 1.15f) {
                        multiSwipeFired = true
                        emitGestureEvent(if (dy < 0f) GESTURE_4F_SWIPE_UP else GESTURE_4F_SWIPE_DOWN)
                    }
                }
            }
            return
        }

        // ---- 3-Finger Windows 11 Gestures ----
        if (multiFingerGesturesEnabled && gestureState == GestureState.THREE_FINGER) {
            if (padCount >= 3 && computePadCentroid(pointerCount, pointerIds, xs, ys, excludeIndex = -1, maxCount = 3)) {
                multiCurX = lastMidX
                multiCurY = lastMidY
                val dx = multiCurX - multiAnchorX
                val dy = multiCurY - multiAnchorY
                if (!multiMovedBeyondSlop && hypot(dx, dy) >= tapSlopPx) {
                    multiMovedBeyondSlop = true
                }

                if (altTabActive) {
                    // Continuous horizontal slide cycles Alt+Tab / Alt+Shift+Tab while Alt remains held!
                    val stepDx = multiCurX - altTabLastStepX
                    if (stepDx >= altTabStepPx) {
                        altTabLastStepX = multiCurX
                        emitGestureEvent(GESTURE_3F_ALT_TAB_STEP_RIGHT)
                    } else if (stepDx <= -altTabStepPx) {
                        altTabLastStepX = multiCurX
                        emitGestureEvent(GESTURE_3F_ALT_TAB_STEP_LEFT)
                    }
                } else if (!multiSwipeFired) {
                    val ax = abs(dx)
                    val ay = abs(dy)
                    if (ax >= multiSwipeThresholdPx && ax >= ay * 1.15f) {
                        multiSwipeFired = true
                        altTabActive = true
                        altTabLastStepX = multiCurX
                        emitGestureEvent(if (dx > 0f) GESTURE_3F_ALT_TAB_START_RIGHT else GESTURE_3F_ALT_TAB_START_LEFT)
                    } else if (ay >= multiSwipeThresholdPx && ay >= ax * 1.15f) {
                        multiSwipeFired = true
                        emitGestureEvent(if (dy < 0f) GESTURE_3F_SWIPE_UP else GESTURE_3F_SWIPE_DOWN)
                    }
                }
            }
            return
        }

        // Block stray cursor/scroll while lifting fingers down after a 3/4-finger gesture!
        if (multiFingerGesturesEnabled && peakPadFingers >= 3) {
            return
        }

        // ---- 2-Finger Scroll ----
        if (padCount >= 2 && twoFingerActive) {
            val prevMidX = lastMidX
            val prevMidY = lastMidY
            if (computePadCentroid(pointerCount, pointerIds, xs, ys, excludeIndex = -1, maxCount = 2)) {
                val dmx = lastMidX - prevMidX
                val dmy = lastMidY - prevMidY
                if (!twoFingerMoved) {
                    val total = hypot(lastMidX - twoFingerDownMidX, lastMidY - twoFingerDownMidY)
                    if (total >= tapSlopPx) {
                        twoFingerMoved = true
                    }
                }
                if (twoFingerMoved) {
                    if (!remScrollX.isFinite()) remScrollX = 0f
                    if (!remScrollY.isFinite()) remScrollY = 0f
                    val sy = dmy * scrollScale + remScrollY
                    val sx = dmx * scrollScale + remScrollX
                    if (sy.isFinite() && sx.isFinite()) {
                        val isy = sy.toInt()
                        val isx = sx.toInt()
                        remScrollY = sy - isy
                        remScrollX = sx - isx
                        outScrollY = isy
                        outScrollX = isx
                    }
                }
            }
            return
        }

        // ---- 1-Finger Cursor Move ----
        if (padCount == 1 && primaryPadPid >= 0) {
            val idx = findPointerIndex(primaryPadPid, pointerCount, pointerIds)
            if (idx >= 0) {
                val curX = xs[idx]
                val curY = ys[idx]
                val rawDx = curX - lastX
                val rawDy = curY - lastY
                lastX = curX
                lastY = curY

                if (!singleFingerMoved && hypot(curX - downX, curY - downY) >= tapSlopPx) {
                    singleFingerMoved = true
                }

                if (singleFingerMoved || clickDragHeld || everHadMultiFinger) {
                    if (!remCursorX.isFinite()) remCursorX = 0f
                    if (!remCursorY.isFinite()) remCursorY = 0f
                    val scaledX = rawDx * sensitivity + remCursorX
                    val scaledY = rawDy * sensitivity + remCursorY
                    if (scaledX.isFinite() && scaledY.isFinite()) {
                        val ix = scaledX.toInt()
                        val iy = scaledY.toInt()
                        remCursorX = scaledX - ix
                        remCursorY = scaledY - iy
                        outDx = ix
                        outDy = iy
                    } else {
                        remCursorX = 0f
                        remCursorY = 0f
                    }
                }
            }
        }
    }

    private fun onPadPointerUp(
        liftedPid: Int,
        liftedIndex: Int,
        pointerCount: Int,
        pointerIds: IntArray,
        xs: FloatArray,
        ys: FloatArray,
        nowMs: Long
    ) {
        val remainingPadCount = countActivePadPointers(pointerCount, pointerIds, excludeIndex = liftedIndex)

        // Release held Alt immediately whenever 3-finger Alt+Tab drops below 3 fingers!
        if (altTabActive && remainingPadCount < 3) {
            altTabActive = false
            emitGestureEvent(GESTURE_ALT_TAB_END)
        }

        if (remainingPadCount == 0) {
            // All pad fingers lifted -> check tap recognition for the gesture peak
            if (multiFingerGesturesEnabled && peakPadFingers >= 3) {
                if (!multiSwipeFired && !multiMovedBeyondSlop &&
                    (nowMs - multiFingerDownMs) <= MULTI_FINGER_TAP_MS
                ) {
                    if (peakPadFingers >= 4) {
                        emitGestureEvent(GESTURE_4F_TAP)
                    } else {
                        if (threeFingerTapIsSearch) {
                            emitGestureEvent(GESTURE_3F_TAP_SEARCH)
                        } else {
                            outMiddleTapPulse = true
                            emitGestureEvent(GESTURE_3F_TAP_MIDDLE_CLICK)
                        }
                    }
                }
            } else if (clickDragHeld) {
                clickDragHeld = false
            } else if (pendingRightTap && !twoFingerMoved && (nowMs - twoFingerDownMs) <= TWO_FINGER_TAP_MS) {
                outRightTapPulse = true
            } else if (!everHadMultiFinger && !singleFingerMoved && (nowMs - downTimeMs) <= SINGLE_TAP_MS) {
                outLeftTapPulse = true
                lastSingleTapUpMs = nowMs
                lastSingleTapUpX = lastX
                lastSingleTapUpY = lastY
            }

            gestureState = GestureState.IDLE
            peakPadFingers = 0
            primaryPadPid = -1
            twoFingerActive = false
            twoFingerMoved = false
            pendingRightTap = false
            multiMovedBeyondSlop = false
            multiSwipeFired = false
            remCursorX = 0f
            remCursorY = 0f
            remScrollX = 0f
            remScrollY = 0f
        } else if (remainingPadCount == 1) {
            // 2+ -> 1 pad finger: CRITICAL RE-ANCHOR to exact surviving finger so cursor NEVER jumps!
            if (peakPadFingers == 2 && twoFingerActive && !twoFingerMoved &&
                (nowMs - twoFingerDownMs) <= TWO_FINGER_TAP_MS
            ) {
                pendingRightTap = true
            }
            twoFingerActive = false
            remCursorX = 0f
            remCursorY = 0f
            remScrollX = 0f
            remScrollY = 0f
            if (peakPadFingers < 3) {
                gestureState = GestureState.ONE_FINGER
            }

            for (i in 0 until pointerCount) {
                if (i == liftedIndex) continue
                val pid = pointerIds[i]
                if (pid in 0 until MAX_POINTERS && pointerRole[pid] == ROLE_PAD) {
                    primaryPadPid = pid
                    lastX = xs[i]
                    lastY = ys[i]
                    downX = xs[i]
                    downY = ys[i]
                    break
                }
            }
        } else {
            // 3+ -> 2+ pad fingers: re-anchor centroid cleanly to surviving fingers!
            remScrollX = 0f
            remScrollY = 0f
            computePadCentroid(pointerCount, pointerIds, xs, ys, excludeIndex = liftedIndex, maxCount = remainingPadCount)
            if (primaryPadPid == liftedPid) {
                primaryPadPid = -1
            }
        }
    }

    private fun recomputeMouseButtonsAndCounts(
        actionMasked: Int,
        actionIndex: Int,
        pointerCount: Int,
        pointerIds: IntArray
    ) {
        val liftedIdx = if (actionMasked == ACTION_UP || actionMasked == ACTION_POINTER_UP) actionIndex else -1
        var leftZone = false
        var rightZone = false
        var padCount = 0

        for (i in 0 until pointerCount) {
            if (i == liftedIdx) continue
            val pid = pointerIds[i]
            if (pid !in 0 until MAX_POINTERS) continue
            when (pointerRole[pid]) {
                ROLE_PAD -> padCount++
                ROLE_BTN_LEFT -> leftZone = true
                ROLE_BTN_RIGHT -> rightZone = true
            }
        }

        isLeftZonePressed = leftZone
        isRightZonePressed = rightZone
        activePadFingerCount = padCount

        var buttons = 0
        if (leftZone || clickDragHeld) buttons = buttons or Protocol.MOUSE_BTN_LEFT
        if (rightZone) buttons = buttons or Protocol.MOUSE_BTN_RIGHT
        outMouseButtons = buttons
    }

    private fun countActivePadPointers(
        pointerCount: Int,
        pointerIds: IntArray,
        excludeIndex: Int
    ): Int {
        var count = 0
        for (i in 0 until pointerCount) {
            if (i == excludeIndex) continue
            val pid = pointerIds[i]
            if (pid in 0 until MAX_POINTERS && pointerRole[pid] == ROLE_PAD) {
                count++
            }
        }
        return count
    }

    private fun computePadCentroid(
        pointerCount: Int,
        pointerIds: IntArray,
        xs: FloatArray,
        ys: FloatArray,
        excludeIndex: Int,
        maxCount: Int
    ): Boolean {
        var found = 0
        var sumX = 0f
        var sumY = 0f
        for (i in 0 until pointerCount) {
            if (i == excludeIndex) continue
            val pid = pointerIds[i]
            if (pid in 0 until MAX_POINTERS && pointerRole[pid] == ROLE_PAD) {
                sumX += xs[i]
                sumY += ys[i]
                found++
                if (found == maxCount) break
            }
        }
        if (found == 0) return false
        lastMidX = sumX / found.toFloat()
        lastMidY = sumY / found.toFloat()
        return true
    }

    private fun findPointerIndex(targetPid: Int, pointerCount: Int, pointerIds: IntArray): Int {
        for (i in 0 until pointerCount) {
            if (pointerIds[i] == targetPid) return i
        }
        return -1
    }

    companion object {
        const val MAX_POINTERS: Int = 16
        const val MAX_EVENTS_PER_FRAME: Int = 4

        private const val ROLE_NONE: Int = 0
        private const val ROLE_PAD: Int = 1
        private const val ROLE_BTN_LEFT: Int = 2
        private const val ROLE_BTN_RIGHT: Int = 3

        const val ACTION_DOWN: Int = 0
        const val ACTION_UP: Int = 1
        const val ACTION_MOVE: Int = 2
        const val ACTION_CANCEL: Int = 3
        const val ACTION_POINTER_DOWN: Int = 5
        const val ACTION_POINTER_UP: Int = 6

        const val SINGLE_TAP_MS: Long = 200L
        const val TWO_FINGER_TAP_MS: Long = 240L
        const val MULTI_FINGER_TAP_MS: Long = 260L
        const val DOUBLE_TAP_WINDOW_MS: Long = 260L

        // Native Windows 11 3-Finger & 4-Finger Gesture Event IDs
        const val GESTURE_NONE: Int = 0
        const val GESTURE_3F_SWIPE_UP: Int = 1              // Win + Tab (Task View)
        const val GESTURE_3F_SWIPE_DOWN: Int = 2            // Win + D (Show/Hide Desktop)
        const val GESTURE_3F_ALT_TAB_START_RIGHT: Int = 3   // Hold LAlt + Tap Tab
        const val GESTURE_3F_ALT_TAB_START_LEFT: Int = 4    // Hold LAlt + Tap Shift+Tab
        const val GESTURE_3F_ALT_TAB_STEP_RIGHT: Int = 5    // Tap Tab while Alt held
        const val GESTURE_3F_ALT_TAB_STEP_LEFT: Int = 6     // Tap Shift+Tab while Alt held
        const val GESTURE_ALT_TAB_END: Int = 7              // Release LAlt
        const val GESTURE_3F_TAP_SEARCH: Int = 8            // Win + S (Windows Search)
        const val GESTURE_3F_TAP_MIDDLE_CLICK: Int = 9      // Middle Mouse Click
        const val GESTURE_4F_SWIPE_LEFT: Int = 10           // Win + Ctrl + Left (Prev Desktop)
        const val GESTURE_4F_SWIPE_RIGHT: Int = 11          // Win + Ctrl + Right (Next Desktop)
        const val GESTURE_4F_SWIPE_UP: Int = 12             // Win + Tab (Task View)
        const val GESTURE_4F_SWIPE_DOWN: Int = 13           // Win + M (Minimize All)
        const val GESTURE_4F_TAP: Int = 14                  // Win + A (Action Center / Quick Settings)
    }
}
