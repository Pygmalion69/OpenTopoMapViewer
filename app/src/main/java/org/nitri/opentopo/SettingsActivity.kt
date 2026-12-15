package org.nitri.opentopo

import android.app.Application
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.method.LinkMovementMethod
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.TextView
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.AlertDialog as ComposeAlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.TextButton
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.edit
import androidx.core.view.WindowCompat
import androidx.fragment.app.FragmentContainerView
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceManager
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.nitri.opentopo.analytics.AnalyticsNames
import org.nitri.opentopo.analytics.AnalyticsProvider
import org.nitri.opentopo.ui.color.APP_COLOR_PALETTE
import org.nitri.opentopo.ui.color.ColorPickerGrid
import org.nitri.opentopo.ui.color.ColorPreference
import org.nitri.opentopo.ui.color.DEFAULT_MARKER_COLOR
import org.nitri.opentopo.ui.color.DEFAULT_GPX_TRACK_COLOR
import org.nitri.opentopo.ui.theme.OpenTopoTheme
import org.nitri.opentopo.util.MapCache
import org.nitri.opentopo.util.OfflineMapLinks
import org.nitri.opentopo.util.Utils
import org.nitri.opentopo.util.importOpenTopoMapZipToSqliteCache
import org.nitri.opentopo.util.TileImportFailure
import org.nitri.opentopo.util.TileImportPhase
import org.nitri.opentopo.util.TileImportProgress
import org.nitri.opentopo.view.SingleChoiceDialogFragment

