package com.github.damontecres.wholphin.services

import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.FrameMetrics
import android.view.Window
import androidx.annotation.RequiresApi
import androidx.annotation.VisibleForTesting
import com.github.damontecres.wholphin.BuildConfig
import com.github.damontecres.wholphin.data.model.BaseItem
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.Handshake
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** Only the opt-in benchmark build can turn individual changes off for paired trials. */
object PerfFeatures {
    val benchmark = BuildConfig.BUILD_TYPE == "benchmark"
    private val disabled = if (benchmark) BuildConfig.PERF_DISABLED.split(',').toSet() else emptySet()
    val home = "home" !in disabled
    val streaming = "streaming" !in disabled
    val collections = "collections" !in disabled
    val firstGroup = collections && "group" !in disabled
    val search = "search" !in disabled
    val navigation = "navigation" !in disabled
    val cards = "cards" !in disabled
}

/**
 * One monotonic timeline for each user action. Stage names are static program constants.
 * No arguments, identifiers, request URLs or search text are written to this log.
 * HTTP counters belong to the action that started a call, including after a page change.
 */
object PerfTrace {
    // The emulator driver checks the first published IDs in-process. No IDs go to logcat.
    @Volatile
    var streamingPublication: ((List<BaseItem?>) -> Unit)? = null

    /** The isolated service, filter and drawer trials keep service prefetch out of the measured action. */
    @Volatile
    internal var controlServiceCache = false

    private val enabled = PerfFeatures.benchmark || BuildConfig.BUILD_TYPE == "debug"
    private val alpha = BuildConfig.BUILD_TYPE == "alpha"
    private var applicationAt = 0L
    private var injectedAt = 0L
    private var initializedAt = 0L
    private var readyAt = 0L

    private class Run(
        val start: Long,
        val expectedStreamingCount: Int?,
    ) {
        val id = next.incrementAndGet()
        val requests = AtomicInteger()
        val bytes = AtomicLong()
        val cancelled = AtomicInteger()
        val stalls = AtomicInteger()
        val frames = AtomicInteger()
        val peak = AtomicLong()

        @Volatile var streamingDrawn = false

        @Volatile var homeFocused = false

        @Volatile var searchResult: String? = null

        @Volatile var detailsVerified = false

        fun sampleHeap() {
            val rt = Runtime.getRuntime()
            val used = (rt.totalMemory() - rt.freeMemory()) / 1024
            if (used > peak.get()) peak.accumulateAndGet(used, ::maxOf)
        }
    }

    private val next = AtomicLong()
    private val valid = Regex("[a-z][a-z0-9_]{0,47}")

    @Volatile
    private var current: Run? = null

    @Volatile
    private var started = false

    fun processLaunch() {
        if (alpha) applicationAt = SystemClock.elapsedRealtime()
        if (enabled) start()
    }

    // Until the Activity sees the opt-in extra, only retain local timestamps. No startup logging.
    fun applicationInjected() {
        if (alpha) injectedAt = SystemClock.elapsedRealtime()
    }

    fun preloadScheduled() {
        if (alpha) initializedAt = SystemClock.elapsedRealtime()
    }

    fun applicationReady() {
        if (alpha) readyAt = SystemClock.elapsedRealtime()
    }

    /** A dedicated measurement launch only. The app removes the extra and stops tracing on leaving the TV. */
    fun startAlpha(returning: Boolean = false) {
        if (!alpha) return
        // onCreate also runs in processes kept alive by workers or a previous activity.
        // Only the external launcher can classify this as COLD. Keep both clocks separate.
        started = true
        val now = SystemClock.elapsedRealtime()
        val process = if (Build.VERSION.SDK_INT >= 24) android.os.Process.getStartElapsedRealtime() else applicationAt
        begin(if (returning) "activity_return" else "activity_create")
        val compilation = if (BuildConfig.DEBUG) "debug" else "optimized"
        Log.i(
            "WPPerf",
            "launch compilation=$compilation run=${token()} process_start_ms=$process app_ms=${applicationAt - process} " +
                "injected_ms=${injectedAt - process} preload_ms=${initializedAt - process} " +
                "ready_ms=${readyAt - process} activity_ms=${now - process}",
        )
    }

    fun stopAlpha() {
        if (!alpha) return
        started = false
        current = null
    }

    private fun start() {
        started = true
        val now = SystemClock.elapsedRealtime()
        val start = if (Build.VERSION.SDK_INT >= 24) android.os.Process.getStartElapsedRealtime() else now
        begin("process_launch", now - start)
        stage("app_create")
    }

