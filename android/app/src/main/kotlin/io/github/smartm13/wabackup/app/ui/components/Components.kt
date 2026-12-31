package io.github.smartm13.wabackup.app.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.PauseCircle
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.Sync
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.text.KeyboardOptions
import io.github.smartm13.wabackup.app.ui.label
import io.github.smartm13.wabackup.app.ui.theme.MetricTextStyle
import io.github.smartm13.wabackup.app.ui.theme.ToneColors
import io.github.smartm13.wabackup.app.ui.theme.statusColors
import io.github.smartm13.wabackup.engine.api.JobStatus
import io.github.smartm13.wabackup.engine.api.OrchestratorPhase
import io.github.smartm13.wabackup.format.SpaceCheck
import io.github.smartm13.wabackup.format.formatBytes

enum class Tone { NEUTRAL, VERIFIED, ACTIVE, WARNING, ERROR }

@Composable
fun Tone.colors(): ToneColors = when (this) {
    Tone.NEUTRAL -> ToneColors(
        MaterialTheme.colorScheme.onSurfaceVariant,
        MaterialTheme.colorScheme.surfaceContainerHighest,
    )
    Tone.VERIFIED -> MaterialTheme.statusColors.verified
    Tone.ACTIVE -> MaterialTheme.statusColors.active
    Tone.WARNING -> MaterialTheme.statusColors.warning
    Tone.ERROR -> MaterialTheme.statusColors.error
}

private val Tone.icon: ImageVector
    get() = when (this) {
        Tone.NEUTRAL -> Icons.Outlined.Info
        Tone.VERIFIED -> Icons.Outlined.CheckCircle
        Tone.ACTIVE -> Icons.Outlined.Sync
        Tone.WARNING -> Icons.Outlined.WarningAmber
        Tone.ERROR -> Icons.Outlined.ErrorOutline
    }

@Composable
fun StatusPill(text: String, tone: Tone, modifier: Modifier = Modifier, icon: ImageVector? = tone.icon) {
    val colors = tone.colors()
    Surface(modifier = modifier, shape = CircleShape, color = colors.container, contentColor = colors.content) {
        Row(
            Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (icon != null) Icon(icon, contentDescription = null, modifier = Modifier.size(16.dp))
            Text(text, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
        }
    }
}

@Composable
fun JobStatusPill(status: JobStatus, modifier: Modifier = Modifier) {
    when (status) {
        JobStatus.COMPLETED -> StatusPill(status.label, Tone.VERIFIED, modifier)
        JobStatus.RUNNING, JobStatus.VERIFYING -> StatusPill(status.label, Tone.ACTIVE, modifier)
        JobStatus.PAUSED -> StatusPill(status.label, Tone.WARNING, modifier, Icons.Outlined.PauseCircle)
        JobStatus.FAILED -> StatusPill(status.label, Tone.ERROR, modifier)
        JobStatus.QUEUED, JobStatus.PLANNING -> StatusPill(status.label, Tone.NEUTRAL, modifier, Icons.Outlined.Schedule)
    }
}

@Composable
fun PhasePill(phase: OrchestratorPhase, modifier: Modifier = Modifier) {
    when (phase) {
        OrchestratorPhase.COMPLETED -> StatusPill(phase.label, Tone.VERIFIED, modifier)
        OrchestratorPhase.FAILED -> StatusPill(phase.label, Tone.ERROR, modifier)
        OrchestratorPhase.PAUSED -> StatusPill(phase.label, Tone.WARNING, modifier, Icons.Outlined.PauseCircle)
        OrchestratorPhase.IDLE -> StatusPill(phase.label, Tone.NEUTRAL, modifier)
        else -> StatusPill(phase.label, Tone.ACTIVE, modifier)
    }
}

@Composable
fun SectionCard(
    modifier: Modifier = Modifier,
    title: String? = null,
    icon: ImageVector? = null,
    prominent: Boolean = false,
    trailing: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val container = with(MaterialTheme.colorScheme) { if (prominent) surfaceContainerHigh else surfaceContainerLow }
    Card(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.cardColors(containerColor = container),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (title != null) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (icon != null) {
                        Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                    }
                    Text(
                        title,
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.weight(1f).semantics { heading() },
                    )
                    trailing?.invoke()
                }
            }
            content()
        }
    }
}

/** A label and a tabular value. Long values such as paths wrap under the label's line. */
@Composable
fun MetricRow(label: String, value: String, modifier: Modifier = Modifier, valueColor: Color = Color.Unspecified) {
    Row(modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        Text(
            label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(0.8f),
        )
        Text(value, style = MetricTextStyle, color = valueColor, textAlign = TextAlign.End, modifier = Modifier.weight(1.2f))
    }
}

/** Required, available and headroom for one volume. */
@Composable
fun SpaceBudgetCard(title: String, check: SpaceCheck, modifier: Modifier = Modifier) {
    val available = check.availableBytes
    SectionCard(
        modifier = modifier,
        title = title,
        trailing = {
            when {
                !check.sufficient -> StatusPill("Not enough", Tone.ERROR)
                available == null -> StatusPill("Unknown", Tone.WARNING)
                else -> StatusPill("Enough space", Tone.VERIFIED)
            }
        },
    ) {
        MetricRow("Required", formatBytes(check.requiredBytes))
        MetricRow("Available", available?.let(::formatBytes) ?: "Not reported")
        if (available != null) {
            val headroom = available - check.requiredBytes
            if (headroom >= 0) {
                MetricRow("Headroom", formatBytes(headroom))
            } else {
                MetricRow("Short by", formatBytes(-headroom), valueColor = Tone.ERROR.colors().content)
            }
        }
        if (check.note.isNotEmpty()) SupportingText(check.note)
    }
}

