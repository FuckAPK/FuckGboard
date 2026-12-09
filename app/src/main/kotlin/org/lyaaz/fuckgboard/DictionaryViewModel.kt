package org.lyaaz.fuckgboard

import android.app.Application
import android.net.Uri
import android.provider.OpenableColumns
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import java.io.File
import java.io.FileOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.lyaaz.fuckgboard.compiler.BuildEngine
import org.lyaaz.fuckgboard.compiler.LookupInputMode
import org.lyaaz.fuckgboard.compiler.MarisaNative
import org.lyaaz.fuckgboard.compiler.OfflineLookupSession
import org.lyaaz.fuckgboard.compiler.PreviewEntry
import org.lyaaz.fuckgboard.compiler.SourceAdapters
import org.lyaaz.fuckgboard.compiler.StaticCandidate
import org.lyaaz.fuckgboard.store.BuildPolicy
import org.lyaaz.fuckgboard.store.BuildRecipe
import org.lyaaz.fuckgboard.store.FixedCostTier
import org.lyaaz.fuckgboard.store.InstalledPatchMetadata
import org.lyaaz.fuckgboard.store.PatchMetadataStore
import org.lyaaz.fuckgboard.store.RecipeStore
import org.lyaaz.fuckgboard.store.SourceProfileSummary

internal enum class DictionaryOperation {
    IDLE, REFRESHING, PICKING, IMPORTING, CONFIRMING_DELETE, DELETING, AUTHORIZING, RESTARTING
}

internal sealed interface AppRoute {
    data object Overview : AppRoute
    data object BuildStudio : AppRoute
    data object BuildRun : AppRoute
    data class PatchDetail(val resourceName: String) : AppRoute
    data object Settings : AppRoute
}

internal sealed interface BaselineDrift {
    data object Unknown : BaselineDrift
    data object Matched : BaselineDrift
    data class Drifted(
        val currentPackDir: String,
        val builtPackDir: String,
        val changedFiles: List<String>,
    ) : BaselineDrift
}

internal data class DictionaryNotice(val id: Long, val text: String)

internal data class DuplicateSourcePrompt(
    val displayName: String,
    val existingId: String,
    val stagedFile: File,
    val sha256: String,
    val profile: SourceProfileSummary,
    val remainingUris: List<Uri>,
)

internal data class LookupUiState(
    val visible: Boolean = false,
    val query: String = "",
    val mode: LookupInputMode = LookupInputMode.PINYIN,
    val supportsFlypy: Boolean = false,
    val loading: Boolean = false,
    val error: String? = null,
    val results: List<StaticCandidate> = emptyList(),
)

internal data class SourcePreviewUiState(
    val sourceId: String? = null,
    val query: String = "",
    val loading: Boolean = false,
    val error: String? = null,
    val entries: List<PreviewEntry> = emptyList(),
    val truncated: Boolean = false,
)

internal data class DictionaryUiState(
    val route: AppRoute = AppRoute.Overview,
    val accessMode: DictionaryAccessMode = DictionaryAccessMode.DIRECT_ROOT,
    val language: String = "zh_CN",
    val discoveredLanguages: List<String> = listOf("zh_CN"),
    val baselines: Map<String, BaselinePackInfo> = emptyMap(),
    val snapshot: DictionarySnapshot? = null,
    val installedMetadata: Map<String, InstalledPatchMetadata> = emptyMap(),
    val mainBaselineDrift: BaselineDrift = BaselineDrift.Unknown,
    val recipe: BuildRecipe = BuildRecipe(),
    val buildRunState: BuildRunState = BuildRunState.Idle,
    val importingRimeSources: Boolean = false,
    val duplicateSourcePrompt: DuplicateSourcePrompt? = null,
    val sourcePreview: SourcePreviewUiState = SourcePreviewUiState(),
    val lookupState: LookupUiState = LookupUiState(),
    val sourcesStorageBytes: Long = 0L,
    val cacheStorageBytes: Long = 0L,
    val needsRestart: Boolean = false,
    val operation: DictionaryOperation = DictionaryOperation.IDLE,
    val pendingDelete: String? = null,
    val error: String? = null,
    val notice: DictionaryNotice? = null,
)

