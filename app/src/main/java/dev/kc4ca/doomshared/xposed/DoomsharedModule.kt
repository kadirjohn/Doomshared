package dev.kc4ca.doomshared.xposed

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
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
            Broadcasts.RESOLVER_PACKAGE ->
                if (param.isFirstPackage) hookResolverTargetLaunch(param.getDefaultClassLoader())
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

    /** The chooser launches targets through TargetInfo.startAsCaller. */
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

    object SystemShareObserverHooker : Hooker {
        override fun intercept(chain: Chain): Any? {
            runCatching { observe(chain) }.onFailure {
                DoomsharedModule.instance?.log(LOG_ERROR, LOG_TAG, "chooser observation failed", it)
            }
            return chain.proceed()
        }

        private fun observe(chain: Chain) {
            val chooser = chain.getArg(0) as? Intent ?: return
            if (chooser.action != Intent.ACTION_CHOOSER) return
            val context = chain.getThisObject() as? Context ?: return
            val (_, uri, mime) = unwrap(chooser) ?: return
            val kind = if (mime.startsWith("image/")) "screenshot" else "recording"
            ShareEventForwarder.forwardShareStarted(context, chooser, uri.toString(), mime, kind)
        }
    }

    object ResolverLaunchObserverHooker : Hooker {
        override fun intercept(chain: Chain): Any? {
            val result = chain.proceed()
            if (result == false) return result
            runCatching { observe(chain) }.onFailure {
                DoomsharedModule.instance?.log(LOG_ERROR, LOG_TAG, "target launch observation failed", it)
            }
            return result
        }

        private fun observe(chain: Chain) {
            val activity = chain.getThisObject() as? Activity ?: return
            val chooser = activity.intent ?: return
            if (chooser.action != Intent.ACTION_CHOOSER) return
            val sessionId = chooser.getStringExtra(Broadcasts.EXTRA_CHOOSER_SESSION) ?: return

            val targetInfo = chain.getArg(0) ?: return
            val targetIntent = targetInfo.javaClass.getMethod("getTargetIntent").invoke(targetInfo) as? Intent
                ?: return
            if (targetIntent.action != Intent.ACTION_SEND) return
            val (_, uri) = unwrap(targetIntent) ?: return
            ShareEventForwarder.forwardTargetOpened(activity, sessionId, uri.toString())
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
