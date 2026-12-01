package com.getbacktowork.app.data

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.telecom.TelecomManager
import com.getbacktowork.app.service.FocusTimerService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

class FocusSessionManager internal constructor(
    private val context: Context?,
    private val prefs: SharedPreferences,
    private val clock: () -> Long,
    private val startTimerService: (Int) -> Unit,
    private val stopTimerService: () -> Unit
) {

    constructor(context: Context) : this(
        context = context,
        prefs = context.getSharedPreferences("get_back_to_work_prefs", Context.MODE_PRIVATE),
        clock = { System.currentTimeMillis() },
        startTimerService = { durationMinutes ->
            val serviceIntent = Intent(context, FocusTimerService::class.java).apply {
                action = FocusTimerService.ACTION_START_TIMER
                putExtra(FocusTimerService.EXTRA_DURATION_MINUTES, durationMinutes)
            }
            context.startForegroundService(serviceIntent)
        },
        stopTimerService = {
            context.stopService(Intent(context, FocusTimerService::class.java))
        }
    )

    private val selfPackageName: String = context?.packageName ?: "com.getbacktowork.focus"

    data class SessionState(
        val isActive: Boolean = false,
        val remainingMillis: Long = 0L,
        val totalDurationMinutes: Int = 25,
        val isStrictMode: Boolean = true,
        val allowedAppsCount: Int = 0,
        val isEmergencyPassActive: Boolean = false,
        val emergencyPassRemainingMillis: Long = 0L,
        val remainingPassesToday: Int = 2
    )

    data class HolidayState(
        val isMasterEnabled: Boolean = false,
        val isHolidayActiveToday: Boolean = false,
        val isManualHolidayEnabled: Boolean = false,
        val isAutoScheduleEnabled: Boolean = false,
        val scheduledDays: Set<Int> = setOf(java.util.Calendar.SUNDAY, java.util.Calendar.SATURDAY),
        val plannedHolidayDates: Set<String> = emptySet(),
        val tomorrowDate: String = "",
        val scheduledEffectiveFromDate: String = "",
        val limitType: String = LIMIT_TYPE_REELS, // "REELS" or "MINUTES"
        val baseLimitValue: Int = 100,
        val limitValue: Int = 100,
        val reelsScrolledToday: Int = 0,
        val minutesUsedToday: Int = 0,
        val isLimitReached: Boolean = false,
        val isSnoozed: Boolean = false
    )

    data class TravelState(
        val isTravelActive: Boolean = false,
        val remainingMillis: Long = 0L,
        val durationHours: Int = 2,
        val destinationNote: String = ""
    )

    data class UltraFocusState(
        val isEnabled: Boolean = false,
        val startTime: Long = 0L,
        val durationHours: Int = 24,
        val canQuitNormally: Boolean = false,
        val remainingUntil24hMillis: Long = 0L,
        val isEmergency30mActive: Boolean = false,
        val emergency30mRemainingMillis: Long = 0L,
        val hasUsedEmergency30mToday: Boolean = false,
        val isTransitPassActive: Boolean = false,
        val transitPassRemainingMillis: Long = 0L
    )

    data class DailyDiaryEntry(
        val date: String,
        val focusedMinutes: Int = 0,
        val coldTurkeyMinutes: Int = 0,
        val screenMinutes: Int = 0,
        val distractingMinutes: Int = 0,
        val reelsWatched: Int = 0,
        val note: String = ""
    )

    enum class AdviceLevel { GOOD, CAUTION, LOCK_RECOMMENDED }

    data class CoachAdvice(
        val headline: String,
        val detail: String,
        val level: AdviceLevel,
        val screenUsedMinutes: Int,
        val screenGoalMinutes: Int,
        val focusedMinutes: Int,
        val streakDays: Int,
        val reelsWatched: Int = 0,
        val reelsGoal: Int = DEFAULT_DAILY_REELS_GOAL
    )

    data class ReflectionEntry(
        val timestamp: Long,
        val date: String,
        val reason: String
    )

    data class WhitelistGroup(
        val name: String,
        val packages: Set<String>,
        val isCustom: Boolean = true
    )

    data class YearProgressInfo(
        val year: Int,
        val dayOfYear: Int,
        val totalDays: Int,
        val daysRemaining: Int,
        val elapsedPercent: Int
    )

    data class FocusScheduleConfig(
        val workEnabled: Boolean = false,
        val workStartMinute: Int = 9 * 60,
        val workEndMinute: Int = 17 * 60,
        val workDays: Set<Int> = setOf(
            java.util.Calendar.MONDAY,
            java.util.Calendar.TUESDAY,
            java.util.Calendar.WEDNESDAY,
            java.util.Calendar.THURSDAY,
            java.util.Calendar.FRIDAY
        ),
        val sleepEnabled: Boolean = false,
        val sleepStartMinute: Int = 23 * 60,
        val sleepEndMinute: Int = 7 * 60,
        val isWorkActiveNow: Boolean = false,
        val isSleepActiveNow: Boolean = false
    )

    data class BlockedNotificationItem(
        val id: String,
        val packageName: String,
        val appName: String,
        val title: String,
        val preview: String,
        val timestamp: Long
    )

    data class AppDailyCap(
        val packageName: String,
        val maxMinutesPerDay: Int = 0,
        val maxOpensPerDay: Int = 0
    )

    data class AppTodayUsage(
        val packageName: String,
        val date: String,
        val opens: Int = 0,
        val minutes: Int = 0
    )

    data class ShieldDiagnosticEvent(
        val timestamp: Long,
        val category: String,
        val packageName: String,
        val detail: String
    )

    data class DistractionAppRule(
        val label: String,
        val category: String,
        val packages: Set<String>,
        val domains: Set<String>
    )

    data class DetectedDistractionApp(
        val packageName: String,
        val appName: String,
        val category: String,
        val statusLabel: String,
        val isHardBlocked: Boolean,
        val remainingNormalMinutes: Int?
    )

    data class LauncherWallpaperState(
        val isEnabled: Boolean = false,
        val dimPercent: Int = DEFAULT_WALLPAPER_DIM_PERCENT,
        val version: Long = 0L
    ) {
        /** Computes the black scrim opacity, enforcing stronger dimming during active lock modes. */
        fun effectiveDimAlpha(isLockActive: Boolean): Float {
            val effectivePct = if (isLockActive) {
                dimPercent.coerceAtLeast(LOCK_MODE_MIN_WALLPAPER_DIM_PERCENT)
            } else {
                dimPercent
            }
            return effectivePct.coerceIn(0, MAX_WALLPAPER_DIM_PERCENT) / 100f
        }
    }

    private val _sessionState = MutableStateFlow(getCurrentState())
    val sessionState: StateFlow<SessionState> = _sessionState.asStateFlow()

    private val _allowedPackagesFlow = MutableStateFlow(getAllowedPackages())
    val allowedPackagesFlow: StateFlow<Set<String>> = _allowedPackagesFlow.asStateFlow()

    private val _savedGroupsFlow = MutableStateFlow(getSavedGroupsInternal())
    val savedGroupsFlow: StateFlow<List<WhitelistGroup>> = _savedGroupsFlow.asStateFlow()

    private val _adultFilterFlow = MutableStateFlow(isAdultFilterEnabled())
    val adultFilterFlow: StateFlow<Boolean> = _adultFilterFlow.asStateFlow()

    private val _blockIncognitoFlow = MutableStateFlow(isBlockIncognitoEnabled())
    val blockIncognitoFlow: StateFlow<Boolean> = _blockIncognitoFlow.asStateFlow()

    private val _holidayStateFlow = MutableStateFlow(getHolidayStateInternal())
    val holidayStateFlow: StateFlow<HolidayState> = _holidayStateFlow.asStateFlow()

    private val _travelStateFlow = MutableStateFlow(getTravelStateInternal())
    val travelStateFlow: StateFlow<TravelState> = _travelStateFlow.asStateFlow()

    private val _ultraFocusStateFlow = MutableStateFlow(getUltraFocusStateInternal())
    val ultraFocusStateFlow: StateFlow<UltraFocusState> = _ultraFocusStateFlow.asStateFlow()

    private val _diaryEntriesFlow = MutableStateFlow(loadDiaryEntriesInternal())
    val diaryEntriesFlow: StateFlow<List<DailyDiaryEntry>> = _diaryEntriesFlow.asStateFlow()

    private val _dailyScreenGoalFlow = MutableStateFlow(getDailyScreenGoalMinutes())
    val dailyScreenGoalFlow: StateFlow<Int> = _dailyScreenGoalFlow.asStateFlow()

    private val _dailyReelsGoalFlow = MutableStateFlow(getDailyReelsGoalCount())
    val dailyReelsGoalFlow: StateFlow<Int> = _dailyReelsGoalFlow.asStateFlow()

    private val _reelsOverlayEnabledFlow = MutableStateFlow(isReelsOverlayEnabled())
    val reelsOverlayEnabledFlow: StateFlow<Boolean> = _reelsOverlayEnabledFlow.asStateFlow()

    private val _dailyGoalReminderFlow = MutableStateFlow(isDailyGoalReminderEnabled())
    val dailyGoalReminderFlow: StateFlow<Boolean> = _dailyGoalReminderFlow.asStateFlow()

    private val _homePinnedPackagesFlow = MutableStateFlow(getHomePinnedPackages())
    val homePinnedPackagesFlow: StateFlow<Set<String>> = _homePinnedPackagesFlow.asStateFlow()

    private val _homePinnedOrderFlow = MutableStateFlow(getHomePinnedOrder())
    val homePinnedOrderFlow: StateFlow<List<String>> = _homePinnedOrderFlow.asStateFlow()

    private val _homePinnedCustomizedFlow = MutableStateFlow(isHomePinnedCustomized())
    val homePinnedCustomizedFlow: StateFlow<Boolean> = _homePinnedCustomizedFlow.asStateFlow()

    private val _lifeGoalsFlow = MutableStateFlow(getLifeGoals())
    val lifeGoalsFlow: StateFlow<List<String>> = _lifeGoalsFlow.asStateFlow()

    private val _scheduleConfigFlow = MutableStateFlow(getScheduleConfigInternal())
    val scheduleConfigFlow: StateFlow<FocusScheduleConfig> = _scheduleConfigFlow.asStateFlow()

    private val _blockShortsInFocusFlow = MutableStateFlow(isBlockShortsInFocus())
    val blockShortsInFocusFlow: StateFlow<Boolean> = _blockShortsInFocusFlow.asStateFlow()

    private val _blockYtHomeFeedFlow = MutableStateFlow(isBlockYtHomeFeed())
    val blockYtHomeFeedFlow: StateFlow<Boolean> = _blockYtHomeFeedFlow.asStateFlow()

    private val _blockIgExploreFlow = MutableStateFlow(isBlockIgExplore())
    val blockIgExploreFlow: StateFlow<Boolean> = _blockIgExploreFlow.asStateFlow()

    private val _blockSocialFeedsFlow = MutableStateFlow(isBlockSocialAlgoFeeds())
    val blockSocialFeedsFlow: StateFlow<Boolean> = _blockSocialFeedsFlow.asStateFlow()

    private val _blockedDomainsFlow = MutableStateFlow(getBlockedDomains())
    val blockedDomainsFlow: StateFlow<Set<String>> = _blockedDomainsFlow.asStateFlow()

    private val _alwaysBlockDomainsFlow = MutableStateFlow(isAlwaysBlockDomainsEnabled())
    val alwaysBlockDomainsFlow: StateFlow<Boolean> = _alwaysBlockDomainsFlow.asStateFlow()

    private val _blockShortsAlwaysFlow = MutableStateFlow(isBlockShortsAlways())
    val blockShortsAlwaysFlow: StateFlow<Boolean> = _blockShortsAlwaysFlow.asStateFlow()

    private val _alwaysEnforceSurgicalFeedsFlow = MutableStateFlow(isAlwaysEnforceSurgicalFeedsEnabled())
    val alwaysEnforceSurgicalFeedsFlow: StateFlow<Boolean> = _alwaysEnforceSurgicalFeedsFlow.asStateFlow()

    private val _cooldownSecondsFlow = MutableStateFlow(getCooldownSeconds())
    val cooldownSecondsFlow: StateFlow<Int> = _cooldownSecondsFlow.asStateFlow()

    private val _cooldownPackagesFlow = MutableStateFlow(getCooldownPackages())
    val cooldownPackagesFlow: StateFlow<Set<String>> = _cooldownPackagesFlow.asStateFlow()

    private val _customAppNamesFlow = MutableStateFlow(getCustomAppNames())
    val customAppNamesFlow: StateFlow<Map<String, String>> = _customAppNamesFlow.asStateFlow()

    private val _earnedScrollUntilFlow = MutableStateFlow(getEarnedScrollEndTime())
    val earnedScrollUntilFlow: StateFlow<Long> = _earnedScrollUntilFlow.asStateFlow()

    private val _blockedNotificationsFlow = MutableStateFlow(getBlockedNotifications())
    val blockedNotificationsFlow: StateFlow<List<BlockedNotificationItem>> = _blockedNotificationsFlow.asStateFlow()

    private val _appDailyCapsFlow = MutableStateFlow(getAppDailyCaps())
    val appDailyCapsFlow: StateFlow<Map<String, AppDailyCap>> = _appDailyCapsFlow.asStateFlow()

    private val _appTodayUsageFlow = MutableStateFlow(getAppTodayUsageMap())
    val appTodayUsageFlow: StateFlow<Map<String, AppTodayUsage>> = _appTodayUsageFlow.asStateFlow()

    private val _shieldDiagnosticsFlow = MutableStateFlow(getShieldDiagnostics())
    val shieldDiagnosticsFlow: StateFlow<List<ShieldDiagnosticEvent>> = _shieldDiagnosticsFlow.asStateFlow()

    private val _launcherWallpaperStateFlow = MutableStateFlow(getLauncherWallpaperState())
    val launcherWallpaperStateFlow: StateFlow<LauncherWallpaperState> = _launcherWallpaperStateFlow.asStateFlow()

    private val _accessibilityPausedForBankingFlow = MutableStateFlow(isAccessibilityPausedForBanking())
    val accessibilityPausedForBankingFlow: StateFlow<Boolean> = _accessibilityPausedForBankingFlow.asStateFlow()

    private val _autoPauseShieldBankingFlow = MutableStateFlow(isAutoPauseShieldForBankingEnabled())
    val autoPauseShieldBankingFlow: StateFlow<Boolean> = _autoPauseShieldBankingFlow.asStateFlow()

    private val _autoSyncAppWebBlocksFlow = MutableStateFlow(isAutoSyncBlockedAppsToWebEnabled())
    val autoSyncAppWebBlocksFlow: StateFlow<Boolean> = _autoSyncAppWebBlocksFlow.asStateFlow()

    private val _normalModeAppCapMinutesFlow = MutableStateFlow(getNormalModeAppCapMinutes())
    val normalModeAppCapMinutesFlow: StateFlow<Int> = _normalModeAppCapMinutesFlow.asStateFlow()

    private val _antiUninstallGuardFlow = MutableStateFlow(isAntiUninstallGuardEnabled())
    val antiUninstallGuardFlow: StateFlow<Boolean> = _antiUninstallGuardFlow.asStateFlow()

    companion object {
        const val LIMIT_TYPE_REELS = "REELS"
        const val LIMIT_TYPE_MINUTES = "MINUTES"
        const val DEFAULT_DAILY_REELS_GOAL = 20
        const val DEFAULT_NORMAL_MODE_APP_CAP_MINUTES = 20
        const val DEFAULT_WALLPAPER_DIM_PERCENT = 65
        const val MAX_WALLPAPER_DIM_PERCENT = 90
        const val LOCK_MODE_MIN_WALLPAPER_DIM_PERCENT = 70

        val DISTRACTION_CATALOG: List<DistractionAppRule> = listOf(
            DistractionAppRule("Reddit", "Social", setOf("com.reddit.frontpage", "com.andrewshu.android.reddit"), setOf("reddit.com", "redd.it")),
            DistractionAppRule("YouTube", "Video & Shorts", setOf("com.google.android.youtube", "app.revanced.android.youtube"), setOf("youtube.com", "youtu.be", "m.youtube.com")),
            DistractionAppRule("Instagram", "Social & Reels", setOf("com.instagram.android", "com.instagram.lite"), setOf("instagram.com", "instagr.am")),
            DistractionAppRule("X (Twitter)", "Social", setOf("com.twitter.android"), setOf("x.com", "twitter.com")),
            DistractionAppRule("TikTok", "Short Video", setOf("com.zhiliaoapp.musically", "com.ss.android.ugc.trill"), setOf("tiktok.com")),
            DistractionAppRule("Facebook", "Social & Reels", setOf("com.facebook.katana", "com.facebook.lite"), setOf("facebook.com", "fb.watch", "fb.com")),
            DistractionAppRule("Snapchat", "Social", setOf("com.snapchat.android"), setOf("snapchat.com")),
            DistractionAppRule("Threads", "Social", setOf("com.instagram.barcelona"), setOf("threads.net")),
            DistractionAppRule("Pinterest", "Visual Feed", setOf("com.pinterest"), setOf("pinterest.com", "pin.it")),
            DistractionAppRule("Discord", "Communities", setOf("com.discord"), setOf("discord.com", "discord.gg")),
            DistractionAppRule("Twitch", "Streaming", setOf("tv.twitch.android.app"), setOf("twitch.tv")),
            DistractionAppRule("Netflix", "OTT Streaming", setOf("com.netflix.mediaclient"), setOf("netflix.com")),
            DistractionAppRule("Prime Video", "OTT Streaming", setOf("com.amazon.avod.thirdpartyclient", "com.amazon.amazonvideo.livingroom"), setOf("primevideo.com")),
            DistractionAppRule("JioHotstar", "OTT Streaming", setOf("in.startv.hotstar", "com.disney.disneyplus"), setOf("hotstar.com", "disneyplus.com")),
            DistractionAppRule("JioCinema", "OTT Streaming", setOf("com.jio.media.ondemand"), setOf("jiocinema.com")),
            DistractionAppRule("SonyLIV", "OTT Streaming", setOf("com.sonyliv"), setOf("sonyliv.com"))
        )

        private val BROWSER_PACKAGE_HINTS = listOf(
            "chrome", "sbrowser", "firefox", "brave", "opera", "duckduckgo", "emmx", "kiwi", "vivaldi", "browser"
        )

        private val GENERIC_DOMAIN_TOKENS = setOf(
            "news", "mail", "docs", "blog", "live", "play", "chat", "shop",
            "game", "apps", "home", "wiki", "bank", "work", "search", "cloud",
            "video", "music", "auth", "login", "store", "maps", "meet"
        )

        private const val KEY_IS_ACTIVE = "key_is_active"
        private const val KEY_END_TIME = "key_end_time"
        private const val KEY_DURATION_MINUTES = "key_duration_minutes"
        private const val KEY_STRICT_MODE = "key_strict_mode"
        private const val KEY_ALLOWED_PACKAGES = "key_allowed_packages"
        private const val KEY_SAVED_GROUPS = "key_saved_groups"
        private const val KEY_ADULT_FILTER_ENABLED = "key_adult_filter_enabled"
        private const val KEY_BLOCK_INCOGNITO_ENABLED = "key_block_incognito_enabled"
        private const val KEY_TRAVEL_END_TIME = "key_travel_end_time"
        private const val KEY_TRAVEL_DURATION_HOURS = "key_travel_duration_hours"
        private const val KEY_TRAVEL_NOTE = "key_travel_note"
        private const val MAX_DAILY_EMERGENCY_PASSES = 2
        private const val KEY_EMERGENCY_PASS_END_TIME = "key_emergency_pass_end_time"
        private const val KEY_EMERGENCY_PASS_DATE = "key_emergency_pass_date"
        private const val KEY_EMERGENCY_PASSES_USED = "key_emergency_passes_used"
        private const val KEY_REFLECTIONS_JOURNAL = "key_reflections_journal"

        private const val KEY_HOLIDAY_MASTER_ENABLED = "key_holiday_master_enabled"
        private const val KEY_HOLIDAY_MANUAL_ENABLED = "key_holiday_manual_enabled"
        private const val KEY_HOLIDAY_AUTO_SCHEDULE = "key_holiday_auto_schedule"
        private const val KEY_HOLIDAY_SCHEDULED_DAYS = "key_holiday_scheduled_days"
        private const val KEY_HOLIDAY_PLANNED_DATES = "key_holiday_planned_dates"
        private const val KEY_HOLIDAY_SCHED_EFFECTIVE_FROM = "key_holiday_sched_effective_from"
        private const val KEY_HOLIDAY_LIMIT_TYPE = "key_holiday_limit_type"
        private const val KEY_HOLIDAY_REELS_LIMIT_VALUE = "key_holiday_reels_limit_value"
        private const val KEY_HOLIDAY_MINUTES_LIMIT_VALUE = "key_holiday_minutes_limit_value"
        private const val KEY_HOLIDAY_DATE = "key_holiday_date"
        private const val KEY_HOLIDAY_REELS_COUNT = "key_holiday_reels_count"
        private const val KEY_HOLIDAY_MINUTES_COUNT = "key_holiday_minutes_count"
        private const val KEY_HOLIDAY_REELS_EXTENSION = "key_holiday_reels_extension"
        private const val KEY_HOLIDAY_MINUTES_EXTENSION = "key_holiday_minutes_extension"
        private const val KEY_HOLIDAY_SNOOZE_END_TIME = "key_holiday_snooze_end_time"

        private const val KEY_ULTRA_FOCUS_ENABLED = "key_ultra_focus_enabled"
        private const val KEY_ULTRA_FOCUS_START_TIME = "key_ultra_focus_start_time"
        private const val KEY_ULTRA_FOCUS_DURATION_HOURS = "key_ultra_focus_duration_hours"
        private const val KEY_ULTRA_FOCUS_EMERGENCY_DATE = "key_ultra_focus_emergency_date"
        private const val KEY_ULTRA_TRANSIT_END_TIME = "key_ultra_transit_end_time"
        private const val KEY_ULTRA_CREDIT_LAST_TIME = "key_ultra_credit_last_time"

        private const val KEY_SESSION_START_TIME = "key_session_start_time"
        private const val KEY_SESSION_CREDITED_MINUTES = "key_session_credited_minutes"

        private const val KEY_DAILY_LOGS_DATA = "key_daily_logs_data"
        private const val KEY_DAILY_SCREEN_GOAL_MINUTES = "key_daily_screen_goal_minutes"
        private const val KEY_DAILY_REELS_GOAL_COUNT = "key_daily_reels_goal_count"
        private const val KEY_REELS_OVERLAY_ENABLED = "key_reels_overlay_enabled"
        private const val KEY_DAILY_GOAL_REMINDER_ENABLED = "key_daily_goal_reminder_enabled"
        private const val KEY_TRAVEL_REELS_COUNT = "key_travel_reels_count"
        private const val KEY_TRAVEL_SCREEN_MINUTES = "key_travel_screen_minutes"
        private const val KEY_TRAVEL_USAGE_DATE = "key_travel_usage_date"
        private const val KEY_LONG_VIDEO_MINUTES_COUNT = "key_long_video_minutes_count"
        private const val KEY_LONG_VIDEO_MINUTES_DATE = "key_long_video_minutes_date"
        private const val KEY_HOME_PINNED_PACKAGES = "key_home_pinned_packages"
        private const val KEY_HOME_PINNED_ORDER = "key_home_pinned_order"
        private const val KEY_HOME_PINNED_CUSTOMIZED = "key_home_pinned_customized"
        private const val KEY_LAUNCHER_WALLPAPER_ENABLED = "key_launcher_wallpaper_enabled"
        private const val KEY_LAUNCHER_WALLPAPER_DIM = "key_launcher_wallpaper_dim"
        private const val KEY_LAUNCHER_WALLPAPER_VERSION = "key_launcher_wallpaper_version"
        private const val KEY_ACCESSIBILITY_PAUSED_BANKING = "key_accessibility_paused_banking"
        private const val KEY_AUTO_PAUSE_SHIELD_BANKING = "key_auto_pause_shield_banking"
        private const val KEY_AUTO_SYNC_APP_WEB_BLOCKS = "key_auto_sync_app_web_blocks"
        private const val KEY_NORMAL_MODE_APP_CAP_MINUTES = "key_normal_mode_app_cap_minutes"
        private const val KEY_ANTI_UNINSTALL_GUARD = "key_anti_uninstall_guard"

        private const val KEY_LIFE_GOALS = "key_life_goals"
        private const val KEY_WORK_SCHED_ENABLED = "key_work_sched_enabled"
        private const val KEY_WORK_SCHED_START = "key_work_sched_start"
        private const val KEY_WORK_SCHED_END = "key_work_sched_end"
        private const val KEY_WORK_SCHED_DAYS = "key_work_sched_days"
        private const val KEY_SLEEP_SCHED_ENABLED = "key_sleep_sched_enabled"
        private const val KEY_SLEEP_SCHED_START = "key_sleep_sched_start"
        private const val KEY_SLEEP_SCHED_END = "key_sleep_sched_end"
        private const val KEY_BLOCK_SHORTS_IN_FOCUS = "key_block_shorts_in_focus"
        private const val KEY_BLOCK_YT_HOME = "key_block_yt_home"
        private const val KEY_BLOCK_IG_EXPLORE = "key_block_ig_explore"
        private const val KEY_BLOCK_SOCIAL_ALGO = "key_block_social_algo"
        private const val KEY_BLOCKED_DOMAINS = "key_blocked_domains"
        private const val KEY_ALWAYS_BLOCK_DOMAINS = "key_always_block_domains"
        private const val KEY_BLOCK_SHORTS_ALWAYS = "key_block_shorts_always"
        private const val KEY_ALWAYS_ENFORCE_SURGICAL_FEEDS = "key_always_enforce_surgical_feeds"
        private const val KEY_COOLDOWN_SECONDS = "key_cooldown_seconds"
        private const val KEY_COOLDOWN_PACKAGES = "key_cooldown_packages"
        private const val KEY_COOLDOWN_PASSES = "key_cooldown_passes"
        private const val KEY_CUSTOM_APP_NAMES = "key_custom_app_names"
        private const val KEY_EARNED_SCROLL_END_TIME = "key_earned_scroll_end_time"
        private const val KEY_ONBOARDING_COMPLETED = "key_onboarding_completed"
        private const val KEY_BLOCKED_NOTIFICATIONS = "key_blocked_notifications"
        private const val KEY_APP_DAILY_CAPS = "key_app_daily_caps"
        private const val KEY_APP_TODAY_USAGE = "key_app_today_usage"
        private const val KEY_APP_USAGE_DATE = "key_app_usage_date"
        private const val KEY_SHIELD_DIAGNOSTICS = "key_shield_diagnostics"

        private val EXACT_DIALER_OR_EMERGENCY_PACKAGES = setOf(
            "com.android.phone",
            "com.android.dialer",
            "com.google.android.dialer",
            "com.samsung.android.dialer",
            "com.samsung.android.incallui",
            "com.android.incallui",
            "com.android.server.telecom",
            "com.samsung.android.telecom",
            "com.android.providers.telephony",
            "com.samsung.android.app.telephonyui",
            "com.samsung.android.telephonyui",
            "com.sec.android.app.telephonyui",
            "com.oneplus.dialer",
            "com.oplus.dialer",
            "com.miui.dialer",
            "com.asus.dialer",
            "com.sonyericsson.android.socialphonebook",
            "com.android.emergency",
            "com.google.android.apps.safetyhub",
            "com.samsung.android.app.sos"
        )

        private val DIALER_NAMESPACE_PREFIXES = listOf(
            "com.android.dialer.",
            "com.google.android.dialer.",
            "com.samsung.android.dialer.",
            "com.android.incallui.",
            "com.samsung.android.incallui.",
            "com.android.server.telecom.",
            "com.samsung.android.telecom."
        )

        val REALITY_CHECK_QUOTES = listOf(
            "Cold Turkey means zero retreat. You committed for 24 hours. No quitting, no excuses, no surrendering to cheap dopamine.",
            "Every urge to exit is your addiction begging to keep you weak. Defeat it. Live today, build your life, and refuse to surrender.",
            "You are trading your only youth, your highest potential, and your wildest dreams for cheap pixels on a piece of glass that will never remember your name.",
            "Nobody is coming to execute for you. Every single hour you spend numbing yourself on this phone is an hour of your future silently bleeding out into regret.",
            "Look at what you promised yourself. Are you going to be someone who achieved it, or someone who made excuses while swiping a glowing screen?",
            "The world does not reward intentions or consumption. It only rewards relentless, focused execution. Put the phone down and earn your self-respect.",
            "Your competition thanks you every time you unlock this phone. While you entertain yourself to escape boredom, they are building the life you dream about.",
            "You will blink, and five years will be gone. When you look back, you won't remember a single video you scrolled today—only the dream you abandoned to watch them.",
            "The pain of discipline weighs ounces. The pain of regret weighs tons. Choose which pain you want to carry before you unlock this phone.",
            "You don't need a break; you need results. Put this rectangle face down, look yourself in the mirror, and do the work you promised you would do."
        )

        @Volatile
        private var INSTANCE: FocusSessionManager? = null

        fun getInstance(context: Context): FocusSessionManager {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: FocusSessionManager(context.applicationContext).also { INSTANCE = it }
            }
        }
    }

    init {
        // Initialize default allowed apps (e.g. Phone/Dialer, Messages) if first launch
        val existing = prefs.getStringSet(KEY_ALLOWED_PACKAGES, null)
        if (existing == null) {
            val defaults = getDefaultAllowedPackages()
            prefs.edit().putStringSet(KEY_ALLOWED_PACKAGES, defaults).apply()
        }
        refreshState()
    }

    fun startSession(durationMinutes: Int, strictMode: Boolean = true) {
        val now = clock()
        val endTime = now + (durationMinutes * 60 * 1000L)

        prefs.edit()
            .putBoolean(KEY_IS_ACTIVE, true)
            .putLong(KEY_END_TIME, endTime)
            .putLong(KEY_SESSION_START_TIME, now)
            .putInt(KEY_SESSION_CREDITED_MINUTES, 0)
            .putInt(KEY_DURATION_MINUTES, durationMinutes)
            .putBoolean(KEY_STRICT_MODE, strictMode)
            .commit()

        refreshState()

        // Start background Foreground Timer Service
        startTimerService(durationMinutes)
        notifyWidgets()
    }

    fun stopSession(force: Boolean = false) {
        if (!force && isStrictMode() && isSessionActive()) {
            // Cannot stop if strict mode is active and timer has not elapsed
            return
        }

        syncSessionFocusCredit()

        prefs.edit()
            .putBoolean(KEY_IS_ACTIVE, false)
            .putLong(KEY_END_TIME, 0L)
            .putLong(KEY_SESSION_START_TIME, 0L)
            .putInt(KEY_SESSION_CREDITED_MINUTES, 0)
            .commit()

        refreshState()

        stopTimerService()
        notifyWidgets()
    }

    fun isSessionActive(): Boolean {
        val active = prefs.getBoolean(KEY_IS_ACTIVE, false)
        if (!active) return false

        syncSessionFocusCredit()

        val endTime = prefs.getLong(KEY_END_TIME, 0L)
        val now = clock()
        if (now >= endTime) {
            // Session elapsed cleanly
            prefs.edit()
                .putBoolean(KEY_IS_ACTIVE, false)
                .putLong(KEY_END_TIME, 0L)
                .putLong(KEY_SESSION_START_TIME, 0L)
                .putInt(KEY_SESSION_CREDITED_MINUTES, 0)
                .commit()
            return false
        }
        return true
    }

    private fun syncSessionFocusCredit() {
        val startTime = prefs.getLong(KEY_SESSION_START_TIME, 0L)
        val endTime = prefs.getLong(KEY_END_TIME, 0L)
        if (startTime <= 0L || endTime <= startTime) return

        val effectiveEnd = minOf(clock(), endTime)
        val totalElapsedMins = ((effectiveEnd - startTime) / 60_000L).toInt().coerceAtLeast(0)
        val alreadyCredited = prefs.getInt(KEY_SESSION_CREDITED_MINUTES, 0)
        val delta = totalElapsedMins - alreadyCredited
        if (delta > 0) {
            prefs.edit().putInt(KEY_SESSION_CREDITED_MINUTES, totalElapsedMins).commit()
            addFocusedMinutesToDiary(delta, isColdTurkey = false)
        }
    }

    /**
     * Determines whether unapproved apps should be actively blocked right now.
     * Returns true if a session is running and the user is NOT within an emergency pass cooldown,
     * OR if Ultra Focus Mode is enabled and user is not inside an active 30m emergency window.
     * Note: Travel Mode NEVER bypasses an active Strict Focus session.
     */
    fun shouldBlockApps(): Boolean {
        if (isSessionActive()) {
            return !isEmergencyPassActive()
        }
        if (isUltraFocusActive()) {
            if (isTravelModeActive()) return false
            return true
        }
        if (isScheduledFocusActiveNow()) {
            if (isEmergencyPassActive() || isTravelModeActive() || isEarnedScrollActive()) return false
            return true
        }
        return false
    }

    private fun getTodayDateString(): String {
        val sdf = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.getDefault())
        return sdf.format(java.util.Date(clock()))
    }

    fun getTomorrowDateString(): String {
        val cal = java.util.Calendar.getInstance().apply {
            timeInMillis = clock()
            add(java.util.Calendar.DAY_OF_YEAR, 1)
        }
        val sdf = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.getDefault())
        return sdf.format(cal.time)
    }

    fun isEmergencyPassActive(): Boolean {
        val passEndTime = prefs.getLong(KEY_EMERGENCY_PASS_END_TIME, 0L)
        val now = clock()
        return passEndTime > now
    }

    fun getRemainingEmergencyPasses(): Int {
        val today = getTodayDateString()
        val savedDate = prefs.getString(KEY_EMERGENCY_PASS_DATE, "")
        if (savedDate != today) {
            prefs.edit().putString(KEY_EMERGENCY_PASS_DATE, today).putInt(KEY_EMERGENCY_PASSES_USED, 0).commit()
            return MAX_DAILY_EMERGENCY_PASSES
        }
        val used = prefs.getInt(KEY_EMERGENCY_PASSES_USED, 0)
        return (MAX_DAILY_EMERGENCY_PASSES - used).coerceAtLeast(0)
    }

    fun activateEmergencyPass(durationMinutes: Int = 5): Boolean {
        val remaining = getRemainingEmergencyPasses()
        if (remaining <= 0) return false

        val used = prefs.getInt(KEY_EMERGENCY_PASSES_USED, 0)
        val now = clock()
        val passEndTime = now + (durationMinutes * 60 * 1000L)

        prefs.edit()
            .putInt(KEY_EMERGENCY_PASSES_USED, used + 1)
            .putLong(KEY_EMERGENCY_PASS_END_TIME, passEndTime)
            .commit()

        refreshState()
        return true
    }

    fun endEmergencyPassEarly() {
        prefs.edit().putLong(KEY_EMERGENCY_PASS_END_TIME, 0L).commit()
        refreshState()
    }

    fun getEmergencyPassRemainingMillis(): Long {
        val passEndTime = prefs.getLong(KEY_EMERGENCY_PASS_END_TIME, 0L)
        val now = clock()
        val diff = passEndTime - now
        return if (diff > 0) diff else 0L
    }

    fun saveReflection(reason: String) {
        try {
            val existingJson = prefs.getString(KEY_REFLECTIONS_JOURNAL, "[]") ?: "[]"
            val array = org.json.JSONArray(existingJson)
            val obj = org.json.JSONObject().apply {
                put("timestamp", clock())
                put("date", getTodayDateString())
                put("reason", reason.trim())
            }
            array.put(obj)
            prefs.edit().putString(KEY_REFLECTIONS_JOURNAL, array.toString()).commit()
        } catch (e: Exception) {
            // ignore
        }
    }

    fun getReflections(): List<ReflectionEntry> {
        val list = mutableListOf<ReflectionEntry>()
        val rawJson = prefs.getString(KEY_REFLECTIONS_JOURNAL, "[]") ?: "[]"
        try {
            val arr = org.json.JSONArray(rawJson)
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                list.add(
                    ReflectionEntry(
                        timestamp = obj.optLong("timestamp", 0L),
                        date = obj.optString("date", ""),
                        reason = obj.optString("reason", "")
                    )
                )
            }
        } catch (e: Exception) {
            // ignore
        }
        return list.reversed()
    }

    fun getRemainingMillis(): Long {
        if (!isSessionActive()) return 0L
        val endTime = prefs.getLong(KEY_END_TIME, 0L)
        val diff = endTime - clock()
        return if (diff > 0) diff else 0L
    }

    fun isStrictMode(): Boolean {
        return prefs.getBoolean(KEY_STRICT_MODE, true)
    }

    fun getAllowedPackages(): Set<String> {
        val set = prefs.getStringSet(KEY_ALLOWED_PACKAGES, emptySet()) ?: emptySet()
        val result = mutableSetOf<String>()
        // Filter out any legacy fallback packages so only real user apps show
        for (pkg in set) {
            if (pkg != selfPackageName &&
                pkg != "com.google.android.dialer" &&
                pkg != "com.android.dialer" &&
                pkg != "com.android.phone"
            ) {
                result.add(pkg)
            }
        }
        getDefaultDialerPackage()?.let { result.add(it) }
        return result
    }

    fun isWhitelistLocked(): Boolean {
        return (isSessionActive() && isStrictMode()) || isUltraFocusActive()
    }

    /**
     * True whenever a strict or enforced lock is active (Strict Focus session even during an Emergency
     * Pass, Cold Turkey / Ultra Focus even during its 30m Emergency window, an active Work/Sleep
     * schedule, or active blocking), preventing disabling guards, filters, or Accessibility pause.
     */
    fun isSecurityLockActive(): Boolean {
        return isWhitelistLocked() || isScheduledFocusActiveNow() || shouldBlockApps()
    }

    private fun updateLockedFilterBoolean(
        key: String,
        flow: MutableStateFlow<Boolean>,
        enabled: Boolean
    ): Boolean {
        if (!enabled && isSecurityLockActive()) {
            return false
        }
        prefs.edit().putBoolean(key, enabled).commit()
        flow.value = enabled
        return true
    }

    fun setAllowedPackages(packages: Set<String>): Boolean {
        if (isWhitelistLocked()) {
            return false
        }
        val cleaned = packages.filter {
            it != selfPackageName &&
            it != "com.google.android.dialer" &&
            it != "com.android.dialer" &&
            it != "com.android.phone"
        }.toSet()
        prefs.edit().putStringSet(KEY_ALLOWED_PACKAGES, HashSet(cleaned)).commit()
        _allowedPackagesFlow.value = getAllowedPackages()
        refreshState()
        return true
    }

    fun toggleAppAllowed(packageName: String): Boolean {
        if (isWhitelistLocked()) {
            return false
        }
        val current = (prefs.getStringSet(KEY_ALLOWED_PACKAGES, emptySet()) ?: emptySet()).toMutableSet()
        if (current.contains(packageName)) {
            current.remove(packageName)
        } else {
            current.add(packageName)
        }
        return setAllowedPackages(current)
    }

    fun isAppAllowed(packageName: String): Boolean {
        // Our app is always allowed
        if (packageName == selfPackageName) return true

        // Essential emergency/phone services are always allowed
        if (isDialerOrEmergencyPackage(packageName)) return true

        // System framework, biometrics, credentials, autofill, keyboards & OS utilities
        if (isSystemFrameworkOrInputService(packageName)) return true

        // Transit Lifeline inside Cold Turkey: allow maps, ride-hailing, rail/airlines & weather only
        if (isUltraFocusActive() && isUltraFocusTransitActive() && isTransitEssentialApp(packageName)) {
            return true
        }

        val allowed = getAllowedPackages()
        return allowed.contains(packageName)
    }

    fun isTransitEssentialApp(packageName: String): Boolean {
        val lower = packageName.lowercase()
        return lower == "com.google.android.apps.maps" ||
            lower == "com.waze" ||
            lower == "net.osmand" ||
            lower == "com.ubercab" ||
            lower == "com.olacabs.customer" ||
            lower == "me.lyft.android" ||
            lower == "com.rapido.passenger" ||
            lower == "com.indrive.passenger" ||
            lower == "in.redbus.android" ||
            lower == "cris.org.in.prs.ima" ||
            lower == "com.ixigo.train.ixitrain" ||
            lower == "com.makemytrip" ||
            lower == "com.goibibo" ||
            lower == "com.indigo.android" ||
            lower == "com.moovit" ||
            lower == "com.citymapper.app.release" ||
            lower == "com.sec.android.daemonapp" ||
            lower == "com.google.android.apps.weather" ||
            lower == "com.google.android.apps.nbu.paisa.user" ||
            lower == "com.phonepe.app" ||
            lower == "net.one97.paytm"
    }

    fun isSystemFrameworkOrInputService(pkg: String): Boolean {
        val lower = pkg.lowercase()

        // 1. Google Play Services & Play Core
        if (lower == "com.google.android.gms" || lower == "com.google.android.gsf") return true

        // 2. Android Credential Manager & Autofill
        if (lower == "com.android.credentialmanager" || lower.contains("credentialmanager")) return true

        // 3. Biometrics, Fingerprint & Face Authentication
        if (lower.contains("biometric") || lower.contains("fingerprint")) return true

        // 4. Android Core & Permission Controllers
        if (lower == "android" ||
            lower == "com.android.permissioncontroller" ||
            lower == "com.google.android.permissioncontroller" ||
            lower == "com.samsung.android.permissioncontroller" ||
            lower.endsWith(".permissioncontroller")
        ) return true

        // 5. System File Pickers & Intent Resolvers
        if (lower == "com.android.documentsui" ||
            lower == "com.google.android.documentsui" ||
            lower == "com.android.intentresolver" ||
            lower == "com.sec.android.app.myfiles"
        ) return true

        // 6. WebViews & VPN Dialogs
        if (lower == "com.android.webview" ||
            lower == "com.google.android.webview" ||
            lower == "com.android.vpndialogs"
        ) return true

        // 7. Keyboards / Input Method Editors & Autofill (e.g. Samsung Pass)
        if (lower.contains("inputmethod") ||
            lower.contains("honeyboard") ||
            lower.contains("swiftkey") ||
            lower.contains("keyboard") ||
            lower.contains("samsungpass") ||
            lower.contains("authfw") ||
            lower.contains("autofill")
        ) return true

        // 8. OEM Assistant / Edge Services (Samsung Edge Panel only; never blanket-allow Game Hub)
        if (lower == "com.samsung.android.app.cocktailbarservice") return true

        // 9. Essential Non-Addictive OS Utilities, QR Scanners, 2FA & Connectivity
        if (isEssentialSystemUtility(lower)) return true

        return false
    }

    /**
     * Permits essential on-device productivity & safety tools (QR scanners/camera, clock/alarms,
     * calculator, contacts, voice notes, 2FA authenticators, USB/MTP, NFC wallets, screenshot/share,
     * and lockscreen/AOD services) so Cold Turkey never breaks real-world tasks or notification actions.
     */
    fun isEssentialSystemUtility(pkgLower: String): Boolean {
        val lower = pkgLower.lowercase()

        // Built-in Camera & QR Code Scanners (e.g. Samsung Quick Settings QR tile launches sec.android.app.camera)
        if (lower == "com.sec.android.app.camera" ||
            lower == "com.google.android.googlecamera" ||
            lower == "com.android.camera" ||
            lower == "com.android.camera2" ||
            lower == "com.oneplus.camera" ||
            lower == "com.oplus.camera" ||
            lower == "com.miui.camera" ||
            lower == "com.huawei.camera" ||
            lower.contains("qrscanner") ||
            lower.contains("qrcode") ||
            lower.contains("barcodescanner")
        ) return true

        // Clocks, Alarms & Timers
        if (lower == "com.sec.android.app.clockpackage" ||
            lower == "com.google.android.deskclock" ||
            lower == "com.android.deskclock"
        ) return true

        // Calculator, Contacts & Voice Recorder
        if (lower == "com.sec.android.app.popupcalculator" ||
            lower == "com.google.android.calculator" ||
            lower == "com.android.calculator2" ||
            lower == "com.samsung.android.app.contacts" ||
            lower == "com.google.android.contacts" ||
            lower == "com.android.contacts" ||
            lower == "com.sec.android.app.voicenote" ||
            lower == "com.google.android.apps.recorder" ||
            lower == "com.android.soundrecorder"
        ) return true

        // Two-Factor Authenticators (2FA / MFA prompts from notifications)
        if (lower == "com.google.android.apps.authenticator2" ||
            lower == "com.azure.authenticator" ||
            lower == "com.duosecurity.duomobile" ||
            lower == "com.okta.android.auth" ||
            lower == "com.authy.authy" ||
            lower == "com.yubico.yubioath" ||
            lower == "com.bitwarden.authenticator"
        ) return true

        // USB Transfer, Quick Share, Cast, Connectivity & Captures
        if (lower == "com.samsung.android.mtp" ||
            lower == "com.samsung.android.mtpapplication" ||
            lower == "com.android.mtp" ||
            lower == "com.android.bluetooth" ||
            lower == "com.google.android.bluetooth" ||
            lower == "com.android.wifi.dialog" ||
            lower == "com.android.networkstack.tethering" ||
            lower == "com.samsung.android.app.sharelive" ||
            lower == "com.samsung.android.mdx.quickboard" ||
            lower == "com.samsung.android.app.smartcapture" ||
            lower == "com.samsung.android.app.screenrecorder" ||
            lower == "com.samsung.android.app.chooser" ||
            lower == "com.android.printspooler" ||
            lower == "com.google.android.apps.pdfviewer" ||
            lower == "com.samsung.android.app.clipboarduiservice"
        ) return true

        // Wallets / Tap-to-Pay NFC
        if (lower == "com.samsung.android.spay" ||
            lower == "com.samsung.android.spaymini" ||
            lower == "com.google.android.apps.walletnfcrel"
        ) return true

        // Lockscreen / AOD / Emergency & Safety (never launch blocker over AOD or SOS)
        if (lower == "com.samsung.android.app.aodservice" ||
            lower == "com.android.keyguard" ||
            lower == "com.samsung.android.keyguard" ||
            lower == "com.android.emergency" ||
            lower == "com.google.android.apps.safetyhub" ||
            lower == "com.samsung.android.app.sos"
        ) return true

        return false
    }

    private fun isDialerOrEmergencyPackage(pkg: String): Boolean {
        val defaultDialer = getDefaultDialerPackage()
        if (pkg == defaultDialer) return true

        val lower = pkg.lowercase()
        if (lower in EXACT_DIALER_OR_EMERGENCY_PACKAGES ||
            DIALER_NAMESPACE_PREFIXES.any { lower.startsWith(it) }
        ) {
            return true
        }

        return false
    }

    fun getSavedGroups(): List<WhitelistGroup> {
        return getSavedGroupsInternal()
    }

    private fun getSavedGroupsInternal(): List<WhitelistGroup> {
        val list = mutableListOf<WhitelistGroup>()

        // 1. Built-in "Calls Only"
        val dialerSet = mutableSetOf<String>()
        getDefaultDialerPackage()?.let { dialerSet.add(it) }
        list.add(WhitelistGroup("Calls Only", dialerSet, isCustom = false))

        // 2. Built-in "Work Essentials"
        val workSet = getWorkEssentialsPackageSet()
        list.add(WhitelistGroup("Work Essentials", workSet, isCustom = false))

        // 3. User Custom Groups
        val rawJson = prefs.getString(KEY_SAVED_GROUPS, null)
        if (!rawJson.isNullOrEmpty()) {
            try {
                val jsonArray = JSONArray(rawJson)
                for (i in 0 until jsonArray.length()) {
                    val obj = jsonArray.getJSONObject(i)
                    val name = obj.getString("name")
                    val pkgsArray = obj.getJSONArray("packages")
                    val pkgs = mutableSetOf<String>()
                    for (j in 0 until pkgsArray.length()) {
                        pkgs.add(pkgsArray.getString(j))
                    }
                    list.add(WhitelistGroup(name, pkgs, isCustom = true))
                }
            } catch (e: Exception) {
                // Ignore parse errors
            }
        }
        return list
    }

    fun saveCustomGroup(name: String, packages: Set<String>) {
        val existing = getSavedGroupsInternal().filter { it.isCustom && it.name != name }.toMutableList()
        existing.add(WhitelistGroup(name, packages, isCustom = true))

        val jsonArray = JSONArray()
        for (g in existing) {
            val obj = JSONObject()
            obj.put("name", g.name)
            val pkgsArray = JSONArray()
            for (p in g.packages) {
                pkgsArray.put(p)
            }
            obj.put("packages", pkgsArray)
            jsonArray.put(obj)
        }
        prefs.edit().putString(KEY_SAVED_GROUPS, jsonArray.toString()).commit()
        _savedGroupsFlow.value = getSavedGroupsInternal()
    }

    fun deleteCustomGroup(name: String) {
        val existing = getSavedGroupsInternal().filter { it.isCustom && it.name != name }
        val jsonArray = JSONArray()
        for (g in existing) {
            val obj = JSONObject()
            obj.put("name", g.name)
            val pkgsArray = JSONArray()
            for (p in g.packages) {
                pkgsArray.put(p)
            }
            obj.put("packages", pkgsArray)
            jsonArray.put(obj)
        }
        prefs.edit().putString(KEY_SAVED_GROUPS, jsonArray.toString()).commit()
        _savedGroupsFlow.value = getSavedGroupsInternal()
    }

    fun isAdultFilterEnabled(): Boolean {
        return prefs.getBoolean(KEY_ADULT_FILTER_ENABLED, true)
    }

    fun setAdultFilterEnabled(enabled: Boolean): Boolean =
        updateLockedFilterBoolean(KEY_ADULT_FILTER_ENABLED, _adultFilterFlow, enabled)

    fun isBlockIncognitoEnabled(): Boolean {
        return prefs.getBoolean(KEY_BLOCK_INCOGNITO_ENABLED, true)
    }

    fun setBlockIncognitoEnabled(enabled: Boolean): Boolean =
        updateLockedFilterBoolean(KEY_BLOCK_INCOGNITO_ENABLED, _blockIncognitoFlow, enabled)

    private fun getWorkEssentialsPackageSet(): Set<String> {
        val knownWork = setOf(
            "com.whatsapp",
            "com.slack",
            "com.microsoft.teams",
            "com.microsoft.office.outlook",
            "notion.id",
            "com.google.android.gm",
            "com.google.android.calendar",
            "com.google.android.apps.docs",
            "com.google.android.apps.tasks",
            "com.sec.android.app.popupcalculator",
            "com.sec.android.app.notes",
            "com.samsung.android.app.notes",
            "com.google.android.keep"
        )
        val result = mutableSetOf<String>()
        getDefaultDialerPackage()?.let { result.add(it) }
        val pm = context?.packageManager ?: return result
        for (pkg in knownWork) {
            try {
                pm.getPackageInfo(pkg, 0)
                result.add(pkg)
            } catch (e: Exception) {
                // Not installed
            }
        }
        return result
    }

    fun getDefaultDialerPackage(): String? {
        val ctx = context ?: return null
        return try {
            val telecom = ctx.getSystemService(Context.TELECOM_SERVICE) as? TelecomManager
            telecom?.defaultDialerPackage
        } catch (e: Exception) {
            null
        }
    }

    private fun getDefaultAllowedPackages(): Set<String> {
        val defaults = mutableSetOf<String>()
        getDefaultDialerPackage()?.let { defaults.add(it) }
        return defaults
    }

    // -------------------------------------------------------------
    // HOLIDAY MODE (Conscious Leisure on Weekends / Days Off)
    // -------------------------------------------------------------

    fun isHolidayMasterEnabled(): Boolean {
        return prefs.getBoolean(KEY_HOLIDAY_MASTER_ENABLED, false)
    }

    fun setHolidayMasterEnabled(enabled: Boolean) {
        val wasEnabled = isHolidayMasterEnabled()
        val editor = prefs.edit().putBoolean(KEY_HOLIDAY_MASTER_ENABLED, enabled)
        if (enabled && !wasEnabled) {
            // Same-day activation cannot turn today into an instant holiday; schedule takes effect tomorrow+
            editor.putString(KEY_HOLIDAY_SCHED_EFFECTIVE_FROM, getTomorrowDateString())
        }
        editor.commit()
        refreshHolidayState()
    }

    fun isHolidayAutoScheduleEnabled(): Boolean {
        return prefs.getBoolean(KEY_HOLIDAY_AUTO_SCHEDULE, false)
    }

    fun setHolidayAutoScheduleEnabled(enabled: Boolean) {
        val wasEnabled = isHolidayAutoScheduleEnabled()
        val editor = prefs.edit().putBoolean(KEY_HOLIDAY_AUTO_SCHEDULE, enabled)
        if (enabled && !wasEnabled) {
            editor.putString(KEY_HOLIDAY_SCHED_EFFECTIVE_FROM, getTomorrowDateString())
        }
        editor.commit()
        refreshHolidayState()
    }

    fun getPlannedHolidayDates(): Set<String> {
        val today = getTodayDateString()
        val raw = prefs.getStringSet(KEY_HOLIDAY_PLANNED_DATES, emptySet()) ?: emptySet()
        return raw.filter { it >= today }.toSet()
    }

    /**
     * Enforces the 1-day-ahead rule: only dates strictly after today (tomorrow+) may be planned
     * as Holidays, preventing same-day impulsive Holiday activation.
     */
    fun scheduleHolidayDate(dateStr: String): Boolean {
        val clean = dateStr.trim()
        val today = getTodayDateString()
        if (clean <= today) return false
        val updated = getPlannedHolidayDates().toMutableSet().apply { add(clean) }
        prefs.edit().putStringSet(KEY_HOLIDAY_PLANNED_DATES, HashSet(updated)).commit()
        refreshHolidayState()
        return true
    }

    fun unscheduleHolidayDate(dateStr: String): Boolean {
        val clean = dateStr.trim()
        val today = getTodayDateString()
        if (clean <= today) return false
        val updated = getPlannedHolidayDates().toMutableSet().apply { remove(clean) }
        prefs.edit().putStringSet(KEY_HOLIDAY_PLANNED_DATES, HashSet(updated)).commit()
        refreshHolidayState()
        return true
    }

    fun isHolidayPlannedForTomorrow(): Boolean = getPlannedHolidayDates().contains(getTomorrowDateString())

    fun isHolidayToday(): Boolean {
        // If Travel Mode or Ultra Focus is active, Holiday Mode is suspended
        if (isTravelModeActive() || isUltraFocusActive()) return false

        // If master switch is OFF, Holiday Mode NEVER runs!
        if (!isHolidayMasterEnabled()) return false

        val today = getTodayDateString()
        if (getPlannedHolidayDates().contains(today)) return true

        // Auto schedule runs only from the effective date onward (changes made today take effect tomorrow+)
        if (isHolidayAutoScheduleEnabled()) {
            val effectiveFrom = prefs.getString(KEY_HOLIDAY_SCHED_EFFECTIVE_FROM, "").orEmpty()
            if (effectiveFrom.isEmpty() || today >= effectiveFrom) {
                val cal = java.util.Calendar.getInstance().apply { timeInMillis = clock() }
                val dayOfWeek = cal.get(java.util.Calendar.DAY_OF_WEEK)
                return getHolidayScheduledDays().contains(dayOfWeek)
            }
        }

        return false
    }

    /** Plans or unplans tomorrow as a Holiday (cannot force today to become a holiday on impulse). */
    fun setHolidayManualEnabled(enabled: Boolean) {
        val tomorrow = getTomorrowDateString()
        if (enabled) {
            scheduleHolidayDate(tomorrow)
        } else {
            unscheduleHolidayDate(tomorrow)
        }
    }

    fun isHolidaySnoozed(): Boolean {
        val snoozeEnd = prefs.getLong(KEY_HOLIDAY_SNOOZE_END_TIME, 0L)
        return clock() < snoozeEnd
    }

    fun snoozeHolidayReminder(minutes: Int = 30) {
        val snoozeEnd = clock() + (minutes * 60 * 1000L)
        prefs.edit().putLong(KEY_HOLIDAY_SNOOZE_END_TIME, snoozeEnd).commit()
        refreshHolidayState()
    }

    fun clearHolidaySnooze() {
        prefs.edit().remove(KEY_HOLIDAY_SNOOZE_END_TIME).commit()
        refreshHolidayState()
    }

    fun getHolidayScheduledDays(): Set<Int> {
        val defaultDays = setOf(
            java.util.Calendar.SUNDAY.toString(),
            java.util.Calendar.SATURDAY.toString()
        )
        val set = prefs.getStringSet(KEY_HOLIDAY_SCHEDULED_DAYS, defaultDays) ?: defaultDays
        return set.mapNotNull { it.toIntOrNull() }.toSet()
    }

    fun setHolidayScheduledDays(days: Set<Int>) {
        val strSet = days.map { it.toString() }.toSet()
        prefs.edit().putStringSet(KEY_HOLIDAY_SCHEDULED_DAYS, strSet).commit()
        refreshHolidayState()
    }

    fun toggleHolidayScheduledDay(day: Int) {
        val current = getHolidayScheduledDays().toMutableSet()
        val cal = java.util.Calendar.getInstance().apply { timeInMillis = clock() }
        val todayDow = cal.get(java.util.Calendar.DAY_OF_WEEK)
        val editor = prefs.edit()
        if (current.contains(day)) {
            current.remove(day)
        } else {
            current.add(day)
            if (day == todayDow) {
                editor.putString(KEY_HOLIDAY_SCHED_EFFECTIVE_FROM, getTomorrowDateString())
            }
        }
        editor.putStringSet(KEY_HOLIDAY_SCHEDULED_DAYS, current.map { it.toString() }.toSet()).commit()
        refreshHolidayState()
    }

    fun getHolidayLimitType(): String {
        return prefs.getString(KEY_HOLIDAY_LIMIT_TYPE, LIMIT_TYPE_REELS) ?: LIMIT_TYPE_REELS
    }

    fun setHolidayLimitType(type: String) {
        prefs.edit().putString(KEY_HOLIDAY_LIMIT_TYPE, type).commit()
        refreshHolidayState()
    }

    fun getHolidayBaseLimitValue(): Int {
        val isReels = getHolidayLimitType() == LIMIT_TYPE_REELS
        val key = if (isReels) KEY_HOLIDAY_REELS_LIMIT_VALUE else KEY_HOLIDAY_MINUTES_LIMIT_VALUE
        val defaultVal = if (isReels) 100 else 20
        return prefs.getInt(key, defaultVal)
    }

    fun getHolidayLimitValue(): Int {
        val type = getHolidayLimitType()
        return getHolidayBaseLimitValue() + getDailyHolidayExtension(type)
    }

    fun setHolidayLimitValue(value: Int) {
        val isReels = getHolidayLimitType() == LIMIT_TYPE_REELS
        val key = if (isReels) KEY_HOLIDAY_REELS_LIMIT_VALUE else KEY_HOLIDAY_MINUTES_LIMIT_VALUE
        prefs.edit().putInt(key, value).commit()
        refreshHolidayState()
    }

    fun getHolidayReelsScrolled(): Int {
        checkAndResetDailyHolidayCounters()
        return prefs.getInt(KEY_HOLIDAY_REELS_COUNT, 0)
    }

    fun incrementHolidayReelsScrolled() {
        checkAndResetDailyHolidayCounters()
        val current = prefs.getInt(KEY_HOLIDAY_REELS_COUNT, 0)
        prefs.edit().putInt(KEY_HOLIDAY_REELS_COUNT, current + 1).commit()
        recordReelsToDiary(1)
        refreshHolidayState()
    }

    fun getHolidayMinutesUsed(): Int {
        checkAndResetDailyHolidayCounters()
        return prefs.getInt(KEY_HOLIDAY_MINUTES_COUNT, 0)
    }

    fun addHolidayMinutesUsed(minutes: Int = 1) {
        checkAndResetDailyHolidayCounters()
        val current = prefs.getInt(KEY_HOLIDAY_MINUTES_COUNT, 0)
        prefs.edit().putInt(KEY_HOLIDAY_MINUTES_COUNT, current + minutes).commit()
        refreshHolidayState()
    }

    private fun getDailyHolidayExtension(limitType: String = getHolidayLimitType()): Int {
        checkAndResetDailyHolidayCounters()
        val key = if (limitType == LIMIT_TYPE_REELS) {
            KEY_HOLIDAY_REELS_EXTENSION
        } else {
            KEY_HOLIDAY_MINUTES_EXTENSION
        }
        return prefs.getInt(key, 0)
    }

    fun grantHolidayExtension(amount: Int) {
        checkAndResetDailyHolidayCounters()
        val key = if (getHolidayLimitType() == LIMIT_TYPE_REELS) {
            KEY_HOLIDAY_REELS_EXTENSION
        } else {
            KEY_HOLIDAY_MINUTES_EXTENSION
        }
        val current = prefs.getInt(key, 0)
        prefs.edit().putInt(key, current + amount).commit()
        snoozeHolidayReminder(30)
        refreshHolidayState()
    }

    fun resetHolidayCounters() {
        prefs.edit()
            .putInt(KEY_HOLIDAY_REELS_COUNT, 0)
            .putInt(KEY_HOLIDAY_MINUTES_COUNT, 0)
            .putInt(KEY_HOLIDAY_REELS_EXTENSION, 0)
            .putInt(KEY_HOLIDAY_MINUTES_EXTENSION, 0)
            .remove(KEY_HOLIDAY_SNOOZE_END_TIME)
            .commit()
        refreshHolidayState()
    }

    fun isHolidayLimitReached(): Boolean {
        if (!isHolidayToday()) return false
        if (isHolidaySnoozed()) return false
        val limit = getHolidayLimitValue()
        return if (getHolidayLimitType() == LIMIT_TYPE_REELS) {
            getHolidayReelsScrolled() >= limit
        } else {
            getHolidayMinutesUsed() >= limit
        }
    }

    private fun checkAndResetDailyHolidayCounters() {
        val today = getTodayDateString()
        val savedDate = prefs.getString(KEY_HOLIDAY_DATE, "")
        if (savedDate != today) {
            prefs.edit()
                .putString(KEY_HOLIDAY_DATE, today)
                .putInt(KEY_HOLIDAY_REELS_COUNT, 0)
                .putInt(KEY_HOLIDAY_MINUTES_COUNT, 0)
                .putInt(KEY_HOLIDAY_REELS_EXTENSION, 0)
                .putInt(KEY_HOLIDAY_MINUTES_EXTENSION, 0)
                .remove(KEY_HOLIDAY_SNOOZE_END_TIME)
                .commit()
        }
    }

    fun refreshHolidayState() {
        _holidayStateFlow.value = getHolidayStateInternal()
    }

    private fun getHolidayStateInternal(): HolidayState {
        checkAndResetDailyHolidayCounters()
        val master = isHolidayMasterEnabled()
        val active = isHolidayToday()
        val manual = isHolidayPlannedForTomorrow()
        val autoSched = isHolidayAutoScheduleEnabled()
        val days = getHolidayScheduledDays()
        val plannedDates = getPlannedHolidayDates()
        val tomorrow = getTomorrowDateString()
        val effectiveFrom = prefs.getString(KEY_HOLIDAY_SCHED_EFFECTIVE_FROM, "").orEmpty()
        val type = getHolidayLimitType()
        val baseLimit = getHolidayBaseLimitValue()
        val limit = baseLimit + getDailyHolidayExtension(type)
        val reels = prefs.getInt(KEY_HOLIDAY_REELS_COUNT, 0)
        val minutes = prefs.getInt(KEY_HOLIDAY_MINUTES_COUNT, 0)
        val snoozed = isHolidaySnoozed()
        val reached = if (type == LIMIT_TYPE_REELS) reels >= limit else minutes >= limit
        return HolidayState(
            isMasterEnabled = master,
            isHolidayActiveToday = active,
            isManualHolidayEnabled = manual,
            isAutoScheduleEnabled = autoSched,
            scheduledDays = days,
            plannedHolidayDates = plannedDates,
            tomorrowDate = tomorrow,
            scheduledEffectiveFromDate = effectiveFrom,
            limitType = type,
            baseLimitValue = baseLimit,
            limitValue = limit,
            reelsScrolledToday = reels,
            minutesUsedToday = minutes,
            isLimitReached = reached && active && !snoozed,
            isSnoozed = snoozed
        )
    }

    fun refreshState() {
        _sessionState.value = getCurrentState()
        refreshHolidayState()
        refreshTravelState()
        refreshUltraFocusState()
        refreshHomePinnedState()
        _blockedNotificationsFlow.value = getBlockedNotifications()
        _appDailyCapsFlow.value = getAppDailyCaps()
        _appTodayUsageFlow.value = getAppTodayUsageMap()
        _shieldDiagnosticsFlow.value = getShieldDiagnostics()
    }

    private fun getCurrentState(): SessionState {
        val active = isSessionActive()
        val remaining = getRemainingMillis()
        val duration = prefs.getInt(KEY_DURATION_MINUTES, 25)
        val strict = prefs.getBoolean(KEY_STRICT_MODE, true)
        val allowedCount = getAllowedPackages().size
        val isPassActive = isEmergencyPassActive()
        val passRemaining = getEmergencyPassRemainingMillis()
        val passesLeft = getRemainingEmergencyPasses()
        return SessionState(
            isActive = active,
            remainingMillis = remaining,
            totalDurationMinutes = duration,
            isStrictMode = strict,
            allowedAppsCount = allowedCount,
            isEmergencyPassActive = isPassActive,
            emergencyPassRemainingMillis = passRemaining,
            remainingPassesToday = passesLeft
        )
    }

    // -------------------------------------------------------------
    // TRAVEL MODE (Conscious Leisure Window for Flights & Transit)
    // -------------------------------------------------------------
    fun isTravelModeActive(): Boolean {
        val endTime = prefs.getLong(KEY_TRAVEL_END_TIME, 0L)
        val now = clock()
        if (now >= endTime) {
            if (endTime != 0L) {
                prefs.edit().remove(KEY_TRAVEL_END_TIME).commit()
            }
            return false
        }
        return true
    }

    fun getTravelRemainingMillis(): Long {
        val endTime = prefs.getLong(KEY_TRAVEL_END_TIME, 0L)
        val diff = endTime - clock()
        return if (diff > 0) diff else 0L
    }

    fun activateTravelMode(durationHours: Int = 2, destinationNote: String = ""): Boolean {
        // Anti-bypass: Never allow activating Travel Mode during Strict Focus OR Ultra Focus!
        if ((isSessionActive() && isStrictMode()) || isUltraFocusActive()) {
            return false
        }
        return activateTravelWindowInternal(durationHours * 60 * 60 * 1000L, durationHours, destinationNote)
    }

    fun activateTravelModeMinutes(durationMinutes: Int = 30, destinationNote: String = ""): Boolean {
        // Anti-bypass: Never allow activating Travel Mode during Strict Focus OR Ultra Focus!
        if ((isSessionActive() && isStrictMode()) || isUltraFocusActive()) {
            return false
        }
        return activateTravelWindowInternal(durationMinutes * 60 * 1000L, 0, destinationNote)
    }

    private fun activateTravelWindowInternal(
        durationMillis: Long,
        durationHoursMeta: Int,
        destinationNote: String = ""
    ): Boolean {
        val now = clock()
        val endTime = now + durationMillis
        prefs.edit()
            .putLong(KEY_TRAVEL_END_TIME, endTime)
            .putInt(KEY_TRAVEL_DURATION_HOURS, durationHoursMeta)
            .putString(KEY_TRAVEL_NOTE, destinationNote.trim().take(60))
            .commit()
        refreshTravelState()
        refreshUltraFocusState()
        return true
    }

    fun endTravelMode() {
        prefs.edit().remove(KEY_TRAVEL_END_TIME).remove(KEY_TRAVEL_NOTE).commit()
        refreshTravelState()
        refreshUltraFocusState()
    }

    private fun ensureTravelCountersToday() {
        val today = getTodayDateString()
        val savedDate = prefs.getString(KEY_TRAVEL_USAGE_DATE, "")
        if (savedDate != today) {
            prefs.edit()
                .putString(KEY_TRAVEL_USAGE_DATE, today)
                .putInt(KEY_TRAVEL_REELS_COUNT, 0)
                .putInt(KEY_TRAVEL_SCREEN_MINUTES, 0)
                .commit()
        }
    }

    fun incrementTravelReelsScrolled() {
        ensureTravelCountersToday()
        val current = prefs.getInt(KEY_TRAVEL_REELS_COUNT, 0)
        prefs.edit().putInt(KEY_TRAVEL_REELS_COUNT, current + 1).commit()
        recordReelsToDiary(1)
    }

    fun getTravelReelsScrolled(): Int {
        ensureTravelCountersToday()
        return prefs.getInt(KEY_TRAVEL_REELS_COUNT, 0)
    }

    fun addTravelScreenMinutesUsed(minutes: Int = 1) {
        if (minutes <= 0) return
        ensureTravelCountersToday()
        val current = prefs.getInt(KEY_TRAVEL_SCREEN_MINUTES, 0)
        prefs.edit().putInt(KEY_TRAVEL_SCREEN_MINUTES, current + minutes).commit()
    }

    fun getTravelScreenMinutesUsed(): Int {
        ensureTravelCountersToday()
        return prefs.getInt(KEY_TRAVEL_SCREEN_MINUTES, 0)
    }

    private fun ensureLongVideoCountersToday() {
        val today = getTodayDateString()
        val savedDate = prefs.getString(KEY_LONG_VIDEO_MINUTES_DATE, "")
        if (savedDate != today) {
            prefs.edit()
                .putString(KEY_LONG_VIDEO_MINUTES_DATE, today)
                .putInt(KEY_LONG_VIDEO_MINUTES_COUNT, 0)
                .commit()
        }
    }

    fun addLongVideoMinutesUsed(minutes: Int = 1) {
        if (minutes <= 0) return
        ensureLongVideoCountersToday()
        val current = prefs.getInt(KEY_LONG_VIDEO_MINUTES_COUNT, 0)
        prefs.edit().putInt(KEY_LONG_VIDEO_MINUTES_COUNT, current + minutes).commit()
    }

    fun getLongVideoMinutesToday(): Int {
        ensureLongVideoCountersToday()
        return prefs.getInt(KEY_LONG_VIDEO_MINUTES_COUNT, 0)
    }

    /** Travel Mode has no interrupting limits; it only tracks counts passively for personal awareness. */
    fun isTravelLifeReminderDue(): Boolean = false

    fun getActiveReelsOverlayCount(): Int {
        return when {
            isHolidayToday() -> getHolidayReelsScrolled()
            isTravelModeActive() -> getTravelReelsScrolled()
            else -> getTodayReelsWatched()
        }
    }

    fun refreshTravelState() {
        _travelStateFlow.value = getTravelStateInternal()
    }

    private fun getTravelStateInternal(): TravelState {
        val active = isTravelModeActive()
        val remaining = getTravelRemainingMillis()
        val hours = prefs.getInt(KEY_TRAVEL_DURATION_HOURS, 2)
        val note = if (active) prefs.getString(KEY_TRAVEL_NOTE, "").orEmpty() else ""
        return TravelState(
            isTravelActive = active,
            remainingMillis = remaining,
            durationHours = hours,
            destinationNote = note
        )
    }

    // -------------------------------------------------------------
    // ULTRA FOCUS MODE (Cold Turkey Whitelist Lockdown)
    // -------------------------------------------------------------
    fun isUltraFocusActive(): Boolean {
        if (!prefs.getBoolean(KEY_ULTRA_FOCUS_ENABLED, false)) return false
        val startTime = prefs.getLong(KEY_ULTRA_FOCUS_START_TIME, 0L)
        if (startTime > 0L) {
            val durationHours = getUltraFocusDurationHours()
            val endTime = startTime + durationHours * 60L * 60L * 1000L
            if (clock() >= endTime) {
                syncUltraFocusCreditsUpTo(endTime)
                prefs.edit()
                    .putBoolean(KEY_ULTRA_FOCUS_ENABLED, false)
                    .putLong(KEY_ULTRA_FOCUS_START_TIME, 0L)
                    .putLong(KEY_ULTRA_CREDIT_LAST_TIME, 0L)
                    .remove(KEY_ULTRA_TRANSIT_END_TIME)
                    .commit()
                _ultraFocusStateFlow.value = UltraFocusState(
                    isEnabled = false,
                    durationHours = durationHours,
                    canQuitNormally = true,
                    hasUsedEmergency30mToday = hasUsedEmergency30mToday()
                )
                notifyWidgets()
                return false
            }
        }
        return true
    }

    fun startUltraFocusNow(durationHours: Int = 24) {
        val now = clock()
        val committedHours = durationHours.coerceIn(1, 72)
        prefs.edit()
            .putBoolean(KEY_ULTRA_FOCUS_ENABLED, true)
            .putLong(KEY_ULTRA_FOCUS_START_TIME, now)
            .putInt(KEY_ULTRA_FOCUS_DURATION_HOURS, committedHours)
            .putLong(KEY_ULTRA_CREDIT_LAST_TIME, now)
            .commit()
        refreshUltraFocusState()
    }

    fun hasUsedEmergency30mToday(): Boolean {
        val today = getTodayDateString()
        val saved = prefs.getString(KEY_ULTRA_FOCUS_EMERGENCY_DATE, "")
        return saved == today
    }

    fun activateEmergency30mUsage(): Boolean {
        if (!isUltraFocusActive() ||
            hasUsedEmergency30mToday() ||
            isTravelModeActive() ||
            (isSessionActive() && isStrictMode())
        ) {
            return false
        }
        val started = activateTravelWindowInternal(30 * 60 * 1000L, 0)
        if (started) {
            val today = getTodayDateString()
            prefs.edit().putString(KEY_ULTRA_FOCUS_EMERGENCY_DATE, today).commit()
            refreshUltraFocusState()
        }
        return started
    }

    /**
     * Cold Turkey Transit Lifeline:
     * When user must travel unexpectedly during Cold Turkey, temporarily permits navigation,
     * ride-hailing, rail/air transit, weather & NFC/UPI payment tools WITHOUT unblocking social/video/browsers!
     */
    fun activateUltraFocusTransitMode(durationMinutes: Int = 120): Boolean {
        if (!isUltraFocusActive()) return false
        val endTime = clock() + (durationMinutes * 60 * 1000L)
        prefs.edit().putLong(KEY_ULTRA_TRANSIT_END_TIME, endTime).commit()
        refreshUltraFocusState()
        return true
    }

    fun endUltraFocusTransitMode() {
        prefs.edit().remove(KEY_ULTRA_TRANSIT_END_TIME).commit()
        refreshUltraFocusState()
    }

    fun isUltraFocusTransitActive(): Boolean {
        if (!isUltraFocusActive()) return false
        val endTime = prefs.getLong(KEY_ULTRA_TRANSIT_END_TIME, 0L)
        val now = clock()
        if (now >= endTime) {
            if (endTime != 0L) {
                prefs.edit().remove(KEY_ULTRA_TRANSIT_END_TIME).commit()
            }
            return false
        }
        return true
    }

    fun getUltraFocusTransitRemainingMillis(): Long {
        if (!isUltraFocusTransitActive()) return 0L
        val diff = prefs.getLong(KEY_ULTRA_TRANSIT_END_TIME, 0L) - clock()
        return if (diff > 0L) diff else 0L
    }

    fun getUltraFocusDurationHours(): Int {
        return prefs.getInt(KEY_ULTRA_FOCUS_DURATION_HOURS, 24)
    }

    fun getUltraFocus24hRemainingMillis(now: Long = clock()): Long {
        if (!isUltraFocusActive()) return 0L
        val startTime = prefs.getLong(KEY_ULTRA_FOCUS_START_TIME, 0L)
        if (startTime == 0L) return 0L
        val elapsed = now - startTime
        val lockDuration = getUltraFocusDurationHours() * 60L * 60L * 1000L
        val remaining = lockDuration - elapsed
        return if (remaining > 0L) remaining else 0L
    }

    fun canQuitUltraFocusNormally(): Boolean {
        if (!isUltraFocusActive()) return true
        return getUltraFocus24hRemainingMillis() == 0L
    }

    fun canQuitNormally(): Boolean = canQuitUltraFocusNormally()

    fun setUltraFocusEnabled(enabled: Boolean): Boolean {
        if (!enabled) {
            if (!canQuitNormally()) {
                return false
            }
            syncUltraFocusCredits()
            prefs.edit()
                .putBoolean(KEY_ULTRA_FOCUS_ENABLED, false)
                .putLong(KEY_ULTRA_FOCUS_START_TIME, 0L)
                .putLong(KEY_ULTRA_CREDIT_LAST_TIME, 0L)
                .remove(KEY_ULTRA_TRANSIT_END_TIME)
                .commit()
        } else {
            startUltraFocusNow()
        }
        refreshUltraFocusState()
        return true
    }

    private fun syncUltraFocusCredits() {
        if (!isUltraFocusActive()) return
        syncUltraFocusCreditsUpTo(clock())
    }

    private fun syncUltraFocusCreditsUpTo(limitTime: Long) {
        val effectiveNow = minOf(clock(), limitTime)
        val last = prefs.getLong(KEY_ULTRA_CREDIT_LAST_TIME, 0L)
        val start = prefs.getLong(KEY_ULTRA_FOCUS_START_TIME, 0L)
        val base = if (last > 0L) last else start
        if (base <= 0L) return

        val elapsedMillis = (effectiveNow - base).coerceAtLeast(0L)
        val elapsedMins = (elapsedMillis / 60_000L).toInt()
        if (elapsedMins > 0) {
            val remainderMillis = elapsedMillis % 60_000L
            prefs.edit().putLong(KEY_ULTRA_CREDIT_LAST_TIME, effectiveNow - remainderMillis).commit()
            if (!isTravelModeActive()) {
                addFocusedMinutesToDiary(elapsedMins, isColdTurkey = true)
            }
        }
    }

    fun refreshUltraFocusState() {
        syncUltraFocusCredits()
        _ultraFocusStateFlow.value = getUltraFocusStateInternal()
    }

    private fun getUltraFocusStateInternal(): UltraFocusState {
        val enabled = isUltraFocusActive()
        val startTime = prefs.getLong(KEY_ULTRA_FOCUS_START_TIME, 0L)
        val durationHrs = getUltraFocusDurationHours()
        val canQuit = canQuitNormally()
        val remaining24h = getUltraFocus24hRemainingMillis()
        val isTravelActive = isTravelModeActive()
        val travelRemaining = getTravelRemainingMillis()
        val usedEmergency = hasUsedEmergency30mToday()
        val isTransitActive = isUltraFocusTransitActive()
        val transitRemaining = getUltraFocusTransitRemainingMillis()

        return UltraFocusState(
            isEnabled = enabled,
            startTime = startTime,
            durationHours = durationHrs,
            canQuitNormally = canQuit,
            remainingUntil24hMillis = remaining24h,
            isEmergency30mActive = isTravelActive && enabled,
            emergency30mRemainingMillis = if (enabled) travelRemaining else 0L,
            hasUsedEmergency30mToday = usedEmergency,
            isTransitPassActive = isTransitActive,
            transitPassRemainingMillis = transitRemaining
        )
    }

    // -------------------------------------------------------------
    // DAILY SCREEN BUDGET, COACH ADVISOR & FOCUS STREAK DIARY
    // -------------------------------------------------------------
    fun getDailyScreenGoalMinutes(): Int {
        return prefs.getInt(KEY_DAILY_SCREEN_GOAL_MINUTES, 60)
    }

    fun setDailyScreenGoalMinutes(minutes: Int) {
        val clamped = minutes.coerceIn(15, 240)
        prefs.edit().putInt(KEY_DAILY_SCREEN_GOAL_MINUTES, clamped).commit()
        _dailyScreenGoalFlow.value = clamped
    }

    fun getDailyReelsGoalCount(): Int {
        return prefs.getInt(KEY_DAILY_REELS_GOAL_COUNT, DEFAULT_DAILY_REELS_GOAL).coerceIn(5, 100)
    }

    fun setDailyReelsGoalCount(count: Int) {
        val clamped = count.coerceIn(5, 100)
        prefs.edit().putInt(KEY_DAILY_REELS_GOAL_COUNT, clamped).commit()
        _dailyReelsGoalFlow.value = clamped
    }

    fun isReelsOverlayEnabled(): Boolean {
        return prefs.getBoolean(KEY_REELS_OVERLAY_ENABLED, true)
    }

    fun setReelsOverlayEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_REELS_OVERLAY_ENABLED, enabled).commit()
        _reelsOverlayEnabledFlow.value = enabled
    }

    fun isDailyGoalReminderEnabled(): Boolean {
        return prefs.getBoolean(KEY_DAILY_GOAL_REMINDER_ENABLED, true)
    }

    fun setDailyGoalReminderEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_DAILY_GOAL_REMINDER_ENABLED, enabled).commit()
        _dailyGoalReminderFlow.value = enabled
    }

    fun isHomePinnedCustomized(): Boolean {
        return prefs.getBoolean(KEY_HOME_PINNED_CUSTOMIZED, getHomePinnedPackages().isNotEmpty())
    }

    fun getHomePinnedPackages(): Set<String> {
        return prefs.getStringSet(KEY_HOME_PINNED_PACKAGES, emptySet())?.toSet() ?: emptySet()
    }

    /** Returns pinned launcher packages in the user's preferred display order. */
    fun getHomePinnedOrder(): List<String> {
        val pinnedSet = getHomePinnedPackages()
        if (pinnedSet.isEmpty()) return emptyList()
        val rawOrder = prefs.getString(KEY_HOME_PINNED_ORDER, "").orEmpty()
        val ordered = if (rawOrder.isBlank()) {
            emptyList()
        } else {
            rawOrder.lineSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() && pinnedSet.contains(it) }
                .distinct()
                .toList()
        }
        val missing = pinnedSet.filterNot { ordered.contains(it) }.sorted()
        return ordered + missing
    }

    fun setHomePinnedPackages(orderedPackages: List<String>) {
        val cleaned = orderedPackages.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        val pkgSet = cleaned.toSet()
        prefs.edit()
            .putStringSet(KEY_HOME_PINNED_PACKAGES, HashSet(pkgSet))
            .putString(KEY_HOME_PINNED_ORDER, cleaned.joinToString("\n"))
            .putBoolean(KEY_HOME_PINNED_CUSTOMIZED, true)
            .commit()
        _homePinnedPackagesFlow.value = pkgSet
        _homePinnedOrderFlow.value = cleaned
        _homePinnedCustomizedFlow.value = true
    }

    fun toggleHomePinnedPackage(
        packageName: String,
        initialFallbackPackages: List<String> = emptyList()
    ): Boolean {
        val base = if (!isHomePinnedCustomized() && initialFallbackPackages.isNotEmpty()) {
            initialFallbackPackages.toMutableList()
        } else {
            getHomePinnedOrder().toMutableList()
        }
        val nowPinned = if (base.contains(packageName)) {
            base.removeAll { it == packageName }
            false
        } else {
            base.add(packageName)
            true
        }
        setHomePinnedPackages(base)
        return nowPinned
    }

    fun resetHomePinnedToAuto() {
        prefs.edit()
            .remove(KEY_HOME_PINNED_PACKAGES)
            .remove(KEY_HOME_PINNED_ORDER)
            .putBoolean(KEY_HOME_PINNED_CUSTOMIZED, false)
            .commit()
        refreshHomePinnedState()
    }

    private fun refreshHomePinnedState() {
        _homePinnedPackagesFlow.value = getHomePinnedPackages()
        _homePinnedOrderFlow.value = getHomePinnedOrder()
        _homePinnedCustomizedFlow.value = isHomePinnedCustomized()
    }

    // -------------------------------------------------------------
    // MINIMALIST LAUNCHER WALLPAPER (Opt-in Photo + Readability Scrim)
    // -------------------------------------------------------------

    fun getLauncherWallpaperState(): LauncherWallpaperState {
        return LauncherWallpaperState(
            isEnabled = prefs.getBoolean(KEY_LAUNCHER_WALLPAPER_ENABLED, false),
            dimPercent = prefs.getInt(KEY_LAUNCHER_WALLPAPER_DIM, DEFAULT_WALLPAPER_DIM_PERCENT)
                .coerceIn(0, MAX_WALLPAPER_DIM_PERCENT),
            version = prefs.getLong(KEY_LAUNCHER_WALLPAPER_VERSION, 0L)
        )
    }

    fun setLauncherWallpaperEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_LAUNCHER_WALLPAPER_ENABLED, enabled).commit()
        refreshLauncherWallpaperState()
    }

    fun setLauncherWallpaperDimPercent(percent: Int) {
        val clamped = percent.coerceIn(0, MAX_WALLPAPER_DIM_PERCENT)
        prefs.edit().putInt(KEY_LAUNCHER_WALLPAPER_DIM, clamped).commit()
        refreshLauncherWallpaperState()
    }

    fun markLauncherWallpaperUpdated(enabled: Boolean = true) {
        val prevVersion = prefs.getLong(KEY_LAUNCHER_WALLPAPER_VERSION, 0L)
        val nextVersion = maxOf(clock(), prevVersion + 1L)
        prefs.edit()
            .putBoolean(KEY_LAUNCHER_WALLPAPER_ENABLED, enabled)
            .putLong(KEY_LAUNCHER_WALLPAPER_VERSION, nextVersion)
            .commit()
        refreshLauncherWallpaperState()
    }

    fun clearLauncherWallpaper() {
        val prevVersion = prefs.getLong(KEY_LAUNCHER_WALLPAPER_VERSION, 0L)
        prefs.edit()
            .putBoolean(KEY_LAUNCHER_WALLPAPER_ENABLED, false)
            .putLong(KEY_LAUNCHER_WALLPAPER_VERSION, prevVersion + 1L)
            .commit()
        refreshLauncherWallpaperState()
    }

    private fun refreshLauncherWallpaperState() {
        _launcherWallpaperStateFlow.value = getLauncherWallpaperState()
    }

    // -------------------------------------------------------------
    // UPI / BANKING ACCESSIBILITY PAUSE STATE
    // -------------------------------------------------------------

    fun canPauseAccessibilityForBanking(): Boolean = !isSecurityLockActive()

    fun isAccessibilityPausedForBanking(): Boolean {
        return prefs.getBoolean(KEY_ACCESSIBILITY_PAUSED_BANKING, false)
    }

    /**
     * Marks whether the user temporarily paused the Accessibility Service for UPI/banking apps.
     * Refuses to enter paused state while Focus / Cold Turkey / Work-Sleep lock is active.
     */
    fun setAccessibilityPausedForBanking(paused: Boolean): Boolean {
        if (paused && !canPauseAccessibilityForBanking()) {
            return false
        }
        prefs.edit().putBoolean(KEY_ACCESSIBILITY_PAUSED_BANKING, paused).commit()
        _accessibilityPausedForBankingFlow.value = paused
        return true
    }

    fun isAutoPauseShieldForBankingEnabled(): Boolean {
        return prefs.getBoolean(KEY_AUTO_PAUSE_SHIELD_BANKING, true)
    }

    fun setAutoPauseShieldForBankingEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_AUTO_PAUSE_SHIELD_BANKING, enabled).commit()
        _autoPauseShieldBankingFlow.value = enabled
    }

    /**
     * Identifies UPI & Indian/global banking apps (BHIM, GPay, PhonePe, Paytm, bank portals)
     * that enforce strict NPCI Accessibility checks so the launcher can auto-pause before opening.
     */
    fun isBankingOrUpiPackage(packageName: String): Boolean {
        val lower = packageName.lowercase()
        return lower == "in.org.npci.upiapp" ||
            lower == "com.google.android.apps.nbu.paisa.user" ||
            lower == "com.phonepe.app" ||
            lower == "net.one97.paytm" ||
            lower == "com.dreamplug.androidapp" ||
            lower == "com.csam.icici.bank.imobile" ||
            lower == "com.sbi.lotusintouch" ||
            lower == "com.sbi.upi" ||
            lower == "com.snapwork.hdfc" ||
            lower == "com.axis.mobile" ||
            lower == "com.msf.kbank.mobile" ||
            lower == "com.bankofbaroda.mconnect" ||
            lower == "com.infrasofttech.centralbank" ||
            lower == "com.canarabank.mobility" ||
            lower == "com.upi.axispay" ||
            lower.contains("npci.upi") ||
            lower.contains("bhim") ||
            lower.contains(".yono") ||
            lower.contains("hdfcbank") ||
            lower.contains("icicibank") ||
            lower.contains("kotakbank") ||
            lower.contains("mobikwik") ||
            lower.contains("freecharge")
    }

    fun addScreenMinutesUsed(minutes: Int = 1, isDistracting: Boolean = false) {
        if (minutes <= 0) return
        val today = getTodayDateString()
        updateDiaryEntry(today) { existing ->
            existing.copy(
                screenMinutes = existing.screenMinutes + minutes,
                distractingMinutes = existing.distractingMinutes + if (isDistracting) minutes else 0
            )
        }
    }

    fun addFocusedMinutesToDiary(minutes: Int, isColdTurkey: Boolean = false) {
        if (minutes <= 0) return
        val today = getTodayDateString()
        updateDiaryEntry(today) { existing ->
            existing.copy(
                focusedMinutes = existing.focusedMinutes + minutes,
                coldTurkeyMinutes = existing.coldTurkeyMinutes + if (isColdTurkey) minutes else 0
            )
        }
    }

    private fun recordReelsToDiary(count: Int) {
        if (count <= 0) return
        val today = getTodayDateString()
        updateDiaryEntry(today) { existing ->
            existing.copy(reelsWatched = existing.reelsWatched + count)
        }
    }

    fun recordEverydayReelScrolled() {
        recordReelsToDiary(1)
    }

    fun saveDiaryNote(date: String = getTodayDateString(), note: String) {
        updateDiaryEntry(date) { existing ->
            existing.copy(note = note.trim())
        }
    }

    fun getTodayDiaryEntry(): DailyDiaryEntry {
        val today = getTodayDateString()
        return loadDiaryEntriesInternal().firstOrNull { it.date == today }
            ?: DailyDiaryEntry(date = today)
    }

    fun getTodayReelsWatched(): Int = getTodayDiaryEntry().reelsWatched

    fun isDailyScreenGoalExceeded(): Boolean {
        return getTodayDiaryEntry().screenMinutes >= getDailyScreenGoalMinutes()
    }

    fun isDailyReelsGoalExceeded(): Boolean {
        return getTodayReelsWatched() >= getDailyReelsGoalCount()
    }

    fun isDailyGoalCheckInDue(): Boolean {
        if (!isDailyGoalReminderEnabled()) return false
        if (shouldBlockApps() || isHolidayToday() || isTravelModeActive() || isHolidaySnoozed()) return false
        return isDailyScreenGoalExceeded()
    }

    fun isEverydayReelsCheckInDue(): Boolean {
        if (!isDailyGoalReminderEnabled()) return false
        if (shouldBlockApps() || isHolidayToday() || isTravelModeActive() || isHolidaySnoozed()) return false
        return isDailyReelsGoalExceeded()
    }

    fun getDiaryEntries(): List<DailyDiaryEntry> {
        syncSessionFocusCredit()
        syncUltraFocusCredits()
        return loadDiaryEntriesInternal()
    }

    fun getCurrentStreakDays(): Int {
        val map = loadDiaryEntriesInternal().associateBy { it.date }
        val sdf = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.getDefault())
        val cal = java.util.Calendar.getInstance().apply { timeInMillis = clock() }
        val todayStr = sdf.format(cal.time)
        val todayEntry = map[todayStr]
        val qualifyingToday = (todayEntry?.focusedMinutes ?: 0) >= 15 || isUltraFocusActive() || isSessionActive()

        var streak = 0
        if (!qualifyingToday) {
            cal.add(java.util.Calendar.DAY_OF_YEAR, -1)
        }
        for (i in 0 until 365) {
            val dateStr = sdf.format(cal.time)
            val entry = map[dateStr]
            val ok = (entry?.focusedMinutes ?: 0) >= 15 || (dateStr == todayStr && qualifyingToday)
            if (ok) {
                streak++
                cal.add(java.util.Calendar.DAY_OF_YEAR, -1)
            } else {
                break
            }
        }
        return streak
    }

    fun getTotalFocusedMinutes(): Int {
        return loadDiaryEntriesInternal().sumOf { it.focusedMinutes }
    }

    fun getDailyCoachAdvice(): CoachAdvice {
        val today = getTodayDiaryEntry()
        val goal = getDailyScreenGoalMinutes()
        val reelsGoal = getDailyReelsGoalCount()
        val used = today.screenMinutes
        val focused = today.focusedMinutes
        val reels = today.reelsWatched
        val streak = getCurrentStreakDays()

        val remainingBudget = (goal - used).coerceAtLeast(0)
        val everydayReelsExceeded = !isHolidayToday() && !isTravelModeActive() && reels >= reelsGoal
        val everydayReelsCaution = !isHolidayToday() && !isTravelModeActive() && reels >= (reelsGoal * 0.75f).toInt()
        return when {
            isUltraFocusActive() -> CoachAdvice(
                headline = "Cold Turkey locked in",
                detail = "Stay execution-first. ${focused}m focused today · ${streak}d streak.",
                level = AdviceLevel.GOOD,
                screenUsedMinutes = used,
                screenGoalMinutes = goal,
                focusedMinutes = focused,
                streakDays = streak,
                reelsWatched = reels,
                reelsGoal = reelsGoal
            )
            used >= goal -> CoachAdvice(
                headline = "Screen budget exceeded (${used}m / ${goal}m)",
                detail = "Keep daily phone time under ${goal}m. Lock in a Focus block or put the phone down.",
                level = AdviceLevel.LOCK_RECOMMENDED,
                screenUsedMinutes = used,
                screenGoalMinutes = goal,
                focusedMinutes = focused,
                streakDays = streak,
                reelsWatched = reels,
                reelsGoal = reelsGoal
            )
            everydayReelsExceeded -> CoachAdvice(
                headline = "Reels limit hit ($reels / $reelsGoal Reels)",
                detail = "Step out of short-form feeds or start a 25m Focus session to protect your day.",
                level = AdviceLevel.LOCK_RECOMMENDED,
                screenUsedMinutes = used,
                screenGoalMinutes = goal,
                focusedMinutes = focused,
                streakDays = streak,
                reelsWatched = reels,
                reelsGoal = reelsGoal
            )
            used >= (goal * 0.7f).toInt() || everydayReelsCaution -> CoachAdvice(
                headline = if (everydayReelsCaution) "$reels / $reelsGoal Reels today" else "${remainingBudget}m left under your ${goal}m cap",
                detail = "Stay below 1 hr on the screen and finish your top priority work.",
                level = AdviceLevel.CAUTION,
                screenUsedMinutes = used,
                screenGoalMinutes = goal,
                focusedMinutes = focused,
                streakDays = streak,
                reelsWatched = reels,
                reelsGoal = reelsGoal
            )
            focused == 0 -> CoachAdvice(
                headline = "Keep phone time under ${goal}m today",
                detail = "No deep work logged yet. Start a 25–45m Focus session before scrolling.",
                level = AdviceLevel.CAUTION,
                screenUsedMinutes = used,
                screenGoalMinutes = goal,
                focusedMinutes = focused,
                streakDays = streak,
                reelsWatched = reels,
                reelsGoal = reelsGoal
            )
            else -> CoachAdvice(
                headline = "On track · ${remainingBudget}m budget left",
                detail = "${focused}m focused today with only ${used}m screen use. Keep executing.",
                level = AdviceLevel.GOOD,
                screenUsedMinutes = used,
                screenGoalMinutes = goal,
                focusedMinutes = focused,
                streakDays = streak,
                reelsWatched = reels,
                reelsGoal = reelsGoal
            )
        }
    }

    private fun updateDiaryEntry(date: String, transform: (DailyDiaryEntry) -> DailyDiaryEntry) {
        val entries = loadDiaryEntriesInternal().associateBy { it.date }.toMutableMap()
        val current = entries[date] ?: DailyDiaryEntry(date = date)
        entries[date] = transform(current)
        val sorted = entries.values.sortedByDescending { it.date }.take(60)
        saveDiaryEntriesInternal(sorted)
    }

    private fun saveDiaryEntriesInternal(entries: List<DailyDiaryEntry>) {
        val encoded = entries.joinToString("\n") { e ->
            listOf(
                e.date,
                e.focusedMinutes.toString(),
                e.coldTurkeyMinutes.toString(),
                e.screenMinutes.toString(),
                e.distractingMinutes.toString(),
                e.reelsWatched.toString(),
                escapeField(e.note)
            ).joinToString("|")
        }
        prefs.edit().putString(KEY_DAILY_LOGS_DATA, encoded).commit()
        _diaryEntriesFlow.value = entries
        notifyWidgets()
    }

    private fun notifyWidgets() {
        val ctx = context ?: return
        try {
            com.getbacktowork.app.ui.widget.FocusWidgetProvider.refreshAllWidgets(ctx)
        } catch (_: Throwable) {
        }
    }

    private fun loadDiaryEntriesInternal(): List<DailyDiaryEntry> {
        val raw = prefs.getString(KEY_DAILY_LOGS_DATA, "").orEmpty()
        if (raw.isBlank()) return emptyList()
        return raw.lineSequence()
            .filter { it.isNotBlank() }
            .mapNotNull { line ->
                val parts = line.split("|")
                if (parts.size < 6) return@mapNotNull null
                DailyDiaryEntry(
                    date = parts[0],
                    focusedMinutes = parts[1].toIntOrNull() ?: 0,
                    coldTurkeyMinutes = parts[2].toIntOrNull() ?: 0,
                    screenMinutes = parts[3].toIntOrNull() ?: 0,
                    distractingMinutes = parts[4].toIntOrNull() ?: 0,
                    reelsWatched = parts[5].toIntOrNull() ?: 0,
                    note = if (parts.size > 6) unescapeField(parts[6]) else ""
                )
            }
            .sortedByDescending { it.date }
            .toList()
    }

    private fun escapeField(value: String): String {
        return value.replace("\\", "\\\\")
            .replace("|", "\\p")
            .replace("\n", "\\n")
            .replace("\r", "")
    }

    private fun unescapeField(value: String): String {
        val sb = StringBuilder()
        var i = 0
        while (i < value.length) {
            val ch = value[i]
            if (ch == '\\' && i + 1 < value.length) {
                when (value[i + 1]) {
                    '\\' -> { sb.append('\\'); i += 2 }
                    'p' -> { sb.append('|'); i += 2 }
                    'n' -> { sb.append('\n'); i += 2 }
                    else -> { sb.append(ch); i++ }
                }
            } else {
                sb.append(ch)
                i++
            }
        }
        return sb.toString()
    }

    // -------------------------------------------------------------
    // PHASE 2-4 FEATURES: GOALS, SCHEDULES, GRANULAR FEEDS, COOLDOWN, ALIASES, WIDGET
    // -------------------------------------------------------------

    fun getYearProgressInfo(): YearProgressInfo {
        val cal = java.util.Calendar.getInstance().apply { timeInMillis = clock() }
        val year = cal.get(java.util.Calendar.YEAR)
        val dayOfYear = cal.get(java.util.Calendar.DAY_OF_YEAR)
        val totalDays = cal.getActualMaximum(java.util.Calendar.DAY_OF_YEAR).coerceAtLeast(365)
        val remaining = (totalDays - dayOfYear).coerceAtLeast(0)
        val pct = ((dayOfYear.toFloat() / totalDays.toFloat()) * 100f).toInt().coerceIn(0, 100)
        return YearProgressInfo(
            year = year,
            dayOfYear = dayOfYear,
            totalDays = totalDays,
            daysRemaining = remaining,
            elapsedPercent = pct
        )
    }

    fun getLifeGoals(): List<String> {
        val raw = prefs.getString(KEY_LIFE_GOALS, "").orEmpty()
        if (raw.isBlank()) {
            return listOf(
                "Protect deep work before touching social feeds",
                "Keep phone screen use under 1 hour daily",
                "Invest spare hours into health & real-world goals"
            )
        }
        return raw.lineSequence()
            .filter { it.isNotBlank() }
            .map { unescapeField(it) }
            .take(3)
            .toList()
    }

    fun setLifeGoals(goals: List<String>) {
        val cleaned = goals.map { it.trim() }.filter { it.isNotEmpty() }.take(3)
        val encoded = cleaned.joinToString("\n") { escapeField(it) }
        prefs.edit().putString(KEY_LIFE_GOALS, encoded).commit()
        _lifeGoalsFlow.value = getLifeGoals()
    }

    fun getScheduleConfig(): FocusScheduleConfig = getScheduleConfigInternal()

    fun refreshScheduleState() {
        _scheduleConfigFlow.value = getScheduleConfigInternal()
    }

    private fun isWindowActiveAt(
        timeMs: Long,
        startMinute: Int,
        endMinute: Int,
        activeDays: Set<Int>
    ): Boolean {
        val cal = java.util.Calendar.getInstance().apply { timeInMillis = timeMs }
        val nowMin = cal.get(java.util.Calendar.HOUR_OF_DAY) * 60 + cal.get(java.util.Calendar.MINUTE)
        val dayOfWeek = cal.get(java.util.Calendar.DAY_OF_WEEK)
        val prevDay = (cal.clone() as java.util.Calendar).apply {
            add(java.util.Calendar.DAY_OF_YEAR, -1)
        }.get(java.util.Calendar.DAY_OF_WEEK)
        return isTimeInScheduleWindow(nowMin, startMinute, endMinute, dayOfWeek, prevDay, activeDays)
    }

    fun setWorkSchedule(
        enabled: Boolean,
        startMinute: Int = _scheduleConfigFlow.value.workStartMinute,
        endMinute: Int = _scheduleConfigFlow.value.workEndMinute,
        days: Set<Int> = _scheduleConfigFlow.value.workDays
    ): Boolean {
        val cfg = getScheduleConfigInternal()
        val clampedStart = startMinute.coerceIn(0, 1439)
        val clampedEnd = endMinute.coerceIn(0, 1439)
        if (!enabled && (cfg.isWorkActiveNow || (cfg.workEnabled && isWhitelistLocked()))) {
            return false
        }
        if (cfg.isWorkActiveNow && !isWindowActiveAt(clock(), clampedStart, clampedEnd, days)) {
            return false
        }
        val dayStr = days.joinToString(",")
        prefs.edit()
            .putBoolean(KEY_WORK_SCHED_ENABLED, enabled)
            .putInt(KEY_WORK_SCHED_START, clampedStart)
            .putInt(KEY_WORK_SCHED_END, clampedEnd)
            .putString(KEY_WORK_SCHED_DAYS, dayStr)
            .commit()
        refreshScheduleState()
        return true
    }

    fun setSleepSchedule(
        enabled: Boolean,
        startMinute: Int = _scheduleConfigFlow.value.sleepStartMinute,
        endMinute: Int = _scheduleConfigFlow.value.sleepEndMinute
    ): Boolean {
        val cfg = getScheduleConfigInternal()
        val clampedStart = startMinute.coerceIn(0, 1439)
        val clampedEnd = endMinute.coerceIn(0, 1439)
        if (!enabled && (cfg.isSleepActiveNow || (cfg.sleepEnabled && isWhitelistLocked()))) {
            return false
        }
        val allDays = setOf(
            java.util.Calendar.SUNDAY, java.util.Calendar.MONDAY, java.util.Calendar.TUESDAY,
            java.util.Calendar.WEDNESDAY, java.util.Calendar.THURSDAY, java.util.Calendar.FRIDAY,
            java.util.Calendar.SATURDAY
        )
        if (cfg.isSleepActiveNow && !isWindowActiveAt(clock(), clampedStart, clampedEnd, allDays)) {
            return false
        }
        prefs.edit()
            .putBoolean(KEY_SLEEP_SCHED_ENABLED, enabled)
            .putInt(KEY_SLEEP_SCHED_START, clampedStart)
            .putInt(KEY_SLEEP_SCHED_END, clampedEnd)
            .commit()
        refreshScheduleState()
        return true
    }

    fun isScheduledFocusActiveNow(): Boolean {
        val cfg = getScheduleConfigInternal()
        return cfg.isWorkActiveNow || cfg.isSleepActiveNow
    }

    private fun getScheduleConfigInternal(): FocusScheduleConfig {
        val workEnabled = prefs.getBoolean(KEY_WORK_SCHED_ENABLED, false)
        val workStart = prefs.getInt(KEY_WORK_SCHED_START, 9 * 60)
        val workEnd = prefs.getInt(KEY_WORK_SCHED_END, 17 * 60)
        val defaultWorkDays = setOf(
            java.util.Calendar.MONDAY,
            java.util.Calendar.TUESDAY,
            java.util.Calendar.WEDNESDAY,
            java.util.Calendar.THURSDAY,
            java.util.Calendar.FRIDAY
        )
        val rawDays = prefs.getString(KEY_WORK_SCHED_DAYS, null)
        val workDays = if (rawDays == null) {
            defaultWorkDays
        } else {
            rawDays.split(",").mapNotNull { it.trim().toIntOrNull() }.toSet()
        }
        val sleepEnabled = prefs.getBoolean(KEY_SLEEP_SCHED_ENABLED, false)
        val sleepStart = prefs.getInt(KEY_SLEEP_SCHED_START, 23 * 60)
        val sleepEnd = prefs.getInt(KEY_SLEEP_SCHED_END, 7 * 60)

        val nowMs = clock()
        val isWorkNow = workEnabled && isWindowActiveAt(nowMs, workStart, workEnd, workDays)
        val allDays = setOf(
            java.util.Calendar.SUNDAY, java.util.Calendar.MONDAY, java.util.Calendar.TUESDAY,
            java.util.Calendar.WEDNESDAY, java.util.Calendar.THURSDAY, java.util.Calendar.FRIDAY,
            java.util.Calendar.SATURDAY
        )
        val isSleepNow = sleepEnabled && isWindowActiveAt(nowMs, sleepStart, sleepEnd, allDays)

        return FocusScheduleConfig(
            workEnabled = workEnabled,
            workStartMinute = workStart,
            workEndMinute = workEnd,
            workDays = workDays,
            sleepEnabled = sleepEnabled,
            sleepStartMinute = sleepStart,
            sleepEndMinute = sleepEnd,
            isWorkActiveNow = isWorkNow,
            isSleepActiveNow = isSleepNow
        )
    }

    private fun isTimeInScheduleWindow(
        nowMin: Int,
        startMin: Int,
        endMin: Int,
        dayOfWeek: Int,
        prevDayOfWeek: Int,
        activeDays: Set<Int>
    ): Boolean {
        if (startMin == endMin) return false
        return if (startMin < endMin) {
            activeDays.contains(dayOfWeek) && nowMin in startMin until endMin
        } else {
            // Wraps past midnight (e.g. 23:00 -> 07:00)
            (nowMin >= startMin && activeDays.contains(dayOfWeek)) ||
                (nowMin < endMin && activeDays.contains(prevDayOfWeek))
        }
    }

    fun isBlockShortsInFocus(): Boolean = prefs.getBoolean(KEY_BLOCK_SHORTS_IN_FOCUS, true)
    fun setBlockShortsInFocus(enabled: Boolean): Boolean =
        updateLockedFilterBoolean(KEY_BLOCK_SHORTS_IN_FOCUS, _blockShortsInFocusFlow, enabled)

    fun isBlockYtHomeFeed(): Boolean = prefs.getBoolean(KEY_BLOCK_YT_HOME, false)
    fun setBlockYtHomeFeed(enabled: Boolean): Boolean =
        updateLockedFilterBoolean(KEY_BLOCK_YT_HOME, _blockYtHomeFeedFlow, enabled)

    fun isBlockIgExplore(): Boolean = prefs.getBoolean(KEY_BLOCK_IG_EXPLORE, true)
    fun setBlockIgExplore(enabled: Boolean): Boolean =
        updateLockedFilterBoolean(KEY_BLOCK_IG_EXPLORE, _blockIgExploreFlow, enabled)

    fun isBlockSocialAlgoFeeds(): Boolean = prefs.getBoolean(KEY_BLOCK_SOCIAL_ALGO, true)
    fun setBlockSocialAlgoFeeds(enabled: Boolean): Boolean =
        updateLockedFilterBoolean(KEY_BLOCK_SOCIAL_ALGO, _blockSocialFeedsFlow, enabled)

    fun getBlockedDomains(): Set<String> {
        return prefs.getStringSet(KEY_BLOCKED_DOMAINS, null)?.toSet()
            ?: setOf("youtube.com", "youtu.be", "reddit.com", "x.com", "instagram.com", "tiktok.com")
    }

    fun isAutoSyncBlockedAppsToWebEnabled(): Boolean = prefs.getBoolean(KEY_AUTO_SYNC_APP_WEB_BLOCKS, true)

    fun setAutoSyncBlockedAppsToWebEnabled(enabled: Boolean): Boolean =
        updateLockedFilterBoolean(KEY_AUTO_SYNC_APP_WEB_BLOCKS, _autoSyncAppWebBlocksFlow, enabled)

    /**
     * Returns user-configured blocked domains plus automatic web mirrors (youtube.com,
     * instagram.com, netflix.com, etc.) whenever the corresponding native app is blocked.
     */
    fun getEffectiveBlockedDomains(includeBlockedAppWebsites: Boolean): Set<String> {
        val result = getBlockedDomains().toMutableSet()
        if (includeBlockedAppWebsites && isAutoSyncBlockedAppsToWebEnabled()) {
            for (rule in DISTRACTION_CATALOG) {
                if (rule.packages.none { isAppAllowed(it) }) {
                    result.addAll(rule.domains)
                }
            }
        }
        return result
    }

    fun isBrowserPackageName(packageName: String): Boolean {
        val lower = packageName.lowercase()
        return BROWSER_PACKAGE_HINTS.any { lower.contains(it) }
    }

    fun isPreDecidedDistractionPackage(packageName: String): Boolean {
        val lower = packageName.lowercase()
        return DISTRACTION_CATALOG.any { rule -> rule.packages.contains(lower) } ||
            lower.contains("instagram") ||
            lower.contains("youtube") ||
            lower.contains("netflix") ||
            lower.contains("hotstar") ||
            lower.contains("primevideo") ||
            lower.contains("reddit") ||
            lower.contains("twitter") ||
            lower.contains("tiktok") ||
            lower.contains("facebook") ||
            lower.contains("snapchat") ||
            lower.contains("twitch") ||
            lower.contains("pinterest") ||
            lower.contains("jiocinema") ||
            lower.contains("sonyliv") ||
            lower == "com.zhiliaoapp.musically" ||
            lower == "com.ss.android.ugc.trill"
    }

    private fun isProtectedSystemOrUtilityForDomainSync(packageName: String): Boolean {
        return packageName == selfPackageName ||
            isDialerOrEmergencyPackage(packageName) ||
            isSystemFrameworkOrInputService(packageName) ||
            isBankingOrUpiPackage(packageName) ||
            isBrowserPackageName(packageName)
    }

    /**
     * Matches an Android package to any blocked domain (both curated pairs like reddit.com <-> Reddit,
     * youtube.com <-> YouTube, netflix.com <-> Netflix and dynamically added domains like crunchyroll.com).
     */
    fun findMatchingBlockedDomainForPackage(
        packageName: String,
        blockedDomains: Collection<String> = getBlockedDomains()
    ): String? {
        val lowerPkg = packageName.lowercase().trim()
        if (lowerPkg.isEmpty() || isProtectedSystemOrUtilityForDomainSync(lowerPkg)) return null

        val normalizedBlocked = blockedDomains.map { normalizeDomain(it) }.filter { it.isNotEmpty() }
        if (normalizedBlocked.isEmpty()) return null

        for (rule in DISTRACTION_CATALOG) {
            if (rule.packages.contains(lowerPkg)) {
                val hit = rule.domains.firstOrNull { d ->
                    normalizedBlocked.any { blocked -> blocked == d || blocked.endsWith(".$d") || d.endsWith(".$blocked") }
                }
                if (hit != null) return hit
            }
        }

        val pkgTokens = lowerPkg.split(".").toSet()
        for (domain in normalizedBlocked) {
            val core = domain.substringBefore(".")
            if (core.length >= 4 && !GENERIC_DOMAIN_TOKENS.contains(core) && pkgTokens.contains(core)) {
                return domain
            }
        }
        return null
    }

    /**
     * Enforces website->app sync in Focus, Ultra, and Normal modes so blocking reddit.com or netflix.com
     * also blocks the native app; Holiday and Travel modes relax hard domain-to-app blocks.
     */
    fun getDomainBlockingAppReason(packageName: String): String? {
        if (isHolidayToday() || isTravelModeActive()) return null
        if (!isAutoSyncBlockedAppsToWebEnabled()) return null
        if (!shouldBlockApps() && !isAlwaysBlockDomainsEnabled()) return null
        if (isAppAllowed(packageName)) return null
        if (isUltraFocusActive() && isUltraFocusTransitActive() && isTransitEssentialApp(packageName)) return null
        return findMatchingBlockedDomainForPackage(packageName)
    }

    fun getNormalModeAppCapMinutes(): Int =
        prefs.getInt(KEY_NORMAL_MODE_APP_CAP_MINUTES, DEFAULT_NORMAL_MODE_APP_CAP_MINUTES).coerceIn(0, 120)

    fun setNormalModeAppCapMinutes(minutes: Int): Boolean {
        val clamped = minutes.coerceIn(0, 120)
        if ((clamped == 0 || clamped > getNormalModeAppCapMinutes()) && isSecurityLockActive()) {
            return false
        }
        prefs.edit().putInt(KEY_NORMAL_MODE_APP_CAP_MINUTES, clamped).commit()
        _normalModeAppCapMinutesFlow.value = clamped
        return true
    }

    fun isAntiUninstallGuardEnabled(): Boolean = prefs.getBoolean(KEY_ANTI_UNINSTALL_GUARD, true)

    fun setAntiUninstallGuardEnabled(enabled: Boolean): Boolean =
        updateLockedFilterBoolean(KEY_ANTI_UNINSTALL_GUARD, _antiUninstallGuardFlow, enabled)

    /**
     * Discovers pre-decided distracting apps (plus apps matching custom blocked websites) installed on
     * the device and summarizes how Focus, Normal (20m quick-use), and Holiday/Travel handle each.
     */
    fun getDetectedDistractionAppsOnDevice(
        installedEntries: List<Pair<String, String>>? = null
    ): List<DetectedDistractionApp> {
        val sourceApps: List<Pair<String, String>> = installedEntries ?: run {
            val pm = context?.packageManager ?: return emptyList()
            try {
                pm.getInstalledApplications(0)
                    .filter { pm.getLaunchIntentForPackage(it.packageName) != null }
                    .map { appInfo ->
                        val label = try {
                            pm.getApplicationLabel(appInfo).toString()
                        } catch (_: Exception) {
                            appInfo.packageName
                        }
                        appInfo.packageName to label
                    }
            } catch (_: Exception) {
                emptyList()
            }
        }

        val isRelaxed = isHolidayToday() || isTravelModeActive()
        val blockedDomains = getBlockedDomains()
        val normalCap = getNormalModeAppCapMinutes()
        val results = mutableListOf<DetectedDistractionApp>()
        val seen = mutableSetOf<String>()

        for ((pkg, rawLabel) in sourceApps) {
            if (!seen.add(pkg)) continue
            if (isProtectedSystemOrUtilityForDomainSync(pkg)) continue
            val matchedSite = findMatchingBlockedDomainForPackage(pkg, blockedDomains)
            val isPreDecided = isPreDecidedDistractionPackage(pkg)
            if (!isPreDecided && matchedSite == null) continue

            val rule = DISTRACTION_CATALOG.firstOrNull { it.packages.contains(pkg.lowercase()) }
            val appName = resolveAppName(pkg, rawLabel.ifBlank { rule?.label ?: pkg })
            val category = rule?.category ?: if (matchedSite != null) "Site Sync ($matchedSite)" else "Distraction"
            val allowed = isAppAllowed(pkg)
            val effectiveCap = getEffectiveAppDailyCap(pkg)
            val remainingMins = effectiveCap?.maxMinutesPerDay?.takeIf { it > 0 }?.let { maxM ->
                (maxM - getAppTodayUsage(pkg).minutes).coerceAtLeast(0)
            }

            val hardBlockedNow = !isRelaxed && !allowed && (shouldBlockApps() || (isAlwaysBlockDomainsEnabled() && isAutoSyncBlockedAppsToWebEnabled() && matchedSite != null))
            val statusLabel = when {
                isRelaxed -> "Relaxed in Holiday/Travel"
                allowed -> "Allowed in Focus"
                hardBlockedNow && matchedSite != null -> "Blocked (Web + App: $matchedSite)"
                hardBlockedNow -> "Blocked in Focus & Ultra"
                effectiveCap != null && effectiveCap.maxMinutesPerDay > 0 -> "${effectiveCap.maxMinutesPerDay}m/day in Normal"
                normalCap > 0 -> "${normalCap}m/day in Normal"
                else -> "Blocked in Focus & Ultra"
            }
            results.add(
                DetectedDistractionApp(
                    packageName = pkg,
                    appName = appName,
                    category = category,
                    statusLabel = statusLabel,
                    isHardBlocked = hardBlockedNow,
                    remainingNormalMinutes = remainingMins
                )
            )
        }

        return results.sortedWith(
            compareByDescending<DetectedDistractionApp> { it.isHardBlocked }
                .thenBy { it.appName.lowercase() }
        )
    }

    fun addBlockedDomain(rawInput: String): Boolean {
        val normalized = normalizeDomain(rawInput)
        if (normalized.length < 3 || !normalized.contains(".")) return false
        val updated = getBlockedDomains().toMutableSet().apply { add(normalized) }
        prefs.edit().putStringSet(KEY_BLOCKED_DOMAINS, HashSet(updated)).commit()
        _blockedDomainsFlow.value = updated
        return true
    }

    fun removeBlockedDomain(domain: String): Boolean {
        if (isSecurityLockActive()) {
            return false
        }
        val updated = getBlockedDomains().toMutableSet().apply { remove(domain) }
        prefs.edit().putStringSet(KEY_BLOCKED_DOMAINS, HashSet(updated)).commit()
        _blockedDomainsFlow.value = updated
        return true
    }

    fun isAlwaysBlockDomainsEnabled(): Boolean = prefs.getBoolean(KEY_ALWAYS_BLOCK_DOMAINS, true)
    fun setAlwaysBlockDomainsEnabled(enabled: Boolean): Boolean =
        updateLockedFilterBoolean(KEY_ALWAYS_BLOCK_DOMAINS, _alwaysBlockDomainsFlow, enabled)

    fun isBlockShortsAlways(): Boolean = prefs.getBoolean(KEY_BLOCK_SHORTS_ALWAYS, true)
    fun setBlockShortsAlways(enabled: Boolean): Boolean =
        updateLockedFilterBoolean(KEY_BLOCK_SHORTS_ALWAYS, _blockShortsAlwaysFlow, enabled)

    fun isAlwaysEnforceSurgicalFeedsEnabled(): Boolean = prefs.getBoolean(KEY_ALWAYS_ENFORCE_SURGICAL_FEEDS, true)
    fun setAlwaysEnforceSurgicalFeedsEnabled(enabled: Boolean): Boolean =
        updateLockedFilterBoolean(KEY_ALWAYS_ENFORCE_SURGICAL_FEEDS, _alwaysEnforceSurgicalFeedsFlow, enabled)

    private fun normalizeDomain(raw: String): String {
        return raw.trim()
            .lowercase()
            .removePrefix("https://")
            .removePrefix("http://")
            .removePrefix("www.")
            .substringBefore("/")
            .substringBefore("?")
            .substringBefore("#")
            .substringBefore(":")
            .trimEnd('.')
            .trim()
    }

    fun getCooldownSeconds(): Int = prefs.getInt(KEY_COOLDOWN_SECONDS, 0)

    fun setCooldownSeconds(seconds: Int) {
        val clamped = seconds.coerceIn(0, 60)
        prefs.edit().putInt(KEY_COOLDOWN_SECONDS, clamped).commit()
        _cooldownSecondsFlow.value = clamped
        if (clamped > 0 && getCooldownPackages().isEmpty()) {
            val defaultCooldownPkgs = setOf(
                "com.google.android.youtube",
                "com.instagram.android",
                "com.zhiliaoapp.musically",
                "com.ss.android.ugc.trill",
                "com.facebook.katana",
                "com.snapchat.android",
                "com.reddit.frontpage",
                "com.twitter.android",
                "com.android.chrome",
                "com.sec.android.app.sbrowser"
            )
            prefs.edit().putStringSet(KEY_COOLDOWN_PACKAGES, HashSet(defaultCooldownPkgs)).commit()
            _cooldownPackagesFlow.value = defaultCooldownPkgs
        }
    }

    fun getCooldownPackages(): Set<String> {
        return prefs.getStringSet(KEY_COOLDOWN_PACKAGES, emptySet())?.toSet() ?: emptySet()
    }

    fun toggleCooldownPackage(packageName: String): Boolean {
        val updated = getCooldownPackages().toMutableSet()
        val added = if (updated.contains(packageName)) {
            updated.remove(packageName)
            false
        } else {
            updated.add(packageName)
            true
        }
        prefs.edit().putStringSet(KEY_COOLDOWN_PACKAGES, HashSet(updated)).commit()
        _cooldownPackagesFlow.value = updated
        return added
    }

    fun grantCooldownWindow(packageName: String, minutes: Int = 10) {
        val now = clock()
        val expiry = now + (minutes.coerceAtLeast(1) * 60_000L)
        val map = loadCooldownPassesMap(now).toMutableMap()
        map[packageName] = expiry
        saveCooldownPassesMap(map)
    }

    fun isCooldownRequiredForPackage(packageName: String): Boolean {
        if (shouldBlockApps()) return false
        if (isTravelModeActive() || isEarnedScrollActive()) return false
        if (getCooldownSeconds() <= 0) return false
        if (!getCooldownPackages().contains(packageName)) return false
        val passes = loadCooldownPassesMap(clock())
        val validUntil = passes[packageName] ?: 0L
        return clock() >= validUntil
    }

    private fun loadCooldownPassesMap(now: Long): Map<String, Long> {
        val raw = prefs.getString(KEY_COOLDOWN_PASSES, "").orEmpty()
        if (raw.isBlank()) return emptyMap()
        val map = mutableMapOf<String, Long>()
        raw.lineSequence().filter { it.isNotBlank() }.forEach { line ->
            val parts = line.split("|")
            if (parts.size == 2) {
                val ts = parts[1].toLongOrNull() ?: 0L
                if (ts > now) map[parts[0]] = ts
            }
        }
        return map
    }

    private fun saveCooldownPassesMap(map: Map<String, Long>) {
        val encoded = map.entries.joinToString("\n") { "${it.key}|${it.value}" }
        prefs.edit().putString(KEY_COOLDOWN_PASSES, encoded).commit()
    }

    fun getCustomAppNames(): Map<String, String> {
        val raw = prefs.getString(KEY_CUSTOM_APP_NAMES, "").orEmpty()
        if (raw.isBlank()) return emptyMap()
        val map = mutableMapOf<String, String>()
        raw.lineSequence().filter { it.isNotBlank() }.forEach { line ->
            val idx = line.indexOf('|')
            if (idx > 0 && idx < line.length - 1) {
                val pkg = line.substring(0, idx)
                val alias = unescapeField(line.substring(idx + 1))
                if (alias.isNotBlank()) map[pkg] = alias
            }
        }
        return map
    }

    fun setCustomAppName(packageName: String, customAlias: String) {
        val map = getCustomAppNames().toMutableMap()
        val clean = customAlias.trim()
        if (clean.isEmpty()) {
            map.remove(packageName)
        } else {
            map[packageName] = clean.take(28)
        }
        val encoded = map.entries.joinToString("\n") { "${it.key}|${escapeField(it.value)}" }
        prefs.edit().putString(KEY_CUSTOM_APP_NAMES, encoded).commit()
        _customAppNamesFlow.value = map
    }

    fun resolveAppName(packageName: String, originalName: String): String {
        return getCustomAppNames()[packageName]?.takeIf { it.isNotBlank() } ?: originalName
    }

    fun getEarnedScrollEndTime(): Long = prefs.getLong(KEY_EARNED_SCROLL_END_TIME, 0L)

    fun grantEarnedScrollMinutes(minutes: Int = 10) {
        val end = clock() + (minutes.coerceAtLeast(1) * 60_000L)
        prefs.edit().putLong(KEY_EARNED_SCROLL_END_TIME, end).commit()
        _earnedScrollUntilFlow.value = end
    }

    fun isEarnedScrollActive(): Boolean {
        val end = prefs.getLong(KEY_EARNED_SCROLL_END_TIME, 0L)
        if (end == 0L) return false
        if (clock() >= end) {
            prefs.edit().remove(KEY_EARNED_SCROLL_END_TIME).commit()
            _earnedScrollUntilFlow.value = 0L
            return false
        }
        return true
    }

    fun getEarnedScrollRemainingMillis(): Long {
        if (!isEarnedScrollActive()) return 0L
        return (prefs.getLong(KEY_EARNED_SCROLL_END_TIME, 0L) - clock()).coerceAtLeast(0L)
    }

    fun hasCompletedOnboarding(): Boolean = prefs.getBoolean(KEY_ONBOARDING_COMPLETED, false)

    fun setOnboardingCompleted(completed: Boolean = true) {
        prefs.edit().putBoolean(KEY_ONBOARDING_COMPLETED, completed).commit()
    }

    fun shouldShowOnboarding(): Boolean {
        if (hasCompletedOnboarding()) return false
        if (isSessionActive() || isUltraFocusActive()) return false
        // If existing user already wrote diary entries or customized whitelist beyond default, treat silently as onboarded
        if (loadDiaryEntriesInternal().isNotEmpty()) {
            setOnboardingCompleted(true)
            return false
        }
        return true
    }

    fun buildDiaryExportText(): String {
        val sb = StringBuilder()
        val entries = getDiaryEntries()
        val yearInfo = getYearProgressInfo()
        sb.appendLine("=== GetBackToWork Focus Diary Export ===")
        sb.appendLine("Current Streak: ${getCurrentStreakDays()} days")
        sb.appendLine("Total Focused Time: ${getTotalFocusedMinutes()} mins")
        sb.appendLine("Daily Screen Cap: ${getDailyScreenGoalMinutes()} mins")
        sb.appendLine("Year Progress: ${yearInfo.daysRemaining} days left in ${yearInfo.year} (${yearInfo.elapsedPercent}% elapsed)")
        sb.appendLine()
        sb.appendLine("Top Personal Goals:")
        getLifeGoals().forEachIndexed { idx, goal ->
            sb.appendLine("${idx + 1}. $goal")
        }
        sb.appendLine()
        sb.appendLine("Daily Logs:")
        if (entries.isEmpty()) {
            sb.appendLine("(No logged entries yet)")
        } else {
            entries.forEach { e ->
                sb.append("- ${e.date}: Focus=${e.focusedMinutes}m (ColdTurkey=${e.coldTurkeyMinutes}m), Screen=${e.screenMinutes}m, Reels=${e.reelsWatched}")
                if (e.note.isNotBlank()) sb.append(" | Note: ${e.note}")
                sb.appendLine()
            }
        }
        return sb.toString().trim()
    }

    // -------------------------------------------------------------
    // FOCUS NOTIFICATION DIGEST (Missed Alerts Held While Blocking)
    // -------------------------------------------------------------

    fun recordBlockedNotification(
        packageName: String,
        appName: String,
        title: String,
        preview: String
    ) {
        val cleanPkg = packageName.trim()
        if (cleanPkg.isEmpty()) return
        val cleanTitle = title.trim().take(80)
        val cleanPreview = preview.trim().take(140)
        if (cleanTitle.isEmpty() && cleanPreview.isEmpty()) return

        val now = clock()
        val existing = getBlockedNotifications().toMutableList()
        val isRecentDuplicate = existing.any {
            it.packageName == cleanPkg &&
                it.title == cleanTitle &&
                it.preview == cleanPreview &&
                (now - it.timestamp) < 15_000L
        }
        if (isRecentDuplicate) return

        val item = BlockedNotificationItem(
            id = "${now}_${cleanPkg}_${existing.size}",
            packageName = cleanPkg,
            appName = appName.trim().ifEmpty { cleanPkg }.take(40),
            title = cleanTitle.ifEmpty { appName.trim().ifEmpty { cleanPkg } },
            preview = cleanPreview,
            timestamp = now
        )
        existing.add(0, item)
        saveBlockedNotificationsInternal(existing.take(60))
    }

    fun getBlockedNotifications(): List<BlockedNotificationItem> {
        val raw = prefs.getString(KEY_BLOCKED_NOTIFICATIONS, "").orEmpty()
        if (raw.isBlank()) return emptyList()
        return raw.lineSequence()
            .filter { it.isNotBlank() }
            .mapNotNull { line ->
                val parts = line.split("|")
                if (parts.size < 6) return@mapNotNull null
                BlockedNotificationItem(
                    id = unescapeField(parts[0]),
                    packageName = unescapeField(parts[1]),
                    appName = unescapeField(parts[2]),
                    title = unescapeField(parts[3]),
                    preview = unescapeField(parts[4]),
                    timestamp = parts[5].toLongOrNull() ?: 0L
                )
            }
            .sortedByDescending { it.timestamp }
            .toList()
    }

    fun dismissBlockedNotification(id: String) {
        val remaining = getBlockedNotifications().filterNot { it.id == id }
        saveBlockedNotificationsInternal(remaining)
    }

    fun clearBlockedNotifications() {
        prefs.edit().remove(KEY_BLOCKED_NOTIFICATIONS).commit()
        _blockedNotificationsFlow.value = emptyList()
    }

    private fun saveBlockedNotificationsInternal(items: List<BlockedNotificationItem>) {
        val encoded = items.joinToString("\n") { item ->
            listOf(
                escapeField(item.id),
                escapeField(item.packageName),
                escapeField(item.appName),
                escapeField(item.title),
                escapeField(item.preview),
                item.timestamp.toString()
            ).joinToString("|")
        }
        prefs.edit().putString(KEY_BLOCKED_NOTIFICATIONS, encoded).commit()
        _blockedNotificationsFlow.value = items
    }

    // -------------------------------------------------------------
    // PER-APP DAILY TIME & OPEN CAPS (Everyday "No Mode" Limits)
    // -------------------------------------------------------------

    fun setAppDailyCap(
        packageName: String,
        maxMinutesPerDay: Int,
        maxOpensPerDay: Int
    ) {
        val cleanPkg = packageName.trim()
        if (cleanPkg.isEmpty()) return
        val clampedMins = maxMinutesPerDay.coerceIn(0, 360)
        val clampedOpens = maxOpensPerDay.coerceIn(0, 100)
        val map = getAppDailyCaps().toMutableMap()
        if (clampedMins == 0 && clampedOpens == 0) {
            map.remove(cleanPkg)
        } else {
            map[cleanPkg] = AppDailyCap(cleanPkg, clampedMins, clampedOpens)
        }
        val encoded = map.values.joinToString("\n") { "${escapeField(it.packageName)}|${it.maxMinutesPerDay}|${it.maxOpensPerDay}" }
        prefs.edit().putString(KEY_APP_DAILY_CAPS, encoded).commit()
        _appDailyCapsFlow.value = map
    }

    fun getAppDailyCaps(): Map<String, AppDailyCap> {
        val raw = prefs.getString(KEY_APP_DAILY_CAPS, "").orEmpty()
        if (raw.isBlank()) return emptyMap()
        val map = mutableMapOf<String, AppDailyCap>()
        raw.lineSequence().filter { it.isNotBlank() }.forEach { line ->
            val parts = line.split("|")
            if (parts.size >= 3) {
                val pkg = unescapeField(parts[0])
                val mins = parts[1].toIntOrNull()?.coerceIn(0, 360) ?: 0
                val opens = parts[2].toIntOrNull()?.coerceIn(0, 100) ?: 0
                if (pkg.isNotEmpty() && (mins > 0 || opens > 0)) {
                    map[pkg] = AppDailyCap(pkg, mins, opens)
                }
            }
        }
        return map
    }

    fun getAppDailyCap(packageName: String): AppDailyCap? = getAppDailyCaps()[packageName]

    fun getAppTodayUsageMap(): Map<String, AppTodayUsage> {
        val today = getTodayDateString()
        val storedDate = prefs.getString(KEY_APP_USAGE_DATE, "")
        if (storedDate != today) {
            prefs.edit()
                .putString(KEY_APP_USAGE_DATE, today)
                .remove(KEY_APP_TODAY_USAGE)
                .commit()
            return emptyMap()
        }
        val raw = prefs.getString(KEY_APP_TODAY_USAGE, "").orEmpty()
        if (raw.isBlank()) return emptyMap()
        val map = mutableMapOf<String, AppTodayUsage>()
        raw.lineSequence().filter { it.isNotBlank() }.forEach { line ->
            val parts = line.split("|")
            if (parts.size >= 3) {
                val pkg = unescapeField(parts[0])
                val opens = parts[1].toIntOrNull()?.coerceAtLeast(0) ?: 0
                val mins = parts[2].toIntOrNull()?.coerceAtLeast(0) ?: 0
                if (pkg.isNotEmpty()) {
                    map[pkg] = AppTodayUsage(pkg, today, opens, mins)
                }
            }
        }
        return map
    }

    fun getAppTodayUsage(packageName: String): AppTodayUsage {
        val today = getTodayDateString()
        return getAppTodayUsageMap()[packageName] ?: AppTodayUsage(packageName, today, 0, 0)
    }

    fun recordAppOpen(packageName: String): Int {
        val cleanPkg = packageName.trim()
        if (cleanPkg.isEmpty()) return 0
        val today = getTodayDateString()
        val map = getAppTodayUsageMap().toMutableMap()
        val current = map[cleanPkg] ?: AppTodayUsage(cleanPkg, today, 0, 0)
        val updated = current.copy(opens = current.opens + 1)
        map[cleanPkg] = updated
        saveAppTodayUsageInternal(today, map)
        return updated.opens
    }

    fun addAppMinutesUsed(packageName: String, minutes: Int = 1): Int {
        val cleanPkg = packageName.trim()
        if (cleanPkg.isEmpty() || minutes <= 0) return getAppTodayUsage(cleanPkg).minutes
        val today = getTodayDateString()
        val map = getAppTodayUsageMap().toMutableMap()
        val current = map[cleanPkg] ?: AppTodayUsage(cleanPkg, today, 0, 0)
        val updated = current.copy(minutes = current.minutes + minutes)
        map[cleanPkg] = updated
        saveAppTodayUsageInternal(today, map)
        return updated.minutes
    }

    private fun saveAppTodayUsageInternal(today: String, map: Map<String, AppTodayUsage>) {
        val encoded = map.values.joinToString("\n") { "${escapeField(it.packageName)}|${it.opens}|${it.minutes}" }
        prefs.edit()
            .putString(KEY_APP_USAGE_DATE, today)
            .putString(KEY_APP_TODAY_USAGE, encoded)
            .commit()
        _appTodayUsageFlow.value = map
    }

    fun getEffectiveAppDailyCap(packageName: String): AppDailyCap? {
        getAppDailyCap(packageName)?.let { return it }
        if (isHolidayToday() || isTravelModeActive()) return null
        if (isAppAllowed(packageName) || isTransitEssentialApp(packageName) || isBrowserPackageName(packageName)) {
            return null
        }
        val defaultNormalCap = getNormalModeAppCapMinutes()
        if (defaultNormalCap > 0 && isPreDecidedDistractionPackage(packageName)) {
            return AppDailyCap(packageName, maxMinutesPerDay = defaultNormalCap, maxOpensPerDay = 0)
        }
        return null
    }

    /**
     * Checks whether a specific app has exceeded its everyday daily cap (explicit cap or Normal
     * Mode 20m quick-use allowance on pre-decided distraction apps). Holiday & Travel relax caps.
     */
    fun getAppDailyCapBreachReason(packageName: String, isNewEntry: Boolean = true): String? {
        if (shouldBlockApps() || isHolidayToday() || isTravelModeActive() || isEarnedScrollActive()) return null
        if (isAppAllowed(packageName) || isTransitEssentialApp(packageName)) return null
        val cap = getEffectiveAppDailyCap(packageName) ?: return null
        val usage = getAppTodayUsage(packageName)
        if (cap.maxMinutesPerDay > 0 && usage.minutes >= cap.maxMinutesPerDay) {
            return "Normal Mode limit reached (${usage.minutes}m / ${cap.maxMinutesPerDay}m)"
        }
        if (isNewEntry && cap.maxOpensPerDay > 0 && usage.opens >= cap.maxOpensPerDay) {
            return "Daily open limit reached (${usage.opens} / ${cap.maxOpensPerDay} opens)"
        }
        return null
    }

    // -------------------------------------------------------------
    // ON-DEVICE SHIELD DIAGNOSTICS (Beta & OEM Debugging Log)
    // -------------------------------------------------------------

    fun recordShieldDiagnostic(category: String, packageName: String, detail: String) {
        val cleanCat = category.trim().take(32)
        val cleanPkg = packageName.trim().take(80)
        val cleanDetail = detail.trim().take(120)
        if (cleanCat.isEmpty()) return

        val now = clock()
        val existing = getShieldDiagnostics().toMutableList()
        val last = existing.firstOrNull()
        if (last != null &&
            last.category == cleanCat &&
            last.packageName == cleanPkg &&
            (now - last.timestamp) < 2000L
        ) {
            return
        }
        existing.add(0, ShieldDiagnosticEvent(now, cleanCat, cleanPkg, cleanDetail))
        val trimmed = existing.take(25)
        val encoded = trimmed.joinToString("\n") { e ->
            listOf(
                e.timestamp.toString(),
                escapeField(e.category),
                escapeField(e.packageName),
                escapeField(e.detail)
            ).joinToString("|")
        }
        prefs.edit().putString(KEY_SHIELD_DIAGNOSTICS, encoded).commit()
        _shieldDiagnosticsFlow.value = trimmed
    }

    fun getShieldDiagnostics(): List<ShieldDiagnosticEvent> {
        val raw = prefs.getString(KEY_SHIELD_DIAGNOSTICS, "").orEmpty()
        if (raw.isBlank()) return emptyList()
        return raw.lineSequence()
            .filter { it.isNotBlank() }
            .mapNotNull { line ->
                val parts = line.split("|")
                if (parts.size < 4) return@mapNotNull null
                ShieldDiagnosticEvent(
                    timestamp = parts[0].toLongOrNull() ?: 0L,
                    category = unescapeField(parts[1]),
                    packageName = unescapeField(parts[2]),
                    detail = unescapeField(parts[3])
                )
            }
            .sortedByDescending { it.timestamp }
            .toList()
    }

    fun clearShieldDiagnostics() {
        prefs.edit().remove(KEY_SHIELD_DIAGNOSTICS).commit()
        _shieldDiagnosticsFlow.value = emptyList()
    }

    fun buildShieldDiagnosticsText(): String {
        val sb = StringBuilder()
        sb.appendLine("=== GetBackToWork Shield Diagnostics ===")
        val events = getShieldDiagnostics()
        if (events.isEmpty()) {
            sb.appendLine("(No shield events recorded yet)")
        } else {
            val fmt = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault())
            events.forEach { ev ->
                val timeStr = fmt.format(java.util.Date(ev.timestamp))
                sb.appendLine("[$timeStr] ${ev.category} | ${ev.packageName} | ${ev.detail}")
            }
        }
        return sb.toString().trim()
    }
}
