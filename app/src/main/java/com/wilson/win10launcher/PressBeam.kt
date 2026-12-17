package com.wilson.win10launcher

import android.animation.ValueAnimator
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Press light for a wide app row. A soft even glow stretches from the icon
 * to the finger and follows it. Letting go clears it, the same way a Start
 * tile settles, and the tap still launches.
 */
object PressBeam {
    private val runs = java.util.WeakHashMap<View, Run>()
    private const val MENU_DELAY = 1000L

    fun onTouch(row: View, icon: View, e: MotionEvent, color: Int, onMenu: () -> Unit): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                show(row, icon, e.x, e.y, color)
                val next = runs[row] ?: return false
                next.downX = e.x
                next.downY = e.y
                next.scrolled = false
                next.menu?.let { row.removeCallbacks(it) }
                val fire = Runnable {
                    next.menu = null
                    if (next.scrolled || runs[row] !== next) return@Runnable
                    next.sticky = true
                    onMenu()
                }
                next.menu = fire
                row.postDelayed(fire, MENU_DELAY)
                row.post { row.cancelLongPress() }
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val active = runs[row] ?: return false
                if (active.scrolled) return false
                val density = row.resources.displayMetrics.density
                val dy = abs(e.y - active.downY)
                val dx = abs(e.x - active.downX)
                if (dy > density * 14f && dy > dx) {
                    active.scrolled = true
                    active.menu?.let { row.removeCallbacks(it) }
                    active.menu = null
                    settle(row, 60)
                    return false
                }
                track(row, icon, e.x, e.y)
                return true
            }
            MotionEvent.ACTION_UP -> {
                val active = runs[row]
                val launch = active != null && !active.scrolled && !active.sticky
                cancelMenu(row)
                settle(row, 160)
                if (launch) row.performClick()
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                cancelMenu(row)
                settle(row, 80)
                return true
            }
        }
        return false
    }

    fun clear(row: View) {
        val run = runs.remove(row) ?: return
        run.menu?.let { row.removeCallbacks(it) }
        run.fade?.cancel()
        row.overlay.remove(run.bar)
        row.animate().cancel()
        row.rotationX = 0f
        row.rotationY = 0f
    }

    /** Menu closed. The light is already gone with the finger. */
    fun release(row: View) {
        settle(row, 160)
    }

    private fun cancelMenu(row: View) {
        val run = runs[row] ?: return
        run.menu?.let { row.removeCallbacks(it) }
        run.menu = null
    }

    private fun settle(row: View, duration: Long) {
        val run = runs[row] ?: return
        run.sticky = false
        row.animate().cancel()
        row.animate().rotationX(0f).rotationY(0f)
            .setDuration(duration)
            .setInterpolator(DecelerateInterpolator())
            .start()
        if (run.fade != null) return
        val fade = ValueAnimator.ofFloat(run.bar.alphaF, 0f)
        fade.duration = duration
        fade.interpolator = DecelerateInterpolator()
        fade.addUpdateListener {
            run.bar.alphaF = it.animatedValue as Float
            run.bar.invalidateSelf()
        }
        fade.addListener(object : android.animation.AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: android.animation.Animator) {
                if (runs[row] === run) clear(row)
            }
        })
        run.fade = fade
        fade.start()
    }

    private fun show(row: View, icon: View, x: Float, y: Float, color: Int) {
        clear(row)
        if (row.width == 0) return
        val bar = Bar()
        bar.color = color
        bar.radius = 28f * row.resources.displayMetrics.density
        row.overlay.add(bar)
        val run = Run(bar)
        runs[row] = run
        bar.setBounds(0, 0, row.width, row.height)
        track(row, icon, x, y)
    }

    private fun track(row: View, icon: View, x: Float, y: Float) {
        val run = runs[row] ?: return
        val bar = run.bar
        val pad = 6f * row.resources.displayMetrics.density
        val iconL = icon.left.toFloat()
        val iconR = icon.right.toFloat()
        bar.hotX = x
        bar.hotY = y.coerceIn(0f, row.height.toFloat())
        bar.left = min(iconL, x) - pad
        bar.right = max(iconR, x) + pad
        bar.left = bar.left.coerceAtLeast(0f)
        bar.right = bar.right.coerceAtMost(row.width.toFloat())
        if (bar.bounds.width() != row.width || bar.bounds.height() != row.height) {
            bar.setBounds(0, 0, row.width, row.height)
        }
        bar.invalidateSelf()
    }

    private class Run(val bar: Bar) {
        var fade: ValueAnimator? = null
        var menu: Runnable? = null
        var downX = 0f
        var downY = 0f
        var scrolled = false
        var sticky = false
    }

    private class Bar : Drawable() {
        var left = 0f
        var right = 0f
        var hotX = 0f
        var hotY = 0f
        var radius = 40f
        var alphaF = 1f
        var color = 0xFF0078D7.toInt()
        private val wash = Paint(Paint.ANTI_ALIAS_FLAG)
        private val bloom = Paint(Paint.ANTI_ALIAS_FLAG)
        private val bloomMatrix = android.graphics.Matrix()
        private var bloomShader: RadialGradient? = null
        private var bloomColor = 0
        private var bloomRadius = 0f

        override fun draw(canvas: Canvas) {
            val b = bounds
            if (b.isEmpty || alphaF <= 0.01f || right - left < 2f) return
            val r = Color.red(color)
            val g = Color.green(color)
            val bl = Color.blue(color)
            val top = b.top.toFloat()
            val bottom = b.bottom.toFloat()
            wash.shader = null
            wash.color = Color.argb((0x28 * alphaF).toInt().coerceIn(0, 255), r, g, bl)
            canvas.drawRect(left, top, right, bottom, wash)
            wash.color = Color.argb((0x42 * alphaF).toInt().coerceIn(0, 255), 255, 255, 255)
            canvas.drawRect(left, top, right, bottom, wash)
            // One gradient per press, centred on 0,0 and moved with a matrix.
            // A new shader on every finger move was garbage on every frame.
            val glow = bloomShader?.takeIf { bloomColor == color && bloomRadius == radius }
                ?: RadialGradient(
                    0f, 0f, radius,
                    intArrayOf(
                        Color.argb(0xB0, 255, 255, 255),
                        Color.argb(0x38, r, g, bl),
                        Color.argb(0, r, g, bl)
                    ),
                    floatArrayOf(0f, 0.42f, 1f),
                    Shader.TileMode.CLAMP
                ).also {
                    bloomShader = it
                    bloomColor = color
                    bloomRadius = radius
                }
            bloomMatrix.setTranslate(hotX, hotY)
            glow.setLocalMatrix(bloomMatrix)
            bloom.shader = glow
            bloom.alpha = (255 * alphaF).toInt().coerceIn(0, 255)
            canvas.drawCircle(hotX, hotY, radius, bloom)
        }

        override fun setAlpha(alpha: Int) {}
        override fun setColorFilter(colorFilter: ColorFilter?) {}
        override fun getOpacity() = PixelFormat.TRANSLUCENT
    }
}
