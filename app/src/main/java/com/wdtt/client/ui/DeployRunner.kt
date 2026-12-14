package com.wdtt.client.ui

import android.content.Context
import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.JSch
import com.jcraft.jsch.Session
import com.wdtt.client.DeployManager
import com.wdtt.client.ManagedServer
import com.wdtt.client.ServersStore
import com.wdtt.client.SettingsStore
import com.wdtt.client.TunnelManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.security.SecureRandom
import java.util.Properties

private const val CMD_TIMEOUT = 900000L

internal sealed class DeployOutcome {
    object InProgress : DeployOutcome()
    object Success : DeployOutcome()
    data class Failed(val message: String) : DeployOutcome()
}

private data class DeployResult(
    val success: Boolean,
    val adminApiToken: String = "",
    val adminCertPin: String = "",
)

private fun generateAdminApiToken(): String {
    val bytes = ByteArray(32)
    SecureRandom().nextBytes(bytes)
    return bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }
}

private data class SshAuth(
    val password: String,
    val privateKey: String,
    val keyPassphrase: String,
) {
    val usesKey: Boolean get() = privateKey.isNotBlank()
    val sudoPassword: String get() = password
}

private fun buildSshAuth(
    useKey: Boolean,
    password: String,
    privateKey: String,
    keyPassphrase: String,
): SshAuth = if (useKey) {
    SshAuth(password = password, privateKey = privateKey, keyPassphrase = keyPassphrase)
} else {
    SshAuth(password = password, privateKey = "", keyPassphrase = "")
}

private class SSHClient(private val session: Session, private val pass: String) {

    fun exec(command: String, timeout: Long = CMD_TIMEOUT): String {
        if (!session.isConnected) {
            DeployManager.writeError("SSH exec: сессия разорвана перед командой: ${command.take(80)}")
            return "error: session is down"
        }

        var channel: ChannelExec? = null
        val result = StringBuilder()

        return try {
            channel = session.openChannel("exec") as ChannelExec
            val cmd = if (command.contains("sudo") && !command.contains("sudo -S")) {
                command.replace("sudo ", "sudo -S ")
            } else command

            channel.setCommand(cmd)
            val outStream = channel.outputStream
            val input = channel.inputStream
            val err = channel.errStream
            channel.connect(15000)

            if (cmd.contains("sudo -S")) {
                outStream.write("$pass\n".toByteArray())
                outStream.flush()
            }

            val reader = input.bufferedReader()
            val errReader = err.bufferedReader()
            val startTime = System.currentTimeMillis()
            val progressRegex = Regex("^WDTT_PROGRESS\\|(\\d+\\.?\\d*)\\|(.+)$")

            while (!channel.isClosed || reader.ready() || errReader.ready()) {
                if (System.currentTimeMillis() - startTime > timeout) {
                    DeployManager.writeError("SSH timeout (${timeout / 1000}s): ${command.take(80)}")
                    try { channel.disconnect() } catch (_: Exception) {}
                    return "error: timeout"
                }

                if (reader.ready()) {
                    val line = reader.readLine()
                    if (line != null) {
                        val match = progressRegex.find(line.trim())
                        if (match != null) {
                            val p = match.groupValues[1].toFloatOrNull() ?: 0f
                            DeployManager.updateProgress(p, match.groupValues[2])
                        } else if (!line.contains("WDTT_PROGRESS")) {
                            val clean = line.replace(Regex("\u001B\\[[;\\d]*m"), "")
                            result.appendLine(clean)
                            if (clean.contains("[✗]") || clean.contains("FAIL") ||
                                (clean.contains("error", true) && !clean.contains("2>/dev/null"))) {
                                DeployManager.writeError("REMOTE: $clean")
                                TunnelManager.addDeployErrorLog("REMOTE: $clean")
                            }
                        }
                    }
                }
                if (errReader.ready()) {
                    val line = errReader.readLine()
                    if (line != null && !line.contains("password for")) {
                        val clean = line.replace(Regex("\u001B\\[[;\\d]*m"), "")
                        result.appendLine(clean)
                        if (clean.isNotBlank() && !clean.startsWith("Warning:")) {
                            DeployManager.writeError("STDERR: $clean")
                            TunnelManager.addDeployErrorLog("STDERR: $clean")
                        }
                    }
                }
                if (!reader.ready() && !errReader.ready()) Thread.sleep(100)
            }

            result.toString()
        } catch (e: Exception) {
            DeployManager.writeError("SSH exec error: ${e.message} | cmd: ${command.take(80)}")
            TunnelManager.addDeployErrorLog("SSH exec error: ${e.message}")
            "error: ${e.message}"
        } finally {
            try { channel?.disconnect() } catch (_: Exception) {}
        }
    }

