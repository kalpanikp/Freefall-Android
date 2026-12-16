package com.freefall.android.device

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import com.freefall.android.agent.Drawing
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.hypot

/**
 * Everything Freefall draws over other apps, as accessibility overlays (no
 * "draw over other apps" permission needed): the companion dot, drawings,
 * the status pill, the Live bubble and the confirmation card.
 */
class Overlay(private val ctx: Context) {
    private val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val main = Handler(Looper.getMainLooper())
    private val dp = ctx.resources.displayMetrics.density
    private val canvas = Layer(ctx)
    private var bubble: View? = null
    private var card: View? = null

    init {
        main.post {
            val lp = params(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT, touchable = false)
            runCatching { wm.addView(canvas, lp) }
        }
    }

    private fun params(w: Int, h: Int, touchable: Boolean) = WindowManager.LayoutParams(
        w, h,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        (if (touchable) 0 else WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE) or
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
        PixelFormat.TRANSLUCENT,
    ).apply {
        gravity = Gravity.TOP or Gravity.START
        layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        setFitInsetsTypes(0)
    }

    fun destroy() = main.post {
        runCatching { wm.removeView(canvas) }
        bubble?.let { runCatching { wm.removeView(it) } }
        card?.let { runCatching { wm.removeView(it) } }
    }

    // ------------------------------------------------------------ companion, drawings, pills
    fun companion(x: Int, y: Int, color: Int) = main.post { canvas.flyTo(x.toFloat(), y.toFloat(), color) }
    fun draw(d: Drawing) = main.post { canvas.add(d) }
    fun clearDrawings() = main.post { canvas.clearDrawings() }
    fun status(text: String, color: Int, holdMs: Long = 0) = main.post { canvas.pill(text, color, holdMs) }
    fun liveLabel(text: String) = main.post {
        canvas.liveLabel = text
        canvas.invalidate()
    }

    fun live(on: Boolean) = main.post {
        canvas.liveOn = on
        canvas.invalidate()
        (bubble as? Bubble)?.setLive(on)
    }

