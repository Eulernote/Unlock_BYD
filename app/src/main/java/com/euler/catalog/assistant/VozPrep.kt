package com.euler.catalog.assistant

import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * v169: tratamento do áudio do microfone ANTES do reconhecedor (só na cópia do Hey Up — a captura
 * do MicHub e o áudio ao vivo não mudam).
 *
 *  1. Passa-alta (~120 Hz): tira o ronco do carro/motor/vento, que "tapa" a voz no modelo.
 *  2. Ganho automático (AGC) lento: leva a fala a um nível bom para o modelo, seja o mic fraco ou forte.
 *     Ganho mínimo 1,2× (+20%) e máximo [maxGanho]; não amplifica o silêncio além do mínimo
 *     (portão por nível de ruído, que é medido sozinho).
 *  3. Limitador suave (sem estalo/clipe).
 *
 * Uma instância por captura (guarda estado entre blocos). 16 kHz mono.
 */
class VozPrep(private val maxGanho: Double = 8.0) {
    // passa-alta de 1ª ordem (fc ~120 Hz @ 16 kHz)
    private val a = 0.954
    private var xAnt = 0.0
    private var yAnt = 0.0

    private var ganho = 1.2
    private var ruido = 0.004          // chão de ruído (RMS normalizado), acompanhado devagar
    @Volatile var ultimoRms = 0.0; private set
    @Volatile var ultimoGanho = 1.2; private set

    private val ALVO = 0.12            // RMS alvo da fala (≈ -18 dBFS)
    private val MIN_G = 1.2

    fun processa(entrada: ShortArray): ShortArray {
        val n = entrada.size
        if (n == 0) return entrada
        val f = DoubleArray(n)
        var soma = 0.0
        for (i in 0 until n) {
            val x = entrada[i] / 32768.0
            val y = a * (yAnt + x - xAnt)
            xAnt = x; yAnt = y
            f[i] = y; soma += y * y
        }
        val rms = sqrt(soma / n)
        ultimoRms = rms
        // chão de ruído: desce rápido, sobe devagar
        ruido = if (rms < ruido) ruido * 0.9 + rms * 0.1 else ruido * 0.995 + rms * 0.005
        ruido = ruido.coerceIn(0.0003, 0.05)
        val ehFala = rms > ruido * 2.5
        val alvoG = if (ehFala && rms > 1e-5) (ALVO / rms).coerceIn(MIN_G, maxGanho) else MIN_G.coerceAtLeast(minOf(ganho, 2.0))
        // ataque rápido quando precisa BAIXAR (não estoura), soltura lenta quando precisa subir
        ganho += (alvoG - ganho) * (if (alvoG < ganho) 0.5 else 0.08)
        ultimoGanho = ganho
        val out = ShortArray(n)
        for (i in 0 until n) {
            var v = f[i] * ganho
            if (abs(v) > 0.7) v = (if (v > 0) 1 else -1) * (0.7 + 0.3 * tanh((abs(v) - 0.7) / 0.3))
            out[i] = (v * 32767.0).toInt().coerceIn(-32768, 32767).toShort()
        }
        return out
    }

    /** Nível de ruído atual (para o portão de energia do Hey Up). */
    fun chaoRuido(): Double = ruido
}
