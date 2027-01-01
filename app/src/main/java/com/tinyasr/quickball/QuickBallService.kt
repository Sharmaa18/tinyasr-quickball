package com.tinyasr.quickball

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.os.Build
import android.os.IBinder
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs

class QuickBallService : Service() {

    private enum class BallState {
        IDLE,
        LOADING,
        RECORDING,
        FINALIZING
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var windowManager: WindowManager
    private lateinit var prefs: QuickBallPrefs
    private lateinit var modelManager: ModelManager
    private lateinit var engine: TinyAsrEngine
    private val recorder = AudioRecorder()

    private var overlayView: View? = null
    private lateinit var layoutParams: WindowManager.LayoutParams

    private lateinit var ballButton: View
    private lateinit var ballIcon: ImageView
    private lateinit var ballLangBadge: TextView
    private lateinit var expandedPill: LinearLayout
    private lateinit var chipEn: TextView
    private lateinit var chipHi: TextView
    private lateinit var statusText: TextView
    private lateinit var btnHide: ImageView

    private var state: BallState = BallState.IDLE
    private var isExpanded: Boolean = false
    private var recordJob: Job? = null
    private var consumerJob: Job? = null
    private var collapseJob: Job? = null
    private var pulseAnimator: ValueAnimator? = null
    private var audioChannel: Channel<Pair<FloatArray, Int>>? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        prefs = QuickBallPrefs(this)
        modelManager = ModelManager(this)
        engine = TinyAsrEngine(modelManager)

        startForegroundCompat()
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Overlay permission required for Quick Ball", Toast.LENGTH_SHORT).show()
            stopSelf()
            return
        }

        createOverlay()
        isRunning = true

