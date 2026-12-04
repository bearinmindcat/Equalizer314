package com.bearinmind.equalizer314.audio

import android.content.Context
import android.media.AudioManager
import android.media.audiofx.AudioEffect
import android.media.audiofx.DynamicsProcessing
import android.media.audiofx.EnvironmentalReverb
import android.os.Build
import android.util.Log
import java.util.UUID
import com.bearinmind.equalizer314.dsp.ParametricEqualizer
import com.bearinmind.equalizer314.dsp.ParametricToDpConverter
import com.bearinmind.equalizer314.state.EqPreferencesManager
import org.json.JSONArray
import org.json.JSONObject

/** Per-app DynamicsProcessing instances: OPEN session → attach the bound preset's DP, CLOSE → release; unbound sessions fall through to session 0. */
class SessionEffectManager(private val context: Context) {

    /** How the session was learned: BROADCAST (app's effect-control broadcast, authoritative) or DETECTED (NLS + dump-parse). */
    enum class AttachSource { BROADCAST, DETECTED }

    /** Known session for the "Now playing" panel; [isPlaying] drives the speaker pulse. */
    data class ActiveSession(
        val sessionId: Int,
        val packageName: String,
        val presetName: String?,
        val source: AttachSource,
        val isPlaying: Boolean = false,
    )

    private val sessions = mutableMapOf<Int, DynamicsProcessing>()
    private data class Layout(val bands: Int, val mbcBands: Int, val interleave: Boolean, val frameMs: Float)
    private val layouts = mutableMapOf<Int, Layout>()
    // Insert reverb via the low-level AudioEffect ctor (the SDK ctor gives the silent auxiliary variant).
    private val reverbs = mutableMapOf<Int, AudioEffect>()

    // Hidden AudioEffect ctor reached by reflection; null when blocked (reverb then doesn't attach).
    private val insertReverbCtor: java.lang.reflect.Constructor<*>? by lazy {
        try {
            AudioEffect::class.java.getDeclaredConstructor(
                UUID::class.java, UUID::class.java,
                Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
            ).apply { isAccessible = true }
        } catch (t: Throwable) {
            Log.w(TAG, "Insert-reverb ctor reflection unavailable: ${t.message}")
            null
        }
    }
    // setParameter(int[], short[]) is the only overload still reflection-accessible under hidden-API enforcement.
    private val setParamArr: java.lang.reflect.Method? by lazy {
        try {
            AudioEffect::class.java.getDeclaredMethod(
                "setParameter", IntArray::class.java, ShortArray::class.java,
            ).apply { isAccessible = true }
        } catch (t: Throwable) {
            Log.w(TAG, "setParameter(int[], short[]) unavailable: ${t.message}")
            null
        }
    }
    // The engine's capabilities never change mid-process, so the throwaway probe effect is built once.
    @Volatile private var reverbEngineProbed = false
    private val sessionInfo = mutableMapOf<Int, ActiveSession>()
    /** Detected (package, sessionId) pairs — diffed so attach/detach fires only on transitions. */
    private val detectedKeys = mutableSetOf<Pair<String, Int>>()
    /** Packages currently in STATE_PLAYING — feeds the speaker pulse. */
    private var playingPackages: Set<String> = emptySet()
    private val eqPrefs = EqPreferencesManager(context)

    @Synchronized
    fun getActiveSessions(): List<ActiveSession> = sessionInfo.values.toList()

