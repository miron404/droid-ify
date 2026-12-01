package com.looker.droidify.compose.repoDetail

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.navigation.toRoute
import com.looker.droidify.compose.repoDetail.navigation.RepoDetail
import com.looker.droidify.data.RepoRepository
import com.looker.droidify.datastore.SettingsRepository
import com.looker.droidify.datastore.get
import com.looker.droidify.datastore.model.DateFormatOption
import com.looker.droidify.utility.common.extension.asStateFlow
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class RepoDetailViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val repoRepository: RepoRepository,
    settingsRepository: SettingsRepository,
) : ViewModel() {

    private val route: RepoDetail = savedStateHandle.toRoute()
    val repoId = route.repoId

    val repo = repoRepository.repo(repoId).asStateFlow(null)
    val dateFormat = settingsRepository.get { dateFormat }.asStateFlow(DateFormatOption.DEFAULT)

    fun enableRepository(enable: Boolean) {
        viewModelScope.launch {
            repo.value?.let { repoRepository.enableRepository(it, enable) }
        }
    }

    fun deleteRepository(onDelete: () -> Unit) {
        viewModelScope.launch {
            repoRepository.deleteRepo(repoId)
            onDelete()
        }
    }
}
