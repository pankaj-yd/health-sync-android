package com.pankaj.shealthbackfill

import androidx.health.connect.client.records.ActiveCaloriesBurnedRecord
import androidx.health.connect.client.records.BasalMetabolicRateRecord
import androidx.health.connect.client.records.DistanceRecord
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.HeightRecord
import androidx.health.connect.client.records.HydrationRecord
import androidx.health.connect.client.records.OxygenSaturationRecord
import androidx.health.connect.client.records.SleepSessionRecord
import androidx.health.connect.client.records.SpeedRecord
import androidx.health.connect.client.records.StepsCadenceRecord
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.records.WeightRecord
import androidx.health.connect.client.records.metadata.DataOrigin
import androidx.health.connect.client.records.metadata.Device
import androidx.health.connect.client.records.metadata.Metadata
import androidx.health.connect.client.units.Energy
import androidx.health.connect.client.units.Length
import androidx.health.connect.client.units.Mass
import androidx.health.connect.client.units.Percentage
import androidx.health.connect.client.units.Power
import androidx.health.connect.client.units.Velocity
import androidx.health.connect.client.units.Volume
import com.pankaj.shealthbackfill.hc.DuplicateFilter
import com.pankaj.shealthbackfill.hc.ExistingDataSnapshot
import com.pankaj.shealthbackfill.model.DuplicateCheckScope
import com.pankaj.shealthbackfill.model.MetricCategory
import com.pankaj.shealthbackfill.model.ParseOptions
import com.pankaj.shealthbackfill.parser.SamsungHealthZipParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit

class DuplicateFilterTest {

    private val ownPkg = "com.pankaj.shealthbackfill"
    private val shealthMeta = metaWithOrigin(DuplicateFilter.SAMSUNG_HEALTH_PACKAGE)
    private val gfitMeta = metaWithOrigin("com.google.android.apps.fitness")
    private val ownMeta = metaWithOrigin(ownPkg)
    private val candMeta = Metadata.manualEntry()

    private fun metaWithOrigin(pkg: String): Metadata {
        val ctor = Metadata::class.java.getConstructor(
            Int::class.javaPrimitiveType,
            String::class.java,
            DataOrigin::class.java,
            Instant::class.java,
            String::class.java,
            Long::class.javaPrimitiveType,
            Device::class.java
        )
        return ctor.newInstance(
            Metadata.RECORDING_METHOD_AUTOMATICALLY_RECORDED,
            "existing-$pkg",
            DataOrigin(pkg),
            Instant.EPOCH,
            null,
            0L,
            null
        )
    }

