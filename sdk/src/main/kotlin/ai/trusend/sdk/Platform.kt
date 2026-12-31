package ai.trusend.sdk

import ai.trusend.sdk.api.PublicApi
import ai.trusend.sdk.auth.KeystoreStore
import ai.trusend.sdk.chat.Attachments
import ai.trusend.sdk.chat.Images
import ai.trusend.sdk.push.Notifications
import ai.trusend.sdk.rsocket.OkHttpTransport
import ai.trusend.sdk.sync.AppContext
import ai.trusend.sdk.triggers.Device
import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.ActivityManager
import android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.res.Resources
import android.net.ConnectivityManager
import android.net.Network
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.os.UserManager
import androidx.core.os.ConfigurationCompat
import java.io.File
import java.util.Locale
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import okio.ByteString.Companion.encodeUtf8

/** The core on a real device: network, storage, clock. `null` if the package name gives no app host. */
internal fun createCore(context: Context, appId: String, options: TruSendOptions, log: Log, onUnread: (Int) -> Unit): Core? {
    val origin = AppHost.origin(context.packageName)
    if (origin == null) {
        log.error("configure: cannot build the app host from the package name")
        return null
    }
    log.info("app origin: $origin")
    val client = PublicApi.client()
    val snapshot = appContext(context)
    log.reports = ErrorReports.over(client, appId, snapshot, context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
    return Core(
        appId, options, log, PublicApi(client, origin, report = log::report), KeystoreStore(storage(context, appId)),
        Clock(System::currentTimeMillis, SystemClock::elapsedRealtime),
        serial = Dispatchers.Default.limitedParallelism(1), host = Dispatchers.IO, appContext = snapshot,
        makeTransport = { OkHttpTransport(client, Core.GATEWAY, origin) },
        ready = { awaitUnlock(context) }, onUnread = onUnread,
        eraseFiles = { isStart ->
            Images.clear()
            Attachments.erase(context, isStart)
        },
        phone = { device(context) }, hideNotifications = { Notifications.hide(context, it) },
    )
}

private fun device(context: Context): Device {
    val locale = ConfigurationCompat.getLocales(Resources.getSystem().configuration)[0] ?: Locale.ENGLISH
    val isTablet = context.resources.configuration.smallestScreenWidthDp >= 600
    return Device(if (isTablet) "TABLET" else "MOBILE", locale.toLanguageTag(), locale.country.ifEmpty { null })
}

/** Tells when the app comes to the screen and leaves it, now and from here on. */
internal fun watchForeground(context: Context, onChange: (Boolean) -> Unit) {
    // Configured late, from a screen already open: its start has passed unseen.
    if (ActivityManager.RunningAppProcessInfo().also(ActivityManager::getMyMemoryState).importance == IMPORTANCE_FOREGROUND) onChange(true)
    val started = HashSet<Activity>()
    (context as? Application)?.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
        override fun onActivityStarted(activity: Activity) {
            started += activity
            onChange(true)
        }

        /** The next screen starts before the previous one stops. */
        override fun onActivityStopped(activity: Activity) {
            started -= activity
            if (started.isEmpty()) onChange(false)
        }

        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
        override fun onActivityResumed(activity: Activity) = Unit
        override fun onActivityPaused(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
        override fun onActivityDestroyed(activity: Activity) = Unit
    })
}

/**
 * Outside backups and transfers to another phone, and separate for every organization: consent given to one is not
 * consent to another. The id is hashed: it is the app's string, not a file name.
 */
internal fun storage(context: Context, appId: String): File =
    File(context.noBackupFilesDir, "ai.trusend.sdk/${appId.encodeUtf8().sha256().hex()}")

private fun appContext(context: Context): AppContext {
    val version = try {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName
    } catch (_: PackageManager.NameNotFoundException) {
        null
    }
    return AppContext(
        osVersion = Build.VERSION.RELEASE, appVersion = version, packageName = context.packageName,
        deviceModel = "${Build.MANUFACTURER} ${Build.MODEL}",
    )
}

/** An app that supports Direct Boot starts before the first unlock, when the SDK's files do not exist yet. */
private suspend fun awaitUnlock(context: Context) {
    val users = context.getSystemService(UserManager::class.java)
    if (users.isUserUnlocked) return
    suspendCancellableCoroutine { waiting ->
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                context.unregisterReceiver(this)
                if (waiting.isActive) waiting.resume(Unit)
            }
        }
        context.registerReceiver(receiver, IntentFilter(Intent.ACTION_USER_UNLOCKED))
        // Unlocked between the check and the registration: the broadcast has already gone.
        if (users.isUserUnlocked && waiting.isActive) {
            context.unregisterReceiver(receiver)
            waiting.resume(Unit)
        }
    }
}

/**
 * Calls [onAvailable] when a network appears. Only if the app itself has `ACCESS_NETWORK_STATE`: the SDK does not add
 * permissions to it, and without this signal the chat reconnects by its own timer.
 */
@SuppressLint("MissingPermission")
internal fun watchNetwork(context: Context, onAvailable: () -> Unit) {
    if (context.checkSelfPermission(Manifest.permission.ACCESS_NETWORK_STATE) != PackageManager.PERMISSION_GRANTED) return
    try {
        context.getSystemService(ConnectivityManager::class.java)?.registerDefaultNetworkCallback(
            object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = onAvailable()
            },
        )
    } catch (_: RuntimeException) {
        // The app has used up its limit of callbacks, or the system refused: the same as without the permission.
    }
}

private val openable = setOf("http", "https", "mailto", "tel")

/**
 * A link from the chat: the app first; the browser if there is no handler or it declines. The address comes from the
 * conversation, so it is untrusted: only web, mail and phone go out, and the app's handler gets nothing else either.
 */
internal suspend fun openLink(context: Context, url: Uri, handler: (suspend (Uri) -> Boolean)?) {
    if (url.scheme?.lowercase(Locale.ROOT) !in openable) return
    val handled = try {
        handler?.invoke(url) ?: false
    } catch (error: CancellationException) {
        throw error
    } catch (_: Exception) {
        false
    }
    if (handled) return
    try {
        context.startActivity(Intent(Intent.ACTION_VIEW, url.normalizeScheme()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (_: RuntimeException) {
        // No app for this address, or it refuses to be opened from outside.
    }
}
