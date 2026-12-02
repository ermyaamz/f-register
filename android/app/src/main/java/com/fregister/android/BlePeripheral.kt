package com.fregister.android

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelUuid
import java.io.ByteArrayOutputStream
import java.util.UUID

/**
 * BLE GATT server + advertising. The iPhone is the central.
 * TX (notify) = Android -> iPhone, RX (write) = iPhone -> Android.
 * Every packet = [flags][chunk], flags: 0x02 first chunk of a record, 0x01 last chunk.
 * Everything runs on one "ble" thread.
 */
@SuppressLint("MissingPermission")
class BlePeripheral(private val ctx: Context, private val cb: Callback) {

    interface Callback {
        fun onRecord(dev: BluetoothDevice, rec: ByteArray)
        fun onDisconnected(dev: BluetoothDevice)
        fun onBleState(text: String)
    }

    companion object {
        val SERVICE: UUID = UUID.fromString("E7A10001-4C2B-4F7E-9B1D-3A5C6E8F0A12")
        val TX: UUID = UUID.fromString("E7A10002-4C2B-4F7E-9B1D-3A5C6E8F0A12")
        val RX: UUID = UUID.fromString("E7A10003-4C2B-4F7E-9B1D-3A5C6E8F0A12")
        val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        private const val F_END = 0x01
        private const val F_START = 0x02
        private const val MAX_RECORD = 2_000_000
        private const val MAX_PACKET = 512
    }

    private class Peer(val dev: BluetoothDevice) {
        var mtu = 23
        var subscribed = false
        val rx = ByteArrayOutputStream()
        var rxActive = false
        val queue = ArrayDeque<ByteArray>()
        var inFlight = false
        var token = Any()
        var busyRetries = 0
    }

    private val thread = HandlerThread("ble").apply { start() }
    private val handler = Handler(thread.looper)
    private val mgr = ctx.getSystemService(BluetoothManager::class.java)
    private var server: BluetoothGattServer? = null
    private var txChar: BluetoothGattCharacteristic? = null
    private val peers = HashMap<String, Peer>()

    @Volatile
    private var advertising = false

    fun start() {
        handler.post { startInternal() }
    }

    fun stop() {
        handler.post { stopInternal() }
    }

    /** Bluetooth was turned off/on: rebuild everything. */
    fun restart() {
        handler.post {
            stopInternal()
            startInternal()
        }
    }

    fun disconnect(dev: BluetoothDevice) {
        handler.post { server?.cancelConnection(dev) }
    }

    private fun startInternal() {
        val adapter = mgr.adapter
        if (adapter == null || !adapter.isEnabled) {
            cb.onBleState("Bluetooth is off")
            return
        }
        if (server != null) {
            startAdvertising()
            return
        }
        val s = mgr.openGattServer(ctx, gattCb)
        if (s == null) {
            L.e("openGattServer failed")
            cb.onBleState("Bluetooth error")
            return
        }
        val svc = BluetoothGattService(SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        val tx = BluetoothGattCharacteristic(
            TX,
            BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_READ,
            BluetoothGattCharacteristic.PERMISSION_READ
        )
        tx.addDescriptor(
            BluetoothGattDescriptor(
                CCCD,
                BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE
            )
        )
        val rx = BluetoothGattCharacteristic(
            RX,
            BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
            BluetoothGattCharacteristic.PERMISSION_WRITE
        )
        svc.addCharacteristic(tx)
        svc.addCharacteristic(rx)
        server = s
        txChar = tx
        if (!s.addService(svc)) L.e("addService returned false")
        // advertising starts in onServiceAdded
    }

    private fun stopInternal() {
        try {
            mgr.adapter?.bluetoothLeAdvertiser?.stopAdvertising(advCb)
        } catch (e: Exception) {
            L.w("stopAdvertising", e)
        }
        advertising = false
        val s = server
        peers.values.forEach { p ->
            try { s?.cancelConnection(p.dev) } catch (_: Exception) {}
            cb.onDisconnected(p.dev)
        }
        peers.clear()
        try { s?.close() } catch (_: Exception) {}
        server = null
        txChar = null
    }

    private val advCb = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
            advertising = true
            L.i("advertising")
            cb.onBleState("Waiting for iPhone")
        }

