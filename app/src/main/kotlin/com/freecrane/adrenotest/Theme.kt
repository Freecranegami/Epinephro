package com.freecrane.adrenotest

import android.content.Context
import android.graphics.Color
import com.google.android.material.slider.LabelFormatter
import com.google.android.material.slider.Slider

// The look of the app: Material 3, a dark theme (default) and a light one (colour roles in res/values/themes.xml). Theme (light, dark or
// the phone's) and accent colour are global, set on the Appearance page and never per game. Each settings section keeps its own colour
// pair; the accent is the app's own colour, used for everything that isn't a section.
object Theme {
    @Volatile var light = false
    const val LIGHT = 0
    const val DARK = 1
    const val SYSTEM = 2
    @Volatile var mode = DARK
    @Volatile var accent = 10

    // seed and partner make the pair used for the app's own fills; the last four colour the menu's selected entry
    class Accent(val name: String, val seed: Int, val partner: Int, val dark: Int, val lightStyle: Int,
        val darkBox: Int, val darkOn: Int, val lightBox: Int, val lightOn: Int, val plain: Boolean = false)
    val accents: List<Accent> = listOf(
        Accent("Purple", 0xFFD04CF2.toInt(), 0xFFFF9EDB.toInt(), R.style.ThemeOverlay_Epi_Accent_Purple_Dark, R.style.ThemeOverlay_Epi_Accent_Purple_Light, 0xFF4A2A5E.toInt(), 0xFFF6D8FF.toInt(), 0xFFF1DCFA.toInt(), 0xFF36004D.toInt()),
        Accent("Tangerine", 0xFFFF7A1A.toInt(), 0xFFFFB03A.toInt(), R.style.ThemeOverlay_Epi_Accent_Tangerine_Dark, R.style.ThemeOverlay_Epi_Accent_Tangerine_Light, 0xFF743400.toInt(), 0xFFFFDBC7.toInt(), 0xFFFFDBC7.toInt(), 0xFF321300.toInt()),
        Accent("Ruby", 0xFFF0325A.toInt(), 0xFFFF7A8A.toInt(), R.style.ThemeOverlay_Epi_Accent_Ruby_Dark, R.style.ThemeOverlay_Epi_Accent_Ruby_Light, 0xFF900030.toInt(), 0xFFFFD9DD.toInt(), 0xFFFFD9DD.toInt(), 0xFF400010.toInt()),
        Accent("Gold", 0xFFF2A900.toInt(), 0xFFFFD23F.toInt(), R.style.ThemeOverlay_Epi_Accent_Gold_Dark, R.style.ThemeOverlay_Epi_Accent_Gold_Light, 0xFF5C4200.toInt(), 0xFFFFDEA6.toInt(), 0xFFFFDEA6.toInt(), 0xFF261900.toInt()),
        Accent("Lime", 0xFF84BD00.toInt(), 0xFFC4E538.toInt(), R.style.ThemeOverlay_Epi_Accent_Lime_Dark, R.style.ThemeOverlay_Epi_Accent_Lime_Light, 0xFF324F00.toInt(), 0xFFC0F358.toInt(), 0xFFC0F358.toInt(), 0xFF112000.toInt()),
        Accent("Emerald", 0xFF00A866.toInt(), 0xFF3DDC84.toInt(), R.style.ThemeOverlay_Epi_Accent_Emerald_Dark, R.style.ThemeOverlay_Epi_Accent_Emerald_Light, 0xFF00522F.toInt(), 0xFF7BFCB5.toInt(), 0xFF7BFCB5.toInt(), 0xFF002110.toInt()),
        Accent("Teal", 0xFF00A7B5.toInt(), 0xFF4DD9E6.toInt(), R.style.ThemeOverlay_Epi_Accent_Teal_Dark, R.style.ThemeOverlay_Epi_Accent_Teal_Light, 0xFF004F56.toInt(), 0xFF8DF1FF.toInt(), 0xFF8DF1FF.toInt(), 0xFF001F23.toInt()),
        Accent("Ocean", 0xFF1E7BFF.toInt(), 0xFF5CB0FF.toInt(), R.style.ThemeOverlay_Epi_Accent_Ocean_Dark, R.style.ThemeOverlay_Epi_Accent_Ocean_Light, 0xFF00458F.toInt(), 0xFFD6E3FF.toInt(), 0xFFD6E3FF.toInt(), 0xFF001B3F.toInt()),
        Accent("Indigo", 0xFF5A55F5.toInt(), 0xFF8F8BFF.toInt(), R.style.ThemeOverlay_Epi_Accent_Indigo_Dark, R.style.ThemeOverlay_Epi_Accent_Indigo_Light, 0xFF3830B7.toInt(), 0xFFE2DFFF.toInt(), 0xFFE2DFFF.toInt(), 0xFF0C006B.toInt()),
        Accent("Rose", 0xFFF0489B.toInt(), 0xFFFF8CC6.toInt(), R.style.ThemeOverlay_Epi_Accent_Rose_Dark, R.style.ThemeOverlay_Epi_Accent_Rose_Light, 0xFF87005A.toInt(), 0xFFFFD8E7.toInt(), 0xFFFFD8E7.toInt(), 0xFF3D0025.toInt()),
        // "Default": purple on the untinted backgrounds. The saved choice is the place in this list, so new entries go at the end.
        Accent("Default", 0xFFD04CF2.toInt(), 0xFFFF9EDB.toInt(), R.style.ThemeOverlay_Epi_Accent_Purple_Dark, R.style.ThemeOverlay_Epi_Accent_Purple_Light, 0xFF4A2A5E.toInt(), 0xFFF6D8FF.toInt(), 0xFFF1DCFA.toInt(), 0xFF36004D.toInt(), plain = true),
        Accent("Slate", 0xFF607D9B.toInt(), 0xFF9BB5CF.toInt(), R.style.ThemeOverlay_Epi_Accent_Slate_Dark, R.style.ThemeOverlay_Epi_Accent_Slate_Light, 0xFF354A60.toInt(), 0xFFD3E4FB.toInt(), 0xFFD3E4FB.toInt(), 0xFF041D33.toInt()))
    private const val DEFAULT_ACCENT = 10
    // the order they are offered in
    val accentOrder: List<Int> get() = listOf(DEFAULT_ACCENT) + accents.indices.filter { it != DEFAULT_ACCENT }
    private val chosen: Accent get() = accents[accent.coerceIn(0, accents.size - 1)]
    val seed: Int get() = chosen.seed
    @Volatile var mono = false      // the sections' own colours are replaced by the accent
    private val surfaceDark = intArrayOf(R.style.ThemeOverlay_Epi_Surface_Purple_Dark, R.style.ThemeOverlay_Epi_Surface_Tangerine_Dark, R.style.ThemeOverlay_Epi_Surface_Ruby_Dark, R.style.ThemeOverlay_Epi_Surface_Gold_Dark, R.style.ThemeOverlay_Epi_Surface_Lime_Dark, R.style.ThemeOverlay_Epi_Surface_Emerald_Dark, R.style.ThemeOverlay_Epi_Surface_Teal_Dark, R.style.ThemeOverlay_Epi_Surface_Ocean_Dark, R.style.ThemeOverlay_Epi_Surface_Indigo_Dark, R.style.ThemeOverlay_Epi_Surface_Rose_Dark, 0, R.style.ThemeOverlay_Epi_Surface_Slate_Dark)
    private val surfaceLight = intArrayOf(R.style.ThemeOverlay_Epi_Surface_Purple_Light, R.style.ThemeOverlay_Epi_Surface_Tangerine_Light, R.style.ThemeOverlay_Epi_Surface_Ruby_Light, R.style.ThemeOverlay_Epi_Surface_Gold_Light, R.style.ThemeOverlay_Epi_Surface_Lime_Light, R.style.ThemeOverlay_Epi_Surface_Emerald_Light, R.style.ThemeOverlay_Epi_Surface_Teal_Light, R.style.ThemeOverlay_Epi_Surface_Ocean_Light, R.style.ThemeOverlay_Epi_Surface_Indigo_Light, R.style.ThemeOverlay_Epi_Surface_Rose_Light, 0, R.style.ThemeOverlay_Epi_Surface_Slate_Light)

