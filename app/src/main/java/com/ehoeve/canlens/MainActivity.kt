package com.ehoeve.canlens

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge

class MainActivity : ComponentActivity() {
    // the process's model, not the screen's: a stream started by another app is the one shown ([CanLensApp])
    private val model: AppModel get() = (application as CanLensApp).model

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // the app is always dark: light icons on both system bars
        val bars = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        enableEdgeToEdge(bars, bars)
        setContent { App(model) }
    }

    override fun onStart() {
        super.onStart()
        model.tx.away(false)
    }

    /** Leaving the app is when the session is written down (off the main thread): it comes back as it was. */
    override fun onStop() {
        super.onStop()
        model.session.save()
        // not for a rotation: the app is still in view
        if (!isChangingConfigurations) model.tx.away(true)
    }
}
