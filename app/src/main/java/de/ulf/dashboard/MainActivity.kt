package de.ulf.dashboard

import android.annotation.SuppressLint
import android.app.Activity
import android.app.ActivityManager
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.net.http.SslError
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.TextView
import java.io.File
import java.io.IOException

class MainActivity : Activity() {
    private companion object {
        const val TAG = "Dashboard"
        const val LOAD_TIMEOUT_MS = 30_000L
        const val ERROR_DELAY_MS = 5_000L
        const val SETTINGS_PORT = 2411
        const val CONFIG_ASSET = "dashboards.json"
        const val UI_ASSET = "index.html"
        const val PASSWORD_FILE = "portal-password.txt"
        const val SESSIONS_FILE = "portal-sessions.json"
        const val PREFS = "dashboard"
        const val PREF_SERVER_ENABLED = "server_enabled"
        const val EDGE_STRIP_DP = 32
        const val SWIPE_OPEN_DP = 48
        const val REQUEST_EXPORT = 1
        const val REQUEST_IMPORT = 2
        const val EXPORT_FILE_NAME = "dashboards.json"
    }

    private lateinit var pagesLayout: FrameLayout // one stacked WebView per page; the shown one is on top
    @Volatile private var pages: List<Page> = emptyList() // read by HTTP threads for the status view
    private var webViews: List<WebView> = emptyList()
    private lateinit var status: TextView
    @Volatile private var controller: RotationController? = null
    private val tracker = StatusTracker()
    private var overlay: WebView? = null // page thrown onto the board ad hoc, above all rotation pages
    @Volatile private var overlayUrl: String? = null // read by HTTP threads for the status view
    private var resumeAfterOverlay = true
    private lateinit var drawer: SettingsDrawer
    private lateinit var api: ConfigApi
    private lateinit var store: ConfigStore
    private lateinit var passwordStore: PasswordStore
    private lateinit var sessionStore: SessionStore
    private lateinit var auth: PortalAuth
    private lateinit var pairingPrompt: PairingPrompt
    private var server: HttpServer? = null
    private var resumed = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        status = TextView(this).apply { setTextColor(0xFFFF5555.toInt()); textSize = 20f }
        drawer = SettingsDrawer(this, object : DrawerListener {
            override fun onServerToggle(enabled: Boolean) = setServerEnabled(enabled)
            override fun onExport() = pickFile(Intent.ACTION_CREATE_DOCUMENT, REQUEST_EXPORT)
            override fun onImport() = pickFile(Intent.ACTION_OPEN_DOCUMENT, REQUEST_IMPORT)
            override fun onNewPassword() = regeneratePassword()
            override fun onRevokeSessions() = revokeSessions()
            override fun onEndOverlay() = endOverlay()
        })
        pairingPrompt = PairingPrompt(this, onApprove = ::approvePairing, onReject = { id -> auth.reject(id) })
        pagesLayout = FrameLayout(this)
        setContentView(FrameLayout(this).apply {
            addView(pagesLayout)
            addView(status)
            addView(edgeStrip(), FrameLayout.LayoutParams(dp(EDGE_STRIP_DP), FrameLayout.LayoutParams.MATCH_PARENT, Gravity.START))
            addView(drawer, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            addView(pairingPrompt, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        })

        passwordStore = PasswordStore(File(filesDir, PASSWORD_FILE))
        sessionStore = SessionStore(File(filesDir, SESSIONS_FILE), onChange = { count -> runOnUiThread { drawer.showSessions(count) } })
        auth = PortalAuth(sessionStore, { passwordStore.load() }, { request -> runOnUiThread { pairingPrompt.show(request) } })
        drawer.showSessions(sessionStore.count())
        store = ConfigStore(File(filesDir, CONFIG_ASSET), readAsset(CONFIG_ASSET))
        val pages = try {
            store.load()
        } catch (e: ConfigException) {
            Log.e(TAG, e.message.orEmpty(), e)
            status.text = "${e.message} - fix it via http://<board-ip>:$SETTINGS_PORT or delete the app data"
            emptyList()
        }
        if (pages.isNotEmpty()) applyConfig(pages)
        api = ConfigApi(store, readAsset(UI_ASSET), RemoteOperations()) { changed -> runOnUiThread { applyConfig(changed) } }
        setServerEnabled(getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean(PREF_SERVER_ENABLED, true))
    }

    /**
     * All WebViews stay visible and stacked: Chromium keeps rendering views it considers visible, so a page
     * preloaded behind the current one is fully rendered when it is brought to the front.
     */
    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView(index: Int, page: Page): WebView = WebView(this).apply {
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.mediaPlaybackRequiresUserGesture = false
        if (page.desktop) applyDesktopUserAgent(settings)
        webViewClient = DashboardClient(index)
        applyZoom(this, page.zoom)
    }

    /** The board is a 4K screen, not a phone: send a desktop Chrome UA so sites serve their desktop layout. */
    private fun applyDesktopUserAgent(settings: WebSettings) {
        val desktop = UserAgent.desktop(settings.userAgentString)
        if (desktop == null) {
            Log.w(TAG, "no Chrome token in user agent '${settings.userAgentString}', keeping the mobile UA - update the system WebView")
            return
        }
        settings.userAgentString = desktop
    }

    private fun buildWebViews() {
        webViews.forEach { it.destroy() }
        pagesLayout.removeAllViews()
        webViews = pages.mapIndexed { index, page -> createWebView(index, page).also(pagesLayout::addView) }
        overlay?.let(pagesLayout::addView) // stays on top of the rebuilt pages
    }

    /** Starts the rotation; while a page is shown above it the rotation only preloads and never takes over. */
    private fun startRotation() {
        controller?.start()
        if (overlay != null) controller?.pause()
    }

    /**
     * Shows [request] above the rotation, which stays paused until [endOverlay] (drawer button or API).
     * Links open in the same WebView and pinch zoom works, so one can browse on from the given URL.
     */
    @SuppressLint("SetJavaScriptEnabled")
    private fun showOverlay(request: ShowRequest) {
        val replacing = overlay
        if (replacing == null) resumeAfterOverlay = controller?.isPaused != true
        replacing?.let { pagesLayout.removeView(it); it.destroy() }
        val view = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.setSupportZoom(true)
            settings.builtInZoomControls = true
            settings.displayZoomControls = false
            if (request.desktop) applyDesktopUserAgent(settings)
            webViewClient = OverlayClient()
            applyZoom(this, request.zoom)
            loadUrl(request.url)
        }
        Log.i(TAG, "overlay ${request.url}")
        overlay = view
        overlayUrl = request.url
        pagesLayout.addView(view)
        controller?.pause()
        status.text = ""
        drawer.showOverlay(request.url)
    }

