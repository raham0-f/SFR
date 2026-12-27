package com.apexpad.client.theme

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Color
import android.graphics.Shader
import com.apexpad.client.network.ApexPadRuntime

/**
 * SFR v2.8 Strict 4-Color Dual-Accent Design System (Part 1).
 *
 * Strictly 4 colors across EVERY screen, card, gauge, icon & button (plus derived monochrome tints):
 *  - Light ("Ceramic White + Black + Turquoise"):
 *      Canvas #F4F6F8, Elevated Sheet/Card #FFFFFF, Border #E2E7EC, Ink #0D0F12 / #5F6874,
 *      Exclusive Accent Turquoise #00A6B4 (active #00C4D0, soft tint rgba(0,166,180,0.12)).
 *  - Dark ("Obsidian Black + White + Bright Red"):
 *      Canvas #090A0D (#000000 Eco), Elevated Sheet #13151A / #1A1D24, Top-Rim rgba(255,255,255,0.07),
 *      Ink #F5F7FA / #8B929E, Exclusive Accent Bright Red #FF3B47 (active #FF545F, soft tint rgba(255,59,71,0.14)).
 */
object ThemeTokens {
    const val LIGHT_BG: Int = 0xFFF4F6F8.toInt()
    const val LIGHT_CARD: Int = 0xFFFFFFFF.toInt()
    const val LIGHT_CARD_SUB: Int = 0xFFEDF1F5.toInt()
    const val LIGHT_CARD_PRESSED: Int = 0xFFE6ECF2.toInt()
    const val LIGHT_BORDER: Int = 0xFFDCE3EA.toInt()
    const val LIGHT_BORDER_BRIGHT: Int = 0xFFCBD4DE.toInt()
    const val LIGHT_TEXT_PRIMARY: Int = 0xFF0D0F12.toInt()
    const val LIGHT_TEXT_SECONDARY: Int = 0xFF5F6874.toInt()
    const val LIGHT_ACCENT: Int = 0xFF00A6B4.toInt()          // Turquoise
    const val LIGHT_ACCENT_GLOW: Int = 0xFF00C4D0.toInt()     // Active Turquoise
    const val LIGHT_ACCENT_TINT: Int = 0x1F00A6B4             // 12% alpha Turquoise
    const val LIGHT_ON_ACCENT: Int = 0xFFFFFFFF.toInt()
    const val LIGHT_SHADOW: Int = 0x140D0F12                  // ~8% diffused shadow

    const val DARK_BG: Int = 0xFF090A0D.toInt()
    const val DARK_CARD: Int = 0xFF13151A.toInt()
    const val DARK_CARD_SUB: Int = 0xFF1A1D24.toInt()
    const val DARK_CARD_PRESSED: Int = 0xFF222630.toInt()
    const val DARK_BORDER: Int = 0x12FFFFFF                   // 7% subtle top-rim / border
    const val DARK_BORDER_BRIGHT: Int = 0x26FFFFFF            // 15% elevated edge
    const val DARK_TEXT_PRIMARY: Int = 0xFFF5F7FA.toInt()
    const val DARK_TEXT_SECONDARY: Int = 0xFF8B929E.toInt()
    const val DARK_ACCENT: Int = 0xFFFF3B47.toInt()           // Bright Red
    const val DARK_ACCENT_GLOW: Int = 0xFFFF545F.toInt()      // Active Bright Red
    const val DARK_ACCENT_TINT: Int = 0x24FF3B47              // 14% alpha Bright Red
    const val DARK_ON_ACCENT: Int = 0xFFFFFFFF.toInt()
    const val DARK_TOP_RIM: Int = 0x12FFFFFF                  // rgba(255,255,255,0.07)

    fun accentFor(isLight: Boolean): Int = if (isLight) LIGHT_ACCENT else DARK_ACCENT
    fun accentGlowFor(isLight: Boolean): Int = if (isLight) LIGHT_ACCENT_GLOW else DARK_ACCENT_GLOW
    fun accentTintFor(isLight: Boolean): Int = if (isLight) LIGHT_ACCENT_TINT else DARK_ACCENT_TINT
    fun bgFor(isLight: Boolean): Int = if (isLight) LIGHT_BG else DARK_BG
    fun cardFor(isLight: Boolean): Int = if (isLight) LIGHT_CARD else DARK_CARD
}

data class ApexPalette(
    val isLight: Boolean,
    val bg: Int,
    val card: Int,
    val cardSub: Int,
    val cardPressed: Int,
    val border: Int,
    val borderBright: Int,
    val textPrimary: Int,
    val textSecondary: Int,
    val accent: Int,
    val accentGlow: Int,
    val accentTint: Int,
    val onAccent: Int,
    val alertAmber: Int,
    val alertCrimson: Int,
    val alertFill: Int,
    val keyBevelTop: Int,
    val keyShadowBottom: Int
)

