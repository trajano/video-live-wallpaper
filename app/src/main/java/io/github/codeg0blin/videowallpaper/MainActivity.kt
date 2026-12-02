package io.github.codeg0blin.videowallpaper

import android.app.WallpaperManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.content.SharedPreferences
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.Gravity
import android.widget.Button
import android.widget.CheckBox
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.ImageView
import android.widget.SeekBar
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.preference.PreferenceManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.github.codeg0blin.videowallpaper.R
import io.github.codeg0blin.videowallpaper.VideoWallpaperService
import io.github.codeg0blin.videowallpaper.databinding.ActivityMainBinding
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Lets the user pick a video, preview it, and set it as a live wallpaper
 * via the system's live-wallpaper picker. Exposes playback speed and
 * crop-mode controls, both applied live to the preview and persisted for
 * [VideoWallpaperService] to read. Live wallpapers apply to both home and
 * lock screen simultaneously — Android does not support independent
 * live wallpapers per surface.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: SharedPreferences
    private var selectedVideoUri: Uri? = null

    // In-app preview for GIFs (video keeps using the VideoView).
    private lateinit var gifPreview: GifPreview
    private var showingGif = false

    // Current preview MediaPlayer, captured so we can re-apply speed when the
    // slider moves without needing to re-prepare the whole VideoView.
    private var previewPlayer: MediaPlayer? = null
    private var currentSpeed: Float = VideoWallpaperService.Companion.DEFAULT_SPEED
    private var currentScalingMode: Int = VideoWallpaperService.Companion.DEFAULT_SCALING_MODE

    // Debounce handler — delays writing speed to prefs until 500ms after the
    // user lifts their finger, so rapid slider adjustments don't each trigger
    // a wallpaper service re-prepare.
    private val speedDebounceHandler = Handler(Looper.getMainLooper())
    private val speedDebounceRunnable = Runnable {
        prefs.edit().putFloat(VideoWallpaperService.Companion.PREF_PLAYBACK_SPEED, currentSpeed).apply()
    }

    private val pickVideoLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) onVideoPicked(uri)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.versionText.text = getString(R.string.version_format, appVersionName())

        prefs = PreferenceManager.getDefaultSharedPreferences(this)
        gifPreview = GifPreview(binding.previewGif)
        binding.previewFrame.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            if (right - left != oldRight - oldLeft || bottom - top != oldBottom - oldTop) {
                applyCropToVideoPreview()
            }
        }

        currentSpeed = prefs.getFloat(VideoWallpaperService.Companion.PREF_PLAYBACK_SPEED, VideoWallpaperService.Companion.DEFAULT_SPEED)
        currentScalingMode = prefs.getInt(VideoWallpaperService.Companion.PREF_SCALING_MODE, VideoWallpaperService.Companion.DEFAULT_SCALING_MODE)

        setupSpeedControl()
        setupCropControl()
        setupPerspectiveControls()
        setupDepthControls()
        restoreSelection()

        binding.pickButton.setOnClickListener {
            pickVideoLauncher.launch(arrayOf("video/*", "image/gif"))
        }

        binding.setWallpaperButton.setOnClickListener {
            launchLiveWallpaperPicker()
        }
    }

    /** The installed app's own versionName, so the on-screen label can't drift from build.gradle.kts. */
    @Suppress("DEPRECATION")
    private fun appVersionName(): String = try {
        packageManager.getPackageInfo(packageName, 0).versionName ?: ""
    } catch (e: PackageManager.NameNotFoundException) {
        ""
    }

    // --- Speed control -------------------------------------------------

    /**
     * SeekBar progress (0..35) maps to speed 0.25x..2.0x in 0.05x steps,
     * with progress 15 landing exactly on 1.0x (normal speed) so the default
     * thumb position reads naturally as "no change."
     */
    private fun progressToSpeed(progress: Int): Float = 0.25f + (progress * 0.05f)
    private fun speedToProgress(speed: Float): Int = (((speed - 0.25f) / 0.05f) + 0.5f).toInt()

    private fun setupSpeedControl() {
        binding.speedSeekBar.progress = speedToProgress(currentSpeed).coerceIn(0, 35)
        updateSpeedLabel(currentSpeed)

        binding.speedSeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val speed = progressToSpeed(progress)
                updateSpeedLabel(speed)
                if (fromUser) {
                    currentSpeed = speed
                    applySpeedToPreview(speed)
                    gifPreview.setSpeed(speed)
                }
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                // Cancel any pending debounced write when the user starts
                // dragging again before the delay has elapsed.
                speedDebounceHandler.removeCallbacks(speedDebounceRunnable)
            }
            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                // Write to prefs 500ms after finger lifts — giving the user
                // time to make a second adjustment before the wallpaper
                // service does an expensive re-prepare.
                speedDebounceHandler.postDelayed(speedDebounceRunnable, 500L)
            }
        })
    }

    private fun updateSpeedLabel(speed: Float) {
        binding.speedValueText.text = String.format("%.2fx", speed)
    }

    private fun applySpeedToPreview(speed: Float) {
        val player = previewPlayer ?: return
        try {
            if (!player.isPlaying) player.start()
            player.playbackParams = PlaybackParams().setSpeed(speed)
        } catch (e: IllegalStateException) {
            // Player not in a state that accepts speed changes right now (e.g.
            // mid-teardown) — safe to ignore, the next prepare will apply it.
        }
    }

    // --- Crop / scaling mode control ------------------------------------

    private fun setupCropControl() {
        val initialCheckedId = if (currentScalingMode == MediaPlayer.VIDEO_SCALING_MODE_SCALE_TO_FIT) {
            binding.cropFitButton.id
        } else {
            binding.cropFillButton.id
        }
        binding.cropToggleGroup.check(initialCheckedId)

        binding.cropToggleGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            currentScalingMode = if (checkedId == binding.cropFitButton.id) {
                MediaPlayer.VIDEO_SCALING_MODE_SCALE_TO_FIT
            } else {
                MediaPlayer.VIDEO_SCALING_MODE_SCALE_TO_FIT_WITH_CROPPING
            }
            prefs.edit().putInt(VideoWallpaperService.Companion.PREF_SCALING_MODE, currentScalingMode).apply()
            applyCropToGifPreview()
            applyCropToVideoPreview()
            // Crop mode for VideoView itself is controlled by view scaleType,
            // which VideoView doesn't expose directly the way MediaPlayer does
            // for a raw Surface — the preview already fills its card via
            // layout_gravity=center, so this setting's visual effect is most
            // apparent once actually set as a wallpaper. We still persist it
            // here so the wallpaper service picks it up immediately.
        }
    }

    // --- Perspective Zoom -------------------------------------------------

    private fun setupPerspectiveControls() {
        val enabled = prefs.getBoolean(VideoWallpaperService.PREF_PERSPECTIVE_ENABLED, false)
        binding.perspectiveSwitch.isChecked = enabled
        binding.tiltSettingsButton.isEnabled = enabled
        updateTiltSettingsLabel()
        binding.perspectiveSwitch.setOnCheckedChangeListener { _, checked ->
            prefs.edit().putBoolean(VideoWallpaperService.PREF_PERSPECTIVE_ENABLED, checked).apply()
            updateTiltButtonEnabled()
        }
        binding.tiltSettingsButton.setOnClickListener { showTiltSettings() }
    }

    private fun setupDepthControls() {
        binding.depthSwitch.isChecked = prefs.getBoolean(VideoWallpaperService.PREF_DEPTH_ENABLED, false)
        binding.depthSettingsButton.isEnabled = binding.depthSwitch.isChecked
        binding.depthSwitch.setOnCheckedChangeListener { _, enabled ->
            prefs.edit().putBoolean(VideoWallpaperService.PREF_DEPTH_ENABLED, enabled).apply()
            binding.depthSettingsButton.isEnabled = enabled
            updateTiltButtonEnabled()
        }
        binding.depthSettingsButton.setOnClickListener { showDepthSettings() }
    }

    private fun updateTiltButtonEnabled() {
        binding.tiltSettingsButton.isEnabled = binding.perspectiveSwitch.isChecked ||
            (binding.depthRow.visibility == View.VISIBLE && binding.depthSwitch.isChecked)
    }

    private fun showDepthSettings() {
        val padding = (20f * resources.displayMetrics.density).roundToInt()
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, padding, padding, padding)
        }
        fun addSlider(label: Int, key: String, initial: Int, upperBound: Int) {
            val text = TextView(this).apply { setTextColor(getColor(R.color.text_primary)) }
            val slider = SeekBar(this).apply {
                max = upperBound
                progress = prefs.getInt(key, initial).coerceIn(0, max)
            }
            text.text = getString(label, slider.progress)
            slider.contentDescription = text.text
            slider.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    text.text = getString(label, progress)
                    slider.contentDescription = text.text
                    prefs.edit().putInt(key, progress).apply()
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
                override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
            })
            content.addView(text)
            content.addView(slider)
        }
        addSlider(R.string.depth_strength, VideoWallpaperService.PREF_DEPTH_STRENGTH, 100, 250)
        addSlider(R.string.depth_convergence, VideoWallpaperService.PREF_DEPTH_CONVERGENCE, 50, 100)
        addSlider(R.string.depth_smoothing, VideoWallpaperService.PREF_DEPTH_SMOOTHING, 75, 95)
        content.addView(CheckBox(this).apply {
            setText(R.string.depth_diagnostic)
            isChecked = prefs.getBoolean(VideoWallpaperService.PREF_DEPTH_DIAGNOSTIC, false)
            setOnCheckedChangeListener { _, checked ->
                prefs.edit().putBoolean(VideoWallpaperService.PREF_DEPTH_DIAGNOSTIC, checked).apply()
            }
        })
        content.addView(TextView(this).apply { setText(R.string.depth_settings_hint) })
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.depth_settings)
            .setView(content)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun updateTiltSettingsLabel() {
        val angle = prefs.getInt(
            VideoWallpaperService.PREF_MAX_TILT_DEGREES,
            VideoWallpaperService.DEFAULT_MAX_TILT_DEGREES
        ).coerceIn(1, VideoWallpaperService.MAX_TILT_DEGREES)
        binding.tiltSettingsButton.text = getString(R.string.tilt_button_format, angle)
    }

    private fun showTiltSettings() {
        val padding = (20f * resources.displayMetrics.density).roundToInt()
        val angleText = TextView(this).apply {
            setTextColor(getColor(R.color.text_primary))
            textSize = 16f
        }
        val slider = SeekBar(this).apply {
            min = 1 // minSdk 26
            max = VideoWallpaperService.MAX_TILT_DEGREES
            progress = prefs.getInt(
                VideoWallpaperService.PREF_MAX_TILT_DEGREES,
                VideoWallpaperService.DEFAULT_MAX_TILT_DEGREES
            ).coerceIn(1, max)
        }
        angleText.text = getString(R.string.tilt_angle_format, slider.progress)
        slider.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val angle = progress.coerceIn(1, VideoWallpaperService.MAX_TILT_DEGREES)
                angleText.text = getString(R.string.tilt_angle_format, angle)
                prefs.edit().putInt(VideoWallpaperService.PREF_MAX_TILT_DEGREES, angle).apply()
                updateTiltSettingsLabel()
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })
        val standard = Button(this).apply {
            text = getString(R.string.tilt_preset_standard)
            setOnClickListener { slider.progress = VideoWallpaperService.DEFAULT_MAX_TILT_DEGREES }
        }
        val extreme = Button(this).apply {
            text = getString(R.string.tilt_preset_extreme)
            setOnClickListener { slider.progress = VideoWallpaperService.EXTREME_TILT_DEGREES }
        }
        val presets = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(standard, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(extreme, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
        val hint = TextView(this).apply {
            text = getString(R.string.tilt_explanation)
            setTextColor(getColor(R.color.text_secondary))
            textSize = 12f
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, padding, padding, padding)
            addView(angleText)
            addView(slider)
            addView(presets)
            addView(hint)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.maximum_tilt)
            .setView(content)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    // --- Video selection -------------------------------------------------

    private fun restoreSelection() {
        val saved = prefs.getString(VideoWallpaperService.Companion.PREF_VIDEO_URI, null)
        if (saved.isNullOrBlank()) return

        val uri = try {
            Uri.parse(saved)
        } catch (e: Exception) {
            // Stored value was somehow malformed — treat as no selection
            // rather than crashing on launch.
            null
        } ?: return

        // Confirm we still hold permission; if not, treat as no selection.
        val stillGranted = contentResolver.persistedUriPermissions.any {
            it.uri == uri && it.isReadPermission
        }
        if (stillGranted) {
            selectedVideoUri = uri
            showPreview(uri)
        }
    }

    private fun onVideoPicked(uri: Uri) {
        // Persist permission so the wallpaper service can still read this file
        // after the picker activity closes, and across device reboots.
        try {
            contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        } catch (e: SecurityException) {
            Toast.makeText(this, "Couldn't get permanent access to that file", Toast.LENGTH_LONG).show()
            return
        }

        if (GifFiles.looksLikeGif(contentResolver, uri)) {
            // Validate before committing, so a damaged or oversized GIF never
            // replaces a working selection.
            loadGifPreview(uri, persistSelection = true)
            return
        }

        selectedVideoUri = uri
        prefs.edit().putString(VideoWallpaperService.Companion.PREF_VIDEO_URI, uri.toString()).apply()
        showPreview(uri)
    }

    // --- Video preview crop ------------------------------------------------

    /**
     * Makes the video preview show the chosen crop mode the way the wallpaper
     * does. VideoView always fits the whole picture inside its own bounds, so
     * rather than replacing it, we size the view itself: for Fit it is the
     * largest size that fits the preview card, for Fill the smallest size
     * that covers it, and the card (the parent frame) clips whatever sticks
     * out. The size keeps the video's aspect ratio, so VideoView adds no
     * letterboxing of its own. Does nothing until the player knows the
     * video's size and the frame has been laid out.
     */
    private fun applyCropToVideoPreview() {
        val player = previewPlayer ?: return
        val frame = binding.previewFrame
        val videoW = try { player.videoWidth } catch (e: IllegalStateException) { 0 }
        val videoH = try { player.videoHeight } catch (e: IllegalStateException) { 0 }
        val frameW = frame.width
        val frameH = frame.height
        if (videoW <= 0 || videoH <= 0 || frameW <= 0 || frameH <= 0) return

        val scaleX = frameW.toFloat() / videoW
        val scaleY = frameH.toFloat() / videoH
        val scale = if (currentScalingMode == MediaPlayer.VIDEO_SCALING_MODE_SCALE_TO_FIT) {
            min(scaleX, scaleY)
        } else {
            max(scaleX, scaleY)
        }
        val width = (videoW * scale).roundToInt()
        val height = (videoH * scale).roundToInt()

        val params = binding.previewVideo.layoutParams as? FrameLayout.LayoutParams ?: return
        if (params.width != width || params.height != height || params.gravity != Gravity.CENTER) {
            params.width = width
            params.height = height
            params.gravity = Gravity.CENTER
            binding.previewVideo.layoutParams = params
        }
    }

    // --- GIF preview ------------------------------------------------------

    private fun applyCropToGifPreview() {
        binding.previewGif.scaleType =
            if (currentScalingMode == MediaPlayer.VIDEO_SCALING_MODE_SCALE_TO_FIT) {
                ImageView.ScaleType.FIT_CENTER
            } else {
                ImageView.ScaleType.CENTER_CROP
            }
    }

    /**
     * Loads [uri] as a GIF in the background. On success it becomes the
     * selection (saved to prefs only when [persistSelection] is true, i.e.
     * the user just picked it) and the preview switches to the GIF. On
     * failure the previous selection and preview are left alone.
     */
    private fun loadGifPreview(uri: Uri, persistSelection: Boolean) {
        gifPreview.load(contentResolver, uri) { ok ->
            if (!ok) {
                if (persistSelection) {
                    Toast.makeText(this, getString(R.string.error_gif_unusable), Toast.LENGTH_LONG).show()
                    // Give back the permission we took for a file we won't use,
                    // unless it is the file already selected.
                    if (uri != selectedVideoUri) {
                        try {
                            contentResolver.releasePersistableUriPermission(
                                uri,
                                Intent.FLAG_GRANT_READ_URI_PERMISSION
                            )
                        } catch (e: SecurityException) {
                            // Nothing to release.
                        }
                    }
                } else {
                    // Restoring a saved selection that no longer loads: treat as no selection.
                    selectedVideoUri = null
                }
                return@load
            }

            selectedVideoUri = uri
            binding.depthRow.visibility = View.GONE
            updateTiltButtonEnabled()
            if (persistSelection) {
                prefs.edit().putString(VideoWallpaperService.Companion.PREF_VIDEO_URI, uri.toString()).apply()
            }
            showingGif = true

            binding.previewVideo.stopPlayback()
            binding.previewVideo.visibility = View.GONE
            previewPlayer = null
            binding.noVideoText.visibility = View.GONE
            binding.previewGif.visibility = View.VISIBLE
            applyCropToGifPreview()
            gifPreview.setSpeed(currentSpeed)
            if (lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) {
                gifPreview.start()
            }
            binding.setWallpaperButton.isEnabled = true
        }
    }

    private fun showPreview(uri: Uri) {
        if (GifFiles.looksLikeGif(contentResolver, uri)) {
            loadGifPreview(uri, persistSelection = false)
        } else {
            showVideoPreview(uri)
        }
    }

    private fun showVideoPreview(uri: Uri) {
        binding.depthRow.visibility = View.GONE
        updateTiltButtonEnabled()
        Thread {
            val compatible = DepthTracks.matches(applicationContext.contentResolver, uri)
            runOnUiThread {
                if (!isDestroyed && selectedVideoUri == uri && !showingGif) {
                    binding.depthRow.visibility = if (compatible) View.VISIBLE else View.GONE
                    updateTiltButtonEnabled()
                }
            }
        }.start()
        showingGif = false
        gifPreview.stop()
        binding.previewGif.visibility = View.GONE
        binding.noVideoText.visibility = View.GONE
        binding.previewVideo.visibility = View.VISIBLE
        binding.previewVideo.setVideoURI(uri)
        binding.previewVideo.setOnPreparedListener { mp ->
            mp.isLooping = true
            mp.setVolume(0f, 0f)
            previewPlayer = mp
            applyCropToVideoPreview()
            binding.previewVideo.start()
            applySpeedToPreview(currentSpeed)
        }

        binding.setWallpaperButton.isEnabled = true
    }

    private fun launchLiveWallpaperPicker() {
        if (selectedVideoUri == null) {
            Toast.makeText(this, getString(R.string.select_video_first), Toast.LENGTH_SHORT).show()
            return
        }

        val intent = Intent(WallpaperManager.ACTION_CHANGE_LIVE_WALLPAPER)
        intent.putExtra(
            WallpaperManager.EXTRA_LIVE_WALLPAPER_COMPONENT,
            ComponentName(this, VideoWallpaperService::class.java)
        )

        if (intent.resolveActivity(packageManager) != null) {
            startActivity(intent)
        } else {
            Toast.makeText(this, getString(R.string.error_live_wallpaper_unavailable), Toast.LENGTH_LONG).show()
        }
    }

    override fun onResume() {
        super.onResume()
        if (showingGif) {
            gifPreview.start()
            return
        }
        selectedVideoUri?.let {
            if (!binding.previewVideo.isPlaying) {
                binding.previewVideo.start()
            }
        }
    }

    override fun onPause() {
        super.onPause()
        gifPreview.pause()
        if (binding.previewVideo.isPlaying) {
            binding.previewVideo.pause()
        }
        // previewPlayer is deliberately kept: VideoView reuses the same
        // MediaPlayer when the activity resumes, and clearing it here left
        // the speed slider with nothing to control until a new video was
        // picked. If VideoView does release its player (surface destroyed),
        // its prepared listener runs again and replaces this reference, and
        // applySpeedToPreview already tolerates a stale player.
    }

    override fun onDestroy() {
        super.onDestroy()
        gifPreview.release()
        speedDebounceHandler.removeCallbacks(speedDebounceRunnable)
    }
}
