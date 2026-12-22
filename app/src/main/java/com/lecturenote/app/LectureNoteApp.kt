package com.lecturenote.app

import android.app.Application
import com.lecturenote.app.data.AppDatabase
import com.lecturenote.app.data.AppPreferences
import okhttp3.OkHttpClient
import java.io.File
import java.util.concurrent.TimeUnit

class LectureNoteApp : Application() {

    lateinit var database: AppDatabase
        private set

    lateinit var preferences: AppPreferences
        private set

    lateinit var httpClient: OkHttpClient
        private set

    override fun onCreate() {
        super.onCreate()
        database = AppDatabase.getInstance(this)
        preferences = AppPreferences(this)
        httpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.SECONDS) // Required for long-lived WebSockets
            .writeTimeout(30, TimeUnit.SECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .build()
        File(filesDir, "recordings").mkdirs()
    }
}
