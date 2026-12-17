package com.pankaj.shealthbackfill.parser

import androidx.health.connect.client.records.ActiveCaloriesBurnedRecord
import androidx.health.connect.client.records.BasalMetabolicRateRecord
import androidx.health.connect.client.records.DistanceRecord
import androidx.health.connect.client.records.ExerciseRoute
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
import androidx.health.connect.client.records.metadata.Device
import androidx.health.connect.client.records.metadata.Metadata
import androidx.health.connect.client.units.Energy
import androidx.health.connect.client.units.Length
import androidx.health.connect.client.units.Mass
import androidx.health.connect.client.units.Percentage
import androidx.health.connect.client.units.Power
import androidx.health.connect.client.units.Velocity
import androidx.health.connect.client.units.Volume
import com.google.gson.JsonElement
import com.google.gson.JsonParser
import com.pankaj.shealthbackfill.hc.IntervalIndex
import com.pankaj.shealthbackfill.hc.TimeInterval
import com.pankaj.shealthbackfill.model.CategorySummary
import com.pankaj.shealthbackfill.model.MetricCategory
import com.pankaj.shealthbackfill.model.ParseOptions
import com.pankaj.shealthbackfill.model.ParsedExport
import java.io.File
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.ZoneOffset
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import kotlin.math.roundToLong

class SamsungHealthZipParser {

    fun parse(
        zipFile: File,
        sourceName: String = zipFile.name,
        options: ParseOptions = ParseOptions()
    ): ParsedExport {
        ZipFile(zipFile).use { zip ->
            val allEntries = zip.entries().asSequence().filter { !it.isDirectory }.toList()
            val byBaseName = HashMap<String, ZipEntry>(allEntries.size)
            val csvByBaseName = HashMap<String, ZipEntry>()
            for (entry in allEntries) {
                val base = entry.name.substringAfterLast('/')
                byBaseName.putIfAbsent(base, entry)
                if (base.endsWith(".csv", ignoreCase = true)) {
                    csvByBaseName.putIfAbsent(base, entry)
                }
            }

            fun findCsv(pattern: Regex): ZipEntry? =
                csvByBaseName.entries.firstOrNull { pattern.containsMatchIn(it.key) }?.value

            fun readCsv(pattern: Regex): List<CsvRow> {
                val entry = findCsv(pattern) ?: return emptyList()
                return zip.getInputStream(entry).use { SamsungCsvReader.read(it) }
            }

            fun readJsonElement(fileRef: String?): JsonElement? {
                val name = fileRef?.trim()?.takeIf { it.isNotEmpty() }?.substringAfterLast('/')
                    ?: return null
                val entry = byBaseName[name] ?: return null
                return runCatching {
                    zip.getInputStream(entry).use { stream ->
                        InputStreamReader(stream, StandardCharsets.UTF_8).use { reader ->
                            JsonParser.parseReader(reader)
                        }
                    }
                }.getOrNull()
            }

            val deviceRows = readCsv(Regex("^com\\.samsung\\.health\\.device_profile\\.\\d+\\.csv$"))
            val deviceMap = buildDeviceMap(deviceRows)

            val customExRows = readCsv(Regex("^com\\.samsung\\.shealth\\.exercise\\.custom_exercise\\.\\d+\\.csv$"))
            val customNameMap = buildMap<String, String> {
                for (row in customExRows) {
                    val cid = row["custom_id"]
                    val cname = row["custom_name"]
                    if (!cid.isNullOrBlank() && !cname.isNullOrBlank()) {
                        put(cid, cname)
                    }
                }
            }

            val exerciseRows = readCsv(Regex("^com\\.samsung\\.shealth\\.exercise\\.\\d+\\.csv$"))
            val sleepRows = readCsv(Regex("^com\\.samsung\\.shealth\\.sleep\\.\\d+\\.csv$"))
            val sleepStageRows = readCsv(Regex("^com\\.samsung\\.health\\.sleep_stage\\.\\d+\\.csv$"))
            val stepTrendRows = readCsv(Regex("^com\\.samsung\\.shealth\\.step_daily_trend\\.\\d+\\.csv$"))
            val hrRows = readCsv(Regex("^com\\.samsung\\.shealth\\.tracker\\.heart_rate\\.\\d+\\.csv$"))
            val spo2Rows = readCsv(Regex("^com\\.samsung\\.shealth\\.tracker\\.oxygen_saturation\\.\\d+\\.csv$"))
            val floorRows = readCsv(Regex("^com\\.samsung\\.health\\.floors_climbed\\.\\d+\\.csv$"))
            val dailyCalRows = readCsv(Regex("^com\\.samsung\\.shealth\\.calories_burned\\.details\\.\\d+\\.csv$"))
            val weightRows = readCsv(Regex("^com\\.samsung\\.health\\.weight\\.\\d+\\.csv$"))
            val heightRows = readCsv(Regex("^com\\.samsung\\.health\\.height\\.\\d+\\.csv$"))
            val waterRows = readCsv(Regex("^com\\.samsung\\.health\\.water_intake\\.\\d+\\.csv$"))

            val inferredOffset = inferZoneOffset(
                exerciseRows + sleepRows + hrRows + weightRows,
                options.fallbackZoneOffset
            )

            val recordsByCategory = LinkedHashMap<MetricCategory, List<Record>>()
            val summaries = LinkedHashMap<MetricCategory, CategorySummary>()
            val warnings = ArrayList<String>()

            // 1. Workouts + Continuous HR & Speed + Active Calories + Distance + Exercise Routes
            val workoutResult = parseWorkouts(
                rows = exerciseRows,
                customNames = customNameMap,
                deviceMap = deviceMap,
                inferredOffset = inferredOffset,
                options = options,
                readJson = ::readJsonElement
            )
            recordsByCategory[MetricCategory.WORKOUTS] = workoutResult.records
            summaries[MetricCategory.WORKOUTS] = workoutResult.summary
            val workoutHrIndex = IntervalIndex.from(workoutResult.liveHrIntervals)
            val workoutSessionIndex = IntervalIndex.from(workoutResult.sessionIntervals)

            // 2. Sleep + Stages
            parseSleep(
                sleepRows = sleepRows,
                stageRows = sleepStageRows,
                deviceMap = deviceMap,
                inferredOffset = inferredOffset,
                options = options
            ).also { (records, summary) ->
                recordsByCategory[MetricCategory.SLEEP] = records
                summaries[MetricCategory.SLEEP] = summary
            }

            // 3. Steps + Daily Walking Distance & Active Calories (10-min bins)
            parseSteps(
                rows = stepTrendRows,
                deviceMap = deviceMap,
                inferredOffset = inferredOffset,
                options = options,
                readJson = ::readJsonElement,
                workoutSessionIndex = workoutSessionIndex
            ).also { (records, summary) ->
                recordsByCategory[MetricCategory.STEPS] = records
                summaries[MetricCategory.STEPS] = summary
            }

            // 4. Heart Rate (hourly HeartRateRecord series outside workout live HR windows)
            parseHeartRate(
                rows = hrRows,
                deviceMap = deviceMap,
                inferredOffset = inferredOffset,
                options = options,
                readJson = ::readJsonElement,
                workoutHrIndex = workoutHrIndex
            ).also { (records, summary) ->
                recordsByCategory[MetricCategory.HEART_RATE] = records
                summaries[MetricCategory.HEART_RATE] = summary
            }

            // 5. SpO2
            parseSpo2(
                rows = spo2Rows,
                deviceMap = deviceMap,
                inferredOffset = inferredOffset,
                options = options,
                readJson = ::readJsonElement
            ).also { (records, summary) ->
                recordsByCategory[MetricCategory.SPO2] = records
                summaries[MetricCategory.SPO2] = summary
            }

            // 6. Floors Climbed
            parseFloors(
                rows = floorRows,
                deviceMap = deviceMap,
                inferredOffset = inferredOffset,
                options = options
            ).also { (records, summary) ->
                recordsByCategory[MetricCategory.FLOORS] = records
                summaries[MetricCategory.FLOORS] = summary
            }

            // 7. Daily Total Calories
            parseDailyCalories(
                rows = dailyCalRows,
                deviceMap = deviceMap,
                inferredOffset = inferredOffset,
                options = options
            ).also { (records, summary) ->
                recordsByCategory[MetricCategory.DAILY_CALORIES] = records
                summaries[MetricCategory.DAILY_CALORIES] = summary
            }

            // 8. Body (Weight + Height)
            parseBody(
                weightRows = weightRows,
                heightRows = heightRows,
                deviceMap = deviceMap,
                inferredOffset = inferredOffset,
                options = options
            ).also { (records, summary) ->
                recordsByCategory[MetricCategory.BODY] = records
                summaries[MetricCategory.BODY] = summary
            }

            // 9. Hydration
            parseHydration(
                rows = waterRows,
                deviceMap = deviceMap,
                inferredOffset = inferredOffset,
                options = options
            ).also { (records, summary) ->
                recordsByCategory[MetricCategory.HYDRATION] = records
                summaries[MetricCategory.HYDRATION] = summary
            }

            for (summary in summaries.values) {
                if (summary.skippedNonSamsung > 0) {
                    warnings.add("${summary.category.label}: skipped ${summary.skippedNonSamsung} non-Samsung rows (e.g., Fitbit/Google Fit)")
                }
                if (summary.skippedFuture > 0) {
                    warnings.add("${summary.category.label}: skipped ${summary.skippedFuture} future/post-cutoff rows")
                }
            }

            return ParsedExport(
                sourceName = sourceName,
                inferredZoneOffset = inferredOffset,
                recordsByCategory = recordsByCategory,
                summaries = summaries,
                warnings = warnings
            )
        }
    }