class DictionaryViewModel(application: Application, savedState: SavedStateHandle) : AndroidViewModel(application) {
    private val preferences = application.getSharedPreferences("dictionary_access", Application.MODE_PRIVATE)
    private val compilerRoot = File(application.filesDir, "compiler")
    private val recipeStore = RecipeStore(compilerRoot)
    private val metadataStore = PatchMetadataStore(compilerRoot)
    private val lookupCacheRoot = File(compilerRoot, "lookup_cache")

    private val managerMutex = Mutex()
    private var manager: DictionaryManager? = null
    private var managerGeneration = -1L
    private var generation = 0L
    private val picker = DictionaryPickerState(savedState)
    private var noticeId = 0L
    private var lookupSession: OfflineLookupSession? = null
    private var previewJob: Job? = null

    internal var state by mutableStateOf(
        DictionaryUiState(
            route = if (BuildSessionBus.state.value != BuildRunState.Idle) AppRoute.BuildRun else AppRoute.Overview,
            accessMode = DictionaryAccessMode.entries.firstOrNull {
                it.name == preferences.getString("mode", null)
            } ?: DictionaryAccessMode.DIRECT_ROOT,
            language = picker.pending?.language ?: "zh_CN",
            recipe = recipeStore.load(),
            buildRunState = BuildSessionBus.state.value,
            operation = if (picker.pending == null) DictionaryOperation.IDLE else DictionaryOperation.PICKING,
        )
    )
        private set

    init {
        viewModelScope.launch {
            BuildSessionBus.state.collect { buildState ->
                state = state.copy(buildRunState = buildState)
                refreshStorageStats()
            }
        }
        refreshStorageStats()
        if (picker.pending == null) load(showNotice = false)
    }

    // --- Navigation ---

    internal fun navigateTo(route: AppRoute) {
        if (route != AppRoute.BuildStudio) closeSourcePreview()
        if (route == AppRoute.Settings) refreshStorageStats()
        state = state.copy(route = route)
    }

    internal fun navigateBack(): Boolean {
        return when (state.route) {
            AppRoute.Overview -> false
            AppRoute.BuildRun -> {
                when (state.buildRunState) {
                    is BuildRunState.Running -> true // Screen handles cancel confirmation dialog
                    is BuildRunState.Failed -> {
                        BuildSessionBus.resetToIdle(recipeStore.workDirectory())
                        state = state.copy(route = AppRoute.BuildStudio)
                        true
                    }
                    is BuildRunState.Review -> {
                        state = state.copy(route = AppRoute.BuildStudio)
                        true
                    }
                    BuildRunState.Idle -> {
                        state = state.copy(route = AppRoute.BuildStudio)
                        true
                    }
                }
            }
            AppRoute.BuildStudio, is AppRoute.PatchDetail, AppRoute.Settings -> {
                closeLookup()
                closeSourcePreview()
                state = state.copy(route = AppRoute.Overview)
                true
            }
        }
    }

    // --- Access Mode & Shizuku ---

    internal fun changeAccessMode(mode: DictionaryAccessMode) {
        if (state.operation != DictionaryOperation.IDLE || state.accessMode == mode) return
        preferences.edit().putString("mode", mode.name).apply()
        ++generation
        state = state.copy(accessMode = mode, snapshot = null, baselines = emptyMap(), error = null, notice = null)
        load(showNotice = false)
    }

    internal fun beginShizukuAuthorization(): Boolean {
        if (state.accessMode != DictionaryAccessMode.ROOT_SHIZUKU ||
            state.operation != DictionaryOperation.IDLE
        ) return false
        state = state.copy(operation = DictionaryOperation.AUTHORIZING, error = null)
        return true
    }

    internal fun shizukuAuthorizationFailed(error: Exception) {
        if (state.accessMode != DictionaryAccessMode.ROOT_SHIZUKU ||
            state.operation != DictionaryOperation.AUTHORIZING
        ) return
        state = state.copy(operation = DictionaryOperation.IDLE, error = readable(error))
    }

    internal fun shizukuPermissionGranted() {
        if (state.accessMode != DictionaryAccessMode.ROOT_SHIZUKU) return
        if (state.operation == DictionaryOperation.AUTHORIZING) {
            state = state.copy(operation = DictionaryOperation.IDLE)
        }
        shizukuBinderReceived()
    }

