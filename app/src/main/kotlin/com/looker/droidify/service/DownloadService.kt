package com.looker.droidify.service

import android.app.PendingIntent
import android.content.Intent
import android.graphics.Color
import androidx.core.app.NotificationCompat
import androidx.core.net.toUri
import com.looker.droidify.BuildConfig
import com.looker.droidify.MainActivity
import com.looker.droidify.R.string.connection_error_DESC
import com.looker.droidify.R.string.could_not_download_FORMAT
import com.looker.droidify.R.string.could_not_validate_FORMAT
import com.looker.droidify.R.string.http_error_DESC
import com.looker.droidify.R.string.io_error_DESC
import com.looker.droidify.R.string.socket_error_DESC
import com.looker.droidify.R.string.unknown_error_DESC
import com.looker.droidify.data.model.toPackageName
import com.looker.droidify.datastore.SettingsRepository
import com.looker.droidify.datastore.model.InstallerType
import com.looker.droidify.installer.InstallManager
import com.looker.droidify.installer.model.InstallItem
import com.looker.droidify.installer.model.InstallState
import com.looker.droidify.model.Release
import com.looker.droidify.model.Repository
import com.looker.droidify.network.DataSize
import com.looker.droidify.network.Downloader
import com.looker.droidify.network.NetworkResponse
import com.looker.droidify.network.downloadValidatorFile
import com.looker.droidify.network.header.authentication
import com.looker.droidify.network.percentBy
import com.looker.droidify.network.validation.ValidationResult
import com.looker.droidify.utility.common.Constants
import com.looker.droidify.utility.common.SdkCheck
import com.looker.droidify.utility.common.cache.Cache
import com.looker.droidify.utility.common.createNotificationChannel
import com.looker.droidify.utility.common.extension.notificationManager
import com.looker.droidify.utility.common.extension.startForegroundSafe
import com.looker.droidify.utility.common.extension.startServiceCompat
import com.looker.droidify.utility.common.extension.stopForegroundCompat
import com.looker.droidify.utility.common.extension.toPendingIntent
import com.looker.droidify.utility.common.extension.updateAsMutable
import com.looker.droidify.utility.notifications.createInstallNotification
import com.looker.droidify.utility.notifications.installNotification
import dagger.hilt.android.AndroidEntryPoint
import java.io.EOFException
import java.io.File
import java.net.ProtocolException
import java.net.SocketException
import java.net.UnknownHostException
import javax.inject.Inject
import kotlin.random.Random
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.sample
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.looker.droidify.R.string as stringRes

@AndroidEntryPoint
class DownloadService : ConnectionService<DownloadService.Binder>() {
    companion object {
        private const val ACTION_CANCEL = "${BuildConfig.APPLICATION_ID}.intent.action.CANCEL"
        private const val NOTIFICATION_UPDATE_SAMPLING = 400L
        private const val MAX_RETRIES = 2
        private const val MAX_RETRY_DELAY_MILLIS = 5_000L
    }

    @Inject
    lateinit var settingsRepository: SettingsRepository

    @Inject
    lateinit var downloader: Downloader

    @Inject
    lateinit var installer: InstallManager

    sealed class State(val packageName: String) {
        data object Idle : State("")
        data class Connecting(val name: String) : State(name)
        data class Downloading(val name: String, val read: DataSize, val total: DataSize?) : State(
            name,
        )

        data class Error(val name: String) : State(name)
        data class Cancel(val name: String) : State(name)
        data class Success(val name: String, val release: Release) : State(name)
    }

    data class DownloadState(
        val currentItem: State = State.Idle,
        val queue: List<String> = emptyList(),
    ) {
        infix fun isDownloading(packageName: String): Boolean =
            currentItem.packageName == packageName && (
                currentItem is State.Connecting || currentItem is State.Downloading
                )

        infix fun isComplete(packageName: String): Boolean =
            currentItem.packageName == packageName && (
                currentItem is State.Error ||
                    currentItem is State.Cancel ||
                    currentItem is State.Success ||
                    currentItem is State.Idle
                )
    }

    private val _downloadState = MutableStateFlow(DownloadState())

    private class Task(
        val packageName: String,
        val name: String,
        val release: Release,
        val url: String,
        val authentication: String,
        val isUpdate: Boolean = false,
    ) {
        val notificationTag: String
            get() = "download-$packageName"
    }

    private data class CurrentTask(val task: Task, val job: Job)

