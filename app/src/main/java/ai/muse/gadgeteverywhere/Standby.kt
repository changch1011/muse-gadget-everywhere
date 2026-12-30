package ai.muse.gadgeteverywhere

import android.app.Activity
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.service.dreams.DreamService
import android.text.TextUtils
import android.text.format.DateFormat
import android.text.format.DateUtils
import android.util.TypedValue
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextClock
import android.widget.TextView
import ai.muse.gadgeteverywhere.Ui.dp
import org.json.JSONObject
import java.util.Locale

/** Muse's latest card, for the standby screen. Only in memory: it may be private, and after a restart it is old news. Main thread. */
object LastCard {
    /** In the settings: cards are not kept. */
    const val OFF = "standby_no_card"
    private const val KEEP_MS = 12 * 3_600_000L
    @Volatile internal var now: () -> Long = { SystemClock.elapsedRealtime() }

    class Card internal constructor(val title: String, val text: String, internal val until: Long)
    private var card: Card? = null

    fun keep(request: JSONObject) {
        val title = request.optString("title").trim(); val text = request.optString("text").trim()
        val forMs = if (request.has("ttl_s")) minOf(KEEP_MS, request.optLong("ttl_s") * 1000) else KEEP_MS
        // A picture alone is not shown here, and the card before it is not the latest any more.
        card = if (title.isEmpty() && text.isEmpty()) null else Card(title, text, now() + forMs)
    }

    fun clear() { card = null }

    fun current(context: Context): Card? {
        if (card?.let { now() >= it.until } == true || AppSettings.read(context).optBoolean(OFF)) card = null
        return card
    }
}

/** v12 standby board (landscape): today's weather, three forecast cards and a big clock on the
 *  left; Muse's monitoring summary panel on the right; Usagi floating top-right. Portrait stacks.
 *  Data arrives as the latest card's text, one record per line, fields split by '|':
 *    WEATHER|rain|17-24°C|土城區 · 多雲午後陣雨 · 降雨 60%
 *    DAY|週四|suncloud|13-24°|10%        (up to three; kind: sun, suncloud or rain)
 *    ITEM|台股|6漲1平 · 加權 +1.22%       (summary rows; plain lines become rows too)
 *  The card title is the panel heading. Missing data shows placeholders, never crashes.
 *  It wanders a little every minute, so that nothing burns into the display. */
class StandbyView(context: Context) : FrameLayout(context) {
    private val scale = (context.resources.configuration.screenWidthDp / 1280f).coerceIn(0.5f, 1.25f)
    private fun sp(n: Float) = n * scale
    private fun pad(n: Int) = context.dp((n * scale).toInt().coerceAtLeast(1))