    internal fun shizukuBinderReceived() {
        if (state.accessMode != DictionaryAccessMode.ROOT_SHIZUKU ||
            state.operation != DictionaryOperation.IDLE
        ) return
        ++generation
        state = state.copy(snapshot = null, error = null, notice = null)
        load(showNotice = false)
    }

    internal fun shizukuBinderDead() {
        if (state.accessMode != DictionaryAccessMode.ROOT_SHIZUKU) return
        val staleGeneration = generation++
        picker.invalidate()
        val operation = when (state.operation) {
            DictionaryOperation.AUTHORIZING, DictionaryOperation.CONFIRMING_DELETE -> DictionaryOperation.IDLE
            else -> state.operation
        }
        state = state.copy(
            snapshot = null,
            pendingDelete = null,
            operation = operation,
            error = getApplication<Application>().getString(R.string.authorization_error_shizuku_disconnected),
            notice = null,
        )
        viewModelScope.launch(Dispatchers.IO) {
            managerMutex.withLock {
                if (managerGeneration <= staleGeneration) closeManager()
            }
        }
    }

    private suspend fun <T> withManager(
        mode: DictionaryAccessMode,
        requestGeneration: Long,
        action: suspend (DictionaryManager) -> T,
    ): T = withContext(Dispatchers.IO) {
        managerMutex.withLock {
            if (managerGeneration != requestGeneration) closeManager()
            val current = manager ?: DictionaryManager(
                getApplication<Application>().applicationContext,
                when (mode) {
                    DictionaryAccessMode.DIRECT_ROOT ->
                        DirectRootDictionaryExecutor(getApplication<Application>().applicationContext)
                    DictionaryAccessMode.ROOT_SHIZUKU ->
                        ShizukuDictionaryExecutor(getApplication<Application>().applicationContext)
                }
            ).also {
                manager = it
                managerGeneration = requestGeneration
            }
            action(current)
        }
    }

    private fun closeManager() {
        val previous = manager
        manager = null
        managerGeneration = -1L
        runCatching { previous?.close() }
    }

    override fun onCleared() {
        super.onCleared()
        lookupSession = null
        CoroutineScope(Dispatchers.IO).launch {
            managerMutex.withLock { closeManager() }
        }
    }

    // --- Language & Refresh ---

    internal fun selectLanguage(language: String) {
        if (state.operation != DictionaryOperation.IDLE) return
        val trimmed = language.trim()
        if (trimmed.isEmpty() || trimmed == state.language) return
        state = state.copy(language = trimmed, snapshot = null, error = null)
        load(showNotice = false)
    }

    internal fun refresh() {
        if (state.operation == DictionaryOperation.IDLE) load(showNotice = true)
    }

