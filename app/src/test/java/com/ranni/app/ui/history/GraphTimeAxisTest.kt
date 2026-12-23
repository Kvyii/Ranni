package com.ranni.app.ui.history

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

/** Tests the date/pixel mapping and score lookup behind the Progress graph's drag and marker. */
class GraphTimeAxisTest {

    private val origin = LocalDate.of(2026, 1, 1)

    // 100-day window drawn 1000px wide starting at x = 50, i.e. 10px per day
    private fun axis(panDays: Float = 0f) =
        GraphTimeAxis(origin, windowDays = 100f, panDays = panDays, plotLeft = 50f, plotWidth = 1000f)

    @Test
    fun `dates and pixels round-trip at rest and while dragged`() {
        listOf(0f, 12.4f, 300f).forEach { pan ->
            val axis = axis(pan)
            val date = axis.firstVisibleDate.plusDays(40)
            assertEquals("pan=$pan", date, axis.dateAt(axis.xOf(date)))
        }
    }

    @Test
    fun `dragging into the past moves dates right`() {
        assertEquals(50f, axis().xOf(origin), 0.01f)
        assertEquals(250f, axis(panDays = 20f).xOf(origin), 0.01f)
        assertEquals(origin.minusDays(20), axis(panDays = 20f).firstVisibleDate)
        assertEquals(origin.plusDays(80), axis(panDays = 20f).lastVisibleDate)
    }

    @Test
    fun `touches outside the plot resolve to its edges`() {
        assertEquals(origin, axis().dateAt(-500f))
        assertEquals(origin.plusDays(100), axis().dateAt(5000f))
    }

    @Test
    fun `marker sits exactly on a visible date`() {
        val cursor = axis(panDays = 0.5f).cursorFor(origin.plusDays(30))
        assertEquals(origin.plusDays(30), cursor.date)
        assertEquals(0f, cursor.dayFraction, 0.001f)
        assertEquals(355f, cursor.x, 0.01f)
    }

    @Test
    fun `marker waits at the edge its date was dragged out through`() {
        val right = axis(panDays = 30.25f).cursorFor(origin.plusDays(95))
        assertEquals(1050f, right.x, 0.01f)
        assertEquals("Reads out the date at the right edge", origin.plusDays(69), right.date)
        assertEquals(0.75f, right.dayFraction, 0.001f)

        val left = axis().cursorFor(origin.minusDays(10))
        assertEquals(50f, left.x, 0.01f)
        assertEquals(origin, left.date)
    }

    private val series = listOf(
        GraphPoint(origin, 0f),
        GraphPoint(origin.plusDays(10), 80f),
        GraphPoint(origin.plusDays(20), 30f),
    )

    @Test
    fun `valueOn holds each value until the next change`() {
        assertEquals("Before any data", 0f, series.valueOn(origin.minusDays(5)), 0f)
        assertEquals("On a change", 80f, series.valueOn(origin.plusDays(10)), 0f)
        assertEquals("Between changes", 80f, series.valueOn(origin.plusDays(19)), 0f)
        assertEquals("After the last change", 30f, series.valueOn(origin.plusDays(500)), 0f)
        assertEquals("Empty series", 0f, emptyList<GraphPoint>().valueOn(origin), 0f)
    }

    @Test
    fun `peakBetween only sees the window, including a value carried into it`() {
        assertEquals(80f, series.peakBetween(origin, origin.plusDays(50)), 0f)
        assertEquals("No points inside", 80f, series.peakBetween(origin.plusDays(12), origin.plusDays(15)), 0f)
        assertEquals("Peak left of the window", 30f, series.peakBetween(origin.plusDays(20), origin.plusDays(50)), 0f)
    }

    @Test
    fun `between returns the window plus padding, within bounds`() {
        val from = origin.plusDays(5)
        val to = origin.plusDays(15)
        assertEquals(listOf(series[1]), series.between(from, to, padding = 0))
        assertEquals(series, series.between(from, to, padding = 1))
        assertEquals(series, series.between(from, to, padding = 50))
        assertTrue(emptyList<GraphPoint>().between(from, to, padding = 8).isEmpty())
    }
}
