package com.hatvpip.receiver

import android.animation.ValueAnimator
import android.app.Service
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONObject

class OverlayPlayerService : Service() {
    private lateinit var windowManager: WindowManager
    /** Popups on screen, oldest first. */
    private val popups = mutableListOf<Popup>()
    private var audioFocusRequest: AudioFocusRequest? = null
    private var mutedMediaForPopup = false
    /** Full-screen dark layer behind the popups, so the picture draws the eye. */
    private var dimView: View? = null
    private var closingAll = false
    private val serviceHandler = Handler(Looper.getMainLooper())

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> closeAll()
            ACTION_CLOSE_POPUP -> {
                val key = intent?.getStringExtra(PlayerActivity.EXTRA_POPUP_KEY)
                val popup = popups.firstOrNull { key != null && it.key == key }
                if (popup != null) closePopup(popup) else if (key == null) closeAll()
            }
            else -> showPopup(Popup(intent))
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        serviceHandler.removeCallbacksAndMessages(null)
        popups.toList().forEach { it.remove() }
        popups.clear()
        removeDim()
        abandonMediaFocus()
        ReceiverRuntimeState.markIdle()
        AppLog.playbackStop(reason = "overlay_service_stopped")
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    /**
     * Show a popup next to any already up. The same camera again replaces its own popup;
     * past [MAX_POPUPS], the oldest one closes to make room.
     */
    private fun showPopup(popup: Popup) {
        closingAll = false
        // A new popup arriving during a fade-out keeps playback paused.
        serviceHandler.removeCallbacksAndMessages(null)
        // A camera filling the screen shrinks back so the new one can be seen.
        popups.firstOrNull { it.expanded }?.setExpanded(false)
        val sameCamera = popup.key?.let { key -> popups.firstOrNull { it.key == key } }
        if (sameCamera != null) {
            // Same camera again: take over its place.
            popup.slot = sameCamera.slot
            removePopup(sameCamera)
        } else {
            while (popups.size >= MAX_POPUPS) {
                removePopup(popups.first())
            }
            popup.slot = (popups.maxOfOrNull { it.slot } ?: -1) + 1
        }
        // The dark layer goes in first so it sits underneath every popup.
        showDim(popup.dimPercent)
        popups += popup
        // Place everyone, the new popup included, before its window is added.
        relayout()
        if (!popup.show()) {
            popups.remove(popup)
            if (popups.isEmpty()) {
                removeDim()
                stopSelf()
            } else {
                relayout()
            }
            return
        }
        requestMediaFocus(popup.mediaFocus)
        if (popup.selectable) {
            focusPopup(popup)
        }
    }

    /**
     * Fade one popup out and close it. When it's the last one, the dark layer fades with
     * it, and what was playing resumes [RESUME_BEFORE_FADE_END_MS] before the fade ends.
     */
    private fun closePopup(popup: Popup) {
        if (popup !in popups || popup.closing) return
        if (popup.expanded) onPopupExpanded(popup, false)
        val isLast = popups.none { it !== popup && !it.closing }
        if (isLast) {
            fadeOutDim()
            serviceHandler.postDelayed(
                { abandonMediaFocus() },
                (FADE_OUT_MS - RESUME_BEFORE_FADE_END_MS).coerceAtLeast(0L)
            )
        }
        popup.fadeOut {
            removePopup(popup)
            if (popups.isEmpty()) {
                removeDim()
                stopSelf()
            } else if (!closingAll) {
                relayout()
                popups.lastOrNull { it.selectable && !it.closing }?.let { focusPopup(it) }
            }
        }
    }

    /** Fade every popup out together, then stop; what was playing resumes as they fade. */
    private fun closeAll() {
        if (closingAll) return
        if (popups.isEmpty()) {
            stopSelf()
            return
        }
        closingAll = true
        popups.toList().forEach { closePopup(it) }
    }

    private fun showDim(percent: Int) {
        val dimAlpha = (percent.coerceIn(0, MAX_DIM_PERCENT) * 255 / 100)
        dimView?.let { existing ->
            existing.animate().cancel()
            existing.setBackgroundColor(Color.argb(dimAlpha, 0, 0, 0))
            existing.alpha = 1f
            return
        }
        if (dimAlpha == 0) return
        val view = View(this).apply {
            setBackgroundColor(Color.argb(dimAlpha, 0, 0, 0))
            this.alpha = 0f
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply { windowAnimations = 0 }
        runCatching { windowManager.addView(view, params) }
            .onSuccess {
                dimView = view
                view.animate().alpha(1f).setDuration(FADE_IN_MS).start()
            }
            .onFailure { AppLog.error("Could not dim the screen behind the popup", it) }
    }

    private fun fadeOutDim() {
        dimView?.animate()?.alpha(0f)?.setDuration(FADE_OUT_MS)?.start()
    }

    private fun removeDim() {
        dimView?.let { view ->
            view.animate().cancel()
            view.alpha = 0f
            view.visibility = View.INVISIBLE
            runCatching { windowManager.removeView(view) }
        }
        dimView = null
    }

    /** While one popup fills the screen, the others step out of the way. */
    private fun onPopupExpanded(popup: Popup, expanded: Boolean) {
        popups.filter { it !== popup }.forEach { other ->
            other.setHidden(expanded)
        }
    }

    /**
     * Place every popup. Each keeps its usual width and is as tall as its camera's
     * picture needs (a tall doorbell gets a tall popup), within the screen. One to three
     * popups sit in a row (the first full size, the rest compact); four are tiled two by
     * two, or, when tall cameras wouldn't fit in two rows, sit four across. Popups slide
     * to their new places whenever one opens, closes or learns its picture's shape.
     */
    private fun relayout() {
        val active = popups.filter { !it.closing }.sortedBy { it.slot }
        if (active.isEmpty()) return
        val metrics = resources.displayMetrics
        val screenWidth = metrics.widthPixels
        val screenHeight = metrics.heightPixels
        val margin = OVERLAY_MARGIN_PX
        val gap = SLOT_GAP_PX

        fun mediaHeight(popup: Popup, width: Int, compact: Boolean): Int {
            val room = screenHeight - 2 * margin - popup.footerHeightEstimate()
            return popup.naturalMediaHeight(width, compact)
                .coerceAtMost(room.coerceAtLeast(MIN_MEDIA_HEIGHT_PX))
        }

        if (active.size < GRID_THRESHOLD) {
            var x = margin
            active.forEachIndexed { index, popup ->
                val compact = index > 0
                val width = if (compact) COMPACT_WIDTH_PX else popup.fullWidth()
                popup.place(
                    slot = index, compact = compact, grid = false,
                    x = x, y = margin, width = width,
                    mediaHeight = mediaHeight(popup, width, compact)
                )
                x += width + gap
            }
            return
        }

        val gridHeights = active.map { mediaHeight(it, COMPACT_WIDTH_PX, compact = true) }
        fun rowHeight(row: Int): Int = active.indices
            .filter { it / GRID_COLUMNS == row }
            .maxOf { gridHeights[it] + active[it].footerHeightEstimate() }
        val firstRow = rowHeight(0)
        val twoRowsFit = 2 * margin + firstRow + gap + rowHeight(1) <= screenHeight
        if (twoRowsFit) {
            active.forEachIndexed { index, popup ->
                popup.place(
                    slot = index, compact = true, grid = true,
                    x = margin + (index % GRID_COLUMNS) * (COMPACT_WIDTH_PX + gap),
                    y = margin + (index / GRID_COLUMNS) * (firstRow + gap),
                    width = COMPACT_WIDTH_PX,
                    mediaHeight = gridHeights[index]
                )
            }
        } else {
            val columnWidth = minOf(
                COMPACT_WIDTH_PX,
                (screenWidth - 2 * margin - (active.size - 1) * gap) / active.size
            )
            active.forEachIndexed { index, popup ->
                popup.place(
                    slot = index, compact = true, grid = true,
                    x = margin + index * (columnWidth + gap),
                    y = margin,
                    width = columnWidth,
                    mediaHeight = mediaHeight(popup, columnWidth, compact = true)
                )
            }
        }
    }

    private fun removePopup(popup: Popup) {
        popup.remove()
        popups.remove(popup)
    }

    /**
     * Give the remote to [target]'s buttons. Only one popup window is focusable at a time,
     * so Left/Right at the edge of its buttons moves to the popup beside it.
     */
    private fun focusPopup(target: Popup) {
        popups.filter { it.selectable }.forEach { popup ->
            val view = popup.overlayView ?: return@forEach
            val params = popup.mediaParams ?: return@forEach
            val notFocusable = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
            params.flags = if (popup === target) {
                params.flags and notFocusable.inv()
            } else {
                params.flags or notFocusable
            }
            runCatching { windowManager.updateViewLayout(view, params) }
        }
        target.focusTarget()?.let { view -> view.post { view.requestFocus() } }
    }

    /**
     * Make it obvious which camera has the remote: the selected one is fully bright with a
     * thick outline, the others dim until you move to them.
     */
    private fun markSelected(selected: Popup) {
        if (popups.count { it.selectable && !it.closing } < 2) {
            popups.filter { !it.closing }.forEach { it.setDimmed(false) }
            return
        }
        popups.filter { !it.closing }.forEach { it.setDimmed(it !== selected) }
    }

    /**
     * The selectable popup next to [from] on screen in the direction of [keyCode]
     * (a D-pad key), judged by where the popups actually are.
     */
    private fun neighbourPopup(from: Popup, keyCode: Int): Popup? {
        val screenWidth = resources.displayMetrics.widthPixels
        val screenHeight = resources.displayMetrics.heightPixels
        fun centre(popup: Popup): Pair<Int, Int> {
            val params = popup.mediaParams ?: return 0 to 0
            val width = popup.overlayView?.width?.takeIf { it > 0 } ?: popup.overlayWidth()
            val height = popup.overlayView?.height?.takeIf { it > 0 } ?: COMPACT_HEIGHT_PX
            val left = if ((params.gravity and Gravity.END) == Gravity.END) {
                screenWidth - params.x - width
            } else {
                params.x
            }
            val top = if ((params.gravity and Gravity.BOTTOM) == Gravity.BOTTOM) {
                screenHeight - params.y - height
            } else {
                params.y
            }
            return (left + width / 2) to (top + height / 2)
        }
        val (fromX, fromY) = centre(from)
        return popups
            .filter { it !== from && it.selectable && !it.closing }
            .map { it to centre(it) }
            .filter { (_, c) ->
                val (x, y) = c
                when (keyCode) {
                    KeyEvent.KEYCODE_DPAD_LEFT -> x < fromX - NAVIGATION_SLACK_PX
                    KeyEvent.KEYCODE_DPAD_RIGHT -> x > fromX + NAVIGATION_SLACK_PX
                    KeyEvent.KEYCODE_DPAD_UP -> y < fromY - NAVIGATION_SLACK_PX
                    KeyEvent.KEYCODE_DPAD_DOWN -> y > fromY + NAVIGATION_SLACK_PX
                    else -> false
                }
            }
            .minByOrNull { (_, c) ->
                val dx = kotlin.math.abs(c.first - fromX)
                val dy = kotlin.math.abs(c.second - fromY)
                // Prefer the popup straight across over one diagonally away.
                if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
                    dx + 2 * dy
                } else {
                    dy + 2 * dx
                }
            }
            ?.first
    }

