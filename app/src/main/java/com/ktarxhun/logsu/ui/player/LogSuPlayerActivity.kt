package com.ktarxhun.logsu.ui.player

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Bundle
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.annotation.OptIn
import androidx.exifinterface.media.ExifInterface
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color as ComposeColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.exp
import kotlin.math.sin
import androidx.compose.ui.viewinterop.AndroidView
import androidx.fragment.app.FragmentActivity
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.ktarxhun.logsu.LogSuApp
import com.ktarxhun.logsu.data.model.CallRecord
import com.ktarxhun.logsu.data.model.CallType
import com.ktarxhun.logsu.data.model.GuestEvent
import com.ktarxhun.logsu.data.model.GuestEventType
import com.ktarxhun.logsu.data.model.GuestSession
import com.ktarxhun.logsu.data.model.TouchEvent
import com.ktarxhun.logsu.root.RootShellManager
import com.ktarxhun.logsu.ui.FormatUtils
import com.ktarxhun.logsu.ui.LockScreen
import com.ktarxhun.logsu.ui.auth.AppSessionLock
import com.ktarxhun.logsu.ui.auth.AuthManager
import com.ktarxhun.logsu.ui.components.ConfirmDeleteDialog
import com.ktarxhun.logsu.ui.theme.*
import com.ktarxhun.logsu.util.GalleryExporter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class LogSuPlayerActivity : FragmentActivity() {

    companion object {
        const val EXTRA_RECORD_ID = "extra_record_id"
        const val EXTRA_GUEST_SESSION_ID = "extra_guest_session_id"
    }

    private var exoPlayer: ExoPlayer? = null
    private val channelProcessor = StereoChannelControlAudioProcessor()
    private var isPromptInFlight = false
    private var loadedMediaKey: String? = null

    @OptIn(UnstableApi::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)

        val recordId = intent.getLongExtra(EXTRA_RECORD_ID, -1L)
        val guestSessionId = intent.getLongExtra(EXTRA_GUEST_SESSION_ID, -1L)

        setContent {
            LogSuTheme {
                val isUnlocked = AppSessionLock.isUnlocked

                if (!isUnlocked) {
                    LockScreen(onUnlockClicked = { authenticate() })
                } else if (guestSessionId > 0) {
                    GuestSessionPlayerScreen(
                        sessionId = guestSessionId,
                        onBack = { finish() },
                        getExoPlayer = { initExoPlayer() },
                        getLoadedMediaKey = { loadedMediaKey },
                        setLoadedMediaKey = { loadedMediaKey = it },
                        channelProcessor = channelProcessor
                    )
                } else {
                    CallAudioPlayerScreen(
                        recordId = recordId,
                        onBack = { finish() },
                        getExoPlayer = { initExoPlayer() },
                        getLoadedMediaKey = { loadedMediaKey },
                        setLoadedMediaKey = { loadedMediaKey = it },
                        channelProcessor = channelProcessor
                    )
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        if (!AppSessionLock.isUnlocked && !isPromptInFlight) {
            authenticate()
        }
    }

    private fun authenticate() {
        if (isPromptInFlight || AppSessionLock.isUnlocked) return
        isPromptInFlight = true
        AuthManager.authenticate(
            activity = this,
            onSuccess = {
                isPromptInFlight = false
                AppSessionLock.unlock()
            },
            onError = { err ->
                isPromptInFlight = false
                if (err.isNotBlank()) {
                    Toast.makeText(this, err, Toast.LENGTH_SHORT).show()
                }
            }
        )
    }

    @OptIn(UnstableApi::class)
    private fun initExoPlayer(): ExoPlayer {
        return exoPlayer ?: run {
            val renderersFactory = object : DefaultRenderersFactory(this) {
                override fun buildAudioSink(
                    context: Context,
                    enableFloatOutput: Boolean,
                    enableAudioTrackPlaybackParams: Boolean
                ): AudioSink {
                    return DefaultAudioSink.Builder(context)
                        .setAudioProcessors(arrayOf(channelProcessor))
                        .setEnableFloatOutput(enableFloatOutput)
                        .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                        .build()
                }
            }
            val audioAttributes = AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_SPEECH)
                .build()
            ExoPlayer.Builder(this, renderersFactory)
                .setAudioAttributes(audioAttributes, true)
                .setHandleAudioBecomingNoisy(true)
                .build()
                .also {
                    exoPlayer = it
                }
        }
    }

    override fun onStop() {
        exoPlayer?.pause()
        super.onStop()
    }

    override fun onDestroy() {
        super.onDestroy()
        exoPlayer?.release()
        exoPlayer = null
    }
}

private fun togglePlayWithAutoRestart(exoPlayer: ExoPlayer) {
    if (exoPlayer.isPlaying) {
        exoPlayer.pause()
    } else {
        val dur = exoPlayer.duration
        if (exoPlayer.playbackState == Player.STATE_ENDED ||
            (dur > 0L && exoPlayer.currentPosition >= dur - 250L)
        ) {
            exoPlayer.seekTo(0L)
        }
        exoPlayer.play()
    }
}

private data class PlaybackUiState(
    val isPlaying: Boolean,
    val positionMs: Long,
    val durationMs: Long,
    val errorMessage: String? = null,
    val videoAspectRatio: Float = 1080f / 2400f
)

internal fun findActiveTouchesAt(
    sortedEvents: List<TouchEvent>,
    currentPlaybackMs: Long,
    windowMs: Long = 120L
): List<TouchEvent> {
    if (sortedEvents.isEmpty()) return emptyList()
    val minTs = currentPlaybackMs - windowMs
    val maxTs = currentPlaybackMs + windowMs

    // Ilk >= minTs olan konumu ikili arama ile bul (O(log N))
    var low = 0
    var high = sortedEvents.size
    while (low < high) {
        val mid = (low + high) ushr 1
        if (sortedEvents[mid].timestampMs < minTs) {
            low = mid + 1
        } else {
            high = mid
        }
    }

    // Her yuva (parmak) icin yalnizca o anki oynatma konumuna EN YAKIN tek DOWN olayini sec.
    // 16 ms ornekleme ile olusan ust uste binen halka yigini (iz) boylece parmak basina tek daireye iner.
    val bestPerSlot = HashMap<Int, TouchEvent>()
    val bestDeltaPerSlot = HashMap<Int, Long>()
    var idx = low
    while (idx < sortedEvents.size) {
        val ev = sortedEvents[idx]
        if (ev.timestampMs > maxTs) break
        if (ev.action == 0) {
            val delta = kotlin.math.abs(ev.timestampMs - currentPlaybackMs)
            val prev = bestDeltaPerSlot[ev.slot]
            if (prev == null || delta < prev) {
                bestDeltaPerSlot[ev.slot] = delta
                bestPerSlot[ev.slot] = ev
            }
        }
        idx++
    }
    return bestPerSlot.values.toList()
}

internal fun resolveNormalizedTouchPoint(touch: TouchEvent): Pair<Float, Float> {
    // Yeni kayitlar 0.0..1.0 normalize, eski kayitlar 0..1079 / 0..2399 piksel formatindadir.
    val isLegacyPixel = touch.x > 1.001f || touch.y > 1.001f
    val nx = if (isLegacyPixel) touch.x / 1079f else touch.x
    val ny = if (isLegacyPixel) touch.y / 2399f else touch.y
    return nx.coerceIn(0f, 1f) to ny.coerceIn(0f, 1f)
}

private fun ensureFileReadableForPlayback(file: File): Boolean {
    if (!file.exists()) return false
    if (file.canRead()) return true
    if (RootShellManager.isRootAvailable()) {
        RootShellManager.execute("chmod 666 ${RootShellManager.shellQuote(file.absolutePath)} 2>/dev/null")
    }
    return file.canRead()
}

private fun probeVideoDurationMs(videoFile: File): Long {
    val mmr = MediaMetadataRetriever()
    return try {
        mmr.setDataSource(videoFile.absolutePath)
        mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
    } catch (_: Exception) {
        0L
    } finally {
        runCatching { mmr.release() }
    }
}

private fun probeWavDurationMs(audioFile: File): Long {
    val info = GalleryExporter.readWavInfo(audioFile) ?: return 0L
    val bytesPerSec = info.sampleRate.toLong() * info.channels.toLong() * (info.bitsPerSample / 8L).coerceAtLeast(1L)
    return if (bytesPerSec > 0L) (info.dataSize * 1000L) / bytesPerSec else 0L
}

private fun decodeScaledOrientedBitmap(file: File, maxDimPx: Int = 720): Bitmap? {
    return runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        val rawW = bounds.outWidth
        val rawH = bounds.outHeight
        if (rawW <= 0 || rawH <= 0) return null

        var sampleSize = 1
        while ((rawW / sampleSize) > maxDimPx * 2 || (rawH / sampleSize) > maxDimPx * 2) {
            sampleSize *= 2
        }
        val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
        val decoded = BitmapFactory.decodeFile(file.absolutePath, decodeOpts) ?: return null

        val orientation = runCatching {
            ExifInterface(file.absolutePath).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL
            )
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

        val rotationDegrees = when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90f
            ExifInterface.ORIENTATION_ROTATE_180 -> 180f
            ExifInterface.ORIENTATION_ROTATE_270 -> 270f
            else -> 0f
        }
        if (rotationDegrees == 0f) return decoded

        val matrix = Matrix().apply { postRotate(rotationDegrees) }
        val rotated = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
        if (rotated !== decoded) decoded.recycle()
        rotated
    }.getOrNull()
}

