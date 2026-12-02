import CoreBluetooth
import Foundation

protocol BLECentralDelegate: AnyObject {
    func blePower(_ power: BLECentral.Power)
    func bleSearching()
    func bleConnecting()
    func bleReady()
    func bleRecord(_ record: Data)
    func bleDisconnected()
}

/// Finds the Android phone (it advertises our service), connects, and moves whole records.
/// Every packet = [flags][chunk], flags: 0x02 first chunk of a record, 0x01 last chunk.
final class BLECentral: NSObject, CBCentralManagerDelegate, CBPeripheralDelegate {
    enum Power { case on, off, unauthorized, unsupported, unknown }

    static let serviceUUID = CBUUID(string: "E7A10001-4C2B-4F7E-9B1D-3A5C6E8F0A12")
    static let txUUID = CBUUID(string: "E7A10002-4C2B-4F7E-9B1D-3A5C6E8F0A12") // Android -> iPhone (notify)
    static let rxUUID = CBUUID(string: "E7A10003-4C2B-4F7E-9B1D-3A5C6E8F0A12") // iPhone -> Android (write)
    private static let fEnd: UInt8 = 0x01
    private static let fStart: UInt8 = 0x02
    private static let maxRecord = 4_000_000

    weak var delegate: BLECentralDelegate?
    private var central: CBCentralManager!
    private var peripheral: CBPeripheral?
    private var txChar: CBCharacteristic?
    private var rxChar: CBCharacteristic?
    private var inbox = Data()
    private var receiving = false
    private var outbox: [Data] = []
    private var writing = false
    private(set) var ready = false
    private var paused = false
    private var retryDelay: TimeInterval = 1
    private var retryWork: DispatchWorkItem?
    private var connectWork: DispatchWorkItem?

    init(delegate: BLECentralDelegate) {
        self.delegate = delegate
        super.init()
        central = CBCentralManager(delegate: self, queue: .main, options: [
            CBCentralManagerOptionRestoreIdentifierKey: "com.fregister.central",
            CBCentralManagerOptionShowPowerAlertKey: true,
        ])
    }

    // MARK: - Control

    /// Try to (re)connect after a delay. Also ends a pause.
    func reconnect(after delay: TimeInterval) {
        retryWork?.cancel()
        let w = DispatchWorkItem { [weak self] in
            guard let self else { return }
            self.paused = false
            self.kick()
        }
        retryWork = w
        DispatchQueue.main.asyncAfter(deadline: .now() + delay, execute: w)
    }

    /// Drop the connection and come back after `delay` seconds.
    func disconnect(retryAfter delay: TimeInterval) {
        retryDelay = delay
        connectWork?.cancel()
        if let p = peripheral, p.state != .disconnected { central.cancelPeripheralConnection(p) }
        reconnect(after: delay)
    }

    /// Stop until reconnect() is called.
    func pause() {
        paused = true
        retryWork?.cancel()
        connectWork?.cancel()
        if central.isScanning { central.stopScan() }
        if let p = peripheral, p.state != .disconnected { central.cancelPeripheralConnection(p) }
    }

    private func kick() {
        guard central.state == .poweredOn, !paused else { return }
        if let p = peripheral {
            switch p.state {
            case .connected:
                if !ready { setUp(p) }
                return
            case .connecting:
                break
            default:
                // a pending connect never times out, iOS completes it when the phone shows up
                central.connect(p, options: nil)
            }
        }
        for p in central.retrieveConnectedPeripherals(withServices: [Self.serviceUUID]) where p.identifier != peripheral?.identifier {
            adopt(p)
            return
        }
        if !central.isScanning {
            central.scanForPeripherals(withServices: [Self.serviceUUID], options: nil)
        }
        delegate?.bleSearching()
    }

    private func adopt(_ p: CBPeripheral) {
        if central.isScanning { central.stopScan() }
        if let old = peripheral, old.identifier != p.identifier, old.state != .disconnected {
            central.cancelPeripheralConnection(old)
        }
        peripheral = p
        p.delegate = self
        if p.state == .connected {
            setUp(p)
        } else if p.state != .connecting {
            central.connect(p, options: nil)
        }
        delegate?.bleConnecting()

        connectWork?.cancel()
        let w = DispatchWorkItem { [weak self] in
            guard let self, !self.ready, let cur = self.peripheral, cur.identifier == p.identifier else { return }
            Log.i("connect timed out")
            self.central.cancelPeripheralConnection(cur)
            self.reconnect(after: 1)
        }
        connectWork = w
        DispatchQueue.main.asyncAfter(deadline: .now() + 20, execute: w)
    }

    private func setUp(_ p: CBPeripheral) {
        p.delegate = self
        ready = false
        txChar = nil
        rxChar = nil
        p.discoverServices([Self.serviceUUID])
    }

    private func lost() {
        connectWork?.cancel()
        ready = false
        txChar = nil
        rxChar = nil
        outbox.removeAll()
        writing = false
        inbox = Data()
        receiving = false
        delegate?.bleDisconnected()
        if !paused { reconnect(after: retryDelay) }
        retryDelay = 1
    }

    // MARK: - Sending

    func send(_ record: Data) {
        guard ready, let p = peripheral else { return }
        let r = Data(record)
        // An ATT value is at most 512 bytes.
        let chunk = min(512, max(20, p.maximumWriteValueLength(for: .withoutResponse))) - 1
        var off = 0
        repeat {
            let n = min(chunk, r.count - off)
            var flags: UInt8 = 0
            if off == 0 { flags |= Self.fStart }
            if off + n == r.count { flags |= Self.fEnd }
            var pkt = Data([flags])
            pkt.append(r.subdata(in: off..<(off + n)))
            outbox.append(pkt)
            off += n
        } while off < r.count
        pump()
    }

