package com.pankaj.shealthbackfill

import androidx.health.connect.client.records.ActiveCaloriesBurnedRecord
import androidx.health.connect.client.records.BasalMetabolicRateRecord
import androidx.health.connect.client.records.DistanceRecord
import androidx.health.connect.client.records.ExerciseRouteResult
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.FloorsClimbedRecord
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.HeightRecord
import androidx.health.connect.client.records.HydrationRecord
import androidx.health.connect.client.records.OxygenSaturationRecord
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.records.SleepSessionRecord
import androidx.health.connect.client.records.SpeedRecord
import androidx.health.connect.client.records.StepsCadenceRecord
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.records.TotalCaloriesBurnedRecord
import androidx.health.connect.client.records.WeightRecord
import com.pankaj.shealthbackfill.hc.IntervalIndex
import com.pankaj.shealthbackfill.hc.TimeInterval
import com.pankaj.shealthbackfill.model.MetricCategory
import com.pankaj.shealthbackfill.model.ParseOptions
import com.pankaj.shealthbackfill.parser.SamsungCsvReader
import com.pankaj.shealthbackfill.parser.SamsungHealthZipParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream
import java.time.Instant
import java.time.ZoneOffset
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class SamsungHealthParserTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun csvReaderAndTimestampHelpersWork() {
        val offset = SamsungCsvReader.parseZoneOffset("UTC+0530", ZoneOffset.UTC)
        assertEquals(ZoneOffset.of("+05:30"), offset)

        val utc = SamsungCsvReader.parseUtcTimestamp("2025-07-08 08:03:17.000")
        assertEquals(Instant.parse("2025-07-08T08:03:17Z"), utc)

        val localMidnight = SamsungCsvReader.parseLocalDayMidnight("2025-07-08 00:00:00.000", offset)
        assertEquals(Instant.parse("2025-07-07T18:30:00Z"), localMidnight)
    }

    @Test
    fun syntheticZipParsesFiltersAndSanitizesRecords() {
        val zipFile = tempFolder.newFile("synthetic.zip")
        ZipOutputStream(FileOutputStream(zipFile)).use { zos ->
            fun addEntry(name: String, content: String) {
                zos.putNextEntry(ZipEntry("export/$name"))
                zos.write(content.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }

            addEntry(
                "com.samsung.health.device_profile.1.csv",
                """
                com.samsung.health.device_profile,1,2
                deviceuuid,manufacturer,model,device_group,name
                dev_fit3,Samsung Electronics,SM-R390,360003,Galaxy Fit3,
                dev_s23,Samsung,SM-S911B,360001,My Device,
                """.trimIndent()
            )

            addEntry(
                "com.samsung.shealth.exercise.1.csv",
                """
                com.samsung.shealth.exercise,7014003,18
                title,com.samsung.health.exercise.start_time,com.samsung.health.exercise.end_time,com.samsung.health.exercise.exercise_type,com.samsung.health.exercise.calorie,com.samsung.health.exercise.distance,com.samsung.health.exercise.time_offset,com.samsung.health.exercise.deviceuuid,com.samsung.health.exercise.pkg_name,com.samsung.health.exercise.datauuid,com.samsung.health.exercise.location_data
                Push,2026-01-10 10:00:00.000,2026-01-10 10:45:00.000,0,250.5,0.0,UTC+0530,dev_fit3,com.sec.android.app.shealth,ex_push,
                Morning Walk,2026-01-11 02:00:00.000,2026-01-11 02:30:00.000,1001,120.0,2100.0,UTC+0530,dev_s23,com.sec.android.app.shealth,ex_walk,ex_walk.location_data.json
                Fitbit Walk,2026-01-12 02:00:00.000,2026-01-12 02:30:00.000,1001,100.0,1500.0,UTC+0530,dev_s23,com.fitbit.FitbitMobile,ex_fb,
                Future Run,2029-01-01 02:00:00.000,2029-01-01 02:30:00.000,1002,300.0,5000.0,UTC+0530,dev_s23,com.sec.android.app.shealth,ex_future,
                """.trimIndent()
            )

            addEntry(
                "jsons/com.samsung.shealth.exercise/e/ex_walk.location_data.json",
                """
                [
                  {"start_time": ${Instant.parse("2026-01-11T02:05:00Z").toEpochMilli()}, "latitude": 12.93, "longitude": 77.70, "altitude": 900.0, "accuracy": 4.0},
                  {"start_time": ${Instant.parse("2026-01-11T02:15:00Z").toEpochMilli()}, "latitude": 12.94, "longitude": 77.71, "altitude": 902.0, "accuracy": 3.5}
                ]
                """.trimIndent()
            )

            addEntry(
                "com.samsung.shealth.sleep.1.csv",
                """
                com.samsung.shealth.sleep,7014003,12
                com.samsung.health.sleep.start_time,com.samsung.health.sleep.end_time,com.samsung.health.sleep.time_offset,com.samsung.health.sleep.deviceuuid,com.samsung.health.sleep.pkg_name,com.samsung.health.sleep.datauuid,sleep_score,efficiency
                2026-01-10 18:00:00.000,2026-01-11 01:00:00.000,UTC+0530,dev_fit3,com.sec.android.app.shealth,sl_1,82,91.0
                2026-01-11 18:00:00.000,2026-01-12 01:00:00.000,UTC+0530,dev_s23,com.fitbit.FitbitMobile,sl_fb,70,85.0
                """.trimIndent()
            )

            addEntry(
                "com.samsung.health.sleep_stage.1.csv",
                """
                com.samsung.health.sleep_stage,7014003,1
                start_time,end_time,sleep_id,stage
                2026-01-10 17:50:00.000,2026-01-10 19:00:00.000,sl_1,40002
                2026-01-10 18:55:00.000,2026-01-10 20:00:00.000,sl_1,40003
                2026-01-10 20:00:00.000,2026-01-11 01:10:00.000,sl_1,40004
                """.trimIndent()
            )

            addEntry(
                "com.samsung.health.height.1.csv",
                """
                com.samsung.health.height,1,1
                start_time,height,time_offset,deviceuuid,pkg_name,datauuid
                2026-01-01 10:00:00.000,168.0,UTC+0530,dev_s23,com.sec.android.app.shealth,ht_1,
                """.trimIndent()
            )

            addEntry(
                "com.samsung.health.floors_climbed.1.csv",
                """
                com.samsung.health.floors_climbed,1,1
                start_time,end_time,floor,time_offset,deviceuuid,pkg_name,datauuid
                2026-01-10 08:00:00.000,2026-01-10 08:00:00.000,2.0,UTC+0530,dev_fit3,com.sec.android.app.shealth,fl_1,
                """.trimIndent()
            )
        }

        val parsed = SamsungHealthZipParser().parse(
            zipFile = zipFile,
            options = ParseOptions(
                excludeNonSamsung = true,
                cutoffInstant = Instant.parse("2026-12-31T23:59:59Z")
            )
        )

        val workouts = parsed.recordsByCategory[MetricCategory.WORKOUTS].orEmpty()
        val sessions = workouts.filterIsInstance<ExerciseSessionRecord>()
        assertEquals(2, sessions.size)
        assertEquals(ExerciseSessionRecord.EXERCISE_TYPE_STRENGTH_TRAINING, sessions[0].exerciseType)
        assertEquals("Push", sessions[0].title)
        assertEquals(ExerciseSessionRecord.EXERCISE_TYPE_WALKING, sessions[1].exerciseType)
        val route1 = (sessions[1].exerciseRouteResult as? ExerciseRouteResult.Data)?.exerciseRoute
        assertNotNull(route1)
        assertEquals(2, route1?.route?.size)
        assertEquals(2, workouts.filterIsInstance<ActiveCaloriesBurnedRecord>().size)
        assertEquals(1, workouts.filterIsInstance<DistanceRecord>().size)
        assertEquals(1, parsed.summaries[MetricCategory.WORKOUTS]?.skippedNonSamsung)
        assertEquals(1, parsed.summaries[MetricCategory.WORKOUTS]?.skippedFuture)

        val sleeps = parsed.recordsByCategory[MetricCategory.SLEEP].orEmpty().filterIsInstance<SleepSessionRecord>()
        assertEquals(1, sleeps.size)
        assertEquals("Samsung Sleep Score: 82 · Efficiency: 91%", sleeps[0].notes)
        assertEquals(3, sleeps[0].stages.size)
        assertEquals(sleeps[0].startTime, sleeps[0].stages.first().startTime)
        assertEquals(sleeps[0].endTime, sleeps[0].stages.last().endTime)
        for (i in 1 until sleeps[0].stages.size) {
            assertFalse(sleeps[0].stages[i].startTime.isBefore(sleeps[0].stages[i - 1].endTime))
        }

        val heights = parsed.recordsByCategory[MetricCategory.BODY].orEmpty().filterIsInstance<HeightRecord>()
        assertEquals(1, heights.size)
        assertEquals(1.68, heights[0].height.inMeters, 0.001)

        val floors = parsed.recordsByCategory[MetricCategory.FLOORS].orEmpty().filterIsInstance<FloorsClimbedRecord>()
        assertEquals(1, floors.size)
        assertTrue(floors[0].startTime.isBefore(floors[0].endTime))
    }

    @Test
    fun realExportZipParsesCompletelyWithoutErrorsOrDuplicates() {
        val realZip = File(System.getenv("SAMSUNG_HEALTH_EXPORT_ZIP") ?: "/tmp/samsung_health_export.zip")
        Assume.assumeTrue("Real export zip not present; skipping optional fixture test", realZip.exists())

        val cutoff = Instant.now()
        val parsed = SamsungHealthZipParser().parse(
            zipFile = realZip,
            options = ParseOptions(excludeNonSamsung = true, cutoffInstant = cutoff)
        )
        assertTrue("Expected parsed export to contain records", parsed.totalRecords > 0)

        // Workouts, continuous HR, speed, and cadence invariants
        val workouts = parsed.recordsByCategory[MetricCategory.WORKOUTS].orEmpty()
        val sessions = workouts.filterIsInstance<ExerciseSessionRecord>()
        assertTrue("Expected exercise sessions in export", sessions.isNotEmpty())
        assertEquals(sessions.size, parsed.summaries[MetricCategory.WORKOUTS]?.primaryItemCount)

        val workoutHrs = workouts.filterIsInstance<HeartRateRecord>()
        for (hr in workoutHrs) {
            assertTrue(hr.startTime.isBefore(hr.endTime))
            assertTrue(hr.samples.isNotEmpty())
            for (s in hr.samples) {
                assertTrue(s.beatsPerMinute in 1L..300L)
                assertFalse(s.time.isBefore(hr.startTime))
                assertFalse(s.time.isAfter(hr.endTime))
            }
        }

        val workoutSpeeds = workouts.filterIsInstance<SpeedRecord>()
        for (spd in workoutSpeeds) {
            assertTrue(spd.startTime.isBefore(spd.endTime))
            assertTrue(spd.samples.any { it.speed.inMetersPerSecond > 0.0 })
            for (s in spd.samples) {
                assertTrue(s.speed.inMetersPerSecond in 0.0..100.0)
                assertFalse(s.time.isBefore(spd.startTime))
                assertFalse(s.time.isAfter(spd.endTime))
            }
        }

        val workoutCadences = workouts.filterIsInstance<StepsCadenceRecord>()
        for (cad in workoutCadences) {
            assertTrue(cad.startTime.isBefore(cad.endTime))
            assertTrue(cad.samples.any { it.rate > 0.0 })
            for (s in cad.samples) {
                assertTrue(s.rate in 0.0..1000.0)
                assertFalse(s.time.isBefore(cad.startTime))
                assertFalse(s.time.isAfter(cad.endTime))
            }
        }

        // Sleep sessions and ordered stages
        val sleeps = parsed.recordsByCategory[MetricCategory.SLEEP].orEmpty().filterIsInstance<SleepSessionRecord>()
        for (sl in sleeps) {
            assertTrue(sl.startTime.isBefore(sl.endTime))
            for (i in sl.stages.indices) {
                val st = sl.stages[i]
                assertTrue(st.startTime.isBefore(st.endTime))
                assertFalse(st.startTime.isBefore(sl.startTime))
                assertFalse(st.endTime.isAfter(sl.endTime))
                if (i > 0) {
                    assertFalse(st.startTime.isBefore(sl.stages[i - 1].endTime))
                }
            }
        }

        // Steps + non-workout walking distance & active calories do not half-overlap workout sessions
        val stepEntries = parsed.recordsByCategory[MetricCategory.STEPS].orEmpty()
        val stepDistances = stepEntries.filterIsInstance<DistanceRecord>()
        val stepActiveCals = stepEntries.filterIsInstance<ActiveCaloriesBurnedRecord>()
        val workoutSessionIdx = IntervalIndex.from(
            sessions.map { TimeInterval(it.startTime.toEpochMilli(), it.endTime.toEpochMilli()) }
        )
        assertTrue(stepDistances.none { workoutSessionIdx.isHalfCovered(it.startTime.toEpochMilli(), it.endTime.toEpochMilli()) })
        assertTrue(stepActiveCals.none { workoutSessionIdx.isHalfCovered(it.startTime.toEpochMilli(), it.endTime.toEpochMilli()) })

        // All-day heart rate samples do not overlap workout live HR windows
        val hrs = parsed.recordsByCategory[MetricCategory.HEART_RATE].orEmpty().filterIsInstance<HeartRateRecord>()
        val workoutHrIndex = IntervalIndex.from(
            workoutHrs.map { TimeInterval(it.startTime.toEpochMilli(), it.endTime.toEpochMilli()) }
        )
        for (hr in hrs) {
            assertTrue(hr.startTime.isBefore(hr.endTime))
            for (s in hr.samples) {
                assertTrue(s.beatsPerMinute in 1L..300L)
                assertFalse(s.time.isBefore(hr.startTime))
                assertFalse(s.time.isAfter(hr.endTime))
                val tMs = s.time.toEpochMilli()
                assertFalse(
                    "Coarse HR sample at ${s.time} overlapped a workout live HR interval",
                    workoutHrIndex.anyIntersecting(tMs, tMs) { true }
                )
            }
        }

        // SpO2 and BMR bounds
        val spo2s = parsed.recordsByCategory[MetricCategory.SPO2].orEmpty().filterIsInstance<OxygenSaturationRecord>()
        assertTrue(spo2s.all { it.percentage.value in 50.0..100.0 })
        val bmrs = parsed.recordsByCategory[MetricCategory.DAILY_CALORIES].orEmpty().filterIsInstance<BasalMetabolicRateRecord>()
        assertTrue(bmrs.all { it.basalMetabolicRate.inKilocaloriesPerDay in 500.0..5000.0 })

        // Global invariants: no duplicate clientRecordId per record class, no record after cutoff
        val allRecords = parsed.recordsByCategory.values.flatten()
        val seenByClass = HashMap<Class<*>, MutableSet<String>>()
        for (rec in allRecords) {
            val cid = rec.metadata.clientRecordId
            assertNotNull("Missing clientRecordId on ${rec::class.simpleName}", cid)
            val set = seenByClass.getOrPut(rec::class.java) { HashSet() }
            assertTrue("Duplicate clientRecordId $cid for ${rec::class.simpleName}", set.add(cid!!))
            assertRecordBounds(rec, cutoff)
        }

        // Verify custom earlier cutoff filter enforces time bounds cleanly
        val earlierCutoff = cutoff.minusSeconds(30L * 86_400L)
        val filteredParsed = SamsungHealthZipParser().parse(
            zipFile = realZip,
            options = ParseOptions(excludeNonSamsung = true, cutoffInstant = earlierCutoff)
        )
        for (rec in filteredParsed.recordsByCategory.values.flatten()) {
            assertRecordBounds(rec, earlierCutoff)
        }
    }

    @Test
    fun workoutLiveDataHeartRateAndSpeedSuppressesCoarseTrackerHr() {
        val zipFile = tempFolder.newFile("workout_live.zip")
        val runStart = Instant.parse("2026-02-01T10:00:00Z")
        val runEnd = Instant.parse("2026-02-01T10:20:00Z")
        val gymStart = Instant.parse("2026-02-01T12:00:00Z")
        val gymEnd = Instant.parse("2026-02-01T12:20:00Z")

        ZipOutputStream(FileOutputStream(zipFile)).use { zos ->
            fun addEntry(name: String, content: String) {
                zos.putNextEntry(ZipEntry("export/$name"))
                zos.write(content.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }

            addEntry(
                "com.samsung.health.device_profile.1.csv",
                """
                com.samsung.health.device_profile,1,2
                deviceuuid,manufacturer,model,device_group,name
                dev_watch,Samsung,Watch,360003,Galaxy Watch,
                """.trimIndent()
            )

            addEntry(
                "com.samsung.shealth.exercise.1.csv",
                """
                com.samsung.shealth.exercise,7014003,18
                title,com.samsung.health.exercise.start_time,com.samsung.health.exercise.end_time,com.samsung.health.exercise.exercise_type,com.samsung.health.exercise.calorie,com.samsung.health.exercise.distance,com.samsung.health.exercise.time_offset,com.samsung.health.exercise.deviceuuid,com.samsung.health.exercise.heart_rate_deviceuuid,com.samsung.health.exercise.pkg_name,com.samsung.health.exercise.datauuid,com.samsung.health.exercise.live_data
                Run,2026-02-01 10:00:00.000,2026-02-01 10:20:00.000,1002,200.0,3000.0,UTC+0530,dev_watch,dev_watch,com.sec.android.app.shealth,ex_run,ex_run.live_data.json
                Weights,2026-02-01 12:00:00.000,2026-02-01 12:20:00.000,0,150.0,0.0,UTC+0530,dev_watch,dev_watch,com.sec.android.app.shealth,ex_gym,ex_gym.live_data.json
                """.trimIndent()
            )

            addEntry(
                "jsons/ex_run.live_data.json",
                """
                [
                  {"start_time": ${runStart.minusSeconds(5).toEpochMilli()}, "heart_rate": 95.0, "speed": 1.0, "cadence": 120.0},
                  {"start_time": ${runStart.toEpochMilli()}, "heart_rate": 120.0, "speed": 2.4, "cadence": 162.0},
                  {"start_time": ${runStart.plusSeconds(300).toEpochMilli()}, "heart_rate": 148.0, "speed": 2.8, "cadence": 170.0},
                  {"start_time": ${runEnd.toEpochMilli()}, "heart_rate": 132.0, "speed": 1.9, "cadence": 150.0},
                  {"start_time": ${runEnd.plusSeconds(30).toEpochMilli()}, "heart_rate": 100.0, "speed": 0.5, "cadence": 90.0}
                ]
                """.trimIndent()
            )

            addEntry(
                "jsons/ex_gym.live_data.json",
                """
                [
                  {"start_time": ${gymStart.plusSeconds(60).toEpochMilli()}, "heart_rate": 115.0, "speed": 0.0, "cadence": 0.0},
                  {"start_time": ${gymStart.plusSeconds(600).toEpochMilli()}, "heart_rate": 130.0, "speed": 0.0, "cadence": 0.0}
                ]
                """.trimIndent()
            )

            addEntry(
                "com.samsung.shealth.tracker.heart_rate.1.csv",
                """
                com.samsung.shealth.tracker.heart_rate,1,1
                start_time,heart_rate,time_offset,deviceuuid,pkg_name,datauuid,binning_data
                2026-02-01 10:00:00.000,130.0,UTC+0530,dev_watch,com.sec.android.app.shealth,hr_10,hr_10.binning.json
                2026-02-01 12:05:00.000,120.0,UTC+0530,dev_watch,com.sec.android.app.shealth,hr_12_in,hr_12_in.binning.json
                """.trimIndent()
            )

            // Hour 10 bin has 1 point inside runStart..runEnd (should be dropped) and 1 outside at 10:30 (should stay)
            addEntry(
                "jsons/hr_10.binning.json",
                """
                [
                  {"start_time": ${runStart.plusSeconds(60).toEpochMilli()}, "heart_rate": 122.0},
                  {"start_time": ${runEnd.plusSeconds(600).toEpochMilli()}, "heart_rate": 78.0}
                ]
                """.trimIndent()
            )

            // Hour 12 bin ONLY has points inside gym workout; hadValidBin must still stay true so row fallback doesn't fire!
            addEntry(
                "jsons/hr_12_in.binning.json",
                """
                [
                  {"start_time": ${gymStart.plusSeconds(120).toEpochMilli()}, "heart_rate": 118.0},
                  {"start_time": ${gymStart.plusSeconds(300).toEpochMilli()}, "heart_rate": 125.0}
                ]
                """.trimIndent()
            )
        }

        val parsed = SamsungHealthZipParser().parse(
            zipFile = zipFile,
            options = ParseOptions(
                excludeNonSamsung = true,
                cutoffInstant = Instant.parse("2026-12-31T00:00:00Z")
            )
        )

        val workouts = parsed.recordsByCategory[MetricCategory.WORKOUTS].orEmpty()
        val workoutHrs = workouts.filterIsInstance<HeartRateRecord>()
        assertEquals(2, workoutHrs.size)
        // Run had 5 live samples, 2 out of bounds -> 3 kept
        assertEquals(listOf(120L, 148L, 132L), workoutHrs[0].samples.map { it.beatsPerMinute })
        assertEquals(runStart, workoutHrs[0].startTime)
        assertEquals(runEnd, workoutHrs[0].endTime)
        // Gym kept both HR samples
        assertEquals(listOf(115L, 130L), workoutHrs[1].samples.map { it.beatsPerMinute })

        // Stationary gym workout (all speeds/cadences 0.0) should NOT emit SpeedRecord or StepsCadenceRecord
        val workoutSpeeds = workouts.filterIsInstance<SpeedRecord>()
        assertEquals(1, workoutSpeeds.size)
        assertEquals(listOf(2.4, 2.8, 1.9), workoutSpeeds[0].samples.map { it.speed.inMetersPerSecond })

        val workoutCadences = workouts.filterIsInstance<StepsCadenceRecord>()
        assertEquals(1, workoutCadences.size)
        assertEquals(listOf(162.0, 170.0, 150.0), workoutCadences[0].samples.map { it.rate })

        // All-day HR should only keep the 10:30 sample (78 bpm); 10:01 and both 12:xx samples (plus CSV fallback) suppressed
        val allDayHr = parsed.recordsByCategory[MetricCategory.HEART_RATE].orEmpty().filterIsInstance<HeartRateRecord>()
        assertEquals(1, allDayHr.size)
        assertEquals(listOf(78L), allDayHr[0].samples.map { it.beatsPerMinute })
    }

    @Test
    fun stepBinsSuppressWorkoutDistanceCaloriesAndComputeDailyBmr() {
        val zipFile = tempFolder.newFile("steps_bmr.zip")
        // Local offset +05:30; 2026-02-01 midnight UTC+05:30 = 2026-01-31T18:30:00Z
        // Bin 0 = 00:00..00:10 local = 2026-01-31T18:30..18:40Z (no workout)
        // Bin 1 = 00:10..00:20 local = 2026-01-31T18:40..18:50Z (inside workout 2026-01-31 18:38..18:55 UTC)
        val stepBins = (0 until 144).map { idx ->
            when (idx) {
                0 -> """{"count": 250, "distance": 190.0, "calorie": 8.5}"""
                1 -> """{"count": 1200, "distance": 1500.0, "calorie": 100.0}"""
                else -> """{"count": 0, "distance": 0.0, "calorie": 0.0}"""
            }
        }.joinToString(prefix = "[", postfix = "]")

        ZipOutputStream(FileOutputStream(zipFile)).use { zos ->
            fun addEntry(name: String, content: String) {
                zos.putNextEntry(ZipEntry("export/$name"))
                zos.write(content.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }

            addEntry(
                "com.samsung.shealth.exercise.1.csv",
                """
                com.samsung.shealth.exercise,7014003,18
                title,com.samsung.health.exercise.start_time,com.samsung.health.exercise.end_time,com.samsung.health.exercise.exercise_type,com.samsung.health.exercise.calorie,com.samsung.health.exercise.distance,com.samsung.health.exercise.time_offset,com.samsung.health.exercise.pkg_name,com.samsung.health.exercise.datauuid
                Run,2026-01-31 18:38:00.000,2026-01-31 18:55:00.000,1002,150.0,2000.0,UTC+0530,com.sec.android.app.shealth,ex_early
                """.trimIndent()
            )

            addEntry(
                "com.samsung.shealth.step_daily_trend.1.csv",
                """
                com.samsung.shealth.step_daily_trend,1,1
                day_time,source_type,count,distance,calorie,binning_data,update_time,pkg_name
                2026-02-01 00:00:00.000,-2,1450,1690.0,108.5,steps_feb1.json,2026-02-01 23:59:00.000,com.sec.android.app.shealth
                """.trimIndent()
            )
            addEntry("jsons/steps_feb1.json", stepBins)

            addEntry(
                "com.samsung.shealth.calories_burned.details.1.csv",
                """
                com.samsung.shealth.calories_burned.details,1,1
                day_time,rest_calorie,active_calorie,active_time,update_time,pkg_name,datauuid
                2026-02-01 00:00:00.000,1500.0,300.0,7200000,2026-02-01 23:59:00.000,com.sec.android.app.shealth,cal_full
                2026-12-31 00:00:00.000,500.0,10.0,600000,2026-12-31 06:00:00.000,com.sec.android.app.shealth,cal_partial
                """.trimIndent()
            )
        }

        // Cutoff at noon local on 2026-12-31 (+05:30 => 06:30Z) so cal_partial is truncated & skips BMR
        val parsed = SamsungHealthZipParser().parse(
            zipFile = zipFile,
            options = ParseOptions(
                excludeNonSamsung = true,
                cutoffInstant = Instant.parse("2026-12-31T06:30:00Z")
            )
        )

        val stepCat = parsed.recordsByCategory[MetricCategory.STEPS].orEmpty()
        assertEquals(2, stepCat.filterIsInstance<StepsRecord>().size)
        val walkDist = stepCat.filterIsInstance<DistanceRecord>()
        val walkCal = stepCat.filterIsInstance<ActiveCaloriesBurnedRecord>()
        assertEquals(1, walkDist.size)
        assertEquals(190.0, walkDist[0].distance.inMeters, 0.01)
        assertEquals(1, walkCal.size)
        assertEquals(8.5, walkCal[0].energy.inKilocalories, 0.01)

        val dailyCat = parsed.recordsByCategory[MetricCategory.DAILY_CALORIES].orEmpty()
        assertEquals(2, dailyCat.filterIsInstance<TotalCaloriesBurnedRecord>().size)
        val bmrs = dailyCat.filterIsInstance<BasalMetabolicRateRecord>()
        assertEquals(1, bmrs.size)
        // 1500.0 * 86400 / (86400 - 7200) = 1636.3636 kcal/day
        assertEquals(1636.36, bmrs[0].basalMetabolicRate.inKilocaloriesPerDay, 0.1)
    }

    private fun assertRecordBounds(rec: Record, cutoff: Instant) {
        when (rec) {
            is ExerciseSessionRecord -> {
                assertTrue(rec.startTime.isBefore(rec.endTime))
                assertFalse("ExerciseSessionRecord ends after cutoff: ${rec.endTime}", rec.endTime.isAfter(cutoff))
            }
            is ActiveCaloriesBurnedRecord -> {
                assertTrue(rec.startTime.isBefore(rec.endTime))
                assertFalse("ActiveCaloriesBurnedRecord ends after cutoff: ${rec.endTime}", rec.endTime.isAfter(cutoff))
            }
            is DistanceRecord -> {
                assertTrue(rec.startTime.isBefore(rec.endTime))
                assertFalse("DistanceRecord ends after cutoff: ${rec.endTime}", rec.endTime.isAfter(cutoff))
            }
            is SpeedRecord -> {
                assertTrue(rec.startTime.isBefore(rec.endTime))
                assertFalse("SpeedRecord ends after cutoff: ${rec.endTime}", rec.endTime.isAfter(cutoff))
            }
            is StepsCadenceRecord -> {
                assertTrue(rec.startTime.isBefore(rec.endTime))
                assertFalse("StepsCadenceRecord ends after cutoff: ${rec.endTime}", rec.endTime.isAfter(cutoff))
            }
            is SleepSessionRecord -> {
                assertTrue(rec.startTime.isBefore(rec.endTime))
                assertFalse("SleepSessionRecord ends after cutoff: ${rec.endTime}", rec.endTime.isAfter(cutoff))
            }
            is StepsRecord -> {
                assertTrue(rec.startTime.isBefore(rec.endTime))
                assertFalse("StepsRecord ends after cutoff: ${rec.endTime}", rec.endTime.isAfter(cutoff))
            }
            is HeartRateRecord -> {
                assertTrue(rec.startTime.isBefore(rec.endTime))
                assertFalse("HeartRateRecord ends after cutoff: ${rec.endTime}", rec.endTime.isAfter(cutoff))
            }
            is FloorsClimbedRecord -> {
                assertTrue(rec.startTime.isBefore(rec.endTime))
                assertFalse("FloorsClimbedRecord ends after cutoff: ${rec.endTime}", rec.endTime.isAfter(cutoff))
            }
            is TotalCaloriesBurnedRecord -> {
                assertTrue(rec.startTime.isBefore(rec.endTime))
                assertFalse("TotalCaloriesBurnedRecord ends after cutoff: ${rec.endTime}", rec.endTime.isAfter(cutoff))
            }
            is BasalMetabolicRateRecord -> {
                assertFalse("BasalMetabolicRateRecord time after cutoff: ${rec.time}", rec.time.isAfter(cutoff))
            }
            is HydrationRecord -> {
                assertTrue(rec.startTime.isBefore(rec.endTime))
                assertFalse("HydrationRecord ends after cutoff: ${rec.endTime}", rec.endTime.isAfter(cutoff))
            }
            is OxygenSaturationRecord -> {
                assertFalse("OxygenSaturationRecord time after cutoff: ${rec.time}", rec.time.isAfter(cutoff))
            }
            is WeightRecord -> {
                assertFalse("WeightRecord time after cutoff: ${rec.time}", rec.time.isAfter(cutoff))
            }
            is HeightRecord -> {
                assertFalse("HeightRecord time after cutoff: ${rec.time}", rec.time.isAfter(cutoff))
            }
            else -> error("Unhandled record type in test: ${rec::class.simpleName}")
        }
    }
}