    private val board = LinearLayout(context)   // orientation follows the screen
    private val left = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val right = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val clock = TextClock(context).apply { tag = "standby_clock"; setTextColor(INK); includeFontPadding = false }
    private fun line(name: String, size: Float, color: Int, lines: Int = 1) = TextView(context).apply {
        tag = name; textSize = sp(size); setTextColor(color); maxLines = lines; ellipsize = TextUtils.TruncateAt.END
    }
    private val weatherIcon = WeatherIcon(context)
    private val weatherTemp = line("standby_weather_temp", 44f, INK)
    private val weatherDesc = line("standby_weather_desc", 23f, DIM)
    private val dayCards = List(3) { DayCard(context, scale) }
    private val date = TextClock(context).apply {
        val pattern = DateFormat.getBestDateTimePattern(Locale.getDefault(), "EEEEMMMMd")
        format12Hour = pattern; format24Hour = pattern; textSize = sp(27f); setTextColor(DIM); tag = "standby_date"
    }
    private val alarm = line("standby_alarm", 22f, DIM)
    private val connection = line("standby_connection", 20f, DIM)
    /** This hides the notification, and a screen saver also the sign that a TV shows while Hey Muse listens, so an open microphone is told here. */
    private val microphone = line("standby_microphone", 20f, ACCENT)
    private val title = line("standby_title", 32f, ACCENT)
    private val body = line("standby_text", 20f, INK, MAX_LINES)   // kept for tests/plain fallback counting
    private val itemsBox = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val usagi = android.widget.ImageView(context).apply {
        // The fork is pushed through a text-only API, so the picture travels as base64 text.
        runCatching {
            val encoded = context.resources.openRawResource(R.raw.usagi).bufferedReader().readText()
            val bytes = android.util.Base64.decode(encoded, android.util.Base64.DEFAULT)
            setImageBitmap(android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
        }
        tag = "standby_usagi"
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
    }
    private val observer: () -> Unit = { refresh() }
    private val tick = object : Runnable { override fun run() { refresh(); postDelayed(this, 5000) } }
    private var shownCard: String? = null
    private var bob: android.animation.ObjectAnimator? = null

    init {
        background = object : android.graphics.drawable.Drawable() {
            override fun draw(canvas: android.graphics.Canvas) {
                val paint = android.graphics.Paint()
                paint.shader = android.graphics.RadialGradient(
                    0f, 0f, maxOf(bounds.width(), bounds.height()) * 0.85f,
                    intArrayOf(0xFF16263F.toInt(), 0xFF080C14.toInt()), floatArrayOf(0f, 1f),
                    android.graphics.Shader.TileMode.CLAMP)
                canvas.drawRect(bounds, paint)
            }
            override fun setAlpha(alpha: Int) {}
            override fun setColorFilter(filter: android.graphics.ColorFilter?) {}
            @Deprecated("Deprecated in Java") override fun getOpacity() = android.graphics.PixelFormat.OPAQUE
        }
        // Left: weather row
        val weatherRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = android.view.Gravity.CENTER_VERTICAL }
        weatherRow.addView(weatherIcon, LinearLayout.LayoutParams(pad(150), pad(130)))
        val weatherText = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        weatherText.addView(weatherTemp); weatherText.addView(weatherDesc)
        weatherRow.addView(weatherText, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = pad(16) })
        left.addView(weatherRow)
        // Left: three forecast cards
        val daysRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        dayCards.forEachIndexed { i, card ->
            daysRow.addView(card, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
                if (i > 0) leftMargin = pad(14)
            })
        }
        left.addView(daysRow, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = pad(22) })
        // Left: clock, orange rule, date + alarm/connection
        clock.textSize = sp(128f)
        left.addView(clock, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { topMargin = pad(10) })
        left.addView(View(context).apply { setBackgroundColor(ORANGE) },
            LinearLayout.LayoutParams(pad(72), pad(6)).apply { topMargin = pad(4); bottomMargin = pad(14) })
        val footRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = android.view.Gravity.CENTER_VERTICAL }
        footRow.addView(date)
        val footRight = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        footRight.addView(alarm); footRight.addView(connection); footRight.addView(microphone)
        footRow.addView(footRight, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = pad(36) })
        left.addView(footRow)
        // Right: summary panel
        right.background = panelBackground()
        right.setPadding(pad(34), pad(28), pad(34), pad(24))
        right.addView(title)
        body.visibility = View.GONE
        right.addView(body)
        right.addView(itemsBox, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = pad(14) })
        board.addView(left, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1.02f))
        board.addView(right, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = pad(56) })
        addView(board, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        addView(usagi, LayoutParams(pad(250), pad(250)).apply {
            gravity = android.view.Gravity.TOP or android.view.Gravity.END
            topMargin = pad(28); rightMargin = pad(56)
        })
    }

    private fun panelBackground() = android.graphics.drawable.GradientDrawable().apply {
        setColor(0xE6121A28.toInt()); cornerRadius = pad(24).toFloat()
        setStroke(maxOf(1, pad(1)), 0xFF2D3C55.toInt())
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec); val h = MeasureSpec.getSize(heightMeasureSpec)
        val landscape = w > h
        board.orientation = if (landscape) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        (left.layoutParams as LinearLayout.LayoutParams).apply {
            width = if (landscape) 0 else LayoutParams.MATCH_PARENT; weight = if (landscape) 1.02f else 0f
        }
        (right.layoutParams as LinearLayout.LayoutParams).apply {
            width = if (landscape) 0 else LayoutParams.MATCH_PARENT; weight = if (landscape) 1f else 0f
            leftMargin = if (landscape) pad(56) else 0; topMargin = if (landscape) 0 else pad(28)
        }
        val edge = pad(EDGE_DP)
        (board.layoutParams as LayoutParams).width = (w - 2 * edge).coerceAtLeast(0)
        board.measure(
            MeasureSpec.makeMeasureSpec((w - 2 * edge).coerceAtLeast(0), MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec((h - 2 * edge).coerceAtLeast(0), MeasureSpec.AT_MOST))
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        setMeasuredDimension(w, h)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        place()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow(); WakeWord.observe(observer); CallSession.observe(observer); tick.run()
        bob = android.animation.ObjectAnimator.ofFloat(usagi, "translationY", 0f, -pad(14).toFloat()).apply {
            duration = 2200; repeatMode = android.animation.ValueAnimator.REVERSE
            repeatCount = android.animation.ValueAnimator.INFINITE
            interpolator = android.view.animation.AccelerateDecelerateInterpolator(); start()
        }
    }
    override fun onDetachedFromWindow() {
        bob?.cancel(); bob = null
        removeCallbacks(tick); WakeWord.unobserve(observer); CallSession.unobserve(observer); super.onDetachedFromWindow()
    }

    internal fun refresh() {
        fun set(view: TextView, text: String?) {
            if (view.text.toString() != text.orEmpty()) view.text = text.orEmpty()
            view.visibility = if (text.isNullOrEmpty()) View.GONE else View.VISIBLE
        }
        val locked = Hardware.isLocked(context)   // as a screen saver it also shows then, to anybody
        set(alarm, Alarms.next(context)?.let {
            val time = DateUtils.formatDateTime(context, it.at, DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_SHOW_WEEKDAY or DateUtils.FORMAT_ABBREV_WEEKDAY)
            context.getString(R.string.standby_next, listOf(time, if (locked) "" else it.label).filter { part -> part.isNotEmpty() }.joinToString(" · "))
        })
        val state = GadgetService.stateLabel(DeviceBridge.current?.connection?.optString("state") ?: GadgetService.lastState)
        set(connection, "● " + context.getString(state))
        set(microphone, when {
            CallSession.isLive() -> context.getString(R.string.standby_call)
            WakeWord.sign() == WakeWord.Sign.LISTENING -> context.getString(R.string.wake_listening)
            else -> null
        })
        val card = if (locked) null else LastCard.current(context)
        val key = card?.let { it.title + "\n" + it.text }
        if (key != shownCard) { shownCard = key; showCard(card) }
        place()
    }

    private fun showCard(card: LastCard.Card?) {
        title.text = card?.title?.takeIf { it.isNotEmpty() } ?: "今日監控摘要"
        body.text = card?.text.orEmpty()
        var weather: List<String>? = null
        val days = mutableListOf<List<String>>(); val items = mutableListOf<Pair<String, String>>()
        for (raw in card?.text.orEmpty().lines()) {
            val parts = raw.split("|").map { it.trim() }
            when {
                parts.size >= 4 && parts[0].equals("WEATHER", true) -> weather = parts
                parts.size >= 5 && parts[0].equals("DAY", true) -> days.add(parts)
                parts.size >= 3 && parts[0].equals("ITEM", true) -> items.add(parts[1] to parts.drop(2).joinToString("|"))
                raw.isNotBlank() -> items.add(raw.trim() to "")
            }
        }
        weatherIcon.kind = weather?.getOrNull(1) ?: "suncloud"
        weatherTemp.text = weather?.getOrNull(2)?.takeIf { it.isNotEmpty() } ?: "--°C"
        weatherDesc.text = weather?.getOrNull(3)?.takeIf { it.isNotEmpty() } ?: "天氣待更新"
        dayCards.forEachIndexed { i, cardView ->
            val d = days.getOrNull(i)
            cardView.show(d?.getOrNull(1) ?: "—", d?.getOrNull(2) ?: "suncloud",
                d?.getOrNull(3) ?: "--°", d?.getOrNull(4) ?: "--%")
        }
        itemsBox.removeAllViews()
        val rows = items.ifEmpty { listOf("摘要待更新" to "") }
        rows.take(MAX_ITEMS).forEachIndexed { i, (name, desc) ->
            val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            row.addView(View(context).apply {
                background = android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.OVAL; setColor(dotColor(name, i))
                }
            }, LinearLayout.LayoutParams(pad(13), pad(13)).apply { topMargin = pad(12); rightMargin = pad(18) })
            val texts = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
            texts.addView(line("standby_item_$i", 27f, INK).apply { text = name })
            if (desc.isNotEmpty()) texts.addView(line("standby_item_desc_$i", 22f, DIM).apply { text = desc })
            row.addView(texts, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            itemsBox.addView(row, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                if (i > 0) topMargin = pad(16)
            })
        }
    }

    private fun dotColor(name: String, index: Int): Int = when {
        name.contains("台股") -> 0xFFFF5A5A.toInt()
        name.contains("美股") -> 0xFFFFBE50.toInt()
        name.contains("活動") -> 0xFF8CE6A0.toInt()
        else -> ACCENT
    }

    private fun place(minute: Long = System.currentTimeMillis() / 60_000) {
        val edge = pad(EDGE_DP)
        board.translationX = (edge + wander(minute, 7, width - board.width - 2 * edge)).toFloat()
        board.translationY = (edge + wander(minute, 11, height - board.height - 2 * edge)).toFloat()
    }

    /** One forecast card: weekday, weather picture, temperature and rain chance. */
    private class DayCard(private val context: Context, private val scale: Float) : LinearLayout(context) {
        private fun pad(n: Int) = context.dp((n * scale).toInt().coerceAtLeast(1))
        private val day = TextView(context).apply { textSize = 22f * scale; setTextColor(DIM) }
        private val icon = WeatherIcon(context)
        private val temp = TextView(context).apply { textSize = 22f * scale; setTextColor(INK); maxLines = 1 }
        private val rain = TextView(context).apply { textSize = 20f * scale; setTextColor(ACCENT); maxLines = 1 }
        init {
            orientation = VERTICAL
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(0xE6121A28.toInt()); cornerRadius = pad(16).toFloat()
                setStroke(maxOf(1, pad(1)), 0xFF2D3C55.toInt())
            }
            setPadding(pad(18), pad(12), pad(18), pad(12))
            addView(day)
            addView(icon, LayoutParams(pad(120), pad(84)))
            val bottom = LinearLayout(context).apply { orientation = HORIZONTAL }
            bottom.addView(temp, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            bottom.addView(rain)
            addView(bottom)
        }
        fun show(dayText: String, kind: String, tempText: String, rainText: String) {
            day.text = dayText; icon.kind = kind; temp.text = tempText; rain.text = rainText
        }
    }

    /** Sun, sun behind cloud, or rain, drawn to match the preview. */
    private class WeatherIcon(context: Context) : View(context) {
        var kind: String = "suncloud"
            set(value) { field = value; invalidate() }
        private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        override fun onDraw(canvas: android.graphics.Canvas) {
            val s = minOf(width / 265f, height / 245f)
            fun x(v: Float) = v * s
            fun y(v: Float) = v * s
            paint.style = android.graphics.Paint.Style.STROKE; paint.strokeCap = android.graphics.Paint.Cap.ROUND
            paint.color = 0xFFFFC846.toInt(); paint.strokeWidth = 10f * s
            val cx = x(70f); val cy = y(60f); val r = x(52f)
            for (deg in 0 until 360 step 45) {
                val a = Math.toRadians(deg.toDouble())
                canvas.drawLine(cx + (kotlin.math.cos(a) * (r + 14 * s)).toFloat(), cy + (kotlin.math.sin(a) * (r + 14 * s)).toFloat(),
                    cx + (kotlin.math.cos(a) * (r + 36 * s)).toFloat(), cy + (kotlin.math.sin(a) * (r + 36 * s)).toFloat(), paint)
            }
            paint.style = android.graphics.Paint.Style.FILL
            canvas.drawCircle(cx, cy, r, paint)
            if (kind != "sun") {
                paint.color = 0xFFC8D7EB.toInt()
                canvas.drawOval(x(55f), y(70f), x(175f), y(165f), paint)
                canvas.drawOval(x(125f), y(45f), x(265f), y(165f), paint)
                canvas.drawRoundRect(x(55f), y(110f), x(265f), y(168f), 28f * s, 28f * s, paint)
            }
            if (kind == "rain") {
                paint.style = android.graphics.Paint.Style.STROKE; paint.color = ACCENT; paint.strokeWidth = 11f * s
                for (i in 0..2) {
                    val rx = x(95f + i * 62f)
                    canvas.drawLine(rx, y(195f), rx - x(16f), y(245f), paint)
                }
            }
        }
    }

    companion object {
        private const val EDGE_DP = 40
        private const val MAX_LINES = 12
        private const val MAX_ITEMS = 6
        private val INK = 0xFFF2F3F5.toInt()
        private val DIM = 0xFF9BA0AE.toInt()
        private val ACCENT = 0xFF6EB4FF.toInt()
        private val ORANGE = 0xFFFFA03C.toInt()

        /** Where it is at [minute] within [room]: to the far end in [steps] minutes, and back. */
        internal fun wander(minute: Long, steps: Int, room: Int): Int {
            val at = (minute % (2 * steps)).toInt()
            return maxOf(0, room) * (if (at <= steps) at else 2 * steps - at) / steps
        }
    }
}

/** The standby screen from the home page. Any press ends it. */
class StandbyActivity : Activity() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(StandbyView(this))
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideBars()
    }

    private fun hideBars() {
        if (Build.VERSION.SDK_INT >= 30) window.insetsController?.hide(android.view.WindowInsets.Type.systemBars())
        else @Suppress("DEPRECATION") run {
            window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
        }
    }

    /** On the release, so that it does not reach the screen below. The volume stays the volume. */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode in listOf(KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_VOLUME_MUTE)) return super.dispatchKeyEvent(event)
        if (event.action == KeyEvent.ACTION_UP) finish()
        return true
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_UP) finish()
        return true
    }
}

/** The same as Android's screen saver. */
class StandbyDream : DreamService() {
    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        isInteractive = false
        isFullscreen = true
        setContentView(StandbyView(this))
    }
}
