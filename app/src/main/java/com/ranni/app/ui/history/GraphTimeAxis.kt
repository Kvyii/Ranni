package com.ranni.app.ui.history

import java.time.LocalDate
import java.time.temporal.ChronoUnit
import kotlin.math.floor
import kotlin.math.roundToLong

/**
 * Maps between dates and horizontal pixels on the Progress graph, for a window that can be
 * dragged into the past. Shared by drawing and touch handling so they can never disagree.
 *
 * Day positions are measured from [originDate], the date at the left edge of the plot when the
 * window is at rest on the present ([panDays] = 0).
 */
internal class GraphTimeAxis(
    private val originDate: LocalDate,
    private val windowDays: Float,   // Length of the visible window
    private val panDays: Float,      // How far the window has been dragged into the past
    val plotLeft: Float,
    val plotWidth: Float
) {
    val plotRight: Float get() = plotLeft + plotWidth
    val pxPerDay: Float get() = plotWidth / windowDays

    /** First and last dates at least partly inside the window. */
    val firstVisibleDate: LocalDate get() = originDate.plusDays(floor(-panDays).toLong())
    val lastVisibleDate: LocalDate get() = originDate.plusDays(floor(windowDays - panDays).toLong())

    fun xOf(date: LocalDate): Float = xOfDay(ChronoUnit.DAYS.between(originDate, date).toFloat())

    private fun xOfDay(day: Float): Float = plotLeft + (day + panDays) * pxPerDay

    /** The whole date nearest to [x]; touches outside the plot resolve to its edges. */
    fun dateAt(x: Float): LocalDate {
        val day = (x.coerceIn(plotLeft, plotRight) - plotLeft) / pxPerDay - panDays
        return originDate.plusDays(day.roundToLong())
    }

    /**
     * Where the score marker sits for [selected]. While that date is inside the window the marker
     * is exactly on it; once it has been dragged out of view the marker waits at the edge it left
     * through and reads out whichever date is there.
     */
    fun cursorFor(selected: LocalDate): GraphCursor {
        val day = ChronoUnit.DAYS.between(originDate, selected).toFloat()
            .coerceIn(-panDays, windowDays - panDays)
        val wholeDay = floor(day)
        return GraphCursor(
            date = originDate.plusDays(wholeDay.toLong()),
            dayFraction = day - wholeDay,
            x = xOfDay(day)
        )
    }
}

/** Resolved score marker position; [dayFraction] is non-zero only while waiting at an edge. */
internal data class GraphCursor(val date: LocalDate, val dayFraction: Float, val x: Float)

/**
 * The score on [date]. Series only hold a point where the value changes, so this is the value of
 * the latest point on or before [date], or 0 before the first climb.
 */
internal fun List<GraphPoint>.valueOn(date: LocalDate): Float {
    val index = binarySearchBy(date) { it.date }
    // A negative result encodes the insertion point; the point before it is the one in effect
    val inEffect = if (index >= 0) index else -index - 2
    return if (inEffect >= 0) this[inEffect].value else 0f
}

/** Highest value the series reaches from [from] to [to] inclusive. */
internal fun List<GraphPoint>.peakBetween(from: LocalDate, to: LocalDate): Float =
    maxOf(valueOn(from), between(from, to, padding = 0).maxOfOrNull { it.value } ?: 0f)

/**
 * The points dated [from] to [to], plus [padding] extra on each side. The extra points keep the
 * smoothed curve's slope correct where it crosses the window edges, while sparing the renderer
 * from flattening the whole history on every frame of a drag.
 */
internal fun List<GraphPoint>.between(from: LocalDate, to: LocalDate, padding: Int): List<GraphPoint> {
    val start = binarySearchBy(from) { it.date }.let { if (it >= 0) it else -it - 1 }
    val end = binarySearchBy(to) { it.date }.let { if (it >= 0) it + 1 else -it - 1 }
    if (end < start) return emptyList()
    return subList((start - padding).coerceAtLeast(0), (end + padding).coerceAtMost(size))
}