        // Warm up active language model silently if already installed
        scope.launch {
            val lang = prefs.activeLanguage
            if (engine.isNativeAvailable() && modelManager.isLanguageReady(lang)) {
                engine.ensureLoaded(lang, prefs.useParagraphModel)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_TOGGLE_RECORD -> {
                toggleRecording()
            }
            ACTION_SET_LANGUAGE -> {
                val lang = AsrLanguage.fromCode(intent.getStringExtra(EXTRA_LANG))
                selectLanguage(lang)
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        isRunning = false
        stopPulse()
        collapseJob?.cancel()
        recorder.stop()
        audioChannel?.close()
        recordJob?.cancel()
        consumerJob?.cancel()
        removeOverlay()
        engine.shutdown()
        scope.cancel()
        super.onDestroy()
    }

    private fun startForegroundCompat() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.notification_channel_desc)
                setShowBadge(false)
            }
            manager.createNotificationChannel(channel)
        }

        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, QuickBallService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE
        )

        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle(getString(R.string.app_name))
            .setContentText("Quick Ball active • Tap bubble to dictate (${prefs.activeLanguage.badge})")
            .setOngoing(true)
            .setContentIntent(openAppIntent)
            .addAction(R.drawable.ic_close, "Hide", stopIntent)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIF_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    private fun updateNotificationText(text: String) {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, QuickBallService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(openAppIntent)
            .addAction(R.drawable.ic_close, "Hide", stopIntent)
            .build()
        manager.notify(NOTIF_ID, notification)
    }

    @SuppressLint("InflateParams", "ClickableViewAccessibility")
    private fun createOverlay() {
        val inflater = LayoutInflater.from(this)
        val view = inflater.inflate(R.layout.overlay_quickball, null)
        overlayView = view

        ballButton = view.findViewById(R.id.ballButton)
        ballIcon = view.findViewById(R.id.ballIcon)
        ballLangBadge = view.findViewById(R.id.ballLangBadge)
        expandedPill = view.findViewById(R.id.expandedPill)
        chipEn = view.findViewById(R.id.chipEn)
        chipHi = view.findViewById(R.id.chipHi)
        statusText = view.findViewById(R.id.statusText)
        btnHide = view.findViewById(R.id.btnHide)

        val screenWidth = resources.displayMetrics.widthPixels
        val marginPx = dp(12)
        val savedX = prefs.ballX
        val initialX = if (savedX >= 0) savedX else (screenWidth - dp(68) - marginPx)

        val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        layoutParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType,
            // FLAG_NOT_FOCUSABLE keeps keyboard/cursor focus inside the user's active app
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = initialX
            y = prefs.ballY
        }

        chipEn.setOnClickListener { selectLanguage(AsrLanguage.ENGLISH) }
        chipHi.setOnClickListener { selectLanguage(AsrLanguage.HINDI) }
        btnHide.setOnClickListener { stopSelf() }
        expandedPill.setOnClickListener {
            if (state == BallState.IDLE) {
                toggleExpanded(false)
            } else if (state == BallState.RECORDING) {
                stopAndFinalize()
            }
        }

        attachDragAndTapListener()
        updateLanguageUi(prefs.activeLanguage)
        updateStateUi(BallState.IDLE, null)
        windowManager.addView(view, layoutParams)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachDragAndTapListener() {
        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        var initialX = 0
        var initialY = 0
        var downRawX = 0f
        var downRawY = 0f
        var moved = false
        var longPressed = false
        var longPressJob: Job? = null

        ballButton.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = layoutParams.x
                    initialY = layoutParams.y
                    downRawX = event.rawX
                    downRawY = event.rawY
                    moved = false
                    longPressed = false
                    longPressJob?.cancel()
                    longPressJob = scope.launch {
                        delay(450L)
                        if (!moved && state == BallState.IDLE) {
                            longPressed = true
                            vibrateLight()
                            toggleExpanded(!isExpanded)
                        }
                    }
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - downRawX).toInt()
                    val dy = (event.rawY - downRawY).toInt()
                    if (abs(dx) > touchSlop || abs(dy) > touchSlop) {
                        moved = true
                        longPressJob?.cancel()
                        layoutParams.x = (initialX + dx).coerceAtLeast(0)
                        layoutParams.y = (initialY + dy).coerceIn(dp(24), resources.displayMetrics.heightPixels - dp(96))
                        overlayView?.let { windowManager.updateViewLayout(it, layoutParams) }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    longPressJob?.cancel()
                    if (moved) {
                        snapToEdge()
                    } else if (!longPressed && event.actionMasked == MotionEvent.ACTION_UP) {
                        toggleRecording()
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun snapToEdge() {
        val view = overlayView ?: return
        val screenWidth = resources.displayMetrics.widthPixels
        val targetWidth = view.width.coerceAtLeast(dp(58))
        val margin = dp(10)
        val center = layoutParams.x + targetWidth / 2
        val targetX = if (center < screenWidth / 2) {
            margin
        } else {
            (screenWidth - targetWidth - margin).coerceAtLeast(margin)
        }

        val startX = layoutParams.x
        ValueAnimator.ofInt(startX, targetX).apply {
            duration = 180L
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                layoutParams.x = anim.animatedValue as Int
                if (overlayView != null) {
                    runCatching { windowManager.updateViewLayout(view, layoutParams) }
                }
            }
            start()
        }
        prefs.ballX = targetX
        prefs.ballY = layoutParams.y
        updatePillSide(targetX < screenWidth / 2)
    }

    private fun updatePillSide(onLeftEdge: Boolean) {
        val container = overlayView as? LinearLayout ?: return
        if (container.childCount < 2) return
        val firstIsBall = container.getChildAt(0).id == R.id.ballWrapper
        if (onLeftEdge && !firstIsBall) {
            val ballWrap = container.findViewById<View>(R.id.ballWrapper)
            container.removeView(ballWrap)
            container.addView(ballWrap, 0)
        } else if (!onLeftEdge && firstIsBall) {
            val ballWrap = container.findViewById<View>(R.id.ballWrapper)
            container.removeView(ballWrap)
            container.addView(ballWrap, container.childCount)
        }
    }

    private fun selectLanguage(lang: AsrLanguage) {
        if (prefs.activeLanguage == lang) return
        prefs.activeLanguage = lang
        updateLanguageUi(lang)
        updateNotificationText("Quick Ball active • Tap bubble to dictate (${lang.badge})")

        if (state == BallState.RECORDING) {
            // Restart session cleanly in the newly selected language
            stopAndCancelForSwitch(lang)
        } else if (state == BallState.IDLE) {
            statusText.text = "Ready (${lang.badge})"
            scope.launch {
                if (engine.isNativeAvailable() && modelManager.isLanguageReady(lang)) {
                    engine.ensureLoaded(lang, prefs.useParagraphModel)
                }
            }
        }
    }

    private fun stopAndCancelForSwitch(newLang: AsrLanguage) {
        recorder.stop()
        audioChannel?.close()
        recordJob?.cancel()
        consumerJob?.cancel()
        scope.launch {
            engine.cancelSession()
            updateStateUi(BallState.IDLE, "Switched to ${newLang.badge}")
            startRecording(newLang)
        }
    }

    private fun toggleRecording() {
        when (state) {
            BallState.IDLE -> startRecording(prefs.activeLanguage)
            BallState.RECORDING -> stopAndFinalize()
            BallState.LOADING, BallState.FINALIZING -> Unit
        }
    }

    private fun startRecording(lang: AsrLanguage) {
        collapseJob?.cancel()

        if (ContextCompat.checkSelfPermission(this, android.Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            Toast.makeText(this, "Grant Microphone permission in TinyASR Quick Ball", Toast.LENGTH_SHORT).show()
            toggleExpanded(true)
            statusText.text = "Mic permission needed"
            return
        }

        if (!engine.isNativeAvailable()) {
            toggleExpanded(true)
            statusText.text = "Engine not built"
            Toast.makeText(
                this,
                "libtinyasr_jni.so missing — run build-android.sh first",
                Toast.LENGTH_LONG
            ).show()
            return
        }

        if (!modelManager.isLanguageReady(lang)) {
            toggleExpanded(true)
            statusText.text = "${lang.badge} model missing"
            Toast.makeText(
                this,
                "Open TinyASR Quick Ball to download ${lang.displayName} + VAD",
                Toast.LENGTH_LONG
            ).show()
            return
        }

        vibrateLight()
        toggleExpanded(true)
        updateStateUi(BallState.LOADING, "Loading ${lang.badge}…")

        scope.launch {
            val started = engine.startSession(
                language = lang,
                beamWidth = prefs.beamWidth,
                usePara = prefs.useParagraphModel
            )
            if (started.isFailure) {
                val msg = started.exceptionOrNull()?.message ?: "Could not start ${lang.badge}"
                updateStateUi(BallState.IDLE, msg)
                Toast.makeText(this@QuickBallService, msg, Toast.LENGTH_LONG).show()
                scheduleCollapse(2600L)
                return@launch
            }

            updateStateUi(BallState.RECORDING, "Listening (${lang.badge})…")
            val channel = Channel<Pair<FloatArray, Int>>(capacity = 64)
            audioChannel = channel

            consumerJob = scope.launch {
                for ((samples, count) in channel) {
                    val partial = engine.pushAudio(samples, count)
                    if (state == BallState.RECORDING && partial.isNotBlank()) {
                        statusText.text = partial
                    }
                }
            }

            recordJob = scope.launch(Dispatchers.IO) {
                val ok = recorder.start { samples, count ->
                    channel.trySend(samples to count)
                }
                channel.close()
                if (!ok) {
                    withContext(Dispatchers.Main) {
                        updateStateUi(BallState.IDLE, "Microphone unavailable")
                        scheduleCollapse(2200L)
                    }
                }
            }
        }
    }

    private fun stopAndFinalize() {
        if (state != BallState.RECORDING) return
        vibrateLight()
        updateStateUi(BallState.FINALIZING, "Finalizing…")
        recorder.stop()

        scope.launch {
            recordJob?.join()
            audioChannel?.close()
            consumerJob?.join()
            audioChannel = null

            val finalText = engine.finishSession().trim()
            if (finalText.isEmpty()) {
                updateStateUi(BallState.IDLE, "No speech detected")
                scheduleCollapse(1600L)
                return@launch
            }

            val feedback = if (prefs.autoInsertEnabled && QuickBallAccessibilityService.isEnabled()) {
                val res = QuickBallAccessibilityService.instance
                    ?.insertTextOrCopy(this@QuickBallService, finalText)
                    ?: QuickBallAccessibilityService.InsertResult.COPIED_FALLBACK
                if (res == QuickBallAccessibilityService.InsertResult.INSERTED) {
                    "Inserted"
                } else {
                    "Copied (no field focused)"
                }
            } else {
                QuickBallAccessibilityService.copyToClipboard(this@QuickBallService, finalText)
                "Copied"
            }

            updateStateUi(BallState.IDLE, "$feedback: $finalText")
            Toast.makeText(
                this@QuickBallService,
                if (feedback == "Inserted") "Inserted" else "Copied to clipboard",
                Toast.LENGTH_SHORT
            ).show()
            scheduleCollapse(2400L)
        }
    }

    private fun scheduleCollapse(delayMs: Long) {
        collapseJob?.cancel()
        collapseJob = scope.launch {
            delay(delayMs)
            if (state == BallState.IDLE) {
                toggleExpanded(false)
            }
        }
    }

    private fun toggleExpanded(expand: Boolean) {
        isExpanded = expand
        expandedPill.visibility = if (expand) View.VISIBLE else View.GONE
        overlayView?.let { runCatching { windowManager.updateViewLayout(it, layoutParams) } }
    }

    private fun updateLanguageUi(lang: AsrLanguage) {
        ballLangBadge.text = lang.badge
        val isEn = lang == AsrLanguage.ENGLISH
        chipEn.setBackgroundResource(if (isEn) R.drawable.bg_lang_chip_active else R.drawable.bg_lang_chip_inactive)
        chipEn.setTextColor(ContextCompat.getColor(this, if (isEn) R.color.chip_active_text else R.color.chip_inactive_text))
        chipHi.setBackgroundResource(if (!isEn) R.drawable.bg_lang_chip_active else R.drawable.bg_lang_chip_inactive)
        chipHi.setTextColor(ContextCompat.getColor(this, if (!isEn) R.color.chip_active_text else R.color.chip_inactive_text))
    }

    private fun updateStateUi(newState: BallState, message: String?) {
        state = newState
        when (newState) {
            BallState.IDLE -> {
                stopPulse()
                ballButton.setBackgroundResource(R.drawable.bg_ball_idle)
                ballIcon.setImageResource(R.drawable.ic_mic)
                updateNotificationText("Quick Ball active • Tap bubble to dictate (${prefs.activeLanguage.badge})")
            }
            BallState.LOADING, BallState.FINALIZING -> {
                stopPulse()
                ballButton.setBackgroundResource(R.drawable.bg_ball_busy)
                ballIcon.setImageResource(R.drawable.ic_mic)
            }
            BallState.RECORDING -> {
                ballButton.setBackgroundResource(R.drawable.bg_ball_recording)
                ballIcon.setImageResource(R.drawable.ic_stop)
                startPulse()
                updateNotificationText("Listening (${prefs.activeLanguage.badge})… Tap bubble to stop & insert")
            }
        }
        if (message != null) {
            statusText.text = message
        }
    }

    private fun startPulse() {
        stopPulse()
        pulseAnimator = ValueAnimator.ofFloat(1.0f, 1.09f).apply {
            duration = 650L
            repeatMode = ValueAnimator.REVERSE
            repeatCount = ValueAnimator.INFINITE
            addUpdateListener { anim ->
                val s = anim.animatedValue as Float
                ballButton.scaleX = s
                ballButton.scaleY = s
            }
            start()
        }
    }

    private fun stopPulse() {
        pulseAnimator?.cancel()
        pulseAnimator = null
        ballButton.scaleX = 1.0f
        ballButton.scaleY = 1.0f
    }

    private fun removeOverlay() {
        val view = overlayView ?: return
        overlayView = null
        runCatching { windowManager.removeView(view) }
    }

    private fun vibrateLight() {
        runCatching {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator.vibrate(VibrationEffect.createOneShot(25L, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                vibrator.vibrate(25L)
            }
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
        const val CHANNEL_ID = "tinyasr_quickball_channel"
        const val NOTIF_ID = 4102
        const val ACTION_STOP = "com.tinyasr.quickball.STOP"
        const val ACTION_TOGGLE_RECORD = "com.tinyasr.quickball.TOGGLE_RECORD"
        const val ACTION_SET_LANGUAGE = "com.tinyasr.quickball.SET_LANGUAGE"
        const val EXTRA_LANG = "lang"

        @Volatile
        var isRunning: Boolean = false
            private set
    }
}
