package me.rerere.rikkahub.ui.pages.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.launch
import me.rerere.rikkahub.data.datastore.DisplaySetting
import me.rerere.rikkahub.data.datastore.SettingsStore

class ProfileVM(
    private val settingsStore: SettingsStore,
) : ViewModel() {
    fun updateDisplaySetting(transform: (DisplaySetting) -> DisplaySetting) {
        viewModelScope.launch {
            settingsStore.update { it.copy(displaySetting = transform(it.displaySetting)) }
        }
    }
}
