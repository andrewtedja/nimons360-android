package com.tit.nimonsapp.ui.map

import android.app.Application
import androidx.lifecycle.viewModelScope
import com.tit.nimonsapp.data.network.WebSocketRepository
import com.tit.nimonsapp.data.network.WebSocketMessageType
import com.tit.nimonsapp.ui.common.AuthenticatedRefreshableViewModel
import com.tit.nimonsapp.ui.common.UiResourceMeta
import com.tit.nimonsapp.data.repository.AuthRepository
import kotlinx.coroutines.launch
import org.json.JSONObject

class MapViewModel(
    private val application: Application,
    private val webSocketRepository: WebSocketRepository,
) : AuthenticatedRefreshableViewModel<MapUiState>(application, MapUiState()) {
    override fun MapUiState.withMeta(meta: UiResourceMeta): MapUiState = copy(meta = meta)
    override fun MapUiState.withRefreshing(isRefreshing: Boolean): MapUiState = copy(isRefreshing = isRefreshing)

    private val authRepository = AuthRepository()

    private var hasGpsPermission = false
    private var isLocationSending = false
    private var isObservingWebSocket = false

    fun setGpsPermissionGranted(granted: Boolean) {
        hasGpsPermission = granted
        if (granted && !isLocationSending) {
            startLocationSending()
        }
    }

    fun loadCurrentUserProfile() {
        executeAuthenticatedLoad(
            isRefresh = false,
            errorMessageFallback = "Failed to load profile",
            loader = { token -> authRepository.getMe(token) },
            onSuccess = { profile -> copy(currentUserProfile = profile) },
        )
    }

    fun updateCurrentLocation(
        latitude: Double,
        longitude: Double,
        rotation: Double,
        batteryLevel: Int,
        isCharging: Boolean,
        internetStatus: String,
    ) {
        updateState {
            copy(
                currentLocation = currentLocation.copy(
                    latitude = latitude,
                    longitude = longitude,
                    rotation = rotation,
                    batteryLevel = batteryLevel,
                    isCharging = isCharging,
                    internetStatus = internetStatus,
                ),
            )
        }
    }

    fun startObservingWebSocket() {
        if (isObservingWebSocket) return
        isObservingWebSocket = true
        viewModelScope.launch {
            webSocketRepository.observeMessages().collect { message ->
                when (message.type) {
                    WebSocketMessageType.CONNECTED -> {
                        updateState { copy(isSocketConnected = true) }
                        startLocationSending()
                    }
                    WebSocketMessageType.MEMBER_PRESENCE_UPDATED -> {
                        handleMemberPresenceUpdated(message.payload)
                    }
                    WebSocketMessageType.DISCONNECTED -> {
                        updateState { copy(isSocketConnected = false) }
                        isLocationSending = false
                    }
                    else -> Unit
                }
            }
        }
    }

    private fun startLocationSending() {
        if (isLocationSending) return
        if (!hasGpsPermission) return
        isLocationSending = true

        viewModelScope.launch {
            while (isLocationSending) {
                val state = uiState.value
                val location = state.currentLocation
                if (location.latitude != 0.0 || location.longitude != 0.0) {
                    val payload = JSONObject().apply {
                        put("name", state.currentUserProfile?.fullName ?: "")
                        put("latitude", location.latitude)
                        put("longitude", location.longitude)
                        put("rotation", location.rotation)
                        put("batteryLevel", location.batteryLevel)
                        put("isCharging", location.isCharging)
                        put("internetStatus", location.internetStatus)
                        put("metadata", JSONObject())
                    }
                    webSocketRepository.sendLocationUpdate(payload)
                }
                kotlinx.coroutines.delay(2000)
            }
        }
    }

    private fun handleMemberPresenceUpdated(payload: JSONObject?) {
        payload ?: return
        try {
            val userId = payload.optInt("userId", -1)
            if (userId == -1) return

            // The server already filters to only send presence of family members.
            // Only skip rendering ourselves — we have a dedicated current-user marker.
            val currentUserId = uiState.value.currentUserProfile?.id
            if (userId == currentUserId) return

            val userOnMap = UserOnMap(
                userId = userId,
                fullName = payload.optString("fullName", "Unknown"),
                email = payload.optString("email", ""),
                latitude = payload.optDouble("latitude", 0.0),
                longitude = payload.optDouble("longitude", 0.0),
                rotation = payload.optDouble("rotation", 0.0),
                batteryLevel = payload.optInt("batteryLevel", 0),
                isCharging = payload.optBoolean("isCharging", false),
                internetStatus = payload.optString("internetStatus", "unknown"),
                lastUpdateTimestamp = System.currentTimeMillis(),
            )

            updateState {
                copy(otherUsers = otherUsers + (userId to userOnMap))
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    fun selectUser(userId: Int?) {
        updateState { copy(selectedUserId = userId) }
    }

    fun removeOfflineUsers() {
        val now = System.currentTimeMillis()
        val offlineTimeout = 15_000L // 15 seconds — generous vs 2-second send interval

        updateState {
            copy(
                otherUsers = otherUsers.filter { (_, user) ->
                    now - user.lastUpdateTimestamp < offlineTimeout
                },
            )
        }
    }

    fun updateSearchQuery(query: String) {
        updateState { copy(searchQuery = query) }
    }

    fun getFilteredUsers(): Map<Int, UserOnMap> {
        val query = uiState.value.searchQuery.trim()
        return if (query.isEmpty()) {
            uiState.value.otherUsers
        } else {
            uiState.value.otherUsers.filter { (_, user) ->
                user.fullName.contains(query, ignoreCase = true) ||
                    user.email.contains(query, ignoreCase = true)
            }
        }
    }

    override fun refresh() {
        loadCurrentUserProfile()
    }

    override fun onCleared() {
        super.onCleared()
        isLocationSending = false
    }
}
