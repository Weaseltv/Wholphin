package com.github.damontecres.wholphin.leanback.settings

import android.annotation.SuppressLint
import android.app.Dialog
import android.content.Context
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.Window
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.TextView
import com.github.damontecres.wholphin.BuildConfig
import com.github.damontecres.wholphin.R
import com.github.damontecres.wholphin.leanback.theme.NeonColors
import com.github.damontecres.wholphin.services.hilt.StandardOkHttpClient
import com.github.damontecres.wholphin.util.WholphinDispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import timber.log.Timber
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/*
 * Settings → Help → Official user guide (owner, 2026-11-28): the WeaselPlex TV guide on theweasel.tv, shown full
 * screen inside the app like the WeaselTV TV app's privacy page.
 *
 * The guide is behind the website's sign-in, and the web view has no website session, so the app first asks the
 * website for a one-time link with the profile's own token (`POST /api/v1/weaselplex/tv/guide-link`,
 * weaseltv-platform `lib/server/weaselplex-guide-pass.ts`). Opening that link signs the web view in to the guide
 * only. If the link can't be had (offline, an older website), the guide's own address opens instead and the website
 * asks for a sign-in.
 */

/** The website's one-time guide link for the signed-in profile. Tokens are never logged. */
@Singleton
class UserGuideLinkApi
    @Inject
    constructor(
        @StandardOkHttpClient private val okHttpClient: OkHttpClient,
    ) {
        /** The full one-time link, or null when the website gives none */
        suspend fun signedInLink(accessToken: String): String? {
            val base = BuildConfig.WEASELPLEX_WEBSITE_URL.trimEnd('/').takeIf { it.isNotBlank() } ?: return null
            val request =
                Request
                    .Builder()
                    .url("$base$LINK_PATH")
                    .header("Authorization", "Bearer $accessToken")
                    .header("Accept", "application/json")
                    .header("X-WeaselPlex-Client", "android-tv/${BuildConfig.VERSION_NAME}")
                    .post(ByteArray(0).toRequestBody(null))
                    .build()
            return try {
                withContext(WholphinDispatchers.IO) {
                    okHttpClient.newCall(request).execute().use { response ->
                        if (!response.isSuccessful) {
                            Timber.w("Guide link refused: HTTP %d", response.code)
                            return@use null
                        }
                        val path =
                            Json
                                .parseToJsonElement(response.body.string())
                                .jsonObject["path"]
                                ?.jsonPrimitive
                                ?.content
                        path?.takeIf { it.startsWith(OPEN_PATH) }?.let { "$base$it" }
                    }
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                Timber.w("Guide link request failed: %s", ex.javaClass.simpleName)
                null
            }
        }

        private companion object {
            const val LINK_PATH = "/api/v1/weaselplex/tv/guide-link"
            const val OPEN_PATH = "/api/guide-open?"
        }
    }

/**
 * Loads the system web view component, the slow part of opening the guide, off the main thread. Done inside the key
 * press, it froze the app for about 6 s on the Shield, long enough for Android to close the app as not responding
 * (owner's Alpha, 2026-12-06). Android still finishes starting it on the main thread, but in about half the time and
 * after the guide's loading screen is up.
 */
internal fun warmUpWebView(context: Context) {
    try {
        WebSettings.getDefaultUserAgent(context)
    } catch (ex: Exception) {
        Timber.w(ex, "Web view warm-up failed")
    }
}

/**
 * The guide full screen in a web view. It opens at once on a loading screen; the web view is made in [load], once
 * [warmUpWebView] has run, and shows when the page first draws. BACK first closes what is open over the page (the
 * menu drawer, search, an enlarged picture), then goes back a page in the guide, then closes it. The web view only goes
 * to the guide, its one-time link and the website's sign-in page; any other link stays put.
 *
 * The guide is a website made for mouse and touch, and the TV web view moves focus around it with the remote's arrows.
 * After each guide page loads, the asset [TV_SCRIPT_ASSET] fixes what that trips over (owner, 2026-12-06): focus
 * rings cut off at the screen edge, "On this page" entries that dropped focus, and a menu button that ignored OK. The
 * file explains each one.
 */
@SuppressLint("SetJavaScriptEnabled")
internal class UserGuideDialog(
    context: Context,
) : Dialog(context, android.R.style.Theme_Black_NoTitleBar_Fullscreen) {
    private val tvScript: String? by lazy { readTvScript() }

    private val root = FrameLayout(context)
    private val loading =
        TextView(context).apply {
            text = context.getString(R.string.user_guide_opening)
            setTextColor(NeonColors.TEXT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, LOADING_SP)
            gravity = Gravity.CENTER
            isFocusable = false
        }
    private var webView: WebView? = null

    init {
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        root.setBackgroundColor(NeonColors.STAGE)
        root.addView(loading, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        setContentView(root, ViewGroup.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        window?.setBackgroundDrawable(ColorDrawable(NeonColors.STAGE))
        setOnKeyListener { _, keyCode, event ->
            if (keyCode != KeyEvent.KEYCODE_BACK) return@setOnKeyListener false
            // Only the page knows whether something is open over it, and it answers later, so every BACK is taken
            // here and acted on when it is released, as the dialog itself would.
            if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) onBack()
            true
        }
        setOnDismissListener {
            webView?.run {
                stopLoading()
                destroy()
            }
            webView = null
        }
    }

    override fun onStart() {
        super.onStart()
        webView?.requestFocus()
    }

    /** Opens [url] if it is one the guide may show; the first call makes the web view (after [warmUpWebView]) */
    fun load(url: String) {
        val uri = Uri.parse(url)
        if (!allowedGuideNavigation(uri)) return
        val view =
            webView ?: try {
                makeWebView().also {
                    webView = it
                    // Under the loading screen until the page first draws
                    root.addView(it, 0, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
                    it.requestFocus()
                }
            } catch (ex: Exception) {
                // No usable web view on this device
                Timber.w(ex, "Guide web view unavailable")
                loading.text = context.getString(R.string.user_guide_unavailable)
                return
            }
        view.loadUrl(url)
    }

    private fun makeWebView(): WebView {
        CookieManager.getInstance().setAcceptCookie(true)
        return WebView(context).apply {
            setBackgroundColor(NeonColors.STAGE)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            isFocusable = true
            isFocusableInTouchMode = true
            webViewClient =
                object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(
                        view: WebView,
                        request: WebResourceRequest,
                    ): Boolean = !allowedGuideNavigation(request.url)

                    override fun onPageCommitVisible(
                        view: WebView,
                        url: String?,
                    ) {
                        loading.visibility = View.GONE
                    }

                    override fun onPageFinished(
                        view: WebView,
                        url: String?,
                    ) {
                        loading.visibility = View.GONE
                        // Only on the guide's own pages, not the website's sign-in page. This also runs for jumps
                        // within a page; the script does nothing when it is already there.
                        val script = tvScript ?: return
                        val uri = url?.let(Uri::parse) ?: return
                        if (allowedGuideNavigation(uri) && uri.path.orEmpty().startsWith(GUIDE_PATH)) {
                            view.evaluateJavascript(script, null)
                        }
                    }
                }
        }
    }

    /** Lets the page close what is open over it; when nothing was, goes back a page, or closes the guide */
    private fun onBack() {
        val view = webView
        if (view == null) {
            // Still opening
            cancel()
            return
        }
        var answered = false
        // A page that never answers (still loading, or stuck) mustn't trap the member in the guide.
        val noAnswer =
            Runnable {
                if (!answered) {
                    answered = true
                    backAPage()
                }
            }
        view.postDelayed(noAnswer, BACK_TIMEOUT_MS)
        view.evaluateJavascript(BACK_SCRIPT) { result ->
            view.removeCallbacks(noAnswer)
            if (answered) return@evaluateJavascript
            answered = true
            if (result != "true") backAPage()
        }
    }

    private fun backAPage() {
        if (!isShowing) return
        val view = webView
        if (view != null && view.canGoBack()) view.goBack() else cancel()
    }

    /** The remote-control script, or null if it is missing from the app (the guide still opens without it) */
    private fun readTvScript(): String? =
        try {
            context.assets
                .open(TV_SCRIPT_ASSET)
                .bufferedReader()
                .use { it.readText() }
        } catch (ex: IOException) {
            Timber.w(ex, "Guide TV script missing")
            null
        }

    private companion object {
        /** Remote-control fixes run on every guide page (see the file) */
        const val TV_SCRIPT_ASSET = "user_guide_tv.js"
        const val GUIDE_PATH = "/weaselplex/guide/"
        const val LOADING_SP = 20f

        /** Asks the page to close what is open over it: "true" when it did, "false" when nothing was open */
        const val BACK_SCRIPT = "(function(){var tv=window.__weaselPlexTv;return !!(tv&&tv.back());})()"
        const val BACK_TIMEOUT_MS = 1_000L
    }
}

/** HTTPS on the website's host, no credentials in the address, and only the guide, its link or the sign-in page */
internal fun allowedGuideNavigation(uri: Uri): Boolean {
    val site = Uri.parse(BuildConfig.WEASELPLEX_WEBSITE_URL.ifBlank { return false })
    if (!uri.scheme.equals("https", ignoreCase = true)) return false
    if (!uri.host.equals(site.host, ignoreCase = true) || uri.userInfo != null) return false
    if (uri.port != -1 && uri.port != 443) return false
    val path = uri.path ?: return false
    return path.startsWith("/weaselplex/guide/") || path == "/api/guide-open" || path == "/login"
}