    // ------------------------------------------------------------ bubble
    @SuppressLint("ClickableViewAccessibility")
    fun showBubble(show: Boolean) = main.post {
        if (!show) {
            bubble?.let { runCatching { wm.removeView(it) } }
            bubble = null
            return@post
        }
        if (bubble != null) return@post
        val size = (56 * dp).toInt()
        val b = Bubble(ctx)
        val lp = params(size, size, touchable = true).apply {
            x = ctx.resources.displayMetrics.widthPixels - size - (12 * dp).toInt()
            y = (ctx.resources.displayMetrics.heightPixels * 0.55).toInt()
        }
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var moved = false
        var downAt = 0L
        b.setOnTouchListener { v, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; downY = e.rawY; startX = lp.x; startY = lp.y; moved = false; downAt = System.currentTimeMillis()
                }
                MotionEvent.ACTION_MOVE -> {
                    if (hypot(e.rawX - downX, e.rawY - downY) > 12 * dp) moved = true
                    if (moved) {
                        lp.x = startX + (e.rawX - downX).toInt()
                        lp.y = startY + (e.rawY - downY).toInt()
                        runCatching { wm.updateViewLayout(v, lp) }
                    }
                }
                MotionEvent.ACTION_UP -> if (!moved) {
                    if (System.currentTimeMillis() - downAt > 600) LiveSession.current?.stopEverything()
                    else FreefallAccessibility.instance?.toggleLive()
                }
            }
            true
        }
        b.setLive(LiveSession.current != null)
        runCatching { wm.addView(b, lp) }
        bubble = b
    }

    // ------------------------------------------------------------ confirm card
    /** Shows Do it / Don't and blocks the caller until answered. null = timed out. */
    fun confirm(summary: String, timeoutMs: Long): Boolean? {
        val latch = CountDownLatch(1)
        var answer: Boolean? = null
        main.post {
            card?.let { runCatching { wm.removeView(it) } }
            val box = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding((18 * dp).toInt(), (16 * dp).toInt(), (18 * dp).toInt(), (14 * dp).toInt())
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#F01B1E26")); cornerRadius = 22 * dp
                    setStroke((1.5f * dp).toInt(), Color.parseColor("#F5B13D"))
                }
                elevation = 12 * dp
            }
            box.addView(TextView(ctx).apply {
                text = "FREEFALL WANTS TO"
                setTextColor(Color.parseColor("#F5B13D")); textSize = 11f; typeface = Typeface.DEFAULT_BOLD; letterSpacing = 0.06f
            })
            box.addView(TextView(ctx).apply {
                text = summary
                setTextColor(Color.WHITE); textSize = 16f
                setPadding(0, (6 * dp).toInt(), 0, (10 * dp).toInt())
            })
            val bar = ProgressBar(ctx, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 1000; progress = 1000
                progressTintList = android.content.res.ColorStateList.valueOf(Color.parseColor("#F5B13D"))
            }
            box.addView(bar, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, (4 * dp).toInt()))
            val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, (12 * dp).toInt(), 0, 0) }
            fun done(a: Boolean?) {
                if (latch.count == 0L) return
                answer = a
                card?.let { runCatching { wm.removeView(it) } }
                card = null
                latch.countDown()
            }
            row.addView(Button(ctx).apply {
                text = "Don't"; isAllCaps = false; setOnClickListener { done(false) }
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = (8 * dp).toInt() })
            row.addView(Button(ctx).apply {
                text = "Do it"; isAllCaps = false; setOnClickListener { done(true) }
                backgroundTintList = android.content.res.ColorStateList.valueOf(Color.parseColor("#8B7CF6")); setTextColor(Color.WHITE)
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            box.addView(row)
            val lp = params(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT, touchable = true).apply {
                gravity = Gravity.BOTTOM
                x = 0; y = (96 * dp).toInt()
                horizontalMargin = 0.04f
            }
            runCatching { wm.addView(box, lp) }
            card = box
            ValueAnimator.ofInt(1000, 0).apply {
                duration = timeoutMs
                addUpdateListener { bar.progress = it.animatedValue as Int }
                start()
            }
        }
        latch.await(timeoutMs + 500, TimeUnit.MILLISECONDS)
        if (latch.count > 0) main.post { card?.let { runCatching { wm.removeView(it) } }; card = null }
        return answer
    }

    fun dismissConfirm() = main.post { card?.let { runCatching { wm.removeView(it) } }; card = null }

    // ------------------------------------------------------------ views
    private inner class Bubble(c: Context) : View(c) {
        private var on = false
        private val p = Paint(Paint.ANTI_ALIAS_FLAG)
        private var phase = 0f
        private val anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1200; repeatCount = ValueAnimator.INFINITE
            addUpdateListener { phase = it.animatedValue as Float; invalidate() }
        }

        init { contentDescription = "Freefall: tap to start or stop Live, hold to stop everything" }

        fun setLive(v: Boolean) {
            on = v
            if (v) anim.start() else anim.cancel()
            invalidate()
        }

        override fun onDraw(cv: Canvas) {
            val r = width / 2f
            p.style = Paint.Style.FILL
            if (on) {
                p.color = Color.argb((90 * (1 - phase)).toInt(), 139, 124, 246)
                cv.drawCircle(r, r, r * (0.7f + 0.3f * phase), p)
            }
            p.color = if (on) Color.parseColor("#8B7CF6") else Color.parseColor("#E61B1E26")
            cv.drawCircle(r, r, r * 0.72f, p)
            p.color = Color.WHITE
            // A drop, Freefall's mark.
            val s = r * 0.34f
            val path = android.graphics.Path().apply {
                moveTo(r, r - s * 1.25f)
                cubicTo(r + s * 1.1f, r - s * 0.1f, r + s, r + s, r, r + s)
                cubicTo(r - s, r + s, r - s * 1.1f, r - s * 0.1f, r, r - s * 1.25f)
            }
            cv.drawPath(path, p)
        }
    }

    private inner class Layer(c: Context) : View(c) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val text = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 14 * dp; typeface = Typeface.DEFAULT_BOLD }
        private val body = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#F3F4F6"); textSize = 15 * dp }
        private var cx = -1f
        private var cy = -1f
        private var dotColor = Color.parseColor("#8B7CF6")
        private var dotUntil = 0L
        private var pillText = ""
        private var pillColor = Color.GRAY
        private var pillUntil = 0L
        var liveOn = false
        var liveLabel = "Live · Volume down twice to stop"
        private val drawings = ArrayList<Pair<Drawing, Long>>()
        private val loc = IntArray(2)

        fun flyTo(x: Float, y: Float, color: Int) {
            getLocationOnScreen(loc)
            val tx = x - loc[0]
            val ty = y - loc[1]
            dotColor = color
            dotUntil = System.currentTimeMillis() + 5000
            val sx = if (cx < 0) tx - 80 * dp else cx
            val sy = if (cy < 0) ty + 80 * dp else cy
            ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 220; interpolator = DecelerateInterpolator(2f)
                addUpdateListener { a -> val k = a.animatedValue as Float; cx = sx + (tx - sx) * k; cy = sy + (ty - sy) * k; invalidate() }
                start()
            }
        }

        fun add(d: Drawing) {
            if (d.shape == "clear") return clearDrawings()
            drawings.add(d to System.currentTimeMillis())
            while (drawings.size > 16) drawings.removeAt(drawings.indexOfFirst { !it.first.keep }.coerceAtLeast(0))
            invalidate()
        }

        fun clearDrawings() { drawings.clear(); invalidate() }

        fun pill(t: String, color: Int, holdMs: Long) {
            pillText = t
            pillColor = color
            pillUntil = if (holdMs > 0) System.currentTimeMillis() + holdMs else Long.MAX_VALUE
            invalidate()
        }

        private fun color(name: String?) = when (name) {
            "red" -> Color.parseColor("#EF4444"); "blue" -> Color.parseColor("#3B82F6"); "green" -> Color.parseColor("#22C55E")
            "yellow" -> Color.parseColor("#FACC15"); "purple" -> Color.parseColor("#A855F7"); "orange" -> Color.parseColor("#F97316")
            "teal" -> Color.parseColor("#14B8A6"); "pink" -> Color.parseColor("#EC4899"); "white" -> Color.WHITE
            else -> Color.parseColor("#FF5A5F")
        }

        override fun onDraw(cv: Canvas) {
            val now = System.currentTimeMillis()
            getLocationOnScreen(loc)
            drawings.removeAll { !it.first.keep && now - it.second > 6000 }
            for ((d, _) in drawings) drawOne(cv, d)
            if (cx >= 0 && now < dotUntil) {
                paint.style = Paint.Style.STROKE; paint.strokeWidth = 3 * dp; paint.color = dotColor
                cv.drawCircle(cx, cy, 18 * dp, paint)
                paint.style = Paint.Style.FILL
                cv.drawCircle(cx, cy, 8 * dp, paint)
                paint.color = Color.WHITE; paint.style = Paint.Style.STROKE; paint.strokeWidth = 2 * dp
                cv.drawCircle(cx, cy, 8 * dp, paint)
            }
            if (pillText.isNotEmpty() && now < pillUntil) drawPill(cv, pillText, pillColor, height - 120 * dp)
            if (liveOn) drawPill(cv, liveLabel, Color.parseColor("#EF4444"), 52 * dp)
            if (drawings.isNotEmpty() || (cx >= 0 && now < dotUntil) || (pillText.isNotEmpty() && pillUntil != Long.MAX_VALUE && now < pillUntil)) {
                postInvalidateDelayed(250)
            }
        }

        private fun drawPill(cv: Canvas, t: String, dot: Int, y: Float) {
            val max = width - 48 * dp
            val shown = if (body.measureText(t) > max - 40 * dp) t.take(60) + "…" else t
            val w = body.measureText(shown) + 44 * dp
            val x0 = (width - w) / 2
            paint.style = Paint.Style.FILL; paint.color = Color.parseColor("#E6111318")
            cv.drawRoundRect(RectF(x0, y - 20 * dp, x0 + w, y + 20 * dp), 20 * dp, 20 * dp, paint)
            paint.color = dot
            cv.drawCircle(x0 + 16 * dp, y, 5 * dp, paint)
            cv.drawText(shown, x0 + 28 * dp, y + 5 * dp, body)
        }

        private fun drawOne(cv: Canvas, d: Drawing) {
            val col = color(d.color)
            paint.color = col; paint.strokeWidth = 4 * dp; paint.style = Paint.Style.STROKE
            val b = d.box?.let { RectF((it.left - loc[0]).toFloat(), (it.top - loc[1]).toFloat(), (it.right - loc[0]).toFloat(), (it.bottom - loc[1]).toFloat()) }
            var labelAt: Pair<Float, Float>? = b?.let { it.left to it.top - 10 * dp }
            when (d.shape) {
                "box" -> b?.let { cv.drawRoundRect(RectF(it.left - 6 * dp, it.top - 6 * dp, it.right + 6 * dp, it.bottom + 6 * dp), 10 * dp, 10 * dp, paint) }
                "circle" -> b?.let {
                    val r = maxOf(it.width(), it.height()) / 2 + 12 * dp
                    cv.drawCircle(it.centerX(), it.centerY(), r, paint)
                    labelAt = it.centerX() + r + 6 * dp to it.centerY() - r
                }
                "arrow" -> b?.let {
                    val tx = it.centerX(); val ty = it.bottom + 6 * dp
                    val fx = tx - 90 * dp; val fy = ty + 110 * dp
                    cv.drawLine(fx, fy, tx, ty, paint)
                    val ang = Math.atan2((ty - fy).toDouble(), (tx - fx).toDouble())
                    for (s in listOf(-0.5, 0.5)) {
                        cv.drawLine(tx, ty, (tx - 18 * dp * Math.cos(ang + s)).toFloat(), (ty - 18 * dp * Math.sin(ang + s)).toFloat(), paint)
                    }
                    labelAt = fx - 20 * dp to fy + 26 * dp
                }
                "step" -> b?.let {
                    paint.style = Paint.Style.FILL
                    val x = it.left - 4 * dp; val y = it.top - 4 * dp
                    cv.drawCircle(x, y, 15 * dp, paint)
                    cv.drawText((d.k ?: 1).toString(), x - text.measureText((d.k ?: 1).toString()) / 2, y + 5 * dp, text)
                    labelAt = x + 22 * dp to y + 6 * dp
                }
                "label" -> {}
                "answer" -> {
                    drawCard(cv, d.text.orEmpty(), col)
                    return
                }
            }
            d.text?.takeIf { it.isNotBlank() }?.let { t ->
                val (lx, ly) = labelAt ?: return
                val w = text.measureText(t.take(60)) + 18 * dp
                paint.style = Paint.Style.FILL; paint.color = col
                val x = lx.coerceIn(8 * dp, width - w - 8 * dp)
                val y = ly.coerceIn(30 * dp, height - 8 * dp)
                cv.drawRoundRect(RectF(x, y - 22 * dp, x + w, y + 6 * dp), 8 * dp, 8 * dp, paint)
                cv.drawText(t.take(60), x + 9 * dp, y - 3 * dp, text)
            }
        }

        private fun drawCard(cv: Canvas, t: String, col: Int) {
            val w = (width - 32 * dp).toInt()
            val layout = StaticLayout.Builder.obtain(t, 0, t.length, body, w - (32 * dp).toInt())
                .setAlignment(Layout.Alignment.ALIGN_NORMAL).setLineSpacing(0f, 1.15f).setMaxLines(18).build()
            val top = 110 * dp
            val r = RectF(16 * dp, top, 16 * dp + w, top + layout.height + 32 * dp)
            paint.style = Paint.Style.FILL; paint.color = Color.parseColor("#F215171D")
            cv.drawRoundRect(r, 16 * dp, 16 * dp, paint)
            paint.style = Paint.Style.STROKE; paint.color = col; paint.strokeWidth = 2 * dp
            cv.drawRoundRect(r, 16 * dp, 16 * dp, paint)
            cv.save(); cv.translate(r.left + 16 * dp, r.top + 16 * dp); layout.draw(cv); cv.restore()
        }
    }
}