        override fun onStartFailure(errorCode: Int) {
            if (errorCode == ADVERTISE_FAILED_ALREADY_STARTED) {
                advertising = true
                return
            }
            advertising = false
            L.e("advertising failed, code $errorCode")
            cb.onBleState("Advertising failed ($errorCode)")
            handler.postDelayed({ startAdvertising() }, 5000)
        }
    }

    private fun startAdvertising() {
        if (advertising || server == null) return
        val adv = mgr.adapter?.bluetoothLeAdvertiser
        if (adv == null) {
            L.e("no BLE advertiser")
            return
        }
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_BALANCED)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM)
            .setConnectable(true)
            .setTimeout(0)
            .build()
        val data = AdvertiseData.Builder()
            .addServiceUuid(ParcelUuid(SERVICE))
            .setIncludeDeviceName(false)
            .setIncludeTxPowerLevel(false)
            .build()
        try {
            adv.startAdvertising(settings, data, advCb)
        } catch (e: Exception) {
            L.e("startAdvertising", e)
        }
    }

    private val gattCb = object : BluetoothGattServerCallback() {
        override fun onServiceAdded(status: Int, service: BluetoothGattService) {
            handler.post {
                if (status == BluetoothGatt.GATT_SUCCESS) startAdvertising()
                else L.e("onServiceAdded status $status")
            }
        }

        override fun onConnectionStateChange(dev: BluetoothDevice, status: Int, newState: Int) {
            handler.post {
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    peers.getOrPut(dev.address) { Peer(dev) }
                    L.i("BLE connected ${dev.address}")
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    if (peers.remove(dev.address) != null) {
                        L.i("BLE disconnected ${dev.address} (status $status)")
                        cb.onDisconnected(dev)
                    }
                }
            }
        }

        override fun onMtuChanged(dev: BluetoothDevice, mtu: Int) {
            handler.post {
                peers.getOrPut(dev.address) { Peer(dev) }.mtu = mtu
                L.i("MTU $mtu")
            }
        }

        override fun onCharacteristicReadRequest(
            dev: BluetoothDevice, requestId: Int, offset: Int, ch: BluetoothGattCharacteristic
        ) {
            server?.sendResponse(dev, requestId, BluetoothGatt.GATT_SUCCESS, 0, ByteArray(0))
        }

        override fun onDescriptorReadRequest(
            dev: BluetoothDevice, requestId: Int, offset: Int, d: BluetoothGattDescriptor
        ) {
            server?.sendResponse(
                dev, requestId, BluetoothGatt.GATT_SUCCESS, 0,
                BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE
            )
        }

        override fun onDescriptorWriteRequest(
            dev: BluetoothDevice, requestId: Int, d: BluetoothGattDescriptor,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray?
        ) {
            if (responseNeeded) server?.sendResponse(dev, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
            val on = value != null && value.isNotEmpty() && (value[0].toInt() and 1) != 0
            handler.post {
                peers.getOrPut(dev.address) { Peer(dev) }.subscribed = on
                L.i("notifications ${if (on) "on" else "off"} for ${dev.address}")
            }
        }

        override fun onCharacteristicWriteRequest(
            dev: BluetoothDevice, requestId: Int, ch: BluetoothGattCharacteristic,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray?
        ) {
            if (responseNeeded) server?.sendResponse(dev, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
            if (ch.uuid != RX || value == null || value.isEmpty()) return
            val copy = value.copyOf()
            handler.post { onPacket(dev, copy) }
        }

        override fun onExecuteWrite(dev: BluetoothDevice, requestId: Int, execute: Boolean) {
            server?.sendResponse(dev, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
        }

        override fun onNotificationSent(dev: BluetoothDevice, status: Int) {
            handler.post {
                val p = peers[dev.address] ?: return@post
                p.inFlight = false
                pump(p)
            }
        }
    }

    private fun onPacket(dev: BluetoothDevice, v: ByteArray) {
        val p = peers.getOrPut(dev.address) { Peer(dev) }
        val f = v[0].toInt()
        if (f and F_START != 0) {
            p.rx.reset()
            p.rxActive = true
        }
        if (!p.rxActive) return
        p.rx.write(v, 1, v.size - 1)
        if (p.rx.size() > MAX_RECORD) {
            L.w("record too large, dropped")
            p.rx.reset()
            p.rxActive = false
            return
        }
        if (f and F_END != 0) {
            p.rxActive = false
            val rec = p.rx.toByteArray()
            p.rx.reset()
            cb.onRecord(dev, rec)
        }
    }

    /** Queue one record for the iPhone (any thread). */
    fun send(dev: BluetoothDevice, rec: ByteArray) {
        handler.post {
            val p = peers[dev.address] ?: return@post
            // An ATT value is at most 512 bytes. iPhones negotiate MTU 517, so mtu-3 (514) is too big
            // and the iPhone gets cut-off packets (broken records, "protocol error").
            val chunk = minOf(maxOf(20, p.mtu - 3), MAX_PACKET) - 1
            var off = 0
            do {
                val n = minOf(chunk, rec.size - off)
                var f = 0
                if (off == 0) f = f or F_START
                if (off + n == rec.size) f = f or F_END
                val pkt = ByteArray(n + 1)
                pkt[0] = f.toByte()
                System.arraycopy(rec, off, pkt, 1, n)
                p.queue.addLast(pkt)
                off += n
            } while (off < rec.size)
            pump(p)
        }
    }

    private fun pump(p: Peer) {
        if (p.inFlight || peers[p.dev.address] !== p) return
        val s = server ?: return
        val ch = txChar ?: return
        val pkt = p.queue.removeFirstOrNull() ?: return
        val r = try {
            s.notifyCharacteristicChanged(p.dev, ch, false, pkt)
        } catch (e: Exception) {
            L.w("notify failed", e)
            -1
        }
        if (r != BluetoothStatusCodes.SUCCESS) {
            p.queue.addFirst(pkt)
            if (++p.busyRetries > 250) {
                L.w("notify stuck (code $r), dropping ${p.queue.size} packets")
                p.queue.clear()
                p.busyRetries = 0
                return
            }
            handler.postDelayed({ pump(p) }, 20)
            return
        }
        p.busyRetries = 0
        p.inFlight = true
        val token = Any()
        p.token = token
        handler.postDelayed({
            if (p.inFlight && p.token === token) {
                p.inFlight = false
                pump(p)
            }
        }, 1000)
    }
}