@Composable
private fun rememberPlayerState(exoPlayer: ExoPlayer, pollIntervalMs: Long = 100L): State<PlaybackUiState> {
    val state = remember(exoPlayer) {
        val initialVideoSize = exoPlayer.videoSize
        val initialRatio = if (initialVideoSize.width > 0 && initialVideoSize.height > 0) {
            (initialVideoSize.width.toFloat() / initialVideoSize.height.toFloat()).coerceIn(0.35f, 1.8f)
        } else {
            1080f / 2400f
        }
        mutableStateOf(
            PlaybackUiState(
                isPlaying = exoPlayer.isPlaying,
                positionMs = exoPlayer.currentPosition.coerceAtLeast(0L),
                durationMs = exoPlayer.duration.takeIf { it > 0L } ?: 0L,
                errorMessage = null,
                videoAspectRatio = initialRatio
            )
        )
    }

    DisposableEffect(exoPlayer) {
        val listener = object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                state.value = state.value.copy(
                    isPlaying = isPlaying,
                    positionMs = exoPlayer.currentPosition.coerceAtLeast(0L),
                    durationMs = exoPlayer.duration.takeIf { it > 0L } ?: 0L,
                    errorMessage = if (isPlaying) null else state.value.errorMessage
                )
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                state.value = state.value.copy(
                    isPlaying = exoPlayer.isPlaying,
                    positionMs = exoPlayer.currentPosition.coerceAtLeast(0L),
                    durationMs = exoPlayer.duration.takeIf { it > 0L } ?: 0L,
                    errorMessage = if (playbackState == Player.STATE_READY) null else state.value.errorMessage
                )
            }

            override fun onPlayerError(error: PlaybackException) {
                state.value = state.value.copy(
                    isPlaying = false,
                    errorMessage = "Medya oynatılamadı (${error.errorCodeName})"
                )
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (videoSize.width > 0 && videoSize.height > 0) {
                    val ratio = (videoSize.width.toFloat() / videoSize.height.toFloat()).coerceIn(0.35f, 1.8f)
                    state.value = state.value.copy(videoAspectRatio = ratio)
                }
            }
        }
        exoPlayer.addListener(listener)
        onDispose { exoPlayer.removeListener(listener) }
    }

    LaunchedEffect(exoPlayer) {
        while (isActive) {
            val dur = exoPlayer.duration.takeIf { it > 0L } ?: 0L
            val pos = exoPlayer.currentPosition.coerceAtLeast(0L)
            val playing = exoPlayer.isPlaying
            val current = state.value
            if (current.isPlaying != playing || current.positionMs != pos || current.durationMs != dur) {
                state.value = current.copy(isPlaying = playing, positionMs = pos, durationMs = dur)
            }
            delay(if (playing) pollIntervalMs else 250L)
        }
    }

    return state
}