    fun upload(localFile: File, remotePath: String) {
        if (!session.isConnected) {
            DeployManager.writeError("SSH upload: сессия разорвана")
            throw Exception("Session is down")
        }
        var sftp: ChannelSftp? = null
        try {
            sftp = session.openChannel("sftp") as ChannelSftp
            sftp.connect(15000)
            sftp.put(localFile.absolutePath, remotePath)
        } catch (e: Exception) {
            DeployManager.writeError("SFTP upload error: ${e.message} | file: ${localFile.name}")
            throw e
        } finally {
            try { sftp?.disconnect() } catch (_: Exception) {}
        }
    }
}

private fun createSSHSession(host: String, user: String, port: Int, auth: SshAuth): Session {
    val authMode = if (auth.usesKey) "SSH-ключ" else "пароль"
    TunnelManager.addDeployLog("SSH $user@$host:$port ($authMode)…")
    try {
        val jsch = JSch()
        if (auth.usesKey) {
            val keyBytes = auth.privateKey.toByteArray(Charsets.UTF_8)
            val passphraseBytes = auth.keyPassphrase.takeIf { it.isNotBlank() }?.toByteArray(Charsets.UTF_8)
            jsch.addIdentity("deploy-key", keyBytes, null, passphraseBytes)
        }
        val session = jsch.getSession(user, host, port)
        if (!auth.usesKey) {
            session.setPassword(auth.password)
        }
        session.setConfig(Properties().apply {
            put("StrictHostKeyChecking", "no")
            put("ServerAliveInterval", "10")
            put("ServerAliveCountMax", "6")
            put("ConnectTimeout", "15000")
            put(
                "PreferredAuthentications",
                if (auth.usesKey) "publickey" else "password,keyboard-interactive,publickey"
            )
        })
        session.connect(20000)
        TunnelManager.addDeployLog("SSH подключено")
        return session
    } catch (e: Exception) {
        val msg = e.message?.take(160) ?: e.javaClass.simpleName
        DeployManager.writeError("SSH не удалось: $msg")
        throw e
    }
}

private fun shellQuote(value: String): String = "'" + value.replace("'", "'\"'\"'") + "'"

private fun rootCommand(command: String): String {
    val quoted = shellQuote(command)
    return "if command -v sudo >/dev/null 2>&1; then sudo bash -c $quoted; " +
        "elif [ \"\$(id -u)\" = \"0\" ]; then bash -c $quoted; " +
        "else echo 'error: root privileges required and sudo not found'; exit 1; fi"
}

private fun File.containsBinaryToken(token: String): Boolean {
    val data = readBytes()
    val needle = token.toByteArray()
    if (needle.isEmpty() || data.size < needle.size) return false
    for (i in 0..data.size - needle.size) {
        var matched = true
        for (j in needle.indices) {
            if (data[i + j] != needle[j]) {
                matched = false
                break
            }
        }
        if (matched) return true
    }
    return false
}

private fun isUnsafeLegacyServerAsset(serverFile: File): Boolean =
    serverFile.containsBinaryToken("/etc/wireguard") ||
        (serverFile.containsBinaryToken("wg0") && !serverFile.containsBinaryToken("wdtt0"))

