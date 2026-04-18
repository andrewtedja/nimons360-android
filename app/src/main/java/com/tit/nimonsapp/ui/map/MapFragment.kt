package com.tit.nimonsapp.ui.map

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.snackbar.Snackbar
import com.tit.nimonsapp.MainActivity
import com.tit.nimonsapp.R
import com.tit.nimonsapp.data.repository.DeviceLocation
import com.tit.nimonsapp.data.repository.LocationRepository
import com.tit.nimonsapp.ui.common.UserInfoBottomSheet
import com.tit.nimonsapp.ui.map.components.MapMarkerView
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.OnMapReadyCallback
import org.maplibre.android.maps.Style
import org.maplibre.android.plugins.markerview.MarkerView
import org.maplibre.android.plugins.markerview.MarkerViewManager

class MapFragment : Fragment(), OnMapReadyCallback {

    private lateinit var mapView: MapView
    private lateinit var mapLibreMap: MapLibreMap
    private lateinit var markerViewManager: MarkerViewManager

    private lateinit var locationRepository: LocationRepository
    private lateinit var viewModel: MapViewModel

    private val markers = mutableMapOf<Int, MarkerView>()
    private var currentUserMarker: MarkerView? = null
    private var currentUserMarkerView: MapMarkerView? = null

    private var userInfoBottomSheet: UserInfoBottomSheet? = null
    private lateinit var mapSearchEditText: EditText

    private val requestPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        val fineLocation = permissions[Manifest.permission.ACCESS_FINE_LOCATION] ?: false
        if (fineLocation) {
            viewModel.setGpsPermissionGranted(true)
            startLocationUpdates()
        } else {
            viewModel.setGpsPermissionGranted(false)
            showSnackbar("Location permission required - enable to share your position")
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View? {
        MapLibre.getInstance(requireContext())
        val view = inflater.inflate(R.layout.fragment_map, container, false)

        mapSearchEditText = view.findViewById<EditText>(R.id.et_search)
            ?: view.findViewById<View>(R.id.map_search_bar)?.findViewById<EditText>(R.id.et_search)
            ?: EditText(requireContext())

        mapView = view.findViewById(R.id.mapView) ?: MapView(requireContext()).apply {
            val params = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
            layoutParams = params
            (view as FrameLayout).addView(this)
        }

        mapView.onCreate(savedInstanceState)
        mapView.getMapAsync(this)

        return view
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        locationRepository = LocationRepository(requireContext())
        locationRepository.initialize()

        val factory = MapViewModelFactory(requireActivity().application, MainActivity.webSocketRepository)
        viewModel = ViewModelProvider(this, factory)[MapViewModel::class.java]

        observeViewModel()
        setupSearchBar()

        viewModel.loadCurrentUserProfile()

        requestLocationPermission()

        // Periodically remove users who stopped sending updates
        viewLifecycleOwner.lifecycleScope.launch {
            while (true) {
                delay(5000)
                viewModel.removeOfflineUsers()
            }
        }
    }

    override fun onMapReady(map: MapLibreMap) {
        mapLibreMap = map
        markerViewManager = MarkerViewManager(mapView, map)

        map.setStyle(
            Style.Builder().fromUri("https://tiles.basemaps.cartocdn.com/gl/voyager-gl-style/style.json")
        )

        map.uiSettings.isLogoEnabled = false
        map.uiSettings.isAttributionEnabled = true

        // Render any users that already arrived before the map was ready
        updateOtherUsersMarkers(viewModel.getFilteredUsers())
    }

    private fun requestLocationPermission() {
        if (ContextCompat.checkSelfPermission(
                requireContext(),
                Manifest.permission.ACCESS_FINE_LOCATION,
            ) == PackageManager.PERMISSION_GRANTED
        ) {
            startLocationUpdates()
        } else {
            requestPermissionLauncher.launch(
                arrayOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION,
                ),
            )
        }
    }

    @SuppressLint("MissingPermission")
    private fun startLocationUpdates() {
        locationRepository.startLocationUpdates()

        viewLifecycleOwner.lifecycleScope.launch {
            locationRepository.currentLocation.collect { location ->
                if (location.latitude != 0.0 || location.longitude != 0.0) {
                    viewModel.updateCurrentLocation(
                        location.latitude,
                        location.longitude,
                        location.rotation,
                        location.batteryLevel,
                        location.isCharging,
                        location.internetStatus,
                    )
                    updateCurrentUserMarker(location)
                }
            }
        }

        viewModel.setGpsPermissionGranted(true)
        viewModel.startObservingWebSocket()
    }

