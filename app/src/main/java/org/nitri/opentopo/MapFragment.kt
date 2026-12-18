package org.nitri.opentopo

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.res.Resources
import android.graphics.Color
import android.graphics.Paint
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.location.OnNmeaMessageListener
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.Log
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuInflater
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver.OnGlobalLayoutListener
import android.view.WindowManager
import android.widget.PopupMenu
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.updateLayoutParams
import androidx.core.view.WindowInsetsCompat
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.edit
import androidx.core.os.bundleOf
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.preference.PreferenceManager
import io.ticofab.androidgpxparser.parser.domain.Gpx
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.nitri.opentopo.SettingsActivity.Companion.PREF_KEEP_SCREEN_ON
import org.nitri.opentopo.SettingsActivity.Companion.PREF_KML_ENABLED
import org.nitri.opentopo.SettingsActivity.Companion.PREF_ORS_API_KEY
import org.nitri.opentopo.SettingsActivity.Companion.PREF_ORS_PROFILE
import org.nitri.opentopo.model.MarkerModel
import org.nitri.opentopo.nearby.entity.NearbyItem
import org.nitri.opentopo.ors.Directions
import org.nitri.opentopo.overlay.ClickableCompassOverlay
import org.nitri.opentopo.overlay.GestureOverlay
import org.nitri.opentopo.overlay.GestureOverlay.GestureCallback
import org.nitri.opentopo.overlay.OverlayHelper
import org.nitri.opentopo.analytics.AnalyticsProvider
import org.nitri.opentopo.analytics.OrsOutcome
import org.nitri.opentopo.analytics.OrsStartSource
import org.nitri.opentopo.analytics.durationBucket
import org.nitri.opentopo.util.MapOrientation
import org.nitri.opentopo.util.OrientationSensor
import org.nitri.opentopo.util.Utils
import org.nitri.opentopo.view.AboutDialog
import org.nitri.opentopo.view.ConfirmationDialogFragment
import org.nitri.opentopo.view.MarkerEditorDialog
import org.nitri.opentopo.view.PlaceSearchDialogFragment
import org.nitri.opentopo.viewmodel.GpxViewModel
import org.nitri.opentopo.viewmodel.GpxViewModel.GpxDisplayState
import org.nitri.opentopo.viewmodel.LocationViewModel
import org.nitri.opentopo.viewmodel.MarkerViewModel
import org.nitri.ors.OrsClient
import org.nitri.opentopo.util.MapCache
import org.osmdroid.config.Configuration
import org.osmdroid.events.DelayedMapListener
import org.osmdroid.events.MapEventsReceiver
import org.osmdroid.events.MapListener
import org.osmdroid.events.ScrollEvent
import org.osmdroid.events.ZoomEvent
import org.osmdroid.tileprovider.tilesource.ITileSource
import org.osmdroid.tileprovider.tilesource.TileSourceFactory
import org.osmdroid.tileprovider.tilesource.XYTileSource
import org.osmdroid.util.BoundingBox
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.CustomZoomButtonsController
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.MapEventsOverlay
import org.osmdroid.views.overlay.ScaleBarOverlay
import org.osmdroid.bonuspack.kml.KmlDocument
import org.osmdroid.views.overlay.compass.CompassOverlay
import org.osmdroid.views.overlay.compass.InternalCompassOrientationProvider
import org.osmdroid.views.overlay.gestures.RotationGestureOverlay
import org.osmdroid.views.overlay.mylocation.GpsMyLocationProvider
import org.osmdroid.views.overlay.mylocation.MyLocationNewOverlay
import java.io.File