@OptIn(UnstableApi::class)
@Composable
fun CallAudioPlayerScreen(
    recordId: Long,
    onBack: () -> Unit,
    getExoPlayer: () -> ExoPlayer,
    getLoadedMediaKey: () -> String?,
    setLoadedMediaKey: (String?) -> Unit,
    channelProcessor: StereoChannelControlAudioProcessor
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var isExporting by remember { mutableStateOf(false) }
    var showDeleteConfirm by remember { mutableStateOf(false) }
    var record by remember { mutableStateOf<CallRecord?>(null) }
    var mediaMissingMessage by remember { mutableStateOf<String?>(null) }

    var micEnabled by remember { mutableStateOf(channelProcessor.leftEnabled) }
    var callerEnabled by remember { mutableStateOf(channelProcessor.rightEnabled) }
    var micGain by remember { mutableFloatStateOf(channelProcessor.leftGain) }
    var callerGain by remember { mutableFloatStateOf(channelProcessor.rightGain) }
    var audioChannels by remember { mutableIntStateOf(1) }
    var waveform by remember { mutableStateOf<WavWaveformExtractor.Waveform?>(null) }
    var exportingChannel by remember { mutableStateOf<GalleryExporter.ExportChannel?>(null) }

    val exoPlayer = remember { getExoPlayer() }

    LaunchedEffect(recordId) {
        val mediaKey = "call:$recordId"
        val isNewMedia = getLoadedMediaKey() != mediaKey
        if (isNewMedia) {
            channelProcessor.leftEnabled = true
            channelProcessor.rightEnabled = true
            channelProcessor.boostEnabled = false
            channelProcessor.leftGain = 1.0f
            channelProcessor.rightGain = 1.0f
            micEnabled = true
            callerEnabled = true
            micGain = 1.0f
            callerGain = 1.0f
        }
        waveform = null

        val rec = withContext(Dispatchers.IO) {
            LogSuApp.instance.repository.getCallRecordById(recordId)
        }
        record = rec
        val audioPath = rec?.audioFilePath
        if (audioPath.isNullOrBlank()) {
            mediaMissingMessage = "Ses dosyası yolu bulunamadı."
            return@LaunchedEffect
        }

        val file = File(audioPath)
        val readable = withContext(Dispatchers.IO) { ensureFileReadableForPlayback(file) }
        if (!readable) {
            mediaMissingMessage = if (file.exists()) {
                "Ses dosyası okunamıyor (izin hatası)."
            } else {
                "Ses dosyası cihazda bulunamadı."
            }
            return@LaunchedEffect
        }

        mediaMissingMessage = null
        val channels = withContext(Dispatchers.IO) {
            GalleryExporter.readWavInfo(file)?.channels ?: 1
        }
        audioChannels = channels
        waveform = withContext(Dispatchers.IO) { WavWaveformExtractor.extract(file) }
        if (isNewMedia) {
            val mediaItem = MediaItem.fromUri(Uri.fromFile(file))
            exoPlayer.setMediaItem(mediaItem)
            exoPlayer.prepare()
            setLoadedMediaKey(mediaKey)
        }
    }

    val isAmbient = record?.callType == CallType.AMBIENT_RECORDING

    Scaffold(
        containerColor = DarkBackground,
        topBar = {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(horizontal = 8.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Geri", tint = TextPrimary)
                }
                Spacer(modifier = Modifier.width(6.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = if (isAmbient) "Ses Kaydı #$recordId" else (record?.contactName ?: record?.phoneNumber ?: "Kayıt #$recordId"),
                        color = TextPrimary,
                        fontWeight = FontWeight.Bold,
                        fontSize = 16.sp,
                        maxLines = 1
                    )
                    Text(
                        text = record?.let { FormatUtils.formatShortDate(it.startTime) } ?: "",
                        color = TextSecondary,
                        fontSize = 12.sp
                    )
                }

                // Aramalar sekmesindeki gibi kompakt kucuk aksiyon butonlari
                val currentRecord = record
                if (currentRecord != null) {
                    if (!isAmbient) {
                        val locked = currentRecord.isLocked
                        IconButton(onClick = {
                            scope.launch {
                                val nextLocked = !locked
                                LogSuApp.instance.repository.setLockStatus(currentRecord.id, nextLocked)
                                record = currentRecord.copy(isLocked = nextLocked)
                            }
                        }) {
                            Icon(
                                imageVector = if (locked) Icons.Default.Lock else Icons.Default.LockOpen,
                                contentDescription = "Kilit",
                                tint = if (locked) AccentOrange else TextSecondary
                            )
                        }
                    }

                    IconButton(
                        enabled = !isExporting && !currentRecord.audioFilePath.isNullOrBlank(),
                        onClick = {
                            val audioPath = currentRecord.audioFilePath ?: return@IconButton
                            isExporting = true
                            scope.launch {
                                try {
                                    val title = if (isAmbient) "Ses Kaydı #${currentRecord.id}" else (currentRecord.contactName ?: currentRecord.phoneNumber)
                                    val subtitle = FormatUtils.formatShortDate(currentRecord.startTime)
                                    GalleryExporter.exportAudioAsVideoToGallery(
                                        context = context,
                                        audioFile = File(audioPath),
                                        title = title,
                                        subtitle = subtitle
                                    ) { _, _ -> }
                                } finally {
                                    isExporting = false
                                }
                            }
                        }
                    ) {
                        if (isExporting) {
                            CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp, color = AccentPrimary)
                        } else {
                            Icon(Icons.Default.Movie, contentDescription = "Videoya Kaydet", tint = AccentPrimary)
                        }
                    }

                    IconButton(onClick = { showDeleteConfirm = true }) {
                        Icon(Icons.Default.Delete, contentDescription = "Sil", tint = AccentRed.copy(alpha = 0.85f))
                    }
                }
            }
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp)
        ) {
            if (mediaMissingMessage != null) {
                Card(
                    shape = RoundedCornerShape(12.dp),
                    colors = CardDefaults.cardColors(containerColor = AccentRed.copy(alpha = 0.16f)),
                    modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp)
                ) {
                    Text(
                        text = mediaMissingMessage!!,
                        color = AccentRed,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(12.dp)
                    )
                }
            }

            val playerState by rememberPlayerState(exoPlayer, pollIntervalMs = 80L)
            val durationMs = playerState.durationMs
            val playFraction = if (durationMs > 0L) {
                (playerState.positionMs.toFloat() / durationMs).coerceIn(0f, 1f)
            } else 0f
            val isPlaying = playerState.isPlaying

            val exportSide: (GalleryExporter.ExportChannel) -> Unit = { ch ->
                val rec = record
                val audioPath = rec?.audioFilePath
                if (rec != null && !audioPath.isNullOrBlank()) {
                    exportingChannel = ch
                    scope.launch {
                        try {
                            val title = if (isAmbient) "Ses Kaydı #${rec.id}" else (rec.contactName ?: rec.phoneNumber)
                            val subtitle = FormatUtils.formatShortDate(rec.startTime)
                            GalleryExporter.exportAudioAsVideoToGallery(
                                context = context,
                                audioFile = File(audioPath),
                                title = title,
                                subtitle = subtitle,
                                channel = ch
                            ) { _, _ -> }
                        } finally {
                            exportingChannel = null
                        }
                    }
                }
            }

            val seekTo: (Float) -> Unit = { frac ->
                if (durationMs > 0L) exoPlayer.seekTo((frac * durationMs).toLong())
            }

            CallPlaybackCard(exoPlayer = exoPlayer, playerState = playerState)

            Spacer(modifier = Modifier.height(14.dp))

            val wf = waveform
            // Bu cihaz iki tarafi ayiramayip ayni sesi iki kanala kopyaladiysa (dual-mono),
            // yaniltici "Sen/Karsi Taraf" ayrimi yerine tek ses kutusu goster.
            val isDualMono = wf?.channelsIdentical == true
            if (!isAmbient && audioChannels >= 2 && !isDualMono) {
                // Stereo kayit: iki ayri dalga kutusu (Sen = Mikrofon, Karsi Taraf = kisi/numara).
                WaveformChannelCard(
                    label = "Sen",
                    sublabel = "Mikrofon",
                    accent = AccentPrimary,
                    envelope = wf?.left,
                    enabled = micEnabled,
                    gain = micGain,
                    playFraction = playFraction,
                    isPlaying = isPlaying,
                    exporting = exportingChannel == GalleryExporter.ExportChannel.LEFT_ONLY,
                    onToggle = {
                        micEnabled = !micEnabled
                        channelProcessor.leftEnabled = micEnabled
                    },
                    onGainChange = {
                        micGain = it
                        channelProcessor.leftGain = it
                    },
                    onSeek = seekTo,
                    onExport = { exportSide(GalleryExporter.ExportChannel.LEFT_ONLY) }
                )
                Spacer(modifier = Modifier.height(10.dp))
                WaveformChannelCard(
                    label = "Karşı Taraf",
                    sublabel = record?.contactName ?: record?.phoneNumber ?: "Bilinmeyen",
                    accent = AccentSecondary,
                    envelope = wf?.right ?: wf?.left,
                    enabled = callerEnabled,
                    gain = callerGain,
                    playFraction = playFraction,
                    isPlaying = isPlaying,
                    exporting = exportingChannel == GalleryExporter.ExportChannel.RIGHT_ONLY,
                    onToggle = {
                        callerEnabled = !callerEnabled
                        channelProcessor.rightEnabled = callerEnabled
                    },
                    onGainChange = {
                        callerGain = it
                        channelProcessor.rightGain = it
                    },
                    onSeek = seekTo,
                    onExport = { exportSide(GalleryExporter.ExportChannel.RIGHT_ONLY) }
                )
            } else {
                // Mono eski kayit, ses kaydi veya dual-mono (ayrismamis) stereo: tek dalga kutusu.
                val singleLabel = if (isAmbient) "Kayıt" else (record?.contactName ?: record?.phoneNumber ?: "Ses")
                val singleSublabel = if (!isAmbient && audioChannels >= 2 && isDualMono) {
                    "Tek ses (bu cihaz iki tarafı ayıramadı)"
                } else {
                    null
                }
                WaveformChannelCard(
                    label = singleLabel,
                    sublabel = singleSublabel,
                    accent = AccentPrimary,
                    envelope = wf?.left,
                    enabled = micEnabled,
                    gain = micGain,
                    playFraction = playFraction,
                    isPlaying = isPlaying,
                    exporting = exportingChannel == GalleryExporter.ExportChannel.ALL,
                    onToggle = {
                        micEnabled = !micEnabled
                        channelProcessor.leftEnabled = micEnabled
                    },
                    onGainChange = {
                        micGain = it
                        channelProcessor.leftGain = it
                    },
                    onSeek = seekTo,
                    onExport = { exportSide(GalleryExporter.ExportChannel.ALL) }
                )
            }
        }
    }

    if (showDeleteConfirm && record != null) {
        ConfirmDeleteDialog(
            title = if (isAmbient) "Ses Kaydını Sil" else "Arama Kaydını Sil",
            message = "Bu kayıt ve ses dosyası kalıcı olarak silinecek. Onaylıyor musunuz?",
            onConfirm = {
                val target = record!!
                showDeleteConfirm = false
                scope.launch {
                    try {
                        exoPlayer.stop()
                        LogSuApp.instance.repository.deleteCallRecord(target)
                        onBack()
                    } catch (e: Exception) {
                        Toast.makeText(context, "Dosya silinemedi, tekrar deneyin.", Toast.LENGTH_SHORT).show()
                    }
                }
            },
            onDismiss = { showDeleteConfirm = false }
        )
    }
}

