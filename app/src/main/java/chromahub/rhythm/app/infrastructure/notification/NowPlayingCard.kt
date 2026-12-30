package chromahub.rhythm.app.infrastructure.notification

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.RemoteViews
import androidx.core.app.NotificationCompat
import androidx.core.graphics.ColorUtils
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.palette.graphics.Palette
import chromahub.rhythm.app.R
import chromahub.rhythm.app.infrastructure.service.MediaPlaybackService
import coil.Coil
import coil.request.ImageRequest
import coil.request.SuccessResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Draws the large "now playing" card as a second notification, next to the media3
 * MediaStyle notification that System UI turns into the system media player.
 *
 * The media3 notification is left untouched: it is what keeps the lock screen,
 * Bluetooth and headset controls alive. This card is additive, so the shade shows
 * both. It follows the Android 17 media player layout as closely as RemoteViews
 * allows: full-bleed artwork, title over the art, a large accent play button and a
 * thin progress line with shuffle and repeat.
 */
class NowPlayingCard(
    private val context: Context,
    private val playerProvider: () -> Player?,
    private val openAppIntent: PendingIntent?,
    private val scope: CoroutineScope,
) {
    companion object {
        private const val TAG = "NowPlayingCard"
        const val CHANNEL_ID = "MusikNowPlayingCard"
        const val NOTIFICATION_ID = 1003

        // Kept small on purpose: the whole RemoteViews is re-parceled on every update,
        // so a huge artwork bitmap would be copied through the binder on each tick.
        private const val ART_WIDTH = 560
        private const val ART_HEIGHT = 180
        private const val TICK_MS = 5000L
        private const val SLIDER_HEIGHT_DP = 20f
        private const val WAVE_AMPLITUDE_DP = 4f
        private const val WAVE_WAVELENGTH_DP = 40f
        private const val STROKE_WIDTH_DP = 5f
        private const val THUMB_RADIUS_DP = 8f
        private val DEFAULT_ACCENT = 0xFF6750A4.toInt()
        private val DARK_ON_ACCENT = 0xFF1B1B1F.toInt()
    }

    private val notificationManager = context.getSystemService(NotificationManager::class.java)
    private val handler = Handler(Looper.getMainLooper())

    private var views: RemoteViews? = null
    private var artworkKey: String? = null
    private var accentColor: Int = DEFAULT_ACCENT
    private var onAccentColor: Int = Color.WHITE
    private var iconKey: String? = null
    private var artworkJob: Job? = null
    private var posted = false
    private var ticking = false
    private var placeholder: Bitmap? = null

    private val ticker = object : Runnable {
        override fun run() {
            val player = playerProvider()
            if (player == null || !player.isPlaying) {
                ticking = false
                return
            }
            views?.let { patchProgress(it, player) }
            post()
            handler.postDelayed(this, TICK_MS)
        }
    }

    fun createChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            context.getString(R.string.np_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = context.getString(R.string.np_channel_description)
            setShowBadge(false)
            enableVibration(false)
            setSound(null, null)
        }
        runCatching { notificationManager.createNotificationChannel(channel) }
            .onFailure { Log.w(TAG, "Could not create card channel", it) }
    }

    /** Re-reads the player and repaints the card. Safe to call on every player event. */
    fun refresh() {
        val player = playerProvider()
        val item = player?.currentMediaItem
        if (player == null || item == null) {
            stop()
            return
        }
        val metadata = item.mediaMetadata
        val title = metadata.title?.toString()?.takeIf { it.isNotBlank() }
            ?: context.getString(R.string.np_unknown_title)
        val artist = metadata.artist?.toString()?.takeIf { it.isNotBlank() }
            ?: metadata.albumTitle?.toString()?.takeIf { it.isNotBlank() }
            ?: context.getString(R.string.np_unknown_artist)

        val card = views ?: buildViews()
        card.setTextViewText(R.id.np_title, title)
        card.setTextViewText(R.id.np_artist, artist)
        patchPlayIcon(card, player.isPlaying)
        patchModes(card, player)
        patchProgress(card, player)
        post()

        val artUri = metadata.artworkUri?.toString()
        if (artUri != artworkKey) {
            artworkKey = artUri
            loadArtwork(artUri)
        }

        if (player.isPlaying) startTicking() else stopTicking()
    }

    fun stop() {
        stopTicking()
        artworkJob?.cancel()
        artworkJob = null
        views = null
        artworkKey = null
        iconKey = null
        if (posted) {
            runCatching { notificationManager.cancel(NOTIFICATION_ID) }
        }
        posted = false
    }

    // ---------------------------------------------------------------- views

    private fun buildViews(): RemoteViews {
        val card = RemoteViews(context.packageName, R.layout.notification_now_playing_card)
        card.setOnClickPendingIntent(R.id.np_play, serviceAction(MediaPlaybackService.ACTION_PLAY_PAUSE, 11))
        card.setOnClickPendingIntent(R.id.np_prev, serviceAction(MediaPlaybackService.ACTION_SKIP_PREVIOUS, 12))
        card.setOnClickPendingIntent(R.id.np_shuffle, serviceAction(MediaPlaybackService.ACTION_TOGGLE_SHUFFLE, 14))
        card.setOnClickPendingIntent(R.id.np_repeat, serviceAction(MediaPlaybackService.ACTION_TOGGLE_REPEAT, 15))
        openAppIntent?.let { card.setOnClickPendingIntent(R.id.np_art, it) }
        card.setImageViewBitmap(R.id.np_art, placeholderArt())
        views = card
        iconKey = null
        return card
    }

    private fun serviceAction(action: String, requestCode: Int): PendingIntent? = runCatching {
        val intent = Intent(context, MediaPlaybackService::class.java).setAction(action)
        PendingIntent.getService(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }.getOrNull()

    private fun patchProgress(card: RemoteViews, player: Player) {
        val duration = player.duration
        val progress = if (duration > 0 && duration != C.TIME_UNSET) {
            (player.currentPosition.toFloat() / duration.toFloat()).coerceIn(0f, 1f)
        } else {
            0f
        }
        card.setImageViewBitmap(R.id.np_progress, sliderBitmap(progress, player.isPlaying))
    }

    /**
     * The seek bar, drawn to match the in-app WaveSlider: 40dp wavelength, 4dp amplitude
     * while playing (flat when paused), 5dp round-capped stroke, 16dp thumb. RemoteViews
     * cannot animate, so this is one frame of that wave per notification update.
     */
    private fun sliderBitmap(progress: Float, playing: Boolean): Bitmap {
        val density = context.resources.displayMetrics.density
        val width = sliderWidthPx()
        val height = (SLIDER_HEIGHT_DP * density).toInt().coerceAtLeast(1)
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val midY = height / 2f
        val amplitude = if (playing) WAVE_AMPLITUDE_DP * density else 0f
        val wavelength = WAVE_WAVELENGTH_DP * density
        val thumbRadius = THUMB_RADIUS_DP * density
        val startX = thumbRadius
        val endX = (width - thumbRadius).coerceAtLeast(startX + 1f)
        val thumbX = startX + (endX - startX) * progress
        val track = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = STROKE_WIDTH_DP * density
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            color = 0x4DFFFFFF
        }
        val active = Paint(track).apply { color = 0xFFFFFFFF }
        drawWave(canvas, startX, endX, midY, amplitude, wavelength, track)
        canvas.save()
        canvas.clipRect(0f, 0f, thumbX, height.toFloat())
        drawWave(canvas, startX, endX, midY, amplitude, wavelength, active)
        canvas.restore()
        canvas.drawCircle(
            thumbX,
            midY,
            thumbRadius,
            Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFFFFF }
        )
        return bitmap
    }

    private fun drawWave(
        canvas: Canvas,
        startX: Float,
        endX: Float,
        midY: Float,
        amplitude: Float,
        wavelength: Float,
        paint: Paint,
    ) {
        val path = Path()
        var x = startX
        var first = true
        while (x < endX) {
            val y = (midY + amplitude * kotlin.math.sin(2.0 * Math.PI * ((x - startX) / wavelength))).toFloat()
            if (first) {
                path.moveTo(x, y)
                first = false
            } else {
                path.lineTo(x, y)
            }
            x += 2f
        }
        path.lineTo(
            endX,
            (midY + amplitude * kotlin.math.sin(2.0 * Math.PI * ((endX - startX) / wavelength))).toFloat()
        )
        canvas.drawPath(path, paint)
    }

    /** Width of the seek bar once the card has laid it out, worked out from the screen width. */
    private fun sliderWidthPx(): Int {
        val density = context.resources.displayMetrics.density
        val screen = context.resources.displayMetrics.widthPixels
        val card = screen - 2f * 16f * density
        val content = card - 2f * 14f * density
        val used = (20f + 10f + 10f + 20f + 12f + 20f) * density
        return (content - used).toInt().coerceAtLeast(1)
    }

    private fun patchModes(card: RemoteViews, player: Player) {
        card.setInt(R.id.np_shuffle, "setImageAlpha", if (player.shuffleModeEnabled) 255 else 110)
        card.setImageViewResource(
            R.id.np_repeat,
            if (player.repeatMode == Player.REPEAT_MODE_ONE) R.drawable.ic_repeat_one else R.drawable.ic_repeat
        )
        card.setInt(
            R.id.np_repeat,
            "setImageAlpha",
            if (player.repeatMode == Player.REPEAT_MODE_OFF) 110 else 255
        )
    }

    private fun patchPlayIcon(card: RemoteViews, isPlaying: Boolean) {
        val key = "$isPlaying:$accentColor"
        if (key == iconKey) return
        iconKey = key
        card.setImageViewBitmap(R.id.np_play, transportBitmap(isPlaying))
    }

    private fun post() {
        val card = views ?: return
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(context.getString(R.string.np_channel_name))
            .setCustomContentView(card)
            .setOngoing(true)
            .setShowWhen(false)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
        openAppIntent?.let { builder.setContentIntent(it) }
        runCatching { notificationManager.notify(NOTIFICATION_ID, builder.build()) }
            .onFailure { Log.w(TAG, "Could not post now playing card", it) }
        posted = true
    }

    // -------------------------------------------------------------- artwork

    private fun loadArtwork(uriString: String?) {
        artworkJob?.cancel()
        if (uriString.isNullOrBlank()) {
            applyArtwork(placeholderArt(), DEFAULT_ACCENT)
            return
        }
        artworkJob = scope.launch {
            val decoded = withContext(Dispatchers.IO) {
                runCatching {
                    val request = ImageRequest.Builder(context)
                        .data(Uri.parse(uriString))
                        .size(ART_WIDTH, ART_HEIGHT)
                        .allowHardware(false)
                        .build()
                    val result = Coil.imageLoader(context).execute(request)
                    (result as? SuccessResult)?.drawable?.let { drawableToBitmap(it) }
                }.getOrNull()
            }
            if (decoded == null) {
                Log.d(TAG, "No artwork available for $uriString")
                applyArtwork(placeholderArt(), DEFAULT_ACCENT)
                return@launch
            }
            val card = withContext(Dispatchers.Default) { cropForCard(decoded) }
            val accent = withContext(Dispatchers.Default) { extractAccent(card) }
            applyArtwork(card, accent)
        }
    }

    private fun applyArtwork(bitmap: Bitmap, accent: Int) {
        accentColor = accent
        onAccentColor = if (ColorUtils.calculateLuminance(accent) > 0.55) DARK_ON_ACCENT else Color.WHITE
        val card = views ?: return
        card.setImageViewBitmap(R.id.np_art, bitmap)
        iconKey = null
        patchPlayIcon(card, playerProvider()?.isPlaying == true)
        post()
    }

    private fun drawableToBitmap(drawable: Drawable): Bitmap? {
        if (drawable is BitmapDrawable) {
            drawable.bitmap?.let { return it }
        }
        val width = drawable.intrinsicWidth.coerceAtLeast(1)
        val height = drawable.intrinsicHeight.coerceAtLeast(1)
        if (width <= 1 || height <= 1) return null
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        drawable.setBounds(0, 0, width, height)
        drawable.draw(canvas)
        return bitmap
    }

    private fun cropForCard(source: Bitmap): Bitmap {
        val targetAspect = ART_WIDTH.toFloat() / ART_HEIGHT.toFloat()
        var width = source.width
        var height = source.height
        if (width.toFloat() / height > targetAspect) {
            width = (height * targetAspect).toInt()
        } else {
            height = (width / targetAspect).toInt()
        }
        width = width.coerceAtLeast(1)
        height = height.coerceAtLeast(1)
        val left = ((source.width - width) / 2).coerceAtLeast(0)
        val top = ((source.height - height) / 2).coerceAtLeast(0)
        val cropped = Bitmap.createBitmap(source, left, top, width, height)
        val scale = minOf(1f, ART_WIDTH.toFloat() / width)
        val scaled = if (scale < 1f) {
            Bitmap.createScaledBitmap(
                cropped,
                (width * scale).toInt().coerceAtLeast(1),
                (height * scale).toInt().coerceAtLeast(1),
                true
            )
        } else {
            cropped
        }
        val rounded = Bitmap.createBitmap(scaled.width, scaled.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(rounded)
        val radius = scaled.height * 0.13f
        val path = Path().apply {
            addRoundRect(
                RectF(0f, 0f, scaled.width.toFloat(), scaled.height.toFloat()),
                radius,
                radius,
                Path.Direction.CW
            )
        }
        canvas.clipPath(path)
        canvas.drawBitmap(scaled, 0f, 0f, Paint(Paint.ANTI_ALIAS_FLAG))
        return rounded
    }

    private fun extractAccent(bitmap: Bitmap): Int {
        val palette = runCatching { Palette.from(bitmap).generate() }.getOrNull()
        val swatch = palette?.vibrantSwatch
            ?: palette?.lightVibrantSwatch
            ?: palette?.mutedSwatch
            ?: palette?.dominantSwatch
        return swatch?.rgb ?: DEFAULT_ACCENT
    }

    private fun placeholderArt(): Bitmap {
        placeholder?.let { return it }
        val bitmap = Bitmap.createBitmap(ART_WIDTH, ART_HEIGHT, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.shader = android.graphics.LinearGradient(
            0f,
            0f,
            ART_WIDTH.toFloat(),
            ART_HEIGHT.toFloat(),
            intArrayOf(0xFF2A2A33.toInt(), 0xFF16161C.toInt()),
            null,
            android.graphics.Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 0f, ART_WIDTH.toFloat(), ART_HEIGHT.toFloat(), paint)
        placeholder = bitmap
        return bitmap
    }

    // ------------------------------------------------------------ transport

    private fun transportBitmap(isPlaying: Boolean): Bitmap {
        val size = dp(46)
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val centre = size / 2f
        canvas.drawCircle(
            centre,
            centre,
            centre,
            Paint(Paint.ANTI_ALIAS_FLAG).apply { color = accentColor }
        )
        val glyph = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = onAccentColor
            style = Paint.Style.FILL
        }
        val radius = size * 0.17f
        if (isPlaying) {
            val barWidth = size * 0.08f
            val gap = size * 0.07f
            canvas.drawRoundRect(
                RectF(centre - gap / 2f - barWidth, centre - radius, centre - gap / 2f, centre + radius),
                barWidth / 2f,
                barWidth / 2f,
                glyph
            )
            canvas.drawRoundRect(
                RectF(centre + gap / 2f, centre - radius, centre + gap / 2f + barWidth, centre + radius),
                barWidth / 2f,
                barWidth / 2f,
                glyph
            )
        } else {
            val path = Path().apply {
                moveTo(centre - radius * 0.72f, centre - radius)
                lineTo(centre + radius * 1.05f, centre)
                lineTo(centre - radius * 0.72f, centre + radius)
                close()
            }
            canvas.drawPath(path, glyph)
        }
        return bitmap
    }

    private fun dp(value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt().coerceAtLeast(1)

    // --------------------------------------------------------------- ticking

    private fun startTicking() {
        if (ticking) return
        ticking = true
        handler.postDelayed(ticker, TICK_MS)
    }

    private fun stopTicking() {
        if (!ticking) return
        ticking = false
        handler.removeCallbacks(ticker)
    }
}
