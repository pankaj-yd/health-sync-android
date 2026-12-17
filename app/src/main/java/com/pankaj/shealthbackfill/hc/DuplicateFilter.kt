package com.pankaj.shealthbackfill.hc

import androidx.health.connect.client.records.ActiveCaloriesBurnedRecord
import androidx.health.connect.client.records.BasalMetabolicRateRecord
import androidx.health.connect.client.records.DistanceRecord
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
import com.pankaj.shealthbackfill.model.DuplicateCheckScope
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.reflect.KClass

data class TimeInterval(
    val startMs: Long,
    val endMs: Long
) : Comparable<TimeInterval> {
    override fun compareTo(other: TimeInterval): Int {
        val c = startMs.compareTo(other.startMs)
        return if (c != 0) c else endMs.compareTo(other.endMs)
    }
}

private class IntervalNode(
    val startMs: Long,
    val endMs: Long,
    val maxEndMs: Long,
    val left: IntervalNode?,
    val right: IntervalNode?
)

class IntervalIndex private constructor(
    private val root: IntervalNode?
) {
    val isEmpty: Boolean
        get() = root == null

    /**
     * Traverses intervals intersecting [queryStartMs, queryEndMs] in sorted startMs order.
     * Stops immediately and returns true if [visitor] returns true.
     */
    fun anyIntersecting(
        queryStartMs: Long,
        queryEndMs: Long,
        visitor: (TimeInterval) -> Boolean
    ): Boolean = visit(root, queryStartMs, queryEndMs, visitor)

    fun isHalfCovered(candStartMs: Long, candEndMs: Long): Boolean {
        if (isEmpty) return false
        val candDuration = candEndMs - candStartMs
        if (candDuration <= 0L) {
            return anyIntersecting(candStartMs, candEndMs) { existing ->
                existing.startMs <= candStartMs && existing.endMs >= candEndMs
            }
        }
        var coveredMs = 0L
        var mergedEnd = candStartMs
        return anyIntersecting(candStartMs, candEndMs) { existing ->
            val clampedStart = max(candStartMs, existing.startMs)
            val clampedEnd = min(candEndMs, existing.endMs)
            if (clampedEnd > mergedEnd) {
                coveredMs += clampedEnd - max(clampedStart, mergedEnd)
                mergedEnd = clampedEnd
                if (coveredMs * 2L >= candDuration) {
                    return@anyIntersecting true
                }
            }
            false
        }
    }

    private fun visit(
        node: IntervalNode?,
        queryStartMs: Long,
        queryEndMs: Long,
        visitor: (TimeInterval) -> Boolean
    ): Boolean {
        if (node == null || node.maxEndMs < queryStartMs) return false
        if (node.left != null && node.left.maxEndMs >= queryStartMs) {
            if (visit(node.left, queryStartMs, queryEndMs, visitor)) return true
        }
        if (node.startMs > queryEndMs) return false
        if (node.endMs >= queryStartMs) {
            if (visitor(TimeInterval(node.startMs, node.endMs))) return true
        }
        return visit(node.right, queryStartMs, queryEndMs, visitor)
    }

    companion object {
        fun from(intervals: List<TimeInterval>): IntervalIndex {
            if (intervals.isEmpty()) return IntervalIndex(null)
            val sorted = intervals.sorted()
            return IntervalIndex(build(sorted, 0, sorted.lastIndex))
        }

        private fun build(sorted: List<TimeInterval>, lo: Int, hi: Int): IntervalNode? {
            if (lo > hi) return null
            val mid = (lo + hi) ushr 1
            val item = sorted[mid]
            val left = build(sorted, lo, mid - 1)
            val right = build(sorted, mid + 1, hi)
            var maxEnd = item.endMs
            if (left != null && left.maxEndMs > maxEnd) maxEnd = left.maxEndMs
            if (right != null && right.maxEndMs > maxEnd) maxEnd = right.maxEndMs
            return IntervalNode(
                startMs = item.startMs,
                endMs = item.endMs,
                maxEndMs = maxEnd,
                left = left,
                right = right
            )
        }
    }
}

