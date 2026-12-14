package com.wdtt.client

enum class ConnectionStep(val order: Int, val label: String, val detail: String) {
    DNS(0, "DNS", "Проверка DNS до VK"),
    VK(1, "VK", "Получение TURN-кредов"),
    CAPTCHA(2, "Капча", "Решение Smart Captcha"),
    WRAP(3, "WRAP", "RTP-маскировка трафика"),
    TURN(4, "TURN", "Relay через VK"),
    DTLS(5, "DTLS", "Handshake с сервером"),
    WORKERS(6, "Потоки", "Активация воркеров"),
    VPN(7, "VPN", "Запуск WireGuard"),
    RAW(7, "Raw", "Настройка raw-IP туннеля"),
    SOCKS(7, "SOCKS", "Локальный SOCKS5"),
    DONE(8, "OK", "Туннель работает"),
}

enum class ConnectionTransportKind { VPN, RAW, SOCKS }

data class ConnectionPipelineState(
    val current: ConnectionStep? = null,
    val completed: Set<ConnectionStep> = emptySet(),
    val failed: ConnectionStep? = null,
    val visible: Boolean = false,
    val captchaRequired: Boolean = false,
    val timedOut: Boolean = false,
    val timeoutSec: Int = 10,
    val transportKind: ConnectionTransportKind = ConnectionTransportKind.VPN,
    /**
     * DTLS-хендшейк реально выполняется только в классическом VPN-режиме без
     * -notls — в Raw и в Direct(noDtls) его нет вообще (RTP-obfs AEAD
     * напрямую), но шаг DTLS раньше всё равно показывался в схеме и просто
     * мгновенно "проскакивал", что вводило в заблуждение.
     */
    val dtlsUsed: Boolean = true,
) {
    fun finalTransportStep(): ConnectionStep = when (transportKind) {
        ConnectionTransportKind.VPN -> ConnectionStep.VPN
        ConnectionTransportKind.RAW -> ConnectionStep.RAW
        ConnectionTransportKind.SOCKS -> ConnectionStep.SOCKS
    }

    fun stepsToShow(): List<ConnectionStep> = buildList {
        add(ConnectionStep.DNS)
        add(ConnectionStep.VK)
        if (captchaRequired) add(ConnectionStep.CAPTCHA)
        add(ConnectionStep.WRAP)
        add(ConnectionStep.TURN)
        if (dtlsUsed) add(ConnectionStep.DTLS)
        add(ConnectionStep.WORKERS)
        add(finalTransportStep())
    }
}

