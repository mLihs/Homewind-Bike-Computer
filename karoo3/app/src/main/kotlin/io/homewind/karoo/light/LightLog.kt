package io.homewind.karoo.light

/**
 * Log of Homewind Light (tag `HomewindLight` on the Karoo). The sink is set by the Android side,
 * so the fan drivers and the cloud logins stay free of Android types and run in JVM tests.
 * Never pass secrets: for tokens and credentials use [mask].
 */
object LightLog {
    const val TAG = "HomewindLight"

    @Volatile var sink: ((String) -> Unit)? = null

    fun d(message: String) {
        sink?.invoke(message)
    }

    /** A secret for the log: its length and its first and last 4 characters only. */
    fun mask(secret: String?): String = when {
        secret.isNullOrEmpty() -> "(none)"
        secret.length < 16 -> "(${secret.length} chars)"
        else -> "${secret.take(4)}…${secret.takeLast(4)} (${secret.length} chars)"
    }
}
