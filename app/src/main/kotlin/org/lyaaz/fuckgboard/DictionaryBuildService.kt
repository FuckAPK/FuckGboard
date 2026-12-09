package org.lyaaz.fuckgboard

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.lyaaz.fuckgboard.compiler.AndroidSqliteStagingStore
import org.lyaaz.fuckgboard.compiler.BuildArtifactResult
import org.lyaaz.fuckgboard.compiler.BuildEngine
import org.lyaaz.fuckgboard.compiler.BuildStage
import org.lyaaz.fuckgboard.compiler.MarisaNative
import org.lyaaz.fuckgboard.store.BuildRecipe
import org.lyaaz.fuckgboard.store.RecipeStore

sealed interface BuildRunState {
    data object Idle : BuildRunState

    data class Running(
        val currentStage: BuildStage,
        val completedStages: Set<BuildStage>,
        val detail: String?,
        val startedAtMillis: Long,
    ) : BuildRunState

    data class Failed(
        val failedStage: BuildStage,
        val completedStages: Set<BuildStage>,
        val message: String,
    ) : BuildRunState

    data class Review(
        val artifact: BuildArtifactResult,
        val baselineDir: File,
        val installing: Boolean = false,
    ) : BuildRunState
}

/** Process-wide holder for active build state so rotation/backgrounding never loses progress or review artifacts. */
internal object BuildSessionBus {
    private val _state = MutableStateFlow<BuildRunState>(BuildRunState.Idle)
    val state: StateFlow<BuildRunState> = _state.asStateFlow()

    internal val cancelRequested = AtomicBoolean(false)
    @Volatile
    internal var pendingRequest: BuildJobRequest? = null

    fun update(newState: BuildRunState) {
        _state.value = newState
    }

    fun requestCancel() {
        cancelRequested.set(true)
    }

    fun resetToIdle(workDir: File? = null) {
        cancelRequested.set(false)
        pendingRequest = null
        _state.value = BuildRunState.Idle
        workDir?.deleteRecursively()
    }
}

internal data class BuildJobRequest(
    val accessMode: DictionaryAccessMode,
    val pack: BaselinePackInfo,
    val recipe: BuildRecipe,
)

