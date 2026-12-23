package com.ranni.app.ui.history

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.gestures.rememberScrollableState
import androidx.compose.foundation.gestures.scrollable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.util.lerp
import com.ranni.app.R
import com.ranni.app.data.model.InjurySeverity
import com.ranni.app.data.model.isOutlineGym
import com.ranni.app.data.model.needsContrastRing
import com.ranni.app.data.model.routeColor
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters

private val dateFormatter = DateTimeFormatter.ofPattern("dd/MM/yy")

/** Number of straight-line samples used to flatten each cubic segment in [appendSmoothRun]. */
private const val CURVE_SAMPLES_PER_SEGMENT = 12

/** Off-screen points kept on each side of the window so the curve's edge slopes stay correct. */
private const val CURVE_EDGE_POINTS = 8

/** Gap between the graph's visible content and the sides of the screen. */
private val SIDE_PADDING = 16.dp

// Plot margins inside the canvas. The side ones include SIDE_PADDING because the canvas and its
// touch layers run the full width of the screen, so drags can start right at its edges. The top
// one holds the score readout, so it never covers the lines; the bottom one holds the week ticks
// and dates.
private val PLOT_MARGIN_LEFT = SIDE_PADDING + 34.dp
private val PLOT_MARGIN_RIGHT = SIDE_PADDING + 8.dp
private val PLOT_MARGIN_TOP = 26.dp
private val PLOT_MARGIN_BOTTOM = 44.dp

/** Height of the draggable date area: the bottom margin, topped up to a 48dp touch target. */
private val DATE_STRIP_HEIGHT = 48.dp

/**
 * Builds the main line's path: straight through every segment where both endpoints are at
 * value 0 (a real "nothing happened" gap — smoothing it would fabricate motion that never
 * occurred, which is exactly the bug this graph used to have), and smoothly curved through every
 * other segment (real climbing activity, where a curve reads better than sharp staircase steps).
 *
 * [pts] must already be in pixel space; [floorY] is the pixel y of value = 0.
 */
private fun buildMonotonePath(pts: List<Offset>, floorY: Float): Path {
    val path = Path()
    if (pts.isEmpty()) return path
    if (pts.size == 1) {
        path.moveTo(pts[0].x, pts[0].y.coerceAtMost(floorY))
        return path
    }

    // A segment is "zero-to-zero" when both endpoints sit on the floor line — i.e. the real
    // value was 0 at both ends, not just visually near it (floats, so use a tight epsilon).
    fun isZero(y: Float) = kotlin.math.abs(y - floorY) < 0.01f

    // Classify each segment (pts[i] to pts[i+1]) as flat (both ends at 0 — draw straight, no
    // smoothing) or curved (real activity on at least one end — eligible for smoothing).
    // Then group consecutive curved segments into runs; each run is smoothed independently so a
    // curve never spans across a flat-zero boundary into the next run — that boundary is
    // exactly where the old bug fabricated an early rise out of zero.
    path.moveTo(pts[0].x, pts[0].y.coerceAtMost(floorY))
    var runStart = 0
    var i = 0
    while (i < pts.size - 1) {
        if (isZero(pts[i].y) && isZero(pts[i + 1].y)) {
            // Flush any pending curved run up to (but not including) this flat segment first.
            if (i > runStart) appendSmoothRun(path, pts.subList(runStart, i + 1), floorY)
            path.lineTo(pts[i + 1].x, pts[i + 1].y.coerceAtMost(floorY))
            runStart = i + 1
        }
        i++
    }
    // Flush any trailing curved run that reaches the end of the series.
    if (runStart < pts.size - 1) appendSmoothRun(path, pts.subList(runStart, pts.size), floorY)
    return path
}

/**
 * Appends a monotone cubic Hermite curve through [pts] to [path] (assumes the path is already
 * positioned at pts[0] via a prior moveTo/lineTo). Guarantees the curve passes through every
 * point and never wildly overshoots between adjacent points (Fritsch–Carlson limiting).
 *
 * [floorY] is the pixel y-position of value = 0. The Fritsch–Carlson radius-3 tangent clamp
 * prevents *wild* overshoot but does not guarantee a segment stays within its own two endpoints'
 * range — a steep decline immediately followed by a near-flat run can still produce a tangent
 * that dips the curve slightly below 0 right after crossing it. Since values can never
 * legitimately be negative, the curve is flattened into short line segments and each sampled y
 * is clamped to [floorY] (pixel space is flipped, so "below 0" means "y > floorY").
 */