    private fun buildDeviceMap(rows: List<CsvRow>): Map<String, Device> {
        val map = HashMap<String, Device>()
        for (row in rows) {
            val uuid = row["deviceuuid"] ?: continue
            map[uuid] = SamsungExerciseMapper.mapDevice(
                manufacturer = row["manufacturer"],
                model = row["model"],
                deviceGroup = row["device_group"],
                name = row["name"]
            )
        }
        return map
    }

    private fun deviceFor(deviceMap: Map<String, Device>, uuid: String?): Device {
        if (!uuid.isNullOrBlank()) {
            deviceMap[uuid]?.let { return it }
        }
        return Device(type = Device.TYPE_UNKNOWN, manufacturer = "Samsung")
    }

    private fun inferZoneOffset(rows: List<CsvRow>, fallback: ZoneOffset): ZoneOffset {
        val counts = HashMap<ZoneOffset, Int>()
        for (row in rows) {
            val raw = row["time_offset"] ?: continue
            val parsed = SamsungCsvReader.parseZoneOffset(raw, fallback)
            counts[parsed] = (counts[parsed] ?: 0) + 1
        }
        return counts.maxByOrNull { it.value }?.key ?: fallback
    }

    private fun isAllowedPackage(pkg: String?, options: ParseOptions): Boolean {
        if (!options.excludeNonSamsung) return true
        return pkg.isNullOrBlank() || pkg == SAMSUNG_HEALTH_PKG
    }

    private data class WorkoutParseResult(
        val records: List<Record>,
        val summary: CategorySummary,
        val liveHrIntervals: List<TimeInterval>,
        val sessionIntervals: List<TimeInterval>
    )

    private fun parseWorkouts(
        rows: List<CsvRow>,
        customNames: Map<String, String>,
        deviceMap: Map<String, Device>,
        inferredOffset: ZoneOffset,
        options: ParseOptions,
        readJson: (String?) -> JsonElement?
    ): WorkoutParseResult {
        val records = ArrayList<Record>()
        val seenSessionIds = HashSet<String>()
        val liveHrIntervals = ArrayList<TimeInterval>()
        val sessionIntervals = ArrayList<TimeInterval>()
        var primaryCount = 0
        var earliest: Instant? = null
        var latest: Instant? = null
        var skippedNonSamsung = 0
        var skippedFuture = 0
        var skippedInvalid = 0

        for (row in rows) {
            if (!isAllowedPackage(row["pkg_name"], options)) {
                skippedNonSamsung++
                continue
            }
            val startTime = SamsungCsvReader.parseUtcTimestamp(row["start_time"])
            val endTime = SamsungCsvReader.parseUtcTimestamp(row["end_time"])
            if (startTime == null || endTime == null || !startTime.isBefore(endTime)) {
                skippedInvalid++
                continue
            }
            if (endTime.isAfter(options.cutoffInstant)) {
                skippedFuture++
                continue
            }

            val uuid = row["datauuid"] ?: "${startTime.toEpochMilli()}_${endTime.toEpochMilli()}"
            if (!seenSessionIds.add(uuid)) continue

            val zoneOffset = SamsungCsvReader.parseZoneOffset(row["time_offset"], inferredOffset)
            val device = deviceFor(deviceMap, row["deviceuuid"])
            val samsungType = row.getInt("exercise_type") ?: 0
            val rawTitle = row["title"] ?: row["custom_id"]?.let { customNames[it] }
            val title = SamsungExerciseMapper.defaultTitleFor(samsungType, rawTitle)
            val exerciseType = SamsungExerciseMapper.mapExerciseType(samsungType, rawTitle)
            val notes = row["comment"]

            val route = parseExerciseRoute(
                jsonElement = readJson(row["location_data"]),
                sessionStart = startTime,
                sessionEnd = endTime
            )

            records.add(
                ExerciseSessionRecord(
                    startTime = startTime,
                    startZoneOffset = zoneOffset,
                    endTime = endTime,
                    endZoneOffset = zoneOffset,
                    metadata = Metadata.activelyRecorded(
                        clientRecordId = "sh_ex_$uuid",
                        device = device
                    ),
                    exerciseType = exerciseType,
                    title = title,
                    notes = notes,
                    exerciseRoute = route
                )
            )
            sessionIntervals.add(
                TimeInterval(
                    startMs = startTime.toEpochMilli(),
                    endMs = endTime.toEpochMilli()
                )
            )
            primaryCount++
            earliest = minInstant(earliest, startTime)
            latest = maxInstant(latest, endTime)

            val kcal = row.getDouble("calorie")
            if (kcal != null && kcal.isFinite() && kcal > 0.0 && kcal <= 100_000.0) {
                records.add(
                    ActiveCaloriesBurnedRecord(
                        startTime = startTime,
                        startZoneOffset = zoneOffset,
                        endTime = endTime,
                        endZoneOffset = zoneOffset,
                        energy = Energy.kilocalories(kcal),
                        metadata = Metadata.activelyRecorded(
                            clientRecordId = "sh_ex_cal_$uuid",
                            device = device
                        )
                    )
                )
            }

            val distanceMeters = row.getDouble("distance")
            if (distanceMeters != null && distanceMeters.isFinite() && distanceMeters > 0.0 && distanceMeters <= 1_000_000.0) {
                records.add(
                    DistanceRecord(
                        startTime = startTime,
                        startZoneOffset = zoneOffset,
                        endTime = endTime,
                        endZoneOffset = zoneOffset,
                        distance = Length.meters(distanceMeters),
                        metadata = Metadata.activelyRecorded(
                            clientRecordId = "sh_ex_dist_$uuid",
                            device = device
                        )
                    )
                )
            }

            val hrDevUuid = row["heart_rate_deviceuuid"]?.takeIf { it.isNotBlank() } ?: row["deviceuuid"]
            val hrDevice = deviceFor(deviceMap, hrDevUuid)
            val liveRecords = parseWorkoutLiveData(
                jsonElement = readJson(row["live_data"]),
                sessionStart = startTime,
                sessionEnd = endTime,
                zoneOffset = zoneOffset,
                uuid = uuid,
                device = device,
                hrDevice = hrDevice
            )
            liveRecords.heartRate?.let { workoutHr ->
                records.add(workoutHr)
                liveHrIntervals.add(
                    TimeInterval(
                        startMs = workoutHr.startTime.toEpochMilli(),
                        endMs = workoutHr.endTime.toEpochMilli()
                    )
                )
            }
            liveRecords.speed?.let { records.add(it) }
            liveRecords.cadence?.let { records.add(it) }
        }

        return WorkoutParseResult(
            records = records,
            summary = CategorySummary(
                category = MetricCategory.WORKOUTS,
                recordCount = records.size,
                primaryItemCount = primaryCount,
                earliest = earliest,
                latest = latest,
                skippedNonSamsung = skippedNonSamsung,
                skippedFuture = skippedFuture,
                skippedInvalid = skippedInvalid
            ),
            liveHrIntervals = liveHrIntervals,
            sessionIntervals = sessionIntervals
        )
    }

