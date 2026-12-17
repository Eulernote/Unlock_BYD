package com.euler.catalog

import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.HandlerThread
import android.os.Parcelable
import android.provider.Settings
import android.service.notification.NotificationListenerService

/** v235: ouvinte de notificações vazio — só existe para o Android liberar a leitura das sessões de mídia. */
class MusicaListener : NotificationListenerService()

/**
 * v235 — MÚSICA DOS NOSSOS APPS NO PAINEL DE INSTRUMENTOS (Chery/Jaecoo/Omoda, DesaySV).
 *
 * O cluster só mostra música das fontes do próprio carro (Bluetooth, USB, CarPlay). Apps instalados
 * (YouTube/Spotify ReVanced, Deezer…) têm MediaSession, mas não chegam lá. Aqui lemos a sessão ativa
 * e mandamos título/artista/capa, play/pause e tempo pela CarLan (MUSIC_ID3_INFO / PLAY_STATUS /
 * PLAY_TIME), como o serviço do próprio painel faz — mesma forma do jconfig-carbus (ClusterMedia).
 * O carro sobrescreve o card quando a fonte dele muda. Tudo por reflexão: se a central não tiver as
 * classes, não faz nada.
 */
object ClusterMusica {
    private const val EV_ID3 = 721397
    private const val EV_STATUS = 721398
    private const val EV_TEMPO = 721403
    private const val PKG_BEAN = "com.desaysv.ivi.vdb.event.id.carlan.bean."
    private const val BRANCO = " "

    @Volatile private var ligado = false
    private var thread: HandlerThread? = null
    private var h: Handler? = null
    private var controller: MediaController? = null
    private var ultimaCapa: String? = null
    @Volatile var ultimoEstado: String = "parado"

    fun componente(ctx: Context) = ComponentName(ctx, MusicaListener::class.java)

    /**
     * v240: para a reprodução dos apps indicados (ou de todos os de terceiros, se [pacotes] for null).
     * Usado pelo "fechar tudo": app tocando música (YouTube…) roda um serviço em primeiro plano que o
     * Android não deixa encerrar sem shell — mas aceita o "parar" pela sessão de mídia.
     * Devolve os pacotes que estavam tocando e receberam o parar.
     */
    fun pararMidia(ctx: Context, pacotes: Collection<String>?): List<String> {
        val app = ctx.applicationContext
        val parados = ArrayList<String>()
        try {
            val msm = app.getSystemService(Context.MEDIA_SESSION_SERVICE) as android.media.session.MediaSessionManager
            val sessoes = msm.getActiveSessions(componente(app))
            for (s in sessoes) {
                val p = s.packageName ?: continue
                if (p == app.packageName || p.startsWith("com.desaysv") || p.startsWith("com.android")) continue
                if (pacotes != null && p !in pacotes) {
                    // app de terceiro tocando que não foi "aberto" pelo nosso registro (ex.: aberto antes do app iniciar)
                    val terceiro = try { (app.packageManager.getApplicationInfo(p, 0).flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) == 0 } catch (_: Throwable) { false }
                    if (!terceiro) continue
                }
                try { s.transportControls.pause() } catch (_: Throwable) {}
                try { s.transportControls.stop() } catch (_: Throwable) {}
                parados.add(p)
            }
        } catch (_: Throwable) {}
        return parados
    }

    /** Libera o ouvinte de notificações nas configurações (precisa de WRITE_SECURE_SETTINGS). */
    fun liberarOuvinte(ctx: Context): Boolean = try {
        val cr = ctx.contentResolver
        val comp = componente(ctx).flattenToString()
        val cur = Settings.Secure.getString(cr, "enabled_notification_listeners") ?: ""
        if (!cur.split(':').any { it.equals(comp, true) }) {
            if (Autocura.temWriteSecure(ctx)) Settings.Secure.putString(cr, "enabled_notification_listeners", (cur.split(':').filter { it.isNotBlank() } + comp).joinToString(":"))
        }
        (Settings.Secure.getString(cr, "enabled_notification_listeners") ?: "").contains(comp, true)
    } catch (_: Throwable) { false }

    fun iniciar(ctx: Context) {
        if (ligado || !(DesayBus.isDesay() || Store.isChery(ctx))) return
        val app = ctx.applicationContext
        val t = HandlerThread("ubyd-cluster-musica").also { it.start() }
        thread = t; h = Handler(t.looper)
        h?.post {
            try {
                if (!liberarOuvinte(app)) { ultimoEstado = "sem acesso às sessões de mídia (falta WRITE_SECURE_SETTINGS)"; return@post }
                val msm = app.getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
                val ouvir = MediaSessionManager.OnActiveSessionsChangedListener { lista -> escolher(app, lista) }
                msm.addOnActiveSessionsChangedListener(ouvir, componente(app), h)
                escolher(app, msm.getActiveSessions(componente(app)))
                ligado = true
                ultimoEstado = "ouvindo"
            } catch (e: Throwable) { ultimoEstado = "falhou: ${e.javaClass.simpleName} ${e.message}" }
        }
    }

