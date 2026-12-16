package com.github.damontecres.wholphin

import android.app.Activity
import android.app.Instrumentation
import android.os.Build
import android.os.Bundle

/**
 * Fixed operations on this disposable package's cache, between the two processes of a fixture trial.
 * Self-instrumentation works with R8 and debugging disabled. No exported component, paths or data.
 */
class BenchmarkCache : Instrumentation() {
    private var operation: String? = null

    override fun onCreate(arguments: Bundle?) {
        operation = arguments?.getString("cache")
        start()
    }

    override fun onStart() {
        val ready =
            runCatching {
                check(Build.HARDWARE in setOf("ranchu", "goldfish"))
                check(targetContext.packageName == "tv.theweasel.weaselplex.benchmark")
                check(context.packageName == targetContext.packageName)
                check(BuildConfig.DEFAULT_SERVER_URL == "http://127.0.0.1:18196")
                check(BuildConfig.DEFAULT_SEERR_URL == "http://127.0.0.1:18555")
                val cache = targetContext.cacheDir
                when (val action = requireNotNull(operation)) {
                    "empty" -> {
                        check(requireNotNull(cache.listFiles()).all { it.deleteRecursively() })
                        check(requireNotNull(cache.listFiles()).isEmpty())
                    }

                    "saved-home", "kid-home", "streaming-collections", "search-index" -> {
                        val snapshot = Regex("[a-f0-9-]+_[a-f0-9-]+[.]json")
                        check(
                            cache.resolve(action).listFiles()?.any { file ->
                                file.isFile && file.length() > 0 && snapshot.matches(file.name)
                            } == true,
                        )
                    }

                    else -> {
                        error("Unknown fixture cache operation")
                    }
                }
            }.isSuccess
        val result = Bundle().apply { putString("benchmark_cache", if (ready) "ready" else "failed") }
        finish(if (ready) Activity.RESULT_OK else Activity.RESULT_CANCELED, result)
    }
}
