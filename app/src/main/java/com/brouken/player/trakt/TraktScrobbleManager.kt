package com.brouken.player.trakt

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import com.brouken.player.tmdb.CinemetaClient
import com.brouken.player.utils.DebugLogger
import kotlinx.coroutines.*

/**
 * Trakt Scrobble Manager
 *
 * Manages the scrobbling state machine and displays an in-player submission
 * status overlay after Trakt confirms each request. Periodic progress updates
 * stay silent to avoid distracting the viewer.
 */
class TraktScrobbleManager(
    private val context: Context,
    private val accessToken: String,
    private val clientId: String,
    private val overlay: TraktSubmissionOverlay? = null,
    private val cinemetaBaseUrl: String? = null,
    private val showToasts: Boolean = true
) {
    companion object {
        private const val TAG = "TraktScrobble"
        private const val PROGRESS_UPDATE_INTERVAL_MS = 15 * 60 * 1000L  // 15 minutes
        private const val TRANSIENT_OVERLAY_REFRESH_MS = 300L  // Throttle frequent scrub updates

        internal fun resolveImdbId(current: String?, incoming: String?, explicit: Boolean): String? {
            return if (explicit) current else incoming ?: current
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    // Current media being tracked
    private var currentImdbId: String? = null
    private var currentTmdbId: Int? = null
    private var currentSeason: Int? = null
    private var currentEpisode: Int? = null
    private var currentMediaType: TraktMediaType = TraktMediaType.MOVIE
    private var currentTitle: String = ""
    private var currentYear: Int? = null
    private var currentPosterUrl: String? = null
    /** Flag true if an explicit IMDb ID was provided from an intent (e.g., tt1760454). Prevent async overwrite. */
    private var explicitImdbIdProvided: Boolean = false

    // State tracking
    private var isTracking = false
    private var lastAction: String? = null
    /** Guard so repeated progress updates cannot enqueue duplicate overlays. */
    private var lastOverlayKey: String? = null
    private var lastOverlayTimeMs = 0L
    private var lastKnownProgress: Float = 0.1f
    /** True once the first-play overlay has been shown for the current session. */
    private var hasShownPlayStartOverlay = false

    // Progress timer
    private var progressRunnable: Runnable? = null

    /**
     * Set the current media to track
     * Call this before starting playback
     *
     * @param explicitImdbId true when IMDB ID came from an explicit intent/URL parameter
     *   (e.g., "tt1760454"). Explicit IDs must never be overwritten by async Cinemeta lookups.
     */
    fun setMedia(
        imdbId: String?,
        tmdbId: Int?,
        title: String,
        season: Int? = null,
        episode: Int? = null,
        explicitImdbId: Boolean = false,
        year: Int? = null
    ) {
        explicitImdbIdProvided = explicitImdbId
        currentImdbId = imdbId
        currentTmdbId = tmdbId
        currentTitle = title
        currentSeason = season
        currentEpisode = episode
        currentYear = year
        currentPosterUrl = null
        currentMediaType = if (season != null && episode != null) {
            TraktMediaType.EPISODE
        } else {
            TraktMediaType.MOVIE
        }
        lastOverlayKey = null
        hasShownPlayStartOverlay = false
        DebugLogger.log(TAG, "Media set: $title (IMDB: $imdbId, TMDB: $tmdbId, S${season ?: "?"}E${episode ?: "?"}, explicit=$explicitImdbId)")
        fetchDisplayMetadata(imdbId)
    }

    /**
     * Resolve the authoritative IMDB ID when async lookups are available.
     * If an explicit IMDb ID was provided from an intent (e.g., tt1760454), it takes
     * priority and overrides any incoming ID. If the current ID is null the incoming
     * one fills the gap. If neither is available the result is null.
     */
    /**
     * Update IMDB ID after async resolution (e.g., from Cinemeta)
     * Call this when IMDB ID becomes available after initial playback start
     */
    fun updateImdbId(imdbId: String?, title: String? = null) {
        val resolvedImdbId = resolveImdbId(currentImdbId, imdbId, explicitImdbIdProvided)
        if (resolvedImdbId == currentImdbId && imdbId != currentImdbId) {
            DebugLogger.log(TAG, "Ignoring async IMDB update because an explicit ID is authoritative")
            return
        }
        DebugLogger.log(TAG, "╔══════════════════════════════════════════════════════════════════╗")
        DebugLogger.log(TAG, "║  IMDB ID UPDATED (from Cinemeta)                                 ║")
        DebugLogger.log(TAG, "╚══════════════════════════════════════════════════════════════════╝")
        DebugLogger.log(TAG, "  Old IMDB: $currentImdbId → New IMDB: $imdbId")

        val idChanged = resolvedImdbId != currentImdbId
        currentImdbId = resolvedImdbId
        if (title != null && title.isNotBlank()) {
            currentTitle = title
            DebugLogger.log(TAG, "  Title updated: $currentTitle")
        }
        if (idChanged) {
            currentPosterUrl = null
            lastOverlayKey = null
            fetchDisplayMetadata(resolvedImdbId)
        }

        DebugLogger.log(TAG, "  isTracking: $isTracking, canScrobble: ${canScrobble()}")

        // KEY FIX: If we're already tracking and NOW have valid IDs,
        // immediately send scrobble start to Trakt!
        if (isTracking && canScrobble()) {
            DebugLogger.log(TAG, "  ★ Re-sending scrobble START with new IMDB ID...")
            scope.launch {
                val response = TraktClient.scrobbleStart(
                    accessToken, clientId, currentMediaType,
                    currentImdbId, currentTmdbId, currentSeason, currentEpisode, lastKnownProgress
                )
                if (response != null) {
                    lastAction = response.action
                    DebugLogger.log(TAG, "  ★ Re-scrobble response: ${response.action}")
                    postOverlay(getStatusLabel(response.action, lastKnownProgress), lastKnownProgress)
                } else {
                    DebugLogger.log(TAG, "  ✗ Re-scrobble failed - null response")
                }
            }
        } else {
            DebugLogger.log(TAG, "  Not re-scrobbling (isTracking=$isTracking, canScrobble=${canScrobble()})")
        }
    }

    /**
     * Called when playback starts or resumes
     */
    fun onPlaybackStarted(progress: Float) {
        DebugLogger.log(TAG, "onPlaybackStarted called, progress: $progress%")
        DebugLogger.log(TAG, "  currentImdbId: $currentImdbId, currentTmdbId: $currentTmdbId")
        DebugLogger.log(TAG, "  currentTitle: $currentTitle")
        DebugLogger.log(TAG, "  accessToken: ${if (accessToken.isNotBlank()) "SET" else "EMPTY"}")
        DebugLogger.log(TAG, "  clientId: ${if (clientId.isNotBlank()) "SET" else "EMPTY"}")

        val wasTracking = isTracking
        isTracking = true
        if (!wasTracking) lastOverlayKey = null
        lastKnownProgress = progress

        // Only make API call if we have valid IDs
        if (!canScrobble()) {
            DebugLogger.log(TAG, "Skipping API call - no valid media IDs")
            return
        }

        scope.launch {
            val response = TraktClient.scrobbleStart(
                accessToken, clientId, currentMediaType,
                currentImdbId, currentTmdbId, currentSeason, currentEpisode, progress
            )

            if (response != null) {
                lastAction = response.action
                DebugLogger.log(TAG, "Scrobble start response: ${response.action}")
                // Show overlay on first play, then only on pauses afterward
                if (!hasShownPlayStartOverlay) {
                    postOverlay(getStatusLabel(response.action, progress), progress)
                    hasShownPlayStartOverlay = true
                } else {
                    // After first play, only show on pause (handled in onPlaybackPaused)
                }
            } else {
                DebugLogger.log(TAG, "Scrobble start failed - null response")
            }
        }

        // Start progress update timer (every 15 min)
        startProgressTimer()
    }

    /**
     * Called when playback is paused
     */
    fun onPlaybackPaused(progress: Float) {
        DebugLogger.log(TAG, "onPlaybackPaused called, progress: $progress%, isTracking: $isTracking")

        if (!isTracking) {
             DebugLogger.log(TAG, "Skipping pause - not currently tracking")
             return
        }

        lastKnownProgress = progress

        if (!canScrobble()) {
             DebugLogger.log(TAG, "Skipping pause API call - cannot scrobble")
             return
        }

        DebugLogger.log(TAG, "Sending pause to Trakt...")
        stopProgressTimer()

        scope.launch {
            val response = TraktClient.scrobblePause(
                accessToken, clientId, currentMediaType,
                currentImdbId, currentTmdbId, currentSeason, currentEpisode, progress
            )

            if (response != null) {
                lastAction = response.action
                DebugLogger.log(TAG, "Pause response: ${response.action}")
                // Keep the overlay on screen for the whole pause, not just 7 seconds.
                postOverlay(getStatusLabel(response.action, progress), progress, paused = true)
            } else {
                 DebugLogger.log(TAG, "Pause failed - null response")
            }

            // Also sync to Trakt's playback progress (Continue Watching)
            TraktClient.syncPlaybackProgress(
                accessToken, clientId, currentMediaType,
                currentImdbId, currentTmdbId, currentSeason, currentEpisode, progress
            )
        }
    }

    /**
     * Called when playback stops (user exits or video ends)
     *
     * If progress > 80%: Marked as WATCHED
     * If progress 1-79%: Saved as paused
     */
    fun onPlaybackStopped(progress: Float) {
        DebugLogger.log(TAG, "onPlaybackStopped called, progress: $progress%, isTracking: $isTracking")

        if (!isTracking) {
             DebugLogger.log(TAG, "Skipping stop - not currently tracking")
             return
        }

        stopProgressTimer()
        isTracking = false
        lastKnownProgress = progress

        if (!canScrobble()) {
             DebugLogger.log(TAG, "Skipping stop API call - cannot scrobble")
             return
        }

        DebugLogger.log(TAG, "Sending stop to Trakt...")
        scope.launch {
            val response = TraktClient.scrobbleStop(
                accessToken, clientId, currentMediaType,
                currentImdbId, currentTmdbId, currentSeason, currentEpisode, progress
            )

            if (response != null) {
                lastAction = response.action
                DebugLogger.log(TAG, "Stop response: ${response.action}")
                postOverlay(getStatusLabel(response.action, progress), progress)

                // If marked as watched (scrobbled), also add to history
                // If paused, sync playback progress
                if (response.action == "scrobble" || progress >= 80f) {
                    TraktClient.syncToHistory(
                        accessToken, clientId, currentMediaType,
                        currentImdbId, currentTmdbId, currentSeason, currentEpisode
                    )
                } else {
                    TraktClient.syncPlaybackProgress(
                        accessToken, clientId, currentMediaType,
                        currentImdbId, currentTmdbId, currentSeason, currentEpisode, progress
                    )
                }
            } else {
                 DebugLogger.log(TAG, "Stop failed - null response")
                 // Still try to sync progress even if scrobble failed
                 TraktClient.syncPlaybackProgress(
                     accessToken, clientId, currentMediaType,
                     currentImdbId, currentTmdbId, currentSeason, currentEpisode, progress
                 )
            }
        }
    }

    /**
     * Called periodically to update progress (every 15 min)
     * Sends a silent scrobble/start to update Trakt's "Now Watching".
     * Deliberately does not display an overlay.
     */
    fun onProgressUpdate(progress: Float) {
        if (!canScrobble() || !isTracking) return

        DebugLogger.log(TAG, "Progress update: $progress%")
        lastKnownProgress = progress

        scope.launch {
            // Silent update - no notification
            TraktClient.scrobbleStart(
                accessToken, clientId, currentMediaType,
                currentImdbId, currentTmdbId, currentSeason, currentEpisode, progress
            )
        }
    }

    private fun fetchDisplayMetadata(imdbId: String?) {
        if (imdbId.isNullOrBlank() || cinemetaBaseUrl.isNullOrBlank()) return
        val type = if (currentMediaType == TraktMediaType.EPISODE) "series" else "movie"
        scope.launch {
            val metadata = try {
                CinemetaClient().getDisplayMetadata(cinemetaBaseUrl, type, imdbId)
            } catch (e: Exception) {
                null
            } ?: return@launch

            mainHandler.post {
                // Ignore metadata from a previous video if media changed while the request ran.
                if (currentImdbId != imdbId) return@post
                metadata.posterUrl?.let { if (it.isNotBlank()) currentPosterUrl = it }
                if (currentYear == null) metadata.year?.let { currentYear = it }
                metadata.title?.let { title ->
                    if (title.isNotBlank()) currentTitle = title
                }
            }
        }
    }

    /**
     * Queue a status overlay for a confirmed Trakt response. The key includes the
     * IMDb ID and status so repeated progress updates or re-resolved IDs do not
     * stack duplicate notifications.
     */
    private fun postOverlay(status: String, progress: Float, paused: Boolean = false) {
        val key = "${currentImdbId ?: ""}|$status|$paused"
        val now = System.currentTimeMillis()
        if (paused) {
            // Persistent while paused; repeated pauses must not rebuild the view.
            if (lastOverlayKey == key) return
        } else {
            // Transient overlays refresh at most every few milliseconds of scrubbing.
            if (now - lastOverlayTimeMs < TRANSIENT_OVERLAY_REFRESH_MS) return
            lastOverlayTimeMs = now
        }
        lastOverlayKey = key

        val titleSnapshot = currentTitle.ifBlank { "Unknown" }
        mainHandler.post {
            val target = overlay
            if (target != null) {
                target.show(
                    title = titleSnapshot,
                    year = currentYear,
                    season = if (currentMediaType == TraktMediaType.EPISODE) currentSeason else null,
                    episode = if (currentMediaType == TraktMediaType.EPISODE) currentEpisode else null,
                    progress = progress,
                    status = status,
                    posterUrl = currentPosterUrl,
                    paused = paused
                )
            } else if (showToasts) {
                Toast.makeText(context, "✓ $status", Toast.LENGTH_SHORT).show()
            }
        }
    }

    /**
     * Show the in-player overlay for the current media without a new Trakt submission.
     * Used for transient states such as scrubbing ("Seeking") or informational playback cards.
     */
    fun showNowPlaying(status: String, progress: Float, paused: Boolean = false) {
        lastKnownProgress = progress
        postOverlay(status, progress, paused)
    }

    private fun getStatusLabel(action: String?, progress: Float): String {
        return when (action) {
            "scrobble" -> if (progress >= 80f) "Watched on Trakt" else "Submitted to Trakt"
            "pause" -> "Paused on Trakt"
            "start" -> "Now tracking"
            null -> "Submitted to Trakt"
            else -> "Submitted to Trakt"
        }
    }

    private fun startProgressTimer() {
        stopProgressTimer()

        progressRunnable = object : Runnable {
            override fun run() {
                // This will be called to trigger progress updates
                // The actual progress is calculated by PlayerActivity
                mainHandler.postDelayed(this, PROGRESS_UPDATE_INTERVAL_MS)
            }
        }
        mainHandler.postDelayed(progressRunnable!!, PROGRESS_UPDATE_INTERVAL_MS)
    }

    private fun stopProgressTimer() {
        progressRunnable?.let { mainHandler.removeCallbacks(it) }
        progressRunnable = null
    }

    private fun canScrobble(): Boolean {
        DebugLogger.log(TAG, "Checking canScrobble()...")
        if (accessToken.isBlank()) {
             DebugLogger.log(TAG, "  NO: Access token is blank")
             return false
        }
        if (clientId.isBlank()) {
             DebugLogger.log(TAG, "  NO: Client ID is blank")
             return false
        }
        if (currentMediaType == TraktMediaType.EPISODE && (currentSeason == null || currentEpisode == null)) {
            DebugLogger.log(TAG, "  NO: Episode identification is incomplete")
            return false
        }
        if (currentImdbId.isNullOrBlank() && currentTmdbId == null) {
            DebugLogger.log(TAG, "  NO: No IMDB or TMDB ID (Imdb: $currentImdbId, Tmdb: $currentTmdbId)")
            return false
        }
        DebugLogger.log(TAG, "  YES: Ready to scrobble")
        return true
    }

    /**
     * Clean up resources
     */
    fun release() {
        stopProgressTimer()
        scope.cancel()
        isTracking = false
    }

    /**
     * Dismiss the overlay (e.g., when player controls are no longer visible).
     */
    fun releaseOverlay() {
        overlay?.dismiss()
        lastOverlayKey = null
        lastOverlayTimeMs = 0L
    }
}
