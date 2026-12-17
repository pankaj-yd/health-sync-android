package com.pankaj.shealthbackfill

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.health.connect.client.PermissionController
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.pankaj.shealthbackfill.hc.AvailabilityStatus
import com.pankaj.shealthbackfill.hc.HealthConnectBackfillManager
import com.pankaj.shealthbackfill.model.CategorySummary
import com.pankaj.shealthbackfill.model.DuplicateCheckScope
import com.pankaj.shealthbackfill.model.MetricCategory
import com.pankaj.shealthbackfill.ui.BackfillUiState
import com.pankaj.shealthbackfill.ui.BackfillViewModel
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val AppColorScheme = lightColorScheme(
    primary = Color(0xFF0F766E),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFCCFBF1),
    onPrimaryContainer = Color(0xFF134E4A),
    secondary = Color(0xFF0284C7),
    surfaceVariant = Color(0xFFF1F5F9)
)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val openedFromRationale = intent?.action == "androidx.health.ACTION_SHOW_PERMISSIONS_RATIONALE" ||
            intent?.action == "android.intent.action.VIEW_PERMISSION_USAGE"
        setContent {
            MaterialTheme(colorScheme = AppColorScheme) {
                BackfillScreen(showRationaleInitial = openedFromRationale)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun BackfillScreen(
    showRationaleInitial: Boolean = false,
    vm: BackfillViewModel = viewModel()
) {
    val state by vm.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    var showRationaleDialog by remember { mutableStateOf(showRationaleInitial) }
    var deleteCategoriesPendingConfirm by remember { mutableStateOf<Set<MetricCategory>?>(null) }

    DisposableEffect(lifecycleOwner) {
        val obs = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                vm.refreshHealthConnectStatus()
            }
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }

    val zipPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            vm.onZipSelected(uri)
        }
    }

    val hcPermissionLauncher = rememberLauncherForActivityResult(
        contract = PermissionController.createRequestPermissionResultContract()
    ) { granted ->
        vm.onPermissionsResult(granted)
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Health Sync", fontWeight = FontWeight.SemiBold) },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                    titleContentColor = MaterialTheme.colorScheme.onPrimaryContainer
                )
            )
        }
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item { Spacer(modifier = Modifier.height(4.dp)) }

            // Health Connect Status + Google Health Setup Card
            item {
                HealthConnectStatusCard(
                    state = state,
                    onOpenHealthConnect = {
                        context.startActivity(HealthConnectBackfillManager.openHealthConnectIntent(context))
                    },
                    onUpdateHealthConnect = {
                        context.startActivity(HealthConnectBackfillManager.openPlayStoreUpdateIntent(context))
                    },
                    onShowRationale = { showRationaleDialog = true }
                )
            }

            // Google Health historical sync guide
            item {
                GoogleHealthGuideCard()
            }

            // Step 1: Select ZIP + Filters
            item {
                ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(
                            "Step 1 · Select Samsung Health Export ZIP",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            "In Samsung Health: Settings → Download personal data, then pick the exported .zip file.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )

                        Button(
                            onClick = {
                                zipPickerLauncher.launch(arrayOf("application/zip", "application/octet-stream", "*/*"))
                            },
                            enabled = !state.isParsing && !state.isImporting,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                if (state.stagedZipName == null) "Pick Samsung Health Export (.zip)"
                                else "Change ZIP (${state.stagedZipName})"
                            )
                        }

                        if (state.isParsing) {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                            Text("Parsing CSV & JSON files inside ZIP...", style = MaterialTheme.typography.bodySmall)
                        }

                        state.parseError?.let { err ->
                            Text(
                                text = err,
                                color = MaterialTheme.colorScheme.error,
                                style = MaterialTheme.typography.bodySmall
                            )
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                                Text(
                                    "Exclude non-Samsung rows (Fitbit / Google Fit)",
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium
                                )
                                Text(
                                    "Prevents duplicating records already synced by Fitbit or Google Fit.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Switch(
                                checked = state.excludeNonSamsung,
                                onCheckedChange = { vm.setExcludeNonSamsung(it) },
                                enabled = !state.isImporting && !state.isParsing
                            )
                        }

                        Text(
                            "Optional cutoff date (skip records on/after this local date):",
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.Medium
                        )
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilterChip(
                                selected = state.cutoffDateText.isBlank(),
                                onClick = { vm.setCutoffDateText("") },
                                enabled = !state.isImporting && !state.isParsing,
                                label = { Text("All past dates") }
                            )
                            FilterChip(
                                selected = state.cutoffDateText.trim() == "2026-12-15",
                                onClick = { vm.setCutoffDateText("2026-12-15") },
                                enabled = !state.isImporting && !state.isParsing,
                                label = { Text("Before Dec 15, 2026") }
                            )
                        }
                        OutlinedTextField(
                            value = state.cutoffDateText,
                            onValueChange = { vm.setCutoffDateText(it) },
                            label = { Text("Custom cutoff date (YYYY-MM-DD, blank = none)") },
                            singleLine = true,
                            isError = state.cutoffDateError != null,
                            supportingText = state.cutoffDateError?.let { msg -> { Text(msg) } },
                            enabled = !state.isImporting && !state.isParsing,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Text(
                            "Skip records already in Health Connect:",
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.Medium
                        )
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            DuplicateCheckScope.entries.forEach { scope ->
                                FilterChip(
                                    selected = state.duplicateCheckScope == scope,
                                    onClick = { vm.setDuplicateCheckScope(scope) },
                                    enabled = !state.isImporting && !state.isDeleting,
                                    label = { Text(scope.label) }
                                )
                            }
                        }
                        if (state.duplicateCheckScope != DuplicateCheckScope.OFF) {
                            Text(
                                "Reads existing Health Connect data (and past data) to skip overlaps before inserting.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }

            // Step 2: Parsed Summary & Category Selection
            state.parsedExport?.let { parsed ->
                item {
                    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                "Step 2 · Review & Select Metrics (${parsed.totalRecords} total records)",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                "Detected timezone offset: ${parsed.inferredZoneOffset}. Re-running uses deterministic IDs so duplicates are never created.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )

                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(
                                    onClick = { vm.selectAllCategories() },
                                    enabled = !state.isImporting
                                ) {
                                    Text("Select All")
                                }
                                OutlinedButton(
                                    onClick = { vm.selectWorkoutsAndSleepOnly() },
                                    enabled = !state.isImporting
                                ) {
                                    Text("Workouts & Sleep Only")
                                }
                            }

                            if (parsed.warnings.isNotEmpty()) {
                                Card(
                                    colors = CardDefaults.cardColors(
                                        containerColor = MaterialTheme.colorScheme.surfaceVariant
                                    )
                                ) {
                                    Column(modifier = Modifier.padding(10.dp)) {
                                        Text(
                                            "Filtered entries:",
                                            style = MaterialTheme.typography.labelMedium,
                                            fontWeight = FontWeight.Bold
                                        )
                                        parsed.warnings.forEach { w ->
                                            Text("• $w", style = MaterialTheme.typography.bodySmall)
                                        }
                                    }
                                }
                            }

                            MetricCategory.entries.forEach { cat ->
                                val summary = parsed.summaries[cat]
                                CategoryCheckboxRow(
                                    category = cat,
                                    summary = summary,
                                    checked = cat in state.selectedCategories,
                                    enabled = !state.isImporting,
                                    onToggle = { vm.toggleCategory(cat) }
                                )
                            }
                        }
                    }
                }

                // Step 3: Permissions & Execution
                item {
                    val neededPerms = vm.requiredPermissionsForSelection()
                    val grantedCount = neededPerms.count { it in state.grantedPermissions }
                    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Text(
                                "Step 3 · Grant Permissions & Backfill",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold
                            )
                            val permLabel = if (state.duplicateCheckScope != DuplicateCheckScope.OFF) {
                                "Health Connect permissions granted (Read + Write): $grantedCount / ${neededPerms.size}"
                            } else {
                                "Health Connect write permissions granted: $grantedCount / ${neededPerms.size}"
                            }
                            Text(
                                permLabel,
                                style = MaterialTheme.typography.bodySmall
                            )

                            OutlinedButton(
                                onClick = {
                                    if (neededPerms.isNotEmpty()) {
                                        hcPermissionLauncher.launch(neededPerms)
                                    }
                                },
                                enabled = state.hcAvailability == AvailabilityStatus.AVAILABLE &&
                                    neededPerms.isNotEmpty() && !state.isImporting,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(
                                    if (vm.hasAllSelectedPermissions()) "All Selected Permissions Granted"
                                    else "Grant Health Connect Permissions"
                                )
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Button(
                                    onClick = { vm.startBackfill() },
                                    enabled = state.hcAvailability == AvailabilityStatus.AVAILABLE &&
                                        vm.hasMinimumPermissions() &&
                                        !state.isImporting &&
                                        !state.isDeleting &&
                                        parsed.totalRecords > 0,
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Text(if (state.isImporting) "Backfilling..." else "Start Backfill")
                                }

                                if (state.isImporting) {
                                    OutlinedButton(onClick = { vm.cancelBackfill() }) {
                                        Text("Cancel")
                                    }
                                }
                            }

                            state.progress?.let { p ->
                                val fraction = if (p.totalRecords > 0) {
                                    (p.processedRecords.toFloat() / p.totalRecords.toFloat()).coerceIn(0f, 1f)
                                } else 0f
                                LinearProgressIndicator(
                                    progress = { fraction },
                                    modifier = Modifier.fillMaxWidth()
                                )
                                Text(
                                    "${p.currentCategory}: ${p.processedRecords}/${p.totalRecords} " +
                                        "(written=${p.writtenRecords}, skippedExisting=${p.skippedExistingRecords}, " +
                                        "failed=${p.failedRecords}, skippedPerm=${p.skippedPermissionRecords})",
                                    style = MaterialTheme.typography.bodySmall
                                )
                            }
                        }
                    }
                }
            }

            // Always-visible Manage / Delete Health Sync Data card (works even without loading a ZIP)
            item {
                val allPerms = vm.allWritePermissions()
                val grantedAllCount = allPerms.count { it in state.grantedPermissions }
                ManageDataCard(
                    hcAvailable = state.hcAvailability == AvailabilityStatus.AVAILABLE,
                    isBusy = state.isImporting || state.isDeleting,
                    isDeleting = state.isDeleting,
                    grantedCount = grantedAllCount,
                    totalPermissions = allPerms.size,
                    hasAnyPermission = vm.hasAnyWritePermission(),
                    selectedCategoryCount = if (state.parsedExport != null &&
                        state.selectedCategories.isNotEmpty() &&
                        state.selectedCategories.size < MetricCategory.entries.size
                    ) state.selectedCategories.size else null,
                    deleteStatusMessage = state.deleteStatusMessage,
                    onGrantPermissions = { hcPermissionLauncher.launch(allPerms) },
                    onDeleteAll = { deleteCategoriesPendingConfirm = MetricCategory.entries.toSet() },
                    onDeleteSelected = { deleteCategoriesPendingConfirm = state.selectedCategories },
                    onOpenHealthConnect = {
                        context.startActivity(HealthConnectBackfillManager.openHealthConnectIntent(context))
                    }
                )
            }

            if (state.logs.isNotEmpty()) {
                item {
                    Text(
                        "Activity Log",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                }
                items(state.logs.asReversed().take(50)) { line ->
                    Text(
                        text = line,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace
                    )
                }
            }

            item { Spacer(modifier = Modifier.height(24.dp)) }
        }
    }

    if (showRationaleDialog) {
        AlertDialog(
            onDismissRequest = { showRationaleDialog = false },
            title = { Text("Why Health Connect Permissions Are Needed") },
            text = {
                Text(
                    "Health Sync runs completely offline on your phone. " +
                        "It reads the Samsung Health export ZIP file you pick and writes your historical " +
                        "workouts, GPS routes, sleep sessions, steps, heart rate, SpO2, floors, calories, " +
                        "body measurements, and water intake into Android Health Connect so Google Health " +
                        "and other apps can access your full history. No data leaves your device."
                )
            },
            confirmButton = {
                TextButton(onClick = { showRationaleDialog = false }) {
                    Text("Got it")
                }
            }
        )
    }

    deleteCategoriesPendingConfirm?.let { catsToDelete ->
        val isAll = catsToDelete.size == MetricCategory.entries.size
        val scopeDesc = if (isAll) {
            "ALL Health Connect records written by this Health Sync app"
        } else {
            "Health Sync records for: ${catsToDelete.joinToString { it.label }}"
        }
        AlertDialog(
            onDismissRequest = { deleteCategoriesPendingConfirm = null },
            title = { Text("Delete Health Sync Data?") },
            text = {
                Text(
                    "This permanently deletes $scopeDesc from Health Connect.\n\n" +
                        "Records written by Samsung Health, Fitbit, or other apps will NOT be touched."
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        deleteCategoriesPendingConfirm = null
                        vm.deleteOwnImportedData(catsToDelete)
                    }
                ) {
                    Text("Delete", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { deleteCategoriesPendingConfirm = null }) {
                    Text("Cancel")
                }
            }
        )
    }
}

