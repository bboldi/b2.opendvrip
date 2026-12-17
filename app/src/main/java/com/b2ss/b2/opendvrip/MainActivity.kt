package com.b2ss.b2.opendvrip

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.content.ClipData
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.text.method.PasswordTransformationMethod
import android.view.accessibility.AccessibilityManager
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.*
import com.google.gson.JsonElement
import com.google.gson.JsonPrimitive
import com.b2ss.b2.opendvrip.protocol.AuthenticationException
import java.time.LocalDateTime
import java.time.LocalDate
import java.time.Duration
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.Future

/** Platform-only UI; all recorder, key-store, and media-library work runs off the UI thread. */
class MainActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newFixedThreadPool(4)
    private lateinit var root: LinearLayout
    private lateinit var content: FrameLayout
    private var profile: RecorderProfile? = null
    private var cameraCount = 8
    private var tab = 0
    private var generation = 0
    private var resumed = false
    private var selectedCamera: Int? = null
    private var selectedRecording: Recording? = null
    private var searchChannel = 0
    private var searchFrom = LocalDate.now().atStartOfDay().format(TIME)
    private var searchTo = LocalDate.now().plusDays(1).atStartOfDay().format(TIME)
    private var searchState = RecordingSearch()
    private var searchApi: RecorderApi? = null
    private var searchTask: Future<*>? = null
    private var searchList: ListView? = null
    private var searchListPosition = 0
    private var searchListTop = 0
    private var customRange = false
    private var uiReady = false
    private var liveBanner: LinearLayout? = null
    private val cameraStates = mutableMapOf<Int, String>()
    private var connected = false
    private var connecting = false
    private var connectionForm = false
    private var manualDisconnect = false
    private var authRejected = false
    private var connectionMessage = "Connecting…"
    private var connectionRevision = 0
    private var connectionApi: RecorderApi? = null
    private var connectionFailures = 0
    private var retryConnection: Runnable? = null
    private var hideControls: Runnable? = null
    private var activeDialog: AlertDialog? = null
    private val maskSecrets = mutableListOf<() -> Unit>()
    private var selectedMedia: ExportedVideo? = null
    private var localVideo: VideoView? = null
    private var localPosition = 0
    private var localPlaying = true
    private var localPicture: android.graphics.Bitmap? = null
    private var searchPictures = false
    private var savedPictures = false
    private var settingsKind: SettingsKind? = null
    private val motionLayouts by lazy { getSharedPreferences("motion_layouts", MODE_PRIVATE) }
    private var settingsChannel = 0
    private var settingsDirty = false
    private var savingSettings = false
    private val videos = mutableListOf<VideoBinding>()
    private val resetAudioControls = mutableListOf<() -> Unit>()
    private var talk: RecorderTalk? = null
    private var pendingExport: (() -> Unit)? = null
    private var poll: Runnable? = null
    private val dark get() = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    private val backgroundColor get() = Color.parseColor(if (dark) "#101817" else "#F0F5F3")
    private val surface get() = Color.parseColor(if (dark) "#1C2926" else "#FFFFFF")
    private val textColor get() = Color.parseColor(if (dark) "#E5EFEB" else "#152C25")
    private val muted get() = Color.parseColor(if (dark) "#A9BDB5" else "#50685F")
    private val accent get() = Color.parseColor(if (dark) "#83DBC1" else "#006B50")
    private val danger get() = Color.parseColor(if (dark) "#FFB4AB" else "#A62727")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        manualDisconnect = savedInstanceState?.getBoolean("manualDisconnect") ?: false
        authRejected = savedInstanceState?.getBoolean("authRejected") ?: false
        (lastNonConfigurationInstance as? ScreenMemory)?.let {
            searchState = it.search; selectedRecording = it.recording; selectedMedia = it.media
            searchListPosition = it.listPosition; searchListTop = it.listTop
        }
        savedInstanceState?.let {
            tab = it.getInt("tab", 0).coerceIn(0, 3)
            selectedCamera = it.getInt("camera", -1).takeIf { value -> value >= 0 }
            searchChannel = it.getInt("searchChannel", 0).coerceIn(0, 63)
            searchFrom = it.getString("from") ?: searchFrom
            searchTo = it.getString("to") ?: searchTo
            searchPictures = it.getBoolean("pictures")
            savedPictures = it.getBoolean("savedPictures")
            customRange = it.getBoolean("customRange")
            localPosition = it.getInt("localPosition")
            localPlaying = it.getBoolean("localPlaying", true)
            settingsKind = SettingsKind.entries.getOrNull(it.getInt("setting", -1))
            settingsChannel = it.getInt("settingsChannel", 0).coerceIn(0, 63)
        }
        window.statusBarColor = backgroundColor
        window.navigationBarColor = backgroundColor
        root = column().apply { setBackgroundColor(backgroundColor) }
        root.setOnApplyWindowInsetsListener { view, insets ->
            if (Build.VERSION.SDK_INT >= 30) {
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime())
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            } else {
                @Suppress("DEPRECATION")
                view.setPadding(insets.systemWindowInsetLeft, insets.systemWindowInsetTop,
                    insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
            }
            insets
        }
        setContentView(root)
        if (Build.VERSION.SDK_INT >= 33) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT) { navigateBack() }
        }
        content = FrameLayout(this)
        root.addView(content, LinearLayout.LayoutParams(-1, -1))
        content.addView(label("Loading saved connection…", 18).apply { setPadding(dp(24), dp(24), dp(24), 0) })
        work({ ProfileStore(this).load() }, { saved ->
            uiReady = true
            profile = saved
            if (saved != null) {
                connectionMessage = if (manualDisconnect) "Disconnected" else if (authRejected) "Check your saved login" else "Connecting…"
                showDashboard()
                if (resumed && !manualDisconnect && !authRejected) beginConnection()
            } else showConnection(null)
        }, { showConnection(null, it) })
    }

    override fun onSaveInstanceState(outState: Bundle) {
        // Credentials are reloaded from the encrypted store, never put in an Activity bundle.
        outState.putBoolean("manualDisconnect", manualDisconnect)
        outState.putBoolean("authRejected", authRejected)
        outState.putBoolean("customRange", customRange)
        outState.putInt("localPosition", localVideo?.currentPosition ?: localPosition)
        outState.putBoolean("localPlaying", localVideo?.isPlaying ?: localPlaying)
        outState.putInt("tab", tab); outState.putInt("camera", selectedCamera ?: -1)
        outState.putInt("searchChannel", searchChannel); outState.putString("from", searchFrom); outState.putString("to", searchTo)
        outState.putBoolean("pictures", searchPictures); outState.putInt("setting", settingsKind?.ordinal ?: -1)
        outState.putBoolean("savedPictures", savedPictures)
        outState.putInt("settingsChannel", settingsChannel)
        super.onSaveInstanceState(outState)
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        if (!connectionForm && profile != null && !connected && !manualDisconnect && !authRejected) beginConnection()
        else if (connected) videos.forEach { bindVideo(it) }
        if (uiReady && !connectionForm && (tab == 2 || tab == 1 && connected)) showTab()
    }

    override fun onPause() {
        resumed = false
        maskSecrets.forEach { it() }
        cancelConnection()
        cancelSearch()
        videos.forEach { it.view.setAudioEnabled(false); it.view.stop() }
        localVideo?.let { localPosition = it.currentPosition; localPlaying = it.isPlaying; it.pause() }
        resetAudioControls.forEach { it() }
        stopTalk()
        poll?.let(main::removeCallbacks)
        hideControls?.let(main::removeCallbacks)
        super.onPause()
    }

    @Deprecated("Activity non-configuration state")
    override fun onRetainNonConfigurationInstance(): Any {
        rememberSearchPosition()
        return ScreenMemory(searchState, selectedRecording, selectedMedia, searchListPosition, searchListTop)
    }

    private data class ScreenMemory(val search: RecordingSearch, val recording: Recording?, val media: ExportedVideo?,
        val listPosition: Int, val listTop: Int)

    override fun onDestroy() {
        clearScreen()
        main.removeCallbacksAndMessages(null)
        io.shutdown() // Let the talk worker send Stop after close(); callbacks are generation-guarded.
        super.onDestroy()
    }

    @Deprecated("Platform back compatibility")
    override fun onBackPressed() = navigateBack()

    private fun navigateBack() {
        if (connectionForm && profile != null) {
            connectionForm = false; selectedCamera = null; selectedRecording = null; tab = 0
            showDashboard(); beginConnection()
        } else if (selectedCamera != null || selectedRecording != null || selectedMedia != null) {
            selectedCamera = null; selectedRecording = null; selectedMedia = null; localPosition = 0; showDashboard()
        } else if (!connectionForm && tab == 3 && settingsKind != null) {
            afterEdits { settingsKind = null; showTab() }
        } else if (!connectionForm && tab != 0) {
            tab = 0; showDashboard()
        } else if (Build.VERSION.SDK_INT >= 31 && isTaskRoot) moveTaskToBack(true)
        else finish()
    }

    private fun clearScreen() {
        generation++
        liveBanner = null; cameraStates.clear()
        rememberSearchPosition(); searchList = null
        cancelSearch()
        maskSecrets.forEach { it() }; maskSecrets.clear()
        activeDialog?.dismiss(); activeDialog = null
        hideControls?.let(main::removeCallbacks); hideControls = null
        localVideo?.stopPlayback(); localVideo = null
        localPicture?.recycle(); localPicture = null
        poll?.let(main::removeCallbacks); poll = null
        stopTalk()
        videos.forEach { it.view.stop() }
        videos.clear()
        resetAudioControls.clear()
    }

    private fun showConnection(saved: RecorderProfile? = profile, message: String? = null) {
        clearScreen()
        cancelConnection()
        uiReady = true; connectionForm = true; connected = false
        profile = saved
        root.removeAllViews()
        val page = scrollPage()
        root.addView(page.first, LinearLayout.LayoutParams(-1, -1))
        val form = page.second
        val brand = row().apply { setPadding(0, dp(16), 0, dp(6)) }
        brand.addView(ImageView(this).apply { setImageResource(R.drawable.ic_recorder) }, LinearLayout.LayoutParams(dp(40), dp(40)))
        brand.addView(label(getString(R.string.app_name), 25, true).apply { setPadding(dp(10), 0, 0, 0) })
        form.addView(brand)
        form.addView(label("Connect to your recorder over Wi-Fi or VPN. Your login is encrypted on this phone.", 15))
        val details = panel(form)
        val host = field(details, "Recorder address", saved?.host ?: "").apply { hint = "IP address or hostname" }
        val port = field(details, "Port", (saved?.port ?: 34567).toString(), InputType.TYPE_CLASS_NUMBER)
        val user = field(details, "Username", saved?.username ?: "admin")
        val password = field(details, "Password", saved?.password ?: "", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        val status = label(message.orEmpty(), 14).apply { if (message != null) setTextColor(danger) else visibility = View.GONE }
        form.addView(status)
        val connect = button("Connect", true) {}
        connect.setOnClickListener {
            status.visibility = View.VISIBLE
            val portNumber = port.text.toString().toIntOrNull()
            if (host.text.isBlank() || user.text.isBlank() || portNumber == null || portNumber !in 1..65535) {
                status.text = "Enter an address, username, and port from 1 to 65535."; status.setTextColor(danger)
                return@setOnClickListener
            }
            val candidate = RecorderProfile(host.text.toString().trim(), portNumber, user.text.toString(), password.text.toString())
            connect.isEnabled = false; status.text = "Connecting…"; status.setTextColor(muted)
            work({
                val info = RecorderApi(candidate).connect()
                ProfileStore(this).save(candidate)
                info
            }, { info ->
                motionLayouts.edit().clear().apply()
                profile = candidate; connected = true; connectionForm = false; manualDisconnect = false; authRejected = false; connectionFailures = 0; cameraCount = info.channelCount.coerceIn(1, 64)
                selectedCamera = null; selectedRecording = null; tab = 0; settingsKind = null; searchState = RecordingSearch()
                showDashboard()
            }, { error -> connect.isEnabled = true; status.text = error.replace(candidate.password.takeIf { it.isNotEmpty() } ?: "\u0000", "[redacted]"); status.setTextColor(danger) })
        }
        form.addView(connect)
        form.addView(button("Saved on this phone") {
            tab = 2; connectionForm = false
            if (profile == null) connectionMessage = "Add a recorder connection for live video."
            showDashboard()
        })
        if (saved != null) form.addView(button("Forget saved login") {
            AlertDialog.Builder(this).setTitle("Forget this login?")
                .setMessage("Remove the saved recorder credentials from this phone. Recordings and exports are kept.")
                .setNegativeButton("Keep", null).setPositiveButton("Forget") { _, _ ->
                    work({ ProfileStore(this).forget() }, { profile = null; searchState = RecordingSearch(); showConnection(null) }, { status.text = it })
                }.show()
        })
    }

    private fun cancelConnection() {
        retryConnection?.let(main::removeCallbacks); retryConnection = null
        connectionRevision++; connectionApi?.cancel(); connectionApi = null; connecting = false
    }

    private fun beginConnection() {
        val saved = profile ?: return
        if (!resumed || connectionForm || connecting || manualDisconnect || authRejected) return
        cancelConnection()
        val token = connectionRevision
        val api = RecorderApi(saved); connectionApi = api; connecting = true; connected = false
        connectionMessage = if (connectionFailures == 0) "Connecting to recorder…" else "Reconnecting to recorder…"
        if (tab == 0 && selectedCamera == null) showTab()
        io.execute {
            val result = runCatching { api.connect() }
            main.post {
                if (token != connectionRevision || isDestroyed || isFinishing) return@post
                connectionApi = null; connecting = false
                result.fold({ info ->
                    connected = true; connectionFailures = 0; cameraCount = info.channelCount.coerceIn(1, 64)
                    searchChannel = searchChannel.coerceAtMost(cameraCount - 1)
                    selectedCamera = selectedCamera?.takeIf { it < cameraCount }
                    if (tab != 2) showDashboard()
                }, { error ->
                    connected = false; authRejected = error is AuthenticationException
                    connectionMessage = errorMessage(error)
                    connectionFailures++
                    if (tab != 2) showDashboard()
                    if (!authRejected && resumed && !manualDisconnect && !connectionForm) {
                        retryConnection = Runnable { beginConnection() }.also {
                            main.postDelayed(it, minOf(30_000L, 2_000L shl minOf(connectionFailures - 1, 4)))
                        }
                    }
                })
            }
        }
    }

    private fun connectionActions(parent: LinearLayout) {
        parent.addView(label(connectionMessage, 14).apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE })
        val actions = row()
        actions.addView(button(if (connecting) "Connecting…" else "Retry") {
            manualDisconnect = false; authRejected = false; beginConnection()
        }.apply { isEnabled = !connecting && profile != null }, weighted())
        actions.addView(button("Edit connection") { editConnection() }, weighted())
        parent.addView(actions)
    }

    private fun editConnection() {
        if (ExportService.state.running) toast("Finish or cancel the active export before changing the login.")
        else showConnection()
    }

    private fun showDashboard() {
        clearScreen()
        connectionForm = false
        root.removeAllViews()
        val enlarged = selectedCamera != null || selectedRecording != null || selectedMedia != null
        if (!enlarged) {
            val header = row().apply { setPadding(dp(12), dp(2), dp(8), dp(2)) }
            header.addView(label(listOf("Live cameras", "Recordings", "Saved", "Recorder setup")[tab], 22, true), LinearLayout.LayoutParams(0, -2, 1f))
            header.addView(button("Menu") { showMenu() }, LinearLayout.LayoutParams(-2, dp(48)))
            root.addView(header)
        }
        content = FrameLayout(this)
        root.addView(content, LinearLayout.LayoutParams(-1, 0, 1f))
        if (!enlarged) {
            val navigation = row().apply { setBackgroundColor(surface); setPadding(dp(6), dp(5), dp(6), dp(5)) }
            listOf("Live", "Recordings", "Saved").forEachIndexed { index, name ->
                navigation.addView(button(name, tab == index) {
                    if (tab != index) afterEdits {
                        tab = index; settingsKind = null; localPosition = 0
                        showDashboard()
                    }
                }.apply {
                    isSelected = tab == index
                    setPadding(dp(2), dp(6), dp(2), dp(6))
                    setCompoundDrawablesRelativeWithIntrinsicBounds(0, listOf(R.drawable.live, R.drawable.recordings, R.drawable.saved)[index], 0, 0)
                    compoundDrawableTintList = textColors
                    compoundDrawablePadding = dp(3)
                }, weighted())
            }
            root.addView(navigation)
        }
        showTab()
    }

    private fun showMenu() {
        val items = arrayOf("Connection", "Recorder setup", if (manualDisconnect) "Reconnect" else "Disconnect")
        AlertDialog.Builder(this).setTitle("Recorder").setItems(items) { _, index ->
            when (index) {
                0 -> afterEdits { editConnection() }
                1 -> afterEdits { tab = 3; settingsKind = null; showDashboard() }
                2 -> afterEdits {
                    if (manualDisconnect) { manualDisconnect = false; authRejected = false; beginConnection() }
                    else {
                        cancelConnection(); manualDisconnect = true; connected = false
                        connectionMessage = "Disconnected"; selectedCamera = null; selectedRecording = null
                        showDashboard()
                    }
                }
            }
        }.show()
    }

    private fun showTab() {
        clearScreen(); content.removeAllViews()
        if (tab != 0 && tab != 2 && !connected) {
            val page = column().apply { setPadding(dp(16), dp(16), dp(16), dp(16)) }
            connectionActions(page); content.addView(page); return
        }
        when (tab) { 0 -> showLive(); 1 -> showRecordings(); 2 -> showSaved(); 3 -> showSettings() }
    }

    private fun showLive() {
        val selected = selectedCamera
        if (selected != null && connected) { showSingleVideo(selected, null); return }
        val page = column().apply { setPadding(dp(4), 0, dp(4), dp(4)) }
        if (!connected) connectionActions(page)
        else {
            liveBanner = column().apply { visibility = View.GONE }
            page.addView(liveBanner)
        }
        val grid = GridLayout(this)
        val columns = if (resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE) 4 else 2
        grid.columnCount = columns; grid.rowCount = (cameraCount + columns - 1) / columns
        for (channel in 0 until cameraCount) {
            val card = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
            val status = label("", 14).apply {
                gravity = Gravity.CENTER; setPadding(0, 0, 0, 0)
                background = rounded(0xC0000000.toInt())
            }
            updateVideoStatus(status, channel, if (connected || connecting) "Connecting…" else "Unavailable")
            if (connected) {
                val picture = video(channel, false, null, status)
                card.addView(picture, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
                picture.addOnLayoutChangeListener { view, _, _, _, _, _, _, _, _ ->
                    (status.layoutParams as? FrameLayout.LayoutParams)?.let { params ->
                        val left = view.left + dp(4); val top = view.top + dp(4)
                        if (params.leftMargin != left || params.topMargin != top) {
                            params.leftMargin = left; params.topMargin = top; status.layoutParams = params
                        }
                    }
                }
            }
            card.addView(label("${channel + 1}", 13, true).apply {
                setTextColor(Color.WHITE); gravity = Gravity.CENTER
                background = rounded(0xB0000000.toInt())
                setPadding(0, 0, 0, 0)
            }, FrameLayout.LayoutParams(dp(28), dp(28), Gravity.TOP or Gravity.END).apply { setMargins(0, dp(4), dp(4), 0) })
            card.addView(status, FrameLayout.LayoutParams(dp(28), dp(28), Gravity.TOP or Gravity.START).apply { setMargins(dp(4), dp(4), 0, 0) })
            card.isFocusable = true
            card.contentDescription = "Camera ${channel + 1}. Tap to enlarge and view connection details."
            card.setOnClickListener {
                if (connected) { selectedCamera = channel; showDashboard() }
                else toast(connectionMessage)
            }
            grid.addView(card, GridLayout.LayoutParams(GridLayout.spec(channel / columns, 1f), GridLayout.spec(channel % columns, 1f)).apply {
                width = 0; height = 0; setMargins(dp(2), dp(2), dp(2), dp(2))
            })
        }
        page.addView(grid, LinearLayout.LayoutParams(-1, 0, 1f))
        content.addView(page, FrameLayout.LayoutParams(-1, -1))
    }

    private fun updateVideoStatus(status: TextView, channel: Int, message: String) {
        val safe = profile?.password?.takeIf { it.isNotEmpty() }?.let { message.replace(it, "[redacted]") } ?: message
        if (status.tag == "detail") { status.text = safe; return }
        cameraStates[channel] = safe
        liveBanner?.let { banner ->
            val allUnavailable = cameraStates.size == cameraCount && cameraStates.values.all {
                it != "Live" && !it.startsWith("Connecting")
            }
            if (allUnavailable && banner.visibility != View.VISIBLE) {
                banner.removeAllViews()
                banner.addView(label("Camera pictures are unavailable. Check the recorder or your Wi-Fi/VPN.", 13))
                val actions = row()
                actions.addView(button("Retry") { beginConnection() }, weighted())
                actions.addView(button("Edit connection") { editConnection() }, weighted())
                banner.addView(actions); banner.visibility = View.VISIBLE
            } else if (cameraStates.values.any { it == "Live" }) banner.visibility = View.GONE
        }
        val live = safe == "Live"
        val waiting = safe.startsWith("Connecting") || safe.startsWith("Reconnecting")
        status.text = if (live) "●" else if (waiting) "◌" else "!"
        status.setTextColor(if (live) Color.rgb(79, 220, 150) else if (waiting) Color.rgb(255, 205, 80) else Color.rgb(255, 110, 110))
        status.contentDescription = "Camera ${channel + 1}: $safe"
        (status.parent as? View)?.contentDescription = "Camera ${channel + 1}: $safe. Tap to enlarge."
    }

    private fun bindVideo(binding: VideoBinding) {
        binding.view.bind(binding.target) { updateVideoStatus(binding.status, binding.target.channel, it) }
    }

    private fun showSingleVideo(channel: Int, recording: Recording?) {
        val picture = recording?.isPicture == true
        val page = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        val status = label("Connecting…", 12).apply { tag = "detail"; setTextColor(Color.WHITE) }
        val player = video(channel, true, recording, status)
        page.addView(player, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
        val zoom = button("1×") {}
        val top = column().apply { setPadding(dp(12), dp(4), dp(12), dp(4)); setBackgroundColor(0xCD101817.toInt()) }
        val heading = row()
        heading.addView(button(if (recording == null) "‹ All cameras" else "‹ Results") { navigateBack() }, LinearLayout.LayoutParams(-2, dp(48)))
        heading.addView(label("Camera ${channel + 1}", 18, true).apply { setTextColor(Color.WHITE) }, LinearLayout.LayoutParams(0, -2, 1f))
        heading.addView(zoom, LinearLayout.LayoutParams(dp(68), dp(48)))
        top.addView(heading); top.addView(status)
        val bottom = column().apply { setPadding(dp(12), dp(4), dp(12), dp(8)); setBackgroundColor(0xCD101817.toInt()) }
        val controls = column().apply { setPadding(dp(12), dp(4), dp(12), dp(12)) }
        val audio = button("Listen") {}
        var listening = false
        resetAudioControls.add { listening = false; audio.text = "Listen" }
        audio.setOnClickListener {
            if (talk != null) { toast("Stop talking before enabling camera audio."); return@setOnClickListener }
            listening = !listening; player.setAudioEnabled(listening)
            audio.text = if (listening) "Mute" else "Listen"
        }
        val actions = row()
        if (!picture) actions.addView(audio, weighted())
        actions.addView(button(if (picture) "Save picture" else "Snapshot") {
            val token = generation
            player.snapshot { result -> if (token == generation) result.fold({ toast("Picture saved") }, { toast(errorMessage(it)) }) }
        }, weighted())
        bottom.addView(actions)
        if (recording != null && !picture) {
            val position = label("${recording.start.format(TIME)} · recorder time", 12).apply { setTextColor(Color.WHITE) }
            bottom.addView(position)
            val seek = SeekBar(this).apply { max = 1000; contentDescription = "Recording position"; minimumHeight = dp(48) }
            var dragging = false
            val duration = Duration.between(recording.start, recording.end).seconds.coerceAtLeast(1)
            seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onStartTrackingTouch(bar: SeekBar) { dragging = true; hideControls?.let(main::removeCallbacks) }
                override fun onProgressChanged(bar: SeekBar, value: Int, user: Boolean) {
                    if (user) position.text = "${recording.start.plusSeconds(duration * value / 1000).format(TIME)} · recorder time"
                }
                override fun onStopTrackingTouch(bar: SeekBar) {
                    dragging = false
                    player.seekPlayback(recording.start.plusSeconds((duration * bar.progress / 1000).coerceAtMost(duration - 1)))
                    hideControls?.let { main.postDelayed(it, 5000) }
                }
            })
            bottom.addView(seek)
            val playback = row()
            val pause = button("Pause") {}
            pause.setOnClickListener { player.pausePlayback(!player.isPlaybackPaused) }
            playback.addView(pause, weighted())
            playback.addView(button("Save clip", true) { showClip(channel, recording.start, recording.end) }, weighted())
            bottom.addView(playback)
            val token = generation
            poll = object : Runnable {
                override fun run() {
                    if (token != generation || !resumed) return
                    pause.text = if (player.isPlaybackPaused) "Play" else "Pause"
                    if (!dragging) player.playbackPosition?.let {
                        position.text = "${it.format(TIME)} · recorder time"
                        seek.progress = (Duration.between(recording.start, it).seconds * 1000 / duration).toInt().coerceIn(0, 1000)
                    }
                    main.postDelayed(this, 1000)
                }
            }.also { main.post(it) }
        } else if (recording == null) {
            controls.addView(label("Camera controls", 17, true))
            val quality = row()
            quality.addView(button("Full quality") { rebind(player, VideoTarget(requireNotNull(profile), channel, true), status) }, weighted())
            quality.addView(button("Lower bandwidth") { rebind(player, VideoTarget(requireNotNull(profile), channel, false), status) }, weighted())
            controls.addView(quality)
            val talkButton = button("Talk to recorder speaker") {}
            talkButton.setOnClickListener {
                if (talk != null) { stopTalk(); talkButton.text = "Stopping talk…"; status.text = "Closing recorder speaker…" }
                else {
                    val token = generation
                    val begin = {
                        if (token == generation && resumed) {
                            listening = false; audio.text = "Listen"; player.setAudioEnabled(false)
                            val session = RecorderTalk(this, requireNotNull(profile)); talk = session
                            talkButton.text = "Stop talking"; status.text = "Connecting recorder speaker…"
                            io.execute {
                                try { session.run(onReady = { main.post { if (talk === session) status.text = "Microphone on · tap Stop talking to finish" } }) }
                                catch (error: Exception) { main.post { if (talk === session) status.text = errorMessage(error) } }
                                finally { session.close(); main.post { if (talk === session) { talk = null; talkButton.text = "Talk to recorder speaker" } } }
                            }
                        }
                    }
                    if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) begin()
                    else requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), AUDIO_PERMISSION)
                }
            }
            controls.addView(talkButton)
            controls.addView(button("Record live video") {
                if (ExportService.state.running) toast("An export or live recording is already running. Open Saved to finish or cancel it.")
                else {
                    val recorder = requireNotNull(profile)
                    val start = {
                        try { ExportService.startLive(this, channel, recorder); toast("Live recording requested. Saved shows its progress and controls.") }
                        catch (error: Exception) { toast(errorMessage(error)) }
                    }
                    if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                        pendingExport = start; requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), NOTIFICATION_PERMISSION)
                    } else start()
                }
            })
            controls.addView(button("Finish live recording") {
                if (ExportService.state.running && ExportService.state.live) ExportService.finishLive(this)
                else toast("No live recording is running.")
            })
            controls.addView(label("PTZ · each tap makes a short movement; requires a compatible camera.", 12))
            PtzCommand.entries.chunked(3).forEach { commands ->
                val line = row()
                commands.forEach { command -> line.addView(button(command.title) {
                    status.text = "Sending ${command.title.lowercase()}…"
                    val api = RecorderApi(requireNotNull(profile))
                    work({ api.ptzPulse(channel, command) },
                        { status.text = "Movement request sent; check the camera picture." }, { status.text = it })
                }.apply { textSize = 12f }, weighted()) }
                controls.addView(line)
            }
            actions.addView(button("More") {
                (controls.parent as? ViewGroup)?.removeView(controls)
                val scroll = ScrollView(this).apply { addView(controls) }
                activeDialog = AlertDialog.Builder(this).setTitle("Camera ${channel + 1} controls")
                    .setView(scroll).setNegativeButton("Close", null).show().also {
                        it.window?.setLayout(-1, (resources.displayMetrics.heightPixels * 0.7).toInt())
                    }
            }, weighted())
        }
        if (picture) bottom.addView(label("${recording.start.format(TIME)} · recorder time", 12).apply { setTextColor(Color.WHITE) })

        val accessibility = getSystemService(AccessibilityManager::class.java)
        hideControls = Runnable {
            if (!accessibility.isEnabled && activeDialog?.isShowing != true && !bottom.hasFocus()) {
                top.visibility = View.GONE; bottom.visibility = View.GONE
            }
        }
        page.enableMediaZoom(player, zoom) {
            hideControls?.let(main::removeCallbacks)
            val visible = top.visibility != View.VISIBLE || accessibility.isEnabled
            top.visibility = if (visible) View.VISIBLE else View.GONE
            bottom.visibility = top.visibility
            if (visible) hideControls?.let { main.postDelayed(it, 5000) }
        }
        page.addView(top, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
        page.addView(bottom, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        if (!picture) hideControls?.let { main.postDelayed(it, 5000) }
        content.addView(page, FrameLayout.LayoutParams(-1, -1))
    }

    private fun video(channel: Int, mainStream: Boolean, recording: Recording?, status: TextView): RecorderVideoView {
        val target = VideoTarget(requireNotNull(profile), channel, mainStream, recording)
        return RecorderVideoView(this).apply {
            videos.add(VideoBinding(this, target, status))
            if (resumed && connected) bind(target) { updateVideoStatus(status, channel, it) }
        }
    }

    private fun rebind(view: RecorderVideoView, target: VideoTarget, status: TextView) {
        videos.removeAll { it.view === view }; videos.add(VideoBinding(view, target, status))
        view.bind(target) { updateVideoStatus(status, target.channel, it) }
    }

    private fun currentQuery(): RecordingQuery {
        val recorder = requireNotNull(profile)
        return RecordingQuery(recorder.host, recorder.port, recorder.username, searchChannel,
            LocalDateTime.parse(searchFrom, TIME), LocalDateTime.parse(searchTo, TIME), searchPictures)
    }

    private fun rememberSearchPosition() {
        searchList?.let { searchListPosition = it.firstVisiblePosition; searchListTop = it.getChildAt(0)?.top ?: 0 }
    }

    private fun cancelSearch() {
        searchApi?.cancel(); searchApi = null
        searchTask?.cancel(true); searchTask = null
        if (searchState.loading) searchState.cancel()
    }

    private fun changedSearch() {
        cancelSearch(); searchState.select(currentQuery())
        searchList = null; searchListPosition = 0; searchListTop = 0
        showTab()
    }

    private fun startSearch() {
        val query = currentQuery()
        if (!query.to.isAfter(query.from)) { toast("End must be after start"); return }
        clearScreen(); content.removeAllViews()
        val token = searchState.begin(query)
        val uiToken = generation
        val api = RecorderApi(requireNotNull(profile)); searchApi = api
        showRecordings()
        searchTask = io.submit {
            val result = runCatching {
                if (query.pictures) api.searchSnapshots(query.channel, query.from, query.to)
                else api.searchRecordings(query.channel, query.from, query.to)
            }
            main.post {
                if (uiToken != generation || isDestroyed || isFinishing) return@post
                searchApi = null; searchTask = null
                val accepted = result.fold({ searchState.complete(token, it) }, { searchState.fail(token, errorMessage(it)) })
                if (accepted) showTab()
            }
        }
    }

    private fun showRecordings() {
        selectedRecording?.let { showSingleVideo(it.channel, it); return }
        searchState.select(currentQuery())
        val list = ListView(this).apply { divider = null; dividerHeight = dp(6); setPadding(dp(16), 0, dp(16), 0) }
        val form = column()
        form.addView(label("Dates and times follow the recorder’s clock.", 12))
        form.addView(spinner((1..cameraCount).map { "Camera $it" }, searchChannel) {
            if (searchChannel != it) { searchChannel = it; changedSearch() }
        }.apply { contentDescription = "Recording camera" })
        val date = LocalDateTime.parse(searchFrom, TIME).toLocalDate()
        form.addView(button(date.format(DateTimeFormatter.ofPattern("EEE, d MMM yyyy"))) {
            pickDate(date) { chosen ->
                searchFrom = chosen.atStartOfDay().format(TIME); searchTo = chosen.plusDays(1).atStartOfDay().format(TIME)
                customRange = false; changedSearch()
            }
        })
        val filters = row()
        filters.addView(button("Videos", !searchPictures) { if (searchPictures) { searchPictures = false; changedSearch() } }, weighted())
        filters.addView(button("Pictures", searchPictures) { if (!searchPictures) { searchPictures = true; changedSearch() } }, weighted())
        form.addView(filters)
        form.addView(CheckBox(this).apply {
            text = "Choose a time range"; setTextColor(textColor); minHeight = dp(48); isChecked = customRange
            setOnCheckedChangeListener { _, checked ->
                customRange = checked
                if (!checked) { searchFrom = date.atStartOfDay().format(TIME); searchTo = date.plusDays(1).atStartOfDay().format(TIME) }
                changedSearch()
            }
        })
        if (customRange) {
            form.addView(dateTimeButton("Start", LocalDateTime.parse(searchFrom, TIME)) { searchFrom = it.format(TIME); changedSearch() })
            form.addView(dateTimeButton("End", LocalDateTime.parse(searchTo, TIME)) { searchTo = it.format(TIME); changedSearch() })
        }
        val actions = row()
        actions.addView(button(if (searchState.loading) "Cancel search" else if (searchPictures) "Find pictures" else "Find recordings", true) {
            if (searchState.loading) { cancelSearch(); showTab() } else startSearch()
        }, weighted())
        if (!searchPictures) actions.addView(button("Save clip") {
            showClip(searchChannel, LocalDateTime.parse(searchFrom, TIME), LocalDateTime.parse(searchTo, TIME))
        }, weighted())
        form.addView(actions)
        val results = searchState.results.orEmpty()
        form.addView(label(when {
            searchState.loading -> "Searching recorder…"
            searchState.error != null -> searchState.error!!
            searchState.results == null -> "Choose a camera and date, then Find."
            results.isEmpty() -> "No ${if (searchPictures) "pictures" else "recordings"} in this time range."
            else -> "${results.size} ${if (searchPictures) "pictures" else "recordings"}"
        }, 14).apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE })
        list.addHeaderView(form, null, false)
        list.adapter = object : BaseAdapter() {
            override fun getCount() = results.size
            override fun getItem(position: Int) = results[position]
            override fun getItemId(position: Int) = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val item = (convertView as? LinearLayout) ?: column().apply {
                    setPadding(dp(12), dp(10), dp(12), dp(10)); minimumHeight = dp(64)
                    addView(label("", 16, true)); addView(label("", 13))
                }
                val file = results[position]
                item.background = rounded(surface)
                (item.getChildAt(0) as TextView).text = file.start.format(DateTimeFormatter.ofPattern("HH:mm:ss")) + "  ›"
                (item.getChildAt(1) as TextView).text = if (file.isPicture) "Camera ${file.channel + 1} · picture" else
                    "${durationLabel(Duration.between(file.start, file.end).seconds)} · until ${file.end.format(DateTimeFormatter.ofPattern("HH:mm:ss"))}"
                return item
            }
        }
        list.setOnItemClickListener { _, _, position, _ ->
            results.getOrNull(position - list.headerViewsCount)?.let { selectedRecording = it; showDashboard() }
        }
        searchList = list
        list.setSelectionFromTop(searchListPosition, searchListTop)
        content.addView(list, FrameLayout.LayoutParams(-1, -1))
    }

    private fun durationLabel(seconds: Long): String {
        val s = seconds.coerceAtLeast(0)
        return if (s >= 3600) "${s / 3600}h ${(s % 3600) / 60}m" else if (s >= 60) "${s / 60}m ${s % 60}s" else "${s}s"
    }

    private fun pickDate(initial: LocalDate, selected: (LocalDate) -> Unit) {
        DatePickerDialog(this, { _, y, m, d -> selected(LocalDate.of(y, m + 1, d)) },
            initial.year, initial.monthValue - 1, initial.dayOfMonth).show()
    }

    private fun dateTimeButton(title: String, initial: LocalDateTime, selected: (LocalDateTime) -> Unit): Button {
        var value = initial
        val result = button("$title · ${value.format(TIME)}") {}
        result.setOnClickListener {
            pickDate(value.toLocalDate()) { date ->
                TimePickerDialog(this, { _, hour, minute ->
                    value = date.atTime(hour, minute)
                    result.text = "$title · ${value.format(TIME)}"; selected(value)
                }, value.hour, value.minute, true).show()
            }
        }
        return result
    }

    private fun showClip(channel: Int, from: LocalDateTime, to: LocalDateTime) {
        var chosenChannel = channel
        var start = from; var end = to
        val page = scrollPage(); val form = page.second
        form.addView(label("Save footage to this phone", 20, true))
        form.addView(spinner((1..cameraCount).map { "Camera $it" }, channel) { chosenChannel = it })
        form.addView(dateTimeButton("Start", start) { start = it })
        form.addView(dateTimeButton("End", end) { end = it })
        form.addView(label("Recorder-local time. Original video quality is preserved; the saved clip may begin a little earlier so it can play correctly.", 13))
        val status = label("", 14); form.addView(status)
        activeDialog = AlertDialog.Builder(this).setTitle("Save clip").setView(page.first)
            .setNegativeButton("Cancel", null).setPositiveButton("Save", null).create().also { dialog ->
                dialog.setOnShowListener {
                    dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                        if (!end.isAfter(start)) status.text = "End must be after start. Choose the next date for a clip crossing midnight."
                        else if (ExportService.state.running) status.text = "An export is already running. View its progress in Saved."
                        else { dialog.dismiss(); beginExport(chosenChannel, start, end) }
                    }
                }
                dialog.show()
            }
    }

    private fun beginExport(channel: Int, from: LocalDateTime, to: LocalDateTime) {
        if (ExportService.state.running) { toast("An export is already running. Open Saved to view or cancel it."); return }
        val recorder = requireNotNull(profile)
        val start = {
            try { ExportService.start(this, channel, from, to, recorder); tab = 2; selectedRecording = null; selectedCamera = null; showDashboard() }
            catch (error: Exception) { toast(errorMessage(error)) }
        }
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            pendingExport = start; requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), NOTIFICATION_PERMISSION)
        } else start()
    }

    private fun showSaved() {
        selectedMedia?.let { showLocalMedia(it); return }
        val page = scrollPage(); content.addView(page.first)
        val form = page.second
        val status = label("", 14); form.addView(status)
        val progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100 }
        form.addView(progress, LinearLayout.LayoutParams(-1, dp(12)))
        val cancel = button("Cancel export") { ExportService.cancel(this) }; form.addView(cancel)
        val finish = button("Finish live recording") { ExportService.finishLive(this) }; form.addView(finish)
        val list = column()
        val filters = row()
        filters.addView(button("Videos", !savedPictures) { savedPictures = false; showTab() }, weighted())
        filters.addView(button("Pictures", savedPictures) { savedPictures = true; showTab() }, weighted())
        form.addView(filters)
        form.addView(button("Refresh saved files") { loadExports(list) })
        form.addView(list)
        loadExports(list)
        var wasRunning = ExportService.state.running
        val token = generation
        val update = object : Runnable {
            override fun run() {
                if (token != generation || !resumed) return
                val state = ExportService.state
                status.text = state.message.ifBlank { "Your saved videos and pictures are available offline." }
                progress.visibility = if (state.running) View.VISIBLE else View.GONE
                progress.isIndeterminate = state.running && state.progress < 0
                progress.progress = state.progress.coerceIn(0, 100)
                cancel.visibility = if (state.running) View.VISIBLE else View.GONE
                finish.visibility = if (state.running && state.live) View.VISIBLE else View.GONE
                if (wasRunning && !state.running) loadExports(list)
                wasRunning = state.running
                main.postDelayed(this, 500)
            }
        }
        poll = update; update.run()
    }

    private fun loadExports(container: LinearLayout) {
        val pictures = savedPictures
        container.removeAllViews(); container.addView(label("Loading saved files…", 14))
        work({ if (pictures) Exports.listPictures(this) else Exports.list(this) }, { exports ->
            container.removeAllViews(); container.addView(label("Saved on this phone", 20, true))
            if (exports.isEmpty()) container.addView(label(if (pictures) "No saved pictures yet." else "No completed videos yet.", 14))
            exports.forEach { export ->
                val file = panel(container)
                file.addView(label(export.title, 15, true))
                val actions = row()
                actions.addView(button(if (pictures) "View" else "Play") { selectedMedia = export; localPosition = 0; localPlaying = true; showDashboard() }, weighted())
                actions.addView(button("Share") { openMedia(export.uri, true, pictures) }, weighted())
                actions.addView(button("Open with") { openMedia(export.uri, false, pictures) }, weighted())
                actions.addView(button("Delete") {
                    AlertDialog.Builder(this).setTitle("Delete saved ${if (pictures) "picture" else "video"}?")
                        .setMessage("Delete “${export.title}” from this phone? Files on the recorder are kept.")
                        .setNegativeButton("Keep", null).setPositiveButton("Delete") { _, _ ->
                            work({ Exports.delete(this, export.uri) }, { loadExports(container) }, { toast(it) })
                        }.show()
                }.apply { setTextColor(danger) }, weighted())
                file.addView(actions)
            }
        }, { container.removeAllViews(); container.addView(label(it, 14).apply { setTextColor(danger) }) })
    }

    private fun showLocalMedia(media: ExportedVideo) {
        val page = column()
        val heading = row()
        heading.addView(button("‹ Saved") { navigateBack() }, LinearLayout.LayoutParams(-2, dp(48)))
        heading.addView(label(media.title, 14, true).apply { maxLines = 2 }, LinearLayout.LayoutParams(0, -2, 1f))
        val zoom = button("1×") {}
        heading.addView(zoom, LinearLayout.LayoutParams(dp(68), dp(48)))
        page.addView(heading)
        val frame = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        page.addView(frame, LinearLayout.LayoutParams(-1, 0, 1f))
        val status = label("Loading…", 13); page.addView(status)
        val actions = row()
        actions.addView(button("Share") { openMedia(media.uri, true, savedPictures) }, weighted())
        actions.addView(button("Open in another app") { openMedia(media.uri, false, savedPictures) }, weighted())
        page.addView(actions)
        content.addView(page, FrameLayout.LayoutParams(-1, -1))
        val token = generation
        if (savedPictures) {
            val image = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER; contentDescription = media.title }
            frame.addView(image, FrameLayout.LayoutParams(-1, -1))
            frame.enableMediaZoom(image, zoom)
            io.execute {
                val result = runCatching {
                    val options = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    contentResolver.openInputStream(media.uri).use { android.graphics.BitmapFactory.decodeStream(it, null, options) }
                    require(options.outWidth in 1..32768 && options.outHeight in 1..32768) { "Picture dimensions are invalid" }
                    options.inJustDecodeBounds = false; options.inSampleSize = 1
                    while (options.outWidth / options.inSampleSize > 2048 || options.outHeight / options.inSampleSize > 2048) options.inSampleSize *= 2
                    contentResolver.openInputStream(media.uri).use { android.graphics.BitmapFactory.decodeStream(it, null, options) }
                        ?: error("Could not open the saved picture")
                }
                main.post {
                    if (token != generation || isDestroyed) { result.getOrNull()?.recycle(); return@post }
                    result.fold({ localPicture = it; image.setImageBitmap(it); status.text = "Saved on this phone" }, { status.text = errorMessage(it) })
                }
            }
        } else {
            val player = SavedVideoView(this)
            localVideo = player
            val controls = MediaController(this)
            controls.setAnchorView(frame); player.setMediaController(controls)
            frame.addView(player, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
            frame.enableMediaZoom(player, zoom) { if (controls.isShowing) controls.hide() else controls.show(4000) }
            player.setOnPreparedListener {
                if (token == generation) {
                    player.seekTo(localPosition)
                    if (localPlaying && resumed) player.start()
                    status.text = "Saved on this phone"; controls.show(4000)
                }
            }
            player.setOnCompletionListener { localPlaying = false; localPosition = 0; status.text = "Playback finished" }
            player.setOnErrorListener { _, _, _ -> status.text = "Could not play this video. Try Open in another app."; true }
            player.setVideoURI(media.uri)
            work({
                val extractor = android.media.MediaExtractor()
                try {
                    extractor.setDataSource(this, media.uri, null)
                    (0 until extractor.trackCount).map { extractor.getTrackFormat(it) }.firstNotNullOfOrNull { format ->
                        if (format.getString("mime") != "video/avc") null else {
                            val data = format.getByteBuffer("csd-0")?.duplicate()
                            val bytes = data?.let { ByteArray(it.remaining()).also(it::get) }
                            bytes?.let { H264.nalUnits(it).firstOrNull { nal -> nal[0].toInt() and 31 == 7 } }
                                ?.let { H264.parameters(it).displayAspect }
                        }
                    }
                } finally { extractor.release() }
            }, { ratio -> if (ratio != null) { player.displayAspect = ratio; player.requestLayout() } }, { /* The platform player still handles other formats. */ })
        }
    }

    private class SavedVideoView(context: android.content.Context) : VideoView(context) {
        var displayAspect: Double? = null
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val ratio = displayAspect
            if (ratio == null) super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            else {
                val size = fittedVideoSize(MeasureSpec.getSize(widthMeasureSpec), MeasureSpec.getSize(heightMeasureSpec), ratio)
                setMeasuredDimension(size.first, size.second)
            }
        }
    }

    private fun openMedia(uri: Uri, share: Boolean, picture: Boolean) {
        try {
            val mime = if (picture) "image/jpeg" else "video/mp4"
            val intent = if (share) Intent(Intent.ACTION_SEND).apply { type = mime; putExtra(Intent.EXTRA_STREAM, uri) }
                else Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime)
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            intent.clipData = ClipData.newRawUri("Recorder media", uri)
            startActivity(if (share) Intent.createChooser(intent, "Share ${if (picture) "picture" else "recording"}") else intent)
        } catch (_: android.content.ActivityNotFoundException) { toast("No installed app can open this file.") }
    }

    private fun afterEdits(action: () -> Unit) {
        if (savingSettings) { toast("Wait for the recorder to confirm the changes."); return }
        if (!settingsDirty) { action(); return }
        AlertDialog.Builder(this).setTitle("Discard changes?")
            .setMessage("Your edits have not been sent to the recorder.")
            .setNegativeButton("Keep editing", null)
            .setPositiveButton("Discard") { _, _ -> settingsDirty = false; action() }.show()
    }

    private fun showSettings() {
        val (scroll, form) = scrollPage()
        content.addView(scroll)
        val kind = settingsKind
        if (kind == null) {
            form.addView(label("Choose a section to load its current settings from the recorder.", 15))
            fun section(title: String, vararg topics: SettingsKind) {
                form.addView(label(title, 17, true).apply { setPadding(0, dp(18), 0, dp(6)) })
                val group = panel(form)
                topics.forEach { topic ->
                    group.addView(button(topic.title + "   ›") {
                        settingsKind = topic
                        settingsChannel = 0
                        showTab()
                    }.apply {
                        gravity = Gravity.START or Gravity.CENTER_VERTICAL
                        setTextColor(textColor)
                        textSize = 16f
                        layoutParams = LinearLayout.LayoutParams(-1, -2)
                    })
                }
            }
            section("Cameras & events", SettingsKind.VIDEO, SettingsKind.RECORDING, SettingsKind.MOTION, SettingsKind.ALARM)
            section("Connections", SettingsKind.NETWORK, SettingsKind.WIFI, SettingsKind.EMAIL)
            section("Recorder", SettingsKind.GENERAL, SettingsKind.CLOCK_LOCATION, SettingsKind.SYSTEM_INFO, SettingsKind.STORAGE_INFO)
            fold(form, "Recorder clock", ::showClock)
            val status = label("", 14)
            form.addView(button("Administration…") {
                AlertDialog.Builder(this).setTitle("Recorder administration")
                    .setItems(arrayOf("Restart recorder", "Factory reset…")) { _, index -> confirmAdmin(index == 1, status) }.show()
            }.apply { setTextColor(danger) })
            form.addView(status)
            return
        }
        form.addView(button("‹ All settings") { navigateBack() }.apply { layoutParams = LinearLayout.LayoutParams(-2, -2) })
        form.addView(label(kind.title, 25, true))
        val actions = row()
        if (kind.channelScoped) {
            val alarm = kind == SettingsKind.ALARM
            val names = Array(if (alarm) 4 else cameraCount) { (if (alarm) "Alarm input " else "Camera ") + (it + 1) }
            settingsChannel = settingsChannel.coerceIn(names.indices)
            actions.addView(button(names[settingsChannel] + "  ▾") {
                AlertDialog.Builder(this).setTitle(if (alarm) "Alarm input" else "Camera")
                    .setSingleChoiceItems(names, settingsChannel) { dialog, index ->
                        dialog.dismiss()
                        if (index != settingsChannel) afterEdits { settingsChannel = index; showTab() }
                    }.show()
            }, weighted())
        }
        val refresh = button("Refresh") { afterEdits { showTab() } }
        actions.addView(refresh, weighted())
        form.addView(actions)
        val status = label("Loading from recorder…", 14).apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
        form.addView(status)
        val channel = settingsChannel
        val api = RecorderApi(requireNotNull(profile))
        refresh.isEnabled = false
        work({
            api.loadSettings(kind, channel).also { requireSafeSettingsTree(it.value) }
        }, { original ->
            refresh.isEnabled = true
            status.text = if (kind.writable) "Changes need your confirmation before saving." else "Read only"
            showEditor(form, original)
        }, {
            status.text = it; status.setTextColor(danger)
            refresh.text = "Retry"; refresh.isEnabled = true
        })
    }

    private fun showEditor(form: LinearLayout, original: SettingsSnapshot) {
        val kind = original.kind
        val edited = original.value.deepCopy()
        val errors = mutableSetOf<String>()
        val save = button("Apply changes", true) {}
        val status = label("", 14).apply {
            visibility = View.GONE
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        val fields = panel(form)
        renderSetting(fields, edited, "", kind, kind.writable, {}) { path, valid ->
            if (valid) errors.remove(path) else errors.add(path)
            settingsDirty = errors.isNotEmpty() || edited != original.value
            save.isEnabled = settingsDirty && errors.isEmpty() && !savingSettings
            status.visibility = if (errors.isEmpty()) View.GONE else View.VISIBLE
            status.text = "Check the highlighted values before saving."
            status.setTextColor(danger)
        }
        if (!kind.writable) return
        save.isEnabled = false
        save.setOnClickListener {
            val destination = requireNotNull(profile)
            val target = when {
                kind == SettingsKind.ALARM -> "input ${original.channel + 1} on "
                kind.channelScoped -> "camera ${original.channel + 1} on "
                else -> ""
            }
            AlertDialog.Builder(this).setTitle("Save ${kind.title.lowercase()}?")
                .setMessage("Apply these changes to $target${destination.host}? Viewing or recording may pause briefly.")
                .setNegativeButton("Cancel", null).setPositiveButton("Save") { _, _ ->
                    savingSettings = true
                    save.isEnabled = false
                    fields.visibility = View.GONE
                    status.visibility = View.VISIBLE; status.setTextColor(muted)
                    status.text = "Saving and checking the recorder…"
                    val value = edited.deepCopy()
                    work({ RecorderApi(destination).saveSettings(original, value) }, {
                        savingSettings = false; settingsDirty = false
                        showTab(); toast("Settings saved and verified.")
                    }, {
                        savingSettings = false
                        fields.visibility = View.VISIBLE
                        status.text = "Refresh before retrying. $it"; status.setTextColor(danger)
                        toast(status.text.toString())
                    })
                }.show()
        }
        form.addView(status)
        form.addView(save)
    }

    private fun panel(parent: LinearLayout) = column().apply {
        background = rounded(surface)
        setPadding(dp(12), dp(6), dp(12), dp(8))
        parent.addView(this, spaced())
    }

    private fun fold(parent: LinearLayout, title: String, build: (LinearLayout) -> Unit) {
        val body = column().apply { visibility = View.GONE; setPadding(dp(8), 0, 0, dp(8)) }
        var initialized = false
        val toggle = button("＋  $title") {}.apply { gravity = Gravity.START or Gravity.CENTER_VERTICAL }
        toggle.setOnClickListener {
            if (!initialized) { build(body); initialized = true }
            val open = body.visibility == View.GONE
            body.visibility = if (open) View.VISIBLE else View.GONE
            toggle.text = (if (open) "−  " else "＋  ") + title
            toggle.contentDescription = if (open) "Collapse $title" else "Expand $title"
        }
        toggle.contentDescription = "Expand $title"
        parent.addView(toggle)
        parent.addView(body)
    }

    private fun showClock(form: LinearLayout) {
        form.addView(label("Read the recorder’s clock before changing it. These are recorder-local times, without time-zone conversion.", 13))
        var clockValue: LocalDateTime? = null
        val clock = button("Read the clock to choose a date and time") {}.apply { isEnabled = false }
        clock.setOnClickListener {
            clockValue?.let { current ->
                pickDate(current.toLocalDate()) { date ->
                    TimePickerDialog(this, { _, hour, minute ->
                        clockValue = date.atTime(hour, minute); clock.text = clockValue!!.format(TIME)
                    }, current.hour, current.minute, true).show()
                }
            }
        }
        form.addView(clock)
        val status = label("Clock has not been read.", 13); form.addView(status)
        val actions = row()
        lateinit var saveClock: Button
        actions.addView(button("Read clock") {
            val api = RecorderApi(requireNotNull(profile))
            status.text = "Reading recorder clock…"
            saveClock.isEnabled = false
            work({ api.readClock() }, { clockValue = it; clock.text = it.format(TIME); clock.isEnabled = true; status.text = "Read from the recorder."; saveClock.isEnabled = true }, { status.text = it })
        }, weighted())
        saveClock = button("Set clock") {
            val time = clockValue ?: return@button
            val destination = requireNotNull(profile)
            val api = RecorderApi(destination)
            AlertDialog.Builder(this).setTitle("Change recorder clock?")
                .setMessage("Set ${destination.host} to ${time.format(TIME)}? This affects recording timestamps and schedules.")
                .setNegativeButton("Cancel", null).setPositiveButton("Set clock") { _, _ ->
                    status.text = "Setting and reading back the clock…"
                    saveClock.isEnabled = false
                    work({ api.setClock(time); api.readClock() },
                        { clockValue = it; clock.text = it.format(TIME); clock.isEnabled = true; status.text = "Clock saved and read back."; saveClock.isEnabled = true },
                        { status.text = "The change could not be verified. Read the clock before retrying. $it" })
                }.show()
        }.apply { isEnabled = false }
        actions.addView(saveClock, weighted())
        form.addView(actions)
    }

    private fun motionAreaButton(parent: LinearLayout, value: JsonElement, update: (JsonElement) -> Unit) {
        if (MotionRegion.parse(value) == null) {
            parent.addView(label("This recorder uses an unsupported motion area format. Its area will be kept unchanged.", 14))
            return
        }
        val channel = settingsChannel
        var current = value
        val edit = button("Edit motion area") {}
        parent.addView(edit)
        edit.setOnClickListener {
            fun open(layout: MotionLayout) {
                showMotionGrid(channel, layout, checkNotNull(MotionRegion.parse(current))) { result ->
                    current = result
                    update(result)
                }
            }
            val known = savedLayout(channel)
            if (known != null) open(known)
            else {
                edit.isEnabled = false; edit.text = "Checking grid size…"
                val api = RecorderApi(requireNotNull(profile))
                fun loaded(layout: MotionLayout?) {
                    edit.isEnabled = true; edit.text = "Edit motion area"
                    if (layout == null) chooseMotionLayout(null) { chosen ->
                        rememberLayout(channel, chosen)
                        open(chosen)
                    } else open(layout)
                }
                work({ api.readMotionLayout(channel) }, ::loaded, { loaded(null) })
            }
        }
    }

    private fun savedLayout(channel: Int): MotionLayout? {
        val cols = motionLayouts.getInt("$channel.cols", 0)
        val rows = motionLayouts.getInt("$channel.rows", 0)
        if (cols !in 1..32 || rows !in 1..32) return null
        return MotionLayout(cols, rows, motionLayouts.getBoolean("$channel.flipX", false),
            motionLayouts.getBoolean("$channel.flipY", false))
    }

    private fun rememberLayout(channel: Int, layout: MotionLayout) {
        motionLayouts.edit().putInt("$channel.cols", layout.columns).putInt("$channel.rows", layout.rows)
            .putBoolean("$channel.flipX", layout.flipX).putBoolean("$channel.flipY", layout.flipY).apply()
    }

    private fun chooseMotionLayout(current: MotionLayout?, selected: (MotionLayout) -> Unit) {
        val (scroll, form) = scrollPage()
        form.addView(label(if (current == null) "The recorder did not report a grid size. Count the columns and rows on its motion screen."
            else "Match the pattern on the recorder. These controls change how this phone reads the grid.", 15))
        val columns = field(form, "Columns across", current?.columns?.toString().orEmpty(), InputType.TYPE_CLASS_NUMBER)
        val rows = field(form, "Rows down", current?.rows?.toString().orEmpty(), InputType.TYPE_CLASS_NUMBER)
        fun flip(title: String, checked: Boolean) = CheckBox(this).apply {
            text = title; isChecked = checked; minHeight = dp(48); form.addView(this)
        }
        val flipX = flip("Flip left and right", current?.flipX == true)
        val flipY = flip("Flip top and bottom", current?.flipY == true)
        val dialog = AlertDialog.Builder(this).setTitle("Grid layout").setView(scroll)
            .setNegativeButton("Cancel", null).setPositiveButton("Use layout", null).show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            fun dimension(field: EditText): Int? {
                val n = field.text.toString().toIntOrNull()
                if (n == null || n !in 1..32) { field.error = "Enter 1 to 32"; return null }
                return n
            }
            val layout = MotionLayout(dimension(columns) ?: return@setOnClickListener,
                dimension(rows) ?: return@setOnClickListener, flipX.isChecked, flipY.isChecked)
            dialog.dismiss()
            selected(layout)
        }
    }

    private fun showMotionGrid(channel: Int, layout: MotionLayout, region: MotionRegion, done: (JsonElement) -> Unit) {
        val page = column().apply { setBackgroundColor(backgroundColor) }
        val controls = row().apply { setPadding(dp(8), 0, dp(8), 0) }
        val status = label("Connecting…", 13).apply { tag = "detail"; maxLines = 2 }
        val player = video(channel, true, null, status)
        var grid = MotionGridView(this, region, layout)
        val frame = object : FrameLayout(this) {
            override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
                super.onLayout(changed, left, top, right, bottom)
                grid.layout(player.left, player.top, player.right, player.bottom)
            }
        }
        frame.setBackgroundColor(Color.BLACK)
        frame.addView(player, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
        frame.addView(grid)
        val change = button("") {}
        fun updateLayoutLabel(value: MotionLayout) {
            change.text = "${value.columns} × ${value.rows}  ▾"
            change.contentDescription = "Grid layout, ${value.columns} columns, ${value.rows} rows"
        }
        updateLayoutLabel(layout)
        change.setOnClickListener {
            if (region.hasChanges()) {
                toast("Cancel your grid edits before changing the layout.")
                return@setOnClickListener
            }
            chooseMotionLayout(grid.grid) { next ->
                rememberLayout(channel, next)
                frame.removeView(grid)
                grid = MotionGridView(this, region, next)
                frame.addView(grid)
                updateLayoutLabel(next)
            }
        }
        val dialog = AlertDialog.Builder(this).setView(page).create()
        controls.addView(button("Cancel") { dialog.dismiss() }, weighted())
        controls.addView(change, weighted())
        controls.addView(button("Done", true) { done(region.encode()); dialog.dismiss() }, weighted())
        page.addView(controls)
        page.addView(label("Camera ${channel + 1}  ·  Green = monitored  ·  Gray = ignored", 14, true).apply { gravity = Gravity.CENTER })
        page.addView(frame, LinearLayout.LayoutParams(-1, 0, 1f))
        page.addView(label("Tap or drag to paint. Check the orientation against the recorder before applying.", 13).apply {
            setPadding(dp(12), dp(6), dp(12), dp(2))
        })
        page.addView(status.apply { setPadding(dp(12), 0, dp(12), dp(8)) })
        dialog.setOnDismissListener {
            player.stop()
            videos.removeAll { it.view === player }
            if (activeDialog === dialog) activeDialog = null
        }
        activeDialog = dialog
        dialog.show()
        dialog.window?.apply {
            setBackgroundDrawableResource(android.R.color.transparent)
            setLayout(-1, -1)
        }
    }

    /** Build nested editors on demand, retaining edits in the same private copy when collapsed. */
    private fun renderSetting(parent: LinearLayout, original: JsonElement, path: String, category: SettingsKind, writable: Boolean,
                              setter: (JsonElement) -> Unit, changed: (String, Boolean) -> Unit) {
        if (category == SettingsKind.MOTION && path == "Region") {
            motionAreaButton(parent, original) { setter(it); changed(path, true) }
            return
        }
        val title = if ('/' in path.substringAfterLast('.'))
            arrayLabel(path.substringBeforeLast('/'), (path.substringAfterLast('/').toIntOrNull() ?: 1) - 1)
        else friendly(path.substringAfterLast('.'))
        val editable = writable && isEditableSetting(category, path)
        when {
            original.isJsonObject -> {
                val obj = original.asJsonObject
                fun populate(container: LinearLayout) {
                    val groups = obj.entrySet().sortedBy { it.key == "EventHandler" }.groupBy { settingGroup(category, path, it.key) }
                    fun entries(body: LinearLayout, group: String?) {
                        groups[group]?.forEach { (key, value) ->
                            val child = if (path.isEmpty()) key else "$path.$key"
                            renderSetting(body, value, child, category, writable && '.' !in key && '/' !in key,
                                { obj.add(key, it) }, changed)
                        }
                    }
                    if (path != "EventHandler") entries(container, null)
                    groups.keys.filterNotNull().sortedBy { it.startsWith("Advanced") }.forEach { group ->
                        fold(container, group) { entries(it, group) }
                    }
                    if (path == "EventHandler") entries(container, null)
                }
                if (path.isEmpty() || path == "EventHandler") populate(parent) else fold(parent, title, ::populate)
            }
            original.isJsonArray -> {
                val values = original.asJsonArray
                fold(parent, "${title.ifBlank { category.title }} (${values.size()})") { body ->
                    values.forEachIndexed { index, value ->
                        renderSetting(body, value, "$path/${index + 1}", category, writable,
                            { values.set(index, it) }, changed)
                    }
                }
            }
            original.isJsonNull -> parent.addView(label("$title · not set", 14))
            !editable -> {
                val value = if (isSecretSetting(path)) "••••••" else original.asString.ifBlank { "Not set" }
                parent.addView(label(title, 13, true))
                parent.addView(label(value, 15))
            }
            category == SettingsKind.MOTION && path == "Level" && original.asString.toIntOrNull() in 1..6 -> {
                parent.addView(label("Sensitivity", 13, true))
                var current = original.asInt
                parent.addView(spinner(listOf("Lowest", "Lower", "Low", "Medium", "High", "Highest"), current - 1) {
                    if (it + 1 != current) { current = it + 1; setter(JsonPrimitive(current)); changed(path, true) }
                })
            }
            original.asJsonPrimitive.isBoolean -> parent.addView(Switch(this).apply {
                text = title; setTextColor(textColor); isChecked = original.asBoolean
                minHeight = dp(48)
                setOnCheckedChangeListener { _, checked -> setter(JsonPrimitive(checked)); changed(path, true) }
            })
            else -> {
                val number = original.asJsonPrimitive.isNumber
                val address = if (category == SettingsKind.NETWORK || category == SettingsKind.WIFI)
                    displayAddress(path, original.asString) else null
                val type = when {
                    isSecretSetting(path) -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                    number -> InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_SIGNED or InputType.TYPE_NUMBER_FLAG_DECIMAL
                    address != null -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
                    else -> InputType.TYPE_CLASS_TEXT
                }
                val edit = field(parent, title, address ?: original.asString, type)
                watch(edit) { text ->
                    val value = when {
                        number -> text.toBigDecimalOrNull()?.let { JsonPrimitive(it) }
                        address != null -> recorderAddress(text, original.asString)?.let { JsonPrimitive(it) }
                        else -> JsonPrimitive(text)
                    }
                    if (value == null) edit.error = if (number) "Enter a number" else "Enter an IPv4 address, e.g. 192.168.1.1"
                    else { edit.error = null; setter(value) }
                    changed(path, value != null)
                }
            }
        }
    }

    private fun confirmAdmin(reset: Boolean, status: TextView) {
        val destination = requireNotNull(profile)
        val host = destination.host
        val api = RecorderApi(destination)
        val dialog = AlertDialog.Builder(this).setTitle(if (reset) "Factory reset $host?" else "Restart $host?")
            .setMessage(if (reset) "This requests a factory reset of the recorder configuration. It can remove connection settings and interrupt recording. You may need physical access to reconnect. Type RESET to continue."
                else "Viewing and recording will be interrupted while the recorder restarts.")
            .setNegativeButton("Cancel", null)
        val confirm = if (reset) EditText(this).apply { hint = "RESET"; setSingleLine(true); inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS } else null
        if (confirm != null) dialog.setView(confirm)
        dialog.setPositiveButton(if (reset) "Reset recorder" else "Restart") { _, _ ->
            status.text = "Sending request…"
            work({ if (reset) api.factoryReset() else api.reboot() },
                { status.text = "Request sent. Reconnect to verify the result." }, { status.text = it; status.setTextColor(danger) })
        }
        val shown = dialog.show()
        if (confirm != null) {
            shown.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = false
            watch(confirm) { shown.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = it == "RESET" }
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        when (requestCode) {
            NOTIFICATION_PERMISSION -> {
                val action = pendingExport; pendingExport = null
                if (grantResults.firstOrNull() != PackageManager.PERMISSION_GRANTED) toast("Notifications are off. Follow export progress in Saved.")
                action?.invoke()
            }
            AUDIO_PERMISSION -> {
                if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) toast("Microphone access enabled. Tap Talk to begin.")
                else toast("Microphone access is needed to talk to the recorder.")
            }
        }
    }

    private fun stopTalk() { talk?.close() }
    private fun <T> work(action: () -> T, success: (T) -> Unit, failure: (String) -> Unit) {
        val token = generation
        io.execute {
            val result = runCatching(action)
            main.post {
                if (token == generation && !isDestroyed && !isFinishing) result.fold(success, { failure(errorMessage(it)) })
            }
        }
    }
    private fun errorMessage(error: Throwable): String {
        val raw = when (error) {
            is AuthenticationException -> "Login was rejected. Check the username, password, and account permissions."
            is java.net.SocketTimeoutException -> "The recorder did not respond in time. Check Wi-Fi or VPN and try again."
            is java.net.ConnectException -> "Could not connect to the recorder. Check its address and your Wi-Fi or VPN."
            else -> error.message?.take(300) ?: "The operation could not be completed."
        }
        return profile?.password?.takeIf { it.isNotEmpty() }?.let { raw.replace(it, "[redacted]") } ?: raw
    }
    private fun interval(from: EditText, to: EditText): Pair<LocalDateTime, LocalDateTime>? {
        val start = parseTime(from.text.toString(), from) ?: return null
        val end = parseTime(to.text.toString(), to) ?: return null
        if (!end.isAfter(start)) { to.error = "End must be after start"; return null }
        return start to end
    }
    private fun parseTime(value: String, field: EditText): LocalDateTime? = try { LocalDateTime.parse(value.trim(), TIME) }
        catch (_: java.time.format.DateTimeParseException) { field.error = "Use YYYY-MM-DD HH:MM:SS"; null }
    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    private fun row() = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
    private fun scrollPage(): Pair<ScrollView, LinearLayout> {
        val body = column().apply { setPadding(dp(16), dp(8), dp(16), dp(24)) }
        return ScrollView(this).apply { isFillViewport = true; addView(body) } to body
    }
    private fun label(value: String, size: Int, bold: Boolean = false) = TextView(this).apply {
        text = value; textSize = size.toFloat(); setTextColor(if (bold) textColor else muted)
        setPadding(0, dp(5), 0, dp(5)); if (bold) setTypeface(typeface, Typeface.BOLD)
    }
    private fun button(value: String, primary: Boolean = false, action: () -> Unit) = Button(this).apply {
        text = value; isAllCaps = false; textSize = 14f; minHeight = dp(48)
        setTextColor(if (primary) (if (dark) Color.parseColor("#00382A") else Color.WHITE) else accent)
        val fill = if (primary) accent else surface
        val ripple = if (primary) 0x42FFFFFF else 0x3000A87B
        background = RippleDrawable(ColorStateList.valueOf(ripple), rounded(fill), null)
        val disabled = intArrayOf(-android.R.attr.state_enabled)
        setTextColor(ColorStateList(arrayOf(disabled, intArrayOf()), intArrayOf((currentTextColor and 0x00ffffff) or 0x80000000.toInt(), currentTextColor)))
        elevation = 0f; stateListAnimator = null
        setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))
        setPadding(dp(10), dp(4), dp(10), dp(4)); setOnClickListener { action() }
        layoutParams = spaced()
    }
    private fun field(parent: LinearLayout, title: String, value: String, type: Int = InputType.TYPE_CLASS_TEXT): EditText {
        val label = label(title, 13, true)
        val input = EditText(this).apply {
            id = View.generateViewId(); setSingleLine(true); inputType = type; setText(value)
            setTextColor(textColor); setHintTextColor(muted); textSize = 16f
            background = StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_focused), rounded(surface, accent))
                addState(intArrayOf(), rounded(backgroundColor, muted))
            }
            setPadding(dp(12), dp(8), dp(12), dp(8)); minHeight = dp(48)
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            isSaveEnabled = false // Keep credentials and recorder secrets out of Activity state bundles.
        }
        label.labelFor = input.id; parent.addView(label); parent.addView(input, spaced())
        if (type and InputType.TYPE_MASK_VARIATION == InputType.TYPE_TEXT_VARIATION_PASSWORD) {
            input.transformationMethod = PasswordTransformationMethod.getInstance()
            val reveal = button("Show password") {}
            fun mask() { input.transformationMethod = PasswordTransformationMethod.getInstance(); reveal.text = "Show password" }
            reveal.setOnClickListener {
                if (input.transformationMethod is PasswordTransformationMethod) {
                    input.transformationMethod = null; reveal.text = "Hide password"
                } else mask()
                input.setSelection(input.text.length)
            }
            maskSecrets.add(::mask); parent.addView(reveal)
        }
        return input
    }
    private fun spinner(items: List<String>, selection: Int, selected: (Int) -> Unit): Spinner = Spinner(this).apply {
        adapter = object : ArrayAdapter<String>(this@MainActivity, android.R.layout.simple_spinner_item, items) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
                super.getView(position, convertView, parent).also { (it as TextView).setTextColor(textColor); it.textSize = 16f }
        }.apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        minimumHeight = dp(48); setSelection(selection.coerceIn(0, (items.size - 1).coerceAtLeast(0)))
        onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) { selected(position) }
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
    }
    private fun watch(field: EditText, changed: (String) -> Unit) = field.addTextChangedListener(object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { changed(s.toString()) }
        override fun afterTextChanged(s: Editable?) = Unit
    })
    private fun rounded(color: Int, stroke: Int? = null) = GradientDrawable().apply { setColor(color); cornerRadius = dp(12).toFloat(); stroke?.let { setStroke(dp(1), it) } }
    private fun spaced() = LinearLayout.LayoutParams(-1, -2).apply { setMargins(0, dp(5), 0, dp(5)) }
    private fun weighted() = LinearLayout.LayoutParams(0, -2, 1f).apply { setMargins(dp(2), dp(3), dp(2), dp(3)) }
    private fun dp(value: Int) = (resources.displayMetrics.density * value).toInt()
    private fun toast(message: String) { Toast.makeText(this, message, Toast.LENGTH_LONG).show() }
    private fun friendly(value: String): String = LABELS[value] ?: value.replace(Regex("([a-z])([A-Z])"), "$1 $2").replace('_', ' ').replaceFirstChar { it.titlecase(Locale.ROOT) }
    private data class VideoBinding(val view: RecorderVideoView, val target: VideoTarget, val status: TextView)
    companion object {
        private const val AUDIO_PERMISSION = 11
        private const val NOTIFICATION_PERMISSION = 12
        private val TIME = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss", Locale.ROOT).withResolverStyle(ResolverStyle.STRICT)
        private val LABELS = mapOf("Enable" to "Enabled", "MainFormat" to "Main stream", "ExtraFormat" to "Preview stream",
            "FPS" to "Frames per second", "BitRate" to "Bit rate", "BitRateControl" to "Bit rate mode", "GOP" to "Keyframe interval",
            "Resolution" to "Resolution", "Video" to "Video", "Audio" to "Audio", "DHCP" to "Automatic address (DHCP)",
            "HostIP" to "IP address", "GateWay" to "Gateway IP address", "Submask" to "Subnet mask", "Channel" to "Channel", "Password" to "Password",
            "SensorType" to "Sensor type", "PtzLink" to "PTZ links", "TimeSection" to "Weekly schedule",
            "Mask" to "Recording masks", "Recievers" to "Recipients", "Keys" to "Wi-Fi password",
            "RecordEnable" to "Start recording", "MailEnable" to "Send email", "BeepEnable" to "Sound buzzer",
            "SnapEnable" to "Take a snapshot", "LogEnable" to "Write to event log", "PtzEnable" to "Move PTZ camera",
            "AlarmOutEnable" to "Trigger alarm output", "FTPEnable" to "Upload to FTP",
            "StreamType" to "Stream type", "Language" to "Language", "VideoFormat" to "Video standard", "OverWrite" to "Overwrite oldest recordings")
    }
}
