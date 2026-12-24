package com.millmitra.app.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.millmitra.app.data.local.EntryType
import com.millmitra.app.data.local.MillEntry
import com.millmitra.app.data.repository.MillRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class MainViewModel(
    private val repository: MillRepository
) : ViewModel() {

    private val searchQuery = MutableStateFlow("")
    private val selectedFilter = MutableStateFlow<EntryType?>(null)

    // Emits entries strictly within the 7-day retention cutoff, filtered by chip & live search query
    val historyList: StateFlow<List<MillEntry>> = combine(
        repository.get7DayHistory(),
        searchQuery,
        selectedFilter
    ) { entries, query, filterType ->
        val trimmed = query.trim()
        entries.filter { entry ->
            val matchesType = filterType == null || entry.entryType == filterType
            val matchesQuery = trimmed.isEmpty() ||
                    entry.inputText.contains(trimmed, ignoreCase = true) ||
                    entry.outputText.contains(trimmed, ignoreCase = true)
            matchesType && matchesQuery
        }
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = emptyList()
    )

    fun setSearchQuery(query: String) {
        searchQuery.value = query
    }

    fun setFilterType(type: EntryType?) {
        selectedFilter.value = type
    }

    fun deleteEntry(id: Long) {
        viewModelScope.launch {
            repository.deleteEntryById(id)
        }
    }

    fun clearAllHistory() {
        viewModelScope.launch {
            repository.clearAllHistory()
        }
    }

    fun pruneOldHistory() {
        viewModelScope.launch {
            repository.pruneOldRecords()
        }
    }
}

class MainViewModelFactory(
    private val repository: MillRepository
) : ViewModelProvider.Factory {
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        if (modelClass.isAssignableFrom(MainViewModel::class.java)) {
            @Suppress("UNCHECKED_CAST")
            return MainViewModel(repository) as T
        }
        throw IllegalArgumentException("Unknown ViewModel class: ${modelClass.name}")
    }
}
