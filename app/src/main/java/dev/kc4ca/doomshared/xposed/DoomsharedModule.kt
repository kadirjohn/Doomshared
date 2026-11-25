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

    private fun sendHookPing() {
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
         * Redesign B5: attempt the copy swap BEFORE the launch. Returns the
         * rewritten intent or null (caller keeps the original pristine).
         */
        private fun prepareRewrite(chain: Chain): Intent? {
            val activity = chain.getThisObject() as? Activity ?: return null
            val chooser = activity.intent ?: return null
            if (chooser.action != Intent.ACTION_CHOOSER) return null
            val sessionId = chooser.getStringExtra(Broadcasts.EXTRA_CHOOSER_SESSION) ?: return null

            val targetIntent = chain.getArg(0) as? Intent ?: return null
            if (targetIntent.action != Intent.ACTION_SEND || targetIntent.hasExtra("edit_source")) return null
            val (uri, mime) = unwrap(targetIntent) ?: return null
            if (!mime.startsWith("image/")) return null // recordings out of B scope
            val targetPkg = targetIntent.component?.packageName
                ?: targetIntent.`package` ?: return null

            val claim = ShareEventForwarder.claimCopy(activity, sessionId, uri.toString(), targetPkg)
            if (claim !is CopyClaim.Served) return null

            val rewritten = rewriteForCopy(targetIntent, claim)
            if (rewritten != null) {
                servedCache[sessionId] = true
                DoomsharedModule.instance?.log(
                    LOG_INFO, LOG_TAG,
                    "stream swapped to copy for $sessionId → $targetPkg (${claim.mode})",
                )
            }
            return rewritten
        }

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
                    intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java) ?: return null
                else -> return null
            }
            if (send.action != Intent.ACTION_SEND) return null

            val stream = send.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java) ?: return null
            val mime = send.type ?: return null
            if (!mime.startsWith("image/") && !mime.startsWith("video/")) return null
            if (stream.scheme != "content" || stream.authority?.substringAfter('@') != "media") return null
            return stream to mime
        }
    }
}
