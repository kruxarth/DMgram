package app.dmgram.tabs

import android.content.ActivityNotFoundException
import android.graphics.BitmapFactory
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.webkit.WebView
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import androidx.webkit.ScriptHandler
import androidx.webkit.WebViewCompat
import app.dmgram.BuildConfig
import app.dmgram.DMGramApp
import app.dmgram.nav.Chrome
import app.dmgram.R
import app.dmgram.nav.CompiledRules
import app.dmgram.nav.NavAction
import app.dmgram.nav.RouteClass
import app.dmgram.nav.Rules
import app.dmgram.nav.chromeFor
import app.dmgram.nav.decide
import app.dmgram.nav.decideIncoming
import app.dmgram.nav.normalizePath
import app.dmgram.rules.RulesRepository
import app.dmgram.ui.ErrorKind
import app.dmgram.update.AboutLinks
import app.dmgram.update.UpdateChecker
import app.dmgram.update.UpdateInfo
import app.dmgram.ui.theme.windowBackground
import app.dmgram.web.Bridge
import app.dmgram.web.BridgeEvent
import app.dmgram.web.DMGramChromeClient
import app.dmgram.web.DMGramWebViewClient
import app.dmgram.web.InjectBundle
import app.dmgram.web.LoginState
import app.dmgram.web.WebViewFactory
import app.dmgram.web.jsQuote
import java.net.URI
import java.net.URISyntaxException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

