package com.example.stockapplication.ui.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.example.stockapplication.StockApplication
import com.example.stockapplication.data.Event
import com.example.stockapplication.data.EventCost
import com.example.stockapplication.data.StockRepository
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class EventsUiState(
    val events: List<Event> = emptyList(),
    val costs: List<EventCost> = emptyList(),
)

/** Trade-show calendar and its per-event expenses. */
class EventsViewModel(private val repository: StockRepository) : ViewModel() {
    val uiState: StateFlow<EventsUiState> = combine(
        repository.observeEvents(),
        repository.observeEventCosts(),
    ) { events, costs -> EventsUiState(events = events, costs = costs) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), EventsUiState())

    fun saveEvent(event: Event) {
        viewModelScope.launch { repository.saveEvent(event) }
    }

    fun deleteEvent(event: Event) {
        viewModelScope.launch { repository.deleteEvent(event) }
    }

    fun addCost(eventUuid: String, label: String, amountCents: Long, spentAt: Long, note: String) {
        viewModelScope.launch {
            repository.addEventCost(eventUuid, label, amountCents, spentAt, note)
        }
    }

    fun deleteCost(cost: EventCost) {
        viewModelScope.launch { repository.deleteEventCost(cost) }
    }

    companion object {
        fun factory(app: StockApplication): ViewModelProvider.Factory = viewModelFactory {
            initializer { EventsViewModel(app.repository) }
        }
    }
}