class SettingsActivity : AppCompatActivity() {
    private val importModel: TileImportViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AnalyticsProvider.get(this).trackScreen(
            AnalyticsNames.Screen.SETTINGS,
            SettingsActivity::class.java.simpleName
        )

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            WindowCompat.setDecorFitsSystemWindows(window, false)
        } else {
            WindowCompat.setDecorFitsSystemWindows(window, true)
        }

        setContent {
            OpenTopoTheme(dynamicColor = false) {
                SettingsScreen(
                    onBack = { onBackPressedDispatcher.onBackPressed() }
                )
                TileImportDialog(importModel)
            }
        }
    }

    class SettingsFragment : PreferenceFragmentCompat() {

        private val profileKeys = listOf(
            "driving-car", "driving-hgv",
            "cycling-regular", "cycling-road", "cycling-mountain", "cycling-electric",
            "foot-walking", "foot-hiking",
            "wheelchair"
        )

        private val openZipLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
            uri?.let {
                importZip(it)
            }
        }

        private fun importZip(uri: Uri) {
            (requireActivity() as SettingsActivity).importModel.start(uri)
        }

        override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
            setPreferencesFromResource(R.xml.preferences, rootKey)

            findPreference<PreferenceCategory>("support_map_providers")?.isVisible =
                BuildConfig.SHOW_DONATE_LINK

            mapOf(
                "support_openmaps" to "https://openmaps.fr/donate",
                "support_top_o_map" to "https://ko-fi.com/topomap"
            ).forEach { (key, url) ->
                findPreference<Preference>(key)?.apply {
                    setOnPreferenceClickListener {
                        try {
                            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                        } catch (_: ActivityNotFoundException) {
                            Toast.makeText(requireContext(), R.string.no_browser_found, Toast.LENGTH_SHORT).show()
                        }
                        true
                    }
                }
            }

            findPreference<Preference>("local_maps")?.setOnPreferenceClickListener {
                startActivity(Intent(requireContext(), LocalMapsActivity::class.java))
                true
            }

            val prefs = PreferenceManager.getDefaultSharedPreferences(requireContext())
            mapOf(
                "offline_map_catalogue" to OfflineMapLinks.CATALOGUE_URL,
                "request_offline_map" to OfflineMapLinks.REQUEST_URL
            ).forEach { (key, url) ->
                findPreference<Preference>(key)?.setOnPreferenceClickListener {
                    try {
                        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                    } catch (_: ActivityNotFoundException) {
                        Toast.makeText(requireContext(), R.string.no_browser_found, Toast.LENGTH_SHORT).show()
                    }
                    true
                }
            }
            val apiKey = prefs.getString(PREF_ORS_API_KEY, null)
            val currentProfile = prefs.getString(PREF_ORS_PROFILE, "driving-car")

            parentFragmentManager.setFragmentResultListener(
                ORS_PROFILE_REQUEST_KEY,
                this
            ) { _, result ->
                val selectedIndex = result.getInt(
                    SingleChoiceDialogFragment.RESULT_SELECTED_INDEX,
                    -1
                )
                val selectedKey = profileKeys.getOrNull(selectedIndex)
                    ?: return@setFragmentResultListener
                val selectedLabel = getProfileLabels(requireContext()).getOrNull(selectedIndex)
                    ?: return@setFragmentResultListener

                prefs.edit { putString(PREF_ORS_PROFILE, selectedKey) }
                Toast.makeText(
                    requireContext(),
                    getString(R.string.profile_set, selectedLabel),
                    Toast.LENGTH_SHORT
                ).show()
                recreate()
            }

            val setKeyPref = findPreference<Preference>("ors_set_key")
            val eraseKeyPref = findPreference<Preference>("ors_erase_key")
            val profilePref = findPreference<Preference>("ors_select_profile")
            val tapCompassToRotatePref = findPreference<Preference>(PREF_TAP_COMPASS_TO_ROTATE)
            val clearCachePref = findPreference<Preference>("clear_map_cache")
            clearCachePref?.setOnPreferenceClickListener {
                AlertDialog.Builder(requireContext())
                    .setTitle(R.string.clear_map_cache_title)
                    .setMessage(R.string.clear_map_cache_message)
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(R.string.clear_map_cache_confirm) { _, _ ->
                        MapCache.clear(requireContext())
                    }.show()
                true
            }
            lifecycleScope.launch {
                MapCache.clearing.collect { clearing ->
                    clearCachePref?.isEnabled = !clearing
                    clearCachePref?.summary = if (clearing) getString(R.string.clear_map_cache_progress) else null
                    findPreference<Preference>("import_tiles")?.isEnabled = !clearing
                    findPreference<Preference>("cache_settings")?.isEnabled = !clearing
                }
            }
            val importTilesPref = findPreference<Preference>("import_tiles")
            val defaultMarkerColorPref = findPreference<ColorPreference>(PREF_DEFAULT_MARKER_COLOR)
            val gpxTrackColorPref = findPreference<ColorPreference>(PREF_GPX_TRACK_COLOR)

            defaultMarkerColorPref?.let { pref ->
                val currentColor = prefs.getInt(PREF_DEFAULT_MARKER_COLOR, DEFAULT_MARKER_COLOR)
                pref.setColor(currentColor)
                pref.setOnPreferenceClickListener {
                    showColorPickerDialog(
                        prefKey = PREF_DEFAULT_MARKER_COLOR,
                        titleResId = R.string.pref_default_marker_color_title,
                        defaultColor = DEFAULT_MARKER_COLOR,
                        colors = APP_COLOR_PALETTE
                    )
                    true
                }
            }

            gpxTrackColorPref?.let { pref ->
                val currentColor = prefs.getInt(PREF_GPX_TRACK_COLOR, DEFAULT_GPX_TRACK_COLOR)
                pref.setColor(currentColor)
                pref.setOnPreferenceClickListener {
                    showColorPickerDialog(
                        prefKey = PREF_GPX_TRACK_COLOR,
                        titleResId = R.string.pref_gpx_track_color_title,
                        defaultColor = DEFAULT_GPX_TRACK_COLOR,
                        colors = APP_COLOR_PALETTE
                    )
                    true
                }
            }

            importTilesPref?.setOnPreferenceClickListener {
                openZipLauncher.launch(arrayOf("application/zip", "application/octet-stream", "application/x-zip-compressed"))
                true
            }

            tapCompassToRotatePref?.setOnPreferenceChangeListener { _, newValue ->
                val enabled = newValue as Boolean
                if (!enabled) {
                    prefs.edit { putBoolean(PREF_ROTATE, false) }
                }
                true
            }

            if (apiKey.isNullOrBlank()) {
                setKeyPref?.isVisible = true
                eraseKeyPref?.isVisible = false
                profilePref?.isVisible = false

                setKeyPref?.setOnPreferenceClickListener {
                    showOrsApiKeyDialog()
                    true
                }
            } else {
                setKeyPref?.isVisible = false
                eraseKeyPref?.isVisible = true
                profilePref?.isVisible = true

                eraseKeyPref?.setOnPreferenceClickListener {
                    showEraseConfirmationDialog()
                    true
                }

                context?.let { ctx ->
                    val profileIndex = profileKeys.indexOf(currentProfile)
                    val label = getProfileLabels(ctx).getOrNull(profileIndex) ?: currentProfile
                    profilePref?.summary = label
                }

                profilePref?.setOnPreferenceClickListener {
                    showRoutingProfileDialog()
                    true
                }
            }
        }

        override fun onResume() {
            super.onResume()
            val showOfflineMaps = OfflineMapLinks.isInEurope(requireContext())
            findPreference<Preference>("offline_map_catalogue")?.isVisible = showOfflineMaps
            findPreference<Preference>("request_offline_map")?.isVisible = showOfflineMaps
        }

        override fun onPreferenceTreeClick(preference: Preference): Boolean {
            when (preference.key) {
                "cache_settings" -> {
                    showCacheSettings()
                    return true
                }
            }
            return super.onPreferenceTreeClick(preference)
        }

        private fun showCacheSettings() {
            val cacheSettingsFragment = CacheSettingsFragment()
            activity?.supportFragmentManager?.let { fm ->
                cacheSettingsFragment.show(fm, "cache_settings")
            }
        }

        private fun showOrsApiKeyDialog() {
            val context = requireContext()

            val lifecycleOwner = viewLifecycleOwner
            val viewModelStoreOwner = requireActivity()
            val savedStateRegistryOwner = requireActivity()

            var enteredKey = ""

            val composeView = ComposeView(context).apply {
                setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
                setViewTreeLifecycleOwner(lifecycleOwner)
                setViewTreeViewModelStoreOwner(viewModelStoreOwner)
                setViewTreeSavedStateRegistryOwner(savedStateRegistryOwner)

                setContent {
                    OpenTopoTheme(dynamicColor = false) {
                        OrsApiKeyDialogContent(onKeyChange = { enteredKey = it })
                    }
                }
            }

            val dialog = AlertDialog.Builder(context, R.style.AlertDialogTheme)
                .setTitle(R.string.ors_api_key_title)
                .setPositiveButton(android.R.string.ok) { dialog, _ ->
                    val key = enteredKey.trim()
                    if (key.isNotEmpty()) {
                        PreferenceManager.getDefaultSharedPreferences(context)
                            .edit { putString(PREF_ORS_API_KEY, key) }
                        Toast.makeText(context, "Key saved", Toast.LENGTH_SHORT).show()
                        recreate()
                    }
                    dialog.dismiss()
                }
                .setNegativeButton(android.R.string.cancel, null)
                .create()

            dialog.setView(composeView, 0, 0, 0, 0)

            // Required for Compose inside AppCompat AlertDialog.
            // Without owners on the dialog decor view, Compose may fail with:
            // "ViewTreeLifecycleOwner not found from AlertDialogLayout".
            dialog.window?.decorView?.let { decorView ->
                decorView.setViewTreeLifecycleOwner(lifecycleOwner)
                decorView.setViewTreeViewModelStoreOwner(viewModelStoreOwner)
                decorView.setViewTreeSavedStateRegistryOwner(savedStateRegistryOwner)
            }

            dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
            dialog.show()

        }

        private fun showRoutingProfileDialog() {
            val context = requireContext()
            val labels = getProfileLabels(context)
            val prefs = PreferenceManager.getDefaultSharedPreferences(context)
            val currentProfile = prefs.getString(PREF_ORS_PROFILE, "driving-car")
            val selectedIndex = profileKeys.indexOf(currentProfile).coerceAtLeast(0)

            if (parentFragmentManager.findFragmentByTag(ORS_PROFILE_DIALOG_TAG) != null) {
                return
            }

            SingleChoiceDialogFragment.newInstance(
                titleRes = R.string.select_ors_profile,
                entries = labels,
                selectedIndex = selectedIndex,
                requestKey = ORS_PROFILE_REQUEST_KEY
            ).show(parentFragmentManager, ORS_PROFILE_DIALOG_TAG)
        }

        private fun getProfileLabels(context: Context): Array<String> {
            return arrayOf(
                context.getString(R.string.profile_driving_car),
                context.getString(R.string.profile_driving_hgv),
                context.getString(R.string.profile_cycling_regular),
                context.getString(R.string.profile_cycling_road),
                context.getString(R.string.profile_cycling_mountain),
                context.getString(R.string.profile_cycling_electric),
                context.getString(R.string.profile_foot_walking),
                context.getString(R.string.profile_foot_hiking),
                context.getString(R.string.profile_wheelchair)
            )
        }

        private fun showEraseConfirmationDialog() {
            val context = requireContext()
            val dialog = AlertDialog.Builder(context)
                .setTitle(R.string.erase_api_key)
                .setMessage(R.string.ors_erase_confirm)
                .setPositiveButton(android.R.string.ok) { dialog, _ ->
                    PreferenceManager.getDefaultSharedPreferences(context)
                        .edit { remove(PREF_ORS_API_KEY) }
                    Toast.makeText(context, R.string.key_erased, Toast.LENGTH_SHORT).show()
                    recreate()
                    dialog.dismiss()
                }
                .setNegativeButton(android.R.string.cancel, null)
                .create()
            dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
            dialog.show()
        }

        private fun showColorPickerDialog(
            prefKey: String,
            titleResId: Int,
            defaultColor: Int,
            colors: List<Int>
        ) {
            val context = requireContext()
            val prefs = PreferenceManager.getDefaultSharedPreferences(context)
            val currentColor = prefs.getInt(prefKey, defaultColor)

            val dialog = AlertDialog.Builder(context, R.style.AlertDialogTheme)
                .setTitle(titleResId)
                .setNegativeButton(R.string.cancel, null)
                .create()

            val composeView = ComposeView(context).apply {
                setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
                setViewTreeLifecycleOwner(viewLifecycleOwner)
                setViewTreeViewModelStoreOwner(requireActivity())
                setViewTreeSavedStateRegistryOwner(requireActivity())

                setContent {
                    OpenTopoTheme(dynamicColor = false) {
                        ColorPickerGrid(
                            colors = colors,
                            selectedColor = currentColor,
                            onColorSelected = { selectedColor ->
                                prefs.edit { putInt(prefKey, selectedColor) }
                                findPreference<ColorPreference>(prefKey)?.setColor(selectedColor)
                                dialog.dismiss()
                            }
                        )
                    }
                }
            }

            dialog.setView(composeView)
            dialog.window?.decorView?.let { decorView ->
                decorView.setViewTreeLifecycleOwner(viewLifecycleOwner)
                decorView.setViewTreeViewModelStoreOwner(requireActivity())
                decorView.setViewTreeSavedStateRegistryOwner(requireActivity())
            }
            dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
            dialog.show()
        }

        private fun recreate() {
            activity?.supportFragmentManager?.beginTransaction()
                ?.replace(id, SettingsFragment())
                ?.commit()
        }
    }

    companion object {
        private const val ORS_PROFILE_REQUEST_KEY = "ors_profile_selection"
        private const val ORS_PROFILE_DIALOG_TAG = "OrsProfileSelectionDialog"

        const val PREF_FULLSCREEN = "fullscreen"
        const val PREF_FULLSCREEN_ON_MAP_TAP = "fullscreen_on_map_tap"
        const val PREF_KEEP_SCREEN_ON = "keep_screen_on"
        const val PREF_TAP_COMPASS_TO_ROTATE = "tap_compass_to_rotate"
        const val PREF_ROTATE = "rotate"
        const val PREF_MAX_ZOOM_LEVEL = "max_zoom_level"
        const val PREF_KML_ENABLED = "kml_enabled"
        const val PREF_ORS_API_KEY = "ors_api_key"
        const val PREF_ORS_PROFILE = "ors_profile"
        const val PREF_DEFAULT_MARKER_COLOR = "default_marker_color"
        const val PREF_GPX_TRACK_COLOR = "gpx_track_color"
        const val PREF_SHOW_MARKER_LABELS = "show_marker_labels"
        const val PREF_MARKER_LABEL_MIN_ZOOM = "marker_label_min_zoom"
        const val PREF_LONG_PRESS_TO_ADD_MARKER = "long_press_to_add_marker"
        const val RESULT_CACHE_SETTINGS_CHANGED = RESULT_FIRST_USER + 1
    }
}

