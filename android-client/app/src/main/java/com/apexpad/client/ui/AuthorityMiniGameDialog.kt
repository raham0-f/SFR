package com.apexpad.client.ui

import android.animation.ValueAnimator
import android.app.Dialog
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.animation.DecelerateInterpolator
import android.widget.LinearLayout
import android.widget.TextView
import com.apexpad.client.network.ApexPadRuntime
import com.apexpad.client.protocol.Protocol
import com.apexpad.client.theme.ApexTheme
import kotlin.math.min
import kotlin.math.sin

/**
 * Custom 3D-Styled Minimalist Rounded Die View (SFR v2.8 Part 4 — ZERO Emojis!).
 *
 * Strictly adheres to the 4-color dual-accent palette (White/Black + Turquoise in Light / Bright Red in Dark).
 * Supports smooth 650ms cubic-deceleration tumbling animation with rhythmic haptic ticks.
 */
class VectorDiceView(context: Context) : View(context) {

    private val density = resources.displayMetrics.density
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2f * density }
    private val pipPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val rect = RectF()
    private val shadowRect = RectF()

    var faceValue: Int = 1
        set(value) {
            field = value.coerceIn(1, 6)
            invalidate()
        }
    var isWinner: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    private var animAngleDeg: Float = 0f
    private var animScale: Float = 1f
    private var animator: ValueAnimator? = null
    private var lastHapticStep: Int = -1

    fun playTumbleTo(finalFace: Int, winner: Boolean) {
        animator?.cancel()
        lastHapticStep = -1
        isWinner = false
        val target = finalFace.coerceIn(1, 6)
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 650L
            interpolator = DecelerateInterpolator(2.2f)
            addUpdateListener { va ->
                val t = va.animatedValue as Float
                animAngleDeg = (1f - t) * 540f
                animScale = 1f + 0.12f * sin(t * Math.PI).toFloat()
                val step = (t * 6f).toInt()
                if (step != lastHapticStep && t < 0.92f) {
                    lastHapticStep = step
                    faceValue = ((step * 2 + target) % 6) + 1
                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                }
                if (t >= 0.96f) {
                    faceValue = target
                    isWinner = winner
                }
                invalidate()
            }
            start()
        }
    }

    override fun onDraw(canvas: Canvas) {
        val pal = ApexTheme.current
        val size = min(width, height).toFloat()
        if (size <= 4f) return
        val cx = width * 0.5f
        val cy = height * 0.5f
        val cube = size * 0.70f
        val half = cube * 0.5f
        val radius = cube * 0.22f

        canvas.save()
        canvas.translate(cx, cy)
        canvas.rotate(animAngleDeg)
        canvas.scale(animScale, animScale)

        // Subtle 3D bottom bevel shadow
        shadowRect.set(-half + 2f * density, -half + 4f * density, half + 2f * density, half + 5f * density)
        shadowPaint.color = if (pal.isLight) 0x1A0D0F12 else 0x55000000
        canvas.drawRoundRect(shadowRect, radius, radius, shadowPaint)

        // Rounded cube face
        rect.set(-half, -half, half, half)
        bodyPaint.color = if (isWinner) pal.accent else pal.cardSub
        canvas.drawRoundRect(rect, radius, radius, bodyPaint)
        borderPaint.color = if (isWinner) pal.accentGlow else pal.borderBright
        canvas.drawRoundRect(rect, radius, radius, borderPaint)

        // Crisp high-contrast geometric pips
        pipPaint.color = if (isWinner) pal.onAccent else pal.textPrimary
        val pOff = half * 0.48f
        val pipR = cube * 0.095f
        fun pip(px: Float, py: Float) = canvas.drawCircle(px, py, pipR, pipPaint)

        when (faceValue) {
            1 -> pip(0f, 0f)
            2 -> { pip(-pOff, -pOff); pip(pOff, pOff) }
            3 -> { pip(-pOff, -pOff); pip(0f, 0f); pip(pOff, pOff) }
            4 -> { pip(-pOff, -pOff); pip(pOff, -pOff); pip(-pOff, pOff); pip(pOff, pOff) }
            5 -> { pip(-pOff, -pOff); pip(pOff, -pOff); pip(0f, 0f); pip(-pOff, pOff); pip(pOff, pOff) }
            6 -> {
                pip(-pOff, -pOff); pip(pOff, -pOff)
                pip(-pOff, 0f); pip(pOff, 0f)
                pip(-pOff, pOff); pip(pOff, pOff)
            }
        }
        canvas.restore()
    }
}

