// Written from the OpenBikeControl specification (MIT) and Homewind captures; contains no third-party implementation code.
package io.homewind.karoo.shift

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.ParcelUuid
import android.os.SystemClock
import io.homewind.karoo.Prefs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Bluetooth LE connection to the Homewind brake sensor. [run] searches, connects and reconnects
 * until it is cancelled; whatever ends a connection (sensor off, out of range, cancelled) sets
 * [percent] to 0 first, so a brake is never left on.
 *
 * The sensor used last is connected by its address, without a scan (a scan in the background may
 * return nothing); every other attempt is a scan for the service.
 *
 * Permissions: the app targets SDK 28, so BLUETOOTH / BLUETOOTH_ADMIN are enough to connect. To scan
 * it holds BLUETOOTH_SCAN declared "neverForLocation" (asked for in the settings): without that flag
 * Android gives results only with the location permission and location turned on.
 */
@SuppressLint("MissingPermission") // checked in scan(); SecurityException is handled in run()
class BrakeLink(
    private val ctx: Context,
    /** The brake can be used now; otherwise only the Karoo's sensor list asks, and the search is rarer. */
    private val urgent: () -> Boolean,
    /** Addresses the Karoo's sensor list asks for; a search takes only these. Empty = any sensor. */
    private val only: () -> Set<String>,
    private val log: (String) -> Unit,
) {
    enum class Status { OFF, NO_BLUETOOTH, BLUETOOTH_OFF, NEEDS_PERMISSION, SEARCHING, CONNECTING, CONNECTED }

    private val _status = MutableStateFlow(Status.OFF)
    val status: StateFlow<Status> = _status.asStateFlow()

    private val _percent = MutableStateFlow(0)

    /** Brake strength 0..100; 0 whenever no sensor is connected. */
    val percent: StateFlow<Int> = _percent.asStateFlow()

    private val _calibration = MutableStateFlow<BrakeCalibration?>(null)

    /** Running calibration or its result; null = none since the connection began. */
    val calibration: StateFlow<BrakeCalibration?> = _calibration.asStateFlow()

    /** Events of the connection that can calibrate now, null = none (not connected, or older sensor software). */
    @Volatile private var calEvents: Channel<Event>? = null
    val canCalibrate: Boolean get() = calEvents != null

    /** Calibrates 100 %: the sensor takes the strongest pull of the next seconds ([calibration]). */
    fun calibrate() {
        calEvents?.trySend(Event.Calibrate)
    }

    private var anySensor = false
    private var lastConnected: String? = null
    private var brakeSince = 0L
    private var brakePeak = 0

    /** Devices with the same service that are no brake sensor (other controllers), until a new search. */
    private val others = mutableSetOf<String>()
    /** Connections to an unknown device that did not show the sensor's services, by address. */
    private val incomplete = mutableMapOf<String, Int>()

    private fun now() = SystemClock.elapsedRealtime()

    private fun setStatus(s: Status) {
        if (_status.value != s) {
            log("brake sensor: ${s.name.lowercase().replace('_', ' ')}")
            _status.value = s
        }
    }

    /** Address of the sensor connected now, null = none. */
    @Volatile var connectedTo: String? = null
        private set

    /** [scanFirst]: asked for in the settings; then any brake sensor counts, not only those of the Karoo's list. */
    suspend fun run(scanFirst: Boolean) {
        anySensor = scanFirst
        if (scanFirst) lastConnected = null
        var wasUrgent = urgent()

        /** Ride control started since the last look: search eagerly, the known sensor first. */
        fun woke(): Boolean {
            val u = urgent()
            val woke = u && !wasUrgent
            wasUrgent = u
            return woke
        }
        others.clear()
        incomplete.clear()
        var since = now()
        var byAddress = !scanFirst
        try {
            while (true) {
                val connected = try {
                    attempt(byAddress, eager = now() - since < EAGER_MS)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: SecurityException) {
                    log("brake sensor: not allowed: ${e.message}")
                    setStatus(Status.NEEDS_PERMISSION)
                    false
                } catch (e: Exception) {
                    // For example Bluetooth switched off between the check and the scan: try again later.
                    log("brake sensor: $e")
                    false
                }
                if (connected) since = now() // was connected and got lost: search eagerly again
                byAddress = connected || !byAddress
                if (connected) anySensor = false
                if (woke()) {
                    since = now()
                    byAddress = true
                }
                if (_status.value == Status.CONNECTING || _status.value == Status.CONNECTED) setStatus(Status.SEARCHING)
                // Not found for a while (sensor off): search less often, saves battery.
                if (now() - since < EAGER_MS) {
                    delay(PAUSE_MS)
                } else {
                    val until = now() + if (urgent()) SLOW_PAUSE_MS else IDLE_PAUSE_MS
                    while (now() < until) {
                        delay(PAUSE_MS)
                        if (woke()) {
                            since = now()
                            byAddress = true
                            break
                        }
                    }
                }
            }
        } finally {
            _percent.value = 0
            setStatus(Status.OFF)
        }
    }

    /** One search or connection; returns when it ended. True if the sensor was connected. */
    private suspend fun attempt(byAddress: Boolean, eager: Boolean): Boolean {
        val adapter = ctx.getSystemService(BluetoothManager::class.java)?.adapter
        if (adapter == null) {
            setStatus(Status.NO_BLUETOOTH)
            return false
        }
        if (!adapter.isEnabled) {
            setStatus(Status.BLUETOOTH_OFF)
            return false
        }
        val saved = Prefs.brakeSensor(ctx)
        if (byAddress && saved != null && BluetoothAdapter.checkBluetoothAddress(saved)) {
            setStatus(Status.SEARCHING)
            return session(adapter, adapter.getRemoteDevice(saved))
        }
        val found = scan(adapter, eager) ?: return false
        setStatus(Status.CONNECTING)
        return session(adapter, found)
    }

    private suspend fun scan(adapter: BluetoothAdapter, eager: Boolean): BluetoothDevice? {
        if (!mayScan(ctx)) {
            // A known sensor still connects by its address.
            setStatus(if (Prefs.brakeSensor(ctx) == null) Status.NEEDS_PERMISSION else Status.SEARCHING)
            return null
        }
        val scanner = adapter.bluetoothLeScanner ?: return null
        setStatus(Status.SEARCHING)
        awaitScanSlot()
        if (!adapter.isEnabled) return null
        val found = CompletableDeferred<BluetoothDevice?>()
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val d = result.device ?: return
                if (wanted.isNotEmpty() && d.address !in wanted) return
                if (d.address !in skip && found.complete(d)) log("brake sensor: found by search")
            }

            override fun onScanFailed(errorCode: Int) {
                log("brake sensor: scan failed ($errorCode)")
                found.complete(null)
            }

            private val skip = others.toSet()
            // The one connected last counts too: an old entry in the Karoo's list must not lock it out.
            private val wanted = (if (anySensor) emptySet() else only()).let { if (it.isEmpty()) it else it + listOfNotNull(lastConnected) }
        }
        val filter = ScanFilter.Builder().setServiceUuid(ParcelUuid(BrakeProtocol.SERVICE)).build()
        val settings = ScanSettings.Builder().setScanMode(if (eager) ScanSettings.SCAN_MODE_LOW_LATENCY else ScanSettings.SCAN_MODE_LOW_POWER).build()
        try {
            scanner.startScan(listOf(filter), settings, callback)
            return withTimeoutOrNull(SCAN_MS) { found.await() }
        } finally {
            // Bluetooth may have been switched off meanwhile.
            runCatching { scanner.stopScan(callback) }
        }
    }

    private sealed class Event {
        data class Link(val up: Boolean, val status: Int) : Event()
        data class Services(val ok: Boolean) : Event()
        data class Subscribed(val ok: Boolean) : Event()
        class Read(val uuid: UUID, val value: ByteArray?) : Event()
        class Notified(val value: ByteArray) : Event()
        class CalNotified(val value: ByteArray) : Event()
        data class Written(val ok: Boolean) : Event()
        data object Calibrate : Event()
    }

    /** One connection from connect to close. Events arrive on Bluetooth threads and are handled here in order. */
    private suspend fun session(adapter: BluetoothAdapter, device: BluetoothDevice): Boolean {
        val events = Channel<Event>(Channel.UNLIMITED)
        val down = AtomicBoolean(false) // also seen when the event itself gets lost with a timeout
        val callback = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                val up = newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS
                if (!up) down.set(true)
                events.trySend(Event.Link(up, status))
            }

            override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                events.trySend(Event.Services(status == BluetoothGatt.GATT_SUCCESS))
            }

            override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
                events.trySend(Event.Subscribed(status == BluetoothGatt.GATT_SUCCESS))
            }

            @Deprecated("The variant with the value needs Android 13; the Karoo has 12")
            override fun onCharacteristicRead(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
                @Suppress("DEPRECATION")
                val value = if (status == BluetoothGatt.GATT_SUCCESS) characteristic.value?.copyOf() else null
                events.trySend(Event.Read(characteristic.uuid, value))
            }

            @Deprecated("The variant with the value needs Android 13; the Karoo has 12")
            override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
                @Suppress("DEPRECATION")
                val value = characteristic.value?.copyOf() ?: return
                if (characteristic.uuid == BrakeProtocol.BUTTONS) events.trySend(Event.Notified(value))
                if (characteristic.uuid == BrakeProtocol.CALIBRATION) events.trySend(Event.CalNotified(value))
            }

            override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
                events.trySend(Event.Written(status == BluetoothGatt.GATT_SUCCESS))
            }
        }
        val gatt = device.connectGatt(ctx, false, callback, BluetoothDevice.TRANSPORT_LE) ?: return false
        try {
            val (buttons, cal) = prepare(gatt, device, events) ?: return false
            if (down.get()) return false
            if (cal != null) calEvents = events
            connectedTo = device.address
            lastConnected = device.address
            setStatus(Status.CONNECTED)
            follow(gatt, buttons, cal, events) { down.get() || !adapter.isEnabled }
            return true
        } finally {
            // Before anything else: the brake never outlives the connection.
            val wasBraking = _percent.value > 0
            _percent.value = 0
            connectedTo = null
            calEvents = null
            // Lost while calibrating: say so once the sensor is back.
            if (_calibration.value?.state == BrakeCalibration.State.RUNNING) {
                _calibration.value = BrakeCalibration(BrakeCalibration.State.NO_ANSWER, at = now())
            }
            if (wasBraking) logBrakeEnd("connection ended")
            runCatching { gatt.disconnect() }
            runCatching { gatt.close() }
            events.close()
        }
    }

    /** Waits for the first event of type [T]; null when the link ends or nothing comes in time. */
    private suspend inline fun <reified T : Event> await(events: Channel<Event>, timeoutMs: Long): T? = withTimeoutOrNull(timeoutMs) {
        var result: T? = null
        while (result == null) {
            val e = events.receive()
            if (e is Event.Link && !e.up) break
            if (e is Event.Notified) take(e.value)
            if (e is Event.CalNotified) takeCalibration(e.value)
            if (e is T) result = e
        }
        result
    }

    /** What a ready connection works with; [cal] = null: the sensor software knows no calibration. */
    private data class Ready(val buttons: BluetoothGattCharacteristic, val cal: BluetoothGattCharacteristic?)

    /** Connects, checks that it is the brake sensor and subscribes; null when it did not work. */
    private suspend fun prepare(gatt: BluetoothGatt, device: BluetoothDevice, events: Channel<Event>): Ready? {
        await<Event.Link>(events, CONNECT_MS) ?: return null
        setStatus(Status.CONNECTING)
        if (!gatt.discoverServices() || await<Event.Services>(events, STEP_MS)?.ok != true) return failed("no services")
        val buttons = gatt.getService(BrakeProtocol.SERVICE)?.getCharacteristic(BrakeProtocol.BUTTONS)
        val model = gatt.getService(BrakeProtocol.DEVICE_INFO)?.getCharacteristic(BrakeProtocol.MODEL_NUMBER)
        if (buttons == null || model == null) return incomplete(device)
        if (!gatt.readCharacteristic(model)) return failed("model not readable")
        val read = await<Event.Read>(events, STEP_MS) ?: return failed("no model")
        if (read.value == null) return failed("no model")
        if (!BrakeProtocol.isBrakeSensor(read.value)) return other(device)
        // The calibration first: brake values come only when nothing is left to wait for.
        var cal = gatt.getService(BrakeProtocol.CAL_SERVICE)?.getCharacteristic(BrakeProtocol.CALIBRATION)
        if (cal != null && !(subscribe(gatt, cal, events) ?: return failed("no answer"))) cal = null
        if (cal == null) log("brake sensor: no calibration over Bluetooth")
        if (subscribe(gatt, buttons, events) != true) return failed("subscribing failed")
        Prefs.setBrakeSensor(ctx, device.address)
        return Ready(buttons, cal)
    }

    /** False: refused; null: no answer or the link ended. */
    @Suppress("DEPRECATION")
    private suspend fun subscribe(gatt: BluetoothGatt, c: BluetoothGattCharacteristic, events: Channel<Event>): Boolean? {
        val config = c.getDescriptor(BrakeProtocol.NOTIFY_CONFIG) ?: return false
        gatt.setCharacteristicNotification(c, true)
        config.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        if (!gatt.writeDescriptor(config)) return false
        return await<Event.Subscribed>(events, STEP_MS)?.ok
    }

    private fun failed(why: String): Ready? {
        log("brake sensor: $why")
        return null
    }

    /**
     * Services missing: a stale list or a link just dropping, so the known sensor stays saved. An
     * unknown device is skipped after a few tries.
     */
    private fun incomplete(device: BluetoothDevice): Ready? {
        if (Prefs.brakeSensor(ctx) != device.address) {
            val n = (incomplete[device.address] ?: 0) + 1
            incomplete[device.address] = n
            if (n >= MAX_INCOMPLETE) others += device.address
        }
        return failed("services incomplete")
    }

    /** Another controller with the same service: not asked again in this search. */
    private fun other(device: BluetoothDevice): Ready? {
        others += device.address
        if (Prefs.brakeSensor(ctx) == device.address) Prefs.setBrakeSensor(ctx, null)
        return failed("another OpenBikeControl device, skipped")
    }

    /** Takes the values until the link ends or the sensor stays silent while braking ([BrakeWatch]). */
    @Suppress("DEPRECATION")
    private suspend fun follow(gatt: BluetoothGatt, buttons: BluetoothGattCharacteristic, cal: BluetoothGattCharacteristic?, events: Channel<Event>, gone: () -> Boolean) {
        val watch = BrakeWatch()
        watch.heard(now())
        var calibrate = false
        while (true) {
            val braking = _percent.value > 0
            when (val e = withTimeoutOrNull(watch.waitMs(now(), braking)) { events.receive() }) {
                is Event.Link -> if (!e.up) {
                    log("brake sensor: disconnected (${e.status})")
                    return
                }
                is Event.Notified -> {
                    watch.heard(now())
                    take(e.value)
                }
                is Event.Read -> {
                    watch.answered(now())
                    e.value?.let { take(it) }
                }
                is Event.CalNotified -> takeCalibration(e.value)
                is Event.Calibrate -> calibrate = true
                else -> Unit
            }
            if (gone()) {
                log("brake sensor: connection gone")
                return
            }
            // Released: a read refused earlier may still count as asked, do not wait for it.
            if (calibrate && cal != null && (!watch.asking || _percent.value == 0)) {
                calibrate = false
                cal.value = BrakeProtocol.CAL_START
                cal.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                log("brake sensor: calibrate")
                val sent = if (gatt.writeCharacteristic(cal)) await<Event.Written>(events, WRITE_MS) else Event.Written(false)
                if (sent == null) {
                    log("brake sensor: no answer to the calibration")
                    return
                }
                watch.heard(now())
                if (!sent.ok) _calibration.value = BrakeCalibration(BrakeCalibration.State.NO_ANSWER, at = now())
            }
            when (watch.step(now(), _percent.value > 0)) {
                BrakeWatch.Step.WAIT -> Unit
                // A refused read counts as asked: without an answer the sensor is given up as well.
                BrakeWatch.Step.ASK -> {
                    gatt.readCharacteristic(buttons)
                    watch.asked(now())
                }
                BrakeWatch.Step.LOST -> {
                    log("brake sensor: no answer while braking, brake released")
                    return
                }
            }
        }
    }

    private fun takeCalibration(message: ByteArray) {
        val c = BrakeCalibration.parse(message, now()) ?: return
        if (c.state != _calibration.value?.state) log("brake sensor: calibration ${c.state.name.lowercase()} (${c.level} % of before)")
        _calibration.value = c
    }

    private fun take(message: ByteArray) {
        val p = BrakeProtocol.percent(message) ?: return
        val before = _percent.value
        _percent.value = p
        if (p > 0 && before == 0) {
            brakeSince = now()
            brakePeak = 0
            log("brake: on ($p %)")
        }
        brakePeak = maxOf(brakePeak, p)
        if (p == 0 && before > 0) logBrakeEnd("released")
    }

    /** For tests on the bike: how long and how hard, without a line per value. */
    private fun logBrakeEnd(why: String) = log("brake: $why after ${now() - brakeSince} ms, peak $brakePeak %")

    companion object {
        fun mayScan(ctx: Context) =
            ctx.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED

        private var nextScanAt = 0L

        /** Android blocks an app that starts more than 5 scans in 30 s; counts for the Karoo's sensor list too. */
        suspend fun awaitScanSlot() {
            while (true) {
                // Taken only when it is due: a cancelled wait costs nothing.
                val wait = synchronized(this) {
                    val now = SystemClock.elapsedRealtime()
                    val left = nextScanAt - now
                    if (left <= 0) nextScanAt = now + SCAN_EVERY_MS
                    left
                }
                if (wait <= 0) return
                delay(wait)
            }
        }

        private const val CONNECT_MS = 10_000L
        private const val STEP_MS = 5_000L
        private const val WRITE_MS = 1_500L
        private const val SCAN_MS = 12_000L
        private const val SCAN_EVERY_MS = 8_000L
        private const val PAUSE_MS = 1_000L
        private const val SLOW_PAUSE_MS = 20_000L
        private const val IDLE_PAUSE_MS = 90_000L
        private const val MAX_INCOMPLETE = 3
        private const val EAGER_MS = 180_000L
    }
}
