package dev.kc4ca.doomshared.watcher

import java.util.UUID

/**
 * Pure, deterministic state machine correlating `logcat -b events` share
 * transitions with `dumpsys activity permissions` URI grants.
 *
 * Shared by BOTH Root mode and Shizuku mode — zero Android/IPC dependencies
 * so every edge case (cancel, stale grant diff, Gallery rejection, video
 * recording, fast target tap) is unit-testable in isolation.
 */
class ShareStreamTracker(
    private val snapshotGrants: () -> List<UriPermissionsParser.UriGrant>,
    private val isSystemUiOwnedMedia: (uri: String) -> Boolean,
    private val onShareResolved: (ResolvedShare) -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
    private val sleepMs: (Long) -> Unit = Thread::sleep,
    private val idGenerator: () -> String = { UUID.randomUUID().toString() },
    private val log: (String) -> Unit = {},
) {

    data class ResolvedShare(
        val sessionId: String,
        val uri: String,
        val mimeType: String,
        val isVideo: Boolean,
        val userId: Int,
        val targetPackage: String,
    )

    private data class PendingChooser(
        val token: String,
        val chooserPkg: String,
        val userId: Int,
        val openedAt: Long,
        var finishedAt: Long? = null,
        var callerPkg: String? = null,
        var chooserCandidateUris: Set<String> = emptySet(),
        val baselineTargetGrants: Set<Pair<String, String>>,
        var consumed: Boolean = false,
    )

    private var pending: PendingChooser? = null

    /** Process a single parsed event line. Must be called serially on the stream reader thread. */
    fun onEvent(event: EventsLogParser.Event) {
        when (event) {
            is EventsLogParser.Event.ChooserCreated -> handleChooserCreated(event)
            is EventsLogParser.Event.ActivityCaller -> handleActivityCaller(event)
            is EventsLogParser.Event.SendCreated -> handleSendCreated(event)
            is EventsLogParser.Event.ActivityFinished -> handleActivityFinished(event)
        }
    }

    private fun handleChooserCreated(e: EventsLogParser.Event.ChooserCreated) {
        val now = clock()
        val grants = runCatching { snapshotGrants() }.getOrDefault(emptyList())
            .filter { it.userId == e.userId && it.isLiveMediaItemGrant() }

        val chooserUris = grants
            .filter { it.targetPkg == e.componentPkg }
            .map { it.uri }
            .toSet()

        val baseline = grants
            .filter { it.targetPkg != e.componentPkg }
            .map { it.targetPkg to it.uri }
            .toSet()

        pending = PendingChooser(
            token = e.token,
            chooserPkg = e.componentPkg,
            userId = e.userId,
            openedAt = now,
            chooserCandidateUris = chooserUris,
            baselineTargetGrants = baseline,
        )
        log(
            "chooser opened pkg=${e.componentPkg} token=${e.token} " +
                "chooserUris=${chooserUris.size} baseline=${baseline.size}",
        )
    }

    private fun handleActivityCaller(e: EventsLogParser.Event.ActivityCaller) {
        val p = pending ?: return
        if (p.consumed) return
        if (e.launchedPkg == p.chooserPkg && p.callerPkg == null) {
            p.callerPkg = e.callerPkg
            log("chooser caller observed: ${e.callerPkg}")
        }
    }

    private fun handleActivityFinished(e: EventsLogParser.Event.ActivityFinished) {
        val p = pending ?: return
        if (p.token == e.token && e.componentPkg == p.chooserPkg) {
            p.finishedAt = clock()
            log("chooser finished token=${e.token} consumed=${p.consumed}")
        }
    }

    private fun handleSendCreated(e: EventsLogParser.Event.SendCreated) {
        val p = pending ?: return
        if (p.consumed) return

        val now = clock()
        if (e.userId != p.userId) return
        if (now - p.openedAt > MAX_CHOOSER_WINDOW_MS) {
            pending = null
            return
        }
        // If chooser already finished long ago, this ACTION_SEND is unrelated.
        val finishedAt = p.finishedAt
        if (finishedAt != null && now - finishedAt > FINISH_GRACE_MS) {
            pending = null
            return
        }
        // Never treat chooser itself or our own app as a share target.
        if (e.targetPkg == p.chooserPkg || e.targetPkg == SELF_PACKAGE) return

        // Strict SystemUI caller gate: if sysui_multi_action already told us
        // the caller was a non-SystemUI app (e.g. Gallery / Photos), reject.
        val caller = p.callerPkg
        if (caller != null && caller != SYSTEMUI_PACKAGE) {
            log("ignored non-systemui share from caller=$caller target=${e.targetPkg}")
            p.consumed = true
            return
        }

        val resolvedUri = resolveTargetUri(p, e)
        if (resolvedUri == null) {
            log("no exact MediaStore URI grant matched for target=${e.targetPkg}; ignoring")
            return
        }

        // If sysui_multi_action hadn't arrived yet (very fast user tap or OEM
        // ROM), fall back to checking MediaStore owner_package_name on the exact URI.
        if (caller == null && !isSystemUiOwnedMedia(resolvedUri)) {
            log("ignored share whose URI is not owned by SystemUI: $resolvedUri")
            p.consumed = true
            return
        }

        p.consumed = true
        val sessionId = idGenerator()
        log("resolved share session=$sessionId target=${e.targetPkg} uri=$resolvedUri mime=${e.mimeType}")
        onShareResolved(
            ResolvedShare(
                sessionId = sessionId,
                uri = resolvedUri,
                mimeType = e.mimeType,
                isVideo = e.mimeType.startsWith("video/"),
                userId = e.userId,
                targetPackage = e.targetPkg,
            ),
        )
    }

    /**
     * Resolve the exact MediaStore URI for [e.targetPkg] from live AMS URI grants.
     * Retries briefly in case AMS flushes the grant a few milliseconds after
     * `wm_create_activity`.
     */
    private fun resolveTargetUri(
        p: PendingChooser,
        e: EventsLogParser.Event.SendCreated,
    ): String? {
        val retryDelays = longArrayOf(0L, 40L, 100L)
        for (delay in retryDelays) {
            if (delay > 0L) sleepMs(delay)
            val grants = runCatching { snapshotGrants() }.getOrDefault(emptyList())
                .filter { it.userId == e.userId && it.isLiveMediaItemGrant() && it.matchesMime(e.mimeType) }

            val targetUris = grants
                .filter { it.targetPkg == e.targetPkg }
                .map { it.uri }

            // 1. Best case: chooser held URI(s) AND target now holds one of them.
            val chooserMatched = targetUris.firstOrNull { it in p.chooserCandidateUris }
            if (chooserMatched != null) return chooserMatched

            // 2. Fresh grant diff: target holds a NEW media grant that was NOT
            //    present in the baseline snapshot when chooser opened.
            val newlyGranted = targetUris.filter { (e.targetPkg to it) !in p.baselineTargetGrants }
            if (newlyGranted.size == 1) return newlyGranted.single()
            if (newlyGranted.size > 1) {
                // Multiple new grants in one beat — prefer highest numeric ID.
                return newlyGranted.maxByOrNull { numericMediaId(it) }
            }

            // Also capture chooser grant if it landed slightly after ChooserCreated.
            val lateChooserUris = grants
                .filter { it.targetPkg == p.chooserPkg }
                .map { it.uri }
                .toSet()
            if (lateChooserUris.isNotEmpty()) {
                p.chooserCandidateUris = p.chooserCandidateUris + lateChooserUris
            }
        }

        // 3. Fallback when target already consumed/revoked its grant before
        //    the snapshot landed, OR target re-shared the exact URI already in
        //    its baseline, while chooser held a single unambiguous matching URI.
        val matchingChooserUris = p.chooserCandidateUris.filter { uriMatchesMime(it, e.mimeType) }
        if (matchingChooserUris.size == 1) return matchingChooserUris.single()

        return null
    }

    private fun uriMatchesMime(uri: String, mimeType: String): Boolean = when {
        mimeType.startsWith("image/") -> uri.contains("/images/media/")
        mimeType.startsWith("video/") -> uri.contains("/video/media/")
        else -> false
    }

    private fun numericMediaId(uri: String): Long =
        uri.substringAfterLast('/').toLongOrNull() ?: -1L

    companion object {
        const val SYSTEMUI_PACKAGE = "com.android.systemui"
        private const val SELF_PACKAGE = "dev.kc4ca.doomshared"
        private const val MAX_CHOOSER_WINDOW_MS = 60_000L
        private const val FINISH_GRACE_MS = 1_500L
    }
}