    @Test
    fun sessionOverlapAndStartToleranceFilterCorrectly() {
        val t0 = Instant.parse("2025-06-01T10:00:00Z")
        val existing = listOf(
            ExerciseSessionRecord(
                startTime = t0,
                startZoneOffset = ZoneOffset.UTC,
                endTime = t0.plus(60, ChronoUnit.MINUTES),
                endZoneOffset = ZoneOffset.UTC,
                metadata = shealthMeta,
                exerciseType = ExerciseSessionRecord.EXERCISE_TYPE_RUNNING
            ),
            SleepSessionRecord(
                startTime = Instant.parse("2025-06-01T23:00:00Z"),
                startZoneOffset = ZoneOffset.UTC,
                endTime = Instant.parse("2025-06-02T07:00:00Z"),
                endZoneOffset = ZoneOffset.UTC,
                metadata = shealthMeta
            )
        )
        val snapshot = ExistingDataSnapshot.fromRecords(
            records = existing,
            scope = DuplicateCheckScope.ALL_OTHER_APPS,
            ownPackageName = ownPkg
        )

        val candidates = listOf(
            // Start within 120s (90s after), short session -> skip
            ExerciseSessionRecord(
                startTime = t0.plusSeconds(90),
                startZoneOffset = ZoneOffset.UTC,
                endTime = t0.plusSeconds(300),
                endZoneOffset = ZoneOffset.UTC,
                metadata = candMeta,
                exerciseType = ExerciseSessionRecord.EXERCISE_TYPE_RUNNING
            ),
            // Overlapping >= 50% (10:25..11:25 has 35m of 60m overlap) -> skip
            ExerciseSessionRecord(
                startTime = t0.plus(25, ChronoUnit.MINUTES),
                startZoneOffset = ZoneOffset.UTC,
                endTime = t0.plus(85, ChronoUnit.MINUTES),
                endZoneOffset = ZoneOffset.UTC,
                metadata = candMeta,
                exerciseType = ExerciseSessionRecord.EXERCISE_TYPE_RUNNING
            ),
            // Adjacent later workout (11:05..12:00) -> keep
            ExerciseSessionRecord(
                startTime = t0.plus(65, ChronoUnit.MINUTES),
                startZoneOffset = ZoneOffset.UTC,
                endTime = t0.plus(120, ChronoUnit.MINUTES),
                endZoneOffset = ZoneOffset.UTC,
                metadata = candMeta,
                exerciseType = ExerciseSessionRecord.EXERCISE_TYPE_WALKING
            ),
            // Sleep matching existing sleep (23:30..06:30 = 100% of shorter) -> skip
            SleepSessionRecord(
                startTime = Instant.parse("2025-06-01T23:30:00Z"),
                startZoneOffset = ZoneOffset.UTC,
                endTime = Instant.parse("2025-06-02T06:30:00Z"),
                endZoneOffset = ZoneOffset.UTC,
                metadata = candMeta
            ),
            // Separate afternoon nap (14:00..15:00) -> keep
            SleepSessionRecord(
                startTime = Instant.parse("2025-06-02T14:00:00Z"),
                startZoneOffset = ZoneOffset.UTC,
                endTime = Instant.parse("2025-06-02T15:00:00Z"),
                endZoneOffset = ZoneOffset.UTC,
                metadata = candMeta
            )
        )

        val outcome = DuplicateFilter.filterRecords(candidates, snapshot)
        assertEquals(3, outcome.skippedCount)
        assertEquals(2, outcome.toInsert.size)
        assertTrue(outcome.toInsert[0] is ExerciseSessionRecord)
        assertEquals(t0.plus(65, ChronoUnit.MINUTES), (outcome.toInsert[0] as ExerciseSessionRecord).startTime)
        assertTrue(outcome.toInsert[1] is SleepSessionRecord)
        assertEquals(Instant.parse("2025-06-02T14:00:00Z"), (outcome.toInsert[1] as SleepSessionRecord).startTime)
    }

    @Test
    fun originScopeAndOwnPackageHandling() {
        val t1 = Instant.parse("2025-06-01T08:00:00Z")
        val t2 = Instant.parse("2025-06-02T08:00:00Z")
        val t3 = Instant.parse("2025-06-03T08:00:00Z")

        val existing = listOf(
            ExerciseSessionRecord(t1, ZoneOffset.UTC, t1.plusSeconds(1800), ZoneOffset.UTC, shealthMeta, ExerciseSessionRecord.EXERCISE_TYPE_RUNNING),
            ExerciseSessionRecord(t2, ZoneOffset.UTC, t2.plusSeconds(1800), ZoneOffset.UTC, gfitMeta, ExerciseSessionRecord.EXERCISE_TYPE_RUNNING),
            ExerciseSessionRecord(t3, ZoneOffset.UTC, t3.plusSeconds(1800), ZoneOffset.UTC, ownMeta, ExerciseSessionRecord.EXERCISE_TYPE_RUNNING)
        )
        val candidates = listOf(
            ExerciseSessionRecord(t1, ZoneOffset.UTC, t1.plusSeconds(1800), ZoneOffset.UTC, candMeta, ExerciseSessionRecord.EXERCISE_TYPE_RUNNING),
            ExerciseSessionRecord(t2, ZoneOffset.UTC, t2.plusSeconds(1800), ZoneOffset.UTC, candMeta, ExerciseSessionRecord.EXERCISE_TYPE_RUNNING),
            ExerciseSessionRecord(t3, ZoneOffset.UTC, t3.plusSeconds(1800), ZoneOffset.UTC, candMeta, ExerciseSessionRecord.EXERCISE_TYPE_RUNNING)
        )

        val allOther = DuplicateFilter.filterRecords(
            candidates,
            ExistingDataSnapshot.fromRecords(existing, DuplicateCheckScope.ALL_OTHER_APPS, ownPkg)
        )
        // skips shealth (t1) and gfit (t2), allows own (t3)
        assertEquals(2, allOther.skippedCount)
        assertEquals(listOf(t3), allOther.toInsert.map { (it as ExerciseSessionRecord).startTime })

        val shealthOnly = DuplicateFilter.filterRecords(
            candidates,
            ExistingDataSnapshot.fromRecords(existing, DuplicateCheckScope.SAMSUNG_HEALTH_ONLY, ownPkg)
        )
        // skips only shealth (t1)
        assertEquals(1, shealthOnly.skippedCount)
        assertEquals(listOf(t2, t3), shealthOnly.toInsert.map { (it as ExerciseSessionRecord).startTime })

        val off = DuplicateFilter.filterRecords(
            candidates,
            ExistingDataSnapshot.fromRecords(existing, DuplicateCheckScope.OFF, ownPkg)
        )
        assertEquals(0, off.skippedCount)
        assertEquals(3, off.toInsert.size)
    }