    private fun load(showNotice: Boolean) {
        val language = state.language
        val mode = state.accessMode
        val requestGeneration = generation
        state = state.copy(operation = DictionaryOperation.REFRESHING, error = null)
        viewModelScope.launch {
            try {
                val (snapshot, inventory, metadata) = withManager(mode, requestGeneration) { mgr ->
                    val snap = mgr.list(language)
                    val inv = runCatching { mgr.inspectBaselines() }.getOrElse {
                        BaselineInventory(emptyMap(), listOf(language))
                    }
                    val meta = metadataStore.loadAllForLanguage(language)
                    Triple(snap, inv, meta)
                }
                if (generation == requestGeneration) {
                    val drift = computeMainDrift(language, snapshot, inventory.packsByLanguage, metadata)
                    state = state.copy(
                        snapshot = snapshot,
                        baselines = inventory.packsByLanguage,
                        discoveredLanguages = inventory.languages.ifEmpty { listOf("zh_CN") },
                        installedMetadata = metadata,
                        mainBaselineDrift = drift,
                        notice = if (showNotice) notice(R.string.dictionary_refreshed) else state.notice,
                    )
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (generation == requestGeneration) {
                    state = state.copy(error = readable(error), notice = notice(R.string.dictionary_failed))
                }
            } finally {
                state = state.copy(operation = DictionaryOperation.IDLE)
            }
        }
    }

    private fun computeMainDrift(
        language: String,
        snapshot: DictionarySnapshot?,
        baselines: Map<String, BaselinePackInfo>,
        metadata: Map<String, InstalledPatchMetadata>,
    ): BaselineDrift {
        if (language != "zh_CN") return BaselineDrift.Unknown
        val hasMain = snapshot?.files?.any { it.name == BuildEngine.MAIN_DICTIONARY_RESOURCE } == true
        val meta = metadata[BuildEngine.MAIN_DICTIONARY_RESOURCE]
        val live = baselines["zh_CN"]
        if (!hasMain || meta == null || live == null || !live.hasRequiredCompileFiles) {
            return BaselineDrift.Unknown
        }
        val changed = DictionaryCommands.BASELINE_REQUIRED_FILES.filter { dep ->
            val expected = meta.baselineDependencies[dep]
            val actual = live.files[dep]?.sha256
            expected != null && actual != null && expected != actual
        }
        return if (changed.isEmpty()) {
            BaselineDrift.Matched
        } else {
            BaselineDrift.Drifted(
                currentPackDir = live.packDir,
                builtPackDir = meta.baselineDirectory,
                changedFiles = changed,
            )
        }
    }

    // --- Raw Dictionary Import & Delete ---

    internal fun beginPicking(): Boolean {
        if (state.operation != DictionaryOperation.IDLE) return false
        picker.begin(state.language, state.accessMode)
        state = state.copy(operation = DictionaryOperation.PICKING)
        return true
    }

    internal fun pickerFailed(error: Exception) {
        if (state.operation != DictionaryOperation.PICKING) return
        picker.clear()
        state = state.copy(
            operation = DictionaryOperation.IDLE,
            error = readable(error),
            notice = notice(R.string.dictionary_failed),
        )
    }

    internal fun documentsPicked(uris: List<Uri>) {
        if (state.operation != DictionaryOperation.PICKING) return
        val selection = picker.take(state.accessMode)
        if (uris.isEmpty()) {
            state = state.copy(operation = DictionaryOperation.IDLE)
            if (state.snapshot == null) load(showNotice = false)
            return
        }
        if (selection == null) {
            state = state.copy(
                operation = DictionaryOperation.IDLE,
                error = getApplication<Application>().getString(R.string.dictionary_error_picker_expired),
                notice = notice(R.string.dictionary_failed),
            )
            return
        }
        val language = selection.language
        mutate(DictionaryOperation.IMPORTING, language, markRestartIfChanged = true) { current ->
            val result = current.import(language, uris)
            // If raw import overwrote the main dictionary manually, clear stale compiler metadata.
            if (result.imported > 0) {
                val mainMeta = metadataStore.load(language, BuildEngine.MAIN_DICTIONARY_RESOURCE)
                if (mainMeta != null) {
                    val importedNames = uris.mapNotNull { queryDisplayName(it) }
                    if (BuildEngine.MAIN_DICTIONARY_RESOURCE in importedNames) {
                        metadataStore.delete(language, BuildEngine.MAIN_DICTIONARY_RESOURCE)
                    }
                }
            }
            MutationOutcome(
                message = getApplication<Application>().getString(
                    R.string.dictionary_imported, result.imported, result.failures.size,
                ),
                error = result.failures.takeIf { it.isNotEmpty() }?.joinToString("\n"),
                changed = result.imported > 0,
            )
        }
    }

    internal fun requestDelete(name: String) {
        if (state.operation != DictionaryOperation.IDLE ||
            state.snapshot?.files?.none { it.name == name } != false
        ) return
        state = state.copy(operation = DictionaryOperation.CONFIRMING_DELETE, pendingDelete = name)
    }

    internal fun cancelDelete() {
        if (state.operation == DictionaryOperation.CONFIRMING_DELETE) {
            state = state.copy(operation = DictionaryOperation.IDLE, pendingDelete = null)
        }
    }

    internal fun confirmDelete() {
        if (state.operation != DictionaryOperation.CONFIRMING_DELETE) return
        val name = state.pendingDelete ?: return
        val language = state.language
        state = state.copy(pendingDelete = null, route = AppRoute.Overview)
        mutate(DictionaryOperation.DELETING, language, markRestartIfChanged = true) { current ->
            current.delete(language, name)
            metadataStore.delete(language, name)
            if (name == BuildEngine.MAIN_DICTIONARY_RESOURCE) {
                File(lookupCacheRoot, language).deleteRecursively()
            }
            MutationOutcome(getApplication<Application>().getString(R.string.dictionary_deleted), changed = true)
        }
    }

    // --- Explicit Gboard Restart ---

    internal fun restartGboard() {
        if (state.operation != DictionaryOperation.IDLE) return
        val mode = state.accessMode
        val requestGeneration = generation
        state = state.copy(operation = DictionaryOperation.RESTARTING, error = null)
        viewModelScope.launch {
            try {
                withManager(mode, requestGeneration) { it.restartGboard() }
                if (generation == requestGeneration) {
                    state = state.copy(
                        needsRestart = false,
                        notice = notice(R.string.gboard_restarted),
                    )
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (generation == requestGeneration) {
                    state = state.copy(error = readable(error), notice = notice(R.string.dictionary_failed))
                }
            } finally {
                state = state.copy(operation = DictionaryOperation.IDLE)
            }
        }
    }

    // --- Build Studio (Rime Sources & Policy) ---

    internal fun rimeSourcesPicked(uris: List<Uri>) {
        if (uris.isEmpty()) return
        processNextRimeUri(uris)
    }

    private fun processNextRimeUri(uris: List<Uri>) {
        if (uris.isEmpty()) {
            state = state.copy(importingRimeSources = false)
            refreshStorageStats()
            return
        }
        state = state.copy(importingRimeSources = true)
        val currentUri = uris.first()
        val remaining = uris.drop(1)
        viewModelScope.launch(Dispatchers.IO) {
            val app = getApplication<Application>()
            val displayName = queryDisplayName(currentUri) ?: "rime_${System.currentTimeMillis()}.dict.yaml"
            val tmp = File.createTempFile("rime-stage-", ".tmp", app.cacheDir)
            try {
                val input = app.contentResolver.openInputStream(currentUri)
                    ?: throw IllegalStateException(app.getString(R.string.dictionary_error_provider))
                input.use { src ->
                    FileOutputStream(tmp).use { dst -> src.copyTo(dst) }
                }
                val sha = BuildEngine.sha256(tmp)
                val profile = BuildEngine.profileSource(tmp, displayName)
                val existing = recipeStore.load().sources.firstOrNull { it.displayName == displayName }
                if (existing != null) {
                    withContext(Dispatchers.Main) {
                        state = state.copy(
                            importingRimeSources = false,
                            duplicateSourcePrompt = DuplicateSourcePrompt(
                                displayName = displayName,
                                existingId = existing.id,
                                stagedFile = tmp,
                                sha256 = sha,
                                profile = profile,
                                remainingUris = remaining,
                            ),
                        )
                    }
                    return@launch
                }
                val updated = recipeStore.addOrReplaceSource(displayName, tmp, sha, profile)
                tmp.delete()
                withContext(Dispatchers.Main) {
                    state = state.copy(recipe = updated)
                    processNextRimeUri(remaining)
                }
            } catch (error: Exception) {
                tmp.delete()
                withContext(Dispatchers.Main) {
                    state = state.copy(
                        importingRimeSources = false,
                        error = readable(error),
                        notice = notice(R.string.dictionary_failed),
                    )
                }
            }
        }
    }

    internal fun resolveDuplicateSource(replaceExisting: Boolean) {
        val prompt = state.duplicateSourcePrompt ?: return
        state = state.copy(duplicateSourcePrompt = null, importingRimeSources = true)
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val updated = recipeStore.addOrReplaceSource(
                    displayName = prompt.displayName,
                    stagedFile = prompt.stagedFile,
                    sha256 = prompt.sha256,
                    profile = prompt.profile,
                    replaceId = if (replaceExisting) prompt.existingId else null,
                )
                withContext(Dispatchers.Main) {
                    state = state.copy(recipe = updated)
                    processNextRimeUri(prompt.remainingUris)
                }
            } finally {
                prompt.stagedFile.delete()
            }
        }
    }