    /**
     * One popup: its own windows, video, buttons and timer. Up to [MAX_POPUPS] are shown
     * side by side; see [showPopup].
     */
    private inner class Popup(intent: Intent?) {
        private val ctx: OverlayPlayerService get() = this@OverlayPlayerService
        val key: String? = intent?.getStringExtra(PlayerActivity.EXTRA_POPUP_KEY)
        var slot: Int = 0
        /** Opened next to other popups: smaller, so several fit on screen. */
        var compact: Boolean = false
        /** Four popups: laid out two by two instead of in a row. */
        var grid: Boolean = false
        /**
         * Camera popups can be picked with the remote (to go full screen or reach their
         * button); text-only notifications can't.
         */
        val selectable: Boolean
            get() = streamType != StreamType.Notification
        var overlayView: ViewGroup? = null
        private var textOverlayView: ViewGroup? = null
        var mediaParams: WindowManager.LayoutParams? = null
        private var footerParams: WindowManager.LayoutParams? = null
        private var player: ExoPlayer? = null
        private var errorTextView: TextView? = null
        private var title: String = intent?.getStringExtra(PlayerActivity.EXTRA_TITLE) ?: ""
        private var url: String = intent?.getStringExtra(PlayerActivity.EXTRA_URL) ?: PlayerActivity.TEST_STREAM_URL
        private val previewUrl: String? = intent?.getStringExtra(PlayerActivity.EXTRA_PREVIEW_URL)
        private val fallbackUrl: String? = intent?.getStringExtra(PlayerActivity.EXTRA_FALLBACK_URL)
        private val fallbackStreamType: StreamType? = when (
            intent?.getStringExtra(PlayerActivity.EXTRA_FALLBACK_STREAM_TYPE)
        ) {
            StreamType.Hls.wireName -> StreamType.Hls
            StreamType.Mjpeg.wireName -> StreamType.Mjpeg
            StreamType.Snapshot.wireName -> StreamType.Snapshot
            else -> null
        }
        private val showNotification: Boolean =
            intent?.getBooleanExtra(PlayerActivity.EXTRA_SHOW_NOTIFICATION, false) ?: false
        private val muted: Boolean = intent?.getBooleanExtra(PlayerActivity.EXTRA_MUTED, true) ?: true
        private val message: String? = intent?.getStringExtra(PlayerActivity.EXTRA_MESSAGE)
        val style: NotificationStyle = NotificationStyle(
            position = NotificationPosition.fromWire(
                intent?.getStringExtra(PlayerActivity.EXTRA_POSITION)
                    ?: NotificationPosition.TopRight.wireName
            ),
            titleColor = intent?.getStringExtra(PlayerActivity.EXTRA_TITLE_COLOR) ?: "#50BFF2",
            titleSize = intent?.getIntExtra(PlayerActivity.EXTRA_TITLE_SIZE, 24)?.coerceIn(10, 48) ?: 24,
            messageColor = intent?.getStringExtra(PlayerActivity.EXTRA_MESSAGE_COLOR) ?: "#fbf5f5",
            messageSize = intent?.getIntExtra(PlayerActivity.EXTRA_MESSAGE_SIZE, 18)?.coerceIn(10, 40) ?: 18,
            backgroundColor = intent?.getStringExtra(PlayerActivity.EXTRA_BACKGROUND_COLOR) ?: DEFAULT_BACKGROUND_COLOR,
            textOverlay = intent?.getBooleanExtra(PlayerActivity.EXTRA_TEXT_OVERLAY, false) ?: false,
            width = intent?.takeIf {
                it.hasExtra(PlayerActivity.EXTRA_WIDTH)
            }?.getIntExtra(PlayerActivity.EXTRA_WIDTH, 0)?.takeIf { it > 0 },
            height = intent?.takeIf {
                it.hasExtra(PlayerActivity.EXTRA_HEIGHT)
            }?.getIntExtra(PlayerActivity.EXTRA_HEIGHT, 0)?.takeIf { it > 0 }
        )
        private var streamType: StreamType = when (intent?.getStringExtra(PlayerActivity.EXTRA_STREAM_TYPE)) {
            StreamType.Mjpeg.wireName -> StreamType.Mjpeg
            StreamType.Snapshot.wireName -> StreamType.Snapshot
            StreamType.Notification.wireName -> StreamType.Notification
            else -> StreamType.Hls
        }
        private val durationSeconds: Int? = intent?.takeIf {
            it.hasExtra(PlayerActivity.EXTRA_DURATION_SECONDS)
        }?.getIntExtra(PlayerActivity.EXTRA_DURATION_SECONDS, 0)?.takeIf { it > 0 }
        private val actionCallbackUrl: String? =
            intent?.getStringExtra(PlayerActivity.EXTRA_ACTION_CALLBACK_URL)
        val actions: List<OverlayAction> = if (actionCallbackUrl != null) {
            OverlayAction.listFromJsonString(intent?.getStringExtra(PlayerActivity.EXTRA_ACTIONS_JSON))
        } else {
            emptyList()
        }
        private val buttonStyle: ButtonStyle =
            ButtonStyle.fromJsonString(intent?.getStringExtra(PlayerActivity.EXTRA_BUTTON_STYLE_JSON))
        val mediaFocus: String = mediaFocusFrom(intent?.getStringExtra(PlayerActivity.EXTRA_MEDIA_FOCUS))
        val dimPercent: Int = intent?.getIntExtra(PlayerActivity.EXTRA_DIM_PERCENT, 0) ?: 0
        /** Filling the whole screen (OK on the video toggles it). */
        var expanded: Boolean = false
            private set
        var closing: Boolean = false
            private set
        private var mediaContainerView: FrameLayout? = null
        private var normalParams: WindowManager.LayoutParams? = null
        /** Width / height of the camera picture, once known; the popup takes its shape. */
        private var contentAspect: Float? = null
        /** Where [relayout] put this popup, and how big. */
        private var layoutX: Int? = null
        private var layoutY: Int? = null
        private var layoutWidth: Int? = null
        private var layoutMediaHeight: Int? = null
        private var measuredFooterPx: Int = 0
        private var actionInFlight: Boolean = false
        val actionButtons = mutableListOf<ActionButton>()
        @Volatile private var mjpegRunning: Boolean = false
        private var mjpegThread: Thread? = null
        private val autoCloseHandler = Handler(Looper.getMainLooper())
        private val mainHandler = Handler(Looper.getMainLooper())

        /** Adds this popup's windows. Returns false if Android refused them. */
        fun show(): Boolean {
            if (
                streamType != StreamType.Notification &&
                showNotification &&
                !style.textOverlay &&
                actions.isEmpty() &&
                !selectable
            ) {
                return showMediaWithFooterOverlay()
            }

            val root = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                background = roundedBackground()
                // Overlay video uses a texture-backed PlayerView so the outer outline can clip
                // the whole notification into a single rounded glass container.
                clipToOutline = true
            }
            if (streamType == StreamType.Notification) {
                addNotificationContent(root, fillHeight = style.height != null)
            } else {
                val mediaContainer = FrameLayout(ctx).apply {
                    setBackgroundColor(Color.BLACK)
                    layoutParams = mediaLayoutParams()
                }
                mediaContainerView = mediaContainer
                if (selectable) {
                    makeVideoSelectable(mediaContainer)
                }
                if (streamType == StreamType.Snapshot) {
                    addSnapshotView(mediaContainer, url, updateStateOnLoad = true)
                } else if (streamType == StreamType.Mjpeg) {
                    addMjpegView(mediaContainer)
                } else {
                    addPlayerView(mediaContainer)
                }

                if (showNotification && style.textOverlay) {
                    addNotificationOverlay(mediaContainer)
                }
                errorTextView = buildErrorTextView()
                mediaContainer.addView(errorTextView)

                root.addView(mediaContainer)

                if (showNotification && !style.textOverlay) {
                    addNotificationContent(root, fillHeight = false)
                }
            }
            if (actions.isNotEmpty()) {
                root.addView(buildActionBar())
            }

            val params = overlayLayoutParams(overlayHeight(), slotY())
            // Buttons take D-pad focus, but only one popup at a time: the service decides
            // which (see focusPopup). Focus returns to the app underneath once it closes.
            mediaParams = params
            if (streamType == StreamType.Notification) {
                applyBackgroundBlur(params)
            }

            return runCatching {
                root.alpha = 0f
                windowManager.addView(root, params)
                overlayView = root
                root.animate().alpha(1f).setDuration(FADE_IN_MS).start()
                updatePlaybackState(
                    status = if (streamType == StreamType.Notification) PlaybackStatus.Ready else PlaybackStatus.Buffering,
                    isPlaying = false,
                    errorMessage = null
                )
                AppLog.playbackStart(url)
                scheduleAutoClose()
            }.onFailure { error ->
                AppLog.error("Unable to show overlay fallback", error)
                player?.release()
                player = null
            }.isSuccess
        }

