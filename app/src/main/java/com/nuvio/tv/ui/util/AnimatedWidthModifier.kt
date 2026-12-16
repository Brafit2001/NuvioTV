package com.nuvio.tv.ui.util

import androidx.compose.runtime.State
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.IntrinsicMeasurable
import androidx.compose.ui.layout.IntrinsicMeasureScope
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.node.LayoutModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.constrain

/**
 * Modifier.width(width.value) that reads the width while measuring. The expand-on-focus width
 * animation then re-lays out the card on each frame instead of recomposing all of it.
 */
fun Modifier.animatedWidth(width: State<Dp>): Modifier = this then AnimatedWidthElement(width)

private data class AnimatedWidthElement(val width: State<Dp>) : ModifierNodeElement<AnimatedWidthNode>() {
    override fun create() = AnimatedWidthNode(width)

    override fun update(node: AnimatedWidthNode) {
        node.width = width
    }
}

// Measures exactly like the node behind Modifier.width: a fixed width, coerced into the incoming
// constraints, with the incoming height constraints passed through.
private class AnimatedWidthNode(var width: State<Dp>) : LayoutModifierNode, Modifier.Node() {
    private fun Density.widthPx() = width.value.roundToPx().coerceAtLeast(0)

    override fun MeasureScope.measure(measurable: Measurable, constraints: Constraints): MeasureResult {
        val placeable = measurable.measure(constraints.constrain(Constraints.fixedWidth(widthPx())))
        return layout(placeable.width, placeable.height) { placeable.placeRelative(0, 0) }
    }

    override fun IntrinsicMeasureScope.minIntrinsicWidth(measurable: IntrinsicMeasurable, height: Int) = widthPx()

    override fun IntrinsicMeasureScope.maxIntrinsicWidth(measurable: IntrinsicMeasurable, height: Int) = widthPx()

    override fun IntrinsicMeasureScope.minIntrinsicHeight(measurable: IntrinsicMeasurable, width: Int) =
        measurable.minIntrinsicHeight(width)

    override fun IntrinsicMeasureScope.maxIntrinsicHeight(measurable: IntrinsicMeasurable, width: Int) =
        measurable.maxIntrinsicHeight(width)
}
