package com.nuvio.tv.ui.components

import androidx.compose.foundation.border
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.unit.dp
import com.nuvio.tv.domain.model.CardDepthStyle
import com.nuvio.tv.domain.model.CardDepthSurface
import com.nuvio.tv.domain.model.DEFAULT_CARD_DEPTH_EDGE_COVERAGE

val LocalCardDepthStyle = staticCompositionLocalOf { CardDepthStyle() }

fun Modifier.nuvioCardDepth(
    shape: Shape,
    surface: CardDepthSurface,
    style: CardDepthStyle,
    fallbackBorderAlpha: Float = 0f
): Modifier {
    if (!style.isEnabledFor(surface)) {
        return if (fallbackBorderAlpha > 0f) {
            border(
                width = 1.dp,
                color = Color.White.copy(alpha = fallbackBorderAlpha),
                shape = shape
            )
        } else {
            this
        }
    }

    return cardDepthVisual(
        shape = shape,
        edgeStrength = style.edgeStrength.toFloat(),
        sheenStrength = style.sheenStrength.toFloat(),
        edgeCoverage = style.edgeCoverage.toFloat()
    )
}

fun Modifier.cardDepthVisual(
    shape: Shape,
    edgeStrength: Float,
    sheenStrength: Float,
    edgeCoverage: Float = DEFAULT_CARD_DEPTH_EDGE_COVERAGE.toFloat()
): Modifier {
    val edgeTop = edgeStrength.coerceIn(0f, 100f) / 100f
    val sheen = sheenStrength.coerceIn(0f, 100f) / 100f
    val coverage = edgeCoverage.coerceIn(0f, 100f) / 100f

    if (edgeTop <= 0f && sheen <= 0f) return this

    return drawWithCache {
        val edgeBrush = if (edgeTop > 0f) {
            Brush.verticalGradient(
                colors = listOf(
                    Color.White.copy(alpha = edgeTop),
                    Color.White.copy(alpha = edgeTop * (0.33f + 0.67f * coverage)),
                    Color.White.copy(alpha = edgeTop * coverage)
                ),
                startY = 0f,
                endY = size.height
            )
        } else null
        val strokeWidthPx = 1.dp.toPx()
        val halfStroke = strokeWidthPx / 2f
        val borderStroke = if (edgeBrush != null) Stroke(width = strokeWidthPx) else null
        val borderOutline = if (edgeBrush != null) {
            shape.createOutline(
                size = Size(
                    (size.width - strokeWidthPx).coerceAtLeast(0f),
                    (size.height - strokeWidthPx).coerceAtLeast(0f)
                ),
                layoutDirection = layoutDirection,
                density = this
            )
        } else null

        val sheenHeight = size.height * 0.22f
        val sheenBrush = if (sheen > 0f && sheenHeight > 0f) {
            Brush.verticalGradient(
                colors = listOf(
                    Color.White.copy(alpha = sheen),
                    Color.Transparent
                ),
                startY = 0f,
                endY = sheenHeight
            )
        } else null
        val sheenSize = Size(size.width, sheenHeight)

        onDrawWithContent {
            drawContent()
            if (sheenBrush != null) {
                drawRect(brush = sheenBrush, size = sheenSize)
            }
            if (edgeBrush != null && borderOutline != null && borderStroke != null) {
                translate(left = halfStroke, top = halfStroke) {
                    drawOutline(
                        outline = borderOutline,
                        brush = edgeBrush,
                        style = borderStroke
                    )
                }
            }
        }
    }
}
