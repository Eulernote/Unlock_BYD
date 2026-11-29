package com.euler.catalog

import android.app.Application

/**
 * Application do app. O WorkManager foi removido (quebrava nesta ROM BYD porque
 * android.app.Application.getProcessName() volta NULO, derrubando o app e bloqueando o update).
 * As checagens/atualizações agora rodam pelo MonitorService. Esta classe fica como ponto único
 * de inicialização, caso precise no futuro.
 */
class UbydApp : Application()