private suspend fun performDeploy(
    context: Context,
    host: String, user: String, port: Int,
    sshAuth: SshAuth,
    mainPass: String, adminId: String, botToken: String,
    adminApiToken: String,
    dtlsPort: Int, wgPort: Int, directPort: Int?, rawPort: Int?, aesPort: Int?, dns1: String, dns2: String,
    onProgress: (Float, String) -> Unit
): DeployResult = withContext(Dispatchers.IO) {
    var session: Session? = null
    val adminTokenFile = File(context.cacheDir, "wdtt-admin.token")
    val mainPasswordFile = File(context.cacheDir, "wdtt-main.password")
    val botTokenFile = File(context.cacheDir, "wdtt-bot.token")
    try {
        onProgress(0.02f, "Подключение...")
        session = createSSHSession(host, user, port, sshAuth)
        DeployManager.activeSession = session
        val ssh = SSHClient(session, sshAuth.sudoPassword)

        onProgress(0.05f, "Подготовка файлов...")
        val dnsServers = "${if (dns1.isNotBlank()) dns1 else "1.1.1.1"}${if (dns2.isNotBlank()) ",$dns2" else ""}"

        val scriptFile = File(context.cacheDir, "deploy.sh")
        val serverFile = File(context.cacheDir, "server")
        try {
            context.assets.open("deploy.sh").use { inp -> FileOutputStream(scriptFile).use { out -> inp.copyTo(out) } }
            context.assets.open("server").use { inp -> FileOutputStream(serverFile).use { out -> inp.copyTo(out) } }
            FileOutputStream(adminTokenFile).use { it.write(adminApiToken.toByteArray(Charsets.UTF_8)) }
            FileOutputStream(mainPasswordFile).use { it.write(mainPass.toByteArray(Charsets.UTF_8)) }
            FileOutputStream(botTokenFile).use { it.write(botToken.toByteArray(Charsets.UTF_8)) }
        } catch (e: Exception) {
            DeployManager.writeError("Assets extraction failed: ${e.message}")
            DeployManager.stopDeploy("Ошибка: файлы не найдены в assets")
            return@withContext DeployResult(false)
        }
        if (isUnsafeLegacyServerAsset(serverFile)) {
            scriptFile.delete()
            serverFile.delete()
            DeployManager.writeError("Unsafe legacy server asset: найдено wg0 или /etc/wireguard. Нужна пересборка server под wdtt0 и /etc/wdtt.")
            DeployManager.stopDeploy("Нужна пересборка server asset")
            return@withContext DeployResult(false)
        }

        onProgress(0.06f, "Загрузка на сервер...")
        ssh.upload(scriptFile, "/tmp/deploy.sh")
        ssh.upload(serverFile, "/tmp/wdtt-server")
        ssh.upload(adminTokenFile, "/tmp/wdtt-admin.token")
        ssh.upload(mainPasswordFile, "/tmp/wdtt-main.password")
        ssh.upload(botTokenFile, "/tmp/wdtt-bot.token")
        scriptFile.delete()
        serverFile.delete()
        adminTokenFile.delete()
        mainPasswordFile.delete()
        botTokenFile.delete()

        onProgress(0.08f, "Установка...")
        val directPortEnv = if (directPort != null) "WDTT_DIRECT_PORT=$directPort " else ""
        val rawPortEnv = if (rawPort != null) "WDTT_RAW_PORT=$rawPort " else ""
        val aesPortEnv = if (aesPort != null) "WDTT_AES_PORT=$aesPort " else ""
        val output = ssh.exec(
            rootCommand("chmod 600 /tmp/wdtt-admin.token /tmp/wdtt-main.password /tmp/wdtt-bot.token && env WDTT_ADMIN_ID=${shellQuote(adminId)} WDTT_DNS_SERVERS=${shellQuote(dnsServers)} WDTT_DTLS_PORT=$dtlsPort WDTT_WG_PORT=$wgPort WDTT_SSH_PORT=$port ${directPortEnv}${rawPortEnv}${aesPortEnv}bash /tmp/deploy.sh"),
            timeout = CMD_TIMEOUT
        )
        val certPin = Regex("WDTT_ADMIN_PIN\\|(sha256/[A-Za-z0-9+/=]+)")
            .find(output)
            ?.groupValues
            ?.getOrNull(1)
            .orEmpty()

        if (output.contains("WDTT_DEPLOY_OK") && certPin.isNotBlank()) {
            DeployManager.stopDeploy("success")
            TunnelManager.addDeploySuccessLog("Деплой успешно завершен. Сервис активен.")
            return@withContext DeployResult(true, adminApiToken, certPin)
        } else if (output.contains("CreateTUN") && output.contains("operation not permitted")) {
            DeployManager.writeError("Server cannot create TUN: operation not permitted")
            DeployManager.stopDeploy("Сервер не смог создать TUN-интерфейс")
            return@withContext DeployResult(false)
        } else if (output.contains("error:")) {
            DeployManager.writeError("Deploy script output contains error")
            DeployManager.stopDeploy("Ошибка выполнения скрипта (см. errors.log)")
            return@withContext DeployResult(false)
        } else if (certPin.isBlank()) {
            DeployManager.writeError("Admin TLS pin not found in deploy output")
            DeployManager.stopDeploy("Ошибка настройки защищённой админ-панели")
            return@withContext DeployResult(false)
        } else {
            DeployManager.writeError("WDTT service did not become active")
            DeployManager.stopDeploy("Сервис WDTT не запустился")
            return@withContext DeployResult(false)
        }
    } catch (e: Exception) {
        DeployManager.writeError("Deploy critical: ${e.message}\n${e.stackTraceToString().take(500)}")
        DeployManager.stopDeploy("Ошибка: ${e.message?.take(100)}")
        return@withContext DeployResult(false)
    } finally {
        adminTokenFile.delete()
        mainPasswordFile.delete()
        botTokenFile.delete()
        try { session?.disconnect() } catch (_: Exception) {}
        DeployManager.activeSession = null
    }
}

