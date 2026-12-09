package org.lyaaz.fuckgboard

import android.content.pm.PackageManager
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.DEFAULT_ARGS_KEY
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.MutableCreationExtras
import java.io.IOException
import org.lyaaz.fuckgboard.ui.BuildRunScreen
import org.lyaaz.fuckgboard.ui.BuildStudioScreen
import org.lyaaz.fuckgboard.ui.OfflineLookupDialog
import org.lyaaz.fuckgboard.ui.OverviewScreen
import org.lyaaz.fuckgboard.ui.PatchDetailScreen
import org.lyaaz.fuckgboard.ui.SettingsScreen
import org.lyaaz.ui.theme.AppTheme
import rikka.shizuku.Shizuku

class DictionaryActivity : ComponentActivity() {
    private lateinit var dictionaryViewModel: DictionaryViewModel
    private var binderReceivedBeforeViewModel = false

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        if (::dictionaryViewModel.isInitialized) {
            dictionaryViewModel.shizukuBinderReceived()
        } else {
            binderReceivedBeforeViewModel = true
        }
    }
    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        if (::dictionaryViewModel.isInitialized) dictionaryViewModel.shizukuBinderDead()
    }
    private val permissionListener = Shizuku.OnRequestPermissionResultListener { requestCode, result ->
        if (requestCode == SHIZUKU_PERMISSION_REQUEST && ::dictionaryViewModel.isInitialized) {
            if (result == PackageManager.PERMISSION_GRANTED) {
                try {
                    ShizukuDictionaryExecutor.requireRoot(this)
                    dictionaryViewModel.shizukuPermissionGranted()
                } catch (error: Exception) {
                    dictionaryViewModel.shizukuAuthorizationFailed(error)
                }
            } else {
                val permanentlyDenied = runCatching {
                    Shizuku.shouldShowRequestPermissionRationale()
                }.getOrDefault(false)
                dictionaryViewModel.shizukuAuthorizationFailed(
                    IOException(
                        getString(
                            if (permanentlyDenied) R.string.dictionary_shizuku_denied_permanently
                            else R.string.dictionary_shizuku_denied
                        )
                    )
                )
            }
        }
    }

    private val rawDocumentPicker = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) {
        dictionaryViewModel.documentsPicked(it)
    }

    private val rimeSourcePicker = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) {
        dictionaryViewModel.rimeSourcesPicked(it)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Shizuku.addRequestPermissionResultListener(permissionListener)
        Shizuku.addBinderDeadListener(binderDeadListener)
        Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)

        // Privileged picker context may come from saved state, never launch Intent extras.
        val extras = MutableCreationExtras(defaultViewModelCreationExtras).apply {
            this[DEFAULT_ARGS_KEY] = Bundle.EMPTY
        }
        dictionaryViewModel = ViewModelProvider(
            viewModelStore, defaultViewModelProviderFactory, extras,
        )[DictionaryViewModel::class.java]
        if (binderReceivedBeforeViewModel) dictionaryViewModel.shizukuBinderReceived()
        if (dictionaryViewModel.state.accessMode == DictionaryAccessMode.ROOT_SHIZUKU &&
            dictionaryViewModel.state.operation != DictionaryOperation.PICKING && !Shizuku.pingBinder()
        ) {
            dictionaryViewModel.shizukuBinderDead()
        }

        enableEdgeToEdge()
        setContent {
            AppTheme(applyStatusBarColor = true) {
                val state = dictionaryViewModel.state
                LaunchedEffect(state.notice) {
                    state.notice?.let {
                        Toast.makeText(applicationContext, it.text, Toast.LENGTH_SHORT).show()
                        dictionaryViewModel.consumeNotice(it.id)
                    }
                }

                BackHandler(enabled = state.route != AppRoute.Overview) {
                    dictionaryViewModel.navigateBack()
                }

                val launchRawImport = {
                    if (dictionaryViewModel.beginPicking()) {
                        try {
                            rawDocumentPicker.launch(arrayOf("*/*"))
                        } catch (error: Exception) {
                            dictionaryViewModel.pickerFailed(error)
                        }
                    }
                }

                val launchRimePicker = {
                    try {
                        rimeSourcePicker.launch(arrayOf("*/*"))
                    } catch (error: Exception) {
                        Toast.makeText(
                            applicationContext,
                            error.message ?: getString(R.string.dictionary_error_unknown),
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                }

                when (val route = state.route) {
                    AppRoute.Overview -> OverviewScreen(
                        state = state,
                        onRefresh = dictionaryViewModel::refresh,
                        onOpenSettings = { dictionaryViewModel.navigateTo(AppRoute.Settings) },
                        onOpenBuildStudio = { dictionaryViewModel.navigateTo(AppRoute.BuildStudio) },
                        onOpenPatchDetail = { name -> dictionaryViewModel.navigateTo(AppRoute.PatchDetail(name)) },
                        onSelectLanguage = dictionaryViewModel::selectLanguage,
                        onImportRawFiles = launchRawImport,
                        onAuthorizeShizuku = ::authorizeShizuku,
                        onRestartGboard = dictionaryViewModel::restartGboard,
                        onDelete = dictionaryViewModel::requestDelete,
                        onCancelDelete = dictionaryViewModel::cancelDelete,
                        onConfirmDelete = dictionaryViewModel::confirmDelete,
                    )

                    AppRoute.BuildStudio -> BuildStudioScreen(
                        baseline = state.baselines["zh_CN"],
                        recipe = state.recipe,
                        importingSources = state.importingRimeSources,
                        duplicatePrompt = state.duplicateSourcePrompt,
                        sourcePreview = state.sourcePreview,
                        onBack = { dictionaryViewModel.navigateBack() },
                        onAddSources = launchRimePicker,
                        onToggleSource = dictionaryViewModel::toggleSourceEnabled,
                        onMoveSource = dictionaryViewModel::moveSource,
                        onRemoveSource = dictionaryViewModel::removeSource,
                        onSetFixedCostTier = dictionaryViewModel::setSourceFixedCostTier,
                        onPreviewSource = dictionaryViewModel::openSourcePreview,
                        onPreviewQueryChange = dictionaryViewModel::updateSourcePreviewQuery,
                        onClosePreview = dictionaryViewModel::closeSourcePreview,
                        onResolveDuplicate = dictionaryViewModel::resolveDuplicateSource,
                        onDismissDuplicate = dictionaryViewModel::dismissDuplicateSource,
                        onUpdatePolicy = dictionaryViewModel::updateBuildPolicy,
                        onStartBuild = dictionaryViewModel::startBuild,
                    )

                    AppRoute.BuildRun -> BuildRunScreen(
                        buildState = state.buildRunState,
                        onBack = { dictionaryViewModel.navigateBack() },
                        onCancelBuild = dictionaryViewModel::cancelBuild,
                        onDiscardArtifact = dictionaryViewModel::discardReviewedArtifact,
                        onInstallArtifact = dictionaryViewModel::installReviewedArtifact,
                        onOpenLookup = dictionaryViewModel::openLookupForReview,
                    )

                    is AppRoute.PatchDetail -> {
                        val metadata = state.installedMetadata[route.resourceName]
                        if (metadata == null) {
                            LaunchedEffect(route) { dictionaryViewModel.navigateTo(AppRoute.Overview) }
                        } else {
                            PatchDetailScreen(
                                metadata = metadata,
                                liveBaseline = state.baselines[metadata.language],
                                lookupAvailable = dictionaryViewModel.hasLookupCache(metadata.language),
                                onBack = { dictionaryViewModel.navigateBack() },
                                onOpenLookup = { dictionaryViewModel.openLookupForInstalled(metadata.language) },
                                onDelete = {
                                    dictionaryViewModel.navigateTo(AppRoute.Overview)
                                    dictionaryViewModel.requestDelete(route.resourceName)
                                },
                            )
                        }
                    }

                    AppRoute.Settings -> SettingsScreen(
                        state = state,
                        sourcesStorageBytes = state.sourcesStorageBytes,
                        cacheStorageBytes = state.cacheStorageBytes,
                        onBack = { dictionaryViewModel.navigateBack() },
                        onAccessModeChange = dictionaryViewModel::changeAccessMode,
                        onAuthorizeShizuku = ::authorizeShizuku,
                        onRestartGboard = dictionaryViewModel::restartGboard,
                        onImportRawFiles = {
                            dictionaryViewModel.navigateTo(AppRoute.Overview)
                            launchRawImport()
                        },
                        onClearCache = dictionaryViewModel::clearCache,
                    )
                }

                if (state.lookupState.visible) {
                    OfflineLookupDialog(
                        query = state.lookupState.query,
                        mode = state.lookupState.mode,
                        supportsFlypy = state.lookupState.supportsFlypy,
                        loading = state.lookupState.loading,
                        error = state.lookupState.error,
                        results = state.lookupState.results,
                        onQueryChange = dictionaryViewModel::updateLookupQuery,
                        onModeChange = dictionaryViewModel::updateLookupMode,
                        onDismiss = dictionaryViewModel::closeLookup,
                    )
                }
            }
        }
    }

    private fun authorizeShizuku() {
        if (!dictionaryViewModel.beginShizukuAuthorization()) return
        try {
            when {
                !Shizuku.pingBinder() ->
                    throw IOException(getString(R.string.authorization_error_shizuku_unavailable))
                Shizuku.isPreV11() || Shizuku.getVersion() < 13 ->
                    throw IOException(getString(R.string.authorization_error_shizuku_version))
                Shizuku.getUid() != 0 ->
                    throw IOException(getString(R.string.authorization_error_shizuku_root))
                Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED -> {
                    ShizukuDictionaryExecutor.requireRoot(this)
                    dictionaryViewModel.shizukuPermissionGranted()
                }
                Shizuku.shouldShowRequestPermissionRationale() ->
                    throw IOException(getString(R.string.dictionary_shizuku_denied_permanently))
                else -> Shizuku.requestPermission(SHIZUKU_PERMISSION_REQUEST)
            }
        } catch (error: Exception) {
            dictionaryViewModel.shizukuAuthorizationFailed(error)
        }
    }

    override fun onResume() {
        super.onResume()
        if (dictionaryViewModel.state.operation != DictionaryOperation.AUTHORIZING) return
        try {
            ShizukuDictionaryExecutor.requireRoot(this)
            dictionaryViewModel.shizukuPermissionGranted()
        } catch (error: Exception) {
            dictionaryViewModel.shizukuAuthorizationFailed(error)
        }
    }

    override fun onDestroy() {
        Shizuku.removeRequestPermissionResultListener(permissionListener)
        Shizuku.removeBinderReceivedListener(binderReceivedListener)
        Shizuku.removeBinderDeadListener(binderDeadListener)
        super.onDestroy()
    }

    private companion object {
        const val SHIZUKU_PERMISSION_REQUEST = 6321
    }
}