/**
 * Custom Geometric Vector Hand Illustration for Rock-Paper-Scissors (SFR v2.8 Part 4 — ZERO Emojis!).
 * Draws Closed Fist (Rock), Open Palm (Paper), or Two-Finger V (Scissors) strictly in the 4-color theme.
 */
class VectorRpsHandView(
    context: Context,
    var move: Int = Protocol.RPS_MOVE_ROCK
) : View(context) {

    private val density = resources.displayMetrics.density
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.0f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val rect = RectF()
    private val path = Path()

    var selectedHighlight: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    override fun onDraw(canvas: Canvas) {
        val pal = ApexTheme.current
        val s = min(width, height).toFloat()
        if (s <= 4f) return
        val cx = width * 0.5f
        val cy = height * 0.5f
        val r = s * 0.34f

        fillPaint.color = if (selectedHighlight) pal.accentTint else pal.cardSub
        strokePaint.color = if (selectedHighlight) pal.accent else pal.textPrimary

        when (move) {
            Protocol.RPS_MOVE_ROCK -> {
                // Closed Geometric Fist
                rect.set(cx - r * 0.85f, cy - r * 0.55f, cx + r * 0.85f, cy + r * 0.82f)
                canvas.drawRoundRect(rect, r * 0.38f, r * 0.38f, fillPaint)
                canvas.drawRoundRect(rect, r * 0.38f, r * 0.38f, strokePaint)
                // Knuckle crease dividers + tucked thumb line
                for (i in -1..1) {
                    val kx = cx + i * r * 0.36f
                    canvas.drawLine(kx, cy - r * 0.52f, kx, cy - r * 0.04f, strokePaint)
                }
                canvas.drawLine(cx - r * 0.48f, cy + r * 0.20f, cx + r * 0.25f, cy + r * 0.20f, strokePaint)
            }
            Protocol.RPS_MOVE_PAPER -> {
                // Open Geometric Palm with 4 extended fingers + thumb
                rect.set(cx - r * 0.68f, cy - r * 0.08f, cx + r * 0.68f, cy + r * 0.88f)
                canvas.drawRoundRect(rect, r * 0.32f, r * 0.32f, fillPaint)
                canvas.drawRoundRect(rect, r * 0.32f, r * 0.32f, strokePaint)
                val xs = floatArrayOf(-0.48f, -0.16f, 0.16f, 0.48f)
                val tops = floatArrayOf(-0.84f, -0.98f, -0.94f, -0.74f)
                for (i in 0..3) {
                    val fx = cx + xs[i] * r
                    canvas.drawLine(fx, cy - r * 0.08f, fx, cy + tops[i] * r, strokePaint)
                }
                // Extended thumb on left
                canvas.drawLine(cx - r * 0.66f, cy + r * 0.46f, cx - r * 1.02f, cy + r * 0.02f, strokePaint)
            }
            Protocol.RPS_MOVE_SCISSORS -> {
                // Two-Finger V Scissors Illustration
                rect.set(cx - r * 0.62f, cy - r * 0.05f, cx + r * 0.62f, cy + r * 0.86f)
                canvas.drawRoundRect(rect, r * 0.34f, r * 0.34f, fillPaint)
                canvas.drawRoundRect(rect, r * 0.34f, r * 0.34f, strokePaint)
                // Crisp V index & middle fingers
                canvas.drawLine(cx - r * 0.16f, cy - r * 0.06f, cx - r * 0.54f, cy - r * 0.96f, strokePaint)
                canvas.drawLine(cx + r * 0.16f, cy - r * 0.06f, cx + r * 0.54f, cy - r * 0.96f, strokePaint)
                // Folded ring/pinky arc
                path.reset()
                path.moveTo(cx + r * 0.14f, cy + r * 0.25f)
                path.lineTo(cx + r * 0.48f, cy + r * 0.25f)
                canvas.drawPath(path, strokePaint)
            }
            else -> {
                canvas.drawCircle(cx, cy, r * 0.5f, strokePaint)
            }
        }
    }
}

/**
 * Interactive Modal for Graphical Authority Mini-Games: Dice Roll & Rock-Paper-Scissors (SFR v2.8 Part 4).
 */
