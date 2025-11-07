package com.example.livetranslate

import android.content.Context
import android.graphics.Color
import android.graphics.Rect
import android.view.Gravity
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView

class OverlayViewManager(private val context: Context, private val overlay: FrameLayout) {

    fun clearOverlays() {
        overlay.removeAllViews()
    }

    fun addTranslatedText(boundingBox: Rect, translatedText: String) {
        val textView = TextView(context).apply {
            text = translatedText
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.BLACK)
            setPadding(4, 2, 4, 2)
            textSize = 10f // Small text size for overlays
        }

        val layoutParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            leftMargin = boundingBox.left
            topMargin = boundingBox.top
            gravity = Gravity.TOP or Gravity.START
        }

        overlay.addView(textView, layoutParams)
    }
}