    @Test
    fun fullDayAndPartialStepsOverlap() {
        val day1Start = Instant.parse("2025-05-01T00:00:00Z")
        val day2Start = Instant.parse("2025-05-02T00:00:00Z")
        val existing = listOf(
            // Full-day step record for May 1
            StepsRecord(day1Start, ZoneOffset.UTC, day2Start, ZoneOffset.UTC, 8500L, shealthMeta),
            // Two adjacent 4-min records covering 08:00..08:08 on May 2 (80% of 08:00..08:10)
            StepsRecord(day2Start.plus(480, ChronoUnit.MINUTES), ZoneOffset.UTC, day2Start.plus(484, ChronoUnit.MINUTES), ZoneOffset.UTC, 300L, shealthMeta),
            StepsRecord(day2Start.plus(484, ChronoUnit.MINUTES), ZoneOffset.UTC, day2Start.plus(488, ChronoUnit.MINUTES), ZoneOffset.UTC, 300L, shealthMeta),
            // Short 3-min overlap covering 30% of 09:00..09:10
            StepsRecord(day2Start.plus(540, ChronoUnit.MINUTES), ZoneOffset.UTC, day2Start.plus(543, ChronoUnit.MINUTES), ZoneOffset.UTC, 120L, shealthMeta)
        )
        val snapshot = ExistingDataSnapshot.fromRecords(existing, DuplicateCheckScope.ALL_OTHER_APPS, ownPkg)

        val candidates = listOf(
            // May 1 10-min bin -> covered 100% by full-day record -> skip
            StepsRecord(day1Start.plus(600, ChronoUnit.MINUTES), ZoneOffset.UTC, day1Start.plus(610, ChronoUnit.MINUTES), ZoneOffset.UTC, 900L, candMeta),
            // May 2 08:00..08:10 -> covered 80% -> skip
            StepsRecord(day2Start.plus(480, ChronoUnit.MINUTES), ZoneOffset.UTC, day2Start.plus(490, ChronoUnit.MINUTES), ZoneOffset.UTC, 600L, candMeta),
            // May 2 09:00..09:10 -> covered 30% (< 50%) -> keep
            StepsRecord(day2Start.plus(540, ChronoUnit.MINUTES), ZoneOffset.UTC, day2Start.plus(550, ChronoUnit.MINUTES), ZoneOffset.UTC, 400L, candMeta),
            // May 2 10:00..10:10 -> covered 0% -> keep
            StepsRecord(day2Start.plus(600, ChronoUnit.MINUTES), ZoneOffset.UTC, day2Start.plus(610, ChronoUnit.MINUTES), ZoneOffset.UTC, 750L, candMeta)
        )

        val outcome = DuplicateFilter.filterRecords(candidates, snapshot)
        assertEquals(2, outcome.skippedCount)
        assertEquals(2, outcome.toInsert.size)
        assertEquals(
            listOf(400L, 750L),
            outcome.toInsert.map { (it as StepsRecord).count }
        )
    }