    private func pump() {
        guard !writing, ready, let p = peripheral, let rx = rxChar, !outbox.isEmpty else { return }
        writing = true
        p.writeValue(outbox.removeFirst(), for: rx, type: .withResponse)
    }

    // MARK: - CBCentralManagerDelegate

    func centralManagerDidUpdateState(_ c: CBCentralManager) {
        switch c.state {
        case .poweredOn:
            Log.i("Bluetooth on")
            delegate?.blePower(.on)
            kick()
        case .poweredOff:
            Log.i("Bluetooth off")
            lostWithoutRetry()
            delegate?.blePower(.off)
        case .unauthorized:
            lostWithoutRetry()
            delegate?.blePower(.unauthorized)
        case .unsupported:
            delegate?.blePower(.unsupported)
        default:
            delegate?.blePower(.unknown)
        }
    }

    private func lostWithoutRetry() {
        retryWork?.cancel()
        connectWork?.cancel()
        ready = false
        txChar = nil
        rxChar = nil
        outbox.removeAll()
        writing = false
        inbox = Data()
        receiving = false
        delegate?.bleDisconnected()
    }

    func centralManager(_ c: CBCentralManager, willRestoreState dict: [String: Any]) {
        if let list = dict[CBCentralManagerRestoredStatePeripheralsKey] as? [CBPeripheral], let p = list.first {
            peripheral = p
            p.delegate = self
            Log.i("restored after relaunch (\(p.state == .connected ? "connected" : "not connected"))")
        }
    }

    func centralManager(_ c: CBCentralManager, didDiscover p: CBPeripheral, advertisementData: [String: Any], rssi RSSI: NSNumber) {
        guard !paused else { return }
        Log.i("found \(p.name ?? "Android phone") (\(RSSI) dBm)")
        adopt(p)
    }

    func centralManager(_ c: CBCentralManager, didConnect p: CBPeripheral) {
        guard p.identifier == peripheral?.identifier else {
            c.cancelPeripheralConnection(p)
            return
        }
        Log.i("connected")
        if c.isScanning { c.stopScan() }
        setUp(p)
    }

    func centralManager(_ c: CBCentralManager, didFailToConnect p: CBPeripheral, error: Error?) {
        guard p.identifier == peripheral?.identifier else { return }
        Log.i("connect failed\(error.map { ": \($0.localizedDescription)" } ?? "")")
        lost()
    }

    func centralManager(_ c: CBCentralManager, didDisconnectPeripheral p: CBPeripheral, error: Error?) {
        guard p.identifier == peripheral?.identifier else { return }
        Log.i("disconnected\(error.map { ": \($0.localizedDescription)" } ?? "")")
        lost()
    }

    // MARK: - CBPeripheralDelegate

    func peripheral(_ p: CBPeripheral, didDiscoverServices error: Error?) {
        guard let s = p.services?.first(where: { $0.uuid == Self.serviceUUID }) else {
            Log.i("F register service not found")
            central.cancelPeripheralConnection(p)
            return
        }
        p.discoverCharacteristics([Self.txUUID, Self.rxUUID], for: s)
    }

    func peripheral(_ p: CBPeripheral, didDiscoverCharacteristicsFor s: CBService, error: Error?) {
        txChar = s.characteristics?.first { $0.uuid == Self.txUUID }
        rxChar = s.characteristics?.first { $0.uuid == Self.rxUUID }
        guard let tx = txChar, rxChar != nil else {
            Log.i("characteristics missing")
            central.cancelPeripheralConnection(p)
            return
        }
        p.setNotifyValue(true, for: tx)
    }

    func peripheral(_ p: CBPeripheral, didUpdateNotificationStateFor ch: CBCharacteristic, error: Error?) {
        guard ch.uuid == Self.txUUID else { return }
        if let error {
            Log.i("subscribe failed: \(error.localizedDescription)")
            central.cancelPeripheralConnection(p)
            return
        }
        guard ch.isNotifying else { return }
        connectWork?.cancel()
        inbox = Data()
        receiving = false
        outbox.removeAll()
        writing = false
        ready = true
        Log.i("link up (write size \(p.maximumWriteValueLength(for: .withoutResponse)))")
        delegate?.bleReady()
    }

    func peripheral(_ p: CBPeripheral, didUpdateValueFor ch: CBCharacteristic, error: Error?) {
        guard ch.uuid == Self.txUUID, let raw = ch.value, !raw.isEmpty else { return }
        let v = Data(raw)
        let flags = v[0]
        if flags & Self.fStart != 0 {
            inbox = Data()
            receiving = true
        }
        guard receiving else { return }
        inbox.append(v.subdata(in: 1..<v.count))
        if inbox.count > Self.maxRecord {
            Log.i("record too big, dropped")
            inbox = Data()
            receiving = false
            return
        }
        if flags & Self.fEnd != 0 {
            let rec = inbox
            inbox = Data()
            receiving = false
            delegate?.bleRecord(rec)
        }
    }

    func peripheral(_ p: CBPeripheral, didWriteValueFor ch: CBCharacteristic, error: Error?) {
        writing = false
        if let error { Log.i("write failed: \(error.localizedDescription)") }
        pump()
    }

    func peripheral(_ p: CBPeripheral, didModifyServices invalidatedServices: [CBService]) {
        if invalidatedServices.contains(where: { $0.uuid == Self.serviceUUID }) {
            Log.i("Android restarted its Bluetooth service")
            central.cancelPeripheralConnection(p)
        }
    }
}
