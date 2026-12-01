package com.example.myapplication.tracking

import android.content.Context
import android.os.SystemClock
import androidx.core.content.edit
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

class JourneyRepository(context: Context) {
    private val settings =
        context.getSharedPreferences("velocity_preferences", Context.MODE_PRIVATE)
    private val storage = JourneyStorage(context.filesDir)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private data class SaveRequest(val revision: Long, val snapshot: StoredJourneys)

    private val saves = Channel<SaveRequest>(Channel.CONFLATED)
    private var saveRevision = 0L
    private val engine = JourneyEngine()
    private val mutable =
        MutableStateFlow(
            DriveState(
                unit =
                    SpeedUnit.entries.firstOrNull { it.name == settings.getString("unit", "KMH") }
                        ?: SpeedUnit.KMH,
                keepAwake = settings.getBoolean("keep_awake", true),
                speedLimit =
                    settings.getFloat("speed_limit", 0f).toDouble().takeIf {
                        it.isFinite() && it in 0.0..100.0
                    } ?: 0.0,
                trackingEnabled = settings.getBoolean("tracking_enabled", true),
                showGpsTab = settings.getBoolean("show_gps_tab", true),
                easyReading = settings.getBoolean("easy_reading", false),
                themeMode =
                    ThemeMode.entries.firstOrNull {
                        it.name == settings.getString("theme_mode", null)
                    }
                        // Earlier versions only had an opt-in light ("daylight") mode.
                        ?: if (settings.getBoolean("daylight", false)) ThemeMode.LIGHT
                        else ThemeMode.SYSTEM,
                tapHaptics = settings.getBoolean("tap_haptics", true),
                tripHaptics = settings.getBoolean("trip_haptics", true),
                distanceChimes = settings.getBoolean("distance_chimes", false),
            )
        )
    val state = mutable.asStateFlow()
    private var storageHealthy = true
    private var installationInProgress = false
    private var observedAt = 0L

    // All recorder commands and installer handoffs run on the main thread.
    fun tryBeginInstallation(): Boolean {
        if (
            mutable.value.loading ||
                mutable.value.saving ||
                mutable.value.saveFailed ||
                engine.recording != Recording.IDLE ||
                installationInProgress
        )
            return false
        installationInProgress = true
        return true
    }

    fun endInstallation() {
        installationInProgress = false
    }

    init {
        scope.launch {
            try {
                val saved = withContext(Dispatchers.IO) { storage.load() }
                val recovered = saved.active?.copy(interrupted = true)
                mutable.update {
                    it.copy(
                        loading = false,
                        journeys =
                            (listOfNotNull(recovered) + saved.journeys).distinctBy { journey ->
                                journey.id
                            },
                        message =
                            if (recovered != null) "An interrupted journey was recovered and saved."
                            else null,
                    )
                }
                if (recovered != null) persist()
            } catch (_: Exception) {
                storageHealthy = false
                mutable.update {
                    it.copy(
                        loading = false,
                        storageReady = false,
                        message =
                            "Saved journeys could not be read. Existing data has been kept. Recording is disabled until this is resolved.",
                    )
                }
            }
        }
        scope.launch {
            for (request in saves) {
                try {
                    withContext(Dispatchers.IO) {
                        storage.save(request.snapshot.journeys, request.snapshot.active)
                    }
                    mutable.update {
                        it.copy(saveFailed = false, saving = request.revision != saveRevision)
                    }
                } catch (_: Exception) {
                    mutable.update {
                        it.copy(saveFailed = true, saving = request.revision != saveRevision)
                    }
                    message("Couldn't save journey data. Free some storage, then tap Retry save.")
                }
            }
        }
    }

    fun permissions(granted: Boolean, enabled: Boolean) {
        if (!granted || !enabled) {
            resetSignal()
            receiver(ReceiverStatus.IDLE)
        }
        mutable.update {
            it.copy(
                permission = granted,
                gpsEnabled = enabled,
                hasSignal = if (granted && enabled) it.hasSignal else false,
                speed = if (granted && enabled) it.speed else 0.0,
            )
        }
    }

