package com.shieldrj.civic5mt.data

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

/** The database's behaviour without a phone. */
internal class MemoryTripDao(private var nextId: Long = 1) : TripDao {
    val trips = mutableListOf<TripEntity>()
    val samples = mutableListOf<TripSampleEntity>()
    val warnings = linkedMapOf<Pair<String, Long>, WarningEntity>()

    override suspend fun insertTrip(trip: TripEntity): Long =
        nextId++.also { trips += trip.copy(id = it) }
    override suspend fun updateTrip(trip: TripEntity) {
        trips.replaceAll { if (it.id == trip.id) trip else it }
    }
    override suspend fun insertSamples(samples: List<TripSampleEntity>) {
        this.samples += samples
    }
    override suspend fun getSamples(tripId: Long) = samples.filter { it.tripId == tripId }
    override suspend fun countSamples(tripId: Long) = samples.count { it.tripId == tripId }
    override suspend fun getAllTrips() = trips.sortedBy { it.startedAt }
    override suspend fun getAllSamples() = samples.toList()
    override suspend fun getTrip(id: Long) = trips.find { it.id == id }
    override suspend fun deleteTrip(id: Long) {
        trips.removeAll { it.id == id }
    }
    override suspend fun deleteSamples(tripId: Long) {
        samples.removeAll { it.tripId == tripId }
    }
    override suspend fun saveWarnings(warnings: List<WarningEntity>) =
        warnings.forEach { this.warnings[it.kind to it.startedAt] = it }
    override suspend fun addMissingWarnings(warnings: List<WarningEntity>): List<Long> =
        warnings.map { if (this.warnings.putIfAbsent(it.kind to it.startedAt, it) == null) 1L else -1L }
    override suspend fun getAllWarnings() = warnings.values.sortedBy { it.startedAt }

    override suspend fun monthlyConditions(): List<MonthlyCondition> = error("not used")
    override suspend fun pruneEmptyTrips() = error("not used")
    override fun observeWarnings(limit: Int): Flow<List<WarningEntity>> = emptyFlow()
    override fun observeRecentTrips(limit: Int): Flow<List<TripEntity>> = emptyFlow()
    override fun observeRealTripCount(): Flow<Int> = emptyFlow()
    override fun observeLastFinishedTrip(): Flow<TripEntity?> = emptyFlow()
}