internal suspend fun performMultiDeploy(
    context: Context,
    servers: List<ManagedServer>,
    onServerStarted: (String) -> Unit,
    onServerFinished: (String, DeployOutcome) -> Unit,
) {
    val settingsStore = SettingsStore(context.applicationContext)
    val effectiveDirectPort = settingsStore.serverDirectPort.first().coerceIn(1, 65535)
    val effectiveRawPort = settingsStore.serverRawPort.first().coerceIn(1, 65535)
    val effectiveAesPort = settingsStore.serverAesPort.first().coerceIn(1, 65535)

    for (server in servers) {
        onServerStarted(server.id)
        try {
            DeployManager.startDeploy()
            val effectiveLogin = server.sshLogin.ifBlank { "root" }
            val effectiveDtlsPort = if (server.manualPortsEnabled) server.dtlsPort.coerceIn(1, 65535) else 56000
            val effectiveWgPort = if (server.manualPortsEnabled) server.wgPort.coerceIn(1, 65535) else 56001
            val sshAuth = buildSshAuth(
                useKey = server.sshUseKey,
                password = server.sshPassword,
                privateKey = server.sshPrivateKey,
                keyPassphrase = server.sshKeyPassphrase,
            )
            val deployToken = server.adminApiToken.ifBlank { generateAdminApiToken() }
            val result = performDeploy(
                context = context,
                host = server.ip,
                user = effectiveLogin,
                port = server.sshPort.toIntOrNull() ?: 22,
                sshAuth = sshAuth,
                mainPass = server.adminPassword,
                adminId = "",
                botToken = "",
                adminApiToken = deployToken,
                dtlsPort = effectiveDtlsPort,
                wgPort = effectiveWgPort,
                directPort = effectiveDirectPort,
                rawPort = effectiveRawPort,
                aesPort = effectiveAesPort,
                dns1 = server.dns1,
                dns2 = server.dns2,
                onProgress = { p, s -> DeployManager.updateProgress(p, s) }
            )
            if (result.success) {
                settingsStore.saveServerAesPort(effectiveAesPort)
                settingsStore.saveServerRawPort(effectiveRawPort)
                ServersStore(context).updateServer(
                    server.copy(
                        adminApiToken = result.adminApiToken,
                        adminCertPin = result.adminCertPin,
                    )
                )
            }
            onServerFinished(server.id, if (result.success) DeployOutcome.Success else DeployOutcome.Failed("Ошибка деплоя"))
        } catch (e: Exception) {
            onServerFinished(server.id, DeployOutcome.Failed(e.message ?: "Ошибка"))
        }
    }
}
