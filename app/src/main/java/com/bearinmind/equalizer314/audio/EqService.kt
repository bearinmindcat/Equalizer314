package com.bearinmind.equalizer314.audio

import android.app.*
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.os.Binder
import android.widget.Toast
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import com.bearinmind.equalizer314.MainActivity
import com.bearinmind.equalizer314.R
import com.bearinmind.equalizer314.dsp.ParametricEqualizer
import com.bearinmind.equalizer314.state.EqPreferencesManager

class EqService : Service() {

    companion object {
        private const val TAG = "EqService"
        private const val CHANNEL_ID = "eq_service_channel"
        private const val NOTIFICATION_ID = 1
        const val ACTION_STOP = "com.bearinmind.equalizer314.STOP_EQ"
        /** Re-evaluate the notification after a "Hide notification" change (issue #58). */
        const val ACTION_REFRESH_NOTIFICATION = "com.bearinmind.equalizer314.REFRESH_NOTIFICATION"
        const val ACTION_RECYCLE_DP = "com.bearinmind.equalizer314.RECYCLE_DP"
        const val ACTION_DP_RECYCLED = "com.bearinmind.equalizer314.DP_RECYCLED"
        const val ACTION_TVMODE_REFRESH = "com.bearinmind.equalizer314.TVMODE_REFRESH"
        const val ACTION_REAPPLY_MBC = "com.bearinmind.equalizer314.REAPPLY_MBC"
        /** After a backup restore: sanitize prefs, refresh creation-time settings, rebuild the DP from them. */
        const val ACTION_RELOAD_PREFS = "com.bearinmind.equalizer314.RELOAD_PREFS"
        /** Tile start: loads persisted EQ state and starts DP without MainActivity. */
        const val ACTION_START_FROM_TILE = "com.bearinmind.equalizer314.START_FROM_TILE"
        /** Idempotent headless start — boot receiver + MainActivity's app-open fallback. */
        const val ACTION_AUTO_START = "com.bearinmind.equalizer314.AUTO_START"
        /** Rebuild the notification after presetName-style pref writes. */
        const val ACTION_NOTIFICATION_REFRESH = "com.bearinmind.equalizer314.NOTIFICATION_REFRESH"
        /** Device binding edited — re-run the coordinator for the routed device immediately. */
        const val ACTION_REAPPLY_DEVICE_BINDING = "com.bearinmind.equalizer314.REAPPLY_DEVICE_BINDING"
        /** Per-app binding edited — rebuild that package's active per-session DPs. */
        const val ACTION_REAPPLY_APP_BINDING = "com.bearinmind.equalizer314.REAPPLY_APP_BINDING"
        const val EXTRA_BINDING_KEY = "binding_key"
        /** MainActivity fallback while its service binding is down: push the persisted EQ into the live DP. */
        const val ACTION_APPLY_PERSISTED_EQ = "com.bearinmind.equalizer314.APPLY_PERSISTED_EQ"
        /** Session-mode power: arm/disarm per-app effects (no global DP); EXTRA_POWER_ON carries the state. */
        const val ACTION_SESSION_POWER = "com.bearinmind.equalizer314.SESSION_POWER"
        const val EXTRA_POWER_ON = "power_on"
        const val EXTRA_APP_PACKAGE = "app_package"
        const val ACTION_EQ_STOPPED = "com.bearinmind.equalizer314.EQ_STOPPED"
        const val EXTRA_SILENT_TOAST = "silentToast"
        /** Broadcast on any successful headless start so MainActivity re-syncs. */
        const val ACTION_EQ_STARTED = "com.bearinmind.equalizer314.EQ_STARTED"

        /** In-process on/off flag the QS tile reads (prefs can drift by design). */
        @Volatile
        var isDpRunning: Boolean = false
            private set

        internal fun setDpRunning(running: Boolean) { isDpRunning = running }

        /** Static mirrors of lastDeviceLabel/Key for binder-free route reads. */
        @Volatile
        var staticLastDeviceLabel: String? = null
            internal set
        @Volatile
        var staticLastDeviceKey: String? = null
            internal set
        /** Marks internal (non-user) EQ_STOPPED broadcasts: full cleanup, no toast. */
        const val EXTRA_SILENT_STOP = "silent_stop"
        // Forwarded from AudioSessionReceiver on per-app effect-session open/close.
        const val ACTION_ATTACH_SESSION = "com.bearinmind.equalizer314.ATTACH_SESSION"
        const val ACTION_DETACH_SESSION = "com.bearinmind.equalizer314.DETACH_SESSION"
        const val ACTION_APPLY_ROUTING_MODE = "com.bearinmind.equalizer314.APPLY_ROUTING_MODE"
        /** Reverb prefs changed — push to every attached per-session reverb. */
        const val ACTION_APPLY_REVERB = "com.bearinmind.equalizer314.APPLY_REVERB"
        /** Set by the pipeline switch, so only turning reverb on (not every slider push) reports a phone without reverb. */
        const val EXTRA_REVERB_TOGGLED_ON = "reverb_toggled_on"
        /** PlaybackListenerService result bundle: package → int[] session IDs. */
        const val ACTION_PLAYBACK_DETECTED = "com.bearinmind.equalizer314.PLAYBACK_DETECTED"
        const val EXTRA_DETECTED_BUNDLE = "detected_bundle"
        /** Reserved bundle key: String[] of packages currently in STATE_PLAYING. */
        const val EXTRA_PLAYING_PACKAGES_KEY = "_playing_packages_"
        /** Notification access revoked — release detection-path per-session effects. */
        const val ACTION_RELEASE_DETECTED = "com.bearinmind.equalizer314.RELEASE_DETECTED"
        /** "Skip system sounds" flipped — re-evaluate the bypass immediately. */
        const val ACTION_APPLY_BYPASS_PREF = "com.bearinmind.equalizer314.APPLY_BYPASS_PREF"
        const val EXTRA_SESSION_ID = "session_id"
        const val EXTRA_PACKAGE_NAME = "package_name"

        /** Mirror of MbcActivity.DEFAULT_CUTOFFS — keep in lock-step. */
        internal val MBC_DEFAULT_CUTOFFS =
            floatArrayOf(200f, 700f, 2000f, 5000f, 7000f, 10000f)

        /** Usages that bypass the EQ — short transient streams crack through the FFT chain. */
        private val BYPASS_USAGES = setOf(
            AudioAttributes.USAGE_NOTIFICATION,
            AudioAttributes.USAGE_NOTIFICATION_RINGTONE,
            AudioAttributes.USAGE_ALARM,
            AudioAttributes.USAGE_VOICE_COMMUNICATION,
            AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING,
            AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY,
            AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE,
            AudioAttributes.USAGE_ASSISTANCE_SONIFICATION,
            AudioAttributes.USAGE_ASSISTANT,
        )
        /** Calls keep the system-sound bypass however long they last. */
        private val CALL_USAGES = setOf(
            AudioAttributes.USAGE_VOICE_COMMUNICATION,
            AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING,
        )
        /** Longer than any real system sound; a player past this is stuck (issues #99/#130). */
        private const val SYSTEM_SOUND_MAX_MS = 10_000L
        private val PIID_REGEX = Regex("""piid:(\d+)""")
        /** Music-like usages whose start re-sends the EQ settings (issue #109). */
        private val MEDIA_USAGES = setOf(
            AudioAttributes.USAGE_MEDIA,
            AudioAttributes.USAGE_GAME,
            AudioAttributes.USAGE_UNKNOWN,
        )

        fun start(context: Context) {
            val intent = Intent(context, EqService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context, silentToast: Boolean = false) {
            // ACTION_STOP keeps the service alive so the notification flips to "Offline + Turn On".
            val intent = Intent(context, EqService::class.java)
                .setAction(ACTION_STOP)
                .putExtra(EXTRA_SILENT_TOAST, silentToast)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
    }

    val dynamicsManager = DynamicsProcessingManager()
    private val binder = EqBinder()

    /** Public for AudioOutputActivity's "Active" pin. */
    var routingMonitor: AudioRoutingMonitor? = null
        private set
    private var routeCoordinator: RouteSwitchCoordinator? = null

    /** Per-app DP instances from effect-control-session broadcasts. */
    var sessionEffects: SessionEffectManager? = null
        private set

    val isProcessingActive: Boolean
        get() = if (EqPreferencesManager(this).usesSessionProcessing()) {
            EqPreferencesManager(this).getPowerState()
        } else dynamicsManager.isActive

    // Off the main thread: a refresh re-fits the EQ curve once per attached session.
    private val sessionUpdateThread = lazy { android.os.HandlerThread("SessionEffectRefresh").apply { start() } }
    private val sessionUpdateHandler by lazy { android.os.Handler(sessionUpdateThread.value.looper) }
    private val sessionUpdate = Runnable { sessionEffects?.refreshActiveEffects() }
    private val sessionPrefStores by lazy {
        listOf("eq_settings", "app_bindings", "custom_presets").map {
            getSharedPreferences(it, Context.MODE_PRIVATE)
        }
    }
    private val sessionPrefListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        refreshSessionProcessing()
    }

    /** Preference writes and UI edits share a coalesced live-update path. */
    fun refreshSessionProcessing() {
        if (!EqPreferencesManager(this).getOutputSessionCompatibility()) return
        sessionUpdateHandler.removeCallbacks(sessionUpdate)
        sessionUpdateHandler.postDelayed(sessionUpdate, 50L)
    }

    // Volume change listener
    private val volumeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            updateNotification()
            // MBC volume compensation: re-apply thresholds at the new volume.
            if (EqPreferencesManager(this@EqService).getMbcVolumeCompEnabled()) {
                mbcCompHandler.removeCallbacks(mbcCompRunnable)
                mbcCompHandler.postDelayed(mbcCompRunnable, 150L)
            }
        }
    }

    private val mbcCompHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val mbcCompRunnable = Runnable { applyPersistedMbcConfig() }

    /** Media-volume attenuation vs max for the active route, in dB (≤0). */
    private fun currentVolumeAttenuationDb(): Float {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return 0f
        return try {
            val am = getSystemService(AudioManager::class.java)
            val dev = when {
                lastDeviceKey?.startsWith("BT:") == true -> android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
                lastDeviceKey?.startsWith("USB") == true -> android.media.AudioDeviceInfo.TYPE_USB_HEADSET
                lastDeviceKey?.startsWith("WIRED") == true -> android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES
                else -> android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
            }
            val cur = am.getStreamVolumeDb(
                AudioManager.STREAM_MUSIC, am.getStreamVolume(AudioManager.STREAM_MUSIC), dev)
            val max = am.getStreamVolumeDb(
                AudioManager.STREAM_MUSIC, am.getStreamMaxVolume(AudioManager.STREAM_MUSIC), dev)
            // getStreamVolumeDb returns NaN when it can't answer for a device — never let that reach the thresholds.
            val off = cur - max
            if (off.isNaN() || off.isInfinite()) 0f else off.coerceIn(-60f, 0f)
        } catch (_: Exception) { 0f }
    }

    /** Label of the routed output — notification "Device:" line + status chip. */
    @Volatile
    var lastDeviceLabel: String? = null
        private set

    /** Stable key of the routed device — active-binding lookups. */
    @Volatile
    var lastDeviceKey: String? = null
        private set

    /** Refreshes the notification on preset/binding broadcasts. */
    private val routePresetReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                ACTION_REAPPLY_DEVICE_BINDING -> {
                    // Editing the routed device's own binding cancels manual overrides (Disable-EQ power-on, hand-picked preset) — the new choice applies.
                    val ownBinding = intent.getStringExtra(EXTRA_BINDING_KEY) == lastDeviceKey
                    if (ownBinding) manualOverrideDeviceKey = null
                    reapplyCurrentDeviceBinding(force = ownBinding)
                    updateNotification()
                }
                ACTION_REAPPLY_APP_BINDING -> {
                    // Session mode: rebuild the edited package's per-session DPs; System-wide: re-evaluate the playing set.
                    val pkg = intent.getStringExtra(EXTRA_APP_PACKAGE)
                    if (pkg != null) {
                        sessionEffects?.reapplyBindingFor(pkg)
                    }
                    if (routeCoordinator?.onPlayingAppsChanged(currentPlayingPackages, force = true) == true) {
                        reapplyCurrentDeviceBinding()
                        applyProcessingState()
                    }
                    updateNotification()
                }
                else -> {
                    intent?.getStringExtra(RouteSwitchCoordinator.EXTRA_DEVICE_LABEL)?.let {
                        lastDeviceLabel = it
                    }
                    updateNotification()
                }
            }
        }
    }

    /** Last "system sound active" state — setEnabled only on transitions. */
    private var systemSoundBypassActive = false

    // ---- Session-0 control watchdog: OEM policies silently drop the effect with no listener firing — event hooks + 5s backstop re-verify ----
    private val watchdogHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val watchdogIntervalMs = 5_000L
    private val watchdogTick = object : Runnable {
        override fun run() {
            try { verifyAndReclaimGlobalDp() } finally {
                watchdogHandler.postDelayed(this, watchdogIntervalMs)
            }
        }
    }
    private fun startWatchdog() {
        watchdogHandler.removeCallbacks(watchdogTick)
        watchdogHandler.postDelayed(watchdogTick, watchdogIntervalMs)
    }
    private fun stopWatchdog() {
        watchdogHandler.removeCallbacks(watchdogTick)
    }

    /** Re-verify session-0 control, re-attach if displaced; cooldown-gated, MBC + bypass re-applied. */
    private fun verifyAndReclaimGlobalDp() {
        val prefs = EqPreferencesManager(this)
        if (prefs.usesSessionProcessing()) return   // Session-based: no global DP
        if (!prefs.getPowerState()) return              // EQ powered off
        // DP never came up (early boot) - retry, throttled inside.
        if (!dynamicsManager.isActive) { restoreDpIfPowerOn("Watchdog"); return }
        if (!dynamicsManager.hasLostControl()) return
        if (!dynamicsManager.reclaimCooldownElapsed()) return
        if (dynamicsManager.reEnableInPlace()) {
            Log.d(TAG, "Watchdog: effect was switched off — re-enabled in place")
            return
        }
        Log.w(TAG, "Watchdog: global DP lost control — reattaching")
        if (dynamicsManager.reattachActive()) {
            applyPersistedMbcConfig()
            syncSystemSoundBypassFromCurrent()
            updateNotification()
        }
    }

    /** Main-thread re-check requested from outside (e.g. MainActivity resume). */
    fun requestWatchdogCheck() {
        watchdogHandler.post { verifyAndReclaimGlobalDp() }
    }

    /** Bypasses the global DP while a [BYPASS_USAGES] stream plays; re-enable is a single setEnabled. */
    private val systemSoundCallback = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>?) {
            applySystemSoundBypass(configs ?: emptyList())
            // API 33+: report the actual routed device (output-switcher moves fire no device callbacks).
            feedRoutedDeviceFromPlayback()
            // OEMs drop the session-0 effect on playback changes; breaks can land late — re-check thrice (issue #82).
            watchdogHandler.removeCallbacks(playbackSettleVerify)
            watchdogHandler.postDelayed(playbackSettleVerify, 300)
            watchdogHandler.postDelayed(playbackSettleVerify, 1200)
            watchdogHandler.postDelayed(playbackSettleVerify, 2500)
            // Some ROMs keep the effect "healthy" but drop its settings across pause/stop: re-send them when music starts again (issue #109).
            val mediaNow = configs.orEmpty().any { it.audioAttributes.usage in MEDIA_USAGES }
            if (mediaNow && !mediaPlaying) {
                watchdogHandler.removeCallbacks(mediaStartRewrite)
                watchdogHandler.postDelayed(mediaStartRewrite, 500)
                watchdogHandler.postDelayed(mediaStartRewrite, 2000)
            }
            mediaPlaying = mediaNow
        }
    }

    private val playbackSettleVerify = Runnable { verifyAndReclaimGlobalDp() }

    private var mediaPlaying = false
    private val mediaStartRewrite = Runnable {
        val p = EqPreferencesManager(this)
        if (p.usesSessionProcessing() || !p.getPowerState() || !dynamicsManager.isActive) return@Runnable
        if (dynamicsManager.rewriteInPlace()) {
            applyPersistedMbcConfig()
            Log.d(TAG, "Music started — EQ settings re-sent in place (issue #109)")
        }
    }

    private var lastPlayingPackages: Set<String> = emptySet()
    /** Latest playing set from the listener (every snapshot, empty included) — app-binding re-evaluation input. */
    private var currentPlayingPackages: Set<String> = emptySet()
    private var lastForcedReattachMs = 0L

    /** A new playing app can strand the chain while health reads green — reattach unconditionally (issue #47). */
    private fun onPlayingPackagesChanged(playingNow: Set<String>) {
        if (playingNow.isEmpty()) return
        val appChanged = lastPlayingPackages.isNotEmpty() && playingNow.any { it !in lastPlayingPackages }
        lastPlayingPackages = playingNow
        if (!appChanged) return
        val prefs = EqPreferencesManager(this)
        if (prefs.usesSessionProcessing()) return
        if (!prefs.getPowerState()) return
        if (!dynamicsManager.isActive) return
        val now = System.currentTimeMillis()
        if (now - lastForcedReattachMs < 3000) return
        lastForcedReattachMs = now
        if (dynamicsManager.reattachActive()) {
            applyPersistedMbcConfig()
            syncSystemSoundBypassFromCurrent()
            Log.d(TAG, "Playing app changed — proactive DP reattach")
        }
    }

    // First-seen time per system-sound player (piid).
    private val systemSoundFirstSeenMs = HashMap<String, Long>()
    private val systemSoundRecheck = Runnable {
        getSystemService(AudioManager::class.java)?.let { applySystemSoundBypass(it.activePlaybackConfigurations.orEmpty()) }
    }

    /** Stable per-player key: the piid in toString() (its getter is a system API); attributes as a fallback. */
    private fun playerKey(c: AudioPlaybackConfiguration): String =
        PIID_REGEX.find(c.toString())?.groupValues?.get(1) ?: c.audioAttributes.toString()

    /** Drive the bypass flag from active playback usages (pref-gated), then re-derive the curve state. */
    private fun applySystemSoundBypass(configs: List<AudioPlaybackConfiguration>) {
        val bypassEnabled = EqPreferencesManager(this).getBypassSystemSounds()
        // A system sound playing past SYSTEM_SOUND_MAX_MS is stuck (HyperOS, issues #99/#130) and ignored; calls keep their bypass.
        val now = android.os.SystemClock.elapsedRealtime()
        val systemSounds = configs.filter { it.audioAttributes.usage in BYPASS_USAGES }
        val keys = systemSounds.map { playerKey(it) }.toSet()
        systemSoundFirstSeenMs.keys.retainAll(keys)
        for (k in keys) systemSoundFirstSeenMs.getOrPut(k) { now }
        val call = systemSounds.any { it.audioAttributes.usage in CALL_USAGES }
        val freshSince = systemSoundFirstSeenMs.values.filter { now - it < SYSTEM_SOUND_MAX_MS }
        watchdogHandler.removeCallbacks(systemSoundRecheck)
        freshSince.minOrNull()?.let { watchdogHandler.postDelayed(systemSoundRecheck, SYSTEM_SOUND_MAX_MS - (now - it) + 50) }
        val anySystemSound = bypassEnabled && (call || freshSince.isNotEmpty())
        if (keys.size > freshSince.size && !call) Log.d(TAG, "${keys.size - freshSince.size} system sound(s) playing > ${SYSTEM_SOUND_MAX_MS / 1000} s — ignored")
        if (anySystemSound != systemSoundBypassActive) {
            systemSoundBypassActive = anySystemSound
            Log.d(TAG, "system sound ${if (anySystemSound) "started — curve flattened" else "stopped — curve restored"}")
        }
        applyProcessingState()
    }

    /** Flat curve (preamp kept) when EQ is off, a system sound plays, or a bound app has "Disable EQ". */
    private fun curveBypassNeeded(): Boolean =
        !EqPreferencesManager(this).getEqEnabled() ||
            systemSoundBypassActive ||
            routeCoordinator?.appDisableActive == true

    /** Re-derive all "off" states; DP stays enabled and level-matched. MBC/limiter keep running: session 0 is the whole mix, so pausing them stripped the music too. */
    private fun applyProcessingState() {
        if (!dynamicsManager.isActive) return
        dynamicsManager.applyCurveBypass(curveBypassNeeded())
        dynamicsManager.setEnabled(true)
    }

    /** Drop the per-session effects but keep a toggled-on reverb across a DP restart (power stays on). */
    private fun releaseSessionEffectsKeepingReverb() {
        sessionEffects?.releaseAll()
        sessionEffects?.applyReverbParamsToAll()
    }

    /** One-shot bypass evaluation at DP start. */
    private fun syncSystemSoundBypassFromCurrent() {
        val am = getSystemService(AudioManager::class.java) ?: return
        applySystemSoundBypass(am.activePlaybackConfigurations.orEmpty())
    }

    inner class EqBinder : Binder() {
        val service: EqService get() = this@EqService
    }

    override fun onBind(intent: Intent?): IBinder = binder

    /** API 33+: read the routed device off live media playback and feed the routing monitor. */
    private fun feedRoutedDeviceFromPlayback() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val configs = getSystemService(AudioManager::class.java)?.activePlaybackConfigurations ?: return
        // A tone naming the routed device reads as a route change, and that rebuild drops the preamp (issue #106).
        val musical = configs.filter { it.audioAttributes.usage !in BYPASS_USAGES }
        val routed = musical
            .filter { it.audioAttributes.usage == android.media.AudioAttributes.USAGE_MEDIA }
            .firstNotNullOfOrNull { it.audioDeviceInfo }
            ?: musical.firstNotNullOfOrNull { it.audioDeviceInfo }
        routingMonitor?.reportRoutedDevice(routed)
    }

    // MediaRouter2 watcher (API 30+): output-switcher moves fire no device callbacks (see Wavelet doc).
    private var mediaRouter2: android.media.MediaRouter2? = null
    private var mr2RouteCallback: android.media.MediaRouter2.RouteCallback? = null
    private var mr2ControllerCallback: android.media.MediaRouter2.ControllerCallback? = null

    private fun startRouteSelectionWatcher() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        try {
            val mr2 = android.media.MediaRouter2.getInstance(this)
            val pref = android.media.RouteDiscoveryPreference.Builder(
                listOf(android.media.MediaRoute2Info.FEATURE_LIVE_AUDIO), true
            ).build()
            val rcb = object : android.media.MediaRouter2.RouteCallback() {}
            val ccb = object : android.media.MediaRouter2.ControllerCallback() {
                override fun onControllerUpdated(controller: android.media.MediaRouter2.RoutingController) {
                    // Poll now and after the route settles — playback configs lag the selection.
                    routingMonitor?.refresh()
                    feedRoutedDeviceFromPlayback()
                    watchdogHandler.postDelayed({ feedRoutedDeviceFromPlayback() }, 350)
                }
            }
            mr2.registerRouteCallback(mainExecutor, rcb, pref)
            mr2.registerControllerCallback(mainExecutor, ccb)
            mediaRouter2 = mr2; mr2RouteCallback = rcb; mr2ControllerCallback = ccb
        } catch (e: Exception) {
            Log.w(TAG, "MediaRouter2 route watcher unavailable: ${e.message}")
        }
    }

    // Legacy MediaRouter fallback (SDK < 33) — the only pre-33 "where is audio going" source (Wavelet/Poweramp parity).
    private var legacyRouter: android.media.MediaRouter? = null
    private var legacyRouteCallback: android.media.MediaRouter.SimpleCallback? = null

    @Suppress("DEPRECATION")
    private fun startLegacyRouteWatcher() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) return
        try {
            val mr = getSystemService(android.media.MediaRouter::class.java) ?: return
            val cb = object : android.media.MediaRouter.SimpleCallback() {
                private fun feed() {
                    feedRoutedDeviceFromLegacyRouter()
                    // Settle re-poll — the selection can lag the event by a beat.
                    watchdogHandler.postDelayed({ feedRoutedDeviceFromLegacyRouter() }, 350)
                }
                override fun onRouteSelected(router: android.media.MediaRouter, type: Int, info: android.media.MediaRouter.RouteInfo) = feed()
                override fun onRouteUnselected(router: android.media.MediaRouter, type: Int, info: android.media.MediaRouter.RouteInfo) = feed()
                override fun onRouteRemoved(router: android.media.MediaRouter, info: android.media.MediaRouter.RouteInfo) = feed()
                override fun onRouteChanged(router: android.media.MediaRouter, info: android.media.MediaRouter.RouteInfo) {
                    // Only the selected route's changes matter (Wavelet's filter).
                    if (info == router.getSelectedRoute(android.media.MediaRouter.ROUTE_TYPE_LIVE_AUDIO)) feed()
                }
                override fun onRouteVolumeChanged(router: android.media.MediaRouter, info: android.media.MediaRouter.RouteInfo) = feed()
            }
            mr.addCallback(android.media.MediaRouter.ROUTE_TYPE_LIVE_AUDIO, cb)
            legacyRouter = mr
            legacyRouteCallback = cb
            feedRoutedDeviceFromLegacyRouter()
        } catch (e: Exception) {
            Log.w(TAG, "legacy route watcher unavailable: ${e.message}")
        }
    }

    private fun stopLegacyRouteWatcher() {
        try { legacyRouteCallback?.let { legacyRouter?.removeCallback(it) } } catch (_: Exception) {}
        legacyRouteCallback = null
        legacyRouter = null
    }

    /** Map the legacy selected route to a connected sink and feed the routing monitor. */
    @Suppress("DEPRECATION")
    private fun feedRoutedDeviceFromLegacyRouter() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) return
        val mr = legacyRouter ?: return
        val selected = try {
            mr.getSelectedRoute(android.media.MediaRouter.ROUTE_TYPE_LIVE_AUDIO)
        } catch (_: Exception) { null } ?: return
        // Stale-selection guard (Wavelet's check): the route must still exist.
        val live = (0 until mr.routeCount).any { mr.getRouteAt(it) == selected }
        if (!live) return
        val am = getSystemService(AudioManager::class.java) ?: return
        val sinks = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .filter { it.isSink && DeviceIdentity.keyOf(it) != null }
        val isBt = selected.deviceType == android.media.MediaRouter.RouteInfo.DEVICE_TYPE_BLUETOOTH
        val routeName = selected.name?.toString()
        val routed = if (isBt) {
            val bts = sinks.filter { DeviceIdentity.keyOf(it)!!.startsWith("BT") }
            bts.firstOrNull { it.productName?.toString() == routeName }
                ?: bts.maxByOrNull { DeviceIdentity.priority(it) }
        } else {
            sinks.filter { !DeviceIdentity.keyOf(it)!!.startsWith("BT") }
                .maxByOrNull { DeviceIdentity.priority(it) }
        } ?: return
        routingMonitor?.reportRoutedDevice(routed)
    }

    private fun stopRouteSelectionWatcher() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        try {
            mr2RouteCallback?.let { mediaRouter2?.unregisterRouteCallback(it) }
            mr2ControllerCallback?.let { mediaRouter2?.unregisterControllerCallback(it) }
        } catch (_: Exception) {}
        mediaRouter2 = null; mr2RouteCallback = null; mr2ControllerCallback = null
    }

    /** Start/Stop toast from the service so it shows with MainActivity closed. */
    private fun showDpStateToast(started: Boolean) {
        // The EQ screen shows power on its button; a toast there sat over the preamp slider (issue #133).
        if (com.bearinmind.equalizer314.MainActivity.isOnScreen) return
        val message = getString(if (started) R.string.dp_start else R.string.dp_stop)
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    /** Shown when a start was immediately detached by the current device's Disable-EQ binding. */
    private fun showDisabledByDeviceToast() {
        Toast.makeText(this, getString(R.string.eq_disabled_for_device_binding, lastDeviceLabel ?: getString(R.string.this_device)), Toast.LENGTH_LONG).show()
    }

    override fun onCreate() {
        super.onCreate()
        sessionPrefStores.forEach { it.registerOnSharedPreferenceChangeListener(sessionPrefListener) }
        createNotificationChannel()
        // Feed the converter the device's real mixer sample rate (#26).
        try {
            getSystemService(AudioManager::class.java)
                ?.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)
                ?.toFloatOrNull()?.takeIf { it > 0f }
                ?.let { com.bearinmind.equalizer314.dsp.ParametricToDpConverter.deviceSampleRateHz = it }
        } catch (_: Exception) {}
        // Frame size + interleave (#26) — both baked in at DP creation.
        EqPreferencesManager(this).let { p ->
            p.sanitizeDspSettings()
            DynamicsProcessingManager.frameDurationMs = p.getDpFrameMs()
            DynamicsProcessingManager.interleaveEnabled = p.getDpInterleave()
            DynamicsProcessingManager.compatMode = p.getDpCompatMode()
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(
                volumeReceiver,
                IntentFilter("android.media.VOLUME_CHANGED_ACTION"),
                RECEIVER_NOT_EXPORTED
            )
            registerReceiver(
                routePresetReceiver,
                IntentFilter().apply {
                    addAction(RouteSwitchCoordinator.ACTION_ROUTE_PRESET_APPLIED)
                    addAction(ACTION_NOTIFICATION_REFRESH)
                    addAction(ACTION_REAPPLY_DEVICE_BINDING)
                    addAction(ACTION_REAPPLY_APP_BINDING)
                },
                RECEIVER_NOT_EXPORTED
            )
        } else {
            registerReceiver(
                volumeReceiver,
                IntentFilter("android.media.VOLUME_CHANGED_ACTION")
            )
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(
                routePresetReceiver,
                IntentFilter().apply {
                    addAction(RouteSwitchCoordinator.ACTION_ROUTE_PRESET_APPLIED)
                    addAction(ACTION_NOTIFICATION_REFRESH)
                    addAction(ACTION_REAPPLY_DEVICE_BINDING)
                    addAction(ACTION_REAPPLY_APP_BINDING)
                }
            )
        }

        // Register unconditionally — needs no permission, short-circuits when DP is off.
        getSystemService(AudioManager::class.java)
            ?.registerAudioPlaybackCallback(systemSoundCallback, null)

        // Device auto-switching lives here so it works with MainActivity closed.
        val eqPrefs = EqPreferencesManager(this)
        eqPrefs.migrateSessionPowerState()
        eqPrefs.migrateAutoGainDefault()
        val coordinator = RouteSwitchCoordinator(this, eqPrefs, dynamicsManager)
        // Per-app session attachment; created before the monitor so onRouteRebuild can reach it.
        sessionEffects = SessionEffectManager(this)
        if (eqPrefs.getOutputSessionCompatibility()) setDpRunning(eqPrefs.getPowerState())

        val monitor = AudioRoutingMonitor(this).apply {
            onRouteChange = { change ->
                lastDeviceKey = change.key
                lastDeviceLabel = change.label
                staticLastDeviceKey = change.key
                staticLastDeviceLabel = change.label
                coordinator.onRouteChange(change)
                // Physical output change → device lifecycle with the route-change recreate.
                handleDeviceRouteLifecycle(change.key, recreateOnActive = true)
                refreshSessionProcessing()
            }
            // Populate the "seen" list as devices appear, before they're routed.
            onDeviceSeen = { key, label -> eqPrefs.rememberSeenDevice(key, label) }
            // Any device add/remove rebuilds per-session DPs to track the new format (Poweramp's path).
            onRouteRebuild = { sessionEffects?.onRoutingModeChanged() }
        }
        routingMonitor = monitor
        routeCoordinator = coordinator
        monitor.start()
        // Seed the routed device from the priority scan so notification/chip have a label before the first emit.
        if (lastDeviceKey == null) monitor.pickActiveOutput()?.let { d ->
            DeviceIdentity.keyOf(d)?.let { k ->
                lastDeviceKey = k
                lastDeviceLabel = DeviceIdentity.labelOf(this, d)
                staticLastDeviceKey = k
                staticLastDeviceLabel = lastDeviceLabel
            }
        }
        startRouteSelectionWatcher()
        startLegacyRouteWatcher()

        // Watchdog self-gates; real recovery is the event hooks above.
        startWatchdog()
    }

    /** startForeground that survives FGS refusal (Android 14+ boot path): stopSelf cleanly, rely on the app-open fallback. */
    /** Start the global DP from the persisted EQ/MBC/limiter state (AUTO_START and the Disable-EQ resume); true when it runs. */
    private fun startGlobalDpFromPrefs(): Boolean {
        val eq = loadPersistedParametricEq()
        if (eq != null) {
            val p = EqPreferencesManager(this)
            with(dynamicsManager) {
                preampGainDb = p.getPreampGain()
                autoGainEnabled = p.getAutoGainEnabled()
                channelBalancePercent = p.getChannelBalancePercent()
                leftChannelGainDb = p.getLeftChannelGainDb()
                rightChannelGainDb = p.getRightChannelGainDb()
                if (p.getChannelSideEqEnabled()) {
                    // CSE keeps the preamp per side on the channel gains, not the shared stage.
                    preampGainDb = 0f
                    leftChannelGainDb += p.getPreampLeft()
                    rightChannelGainDb += p.getPreampRight()
                }
                limiterEnabled = p.getLimiterEnabled()
                limiterAttackMs = p.getLimiterAttack()
                limiterReleaseMs = p.getLimiterRelease()
                limiterRatio = p.getLimiterRatio()
                limiterThresholdDb = p.getLimiterThreshold()
                limiterPostGainDb = p.getLimiterPostGain()
                mbcEnabled = p.getMbcEnabled()
                mbcBandCount = p.getMbcBandCount()
                curveBypassed = !p.getEqEnabled()
            }
            val cse = loadChannelSideEqs(p)
            dynamicsManager.start(cse?.first ?: eq, cse?.second)
            if (dynamicsManager.isActive) {
                cse?.let { (l, r) -> dynamicsManager.updateFromEqualizers(l, r) }
                p.savePowerState(true)
                setDpRunning(true)
                dpOutputKey = lastDeviceKey
                syncSystemSoundBypassFromCurrent()
                applyPersistedMbcConfig()
                reapplyCurrentDeviceBinding()
                if (dynamicsManager.isActive) {
                    showDpStateToast(started = true)
                    sendBroadcast(Intent(ACTION_EQ_STARTED).setPackage(packageName))
                }
                updateNotification()
                // Re-attach reverb for the active routing mode (global → session 0).
                sessionEffects?.applyReverbParamsToAll()
            } else {
                Log.w(TAG, "startGlobalDpFromPrefs: dynamicsManager.start failed silently")
            }
        } else {
            Log.w(TAG, "startGlobalDpFromPrefs: no persisted bands to start with")
        }
        return dynamicsManager.isActive
    }

    private fun safeStartForeground(): Boolean {
        return try {
            startForeground(NOTIFICATION_ID, buildNotification())
            // Re-assert hide-when-off so service pings can't resurrect a hidden notification (issue #58).
            updateNotification()
            true
        } catch (e: Exception) {
            Log.w(TAG, "startForeground blocked (${e.javaClass.simpleName}): ${e.message}")
            try { stopSelf() } catch (_: Throwable) {}
            false
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_REFRESH_NOTIFICATION -> {
                // Apply a changed "Hide notification" setting immediately; never forces foreground.
                updateNotification()
                return START_NOT_STICKY
            }
            ACTION_TVMODE_REFRESH -> {
                // TV link role must hold FOREGROUND even with DP off (freezer kills the LAN socket); retitles the notification.
                if (com.bearinmind.equalizer314.remote.TvRemoteHub.getMode(this) !=
                    com.bearinmind.equalizer314.remote.TvRemoteHub.MODE_OFF) {
                    safeStartForeground()
                } else {
                    updateNotification()
                }
                return START_NOT_STICKY
            }
            ACTION_REAPPLY_MBC -> {
                refreshSessionProcessing()
                // Prefs are the source of truth (#78): sync limiter + MBC, rebuild on structure change.
                val p = EqPreferencesManager(this)
                val limChanged = dynamicsManager.limiterEnabled != p.getLimiterEnabled() ||
                    dynamicsManager.limiterAttackMs != p.getLimiterAttack() ||
                    dynamicsManager.limiterReleaseMs != p.getLimiterRelease() ||
                    dynamicsManager.limiterRatio != p.getLimiterRatio() ||
                    dynamicsManager.limiterThresholdDb != p.getLimiterThreshold() ||
                    dynamicsManager.limiterPostGainDb != p.getLimiterPostGain()
                if (limChanged) {
                    dynamicsManager.limiterEnabled = p.getLimiterEnabled()
                    dynamicsManager.limiterAttackMs = p.getLimiterAttack()
                    dynamicsManager.limiterReleaseMs = p.getLimiterRelease()
                    dynamicsManager.limiterRatio = p.getLimiterRatio()
                    dynamicsManager.limiterThresholdDb = p.getLimiterThreshold()
                    dynamicsManager.limiterPostGainDb = p.getLimiterPostGain()
                    if (dynamicsManager.isActive) dynamicsManager.pushLimiterUpdate()
                }
                val newMbcEnabled = p.getMbcEnabled()
                val newMbcCount = p.getMbcBandCount()
                // Only a band-count change rebuilds; on/off is a live write.
                val countChanged = newMbcEnabled && newMbcCount != dynamicsManager.liveMbcBandCount
                dynamicsManager.mbcEnabled = newMbcEnabled
                dynamicsManager.mbcBandCount = newMbcCount
                if (countChanged && dynamicsManager.isActive) {
                    if (dynamicsManager.reattachActive()) {
                        applyPersistedMbcConfig()
                        syncSystemSoundBypassFromCurrent()
                    }
                } else if (!newMbcEnabled) {
                    dynamicsManager.writeMbcPassthrough()
                } else {
                    applyPersistedMbcConfig()
                }
                return START_NOT_STICKY
            }
            ACTION_APPLY_PERSISTED_EQ -> {
                refreshSessionProcessing()
                if (dynamicsManager.isActive) {
                    loadPersistedParametricEq()?.let { eq ->
                        val p = EqPreferencesManager(this)
                        // "bands" holds the selected channel — never push it to both while CSE is on.
                        val cse = loadChannelSideEqs(p)
                        if (cse != null) {
                            // CSE keeps the preamp per side on the channel gains, not the shared stage.
                            dynamicsManager.preampGainDb = 0f
                            dynamicsManager.leftChannelGainDb = p.getLeftChannelGainDb() + p.getPreampLeft()
                            dynamicsManager.rightChannelGainDb = p.getRightChannelGainDb() + p.getPreampRight()
                            dynamicsManager.updateFromEqualizers(cse.first, cse.second)
                        } else {
                            dynamicsManager.preampGainDb = p.getPreampGain()
                            dynamicsManager.updateFromEqualizer(eq)
                        }
                    }
                }
                return START_STICKY
            }
            ACTION_RELOAD_PREFS -> {
                val p = EqPreferencesManager(this)
                p.sanitizeDspSettings()
                DynamicsProcessingManager.frameDurationMs = p.getDpFrameMs()
                DynamicsProcessingManager.interleaveEnabled = p.getDpInterleave()
                DynamicsProcessingManager.compatMode = p.getDpCompatMode()
                if (dynamicsManager.isActive) {
                    dynamicsManager.stop()
                    releaseSessionEffectsKeepingReverb()
                    setDpRunning(false)
                }
                if (p.getPowerState() && p.usesSessionProcessing().not()) {
                    startService(Intent(this, EqService::class.java).setAction(ACTION_AUTO_START))
                } else {
                    updateNotification()
                }
                return START_NOT_STICKY
            }
            ACTION_RECYCLE_DP -> {
                if (EqPreferencesManager(this).usesSessionProcessing()) {
                    sessionEffects?.onRoutingModeChanged()
                    refreshSessionProcessing()
                    return START_NOT_STICKY
                }
                // Rebuild live DP in place so creation-time settings apply without a power cycle; MBC geometry from prefs (#78).
                EqPreferencesManager(this).let { p ->
                    dynamicsManager.mbcEnabled = p.getMbcEnabled()
                    dynamicsManager.mbcBandCount = p.getMbcBandCount()
                }
                if (dynamicsManager.reattachActive()) {
                    applyPersistedMbcConfig()
                    syncSystemSoundBypassFromCurrent()
                    updateNotification()
                    Log.d(TAG, "DP recycled on request (settings change)")
                    android.widget.Toast.makeText(
                        this, getString(R.string.dp_power_cycled), android.widget.Toast.LENGTH_SHORT
                    ).show()
                    // Let MainActivity echo the off→on cycle on the power FAB.
                    sendBroadcast(Intent(ACTION_DP_RECYCLED).setPackage(packageName))
                }
                return START_NOT_STICKY
            }
            ACTION_SESSION_POWER -> {
                if (!safeStartForeground()) return START_NOT_STICKY
                val on = intent.getBooleanExtra(EXTRA_POWER_ON, true)
                EqPreferencesManager(this).savePowerState(on)
                sessionEffects?.setArmed(on)
                if (EqPreferencesManager(this).getOutputSessionCompatibility()) setDpRunning(on)
                updateNotification()
                return START_STICKY
            }
            ACTION_STOP -> {
                manualOverrideDeviceKey = null
                dynamicsManager.stop()
                // Power off is the master switch: per-app effects, a toggled-on reverb and virtual surround stop too (issue #127); Session mode keeps the tracked sessions for the UI.
                if (EqPreferencesManager(this).usesSessionProcessing()) sessionEffects?.setArmed(false)
                else sessionEffects?.releaseAll()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) VirtualSurroundService.stop(this)
                // Persist power-off so tile/notification taps sync when MainActivity is gone.
                EqPreferencesManager(this).savePowerState(false)
                setDpRunning(false)
                if (intent?.getBooleanExtra(EXTRA_SILENT_TOAST, false) != true)
                    showDpStateToast(started = false)
                sendBroadcast(Intent(ACTION_EQ_STOPPED).setPackage(packageName))
                // Service stays foreground as "Offline + Turn On" (loops via ACTION_AUTO_START).
                updateNotification()
                scheduleNotificationSettle()
                return START_STICKY
            }
            ACTION_START_FROM_TILE -> {
                Log.d(TAG, "ACTION_START_FROM_TILE — toggle requested, dynamicsManager.isActive=${dynamicsManager.isActive}")
                if (!safeStartForeground()) return START_NOT_STICKY
                EqPreferencesManager(this).let { p ->
                    if (p.usesSessionProcessing()) {
                        // Session mode: the tile toggles the per-app effects, never a global DP.
                        val on = !p.getPowerState()
                        p.savePowerState(on)
                        sessionEffects?.setArmed(on)
                        showDpStateToast(started = on)
                        sendBroadcast(Intent(if (on) ACTION_EQ_STARTED else ACTION_EQ_STOPPED).setPackage(packageName))
                        updateNotification()
                        return START_STICKY
                    }
                }
                if (dynamicsManager.isActive) {
                    // Tile tap while running — toggle off, service stays alive for Turn On.
                    manualOverrideDeviceKey = null
                    dynamicsManager.stop()
                    // Reverb and virtual surround included — power off is the master switch (issue #127).
                    sessionEffects?.releaseAll()
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) VirtualSurroundService.stop(this)
                    EqPreferencesManager(this).savePowerState(false)
                    setDpRunning(false)
                    showDpStateToast(started = false)
                    sendBroadcast(Intent(ACTION_EQ_STOPPED).setPackage(packageName))
                    updateNotification()
                    return START_STICKY
                }
                val eq = loadPersistedParametricEq()
                if (eq != null) {
                    manualOverrideDeviceKey = lastDeviceKey ?: overridePending
                    // Configure DP from prefs first — tile start == FAB tap.
                    val p = EqPreferencesManager(this)
                    with(dynamicsManager) {
                        preampGainDb = p.getPreampGain()
                        autoGainEnabled = p.getAutoGainEnabled()
                        channelBalancePercent = p.getChannelBalancePercent()
                        leftChannelGainDb = p.getLeftChannelGainDb()
                        rightChannelGainDb = p.getRightChannelGainDb()
                        if (p.getChannelSideEqEnabled()) {
                            // CSE keeps the preamp per side on the channel gains, not the shared stage.
                            preampGainDb = 0f
                            leftChannelGainDb += p.getPreampLeft()
                            rightChannelGainDb += p.getPreampRight()
                        }
                        limiterEnabled = p.getLimiterEnabled()
                        limiterAttackMs = p.getLimiterAttack()
                        limiterReleaseMs = p.getLimiterRelease()
                        limiterRatio = p.getLimiterRatio()
                        limiterThresholdDb = p.getLimiterThreshold()
                        limiterPostGainDb = p.getLimiterPostGain()
                        mbcEnabled = p.getMbcEnabled()
                        mbcBandCount = p.getMbcBandCount()
                        curveBypassed = !p.getEqEnabled()
                    }
                    val cse = loadChannelSideEqs(p)
                    dynamicsManager.start(cse?.first ?: eq, cse?.second)
                    if (dynamicsManager.isActive) {
                        cse?.let { (l, r) -> dynamicsManager.updateFromEqualizers(l, r) }
                        p.savePowerState(true)
                        setDpRunning(true)
                        dpOutputKey = lastDeviceKey
                        syncSystemSoundBypassFromCurrent()
                        applyPersistedMbcConfig()
                        reapplyCurrentDeviceBinding()
                        if (dynamicsManager.isActive) {
                            showDpStateToast(started = true)
                            sendBroadcast(Intent(ACTION_EQ_STARTED).setPackage(packageName))
                        }
                        updateNotification()
                        // Re-attach reverb for the active routing mode (global → session 0).
                        sessionEffects?.applyReverbParamsToAll()
                    } else {
                        Log.w(TAG, "ACTION_START_FROM_TILE: dynamicsManager.start failed silently")
                    }
                } else {
                    Log.w(TAG, "ACTION_START_FROM_TILE: no persisted bands to start with")
                }
                return START_STICKY
            }
            ACTION_AUTO_START -> {
                Log.d(TAG, "ACTION_AUTO_START — boot/cold-open restore, dynamicsManager.isActive=${dynamicsManager.isActive}")
                if (!safeStartForeground()) return START_NOT_STICKY
                if (dynamicsManager.isActive) return START_STICKY
                EqPreferencesManager(this).let { p ->
                    if (p.usesSessionProcessing()) {
                        // Session mode has no global DP — "on" arms the per-app effects.
                        p.savePowerState(true)
                        sessionEffects?.setArmed(true)
                        sendBroadcast(Intent(ACTION_EQ_STARTED).setPackage(packageName))
                        updateNotification()
                        return START_STICKY
                    }
                }
                startGlobalDpFromPrefs()
                return START_STICKY
            }
            ACTION_ATTACH_SESSION -> {
                if (!safeStartForeground()) return START_NOT_STICKY
                val sessionId = intent.getIntExtra(EXTRA_SESSION_ID, 0)
                val pkg = intent.getStringExtra(EXTRA_PACKAGE_NAME).orEmpty()
                sessionEffects?.attach(sessionId, pkg)
                // Foreign effect-control session = contested session 0 — re-verify the global DP.
                watchdogHandler.postDelayed({ verifyAndReclaimGlobalDp() }, 300)
                return START_STICKY
            }
            ACTION_DETACH_SESSION -> {
                val sessionId = intent.getIntExtra(EXTRA_SESSION_ID, 0)
                sessionEffects?.detach(sessionId)
                watchdogHandler.postDelayed({ verifyAndReclaimGlobalDp() }, 300)
                // No stopSelf — lifecycle is owned by the EQ on/off flow.
                return START_STICKY
            }
            ACTION_APPLY_REVERB -> {
                if (!safeStartForeground()) return START_NOT_STICKY
                val attached = sessionEffects?.applyReverbParamsToAll() ?: true
                if (!attached && intent?.getBooleanExtra(EXTRA_REVERB_TOGGLED_ON, false) == true) {
                    android.widget.Toast.makeText(this, R.string.reverb_unavailable, android.widget.Toast.LENGTH_LONG).show()
                }
                return START_STICKY
            }
            ACTION_RELEASE_DETECTED -> {
                if (!safeStartForeground()) return START_NOT_STICKY
                sessionEffects?.releaseDetected()
                return START_STICKY
            }
            ACTION_APPLY_BYPASS_PREF -> {
                if (!safeStartForeground()) return START_NOT_STICKY
                syncSystemSoundBypassFromCurrent()
                return START_STICKY
            }
            ACTION_PLAYBACK_DETECTED -> {
                if (!safeStartForeground()) return START_NOT_STICKY
                // At boot the listener reaches us long before BOOT_COMPLETED does.
                restoreDpIfPowerOn("Playback detected")
                val bundle = intent.getBundleExtra(EXTRA_DETECTED_BUNDLE)
                val detected = mutableMapOf<String, Set<Int>>()
                var playingNow: Set<String> = emptySet()
                if (bundle != null) {
                    for (key in bundle.keySet()) {
                        if (key == EXTRA_PLAYING_PACKAGES_KEY) {
                            playingNow = bundle.getStringArray(key)?.toSet().orEmpty()
                            continue
                        }
                        val ints = bundle.getIntArray(key) ?: continue
                        detected[key] = ints.toSet()
                    }
                }
                sessionEffects?.observeDetectedPlayback(detected, playingNow)
                onPlayingPackagesChanged(playingNow)
                currentPlayingPackages = playingNow
                // App bindings in System-wide mode: a playing bound app drives (or bypasses) the global DP.
                if (routeCoordinator?.onPlayingAppsChanged(playingNow) == true) {
                    reapplyCurrentDeviceBinding()
                    applyProcessingState()
                    updateNotification()
                }
                return START_STICKY
            }
            ACTION_APPLY_ROUTING_MODE -> {
                if (!safeStartForeground()) return START_NOT_STICKY
                // Session-based never runs a parallel session-0 instance — stop the global DP.
                val prefs = EqPreferencesManager(this)
                if (prefs.usesSessionProcessing()) {
                    routeCoordinator?.endAppOverride()
                    dynamicsManager.stop()
                    setDpRunning(false)
                    // Virtual surround's mute effects would share the per-app DPs' sessions.
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) VirtualSurroundService.stop(this)
                    // Silent stop (mode flip, not a power tap); power state stays and arms the per-app effects below.
                    sendBroadcast(
                        Intent(ACTION_EQ_STOPPED)
                            .setPackage(packageName)
                            .putExtra(EXTRA_SILENT_STOP, true),
                    )
                    updateNotification()
                } else {
                    // Back to System-wide: the routed device's binding drives the preset again, and power on restarts the global DP.
                    reapplyCurrentDeviceBinding(force = true)
                    routeCoordinator?.onPlayingAppsChanged(currentPlayingPackages, force = true)
                    if (prefs.getPowerState() && !dynamicsManager.isActive) {
                        startService(Intent(this, EqService::class.java).setAction(ACTION_AUTO_START))
                    }
                    updateNotification()
                }
                // Handles both entering (attach) and leaving (release) Session-based reverb.
                sessionEffects?.applyReverbParamsToAll()
                // onRoutingModeChanged releases/re-attaches per-session DPs independently of reverbs.
                sessionEffects?.onRoutingModeChanged()
                if (prefs.getOutputSessionCompatibility()) {
                    setDpRunning(prefs.getPowerState())
                    sendBroadcast(Intent(if (prefs.getPowerState()) ACTION_EQ_STARTED else ACTION_EQ_STOPPED)
                        .setPackage(packageName))
                }
                updateNotification()
                // System-wide: MainActivity owns the EQ instance — no auto-start here.
                return START_STICKY
            }
        }

        if (!safeStartForeground()) return START_NOT_STICKY
        // null intent = OS restarted the killed STICKY service — restore the DP if power was on.
        if (intent == null) restoreDpIfPowerOn("STICKY restart")
        return START_STICKY
    }

    fun startEq(eq: ParametricEqualizer): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return false
        if (EqPreferencesManager(this).usesSessionProcessing()) {
            EqPreferencesManager(this).savePowerState(true)
            sessionEffects?.setArmed(true)
            setDpRunning(true)
            safeStartForeground()
            return true
        }
        manualOverrideDeviceKey = lastDeviceKey ?: overridePending
        dynamicsManager.curveBypassed = !EqPreferencesManager(this).getEqEnabled()
        dynamicsManager.start(eq)
        val active = dynamicsManager.isActive
        setDpRunning(active)
        if (active) dpOutputKey = lastDeviceKey
        if (active) {
            syncSystemSoundBypassFromCurrent()
            // Warm start: the monitor won't re-emit the same key — apply the binding explicitly.
            reapplyCurrentDeviceBinding()
            safeStartForeground()
            scheduleNotificationSettle()
            // Attach reverb for the current routing mode; no-op unless toggled on.
            sessionEffects?.applyReverbParamsToAll()
        }
        return active
    }

    /** Apply the routed device's binding after every DP start — the monitor's same-key short-circuit won't re-emit. */
    private fun reapplyCurrentDeviceBinding(force: Boolean = false) {
        val key = lastDeviceKey ?: return
        val label = lastDeviceLabel ?: ""
        routeCoordinator?.onRouteChange(AudioRoutingMonitor.RouteChange(key, label), force)
        // Disable/recovery lifecycle only — no physical output changed here.
        handleDeviceRouteLifecycle(key, recreateOnActive = false)
    }

    /** Output key the live DP was created on; a route event for the same key must not rebuild it. */
    @Volatile
    private var dpOutputKey: String? = null

    private var lastRestoreAttemptMs = 0L

    /** Power on but no DP (early boot, process restart): restore via AUTO_START, at most every 30 s. */
    private fun restoreDpIfPowerOn(reason: String) {
        if (dynamicsManager.isActive || disabledByDevice) return
        val p = EqPreferencesManager(this)
        if (!p.getPowerState() || p.usesSessionProcessing()) return
        val now = System.currentTimeMillis()
        if (now - lastRestoreAttemptMs < 30_000L) return
        lastRestoreAttemptMs = now
        Log.i(TAG, "$reason with power on — restoring DP via AUTO_START")
        startService(Intent(this, EqService::class.java).setAction(ACTION_AUTO_START))
    }

    /** True while DP is detached by a "Disable EQ" binding; powerOn stays true for auto-resume. */
    @Volatile
    private var disabledByDevice = false
    val isDisabledByDevice: Boolean get() = disabledByDevice

    // A user-started EQ overrides the current device's Disable-EQ binding until the route changes; pending = claim the first reported device.
    @Volatile
    private var manualOverrideDeviceKey: String? = null
    private val overridePending = "__pending__"

    /** Device-driven global-DP lifecycle: Disable-EQ detach, route-change recreate ([recreateOnActive]), auto-resume. */
    private fun handleDeviceRouteLifecycle(deviceKey: String, recreateOnActive: Boolean) {
        val prefs = EqPreferencesManager(this)
        // Session-based routing doesn't use the global DP at all.
        if (prefs.usesSessionProcessing()) return
        if (!prefs.getDeviceAutoSwitchEnabled()) return
        val binding = prefs.getDeviceBindingSmart(deviceKey, lastDeviceLabel ?: "")
        val isDisable = binding?.presetName == EqPreferencesManager.DEVICE_PRESET_DISABLED
        if (manualOverrideDeviceKey == overridePending) manualOverrideDeviceKey = deviceKey
        if (recreateOnActive && deviceKey != manualOverrideDeviceKey) manualOverrideDeviceKey = null
        when {
            isDisable && manualOverrideDeviceKey == deviceKey -> {
                disabledByDevice = false
                Log.d(TAG, "Device '$deviceKey' bound to Disable EQ — kept on by manual override")
            }
            isDisable -> {
                if (dynamicsManager.isActive) {
                    dynamicsManager.stop()
                    setDpRunning(false)
                    disabledByDevice = true
                    // Silent stop: sync MainActivity FAB without a toast.
                    sendBroadcast(
                        Intent(ACTION_EQ_STOPPED)
                            .setPackage(packageName)
                            .putExtra(EXTRA_SILENT_STOP, true),
                    )
                    updateNotification()
                    showDisabledByDeviceToast()
                    Log.d(TAG, "Device '$deviceKey' bound to Disable EQ — DP detached")
                } else if (prefs.getPowerState()) {
                    // DP already off with power on — still mark so the next non-disable device auto-resumes (issue #91).
                    disabledByDevice = true
                }
            }
            dynamicsManager.isActive -> {
                disabledByDevice = false
                // Rebuild only on a real output change.
                if (recreateOnActive && deviceKey != dpOutputKey) {
                    if (dynamicsManager.reattachActive()) {
                        dpOutputKey = deviceKey
                        applyPersistedMbcConfig()
                        syncSystemSoundBypassFromCurrent()
                        updateNotification()
                        Log.d(TAG, "Route change → recreated global DP on new output")
                    }
                }
            }
            prefs.getPowerState() && disabledByDevice -> {
                // Non-disable device after a Disable detach: resume in-process; a self-sent FGS start is refused while the app is in the background (issue #136).
                disabledByDevice = false
                try { startForeground(NOTIFICATION_ID, buildNotification()) } catch (e: Exception) {
                    Log.w(TAG, "Resume: startForeground refused (${e.javaClass.simpleName}) — continuing")
                }
                val resumed = startGlobalDpFromPrefs()
                Log.d(TAG, "Non-disable device '$deviceKey' routed in — resuming DP: $resumed")
            }
        }
    }

    fun updateEq(eq: ParametricEqualizer) {
        if (EqPreferencesManager(this).usesSessionProcessing()) {
            refreshSessionProcessing()
            return
        }
        dynamicsManager.updateFromEqualizer(eq)
    }

    fun updateEqPerChannel(leftEq: ParametricEqualizer, rightEq: ParametricEqualizer) {
        if (EqPreferencesManager(this).usesSessionProcessing()) {
            refreshSessionProcessing()
            return
        }
        dynamicsManager.updateFromEqualizers(leftEq, rightEq)
    }

    /** EQ toggle (pref already saved). */
    fun setEqEnabled(enabled: Boolean) = applyProcessingState()

    fun updateMbc(bands: List<DynamicsProcessingManager.MbcBandParams>, crossovers: FloatArray) {
        dynamicsManager.applyMbcBands(bands, crossovers)
    }

    /** Load persisted MBC bands + crossovers into the live DP — prefs-driven so it runs on cold start. */
    fun applyPersistedMbcConfig() {
        if (!dynamicsManager.isActive) return
        if (!dynamicsManager.mbcEnabled) return
        val p = EqPreferencesManager(this)
        // Volume compensation: thresholds track the media volume when enabled.
        dynamicsManager.mbcThresholdOffsetDb =
            if (p.getMbcVolumeCompEnabled()) currentVolumeAttenuationDb() else 0f
        val bandCount = dynamicsManager.mbcBandCount
        val bands = (0 until bandCount).map { i ->
            DynamicsProcessingManager.MbcBandParams(
                enabled = p.getMbcBandEnabled(i),
                attackMs = p.getMbcBandAttack(i),
                releaseMs = p.getMbcBandRelease(i),
                ratio = p.getMbcBandRatio(i),
                thresholdDb = p.getMbcBandThreshold(i),
                kneeDb = p.getMbcBandKnee(i),
                noiseGateDb = p.getMbcBandNoiseGate(i),
                expanderRatio = p.getMbcBandExpander(i),
                preGainDb = p.getMbcBandPreGain(i),
                postGainDb = p.getMbcBandPostGain(i),
            )
        }
        val crossovers = FloatArray(maxOf(0, bandCount - 1)) { i ->
            p.getMbcCrossover(i, MBC_DEFAULT_CUTOFFS.getOrElse(i) { 1000f })
        }
        dynamicsManager.applyMbcBands(bands, crossovers)
    }

    /** ParametricEqualizer from the persisted bands JSON; null when unusable. */
    /** Saved L/R curves + shared overlay for a Channel Side EQ service start; null when off or unsaved. */
    private fun loadChannelSideEqs(p: EqPreferencesManager): Pair<ParametricEqualizer, ParametricEqualizer>? {
        if (!p.getChannelSideEqEnabled()) { com.bearinmind.equalizer314.dsp.ParametricToDpConverter.overlayEq = null; return null }
        val left = ParametricEqualizer().also { it.isEnabled = true }
        val right = ParametricEqualizer().also { it.isEnabled = true }
        if (!p.restoreLeftBands(left) || !p.restoreRightBands(right)) return null
        val shared = ParametricEqualizer().also { it.isEnabled = true }
        com.bearinmind.equalizer314.dsp.ParametricToDpConverter.overlayEq =
            if (p.restoreSharedBands(shared) && shared.getBandCount() > 0) shared else null
        return Pair(left, right)
    }

    private fun loadPersistedParametricEq(): ParametricEqualizer? {
        // Simple mode plays its 10 bars; "bands" holds the hidden advanced EQ.
        val p = EqPreferencesManager(this)
        if (p.isSimpleModeActive()) {
            return EqPreferencesManager.simpleEqFor(runCatching { p.getSimpleEqGains() }.getOrNull() ?: FloatArray(0))
        }
        val prefs = getSharedPreferences("eq_settings", Context.MODE_PRIVATE)
        val str = runCatching { prefs.getString("bands", null) }.getOrNull() ?: return null
        return runCatching {
            com.bearinmind.equalizer314.state.EqPreferencesManager.eqFromBands(org.json.JSONArray(str))
        }.getOrNull()
    }

    /** Android drops rate-limited notify() calls — one settle re-post (1200ms) self-heals. */
    private val notifSettleHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val notifSettleRunnable = Runnable { updateNotification() }
    private fun scheduleNotificationSettle() {
        notifSettleHandler.removeCallbacks(notifSettleRunnable)
        notifSettleHandler.postDelayed(notifSettleRunnable, 1200L)
    }

    /** Re-post the notification with current state; public for outside refreshes. */
    fun updateNotification() {
        val nm = getSystemService(NotificationManager::class.java)
        // Issue #58: hide-while-off drops foreground + cancels; TV Mode pins the notification.
        val tvModeOn = com.bearinmind.equalizer314.remote.TvRemoteHub.getMode(this) !=
            com.bearinmind.equalizer314.remote.TvRemoteHub.MODE_OFF
        val prefs = EqPreferencesManager(this)
        // Paused by a Disable-EQ device with power on: stay foreground so the next device can resume it (issue #136).
        val waitingForDevice = disabledByDevice && prefs.getPowerState()
        if (!tvModeOn && !dynamicsManager.isActive && !waitingForDevice && prefs.getHideNotificationWhenOff()) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N)
                    stopForeground(STOP_FOREGROUND_REMOVE)
                else @Suppress("DEPRECATION") stopForeground(true)
            } catch (_: Exception) {}
            nm.cancel(NOTIFICATION_ID)
            return
        }
        nm.notify(NOTIFICATION_ID, buildNotification())
    }

    override fun onDestroy() {
        sessionPrefStores.forEach { it.unregisterOnSharedPreferenceChangeListener(sessionPrefListener) }
        if (sessionUpdateThread.isInitialized()) {
            sessionUpdateHandler.removeCallbacksAndMessages(null)
            sessionUpdateThread.value.quitSafely()
        }
        stopWatchdog()
        watchdogHandler.removeCallbacks(systemSoundRecheck)
        watchdogHandler.removeCallbacks(mediaStartRewrite)
        try { unregisterReceiver(volumeReceiver) } catch (_: Exception) {}
        try { unregisterReceiver(routePresetReceiver) } catch (_: Exception) {}
        try {
            getSystemService(AudioManager::class.java)
                ?.unregisterAudioPlaybackCallback(systemSoundCallback)
        } catch (_: Exception) {}
        stopRouteSelectionWatcher()
        stopLegacyRouteWatcher()
        routingMonitor?.stop()
        routingMonitor = null
        routeCoordinator = null
        sessionEffects?.releaseAll()
        sessionEffects = null
        dynamicsManager.stop()
        // Keep the QS tile flag in sync across process death.
        setDpRunning(false)
        Log.d(TAG, "EqService destroyed")
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notif_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.notif_channel_desc)
                setShowBadge(false)
            }
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPending = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val prefs = EqPreferencesManager(this)
        // Notification mirrors live DP state; in Session mode "on" means the per-app effects are armed.
        val isOn = dynamicsManager.isActive || (prefs.usesSessionProcessing() && prefs.getPowerState())
        val toggleIntent = Intent(this, EqService::class.java).apply {
            action = if (isOn) ACTION_STOP else ACTION_AUTO_START
        }
        // Distinct requestCodes so Android doesn't collapse the PendingIntents.
        val togglePending = PendingIntent.getService(
            this, if (isOn) 1 else 2, toggleIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val audioManager = getSystemService(AudioManager::class.java)
        val currentVol = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
        val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val volumePercent = if (maxVol > 0) (currentVol * 100 / maxVol) else 0

        val title = when (com.bearinmind.equalizer314.remote.TvRemoteHub.getMode(this)) {
            com.bearinmind.equalizer314.remote.TvRemoteHub.MODE_SERVER -> getString(R.string.notif_title_remote_controlled)
            com.bearinmind.equalizer314.remote.TvRemoteHub.MODE_CLIENT -> getString(R.string.notif_title_remote)
            else -> getString(if (isOn) R.string.notif_title_online else R.string.notif_title_offline)
        }
        val actionLabel = getString(if (isOn) R.string.turn_off else R.string.turn_on)
        val volumeLine = getString(R.string.notif_volume, volumePercent)

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_nav_equalizer)
            .setContentTitle(title)
            .setContentIntent(openPending)
            .setOngoing(true)
            .setSilent(true)
            .addAction(R.drawable.ic_nav_power, actionLabel, togglePending)

        // BigText body: preset + device on both Online and Offline.
        val routingMode = prefs.getAudioRoutingMode()
        val activePresetName = prefs.getPresetName()
        // Only names backed by custom_presets count — other labels display as "none".
        val customPresetsPrefs = getSharedPreferences("custom_presets", Context.MODE_PRIVATE)
        val isRealPreset = activePresetName.isNotBlank() &&
            customPresetsPrefs.contains("preset_$activePresetName")
        val presetDisplay = when {
            !isRealPreset -> getString(R.string.notif_none)
            prefs.isLiveStateEditedFrom(activePresetName) -> getString(R.string.notif_edited, activePresetName)
            else -> activePresetName
        }
        // Three lines — Mode (Session/Device/System), Preset, Device.
        val appPreset = sessionEffects?.getCurrentDrivingPreset()
        val appAttached = sessionEffects?.isDrivingPresetAttached() == true
        val appliedApp = prefs.getAppliedAppPreset()
        val deviceBinding = lastDeviceKey?.let { prefs.getDeviceBinding(it) }
        val deviceDrivesPreset = routingMode != 1 &&
            deviceBinding != null &&
            deviceBinding.presetName == activePresetName
        val mode = when {
            routingMode == 1 -> getString(R.string.notif_mode_session)
            appliedApp != null -> getString(R.string.notif_mode_app)
            deviceDrivesPreset -> getString(R.string.notif_mode_device)
            else -> getString(R.string.notif_mode_system)
        }
        val presetForDisplay = when {
            routingMode != 1 && appliedApp == EqPreferencesManager.DEVICE_PRESET_DISABLED -> getString(R.string.notif_eq_disabled)
            routingMode != 1 -> presetDisplay
            appPreset == EqPreferencesManager.DEVICE_PRESET_DISABLED -> getString(R.string.notif_eq_disabled)
            appPreset == null -> getString(R.string.notif_none)
            appAttached -> appPreset
            else -> getString(R.string.notif_not_attached, appPreset)
        }
        val modeLine = getString(R.string.notif_mode_line, mode)
        val presetLine = getString(R.string.notif_preset_line, presetForDisplay)
        val deviceLine = getString(R.string.notif_device_line, lastDeviceLabel ?: "—")
        // User-selected info lines, in the user's order (issue #65).
        val lines = mutableListOf<String>()
        for (key in prefs.getNotifLineOrder()) when (key) {
            "volume" -> if (prefs.getNotifShowVolume()) lines.add(volumeLine)
            "mode" -> if (prefs.getNotifShowMode()) lines.add(modeLine)
            "preset" -> if (prefs.getNotifShowPreset()) lines.add(presetLine)
            "device" -> if (prefs.getNotifShowDevice()) lines.add(deviceLine)
        }
        builder.setContentText(lines.firstOrNull() ?: "")
        if (lines.isNotEmpty()) {
            builder.setStyle(NotificationCompat.BigTextStyle().bigText(lines.joinToString("\n")))
        }

        return builder.build()
    }
}