    private fun updateCurrentUserMarker(location: DeviceLocation) {
        if (!::mapLibreMap.isInitialized) return

        val position = LatLng(location.latitude, location.longitude)
        val profile = viewModel.uiState.value.currentUserProfile
        val initial = profile?.fullName?.take(1)?.uppercase() ?: "M"

        if (currentUserMarker == null) {
            currentUserMarkerView = MapMarkerView(requireContext(), MapMarkerView.MarkerType.CURRENT_USER).apply {
                setMarkerData(initial)
                setMarkerRotation(location.rotation.toFloat())
            }

            currentUserMarker = MarkerView(position, currentUserMarkerView!!).apply {
                markerViewManager.addMarker(this)
            }

            currentUserMarkerView?.setOnClickListener { showMyInfoBottomSheet() }

            mapLibreMap.animateCamera(CameraUpdateFactory.newLatLngZoom(position, 15.0))
        } else {
            currentUserMarker?.setLatLng(position)
            currentUserMarkerView?.setMarkerRotation(location.rotation.toFloat())
            currentUserMarkerView?.setMarkerData(initial)
        }
    }

    private fun observeViewModel() {
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.uiState.collect { state ->
                    updateOtherUsersMarkers(viewModel.getFilteredUsers())

                    state.meta.errorMessage?.let { showSnackbar(it) }

                    state.selectedUserId?.let { userId ->
                        state.otherUsers[userId]?.let { showUserInfoBottomSheet(it) }
                        viewModel.selectUser(null)
                    }
                }
            }
        }
    }

    private fun setupSearchBar() {
        mapSearchEditText.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                viewModel.updateSearchQuery(s?.toString() ?: "")
            }
        })
    }

    private fun updateOtherUsersMarkers(users: Map<Int, UserOnMap>) {
        if (!::markerViewManager.isInitialized) return

        val myId = viewModel.uiState.value.currentUserProfile?.id

        // Remove markers for users no longer online
        val toRemove = markers.keys.filter { it !in users }
        toRemove.forEach { userId ->
            markers[userId]?.let { markerViewManager.removeMarker(it) }
            markers.remove(userId)
        }

        users.forEach { (userId, user) ->
            if (userId == myId) return@forEach

            val position = LatLng(user.latitude, user.longitude)

            if (userId in markers) {
                markers[userId]?.setLatLng(position)
            } else {
                val markerView = MapMarkerView(requireContext(), MapMarkerView.MarkerType.OTHER_USER).apply {
                    setMarkerData(
                        user.fullName.take(1).uppercase(),
                        ContextCompat.getColor(requireContext(), R.color.nimons_green),
                    )
                }

                val marker = MarkerView(position, markerView).apply {
                    markerViewManager.addMarker(this)
                }

                markers[userId] = marker
                markerView.setOnClickListener { viewModel.selectUser(userId) }
            }
        }
    }

    private fun showUserInfoBottomSheet(user: UserOnMap) {
        dismissUserInfoBottomSheet()
        userInfoBottomSheet = UserInfoBottomSheet(requireContext()).apply {
            setUser(user)
            setOnDismissListener { userInfoBottomSheet = null }
            show()
        }
    }

    private fun showMyInfoBottomSheet() {
        dismissUserInfoBottomSheet()
        val profile = viewModel.uiState.value.currentUserProfile
        val location = viewModel.uiState.value.currentLocation
        val myUserOnMap = UserOnMap(
            userId = profile?.id ?: 0,
            fullName = profile?.fullName ?: "Me",
            email = profile?.email ?: "",
            latitude = location.latitude,
            longitude = location.longitude,
            rotation = location.rotation,
            batteryLevel = location.batteryLevel,
            isCharging = location.isCharging,
            internetStatus = location.internetStatus,
            lastUpdateTimestamp = System.currentTimeMillis(),
        )
        userInfoBottomSheet = UserInfoBottomSheet(requireContext()).apply {
            setUser(myUserOnMap)
            setOnDismissListener { userInfoBottomSheet = null }
            show()
        }
    }

    private fun dismissUserInfoBottomSheet() {
        userInfoBottomSheet?.dismiss()
        userInfoBottomSheet = null
    }

    private fun showSnackbar(message: String) {
        view?.let { Snackbar.make(it, message, Snackbar.LENGTH_LONG).show() }
    }

    override fun onStart() {
        super.onStart()
        mapView.onStart()
    }

    override fun onResume() {
        super.onResume()
        mapView.onResume()
    }

    override fun onPause() {
        super.onPause()
        mapView.onPause()
    }

    override fun onStop() {
        super.onStop()
        mapView.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        mapView.onSaveInstanceState(outState)
    }

    override fun onLowMemory() {
        super.onLowMemory()
        mapView.onLowMemory()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        locationRepository.stopLocationUpdates()
        dismissUserInfoBottomSheet()
        mapView.onDestroy()
    }
}
