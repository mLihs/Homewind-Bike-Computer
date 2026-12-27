// Written from the OpenBikeControl specification (MIT) and Homewind captures; contains no third-party implementation code.
package io.homewind.karoo.shift

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.ParcelUuid
import android.os.SystemClock
import io.hammerhead.karooext.extension.DataTypeImpl
import io.hammerhead.karooext.internal.Emitter
import io.hammerhead.karooext.models.ConnectionStatus
import io.hammerhead.karooext.models.DataPoint
import io.hammerhead.karooext.models.DataType
import io.hammerhead.karooext.models.Device
import io.hammerhead.karooext.models.DeviceEvent
import io.hammerhead.karooext.models.ManufacturerInfo
import io.hammerhead.karooext.models.OnConnectionStatus
import io.hammerhead.karooext.models.OnDataPoint
import io.hammerhead.karooext.models.OnManufacturerInfo
import io.homewind.karoo.Prefs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

/** "Brake": strength in percent as a plain Karoo number field; the values come from the sensor added under Sensors. */
class BrakeField(extension: String) : DataTypeImpl(extension, TYPE_ID) {
    companion object {
        const val TYPE_ID = "homewind-brake"
    }
}

/**
 * The brake sensor in the Karoo's own sensor list: [scan] offers it while the Karoo searches,
 * [connect] runs while the Karoo wants it connected. The connection itself stays with [BrakeLink]
 * (one connection, also when the settings show it); here only its status and value are passed on.
 */
@SuppressLint("MissingPermission") // checked in scan()
class BrakeDevice(private val ctx: Context, private val extension: String, private val onPermissionMissing: () -> Unit) {
    /** Running searches and connections of the Karoo; it may go without cancelling them. */
    private val jobs = ConcurrentHashMap.newKeySet<Job>()

    /** Extension service destroyed. */
    fun cancelAll() = jobs.forEach { it.cancel() }

    private fun track(job: Job, onEnd: () -> Unit) {
        jobs += job
        job.invokeOnCompletion {
            jobs -= job
            onEnd()
        }
    }

    private fun device(address: String) =
        Device(extension, BrakeProtocol.uid(address), listOf(DataType.dataTypeId(extension, BrakeField.TYPE_ID)), BrakeProtocol.NAME)

    fun scan(emitter: Emitter<Device>) {
        val key = "scan:${System.identityHashCode(emitter)}"
        val job = ShiftRuntime.scope.launch {
            try {
                BrakeRuntime.hold(key, true)
                // Calls to the Karoo block until it answers: never on the shift thread, which also lets the brake go.
                withContext(Dispatchers.IO) { search(emitter) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ShiftLog.d("brake sensor: Karoo search ended: $e")
            }
        }
        track(job) { BrakeRuntime.hold(key, false) }
        emitter.setCancellable { job.cancel() }
    }

    private suspend fun search(emitter: Emitter<Device>) {
        // Connected already: it may not advertise then.
        BrakeRuntime.connectedTo?.let { emitter.onNext(device(it)) }
        if (!BrakeLink.mayScan(ctx)) {
            ShiftLog.d("brake sensor: Karoo search needs the permission, allow it in the Homewind settings")
            onPermissionMissing()
            return
        }
        val adapter = ctx.getSystemService(BluetoothManager::class.java)?.adapter ?: return
        val seen = mutableSetOf<String>()
        // Again after a failed scan; ends when the Karoo closes its search.
        while (true) {
            while (!adapter.isEnabled) delay(500) // the Karoo turns it on for us
            BrakeLink.awaitScanSlot()
            adapter.bluetoothLeScanner?.let { scanOnce(it, seen, emitter) }
            delay(1_000)
        }
    }

    /** Returns only when Android ends the scan with an error. */
    private suspend fun scanOnce(scanner: BluetoothLeScanner, seen: MutableSet<String>, emitter: Emitter<Device>) {
        val found = Channel<String>(Channel.UNLIMITED)
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                // Other controllers offer the same service: only the sensor's own name is listed.
                if (result.scanRecord?.deviceName?.trim() == BrakeProtocol.NAME) found.trySend(result.device.address)
            }

            override fun onScanFailed(errorCode: Int) {
                ShiftLog.d("brake sensor: Karoo search failed ($errorCode)")
                found.close()
            }
        }
        try {
            try {
                scanner.startScan(
                    listOf(ScanFilter.Builder().setServiceUuid(ParcelUuid(BrakeProtocol.SERVICE)).build()),
                    ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(),
                    callback,
                )
            } catch (e: Exception) {
                ShiftLog.d("brake sensor: Karoo search failed: $e") // Bluetooth just went off: again later
                return
            }
            for (address in found) {
                if (!seen.add(address)) continue
                ShiftLog.d("brake sensor: offered in the Karoo's sensor list")
                emitter.onNext(device(address))
            }
        } finally {
            runCatching { scanner.stopScan(callback) }
        }
    }

    fun connect(uid: String, emitter: Emitter<DeviceEvent>) {
        val address = BrakeProtocol.address(uid)
        if (address == null) {
            ShiftLog.d("brake sensor: unknown device from the Karoo")
            emitter.onNext(OnConnectionStatus(ConnectionStatus.DISABLED))
            return
        }
        val key = "device:${System.identityHashCode(emitter)}"
        val job = ShiftRuntime.scope.launch {
            try {
                BrakeRuntime.demand(ctx, key, address)
                withContext(Dispatchers.IO) { report(uid, address, emitter) } // see scan()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ShiftLog.d("brake sensor: Karoo gone: $e")
            }
        }
        track(job) { BrakeRuntime.release(key) }
        emitter.setCancellable { job.cancel() }
    }

    /** Status on change; the value on change, and every second while it stays the same. */
    private suspend fun report(uid: String, address: String, emitter: Emitter<DeviceEvent>) {
        var shown: ConnectionStatus? = null
        var value = -1
        var valueAt = 0L
        while (true) {
            val status = when {
                !Prefs.brake(ctx).value -> ConnectionStatus.DISABLED
                BrakeRuntime.connectedTo == address -> ConnectionStatus.CONNECTED
                else -> ConnectionStatus.SEARCHING
            }
            if (status != shown) {
                ShiftLog.d("brake sensor: Karoo shows ${status.name.lowercase()}")
                emitter.onNext(OnConnectionStatus(status))
                if (status == ConnectionStatus.CONNECTED) {
                    emitter.onNext(OnManufacturerInfo(ManufacturerInfo("Homewind", null, BrakeProtocol.MODEL)))
                }
                shown = status
                value = -1
            }
            if (status == ConnectionStatus.CONNECTED) {
                val p = BrakeRuntime.percent.value
                val now = SystemClock.elapsedRealtime()
                if (p != value || now - valueAt >= 1_000) {
                    emitter.onNext(
                        OnDataPoint(DataPoint(DataType.dataTypeId(extension, BrakeField.TYPE_ID), mapOf(DataType.Field.SINGLE to p.toDouble()), uid)),
                    )
                    value = p
                    valueAt = now
                }
            }
            delay(250)
        }
    }
}
