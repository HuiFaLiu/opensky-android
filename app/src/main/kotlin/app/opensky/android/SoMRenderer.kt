package app.opensky.android

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import app.opensky.core.NormalizedControl

/**
 * Offscreen Set-of-Mark (SoM) visual grounding renderer with collision-avoidance placement.
 * Draws tiny, high-contrast numbered pill badges directly onto the in-memory JPEG Bitmap sent to the VLM
 * (completely invisible on the user's screen) while nudging overlapping badges so dense toolbars stay readable.
 */
object SoMRenderer {
    fun annotateCopy(source: Bitmap, controls: List<NormalizedControl>): Bitmap? {
        if (controls.isEmpty() || source.isRecycled) return null
        val targetW = source.width
        val targetH = source.height
        if (targetW <= 0 || targetH <= 0) return null

        val out = runCatching {
            Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
        }.getOrNull() ?: return null

        val canvas = Canvas(out)
        val drawOk = runCatching {
            if (source.width == targetW && source.height == targetH) {
                canvas.drawBitmap(source, 0f, 0f, null)
            } else {
                canvas.drawBitmap(
                    source,
                    null,
                    Rect(0, 0, targetW, targetH),
                    Paint(Paint.FILTER_BITMAP_FLAG)
                )
            }
            true
        }.getOrDefault(false)
        if (!drawOk) {
            out.recycle()
            return null
        }

        val w = targetW.toFloat()
        val h = targetH.toFloat()
        val scale = (w / 720f).coerceIn(0.75f, 1.5f)
        val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = 1.4f * scale
        }
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.1f * scale
        }
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 13.5f * scale
            textAlign = Paint.Align.CENTER
            typeface = Typeface.DEFAULT_BOLD
        }
        val pillH = 18f * scale
        val padH = 5f * scale
        val radius = pillH / 2f
        val fm = textPaint.fontMetrics
        val baselineOffset = -(fm.ascent + fm.descent) / 2f
        val placed = ArrayList<RectF>(controls.size)

        try {
            controls.forEachIndexed { idx, ctrl ->
                val num = (idx + 1).toString()
                val leftPx = ((ctrl.left / 1000.0) * w).toFloat()
                val topPx = ((ctrl.top / 1000.0) * h).toFloat()
                val rightPx = (((ctrl.left + ctrl.width) / 1000.0) * w).toFloat()
                val bottomPx = (((ctrl.top + ctrl.height) / 1000.0) * h).toFloat()
                val tw = textPaint.measureText(num)
                val pillW = maxOf(pillH, tw + padH * 2f)

                val maxX = (w - pillW - 1f).coerceAtLeast(1f)
                val maxY = (h - pillH - 1f).coerceAtLeast(1f)
                val gap = 2f * scale
                val isCompactControl = (rightPx - leftPx) <= pillW * 2.2f || (bottomPx - topPx) <= pillH * 2.2f
                val outsidePositions = listOf(
                    leftPx to (topPx - pillH - gap),
                    (rightPx + gap) to topPx,
                    (leftPx - pillW - gap) to topPx,
                    leftPx to (bottomPx + gap)
                )
                val insidePositions = listOf(
                    leftPx to topPx,
                    (rightPx - pillW) to topPx,
                    leftPx to (bottomPx - pillH),
                    (rightPx - pillW) to (bottomPx - pillH)
                )
                val fallbackPositions = listOf(
                    (leftPx + pillW + gap) to topPx,
                    leftPx to (topPx + pillH + gap)
                )
                val orderedRaw = if (isCompactControl) {
                    outsidePositions + insidePositions + fallbackPositions
                } else {
                    insidePositions + outsidePositions + fallbackPositions
                }
                val candidates = orderedRaw.map { (x, y) ->
                    val cx = x.coerceIn(1f, maxX)
                    val cy = y.coerceIn(1f, maxY)
                    RectF(cx, cy, cx + pillW, cy + pillH)
                }
                val ctrlCx = (leftPx + rightPx) / 2f
                val ctrlCy = (topPx + bottomPx) / 2f
                val firstClearIdx = candidates.indexOfFirst { test ->
                    placed.none { RectF.intersects(it, test) } && !test.contains(ctrlCx, ctrlCy)
                }.takeIf { it >= 0 } ?: candidates.indexOfFirst { test ->
                    placed.none { RectF.intersects(it, test) }
                }
                val chosenIdx = if (firstClearIdx >= 0) {
                    firstClearIdx
                } else {
                    candidates.indices.minBy { cIdx ->
                        val test = candidates[cIdx]
                        val overlap = placed.sumOf { existing ->
                            val ox = (minOf(existing.right, test.right) - maxOf(existing.left, test.left)).coerceAtLeast(0f)
                            val oy = (minOf(existing.bottom, test.bottom) - maxOf(existing.top, test.top)).coerceAtLeast(0f)
                            (ox * oy).toDouble()
                        }
                        overlap + if (test.contains(ctrlCx, ctrlCy)) 10_000.0 else 0.0
                    }
                }
                val chosen = candidates[chosenIdx]
                placed.add(chosen)

                bgPaint.color = when (ctrl.role.lowercase()) {
                    "edittext" -> 0xE60EA5E9.toInt()
                    "button" -> 0xE616A34A.toInt()
                    "seekbar", "slider" -> 0xE6D97706.toInt()
                    else -> 0xD9111827.toInt()
                }
                val ctrlBox = RectF(leftPx, topPx, rightPx, bottomPx)
                val placedOutside = !ctrlBox.contains(chosen.centerX(), chosen.centerY())
                if (placedOutside && rightPx - leftPx >= 4f && bottomPx - topPx >= 4f) {
                    boxPaint.color = (bgPaint.color and 0x00FFFFFF) or 0x73000000
                    canvas.drawRect(leftPx, topPx, rightPx, bottomPx, boxPaint)
                }
                canvas.drawRoundRect(chosen, radius, radius, bgPaint)
                canvas.drawRoundRect(chosen, radius, radius, strokePaint)
                canvas.drawText(num, chosen.centerX(), chosen.centerY() + baselineOffset, textPaint)
            }
        } catch (t: Throwable) {
            out.recycle()
            throw t
        }
        return out
    }
}
