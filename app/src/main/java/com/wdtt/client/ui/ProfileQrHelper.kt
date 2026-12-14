package com.wdtt.client.ui

import android.graphics.Bitmap
import android.graphics.Color
import android.util.Base64
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.wdtt.client.ConnectionProfile
import com.wdtt.client.SubscriptionImport
import org.json.JSONObject
import java.util.UUID

internal fun generateQrCode(text: String, size: Int): Bitmap? {
    return try {
        val hints = mapOf(EncodeHintType.MARGIN to 1)
        val bitMatrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size, hints)
        val width = bitMatrix.width
        val height = bitMatrix.height
        val pixels = IntArray(width * height)
        for (y in 0 until height) {
            val offset = y * width
            for (x in 0 until width) {
                pixels[offset + x] = if (bitMatrix.get(x, y)) Color.BLACK else Color.WHITE
            }
        }
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bitmap.setPixels(pixels, 0, width, 0, 0, width, height)
        bitmap
    } catch (_: Exception) {
        null
    }
}

internal fun parseQrConfig(rawText: String): ConnectionProfile? {
    val trimmed = rawText.trim()
    if (trimmed.isEmpty()) return null

    if (trimmed.startsWith("wdtt://")) {
        try {
            val parts = trimmed.removePrefix("wdtt://").split(":")
            if (parts.size >= 6) {
                val ip = parts[0]
                val dtlsPort = parts[1]
                val localPort = parts[3].toIntOrNull() ?: 9000
                val pass = parts[4]
                val hash = parts.drop(5).joinToString(":")
                return ConnectionProfile(
                    id = UUID.randomUUID().toString(),
                    name = "WDTT $ip",
                    peer = "$ip:$dtlsPort",
                    vkHashes = hash,
                    workersPerHash = 9,
                    listenPort = localPort,
                    password = pass,
                )
            }
        } catch (_: Exception) {
            // continue parsing if failed
        }
    }

    SubscriptionImport.parseConfigLink(trimmed, defaultWorkers = 18)?.let { return it }

    var jsonStr = trimmed
    if (!trimmed.startsWith("{")) {
        try {
            val decodedBytes = Base64.decode(trimmed, Base64.DEFAULT)
            jsonStr = String(decodedBytes, Charsets.UTF_8).trim()
        } catch (_: Exception) {
            // not base64
        }
    }

    if (jsonStr.startsWith("{")) {
        try {
            val jsonObj = JSONObject(jsonStr)
            val name = jsonObj.optString("name", "QR Профиль")
            val peer = jsonObj.getString("peer")
            val hashes = jsonObj.optString("hashes", jsonObj.optString("vkHashes", ""))
            val workers = jsonObj.optInt("workers", jsonObj.optInt("workersPerHash", 18))
            val port = jsonObj.optInt("port", jsonObj.optInt("listenPort", 9000))
            val pass = jsonObj.optString("password", jsonObj.optString("pass", ""))
            return ConnectionProfile(
                id = UUID.randomUUID().toString(),
                name = name,
                peer = peer,
                vkHashes = hashes,
                workersPerHash = workers,
                listenPort = port,
                password = pass,
            )
        } catch (_: Exception) {
            // invalid json
        }
    }

    return null
}
