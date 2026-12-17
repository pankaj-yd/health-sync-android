package com.pankaj.shealthbackfill.ui

import android.app.Application
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.pankaj.shealthbackfill.hc.AvailabilityStatus
import com.pankaj.shealthbackfill.hc.BackfillProgress
import com.pankaj.shealthbackfill.hc.HealthConnectBackfillManager
import com.pankaj.shealthbackfill.model.DuplicateCheckScope
import com.pankaj.shealthbackfill.model.MetricCategory
import com.pankaj.shealthbackfill.model.ParseOptions
import com.pankaj.shealthbackfill.model.ParsedExport
import com.pankaj.shealthbackfill.parser.SamsungHealthZipParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

data class BackfillUiState(
    val hcAvailability: AvailabilityStatus = AvailabilityStatus.UNAVAILABLE,
    val grantedPermissions: Set<String> = emptySet(),
    val selectedCategories: Set<MetricCategory> = MetricCategory.entries.toSet(),
    val duplicateCheckScope: DuplicateCheckScope = DuplicateCheckScope.ALL_OTHER_APPS,
    val excludeNonSamsung: Boolean = true,
    val cutoffDateText: String = "",
    val cutoffDateError: String? = null,
    val stagedZipPath: String? = null,
    val stagedZipName: String? = null,
    val isParsing: Boolean = false,
    val parseError: String? = null,
    val parsedExport: ParsedExport? = null,
    val isImporting: Boolean = false,
    val isDeleting: Boolean = false,
    val deleteStatusMessage: String? = null,
    val progress: BackfillProgress? = null,
    val logs: List<String> = emptyList()
)

class BackfillViewModel(application: Application) : AndroidViewModel(application) {

    private val _uiState = MutableStateFlow(BackfillUiState())
    val uiState: StateFlow<BackfillUiState> = _uiState.asStateFlow()

    private val parser = SamsungHealthZipParser()
    private var importJob: Job? = null

    init {
        refreshHealthConnectStatus()
    }

    fun refreshHealthConnectStatus() {
        val ctx = getApplication<Application>()
        val status = HealthConnectBackfillManager.checkAvailability(ctx)
        _uiState.update { it.copy(hcAvailability = status) }
        if (status == AvailabilityStatus.AVAILABLE) {
            viewModelScope.launch {
                val granted = runCatching {
                    HealthConnectBackfillManager.getOrCreateClient(ctx)
                        .permissionController.getGrantedPermissions()
                }.getOrDefault(emptySet())
                _uiState.update { it.copy(grantedPermissions = granted) }
            }
        }
    }

    fun onPermissionsResult(granted: Set<String>) {
        _uiState.update { it.copy(grantedPermissions = granted) }
        appendLog("Health Connect permissions updated (${granted.size} granted).")
    }

    fun requiredPermissionsForSelection(): Set<String> =
        HealthConnectBackfillManager.requiredPermissions(
            categories = _uiState.value.selectedCategories,
            duplicateCheckScope = _uiState.value.duplicateCheckScope
        )

    fun allWritePermissions(): Set<String> =
        HealthConnectBackfillManager.allWritePermissions()

    fun hasAnyWritePermission(): Boolean =
        allWritePermissions().any { it in _uiState.value.grantedPermissions }

    fun hasMinimumPermissions(): Boolean {
        val neededWrite = HealthConnectBackfillManager.requiredPermissions(
            categories = _uiState.value.selectedCategories,
            duplicateCheckScope = DuplicateCheckScope.OFF
        )
        if (neededWrite.isEmpty()) return false
        val granted = _uiState.value.grantedPermissions
        // Route permission is optional; at least one selected write permission must be granted.
        return neededWrite.any { it in granted }
    }

    fun hasAllSelectedPermissions(): Boolean {
        val needed = requiredPermissionsForSelection()
        if (needed.isEmpty()) return false
        return _uiState.value.grantedPermissions.containsAll(needed)
    }

