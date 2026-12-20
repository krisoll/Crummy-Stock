package com.example.stockapplication.ui.screens

import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ChevronLeft
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.unit.dp
import com.example.stockapplication.R
import com.example.stockapplication.data.Event
import com.example.stockapplication.data.EventCost
import com.example.stockapplication.data.formatCents
import com.example.stockapplication.ui.viewmodel.EventsUiState
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.roundToLong

private const val DAY_MILLIS = 86_400_000L

private fun startOfDay(ms: Long): Long = Calendar.getInstance().apply {
    timeInMillis = ms
    set(Calendar.HOUR_OF_DAY, 0)
    set(Calendar.MINUTE, 0)
    set(Calendar.SECOND, 0)
    set(Calendar.MILLISECOND, 0)
}.timeInMillis

private fun endOfDay(ms: Long): Long = startOfDay(ms) + DAY_MILLIS - 1L

private fun startOfMonth(ms: Long): Long = Calendar.getInstance().apply {
    timeInMillis = startOfDay(ms)
    set(Calendar.DAY_OF_MONTH, 1)
}.timeInMillis

private fun addMonths(ms: Long, delta: Int): Long = Calendar.getInstance().apply {
    timeInMillis = ms
    add(Calendar.MONTH, delta)
}.timeInMillis

private fun dayOfMonth(ms: Long): Int = Calendar.getInstance().apply { timeInMillis = ms }.get(Calendar.DAY_OF_MONTH)

private fun monthTitle(ms: Long): String =
    SimpleDateFormat("MMMM yyyy", Locale.getDefault()).format(Date(ms))

private fun formatDate(ms: Long): String =
    SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(ms))

private fun parseDate(text: String): Long? = runCatching {
    SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { isLenient = false }.parse(text.trim())?.time
}.getOrNull()?.let { startOfDay(it) }

private fun parseAmountCents(text: String): Long? =
    text.trim().replace(',', '.').toDoubleOrNull()?.takeIf { it >= 0 && it.isFinite() }
        ?.let { (it * 100.0).roundToLong() }

