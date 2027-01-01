package com.tinyasr.quickball

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var prefs: QuickBallPrefs
    private lateinit var modelManager: ModelManager

    private lateinit var txtEngineStatus: TextView
    private lateinit var txtMicStatus: TextView
    private lateinit var txtOverlayStatus: TextView
    private lateinit var txtAccessibilityStatus: TextView
    private lateinit var txtModelsStatus: TextView
    private lateinit var progressModels: ProgressBar

    private lateinit var btnMic: Button
    private lateinit var btnOverlay: Button
    private lateinit var btnAccessibility: Button
    private lateinit var btnDownloadAll: Button
    private lateinit var btnToggleBall: Button

    private lateinit var radioEn: RadioButton
    private lateinit var radioHi: RadioButton
    private lateinit var switchAutoInsert: Switch
    private lateinit var switchParagraphs: Switch

    private val micPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) {
            Toast.makeText(this, "Microphone permission is required to dictate", Toast.LENGTH_SHORT).show()
        }
        refreshUi()
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        refreshUi()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        prefs = QuickBallPrefs(this)
        modelManager = ModelManager(this)

        txtEngineStatus = findViewById(R.id.txtEngineStatus)
        txtMicStatus = findViewById(R.id.txtMicStatus)
        txtOverlayStatus = findViewById(R.id.txtOverlayStatus)
        txtAccessibilityStatus = findViewById(R.id.txtAccessibilityStatus)
        txtModelsStatus = findViewById(R.id.txtModelsStatus)
        progressModels = findViewById(R.id.progressModels)

        btnMic = findViewById(R.id.btnMic)
        btnOverlay = findViewById(R.id.btnOverlay)
        btnAccessibility = findViewById(R.id.btnAccessibility)
        btnDownloadAll = findViewById(R.id.btnDownloadAll)
        btnToggleBall = findViewById(R.id.btnToggleBall)

        radioEn = findViewById(R.id.radioEn)
        radioHi = findViewById(R.id.radioHi)
        switchAutoInsert = findViewById(R.id.switchAutoInsert)
        switchParagraphs = findViewById(R.id.switchParagraphs)

        btnMic.setOnClickListener { requestMicPermission() }
        btnOverlay.setOnClickListener { openOverlaySettings() }
        btnAccessibility.setOnClickListener { openAccessibilitySettings() }
        btnDownloadAll.setOnClickListener { downloadMissingModels() }
        btnToggleBall.setOnClickListener { toggleQuickBall() }

        radioEn.setOnCheckedChangeListener { _, checked ->
            if (checked) {
                prefs.activeLanguage = AsrLanguage.ENGLISH
                notifyRunningServiceLang(AsrLanguage.ENGLISH)
            }
        }
        radioHi.setOnCheckedChangeListener { _, checked ->
            if (checked) {
                prefs.activeLanguage = AsrLanguage.HINDI
                notifyRunningServiceLang(AsrLanguage.HINDI)
            }
        }

        switchAutoInsert.isChecked = prefs.autoInsertEnabled
        switchAutoInsert.setOnCheckedChangeListener { _, checked ->
            prefs.autoInsertEnabled = checked
        }

        switchParagraphs.isChecked = prefs.useParagraphModel
        switchParagraphs.setOnCheckedChangeListener { _, checked ->
            prefs.useParagraphModel = checked
        }

        // Check for pre-bundled models inside APK assets/models/
        scope.launch {
            val extracted = modelManager.extractBundledAssetsIfPresent()
            if (extracted > 0) {
                Toast.makeText(
                    this@MainActivity,
                    "Extracted $extracted bundled offline model(s)",
                    Toast.LENGTH_SHORT
                ).show()
            }
            refreshUi()
        }
    }

    override fun onResume() {
        super.onResume()
        refreshUi()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun refreshUi() {
        val nativeOk = TinyAsrNative.isLoaded
        txtEngineStatus.text = if (nativeOk) {
            val ver = runCatching { TinyAsrNative.nativeVersion() }.getOrDefault(-1)
            "Engine ready (tinyasr API v$ver • offline CPU)"
        } else {
            "Native engine missing (${TinyAsrNative.loadError ?: "run build-android.sh"})"
        }

        val micOk = hasMicPermission()
        txtMicStatus.text = if (micOk) "Granted" else "Needed for voice dictation"
        btnMic.isEnabled = !micOk
        btnMic.text = if (micOk) "Done" else "Grant"

        val overlayOk = Settings.canDrawOverlays(this)
        txtOverlayStatus.text = if (overlayOk) "Granted" else "Needed to float Quick Ball over apps"
        btnOverlay.isEnabled = !overlayOk
        btnOverlay.text = if (overlayOk) "Done" else "Allow"

        val accessOk = QuickBallAccessibilityService.isEnabled()
        txtAccessibilityStatus.text = if (accessOk) {
            "Enabled (auto-inserts at cursor)"
        } else {
            "Optional — auto-insert into text fields (falls back to clipboard)"
        }
        btnAccessibility.text = if (accessOk) "Open" else "Enable"

        val enOk = modelManager.isInstalled(modelManager.englishModel)
        val hiOk = modelManager.isInstalled(modelManager.hindiModel)
        val vadOk = modelManager.isInstalled(modelManager.vadModel)
        val paraOk = modelManager.isInstalled(modelManager.paraModel)
        txtModelsStatus.text = buildString {
            append(if (enOk) "✓ English (31.9 MiB)" else "✗ English (31.9 MiB)")
            append("   ")
            append(if (hiOk) "✓ Hindi (30.4 MiB)" else "✗ Hindi (30.4 MiB)")
            append('\n')
            append(if (vadOk) "✓ Silero VAD (1.9 MiB)" else "✗ Silero VAD (1.9 MiB)")
            append("   ")
            append(if (paraOk) "✓ TinyPar (0.7 MiB)" else "○ TinyPar (0.7 MiB)")
        }
        val allInstalled = enOk && hiOk && vadOk && paraOk
        btnDownloadAll.isEnabled = !allInstalled
        btnDownloadAll.text = if (allInstalled) "All Installed" else "Download EN + HI (~65 MiB)"

        if (prefs.activeLanguage == AsrLanguage.ENGLISH) {
            radioEn.isChecked = true
        } else {
            radioHi.isChecked = true
        }

        btnToggleBall.text = if (QuickBallService.isRunning) {
            "Stop Quick Ball"
        } else {
            "Start Quick Ball"
        }
    }

    private fun requestMicPermission() {
        micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun openOverlaySettings() {
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:$packageName")
        )
        startActivity(intent)
    }

    private fun openAccessibilitySettings() {
        startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
    }

    private fun downloadMissingModels() {
        val missing = modelManager.allSpecs.filter { !modelManager.isInstalled(it) }
        if (missing.isEmpty()) return

        btnDownloadAll.isEnabled = false
        progressModels.visibility = ProgressBar.VISIBLE
        progressModels.progress = 0

        scope.launch {
            try {
                for ((index, spec) in missing.withIndex()) {
                    modelManager.downloadAndUnpack(spec) { pct, status ->
                        val overall = ((index * 100) + pct) / missing.size
                        progressModels.progress = overall
                        txtModelsStatus.text = "[${index + 1}/${missing.size}] ${spec.label}: $status"
                    }
                }
                Toast.makeText(this@MainActivity, "EN + HI models installed!", Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                Toast.makeText(
                    this@MainActivity,
                    "Download failed: ${e.message}",
                    Toast.LENGTH_LONG
                ).show()
            } finally {
                progressModels.visibility = ProgressBar.GONE
                refreshUi()
            }
        }
    }

    private fun toggleQuickBall() {
        if (QuickBallService.isRunning) {
            startService(Intent(this, QuickBallService::class.java).apply {
                action = QuickBallService.ACTION_STOP
            })
            btnToggleBall.postDelayed({ refreshUi() }, 250L)
            return
        }

        if (!hasMicPermission()) {
            requestMicPermission()
            Toast.makeText(this, "Please grant Microphone permission first", Toast.LENGTH_SHORT).show()
            return
        }

        if (!Settings.canDrawOverlays(this)) {
            openOverlaySettings()
            Toast.makeText(this, "Please allow Display over other apps", Toast.LENGTH_SHORT).show()
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        val intent = Intent(this, QuickBallService::class.java)
        ContextCompat.startForegroundService(this, intent)
        btnToggleBall.postDelayed({ refreshUi() }, 300L)
        Toast.makeText(
            this,
            "Quick Ball started! Tap to speak, long-press to toggle EN/HI.",
            Toast.LENGTH_LONG
        ).show()
    }

    private fun notifyRunningServiceLang(lang: AsrLanguage) {
        if (!QuickBallService.isRunning) return
        val intent = Intent(this, QuickBallService::class.java).apply {
            action = QuickBallService.ACTION_SET_LANGUAGE
            putExtra(QuickBallService.EXTRA_LANG, lang.code)
        }
        startService(intent)
    }

    private fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
}
