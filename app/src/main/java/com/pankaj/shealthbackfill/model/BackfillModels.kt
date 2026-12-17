package com.pankaj.shealthbackfill.model

import androidx.health.connect.client.records.Record
import java.time.Instant
import java.time.ZoneOffset

enum class MetricCategory(
    val label: String,
    val description: String,
    val defaultEnabled: Boolean = true
) {
    WORKOUTS(
        label = "Workouts & Routes",
        description = "Exercise sessions, continuous HR, speed, cadence, active calories, distance, and GPS routes"
    ),
    SLEEP(
        label = "Sleep & Stages",
        description = "Sleep sessions with Awake, Light, Deep, and REM stages"
    ),
    STEPS(
        label = "Steps & Daily Walking",
        description = "10-minute steps, non-workout walking distance, and non-workout active calories"
    ),
    HEART_RATE(
        label = "Heart Rate",
        description = "All-day hourly heart rate series (outside workouts with live HR)"
    ),
    SPO2(
        label = "Blood Oxygen (SpO2)",
        description = "Oxygen saturation readings (including sleep binning)"
    ),
    FLOORS(
        label = "Floors Climbed",
        description = "Floors climbed events"
    ),
    DAILY_CALORIES(
        label = "Daily Total Calories & BMR",
        description = "Daily total energy burned and resting metabolic rate (BMR)"
    ),
    BODY(
        label = "Weight & Height",
        description = "Body weight and height measurements"
    ),
    HYDRATION(
        label = "Water Intake",
        description = "Hydration logs"
    )
}

data class ParseOptions(
    val excludeNonSamsung: Boolean = true,
    val cutoffInstant: Instant = Instant.now(),
    val fallbackZoneOffset: ZoneOffset = ZoneOffset.of("+05:30")
)

data class CategorySummary(
    val category: MetricCategory,
    val recordCount: Int,
    val primaryItemCount: Int,
    val earliest: Instant?,
    val latest: Instant?,
    val skippedNonSamsung: Int = 0,
    val skippedFuture: Int = 0,
    val skippedInvalid: Int = 0
)

data class ParsedExport(
    val sourceName: String,
    val inferredZoneOffset: ZoneOffset,
    val recordsByCategory: Map<MetricCategory, List<Record>>,
    val summaries: Map<MetricCategory, CategorySummary>,
    val warnings: List<String>
) {
    val totalRecords: Int
        get() = recordsByCategory.values.sumOf { it.size }
}

enum class DuplicateCheckScope(val label: String) {
    ALL_OTHER_APPS("All existing apps"),
    SAMSUNG_HEALTH_ONLY("Samsung Health only"),
    OFF("Off (overwrite/upsert)")
}
