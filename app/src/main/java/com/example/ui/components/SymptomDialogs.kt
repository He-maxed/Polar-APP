package com.example.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BookmarkBorder
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.ShowChart
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.model.ArrhythmiaSnapshot
import com.example.model.RhythmEventType
import com.example.model.SymptomEntry
import com.example.ui.theme.ClinicalBorder
import com.example.ui.theme.ClinicalCardBg
import com.example.ui.theme.ClinicalSurface
import com.example.ui.theme.ClinicalTextPrimary
import com.example.ui.theme.ClinicalTextSecondary
import com.example.ui.theme.MedicalOrange
import com.example.ui.theme.MedicalRed
import com.example.ui.theme.MedicalTeal
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

val SYMPTOM_TAGS = listOf(
    "Palpitations",
    "Flutter / Skipped Beat",
    "Dizziness / Presyncope",
    "Chest Discomfort",
    "Shortness of Breath",
    "Fatigue",
    "Other"
)

val SYMPTOM_SEVERITIES = listOf("Mild", "Moderate", "Severe")

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SymptomEditorDialog(
    initialEntry: SymptomEntry?,
    defaultTimestampMs: Long = System.currentTimeMillis(),
    onSave: (tag: String, notes: String, severity: String, timestampMs: Long) -> Unit,
    onDismiss: () -> Unit
) {
    val markedRefMs = remember(initialEntry) {
        initialEntry?.markedAtMs?.takeIf { it > 0L } ?: System.currentTimeMillis()
    }
    val offsetAnchorMs = remember(initialEntry, defaultTimestampMs) {
        initialEntry?.markedAtMs?.takeIf { it > 0L }
            ?: defaultTimestampMs.takeIf { it > 0L }
            ?: System.currentTimeMillis()
    }
    var selectedTag by remember(initialEntry) {
        mutableStateOf(
            initialEntry?.tag?.takeIf { it.isNotBlank() && it != "Marked Symptom" }
                ?: "Palpitations"
        )
    }
    var selectedSeverity by remember(initialEntry) {
        mutableStateOf(initialEntry?.severity ?: "")
    }
    var notesText by remember(initialEntry) {
        mutableStateOf(initialEntry?.notes ?: "")
    }
    var eventTimestampMs by remember(initialEntry, defaultTimestampMs) {
        mutableLongStateOf(initialEntry?.timestampMs ?: defaultTimestampMs)
    }

    val dateTimeFmt = remember { SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()) }
    val isBackDated = (markedRefMs - eventTimestampMs) >= 60_000L

    val quickOffsets = listOf(
        "Now" to 0L,
        "-1m" to 60_000L,
        "-5m" to 5 * 60_000L,
        "-15m" to 15 * 60_000L,
        "-30m" to 30 * 60_000L,
        "-1h" to 60 * 60_000L
    )

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Default.BookmarkBorder,
                    contentDescription = null,
                    tint = MedicalTeal,
                    modifier = Modifier.size(22.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = if (initialEntry != null) "Edit Symptom Details" else "Log / Back-date Symptom",
                    fontWeight = FontWeight.Bold,
                    fontSize = 17.sp,
                    color = ClinicalTextPrimary
                )
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = "Symptoms are stored separately and never affect PAC, PVC, or SVT counts.",
                    fontSize = 11.sp,
                    color = ClinicalTextSecondary
                )

                Text(
                    text = "Symptom Type",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    color = ClinicalTextPrimary
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    SYMPTOM_TAGS.forEach { tag ->
                        val isSel = selectedTag == tag
                        FilterChip(
                            selected = isSel,
                            onClick = { selectedTag = tag },
                            label = { Text(tag, fontSize = 11.sp) },
                            leadingIcon = if (isSel) {
                                {
                                    Icon(
                                        imageVector = Icons.Default.Check,
                                        contentDescription = null,
                                        modifier = Modifier.size(14.dp)
                                    )
                                }
                            } else null,
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = MedicalTeal,
                                selectedLabelColor = Color.White,
                                selectedLeadingIconColor = Color.White
                            ),
                            modifier = Modifier.testTag("chip_symptom_$tag")
                        )
                    }
                }

                Text(
                    text = "Severity (optional)",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    color = ClinicalTextPrimary
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    SYMPTOM_SEVERITIES.forEach { sev ->
                        val isSel = selectedSeverity == sev
                        val sevColor = when (sev) {
                            "Severe" -> MedicalRed
                            "Moderate" -> MedicalOrange
                            else -> MedicalTeal
                        }
                        FilterChip(
                            selected = isSel,
                            onClick = { selectedSeverity = if (isSel) "" else sev },
                            label = { Text(sev, fontSize = 11.sp) },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = sevColor,
                                selectedLabelColor = Color.White
                            ),
                            modifier = Modifier
                                .weight(1f)
                                .testTag("chip_severity_$sev")
                        )
                    }
                }

                Text(
                    text = "When did it happen? (Back-date)",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    color = ClinicalTextPrimary
                )
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .background(ClinicalCardBg)
                        .border(1.dp, ClinicalBorder, RoundedCornerShape(8.dp))
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                imageVector = Icons.Default.Schedule,
                                contentDescription = null,
                                tint = MedicalTeal,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = dateTimeFmt.format(Date(eventTimestampMs)),
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = ClinicalTextPrimary
                            )
                        }
                        if (isBackDated) {
                            Text(
                                text = "Back-dated",
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                color = MedicalOrange,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(MedicalOrange.copy(alpha = 0.14f))
                                    .padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                        }
                    }

                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        quickOffsets.forEach { (label, offsetMs) ->
                            val targetTs = offsetAnchorMs - offsetMs
                            val isClose = kotlin.math.abs(eventTimestampMs - targetTs) < 15_000L
                            FilterChip(
                                selected = isClose,
                                onClick = { eventTimestampMs = targetTs },
                                label = { Text(label, fontSize = 11.sp) },
                                modifier = Modifier.testTag("chip_backdate_$label")
                            )
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = { eventTimestampMs -= 5 * 60_000L },
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .testTag("btn_backdate_minus_5m")
                        ) {
                            Text("-5 min", fontSize = 12.sp)
                        }
                        OutlinedButton(
                            onClick = {
                                val maxAllowed = System.currentTimeMillis()
                                eventTimestampMs = (eventTimestampMs + 5 * 60_000L).coerceAtMost(maxAllowed)
                            },
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .testTag("btn_backdate_plus_5m")
                        ) {
                            Text("+5 min", fontSize = 12.sp)
                        }
                    }
                }

                OutlinedTextField(
                    value = notesText,
                    onValueChange = { notesText = it },
                    label = { Text("Details / Activity (optional)") },
                    placeholder = { Text("e.g., Walking upstairs, lasted 2 min") },
                    minLines = 2,
                    maxLines = 4,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("input_symptom_notes")
                )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    onSave(selectedTag, notesText.trim(), selectedSeverity, eventTimestampMs)
                },
                colors = ButtonDefaults.buttonColors(containerColor = MedicalTeal),
                modifier = Modifier
                    .height(48.dp)
                    .testTag("btn_confirm_save_symptom")
            ) {
                Text(if (initialEntry != null) "Update" else "Save Symptom", fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            OutlinedButton(
                onClick = onDismiss,
                modifier = Modifier
                    .height(48.dp)
                    .testTag("btn_cancel_symptom")
            ) {
                Text("Cancel")
            }
        }
    )
}

