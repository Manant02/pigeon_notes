package ch.antoinette.pigeonnotes.ui.editor

import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.TextLayoutResult
import ch.antoinette.pigeonnotes.domain.markdown.InlineStyler

// Sizes relative to the font size: at 17 sp the box is 18 dp wide, like Material's own checkbox.
private const val BOX_EM = 18f / 17f
private const val GAP_EM = 9f / 17f
private const val CORNER_EM = 5f / 17f
private const val STROKE_EM = 2f / 17f

/** Half the height of a capital letter: how far above the baseline the box is centred. */
private const val CENTRE_EM = 0.355f

/** Room a checkbox takes in the text, gap to the item's text included, as a multiple of the font size. */
const val CHECKBOX_ADVANCE_EM = BOX_EM + GAP_EM

/**
 * Draws Material-style checkboxes over the `☐`/`☑` characters of a text. The characters themselves
 * are invisible and only reserve the room ([MarkdownPalette.checkboxSpan]), which is also how they are
 * told apart from a box character someone typed. Drawing instead of inline content, because the
 * editable text field can't hold any, and a list should look the same while it is edited.
 */
fun Modifier.drawCheckboxes(palette: MarkdownPalette, layout: () -> TextLayoutResult?): Modifier = drawBehind {
    val result = layout() ?: return@drawBehind
    val text = result.layoutInput.text
    val em = result.layoutInput.style.fontSize.toPx()
    for (span in text.spanStyles) {
        if (span.item.textGeometricTransform == null || span.start >= text.length) continue
        val left = result.getBoundingBox(span.start).left
        val centre = result.getLineBaseline(result.getLineForOffset(span.start)) - CENTRE_EM * em
        val checked = text[span.start] == InlineStyler.CHECKED_BOX
        drawCheckbox(Offset(left, centre - BOX_EM * em / 2), em, checked, palette)
    }
}

/** An outlined rounded box, or one filled with the accent colour and a tick in it. */
private fun DrawScope.drawCheckbox(topLeft: Offset, em: Float, checked: Boolean, palette: MarkdownPalette) {
    val size = BOX_EM * em
    val stroke = STROKE_EM * em
    val corner = CORNER_EM * em
    if (!checked) {
        // The stroke is centred on its path, so inset it to keep the outer size equal to the filled box.
        drawRoundRect(
            color = palette.muted,
            topLeft = topLeft + Offset(stroke / 2, stroke / 2),
            size = Size(size - stroke, size - stroke),
            cornerRadius = CornerRadius(corner - stroke / 2),
            style = Stroke(stroke),
        )
        return
    }
    drawRoundRect(palette.checkbox, topLeft, Size(size, size), CornerRadius(corner))
    val tick = Path().apply {
        moveTo(topLeft.x + size * 0.25f, topLeft.y + size * 0.52f)
        lineTo(topLeft.x + size * 0.43f, topLeft.y + size * 0.70f)
        lineTo(topLeft.x + size * 0.76f, topLeft.y + size * 0.33f)
    }
    drawPath(tick, palette.onCheckbox, style = Stroke(stroke, cap = StrokeCap.Round, join = StrokeJoin.Round))
}