    /** Bound preset of the first playing bound session; null outside Session mode or when none. */
    @Synchronized
    fun getCurrentDrivingPreset(): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return null
        if (eqPrefs.getAudioRoutingMode() != 1) return null
        return sessionInfo.values
            .firstOrNull { it.packageName in playingPackages && !it.presetName.isNullOrBlank() }
            ?.presetName
    }

    /** Rebuild every active session of [packageName] so a binding edit hits the live DP (reverbs untouched). */
    @Synchronized
    fun reapplyBindingFor(packageName: String) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
        if (!eqPrefs.usesSessionProcessing()) return
        // Snapshot first — attach() will mutate sessionInfo.
        val affected = sessionInfo.values
            .filter { it.packageName == packageName }
            .toList()
        for (entry in affected) {
            attach(entry.sessionId, entry.packageName, entry.source)
        }
        if (affected.isNotEmpty()) {
            Log.d(TAG, "reapplyBindingFor($packageName) rebuilt ${affected.size} session(s)")
        }
    }

    /** Update already attached effects without a power cycle; structural changes rebuild only that session. */
    @Synchronized
    fun refreshActiveEffects() {
        if (!eqPrefs.usesSessionProcessing()) return
        for (entry in sessionInfo.values.toList()) {
            attach(entry.sessionId, entry.packageName, entry.source)
        }
        Log.d(TAG, "refreshActiveEffects: ${sessions.size} effect(s) updated")
    }

    /** Whether the driving session actually carries a DP; false when it is only tracked (no usable session id). */
    @Synchronized
    fun isDrivingPresetAttached(): Boolean {
        val s = sessionInfo.values
            .firstOrNull { it.packageName in playingPackages && !it.presetName.isNullOrBlank() } ?: return false
        return sessions.containsKey(s.sessionId)
    }

    private fun notifySessionsChanged() {
        drivingPresetName = getCurrentDrivingPreset()
        drivingPresetAttached = isDrivingPresetAttached()
        visualizerSessionId = if (eqPrefs.getOutputSessionCompatibility()) {
            sessionInfo.values.firstOrNull {
                it.packageName in playingPackages && sessions.containsKey(it.sessionId)
            }?.sessionId ?: 0
        } else 0
        context.sendBroadcast(
            android.content.Intent(ACTION_SESSIONS_CHANGED)
                .setPackage(context.packageName),
        )
    }

    @Synchronized
    fun attach(
        sessionId: Int,
        packageName: String,
        source: AttachSource = AttachSource.BROADCAST,
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
        // BROADCAST needs a real session id; DETECTED may carry synthetic negative ids (UI-only).
        if (source == AttachSource.BROADCAST && sessionId <= 0) return

        // Remember the package even without a binding — Channel Input lists it.
        eqPrefs.rememberSeenApp(packageName)

        val binding = eqPrefs.getAppBinding(packageName)
        val existing = sessionInfo[sessionId]

        // BROADCAST is authoritative — a DETECTED observation never overrides it.
        if (existing != null &&
            existing.source == AttachSource.BROADCAST &&
            source == AttachSource.DETECTED
        ) {
            Log.d(TAG, "DETECTED arrived for session=$sessionId pkg=$packageName but BROADCAST owns it — skipping")
            return
        }

        // Track before the routing-mode gate so "Now playing" works in System-wide too.
        sessionInfo[sessionId] = ActiveSession(
            sessionId, packageName, binding?.presetName, source,
            isPlaying = playingPackages.contains(packageName),
        )
        notifySessionsChanged()

        // DP / reverb attachment is Session-based only (mode 1).
        if (!eqPrefs.usesSessionProcessing()) {
            return
        }

        // Synthetic id = no real stream; skip attach.
        if (sessionId <= 0) return
        // Power off: the master switch covers per-app effects too — track for the UI, attach nothing.
        if (!eqPrefs.getPowerState()) return

        // Reverb is independent of the EQ binding — attach when the pipeline toggle is on.
        if (eqPrefs.isAudioEffectEnabled(EFFECT_REVERB_NAME)) {
            attachReverbLocked(sessionId)
        }

        val emulateGlobal = eqPrefs.getOutputSessionCompatibility() && eqPrefs.getAudioRoutingMode() != 1
        if (emulateGlobal) {
            val key = EqService.staticLastDeviceKey
            val disabledOutput = eqPrefs.getDeviceAutoSwitchEnabled() && key != null &&
                eqPrefs.getDeviceBinding(key)?.presetName == EqPreferencesManager.DEVICE_PRESET_DISABLED
            if (disabledOutput || eqPrefs.getAppliedAppPreset() == EqPreferencesManager.DEVICE_PRESET_DISABLED) {
                sessions.remove(sessionId)?.let { try { it.release() } catch (_: Throwable) {} }
                layouts.remove(sessionId)
                return
            }
        }
        if (!emulateGlobal && binding == null) {
            sessions.remove(sessionId)?.let { try { it.release() } catch (_: Throwable) {} }
            layouts.remove(sessionId)
            Log.d(TAG, "No binding for $packageName — tracking only (session=$sessionId source=$source)")
            return
        }
        if (!emulateGlobal && binding?.presetName == EqPreferencesManager.DEVICE_PRESET_DISABLED) {
            sessions.remove(sessionId)?.let { try { it.release() } catch (_: Throwable) {} }
            Log.d(TAG, "EQ disabled for $packageName — no DP on session $sessionId")
            return
        }

        val useLive = emulateGlobal || (eqPrefs.getOutputSessionCompatibility() &&
            binding?.presetName == eqPrefs.getPresetName())
        val loaded = if (useLive) loadLivePreset() else binding?.let { loadPreset(it.presetName) }
        if (loaded == null) {
            Log.w(TAG, "No usable EQ for $packageName (session=$sessionId)")
            return
        }

        try {
            val current = sessions[sessionId]
            val layout = layouts[sessionId]
            val chain = resolveChain(loaded.json)
            val mbcBands = if (chain.mbcEnabled) chain.mbcBands.size.coerceAtLeast(1) else 1
            if (current != null && layout != null &&
                layout.mbcBands == mbcBands && layout.frameMs == DynamicsProcessingManager.effectiveFrameMs &&
                layout.interleave == DynamicsProcessingManager.effectiveInterleave &&
                layout.bands == ParametricToDpConverter.numBands && current.hasControl()) {
                configureSessionDp(current, loaded, chain, layout.interleave)
                current.enabled = true
                return
            }
            sessions.remove(sessionId)?.let { try { it.release() } catch (_: Throwable) {} }
            layouts.remove(sessionId)
            val dp = createSessionDp(sessionId, loaded)
            sessions[sessionId] = dp
            Log.d(TAG, "Attached DP session=$sessionId pkg=$packageName live=$useLive preamp=${loaded.preampDb}dB source=$source")
            notifySessionsChanged()
        } catch (t: Throwable) {
            // Swallow construction failure — another EQ may own the session, or it closed.
            Log.w(TAG, "Could not attach DP to session $sessionId", t)
        }
    }

    /** Per detection snapshot: new pairs attach (DETECTED), vanished DETECTED pairs detach, isPlaying reconciled. */
    @Synchronized
    fun observeDetectedPlayback(
        detected: Map<String, Set<Int>>,
        playingNow: Set<String> = emptySet(),
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return

        playingPackages = playingNow

        val newPairs = mutableSetOf<Pair<String, Int>>()
        for ((pkg, sids) in detected) for (sid in sids) newPairs.add(pkg to sid)

        val added = newPairs - detectedKeys
        val removed = detectedKeys - newPairs

        for ((pkg, sid) in added) {
            attach(sid, pkg, AttachSource.DETECTED)
        }
        for ((_, sid) in removed) {
            // Detach only if still DETECTED — BROADCAST's CLOSE owns teardown otherwise.
            if (sessionInfo[sid]?.source == AttachSource.DETECTED) {
                detach(sid)
            }
        }

        detectedKeys.clear()
        detectedKeys.addAll(newPairs)

        // Reconcile isPlaying for every row; notify once if anything changed.
        var changed = false
        for ((sid, info) in sessionInfo.toMap()) {
            val nowPlaying = playingPackages.contains(info.packageName)
            if (info.isPlaying != nowPlaying) {
                sessionInfo[sid] = info.copy(isPlaying = nowPlaying)
                changed = true
            }
        }
        if (changed) notifySessionsChanged()
    }

    /** Session-mode power toggle: release per-session effects (tracking kept) or re-attach every tracked session. */
    @Synchronized
    fun setArmed(armed: Boolean) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
        if (!armed) {
            for ((_, dp) in sessions) { try { dp.release() } catch (_: Throwable) {} }
            sessions.clear()
            layouts.clear()
            for ((_, r) in reverbs) { try { r.release() } catch (_: Throwable) {} }
            reverbs.clear()
            notifySessionsChanged()
            Log.d(TAG, "Per-app effects released (power off)")
            return
        }
        for ((sid, info) in sessionInfo.toMap()) attach(sid, info.packageName, info.source)
    }

    /** Re-evaluate per-session DP attachment on a routing-mode change. */
    @Synchronized
    fun onRoutingModeChanged() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
        val isSessionBased = eqPrefs.usesSessionProcessing()
        if (!isSessionBased) {
            // Leaving Session-based: release per-session DPs, keep sessionInfo for the UI.
            for ((_, dp) in sessions) {
                try { dp.release() } catch (_: Throwable) {}
            }
            sessions.clear()
            layouts.clear()
            notifySessionsChanged()
            return
        }
        // Entering Session-based: re-attach DPs for every tracked session (attach is idempotent).
        for ((sid, info) in sessionInfo.toMap()) {
            attach(sid, info.packageName, info.source)
        }
    }

    /** Re-apply persisted reverb params everywhere; handles the toggle's attach/detach transitions. False when the phone refused to create a reverb. */
    @Synchronized
    fun applyReverbParamsToAll(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return true
        // Reverb follows the EQ's routing: per session in Session-based, session 0 in System-wide; power off keeps it off (issue #127).
        val reverbOn = eqPrefs.isAudioEffectEnabled(EFFECT_REVERB_NAME) && eqPrefs.getPowerState()
        if (!reverbOn) {
            for ((_, r) in reverbs) {
                try { r.release() } catch (_: Throwable) {}
            }
            reverbs.clear()
            return true
        }
        val sessionMode = eqPrefs.usesSessionProcessing()
        val wanted: Set<Int> = if (sessionMode) {
            sessionInfo.keys.filter { it > 0 }.toSet()
        } else {
            setOf(GLOBAL_REVERB_SESSION)
        }
        // Release reverbs that no longer belong so global and per-session never run at once.
        for (sid in reverbs.keys.filter { it !in wanted }) {
            reverbs.remove(sid)?.let { try { it.release() } catch (_: Throwable) {} }
        }
        // Attach any that are missing.
        var allAttached = true
        for (sid in wanted) {
            if (sid !in reverbs && !attachReverbLocked(sid)) allAttached = false
        }
        // Push current params into every attached reverb.
        for ((_, r) in reverbs) {
            try { configureReverb(r) } catch (t: Throwable) {
                Log.w(TAG, "Reverb param push failed", t)
            }
        }
        return allAttached
    }

    /** False when the reverb couldn't be created (phones whose audio HAL has no insert reverb, issues #142/#153). */
    private fun attachReverbLocked(sessionId: Int): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return true
        // Allow session 0 (global output mix); only reject negative/synthetic ids.
        if (sessionId < 0) return true
        if (sessionId in reverbs) return true
        reverbs.remove(sessionId)?.let {
            try { it.release() } catch (_: Throwable) {}
        }
        try {
            // INSERT reverb impl — the SDK ctor's auxiliary variant only hears attachAuxEffect sends (silent system-wide).
            val ctor = insertReverbCtor ?: run {
                Log.w(TAG, "Insert reverb unavailable (reflection blocked) — session=$sessionId")
                return false
            }
            val fx = ctor.newInstance(
                EFFECT_TYPE_NULL_UUID, INSERT_ENV_REVERB_UUID, Integer.MAX_VALUE, sessionId,
            ) as AudioEffect
            probeReverbEngine()
            configureReverb(fx)
            fx.enabled = true
            reverbs[sessionId] = fx
            Log.d(TAG, "Attached INSERT reverb session=$sessionId")
            return true
        } catch (t: Throwable) {
            Log.w(TAG, "Could not attach reverb to session $sessionId", t)
            return false
        }
    }

    /** AOSP's reverb accepts then drops reflections/reverb delay and our insert can't be read back — probe a throwaway EnvironmentalReverb on an unused session (same engine, public getters). */
    private fun probeReverbEngine() {
        if (reverbEngineProbed) return
        reverbEngineProbed = true
        val supported = try {
            val sid = context.getSystemService(AudioManager::class.java)?.generateAudioSessionId()
                ?: AudioManager.ERROR
            if (sid == AudioManager.ERROR) return
            val probe = EnvironmentalReverb(0, sid)
            try {
                probe.reflectionsDelay = PROBE_DELAY_MS
                val kept = probe.reflectionsDelay == PROBE_DELAY_MS
                probe.roomLevel = (eqPrefs.getReverbRoomLevelDb() * 100f).coerceIn(-9000f, 0f).toInt().toShort()
                probe.reverbLevel = (eqPrefs.getReverbReverbLevelDb() * 100f).coerceIn(-9000f, 2000f).toInt().toShort()
                // Wet mix the engine derives from the pair: (room + reverb - 2000) mB mapped onto 0..100.
                Log.d(
                    TAG,
                    "Reverb engine check: accepts roomLevel=${probe.roomLevel} reverbLevel=${probe.reverbLevel} mB, " +
                        "wet=${wetPercent(probe.roomLevel.toInt(), probe.reverbLevel.toInt())}%, reflections kept=$kept",
                )
                kept
            } finally {
                try { probe.release() } catch (_: Throwable) {}
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Reverb engine probe failed: ${(t.cause ?: t).message}")
            return
        }
        eqPrefs.saveReverbExtraParamsSupported(supported)
    }

    /** Push persisted reverb prefs into [r], clamped to the documented ranges. */
    private fun configureReverb(fx: AudioEffect) {
        // Low-level setParameter with the public PARAM_* ids; each applied independently so one rejection can't abort the rest.
        val m = setParamArr
        fun invoke(name: String, paramId: Int, value: ShortArray) {
            if (m == null) { Log.w(TAG, "Reverb '$name': setParameter unavailable"); return }
            try {
                val status = m.invoke(fx, intArrayOf(paramId), value) as? Int ?: AudioEffect.SUCCESS
                if (status != AudioEffect.SUCCESS) Log.w(TAG, "Reverb '$name' set returned $status")
            } catch (t: Throwable) {
                Log.w(TAG, "Reverb '$name' rejected, skipping: ${(t.cause ?: t).message}")
            }
        }
        // Short-valued param → one short.
        fun setS(name: String, paramId: Int, value: Short) =
            invoke(name, paramId, shortArrayOf(value))
        // Int-valued param (ms) → low + high 16 bits, little-endian (4 bytes).
        fun setI(name: String, paramId: Int, value: Int) =
            invoke(name, paramId, shortArrayOf((value and 0xFFFF).toShort(), (value ushr 16).toShort()))
        // dB×100 = mB, %×10 = permille; clamped to what real engines accept (decay ≤ 7 s, reverbLevel ≤ 0).
        setS("roomLevel", EnvironmentalReverb.PARAM_ROOM_LEVEL,
            (eqPrefs.getReverbRoomLevelDb() * 100f).coerceIn(-9000f, 0f).toInt().toShort())
        setS("roomHFLevel", EnvironmentalReverb.PARAM_ROOM_HF_LEVEL,
            (eqPrefs.getReverbRoomHFLevelDb() * 100f).coerceIn(-9000f, 0f).toInt().toShort())
        setI("decayTime", EnvironmentalReverb.PARAM_DECAY_TIME,
            eqPrefs.getReverbDecayTimeMs().coerceIn(100f, 7000f).toInt())
        setS("decayHFRatio", EnvironmentalReverb.PARAM_DECAY_HF_RATIO,
            (eqPrefs.getReverbDecayHfRatio() * 1000f).coerceIn(100f, 2000f).toInt().toShort())
        setS("reflectionsLevel", EnvironmentalReverb.PARAM_REFLECTIONS_LEVEL,
            (eqPrefs.getReverbReflectionsLevelDb() * 100f).coerceIn(-9000f, 1000f).toInt().toShort())
        setI("reflectionsDelay", EnvironmentalReverb.PARAM_REFLECTIONS_DELAY,
            eqPrefs.getReverbReflectionsDelayMs().coerceIn(0f, 300f).toInt())
        // reverbLevel's documented ceiling is +2000 mB; clamping it at 0 capped the wet mix at 10%.
        setS("reverbLevel", EnvironmentalReverb.PARAM_REVERB_LEVEL,
            (eqPrefs.getReverbReverbLevelDb() * 100f).coerceIn(-9000f, 2000f).toInt().toShort())
        setI("reverbDelay", EnvironmentalReverb.PARAM_REVERB_DELAY,
            eqPrefs.getReverbDelayMs().coerceIn(0f, 100f).toInt())
        setS("diffusion", EnvironmentalReverb.PARAM_DIFFUSION,
            (eqPrefs.getReverbDiffusionPct() * 10f).coerceIn(0f, 1000f).toInt().toShort())
        setS("density", EnvironmentalReverb.PARAM_DENSITY,
            (eqPrefs.getReverbDensityPct() * 10f).coerceIn(0f, 1000f).toInt().toShort())
    }


    @Synchronized
    fun detach(sessionId: Int) {
        layouts.remove(sessionId)
        sessions.remove(sessionId)?.let { dp ->
            try { dp.release() } catch (_: Throwable) {}
            Log.d(TAG, "Detached DP from session $sessionId")
        }
        reverbs.remove(sessionId)?.let { r ->
            try { r.release() } catch (_: Throwable) {}
            Log.d(TAG, "Detached reverb from session $sessionId")
        }
        val removed = sessionInfo.remove(sessionId)
        // Clear from the detection set so it isn't re-detached later.
        if (removed != null) {
            detectedKeys.removeAll { it.second == sessionId }
            notifySessionsChanged()
        }
    }

    /** Release every DETECTED-source effect (BROADCAST entries keep their own CLOSE lifecycle). */
    @Synchronized
    fun releaseDetected() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
        val toDrop = sessionInfo.entries
            .filter { it.value.source == AttachSource.DETECTED }
            .map { it.key }
        if (toDrop.isEmpty()) return
        for (sid in toDrop) {
            layouts.remove(sid)
            sessions.remove(sid)?.let {
                try { it.release() } catch (_: Throwable) {}
            }
            reverbs.remove(sid)?.let {
                try { it.release() } catch (_: Throwable) {}
            }
            sessionInfo.remove(sid)
        }
        detectedKeys.clear()
        notifySessionsChanged()
        Log.d(TAG, "Released ${toDrop.size} DETECTED-source session(s)")
    }

    @Synchronized
    fun releaseAll() {
        layouts.clear()
        for ((_, dp) in sessions) {
            try { dp.release() } catch (_: Throwable) {}
        }
        sessions.clear()
        for ((_, r) in reverbs) {
            try { r.release() } catch (_: Throwable) {}
        }
        reverbs.clear()
        val hadInfo = sessionInfo.isNotEmpty()
        sessionInfo.clear()
        detectedKeys.clear()
        if (hadInfo) notifySessionsChanged()
    }

    /** Full-chain per-app DP from the preset's chain (global prefs as fallback) — same engine settings as session 0. */
    private fun createSessionDp(sessionId: Int, loaded: LoadedPreset): DynamicsProcessing {
        if (DynamicsProcessingManager.compatMode) {
            ParametricToDpConverter.setNumBands(DynamicsProcessingManager.COMPAT_BAND_COUNT)
        } else if (ParametricToDpConverter.numBands < 32 || ParametricToDpConverter.numBands > 128) {
            ParametricToDpConverter.setNumBands(127)
        }
        val bandCount = ParametricToDpConverter.numBands
        val frameMs = DynamicsProcessingManager.effectiveFrameMs
        ParametricToDpConverter.frameDurationMs = frameMs
        val chain = resolveChain(loaded.json)
        val mbcStageBands = if (chain.mbcEnabled) chain.mbcBands.size.coerceAtLeast(1) else 1

        fun build(interleave: Boolean): DynamicsProcessing {
            val config = DynamicsProcessing.Config.Builder(
                DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION,
                2, true, bandCount,
                true, mbcStageBands,
                interleave, if (interleave) bandCount else 0,
                true,
            ).setPreferredFrameDuration(frameMs).build()
            return DynamicsProcessing(Integer.MAX_VALUE, sessionId, config)
        }
        var interleave = DynamicsProcessingManager.effectiveInterleave
        val dp = try {
            build(interleave)
        } catch (t: Throwable) {
            if (!interleave) throw t
            interleave = false
            build(false)
        }

        try {
            configureSessionDp(dp, loaded, chain, interleave)
            dp.enabled = true
            layouts[sessionId] = Layout(bandCount, mbcStageBands, interleave, frameMs)
            return dp
        } catch (t: Throwable) {
            try { dp.release() } catch (_: Throwable) {}
            throw t
        }
    }

    private fun configureSessionDp(
        dp: DynamicsProcessing,
        loaded: LoadedPreset,
        chain: SessionChain,
        interleave: Boolean,
    ) {
        // Stage order matches the global DP: limiter -> MBC -> EQ -> gain.
        val limiter = DynamicsProcessing.Limiter(
            chain.limiterEnabled, chain.limiterEnabled, 0,
            chain.limiterAttack, chain.limiterRelease, chain.limiterRatio,
            chain.limiterThreshold, chain.limiterPostGain,
        )
        dp.setLimiterByChannelIndex(0, limiter)
        dp.setLimiterByChannelIndex(1, limiter)
        if (chain.mbcEnabled) {
            DynamicsProcessingManager.writeMbcBands(dp, chain.mbcBands, chain.crossovers, 0f)
        } else {
            val dummy = DynamicsProcessingManager.mbcPassthroughBand()
            dp.setMbcBandByChannelIndex(0, 0, dummy)
            dp.setMbcBandByChannelIndex(1, 0, dummy)
        }

        // The preset's own shared (CSE) bands, passed explicitly so the global overlay is never touched off the main thread.
        val overlay = loaded.json.optJSONArray("sharedBands")?.let { EqPreferencesManager.eqFromBands(it) }
        val bypass = loaded.live && !eqPrefs.getEqEnabled()
        val left = if (bypass) ParametricEqualizer().apply { clearBands() } else loaded.leftEq
        val right = if (bypass) left else loaded.rightEq
        applySessionEq(dp, left, right, interleave, if (bypass) null else overlay)
        val cse = loaded.json.optBoolean("channelSideEqEnabled", false)
        val base = if (cse) 0f else loaded.preampDb
        val leftGain = base + if (cse) loaded.json.optDouble("preampLeft", 0.0).toFloat() else 0f
        val rightGain = base + if (cse) loaded.json.optDouble("preampRight", 0.0).toFloat() else 0f
        val balance = eqPrefs.getChannelBalancePercent().coerceIn(-100, 100)
        val leftBalance = if (balance > 0) 20f * kotlin.math.log10(((100 - balance) / 100f).coerceAtLeast(1e-4f)) else 0f
        val rightBalance = if (balance < 0) 20f * kotlin.math.log10(((100 + balance) / 100f).coerceAtLeast(1e-4f)) else 0f
        dp.setInputGainbyChannel(0, (leftGain + eqPrefs.getLeftChannelGainDb() + leftBalance).coerceIn(-60f, 24f))
        dp.setInputGainbyChannel(1, (rightGain + eqPrefs.getRightChannelGainDb() + rightBalance).coerceIn(-60f, 24f))
    }

    private fun applySessionEq(
        dp: DynamicsProcessing,
        leftEq: ParametricEqualizer,
        rightEq: ParametricEqualizer,
        interleave: Boolean,
        overlay: ParametricEqualizer?,
    ) {
        val cutoffs: FloatArray
        val leftGains: FloatArray
        val rightGains: FloatArray
        var postCutoffs: FloatArray? = null
        var leftPost: FloatArray? = null
        var rightPost: FloatArray? = null
        if (interleave) {
            if (leftEq === rightEq) {
                val li = ParametricToDpConverter.convertInterleaved(leftEq, overlay)
                cutoffs = li.preCutoffs; leftGains = li.preGains; rightGains = li.preGains.copyOf()
                postCutoffs = li.postCutoffs; leftPost = li.postGains; rightPost = li.postGains.copyOf()
            } else {
                val di = ParametricToDpConverter.convertInterleavedDual(leftEq, rightEq, overlay)
                cutoffs = di.preCutoffs; leftGains = di.leftPreGains; rightGains = di.rightPreGains
                postCutoffs = di.postCutoffs; leftPost = di.leftPostGains; rightPost = di.rightPostGains
            }
        } else {
            if (leftEq === rightEq) {
                val r = ParametricToDpConverter.convertFeatureAware(leftEq, overlay)
                cutoffs = r.cutoffs; leftGains = r.gains; rightGains = r.gains.copyOf()
            } else {
                val d = ParametricToDpConverter.convertFeatureAwareDual(leftEq, rightEq, overlay)
                cutoffs = d.cutoffs; leftGains = d.leftGains; rightGains = d.rightGains
            }
        }
        // Auto-gain: flat shift on the Pre stage so the loudest band lands at <= 0 dB.
        if (eqPrefs.getAutoGainEnabled()) {
            val scale = if (interleave) 2f else 1f
            var peak = Float.NEGATIVE_INFINITY
            for (g in leftGains) if (g * scale > peak) peak = g * scale
            for (g in rightGains) if (g * scale > peak) peak = g * scale
            leftPost?.forEach { if (it * scale > peak) peak = it * scale }
            rightPost?.forEach { if (it * scale > peak) peak = it * scale }
            if (peak > 0f) {
                for (i in leftGains.indices) leftGains[i] -= peak
                for (i in rightGains.indices) rightGains[i] -= peak
            }
        }
        fun eqOf(c: FloatArray, g: FloatArray): DynamicsProcessing.Eq {
            val e = DynamicsProcessing.Eq(true, true, c.size)
            for (i in c.indices) e.setBand(i, DynamicsProcessing.EqBand(true, c[i], g[i]))
            return e
        }
        dp.setPreEqByChannelIndex(0, eqOf(cutoffs, leftGains))
        dp.setPreEqByChannelIndex(1, eqOf(cutoffs, rightGains))
        if (interleave && postCutoffs != null && leftPost != null && rightPost != null) {
            dp.setPostEqByChannelIndex(0, eqOf(postCutoffs, leftPost))
            dp.setPostEqByChannelIndex(1, eqOf(postCutoffs, rightPost))
        }
    }

    private class SessionChain(
        val limiterEnabled: Boolean,
        val limiterAttack: Float,
        val limiterRelease: Float,
        val limiterRatio: Float,
        val limiterThreshold: Float,
        val limiterPostGain: Float,
        val mbcEnabled: Boolean,
        val mbcBands: List<DynamicsProcessingManager.MbcBandParams>,
        val crossovers: FloatArray,
    )

    /** Preset chain with the global prefs filling anything the preset omits. */
    private fun resolveChain(json: JSONObject): SessionChain {
        val p = eqPrefs
        val lim = json.optJSONObject("limiter")
        val mbc = json.optJSONObject("mbc")
        val mbcEnabled = mbc?.optBoolean("enabled", p.getMbcEnabled()) ?: p.getMbcEnabled()
        val count = (mbc?.optInt("bandCount", p.getMbcBandCount()) ?: p.getMbcBandCount()).coerceIn(1, 8)
        val bandsJson = mbc?.optJSONArray("bands")
        val bands = (0 until count).map { i ->
            val b = bandsJson?.optJSONObject(i)
            if (b != null) DynamicsProcessingManager.MbcBandParams(
                enabled = b.optBoolean("enabled", true),
                attackMs = b.optDouble("attack", 1.0).toFloat(),
                releaseMs = b.optDouble("release", 100.0).toFloat(),
                ratio = b.optDouble("ratio", 2.0).toFloat(),
                thresholdDb = b.optDouble("threshold", 0.0).toFloat(),
                kneeDb = b.optDouble("knee", 8.0).toFloat(),
                noiseGateDb = b.optDouble("noiseGate", -60.0).toFloat(),
                expanderRatio = b.optDouble("expander", 1.0).toFloat(),
                preGainDb = b.optDouble("preGain", 0.0).toFloat(),
                postGainDb = b.optDouble("postGain", 0.0).toFloat(),
            ) else DynamicsProcessingManager.MbcBandParams(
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
        val crossJson = mbc?.optJSONArray("crossovers")
        val crossovers = FloatArray(maxOf(0, count - 1)) { i ->
            val fallback = p.getMbcCrossover(i, EqService.MBC_DEFAULT_CUTOFFS.getOrElse(i) { 1000f })
            crossJson?.optDouble(i, fallback.toDouble())?.toFloat() ?: fallback
        }
        return SessionChain(
            limiterEnabled = lim?.optBoolean("enabled", p.getLimiterEnabled()) ?: p.getLimiterEnabled(),
            limiterAttack = lim?.optDouble("attack", p.getLimiterAttack().toDouble())?.toFloat() ?: p.getLimiterAttack(),
            limiterRelease = lim?.optDouble("release", p.getLimiterRelease().toDouble())?.toFloat() ?: p.getLimiterRelease(),
            limiterRatio = lim?.optDouble("ratio", p.getLimiterRatio().toDouble())?.toFloat() ?: p.getLimiterRatio(),
            limiterThreshold = lim?.optDouble("threshold", p.getLimiterThreshold().toDouble())?.toFloat() ?: p.getLimiterThreshold(),
            limiterPostGain = lim?.optDouble("postGain", p.getLimiterPostGain().toDouble())?.toFloat() ?: p.getLimiterPostGain(),
            mbcEnabled = mbcEnabled,
            mbcBands = bands,
            crossovers = crossovers,
        )
    }

    /** Parsed preset: L/R EQs (same instance for non-CSE presets), preamp, and the raw JSON for the chain. */
    private data class LoadedPreset(
        val leftEq: ParametricEqualizer,
        val rightEq: ParametricEqualizer,
        val preampDb: Float,
        val json: JSONObject,
        val live: Boolean = false,
    )

    private fun loadLivePreset(): LoadedPreset? {
        val obj = eqPrefs.captureLiveEqState() ?: return null
        if (eqPrefs.isSimpleModeActive()) {
            val gains = eqPrefs.getSimpleEqGains()
            if (gains != null) {
                val simple = EqPreferencesManager.simpleEqFor(gains)
                return LoadedPreset(simple, simple, eqPrefs.getPreampGain(), obj, live = true)
            }
        }
        return parsePreset(obj)?.copy(live = true)
    }

    /** Load a pool preset's bands + preamp (CSE leftBands/rightBands honored); preamp defaults to 0 dB. */
    private fun loadPreset(name: String): LoadedPreset? {
        val prefs = context.getSharedPreferences("custom_presets", Context.MODE_PRIVATE)
        val str = runCatching { prefs.getString("preset_$name", null) }
            .getOrNull() ?: return null
        return runCatching { parsePreset(JSONObject(str)) }.getOrNull()
    }

    private fun parsePreset(obj: JSONObject): LoadedPreset? {
        return runCatching {
            fun buildEq(arr: JSONArray): ParametricEqualizer = EqPreferencesManager.eqFromBands(arr)
            val preamp = if (obj.has("preamp")) obj.getDouble("preamp").toFloat() else 0f
            val cseOn = obj.optBoolean("channelSideEqEnabled", false)
            if (cseOn && obj.has("leftBands") && obj.has("rightBands")) {
                LoadedPreset(
                    buildEq(obj.getJSONArray("leftBands")),
                    buildEq(obj.getJSONArray("rightBands")),
                    preamp,
                    obj,
                )
            } else {
                val bandsArr = obj.optJSONArray("bands") ?: return@runCatching null
                val eq = buildEq(bandsArr)
                LoadedPreset(eq, eq, preamp, obj)
            }
        }.getOrNull()
    }

    companion object {
        private const val TAG = "SessionEffectManager"
        @Volatile var visualizerSessionId: Int = 0
            private set
        /** Binder-free mirror of [getCurrentDrivingPreset] for MainActivity's graph follow. */
        @Volatile
        var drivingPresetName: String? = null
            private set
        /** Mirror of [isDrivingPresetAttached] for the chip's "(not attached)" marker. */
        @Volatile
        var drivingPresetAttached: Boolean = false
            private set
        /** Package-targeted broadcast when the active session set changes (Channel Input listens). */
        const val ACTION_SESSIONS_CHANGED =
            "com.bearinmind.equalizer314.SESSIONS_CHANGED"
        /** Pipeline EffectId.name for the reverb card — keep in sync with AudioEffectsPipelineActivity. */
        const val EFFECT_REVERB_NAME = "ENVIRONMENTAL_REVERB"
        /** Sentinel written then read back to see whether the engine stores the reflections params. */
        private const val PROBE_DELAY_MS = 25
        /** AOSP's ReverbConvertLevel table: combined millibels → 0..100 wet mix. */
        private val LEVEL_TABLE = intArrayOf(
            -12000, -4000, -3398, -3046, -2796, -2603, -2444, -2310, -2194, -2092, -2000, -1918,
            -1842, -1773, -1708, -1648, -1592, -1540, -1490, -1443, -1398, -1356, -1316, -1277,
            -1240, -1205, -1171, -1138, -1106, -1076, -1046, -1018, -990, -963, -938, -912,
            -888, -864, -841, -818, -796, -775, -754, -734, -714, -694, -675, -656,
            -638, -620, -603, -585, -568, -552, -536, -520, -504, -489, -474, -459,
            -444, -430, -416, -402, -388, -375, -361, -348, -335, -323, -310, -298,
            -286, -274, -262, -250, -239, -228, -216, -205, -194, -184, -173, -162,
            -152, -142, -132, -121, -112, -102, -92, -82, -73, -64, -54, -45,
            -36, -27, -18, -9, 0,
        )
        private fun wetPercent(roomLevelMb: Int, reverbLevelMb: Int): Int {
            val combined = roomLevelMb + reverbLevelMb - 2000
            val i = LEVEL_TABLE.indexOfFirst { combined <= it }
            return if (i < 0) 100 else i
        }
        /** Session 0 = global output mix — where System-wide reverb attaches. */
        const val GLOBAL_REVERB_SESSION = 0
        /** Insert Environmental Reverb impl UUID — the auxiliary variant the SDK ctor picks is silent system-wide. */
        val INSERT_ENV_REVERB_UUID: UUID =
            UUID.fromString("c7a511a0-a3bb-11df-860e-0002a5d5c51b")
        /** AudioEffect.EFFECT_TYPE_NULL (hidden) — lets the impl uuid above select the effect. */
        val EFFECT_TYPE_NULL_UUID: UUID =
            UUID.fromString("ec7178ec-e5e1-4432-a3f4-4657e6795210")
    }
}
