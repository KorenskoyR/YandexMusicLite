package com.korenskoy.yandexmusic.presentation.main

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.repository.LibraryRepository
import com.korenskoy.yandexmusic.data.repository.SearchHistoryRepository
import com.korenskoy.yandexmusic.data.repository.SearchRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/** The search tab: search as you type, recent searches, and the charts shown before a query. */
@HiltViewModel
class SearchViewModel @Inject constructor(
    private val searchRepository: SearchRepository,
    private val historyRepository: SearchHistoryRepository,
    private val libraryRepository: LibraryRepository
) : ViewModel() {

    private val _query = MutableStateFlow("")
    val query: StateFlow<String> = _query.asStateFlow()

    private val _found = MutableStateFlow(SearchRepository.SearchResults())
    /** Artists and albums matching the query (tracks are in [results]). */
    val found: StateFlow<SearchRepository.SearchResults> = _found.asStateFlow()

    private val _results = MutableStateFlow<List<TrackDetailsDto>>(emptyList())
    val results: StateFlow<List<TrackDetailsDto>> = _results.asStateFlow()

    private val _suggestions = MutableStateFlow<List<String>>(emptyList())
    val suggestions: StateFlow<List<String>> = _suggestions.asStateFlow()

    private val _correctedQuery = MutableStateFlow<String?>(null)
    val correctedQuery: StateFlow<String?> = _correctedQuery.asStateFlow()

    private val _originalQuery = MutableStateFlow<String?>(null)
    val originalQuery: StateFlow<String?> = _originalQuery.asStateFlow()

    private val _isSearching = MutableStateFlow(false)
    val isSearching: StateFlow<Boolean> = _isSearching.asStateFlow()

    private val _searchError = MutableStateFlow(false)
    val searchError: StateFlow<Boolean> = _searchError.asStateFlow()

    val history: StateFlow<List<String>> = historyRepository.history
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val weeklyHits: StateFlow<List<TrackDetailsDto>> = libraryRepository.weeklyHits
    val topChart: StateFlow<List<TrackDetailsDto>> = libraryRepository.topChart
    val trendTracks: StateFlow<List<TrackDetailsDto>> = libraryRepository.trendTracks

    fun loadMoreHits() = libraryRepository.loadMoreHits()

    fun loadMoreTrends() = libraryRepository.loadMoreTrends()

    private var searchJob: Job? = null
    private var suggestJob: Job? = null

    fun onQueryChange(query: String) {
        _query.value = query
        searchJob?.cancel()
        suggestJob?.cancel()
        val trimmed = query.trim()
        if (trimmed.length >= 2) {
            _searchError.value = false
            suggestJob = viewModelScope.launch {
                try {
                    delay(150L)
                    _suggestions.value = searchRepository.suggest(trimmed).suggestions
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                }
            }
            launchSearch(trimmed, debounceMs = 300L)
        } else {
            _found.value = SearchRepository.SearchResults()
            _results.value = emptyList()
            _suggestions.value = emptyList()
            _correctedQuery.value = null
            _originalQuery.value = null
            _isSearching.value = false
            _searchError.value = false
        }
    }

    /** Executes search immediately (used when picking a suggestion, history item, or retrying after an error). */
    fun searchImmediate(query: String) {
        _query.value = query
        searchJob?.cancel()
        suggestJob?.cancel()
        _suggestions.value = emptyList()
        val trimmed = query.trim()
        if (trimmed.length >= 2) {
            _searchError.value = false
            launchSearch(trimmed, debounceMs = 0L)
        } else {
            onQueryChange(query)
        }
    }

    fun retry() {
        val trimmed = _query.value.trim()
        if (trimmed.length < 2) return
        searchJob?.cancel()
        _searchError.value = false
        launchSearch(trimmed, debounceMs = 0L)
    }

    private fun launchSearch(trimmed: String, debounceMs: Long) {
        searchJob = viewModelScope.launch {
            try {
                if (debounceMs > 0L) delay(debounceMs)
                _isSearching.value = true
                _searchError.value = false
                val found = searchRepository.search(trimmed)
                _found.value = found
                _results.value = found.tracks
                _correctedQuery.value = found.correctedQuery
                _originalQuery.value = found.originalQuery
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("SearchViewModel", "Search error", e)
                _found.value = SearchRepository.SearchResults()
                _results.value = emptyList()
                _correctedQuery.value = null
                _searchError.value = true
            } finally {
                _isSearching.value = false
            }
        }
    }

    /**
     * Keeps the query in the recent searches. Called when the user commits to it (the keyboard's search
     * key, or opening a result), not on every keystroke — "ра", "рад" are not searches.
     */
    fun rememberQuery() {
        val text = _query.value
        viewModelScope.launch { historyRepository.add(text) }
    }

    fun removeFromHistory(query: String) {
        viewModelScope.launch { historyRepository.remove(query) }
    }

    fun clearHistory() {
        viewModelScope.launch { historyRepository.clear() }
    }
}
