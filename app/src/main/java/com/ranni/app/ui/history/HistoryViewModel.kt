package com.ranni.app.ui.history

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.ranni.app.data.GymOrderPreferences
import com.ranni.app.data.SharedPrefsGymOrderPreferences
import com.ranni.app.data.model.ClimbLog
import com.ranni.app.data.model.ClimbType
import com.ranni.app.data.model.InjuryLog
import com.ranni.app.data.model.InjurySeverity
import com.ranni.app.data.model.MetricsConfig
import com.ranni.app.data.model.SessionLog
import com.ranni.app.data.model.gyms
import com.ranni.app.data.model.routeGrade
import com.ranni.app.data.repository.ClimbRepository
import com.ranni.app.data.repository.InjuryRepository
import com.ranni.app.data.repository.MetricsRepository
import com.ranni.app.data.repository.SessionRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.TemporalAdjusters

/**
 * Maps a period in months to its exact day count.
 * Used for both the rolling metric window (1, 2, 3 months) and the Stats period filter (1, 2, 3, 6, 12 months).
 * 12 months uses 365 days rather than 360 (12 × 30).
 */
private val MONTHS_TO_DAYS = mapOf(
    1  to 30,
    2  to 60,
    3  to 90,
    6  to 180,
    12 to 365
)

/** Returns the day count for [months], falling back to months * 30 for any unlisted value. */
internal fun monthsToDays(months: Int): Long = (MONTHS_TO_DAYS[months] ?: (months * 30)).toLong()

/** How far before today the Progress graph can be dragged, whatever its window length. */
internal const val MAX_HISTORY_MONTHS = 24

data class GraphPoint(val date: LocalDate, val value: Float)

/** Per-grade stats row for the Stats tab histogram. */
data class GradeStats(
    val routeName: String,  // Route color name (e.g. "Orange") — used for dot/bar color lookup
    val grade: String,      // Display grade string (e.g. "V3 - V4")
    val gymName: String,    // Gym name — needed to unambiguously resolve color/outline style
    val newClimbs: Int,     // NEW climb count — drawn as solid bar fill
    val flashClimbs: Int,   // FLASH climb count — drawn as hatched overlay on bar
    val totalClimbs: Int    // NEW + FLASH + REPEAT — shown in the summary card
)

/** Aggregated stats for the Stats tab, computed for a specific gym + time window. */
data class StatsData(
    val totalClimbs: Int,
    val totalSessions: Int,     // Distinct calendar days with at least one climb at this gym
    val statsGymName: String,   // Gym name — needed to resolve dot color/outline for the max card
    val maxGrade: String,       // Grade string of the highest-scored route climbed in window
    val maxRouteName: String,   // Route color name of the max grade (for the ClimbDot)
    val maxFirstDate: LocalDate,// Earliest date the max grade was climbed within the period
    val gradeRows: List<GradeStats>  // Hardest first, all grades up to the current max
)

/**
 * Deltas vs the immediately preceding period of equal length.
 * null is emitted by [priorStatsData] when: Lifetime is selected, the toggle is off,
 * or there is insufficient historical data (< 2× the selected period).
 */
data class StatsComparison(
    val climbsDelta: Int,           // current total climbs − prior total climbs
    val sessionsDelta: Int,         // current sessions − prior sessions
    // routeName → (current NEW+FLASH) − (prior NEW+FLASH); includes prior-only routes (delta < 0)
    val gradeDeltas: Map<String, Int>
)

/** Weekly activity summary for the Progress tab dot tally. */
data class WeekActivity(
    val weekStart: LocalDate,
    // Each entry is (gymName, routeName) — both needed to look up color and outline status unambiguously.
    // When showAboveMedianOnly is on, only above-median climbs are included here.
    val climbColors: List<Pair<String, String>>,
    val exerciseCount: Int,             // Number of exercise sessions (capped at MAX_EXERCISE_DOTS)
    val injuries: List<InjurySeverity>, // Injuries this week, sorted worst-first, capped at 3
    // Count of climbs hidden from dots: below-median climbs + climbs truncated by MAX_CLIMB_DOTS cap.
    // 0 means nothing was hidden (renders as a star in the graph).
    val belowMedianCount: Int = 0,
    // Count of exercise sessions truncated by MAX_EXERCISE_DOTS cap.
    // 0 means all sessions fit (renders as a star); only counted when showExerciseDots is on.
    val hiddenExerciseCount: Int = 0
)