@Composable
fun Notice(
    text: String,
    tone: Tone,
    modifier: Modifier = Modifier,
    title: String? = null,
    actions: (@Composable () -> Unit)? = null,
) {
    val colors = tone.colors()
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = colors.container,
        contentColor = colors.content,
    ) {
        Row(Modifier.padding(16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Icon(tone.icon, contentDescription = null)
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (title != null) Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                Text(text, style = MaterialTheme.typography.bodyMedium)
                actions?.invoke()
            }
        }
    }
}

@Composable
fun SupportingText(text: String, modifier: Modifier = Modifier) = Text(
    text,
    modifier = modifier,
    style = MaterialTheme.typography.bodyMedium,
    color = MaterialTheme.colorScheme.onSurfaceVariant,
)

@Composable
fun PathText(path: String, modifier: Modifier = Modifier, maxLines: Int = 3) = Text(
    path,
    modifier = modifier,
    style = MetricTextStyle,
    color = MaterialTheme.colorScheme.onSurfaceVariant,
    maxLines = maxLines,
    overflow = TextOverflow.MiddleEllipsis.takeIf { maxLines == 1 } ?: TextOverflow.Ellipsis,
)

/** A full-width radio choice. */
@Composable
fun ChoiceCard(
    title: String,
    selected: Boolean,
    onSelect: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    supporting: String? = null,
    content: (@Composable ColumnScope.() -> Unit)? = null,
) {
    val scheme = MaterialTheme.colorScheme
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = if (selected) scheme.secondaryContainer else scheme.surfaceContainerLow,
        border = if (selected) BorderStroke(2.dp, scheme.primary) else BorderStroke(1.dp, scheme.outlineVariant),
    ) {
        Row(
            Modifier
                .selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = onSelect)
                .padding(16.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            RadioButton(selected = selected, onClick = null, enabled = enabled)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    title,
                    style = MaterialTheme.typography.titleMedium,
                    color = if (enabled) scheme.onSurface else scheme.onSurfaceVariant,
                )
                if (supporting != null) SupportingText(supporting)
                content?.invoke(this)
            }
        }
    }
}

/** An explicit confirmation. Callers must start it unchecked. */
@Composable
fun ConfirmationCheckbox(
    text: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier
            .fillMaxWidth()
            .toggleable(value = checked, role = Role.Checkbox, onValueChange = onCheckedChange)
            .heightIn(min = 48.dp)
            .padding(vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked = checked, onCheckedChange = null)
        Text(text, style = MaterialTheme.typography.bodyLarge)
    }
}

@Composable
fun PrimaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    busy: Boolean = false,
    destructive: Boolean = false,
) {
    val scheme = MaterialTheme.colorScheme
    Button(
        onClick = onClick,
        modifier = modifier.fillMaxWidth().heightIn(min = 48.dp),
        enabled = enabled && !busy,
        colors = if (destructive) {
            ButtonDefaults.buttonColors(containerColor = scheme.error, contentColor = scheme.onError)
        } else {
            ButtonDefaults.buttonColors()
        },
    ) {
        if (busy) {
            CircularProgressIndicator(Modifier.padding(end = 12.dp).size(18.dp), strokeWidth = 2.dp)
        }
        Text(text)
    }
}

@Composable
fun LoadingRow(text: String, modifier: Modifier = Modifier) {
    Row(
        modifier.fillMaxWidth().padding(vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 3.dp)
        SupportingText(text)
    }
}

/** A secondary screen: back arrow, scrolling content and an optional pinned footer. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DetailScaffold(
    title: String,
    onBack: () -> Unit,
    subtitle: String? = null,
    actions: @Composable () -> Unit = {},
    footer: (@Composable ColumnScope.() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (subtitle != null) {
                            Text(
                                subtitle,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "Back")
                    }
                },
                actions = { actions() },
            )
        },
        bottomBar = {
            if (footer != null) {
                Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                        Column(
                            Modifier.widthIn(max = CONTENT_MAX_WIDTH).navigationBarsPadding().imePadding().padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                            content = footer,
                        )
                    }
                }
            }
        },
    ) { padding ->
        ScrollingColumn(Modifier.padding(padding), content = content)
    }
}

@Composable
fun ScrollingColumn(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Box(modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        Column(
            Modifier
                .verticalScroll(rememberScrollState())
                .widthIn(max = CONTENT_MAX_WIDTH)
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
            content = content,
        )
    }
}

private val CONTENT_MAX_WIDTH = 720.dp

@Composable
fun ConfirmDialog(
    title: String,
    text: String,
    confirmLabel: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    destructive: Boolean = false,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Text(text) },
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                colors = if (destructive) {
                    ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)
                } else {
                    ButtonDefaults.textButtonColors()
                },
            ) { Text(confirmLabel) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** Masked input for passphrases and client secrets; keyboards do not learn it. */
@Composable
fun SecretField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    error: String? = null,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label) },
        singleLine = true,
        isError = error != null,
        supportingText = error?.let { { Text(it) } },
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Password),
        modifier = modifier.fillMaxWidth(),
    )
}