class ExistingDataSnapshot private constructor(
    private val intervalsByClass: Map<KClass<out Record>, IntervalIndex>,
    private val heartRateSampleTimesMs: LongArray
) {
    fun intervalsFor(kClass: KClass<out Record>): IntervalIndex? = intervalsByClass[kClass]

    fun hasHeartRateSampleNear(sampleTimeMs: Long, toleranceMs: Long): Boolean {
        val arr = heartRateSampleTimesMs
        if (arr.isEmpty()) return false
        val pos = arr.binarySearch(sampleTimeMs)
        if (pos >= 0) return true
        val ins = -pos - 1
        if (ins > 0 && sampleTimeMs - arr[ins - 1] <= toleranceMs) return true
        if (ins < arr.size && arr[ins] - sampleTimeMs <= toleranceMs) return true
        return false
    }

    class Builder(
        private val scope: DuplicateCheckScope,
        private val ownPackageName: String
    ) {
        private val rawIntervals = HashMap<KClass<out Record>, MutableList<TimeInterval>>()
        private val hrSamples = ArrayList<Long>()

        fun addAll(records: Iterable<Record>): Builder {
            if (scope == DuplicateCheckScope.OFF) return this
            for (rec in records) {
                add(rec)
            }
            return this
        }

        fun add(record: Record) {
            if (scope == DuplicateCheckScope.OFF) return
            val originPkg = record.metadata.dataOrigin.packageName
            when (scope) {
                DuplicateCheckScope.ALL_OTHER_APPS -> {
                    if (originPkg == ownPackageName) return
                }
                DuplicateCheckScope.SAMSUNG_HEALTH_ONLY -> {
                    if (originPkg != DuplicateFilter.SAMSUNG_HEALTH_PACKAGE) return
                }
                DuplicateCheckScope.OFF -> return
            }

            when (record) {
                is ExerciseSessionRecord -> addInterval(
                    ExerciseSessionRecord::class,
                    record.startTime.toEpochMilli(),
                    record.endTime.toEpochMilli()
                )
                is SleepSessionRecord -> addInterval(
                    SleepSessionRecord::class,
                    record.startTime.toEpochMilli(),
                    record.endTime.toEpochMilli()
                )
                is StepsRecord -> addInterval(
                    StepsRecord::class,
                    record.startTime.toEpochMilli(),
                    record.endTime.toEpochMilli()
                )
                is ActiveCaloriesBurnedRecord -> addInterval(
                    ActiveCaloriesBurnedRecord::class,
                    record.startTime.toEpochMilli(),
                    record.endTime.toEpochMilli()
                )
                is TotalCaloriesBurnedRecord -> addInterval(
                    TotalCaloriesBurnedRecord::class,
                    record.startTime.toEpochMilli(),
                    record.endTime.toEpochMilli()
                )
                is DistanceRecord -> addInterval(
                    DistanceRecord::class,
                    record.startTime.toEpochMilli(),
                    record.endTime.toEpochMilli()
                )
                is SpeedRecord -> addInterval(
                    SpeedRecord::class,
                    record.startTime.toEpochMilli(),
                    record.endTime.toEpochMilli()
                )
                is FloorsClimbedRecord -> addInterval(
                    FloorsClimbedRecord::class,
                    record.startTime.toEpochMilli(),
                    record.endTime.toEpochMilli()
                )
                is HydrationRecord -> addInterval(
                    HydrationRecord::class,
                    record.startTime.toEpochMilli(),
                    record.endTime.toEpochMilli()
                )
                is OxygenSaturationRecord -> {
                    val t = record.time.toEpochMilli()
                    addInterval(OxygenSaturationRecord::class, t, t)
                }
                is WeightRecord -> {
                    val t = record.time.toEpochMilli()
                    addInterval(WeightRecord::class, t, t)
                }
                is HeightRecord -> {
                    val t = record.time.toEpochMilli()
                    addInterval(HeightRecord::class, t, t)
                }
                is StepsCadenceRecord -> addInterval(
                    StepsCadenceRecord::class,
                    record.startTime.toEpochMilli(),
                    record.endTime.toEpochMilli()
                )
                is BasalMetabolicRateRecord -> {
                    val t = record.time.toEpochMilli()
                    addInterval(BasalMetabolicRateRecord::class, t, t)
                }
                is HeartRateRecord -> {
                    for (sample in record.samples) {
                        hrSamples.add(sample.time.toEpochMilli())
                    }
                }
            }
        }

        private fun addInterval(kClass: KClass<out Record>, startMs: Long, endMs: Long) {
            val s = min(startMs, endMs)
            val e = max(startMs, endMs)
            rawIntervals.getOrPut(kClass) { ArrayList() }.add(TimeInterval(s, e))
        }

        fun build(): ExistingDataSnapshot {
            val indices = HashMap<KClass<out Record>, IntervalIndex>(rawIntervals.size)
            for ((kClass, list) in rawIntervals) {
                indices[kClass] = IntervalIndex.from(list)
            }
            val hrArr = hrSamples.toLongArray()
            hrArr.sort()
            return ExistingDataSnapshot(indices, hrArr)
        }
    }

    companion object {
        val EMPTY = ExistingDataSnapshot(emptyMap(), LongArray(0))

        fun fromRecords(
            records: Iterable<Record>,
            scope: DuplicateCheckScope = DuplicateCheckScope.ALL_OTHER_APPS,
            ownPackageName: String = ""
        ): ExistingDataSnapshot {
            if (scope == DuplicateCheckScope.OFF) return EMPTY
            return Builder(scope, ownPackageName).addAll(records).build()
        }
    }
}