class HistoryViewModel(
    private val sessionRepo: SessionRepository,
    private val climbRepo: ClimbRepository,
    private val metricsRepo: MetricsRepository,
    private val injuryRepo: InjuryRepository,
    private val gymOrderPrefs: GymOrderPreferences
) : ViewModel() {

    val logs: StateFlow<List<SessionLog>> = sessionRepo.getAllLogs()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val climbLogs: StateFlow<List<ClimbLog>> = climbRepo.getAllLogs()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val metricsConfig: StateFlow<MetricsConfig> = metricsRepo.getConfig()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), MetricsConfig())

    val injuryLogs: StateFlow<List<InjuryLog>> = injuryRepo.getAllLogs()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    // Main and flash-only Progress lines are computed together so they share sample dates
    // wherever possible (see computeGraphPointSeries) — otherwise each line's smoothed curve
    // is interpolated through a different set of x-positions and can visually cross the other
    // line even though the flash average can never mathematically exceed the main average
    // (flash climbs are always a strict subset of all climbs) on any single date.
    private val graphSeries: StateFlow<Pair<List<GraphPoint>, List<GraphPoint>>> =
        combine(climbLogs, metricsConfig) { climbs, config ->
            // Covers the whole draggable range, not just the visible window, so dragging the
            // graph only moves the viewport and never has to recompute the lines.
            computeGraphPointSeries(climbs, config.months, config.topK, MAX_HISTORY_MONTHS)
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList<GraphPoint>() to emptyList())

    val graphData: StateFlow<List<GraphPoint>> = graphSeries
        .map { it.first }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    // Same rolling-average calculation as graphData, but restricted to FLASH climbs only —
    // a separate trend line to gauge flash strength in isolation from NEW/REPEAT sends.
    val flashGraphData: StateFlow<List<GraphPoint>> = graphSeries
        .map { it.second }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    // Returns up to 50 climbs within the metric window, sorted by score desc.
    // The UI greys out those beyond topK.
    val topClimbs: StateFlow<List<ClimbLog>> = combine(climbLogs, metricsConfig) { climbs, config ->
        val windowDays = monthsToDays(config.months)
        val cutoff = System.currentTimeMillis() - windowDays * 24 * 60 * 60 * 1000
        climbs
            .filter { it.loggedAt > cutoff }
            .sortedWith(compareByDescending<ClimbLog> { it.score }.thenByDescending { it.loggedAt })
            .take(MAX_DISPLAY_CLIMBS)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /**
     * Earliest Monday the Progress graph can be dragged back to: one week before the oldest log
     * (so the line's ramp up from zero is visible), but never beyond [MAX_HISTORY_MONTHS].
     * Null when nothing has been logged, i.e. there is nothing to drag to.
     */
    val graphHistoryStart: StateFlow<LocalDate?> =
        combine(climbLogs, logs, injuryLogs) { climbs, sessions, injuries ->
            val oldest = listOfNotNull(
                climbs.minOfOrNull { it.loggedAt },
                sessions.minOfOrNull { it.completedAt },
                injuries.minOfOrNull { it.loggedAt }
            ).minOrNull() ?: return@combine null
            Instant.ofEpochMilli(oldest).atZone(ZoneId.systemDefault()).toLocalDate()
                .minusWeeks(1)
                .coerceAtLeast(LocalDate.now().minusMonths(MAX_HISTORY_MONTHS.toLong()))
                .with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    // How many days before today the graph window currently ends. Only the "above median" dot
    // filter depends on it, so it is updated when a drag settles rather than on every frame.
    private val graphWindowOffsetDays = MutableStateFlow(0)

    /** Called when the Progress graph comes to rest [offsetDays] before the present. */
    fun onGraphWindowSettled(offsetDays: Int) {
        graphWindowOffsetDays.value = offsetDays
    }

    /**
     * Weekly activity dots: combines climbs + sessions + injuries, grouped by Mon-Sun weeks.
     * Covers the whole draggable range; the graph draws only the weeks inside its window.
     */
    val weeklyActivity: StateFlow<List<WeekActivity>> =
        combine(climbLogs, logs, injuryLogs, metricsConfig, graphWindowOffsetDays) { climbs, sessions, injuries, config, offsetDays ->
            // Pass filterRepeats and showAboveMedianOnly so dot rendering respects both preferences.
            computeWeeklyActivity(
                climbs, sessions, injuries,
                config.topK, config.timelineMonths, offsetDays,
                config.filterRepeats, config.showAboveMedianOnly,
                config.showExerciseDots
            )
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    // --- Stats tab state ---

    /** Currently selected gym in the Stats tab; persists across sessions. */
    val statsGym: MutableStateFlow<String?> = MutableStateFlow(
        gymOrderPrefs.getLastStatsGym()
    )

    /**
     * Selected time period in months; null = Lifetime.
     * Defaults to 2 months on first launch (when the key has never been written).
     * Once the user has explicitly chosen Lifetime, the -1 sentinel in prefs distinguishes
     * that from "never set", so the default of 2 is not re-applied.
     */
    val statsPeriodMonths: MutableStateFlow<Int?> = MutableStateFlow(
        if ((gymOrderPrefs as? SharedPrefsGymOrderPreferences)?.hasStatsPeriod() == true)
            gymOrderPrefs.getLastStatsPeriod()   // null here means Lifetime
        else
            2  // first-launch default
    )

    /**
     * Set of gym names that have at least one climb log within the selected period.
     * The gym dropdown is filtered to this set so only gyms with relevant data are shown.
     */
    val statsGymsWithData: StateFlow<Set<String>> = combine(climbLogs, statsPeriodMonths) { climbs, months ->
        // Compute the cutoff timestamp for the current period (0 = Lifetime, no cutoff)
        val cutoff = if (months != null) {
            System.currentTimeMillis() - monthsToDays(months) * 24 * 60 * 60 * 1000
        } else {
            0L
        }
        climbs.filter { it.loggedAt > cutoff }.map { it.gymName }.toSet()
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptySet())

    /** Computed stats for the Stats tab; null when no gym is selected or no data. */
    // metricsConfig is included so stats recompute reactively when filterRepeats is toggled.
    val statsData: StateFlow<StatsData?> = combine(climbLogs, statsGym, statsPeriodMonths, metricsConfig) { climbs, gym, months, config ->
        if (gym == null) null else computeStats(climbs, gym, months, config.filterRepeats)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    /**
     * Comparison deltas vs the prior period; null when:
     *   - showPeriodComparison toggle is off
     *   - Lifetime period is selected (months == null)
     *   - No gym selected
     *   - Insufficient historical data (earliest climb > 2× period ago)
     */
    val priorStatsData: StateFlow<StatsComparison?> = combine(
        climbLogs, statsGym, statsPeriodMonths, metricsConfig
    ) { climbs, gym, months, config ->
        // Comparison requires a finite period and the toggle to be on
        if (gym == null || months == null || !config.showPeriodComparison) return@combine null
        computePriorComparison(climbs, gym, months, config.filterRepeats)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    /** Updates the selected Stats gym and persists the choice. */
    fun setStatsGym(gymName: String?) {
        statsGym.value = gymName
        gymOrderPrefs.setLastStatsGym(gymName)
    }

    /** Updates the Stats tab period filter and persists the choice. */
    fun setStatsPeriodMonths(months: Int?) {
        statsPeriodMonths.value = months
        gymOrderPrefs.setLastStatsPeriod(months)
    }

    // Log a climb with a custom timestamp (used by the amend flow for past-day entries)
    fun logAmendedClimb(color: String, gymName: String, score: Int, climbType: ClimbType, loggedAt: Long) {
        viewModelScope.launch { climbRepo.logClimb(color, gymName, score, climbType, loggedAt) }
    }

    // Log an injury with a custom timestamp (used by the amend flow for past-day entries)
    fun logAmendedInjury(severity: InjurySeverity, loggedAt: Long) {
        viewModelScope.launch { injuryRepo.logInjury(severity, loggedAt) }
    }

    fun deleteLog(log: SessionLog) {
        viewModelScope.launch { sessionRepo.deleteLog(log) }
    }

    fun deleteClimb(log: ClimbLog) {
        viewModelScope.launch { climbRepo.deleteLog(log) }
    }

    fun deleteInjury(log: InjuryLog) {
        viewModelScope.launch { injuryRepo.deleteLog(log) }
    }
}

/**
 * Computes grade-breakdown stats for the Stats tab.
 *
 * Logic:
 * 1. Filter climbLogs to the selected gym and time window.
 * 2. Find the highest-score route climbed in the window to determine the "current max".
 * 3. Build grade rows from all climbed routes, ordered hardest-first by the gym's route list.
 * 5. For each row: count NEW, FLASH, and total (NEW+FLASH+REPEAT) separately.
 * 6. Find the earliest log date for the max route within the window.
 */
private fun computeStats(
    climbs: List<ClimbLog>,
    gymName: String,
    periodMonths: Int?,          // null = Lifetime
    filterRepeats: Boolean = false  // Excludes REPEAT climbs from all aggregations when true
): StatsData? {
    val gym = gyms.find { it.name == gymName } ?: return null
    val zone = ZoneId.systemDefault()

    // Apply time window filter
    val cutoff = if (periodMonths != null) {
        System.currentTimeMillis() - monthsToDays(periodMonths) * 24 * 60 * 60 * 1000
    } else {
        0L  // Lifetime: no cutoff
    }
    // Optionally strip REPEAT climbs; all downstream aggregations (total, max, histogram) use this list.
    val windowClimbs = climbs.filter { it.gymName == gymName && it.loggedAt > cutoff }
        .let { if (filterRepeats) it.filter { c -> c.climbType != ClimbType.REPEAT.name } else it }

    if (windowClimbs.isEmpty()) return null

    // Find the route with the highest base score that was climbed in the window.
    // Use the gym's route list score (ignores the climb-type multiplier stored in the log).
    val climbedRouteNames = windowClimbs.map { it.color }.toSet()
    val maxRoute = gym.routes
        .filter { it.name in climbedRouteNames }
        .maxByOrNull { it.score }
        ?: return null

    // Count distinct calendar days that had at least one climb in the window
    val totalSessions = windowClimbs
        .map { Instant.ofEpochMilli(it.loggedAt).atZone(zone).toLocalDate() }
        .toSet()
        .size

    // Find the earliest date the max grade was logged within the period
    val maxFirstDate = windowClimbs
        .filter { it.color == maxRoute.name }
        .minOf { it.loggedAt }
        .let { Instant.ofEpochMilli(it).atZone(zone).toLocalDate() }

    // Build a lookup: routeName → list of climbs in window for that route
    val climbsByRoute = windowClimbs.groupBy { it.color }

    // Only include routes that were actually climbed, ordered by the gym's route list
    // (easiest → hardest), then reversed so hardest is first.
    val gradeRows = gym.routes
        .filter { it.name in climbsByRoute }
        .reversed()
        .map { route ->
            val routeClimbs = climbsByRoute[route.name].orEmpty()
            val newClimbs = routeClimbs.count { it.climbType == ClimbType.NEW.name }
            val flashClimbs = routeClimbs.count { it.climbType == ClimbType.FLASH.name }

            GradeStats(
                routeName = route.name,
                grade = routeGrade(gymName, route.name),
                gymName = gymName,
                newClimbs = newClimbs,
                flashClimbs = flashClimbs,
                totalClimbs = routeClimbs.size   // includes REPEAT
            )
        }

    return StatsData(
        totalClimbs = windowClimbs.size,
        totalSessions = totalSessions,
        statsGymName = gymName,
        maxGrade = routeGrade(gymName, maxRoute.name),
        maxRouteName = maxRoute.name,
        maxFirstDate = maxFirstDate,
        gradeRows = gradeRows
    )
}

/**
 * Computes deltas between the current period and the immediately preceding period of equal length.
 *
 * Windows:
 *   current: (now - periodMs, now]
 *   prior:   (now - 2×periodMs, now - periodMs]
 *
 * Returns null when the earliest climb for this gym is more recent than [now - 2×periodMs],
 * meaning there is not enough historical data to populate the prior window.
 *
 * Grade deltas use NEW+FLASH counts only (repeats excluded from both numerator and denominator
 * regardless of [filterRepeats], because histogram bars only count first-attempt climbs).
 * The total-climbs delta does respect [filterRepeats], matching the behaviour of [computeStats].
 */
private fun computePriorComparison(
    climbs: List<ClimbLog>,
    gymName: String,
    periodMonths: Int,
    filterRepeats: Boolean
): StatsComparison? {
    val now = System.currentTimeMillis()
    val periodMs = monthsToDays(periodMonths) * 24 * 60 * 60 * 1000

    // Boundary timestamps
    val currentCutoff = now - periodMs          // start of current window
    val priorStart    = now - 2 * periodMs      // start of prior window

    // Filter to this gym, then optionally strip REPEAT climbs for total-climbs delta
    val gymClimbs = climbs
        .filter { it.gymName == gymName }
        .let { if (filterRepeats) it.filter { c -> c.climbType != ClimbType.REPEAT.name } else it }

    // Guard: earliest log must reach back to the start of the prior window
    val earliestLog = gymClimbs.minOfOrNull { it.loggedAt } ?: return null
    if (earliestLog > priorStart) return null

    val currentClimbs = gymClimbs.filter { it.loggedAt > currentCutoff }
    // Prior window is a closed-open interval [priorStart, currentCutoff]
    val priorClimbs   = gymClimbs.filter { it.loggedAt > priorStart && it.loggedAt <= currentCutoff }

    // Both windows must contribute data for a meaningful comparison
    if (currentClimbs.isEmpty() && priorClimbs.isEmpty()) return null

    val zone = ZoneId.systemDefault()

    // Session delta: distinct calendar days per window
    val currentSessions = currentClimbs
        .map { Instant.ofEpochMilli(it.loggedAt).atZone(zone).toLocalDate() }
        .toSet().size
    val priorSessions = priorClimbs
        .map { Instant.ofEpochMilli(it.loggedAt).atZone(zone).toLocalDate() }
        .toSet().size

    // Grade deltas use only first-attempt types (NEW + FLASH), matching histogram bar counts.
    // REPEAT climbs are never counted in first-attempt tallies regardless of filterRepeats.
    fun firstAttemptsByRoute(list: List<ClimbLog>): Map<String, Int> =
        list.filter { it.climbType == ClimbType.NEW.name || it.climbType == ClimbType.FLASH.name }
            .groupBy { it.color }
            .mapValues { (_, v) -> v.size }

    val currentByRoute = firstAttemptsByRoute(currentClimbs)
    val priorByRoute   = firstAttemptsByRoute(priorClimbs)

    // Union of routes seen in either window
    val allRoutes = currentByRoute.keys + priorByRoute.keys
    val gradeDeltas = allRoutes.associateWith { route ->
        (currentByRoute[route] ?: 0) - (priorByRoute[route] ?: 0)
    }

    return StatsComparison(
        climbsDelta   = currentClimbs.size - priorClimbs.size,
        sessionsDelta = currentSessions - priorSessions,
        gradeDeltas   = gradeDeltas
    )
}

/**
 * Computes the main Progress line (rolling top-K average over all climbs) and the flash-only
 * line (same formula, restricted to FLASH climbs) together, in a single day-by-day pass.
 *
 * Both lines only emit a new point when their value changes (avoids staircase artefacts in the
 * smoothed curve), but critically each line also emits a point whenever the *other* line's value
 * changes. Without this, the two lines are interpolated as smooth curves through independent,
 * differently-timed sets of x-positions — and even though the flash average can never
 * mathematically exceed the main average on any single date (flash climbs are always a subset
 * of all climbs), the two independently-interpolated curves can still visually cross between
 * their real sample points. Sharing kink dates keeps both curves anchored at the same
 * x-coordinates wherever either one changes, eliminating that illusion.
 */
private fun computeGraphPointSeries(
    climbs: List<ClimbLog>,
    n: Int,
    k: Int,
    historyMonths: Int
): Pair<List<GraphPoint>, List<GraphPoint>> {
    if (climbs.isEmpty() || n <= 0 || k <= 0) return emptyList<GraphPoint>() to emptyList()

    val zone = ZoneId.systemDefault()
    val today = LocalDate.now()
    val startDate = today.minusMonths(historyMonths.toLong())
    // Begin computing one full rolling-window-width before the earliest visible date so the
    // curve has real lead-in trend data approaching the Y axis, instead of the first plotted
    // point already being a flat, fully-averaged value with no history behind it. The renderer
    // (MetricsGraph) clips anything before startDate, so these lead-in points are invisible —
    // they only exist to give the curve its correct real slope where it crosses the axis.
    val queryStart = startDate.minusMonths(n.toLong())

    // Pre-convert climbs to (date, score) pairs sorted by date for binary search — one list for
    // all climbs, one for flash-only climbs, each independently searched per day.
    val allEntries = climbs.map { climb ->
        val date = Instant.ofEpochMilli(climb.loggedAt).atZone(zone).toLocalDate()
        date to climb.score
    }.sortedBy { it.first }
    val flashEntries = climbs.filter { it.climbType == ClimbType.FLASH.name }.map { climb ->
        val date = Instant.ofEpochMilli(climb.loggedAt).atZone(zone).toLocalDate()
        date to climb.score
    }.sortedBy { it.first }

    val allDates = allEntries.map { it.first }
    val flashDates = flashEntries.map { it.first }

    // Binary-searches [dates] for the inclusive index range covering (windowStart, day], i.e.
    // the same window boundary logic the original single-series function used.
    fun windowRange(dates: List<LocalDate>, windowStart: LocalDate, day: LocalDate): IntRange {
        val lo = dates.binarySearch { it.compareTo(windowStart) }.let { idx ->
            val insertionPoint = if (idx < 0) -(idx + 1) else idx + 1
            var i = insertionPoint
            while (i < dates.size && dates[i] == windowStart) i++
            i
        }
        val hi = dates.binarySearch { it.compareTo(day) }.let { idx ->
            if (idx < 0) -(idx + 1) - 1
            else {
                var i = idx
                while (i + 1 < dates.size && dates[i + 1] == day) i++
                i
            }
        }
        return lo..hi
    }

    fun metricFor(entries: List<Pair<LocalDate, Int>>, range: IntRange): Float =
        if (range.first <= range.last) {
            entries.subList(range.first, range.last + 1)
                .map { it.second }
                .sortedDescending()
                .take(k)
                .sum()
                .toFloat() / k
        } else 0f

    val points = mutableListOf<GraphPoint>()
    val flashPoints = mutableListOf<GraphPoint>()
    val firstClimbDate = allEntries.first().first

    // When the first climb is after the query start, anchor both lines at 0 on the Monday
    // of the week prior to the first climb's week. This gives a clean ramp-up from zero
    // instead of the line appearing to start mid-air at an elevated value.
    if (firstClimbDate.isAfter(queryStart)) {
        val firstWeekMonday = firstClimbDate.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
        val anchorDate = firstWeekMonday.minusWeeks(1)
        if (!anchorDate.isBefore(queryStart)) {
            points.add(GraphPoint(anchorDate, 0f))
            flashPoints.add(GraphPoint(anchorDate, 0f))
        }
    }

    // Start iterating from the later of (query start, first climb date)
    var day = if (firstClimbDate.isAfter(queryStart)) firstClimbDate else queryStart

    while (!day.isAfter(today)) {
        val windowStart = day.minusMonths(n.toLong())

        val metric = metricFor(allEntries, windowRange(allDates, windowStart, day))
        // Clamped to the main metric: flash climbs are always a subset of all climbs, so the
        // flash average can never truly exceed the main average on the same date. The clamp
        // guards against floating-point edge cases; the renderer additionally draws this line
        // with straight segments (not a smoothed curve) so it can never visually bulge above
        // the main line's curve between two real points either.
        val flashMetric = metricFor(flashEntries, windowRange(flashDates, windowStart, day))
            .coerceAtMost(metric)

        // Record a point in EITHER series whenever EITHER metric changes, so both curves share
        // the same kink dates (x-coordinates) — this is what prevents the two independently
        // smoothed curves from visually crossing between their real sample points.
        val isFirst = points.isEmpty()
        val mainChanged = points.isNotEmpty() && metric != points.last().value
        val flashChanged = flashPoints.isNotEmpty() && flashMetric != flashPoints.last().value
        if (isFirst || mainChanged || flashChanged) {
            // Before recording the new value, anchor the flat run that just ended by also
            // emitting a point at the previous day still holding the OLD value. Without this,
            // a long flat run (e.g. 55 days at 0) collapses to a single point at its start, and
            // the interpolated curve treats the entire span as one smooth transition — visually
            // rising well before the real change actually happened. Skipped on the very first
            // point (nothing to anchor) and when the previous day is already recorded (the
            // anchor-at-0 block above may have just added `day - 1 week`, not `day - 1`).
            if (!isFirst && points.last().date != day.minusDays(1)) {
                points.add(GraphPoint(day.minusDays(1), points.last().value))
                flashPoints.add(GraphPoint(day.minusDays(1), flashPoints.last().value))
            }
            points.add(GraphPoint(day, metric))
            flashPoints.add(GraphPoint(day, flashMetric))
        }
        day = day.plusDays(1)
    }

    // Always ensure the final day (today) is represented so both lines reach the right edge
    if (points.isNotEmpty() && points.last().date != today) {
        points.add(GraphPoint(today, points.last().value))
        flashPoints.add(GraphPoint(today, flashPoints.last().value))
    }

    return points to flashPoints
}

/** Max climbs shown in the Progress tab list (beyond topK they are greyed out). */
private const val MAX_DISPLAY_CLIMBS = 200

/** Hard cap on exercise dots per week in the Progress tab tally. */
private const val MAX_EXERCISE_DOTS = 25

/** Hard cap on climb dots per week in the Progress tab tally. */
private const val MAX_CLIMB_DOTS = 24

/** Max skull icons shown per week in the Progress tab (sorted worst-first). */
private const val MAX_INJURY_SKULLS = 3

/**
 * Groups climbs, sessions, and injuries into Mon-Sun weeks over the last [MAX_HISTORY_MONTHS].
 *
 * When [showAboveMedianOnly] is true:
 *   - The median score is computed across all dot-eligible climbs in the visible graph window:
 *     [timelineMonths] long, ending [windowOffsetDays] before today.
 *   - Each week's climbColors contains only climbs strictly above that median (capped at MAX_CLIMB_DOTS).
 *   - belowMedianCount records how many climbs were at or below the median for that week.
 *     A value of 0 means every climb in the week beat the median (rendered as a star in the graph).
 *
 * When [showAboveMedianOnly] is false, all climbs are shown and belowMedianCount is always 0.
 */
private fun computeWeeklyActivity(
    climbs: List<ClimbLog>,
    sessions: List<SessionLog>,
    injuries: List<InjuryLog>,
    topK: Int,
    timelineMonths: Int,
    windowOffsetDays: Int,
    filterRepeats: Boolean = false,         // Excludes REPEAT climbs from dot rendering when true
    showAboveMedianOnly: Boolean = false,    // Filters dots to above-median climbs when true
    showExerciseDots: Boolean = true        // When true, truncated exercise sessions are counted in hiddenCount
): List<WeekActivity> {
    val zone = ZoneId.systemDefault()
    val today = LocalDate.now()
    // Visible graph window — used for the median only
    val windowEnd = today.minusDays(windowOffsetDays.toLong())
    val windowStart = windowEnd.minusMonths(timelineMonths.toLong())

    // Weeks are built for everything the graph can be dragged to, starting on a Monday
    val firstMonday = today.minusMonths(MAX_HISTORY_MONTHS.toLong())
        .with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))

    // Filter REPEAT climbs for dot rendering only; sessions and injuries are unaffected.
    val dotClimbs = if (filterRepeats) climbs.filter { it.climbType != ClimbType.REPEAT.name } else climbs

    // Compute the median score across all dot-eligible climbs within the visible window.
    // Used only when showAboveMedianOnly is on; a Float avoids integer truncation at the midpoint.
    val medianScore: Float = if (showAboveMedianOnly) {
        val windowScores = dotClimbs
            .filter {
                val date = Instant.ofEpochMilli(it.loggedAt).atZone(zone).toLocalDate()
                !date.isBefore(windowStart) && !date.isAfter(windowEnd)
            }
            .map { it.score }
            .sorted()
        if (windowScores.isEmpty()) {
            Float.MAX_VALUE  // No data — nothing will pass the threshold
        } else {
            val mid = windowScores.size / 2
            // Even count: average the two middle values; odd count: take the middle value
            if (windowScores.size % 2 == 0) {
                (windowScores[mid - 1] + windowScores[mid]) / 2f
            } else {
                windowScores[mid].toFloat()
            }
        }
    } else {
        0f  // Unused when feature is off
    }

    // Group climbs by their week's Monday (within the draggable range)
    val climbsByWeek = dotClimbs.mapNotNull { climb ->
        val date = Instant.ofEpochMilli(climb.loggedAt).atZone(zone).toLocalDate()
        if (date.isBefore(firstMonday) || date.isAfter(today)) return@mapNotNull null
        val weekMon = date.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
        weekMon to climb
    }.groupBy({ it.first }, { it.second })

    // Group sessions by their week's Monday
    val sessionsByWeek = sessions.mapNotNull { session ->
        val date = Instant.ofEpochMilli(session.completedAt).atZone(zone).toLocalDate()
        if (date.isBefore(firstMonday) || date.isAfter(today)) return@mapNotNull null
        val weekMon = date.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
        weekMon to session
    }.groupBy({ it.first }, { it.second })

    // Group injuries by their week's Monday
    val injuriesByWeek = injuries.mapNotNull { injury ->
        val date = Instant.ofEpochMilli(injury.loggedAt).atZone(zone).toLocalDate()
        if (date.isBefore(firstMonday) || date.isAfter(today)) return@mapNotNull null
        val weekMon = date.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
        weekMon to injury
    }.groupBy({ it.first }, { it.second })

    val gymOrder = gyms.mapIndexed { i, g -> g.name to i }.toMap()
    // Severity ordinal: SEVERE=2 > MODERATE=1 > MILD=0
    val severityOrder = InjurySeverity.entries.reversed()
        .mapIndexed { i, s -> s to i }.toMap()

    val weeks = mutableListOf<WeekActivity>()
    var weekStart = firstMonday
    while (!weekStart.isAfter(today)) {
        val weekClimbs = climbsByWeek[weekStart] ?: emptyList()

        // Split week's climbs into above-median and at-or-below-median pools.
        // When the feature is off, all climbs are eligible for dot rendering (below pool is empty).
        val (aboveMedian, belowMedian) = if (showAboveMedianOnly) {
            weekClimbs.partition { it.score > medianScore }
        } else {
            weekClimbs to emptyList<ClimbLog>()
        }

        // Sort the dot-eligible pool and cap at MAX_CLIMB_DOTS.
        // Any eligible climbs that don't fit within the cap are also counted as "hidden".
        val sortedEligible = aboveMedian.sortedByDescending { it.score }
        val cappedClimbs = sortedEligible.take(MAX_CLIMB_DOTS)
        val truncatedCount = sortedEligible.size - cappedClimbs.size

        // Re-group capped climbs by gym in gym-list order, then sorted ascending within each gym
        // so the highest-scoring dot is drawn last (on top of each gym's stack).
        val colors = cappedClimbs
            .groupBy { it.gymName }
            .toSortedMap(compareBy { gymOrder[it] ?: Int.MAX_VALUE })
            .flatMap { (_, gymClimbs) -> gymClimbs.sortedBy { it.score }.map { it.gymName to it.color } }

        // Exercise count capped at MAX_EXERCISE_DOTS; track overflow separately for its own label.
        val rawExerciseCount = sessionsByWeek[weekStart]?.size ?: 0
        val exerciseCount = rawExerciseCount.coerceAtMost(MAX_EXERCISE_DOTS)
        val hiddenExerciseCount = if (showExerciseDots) rawExerciseCount - exerciseCount else 0

        // Hidden climb count = below-median climbs (if feature on) + climbs truncated by cap.
        val hiddenClimbCount = belowMedian.size + truncatedCount

        // Injuries sorted worst-first (SEVERE → MODERATE → MILD), capped at MAX_INJURY_SKULLS
        val weekInjuries = (injuriesByWeek[weekStart] ?: emptyList())
            .map { it.severityEnum }
            .sortedWith(compareBy { severityOrder[it] ?: Int.MAX_VALUE })
            .take(MAX_INJURY_SKULLS)

        weeks.add(WeekActivity(weekStart, colors, exerciseCount, weekInjuries, hiddenClimbCount, hiddenExerciseCount))
        weekStart = weekStart.plusWeeks(1)
    }

    return weeks
}
