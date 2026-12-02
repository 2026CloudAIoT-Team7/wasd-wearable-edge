package com.wasd.mobile

import android.app.AlertDialog
import android.content.Context
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.roundToInt

/** Fits complete cards between the header and the fixed controls, including at larger font sizes. */
internal class CardPages(context: Context) : LinearLayout(context) {
    val cards = LinearLayout(context).apply { orientation = VERTICAL }
    private val controls = LinearLayout(context).apply { gravity = Gravity.CENTER }
    private val previous = pageButton("이전", -1)
    private val next = pageButton("다음", 1)
    private val indicator = TextView(context).apply {
        gravity = Gravity.CENTER
        setTextColor(0xff43546e.toInt())
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }
    private val detail = Button(context).apply {
        isAllCaps = false
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
        visibility = GONE
    }
    var page = 0
    var flexibleImage: GlassesPreview? = null

    init {
        orientation = VERTICAL
        val content = FrameLayout(context).apply {
            addView(cards, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            addView(detail, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        }
        addView(content, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        controls.addView(previous)
        controls.addView(indicator)
        controls.addView(next)
        addView(controls)
    }

    private fun pageButton(label: String, delta: Int) =
        Button(context, null, android.R.attr.borderlessButtonStyle).apply {
            text = label
            setTextColor(0xff1649cf.toInt())
            setOnClickListener { page += delta; requestLayout() }
        }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = (MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight).coerceAtLeast(0)
        val height = (MeasureSpec.getSize(heightMeasureSpec) - paddingTop - paddingBottom).coerceAtLeast(0)
        val exactWidth = MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY)
        val naturalHeight = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        val image = flexibleImage
        val heights = IntArray(cards.childCount) { index ->
            val child = cards.getChildAt(index)
            val lp = child.layoutParams as LayoutParams
            child.measure(exactWidth, if (lp.height < 0) naturalHeight
                else MeasureSpec.makeMeasureSpec(lp.height, MeasureSpec.EXACTLY))
            child.measuredHeight + lp.topMargin + lp.bottomMargin
        }
        if (image != null && heights.isNotEmpty()) {
            // The first card includes the last measured image. Only its labels consume fixed space.
            heights[0] -= image.measuredHeight
            val available = height - heights.sum()
            val minHeight = minOf(dp(120), height.coerceAtLeast(0) / 3)
            val previewHeight = if (available >= minHeight) {
                minOf(available, width * 4 / 3)
            } else {
                controls.measure(exactWidth, naturalHeight)
                (height - controls.measuredHeight - heights[0]).coerceIn(0, width * 4 / 3)
            }
            if (image.layoutParams.height != previewHeight || image.measuredHeight != previewHeight) {
                image.layoutParams.height = previewHeight
                // Its enclosing product card must measure the resized child in this same pass.
                image.forceLayout()
                (image.parent as View).forceLayout()
                cards.forceLayout()
                (cards.parent as View).forceLayout()
            }
            heights[0] += previewHeight
        }
        val pages = mutableListOf(0)
        var cardLimit = height
        if (heights.size > 1 && heights.sum() > height) {
            controls.measure(exactWidth, naturalHeight)
            cardLimit = (height - controls.measuredHeight).coerceAtLeast(0)
            var used = 0
            for ((index, cardHeight) in heights.withIndex()) {
                if (index > pages.last() && used + cardHeight > cardLimit) {
                    pages += index
                    used = 0
                }
                used += cardHeight
            }
        }
        page = page.coerceIn(0, pages.lastIndex)
        val start = pages[page]
        val end = pages.getOrNull(page + 1) ?: heights.size
        val expand = end == start + 1 && heights[start] > cardLimit
        for (index in heights.indices) {
            cards.getChildAt(index).visibility = if (!expand && index in start until end) VISIBLE else GONE
        }
        detail.visibility = if (expand) VISIBLE else GONE
        if (expand) showDetailFor(cards.getChildAt(start))
        val overflow = pages.size > 1
        controls.visibility = if (overflow) VISIBLE else GONE
        if (overflow) {
            previous.isEnabled = page > 0
            next.isEnabled = page < pages.lastIndex
            val position = "${page + 1} / ${pages.size}"
            if (indicator.text != position) indicator.text = position
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    // At very large font sizes even one card may be taller than the remaining split-screen space.
    private fun showDetailFor(card: View) {
        val lines = mutableListOf<String>()
        fun read(view: View) {
            when (view) {
                is TextView -> if (view.text.isNotBlank()) lines.add(view.text.toString())
                is ViewGroup -> for (i in 0 until view.childCount) read(view.getChildAt(i))
            }
        }
        read(card)
        val title = if (lines.firstOrNull()?.toIntOrNull() != null) lines.take(2).joinToString(" · ")
            else lines.firstOrNull() ?: "자세히 보기"
        if (detail.text != title) detail.text = title
        detail.contentDescription = "$title, 자세히 보기"
        detail.setOnClickListener {
            val dialog = AlertDialog.Builder(context).setTitle(title).setMessage(lines.joinToString("\n"))
            if (card.isClickable) {
                dialog.setPositiveButton("선택") { _, _ -> card.performClick() }
                dialog.setNegativeButton("닫기", null)
            } else dialog.setPositiveButton("확인", null)
            dialog.show()
        }
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()
}
