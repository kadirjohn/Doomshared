package dev.kc4ca.doomshared.watcher

import java.util.UUID

/**
 * Pure, deterministic state machine correlating `logcat -b events` share
 * transitions with `dumpsys activity permissions` URI grants.
 *
 * Shared by BOTH Root mode and Shizuku mode — zero Android/IPC dependencies
 * so every edge case (cancel, stale grant diff, Gallery rejection, video
 * recording, singleTask targets like Telegram, fast target tap) is
 * unit-testable in isolation.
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
        val callerVerified: Boolean = true,
    )

    private data class PendingChooser(
        val token: String,
        val chooserPkg: String,
        val userId: Int,
        val openedAt: Long,
        var finishedAt: Long? = null,
        var callerPkg: String? = null,
        var chooserMime: String? = null,
        var chooserCandidateUris: Set<String> = emptySet(),
        val baselineTargetGrants: Set<Pair<String, String>>,
        var consumed: Boolean = false,
        var sawEditLaunch: Boolean = false,
    )

    private var pending: PendingChooser? = null

    /** Process a single parsed event line. Must be called serially on the stream reader thread. */
    fun onEvent(event: EventsLogParser.Event) {
        when (event) {
            is EventsLogParser.Event.ChooserCreated -> handleChooserCreated(event)
            is EventsLogParser.Event.ChooserMime -> handleChooserMime(event)
            is EventsLogParser.Event.ActivityCaller -> handleActivityCaller(event)
            is EventsLogParser.Event.SendCreated -> handleSendCreated(event)
            is EventsLogParser.Event.ActivityLaunched -> handleActivityLaunched(event)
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

    private fun handleChooserMime(e: EventsLogParser.Event.ChooserMime) {
        val p = pending ?: return
        if (p.consumed) return
        if (p.chooserMime == null) {
            p.chooserMime = e.mimeType
        }
    }

    private fun handleActivityCaller(e: EventsLogParser.Event.ActivityCaller) {
        val p = pending ?: return
        if (p.consumed) return
        if (e.launchedPkg == p.chooserPkg && p.callerPkg == null) {
            p.callerPkg = e.callerPkg
            log("chooser caller observed: ${e.callerPkg}")
        }
    }

    private fun handleActivityLaunched(e: EventsLogParser.Event.ActivityLaunched) {
        val p = pending ?: return
        if (p.consumed) return
        if (!isChooserStillEligible(p, e.userId)) return

        if (e.action == EventsLogParser.ACTION_EDIT) {
            p.sawEditLaunch = true
            log("ignored ACTION_EDIT launch target=${e.targetPkg}")
            return
        }
        if (isExcludedTarget(p, e.targetPkg)) return

        // Strict SystemUI caller gate.
        val caller = p.callerPkg
        if (caller != null && caller != SYSTEMUI_PACKAGE) {
            log("ignored non-systemui share from caller=$caller target=${e.targetPkg}")
            p.consumed = true
            return
        }

        // SingleTask targets (e.g. Telegram `desu.inugram` / `org.telegram.messenger`)
        // deliver ACTION_SEND via `wm_new_intent` which logs the existing task's
        // ACTION_MAIN instead of ACTION_SEND. Verify strictly by requiring a LIVE
        // AMS URI grant for `e.targetPkg` that matches `chooserCandidateUris` or is
        // freshly added vs `baselineTargetGrants` (never guesses on cancel/unrelated app).
        val resolvedUri = resolveTargetUri(
            p = p,
            userId = e.userId,
            targetPkg = e.targetPkg,
            mimeType = p.chooserMime,
            allowChooserOnlyFallback = false,
        ) ?: return

        val mime = p.chooserMime ?: inferMimeFromUri(resolvedUri)
        finalizeShare(p, resolvedUri, mime, e.targetPkg)
    }

    private fun handleActivityFinished(e: EventsLogParser.Event.ActivityFinished) {
        val p = pending ?: return
        if (e.token != p.token || e.componentPkg != p.chooserPkg) return

        p.finishedAt = clock()
        if (p.consumed) {
            log("chooser finished token=${e.token} consumed=true")
            return
        }
        if (p.sawEditLaunch) {
            log("chooser finished after edit token=${e.token}; ignored")
            return
        }

        val caller = p.callerPkg
        if (caller != null && caller != SYSTEMUI_PACKAGE) {
            log("chooser finished for non-systemui caller=$caller; ignored")
            return
        }

        // Last-chance check for targets whose activity launch didn't emit a
        // matching wm_create_activity/wm_new_intent before chooser finished:
        // ONLY accept if a non-chooser target NOW holds a brand-new live grant
        // (strictly absent from baselineTargetGrants) or holds chooserCandidateUri.
        val match = findFreshGrantAcrossAnyTarget(p)
        if (match != null) {
            val (targetPkg, uri) = match
            val mime = p.chooserMime ?: inferMimeFromUri(uri)
            finalizeShare(p, uri, mime, targetPkg)
        } else {
            log("chooser finished token=${e.token} consumed=false")
        }
    }

    private fun handleSendCreated(e: EventsLogParser.Event.SendCreated) {
        val p = pending ?: return
        if (p.consumed) return
        if (!isChooserStillEligible(p, e.userId)) return
        if (isExcludedTarget(p, e.targetPkg)) return

        val caller = p.callerPkg
        if (caller != null && caller != SYSTEMUI_PACKAGE) {
            log("ignored non-systemui share from caller=$caller target=${e.targetPkg}")
            p.consumed = true
            return
        }

        val resolvedUri = resolveTargetUri(
            p = p,
            userId = e.userId,
            targetPkg = e.targetPkg,
            mimeType = e.mimeType,
            allowChooserOnlyFallback = true,
        )
        if (resolvedUri == null) {
            log("no exact MediaStore URI grant matched for target=${e.targetPkg}; ignoring")
            return
        }

        finalizeShare(p, resolvedUri, e.mimeType, e.targetPkg)
    }

    private fun finalizeShare(
        p: PendingChooser,
        resolvedUri: String,
        mimeType: String,
        targetPkg: String,
    ) {
        if (p.callerPkg == null && !isSystemUiOwnedMedia(resolvedUri)) {
            log("ignored share whose URI is not owned by SystemUI: $resolvedUri")
            p.consumed = true
            return
        }

        p.consumed = true
        val sessionId = idGenerator()
        log("resolved share session=$sessionId target=$targetPkg uri=$resolvedUri mime=$mimeType")
        onShareResolved(
            ResolvedShare(
                sessionId = sessionId,
                uri = resolvedUri,
                mimeType = mimeType,
                isVideo = mimeType.startsWith("video/"),
                userId = p.userId,
                targetPackage = targetPkg,
                callerVerified = p.callerPkg == SYSTEMUI_PACKAGE,
            ),
        )
    }

    private fun isChooserStillEligible(p: PendingChooser, userId: Int): Boolean {
        val now = clock()
        if (userId != p.userId) return false
        if (now - p.openedAt > MAX_CHOOSER_WINDOW_MS) {
            pending = null
            return false
        }
        val finishedAt = p.finishedAt
        if (finishedAt != null && now - finishedAt > FINISH_GRACE_MS) {
            pending = null
            return false
        }
        return true
    }

    private fun isExcludedTarget(p: PendingChooser, targetPkg: String): Boolean =
        targetPkg == p.chooserPkg ||
            targetPkg == SELF_PACKAGE ||
            targetPkg == SYSTEMUI_PACKAGE

    /**
     * Resolve the exact MediaStore URI for [targetPkg] from live AMS URI grants.
     * Retries briefly in case AMS flushes the grant a few milliseconds after
     * the activity event.
     */
    private fun resolveTargetUri(
        p: PendingChooser,
        userId: Int,
        targetPkg: String,
        mimeType: String?,
        allowChooserOnlyFallback: Boolean,
    ): String? {
        val retryDelays = longArrayOf(0L, 40L, 100L)
        for (delay in retryDelays) {
            if (delay > 0L) sleepMs(delay)
            val grants = runCatching { snapshotGrants() }.getOrDefault(emptyList())
                .filter {
                    it.userId == userId &&
                        it.isLiveMediaItemGrant() &&
                        (mimeType == null || it.matchesMime(mimeType))
                }

            val targetUris = grants
                .filter { it.targetPkg == targetPkg }
                .map { it.uri }

            // 1. Best case: chooser held URI(s) AND target now holds one of them.
            val chooserMatched = targetUris.firstOrNull { it in p.chooserCandidateUris }
            if (chooserMatched != null) return chooserMatched

            // 2. Fresh grant diff: target holds a NEW media grant that was NOT
            //    present in the baseline snapshot when chooser opened.
            val newlyGranted = targetUris.filter { (targetPkg to it) !in p.baselineTargetGrants }
            if (newlyGranted.size == 1) return newlyGranted.single()
            if (newlyGranted.size > 1) {
                return newlyGranted.maxByOrNull { numericMediaId(it) }
            }

            // Capture chooser grant if it landed slightly after ChooserCreated.
            val lateChooserUris = grants
                .filter { it.targetPkg == p.chooserPkg }
                .map { it.uri }
                .toSet()
            if (lateChooserUris.isNotEmpty()) {
                p.chooserCandidateUris = p.chooserCandidateUris + lateChooserUris
            }
        }

        // 3. Chooser-only fallback ONLY for explicit ACTION_SEND launches
        //    (never for generic ACTION_MAIN launches — preserves cancel safety).
        if (allowChooserOnlyFallback) {
            val matchingChooserUris = if (mimeType != null) {
                p.chooserCandidateUris.filter { uriMatchesMime(it, mimeType) }
            } else {
                p.chooserCandidateUris.toList()
            }
            if (matchingChooserUris.size == 1) return matchingChooserUris.single()
        }

        return null
    }

    /**
     * Check whether ANY non-chooser target holds a freshly granted live media
     * URI right as the chooser finishes (handles targets that don't log an
     * explicit ACTION_SEND before chooser teardown). Strictly empty on cancel.
     */
    private fun findFreshGrantAcrossAnyTarget(p: PendingChooser): Pair<String, String>? {
        val grants = runCatching { snapshotGrants() }.getOrDefault(emptyList())
            .filter {
                it.userId == p.userId &&
                    it.isLiveMediaItemGrant() &&
                    !isExcludedTarget(p, it.targetPkg) &&
                    (p.chooserMime == null || it.matchesMime(p.chooserMime!!))
            }

        // Prefer a target holding the exact URI the chooser held.
        grants.firstOrNull {
            it.uri in p.chooserCandidateUris && (it.targetPkg to it.uri) !in p.baselineTargetGrants
        }?.let { return it.targetPkg to it.uri }

        // Otherwise accept a single unambiguous brand-new grant vs baseline.
        val fresh = grants.filter { (it.targetPkg to it.uri) !in p.baselineTargetGrants }
        if (fresh.size == 1) return fresh.single().let { it.targetPkg to it.uri }

        return null
    }

    private fun uriMatchesMime(uri: String, mimeType: String): Boolean = when {
        mimeType.startsWith("image/") -> uri.contains("/images/media/")
        mimeType.startsWith("video/") -> uri.contains("/video/media/")
        else -> false
    }

    private fun inferMimeFromUri(uri: String): String =
        if (uri.contains("/video/media/")) "video/mp4" else "image/png"

    private fun numericMediaId(uri: String): Long =
        uri.substringAfterLast('/').toLongOrNull() ?: -1L

    companion object {
        const val SYSTEMUI_PACKAGE = "com.android.systemui"
        private const val SELF_PACKAGE = "dev.kc4ca.doomshared"
        private const val MAX_CHOOSER_WINDOW_MS = 60_000L
        private const val FINISH_GRACE_MS = 1_500L
    }
}
