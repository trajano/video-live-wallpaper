package io.github.codeg0blin.videowallpaper

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.os.UserManager
import android.service.wallpaper.WallpaperService
import android.util.Log
import android.view.SurfaceHolder
import androidx.core.content.ContextCompat
import androidx.preference.PreferenceManager
import java.io.IOException
import kotlin.math.abs

/**
 * Renders the user's chosen video as a looping live wallpaper.
 *
 * Android creates a new Engine instance per surface that needs the wallpaper
 * (home screen, lock screen, or both — depending on OEM/launcher behavior),
 * so each Engine owns its own MediaPlayer to avoid cross-talk between them.
 */
class VideoWallpaperService : WallpaperService() {

    override fun onCreateEngine(): Engine = VideoEngine()

    inner class VideoEngine : Engine(), SharedPreferences.OnSharedPreferenceChangeListener, SensorEventListener {

        private var mediaPlayer: MediaPlayer? = null
        private var prefs: SharedPreferences? = null
        // @Volatile because the GIF path reads it on the render thread.
        @Volatile
        private var visible = false

        // A missing grant or unreadable video during reboot must not erase
        // the selection. Retry a bounded number of times while visible.
        private val recoveryHandler = Handler(mainLooper)
        private var recoveryNeeded = false
        private var recoveryAttempts = 0
        private var surfaceInitialized = false
        private var videoPrepared = false
        @Volatile
        private var waitingForVideoFrame = false
        private val recoveryRunnable = Runnable {
            if (visible && surfaceInitialized) currentHolder?.let { preparePlayer(it) }
        }
        private val unlockReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action != Intent.ACTION_USER_UNLOCKED) return
                if (this@VideoWallpaperService.getSystemService(UserManager::class.java)?.isUserUnlocked == false) return
                // CE storage and document providers may now be available.
                recoveryAttempts = 0
                if (surfaceInitialized) currentHolder?.let { preparePlayer(it) }
            }
        }
        private var unlockReceiverRegistered = false

        // Tracks whether *we* believe the player is currently started, kept
        // independently of MediaPlayer.isPlaying(). On some OEM MediaPlayer
        // implementations (observed here) isPlaying() can lag behind the
        // actual native state transition by a short window, so relying on it
        // alone to guard against a duplicate start() call isn't reliable —
        // two onVisibilityChanged(true) calls landing close together (a known
        // quirk during unlock animations on some launchers) could both see
        // isPlaying()==false and both call start(), producing error -38.
        private var weBelieveStarted = false

        // The playback speed we last pushed to the current MediaPlayer. A new
        // player always starts at 1.0, so this resets whenever the player is
        // released. Tracking it (rather than skipping the call whenever the
        // requested speed is 1.0) is what lets the slider return to normal
        // speed after being moved, without touching playbackParams needlessly.
        private var appliedSpeed = 1.0f

        // Kept so the pref listener can trigger a re-prepare with the
        // correct surface without waiting for the next onSurfaceCreated.
        private var currentHolder: SurfaceHolder? = null

        // Owns the EGL/GL pipeline that draws video frames with real Fill/Fit
        // crop-or-letterbox math (see VideoFrameRenderer) — replaces the old
        // direct MediaPlayer-to-Surface path, since setVideoScalingMode() is
        // a no-op on a WallpaperService Engine's surface (issue #1).
        private var renderer: VideoFrameRenderer? = null

        // All renderer/EGL calls (start, drawFrame, release) must happen on
        // this single thread — EGL contexts are thread-confined. Created in
        // onSurfaceCreated, quit in onSurfaceDestroyed.
        private var renderThread: HandlerThread? = null
        private var renderHandler: Handler? = null

        // All sensor callbacks and preference writes are handled on the main
        // thread; EGL and frame drawing remain on renderHandler's thread.
        private var sensorManager: SensorManager? = null
        private var tiltSensor: Sensor? = null
        private var sensorRegistered = false
        private var basePitch: Float? = null
        private var baseRoll: Float? = null
        private var gravityEstimate: FloatArray? = null
        private var filteredPitch = 0f
        private var filteredRoll = 0f
        private var drawnPitch = 0f
        private var drawnRoll = 0f
        private var lastTiltDrawAt = 0L
        private var maxTiltDegrees = DEFAULT_MAX_TILT_DEGREES
        private var tiltResponse = 0.25f

        // GIF playback (issue #2). gifPlayer is only touched on the render
        // thread; everything that changes it is posted to renderHandler.
        // prepareGeneration is bumped by every releasePlayer() so a GIF load
        // that is still in flight when the selection changes (or the surface
        // goes away) discards its result instead of starting stale playback.
        private var gifPlayer: GifPlayer? = null
        private var depthAttempt = false
        private var resumeDepth = false

        @Volatile
        private var prepareGeneration = 0

        // Draws exactly one frame using the current holder/player state.
        // Posted either by VideoFrameRenderer's onFrameAvailableListener
        // (normal case — a new decoded frame is ready) or directly by
        // startDrawLoopIfVisible() for a one-shot "redraw the last frame"
        // kick after a resize or becoming visible again, since a resize
        // alone doesn't produce a new video frame but does need a redraw
        // at the new viewport size.
        //
        // Deliberately NOT a fixed-rate timer: drawing unconditionally at
        // ~60fps regardless of whether a new frame had arrived wasted GPU
        // work on every redundant redraw of an unchanged frame, which adds
        // up for a continuously-running live wallpaper. Driving off actual
        // frame arrival means we draw only as often as the video itself
        // produces new frames.
        private val drawFrameRunnable = Runnable {
            if (!visible) return@Runnable
            val r = renderer ?: return@Runnable
            val holder = currentHolder ?: return@Runnable
            if (gifPlayer != null) {
                // GIF active: redraw the last uploaded frame (resize, becoming
                // visible, Fill/Fit change). New frames are driven by GifPlayer.
                r.drawGifFrame(holder.surfaceFrame.width(), holder.surfaceFrame.height())
                return@Runnable
            }
            val player = mediaPlayer
            val depth = r.depthPlayback
            r.drawFrame(
                holder.surfaceFrame.width(),
                holder.surfaceFrame.height(),
                depth?.width ?: player?.let { if (weBelieveStarted || it.isPlaying) it.videoWidth else 0 } ?: 0,
                depth?.height ?: player?.let { if (weBelieveStarted || it.isPlaying) it.videoHeight else 0 } ?: 0
            )
        }

        override fun onCreate(surfaceHolder: SurfaceHolder) {
            super.onCreate(surfaceHolder)
            prefs = PreferenceManager.getDefaultSharedPreferences(this@VideoWallpaperService)
            prefs?.registerOnSharedPreferenceChangeListener(this)
            sensorManager = getSystemService(Context.SENSOR_SERVICE) as? SensorManager
            tiltSensor = sensorManager?.getDefaultSensor(Sensor.TYPE_GRAVITY)
                ?: sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
            ContextCompat.registerReceiver(
                this@VideoWallpaperService,
                unlockReceiver,
                IntentFilter(Intent.ACTION_USER_UNLOCKED),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            unlockReceiverRegistered = true
        }

        override fun onSurfaceCreated(holder: SurfaceHolder) {
            super.onSurfaceCreated(holder)
            currentHolder = holder
            surfaceInitialized = false
            recoveryAttempts = 0
            recoveryNeeded = false
            recoveryHandler.removeCallbacks(recoveryRunnable)

            val thread = HandlerThread("VideoFrameRenderer").also { it.start() }
            renderThread = thread
            val handler = Handler(thread.looper)
            renderHandler = handler
            updateTiltSensor()
            handler.post {
                val r = VideoFrameRenderer()
                if (r.start(holder.surface)) {
                    renderer = r
                    applyScalingModePref()
                    // Draw exactly when a new frame arrives, rather than
                    // polling on a fixed timer. The listener itself may
                    // fire on an arbitrary thread (per SurfaceTexture's
                    // docs), so hop back onto our own render thread via
                    // renderHandler before touching the renderer/GL state.
                    r.onFrameAvailableListener = {
                        if (waitingForVideoFrame) {
                            val generation = prepareGeneration
                            recoveryHandler.post {
                                if (generation == prepareGeneration && videoPrepared && waitingForVideoFrame) {
                                    waitingForVideoFrame = false
                                    // A brief playable period avoids resetting the retry
                                    // limit for decoders that fail right after prepare.
                                    recoveryHandler.postDelayed({
                                        if (generation == prepareGeneration && videoPrepared) recoverySucceeded()
                                    }, STABLE_PLAYBACK_MS)
                                }
                            }
                        }
                        renderHandler?.post(drawFrameRunnable)
                    }
                } else {
                    Log.e(TAG, "VideoFrameRenderer failed to initialize — falling back to no crop/fit support")
                }
                // preparePlayer() reads renderer.getVideoInputSurface(), so
                // it must run after renderer is set (or confirmed failed)
                // above — not just "hopefully after", since this whole
                // block runs on the render thread while preparePlayer()
                // touches MediaPlayer, which needs to stay on the main
                // thread. Post back to main rather than calling directly.
                recoveryHandler.post {
                    if (currentHolder === holder) {
                        surfaceInitialized = true
                        preparePlayer(holder)
                    }
                }
            }
        }

        override fun onVisibilityChanged(isVisible: Boolean) {
            visible = isVisible
            updateTiltSensor()
            if (isVisible) {
                startDrawLoopIfVisible()
                if ((recoveryNeeded || resumeDepth) && surfaceInitialized) {
                    currentHolder?.let { preparePlayer(it) }
                }
            } else {
                stopDrawLoop()
                recoveryHandler.removeCallbacks(recoveryRunnable)
                if (depthAttempt) {
                    releasePlayer()
                    resumeDepth = true
                }
            }
            renderHandler?.post {
                if (isVisible) gifPlayer?.start() else gifPlayer?.pause()
            }
            val player = mediaPlayer ?: return
            // Route through applySpeed rather than calling start()/pause()
            // directly here. Having two independent call sites (this one and
            // the one inside preparePlayer's onPreparedListener) both touching
            // start()/pause() on the same MediaPlayer was racy — if a visibility
            // change and a prepare-completion landed close together, they could
            // stack an extra start() on top of one that was still resolving,
            // which some OEM MediaPlayer implementations (observed on
            // Adreno/TCL) turn into error -38. Funneling everything through
            // applySpeed keeps state transitions to one guarded path.
            val speed = prefs?.getFloat(PREF_PLAYBACK_SPEED, DEFAULT_SPEED) ?: DEFAULT_SPEED
            if (videoPrepared) applySpeed(player, speed)
        }

        override fun onSurfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
            super.onSurfaceChanged(holder, format, width, height)
            currentHolder = holder
            // Resize alone doesn't produce a new video frame, but the
            // viewport dimensions changed, so geometry needs recomputing
            // (handled inside drawFrame's cache-invalidation check) and
            // the screen needs a redraw at the new size.
            startDrawLoopIfVisible()
        }

        override fun onSurfaceDestroyed(holder: SurfaceHolder) {
            super.onSurfaceDestroyed(holder)
            stopTiltSensor()
            currentHolder = null
            surfaceInitialized = false
            recoveryNeeded = false
            recoveryHandler.removeCallbacks(recoveryRunnable)
            releasePlayer()
            releaseRenderer()
        }

        override fun onDestroy() {
            super.onDestroy()
            stopTiltSensor()
            if (unlockReceiverRegistered) {
                this@VideoWallpaperService.unregisterReceiver(unlockReceiver)
                unlockReceiverRegistered = false
            }
            recoveryHandler.removeCallbacks(recoveryRunnable)
            prefs?.unregisterOnSharedPreferenceChangeListener(this)
            releasePlayer()
            releaseRenderer()
        }

        /**
         * Stops the draw loop, releases the renderer's EGL/GL resources (on
         * the render thread, since EGL calls are thread-confined), then
         * quits the render thread itself. Safe to call even if nothing was
         * ever successfully initialized.
         */
        private fun releaseRenderer() {
            stopDrawLoop()
            val handler = renderHandler
            val r = renderer
            renderer = null
            if (handler != null && r != null) {
                handler.post { r.release() }
            }
            renderThread?.quitSafely()
            renderThread = null
            renderHandler = null
        }

        /**
         * Called whenever any SharedPreference changes — including writes from
         * MainActivity when the user adjusts speed, crop mode, or picks a new video.
         * Speed is applied cheaply to the running player; everything else needs a
         * full re-prepare since MediaPlayer doesn't support hot-swapping video source
         * or scaling mode mid-playback.
         */
        override fun onSharedPreferenceChanged(sharedPreferences: SharedPreferences?, key: String?) {
            if (key == PREF_PERSPECTIVE_ENABLED || key == PREF_MAX_TILT_DEGREES || key == PREF_DEPTH_SMOOTHING) {
                updateTiltSensor()
                return
            }
            val holder = currentHolder ?: return
            when (key) {
                PREF_DEPTH_ENABLED -> preparePlayer(holder)
                PREF_DEPTH_STRENGTH, PREF_DEPTH_CONVERGENCE, PREF_DEPTH_DIAGNOSTIC -> {
                    renderHandler?.post {
                        renderer?.let(::applyDepthSettings)
                        drawFrameRunnable.run()
                    }
                }
                PREF_PLAYBACK_SPEED -> {
                    // Speed can be applied to the running player without re-preparing.
                    val speed = sharedPreferences?.getFloat(PREF_PLAYBACK_SPEED, DEFAULT_SPEED)
                        ?: DEFAULT_SPEED
                    mediaPlayer?.let { applySpeed(it, speed) }
                    renderHandler?.post {
                        gifPlayer?.setSpeed(speed)
                        renderer?.depthPlayback?.changeSpeed(speed)
                    }
                }
                PREF_SCALING_MODE -> {
                    // Unlike video URI, scaling mode doesn't need a full
                    // MediaPlayer re-prepare now that it's handled by the
                    // renderer's geometry rather than MediaPlayer itself —
                    // just update the renderer's mode on its own thread.
                    val handler = renderHandler
                    if (handler != null) {
                        handler.post {
                            applyScalingModePref()
                            // A paused or single-frame GIF won't redraw on its own.
                            if (gifPlayer != null || renderer?.depthPlayback != null) drawFrameRunnable.run()
                        }
                    }
                }
                PREF_VIDEO_URI -> {
                    recoveryAttempts = 0
                    preparePlayer(holder)
                }
            }
        }

        /** Register for movement only when the visible wallpaper needs it. */
        private fun updateTiltSensor() {
            maxTiltDegrees = (prefs?.getInt(PREF_MAX_TILT_DEGREES, DEFAULT_MAX_TILT_DEGREES)
                ?: DEFAULT_MAX_TILT_DEGREES).coerceIn(1, MAX_TILT_DEGREES)
            tiltResponse = if (depthAttempt) {
                1f - (prefs?.getInt(PREF_DEPTH_SMOOTHING, 75) ?: 75).coerceIn(0, 95) / 100f
            } else {
                0.25f
            }
            val enabled = depthAttempt || prefs?.getBoolean(PREF_PERSPECTIVE_ENABLED, false) == true
            if (!enabled || !visible || currentHolder == null) {
                stopTiltSensor()
                return
            }
            if (sensorRegistered) return
            val manager = sensorManager ?: return
            val sensor = tiltSensor ?: return
            basePitch = null
            baseRoll = null
            gravityEstimate = null
            filteredPitch = 0f
            filteredRoll = 0f
            drawnPitch = 0f
            drawnRoll = 0f
            lastTiltDrawAt = 0L
            sensorRegistered = manager.registerListener(this, sensor, SensorManager.SENSOR_DELAY_GAME)
        }

        private fun stopTiltSensor() {
            if (sensorRegistered) {
                sensorManager?.unregisterListener(this)
                sensorRegistered = false
            }
            basePitch = null
            baseRoll = null
            gravityEstimate = null
            filteredPitch = 0f
            filteredRoll = 0f
            drawnPitch = 0f
            drawnRoll = 0f
            // Reset the last transformation when disabled. Do not re-prepare
            // MediaPlayer or disturb the fork's unlock/recovery state.
            renderHandler?.post {
                renderer?.setPerspectiveTilt(0f, 0f)
                drawFrameRunnable.run()
            }
        }

        override fun onSensorChanged(event: SensorEvent) {
            if (!sensorRegistered || !visible || event.sensor != tiltSensor) return
            val values = event.values
            if (values.size < 3) return
            val g = if (event.sensor.type == Sensor.TYPE_ACCELEROMETER) {
                val estimate = gravityEstimate ?: values.copyOf(3).also { gravityEstimate = it }
                for (i in 0..2) estimate[i] = estimate[i] * 0.85f + values[i] * 0.15f
                estimate
            } else {
                values
            }
            val pitch = TiltMath.pitch(g[1], g[2])
            val roll = TiltMath.roll(g[0], g[1], g[2])
            val referencePitch = basePitch
            val referenceRoll = baseRoll
            if (referencePitch == null || referenceRoll == null) {
                // Neutral position is the phone's position when sensing begins.
                basePitch = pitch
                baseRoll = roll
                return
            }
            val targetPitch = TiltMath.mapAngle(pitch, referencePitch, maxTiltDegrees)
            val targetRoll = TiltMath.mapAngle(roll, referenceRoll, maxTiltDegrees)
            filteredPitch += (targetPitch - filteredPitch) * tiltResponse
            filteredRoll += (targetRoll - filteredRoll) * tiltResponse
            if (abs(filteredPitch - drawnPitch) < 0.001f &&
                abs(filteredRoll - drawnRoll) < 0.001f) return
            val now = SystemClock.uptimeMillis()
            if (now - lastTiltDrawAt < 33L) return
            lastTiltDrawAt = now
            drawnPitch = filteredPitch
            drawnRoll = filteredRoll
            val x = drawnPitch
            val y = drawnRoll
            renderHandler?.post {
                renderer?.setPerspectiveTilt(x, y)
                drawFrameRunnable.run()
            }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

        private fun scheduleRecovery() {
            recoveryNeeded = true
            if (!visible || !surfaceInitialized) return
            if (this@VideoWallpaperService.getSystemService(UserManager::class.java)?.isUserUnlocked == false) return
            if (recoveryAttempts >= MAX_RECOVERY_ATTEMPTS) {
                Log.e(TAG, "Wallpaper still unavailable after $MAX_RECOVERY_ATTEMPTS retries; " +
                        "waiting for another unlock or visibility change")
                return
            }
            val delayMs = (INITIAL_RETRY_DELAY_MS shl recoveryAttempts.coerceAtMost(5))
                .coerceAtMost(MAX_RETRY_DELAY_MS)
            recoveryAttempts++
            recoveryHandler.removeCallbacks(recoveryRunnable)
            recoveryHandler.postDelayed(recoveryRunnable, delayMs)
            Log.w(TAG, "Wallpaper source unavailable; retry $recoveryAttempts/" +
                    "$MAX_RECOVERY_ATTEMPTS in $delayMs ms")
        }

        private fun recoverySucceeded() {
            recoveryHandler.removeCallbacks(recoveryRunnable)
            recoveryNeeded = false
            recoveryAttempts = 0
        }

        private fun preparePlayer(holder: SurfaceHolder, allowDepth: Boolean = true) {
            recoveryHandler.removeCallbacks(recoveryRunnable)
            recoveryNeeded = false
            releasePlayer()

            if (this@VideoWallpaperService.getSystemService(UserManager::class.java)?.isUserUnlocked == false) {
                // Only ACTION_USER_UNLOCKED should restart this pre-unlock attempt.
                recoveryNeeded = true
                return
            }

            val uriString = prefs?.getString(PREF_VIDEO_URI, null)
            if (uriString.isNullOrBlank()) return
            val uri = try {
                Uri.parse(uriString)
            } catch (e: Exception) {
                Log.e(TAG, "Stored video URI was malformed", e)
                return
            }
            val speed = prefs?.getFloat(PREF_PLAYBACK_SPEED, DEFAULT_SPEED) ?: DEFAULT_SPEED
            // Confirm we still hold read permission before touching MediaPlayer.
            // Permission can be revoked out from under us at any time (user
            // action in system settings, storage change, etc.), and without
            // this check a revoked URI fails silently deep inside setDataSource
            // with no way for the user to tell why their wallpaper went blank.
            val stillGranted = try {
                applicationContext.contentResolver.persistedUriPermissions.any {
                    it.uri == uri && it.isReadPermission
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to check persisted URI permissions", e)
                false
            }
            if (!stillGranted) {
                Log.w(TAG, "Wallpaper URI read grant unavailable; keeping saved selection")
                scheduleRecovery()
                return
            }

            if (GifFiles.looksLikeGif(applicationContext.contentResolver, uri)) {
                prepareGif(uri, speed)
                return
            }

            if (allowDepth && prefs?.getBoolean(PREF_DEPTH_ENABLED, false) == true) {
                val handler = renderHandler
                val r = renderer
                val surface = r?.getVideoInputSurface()
                if (handler != null && r != null && surface != null) {
                    if (!visible) {
                        resumeDepth = true
                        return
                    }
                    depthAttempt = true
                    updateTiltSensor()
                    val generation = prepareGeneration
                    val fallback = Runnable {
                        if (generation == prepareGeneration && currentHolder === holder) {
                            preparePlayer(holder, allowDepth = false)
                        }
                    }
                    handler.post {
                        if (generation != prepareGeneration || !visible) return@post
                        val playback = DepthPlayback.open(applicationContext, uri, surface, handler) { failed ->
                            if (r.depthPlayback === failed) r.replaceDepthPlayback(null)
                            recoveryHandler.post(fallback)
                        }
                        if (generation != prepareGeneration || !visible) {
                            playback?.close()
                            return@post
                        }
                        if (playback == null) {
                            recoveryHandler.post(fallback)
                        } else {
                            applyDepthSettings(r)
                            r.replaceDepthPlayback(playback)
                            playback.start(prefs?.getFloat(PREF_PLAYBACK_SPEED, DEFAULT_SPEED) ?: DEFAULT_SPEED)
                        }
                    }
                    return
                }
            }
            updateTiltSensor()
            try {
                val player = MediaPlayer()
                mediaPlayer = player
                player.setDataSource(applicationContext, uri)
                // Target the renderer's input Surface (backed by a
                // SurfaceTexture), not holder.surface directly. MediaPlayer
                // decodes into that texture; VideoFrameRenderer draws it to
                // holder.surface itself with real Fill/Fit crop/letterbox
                // math, since setVideoScalingMode() has no effect on a
                // WallpaperService Engine's surface (issue #1) — kept below
                // only as an intentional no-op fallback, see comment there.
                val inputSurface = renderer?.getVideoInputSurface()
                if (inputSurface != null) {
                    player.setSurface(inputSurface)
                } else {
                    // Renderer not ready yet (still initializing on the
                    // render thread, or failed to start) — fall back to the
                    // raw surface so video still plays, just without
                    // crop/fit support, rather than showing nothing.
                    Log.w(TAG, "Renderer not ready — falling back to raw surface (no crop/fit)")
                    player.setSurface(holder.surface)
                }
                player.isLooping = true
                player.setVolume(0f, 0f) // wallpapers should be silent
                player.setOnPreparedListener {
                    if (mediaPlayer !== it) return@setOnPreparedListener
                    videoPrepared = true
                    // A successful prepare is not proof that a frame can
                    // be decoded. Confirm recovery on the first video frame.
                    waitingForVideoFrame = true
                    applySpeed(it, speed)
                    startDrawLoopIfVisible()
                }
                player.setOnErrorListener { failedPlayer, what, extra ->
                    if (mediaPlayer === failedPlayer) {
                        Log.e(TAG, "MediaPlayer error: what=$what extra=$extra")
                        releasePlayer()
                        scheduleRecovery()
                    }
                    true
                }
                player.prepareAsync()
            } catch (e: Exception) {
                Log.e(TAG, "Failed to prepare video wallpaper; keeping selection", e)
                releasePlayer()
                scheduleRecovery()
            }
        }

        private fun applyDepthSettings(renderer: VideoFrameRenderer) {
            renderer.depthStrength = (prefs?.getInt(PREF_DEPTH_STRENGTH, 100) ?: 100).coerceIn(0, 250) / 100f
            renderer.depthConvergence = (prefs?.getInt(PREF_DEPTH_CONVERGENCE, 50) ?: 50).coerceIn(0, 100) / 100f
            renderer.showDepthTexture = prefs?.getBoolean(PREF_DEPTH_DIAGNOSTIC, false) == true
        }

        /**
         * Loads and starts a GIF wallpaper. File reading and parsing happen
         * on the render thread (GIFs can be several MB), and playback is
         * driven entirely from there. Needs the renderer; without one (GL
         * setup failed) GIFs are unsupported and nothing plays.
         */
        private fun prepareGif(uri: Uri, speed: Float) {
            val handler = renderHandler
            if (handler == null || renderer == null) {
                Log.w(TAG, "Renderer not ready — cannot play GIF")
                return
            }
            val generation = prepareGeneration
            handler.post {
                if (generation != prepareGeneration) return@post
                val gif = try {
                    GifDecoder.parse(GifFiles.readBytes(applicationContext.contentResolver, uri))
                } catch (e: GifFormatException) {
                    Log.e(TAG, "Selected GIF could not be decoded; keeping selection", e)
                    return@post
                } catch (e: IOException) {
                    Log.e(TAG, "Could not read selected GIF; retrying", e)
                    retryGifIfCurrent(generation)
                    return@post
                } catch (e: SecurityException) {
                    Log.e(TAG, "No permission to read selected GIF; retrying", e)
                    retryGifIfCurrent(generation)
                    return@post
                } catch (e: OutOfMemoryError) {
                    Log.e(TAG, "Out of memory loading selected GIF — keeping selection", e)
                    return@post
                }
                if (generation != prepareGeneration) return@post

                val player = GifPlayer(handler, gif) { drawGifFrameNow(it) }
                player.setSpeed(speed)
                gifPlayer = player
                if (visible) player.start()
                recoveryHandler.post {
                    if (generation == prepareGeneration) recoverySucceeded()
                }
            }
        }

        private fun retryGifIfCurrent(generation: Int) {
            recoveryHandler.post {
                if (generation == prepareGeneration) scheduleRecovery()
            }
        }

        /**
         * Called by GifPlayer on the render thread for every new frame:
         * uploads it to the GL texture and, if we're visible, draws it.
         * Returns false to stop playback (renderer or surface is gone, or
         * the upload failed).
         */
        private fun drawGifFrameNow(gif: GifDecoder): Boolean {
            val r = renderer ?: return false
            val holder = currentHolder ?: return false
            if (!r.uploadGifFrame(gif.pixels, gif.width, gif.height)) return false
            if (visible) {
                r.drawGifFrame(holder.surfaceFrame.width(), holder.surfaceFrame.height())
            }
            return true
        }

        /**
         * Single guarded entry point for all player state transitions
         * (start/pause) and speed changes. Called from onPreparedListener,
         * onVisibilityChanged, and onSharedPreferenceChanged (speed changes)
         * — must be safe to call repeatedly and in any order, since any two
         * of these can land close together. Guards against duplicate start()
         * calls using our own weBelieveStarted flag rather than
         * MediaPlayer.isPlaying(), since isPlaying() was observed to lag
         * behind the actual native state transition on this device closely
         * enough for two back-to-back calls to both see it as false.
         */
        private fun applySpeed(player: MediaPlayer, speed: Float) {
            try {
                if (visible) {
                    if (!weBelieveStarted) {
                        player.start()
                        weBelieveStarted = true
                    }
                    if (speed != appliedSpeed) {
                        player.playbackParams = PlaybackParams().setSpeed(speed)
                        appliedSpeed = speed
                    }
                } else {
                    // PlaybackParams can only be set on a running player on some
                    // OEM implementations, so briefly start, apply, then pause
                    // if we're not actually meant to be visible yet.
                    if (speed != 1.0f && !weBelieveStarted) {
                        player.start()
                        weBelieveStarted = true
                        player.playbackParams = PlaybackParams().setSpeed(speed)
                        appliedSpeed = speed
                    }
                    if (weBelieveStarted) {
                        player.pause()
                        weBelieveStarted = false
                    }
                }
            } catch (e: IllegalStateException) {
                Log.w(TAG, "Could not apply playback speed on this device", e)
            }
        }

        /**
         * Reads PREF_SCALING_MODE and applies it to the renderer, mapping
         * from MediaPlayer's int constants (what the pref/UI already use)
         * to our ScalingMode enum. Safe to call even if renderer isn't
         * ready yet — it's a no-op until the next time it's called after
         * the renderer exists.
         */
        private fun applyScalingModePref() {
            val r = renderer ?: return
            val modeInt = prefs?.getInt(PREF_SCALING_MODE, DEFAULT_SCALING_MODE) ?: DEFAULT_SCALING_MODE
            val mode = if (modeInt == MediaPlayer.VIDEO_SCALING_MODE_SCALE_TO_FIT) {
                VideoFrameRenderer.ScalingMode.FIT
            } else {
                // Default/VIDEO_SCALING_MODE_SCALE_TO_FIT_WITH_CROPPING and
                // any unrecognized value both fall back to FILL, matching
                // DEFAULT_SCALING_MODE's existing crop-based default below.
                VideoFrameRenderer.ScalingMode.FILL
            }
            r.setScalingMode(mode)
        }

        /**
         * Posts a single redraw if we're visible. Normal frame updates are
         * driven by VideoFrameRenderer's onFrameAvailableListener now, not
         * this — this exists only for the cases where the screen needs a
         * redraw but a new video frame hasn't necessarily arrived: becoming
         * visible again (the last frame may be stale/never drawn at the
         * current size) and after preparePlayer's onPreparedListener fires
         * (first frame may already be available by then). Safe to call
         * repeatedly; each call just posts one more draw.
         */
        private fun startDrawLoopIfVisible() {
            if (!visible) return
            renderHandler?.post(drawFrameRunnable)
        }

        /** No-op now that drawing is event-driven rather than a loop —
         * kept so call sites (onVisibilityChanged) don't need to change,
         * and as a hook if a pending one-shot draw ever needs cancelling.
         */
        private fun stopDrawLoop() {
            renderHandler?.removeCallbacks(drawFrameRunnable)
        }

        private fun releasePlayer() {
            // Invalidate any GIF load still in flight, and stop/discard the
            // active GIF player on the render thread that owns it. If there
            // is no render thread any more, nothing else can be using it.
            prepareGeneration++
            depthAttempt = false
            resumeDepth = false
            val gifHandler = renderHandler
            if (gifHandler != null) {
                val r = renderer
                gifHandler.post {
                    r?.replaceDepthPlayback(null)
                    gifPlayer?.release()
                    gifPlayer = null
                }
            } else {
                gifPlayer = null
            }
            mediaPlayer?.let {
                try {
                    if (it.isPlaying) it.stop()
                } catch (e: IllegalStateException) {
                    // already stopped/released — safe to ignore
                }
                it.release()
            }
            mediaPlayer = null
            videoPrepared = false
            waitingForVideoFrame = false
            weBelieveStarted = false
            appliedSpeed = 1.0f
        }
    }

    companion object {
        private const val TAG = "VideoWallpaperService"
        private const val MAX_RECOVERY_ATTEMPTS = 10
        private const val INITIAL_RETRY_DELAY_MS = 2_000L
        private const val MAX_RETRY_DELAY_MS = 30_000L
        private const val STABLE_PLAYBACK_MS = 5_000L
        const val PREF_VIDEO_URI = "selected_video_uri"
        const val PREF_PLAYBACK_SPEED = "playback_speed"
        const val PREF_SCALING_MODE = "scaling_mode"
        const val PREF_PERSPECTIVE_ENABLED = "perspective_enabled"
        const val PREF_DEPTH_ENABLED = "depth_enabled"
        const val PREF_DEPTH_STRENGTH = "depth_strength"
        const val PREF_DEPTH_CONVERGENCE = "depth_convergence"
        const val PREF_DEPTH_SMOOTHING = "depth_smoothing"
        const val PREF_DEPTH_DIAGNOSTIC = "depth_diagnostic"
        const val PREF_MAX_TILT_DEGREES = "perspective_max_tilt_degrees"
        const val DEFAULT_MAX_TILT_DEGREES = 15
        const val EXTREME_TILT_DEGREES = 80
        const val MAX_TILT_DEGREES = 89
        const val DEFAULT_SPEED = 1.0f
        const val DEFAULT_SCALING_MODE = MediaPlayer.VIDEO_SCALING_MODE_SCALE_TO_FIT_WITH_CROPPING
    }
}
