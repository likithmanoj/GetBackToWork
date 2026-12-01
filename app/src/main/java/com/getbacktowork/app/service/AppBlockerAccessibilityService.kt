package com.getbacktowork.app.service

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.getbacktowork.app.R
import com.getbacktowork.app.data.FocusSessionManager
import com.getbacktowork.app.ui.overlay.BlockingOverlayActivity
import com.getbacktowork.app.ui.overlay.CooldownPromptActivity
import com.getbacktowork.app.ui.overlay.HolidayInterrupterActivity
import com.getbacktowork.app.ui.overlay.ReelsFloatingCounterOverlay
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class AppBlockerAccessibilityService : AccessibilityService() {

    private lateinit var sessionManager: FocusSessionManager
    private val launcherPackages = mutableSetOf<String>()
    private var lastBlockedPackage: String? = null
    private var lastBlockedTimestamp: Long = 0L

    private var lastScrollTimestamp: Long = 0L
    private var lastContentScanTimestamp: Long = 0L
    private var wasInShortsPlayer: Boolean = false
    private var lastShortSignature: String = ""
    private var lastCountedShortSignature: String = ""
    private var lastShortsSeenTimestamp: Long = 0L
    private var lastShortsPackage: String = ""
    private var nonShortsConfirmCount: Int = 0
    private var firstNonShortsConfirmTimestamp: Long = 0L
    private var activeLongVideoPackage: String? = null
    private var lastLongVideoMinuteTimestamp: Long = 0L
    private var lastCooldownPromptPackage: String? = null
    private var lastCooldownPromptTimestamp: Long = 0L
    private var lastForegroundApp: String? = null
    private var lastForegroundTimestamp: Long = 0L
    private var lastTrackedIdleApp: String? = null
    private var lastCapInterruptPkg: String? = null
    private var lastCapInterruptTimestamp: Long = 0L
    private var lastScreenMinuteTimestamp: Long = 0L
    private var lastInterruptedTimestamp: Long = 0L
    private var lastSurgicalToastTimestamp: Long = 0L
    private var lastBrowserBlockKey: String? = null
    private var lastBrowserBlockTimestamp: Long = 0L
    private var browserBlockInFlightUntil: Long = 0L
    private var lastSettingsScanTimestamp: Long = 0L
    private var lastUninstallBlockTimestamp: Long = 0L
    private var lastSelfUninstallTouchTimestamp: Long = 0L
    private val lastSettingsClassByPkg = mutableMapOf<String, String>()
    private val lastBrowserUrlByPkg = mutableMapOf<String, String>()
    private var trackedForegroundPkg: String? = null
    private var trackedForegroundSinceMs: Long = 0L
    private val appRemainderMsByPkg = mutableMapOf<String, Long>()
    private var reelsOverlay: ReelsFloatingCounterOverlay? = null

    private val serviceScope = CoroutineScope(Dispatchers.Main + Job())
    private var tickerJob: Job? = null
    private var settingsCheckJob: Job? = null
    private var trailingScanJob: Job? = null
    private var browserCloseTabJob: Job? = null

    companion object {
        private const val TAG = "GetBackToWork"
        private const val SHIELD_PAUSE_CHANNEL_ID = "shield_pause_channel"
        private const val SHIELD_PAUSE_NOTIFICATION_ID = 1003

        @Volatile
        private var activeInstance: AppBlockerAccessibilityService? = null

        /** Single source of truth checking whether GetBackToWork's AccessibilityService is active. */
        fun isAccessibilityServiceEnabled(context: Context): Boolean {
            val am = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager ?: return false
            val enabledServices = am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
            return enabledServices.any { it.resolveInfo?.serviceInfo?.packageName == context.packageName }
        }

        /** Opens Android's Accessibility Settings so the user can toggle the shield back on in one tap. */
        fun openAccessibilitySettings(context: Context) {
            try {
                context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK
                })
            } catch (_: Exception) {
                try {
                    context.startActivity(Intent(Settings.ACTION_SETTINGS).apply {
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK
                    })
                } catch (_: Exception) {
                }
            }
        }

        /**
         * Disables this AccessibilityService cleanly via API 24+ `disableSelf()` when unlocked so
         * UPI/banking apps (e.g. BHIM) don't block access, and posts a quick re-enable notification.
         */
        fun pauseForBanking(context: Context): Boolean {
            val sessionManager = FocusSessionManager.getInstance(context)
            if (!sessionManager.canPauseAccessibilityForBanking()) {
                return false
            }
            val service = activeInstance
            if (service == null) {
                sessionManager.setAccessibilityPausedForBanking(false)
                cancelBankingPauseNotification(context)
                return false
            }
            if (!sessionManager.setAccessibilityPausedForBanking(true)) {
                return false
            }
            return try {
                service.disableSelf()
                activeInstance = null
                sessionManager.recordShieldDiagnostic(
                    "BANKING_PAUSE",
                    context.packageName,
                    "Accessibility disabled by user for UPI/banking"
                )
                postBankingPauseNotification(context)
                true
            } catch (_: Exception) {
                sessionManager.setAccessibilityPausedForBanking(false)
                cancelBankingPauseNotification(context)
                false
            }
        }

        fun cancelBankingPauseNotification(context: Context) {
            try {
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                nm?.cancel(SHIELD_PAUSE_NOTIFICATION_ID)
            } catch (_: Exception) {
            }
        }

        private fun postBankingPauseNotification(context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                return
            }
            try {
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
                val channel = NotificationChannel(
                    SHIELD_PAUSE_CHANNEL_ID,
                    "Banking Pause Reminder",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "Quick shortcut to re-enable Focus Shield after banking/UPI payments"
                }
                nm.createNotificationChannel(channel)

                val settingsIntent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK
                }
                val pendingIntent = PendingIntent.getActivity(
                    context,
                    SHIELD_PAUSE_NOTIFICATION_ID,
                    settingsIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )

                val notification = NotificationCompat.Builder(context, SHIELD_PAUSE_CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_quick_tile)
                    .setContentTitle("Focus Shield paused for banking/UPI")
                    .setContentText("Tap here after your payment to re-enable Accessibility.")
                    .setOngoing(false)
                    .setAutoCancel(false)
                    .setContentIntent(pendingIntent)
                    .build()
                nm.notify(SHIELD_PAUSE_NOTIFICATION_ID, notification)
            } catch (_: SecurityException) {
            } catch (_: Exception) {
            }
        }

        private val ADULT_DOMAINS = listOf(
            "pornhub", "xvideos", "xnxx", "redtube", "youporn",
            "erome", "onlyfans", "chaturbate", "cam4", "hentai",
            "xhamster", "tube8", "beeg", "spankbang", "brazzers",
            "redgifs", "stripchat", "camsoda", "bongacams", "eporner",
            "tnaflix", "drtuber", "xtube", "keezmovies", "motherless",
            "nhentai", "rule34", "hanime", "missav", "javhd",
            "hqporner", "daftsex", "sex.com", "txxx", "xnxx2"
        )

        /** Checks whether a URL or page title contains a known explicit/adult domain signal. */
        fun findAdultDomainMatch(urlOrTitle: String): String? {
            val lower = urlOrTitle.lowercase().trim()
            if (lower.isEmpty()) return null
            return ADULT_DOMAINS.firstOrNull { lower.contains(it) }
        }

        private val TAMPER_CLASS_KEYWORDS = listOf(
            "accessibility",
            "deviceadmin",
            "appinfodashboard",
            "installedappdetails",
            "applicationdetails",
            "manageapplications",
            "manageoverlaypermission",
            "notificationaccess",
            "usageaccess",
            "datetimesettings",
            "runningservices",
            "runningprocesses"
        )

        private val TAMPER_TITLE_KEYWORDS = listOf(
            "accessibility",
            "installed services",
            "downloaded apps",
            "downloaded services",
            "device admin",
            "phone administrators",
            "app admin",
            "app info",
            "appear on top",
            "display over other apps",
            "notification access",
            "usage data access",
            "running services",
            "date and time",
            "date & time",
            "set date",
            "set time",
            "getbacktowork",
            "get back to work"
        )

        private val TAMPER_BODY_KEYWORDS = listOf(
            "getbacktowork",
            "get back to work",
            "com.getbacktowork",
            "force stop",
            "deactivate this device admin",
            "deactivate and uninstall",
            "uninstall updates"
        )

        fun isTamperSettingsMatch(
            className: String,
            headerTitleText: String,
            bodyNodeText: String = ""
        ): Boolean {
            val lowerClass = className.lowercase()
            if (TAMPER_CLASS_KEYWORDS.any { lowerClass.contains(it) }) {
                return true
            }

            val lowerHeader = headerTitleText.lowercase()
            if (TAMPER_TITLE_KEYWORDS.any { lowerHeader.contains(it) }) {
                return true
            }

            val lowerBody = bodyNodeText.lowercase()
            if (lowerBody.isNotEmpty() && TAMPER_BODY_KEYWORDS.any { lowerBody.contains(it) }) {
                return true
            }

            return false
        }

        /**
         * Detects when Settings -> App Info for GetBackToWork, Package Installer uninstall confirmation
         * for GetBackToWork, or Launcher uninstall prompt is open so it can be rejected immediately.
         */
        fun isSelfUninstallOrAppInfoScreen(
            className: String,
            headerAndBodyText: String,
            isSettingsPkg: Boolean,
            isInstallerPkg: Boolean,
            isLauncherPkg: Boolean,
            recentSelfAppInfoMsAgo: Long = Long.MAX_VALUE,
            isDeviceAdminActive: Boolean = false,
            packageName: String = "",
            isVendingPkg: Boolean = false
        ): Boolean {
            val lowerClass = className.lowercase()
            val lowerText = headerAndBodyText.lowercase()
            val mentionsSelf = lowerText.contains("getbacktowork") ||
                lowerText.contains("get back to work") ||
                lowerText.contains("com.getbacktowork")

            if (isInstallerPkg) {
                val hasUninstallPrompt = lowerText.contains("uninstall") ||
                    lowerText.contains("delete this app") ||
                    lowerText.contains("remove this app") ||
                    lowerText.contains("deactivate")
                if (hasUninstallPrompt && (mentionsSelf || recentSelfAppInfoMsAgo in 0L..20_000L)) {
                    return true
                }
                return mentionsSelf
            }

            if (isVendingPkg) {
                val hasVendingUninstallPrompt = (lowerText.contains("uninstall") && lowerText.contains("cancel")) ||
                    lowerText.contains("uninstall this app") ||
                    lowerText.contains("deactivate")
                return mentionsSelf && hasVendingUninstallPrompt
            }

            if (isSettingsPkg) {
                if (lowerClass.contains("settingshomepageactivity")) return false

                if (!lowerClass.contains("installedappdetails") &&
                    !lowerText.contains("force stop") &&
                    (lowerClass.contains("deviceadmin") ||
                        (lowerText.contains("device admin") &&
                            (lowerText.contains("activate") || lowerText.contains("deactivate")) &&
                            !lowerText.contains("deactivate and uninstall") &&
                            !lowerText.contains("deactivate & uninstall") &&
                            !lowerText.contains("is a device admin app")))
                ) {
                    if (!mentionsSelf) return false
                    // Allow initial activation ("Activate") when Device Admin is not yet armed; block any deactivation or active-admin tamper.
                    return isDeviceAdminActive || lowerText.contains("deactivate") || lowerText.contains("remove")
                }

                val hasUninstallConfirmDialog = lowerText.contains("deactivate and uninstall") ||
                    lowerText.contains("deactivate & uninstall") ||
                    lowerText.contains("is a device admin app") ||
                    lowerText.contains("want to uninstall") ||
                    ((lowerText.contains("uninstall this app") ||
                        lowerText.contains("deactivate") ||
                        (lowerText.contains("uninstall") && !lowerText.contains("anti-uninstall"))) &&
                        lowerText.contains("cancel"))
                if (hasUninstallConfirmDialog && (mentionsSelf || recentSelfAppInfoMsAgo in 0L..20_000L)) {
                    return true
                }

                if (!mentionsSelf) return false

                val isSamsungAccessibilityPkg = packageName.lowercase().startsWith("com.samsung.accessibility")
                val isAppInfoClass = lowerClass.contains("appinfo") ||
                    lowerClass.contains("installedappdetails") ||
                    lowerClass.contains("applicationdetails") ||
                    lowerClass.contains("accessibility") ||
                    isSamsungAccessibilityPkg
                val isAppInfoOrTamperScreen = lowerText.contains("app info") ||
                    lowerText.contains("application info") ||
                    lowerText.contains("uninstall") ||
                    lowerText.contains("force stop") ||
                    lowerText.contains("deactivate") ||
                    lowerText.contains("device admin") ||
                    lowerText.contains("use getbacktowork") ||
                    lowerText.contains("getbacktowork shortcut") ||
                    lowerText.contains("accessibility service") ||
                    lowerText.contains("installed apps") ||
                    lowerText.contains("installed services") ||
                    lowerText.contains("downloaded services")
                val isPermittedSubscreenOnly =
                    !isAppInfoClass &&
                        !isAppInfoOrTamperScreen &&
                        (lowerText.contains("battery usage") || lowerText.contains("allow restricted settings"))
                return (isAppInfoClass || isAppInfoOrTamperScreen) && !isPermittedSubscreenOnly
            }

            if (isLauncherPkg) {
                return mentionsSelf && (
                    lowerText.contains("uninstall getbacktowork") ||
                        lowerText.contains("uninstall \"getbacktowork\"") ||
                        ((lowerText.contains("uninstall") ||
                            lowerText.contains("deactivate") ||
                            lowerText.contains("delete this app") ||
                            lowerText.contains("remove this app")) && lowerText.contains("cancel"))
                    )
            }

            return false
        }

        private val YT_PLAYER_IDS = listOf(
            "reel_recycler", "reel_player_page_container", "reel_player_overlay",
            "reel_watch_fragment_root", "reel_watch_player", "shorts_container",
            "shorts_player_view", "reel_progress_bar", "reel_scrubber", "reel_player"
        )

        private val IG_REELS_IDS = listOf(
            "clips_viewer_view_pager", "clips_video_container", "clips_viewer_root",
            "clips_viewer", "clips_ufi", "clips_author", "reels_viewer"
        )

        private val FB_REELS_IDS = listOf(
            "reels_viewer", "fb_shorts_viewer", "reels_player", "reel_player"
        )

        private val SNAP_SPOTLIGHT_IDS = listOf(
            "spotlight_view", "spotlight_player", "spotlight_chrome"
        )

        private val YT_WATCH_PLAYER_IDS = listOf(
            "next_gen_watch_layout", "watch_player", "watch_while_time_bar",
            "player_control_play_pause", "fullscreen_button", "player_fragment_container",
            "time_bar", "player_view"
        )

        private val STREAMING_APP_PACKAGES = listOf(
            "netflix", "hotstar", "jio.media.ondemand", "primevideo", "amazon.avod",
            "twitch", "sonyliv", "graymatrix.did", "crunchyroll", "dailymotion",
            "vimeo", "mxtech.videoplayer"
        )

        fun isLongFormVideoSignals(
            packageName: String,
            viewIds: Collection<String>,
            labels: Collection<String>,
            url: String? = null
        ): Boolean {
            if (isShortsOrReelsSignals(packageName, viewIds, labels, url)) {
                return false
            }
            val lowerPkg = packageName.lowercase()
            if (STREAMING_APP_PACKAGES.any { lowerPkg.contains(it) }) {
                return true
            }
            val lowerIds = viewIds.map { it.lowercase() }
            val lowerLabels = labels.map { it.lowercase() }
            return when (lowerPkg) {
                "com.google.android.youtube" -> {
                    val isMiniPlayer = lowerLabels.any {
                        it.contains("close miniplayer") || it.contains("expand miniplayer")
                    }
                    if (isMiniPlayer) return false
                    val hasWatchId = lowerIds.any { id -> YT_WATCH_PLAYER_IDS.any { target -> id.contains(target) } }
                    val hasWatchLabel = lowerLabels.any {
                        it.contains("enter fullscreen") ||
                            it.contains("exit fullscreen") ||
                            it.contains("playback speed") ||
                            it.contains("minimize player")
                    }
                    val isHomeSearch = lowerLabels.any { it.contains("search youtube") } && !hasWatchLabel
                    hasWatchLabel || (hasWatchId && !isHomeSearch)
                }
                else -> {
                    val lowerUrl = url?.lowercase().orEmpty()
                    lowerUrl.contains("youtube.com/watch") ||
                        lowerUrl.contains("youtu.be/") ||
                        lowerUrl.contains("netflix.com/watch") ||
                        lowerUrl.contains("hotstar.com/") ||
                        lowerUrl.contains("primevideo.com") ||
                        lowerUrl.contains("twitch.tv/")
                }
            }
        }

        fun isShortsOrReelsSignals(
            packageName: String,
            viewIds: Collection<String>,
            labels: Collection<String>,
            url: String? = null
        ): Boolean {
            val lowerPkg = packageName.lowercase()
            if (lowerPkg == "com.zhiliaoapp.musically" || lowerPkg == "com.ss.android.ugc.trill") {
                return true
            }

            val lowerIds = viewIds.map { it.lowercase() }
            val lowerLabels = labels.map { it.lowercase() }

            return when (lowerPkg) {
                "com.google.android.youtube" -> {
                    if (lowerIds.any { id -> YT_PLAYER_IDS.any { target -> id.contains(target) } }) {
                        return true
                    }
                    val hasRemix = lowerLabels.any { it == "remix" || it.contains("remix this") || it.contains("shorts remix") }
                    val hasReaction = lowerLabels.any {
                        it.contains("dislike this video") || it.contains("like this video") || it == "dislike"
                    }
                    val hasComments = lowerLabels.any { it == "comments" || it.contains("open comments") || it.contains("view comments") }
                    val hasWatchFullscreen = lowerLabels.any {
                        it.contains("enter fullscreen") || it.contains("exit fullscreen") || it.contains("minimize player")
                    }
                    (hasRemix && (hasReaction || hasComments) && !hasWatchFullscreen) ||
                        (hasReaction && hasComments && !hasWatchFullscreen && lowerLabels.none { it.contains("search youtube") })
                }
                "com.instagram.android", "com.instagram.lite" -> {
                    if (lowerIds.any { id -> IG_REELS_IDS.any { target -> id.contains(target) } }) {
                        return true
                    }
                    val notFeedOrDm = lowerLabels.none {
                        it.contains("your story") || it.contains("search and explore")
                    }
                    if (notFeedOrDm && lowerIds.any { it.contains("clips_") || it.contains("reels_") }) {
                        return true
                    }
                    val hasAudioCue = lowerLabels.any {
                        it.contains("original audio") || it.contains("use audio") || it.contains("reels camera")
                    }
                    val hasReelsActions = lowerLabels.any { it.contains("like") } && lowerLabels.any { it.contains("comment") }
                    hasAudioCue && hasReelsActions && notFeedOrDm
                }
                "com.facebook.katana", "com.facebook.lite" -> {
                    if (lowerIds.any { id -> FB_REELS_IDS.any { target -> id.contains(target) } }) {
                        return true
                    }
                    val hasReelsCue = lowerLabels.any {
                        it == "reels" || it.contains("original audio") || it.contains("remix this reel")
                    }
                    val hasComment = lowerLabels.any { it.contains("comment") }
                    val notNewsFeed = lowerLabels.none {
                        it.contains("what's on your mind") || it.contains("create post")
                    }
                    hasReelsCue && hasComment && notNewsFeed
                }
                "com.snapchat.android" -> {
                    if (lowerIds.any { id -> SNAP_SPOTLIGHT_IDS.any { target -> id.contains(target) } }) {
                        return true
                    }
                    lowerLabels.any { it.contains("spotlight") } &&
                        lowerLabels.any { it.contains("remix") || it.contains("comment") || it.contains("share") }
                }
                else -> {
                    val lowerUrl = url?.lowercase().orEmpty()
                    lowerUrl.contains("/shorts") ||
                        lowerUrl.contains("/reel") ||
                        lowerUrl.contains("/reels") ||
                        lowerUrl.contains("tiktok.com") ||
                    lowerUrl.contains("snapchat.com/spotlight")
                }
            }
        }

        fun isYouTubeHomeFeedSignals(
            packageName: String,
            viewIds: Collection<String>,
            labels: Collection<String>,
            selectedLabels: Collection<String>
        ): Boolean {
            if (packageName.lowercase() != "com.google.android.youtube") return false
            if (isShortsOrReelsSignals(packageName, viewIds, labels, null)) return false
            if (isLongFormVideoSignals(packageName, viewIds, labels, null)) return false

            val lowerIds = viewIds.map { it.lowercase() }
            if (lowerIds.any { it.contains("search_edit_text") || it.contains("search_results") }) {
                return false
            }
            val lowerSel = selectedLabels.map { it.lowercase() }
            if (lowerSel.any { it == "subscriptions" || it == "you" || it == "library" }) {
                return false
            }
            return lowerSel.any { it == "home" }
        }

        fun isInstagramExploreSignals(
            packageName: String,
            viewIds: Collection<String>,
            labels: Collection<String>,
            selectedLabels: Collection<String>
        ): Boolean {
            val lowerPkg = packageName.lowercase()
            if (lowerPkg != "com.instagram.android" && lowerPkg != "com.instagram.lite") return false
            if (isShortsOrReelsSignals(packageName, viewIds, labels, null)) return false

            val lowerIds = viewIds.map { it.lowercase() }
            val lowerLabels = labels.map { it.lowercase() }
            val lowerSel = selectedLabels.map { it.lowercase() }

            if (lowerIds.any { it.contains("direct_inbox") || it.contains("direct_thread") }) {
                return false
            }
            return lowerSel.any { it.contains("search and explore") || it == "explore" } ||
                lowerIds.any {
                    it.contains("explore_grid") ||
                        it.contains("discovery_grid") ||
                        it.contains("search_explore_recycler")
                } ||
                (lowerLabels.any { it.contains("search and explore") } && lowerIds.any { it.contains("discovery") })
        }

        fun isSocialAlgorithmicFeedSignals(
            packageName: String,
            viewIds: Collection<String>,
            labels: Collection<String>,
            selectedLabels: Collection<String>
        ): Boolean {
            val lowerPkg = packageName.lowercase()
            val lowerIds = viewIds.map { it.lowercase() }
            val lowerSel = selectedLabels.map { it.lowercase() }

            return when (lowerPkg) {
                "com.twitter.android" -> lowerSel.any { it == "for you" }
                "com.linkedin.android" -> {
                    val onSafeTab = lowerSel.any {
                        it.contains("messaging") || it.contains("jobs") || it.contains("network") || it.contains("notifications")
                    }
                    !onSafeTab && (lowerSel.any { it == "home" } || lowerIds.any { it.contains("feed_recycler") || it.contains("feed_list") })
                }
                else -> false
            }
        }

        private val BROWSER_URL_BAR_VIEW_IDS = listOf(
            "com.android.chrome:id/url_bar",
            "com.chrome.beta:id/url_bar",
            "com.chrome.dev:id/url_bar",
            "com.chrome.canary:id/url_bar",
            "com.android.chrome:id/search_box_text",
            "com.sec.android.app.sbrowser:id/location_bar_edit_text",
            "com.sec.android.app.sbrowser.beta:id/location_bar_edit_text",
            "com.brave.browser:id/url_bar",
            "org.mozilla.firefox:id/url_bar_title",
            "org.mozilla.firefox:id/mozac_browser_toolbar_url_view",
            "com.microsoft.emmx:id/url_bar",
            "com.opera.browser:id/url_field",
            "com.duckduckgo.mobile.android/omnibarTextInput".replace("/", ":id/"),
            "com.vivaldi.browser:id/url_bar",
            "com.kiwibrowser.browser:id/url_bar"
        )

        /** Extracts normalized lowercase host from a browser URL bar string, ignoring multi-word searches. */
        fun extractNormalizedHost(url: String?): String? {
            val raw = url?.trim()?.lowercase().orEmpty()
            if (raw.isEmpty()) return null
            if (raw.contains(" ") && !raw.startsWith("http://") && !raw.startsWith("https://")) {
                return null
            }
            val withoutScheme = raw
                .removePrefix("view-source:")
                .removePrefix("https://")
                .removePrefix("http://")
            val authority = withoutScheme.substringAfter("@", withoutScheme)
            val host = authority
                .substringBefore("/")
                .substringBefore("?")
                .substringBefore("#")
                .substringBefore(":")
                .removePrefix("www.")
                .trimEnd('.')
            if (host.isEmpty() || !host.contains(".")) return null
            return host
        }

        fun matchesBlockedDomain(
            url: String?,
            blockedDomains: Collection<String>,
            blockShortUrls: Boolean
        ): String? {
            val lowerUrl = url?.lowercase()?.trim().orEmpty()
            if (lowerUrl.isEmpty()) return null
            val host = extractNormalizedHost(lowerUrl)
            if (blockShortUrls && (
                lowerUrl.contains("/shorts") ||
                    lowerUrl.contains("/reel") ||
                    lowerUrl.contains("/reels") ||
                    host == "tiktok.com" ||
                    host?.endsWith(".tiktok.com") == true ||
                    (host?.endsWith("snapchat.com") == true && lowerUrl.contains("/spotlight"))
                )
            ) {
                return "short-form video"
            }
            for (rawDomain in blockedDomains) {
                val domain = rawDomain.lowercase().trim().removePrefix("www.")
                if (domain.isEmpty()) continue
                if (domain.contains("/")) {
                    val domainHost = domain.substringBefore("/")
                    val domainPath = "/" + domain.substringAfter("/")
                    if (host != null && (host == domainHost || host.endsWith(".$domainHost")) && lowerUrl.contains(domainPath)) {
                        return domain
                    }
                } else if (host != null && (host == domain || host.endsWith(".$domain"))) {
                    return domain
                }
            }
            return null
        }

        /** Matches singular tab-close menu items while rejecting plural "Close all tabs" actions. */
        fun isSingleTabCloseMenuLabel(text: String?, contentDesc: String?): Boolean {
            for (raw in listOf(text, contentDesc)) {
                val normalized = raw?.trim()?.lowercase()?.replace(Regex("\\s+"), " ").orEmpty()
                if (normalized == "close tab" || normalized == "close current tab") {
                    return true
                }
            }
            return false
        }

        /**
         * Scans all visible application window packages (including Split-Screen & Picture-in-Picture
         * floating windows) to detect disallowed apps running alongside allowed screens.
         */
        fun findDisallowedVisibleWindowPackage(
            visibleAppWindowPackages: Collection<String>,
            selfPackageName: String,
            isLauncherCheck: (String) -> Boolean,
            isAllowedCheck: (String) -> Boolean
        ): String? {
            for (rawPkg in visibleAppWindowPackages) {
                val pkg = rawPkg.trim()
                if (pkg.isEmpty() || pkg == selfPackageName || pkg == "com.android.systemui") continue
                if (isLauncherCheck(pkg)) continue
                if (!isAllowedCheck(pkg)) {
                    return pkg
                }
            }
            return null
        }

        /** Packages representing edge bars, payment swipe hints, or floating OS overlays rather than foreground app switches. */
        fun isTransientOverlayPackage(packageName: String): Boolean {
            val lower = packageName.lowercase()
            return lower == "com.android.systemui" ||
                lower == "com.samsung.android.spay.pay.hintservice" ||
                lower.contains("spay.pay.hintservice") ||
                lower.contains("cocktailbarservice") ||
                lower.contains("honeyspace.edge") ||
                lower.contains("edgescreen") ||
                lower.contains("aodservice") ||
                lower.contains("screenshot") ||
                lower.contains("bixby")
        }

        /**
         * Determines whether the Shorts/Reels overlay should genuinely hide inside the same app.
         * Never hides on sparse/partial frames; requires >= 2 full-tree non-Shorts confirmations
         * spaced >= 900ms apart (or an unambiguous DMs/Search/Subscriptions view).
         */
        fun evaluateNonShortsExit(
            sameShortsApp: Boolean,
            wasInShortsPlayer: Boolean,
            isShortCandidate: Boolean,
            isSwitchToOtherApp: Boolean,
            hasRichTree: Boolean,
            explicitlySafeNonShortsTab: Boolean,
            prevConfirmCount: Int,
            firstConfirmTs: Long,
            nowMs: Long
        ): Triple<Boolean, Int, Long> {
            if (!isShortCandidate || isSwitchToOtherApp || !sameShortsApp) {
                return Triple(true, 0, 0L)
            }
            if (!wasInShortsPlayer) {
                return Triple(true, 0, 0L)
            }
            if (!hasRichTree) {
                // Sparse/partial subtree update while playing video: keep existing confirmation state untouched
                return Triple(false, prevConfirmCount, firstConfirmTs)
            }
            if (explicitlySafeNonShortsTab) {
                return Triple(true, 0, 0L)
            }
            val nextCount = prevConfirmCount + 1
            val anchorTs = if (firstConfirmTs > 0L) firstConfirmTs else nowMs
            val confirmed = nextCount >= 2 && (nowMs - anchorTs) >= 900L
            return if (confirmed) {
                Triple(true, 0, 0L)
            } else {
                Triple(false, nextCount, anchorTs)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        sessionManager = FocusSessionManager.getInstance(this)
        reelsOverlay = ReelsFloatingCounterOverlay(this)
        lastScreenMinuteTimestamp = System.currentTimeMillis()
        loadLauncherPackages()
        startHolidayTimeTicker()
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        activeInstance = this
        sessionManager.setAccessibilityPausedForBanking(false)
        cancelBankingPauseNotification(this)
        Log.i(TAG, "SHIELD_CONNECTED: antiUninstall=${sessionManager.isAntiUninstallGuardEnabled()} blocking=${sessionManager.shouldBlockApps()}")
        sessionManager.recordShieldDiagnostic(
            "SHIELD_ACTIVE",
            packageName,
            "Accessibility service connected"
        )
    }

    override fun onUnbind(intent: Intent?): Boolean {
        if (activeInstance === this) {
            activeInstance = null
        }
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (activeInstance === this) {
            activeInstance = null
        }
        tickerJob?.cancel()
        settingsCheckJob?.cancel()
        trailingScanJob?.cancel()
        browserCloseTabJob?.cancel()
        serviceScope.cancel()
        reelsOverlay?.destroy()
        reelsOverlay = null
        super.onDestroy()
    }

    /**
     * Continuous background ticker:
     * 1. Tracks active screen-on time across idle, Travel, and Holiday modes (capped below daily goal).
     * 2. Eliminates leisure time-tracking undercount on full-length videos (YouTube / Netflix / Hotstar).
     * 3. Dismisses floating Reels pill immediately if the screen turns off.
     */
    private fun startHolidayTimeTicker() {
        tickerJob?.cancel()
        tickerJob = serviceScope.launch {
            while (isActive) {
                delay(20000L) // Check every 20 seconds
                val isInteractive = (getSystemService(Context.POWER_SERVICE) as? PowerManager)?.isInteractive == true
                val now = System.currentTimeMillis()
                if (!isInteractive) {
                    flushTrackedForegroundAppMinutes(null, now)
                    lastForegroundTimestamp = now
                    lastScreenMinuteTimestamp = now
                    lastLongVideoMinuteTimestamp = now
                    activeLongVideoPackage = null
                    lastForegroundApp = null
                    lastTrackedIdleApp = null
                    reelsOverlay?.hide()
                } else {
                    flushTrackedForegroundAppMinutes(trackedForegroundPkg, now)
                    if (sessionManager.shouldBlockApps()) {
                        checkMultiWindowViolationDuringFocus()
                    }
                    if (lastScreenMinuteTimestamp == 0L) {
                        lastScreenMinuteTimestamp = now
                    } else if (now - lastScreenMinuteTimestamp >= 60000L) {
                        val elapsedScreenMins = ((now - lastScreenMinuteTimestamp) / 60000L).toInt()
                        lastScreenMinuteTimestamp = now - ((now - lastScreenMinuteTimestamp) % 60000L)
                        val fgApp = lastForegroundApp
                        val inBlockingMode = sessionManager.shouldBlockApps()
                        val isSelf = fgApp == applicationContext.packageName
                        if (!inBlockingMode && !isSelf) {
                            val isDistracting = fgApp != null && (isLeisureApp(fgApp) || isBrowserApp(fgApp))
                            sessionManager.addScreenMinutesUsed(elapsedScreenMins, isDistracting = isDistracting)
                            if (sessionManager.isTravelModeActive()) {
                                sessionManager.addTravelScreenMinutesUsed(elapsedScreenMins)
                                if (sessionManager.isTravelLifeReminderDue()) {
                                    triggerHolidayInterrupter(HolidayInterrupterActivity.MODE_TRAVEL)
                                }
                            } else if (sessionManager.isDailyGoalCheckInDue()) {
                                triggerHolidayInterrupter(HolidayInterrupterActivity.MODE_DAILY_LIMIT)
                            }
                        }
                    }

                    val activeIdlePkg = lastForegroundApp
                    if (!sessionManager.shouldBlockApps() &&
                        activeIdlePkg != null &&
                        activeIdlePkg != applicationContext.packageName &&
                        !BlockingOverlayActivity.isCooldownPromptVisible &&
                        isActiveRootPackage(activeIdlePkg)
                    ) {
                        val domainBlock = sessionManager.getDomainBlockingAppReason(activeIdlePkg)
                        val capBreach = if (domainBlock == null) {
                            sessionManager.getAppDailyCapBreachReason(activeIdlePkg, isNewEntry = false)
                        } else null
                        if (domainBlock != null) {
                            sessionManager.recordShieldDiagnostic("DOMAIN_APP_BLOCK", activeIdlePkg, "Blocked with site ($domainBlock)")
                            launchPackageInterrupter(
                                packageName = activeIdlePkg,
                                mode = HolidayInterrupterActivity.MODE_BLOCKED_APP,
                                reason = "$domainBlock is on your blocklist"
                            )
                        } else if (capBreach != null) {
                            sessionManager.recordShieldDiagnostic("APP_DAILY_CAP", activeIdlePkg, capBreach)
                            launchPackageInterrupter(
                                packageName = activeIdlePkg,
                                mode = HolidayInterrupterActivity.MODE_APP_CAP,
                                reason = capBreach
                            )
                        } else if (sessionManager.isCooldownRequiredForPackage(activeIdlePkg) &&
                            (now - lastCooldownPromptTimestamp > 8000L)
                        ) {
                            launchCooldownPrompt(
                                packageName = activeIdlePkg,
                                nowMs = now,
                                diagCategory = "COOLDOWN_EXPIRED",
                                diagDetail = "Chosen mindful window expired"
                            )
                        }
                    }

                    if (!sessionManager.shouldBlockApps() && activeLongVideoPackage != null) {
                        if (lastLongVideoMinuteTimestamp == 0L) {
                            lastLongVideoMinuteTimestamp = now
                        } else if (now - lastLongVideoMinuteTimestamp >= 60000L) {
                            val mins = ((now - lastLongVideoMinuteTimestamp) / 60000L).toInt()
                            lastLongVideoMinuteTimestamp = now - ((now - lastLongVideoMinuteTimestamp) % 60000L)
                            sessionManager.addLongVideoMinutesUsed(mins)
                        }
                        if (!wasInShortsPlayer) {
                            updateFloatingLongVideoOverlay(true)
                        }
                    }

                    if (sessionManager.isHolidayToday()) {
                        val fgApp = lastForegroundApp
                        if (fgApp != null && isLeisureApp(fgApp) && !sessionManager.isHolidaySnoozed()) {
                            val elapsed = now - lastForegroundTimestamp
                            if (elapsed >= 60000L) {
                                val mins = (elapsed / 60000L).toInt()
                                sessionManager.addHolidayMinutesUsed(mins)
                                lastForegroundTimestamp = now - (elapsed % 60000L)
                                if (activeLongVideoPackage != null && !wasInShortsPlayer) {
                                    updateFloatingLongVideoOverlay(true)
                                }
                                if (sessionManager.isHolidayLimitReached()) {
                                    triggerHolidayInterrupter(HolidayInterrupterActivity.MODE_HOLIDAY)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return

        val eventType = event.eventType
        if (eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            eventType != AccessibilityEvent.TYPE_VIEW_SCROLLED &&
            eventType != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
            eventType != AccessibilityEvent.TYPE_VIEW_CLICKED &&
            eventType != AccessibilityEvent.TYPE_WINDOWS_CHANGED
        ) {
            return
        }

        if (eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
            if (sessionManager.shouldBlockApps()) {
                if (checkMultiWindowViolationDuringFocus()) return
            } else {
                for (visiblePkg in getVisibleApplicationWindowPackages()) {
                    val domainBlock = sessionManager.getDomainBlockingAppReason(visiblePkg)
                    if (domainBlock != null) {
                        sessionManager.recordShieldDiagnostic("DOMAIN_APP_BLOCK", visiblePkg, "Floating/PiP blocked alongside site ($domainBlock)")
                        launchPackageInterrupter(
                            packageName = visiblePkg,
                            mode = HolidayInterrupterActivity.MODE_BLOCKED_APP,
                            reason = "$domainBlock is on your blocklist"
                        )
                        return
                    }
                    val capBreach = sessionManager.getAppDailyCapBreachReason(visiblePkg, isNewEntry = false)
                    if (capBreach != null) {
                        sessionManager.recordShieldDiagnostic("APP_DAILY_CAP", visiblePkg, "Floating/PiP cap: $capBreach")
                        launchPackageInterrupter(
                            packageName = visiblePkg,
                            mode = HolidayInterrupterActivity.MODE_APP_CAP,
                            reason = capBreach
                        )
                        return
                    }
                }
            }
            // Window-change notifications (including our own floating overlay updates) don't carry
            // reliable foreground content trees; prevent overlay re-evaluation & flicker here.
            return
        }

        val packageName = event.packageName?.toString() ?: return

        // 1. Ignore our own floating overlays; only update foreground / hide Shorts pill when our real Activity opens
        if (packageName == applicationContext.packageName) {
            val className = event.className?.toString().orEmpty()
            val isAppActivity = className.startsWith("com.getbacktowork.app.")
            if (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && isAppActivity) {
                val nowSelf = System.currentTimeMillis()
                flushTrackedForegroundAppMinutes(null, nowSelf)
                lastForegroundApp = packageName
                lastForegroundTimestamp = nowSelf
                wasInShortsPlayer = false
                lastShortSignature = ""
                nonShortsConfirmCount = 0
                firstNonShortsConfirmTimestamp = 0L
                activeLongVideoPackage = null
                reelsOverlay?.hide()
                if (className.contains("MinimalistHomeActivity")) {
                    lastTrackedIdleApp = null
                }
            }
            return
        }

        // 2. Always ignore System UI (status bar, volume dialog, notification shade)
        if (packageName == "com.android.systemui") return

        if (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            flushTrackedForegroundAppMinutes(
                nextPackage = if (isLauncher(packageName) || sessionManager.isSystemFrameworkOrInputService(packageName)) null else packageName,
                now = System.currentTimeMillis()
            )
        }

        // -------------------------------------------------------------
        // 3. CHECK HIGH FOCUS & ULTRA FOCUS LOCKS
        // -------------------------------------------------------------
        if (sessionManager.shouldBlockApps()) {
            wasInShortsPlayer = false
            lastShortSignature = ""
            reelsOverlay?.hide()
            if (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                lastForegroundApp = packageName
                lastForegroundTimestamp = System.currentTimeMillis()
            }
            // Smart Settings / Package Installer Guard (check window transitions, content churn & scroll)
            if (isAlwaysBlockedInstallerOrSecurity(packageName)) {
                if ((eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
                        eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) &&
                    (sessionManager.isStrictMode() || sessionManager.isUltraFocusActive() || sessionManager.isAntiUninstallGuardEnabled())
                ) {
                    Log.d(TAG, "Blocking package installer / OEM cleaner during active focus: $packageName")
                    sessionManager.recordShieldDiagnostic("SETTINGS_TAMPER", packageName, "Blocked installer/cleaner")
                    performGlobalAction(GLOBAL_ACTION_BACK)
                    showToastThrottled("Error: GetBackToWork cannot be uninstalled.")
                    blockApp(packageName, isSettingsAttempt = true)
                }
                return
            }

            if (isSystemSettingsPackage(packageName)) {
                if ((eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
                        eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED ||
                        eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) &&
                    (sessionManager.isStrictMode() || sessionManager.isUltraFocusActive() || sessionManager.isAntiUninstallGuardEnabled())
                ) {
                    evaluateSettingsTamper(packageName, event)
                }
                return
            }

            if (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                if (checkMultiWindowViolationDuringFocus()) return

                // If user presses Home or goes to Launcher during active focus
                if (isLauncher(packageName)) {
                    if (System.currentTimeMillis() - BlockingOverlayActivity.lastLaunchedAllowedTime < 3000L) {
                        return
                    }
                    Log.d(TAG, "Launcher active during focus - showing Minimalist Launcher")
                    blockApp(packageName, isSettingsAttempt = false)
                    return
                }

                // Check whitelist (user apps + essential OS utilities, QR scanner, 2FA, biometrics, etc.)
                val isAllowed = sessionManager.isAppAllowed(packageName)
                if (!isAllowed) {
                    Log.d(TAG, "Blocking unapproved app during focus: $packageName")
                    sessionManager.recordShieldDiagnostic("APP_BLOCK", packageName, "Blocked during active Focus")
                    blockApp(packageName, isSettingsAttempt = false)
                    return
                }
            }

            if (isShortFormCandidateApp(packageName) || isBrowserApp(packageName)) {
                val nowMs = System.currentTimeMillis()
                if (eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
                    nowMs - lastContentScanTimestamp < 200L
                ) {
                    scheduleTrailingTreeScan(packageName)
                    return
                }
                lastContentScanTimestamp = nowMs
                val treeInfo = inspectActiveAppTree(packageName, event)
                if (checkBrowserGuardsWithTree(packageName, treeInfo, enforceFocusDomainBlock = true)) {
                    return
                }
                checkSurgicalShortsOrReels(packageName, treeInfo)
            }
            return
        }

        // Unconditional Anti-Uninstall Guard across Normal, Holiday & Travel modes when enabled
        if (sessionManager.isAntiUninstallGuardEnabled()) {
            val isSettingsPkg = isSystemSettingsPackage(packageName)
            val isInstallerPkg = isPackageInstallerPackage(packageName)
            val isLauncherPkg = isLauncher(packageName)
            val isVendingPkg = packageName == "com.android.vending"
            if (isSettingsPkg || isInstallerPkg || isLauncherPkg || isVendingPkg) {
                val rawClassName = event.className?.toString().orEmpty()
                if ((isSettingsPkg || isInstallerPkg) &&
                    eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
                    rawClassName.isNotEmpty()
                ) {
                    lastSettingsClassByPkg[packageName] = rawClassName
                }
                val effectiveClassName = if (
                    (isSettingsPkg || isInstallerPkg) &&
                    eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
                    (rawClassName.isEmpty() ||
                        rawClassName.startsWith("android.widget.") ||
                        rawClassName.startsWith("androidx.") ||
                        rawClassName.startsWith("com.android.internal."))
                ) {
                    lastSettingsClassByPkg[packageName].orEmpty().ifEmpty { rawClassName }
                } else {
                    rawClassName
                }

                val nowGuard = System.currentTimeMillis()
                val shouldInspectGuard = eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
                    eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED ||
                    eventType == AccessibilityEvent.TYPE_VIEW_CLICKED ||
                    (eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED && nowGuard - lastSettingsScanTimestamp >= 180L)
                if (shouldInspectGuard) {
                    lastSettingsScanTimestamp = nowGuard
                    if (evaluateUninstallProtectionOutsideFocus(
                            packageName = packageName,
                            event = event,
                            effectiveClassName = effectiveClassName,
                            isSettingsPkg = isSettingsPkg,
                            isInstallerPkg = isInstallerPkg,
                            isLauncherPkg = isLauncherPkg,
                            isVendingPkg = isVendingPkg
                        )
                    ) {
                        return
                    }
                } else if (eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
                    (isSettingsPkg || isInstallerPkg || isVendingPkg) &&
                    settingsCheckJob?.isActive != true
                ) {
                    val eventTitle = event.text.joinToString(" ") { it?.toString().orEmpty() }
                    settingsCheckJob = serviceScope.launch {
                        delay(220L)
                        if (!sessionManager.shouldBlockApps() && sessionManager.isAntiUninstallGuardEnabled()) {
                            checkUninstallProtectionWindow(
                                packageName = packageName,
                                className = effectiveClassName,
                                eventTitle = eventTitle,
                                isSettingsPkg = isSettingsPkg,
                                isInstallerPkg = isInstallerPkg,
                                isLauncherPkg = isLauncherPkg,
                                isVendingPkg = isVendingPkg,
                                event = null
                            )
                        }
                    }
                }
            }
        }

        // Normal Mode: Blocked Website<->App sync, 20m quick-use caps & ScreenZen Cooldown (relaxed on Holiday & Travel)
        if (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val nowMs = System.currentTimeMillis()
            if (isLauncher(packageName)) {
                lastTrackedIdleApp = null
            } else if (!sessionManager.isSystemFrameworkOrInputService(packageName) &&
                !isSystemSettingsPackage(packageName) &&
                !isAlwaysBlockedInstallerOrSecurity(packageName)
            ) {
                val blockedByDomain = sessionManager.getDomainBlockingAppReason(packageName)
                if (blockedByDomain != null) {
                    sessionManager.recordShieldDiagnostic(
                        "DOMAIN_APP_BLOCK",
                        packageName,
                        "Blocked alongside site ($blockedByDomain)"
                    )
                    launchPackageInterrupter(
                        packageName = packageName,
                        mode = HolidayInterrupterActivity.MODE_BLOCKED_APP,
                        reason = "$blockedByDomain is on your blocklist"
                    )
                    return
                }
                val isNewEntry = packageName != lastTrackedIdleApp
                val breachReason = sessionManager.getAppDailyCapBreachReason(packageName, isNewEntry = isNewEntry)
                if (breachReason != null) {
                    sessionManager.recordShieldDiagnostic("APP_DAILY_CAP", packageName, breachReason)
                    launchPackageInterrupter(
                        packageName = packageName,
                        mode = HolidayInterrupterActivity.MODE_APP_CAP,
                        reason = breachReason
                    )
                    return
                }
                if (sessionManager.isCooldownRequiredForPackage(packageName) &&
                    (packageName != lastCooldownPromptPackage || nowMs - lastCooldownPromptTimestamp > 1200L)
                ) {
                    launchCooldownPrompt(
                        packageName = packageName,
                        nowMs = nowMs,
                        diagCategory = "COOLDOWN_GATE",
                        diagDetail = "Mindful open delay triggered"
                    )
                    return
                }
                if (isNewEntry) {
                    val recentlyCountedByCooldown =
                        BlockingOverlayActivity.lastCooldownGrantPackage == packageName &&
                            (nowMs - BlockingOverlayActivity.lastCooldownGrantTime) < 4000L
                    if (!recentlyCountedByCooldown) {
                        sessionManager.recordAppOpen(packageName)
                    }
                    lastTrackedIdleApp = packageName
                }
            }
        }

        // Non-blocking fast exit for background content churn & transient OS overlays/IMEs
        if (isTransientOverlayPackage(packageName) || sessionManager.isSystemFrameworkOrInputService(packageName)) {
            return
        }
        val isHoliday = sessionManager.isHolidayToday()
        val isRelaxedMode = isHoliday || sessionManager.isTravelModeActive()
        val isShortCandidate = isShortFormCandidateApp(packageName)
        if (eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED && !isShortCandidate) {
            return
        }

        val now = System.currentTimeMillis()
        if (eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED && now - lastContentScanTimestamp < 220L) {
            scheduleTrailingTreeScan(packageName)
            return
        }
        if (isShortCandidate) {
            lastContentScanTimestamp = now
        }

        val treeInfo = if (isShortCandidate) inspectActiveAppTree(packageName, event) else null
        if (treeInfo != null && (isBrowserApp(packageName) || !treeInfo.urlBarText.isNullOrBlank())) {
            val browserBlocked = checkBrowserGuardsWithTree(
                packageName = packageName,
                treeInfo = treeInfo,
                enforceFocusDomainBlock = !isRelaxedMode && sessionManager.isAlwaysBlockDomainsEnabled(),
                blockShortUrlsNow = !isRelaxedMode && sessionManager.isBlockShortsInFocus() && sessionManager.isBlockShortsAlways()
            )
            if (browserBlocked) {
                wasInShortsPlayer = false
                lastShortSignature = ""
                reelsOverlay?.hide()
                return
            }
        }

        // In Everyday ("No Mode"), still enforce Surgical Feed Blockers (YT Home, IG Explore, LinkedIn/X)
        // and optionally Shorts/Reels if the user turned on Always-Block Shorts.
        if (!isHoliday && !sessionManager.isTravelModeActive()) {
            val blockedBySurgical = checkSurgicalShortsOrReels(
                packageName = packageName,
                treeInfo = treeInfo,
                blockShortsNow = sessionManager.isBlockShortsAlways(),
                blockFeedsNow = sessionManager.isAlwaysEnforceSurgicalFeedsEnabled()
            )
            if (blockedBySurgical) {
                wasInShortsPlayer = false
                lastShortSignature = ""
                activeLongVideoPackage = null
                reelsOverlay?.hide()
                return
            }
        }

        val isShortsActive = isShortCandidate && isShortsOrReelsSignals(
            packageName = packageName,
            viewIds = treeInfo?.viewIds ?: emptySet(),
            labels = treeInfo?.labels ?: emptySet(),
            url = treeInfo?.urlBarText
        )

        val isLongVideoActive = isShortCandidate && !isShortsActive && isLongFormVideoSignals(
            packageName = packageName,
            viewIds = treeInfo?.viewIds ?: emptySet(),
            labels = treeInfo?.labels ?: emptySet(),
            url = treeInfo?.urlBarText
        )

        if (!isShortCandidate && eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            wasInShortsPlayer = false
            lastShortSignature = ""
            activeLongVideoPackage = null
            reelsOverlay?.hide()
        }

        // -------------------------------------------------------------
        // 4. CHECK HOLIDAY MODE (Conscious Leisure on Days Off / Weekends)
        // -------------------------------------------------------------
        if (isHoliday) {
            // Essential apps (Phone, WhatsApp, Settings, Clock, Notes, Work) are NEVER blocked!
            if (!isLeisureApp(packageName) && !isShortsActive && !isLongVideoActive) {
                val prevApp = lastForegroundApp
                if (prevApp != null && isLeisureApp(prevApp)) {
                    val elapsed = now - lastForegroundTimestamp
                    if (elapsed >= 30000L) {
                        val mins = ((elapsed + 30000L) / 60000L).toInt().coerceAtLeast(1)
                        sessionManager.addHolidayMinutesUsed(mins)
                    }
                }
                if (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                    lastForegroundApp = packageName
                    lastForegroundTimestamp = now
                }
                wasInShortsPlayer = false
                lastShortSignature = ""
                activeLongVideoPackage = null
                reelsOverlay?.hide()
                return
            }

            if (isShortsActive) {
                activeLongVideoPackage = null
                lastShortsSeenTimestamp = now
                lastShortsPackage = packageName
                nonShortsConfirmCount = 0
                firstNonShortsConfirmTimestamp = 0L
                if (tryRecordShortAdvance(eventType, now, treeInfo)) {
                    sessionManager.incrementHolidayReelsScrolled()
                    if (!sessionManager.isHolidaySnoozed() && sessionManager.isHolidayLimitReached()) {
                        triggerHolidayInterrupter(HolidayInterrupterActivity.MODE_HOLIDAY)
                    }
                }
                wasInShortsPlayer = true
                updateFloatingReelsOverlay(true)
            } else if (isLongVideoActive) {
                wasInShortsPlayer = false
                lastShortSignature = ""
                nonShortsConfirmCount = 0
                firstNonShortsConfirmTimestamp = 0L
                if (activeLongVideoPackage != packageName) {
                    activeLongVideoPackage = packageName
                    lastLongVideoMinuteTimestamp = now
                }
                updateFloatingLongVideoOverlay(true)
            } else {
                handleNonMediaStateChange(packageName, eventType, now, isShortCandidate, treeInfo)
            }

            if (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                if (lastForegroundApp == packageName) {
                    val elapsed = now - lastForegroundTimestamp
                    if (elapsed >= 60000L) {
                        val mins = (elapsed / 60000L).toInt()
                        if (!sessionManager.isHolidaySnoozed()) {
                            sessionManager.addHolidayMinutesUsed(mins)
                        }
                        lastForegroundTimestamp = now
                    }
                } else {
                    val prevApp = lastForegroundApp
                    if (prevApp != null && isLeisureApp(prevApp) && !sessionManager.isHolidaySnoozed()) {
                        val prevElapsed = now - lastForegroundTimestamp
                        if (prevElapsed >= 30000L) {
                            val mins = ((prevElapsed + 30000L) / 60000L).toInt().coerceAtLeast(1)
                            sessionManager.addHolidayMinutesUsed(mins)
                        }
                    }
                    lastForegroundApp = packageName
                    lastForegroundTimestamp = now
                }

                if (!sessionManager.isHolidaySnoozed() && sessionManager.isHolidayLimitReached()) {
                    triggerHolidayInterrupter(HolidayInterrupterActivity.MODE_HOLIDAY)
                }
            }
            return
        }

        // -------------------------------------------------------------
        // 5. TRAVEL & EVERYDAY MINDFULNESS TRACKING (Cute Reels & Video Minutes Counter)
        // -------------------------------------------------------------
        if (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            lastForegroundApp = packageName
            lastForegroundTimestamp = now
        }

        if (isShortsActive) {
            activeLongVideoPackage = null
            lastShortsSeenTimestamp = now
            lastShortsPackage = packageName
            nonShortsConfirmCount = 0
            firstNonShortsConfirmTimestamp = 0L
            if (tryRecordShortAdvance(eventType, now, treeInfo)) {
                if (sessionManager.isTravelModeActive()) {
                    sessionManager.incrementTravelReelsScrolled()
                    if (sessionManager.isTravelLifeReminderDue()) {
                        triggerHolidayInterrupter(HolidayInterrupterActivity.MODE_TRAVEL)
                    }
                } else {
                    sessionManager.recordEverydayReelScrolled()
                    if (sessionManager.isEverydayReelsCheckInDue()) {
                        sessionManager.recordShieldDiagnostic(
                            "DAILY_REELS_REMINDER",
                            packageName,
                            "Reels limit reached (${sessionManager.getTodayReelsWatched()} / ${sessionManager.getDailyReelsGoalCount()})"
                        )
                        triggerHolidayInterrupter(HolidayInterrupterActivity.MODE_DAILY_REELS)
                    }
                }
            }
            wasInShortsPlayer = true
            updateFloatingReelsOverlay(true)
        } else if (isLongVideoActive) {
            wasInShortsPlayer = false
            lastShortSignature = ""
            nonShortsConfirmCount = 0
            firstNonShortsConfirmTimestamp = 0L
            if (activeLongVideoPackage != packageName) {
                activeLongVideoPackage = packageName
                lastLongVideoMinuteTimestamp = now
            }
            updateFloatingLongVideoOverlay(true)
        } else {
            handleNonMediaStateChange(packageName, eventType, now, isShortCandidate, treeInfo)
        }
    }

    /**
     * Keeps the floating Reels pill steadily visible while watching a Reel/Short without
     * dying on playback timeouts or sparse UI updates; only hides when exiting the app or
     * confirming non-Shorts navigation across consecutive rich tree scans.
     */
    private fun handleNonMediaStateChange(
        packageName: String,
        eventType: Int,
        now: Long,
        isShortCandidate: Boolean,
        treeInfo: ScreenTreeInfo?
    ) {
        activeLongVideoPackage = null
        val sameShortsApp = packageName == lastShortsPackage && isShortCandidate
        val isSwitchToOtherApp = eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && !sameShortsApp
        val hasRichTree = treeInfo != null && (treeInfo.viewIds.size >= 3 || treeInfo.labels.size >= 3)
        val explicitlySafeNonShortsTab = treeInfo != null && hasRichTree && (
            treeInfo.viewIds.any { it.contains("direct_inbox") || it.contains("direct_thread") || it.contains("search_edit_text") } ||
                treeInfo.selectedLabels.any { it == "subscriptions" || it == "you" || it == "library" || it.contains("search and explore") }
            )

        val (shouldHide, nextCount, nextAnchor) = evaluateNonShortsExit(
            sameShortsApp = sameShortsApp,
            wasInShortsPlayer = wasInShortsPlayer,
            isShortCandidate = isShortCandidate,
            isSwitchToOtherApp = isSwitchToOtherApp,
            hasRichTree = hasRichTree,
            explicitlySafeNonShortsTab = explicitlySafeNonShortsTab,
            prevConfirmCount = nonShortsConfirmCount,
            firstConfirmTs = firstNonShortsConfirmTimestamp,
            nowMs = now
        )
        nonShortsConfirmCount = nextCount
        firstNonShortsConfirmTimestamp = nextAnchor

        if (shouldHide) {
            wasInShortsPlayer = false
            lastShortSignature = ""
            reelsOverlay?.hide()
        }
    }

    private data class ScreenTreeInfo(
        val viewIds: Set<String>,
        val labels: Set<String>,
        val selectedLabels: Set<String>,
        val signature: String,
        val urlBarText: String?,
        val hasIncognitoSignal: Boolean
    )

    private fun isShortFormCandidateApp(pkg: String): Boolean {
        val lower = pkg.lowercase()
        return lower == "com.google.android.youtube" ||
            lower == "com.instagram.android" ||
            lower == "com.instagram.lite" ||
            lower == "com.zhiliaoapp.musically" ||
            lower == "com.ss.android.ugc.trill" ||
            lower == "com.facebook.katana" ||
            lower == "com.facebook.lite" ||
            lower == "com.snapchat.android" ||
            lower == "com.twitter.android" ||
            lower == "com.linkedin.android" ||
            STREAMING_APP_PACKAGES.any { lower.contains(it) } ||
            isBrowserApp(lower)
    }

    private fun scheduleTrailingTreeScan(packageName: String) {
        trailingScanJob?.cancel()
        trailingScanJob = serviceScope.launch {
            delay(260L)
            val rootPkg = try {
                rootInActiveWindow?.let { root ->
                    val pkg = root.packageName?.toString()
                    @Suppress("DEPRECATION")
                    root.recycle()
                    pkg
                }
            } catch (_: Exception) {
                null
            }
            if (rootPkg != null && rootPkg != packageName) return@launch
            lastContentScanTimestamp = System.currentTimeMillis()
            val treeInfo = inspectActiveAppTree(packageName, event = null) ?: return@launch
            if (sessionManager.shouldBlockApps()) {
                if (checkBrowserGuardsWithTree(packageName, treeInfo, enforceFocusDomainBlock = true)) {
                    return@launch
                }
                checkSurgicalShortsOrReels(packageName, treeInfo)
            } else {
                val isRelaxedMode = sessionManager.isHolidayToday() || sessionManager.isTravelModeActive()
                if (isBrowserApp(packageName) || !treeInfo.urlBarText.isNullOrBlank()) {
                    if (checkBrowserGuardsWithTree(
                            packageName = packageName,
                            treeInfo = treeInfo,
                            enforceFocusDomainBlock = !isRelaxedMode && sessionManager.isAlwaysBlockDomainsEnabled(),
                            blockShortUrlsNow = !isRelaxedMode && sessionManager.isBlockShortsInFocus() && sessionManager.isBlockShortsAlways()
                        )
                    ) {
                        wasInShortsPlayer = false
                        lastShortSignature = ""
                        reelsOverlay?.hide()
                        return@launch
                    }
                }
                if (!isRelaxedMode) {
                    if (checkSurgicalShortsOrReels(
                            packageName = packageName,
                            treeInfo = treeInfo,
                            blockShortsNow = sessionManager.isBlockShortsAlways(),
                            blockFeedsNow = sessionManager.isAlwaysEnforceSurgicalFeedsEnabled()
                        )
                    ) {
                        wasInShortsPlayer = false
                        lastShortSignature = ""
                        activeLongVideoPackage = null
                        reelsOverlay?.hide()
                    }
                }
            }
        }
    }

    /**
     * Queries exact browser address bar and Incognito view IDs directly via Accessibility IPC
     * so deep WebView DOMs never starve URL extraction during bounded tree walks.
     */
    private fun findBrowserUrlAndIncognitoDirect(
        rootNode: AccessibilityNodeInfo,
        packageName: String
    ): Pair<String?, Boolean> {
        val dynamicUrlIds = listOf(
            "$packageName:id/url_bar",
            "$packageName:id/location_bar_edit_text",
            "$packageName:id/url_field",
            "$packageName:id/omnibarTextInput",
            "$packageName:id/url_bar_title",
            "$packageName:id/mozac_browser_toolbar_url_view",
            "$packageName:id/search_box_text"
        )
        var detectedUrl: String? = null
        val urlIdsToCheck = (dynamicUrlIds + BROWSER_URL_BAR_VIEW_IDS).distinct()
        for (viewId in urlIdsToCheck) {
            val matches = try {
                rootNode.findAccessibilityNodeInfosByViewId(viewId)
            } catch (_: Exception) {
                emptyList()
            } ?: emptyList()
            for (node in matches) {
                if (detectedUrl == null && node.isVisibleToUser) {
                    val candidate = node.text?.toString()?.trim()
                    if (!candidate.isNullOrBlank()) {
                        detectedUrl = candidate
                    }
                }
                @Suppress("DEPRECATION")
                node.recycle()
            }
            if (detectedUrl != null) break
        }

        val incognitoIds = listOf(
            "$packageName:id/incognito_toggle_button",
            "$packageName:id/incognito_tab",
            "$packageName:id/incognito_ntp_icon",
            "com.android.chrome:id/incognito_toggle_button",
            "com.android.chrome:id/incognito_tab",
            "com.android.chrome:id/incognito_ntp_icon"
        ).distinct()
        var hasIncognito = false
        for (viewId in incognitoIds) {
            val matches = try {
                rootNode.findAccessibilityNodeInfosByViewId(viewId)
            } catch (_: Exception) {
                emptyList()
            } ?: emptyList()
            for (node in matches) {
                if (node.isVisibleToUser) {
                    hasIncognito = true
                }
                @Suppress("DEPRECATION")
                node.recycle()
            }
            if (hasIncognito) break
        }
        return detectedUrl to hasIncognito
    }

    private fun inspectActiveAppTree(packageName: String, event: AccessibilityEvent?): ScreenTreeInfo? {
        val activeRoot = try {
            rootInActiveWindow
        } catch (_: Exception) {
            null
        }
        val rootNode: AccessibilityNodeInfo? = when {
            activeRoot != null && activeRoot.packageName?.toString() == packageName -> activeRoot
            else -> {
                if (activeRoot != null) {
                    @Suppress("DEPRECATION")
                    activeRoot.recycle()
                }
                var windowRoot: AccessibilityNodeInfo? = null
                try {
                    for (win in windows) {
                        if (win.type == AccessibilityWindowInfo.TYPE_APPLICATION) {
                            val candidate = win.root ?: continue
                            if (windowRoot == null && candidate.packageName?.toString() == packageName) {
                                windowRoot = candidate
                            } else {
                                @Suppress("DEPRECATION")
                                candidate.recycle()
                            }
                        }
                    }
                } catch (_: Exception) {
                }
                if (windowRoot != null) {
                    windowRoot
                } else {
                    var top = event?.source
                    var steps = 0
                    while (top != null && steps < 12) {
                        val parent = top.parent ?: break
                        if (top !== event?.source) {
                            @Suppress("DEPRECATION")
                            top.recycle()
                        }
                        top = parent
                        steps++
                    }
                    top
                }
            }
        }
        if (rootNode == null) return null

        val viewIds = mutableSetOf<String>()
        val labels = mutableSetOf<String>()
        val selectedLabels = mutableSetOf<String>()
        var signature = ""
        val (directUrlBar, directIncognito) = if (isBrowserApp(packageName)) {
            findBrowserUrlAndIncognitoDirect(rootNode, packageName)
        } else {
            null to false
        }
        var urlBar: String? = directUrlBar
        var hasIncognito = directIncognito
        var visitedCount = 0
        val maxNodes = 360

        val ignoredSignatureLabels = setOf(
            "like", "dislike", "comment", "comments", "share", "remix", "subscribe",
            "subscribed", "follow", "following", "reels", "shorts", "search",
            "more", "save", "home", "subscriptions", "library", "you", "back"
        )

        // Breadth-first scan over visible nodes prevents offscreen ViewPager tabs & deep comment trees from skewing signals
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(rootNode)
        while (queue.isNotEmpty() && visitedCount < maxNodes) {
            val node = queue.removeFirst()
            if (node != rootNode && !node.isVisibleToUser) {
                @Suppress("DEPRECATION")
                node.recycle()
                continue
            }
            visitedCount++

            val vid = node.viewIdResourceName?.lowercase().orEmpty()
            if (vid.isNotEmpty()) {
                viewIds.add(vid)
                if (vid.contains("incognito_toggle_button") || vid.contains("incognito_tab")) {
                    hasIncognito = true
                }
                if (urlBar == null &&
                    (vid.contains("url_bar") || vid.contains("location_bar") || vid.contains("search_box_text"))
                ) {
                    val t = node.text?.toString()
                    if (!t.isNullOrBlank()) urlBar = t
                }
            }

            val rawText = node.text?.toString()?.trim().orEmpty()
            val rawDesc = node.contentDescription?.toString()?.trim().orEmpty()
            val isNodeSelected = node.isSelected
            for (raw in listOf(rawText, rawDesc)) {
                if (raw.isNotEmpty() && raw.length <= 90) {
                    val lower = raw.lowercase()
                    labels.add(lower)
                    if (isNodeSelected) {
                        selectedLabels.add(lower)
                    }
                    if (lower.contains("you've gone incognito") ||
                        lower.contains("close incognito tabs") ||
                        lower.contains("secret mode") ||
                        lower.contains("private tab")
                    ) {
                        hasIncognito = true
                    }
                    val looksLikeHandle = raw.startsWith("@") && raw.length in 2..40
                    val looksLikeTitle = raw.length in 6..60 &&
                        !ignoredSignatureLabels.contains(lower) &&
                        !Regex("^[0-9:.,KMB+%\\s/-]+$").matches(raw)
                    if (signature.isEmpty() && looksLikeHandle) {
                        signature = lower
                    } else if (signature.isEmpty() && looksLikeTitle) {
                        signature = lower
                    }
                }
            }

            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                if (child.isVisibleToUser) {
                    queue.add(child)
                } else {
                    @Suppress("DEPRECATION")
                    child.recycle()
                }
            }
            if (node != rootNode) {
                @Suppress("DEPRECATION")
                node.recycle()
            }
        }
        while (queue.isNotEmpty()) {
            val leftover = queue.removeFirst()
            if (leftover != rootNode) {
                @Suppress("DEPRECATION")
                leftover.recycle()
            }
        }
        if (rootNode !== event?.source) {
            @Suppress("DEPRECATION")
            rootNode.recycle()
        }
        return ScreenTreeInfo(
            viewIds = viewIds,
            labels = labels,
            selectedLabels = selectedLabels,
            signature = signature,
            urlBarText = urlBar,
            hasIncognitoSignal = hasIncognito
        )
    }

    /**
     * Detects when the user enters a fresh Short/Reel or scrolls to the next one, avoiding
     * duplicate increments during UI re-layout events on the same clip.
     */
    private fun tryRecordShortAdvance(
        eventType: Int,
        now: Long,
        treeInfo: ScreenTreeInfo?
    ): Boolean {
        val sig = treeInfo?.signature.orEmpty()
        val didAdvance = when {
            eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED && now - lastScrollTimestamp > 750L -> true
            !wasInShortsPlayer && sig.isNotEmpty() && sig != lastCountedShortSignature && now - lastScrollTimestamp > 1200L -> true
            wasInShortsPlayer && sig.isNotEmpty() && sig != lastShortSignature && sig != lastCountedShortSignature && now - lastScrollTimestamp > 1200L -> true
            else -> false
        }
        if (didAdvance) {
            lastScrollTimestamp = now
            lastShortSignature = sig
            if (sig.isNotEmpty()) lastCountedShortSignature = sig
        } else if (!wasInShortsPlayer || (now - lastScrollTimestamp <= 1200L && sig.isNotEmpty())) {
            lastShortSignature = sig
        }
        return didAdvance
    }

    private fun checkSurgicalShortsOrReels(
        packageName: String,
        treeInfo: ScreenTreeInfo?,
        blockShortsNow: Boolean = true,
        blockFeedsNow: Boolean = true
    ): Boolean {
        val ids = treeInfo?.viewIds ?: emptySet()
        val labs = treeInfo?.labels ?: emptySet()
        val sel = treeInfo?.selectedLabels ?: emptySet()
        val url = treeInfo?.urlBarText

        if (blockShortsNow &&
            sessionManager.isBlockShortsInFocus() &&
            isShortsOrReelsSignals(packageName = packageName, viewIds = ids, labels = labs, url = url)
        ) {
            sessionManager.recordShieldDiagnostic("SHORTS_REELS_BLOCK", packageName, "Surgical exit from short-form player")
            performGlobalAction(GLOBAL_ACTION_BACK)
            showToastThrottled("⚡ Short-form Reels / Shorts blocked.")
            return true
        }

        if (blockFeedsNow &&
            sessionManager.isBlockYtHomeFeed() &&
            isYouTubeHomeFeedSignals(packageName = packageName, viewIds = ids, labels = labs, selectedLabels = sel)
        ) {
            sessionManager.recordShieldDiagnostic("YT_HOME_BLOCK", packageName, "Blocked YouTube Home recommendations")
            performGlobalAction(GLOBAL_ACTION_BACK)
            showToastThrottled("🎯 YouTube Home feed blocked. Use Search or Subscriptions for study.")
            return true
        }

        if (blockFeedsNow &&
            sessionManager.isBlockIgExplore() &&
            isInstagramExploreSignals(packageName = packageName, viewIds = ids, labels = labs, selectedLabels = sel)
        ) {
            sessionManager.recordShieldDiagnostic("IG_EXPLORE_BLOCK", packageName, "Blocked Instagram Explore tab")
            performGlobalAction(GLOBAL_ACTION_BACK)
            showToastThrottled("🎯 Instagram Explore blocked. DMs and Profile only.")
            return true
        }

        if (blockFeedsNow &&
            sessionManager.isBlockSocialAlgoFeeds() &&
            isSocialAlgorithmicFeedSignals(packageName = packageName, viewIds = ids, labels = labs, selectedLabels = sel)
        ) {
            sessionManager.recordShieldDiagnostic("ALGO_FEED_BLOCK", packageName, "Cleaned X/LinkedIn feed")
            performGlobalAction(GLOBAL_ACTION_BACK)
            showToastThrottled("🎯 Algorithmic feed cleaned. Search or message intentionally.")
            return true
        }
        return false
    }

    private fun enforceBrowserGuardBlock(
        packageName: String,
        reasonKey: String,
        diagDetail: String,
        blockedLabel: String,
        toastMessage: String
    ): Boolean {
        val now = System.currentTimeMillis()
        if (now < browserBlockInFlightUntil) {
            return true
        }
        val dedupKey = "$packageName|$reasonKey"
        if (dedupKey == lastBrowserBlockKey && now - lastBrowserBlockTimestamp < 1800L) {
            return true
        }
        lastBrowserBlockKey = dedupKey
        lastBrowserBlockTimestamp = now
        browserBlockInFlightUntil = now + 2200L
        trailingScanJob?.cancel()

        lastBrowserUrlByPkg.remove(packageName)
        sessionManager.recordShieldDiagnostic("BROWSER_GUARD", packageName, diagDetail)
        showToastThrottled(toastMessage)

        browserCloseTabJob?.cancel()
        browserCloseTabJob = serviceScope.launch {
            try {
                closeOrNeutralizeBlockedBrowserTab(packageName)
            } finally {
                browserBlockInFlightUntil = System.currentTimeMillis() + 600L
                if (sessionManager.shouldBlockApps()) {
                    blockApp(packageName, isSettingsAttempt = false)
                } else {
                    triggerBlockedSiteInterrupter(blockedLabel, packageName)
                }
            }
        }
        return true
    }

    /**
     * Closes only the active blocked tab (Custom Tab X button or Chrome/Brave tab-switcher long-press -> Close tab)
     * or falls back to resetting the tab to Homepage / New Tab so remaining unblocked browser tabs stay usable.
     */
    private suspend fun closeOrNeutralizeBlockedBrowserTab(packageName: String) {
        // 1. In-app Custom Tabs expose a top close button instead of a multi-tab switcher
        val customTabCloseIds = listOf(
            "$packageName:id/close_button",
            "com.android.chrome:id/close_button"
        ).distinct()
        if (performClickByViewIds(packageName, customTabCloseIds)) {
            delay(90L)
            return
        }

        // 2. Standard browsers: long-press tab switcher -> tap singular "Close tab"
        val tabSwitcherIds = listOf(
            "$packageName:id/tab_switcher_button",
            "$packageName:id/tabs_button",
            "com.android.chrome:id/tab_switcher_button",
            "com.brave.browser:id/tab_switcher_button",
            "com.sec.android.app.sbrowser:id/tabs_button"
        ).distinct()
        if (performActionByViewIds(packageName, tabSwitcherIds, AccessibilityNodeInfo.ACTION_LONG_CLICK, requireLongClickable = true)) {
            delay(170L)
            if (clickSingleTabCloseMenuItemAcrossWindows(packageName)) {
                delay(110L)
                return
            }
            // Dismiss popup menu cleanly if localized / unsupported before attempting toolbar reset
            performGlobalAction(GLOBAL_ACTION_BACK)
            delay(90L)
        }

        // 3. Language-independent fallback: reset current tab onto Homepage or open clean New Tab
        val homeButtonIds = listOf(
            "$packageName:id/home_button",
            "com.android.chrome:id/home_button",
            "com.brave.browser:id/home_button",
            "com.sec.android.app.sbrowser:id/home_button"
        ).distinct()
        if (performClickByViewIds(packageName, homeButtonIds)) {
            delay(90L)
            return
        }

        val newTabIds = listOf(
            "$packageName:id/new_tab_button",
            "$packageName:id/new_tab_view",
            "$packageName:id/optional_toolbar_button",
            "com.android.chrome:id/optional_toolbar_button"
        ).distinct()
        if (performClickByViewIds(packageName, newTabIds, requiredDescContains = "new tab", allowOptionalButtonId = true)) {
            delay(90L)
            return
        }

        performGlobalAction(GLOBAL_ACTION_BACK)
        delay(80L)
    }

    private fun collectPackageWindowRoots(packageName: String): List<AccessibilityNodeInfo> {
        val roots = mutableListOf<AccessibilityNodeInfo>()
        try {
            for (win in windows) {
                val root = win.root ?: continue
                if (root.packageName?.toString() == packageName) {
                    roots.add(root)
                } else {
                    @Suppress("DEPRECATION")
                    root.recycle()
                }
            }
        } catch (_: Exception) {
        }
        if (roots.isEmpty()) {
            try {
                val active = rootInActiveWindow
                if (active != null) {
                    if (active.packageName?.toString() == packageName) {
                        roots.add(active)
                    } else {
                        @Suppress("DEPRECATION")
                        active.recycle()
                    }
                }
            } catch (_: Exception) {
            }
        }
        return roots
    }

    private fun performClickByViewIds(
        packageName: String,
        viewIds: List<String>,
        requiredDescContains: String? = null,
        allowOptionalButtonId: Boolean = false
    ): Boolean {
        return performActionByViewIds(
            packageName = packageName,
            viewIds = viewIds,
            action = AccessibilityNodeInfo.ACTION_CLICK,
            requireLongClickable = false,
            requiredDescContains = requiredDescContains,
            allowOptionalButtonId = allowOptionalButtonId
        )
    }

    private fun performActionByViewIds(
        packageName: String,
        viewIds: List<String>,
        action: Int,
        requireLongClickable: Boolean = false,
        requiredDescContains: String? = null,
        allowOptionalButtonId: Boolean = false
    ): Boolean {
        val roots = collectPackageWindowRoots(packageName)
        var performed = false
        try {
            for (root in roots) {
                if (performed) break
                for (viewId in viewIds) {
                    val nodes = try {
                        root.findAccessibilityNodeInfosByViewId(viewId)
                    } catch (_: Exception) {
                        emptyList()
                    } ?: emptyList()
                    for (node in nodes) {
                        val isOptionalId = viewId.endsWith("optional_toolbar_button")
                        val descOk = requiredDescContains == null || (!isOptionalId && allowOptionalButtonId) ||
                            node.contentDescription?.toString()?.contains(requiredDescContains, ignoreCase = true) == true
                        val capabilityOk = if (requireLongClickable) node.isLongClickable else node.isClickable
                        if (!performed && node.isVisibleToUser && node.isEnabled && capabilityOk && descOk) {
                            performed = node.performAction(action)
                        }
                        @Suppress("DEPRECATION")
                        node.recycle()
                    }
                    if (performed) break
                }
            }
        } finally {
            for (root in roots) {
                @Suppress("DEPRECATION")
                root.recycle()
            }
        }
        return performed
    }

    private fun clickSingleTabCloseMenuItemAcrossWindows(packageName: String): Boolean {
        val roots = collectPackageWindowRoots(packageName)
        var clicked = false
        try {
            for (root in roots) {
                if (clicked) break
                val queue = ArrayDeque<AccessibilityNodeInfo>()
                queue.add(root)
                var visited = 0
                while (queue.isNotEmpty() && visited < 120) {
                    val node = queue.removeFirst()
                    visited++
                    if (!clicked && node.isVisibleToUser && isSingleTabCloseMenuLabel(
                            node.text?.toString(),
                            node.contentDescription?.toString()
                        )
                    ) {
                        clicked = clickSelfOrClickableAncestor(node)
                    }
                    if (!clicked) {
                        for (i in 0 until node.childCount) {
                            val child = node.getChild(i) ?: continue
                            queue.add(child)
                        }
                    }
                    if (node !== root) {
                        @Suppress("DEPRECATION")
                        node.recycle()
                    }
                }
                while (queue.isNotEmpty()) {
                    val leftover = queue.removeFirst()
                    if (leftover !== root) {
                        @Suppress("DEPRECATION")
                        leftover.recycle()
                    }
                }
            }
        } finally {
            for (root in roots) {
                @Suppress("DEPRECATION")
                root.recycle()
            }
        }
        return clicked
    }

    private fun clickSelfOrClickableAncestor(node: AccessibilityNodeInfo): Boolean {
        if (node.isClickable && node.isEnabled) {
            return node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }
        var current: AccessibilityNodeInfo? = node.parent
        var hops = 0
        while (current != null && hops < 3) {
            val next = current.parent
            val didClick = if (current.isClickable && current.isEnabled) {
                current.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            } else {
                false
            }
            @Suppress("DEPRECATION")
            current.recycle()
            if (didClick) {
                if (next != null) {
                    @Suppress("DEPRECATION")
                    next.recycle()
                }
                return true
            }
            current = next
            hops++
        }
        if (current != null) {
            @Suppress("DEPRECATION")
            current.recycle()
        }
        return false
    }

    private fun triggerBlockedSiteInterrupter(blockedSiteLabel: String, browserPackage: String) {
        val intent = Intent(this, HolidayInterrupterActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_SINGLE_TOP or
                Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(HolidayInterrupterActivity.EXTRA_CHECKIN_MODE, HolidayInterrupterActivity.MODE_BLOCKED_SITE)
            putExtra(HolidayInterrupterActivity.EXTRA_BLOCKED_SITE_LABEL, blockedSiteLabel)
            putExtra(HolidayInterrupterActivity.EXTRA_BLOCKED_BROWSER_PKG, browserPackage)
        }
        startActivity(intent)
    }

    private fun checkBrowserGuardsWithTree(
        packageName: String,
        treeInfo: ScreenTreeInfo?,
        enforceFocusDomainBlock: Boolean = false,
        blockShortUrlsNow: Boolean = sessionManager.shouldBlockApps() && sessionManager.isBlockShortsInFocus()
    ): Boolean {
        if (treeInfo == null) return false
        val isBrowserOrTab = isBrowserApp(packageName) || !treeInfo.urlBarText.isNullOrBlank()
        if (!isBrowserOrTab) return false

        if (sessionManager.isBlockIncognitoEnabled() && treeInfo.hasIncognitoSignal) {
            return enforceBrowserGuardBlock(
                packageName = packageName,
                reasonKey = "incognito",
                diagDetail = "Closed Incognito/Private tab",
                blockedLabel = "Incognito / Private Tab",
                toastMessage = "🔒 Incognito / Private browsing is blocked by GetBackToWork."
            )
        }

        val rawUrl = treeInfo.urlBarText?.trim().orEmpty()
        val isNewTabHint = rawUrl.contains("search or type", ignoreCase = true) ||
            rawUrl.contains("type a web address", ignoreCase = true) ||
            rawUrl.contains("search google or type", ignoreCase = true)
        if (isNewTabHint) {
            lastBrowserUrlByPkg.remove(packageName)
        } else if (rawUrl.isNotEmpty() && !rawUrl.contains(" ")) {
            // Remember active page domain when Chrome hides the top omnibox during scroll
            lastBrowserUrlByPkg[packageName] = rawUrl
        }

        val effectiveUrl = when {
            rawUrl.isNotEmpty() && !isNewTabHint -> rawUrl.lowercase()
            else -> lastBrowserUrlByPkg[packageName]?.lowercase().orEmpty()
        }

        if (sessionManager.isAdultFilterEnabled()) {
            val adultFromUrl = findAdultDomainMatch(effectiveUrl)
            val adultFromLabel = if (adultFromUrl == null) {
                treeInfo.labels.firstNotNullOfOrNull { findAdultDomainMatch(it) }
            } else null
            val matchedAdult = adultFromUrl ?: adultFromLabel
            if (matchedAdult != null) {
                return enforceBrowserGuardBlock(
                    packageName = packageName,
                    reasonKey = "adult:$matchedAdult",
                    diagDetail = "Adult site filter: $matchedAdult",
                    blockedLabel = "Explicit content ($matchedAdult)",
                    toastMessage = "🛡️ Explicit website blocked by Adult Content Shield."
                )
            }
        }

        if ((enforceFocusDomainBlock || blockShortUrlsNow) && effectiveUrl.isNotEmpty()) {
            val blockedDomains = if (enforceFocusDomainBlock) {
                sessionManager.getEffectiveBlockedDomains(includeBlockedAppWebsites = sessionManager.shouldBlockApps())
            } else {
                emptySet()
            }
            val matched = matchesBlockedDomain(
                url = effectiveUrl,
                blockedDomains = blockedDomains,
                blockShortUrls = blockShortUrlsNow
            )
            if (matched != null) {
                return enforceBrowserGuardBlock(
                    packageName = packageName,
                    reasonKey = "domain:$matched",
                    diagDetail = "Blocked domain: $matched",
                    blockedLabel = matched,
                    toastMessage = "🌐 Blocked site ($matched)."
                )
            }
        }
        return false
    }

    private fun updateFloatingReelsOverlay(isWatchingReels: Boolean) {
        if (!isWatchingReels || !sessionManager.isReelsOverlayEnabled() || sessionManager.shouldBlockApps()) {
            reelsOverlay?.hide()
            return
        }
        when {
            sessionManager.isHolidayToday() -> {
                val holiday = sessionManager.holidayStateFlow.value
                val limit = if (holiday.limitType == FocusSessionManager.LIMIT_TYPE_REELS) holiday.limitValue else 0
                reelsOverlay?.show(
                    count = sessionManager.getHolidayReelsScrolled(),
                    limit = limit,
                    modeLabel = "HOLIDAY"
                )
            }
            sessionManager.isTravelModeActive() -> {
                reelsOverlay?.show(
                    count = sessionManager.getTravelReelsScrolled(),
                    limit = 25,
                    modeLabel = "TRAVEL"
                )
            }
            else -> {
                reelsOverlay?.show(
                    count = sessionManager.getTodayReelsWatched(),
                    limit = sessionManager.getDailyReelsGoalCount(),
                    modeLabel = "DAILY"
                )
            }
        }
    }

    private fun updateFloatingLongVideoOverlay(isWatchingVideo: Boolean) {
        if (!isWatchingVideo || !sessionManager.isReelsOverlayEnabled() || sessionManager.shouldBlockApps()) {
            reelsOverlay?.hide()
            return
        }
        when {
            sessionManager.isHolidayToday() -> {
                val holiday = sessionManager.holidayStateFlow.value
                val limit = if (holiday.limitType == FocusSessionManager.LIMIT_TYPE_MINUTES) holiday.limitValue else 0
                reelsOverlay?.showMinutes(
                    minutes = sessionManager.getHolidayMinutesUsed(),
                    limitMinutes = limit,
                    modeLabel = "HOLIDAY"
                )
            }
            sessionManager.isTravelModeActive() -> {
                reelsOverlay?.showMinutes(
                    minutes = sessionManager.getTravelScreenMinutesUsed(),
                    limitMinutes = 30,
                    modeLabel = "TRAVEL"
                )
            }
            else -> {
                reelsOverlay?.showMinutes(
                    minutes = sessionManager.getLongVideoMinutesToday(),
                    limitMinutes = sessionManager.getDailyScreenGoalMinutes(),
                    modeLabel = "VIDEO"
                )
            }
        }
    }

    /**
     * Inspects active browser windows for Incognito tabs or explicit adult content.
     */
    private fun checkBrowserGuards(packageName: String) {
        if (!isBrowserApp(packageName)) return

        val root = rootInActiveWindow ?: return
        try {
            // 1. Incognito / Private Tab Blocker
            if (sessionManager.isBlockIncognitoEnabled()) {
                val hasIncognito = findNodeByIdOrText(
                    root,
                    idMatches = listOf("incognito_toggle_button", "incognito_tab"),
                    textMatches = listOf("You've gone incognito", "Close incognito tabs", "Secret mode", "Private tab")
                )
                if (hasIncognito) {
                    performGlobalAction(GLOBAL_ACTION_BACK)
                    showToastThrottled("🔒 Incognito / Private browsing is blocked by GetBackToWork.")
                    return
                }
            }

            // 2. Explicit Adult Content Shield (On-Device URL / Title check)
            if (sessionManager.isAdultFilterEnabled()) {
                val urlText = extractUrlBarText(root)?.lowercase()
                if (urlText != null) {
                    for (domain in ADULT_DOMAINS) {
                        if (urlText.contains(domain)) {
                            performGlobalAction(GLOBAL_ACTION_BACK)
                            showToastThrottled("🛡️ Explicit website blocked by Adult Content Shield.")
                            return
                        }
                    }
                }
            }
        } finally {
            @Suppress("DEPRECATION")
            root.recycle()
        }
    }

    private fun isBrowserApp(pkg: String): Boolean = sessionManager.isBrowserPackageName(pkg)

    private fun findNodeByIdOrText(
        node: AccessibilityNodeInfo?,
        idMatches: List<String>,
        textMatches: List<String>
    ): Boolean {
        if (node == null) return false
        val viewId = node.viewIdResourceName?.lowercase() ?: ""
        for (target in idMatches) {
            if (viewId.contains(target.lowercase())) return true
        }

        val text = node.text?.toString()?.lowercase() ?: ""
        val desc = node.contentDescription?.toString()?.lowercase() ?: ""
        for (target in textMatches) {
            val lowerTarget = target.lowercase()
            if (text.contains(lowerTarget) || desc.contains(lowerTarget)) {
                return true
            }
        }

        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findNodeByIdOrText(child, idMatches, textMatches)
            @Suppress("DEPRECATION")
            child.recycle()
            if (found) return true
        }
        return false
    }

    private fun extractUrlBarText(node: AccessibilityNodeInfo?): String? {
        if (node == null) return null
        val viewId = node.viewIdResourceName?.lowercase() ?: ""
        if (viewId.contains("url_bar") || viewId.contains("location_bar") || viewId.contains("search_box_text")) {
            return node.text?.toString()
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val result = extractUrlBarText(child)
            @Suppress("DEPRECATION")
            child.recycle()
            if (result != null) return result
        }
        return null
    }

    private fun showToastThrottled(message: String) {
        val now = System.currentTimeMillis()
        if (now - lastSurgicalToastTimestamp > 3000L) {
            lastSurgicalToastTimestamp = now
            Handler(Looper.getMainLooper()).post {
                Toast.makeText(applicationContext, message, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun flushTrackedForegroundAppMinutes(nextPackage: String?, now: Long) {
        val prevPkg = trackedForegroundPkg
        if (prevPkg != null && trackedForegroundSinceMs > 0L && now > trackedForegroundSinceMs) {
            val elapsedMs = (now - trackedForegroundSinceMs).coerceAtMost(5 * 60_000L)
            val totalMs = (appRemainderMsByPkg[prevPkg] ?: 0L) + elapsedMs
            val minsEarned = (totalMs / 60_000L).toInt()
            appRemainderMsByPkg[prevPkg] = totalMs % 60_000L
            if (minsEarned > 0 && !sessionManager.shouldBlockApps()) {
                sessionManager.addAppMinutesUsed(prevPkg, minsEarned)
            }
        }
        trackedForegroundPkg = nextPackage
        trackedForegroundSinceMs = if (nextPackage != null) now else 0L
    }

    private fun launchPackageInterrupter(packageName: String, mode: String, reason: String) {
        val now = System.currentTimeMillis()
        if (packageName == lastCapInterruptPkg && now - lastCapInterruptTimestamp < 2200L) return
        lastCapInterruptPkg = packageName
        lastCapInterruptTimestamp = now

        val rawLabel = try {
            val info = packageManager.getApplicationInfo(packageName, 0)
            packageManager.getApplicationLabel(info).toString()
        } catch (_: Exception) {
            packageName.substringAfterLast(".").replaceFirstChar { it.uppercase() }
        }
        val appName = sessionManager.resolveAppName(packageName, rawLabel)

        val intent = Intent(this, HolidayInterrupterActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_SINGLE_TOP or
                Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(HolidayInterrupterActivity.EXTRA_CHECKIN_MODE, mode)
            putExtra(HolidayInterrupterActivity.EXTRA_CAP_APP_NAME, appName)
            putExtra(HolidayInterrupterActivity.EXTRA_CAP_REASON, reason)
        }
        startActivity(intent)
    }

    private fun launchCooldownPrompt(
        packageName: String,
        nowMs: Long,
        diagCategory: String,
        diagDetail: String
    ) {
        lastCooldownPromptPackage = packageName
        lastCooldownPromptTimestamp = nowMs
        sessionManager.recordShieldDiagnostic(diagCategory, packageName, diagDetail)
        val cooldownIntent = Intent(this, CooldownPromptActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_SINGLE_TOP or
                Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(CooldownPromptActivity.EXTRA_TARGET_PACKAGE, packageName)
        }
        startActivity(cooldownIntent)
    }

    private fun isActiveRootPackage(targetPkg: String): Boolean {
        val root = rootInActiveWindow ?: return false
        return try {
            root.packageName?.toString() == targetPkg
        } finally {
            @Suppress("DEPRECATION")
            root.recycle()
        }
    }

    private fun getVisibleApplicationWindowPackages(): List<String> {
        val result = mutableListOf<String>()
        try {
            val allWindows = windows ?: return emptyList()
            for (win in allWindows) {
                if (win.type == AccessibilityWindowInfo.TYPE_APPLICATION) {
                    val root = win.root
                    if (root != null) {
                        val pkg = root.packageName?.toString()
                        if (!pkg.isNullOrBlank()) result.add(pkg)
                        @Suppress("DEPRECATION")
                        root.recycle()
                    }
                }
            }
        } catch (_: Exception) {
        }
        return result
    }

    private fun checkMultiWindowViolationDuringFocus(): Boolean {
        val visiblePkgs = getVisibleApplicationWindowPackages()
        val violationPkg = findDisallowedVisibleWindowPackage(
            visibleAppWindowPackages = visiblePkgs,
            selfPackageName = applicationContext.packageName,
            isLauncherCheck = { pkg -> isLauncher(pkg) },
            isAllowedCheck = { pkg ->
                !isAlwaysBlockedInstallerOrSecurity(pkg) &&
                    (isSystemSettingsPackage(pkg) || sessionManager.isAppAllowed(pkg))
            }
        )
        if (violationPkg != null) {
            val isInstaller = isAlwaysBlockedInstallerOrSecurity(violationPkg)
            if (!isInstaller ||
                sessionManager.isStrictMode() ||
                sessionManager.isUltraFocusActive() ||
                sessionManager.isAntiUninstallGuardEnabled()
            ) {
                val diagDetail = if (visiblePkgs.size > 1) {
                    "Blocked Split-Screen / PiP window"
                } else {
                    "Blocked window during Focus"
                }
                sessionManager.recordShieldDiagnostic("PIP_MULTIWINDOW_BLOCK", violationPkg, diagDetail)
                blockApp(violationPkg, isSettingsAttempt = isInstaller)
                return true
            }
        }
        // Inspect visible Settings windows strictly for tamper/uninstall menus so Wi-Fi/Bluetooth/Developer Options work seamlessly
        if (sessionManager.isStrictMode() || sessionManager.isUltraFocusActive() || sessionManager.isAntiUninstallGuardEnabled()) {
            for (pkg in visiblePkgs) {
                if (isSystemSettingsPackage(pkg)) {
                    val activeCls = lastSettingsClassByPkg[pkg].orEmpty()
                    if (checkSettingsWindowForTamper(pkg, activeCls, "")) {
                        return true
                    }
                }
            }
        }
        return false
    }

    private fun triggerHolidayInterrupter(mode: String = HolidayInterrupterActivity.MODE_HOLIDAY) {
        val now = System.currentTimeMillis()
        if (now - lastInterruptedTimestamp < 5000L) return
        lastInterruptedTimestamp = now

        // Immediately snooze for 30 minutes so it CANNOT enter an auto-blocking loop!
        sessionManager.snoozeHolidayReminder(30)

        val intent = Intent(this, HolidayInterrupterActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(HolidayInterrupterActivity.EXTRA_CHECKIN_MODE, mode)
        }
        startActivity(intent)
    }

    private fun isLeisureApp(pkg: String): Boolean = sessionManager.isPreDecidedDistractionPackage(pkg)

    private fun blockApp(blockedPackage: String, isSettingsAttempt: Boolean) {
        val now = System.currentTimeMillis()
        if (blockedPackage == lastBlockedPackage && (now - lastBlockedTimestamp) < 800L) {
            return
        }
        lastBlockedPackage = blockedPackage
        lastBlockedTimestamp = now

        val intent = Intent(this, BlockingOverlayActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(BlockingOverlayActivity.EXTRA_BLOCKED_PACKAGE, blockedPackage)
            putExtra(BlockingOverlayActivity.EXTRA_IS_SETTINGS, isSettingsAttempt)
        }
        startActivity(intent)
    }

    private fun resolveSettingsOrAppRoot(packageName: String, event: AccessibilityEvent? = null): AccessibilityNodeInfo? {
        val active = try {
            rootInActiveWindow
        } catch (_: Exception) {
            null
        }
        if (active != null) {
            if (active.packageName?.toString() == packageName) {
                return active
            }
            @Suppress("DEPRECATION")
            active.recycle()
        }
        val windowRoots = collectPackageWindowRoots(packageName)
        if (windowRoots.isNotEmpty()) {
            for (i in 1 until windowRoots.size) {
                @Suppress("DEPRECATION")
                windowRoots[i].recycle()
            }
            return windowRoots[0]
        }
        var top = event?.source
        var steps = 0
        while (top != null && steps < 12) {
            val parent = top.parent ?: break
            if (top !== event?.source) {
                @Suppress("DEPRECATION")
                top.recycle()
            }
            top = parent
            steps++
        }
        return if (top != null && top.packageName?.toString() == packageName) top else {
            if (top != null && top !== event?.source) {
                @Suppress("DEPRECATION")
                top.recycle()
            }
            null
        }
    }

    private fun isDeviceAdminCurrentlyActive(): Boolean {
        return try {
            val dpm = getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager
            dpm?.isAdminActive(AdminReceiver.getComponentName(this)) == true
        } catch (_: Exception) {
            false
        }
    }

    private fun collectWindowHeaderAndBody(
        packageName: String,
        event: AccessibilityEvent?,
        includeAllPackageWindows: Boolean,
        maxNodes: Int = 700
    ): Pair<String, String>? {
        val roots = if (includeAllPackageWindows) {
            collectPackageWindowRoots(packageName).toMutableList().also { list ->
                if (list.isEmpty()) {
                    resolveSettingsOrAppRoot(packageName, event)?.let { list.add(it) }
                } else {
                    // Ensure active root is also checked if not already first
                    val active = try {
                        rootInActiveWindow
                    } catch (_: Exception) {
                        null
                    }
                    if (active != null) {
                        if (active.packageName?.toString() == packageName && list.none { it == active }) {
                            list.add(0, active)
                        } else {
                            @Suppress("DEPRECATION")
                            active.recycle()
                        }
                    }
                }
            }
        } else {
            resolveSettingsOrAppRoot(packageName, event)?.let { mutableListOf(it) } ?: mutableListOf()
        }

        if (roots.isEmpty()) return null

        val combinedHeader = StringBuilder()
        val combinedBody = StringBuilder()
        try {
            for (root in roots) {
                val (h, b) = collectSettingsHeaderAndBody(root, maxNodes = maxNodes)
                if (h.isNotBlank()) combinedHeader.append(h).append(' ')
                if (b.isNotBlank()) combinedBody.append(b).append(' ')
            }
        } finally {
            for (root in roots) {
                if (root !== event?.source) {
                    try {
                        @Suppress("DEPRECATION")
                        root.recycle()
                    } catch (_: Exception) {
                    }
                }
            }
        }
        return combinedHeader.toString() to combinedBody.toString()
    }

    private fun evaluateUninstallProtectionOutsideFocus(
        packageName: String,
        event: AccessibilityEvent,
        effectiveClassName: String,
        isSettingsPkg: Boolean,
        isInstallerPkg: Boolean,
        isLauncherPkg: Boolean,
        isVendingPkg: Boolean
    ): Boolean {
        val eventTitle = event.text.joinToString(" ") { it?.toString().orEmpty() }
        if (checkUninstallProtectionWindow(
                packageName = packageName,
                className = effectiveClassName,
                eventTitle = eventTitle,
                isSettingsPkg = isSettingsPkg,
                isInstallerPkg = isInstallerPkg,
                isLauncherPkg = isLauncherPkg,
                isVendingPkg = isVendingPkg,
                event = event
            )
        ) {
            return true
        }
        if ((isSettingsPkg || isInstallerPkg || isVendingPkg) &&
            (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED || settingsCheckJob?.isActive != true)
        ) {
            settingsCheckJob?.cancel()
            settingsCheckJob = serviceScope.launch {
                // Samsung One UI InstalledAppDetails loads ApplicationsState & AppButtonsPrefCtl asynchronously up to ~1.8s.
                for (waitMs in longArrayOf(150L, 250L, 450L, 700L, 750L)) {
                    delay(waitMs)
                    if (!sessionManager.shouldBlockApps() && sessionManager.isAntiUninstallGuardEnabled()) {
                        val activeCls = lastSettingsClassByPkg[packageName].orEmpty().ifEmpty { effectiveClassName }
                        if (checkUninstallProtectionWindow(
                                packageName = packageName,
                                className = activeCls,
                                eventTitle = eventTitle,
                                isSettingsPkg = isSettingsPkg,
                                isInstallerPkg = isInstallerPkg,
                                isLauncherPkg = isLauncherPkg,
                                isVendingPkg = isVendingPkg,
                                event = null
                            )
                        ) {
                            return@launch
                        }
                    }
                }
            }
        }
        return false
    }

    private fun checkUninstallProtectionWindow(
        packageName: String,
        className: String,
        eventTitle: String,
        isSettingsPkg: Boolean,
        isInstallerPkg: Boolean,
        isLauncherPkg: Boolean,
        isVendingPkg: Boolean = false,
        event: AccessibilityEvent?
    ): Boolean {
        if (isSettingsPkg && className.contains("SettingsHomepageActivity", ignoreCase = true)) {
            return false
        }
        val (headerSnippet, bodySnippet) = collectWindowHeaderAndBody(
            packageName = packageName,
            event = event,
            includeAllPackageWindows = !isLauncherPkg,
            maxNodes = 700
        ) ?: return false
        val combinedText = "$eventTitle $headerSnippet $bodySnippet"
        val now = System.currentTimeMillis()
        val matched = isSelfUninstallOrAppInfoScreen(
            className = className,
            headerAndBodyText = combinedText,
            isSettingsPkg = isSettingsPkg,
            isInstallerPkg = isInstallerPkg,
            isLauncherPkg = isLauncherPkg,
            recentSelfAppInfoMsAgo = now - lastSelfUninstallTouchTimestamp,
            isDeviceAdminActive = isDeviceAdminCurrentlyActive(),
            packageName = packageName,
            isVendingPkg = isVendingPkg
        )
        if (!matched) return false

        lastSelfUninstallTouchTimestamp = now
        val detail = when {
            isInstallerPkg -> "Blocked uninstall prompt"
            isVendingPkg -> "Blocked Play Store uninstall prompt"
            isLauncherPkg -> "Blocked launcher uninstall prompt"
            else -> "Blocked GetBackToWork App Info / Settings ($className)"
        }
        triggerUninstallBlockedError(packageName, detail)
        return true
    }

    private fun triggerUninstallBlockedError(packageName: String, diagDetail: String) {
        val now = System.currentTimeMillis()
        if (now - lastUninstallBlockTimestamp < 900L) return
        lastUninstallBlockTimestamp = now

        Log.w(TAG, "UNINSTALL_BLOCKED: pkg=$packageName detail=$diagDetail")
        sessionManager.recordShieldDiagnostic("UNINSTALL_BLOCKED", packageName, diagDetail)
        showToastThrottled("Error: GetBackToWork cannot be uninstalled.")
        if (sessionManager.shouldBlockApps()) {
            blockApp(packageName, isSettingsAttempt = true)
        } else {
            val intent = Intent(this, HolidayInterrupterActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                putExtra(HolidayInterrupterActivity.EXTRA_CHECKIN_MODE, HolidayInterrupterActivity.MODE_UNINSTALL_BLOCKED)
            }
            startActivity(intent)
        }
    }

    /**
     * Evaluates Settings screens selectively: permits Wi-Fi, Bluetooth, USB Preferences,
     * Developer Options (USB Debugging), Sound, Display, etc., while blocking tamper menus
     * (Accessibility, Device Admin, GetBackToWork App Info, Force Stop/Uninstall, Clock changes).
     */
    private fun evaluateSettingsTamper(packageName: String, event: AccessibilityEvent) {
        val rawClassName = event.className?.toString().orEmpty()
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && rawClassName.isNotEmpty()) {
            lastSettingsClassByPkg[packageName] = rawClassName
        }
        val effectiveClassName = if (
            event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            (rawClassName.isEmpty() ||
                rawClassName.startsWith("android.widget.") ||
                rawClassName.startsWith("androidx."))
        ) {
            lastSettingsClassByPkg[packageName].orEmpty().ifEmpty { rawClassName }
        } else {
            rawClassName
        }
        val eventTitle = event.text.joinToString(" ") { it?.toString().orEmpty() }

        if (checkSettingsWindowForTamper(packageName, effectiveClassName, eventTitle)) {
            return
        }

        // Re-check across async SubSettings / InstalledAppDetails loading (~1.8s on Samsung One UI)
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED || settingsCheckJob?.isActive != true) {
            settingsCheckJob?.cancel()
            settingsCheckJob = serviceScope.launch {
                for (waitMs in longArrayOf(180L, 350L, 650L, 900L)) {
                    delay(waitMs)
                    if (sessionManager.shouldBlockApps() &&
                        (sessionManager.isStrictMode() || sessionManager.isUltraFocusActive() || sessionManager.isAntiUninstallGuardEnabled())
                    ) {
                        val currentPkg = rootInActiveWindow?.let { r ->
                            val pkg = r.packageName?.toString()
                            @Suppress("DEPRECATION")
                            r.recycle()
                            pkg
                        }
                        if (currentPkg == packageName) {
                            val activeCls = lastSettingsClassByPkg[packageName].orEmpty().ifEmpty { effectiveClassName }
                            if (checkSettingsWindowForTamper(packageName, activeCls, eventTitle)) {
                                return@launch
                            }
                        }
                    }
                }
            }
        }
    }

    private fun checkSettingsWindowForTamper(
        packageName: String,
        className: String,
        eventTitle: String
    ): Boolean {
        if (className.contains("SettingsHomepageActivity", ignoreCase = true)) {
            // Allow scrolling top-level Settings homepage to reach About phone / Developer options cleanly
            return false
        }
        val (headerSnippet, bodySnippet) = collectWindowHeaderAndBody(
            packageName = packageName,
            event = null,
            includeAllPackageWindows = true,
            maxNodes = 700
        ) ?: ("" to "")

        val combined = "$eventTitle $headerSnippet"
        val now = System.currentTimeMillis()
        if (sessionManager.isAntiUninstallGuardEnabled() &&
            isSelfUninstallOrAppInfoScreen(
                className = className,
                headerAndBodyText = "$combined $bodySnippet",
                isSettingsPkg = true,
                isInstallerPkg = false,
                isLauncherPkg = false,
                recentSelfAppInfoMsAgo = now - lastSelfUninstallTouchTimestamp,
                isDeviceAdminActive = isDeviceAdminCurrentlyActive(),
                packageName = packageName
            )
        ) {
            lastSelfUninstallTouchTimestamp = now
            triggerUninstallBlockedError(packageName, "Blocked GetBackToWork App Info / Uninstall ($className)")
            return true
        }

        if ((sessionManager.isStrictMode() || sessionManager.isUltraFocusActive()) &&
            isTamperSettingsMatch(className, combined, bodySnippet)
        ) {
            Log.d(TAG, "Blocking tamper Settings screen ($className): $eventTitle")
            sessionManager.recordShieldDiagnostic("SETTINGS_TAMPER", packageName, "Tamper menu: $className")
            performGlobalAction(GLOBAL_ACTION_BACK)
            blockApp(packageName, isSettingsAttempt = true)
            return true
        }
        return false
    }

    private fun collectSettingsHeaderAndBody(
        root: AccessibilityNodeInfo,
        maxNodes: Int
    ): Pair<String, String> {
        val headerSb = StringBuilder()
        val bodySb = StringBuilder()

        // Direct native text queries catch deep/collapsed Samsung One UI App Info titles & Uninstall buttons in O(1)
        val targetedQueries = listOf(
            "GetBackToWork",
            "Get Back To Work",
            "com.getbacktowork",
            "Uninstall",
            "Force stop",
            "App info",
            "Deactivate",
            "Device admin"
        )
        for (query in targetedQueries) {
            val matches = try {
                root.findAccessibilityNodeInfosByText(query)
            } catch (_: Exception) {
                emptyList()
            } ?: emptyList()
            for (match in matches) {
                val t = match.text?.toString()
                val d = match.contentDescription?.toString()
                if (!t.isNullOrBlank()) bodySb.append(t).append(' ')
                if (!d.isNullOrBlank()) bodySb.append(d).append(' ')
                @Suppress("DEPRECATION")
                match.recycle()
            }
        }

        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        var headerCount = 0
        while (queue.isNotEmpty() && visited < maxNodes) {
            val node = queue.removeFirst()
            visited++
            val viewId = node.viewIdResourceName?.lowercase().orEmpty()
            val isToolbarOrTitle = viewId.contains("collapsing") ||
                viewId.contains("action_bar") ||
                viewId.contains("toolbar")

            val t = node.text?.toString()
            val d = node.contentDescription?.toString()
            for (str in listOf(t, d)) {
                if (!str.isNullOrBlank()) {
                    bodySb.append(str).append(' ')
                    if (isToolbarOrTitle || headerCount < 3) {
                        headerSb.append(str).append(' ')
                        headerCount++
                    }
                }
            }
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                queue.add(child)
            }
            if (node != root) {
                @Suppress("DEPRECATION")
                node.recycle()
            }
        }
        while (queue.isNotEmpty()) {
            val leftover = queue.removeFirst()
            if (leftover != root) {
                @Suppress("DEPRECATION")
                leftover.recycle()
            }
        }
        return headerSb.toString() to bodySb.toString()
    }

    private fun isPackageInstallerPackage(pkg: String): Boolean {
        val lower = pkg.lowercase()
        return pkg == "com.google.android.packageinstaller" ||
            pkg == "com.android.packageinstaller" ||
            pkg == "com.samsung.android.packageinstaller" ||
            pkg == "com.samsung.android.kidsinstaller" ||
            lower.contains("packageinstaller")
    }

    private fun isSystemSettingsPackage(pkg: String): Boolean {
        if (sessionManager.isSystemFrameworkOrInputService(pkg)) return false
        return pkg == "com.android.settings" ||
            pkg == "com.android.settings.intelligence" ||
            pkg == "com.samsung.accessibility" ||
            pkg.startsWith("com.samsung.accessibility.") ||
            pkg.startsWith("com.android.settings.") ||
            pkg.startsWith("com.samsung.android.settings")
    }

    /**
     * Unconditional protection on Package Installers / OEM Cleaners against mid-session
     * app uninstallation or background process killing.
     */
    private fun isAlwaysBlockedInstallerOrSecurity(pkg: String): Boolean {
        if (sessionManager.isSystemFrameworkOrInputService(pkg)) return false
        val lower = pkg.lowercase()

        if (pkg == "com.google.android.packageinstaller" ||
            pkg == "com.android.packageinstaller" ||
            lower.contains("packageinstaller")
        ) return true

        if (pkg == "com.samsung.android.lool" ||
            pkg == "com.samsung.android.sm" ||
            pkg == "com.samsung.android.sm_cn"
        ) return true

        if (pkg == "com.miui.securitycenter" || pkg.startsWith("com.miui.cleanmaster")) return true
        if (pkg == "com.coloros.safecenter" || pkg == "com.oplus.safecenter") return true
        if (pkg == "com.iqoo.secure" || pkg == "com.vivo.permissionmanager") return true
        if (pkg == "com.huawei.systemmanager") return true

        return false
    }

    private fun isLauncher(pkg: String): Boolean {
        if (isSystemSettingsPackage(pkg) || pkg == applicationContext.packageName) return false
        if (launcherPackages.contains(pkg)) return true

        if (launcherPackages.isEmpty()) {
            loadLauncherPackages()
        }
        return launcherPackages.contains(pkg)
    }

    private fun loadLauncherPackages() {
        try {
            val intent = Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_HOME)
            }
            val pm = packageManager
            val resolveInfos = pm.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
            for (info in resolveInfos) {
                val pkg = info.activityInfo?.packageName ?: continue
                val actName = info.activityInfo?.name.orEmpty()
                // Settings declares FallbackHome under CATEGORY_HOME on AOSP/Samsung; never classify Settings as a launcher.
                if (!isSystemSettingsPackage(pkg) && !actName.endsWith("FallbackHome")) {
                    launcherPackages.add(pkg)
                }
            }
        } catch (e: Exception) {
            launcherPackages.add("com.google.android.apps.nexuslauncher")
            launcherPackages.add("com.android.launcher3")
            launcherPackages.add("com.sec.android.app.launcher")
        }
    }

    override fun onInterrupt() {}
}