    private var started = false
    private var foregroundFailed = false
    private val tasks = mutableListOf<Task>()
    private var currentTask: CurrentTask? = null

    inner class Binder : android.os.Binder() {
        val downloadState = _downloadState.asStateFlow()
        fun enqueue(
            packageName: String,
            name: String,
            repository: Repository,
            release: Release,
            isUpdate: Boolean = false,
        ) {
            val task = Task(
                packageName = packageName,
                name = name,
                release = release,
                url = release.getDownloadUrl(repository),
                authentication = repository.authentication,
                isUpdate = isUpdate,
            )
            lifecycleScope.launch { enqueueTask(task) }
        }

        fun cancel(packageName: String) {
            lifecycleScope.launch {
                cancelTasks(packageName)
                cancelCurrentTask(packageName)
            }
        }
    }

    private suspend fun enqueueTask(task: Task) {
        if (foregroundFailed) return
        if (Cache.getReleaseFile(this, task.release.cacheFileName).exists()) {
            publishSuccess(task)
            return
        }
        cancelTasks(task.packageName)
        cancelCurrentTask(task.packageName)
        notificationManager?.cancel(task.notificationTag, Constants.NOTIFICATION_ID_DOWNLOADING)
        tasks += task
        updateCurrentQueue { add(task.packageName) }
        handleDownload()
    }

    private val binder = Binder()
    override fun onBind(intent: Intent): Binder = binder

    @OptIn(FlowPreview::class)
    override fun onCreate() {
        super.onCreate()

        createNotificationChannel(
            id = Constants.NOTIFICATION_CHANNEL_DOWNLOADING,
            name = getString(stringRes.downloading),
        )
        createNotificationChannel(
            id = Constants.NOTIFICATION_CHANNEL_INSTALL,
            name = getString(stringRes.install),
        )

        lifecycleScope.launch {
            _downloadState
                .filter { it.currentItem is State.Connecting || it.currentItem is State.Downloading }
                .sample(NOTIFICATION_UPDATE_SAMPLING.milliseconds)
                .collectLatest {
                    publishForegroundState(it.currentItem)
                }
        }
    }

    override fun onTimeout(startId: Int) {
        super.onTimeout(startId)
        cancelTasks(null)
        cancelCurrentTask(null)
        stopSelf()
    }