@Composable
private fun CallPlaybackCard(exoPlayer: ExoPlayer, playerState: PlaybackUiState) {
    val isPlaying = playerState.isPlaying
    val currentPosMs = playerState.positionMs
    val durationMs = playerState.durationMs
    var isDragging by remember { mutableStateOf(false) }
    var dragFraction by remember { mutableFloatStateOf(0f) }

    val sliderValue = if (isDragging) {
        dragFraction
    } else if (durationMs > 0L) {
        (currentPosMs.toFloat() / durationMs).coerceIn(0f, 1f)
    } else {
        0f
    }
    val shownPosMs = if (isDragging && durationMs > 0L) (dragFraction * durationMs).toLong() else currentPosMs

    Card(
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = DarkSurface),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                text = "${FormatUtils.formatDurationMillis(shownPosMs)} / ${FormatUtils.formatDurationMillis(durationMs)}",
                color = TextPrimary,
                fontSize = 24.sp,
                fontWeight = FontWeight.Bold
            )

            if (playerState.errorMessage != null) {
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = playerState.errorMessage!!,
                    color = AccentRed,
                    fontSize = 12.sp
                )
            }

            Spacer(modifier = Modifier.height(12.dp))

            Slider(
                value = sliderValue,
                onValueChange = { frac ->
                    isDragging = true
                    dragFraction = frac.coerceIn(0f, 1f)
                },
                onValueChangeFinished = {
                    if (durationMs > 0L) {
                        exoPlayer.seekTo((dragFraction * durationMs).toLong())
                    }
                    isDragging = false
                },
                colors = SliderDefaults.colors(
                    thumbColor = AccentPrimary,
                    activeTrackColor = AccentPrimary,
                    inactiveTrackColor = BorderColor
                ),
                modifier = Modifier.fillMaxWidth()
            )

            Spacer(modifier = Modifier.height(10.dp))

            Row(
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(
                    onClick = { exoPlayer.seekTo((currentPosMs - 5000L).coerceAtLeast(0L)) },
                    modifier = Modifier.size(46.dp)
                ) {
                    Icon(Icons.Default.Replay5, contentDescription = "-5sn", tint = TextPrimary)
                }

                Spacer(modifier = Modifier.width(16.dp))

                FloatingActionButton(
                    onClick = { togglePlayWithAutoRestart(exoPlayer) },
                    containerColor = AccentPrimary,
                    contentColor = ComposeColor.White,
                    shape = CircleShape
                ) {
                    Icon(
                        imageVector = if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                        contentDescription = null,
                        modifier = Modifier.size(28.dp)
                    )
                }

                Spacer(modifier = Modifier.width(16.dp))

                IconButton(
                    onClick = { exoPlayer.seekTo((currentPosMs + 5000L).coerceAtMost(durationMs)) },
                    modifier = Modifier.size(46.dp)
                ) {
                    Icon(Icons.Default.Forward5, contentDescription = "+5sn", tint = TextPrimary)
                }
            }
        }
    }
}