@Composable
fun EventsScreen(
    ui: EventsUiState,
    onSaveEvent: (Event) -> Unit,
    onDeleteEvent: (Event) -> Unit,
    onAddCost: (String, String, Long, Long, String) -> Unit,
    onDeleteCost: (EventCost) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val today = remember { startOfDay(System.currentTimeMillis()) }
    var monthStart by remember { mutableStateOf(startOfMonth(today)) }
    var selectedDay by remember { mutableStateOf(today) }
    var editingEvent by remember { mutableStateOf<Event?>(null) }
    var creatingEvent by remember { mutableStateOf(false) }
    var detailEventUuid by remember { mutableStateOf<String?>(null) }

    val weekdays = stringResource(R.string.events_weekdays).split(" ")
    val firstDayOffset = remember(monthStart) {
        val cal = Calendar.getInstance().apply { timeInMillis = monthStart }
        (cal.get(Calendar.DAY_OF_WEEK) + 5) % 7 // Monday = 0
    }
    val daysInMonth = remember(monthStart) {
        Calendar.getInstance().apply { timeInMillis = monthStart }.getActualMaximum(Calendar.DAY_OF_MONTH)
    }
    val cells: List<Long?> = remember(monthStart) {
        val out = ArrayList<Long?>()
        repeat(firstDayOffset) { out.add(null) }
        for (d in 0 until daysInMonth) out.add(monthStart + d * DAY_MILLIS)
        while (out.size % 7 != 0) out.add(null)
        out
    }
    val selectedEvents = ui.events.filter { it.covers(selectedDay, endOfDay(selectedDay)) }

    Column(
        modifier = modifier
            .fillMaxSize()
            .statusBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null)
            }
            Text(
                stringResource(R.string.events_title),
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.weight(1f),
            )
            Button(onClick = { creatingEvent = true }) {
                Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(4.dp))
                Text(stringResource(R.string.events_add))
            }
        }

        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
            Column(Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = { monthStart = addMonths(monthStart, -1) }) {
                        Icon(Icons.Default.ChevronLeft, contentDescription = null)
                    }
                    Text(
                        monthTitle(monthStart),
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.weight(1f),
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                    )
                    IconButton(onClick = { monthStart = addMonths(monthStart, 1) }) {
                        Icon(Icons.Default.ChevronRight, contentDescription = null)
                    }
                }
                Row(Modifier.fillMaxWidth()) {
                    weekdays.forEach { label ->
                        Text(
                            label,
                            modifier = Modifier.weight(1f),
                            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                            style = MaterialTheme.typography.labelMedium,
                        )
                    }
                }
                cells.chunked(7).forEach { week ->
                    Row(Modifier.fillMaxWidth()) {
                        week.forEach { day ->
                            if (day == null) {
                                Spacer(Modifier.weight(1f).height(46.dp))
                            } else {
                                val hasEvent = ui.events.any { it.covers(day, endOfDay(day)) }
                                val isSelected = day == selectedDay
                                val isToday = day == today
                                val borderColor = if (isSelected) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.outlineVariant
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(46.dp)
                                        .padding(2.dp)
                                        .border(1.dp, borderColor, RoundedCornerShape(6.dp))
                                        .clickable { selectedDay = day },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                        Text(
                                            dayOfMonth(day).toString(),
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = if (isToday || isSelected) FontWeight.Bold else FontWeight.Normal,
                                            color = if (isSelected) MaterialTheme.colorScheme.primary
                                            else MaterialTheme.colorScheme.onSurface,
                                        )
                                        if (hasEvent) {
                                            Text("•", style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.error)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        Text(
            stringResource(R.string.events_selected_day, formatDate(selectedDay)),
            style = MaterialTheme.typography.titleMedium,
        )
        if (selectedEvents.isEmpty()) {
            Text(
                stringResource(R.string.events_empty_day),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        selectedEvents.forEach { event ->
            val costs = ui.costs.filter { it.eventUuid == event.uuid }
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { detailEventUuid = event.uuid },
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)),
            ) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(event.name, style = MaterialTheme.typography.titleMedium)
                    Text(
                        if (startOfDay(event.startAt) == event.endAt.let { startOfDay(it) }) {
                            formatDate(event.startAt)
                        } else {
                            "${formatDate(event.startAt)} → ${formatDate(event.endAt)}"
                        },
                        style = MaterialTheme.typography.bodySmall,
                    )
                    if (event.place.isNotBlank()) Text(event.place, style = MaterialTheme.typography.bodySmall)
                    Text(
                        stringResource(R.string.events_cost_total, formatCents(costs.sumOf { it.amountCents })),
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }
    }

    if (creatingEvent || editingEvent != null) {
        EventEditorDialog(
            existing = editingEvent,
            initialDay = selectedDay,
            onDismiss = { creatingEvent = false; editingEvent = null },
            onSave = { event ->
                onSaveEvent(event)
                creatingEvent = false
                editingEvent = null
            },
        )
    }

    val detailEvent = ui.events.firstOrNull { it.uuid == detailEventUuid }
    if (detailEvent != null) {
        EventDetailDialog(
            event = detailEvent,
            costs = ui.costs.filter { it.eventUuid == detailEvent.uuid }.sortedBy { it.spentAt },
            onDismiss = { detailEventUuid = null },
            onEdit = { editingEvent = detailEvent; detailEventUuid = null },
            onDelete = { onDeleteEvent(detailEvent); detailEventUuid = null },
            onAddCost = { label, amount, spentAt, note ->
                onAddCost(detailEvent.uuid, label, amount, spentAt, note)
            },
            onDeleteCost = onDeleteCost,
        )
    }
}

@Composable
private fun EventEditorDialog(
    existing: Event?,
    initialDay: Long,
    onDismiss: () -> Unit,
    onSave: (Event) -> Unit,
) {
    var name by remember(existing) { mutableStateOf(existing?.name.orEmpty()) }
    var place by remember(existing) { mutableStateOf(existing?.place.orEmpty()) }
    var notes by remember(existing) { mutableStateOf(existing?.notes.orEmpty()) }
    var startText by remember(existing) { mutableStateOf(formatDate(existing?.startAt ?: initialDay)) }
    var endText by remember(existing) { mutableStateOf(formatDate(existing?.endAt ?: initialDay)) }
    var error by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(if (existing == null) R.string.events_new_title else R.string.events_edit_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(name, { name = it }, label = { Text(stringResource(R.string.events_name)) }, modifier = Modifier.fillMaxWidth(), singleLine = true)
                OutlinedTextField(place, { place = it }, label = { Text(stringResource(R.string.events_place)) }, modifier = Modifier.fillMaxWidth(), singleLine = true)
                OutlinedTextField(startText, { startText = it }, label = { Text(stringResource(R.string.events_start_date)) }, modifier = Modifier.fillMaxWidth(), singleLine = true)
                OutlinedTextField(endText, { endText = it }, label = { Text(stringResource(R.string.events_end_date)) }, modifier = Modifier.fillMaxWidth(), singleLine = true)
                OutlinedTextField(notes, { notes = it }, label = { Text(stringResource(R.string.events_notes)) }, modifier = Modifier.fillMaxWidth())
                if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val start = parseDate(startText)
                val end = parseDate(endText) ?: start
                if (name.isBlank()) { error = "Name required" }
                else if (start == null || end == null) { error = "Use YYYY-MM-DD" }
                else if (end < start) { error = "End date is before start date" }
                else {
                    onSave(
                        Event(
                            id = existing?.id ?: 0L,
                            name = name.trim(),
                            startAt = start,
                            endAt = endOfDay(end),
                            place = place.trim(),
                            notes = notes.trim(),
                            archived = existing?.archived ?: false,
                            uuid = existing?.uuid.orEmpty(),
                            at = existing?.at ?: 0L,
                            dirty = existing?.dirty ?: 0,
                        )
                    )
                }
            }) { Text(stringResource(R.string.events_save)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.events_cancel)) } },
    )
}