    private data class WorkoutLiveRecords(
        val heartRate: HeartRateRecord?,
        val speed: SpeedRecord?,
        val cadence: StepsCadenceRecord?
    )

    private fun parseWorkoutLiveData(
        jsonElement: JsonElement?,
        sessionStart: Instant,
        sessionEnd: Instant,
        zoneOffset: ZoneOffset,
        uuid: String,
        device: Device,
        hrDevice: Device
    ): WorkoutLiveRecords {
        val arr = jsonElement?.takeIf { it.isJsonArray }?.asJsonArray
            ?: return WorkoutLiveRecords(null, null, null)
        val hrRaw = ArrayList<HeartRateRecord.Sample>()
        val speedRaw = ArrayList<SpeedRecord.Sample>()
        val cadenceRaw = ArrayList<StepsCadenceRecord.Sample>()

        for (el in arr) {
            val obj = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val ts = obj.get("start_time")?.takeIf { it.isJsonPrimitive }?.asLong ?: continue
            val time = Instant.ofEpochMilli(ts)
            if (time.isBefore(sessionStart) || time.isAfter(sessionEnd)) continue

            val bpm = obj.get("heart_rate")?.takeIf { it.isJsonPrimitive }?.asDouble
                ?.takeIf { it.isFinite() }?.roundToLong()
            if (bpm != null && bpm in 1L..300L) {
                hrRaw.add(HeartRateRecord.Sample(time = time, beatsPerMinute = bpm))
            }

            val speedMps = obj.get("speed")?.takeIf { it.isJsonPrimitive }?.asDouble
                ?.takeIf { it.isFinite() && it in 0.0..100.0 }
            if (speedMps != null) {
                speedRaw.add(
                    SpeedRecord.Sample(
                        time = time,
                        speed = Velocity.metersPerSecond(speedMps)
                    )
                )
            }

            val cad = obj.get("cadence")?.takeIf { it.isJsonPrimitive }?.asDouble
                ?.takeIf { it.isFinite() && it in 0.0..1000.0 }
            if (cad != null) {
                cadenceRaw.add(StepsCadenceRecord.Sample(time = time, rate = cad))
            }
        }

        val hrSamples = hrRaw.sortedBy { it.time }.distinctBy { it.time }
        val hrRecord = if (hrSamples.isNotEmpty()) {
            computeSeriesBounds(hrSamples.first().time, hrSamples.last().time, sessionStart, sessionEnd)
                ?.let { (recStart, recEnd) ->
                    HeartRateRecord(
                        startTime = recStart,
                        startZoneOffset = zoneOffset,
                        endTime = recEnd,
                        endZoneOffset = zoneOffset,
                        samples = hrSamples,
                        metadata = Metadata.activelyRecorded(
                            clientRecordId = "sh_ex_hr_$uuid",
                            device = hrDevice
                        )
                    )
                }
        } else {
            null
        }

        val speedSamples = speedRaw.sortedBy { it.time }.distinctBy { it.time }
        val speedRecord = if (speedSamples.isNotEmpty() && speedSamples.any { it.speed.inMetersPerSecond > 0.0 }) {
            computeSeriesBounds(speedSamples.first().time, speedSamples.last().time, sessionStart, sessionEnd)
                ?.let { (recStart, recEnd) ->
                    SpeedRecord(
                        startTime = recStart,
                        startZoneOffset = zoneOffset,
                        endTime = recEnd,
                        endZoneOffset = zoneOffset,
                        samples = speedSamples,
                        metadata = Metadata.activelyRecorded(
                            clientRecordId = "sh_ex_spd_$uuid",
                            device = device
                        )
                    )
                }
        } else {
            null
        }

        val cadenceSamples = cadenceRaw.sortedBy { it.time }.distinctBy { it.time }
        val cadenceRecord = if (cadenceSamples.isNotEmpty() && cadenceSamples.any { it.rate > 0.0 }) {
            computeSeriesBounds(cadenceSamples.first().time, cadenceSamples.last().time, sessionStart, sessionEnd)
                ?.let { (recStart, recEnd) ->
                    StepsCadenceRecord(
                        startTime = recStart,
                        startZoneOffset = zoneOffset,
                        endTime = recEnd,
                        endZoneOffset = zoneOffset,
                        samples = cadenceSamples,
                        metadata = Metadata.activelyRecorded(
                            clientRecordId = "sh_ex_cad_$uuid",
                            device = device
                        )
                    )
                }
        } else {
            null
        }

        return WorkoutLiveRecords(hrRecord, speedRecord, cadenceRecord)
    }