    override fun onDestroy() {
        super.onDestroy()
        cancelTasks(null)
        cancelCurrentTask(null)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            currentTask?.let { cancelCurrentTask(it.task.packageName) }
        } else {
            val promoted = startForegroundSafe(
                id = Constants.NOTIFICATION_ID_DOWNLOADING,
                notification = stateNotificationBuilder
                    .setContentTitle(getString(stringRes.downloading_FORMAT, ""))
                    .setContentText(getString(stringRes.connecting))
                    .setProgress(1, 0, true)
                    .build(),
            )
            if (!promoted) {
                handleForegroundDenied()
                return START_NOT_STICKY
            }
        }
        return super.onStartCommand(intent, flags, startId)
    }

    private fun cancelTasks(packageName: String?) {
        tasks.removeAll {
            (packageName == null || it.packageName == packageName) && run {
                updateCurrentState(State.Cancel(it.packageName))
                true
            }
        }
    }

    private fun cancelCurrentTask(packageName: String?) {
        currentTask?.let {
            if (packageName == null || it.task.packageName == packageName) {
                it.job.cancel()
                updateCurrentState(State.Cancel(it.task.packageName))
            }
        }
    }

    private fun showErrorNotification(
        task: Task,
        titleRes: Int,
        description: String?,
    ) {
        val intent = Intent(this, MainActivity::class.java)
            .setAction(Intent.ACTION_VIEW)
            .setData("package:${task.packageName}".toUri())
            .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            .toPendingIntent(this)
        notificationManager?.notify(
            task.notificationTag,
            Constants.NOTIFICATION_ID_DOWNLOADING,
            NotificationCompat
                .Builder(this, Constants.NOTIFICATION_CHANNEL_DOWNLOADING)
                .setAutoCancel(true)
                .setSmallIcon(android.R.drawable.stat_notify_error)
                .setColor(Color.GREEN)
                .setOnlyAlertOnce(true)
                .setContentIntent(intent)
                .setContentTitle(getString(titleRes, task.name))
                .setContentText(description)
                .build(),
        )
    }

    private fun showNotificationInstall(task: Task) {
        val intent = Intent(this, MainActivity::class.java)
            .setAction(MainActivity.ACTION_INSTALL)
            .setData("package:${task.packageName}".toUri())
            .putExtra(MainActivity.EXTRA_CACHE_FILE_NAME, task.release.cacheFileName)
            .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            .toPendingIntent(this)
        val notification = createInstallNotification(
            appName = task.name,
            state = InstallState.Pending,
            autoCancel = true,
        ) {
            setContentIntent(intent)
        }
        notificationManager?.installNotification(
            packageName = task.packageName,
            notification = notification,
        )
    }

    private suspend fun publishSuccess(task: Task) {
        val currentInstaller = settingsRepository.getInitial().installerType
        updateCurrentQueue { add("") }
        updateCurrentState(State.Success(task.packageName, task.release))
        val autoInstallWithSessionInstaller =
            SdkCheck.canAutoInstall(task.release.targetSdkVersion) &&
                currentInstaller == InstallerType.SESSION &&
                task.isUpdate

        showNotificationInstall(task)
        if (currentInstaller == InstallerType.ROOT ||
            currentInstaller == InstallerType.SHIZUKU ||
            autoInstallWithSessionInstaller
        ) {
            val installItem = InstallItem(
                packageName = task.packageName.toPackageName(),
                installFileName = task.release.cacheFileName,
            )
            installer install installItem
        }
    }

    private val stateNotificationBuilder by lazy {
        NotificationCompat
            .Builder(this, Constants.NOTIFICATION_CHANNEL_DOWNLOADING)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setColor(Color.GREEN)
            .addAction(
                0,
                getString(stringRes.cancel),
                PendingIntent.getService(
                    this,
                    0,
                    Intent(this, this::class.java).setAction(ACTION_CANCEL),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                ),
            )
    }

    private fun publishForegroundState(state: State) {
        val active = currentTask ?: return
        if (foregroundFailed || !active.job.isActive || state.packageName != active.task.packageName) return
        val notification = stateNotificationBuilder.downloadingNotificationContent(state) ?: return

        val promoted = startForegroundSafe(
            id = Constants.NOTIFICATION_ID_DOWNLOADING,
            notification = notification.build(),
        )
        if (!promoted) handleForegroundDenied()
    }

    private fun handleForegroundDenied() {
        if (foregroundFailed) return
        foregroundFailed = true
        notifyUpdatesPending()
        cancelTasks(null)
        cancelCurrentTask(null)
        stopForegroundCompat()
    }

    private fun notifyUpdatesPending() {
        notificationManager?.notify(
            Constants.NOTIFICATION_ID_DOWNLOADING,
            NotificationCompat
                .Builder(this, Constants.NOTIFICATION_CHANNEL_DOWNLOADING)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setColor(Color.GREEN)
                .setAutoCancel(true)
                .setContentTitle(getString(stringRes.updates))
                .setContentText(getString(stringRes.tap_to_resume_updates))
                .setContentIntent(
                    Intent(this, MainActivity::class.java)
                        .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        .toPendingIntent(this),
                )
                .build(),
        )
    }

    private fun NotificationCompat.Builder.downloadingNotificationContent(
        state: State,
    ): NotificationCompat.Builder? {
        return when (state) {
            is State.Connecting -> {
                setContentTitle(getString(stringRes.downloading_FORMAT, currentTask!!.task.name))
                setContentText(getString(stringRes.connecting))
                setProgress(1, 0, true)
            }

            is State.Downloading -> {
                setContentTitle(getString(stringRes.downloading_FORMAT, currentTask!!.task.name))
                if (state.total != null) {
                    setContentText("${state.read} / ${state.total}")
                    setProgress(100, state.read.value percentBy state.total.value, false)
                } else {
                    setContentText(state.read.toString())
                    setProgress(0, 0, true)
                }
            }

            else -> null
        }
    }

    private fun handleDownload() {
        if (currentTask != null || foregroundFailed) return
        if (tasks.isEmpty()) {
            started = false
            stopForegroundCompat()
            stopSelf()
            return
        }
        if (!started) {
            started = true
            startServiceCompat()
        }
        val task = tasks.removeAt(0)
        val connecting = State.Connecting(task.packageName)
        val job = lifecycleScope.launch(start = CoroutineStart.LAZY) {
            val target = Cache.getPartialReleaseFile(this@DownloadService, task.release.cacheFileName)
            downloadFile(task, target)
        }
        currentTask = CurrentTask(task, job)
        job.invokeOnCompletion {
            lifecycleScope.launch {
                if (currentTask?.job === job) {
                    currentTask = null
                    handleDownload()
                }
            }
        }
        with(stateNotificationBuilder) {
            setWhen(System.currentTimeMillis())
            setContentIntent(createNotificationIntent(task.packageName))
        }
        updateCurrentState(connecting)
        job.start()
        publishForegroundState(connecting)
    }

    private fun createNotificationIntent(packageName: String): PendingIntent? =
        Intent(this, MainActivity::class.java)
            .setAction(Intent.ACTION_VIEW)
            .setData("package:$packageName".toUri())
            .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .toPendingIntent(this)

    private suspend fun downloadFile(task: Task, target: File) {
        val response = downloadWithRetries(task, target)
        when (response) {
            is NetworkResponse.Success -> {
                val validation = withContext(Dispatchers.IO) {
                    val validator = ReleaseFileValidator(this@DownloadService, task.packageName, task.release)
                    validator.validate(target).also {
                        if (it is ValidationResult.Invalid) {
                            target.downloadValidatorFile().delete()
                            target.delete()
                        }
                    }
                }
                if (validation is ValidationResult.Invalid) {
                    updateCurrentState(State.Error(task.packageName))
                    showErrorNotification(task, could_not_validate_FORMAT, validation.message)
                    return
                }

                val published = withContext(Dispatchers.IO) {
                    val releaseFile = Cache.getReleaseFile(this@DownloadService, task.release.cacheFileName)
                    target.renameTo(releaseFile).also { if (it) target.downloadValidatorFile().delete() }
                }
                if (published) {
                    publishSuccess(task)
                } else {
                    updateCurrentState(State.Error(task.packageName))
                    showErrorNotification(task, could_not_download_FORMAT, getString(io_error_DESC))
                }
            }

            is NetworkResponse.Error -> {
                updateCurrentState(State.Error(task.packageName))
                val description = when (response) {
                    is NetworkResponse.Error.ConnectionTimeout -> getString(connection_error_DESC)
                    is NetworkResponse.Error.Http ->
                        getString(http_error_DESC, "HTTP ${response.statusCode}")

                    is NetworkResponse.Error.IO -> getString(io_error_DESC)
                    is NetworkResponse.Error.SocketTimeout -> getString(socket_error_DESC)
                    is NetworkResponse.Error.Unknown -> getString(unknown_error_DESC)
                }
                showErrorNotification(task, could_not_download_FORMAT, description)
            }
        }
    }

    private suspend fun downloadWithRetries(task: Task, target: File): NetworkResponse {
        var retries = 0
        while (true) {
            val response = downloader.downloadToFile(
                url = task.url,
                target = target,
                headers = { if (task.authentication.isNotEmpty()) authentication(task.authentication) },
                resume = true,
            ) { read, total ->
                withContext(Dispatchers.Main) {
                    updateCurrentState(State.Downloading(task.packageName, read, total))
                }
            }
            if (retries == MAX_RETRIES || !response.isTransient()) return response
            val retryAfter = (response as? NetworkResponse.Error.Http)?.retryAfterMillis
            if (retryAfter != null && retryAfter > MAX_RETRY_DELAY_MILLIS) return response
            updateCurrentState(State.Connecting(task.packageName))
            delay(retryAfter ?: (500L shl retries) + Random.nextLong(250))
            retries++
        }
    }

    private fun NetworkResponse.isTransient(): Boolean = when (this) {
        is NetworkResponse.Error.ConnectionTimeout, is NetworkResponse.Error.SocketTimeout -> true
        is NetworkResponse.Error.Http -> statusCode in setOf(408, 429, 500, 502, 503, 504)
        is NetworkResponse.Error.IO -> exception is SocketException || exception is EOFException ||
            exception is ProtocolException || exception is UnknownHostException

        else -> false
    }

    private fun updateCurrentState(state: State) {
        _downloadState.update {
            val newQueue =
                if (state.packageName in it.queue) {
                    it.queue.updateAsMutable {
                        removeAll { name -> name == "" }
                        remove(state.packageName)
                    }
                } else {
                    it.queue
                }
            it.copy(currentItem = state, queue = newQueue)
        }
    }

    private fun updateCurrentQueue(block: MutableList<String>.() -> Unit) {
        _downloadState.update { state ->
            state.copy(queue = state.queue.updateAsMutable(block))
        }
    }
}
