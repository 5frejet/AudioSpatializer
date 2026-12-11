package com.example.audiospatializer

import android.app.Application
import com.example.audiospatializer.data.ConvertedDatabase
import com.example.audiospatializer.data.ConvertedRepository
import com.example.audiospatializer.settings.SpatialAudioSettingsRepository
import com.google.android.material.color.DynamicColors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * アプリケーションクラス
 *
 * Material 3 Expressive の Dynamic Color を全 Activity へ適用し、
 * Room DB / Repository / DataStore / ApplicationScope を管理する。
 */
class AudioSpatializerApp : Application() {

    val database: ConvertedDatabase by lazy { ConvertedDatabase.getInstance(this) }

    val repository: ConvertedRepository by lazy { ConvertedRepository(database.convertedTrackDao()) }

    val spatialSettings: SpatialAudioSettingsRepository by lazy { SpatialAudioSettingsRepository(this) }

    val applicationScope: CoroutineScope by lazy {
        CoroutineScope(SupervisorJob() + Dispatchers.Main)
    }

    override fun onCreate() {
        super.onCreate()
        DynamicColors.applyToActivitiesIfAvailable(this)
    }
}
