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

    /** Best-effort heartbeat write; read-only editors are expected on some frameworks. */
    private fun writeHeartbeat(active: Boolean) {
        try {
            remotePrefs()?.edit()
                ?.putBoolean(dev.kc4ca.doomshared.settings.Prefs.KEY_HOOK_ACTIVE, active)
                ?.putLong(
                    dev.kc4ca.doomshared.settings.Prefs.KEY_HOOK_HEARTBEAT,
                    System.currentTimeMillis(),
                )
                ?.apply()
        } catch (t: Throwable) {
            // Some remote-prefs Editors are read-only (Vector 2.2): the hook
            // itself is what matters; the heartbeat is cosmetic.
            log(LOG_WARN, LOG_TAG, "heartbeat write skipped (read-only editor?): ${t.message}")
        }
    }

    override fun onPackageLoaded(param: PackageLoadedParam) {
        super.onPackageLoaded(param)
        when (param.getPackageName()) {
            "com.android.systemui" -> if (param.isFirstPackage) hookSystemUiShare()
            "com.android.intentresolver" ->
                if (param.isFirstPackage) hookResolverTargetLaunch(param.getDefaultClassLoader())
        }
    }

    /**
     * SystemUI: capture-share entry (two layers).
     *
     * Layer 1 — ContextImpl.startActivity: sees the chooser launch
     * (ACTION_CHOOSER-wrapped) when the user hits Share on a capture →
     * forwardShareStarted, so the app prepares the temp copy while the user
     * is still looking at the system chooser.
     *
     * Layer 2 — IActivityTaskManager$Stub$Proxy.startActivity: the binder
     * client proxy EVERY activity launch goes through (verified in the
     * on-device framework dex: params include Intent at index 3). On
     * HyperOS the chosen target is launched from the SystemUI process via
     * this binder call (logcat shows `START ... from uid 10350
     * (com.android.systemui) (realCallingUid=10238)`) — ContextImpl hooks
     * miss it because Instrumentation hands the proxy a pre-built intent.
     * A bare ACTION_SEND through this proxy = the positive target signal →
     * forwardTargetOpened.
     */
    private fun hookSystemUiShare() {
        try {
            var contextCount = 0
            for (clsName in listOf("android.app.ContextImpl")) {
                val cls = runCatching { Class.forName(clsName) }.getOrNull() ?: continue
                for (m in cls.declaredMethods) {
                    if (m.name != "startActivity" && m.name != "startActivityAsUser") continue
                    val types = m.parameterTypes
                    if (types.isEmpty() || types[0] != Intent::class.java) continue
                    runCatching { hook(m).intercept(SystemShareObserverHooker) }
                        .onSuccess { contextCount++ }
                        .onFailure { log(LOG_WARN, LOG_TAG, "hook $clsName.${m.name} failed: ${it.message}") }
                }
            }

            // Layer 2: binder proxy — the true target-launch chokepoint.
            var binderCount = 0
            val proxyClass = runCatching {
                Class.forName("android.app.IActivityTaskManager\$Stub\$Proxy")
            }.getOrNull()
            if (proxyClass != null) {
                for (m in proxyClass.declaredMethods) {
                    if (m.name != "startActivity" && m.name != "startActivityAsUser") continue
                    runCatching { hook(m).intercept(BinderLaunchObserverHooker) }
                        .onSuccess { binderCount++ }
                        .onFailure { log(LOG_WARN, LOG_TAG, "hook proxy.${m.name} failed: ${it.message}") }
                }
                if (binderCount == 0) {
                    log(LOG_WARN, LOG_TAG, "IActivityTaskManager proxy found but no startActivity hooked")
                }
            } else {
                log(LOG_WARN, LOG_TAG, "IActivityTaskManager\$Stub\$Proxy not found in SystemUI")
            }

            log(
                if (contextCount + binderCount > 0) LOG_INFO else LOG_ERROR,
                LOG_TAG,
                "SystemUI hooks landed: ctx=$contextCount binder=$binderCount",
            )
            writeHeartbeat(contextCount + binderCount > 0)
        } catch (t: Throwable) {
            log(LOG_ERROR, LOG_TAG, "SystemUI hook setup failed: ${t.message}")
        }
    }

    /**
     * IntentResolver: the positive-target signal.
     *
     * Verified against the on-device HyperOS Android 17 IntentResolver
     * (decompiled): the user's chosen target launches through
     * `com.android.intentresolver.ChooserActivity.safelyStartActivityInternal(
     * TargetInfo, UserHandle, Bundle)` — NOT through ContextImpl.startActivity.
     * That is why hooking ContextImpl here never fired: the resolver hands the
     * launch to `TargetInfo.startAsCaller` inside this method.
     *
     * We watch safelyStartActivityInternal AFTER proceed: proceed threw or
     * returned only when the target actually launched.
     */
    private fun hookResolverTargetLaunch(cl: ClassLoader) {
        try {
            var count = 0
            val cls = runCatching {
                cl.loadClass("com.android.intentresolver.ChooserActivity")
            }.getOrNull()
                ?: runCatching {
                    cl.loadClass("com.android.intentresolver.ResolverActivity")
                }.getOrNull()

            if (cls != null) {
                for (m in cls.declaredMethods) {
                    if (m.name != "safelyStartActivityInternal" &&
                        m.name != "safelyStartActivityAsUser"
                    ) continue
                    // TargetInfo, UserHandle, Bundle — no Intent in the signature.
                    runCatching { hook(m).intercept(ResolverLaunchObserverHooker) }
                        .onSuccess { count++ }
                        .onFailure {
                            log(LOG_WARN, LOG_TAG, "hook ${cls.name}.${m.name} failed: ${it.message}")
                        }
                }
            }

            log(
                if (count > 0) LOG_INFO else LOG_ERROR,
                LOG_TAG,
                "IntentResolver safelyStartActivity hooks landed: $count" +
                    (if (cls == null) " (ChooserActivity NOT FOUND)" else ""),
            )
            writeHeartbeat(count > 0)
        } catch (t: Throwable) {
            log(LOG_ERROR, LOG_TAG, "IntentResolver hook setup failed: ${t.message}")
        }
    }

    /**
     * SystemUI-side observer (ContextImpl layer): BEFORE proceed — the app
     * needs the share-start event as early as possible (to prepare the copy
     * while the chooser is on screen), and the chooser launch itself must not
     * be disturbed.
     *
     * NEoteric/HyperOS quirk (verified live): the chosen target is launched
     * with realCallingUid=resolver but FROM the SystemUI process through the
     * IActivityTaskManager binder proxy — ContextImpl may still see it in
     * some flows, so a bare ACTION_SEND here is ALSO a target-opened signal.
     */
    object SystemShareObserverHooker : Hooker {
        override fun intercept(chain: Chain): Any? {
            runCatching { observe(chain) }
            return chain.proceed()
        }

        private fun observe(chain: Chain) {
            val intent = chain.getArg(0) as? Intent ?: return
            val ctx = chain.getThisObject() as? Context ?: return

            when (intent.action) {
                Intent.ACTION_CHOOSER -> {
                    val unwrapped = DoomsharedModule.unwrap(intent) ?: return
                    val uri = unwrapped.second
                    val mime = unwrapped.third
                    val kind =
                        if (mime.startsWith("image/")) "screenshot" else "recording"
                    ShareEventForwarder.forwardShareStarted(ctx, uri.toString(), mime, kind)
                }
                Intent.ACTION_SEND -> {
                    val unwrapped = DoomsharedModule.unwrap(intent) ?: return
                    val uri = unwrapped.second
                    ShareEventForwarder.forwardTargetOpened(ctx, uri.toString())
                }
            }
        }
    }

    /**
     * SystemUI-side observer (binder proxy layer): the
     * IActivityTaskManager$Stub$Proxy.startActivity calls that carry a bare
     * ACTION_SEND with a MediaStore image/video stream are the chosen
     * target's actual launch (params: IApplicationThread, String, String,
     * Intent, ... — Intent at index 3, verified via device dexdump).
     */
    object BinderLaunchObserverHooker : Hooker {
        override fun intercept(chain: Chain): Any? {
            val result = chain.proceed()
            runCatching { observe(chain) }
                .onFailure { DoomsharedModule.instance?.log(6, LOG_TAG, "binder observe failed: ${it.message}") }
            return result
        }

        private fun observe(chain: Chain) {
            val intent = chain.args.firstOrNull { it is Intent } as? Intent ?: run {
                debug { "binder call without Intent arg: ${chain.args.map { it?.javaClass?.simpleName }}" }
                return
            }
            if (intent.action != Intent.ACTION_SEND) {
                debug { "binder call action=${intent.action} — not SEND, skipping" }
                return
            }
            val unwrapped = DoomsharedModule.unwrap(intent) ?: run {
                debug { "binder SEND failed unwrap filter (mime=${intent.type} stream?=${intent.hasExtra(Intent.EXTRA_STREAM)})" }
                return
            }
            val uri = unwrapped.second
            debug { "binder SEND matched uri=$uri — forwarding target-opened" }
            // The proxy has no Context `this`; SystemUI's app context works
            // for the explicit broadcast we send.
            val ctx = runCatching {
                Class.forName("android.app.ActivityThread")
                    .getMethod("currentApplication")
                    .invoke(null) as? Context
            }.getOrNull() ?: run {
                debug { "currentApplication() returned null — cannot forward" }
                return
            }
            ShareEventForwarder.forwardTargetOpened(ctx, uri.toString())
        }

        private inline fun debug(msg: () -> String) {
            DoomsharedModule.instance?.log(4, LOG_TAG, msg())
        }
    }

    /**
     * IntentResolver-side observer: AFTER proceed — only report when the
     * target launch actually succeeded. The hooked method is
     * ChooserActivity.safelyStartActivityInternal(TargetInfo, UserHandle,
     * Bundle): arg 0 is the TargetInfo whose getTargetIntent() is the
     * ACTION_SEND the user's chosen target will receive.
     *
     * Instrumented (temporary): every call is logged with its filter result
     * so we can see the HyperOS launch path precisely.
     */
    object ResolverLaunchObserverHooker : Hooker {
        override fun intercept(chain: Chain): Any? {
            val result = chain.proceed()
            runCatching { observe(chain) }
                .onFailure { DoomsharedModule.instance?.log(6, LOG_TAG, "resolver observe failed: ${it.message}") }
            return result
        }

        private fun observe(chain: Chain) {
            val targetInfo = chain.getArg(0)
            if (targetInfo == null) {
                DoomsharedModule.instance?.log(4, LOG_TAG, "resolver call: TargetInfo arg null")
                return
            }
            val ctx = chain.getThisObject() as? Context
            if (ctx == null) {
                DoomsharedModule.instance?.log(4, LOG_TAG, "resolver call: this not a Context")
                return
            }

            val getTargetIntent = runCatching {
                targetInfo.javaClass.getMethod("getTargetIntent")
            }.getOrNull() ?: run {
                DoomsharedModule.instance?.log(4, LOG_TAG, "resolver call: no getTargetIntent on ${targetInfo.javaClass.name}")
                return
            }
            val intent = runCatching { getTargetIntent.invoke(targetInfo) as? Intent }
                .getOrNull() ?: run {
                    DoomsharedModule.instance?.log(4, LOG_TAG, "resolver call: getTargetIntent returned non-Intent")
                    return
                }

            if (intent.action != Intent.ACTION_SEND) {
                DoomsharedModule.instance?.log(4, LOG_TAG, "resolver call: action=${intent.action} — not SEND")
                return
            }
            val stream: Uri? =
                if (Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_STREAM)
                } ?: run {
                    DoomsharedModule.instance?.log(4, LOG_TAG, "resolver SEND without stream (mime=${intent.type})")
                    return
                }
            val mime = intent.type ?: return
            if (!mime.startsWith("image/") && !mime.startsWith("video/")) return
            val s = stream ?: return
            if (s.scheme != "content") return
            DoomsharedModule.instance?.log(4, LOG_TAG, "resolver SEND matched uri=$s — forwarding target-opened")
            ShareEventForwarder.forwardTargetOpened(ctx, s.toString())
        }
    }

    companion object {
        internal const val LOG_TAG = "DoomsharedModule"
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
