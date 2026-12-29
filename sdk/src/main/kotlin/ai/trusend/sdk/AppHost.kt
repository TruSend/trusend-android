package ai.trusend.sdk

import java.util.Locale

/** The app host for the `Origin` header. One rule for iOS, Android and the TruSend dashboard. */
internal object AppHost {
    private const val SUFFIX = "apps.trusend.ai"
    private val forbidden = Regex("[^a-z0-9.-]")

    /** `null` if no parts remain in the package name after cleanup. */
    fun host(packageName: String): String? {
        val parts = packageName.lowercase(Locale.ROOT).replace(forbidden, "-").split('.').map { it.trim('-') }.filter { it.isNotEmpty() }
        return if (parts.isEmpty()) null else (parts + SUFFIX).joinToString(".")
    }

    fun origin(packageName: String): String? = host(packageName)?.let { "https://$it" }
}
