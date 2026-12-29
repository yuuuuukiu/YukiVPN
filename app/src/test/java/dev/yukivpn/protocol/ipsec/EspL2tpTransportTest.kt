package dev.yukivpn.protocol.ipsec

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

class EspL2tpTransportTest {
    @Test
    fun `quick mode ESP proposal round trips`() {
        val expected = EspTransform(IpsecSa.ESP_AES_CBC, 128)
        val spi = 0x12345678
        val selected = IpsecSa.selected(IpsecSa.quickMode(spi, listOf(expected)))
        assertEquals(spi, selected.first)
        assertEquals(expected, selected.second)
    }

    @Test
    fun `ESP transports exchange L2TP datagrams in both directions`() {
        val loopback = InetAddress.getByName("127.0.0.1") as Inet4Address
        DatagramSocket(0, loopback).use { firstSocket ->
            DatagramSocket(0, loopback).use { secondSocket ->
                firstSocket.connect(loopback, secondSocket.localPort)
                secondSocket.connect(loopback, firstSocket.localPort)
                val transform = EspTransform(IpsecSa.ESP_AES_CBC, 128)
                val firstEncryption = ByteArray(16) { (it + 1).toByte() }
                val secondEncryption = ByteArray(16) { (it + 21).toByte() }
                val firstAuth = ByteArray(20) { (it + 41).toByte() }
                val secondAuth = ByteArray(20) { (it + 61).toByte() }
                val firstPhase = phase(firstSocket, loopback)
                val secondPhase = phase(secondSocket, loopback)
                EspL2tpTransport(
                    firstPhase,
                    EspSecurityAssociations(
                        inboundSpi = FIRST_INBOUND_SPI,
                        inboundEncryptionKey = firstEncryption,
                        inboundAuthenticationKey = firstAuth,
                        outboundSpi = SECOND_INBOUND_SPI,
                        outboundEncryptionKey = secondEncryption,
                        outboundAuthenticationKey = secondAuth,
                        transform = transform,
                    ),
                ).use { first ->
                    EspL2tpTransport(
                        secondPhase,
                        EspSecurityAssociations(
                            inboundSpi = SECOND_INBOUND_SPI,
                            inboundEncryptionKey = secondEncryption,
                            inboundAuthenticationKey = secondAuth,
                            outboundSpi = FIRST_INBOUND_SPI,
                            outboundEncryptionKey = firstEncryption,
                            outboundAuthenticationKey = firstAuth,
                            transform = transform,
                        ),
                    ).use { second ->
                        first.timeoutMillis = 1_000
                        second.timeoutMillis = 1_000
                        val request = "SCCRQ test payload".toByteArray()
                        first.send(request)
                        assertArrayEquals(request, second.receive())
                        val response = "SCCRP test payload".toByteArray()
                        second.send(response)
                        assertArrayEquals(response, first.receive())
                    }
                }
            }
        }
    }

    @Test
    fun `quick mode sends NAT OA and waits for the matching encrypted response`() {
        val loopback = InetAddress.getByName("127.0.0.1") as Inet4Address
        DatagramSocket(0, loopback).use { client ->
            DatagramSocket(0, loopback).use { server ->
                client.connect(loopback, server.localPort)
                server.connect(loopback, client.localPort)
                client.soTimeout = 2000
                server.soTimeout = 2000
                val local = InetAddress.getByName("192.0.2.1") as Inet4Address
                val session = phase(client, loopback).copy(localAddress = local)
                val task = FutureTask { IkeQuickMode().negotiate(session) }
                Thread(task).start()
                val datagram = DatagramPacket(ByteArray(4096), 4096)
                server.receive(datagram)
                val request = IkePacket.decode(datagram.data.copyOfRange(4, datagram.length))
                val id = ByteBuffer.allocate(4).putInt(request.header.messageId).array()
                val iv = MessageDigest.getInstance("SHA-1").digest(session.phase1Iv + id).copyOf(16)
                val ciphertext = requireNotNull(request.encryptedBody)
                val key = session.keys.encryptionKey
                val plain = IkeCrypto.crypt(false, session.transform, key, iv, ciphertext)
                val payloads = IkePacket.decodePayloads(request.header.firstPayload, plain)
                val addresses = payloads.filter { it.type == 21 }
                assertEquals(2, addresses.size)
                assertArrayEquals(byteArrayOf(1, 0, 0, 0) + local.address, addresses[0].body)
                assertArrayEquals(byteArrayOf(1, 0, 0, 0) + loopback.address, addresses[1].body)
                val auth = session.keys.skeyidA
                assertArrayEquals(IkeCrypto.hmacSha1(auth, id + IkePacket.encodePayloads(payloads.drop(1))), payloads[0].body)

                fun send(header: IkeHeader, body: ByteArray) {
                    val wire = ByteArray(4) + IkePacket(header, emptyList(), body).encode()
                    server.send(DatagramPacket(wire, wire.size))
                }
                // An unrelated Informational with a truncated payload must not abort Quick Mode.
                send(request.header.copy(exchangeType = 5, flags = 0), byteArrayOf(0))
                send(request.header.copy(initiatorCookie = ByteArray(8)), ByteArray(16))
                send(request.header.copy(responderCookie = ByteArray(8)), ByteArray(16))
                send(request.header.copy(messageId = request.header.messageId + 1), ByteArray(16))
                val esp = EspTransform(IpsecSa.ESP_AES_CBC, 128)
                val rest = listOf(IpsecSa.quickMode(1234, listOf(esp)), IkePayload(IkePayloadType.NONCE, ByteArray(20)))
                val nonce = payloads.first { it.type == IkePayloadType.NONCE }.body
                val hash = IkeCrypto.hmacSha1(auth, id + nonce + IkePacket.encodePayloads(rest))
                val response = IkePacket.encodePayloads(listOf(IkePayload(IkePayloadType.HASH, hash)) + rest)
                send(request.header, IkeCrypto.crypt(true, session.transform, key, ciphertext.takeLast(16).toByteArray(), response))
                assertEquals(1234, task.get(3, TimeUnit.SECONDS).outboundSpi)
                assertEquals(2000, client.soTimeout)
            }
        }
    }

    @Test
    fun `quick mode restores the socket timeout when the gateway does not reply`() {
        val loopback = InetAddress.getByName("127.0.0.1") as Inet4Address
        DatagramSocket(0, loopback).use { client ->
            DatagramSocket(0, loopback).use { server ->
                client.connect(loopback, server.localPort)
                client.soTimeout = 50
                assertThrows(SocketTimeoutException::class.java) {
                    IkeQuickMode().negotiate(phase(client, loopback))
                }
                assertEquals(50, client.soTimeout)
            }
        }
    }

    private fun phase(socket: DatagramSocket, loopback: Inet4Address) = IkeV1PskClient.Phase1Session(
        socket = socket,
        remoteAddress = loopback,
        localAddress = loopback,
        initiatorCookie = ByteArray(8) { 1 },
        responderCookie = ByteArray(8) { 2 },
        transform = IkeTransform(IkeSa.AES_CBC, IkeSa.SHA1, IkeSa.GROUP2, 128),
        keys = IkeCrypto.Phase1Keys(ByteArray(20), ByteArray(20), ByteArray(20), ByteArray(20), ByteArray(16)),
        phase1Iv = ByteArray(16),
    )

    private companion object {
        const val FIRST_INBOUND_SPI = 0x10203040
        const val SECOND_INBOUND_SPI = 0x50607080
    }
}
