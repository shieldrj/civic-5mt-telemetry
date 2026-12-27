package com.shieldrj.civic5mt.data

import android.content.Context
import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Update
import androidx.room.Upsert
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.shieldrj.civic5mt.core.HealthLevel
import com.shieldrj.civic5mt.core.WarningEvent
import kotlinx.coroutines.flow.Flow

/**
 * One drive.
 *
 * A row is written when a drive starts and updated as it goes, rather than assembled at the
 * end - a drive that ends because the phone died or the adapter was yanked out is still a
 * drive that happened, and the version of this that only wrote on a clean shutdown would have
 * lost exactly the drives worth looking at afterwards.
 */
@Entity(tableName = "trips")
data class TripEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    @ColumnInfo(name = "started_at") val startedAt: Long,
    @ColumnInfo(name = "ended_at") val endedAt: Long? = null,
    @ColumnInfo(name = "distance_miles") val distanceMiles: Double = 0.0,
    @ColumnInfo(name = "fuel_gallons") val fuelGallons: Double = 0.0,
    @ColumnInfo(name = "avg_mpg") val avgMpg: Double = 0.0,
    @ColumnInfo(name = "duration_sec") val durationSec: Double = 0.0,
    @ColumnInfo(name = "idle_sec") val idleSec: Double = 0.0,
    @ColumnInfo(name = "coasting_sec") val coastingSec: Double = 0.0,
    @ColumnInfo(name = "max_speed_mph") val maxSpeedMph: Double = 0.0,
    @ColumnInfo(name = "max_rpm") val maxRpm: Double = 0.0,
    @ColumnInfo(name = "eco_score") val ecoScore: Int = 0,
    /**
     * Whether this drive came from the bench.
     *
     * Stored rather than filtered out at write time, because a simulated drive is worth
     * keeping while developing and worth never confusing with a real one. Every query that
     * totals anything says which it wants.
     */
    @ColumnInfo(name = "simulated") val simulated: Boolean = false,
)

/**
 * A sample from within a drive, for looking at afterwards.
 *
 * Written at 1 Hz, not at the 12.5 Hz the models run at. The tick rate exists because the
 * fuel integration and the shift light need it; a trace you scroll through a week later does
 * not, and the difference is twelve times the rows for a line that would look identical.
 *
 * Everything from [mafGps] down is null when it was not freshly read for this row, and on every
 * drive before 2026-12-27. The trims appear on the row after each reading and the slow ones on
 * every tenth: repeating a carried-forward figure each second would look like measurements.
 */
@Entity(tableName = "trip_samples")
data class TripSampleEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    @ColumnInfo(name = "trip_id", index = true) val tripId: Long,
    @ColumnInfo(name = "at") val at: Long,
    @ColumnInfo(name = "speed_mph") val speedMph: Double,
    @ColumnInfo(name = "rpm") val rpm: Double,
    @ColumnInfo(name = "mpg") val mpg: Double,
    @ColumnInfo(name = "coolant_c") val coolantC: Double,
    @ColumnInfo(name = "throttle_pct") val throttlePct: Double,
    /** Null on a car with no wideband PID. Absent readings stay absent in the log too. */
    @ColumnInfo(name = "lambda") val lambda: Double?,
    @ColumnInfo(name = "maf_gps") val mafGps: Double? = null,
    @ColumnInfo(name = "load_pct") val loadPct: Double? = null,
    @ColumnInfo(name = "stft") val stft: Double? = null,
    @ColumnInfo(name = "ltft") val ltft: Double? = null,
    /** PID 03: 2 is closed loop. Says whether the trims beside it mean anything. */
    @ColumnInfo(name = "fuel_status") val fuelStatus: Int? = null,
    @ColumnInfo(name = "volts") val volts: Double? = null,
    @ColumnInfo(name = "timing_deg") val timingDeg: Double? = null,
    @ColumnInfo(name = "outside_c") val outsideC: Double? = null,
    @ColumnInfo(name = "fuel_level_pct") val fuelLevelPct: Double? = null,
    @ColumnInfo(name = "post_cat_volts") val postCatVolts: Double? = null,
)

/**
 * One warning, kept for good. See [WarningEvent].
 *
 * Keyed by what and when rather than by a row id, so writing it again updates it and a restore
 * onto a phone that already has it changes nothing.
 */
