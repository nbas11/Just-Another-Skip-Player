package com.brouken.player.trakt

import android.app.Activity
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import coil.load
import com.brouken.player.R
import com.brouken.player.PlayerActivity

/** Non-focusable, in-player Trakt status notification suitable for Android TV. */
class TraktSubmissionOverlay(private val activity: Activity) {
    companion object {
        private const val DISPLAY_DURATION_MS = 7_000L
    }

    private val handler = Handler(Looper.getMainLooper())
    private var overlay: View? = null
    private var dismissRunnable: Runnable? = null
    private var displayToken = 0

    fun show(
        title: String,
        year: Int?,
        season: Int?,
        episode: Int?,
        progress: Float,
        status: String,
        posterUrl: String?,
        paused: Boolean = false
    ) {
        // Only show overlay when controller is fully visible.
        if (!PlayerActivity.controllerVisibleFully) {
            return
        }

        if (activity.isFinishing || activity.isDestroyed) return

        dismiss()
        val token = ++displayToken
        val root = LayoutInflater.from(activity).inflate(R.layout.trakt_overlay, null, false)
        root.isFocusable = false
        root.isFocusableInTouchMode = false
        root.isClickable = false
        root.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO

        root.findViewById<TextView>(R.id.trakt_overlay_title).text = title
        root.findViewById<TextView>(R.id.trakt_overlay_details).text = buildDetails(year, season, episode, progress)
        root.findViewById<TextView>(R.id.trakt_overlay_status).apply {
            text = status
            setTextColor(Color.rgb(105, 240, 174))
        }

        val poster = root.findViewById<ImageView>(R.id.trakt_overlay_poster)
        if (posterUrl.isNullOrBlank()) {
            poster.visibility = View.GONE
        } else {
            poster.visibility = View.VISIBLE
            poster.load(posterUrl) {
                crossfade(true)
                listener(onError = { _, _ ->
                    if (displayToken == token) poster.visibility = View.GONE
                })
            }
        }

        val content = activity.findViewById<ViewGroup>(android.R.id.content)
        val margin = (16 * activity.resources.displayMetrics.density).toInt()
        val params = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.CENTER_HORIZONTAL
        ).apply {
            setMargins(margin, margin, margin, margin)
        }
        content.addView(root, params)
        overlay = root

        if (!paused) {
            dismissRunnable = Runnable { if (displayToken == token) dismiss() }.also {
                handler.postDelayed(it, DISPLAY_DURATION_MS)
            }
        }
    }

    fun dismiss() {
        dismissRunnable?.let(handler::removeCallbacks)
        dismissRunnable = null
        overlay?.let { (it.parent as? ViewGroup)?.removeView(it) }
        overlay = null
    }

    /** Immediately hides and cancels pending dismissal callbacks. */
    fun release() {
        dismiss()
        handler.removeCallbacksAndMessages(null)
    }

    private fun buildDetails(year: Int?, season: Int?, episode: Int?, progress: Float): String {
        val parts = mutableListOf<String>()
        year?.let { parts += it.toString() }
        if (season != null && episode != null) parts += "S%02dE%02d".format(season, episode)
        parts += "%.1f%%".format(progress.coerceIn(0f, 100f))
        return parts.joinToString(" • ")
    }
}