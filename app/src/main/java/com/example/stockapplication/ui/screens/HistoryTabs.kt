package com.example.stockapplication.ui.screens

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.example.stockapplication.R

enum class HistoryTab { SALES, EVENTS }

@Composable
fun HistoryTabRow(
    selected: HistoryTab,
    onSelect: (HistoryTab) -> Unit,
    modifier: Modifier = Modifier,
) {
    PrimaryTabRow(
        selectedTabIndex = selected.ordinal,
        modifier = modifier,
        containerColor = MaterialTheme.colorScheme.surface,
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) {
        HistoryTab.entries.forEach { tab ->
            Tab(
                selected = tab == selected,
                onClick = { onSelect(tab) },
                unselectedContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                text = {
                    Text(
                        stringResource(
                            when (tab) {
                                HistoryTab.SALES -> R.string.history_tab_sales
                                HistoryTab.EVENTS -> R.string.history_tab_events
                            }
                        )
                    )
                },
            )
        }
    }
}