object ApexTheme {

    const val KEY_LIGHT_THEME = "ui_light_theme"
    const val KEY_LAST_PLAY_MODE = "last_play_mode"

    val DARK = ApexPalette(
        isLight = false,
        bg = ThemeTokens.DARK_BG,
        card = ThemeTokens.DARK_CARD,
        cardSub = ThemeTokens.DARK_CARD_SUB,
        cardPressed = ThemeTokens.DARK_CARD_PRESSED,
        border = ThemeTokens.DARK_BORDER,
        borderBright = ThemeTokens.DARK_BORDER_BRIGHT,
        textPrimary = ThemeTokens.DARK_TEXT_PRIMARY,
        textSecondary = ThemeTokens.DARK_TEXT_SECONDARY,
        accent = ThemeTokens.DARK_ACCENT,           // #FF3B47 Bright Red
        accentGlow = ThemeTokens.DARK_ACCENT_GLOW,  // #FF545F
        accentTint = ThemeTokens.DARK_ACCENT_TINT,  // rgba(255,59,71,0.14)
        onAccent = ThemeTokens.DARK_ON_ACCENT,
        alertAmber = ThemeTokens.DARK_TEXT_PRIMARY, // Strict 4-color discipline: white warning edge in dark
        alertCrimson = ThemeTokens.DARK_ACCENT,     // Bright Red critical alert
        alertFill = 0xF213151A.toInt(),
        keyBevelTop = ThemeTokens.DARK_TOP_RIM,
        keyShadowBottom = 0x70000000.toInt()
    )

    val LIGHT = ApexPalette(
        isLight = true,
        bg = ThemeTokens.LIGHT_BG,
        card = ThemeTokens.LIGHT_CARD,
        cardSub = ThemeTokens.LIGHT_CARD_SUB,
        cardPressed = ThemeTokens.LIGHT_CARD_PRESSED,
        border = ThemeTokens.LIGHT_BORDER,
        borderBright = ThemeTokens.LIGHT_BORDER_BRIGHT,
        textPrimary = ThemeTokens.LIGHT_TEXT_PRIMARY,
        textSecondary = ThemeTokens.LIGHT_TEXT_SECONDARY,
        accent = ThemeTokens.LIGHT_ACCENT,          // #00A6B4 Turquoise
        accentGlow = ThemeTokens.LIGHT_ACCENT_GLOW, // #00C4D0
        accentTint = ThemeTokens.LIGHT_ACCENT_TINT, // rgba(0,166,180,0.12)
        onAccent = ThemeTokens.LIGHT_ON_ACCENT,
        alertAmber = ThemeTokens.LIGHT_TEXT_PRIMARY,// Strict 4-color discipline: carbon warning edge in light
        alertCrimson = ThemeTokens.DARK_ACCENT,     // Bright Red critical alert (part of the 4-color system!)
        alertFill = 0xF5FFFFFF.toInt(),
        keyBevelTop = 0xB4FFFFFF.toInt(),
        keyShadowBottom = ThemeTokens.LIGHT_SHADOW
    )

    @Volatile var isLightTheme: Boolean = false
        private set

    val current: ApexPalette
        get() = if (isLightTheme) LIGHT else DARK

    fun load(context: Context): Boolean {
        val prefs = context.applicationContext.getSharedPreferences(ApexPadRuntime.PREFS_NAME, Context.MODE_PRIVATE)
        isLightTheme = prefs.getBoolean(KEY_LIGHT_THEME, false)
        return isLightTheme
    }

    fun setLightTheme(context: Context?, light: Boolean) {
        isLightTheme = light
        context?.applicationContext
            ?.getSharedPreferences(ApexPadRuntime.PREFS_NAME, Context.MODE_PRIVATE)
            ?.edit()
            ?.putBoolean(KEY_LIGHT_THEME, light)
            ?.apply()
    }

    fun toggle(context: Context?): Boolean {
        val next = !isLightTheme
        setLightTheme(context, next)
        return next
    }
}

/**
 * Pure JVM-testable theme preference logic (used in unit tests without Android Context).
 */
class ThemePreferenceState(initialLight: Boolean = false) {
    var isLight: Boolean = initialLight
        private set

    fun toggle(): Boolean {
        isLight = !isLight
        return isLight
    }

    fun set(light: Boolean) {
        isLight = light
    }
}

/**
 * Process-cached procedural BitmapShaders generated ONCE at startup (ZERO PNG assets, ZERO per-frame GC).
 */
object ApexProceduralTextures {

