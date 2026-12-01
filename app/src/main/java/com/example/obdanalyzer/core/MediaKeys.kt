package com.example.obdanalyzer.core

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.SystemClock
import android.provider.Settings as AndroidSettings
import android.view.KeyEvent
import com.example.obdanalyzer.service.MediaListener

/**
 * Commandes de la musique en cours (Spotify, radio, YouTube Music…) et du volume.
 * 1. Si l'accès « contrôle de la musique » est donné : on pilote directement l'appli qui joue (le plus fiable).
 * 2. Sinon : touches multimédia simulées, que certains autoradios ignorent.
 * Pour le volume, on règle à la fois le son multimédia et le volume « suggéré » du système,
 * que beaucoup d'autoradios relient à leur amplificateur.
 */
object MediaKeys {
    private fun am(ctx: Context) = ctx.getSystemService(AudioManager::class.java)

    /** L'accès « contrôle de la musique » (écoute des notifications) est-il accordé ? */
    fun hasAccess(ctx: Context): Boolean {
        val flat = AndroidSettings.Secure.getString(ctx.contentResolver, "enabled_notification_listeners") ?: return false
        return flat.split(":").any { it.contains(ctx.packageName) }
    }

    /** Ouvre l'écran Android où l'on autorise l'accès. */
    fun openAccessSettings(ctx: Context) {
        runCatching { ctx.startActivity(Intent(AndroidSettings.ACTION_NOTIFICATION_LISTENER_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    }

    /** Fiche de l'appli dans les réglages Android (menu ⋮ › « Autoriser les paramètres restreints »). */
    fun openAppInfo(ctx: Context) {
        runCatching {
            ctx.startActivity(Intent(AndroidSettings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.parse("package:${ctx.packageName}"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    /** Android bloque-t-il l'accès (« Paramètre restreint », appli installée depuis un fichier) ? */
    fun isRestricted(ctx: Context): Boolean = runCatching {
        val ao = ctx.getSystemService(android.app.AppOpsManager::class.java)
        ao.unsafeCheckOpNoThrow("android:access_restricted_settings", ctx.applicationInfo.uid, ctx.packageName) == android.app.AppOpsManager.MODE_ERRORED
    }.getOrDefault(false)

    private var hinted = false

    /** Appli qui joue (ou la dernière active). */
    private fun controller(ctx: Context): MediaController? = runCatching {
        if (!hasAccess(ctx)) {
            if (!hinted) { hinted = true; ObdManager.toast("Si les boutons musique ne réagissent pas : Réglages › Autoradio › « Autoriser le contrôle de la musique ».") }
            return null
        }
        val msm = ctx.getSystemService(MediaSessionManager::class.java) ?: return null
        val list = msm.getActiveSessions(ComponentName(ctx, MediaListener::class.java))
        list.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING } ?: list.firstOrNull()
    }.getOrNull()

    fun volumeDown(ctx: Context) = volume(ctx, AudioManager.ADJUST_LOWER)
    fun volumeUp(ctx: Context) = volume(ctx, AudioManager.ADJUST_RAISE)

    private var volHinted = false

    /**
     * Volume : d'abord le son multimédia d'Android (relié à l'ampli sur la plupart des autoradios),
     * puis, s'il n'a pas bougé, le volume de l'appli qui joue (lecture à distance, Bluetooth),
     * puis le volume « suggéré » du système. Une seule méthode agit par appui.
     */
    private fun volume(ctx: Context, dir: Int) {
        val a = am(ctx) ?: return
        val s = AudioManager.STREAM_MUSIC
        if (a.isVolumeFixed) {
            if (!volHinted) { volHinted = true; ObdManager.toast("Cet autoradio règle le son par son propre ampli : les applis ne peuvent pas changer le volume. Utilisez le bouton de volume ou les commandes au volant.") }
            return
        }
        val before = a.getStreamVolume(s)
        val max = a.getStreamMaxVolume(s)
        val min = if (android.os.Build.VERSION.SDK_INT >= 28) a.getStreamMinVolume(s) else 0
        val atLimit = (dir == AudioManager.ADJUST_RAISE && before >= max) || (dir == AudioManager.ADJUST_LOWER && before <= min)
        runCatching { a.adjustStreamVolume(s, dir, AudioManager.FLAG_SHOW_UI) }
        if (a.getStreamVolume(s) != before || atLimit) return
        // le son multimédia n'a pas bougé : on essaie l'appli qui joue, puis le volume du système
        val c = controller(ctx)
        if (c != null && runCatching { c.adjustVolume(dir, AudioManager.FLAG_SHOW_UI) }.isSuccess &&
            c.playbackInfo?.playbackType == MediaController.PlaybackInfo.PLAYBACK_TYPE_REMOTE) return
        runCatching { a.adjustSuggestedStreamVolume(dir, AudioManager.USE_DEFAULT_STREAM_TYPE, AudioManager.FLAG_SHOW_UI) }
        if (a.getStreamVolume(s) == before && !volHinted) {
            volHinted = true
            ObdManager.toast("Le volume n'a pas changé (son multimédia ${before}/$max). Cet autoradio gère sans doute le son par son propre ampli.")
        }
    }

    /** Envoie une touche multimédia simulée (solution de secours). */
    private fun key(ctx: Context, code: Int) = runCatching {
        val a = am(ctx) ?: return@runCatching
        val t = SystemClock.uptimeMillis()
        a.dispatchMediaKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_DOWN, code, 0))
        a.dispatchMediaKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_UP, code, 0))
    }

    fun playPause(ctx: Context) {
        val c = controller(ctx)
        if (c != null) runCatching {
            if (c.playbackState?.state == PlaybackState.STATE_PLAYING) c.transportControls.pause() else c.transportControls.play()
        } else key(ctx, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
    }
    fun previous(ctx: Context) { controller(ctx)?.let { runCatching { it.transportControls.skipToPrevious() } } ?: key(ctx, KeyEvent.KEYCODE_MEDIA_PREVIOUS) }
    fun next(ctx: Context) { controller(ctx)?.let { runCatching { it.transportControls.skipToNext() } } ?: key(ctx, KeyEvent.KEYCODE_MEDIA_NEXT) }

    /** Infos pour comprendre pourquoi le volume ne réagit pas sur un autoradio. */
    fun volumeInfo(ctx: Context): String {
        val a = am(ctx) ?: return "Volume : inaccessible"
        val s = AudioManager.STREAM_MUSIC
        val auto = ctx.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_AUTOMOTIVE)
        return "Volume multimédia ${a.getStreamVolume(s)}/${a.getStreamMaxVolume(s)}" +
            (if (a.isVolumeFixed) " · volume bloqué par l'autoradio" else "") +
            (if (auto) " · système Android Automotive" else "") +
            " · modèle ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}"
    }

    /** Applis lançables de l'autoradio (nom, paquet), pour choisir celle qui règle le son. */
    fun launchableApps(ctx: Context): List<Pair<String, String>> = runCatching {
        val pm = ctx.packageManager
        pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
            .map { it.loadLabel(pm).toString() to it.activityInfo.packageName }
            .filter { it.second != ctx.packageName }.distinctBy { it.second }.sortedBy { it.first.lowercase() }
    }.getOrDefault(emptyList())

    private val soundNames = Regex("^(son|sound|sons|audio|ampli|amplificateur|eq|égaliseur|egaliseur|equalizer|dsp|effets sonores)$", RegexOption.IGNORE_CASE)

    /** Appli du son : celle choisie dans les réglages, sinon celle qui s'appelle « Son », « Sound », « EQ », « DSP »… */
    fun soundApp(ctx: Context): Pair<String, String>? {
        val apps = launchableApps(ctx)
        val chosen = ObdManager.settings.value.soundPkg
        return apps.firstOrNull { it.second == chosen } ?: apps.firstOrNull { soundNames.matches(it.first.trim()) }
    }

    /** Ouvre l'appli du son de l'autoradio (le vrai volume y est géré), sinon les réglages du son d'Android. */
    fun openSound(ctx: Context) {
        val app = soundApp(ctx)
        val i = app?.let { ctx.packageManager.getLaunchIntentForPackage(it.second) }
        runCatching {
            if (i != null) ctx.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            else {
                ObdManager.toast("Appli du son introuvable : choisissez-la dans Réglages › Autoradio.")
                ctx.startActivity(Intent(AndroidSettings.ACTION_SOUND_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
        }
    }

    const val SPOTIFY = "com.spotify.music"

    /** Ouvre Spotify ; s'il n'est pas installé, ouvre sa page dans le Play Store. Renvoie false si rien n'a pu s'ouvrir. */
    fun openSpotify(ctx: Context): Boolean {
        val launch = ctx.packageManager.getLaunchIntentForPackage(SPOTIFY)
        val i = launch ?: Intent(Intent.ACTION_VIEW, android.net.Uri.parse("market://details?id=$SPOTIFY"))
        return runCatching { ctx.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); true }.getOrElse {
            runCatching {
                ctx.startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://open.spotify.com")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); true
            }.getOrDefault(false)
        }
    }

    fun isPlaying(ctx: Context): Boolean =
        controller(ctx)?.playbackState?.state == PlaybackState.STATE_PLAYING || am(ctx)?.isMusicActive == true
}