    fun begin(
        action: String,
        inputDelayMs: Long = 0L,
        expectedStreamingCount: Int? = null,
    ) {
        if (!started || !valid.matches(action)) return
        current = Run(SystemClock.elapsedRealtime() - inputDelayMs.coerceAtLeast(0L), expectedStreamingCount)
        stage(action)
    }

    fun token(): Long? = current?.id

    // The same poster can lead both All and Movies. An old grid under a newly selected button
    // cannot satisfy the fixture, even when the poster happens to match.
    internal fun streamingToken(count: Int): Long? =
        current?.takeIf { it.expectedStreamingCount == null || it.expectedStreamingCount == count }?.id

    // Let the emulator verify the current action before starting the next one. Old cards
    // may still be attached and have the same labels as the newly selected list.
    internal val streamingDrawn get() = current?.streamingDrawn == true
    internal val homeFocused get() = current?.homeFocused == true
    internal val searchResult get() = current?.searchResult
    internal val detailsVerified get() = current?.detailsVerified == true

    fun stage(
        name: String,
        token: Long? = current?.id,
    ) {
        val run = current ?: return
        if (run.id != token || !valid.matches(name)) return
        val now = SystemClock.elapsedRealtime()
        run.sampleHeap()
        Log.i(
            "WPPerf",
            "run=${run.id} event=$name t_ms=$now dt_ms=${now - run.start} " +
                "requests=${run.requests} bytes=${run.bytes} cancelled=${run.cancelled} stalls=${run.stalls} heap_kb=${run.peak}" +
                if (PerfFeatures.benchmark) " frames=${run.frames}" else "",
        )
        if (PerfFeatures.benchmark) {
            when (name) {
                "streaming_title" -> run.streamingDrawn = true
                "home_card_focused" -> run.homeFocused = true
                "search_result", "search_empty" -> run.searchResult = name
                "details_verified" -> run.detailsVerified = true
            }
        }
    }

    fun configure(builder: OkHttpClient.Builder) {
        if (PerfFeatures.benchmark) {
            // Checked before DNS, even for clients sharing the pool (images, SDK, Requests).
            builder
                .proxy(Proxy.NO_PROXY)
                .followRedirects(false)
                .followSslRedirects(false)
                .addInterceptor { chain ->
                    val url = chain.request().url
                    if (url.scheme != "http" || url.host != "127.0.0.1" || url.port !in setOf(18196, 18555)) {
                        throw IOException("Only local benchmark fixtures are allowed")
                    }
                    chain.proceed(chain.request())
                }
        }
        if (enabled || alpha) {
            builder.eventListenerFactory {
                val run = current ?: return@eventListenerFactory EventListener.NONE
                object : EventListener() {
                    private val origin = SystemClock.elapsedRealtime()
                    private var sentAt = 0L
                    private var headersAt = 0L
                    private var kind: String? = null
                    private var dnsAt = 0L
                    private var dnsMs = 0L
                    private var tcpAt = 0L
                    private var tlsAt = 0L
                    private var tlsMs = 0L
                    private var handshaking = false

                    override fun callStart(call: Call) {
                        run.requests.incrementAndGet()
                        if (alpha) kind = requestKind(call.request())
                    }

                    override fun dnsStart(
                        call: Call,
                        domainName: String,
                    ) {
                        if (kind != null) dnsAt = SystemClock.elapsedRealtime()
                    }

                    override fun dnsEnd(
                        call: Call,
                        domainName: String,
                        inetAddressList: List<InetAddress>,
                    ) {
                        if (dnsAt > 0L) dnsMs += SystemClock.elapsedRealtime() - dnsAt
                    }

                    override fun connectStart(
                        call: Call,
                        inetSocketAddress: InetSocketAddress,
                        proxy: Proxy,
                    ) {
                        if (kind != null && tcpAt == 0L) tcpAt = SystemClock.elapsedRealtime()
                    }

                    override fun secureConnectStart(call: Call) {
                        if (kind != null) {
                            tlsAt = SystemClock.elapsedRealtime()
                            handshaking = true
                        }
                    }

                    override fun secureConnectEnd(
                        call: Call,
                        handshake: Handshake?,
                    ) {
                        if (tlsAt > 0L) tlsMs = SystemClock.elapsedRealtime() - tlsAt
                        handshaking = false
                    }

                    override fun requestHeadersEnd(
                        call: Call,
                        request: Request,
                    ) {
                        if (kind != null) sentAt = SystemClock.elapsedRealtime()
                    }

                    override fun responseBodyEnd(
                        call: Call,
                        byteCount: Long,
                    ) {
                        run.bytes.addAndGet(byteCount)
                        val category = kind ?: return
                        if (!started || headersAt < sentAt || sentAt < origin) return
                        val end = SystemClock.elapsedRealtime()
                        Log.i(
                            "WPPerf",
                            "http run=${run.id} kind=$category queue_ms=${sentAt - origin} " +
                                "reply_ms=${headersAt - sentAt} body_ms=${end - headersAt} bytes=$byteCount " +
                                "dns_ms=$dnsMs tls_ms=$tlsMs",
                        )
                    }

                    override fun callFailed(
                        call: Call,
                        ioe: IOException,
                    ) {
                        if (!started || (!PerfFeatures.benchmark && !alpha) || call.isCanceled()) return
                        // A separate fixed error signal remains the immediate stop condition for the runner.
                        Log.e("WPPerf", "connection_error")
                        val category = kind ?: return
                        val stage =
                            when {
                                headersAt > 0L -> "body"
                                sentAt > 0L -> "reply"
                                handshaking -> "tls"
                                tcpAt > 0L -> "connect"
                                dnsAt > 0L -> "dns"
                                else -> "dispatch"
                            }
                        Log.i(
                            "WPPerf",
                            "failure run=${run.id} kind=$category stage=$stage elapsed_ms=${SystemClock.elapsedRealtime() - origin}",
                        )
                    }

                    override fun responseHeadersEnd(
                        call: Call,
                        response: Response,
                    ) {
                        if (!started || (!PerfFeatures.benchmark && !alpha)) return
                        if (kind != null) headersAt = SystemClock.elapsedRealtime()
                        when (response.code) {
                            401, 403 -> Log.e("WPPerf", "auth_error")
                            429 -> Log.e("WPPerf", "rate_limited")
                        }
                    }

                    override fun canceled(call: Call) {
                        run.cancelled.incrementAndGet()
                    }
                }
            }
        }
    }