data class FilterOutcome(
    val toInsert: List<Record>,
    val skippedCount: Int,
    val trimmedHeartRateRecords: Int = 0,
    val droppedHeartRateSamples: Int = 0
)

object DuplicateFilter {
    const val SAMSUNG_HEALTH_PACKAGE = "com.sec.android.app.shealth"
    const val SESSION_START_TOLERANCE_MS = 120_000L
    const val HEART_RATE_SAMPLE_TOLERANCE_MS = 30_000L
    const val SPO2_HYDRATION_TOLERANCE_MS = 60_000L
    const val BODY_TOLERANCE_MS = 300_000L

    fun filterRecords(
        candidates: List<Record>,
        snapshot: ExistingDataSnapshot
    ): FilterOutcome {
        if (candidates.isEmpty()) {
            return FilterOutcome(emptyList(), skippedCount = 0)
        }

        val toInsert = ArrayList<Record>(candidates.size)
        var skipped = 0
        var trimmedHr = 0
        var droppedHrSamples = 0

        for (candidate in candidates) {
            when (candidate) {
                is ExerciseSessionRecord -> {
                    val idx = snapshot.intervalsFor(ExerciseSessionRecord::class)
                    if (isSessionDuplicate(
                            candidate.startTime.toEpochMilli(),
                            candidate.endTime.toEpochMilli(),
                            idx
                        )
                    ) {
                        skipped++
                    } else {
                        toInsert.add(candidate)
                    }
                }
                is SleepSessionRecord -> {
                    val idx = snapshot.intervalsFor(SleepSessionRecord::class)
                    if (isSessionDuplicate(
                            candidate.startTime.toEpochMilli(),
                            candidate.endTime.toEpochMilli(),
                            idx
                        )
                    ) {
                        skipped++
                    } else {
                        toInsert.add(candidate)
                    }
                }
                is StepsRecord -> {
                    val idx = snapshot.intervalsFor(StepsRecord::class)
                    if (isQuantitativeIntervalDuplicate(
                            candidate.startTime.toEpochMilli(),
                            candidate.endTime.toEpochMilli(),
                            idx
                        )
                    ) {
                        skipped++
                    } else {
                        toInsert.add(candidate)
                    }
                }
                is ActiveCaloriesBurnedRecord -> {
                    val idx = snapshot.intervalsFor(ActiveCaloriesBurnedRecord::class)
                    if (isQuantitativeIntervalDuplicate(
                            candidate.startTime.toEpochMilli(),
                            candidate.endTime.toEpochMilli(),
                            idx
                        )
                    ) {
                        skipped++
                    } else {
                        toInsert.add(candidate)
                    }
                }
                is TotalCaloriesBurnedRecord -> {
                    val idx = snapshot.intervalsFor(TotalCaloriesBurnedRecord::class)
                    if (isQuantitativeIntervalDuplicate(
                            candidate.startTime.toEpochMilli(),
                            candidate.endTime.toEpochMilli(),
                            idx
                        )
                    ) {
                        skipped++
                    } else {
                        toInsert.add(candidate)
                    }
                }
                is DistanceRecord -> {
                    val idx = snapshot.intervalsFor(DistanceRecord::class)
                    if (isQuantitativeIntervalDuplicate(
                            candidate.startTime.toEpochMilli(),
                            candidate.endTime.toEpochMilli(),
                            idx
                        )
                    ) {
                        skipped++
                    } else {
                        toInsert.add(candidate)
                    }
                }
                is SpeedRecord -> {
                    val idx = snapshot.intervalsFor(SpeedRecord::class)
                    if (isQuantitativeIntervalDuplicate(
                            candidate.startTime.toEpochMilli(),
                            candidate.endTime.toEpochMilli(),
                            idx
                        )
                    ) {
                        skipped++
                    } else {
                        toInsert.add(candidate)
                    }
                }
                is FloorsClimbedRecord -> {
                    val idx = snapshot.intervalsFor(FloorsClimbedRecord::class)
                    if (isQuantitativeIntervalDuplicate(
                            candidate.startTime.toEpochMilli(),
                            candidate.endTime.toEpochMilli(),
                            idx
                        )
                    ) {
                        skipped++
                    } else {
                        toInsert.add(candidate)
                    }
                }
                is HydrationRecord -> {
                    val idx = snapshot.intervalsFor(HydrationRecord::class)
                    if (hasNearbyInterval(
                            candidate.startTime.toEpochMilli(),
                            candidate.endTime.toEpochMilli(),
                            SPO2_HYDRATION_TOLERANCE_MS,
                            idx
                        )
                    ) {
                        skipped++
                    } else {
                        toInsert.add(candidate)
                    }
                }
                is OxygenSaturationRecord -> {
                    val t = candidate.time.toEpochMilli()
                    val idx = snapshot.intervalsFor(OxygenSaturationRecord::class)
                    if (hasNearbyInterval(t, t, SPO2_HYDRATION_TOLERANCE_MS, idx)) {
                        skipped++
                    } else {
                        toInsert.add(candidate)
                    }
                }
                is WeightRecord -> {
                    val t = candidate.time.toEpochMilli()
                    val idx = snapshot.intervalsFor(WeightRecord::class)
                    if (hasNearbyInterval(t, t, BODY_TOLERANCE_MS, idx)) {
                        skipped++
                    } else {
                        toInsert.add(candidate)
                    }
                }
                is HeightRecord -> {
                    val t = candidate.time.toEpochMilli()
                    val idx = snapshot.intervalsFor(HeightRecord::class)
                    if (hasNearbyInterval(t, t, BODY_TOLERANCE_MS, idx)) {
                        skipped++
                    } else {
                        toInsert.add(candidate)
                    }
                }
                is StepsCadenceRecord -> {
                    val idx = snapshot.intervalsFor(StepsCadenceRecord::class)
                    if (isQuantitativeIntervalDuplicate(
                            candidate.startTime.toEpochMilli(),
                            candidate.endTime.toEpochMilli(),
                            idx
                        )
                    ) {
                        skipped++
                    } else {
                        toInsert.add(candidate)
                    }
                }
                is BasalMetabolicRateRecord -> {
                    val idx = snapshot.intervalsFor(BasalMetabolicRateRecord::class)
                    val zone = candidate.zoneOffset ?: ZoneOffset.UTC
                    val localDate = LocalDate.ofInstant(candidate.time, zone)
                    val dayStartMs = localDate.atStartOfDay().toInstant(zone).toEpochMilli()
                    val dayEndMs = localDate.plusDays(1).atStartOfDay().toInstant(zone).toEpochMilli() - 1L
                    if (idx != null && !idx.isEmpty && idx.anyIntersecting(dayStartMs, dayEndMs) { true }) {
                        skipped++
                    } else {
                        toInsert.add(candidate)
                    }
                }
                is HeartRateRecord -> {
                    val kept = candidate.samples.filter { sample ->
                        !snapshot.hasHeartRateSampleNear(
                            sample.time.toEpochMilli(),
                            HEART_RATE_SAMPLE_TOLERANCE_MS
                        )
                    }
                    val dropped = candidate.samples.size - kept.size
                    droppedHrSamples += dropped
                    when {
                        kept.isEmpty() -> skipped++
                        kept.size == candidate.samples.size -> toInsert.add(candidate)
                        else -> {
                            trimmedHr++
                            val minTime = kept.minOf { it.time }
                            val maxTime = kept.maxOf { it.time }
                            val newEnd = if (maxTime.isAfter(minTime)) maxTime else minTime.plusSeconds(1)
                            toInsert.add(
                                HeartRateRecord(
                                    startTime = minTime,
                                    startZoneOffset = candidate.startZoneOffset,
                                    endTime = newEnd,
                                    endZoneOffset = candidate.endZoneOffset,
                                    samples = kept,
                                    metadata = candidate.metadata
                                )
                            )
                        }
                    }
                }
                else -> toInsert.add(candidate)
            }
        }

        return FilterOutcome(
            toInsert = toInsert,
            skippedCount = skipped,
            trimmedHeartRateRecords = trimmedHr,
            droppedHeartRateSamples = droppedHrSamples
        )
    }

