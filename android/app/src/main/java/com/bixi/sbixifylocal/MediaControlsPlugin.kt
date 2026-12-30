package com.bixi.sbixifylocal

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import android.util.Base64
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.media.app.NotificationCompat.MediaStyle
import androidx.media.session.MediaButtonReceiver
import com.getcapacitor.JSObject
import com.getcapacitor.Plugin
import com.getcapacitor.PluginCall
import com.getcapacitor.PluginMethod
import com.getcapacitor.annotation.CapacitorPlugin
import androidx.core.view.WindowCompat

// Fa da ponte fra lo stato di riproduzione (gestito in JavaScript, dentro la WebView) e
// una vera notifica media Android con MediaSession: senza questo, a schermo spento
// Android sospende la pagina web e la riproduzione si ferma dopo pochi secondi. La
// notifica in stile media (copertina, titolo, tasti prec/play/succ) e i tasti
// fisici/cuffie/auto passano da qui, che poi rimanda l'azione a JS tramite un evento.
@CapacitorPlugin(name = "MediaControls")
class MediaControlsPlugin : Plugin() {

    companion object {
        const val CHANNEL_ID = "sbixilocal_playback"
        var instance: MediaControlsPlugin? = null
        // Dopo quanto tempo senza riproduzione la notifica viene tolta.
        private const val IDLE_TIMEOUT_MS = 60_000L
    }

    private val idleHandler = Handler(Looper.getMainLooper())
    private var idleScheduled = false
    private var idleDismissed = false
    // Toglie notifica e servizio, ma lascia viva la MediaSession per il tasto play delle cuffie.
    private val idleRunnable = Runnable {
        idleScheduled = false
        if (!currentIsPlaying) {
            idleDismissed = true
            removeNotification()
        }
    }

    private fun cancelIdleTimeout() {
        idleHandler.removeCallbacks(idleRunnable)
        idleScheduled = false
        idleDismissed = false
    }

    private fun removeNotification() {
        PlaybackService.instance?.stopPlaybackService()
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.cancel(PlaybackService.NOTIF_ID)
    }

    private var mediaSession: MediaSessionCompat? = null
    private var currentTitle = "SbixiLocal"
    private var currentArtist = ""
    private var currentArtwork: Bitmap? = null
    private var currentDurationMs = 0L
    private var currentPositionMs = 0L
    private var currentIsPlaying = false
    private var hasActiveTrack = false

    // Cuffie/auricolari Bluetooth (o cavo) che si spengono o si scollegano: Android manda
    // BECOMING_NOISY, altrimenti la musica passerebbe all'altoparlante del telefono. Qui si
    // manda "pause" alla pagina, che mette in pausa solo se sta davvero suonando.
    private var noisyReceiver: BroadcastReceiver? = null

    // Colore icone richiesto dalla pagina (true = icone nere). Resta memorizzato e viene
    // ripristinato a ogni ridisegno se il sistema o Capacitor lo cambiano.
    private var wantDarkIcons = false
    private var barsGuardInstalled = false

    private fun enforceStatusBarIcons() {
        val act = activity ?: return
        val controller = WindowCompat.getInsetsController(act.window, act.window.decorView)
        if (controller.isAppearanceLightStatusBars != wantDarkIcons) {
            controller.isAppearanceLightStatusBars = wantDarkIcons
        }
    }

    @PluginMethod
    fun setStatusBarLightIcons(call: PluginCall) {
        val light = call.getBoolean("light", false) ?: false
        activity?.runOnUiThread {
            wantDarkIcons = light
            val decor = activity.window.decorView
            if (!barsGuardInstalled) {
                barsGuardInstalled = true
                decor.viewTreeObserver.addOnPreDrawListener {
                    enforceStatusBarIcons()
                    true
                }
            }
            enforceStatusBarIcons()
            decor.invalidate()
        }
        call.resolve()
    }

    override fun handleOnResume() {
        super.handleOnResume()
        activity?.runOnUiThread { enforceStatusBarIcons() }
    }

    override fun load() {
        instance = this
        createNotificationChannel()
        setupMediaSession()
        registerNoisyReceiver()
    }

