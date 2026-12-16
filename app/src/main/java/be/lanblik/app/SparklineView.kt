package be.lanblik.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.View

class SparklineView(
    context: Context,
    private val data: SparklineData,
    lineColor: Int,
    dotColor: Int
) : View(context) {
    private val density = resources.displayMetrics.density
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = lineColor
    }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = dotColor
    }

    init {
        contentDescription = data.summary
        isFocusable = true
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        minimumHeight = (32 * density).toInt()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val width = width.toFloat()
        val height = height.toFloat()
        if (width <= 0f || height <= 0f) return
        val padX = 4f * density
        val padY = 4f * density
        val drawingWidth = (width - padX * 2).coerceAtLeast(0f)
        val drawingHeight = (height - padY * 2).coerceAtLeast(0f)
        for (segment in data.segments) {
            if (segment.size >= 2) {
                for (index in 1 until segment.size) {
                    val start = segment[index - 1]
                    val end = segment[index]
                    canvas.drawLine(
                        padX + start.x * drawingWidth,
                        padY + start.y * drawingHeight,
                        padX + end.x * drawingWidth,
                        padY + end.y * drawingHeight,
                        stroke
                    )
                }
            }
            for (point in segment) {
                if (segment.size == 1) {
                    canvas.drawCircle(
                        padX + point.x * drawingWidth,
                        padY + point.y * drawingHeight,
                        2.5f * density,
                        dot
                    )
                }
            }
        }
        val lastSegment = data.segments.lastOrNull()
        val latest = lastSegment?.lastOrNull()
        if (latest != null) {
            canvas.drawCircle(
                padX + latest.x * drawingWidth,
                padY + latest.y * drawingHeight,
                3f * density,
                dot
            )
        }
    }
}