private fun appendSmoothRun(path: Path, pts: List<Offset>, floorY: Float) {
    if (pts.size < 2) return

    // Step 1: compute secant slopes between consecutive points
    val n = pts.size
    val dx = FloatArray(n - 1) { i -> pts[i + 1].x - pts[i].x }
    val dy = FloatArray(n - 1) { i -> pts[i + 1].y - pts[i].y }
    val secants = FloatArray(n - 1) { i -> if (dx[i] != 0f) dy[i] / dx[i] else 0f }

    // Step 2: initialise tangents using the average of neighbouring secants
    val tangents = FloatArray(n)
    tangents[0] = secants[0]
    tangents[n - 1] = secants[n - 2]
    for (i in 1 until n - 1) {
        tangents[i] = (secants[i - 1] + secants[i]) / 2f
    }

    // Step 3: enforce monotonicity — scale tangents that would cause overshoot
    for (i in 0 until n - 1) {
        if (secants[i] == 0f) {
            // Flat segment: force both endpoints to zero so the curve stays flat. Applies to
            // any flat run (zero floor or a non-zero plateau) — a bounded tangent for non-zero
            // plateaus was tried and caused real overshoot beyond the data's own range, so flat
            // segments render as sharp corners here; only the segment shape is affected; values
            // themselves stay exact.
            tangents[i] = 0f
            tangents[i + 1] = 0f
        } else {
            val alpha = tangents[i] / secants[i]
            val beta = tangents[i + 1] / secants[i]
            val norm = alpha * alpha + beta * beta
            if (norm > 9f) {
                // Clamp to the Fritsch–Carlson circle of radius 3 to prevent overshoot
                val scale = 3f / kotlin.math.sqrt(norm)
                tangents[i] = alpha * scale * secants[i]
                tangents[i + 1] = beta * scale * secants[i]
            }
        }
    }

    // Step 4: flatten each cubic Bezier segment into short line segments, clamping every
    // sampled y to floorY so the rendered curve can never dip below the value = 0 axis line,
    // even where the tangent math above allows a small undershoot mid-segment.
    for (i in 0 until n - 1) {
        val cp1x = pts[i].x + dx[i] / 3f
        val cp1y = pts[i].y + tangents[i] * dx[i] / 3f
        val cp2x = pts[i + 1].x - dx[i] / 3f
        val cp2y = pts[i + 1].y - tangents[i + 1] * dx[i] / 3f
        for (s in 1..CURVE_SAMPLES_PER_SEGMENT) {
            val t = s.toFloat() / CURVE_SAMPLES_PER_SEGMENT
            val u = 1f - t
            val x = u * u * u * pts[i].x + 3f * u * u * t * cp1x + 3f * u * t * t * cp2x + t * t * t * pts[i + 1].x
            val y = u * u * u * pts[i].y + 3f * u * u * t * cp1y + 3f * u * t * t * cp2y + t * t * t * pts[i + 1].y
            path.lineTo(x, y.coerceAtMost(floorY))
        }
    }
}

/**
 * Builds a straight-segment (non-curved) path through [pts]. Unlike a smoothed spline, a
 * straight line between two points can never rise above the higher of its two endpoints —
 * used for the flash-only line so it is mathematically guaranteed to never render above the
 * main line's curve at any pixel, given its endpoint values are already clamped to the main
 * line's values at the same dates (see computeGraphPointSeries).
 */
private fun buildLinearPath(pts: List<Offset>): Path {
    val path = Path()
    if (pts.isEmpty()) return path
    path.moveTo(pts[0].x, pts[0].y)
    for (i in 1 until pts.size) {
        path.lineTo(pts[i].x, pts[i].y)
    }
    return path
}

