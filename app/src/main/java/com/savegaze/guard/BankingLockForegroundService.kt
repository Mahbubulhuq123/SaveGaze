package com.savegaze.guard

import android.app.AppOpsManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.savegaze.R
import com.savegaze.service.SaveGazeAccessibilityService
import com.savegaze.util.Constants
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class BankingLockForegroundService : Service() {

    companion object {
        const val PREFS_NAME = "savegaze_banking_pause"
        const val ACTION_START_BANKING_PAUSE = "com.savegaze.action.START_BANKING_PAUSE"
        const val ACTION_RESUME_SAVEGAZE = "com.savegaze.action.RESUME_FROM_BANKING"
        private const val KEY_BANKING_PAUSE_ACTIVE = "banking_pause_active"
        private const val KEY_BANKING_PAUSE_STARTED_AT_MS = "banking_pause_started_at_ms"

        private val _isRunning = MutableStateFlow(false)
        val isRunningFlow: StateFlow<Boolean> = _isRunning.asStateFlow()

        fun isBankingPausePersistedActive(context: Context): Boolean =
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_BANKING_PAUSE_ACTIVE, false)

        private fun bankingPauseStartedAtMs(context: Context): Long =
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getLong(KEY_BANKING_PAUSE_STARTED_AT_MS, 0L)

        fun setBankingPausePersistedActive(context: Context, active: Boolean) {
            val editor = context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_BANKING_PAUSE_ACTIVE, active)
            if (active) {
                editor.putLong(KEY_BANKING_PAUSE_STARTED_AT_MS, System.currentTimeMillis())
            } else {
                editor.remove(KEY_BANKING_PAUSE_STARTED_AT_MS)
            }
            editor.commit()
        }

        fun hasUsageAccess(context: Context): Boolean {
            val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager ?: return false
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                appOps.unsafeCheckOpNoThrow(
                    AppOpsManager.OPSTR_GET_USAGE_STATS,
                    Process.myUid(),
                    context.packageName
                )
            } else {
                @Suppress("DEPRECATION")
                appOps.checkOpNoThrow(
                    AppOpsManager.OPSTR_GET_USAGE_STATS,
                    Process.myUid(),
                    context.packageName
                )
            }
            return mode == AppOpsManager.MODE_ALLOWED
        }

        fun hasOverlayPermission(context: Context): Boolean = Settings.canDrawOverlays(context)

        fun hasRequiredPermissions(context: Context): Boolean =
            hasUsageAccess(context) && hasOverlayPermission(context)

        fun start(context: Context) {
            val appCtx = context.applicationContext
            setBankingPausePersistedActive(appCtx, true)
            val intent = Intent(appCtx, BankingLockForegroundService::class.java).apply {
                action = ACTION_START_BANKING_PAUSE
            }
            ContextCompat.startForegroundService(appCtx, intent)
        }

        fun stop(context: Context) {
            val appCtx = context.applicationContext
            setBankingPausePersistedActive(appCtx, false)
            _isRunning.value = false
            runCatching { appCtx.stopService(Intent(appCtx, BankingLockForegroundService::class.java)) }
            runCatching {
                appCtx.getSystemService(NotificationManager::class.java)
                    ?.cancel(Constants.BANKING_PAUSE_NOTIFICATION_ID)
            }
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var pollJob: Job? = null
    private var windowManager: WindowManager? = null
    private var usageStatsManager: UsageStatsManager? = null
    private var powerManager: PowerManager? = null
    private var overlayView: View? = null

    @Volatile private var currentForegroundPkg: String? = null
    @Volatile private var lastQueryMs: Long = 0L
    @Volatile private var lastEventTimestampMs: Long = 0L
    @Volatile private var suppressOverlayUntilMs: Long = 0L

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(WINDOW_SERVICE) as? WindowManager
        usageStatsManager = getSystemService(USAGE_STATS_SERVICE) as? UsageStatsManager
        powerManager = getSystemService(POWER_SERVICE) as? PowerManager
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_RESUME_SAVEGAZE) {
            handleResumeAction()
            return START_NOT_STICKY
        }
        if (intent?.action != ACTION_START_BANKING_PAUSE || !isBankingPausePersistedActive(this)) {
            setBankingPausePersistedActive(this, false)
            stopSelf()
            return START_NOT_STICKY
        }

        startForegroundCompat()
        _isRunning.value = true

        if (pollJob?.isActive != true) {
            val now = System.currentTimeMillis()
            lastQueryMs = now - 60_000L
            lastEventTimestampMs = 0L
            currentForegroundPkg = null
            pollJob = serviceScope.launch { pollForegroundLoop() }
        }
        return START_NOT_STICKY
    }

    private fun startForegroundCompat() {
        val nm = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            Constants.NOTIFICATION_CHANNEL_ID,
            getString(R.string.service_notification_channel),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.accessibility_service_description)
            setShowBadge(false)
        }
        nm?.createNotificationChannel(channel)

        val canAutoResume = SaveGazeAccessibilityService.canAutoResumeAccessibility(this)
        val pendingIntent = if (canAutoResume) {
            val resumeServiceIntent = Intent(this, BankingLockForegroundService::class.java).apply {
                action = ACTION_RESUME_SAVEGAZE
            }
            PendingIntent.getService(
                this,
                Constants.BANKING_PAUSE_NOTIFICATION_ID,
                resumeServiceIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        } else {
            val resumeIntent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            PendingIntent.getActivity(
                this,
                Constants.BANKING_PAUSE_NOTIFICATION_ID,
                resumeIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        val notification = NotificationCompat.Builder(this, Constants.NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("Banking mode active")
            .setContentText(
                if (canAutoResume) "Other apps are locked. Tap to resume SaveGaze."
                else "Other apps are locked. Tap to re-enable SaveGaze when done."
            )
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                Constants.BANKING_PAUSE_NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(Constants.BANKING_PAUSE_NOTIFICATION_ID, notification)
        }
    }

    private suspend fun pollForegroundLoop() {
        val moveToForegroundType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            UsageEvents.Event.ACTIVITY_RESUMED
        } else {
            @Suppress("DEPRECATION")
            UsageEvents.Event.MOVE_TO_FOREGROUND
        }

        while (serviceScope.isActive) {
            val now = System.currentTimeMillis()
            val startedAtMs = bankingPauseStartedAtMs(this)
            val a11yBackAfterGrace = startedAtMs > 0L && (now - startedAtMs) > 2_500L && SaveGazeAccessibilityService.isRunning
            if (!isBankingPausePersistedActive(this) ||
                !hasUsageAccess(this) ||
                !hasOverlayPermission(this) ||
                a11yBackAfterGrace
            ) {
                setBankingPausePersistedActive(this, false)
                mainHandler.post { hideLockOverlay() }
                stopSelf()
                return
            }

            val interactive = powerManager?.isInteractive ?: true
            if (!interactive) {
                // Always detach overlay while screen is off to save battery and keep banking clean.
                mainHandler.post { hideLockOverlay() }
                delay(1500L)
                continue
            }

            val usm = usageStatsManager
            if (usm != null && hasUsageAccess(this)) {
                val queryStart = maxOf(0L, lastQueryMs - 3_000L)
                val event = UsageEvents.Event()
                val batch = ArrayList<ContentGuardRules.BankingUsageEvent>()
                runCatching {
                    val events = usm.queryEvents(queryStart, now)
                    while (events.hasNextEvent()) {
                        events.getNextEvent(event)
                        if (event.eventType == moveToForegroundType && event.timeStamp >= lastEventTimestampMs) {
                            lastEventTimestampMs = event.timeStamp
                            batch.add(
                                ContentGuardRules.BankingUsageEvent(
                                    packageName = event.packageName ?: "",
                                    isResumed = true,
                                    timestampMs = event.timeStamp
                                )
                            )
                        }
                    }
                }
                if (batch.isNotEmpty()) {
                    currentForegroundPkg = ContentGuardRules.resolveBankingForegroundPackage(
                        currentForegroundPkg = currentForegroundPkg,
                        events = batch,
                        ownPkg = packageName
                    )
                }
                lastQueryMs = now

                if (currentForegroundPkg == null) {
                    currentForegroundPkg = runCatching {
                        usm.queryUsageStats(UsageStatsManager.INTERVAL_BEST, now - 600_000L, now)
                            ?.filterNot { ContentGuardRules.isTransientBankingOverlayPackage(it.packageName) }
                            ?.maxByOrNull { it.lastTimeUsed }
                            ?.packageName
                    }.getOrNull()
                }
            }

            val pkg = currentForegroundPkg
            val shouldBlock = pkg != null &&
                now >= suppressOverlayUntilMs &&
                !ContentGuardRules.isAllowedDuringBankingPause(pkg, packageName)

            mainHandler.post {
                if (shouldBlock && hasOverlayPermission(this@BankingLockForegroundService)) {
                    showLockOverlay()
                } else {
                    // Detach immediately on allowed apps so banking apps never detect an active overlay.
                    hideLockOverlay()
                }
            }

            delay(250L)
        }
    }

    private fun showLockOverlay() {
        if (overlayView != null) return
        val wm = windowManager ?: return
        val view = buildLockOverlayView()
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.CENTER
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        runCatching {
            wm.addView(view, params)
            overlayView = view
        }
    }

    private fun hideLockOverlay() {
        val view = overlayView ?: return
        overlayView = null
        runCatching { windowManager?.removeViewImmediate(view) }
    }

    private fun buildLockOverlayView(): View {
        val dp = { v: Float ->
            TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics).toInt()
        }

        val root = object : FrameLayout(this) {
            override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                    goHome()
                    return true
                }
                return super.dispatchKeyEvent(event)
            }
        }.apply {
            setBackgroundColor(Color.parseColor("#F50B1210"))
            isFocusable = true
            isFocusableInTouchMode = true
            isClickable = true
            setPadding(dp(24f), dp(32f), dp(24f), dp(32f))
        }

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(24f), dp(28f), dp(24f), dp(24f))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#13201C"))
                cornerRadius = dp(18f).toFloat()
                setStroke(dp(1f), Color.parseColor("#284239"))
            }
        }

        val titleView = TextView(this).apply {
            text = "Banking mode active"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 21f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            gravity = Gravity.CENTER
        }

        val bodyView = TextView(this).apply {
            text = "Other apps are locked while SaveGaze is paused for banking. Finish your banking task, then resume SaveGaze."
            setTextColor(Color.parseColor("#C2D1CB"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            gravity = Gravity.CENTER
            setLineSpacing(0f, 1.3f)
        }

        val resumeButton = Button(this).apply {
            text = "Resume SaveGaze"
            isAllCaps = false
            setTextColor(Color.parseColor("#081410"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#4ADE80"))
                cornerRadius = dp(10f).toFloat()
            }
            setOnClickListener { handleResumeAction() }
        }

        val homeButton = Button(this).apply {
            text = "Go Home"
            isAllCaps = false
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            background = GradientDrawable().apply {
                setColor(Color.TRANSPARENT)
                cornerRadius = dp(10f).toFloat()
                setStroke(dp(1f), Color.parseColor("#3B574D"))
            }
            setOnClickListener { goHome() }
        }

        card.addView(titleView, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ))
        card.addView(bodyView, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            topMargin = dp(10f)
            bottomMargin = dp(22f)
        })
        card.addView(resumeButton, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            dp(48f)
        ))
        card.addView(homeButton, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            dp(48f)
        ).apply {
            topMargin = dp(10f)
        })

        root.addView(card, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER
        ))
        return root
    }

    private fun handleResumeAction() {
        suppressOverlayUntilMs = System.currentTimeMillis() + 800L
        mainHandler.post { hideLockOverlay() }
        if (SaveGazeAccessibilityService.resumeFromBankingPause(this)) {
            mainHandler.post {
                Toast.makeText(applicationContext, "SaveGaze resumed", Toast.LENGTH_SHORT).show()
            }
            stopSelf()
        } else {
            runCatching {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                })
            }
        }
    }

    private fun goHome() {
        suppressOverlayUntilMs = System.currentTimeMillis() + 800L
        hideLockOverlay()
        runCatching {
            startActivity(Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_HOME)
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            })
        }
    }

    override fun onDestroy() {
        pollJob?.cancel()
        serviceScope.cancel()
        _isRunning.value = false
        if (Looper.myLooper() == Looper.getMainLooper()) {
            hideLockOverlay()
        } else {
            mainHandler.post { hideLockOverlay() }
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }
}
