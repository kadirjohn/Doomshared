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
 * Scope: com.android.systemui, com.android.intentresolver (META-INF/xposed/scope.list).
 *
 * Responsibility — ONLY the capture→system-share entry points:
 *  - SystemUI screenshot preview toolbar "Share"
 *  - SystemUI screen-record completion notification "Share"
 *
 * The hook NEVER deletes anything and never modifies the share intent. It only
 * forwards "user started a system share of MediaStore URI X" with a fresh
 * session UUID to the app. Hook failure degrades to plain share flow — the
 * source is always preserved.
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
            "com.android.systemui" ->
                if (param.isFirstPackage) hookSystemUiShare()
            "com.android.intentresolver" ->
                if (param.isFirstPackage) {
                    log(LOG_INFO, LOG_TAG, "IntentResolver loaded — app-owned chooser callback in use")
                }
        }
    }

    /**
     * Hook `Context.startActivity(Intent[, ...])` inside the SystemUI process.
     *
     * Why this shape: AOSP 15-17 screenshot preview and screen-record share
     * actions both funnel an ACTION_SEND intent into Context.startActivity
     * from SystemUI. One hook point covers both flows, no ROM-specific class
     * names.
     *
     * Strictness filter (see TEST-PLANI "Dosya kimliği"):
     *  - action == ACTION_SEND, EXTRA_STREAM present
     *  - mime is image/ or video/
     *  - stream is a content MediaStore URI (authority contains "media")
     * Only a MediaStore URI captured by the system flow ever reaches the app;
     * no path/name guessing, no other authorities.
     */
    private fun hookSystemUiShare() {
        try {
            var count = 0

            // Hook the CONCRETE framework classes that own startActivity
            // implementations on this device (verified via dexdump of
            // /system/framework/framework.jar on the target ROM):
            //   android.app.Activity        — screenshot preview fires Share here
            //   android.app.ContextImpl     — any SystemUI context calls
            //   android.content.ContextWrapper — wrapper contexts if used
            // Context itself is abstract (no code to hook) — hooking its
            // declaration does nothing, which is why v0.1.0 never fired.
            val targets = listOf(
                "android.app.Activity",
                "android.app.ContextImpl",
                "android.content.ContextWrapper",
            )
            for (clsName in targets) {
                val cls = runCatching { Class.forName(clsName) }.getOrNull() ?: continue
                for (m in cls.declaredMethods) {
                    if (m.name != "startActivity" && m.name != "startActivityAsUser") continue
                    val types = m.parameterTypes
                    if (types.isEmpty() || types[0] != Intent::class.java) continue
                    runCatching { hook(m).intercept(StartActivityHooker) }
                        .onSuccess { count++ }
                        .onFailure {
                            log(LOG_WARN, LOG_TAG, "hook $clsName.${m.name} failed: ${it.message}")
                        }
                }
            }
            log(LOG_INFO, LOG_TAG, "SystemUI startActivity hooks landed: $count (Activity+ContextImpl+ContextWrapper)")

            // Heartbeat: mark hook-active in the shared remote prefs so the
            // settings screen can show live module status.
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

    /** Stateless hooker — all routing happens through ShareEventForwarder. */
    object StartActivityHooker : Hooker {
        override fun intercept(chain: Chain): Any? {
            // Proceed first so the share itself never breaks; observe after.
            val result = chain.proceed()
            runCatching { observe(chain) }
            return result
        }

        private fun observe(chain: Chain) {
            val intent = chain.getArg(0) as? Intent ?: return
            val ctx = chain.getThisObject() as? Context ?: return
            if (intent.action != Intent.ACTION_SEND) return

            val stream: Uri? = if (Build.VERSION.SDK_INT >= 33) {
                intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(Intent.EXTRA_STREAM)
            } ?: return
            val mime = intent.type ?: return
            if (!mime.startsWith("image/") && !mime.startsWith("video/")) return
            val s = stream ?: return
            if (s.scheme != "content") return
            if (!s.authority.orEmpty().contains("media")) return

            val kind = if (mime.startsWith("image/")) "screenshot" else "recording"
            ShareEventForwarder.forward(ctx, s.toString(), mime, kind)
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
    }
}