    private fun computeSeriesBounds(
        firstTime: Instant,
        lastTime: Instant,
        sessionStart: Instant,
        sessionEnd: Instant
    ): Pair<Instant, Instant>? {
        var recStart = firstTime
        var recEnd = if (lastTime.isAfter(firstTime)) {
            lastTime
        } else {
            minInstant(firstTime.plusSeconds(1L), sessionEnd)
        }
        if (!recStart.isBefore(recEnd)) {
            recStart = maxOf(sessionStart, firstTime.minusSeconds(1L))
            recEnd = firstTime
        }
        return if (recStart.isBefore(recEnd)) recStart to recEnd else null
    }

    private fun parseExerciseRoute(
        jsonElement: JsonElement?,
        sessionStart: Instant,
        sessionEnd: Instant
    ): ExerciseRoute? {
        val arr = jsonElement?.takeIf { it.isJsonArray }?.asJsonArray ?: return null
        val locations = ArrayList<ExerciseRoute.Location>(arr.size())
        for (el in arr) {
            if (!el.isJsonObject) continue
            val obj = el.asJsonObject
            val lat = obj.get("latitude")?.takeIf { it.isJsonPrimitive }?.asDouble ?: continue
            val lon = obj.get("longitude")?.takeIf { it.isJsonPrimitive }?.asDouble ?: continue
            val ts = obj.get("start_time")?.takeIf { it.isJsonPrimitive }?.asLong ?: continue
            if (!lat.isFinite() || !lon.isFinite() || lat !in -90.0..90.0 || lon !in -180.0..180.0) continue

            val time = Instant.ofEpochMilli(ts)
            if (time.isBefore(sessionStart) || time.isAfter(sessionEnd)) continue

            val alt = obj.get("altitude")?.takeIf { it.isJsonPrimitive }?.asDouble
                ?.takeIf { it.isFinite() }?.let { Length.meters(it) }
            val hAcc = obj.get("accuracy")?.takeIf { it.isJsonPrimitive }?.asDouble
                ?.takeIf { it.isFinite() && it > 0.0 }?.let { Length.meters(it) }

            locations.add(
                ExerciseRoute.Location(
                    time = time,
                    latitude = lat,
                    longitude = lon,
                    horizontalAccuracy = hAcc,
                    verticalAccuracy = null,
                    altitude = alt
                )
            )
        }
        val cleaned = locations.sortedBy { it.time }.distinctBy { it.time }
        return if (cleaned.isNotEmpty()) ExerciseRoute(cleaned) else null
    }

    private fun parseSleep(
        sleepRows: List<CsvRow>,
        stageRows: List<CsvRow>,
        deviceMap: Map<String, Device>,
        inferredOffset: ZoneOffset,
        options: ParseOptions
    ): Pair<List<Record>, CategorySummary> {
        val stagesBySleepId = HashMap<String, MutableList<SleepSessionRecord.Stage>>()
        for (row in stageRows) {
            val sleepId = row["sleep_id"] ?: continue
            val st = SamsungCsvReader.parseUtcTimestamp(row["start_time"]) ?: continue
            val en = SamsungCsvReader.parseUtcTimestamp(row["end_time"]) ?: continue
            if (!st.isBefore(en)) continue
            val stageType = when (row.getInt("stage")) {
                40001 -> SleepSessionRecord.STAGE_TYPE_AWAKE
                40002 -> SleepSessionRecord.STAGE_TYPE_LIGHT
                40003 -> SleepSessionRecord.STAGE_TYPE_DEEP
                40004 -> SleepSessionRecord.STAGE_TYPE_REM
                else -> SleepSessionRecord.STAGE_TYPE_UNKNOWN
            }
            stagesBySleepId.getOrPut(sleepId) { ArrayList() }.add(
                SleepSessionRecord.Stage(
                    startTime = st,
                    endTime = en,
                    stage = stageType
                )
            )
        }

        val records = ArrayList<Record>()
        val seenIds = HashSet<String>()
        var earliest: Instant? = null
        var latest: Instant? = null
        var skippedNonSamsung = 0
        var skippedFuture = 0
        var skippedInvalid = 0

        for (row in sleepRows) {
            if (!isAllowedPackage(row["pkg_name"], options)) {
                skippedNonSamsung++
                continue
            }
            val startTime = SamsungCsvReader.parseUtcTimestamp(row["start_time"])
            val endTime = SamsungCsvReader.parseUtcTimestamp(row["end_time"])
            if (startTime == null || endTime == null || !startTime.isBefore(endTime)) {
                skippedInvalid++
                continue
            }
            if (endTime.isAfter(options.cutoffInstant)) {
                skippedFuture++
                continue
            }
            val uuid = row["datauuid"] ?: "${startTime.toEpochMilli()}_${endTime.toEpochMilli()}"
            if (!seenIds.add(uuid)) continue

            val zoneOffset = SamsungCsvReader.parseZoneOffset(row["time_offset"], inferredOffset)
            val device = deviceFor(deviceMap, row["deviceuuid"])

            val rawStages = stagesBySleepId[uuid].orEmpty().sortedWith(
                compareBy<SleepSessionRecord.Stage> { it.startTime }.thenBy { it.endTime }
            )
            val sessionStart: Instant = startTime
            val sessionEnd: Instant = endTime
            val sanitizedStages = ArrayList<SleepSessionRecord.Stage>(rawStages.size)
            var cursor: Instant = sessionStart
            for (stage in rawStages) {
                val s = maxInstant(stage.startTime, cursor)
                val e = minInstant(stage.endTime, sessionEnd)
                if (s.isBefore(e)) {
                    sanitizedStages.add(
                        SleepSessionRecord.Stage(
                            startTime = s,
                            endTime = e,
                            stage = stage.stage
                        )
                    )
                    cursor = e
                }
            }

            val sleepScore = row.getDouble("sleep_score")?.takeIf { it.isFinite() && it > 0.0 }?.roundToLong()
            val efficiency = row.getDouble("efficiency")?.takeIf { it.isFinite() && it > 0.0 && it <= 100.0 }?.roundToLong()
            val comment = row["comment"]?.trim()?.takeIf { it.isNotEmpty() }
            val noteParts = ArrayList<String>(3)
            if (sleepScore != null) noteParts.add("Samsung Sleep Score: $sleepScore")
            if (efficiency != null) noteParts.add("Efficiency: $efficiency%")
            if (comment != null) noteParts.add(comment)
            val notes = noteParts.takeIf { it.isNotEmpty() }?.joinToString(" · ")

            records.add(
                SleepSessionRecord(
                    startTime = startTime,
                    startZoneOffset = zoneOffset,
                    endTime = endTime,
                    endZoneOffset = zoneOffset,
                    metadata = Metadata.autoRecorded(
                        clientRecordId = "sh_sl_$uuid",
                        device = device
                    ),
                    title = null,
                    notes = notes,
                    stages = sanitizedStages
                )
            )
            earliest = minInstant(earliest, startTime)
            latest = maxInstant(latest, endTime)
        }

        return records to CategorySummary(
            category = MetricCategory.SLEEP,
            recordCount = records.size,
            primaryItemCount = records.size,
            earliest = earliest,
            latest = latest,
            skippedNonSamsung = skippedNonSamsung,
            skippedFuture = skippedFuture,
            skippedInvalid = skippedInvalid
        )
    }

