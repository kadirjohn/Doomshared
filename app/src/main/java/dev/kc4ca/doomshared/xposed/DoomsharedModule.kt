package dev.kc4ca.doomshared.xposed

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import dev.kc4ca.doomshared.util.Broadcasts
import io.github.libxposed.api.XposedInterface.Chain
import io.github.libxposed.api.XposedInterface.Hooker
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageLoadedParam

/** Links the SystemUI capture chooser to its target launch in IntentResolver. */
class DoomsharedModule : XposedModule() {

    override fun onModuleLoaded(param: ModuleLoadedParam) {
        super.onModuleLoaded(param)
        Companion.instance = this
        log(
            LOG_INFO, LOG_TAG,
            "Doomshared module loaded on ${getFrameworkName()} ${getFrameworkVersion()} " +
                "(api=${getApiVersion()}, process=${param.getProcessName()}, SDK=${Build.VERSION.SDK_INT})",
        )
    }

    /**
     * Live app settings, mirrored through the libxposed remote-prefs bridge
     * (read side). The Editor on this implementation is READ-ONLY on this
     * framework (Vector 2.2): heartbeat writes must never abort the hook
     * setup — wrap and log once instead of surfacing as a setup failure.
     */
    private fun remotePrefs(): android.content.SharedPreferences? = try {
        getRemotePreferences(dev.kc4ca.doomshared.settings.Prefs.FILE_NAME)
    } catch (t: Throwable) {
        log(LOG_ERROR, LOG_TAG, "getRemotePreferences failed: ${t.message}")
        null
    }

    /**
     * Gate 1 (strict mode isolation): when the user picks ROOT or SHIZUKU
     * in Settings, the LSPosed hooks become immediate no-ops so they never
     * launch ShareFlowActivity or broadcast TargetOpenedReceiver behind the
     * user's back. Defaults to true when remotePrefs is unavailable so
     * existing LSPosed installs never silently break (Gate 2 in the app
     * process still enforces the exact preference).
     */
    internal fun isLsposedModeSelected(): Boolean {
        val raw = runCatching {
            remotePrefs()?.getString(
                dev.kc4ca.doomshared.settings.Prefs.KEY_CAPTURE_MODE,
                dev.kc4ca.doomshared.mode.CaptureMode.LSPOSED.prefValue,
            )
        }.getOrNull() ?: return true
        return raw == dev.kc4ca.doomshared.mode.CaptureMode.LSPOSED.prefValue
    }

    /**
     * Hook heartbeat (redesign A2): Vector 2.2 remote-prefs editors are
     * read-only, so instead of writing prefs the module broadcasts a ping
     * the app's HookPingReceiver records. Sent from the hooked process
     * itself right after the hooks land — that IS the live proof.
     */
    private fun writeHeartbeat(active: Boolean) {
        try {
            remotePrefs()?.edit()
                ?.putBoolean(dev.kc4ca.doomshared.settings.Prefs.KEY_HOOK_ACTIVE, active)
                ?.putLong(
                    dev.kc4ca.doomshared.settings.Prefs.KEY_HOOK_HEARTBEAT,
                    System.currentTimeMillis(),
                )
                ?.apply()
        } catch (_: Throwable) {
            // Expected on Vector 2.2 (read-only editor) — the ping below is
            // the reliable path.
        }
        if (active) sendHookPing()
    }

    /**
     * Ping with retries, measured necessary: the owner's restart-log
     * (17:27 session) PROVED the single immediate ping vanishes when
     * SystemUI is freshly re-spawning — the process exists (module code
     * runs) but the broadcast system is not yet fully ready to deliver to
     * our receiver, and the ping is lost. Re-send at +2s/+6s/+15s: the
     * first retry already lands well after SystemUI's boot; the app's
     * 12-second restart probe and 30-minute trust window then always see
     * a fresh heartbeat right after a real restart.
     */
    private fun sendHookPing() {
        val handler = android.os.Handler(android.os.Looper.myLooper() ?: return)
        val delays = longArrayOf(0L, 2_000L, 6_000L, 15_000L)
        for (d in delays) {
            if (d == 0L) firePing()
            else handler.postDelayed({ firePing() }, d)
        }
    }