class TabController(
    private val activity: ComponentActivity,
    private val container: FrameLayout,
    private val media: app.dmgram.web.MediaRequests,
    /** The screen the user is looking at has usable content (releases the splash). */
    private val onReady: () -> Unit,
    private val onChanged: () -> Unit,
) {
    private val prefs = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val jobs = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val rulesRepository = RulesRepository(activity, prefs)
    private val updateChecker = UpdateChecker(prefs)
    private val main = Handler(Looper.getMainLooper())
    private val slots = Tab.entries.associateWith { Slot(it, if (it == Tab.HOME) Surface.FEED else Surface.PAGE) }

    /** Home's second WebView: Instagram's normal home, trimmed to the stories tray, above the Following feed. */
    private val stories = Slot(Tab.HOME, Surface.STORIES)
    private val density = activity.resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(activity).scaledTouchSlop

    /** A touch on the stories tray, held until it is clearly a tap, a sideways swipe, or a vertical drag. */
    private var stripDown: MotionEvent? = null

    /** The current tray touch turned out vertical: it belongs to the feed below, which gets the rest of it. */
    private var stripHandoff = false

    /** Stories tray height in dp (0 until measured once); the strip's height and the feed's top spacer. */
    private var trayDp = 0

    /** Following feed scroll offset in dp, capped at Bridge.SCROLL_CAP. */
    private var feedY = 0
    private var followingRewriteAt = 0L
    private var rulesJson: String = "{}"
    private var compiled = CompiledRules(Rules())
    private var current = Tab.HOME
    private var loggedIn = false
    private var username: String? = null
    private var homeUnread: Int? = null
    private var activityDot = false
    private var avatar: ImageBitmap? = null
    private var titleUnread: Int? = null
    private var refreshing = false

    /** The page a pull or reselect reloaded; only it ends the spinner (on Home: Following, not the stories strip). */
    private var refreshSlot: Slot? = null
    private val refreshTimeout = Runnable {
        endRefresh()
        publish()
    }
    private var blockedVisible = false
    private var aboutOpen = false

    /** The Home header's + (About sheet switch). Off: Home is for scrolling only. */
    private var createEnabled = true

    /** The Post/Story menu is open in the stories strip; the strip stays pinned under the header meanwhile. */
    private var createOpen = false
    private var pageDark: Boolean? = null
    private var keyboardOpen = false
    private var remoteJob: Job? = null
    private var rulesVersion = 1
    private var updateInfo: UpdateInfo? = null
    private var updateDismissed = false
    private var checkingUpdate = false
    private var foreground = true

    /** Home's first post is on screen (or Home has had long enough): DMs may now load in the background. */
    private var homeLoaded = false

    /** A cold DM link: Home's two pages wait until the thread is up, so they don't compete with it. */
    private var homeDeferred = false
    private val preloadDms = Runnable {
        homeLoaded = true
        maybePreloadDms()
    }
    private val loadHome = Runnable { loadDeferredHome() }
    private var blockedAt = 0L
    private var hideNotice: Runnable? = null
    private val titlePattern = Regex("""^\((\d+)\)""")
    private val usernamePattern = Regex("""[A-Za-z0-9._]{1,30}""")

    fun start(incoming: String?) {
        username = prefs.getString(KEY_USERNAME, null)?.takeIf { usernamePattern.matches(it) }
        rulesJson = rulesRepository.bundled()
        val parsed = Rules.parse(rulesJson)
        compiled = CompiledRules(parsed)
        rulesVersion = parsed.version
        loggedIn = LoginState.isLoggedIn()
        trayDp = prefs.getInt(KEY_TRAY_DP, 0).coerceIn(0, 400)
        createEnabled = prefs.getBoolean(KEY_CREATE, true)
        val dmLink = loggedIn && !incoming.isNullOrBlank() &&
            decideIncoming(incoming, compiled).route.let { it == RouteClass.DIRECT_INBOX || it == RouteClass.DIRECT_THREAD }
        homeDeferred = dmLink
        create(Tab.HOME, load = !dmLink)
        if (loggedIn) createSlot(stories, load = !dmLink)
        if (!incoming.isNullOrBlank()) openIncoming(incoming)
        if (dmLink) main.postDelayed(loadHome, HOME_DEFER_MAX_MS)
        // DMs load in the background once Home's first post is up (sooner, see Ready), or after this at the latest.
        if (loggedIn) main.postDelayed(preloadDms, DM_PRELOAD_MAX_MS)
        publish()
    }

    /** Starts Home's deferred pages: when the DM link is up, when Home is opened, or after HOME_DEFER_MAX_MS. */
    private fun loadDeferredHome() {
        main.removeCallbacks(loadHome)
        if (!homeDeferred) return
        homeDeferred = false
        val feed = slots.getValue(Tab.HOME)
        rootOfSlot(feed)?.let { feed.web?.loadUrl(it) }
        stories.web?.loadUrl(STORIES_URL)
    }

    fun snapshot(): FrameUi {
        val slot = activeSlot()
        val chrome = visualChrome()
        return FrameUi(
            tab = current,
            showTabBar = chrome.showTabBar,
            showHomeHeader = chrome.showHomeHeader,
            fullScreen = chrome.fullScreen,
            progress = slot.progress,
            ready = slot.ready,
            unread = homeUnread ?: titleUnread ?: 0,
            activity = activityDot,
            avatar = avatar,
            blockedVisible = blockedVisible,
            aboutOpen = aboutOpen,
            createEnabled = createEnabled,
            showCreate = createEnabled && loggedIn && stories.web != null && stories.loadError == null && trayDp > 0,
            pageDark = pageDark,
            rulesVersion = rulesVersion,
            update = updateInfo,
            updateDismissed = updateDismissed,
            checkingUpdate = checkingUpdate,
            loadError = slot.loadError,
        )
    }

    fun select(tab: Tab) {
        if (!loggedIn && tab != Tab.HOME) return
        if (tab == Tab.PROFILE && username == null) {
            current = tab
            publish()
            return
        }
        if (slots.getValue(tab).web == null) create(tab, load = true)
        if (tab == Tab.HOME) loadDeferredHome()
        if (tab != current) {
            eval(slots.getValue(current).web, "pauseMedia()")
            if (current == Tab.HOME) eval(stories.web, "pauseMedia()")
        }
        if (tab != current) closeCreate()
        current = tab
        reveal(tab)
        publish()
    }

    fun reselect(tab: Tab) {
        if (tab != current) {
            select(tab)
            return
        }
        val slot = slots.getValue(tab)
        val web = slot.web ?: return
        if (!isRoot(tab, slot.url)) {
            val steps = stepsBackToRoot(web, tab)
            if (steps != null) {
                eval(web, "go(${-steps})")
            } else if (tab == Tab.HOME) {
                // The Following variant only renders from a real load; an in-page push would show Instagram's home.
                web.loadUrl(rootOf(tab))
            } else {
                val path = tab.rootPath(username)
                if (path != null) eval(web, "navigate(${jsQuote(path)})")
            }
            return
        }
        if (!slot.atTop) {
            eval(web, "scrollToTop()")
        } else {
            slot.ready = false
            startRefresh(slot)
            web.reload()
            if (tab == Tab.HOME) stories.web?.reload()
            publish()
        }
    }

    fun onBack() {
        val slot = activeSlot()
        if (slot.chrome?.isFullscreen() == true) {
            slot.chrome?.exitFullscreen()
            return
        }
        if (aboutOpen) {
            aboutOpen = false
            publish()
            return
        }
        if (createOpen) {
            closeCreate()
            return
        }
        if (slot.reelLocked) {
            val web = slot.web
            if (web != null) dismissReel(web, slot) else continueBack(slot)
            return
        }
        continueBack(slot)
    }

    private fun continueBack(slot: Slot) {
        if (slot.surface == Surface.STORIES) {
            // Like the app: back leaves the story viewer entirely instead of stepping through each story.
            closeStrip()
            return
        }
        val web = slot.web
        if (web != null && stepBack(web, slot)) return
        if (current != Tab.HOME) {
            select(Tab.HOME)
            return
        }
        activity.moveTaskToBack(true)
    }

    fun openAbout() {
        aboutOpen = true
        publish()
    }

    fun dismissAbout() {
        if (!aboutOpen) return
        aboutOpen = false
        publish()
    }

    fun dismissUpdate() {
        val version = updateInfo?.version ?: return
        prefs.edit().putString(KEY_UPDATE_DISMISSED, version).apply()
        updateDismissed = true
        publish()
    }

    fun installUpdate() {
        val info = updateInfo ?: return
        try {
            activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(info.apkUrl)))
        } catch (error: ActivityNotFoundException) {
            Log.e(DMGramApp.TAG, "No handler for the update ${info.version}", error)
        }
    }

    fun openGitHub() {
        val repo = BuildConfig.GITHUB_REPO
        if (repo.isBlank()) return
        openExternal(AboutLinks.repoUrl(repo))
    }

    fun openReport() {
        val repo = BuildConfig.GITHUB_REPO
        if (repo.isBlank()) return
        val body = AboutLinks.reportBody(
            appVersion = BuildConfig.VERSION_NAME,
            versionCode = BuildConfig.VERSION_CODE,
            rulesVersion = rulesVersion,
            androidVersion = Build.VERSION.RELEASE ?: "",
            webViewVersion = webViewVersion(),
        )
        openExternal(AboutLinks.reportUrl(repo, body))
    }

    fun retryLoad() {
        val slot = activeSlot()
        slot.loadError = null
        val web = slot.web
        if (web == null) create(current, load = true) else web.reload()
        if (current == Tab.HOME && slot !== stories && stories.loadError != null) {
            stories.loadError = null
            stories.web?.reload()
        }
        publish()
    }

    /**
     * The header's +. Instagram only opens its photo picker from a tap inside the page, so the menu is drawn in the
     * stories strip, right under the header, over Instagram's own (hidden) upload inputs. The tap on Post or Story
     * lands on the real input.
     */
    fun toggleCreate() {
        if (createOpen) {
            closeCreate()
            return
        }
        val web = stories.web ?: return
        createOpen = true
        layoutStrip()
        val config = buildJsonObject {
            put("post", activity.getString(R.string.create_post))
            put("story", activity.getString(R.string.create_story))
            put("dark", pageDark ?: isDark())
            // Right-aligned under the +: HomeHeader end padding 4 + heart 44 + gap 4 + search 44 + gap 4 (dp = CSS px).
            put("right", CREATE_MENU_RIGHT_DP)
        }
        eval(web, "openCreate(${config})")
    }

    private fun closeCreate() {
        if (!createOpen) return
        createOpen = false
        eval(stories.web, "closeCreate()")
        layoutStrip()
    }

    fun setCreateEnabled(enabled: Boolean) {
        createEnabled = enabled
        prefs.edit().putBoolean(KEY_CREATE, enabled).apply()
        if (!enabled) closeCreate()
        publish()
    }

    fun openSearch() {
        eval(slots.getValue(current).web, "openSearch()")
    }

    fun openActivity() {
        // Opening the page is seeing it: Instagram clears its own dot the same way.
        activityDot = false
        publish()
        eval(slots.getValue(current).web, "navigate(${jsQuote("/notifications/")})")
    }

    fun setKeyboardOpen(open: Boolean) {
        if (keyboardOpen == open) return
        keyboardOpen = open
        publish()
    }

    /** Instagram-like refresh spinner: text-colored arrow on the elevated surface, not Material purple. */
    private fun styleSwipe(swipe: SwipeRefreshLayout, dark: Boolean) {
        swipe.setColorSchemeColors(if (dark) 0xFFF5F5F5.toInt() else 0xFF262626.toInt())
        swipe.setProgressBackgroundColorSchemeColor(if (dark) 0xFF212328.toInt() else 0xFFFFFFFF.toInt())
    }

    fun setSystemDark(dark: Boolean) {
        val color = windowBackground(dark)
        for (slot in allSlots()) {
            slot.web?.setBackgroundColor(color)
            slot.swipe?.let { styleSwipe(it, dark) }
            eval(slot.web, "setSystemDark($dark)")
        }
    }

    fun openIncoming(raw: String) {
        val decision = decideIncoming(raw, compiled)
        when (decision.route) {
            RouteClass.DIRECT_INBOX, RouteClass.DIRECT_THREAD -> {
                if (!loggedIn) {
                    slots.getValue(Tab.HOME).web?.loadUrl(decision.url)
                    select(Tab.HOME)
                    return
                }
                if (slots.getValue(Tab.DMS).web == null) create(Tab.DMS, load = decision.route == RouteClass.DIRECT_INBOX)
                select(Tab.DMS)
                if (decision.route == RouteClass.DIRECT_THREAD) {
                    slots.getValue(Tab.DMS).web?.loadUrl(decision.url)
                }
            }
            // MainActivity is exported: any app can send any URL here, so only Instagram routes load in a WebView.
            else -> when (val action = decision.action) {
                is NavAction.Block -> {
                    select(Tab.HOME)
                    showBlocked()
                }
                is NavAction.External -> openExternal(action.url)
                is NavAction.System -> openSystem(action.url)
                // Feed only comes from the stories strip, never from decideIncoming.
                NavAction.Ignore, NavAction.Feed -> Unit
                NavAction.Allow, is NavAction.Switch -> {
                    select(Tab.HOME)
                    // Instagram's home link means DMGram's Home, which is already loaded.
                    if (decision.route != RouteClass.HOME_FEED) slots.getValue(Tab.HOME).web?.loadUrl(decision.url)
                }
            }
        }
    }

    fun onHostStart() {
        foreground = true
        try {
            allSlots().firstNotNullOfOrNull { it.web }?.resumeTimers()
        } catch (error: RuntimeException) {
            Log.e(DMGramApp.TAG, "resumeTimers failed", error)
        }
        for (slot in allSlots()) {
            try {
                slot.web?.onResume()
            } catch (error: RuntimeException) {
                Log.e(DMGramApp.TAG, "WebView onResume failed", error)
            }
        }
        refreshLogin()
        refreshRemote()
    }

    fun onHostStop() {
        foreground = false
        remoteJob?.cancel()
        for (slot in allSlots()) {
            try {
                slot.web?.onPause()
            } catch (error: RuntimeException) {
                Log.e(DMGramApp.TAG, "WebView onPause failed", error)
            }
        }
        try {
            allSlots().firstNotNullOfOrNull { it.web }?.pauseTimers()
        } catch (error: RuntimeException) {
            Log.e(DMGramApp.TAG, "pauseTimers failed", error)
        }
    }

    fun onTrim() {
        Log.i(DMGramApp.TAG, "Trimming WebViews current=$current")
        if (current != Tab.PROFILE) destroy(Tab.PROFILE)
        if (current != Tab.DMS) destroy(Tab.DMS)
        publish()
    }

    fun destroyAll() {
        jobs.cancel()
        hideNotice?.let { main.removeCallbacks(it) }
        main.removeCallbacks(preloadDms)
        main.removeCallbacks(loadHome)
        main.removeCallbacks(refreshTimeout)
        resetStripTouch()
        for (tab in Tab.entries) destroy(tab)
        destroySlot(stories)
    }

    fun applyRules(json: String) {
        rulesJson = json
        compiled = CompiledRules(Rules.parse(json))
        for (slot in allSlots()) {
            val web = slot.web ?: continue
            try {
                slot.script?.remove()
            } catch (error: RuntimeException) {
                Log.e(DMGramApp.TAG, "Could not remove the document-start script", error)
            }
            val strip = stripFor(slot)
            slot.script = InjectBundle.install(activity, web, slot.tab, slot.surface, strip, rulesJson)
            eval(web, "setConfig(${jsQuote(InjectBundle.configJson(slot.tab, slot.surface, strip, rulesJson))})")
        }
    }

    private fun allSlots(): List<Slot> = slots.values + stories

    /** The strip leaves its tray for a story (or the story composer): it then fills the screen. */
    private fun storiesExpanded(): Boolean =
        stories.web != null && stories.route != RouteClass.HOME_FEED

    private fun activeSlot(): Slot =
        if (current == Tab.HOME && storiesExpanded()) stories else slots.getValue(current)

    /** Feed spacer in CSS px: the tray height while there is a strip, else nothing. */
    private fun stripFor(slot: Slot): Int =
        if (slot.surface == Surface.FEED && loggedIn && trayDp > 0) trayDp else 0

    private fun stripPx(): Int = ((if (trayDp > 0) trayDp else DEFAULT_TRAY_DP) * density).roundToInt()

    private fun onTray(heightDp: Int) {
        if (heightDp == trayDp) return
        trayDp = heightDp
        prefs.edit().putInt(KEY_TRAY_DP, heightDp).apply()
        Log.i(DMGramApp.TAG, "Stories tray is ${heightDp}dp")
        val feed = slots.getValue(Tab.HOME)
        eval(feed.web, "setStrip(${stripFor(feed)})")
        layoutStrip()
    }

    /** Height, visibility and stacking of the strip; called on state changes, not per scroll frame. */
    private fun layoutStrip() {
        val web = stories.web ?: return
        val feed = slots.getValue(Tab.HOME)
        val expanded = storiesExpanded()
        val show = current == Tab.HOME && loggedIn && stories.loadError == null && !feed.fullscreenVideo &&
            (expanded || (trayDp > 0 && feed.route == RouteClass.HOME_FEED && feed.loadError == null))
        val params = web.layoutParams as? FrameLayout.LayoutParams ?: return
        val height = if (expanded) FrameLayout.LayoutParams.MATCH_PARENT else stripPx()
        if (params.height != height) {
            params.height = height
            web.layoutParams = params
        }
        val visibility = if (show) View.VISIBLE else View.INVISIBLE
        if (web.visibility != visibility) web.visibility = visibility
        if (show && container.indexOfChild(web) != container.childCount - 1) web.bringToFront()
        // Pull-to-refresh on the feed: the spinner comes out from under the strip.
        val below = if (show && !expanded) stripPx() else 0
        feed.swipe?.setProgressViewEndTarget(false, below + (SPINNER_GAP_DP * density).roundToInt())
        positionStrip()
    }

    /** Per scroll frame: the strip scrolls away with the feed and returns at the top, like the app. */
    private fun positionStrip() {
        val web = stories.web ?: return
        val offset = if (storiesExpanded() || createOpen) 0f else -min(feedY * density, stripPx().toFloat())
        if (web.translationY != offset) web.translationY = offset
    }

    /**
     * Touches on the stories tray. Taps and sideways swipes stay with the tray. A drag that is clearly vertical is
     * cancelled in the tray and replayed into the feed's pull-to-refresh container from its first point, so the feed
     * scrolls, flings and refreshes exactly as if the finger had started on a post.
     */
    private fun onStripTouch(web: WebView, event: MotionEvent): Boolean {
        val target = slots.getValue(Tab.HOME).swipe
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            resetStripTouch()
            if (!storiesExpanded() && !createOpen && target != null && target.visibility == View.VISIBLE) {
                stripDown = MotionEvent.obtain(event)
            }
            return false
        }
        val down = stripDown ?: return false
        if (target == null) {
            resetStripTouch()
            return false
        }
        val end = event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL
        if (stripHandoff) {
            forwardToFeed(web, target, event)
            if (end) resetStripTouch()
            return true
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                val dx = abs(event.x - down.x)
                val dy = abs(event.y - down.y)
                if (dx <= touchSlop && dy <= touchSlop) return false
                if (dy <= dx) {
                    // Sideways: the tray's own swipe. Stop watching this touch.
                    resetStripTouch()
                    return false
                }
                stripHandoff = true
                val cancel = MotionEvent.obtain(event)
                cancel.action = MotionEvent.ACTION_CANCEL
                web.onTouchEvent(cancel)
                cancel.recycle()
                forwardToFeed(web, target, down)
                forwardToFeed(web, target, event)
                return true
            }
            MotionEvent.ACTION_POINTER_DOWN -> resetStripTouch()
            else -> if (end) resetStripTouch()
        }
        return false
    }

    /** The event in the tray's coordinates, moved into the feed container's (the tray may be partly scrolled away). */
    private fun forwardToFeed(web: WebView, target: View, event: MotionEvent) {
        val copy = MotionEvent.obtain(event)
        copy.offsetLocation(
            web.left + web.translationX - target.left - target.translationX,
            web.top + web.translationY - target.top - target.translationY,
        )
        target.dispatchTouchEvent(copy)
        copy.recycle()
    }

    private fun resetStripTouch() {
        stripDown?.recycle()
        stripDown = null
        stripHandoff = false
    }

    /** A profile, post or thread tapped inside the strip opens in the feed below it. */
    private fun handoff(url: String) {
        closeStrip()
        val feed = slots.getValue(Tab.HOME)
        val web = feed.web ?: return
        val path = try {
            val uri = URI(url)
            (uri.rawPath ?: "/") + (uri.rawQuery?.let { "?$it" } ?: "")
        } catch (error: URISyntaxException) {
            Log.e(DMGramApp.TAG, "Bad URL for the feed handoff", error)
            return
        }
        if (current != Tab.HOME) select(Tab.HOME)
        eval(web, "navigate(${jsQuote(path)})")
    }

    /** Back to the tray: Instagram's own home link closes a story viewer without a reload. */
    private fun closeStrip() {
        if (stories.web == null || !storiesExpanded()) return
        eval(stories.web, "navigate(${jsQuote("/")})")
    }

    private fun visualChrome(): Chrome {
        if (current == Tab.HOME && storiesExpanded()) return Chrome(false, false, true, false)
        val slot = slots.getValue(current)
        if (!loggedIn) return Chrome(false, false, false, false)
        if (slot.fullscreenVideo || slot.reelLocked) return Chrome(false, false, true, false)
        val url = slot.url.ifEmpty { slot.tab.rootUrl(username).orEmpty() }
        var chrome = chromeFor(current, slot.route, isRoot(current, url))
        if (keyboardOpen) chrome = chrome.copy(showTabBar = false)
        return chrome
    }

    private fun create(tab: Tab, load: Boolean) = createSlot(slots.getValue(tab), load)

    private fun createSlot(slot: Slot, load: Boolean) {
        if (slot.web != null) return
        val tab = slot.tab
        val root = rootOfSlot(slot) ?: return
        val dark = isDark()
        val web = WebView(activity)
        web.setBackgroundColor(windowBackground(dark))
        // Native apps don't show a scroll thumb or an edge glow on their feeds.
        web.isVerticalScrollBarEnabled = false
        web.isHorizontalScrollBarEnabled = false
        web.overScrollMode = View.OVER_SCROLL_NEVER
        web.layoutParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT,
        )
        WebViewFactory.configure(web)
        if (slot.surface == Surface.FEED) {
            // The create menu lives in the strip, which only sees its own taps: a tap on the feed dismisses it too.
            web.setOnTouchListener { _, event ->
                if (event.actionMasked == MotionEvent.ACTION_DOWN && createOpen) closeCreate()
                false
            }
        }
        web.setDownloadListener { url, _, _, _, _ ->
            // Only https: a blob:/data: download would hand page content to whatever handles it.
            if (!url.startsWith("https://", ignoreCase = true)) return@setDownloadListener
            Log.i(DMGramApp.TAG, "Download opened in a Custom Tab")
            openExternal(url)
        }
        val chrome = DMGramChromeClient(
            host = container,
            files = media,
            onFullscreenChanged = { fullscreen ->
                slot.fullscreenVideo = fullscreen
                publish()
            },
            onProgress = { progress -> onProgress(slot, progress) },
            onTitle = { title -> onTitle(slot, title) },
        )
        web.webChromeClient = chrome
        web.webViewClient = DMGramWebViewClient(
            onRendererGone = { onRendererGone(web) },
            onOverrideUrl = { url -> onOverride(slot, url) },
            onPageFinished = { url -> onFinished(slot, url) },
            onPageStarted = {
                if (slot.loadError != null) {
                    slot.loadError = null
                    publish()
                }
            },
            onMainFrameError = { offline ->
                slot.loadError = if (offline) ErrorKind.OFFLINE else ErrorKind.LOAD
                if (slot === refreshSlot) endRefresh()
                publish()
            },
        )
        Bridge.attach(web) { event ->
            activity.runOnUiThread { onBridge(slot, event) }
        }
        val script = InjectBundle.install(activity, web, tab, slot.surface, stripFor(slot), rulesJson)
        if (slot.surface == Surface.STORIES) {
            // No pull-to-refresh of its own: it sits over the feed, which refreshes both.
            web.layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                stripPx(),
                Gravity.TOP,
            )
            web.visibility = View.INVISIBLE
            // The tray page can't scroll vertically, so a vertical drag starting on it would go nowhere.
            web.setOnTouchListener { _, event -> onStripTouch(web, event) }
            container.addView(web)
            slot.web = web
            slot.chrome = chrome
            slot.script = script
            slot.url = root
            slot.route = RouteClass.HOME_FEED
            layoutStrip()
            if (load) web.loadUrl(root)
            Log.i(DMGramApp.TAG, "Created HOME stories WebView")
            return
        }
        val swipe = SwipeRefreshLayout(activity)
        swipe.layoutParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT,
        )
        swipe.addView(web)
        styleSwipe(swipe, dark)
        swipe.setOnRefreshListener { onPull(slot) }
        swipe.setOnChildScrollUpCallback { _, _ -> !slot.atTop }
        container.addView(swipe)
        slot.web = web
        slot.swipe = swipe
        slot.chrome = chrome
        slot.script = script
        slot.url = root
        slot.route = when (tab) {
            Tab.HOME -> RouteClass.HOME_FEED
            Tab.DMS -> RouteClass.DIRECT_INBOX
            Tab.PROFILE -> RouteClass.PROFILE
        }
        reveal(current)
        if (load) web.loadUrl(root)
        Log.i(DMGramApp.TAG, "Created ${tab.name} WebView")
    }

    private fun rootOfSlot(slot: Slot): String? = when {
        slot.surface == Surface.STORIES -> STORIES_URL
        // Logged out, Instagram's home is a marketing page whose big button opens the official app.
        slot.surface == Surface.FEED && !loggedIn -> LOGIN_URL
        else -> slot.tab.rootUrl(username)
    }

    private fun destroy(tab: Tab) = destroySlot(slots.getValue(tab))

    private fun destroySlot(slot: Slot) {
        val web = slot.web ?: return
        try {
            slot.script?.remove()
        } catch (error: RuntimeException) {
            Log.e(DMGramApp.TAG, "Could not remove the document-start script", error)
        }
        slot.script = null
        slot.chrome?.exitFullscreen()
        slot.chrome = null
        val swipe = slot.swipe
        slot.web = null
        slot.swipe = null
        container.removeView(swipe ?: web)
        web.destroy()
        slot.ready = false
        slot.progress = 0
        slot.reelLocked = false
        slot.fullscreenVideo = false
        slot.loadError = null
        Log.i(DMGramApp.TAG, "Destroyed ${slot.tab.name} ${slot.surface.name} WebView")
    }

    private fun reveal(tab: Tab) {
        for (slot in slots.values) {
            val visible = slot.tab == tab && slot.swipe != null
            slot.swipe?.visibility = if (visible) View.VISIBLE else View.INVISIBLE
            if (visible) slot.swipe?.bringToFront()
        }
        layoutStrip()
    }

    private fun onBridge(slot: Slot, event: BridgeEvent) {
        if (slot.web == null) return
        // Per-frame while the feed scrolls: move the strip only, never recompose the frame.
        if (event is BridgeEvent.ScrollY) {
            if (slot.surface == Surface.FEED) {
                feedY = event.y
                // Like a popup menu: scrolling the feed dismisses it rather than dragging it along.
                if (createOpen) closeCreate()
                positionStrip()
            }
            return
        }
        when (event) {
            is BridgeEvent.Route -> onRoute(slot, event.url, event.index)
            is BridgeEvent.Navigate -> onNavigate(slot, event.url)
            is BridgeEvent.Blocked -> {
                Log.i(DMGramApp.TAG, "Blocked ${event.reason} ${event.url}")
                showBlocked()
            }
            is BridgeEvent.Unread -> {
                if (slot.tab == Tab.HOME && slot.surface != Surface.STORIES) homeUnread = event.count.coerceAtLeast(0)
            }
            is BridgeEvent.Activity -> if (slot.tab == Tab.HOME) activityDot = event.dot
            is BridgeEvent.Tray -> if (slot.surface == Surface.STORIES) onTray(event.height)
            is BridgeEvent.ScrollY -> Unit
            is BridgeEvent.Username -> onUsername(event.value)
            is BridgeEvent.Avatar -> {
                if (slot.tab == Tab.HOME) {
                    val bitmap = BitmapFactory.decodeByteArray(event.jpeg, 0, event.jpeg.size)
                    if (bitmap != null && bitmap.width in 1..256 && bitmap.height in 1..256) {
                        avatar = bitmap.asImageBitmap()
                    }
                }
            }
            is BridgeEvent.Theme -> {
                if (slot.tab == current) pageDark = event.dark
                slot.web?.setBackgroundColor(cssColor(event.background, event.dark))
                slot.swipe?.let { styleSwipe(it, event.dark) }
            }
            is BridgeEvent.Scroll -> slot.atTop = event.atTop
            BridgeEvent.Ready -> {
                slot.ready = true
                if (slot === refreshSlot) endRefresh()
                if (slot.surface != Surface.STORIES && slot.tab == current) onReady()
                if (slot.tab == Tab.HOME && slot.surface == Surface.FEED && !homeLoaded) {
                    // The first post is up: DMs can load now without competing with it.
                    main.removeCallbacks(preloadDms)
                    main.postDelayed(preloadDms, DM_PRELOAD_DELAY_MS)
                }
                if (slot.tab == Tab.DMS && homeDeferred) {
                    main.removeCallbacks(loadHome)
                    main.postDelayed(loadHome, HOME_AFTER_DM_MS)
                }
            }
            is BridgeEvent.Log -> Log.i(DMGramApp.TAG, "${event.level} ${event.msg}")
            BridgeEvent.CreateClosed -> if (slot.surface == Surface.STORIES && createOpen) {
                createOpen = false
                layoutStrip()
            }
            is BridgeEvent.ReelLock -> {
                slot.reelLocked = event.active
                Log.i(DMGramApp.TAG, "Reel lock ${slot.tab.name} active=${event.active}")
            }
        }
        publish()
    }

    private fun dismissReel(web: WebView, slot: Slot) {
        web.evaluateJavascript(
            "(window.__dmgram&&window.__dmgram.reelBackPoint&&window.__dmgram.reelBackPoint())||''",
        ) { raw ->
            if (tapAt(web, raw)) return@evaluateJavascript
            web.evaluateJavascript(
                "(window.__dmgram&&window.__dmgram.reelEscape&&window.__dmgram.reelEscape())||''",
                null,
            )
            web.postDelayed({
                if (!slot.reelLocked) return@postDelayed
                Log.i(DMGramApp.TAG, "Reel back fell through on ${slot.tab.name}")
                web.evaluateJavascript(
                    "(window.__dmgram&&window.__dmgram.forceUnlock&&window.__dmgram.forceUnlock())||''",
                    null,
                )
                slot.reelLocked = false
                publish()
                continueBack(slot)
            }, 300)
        }
    }

    private fun tapAt(web: WebView, raw: String?): Boolean {
        val text = raw?.trim()?.removeSurrounding("\"") ?: return false
        val parts = text.split(',')
        if (parts.size < 3) return false
        val cssX = parts[0].toFloatOrNull() ?: return false
        val cssY = parts[1].toFloatOrNull() ?: return false
        val inner = parts[2].toFloatOrNull() ?: return false
        if (inner <= 1f || web.width <= 0) return false
        val scale = web.width / inner
        val x = cssX * scale
        val y = cssY * scale
        val downTime = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, x, y, 0)
        web.dispatchTouchEvent(down)
        web.postDelayed({
            val up = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, x, y, 0)
            web.dispatchTouchEvent(up)
            down.recycle()
            up.recycle()
        }, 60)
        return true
    }

    private fun stepBack(web: WebView, slot: Slot): Boolean {
        val list = web.copyBackForwardList()
        Log.i(
            DMGramApp.TAG,
            "back ${slot.tab.name} canGoBack=${web.canGoBack()} list=${list.currentIndex}/${list.size} js=${slot.historyIndex} ${slot.url}",
        )
        if (slot.historyIndex > 0 && slot.historyIndex != slot.stuckIndex) {
            slot.stuckIndex = slot.historyIndex
            eval(web, "back()")
            return true
        }
        if (web.canGoBack()) {
            slot.stuckIndex = -1
            web.goBack()
            return true
        }
        slot.stuckIndex = -1
        return false
    }

    private fun onRoute(slot: Slot, url: String, index: Int) {
        slot.url = url
        if (index >= 0) slot.historyIndex = index
        val decision = decide(slot.tab, url, compiled, slot.surface)
        slot.route = decision.route
        if (slot.surface == Surface.STORIES && decision.route != RouteClass.HOME_FEED) createOpen = false
        if (slot.surface == Surface.FEED) {
            eval(slot.web, "setStrip(${stripFor(slot)})")
            val now = SystemClock.uptimeMillis()
            if (decision.route == RouteClass.HOME_FEED && !LoginState.isLoggedIn() &&
                now - followingRewriteAt > REWRITE_GAP_MS
            ) {
                // Logged out (first run, or after logging out): straight to the login form, not the marketing page.
                followingRewriteAt = now
                slot.web?.loadUrl(LOGIN_URL)
            } else if (decision.route == RouteClass.HOME_FEED && !url.contains(FOLLOWING_QUERY) && loggedIn &&
                now - followingRewriteAt > REWRITE_GAP_MS
            ) {
                // Instagram's own "home" (after login, a logo link) is the ranked feed with ads. Home is Following.
                // Rate-limited so a server redirect away from the Following variant can never become a reload loop.
                followingRewriteAt = now
                slot.web?.loadUrl(rootOf(Tab.HOME))
            }
        }
        if (BuildConfig.DEBUG) {
            Log.d(DMGramApp.TAG, "route ${slot.tab.name} ${decision.route} ${decision.action.name} $url")
        }
        when (val action = decision.action) {
            is NavAction.Block -> {
                if (!slot.rewinding) {
                    slot.rewinding = true
                    val web = slot.web
                    if (slot.surface == Surface.STORIES) {
                        closeStrip()
                    } else if (web == null || !stepBack(web, slot)) {
                        web?.loadUrl(rootOf(slot.tab))
                    }
                    showBlocked()
                }
            }
            is NavAction.Switch -> {
                if (!slot.rewinding) {
                    slot.rewinding = true
                    val web = slot.web
                    if (slot.surface == Surface.STORIES) {
                        closeStrip()
                    } else if (web == null || !stepBack(web, slot)) {
                        web?.loadUrl(rootOf(slot.tab))
                    }
                    if (current == slot.tab) select(action.tab)
                }
            }
            NavAction.Feed -> handoff(url)
            else -> slot.rewinding = false
        }
        refreshLogin()
    }

    private fun onNavigate(slot: Slot, url: String) {
        val decision = decide(slot.tab, url, compiled, slot.surface)
        when (val action = decision.action) {
            NavAction.Feed -> handoff(decision.url)
            is NavAction.Switch -> {
                if (slot.surface == Surface.STORIES) closeStrip()
                select(action.tab)
            }
            is NavAction.External -> openExternal(action.url)
            is NavAction.System -> openSystem(action.url)
            is NavAction.Block -> showBlocked()
            NavAction.Allow, NavAction.Ignore -> Unit
        }
    }

    private fun onOverride(slot: Slot, url: String): Boolean {
        val decision = decide(slot.tab, url, compiled, slot.surface)
        return when (val action = decision.action) {
            NavAction.Allow -> false
            NavAction.Feed -> {
                handoff(decision.url)
                true
            }
            is NavAction.Block -> {
                Log.i(DMGramApp.TAG, "Override blocked ${action.reason} $url")
                showBlocked()
                true
            }
            is NavAction.Switch -> {
                select(action.tab)
                true
            }
            is NavAction.External -> {
                openExternal(action.url)
                true
            }
            is NavAction.System -> {
                openSystem(action.url)
                true
            }
            NavAction.Ignore -> true
        }
    }

    private fun onFinished(slot: Slot, url: String) {
        slot.url = url
        slot.route = decide(slot.tab, url, compiled, slot.surface).route
        if (slot.surface == Surface.FEED) eval(slot.web, "setStrip(${stripFor(slot)})")
        refreshLogin()
        publish()
    }

    private fun onProgress(slot: Slot, progress: Int) {
        slot.progress = progress
        if (slot.tab == current) publish()
    }

    private fun onTitle(slot: Slot, title: String?) {
        if (slot.tab != Tab.DMS) return
        val count = title?.let { titlePattern.find(it)?.groupValues?.get(1)?.toIntOrNull() } ?: return
        titleUnread = count
        publish()
    }

    private fun onUsername(value: String) {
        if (!usernamePattern.matches(value)) return
        if (username == value && slots.getValue(Tab.PROFILE).web != null) return
        username = value
        prefs.edit().putString(KEY_USERNAME, value).apply()
        Log.i(DMGramApp.TAG, "Username is $value")
        if (current == Tab.PROFILE && slots.getValue(Tab.PROFILE).web == null) create(Tab.PROFILE, load = true)
    }

    private fun onPull(slot: Slot) {
        val chrome = visualChrome()
        if (slot.tab != current || !slot.atTop || !chrome.pullToRefresh) {
            slot.swipe?.isRefreshing = false
            return
        }
        startRefresh(slot)
        slot.ready = false
        slot.web?.reload()
        if (slot.surface == Surface.FEED) stories.web?.reload()
        publish()
    }

    private fun startRefresh(slot: Slot) {
        refreshing = true
        refreshSlot = slot
        main.removeCallbacks(refreshTimeout)
        main.postDelayed(refreshTimeout, REFRESH_MAX_MS)
    }

    private fun endRefresh() {
        main.removeCallbacks(refreshTimeout)
        refreshing = false
        refreshSlot = null
        for (slot in slots.values) slot.swipe?.isRefreshing = false
    }

    private fun onRendererGone(dead: WebView) {
        val slot = allSlots().firstOrNull { it.web === dead } ?: return
        Log.e(DMGramApp.TAG, "Recreating ${slot.tab.name} ${slot.surface.name} after renderer exit")
        val wasCurrent = slot.tab == current
        destroySlot(slot)
        if (slot.surface != Surface.STORIES || loggedIn) createSlot(slot, load = true)
        if (wasCurrent) reveal(slot.tab)
        publish()
    }

    private fun refreshLogin() {
        val now = LoginState.isLoggedIn()
        if (now == loggedIn) {
            if (now) maybePreloadDms()
            return
        }
        loggedIn = now
        if (now) {
            Log.i(DMGramApp.TAG, "Logged in")
            createSlot(stories, load = true)
            // Same as a signed-in launch: DMs wait for the first Following post.
            homeLoaded = false
            main.removeCallbacks(preloadDms)
            main.postDelayed(preloadDms, DM_PRELOAD_MAX_MS)
        } else {
            Log.i(DMGramApp.TAG, "Logged out")
            username = null
            homeUnread = null
            activityDot = false
            avatar = null
            prefs.edit().remove(KEY_USERNAME).apply()
            destroy(Tab.DMS)
            destroy(Tab.PROFILE)
            destroySlot(stories)
            eval(slots.getValue(Tab.HOME).web, "setStrip(0)")
            if (current != Tab.HOME) current = Tab.HOME
            reveal(Tab.HOME)
        }
    }

    private fun maybePreloadDms() {
        if (!foreground || !loggedIn || !homeLoaded) return
        if (slots.getValue(Tab.DMS).web != null) return
        create(Tab.DMS, load = true)
    }

    private fun showBlocked() {
        val now = SystemClock.uptimeMillis()
        if (now - blockedAt < BLOCK_GAP_MS) return
        blockedAt = now
        blockedVisible = true
        hideNotice?.let { main.removeCallbacks(it) }
        val hide = Runnable {
            blockedVisible = false
            publish()
        }
        hideNotice = hide
        main.postDelayed(hide, NOTICE_MS)
        publish()
    }

    private fun openExternal(url: String) {
        try {
            CustomTabsIntent.Builder().build().launchUrl(activity, Uri.parse(url))
        } catch (error: ActivityNotFoundException) {
            Log.e(DMGramApp.TAG, "No Custom Tab${if (BuildConfig.DEBUG) " for $url" else ""}", error)
            openSystem(url)
        }
    }

    private fun openSystem(url: String) {
        try {
            activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (error: ActivityNotFoundException) {
            Log.e(DMGramApp.TAG, "No handler${if (BuildConfig.DEBUG) " for $url" else ""}", error)
        }
    }

    private fun publish() {
        val chrome = visualChrome()
        for (slot in slots.values) {
            slot.swipe?.isEnabled = chrome.pullToRefresh && slot.tab == current && slot.atTop
            // Only the page being refreshed spins, so switching tabs mid-refresh doesn't carry the spinner along.
            slot.swipe?.isRefreshing = refreshing && slot === refreshSlot
        }
        layoutStrip()
        onChanged()
    }

    private fun isRoot(tab: Tab, url: String): Boolean {
        if (url.isEmpty()) return true
        val path = try {
            normalizePath(URI(url).path)
        } catch (error: URISyntaxException) {
            Log.e(DMGramApp.TAG, "Bad URL while checking the tab root", error)
            return false
        }
        val root = tab.rootPath(username)?.substringBefore('?') ?: return false
        return path.trimEnd('/') == root.trimEnd('/')
    }

    private fun stepsBackToRoot(web: WebView, tab: Tab): Int? {
        val list = web.copyBackForwardList()
        val index = list.currentIndex
        for (i in index - 1 downTo 0) {
            val entry = list.getItemAtIndex(i)?.url ?: continue
            if (isRoot(tab, entry)) return index - i
        }
        return null
    }

    private fun rootOf(tab: Tab): String = tab.rootUrl(username) ?: "https://www.instagram.com/"

    private fun eval(web: WebView?, call: String) {
        if (web == null) return
        try {
            web.evaluateJavascript("window.__dmgram && window.__dmgram.$call", null)
        } catch (error: RuntimeException) {
            Log.e(DMGramApp.TAG, "evaluateJavascript failed", error)
        }
    }

    private fun refreshRemote() {
        if (!foreground) return
        remoteJob?.cancel()
        val dismissed = prefs.getString(KEY_UPDATE_DISMISSED, null)
        updateInfo = if (updateChecker.url() == null) null else updateChecker.saved(BuildConfig.VERSION_NAME)
        updateDismissed = updateInfo?.version == dismissed
        checkingUpdate = updateChecker.url() != null && updateChecker.due() && updateInfo == null
        publish()
        remoteJob = jobs.launch {
            val bundled = rulesRepository.bundled()
            val bundledVersion = try {
                Rules.parse(bundled).version
            } catch (error: IllegalArgumentException) {
                Log.e(DMGramApp.TAG, "Bundled rules failed to parse", error)
                0
            }
            if (rulesRepository.url() == null) {
                Log.i(DMGramApp.TAG, "Rules fetch skipped: no GitHub repo")
                rulesRepository.discardCache()
            } else {
                val cached = rulesRepository.cached(bundledVersion, BuildConfig.VERSION_CODE)
                if (cached != null) applyIncoming(cached)
                if (foreground && rulesRepository.due()) {
                    val remote = rulesRepository.fetch(bundledVersion, BuildConfig.VERSION_CODE)
                    if (remote != null) applyIncoming(remote)
                }
            }
            if (!foreground) return@launch
            if (updateChecker.url() == null) {
                Log.i(DMGramApp.TAG, "Update check skipped: no GitHub repo")
                updateChecker.save(null)
                updateInfo = null
                updateDismissed = false
                checkingUpdate = false
                publish()
                return@launch
            }
            if (!updateChecker.due()) {
                checkingUpdate = false
                publish()
                return@launch
            }
            val info = updateChecker.fetch(BuildConfig.VERSION_NAME)
            if (!foreground) return@launch
            updateChecker.save(info)
            updateInfo = info
            updateDismissed = info != null && info.version == prefs.getString(KEY_UPDATE_DISMISSED, null)
            checkingUpdate = false
            if (info != null) Log.i(DMGramApp.TAG, "Update available ${info.version}")
            publish()
        }
    }

    private fun applyIncoming(json: String) {
        val version = try {
            Rules.parse(json).version
        } catch (error: IllegalArgumentException) {
            Log.e(DMGramApp.TAG, "Remote rules failed to parse", error)
            return
        }
        rulesVersion = version
        if (json == rulesJson) return
        Log.i(DMGramApp.TAG, "Applying rules version $version")
        applyRules(json)
        publish()
    }

    private fun webViewVersion(): String = try {
        WebViewCompat.getCurrentWebViewPackage(activity)?.versionName ?: "unknown"
    } catch (error: RuntimeException) {
        Log.e(DMGramApp.TAG, "WebView version unavailable", error)
        "unknown"
    }

    private fun cssColor(value: String, dark: Boolean): Int {
        val rgb = Regex("""rgba?\(\s*(\d+)\s*,\s*(\d+)\s*,\s*(\d+)""").find(value)
        if (rgb != null) {
            return android.graphics.Color.rgb(
                rgb.groupValues[1].toInt().coerceIn(0, 255),
                rgb.groupValues[2].toInt().coerceIn(0, 255),
                rgb.groupValues[3].toInt().coerceIn(0, 255),
            )
        }
        return try {
            android.graphics.Color.parseColor(value)
        } catch (error: IllegalArgumentException) {
            windowBackground(dark)
        }
    }

    private fun isDark(): Boolean {
        val mode = activity.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK
        return mode == android.content.res.Configuration.UI_MODE_NIGHT_YES
    }

    private class Slot(val tab: Tab, val surface: Surface) {
        var web: WebView? = null
        var swipe: SwipeRefreshLayout? = null
        var chrome: DMGramChromeClient? = null
        var script: ScriptHandler? = null
        var url: String = ""
        var route: RouteClass = RouteClass.UNKNOWN
        var historyIndex: Int = 0
        var stuckIndex: Int = -1
        var progress: Int = 0
        var ready: Boolean = false
        var atTop: Boolean = true
        var reelLocked: Boolean = false
        var fullscreenVideo: Boolean = false
        var rewinding: Boolean = false
        var loadError: ErrorKind? = null
    }

    companion object {
        private const val PREFS = "dmgram"
        private const val KEY_USERNAME = "username"
        private const val KEY_UPDATE_DISMISSED = "update.dismissed"
        private const val KEY_TRAY_DP = "home.trayDp"
        private const val KEY_CREATE = "home.createButton"
        private const val CREATE_MENU_RIGHT_DP = 100
        private const val STORIES_URL = "https://www.instagram.com/"
        private const val FOLLOWING_QUERY = "variant=following"
        private const val LOGIN_URL = "https://www.instagram.com/accounts/login/"

        /** Strip height before the tray was ever measured: Instagram's tray at the default font scale. */
        private const val DEFAULT_TRAY_DP = 124
        private const val SPINNER_GAP_DP = 64
        private const val REWRITE_GAP_MS = 5_000L
        private const val NOTICE_MS = 2_000L
        private const val BLOCK_GAP_MS = 3_000L

        /** DMs start loading this long after Home's first post is on screen. */
        private const val DM_PRELOAD_DELAY_MS = 1_500L

        /** ...or this long after launch if Home never reports a post (an empty Following feed). */
        private const val DM_PRELOAD_MAX_MS = 8_000L

        /** Cold DM link: Home loads this long after the thread is usable, or after HOME_DEFER_MAX_MS. */
        private const val HOME_AFTER_DM_MS = 1_000L
        private const val HOME_DEFER_MAX_MS = 5_000L

        /** A refresh spinner never outlives this, even if the page never reports ready. */
        private const val REFRESH_MAX_MS = 10_000L
    }
}
