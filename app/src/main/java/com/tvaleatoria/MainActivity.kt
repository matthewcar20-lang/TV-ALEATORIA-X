package com.tvaleatoria

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.Lifecycle
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import kotlin.random.Random

/**
 * TV Aleatoria: al abrir la app reproduce un episodio al azar de la carpeta elegida,
 * empezando en un punto aleatorio (a veces en el minuto 0, a veces casi al final).
 * Al terminar el episodio pasa a otro episodio aleatorio desde el inicio.
 *
 * Controles:
 *  - Un toque: "cambiar de canal" (otro episodio aleatorio en un punto aleatorio)
 *  - Mantener presionado: elegir otra carpeta
 */
class MainActivity : ComponentActivity() {

    companion object {
        // Probabilidad (0-100) de que el episodio empiece exactamente en el minuto 0
        private const val CHANCE_START_AT_ZERO = 15

        // Segundos mínimos que deben quedar al empezar en un punto aleatorio
        private const val MIN_SECONDS_LEFT = 20

        // Extensiones de video aceptadas aunque Android no reporte el tipo
        private val VIDEO_EXTENSIONS = listOf(
            ".mp4", ".mkv", ".avi", ".mov", ".webm", ".m4v", ".3gp", ".ts", ".flv", ".wmv"
        )
    }

    private lateinit var playerView: PlayerView
    private var player: ExoPlayer? = null

    private val episodes = mutableListOf<Uri>()
    private var lastIndex = -1
    private var pendingRandomSeek = false
    private var consecutiveErrors = 0

    private var loading = false
    private var pickerOpen = false

    private val prefs by lazy { getSharedPreferences("tv", MODE_PRIVATE) }

    private val pickFolder =
        registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            pickerOpen = false
            if (uri != null) {
                contentResolver.takePersistableUriPermission(
                    uri, Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
                prefs.edit().putString("folder", uri.toString()).apply()
                episodes.clear()
                lastIndex = -1
                releasePlayer()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }

        playerView = PlayerView(this).apply {
            useController = false
            resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
            setBackgroundColor(0xFF000000.toInt())
            setOnClickListener { if (player != null) tune(randomPoint = true) }
            setOnLongClickListener {
                releasePlayer()
                pickerOpen = true
                pickFolder.launch(null)
                true
            }
        }
        setContentView(
            FrameLayout(this).apply {
                setBackgroundColor(0xFF000000.toInt())
                addView(
                    playerView,
                    FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT
                    )
                )
            }
        )
    }

    override fun onStart() {
        super.onStart()
        ensureStarted()
    }

    override fun onStop() {
        super.onStop()
        releasePlayer()
    }

    private fun ensureStarted() {
        val saved = prefs.getString("folder", null)
        if (saved == null) {
            if (!pickerOpen) {
                pickerOpen = true
                Toast.makeText(this, "Elige la carpeta con los episodios", Toast.LENGTH_LONG).show()
                pickFolder.launch(null)
            }
            return
        }
        if (episodes.isEmpty()) {
            if (loading) return
            loading = true
            Thread {
                val found = mutableListOf<Uri>()
                try {
                    val dir = DocumentFile.fromTreeUri(this, Uri.parse(saved))
                    if (dir != null) scan(dir, found)
                } catch (e: Exception) {
                    // permiso perdido o carpeta inaccesible
                }
                runOnUiThread {
                    loading = false
                    if (found.isEmpty()) {
                        Toast.makeText(
                            this,
                            "No se encontraron videos. Elige la carpeta otra vez.",
                            Toast.LENGTH_LONG
                        ).show()
                        prefs.edit().remove("folder").apply()
                        if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) ensureStarted()
                    } else {
                        episodes.clear()
                        episodes.addAll(found)
                        if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) startPlayer()
                    }
                }
            }.start()
            return
        }
        startPlayer()
    }

    private fun scan(dir: DocumentFile, out: MutableList<Uri>) {
        for (f in dir.listFiles()) {
            if (f.isDirectory) {
                scan(f, out)
            } else {
                val type = f.type ?: ""
                val name = f.name?.lowercase() ?: ""
                if (type.startsWith("video/") || VIDEO_EXTENSIONS.any { name.endsWith(it) }) {
                    out.add(f.uri)
                }
            }
        }
    }

    private fun startPlayer() {
        if (player != null || episodes.isEmpty()) return
        val p = ExoPlayer.Builder(this).build()
        player = p
        playerView.player = p

        p.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                when (state) {
                    Player.STATE_READY -> {
                        consecutiveErrors = 0
                        if (pendingRandomSeek) {
                            pendingRandomSeek = false
                            val d = p.duration
                            if (d != C.TIME_UNSET && d > 0) p.seekTo(randomStart(d))
                            p.playWhenReady = true
                        }
                    }
                    Player.STATE_ENDED -> tune(randomPoint = false)
                    else -> {}
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                consecutiveErrors++
                if (consecutiveErrors > 5) {
                    Toast.makeText(
                        this@MainActivity,
                        "No se pudieron reproducir los videos de la carpeta",
                        Toast.LENGTH_LONG
                    ).show()
                } else {
                    tune(randomPoint = false)
                }
            }
        })

        // "Encender la tele": episodio aleatorio en un punto aleatorio
        tune(randomPoint = true)
    }

    /** Elige un episodio al azar (distinto al anterior) y lo reproduce. */
    private fun tune(randomPoint: Boolean) {
        val p = player ?: return
        if (episodes.isEmpty()) return

        var idx = Random.nextInt(episodes.size)
        if (episodes.size > 1) {
            while (idx == lastIndex) idx = Random.nextInt(episodes.size)
        }
        lastIndex = idx

        pendingRandomSeek = randomPoint
        p.setMediaItem(MediaItem.fromUri(episodes[idx]))
        // Si hay salto aleatorio, esperamos a conocer la duración antes de reproducir
        p.playWhenReady = !randomPoint
        p.prepare()
    }

    /** Punto de inicio: a veces el minuto 0, si no, cualquier punto hasta casi el final. */
    private fun randomStart(durationMs: Long): Long {
        if (Random.nextInt(100) < CHANCE_START_AT_ZERO) return 0L
        val maxStart = (durationMs - MIN_SECONDS_LEFT * 1000L).coerceAtLeast(0L)
        return Random.nextLong(maxStart + 1)
    }

    private fun releasePlayer() {
        playerView.player = null
        player?.release()
        player = null
    }
}