/**
 * Tek bir ses kanalini (Sen / Karsi Taraf / mono Ses) gosteren etkilesimli dalga formu kutusu.
 * - Baslikta sustur/ac dugmesi, kanal adi ve o kanali tek basina videoya aktarma dugmesi.
 * - Konustukca canli titreyen dalga formu (oynarken calma kafasina yakin barlar nabiz gibi oynar).
 * - Dalga uzerine dokunup surukleyerek saniye atlama (onSeek 0f..1f).
 * - Altta o kanalin ses seviyesi (gain) kaydiragi (0f..1.5f).
 */
@Composable
private fun WaveformChannelCard(
    label: String,
    sublabel: String?,
    accent: ComposeColor,
    envelope: FloatArray?,
    enabled: Boolean,
    gain: Float,
    playFraction: Float,
    isPlaying: Boolean,
    exporting: Boolean,
    onToggle: () -> Unit,
    onGainChange: (Float) -> Unit,
    onSeek: (Float) -> Unit,
    onExport: () -> Unit
) {
    val infinite = rememberInfiniteTransition(label = "wave")
    val phase by infinite.animateFloat(
        initialValue = 0f,
        targetValue = (2f * Math.PI).toFloat(),
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 900),
            repeatMode = RepeatMode.Restart
        ),
        label = "phase"
    )

    Card(
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = DarkSurface),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onToggle, modifier = Modifier.size(34.dp)) {
                    Icon(
                        imageVector = if (enabled) Icons.AutoMirrored.Filled.VolumeUp else Icons.AutoMirrored.Filled.VolumeOff,
                        contentDescription = if (enabled) "Sustur" else "Aç",
                        tint = if (enabled) accent else TextSecondary,
                        modifier = Modifier.size(20.dp)
                    )
                }
                Spacer(modifier = Modifier.width(8.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = label,
                        color = if (enabled) TextPrimary else TextSecondary,
                        fontWeight = FontWeight.Bold,
                        fontSize = 14.sp,
                        maxLines = 1
                    )
                    if (!sublabel.isNullOrBlank()) {
                        Text(text = sublabel, color = TextSecondary, fontSize = 11.sp, maxLines = 1)
                    }
                }
                IconButton(onClick = onExport, enabled = !exporting, modifier = Modifier.size(34.dp)) {
                    if (exporting) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = accent)
                    } else {
                        Icon(
                            imageVector = Icons.Default.Movie,
                            contentDescription = "Bu kanalı videoya kaydet",
                            tint = accent,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            WaveformCanvas(
                envelope = envelope,
                accent = accent,
                enabled = enabled,
                playFraction = playFraction,
                isPlaying = isPlaying,
                phase = phase,
                onSeek = onSeek
            )

            Spacer(modifier = Modifier.height(6.dp))

            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.VolumeUp,
                    contentDescription = null,
                    tint = TextSecondary,
                    modifier = Modifier.size(15.dp)
                )
                Slider(
                    value = gain,
                    onValueChange = onGainChange,
                    valueRange = 0f..1.5f,
                    enabled = enabled,
                    colors = SliderDefaults.colors(
                        thumbColor = accent,
                        activeTrackColor = accent,
                        inactiveTrackColor = BorderColor
                    ),
                    modifier = Modifier.weight(1f).padding(horizontal = 8.dp)
                )
                Text(
                    text = "%${(gain * 100).toInt()}",
                    color = TextSecondary,
                    fontSize = 11.sp,
                    modifier = Modifier.width(44.dp)
                )
            }
        }
    }
}

