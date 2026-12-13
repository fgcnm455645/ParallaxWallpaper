package com.example.parallaxwallpaper

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.ui.Modifier
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.parallaxwallpaper.ui.CutoutScreen
import com.example.parallaxwallpaper.ui.PositionScreen
import com.example.parallaxwallpaper.ui.SetupScreen
import com.example.parallaxwallpaper.ui.SetupViewModel
import com.example.parallaxwallpaper.ui.theme.ParallaxWallpaperTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            ParallaxWallpaperTheme(darkTheme = true, dynamicColor = false) {
                val vm: SetupViewModel = viewModel()
                val positioning by vm.positioning.collectAsState()
                val fixing by vm.fixing.collectAsState()
                val settings by vm.settings.collectAsState()
                val path = settings.imagePath
                if (positioning && path != null) {
                    PositionScreen(path, settings.framing, onSave = vm::saveFraming, onCancel = vm::closePositioning)
                } else if (fixing && path != null) {
                    CutoutScreen(path, settings.useNnapi, onClose = vm::closeFixing)
                } else {
                    SetupScreen(
                        modifier = Modifier
                            .fillMaxSize()
                            .statusBarsPadding()
                            .navigationBarsPadding(),
                        vm = vm
                    )
                }
            }
        }
    }
}