    private fun endOverlay() {
        val view = overlay ?: return
        Log.i(TAG, "overlay ended")
        pagesLayout.removeView(view)
        view.destroy()
        overlay = null
        overlayUrl = null
        status.text = ""
        drawer.showOverlay(null)
        if (resumeAfterOverlay) controller?.resume()
    }

    /** The renderer process died (crash or OOM kill): all WebViews are unusable, so rebuild them and restart the rotation. */
    private fun replaceWebViews() {
        controller?.stop()
        buildWebViews()
        status.text = "Renderer restarted"
        if (resumed) startRotation()
    }

    /** Invisible strip on the left edge: swiping right from it opens the drawer. */
    @SuppressLint("ClickableViewAccessibility")
    private fun edgeStrip(): View {
        var downX = 0f
        return View(this).apply {
            setOnTouchListener { _, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> downX = event.x
                    MotionEvent.ACTION_MOVE -> if (!drawer.isOpen && event.x - downX > dp(SWIPE_OPEN_DP)) drawer.open()
                }
                true
            }
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun pickFile(action: String, requestCode: Int) {
        val intent = Intent(action).addCategory(Intent.CATEGORY_OPENABLE)
        if (requestCode == REQUEST_EXPORT) {
            intent.setType("application/json").putExtra(Intent.EXTRA_TITLE, EXPORT_FILE_NAME)
        } else {
            intent.setType("*/*") // files from USB sticks often have no json mime type
        }
        try {
            startActivityForResult(intent, requestCode)
        } catch (e: ActivityNotFoundException) {
            drawer.showMessage("Kein Dateiauswahl-Dialog auf diesem Gerät - Export/Import nicht möglich")
        }
    }

    @Deprecated("Result of the system file picker")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data
        if (resultCode != RESULT_OK || uri == null) return // picker cancelled
        if (requestCode == REQUEST_EXPORT) exportTo(uri) else importFrom(uri)
    }

    private fun exportTo(uri: Uri) {
        try {
            val out = contentResolver.openOutputStream(uri, "wt") ?: throw IOException("Datei nicht beschreibbar")
            out.use { ConfigTransfer.export(store.load(), it) }
            drawer.showMessage("Export erfolgreich")
        } catch (e: IOException) {
            drawer.showMessage("Export fehlgeschlagen: ${e.message} - anderen Speicherort wählen")
        } catch (e: ConfigException) {
            drawer.showMessage("Export fehlgeschlagen: ${e.message}")
        }
    }