    @Test
    fun heartRateSampleTrimmingAndFullDrop() {
        val base = Instant.parse("2025-05-10T12:00:00Z")
        val existing = listOf(
            HeartRateRecord(
                startTime = base.plusSeconds(60),
                startZoneOffset = ZoneOffset.UTC,
                endTime = base.plusSeconds(180),
                endZoneOffset = ZoneOffset.UTC,
                samples = listOf(
                    HeartRateRecord.Sample(base.plusSeconds(60), 72),
                    HeartRateRecord.Sample(base.plusSeconds(180), 75)
                ),
                metadata = shealthMeta
            )
        )
        val snapshot = ExistingDataSnapshot.fromRecords(existing, DuplicateCheckScope.ALL_OTHER_APPS, ownPkg)

        // Partially trimmed to multiple samples
        val recMulti = HeartRateRecord(
            startTime = base,
            startZoneOffset = ZoneOffset.UTC,
            endTime = base.plusSeconds(300),
            endZoneOffset = ZoneOffset.UTC,
            samples = listOf(
                HeartRateRecord.Sample(base, 68),             // 60s from +60 -> keep
                HeartRateRecord.Sample(base.plusSeconds(85), 71),  // 25s from +60 -> drop
                HeartRateRecord.Sample(base.plusSeconds(210), 76), // 30s from +180 -> drop (<=30s)
                HeartRateRecord.Sample(base.plusSeconds(300), 80)  // 120s from +180 -> keep
            ),
            metadata = candMeta
        )

        // Trimmed to single sample (verify startTime < endTime invariant)
        val recSingleSurviving = HeartRateRecord(
            startTime = base.plusSeconds(60),
            startZoneOffset = ZoneOffset.UTC,
            endTime = base.plusSeconds(400),
            endZoneOffset = ZoneOffset.UTC,
            samples = listOf(
                HeartRateRecord.Sample(base.plusSeconds(70), 73),  // 10s from +60 -> drop
                HeartRateRecord.Sample(base.plusSeconds(400), 82)  // keep
            ),
            metadata = candMeta
        )

        // Completely dropped
        val recAllDropped = HeartRateRecord(
            startTime = base.plusSeconds(45),
            startZoneOffset = ZoneOffset.UTC,
            endTime = base.plusSeconds(195),
            endZoneOffset = ZoneOffset.UTC,
            samples = listOf(
                HeartRateRecord.Sample(base.plusSeconds(45), 70),  // 15s from +60 -> drop
                HeartRateRecord.Sample(base.plusSeconds(195), 74)  // 15s from +180 -> drop
            ),
            metadata = candMeta
        )

        val outcome = DuplicateFilter.filterRecords(
            listOf(recMulti, recSingleSurviving, recAllDropped),
            snapshot
        )

        assertEquals(1, outcome.skippedCount)
        assertEquals(2, outcome.trimmedHeartRateRecords)
        assertEquals(5, outcome.droppedHeartRateSamples)
        assertEquals(2, outcome.toInsert.size)

        val firstOut = outcome.toInsert[0] as HeartRateRecord
        assertEquals(listOf(68L, 80L), firstOut.samples.map { it.beatsPerMinute })
        assertEquals(base, firstOut.startTime)
        assertEquals(base.plusSeconds(300), firstOut.endTime)

        val secondOut = outcome.toInsert[1] as HeartRateRecord
        assertEquals(listOf(82L), secondOut.samples.map { it.beatsPerMinute })
        assertEquals(base.plusSeconds(400), secondOut.startTime)
        assertTrue(secondOut.startTime.isBefore(secondOut.endTime))
    }

