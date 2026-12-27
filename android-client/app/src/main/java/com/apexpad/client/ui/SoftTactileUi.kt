package com.apexpad.client.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.os.Build
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewOutlineProvider
import android.view.animation.DecelerateInterpolator
import android.view.animation.PathInterpolator
import android.widget.TextView
import com.apexpad.client.theme.ApexPalette
import com.apexpad.client.theme.ApexTheme

/**
 * SFR v2.8 Soft, Trustworthy Tactile UI & Silky Motion Language (Part 2).
 *
 * Geometry Tokens:
 *  - Elevated sheets & hero cards: 28dp
 *  - Primary cards & tiles:        20dp
 *  - Standard tactile buttons:     16dp (999dp full capsule for pills)
 *  - Uniform minimalist vector stroke: 1.75dp
 *
 * Press Physics:
 *  - Smooth damped compression (`scale 0.965f` over `90ms` ease-out) + `KEYBOARD_TAP` haptic,
 *    releasing cleanly with a gentle spring settle (`220ms`, Cubic-Bezier(0.22, 1.0, 0.36, 1.0)).
 */
object SoftTactileUi {

    const val SHEET_RADIUS_DP: Float = 28f
    const val CARD_RADIUS_DP: Float = 20f
    const val BUTTON_RADIUS_DP: Float = 16f
    const val PILL_RADIUS_DP: Float = 999f
    const val ICON_STROKE_DP: Float = 1.75f

    const val PRESS_SCALE: Float = 0.965f
    const val PRESS_DOWN_MS: Long = 90L
    const val PRESS_RELEASE_MS: Long = 220L
    const val TAB_TRANSITION_MS: Long = 240L
    const val MODE_ENTER_MS: Long = 260L
    const val THEME_DISSOLVE_MS: Long = 240L

    private val springSettle = PathInterpolator(0.22f, 1.0f, 0.36f, 1.0f)
    private val easeOut = DecelerateInterpolator(1.6f)

    fun dp(ctx: Context, v: Float): Float = v * ctx.resources.displayMetrics.density
    fun dpInt(ctx: Context, v: Int): Int = (v * ctx.resources.displayMetrics.density + 0.5f).toInt()

