package io.github.smartm13.wabackup.app.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.PrimaryScrollableTabRow
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.smartm13.wabackup.app.ui.components.ChoiceCard
import io.github.smartm13.wabackup.app.ui.components.DetailScaffold
import io.github.smartm13.wabackup.app.ui.components.LoadingRow
import io.github.smartm13.wabackup.app.ui.components.MetricRow
import io.github.smartm13.wabackup.app.ui.components.Notice
import io.github.smartm13.wabackup.app.ui.components.PathText
import io.github.smartm13.wabackup.app.ui.components.PrimaryButton
import io.github.smartm13.wabackup.app.ui.components.SecondaryButton
import io.github.smartm13.wabackup.app.ui.components.SectionCard
import io.github.smartm13.wabackup.app.ui.components.StatusPill
import io.github.smartm13.wabackup.app.ui.components.SupportingText
import io.github.smartm13.wabackup.app.ui.components.Tone
import io.github.smartm13.wabackup.app.ui.formatCount
import io.github.smartm13.wabackup.app.ui.formatMtimeNs
import io.github.smartm13.wabackup.app.ui.formatTimestamp
import io.github.smartm13.wabackup.app.ui.theme.MetricTextStyle
import io.github.smartm13.wabackup.engine.api.MergeBucket
import io.github.smartm13.wabackup.engine.api.MergePreview
import io.github.smartm13.wabackup.engine.api.MergeSampleItem
import io.github.smartm13.wabackup.engine.api.MergeStrategy
import io.github.smartm13.wabackup.engine.api.MergeStrategyReport
import io.github.smartm13.wabackup.format.formatBytes

private const val FIRST_PAGE = 12
private const val NEXT_PAGE = 50

/** The engine's date tolerance; used here only to explain its decisions. */
private const val MTIME_TOLERANCE_NS = 2_000_000_000L

internal val MergeStrategy.title: String
    get() = when (this) {
        MergeStrategy.OVERRIDE_NAME -> "Override by Name"
        MergeStrategy.OVERRIDE_DATE -> "Override by Date"
    }

private val MergeStrategy.explanation: String
    get() = when (this) {
        MergeStrategy.OVERRIDE_NAME ->
            "Use the backup version for every matching path, even if the copy on this phone is newer."
        MergeStrategy.OVERRIDE_DATE ->
            "Keep newer files and files with matching date and size."
    }

private val MergeBucket.title: String
    get() = when (this) {
        MergeBucket.ADDED -> "Added"
        MergeBucket.OVERRIDDEN -> "Overridden"
        MergeBucket.SKIPPED -> "Skipped"
        MergeBucket.UNTOUCHED -> "Untouched"
    }

private val MergeBucket.symbol: String
    get() = when (this) {
        MergeBucket.ADDED -> "+"
        MergeBucket.OVERRIDDEN -> "~"
        MergeBucket.SKIPPED -> "="
        MergeBucket.UNTOUCHED -> "·"
    }

private val MergeBucket.tone: Tone
    get() = when (this) {
        MergeBucket.ADDED -> Tone.VERIFIED
        MergeBucket.OVERRIDDEN -> Tone.WARNING
        MergeBucket.SKIPPED -> Tone.ACTIVE
        MergeBucket.UNTOUCHED -> Tone.NEUTRAL
    }

/** [newerDatabases] are newer on this phone; which side wins depends on the strategy. */
internal fun databaseWarning(strategy: MergeStrategy, newerDatabases: List<String>): String {
    val count = newerDatabases.size
    val what = if (count == 1) "1 newer database file" else "$count newer database files"
    val inDatabases = newerDatabases.count { it.startsWith("Databases/") }
    val where = listOfNotNull(
        "$inDatabases in Databases/".takeIf { inDatabases > 0 },
        "${count - inDatabases} in Backups/".takeIf { inDatabases < count },
    ).joinToString(", ")
    return when (strategy) {
        MergeStrategy.OVERRIDE_DATE ->
            "This keeps $what on this phone ($where). WhatsApp may use those chats instead of the selected backup."
        MergeStrategy.OVERRIDE_NAME ->
            "This replaces $what on this phone ($where) with the backup copy."
    } + " Chat histories are never combined."
}

internal fun mergeCost(report: MergeStrategyReport, localBackup: Boolean): String {
    if (report.shardsToDownload == 0) return "No shards needed · nothing to copy"
    val verb = if (localBackup) "read" else "download"
    return "~${formatBytes(report.netExtraBytes)} extra on disk · " +
        "${report.shardsToDownload} of ${report.totalShards} shards to $verb"
}