    @Test
    fun spo2HydrationAndBodyTolerances() {
        val base = Instant.parse("2025-05-15T10:00:00Z")
        val existing = listOf(
            OxygenSaturationRecord(base, ZoneOffset.UTC, Percentage(98.0), shealthMeta),
            HydrationRecord(base, ZoneOffset.UTC, base.plusSeconds(1), ZoneOffset.UTC, Volume.liters(0.25), shealthMeta),
            WeightRecord(base, ZoneOffset.UTC, Mass.kilograms(70.0), shealthMeta),
            HeightRecord(base, ZoneOffset.UTC, Length.meters(1.75), shealthMeta)
        )
        val snapshot = ExistingDataSnapshot.fromRecords(existing, DuplicateCheckScope.ALL_OTHER_APPS, ownPkg)

        val candidates = listOf(
            // SpO2: 60s -> skip, 61s -> keep
            OxygenSaturationRecord(base.plusSeconds(60), ZoneOffset.UTC, Percentage(98.0), candMeta),
            OxygenSaturationRecord(base.plusSeconds(61), ZoneOffset.UTC, Percentage(99.0), candMeta),
            // Hydration: 60s -> skip, 62s -> keep
            HydrationRecord(base.plusSeconds(60), ZoneOffset.UTC, base.plusSeconds(61), ZoneOffset.UTC, Volume.liters(0.25), candMeta),
            HydrationRecord(base.plusSeconds(62), ZoneOffset.UTC, base.plusSeconds(63), ZoneOffset.UTC, Volume.liters(0.30), candMeta),
            // Weight: 300s -> skip, 301s -> keep
            WeightRecord(base.plusSeconds(300), ZoneOffset.UTC, Mass.kilograms(70.1), candMeta),
            WeightRecord(base.plusSeconds(301), ZoneOffset.UTC, Mass.kilograms(70.2), candMeta),
            // Height: 300s -> skip, 301s -> keep
            HeightRecord(base.plusSeconds(300), ZoneOffset.UTC, Length.meters(1.75), candMeta),
            HeightRecord(base.plusSeconds(301), ZoneOffset.UTC, Length.meters(1.76), candMeta)
        )

        val outcome = DuplicateFilter.filterRecords(candidates, snapshot)
        assertEquals(4, outcome.skippedCount)
        assertEquals(4, outcome.toInsert.size)
        assertEquals(base.plusSeconds(61), (outcome.toInsert[0] as OxygenSaturationRecord).time)
        assertEquals(base.plusSeconds(62), (outcome.toInsert[1] as HydrationRecord).startTime)
        assertEquals(base.plusSeconds(301), (outcome.toInsert[2] as WeightRecord).time)
        assertEquals(base.plusSeconds(301), (outcome.toInsert[3] as HeightRecord).time)
    }

    @Test
    fun realExportStepsScaleTest() {
        val zipFile = File(System.getenv("SAMSUNG_HEALTH_EXPORT_ZIP") ?: "/tmp/samsung_health_export.zip")
        Assume.assumeTrue("Real export fixture missing", zipFile.exists())

        val parsed = SamsungHealthZipParser().parse(
            zipFile = zipFile,
            sourceName = zipFile.name,
            options = ParseOptions(
                excludeNonSamsung = true,
                cutoffInstant = Instant.now()
            )
        )

        val stepRecords = parsed.recordsByCategory[MetricCategory.STEPS].orEmpty().filterIsInstance<StepsRecord>()
        Assume.assumeTrue("Expected > 1000 step records", stepRecords.size > 1000)

        val allDays = stepRecords
            .map { LocalDate.ofInstant(it.startTime, parsed.inferredZoneOffset) }
            .distinct()
            .sorted()
        val coveredDays = allDays.take(maxOf(1, allDays.size / 3)).toSet()

        val existingFullDay = coveredDays.map { d ->
            val start = d.atStartOfDay().toInstant(parsed.inferredZoneOffset)
            StepsRecord(start, parsed.inferredZoneOffset, start.plus(1, ChronoUnit.DAYS), parsed.inferredZoneOffset, 5000L, shealthMeta)
        }

        val snapshot = ExistingDataSnapshot.fromRecords(existingFullDay, DuplicateCheckScope.ALL_OTHER_APPS, ownPkg)
        val tStart = System.nanoTime()
        val outcome = DuplicateFilter.filterRecords(stepRecords, snapshot)
        val elapsedMs = (System.nanoTime() - tStart) / 1_000_000L

        assertTrue("Expected fast filtering (< 1000ms), took ${elapsedMs}ms", elapsedMs < 1000L)
        assertTrue("Expected covered day bins to be skipped", outcome.skippedCount > 0)
        assertTrue("Expected uncovered day bins to remain", outcome.toInsert.isNotEmpty())
        assertEquals(stepRecords.size, outcome.skippedCount + outcome.toInsert.size)
    }