    private fun parseSteps(
        rows: List<CsvRow>,
        deviceMap: Map<String, Device>,
        inferredOffset: ZoneOffset,
        options: ParseOptions,
        readJson: (String?) -> JsonElement?,
        workoutSessionIndex: IntervalIndex = IntervalIndex.from(emptyList())
    ): Pair<List<Record>, CategorySummary> {
        val combinedRows = rows.filter { it["source_type"] == "-2" }.ifEmpty { rows }
        val dedupByDay = LinkedHashMap<String, CsvRow>()
        var skippedNonSamsung = 0

        for (row in combinedRows) {
            val pkg = row["source_pkg_name"] ?: row["pkg_name"]
            if (!isAllowedPackage(pkg, options)) {
                skippedNonSamsung++
                continue
            }
            val dayRaw = row["day_time"]?.take(10) ?: continue
            val prev = dedupByDay[dayRaw]
            if (prev == null || (row["update_time"].orEmpty() >= prev["update_time"].orEmpty())) {
                dedupByDay[dayRaw] = row
            }
        }

        val records = ArrayList<Record>()
        var earliest: Instant? = null
        var latest: Instant? = null
        var skippedFuture = 0
        var skippedInvalid = 0
        var daysCount = 0

        for ((dayKey, row) in dedupByDay) {
            val dayStart = SamsungCsvReader.parseLocalDayMidnight(row["day_time"], inferredOffset)
            if (dayStart == null) {
                skippedInvalid++
                continue
            }
            if (!dayStart.isBefore(options.cutoffInstant)) {
                skippedFuture++
                continue
            }
            val device = deviceFor(deviceMap, row["deviceuuid"])
            val binArray = readJson(row["binning_data"])?.takeIf { it.isJsonArray }?.asJsonArray

            var dayHadRecord = false
            if (binArray != null && binArray.size() > 0) {
                for (i in 0 until binArray.size()) {
                    val obj = binArray[i].takeIf { it.isJsonObject }?.asJsonObject ?: continue
                    val count = obj.get("count")?.takeIf { it.isJsonPrimitive }?.asLong ?: 0L
                    if (count <= 0L) continue
                    val binStart = dayStart.plusSeconds(i * 600L)
                    if (!binStart.isBefore(options.cutoffInstant)) {
                        skippedFuture++
                        continue
                    }
                    val binEnd = minInstant(binStart.plusSeconds(600L), options.cutoffInstant)
                    if (!binStart.isBefore(binEnd)) continue

                    records.add(
                        StepsRecord(
                            startTime = binStart,
                            startZoneOffset = inferredOffset,
                            endTime = binEnd,
                            endZoneOffset = inferredOffset,
                            count = count,
                            metadata = Metadata.autoRecorded(
                                clientRecordId = "sh_step_${dayKey}_$i",
                                device = device
                            )
                        )
                    )

                    val overlapsWorkout = workoutSessionIndex.isHalfCovered(
                        binStart.toEpochMilli(),
                        binEnd.toEpochMilli()
                    )
                    if (!overlapsWorkout) {
                        val distMeters = obj.get("distance")?.takeIf { it.isJsonPrimitive }?.asDouble
                        if (distMeters != null && distMeters.isFinite() && distMeters > 0.0 && distMeters <= 50_000.0) {
                            records.add(
                                DistanceRecord(
                                    startTime = binStart,
                                    startZoneOffset = inferredOffset,
                                    endTime = binEnd,
                                    endZoneOffset = inferredOffset,
                                    distance = Length.meters(distMeters),
                                    metadata = Metadata.autoRecorded(
                                        clientRecordId = "sh_dist_${dayKey}_$i",
                                        device = device
                                    )
                                )
                            )
                        }
                        val activeKcal = obj.get("calorie")?.takeIf { it.isJsonPrimitive }?.asDouble
                        if (activeKcal != null && activeKcal.isFinite() && activeKcal > 0.0 && activeKcal <= 5_000.0) {
                            records.add(
                                ActiveCaloriesBurnedRecord(
                                    startTime = binStart,
                                    startZoneOffset = inferredOffset,
                                    endTime = binEnd,
                                    endZoneOffset = inferredOffset,
                                    energy = Energy.kilocalories(activeKcal),
                                    metadata = Metadata.autoRecorded(
                                        clientRecordId = "sh_acal_${dayKey}_$i",
                                        device = device
                                    )
                                )
                            )
                        }
                    }

                    dayHadRecord = true
                    earliest = minInstant(earliest, binStart)
                    latest = maxInstant(latest, binEnd)
                }
            } else {
                val dailyCount = row.getLong("count") ?: 0L
                if (dailyCount > 0L) {
                    val dayEnd = minInstant(dayStart.plusSeconds(86_400L), options.cutoffInstant)
                    if (dayStart.isBefore(dayEnd)) {
                        records.add(
                            StepsRecord(
                                startTime = dayStart,
                                startZoneOffset = inferredOffset,
                                endTime = dayEnd,
                                endZoneOffset = inferredOffset,
                                count = dailyCount,
                                metadata = Metadata.autoRecorded(
                                    clientRecordId = "sh_step_${dayKey}_day",
                                    device = device
                                )
                            )
                        )
                        val dayOverlapsWorkout = !workoutSessionIndex.isEmpty &&
                            workoutSessionIndex.anyIntersecting(
                                dayStart.toEpochMilli(),
                                dayEnd.toEpochMilli()
                            ) { true }
                        if (!dayOverlapsWorkout) {
                            val distMeters = row.getDouble("distance")
                            if (distMeters != null && distMeters.isFinite() && distMeters > 0.0 && distMeters <= 500_000.0) {
                                records.add(
                                    DistanceRecord(
                                        startTime = dayStart,
                                        startZoneOffset = inferredOffset,
                                        endTime = dayEnd,
                                        endZoneOffset = inferredOffset,
                                        distance = Length.meters(distMeters),
                                        metadata = Metadata.autoRecorded(
                                            clientRecordId = "sh_dist_${dayKey}_day",
                                            device = device
                                        )
                                    )
                                )
                            }
                            val activeKcal = row.getDouble("calorie")
                            if (activeKcal != null && activeKcal.isFinite() && activeKcal > 0.0 && activeKcal <= 20_000.0) {
                                records.add(
                                    ActiveCaloriesBurnedRecord(
                                        startTime = dayStart,
                                        startZoneOffset = inferredOffset,
                                        endTime = dayEnd,
                                        endZoneOffset = inferredOffset,
                                        energy = Energy.kilocalories(activeKcal),
                                        metadata = Metadata.autoRecorded(
                                            clientRecordId = "sh_acal_${dayKey}_day",
                                            device = device
                                        )
                                    )
                                )
                            }
                        }
                        dayHadRecord = true
                        earliest = minInstant(earliest, dayStart)
                        latest = maxInstant(latest, dayEnd)
                    }
                }
            }
            if (dayHadRecord) daysCount++
        }

        return records to CategorySummary(
            category = MetricCategory.STEPS,
            recordCount = records.size,
            primaryItemCount = daysCount,
            earliest = earliest,
            latest = latest,
            skippedNonSamsung = skippedNonSamsung,
            skippedFuture = skippedFuture,
            skippedInvalid = skippedInvalid
        )
    }