        private fun showMediaWithFooterOverlay(): Boolean {
            val mediaRoot = FrameLayout(ctx).apply {
                background = roundedBackground()
                clipToOutline = true
            }
            if (streamType == StreamType.Snapshot) {
                addSnapshotView(mediaRoot, url, updateStateOnLoad = true)
            } else if (streamType == StreamType.Mjpeg) {
                addMjpegView(mediaRoot)
            } else {
                addPlayerView(mediaRoot)
            }
            errorTextView = buildErrorTextView()
            mediaRoot.addView(errorTextView)

            val footer = buildNotificationContent(fillHeight = false).apply {
                background = glassTextBackground()
            }
            val footerHeight = measureFooterHeight(footer)
            val mediaHeight = style.height
                ?.let { (it - footerHeight).coerceAtLeast(MIN_MEDIA_HEIGHT_PX) }
                ?: mediaHeightPx()
            val mediaYOffset = if (isBottomPosition()) {
                OVERLAY_MARGIN_PX + footerHeight
            } else {
                OVERLAY_MARGIN_PX
            }
            val footerYOffset = if (isBottomPosition()) {
                OVERLAY_MARGIN_PX
            } else {
                OVERLAY_MARGIN_PX + mediaHeight
            }
            val mediaParams = overlayLayoutParams(mediaHeight, mediaYOffset)
            val footerParams = overlayLayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                footerYOffset
            )
            applyBackgroundBlur(footerParams)