    // the theme overlay that gives Material controls (sliders, switches, dialog buttons) the colour whose first shade is `first`
    fun rolesFor(first: Int): Int {
        fun named(n: String) = accents.first { it.name == n }.let { if (light) it.lightStyle else it.dark }
        return when (first) {
            chosen.seed -> if (light) chosen.lightStyle else chosen.dark
            MAGENTA -> named("Purple")
            VIOLET -> if (light) R.style.ThemeOverlay_Epi_Accent_Violet_Light else R.style.ThemeOverlay_Epi_Accent_Violet_Dark
            PINK -> named("Rose")
            ORANGE -> named("Tangerine")
            CYAN -> named("Teal")
            BLUE -> named("Ocean")
            else -> if (light) R.style.ThemeOverlay_Epi_Accent_Green_Light else R.style.ThemeOverlay_Epi_Accent_Green_Dark
        }
    }
    fun setMono(ctx: Context, v: Boolean) { prefs(ctx).edit().putBoolean("ui_mono", v).commit(); load(ctx) }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("las", Context.MODE_PRIVATE)
    fun load(ctx: Context) {
        try {
            val p = prefs(ctx)
            // versions before 1.0 stored only a light switch; it carries over
            mode = p.getInt("ui_mode", if (p.getBoolean("ui_light", false)) LIGHT else DARK)
            accent = p.getInt("ui_accent", DEFAULT_ACCENT).coerceIn(0, accents.size - 1)
            mono = p.getBoolean("ui_mono", false)
        } catch (t: Throwable) { mode = DARK; accent = DEFAULT_ACCENT; mono = false }
        val night = ctx.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK
        light = mode == LIGHT || (mode == SYSTEM && night != android.content.res.Configuration.UI_MODE_NIGHT_YES)
    }
    fun setMode(ctx: Context, v: Int) { prefs(ctx).edit().putInt("ui_mode", v).commit(); load(ctx) }
    fun setAccent(ctx: Context, v: Int) { prefs(ctx).edit().putInt("ui_accent", v).commit(); load(ctx) }
    // call before an activity's super.onCreate
    fun applyTo(a: android.app.Activity) {
        load(a)
        a.setTheme(styleRes())
        a.theme.applyStyle(if (light) chosen.lightStyle else chosen.dark, true)
        if (!chosen.plain) a.theme.applyStyle((if (light) surfaceLight else surfaceDark)[accent], true)
        a.window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(bg))
    }
    fun styleRes(): Int = if (light) R.style.Theme_Epi_Light else R.style.Theme_Epi_Dark

    // ----- brand colours -----
    const val MAGENTA = 0xFFD04CF2.toInt()
    const val PINK = 0xFFFF9EDB.toInt()
    const val GREEN = 0xFF17FF74.toInt()
    const val VIOLET = 0xFF7C5CFF.toInt()
    const val CYAN = 0xFF22D3EE.toInt()
    const val ORANGE = 0xFFFF8A4C.toInt()
    const val BLUE = 0xFF4D7CFF.toInt()
    const val TEAL = 0xFF14C8A0.toInt()

    // ----- surfaces and text (the dark ones are the app's original colours) -----
    // each carries a little of the accent (the same amounts as the Surface overlays in themes.xml)
    private fun tint(base: Long, amount: Float) = if (chosen.plain) base.toInt() else mix(base.toInt(), chosen.seed, amount)
    val bg: Int get() = if (light) tint(0xFFF2F3F7, 0.06f) else tint(0xFF101318, 0.06f)
    val bar: Int get() = if (light) tint(0xFFFFFFFF, 0.02f) else tint(0xFF171B22, 0.08f)
    val card: Int get() = if (light) tint(0xFFFFFFFF, 0.02f) else tint(0xFF1C212A, 0.09f)
    val inset: Int get() = if (light) tint(0xFFE9EBF1, 0.09f) else tint(0xFF171B22, 0.08f)
    val text: Int get() = if (light) 0xFF1B1E26.toInt() else 0xFFEDEFF3.toInt()
    val sub: Int get() = if (light) 0xFF6B7280.toInt() else 0xFF9AA3B2.toInt()

    // the selected entry of the menu (Material 3 "active indicator")
    val container: Int get() = if (light) chosen.lightBox else chosen.darkBox
    val onContainer: Int get() = if (light) chosen.lightOn else chosen.darkOn

    private val pairs: List<Pair<Int, Int>> = listOf(MAGENTA to PINK, VIOLET to MAGENTA, PINK to ORANGE, GREEN to CYAN,
        CYAN to VIOLET, BLUE to VIOLET, GREEN to TEAL, ORANGE to PINK)

    fun pairFor(title: String): Pair<Int, Int> = if (mono) chosen.seed to chosen.partner else when (title.lowercase()) {
        "graphics" -> VIOLET to MAGENTA
        "epishaders", "effects" -> PINK to ORANGE
        "frame generation" -> CYAN to VIOLET
        "virtual gamepad", "controls" -> GREEN to CYAN
        "device", "diagnostics" -> BLUE to VIOLET
        "driver", "driver and compatibility" -> BLUE to VIOLET
        "overlay and recording" -> ORANGE to PINK
        "games", "game", "manage game", "appearance", "override", "licences" -> chosen.seed to chosen.partner
        "logs" -> ORANGE to PINK
        else -> pairs[(title.hashCode() and 0x7fffffff) % pairs.size]
    }

    fun mix(a: Int, b: Int, t: Float): Int {
        fun ch(x: Int, y: Int) = (x + (y - x) * t).toInt().coerceIn(0, 255)
        return Color.argb(ch(Color.alpha(a), Color.alpha(b)), ch(Color.red(a), Color.red(b)), ch(Color.green(a), Color.green(b)), ch(Color.blue(a), Color.blue(b)))
    }

    // readable heading text in a section's colour
    fun accentText(p: Pair<Int, Int>): Int = if (light) mix(p.first, Color.BLACK, 0.32f) else mix(p.first, Color.WHITE, 0.2f)
}

// A Material 3 slider that behaves like the old SeekBar: whole numbers from 0 to max, `progress`, a change callback and a
// callback for when the finger is lifted. The value is shown in a text above it, so the slider's own label stays off.
class M3Seek(ctx: Context, max: Int, start: Int, onChange: (Int) -> Unit) : Slider(android.view.ContextThemeWrapper(ctx, R.style.ThemeOverlay_Epi_Slider)) {
    var onStop: ((Int) -> Unit)? = null
    init {
        valueFrom = 0f
        valueTo = maxOf(1, max).toFloat()
        stepSize = 1f
        value = start.coerceIn(0, maxOf(1, max)).toFloat()
        isTickVisible = false
        labelBehavior = LabelFormatter.LABEL_GONE
        addOnChangeListener { _, v, _ -> onChange(v.toInt()) }
        addOnSliderTouchListener(object : OnSliderTouchListener {
            override fun onStartTrackingTouch(slider: Slider) { }
            override fun onStopTrackingTouch(slider: Slider) { onStop?.invoke(slider.value.toInt()) }
        })
    }
    var progress: Int
        get() = value.toInt()
        set(v) { value = v.toFloat() }
}
