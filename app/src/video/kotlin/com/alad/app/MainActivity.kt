package com.alad.app

import android.content.Context
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import com.alad.app.core.LocaleHelper
import com.alad.app.presentation.VideoScreen
import com.alad.app.ui.theme.ALADTheme

class MainActivity : ComponentActivity() {

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleHelper.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            ALADTheme {
                VideoScreen()
            }
        }
    }
}