    @Test
    fun speedRecordOverlapDeduplication() {
        val base = Instant.parse("2025-07-10T06:00:00Z")
        val existing = listOf(
            SpeedRecord(
                startTime = base,
                startZoneOffset = ZoneOffset.UTC,
                endTime = base.plus(30, ChronoUnit.MINUTES),
                endZoneOffset = ZoneOffset.UTC,
                samples = listOf(
                    SpeedRecord.Sample(base, Velocity.metersPerSecond(2.5)),
                    SpeedRecord.Sample(base.plus(30, ChronoUnit.MINUTES), Velocity.metersPerSecond(2.7))
                ),
                metadata = shealthMeta
            )
        )
        val snapshot = ExistingDataSnapshot.fromRecords(existing, DuplicateCheckScope.ALL_OTHER_APPS, ownPkg)

        val candidates = listOf(
            // Overlapping workout speed (80% overlap) -> skip
            SpeedRecord(
                startTime = base.plus(5, ChronoUnit.MINUTES),
                startZoneOffset = ZoneOffset.UTC,
                endTime = base.plus(30, ChronoUnit.MINUTES),
                endZoneOffset = ZoneOffset.UTC,
                samples = listOf(
                    SpeedRecord.Sample(base.plus(5, ChronoUnit.MINUTES), Velocity.metersPerSecond(2.6)),
                    SpeedRecord.Sample(base.plus(30, ChronoUnit.MINUTES), Velocity.metersPerSecond(2.8))
                ),
                metadata = candMeta
            ),
            // Separate afternoon workout speed -> keep
            SpeedRecord(
                startTime = base.plus(6, ChronoUnit.HOURS),
                startZoneOffset = ZoneOffset.UTC,
                endTime = base.plus(6, ChronoUnit.HOURS).plus(20, ChronoUnit.MINUTES),
                endZoneOffset = ZoneOffset.UTC,
                samples = listOf(
                    SpeedRecord.Sample(base.plus(6, ChronoUnit.HOURS), Velocity.metersPerSecond(1.8)),
                    SpeedRecord.Sample(base.plus(6, ChronoUnit.HOURS).plus(20, ChronoUnit.MINUTES), Velocity.metersPerSecond(2.0))
                ),
                metadata = candMeta
            )
        )

        val outcome = DuplicateFilter.filterRecords(candidates, snapshot)
        assertEquals(1, outcome.skippedCount)
        assertEquals(1, outcome.toInsert.size)
        assertEquals(base.plus(6, ChronoUnit.HOURS), (outcome.toInsert[0] as SpeedRecord).startTime)
    }

