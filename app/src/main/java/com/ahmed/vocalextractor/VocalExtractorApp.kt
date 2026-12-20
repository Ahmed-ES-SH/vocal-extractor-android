package com.ahmed.vocalextractor

import android.app.Application
import com.ahmed.vocalextractor.settings.AppSettings
import com.ahmed.vocalextractor.work.Notifications

class VocalExtractorApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Notifications.createChannel(this)
        AppSettings(this).recoverFromCrashedSpeedTest()
    }
}
