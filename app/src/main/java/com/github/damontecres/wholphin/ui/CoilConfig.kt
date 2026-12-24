package com.github.damontecres.wholphin.ui

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import androidx.core.content.edit
import coil3.EventListener
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.annotation.ExperimentalCoilApi
import coil3.disk.DiskCache
import coil3.disk.directory
import coil3.gif.AnimatedImageDecoder
import coil3.gif.GifDecoder
import coil3.memory.MemoryCache
import coil3.network.CacheStrategy
import coil3.network.ConnectivityChecker
import coil3.network.NetworkRequest
import coil3.network.NetworkResponse
import coil3.network.cachecontrol.CacheControlCacheStrategy
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.request.ErrorResult
import coil3.request.ImageRequest
import coil3.request.Options
import coil3.request.SuccessResult
import coil3.request.crossfade
import coil3.serviceLoaderEnabled
import coil3.svg.SvgDecoder
import coil3.util.DebugLogger
import com.github.damontecres.wholphin.preferences.AppPreference
import com.github.damontecres.wholphin.preferences.AppPreferences
import com.github.damontecres.wholphin.services.NavTiming
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import timber.log.Timber
import kotlin.time.ExperimentalTime

/**
 * Configure Coil image loading for the whole app (no-Compose UI, 2026-11-22: was the `CoilConfig` composable).
 *
 * Sets the factory of Coil's singleton [ImageLoader], so `imageView.load(...)` and `context.imageLoader` everywhere use
 * it. Like Compose's `setSingletonImageLoaderFactory`, it does nothing once the singleton has been created, so the
 * first call (early in Application.onCreate using the cached preference) decides the disk cache size until the app restarts.
 */
object CoilConfig {
    private const val PREFS_NAME = "coil_config"
    private const val KEY_DISK_CACHE_SIZE_BYTES = "disk_cache_size_bytes"
    private const val MAX_IMAGE_REQUESTS_PER_HOST = 12

    @Volatile
    private var installed = false

    val isInstalled: Boolean get() = installed

    private fun resolveDiskCacheSizeBytes(configuredBytes: Long): Long =
        if (configuredBytes < AppPreference.ImageDiskCacheSize.min * AppPreference.MEGA_BIT) {
            AppPreference.ImageDiskCacheSize.defaultValue * AppPreference.MEGA_BIT
        } else {
            configuredBytes
        }

    /**
     * Register Coil's singleton factory early during Application.onCreate so DiskLruCache journal
     * warmup can start on IO before MainActivity inflates. Safe to follow with [install].
     *
     * Does nothing until [install] has saved the disk cache size once (a new install, or the first start after an
     * update): guessing the default there would trim a larger cache the user chose.
     */
    fun installEarly(
        context: Context,
        okHttpClientProvider: () -> OkHttpClient,
        debugLogging: Boolean = false,
        enableCache: Boolean = true,
    ) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val savedBytes = prefs.getLong(KEY_DISK_CACHE_SIZE_BYTES, -1L)
        if (savedBytes < 0L) return
        installInternal(
            diskCacheSizeBytes = resolveDiskCacheSizeBytes(savedBytes),
            okHttpClientProvider = okHttpClientProvider,
            debugLogging = debugLogging,
            enableCache = enableCache,
        )
    }

    /** [prefs]' disk cache size, persisting any updated value for the next early startup, then installing if needed. */
    fun install(
        context: Context,
        prefs: AppPreferences,
        okHttpClientProvider: () -> OkHttpClient,
        debugLogging: Boolean,
        enableCache: Boolean = true,
    ) {
        val sizeBytes = resolveDiskCacheSizeBytes(prefs.advancedPreferences.imageDiskCacheSizeBytes)
        val cachedPrefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (cachedPrefs.getLong(KEY_DISK_CACHE_SIZE_BYTES, -1L) != sizeBytes) {
            cachedPrefs.edit { putLong(KEY_DISK_CACHE_SIZE_BYTES, sizeBytes) }
        }
        installInternal(
            diskCacheSizeBytes = sizeBytes,
            okHttpClientProvider = okHttpClientProvider,
            debugLogging = debugLogging,
            enableCache = enableCache,
        )
    }

    /** [prefs]' disk cache size, or the default when it's below the minimum */
    fun install(
        prefs: AppPreferences,
        okHttpClient: OkHttpClient,
        debugLogging: Boolean,
        enableCache: Boolean = true,
    ) = install(
        diskCacheSizeBytes = resolveDiskCacheSizeBytes(prefs.advancedPreferences.imageDiskCacheSizeBytes),
        okHttpClient = okHttpClient,
        debugLogging = debugLogging,
        enableCache = enableCache,
    )

    fun install(
        diskCacheSizeBytes: Long,
        okHttpClient: OkHttpClient,
        debugLogging: Boolean,
        enableCache: Boolean = true,
    ) = installInternal(
        diskCacheSizeBytes = diskCacheSizeBytes,
        okHttpClientProvider = { okHttpClient },
        debugLogging = debugLogging,
        enableCache = enableCache,
    )

    @OptIn(ExperimentalTime::class, ExperimentalCoilApi::class)
    private fun installInternal(
        diskCacheSizeBytes: Long,
        okHttpClientProvider: () -> OkHttpClient,
        debugLogging: Boolean,
        enableCache: Boolean,
    ) {
        if (installed) return
        installed = true
        // Speed plan step 10 (2026-11): pictures get a request queue of their own over the shared connection pool.
        // Raised to 12 concurrent requests per host over HTTP/2 so poster rows decode in parallel without stalling.
        val imageClient =
            lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
                val dispatcher = Dispatcher().apply { maxRequestsPerHost = MAX_IMAGE_REQUESTS_PER_HOST }
                val images = okHttpClientProvider().newBuilder().dispatcher(dispatcher)
                if (debugLogging) {
                    images
                        .addInterceptor {
                            val start = System.currentTimeMillis()
                            val req = it.request()
                            val res = it.proceed(req)
                            val time = System.currentTimeMillis() - start
                            Timber.v("${time}ms - ${req.url}")
                            res
                        }.build()
                } else {
                    images.build()
                }
            }
        SingletonImageLoader.setSafe { ctx ->
            Timber.i("Image diskCacheSizeBytes=$diskCacheSizeBytes")
            val activityManager = ctx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val memoryPercent = if (activityManager?.isLowRamDevice == true) 0.15 else 0.25
            ImageLoader
                .Builder(ctx)
                .serviceLoaderEnabled(false)
                .apply {
                    if (enableCache) {
                        memoryCache(MemoryCache.Builder().maxSizePercent(ctx, memoryPercent).build())
                        diskCache(
                            DiskCache
                                .Builder()
                                .directory(ctx.cacheDir.resolve("coil3_image_cache"))
                                .maxSizeBytes(diskCacheSizeBytes)
                                .build(),
                        )
                    } else {
                        memoryCache(null)
                        diskCache(null)
                    }
                }.crossfade(false)
                // Speed plan step 0: counts where each image came from, for the log only
                .eventListenerFactory { NavTimingImageListener() }
                .logger(if (debugLogging) DebugLogger() else null)
                .components {
                    add(
                        OkHttpNetworkFetcherFactory(
                            cacheStrategy = { WholphinCacheStrategy(CacheControlCacheStrategy()) },
                            callFactory = { imageClient.value },
                            // Disable connectivity checker which may be unreliable for VPNs and/or some versions of Android
                            connectivityChecker = { ConnectivityChecker { true } },
                        ),
                    )
                    add(SvgDecoder.Factory())
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        add(AnimatedImageDecoder.Factory())
                    } else {
                        add(GifDecoder.Factory())
                    }
                }.build()
        }
    }
}