    private fun registerNoisyReceiver() {
        if (noisyReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                    notifyListeners("pause", JSObject())
                }
            }
        }
        try {
            ContextCompat.registerReceiver(
                context, receiver, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
                ContextCompat.RECEIVER_EXPORTED
            )
            noisyReceiver = receiver
        } catch (e: Exception) { /* non bloccante */ }
    }

    private fun unregisterNoisyReceiver() {
        val receiver = noisyReceiver ?: return
        try { context.unregisterReceiver(receiver) } catch (e: Exception) { /* già rimosso */ }
        noisyReceiver = null
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID, "Riproduzione musica", NotificationManager.IMPORTANCE_LOW
            )
            channel.setShowBadge(false)
            channel.setSound(null, null)
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(channel)
        }
    }

    private fun setupMediaSession() {
        val session = MediaSessionCompat(context, "SbixiLocalSession")
        session.setCallback(object : MediaSessionCompat.Callback() {
            override fun onPlay() { notifyListeners("play", JSObject()) }
            override fun onPause() { notifyListeners("pause", JSObject()) }
            override fun onSkipToNext() { notifyListeners("next", JSObject()) }
            override fun onSkipToPrevious() { notifyListeners("prev", JSObject()) }
            override fun onSeekTo(pos: Long) {
                val data = JSObject()
                data.put("positionMs", pos)
                notifyListeners("seek", data)
            }
            override fun onStop() { notifyListeners("pause", JSObject()) }
        })
        session.isActive = true
        mediaSession = session
    }

    fun getMediaSession(): MediaSessionCompat? = mediaSession

    // Spegne tutto: sessione media, servizio in primo piano e notifica. Chiamato quando
    // l'app viene chiusa (swipe dai recenti, distruzione dell'Activity).
    fun shutdown() {
        cancelIdleTimeout()
        hasActiveTrack = false
        currentIsPlaying = false
        try {
            mediaSession?.isActive = false
            mediaSession?.release()
        } catch (e: Exception) { /* già rilasciata */ }
        mediaSession = null
        PlaybackService.instance?.stopPlaybackService()
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.cancel(PlaybackService.NOTIF_ID)
    }

    // La pagina web sta per sparire: la notifica non deve sopravviverle.
    override fun handleOnDestroy() {
        unregisterNoisyReceiver()
        shutdown()
        if (instance === this) instance = null
        super.handleOnDestroy()
    }

    // Chiamato da JS (in un'unica chiamata, per non dover sincronizzare più stati)
    // ogni volta che cambia qualcosa di rilevante: nuovo brano, play/pausa, avanzamento.
    @PluginMethod
    fun updateNowPlaying(call: PluginCall) {
        currentTitle = call.getString("title") ?: "SbixiLocal"
        currentArtist = call.getString("artist") ?: ""
        currentDurationMs = (call.getInt("durationMs") ?: 0).toLong()
        currentPositionMs = (call.getInt("positionMs") ?: 0).toLong()
        currentIsPlaying = call.getBoolean("isPlaying") ?: false
        hasActiveTrack = true

        // La pagina manda la copertina solo quando cambia: se il campo manca resta quella attuale.
        if (call.data.has("artworkBase64")) {
            val artworkBase64 = call.getString("artworkBase64")
            currentArtwork = if (!artworkBase64.isNullOrEmpty()) {
                try {
                    val bytes = Base64.decode(artworkBase64, Base64.DEFAULT)
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                } catch (e: Exception) { null }
            } else null
        }

        updateSessionMetadata()
        updateSessionPlaybackState()

        // Il conto parte quando si smette di suonare (o all'apertura) e non riparte
        // a ogni aggiornamento di copertina o posizione.
        if (currentIsPlaying) {
            cancelIdleTimeout()
        } else if (!idleScheduled && !idleDismissed) {
            idleScheduled = true
            idleHandler.postDelayed(idleRunnable, IDLE_TIMEOUT_MS)
        }
        if (!idleDismissed) pushNotification()
        call.resolve()
    }

    // Chiamato quando l'app chiude del tutto la riproduzione (playlist svuotata):
    // toglie la notifica e ferma il servizio in primo piano.
    @PluginMethod
    fun clearNowPlaying(call: PluginCall) {
        cancelIdleTimeout()
        hasActiveTrack = false
        currentIsPlaying = false
        PlaybackService.instance?.stopPlaybackService()
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.cancel(PlaybackService.NOTIF_ID)
        call.resolve()
    }

    private fun updateSessionMetadata() {
        val builder = MediaMetadataCompat.Builder()
            .putString(MediaMetadataCompat.METADATA_KEY_TITLE, currentTitle)
            .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, currentArtist)
            .putLong(MediaMetadataCompat.METADATA_KEY_DURATION, currentDurationMs)
        if (currentArtwork != null) {
            builder.putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, currentArtwork)
        }
        mediaSession?.setMetadata(builder.build())
    }

    private fun updateSessionPlaybackState() {
        val state = if (currentIsPlaying) PlaybackStateCompat.STATE_PLAYING else PlaybackStateCompat.STATE_PAUSED
        val actions = PlaybackStateCompat.ACTION_PLAY or
            PlaybackStateCompat.ACTION_PAUSE or
            PlaybackStateCompat.ACTION_PLAY_PAUSE or
            PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
            PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS or
            PlaybackStateCompat.ACTION_SEEK_TO
        val playbackState = PlaybackStateCompat.Builder()
            .setActions(actions)
            .setState(state, currentPositionMs, 1f)
            .build()
        mediaSession?.setPlaybackState(playbackState)
    }

    // Avvia il servizio in primo piano se non è già attivo, altrimenti aggiorna
    // semplicemente la notifica già mostrata (niente bisogno di richiamare
    // startForeground ogni volta, solo la prima).
    private fun pushNotification() {
        if (!hasActiveTrack) return
        val running = PlaybackService.instance
        if (running == null) {
            val intent = Intent(context, PlaybackService::class.java)
            // Android può rifiutare l'avvio dal background: la musica non deve risentirne.
            try { ContextCompat.startForegroundService(context, intent) } catch (e: Exception) { }
        } else {
            running.updateNotification(buildCurrentNotification()!!)
        }
    }

    // Richiamata da PlaybackService quando parte, per avere subito la notifica da
    // mostrare in startForeground(). Ritorna null se non c'è ancora nulla in
    // riproduzione (il servizio, in quel caso, si ferma da solo).
    fun buildCurrentNotification(): Notification? {
        if (!hasActiveTrack) return null

        val playPauseIcon = if (currentIsPlaying) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play
        val playPauseAction = if (currentIsPlaying) PlaybackStateCompat.ACTION_PAUSE else PlaybackStateCompat.ACTION_PLAY

        val openAppIntent = Intent(context, MainActivity::class.java)
        val contentIntent = android.app.PendingIntent.getActivity(
            context, 0, openAppIntent,
            android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
        )

        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(currentTitle)
            .setContentText(currentArtist)
            .setContentIntent(contentIntent)
            .setOnlyAlertOnce(true)
            .setOngoing(currentIsPlaying)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .addAction(
                android.R.drawable.ic_media_previous, "Precedente",
                MediaButtonReceiver.buildMediaButtonPendingIntent(
                    context, android.content.ComponentName(context, PlaybackService::class.java), PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS
                )
            )
            .addAction(
                playPauseIcon, "Play/Pausa",
                MediaButtonReceiver.buildMediaButtonPendingIntent(
                    context, android.content.ComponentName(context, PlaybackService::class.java), playPauseAction
                )
            )
            .addAction(
                android.R.drawable.ic_media_next, "Successivo",
                MediaButtonReceiver.buildMediaButtonPendingIntent(
                    context, android.content.ComponentName(context, PlaybackService::class.java), PlaybackStateCompat.ACTION_SKIP_TO_NEXT
                )
            )
            .setStyle(
                MediaStyle()
                    .setMediaSession(mediaSession?.sessionToken)
                    .setShowActionsInCompactView(0, 1, 2)
            )
            .setPriority(NotificationCompat.PRIORITY_LOW)

        if (currentArtwork != null) builder.setLargeIcon(currentArtwork)

        return builder.build()
    }
}
