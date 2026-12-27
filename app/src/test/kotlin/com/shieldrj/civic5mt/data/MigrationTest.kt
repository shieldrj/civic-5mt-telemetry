package com.shieldrj.civic5mt.data

import org.json.JSONObject
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.io.File
import java.sql.Connection
import java.sql.DriverManager
import kotlin.test.assertEquals

/**
 * The upgrade, run in a real SQLite against the schema files Room exports.
 *
 * Room checks the same things when it opens an upgraded database, but it does that on the
 * phone, by refusing to open the only copy of the drives.
 */
class MigrationTest {

    private fun schema(version: Int): JSONObject =
        JSONObject(File("schemas/${TripDatabase::class.java.name}/$version.json").readText())
            .getJSONObject("database")

    private fun database(version: Int): Connection =
        DriverManager.getConnection("jdbc:sqlite::memory:").also { db ->
            val entities = schema(version).getJSONArray("entities")
            for (i in 0 until entities.length()) {
                val entity = entities.getJSONObject(i)
                val name = entity.getString("tableName")
                db.run(entity.getString("createSql").replace("\${TABLE_NAME}", name))
                val indices = entity.optJSONArray("indices") ?: continue
                for (k in 0 until indices.length()) {
                    db.run(indices.getJSONObject(k).getString("createSql").replace("\${TABLE_NAME}", name))
                }
            }
        }

    private fun Connection.run(sql: String) = createStatement().use { it.execute(sql) }

    private fun Connection.rows(sql: String): List<List<Any?>> = createStatement().use { st ->
        st.executeQuery(sql).use { rs ->
            buildList {
                while (rs.next()) add((1..rs.metaData.columnCount).map { rs.getObject(it) })
            }
        }
    }

    /** Table to its columns: name, type, not-null, default and place in the primary key. */
    private fun Connection.shape(): Map<Any?, Set<List<Any?>>> =
        rows("SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%'")
            .associate { (table) ->
                table to rows("PRAGMA table_info(`$table`)").map { it.drop(1) }.toSet()
            }

    private fun Connection.indexes() =
        rows("SELECT name, sql FROM sqlite_master WHERE type = 'index' AND sql IS NOT NULL").toSet()

    @Test
    @DisplayName("a phone's version 1 database becomes exactly the version 2 one, drives intact")
    fun oneToTwo() {
        database(1).use { old ->
            old.run("INSERT INTO trips VALUES (7, 1000, 9000, 39.5, 1.04, 37.9, 2896.7, 210.5, 95.2, 71.4, 3410.0, 97, 0)")
            old.run("INSERT INTO trip_samples VALUES (1, 7, 2000, 61.5, 2600.0, 38.2, 86.0, 22.4, 0.997)")
            old.run("INSERT INTO trip_samples VALUES (2, 7, 3000, 0.0, 720.0, 0.0, 86.0, 13.7, NULL)")
            val trips = old.rows("SELECT * FROM trips")
            val samples = old.rows("SELECT * FROM trip_samples")

            TripDatabase.MIGRATE_1_TO_2_SQL.forEach { old.run(it) }

            database(2).use { fresh ->
                assertEquals(fresh.shape(), old.shape())
                assertEquals(fresh.indexes(), old.indexes())
            }
            assertEquals(11, TripDatabase.MIGRATE_1_TO_2_SQL.size, "ten columns and one table")
            assertEquals(trips, old.rows("SELECT * FROM trips"))
            assertEquals(samples.map { it + List(10) { null } }, old.rows("SELECT * FROM trip_samples"))
        }
    }
}
