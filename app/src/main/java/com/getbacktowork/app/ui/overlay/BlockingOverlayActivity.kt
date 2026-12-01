package com.getbacktowork.app.ui.overlay

import android.content.Intent
import android.os.Bundle
import android.provider.MediaStore
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.getbacktowork.app.data.AppRepository
import com.getbacktowork.app.data.FocusSessionManager
import com.getbacktowork.app.ui.MainActivity
import com.getbacktowork.app.ui.launcher.MinimalistHomeContent
import com.getbacktowork.app.ui.theme.GetBackToWorkTheme
import kotlinx.coroutines.delay

/**
 * Guard overlay displayed when a blocked app, browser domain, or Settings tamper screen
 * is intercepted during active Focus or Cold Turkey mode.
 *
 * Reuses the exact unified [MinimalistHomeContent] so Focus and Ultra Focus transform the
 * existing Minimalist Homescreen cleanly instead of spawning an older separate app menu.
 */
class BlockingOverlayActivity : ComponentActivity() {

    private lateinit var sessionManager: FocusSessionManager
    private var blockedNoticeState by mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        sessionManager = FocusSessionManager.getInstance(this)
        blockedNoticeState = resolveBlockedNotice(intent)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (sessionManager.shouldBlockApps()) {
                    if (sessionManager.isStrictMode() || sessionManager.isUltraFocusActive()) {
                        return
                    }
                } else {
                    finish()
                }
            }
        })

        setContent {
            GetBackToWorkTheme {
                val lifecycleOwner = LocalLifecycleOwner.current
                val sessionState by sessionManager.sessionState.collectAsState()
                val ultraFocusState by sessionManager.ultraFocusStateFlow.collectAsState()
                val notice = blockedNoticeState

                LaunchedEffect(lifecycleOwner) {
                    lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                        while (true) {
                            sessionManager.refreshState()
                            sessionManager.refreshUltraFocusState()
                            sessionManager.refreshScheduleState()
                            if (!sessionManager.shouldBlockApps()) {
                                finish()
                                break
                            }
                            delay(1000L)
                        }
                    }
                }

                LaunchedEffect(sessionState.isActive, ultraFocusState.isEnabled) {
                    if (!sessionManager.shouldBlockApps()) {
                        finish()
                    }
                }

                MinimalistHomeContent(
                    sessionManager = sessionManager,
                    blockedNotice = notice,
                    onOpenDashboard = {
                        startActivity(Intent(this, MainActivity::class.java))
                    },
                    onOpenPhone = { openPhoneApp() },
                    onOpenCamera = { openCameraApp() },
                    onLaunchApp = { app -> AppRepository.launchApp(this, app) }
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        blockedNoticeState = resolveBlockedNotice(intent)
    }

    override fun onResume() {
        super.onResume()
        sessionManager.refreshState()
        sessionManager.refreshUltraFocusState()
        if (!sessionManager.shouldBlockApps()) {
            finish()
        }
    }

    private fun resolveBlockedNotice(intent: Intent?): String? {
        val isSettings = intent?.getBooleanExtra(EXTRA_IS_SETTINGS, false) == true
        if (isSettings) {
            return "Error: GetBackToWork cannot be uninstalled or disabled in Settings."
        }
        val pkg = intent?.getStringExtra(EXTRA_BLOCKED_PACKAGE)?.trim().orEmpty()
        if (pkg.isEmpty()) return null
        val label = rememberAppLabel(pkg)
        return "Blocked $label during lock."
    }

    private fun rememberAppLabel(pkg: String): String {
        return try {
            val info = packageManager.getApplicationInfo(pkg, 0)
            packageManager.getApplicationLabel(info).toString()
        } catch (_: Exception) {
            pkg.substringAfterLast(".").replaceFirstChar { it.uppercase() }
        }
    }

    private fun openPhoneApp() {
        try {
            lastLaunchedAllowedTime = System.currentTimeMillis()
            startActivity(Intent(Intent.ACTION_DIAL).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            })
        } catch (_: Exception) {
        }
    }

    private fun openCameraApp() {
        try {
            lastLaunchedAllowedTime = System.currentTimeMillis()
            startActivity(Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            })
        } catch (_: Exception) {
        }
    }

    companion object {
        const val EXTRA_BLOCKED_PACKAGE = "extra_blocked_package"
        const val EXTRA_IS_SETTINGS = "extra_is_settings"

        @Volatile
        var lastLaunchedAllowedTime: Long = 0L

        @Volatile
        var lastCooldownGrantPackage: String? = null

        @Volatile
        var lastCooldownGrantTime: Long = 0L

        @Volatile
        var isCooldownPromptVisible: Boolean = false
    }
}
