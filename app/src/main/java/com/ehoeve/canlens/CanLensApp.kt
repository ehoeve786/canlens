package com.ehoeve.canlens

import android.app.Application

/**
 * Holds the one [AppModel] for the whole process, not for the screen: a live stream started by another app
 * ([RemoteControlReceiver]) needs it with no screen open, and the screen then shows that same stream. The model lives
 * until the process ends; leaving the screen no longer stops a stream (its notification's Stop does, as before).
 */
class CanLensApp : Application() {
    private val made = lazy { AppModel(this) }
    val model: AppModel get() = made.value

    /** Whether [model] exists yet, without making it. */
    val hasModel: Boolean get() = made.isInitialized()
}