    private fun firePing() {
        runCatching {
            val ctxClass = Class.forName("android.app.ActivityThread")
                .getMethod("currentApplication").invoke(null) as? android.content.Context
            ctxClass ?: return
            val ping = android.content.Intent(dev.kc4ca.doomshared.util.Broadcasts.ACTION_HOOK_PING).apply {
                setClassName(
                    "dev.kc4ca.doomshared",
                    "dev.kc4ca.doomshared.share.HookPingReceiver",
                )
                putExtra(
                    dev.kc4ca.doomshared.util.Broadcasts.EXTRA_HOOK_TARGET,
                    android.os.Process.myUid().toString(),
                )
            }
            ctxClass.sendBroadcast(ping)
            log(LOG_INFO, LOG_TAG, "hook ping sent")
        }.onFailure {
            log(LOG_WARN, LOG_TAG, "hook ping failed: ${it.message}")
        }
    }

    override fun onPackageLoaded(param: PackageLoadedParam) {
        super.onPackageLoaded(param)
        when (param.getPackageName()) {
            "com.android.systemui" -> if (param.isFirstPackage) hookSystemUiShare()
            Broadcasts.RESOLVER_PACKAGE ->
                if (param.isFirstPackage) hookResolverTargetLaunch()
            "android" ->
                if (Build.VERSION.SDK_INT < 34 && param.isFirstPackage) hookResolverTargetLaunch()
        }
    }

    private fun hookSystemUiShare() {
        try {
            val contextImpl = Class.forName("android.app.ContextImpl")
            var count = 0
            for (method in contextImpl.declaredMethods) {
                if (method.name != "startActivity" && method.name != "startActivityAsUser") continue
                if (method.parameterTypes.firstOrNull() != Intent::class.java) continue
                runCatching { hook(method).intercept(SystemShareObserverHooker) }
                    .onSuccess { count++ }
                    .onFailure { log(LOG_WARN, LOG_TAG, "hook ${method.name} failed: ${it.message}") }
            }
            log(if (count > 0) LOG_INFO else LOG_ERROR, LOG_TAG, "SystemUI chooser hooks landed: $count")
            writeHeartbeat(count > 0)
        } catch (t: Throwable) {
            log(LOG_ERROR, LOG_TAG, "SystemUI hook setup failed", t)
        }
    }

    /** Both app tiles and direct-share targets launch through this Activity method. */
    private fun hookResolverTargetLaunch() {
        try {
            val launch = Activity::class.java.getDeclaredMethod(
                "startActivityAsCaller", Intent::class.java, Bundle::class.java,
                Boolean::class.java, Int::class.java,
            )
            hook(launch).intercept(ResolverLaunchObserverHooker)
            log(LOG_INFO, LOG_TAG, "IntentResolver target hook installed")
            writeHeartbeat(true)
        } catch (t: Throwable) {
            log(LOG_ERROR, LOG_TAG, "IntentResolver hook setup failed", t)
        }
    }

    object SystemShareObserverHooker : Hooker {
        override fun intercept(chain: Chain): Any? {
            if (DoomsharedModule.instance?.isLsposedModeSelected() == false) {
                return chain.proceed()
            }
            val taggedChooser = runCatching { prepareChooser(chain) }.onFailure {
                DoomsharedModule.instance?.log(LOG_ERROR, LOG_TAG, "chooser observation failed", it)
            }.getOrNull() ?: return chain.proceed()
            val args = chain.args.toTypedArray()
            args[0] = taggedChooser
            return chain.proceed(args)
        }

        private fun prepareChooser(chain: Chain): Intent? {
            val chooser = chain.getArg(0) as? Intent ?: return null
            // ContextImpl overloads may see the same launch more than once.
            if (chooser.action != Intent.ACTION_CHOOSER ||
                chooser.hasExtra(Broadcasts.EXTRA_CHOOSER_SESSION)
            ) return null
            val context = chain.getThisObject() as? Context ?: return null
            val (uri, mime) = unwrap(chooser) ?: return null
            val kind = if (mime.startsWith("image/")) "screenshot" else "recording"
            val sessionId = ShareEventForwarder.forwardShareStarted(context, uri.toString(), mime, kind)
            return Intent(chooser).putExtra(Broadcasts.EXTRA_CHOOSER_SESSION, sessionId)
        }
    }

