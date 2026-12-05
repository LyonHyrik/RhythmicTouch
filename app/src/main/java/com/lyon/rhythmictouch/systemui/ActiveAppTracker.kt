package com.lyon.rhythmictouch.systemui

import android.content.Context
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.os.Process
import android.os.SystemClock
import com.lyon.rhythmictouch.RhythmicConstants
import java.lang.reflect.Method

class ActiveAppTracker(context: Context) {
    private val audioManager = context.getSystemService(AudioManager::class.java)
    private val packageManager = context.packageManager
    private val uidCache = HashMap<Int, String>()

    /**
     * UIDs that currently have audio that is actually playing. Apps that only hold a paused /
     * idle / stopped player are deliberately excluded: keeping a Visualizer attached to a paused
     * session keeps that app's focus alive and produces silence, which prevented a second,
     * genuinely-playing app from being detected.
     */
    @Volatile
    var activeUids: List<Int> = emptyList()
        private set

    /** Sessions that are actually playing (paused/idle/stopped filtered out). */
    @Volatile
    var activeSessions: List<Int> = emptyList()
        private set

    /**
     * Sessions whose playback state is 'started'. An app commonly registers two players at
     * once: a MediaPlayer that stays idle plus the AudioTrack that actually renders audio.
     * The Visualizer only emits samples when attached to a started one, so choosing by list
     * order can silently capture silence.
     */
    @Volatile
    var activeStartedSessions: List<Int> = emptyList()
        private set

    @Volatile
    var daemonUids: Set<Int> = emptySet()

    // Whitelist/blacklist verdict memory + grace tracking. See isBlocked()/currentPackages().
    @Volatile private var lastBlocked: Boolean = false
    @Volatile private var lastBlockedAtMs: Long = 0L
    @Volatile private var lastKnownPkgs: List<String> = emptyList()
    @Volatile private var lastKnownPkgsAtMs: Long = 0L

    /**
     * sessionId -> packageName, learned from getActivePlaybackConfigurations().
     * Lets isBlocked() resolve identity from the session the Visualizer is actually attached to,
     * instead of trusting the momentary active-playback snapshot.
     */
    private val sessionPkgMap = HashMap<Int, String>()

    /** Remember a session->package binding. Sessions are recycled by the audio server, so we
     *  refresh the timestamp every time we observe it rather than trusting a stale entry. */
    private fun rememberSessionPkg(session: Int, pkg: String) {
        if (session <= 0) return
        synchronized(sessionPkgMap) {
            sessionPkgMap[session] = pkg
            sessionSeenAtMs[session] = SystemClock.elapsedRealtime()
        }
    }

    private val sessionSeenAtMs = HashMap<Int, Long>()

    /** Resolve the package for a session, if we have seen it recently enough. */
    fun packageForSession(session: Int): String? {
        if (session <= 0) return null
        synchronized(sessionPkgMap) {
            val pkg = sessionPkgMap[session] ?: return null
            val seen = sessionSeenAtMs[session] ?: return null
            return if (SystemClock.elapsedRealtime() - seen < SESSION_GRACE_MS) pkg else null
        }
    }

    val mergedActiveUids: List<Int>
        get() = activeUids.distinct()

    private var lastRefreshMs = 0L

    var hasAAudioApps = false
        private set
    
