package com.wasd.detection.glasses

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.os.Build
import java.io.IOException
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** GATT operations run sequentially on a worker. Closing the connection wakes a waiting operation. */
@SuppressLint("MissingPermission")
internal class BleGlassesConnection(context: Context, private val device: BluetoothDevice) :
    BluetoothGattCallback(), AutoCloseable, ProvisioningTransport {
    private val context = context.applicationContext
    private val events = LinkedBlockingQueue<Event>()
    private val lock = Any()
    @Volatile private var gatt: BluetoothGatt? = null
    @Volatile private var closed = false

    private enum class EventType { CONNECTED, DISCONNECTED, MTU, SERVICES, WRITE, READ }
    private data class Event(
        val type: EventType,
        val status: Int = BluetoothGatt.GATT_SUCCESS,
        val uuid: UUID? = null,
        val bytes: ByteArray? = null,
    )

    fun open() {
        val connection = synchronized(lock) {
            check(!closed)
            val client = device.connectGatt(context, false, this, BluetoothDevice.TRANSPORT_LE)
                ?: throw IOException("Cannot open GATT")
            gatt = client
            client
        }
        await(EventType.CONNECTED, timeoutSeconds = 12)
        if (connection.requestMtu(517)) await(EventType.MTU, requireSuccess = false)
        if (!connection.discoverServices()) throw IOException("Cannot discover GATT services")
        await(EventType.SERVICES)
        val service = connection.getService(SERVICE) ?: throw SetupFailure(SetupIssue.UNSUPPORTED)
        if (ProvisioningEndpoint.entries.any { service.getCharacteristic(it.characteristicUuid) == null }) {
            throw SetupFailure(SetupIssue.UNSUPPORTED)
        }
    }

    override fun exchange(endpoint: ProvisioningEndpoint, request: ByteArray): ByteArray {
        val connection = gatt ?: throw IOException("GATT is closed")
        val uuid = endpoint.characteristicUuid
        val characteristic = connection.getService(SERVICE)?.getCharacteristic(uuid)
            ?: throw IOException("Missing GATT characteristic")
        if (!write(connection, characteristic, request)) throw IOException("Cannot write GATT")
        await(EventType.WRITE, uuid = uuid)
        if (!connection.readCharacteristic(characteristic)) throw IOException("Cannot read GATT")
        return await(EventType.READ, uuid = uuid).bytes ?: throw IOException("Empty GATT response")
    }

    @Suppress("DEPRECATION")
    private fun write(connection: BluetoothGatt, characteristic: BluetoothGattCharacteristic, bytes: ByteArray): Boolean {
        val type = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        if (Build.VERSION.SDK_INT >= 33) {
            return connection.writeCharacteristic(characteristic, bytes, type) == BluetoothStatusCodes.SUCCESS
        }
        characteristic.writeType = type
        characteristic.value = bytes
        return connection.writeCharacteristic(characteristic)
    }

    private fun await(
        type: EventType,
        uuid: UUID? = null,
        requireSuccess: Boolean = true,
        timeoutSeconds: Long = 8,
    ): Event {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds)
        while (!closed) {
            val remaining = deadline - System.nanoTime()
            if (remaining <= 0) break
            val event = events.poll(remaining, TimeUnit.NANOSECONDS) ?: break
            if (event.type == EventType.DISCONNECTED) throw IOException("GATT disconnected")
            if (event.type == type && event.uuid == uuid) {
                if (requireSuccess && event.status != BluetoothGatt.GATT_SUCCESS) throw IOException("GATT operation failed")
                return event
            }
        }
        throw IOException("GATT operation interrupted or timed out")
    }

    override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
        if (status != BluetoothGatt.GATT_SUCCESS || newState == BluetoothProfile.STATE_DISCONNECTED) {
            events.offer(Event(EventType.DISCONNECTED, status))
        } else if (newState == BluetoothProfile.STATE_CONNECTED) {
            events.offer(Event(EventType.CONNECTED))
        }
    }

    override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
        events.offer(Event(EventType.MTU, status))
    }

    override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
        events.offer(Event(EventType.SERVICES, status))
    }

    override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
        events.offer(Event(EventType.WRITE, status, characteristic.uuid))
    }

    override fun onCharacteristicRead(
        gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray, status: Int,
    ) {
        events.offer(Event(EventType.READ, status, characteristic.uuid, value.copyOf()))
    }

    @Deprecated("GATT value callback for Android 10–12")
    @Suppress("DEPRECATION")
    override fun onCharacteristicRead(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
        if (Build.VERSION.SDK_INT < 33) {
            events.offer(Event(EventType.READ, status, characteristic.uuid, characteristic.value?.copyOf()))
        }
    }

    override fun close() {
        val connection = synchronized(lock) {
            closed = true
            gatt.also { gatt = null }
        }
        events.offer(Event(EventType.DISCONNECTED))
        if (connection != null) {
            try { connection.disconnect() } catch (_: SecurityException) { }
            try { connection.close() } catch (_: SecurityException) { }
        }
    }

    companion object {
        const val NAME_PREFIX = "PROV_WASD_"
        val SERVICE: UUID = UUID.fromString("1775244d-6b43-439b-877c-060f2d9bed07")
    }
}
