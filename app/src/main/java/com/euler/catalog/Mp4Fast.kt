package com.euler.catalog

import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer

/**
 * v228 — pós-processamento de cada clipe gravado:
 *  1) FASTSTART: o MediaMuxer grava o índice (moov) no FIM do MP4, então o navegador precisava baixar o
 *     arquivo inteiro antes de tocar. Aqui o moov vai para o começo (mesmo algoritmo do qt-faststart:
 *     move o atom e soma o tamanho dele nos offsets stco/co64). Se algo der errado, o original fica.
 *  2) MINIATURA: um JPG pequeno (<nome>.jpg) com o 1º quadro, para a lista de gravações do painel.
 */
object Mp4Fast {

    private class Atom(val type: String, val start: Long, val size: Long)

    private fun topAtoms(raf: RandomAccessFile): List<Atom>? {
        val out = ArrayList<Atom>(); var pos = 0L; val len = raf.length()
        val h = ByteArray(16)
        while (pos + 8 <= len) {
            raf.seek(pos); raf.readFully(h, 0, 8)
            var size = ByteBuffer.wrap(h, 0, 4).int.toLong() and 0xffffffffL
            val type = String(h, 4, 4, Charsets.ISO_8859_1)
            if (size == 1L) { raf.readFully(h, 8, 8); size = ByteBuffer.wrap(h, 8, 8).long }
            else if (size == 0L) size = len - pos
            if (size < 8 || pos + size > len) return null
            out.add(Atom(type, pos, size)); pos += size
        }
        return out
    }

    /** Soma delta em todos os stco/co64 dentro do moov (em memória). false se estourar 32 bits. */
    private fun patch(b: ByteBuffer, from: Int, to: Int, delta: Long): Boolean {
        var p = from
        while (p + 8 <= to) {
            val size = b.getInt(p).toLong() and 0xffffffffL
            val type = String(byteArrayOf(b.get(p + 4), b.get(p + 5), b.get(p + 6), b.get(p + 7)), Charsets.ISO_8859_1)
            if (size < 8 || p + size > to) return true
            val end = (p + size).toInt()
            when (type) {
                "moov", "trak", "mdia", "minf", "stbl", "edts" -> if (!patch(b, p + 8, end, delta)) return false
                "stco" -> {
                    val n = b.getInt(p + 12)
                    for (i in 0 until n) {
                        val o = p + 16 + i * 4
                        val v = (b.getInt(o).toLong() and 0xffffffffL) + delta
                        if (v > 0xffffffffL) return false
                        b.putInt(o, v.toInt())
                    }
                }
                "co64" -> {
                    val n = b.getInt(p + 12)
                    for (i in 0 until n) { val o = p + 16 + i * 8; b.putLong(o, b.getLong(o) + delta) }
                }
            }
            p = end
        }
        return true
    }

    fun faststart(f: File): Boolean {
        val tmp = File(f.parentFile, f.name + ".fs")
        try {
            RandomAccessFile(f, "r").use { raf ->
                val atoms = topAtoms(raf) ?: return false
                val moov = atoms.firstOrNull { it.type == "moov" } ?: return false
                val mdat = atoms.firstOrNull { it.type == "mdat" } ?: return false
                if (moov.start < mdat.start) return true            // já está no começo
                if (moov.size > 64L * 1024 * 1024) return false
                val buf = ByteBuffer.allocate(moov.size.toInt())
                raf.seek(moov.start); raf.readFully(buf.array())
                if (!patch(buf, 8, moov.size.toInt(), moov.size)) return false
                tmp.outputStream().buffered(1 shl 20).use { out ->
                    val io = ByteArray(1 shl 20)
                    fun copy(a: Atom) { raf.seek(a.start); var left = a.size
                        while (left > 0) { val n = minOf(left, io.size.toLong()).toInt(); raf.readFully(io, 0, n); out.write(io, 0, n); left -= n } }
                    // tudo antes do mdat (ftyp etc.), depois o moov, depois o resto na ordem original
                    atoms.filter { it.start < mdat.start && it.type != "moov" }.forEach { copy(it) }
                    out.write(buf.array())
                    atoms.filter { it.start >= mdat.start && it.type != "moov" }.forEach { copy(it) }
                }
            }
            if (tmp.length() != f.length()) { tmp.delete(); return false }
            return tmp.renameTo(f) || run { tmp.delete(); false }
        } catch (_: Throwable) { try { tmp.delete() } catch (_: Throwable) {}; return false }
    }

    /** Miniatura 320 px de largura ao lado do clipe (<nome>.jpg). Devolve a duração em segundos (ou -1). */
    fun miniatura(f: File): Int {
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(f.absolutePath)
            val dur = (r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: -1000L) / 1000
            r.getFrameAtTime(500_000)?.let { bm ->
                val w = 320; val h = (bm.height * w / bm.width.coerceAtLeast(1)).coerceAtLeast(1)
                val sc = Bitmap.createScaledBitmap(bm, w, h, true)
                File(f.parentFile, f.name.removeSuffix(".mp4") + ".jpg").outputStream().use { sc.compress(Bitmap.CompressFormat.JPEG, 70, it) }
                if (sc !== bm) sc.recycle(); bm.recycle()
            }
            return dur.toInt()
        } catch (_: Throwable) { return -1 } finally { try { r.release() } catch (_: Throwable) {} }
    }

    /** Pós-processa um clipe fechado e registra o último clipe (para o diagnóstico). */
    fun posProcessar(ctx: android.content.Context, f: File) {
        Thread {
            try {
                if (!f.isFile || f.length() < 1024) return@Thread
                val fs = faststart(f)
                val dur = miniatura(f)
                ctx.applicationContext.getSharedPreferences("rec", android.content.Context.MODE_PRIVATE).edit()
                    .putString("last_path", f.absolutePath).putLong("last_size", f.length())
                    .putLong("last_at", System.currentTimeMillis()).putInt("last_dur", dur).putBoolean("last_fs", fs).apply()
            } catch (_: Throwable) {}
        }.start()
    }
}
