package com.asnapper.app.pin

import android.content.Context
import android.view.View
import android.view.ViewGroup
import kotlin.math.max
import kotlin.math.min

/**
 * Compact responsive multi-row flow layout for the pinned image action menu.
 * Automatically lays out items in 1 row when the image is wide, or cleanly wraps into
 * 2 (or 3) balanced rows as the image is resized narrower.
 */
class PinToolbarFlowLayout(context: Context) : ViewGroup(context) {

    private val density = context.resources.displayMetrics.density
    var maxAllowedWidthPx: Int = (280 * density).toInt()
        set(value) {
            if (field != value) {
                field = value
                requestLayout()
            }
        }

    private val hSpacing = (2 * density).toInt()
    private val vSpacing = (2 * density).toInt()

    private data class Row(
        val views: MutableList<View> = mutableListOf(),
        var width: Int = 0,
        var height: Int = 0
    )

    private val rows = mutableListOf<Row>()

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val specWidth = MeasureSpec.getSize(widthMeasureSpec)
        val limitW = if (MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.UNSPECIFIED && specWidth > 0) {
            min(maxAllowedWidthPx, specWidth)
        } else {
            maxAllowedWidthPx
        }
        val innerMaxW = (limitW - paddingLeft - paddingRight).coerceAtLeast((120 * density).toInt())

        rows.clear()
        val childSpecW = MeasureSpec.makeMeasureSpec(innerMaxW, MeasureSpec.AT_MOST)
        val childSpecH = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)

        var currentRow = Row()
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (child.visibility == View.GONE) continue
            child.measure(childSpecW, childSpecH)
            val cw = child.measuredWidth
            val ch = child.measuredHeight

            val neededW = if (currentRow.views.isEmpty()) cw else currentRow.width + hSpacing + cw
            if (currentRow.views.isNotEmpty() && neededW > innerMaxW) {
                rows.add(currentRow)
                currentRow = Row()
            }
            if (currentRow.views.isNotEmpty()) {
                currentRow.width += hSpacing
            }
            currentRow.views.add(child)
            currentRow.width += cw
            currentRow.height = max(currentRow.height, ch)
        }
        if (currentRow.views.isNotEmpty()) {
            rows.add(currentRow)
        }

        // Balance 2-row layout slightly if row 2 has only 1 orphan item while row 1 has many
        if (rows.size == 2 && rows[1].views.size == 1 && rows[0].views.size >= 5) {
            val moved = rows[0].views.removeAt(rows[0].views.lastIndex)
            rows[1].views.add(0, moved)
            recalcRow(rows[0])
            recalcRow(rows[1])
        }

        var maxRowW = 0
        var totalH = paddingTop + paddingBottom
        rows.forEachIndexed { idx, row ->
            maxRowW = max(maxRowW, row.width)
            totalH += row.height
            if (idx > 0) totalH += vSpacing
        }

        val finalW = (maxRowW + paddingLeft + paddingRight).coerceAtLeast(suggestedMinimumWidth)
        val finalH = totalH.coerceAtLeast(suggestedMinimumHeight)
        setMeasuredDimension(finalW, finalH)
    }

    private fun recalcRow(row: Row) {
        var w = 0
        var h = 0
        row.views.forEachIndexed { idx, v ->
            if (idx > 0) w += hSpacing
            w += v.measuredWidth
            h = max(h, v.measuredHeight)
        }
        row.width = w
        row.height = h
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val contentW = (r - l) - paddingLeft - paddingRight
        var y = paddingTop
        rows.forEachIndexed { idx, row ->
            if (idx > 0) y += vSpacing
            // Center each row horizontally inside the pill
            var x = paddingLeft + ((contentW - row.width) / 2).coerceAtLeast(0)
            row.views.forEach { child ->
                val cw = child.measuredWidth
                val ch = child.measuredHeight
                val topOffset = (row.height - ch) / 2
                child.layout(x, y + topOffset, x + cw, y + topOffset + ch)
                x += cw + hSpacing
            }
            y += row.height
        }
    }
}
