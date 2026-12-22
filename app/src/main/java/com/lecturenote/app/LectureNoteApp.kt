package com.lecturenote.app

import android.app.Application
import com.lecturenote.app.data.AppDatabase
import com.lecturenote.app.local.ModelManager
import java.io.File

class LectureNoteApp : Application() {

    lateinit var database: AppDatabase
        private set

    lateinit var modelManager: ModelManager
        private set

    override fun onCreate() {
        super.onCreate()
        database = AppDatabase.getInstance(this)
        modelManager = ModelManager(this)
        File(filesDir, "recordings").mkdirs()
    }
}
