package com.example.audiospatializer

import android.app.Application
import com.example.audiospatializer.data.ConvertedDatabase
import com.example.audiospatializer.data.ConvertedRepository
import com.google.android.material.color.DynamicColors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

class AudioSpatializerApp : Application() {

    val database: ConvertedDatabase by lazy { ConvertedDatabase.getInstance(this) }

    val repository: ConvertedRepository by lazy { ConvertedRepository(database.convertedTrackDao()) }

    val applicationScope: CoroutineScope by lazy {
        CoroutineScope(SupervisorJob() + Dispatchers.Main)
    }

    override fun onCreate() {
        super.onCreate()
        DynamicColors.applyToActivitiesIfAvailable(this)
    }
}