    fun accept(fix: GpsFix) {
        if (!mutable.value.trackingEnabled) return
        val now = SystemClock.elapsedRealtime()
        if (fix.isFreshLocation(now)) {
            observedAt = fix.elapsedMillis
            mutable.update { it.copy(searchAccuracy = fix.accuracy, locationProblem = null) }
        }
        if (engine.accept(fix, now)) publish()
    }

    fun locationProblem(problem: String?) {
        mutable.update { it.copy(locationProblem = problem) }
    }

    fun receiver(status: ReceiverStatus) {
        mutable.update { it.copy(gnss = GnssState(status), gnssFresh = false) }
    }

    fun satellites(readings: List<Satellite>) {
        if (
            !mutable.value.trackingEnabled || !mutable.value.permission || !mutable.value.gpsEnabled
        )
            return
        mutable.update {
            it.copy(
                gnss =
                    it.gnss.copy(
                        status = ReceiverStatus.LISTENING,
                        satellites = GnssState.normalize(readings),
                        updatedAt = SystemClock.elapsedRealtime(),
                    ),
                gnssFresh = true,
            )
        }
    }

    fun firstSatelliteFix(millis: Int) {
        if (millis >= 0) mutable.update { it.copy(gnss = it.gnss.copy(firstFixMillis = millis)) }
    }

    fun resetSignal() {
        engine.resetSignal()
        observedAt = 0L
        mutable.update { it.copy(searchAccuracy = null, locationProblem = null) }
        publish()
    }

    fun tick() {
        engine.tick(SystemClock.elapsedRealtime())
        publish()
    }

    private fun publish() {
        val now = SystemClock.elapsedRealtime()
        mutable.update {
            it.copy(
                fix = engine.fix,
                fixAgeMillis = engine.fix?.let { p -> (now - p.elapsedMillis).coerceAtLeast(0) },
                gnssFresh =
                    it.trackingEnabled && it.permission && it.gpsEnabled && it.gnss.isFresh(now),
                searchAccuracy = if (now - observedAt <= 5000) it.searchAccuracy else null,
                hasSignal =
                    it.trackingEnabled &&
                        it.permission &&
                        it.gpsEnabled &&
                        engine.fix?.let { p -> now - p.elapsedMillis <= 5000 } == true,
                speed = if (it.permission && it.gpsEnabled) engine.speed else 0.0,
                recording = engine.recording,
                durationMillis = engine.durationMillis,
                distanceMeters = engine.distanceMeters,
                maxSpeed = engine.maxSpeed,
                points = engine.points,
            )
        }
    }

    fun start(): Boolean {
        if (
            mutable.value.loading ||
                installationInProgress ||
                !storageHealthy ||
                !mutable.value.permission ||
                !mutable.value.trackingEnabled ||
                !mutable.value.gpsEnabled
        )
            return false
        engine.start(
            UUID.randomUUID().toString(),
            System.currentTimeMillis(),
            SystemClock.elapsedRealtime(),
        )
        publish()
        persist()
        return true
    }

    fun pauseResume() {
        if (!mutable.value.trackingEnabled && engine.recording == Recording.PAUSED) {
            message("Turn tracking on before resuming your journey.")
            return
        }
        engine.togglePause(SystemClock.elapsedRealtime())
        publish()
        persist()
    }

    fun finish(
        interrupted: Boolean = false,
        name: String = "",
        notes: String = "",
        tags: List<String> = emptyList(),
    ) {
        val journey =
            engine
                .finish(SystemClock.elapsedRealtime())
                ?.copy(
                    interrupted = interrupted,
                    name = name.trim().take(100),
                    notes = notes.trim().take(2000),
                    tags = JourneyTags.clean(tags),
                ) ?: return
        mutable.update {
            it.copy(
                journeys = listOf(journey) + it.journeys,
                message =
                    if (interrupted) "Recording stopped. Your interrupted journey was saved."
                    else "Journey saved. Find it in Journeys.",
            )
        }
        publish()
        persist()
    }