    fun onZipSelected(uri: Uri) {
        val ctx = getApplication<Application>()
        _uiState.update {
            it.copy(
                isParsing = true,
                parseError = null,
                progress = null
            )
        }
        viewModelScope.launch {
            try {
                val (stagedFile, displayName) = withContext(Dispatchers.IO) {
                    val name = resolveDisplayName(uri) ?: "samsung_health_export.zip"
                    val target = File(ctx.cacheDir, "samsung_health_export_staged.zip")
                    ctx.contentResolver.openInputStream(uri)?.use { input ->
                        FileOutputStream(target).use { output ->
                            input.copyTo(output, bufferSize = 64 * 1024)
                        }
                    } ?: error("Unable to open selected file stream.")
                    target to name
                }
                _uiState.update {
                    it.copy(
                        stagedZipPath = stagedFile.absolutePath,
                        stagedZipName = displayName
                    )
                }
                appendLog("Loaded ZIP: $displayName (${stagedFile.length() / 1024} KB)")
                parseStagedZip()
            } catch (t: Throwable) {
                _uiState.update {
                    it.copy(
                        isParsing = false,
                        parseError = "Failed to load ZIP: ${t.message}"
                    )
                }
                appendLog("Error loading ZIP: ${t.message}")
            }
        }
    }

