package dev.kurucan.vision

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Presentation
import android.graphics.Color
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout

/**
 * Self-contained floating WebView backend (NO Shizuku / NO ADB needed).
 *
 * Uses an unprivileged private VirtualDisplay + Presentation so Android renders
 * a real hardware-accelerated WebView (including YouTube HTML5 video) straight
 * into the window's SurfaceTexture with zero CPU bitmap copying.
 *
 * All WebView / Presentation calls are marshaled onto the main thread.
 */
class BrowserBackend(
    private val activity: Activity,
    private val surface: Surface,
    width: Int,
    height: Int,
    private val dpi: Int,
    initialUrl: String,
    private val onStateChanged: (hostLabel: String, canGoBack: Boolean) -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())
    private var virtualDisplay: VirtualDisplay? = null
    private var presentation: Presentation? = null
    private var webView: WebView? = null
    @Volatile var closed = false
        private set

    @Volatile var canGoBack = false
        private set
    @Volatile var currentLabel = "Home"
        private set

    init {
        main.post { startOnMain(width, height, initialUrl) }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun startOnMain(width: Int, height: Int, initialUrl: String) {
        if (closed || activity.isFinishing || activity.isDestroyed) return
        try {
            val dm = activity.getSystemService(DisplayManager::class.java)
            // Private virtual display: requires NO special permissions, NO Shizuku, NO root.
            val vd = dm.createVirtualDisplay(
                "VisionBrowser",
                width,
                height,
                dpi,
                surface,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY,
            ) ?: error("createVirtualDisplay returned null")
            virtualDisplay = vd

            val p = Presentation(activity, vd.display)
            presentation = p

            val container = FrameLayout(p.context).apply {
                setBackgroundColor(Color.parseColor("#111318"))
            }
            val wv = WebView(p.context).apply {
                setBackgroundColor(Color.parseColor("#111318"))
                isFocusable = true
                isFocusableInTouchMode = true
                settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    databaseEnabled = true
                    mediaPlaybackRequiresUserGesture = false
                    loadWithOverviewMode = true
                    useWideViewPort = true
                    builtInZoomControls = false
                    displayZoomControls = false
                    mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                    // Desktop-friendly user agent works nicely in wide floating VR windows;
                    // fallback cleanly if YouTube prefers standard mobile Chrome.
                    userAgentString = settings.userAgentString
                }
                webChromeClient = WebChromeClient()
                webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                        val scheme = request?.url?.scheme?.lowercase() ?: return false
                        return scheme != "http" && scheme != "https" && scheme != "data" && scheme != "about"
                    }

                    override fun onPageFinished(view: WebView?, url: String?) {
                        updateState(view, url)
                    }

                    override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                        updateState(view, url)
                    }
                }
            }
            webView = wv
            container.addView(wv, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            p.setContentView(container)
            p.show()

            val target = initialUrl.trim()
            if (target.isEmpty() || target.equals("home", ignoreCase = true)) {
                loadHomeOnMain(wv)
            } else {
                wv.loadUrl(normalizeUrl(target))
            }
        } catch (e: Throwable) {
            Log.e(TAG, "Failed to start WebView backend", e)
            currentLabel = "Browser error"
            onStateChanged(currentLabel, false)
        }
    }

    private fun updateState(view: WebView?, url: String?) {
        canGoBack = view?.canGoBack() == true
        currentLabel = when {
            url.isNullOrBlank() || url.startsWith("data:") || url.startsWith("about:") -> "Home"
            else -> runCatching { Uri.parse(url).host?.removePrefix("www.") }.getOrNull()?.takeIf { it.isNotBlank() } ?: "Web"
        }
        onStateChanged(currentLabel, canGoBack)
    }

    fun touch(action: Int, x: Float, y: Float, downTime: Long) {
        if (closed) return
        main.post {
            val wv = webView ?: return@post
            val now = SystemClock.uptimeMillis()
            val event = MotionEvent.obtain(
                downTime,
                now,
                action,
                x.coerceIn(0f, (wv.width - 1).coerceAtLeast(0).toFloat()),
                y.coerceIn(0f, (wv.height - 1).coerceAtLeast(0).toFloat()),
                0,
            )
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            if (action == MotionEvent.ACTION_DOWN) wv.requestFocus()
            wv.dispatchTouchEvent(event)
            event.recycle()
        }
    }

    fun scroll(dx: Float, dy: Float) {
        if (closed) return
        main.post {
            val wv = webView ?: return@post
            // Positive vertical axis (scroll up) moves page toward top (-dy).
            wv.scrollBy((dx * SCROLL_STEP).toInt(), (-dy * SCROLL_STEP).toInt())
        }
    }

    fun dispatchKey(action: Int, keyCode: Int, metaState: Int) {
        if (closed) return
        main.post {
            val wv = webView ?: return@post
            val now = SystemClock.uptimeMillis()
            val event = KeyEvent(now, now, action, keyCode, 0, metaState, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD)
            wv.requestFocus()
            wv.dispatchKeyEvent(event)
        }
    }

    fun goBack(): Boolean {
        val back = canGoBack
        if (back && !closed) main.post { webView?.takeIf { it.canGoBack() }?.goBack() }
        return back
    }

    fun goForward() {
        if (closed) return
        main.post { webView?.takeIf { it.canGoForward() }?.goForward() }
    }

    fun reload() {
        if (closed) return
        main.post {
            val wv = webView ?: return@post
            val u = wv.url
            if (u.isNullOrBlank() || u.startsWith("data:")) loadHomeOnMain(wv)
            else wv.reload()
        }
    }

    fun loadHome() {
        if (closed) return
        main.post { webView?.let(::loadHomeOnMain) }
    }

    fun loadUrl(raw: String) {
        if (closed) return
        main.post {
            val wv = webView ?: return@post
            val t = raw.trim()
            if (t.isEmpty() || t.equals("home", ignoreCase = true)) loadHomeOnMain(wv)
            else wv.loadUrl(normalizeUrl(t))
        }
    }

    fun resize(width: Int, height: Int) {
        if (closed) return
        main.post {
            runCatching { virtualDisplay?.resize(width, height, dpi) }
        }
    }

    fun setSurface(nextSurface: Surface?) {
        if (closed) return
        main.post {
            runCatching { virtualDisplay?.surface = nextSurface }
        }
    }

    fun pause() {
        main.post {
            runCatching { webView?.onPause() }
        }
    }

    fun resume() {
        if (closed) return
        main.post {
            runCatching { webView?.onResume() }
        }
    }

    fun destroy() {
        if (closed) return
        closed = true
        main.post {
            runCatching {
                webView?.apply {
                    stopLoading()
                    loadUrl("about:blank")
                    onPause()
                    destroy()
                }
            }
            webView = null
            runCatching { presentation?.dismiss() }
            presentation = null
            runCatching { virtualDisplay?.release() }
            virtualDisplay = null
        }
    }

    private fun loadHomeOnMain(wv: WebView) {
        wv.loadDataWithBaseURL("https://vision.local/", HOME_HTML, "text/html", "UTF-8", null)
        currentLabel = "Home"
        canGoBack = wv.canGoBack()
        onStateChanged(currentLabel, canGoBack)
    }

    companion object {
        private const val TAG = "VisionBrowser"
        private const val SCROLL_STEP = 110f

        fun normalizeUrl(raw: String): String {
            val s = raw.trim()
            return when {
                s.startsWith("http://", ignoreCase = true) || s.startsWith("https://", ignoreCase = true) -> s
                s.contains('.') && !s.contains(' ') -> "https://$s"
                else -> "https://www.google.com/search?q=" + Uri.encode(s)
            }
        }

        private val HOME_HTML = """
            <!doctype html>
            <html>
            <head>
              <meta charset="utf-8">
              <meta name="viewport" content="width=device-width,initial-scale=1">
              <style>
                *{box-sizing:border-box}
                body{
                  margin:0;padding:36px 28px;font-family:-apple-system,Roboto,sans-serif;
                  background:linear-gradient(160deg,#162033 0%,#26273b 55%,#14151e 100%);
                  color:#fff;min-height:100vh;display:flex;flex-direction:column;align-items:center;
                }
                h1{margin:6px 0 4px;font-size:32px;letter-spacing:-.5px}
                p.sub{margin:0 0 26px;color:#b4bdd0;font-size:15px}
                form{display:flex;width:100%;max-width:760px;margin-bottom:28px;gap:10px}
                input{
                  flex:1;padding:16px 20px;border-radius:16px;border:1px solid #ffffff2b;
                  background:#ffffff14;color:#fff;font-size:18px;outline:none;
                }
                input::placeholder{color:#a8b2c7}
                button{
                  padding:0 26px;border-radius:16px;border:none;background:#4da3ff;
                  color:#0b1220;font-size:17px;font-weight:700;cursor:pointer;
                }
                .grid{
                  display:grid;grid-template-columns:repeat(3,1fr);gap:16px;
                  width:100%;max-width:760px;
                }
                a.card{
                  display:flex;flex-direction:column;align-items:center;justify-content:center;
                  text-decoration:none;color:#fff;background:#ffffff14;border:1px solid #ffffff24;
                  border-radius:20px;padding:26px 14px;font-size:20px;font-weight:600;
                }
                a.card span{font-size:13px;color:#aeb8ce;margin-top:6px;font-weight:400}
                a.card:active{background:#ffffff28}
              </style>
            </head>
            <body>
              <h1>Vision Browser</h1>
              <p class="sub">No Shizuku required · Hardware-accelerated WebView</p>
              <form onsubmit="go();return false;">
                <input id="q" type="text" placeholder="Search Google or enter URL (e.g. youtube.com)" />
                <button type="submit">Go</button>
              </form>
              <div class="grid">
                <a class="card" href="https://m.youtube.com">YouTube<span>Video</span></a>
                <a class="card" href="https://www.google.com">Google<span>Search</span></a>
                <a class="card" href="https://en.wikipedia.org">Wikipedia<span>Encyclopedia</span></a>
                <a class="card" href="https://duckduckgo.com">DuckDuckGo<span>Private Search</span></a>
                <a class="card" href="https://www.reddit.com">Reddit<span>Communities</span></a>
                <a class="card" href="https://github.com">GitHub<span>Code</span></a>
              </div>
              <script>
                function go(){
                  var v=document.getElementById('q').value.trim();
                  if(!v)return;
                  if(v.indexOf('http://')===0||v.indexOf('https://')===0)location.href=v;
                  else if(v.indexOf('.')>-1&&v.indexOf(' ')===-1)location.href='https://'+v;
                  else location.href='https://www.google.com/search?q='+encodeURIComponent(v);
                }
              </script>
            </body>
            </html>
        """.trimIndent()
    }
}
