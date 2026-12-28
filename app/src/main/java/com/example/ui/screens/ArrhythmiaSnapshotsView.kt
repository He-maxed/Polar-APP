package com.example.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.MedicalServices
import androidx.compose.material.icons.filled.PictureAsPdf
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.model.ArrhythmiaSnapshot
import com.example.model.RhythmEventType
import com.example.ui.components.ArrhythmiaSnapshotInspectorDialog
import com.example.ui.components.EcgSnapshotStripCanvas
import com.example.ui.components.badgeColorForType
import com.example.ui.theme.ClinicalBg
import com.example.ui.theme.ClinicalBorder
import com.example.ui.theme.ClinicalSurface
import com.example.ui.theme.ClinicalTextPrimary
import com.example.ui.theme.ClinicalTextSecondary
import com.example.ui.theme.MedicalNavy
import com.example.ui.theme.MedicalRed
import com.example.ui.theme.MedicalTeal
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private enum class SnapshotFilter(val label: String) {
    ALL("All"),
    PVC("PVC"),
    PAC("PAC"),
    SVT("SVT / NS-SVT"),
    MULTIPLES("Couplets / NSVT / VT"),
    OTHER("Pauses / AFib")
}

@Composable
fun ArrhythmiaSnapshotsView(
    snapshots: List<ArrhythmiaSnapshot>,
    onExportSnapshotPdf: (ArrhythmiaSnapshot) -> Unit,
    onSaveSnapshotPdf: (ArrhythmiaSnapshot) -> Unit,
    onInspectFullStrip: (ArrhythmiaSnapshot) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    BackHandler(onBack = onBack)

    var selectedFilter by remember { mutableStateOf(SnapshotFilter.ALL) }
    var inspectedSnapshot by remember { mutableStateOf<ArrhythmiaSnapshot?>(null) }

    if (inspectedSnapshot != null) {
        ArrhythmiaSnapshotInspectorDialog(
            snapshot = inspectedSnapshot!!,
            onDismiss = { inspectedSnapshot = null },
            onExportPdf = onExportSnapshotPdf,
            onSavePdf = onSaveSnapshotPdf,
            onOpenInFullStrip = onInspectFullStrip
        )
    }

    val filtered = remember(snapshots, selectedFilter) {
        val arrhythmiaSnaps = snapshots.filter { it.type.isArrhythmia }
        when (selectedFilter) {
            SnapshotFilter.ALL -> arrhythmiaSnaps
            SnapshotFilter.PVC -> arrhythmiaSnaps.filter {
                it.type == RhythmEventType.PVC_ISOLATED ||
                    it.type == RhythmEventType.BIGEMINY ||
                    it.type == RhythmEventType.TRIGEMINY
            }
            SnapshotFilter.PAC -> arrhythmiaSnaps.filter {
                it.type == RhythmEventType.PAC_ISOLATED ||
                    it.type == RhythmEventType.SVEB_RUN
            }
            SnapshotFilter.SVT -> arrhythmiaSnaps.filter {
                it.type == RhythmEventType.TACHYCARDIA || it.type == RhythmEventType.NS_SVT
            }
            SnapshotFilter.MULTIPLES -> arrhythmiaSnaps.filter {
                it.type == RhythmEventType.VEB_COUPLET ||
                    it.type == RhythmEventType.VEB_TRIPLET ||
                    it.type == RhythmEventType.NSVT ||
                    it.type == RhythmEventType.VEB_RUN ||
                    it.type == RhythmEventType.AIVR
            }
            SnapshotFilter.OTHER -> arrhythmiaSnaps.filter {
                it.type == RhythmEventType.PAUSE ||
                    it.type == RhythmEventType.AFIB_SUSPECT ||
                    it.type == RhythmEventType.BRADYCARDIA
            }
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(ClinicalBg)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Header
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(
                    onClick = onBack,
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("btn_snapshots_back")
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = "Back",
                        tint = ClinicalTextPrimary
                    )
                }
                Spacer(modifier = Modifier.width(4.dp))
                Column {
                    Text(
                        text = "Captured Arrhythmia Leads",
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold,
                        color = ClinicalTextPrimary
                    )
                    Text(
                        text = "${snapshots.size} permanent PVC, PAC & SVT snapshots",
                        fontSize = 12.sp,
                        color = ClinicalTextSecondary
                    )
                }
            }
        }

        // Filter Chips
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            val arrhythmiaSnaps = snapshots.filter { it.type.isArrhythmia }
            SnapshotFilter.entries.forEach { filter ->
                val count = when (filter) {
                    SnapshotFilter.ALL -> arrhythmiaSnaps.size
                    SnapshotFilter.PVC -> arrhythmiaSnaps.count {
                        it.type == RhythmEventType.PVC_ISOLATED || it.type == RhythmEventType.BIGEMINY || it.type == RhythmEventType.TRIGEMINY
                    }
                    SnapshotFilter.PAC -> arrhythmiaSnaps.count {
                        it.type == RhythmEventType.PAC_ISOLATED || it.type == RhythmEventType.SVEB_RUN
                    }
                    SnapshotFilter.SVT -> arrhythmiaSnaps.count {
                        it.type == RhythmEventType.TACHYCARDIA || it.type == RhythmEventType.NS_SVT
                    }
                    SnapshotFilter.MULTIPLES -> arrhythmiaSnaps.count {
                        it.type == RhythmEventType.VEB_COUPLET || it.type == RhythmEventType.VEB_TRIPLET ||
                            it.type == RhythmEventType.NSVT || it.type == RhythmEventType.VEB_RUN ||
                            it.type == RhythmEventType.AIVR
                    }
                    SnapshotFilter.OTHER -> arrhythmiaSnaps.count {
                        it.type == RhythmEventType.PAUSE || it.type == RhythmEventType.AFIB_SUSPECT ||
                            it.type == RhythmEventType.BRADYCARDIA
                    }
                }
                FilterChip(
                    selected = selectedFilter == filter,
                    onClick = { selectedFilter = filter },
                    label = { Text("${filter.label} ($count)", fontSize = 11.sp, fontWeight = FontWeight.SemiBold) },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = MedicalTeal,
                        selectedLabelColor = Color.White
                    ),
                    modifier = Modifier.testTag("chip_snap_filter_${filter.name}")
                )
            }
        }

        if (filtered.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(24.dp),
                contentAlignment = Alignment.Center
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(
                        imageVector = Icons.Default.MedicalServices,
                        contentDescription = null,
                        tint = ClinicalTextSecondary,
                        modifier = Modifier.size(36.dp)
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    Text(
                        text = if (snapshots.isEmpty()) {
                            "No arrhythmias captured yet. Live ECG continuously scans every incoming beat and preserves a calibrated lead strip whenever a PVC, PAC, SVT, Couplet, or Pause occurs."
                        } else {
                            "No captured snapshots match the selected filter."
                        },
                        fontSize = 13.sp,
                        color = ClinicalTextSecondary,
                        textAlign = TextAlign.Center,
                        lineHeight = 19.sp
                    )
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                items(filtered, key = { "${it.id}_${it.eventTimestampMs}" }) { snap ->
                    ArrhythmiaSnapshotCard(
                        snapshot = snap,
                        onInspect = { inspectedSnapshot = snap },
                        onExportPdf = { onExportSnapshotPdf(snap) }
                    )
                }
            }
        }
    }
}

