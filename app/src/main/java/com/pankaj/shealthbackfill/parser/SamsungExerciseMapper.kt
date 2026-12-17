package com.pankaj.shealthbackfill.parser

import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.metadata.Device

object SamsungExerciseMapper {

    private val STRENGTH_KEYWORDS = listOf(
        "push", "pull", "leg", "abs", "shoulder", "chest", "back",
        "arm", "bicep", "tricep", "weight", "gym", "strength", "lift",
        "squat", "deadlift", "bench", "core"
    )

    fun mapExerciseType(samsungTypeCode: Int, title: String?): Int {
        return when (samsungTypeCode) {
            1001 -> ExerciseSessionRecord.EXERCISE_TYPE_WALKING
            1002 -> ExerciseSessionRecord.EXERCISE_TYPE_RUNNING
            1003, 13001 -> ExerciseSessionRecord.EXERCISE_TYPE_HIKING
            11007, 11001, 11002, 11003 -> ExerciseSessionRecord.EXERCISE_TYPE_BIKING
            14001 -> ExerciseSessionRecord.EXERCISE_TYPE_SWIMMING_POOL
            14002 -> ExerciseSessionRecord.EXERCISE_TYPE_SWIMMING_OPEN_WATER
            15001 -> ExerciseSessionRecord.EXERCISE_TYPE_STAIR_CLIMBING_MACHINE
            15002 -> ExerciseSessionRecord.EXERCISE_TYPE_WEIGHTLIFTING
            15003 -> ExerciseSessionRecord.EXERCISE_TYPE_BIKING_STATIONARY
            15004 -> ExerciseSessionRecord.EXERCISE_TYPE_ROWING_MACHINE
            15005 -> ExerciseSessionRecord.EXERCISE_TYPE_RUNNING_TREADMILL
            15006 -> ExerciseSessionRecord.EXERCISE_TYPE_ELLIPTICAL
            8001, 8002, 8003 -> ExerciseSessionRecord.EXERCISE_TYPE_DANCING
            9001 -> ExerciseSessionRecord.EXERCISE_TYPE_PILATES
            9002 -> ExerciseSessionRecord.EXERCISE_TYPE_YOGA
            7001, 7002 -> ExerciseSessionRecord.EXERCISE_TYPE_BOXING
            7003 -> ExerciseSessionRecord.EXERCISE_TYPE_MARTIAL_ARTS
            2001 -> ExerciseSessionRecord.EXERCISE_TYPE_BADMINTON
            2002 -> ExerciseSessionRecord.EXERCISE_TYPE_TENNIS
            2003 -> ExerciseSessionRecord.EXERCISE_TYPE_TABLE_TENNIS
            2004 -> ExerciseSessionRecord.EXERCISE_TYPE_SQUASH
            3001 -> ExerciseSessionRecord.EXERCISE_TYPE_SOCCER
            3002 -> ExerciseSessionRecord.EXERCISE_TYPE_BASKETBALL
            3003 -> ExerciseSessionRecord.EXERCISE_TYPE_BASEBALL
            4001 -> ExerciseSessionRecord.EXERCISE_TYPE_GOLF
            10001, 10002 -> ExerciseSessionRecord.EXERCISE_TYPE_STRETCHING
            10003 -> ExerciseSessionRecord.EXERCISE_TYPE_CALISTHENICS
            0 -> {
                val lower = title.orEmpty().lowercase()
                if (STRENGTH_KEYWORDS.any { lower.contains(it) }) {
                    ExerciseSessionRecord.EXERCISE_TYPE_STRENGTH_TRAINING
                } else {
                    ExerciseSessionRecord.EXERCISE_TYPE_OTHER_WORKOUT
                }
            }
            else -> ExerciseSessionRecord.EXERCISE_TYPE_OTHER_WORKOUT
        }
    }

    fun defaultTitleFor(samsungTypeCode: Int, existingTitle: String?): String? {
        if (!existingTitle.isNullOrBlank()) return existingTitle.trim()
        return when (samsungTypeCode) {
            1001 -> "Walking"
            1002 -> "Running"
            15002 -> "Weight training"
            15003 -> "Exercise bike"
            15004 -> "Rowing machine"
            15005 -> "Treadmill"
            15006 -> "Elliptical"
            8002 -> "Dancing"
            9001 -> "Pilates"
            9002 -> "Yoga"
            else -> null
        }
    }

    fun mapDevice(
        manufacturer: String?,
        model: String?,
        deviceGroup: String?,
        name: String?
    ): Device {
        val mfg = manufacturer?.takeIf {
            it.isNotBlank() && it != "Combined" && it != "all_target"
        } ?: "Samsung"
        val mdl = model?.takeIf {
            it.isNotBlank() && it != "Combined" && it != "all_target"
        } ?: name?.takeIf { it.isNotBlank() }

        val type = when {
            deviceGroup == "360003" -> {
                if (name?.contains("Watch", ignoreCase = true) == true ||
                    mdl?.startsWith("SM-R8", ignoreCase = true) == true ||
                    mdl?.startsWith("SM-R9", ignoreCase = true) == true ||
                    mdl?.startsWith("SM-L", ignoreCase = true) == true
                ) {
                    Device.TYPE_WATCH
                } else {
                    Device.TYPE_FITNESS_BAND
                }
            }
            deviceGroup == "360001" -> Device.TYPE_PHONE
            mdl?.startsWith("SM-R3", ignoreCase = true) == true -> Device.TYPE_FITNESS_BAND
            mdl?.startsWith("SM-S", ignoreCase = true) == true -> Device.TYPE_PHONE
            else -> Device.TYPE_UNKNOWN
        }

        return Device(
            type = type,
            manufacturer = mfg,
            model = mdl
        )
    }
}
