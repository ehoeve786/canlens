package com.ehoeve.canlens

import android.app.Application
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner

/**
 * Holds the one [AppModel] for the whole process, not for the screen: a live stream started by another app
 * ([RemoteControlReceiver]) needs it with no screen open, and the screen then shows that same stream. The model lives
 * until the process ends; leaving the screen no longer stops a stream (its notification's Stop does, as before).
 */
class CanLensApp : Application(), ViewModelStoreOwner {
    override val viewModelStore = ViewModelStore()

    /** Set before [model] is first made by a remote start: that model doesn't reopen the last session over the stream. */
    @Volatile var remoteStart = false

    private val made = lazy { ViewModelProvider(this, ViewModelProvider.AndroidViewModelFactory.getInstance(this))[AppModel::class.java] }
    val model: AppModel get() = made.value

    /** Whether [model] exists yet, without making it. */
    val hasModel: Boolean get() = made.isInitialized()
}