    private fun importFrom(uri: Uri) {
        try {
            val input = contentResolver.openInputStream(uri) ?: throw IOException("Datei nicht lesbar")
            val pages = input.use { ConfigTransfer.parseImport(it) } // validated before anything is overwritten
            store.save(pages)
            applyConfig(pages)
            drawer.showMessage("Import erfolgreich: ${pages.size} Seite(n)")
        } catch (e: IOException) {
            drawer.showMessage("Import fehlgeschlagen: ${e.message} - Datei prüfen")
        } catch (e: ConfigException) {
            drawer.showMessage("Import fehlgeschlagen: ${e.message}")
        }
    }

    private fun readAsset(name: String): String = assets.open(name).bufferedReader().use { it.readText() }

    private fun setServerEnabled(enabled: Boolean) {
        if (enabled) startServer() else stopServer()
    }

    private fun regeneratePassword() {
        try {
            drawer.showCredentials(passwordStore.regenerate())
            drawer.showMessage("Neues Passwort aktiv")
        } catch (e: IOException) {
            drawer.showMessage("Passwort nicht geändert: ${e.message}")
        }
    }

    private fun approvePairing(id: String) {
        if (!auth.approve(id)) status.text = "Freigabe fehlgeschlagen - Anfrage abgelaufen oder Speicher voll. Im Browser erneut anfragen."
    }

    private fun revokeSessions() {
        try {
            sessionStore.clear()
            drawer.showMessage("Alle Freigaben widerrufen - Browser müssen neu bestätigt werden")
        } catch (e: IOException) {
            drawer.showMessage("Widerruf nicht gespeichert: ${e.message}")
        }
    }

    private fun startServer() {
        val httpServer = HttpServer(SETTINGS_PORT, api, auth) { Log.w(TAG, it) }
        try {
            drawer.showCredentials(passwordStore.load())
            httpServer.start()
        } catch (e: IOException) {
            val message = "Start fehlgeschlagen: ${e.message} - ist Port $SETTINGS_PORT belegt? Schalter erneut betätigen."
            Log.e(TAG, "settings server failed", e)
            status.text = message
            drawer.showServer(false, message)
            return
        }
        server = httpServer
        saveServerEnabled(true)
        drawer.showServer(true, "Läuft: http://${LocalAddress.findIpv4() ?: "<IP unbekannt>"}:$SETTINGS_PORT")
    }

    private fun stopServer() {
        server?.stop()
        server = null
        saveServerEnabled(false)
        drawer.showServer(false, "Gestoppt - Einstellungen nur noch über dieses Menü erreichbar")
    }

    private fun saveServerEnabled(enabled: Boolean) =
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean(PREF_SERVER_ENABLED, enabled).apply()

    /** Swaps in a new page list; runs on the UI thread. Restarts the rotation if the app is in the foreground. */
    private fun applyConfig(newPages: List<Page>) {
        controller?.stop()
        pages = newPages
        tracker.reset(newPages.size)
        buildWebViews()
        controller = RotationController(
            pages, WebViewLoader(), HandlerTimer(), HandlerTimer(), LOAD_TIMEOUT_MS, ERROR_DELAY_MS
        )
        if (resumed) startRotation()
    }

    override fun onResume() {
        super.onResume()
        hideSystemBars()
        resumed = true
        startRotation()
    }

    override fun onPause() {
        resumed = false
        controller?.stop()
        super.onPause()
    }

    override fun onDestroy() {
        server?.stop()
        super.onDestroy()
    }

    @Deprecated("Kiosk: back button closes the drawer or goes back in a page shown above the rotation")
    override fun onBackPressed() {
        if (drawer.isOpen) drawer.close() else overlay?.takeIf { it.canGoBack() }?.goBack()
    }