@Composable
private fun HealthConnectStatusCard(
    state: BackfillUiState,
    onOpenHealthConnect: () -> Unit,
    onUpdateHealthConnect: () -> Unit,
    onShowRationale: () -> Unit
) {
    val (label, containerColor) = when (state.hcAvailability) {
        AvailabilityStatus.AVAILABLE -> "Health Connect Ready" to MaterialTheme.colorScheme.primaryContainer
        AvailabilityStatus.UPDATE_REQUIRED -> "Health Connect Update Required" to Color(0xFFFEF3C7)
        AvailabilityStatus.UNAVAILABLE -> "Health Connect Unavailable on Device" to Color(0xFFFEE2E2)
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = containerColor)
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(label, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (state.hcAvailability == AvailabilityStatus.AVAILABLE) {
                    TextButton(onClick = onOpenHealthConnect) {
                        Text("Open Health Connect")
                    }
                } else if (state.hcAvailability == AvailabilityStatus.UPDATE_REQUIRED) {
                    Button(onClick = onUpdateHealthConnect) {
                        Text("Install / Update Health Connect")
                    }
                }
                TextButton(onClick = onShowRationale) {
                    Text("Privacy Info")
                }
            }
        }
    }
}

@Composable
private fun GoogleHealthGuideCard() {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                "To view ALL historical data in Google Health",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                "1. After backfill finishes, open Health Connect → App permissions → Google Health (Fitbit).\n" +
                    "2. Enable Allow all, plus toggle ON \"Access past data\" (reads >30 days old) and \"Access data in the background\".\n" +
                    "3. Open Google Health and refresh — historical sleep & workouts sync into your timeline.",
                style = MaterialTheme.typography.bodySmall
            )
        }
    }
}

