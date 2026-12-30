package com.legbehindneck.fasttrack48.screens.fasting

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.legbehindneck.fasttrack48.AlertService
import com.legbehindneck.fasttrack48.FastingNotificationManager
import com.legbehindneck.fasttrack48.R
import com.legbehindneck.fasttrack48.data.FastingJourney
import com.legbehindneck.fasttrack48.data.Phase
import com.legbehindneck.fasttrack48.data.Stages
import com.legbehindneck.fasttrack48.data.descriptionFor
import com.legbehindneck.fasttrack48.data.activefast.ActiveFastRepository
import com.legbehindneck.fasttrack48.data.activefast.ActiveFastWindow
import com.legbehindneck.fasttrack48.data.activefast.FastCheckIn
import com.legbehindneck.fasttrack48.data.log.FastingLogEntry
import com.legbehindneck.fasttrack48.data.log.FastingLogRepository
import com.legbehindneck.fasttrack48.data.settings.SettingsDatasource
import com.legbehindneck.fasttrack48.utils.formatDuration
import com.legbehindneck.fasttrack48.widget.WidgetUpdater
import io.github.aakira.napier.Napier
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.DurationUnit
import kotlin.time.Instant

class FastingViewModel(
	private val appContext: Context,
	private val repository: ActiveFastRepository,
	private val logRepository: FastingLogRepository,
	private val settingsDatasource: SettingsDatasource,
	private val clock: Clock,
) : ViewModel(), IFastingViewModel {

	private val _uiState = MutableStateFlow(
		IFastingViewModel.FastingUiState(
			isFasting = repository.isFasting(),
			showGradientBackground = settingsDatasource.getShowFancyBackground(),
		)
	)
	override val uiState: StateFlow<IFastingViewModel.FastingUiState> = _uiState.asStateFlow()

	private data class StageStrings(val title: String, val description: String)

	// Declared ahead of init: viewModelScope runs on Dispatchers.Main.immediate, so a
	// collector started there can deliver its first value before construction finishes,
	// and render() reads this.
	private val EMPTY_STAGE = StageStrings("", "")

	// Also ahead of init, for the same reason: its collectors read and write these.
	/** The longest fast in the logbook, null while it is empty; known once [logLoaded]. */
	private var longestLogged: Duration? = null
	private var logLoaded = false

	/** When the running fast earns a "Still fasting?" ([FastCheckIn.askAfter]). */
	private var checkInAfter: Duration = FastCheckIn.MIN_AFTER

	/**
	 * Every input this screen has, subscribed once for the life of the view model.
	 *
	 * The state used to be a snapshot recomputed only when *this* view model performed a
	 * mutation, which made it wrong whenever anyone else touched the data: a fast deleted
	 * on the log screen was still reported under the dial, and only a process restart put
	 * the two back in agreement. Wiring is in `init` rather than in [onCreate] for the same
	 * class of reason — [onCreate] is driven from a `LaunchedEffect` that re-runs whenever
	 * the screen re-enters composition, which would stack a second copy of every collector
	 * on top of the first.
	 */
	init {
		viewModelScope.launch {
			settingsDatasource.showFancyBackgroundFlow().collect { enabled ->
				_uiState.update { state -> state.copy(showGradientBackground = enabled) }
			}
		}

		viewModelScope.launch {
			settingsDatasource.phaseVisibilityFlow().collect { v ->
				_uiState.update { state ->
					state.copy(
						showFatBurn = v.fatBurn,
						showKetosis = v.ketosis,
						showAutophagy = v.autophagy,
						phaseAutoMode = v.autoMode,
					)
				}
			}
		}

		// The active fast, from the store rather than from whatever this view model last
		// wrote. Backdating a start, the importer restoring an unfinished fast and a widget
		// action all arrive here by the same path, and so does the check-in that follows them.
		viewModelScope.launch {
			repository.observe().collect { window ->
				render(window)
				syncCheckIn()
			}
		}

		// The logbook, from Room's own invalidation. A delete, an edit, a manual add or a
		// cleared logbook reaches the band under the dial without this screen being asked.
		viewModelScope.launch {
			logRepository.loadAll()
				.map(::summarizeLog)
				.flowOn(Dispatchers.Default)
				.collect { summary -> renderLatestLogged(summary) }
		}
	}

	override fun onCreate() {
		// Idempotent by construction: the collectors are in init, and the calls below are
		// pure re-derivations of state that is already current. Alerts are armed here too, so
		// a fast that began outside this screen (a restored export) gets them.
		updateUi()
		setupAlerts()
		setupFastingNotification()
	}

	/**
	 * "Still fasting?" armed for the running fast, from the logbook, or dropped when no fast
	 * runs. Asked once per fast, whatever the stage-alert setting. Until the logbook has loaded
	 * the threshold is unknown, and a job armed earlier is left as it is; the load calls this
	 * again.
	 */
	private fun syncCheckIn() {
		val start = repository.getFastStart()?.takeIf { repository.isFasting() }
		when {
			start == null -> AlertService.cancelCheckIn(appContext)
			!logLoaded || FastCheckIn.wasAsked(appContext, start) -> Unit
			else -> AlertService.scheduleCheckIn(appContext, start + checkInAfter - clock.now())
		}
	}

	/** Applies a [LogSummary] (computed off the main thread) to the screen and the check-in. */
	private fun renderLatestLogged(summary: LogSummary) {
		_uiState.update { state ->
			state.copy(previousLoggedFastEnd = summary.latestEnd, lastLoggedFast = summary.latest)
		}
		longestLogged = summary.longest
		logLoaded = true
		checkInAfter = FastCheckIn.askAfter(summary.recent)
		syncCheckIn()
	}

	/**
	 * Re-derive the dial from the clock. The window itself is pushed by [init]'s collector;
	 * this exists for the minute tick, where nothing in the data changed and only the
	 * elapsed time did.
	 */
	override fun updateUi() {
		render(ActiveFastWindow(repository.getFastStart(), repository.getFastEnd()))
	}

	private fun render(window: ActiveFastWindow) {
		// One read and one state emission: separate emissions here would each trigger
		// their own recomposition of the dial + rows.
		val isFasting = window.isRunning
		val fastStart = window.start
		val fastEnd = window.end

		_uiState.update { state ->
			if (fastStart != null) {
				val elapsedTime = fastEnd?.minus(fastStart) ?: clock.now().minus(fastStart)

				// Stage copy is shown only while a fast is actually running.
				val stage = if (isFasting) computeStage(elapsedTime) else EMPTY_STAGE

				val fatBurn = getPhaseTimeAndStageState(Stages.PHASE_FAT_BURN, elapsedTime)
				val ketosis = getPhaseTimeAndStageState(Stages.PHASE_KETOSIS, elapsedTime)
				val autophagy = getPhaseTimeAndStageState(Stages.PHASE_AUTOPHAGY, elapsedTime)

				state.copy(
					isFasting = isFasting,
					elapsedTime = elapsedTime,
					elapsedHours = elapsedTime.inWholeHours.toDouble(),
					fastStartTime = fastStart,
					timerText = formatDuration(appContext, elapsedTime),
					milliseconds = "",
					stageTitle = stage.title,
					stageDescription = stage.description,
					fatBurnTime = fatBurn.first,
					fatBurnStageState = fatBurn.second,
					ketosisTime = ketosis.first,
					ketosisStageState = ketosis.second,
					autophagyTime = autophagy.first,
					autophagyStageState = autophagy.second,
				)
			} else {
				state.copy(
					isFasting = isFasting,
					elapsedTime = null,
					elapsedHours = 0.0,
					fastStartTime = null,
					stageTitle = "",
					stageDescription = "",
				)
			}
		}
	}

	private fun computeStage(elapsedTime: Duration): StageStrings {
		val elapsedHours = elapsedTime.inWholeHours.toInt()

		var stageIndex = Stages.stage.indexOfLast { it.hours <= elapsedHours }
		if (stageIndex < 0) stageIndex = 0
		val stage = Stages.stage[stageIndex]

		return StageStrings(
			title = appContext.getString(stage.title),
			description = appContext.getString(descriptionFor(stage, elapsedTime.inWholeHours)),
		)
	}

	private fun getPhaseTimeAndStageState(
		phase: Phase,
		elapsedTime: Duration
	): Pair<String, IFastingViewModel.StageState> {
		val phaseHours = phase.hours
		val timeText: String
		val stageState: IFastingViewModel.StageState

		if (elapsedTime.toDouble(DurationUnit.HOURS) > phaseHours) {
			// The phase is underway: how long you've been in it
			timeText = formatDuration(appContext, elapsedTime.minus(phaseHours.hours))
			stageState = IFastingViewModel.StageState.StartedActive
		} else {
			// The phase is ahead: frame it as anticipation, not deficit
			val timeUntil = phaseHours.hours.minus(elapsedTime)
			timeText = appContext.getString(
				R.string.phase_time_until,
				formatDuration(appContext, timeUntil, inPhrase = true),
			)
			stageState = IFastingViewModel.StageState.StartedInactive
		}

		return Pair(timeText, stageState)
	}

	override fun startFast(timeStartedMills: Instant?) {
		if (!repository.isFasting()) {
			// Same authoritative clamp as adjustFastStart: the picker can sit open for
			// minutes, and a start in the future yields a negative elapsed time.
			repository.startFast(timeStartedMills?.let { minOf(it, clock.now()) })

			updateUi()
			setupAlerts()
			setupFastingNotification()
			updateWidgets()

			Napier.i("Started fast!")
		} else {
			Napier.w("Cannot start fast with one in progress")
		}
	}

	override fun endFast(timeEnded: Instant?, notes: String): Boolean {
		val start = repository.getFastStart()
		if (repository.isFasting() && start != null) {
			// An end is neither in the future nor before the start; either would log a fast
			// that never happened (negative, or still running).
			val now = clock.now()
			val end = (timeEnded ?: now).coerceIn(start, maxOf(start, now))
			repository.endFast(end)
			val length = end - start

			// The window is captured here, not read back inside the coroutine: a fast started
			// straight after (widget, menu) would otherwise overwrite the slot first and the
			// wrong window — or none — would be logged. The written row comes back through
			// loadAll(); nothing to refresh by hand. Under a minute it was a slip of the
			// finger (a shortcut starts without a sheet), not a fast worth a logbook row.
			if (length >= MIN_LOGGED) {
				viewModelScope.launch(Dispatchers.IO) {
					saveFastToLog(start, end, notes)
				}
			}

			Napier.i("Fast ended!")

			updateUi()
			setupAlerts()
			setupFastingNotification()
			updateWidgets()

			// Read before this fast reaches the logbook, so the longest is the one before it.
			// Until the logbook has loaded no first can be told apart: better none than a false one.
			val everyFast = settingsDatasource.getConfettiEveryFast()
			return (everyFast || logLoaded) && FastingJourney.celebrates(length, longestLogged, everyFast)
		} else {
			Napier.w("Cannot end fast, there is none started")
			return false
		}
	}

	/**
	 * Correct the start of a running fast. Everything downstream — the dial, the phase
	 * rows, the ongoing notification, the widget — is derived from this one instant, so
	 * the write is the whole change; the rest is re-deriving what was already stale.
	 */
	override fun adjustFastStart(newStart: Instant) {
		if (!repository.isFasting()) {
			Napier.w("Cannot adjust the start time, no fast is running")
			return
		}

		// Authoritative clamp. The picker guards the upper bound too, but it can sit
		// open for minutes, and a start in the future yields a negative elapsed time.
		repository.setFastStart(minOf(newStart, clock.now()))

		// Phase alerts are JobScheduler jobs armed at absolute wall-clock moments, and
		// AlertService.scheduleAlert deliberately skips any job that is already pending.
		// Without this cancel the old, now-wrong alerts survive the reschedule.
		AlertService.cancelAlerts(appContext)
		setupAlerts()
		// Re-arms the hourly update that cancelAlerts tore down, so it must follow.
		setupFastingNotification()

		updateUi()
		updateWidgets()

		Napier.i("Adjusted fast start time")
	}

	override fun setupAlerts() {
		val shouldAlert = settingsDatasource.getFastingAlerts()

		if (repository.isFasting()) {
			if (shouldAlert) {
				val elapsedTime = repository.getElapsedFastTime()
				AlertService.scheduleAlerts(elapsedTime, appContext)
			}
			// User doesn't want notifications
			else {
				AlertService.cancelAlerts(appContext)
			}
		}
		// No notifications if we aren't fasting
		else {
			AlertService.cancelAlerts(appContext)
		}
	}

	private fun setupFastingNotification() {
		val shouldShowNotification = settingsDatasource.getShowFastingNotification()

		if (repository.isFasting() && shouldShowNotification) {
			val elapsedTime = repository.getElapsedFastTime()
			FastingNotificationManager.postFastingNotification(appContext, elapsedTime)
		} else {
			FastingNotificationManager.cancelFastingNotification(appContext)
		}
		// The hourly tick serves the notification and the widget alike, aligned to the fast's hour.
		AlertService.syncHourlyTick(appContext)
	}

	override fun debugIncreaseFastingTimeByOneHour() {
		val currentStartTime = repository.getFastStart()
		if (repository.isFasting() && currentStartTime != null) {
			adjustFastStart(currentStartTime - 1.hours)
			Napier.d("Debug: Increased fasting time by 1 hour")
		} else {
			Napier.d("Debug: Cannot increase fasting time when not fasting")
		}
	}

	private fun updateWidgets() {
		WidgetUpdater.updateWidgets(appContext)
	}

	private suspend fun saveFastToLog(startTime: Instant, endTime: Instant, notes: String) =
		withContext(Dispatchers.IO) {
			logRepository.logFast(startTime, endTime, notes)
		}

	private companion object {
		/** Shorter than this, a start and end was a slip, not a fast. */
		val MIN_LOGGED: Duration = 1.minutes
	}
}

/** How many recent fasts set the "Still fasting?" threshold. */
private const val CHECK_IN_RECENT = 10

/**
 * What the Fasting screen needs from the logbook. The newest entry, newest by *end* (which is
 * what makes it the fast the reader just finished): its end warns when a corrected start would
 * reach back into an already-recorded window, and the entry is what the idle band reports.
 * The longest and the [recent] lengths set confetti and the "Still fasting?" threshold.
 */
private data class LogSummary(
	val latest: FastingLogEntry?,
	val latestEnd: Instant?,
	val longest: Duration?,
	val recent: List<Duration>,
)

/** Pure, so it runs off the main thread: logbooks run to years of entries. Each end computed once. */
private fun summarizeLog(entries: List<FastingLogEntry>): LogSummary {
	val tz = TimeZone.currentSystemDefault()
	val byEnd = entries.map { it to it.start.toInstant(tz).plus(it.length) }.sortedByDescending { it.second }
	return LogSummary(
		latest = byEnd.firstOrNull()?.first,
		latestEnd = byEnd.firstOrNull()?.second,
		longest = entries.maxOfOrNull { it.length },
		recent = byEnd.take(CHECK_IN_RECENT).map { it.first.length },
	)
}