internal sealed interface TileImportState {
    data object Idle : TileImportState
    data class Running(val progress: TileImportProgress) : TileImportState
    data class Success(val imported: Int) : TileImportState
    data class Failure(val message: Int, val imported: Int = 0, val skipped: Int = 0) : TileImportState
}

internal class TileImportViewModel(application: Application) : AndroidViewModel(application) {
    private val mutableState = MutableStateFlow<TileImportState>(TileImportState.Idle)
    val state = mutableState.asStateFlow()

    fun start(uri: Uri) {
        if (mutableState.value != TileImportState.Idle) return
        mutableState.value = TileImportState.Running(TileImportProgress(TileImportPhase.PREPARING))
        viewModelScope.launch {
            val context = getApplication<Application>()
            try {
                // The document picker also grants temporary access for this activity session.
                try { context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
                catch (e: SecurityException) { Log.w("TileImport", "Could not persist document access", e) }
                val result = importOpenTopoMapZipToSqliteCache(context, uri) {
                    mutableState.value = TileImportState.Running(it)
                }
                Log.d("TileImport", "Imported ${result.imported}, skipped ${result.skipped}; samples: ${result.skippedSamples}")
                mutableState.value = when {
                    result.error != null -> TileImportState.Failure(when (result.failure) {
                        TileImportFailure.INCOMPATIBLE -> R.string.tile_import_incompatible
                        TileImportFailure.STORAGE -> R.string.tile_import_storage_error
                        TileImportFailure.INVALID_ZIP -> R.string.tile_import_invalid_error
                        TileImportFailure.CACHE -> R.string.tile_import_cache_error
                        TileImportFailure.DOCUMENT -> R.string.tile_import_document_error
                        else -> R.string.tile_import_error
                    }, result.imported, result.failedTiles)
                    result.failedTiles > 0 -> TileImportState.Failure(R.string.tile_import_partial, result.imported, result.failedTiles)
                    result.imported == 0 -> TileImportState.Failure(R.string.tile_import_empty)
                    else -> TileImportState.Success(result.imported)
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                Log.e("TileImport", "Import failed", e)
                mutableState.value = TileImportState.Failure(R.string.tile_import_error)
            }
        }
    }

    fun dismiss() { if (mutableState.value !is TileImportState.Running) mutableState.value = TileImportState.Idle }
}

@Composable
private fun TileImportDialog(model: TileImportViewModel) {
    val state by model.state.collectAsState()
    when (val current = state) {
        TileImportState.Idle -> Unit
        is TileImportState.Running -> ComposeAlertDialog(
            onDismissRequest = {},
            title = { Text(stringResource(R.string.tile_import_title)) },
            text = {
                Column {
                    val progress = current.progress
                    Text(stringResource(when (progress.phase) {
                        TileImportPhase.PREPARING -> R.string.tile_import_preparing
                        TileImportPhase.IMPORTING -> R.string.tile_import_importing
                        TileImportPhase.FINISHING -> R.string.tile_import_finishing
                    }))
                    if (progress.phase == TileImportPhase.IMPORTING && progress.total != null && progress.total > 0) {
                        LinearProgressIndicator(progress = { (progress.processed.toFloat() / progress.total).coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp))
                        Text(stringResource(R.string.tile_import_count, progress.imported, progress.processed, progress.total))
                    } else {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp))
                        if (progress.imported > 0) Text(stringResource(R.string.tile_import_count_simple, progress.imported))
                    }
                    Text(stringResource(R.string.tile_import_must_finish), style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 8.dp))
                }
            },
            confirmButton = {}
        )
        is TileImportState.Success -> ComposeAlertDialog(
            onDismissRequest = model::dismiss,
            title = { Text(stringResource(R.string.tile_import_completed)) },
            text = { Text(stringResource(R.string.tile_import_success, current.imported)) },
            confirmButton = { TextButton(onClick = model::dismiss) { Text(stringResource(android.R.string.ok)) } }
        )
        is TileImportState.Failure -> ComposeAlertDialog(
            onDismissRequest = model::dismiss,
            title = { Text(stringResource(R.string.tile_import_failed_title)) },
            text = {
                if (current.message == R.string.tile_import_incompatible)
                    Text(stringResource(current.message, current.imported,
                        stringResource(R.string.settings) + " → " +
                        stringResource(R.string.local_maps) + " → " + stringResource(R.string.local_import)))
                else Text(stringResource(current.message, current.imported, current.skipped))
            },
            confirmButton = { TextButton(onClick = model::dismiss) { Text(stringResource(android.R.string.ok)) } }
        )
    }
}