@Composable
private fun WaveformCanvas(
    envelope: FloatArray?,
    accent: ComposeColor,
    enabled: Boolean,
    playFraction: Float,
    isPlaying: Boolean,
    phase: Float,
    onSeek: (Float) -> Unit
) {
    val bars = envelope
    Canvas(
        modifier = Modifier
            .fillMaxWidth()
            .height(64.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(DarkSurfaceVariant)
            .pointerInput(bars) {
                detectTapGestures { pos ->
                    val w = size.width.toFloat()
                    if (w > 0f) onSeek((pos.x / w).coerceIn(0f, 1f))
                }
            }
            .pointerInput(bars) {
                detectHorizontalDragGestures { change, _ ->
                    val w = size.width.toFloat()
                    if (w > 0f) onSeek((change.position.x / w).coerceIn(0f, 1f))
                }
            }
    ) {
        if (bars == null || bars.isEmpty()) return@Canvas
        val count = bars.size
        val widthPx = size.width
        val heightPx = size.height
        val centerY = heightPx / 2f
        val barSpacing = widthPx / count
        val barWidth = (barSpacing * 0.55f).coerceAtLeast(1.5f)
        val playedBars = (playFraction * count).toInt()
        val baseColor = if (enabled) accent else accent.copy(alpha = 0.35f)
        val dimColor = baseColor.copy(alpha = if (enabled) 0.3f else 0.18f)

        for (i in 0 until count) {
            val amp = bars[i].coerceIn(0f, 1f)
            // Calma kafasina yakin barlarda nabiz; oynatilirken hafif titreme efekti.
            val modulation = if (isPlaying) {
                val distance = kotlin.math.abs(i - playedBars).toFloat()
                val nearFactor = exp(-(distance * distance) / 60f) // calma kafasina yakinlik
                1f + 0.35f * nearFactor * sin(phase + i * 0.35f)
            } else {
                1f
            }
            val barHeight = (amp * heightPx * 0.82f * modulation).coerceIn(2f, heightPx)
            val x = i * barSpacing + (barSpacing - barWidth) / 2f
            drawRoundRect(
                color = if (i <= playedBars) baseColor else dimColor,
                topLeft = Offset(x, centerY - barHeight / 2f),
                size = Size(barWidth, barHeight),
                cornerRadius = androidx.compose.ui.geometry.CornerRadius(barWidth / 2f, barWidth / 2f)
            )
        }

        // Calma kafasi cizgisi.
        val headX = (playFraction * widthPx).coerceIn(0f, widthPx)
        drawLine(
            color = ComposeColor.White.copy(alpha = 0.85f),
            start = Offset(headX, 4f),
            end = Offset(headX, heightPx - 4f),
            strokeWidth = 2.5f,
            cap = StrokeCap.Round
        )
    }
}

/**
 * Emanet Modu Oturumu Ekranı:
 * Solda 9:20 kompakt telefon videosu, sağda ses/oynatıcı/galeri/silme kontrolleri, altta olaylar listesi.
 */
@OptIn(UnstableApi::class)
@Composable
fun GuestSessionPlayerScreen(
    sessionId: Long,
    onBack: () -> Unit,
    getExoPlayer: () -> ExoPlayer,
    getLoadedMediaKey: () -> String?,
    setLoadedMediaKey: (String?) -> Unit,
    channelProcessor: StereoChannelControlAudioProcessor
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val session by LogSuApp.instance.repository.getGuestSessionByIdFlow(sessionId)
        .collectAsState(initial = null)
    var touchEvents by remember { mutableStateOf<List<TouchEvent>>(emptyList()) }
    var isExporting by remember { mutableStateOf(false) }
    var showDeleteConfirm by remember { mutableStateOf(false) }
    val eventsList = remember { mutableStateListOf<GuestEvent>() }

    var micEnabled by remember { mutableStateOf(channelProcessor.leftEnabled) }
    var internalEnabled by remember { mutableStateOf(channelProcessor.rightEnabled) }
    var audioChannels by remember { mutableIntStateOf(1) }

    val exoPlayer = remember { getExoPlayer() }
    val videoPlayerState by rememberPlayerState(exoPlayer, pollIntervalMs = 250L)

    val videoPath = session?.videoFilePath
    val audioPath = session?.audioFilePath
    val touchPath = session?.touchFilePath

    LaunchedEffect(sessionId, videoPath, audioPath) {
        val mediaKey = "guest:$sessionId:${videoPath.orEmpty()}:${audioPath.orEmpty()}"
        val isNewMedia = getLoadedMediaKey() != mediaKey
        if (isNewMedia) {
            channelProcessor.leftEnabled = true
            channelProcessor.rightEnabled = true
            channelProcessor.boostEnabled = false
            micEnabled = true
            internalEnabled = true
        }

        val vFile = videoPath?.let { File(it) }?.takeIf {
            withContext(Dispatchers.IO) { ensureFileReadableForPlayback(it) }
        }
        val aFile = audioPath?.let { File(it) }?.takeIf {
            withContext(Dispatchers.IO) { ensureFileReadableForPlayback(it) }
        }

        if (aFile != null) {
            val channels = withContext(Dispatchers.IO) {
                GalleryExporter.readWavInfo(aFile)?.channels ?: 1
            }
            audioChannels = channels
        }

        if (isNewMedia && (vFile != null || aFile != null)) {
            if (vFile != null) {
                val dataSourceFactory = DefaultDataSource.Factory(context)
                val videoSource = ProgressiveMediaSource.Factory(dataSourceFactory)
                    .createMediaSource(MediaItem.fromUri(Uri.fromFile(vFile)))

                if (aFile != null) {
                    val audioSource = ProgressiveMediaSource.Factory(dataSourceFactory)
                        .createMediaSource(MediaItem.fromUri(Uri.fromFile(aFile)))
                    val (videoDurMs, audioDurMs) = withContext(Dispatchers.IO) {
                        probeVideoDurationMs(vFile) to probeWavDurationMs(aFile)
                    }
                    // MergingMediaSource ilk kaynagin zaman cizelgesini esas alir; uzun olan basa konur.
                    val merged = if (audioDurMs > videoDurMs) {
                        MergingMediaSource(audioSource, videoSource)
                    } else {
                        MergingMediaSource(videoSource, audioSource)
                    }
                    exoPlayer.setMediaSource(merged)
                } else {
                    exoPlayer.setMediaSource(videoSource)
                }
                exoPlayer.prepare()
            } else if (aFile != null) {
                exoPlayer.setMediaItem(MediaItem.fromUri(Uri.fromFile(aFile)))
                exoPlayer.prepare()
            }
            setLoadedMediaKey(mediaKey)
        }
    }

    LaunchedEffect(sessionId, touchPath) {
        touchEvents = if (touchPath.isNullOrBlank()) {
            emptyList()
        } else {
            withContext(Dispatchers.IO) {
                val tFile = File(touchPath)
                if (!ensureFileReadableForPlayback(tFile)) emptyList()
                else buildList {
                    runCatching {
                        tFile.forEachLine { line ->
                            TouchEvent.fromLogLine(line)?.let { add(it) }
                        }
                    }
                }.sortedBy { it.timestampMs }
            }
        }
    }

    LaunchedEffect(sessionId) {
        LogSuApp.instance.repository.getEventsForSession(sessionId).collectLatest { events ->
            eventsList.clear()
            eventsList.addAll(events)
        }
    }

    Scaffold(
        containerColor = DarkBackground,
        topBar = {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(horizontal = 8.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Geri", tint = TextPrimary)
                }
                Spacer(modifier = Modifier.width(6.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Emanet Oturumu #$sessionId",
                        color = TextPrimary,
                        fontWeight = FontWeight.Bold,
                        fontSize = 16.sp
                    )
                    Text(
                        text = session?.let { FormatUtils.formatShortDate(it.startTime) } ?: "",
                        color = TextSecondary,
                        fontSize = 12.sp
                    )
                }

                if (session != null) {
                    val sessionActive = session!!.isActive
                    if (session!!.videoFilePath != null) {
                        IconButton(
                            enabled = !isExporting && !sessionActive,
                            onClick = {
                                session?.videoFilePath?.let { vPath ->
                                    isExporting = true
                                    scope.launch {
                                        try {
                                            val aFile = session?.audioFilePath?.let { File(it) }
                                            GalleryExporter.exportVideoToGallery(
                                                context = context,
                                                videoFile = File(vPath),
                                                audioFile = aFile,
                                                customName = "LogSU_Emanet_Oturum_${session?.id}"
                                            )
                                        } finally {
                                            isExporting = false
                                        }
                                    }
                                }
                            }
                        ) {
                            if (isExporting) {
                                CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp, color = AccentPrimary)
                            } else {
                                Icon(
                                    Icons.Default.Movie,
                                    contentDescription = "Galeriye Kaydet",
                                    tint = if (sessionActive) TextSecondary.copy(alpha = 0.4f) else AccentPrimary
                                )
                            }
                        }
                    }

                    // Aktif oturum hala yaziliyor: silme engellenir, aksi halde servis
                    // silinmis satira yazip coker ve dosyalar sahipsiz kalir.
                    IconButton(
                        enabled = !sessionActive,
                        onClick = { showDeleteConfirm = true }
                    ) {
                        Icon(
                            Icons.Default.Delete,
                            contentDescription = "Sil",
                            tint = if (sessionActive) TextSecondary.copy(alpha = 0.4f) else AccentRed.copy(alpha = 0.85f)
                        )
                    }
                }
            }
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 14.dp)
        ) {
            val hasVideo = session?.videoFilePath != null
            val hasAudio = session?.audioFilePath != null

            // Sol tarafta 9:20 video, sağ tarafta kompakt kontroller (boşluk kalmaz)
            if (hasVideo) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.Top
                ) {
                    Card(
                        shape = RoundedCornerShape(16.dp),
                        colors = CardDefaults.cardColors(containerColor = ComposeColor.Black),
                        modifier = Modifier
                            .height(275.dp)
                            .aspectRatio(videoPlayerState.videoAspectRatio)
                    ) {
                        Box(modifier = Modifier.fillMaxSize()) {
                            AndroidView(
                                factory = { ctx ->
                                    PlayerView(ctx).apply {
                                        player = exoPlayer
                                        useController = false
                                        resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                                    }
                                },
                                update = { view ->
                                    if (view.player !== exoPlayer) {
                                        view.player = exoPlayer
                                    }
                                },
                                modifier = Modifier.fillMaxSize()
                            )

                            TouchOverlayCanvas(
                                exoPlayer = exoPlayer,
                                touchEvents = touchEvents,
                                modifier = Modifier.fillMaxSize()
                            )
                        }
                    }

                    Column(
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        GuestSideControlsCard(
                            exoPlayer = exoPlayer,
                            hasAudio = hasAudio,
                            audioChannels = audioChannels,
                            micEnabled = micEnabled,
                            internalEnabled = internalEnabled,
                            isExporting = isExporting,
                            canExport = session?.isActive == false,
                            totalSwitches = session?.totalAppSwitches ?: 0,
                            totalCopies = session?.totalClipboardCopies ?: 0,
                            onToggleMic = {
                                micEnabled = !micEnabled
                                channelProcessor.leftEnabled = micEnabled
                            },
                            onToggleInternal = {
                                internalEnabled = !internalEnabled
                                channelProcessor.rightEnabled = internalEnabled
                            },
                            onExport = {
                                session?.takeIf { !it.isActive }?.videoFilePath?.let { vPath ->
                                    isExporting = true
                                    scope.launch {
                                        try {
                                            val aFile = session?.audioFilePath?.let { File(it) }
                                            GalleryExporter.exportVideoToGallery(
                                                context = context,
                                                videoFile = File(vPath),
                                                audioFile = aFile,
                                                customName = "LogSU_Emanet_Oturum_${session?.id}"
                                            )
                                        } finally {
                                            isExporting = false
                                        }
                                    }
                                }
                            }
                        )
                    }
                }
                Spacer(modifier = Modifier.height(12.dp))
            } else if (hasAudio) {
                CallPlaybackCard(exoPlayer = exoPlayer, playerState = videoPlayerState)
                Spacer(modifier = Modifier.height(10.dp))
            }

            Text(
                text = "Olaylar (${eventsList.size})",
                color = TextPrimary,
                fontWeight = FontWeight.Bold,
                fontSize = 14.sp,
                modifier = Modifier.padding(bottom = 8.dp)
            )

            if (eventsList.isEmpty()) {
                Box(modifier = Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Text("Bu oturumda kaydedilmiş olay yok.", color = TextSecondary, fontSize = 13.sp)
                }
            } else {
                LazyColumn(
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = PaddingValues(bottom = 16.dp),
                    modifier = Modifier.weight(1f).fillMaxWidth()
                ) {
                    items(eventsList, key = { it.id }) { event ->
                        GuestEventItem(event)
                    }
                }
            }
        }
    }

    if (showDeleteConfirm && session != null && !session!!.isActive) {
        ConfirmDeleteDialog(
            title = "Emanet Oturumunu Sil",
            message = "\"Oturum #${session!!.id}\" ve tüm ekran/ses/fotoğraf kayıtları silinecek. Onaylıyor musunuz?",
            onConfirm = {
                val target = session!!
                showDeleteConfirm = false
                scope.launch {
                    try {
                        val fresh = withContext(Dispatchers.IO) {
                            LogSuApp.instance.repository.getGuestSessionById(target.id)
                        }
                        if (fresh == null) {
                            onBack()
                            return@launch
                        }
                        if (fresh.isActive) {
                            Toast.makeText(context, "Kayıt sürüyor, oturum silinemez.", Toast.LENGTH_SHORT).show()
                            return@launch
                        }
                        exoPlayer.stop()
                        LogSuApp.instance.repository.deleteGuestSession(fresh)
                        onBack()
                    } catch (e: Exception) {
                        Toast.makeText(context, "Dosyalar silinemedi, tekrar deneyin.", Toast.LENGTH_SHORT).show()
                    }
                }
            },
            onDismiss = { showDeleteConfirm = false }
        )
    }
}

