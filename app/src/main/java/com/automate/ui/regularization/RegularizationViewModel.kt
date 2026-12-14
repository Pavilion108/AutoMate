package com.automate.ui.regularization

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.automate.engine.RegularizationCalc
import com.automate.engine.RegularizationManager
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class RegularizationViewModel @Inject constructor(
    private val manager: RegularizationManager
) : ViewModel() {

    data class ItemUi(
        val candidate: RegularizationManager.Candidate,
        val locationName: String,
        val remark: String = "",
        val applying: Boolean = false,
        val applied: Boolean = false,
        val result: String? = null
    ) {
        val previewRemark: String
            get() = RegularizationCalc.composeRemark(remark, locationName)
    }

    data class UiState(
        val loading: Boolean = true,
        val error: String? = null,
        val items: List<ItemUi> = emptyList()
    )

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    fun load() {
        viewModelScope.launch {
            _state.update { it.copy(loading = true, error = null) }
            try {
                val candidates = manager.buildCandidates()
                _state.value = UiState(
                    loading = false,
                    error = null,
                    items = candidates.map { candidate ->
                        ItemUi(
                            candidate = candidate,
                            locationName = candidate.locationName
                        )
                    }
                )
            } catch (e: Exception) {
                _state.value = UiState(
                    loading = false,
                    error = e.message ?: "Could not load the regularization window"
                )
            }
        }
    }

    fun onLocationChange(index: Int, value: String) =
        updateItem(index) { it.copy(locationName = value) }

    fun onRemarkChange(index: Int, value: String) =
        updateItem(index) { it.copy(remark = value) }

    fun apply(index: Int) {
        val item = _state.value.items.getOrNull(index) ?: return
        if (item.applying || item.applied) return
        updateItem(index) { it.copy(applying = true, result = null) }
        viewModelScope.launch {
            val result = manager.apply(item.candidate, item.locationName, item.remark)
            updateItem(index) {
                it.copy(
                    applying = false,
                    applied = result.success,
                    result = result.message
                )
            }
        }
    }

    fun applyAll() {
        _state.value.items.forEachIndexed { index, item ->
            if (!item.applied && !item.applying) apply(index)
        }
    }

    private fun updateItem(index: Int, transform: (ItemUi) -> ItemUi) {
        _state.update { state ->
            val items = state.items.toMutableList()
            val current = items.getOrNull(index) ?: return@update state
            items[index] = transform(current)
            state.copy(items = items)
        }
    }
}
