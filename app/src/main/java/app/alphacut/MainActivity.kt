package app.alphacut

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import app.alphacut.ui.AlphaCutApp
import app.alphacut.ui.AlphaCutTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent {
            AlphaCutTheme { AlphaCutApp() }
        }
    }
}