            this.mediaParams = mediaParams
            this.footerParams = footerParams
            return runCatching {
                mediaRoot.alpha = 0f
                footer.alpha = 0f
                windowManager.addView(mediaRoot, mediaParams)
                overlayView = mediaRoot
                windowManager.addView(footer, footerParams)
                mediaRoot.animate().alpha(1f).setDuration(FADE_IN_MS).start()
                footer.animate().alpha(1f).setDuration(FADE_IN_MS).start()
                textOverlayView = footer
                updatePlaybackState(
                    status = if (streamType == StreamType.Notification) PlaybackStatus.Ready else PlaybackStatus.Buffering,
                    isPlaying = false,
                    errorMessage = null
                )
                AppLog.playbackStart(url)
                scheduleAutoClose()
            }.onFailure { error ->
                AppLog.error("Unable to show overlay fallback", error)
                runCatching { windowManager.removeView(mediaRoot) }
                runCatching { windowManager.removeView(footer) }
                overlayView = null
                textOverlayView = null
                player?.release()
                player = null
            }.isSuccess
        }

        private fun overlayLayoutParams(height: Int, yOffset: Int): WindowManager.LayoutParams =
            WindowManager.LayoutParams(
                overlayWidth(),
                height,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = overlayGravity()
                x = slotX()
                y = yOffset
                // We fade popups ourselves; no extra system animation when they're removed.
                windowAnimations = 0
            }

        private fun measureFooterHeight(footer: View): Int {
            footer.measure(
                View.MeasureSpec.makeMeasureSpec(overlayWidth(), View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            )
            return footer.measuredHeight.coerceAtLeast(MIN_FOOTER_HEIGHT_PX)
        }

        private fun roundedBackground(): GradientDrawable =
            GradientDrawable().apply {
                setColor(parseColorOrDefault(style.backgroundColor, DEFAULT_BACKGROUND_COLOR_INT))
                cornerRadius = NOTIFICATION_CORNER_RADIUS_PX
            }

        private fun applyBackgroundBlur(params: WindowManager.LayoutParams) {
            if (!BuildConfig.EXPERIMENTAL_OVERLAY_BACKGROUND_BLUR) {
                return
            }

            val backgroundColor = parseColorOrDefault(
                style.backgroundColor,
                DEFAULT_BACKGROUND_COLOR_INT
            )
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || Color.alpha(backgroundColor) == 255) {
                return
            }

            // Android applies this at the window level, so opaque video/image pixels are not
            // needlessly blurred. The effect is only visible through the translucent glass areas.
            params.flags = params.flags or WindowManager.LayoutParams.FLAG_BLUR_BEHIND
            params.blurBehindRadius = OVERLAY_BACKGROUND_BLUR_RADIUS_PX
        }

        private fun buildErrorTextView(): TextView =
            TextView(ctx).apply {
                setTextColor(Color.WHITE)
                setBackgroundColor(0xCC000000.toInt())
                textSize = 14f
                gravity = Gravity.CENTER
                setPadding(16, 12, 16, 12)
                visibility = TextView.GONE
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.BOTTOM
                )
            }

        /** One door button: an optional round icon badge and a label, drawn per [buttonStyle]. */
        inner class ActionButton(
            val root: LinearLayout,
            private val badge: TextView,
            private val label: TextView
        ) {
            var action: OverlayAction? = null
                private set

            fun show(next: OverlayAction) {
                action = next
                label.text = next.label
                val glyph = iconGlyph(next.icon)
                badge.text = glyph.orEmpty()
                badge.visibility = if (buttonStyle.showIcon && glyph != null) View.VISIBLE else View.GONE
            }

            fun setLabel(text: String) {
                label.text = text
            }
        }

        private fun buildActionBar(): LinearLayout {
            actionButtons.clear()
            val bar = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                setPadding(ACTION_BAR_PADDING_PX, ACTION_BAR_PADDING_PX, ACTION_BAR_PADDING_PX, ACTION_BAR_PADDING_PX)
                background = glassTextBackground()
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            actions.forEachIndexed { index, action ->
                val button = buildActionButton(index)
                button.show(action)
                button.root.setOnClickListener { onActionPressed(button) }
                actionButtons += button
                bar.addView(button.root)
            }
            return bar
        }

        private fun buildActionButton(index: Int): ActionButton {
            val style = buttonStyle
            val accent = parseColorOrDefault(style.accentColor, DEFAULT_ACCENT_COLOR)
            val textColor = parseColorOrDefault(style.textColor, Color.WHITE)
            val badge = TextView(ctx).apply {
                gravity = Gravity.CENTER
                textSize = style.textSize.toFloat()
                includeFontPadding = false
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(withAlpha(accent, BADGE_ALPHA))
                }
                layoutParams = LinearLayout.LayoutParams(BADGE_SIZE_PX, BADGE_SIZE_PX).apply {
                    marginEnd = BADGE_GAP_PX
                }
            }
            val label = TextView(ctx).apply {
                setTextColor(textColor)
                textSize = style.textSize.toFloat()
                typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                includeFontPadding = false
            }
            val root = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = if (style.shape == "tile") Gravity.CENTER_VERTICAL or Gravity.START else Gravity.CENTER
                setPadding(ACTION_BUTTON_H_PADDING_PX, ACTION_BUTTON_V_PADDING_PX, ACTION_BUTTON_H_PADDING_PX, ACTION_BUTTON_V_PADDING_PX)
                background = actionButtonBackground(style, accent)
                isFocusable = true
                isFocusableInTouchMode = true
                isClickable = true
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (index > 0) marginStart = ACTION_BUTTON_GAP_PX
                }
                addView(badge)
                addView(label)
                setOnKeyListener { _, keyCode, event ->
                    when (keyCode) {
                        KeyEvent.KEYCODE_BACK -> {
                            if (event.action == KeyEvent.ACTION_UP) {
                                if (expanded) {
                                    setExpanded(false)
                                } else {
                                    AppLog.playbackStop(reason = "overlay_back_pressed")
                                    closeAll()
                                }
                            }
                            true
                        }
                        KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                            // At the edge of this popup's buttons, move to the popup beside it.
                            val goingLeft = keyCode == KeyEvent.KEYCODE_DPAD_LEFT
                            val atEdge = if (goingLeft) index == 0 else index == actions.lastIndex
                            if (atEdge && event.action == KeyEvent.ACTION_DOWN) {
                                neighbourPopup(this@Popup, keyCode)?.let { focusPopup(it) }
                                true
                            } else {
                                atEdge
                            }
                        }
                        KeyEvent.KEYCODE_DPAD_DOWN -> {
                            // Below the buttons: the popup underneath, in a grid.
                            if (event.action == KeyEvent.ACTION_DOWN) {
                                neighbourPopup(this@Popup, keyCode)?.let { focusPopup(it) }
                            }
                            true
                        }
                        else -> false
                    }
                }
                setOnFocusChangeListener { view, hasFocus ->
                    if (hasFocus) markSelected(this@Popup)
                    if (hasFocus && !closing && !actionInFlight) {
                        // On a button: this popup stays until it's dismissed (or the door is
                        // used), instead of timing out under the remote.
                        autoCloseHandler.removeCallbacksAndMessages(null)
                    }
                    view.animate().scaleX(if (hasFocus) 1.04f else 1f)
                        .scaleY(if (hasFocus) 1.04f else 1f)
                        .setDuration(120)
                        .start()
                }
            }
            return ActionButton(root, badge, label)
        }

        private var armedActionId: String? = null

        private fun onActionPressed(button: ActionButton) {
            val action = button.action ?: return
            if (actionInFlight) return
            if (action.confirm && armedActionId != action.id) {
                armedActionId = action.id
                button.setLabel(action.confirmLabel ?: getString(R.string.overlay_action_confirm))
                mainHandler.postDelayed({
                    if (armedActionId == action.id && !actionInFlight) {
                        armedActionId = null
                        button.setLabel(action.label)
                    }
                }, ACTION_CONFIRM_WINDOW_MS)
                return
            }
            armedActionId = null
            runAction(button, action)
        }

        private fun runAction(button: ActionButton, action: OverlayAction) {
            val callbackUrl = actionCallbackUrl ?: return
            actionInFlight = true
            // Don't let the popup time out underneath a request that is still running.
            autoCloseHandler.removeCallbacksAndMessages(null)
            button.setLabel(getString(R.string.overlay_action_working))
            Thread {
                val result = runCatching { postAction(callbackUrl, action.id) }
                mainHandler.post {
                    actionInFlight = false
                    if (overlayView == null) return@post
                    result.onSuccess { response ->
                        AppLog.lifecycleEvent("overlay_action_succeeded", action.label)
                        val next = response.optJSONObject("next")?.let { json ->
                            OverlayAction.listFromJsonString(org.json.JSONArray().put(json).toString())
                                .firstOrNull()
                        }
                        if (next != null) {
                            // Door unlocked / garage opened: keep the video up and offer
                            // Lock / Close. Home Assistant closes the popup once secured.
                            button.show(next)
                            val staySeconds = response.optLong("stayOpenSeconds", 0L)
                            val stayMillis = if (staySeconds > 0) staySeconds * 1_000L else FOLLOW_UP_CLOSE_DELAY_MS
                            autoCloseHandler.postDelayed({ closePopup(this@Popup) }, stayMillis)
                        } else {
                            button.setLabel(getString(R.string.overlay_action_done))
                            autoCloseHandler.postDelayed({ closePopup(this@Popup) }, ACTION_SUCCESS_CLOSE_DELAY_MS)
                        }
                    }.onFailure { error ->
                        AppLog.error("Overlay action failed: ${action.label}", error)
                        button.setLabel(getString(R.string.overlay_action_failed))
                        mainHandler.postDelayed({
                            if (overlayView != null && !actionInFlight) button.setLabel(action.label)
                        }, ACTION_FAILED_RESET_MS)
                        autoCloseHandler.postDelayed({ closePopup(this@Popup) }, ACTION_FAILED_CLOSE_DELAY_MS)
                    }
                }
            }.start()
        }

        private fun postAction(callbackUrl: String, actionId: String): JSONObject {
            val token = PairingState.pairedToken(ctx.applicationContext)
                ?: throw IOException("Receiver is not paired")
            val body = JSONObject()
                .put("deviceId", ReceiverDeviceInfo.stableDeviceId(ctx.applicationContext))
                .put("actionId", actionId)
                .toString()
                .toByteArray(Charsets.UTF_8)
            val connection = (URL(callbackUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = ACTION_TIMEOUT_MS
                readTimeout = ACTION_TIMEOUT_MS
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Authorization", "Bearer $token")
            }
            try {
                connection.outputStream.use { it.write(body) }
                val status = connection.responseCode
                if (status !in 200..299) {
                    val detail = runCatching {
                        connection.errorStream?.bufferedReader()?.use { it.readText() }
                            ?.let { JSONObject(it).optString("error") }
                    }.getOrNull()
                    throw IOException("Home Assistant returned HTTP $status${detail?.let { ": $it" } ?: ""}")
                }
                val text = connection.inputStream.bufferedReader().use { it.readText() }
                return runCatching { JSONObject(text) }.getOrDefault(JSONObject())
            } finally {
                connection.disconnect()
            }
        }

        private fun actionButtonBackground(style: ButtonStyle, accent: Int): StateListDrawable {
            val fill = parseColorOrDefault(style.backgroundColor, DEFAULT_BUTTON_COLOR)
            val radius = when (style.shape) {
                "pill" -> PILL_RADIUS_PX
                "square" -> 0f
                else -> style.cornerRadius.toFloat()
            }
            return StateListDrawable().apply {
                addState(
                    intArrayOf(android.R.attr.state_focused),
                    GradientDrawable().apply {
                        setColor(fill)
                        cornerRadius = radius
                        setStroke(ACTION_FOCUSED_STROKE_PX, accent)
                    }
                )
                addState(
                    intArrayOf(),
                    GradientDrawable().apply {
                        setColor(fill)
                        cornerRadius = radius
                        setStroke(1, IDLE_OUTLINE_COLOR)
                    }
                )
            }
        }

        private fun withAlpha(color: Int, alpha: Int): Int =
            Color.argb(alpha, Color.red(color), Color.green(color), Color.blue(color))

        private fun addNotificationContent(root: LinearLayout, fillHeight: Boolean) {
            root.addView(
                buildNotificationContent(fillHeight).apply {
                    background = glassTextBackground()
                }
            )
        }

        private fun addNotificationOverlay(root: FrameLayout) {
            val content = buildNotificationContent(fillHeight = false).apply {
                setBackgroundColor(parseColorOrDefault(style.backgroundColor, DEFAULT_BACKGROUND_COLOR_INT))
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.BOTTOM
                )
            }
            root.addView(content)
        }

        private fun glassTextBackground(): GradientDrawable {
            val baseColor = parseColorOrDefault(
                style.backgroundColor,
                DEFAULT_BACKGROUND_COLOR_INT
            )
            return GradientDrawable().apply {
                setColor(baseColor)
                cornerRadii = floatArrayOf(
                    0f,
                    0f,
                    0f,
                    0f,
                    NOTIFICATION_CORNER_RADIUS_PX,
                    NOTIFICATION_CORNER_RADIUS_PX,
                    NOTIFICATION_CORNER_RADIUS_PX,
                    NOTIFICATION_CORNER_RADIUS_PX
                )
                setStroke(TEXT_GLASS_STROKE_PX, TEXT_GLASS_STROKE_COLOR)
            }
        }

        private fun buildNotificationContent(fillHeight: Boolean): LinearLayout =
            LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(24, 20, 24, 20)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    if (fillHeight) {
                        ViewGroup.LayoutParams.MATCH_PARENT
                    } else {
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    }
                )
            }.also { content ->
                TextView(ctx).apply {
                    text = title.ifBlank { getString(R.string.notification_default_title) }
                    setTextColor(parseColorOrDefault(style.titleColor, Color.rgb(80, 191, 242)))
                    textSize = style.titleSize.toFloat()
                    typeface = android.graphics.Typeface.DEFAULT_BOLD
                    includeFontPadding = false
                    content.addView(this)
                }
                message?.takeIf { it.isNotBlank() }?.let { body ->
                    TextView(ctx).apply {
                        text = body
                        setTextColor(parseColorOrDefault(style.messageColor, Color.rgb(251, 245, 245)))
                        textSize = style.messageSize.toFloat()
                        setPadding(0, 10, 0, 0)
                        includeFontPadding = false
                        content.addView(this)
                    }
                }
            }

        private fun addPlayerView(root: FrameLayout) {
            val previewImageView = previewUrl?.let { imageUrl ->
                addSnapshotView(root, imageUrl, updateStateOnLoad = false)
            }
            lateinit var playerView: PlayerView
            var fallbackStarted = false
            val overlayPlayer = buildReceiverPlayer(ctx).also { exoPlayer ->
                exoPlayer.volume = if (muted) 0f else 1f
                exoPlayer.addListener(
                    object : Player.Listener {
                        override fun onVideoSizeChanged(videoSize: VideoSize) {
                            if (videoSize.width > 0 && videoSize.height > 0) {
                                fitToContent(
                                    videoSize.width * videoSize.pixelWidthHeightRatio,
                                    videoSize.height.toFloat()
                                )
                            }
                        }

                        override fun onPlaybackStateChanged(playbackState: Int) {
                            val playerError = exoPlayer.playerError
                            if (playerError == null && playbackState == Player.STATE_READY) {
                                playerView.alpha = 1f
                                previewImageView?.visibility = ImageView.GONE
                            }
                            updatePlaybackState(
                                status = playerError?.let { PlaybackStatus.Error }
                                    ?: playbackState.toPlaybackStatus(),
                                isPlaying = exoPlayer.isPlaying,
                                errorMessage = playerError?.toDisplayMessage()
                            )
                        }

                        override fun onIsPlayingChanged(isPlaying: Boolean) {
                            val playerError = exoPlayer.playerError
                            if (playerError == null && isPlaying) {
                                playerView.alpha = 1f
                                previewImageView?.visibility = ImageView.GONE
                            }
                            updatePlaybackState(
                                status = playerError?.let { PlaybackStatus.Error }
                                    ?: exoPlayer.playbackState.toPlaybackStatus(),
                                isPlaying = isPlaying,
                                errorMessage = playerError?.toDisplayMessage()
                            )
                        }

                        override fun onPlayerError(error: PlaybackException) {
                            val message = error.toDisplayMessage()
                            val playableFallbackUrl = fallbackUrl
                            if (
                                !fallbackStarted &&
                                playableFallbackUrl != null &&
                                fallbackStreamType == StreamType.Mjpeg
                            ) {
                                fallbackStarted = true
                                AppLog.error(
                                    "Overlay playback failed, starting MJPEG fallback: $message",
                                    error
                                )
                                exoPlayer.release()
                                playerView.visibility = PlayerView.GONE
                                url = playableFallbackUrl
                                streamType = StreamType.Mjpeg
                                updatePlaybackState(
                                    status = PlaybackStatus.Buffering,
                                    isPlaying = false,
                                    errorMessage = message
                                )
                                addMjpegView(root, previewImageView)
                                return
                            }
                            val hasPreviewFallback = previewImageView != null
                            if (hasPreviewFallback) {
                                playerView.alpha = 0f
                                previewImageView.visibility = ImageView.VISIBLE
                            }
                            updatePlaybackState(
                                status = PlaybackStatus.Error,
                                isPlaying = false,
                                errorMessage = if (hasPreviewFallback) {
                                    getString(R.string.snapshot_fallback_after_video_error, message)
                                } else {
                                    message
                                }
                            )
                            errorTextView?.text = error.toOverlayMessage(ctx)
                            errorTextView?.visibility = if (hasPreviewFallback) {
                                TextView.GONE
                            } else {
                                TextView.VISIBLE
                            }
                            AppLog.error("Overlay playback failed: $message", error)
                        }
                    }
                )
                exoPlayer.setMediaItem(MediaItem.fromUri(url))
                exoPlayer.repeatMode = Player.REPEAT_MODE_ONE
                exoPlayer.playWhenReady = true
                exoPlayer.prepare()
            }
            player = overlayPlayer

            playerView = LayoutInflater.from(ctx)
                .inflate(R.layout.overlay_player_view, root, false) as PlayerView
            playerView.apply {
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
                useController = false
                this.player = overlayPlayer
                alpha = if (previewImageView == null) 1f else 0.01f
            }
            root.addView(playerView)
        }

        private fun addMjpegView(root: FrameLayout, existingPreviewImageView: ImageView? = null) {
            val previewImageView = existingPreviewImageView ?: previewUrl?.let { imageUrl ->
                addSnapshotView(root, imageUrl, updateStateOnLoad = false)
            }
            val streamImageView = ImageView(ctx).apply {
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
                adjustViewBounds = true
                scaleType = ImageView.ScaleType.FIT_CENTER
                setBackgroundColor(Color.BLACK)
                alpha = if (previewImageView == null) 1f else 0.01f
            }
            root.addView(streamImageView)

            mjpegRunning = true
            mjpegThread = Thread {
                var firstFrameRendered = false
                runCatching {
                    val connection = URL(url).openConnection().apply {
                        connectTimeout = MJPEG_CONNECT_TIMEOUT_MS
                        readTimeout = MJPEG_READ_TIMEOUT_MS
                    }
                    BufferedInputStream(connection.getInputStream()).use { stream ->
                        while (mjpegRunning) {
                            val frame = readJpegFrame(stream) ?: break
                            val bitmap = BitmapFactory.decodeByteArray(frame, 0, frame.size)
                                ?: error(getString(R.string.error_snapshot_unsupported_image))
                            mainHandler.post {
                                if (!firstFrameRendered) {
                                    fitToContent(bitmap.width.toFloat(), bitmap.height.toFloat())
                                }
                                streamImageView.setImageBitmap(bitmap)
                                streamImageView.alpha = 1f
                                previewImageView?.visibility = ImageView.GONE
                                if (!firstFrameRendered) {
                                    firstFrameRendered = true
                                    updatePlaybackState(
                                        status = PlaybackStatus.Ready,
                                        isPlaying = true,
                                        errorMessage = null
                                    )
                                }
                            }
                        }
                    }
                }.onFailure { error ->
                    mainHandler.post {
                        val message = error.message ?: getString(R.string.error_unknown_snapshot)
                        val hasPreviewFallback = previewImageView != null
                        if (hasPreviewFallback) {
                            streamImageView.alpha = 0f
                            previewImageView.visibility = ImageView.VISIBLE
                        }
                        updatePlaybackState(
                            status = PlaybackStatus.Error,
                            isPlaying = false,
                            errorMessage = if (hasPreviewFallback) {
                                getString(R.string.snapshot_fallback_after_video_error, message)
                            } else {
                                message
                            }
                        )
                        errorTextView?.text = getString(R.string.snapshot_unavailable)
                        errorTextView?.visibility = if (hasPreviewFallback) {
                            TextView.GONE
                        } else {
                            TextView.VISIBLE
                        }
                        AppLog.error("MJPEG stream failed: $message", error)
                    }
                }
            }.apply { start() }
        }

        private fun readJpegFrame(stream: BufferedInputStream): ByteArray? {
            val frame = ByteArrayOutputStream()
            var previous = -1
            var inFrame = false

            while (mjpegRunning) {
                val current = stream.read()
                if (current == -1) {
                    return null
                }

                if (!inFrame) {
                    if (previous == JPEG_MARKER && current == JPEG_START_MARKER) {
                        frame.reset()
                        frame.write(JPEG_MARKER)
                        frame.write(JPEG_START_MARKER)
                        inFrame = true
                    }
                } else {
                    frame.write(current)
                    if (frame.size() > MAX_MJPEG_FRAME_BYTES) {
                        throw IOException(
                            getString(
                                R.string.error_mjpeg_frame_too_large,
                                MAX_MJPEG_FRAME_BYTES
                            )
                        )
                    }
                    if (previous == JPEG_MARKER && current == JPEG_END_MARKER) {
                        return frame.toByteArray()
                    }
                }
                previous = current
            }
            return null
        }

        private fun addSnapshotView(
            root: FrameLayout,
            imageUrl: String,
            updateStateOnLoad: Boolean
        ): ImageView {
            val imageView = ImageView(ctx).apply {
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
                adjustViewBounds = true
                scaleType = ImageView.ScaleType.FIT_CENTER
                setBackgroundColor(android.graphics.Color.BLACK)
            }
            root.addView(imageView)

            Thread {
                runCatching {
                    val connection = URL(imageUrl).openConnection().apply {
                        connectTimeout = SNAPSHOT_CONNECT_TIMEOUT_MS
                        readTimeout = SNAPSHOT_READ_TIMEOUT_MS
                    }
                    connection.getInputStream().use { stream ->
                        BitmapFactory.decodeStream(stream)
                            ?: error(getString(R.string.error_snapshot_unsupported_image))
                    }
                }.onSuccess { bitmap ->
                    mainHandler.post {
                        fitToContent(bitmap.width.toFloat(), bitmap.height.toFloat())
                        imageView.setImageBitmap(bitmap)
                        if (updateStateOnLoad) {
                            updatePlaybackState(
                                status = PlaybackStatus.Ready,
                                isPlaying = false,
                                errorMessage = null
                            )
                        }
                    }
                }.onFailure { error ->
                    mainHandler.post {
                        val message = error.message ?: getString(R.string.error_unknown_snapshot)
                        if (updateStateOnLoad) {
                            updatePlaybackState(
                                status = PlaybackStatus.Error,
                                isPlaying = false,
                                errorMessage = message
                            )
                            errorTextView?.text = getString(R.string.snapshot_unavailable)
                            errorTextView?.visibility = TextView.VISIBLE
                        }
                        AppLog.error("Snapshot load failed: $message", error)
                    }
                }
            }.start()
            return imageView
        }

        /** What gets the remote first: the video, so OK can make it full screen. */
        fun focusTarget(): View? = mediaContainerView?.takeIf { it.isFocusable }
            ?: actionButtons.firstOrNull()?.root

        /**
         * The video can be selected with the remote: OK makes it fill the screen (and back),
         * Down goes to the door button. Back from full screen returns to the popups; otherwise it closes every popup.
         */
        private fun makeVideoSelectable(media: FrameLayout) {
            media.isFocusable = true
            media.isFocusableInTouchMode = true
            media.foreground = StateListDrawable().apply {
                addState(
                    intArrayOf(android.R.attr.state_focused),
                    GradientDrawable().apply {
                        setColor(Color.TRANSPARENT)
                        setStroke(
                            SELECTED_VIDEO_STROKE_PX,
                            parseColorOrDefault(buttonStyle.accentColor, DEFAULT_ACCENT_COLOR)
                        )
                    }
                )
                addState(intArrayOf(), GradientDrawable().apply { setColor(Color.TRANSPARENT) })
            }
            media.setOnClickListener { setExpanded(!expanded) }
            media.setOnFocusChangeListener { _, hasFocus ->
                if (hasFocus) markSelected(this@Popup)
            }
            media.setOnKeyListener { _, keyCode, event ->
                when (keyCode) {
                    KeyEvent.KEYCODE_BACK -> {
                        if (event.action == KeyEvent.ACTION_UP) {
                            if (expanded) {
                                // Back from full screen returns to the popups as they were.
                                setExpanded(false)
                            } else {
                                AppLog.playbackStop(reason = "overlay_back_pressed")
                                closeAll()
                            }
                        }
                        true
                    }
                    KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
                    KeyEvent.KEYCODE_DPAD_UP -> {
                        if (event.action == KeyEvent.ACTION_DOWN && !expanded) {
                            neighbourPopup(this@Popup, keyCode)?.let { focusPopup(it) }
                        }
                        true
                    }
                    KeyEvent.KEYCODE_DPAD_DOWN -> {
                        // Down goes to this popup's door button; without one, to the popup below.
                        if (actionButtons.isNotEmpty()) {
                            false
                        } else {
                            if (event.action == KeyEvent.ACTION_DOWN && !expanded) {
                                neighbourPopup(this@Popup, keyCode)?.let { focusPopup(it) }
                            }
                            true
                        }
                    }
                    else -> false
                }
            }
        }

        /** Fill the whole screen with this popup (buttons stay along the bottom), or shrink back. */
        fun setExpanded(value: Boolean) {
            if (value == expanded) return
            val view = overlayView ?: return
            val params = mediaParams ?: return
            val media = mediaContainerView ?: return
            if (value) {
                normalParams = WindowManager.LayoutParams().also { it.copyFrom(params) }
                params.width = WindowManager.LayoutParams.MATCH_PARENT
                params.height = WindowManager.LayoutParams.MATCH_PARENT
                params.x = 0
                params.y = 0
                params.gravity = Gravity.TOP or Gravity.START
                media.layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
                )
            } else {
                normalParams?.let { saved ->
                    params.width = saved.width
                    params.height = saved.height
                    params.x = saved.x
                    params.y = saved.y
                    params.gravity = saved.gravity
                }
                media.layoutParams = mediaLayoutParams()
            }
            expanded = value
            runCatching { windowManager.updateViewLayout(view, params) }
            onPopupExpanded(this, value)
            media.post { media.requestFocus() }
        }

        /** Dimmed while another camera has the remote. */
        fun setDimmed(dimmed: Boolean) {
            if (closing) return
            val target = if (dimmed) UNSELECTED_ALPHA else 1f
            listOfNotNull(overlayView, textOverlayView).forEach { view ->
                view.animate().alpha(target).setDuration(SELECT_ANIMATION_MS).start()
            }
        }

        fun setHidden(hidden: Boolean) {
            val visibility = if (hidden) View.INVISIBLE else View.VISIBLE
            overlayView?.visibility = visibility
            textOverlayView?.visibility = visibility
        }

        /**
         * Slide to another slot and grow or shrink to match it, animated. Used when a
         * popup beside this one closes.
         */
        fun moveTo(slot: Int, compact: Boolean, grid: Boolean, force: Boolean = false) {
            if (!force && slot == this.slot && compact == this.compact && grid == this.grid) return
            val view = overlayView
            val params = mediaParams
            if (view == null || params == null || expanded) {
                this.slot = slot
                this.compact = compact
                this.grid = grid
                normalParams?.let { saved ->
                    saved.x = slotX()
                    saved.y = slotY()
                    saved.width = overlayWidth()
                    if (saved.height > 0) {
                        saved.height = if (textOverlayView != null) mediaHeightPx() else overlayHeight()
                    }
                }
                return
            }
            val media = mediaContainerView
            val mediaFixed = (media?.layoutParams?.height ?: 0) > 0
            val windowFixed = params.height > 0
            val fromWidth = params.width
            val fromX = params.x
            val fromY = params.y
            val fromHeight = if (mediaFixed) media!!.layoutParams.height else params.height
            this.slot = slot
            this.compact = compact
            this.grid = grid
            val toWidth = overlayWidth()
            val toX = slotX()
            val toY = slotY()
            val toHeight = if (mediaFixed) mediaHeightPx() else if (windowFixed) {
                if (textOverlayView != null) mediaHeightPx() else overlayHeight()
            } else {
                fromHeight
            }
            ValueAnimator.ofFloat(0f, 1f).apply {
                duration = RESIZE_MS
                addUpdateListener { animator ->
                    if (overlayView == null) return@addUpdateListener
                    val f = animator.animatedFraction
                    fun lerp(from: Int, to: Int): Int = from + ((to - from) * f).toInt()
                    params.width = lerp(fromWidth, toWidth)
                    params.x = lerp(fromX, toX)
                    params.y = lerp(fromY, toY)
                    if (mediaFixed) {
                        media!!.layoutParams = media.layoutParams.apply {
                            height = lerp(fromHeight, toHeight)
                        }
                    } else if (windowFixed) {
                        params.height = lerp(fromHeight, toHeight)
                    }
                    runCatching { windowManager.updateViewLayout(view, params) }
                    moveFooter(params)
                }
                start()
            }
        }

        /**
         * The camera's picture size is known: lay the popups out again so this one is as
         * tall as its picture needs and the whole frame shows.
         */
        fun fitToContent(width: Float, height: Float) {
            if (width <= 0f || height <= 0f || closing) return
            val aspect = width / height
            val previous = contentAspect
            if (previous != null && kotlin.math.abs(previous - aspect) < ASPECT_TOLERANCE) return
            contentAspect = aspect
            relayout()
        }

        /** Width of this popup when it's the first (full-size) one. */
        fun fullWidth(): Int = style.width ?: if (streamType == StreamType.Notification) {
            NOTIFICATION_WIDTH_PX
        } else {
            OVERLAY_WIDTH_PX
        }

        /** Video height at [width]: what the picture's shape needs, or the usual size. */
        fun naturalMediaHeight(width: Int, compact: Boolean): Int {
            val fixedHeight = !compact && style.height != null
            val aspect = contentAspect
            if (aspect == null || fixedHeight || streamType == StreamType.Notification) {
                return if (compact) COMPACT_HEIGHT_PX else OVERLAY_HEIGHT_PX
            }
            return (width / aspect).toInt().coerceAtLeast(MIN_MEDIA_HEIGHT_PX)
        }

        /** Room the title, text and door button take besides the video. */
        fun footerHeightEstimate(): Int {
            textOverlayView?.height?.takeIf { it > 0 }?.let { return it }
            val view = overlayView
            val media = mediaContainerView
            if (view != null && media != null && view.height > 0 && media.height > 0) {
                // Taken mid-resize the two heights can disagree, so keep the largest seen.
                measuredFooterPx = maxOf(measuredFooterPx, view.height - media.height)
            }
            if (measuredFooterPx > 0) return measuredFooterPx
            if (streamType == StreamType.Notification) {
                return view?.height?.takeIf { it > 0 } ?: FOOTER_ALLOWANCE_PX
            }
            return if (showNotification || actions.isNotEmpty()) FOOTER_ALLOWANCE_PX else 0
        }

        /** Move and resize to where [relayout] put this popup (animated once it's on screen). */
        fun place(
            slot: Int,
            compact: Boolean,
            grid: Boolean,
            x: Int,
            y: Int,
            width: Int,
            mediaHeight: Int
        ) {
            layoutX = x
            layoutY = y
            layoutWidth = width
            layoutMediaHeight = mediaHeight
            if (overlayView == null) {
                this.slot = slot
                this.compact = compact
                this.grid = grid
                return
            }
            moveTo(slot, compact, grid, force = true)
        }

        /** Keep a separate text footer window lined up under (or over) the video. */
        private fun moveFooter(media: WindowManager.LayoutParams) {
            val footer = textOverlayView ?: return
            val params = footerParams ?: return
            params.width = media.width
            params.x = media.x
            if (!isBottomPosition()) {
                params.y = OVERLAY_MARGIN_PX + media.height
            }
            runCatching { windowManager.updateViewLayout(footer, params) }
        }

        /** Fade to transparent, then [done] (which removes the popup). */
        fun fadeOut(done: () -> Unit) {
            closing = true
            autoCloseHandler.removeCallbacksAndMessages(null)
            val views = listOfNotNull(overlayView, textOverlayView)
            if (views.isEmpty()) return done()
            var remaining = views.size
            views.forEach { view ->
                view.animate().alpha(0f).setDuration(FADE_OUT_MS).withEndAction {
                    remaining -= 1
                    if (remaining == 0) finishFade(views, done)
                }.start()
            }
        }

        /**
         * Once faded, make sure nothing can be drawn again before the windows go: stop the
         * video, hide the views and make the windows themselves fully transparent, then
         * remove them on a later frame. Removing a window that's still showing video can
         * flash its last frame back on screen.
         */
        private fun finishFade(views: List<View>, done: () -> Unit) {
            player?.let { exoPlayer ->
                exoPlayer.playWhenReady = false
                exoPlayer.clearVideoSurface()
            }
            mjpegRunning = false
            views.forEach { view ->
                view.alpha = 0f
                view.visibility = View.INVISIBLE
                val params = view.layoutParams as? WindowManager.LayoutParams ?: return@forEach
                params.alpha = 0f
                runCatching { windowManager.updateViewLayout(view, params) }
            }
            serviceHandler.postDelayed({ done() }, WINDOW_REMOVE_DELAY_MS)
        }

        /** Removes this popup's windows and stops its video. */
        fun remove() {
            autoCloseHandler.removeCallbacksAndMessages(null)
            mainHandler.removeCallbacksAndMessages(null)
            actionButtons.clear()
            armedActionId = null
            mjpegRunning = false
            mjpegThread?.interrupt()
            mjpegThread = null
            overlayView?.let { view ->
                runCatching { windowManager.removeView(view) }
            }
            textOverlayView?.let { view ->
                runCatching { windowManager.removeView(view) }
            }
            overlayView = null
            textOverlayView = null
            errorTextView = null
            mediaContainerView = null
            player?.release()
            player = null
            AppLog.playbackStop(reason = "overlay_popup_closed")
        }

        private fun updatePlaybackState(
            status: PlaybackStatus,
            isPlaying: Boolean,
            errorMessage: String?
        ) {
            // The receiver reports one display; report the newest popup.
            if (popups.lastOrNull() !== this) return
            ReceiverRuntimeState.update(
                ReceiverPlaybackSnapshot(
                    status = status,
                    isPlaying = isPlaying,
                    mode = ReceiverPlaybackMode.Overlay,
                    title = title,
                    url = url,
                    previewUrl = previewUrl,
                    fallbackUrl = fallbackUrl,
                    fallbackStreamType = fallbackStreamType?.wireName,
                    streamType = streamType.wireName,
                    errorMessage = errorMessage
                )
            )
        }

        private fun scheduleAutoClose() {
            autoCloseHandler.removeCallbacksAndMessages(null)
            val duration = durationSeconds ?: return
            autoCloseHandler.postDelayed({ closePopup(this) }, duration * 1_000L)
        }

        fun overlayGravity(): Int = overlayGravityFor(style.position)

        private fun isBottomPosition(): Boolean =
            style.position == NotificationPosition.BottomRight ||
                style.position == NotificationPosition.BottomLeft

        fun overlayWidth(): Int =
            layoutWidth ?: if (compact) {
                COMPACT_WIDTH_PX
            } else {
                style.width ?: if (streamType == StreamType.Notification) {
                    NOTIFICATION_WIDTH_PX
                } else {
                    OVERLAY_WIDTH_PX
                }
            }

        /** Height of the video area when the popup isn't given an explicit size. */
        private fun mediaHeightPx(): Int =
            layoutMediaHeight ?: if (compact) COMPACT_HEIGHT_PX else OVERLAY_HEIGHT_PX

        /** Distance from the screen edge: popups sit side by side, one per slot. */
        fun slotX(): Int =
            layoutX ?: if (grid) {
                OVERLAY_MARGIN_PX + (slot % GRID_COLUMNS) * (COMPACT_WIDTH_PX + SLOT_GAP_PX)
            } else {
                OVERLAY_MARGIN_PX + (0 until slot).sumOf { SLOT_WIDTHS_PX[it] + SLOT_GAP_PX }
            }

        /** Distance from the top (or bottom) edge: the second grid row sits below the first. */
        fun slotY(): Int =
            layoutY ?: OVERLAY_MARGIN_PX

        private fun overlayHeight(): Int =
            (if (compact) null else style.height) ?: if (streamType == StreamType.Notification) {
                WindowManager.LayoutParams.WRAP_CONTENT
            } else if (showNotification || actions.isNotEmpty()) {
                WindowManager.LayoutParams.WRAP_CONTENT
            } else {
                mediaHeightPx()
            }

        private fun mediaLayoutParams(): LinearLayout.LayoutParams =
            if ((showNotification || actions.isNotEmpty()) && (compact || style.height == null)) {
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    mediaHeightPx()
                )
            } else {
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    0,
                    1f
                )
            }
    }

    /**
     * Pause or quiet whatever is playing while the popup is up. Taking transient
     * audio focus makes well-behaved apps (Netflix, YouTube, Plex, ...) pause or
     * duck, and resume on their own when the focus is given back once the last popup closes.
     */
    private fun requestMediaFocus(mediaFocus: String) {
        if (mediaFocus == MEDIA_FOCUS_MUTE) {
            muteMediaForPopup()
            return
        }
        if (mediaFocus == MEDIA_FOCUS_NONE || Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        if (audioFocusRequest != null) return
        val audioManager = getSystemService(AUDIO_SERVICE) as? AudioManager ?: return
        val gain = if (mediaFocus == MEDIA_FOCUS_DUCK) {
            AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
        } else {
            AudioManager.AUDIOFOCUS_GAIN_TRANSIENT
        }
        val request = AudioFocusRequest.Builder(gain)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
            )
            .setOnAudioFocusChangeListener { }
            .build()
        runCatching { audioManager.requestAudioFocus(request) }
            .onSuccess { audioFocusRequest = request }
            .onFailure { AppLog.error("Could not pause playback for the popup", it) }
    }

    /**
     * Mute the TV's media volume while the popup is up. Only unmuted again in
     * [unmuteMediaAfterPopup] if it was this popup that muted it, so a TV the viewer
     * had muted stays muted.
     */
    private fun muteMediaForPopup() {
        if (mutedMediaForPopup) return
        val audioManager = getSystemService(AUDIO_SERVICE) as? AudioManager ?: return
        runCatching {
            if (!audioManager.isStreamMute(AudioManager.STREAM_MUSIC)) {
                audioManager.adjustStreamVolume(
                    AudioManager.STREAM_MUSIC,
                    AudioManager.ADJUST_MUTE,
                    0,
                )
                mutedMediaForPopup = true
            }
        }.onFailure { AppLog.error("Could not mute playback for the popup", it) }
    }

    private fun unmuteMediaAfterPopup() {
        if (!mutedMediaForPopup) return
        mutedMediaForPopup = false
        val audioManager = getSystemService(AUDIO_SERVICE) as? AudioManager ?: return
        runCatching {
            audioManager.adjustStreamVolume(
                AudioManager.STREAM_MUSIC,
                AudioManager.ADJUST_UNMUTE,
                0,
            )
        }.onFailure { AppLog.error("Could not unmute playback after the popup", it) }
    }

    private fun abandonMediaFocus() {
        unmuteMediaAfterPopup()
        val request = audioFocusRequest ?: return
        audioFocusRequest = null
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val audioManager = getSystemService(AUDIO_SERVICE) as? AudioManager ?: return
        runCatching { audioManager.abandonAudioFocusRequest(request) }
    }

    companion object {
        const val ACTION_SHOW = "com.hatvpip.receiver.action.SHOW_OVERLAY"
        const val ACTION_STOP = "com.hatvpip.receiver.action.STOP_OVERLAY"
        const val ACTION_CLOSE_POPUP = "com.hatvpip.receiver.action.CLOSE_OVERLAY_POPUP"
        /** Popups shown at once; a new one past this closes the oldest. */
        const val MAX_POPUPS = 4
        /** From this many popups, they're laid out two by two. */
        private const val GRID_THRESHOLD = 4
        private const val GRID_COLUMNS = 2
        /** Room assumed for a popup's title and door button before it has been measured. */
        private const val FOOTER_ALLOWANCE_PX = 140
        /** How far another popup must be, in a direction, to count as "that way". */
        private const val NAVIGATION_SLACK_PX = 40
        private const val MAX_DIM_PERCENT = 80
        private const val FADE_IN_MS = 250L
        /** How long a popup takes to slide and grow into a freed-up place. */
        private const val RESIZE_MS = 400L
        /** Outline around the camera that has the remote. */
        private const val SELECTED_VIDEO_STROKE_PX = 8
        /** How faded the other popups are while one camera is selected. */
        private const val UNSELECTED_ALPHA = 0.55f
        private const val SELECT_ANIMATION_MS = 150L
        /** Wait a couple of frames after hiding a faded popup before removing its window. */
        private const val WINDOW_REMOVE_DELAY_MS = 50L
        /** Popups fade from opaque to transparent over this long when they close. */
        private const val FADE_OUT_MS = 1_500L
        /** What was playing resumes this long before the fade-out finishes. */
        private const val RESUME_BEFORE_FADE_END_MS = 1_000L
        private const val COMPACT_WIDTH_PX = 480
        private const val COMPACT_HEIGHT_PX = 270
        private const val SLOT_GAP_PX = 24
        /** Widest each slot can be (first full size, the rest compact). */
        private val SLOT_WIDTHS_PX = intArrayOf(640, COMPACT_WIDTH_PX, COMPACT_WIDTH_PX)
        private const val OVERLAY_WIDTH_PX = 640
        private const val OVERLAY_HEIGHT_PX = 360
        private const val MIN_MEDIA_HEIGHT_PX = 120
        private const val ASPECT_TOLERANCE = 0.02f
        private const val MIN_FOOTER_HEIGHT_PX = 1
        private const val NOTIFICATION_WIDTH_PX = 512
        private const val NOTIFICATION_CORNER_RADIUS_PX = 18f
        private const val OVERLAY_BACKGROUND_BLUR_RADIUS_PX = 28
        private const val TEXT_GLASS_STROKE_PX = 1
        private const val TEXT_GLASS_STROKE_COLOR = 0x44FFFFFF
        private const val OVERLAY_MARGIN_PX = 48
        private const val DEFAULT_BACKGROUND_COLOR = "#B30F0E0E"
        private const val MJPEG_CONNECT_TIMEOUT_MS = 5_000
        private const val MJPEG_READ_TIMEOUT_MS = 5_000
        private const val SNAPSHOT_CONNECT_TIMEOUT_MS = 5_000
        private const val SNAPSHOT_READ_TIMEOUT_MS = 5_000
        private const val MAX_MJPEG_FRAME_BYTES = 8 * 1024 * 1024
        private const val JPEG_MARKER = 0xFF
        private const val JPEG_START_MARKER = 0xD8
        private const val JPEG_END_MARKER = 0xD9
        private val DEFAULT_BACKGROUND_COLOR_INT = 0xB30F0E0E.toInt()
        private const val ACTION_BAR_PADDING_PX = 16
        private const val ACTION_BUTTON_GAP_PX = 16
        private const val ACTION_BUTTON_H_PADDING_PX = 20
        private const val ACTION_BUTTON_V_PADDING_PX = 14
        private const val ACTION_FOCUSED_STROKE_PX = 3
        private const val ACTION_CONFIRM_WINDOW_MS = 3_000L
        private const val ACTION_SUCCESS_CLOSE_DELAY_MS = 1_500L
        private const val ACTION_FAILED_RESET_MS = 3_000L
        private const val ACTION_FAILED_CLOSE_DELAY_MS = 10_000L
        private const val ACTION_TIMEOUT_MS = 30_000
        private const val FOLLOW_UP_CLOSE_DELAY_MS = 15 * 60 * 1_000L
        private const val BADGE_SIZE_PX = 40
        private const val BADGE_GAP_PX = 14
        private const val BADGE_ALPHA = 0x33
        private const val PILL_RADIUS_PX = 999f
        private const val IDLE_OUTLINE_COLOR = 0x22FFFFFF
        private val DEFAULT_ACCENT_COLOR = 0xFF03A9F4.toInt()
        private val DEFAULT_BUTTON_COLOR = 0xEB1C1C1C.toInt()
    }
}