    fun persist() {
        if (storageHealthy && !mutable.value.loading) {
            mutable.update { it.copy(saving = true) }
            saves.trySend(
                SaveRequest(
                    ++saveRevision,
                    StoredJourneys(mutable.value.journeys, engine.snapshot()),
                )
            )
        }
    }

    fun delete(id: String) {
        if (!storageHealthy || installationInProgress) return
        mutable.update { it.copy(journeys = it.journeys.filterNot { trip -> trip.id == id }) }
        persist()
    }

    fun editJourney(id: String, name: String, notes: String, tags: List<String>? = null) {
        if (!storageHealthy || installationInProgress) return
        mutable.update {
            it.copy(
                journeys =
                    it.journeys.map { trip ->
                        if (trip.id == id)
                            trip.copy(
                                name = name.trim().take(100),
                                notes = notes.trim().take(2000),
                                tags = tags?.let(JourneyTags::clean) ?: trip.tags,
                            )
                        else trip
                    }
            )
        }
        persist()
    }

    fun tracking(enabled: Boolean) {
        settings.edit { putBoolean("tracking_enabled", enabled) }
        if (!enabled && engine.recording == Recording.RECORDING)
            engine.togglePause(SystemClock.elapsedRealtime())
        mutable.update { it.copy(trackingEnabled = enabled, message = null) }
        if (!enabled) {
            resetSignal()
            receiver(ReceiverStatus.IDLE)
        }
        publish()
        persist()
    }

    fun restore(journeys: List<Journey>): Boolean {
        if (
            !storageHealthy ||
                mutable.value.loading ||
                engine.recording != Recording.IDLE ||
                installationInProgress
        )
            return false
        mutable.update {
            it.copy(
                journeys = JourneyBackup.merge(it.journeys, journeys),
                message = "Journey backup restored. Existing journeys were kept.",
            )
        }
        persist()
        return true
    }

    fun unit(unit: SpeedUnit) {
        settings.edit { putString("unit", unit.name) }
        mutable.update { it.copy(unit = unit) }
    }

    fun keepAwake(enabled: Boolean) {
        settings.edit { putBoolean("keep_awake", enabled) }
        mutable.update { it.copy(keepAwake = enabled) }
    }

    fun showGpsTab(enabled: Boolean) {
        settings.edit { putBoolean("show_gps_tab", enabled) }
        mutable.update { it.copy(showGpsTab = enabled) }
    }

    fun easyReading(enabled: Boolean) {
        settings.edit { putBoolean("easy_reading", enabled) }
        mutable.update { it.copy(easyReading = enabled) }
    }

    fun limit(speed: Double) {
        val value = speed.takeIf { it.isFinite() && it in 0.0..100.0 } ?: 0.0
        settings.edit { putFloat("speed_limit", value.toFloat()) }
        mutable.update { it.copy(speedLimit = value) }
    }

    fun themeMode(mode: ThemeMode) {
        settings.edit { putString("theme_mode", mode.name) }
        mutable.update { it.copy(themeMode = mode) }
    }

    fun tapHaptics(enabled: Boolean) {
        settings.edit { putBoolean("tap_haptics", enabled) }
        mutable.update { it.copy(tapHaptics = enabled) }
    }

    fun tripHaptics(enabled: Boolean) {
        settings.edit { putBoolean("trip_haptics", enabled) }
        mutable.update { it.copy(tripHaptics = enabled) }
    }

    fun distanceChimes(enabled: Boolean) {
        settings.edit { putBoolean("distance_chimes", enabled) }
        mutable.update { it.copy(distanceChimes = enabled) }
    }

    fun message(text: String?) {
        mutable.update { it.copy(message = text) }
    }
}
