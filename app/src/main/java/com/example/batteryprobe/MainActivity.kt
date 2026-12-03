package com.example.batteryprobe

import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Modifier
import androidx.core.view.WindowCompat
import com.example.batteryprobe.ui.AppScreen
import com.example.batteryprobe.ui.theme.BatteryProbeTheme

class MainActivity : ComponentActivity() {

    private val vm: MainViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        // 固定深色 UI：系统栏透明，图标一律用浅色
        val transparentBars = SystemBarStyle.dark(Color.TRANSPARENT)
        enableEdgeToEdge(
            statusBarStyle = transparentBars,
            navigationBarStyle = transparentBars,
        )
        super.onCreate(savedInstanceState)
        setContent {
            BatteryProbeTheme {
                val insets = WindowCompat.getInsetsController(window, window.decorView)
                SideEffect {
                    insets.isAppearanceLightStatusBars = false
                    insets.isAppearanceLightNavigationBars = false
                }
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background,
                ) {
                    AppScreen(vm)
                }
            }
        }
    }
}