@Composable
fun SymptomRowCard(
    entry: SymptomEntry,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onInspectStrip: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val timeFmt = remember { SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }
    val dateFmt = remember { SimpleDateFormat("MMM dd, HH:mm:ss", Locale.getDefault()) }
    val severityColor = when (entry.severity) {
        "Severe" -> MedicalRed
        "Moderate" -> MedicalOrange
        "Mild" -> MedicalTeal
        else -> ClinicalTextSecondary
    }

    Card(
        modifier = modifier
            .fillMaxWidth()
            .testTag("symptom_card_${entry.id}"),
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = ClinicalSurface),
        border = BorderStroke(1.dp, ClinicalBorder)
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = entry.tag.ifBlank { "Marked Symptom" },
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold,
                            color = ClinicalTextPrimary
                        )
                        if (entry.severity.isNotBlank()) {
                            Text(
                                text = entry.severity,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                color = severityColor,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(severityColor.copy(alpha = 0.14f))
                                    .padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                        }
                        if (entry.isBackDated) {
                            Text(
                                text = "Back-dated",
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                color = MedicalOrange,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(MedicalOrange.copy(alpha = 0.14f))
                                    .padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                        }
                    }
                    Text(
                        text = buildString {
                            append(dateFmt.format(Date(entry.timestampMs)))
                            append(" • HR: ")
                            append(if (entry.heartRateBpm > 0) "${entry.heartRateBpm} bpm" else "-")
                            if (entry.isBackDated) {
                                append(" (logged ${timeFmt.format(Date(entry.markedAtMs))})")
                            }
                        },
                        fontSize = 11.sp,
                        color = ClinicalTextSecondary
                    )
                }

                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (onInspectStrip != null && entry.leadSamplesMv.isNotEmpty()) {
                        IconButton(
                            onClick = onInspectStrip,
                            modifier = Modifier
                                .size(48.dp)
                                .testTag("btn_inspect_symptom_${entry.id}")
                        ) {
                            Icon(
                                imageVector = Icons.Default.ShowChart,
                                contentDescription = "Open Symptom Strip",
                                tint = MedicalTeal,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }
                    IconButton(
                        onClick = onEdit,
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("btn_edit_symptom_${entry.id}")
                    ) {
                        Icon(
                            imageVector = Icons.Default.Edit,
                            contentDescription = "Edit Symptom Details",
                            tint = MedicalTeal,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                    IconButton(
                        onClick = onDelete,
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("btn_delete_symptom_${entry.id}")
                    ) {
                        Icon(
                            imageVector = Icons.Default.Delete,
                            contentDescription = "Delete Symptom",
                            tint = MedicalRed,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }
            }

            if (entry.notes.isNotBlank()) {
                Text(
                    text = entry.notes,
                    fontSize = 12.sp,
                    color = ClinicalTextPrimary
                )
            }

            if (entry.leadSamplesMv.isNotEmpty()) {
                val transientSnapshot = remember(entry) {
                    ArrhythmiaSnapshot(
                        id = "symptom_strip_${entry.id}",
                        type = RhythmEventType.SYMPTOM_EVENT,
                        title = entry.tag.ifBlank { "Patient Symptom" },
                        details = entry.notes,
                        eventTimestampMs = entry.timestampMs,
                        endTimestampMs = entry.timestampMs,
                        durationSeconds = entry.leadSamplesMv.size / entry.sampleRateHz.coerceAtLeast(1f),
                        windowStartMs = if (entry.windowStartMs > 0L) entry.windowStartMs else entry.timestampMs - 3000L,
                        sampleRateHz = entry.sampleRateHz.coerceAtLeast(1f),
                        leadSamplesMv = entry.leadSamplesMv,
                        beatMarkersInSnippet = entry.beatMarkersInSnippet,
                        heartRateBpm = entry.heartRateBpm,
                        qrsWidthMs = 0f,
                        rrIntervalMs = if (entry.heartRateBpm > 0) 60000f / entry.heartRateBpm else 0f,
                        couplingRatioPercent = 0,
                        compensatoryPauseMs = 0f
                    )
                }
                EcgSnapshotStripCanvas(snapshot = transientSnapshot, heightDp = 115)
            } else {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(52.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(ClinicalCardBg)
                        .border(1.dp, ClinicalBorder, RoundedCornerShape(8.dp)),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "No ECG data recorded at this timestamp",
                        fontSize = 11.sp,
                        color = ClinicalTextSecondary
                    )
                }
            }
        }
    }
}