class AuthorityMiniGameDialog(
    context: Context,
    private val roster: ApexPadRuntime.RosterSnapshot,
    private val onAcceptChallenge: (roundId: Int) -> Unit,
    private val onDeclineChallenge: (roundId: Int) -> Unit,
    private val onSubmitRpsMove: (roundId: Int, move: Int) -> Unit,
    private val onDismissed: () -> Unit
) : Dialog(context) {

    private val density = context.resources.displayMetrics.density
    private fun dp(v: Int): Int = (v * density + 0.5f).toInt()
    private val handler = Handler(Looper.getMainLooper())

    private val cardRoot: LinearLayout
    private val titleTv: TextView
    private val subtitleTv: TextView
    private val arenaRow: LinearLayout
    private val consentControlsRow: LinearLayout
    private val rpsControlsRow: LinearLayout
    private val countdownRing: TextView
    private val btnClose: TextView

    private var activeRoundId: Int = 0
    private var rpsSecondsLeft: Int = 8
    private var moveSubmitted: Boolean = false
    private var consentResponded: Boolean = false

    private val countdownTick = object : Runnable {
        override fun run() {
            if (rpsSecondsLeft > 0 && !moveSubmitted && !consentResponded) {
                rpsSecondsLeft--
                countdownRing.text = "${rpsSecondsLeft}s"
                handler.postDelayed(this, 1000L)
            }
        }
    }

    init {
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        setCancelable(true)

        val pal = ApexTheme.current
        cardRoot = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(22), dp(22), dp(22), dp(20))
            background = SoftTactileUi.surfaceDrawable(context, pal.card, pal.border, SoftTactileUi.SHEET_RADIUS_DP, pal.keyBevelTop)
        }

        titleTv = TextView(context).apply {
            text = "Authority Challenge"
            textSize = 18f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(pal.textPrimary)
            gravity = Gravity.CENTER
        }
        subtitleTv = TextView(context).apply {
            text = "Winner automatically becomes Reference"
            textSize = 12f
            setTextColor(pal.textSecondary)
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(4)
                bottomMargin = dp(16)
            }
        }
        countdownRing = TextView(context).apply {
            text = "8s"
            textSize = 13f
            fontFeatureSettings = "tnum"
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(pal.accent)
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(4), dp(12), dp(4))
            background = SoftTactileUi.surfaceDrawable(context, pal.accentTint, pal.accent, 999f)
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(12)
            }
        }
        arenaRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(16)
            }
        }
        consentControlsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(14)
            }
        }
        rpsControlsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(14)
            }
        }
        btnClose = SoftTactileUi.createTactileButton(context, "Close", primaryAccent = false, capsule = true, textSizeSp = 12.5f) {
            dismiss()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(dp(140), dp(40))
        }

        cardRoot.addView(titleTv)
        cardRoot.addView(subtitleTv)
        cardRoot.addView(countdownRing)
        cardRoot.addView(arenaRow)
        cardRoot.addView(consentControlsRow)
        cardRoot.addView(rpsControlsRow)
        cardRoot.addView(btnClose)

        setContentView(cardRoot)
        setOnDismissListener {
            handler.removeCallbacksAndMessages(null)
            onDismissed()
        }
    }

    override fun onStart() {
        super.onStart()
        val widthPx = (context.resources.displayMetrics.widthPixels * 0.90f).toInt()
        window?.setLayout(widthPx, ViewGroup.LayoutParams.WRAP_CONTENT)
        SoftTactileUi.animateSheetSlideUp(cardRoot)
    }

    fun applyGameEvent(pkt: Protocol.AuthorityMiniGame) {
        val pal = ApexTheme.current
        when (pkt.command) {
            Protocol.AUTH_CMD_INVITE_GAME -> {
                activeRoundId = pkt.roundId
                moveSubmitted = false
                consentResponded = false
                val awaitingConsent = (pkt.flags and Protocol.AUTH_FLAG_AWAITING_CONSENT) != 0
                if (awaitingConsent) {
                    // SFR v2.8.1 Fix 5: Mandatory explicit consent UI before any roll or RPS starts!
                    rpsControlsRow.visibility = View.GONE
                    arenaRow.removeAllViews()
                    val gameTitle = if (pkt.gameType == Protocol.AUTH_GAME_DICE) "Dice Roll" else "Rock · Paper · Scissors"
                    val requester = pkt.label.ifBlank { nameForDevice(pkt.targetDeviceId) }
                    val iAmRequester = (pkt.targetDeviceId == roster.myDeviceId)
                    titleTv.text = "Consent Required: $gameTitle"
                    subtitleTv.text = if (iAmRequester) {
                        "Waiting for Reference & peer approval before starting..."
                    } else {
                        "$requester wants to play $gameTitle for Reference authority"
                    }
                    rpsSecondsLeft = 15
                    countdownRing.text = "15s"
                    countdownRing.visibility = View.VISIBLE
                    handler.removeCallbacks(countdownTick)
                    handler.postDelayed(countdownTick, 1000L)
                    buildConsentButtons(iAmRequester)
                    consentControlsRow.visibility = View.VISIBLE
                    btnClose.visibility = View.GONE
                    return
                }

                // Consent complete -> proceed with active Dice or RPS round!
                consentControlsRow.visibility = View.GONE
                btnClose.visibility = View.VISIBLE
                if (pkt.gameType == Protocol.AUTH_GAME_DICE) {
                    titleTv.text = "Dice Roll for Reference"
                    subtitleTv.text = "Highest roll wins Reference authority"
                    countdownRing.visibility = View.GONE
                    rpsControlsRow.visibility = View.GONE
                    renderDiceArena(pkt.targetMask, pkt.results, winnerId = 0xFF, animate = false)
                } else if (pkt.gameType == Protocol.AUTH_GAME_RPS) {
                    val isRematch = (pkt.flags and Protocol.AUTH_FLAG_AUTO_REMATCH) != 0
                    titleTv.text = if (isRematch) "Tie — Rematch!" else "Rock · Paper · Scissors"
                    subtitleTv.text = "Pick your hand before the timer ends"
                    rpsSecondsLeft = 8
                    countdownRing.text = "8s"
                    countdownRing.visibility = View.VISIBLE
                    handler.removeCallbacks(countdownTick)
                    handler.postDelayed(countdownTick, 1000L)
                    arenaRow.removeAllViews()
                    buildRpsButtons(pal)
                    rpsControlsRow.visibility = View.VISIBLE
                }
            }

            Protocol.AUTH_CMD_GAME_CANCELLED,
            Protocol.AUTH_CMD_GAME_TIMEOUT -> {
                handler.removeCallbacks(countdownTick)
                dismiss()
            }

            Protocol.AUTH_CMD_ROUND_RESULT -> {
                handler.removeCallbacks(countdownTick)
                countdownRing.visibility = View.GONE
                consentControlsRow.visibility = View.GONE
                rpsControlsRow.visibility = View.GONE
                btnClose.visibility = View.VISIBLE
                val isTie = (pkt.flags and Protocol.AUTH_FLAG_IS_TIE) != 0
                if (pkt.gameType == Protocol.AUTH_GAME_DICE) {
                    titleTv.text = if (isTie) "Tie — Sudden-Death Reroll!" else "${pkt.label.ifBlank { "Winner" }} Wins!"
                    subtitleTv.text = if (isTie) "Rolling again automatically..." else "Transferring Reference authority"
                    renderDiceArena(pkt.targetMask, pkt.results, winnerId = pkt.winnerDeviceId, animate = true)
                } else if (pkt.gameType == Protocol.AUTH_GAME_RPS) {
                    titleTv.text = if (isTie) "Tie — Rematch!" else "${pkt.label.ifBlank { "Winner" }} Wins!"
                    subtitleTv.text = if (isTie) "Choose your hand again" else "Transferring Reference authority"
                    renderRpsRevealArena(pkt.targetMask, pkt.results, winnerId = pkt.winnerDeviceId)
                }
            }

            Protocol.AUTH_CMD_AUTHORITY_COMMIT -> {
                handler.removeCallbacks(countdownTick)
                consentControlsRow.visibility = View.GONE
                btnClose.visibility = View.VISIBLE
                val who = pkt.label.ifBlank { "Device ${pkt.newAuthorityId}" }
                titleTv.text = "$who is now Reference"
                subtitleTv.text = "Authority updated for all connected devices"
                // Subtle 400ms celebration pulse
                cardRoot.animate().scaleX(1.03f).scaleY(1.03f).setDuration(200L).withEndAction {
                    cardRoot.animate().scaleX(1f).scaleY(1f).setDuration(200L).start()
                }.start()
            }
        }
    }

    private fun buildConsentButtons(iAmRequester: Boolean) {
        consentControlsRow.removeAllViews()
        if (iAmRequester) {
            val btnCancel = SoftTactileUi.createTactileButton(context, "Cancel Invite", primaryAccent = false, capsule = true, textSizeSp = 12.5f) {
                if (consentResponded) return@createTactileButton
                consentResponded = true
                onDeclineChallenge(activeRoundId)
                dismiss()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(dp(160), dp(42))
            }
            consentControlsRow.addView(btnCancel)
            return
        }

        val btnDecline = SoftTactileUi.createTactileButton(context, "Decline", primaryAccent = false, capsule = true, textSizeSp = 12.5f) {
            if (consentResponded) return@createTactileButton
            consentResponded = true
            onDeclineChallenge(activeRoundId)
            dismiss()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(44), 1f).apply { marginEnd = dp(10) }
        }
        val btnAccept = SoftTactileUi.createTactileButton(context, "Accept", primaryAccent = true, capsule = true, textSizeSp = 12.5f) {
            if (consentResponded) return@createTactileButton
            consentResponded = true
            subtitleTv.text = "Accepted — starting game..."
            consentControlsRow.visibility = View.GONE
            onAcceptChallenge(activeRoundId)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(44), 1.2f)
        }
        consentControlsRow.addView(btnDecline)
        consentControlsRow.addView(btnAccept)
    }

    private fun buildRpsButtons(pal: com.apexpad.client.theme.ApexPalette) {
        rpsControlsRow.removeAllViews()
        val options = listOf(
            Triple(Protocol.RPS_MOVE_ROCK, "Rock", "Fist"),
            Triple(Protocol.RPS_MOVE_PAPER, "Paper", "Palm"),
            Triple(Protocol.RPS_MOVE_SCISSORS, "Scissors", "V")
        )
        for ((moveCode, name, _) in options) {
            val box = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(dp(10), dp(12), dp(10), dp(10))
                background = SoftTactileUi.surfaceDrawable(context, pal.cardSub, pal.border, SoftTactileUi.CARD_RADIUS_DP)
                isClickable = true
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dp(4); marginEnd = dp(4)
                }
                val hand = VectorRpsHandView(context, moveCode).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(46), dp(46))
                }
                addView(hand)
                addView(TextView(context).apply {
                    text = name
                    textSize = 11.5f
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    setTextColor(pal.textPrimary)
                    gravity = Gravity.CENTER
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        topMargin = dp(6)
                    }
                })
                SoftTactileUi.attachPressPhysics(this, hapticOnDown = true)
                setOnClickListener {
                    if (moveSubmitted) return@setOnClickListener
                    moveSubmitted = true
                    hand.selectedHighlight = true
                    background = SoftTactileUi.surfaceDrawable(context, pal.accentTint, pal.accent, SoftTactileUi.CARD_RADIUS_DP)
                    subtitleTv.text = "Locked $name — waiting for peer..."
                    onSubmitRpsMove(activeRoundId, moveCode)
                }
            }
            rpsControlsRow.addView(box)
        }
    }

    private fun renderDiceArena(mask: Int, rolls: IntArray, winnerId: Int, animate: Boolean) {
        val pal = ApexTheme.current
        arenaRow.removeAllViews()
        for (id in 0..4) {
            if ((mask and (1 shl id)) == 0) continue
            val col = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val die = VectorDiceView(context).apply {
                layoutParams = LinearLayout.LayoutParams(dp(64), dp(64))
            }
            val face = rolls.getOrElse(id) { 1 }.coerceIn(1, 6)
            val isWin = (id == winnerId)
            if (animate) die.playTumbleTo(face, isWin) else { die.faceValue = face; die.isWinner = isWin }
            col.addView(die)
            col.addView(TextView(context).apply {
                text = nameForDevice(id)
                textSize = 11f
                setTextColor(if (isWin) pal.accent else pal.textSecondary)
                gravity = Gravity.CENTER
                maxLines = 1
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(6)
                }
            })
            arenaRow.addView(col)
        }
    }

    private fun renderRpsRevealArena(mask: Int, moves: IntArray, winnerId: Int) {
        val pal = ApexTheme.current
        arenaRow.removeAllViews()
        for (id in 0..4) {
            if ((mask and (1 shl id)) == 0) continue
            val col = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val isWin = (id == winnerId)
            val hand = VectorRpsHandView(context, moves.getOrElse(id) { Protocol.RPS_MOVE_ROCK }).apply {
                selectedHighlight = isWin
                layoutParams = LinearLayout.LayoutParams(dp(62), dp(62))
            }
            // Synchronized 3-beat bounce reveal (500ms)
            hand.translationY = -dp(12).toFloat()
            hand.animate().translationY(0f).setDuration(500L).setInterpolator(DecelerateInterpolator(2f)).start()
            col.addView(hand)
            col.addView(TextView(context).apply {
                text = nameForDevice(id)
                textSize = 11f
                setTextColor(if (isWin) pal.accent else pal.textSecondary)
                gravity = Gravity.CENTER
                maxLines = 1
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(6)
                }
            })
            arenaRow.addView(col)
        }
    }

    private fun nameForDevice(id: Int): String =
        roster.entries.firstOrNull { it.deviceId == id }?.name?.ifBlank { "Device $id" } ?: "Device $id"
}
