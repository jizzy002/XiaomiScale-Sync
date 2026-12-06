package com.xiaomiscalesync.ui.main

import com.xiaomiscalesync.data.Category
import com.xiaomiscalesync.data.GarminStatus
import com.xiaomiscalesync.data.WeighInRecord
import com.xiaomiscalesync.data.WeighInSource
import com.xiaomiscalesync.sync.EnginePhase
import com.xiaomiscalesync.sync.EngineState
import com.xiaomiscalesync.sync.LiveReading
import com.xiaomiscalesync.update.UpdateNotice
import com.xiaomiscalesync.work.PushState
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf

/** The big line at the top of the weighing screen. */
enum class Headline(val label: String) {
    READY("Ready to weigh"),
    SCALE_SEEN("Scale seen"),
    SYNCING("Syncing"),
}

/** Where a captured weigh-in stands (spec status chips). */
enum class StatusChip(val label: String) {
    QUEUED("Queued"),
    PUSHED("Pushed to Garmin"),
    SKIPPED_EXISTING("Skipped (already in Garmin)"),
    NEEDS_REVIEW("Needs review"),
    GUEST("Guest"),
}

/** Banners above the cards; copy lives with the screen. */
sealed class Banner {
    /** A newer release is available on GitHub (dismissible per version). */
    data class UpdateAvailable(val version: String, val url: String) : Banner()

    /** No advertisement for [hours] (≥ 12) while the app listened. */
    data class Silence(val hours: Int) : Banner()

    /** Some row is blocked on an expired Garmin sign-in. */
    object AuthRequired : Banner()

    /** The newest capture is attributed to nobody — review it. */
    object NeedsReview : Banner()
}

/** Home's Garmin line: is everything of the owner's in Garmin? */
sealed class GarminLine {
    /** Nothing of the owner's is waiting. */
    object Synced : GarminLine()

    /** [count] waiting; [retrying] = the last pass failed and a backoff retry is scheduled. */
    data class Waiting(val count: Int, val retrying: Boolean, val authBlocked: Int = 0) : GarminLine()

    /** A pass is uploading right now ([count] were waiting when it started). */
    data class Pushing(val count: Int) : GarminLine()
}

/** The confirmation card for the newest capture. */
data class LatestCard(
    val id: Long,
    val weightCentiKg: Int,
    val recordedAt: Long,
    val source: WeighInSource,
    val chip: StatusChip,
    /**
     * Change vs the owner's previous weigh-in (1/100 kg); null when this row
     * is not the owner's or there is nothing earlier to compare with.
     */
    val deltaCentiKg: Int? = null,
)

data class MainUiState(
    val headline: Headline = Headline.READY,
    val latest: LatestCard? = null,
    val live: LiveReading? = null,
    val banners: List<Banner> = emptyList(),
    /** Home's short history, newest first (includes [latest]). */
    val recent: List<LatestCard> = emptyList(),
    /** Null until the owner has any weigh-in of their own. */
    val garmin: GarminLine? = null,
)

/**
 * The weighing screen's decisions as pure functions (plan Task 15) —
 * everything the tests pin, with no clock or coroutine inside.
 */
object MainUi {

    /** Continuous listening without any advertisement that raises the banner. */
    const val SILENCE_MS = 12 * 3_600_000L

    /** A sighting older than this no longer reads as "Scale seen". */
    const val SEEN_FRESH_MS = 60_000L

    /**
     * Category first: anything not the owner's never shows a Garmin state
     * (it is never pushed). `AUTH_REQUIRED` rows read *Queued* — they push
     * after re-login — and the banner carries the call to action.
     */
    fun statusChip(category: Category, status: GarminStatus): StatusChip = when (category) {
        Category.NEEDS_REVIEW -> StatusChip.NEEDS_REVIEW
        Category.GUEST -> StatusChip.GUEST
        Category.MINE -> when (status) {
            GarminStatus.PENDING, GarminStatus.AUTH_REQUIRED -> StatusChip.QUEUED
            GarminStatus.PUSHED -> StatusChip.PUSHED
            GarminStatus.SKIPPED_EXISTING -> StatusChip.SKIPPED_EXISTING
        }
    }