    object ResolverLaunchObserverHooker : Hooker {
        override fun intercept(chain: Chain): Any? {
            if (DoomsharedModule.instance?.isLsposedModeSelected() == false) {
                return chain.proceed()
            }
            val rewritten = runCatching { prepareRewrite(chain) }.getOrNull()
            if (rewritten != null) {
                val args = chain.args.toTypedArray()
                args[0] = rewritten
                val result = chain.proceed(args)
                runCatching { observe(chain) }
                return result
            }
            // No rewrite (out of scope / copy unavailable / any error):
            // observe-and-proceed with the ORIGINAL arguments, untouched.
            val result = chain.proceed()
            runCatching { observe(chain) }.onFailure {
                DoomsharedModule.instance?.log(LOG_ERROR, LOG_TAG, "target launch observation failed", it)
            }
            return result
        }

        /**
         * Redesign B5 — DISABLED after live B0 measurement (see
         * info/ note): startActivityAsCaller launches as SystemUI uid and
         * AMS checks the COPIED URI grant against that uid with a transfer
         * path our grantUriPermission cannot satisfy (SecurityException for
         * every target, every grant route a/b/c). Re-enabling requires a
         * different exchange mechanism in v2. Until then: observe only,
         * share flows stay on the ORIGINAL uri (the always-working path).
         */
        private fun prepareRewrite(chain: Chain): Intent? = null

        private fun observe(chain: Chain) {
            val activity = chain.getThisObject() as? Activity ?: return
            val chooser = activity.intent ?: return
            if (chooser.action != Intent.ACTION_CHOOSER) return
            val sessionId = chooser.getStringExtra(Broadcasts.EXTRA_CHOOSER_SESSION) ?: return

            val targetIntent = chain.getArg(0) as? Intent ?: return
            if (targetIntent.action != Intent.ACTION_SEND || targetIntent.hasExtra("edit_source")) return
            val (uri) = unwrap(targetIntent) ?: return

            // Report with the ORIGINAL source uri (acceptTargetOpened
            // matches on it) + whether the swap served our copy (B5/B6).
            val served = servedCache[sessionId] == true
            ShareEventForwarder.forwardTargetOpened(activity, sessionId, uri.toString(), served)
            servedCache.remove(sessionId)
        }

        /** Last swap outcome per session, set by prepareRewrite. */
        private val servedCache = HashMap<String, Boolean>()
    }

    companion object {
        internal const val LOG_TAG = "DoomsharedModule"
        private const val LOG_INFO = 4
        private const val LOG_WARN = 5
        private const val LOG_ERROR = 6

        @Volatile
        internal var instance: DoomsharedModule? = null
            private set

        /** Extracts the MediaStore capture from a single-item share. */
        private fun unwrap(intent: Intent): Pair<Uri, String>? {
            val send: Intent = when (intent.action) {
                Intent.ACTION_SEND -> intent
                Intent.ACTION_CHOOSER ->
                    parcelableExtra(intent, Intent.EXTRA_INTENT, Intent::class.java) ?: return null
                else -> return null
            }
            if (send.action != Intent.ACTION_SEND) return null

            val stream = parcelableExtra(send, Intent.EXTRA_STREAM, Uri::class.java) ?: return null
            val mime = send.type ?: return null
            if (!mime.startsWith("image/") && !mime.startsWith("video/")) return null
            if (stream.scheme != "content" || stream.authority?.substringAfter('@') != "media") return null
            return stream to mime
        }

        private fun <T> parcelableExtra(intent: Intent, key: String, clazz: Class<T>): T? =
            if (Build.VERSION.SDK_INT >= 33) {
                intent.getParcelableExtra(key, clazz)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(key) as? T
            }
    }
}