fun Context.defaultMarkerColor(): Int {
    val prefs = PreferenceManager.getDefaultSharedPreferences(this)
    return prefs.getInt(SettingsActivity.PREF_DEFAULT_MARKER_COLOR, DEFAULT_MARKER_COLOR)
}

fun Context.defaultGpxTrackColor(): Int {
    val prefs = PreferenceManager.getDefaultSharedPreferences(this)
    return prefs.getInt(SettingsActivity.PREF_GPX_TRACK_COLOR, org.nitri.opentopo.ui.color.DEFAULT_GPX_TRACK_COLOR)
}

fun Context.markerLabelMinimumZoom(): Double {
    val prefs = PreferenceManager.getDefaultSharedPreferences(this)
    return prefs.getString(
        SettingsActivity.PREF_MARKER_LABEL_MIN_ZOOM,
        org.nitri.opentopo.overlay.DEFAULT_MARKER_LABEL_MIN_ZOOM.toInt().toString()
    )?.toDoubleOrNull() ?: org.nitri.opentopo.overlay.DEFAULT_MARKER_LABEL_MIN_ZOOM
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SettingsScreen(onBack: () -> Unit) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.settings)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            painterResource(R.drawable.ic_arrow_back_white),
                            contentDescription = null,
                            tint = Color.White
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.primary,
                    titleContentColor = Color.White,
                    navigationIconContentColor = Color.White
                )
            )
        }
    ) { innerPadding ->
        AndroidView(
            factory = { context ->
                FragmentContainerView(context).apply {
                    id = View.generateViewId()
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                }
            },
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) { view ->
            val fragmentManager = (view.context as? AppCompatActivity)?.supportFragmentManager
            if (fragmentManager != null && fragmentManager.findFragmentById(view.id) == null) {
                fragmentManager.beginTransaction()
                    .replace(view.id, SettingsActivity.SettingsFragment())
                    .commit()
            }
        }
    }
}

@Composable
private fun HtmlText(
    html: String,
    modifier: Modifier = Modifier
) {
    AndroidView(
        modifier = modifier,
        factory = { context ->
            TextView(context).apply {
                movementMethod = LinkMovementMethod.getInstance()
            }
        },
        update = { it.text = Utils.fromHtml(html) }
    )
}

@Composable
private fun OrsApiKeyDialogContent(onKeyChange: (String) -> Unit) {
    var key by remember { mutableStateOf("") }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(24.dp)
    ) {
        HtmlText(
            html = stringResource(R.string.ors_explanation_html),
            modifier = Modifier.fillMaxWidth()
        )
        OutlinedTextField(
            value = key,
            onValueChange = {
                key = it
                onKeyChange(it)
            },
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 16.dp),
            label = { Text(stringResource(R.string.ors_hint)) },
            singleLine = true
        )
    }
}
