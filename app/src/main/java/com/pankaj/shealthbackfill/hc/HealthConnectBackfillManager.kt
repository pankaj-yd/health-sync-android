package com.pankaj.shealthbackfill.hc

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.permission.HealthPermission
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
import androidx.health.connect.client.records.metadata.DataOrigin
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import com.pankaj.shealthbackfill.model.DuplicateCheckScope
import com.pankaj.shealthbackfill.model.MetricCategory
import com.pankaj.shealthbackfill.model.ParsedExport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import java.time.Instant
import java.time.temporal.ChronoUnit
import kotlin.reflect.KClass

enum class AvailabilityStatus {
    AVAILABLE,
    UPDATE_REQUIRED,
    UNAVAILABLE
}

data class BackfillProgress(
    val currentCategory: String,
    val processedRecords: Int,
    val totalRecords: Int,
    val writtenRecords: Int,
    val failedRecords: Int,
    val skippedPermissionRecords: Int,
    val skippedExistingRecords: Int = 0
)

data class DeleteResult(
    val clearedTypes: Int,
    val skippedPermissionTypes: Int,
    val failedTypes: Int
)

object HealthConnectBackfillManager {

    const val PROVIDER_PACKAGE = "com.google.android.apps.healthdata"

    fun checkAvailability(context: Context): AvailabilityStatus {
        return when (HealthConnectClient.getSdkStatus(context, PROVIDER_PACKAGE)) {
            HealthConnectClient.SDK_AVAILABLE -> AvailabilityStatus.AVAILABLE
            HealthConnectClient.SDK_UNAVAILABLE_PROVIDER_UPDATE_REQUIRED -> AvailabilityStatus.UPDATE_REQUIRED
            else -> AvailabilityStatus.UNAVAILABLE
        }
    }

    fun getOrCreateClient(context: Context): HealthConnectClient =
        HealthConnectClient.getOrCreate(context)

