package com.pankaj.shealthbackfill.parser

import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

class CsvRow(
    private val headers: List<String>,
    private val values: List<String>
) {
    private val exactIndex: Map<String, Int> by lazy {
        buildMap {
            headers.forEachIndexed { idx, h ->
                if (h.isNotEmpty() && !containsKey(h)) put(h, idx)
            }
        }
    }

    operator fun get(columnOrSuffix: String): String? {
        val idx = exactIndex[columnOrSuffix] ?: run {
            val dotSuffix = ".$columnOrSuffix"
            headers.indexOfFirst { it.endsWith(dotSuffix) }.takeIf { it >= 0 }
        } ?: return null
        if (idx >= values.size) return null
        val v = values[idx].trim()
        return v.ifEmpty { null }
    }

    fun getDouble(columnOrSuffix: String): Double? = get(columnOrSuffix)?.toDoubleOrNull()

    fun getLong(columnOrSuffix: String): Long? = get(columnOrSuffix)?.toLongOrNull()

    fun getInt(columnOrSuffix: String): Int? = get(columnOrSuffix)?.toIntOrNull()
}

object SamsungCsvReader {

    private val UTC_FMT_MILLIS: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
    private val UTC_FMT_SEC: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.US)
    private val UTC_FMT_DATE: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyy-MM-dd", Locale.US)

    fun read(inputStream: InputStream): List<CsvRow> {
        val reader = BufferedReader(InputStreamReader(inputStream, StandardCharsets.UTF_8))
        val firstLineRaw = reader.readLine() ?: return emptyList()
        val firstLine = stripBom(firstLineRaw)
        if (firstLine.isBlank()) return emptyList()

        val firstFields = parseCsvLine(firstLine)
        val secondLineRaw = reader.readLine() ?: return emptyList()
        val secondFields = parseCsvLine(secondLineRaw)

        // Samsung Health CSVs typically place a 2-3 column metadata row on line 1
        // (e.g. "com.samsung.shealth.exercise,7014003,18") before the real header row.
        val isSamsungMetaLine = firstFields.isNotEmpty() &&
            firstFields[0].startsWith("com.samsung.") &&
            firstFields.size < secondFields.size

        val headers: List<String>
        val pendingFirstData: List<String>?
        if (isSamsungMetaLine) {
            headers = secondFields
            pendingFirstData = null
        } else {
            headers = firstFields
            pendingFirstData = secondFields
        }

        val rows = ArrayList<CsvRow>()
        if (pendingFirstData != null && pendingFirstData.any { it.isNotBlank() }) {
            rows.add(CsvRow(headers, pendingFirstData))
        }

        while (true) {
            val line = reader.readLine() ?: break
            if (line.isBlank()) continue
            val fields = parseCsvLine(line)
            if (fields.isEmpty()) continue
            rows.add(CsvRow(headers, fields))
        }
        return rows
    }

    private fun stripBom(line: String): String =
        if (line.startsWith("\uFEFF")) line.substring(1) else line

    fun parseCsvLine(line: String): List<String> {
        val result = ArrayList<String>()
        val sb = StringBuilder()
        var inQuotes = false
        var i = 0
        while (i < line.length) {
            val c = line[i]
            if (inQuotes) {
                if (c == '"') {
                    if (i + 1 < line.length && line[i + 1] == '"') {
                        sb.append('"')
                        i++
                    } else {
                        inQuotes = false
                    }
                } else {
                    sb.append(c)
                }
            } else {
                when (c) {
                    '"' -> inQuotes = true
                    ',' -> {
                        result.add(sb.toString())
                        sb.setLength(0)
                    }
                    else -> sb.append(c)
                }
            }
            i++
        }
        result.add(sb.toString())
        return result
    }

    fun parseUtcTimestamp(raw: String?): Instant? {
        val text = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        text.toLongOrNull()?.let { num ->
            return if (num > 1_000_000_000_000L) Instant.ofEpochMilli(num) else Instant.ofEpochSecond(num)
        }
        return runCatching {
            Instant.parse(text)
        }.getOrElse {
            runCatching {
                LocalDateTime.parse(text, UTC_FMT_MILLIS).toInstant(ZoneOffset.UTC)
            }.getOrElse {
                runCatching {
                    LocalDateTime.parse(text, UTC_FMT_SEC).toInstant(ZoneOffset.UTC)
                }.getOrNull()
            }
        }
    }

    fun parseLocalDayMidnight(raw: String?, zoneOffset: ZoneOffset): Instant? {
        val text = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        text.toLongOrNull()?.let { ms ->
            return Instant.ofEpochMilli(ms)
        }
        val localDate = runCatching {
            LocalDateTime.parse(text, UTC_FMT_MILLIS).toLocalDate()
        }.getOrElse {
            runCatching {
                LocalDateTime.parse(text, UTC_FMT_SEC).toLocalDate()
            }.getOrElse {
                runCatching {
                    LocalDate.parse(text.take(10), UTC_FMT_DATE)
                }.getOrNull()
            }
        } ?: return null

        return localDate.atStartOfDay().toInstant(zoneOffset)
    }

    fun parseZoneOffset(raw: String?, fallback: ZoneOffset): ZoneOffset {
        val text = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return fallback
        val normalized = text.removePrefix("UTC").removePrefix("GMT").trim()
        if (normalized.isEmpty()) return ZoneOffset.UTC
        val m = Regex("^([+-])(\\d{2}):?(\\d{2})$").matchEntire(normalized)
        if (m != null) {
            val sign = if (m.groupValues[1] == "-") -1 else 1
            val hours = m.groupValues[2].toInt()
            val mins = m.groupValues[3].toInt()
            return runCatching {
                ZoneOffset.ofHoursMinutes(sign * hours, sign * mins)
            }.getOrDefault(fallback)
        }
        return runCatching { ZoneOffset.of(normalized) }.getOrDefault(fallback)
    }
}
