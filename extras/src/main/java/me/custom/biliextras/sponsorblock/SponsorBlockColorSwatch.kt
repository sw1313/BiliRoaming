package me.custom.biliextras.sponsorblock

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable

internal fun colorSwatch(context: Context, color: Int, widthDp: Int = 18, heightDp: Int = 10) =
    GradientDrawable().apply {
        val density = context.resources.displayMetrics.density
        val width = (widthDp * density + .5f).toInt()
        val height = (heightDp * density + .5f).toInt()
        setColor(color)
        setStroke(density.toInt().coerceAtLeast(1), Color.GRAY)
        cornerRadius = 2 * density
        setSize(width, height)
        setBounds(0, 0, width, height)
    }
