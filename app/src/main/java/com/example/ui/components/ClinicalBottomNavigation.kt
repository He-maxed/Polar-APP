package com.example.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Assessment
import androidx.compose.material.icons.filled.FiberManualRecord
import androidx.compose.material.icons.filled.History
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.ui.AppTab
import com.example.ui.theme.clinicalColors
import com.example.ui.theme.MedicalTeal

@Composable
fun ClinicalBottomNavigation(
    selectedTab: AppTab,
    onTabSelected: (AppTab) -> Unit,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .background(clinicalColors().bg)
            .navigationBarsPadding()
            .padding(horizontal = 24.dp, vertical = 10.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(50))
                .background(clinicalColors().cardBg)
                .padding(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            NavTabItem(
                icon = Icons.Default.FiberManualRecord,
                label = "Monitor",
                isSelected = selectedTab == AppTab.LIVE_OSCILLOSCOPE,
                onClick = { onTabSelected(AppTab.LIVE_OSCILLOSCOPE) },
                testTag = "tab_monitor",
                modifier = Modifier.weight(1f)
            )
            NavTabItem(
                icon = Icons.Default.Assessment,
                label = "Review",
                isSelected = selectedTab == AppTab.PERIODIC ||
                    selectedTab == AppTab.ECG_STRIP ||
                    selectedTab == AppTab.HOLTER_REPORT ||
                    selectedTab == AppTab.ARRHYTHMIA_SNAPSHOTS ||
                    selectedTab == AppTab.HRV ||
                    selectedTab == AppTab.ACTIVITY ||
                    selectedTab == AppTab.WAVES,
                onClick = { onTabSelected(AppTab.PERIODIC) },
                testTag = "tab_review",
                modifier = Modifier.weight(1f)
            )
            NavTabItem(
                icon = Icons.Default.History,
                label = "Recordings",
                isSelected = selectedTab == AppTab.SAVED_RECORDINGS,
                onClick = { onTabSelected(AppTab.SAVED_RECORDINGS) },
                testTag = "tab_recordings",
                modifier = Modifier.weight(1f)
            )
        }
    }
}

@Composable
private fun NavTabItem(
    icon: ImageVector,
    label: String,
    isSelected: Boolean,
    onClick: () -> Unit,
    testTag: String,
    modifier: Modifier = Modifier
) {
    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        Box(
            modifier = Modifier
                .size(52.dp)
                .clip(RoundedCornerShape(50))
                .background(if (isSelected) MedicalTeal else Color.Transparent)
                .clickable { onClick() }
                .testTag(testTag),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = if (isSelected) Color.White else clinicalColors().textSecondary,
                modifier = Modifier.size(24.dp)
            )
        }
    }
}
