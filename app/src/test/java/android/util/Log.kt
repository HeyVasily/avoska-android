@file:Suppress("unused", "UNUSED_PARAMETER")

package android.util

/** Android's log for JVM tests, where the SDK's stub throws: the engine's session logs to it. */
object Log {
    @JvmStatic fun isLoggable(tag: String?, level: Int) = false
    @JvmStatic fun println(priority: Int, tag: String?, message: String?) = 0
    @JvmStatic fun getStackTraceString(error: Throwable?): String = error?.stackTraceToString().orEmpty()
    @JvmStatic fun d(tag: String?, message: String?) = 0
    @JvmStatic fun i(tag: String?, message: String?) = 0
    @JvmStatic fun w(tag: String?, message: String?) = 0
    @JvmStatic fun w(tag: String?, message: String?, error: Throwable?) = 0
    @JvmStatic fun e(tag: String?, message: String?) = 0
    @JvmStatic fun e(tag: String?, message: String?, error: Throwable?) = 0
}
