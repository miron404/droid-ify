package com.looker.droidify.ui.appDetail

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.looker.droidify.BuildConfig
import com.looker.droidify.data.PrivacyRepository
import com.looker.droidify.data.local.model.RBLog
import com.looker.droidify.data.model.toPackageName
import com.looker.droidify.database.Database
import com.looker.droidify.datastore.CustomButtonRepository
import com.looker.droidify.datastore.SettingsRepository
import com.looker.droidify.datastore.model.CustomButton
import com.looker.droidify.datastore.model.InstallerType
import com.looker.droidify.installer.InstallManager
import com.looker.droidify.installer.installers.isShizukuAlive
import com.looker.droidify.installer.installers.isShizukuGranted
import com.looker.droidify.installer.installers.isShizukuInstalled
import com.looker.droidify.installer.installers.isSuiAvailable
import com.looker.droidify.installer.installers.requestPermissionListener
import com.looker.droidify.installer.model.InstallItem
import com.looker.droidify.installer.model.InstallState
import com.looker.droidify.model.InstalledItem
import com.looker.droidify.model.Product
import com.looker.droidify.model.Repository
import com.looker.droidify.model.findSuggested
import com.looker.droidify.network.Downloader
import com.looker.droidify.sync.v2.AntiFeatureIndex
import com.looker.droidify.sync.v2.model.AntiFeatureReason
import com.looker.droidify.utility.common.extension.asStateFlow
import com.looker.droidify.utility.extension.combine
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

@HiltViewModel
class AppDetailViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val installer: InstallManager,
    private val settingsRepository: SettingsRepository,
    private val downloader: Downloader,
    customButtonRepository: CustomButtonRepository,
    privacyRepository: PrivacyRepository,
    savedStateHandle: SavedStateHandle,
) : ViewModel() {

    val packageName: String = requireNotNull(savedStateHandle[ARG_PACKAGE_NAME])

    private val repoAddress: StateFlow<String?> =
        savedStateHandle.getStateFlow(ARG_REPO_ADDRESS, null)

    val installerState: StateFlow<InstallState?> =
        installer.state.mapNotNull { stateMap ->
            stateMap[packageName.toPackageName()]
        }.asStateFlow(null)

    val customButtons: StateFlow<List<CustomButton>> = customButtonRepository.buttons
        .asStateFlow(emptyList())

    private val appState =
        combine(
            Database.ProductAdapter.getStream(packageName),
            Database.RepositoryAdapter.getAllStream(),
            Database.InstalledAdapter.getStream(packageName),
            privacyRepository.getRBLogs(packageName),
            privacyRepository.getLatestDownloadStats(packageName),
            repoAddress,
            settingsRepository.data,
        ) { products, repositories, installedItem, rblogs, downloads, suggestedAddress, settings ->
            val idAndRepos = repositories.associateBy { it.id }
            val filteredProducts = products.filter { product ->
                idAndRepos[product.repositoryId] != null
            }
            AppDetailUiState(
                products = filteredProducts,
                repos = repositories,
                rblogs = rblogs,
                downloads = downloads,
                installedItem = installedItem,
                isFavourite = packageName in settings.favouriteApps,
                allowIncompatibleVersions = settings.incompatibleVersions,
                isSelf = packageName == BuildConfig.APPLICATION_ID,
                addressIfUnavailable = suggestedAddress,
            )
        }.asStateFlow(AppDetailUiState())

    val state = combine(appState, AntiFeatureIndex.revision) { state, _ ->
        val reasons = buildMap {
            for (product in state.products) {
                val release = product.displayRelease ?: continue
                val repository = state.repos.first { it.id == product.repositoryId }
                val byHash = AntiFeatureIndex.forPackage(context, repository, packageName)
                val details = byHash[release.hash.lowercase()].orEmpty()
                if (details.isNotEmpty()) put(repository.id, details)
            }
        }
        state.copy(antiFeatureReasons = reasons)
    }.asStateFlow(AppDetailUiState())

    init {
        viewModelScope.launch {
            appState.map { state ->
                val sources = state.repos.associateBy(Repository::id)
                state.products.mapNotNull { product ->
                    sources[product.repositoryId]?.let { product to it }
                }.findSuggested(state.installedItem)?.let { (product, repository) ->
                    product.displayRelease?.takeIf { product.antiFeatures.isNotEmpty() }
                        ?.let { repository to it.hash }
                }
            }.distinctUntilChanged().collectLatest { selected ->
                val (repository, hash) = selected ?: return@collectLatest
                AntiFeatureIndex.ensureForRelease(context, downloader, repository, packageName, hash)
            }
        }
    }

    fun shizukuState(context: Context): ShizukuState? {
        val isSelected =
            runBlocking { settingsRepository.getInitial().installerType == InstallerType.SHIZUKU }
        if (!isSelected) return null
        val isAlive = isShizukuAlive()
        val isSuiAvailable = isSuiAvailable()
        if (isSuiAvailable) return null

        val isGranted = if (isAlive) {
            if (isShizukuGranted()) {
                true
            } else {
                runBlocking { requestPermissionListener() }
            }
        } else {
            false
        }
        return ShizukuState(
            isNotInstalled = !isShizukuInstalled(context),
            isNotGranted = !isGranted,
            isNotAlive = !isAlive,
        )
    }

    fun setDefaultInstaller() {
        viewModelScope.launch {
            settingsRepository.setInstallerType(InstallerType.Default)
        }
    }

    suspend fun shouldIgnoreSignature(): Boolean {
        return settingsRepository.getInitial().ignoreSignature
    }

    fun setFavouriteState() {
        viewModelScope.launch {
            settingsRepository.toggleFavourites(packageName)
        }
    }

    fun installPackage(packageName: String, fileName: String) {
        viewModelScope.launch {
            val installItem = InstallItem(
                packageName = packageName.toPackageName(),
                installFileName = fileName,
            )
            installer install installItem
        }
    }

    fun uninstallPackage() {
        viewModelScope.launch {
            installer uninstall packageName.toPackageName()
        }
    }

    fun removeQueue() {
        viewModelScope.launch {
            installer remove packageName.toPackageName()
        }
    }

    companion object {
        const val ARG_PACKAGE_NAME = "package_name"
        const val ARG_REPO_ADDRESS = "repo_address"
    }
}

data class ShizukuState(
    val isNotInstalled: Boolean,
    val isNotGranted: Boolean,
    val isNotAlive: Boolean,
) {
    val check: Boolean
        get() = isNotInstalled || isNotAlive || isNotGranted
}

data class AppDetailUiState(
    val products: List<Product> = emptyList(),
    val repos: List<Repository> = emptyList(),
    val rblogs: List<RBLog> = emptyList(),
    val downloads: Long = -1,
    val installedItem: InstalledItem? = null,
    val isSelf: Boolean = false,
    val isFavourite: Boolean = false,
    val allowIncompatibleVersions: Boolean = false,
    val addressIfUnavailable: String? = null,
    val antiFeatureReasons: Map<Long, Map<String, AntiFeatureReason>> = emptyMap(),
)
