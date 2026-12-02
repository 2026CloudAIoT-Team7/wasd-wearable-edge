package com.wasd.detection.glasses

import com.espressif.provisioning.utils.MessengeHelper
import espressif.Constants.Status
import espressif.NetworkConfig.NetworkConfigMsgType
import espressif.NetworkConfig.NetworkConfigPayload
import espressif.NetworkConstants.WifiConnectFailedReason
import espressif.NetworkConstants.WifiStationState
import org.json.JSONObject
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit

internal enum class ProvisioningEndpoint(id: String) {
    VERSION("ff53"),
    SESSION("ff51"),
    WIFI("ff52");

    // NimBLE replaces bytes 12 and 13 of the little-endian service UUID.
    val characteristicUuid: UUID = UUID.fromString("1775$id-6b43-439b-877c-060f2d9bed07")
}

internal fun interface ProvisioningTransport {
    fun exchange(endpoint: ProvisioningEndpoint, request: ByteArray): ByteArray
}

internal enum class SetupStage { AUTHENTICATING, SENDING, WAITING_FOR_WIFI }
internal enum class SetupIssue { UNSUPPORTED, AUTHENTICATION, REJECTED, PASSWORD, NETWORK, TIMEOUT }

internal class SetupFailure(val issue: SetupIssue) : IOException(issue.name)

internal class EspWifiProvisioning(private val transport: ProvisioningTransport) {
    fun connect(ssid: String, password: String, code: String, onStage: (SetupStage) -> Unit): String {
        val version = transport.exchange(ProvisioningEndpoint.VERSION, "ESP".toByteArray())
        val info = runCatching { JSONObject(version.decodeToString()).getJSONObject("prov") }.getOrNull()
        if (info?.optInt("sec_ver") != 2 || info.optInt("sec_patch_ver") != 1) {
            throw SetupFailure(SetupIssue.UNSUPPORTED)
        }

        onStage(SetupStage.AUTHENTICATING)
        val session = try {
            EspSecurity2.establish(transport, code)
        } catch (e: InterruptedException) {
            throw e
        } catch (_: Exception) {
            throw SetupFailure(SetupIssue.AUTHENTICATION)
        }

        fun send(request: ByteArray): NetworkConfigPayload {
            val response = transport.exchange(ProvisioningEndpoint.WIFI, session.encrypt(request))
            return NetworkConfigPayload.parseFrom(session.decrypt(response))
        }

        onStage(SetupStage.SENDING)
        val config = send(MessengeHelper.prepareWiFiConfigMsg(ssid, password))
        if (config.msg != NetworkConfigMsgType.TypeRespSetWifiConfig ||
            !config.hasRespSetWifiConfig() || config.respSetWifiConfig.status != Status.Success) {
            throw SetupFailure(SetupIssue.REJECTED)
        }
        val applied = send(MessengeHelper.prepareApplyWiFiConfigMsg())
        if (applied.msg != NetworkConfigMsgType.TypeRespApplyWifiConfig ||
            !applied.hasRespApplyWifiConfig() || applied.respApplyWifiConfig.status != Status.Success) {
            throw SetupFailure(SetupIssue.REJECTED)
        }

        onStage(SetupStage.WAITING_FOR_WIFI)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(25)
        val request = MessengeHelper.prepareGetWiFiConfigStatusMsg()
        while (System.nanoTime() < deadline) {
            val response = send(request)
            if (response.msg != NetworkConfigMsgType.TypeRespGetWifiStatus ||
                !response.hasRespGetWifiStatus() || response.respGetWifiStatus.status != Status.Success) {
                throw SetupFailure(SetupIssue.REJECTED)
            }
            val status = response.respGetWifiStatus
            when (status.wifiStaState) {
                WifiStationState.Connected -> {
                    val connected = status.wifiConnected
                    val address = connected.ip4Addr
                    val octets = address.split('.').map { it.toIntOrNull() }
                    if (status.hasWifiConnected() && connected.ssid.toStringUtf8() == ssid &&
                        octets.size == 4 && (octets.firstOrNull() ?: 0) in 1..255 &&
                        octets.all { it != null && it in 0..255 }) {
                        return address
                    }
                    throw SetupFailure(SetupIssue.REJECTED)
                }
                WifiStationState.Disconnected -> throw SetupFailure(
                    if (status.hasWifiFailReason() && status.wifiFailReason == WifiConnectFailedReason.AuthError)
                        SetupIssue.PASSWORD else SetupIssue.NETWORK
                )
                WifiStationState.Connecting, WifiStationState.ConnectionFailed -> Thread.sleep(650)
                else -> throw SetupFailure(SetupIssue.REJECTED)
            }
        }
        throw SetupFailure(SetupIssue.TIMEOUT)
    }
}