    private data class HrPoint(
        val time: Instant,
        val bpm: Long,
        val zoneOffset: ZoneOffset
    )

    private fun parseHeartRate(
        rows: List<CsvRow>,
        deviceMap: Map<String, Device>,
        inferredOffset: ZoneOffset,
        options: ParseOptions,
        readJson: (String?) -> JsonElement?,
        workoutHrIndex: IntervalIndex = IntervalIndex.from(emptyList())
    ): Pair<List<Record>, CategorySummary> {
        val grouped = LinkedHashMap<Pair<String, Long>, MutableList<HrPoint>>()
        var skippedNonSamsung = 0
        var skippedFuture = 0
        var skippedInvalid = 0

        for (row in rows) {
            if (!isAllowedPackage(row["pkg_name"], options)) {
                skippedNonSamsung++
                continue
            }
            val devUuid = row["deviceuuid"] ?: "samsung"
            val zoneOffset = SamsungCsvReader.parseZoneOffset(row["time_offset"], inferredOffset)
            val binArray = readJson(row["binning_data"])?.takeIf { it.isJsonArray }?.asJsonArray

            if (binArray != null && binArray.size() > 0) {
                var hadValidBin = false
                for (el in binArray) {
                    val obj = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                    val ts = obj.get("start_time")?.takeIf { it.isJsonPrimitive }?.asLong ?: continue
                    val bpmDouble = obj.get("heart_rate")?.takeIf { it.isJsonPrimitive }?.asDouble ?: continue
                    if (!bpmDouble.isFinite()) continue
                    val bpm = bpmDouble.roundToLong()
                    if (bpm !in 1L..300L) continue
                    val time = Instant.ofEpochMilli(ts)
                    if (time.isAfter(options.cutoffInstant)) {
                        skippedFuture++
                        continue
                    }
                    hadValidBin = true
                    val tMs = time.toEpochMilli()
                    if (!workoutHrIndex.isEmpty && workoutHrIndex.anyIntersecting(tMs, tMs) { true }) {
                        continue
                    }
                    val hourBucket = time.epochSecond / 3600L
                    grouped.getOrPut(devUuid to hourBucket) { ArrayList() }
                        .add(HrPoint(time, bpm, zoneOffset))
                }
                if (hadValidBin) continue
            }

            val startTime = SamsungCsvReader.parseUtcTimestamp(row["start_time"])
            val bpm = row.getDouble("heart_rate")?.takeIf { it.isFinite() }?.roundToLong()
            if (startTime == null || bpm == null || bpm !in 1L..300L) {
                skippedInvalid++
                continue
            }
            if (startTime.isAfter(options.cutoffInstant)) {
                skippedFuture++
                continue
            }
            val stMs = startTime.toEpochMilli()
            if (!workoutHrIndex.isEmpty && workoutHrIndex.anyIntersecting(stMs, stMs) { true }) {
                continue
            }
            val hourBucket = startTime.epochSecond / 3600L
            grouped.getOrPut(devUuid to hourBucket) { ArrayList() }
                .add(HrPoint(startTime, bpm, zoneOffset))
        }

        val records = ArrayList<Record>(grouped.size)
        var sampleCount = 0
        var earliest: Instant? = null
        var latest: Instant? = null

        for ((key, rawPoints) in grouped) {
            val (devUuid, hourBucket) = key
            val sorted = rawPoints.sortedBy { it.time }.distinctBy { it.time }
            if (sorted.isEmpty()) continue

            val firstTime = sorted.first().time
            val lastTime = sorted.last().time
            var startTime = firstTime
            var endTime = if (lastTime.isAfter(firstTime)) {
                lastTime
            } else {
                minInstant(firstTime.plusSeconds(1L), options.cutoffInstant)
            }
            if (!startTime.isBefore(endTime)) {
                startTime = firstTime.minusSeconds(1L)
                endTime = firstTime
            }
            if (!startTime.isBefore(endTime)) continue

            val zoneOffset = sorted.first().zoneOffset
            val safeDev = devUuid.replace(Regex("[^A-Za-z0-9_-]"), "_")
            val samples = sorted.map {
                HeartRateRecord.Sample(time = it.time, beatsPerMinute = it.bpm)
            }

            records.add(
                HeartRateRecord(
                    startTime = startTime,
                    startZoneOffset = zoneOffset,
                    endTime = endTime,
                    endZoneOffset = zoneOffset,
                    samples = samples,
                    metadata = Metadata.autoRecorded(
                        clientRecordId = "sh_hr_${safeDev}_$hourBucket",
                        device = deviceFor(deviceMap, devUuid)
                    )
                )
            )
            sampleCount += samples.size
            earliest = minInstant(earliest, startTime)
            latest = maxInstant(latest, endTime)
        }

        return records to CategorySummary(
            category = MetricCategory.HEART_RATE,
            recordCount = records.size,
            primaryItemCount = sampleCount,
            earliest = earliest,
            latest = latest,
            skippedNonSamsung = skippedNonSamsung,
            skippedFuture = skippedFuture,
            skippedInvalid = skippedInvalid
        )
    }

