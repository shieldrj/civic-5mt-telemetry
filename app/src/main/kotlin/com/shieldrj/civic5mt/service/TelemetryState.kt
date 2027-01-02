package com.shieldrj.civic5mt.service

import com.shieldrj.civic5mt.core.ClutchProfile
import com.shieldrj.civic5mt.core.ConnectionStatus
import com.shieldrj.civic5mt.core.DtcScanReport
import com.shieldrj.civic5mt.core.FuelBlendId
import com.shieldrj.civic5mt.core.FuelCalibrationState
import com.shieldrj.civic5mt.core.FuelTrimHistory
import com.shieldrj.civic5mt.core.LifetimeStats
import com.shieldrj.civic5mt.core.LiveMetrics
import com.shieldrj.civic5mt.core.OilLifeProfile
import com.shieldrj.civic5mt.core.ProtocolLogEntry
import com.shieldrj.civic5mt.core.RawObdData
import com.shieldrj.civic5mt.core.ShiftMode
import com.shieldrj.civic5mt.core.TankState
import com.shieldrj.civic5mt.core.TripAnalytics
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * What the car is currently saying, readable from anywhere in the process.
 *
 * A singleton rather than something handed out by a service binder, because of who the
 * readers are going to be. The Compose UI could bind. A floating HUD drawn over Google Maps
 * has no Activity behind it at all, and a home-screen widget or an Android Auto surface has
 * even less - so the readable surface cannot be tied to a screen being present. The service
 * is the only writer; everything else observes.
 *
 * This is also why the telemetry pipeline lives in the service rather than in a ViewModel.
 * Anything owned by the UI dies with the UI, and the entire reason for going native was that
 * logging has to continue with the screen off.
 */
object TelemetryState {

    private val _connection = MutableStateFlow(ConnectionStatus.DISCONNECTED)
    val connection: StateFlow<ConnectionStatus> = _connection.asStateFlow()

    /** What the adapter last said, before any physics is applied to it. */
    private val _data = MutableStateFlow(RawObdData())
    val data: StateFlow<RawObdData> = _data.asStateFlow()

    /** What the gauges read: the raw PIDs with the models applied. */
    private val _metrics = MutableStateFlow(LiveMetrics())
    val metrics: StateFlow<LiveMetrics> = _metrics.asStateFlow()

    private val _trip = MutableStateFlow(TripAnalytics())
    val trip: StateFlow<TripAnalytics> = _trip.asStateFlow()

    private val _oil = MutableStateFlow<OilLifeProfile?>(null)
    val oil: StateFlow<OilLifeProfile?> = _oil.asStateFlow()

    private val _clutch = MutableStateFlow<ClutchProfile?>(null)
    val clutch: StateFlow<ClutchProfile?> = _clutch.asStateFlow()

    private val _lifetime = MutableStateFlow(LifetimeStats())
    val lifetime: StateFlow<LifetimeStats> = _lifetime.asStateFlow()

    /**
     * What the logged fill-ups taught, kept separately from [metrics] on purpose.
     *
     * The live metrics carry the corrections too, but they only exist while something is
     * connected. The fill history is the opposite kind of record - it is read standing at a
     * pump with the ignition off, which is exactly when there are no metrics.
     */
    private val _calibration = MutableStateFlow(FuelCalibrationState())
    val calibration: StateFlow<FuelCalibrationState> = _calibration.asStateFlow()

    /**
     * The last stored tank state, so the Fuel tab can show the tank level and range when
     * parked or standing at a pump with the engine off.
     */
    private val _tank = MutableStateFlow(TankState())
    val tank: StateFlow<TankState> = _tank.asStateFlow()

    /** How much fuel the computer has been adding, by condition. Read parked, like the scan. */
    private val _fuelTrims = MutableStateFlow(FuelTrimHistory())
    val fuelTrims: StateFlow<FuelTrimHistory> = _fuelTrims.asStateFlow()

    internal fun setFuelTrims(history: FuelTrimHistory) {
        _fuelTrims.value = history
    }

    /** Human-readable progress during the handshake, and the failure text if it fails. */
    private val _statusMessage = MutableStateFlow("Not connected")
    val statusMessage: StateFlow<String> = _statusMessage.asStateFlow()

