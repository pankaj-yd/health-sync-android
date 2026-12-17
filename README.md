# Health Sync (Android)

An offline Android app (Jetpack Compose + Health Connect SDK `1.1.0`) for backfilling historical health and fitness data into Android Health Connect. **Currently supports Samsung Health personal data exports (`.zip`).**

## Supported Data (Samsung Health Export → Health Connect)

- **Workouts & Routes**: `ExerciseSessionRecord`, GPS `ExerciseRoute`, continuous workout `HeartRateRecord` (~10s resolution from `live_data`), `SpeedRecord`, `StepsCadenceRecord`, `ActiveCaloriesBurnedRecord`, and `DistanceRecord`
- **Sleep & Stages**: `SleepSessionRecord` with Awake, Light, Deep, and REM stages, plus Samsung Sleep Score and Efficiency preserved in session `notes`
- **Steps & Daily Walking**: 10-minute `StepsRecord` bins along with non-workout walking `DistanceRecord` and `ActiveCaloriesBurnedRecord`
- **Heart Rate**: All-day hourly `HeartRateRecord` series (automatically suppressing coarse 1-minute samples during workouts that have continuous live HR)
- **Blood Oxygen (SpO2)**: `OxygenSaturationRecord` (including continuous sleep SpO2 binning)
- **Floors Climbed**: `FloorsClimbedRecord`
- **Daily Total Calories & BMR**: `TotalCaloriesBurnedRecord` and `BasalMetabolicRateRecord`
- **Body Measurements**: `WeightRecord` and `HeightRecord`
- **Water Intake**: `HydrationRecord`

## Features

- **In-place ZIP streaming** via `ZipFile` (reads both CSVs and linked JSON files directly without unpacking thousands of JSON files to storage).
- **Read-before-write duplicate checking**:
  - Choose between **All existing apps** (default), **Samsung Health only**, or **Off (overwrite/upsert)**.
  - Uses Health Connect `READ_*` and `READ_HEALTH_DATA_HISTORY` permissions (with automatic 29-day fallback if past-data read permission is not granted), interval-tree overlap matching, and ±30s binary-search trimming for `HeartRateRecord` samples.
- **Safe filtering**:
  - Optionally excludes non-Samsung rows already stored inside Samsung Health (e.g., `com.fitbit.FitbitMobile`, `com.google.android.apps.fitness`).
  - Filters corrupted future timestamps and invalid records.
  - Supports an optional local cutoff date to import only history prior to a chosen date.
- **Idempotent upserts & resilient batching**: deterministic `clientRecordId` values, chunked writes with exponential backoff, and per-record fallback.
- **Rollback safety**: built-in **Delete Health Sync Data** card removes only Health Connect records written by this app.

## Why Export ZIP Is Used (vs. On-Device Samsung SDK)

Reading directly from Samsung Health on-device requires Samsung's proprietary `samsung-health-data-api` AAR, which is not distributed on Maven Central, cannot be redistributed under Samsung's SDK license, and requires Samsung Partner Approval or enabling Samsung Health Developer Mode.

## Building & Testing

```bash
./gradlew testDebugUnitTest
./gradlew assembleRelease
```

Release APK output: `app/build/outputs/apk/release/app-release.apk`.
