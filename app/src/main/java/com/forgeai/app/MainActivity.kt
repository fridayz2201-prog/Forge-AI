package com.forgeai.app

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.lifecycle.viewmodel.compose.viewModel
import com.forgeai.app.core.ForgeViewModel
import com.forgeai.app.download.ForgeDownloadService
import com.forgeai.app.ui.navigation.ForgeNavHost
import com.forgeai.app.ui.theme.ForgeTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        handleIncomingShare(intent)
        setContent {
            val vm: ForgeViewModel = viewModel()
            val state by vm.uiState.collectAsState()
            ForgeTheme(darkTheme = state.settings.darkMode) {
                ForgeNavHost(viewModel = vm)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingShare(intent)
    }

    private fun handleIncomingShare(intent: Intent?) {
        if (intent?.action == Intent.ACTION_SEND && intent.type == "text/plain") {
            val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT)
            ForgeDownloadService.handleSharedUrl(this, sharedText)
        }
    }
}