@Entity(tableName = "warnings", primaryKeys = ["kind", "started_at"])
data class WarningEntity(
    @ColumnInfo(name = "kind") val kind: String,
    @ColumnInfo(name = "started_at") val startedAt: Long,
    @ColumnInfo(name = "last_seen_at") val lastSeenAt: Long,
    @ColumnInfo(name = "critical") val critical: Boolean,
    @ColumnInfo(name = "summary") val summary: String,
    @ColumnInfo(name = "detail") val detail: String?,
    @ColumnInfo(name = "rpm") val rpm: Int,
    @ColumnInfo(name = "speed_mph") val speedMph: Int,
    @ColumnInfo(name = "coolant_f") val coolantF: Int,
    @ColumnInfo(name = "load_pct") val loadPct: Int?,
    @ColumnInfo(name = "stft") val stft: Double?,
    @ColumnInfo(name = "ltft") val ltft: Double?,
    @ColumnInfo(name = "volts") val volts: Double?,
) {
    constructor(e: WarningEvent) : this(
        kind = e.kind, startedAt = e.startedAtMillis, lastSeenAt = e.lastSeenAtMillis,
        critical = e.level == HealthLevel.CRITICAL, summary = e.summary, detail = e.detail,
        rpm = e.rpm, speedMph = e.speedMph, coolantF = e.coolantF, loadPct = e.loadPercent,
        stft = e.shortTrimPercent, ltft = e.longTrimPercent, volts = e.volts,
    )
}

/** Warm-engine averages for one month of idling, town, highway or climbing. */
data class MonthlyCondition(
    val month: String,
    val condition: String,
    val seconds: Int,
    val rpm: Double,
    val lambda: Double?,
    val trim: Double?,
    val volts: Double?,
    val voltsMin: Double?,
    val coolantC: Double,
    val coolantMaxC: Double,
)

@Dao
interface TripDao {

    @Insert
    suspend fun insertTrip(trip: TripEntity): Long

    @Update
    suspend fun updateTrip(trip: TripEntity)

    @Insert
    suspend fun insertSamples(samples: List<TripSampleEntity>)

    /** Newest first, which is the order anyone opens a trip list in. */
    @Query("SELECT * FROM trips ORDER BY started_at DESC LIMIT :limit")
    fun observeRecentTrips(limit: Int = 50): Flow<List<TripEntity>>

    @Query("SELECT * FROM trips WHERE id = :id")
    suspend fun getTrip(id: Long): TripEntity?

    @Query("SELECT * FROM trip_samples WHERE trip_id = :tripId ORDER BY at ASC")
    suspend fun getSamples(tripId: Long): List<TripSampleEntity>

    @Query("SELECT COUNT(*) FROM trip_samples WHERE trip_id = :tripId")
    suspend fun countSamples(tripId: Long): Int

    /**
     * Everything, oldest first, for the CSV export.
     *
     * Ascending rather than newest-first like the list: a file is read forwards and plotted
     * left to right, and a chart of a drive running backwards in time is a chart nobody
     * reaches for twice.
     *
     * Unbounded, unlike [observeRecentTrips] - an export capped at fifty would silently be
     * a partial export, which is worse than no export.
     */
    @Query("SELECT * FROM trips ORDER BY started_at ASC")
    suspend fun getAllTrips(): List<TripEntity>

    @Query("SELECT * FROM trip_samples ORDER BY trip_id ASC, at ASC")
    suspend fun getAllSamples(): List<TripSampleEntity>

    /**
     * Real drives only.
     *
     * The lifetime figure in SharedPreferences is the permanent record and this does not
     * replace it; this is the same question asked of the trip log, and it has to exclude the
     * bench for the same reason.
     */
    @Query("SELECT COUNT(*) FROM trips WHERE simulated = 0")
    fun observeRealTripCount(): Flow<Int>

    /**
     * The drive that just ended, for the home screen to show with the car switched off.
     *
     * Finished and real only. A row with no `ended_at` is the drive still in progress, which
     * the Drive screen is already showing live; the bench is excluded for the same reason it
     * is excluded from the count above - being told what a simulated drive achieved, after
     * parking a real car, is worse than being told nothing.
     *
     * Ordered by `started_at` to match [observeRecentTrips], so "the last drive" means the
     * same drive in both places. Ordering by `ended_at` would disagree with that list whenever
     * a drive was left open and closed late.
     */
    @Query(
        "SELECT * FROM trips WHERE ended_at IS NOT NULL AND simulated = 0 " +
            "ORDER BY started_at DESC LIMIT 1"
    )
    fun observeLastFinishedTrip(): Flow<TripEntity?>

    /** Drops a drive and, by the foreign key, everything sampled during it. */
    @Query("DELETE FROM trips WHERE id = :id")
    suspend fun deleteTrip(id: Long)

