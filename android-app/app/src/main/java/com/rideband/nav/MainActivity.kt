package com.rideband.nav

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.rideband.nav.service.RideMapForegroundService
import com.rideband.nav.ui.RideCockpitScreen
import com.rideband.nav.ui.theme.RideTheme
import org.maplibre.android.MapLibre

class MainActivity : ComponentActivity() {

    private val missingPermissionsState = mutableStateOf<List<String>>(emptyList())

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        missingPermissionsState.value = findMissingPermissions()
    }

    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Edge-to-edge dark cockpit status & navigation bars
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }

        // Initialize MapLibre before rendering Compose UI
        MapLibre.getInstance(applicationContext)

        // Request required GPS, Bluetooth, and Notification permissions cleanly
        val missing = findMissingPermissions()
        missingPermissionsState.value = missing
        if (missing.isNotEmpty()) {
            permissionLauncher.launch(missing.toTypedArray())
        }

        setContent {
            val uiState by RideMapForegroundService.state.collectAsState()
            val missingPerms by missingPermissionsState

            RideTheme {
                RideCockpitScreen(
                    state = uiState,
                    missingPermissions = missingPerms,
                    onRequestPermissions = {
                        val toRequest = findMissingPermissions()
                        missingPermissionsState.value = toRequest
                        if (toRequest.isNotEmpty()) {
                            permissionLauncher.launch(toRequest.toTypedArray())
                        }
                    }
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        missingPermissionsState.value = findMissingPermissions()
    }

    private fun requiredPermissions(): List<String> = buildList {
        add(Manifest.permission.ACCESS_FINE_LOCATION)
        add(Manifest.permission.ACCESS_COARSE_LOCATION)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            add(Manifest.permission.BLUETOOTH_CONNECT)
            add(Manifest.permission.BLUETOOTH_SCAN)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            add(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun findMissingPermissions(): List<String> {
        return requiredPermissions().filter { perm ->
            ContextCompat.checkSelfPermission(this, perm) != PackageManager.PERMISSION_GRANTED
        }
    }
}