/** The four counts in a fixed order; zeros stay visible so that strategies can be compared. */
@Composable
internal fun MergeCounts(report: MergeStrategyReport) {
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        MergeBucket.entries.forEach { bucket ->
            StatusPill("${bucket.symbol} ${formatCount(report.count(bucket))} ${bucket.title}", bucket.tone, icon = null)
        }
    }
    if (report.skippedCount > 0) {
        SupportingText(
            "Skipped: ${formatCount(report.skippedNewerCount)} newer on this phone · " +
                "${formatCount(report.skippedIdenticalCount)} matching date and size",
        )
    }
}

/** Dry-run comparison of both merge strategies. Nothing on the phone changes here. */
@Composable
internal fun MergePreviewScreen(state: RestoreUiState, viewModel: RestoreViewModel, onBack: () -> Unit) {
    val preview = state.preview
    val strategy = state.strategy
    val newerDatabases = preview?.dateReport?.skippedDbFiles.orEmpty()
    var inspecting by rememberSaveable { mutableStateOf<MergeStrategy?>(null) }
    var showDatabases by rememberSaveable { mutableStateOf(false) }

    DetailScaffold(
        title = "Preview merge changes",
        subtitle = "Dry run · No files changed",
        onBack = onBack,
        footer = if (preview == null) {
            null
        } else {
            {
                if (strategy != null && newerDatabases.isNotEmpty()) {
                    Notice(databaseWarning(strategy, newerDatabases), Tone.WARNING) {
                        FlowRow {
                            TextButton(onClick = { showDatabases = true }) { Text("Review database files") }
                            val other = MergeStrategy.entries.first { it != strategy }
                            TextButton(onClick = { viewModel.selectStrategy(other) }) { Text("Compare ${other.title}") }
                        }
                    }
                }
                PrimaryButton(
                    if (strategy == null) "Choose a strategy" else "Review with ${strategy.title}",
                    onClick = viewModel::openReview,
                    enabled = strategy != null,
                )
            }
        },
    ) {
        state.changedNotice?.let { Notice(it, Tone.WARNING) }
        state.backup?.let { backup ->
            SectionCard {
                MetricRow("Backup", backup.sourceDevice.ifEmpty { backup.backupId })
                MetricRow("Completed", formatTimestamp(backup.completedAt) ?: "Unknown")
                PathText(state.destination.orEmpty())
            }
        }
        if (state.previewLoading) {
            LoadingRow("Reading the backup inventory and scanning this phone. No backup shards are being transferred.")
        }
        state.previewError?.let { error ->
            Notice(error, Tone.ERROR, title = "The changes could not be calculated") {
                TextButton(onClick = viewModel::loadPreview) { Text("Try again") }
            }
        }
        if (preview != null) {
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val cards: @Composable (Modifier) -> Unit = { modifier ->
                    MergeStrategy.entries.forEach { option ->
                        StrategyCard(
                            preview.report(option),
                            selected = option == strategy,
                            localBackup = state.location?.isLocal == true,
                            onSelect = { viewModel.selectStrategy(option) },
                            onInspect = { inspecting = option },
                            modifier = modifier,
                        )
                    }
                }
                if (maxWidth >= 600.dp) {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) { cards(Modifier.weight(1f)) }
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) { cards(Modifier) }
                }
            }
            SupportingText(
                "Date matching allows a 2-second tolerance. Matching date and size does not mean the contents were checked.",
            )
        }
    }

    if (preview != null) {
        inspecting?.let { SamplesSheet(preview, initialStrategy = it, onDismiss = { inspecting = null }) }
        if (showDatabases && strategy != null) {
            DatabaseFilesSheet(preview, strategy, newerDatabases, onDismiss = { showDatabases = false })
        }
    }
}

@Composable
private fun StrategyCard(
    report: MergeStrategyReport,
    selected: Boolean,
    localBackup: Boolean,
    onSelect: () -> Unit,
    onInspect: () -> Unit,
    modifier: Modifier = Modifier,
) {
    ChoiceCard(
        title = report.strategy.title,
        supporting = report.strategy.explanation,
        selected = selected,
        onSelect = onSelect,
        modifier = modifier,
    ) {
        MergeCounts(report)
        StatusPill(mergeCost(report, localBackup), Tone.NEUTRAL, icon = null)
        SecondaryButton("Inspect samples", onClick = onInspect)
    }
}

