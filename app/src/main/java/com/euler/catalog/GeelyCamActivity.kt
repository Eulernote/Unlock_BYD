package com.euler.catalog

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Visualização ao vivo das câmeras do Geely (bdstar.render.engine → SurfaceView).
 * Abre a câmera pedida (avm/traseira/esquerda/direita) e deixa trocar na hora. Usada pela
 * "câmera ao ligar a seta" (abre o lado) e por um botão de teste no menu oculto.
 */
class GeelyCamActivity : Activity(), SurfaceHolder.Callback {
    private var previewType = "avm"
    private var cameraId = "avm"
    private lateinit var surface: SurfaceView
    private lateinit var titulo: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        instance = this
        previewType = intent.getStringExtra("preview") ?: "avm"
        cameraId = intent.getStringExtra("cam") ?: "avm"

        val root = FrameLayout(this)
        root.setBackgroundColor(Color.BLACK)
        surface = SurfaceView(this)
        surface.holder.addCallback(this)
        root.addView(surface, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        titulo = TextView(this)
        titulo.setTextColor(Color.WHITE); titulo.textSize = 14f; titulo.setPadding(24, 16, 24, 16)
        titulo.setBackgroundColor(0x88000000.toInt())
        root.addView(titulo, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START))

        // Botões de troca de câmera
        val barra = LinearLayout(this); barra.orientation = LinearLayout.HORIZONTAL
        fun bcam(txt: String, cam: String, prev: String) {
            val b = Button(this); b.text = txt
            b.setOnClickListener { cameraId = cam; previewType = prev; reattach(); atualizaTitulo() }
            barra.addView(b)
        }
        bcam("AVM", "avm", "avm"); bcam("Traseira", "rvc", "rvc"); bcam("Esquerda", "left", "avm"); bcam("Direita", "right", "avm")
        root.addView(barra, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL))

        val fechar = Button(this); fechar.text = "✕"
        fechar.setOnClickListener { finish() }
        root.addView(fechar, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END))

        setContentView(root)
        atualizaTitulo()
    }

    private fun atualizaTitulo() {
        val ok = if (BdstarEvs.isAvailable()) "" else "  (bdstar.render.engine indisponível)"
        titulo.text = "Câmera Geely: $cameraId / $previewType$ok"
    }

    private fun reattach() {
        val s = surface.holder.surface ?: return
        Thread { try { BdstarEvs.attach(s, previewType, cameraId) } catch (_: Throwable) {} }.start()
    }

    override fun surfaceCreated(holder: SurfaceHolder) { reattach() }
    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) { reattach() }
    override fun surfaceDestroyed(holder: SurfaceHolder) {}

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    companion object {
        @Volatile private var instance: GeelyCamActivity? = null

        /** side: 1=esquerda, 2=direita (BCM_TURN_LEVER), 0=traseira. */
        fun openSide(ctx: Context, side: Int) {
            val cam = when (side) { 1 -> "left"; 2 -> "right"; else -> "rvc" }
            val prev = if (side == 0) "rvc" else "avm"
            open(ctx, prev, cam)
        }

        fun open(ctx: Context, previewType: String, cameraId: String) {
            try {
                val i = Intent(ctx, GeelyCamActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    .putExtra("preview", previewType).putExtra("cam", cameraId)
                ctx.startActivity(i)
            } catch (_: Throwable) {}
        }

        fun fecharSeAberta() { try { instance?.finish() } catch (_: Throwable) {} }
    }
}
