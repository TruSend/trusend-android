package ai.trusend.sdk

import android.util.Log
import java.util.Date

/**
 * SDK log: a level and the app's callback. The SDK sends no telemetry of its own.
 * Records never contain tokens, message text or email addresses: they are not passed here.
 */
internal class Log {
    @Volatile var level: LogLevel = LogLevel.ERROR

    @Volatile var sink: ((LogEntry) -> Unit)? = null

    fun error(message: String) = write(LogLevel.ERROR, message)

    fun info(message: String) = write(LogLevel.INFO, message)

    fun debug(message: String) = write(LogLevel.DEBUG, message)

    private fun write(level: LogLevel, message: String) {
        if (level > this.level) return
        Log.println(if (level == LogLevel.ERROR) Log.ERROR else if (level == LogLevel.INFO) Log.INFO else Log.DEBUG, "TruSend", message)
        try {
            sink?.invoke(LogEntry(Date(), level, message))
        } catch (_: Exception) {
            // The app's own callback failed: the connection must not die of it.
        }
    }
}

private val refusalCode = Regex("[A-Z0-9_]{1,64}")

/**
 * A refusal code as it came. Some routes put the code in `message`, others put free text there, and free text may
 * echo what the visitor wrote: it never reaches the log.
 */
internal val String?.loggedCode: String get() = this?.takeIf(refusalCode::matches) ?: "no code"