    private fun resolveDisplayName(uri: Uri): String? {
        val ctx = getApplication<Application>()
        ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) return cursor.getString(idx)
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/')
    }

    fun setExcludeNonSamsung(exclude: Boolean) {
        _uiState.update { it.copy(excludeNonSamsung = exclude) }
        if (_uiState.value.stagedZipPath != null) {
            parseStagedZip()
        }
    }

    fun setCutoffDateText(text: String) {
        val trimmed = text.trim()
        val error = if (trimmed.isEmpty()) {
            null
        } else {
            runCatching { LocalDate.parse(trimmed) }.exceptionOrNull()?.let {
                "Use YYYY-MM-DD format (e.g., 2026-12-15)"
            }
        }
        _uiState.update { it.copy(cutoffDateText = text, cutoffDateError = error) }
        if (error == null && _uiState.value.stagedZipPath != null) {
            parseStagedZip()
        }
    }

    private fun computeCutoffInstant(): Instant {
        val raw = _uiState.value.cutoffDateText.trim()
        if (raw.isEmpty()) return Instant.now()
        val date = runCatching { LocalDate.parse(raw) }.getOrNull() ?: return Instant.now()
        val offset = _uiState.value.parsedExport?.inferredZoneOffset ?: ZoneOffset.of("+05:30")
        return date.atStartOfDay().toInstant(offset)
    }

    private fun parseStagedZip() {
        val path = _uiState.value.stagedZipPath ?: return
        val displayName = _uiState.value.stagedZipName ?: File(path).name
        val excludeNonSamsung = _uiState.value.excludeNonSamsung
        val cutoffInstant = computeCutoffInstant()

        _uiState.update { it.copy(isParsing = true, parseError = null) }
        viewModelScope.launch {
            try {
                val parsed = withContext(Dispatchers.IO) {
                    parser.parse(
                        zipFile = File(path),
                        sourceName = displayName,
                        options = ParseOptions(
                            excludeNonSamsung = excludeNonSamsung,
                            cutoffInstant = cutoffInstant
                        )
                    )
                }
                _uiState.update {
                    it.copy(
                        isParsing = false,
                        parsedExport = parsed,
                        parseError = null
                    )
                }
                appendLog("Parsed ${parsed.totalRecords} Health Connect records across ${parsed.summaries.count { (_, s) -> s.recordCount > 0 }} categories (tz=${parsed.inferredZoneOffset}).")
            } catch (t: Throwable) {
                _uiState.update {
                    it.copy(
                        isParsing = false,
                        parseError = "Parse failed: ${t.message}"
                    )
                }
                appendLog("Parse error: ${t.message}")
            }
        }
    }

    fun toggleCategory(category: MetricCategory) {
        _uiState.update { state ->
            val updated = state.selectedCategories.toMutableSet()
            if (!updated.add(category)) updated.remove(category)
            state.copy(selectedCategories = updated)
        }
    }

    fun selectAllCategories() {
        _uiState.update { it.copy(selectedCategories = MetricCategory.entries.toSet()) }
    }

    fun selectWorkoutsAndSleepOnly() {
        _uiState.update {
            it.copy(selectedCategories = setOf(MetricCategory.WORKOUTS, MetricCategory.SLEEP))
        }
    }

    fun setDuplicateCheckScope(scope: DuplicateCheckScope) {
        _uiState.update { it.copy(duplicateCheckScope = scope) }
    }

    fun startBackfill() {
        val state = _uiState.value
        val parsed = state.parsedExport ?: return
        if (state.isImporting || state.isDeleting) return
        if (state.hcAvailability != AvailabilityStatus.AVAILABLE) return

        val ctx = getApplication<Application>()
        val client = HealthConnectBackfillManager.getOrCreateClient(ctx)

        importJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isImporting = true,
                    progress = BackfillProgress("Starting...", 0, parsed.totalRecords, 0, 0, 0, 0)
                )
            }
            appendLog(
                "Starting backfill (${state.duplicateCheckScope.label}) for " +
                    "${state.selectedCategories.joinToString { it.label }}..."
            )
            try {
                val finalProgress = withContext(Dispatchers.IO) {
                    HealthConnectBackfillManager.insertBackfill(
                        client = client,
                        parsed = parsed,
                        selectedCategories = state.selectedCategories,
                        ownPackageName = ctx.packageName,
                        duplicateCheckScope = state.duplicateCheckScope,
                        onProgress = { p ->
                            _uiState.update { it.copy(progress = p) }
                        },
                        onLog = { msg -> appendLog(msg) }
                    )
                }
                _uiState.update {
                    it.copy(
                        isImporting = false,
                        progress = finalProgress
                    )
                }
                appendLog(
                    "Backfill finished: ${finalProgress.writtenRecords} written, " +
                        "${finalProgress.skippedExistingRecords} skipped (already in HC), " +
                        "${finalProgress.failedRecords} failed, " +
                        "${finalProgress.skippedPermissionRecords} skipped (missing perm)."
                )
            } catch (_: CancellationException) {
                _uiState.update { it.copy(isImporting = false) }
                appendLog("Backfill cancelled by user.")
            } catch (t: Throwable) {
                _uiState.update { it.copy(isImporting = false) }
                appendLog("Backfill aborted with error: ${t.message}")
            }
        }
    }

    fun cancelBackfill() {
        importJob?.cancel()
    }

    fun deleteOwnImportedData(categories: Set<MetricCategory> = MetricCategory.entries.toSet()) {
        val state = _uiState.value
        if (state.isImporting || state.isDeleting) return
        if (state.hcAvailability != AvailabilityStatus.AVAILABLE) return
        if (categories.isEmpty()) return

        val ctx = getApplication<Application>()
        val client = HealthConnectBackfillManager.getOrCreateClient(ctx)

        viewModelScope.launch {
            _uiState.update { it.copy(isDeleting = true, deleteStatusMessage = null) }
            val scopeLabel = if (categories.size == MetricCategory.entries.size) {
                "all data types"
            } else {
                categories.joinToString { it.label }
            }
            appendLog("Deleting Health Sync records from Health Connect ($scopeLabel)...")
            try {
                val res = withContext(Dispatchers.IO) {
                    HealthConnectBackfillManager.deleteOwnImportedData(client, categories) { msg ->
                        appendLog(msg)
                    }
                }
                val summary = if (res.clearedTypes == 0 && res.skippedPermissionTypes > 0 && res.failedTypes == 0) {
                    "No write permissions granted — tap Grant Permissions first, then retry delete."
                } else {
                    buildString {
                        append("Deleted Health Sync data across ${res.clearedTypes} data type(s)")
                        if (res.skippedPermissionTypes > 0) {
                            append(" (${res.skippedPermissionTypes} skipped: missing permission)")
                        }
                        if (res.failedTypes > 0) {
                            append(" (${res.failedTypes} failed)")
                        }
                        append(".")
                    }
                }
                _uiState.update { it.copy(deleteStatusMessage = summary) }
                appendLog(summary)
            } catch (t: Throwable) {
                val msg = "Cleanup error: ${t.message}"
                _uiState.update { it.copy(deleteStatusMessage = msg) }
                appendLog(msg)
            } finally {
                _uiState.update { it.copy(isDeleting = false) }
            }
        }
    }

    private fun appendLog(line: String) {
        _uiState.update { state ->
            val next = (state.logs + line).takeLast(200)
            state.copy(logs = next)
        }
    }
}