    /**
     * The outcome of something the driver just tapped, for the screen that has the button on it.
     *
     * Separate from [statusMessage], which is the connection's running commentary and is drawn
     * only on the dashboard. "Start a new tank" posted its result there and nowhere else, so
     * tapping it on the Fuel tab did nothing a driver could see - whether it had worked, or
     * had refused because the car was not reporting a level. Not knowing which is worse than
     * either.
     *
     * Carries a sequence number rather than only text, so tapping twice and getting the same
     * answer twice still reads as two answers.
     */
    private val _actionFeedback = MutableStateFlow<ActionFeedback?>(null)
    val actionFeedback: StateFlow<ActionFeedback?> = _actionFeedback.asStateFlow()

    private val _protocolLog = MutableStateFlow<List<ProtocolLogEntry>>(emptyList())
    val protocolLog: StateFlow<List<ProtocolLogEntry>> = _protocolLog.asStateFlow()

    /**
     * Economy or power shift points.
     *
     * Lives here rather than in the service because it is a preference the driver sets, and
     * it has to survive the service being stopped and started between drives.
     */
    private val _shiftMode = MutableStateFlow(ShiftMode.ECO)
    val shiftMode: StateFlow<ShiftMode> = _shiftMode.asStateFlow()

    fun toggleShiftMode() {
        _shiftMode.value =
            if (_shiftMode.value == ShiftMode.ECO) ShiftMode.POWER else ShiftMode.ECO
    }

    /** The last diagnostic scan, and whether one is running. */
    private val _dtcReport = MutableStateFlow<DtcScanReport?>(null)
    val dtcReport: StateFlow<DtcScanReport?> = _dtcReport.asStateFlow()

    private val _scanning = MutableStateFlow(false)
    val scanning: StateFlow<Boolean> = _scanning.asStateFlow()

    private val _tireFinder = MutableStateFlow<TireFinderState>(TireFinderState.Idle)
    val tireFinder: StateFlow<TireFinderState> = _tireFinder.asStateFlow()

    internal fun setTireFinder(state: TireFinderState) {
        _tireFinder.value = state
    }

    internal fun setDtcReport(report: DtcScanReport?) {
        _dtcReport.value = report
    }

    internal fun setScanning(scanning: Boolean) {
        _scanning.value = scanning
    }

    /**
     * What is in the tank.
     *
     * Held here, and written by the screen rather than by the service, deliberately: it is a
     * preference someone sets at a pump roughly once a year, and it has to be legible and
     * changeable with nothing connected. The service observes it and hands it to the fuel
     * model, so a blend picked mid-drive takes effect on the next tick.
     */
    private val _fuelBlend = MutableStateFlow(FuelBlendId.E10)
    val fuelBlend: StateFlow<FuelBlendId> = _fuelBlend.asStateFlow()

    fun setFuelBlend(id: FuelBlendId) {
        _fuelBlend.value = id
    }

    /** Whether the driver wants the heads-up display over whatever else is on screen. */
    private val _overlayEnabled = MutableStateFlow(false)
    val overlayEnabled: StateFlow<Boolean> = _overlayEnabled.asStateFlow()

    fun setOverlayEnabled(enabled: Boolean) {
        _overlayEnabled.value = enabled
    }

    /**
     * Whether the heads-up display waits for Google Maps to be in front. See [shouldShowHud].
     * On by default: the card is designed to sit over Maps and is clutter over anything else.
     */
    private val _overlayMapsOnly = MutableStateFlow(true)
    val overlayMapsOnly: StateFlow<Boolean> = _overlayMapsOnly.asStateFlow()

    fun setOverlayMapsOnly(mapsOnly: Boolean) {
        _overlayMapsOnly.value = mapsOnly
    }

    /**
     * Which look the heads-up display wears.
     *
     * A preference rather than a derivation from the system setting because Google Maps picks
     * its own theme independently of the phone's, and the card's whole job is to disappear
     * into whatever Maps is doing at the time.
     */
    private val _hudTheme = MutableStateFlow(HudTheme.SYSTEM)
    val hudTheme: StateFlow<HudTheme> = _hudTheme.asStateFlow()