class MapFragment : Fragment(), LocationListener, PopupMenu.OnMenuItemClickListener,
    GestureCallback, ClickableCompassOverlay.OnCompassClickListener {

    private var kmlDocument: KmlDocument? = null

    private var gpxDisplayState: GpxDisplayState
        get() = gpxViewModel?.displayState ?: GpxDisplayState.IDLE
        set(value) { gpxViewModel?.displayState = value }

    private var orientationSensor: OrientationSensor? = null
    @Volatile
    private var mapRotation: Boolean = false
    private lateinit var mapView: MapView
    private var locationOverlay: MyLocationNewOverlay? = null
    private var compassOverlay: CompassOverlay? = null
    private var scaleBarOverlay: ScaleBarOverlay? = null
    private var rotationGestureOverlay: RotationGestureOverlay? = null
    private var locationManager: LocationManager? = null
    private var overlayHelper: OverlayHelper? = null
    private lateinit var mapHandler: Handler
    private val centerMapRunnable: Runnable = object : Runnable {
        override fun run() {
            locationViewModel?.currentLocation?.value?.let { location ->
                mapView.controller.animateTo(GeoPoint(location))
            }
            mapHandler.postDelayed(this, 5000)
        }
    }
    private val enableFollowRunnable: Runnable = object : Runnable {
        override fun run() {
            if (followEnabled) {
                locationOverlay?.let {
                    it.enableFollowLocation()
                    it.enableAutoStop = true
                }
                mapHandler.postDelayed(this, 5000)
            }
        }
    }
    private val dragListener: MapListener = object : MapListener {
        override fun onScroll(event: ScrollEvent): Boolean {
            return false
        }

        override fun onZoom(event: ZoomEvent): Boolean {
            resumeFollowAfterInteraction()
            return false
        }
    }

    fun setKeepScreenOn(value: Boolean) {
        Log.d(TAG, "keepScreenOn: $value")
        mapView.keepScreenOn = value
        activity?.window?.let { window ->
            if (value) {
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            } else {
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }
    }

    private var followEnabled = false
    private var listener: OnFragmentInteractionListener? = null
    private lateinit var sharedPreferences: SharedPreferences
    private var baseMap = BASE_MAP_OTM
    private var openTopoMapSource = OTM_SOURCE_OTM
    private var copyrightView: TextView? = null
    private var overlay = OverlayHelper.OVERLAY_NONE
    private var mapCenterState: GeoPoint? = null
    private var zoomState = DEFAULT_ZOOM
    private var maxZoomLevel = DEFAULT_MAX_ZOOM
    private var lastNearbyAnimateToId = 0
    private var locationViewModel: LocationViewModel? = null
    private var gpxViewModel: GpxViewModel? = null
    private var gestureOverlay: GestureOverlay? = null

    private var initialViewport: MapViewport? = null
    private var firstFixZoom = DEFAULT_ZOOM
    private var awaitingFirstFix = false
    private var explicitViewport = false
    private var mapViewInitialized = false

    private val markerViewModel: MarkerViewModel by viewModels()

    @SuppressLint("ApplySharedPref")
    @Suppress("deprecation")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        childFragmentManager.setFragmentResultListener(
            GPX_DISCARD_REQUEST_KEY,
            this
        ) { _, result ->
            when (result.getString(GPX_DISCARD_ACTION_KEY)) {
                GPX_DISCARD_ACTION_REPLACE_CALCULATED -> {
                    removeGpx()
                    result.getString(GPX_REPLACEMENT_KEY)?.let { gpx ->
                        listener?.parseCalculatedGpx(gpx)
                    }
                }
                GPX_DISCARD_ACTION_SELECT_NEW -> {
                    removeGpx()
                    markerViewModel.clearRouteWaypoints()
                    listener?.clearGpx()
                    listener?.selectGpx()
                }
                GPX_DISCARD_ACTION_REMOVE -> {
                    removeGpx()
                    markerViewModel.clearRouteWaypoints()
                    listener?.clearGpx()
                }
            }
        }
        parentFragmentManager.setFragmentResultListener(
            PlaceSearchDialogFragment.REQUEST_KEY,
            this
        ) { _, result ->
            val lat = result.getDouble(PlaceSearchDialogFragment.KEY_LATITUDE)
            val lon = result.getDouble(PlaceSearchDialogFragment.KEY_LONGITUDE)
            val name = result.getString(PlaceSearchDialogFragment.KEY_NAME).orEmpty()
            val label = result.getString(PlaceSearchDialogFragment.KEY_LABEL).orEmpty()
            onPlaceSearchResultSelected(lat, lon, name, label)
        }
        mapHandler = Handler(Looper.getMainLooper())
        setHasOptionsMenu(true)
        val hostActivity = activity ?: return
        val appContext = hostActivity.applicationContext
        sharedPreferences = PreferenceManager.getDefaultSharedPreferences(appContext)
        val configuration = Configuration.getInstance()
        if (BuildConfig.DEBUG) {
            configuration.isDebugMode = true
            configuration.isDebugTileProviders = true
        }
        // Load persisted osmdroid preferences first to avoid overwriting our changes later
        configuration.load(appContext, sharedPreferences)
        configuration.userAgentValue = BuildConfig.APPLICATION_ID
        val externalPrefs = hostActivity.getSharedPreferences("cache_prefs", Context.MODE_PRIVATE)
        val externalStorage = if (externalPrefs.contains(CacheSettingsFragment.PREF_EXTERNAL_STORAGE)) {
            externalPrefs.getBoolean(CacheSettingsFragment.PREF_EXTERNAL_STORAGE, false)
        } else {
            sharedPreferences.getBoolean(CacheSettingsFragment.PREF_EXTERNAL_STORAGE, false)
        }
        var basePath = Utils.getOsmdroidBasePath(appContext, externalStorage)
        val tileCacheName = sharedPreferences.getString(CacheSettingsFragment.PREF_TILE_CACHE, CacheSettingsFragment.DEFAULT_TILE_CACHE)
            ?: CacheSettingsFragment.DEFAULT_TILE_CACHE
        var tileCache = File(basePath, tileCacheName)

        // Validate the cache directory and fall back to internal if invalid.
        // This prevents SQLiteCantOpenDatabaseException on Android 10+ when using public storage.
        if (!Utils.isCacheDirValid(tileCache)) {
            Log.w(TAG, "Tile cache directory $tileCache is invalid or inaccessible. Falling back to internal storage.")
            basePath = Utils.getOsmdroidBasePath(appContext, false)
            tileCache = File(basePath, tileCacheName)
            if (!Utils.isCacheDirValid(tileCache)) {
                // Last resort fallback
                tileCache = File(appContext.cacheDir, "osmdroid/$tileCacheName")
                tileCache.mkdirs()
            }
        }

        configuration.osmdroidBasePath = basePath
        configuration.osmdroidTileCache = tileCache
        val maxCacheSize = sharedPreferences.getInt(CacheSettingsFragment.PREF_CACHE_SIZE, CacheSettingsFragment.DEFAULT_CACHE_SIZE)
        configuration.tileFileSystemCacheMaxBytes =
            maxCacheSize.toLong() * 1024 * 1024
        configuration.tileFileSystemCacheTrimBytes = configuration.tileFileSystemCacheMaxBytes * 9 / 10

        // Persist the effective osmdroid settings so a later load() won't re-enable SQLite
        sharedPreferences.edit(commit = true) {
            putString("osmdroid.basePath", basePath.absolutePath)
            putString("osmdroid.cachePath", tileCache.absolutePath)
        }
        configuration.save(appContext, sharedPreferences)
        baseMap = sharedPreferences.getInt(PREF_BASE_MAP, BASE_MAP_OTM)
        openTopoMapSource = readOpenTopoMapSource()
        overlay = sharedPreferences.getInt(PREF_OVERLAY, OverlayHelper.OVERLAY_NONE)
        mapRotation = sharedPreferences.getBoolean(SettingsActivity.PREF_ROTATE, false)
        maxZoomLevel = readMaxZoomLevel()
        locationManager =
            hostActivity.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        locationViewModel = ViewModelProvider(hostActivity)[LocationViewModel::class.java]
        gpxViewModel = ViewModelProvider(hostActivity)[GpxViewModel::class.java]
        val nmeaListener = OnNmeaMessageListener { s: String?, _: Long ->
            locationViewModel?.currentNmea?.value = s

        }
        if (hostActivity.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) {
            locationManager?.addNmeaListener(nmeaListener)
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {
        val view = inflater.inflate(R.layout.fragment_map, container, false)
        mapView = view.findViewById(R.id.mapview)
        mapView.setTileProvider(MapCache.provider(requireContext(), mapView.tileProvider.tileSource))
        var cacheRevision = MapCache.revision.value
        cacheRevisionJob = lifecycleScope.launch {
            MapCache.revision.collect { revision ->
                if (revision == cacheRevision) return@collect
                cacheRevision = revision
                MapCache.resetProvider(mapView)
                overlayHelper?.setTilesOverlay(overlay)
                mapView.invalidate()
            }
        }
        return view
    }

    private var cacheRevisionJob: Job? = null
    private var localMapLayer: org.nitri.opentopo.overlay.LocalMapLayer? = null

    fun initializeMapView() {

        if (mapViewInitialized || !::mapView.isInitialized) return

        val hostActivity = activity ?: return

        mapViewInitialized = true

        mapView.overlays.add(MapEventsOverlay(object : MapEventsReceiver {
            override fun singleTapConfirmedHelper(p: GeoPoint): Boolean {
                listener?.onMapTap()
                return true
            }

            override fun longPressHelper(p: GeoPoint): Boolean {
                listener?.onMapLongPress()
                if (sharedPreferences.getBoolean(
                        SettingsActivity.PREF_LONG_PRESS_TO_ADD_MARKER,
                        true
                    )
                ) {
                    val highestSeq = markerViewModel.markers.value?.maxByOrNull { it.seq }?.seq ?: 0
                    val seq = highestSeq + 1
                    val marker = MarkerModel(
                        seq = seq,
                        latitude = p.latitude,
                        longitude = p.longitude,
                        name = getString(R.string.default_marker_name, seq),
                        description = "",
                        color = requireContext().defaultMarkerColor()
                    )
                    markerViewModel.addMarker(marker)
                }
                return true
            }
        }))

        compassOverlay = ClickableCompassOverlay(
            hostActivity, InternalCompassOrientationProvider(hostActivity),
            mapView, this
        )
        locationOverlay = MyLocationNewOverlay(
            GpsMyLocationProvider(hostActivity),
            mapView
        )

        val bmMapLocation =
            Utils.getBitmapFromDrawable(hostActivity, R.drawable.ic_position, 204)

        val bmMapBearing =
            Utils.getBitmapFromDrawable(hostActivity, R.drawable.ic_direction, 204)

        locationOverlay?.apply {
            setPersonIcon(bmMapLocation)
            setPersonAnchor(0.5f, 0.5f)

            setDirectionIcon(bmMapBearing)
            setDirectionAnchor(0.5f, 0.5f)
        }
        val scaleBarMargin = (16 * resources.displayMetrics.density).toInt()

        scaleBarOverlay = ScaleBarOverlay(mapView).apply {
            setAlignRight(true)
            setAlignBottom(false)
            setScaleBarOffset(scaleBarMargin, scaleBarMargin)
            setEnableAdjustLength(true)
            setBackgroundPaint(Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.argb(220, 255, 255, 255)
                style = Paint.Style.FILL
            })
        }

        ViewCompat.setOnApplyWindowInsetsListener(requireView()) { _, insets ->
            val safeInsets = insets.getInsets(WindowInsetsCompat.Type.displayCutout())
            val density = resources.displayMetrics.density
            compassOverlay?.setCompassCenter(
                35f + safeInsets.left / density,
                35f + safeInsets.top / density
            )
            copyrightView?.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                leftMargin = safeInsets.left
                topMargin = safeInsets.top
                rightMargin = safeInsets.right
                bottomMargin = safeInsets.bottom
            }
            mapView.zoomController.display.setAdditionalPixelMargins(
                safeInsets.left.toFloat(), safeInsets.top.toFloat(),
                safeInsets.right.toFloat(), safeInsets.bottom.toFloat()
            )

            scaleBarOverlay?.setScaleBarOffset(
                safeInsets.right + scaleBarMargin,
                safeInsets.top + scaleBarMargin
            )

            mapView.invalidate()
            WindowInsetsCompat.CONSUMED
        }

        ViewCompat.requestApplyInsets(requireActivity().window.decorView)

        rotationGestureOverlay = RotationGestureOverlay(mapView)
        rotationGestureOverlay?.isEnabled = true
        gestureOverlay = GestureOverlay(object : GestureCallback {
            override fun onUserMapInteraction() {
                this@MapFragment.onUserMapInteraction()
            }
        })
        mapView.overlays.add(gestureOverlay)
        mapView.maxZoomLevel = maxZoomLevel
        mapView.isTilesScaledToDpi = true
        showZoomControls(listener?.isFullscreen?.not() ?: true)
        mapView.setMultiTouchControls(true)
        mapView.isFlingEnabled = true
        mapView.overlays.add(locationOverlay)
        mapView.overlays.add(compassOverlay)
        mapView.overlays.add(scaleBarOverlay)
        mapView.addMapListener(object : MapListener {
            override fun onScroll(event: ScrollEvent) = false
            override fun onZoom(event: ZoomEvent): Boolean {
                if (event.zoomLevel != firstFixZoom) awaitingFirstFix = false
                return false
            }
        })
        mapView.addMapListener(DelayedMapListener(dragListener))
        mapView.setOnTouchListener { _, event ->
            if (event.actionMasked == android.view.MotionEvent.ACTION_DOWN) onUserMapInteraction()
            false
        }
        copyrightView = view?.findViewById(R.id.copyrightView)
        setBaseMap()
        locationOverlay?.enableMyLocation()
        locationOverlay?.disableFollowLocation()
        locationOverlay?.isOptionsMenuEnabled = true
        compassOverlay?.enableCompass()
        mapView.visibility = View.VISIBLE
        overlayHelper = OverlayHelper(hostActivity, mapView, parentFragmentManager)
        localMapLayer = org.nitri.opentopo.overlay.LocalMapLayer(
            mapView, { readMaxZoomLevel() }, { setCopyrightNotice() },
            { disableFollow(); awaitingFirstFix = false; explicitViewport = true }
        ).also { it.refresh() }
        setTilesOverlay()
    }



    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        parentFragmentManager.setFragmentResultListener(
            MarkerEditorDialog.RESULT_REQUEST_KEY,
            viewLifecycleOwner
        ) { _, result ->
            val markerId = result.getInt(MarkerEditorDialog.RESULT_MARKER_ID)
            when (result.getString(MarkerEditorDialog.RESULT_ACTION)) {
                MarkerEditorDialog.RESULT_ACTION_UPDATE -> {
                    val currentMarker = markerViewModel.markers.value
                        ?.firstOrNull { it.id == markerId }
                        ?: return@setFragmentResultListener

                    val updated = currentMarker.copy(
                        name = result.getString(MarkerEditorDialog.RESULT_NAME).orEmpty(),
                        description = result.getString(MarkerEditorDialog.RESULT_DESCRIPTION).orEmpty(),
                        color = result.getInt(MarkerEditorDialog.RESULT_COLOR, currentMarker.color)
                    )
                    markerViewModel.updateMarker(updated)
                }

                MarkerEditorDialog.RESULT_ACTION_DELETE -> {
                    markerViewModel.removeMarker(markerId)
                }
            }
        }

        viewLifecycleOwner.lifecycleScope.launch {
            if (!mapViewInitialized) {
                initializeMapView()
                initializeMapState(savedInstanceState)
            }
        }
    }

    private fun initializeMapState(savedInstanceState: Bundle?) {
        val hostActivity = activity
        val hasFineLocationPermission =
            hostActivity?.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val hasCoarseLocationPermission =
            hostActivity?.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (hasFineLocationPermission || hasCoarseLocationPermission) {
            locationViewModel?.let { viewModel ->
                if (viewModel.currentLocation.value == null) {
                    val lastKnownLocation =
                        locationManager?.getLastKnownLocation(LocationManager.GPS_PROVIDER)
                            ?: locationManager?.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)
                            ?: locationManager?.getLastKnownLocation(LocationManager.PASSIVE_PROVIDER)
                    viewModel.currentLocation.value = lastKnownLocation
                }
            }
        }
        val restored = savedInstanceState?.let {
            MapViewport.restore(
                if (it.containsKey(STATE_LATITUDE)) it.getDouble(STATE_LATITUDE) else null,
                if (it.containsKey(STATE_LONGITUDE)) it.getDouble(STATE_LONGITUDE) else null,
                it.getDouble(STATE_ZOOM, DEFAULT_ZOOM)
            )
        } ?: mapCenterState?.let { MapViewport(it.latitude, it.longitude, zoomState) }
        val persisted = MapViewport.fromPreferences(sharedPreferences.all)
        val known = locationViewModel?.currentLocation?.value?.let {
            MapViewport.restore(it.latitude, it.longitude, DEFAULT_ZOOM)
        }
        val viewport = MapViewport.select(restored, persisted, known)
        firstFixZoom = viewport.clampedZoom(mapView.minZoomLevel, mapView.maxZoomLevel)
        mapView.controller.setZoom(firstFixZoom)
        initialViewport = viewport.copy(zoom = firstFixZoom)
        // Queue the center after zoom so first-layout controller operations preserve it.
        // Also seed the projection for callers reading the viewport before layout.
        val center = GeoPoint(viewport.latitude, viewport.longitude)
        mapView.controller.setCenter(center)
        mapView.setExpectedCenter(center)
        awaitingFirstFix = savedInstanceState?.getBoolean(STATE_PENDING_FIX)
            ?: if (restored != null) awaitingFirstFix
            else if (persisted != null) sharedPreferences.getBoolean(STATE_PENDING_FIX, false)
            else known == null
        explicitViewport = false

        // Consume navigation arguments once; recreation should restore the viewed viewport.
        arguments?.let {
            val destination = MapViewport.restore(
                if (it.containsKey(PARAM_LATITUDE)) it.getDouble(PARAM_LATITUDE) else null,
                if (it.containsKey(PARAM_LONGITUDE)) it.getDouble(PARAM_LONGITUDE) else null,
                DEFAULT_ZOOM
            )
            if (destination != null && savedInstanceState == null && mapCenterState == null) {
                animateToLatLon(destination.latitude, destination.longitude)
            }
            it.remove(PARAM_LATITUDE)
            it.remove(PARAM_LONGITUDE)
        }
        listener?.setGpx()
        listener?.setKml()
        if (!explicitViewport && sharedPreferences.getBoolean(PREF_FOLLOW, false)) enableFollow()

        setKeepScreenOn(sharedPreferences.getBoolean(PREF_KEEP_SCREEN_ON, false))

        markerViewModel.markers.observe(viewLifecycleOwner) { markers ->
            overlayHelper?.setMarkers(markers, object : OverlayHelper.MarkerInteractionListener {
                override fun onMarkerMoved(markerModel: MarkerModel) {
                    markerViewModel.updateMarker(markerModel)
                    if (markerModel.routeWaypoint) {
                        calculateRoute()
                    }
                }

                override fun onMarkerClicked(markerModel: MarkerModel) {
                    //NOP
                }

                override fun onMarkerDelete(markerModel: MarkerModel) {
                    markerViewModel.removeMarker(markerModel.id)
                }

                override fun onMarkerUpdate(markerModel: MarkerModel) {
                    markerViewModel.updateMarker(markerModel)
                }

                override fun onMarkerWaypointsChanged() {
                    calculateRoute()
                }
            })
            calculateRoute()
        }
    }

    private fun calculateRoute() {
        val markers = mutableListOf<List<Double>>()
        markerViewModel.markers.value?.forEach { marker ->
            if (marker.routeWaypoint) {
                markers.add(listOf(marker.longitude, marker.latitude))
            }
        }

        if (markers.isEmpty()) {
            clearCalculatedRoute()
            return
        }

        val profile = sharedPreferences.getString(PREF_ORS_PROFILE, "driving-car") ?: "driving-car"

        // Skip if the markers and profile are same as before (current location doesn't trigger recalculation)
        if (gpxDisplayState == GpxDisplayState.CALCULATED &&
            markers == gpxViewModel?.markerCoordinates &&
            profile == gpxViewModel?.orsProfile
        ) {
            Log.d(TAG, "Route markers and profile unchanged. Skipping.")
            return
        }

        val coordinates = mutableListOf<List<Double>>()
        val currentLocation = locationViewModel?.currentLocation?.value
        currentLocation?.let {
            coordinates.add(listOf(it.longitude, it.latitude))
        }
        coordinates.addAll(markers)

        if (coordinates.size < 2) {
            // Insufficient coordinates; nothing to do
            if (gpxDisplayState != GpxDisplayState.LOADED_FROM_FILE) {
                removeGpx()
                listener?.clearGpx()
            }
            return
        }
        val locale = Resources.getSystem().configuration.locales.get(0)
        val language = locale.language.lowercase()
        listener?.getOpenRouteServiceClient()?.let { client ->
            val directions = Directions(client, profile)
            val destinationCount = markers.size
            val startSource = if (currentLocation != null) OrsStartSource.CURRENT_LOCATION else OrsStartSource.MARKER_ONLY
            val startedAt = System.nanoTime() / 1_000_000
            val analytics = AnalyticsProvider.get(requireContext())
            directions.getRouteGpx(coordinates, language, object : Directions.RouteGpxResult {
                override fun onSuccess(gpx: String) {
                    Log.d(TAG, "ORS route GPX received (${gpx.length} chars)")
                    trackRouteResult(OrsOutcome.SUCCESS)
                    gpxViewModel?.markerCoordinates = markers
                    gpxViewModel?.orsProfile = profile

                    if (gpxDisplayState == GpxDisplayState.LOADED_FROM_FILE) {
                        showGpxDialog(
                            action = GPX_DISCARD_ACTION_REPLACE_CALCULATED,
                            replacementGpx = gpx
                        )
                    } else {
                        removeGpx()
                        listener?.parseCalculatedGpx(gpx)
                    }
                }

                override fun onEmpty() {
                    trackRouteResult(OrsOutcome.EMPTY)
                    context?.let { ctx ->
                        Toast.makeText(
                            ctx,
                            R.string.unable_to_calculate_route,
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }

                override fun onError(category: org.nitri.opentopo.analytics.OrsErrorCategory) {
                    trackRouteResult(OrsOutcome.ERROR, category)
                    context?.let { Toast.makeText(it, R.string.unable_to_calculate_route, Toast.LENGTH_LONG).show() }
                }

                private fun trackRouteResult(outcome: OrsOutcome, category: org.nitri.opentopo.analytics.OrsErrorCategory? = null) {
                    analytics.trackOrsRouteResult(outcome, profile, destinationCount,
                        startSource, durationBucket(System.nanoTime() / 1_000_000 - startedAt), category)
                }
            }
            )
        }
    }

    private fun clearCalculatedRoute() {
        if (gpxDisplayState != GpxDisplayState.CALCULATED) {
            return
        }

        removeGpx()
        listener?.clearGpx()
    }

    private fun animateToLatLon(lat: Double, lon: Double) {
        awaitingFirstFix = false
        explicitViewport = true
        disableFollow()
        initialViewport = MapViewport(lat, lon, mapView.zoomLevelDouble)
        if (mapView.isLayoutOccurred) mapView.controller.animateTo(GeoPoint(lat, lon))
        else mapView.setExpectedCenter(GeoPoint(lat, lon))
    }

    private fun setBaseMap() {
        when (baseMap) {
            BASE_MAP_OTM -> mapView.setTileSource(resolveOpenTopoMapTileSource())
            BASE_MAP_OSM -> mapView.setTileSource(TileSourceFactory.MAPNIK)
            BASE_MAP_OHM -> mapView.setTileSource(XYTileSource(
                "OpenHikingMap",
                1,
                17,
                256,
                ".png",
                arrayOf("https://tile.openmaps.fr/openhikingmap/"),
                getString(R.string.open_hiking_map_copyright)
            ))
            BASE_MAP_FREEMAP_SK -> mapView.setTileSource(XYTileSource(
                "Freemap.sk",
                1,
                17,
                256,
                ".png",
                arrayOf("https://outdoor.tiles.freemap.sk/"),
                getString(R.string.freemap_sk_copyright)
            ))
        }
        mapView.invalidate()

        setCopyrightNotice()
    }

    private fun resolveOpenTopoMapTileSource(): ITileSource {
        return when (openTopoMapSource) {
            OTM_SOURCE_OTM -> XYTileSource(
                "OpenTopoMap",
                0,
                17,
                256,
                ".png",
                arrayOf("https://a.tile.opentopomap.org/", "https://b.tile.opentopomap.org/", "https://c.tile.opentopomap.org/"),
                "Kartendaten: \u00a9 OpenStreetMap-Mitwirkende, SRTM | Kartendarstellung: \u00a9 OpenTopoMap (CC-BY-SA)"
            )

            OTM_SOURCE_R -> XYTileSource(
                "OpenTopoMap-R",
                1,
                17,
                256,
                ".png",
                arrayOf("https://tile.openmaps.fr/opentopomap/"),
                getString(R.string.open_topo_map_r_copyright)
            )

            OTM_SOURCE_TOP_O_MAP -> XYTileSource(
                "Top-O-Map-HD",
                0,
                18,
                256,
                ".png",
                arrayOf("https://tile.top-o-map.com/tom2x/"),
                getString(R.string.top_o_map_copyright)
            )

            else -> XYTileSource(
                "OpenTopoMap",
                0,
                17,
                256,
                ".png",
                arrayOf("https://a.tile.opentopomap.org/", "https://b.tile.opentopomap.org/", "https://c.tile.opentopomap.org/"),
                "Kartendaten: \u00a9 OpenStreetMap-Mitwirkende, SRTM | Kartendarstellung: \u00a9 OpenTopoMap (CC-BY-SA)"
            )
        }
    }

    private fun setTilesOverlay() {
        overlayHelper?.setTilesOverlay(overlay)
        setCopyrightNotice()
    }

    private fun setCopyrightNotice() {
        val copyrightStringBuilder = StringBuilder()
        val mapCopyrightNotice = mapView.tileProvider.tileSource.copyrightNotice
        if (!TextUtils.isEmpty(mapCopyrightNotice)) {
            copyrightStringBuilder.append(mapCopyrightNotice)
        }
        overlayHelper?.let {
            val overlayCopyRightNotice = it.copyrightNotice
            if (!TextUtils.isEmpty(overlayCopyRightNotice)) {
                if (copyrightStringBuilder.isNotEmpty()) {
                    copyrightStringBuilder.append(", ")
                }
                copyrightStringBuilder.append(overlayCopyRightNotice)
            }
        }
        localMapLayer?.attribution?.let {
            if (copyrightStringBuilder.isNotEmpty()) copyrightStringBuilder.append(", ")
            copyrightStringBuilder.append(it)
        }
        val copyRightNotice = copyrightStringBuilder.toString()
        if (!TextUtils.isEmpty(copyRightNotice)) {
            copyrightView?.text = copyRightNotice
            copyrightView?.visibility = View.VISIBLE
        } else {
            copyrightView?.visibility = View.GONE
        }
    }

    private fun enableFollow() {
        followEnabled = true
        activity?.let { (it as AppCompatActivity).supportInvalidateOptionsMenu() }
        locationOverlay?.enableFollowLocation()
        locationOverlay?.enableAutoStop = true
        mapHandler.removeCallbacks(centerMapRunnable)
        mapHandler.post(centerMapRunnable)
        sharedPreferences.edit { putBoolean(PREF_FOLLOW, true) }
    }

    private fun disableFollow() {
        awaitingFirstFix = false
        followEnabled = false
        activity?.let { (it as AppCompatActivity).supportInvalidateOptionsMenu() }
        locationOverlay?.disableFollowLocation()
        mapHandler.removeCallbacksAndMessages(null)
        sharedPreferences.edit { putBoolean(PREF_FOLLOW, false) }
    }

    private fun saveMapCenterPrefs() {
        if (!mapViewInitialized) return
        val viewport = viewportForSaving() ?: return
        val center = GeoPoint(viewport.latitude, viewport.longitude)
        mapCenterState = GeoPoint(center.latitude, center.longitude)
        zoomState = viewport.zoom
        sharedPreferences.edit {
            putBoolean(STATE_PENDING_FIX, awaitingFirstFix)
            putFloat(PREF_LATITUDE, center.latitude.toFloat())
            putFloat(PREF_LONGITUDE, center.longitude.toFloat())
            putFloat(PREF_ZOOM, zoomState.toFloat())
        }
    }

    private fun viewportForSaving(): MapViewport? {
        val initialized = initialViewport ?: return null
        if (!mapView.isLayoutOccurred) return initialized
        return MapViewport.restore(mapView.mapCenter.latitude, mapView.mapCenter.longitude,
            mapView.zoomLevelDouble)
    }

    @SuppressLint("MissingPermission")
    override fun onResume() {
        super.onResume()
        if (!::mapView.isInitialized) return
        // val basePath = Configuration.getInstance().osmdroidBasePath
        val cache = Configuration.getInstance().osmdroidTileCache
        Log.d(TAG, "Cache: " + cache.absolutePath)
        val preferredBaseMap = sharedPreferences.getInt(PREF_BASE_MAP, BASE_MAP_OTM)
        val preferredOpenTopoMapSource = readOpenTopoMapSource()
        if (preferredBaseMap != baseMap || preferredOpenTopoMapSource != openTopoMapSource) {
            baseMap = preferredBaseMap
            openTopoMapSource = preferredOpenTopoMapSource
            setBaseMap()
        }
        syncMapRotationPreference()
        overlayHelper?.updateMarkerLabelVisibility(sharedPreferences.getBoolean(SettingsActivity.PREF_SHOW_MARKER_LABELS, false))
        overlayHelper?.updateMarkerMinimumLabelZoom(requireContext().markerLabelMinimumZoom())
        overlayHelper?.updateGpxTrackColor(requireContext().defaultGpxTrackColor())
        if (!sharedPreferences.getBoolean(PREF_KML_ENABLED, true)) {
            clearKml()
            listener?.clearKml()
        }
        if (followEnabled) {
            locationOverlay?.enableFollowLocation()
            mapHandler.removeCallbacks(centerMapRunnable)
            mapHandler.post(centerMapRunnable)
        }
        locationOverlay?.enableMyLocation()
        compassOverlay?.enableCompass()
        scaleBarOverlay?.enableScaleBar()
        mapView.invalidate()
        localMapLayer?.resume()
        restartLocationUpdates()
    }

    @SuppressLint("MissingPermission")
    fun restartLocationUpdates() {
        val host = activity ?: return
        if (!isResumed || !mapViewInitialized) return
        if (host.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED &&
            host.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) return
        locationOverlay?.enableMyLocation()
        locationManager?.let {
            try {
                it.requestLocationUpdates(
                    LocationManager.GPS_PROVIDER,
                    0L,
                    0f,
                    this
                )
            } catch (ex: Exception) {
                ex.printStackTrace()
            }
            try {
                it.requestLocationUpdates(
                    LocationManager.NETWORK_PROVIDER,
                    0L,
                    0f,
                    this
                )
            } catch (ex: Exception) {
                ex.printStackTrace()
            }
        }
    }

    override fun onPause() {
        localMapLayer?.pause()
        if (::mapView.isInitialized) {
            saveMapCenterPrefs()
        }
        try {
            locationManager?.removeUpdates(this)
        } catch (ex: Exception) {
            ex.printStackTrace()
        }
        stopOrientationSensor()
        if (::mapHandler.isInitialized) {
            mapHandler.removeCallbacks(centerMapRunnable)
        }
        compassOverlay?.disableCompass()
        locationOverlay?.disableFollowLocation()
        locationOverlay?.disableMyLocation()
        scaleBarOverlay?.disableScaleBar()
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        Log.d(TAG, "onSaveInstanceState()")
        viewportForSaving()?.let { viewport ->
            outState.putBoolean(STATE_PENDING_FIX, awaitingFirstFix)
            mapCenterState = GeoPoint(viewport.latitude, viewport.longitude)
            mapCenterState?.let {
                outState.putDouble(STATE_LATITUDE, it.latitude)
                outState.putDouble(STATE_LONGITUDE, it.longitude)
                Log.d(
                    TAG,
                    String.format(
                        "Saving center state: %f, %f",
                        it.latitude,
                        it.longitude
                    )
                )
            }
            zoomState = viewport.zoom
            outState.putDouble(STATE_ZOOM, zoomState)
        }
        super.onSaveInstanceState(outState)
    }

    override fun onStop() {
        saveMapCenterPrefs()
        super.onStop()
    }

    fun setGpx(gpx: Gpx?, displayState: GpxDisplayState, zoom: Boolean) {
        gpx?.let {
            overlayHelper?.setGpx(it)
            gpxDisplayState = displayState
            if (activity != null) (activity as AppCompatActivity).supportInvalidateOptionsMenu()
            if (zoom) {
                disableFollow()
                zoomToBounds(Utils.area(it))
            }
        }
    }

    fun setKml(document: KmlDocument, zoom: Boolean) {
        kmlDocument = document
        overlayHelper?.setKml(document)
        if (activity != null) (activity as AppCompatActivity).supportInvalidateOptionsMenu()
        if (zoom) {
            document.mKmlRoot.boundingBox?.let {
                disableFollow()
                zoomToBounds(it)
            }
        }
    }

    private fun clearKml() {
        kmlDocument = null
        overlayHelper?.clearKml()
        if (activity != null) (activity as AppCompatActivity).supportInvalidateOptionsMenu()
    }

    private fun removeGpx() {
        overlayHelper?.let {
            it.clearGpx()
            gpxDisplayState = GpxDisplayState.IDLE
            if (activity != null) (activity as AppCompatActivity).supportInvalidateOptionsMenu()
        }
    }

    private fun showGpxDialog(
        action: String,
        replacementGpx: String? = null
    ) {
        val result = bundleOf(GPX_DISCARD_ACTION_KEY to action)
        replacementGpx?.let { result.putString(GPX_REPLACEMENT_KEY, it) }

        ConfirmationDialogFragment.newInstance(
            titleRes = R.string.gpx,
            messageRes = R.string.discard_current_gpx,
            iconRes = R.drawable.ic_alert,
            confirmButtonRes = android.R.string.ok,
            dismissButtonRes = android.R.string.cancel,
            requestKey = GPX_DISCARD_REQUEST_KEY,
            result = result
        ).show(childFragmentManager, GPX_DISCARD_DIALOG_TAG)
    }

    private fun zoomToBounds(box: BoundingBox) {
        awaitingFirstFix = false
        explicitViewport = true
        mapView.post {
            if (mapView.height > 0) {
                mapView.zoomToBoundingBox(box, true, 64)
            } else {
                mapView.viewTreeObserver.addOnGlobalLayoutListener(object :
                    OnGlobalLayoutListener {
                    override fun onGlobalLayout() {
                        mapView.zoomToBoundingBox(box, true, 64)
                        mapView.viewTreeObserver.removeOnGlobalLayoutListener(this)
                    }
                })
            }
        }
    }

    fun setNearbyPlace() {
        val nearbyPlace = listener?.selectedNearbyPlace
        nearbyPlace?.let { showNearbyPlace(it) }
    }

    private fun showNearbyPlace(nearbyPlace: NearbyItem?) {
        if (nearbyPlace == null) {
            return
        }

        val existingMarker = markerViewModel.markers.value?.any {
            it.nearbyId == nearbyPlace.id
        } ?: false

        if (!existingMarker) {
            val highestSeq = markerViewModel.markers.value?.maxByOrNull { it.seq }?.seq ?: 0
            val seq = highestSeq + 1
            val marker = MarkerModel(
                seq = seq,
                latitude = nearbyPlace.lat,
                longitude = nearbyPlace.lon,
                name = nearbyPlace.title ?: "Marker $seq",
                description = nearbyPlace.description ?: "",
                nearbyId = nearbyPlace.id,
                color = requireContext().defaultMarkerColor()
            )
            markerViewModel.addMarker(marker)
        }

        if (nearbyPlace.id != lastNearbyAnimateToId) {
            disableFollow()
            animateToLatLon(nearbyPlace.lat, nearbyPlace.lon)
            lastNearbyAnimateToId = nearbyPlace.id
        }
    }

    fun showZoomControls(show: Boolean) {
        if (!::mapView.isInitialized) return
        if (show) {
            mapView.zoomController.setVisibility(CustomZoomButtonsController.Visibility.SHOW_AND_FADEOUT)
        } else {
            mapView.zoomController.setVisibility(CustomZoomButtonsController.Visibility.NEVER)
        }
    }

    override fun onCreateOptionsMenu(menu: Menu, inflater: MenuInflater) {
        super.onCreateOptionsMenu(menu, inflater)
        listener?.let {
            it.setUpNavigation(false)
            inflater.inflate(R.menu.menu_main, menu)
        }
    }

    override fun onPrepareOptionsMenu(menu: Menu) {
        if (followEnabled) {
            menu.findItem(R.id.action_follow).isVisible = false
            menu.findItem(R.id.action_no_follow).isVisible = true
        } else {
            menu.findItem(R.id.action_follow).isVisible = true
            menu.findItem(R.id.action_no_follow).isVisible = false
        }

        val gpxVisible = gpxDisplayState != GpxDisplayState.IDLE
        menu.findItem(R.id.action_gpx_details).isVisible = gpxVisible
        menu.findItem(R.id.action_gpx_zoom).isVisible = gpxVisible
        menu.findItem(R.id.action_gpx_remove).isVisible = gpxVisible

        val kmlEnabled = sharedPreferences.getBoolean(PREF_KML_ENABLED, true)
        menu.findItem(R.id.action_kml).isVisible = kmlEnabled
        val kmlVisible = kmlEnabled && overlayHelper?.hasKml() == true && kmlDocument != null
        menu.findItem(R.id.action_kml_zoom).isVisible = kmlVisible
        menu.findItem(R.id.action_kml_remove).isVisible = kmlVisible

        val orsApiKey = sharedPreferences.getString(PREF_ORS_API_KEY, null)?.trim()
        menu.findItem(R.id.action_search)?.isVisible = !orsApiKey.isNullOrEmpty()

        listener?.let {
            menu.findItem(R.id.action_privacy_settings).isVisible = it.isPrivacyOptionsRequired()
        }
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        val itemId = item.itemId
        when (itemId) {
            R.id.action_search -> {
                val orsApiKey = sharedPreferences.getString(PREF_ORS_API_KEY, null)?.trim()
                val orsClient = (activity as? OnFragmentInteractionListener)?.getOpenRouteServiceClient()
                if (orsApiKey.isNullOrEmpty() || orsClient == null) {
                    Toast.makeText(activity, R.string.ors_key_prompt, Toast.LENGTH_SHORT).show()
                } else {
                    showPlaceSearchDialog()
                }
                return true
            }
            R.id.action_gpx -> {
                if (gpxDisplayState != GpxDisplayState.IDLE) {
                    showGpxDialog(GPX_DISCARD_ACTION_SELECT_NEW)
                } else {
                    listener?.selectGpx()
                }
                return true
            }
            R.id.action_location -> {
                awaitingFirstFix = false
                locationViewModel?.currentLocation?.value?.let { location ->
                    mapView.controller.animateTo(GeoPoint(location))
                }
                return true
            }
            R.id.action_kml -> {
                listener?.selectKml()
                return true
            }
            R.id.action_follow -> {
                enableFollow()
                Toast.makeText(activity, R.string.follow_enabled, Toast.LENGTH_SHORT).show()
                return true
            }
            R.id.action_no_follow -> {
                disableFollow()
                Toast.makeText(activity, R.string.follow_disabled, Toast.LENGTH_SHORT).show()
                return true
            }
            R.id.action_gpx_details -> {
                listener?.addGpxDetailFragment()
                return true
            }
            R.id.action_location_details -> {
                activity?.supportFragmentManager?.let { fragmentManager ->
                    val locationDetailFragment = LocationDetailFragment()
                    locationDetailFragment.show(fragmentManager, "location_detail")
                }
                return true
            }
            R.id.action_nearby -> {
                listener?.let { listener ->
                    listener.clearSelectedNearbyPlace()
                    val nearbyCenter =
                        locationViewModel?.currentLocation?.value?.let { location ->
                            GeoPoint(location)
                        } ?: mapView.mapCenter as GeoPoint
                    nearbyCenter.let { center ->
                        listener.addNearbyFragment(center)
                    }
                }
                return true
            }
            R.id.action_markers -> {
                startActivity(Intent(requireActivity(), MarkerListActivity::class.java))
                return true
            }
            R.id.action_gpx_zoom -> {
                disableFollow()
                listener?.let { zoomToBounds(Utils.area(it.getGpx())) }
                return true
            }
            R.id.action_gpx_remove -> {
                showGpxDialog(GPX_DISCARD_ACTION_REMOVE)
                return true
            }
            R.id.action_kml_zoom -> {
                kmlDocument?.mKmlRoot?.getBoundingBox()?.let {
                    disableFollow()
                    zoomToBounds(it)
                }
                return true
            }
            R.id.action_kml_remove -> {
                clearKml()
                listener?.clearKml()
                return true
            }
            R.id.action_layers -> {
                activity?.let {
                    val anchorView = it.findViewById<View>(R.id.popupAnchorView)
                    val popup = PopupMenu(activity, anchorView)
                    val inflater = popup.menuInflater
                    inflater.inflate(R.menu.menu_tile_sources, popup.menu)
                    val openTopoMapItem = popup.menu.findItem(R.id.otm)
                    val openStreetMapItem = popup.menu.findItem(R.id.osm)
                    val openHikingMapItem = popup.menu.findItem(R.id.ohm)
                    val freemapSkItem = popup.menu.findItem(R.id.freemap_sk)
                    val overlayNoneItem = popup.menu.findItem(R.id.none)
                    val overlayHikingItem = popup.menu.findItem(R.id.lonvia_hiking)
                    val overlayCyclingItem = popup.menu.findItem(R.id.lonvia_cycling)
                    when (baseMap) {
                        BASE_MAP_OTM -> openTopoMapItem.isChecked = true
                        BASE_MAP_OSM -> openStreetMapItem.isChecked = true
                        BASE_MAP_OHM -> openHikingMapItem.isChecked = true
                        BASE_MAP_FREEMAP_SK -> freemapSkItem.isChecked = true
                    }
                    when (overlay) {
                        OverlayHelper.OVERLAY_NONE -> overlayNoneItem.isChecked = true
                        OverlayHelper.OVERLAY_HIKING -> overlayHikingItem.isChecked = true
                        OverlayHelper.OVERLAY_CYCLING -> overlayCyclingItem.isChecked = true
                    }
                    popup.setOnMenuItemClickListener(this@MapFragment)
                    popup.show()
                    return true
                }
                return false
            }
            R.id.action_settings -> {
                saveMapCenterPrefs()
                listener?.openSettings()
                return true
            }
            R.id.action_about -> {
                context?.let { AboutDialog.show(it) }
                return true
            }
            R.id.action_privacy_settings -> {
                listener?.showPrivacyOptionsForm()
            }
        }
        return super.onOptionsItemSelected(item)
    }


    /**
     * Popup menu click
     *
     * @param menuItem
     * @return
     */
    override fun onMenuItemClick(menuItem: MenuItem): Boolean {
        if (menuItem.itemId == R.id.local_map) {
            localMapLayer?.controls()
            return true
        }
        if (!menuItem.isChecked) {
            menuItem.isChecked = true
            val itemId = menuItem.itemId
            when (itemId) {
                R.id.otm -> {
                    baseMap = BASE_MAP_OTM
                }
                R.id.osm -> {
                    baseMap = BASE_MAP_OSM
                }
                R.id.ohm -> {
                    baseMap = BASE_MAP_OHM
                }
                R.id.freemap_sk -> {
                    baseMap = BASE_MAP_FREEMAP_SK
                }
                R.id.none -> {
                    overlay = OverlayHelper.OVERLAY_NONE
                }
                R.id.lonvia_hiking -> {
                    overlay = OverlayHelper.OVERLAY_HIKING
                }
                R.id.lonvia_cycling -> {
                    overlay = OverlayHelper.OVERLAY_CYCLING
                }
            }
            sharedPreferences.edit { putInt(PREF_BASE_MAP, baseMap) }
            sharedPreferences.edit { putInt(PREF_OVERLAY, overlay) }
            AnalyticsProvider.get(requireContext()).trackMapLayerSelected(
                baseMap = baseMapAnalyticsName(baseMap),
                overlay = overlayAnalyticsName(overlay)
            )
            setBaseMap()
            setTilesOverlay()
        }
        return true
    }


    private fun baseMapAnalyticsName(baseMap: Int): String {
        return when (baseMap) {
            BASE_MAP_OTM -> "open_topo_map"
            BASE_MAP_OSM -> "open_street_map"
            BASE_MAP_OHM -> "open_hiking_map"
            BASE_MAP_FREEMAP_SK -> "freemap_sk"
            else -> "unknown"
        }
    }

    private fun overlayAnalyticsName(overlay: Int): String {
        return when (overlay) {
            OverlayHelper.OVERLAY_NONE -> "none"
            OverlayHelper.OVERLAY_HIKING -> "hiking"
            OverlayHelper.OVERLAY_CYCLING -> "cycling"
            else -> "unknown"
        }
    }

    override fun onLocationChanged(location: Location) {

        //if (BuildConfig.DEBUG)
        //   Log.d(TAG, "Location: ${location.latitude}, ${location.longitude}, mapRotation: $mapRotation")

        activity?.runOnUiThread {

            if (!isAdded || view == null) return@runOnUiThread
            if (!viewLifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                return@runOnUiThread
            }

            val fix = MapViewport.restore(location.latitude, location.longitude, DEFAULT_ZOOM)
                ?: return@runOnUiThread
            if (awaitingFirstFix && initialViewport != null) {
                awaitingFirstFix = false
                initialViewport = fix.copy(zoom = mapView.zoomLevelDouble)
                mapView.setExpectedCenter(GeoPoint(fix.latitude, fix.longitude))
            }
            syncMapRotationPreference()
            locationViewModel?.currentLocation?.postValue(location)
            if (mapRotation) {
                if (location.hasBearing()) {
                    stopOrientationSensor()
                    MapOrientation.setTargetMapOrientation(mapView, location.bearing)
                } else {
                    // Use device orientation
                    context?.let { ctx ->
                        orientationSensor =
                            orientationSensor ?: OrientationSensor(ctx, mapView)
                    }
                }
            } else {
                stopOrientationSensor()
                MapOrientation.reset(mapView)
            }
        }
    }

    private fun syncMapRotationPreference() {
        mapRotation = sharedPreferences.getBoolean(SettingsActivity.PREF_ROTATE, false)
        if (!mapRotation) {
            stopOrientationSensor()
            MapOrientation.reset(mapView)
        }
    }

    private fun stopOrientationSensor() {
        // Log.d(TAG, "stopOrientationSensor()")
        orientationSensor?.stop()
        orientationSensor = null
    }

    @Deprecated("Deprecated in Java")
    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {
    }

    override fun onProviderEnabled(s: String) {}

    override fun onProviderDisabled(s: String) {}

    override fun onAttach(context: Context) {
        super.onAttach(context)
        if (context is OnFragmentInteractionListener) {
            listener = context
        } else {
            throw RuntimeException(
                (context.toString()
                        + " must implement OnFragmentInteractionListener")
            )
        }
    }

    override fun onDetach() {
        super.onDetach()
        listener = null
    }

    override fun onDestroyView() {
        initialViewport = null
        cacheRevisionJob?.cancel()
        localMapLayer?.destroy()
        localMapLayer = null
        mapView.tileProvider.detach()
        super.onDestroyView()
        mapViewInitialized = false
    }

    override fun onDestroy() {
        super.onDestroy()
        locationManager = null
        locationOverlay = null
        compassOverlay = null
        scaleBarOverlay = null
        rotationGestureOverlay = null
        gestureOverlay = null
        overlayHelper?.apply { destroy() }
    }

    override fun onUserMapInteraction() {
        awaitingFirstFix = false
        resumeFollowAfterInteraction()
    }

    private fun resumeFollowAfterInteraction() {
        if (followEnabled && ::mapHandler.isInitialized) {
            // follow disabled by gesture -> re-enable with delay
            mapHandler.removeCallbacksAndMessages(null)
            mapHandler.postDelayed(enableFollowRunnable, 5000)
        }
    }

    override fun onCompassClicked() {
        if (!sharedPreferences.getBoolean(SettingsActivity.PREF_TAP_COMPASS_TO_ROTATE, false)) {
            return
        }
        mapRotation = !mapRotation
        //Log.d(TAG, "map rotation set to $mapRotation")
        sharedPreferences.edit { putBoolean(SettingsActivity.PREF_ROTATE, mapRotation) }
        val fragmentContext = context
        if (mapRotation) {
            val lastLocation = locationViewModel?.currentLocation?.value
            if (lastLocation?.hasBearing() == true) {
                stopOrientationSensor()
                MapOrientation.setTargetMapOrientation(mapView, lastLocation.bearing)
            } else {
                fragmentContext?.let { ctx ->
                    orientationSensor = orientationSensor ?: OrientationSensor(ctx, mapView)
                }
            }
            fragmentContext?.let { ctx ->
                Toast.makeText(ctx, R.string.rotation_on, Toast.LENGTH_SHORT).show()
            }
        } else {
            stopOrientationSensor()
            MapOrientation.reset(mapView)
            fragmentContext?.let { ctx ->
                Toast.makeText(ctx, R.string.rotation_off, Toast.LENGTH_SHORT).show()
            }
        }
    }

    interface OnFragmentInteractionListener {
        /**
         * Start GPX file selection flow
         */
        fun selectGpx()
        fun selectKml()

        /**
         * Request to set a GPX layer, e.g. after a configuration change
         */
        fun setGpx()
        fun setKml()

        /**
         * Retrieve the current GPX
         *
         * @return Gpx
         */
        fun getGpx(): Gpx?

        /**
         * Clear GPX so it won't be restored on config change
         */
        fun clearGpx()
        fun clearKml()

        /**
         * Present GPX details
         */
        fun addGpxDetailFragment()

        /**
         * Present nearby items
         */
        fun addNearbyFragment(nearbyCenterPoint: GeoPoint)

        /**
         * Set up navigation arrow
         */
        fun setUpNavigation(upNavigation: Boolean)

        /**
         * Selected nearby item to show on map
         */
        var selectedNearbyPlace: NearbyItem?

        /**
         * Clear selected nearby place
         */
        fun clearSelectedNearbyPlace()

        /**
         * Single tap map
         */
        fun onMapTap()

        /**
         * Long press on map
         */
        fun onMapLongPress()

        var isFullscreen: Boolean

        /**
         * Need to enable privacy settings or not
         */
        fun isPrivacyOptionsRequired(): Boolean

        /**
         * Consent form
         */
        fun showPrivacyOptionsForm()

        /**
         * Show app settings
         */
        fun openSettings()

        /**
         * Get the ORS client if available
         */
        fun getOpenRouteServiceClient(): OrsClient?

        /**
         * Parse GPX string
         */
        fun parseCalculatedGpx(gpxString: String)

    }

    private fun showPlaceSearchDialog() {
        val fm = parentFragmentManager
        if (fm.findFragmentByTag(PlaceSearchDialogFragment.TAG) != null) {
            return
        }
        val focusLon = mapView.mapCenter.longitude
        val focusLat = mapView.mapCenter.latitude
        val dialog = PlaceSearchDialogFragment.newInstance(focusLon, focusLat)
        dialog.show(fm, PlaceSearchDialogFragment.TAG)
    }

    private fun onPlaceSearchResultSelected(lat: Double, lon: Double, name: String, label: String) {
        val highestSeq = markerViewModel.markers.value?.maxByOrNull { it.seq }?.seq ?: 0
        val seq = highestSeq + 1
        val markerName = name.ifBlank { label.ifBlank { getString(R.string.default_marker_name, seq) } }
        val description = if (label.isNotBlank() && label != markerName) label else ""

        val marker = MarkerModel(
            seq = seq,
            latitude = lat,
            longitude = lon,
            name = markerName,
            description = description,
            nearbyId = 0,
            routeWaypoint = false,
            color = requireContext().defaultMarkerColor()
        )
        markerViewModel.addMarker(marker)

        val targetZoom = maxOf(mapView.zoomLevelDouble, 15.0)
        disableFollow()
        mapView.controller.setZoom(targetZoom)
        mapView.controller.animateTo(GeoPoint(lat, lon))
    }

    companion object {
        private const val GPX_DISCARD_REQUEST_KEY = "gpx_discard_request"
        private const val GPX_DISCARD_DIALOG_TAG = "gpx_discard_dialog"
        private const val GPX_DISCARD_ACTION_KEY = "gpx_discard_action"
        private const val GPX_REPLACEMENT_KEY = "gpx_replacement"
        private const val GPX_DISCARD_ACTION_REPLACE_CALCULATED = "replace_calculated"
        private const val GPX_DISCARD_ACTION_SELECT_NEW = "select_new"
        private const val GPX_DISCARD_ACTION_REMOVE = "remove"
        private const val PARAM_LATITUDE = "latitude"
        private const val PARAM_LONGITUDE = "longitude"
        private const val STATE_LATITUDE = "latitude"
        private const val STATE_LONGITUDE = "longitude"
        private const val STATE_PENDING_FIX = "pending_first_fix"
        private const val STATE_ZOOM = "zoom"
        private const val PREF_BASE_MAP = "base_map"
        private const val PREF_OPEN_TOPO_MAP_SOURCE = "open_topo_map_source"
        private const val PREF_OVERLAY = "overlay"
        private const val PREF_LATITUDE = "latitude"
        private const val PREF_LONGITUDE = "longitude"
        private const val PREF_ZOOM = "zoom"
        private const val PREF_FOLLOW = "follow"
        private const val BASE_MAP_OTM = 1
        private const val BASE_MAP_OSM = 2
        private const val BASE_MAP_OHM = 3
        private const val BASE_MAP_FREEMAP_SK = 4
        private const val OTM_SOURCE_OTM = "opentopomap"
        private const val OTM_SOURCE_R = "opentopomap_r"
        private const val OTM_SOURCE_TOP_O_MAP = "top_o_map"
        private const val DEFAULT_ZOOM = 15.0
        private const val DEFAULT_MAX_ZOOM = 17.0
        private val TAG = MapFragment::class.java.simpleName
        fun newInstance(): MapFragment {
            return MapFragment()
        }

        fun newInstance(lat: Double, lon: Double): MapFragment {
            val mapFragment = MapFragment()
            val arguments = Bundle()
            arguments.putDouble(PARAM_LATITUDE, lat)
            arguments.putDouble(PARAM_LONGITUDE, lon)
            mapFragment.arguments = arguments
            return mapFragment
        }
    }

    private fun readMaxZoomLevel(): Double {
        return sharedPreferences.getString(
            SettingsActivity.PREF_MAX_ZOOM_LEVEL,
            DEFAULT_MAX_ZOOM.toInt().toString()
        )?.toDoubleOrNull() ?: DEFAULT_MAX_ZOOM
    }

    internal fun readOpenTopoMapSource(preferences: SharedPreferences = sharedPreferences): String {
        return preferences.getString(PREF_OPEN_TOPO_MAP_SOURCE, OTM_SOURCE_OTM)
            ?: OTM_SOURCE_OTM
    }

}
