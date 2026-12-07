package tv.music.player.core.playback

import android.content.Context
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.Uri
import android.util.Log
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioOffloadSupport
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import tv.music.player.core.settings.AppSettings
import tv.music.player.core.smb.PreferredDataSourceFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

data class PlayerSnapshot(
    val track: DemoTrack = DemoCatalog.tracks.first(),
    val queue: List<DemoTrack> = DemoCatalog.tracks,
    val isPlaying: Boolean = false,
    val positionMs: Long = 0L,
    val resolvedDurationMs: Long = 0L,
    val buffering: Boolean = false,
    val shuffleEnabled: Boolean = false,
    val repeatEnabled: Boolean = false,
) {
    val durationMs: Long get() = if (resolvedDurationMs > 0L) resolvedDurationMs else track.durationMs
    val progress: Float
        get() = if (durationMs <= 0L) 0f else (positionMs.toFloat() / durationMs).coerceIn(0f, 1f)
}

/**
 * 在线曲目经 LX 脚本取流后交给 ExoPlayer；M0 的演示曲目仍用计时器驱动。
 */
class PlaybackController(
    context: Context,
    private val resolveUrl: suspend (track: DemoTrack, preferredQuality: String?, attempt: Int, preferredSource: String?, forceRefresh: Boolean) -> String?,
    private val localPath: (DemoTrack) -> String? = { null },
    private val onTrackStarted: (DemoTrack) -> Unit = {},
    smbFactory: DataSource.Factory? = null,
    private val settingsProvider: () -> AppSettings = { AppSettings() },
    private val sourcesProvider: () -> List<String> = { emptyList() },
    private val persistence: PlaybackPersistence? = null,
) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val _state = MutableStateFlow(PlayerSnapshot())
    val state: StateFlow<PlayerSnapshot> = _state.asStateFlow()

    private val _errors = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val errors: SharedFlow<String> = _errors.asSharedFlow()

    private var ticker: Job? = null
    private var resolveJob: Job? = null
    private var previewRetryDone = false
    private var autoRetryCount = 0

    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    @Volatile private var appForeground = false
    @Volatile private var focusHeld = false
    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            // 任何形式的焦点丢失都立即暂停，不做压低音量的 duck，保证不与其他应用混音。
            AudioManager.AUDIOFOCUS_LOSS,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                focusHeld = false
                if (player.isPlaying || player.playWhenReady || _state.value.isPlaying) {
                    _errors.tryEmit("其他应用开始播放声音，已暂停")
                    pauseWithFade()
                }
            }
        }
    }
    private val focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
        .setAudioAttributes(
            android.media.AudioAttributes.Builder()
                .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MUSIC)
                .build(),
        )
        .setOnAudioFocusChangeListener(focusListener)
        .setWillPauseWhenDucked(true)
        .build()

    private val httpDataSourceFactory = DefaultHttpDataSource.Factory()
        .setUserAgent(HTTP_UA)
        .setAllowCrossProtocolRedirects(true)
    private val dataSourceFactory: DataSource.Factory = if (smbFactory != null) {
        PreferredDataSourceFactory(appContext, httpDataSourceFactory, smbFactory)
    } else {
        DefaultDataSource.Factory(appContext, httpDataSourceFactory)
    }
    private val mediaSourceFactory = DefaultMediaSourceFactory(dataSourceFactory)
    private val renderersFactory = object : DefaultRenderersFactory(appContext) {
        override fun buildAudioSink(
            context: Context,
            enableFloatOutput: Boolean,
            enableAudioTrackPlaybackParams: Boolean,
        ): AudioSink = DefaultAudioSink.Builder(context)
            .setAudioProcessors(arrayOf(SpectrumProcessor()))
            .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
            .setAudioOffloadSupportProvider { _, _ -> AudioOffloadSupport.DEFAULT_UNSUPPORTED }
            .build()
    }
    val player: ExoPlayer = ExoPlayer.Builder(appContext, mediaSourceFactory)
        .setRenderersFactory(renderersFactory)
        .build()

    init {
        applyAudioBehavior()
        player.setHandleAudioBecomingNoisy(true)
        player.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                val snapshot = _state.value
                if (snapshot.track.usesPlayer) {
                    _state.value = snapshot.copy(isPlaying = isPlaying)
                }
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                val snapshot = _state.value
                if (!snapshot.track.usesPlayer) return
                when (playbackState) {
                    Player.STATE_BUFFERING ->
                        _state.value = snapshot.copy(buffering = true)
                    Player.STATE_READY -> {
                        val duration = player.duration.takeIf { it > 0L && it != C.TIME_UNSET }
                        if (snapshot.track.localUri.isBlank() && localFileFor(snapshot.track) == null && !previewRetryDone && duration != null &&
                            snapshot.track.durationMs > 0L && duration < snapshot.track.durationMs * 0.75
                        ) {
                            previewRetryDone = true
                            _errors.tryEmit("检测到试听片段，正在切换完整音源…")
                            retryWithFullQuality(snapshot.track)
                            return
                        }
                        _state.value = snapshot.copy(
                            buffering = false,
                            resolvedDurationMs = duration ?: snapshot.resolvedDurationMs,
                        )
                    }
                    Player.STATE_ENDED -> next()
                    else -> Unit
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                Log.w(TAG, "playback error code=${error.errorCode} name=${error.errorCodeName}")
                resolveJob?.cancel()
                val snapshot = _state.value
                val track = snapshot.track
                val canRetry = track.isOnline && track.localUri.isBlank() &&
                    localFileFor(track) == null && autoRetryCount < MAX_AUTO_RETRIES
                if (canRetry) {
                    _state.value = snapshot.copy(isPlaying = false, buffering = true)
                    _errors.tryEmit("音源连接异常，正在自动换源…")
                    resolveJob = scope.launch {
                        while (autoRetryCount < MAX_AUTO_RETRIES && isActive) {
                            autoRetryCount += 1
                            // 换源时优先拿兼容性更好的低码率链接，避免再拿到同款异常容器
                            val retryQuality = if (autoRetryCount == 1) "128k" else "320k"
                            val url = withContext(Dispatchers.IO) {
                                resolveUrl(track, retryQuality, autoRetryCount, null, true)
                            }
                            if (_state.value.track.id != track.id) return@launch
                            if (!url.isNullOrBlank()) {
                                startMedia(track, url)
                                return@launch
                            }
                        }
                        _state.value = _state.value.copy(isPlaying = false, buffering = false)
                        _errors.tryEmit(playbackErrorText(error))
                    }
                    return
                }
                _state.value = snapshot.copy(isPlaying = false, buffering = false)
                _errors.tryEmit(playbackErrorText(error))
            }
        })
        restoreSaved()
        startPersistence()
    }

    private fun restoreSaved() {
        val saved = persistence?.load() ?: return
        if (!saved.track.usesPlayer) return
        _state.value = _state.value.copy(
            track = saved.track,
            queue = saved.queue,
            positionMs = saved.positionMs,
            resolvedDurationMs = saved.track.durationMs,
            isPlaying = false,
            buffering = false,
        )
    }

    private fun startPersistence() {
        val store = persistence ?: return
        scope.launch {
            var lastKey: String? = null
            var lastQueue: List<DemoTrack>? = null
            var lastPos = -1L
            var lastPlaying = false
            var lastAt = 0L
            _state.collect { snapshot ->
                if (!snapshot.track.usesPlayer) return@collect
                val key = buildString {
                    append(snapshot.track.onlineSource)
                    append(':')
                    append(snapshot.track.onlineSongId)
                    append(':')
                    append(snapshot.track.id)
                    append(':')
                    append(snapshot.track.localUri)
                }
                val now = android.os.SystemClock.elapsedRealtime()
                val trackChanged = key != lastKey || snapshot.queue !== lastQueue
                val pauseEdge = lastPlaying && !snapshot.isPlaying
                val moved = kotlin.math.abs(snapshot.positionMs - lastPos) >= 1_000L
                val due = now - lastAt >= 5_000L
                if (trackChanged || pauseEdge || (due && moved)) {
                    val savedTrack = snapshot.track
                    val savedQueue = snapshot.queue
                    val savedPosition = snapshot.positionMs
                    scope.launch(Dispatchers.IO) {
                        store.save(savedTrack, savedQueue, savedPosition)
                    }
                    lastKey = key
                    lastQueue = snapshot.queue
                    lastPos = snapshot.positionMs
                    lastAt = now
                }
                lastPlaying = snapshot.isPlaying
            }
        }
    }

    /** 应用是否处于前台；退到后台立即暂停，且拒绝任何后台起播。 */
    fun setAppForeground(foreground: Boolean) {
        appForeground = foreground
        if (!foreground) {
            pauseWithFade()
            abandonAudioFocus()
        }
    }

    fun requestPlayFromSession() {
        if (!ensureAudioFocus()) return
        if (!player.isPlaying && player.mediaItemCount > 0) {
            if (player.playbackState == Player.STATE_IDLE) player.prepare()
            player.play()
            fadeIn()
        }
    }

    fun pauseFromSession() {
        pauseWithFade()
    }

    private fun ensureAudioFocus(): Boolean {
        if (!appForeground) return false
        if (focusHeld) return true
        val granted = audioManager.requestAudioFocus(focusRequest) ==
            AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        focusHeld = granted
        if (!granted) _errors.tryEmit("其他应用正在播放声音，已暂停播放")
        return granted
    }

    private fun abandonAudioFocus() {
        if (!focusHeld) return
        focusHeld = false
        audioManager.abandonAudioFocusRequest(focusRequest)
    }

    fun toggle() {
        val snapshot = _state.value
        if (snapshot.track.usesPlayer) {
            if (player.playbackState == Player.STATE_IDLE || player.mediaItemCount == 0) {
                val resume = snapshot.positionMs.takeIf {
                    it >= 1_000L && it < snapshot.durationMs - 1_500L
                } ?: 0L
                play(snapshot.track, snapshot.queue, startPositionMs = resume)
            } else if (player.isPlaying) {
                pauseWithFade()
            } else {
                if (!ensureAudioFocus()) return
                player.play()
                fadeIn()
            }
            return
        }
        val playing = !snapshot.isPlaying
        _state.value = snapshot.copy(isPlaying = playing)
        if (playing) startTicker() else stopTicker()
    }

    fun play(
        track: DemoTrack,
        queue: List<DemoTrack> = _state.value.queue,
        startPositionMs: Long = 0L,
    ) {
        if (!ensureAudioFocus()) return
        resolveJob?.cancel()
        previewRetryDone = false
        autoRetryCount = 0
        stopTicker()
        val localFile = localFileFor(track)
        val localUri = track.localUri.takeIf { it.isNotBlank() }
        _state.value = _state.value.copy(
            track = track,
            queue = queue,
            positionMs = startPositionMs.coerceAtLeast(0L),
            resolvedDurationMs = 0L,
            buffering = track.isOnline && localFile == null && localUri == null,
            isPlaying = false,
        )
        if (localUri != null) {
            startLocalUri(track, localUri, startPositionMs)
            return
        }
        if (localFile != null) {
            startLocalFile(track, localFile, startPositionMs)
            return
        }
        if (!track.isOnline) {
            player.stop()
            player.clearMediaItems()
            _state.value = _state.value.copy(isPlaying = true)
            startTicker()
            onTrackStarted(track)
            return
        }

        resolveJob = scope.launch {
            var url = withContext(Dispatchers.IO) { resolveUrl(track, null, 0, null, false) }
            if (url.isNullOrBlank()) {
                _state.value = _state.value.copy(buffering = true)
                _errors.tryEmit("音源解析失败，正在自动换源…")
                while (autoRetryCount < MAX_AUTO_RETRIES && url.isNullOrBlank() && isActive) {
                    autoRetryCount += 1
                    val retryQuality = if (autoRetryCount == 1) "128k" else "320k"
                    url = withContext(Dispatchers.IO) { resolveUrl(track, retryQuality, autoRetryCount, null, true) }
                }
            }
            if (_state.value.track.id != track.id) return@launch
            if (url.isNullOrBlank()) {
                _state.value = _state.value.copy(isPlaying = false, buffering = false)
                _errors.tryEmit("未找到可用音源，请换一首或检查音源脚本")
                return@launch
            }
            startMedia(track, url, startPositionMs)
        }
    }

    private fun retryWithFullQuality(track: DemoTrack) {
        resolveJob?.cancel()
        resolveJob = scope.launch {
            val url = withContext(Dispatchers.IO) { resolveUrl(track, "flac", 0, null, true) }
            if (url.isNullOrBlank()) {
                _state.value = _state.value.copy(isPlaying = false, buffering = false)
                _errors.tryEmit("只找到试听片段，未找到完整音源")
                return@launch
            }
            startMedia(track, url)
        }
    }

    fun availableSources(): List<String> = sourcesProvider()

    /** 手动「选择音源 / 重新解析」：重解析当前歌曲，保留队列与播放进度。 */
    fun reresolve(source: String?) {
        val snapshot = _state.value
        val track = snapshot.track
        if (!track.isOnline || track.localUri.isNotBlank() || localFileFor(track) != null) {
            _errors.tryEmit("本地/演示曲目无需切换音源")
            return
        }
        resolveJob?.cancel()
        val keepPos = snapshot.positionMs
        _state.value = snapshot.copy(buffering = true)
        _errors.tryEmit(if (source == null) "重新解析音源…" else "切换音源：$source…")
        resolveJob = scope.launch {
            val url = withContext(Dispatchers.IO) { resolveUrl(track, null, 0, source, true) }
            if (_state.value.track.id != track.id) return@launch
            if (url.isNullOrBlank()) {
                _state.value = _state.value.copy(buffering = false)
                _errors.tryEmit("该音源不可用，请尝试其它音源")
                return@launch
            }
            startMedia(track, url)
            if (keepPos > 0) player.seekTo(keepPos)
        }
    }

    private fun startMedia(track: DemoTrack, url: String, startPositionMs: Long = 0L) {
        applyAudioBehavior()
        if (!ensureAudioFocus()) {
            _state.value = _state.value.copy(isPlaying = false, buffering = false)
            return
        }
        player.setMediaItem(buildMediaItem(track, url))
        player.prepare()
        if (startPositionMs > 0L) player.seekTo(startPositionMs)
        player.playWhenReady = true
        fadeIn()
        _state.value = _state.value.copy(buffering = false)
        startPlayerTicker()
        onTrackStarted(track)
        prefetchNext(track)
    }

    private fun startLocalFile(track: DemoTrack, file: File, startPositionMs: Long = 0L) {
        startLocalUri(track, Uri.fromFile(file).toString(), startPositionMs)
    }

    private fun startLocalUri(track: DemoTrack, uri: String, startPositionMs: Long = 0L) {
        applyAudioBehavior()
        if (!ensureAudioFocus()) {
            _state.value = _state.value.copy(isPlaying = false, buffering = false)
            return
        }
        player.stop()
        player.clearMediaItems()
        player.setMediaItem(buildMediaItem(track, uri))
        player.prepare()
        if (startPositionMs > 0L) player.seekTo(startPositionMs)
        player.playWhenReady = true
        fadeIn()
        _state.value = _state.value.copy(buffering = false, isPlaying = true)
        startPlayerTicker()
        onTrackStarted(track)
        prefetchNext(track)
    }

    private fun applyAudioBehavior() {
        // 焦点由 PlaybackController 统一管理：丢焦即暂停，不 duck、不混音。
        player.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                .build(),
            false,
        )
    }

    private var fadeJob: Job? = null

    private fun fadeIn() {
        fadeJob?.cancel()
        if (!settingsProvider().fadeInOut) {
            player.volume = 1f
            return
        }
        fadeJob = scope.launch {
            player.volume = 0f
            val steps = 10
            repeat(steps) { index ->
                delay(30L)
                player.volume = (index + 1) / steps.toFloat()
            }
            player.volume = 1f
        }
    }

    private fun pauseWithFade() {
        abandonAudioFocus()
        fadeJob?.cancel()
        if (!settingsProvider().fadeInOut) {
            player.volume = 1f
            player.pause()
            return
        }
        fadeJob = scope.launch {
            val from = player.volume.coerceAtLeast(0.05f)
            val steps = 8
            for (index in 1..steps) {
                player.volume = from * (1f - index / steps.toFloat())
                delay(25L)
            }
            player.pause()
            player.volume = 1f
        }
    }

    private var prefetchJob: Job? = null

    private fun prefetchNext(track: DemoTrack) {
        if (!settingsProvider().gaplessPlayback) return
        val snapshot = _state.value
        if (snapshot.queue.size < 2) return
        val index = snapshot.queue.indexOfFirst {
            if (it.isOnline && track.isOnline) {
                it.onlineSource == track.onlineSource && it.onlineSongId == track.onlineSongId
            } else {
                it.id == track.id
            }
        }
        if (index < 0) return
        val next = snapshot.queue[(index + 1) % snapshot.queue.size]
        if (!next.isOnline) return
        prefetchJob?.cancel()
        prefetchJob = scope.launch(Dispatchers.IO) {
            runCatching { resolveUrl(next, null, 0, null, false) }
        }
    }

    private fun buildMediaItem(track: DemoTrack, uri: String): MediaItem =
        MediaItem.Builder()
            .setUri(uri)
            .setMediaId(track.onlineSongId.ifBlank { "local:${track.id}" })
            .setMediaMetadata(
                androidx.media3.common.MediaMetadata.Builder()
                    .setTitle(track.title)
                    .setArtist(track.artist)
                    .setAlbumTitle(track.album)
                    .apply {
                        if (track.coverUrl.isNotBlank()) setArtworkUri(Uri.parse(track.coverUrl))
                    }
                    .build()
            )
            .build()

    private fun localFileFor(track: DemoTrack): File? =
        localPath(track)?.let { path -> runCatching { File(path) }.getOrNull() }
            ?.takeIf { it.isFile && it.length() > 0L }

    fun toggleShuffle() {
        _state.value = _state.value.copy(shuffleEnabled = !_state.value.shuffleEnabled)
    }

    fun toggleRepeat() {
        _state.value = _state.value.copy(repeatEnabled = !_state.value.repeatEnabled)
    }

    fun next() {
        val snapshot = _state.value
        if (snapshot.queue.isEmpty()) return
        val index = snapshot.queue.indexOfFirst { it.id == snapshot.track.id }
        val nextIndex = when {
            snapshot.repeatEnabled && index >= 0 -> index
            snapshot.shuffleEnabled && snapshot.queue.size > 1 -> {
                var candidate: Int
                do {
                    candidate = kotlin.random.Random.nextInt(snapshot.queue.size)
                } while (candidate == index)
                candidate
            }
            index < 0 -> 0
            else -> (index + 1) % snapshot.queue.size
        }
        play(snapshot.queue[nextIndex], snapshot.queue)
    }

    fun previous() {
        val snapshot = _state.value
        if (snapshot.positionMs > 4_000L) {
            if (snapshot.track.usesPlayer) player.seekTo(0L)
            _state.value = snapshot.copy(positionMs = 0L)
            return
        }
        if (snapshot.queue.isEmpty()) return
        val index = snapshot.queue.indexOfFirst { it.id == snapshot.track.id }
        val prevIndex = when {
            snapshot.shuffleEnabled && snapshot.queue.size > 1 -> {
                var candidate: Int
                do {
                    candidate = kotlin.random.Random.nextInt(snapshot.queue.size)
                } while (candidate == index)
                candidate
            }
            index <= 0 -> snapshot.queue.lastIndex
            else -> index - 1
        }
        play(snapshot.queue[prevIndex], snapshot.queue)
    }

    fun seekBy(deltaMs: Long) {
        val snapshot = _state.value
        val target = (snapshot.positionMs + deltaMs).coerceIn(0L, snapshot.durationMs)
        if (snapshot.track.usesPlayer) {
            player.seekTo(target)
        }
        _state.value = snapshot.copy(positionMs = target)
    }

    fun seekTo(positionMs: Long) {
        val snapshot = _state.value
        val target = positionMs.coerceIn(0L, snapshot.durationMs)
        if (snapshot.track.usesPlayer) {
            player.seekTo(target)
        }
        _state.value = snapshot.copy(positionMs = target)
    }

    fun playFromQueue(track: DemoTrack) = play(track, _state.value.queue)

    fun playNext(track: DemoTrack): Boolean {
        val snapshot = _state.value
        if (snapshot.track.id == track.id) return false
        val queue = snapshot.queue.filterNot { it.id == track.id }.toMutableList()
        val current = queue.indexOfFirst { it.id == snapshot.track.id }
        queue.add((current + 1).coerceIn(0, queue.size), track)
        _state.value = snapshot.copy(queue = queue)
        return true
    }

    fun addToQueue(track: DemoTrack): Boolean {
        val snapshot = _state.value
        if (snapshot.queue.any { it.id == track.id }) return false
        _state.value = snapshot.copy(queue = snapshot.queue + track)
        return true
    }

    fun moveInQueue(track: DemoTrack, offset: Int): Boolean {
        val snapshot = _state.value
        val from = snapshot.queue.indexOfFirst { it.id == track.id }
        if (from < 0) return false
        val to = (from + offset).coerceIn(0, snapshot.queue.lastIndex)
        if (to == from) return false
        val queue = snapshot.queue.toMutableList()
        queue.add(to, queue.removeAt(from))
        _state.value = snapshot.copy(queue = queue)
        return true
    }

    fun moveToQueueTop(track: DemoTrack): Boolean {
        val snapshot = _state.value
        val from = snapshot.queue.indexOfFirst { it.id == track.id }
        if (from <= 0) return false
        val queue = snapshot.queue.toMutableList()
        queue.add(0, queue.removeAt(from))
        _state.value = snapshot.copy(queue = queue)
        return true
    }

    fun removeFromQueue(track: DemoTrack): Boolean {
        val snapshot = _state.value
        if (snapshot.track.id == track.id) return false
        val queue = snapshot.queue.filterNot { it.id == track.id }
        if (queue.size == snapshot.queue.size) return false
        _state.value = snapshot.copy(queue = queue)
        return true
    }

    private fun startTicker() {
        ticker?.cancel()
        ticker = scope.launch {
            while (isActive) {
                delay(120L)
                val snapshot = _state.value
                if (!snapshot.isPlaying || snapshot.track.usesPlayer) break
                val position = snapshot.positionMs + 120L
                if (position >= snapshot.durationMs) {
                    next()
                } else {
                    _state.value = snapshot.copy(positionMs = position)
                }
            }
        }
    }

    private fun startPlayerTicker() {
        ticker?.cancel()
        ticker = scope.launch {
            while (isActive) {
                delay(120L)
                val snapshot = _state.value
                if (!snapshot.track.usesPlayer) break
                val duration = player.duration.takeIf { it > 0L && it != C.TIME_UNSET }
                    ?: snapshot.resolvedDurationMs
                _state.value = snapshot.copy(
                    positionMs = player.currentPosition.coerceAtLeast(0L),
                    resolvedDurationMs = duration,
                    isPlaying = player.isPlaying,
                    buffering = player.playbackState == Player.STATE_BUFFERING,
                )
            }
        }
    }

    private fun stopTicker() {
        ticker?.cancel()
        ticker = null
    }

    private fun playbackErrorText(error: PlaybackException): String = when (error.errorCode) {
        PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND -> "音频文件不存在或已被移除"
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
        PlaybackException.ERROR_CODE_IO_INVALID_HTTP_CONTENT_TYPE,
        PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS -> "网络连接失败，请检查网络后重试"
        PlaybackException.ERROR_CODE_TIMEOUT,
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT -> "连接超时，请稍后重试"
        PlaybackException.ERROR_CODE_IO_NO_PERMISSION -> "没有读取该音频的权限"
        PlaybackException.ERROR_CODE_IO_CLEARTEXT_NOT_PERMITTED -> "系统不允许使用明文网络连接"
        PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
        PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE -> "音频读取失败"
        PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
        PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED,
        PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
        PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED,
        PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
        PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED -> "音频格式不支持"
        PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
        PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
        PlaybackException.ERROR_CODE_DECODING_FAILED -> "音频解码失败"
        PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED,
        PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED -> "音频输出被占用或不可用"
        in 6000..6099 -> "受版权保护，无法播放"
        else -> "播放失败，请稍后重试"
    }

    private companion object {
        const val TAG = "TvMusicPlayback"
        const val HTTP_UA = "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
        const val MAX_AUTO_RETRIES = 2
    }
}

fun formatDuration(ms: Long): String {
    val totalSeconds = (ms.coerceAtLeast(0L) / 1000L)
    return "%d:%02d".format(totalSeconds / 60, totalSeconds % 60)
}