@Composable
fun MetricsGraph(
    data: List<GraphPoint>,
    title: String,
    weeklyActivity: List<WeekActivity> = emptyList(),
    showClimbs: Boolean = true,
    showExercises: Boolean = true,
    // Optional second trend line — same rolling-average calculation as `data`, computed over a
    // restricted climb set (e.g. flashes only). Drawn as a sparsely dotted line in its own color
    // so it reads as a secondary series rather than competing with the main line.
    secondaryData: List<GraphPoint>? = null,
    // Explicit axis date bounds so dots span the full timeline window even when the line
    // starts later (first climb date). Defaults to data range if not provided.
    axisMinDate: LocalDate? = null,
    axisMaxDate: LocalDate? = null,
    // How many days into the past the window can be dragged by the date area; 0 disables it.
    maxPanDays: Int = 0,
    // Called with the window's distance from the present, in days, whenever it comes to rest.
    onWindowSettled: (offsetDays: Int) -> Unit = {},
    modifier: Modifier = Modifier
) {
    if (data.isEmpty()) {
        Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text("No climb data yet", style = MaterialTheme.typography.bodyMedium)
        }
        return
    }

    Column(modifier = modifier) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmall,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth().padding(horizontal = SIDE_PADDING).padding(bottom = 4.dp)
        )

        val lineColor = MaterialTheme.colorScheme.primary
        // Distinct accent color for the flash-only line so it reads as a separate series.
        // Darkened (not just a different hue) so a thick, same-width dashed line still reads as
        // clearly secondary to the solid main line instead of competing with it for attention.
        val secondaryLineColor = androidx.compose.ui.graphics.lerp(
            MaterialTheme.colorScheme.tertiary, Color.Black, 0.35f
        )
        val axisColor = MaterialTheme.colorScheme.outlineVariant
        val labelColor = MaterialTheme.colorScheme.onSurfaceVariant
        // Captured here so they are accessible inside the Canvas DrawScope
        val exerciseDotColor = MaterialTheme.colorScheme.onSurfaceVariant
        val gymSeparatorColor = MaterialTheme.colorScheme.outlineVariant
        // Hairline ring drawn over every filled dot for contrast on light and dark themes
        val dotOutlineColor = MaterialTheme.colorScheme.outline
        val labelStyle = TextStyle(fontSize = 10.sp, color = labelColor)
        val readoutStyle = TextStyle(fontSize = 12.sp, color = labelColor)
        // Cache large enough for every label in one frame, so dragging re-measures only new text
        val textMeasurer = rememberTextMeasurer(cacheSize = 64)
        val readoutValueStyle = SpanStyle(
            color = MaterialTheme.colorScheme.onSurface,
            fontWeight = FontWeight.Bold
        )
        val backgroundColor = MaterialTheme.colorScheme.background

        // Pre-colored skull painters resolved once in Composable scope for use inside Canvas
        val skullPainters = mapOf(
            InjurySeverity.MILD     to painterResource(R.drawable.skull_mild),
            InjurySeverity.MODERATE to painterResource(R.drawable.skull_moderate),
            InjurySeverity.SEVERE   to painterResource(R.drawable.skull_severe),
            InjurySeverity.DEATH    to painterResource(R.drawable.skull_death),
        )

        // Use explicit axis bounds when provided so dots span the full weekly-activity range
        // even when the line starts later (i.e. the first climb date is after the timeline start).
        // Add a half-week margin on each side so the first/last columns never land at the edges
        val axisStartDate = axisMinDate ?: data.first().date
        val axisEndDate = axisMaxDate ?: data.last().date
        val minDate = axisStartDate.minusDays(4)
        val maxDate = axisEndDate.plusDays(4)
        val totalDays = ChronoUnit.DAYS.between(minDate, maxDate).toFloat().coerceAtLeast(1f)

        // How far the window has been dragged into the past; back to the present if it is resized
        var panDays by remember(minDate, maxDate) { mutableFloatStateOf(0f) }
        // Date picked by touching the plot; null follows the current date
        var selectedDate by remember { mutableStateOf<LocalDate?>(null) }

        // Current date <-> pixel mapping for a canvas [width] pixels wide
        fun Density.timeAxis(width: Float) = GraphTimeAxis(
            originDate = minDate,
            windowDays = totalDays,
            panDays = panDays,
            plotLeft = PLOT_MARGIN_LEFT.toPx(),
            plotWidth = width - PLOT_MARGIN_LEFT.toPx() - PLOT_MARGIN_RIGHT.toPx()
        )

        // Y-axis scale is driven only by values inside the visible window — off-screen points
        // must not stretch the scale, or the visible curve gets squashed/clipped against
        // the top of the plot by a peak that's never actually shown.
        // Includes the secondary (flash-only) series too, so if it ever peaks higher than
        // the main line the scale still accommodates it instead of clipping it off-plot.
        // Derived, so dragging only recomposes when the visible peak actually changes.
        val dataMaxY by remember(data, secondaryData, minDate, maxDate) {
            derivedStateOf {
                // Only dates are needed here, so the axis' pixel size is irrelevant
                val axis = GraphTimeAxis(minDate, totalDays, panDays, plotLeft = 0f, plotWidth = 1f)
                listOf(data, secondaryData.orEmpty())
                    .maxOf { it.peakBetween(axis.firstVisibleDate, axis.lastVisibleDate) }
                    .coerceAtLeast(1f)
            }
        }
        // Add 10% headroom above the real peak so the curve never renders flush against the
        // top of the plot — without this, a point exactly at the max value draws at the very
        // top pixel and reads as if the line were clipped/truncated.
        // Animated so the scale glides instead of jumping when a drag reveals or hides a peak.
        val maxY by animateFloatAsState(
            targetValue = dataMaxY * 1.1f,
            animationSpec = spring(stiffness = Spring.StiffnessMediumLow, visibilityThreshold = 0.5f),
            label = "graphMaxY"
        )

        // Edge swipes over the graph belong to it, not to Android's Back gesture; otherwise a drag
        // started at the side of the screen leaves the app. Android honours at most 200dp of this
        // per edge, counted from the bottom up, so the date strip is always covered and a tall
        // graph may keep Back near its top. Back still works on the rest of the page.
        BoxWithConstraints(modifier = Modifier.fillMaxSize().systemGestureExclusion()) {
        val canvasWidth = constraints.maxWidth.toFloat()
        val density = LocalDensity.current

        // Dragging right (positive delta) pulls older dates into view. Only the part of the
        // movement that fits within the limits is consumed, which also ends a fling at a limit.
        val panState = rememberScrollableState { delta ->
            val pxPerDay = with(density) { timeAxis(canvasWidth) }.pxPerDay
            if (pxPerDay <= 0f) return@rememberScrollableState 0f
            val previous = panDays
            panDays = (previous + delta / pxPerDay).coerceIn(0f, maxPanDays.toFloat())
            (panDays - previous) * pxPerDay
        }

        // Report the resting position after each drag/fling, and once on entry (offset 0)
        val currentOnWindowSettled by rememberUpdatedState(onWindowSettled)
        LaunchedEffect(panState, minDate, maxDate) {
            snapshotFlow { panState.isScrollInProgress }.collect { inProgress ->
                if (!inProgress) currentOnWindowSettled(panDays.toInt())
            }
        }

        Canvas(modifier = Modifier.fillMaxSize()) {
            val axis = timeAxis(size.width)
            val leftPadding = axis.plotLeft
            val topPadding = PLOT_MARGIN_TOP.toPx()
            val plotWidth = axis.plotWidth
            val plotHeight = size.height - PLOT_MARGIN_BOTTOM.toPx() - topPadding

            if (plotWidth <= 0 || plotHeight <= 0) return@Canvas

            // Draw Y axis
            drawLine(
                color = axisColor,
                start = Offset(leftPadding, topPadding),
                end = Offset(leftPadding, topPadding + plotHeight),
                strokeWidth = 1.dp.toPx()
            )
            // Draw X axis
            drawLine(
                color = axisColor,
                start = Offset(leftPadding, topPadding + plotHeight),
                end = Offset(leftPadding + plotWidth, topPadding + plotHeight),
                strokeWidth = 1.dp.toPx()
            )

            // Y-axis labels: 0, mid, max
            val yLabels = listOf(0f, maxY / 2f, maxY)
            yLabels.forEach { value ->
                val y = topPadding + plotHeight - (value / maxY) * plotHeight
                val label = if (value == 0f) "0" else String.format("%.0f", value)
                val measured = textMeasurer.measure(label, labelStyle)
                drawText(
                    measured,
                    topLeft = Offset(leftPadding - measured.size.width - 6.dp.toPx(), y - measured.size.height / 2f)
                )
                // Grid line
                if (value > 0f) {
                    drawLine(
                        color = axisColor.copy(alpha = 0.3f),
                        start = Offset(leftPadding, y),
                        end = Offset(leftPadding + plotWidth, y),
                        strokeWidth = 0.5.dp.toPx()
                    )
                }
            }

            // X-axis tick marks at every week-start Monday. Labels go on this week's Monday and
            // every half window before it, so two or three are always in view. They belong to
            // fixed dates, which is what makes them travel with the finger during a drag.
            val axisEndMonday = axisEndDate.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
            val weeksPerLabel = (ChronoUnit.WEEKS.between(axisStartDate, axisEndMonday) / 2).coerceAtLeast(1)

            // Labelled ticks are taller and thicker
            val tickHeight = 3.dp.toPx()
            val labelledTickHeight = 6.dp.toPx()
            val labelYOffset = topPadding + plotHeight + labelledTickHeight + 3.dp.toPx()
            // Labels slide off past the plot edges instead of popping out with their tick, so
            // start and stop a little beyond the window.
            val labelOverhang = 72.dp.toPx()
            var tickMonday = axis.dateAt(leftPadding)
                .minusDays((labelOverhang / axis.pxPerDay).toLong())
                .with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
            while (axis.xOf(tickMonday) <= axis.plotRight + labelOverhang) {
                val tickX = axis.xOf(tickMonday)
                // No labels after this week: the graph never extends into the future
                val isLabelled = !tickMonday.isAfter(axisEndMonday) &&
                    ChronoUnit.WEEKS.between(tickMonday, axisEndMonday) % weeksPerLabel == 0L
                if (tickX in leftPadding..axis.plotRight && !tickMonday.isAfter(axisEndMonday)) {
                    drawLine(
                        color = axisColor,
                        start = Offset(tickX, topPadding + plotHeight),
                        end = Offset(tickX, topPadding + plotHeight + if (isLabelled) labelledTickHeight else tickHeight),
                        strokeWidth = if (isLabelled) 2.dp.toPx() else 1.dp.toPx()
                    )
                }
                if (isLabelled) {
                    val measured = textMeasurer.measure(tickMonday.format(dateFormatter), labelStyle)
                    drawText(measured, topLeft = Offset(tickX - measured.size.width / 2f, labelYOffset))
                }
                tickMonday = tickMonday.plusWeeks(1)
            }

            // --- Weekly activity dots: drawn on the plot area, rising from X-axis ---
            val dotRadius = 3.dp.toPx()
            val dotSpacing = 1.dp.toPx()      // vertical gap between dots
            val columnGap = 2.dp.toPx()        // horizontal gap between exercise & climb columns
            val dotStep = dotRadius * 2 + dotSpacing  // vertical stride per dot
            val separatorHeight = 1.dp.toPx()  // thin bar between gym groups
            val separatorGap = 5.dp.toPx()     // extra spacing around separators

            // Columns are drawn until fully outside the plot, so they slide under its edges during
            // a drag. Widest case: exercise and climb columns side by side.
            val columnReach = dotRadius * 2 + columnGap
            val visibleWeekX = (leftPadding - columnReach)..(axis.plotRight + columnReach)

            // Base Y: just above the X-axis line
            val baseY = topPadding + plotHeight - dotRadius

            // Measure the label height once so both passes use the same offset.
            // The label style is 9.sp bold — measure a representative character to get the height.
            // Used to shift dots upward so they clear the truncation label drawn below them.
            val medianLabelGap = if (showClimbs || showExercises) {
                val sample = textMeasurer.measure(
                    "8",
                    style = TextStyle(fontSize = 9.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold)
                )
                // Total vertical space the label occupies: its height plus a small breathing gap
                sample.size.height + 1.dp.toPx()
            } else 0f

            // Pass 1: draw truncation labels (★ / count) just above the X-axis, below the first dot.
            // Climb and exercise labels are drawn independently below their respective columns.
            // ★ = nothing hidden; number = how many were hidden beyond the cap.
            // Clipped horizontally only: the plot clip used for the dots below would also cut the
            // bottoms of these labels.
            if (showClimbs || showExercises) clipRect(left = leftPadding, right = axis.plotRight) {
                weeklyActivity.forEach { week ->
                    val centerX = axis.xOf(week.weekStart)
                    if (centerX !in visibleWeekX) return@forEach

                    // Recompute column positions the same way the dot pass does
                    val hasExercises = showExercises && week.exerciseCount > 0
                    val hasClimbColumn = showClimbs && (week.climbColors.isNotEmpty() || week.belowMedianCount > 0)
                    val exerciseColumnX: Float
                    val climbColumnX: Float
                    when {
                        hasExercises && hasClimbColumn -> {
                            exerciseColumnX = centerX - dotRadius - columnGap / 2
                            climbColumnX = centerX + dotRadius + columnGap / 2
                        }
                        hasExercises -> {
                            exerciseColumnX = centerX
                            climbColumnX = 0f
                        }
                        hasClimbColumn -> {
                            exerciseColumnX = 0f
                            climbColumnX = centerX
                        }
                        else -> return@forEach
                    }

                    // Bottom anchor shared by both labels so their baselines align regardless of glyph height.
                    val labelBottomY = baseY + dotRadius

                    // Climb truncation label — shown when climb dots are on and there are climbs (or hidden climbs)
                    if (hasClimbColumn) {
                        val label = if (week.belowMedianCount == 0) "★" else week.belowMedianCount.toString()
                        val color = if (week.belowMedianCount == 0) labelColor else labelColor.copy(alpha = 0.8f)
                        val measured = textMeasurer.measure(
                            label,
                            style = TextStyle(fontSize = 9.sp, color = color, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold)
                        )
                        drawText(measured, topLeft = Offset(x = climbColumnX - measured.size.width / 2f, y = labelBottomY - measured.size.height))
                    }

                    // Exercise truncation label — shown when exercise dots are on and there are sessions
                    if (hasExercises) {
                        val label = if (week.hiddenExerciseCount == 0) "★" else week.hiddenExerciseCount.toString()
                        val color = if (week.hiddenExerciseCount == 0) labelColor else labelColor.copy(alpha = 0.8f)
                        val measured = textMeasurer.measure(
                            label,
                            style = TextStyle(fontSize = 9.sp, color = color, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold)
                        )
                        drawText(measured, topLeft = Offset(x = exerciseColumnX - measured.size.width / 2f, y = labelBottomY - measured.size.height))
                    }
                }
            }

            // Pass 2: draw dots and skulls, clipped to the plot area so nothing bleeds into
            // the title above or the axis labels below, regardless of how short the canvas is.
            clipRect(
                left = leftPadding,
                top = topPadding,
                right = leftPadding + plotWidth,
                bottom = topPadding + plotHeight
            ) {
            weeklyActivity.forEach { week ->
                // X position for this week's Monday on the timeline
                val centerX = axis.xOf(week.weekStart)

                // Skip weeks that fall outside the visible plot area
                if (centerX !in visibleWeekX) return@forEach

                // Determine which columns to draw and their offsets.
                // hasClimbColumn is true when there are dots OR a below-median label to show,
                // so the column position is always computed when climb dots are shown.
                val hasExercises = showExercises && week.exerciseCount > 0
                val hasClimbs = showClimbs && week.climbColors.isNotEmpty()
                val hasInjuries = week.injuries.isNotEmpty()
                // hasClimbColumn is true whenever there are dots or a label to anchor the column.
                val hasClimbColumn = hasClimbs || (showClimbs && week.belowMedianCount > 0)

                // Position columns side by side centered on centerX
                val exerciseColumnX: Float
                val climbColumnX: Float
                when {
                    hasExercises && hasClimbColumn -> {
                        // Two columns: exercise left, climb right
                        exerciseColumnX = centerX - dotRadius - columnGap / 2
                        climbColumnX = centerX + dotRadius + columnGap / 2
                    }
                    hasExercises -> {
                        exerciseColumnX = centerX
                        climbColumnX = 0f // unused
                    }
                    hasClimbColumn -> {
                        exerciseColumnX = 0f // unused
                        climbColumnX = centerX
                    }
                    !hasInjuries -> return@forEach
                    else -> {
                        exerciseColumnX = 0f // unused
                        climbColumnX = 0f   // unused
                    }
                }

                // When the median label is present, shift all dots up by the label's measured height
                // plus breathing room so the first dot clears the label below it.
                // Only shift dots up when there are actually dots to stack above the label.
                // Injury-only weeks (no climbs, no exercises) stay at baseY so the skull isn't displaced.
                val hasDots = hasClimbs || hasExercises
                val startY = if ((showClimbs || showExercises) && hasDots) baseY - medianLabelGap else baseY

                // Draw exercise markers — stacking upward from startY
                // exerciseDotColor is onSurfaceVariant (theme-derived), always legible, no ring needed
                if (hasExercises) {
                    for (i in 0 until week.exerciseCount) {
                        val dotY = startY - i * dotStep
                        if (dotY - dotRadius < topPadding) break // don't overflow above plot
                        drawRoundRect(
                            color = exerciseDotColor,
                            topLeft = Offset(exerciseColumnX - dotRadius, dotY - dotRadius),
                            size = Size(dotRadius * 2f, dotRadius * 2f),
                            cornerRadius = CornerRadius(dotRadius * 0.5f)
                        )
                    }
                }

                // Climb dots also start from startY.
                var climbTopY = startY

                // Draw climb dots — grouped by gym with separator bars between groups.
                // Starts at climbTopY (shifted up by one slot when the median label is present).
                if (hasClimbs) {
                    var currentY = climbTopY
                    var prevGym: String? = null

                    // Use a labelled loop so we can break out entirely once we hit the top boundary,
                    // rather than just skipping one entry with return@forEach and continuing the loop.
                    climbLoop@ for ((gymName, colorName) in week.climbColors) {
                        // Insert a gap + separator bar between different gym groups.
                        if (prevGym != null && gymName != prevGym) {
                            currentY -= separatorGap
                            val sepY = currentY + dotRadius + 3.dp.toPx()
                            if (sepY < topPadding) break@climbLoop // all remaining dots would also overflow
                            val halfWidth = dotRadius * 0.8f
                            drawLine(
                                color = gymSeparatorColor,
                                start = Offset(climbColumnX - halfWidth, sepY),
                                end = Offset(climbColumnX + halfWidth, sepY),
                                strokeWidth = separatorHeight
                            )
                        }
                        prevGym = gymName

                        if (currentY - dotRadius < topPadding) break@climbLoop // all remaining dots would also overflow
                        // Resolve color using (gymName, routeName) — unambiguous across all gyms
                        val dotColor = routeColor(gymName, colorName)
                        val dotTopLeft = Offset(climbColumnX - dotRadius, currentY - dotRadius)
                        val dotSize = Size(dotRadius * 2f, dotRadius * 2f)
                        val dotCornerRadius = CornerRadius(dotRadius * 0.5f)
                        if (isOutlineGym(gymName)) {
                            // Hollow outline — stroke uses the route's own color
                            drawRoundRect(
                                color = dotColor,
                                topLeft = dotTopLeft,
                                size = dotSize,
                                cornerRadius = dotCornerRadius,
                                style = Stroke(width = 1.dp.toPx())
                            )
                        } else {
                            drawRoundRect(
                                color = dotColor,
                                topLeft = dotTopLeft,
                                size = dotSize,
                                cornerRadius = dotCornerRadius
                            )
                            // Hairline outline only for near-black/white colors that would otherwise
                            // vanish against the background on one of the themes
                            if (dotColor.needsContrastRing()) {
                                drawRoundRect(
                                    color = dotOutlineColor,
                                    topLeft = dotTopLeft,
                                    size = dotSize,
                                    cornerRadius = dotCornerRadius,
                                    style = Stroke(width = 0.3.dp.toPx())
                                )
                            }
                        }
                        currentY -= dotStep
                    }
                    // Record where the top-most dot ended up (used to position skulls above)
                    climbTopY = currentY + dotStep
                }

                // Draw skull icons above the climb dots (no separator).
                if (hasInjuries) {
                    val skullSize = 7.dp.toPx()
                    // X position: use climbColumnX if climbs exist, otherwise centerX
                    val skullX = if (hasClimbs) climbColumnX else centerX

                    // Start above the top-most dot's top edge (center - radius), then step up
                    var currentY = (climbTopY - dotRadius) - dotStep

                    // Draw worst severity first (top-most), then milder below it.
                    // Reverse so worst ends up at the top after upward stacking.
                    week.injuries.asReversed().forEach { severity ->
                        val skullTop = currentY - skullSize / 2f
                        if (skullTop < topPadding) return@forEach // don't overflow
                        val skullLeft = skullX - skullSize / 2f
                        val painter = skullPainters[severity] ?: return@forEach
                        translate(left = skullLeft, top = skullTop) {
                            with(painter) {
                                draw(size = Size(skullSize, skullSize))
                            }
                        }
                        currentY -= dotStep
                    }
                }
            }
            } // end clipRect

            fun yOf(value: Float) = topPadding + plotHeight - (value / maxY) * plotHeight

            // Maps the visible part of a series to (x, y) pixel positions, plus a few points
            // beyond each edge — those fall outside the plot and are handled by the clip below.
            fun toPoints(series: List<GraphPoint>) = series
                .between(axis.firstVisibleDate, axis.lastVisibleDate, CURVE_EDGE_POINTS)
                .map { Offset(axis.xOf(it.date), yOf(it.value)) }

            // Score marker: a slight dotted line on the selected date (today by default), drawn
            // beneath the score lines so it never hides them.
            val cursor = axis.cursorFor(selectedDate ?: LocalDate.now())
            drawLine(
                color = labelColor.copy(alpha = 0.7f),
                start = Offset(cursor.x, topPadding),
                end = Offset(cursor.x, topPadding + plotHeight),
                strokeWidth = 1.5.dp.toPx(),
                // Near-zero dashes with round caps render as evenly spaced dots
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(0.1f, 4.dp.toPx())),
                cap = StrokeCap.Round
            )

            // Build the monotone cubic curve from points on both sides of the plot edges — not
            // just the visible ones — so the segment crossing the axis has the correct slope
            // instead of being fabricated. The clipRect below then hides everything left of
            // leftPadding, so the visible line meets the Y axis already in motion rather than
            // starting flat/fabricated exactly at the border.
            val path = buildMonotonePath(toPoints(data), floorY = topPadding + plotHeight)
            // Straight segments, not a smoothed curve — guarantees the flash line can never
            // visually bulge above the main line between two points (see buildLinearPath).
            val secondaryPath = secondaryData?.takeIf { it.isNotEmpty() }?.let { buildLinearPath(toPoints(it)) }

            // Clip to the plot rectangle so only the bounded-date portion of the curve is
            // visible — the line enters from the Y axis already in motion, continuous with
            // its true trajectory, instead of a fabricated or truncated edge point.
            clipRect(
                left = leftPadding,
                top = topPadding,
                right = leftPadding + plotWidth,
                bottom = topPadding + plotHeight
            ) {
                // Flash-only line drawn first (underneath), solid, in a darker distinct color so
                // it's clearly a separate series without competing with the main line on top.
                secondaryPath?.let {
                    drawPath(
                        it,
                        color = secondaryLineColor,
                        style = Stroke(
                            width = 2.dp.toPx(),
                            cap = StrokeCap.Round,
                            join = StrokeJoin.Round
                        )
                    )
                }
                drawPath(
                    path,
                    color = lineColor,
                    style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
                )
            }

            // --- Score readout for the marked date ---
            // Dots where the marker crosses each line, ringed in the background color so they
            // stand out from it. Main line last, matching the lines' own stacking order.
            fun drawCrossing(series: List<GraphPoint>, color: Color) {
                // Between two days only while the marker waits at an edge mid-drag
                val value = lerp(series.valueOn(cursor.date), series.valueOn(cursor.date.plusDays(1)), cursor.dayFraction)
                val center = Offset(cursor.x, yOf(value))
                drawCircle(backgroundColor, radius = 5.dp.toPx(), center = center)
                drawCircle(color, radius = 3.5.dp.toPx(), center = center)
            }
            secondaryData?.let { drawCrossing(it, secondaryLineColor) }
            drawCrossing(data, lineColor)

            // One row above the plot: date, then each score keyed by a stroke in its line's color
            fun score(name: String, series: List<GraphPoint>) = textMeasurer.measure(
                buildAnnotatedString {
                    append("$name ")
                    withStyle(readoutValueStyle) { append(String.format("%.0f", series.valueOn(cursor.date))) }
                },
                readoutStyle
            )
            val dateText = textMeasurer.measure(cursor.date.format(dateFormatter), readoutStyle)
            val scores = listOfNotNull(
                lineColor to score("Max", data),
                secondaryData?.let { secondaryLineColor to score("Flash", it) }
            )
            val keyWidth = 10.dp.toPx()
            val keyGap = 4.dp.toPx()
            val entryGap = 12.dp.toPx()
            val readoutWidth = dateText.size.width +
                scores.sumOf { (_, text) -> (entryGap + keyWidth + keyGap + text.size.width).toDouble() }.toFloat()
            // Centered on the marker, but kept within the plot's width
            var readoutX = (cursor.x - readoutWidth / 2f)
                .coerceIn(leftPadding, (axis.plotRight - readoutWidth).coerceAtLeast(leftPadding))
            drawText(dateText, topLeft = Offset(readoutX, 0f))
            readoutX += dateText.size.width
            scores.forEach { (color, text) ->
                readoutX += entryGap
                drawLine(
                    color = color,
                    start = Offset(readoutX, text.size.height / 2f),
                    end = Offset(readoutX + keyWidth, text.size.height / 2f),
                    strokeWidth = 2.dp.toPx(),
                    cap = StrokeCap.Round
                )
                readoutX += keyWidth + keyGap
                drawText(text, topLeft = Offset(readoutX, 0f))
                readoutX += text.size.width
            }
        }

        // Touch layer for the plot: the marker jumps to the touched date and follows the finger,
        // then stays put. Dates from today onward resolve to null, i.e. back to the default.
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(bottom = DATE_STRIP_HEIGHT)
                .pointerInput(minDate, maxDate) {
                    fun select(x: Float) {
                        selectedDate = timeAxis(size.width.toFloat()).dateAt(x)
                            .takeIf { it.isBefore(LocalDate.now()) }
                    }
                    awaitEachGesture {
                        val down = awaitFirstDown()
                        down.consume()
                        select(down.position.x)
                        drag(down.id) { change ->
                            change.consume()
                            select(change.position.x)
                        }
                    }
                }
        )

        // Touch layer for the dates: dragging moves the window through history, with fling
        Box(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .height(DATE_STRIP_HEIGHT)
                .scrollable(panState, Orientation.Horizontal, enabled = maxPanDays > 0)
        )
        } // end BoxWithConstraints
    }
}