    /** Cycles Light -> Dark -> System -> Light. Called from a long-press on the HUD itself. */
    fun cycleHudTheme(): HudTheme {
        val next = when (_hudTheme.value) {
            HudTheme.LIGHT -> HudTheme.DARK
            HudTheme.DARK -> HudTheme.SYSTEM
            HudTheme.SYSTEM -> HudTheme.LIGHT
        }
        _hudTheme.value = next
        return next
    }

    internal fun setHudTheme(theme: HudTheme) {
        _hudTheme.value = theme
    }

    /** Which PID each ambiguous reading resolved to, once the bitmaps have been read. */
    private val _resolvedPids = MutableStateFlow(ResolvedPids())
    val resolvedPids: StateFlow<ResolvedPids> = _resolvedPids.asStateFlow()

    internal fun setConnection(status: ConnectionStatus) {
        _connection.value = status
    }

    internal fun setData(data: RawObdData) {
        _data.value = data
    }

    internal fun setMetrics(metrics: LiveMetrics) {
        _metrics.value = metrics
    }

    internal fun setTrip(trip: TripAnalytics) {
        _trip.value = trip
    }

    internal fun setOil(oil: OilLifeProfile) {
        _oil.value = oil
    }

    internal fun setClutch(clutch: ClutchProfile) {
        _clutch.value = clutch
    }

    internal fun setLifetime(stats: LifetimeStats) {
        _lifetime.value = stats
    }

    internal fun setCalibration(state: FuelCalibrationState) {
        _calibration.value = state
    }

    internal fun setTank(tank: TankState) {
        _tank.value = tank
    }

    internal fun setStatusMessage(message: String) {
        _statusMessage.value = message
    }

    internal fun postActionFeedback(message: String, worked: Boolean) {
        _actionFeedback.value = ActionFeedback(
            sequence = (_actionFeedback.value?.sequence ?: 0) + 1,
            message = message,
            worked = worked,
        )
    }

    /** Drops the message once it has been on screen long enough, unless a newer one replaced it. */
    fun clearActionFeedback(sequence: Long) {
        if (_actionFeedback.value?.sequence == sequence) _actionFeedback.value = null
    }

    internal fun setProtocolLog(entries: List<ProtocolLogEntry>) {
        _protocolLog.value = entries
    }

    internal fun setResolvedPids(pids: ResolvedPids) {
        _resolvedPids.value = pids
    }

    internal fun reset() {
        _data.value = RawObdData()
        _metrics.value = LiveMetrics()
        _resolvedPids.value = ResolvedPids()
        // Trip, oil and the lifetime record deliberately survive a reconnect. A dropped
        // Bluetooth link in a tunnel is not the end of a drive.
    }
}

/**
 * Which PID supplies each reading that more than one PID can supply.
 *
 * Surfaced rather than kept private because it is the answer to "why is this gauge blank" -
 * on this car lambda comes from 34 and outside air falls back to intake air, and a screen
 * that cannot say so is the screen that used to show a fabricated 22 °C.
 */
/** What happened when the driver last tapped something. See [TelemetryState.actionFeedback]. */
data class ActionFeedback(
    /** Rises on every post, so two identical answers in a row are still two answers. */
    val sequence: Long,
    val message: String,
    /** False when the action was refused, which the screen colours differently. */
    val worked: Boolean,
)

data class ResolvedPids(
    val lambda: Int? = null,
    val preCat: Int? = null,
    val outsideAir: Int? = null,
)

/** The heads-up display's look. See [TelemetryState.hudTheme] for why this is a preference. */
enum class HudTheme { LIGHT, DARK, SYSTEM }

/**
 * Whether nothing is using the models: no car, no bench, and no attempt at either.
 *
 * The bench and a restore both need this. Starting a simulated drive over a real one feeds two
 * sets of readings into the same trip, and a restore made under a running engine is overwritten
 * by that engine's next save.
 */
val ConnectionStatus.isIdle: Boolean
    get() = this == ConnectionStatus.DISCONNECTED || this == ConnectionStatus.ERROR