    /** Strictly removes Android hardware elevation & stateListAnimator shadows (zero corner artifacts!). */
    fun clearElevationShadow(view: View) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            view.elevation = 0f
            view.translationZ = 0f
            view.stateListAnimator = null
        }
    }

    /**
     * Applies an ultra-soft, properly clipped floating shadow ONLY to single opaque rounded
     * surfaces (Center Orb, Floating Nav Bar, Docked Sheet) — never harsh black default shadows
     * and never on LayerDrawables!
     */
    fun applySoftFloatingShadow(view: View, elevationDp: Float, pal: ApexPalette) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            view.stateListAnimator = null
            view.outlineProvider = ViewOutlineProvider.BACKGROUND
            view.clipToOutline = true
            view.elevation = dp(view.context, elevationDp)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val softTint = if (pal.isLight) 0x180D0F12 else 0x55000000
                view.outlineAmbientShadowColor = softTint
                view.outlineSpotShadowColor = softTint
            }
        }
    }

    /**
     * Clean surface drawable (SFR v2.8.1 Fix 3):
     *  - In Light Mode: ALWAYS returns a single solid opaque rounded `GradientDrawable` with crisp
     *    1dp hairline border (`#DCE3EA`) — NEVER a `LayerDrawable` with transparent inset layers!
     *  - In Dark Mode: optional subtle 1px top-rim highlight when `topRimColor` has alpha.
     */
    fun surfaceDrawable(
        ctx: Context,
        fillColor: Int,
        borderColor: Int,
        radiusDp: Float,
        topRimColor: Int = Color.TRANSPARENT,
        strokeDp: Float = 1f
    ): Drawable {
        val r = dp(ctx, radiusDp)
        val strokePx = dp(ctx, strokeDp).toInt().coerceAtLeast(1)
        val base = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = r
            setColor(fillColor)
            if (Color.alpha(borderColor) > 0) {
                setStroke(strokePx, borderColor)
            }
        }
        // Strictly single-layer solid rounded shape in Light Mode to guarantee zero corner artifacts!
        if (ApexTheme.isLightTheme || Color.alpha(topRimColor) == 0) return base
        val rim = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = r
            setColor(Color.TRANSPARENT)
            setStroke(1, topRimColor)
        }
        return LayerDrawable(arrayOf(base, rim)).apply {
            setLayerInset(1, 1, 1, 1, 2)
        }
    }

    /** Soft elevated rounded bottom sheet drawable (strictly single solid opaque rounded shape!). */
    fun dockedSheetDrawable(ctx: Context, pal: ApexPalette): Drawable {
        val r = dp(ctx, SHEET_RADIUS_DP)
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = r
            setColor(pal.card)
            setStroke(dp(ctx, 1f).toInt().coerceAtLeast(1), pal.border)
        }
    }

    /** Attaches trustworthy damped compression & spring release physics to any clickable view. */
    fun attachPressPhysics(view: View, hapticOnDown: Boolean = true) {
        view.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.animate().cancel()
                    v.animate()
                        .scaleX(PRESS_SCALE)
                        .scaleY(PRESS_SCALE)
                        .setDuration(PRESS_DOWN_MS)
                        .setInterpolator(easeOut)
                        .start()
                    if (hapticOnDown) {
                        v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.animate().cancel()
                    v.animate()
                        .scaleX(1.0f)
                        .scaleY(1.0f)
                        .setDuration(PRESS_RELEASE_MS)
                        .setInterpolator(springSettle)
                        .start()
                }
            }
            false // Preserve normal OnClickListener dispatch!
        }
    }

    /** Creates a clean, soft, trustworthy tactile button styled strictly in the 4-color theme. */
    fun createTactileButton(
        ctx: Context,
        label: String,
        primaryAccent: Boolean = false,
        capsule: Boolean = false,
        textSizeSp: Float = 13f,
        onClick: () -> Unit
    ): TextView {
        val pal = ApexTheme.current
        return TextView(ctx).apply {
            text = label
            textSize = textSizeSp
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            setPadding(dpInt(ctx, 16), dpInt(ctx, 10), dpInt(ctx, 16), dpInt(ctx, 10))
            applyTactileButtonStyle(this, pal, primaryAccent, capsule)
            attachPressPhysics(this, hapticOnDown = true)
            setOnClickListener { onClick() }
        }
    }

    fun applyTactileButtonStyle(
        view: TextView,
        pal: ApexPalette,
        primaryAccent: Boolean = false,
        capsule: Boolean = false,
        accentTintStyle: Boolean = false
    ) {
        val ctx = view.context
        val radius = if (capsule) PILL_RADIUS_DP else BUTTON_RADIUS_DP
        // Strictly strip hardware elevation & stateListAnimator on standard buttons (zero corner shadow artifacts!)
        clearElevationShadow(view)
        when {
            primaryAccent -> {
                view.setTextColor(pal.onAccent)
                view.background = surfaceDrawable(
                    ctx, pal.accent, Color.TRANSPARENT, radius,
                    topRimColor = if (pal.isLight) Color.TRANSPARENT else 0x33FFFFFF
                )
            }
            accentTintStyle -> {
                view.setTextColor(pal.accent)
                view.background = surfaceDrawable(ctx, pal.accentTint, pal.accent, radius)
            }
            else -> {
                view.setTextColor(pal.textPrimary)
                view.background = surfaceDrawable(
                    ctx, pal.cardSub, pal.border, radius,
                    topRimColor = if (pal.isLight) Color.TRANSPARENT else pal.keyBevelTop
                )
            }
        }
    }

    /** Smooth 240ms cross-fade + subtle 10dp directional slide when switching the 4 bottom tabs. */
    fun animateTabEnter(view: View, directionSign: Int = 1) {
        val slidePx = dp(view.context, 10f) * directionSign
        view.animate().cancel()
        view.alpha = 0f
        view.translationX = slidePx
        view.visibility = View.VISIBLE
        view.animate()
            .alpha(1f)
            .translationX(0f)
            .setDuration(TAB_TRANSITION_MS)
            .setInterpolator(springSettle)
            .start()
    }

    /** Smooth 260ms scale-fade entry (`0.97 -> 1.0`) when entering full-screen play/monitor modes. */
    fun animateModeEnter(view: View) {
        view.animate().cancel()
        view.alpha = 0f
        view.scaleX = 0.97f
        view.scaleY = 0.97f
        view.visibility = View.VISIBLE
        view.animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(MODE_ENTER_MS)
            .setInterpolator(springSettle)
            .start()
    }

    /** Smooth 240ms theme cross-dissolve pulse when flipping Sun ↔ Moon (Turquoise ↔ Bright Red). */
    fun animateThemeCrossDissolve(rootView: View, applyColors: () -> Unit) {
        rootView.animate().cancel()
        rootView.alpha = 0.78f
        applyColors()
        rootView.animate()
            .alpha(1f)
            .setDuration(THEME_DISSOLVE_MS)
            .setInterpolator(springSettle)
            .start()
    }

    /** Smooth spring slide-up entry for bottom sheets & mini-game modals. */
    fun animateSheetSlideUp(sheet: View) {
        val dist = dp(sheet.context, 42f)
        sheet.animate().cancel()
        sheet.alpha = 0f
        sheet.translationY = dist
        sheet.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(MODE_ENTER_MS)
            .setInterpolator(springSettle)
            .start()
    }
}
