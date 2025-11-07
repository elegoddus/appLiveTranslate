package com.example.livetranslate

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.res.Resources
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.LayoutInflater
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.view.WindowManager
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.NotificationCompat
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.latin.TextRecognizerOptions

class TranslationService : Service() {

    private lateinit var windowManager: WindowManager
    private lateinit var overlayView: FrameLayout
    private lateinit var controlPanelView: ViewGroup
    private lateinit var overlayViewManager: OverlayViewManager

    private lateinit var mediaProjectionManager: MediaProjectionManager
    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private lateinit var backgroundHandler: Handler
    private lateinit var handlerThread: HandlerThread
    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var textRecognizer: TextRecognizer
    private lateinit var translator: Translator

    private var isPaused = false

    private val screenDensity: Int
        get() = Resources.getSystem().displayMetrics.densityDpi
    private val screenWidth: Int
        get() = Resources.getSystem().displayMetrics.widthPixels
    private val screenHeight: Int
        get() = Resources.getSystem().displayMetrics.heightPixels

    private val mediaProjectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            super.onStop()
            Log.w("TranslationService", "MediaProjection stopped by user or system. Stopping service.")
            mainHandler.post { stopSelf() }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        mediaProjectionManager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        handlerThread = HandlerThread("ScreenCapture").apply { start() }
        backgroundHandler = Handler(handlerThread.looper)

        textRecognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)

        val options = TranslatorOptions.Builder()
            .setSourceLanguage(TranslateLanguage.ENGLISH)
            .setTargetLanguage(TranslateLanguage.VIETNAMESE)
            .build()
        translator = Translation.getClient(options)

        val conditions = DownloadConditions.Builder()
            .requireWifi()
            .build()
        translator.downloadModelIfNeeded(conditions)
            .addOnSuccessListener { Log.d("ML_TRANSLATE", "Model downloaded successfully.") }
            .addOnFailureListener { e -> Log.e("ML_TRANSLATE", "Model download failed.", e) }

        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        val inflater = getSystemService(LAYOUT_INFLATER_SERVICE) as LayoutInflater
        
        // Setup overlay for translations
        overlayView = inflater.inflate(R.layout.overlay_view, null) as FrameLayout
        overlayViewManager = OverlayViewManager(this, overlayView)
        val overlayLayoutParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY else WindowManager.LayoutParams.TYPE_PHONE,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )
        windowManager.addView(overlayView, overlayLayoutParams)

        // Setup control panel
        controlPanelView = inflater.inflate(R.layout.control_panel_layout, null) as ViewGroup
        val controlPanelParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY else WindowManager.LayoutParams.TYPE_PHONE,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = 16 // Add some margin from the top
        }
        windowManager.addView(controlPanelView, controlPanelParams)

        setupControlPanelListeners()
    }
    
    private fun setupControlPanelListeners() {
        controlPanelView.findViewById<Button>(R.id.button_pause_resume)?.setOnClickListener {
            isPaused = !isPaused
            val pauseResumeButton = it as Button
            if (isPaused) {
                pauseResumeButton.text = "Tiếp tục"
                mainHandler.post { overlayViewManager.clearOverlays() }
            } else {
                pauseResumeButton.text = "Tạm dừng"
            }
        }

        controlPanelView.findViewById<Button>(R.id.button_stop)?.setOnClickListener {
            stopSelf()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundWithNotification()

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, -1) ?: -1
        val resultData = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra(EXTRA_RESULT_INTENT, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(EXTRA_RESULT_INTENT)
        }

        if (resultCode == AppCompatActivity.RESULT_OK && resultData != null) {
            mediaProjection = mediaProjectionManager.getMediaProjection(resultCode, resultData)
            mediaProjection?.registerCallback(mediaProjectionCallback, backgroundHandler)
            setupVirtualDisplay()
        } else {
            Log.e("TranslationService", "Failed to get MediaProjection result.")
            stopSelf()
        }

        return START_NOT_STICKY
    }

    private fun setupVirtualDisplay() {
        imageReader = ImageReader.newInstance(screenWidth, screenHeight, PixelFormat.RGBA_8888, 2).apply {
            setOnImageAvailableListener({ reader ->
                val image = reader.acquireLatestImage()
                if (image == null) return@setOnImageAvailableListener

                if (isPaused) {
                    image.close()
                    return@setOnImageAvailableListener
                }

                val inputImage = InputImage.fromMediaImage(image, 0)
                textRecognizer.process(inputImage)
                    .addOnSuccessListener { visionText ->
                        mainHandler.post { overlayViewManager.clearOverlays() }
                        for (block in visionText.textBlocks) {
                            translator.translate(block.text)
                                .addOnSuccessListener { translatedText ->
                                    mainHandler.post {
                                        block.boundingBox?.let {
                                            overlayViewManager.addTranslatedText(it, translatedText)
                                        }
                                    }
                                }
                                .addOnFailureListener { e ->
                                    Log.e("TRANSLATE_FAILURE", "Translation failed for block: ${block.text}", e)
                                }
                        }
                    }
                    .addOnFailureListener { e ->
                        Log.e("OCR_FAILURE", "Text recognition failed", e)
                    }
                    .addOnCompleteListener {
                        image.close()
                    }
            }, backgroundHandler)
        }

        virtualDisplay = mediaProjection?.createVirtualDisplay(
            "ScreenCapture",
            screenWidth, screenHeight, screenDensity,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader?.surface, null, backgroundHandler
        )
    }

    private fun startForegroundWithNotification() {
        val channelId = "translation_service_channel"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channelName = "Translation Service"
            val notificationChannel = NotificationChannel(channelId, channelName, NotificationManager.IMPORTANCE_DEFAULT)
            val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(notificationChannel)
        }

        val notification: Notification = NotificationCompat.Builder(this, channelId)
            .setContentTitle("On-Screen Translator")
            .setContentText("Dịch vụ đang chạy.")
            .setSmallIcon(android.R.drawable.ic_dialog_info) // Use a system icon to avoid crashes
            .build()

        startForeground(NOTIFICATION_ID, notification)
    }

    override fun onDestroy() {
        super.onDestroy()
        if (::overlayView.isInitialized) {
            windowManager.removeView(overlayView)
        }
        if (::controlPanelView.isInitialized) {
            windowManager.removeView(controlPanelView)
        }
        if (::textRecognizer.isInitialized) {
            textRecognizer.close()
        }
        if (::translator.isInitialized) {
            translator.close()
        }
        virtualDisplay?.release()
        imageReader?.close()
        mediaProjection?.unregisterCallback(mediaProjectionCallback)
        mediaProjection?.stop()
        handlerThread.quitSafely()
    }

    companion object {
        const val EXTRA_RESULT_CODE = "EXTRA_RESULT_CODE"
        const val EXTRA_RESULT_INTENT = "EXTRA_RESULT_INTENT"
        private const val NOTIFICATION_ID = 1
    }
}
