package com.shieldrj.civic5mt.core

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong

internal const val KM_PER_HOUR_TO_MPH = 0.621371

/**
 * Turns one snapshot of what the car is reporting into everything the gauges show.
 *
 * Deliberately has no timer of its own. The TypeScript version constructed a singleton on
 * import that started an interval, which is why the integration rules had to be moved into
 * their own file - importing this module to reach them started a timer and hung the test
 * runner outright. Here the caller drives the cadence and [tick] is a step function, so the
 * whole thing is exercisable from a unit test with no clock running anywhere.
 *
 * That also matters more in the native build than it did in the browser: the thing driving
 * the loop is now a foreground service, which is a considerably worse thing to start by
 * accident from a test than a `setInterval` was.
 */
class TelemetryManager(
    private val clock: MillisClock = SystemMillisClock,
    private val lifetimeStore: LifetimeStore = InMemoryLifetimeStore(),
    val oilLife: OilLifeEngine = OilLifeEngine(clock = clock),
    val clutchHealth: ClutchHealthEngine = ClutchHealthEngine(clock = clock),
    val fuelModel: FuelModelEngine = FuelModelEngine(),
    val tank: TankTracker = TankTracker(clock = clock),
    val fuelCalibration: FuelCalibrationEngine = FuelCalibrationEngine(clock = clock),
    val charging: ChargingMonitor = ChargingMonitor(),
    val engineHealth: EngineHealthMonitor = EngineHealthMonitor(),
    val fuelTrims: FuelTrimStudy = FuelTrimStudy(clock = clock),
    private val gearCalculator: GearCalculatorEngine = GearCalculatorEngine(clock),
) {
    var shiftMode: ShiftMode = ShiftMode.ECO
    var gasPricePerGallon: Double = CivicSpecs.GAS_PRICE_DEFAULT_DOLLARS_PER_GALLON

    private var dtcReport: DtcScanReport? = null

    fun setDtcReport(report: DtcScanReport?) {
        dtcReport = report
    }

    private var lifetime: LifetimeStats = lifetimeStore.load() ?: LifetimeStats()
    private var lifetimeSaveTimestamp: Long = 0

    private var trip: TripAnalytics = TripAnalytics(tripStartTime = clock.nowMillis())

    /**
     * Whether this drive's engine start has been counted against the oil yet.
     *
     * It is not counted at connect time, which is what the TypeScript did: it read the
     * coolant temperature the instant the socket opened, before a single PID had been
     * answered, so the reading was the zero-initialised default. Below the cold threshold,
     * every time - which made every connection a cold start, including pulling over and
     * reconnecting to an engine that had been at temperature for an hour.
     */
    private var engineStartCounted = false

    /** Holds the distance-to-empty figure still enough to read. Display only. */
    private val rangeDamper = RangeDamper()

    init {
        // The stored correction has to reach the fuel model before the first tick, not at the
        // first fill. Everything the engine has already learned lives on disk; leaving it there
        // until someone next stands at a pump would mean every restart spent a tank running
        // uncorrected and calling it measured.
        applyCalibration()
    }

    /**
     * Hands the learned corrections to the two places that create measurements from sensors.
     *
     * Fuel goes into [FuelModelEngine], which is where gallons are made. Distance is applied at
     * the point of integration below rather than being pushed anywhere, because miles are made
     * from a speed reading in this file and nowhere else.
     */
    private fun applyCalibration() {
        fuelModel.setFuelCorrectionFactor(fuelCalibration.fuelFactor())
        tank.applyPumpCalibration(fuelCalibration.get().pumpGallonsPerPercent)
    }

    /**
     * Passes a fill the tank tracker just closed to the fill record, and the level it settled
     * at. Called after every step that can close a tank.
     */
    private fun collectFill() {
        tank.takeClosedTank()?.let { fuelCalibration.onFillDetected(it) }
        val t = tank.get()
        val last = fuelCalibration.get().fills.lastOrNull() ?: return
        // Only for the tank the last record opened. A record from an earlier tank must not be
        // handed this tank's level as its "after".
        if (t.fillTimestamp >= last.detectedAtMillis && t.fillTimestamp != 0L) {
            fuelCalibration.updateLevelAfter(t.levelPercentAtFill)
        }
    }

    /**
     * One step.
     *
     * @param rawDtSec wall-clock seconds since the previous tick. Two different step values
     *   come out of it: display smoothing uses the raw figure, the permanent record uses
     *   [IntegrationRules.resolveIntegrationStep], which discards a gap too long to have been
     *   observed driving.
     */
    fun tick(
        raw: RawObdData,
        rawDtSec: Double,
        status: ConnectionStatus,
    ): TelemetrySnapshot {
        val now = clock.nowMillis()

        // Display smoothing can use the raw step; the permanent record cannot.
        val dtSec = max(0.01, rawDtSec)

        // Two ways a step can fail to be real, and both have to be refused here rather than
        // in the three integrators downstream - they all key off integrationDtSec, so gating
        // it once is what stops them disagreeing. The gap can be unobserved (a stalled timer),
        // or the readings themselves can be stale: the car stopped answering and every field
        // is carrying forward its last value. Display keeps the carried-forward figure on
        // purpose - a frozen gauge is visible and honest - but nothing permanent may.
        val readingsAreFresh = IntegrationRules.isFreshEnoughToIntegrate(raw.motionSampledAtMillis, now)
        val integrationDtSec =
            if (readingsAreFresh) IntegrationRules.resolveIntegrationStep(rawDtSec) else 0.0

        // 1. Speeds. The unrounded figure is what gets integrated - rounding first would
        //    accumulate a bias over thousands of ticks.
        val speedMphRaw = raw.speedKmh * KM_PER_HOUR_TO_MPH
        val speedMph = roundTo(speedMphRaw, 1)

        // The same speed, corrected to what the odometer says the car actually covers.
        //
        // Two speeds on purpose. The displayed one stays exactly as the car reported it,
        // because a speed readout is a sensor reading and the project does not invent those -
        // and because a driver comparing it against the dashboard needs to see what the car
        // said, not what the app concluded. Everything that accumulates uses this one instead:
        // the road-speed PID arrives as whole km/h and, on most cars, reads a little fast, and
        // a bias of two percent applied ten times a second for a tank is the difference
        // between a distance-to-empty that is right and one that is confidently eight miles
        // long. Which of those two it is, is measured - see FuelCalibrationState.
        val speedMphForDistance = speedMphRaw * fuelCalibration.distanceFactor()
        val coolantF = ((raw.coolantC * 9) / 5 + 32).roundToInt()
        val outsideAirF = raw.ambientC?.let { ((it * 9) / 5 + 32).roundToInt() }

        // 2. Gear and transmission dynamics.
        val gear = gearCalculator.analyzeGear(raw.rpm, raw.speedKmh, raw.throttlePos, shiftMode)

        // 3. Air-fuel and fuel flow. Lambda is passed through as-is, null included: that
        //    nullability is the fix, and defaulting it here would undo it.
        val afr = fuelModel.calculateAirFuelRatio(raw.lambda, raw.stft, raw.ltft)
        val isDfco = fuelModel.checkDfco(raw.throttlePos, raw.rpm, raw.speedKmh, gear.currentGear)
        val flow = fuelModel.calculateFuelFlow(raw.maf, afr, isDfco)

        // 4. MPG, in its three forms - instantaneous, rolling, and damped for reading.
        // Corrected speed, so that every economy figure in the app - instant, rolling, this
        // tank, lifetime and verified - is built on the same miles. They disagreed by whatever
        // the speed bias was before, which is a small error that reads as an untrustworthy app.
        val instantMpg =
            fuelModel.calculateInstantMpg(speedMphForDistance, flow.fuelFlowGalPerHour, isDfco)
        val rollingMpg = fuelModel.updateRollingMpg(instantMpg)
        val displayMpg = fuelModel.updateDisplayMpg(instantMpg, speedMph, isDfco, dtSec)
        // Range comes from the tank tracker now, further down, once this step has been added
        // to it. It used to be tank level times a 30-second average MPG, and that average is
        // what made it swing: it is a record of the last hill, not an economy figure.

        // 5. Integrate the trip, and the permanent record if this is a real adapter.
        updateTrip(
            integrationDtSec,
            speedMphForDistance,
            flow.fuelFlowGalPerHour,
            isDfco,
            raw.rpm,
            status,
        )

        // 6. The tank. Real driving only, for the same reason the lifetime record is: a bench
        //    run must not report that fuel was burned or that a tank was filled.
        if (IntegrationRules.shouldRecordLifetime(status) && integrationDtSec > 0 && raw.rpm >= 350) {
            tank.record(
                levelPercent = raw.fuelLevelPercent,
                milesStep = (speedMphForDistance / 3600) * integrationDtSec,
                gallonsStep = (flow.fuelFlowGalPerHour / 3600) * integrationDtSec,
                dtSec = integrationDtSec,
                fuelFactor = fuelModel.getFuelCorrectionFactor(),
                distanceFactor = fuelCalibration.distanceFactor(),
            )
            collectFill()
        } else {
            tank.breakContiguity()
        }
        val tankState = tank.get()

        // Two ways to have no range, and both must read as absent rather than as zero.
        //
        // No tank level means the car does not report one, and a distance to empty derived
        // from an assumed tank is a number someone drives past a filling station on. No tank
        // record means nothing has been tracked yet - a bench run, or the first seconds of a
        // real drive - and "0 miles to empty" there is an alarm about nothing.
        val tankKnown = raw.fuelLevelPercent != null && tankState.fillTimestamp != 0L
        val calibration = fuelCalibration.get()
        val verifiedMpg = calibration.economyMpg
        val mpgForRange = TankRules.mpgForRange(
            tankMpg = tankState.tankMpg,
            tankGallonsUsed = tankState.gallonsUsedSinceFill,
            lifetimeMpg = lifetime.lifetimeMpg,
            lifetimeMiles = lifetime.totalMiles,
            verifiedMpg = verifiedMpg,
        )
        val range = if (tankKnown) {
            // Damped on the way out rather than computed differently: the arithmetic was
            // already right, it was the last digit that would not sit still. See RangeDamper.
            val total = rangeDamper.update(
                rawRangeMiles(tankState, lifetime.lifetimeMpg, lifetime.totalMiles, verifiedMpg),
                dtSec,
            )
            splitRange(tankState, total, mpgForRange)
        } else {
            null
        }
        val fuelRange = range?.totalMiles

        // 7. Engine wear - real driving only.
        //
        // Gated by the same rule the lifetime record uses, and for the same reason. This
        // step was unconditional in the TypeScript, so a bench run added crank revolutions,
        // odometer miles and cold-running seconds to a maintenance record and wrote them to
        // disk thirty seconds later. Oil life is a figure someone changes their oil on.
        val isRealDrive = IntegrationRules.shouldRecordLifetime(status)
        val oilProfile = if (isRealDrive) {
            // The first tick with the engine actually turning is the first moment there is a
            // real coolant reading to judge a cold start by.
            if (!engineStartCounted && raw.rpm >= CivicSpecs.ENGINE_RUNNING_RPM) {
                engineStartCounted = true
                oilLife.registerEngineStart(raw.coolantC)
            }
            // The permanent record's step, not the display step. Oil life is a maintenance
            // figure, so a stalled timer has to be discarded here exactly as it is for
            // distance - it was taking the raw step, and booking a locked phone as running.
            // Corrected speed, like every other accumulating figure: the oil interval is in
            // miles, and it should be the same miles the trip and the range are made of.
            oilLife.recordTelemetryStep(raw.rpm, raw.coolantC, raw.engineLoad, speedMphForDistance, integrationDtSec)
        } else {
            oilLife.getProfile()
        }

        // 8. Clutch dynamics & physical wear tracking
        val (clutchLive, clutchProfile) = clutchHealth.recordTelemetryStep(
            rpm = raw.rpm,
            speedKmh = raw.speedKmh,
            throttlePercent = raw.throttlePos,
            mafGramsPerSec = raw.maf,
            lambda = raw.lambda,
            timingAdvanceDeg = raw.timingAdvance,
            gearSelection = gear.currentGear,
            ambientTempC = raw.ambientC,
            speedMph = speedMph,
            dtSec = if (isRealDrive) integrationDtSec else dtSec,
            distanceSpeedMph = speedMphForDistance,
        )

        // The charging verdict is watched across the drive rather than read off this tick -
        // see ChargingMonitor for why a single sample cannot tell a backed-off alternator
        // from a broken one on this car.
        //
        // The permanent record's step, not the display one, and for the reason the record
        // uses it: two of the three verdicts are durations, and a duration is only evidence
        // if it was observed. A locked phone that stalls the loop for five minutes, or an
        // adapter that stopped answering while every field carries its last value forward,
        // would otherwise hand a single stale 12.1 the twenty seconds it needs to become a
        // warning. A gap nobody watched is not twenty seconds of anything.
        charging.observe(raw.batteryVoltage, raw.rpm, integrationDtSec)
        engineHealth.observe(
            rpm = raw.rpm,
            speedKmh = raw.speedKmh,
            coolantF = coolantF,
            throttlePos = raw.throttlePos,
            stft = raw.stft,
            ltft = raw.ltft,
            fuelSystemStatus = raw.fuelSystemStatus,
            trimSampledAtMillis = raw.fuelTrimSampledAtMillis,
            outsideAirC = raw.ambientC,
            dtSec = integrationDtSec,
            mafGramsPerSec = raw.maf,
        )
        // Real driving only: the bench's invented trims must not reach a diagnosis.
        if (isRealDrive && readingsAreFresh) {
            fuelTrims.observe(
                rpm = raw.rpm,
                speedKmh = raw.speedKmh,
                mafGramsPerSec = raw.maf,
                coolantF = coolantF,
                stft = raw.stft,
                ltft = raw.ltft,
                fuelSystemStatus = raw.fuelSystemStatus,
                trimSampledAtMillis = raw.fuelTrimSampledAtMillis,
            )
            fuelTrims.noteIssue(engineHealth.activeIssue, raw.rpm, raw.speedKmh)
        }

        val warnings = activeWarnings(
            coolantF = coolantF,
            isClutchSlipping = clutchLive.isSlipping,
            clutchLive = clutchLive,
            clutchProfile = clutchProfile,
            oilProfile = oilProfile,
            gear = gear.currentGear,
        )
        val health = warnings.firstOrNull() ?: quietStatus(raw.rpm, coolantF)

        val metrics = LiveMetrics(
            rpm = raw.rpm,
            speedKmh = raw.speedKmh,
            speedMph = speedMph,
            mafGramsPerSec = raw.maf,
            coolantTempC = raw.coolantC,
            coolantTempF = coolantF,
            engineLoadPercent = raw.engineLoad,
            throttlePosPercent = raw.throttlePos,
            shortTermFuelTrim = raw.stft,
            longTermFuelTrim = raw.ltft,
            fuelTrimSampledAtMillis = raw.fuelTrimSampledAtMillis,
            timingAdvanceDeg = raw.timingAdvance,
            equivalenceRatio = raw.lambda,
            batteryVoltage = raw.batteryVoltage?.let { roundTo(it, 2) },
            fuelLevelPercent = raw.fuelLevelPercent?.let { roundTo(it, 1) },
            outsideAirTempC = raw.ambientC,
            outsideAirTempF = outsideAirF,
            outsideAirSource = raw.ambientSource,
            o2Sensor1Voltage = raw.o2Sensor1Voltage?.let { roundTo(it, 3) },
            o2Sensor1Lambda = raw.o2Sensor1Lambda,
            o2Sensor1CurrentMa = raw.o2Sensor1CurrentMa,
            o2Sensor2Voltage = roundTo(raw.o2Sensor2Voltage, 3),
            engineRuntimeSec = raw.engineRuntimeSec,
            fuelSystemStatus = raw.fuelSystemStatus,
            fuelSystemStatusLabel = raw.fuelSystemStatus?.let {
                FUEL_SYSTEM_STATUS_LABELS[it] ?: ("Unknown (0x" + it.toString(16) + ")")
            },
            relativeThrottlePosPercent = raw.relativeThrottlePos,
            instantMpg = roundTo(instantMpg, 1),
            displayMpg = roundTo(displayMpg.value, 1),
            mpgDisplayState = displayMpg.state,
            isDfcoActive = isDfco,
            fuelFlowGalPerHour = roundTo(flow.fuelFlowGalPerHour, 3),
            fuelFlowLitersPerHour = roundTo(flow.fuelFlowLitersPerHour, 2),
            airFuelRatio = roundTo(afr, 2),
            rolling30sMpg = roundTo(rollingMpg, 1),
            lifetimeMpg = roundTo(lifetime.lifetimeMpg, 1),
            lifetimeMiles = lifetime.totalMiles,
            fuelRangeMiles = fuelRange,
            fuelPercentRemaining = if (tankKnown) roundTo(tankState.fuelPercentRemaining, 1) else null,
            tankMpg = tankState.tankMpg,
            tankMilesSinceFill = if (tankKnown) tankState.milesSinceFill else null,
            tankGallonsRemaining = if (tankKnown) tankState.gallonsRemaining else null,
            tankCalibrated = tankState.calibrated,
            tankBelowSenderZero = tankKnown && tankState.belowSenderZero,
            fuelRangeToSenderZeroMiles = range?.toSenderZeroMiles,
            fuelRangeReserveMiles = range?.reserveMiles,
            rangeMpgUsed = if (tankKnown) roundTo(mpgForRange, 1) else null,
            verifiedMpg = calibration.economyMpg?.let { roundTo(it, 1) },
            verifiedGallons = roundTo(calibration.receiptGallons, 2),
            fuelCorrectionFactor = calibration.fuelCorrectionFactor,
            distanceCorrectionFactor = calibration.distanceCorrectionFactor,
            calibrationFillCount = calibration.gaugeReceiptCount,
            calibrationSpreadPercent = calibration.spreadPercent?.let { roundTo(it, 1) },
            currentGear = gear.currentGear,
            gearRatio = roundTo(gear.calculatedRatio, 2),
            isClutchSlipping = clutchLive.isSlipping,
            optimalShiftRpm = gear.optimalShiftRpm,
            shouldShiftUp = gear.shouldShiftUp,
            shiftLightStage = gear.shiftLightStage,
            clutchStatus = clutchLive,
            healthStatus = health,
            warnings = warnings,
            timestamp = now,
        )

        return TelemetrySnapshot(
            metrics = metrics,
            trip = trip,
            oil = oilProfile,
            lifetime = lifetime,
            clutch = clutchProfile,
        )
    }

    /**
     * Everything wrong right now, most urgent first. The first is the line at the top of the
     * Drive screen; all of them go to the warning log.
     *
     * Reads the charging verdict [charging] has already reached rather than judging the
     * voltage here. The rule this replaced was `< 12.8V while running`, which on a car with
     * Honda's Electrical Power Management describes an ordinary cruise - the ECM backs the
     * alternator off into the twelves on purpose. See [ChargingRules].
     */
    private fun activeWarnings(
        coolantF: Int,
        isClutchSlipping: Boolean,
        clutchLive: ClutchLiveStatus,
        clutchProfile: ClutchProfile,
        oilProfile: OilLifeProfile,
        gear: GearSelection,
    ): List<VehicleHealthStatus> {
        val chargingStatus = chargingHealthStatus(charging.verdict, charging.volts, charging.peakVolts)
        val dtcStatus = dtcHealthStatus(dtcReport)

        val overheating = VehicleHealthStatus(
            level = HealthLevel.CRITICAL,
            summary = "ENGINE OVERHEATING · $coolantF°F",
            detail = "Coolant temperature critical. Pull over safely.",
        ).takeIf { coolantF >= 225 }

        val hot = VehicleHealthStatus(
            level = HealthLevel.ADVISORY,
            summary = "COOLANT TEMP HIGH · $coolantF°F",
            detail = "Coolant temperature elevated above normal operating range (175–205°F).",
        ).takeIf { coolantF in 215 until 225 }

        val slip = when {
            clutchLive.isMacroSlip -> {
                // The gear the slip was measured against, not [gear]. Under real slip the ratio
                // no longer matches anything, so the calculator's answer here is "CLUTCH" -
                // which is the one thing the banner must not say while reporting a slip.
                val slipGear = clutchLive.attributedGear?.toString() ?: gear.toString()
                VehicleHealthStatus(
                    level = HealthLevel.ADVISORY,
                    summary = "CLUTCH SLIP DETECTED · Gear $slipGear (+${clutchLive.slipRpm.toInt()} RPM)",
                    detail = "Engine RPM flaring under throttle without matching vehicle acceleration.",
                )
            }
            isClutchSlipping -> VehicleHealthStatus(
                level = HealthLevel.ADVISORY,
                summary = "CLUTCH SLIP DETECTED",
                detail = "Engine RPM rising without proportional vehicle speed gain in gear.",
            )
            else -> null
        }

        val clutchDue = VehicleHealthStatus(
            level = HealthLevel.ADVISORY,
            summary = "CLUTCH SERVICE DUE · ${clutchProfile.clutchHealthPercent.toInt()}%",
            detail = "Clutch holding capacity severely degraded. Inspection recommended.",
        ).takeIf { clutchProfile.conditionGrade == ClutchConditionGrade.CRITICAL }

        val oilDue = VehicleHealthStatus(
            level = HealthLevel.ADVISORY,
            summary = "OIL CHANGE DUE · ${oilProfile.oilLifePercent.toInt()}%",
            detail = "Engine oil life is down to ${oilProfile.oilLifePercent.toInt()}% " +
                "(${oilProfile.estimatedMilesRemaining} mi left). Change with 0W-20 full synthetic.",
        ).takeIf { oilProfile.oilLifePercent <= EngineHealthRules.OIL_SERVICE_DUE_PERCENT }

        // Critical charging and code faults sit above the coolant advisory, not below it as the
        // old voltage rules were. A charging system that has actually failed outranks a coolant
        // reading ten degrees warm, and burying it under one meant the more urgent banner was
        // the one that never showed.
        return listOfNotNull(
            overheating,
            chargingStatus?.takeIf { it.level == HealthLevel.CRITICAL },
            dtcStatus?.takeIf { it.level == HealthLevel.CRITICAL },
            hot,
            chargingStatus?.takeIf { it.level != HealthLevel.CRITICAL },
            dtcStatus?.takeIf { it.level != HealthLevel.CRITICAL },
            slip,
            clutchDue,
        ) + engineHealth.activeIssues.mapNotNull(::engineIssueHealthStatus) + listOfNotNull(oilDue)
    }

    /** What the line says when nothing is wrong. */
    private fun quietStatus(rpm: Double, coolantF: Int): VehicleHealthStatus =
        if (rpm >= CivicSpecs.ENGINE_RUNNING_RPM && coolantF in 33..159) {
            VehicleHealthStatus(
                level = HealthLevel.OK,
                summary = "WARMING UP · $coolantF°F",
                detail = "Engine warming up to operating temperature (175–205°F).",
            )
        } else {
            VehicleHealthStatus(
                level = HealthLevel.OK,
                summary = "ALL SYSTEMS OK",
                detail = "Engine temperature, clutch transmission and charging are nominal.",
            )
        }

    private fun updateTrip(
        dtSec: Double,
        speedMph: Double,
        fuelFlowGph: Double,
        isDfco: Boolean,
        rpm: Double,
        status: ConnectionStatus,
    ) {
        if (rpm < 350) return // Engine off
        if (dtSec <= 0) return // Unobserved gap - see MAX_INTEGRATION_STEP_SEC

        val stepMiles = (speedMph / 3600) * dtSec
        val stepFuelGal = (fuelFlowGph / 3600) * dtSec

        var next = trip.copy(
            tripDurationSec = trip.tripDurationSec + dtSec,
            distanceMiles = trip.distanceMiles + stepMiles,
            totalFuelUsedGallons = trip.totalFuelUsedGallons + stepFuelGal,
            maxSpeedMph = max(trip.maxSpeedMph, speedMph),
            maxRpm = max(trip.maxRpm, rpm),
        )

        // The permanent record takes REAL VEHICLE DATA ONLY. The simulator runs whenever
        // nothing is connected, so anything looser than this fills the lifetime figure with
        // invented driving - which is exactly what it used to do.
        if (IntegrationRules.shouldRecordLifetime(status)) {
            updateLifetime(stepMiles, stepFuelGal)
        }

        if (speedMph <= 1.0) {
            val idleFuel = next.idleFuelGallons + stepFuelGal
            next = next.copy(
                idleTimeSec = next.idleTimeSec + dtSec,
                idleFuelGallons = idleFuel,
                idleCostDollars = roundTo(idleFuel * gasPricePerGallon, 2),
            )
        }

        if (isDfco) {
            // Against a baseline of idling at 0.22 gal/hr while coasting.
            val baselineIdleBurnRate = 0.22
            next = next.copy(
                coastingDfcoTimeSec = next.coastingDfcoTimeSec + dtSec,
                coastingFuelSavedGallons = next.coastingFuelSavedGallons +
                    (baselineIdleBurnRate / 3600) * dtSec,
            )
        }

        if (next.totalFuelUsedGallons > 0.005) {
            next = next.copy(avgMpg = roundTo(next.distanceMiles / next.totalFuelUsedGallons, 1))
        }
        if (next.tripDurationSec > 5) {
            next = next.copy(
                avgSpeedMph = roundTo((next.distanceMiles / next.tripDurationSec) * 3600, 1),
            )
        }

        // Eco score, from average MPG and how much of the trip was spent stationary.
        val targetMpg = 34.0 // 2013 Civic 5MT is ~38 mpg highway / 32 combined
        val mpgRatio = if (next.avgMpg > 0) min(1.2, next.avgMpg / targetMpg) else 1.0
        val idlePenalty = min(25.0, (next.idleTimeSec / max(60.0, next.tripDurationSec)) * 40)
        next = next.copy(
            ecoScore = max(10.0, min(100.0, (mpgRatio * 100 - idlePenalty).roundToLong().toDouble())).toInt(),
        )

        trip = next
    }

    private fun updateLifetime(stepMiles: Double, stepFuelGal: Double) {
        if (stepMiles <= 0 && stepFuelGal <= 0) return

        lifetime = lifetime.copy(
            totalMiles = lifetime.totalMiles + stepMiles,
            totalFuelGallons = lifetime.totalFuelGallons + stepFuelGal,
            firstTrackedTimestamp = if (lifetime.firstTrackedTimestamp == 0L) {
                clock.nowMillis()
            } else {
                lifetime.firstTrackedTimestamp
            },
        )

        // Debounced to once per 30 seconds - this runs on every tick.
        val now = clock.nowMillis()
        if (now - lifetimeSaveTimestamp >= 30_000) {
            lifetimeSaveTimestamp = now
            lifetimeStore.save(lifetime)
        }
    }

    fun getLifetimeStats(): LifetimeStats = lifetime

    fun getTrip(): TripAnalytics = trip

    /**
     * Writes the permanent record out now rather than waiting for the debounce.
     *
     * Called when a drive ends or the service is going away. The WebView build needed this on
     * every backgrounding because it was about to be killed; a foreground service is not, but
     * losing up to thirty seconds of a record that cannot be regenerated is still worth one
     * write.
     */
    fun flush() {
        lifetimeStore.save(lifetime)
        oilLife.saveProfile()
        clutchHealth.saveProfile()
        tank.flush()
        fuelCalibration.flush()
        fuelTrims.flush()
    }

    fun resetTrip() {
        trip = TripAnalytics(tripStartTime = clock.nowMillis())
        // The charging verdict is a per-drive judgement - "never came up to a charge" means
        // never on this drive - so the peak it rests on has to start over with the trip.
        charging.resetForDrive()
        engineHealth.resetForDrive()
        fuelTrims.startDrive()
    }

    /**
     * Closes the drive off as far as the oil model is concerned.
     *
     * Separate from [flush], which just writes out what is already accumulated and may run
     * at any time. This one has a side effect: a short trip that never got the oil hot is
     * counted here, and counting it twice would be counting a drive that did not happen.
     *
     * Does nothing if no engine start was counted, so ending a simulated drive - or a
     * connection that never saw the engine turn - leaves the record alone.
     */
    fun endDrive() {
        if (!engineStartCounted) return
        engineStartCounted = false
        oilLife.registerEngineStop()
    }

    /**
     * Wipes the permanent record.
     *
     * Deliberately not reachable from anything that runs on its own - this is the figure that
     * accumulated over real driving and cannot be recovered once it is gone.
     */
    fun resetLifetimeStats() {
        lifetime = LifetimeStats(firstTrackedTimestamp = clock.nowMillis())
        lifetimeStore.save(lifetime)
    }

    /** Seeds the record from a migration, e.g. the values rescued out of WebView storage. */
    fun importLifetimeStats(stats: LifetimeStats) {
        lifetime = stats
        lifetimeStore.save(stats)
    }

    fun setFuelBlend(id: FuelBlendId) {
        fuelModel.setFuelBlend(id)
    }

    fun getFuelBlend(): FuelBlendProperties = fuelModel.getFuelBlend()

    /**
     * Attaches a pump receipt to the fill it belongs to.
     *
     * Normally the car noticed the fill already - the gauge rose when the engine next started -
     * and there is a record waiting for its receipt, however long ago that was. The receipt goes
     * on that record and nothing about the tank changes: it has been running since the fill and
     * is exactly right.
     *
     * When there is no record waiting, the fill has not been noticed yet: the driver is typing
     * the receipt in at the pump with the engine off. Then the tank is closed here, which opens
     * the record, and when the car wakes and sees the rise it recognises the same fill rather
     * than recording a second one. See [FuelCalibrationEngine.onFillDetected].
     *
     * @param odometerNow the odometer as the driver reads it now - usually at home. The reading
     *   at the pump is worked back from it using the miles the app has counted since the fill.
     * @param levelPercent the gauge now, when the car is reporting one
     * @param amendLast correct the receipt already on the last fill - a typo - rather than
     *   treating this as a new fill
     */
    fun recordReceipt(
        pumpGallons: Double,
        filledToShutoff: Boolean = true,
        odometerNow: Double? = null,
        levelPercent: Double? = null,
        amendLast: Boolean = false,
    ): ReceiptOutcome {
        // A waiting record that is far too small for this receipt is not its fill: it is an
        // older one, and this fill is still to be noticed. See FillRecord.couldHold.
        val pending = fuelCalibration.get().pendingReceipt(clock.nowMillis())
        val hasRecordToFill = amendLast && fuelCalibration.get().fills.isNotEmpty() ||
            pending != null && pending.couldHold(pumpGallons)
        if (!hasRecordToFill && pumpGallons > 0 && pumpGallons <= FuelCalibrationRules.MAX_PUMP_GALLONS) {
            tank.markFilled(levelPercent)
            collectFill()
        }
        val odometerAtFill = odometerNow?.let { it - tank.get().milesSinceFill }
        val outcome = fuelCalibration.attachReceipt(pumpGallons, filledToShutoff, odometerAtFill)
        applyCalibration()
        // The odometer the driver read is the car's own figure, the only one this app has ever
        // been given. It anchors the oil record to the dashboard.
        if (outcome is ReceiptOutcome.Saved && odometerNow != null) {
            oilLife.syncOdometer(odometerNow)
        }
        return outcome
    }

    /** The driver has no receipt for the last fill. */
    fun skipReceipt() {
        fuelCalibration.skipReceipt()
    }

    /**
     * Starts a tank by hand, without a receipt. For a fill the car did not notice.
     */
    fun markFilled(levelPercent: Double?) {
        tank.markFilled(levelPercent)
        collectFill()
    }

    fun getCalibration(): FuelCalibrationState = fuelCalibration.get()

    /** Forgets every logged fill. For a MAF replacement or a tyre size change. */
    fun resetFuelCalibration() {
        fuelCalibration.reset()
        applyCalibration()
    }
}