    fun refresh(nowMs: Long = System.currentTimeMillis()) {
        if (nowMs - lastRefreshMs < REFRESH_INTERVAL_MS) return
        lastRefreshMs = nowMs
        val uids = mutableListOf<Int>()
        val sessions = mutableListOf<Int>()
        val startedSessions = mutableListOf<Int>()
        var detectedAAudio = false
        
        try {
            val configs = audioManager?.getActivePlaybackConfigurations()
            log("🎵 Found ${configs?.size ?: 0} active playback configurations")
            
            if (configs.isNullOrEmpty()) {
                log("⚠️ No active playback configurations found!")
            }
            
            configs?.forEachIndexed { index, cfg ->
                val uid = clientUidOf(cfg)
                if (uid <= 0 || uid == Process.SYSTEM_UID) return@forEachIndexed
                
                val str = try {
                    cfg.toString()
                } catch (t: Throwable) {
                    log("❌ Failed to get config string at index $index: ${t.message}")
                    return@forEachIndexed
                }
                
                val pkgName = packageForUid(uid)
                log("🔍 [$index] Audio config: uid=$uid pkg=$pkgName raw=$str")
                
                // Distinguish players that are actually rendering audio from ones that merely
                // hold a paused/idle/stopped player. Accept 'created' (and an unparsed state)
                // as playing because during the first frames of playback the state is often
                // not yet reported as 'started'.
                val state = parseState(str)
                val isPlaying = when (state) {
                    "paused", "stopped", "idle" -> false
                    else -> true
                }

                val session = parseSession(str)
                val isAAudio = "AAudio" in str
                val hasInvalidSession = "sessionId:-1" in str

                log("🔎 Parsed: type=${if (isAAudio) "AAudio" else "Other"}, session=$session, state=$state, playing=$isPlaying")

                if (!isPlaying) {
                    // Keep the session->package binding fresh even while paused so identity can
                    // resolve the instant playback resumes, but do not treat it as active.
                    if (session > 0) pkgName?.let { rememberSessionPkg(session, it) }
                    log("⏸️ Skipping non-playing config at index=$index (state=$state)")
                    return@forEachIndexed
                }

                if (isAAudio && hasInvalidSession) {
                    log("🎮🎮🎮 Detected AAudio app: $pkgName (uid=$uid, sessionId=-1) 🎮🎮🎮")
                    detectedAAudio = true
                    uids += uid
                    sessions += AAUDIO_SESSION
                    // AAudio reports sessionId -1; bind the synthetic session so isBlocked can
                    // still resolve identity for AAudio-only players (e.g. Phira).
                    pkgName?.let { rememberSessionPkg(AAUDIO_SESSION, it) }
                    log("✅✅✅ AAudio app added with special session ID ($AAUDIO_SESSION) ✅✅✅")
                } else if (session > 0) {
                    uids += uid
                    sessions += session
                    if (state == "started") startedSessions += session
                    pkgName?.let { rememberSessionPkg(session, it) }
                    log("✅ Active session: $session for $pkgName (uid=$uid, state=$state)")
                } else {
                    log("⏭️ Skipped: session=$session (not > 0 and not AAudio)")
                }
            }
            
            hasAAudioApps = detectedAAudio
            
            if (uids.isNotEmpty()) {
                if (uids != activeUids || sessions != activeSessions || detectedAAudio != hasAAudioApps) {
                    log("📋 Session list updated -> uids=$uids sessions=$sessions started=$startedSessions pkgs=${uids.map { packageForUid(it) }} aAudio=$detectedAAudio")
                }
            } else {
                if (activeUids.isNotEmpty()) {
                    log("⚠️ No active sessions (was: sessions=$activeSessions)")
                }
                hasAAudioApps = false
            }
        } catch (t: Throwable) {
            log("getActivePlaybackConfigurations failed: $t")
        }
        activeUids = uids
        activeSessions = sessions
        activeStartedSessions = startedSessions.toList()
    }

    /** True when at least one app is actually playing (paused players do not count). */
    fun hasPlayingAudio(): Boolean = activeSessions.isNotEmpty()

    /**
     * Chooses the session the Visualizer should attach to.
     *
     * @return [NO_SESSION] when nothing is playing (caller should detach to release focus),
     *   0 for "multiple apps / global mix" (attach the global Visualizer), [AAUDIO_SESSION]
     *   for an AAudio-only player (attach the global Visualizer), or a concrete session id.
     */
    fun primarySessionId(): Int {
        if (!hasPlayingAudio()) {
            log("🎯 primarySessionId()=NO_SESSION (nothing playing)")
            return NO_SESSION
        }

        val distinctApps = mergedActiveUids
            .filterNot { isSystemUid(it) }
            .mapNotNull { packageForUid(it) }
            .distinct()

        // Multiple different apps playing → use Global Visualizer
        if (distinctApps.size > 1) {
            log("🎯 primarySessionId()=0 (multi-app: $distinctApps) → Global Visualizer")
            return 0
        }

        // Priority 1: Return AAudio session (-9999) if detected (for Phira support)
        val aaudioIndex = activeSessions.indexOf(AAUDIO_SESSION)
        if (aaudioIndex >= 0) {
            val pkg = packageForSession(AAUDIO_SESSION) ?: packageForUid(activeUids.getOrNull(aaudioIndex) ?: 0)
            log("🎯 primarySessionId()=$AAUDIO_SESSION (AAudio mode) for package=$pkg → Will use Global Visualizer!")
            return AAUDIO_SESSION
        }

        // Priority 2: Prefer a session that is actually rendering audio. Apps often register a
        // pair of players (an idle MediaPlayer plus the live AudioTrack) and list order
        // puts the idle one first; the Visualizer yields an all-zero FFT for those, which
        // previously left level stuck at 0.00 with no visible error.
        val sessionId = activeStartedSessions.firstOrNull()
            ?: activeSessions.firstOrNull()
            ?: NO_SESSION
        if (sessionId > 0) {
            val pkg = packageForSession(sessionId) ?: packageForUid(activeUids.firstOrNull() ?: 0)
            log("🎯 primarySessionId()=$sessionId for package=$pkg (started=${activeStartedSessions})")
        }
        return sessionId
    }

    /**
     * A concrete playing session that can be tried when the global Visualizer(0) fails to attach.
     * Returns 0 when no concrete session is available.
     */
    fun fallbackSessionId(): Int =
        activeStartedSessions.firstOrNull { it > 0 }
            ?: activeSessions.firstOrNull { it > 0 }
            ?: 0

