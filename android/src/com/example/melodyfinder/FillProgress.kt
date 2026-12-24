package com.example.melodyfinder

import android.graphics.drawable.ClipDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.content.Context
import android.view.Gravity

/**
 * 下载按钮的「填充式」进度背景：
 * 从底部往上涨 / 从左往右铺满，颜色由暗到亮逐渐填充整个按钮。
 */
object FillProgress {

    fun make(ctx: Context, fillColor: Int = 0xFFC8F03C.toInt(), baseColor: Int = 0xFF22262B.toInt()): LayerDrawable {
        val base = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = ctx.resources.displayMetrics.density * 10f
            setColor(baseColor)
            setStroke((ctx.resources.displayMetrics.density * 1).toInt(), 0xFF30353C.toInt())
        }
        val fill = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = ctx.resources.displayMetrics.density * 10f
            setColor(fillColor)
        }
        // ClipDrawable: HORIZONTAL=从左到右, VERTICAL=从下往上
        val clip = ClipDrawable(fill, Gravity.BOTTOM or Gravity.START, ClipDrawable.HORIZONTAL)
        val layers = LayerDrawable(arrayOf(base, clip))
        return layers
    }

    /** 设置进度 0..100 */
    fun setProgress(drawable: LayerDrawable?, percent: Int) {
        val clip = drawable?.getDrawable(1) as? ClipDrawable ?: return
        // ClipDrawable level 范围 0..10000
        clip.level = (percent.coerceIn(0, 100) * 100)
    }
}