// ---------------------------------------------------------------------- samples

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SamplesSheet(preview: MergePreview, initialStrategy: MergeStrategy, onDismiss: () -> Unit) {
    // Looking at the other strategy here does not change the selected plan.
    var strategy by rememberSaveable { mutableStateOf(initialStrategy) }
    var bucket by rememberSaveable { mutableStateOf(MergeBucket.ADDED) }
    var shown by rememberSaveable(strategy, bucket) { mutableIntStateOf(FIRST_PAGE) }
    val items = remember(preview, strategy, bucket, shown) { preview.samples(strategy, bucket, 0, shown) }
    val report = preview.report(strategy)
    val total = report.count(bucket)

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
            MergeStrategy.entries.forEachIndexed { index, option ->
                SegmentedButton(
                    selected = option == strategy,
                    onClick = { strategy = option },
                    shape = SegmentedButtonDefaults.itemShape(index, MergeStrategy.entries.size),
                    label = { Text(option.title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                )
            }
        }
        PrimaryScrollableTabRow(selectedTabIndex = bucket.ordinal, edgePadding = 16.dp) {
            MergeBucket.entries.forEach { option ->
                Tab(
                    selected = option == bucket,
                    onClick = { bucket = option },
                    text = { Text("${option.title} ${formatCount(report.count(option))}") },
                )
            }
        }
        LazyColumn(contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp)) {
            item {
                SupportingText(
                    if (total == 0) {
                        "No files in this group."
                    } else {
                        "Showing ${formatCount(items.size)} of ${formatCount(total)} · ${formatBytes(report.bytes(bucket))} in total"
                    },
                    Modifier.padding(vertical = 12.dp),
                )
            }
            items(items, key = { "$strategy/$bucket/${it.relPath}" }) { SampleRow(it, strategy, bucket) }
            if (items.size < total) {
                item {
                    TextButton(onClick = { shown += NEXT_PAGE }, modifier = Modifier.fillMaxWidth()) { Text("Show more") }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DatabaseFilesSheet(
    preview: MergePreview,
    strategy: MergeStrategy,
    paths: List<String>,
    onDismiss: () -> Unit,
) {
    val items = remember(preview, paths) {
        val wanted = paths.toHashSet()
        // By date these files are always in SKIPPED, whichever strategy is selected.
        preview.samples(MergeStrategy.OVERRIDE_DATE, MergeBucket.SKIPPED, 0, Int.MAX_VALUE).filter { it.relPath in wanted }
    }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        LazyColumn(contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp)) {
            item {
                Text("Newer database files", style = MaterialTheme.typography.titleMedium)
                SupportingText(
                    if (strategy == MergeStrategy.OVERRIDE_DATE) "These stay on this phone." else "The backup replaces these.",
                    Modifier.padding(vertical = 8.dp),
                )
            }
            items(items, key = { it.relPath }) { item ->
                SampleRow(
                    item,
                    strategy,
                    if (strategy == MergeStrategy.OVERRIDE_DATE) MergeBucket.SKIPPED else MergeBucket.OVERRIDDEN,
                )
            }
        }
    }
}

@Composable
private fun SampleRow(item: MergeSampleItem, strategy: MergeStrategy, bucket: MergeBucket) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val reason = decisionReason(item, strategy, bucket)
    Column(
        Modifier
            .fillMaxWidth()
            .clickable(onClickLabel = if (expanded) "Hide details" else "Show details") { expanded = !expanded }
            .padding(vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            Modifier.heightIn(min = 32.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    item.relPath,
                    style = MetricTextStyle,
                    maxLines = if (expanded) Int.MAX_VALUE else 1,
                    overflow = TextOverflow.MiddleEllipsis.takeIf { !expanded } ?: TextOverflow.Clip,
                )
                if (bucket == MergeBucket.SKIPPED && !expanded) SupportingText(reason)
            }
            Text(formatBytes(item.backupSize ?: item.existingSize ?: 0), style = MetricTextStyle)
            Icon(
                if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                contentDescription = null,
                modifier = Modifier.size(20.dp),
            )
        }
        AnimatedVisibility(expanded) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                MetricRow("In the backup", describeCopy(item.backupSize, item.backupMtimeNs))
                MetricRow("On this phone", describeCopy(item.existingSize, item.existingMtimeNs))
                SupportingText(reason)
            }
        }
    }
    HorizontalDivider()
}

private fun describeCopy(size: Long?, mtimeNs: Long?): String =
    if (size == null || mtimeNs == null) "Not present" else "${formatBytes(size)}\n${formatMtimeNs(mtimeNs)}"

private fun decisionReason(item: MergeSampleItem, strategy: MergeStrategy, bucket: MergeBucket): String {
    val existing = item.existingMtimeNs
    val backup = item.backupMtimeNs
    val newerOnPhone = existing != null && backup != null && existing - backup > MTIME_TOLERANCE_NS
    return when (bucket) {
        MergeBucket.ADDED -> "Only in the backup"
        MergeBucket.UNTOUCHED -> "Only on this phone"
        MergeBucket.SKIPPED -> if (newerOnPhone) "Newer on phone" else "Matching date and size"
        MergeBucket.OVERRIDDEN -> when {
            strategy == MergeStrategy.OVERRIDE_DATE -> "The backup copy is newer, or the sizes differ"
            newerOnPhone -> "Replaced although the copy on this phone is newer"
            else -> "Replaced because the path matches"
        }
    }
}
