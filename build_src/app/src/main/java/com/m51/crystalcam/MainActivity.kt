package com.m51.crystalcam

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.m51.crystalcam.camera.ProCameraMode
import com.m51.crystalcam.ui.CameraViewModel
import com.m51.crystalcam.ui.ProCameraScreen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {

    private val cameraViewModel: CameraViewModel by viewModels()
    private var hasCameraPermission by mutableStateOf(false)
    private var isImageCaptureIntent = false
    private var initialCapturedUri: Uri? = null

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        hasCameraPermission = results[Manifest.permission.CAMERA] == true || isCameraGranted()
        if (hasCameraPermission) {
            cameraViewModel.startCamera()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        )

        handleLaunchIntent(intent)

        hasCameraPermission = isCameraGranted()
        if (!hasCameraPermission) {
            requestRequiredPermissions()
        }

        if (isImageCaptureIntent) {
            initialCapturedUri = cameraViewModel.uiState.value.lastCapturedUri
            lifecycleScope.launch {
                cameraViewModel.uiState
                    .mapNotNull { it.lastCapturedUri }
                    .distinctUntilChanged()
                    .collect { uri ->
                        if (uri != initialCapturedUri) {
                            completeImageCaptureIntent(uri)
                        }
                    }
            }
        }

        setContent {
            ProCameraScreen(
                viewModel = cameraViewModel,
                hasCameraPermission = hasCameraPermission,
                onRequestPermission = ::requestRequiredPermissions
            )
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleLaunchIntent(intent)
    }

    private fun handleLaunchIntent(launchIntent: Intent?) {
        when (launchIntent?.action) {
            MediaStore.ACTION_IMAGE_CAPTURE -> {
                isImageCaptureIntent = true
                cameraViewModel.selectMode(ProCameraMode.PHOTO)
            }
            MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA -> {
                cameraViewModel.selectMode(ProCameraMode.PHOTO)
            }
        }
    }

    @Suppress("DEPRECATION")
    private suspend fun completeImageCaptureIntent(capturedUri: Uri) {
        val extraOutput: Uri? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra(MediaStore.EXTRA_OUTPUT, Uri::class.java)
        } else {
            intent?.getParcelableExtra(MediaStore.EXTRA_OUTPUT)
        }

        val resultIntent = Intent()
        withContext(Dispatchers.IO) {
            if (extraOutput != null) {
                runCatching {
                    contentResolver.openInputStream(capturedUri)?.use { input ->
                        contentResolver.openOutputStream(extraOutput)?.use { output ->
                            input.copyTo(output)
                        }
                    }
                }
            } else {
                runCatching {
                    val opts = BitmapFactory.Options().apply { inSampleSize = 8 }
                    contentResolver.openInputStream(capturedUri)?.use { input ->
                        BitmapFactory.decodeStream(input, null, opts)?.let { thumb ->
                            resultIntent.putExtra("data", thumb)
                        }
                    }
                }
            }
        }
        setResult(Activity.RESULT_OK, resultIntent)
        finish()
    }

    override fun onResume() {
        super.onResume()
        hasCameraPermission = isCameraGranted()
        if (hasCameraPermission) {
            cameraViewModel.startCamera()
        }
    }

    override fun onPause() {
        cameraViewModel.stopCamera()
        super.onPause()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (hasCameraPermission && (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN)) {
            if (event?.repeatCount == 0) {
                cameraViewModel.onShutterPressed()
            }
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun isCameraGranted(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED


    private fun requestRequiredPermissions() {
        val perms = mutableListOf(Manifest.permission.CAMERA)
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            perms.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
        permissionLauncher.launch(perms.toTypedArray())
    }
}
