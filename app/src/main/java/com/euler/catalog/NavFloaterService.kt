package com.euler.catalog

import android.accessibilityservice.AccessibilityService
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.IBinder
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView

/**
 * BOTÕES FLUTUANTES DE NAVEGAÇÃO — v212.
 *
 * Carros como o Geely EX2 e o Jetour T2 não têm botão de Voltar, Home ou Multitarefas na tela.
 * Alguns apps caem numa tela sem saída e os apps vão acumulando em segundo plano, pesando a central.
 * Este overlay põe uma barrinha flutuante com:
 *   modo "nav"   → ◀ Voltar · ⌂ Início · ▣ Recentes  (via AccessibilityService = o guardião)
 *   modo "close" → ◀ Voltar · ⌂ Início · ✕ Fechar tudo (Voltar/Home + mata apps pelo shell)
 *
 * Ligado/desligado pela tela de Configurações do carro (Store.navFloater / navModo).
 */
class NavFloaterService : android.app.Service() {
    private lateinit var wm: WindowManager
    private var bar: View? = null

    override fun onBind(i: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        startForegroundSafe()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!Store.navFloater(this)) { stopSelf(); return START_NOT_STICKY }
        mostrar()
        return START_STICKY
    }

    private fun pill(txt: String, onClick: () -> Unit): TextView {
        val b = TextView(this)
        b.text = txt; b.textSize = 20f; b.setTextColor(Color.WHITE)
        b.gravity = Gravity.CENTER
        val pad = dp(10); b.setPadding(pad + dp(4), pad, pad + dp(4), pad)
        val bg = GradientDrawable(); bg.setColor(Color.parseColor("#CC1C2430")); bg.cornerRadius = dp(14).toFloat()
        b.background = bg
        b.setOnClickListener { onClick() }
        return b
    }

    private fun mostrar() {
        remover()
        val modo = Store.navModo(this)
        val row = LinearLayout(this); row.orientation = LinearLayout.HORIZONTAL; row.gravity = Gravity.CENTER
        fun add(v: View) { val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT); lp.leftMargin = dp(6); lp.rightMargin = dp(6); row.addView(v, lp) }
        if (modo == "close") {
            add(pill("◀") { acao(AccessibilityService.GLOBAL_ACTION_BACK) })
            add(pill("⌂") { acaoHome() })
            add(pill("✕") { fecharApps() })
        } else {
            add(pill("◀") { acao(AccessibilityService.GLOBAL_ACTION_BACK) })
            add(pill("⌂") { acaoHome() })
            add(pill("▣") { acao(AccessibilityService.GLOBAL_ACTION_RECENTS) })
        }
        val type = if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                   else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            type, WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT)
        lp.gravity = Gravity.BOTTOM or Gravity.END
        lp.x = dp(16); lp.y = dp(90)
        // arrastar pra reposicionar
        var dx = 0; var dy = 0; var ix = 0f; var iy = 0f
        row.setOnTouchListener { _, ev ->
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> { dx = lp.x; dy = lp.y; ix = ev.rawX; iy = ev.rawY; false }
                MotionEvent.ACTION_MOVE -> {
                    lp.x = (dx - (ev.rawX - ix)).toInt().coerceAtLeast(0)
                    lp.y = (dy - (ev.rawY - iy)).toInt().coerceAtLeast(0)
                    try { wm.updateViewLayout(row, lp) } catch (_: Throwable) {}; true
                }
                else -> false
            }
        }
        try { wm.addView(row, lp); bar = row } catch (_: Throwable) { stopSelf() }
    }

    private fun acao(action: Int) {
        val svc = AutostartService.instance
        if (svc != null) { try { svc.performGlobalAction(action) } catch (_: Throwable) {} }
        else {
            // sem acessibilidade ativa: cai pro keyevent via shell (back=4, recents=187)
            val key = if (action == AccessibilityService.GLOBAL_ACTION_RECENTS) 187 else 4
            Thread { try { AdbShell.run(applicationContext, "input keyevent $key", 5000) } catch (_: Throwable) {} }.start()
        }
    }

    private fun acaoHome() {
        try {
            startActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Throwable) {
            val svc = AutostartService.instance
            if (svc != null) try { svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME) } catch (_: Throwable) {}
        }
    }

    /** Fecha apps abertos: volta pra home e mata processos em 2º plano pelo shell (am kill-all). */
    private fun fecharApps() {
        acaoHome()
        Thread { try { AdbShell.run(applicationContext, "am kill-all 2>&1; echo ok", 8000) } catch (_: Throwable) {} }.start()
    }

    private fun remover() {
        val b = bar ?: return; bar = null
        try { wm.removeView(b) } catch (_: Throwable) {}
    }

    override fun onDestroy() { remover(); super.onDestroy() }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun startForegroundSafe() {
        try {
            val ch = "ubyd_nav"
            if (Build.VERSION.SDK_INT >= 26) {
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                nm.createNotificationChannel(NotificationChannel(ch, "Botões flutuantes", NotificationManager.IMPORTANCE_MIN))
            }
            val n: Notification = (if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, ch) else @Suppress("DEPRECATION") Notification.Builder(this))
                .setContentTitle("Botões de navegação").setSmallIcon(R.mipmap.ic_launcher).build()
            if (Build.VERSION.SDK_INT >= 34) startForeground(47, n, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            else startForeground(47, n)
        } catch (_: Exception) {}
    }

    companion object {
        fun aplicar(ctx: Context) {
            val i = Intent(ctx, NavFloaterService::class.java)
            if (Store.navFloater(ctx)) { try { if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i) } catch (_: Throwable) {} }
            else { try { ctx.stopService(i) } catch (_: Throwable) {} }
        }
    }
}