    private var darkSurfaceShader: BitmapShader? = null
    private var lightSurfaceShader: BitmapShader? = null
    private var darkDotShader: BitmapShader? = null
    private var lightDotShader: BitmapShader? = null
    private var darkPedalGrooveShader: BitmapShader? = null
    private var lightPedalGrooveShader: BitmapShader? = null

    fun surfaceGrainShader(isLight: Boolean): BitmapShader {
        if (isLight) {
            lightSurfaceShader?.let { return it }
            return buildCeramicSpeckleShader().also { lightSurfaceShader = it }
        }
        darkSurfaceShader?.let { return it }
        return buildAnodizedGrainShader().also { darkSurfaceShader = it }
    }

    fun trackpadMicroDotShader(isLight: Boolean, density: Float): BitmapShader {
        if (isLight) {
            lightDotShader?.let { return it }
            return buildMicroDotShader(isLight = true, density = density).also { lightDotShader = it }
        }
        darkDotShader?.let { return it }
        return buildMicroDotShader(isLight = false, density = density).also { darkDotShader = it }
    }

    fun pedalGrooveShader(isLight: Boolean, density: Float): BitmapShader {
        if (isLight) {
            lightPedalGrooveShader?.let { return it }
            return buildPedalGrooveShader(isLight = true, density = density).also { lightPedalGrooveShader = it }
        }
        darkPedalGrooveShader?.let { return it }
        return buildPedalGrooveShader(isLight = false, density = density).also { darkPedalGrooveShader = it }
    }

    private fun buildAnodizedGrainShader(): BitmapShader {
        val size = 64
        val px = IntArray(size * size)
        var rng = 0x9E3779B9.toInt()
        fun nextByte(): Int {
            rng = rng xor (rng shl 13)
            rng = rng xor (rng ushr 17)
            rng = rng xor (rng shl 5)
            return rng and 0xFF
        }
        for (y in 0 until size) {
            val streak = (nextByte() % 7) - 3
            for (x in 0 until size) {
                val n = (nextByte() % 11) - 5
                val alpha = (6 + streak + n / 2).coerceIn(0, 12)
                px[y * size + x] = Color.argb(alpha, 255, 255, 255)
            }
        }
        val bmp = Bitmap.createBitmap(px, size, size, Bitmap.Config.ARGB_8888)
        return BitmapShader(bmp, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
    }

    private fun buildCeramicSpeckleShader(): BitmapShader {
        val size = 64
        val px = IntArray(size * size)
        var rng = 0x51F3A2B7
        fun nextByte(): Int {
            rng = rng xor (rng shl 13)
            rng = rng xor (rng ushr 17)
            rng = rng xor (rng shl 5)
            return rng and 0xFF
        }
        for (i in px.indices) {
            val b = nextByte()
            val alpha = when {
                b < 24 -> 9
                b < 72 -> 5
                else -> 0
            }
            px[i] = Color.argb(alpha, 17, 19, 22)
        }
        val bmp = Bitmap.createBitmap(px, size, size, Bitmap.Config.ARGB_8888)
        return BitmapShader(bmp, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
    }

    private fun buildMicroDotShader(isLight: Boolean, density: Float): BitmapShader {
        val cell = (14f * density).toInt().coerceIn(14, 42)
        val px = IntArray(cell * cell)
        val dotCol = if (isLight) Color.argb(18, 17, 19, 22) else Color.argb(16, 244, 246, 248)
        val mid = cell / 2
        val r = if (density >= 2f) 1 else 0
        for (dy in -r..r) {
            for (dx in -r..r) {
                val xx = (mid + dx).coerceIn(0, cell - 1)
                val yy = (mid + dy).coerceIn(0, cell - 1)
                px[yy * cell + xx] = dotCol
            }
        }
        val bmp = Bitmap.createBitmap(px, cell, cell, Bitmap.Config.ARGB_8888)
        return BitmapShader(bmp, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
    }

    private fun buildPedalGrooveShader(isLight: Boolean, density: Float): BitmapShader {
        val pitch = (8f * density).toInt().coerceIn(8, 28)
        val w = 8
        val px = IntArray(w * pitch)
        val ridgeCol = if (isLight) Color.argb(24, 17, 19, 22) else Color.argb(24, 255, 255, 255)
        val shadowCol = if (isLight) Color.argb(12, 255, 255, 255) else Color.argb(36, 0, 0, 0)
        for (x in 0 until w) {
            px[0 * w + x] = ridgeCol
            if (pitch > 2) px[1 * w + x] = shadowCol
        }
        val bmp = Bitmap.createBitmap(px, w, pitch, Bitmap.Config.ARGB_8888)
        return BitmapShader(bmp, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
    }
}