/** Foreground Service hosting long-running on-device dictionary compilation safely across backgrounding. */
class DictionaryBuildService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var activeJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            BuildSessionBus.requestCancel()
            activeJob?.cancel()
            return START_NOT_STICKY
        }

        val request = BuildSessionBus.pendingRequest
        if (request == null || activeJob?.isActive == true) {
            if (activeJob?.isActive != true) stopSelf()
            return START_NOT_STICKY
        }
        BuildSessionBus.pendingRequest = null
        BuildSessionBus.cancelRequested.set(false)

        ensureChannel()
        val initialNotification = buildNotification(getString(R.string.run_stage_verify_baseline))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                initialNotification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            startForeground(NOTIFICATION_ID, initialNotification)
        }

        activeJob = scope.launch {
            val started = System.currentTimeMillis()
            var currentStage = BuildStage.VERIFY_BASELINE
            val completed = LinkedHashSet<BuildStage>()
            val compilerRoot = File(filesDir, "compiler")
            val recipeStore = RecipeStore(compilerRoot)
            val workDir = recipeStore.workDirectory()
            val baselineDir = File(workDir, "baseline")

            try {
                workDir.deleteRecursively()
                workDir.mkdirs()

                BuildSessionBus.update(
                    BuildRunState.Running(
                        currentStage = BuildStage.VERIFY_BASELINE,
                        completedStages = emptySet(),
                        detail = request.pack.packDir,
                        startedAtMillis = started,
                    )
                )

                val checkCancelled = {
                    if (BuildSessionBus.cancelRequested.get()) {
                        throw CancellationException("Build cancelled by user")
                    }
                }

                // Stage official read-only baseline files via the selected privileged backend.
                val executor = when (request.accessMode) {
                    DictionaryAccessMode.DIRECT_ROOT -> DirectRootDictionaryExecutor(applicationContext)
                    DictionaryAccessMode.ROOT_SHIZUKU -> ShizukuDictionaryExecutor(applicationContext)
                }
                DictionaryManager(applicationContext, executor).use { manager ->
                    checkCancelled()
                    manager.stageBaselineFiles(request.pack, baselineDir, includeOptional = true)
                }
                checkCancelled()

                val activeSources = request.recipe.activeSources.map { src ->
                    src to recipeStore.sourceFile(src)
                }

                val artifact = BuildEngine.build(
                    language = request.pack.language,
                    baselineDirName = request.pack.packDir,
                    baselineDir = baselineDir,
                    sources = activeSources,
                    policy = request.recipe.policy,
                    workDir = workDir,
                    engine = MarisaNative,
                    stagingStoreFactory = { dbFile -> AndroidSqliteStagingStore(dbFile) },
                    checkCancelled = checkCancelled,
                    onProgress = { progress ->
                        if (progress.stage != currentStage) {
                            completed.add(currentStage)
                            currentStage = progress.stage
                        }
                        updateNotification(stageLabel(progress.stage))
                        BuildSessionBus.update(
                            BuildRunState.Running(
                                currentStage = progress.stage,
                                completedStages = completed.toSet(),
                                detail = progress.detail,
                                startedAtMillis = started,
                            )
                        )
                    },
                )

                BuildSessionBus.update(
                    BuildRunState.Review(
                        artifact = artifact,
                        baselineDir = baselineDir,
                        installing = false,
                    )
                )
            } catch (_: CancellationException) {
                workDir.deleteRecursively()
                BuildSessionBus.update(BuildRunState.Idle)
            } catch (error: Throwable) {
                workDir.deleteRecursively()
                BuildSessionBus.update(
                    BuildRunState.Failed(
                        failedStage = currentStage,
                        completedStages = completed.toSet(),
                        message = error.message?.takeIf { it.isNotBlank() }
                            ?: error.javaClass.simpleName,
                    )
                )
            } finally {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun ensureChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.run_notification_channel),
            NotificationManager.IMPORTANCE_LOW,
        )
        manager.createNotificationChannel(channel)
    }

    private fun stageLabel(stage: BuildStage): String = getString(
        when (stage) {
            BuildStage.VERIFY_BASELINE -> R.string.run_stage_verify_baseline
            BuildStage.STAGE_INPUTS -> R.string.run_stage_stage_inputs
            BuildStage.CALIBRATE -> R.string.run_stage_calibrate
            BuildStage.MERGE_TRIE -> R.string.run_stage_merge
            BuildStage.VERIFY_OUTPUT -> R.string.run_stage_verify_output
        }
    )

    private fun updateNotification(text: String) {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        manager.notify(NOTIFICATION_ID, buildNotification(text))
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = Intent(this, DictionaryActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPending = PendingIntent.getActivity(
            this, 0, openIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.run_notification_title))
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_dictionary)
            .setOngoing(true)
            .setContentIntent(contentPending)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "dictionary_build"
        private const val NOTIFICATION_ID = 4102
        const val ACTION_START = "org.lyaaz.fuckgboard.action.START_BUILD"
        const val ACTION_CANCEL = "org.lyaaz.fuckgboard.action.CANCEL_BUILD"

        internal fun start(context: Context, request: BuildJobRequest) {
            BuildSessionBus.pendingRequest = request
            val intent = Intent(context, DictionaryBuildService::class.java).setAction(ACTION_START)
            context.startForegroundService(intent)
        }

        internal fun cancel(context: Context) {
            BuildSessionBus.requestCancel()
            val intent = Intent(context, DictionaryBuildService::class.java).setAction(ACTION_CANCEL)
            runCatching { context.startService(intent) }
        }
    }
}
