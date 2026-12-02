package com.wasd.detection.glasses

import com.google.protobuf.ByteString
import espressif.NetworkConfig.*
import espressif.NetworkConfig.NetworkConfigMsgType.*
import espressif.NetworkConstants.WifiConnectFailedReason
import espressif.NetworkConstants.WifiConnectedState
import espressif.NetworkConstants.WifiStationState
import espressif.Sec2.*
import espressif.Session.SecSchemeVersion
import espressif.Session.SessionData
import org.bouncycastle.crypto.agreement.srp.SRP6Server
import org.bouncycastle.crypto.agreement.srp.SRP6StandardGroups
import org.bouncycastle.crypto.agreement.srp.SRP6VerifierGenerator
import org.bouncycastle.crypto.digests.SHA512Digest
import org.bouncycastle.util.BigIntegers
import org.junit.Assert.*
import org.junit.Test
import java.math.BigInteger
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.experimental.xor

class EspWifiProvisioningTest {
    @Test
    fun characteristicUuidsMatchTheEsp32S3GattTable() {
        assertEquals("1775ff51-6b43-439b-877c-060f2d9bed07", ProvisioningEndpoint.SESSION.characteristicUuid.toString())
        assertEquals("1775ff52-6b43-439b-877c-060f2d9bed07", ProvisioningEndpoint.WIFI.characteristicUuid.toString())
        assertEquals("1775ff53-6b43-439b-877c-060f2d9bed07", ProvisioningEndpoint.VERSION.characteristicUuid.toString())
    }

    @Test
    fun verifiesSrpAndReturnsIpv4OnlyAfterWifiSuccess() {
        val device = TestDevice()
        val stages = mutableListOf<SetupStage>()
        val address = EspWifiProvisioning(device).connect(SSID, PASSWORD, CODE, stages::add)
        assertEquals("192.168.43.29", address)
        assertEquals(listOf(SetupStage.AUTHENTICATING, SetupStage.SENDING, SetupStage.WAITING_FOR_WIFI), stages)
        assertEquals(4, device.wifiCommands)
    }

    @Test
    fun wrongCodeOrInvalidServerProofNeverSendsWifiCredentials() {
        for ((code, device) in listOf("0".repeat(32) to TestDevice(), CODE to TestDevice(badProof = true))) {
            val failure = assertThrows(SetupFailure::class.java) {
                EspWifiProvisioning(device).connect(SSID, PASSWORD, code) {}
            }
            assertEquals(SetupIssue.AUTHENTICATION, failure.issue)
            assertEquals(0, device.wifiCommands)
        }
    }

    @Test
    fun propagatesWifiAuthenticationFailureAndRejectsADifferentNetwork() {
        val failures = listOf(
            SetupIssue.PASSWORD to TestDevice(badWifiPassword = true),
            SetupIssue.REJECTED to TestDevice(connectedSsid = "다른 핫스팟")
        )
        for ((expected, device) in failures) {
            val failure = assertThrows(SetupFailure::class.java) {
                EspWifiProvisioning(device).connect(SSID, PASSWORD, CODE) {}
            }
            assertEquals(expected, failure.issue)
        }
    }