    private fun isSessionDuplicate(
        candStartMs: Long,
        candEndMs: Long,
        index: IntervalIndex?
    ): Boolean {
        if (index == null || index.isEmpty) return false
        val candDuration = max(0L, candEndMs - candStartMs)
        val queryStart = candStartMs - SESSION_START_TOLERANCE_MS
        val queryEnd = max(candEndMs, candStartMs + SESSION_START_TOLERANCE_MS)
        return index.anyIntersecting(queryStart, queryEnd) { existing ->
            if (abs(existing.startMs - candStartMs) <= SESSION_START_TOLERANCE_MS) {
                return@anyIntersecting true
            }
            val overlap = min(candEndMs, existing.endMs) - max(candStartMs, existing.startMs)
            val existingDuration = max(0L, existing.endMs - existing.startMs)
            val shorter = min(candDuration, existingDuration)
            if (shorter <= 0L) {
                candDuration == 0L && existingDuration == 0L && candStartMs == existing.startMs
            } else {
                overlap > 0L && overlap * 2L >= shorter
            }
        }
    }

    private fun isQuantitativeIntervalDuplicate(
        candStartMs: Long,
        candEndMs: Long,
        index: IntervalIndex?
    ): Boolean = index?.isHalfCovered(candStartMs, candEndMs) == true

    private fun hasNearbyInterval(
        candStartMs: Long,
        candEndMs: Long,
        toleranceMs: Long,
        index: IntervalIndex?
    ): Boolean {
        if (index == null || index.isEmpty) return false
        return index.anyIntersecting(candStartMs - toleranceMs, candEndMs + toleranceMs) {
            true
        }
    }
}
