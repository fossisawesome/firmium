package com.fossisawesome.firmium.wear

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import com.fossisawesome.firmium.wear.ui.WearNavGraph

class MainActivity : ComponentActivity() {

    private lateinit var client: WearPlaybackClient
    private lateinit var authClient: WearAuthClient
    private lateinit var settingsClient: WearSettingsClient

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val app = application as FirmiumWearApplication
        client = WearPlaybackClient(applicationContext)
        authClient = WearAuthClient(applicationContext, app.secureStorage, app.authManager)
        settingsClient = WearSettingsClient(applicationContext, app.watchPreferences)

        setContent {
            FirmiumWearTheme {
                WearNavGraph(client)
            }
        }
    }

    // Only listen while the watch UI is visible — this is a foreground remote, not a service.
    override fun onStart() {
        super.onStart()
        client.start()
        authClient.start()
        settingsClient.start()
    }

    override fun onStop() {
        client.stop()
        authClient.stop()
        settingsClient.stop()
        super.onStop()
    }
}