    // Models ESP-IDF's server proof format and its shared GCM counter.
    private class TestDevice(
        private val badProof: Boolean = false,
        private val badWifiPassword: Boolean = false,
        private val connectedSsid: String = SSID,
    ) : ProvisioningTransport {
        private val group = SRP6StandardGroups.rfc5054_3072
        private val user = "wasd".toByteArray()
        private val salt = ByteArray(16) { it.toByte() }
        private val nonce = ByteBuffer.wrap(byteArrayOf(8, 7, 6, 5, 4, 3, 2, 1, 0, 0, 0, 1))
        private val server = SRP6Server()
        private lateinit var clientPublic: ByteArray
        private lateinit var publicB: ByteArray
        private lateinit var shared: ByteArray
        private var polls = 0
        private var counter = 1
        var wifiCommands = 0
            private set

        override fun exchange(endpoint: ProvisioningEndpoint, request: ByteArray): ByteArray = when (endpoint) {
            ProvisioningEndpoint.VERSION -> """{"prov":{"ver":"v1.1","sec_ver":2,"sec_patch_ver":1,"cap":[]}}""".toByteArray()
            ProvisioningEndpoint.SESSION -> secure(SessionData.parseFrom(request).sec2)
            ProvisioningEndpoint.WIFI -> {
                assertFalse(request.decodeToString().contains(PASSWORD))
                wifiCommands++
                val message = NetworkConfigPayload.parseFrom(crypt(Cipher.DECRYPT_MODE, request))
                crypt(Cipher.ENCRYPT_MODE, wifiResponse(message).toByteArray())
            }
        }

        private fun secure(packet: Sec2Payload): ByteArray {
            val response = Sec2Payload.newBuilder()
            if (packet.hasSc0()) {
                assertArrayEquals(user, packet.sc0.clientUsername.toByteArray())
                clientPublic = packet.sc0.clientPubkey.toByteArray()
                assertEquals(384, clientPublic.size)
                val verifier = SRP6VerifierGenerator().apply { init(group, SHA512Digest()) }
                    .generateVerifier(salt, user, CODE.toByteArray())
                server.init(group, verifier, SHA512Digest(), SecureRandom())
                publicB = BigIntegers.asUnsignedByteArray(server.generateServerCredentials())
                shared = hash(BigIntegers.asUnsignedByteArray(server.calculateSecret(BigInteger(1, clientPublic))))
                response.setMsg(Sec2MsgType.S2Session_Response0).setSr0(S2SessionResp0.newBuilder()
                    .setDeviceSalt(ByteString.copyFrom(salt)).setDevicePubkey(ByteString.copyFrom(publicB)))
            } else {
                val n = hash(BigIntegers.asUnsignedByteArray(group.n))
                val g = hash(BigIntegers.asUnsignedByteArray(384, group.g))
                val proof = packet.sc1.clientProof.toByteArray()
                val expected = hash(ByteArray(64) { n[it] xor g[it] }, hash(user), salt, clientPublic, publicB, shared)
                check(MessageDigest.isEqual(expected, proof))
                val confirmation = hash(clientPublic, proof, shared)
                if (badProof) confirmation[0] = confirmation[0] xor 1
                response.setMsg(Sec2MsgType.S2Session_Response1).setSr1(S2SessionResp1.newBuilder()
                    .setDeviceProof(ByteString.copyFrom(confirmation)).setDeviceNonce(ByteString.copyFrom(nonce.array())))
            }
            return SessionData.newBuilder().setSecVer(SecSchemeVersion.SecScheme2)
                .setSec2(response).build().toByteArray()
        }

        private fun wifiResponse(message: NetworkConfigPayload): NetworkConfigPayload {
            val builder = NetworkConfigPayload.newBuilder()
            when (message.msg) {
                TypeCmdSetWifiConfig -> {
                    assertEquals(SSID, message.cmdSetWifiConfig.ssid.toStringUtf8())
                    assertEquals(PASSWORD, message.cmdSetWifiConfig.passphrase.toStringUtf8())
                    builder.setMsg(TypeRespSetWifiConfig).setRespSetWifiConfig(RespSetWifiConfig.getDefaultInstance())
                }
                TypeCmdApplyWifiConfig ->
                    builder.setMsg(TypeRespApplyWifiConfig).setRespApplyWifiConfig(RespApplyWifiConfig.getDefaultInstance())
                TypeCmdGetWifiStatus -> {
                    val status = RespGetWifiStatus.newBuilder()
                    if (badWifiPassword) {
                        status.setWifiStaState(WifiStationState.Disconnected)
                            .setWifiFailReason(WifiConnectFailedReason.AuthError)
                    } else if (polls++ == 0) {
                        status.wifiStaState = WifiStationState.Connecting
                    } else {
                        status.setWifiStaState(WifiStationState.Connected).setWifiConnected(WifiConnectedState.newBuilder()
                            .setIp4Addr("192.168.43.29").setSsid(ByteString.copyFromUtf8(connectedSsid)))
                    }
                    builder.setMsg(TypeRespGetWifiStatus).setRespGetWifiStatus(status)
                }
                else -> error("Unexpected request")
            }
            return builder.build()
        }

        private fun crypt(mode: Int, value: ByteArray): ByteArray {
            nonce.putInt(8, counter++)
            val key = SecretKeySpec(shared.copyOf(32), "AES")
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(mode, key, GCMParameterSpec(128, nonce.array()))
            return cipher.doFinal(value)
        }

        private fun hash(vararg parts: ByteArray): ByteArray =
            MessageDigest.getInstance("SHA-512").apply { parts.forEach(::update) }.digest()
    }

    private companion object {
        const val SSID = "안경 테스트 Wi-Fi"
        const val PASSWORD = "example-test-only"
        const val CODE = "5d290c95e7010eace822a78b6316a70f"
    }
}