    private fun hideSystemBars() {
        window.insetsController?.apply {
            hide(WindowInsets.Type.systemBars())
            systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    /**
     * Zoom by the WebView itself: the page is laid out at screen size / zoom and the WebView fills the screen.
     * A View transform (scaleX/scaleY) made Chromium re-raster the scaled surface and flicker on Android 16.
     * The viewport meta tag is ignored (no wide viewport), so the zoom applies to every page alike.
     */
    private fun applyZoom(view: WebView, zoomPercent: Int) {
        view.layoutParams = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        view.settings.useWideViewPort = false
        view.settings.loadWithOverviewMode = false
        // 0 would mean "WebView default" (density-scaled), which differs from an explicit 100
        view.setInitialScale(zoomPercent)
    }

    private inner class WebViewLoader : PageLoader {
        override fun load(index: Int) {
            Log.i(TAG, "load ${pages[index].url}")
            tracker.loadStarted(index)
            webViews[index].loadUrl(pages[index].url)
        }

        override fun show(index: Int) {
            Log.i(TAG, "show ${pages[index].url}")
            status.text = ""
            tracker.shown(index)
            webViews[index].bringToFront()
            overlay?.bringToFront()
        }

        override fun loaded(index: Int) = tracker.loaded(index)

        override fun timedOut(index: Int) = tracker.failed(index, "Timeout nach ${LOAD_TIMEOUT_MS / 1000} s")
    }

    /** Backs the portal's status view and remote control; HTTP threads hop to the UI thread for anything that touches views. */
    private inner class RemoteOperations : DashboardOperations {
        override fun statusJson(): String = tracker.toJson(pages, controller?.isPaused == true, memoryInfo(), overlayUrl)

        override fun show(request: ShowRequest) = runOnUiThread { showOverlay(request) }

        override fun endShow() = runOnUiThread { endOverlay() }

        override fun control(action: ControlAction) {
            runOnUiThread {
                if (overlay != null) return@runOnUiThread // the rotation is held until the shown page is ended
                val c = controller ?: return@runOnUiThread
                when (action) {
                    ControlAction.NEXT -> c.next()
                    ControlAction.PREVIOUS -> c.previous()
                    ControlAction.PAUSE -> c.pause()
                    ControlAction.RESUME -> c.resume()
                    ControlAction.RELOAD -> c.reload()
                }
            }
        }
    }

    /** Client of the page shown above the rotation: reports errors on screen, never feeds the rotation controller. */
    private inner class OverlayClient : WebViewClient() {
        override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
            status.text = ""
        }

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            if (request.isForMainFrame) status.text = "Load failed: ${request.url}: ${error.description}"
        }

        override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
            handler.cancel() // never show a page whose certificate cannot be verified
            if (isMainFrame(view, error)) status.text = "Load failed: ${error.url}: ${SslErrors.describe(error.primaryError)}"
        }

        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            Log.e(TAG, "overlay renderer gone, crashed=${detail.didCrash()}")
            if (view === overlay) {
                endOverlay()
                status.text = "Eingeblendete Seite abgestürzt - Rotation läuft wieder"
            }
            return true
        }
    }

    /** SslError has no main-frame flag; a failing sub-resource (ad, tracker) must not fail the whole page. */
    private fun isMainFrame(view: WebView, error: SslError): Boolean =
        error.url == view.url || Uri.parse(error.url).host == Uri.parse(view.url ?: "").host

    private fun memoryInfo(): MemoryInfo {
        val info = ActivityManager.MemoryInfo()
        getSystemService(ActivityManager::class.java).getMemoryInfo(info)
        return MemoryInfo(info.availMem shr 20, info.totalMem shr 20, info.lowMemory)
    }

    private class HandlerTimer : Timer {
        private val handler = Handler(Looper.getMainLooper())
        private var pending: Runnable? = null

        override fun start(delayMs: Long, action: () -> Unit) {
            cancel()
            pending = Runnable(action).also { handler.postDelayed(it, delayMs) }
        }

        override fun cancel() {
            pending?.let(handler::removeCallbacks)
            pending = null
        }
    }

    private inner class DashboardClient(private val index: Int) : WebViewClient() {
        override fun onPageFinished(view: WebView, url: String) {
            Log.i(TAG, "finished $url")
            controller?.onPageLoaded(index)
        }

        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            if (view !in webViews) return true // already replaced after the first notification
            Log.e(TAG, "renderer gone, crashed=${detail.didCrash()}")
            replaceWebViews()
            return true
        }

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            if (request.isForMainFrame) fail("${request.url}: ${error.description}")
        }

        override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
            if (request.isForMainFrame) fail("${request.url}: HTTP ${response.statusCode}")
        }

        // Without this the WebView silently cancels and reports the blank page as loaded
        override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
            handler.cancel() // never show a page whose certificate cannot be verified
            if (isMainFrame(view, error)) fail("${error.url}: ${SslErrors.describe(error.primaryError)}")
        }

        private fun fail(message: String) {
            Log.w(TAG, "failed $message")
            tracker.failed(index, message)
            status.text = "Load failed: $message"
            controller?.onPageFailed(index)
        }
    }
}
