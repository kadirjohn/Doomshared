package dev.kc4ca.doomshared.xposed

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import io.github.libxposed.api.XposedInterface.Chain
import io.github.libxposed.api.XposedInterface.Hooker
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageLoadedParam

/**
 * Doomshared Vector/LSPosed module entry (libxposed API 101).
 *
 * Scope: com.android.systemui, com.android.intentresolver
 *
 * OBSERVER architecture (v0.2): the module never replaces the system share
 * flow. It only watches it:
 *
 *  - In SystemUI: when the user hits Share on a capture, SystemUI fires
 *    startActivity(chooser-wrapping-ACTION_SEND) — we record the source URI
 *    and tell the app "session started" (app prepares the temp copy).
 *    The system chooser proceeds untouched: the user picks the target ONCE.
 *
 *  - In IntentResolver: when the user's chosen target actually launches
 *    (positive target signal), we tell the app "target opened" — the app
 *    then shows the bubble (manual mode) or runs the auto-delete contract.
 *
 * This is why no second chooser ever appears.
 */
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

    /** Live app settings, mirrored through the libxposed remote-prefs bridge. */
    private fun remotePrefs() = runCatching {
        getRemotePreferences(dev.kc4ca.doomshared.settings.Prefs.FILE_NAME)
    }.getOrNull()

    override fun onPackageLoaded(param: PackageLoadedParam) {
        super.onPackageLoaded(param)
        when (param.getPackageName()) {
            "com.android.systemui" -> if (param.isFirstPackage) hookSystemUiShare()
            "com.android.intentresolver" -> if (param.isFirstPackage) hookResolverTargetLaunch()
        }
    }

    /**
     * SystemUI: capture-share entry. Fires ONCE per share: when SystemUI's
     * startActivity is about to launch the system chooser for a captured
     * image/video. We notify the app (which prepares the temp copy silently
     * while the user is still looking at the system chooser) and let the
     * chooser launch untouched.
     */
    private fun hookSystemUiShare() {
        try {
            var count = 0
            for (clsName in listOf("android.app.ContextImpl")) {
                val cls = runCatching { Class.forName(clsName) }.getOrNull() ?: continue
                for (m in cls.declaredMethods) {
                    if (m.name != "startActivity" && m.name != "startActivityAsUser") continue
                    val types = m.parameterTypes
                    if (types.isEmpty() || types[0] != Intent::class.java) continue
                    runCatching { hook(m).intercept(SystemShareObserverHooker) }
                        .onSuccess { count++ }
                        .onFailure { log(LOG_WARN, LOG_TAG, "hook $clsName.${m.name} failed: ${it.message}") }
                }
            }
            log(
                if (count > 0) LOG_INFO else LOG_ERROR,
                LOG_TAG,
                "SystemUI startActivity hooks landed: $count",
            )
            remotePrefs()?.edit()
                ?.putBoolean(dev.kc4ca.doomshared.settings.Prefs.KEY_HOOK_ACTIVE, count > 0)
                ?.putLong(
                    dev.kc4ca.doomshared.settings.Prefs.KEY_HOOK_HEARTBEAT,
                    System.currentTimeMillis(),
                )
                ?.apply()
        } catch (t: Throwable) {
            log(LOG_ERROR, LOG_TAG, "SystemUI hook setup failed: ${t.message}")
        }
    }

    /**
     * IntentResolver: positive-target signal. The resolver launches the
     * chosen target through its own activity-start path; we observe that
     * launch and notify the app. AOSP 15-17: ChooserActivity →
     * safelyStartActivityInternal → resolver startActivity — all inside the
     * com.android.intentresolver process.
     */
    private fun hookResolverTargetLaunch() {
        try {
            var count = 0
            for (clsName in listOf("android.app.ContextImpl")) {
                val cls = runCatching { Class.forName(clsName) }.getOrNull() ?: continue
                for (m in cls.declaredMethods) {
                    if (m.name != "startActivity" && m.name != "startActivityAsUser") continue
                    val types = m.parameterTypes
                    if (types.isEmpty() || types[0] != Intent::class.java) continue
                    runCatching { hook(m).intercept(ResolverLaunchObserverHooker) }
                        .onSuccess { count++ }
                        .onFailure { log(LOG_WARN, LOG_TAG, "hook $clsName.${m.name} failed: ${it.message}") }
                }
            }
            log(
                if (count > 0) LOG_INFO else LOG_ERROR,
                LOG_TAG,
                "IntentResolver startActivity hooks landed: $count",
            )
            remotePrefs()?.edit()
                ?.putBoolean(dev.kc4ca.doomshared.settings.Prefs.KEY_HOOK_ACTIVE, true)
                ?.putLong(
                    dev.kc4ca.doomshared.settings.Prefs.KEY_HOOK_HEARTBEAT,
                    System.currentTimeMillis(),
                )
                ?.apply()
        } catch (t: Throwable) {
            log(LOG_ERROR, LOG_TAG, "IntentResolver hook setup failed: ${t.message}")
        }
    }

    /**
     * SystemUI-side observer: BEFORE proceed — the app needs the event as
     * early as possible (to prepare the copy while the chooser is on
     * screen), and the chooser launch itself must not be disturbed.
     */
    object SystemShareObserverHooker : Hooker {
        override fun intercept(chain: Chain): Any? {
            runCatching { observe(chain) }
            return chain.proceed()
        }

        private fun observe(chain: Chain) {
            val intent = chain.getArg(0) as? Intent ?: return
            val ctx = chain.getThisObject() as? Context ?: return

            val unwrapped = DoomsharedModule.unwrap(intent) ?: return
            val uri = unwrapped.second
            val mime = unwrapped.third
            val kind = if (mime.startsWith("image/")) "screenshot" else "recording"
            ShareEventForwarder.forwardShareStarted(ctx, uri.toString(), mime, kind)
        }
    }

    /**
     * IntentResolver-side observer: AFTER proceed — only report when the
     * target launch actually succeeded (proceed returned without throwing).
     */
    object ResolverLaunchObserverHooker : Hooker {
        override fun intercept(chain: Chain): Any? {
            val result = chain.proceed()
            runCatching { observe(chain) }
            return result
        }

        private fun observe(chain: Chain) {
            val intent = chain.getArg(0) as? Intent ?: return
            val ctx = chain.getThisObject() as? Context ?: return
            // The target intent the resolver launches is the unwrapped SEND.
            if (intent.action != Intent.ACTION_SEND) return
            val stream: Uri? =
                if (Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_STREAM)
                } ?: return
            val mime = intent.type ?: return
            if (!mime.startsWith("image/") && !mime.startsWith("video/")) return
            val s = stream ?: return
            if (s.scheme != "content") return
            ShareEventForwarder.forwardTargetOpened(ctx, s.toString())
        }
    }

    companion object {
        private const val LOG_TAG = "DoomsharedModule"
        private const val LOG_INFO = 4
        private const val LOG_WARN = 5
        private const val LOG_ERROR = 6

        @Volatile
        internal var instance: DoomsharedModule? = null
            private set

        /** ACTION_CHOOSER-wrapped ACTION_SEND with a MediaStore image/video stream. */
        internal fun unwrap(intent: Intent): Triple<Intent, Uri, String>? {
            val send: Intent = when (intent.action) {
                Intent.ACTION_SEND -> intent
                Intent.ACTION_CHOOSER -> {
                    val inner: Intent? =
                        if (Build.VERSION.SDK_INT >= 33) {
                            intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                        } else {
                            @Suppress("DEPRECATION")
                            intent.getParcelableExtra(Intent.EXTRA_INTENT)
                        }
                    inner ?: return null
                }
                else -> return null
            }
            if (send.action != Intent.ACTION_SEND) return null

            val stream: Uri? =
                if (Build.VERSION.SDK_INT >= 33) {
                    send.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    send.getParcelableExtra(Intent.EXTRA_STREAM)
                } ?: return null
            val mime = send.type ?: return null
            if (!mime.startsWith("image/") && !mime.startsWith("video/")) return null
            val s = stream ?: return null
            if (s.scheme != "content") return null
            if (!s.authority.orEmpty().contains("media")) return null
            return Triple(send, s, mime)
        }
    }
}
