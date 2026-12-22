package com.lecturenote.app

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.core.content.ContextCompat
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.lecturenote.app.audio.RecordingService
import com.lecturenote.app.audio.RecordingSessionHub
import com.lecturenote.app.ui.home.HomeScreen
import com.lecturenote.app.ui.playback.PlaybackScreen
import com.lecturenote.app.ui.record.RecordingScreen
import com.lecturenote.app.ui.theme.LectureNoteTheme

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(0xFF0B0B0F.toInt()),
            navigationBarStyle = SystemBarStyle.dark(0xFF0B0B0F.toInt())
        )

        val app = application as LectureNoteApp

        setContent {
            LectureNoteTheme {
                val navController = rememberNavController()
                val session by RecordingSessionHub.state.collectAsState()

                val permissionLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.RequestMultiplePermissions()
                ) { results ->
                    val micGranted = results[Manifest.permission.RECORD_AUDIO] == true
                    if (micGranted) {
                        RecordingService.startRecording(this@MainActivity)
                        navController.navigate("record") {
                            launchSingleTop = true
                        }
                    }
                }

                // If the user reopens the app from the ongoing recording notification, jump back to record view
                LaunchedEffect(session.isRecording) {
                    if (session.isRecording && navController.currentDestination?.route == "home") {
                        navController.navigate("record") { launchSingleTop = true }
                    }
                }

                val launchRecordingFlow: () -> Unit = {
                    if (session.isRecording) {
                        navController.navigate("record") { launchSingleTop = true }
                    } else {
                        val needed = mutableListOf<String>()
                        if (ContextCompat.checkSelfPermission(
                                this@MainActivity,
                                Manifest.permission.RECORD_AUDIO
                            ) != PackageManager.PERMISSION_GRANTED
                        ) {
                            needed.add(Manifest.permission.RECORD_AUDIO)
                        }
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                            ContextCompat.checkSelfPermission(
                                this@MainActivity,
                                Manifest.permission.POST_NOTIFICATIONS
                            ) != PackageManager.PERMISSION_GRANTED
                        ) {
                            needed.add(Manifest.permission.POST_NOTIFICATIONS)
                        }

                        if (needed.isEmpty()) {
                            RecordingService.startRecording(this@MainActivity)
                            navController.navigate("record") { launchSingleTop = true }
                        } else {
                            permissionLauncher.launch(needed.toTypedArray())
                        }
                    }
                }

                NavHost(navController = navController, startDestination = "home") {
                    composable("home") {
                        HomeScreen(
                            app = app,
                            onStartRecording = launchRecordingFlow,
                            onOpenRecording = { id ->
                                navController.navigate("playback/$id")
                            }
                        )
                    }
                    composable("record") {
                        RecordingScreen(
                            app = app,
                            onBack = {
                                navController.popBackStack()
                            },
                            onFinished = { finishedId ->
                                navController.popBackStack("home", inclusive = false)
                                if (!finishedId.isNullOrBlank()) {
                                    navController.navigate("playback/$finishedId")
                                }
                            }
                        )
                    }
                    composable(
                        route = "playback/{recordingId}",
                        arguments = listOf(navArgument("recordingId") { type = NavType.StringType })
                    ) { entry ->
                        val id = entry.arguments?.getString("recordingId") ?: return@composable
                        PlaybackScreen(
                            app = app,
                            recordingId = id,
                            onBack = { navController.popBackStack() }
                        )
                    }
                }
            }
        }
    }
}
