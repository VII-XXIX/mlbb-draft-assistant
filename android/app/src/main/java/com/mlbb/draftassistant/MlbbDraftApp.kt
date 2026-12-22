package com.mlbb.draftassistant

import android.app.Application
import com.mlbb.draftassistant.sync.BundleSyncWorker

class MlbbDraftApp : Application() {
    override fun onCreate() {
        super.onCreate()
        BundleSyncWorker.scheduleDaily(this)
    }
}