    // A fixed vocabulary only. Never log a URL, account, ID, header, query value or library name.
    @VisibleForTesting
    internal fun requestKind(request: Request): String? {
        val url = request.url
        val path = url.pathSegments
        if (path.getOrNull(path.lastIndex - 1).equals("quickconnect", ignoreCase = true)) {
            return if (path.getOrNull(path.lastIndex - 2).equals("jellyfin", ignoreCase = true)) "requests_login" else "profile_login"
        }
        if (request.method != "GET") return null
        return when {
            path.lastOrNull().equals("items", ignoreCase = true) -> {
                val fields = url.queryParameterNames.associateBy { it.lowercase() }
                when {
                    fields["limit"]?.let(url::queryParameter) in setOf("0", "1") &&
                        "parentid" in fields && fields["enableimages"]?.let(url::queryParameter) == "false" -> "count"

                    "ids" in fields && "tags" in fields -> "tagged_id"

                    "ids" in fields -> "by_id"

                    "searchterm" in fields -> "term"

                    "tags" in fields -> "tagged"

                    "parentid" in fields -> "children"

                    else -> "items"
                }
            }

            path.getOrNull(path.lastIndex - 1).equals("items", ignoreCase = true) -> {
                "details"
            }

            path.lastOrNull().equals("me", ignoreCase = true) -> {
                "profile"
            }

            else -> {
                null
            }
        }
    }

    /** Count frames over two 60 Hz intervals. Peak heap is sampled, not process RSS. */
    fun watch(window: Window): (() -> Unit)? =
        if ((enabled || (alpha && started)) && Build.VERSION.SDK_INT >= 24) watchFrames(window) else null

    @RequiresApi(24)
    private fun watchFrames(window: Window): () -> Unit {
        val worker = HandlerThread("WPPerf").apply { start() }
        val listener =
            Window.OnFrameMetricsAvailableListener { _, metrics, _ ->
                current?.let { run ->
                    val duration = metrics.getMetric(FrameMetrics.TOTAL_DURATION)
                    if (duration > 0L) {
                        run.frames.incrementAndGet()
                        if (duration > 33_333_333L) run.stalls.incrementAndGet()
                    }
                    run.sampleHeap()
                }
            }
        window.addOnFrameMetricsAvailableListener(listener, Handler(worker.looper))
        return {
            window.removeOnFrameMetricsAvailableListener(listener)
            worker.quitSafely()
        }
    }
}