@Composable
private fun TouchOverlayCanvas(
    exoPlayer: ExoPlayer,
    touchEvents: List<TouchEvent>,
    modifier: Modifier = Modifier
) {
    val playerState by rememberPlayerState(exoPlayer, pollIntervalMs = 45L)
    val currentPlaybackMs = playerState.positionMs

    Canvas(modifier = modifier) {
        if (touchEvents.isEmpty()) return@Canvas
        val activeTouches = findActiveTouchesAt(touchEvents, currentPlaybackMs, windowMs = 120L)
        // Halka boyutu video genisligine orantili (sabit dp degil): kucuk minyatur oynaticida
        // dev gorunen dokunma noktasi sorunu giderilir. Gercek parmak izine yakin orta kucuklukte.
        val outerRadius = size.width * 0.042f
        val innerRadius = size.width * 0.018f
        for (touch in activeTouches) {
            val (nx, ny) = resolveNormalizedTouchPoint(touch)
            val cx = nx * size.width
            val cy = ny * size.height

            drawCircle(
                color = AccentSecondary.copy(alpha = 0.5f),
                radius = outerRadius,
                center = Offset(cx, cy)
            )
            drawCircle(
                color = AccentPrimary.copy(alpha = 0.95f),
                radius = innerRadius,
                center = Offset(cx, cy)
            )
        }
    }
}