    private val cb = object : MediaController.Callback() {
        override fun onMetadataChanged(metadata: MediaMetadata?) { appCtx?.let { publicar(it) } }
        override fun onPlaybackStateChanged(state: PlaybackState?) { appCtx?.let { publicar(it) } }
    }
    @Volatile private var appCtx: Context? = null

    private fun escolher(ctx: Context, lista: List<MediaController>?) {
        appCtx = ctx
        // só apps instalados (as fontes do carro já vão sozinhas ao cluster)
        val c = lista?.firstOrNull { !it.packageName.startsWith("com.desaysv") && it.packageName != ctx.packageName &&
            it.playbackState?.state == PlaybackState.STATE_PLAYING }
            ?: lista?.firstOrNull { !it.packageName.startsWith("com.desaysv") && it.packageName != ctx.packageName }
        if (c?.sessionToken == controller?.sessionToken) return
        try { controller?.unregisterCallback(cb) } catch (_: Throwable) {}
        controller = c
        if (c != null) { try { c.registerCallback(cb, h) } catch (_: Throwable) {}; ultimaCapa = null; publicar(ctx) }
    }

    private fun evento(cls: String, id: Int, setters: List<Pair<String, Any>>): Parcelable {
        val k = Class.forName(PKG_BEAN + cls)
        val o = k.getConstructor().newInstance()
        for ((m, v) in setters) {
            val mm = k.methods.firstOrNull { it.name == m && it.parameterTypes.size == 1 } ?: continue
            mm.invoke(o, if (mm.parameterTypes[0] == String::class.java) v.toString() else v)
        }
        return k.methods.first { it.name == "createEvent" && it.parameterTypes.size == 2 }.invoke(null, id, o) as Parcelable
    }

    private fun capaBase64(bmp: Bitmap?): String {
        if (bmp == null) return BRANCO
        return try {
            val b = if (bmp.width > 300 || bmp.height > 300) Bitmap.createScaledBitmap(bmp, 256, 256, true) else bmp
            val out = java.io.ByteArrayOutputStream()
            b.compress(Bitmap.CompressFormat.JPEG, 60, out)
            android.util.Base64.encodeToString(out.toByteArray(), android.util.Base64.DEFAULT)
        } catch (_: Throwable) { BRANCO }
    }

    private fun publicar(ctx: Context) {
        val c = controller ?: return
        try {
            val md = c.metadata
            val st = c.playbackState
            val titulo = md?.getString(MediaMetadata.METADATA_KEY_TITLE)?.ifBlank { null } ?: BRANCO
            val artista = (md?.getString(MediaMetadata.METADATA_KEY_ARTIST) ?: md?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST))?.ifBlank { null } ?: BRANCO
            val capa = capaBase64(md?.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART) ?: md?.getBitmap(MediaMetadata.METADATA_KEY_ART))
            val mudouCapa = capa != ultimaCapa
            DesayBus.setParcelable(ctx, DesayBus.Svc.CAR_LAN, evento("VDMusicID3Info", EV_ID3, listOf(
                "setOrigin" to 4, "setSongIndex" to 0, "setSongName" to titulo, "setSongArtist" to artista,
                "setSongAlbum" to BRANCO, "setSongSchools" to BRANCO, "setSongAges" to BRANCO,
                "setIsChangeAlbumPic" to mudouCapa.toString(), "setSongAlbumPicture" to capa)))
            ultimaCapa = capa
            val tocando = st?.state == PlaybackState.STATE_PLAYING
            DesayBus.setParcelable(ctx, DesayBus.Svc.CAR_LAN, evento("VDMusicPlayStatus", EV_STATUS, listOf(
                "setMusicPlayStatus" to if (tocando) "Play" else "Pause")))
            val dur = md?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L
            val pos = st?.position ?: 0L
            DesayBus.setParcelable(ctx, DesayBus.Svc.CAR_LAN, evento("VDMusicPlayTime", EV_TEMPO, listOf(
                "setCurrentPlayingTime" to pos.coerceIn(0, Int.MAX_VALUE.toLong()).toInt(),
                "setTotalPlayTime" to dur.coerceIn(0, Int.MAX_VALUE.toLong()).toInt())))
            ultimoEstado = "enviado: ${c.packageName} · $titulo"
        } catch (e: Throwable) { ultimoEstado = "falhou ao enviar: ${(e.cause ?: e).javaClass.simpleName} ${(e.cause ?: e).message}" }
    }
}