    /**
     * @param attachedSession session id the Visualizer is currently attached to, so identity can
     *   be resolved from the session we actually consume rather than from the momentary
     *   active-playback snapshot (which lags the first audible frame by 100-300ms).
     */
    fun isBlocked(whitelistMode: Boolean, scopeApps: Set<String>, attachedSession: Int = 0): Boolean {
        // 1) Strongest signal: identity of the session we are actually capturing.
        val sessionPkg = packageForSession(attachedSession)
        val pkgs = when {
            sessionPkg != null -> {
                log("🔒 Resolved identity from session $attachedSession -> $sessionPkg")
                listOf(sessionPkg)
            }
            else -> currentPackages()
        }

        // 2) Nothing identified yet. An empty list right at playback start is normal, not a
        // licence to vibrate — reuse the previous verdict so a sampling gap cannot leak the
        // first beat past the whitelist/blacklist.
        if (pkgs.isEmpty()) {
            return lastBlocked
        }

        val blocked = if (whitelistMode) {
            pkgs.none { it in scopeApps }
        } else {
            pkgs.all { it in scopeApps }
        }
        lastBlocked = blocked
        lastBlockedAtMs = SystemClock.elapsedRealtime()
        return blocked
    }

    /**
     * Active packages, held for a grace period after they disappear.
     * A player dropping out of the active list for one sample (state transition, config
     * re-registration) must not immediately flip the verdict to "nothing is playing".
     */
    private fun currentPackages(): List<String> {
        val now = SystemClock.elapsedRealtime()
        val fresh = mergedActiveUids
            .filterNot { isSystemUid(it) }
            .mapNotNull { packageForUid(it) }
            .distinct()

        if (fresh.isNotEmpty()) {
            lastKnownPkgs = fresh
            lastKnownPkgsAtMs = now
            return fresh
        }

        return if (now - lastKnownPkgsAtMs < PKG_GRACE_MS) {
            log("⏳ No active configs — reusing ${lastKnownPkgs} within ${PKG_GRACE_MS}ms grace")
            lastKnownPkgs
        } else {
            emptyList()
        }
    }

    fun primaryApp(): String? {
        for (uid in mergedActiveUids) {
            if (isSystemUid(uid)) continue
            val pkg = packageForUid(uid)
            if (pkg != null) return pkg
        }
        return null
    }

    private fun packageForUid(uid: Int): String? {
        uidCache[uid]?.let { return it }
        val name = try {
            packageManager.getNameForUid(uid)
        } catch (t: Throwable) {
            null
        }
        if (name != null) uidCache[uid] = name
        return name
    }

    private fun isSystemUid(uid: Int): Boolean =
        uid == Process.SYSTEM_UID ||
            (packageForUid(uid)?.let { it.contains("systemui", ignoreCase = true) || it == RhythmicConstants.SYSTEMUI_PACKAGE } ?: false)

    private fun clientUidOf(cfg: AudioPlaybackConfiguration): Int =
        invokeSafe(uidMethod) { it.invoke(cfg) as Int } ?: -1

    private fun parseState(str: String): String =
        SESSION_RE.find(str)?.groupValues?.get(1) ?: ""

    private fun parseSession(str: String): Int =
        SESSION_ID_RE.find(str)?.groupValues?.get(1)?.toIntOrNull() ?: 0

    private inline fun <T> invokeSafe(method: Method?, block: (Method) -> T): T? {
        if (method == null) return null
        return try {
            block(method)
        } catch (t: Throwable) {
            null
        }
    }

    private fun log(msg: String) {
        RhythmicLog.x(TAG, msg)
    }

    companion object {
        /** getActivePlaybackConfigurations() is a binder call; 200ms keeps the identity window
         *  small enough to beat the first audible beat without hammering audio service. */
        private const val REFRESH_INTERVAL_MS = 200L
        /** How long a package stays "active" after it drops out of the active playback list.
         *  Covers the AudioTrack start/stop state transitions and config re-registration gaps. */
        private const val PKG_GRACE_MS = 1200L
        /** How long a learned session->package binding stays usable. */
        private const val SESSION_GRACE_MS = 3000L

        private const val TAG = "RhythmicTouch"

        private val SESSION_RE = Regex("state:(\\w+)")
        private val SESSION_ID_RE = Regex("sessionId:(\\d+)")

        private val uidMethod: Method? by lazy {
            try {
                AudioPlaybackConfiguration::class.java.getMethod("getClientUid")
            } catch (t: Throwable) {
                null
            }
        }

        /** Synthetic session id used for AAudio streams, which report sessionId -1. */
        const val AAUDIO_SESSION = -9999

        /** Sentinel returned by primarySessionId() when nothing is actually playing. */
        const val NO_SESSION = Int.MIN_VALUE
    }
}