@Composable
private fun GuestSideControlsCard(
    exoPlayer: ExoPlayer,
    hasAudio: Boolean,
    audioChannels: Int,
    micEnabled: Boolean,
    internalEnabled: Boolean,
    isExporting: Boolean,
    canExport: Boolean,
    totalSwitches: Int,
    totalCopies: Int,
    onToggleMic: () -> Unit,
    onToggleInternal: () -> Unit,
    onExport: () -> Unit
) {
    val playerState by rememberPlayerState(exoPlayer, pollIntervalMs = 100L)
    val isPlaying = playerState.isPlaying
    val currentPlaybackMs = playerState.positionMs
    val durationMs = playerState.durationMs
    var isDragging by remember { mutableStateOf(false) }
    var dragFraction by remember { mutableFloatStateOf(0f) }

    val sliderValue = if (isDragging) {
        dragFraction
    } else if (durationMs > 0L) {
        (currentPlaybackMs.toFloat() / durationMs).coerceIn(0f, 1f)
    } else {
        0f
    }
    val shownPosMs = if (isDragging && durationMs > 0L) (dragFraction * durationMs).toLong() else currentPlaybackMs

    Card(
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = DarkSurface),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier.fillMaxWidth()
            ) {
                FilledIconButton(
                    onClick = { togglePlayWithAutoRestart(exoPlayer) },
                    colors = IconButtonDefaults.filledIconButtonColors(containerColor = AccentPrimary),
                    modifier = Modifier.size(36.dp)
                ) {
                    Icon(
                        imageVector = if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                        contentDescription = null,
                        tint = ComposeColor.White
                    )
                }

                Text(
                    text = "${FormatUtils.formatDurationMillis(shownPosMs)} / ${FormatUtils.formatDurationMillis(durationMs)}",
                    color = TextPrimary,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }

            if (playerState.errorMessage != null) {
                Text(
                    text = playerState.errorMessage!!,
                    color = AccentRed,
                    fontSize = 11.sp
                )
            }

            Slider(
                value = sliderValue,
                onValueChange = { frac ->
                    isDragging = true
                    dragFraction = frac.coerceIn(0f, 1f)
                },
                onValueChangeFinished = {
                    if (durationMs > 0L) {
                        exoPlayer.seekTo((dragFraction * durationMs).toLong())
                    }
                    isDragging = false
                },
                colors = SliderDefaults.colors(
                    thumbColor = AccentPrimary,
                    activeTrackColor = AccentPrimary,
                    inactiveTrackColor = BorderColor
                ),
                modifier = Modifier.fillMaxWidth().height(24.dp)
            )

            if (hasAudio) {
                HorizontalDivider(color = BorderColor)

                Text("Ses Kanalları", color = TextSecondary, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)

                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                    CompactTogglePill(
                        label = "Mikrofon",
                        selected = micEnabled,
                        activeColor = AccentPrimary,
                        modifier = Modifier.weight(1f),
                        onClick = onToggleMic
                    )
                    if (audioChannels >= 2) {
                        CompactTogglePill(
                            label = "Dahili",
                            selected = internalEnabled,
                            activeColor = AccentSecondary,
                            modifier = Modifier.weight(1f),
                            onClick = onToggleInternal
                        )
                    }
                }
            }

            HorizontalDivider(color = BorderColor)

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("$totalSwitches geçiş • $totalCopies pano", color = AccentSecondary, fontSize = 11.sp)
            }

            Button(
                onClick = onExport,
                enabled = !isExporting && canExport,
                colors = ButtonDefaults.buttonColors(containerColor = AccentGreen),
                shape = RoundedCornerShape(8.dp),
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                modifier = Modifier.fillMaxWidth().height(36.dp)
            ) {
                if (isExporting) {
                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = ComposeColor.White)
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Aktarılıyor...", fontSize = 12.sp)
                } else {
                    Icon(Icons.Default.Movie, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(if (canExport) "Galeriye Kaydet" else "Kayıt Sürüyor", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}

@Composable
private fun CompactTogglePill(
    label: String,
    selected: Boolean,
    activeColor: ComposeColor,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Button(
        onClick = onClick,
        shape = RoundedCornerShape(8.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = if (selected) activeColor.copy(alpha = 0.22f) else DarkSurfaceVariant,
            contentColor = if (selected) activeColor else TextSecondary
        ),
        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp),
        modifier = modifier.height(34.dp)
    ) {
        Icon(
            imageVector = if (selected) Icons.AutoMirrored.Filled.VolumeUp else Icons.AutoMirrored.Filled.VolumeOff,
            contentDescription = null,
            modifier = Modifier.size(13.dp)
        )
        Spacer(modifier = Modifier.width(4.dp))
        Text(text = label, fontSize = 11.sp, fontWeight = FontWeight.Bold, maxLines = 1)
    }
}

@Composable
fun GuestEventItem(event: GuestEvent) {
    val timeStr = remember(event.timestamp) { FormatUtils.formatEventTime(event.timestamp) }

    val (icon, color, title) = when (event.eventType) {
        GuestEventType.APP_OPENED -> Triple(Icons.Default.Apps, AccentPrimary, "Uygulama Açıldı")
        GuestEventType.CLIPBOARD_COPIED -> Triple(Icons.Default.ContentCopy, AccentOrange, "Pano Kopyalandı")
        GuestEventType.PHOTO_CAPTURED -> Triple(Icons.Default.CameraAlt, AccentGreen, "Ön Kamera Fotoğrafı")
    }

    val detailText = when (event.eventType) {
        GuestEventType.APP_OPENED -> event.appLabel ?: event.targetPackage ?: ""
        GuestEventType.CLIPBOARD_COPIED -> event.textContent ?: ""
        GuestEventType.PHOTO_CAPTURED -> ""
    }

    val bitmapState by produceState<Bitmap?>(initialValue = null, event.mediaPath) {
        val path = event.mediaPath
        value = if (!path.isNullOrBlank()) {
            withContext(Dispatchers.IO) {
                val f = File(path)
                if (f.exists()) decodeScaledOrientedBitmap(f) else null
            }
        } else null
    }

    Card(
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = DarkSurface),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(32.dp)
                            .clip(CircleShape)
                            .background(color.copy(alpha = 0.2f)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(icon, contentDescription = null, tint = color, modifier = Modifier.size(16.dp))
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(text = title, color = TextPrimary, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                }
                Text(text = timeStr, color = TextSecondary, fontSize = 11.sp)
            }

            if (detailText.isNotBlank()) {
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = detailText,
                    color = TextSecondary,
                    fontSize = 12.sp,
                    lineHeight = 16.sp
                )
            }

            bitmapState?.let { bitmap ->
                Spacer(modifier = Modifier.height(8.dp))
                Image(
                    bitmap = bitmap.asImageBitmap(),
                    contentDescription = "Ön Kamera Fotoğrafı",
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(160.dp)
                        .clip(RoundedCornerShape(8.dp)),
                    contentScale = ContentScale.Crop
                )
            }
        }
    }
}