@Composable
fun ArrhythmiaSnapshotCard(
    snapshot: ArrhythmiaSnapshot,
    onInspect: () -> Unit,
    onExportPdf: () -> Unit,
    modifier: Modifier = Modifier
) {
    val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
    val accent = badgeColorForType(snapshot.type)

    Card(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = ClinicalSurface),
        border = BorderStroke(1.dp, ClinicalBorder),
        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(accent.copy(alpha = 0.14f))
                            .padding(horizontal = 8.dp, vertical = 4.dp)
                    ) {
                        Text(
                            text = snapshot.title,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            color = accent
                        )
                    }
                }
                Text(
                    text = timeFmt.format(Date(snapshot.eventTimestampMs)),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = ClinicalTextSecondary
                )
            }

            EcgSnapshotStripCanvas(snapshot = snapshot, heightDp = 120)

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = String.format(
                        Locale.US,
                        "HR: %s • QRS: %.0f ms • Coupling: %d%%",
                        if (snapshot.heartRateBpm > 0) "${snapshot.heartRateBpm} bpm" else "-",
                        snapshot.qrsWidthMs,
                        snapshot.couplingRatioPercent
                    ),
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    color = ClinicalTextSecondary
                )
            }

            Text(
                text = snapshot.details,
                fontSize = 12.sp,
                color = ClinicalTextPrimary,
                lineHeight = 16.sp
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = onInspect,
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = MedicalNavy),
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .testTag("btn_inspect_snap_${snapshot.id}")
                ) {
                    Icon(Icons.Default.Visibility, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Inspect Lead", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                }
                Button(
                    onClick = onExportPdf,
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = MedicalRed),
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .testTag("btn_pdf_snap_${snapshot.id}")
                ) {
                    Icon(Icons.Default.PictureAsPdf, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Export PDF", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}
