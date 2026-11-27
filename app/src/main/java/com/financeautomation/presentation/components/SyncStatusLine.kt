package com.financeautomation.presentation.components

import android.content.res.Configuration
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.financeautomation.R
import com.financeautomation.presentation.theme.FinanceAutomationTheme
import com.financeautomation.presentation.theme.FinanceShapes
import com.financeautomation.presentation.theme.FinanceTheme

/**
 * Resolves the relative wording for the last sync time from string resources.
 */
@Composable
fun resolveLastSyncWording(lastSyncTimestamp: Long?, nowMillis: Long = System.currentTimeMillis()): String {
    if (lastSyncTimestamp == null || lastSyncTimestamp <= 0L) {
        return stringResource(R.string.sync_not_synced_yet)
    }
    val elapsed = nowMillis - lastSyncTimestamp
    return when {
        elapsed < 60_000L -> stringResource(R.string.sync_synced_just_now)
        elapsed < 3_600_000L -> stringResource(R.string.sync_synced_minutes_ago, (elapsed / 60_000L).toInt())
        elapsed < 86_400_000L -> stringResource(R.string.sync_synced_hours_ago, (elapsed / 3_600_000L).toInt())
        else -> stringResource(R.string.sync_synced_days_ago, (elapsed / 86_400_000L).toInt())
    }
}

/**
 * Resolves the relative wording for the last sync time.
 * - null or non-positive: "Not synced yet"
 * - < 1 min: "Synced just now"
 * - < 60 min: "Synced {m}m ago"
 * - < 24 hours: "Synced {h}h ago"
 * - >= 24 hours: "Synced {d}d ago"
 */
fun formatLastSyncWording(lastSyncTimestamp: Long?, nowMillis: Long = System.currentTimeMillis()): String {
    if (lastSyncTimestamp == null || lastSyncTimestamp <= 0L) {
        return "Not synced yet"
    }
    val elapsed = nowMillis - lastSyncTimestamp
    return when {
        elapsed < 60_000L -> "Synced just now"
        elapsed < 3_600_000L -> "Synced ${elapsed / 60_000L}m ago"
        elapsed < 86_400_000L -> "Synced ${elapsed / 3_600_000L}h ago"
        else -> "Synced ${elapsed / 86_400_000L}d ago"
    }
}

/**
 * Standard single-line quiet sync status indicator.
 * Typography: 12sp Medium.
 * States:
 * - "Synced 2m ago" (neutral)
 * - "N waiting to sync" (neutral)
 * - "N failed, tap to fix" (secondary container pill, chevron, opens failed items in Needs Review)
 * - "Offline, N waiting to sync" (neutral)
 * No pills for neutral states, no animated icons.
 */
@Composable
fun SyncStatusLine(
    modifier: Modifier = Modifier,
    waitingCount: Int = 0,
    failedCount: Int = 0,
    isSyncing: Boolean = false,
    isOffline: Boolean = false,
    lastSyncTimestamp: Long? = null,
    lastSyncedText: String? = null,
    nowMillis: Long = System.currentTimeMillis(),
    onFailedClick: () -> Unit = {},
    onClick: (() -> Unit)? = null
) {
    if (failedCount > 0) {
        // Calm secondary container pill with chevron
        Surface(
            shape = FinanceShapes.pill,
            color = MaterialTheme.colorScheme.secondaryContainer,
            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
            modifier = modifier.clickable(
                role = Role.Button,
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onFailedClick
            )
        ) {
            Row(
                modifier = Modifier.padding(horizontal = FinanceTheme.spacing.compact, vertical = FinanceTheme.spacing.xxs),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(FinanceTheme.spacing.xs)
            ) {
                Text(
                    text = stringResource(R.string.sync_status_failed_tap_to_fix, failedCount),
                    style = FinanceTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSecondaryContainer
                )
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSecondaryContainer,
                    modifier = Modifier.size(FinanceTheme.sizes.iconXs)
                )
            }
        }
    } else {
        val resolvedLastSync = lastSyncedText ?: resolveLastSyncWording(lastSyncTimestamp, nowMillis)
        val statusText = when {
            isOffline -> if (waitingCount > 0) stringResource(R.string.sync_offline_waiting_count, waitingCount) else stringResource(R.string.sync_offline)
            waitingCount > 0 -> stringResource(R.string.sync_waiting_count, waitingCount)
            isSyncing -> stringResource(R.string.sync_syncing)
            else -> resolvedLastSync
        }

        Row(
            modifier = modifier
                .then(
                    if (onClick != null) {
                        Modifier.clickable(
                            role = Role.Button,
                            onClick = onClick
                        )
                    } else {
                        Modifier
                    }
                )
                .padding(vertical = FinanceTheme.spacing.xxs),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = statusText,
                style = FinanceTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Preview(name = "Synced - Normal Font", showBackground = true, fontScale = 1.0f)
@Composable
private fun SyncStatusLinePreviewSyncedNormal() {
    FinanceAutomationTheme(darkTheme = false) {
        SyncStatusLine(lastSyncedText = "Synced 2m ago")
    }
}

@Preview(name = "Waiting - Normal Font", showBackground = true, fontScale = 1.0f)
@Composable
private fun SyncStatusLinePreviewWaitingNormal() {
    FinanceAutomationTheme(darkTheme = false) {
        SyncStatusLine(waitingCount = 3)
    }
}

@Preview(name = "Failed - Normal Font", showBackground = true, fontScale = 1.0f)
@Composable
private fun SyncStatusLinePreviewFailedNormal() {
    FinanceAutomationTheme(darkTheme = false) {
        SyncStatusLine(failedCount = 1)
    }
}

@Preview(name = "Offline - Normal Font", showBackground = true, fontScale = 1.0f)
@Composable
private fun SyncStatusLinePreviewOfflineNormal() {
    FinanceAutomationTheme(darkTheme = false) {
        SyncStatusLine(isOffline = true, waitingCount = 2)
    }
}

@Preview(name = "Failed - Font 1.3", showBackground = true, fontScale = 1.3f)
@Composable
private fun SyncStatusLinePreviewFailedLargeFont() {
    FinanceAutomationTheme(darkTheme = false) {
        SyncStatusLine(failedCount = 2)
    }
}

@Preview(name = "Failed - Dark", showBackground = true, fontScale = 1.0f, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
private fun SyncStatusLinePreviewFailedDark() {
    FinanceAutomationTheme(darkTheme = true) {
        SyncStatusLine(failedCount = 1)
    }
}
