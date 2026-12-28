package io.homewind.karoo.light

import android.content.Context
import io.hammerhead.karooext.KarooSystemService
import io.hammerhead.karooext.models.DataType
import io.hammerhead.karooext.models.OnStreamState
import io.hammerhead.karooext.models.SavedDevices
import io.hammerhead.karooext.models.StreamState
import io.homewind.karoo.Prefs
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.onStart
import kotlin.math.roundToInt

/**
 * What the "Homewind apps" field needs from the Karoo in Homewind Karoo mode: the ride's speed in
 * 0.1 km/h (null = none now) and the name of the trainer paired with the Karoo (null = none).
 */
data class KarooRide(val speedKmh10: Int? = null, val trainer: String? = null) {
    companion object {
        /** Reads from the Karoo only while collected and in Homewind Karoo mode. */
        @OptIn(ExperimentalCoroutinesApi::class)
        fun flow(context: Context): Flow<KarooRide> =
            combine(Prefs.lightMode(context), LightRuntime.karooConnected) { light, connected -> light && connected }
                .distinctUntilChanged()
                .flatMapLatest { on ->
                    val karoo = LightRuntime.service
                    if (!on || karoo == null) flowOf(KarooRide()) else combine(speed(karoo), trainer(karoo)) { v, t -> KarooRide(v, t) }
                }
                .distinctUntilChanged()

        private fun speed(karoo: KarooSystemService): Flow<Int?> = callbackFlow {
            val id = karoo.addConsumer<OnStreamState>(OnStreamState.StartStreaming(DataType.Type.SPEED)) { event ->
                val point = (event.state as? StreamState.Streaming)?.dataPoint
                trySend(kmh10(point?.let { it.values[DataType.Field.SPEED] ?: it.singleValue }))
            }
            awaitClose { runCatching { karoo.removeConsumer(id) } }
        }.conflate().onStart { emit(null) }

        /** The Karoo names no device type: an enabled sensor with power and speed is taken as the trainer. */
        private fun trainer(karoo: KarooSystemService): Flow<String?> = callbackFlow {
            val id = karoo.addConsumer<SavedDevices> { event ->
                trySend(event.devices.firstOrNull { it.enabled && isTrainer(it.supportedDataTypes) }?.name?.ifBlank { null })
            }
            awaitClose { runCatching { karoo.removeConsumer(id) } }
        }.conflate().onStart { emit(null) }

        fun isTrainer(types: Collection<String>): Boolean =
            (DataType.Type.SPEED in types || DataType.Source.SPEED in types) &&
                (DataType.Type.POWER in types || DataType.Source.POWER in types)

        /** The Karoo gives metres per second. */
        fun kmh10(metresPerSecond: Double?): Int? =
            metresPerSecond?.takeIf { it.isFinite() && it >= 0 }?.let { (it * 36).roundToInt() }
    }
}
