package com.ahmed.vocalextractor

import android.app.Application
import com.ahmed.vocalextractor.work.Notifications

class VocalExtractorApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Notifications.createChannel(this)
    }
}
