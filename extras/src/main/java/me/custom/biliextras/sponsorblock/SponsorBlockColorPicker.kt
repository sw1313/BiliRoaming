package me.custom.biliextras.sponsorblock

import android.app.AlertDialog
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.Locale

internal object SponsorBlockColorPicker {
    fun show(context: Context, category: SponsorBlockCategory.Category, onChanged: () -> Unit) {
        val builder = AlertDialog.Builder(context)
        val themed = builder.context
        val preview = TextView(themed).apply {
            textSize = 16f
            minHeight = themed.px(36)
            gravity = Gravity.CENTER_VERTICAL
            compoundDrawablePadding = themed.px(10)
        }
        val initial = SponsorBlockPrefs.colorOf(category.id)
        val picker = ColorBoard(themed, initial) { color ->
            preview.text = hexColor(color)
            preview.setCompoundDrawablesRelative(colorSwatch(themed, color, 38, 22), null, null, null)
        }
        val content = LinearLayout(themed).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(themed.px(20), 0, themed.px(20), themed.px(8))
            addView(preview)
            addView(picker, LinearLayout.LayoutParams(-1, themed.px(192)))
            val colors = (listOf(category.defaultColor) + SponsorBlockCategory.all.map { it.defaultColor }).distinct()
            colors.chunked(6).forEach { palette ->
                addView(LinearLayout(themed).apply {
                    for (color in palette) {
                        addView(TextView(themed).apply {
                            gravity = Gravity.CENTER
                            contentDescription = "预设颜色 ${hexColor(color)}"
                            setCompoundDrawables(null, colorSwatch(themed, color, 23, 18), null, null)
                            setPadding(0, themed.px(12), 0, themed.px(8))
                            setOnClickListener { picker.setColor(color) }
                        }, LinearLayout.LayoutParams(0, themed.px(44), 1f))
                    }
                }, LinearLayout.LayoutParams(-1, -2))
            }
        }
        builder.setTitle("${category.shortTitle} · 设置颜色")
            .setView(ScrollView(themed).apply { addView(content) })
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton("保存") { _, _ ->
                SponsorBlockPrefs.setColor(category.id, picker.color)
                onChanged()
            }
            .show()
    }

    private fun hexColor(color: Int) = String.format(Locale.ROOT, "#%06X", color and 0xFFFFFF)

    private fun Context.px(dp: Int) = (dp * resources.displayMetrics.density + .5f).toInt()

    private class ColorBoard(
        context: Context, initial: Int, private val onChanged: (Int) -> Unit,
    ) : View(context) {
        private val hsv = FloatArray(3)
        private val board = RectF()
        private val hue = RectF()
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private var hueGradient: Shader? = null
        private var shadeGradient: Shader? = null
        private var colorGradient: Shader? = null
        private var trackingHue = false
        val color: Int get() = Color.HSVToColor(hsv)

        init {
            isClickable = true
            setColor(initial)
        }

        fun setColor(value: Int) {
            Color.colorToHSV(value, hsv)
            updateColor()
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            val edge = context.px(6).toFloat()
            hue.set(w - context.px(28).toFloat(), edge, w - edge, h - edge)
            board.set(edge, edge, hue.left - context.px(16), h - edge)
            if (board.width() <= 0 || board.height() <= 0) return
            hueGradient = LinearGradient(0f, hue.top, 0f, hue.bottom, intArrayOf(
                Color.RED, Color.YELLOW, Color.GREEN, Color.CYAN, Color.BLUE, Color.MAGENTA, Color.RED,
            ), null, Shader.TileMode.CLAMP)
            shadeGradient = LinearGradient(0f, board.top, 0f, board.bottom, Color.TRANSPARENT, Color.BLACK, Shader.TileMode.CLAMP)
            updateColorGradient()
        }

        override fun onDraw(canvas: Canvas) {
            if (colorGradient == null) return
            paint.shader = colorGradient
            canvas.drawRect(board, paint)
            paint.shader = shadeGradient
            canvas.drawRect(board, paint)
            paint.shader = hueGradient
            canvas.drawRect(hue, paint)
            paint.shader = null
            val x = board.left + board.width() * hsv[1]
            val y = board.top + board.height() * (1f - hsv[2])
            val hueY = hue.top + hue.height() * hsv[0] / 360f
            paint.style = Paint.Style.STROKE
            paint.color = Color.BLACK
            paint.strokeWidth = context.px(3).toFloat()
            canvas.drawCircle(x, y, context.px(5).toFloat(), paint)
            canvas.drawLine(hue.left - 2, hueY, hue.right + 2, hueY, paint)
            paint.color = Color.WHITE
            paint.strokeWidth = context.px(1).toFloat()
            canvas.drawCircle(x, y, context.px(5).toFloat(), paint)
            canvas.drawLine(hue.left - 2, hueY, hue.right + 2, hueY, paint)
            paint.style = Paint.Style.FILL
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (board.width() <= 0 || board.height() <= 0) return false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    trackingHue = event.x >= (hue.left + board.right) / 2f
                    parent.requestDisallowInterceptTouchEvent(true)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    parent.requestDisallowInterceptTouchEvent(false)
                    if (event.actionMasked == MotionEvent.ACTION_CANCEL) return true
                    performClick()
                }
                MotionEvent.ACTION_MOVE -> Unit
                else -> return true
            }
            val y = ((event.y - board.top) / board.height()).coerceIn(0f, 1f)
            if (trackingHue) {
                hsv[0] = (360f * y).coerceAtMost(359.99f)
            } else {
                hsv[1] = ((event.x - board.left) / board.width()).coerceIn(0f, 1f)
                hsv[2] = 1f - y
            }
            updateColor()
            return true
        }

        override fun performClick(): Boolean {
            super.performClick()
            return true
        }

        private fun updateColor() {
            updateColorGradient()
            contentDescription = "取色板 ${hexColor(color)}"
            onChanged(color)
            invalidate()
        }

        private fun updateColorGradient() {
            if (board.width() <= 0) return
            val pureHue = Color.HSVToColor(floatArrayOf(hsv[0], 1f, 1f))
            colorGradient = LinearGradient(board.left, 0f, board.right, 0f, Color.WHITE, pureHue, Shader.TileMode.CLAMP)
        }
    }
}