    /**
     * @param listeningSinceMs when the current scan window opened; null
     *   while the screen is not listening (no silence tracking then).
     */
    fun reduce(
        engine: EngineState,
        records: List<WeighInRecord>,
        listeningSinceMs: Long?,
        nowMs: Long,
        push: PushState = PushState.IDLE,
        update: UpdateNotice? = null,
    ): MainUiState {
        val headline = when {
            engine.phase == EnginePhase.Connecting -> Headline.SYNCING
            engine.lastHeardAt != null && nowMs - engine.lastHeardAt < SEEN_FRESH_MS -> Headline.SCALE_SEEN
            else -> Headline.READY
        }
        val sorted = records.sortedByDescending { it.recordedAt }
        val newest = sorted.firstOrNull()
        val banners = buildList {
            if (update != null) add(Banner.UpdateAvailable(update.version, update.releaseUrl))
            if (listeningSinceMs != null) {
                val quietSince = maxOf(listeningSinceMs, engine.lastHeardAt ?: Long.MIN_VALUE)
                val quietMs = nowMs - quietSince
                if (quietMs >= SILENCE_MS) add(Banner.Silence((quietMs / 3_600_000L).toInt()))
            }
            if (records.any { it.garminStatus == GarminStatus.AUTH_REQUIRED }) add(Banner.AuthRequired)
            if (newest?.category == Category.NEEDS_REVIEW) add(Banner.NeedsReview)
        }
        return MainUiState(
            headline = headline,
            latest = newest?.let { card(it, sorted) },
            live = engine.live,
            banners = banners,
            recent = sorted.take(RECENT_COUNT).map { card(it, sorted) },
            garmin = garminLine(records, push),
        )
    }

    /** Only the owner's rows count — guests and needs-review never go to Garmin. */
    private fun garminLine(records: List<WeighInRecord>, push: PushState): GarminLine? {
        val mine = records.filter { it.category == Category.MINE }
        if (mine.isEmpty()) return null
        val waiting = mine.count { it.garminStatus == GarminStatus.PENDING }
        val authBlocked = mine.count { it.garminStatus == GarminStatus.AUTH_REQUIRED }
        return when {
            push == PushState.RUNNING && waiting > 0 -> GarminLine.Pushing(waiting)
            waiting > 0 || authBlocked > 0 -> GarminLine.Waiting(
                waiting,
                retrying = push == PushState.RETRY_SCHEDULED,
                authBlocked = authBlocked,
            )

            else -> GarminLine.Synced // incl. an app-open pass with nothing to send
        }
    }

    /** How many captures Home lists in its Recent section, including the latest. */
    const val RECENT_COUNT = 5

    /** [row] as a card; [sortedDesc] (newest first) supplies the delta's baseline. */
    private fun card(row: WeighInRecord, sortedDesc: List<WeighInRecord>): LatestCard {
        val previousMine = if (row.category != Category.MINE) {
            null
        } else {
            sortedDesc.firstOrNull { it.category == Category.MINE && it.recordedAt < row.recordedAt }
        }
        return LatestCard(
            id = row.id,
            weightCentiKg = row.weightCentiKg,
            recordedAt = row.recordedAt,
            source = row.source,
            chip = statusChip(row.category, row.garminStatus),
            deltaCentiKg = previousMine?.let { row.weightCentiKg - it.weightCentiKg },
        )
    }
}

/**
 * Holds the listening window and turns engine state + archive rows into
 * [MainUiState]. A clock tick ([tickMs]) re-evaluates the time-based
 * parts (silence banner, "Scale seen" freshness) between engine events.
 * Pure Kotlin — the screen owns the scope that collects [uiState].
 */
class MainViewModel(
    engineState: Flow<EngineState>,
    records: Flow<List<WeighInRecord>>,
    push: Flow<PushState> = flowOf(PushState.IDLE),
    private val nowMs: () -> Long = System::currentTimeMillis,
    tickMs: Long = 30_000L,
    update: Flow<UpdateNotice?> = flowOf(null),
) {
    private val listeningSince = MutableStateFlow<Long?>(null)

    private val ticks: Flow<Unit> = flow {
        while (true) {
            emit(Unit)
            delay(tickMs)
        }
    }

    private data class CoreInputs(
        val engine: EngineState,
        val rows: List<WeighInRecord>,
        val since: Long?,
        val pushState: PushState,
    )

    val uiState: Flow<MainUiState> = combine(
        combine(engineState, records, listeningSince, push, ticks) { engine, rows, since, pushState, _ ->
            CoreInputs(engine, rows, since, pushState)
        },
        update,
    ) { core, notice ->
        MainUi.reduce(core.engine, core.rows, core.since, nowMs(), core.pushState, notice)
    }.distinctUntilChanged()

    /** The scan started (screen resumed): the silence window opens now. */
    fun onListeningStarted() {
        if (listeningSince.value == null) listeningSince.value = nowMs()
    }

    /** The scan stopped (screen paused): silence is no longer tracked. */
    fun onListeningStopped() {
        listeningSince.value = null
    }
}
