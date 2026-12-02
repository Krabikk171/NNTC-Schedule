package ru.krabikk.nntcschedule

import com.tom_roush.pdfbox.cos.COSBase
import com.tom_roush.pdfbox.cos.COSNumber
import kotlin.math.abs

/** A painted horizontal segment in the same page coordinates as the PDF text. */
data class PdfRowRule(val page: Int, val left: Float, val right: Float, val y: Float)

internal data class PdfRulePoint(val x: Float, val y: Float)

/** Track stroked paths in the text stripper's existing pass, excluding clipping paths and fills. */
internal class PdfRuleCollector {
    val rowRules = mutableListOf<PdfRowRule>()
    private val pending = mutableListOf<PdfRowRule>()
    private var page = 0
    private var cropLeft = 0f
    private var cropTop: Float? = null
    private var current: PdfRulePoint? = null
    private var start: PdfRulePoint? = null

    fun startPage(page: Int, cropLeft: Float, cropTop: Float?) {
        clearPath()
        this.page = page
        this.cropLeft = cropLeft
        this.cropTop = cropTop
    }

    fun accepts(operator: String): Boolean = cropTop != null && when (operator) {
        "m", "l", "h", "re", "c", "v", "y", "S", "s", "B", "B*", "b", "b*", "n", "f", "F", "f*" -> true
        else -> false
    }

    fun process(operator: String, operands: List<COSBase>, transform: (Float, Float) -> PdfRulePoint) {
        fun number(index: Int) = (operands.getOrNull(index) as? COSNumber)?.floatValue()
        fun point(index: Int): PdfRulePoint? = number(index)?.let { x ->
            number(index + 1)?.let { y -> transform(x, y) }
        }
        when (operator) {
            "m" -> { current = point(0); start = current }
            "l" -> point(0)?.let(::lineTo)
            "c", "v", "y" -> current = point(operands.size - 2)
            "h" -> start?.let(::lineTo)
            "re" -> {
                val x = number(0) ?: return
                val y = number(1) ?: return
                val width = number(2) ?: return
                val height = number(3) ?: return
                start = transform(x, y)
                current = start
                lineTo(transform(x + width, y))
                lineTo(transform(x + width, y + height))
                lineTo(transform(x, y + height))
                start?.let(::lineTo)
            }
            "S", "s", "B", "B*", "b", "b*" -> {
                if (operator == "s" || operator == "b" || operator == "b*") start?.let(::lineTo)
                rowRules += pending
                clearPath()
            }
            "n", "f", "F", "f*" -> clearPath()
        }
    }

    private fun lineTo(end: PdfRulePoint) {
        val begin = current
        val top = cropTop
        if (begin != null && top != null && abs(begin.y - end.y) < .15f && abs(begin.x - end.x) >= 14f) {
            pending += PdfRowRule(page, minOf(begin.x, end.x) - cropLeft, maxOf(begin.x, end.x) - cropLeft,
                top - (begin.y + end.y) / 2f)
        }
        current = end
    }

    private fun clearPath() {
        pending.clear()
        current = null
        start = null
    }
}

internal fun findPdfRowRule(
    rules: List<PdfRowRule>, groupX: Float, minY: Float, maxY: Float, anchorY: Float
): Float? = rules.asSequence()
    .filter { groupX in it.left..it.right && it.y > minY && it.y < maxY }
    .minByOrNull { abs(it.y - anchorY) }
    ?.y
