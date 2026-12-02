package com.wasd.detection.risk

import org.bouncycastle.tls.CipherSuite
import org.bouncycastle.tls.PSKTlsServer
import org.bouncycastle.tls.TlsPSKIdentityManager
import org.bouncycastle.tls.TlsServerProtocol
import org.bouncycastle.tls.crypto.impl.bc.BcTlsCrypto
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

internal class PhoneBrokerTls(deviceId: String, pairingKey: ByteArray) {
    private val identity = "c6-$deviceId".toByteArray(Charsets.US_ASCII)
    // Derive a separate key so TLS does not use the recording key directly.
    private val psk = Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(pairingKey, "HmacSHA256"))
        update("wasd/v2/mqtt/tls-psk/".toByteArray(Charsets.US_ASCII))
        doFinal(identity)
    }
    private val random = SecureRandom()

    fun accept(socket: Socket): TlsServerProtocol {
        val identities = object : TlsPSKIdentityManager {
            override fun getHint(): ByteArray? = null

            override fun getPSK(offered: ByteArray): ByteArray? =
                if (MessageDigest.isEqual(identity, offered)) psk.copyOf() else null
        }
        val server = object : PSKTlsServer(BcTlsCrypto(random), identities) {
            override fun getSupportedCipherSuites(): IntArray =
                intArrayOf(CipherSuite.TLS_ECDHE_PSK_WITH_CHACHA20_POLY1305_SHA256)
        }
        return TlsServerProtocol(socket.getInputStream(), socket.getOutputStream()).apply { accept(server) }
    }
}
