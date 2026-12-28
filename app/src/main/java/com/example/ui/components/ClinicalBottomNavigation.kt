package com.example.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Assessment
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.FiberManualRecord
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.ShowChart
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.ui.AppTab
import com.example.ui.theme.ClinicalSurface
import com.example.ui.theme.ClinicalTextSecondary
import com.example.ui.theme.MedicalTeal

@Composable
fun ClinicalBottomNavigation(
    selectedTab: AppTab,
    onTabSelected: (AppTab) -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .background(ClinicalSurface)
            .navigationBarsPadding()
            .padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.SpaceAround,
        verticalAlignment = Alignment.CenterVertically
    ) {
        NavTabItem(
            icon = Icons.Default.FiberManualRecord,
            label = "Live ECG",
            isSelected = selectedTab == AppTab.LIVE_OSCILLOSCOPE,
            onClick = { onTabSelected(AppTab.LIVE_OSCILLOSCOPE) },
            testTag = "tab_live"
        )
        NavTabItem(
            icon = Icons.Default.Assessment,
            label = "Analysis",
            isSelected = selectedTab == AppTab.PERIODIC ||
                selectedTab == AppTab.HRV ||
                selectedTab == AppTab.ACTIVITY ||
                selectedTab == AppTab.WAVES ||
                selectedTab == AppTab.ARRHYTHMIA_SNAPSHOTS,
            onClick = { onTabSelected(AppTab.PERIODIC) },
            testTag = "tab_analyze"
        )
        NavTabItem(
            icon = Icons.Default.ShowChart,
            label = "ECG Strip",
            isSelected = selectedTab == AppTab.ECG_STRIP,
            onClick = { onTabSelected(AppTab.ECG_STRIP) },
            testTag = "tab_ecg"
        )
        NavTabItem(
            icon = Icons.Default.Description,
            label = "Holter",
            isSelected = selectedTab == AppTab.HOLTER_REPORT,
            onClick = { onTabSelected(AppTab.HOLTER_REPORT) },
            testTag = "tab_holter_report"
        )
        NavTabItem(
            icon = Icons.Default.History,
            label = "Recordings",
            isSelected = selectedTab == AppTab.SAVED_RECORDINGS,
            onClick = { onTabSelected(AppTab.SAVED_RECORDINGS) },
            testTag = "tab_saved"
        )
    }
}

@Composable
private fun NavTabItem(
    icon: ImageVector,
    label: String,
    isSelected: Boolean,
    onClick: () -> Unit,
    testTag: String
) {
    Column(
        modifier = Modifier
            .heightIn(min = 48.dp)
            .clickable { onClick() }
            .padding(horizontal = 8.dp, vertical = 6.dp)
            .testTag(testTag),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Icon(
            imageVector = icon,
            contentDescription = label,
            tint = if (isSelected) MedicalTeal else ClinicalTextSecondary,
            modifier = Modifier.size(21.dp)
        )
        Spacer(modifier = Modifier.height(2.dp))
        Text(
            text = label,
            fontSize = 10.sp,
            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
            color = if (isSelected) MedicalTeal else ClinicalTextSecondary
        )
    }
}