    fun openHealthConnectIntent(context: Context): Intent {
        val hcIntent = Intent(HealthConnectClient.ACTION_HEALTH_CONNECT_SETTINGS)
        if (hcIntent.resolveActivity(context.packageManager) != null) {
            return hcIntent
        }
        val providerIntent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.fromParts("package", PROVIDER_PACKAGE, null)
        }
        return providerIntent
    }

    fun openPlayStoreUpdateIntent(context: Context): Intent {
        val uriString = "market://details?id=$PROVIDER_PACKAGE&url=healthconnect%3A%2F%2Fonboarding"
        return Intent(Intent.ACTION_VIEW).apply {
            setPackage("com.android.vending")
            data = Uri.parse(uriString)
            putExtra("overlay", true)
            putExtra("callerId", context.packageName)
        }
    }

    fun writePermissions(categories: Set<MetricCategory>): Set<String> {
        val perms = LinkedHashSet<String>()
        for (cat in categories) {
            when (cat) {
                MetricCategory.WORKOUTS -> {
                    perms.add(HealthPermission.getWritePermission(ExerciseSessionRecord::class))
                    perms.add(HealthPermission.PERMISSION_WRITE_EXERCISE_ROUTE)
                    perms.add(HealthPermission.getWritePermission(ActiveCaloriesBurnedRecord::class))
                    perms.add(HealthPermission.getWritePermission(DistanceRecord::class))
                    perms.add(HealthPermission.getWritePermission(HeartRateRecord::class))
                    perms.add(HealthPermission.getWritePermission(SpeedRecord::class))
                    perms.add(HealthPermission.getWritePermission(StepsCadenceRecord::class))
                }
                MetricCategory.SLEEP -> {
                    perms.add(HealthPermission.getWritePermission(SleepSessionRecord::class))
                }
                MetricCategory.STEPS -> {
                    perms.add(HealthPermission.getWritePermission(StepsRecord::class))
                    perms.add(HealthPermission.getWritePermission(DistanceRecord::class))
                    perms.add(HealthPermission.getWritePermission(ActiveCaloriesBurnedRecord::class))
                }
                MetricCategory.HEART_RATE -> {
                    perms.add(HealthPermission.getWritePermission(HeartRateRecord::class))
                }
                MetricCategory.SPO2 -> {
                    perms.add(HealthPermission.getWritePermission(OxygenSaturationRecord::class))
                }
                MetricCategory.FLOORS -> {
                    perms.add(HealthPermission.getWritePermission(FloorsClimbedRecord::class))
                }
                MetricCategory.DAILY_CALORIES -> {
                    perms.add(HealthPermission.getWritePermission(TotalCaloriesBurnedRecord::class))
                    perms.add(HealthPermission.getWritePermission(BasalMetabolicRateRecord::class))
                }
                MetricCategory.BODY -> {
                    perms.add(HealthPermission.getWritePermission(WeightRecord::class))
                    perms.add(HealthPermission.getWritePermission(HeightRecord::class))
                }
                MetricCategory.HYDRATION -> {
                    perms.add(HealthPermission.getWritePermission(HydrationRecord::class))
                }
            }
        }
        return perms
    }

    fun requiredPermissions(
        categories: Set<MetricCategory>,
        duplicateCheckScope: DuplicateCheckScope = DuplicateCheckScope.ALL_OTHER_APPS
    ): Set<String> {
        val perms = LinkedHashSet<String>(writePermissions(categories))
        if (duplicateCheckScope != DuplicateCheckScope.OFF && categories.isNotEmpty()) {
            perms.add(HealthPermission.PERMISSION_READ_HEALTH_DATA_HISTORY)
            for (klass in recordClassesFor(categories)) {
                perms.add(HealthPermission.getReadPermission(klass))
            }
        }
        return perms
    }

    fun allWritePermissions(): Set<String> =
        requiredPermissions(MetricCategory.entries.toSet(), DuplicateCheckScope.OFF)

    fun recordClassesFor(categories: Set<MetricCategory>): List<KClass<out Record>> {
        val classes = LinkedHashSet<KClass<out Record>>()
        for (cat in categories) {
            when (cat) {
                MetricCategory.WORKOUTS -> {
                    classes.add(ExerciseSessionRecord::class)
                    classes.add(ActiveCaloriesBurnedRecord::class)
                    classes.add(DistanceRecord::class)
                    classes.add(HeartRateRecord::class)
                    classes.add(SpeedRecord::class)
                    classes.add(StepsCadenceRecord::class)
                }
                MetricCategory.SLEEP -> classes.add(SleepSessionRecord::class)
                MetricCategory.STEPS -> {
                    classes.add(StepsRecord::class)
                    classes.add(DistanceRecord::class)
                    classes.add(ActiveCaloriesBurnedRecord::class)
                }
                MetricCategory.HEART_RATE -> classes.add(HeartRateRecord::class)
                MetricCategory.SPO2 -> classes.add(OxygenSaturationRecord::class)
                MetricCategory.FLOORS -> classes.add(FloorsClimbedRecord::class)
                MetricCategory.DAILY_CALORIES -> {
                    classes.add(TotalCaloriesBurnedRecord::class)
                    classes.add(BasalMetabolicRateRecord::class)
                }
                MetricCategory.BODY -> {
                    classes.add(WeightRecord::class)
                    classes.add(HeightRecord::class)
                }
                MetricCategory.HYDRATION -> classes.add(HydrationRecord::class)
            }
        }
        return classes.toList()
    }

    fun allRecordClasses(): List<KClass<out Record>> =
        recordClassesFor(MetricCategory.entries.toSet())

    private fun permissionForRecord(record: Record): String =
        HealthPermission.getWritePermission(record::class)

    private fun batchSizeFor(record: Record): Int = when (record) {
        is ExerciseSessionRecord,
        is SleepSessionRecord,
        is HeartRateRecord,
        is SpeedRecord,
        is StepsCadenceRecord -> 50
        else -> 200
    }

    suspend fun insertBackfill(
        client: HealthConnectClient,
        parsed: ParsedExport,
        selectedCategories: Set<MetricCategory>,
        ownPackageName: String,
        duplicateCheckScope: DuplicateCheckScope = DuplicateCheckScope.ALL_OTHER_APPS,
        onProgress: (BackfillProgress) -> Unit,
        onLog: (String) -> Unit
    ): BackfillProgress {
        val granted = client.permissionController.getGrantedPermissions()
        val canWriteRoute = granted.contains(HealthPermission.PERMISSION_WRITE_EXERCISE_ROUTE)
        val canReadHistory = granted.contains(HealthPermission.PERMISSION_READ_HEALTH_DATA_HISTORY)

        val orderedRecords = ArrayList<Pair<MetricCategory, List<Record>>>()
        var totalRecords = 0
        for (cat in MetricCategory.entries) {
            if (cat !in selectedCategories) continue
            val list = parsed.recordsByCategory[cat].orEmpty()
            if (list.isNotEmpty()) {
                orderedRecords.add(cat to list)
                totalRecords += list.size
            }
        }

        if (!canWriteRoute && selectedCategories.contains(MetricCategory.WORKOUTS)) {
            onLog("Note: Exercise Route permission not granted; GPS routes will be omitted from workouts.")
        }

        var loggedHistoryNote = false
        if (duplicateCheckScope != DuplicateCheckScope.OFF && !canReadHistory) {
            onLog("Past health data permission not granted; duplicate checks cover only the last 29 days.")
            loggedHistoryNote = true
        }

        var processed = 0
        var written = 0
        var failed = 0
        var skippedPerm = 0
        var skippedExisting = 0

        for ((category, rawRecords) in orderedRecords) {
            val groupedByClass = rawRecords.groupBy { it::class }
            for ((kClass, classRecords) in groupedByClass) {
                val sample = classRecords.first()
                val reqPerm = permissionForRecord(sample)
                if (reqPerm !in granted) {
                    skippedPerm += classRecords.size
                    processed += classRecords.size
                    onLog("Skipped ${classRecords.size} ${sample::class.simpleName} records (write permission not granted).")
                    onProgress(
                        BackfillProgress(
                            currentCategory = category.label,
                            processedRecords = processed,
                            totalRecords = totalRecords,
                            writtenRecords = written,
                            failedRecords = failed,
                            skippedPermissionRecords = skippedPerm,
                            skippedExistingRecords = skippedExisting
                        )
                    )
                    continue
                }

                val filteredRecords = if (duplicateCheckScope != DuplicateCheckScope.OFF) {
                    val readPerm = HealthPermission.getReadPermission(kClass)
                    if (readPerm !in granted) {
                        onLog("Read permission for ${kClass.simpleName} not granted; inserting without duplicate check.")
                        classRecords
                    } else {
                        val snapshot = readExistingSnapshot(
                            client = client,
                            recordType = kClass,
                            candidates = classRecords,
                            ownPackageName = ownPackageName,
                            duplicateCheckScope = duplicateCheckScope,
                            canReadHistory = canReadHistory,
                            onHistoryClamped = {
                                if (!loggedHistoryNote) {
                                    onLog("Past health data permission not granted; checking duplicates only in the last 29 days.")
                                    loggedHistoryNote = true
                                }
                            },
                            onLog = onLog
                        )
                        val outcome = DuplicateFilter.filterRecords(classRecords, snapshot)
                        if (outcome.skippedCount > 0 || outcome.trimmedHeartRateRecords > 0) {
                            skippedExisting += outcome.skippedCount
                            processed += outcome.skippedCount
                            val details = buildString {
                                if (outcome.skippedCount > 0) {
                                    append("Skipped ${outcome.skippedCount} existing ${kClass.simpleName} records")
                                }
                                if (outcome.trimmedHeartRateRecords > 0) {
                                    if (isNotEmpty()) append("; ")
                                    append("trimmed ${outcome.trimmedHeartRateRecords} HeartRateRecord(s) (-${outcome.droppedHeartRateSamples} existing samples)")
                                }
                            }
                            if (details.isNotEmpty()) onLog(details)
                        }
                        if (outcome.toInsert.isEmpty()) {
                            onProgress(
                                BackfillProgress(
                                    currentCategory = category.label,
                                    processedRecords = processed,
                                    totalRecords = totalRecords,
                                    writtenRecords = written,
                                    failedRecords = failed,
                                    skippedPermissionRecords = skippedPerm,
                                    skippedExistingRecords = skippedExisting
                                )
                            )
                            continue
                        }
                        outcome.toInsert
                    }
                } else {
                    classRecords
                }

                val prepared = if (sample is ExerciseSessionRecord && !canWriteRoute) {
                    filteredRecords.map { rec ->
                        val ex = rec as ExerciseSessionRecord
                        ExerciseSessionRecord(
                            startTime = ex.startTime,
                            startZoneOffset = ex.startZoneOffset,
                            endTime = ex.endTime,
                            endZoneOffset = ex.endZoneOffset,
                            metadata = ex.metadata,
                            exerciseType = ex.exerciseType,
                            title = ex.title,
                            notes = ex.notes,
                            exerciseRoute = null
                        )
                    }
                } else {
                    filteredRecords
                }

                val batchSize = batchSizeFor(sample)
                val chunks = prepared.chunked(batchSize)
                for (chunk in chunks) {
                    val result = insertChunkWithRetry(client, chunk, onLog)
                    written += result.first
                    failed += result.second
                    processed += chunk.size
                    onProgress(
                        BackfillProgress(
                            currentCategory = category.label,
                            processedRecords = processed,
                            totalRecords = totalRecords,
                            writtenRecords = written,
                            failedRecords = failed,
                            skippedPermissionRecords = skippedPerm,
                            skippedExistingRecords = skippedExisting
                        )
                    )
                    delay(150L)
                }
            }
            onLog("Finished ${category.label} (${rawRecords.size} records processed).")
        }

        return BackfillProgress(
            currentCategory = "Completed",
            processedRecords = processed,
            totalRecords = totalRecords,
            writtenRecords = written,
            failedRecords = failed,
            skippedPermissionRecords = skippedPerm,
            skippedExistingRecords = skippedExisting
        )
    }

    private suspend fun <T : Record> readExistingSnapshot(
        client: HealthConnectClient,
        recordType: KClass<T>,
        candidates: List<Record>,
        ownPackageName: String,
        duplicateCheckScope: DuplicateCheckScope,
        canReadHistory: Boolean,
        onHistoryClamped: () -> Unit,
        onLog: (String) -> Unit
    ): ExistingDataSnapshot {
        val bounds = timeRangeForRecords(candidates) ?: return ExistingDataSnapshot.EMPTY
        val paddedStart = maxOf(Instant.EPOCH, bounds.first.minus(1, ChronoUnit.DAYS))
        val paddedEnd = bounds.second.plus(1, ChronoUnit.DAYS)

        val queryStart = if (!canReadHistory) {
            val historyLimit = Instant.now().minus(29, ChronoUnit.DAYS)
            if (paddedStart.isBefore(historyLimit)) {
                onHistoryClamped()
                historyLimit
            } else {
                paddedStart
            }
        } else {
            paddedStart
        }

        if (!queryStart.isBefore(paddedEnd)) {
            return ExistingDataSnapshot.EMPTY
        }

        val builder = ExistingDataSnapshot.Builder(duplicateCheckScope, ownPackageName)
        val originFilter = if (duplicateCheckScope == DuplicateCheckScope.SAMSUNG_HEALTH_ONLY) {
            setOf(DataOrigin(DuplicateFilter.SAMSUNG_HEALTH_PACKAGE))
        } else {
            emptySet()
        }

        return try {
            var pageToken: String? = null
            do {
                val response = client.readRecords(
                    ReadRecordsRequest(
                        recordType = recordType,
                        timeRangeFilter = TimeRangeFilter.between(queryStart, paddedEnd),
                        dataOriginFilter = originFilter,
                        pageSize = 1000,
                        pageToken = pageToken
                    )
                )
                builder.addAll(response.records)
                pageToken = response.pageToken
            } while (pageToken != null)
            builder.build()
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            onLog("Could not read existing ${recordType.simpleName} for duplicate check (${t.javaClass.simpleName}: ${t.message}); inserting all.")
            ExistingDataSnapshot.EMPTY
        }
    }

    private fun timeRangeForRecords(records: List<Record>): Pair<Instant, Instant>? {
        var minInstant: Instant? = null
        var maxInstant: Instant? = null
        for (rec in records) {
            val pair: Pair<Instant, Instant>? = when (rec) {
                is ExerciseSessionRecord -> rec.startTime to rec.endTime
                is SleepSessionRecord -> rec.startTime to rec.endTime
                is StepsRecord -> rec.startTime to rec.endTime
                is ActiveCaloriesBurnedRecord -> rec.startTime to rec.endTime
                is TotalCaloriesBurnedRecord -> rec.startTime to rec.endTime
                is DistanceRecord -> rec.startTime to rec.endTime
                is SpeedRecord -> rec.startTime to rec.endTime
                is StepsCadenceRecord -> rec.startTime to rec.endTime
                is FloorsClimbedRecord -> rec.startTime to rec.endTime
                is HeartRateRecord -> rec.startTime to rec.endTime
                is HydrationRecord -> rec.startTime to rec.endTime
                is OxygenSaturationRecord -> rec.time to rec.time
                is WeightRecord -> rec.time to rec.time
                is HeightRecord -> rec.time to rec.time
                is BasalMetabolicRateRecord -> rec.time to rec.time
                else -> null
            }
            if (pair != null) {
                if (minInstant == null || pair.first.isBefore(minInstant)) minInstant = pair.first
                if (maxInstant == null || pair.second.isAfter(maxInstant)) maxInstant = pair.second
            }
        }
        return if (minInstant != null && maxInstant != null) {
            minInstant to maxInstant
        } else {
            null
        }
    }

    private suspend fun insertChunkWithRetry(
        client: HealthConnectClient,
        chunk: List<Record>,
        onLog: (String) -> Unit
    ): Pair<Int, Int> {
        val backoffMs = longArrayOf(1000L, 2000L, 4000L, 8000L)
        var lastError: Throwable? = null
        for (attempt in 0..backoffMs.size) {
            try {
                client.insertRecords(chunk)
                return chunk.size to 0
            } catch (ce: CancellationException) {
                throw ce
            } catch (iae: IllegalArgumentException) {
                lastError = iae
                break
            } catch (se: SecurityException) {
                onLog("SecurityException inserting ${chunk.first()::class.simpleName}: ${se.message}")
                return 0 to chunk.size
            } catch (t: Throwable) {
                lastError = t
                if (attempt < backoffMs.size) {
                    onLog("Transient write error (${t.javaClass.simpleName}), retrying in ${backoffMs[attempt]}ms...")
                    delay(backoffMs[attempt])
                }
            }
        }

        if (chunk.size == 1) {
            onLog("Failed record ${chunk.first()::class.simpleName}: ${lastError?.message}")
            return 0 to 1
        }

        onLog("Batch of ${chunk.size} failed (${lastError?.message}); falling back to per-record insert...")
        var ok = 0
        var err = 0
        for (rec in chunk) {
            try {
                client.insertRecords(listOf(rec))
                ok++
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                err++
                onLog("Skipped 1 ${rec::class.simpleName}: ${t.message}")
            }
            delay(30L)
        }
        return ok to err
    }

    suspend fun deleteOwnImportedData(
        client: HealthConnectClient,
        categories: Set<MetricCategory> = MetricCategory.entries.toSet(),
        onLog: (String) -> Unit
    ): DeleteResult {
        val granted = client.permissionController.getGrantedPermissions()
        val filter = TimeRangeFilter.between(Instant.EPOCH, Instant.now().plusSeconds(86_400L))
        var clearedTypes = 0
        var skippedPermissionTypes = 0
        var failedTypes = 0
        for (klass in recordClassesFor(categories)) {
            val writePerm = HealthPermission.getWritePermission(klass)
            if (writePerm !in granted) {
                skippedPermissionTypes++
                onLog("Skipped ${klass.simpleName} delete (write permission not granted).")
                continue
            }
            try {
                client.deleteRecords(
                    recordType = klass,
                    timeRangeFilter = filter
                )
                clearedTypes++
                onLog("Cleared Health Sync ${klass.simpleName} records from Health Connect.")
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                failedTypes++
                onLog("Could not clear ${klass.simpleName}: ${t.message}")
            }
        }
        return DeleteResult(
            clearedTypes = clearedTypes,
            skippedPermissionTypes = skippedPermissionTypes,
            failedTypes = failedTypes
        )
    }
}