internal fun iconGlyph(icon: String?): String? =
    when (icon?.trim()?.lowercase()?.removePrefix("mdi:")) {
        null, "" -> null
        "unlock", "lock-open", "lock-open-variant" -> "\uD83D\uDD13"
        "lock", "lock-outline" -> "\uD83D\uDD12"
        "garage", "garage-open", "garage-variant", "car" -> "\uD83D\uDE97"
        "garage-close", "garage-lock" -> "\u2B07\uFE0F"
        "door", "door-open", "door-close", "door-closed" -> "\uD83D\uDEAA"
        "light", "lightbulb" -> "\uD83D\uDCA1"
        "bell", "doorbell" -> "\uD83D\uDD14"
        else -> icon?.takeIf { it.codePointCount(0, it.length) <= 2 }
    }

internal fun overlayGravityFor(position: NotificationPosition): Int =
    when (position) {
        NotificationPosition.TopRight -> Gravity.TOP or Gravity.END
        NotificationPosition.TopLeft -> Gravity.TOP or Gravity.START
        NotificationPosition.BottomRight -> Gravity.BOTTOM or Gravity.END
        NotificationPosition.BottomLeft -> Gravity.BOTTOM or Gravity.START
    }

private fun parseColorOrDefault(value: String, defaultColor: Int): Int =
    runCatching { Color.parseColor(value) }.getOrDefault(defaultColor)

private fun Int.toPlaybackStatus(): PlaybackStatus =
    when (this) {
        Player.STATE_BUFFERING -> PlaybackStatus.Buffering
        Player.STATE_READY -> PlaybackStatus.Ready
        Player.STATE_ENDED -> PlaybackStatus.Ended
        Player.STATE_IDLE -> PlaybackStatus.Idle
        else -> PlaybackStatus.Idle
    }

private fun PlaybackException.toDisplayMessage(): String =
    "$errorCodeName: ${message ?: "unknown playback error"}"

private fun PlaybackException.toOverlayMessage(context: android.content.Context): String =
    when (errorCode) {
        PlaybackException.ERROR_CODE_DECODER_INIT_FAILED ->
            context.getString(R.string.error_unsupported_video_stream)
        else -> context.getString(R.string.error_playback_error_code, errorCodeName)
    }