    internal fun dismissDuplicateSource() {
        val prompt = state.duplicateSourcePrompt ?: return
        prompt.stagedFile.delete()
        state = state.copy(duplicateSourcePrompt = null)
        processNextRimeUri(prompt.remainingUris)
    }

    internal fun toggleSourceEnabled(id: String, enabled: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            val updated = recipeStore.setSourceEnabled(id, enabled)
            withContext(Dispatchers.Main) { state = state.copy(recipe = updated) }
        }
    }

    internal fun setSourceFixedCostTier(id: String, tier: FixedCostTier?) {
        viewModelScope.launch(Dispatchers.IO) {
            val updated = recipeStore.setSourceFixedCostTier(id, tier)
            withContext(Dispatchers.Main) { state = state.copy(recipe = updated) }
        }
    }

    internal fun openSourcePreview(sourceId: String) {
        loadSourcePreview(sourceId, query = "")
    }

    internal fun updateSourcePreviewQuery(query: String) {
        val sourceId = state.sourcePreview.sourceId ?: return
        loadSourcePreview(sourceId, query = query)
    }

    internal fun closeSourcePreview() {
        previewJob?.cancel()
        previewJob = null
        if (state.sourcePreview != SourcePreviewUiState()) {
            state = state.copy(sourcePreview = SourcePreviewUiState())
        }
    }

    private fun loadSourcePreview(sourceId: String, query: String) {
        val source = state.recipe.sources.firstOrNull { it.id == sourceId } ?: return
        previewJob?.cancel()
        state = state.copy(
            sourcePreview = state.sourcePreview.copy(
                sourceId = sourceId,
                query = query,
                loading = true,
                error = null,
            )
        )
        previewJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                val result = SourceAdapters.previewEntries(
                    file = recipeStore.sourceFile(source),
                    format = source.format,
                    query = query,
                    limit = 200,
                )
                withContext(Dispatchers.Main) {
                    if (state.sourcePreview.sourceId == sourceId && state.sourcePreview.query == query) {
                        state = state.copy(
                            sourcePreview = state.sourcePreview.copy(
                                loading = false,
                                entries = result.entries,
                                truncated = result.truncated,
                                error = null,
                            )
                        )
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                withContext(Dispatchers.Main) {
                    if (state.sourcePreview.sourceId == sourceId) {
                        state = state.copy(
                            sourcePreview = state.sourcePreview.copy(
                                loading = false,
                                error = readable(error),
                            )
                        )
                    }
                }
            }
        }
    }

    internal fun moveSource(id: String, delta: Int) {
        viewModelScope.launch(Dispatchers.IO) {
            val updated = recipeStore.moveSource(id, delta)
            withContext(Dispatchers.Main) { state = state.copy(recipe = updated) }
        }
    }

    internal fun removeSource(id: String) {
        if (state.sourcePreview.sourceId == id) closeSourcePreview()
        viewModelScope.launch(Dispatchers.IO) {
            val updated = recipeStore.removeSource(id)
            withContext(Dispatchers.Main) {
                state = state.copy(recipe = updated)
                refreshStorageStats()
            }
        }
    }

    internal fun updateBuildPolicy(policy: BuildPolicy) {
        state = state.copy(recipe = state.recipe.copy(policy = policy))
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { recipeStore.updatePolicy(policy) }
        }
    }

    // --- Foreground Build Lifecycle & Installation ---

    internal fun startBuild() {
        val pack = state.baselines["zh_CN"] ?: return
        if (!pack.hasRequiredCompileFiles || state.recipe.activeSources.isEmpty()) return
        closeSourcePreview()
        val request = BuildJobRequest(
            accessMode = state.accessMode,
            pack = pack,
            recipe = state.recipe,
        )
        DictionaryBuildService.start(getApplication(), request)
        state = state.copy(route = AppRoute.BuildRun)
    }

    internal fun cancelBuild() {
        DictionaryBuildService.cancel(getApplication())
        state = state.copy(route = AppRoute.BuildStudio)
    }

    internal fun discardReviewedArtifact() {
        closeLookup()
        BuildSessionBus.resetToIdle(recipeStore.workDirectory())
        refreshStorageStats()
        state = state.copy(route = AppRoute.BuildStudio)
    }

    internal fun installReviewedArtifact() {
        val review = state.buildRunState as? BuildRunState.Review ?: return
        if (review.installing) return
        val mode = state.accessMode
        val requestGeneration = generation
        BuildSessionBus.update(review.copy(installing = true))
        viewModelScope.launch {
            try {
                withManager(mode, requestGeneration) { mgr ->
                    mgr.importLocalFile(
                        language = review.artifact.metadata.language,
                        name = BuildEngine.MAIN_DICTIONARY_RESOURCE,
                        sourceFile = review.artifact.outputFile,
                        modifiedMillis = review.artifact.metadata.installedAtMillis,
                    )
                }
                withContext(Dispatchers.IO) {
                    metadataStore.save(review.artifact.metadata)
                    // Cache built dictionary + ~19KB token files for instant offline lookup on PatchDetail.
                    val cacheDir = File(lookupCacheRoot, review.artifact.metadata.language)
                    cacheDir.deleteRecursively()
                    cacheDir.mkdirs()
                    review.artifact.outputFile.copyTo(
                        File(cacheDir, BuildEngine.MAIN_DICTIONARY_RESOURCE), overwrite = true,
                    )
                    for (helper in listOf("pinyin_token_v_3", "pinyin_fuzzy_expansion_default", "tokens_shuangpin_flypy")) {
                        val f = File(review.baselineDir, helper)
                        if (f.isFile) f.copyTo(File(cacheDir, helper), overwrite = true)
                    }
                }
                closeLookup()
                BuildSessionBus.resetToIdle(recipeStore.workDirectory())
                refreshStorageStats()
                state = state.copy(
                    language = review.artifact.metadata.language,
                    route = AppRoute.Overview,
                    needsRestart = true,
                    notice = notice(R.string.run_installed_notice),
                )
                load(showNotice = false)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                BuildSessionBus.update(review.copy(installing = false))
                state = state.copy(error = readable(error), notice = notice(R.string.dictionary_failed))
            }
        }
    }

    // --- Optional Offline Lookup ---

    internal fun hasLookupCache(language: String): Boolean {
        val dir = File(lookupCacheRoot, language)
        return File(dir, BuildEngine.MAIN_DICTIONARY_RESOURCE).isFile &&
            File(dir, "pinyin_token_v_3").isFile &&
            File(dir, "pinyin_fuzzy_expansion_default").isFile
    }

    internal fun openLookupForReview() {
        val review = state.buildRunState as? BuildRunState.Review ?: return
        openLookup(
            dictFile = review.artifact.outputFile,
            tokenFile = File(review.baselineDir, "pinyin_token_v_3"),
            fuzzyFile = File(review.baselineDir, "pinyin_fuzzy_expansion_default"),
            flypyFile = File(review.baselineDir, "tokens_shuangpin_flypy"),
        )
    }

    internal fun openLookupForInstalled(language: String) {
        val dir = File(lookupCacheRoot, language)
        openLookup(
            dictFile = File(dir, BuildEngine.MAIN_DICTIONARY_RESOURCE),
            tokenFile = File(dir, "pinyin_token_v_3"),
            fuzzyFile = File(dir, "pinyin_fuzzy_expansion_default"),
            flypyFile = File(dir, "tokens_shuangpin_flypy"),
        )
    }

    private fun openLookup(dictFile: File, tokenFile: File, fuzzyFile: File, flypyFile: File?) {
        lookupSession = null
        state = state.copy(lookupState = LookupUiState(visible = true, loading = true))
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val session = OfflineLookupSession.open(
                    dictionaryFile = dictFile,
                    tokenFile = tokenFile,
                    fuzzyFile = fuzzyFile,
                    flypyFile = flypyFile,
                    engine = MarisaNative,
                )
                lookupSession = session
                withContext(Dispatchers.Main) {
                    if (state.lookupState.visible) {
                        state = state.copy(
                            lookupState = state.lookupState.copy(
                                loading = false,
                                supportsFlypy = session.supportsFlypy,
                                error = null,
                            )
                        )
                    }
                }
            } catch (error: Exception) {
                withContext(Dispatchers.Main) {
                    if (state.lookupState.visible) {
                        state = state.copy(
                            lookupState = state.lookupState.copy(loading = false, error = readable(error))
                        )
                    }
                }
            }
        }
    }

    internal fun updateLookupQuery(query: String) {
        val current = state.lookupState
        val session = lookupSession
        val results = if (session != null) session.lookup(query, current.mode) else emptyList()
        state = state.copy(lookupState = current.copy(query = query, results = results))
    }

    internal fun updateLookupMode(mode: LookupInputMode) {
        val current = state.lookupState
        val session = lookupSession
        val results = if (session != null) session.lookup(current.query, mode) else emptyList()
        state = state.copy(lookupState = current.copy(mode = mode, results = results))
    }

    internal fun closeLookup() {
        lookupSession = null
        state = state.copy(lookupState = LookupUiState())
    }

    // --- Cache Management ---

    internal fun clearCache() {
        viewModelScope.launch(Dispatchers.IO) {
            if (BuildSessionBus.state.value !is BuildRunState.Running) {
                recipeStore.clearWorkCache()
            }
            lookupCacheRoot.deleteRecursively()
            withContext(Dispatchers.Main) {
                refreshStorageStats()
                state = state.copy(notice = notice(R.string.settings_cache_cleared))
            }
        }
    }

    private fun refreshStorageStats() {
        viewModelScope.launch(Dispatchers.IO) {
            val sourcesBytes = recipeStore.sourcesStorageBytes()
            val cacheBytes = recipeStore.workStorageBytes() + dirSize(lookupCacheRoot)
            withContext(Dispatchers.Main) {
                state = state.copy(sourcesStorageBytes = sourcesBytes, cacheStorageBytes = cacheBytes)
            }
        }
    }

    private fun dirSize(file: File): Long {
        if (!file.exists()) return 0L
        if (file.isFile) return file.length()
        return file.listFiles()?.sumOf(::dirSize) ?: 0L
    }

    // --- Shared Mutation Helper ---

    private data class MutationOutcome(val message: String, val error: String? = null, val changed: Boolean = false)

    private fun mutate(
        operation: DictionaryOperation,
        language: String,
        markRestartIfChanged: Boolean = false,
        action: suspend (DictionaryManager) -> MutationOutcome,
    ) {
        val mode = state.accessMode
        val requestGeneration = generation
        state = state.copy(operation = operation, error = null)
        viewModelScope.launch {
            val outcome = try {
                withManager(mode, requestGeneration, action)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                MutationOutcome(
                    getApplication<Application>().getString(R.string.dictionary_failed),
                    readable(error),
                )
            }
            var snapshot = state.snapshot
            var baselines = state.baselines
            var discovered = state.discoveredLanguages
            var metadata = state.installedMetadata
            var refreshError: String? = null
            try {
                if (generation == requestGeneration) {
                    val refreshed = withManager(mode, requestGeneration) { mgr ->
                        val snap = mgr.list(language)
                        val inv = runCatching { mgr.inspectBaselines() }.getOrNull()
                        val meta = metadataStore.loadAllForLanguage(language)
                        Triple(snap, inv, meta)
                    }
                    snapshot = refreshed.first
                    if (refreshed.second != null) {
                        baselines = refreshed.second!!.packsByLanguage
                        discovered = refreshed.second!!.languages.ifEmpty { listOf("zh_CN") }
                    }
                    metadata = refreshed.third
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                refreshError = getApplication<Application>().getString(R.string.dictionary_refresh_failed) +
                    ": " + readable(error)
            }
            if (generation != requestGeneration) {
                state = state.copy(operation = DictionaryOperation.IDLE)
                return@launch
            }
            state = state.copy(
                snapshot = snapshot,
                baselines = baselines,
                discoveredLanguages = discovered,
                installedMetadata = metadata,
                mainBaselineDrift = computeMainDrift(language, snapshot, baselines, metadata),
                needsRestart = state.needsRestart || (markRestartIfChanged && outcome.changed),
                operation = DictionaryOperation.IDLE,
                error = listOfNotNull(outcome.error, refreshError).takeIf { it.isNotEmpty() }
                    ?.joinToString("\n\n"),
                notice = DictionaryNotice(
                    ++noticeId,
                    if (refreshError == null) outcome.message else outcome.message + "\n" +
                        getApplication<Application>().getString(R.string.dictionary_refresh_failed),
                ),
            )
            refreshStorageStats()
        }
    }

    private fun queryDisplayName(uri: Uri): String? = runCatching {
        getApplication<Application>().contentResolver.query(
            uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null,
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && !cursor.isNull(idx)) cursor.getString(idx) else null
            } else null
        }
    }.getOrNull()

    internal fun consumeNotice(id: Long) {
        if (state.notice?.id == id) state = state.copy(notice = null)
    }

    private fun notice(resource: Int) =
        DictionaryNotice(++noticeId, getApplication<Application>().getString(resource))

    private fun readable(error: Exception): String = error.message?.takeIf { it.isNotBlank() }
        ?: getApplication<Application>().getString(R.string.dictionary_error_unknown)
}