    private fun parseSpo2(
        rows: List<CsvRow>,
        deviceMap: Map<String, Device>,
        inferredOffset: ZoneOffset,
        options: ParseOptions,
        readJson: (String?) -> JsonElement?
    ): Pair<List<Record>, CategorySummary> {
        val records = ArrayList<Record>()
        val seenIds = HashSet<String>()
        var earliest: Instant? = null
        var latest: Instant? = null
        var skippedNonSamsung = 0
        var skippedFuture = 0
        var skippedInvalid = 0

        for (row in rows) {
            if (!isAllowedPackage(row["pkg_name"], options)) {
                skippedNonSamsung++
                continue
            }
            val zoneOffset = SamsungCsvReader.parseZoneOffset(row["time_offset"], inferredOffset)
            val device = deviceFor(deviceMap, row["deviceuuid"])
            val uuid = row["datauuid"] ?: row["start_time"] ?: continue

            val binArray = readJson(row["binning"])?.takeIf { it.isJsonArray }?.asJsonArray
            if (binArray != null && binArray.size() > 0) {
                val buckets = LinkedHashMap<Long, MutableList<Pair<Instant, Double>>>()
                for (el in binArray) {
                    val obj = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                    val ts = obj.get("start_time")?.takeIf { it.isJsonPrimitive }?.asLong ?: continue
                    val pct = obj.get("spo2")?.takeIf { it.isJsonPrimitive }?.asDouble ?: continue
                    if (!pct.isFinite() || pct !in 50.0..100.0) continue
                    val time = Instant.ofEpochMilli(ts)
                    if (time.isAfter(options.cutoffInstant)) {
                        skippedFuture++
                        continue
                    }
                    buckets.getOrPut(time.epochSecond / 300L) { ArrayList() }.add(time to pct)
                }
                if (buckets.isNotEmpty()) {
                    for ((bucket, pts) in buckets) {
                        val id = "sh_spo2_${uuid}_$bucket"
                        if (!seenIds.add(id)) continue
                        val avgPct = (pts.sumOf { it.second } / pts.size).coerceIn(0.0, 100.0)
                        val time = pts[pts.size / 2].first
                        records.add(
                            OxygenSaturationRecord(
                                time = time,
                                zoneOffset = zoneOffset,
                                percentage = Percentage(avgPct),
                                metadata = Metadata.autoRecorded(
                                    clientRecordId = id,
                                    device = device
                                )
                            )
                        )
                        earliest = minInstant(earliest, time)
                        latest = maxInstant(latest, time)
                    }
                    continue
                }
            }

            val time = SamsungCsvReader.parseUtcTimestamp(row["end_time"])
                ?: SamsungCsvReader.parseUtcTimestamp(row["start_time"])
            val pct = row.getDouble("spo2")
            if (time == null || pct == null || !pct.isFinite() || pct !in 50.0..100.0) {
                skippedInvalid++
                continue
            }
            if (time.isAfter(options.cutoffInstant)) {
                skippedFuture++
                continue
            }
            val id = "sh_spo2_$uuid"
            if (!seenIds.add(id)) continue
            records.add(
                OxygenSaturationRecord(
                    time = time,
                    zoneOffset = zoneOffset,
                    percentage = Percentage(pct),
                    metadata = Metadata.autoRecorded(
                        clientRecordId = id,
                        device = device
                    )
                )
            )
            earliest = minInstant(earliest, time)
            latest = maxInstant(latest, time)
        }

        return records to CategorySummary(
            category = MetricCategory.SPO2,
            recordCount = records.size,
            primaryItemCount = records.size,
            earliest = earliest,
            latest = latest,
            skippedNonSamsung = skippedNonSamsung,
            skippedFuture = skippedFuture,
            skippedInvalid = skippedInvalid
        )
    }

    private fun parseFloors(
        rows: List<CsvRow>,
        deviceMap: Map<String, Device>,
        inferredOffset: ZoneOffset,
        options: ParseOptions
    ): Pair<List<Record>, CategorySummary> {
        val records = ArrayList<Record>()
        val seenIds = HashSet<String>()
        var earliest: Instant? = null
        var latest: Instant? = null
        var skippedNonSamsung = 0
        var skippedFuture = 0
        var skippedInvalid = 0

        for (row in rows) {
            if (!isAllowedPackage(row["pkg_name"], options)) {
                skippedNonSamsung++
                continue
            }
            val floors = row.getDouble("floor")
            val rawStart = SamsungCsvReader.parseUtcTimestamp(row["start_time"])
            val rawEnd = SamsungCsvReader.parseUtcTimestamp(row["end_time"]) ?: rawStart
            if (floors == null || !floors.isFinite() || floors <= 0.0 || floors > 5000.0 ||
                rawStart == null || rawEnd == null
            ) {
                skippedInvalid++
                continue
            }
            if (rawEnd.isAfter(options.cutoffInstant)) {
                skippedFuture++
                continue
            }
            val startTime = if (!rawStart.isBefore(rawEnd)) rawEnd.minusSeconds(60L) else rawStart
            val uuid = row["datauuid"] ?: "${rawEnd.toEpochMilli()}"
            if (!seenIds.add(uuid)) continue

            val zoneOffset = SamsungCsvReader.parseZoneOffset(row["time_offset"], inferredOffset)
            records.add(
                FloorsClimbedRecord(
                    startTime = startTime,
                    startZoneOffset = zoneOffset,
                    endTime = rawEnd,
                    endZoneOffset = zoneOffset,
                    floors = floors,
                    metadata = Metadata.autoRecorded(
                        clientRecordId = "sh_fl_$uuid",
                        device = deviceFor(deviceMap, row["deviceuuid"])
                    )
                )
            )
            earliest = minInstant(earliest, startTime)
            latest = maxInstant(latest, rawEnd)
        }

        return records to CategorySummary(
            category = MetricCategory.FLOORS,
            recordCount = records.size,
            primaryItemCount = records.size,
            earliest = earliest,
            latest = latest,
            skippedNonSamsung = skippedNonSamsung,
            skippedFuture = skippedFuture,
            skippedInvalid = skippedInvalid
        )
    }

    private fun parseDailyCalories(
        rows: List<CsvRow>,
        deviceMap: Map<String, Device>,
        inferredOffset: ZoneOffset,
        options: ParseOptions
    ): Pair<List<Record>, CategorySummary> {
        val dedupByDay = LinkedHashMap<String, CsvRow>()
        var skippedNonSamsung = 0

        for (row in rows) {
            if (!isAllowedPackage(row["pkg_name"], options)) {
                skippedNonSamsung++
                continue
            }
            val dayKey = row["day_time"]?.take(10) ?: continue
            val prev = dedupByDay[dayKey]
            if (prev == null || (row["update_time"].orEmpty() >= prev["update_time"].orEmpty())) {
                dedupByDay[dayKey] = row
            }
        }

        val records = ArrayList<Record>()
        var dayCount = 0
        var earliest: Instant? = null
        var latest: Instant? = null
        var skippedFuture = 0
        var skippedInvalid = 0

        for ((dayKey, row) in dedupByDay) {
            val dayStart = SamsungCsvReader.parseLocalDayMidnight(row["day_time"], inferredOffset)
            if (dayStart == null) {
                skippedInvalid++
                continue
            }
            if (!dayStart.isBefore(options.cutoffInstant)) {
                skippedFuture++
                continue
            }
            val restKcal = row.getDouble("rest_calorie") ?: 0.0
            val activeKcal = row.getDouble("active_calorie") ?: 0.0
            val totalKcal = restKcal + activeKcal
            if (!totalKcal.isFinite() || totalKcal <= 0.0 || totalKcal > 20_000.0) {
                skippedInvalid++
                continue
            }
            val fullDayEnd = dayStart.plusSeconds(86_400L)
            val dayEnd = minInstant(fullDayEnd, options.cutoffInstant)
            if (!dayStart.isBefore(dayEnd)) continue

            val device = deviceFor(deviceMap, row["deviceuuid"])
            records.add(
                TotalCaloriesBurnedRecord(
                    startTime = dayStart,
                    startZoneOffset = inferredOffset,
                    endTime = dayEnd,
                    endZoneOffset = inferredOffset,
                    energy = Energy.kilocalories(totalKcal),
                    metadata = Metadata.autoRecorded(
                        clientRecordId = "sh_tcal_$dayKey",
                        device = device
                    )
                )
            )
            dayCount++
            earliest = minInstant(earliest, dayStart)
            latest = maxInstant(latest, dayEnd)

            if (dayEnd == fullDayEnd && restKcal.isFinite() && restKcal >= 400.0) {
                val activeTimeSec = (row.getDouble("active_time")?.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0) / 1000.0
                val restSec = maxOf(3600.0, 86_400.0 - activeTimeSec)
                val bmrKcalPerDay = restKcal * 86_400.0 / restSec
                val bmrTime = dayStart.plusSeconds(43_200L)
                if (bmrKcalPerDay.isFinite() && bmrKcalPerDay in 500.0..5_000.0 && !bmrTime.isAfter(options.cutoffInstant)) {
                    records.add(
                        BasalMetabolicRateRecord(
                            time = bmrTime,
                            zoneOffset = inferredOffset,
                            basalMetabolicRate = Power.kilocaloriesPerDay(bmrKcalPerDay),
                            metadata = Metadata.autoRecorded(
                                clientRecordId = "sh_bmr_$dayKey",
                                device = device
                            )
                        )
                    )
                }
            }
        }

        return records to CategorySummary(
            category = MetricCategory.DAILY_CALORIES,
            recordCount = records.size,
            primaryItemCount = dayCount,
            earliest = earliest,
            latest = latest,
            skippedNonSamsung = skippedNonSamsung,
            skippedFuture = skippedFuture,
            skippedInvalid = skippedInvalid
        )
    }