/**
 * This [CacheStrategy] always prefers the cached response for Trickplay images and for images whose address carries
 * the image's tag, otherwise the decision is delegated to the provided [CacheStrategy]
 *
 * The expectation is that Trickplay images will be prefetched so the cache will always be warm
 *
 * Tagged images (speed plan, owner's go-ahead 2026-11-11): the server sends item images without an expiry time, so the
 * delegate asked the server "has this changed?" before showing every saved copy. On the owner's Shield each of those
 * checks took 240 ms to 1 s as they queued up, which is why cards filled in one at a time on every return to a page.
 * The server gives an image a new tag when its recorded picture changes, so the saved copy of a tagged address is not
 * out of date ([com.github.damontecres.wholphin.services.ImageUrlService] adds the tags and says what that relies on)
 *
 * The agreed rules (speed plan step 12): only an item's un-numbered images ([TAGGED_IMAGE]), so not chapter pictures
 * or any other numbered image (eg a numbered backdrop), and not profile pictures; and only a saved answer that was a
 * success, so a failed image is asked for again
 */
@OptIn(ExperimentalCoilApi::class)
private class WholphinCacheStrategy(
    private val delegate: CacheStrategy,
) : CacheStrategy {
    override suspend fun read(
        cacheResponse: NetworkResponse,
        networkRequest: NetworkRequest,
        options: Options,
    ): CacheStrategy.ReadResult =
        if (networkRequest.url.contains("/Trickplay/") ||
            (cacheResponse.isSuccess() && TAGGED_IMAGE.containsMatchIn(networkRequest.url))
        ) {
            CacheStrategy.ReadResult(cacheResponse)
        } else {
            delegate.read(cacheResponse, networkRequest, options)
        }

    override suspend fun write(
        cacheResponse: NetworkResponse?,
        networkRequest: NetworkRequest,
        networkResponse: NetworkResponse,
        options: Options,
    ): CacheStrategy.WriteResult = delegate.write(cacheResponse, networkRequest, networkResponse, options)
}

/**
 * An item's un-numbered image address that names the picture's tag, eg /Items/<id>/Images/Primary?fillHeight=340&tag=abc.
 * Not a numbered one such as /Items/<id>/Images/Backdrop/2?tag=abc
 */
private val TAGGED_IMAGE = Regex("/Items/[^/?]+/Images/[A-Za-z]+\\?(?:.*&)?tag=[^&]")

/** A saved answer that held a picture: 2xx, or the 304 that confirmed an earlier one */
@OptIn(ExperimentalCoilApi::class)
private fun NetworkResponse.isSuccess() = code in 200..299 || code == 304

/** The image type in a server image address, eg "Primary" in /Items/<id>/Images/Primary */
private val IMAGE_KIND = Regex("/Images/([A-Za-z]+)")

/** Tells [NavTiming] where an image came from and how long it took; one per image request */
private class NavTimingImageListener : EventListener() {
    private var startNanos = 0L

    override fun onStart(request: ImageRequest) {
        startNanos = System.nanoTime()
    }

    override fun onSuccess(
        request: ImageRequest,
        result: SuccessResult,
    ) {
        NavTiming.image(result.dataSource, (System.nanoTime() - startNanos) / 1_000_000) {
            // The kind of image and how it was decoded, never the item: "Primary 240x360 BitmapImage kept=true"
            val kind = IMAGE_KIND.find(request.data.toString())?.groupValues?.get(1) ?: "other"
            val image = result.image
            "$kind ${image.width}x${image.height} ${image::class.simpleName} kept=${result.memoryCacheKey != null}"
        }
    }

    override fun onError(
        request: ImageRequest,
        result: ErrorResult,
    ) {
        NavTiming.imageFailed()
    }
}