@Composable
private fun EventDetailDialog(
    event: Event,
    costs: List<EventCost>,
    onDismiss: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onAddCost: (String, Long, Long, String) -> Unit,
    onDeleteCost: (EventCost) -> Unit,
) {
    var label by remember { mutableStateOf("") }
    var amountText by remember { mutableStateOf("") }
    var costDate by remember { mutableStateOf(formatDate(System.currentTimeMillis())) }
    var note by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(event.name) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("${formatDate(event.startAt)} → ${formatDate(event.endAt)}", style = MaterialTheme.typography.bodySmall)
                if (event.place.isNotBlank()) Text(event.place, style = MaterialTheme.typography.bodyMedium)
                if (event.notes.isNotBlank()) Text(event.notes, style = MaterialTheme.typography.bodySmall)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = onEdit) { Text(stringResource(R.string.events_edit)) }
                    TextButton(onClick = onDelete) {
                        Text(stringResource(R.string.events_delete), color = MaterialTheme.colorScheme.error)
                    }
                }
                HorizontalDivider()
                Text(
                    stringResource(R.string.events_cost_total, formatCents(costs.sumOf { it.amountCents })),
                    style = MaterialTheme.typography.titleMedium,
                )
                costs.forEach { cost ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("${cost.label.ifBlank { stringResource(R.string.events_cost_untitled) }} — ${formatCents(cost.amountCents)}")
                            Text(
                                listOf(formatDate(cost.spentAt), cost.note).filter { it.isNotBlank() }.joinToString(" · "),
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        IconButton(onClick = { onDeleteCost(cost) }) {
                            Icon(Icons.Default.Delete, contentDescription = stringResource(R.string.events_delete_cost))
                        }
                    }
                }
                HorizontalDivider()
                Text(stringResource(R.string.events_add_cost_title), style = MaterialTheme.typography.titleSmall)
                OutlinedTextField(label, { label = it }, label = { Text(stringResource(R.string.events_cost_label)) }, modifier = Modifier.fillMaxWidth(), singleLine = true)
                OutlinedTextField(
                    amountText, { amountText = it },
                    label = { Text(stringResource(R.string.events_cost_amount)) },
                    modifier = Modifier.fillMaxWidth(), singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                )
                OutlinedTextField(costDate, { costDate = it }, label = { Text(stringResource(R.string.events_cost_date)) }, modifier = Modifier.fillMaxWidth(), singleLine = true)
                OutlinedTextField(note, { note = it }, label = { Text(stringResource(R.string.events_cost_note)) }, modifier = Modifier.fillMaxWidth(), singleLine = true)
                if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val amount = parseAmountCents(amountText)
                val date = parseDate(costDate)
                if (label.isBlank()) { error = "Label required" }
                else if (amount == null) { error = "Enter a valid amount" }
                else if (date == null) { error = "Use YYYY-MM-DD" }
                else {
                    onAddCost(label.trim(), amount, date, note.trim())
                    label = ""; amountText = ""; note = ""; error = ""
                }
            }) { Text(stringResource(R.string.events_add_cost)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.events_close)) } },
    )
}
