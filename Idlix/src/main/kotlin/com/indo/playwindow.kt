package com.indo

import android.annotation.SuppressLint
import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.ViewGroup
import android.view.Window
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import android.widget.TextView
import com.lagradost.cloudstream3.CloudStreamApp
import com.lagradost.cloudstream3.CommonActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/**
 * Jendela WebView khusus untuk login / verifikasi Idlix **1x saja**.
 * Status disimpan permanen di SharedPreferences agar PlayWindow tidak muncul berulang.
 */
object PlayWindow {
    private const val PREFS_NAME = "idlix_play_window"
    private const val KEY_LOGIN_DONE = "login_done"
    private const val WAIT_MS = 4 * 60_000L

    @Volatile
    private var completedInMemory = false

    @Volatile
    private var shownThisSession = false

    private fun prefs() = runCatching {
        CloudStreamApp.context?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }.getOrNull()

    /** True bila login 1x sudah pernah diselesaikan. */
    fun hasCompletedLogin(): Boolean {
        if (completedInMemory) return true
        val saved = prefs()?.getBoolean(KEY_LOGIN_DONE, false) ?: false
        if (saved) completedInMemory = true
        return saved
    }

    /** Tandai login selesai permanen dan simpan cookie WebView. */
    private fun markLoginCompleted() {
        completedInMemory = true
        shownThisSession = true
        runCatching { CookieManager.getInstance().flush() }
        prefs()?.edit()?.putBoolean(KEY_LOGIN_DONE, true)?.apply()
    }

    /** Opsional: panggil hanya jika suatu saat ingin memunculkan ulang jendela login. */
    fun resetLogin() {
        completedInMemory = false
        shownThisSession = false
        prefs()?.edit()?.remove(KEY_LOGIN_DONE)?.apply()
    }

    /** Hanya boleh tampil jika belum pernah login 1x dan belum pernah muncul di sesi ini. */
    fun canShow(): Boolean = try {
        !hasCompletedLogin() &&
            !shownThisSession &&
            CommonActivity.activity != null
    } catch (_: Throwable) {
        false
    }

    /**
     * Menampilkan jendela login Idlix maksimal 1x.
     * Cookie login akan otomatis disimpan oleh CookieManager setelah user selesai login.
     * Mengembalikan true jika login sudah selesai/tersimpan.
     */
    suspend fun loginOnce(loginUrl: String): Boolean {
        if (hasCompletedLogin()) return true
        if (shownThisSession) return false
        shownThisSession = true

        return withTimeoutOrNull(WAIT_MS) {
            withContext(Dispatchers.Main) {
                suspendCancellableCoroutine { cont ->
                    val activity = CommonActivity.activity
                    if (activity == null) {
                        cont.resume(false)
                        return@suspendCancellableCoroutine
                    }

                    var done = false
                    lateinit var dialog: Dialog
                    lateinit var web: WebView

                    fun finish(success: Boolean) {
                        if (done) return
                        done = true
                        if (success) markLoginCompleted()
                        else runCatching { CookieManager.getInstance().flush() }
                        Handler(Looper.getMainLooper()).post {
                            runCatching {
                                web.stopLoading()
                                web.loadUrl("about:blank")
                                web.destroy()
                            }
                            runCatching { dialog.dismiss() }
                            if (cont.isActive) cont.resume(success)
                        }
                    }

                    dialog = Dialog(activity, android.R.style.Theme_DeviceDefault_NoActionBar_Fullscreen)
                    dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
                    val density = activity.resources.displayMetrics.density
                    fun dp(v: Int) = (v * density).toInt()

                    val root = LinearLayout(activity).apply {
                        orientation = LinearLayout.VERTICAL
                        setBackgroundColor(Color.BLACK)
                    }
                    val bar = LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(dp(16), dp(10), dp(12), dp(10))
                        setBackgroundColor(Color.parseColor("#1A1546"))
                    }
                    bar.addView(
                        TextView(activity).apply {
                            text = "Idlix: silakan login / verifikasi 1x. Jika sudah selesai, tekan Selesai."
                            setTextColor(Color.WHITE)
                            textSize = 14f
                        },
                        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    )
                    bar.addView(
                        TextView(activity).apply {
                            text = "Selesai"
                            setTextColor(Color.parseColor("#6EE7B7"))
                            typeface = Typeface.DEFAULT_BOLD
                            textSize = 15f
                            setPadding(dp(16), dp(8), dp(12), dp(8))
                            isFocusable = true
                            isClickable = true
                            setOnClickListener { finish(true) }
                        }
                    )
                    bar.addView(
                        TextView(activity).apply {
                            text = "Tutup"
                            setTextColor(Color.WHITE)
                            typeface = Typeface.DEFAULT_BOLD
                            textSize = 15f
                            setPadding(dp(12), dp(8), dp(16), dp(8))
                            isFocusable = true
                            isClickable = true
                            setOnClickListener { finish(false) }
                        }
                    )
                    root.addView(
                        bar,
                        LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        )
                    )

                    web = WebView(activity)
                    @SuppressLint("SetJavaScriptEnabled")
                    web.settings.javaScriptEnabled = true
                    web.settings.domStorageEnabled = true
                    web.settings.mediaPlaybackRequiresUserGesture = false
                    web.settings.setSupportMultipleWindows(false)
                    web.settings.javaScriptCanOpenWindowsAutomatically = false
                    CookieManager.getInstance().setAcceptCookie(true)
                    CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)

                    val site = Uri.parse(loginUrl).host.orEmpty()
                    web.webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(
                            view: WebView,
                            request: WebResourceRequest
                        ): Boolean {
                            val host = request.url.host.orEmpty()
                            val allowed = host == site ||
                                host.endsWith("idlixku.com") ||
                                host.endsWith("cloudflare.com") ||
                                host.endsWith("google.com") ||
                                host.endsWith("googleapis.com") ||
                                host.endsWith("gstatic.com")
                            return !allowed
                        }

                        override fun onPageFinished(view: WebView, url: String) {
                            runCatching { CookieManager.getInstance().flush() }
                        }
                    }

                    root.addView(
                        web,
                        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
                    )
                    dialog.setContentView(root)
                    dialog.setOnDismissListener { finish(false) }
                    cont.invokeOnCancellation { finish(false) }
                    dialog.show()
                    web.loadUrl(loginUrl, mapOf("Referer" to "https://$site/"))
                }
            }
        } ?: false
    }
}