@Composable
private fun ManageDataCard(
    hcAvailable: Boolean,
    isBusy: Boolean,
    isDeleting: Boolean,
    grantedCount: Int,
    totalPermissions: Int,
    hasAnyPermission: Boolean,
    selectedCategoryCount: Int?,
    deleteStatusMessage: String?,
    onGrantPermissions: () -> Unit,
    onDeleteAll: () -> Unit,
    onDeleteSelected: () -> Unit,
    onOpenHealthConnect: () -> Unit
) {
    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                "Manage / Delete Health Sync Data",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                "Remove Health Connect records written by this Health Sync app without touching Samsung Health or Fitbit data. Works anytime, even without loading a ZIP.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                "Write permissions granted: $grantedCount / $totalPermissions",
                style = MaterialTheme.typography.bodySmall
            )

            if (grantedCount < totalPermissions) {
                OutlinedButton(
                    onClick = onGrantPermissions,
                    enabled = hcAvailable && !isBusy,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Grant Permissions to Delete")
                }
            }

            Button(
                onClick = onDeleteAll,
                enabled = hcAvailable && !isBusy && hasAnyPermission,
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error,
                    contentColor = Color.White
                ),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    if (isDeleting) "Deleting Health Sync Data..."
                    else "Delete All Health Sync Data from Health Connect"
                )
            }

            if (selectedCategoryCount != null) {
                OutlinedButton(
                    onClick = onDeleteSelected,
                    enabled = hcAvailable && !isBusy && hasAnyPermission,
                    colors = ButtonDefaults.outlinedButtonColors(
                        contentColor = MaterialTheme.colorScheme.error
                    ),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Delete Selected Categories Only ($selectedCategoryCount)")
                }
            }

            deleteStatusMessage?.let { msg ->
                Text(
                    text = msg,
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.primary
                )
            }

            Text(
                "Note: Android only allows an app to delete records it created. To delete records from another app (such as Samsung Health, Fitbit, or Play Store Health Sync), open Health Connect → Manage data.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            TextButton(onClick = onOpenHealthConnect) {
                Text("Open Health Connect")
            }
        }
    }
}

@Composable
private fun CategoryCheckboxRow(
    category: MetricCategory,
    summary: CategorySummary?,
    checked: Boolean,
    enabled: Boolean,
    onToggle: () -> Unit
) {
    val dateFmt = remember {
        DateTimeFormatter.ofPattern("yyyy-MM-dd").withZone(ZoneId.systemDefault())
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Checkbox(
            checked = checked,
            onCheckedChange = { onToggle() },
            enabled = enabled
        )
        Spacer(modifier = Modifier.width(4.dp))
        Column(modifier = Modifier.weight(1f)) {
            val countText = if (summary == null) {
                "0"
            } else if (summary.primaryItemCount != summary.recordCount) {
                "${summary.primaryItemCount} items / ${summary.recordCount} records"
            } else {
                "${summary.recordCount} records"
            }
            Text(
                text = "${category.label} ($countText)",
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium
            )
            val rangeStr = if (summary?.earliest != null && summary.latest != null) {
                "${dateFmt.format(summary.earliest)} → ${dateFmt.format(summary.latest)}"
            } else {
                category.description
            }
            Text(
                text = rangeStr,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}