    private fun parseBody(
        weightRows: List<CsvRow>,
        heightRows: List<CsvRow>,
        deviceMap: Map<String, Device>,
        inferredOffset: ZoneOffset,
        options: ParseOptions
    ): Pair<List<Record>, CategorySummary> {
        val records = ArrayList<Record>()
        val seenWeightIds = HashSet<String>()
        val seenHeightIds = HashSet<String>()
        var earliest: Instant? = null
        var latest: Instant? = null
        var skippedNonSamsung = 0
        var skippedFuture = 0
        var skippedInvalid = 0

        for (row in weightRows) {
            if (!isAllowedPackage(row["pkg_name"], options)) {
                skippedNonSamsung++
                continue
            }
            val time = SamsungCsvReader.parseUtcTimestamp(row["start_time"])
            val weightKg = row.getDouble("weight")
            if (time == null || weightKg == null || !weightKg.isFinite() || weightKg !in 10.0..500.0) {
                skippedInvalid++
                continue
            }
            if (time.isAfter(options.cutoffInstant)) {
                skippedFuture++
                continue
            }
            val uuid = row["datauuid"] ?: "${time.toEpochMilli()}"
            if (!seenWeightIds.add(uuid)) continue
            val zoneOffset = SamsungCsvReader.parseZoneOffset(row["time_offset"], inferredOffset)
            records.add(
                WeightRecord(
                    time = time,
                    zoneOffset = zoneOffset,
                    weight = Mass.kilograms(weightKg),
                    metadata = Metadata.manualEntry(
                        clientRecordId = "sh_wt_$uuid",
                        device = deviceFor(deviceMap, row["deviceuuid"])
                    )
                )
            )
            earliest = minInstant(earliest, time)
            latest = maxInstant(latest, time)
        }

        for (row in heightRows) {
            if (!isAllowedPackage(row["pkg_name"], options)) {
                skippedNonSamsung++
                continue
            }
            val time = SamsungCsvReader.parseUtcTimestamp(row["start_time"])
            val heightCm = row.getDouble("height")
            if (time == null || heightCm == null || !heightCm.isFinite() || heightCm !in 30.0..280.0) {
                skippedInvalid++
                continue
            }
            if (time.isAfter(options.cutoffInstant)) {
                skippedFuture++
                continue
            }
            val uuid = row["datauuid"] ?: "${time.toEpochMilli()}"
            if (!seenHeightIds.add(uuid)) continue
            val zoneOffset = SamsungCsvReader.parseZoneOffset(row["time_offset"], inferredOffset)
            records.add(
                HeightRecord(
                    time = time,
                    zoneOffset = zoneOffset,
                    height = Length.meters(heightCm / 100.0),
                    metadata = Metadata.manualEntry(
                        clientRecordId = "sh_ht_$uuid",
                        device = deviceFor(deviceMap, row["deviceuuid"])
                    )
                )
            )
            earliest = minInstant(earliest, time)
            latest = maxInstant(latest, time)
        }

        return records to CategorySummary(
            category = MetricCategory.BODY,
            recordCount = records.size,
            primaryItemCount = records.size,
            earliest = earliest,
            latest = latest,
            skippedNonSamsung = skippedNonSamsung,
            skippedFuture = skippedFuture,
            skippedInvalid = skippedInvalid
        )
    }

    private fun parseHydration(
        rows: List<CsvRow>,
        deviceMap: Map<String, Device>,
        inferredOffset: ZoneOffset,
        options: ParseOptions
    ): Pair<List<Record>, CategorySummary> {
        val records = ArrayList<Record>()
        val seenIds = HashSet<String>()
        var earliest: Instant? = null
        var latest: Instant? = null
        var skippedNonSamsung = 0
        var skippedFuture = 0
        var skippedInvalid = 0

        for (row in rows) {
            if (!isAllowedPackage(row["pkg_name"], options)) {
                skippedNonSamsung++
                continue
            }
            val startTime = SamsungCsvReader.parseUtcTimestamp(row["start_time"])
            val amountMl = row.getDouble("amount")
            if (startTime == null || amountMl == null || !amountMl.isFinite() || amountMl <= 0.0 || amountMl > 20_000.0) {
                skippedInvalid++
                continue
            }
            if (!startTime.isBefore(options.cutoffInstant)) {
                skippedFuture++
                continue
            }
            val endTime = minInstant(startTime.plusSeconds(1L), options.cutoffInstant)
            if (!startTime.isBefore(endTime)) continue

            val uuid = row["datauuid"] ?: "${startTime.toEpochMilli()}"
            if (!seenIds.add(uuid)) continue
            val zoneOffset = SamsungCsvReader.parseZoneOffset(row["time_offset"], inferredOffset)

            records.add(
                HydrationRecord(
                    startTime = startTime,
                    startZoneOffset = zoneOffset,
                    endTime = endTime,
                    endZoneOffset = zoneOffset,
                    volume = Volume.milliliters(amountMl),
                    metadata = Metadata.manualEntry(
                        clientRecordId = "sh_wat_$uuid",
                        device = deviceFor(deviceMap, row["deviceuuid"])
                    )
                )
            )
            earliest = minInstant(earliest, startTime)
            latest = maxInstant(latest, endTime)
        }

        return records to CategorySummary(
            category = MetricCategory.HYDRATION,
            recordCount = records.size,
            primaryItemCount = records.size,
            earliest = earliest,
            latest = latest,
            skippedNonSamsung = skippedNonSamsung,
            skippedFuture = skippedFuture,
            skippedInvalid = skippedInvalid
        )
    }

    private fun minInstant(a: Instant?, b: Instant): Instant =
        if (a == null || b.isBefore(a)) b else a

    private fun maxInstant(a: Instant?, b: Instant): Instant =
        if (a == null || b.isAfter(a)) b else a

    companion object {
        const val SAMSUNG_HEALTH_PKG = "com.sec.android.app.shealth"
    }
}