    @Query("DELETE FROM trip_samples WHERE trip_id = :tripId")
    suspend fun deleteSamples(tripId: Long)

    @Upsert
    suspend fun saveWarnings(warnings: List<WarningEntity>)

    /** For a restore: leaves alone any warning this phone already has. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun addMissingWarnings(warnings: List<WarningEntity>): List<Long>

    @Query("SELECT * FROM warnings ORDER BY started_at DESC LIMIT :limit")
    fun observeWarnings(limit: Int = 200): Flow<List<WarningEntity>>

    @Query("SELECT * FROM warnings ORDER BY started_at ASC")
    suspend fun getAllWarnings(): List<WarningEntity>

    /** The climb figure is FuelTrimRules.CLIMB_AIR_GRAMS_PER_REV; 1.2 leaves out fuel cut. */
    @Query(
        """
        SELECT strftime('%Y-%m', s.at / 1000, 'unixepoch', 'localtime') AS month,
            CASE WHEN s.speed_mph < 0.6 THEN 'idle'
                 WHEN s.maf_gps * 60.0 / s.rpm >= 0.55 THEN 'climb'
                 WHEN s.speed_mph >= 45 THEN 'highway'
                 ELSE 'town' END AS condition,
            COUNT(*) AS seconds, AVG(s.rpm) AS rpm,
            AVG(CASE WHEN s.lambda < 1.2 THEN s.lambda END) AS lambda,
            AVG(s.stft + s.ltft) AS trim, AVG(s.volts) AS volts, MIN(s.volts) AS voltsMin,
            AVG(s.coolant_c) AS coolantC, MAX(s.coolant_c) AS coolantMaxC
        FROM trip_samples s JOIN trips t ON t.id = s.trip_id
        WHERE t.simulated = 0 AND s.coolant_c >= 79.4 AND s.rpm >= 500
            AND NOT (s.speed_mph < 0.6 AND s.rpm > 1150)
        GROUP BY month, condition ORDER BY month, condition
        """
    )
    suspend fun monthlyConditions(): List<MonthlyCondition>

    /** Housekeeping: a drive with no distance is a connection that went nowhere. */
    @Query("DELETE FROM trips WHERE ended_at IS NOT NULL AND distance_miles < 0.05")
    suspend fun pruneEmptyTrips()
}

@Database(
    entities = [TripEntity::class, TripSampleEntity::class, WarningEntity::class],
    version = 2,
    exportSchema = true,
)
abstract class TripDatabase : RoomDatabase() {
    abstract fun tripDao(): TripDao

    companion object {
        private const val CREATE_WARNINGS =
            "CREATE TABLE IF NOT EXISTS `warnings` (`kind` TEXT NOT NULL, " +
                "`started_at` INTEGER NOT NULL, `last_seen_at` INTEGER NOT NULL, " +
                "`critical` INTEGER NOT NULL, `summary` TEXT NOT NULL, `detail` TEXT, " +
                "`rpm` INTEGER NOT NULL, `speed_mph` INTEGER NOT NULL, `coolant_f` INTEGER NOT NULL, " +
                "`load_pct` INTEGER, `stft` REAL, `ltft` REAL, `volts` REAL, " +
                "PRIMARY KEY(`kind`, `started_at`))"

        /** Only adds, so nothing already recorded is touched. Tested against the schema files. */
        internal val MIGRATE_1_TO_2_SQL: List<String> = listOf(
            "maf_gps REAL", "load_pct REAL", "stft REAL", "ltft REAL", "fuel_status INTEGER",
            "volts REAL", "timing_deg REAL", "outside_c REAL", "fuel_level_pct REAL",
            "post_cat_volts REAL",
        ).map { "ALTER TABLE trip_samples ADD COLUMN $it" } + CREATE_WARNINGS

        private val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) = MIGRATE_1_TO_2_SQL.forEach(db::execSQL)
        }

        @Volatile
        private var instance: TripDatabase? = null

        fun get(context: Context): TripDatabase = instance ?: synchronized(this) {
            instance ?: Room.databaseBuilder(
                context.applicationContext,
                TripDatabase::class.java,
                "civic_trips.db",
            )
                // No fallbackToDestructiveMigration. This holds drives that cannot be
                // recreated, and a destructive fallback is a schema mistake quietly deleting
                // them on the next launch. A missing migration should fail loudly instead.
                .addMigrations(MIGRATION_1_2)
                .build()
                .also { instance = it }
        }
    }
}
