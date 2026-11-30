package com.wasd.detection.glasses

import com.google.protobuf.ByteString
import espressif.Constants.Status
import espressif.Sec2.S2SessionCmd0
import espressif.Sec2.S2SessionCmd1
import espressif.Sec2.Sec2MsgType
import espressif.Sec2.Sec2Payload
import espressif.Session.SecSchemeVersion
import espressif.Session.SessionData
import org.bouncycastle.crypto.agreement.srp.SRP6Client
import org.bouncycastle.crypto.agreement.srp.SRP6StandardGroups
import org.bouncycastle.crypto.agreement.srp.SRP6Util
import org.bouncycastle.crypto.digests.SHA512Digest
import org.bouncycastle.util.BigIntegers
import java.math.BigInteger
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.experimental.xor

/** ESP-IDF Protocomm Security 2, patch 1. The GCM nonce counter is shared by both directions. */
internal class EspSecurity2 private constructor(key: ByteArray, nonce: ByteArray) {
    private val key = SecretKeySpec(key, "AES")
    private val nonce = ByteBuffer.wrap(nonce)
    private var counter = this.nonce.getInt(8)

    fun encrypt(data: ByteArray): ByteArray = crypt(Cipher.ENCRYPT_MODE, data)
    fun decrypt(data: ByteArray): ByteArray = crypt(Cipher.DECRYPT_MODE, data)

    private fun crypt(mode: Int, data: ByteArray): ByteArray {
        check(counter != 0)
        nonce.putInt(8, counter++)
        return Cipher.getInstance("AES/GCM/NoPadding").run {
            init(mode, key, GCMParameterSpec(128, nonce.array()))
            doFinal(data)
        }
    }

    private class Client : SRP6Client() {
        fun secretWithSalt(salt: ByteArray, identity: ByteArray, password: ByteArray, server: BigInteger): BigInteger {
            x = SRP6Util.calculateX(digest, N, salt, identity, password)
            return calculateSecret(server)
        }
    }

    companion object {
        private val group = SRP6StandardGroups.rfc5054_3072
        private val identity = "wasd".toByteArray()
        private const val PUBLIC_KEY_BYTES = 384
        private const val PROOF_BYTES = 64

        fun establish(transport: ProvisioningTransport, code: String): EspSecurity2 {
            fun handshake(payload: Sec2Payload.Builder, expected: Sec2MsgType): Sec2Payload {
                val request = SessionData.newBuilder()
                    .setSecVer(SecSchemeVersion.SecScheme2).setSec2(payload).build()
                val reply = SessionData.parseFrom(
                    transport.exchange(ProvisioningEndpoint.SESSION, request.toByteArray())
                )
                check(reply.secVer == SecSchemeVersion.SecScheme2 && reply.hasSec2() && reply.sec2.msg == expected)
                return reply.sec2
            }

            val srp = Client().apply { init(group, SHA512Digest(), SecureRandom()) }
            // SRP chooses A independently of the salt, which the S3 returns only after receiving A.
            val password = code.toByteArray()
            val a = srp.generateClientCredentials(ByteArray(0), identity, password)
            val clientPublic = BigIntegers.asUnsignedByteArray(PUBLIC_KEY_BYTES, a)
            val first = handshake(
                Sec2Payload.newBuilder().setSc0(
                    S2SessionCmd0.newBuilder().setClientUsername(ByteString.copyFrom(identity))
                        .setClientPubkey(ByteString.copyFrom(clientPublic))
                ),
                Sec2MsgType.S2Session_Response0
            )
            check(first.hasSr0() && first.sr0.status == Status.Success)
            val salt = first.sr0.deviceSalt.toByteArray()
            val serverPublic = first.sr0.devicePubkey.toByteArray()
            check(salt.size in 1..64 && serverPublic.size in 1..PUBLIC_KEY_BYTES)
            val b = BigInteger(1, serverPublic)
            check(b.signum() > 0 && b < group.n)

            // Supply the received salt to the same SRP session without regenerating A.
            val secret = srp.secretWithSalt(salt, identity, password, b)
            val shared = hash(BigIntegers.asUnsignedByteArray(secret))
            val hashN = hash(BigIntegers.asUnsignedByteArray(group.n))
            val hashG = hash(BigIntegers.asUnsignedByteArray(PUBLIC_KEY_BYTES, group.g))
            val xor = ByteArray(PROOF_BYTES) { hashN[it] xor hashG[it] }
            val proof = hash(xor, hash(identity), salt, clientPublic, serverPublic, shared)
            val second = handshake(
                Sec2Payload.newBuilder().setMsg(Sec2MsgType.S2Session_Command1)
                    .setSc1(S2SessionCmd1.newBuilder().setClientProof(ByteString.copyFrom(proof))),
                Sec2MsgType.S2Session_Response1
            )
            check(second.hasSr1() && second.sr1.status == Status.Success)
            val nonce = second.sr1.deviceNonce.toByteArray()
            check(nonce.size == 12 && ByteBuffer.wrap(nonce).getInt(8) == 1)
            check(MessageDigest.isEqual(hash(clientPublic, proof, shared), second.sr1.deviceProof.toByteArray()))
            return EspSecurity2(shared.copyOf(32), nonce)
        }

        private fun hash(vararg bytes: ByteArray): ByteArray =
            MessageDigest.getInstance("SHA-512").apply { bytes.forEach(::update) }.digest()
    }
}