    @Test
    fun cadenceDailyDistanceActiveCaloriesAndBmrDeduplication() {
        val offset = ZoneOffset.of("+05:30")
        val day1Midnight = LocalDate.of(2025, 8, 10).atStartOfDay().toInstant(offset)
        val day2Midnight = LocalDate.of(2025, 8, 11).atStartOfDay().toInstant(offset)

        val existing = listOf(
            StepsCadenceRecord(
                startTime = day1Midnight.plus(8, ChronoUnit.HOURS),
                startZoneOffset = offset,
                endTime = day1Midnight.plus(8, ChronoUnit.HOURS).plus(30, ChronoUnit.MINUTES),
                endZoneOffset = offset,
                samples = listOf(StepsCadenceRecord.Sample(day1Midnight.plus(8, ChronoUnit.HOURS), 110.0)),
                metadata = gfitMeta
            ),
            DistanceRecord(
                startTime = day1Midnight,
                startZoneOffset = offset,
                endTime = day2Midnight,
                endZoneOffset = offset,
                distance = Length.meters(4500.0),
                metadata = shealthMeta
            ),
            ActiveCaloriesBurnedRecord(
                startTime = day1Midnight,
                startZoneOffset = offset,
                endTime = day2Midnight,
                endZoneOffset = offset,
                energy = Energy.kilocalories(320.0),
                metadata = gfitMeta
            ),
            // Existing BMR at 23:50 local on day 1 should still conflict with candidate at 12:00 local on day 1
            BasalMetabolicRateRecord(
                time = day2Midnight.minus(10, ChronoUnit.MINUTES),
                zoneOffset = offset,
                basalMetabolicRate = Power.kilocaloriesPerDay(1600.0),
                metadata = gfitMeta
            )
        )
        val snapshot = ExistingDataSnapshot.fromRecords(existing, DuplicateCheckScope.ALL_OTHER_APPS, ownPkg)

        val candidates = listOf(
            // Overlapping cadence -> skip
            StepsCadenceRecord(
                startTime = day1Midnight.plus(8, ChronoUnit.HOURS).plus(5, ChronoUnit.MINUTES),
                startZoneOffset = offset,
                endTime = day1Midnight.plus(8, ChronoUnit.HOURS).plus(30, ChronoUnit.MINUTES),
                endZoneOffset = offset,
                samples = listOf(StepsCadenceRecord.Sample(day1Midnight.plus(8, ChronoUnit.HOURS).plus(5, ChronoUnit.MINUTES), 115.0)),
                metadata = candMeta
            ),
            // Non-overlapping cadence -> keep
            StepsCadenceRecord(
                startTime = day2Midnight.plus(9, ChronoUnit.HOURS),
                startZoneOffset = offset,
                endTime = day2Midnight.plus(9, ChronoUnit.HOURS).plus(20, ChronoUnit.MINUTES),
                endZoneOffset = offset,
                samples = listOf(StepsCadenceRecord.Sample(day2Midnight.plus(9, ChronoUnit.HOURS), 105.0)),
                metadata = candMeta
            ),
            // Day 1 distance bin -> covered by Day 1 full-day -> skip
            DistanceRecord(
                startTime = day1Midnight.plus(10, ChronoUnit.HOURS),
                startZoneOffset = offset,
                endTime = day1Midnight.plus(10, ChronoUnit.HOURS).plus(10, ChronoUnit.MINUTES),
                endZoneOffset = offset,
                distance = Length.meters(450.0),
                metadata = candMeta
            ),
            // Day 2 distance bin -> uncovered -> keep
            DistanceRecord(
                startTime = day2Midnight.plus(10, ChronoUnit.HOURS),
                startZoneOffset = offset,
                endTime = day2Midnight.plus(10, ChronoUnit.HOURS).plus(10, ChronoUnit.MINUTES),
                endZoneOffset = offset,
                distance = Length.meters(500.0),
                metadata = candMeta
            ),
            // Day 1 active calories bin -> covered -> skip
            ActiveCaloriesBurnedRecord(
                startTime = day1Midnight.plus(10, ChronoUnit.HOURS),
                startZoneOffset = offset,
                endTime = day1Midnight.plus(10, ChronoUnit.HOURS).plus(10, ChronoUnit.MINUTES),
                endZoneOffset = offset,
                energy = Energy.kilocalories(22.0),
                metadata = candMeta
            ),
            // Day 2 active calories bin -> keep
            ActiveCaloriesBurnedRecord(
                startTime = day2Midnight.plus(10, ChronoUnit.HOURS),
                startZoneOffset = offset,
                endTime = day2Midnight.plus(10, ChronoUnit.HOURS).plus(10, ChronoUnit.MINUTES),
                endZoneOffset = offset,
                energy = Energy.kilocalories(24.0),
                metadata = candMeta
            ),
            // Day 1 noon BMR -> same local day as 23:50 -> skip
            BasalMetabolicRateRecord(
                time = day1Midnight.plus(12, ChronoUnit.HOURS),
                zoneOffset = offset,
                basalMetabolicRate = Power.kilocaloriesPerDay(1596.0),
                metadata = candMeta
            ),
            // Day 2 noon BMR -> separate local day -> keep
            BasalMetabolicRateRecord(
                time = day2Midnight.plus(12, ChronoUnit.HOURS),
                zoneOffset = offset,
                basalMetabolicRate = Power.kilocaloriesPerDay(1596.0),
                metadata = candMeta
            )
        )

        val outcome = DuplicateFilter.filterRecords(candidates, snapshot)
        assertEquals(4, outcome.skippedCount)
        assertEquals(4, outcome.toInsert.size)
        assertTrue(outcome.toInsert[0] is StepsCadenceRecord)
        assertEquals(day2Midnight.plus(9, ChronoUnit.HOURS), (outcome.toInsert[0] as StepsCadenceRecord).startTime)
        assertTrue(outcome.toInsert[1] is DistanceRecord)
        assertEquals(day2Midnight.plus(10, ChronoUnit.HOURS), (outcome.toInsert[1] as DistanceRecord).startTime)
        assertTrue(outcome.toInsert[2] is ActiveCaloriesBurnedRecord)
        assertEquals(day2Midnight.plus(10, ChronoUnit.HOURS), (outcome.toInsert[2] as ActiveCaloriesBurnedRecord).startTime)
        assertTrue(outcome.toInsert[3] is BasalMetabolicRateRecord)
        assertEquals(day2Midnight.plus(12, ChronoUnit.HOURS), (outcome.toInsert[3] as BasalMetabolicRateRecord).time)
    }
}
