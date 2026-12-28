package io.homewind.karoo.light

import android.content.Context
import io.hammerhead.karooext.KarooSystemService
import io.hammerhead.karooext.models.DataType
import io.hammerhead.karooext.models.OnStreamState
import io.hammerhead.karooext.models.SavedDevices
import io.hammerhead.karooext.models.StreamState
import io.homewind.karoo.Prefs
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.transformLatest
import kotlin.math.roundToInt

/**
 * What the "Homewind apps" field needs from the Karoo in Homewind Karoo mode: the ride's speed in
 * 0.1 km/h (null = none now), the name of the trainer paired with the Karoo (null = none) and
 * whether the speed comes from it (not from GPS or another sensor).
 */
data class KarooRide(val speedKmh10: Int? = null, val trainer: String? = null, val trainerLive: Boolean = false) {
    private data class Speed(val kmh10: Int?, val source: String?)

    private data class Trainer(val id: String, val name: String)

    companion object {
        /** As in the fan logic: the Karoo may send nothing while the value does not change. */
        private const val STALE_MS = LightEngine.STREAM_STALE_MS

        private const val RETRY_MS = 2_000L

        /** Kept over a page change, so the new view starts with the values and not with "–". */
        private const val KEEP_MS = 10_000L

        private val scope = CoroutineScope(
            SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, e -> LightLog.d("karoo ride values failed: $e") },
        )
        @Volatile private var shared: StateFlow<KarooRide>? = null

        /** One reader for all views; reads from the Karoo only while a view is open, in Homewind Karoo mode. */
        fun flow(context: Context): StateFlow<KarooRide> = shared ?: synchronized(this) {
            shared ?: read(context.applicationContext)
                .stateIn(scope, SharingStarted.WhileSubscribed(KEEP_MS, 0), KarooRide())
                .also { shared = it }
        }

        @OptIn(ExperimentalCoroutinesApi::class)
        private fun read(context: Context): Flow<KarooRide> =
            combine(Prefs.lightMode(context), LightRuntime.karooConnected) { light, connected -> light && connected }
                .distinctUntilChanged()
                .flatMapLatest { on ->
                    val karoo = LightRuntime.service
                    if (!on || karoo == null) flowOf(KarooRide())
                    else combine(speed(karoo), trainer(karoo)) { v, t ->
                        KarooRide(v?.kmh10, t?.name, trainerLive = t != null && v?.kmh10 != null && fromTrainer(v.source, t.id))
                    }
                }

        /** The Karoo may name no source; then the speed counts as the trainer's. */
        fun fromTrainer(source: String?, trainerId: String): Boolean =
            source.isNullOrBlank() || source == trainerId || source.contains(trainerId) || trainerId.contains(source)

        @OptIn(ExperimentalCoroutinesApi::class)
        private fun speed(karoo: KarooSystemService): Flow<Speed?> = callbackFlow {
            val id = karoo.addConsumer<OnStreamState>(OnStreamState.StartStreaming(DataType.Type.SPEED)) { event ->
                val point = (event.state as? StreamState.Streaming)?.dataPoint
                trySend(point?.let { Speed(kmh10(it.values[DataType.Field.SPEED] ?: it.singleValue), it.sourceId) })
            }
            awaitClose { runCatching { karoo.removeConsumer(id) } }
        }.conflate().transformLatest { v ->
            emit(v)
            if (v != null) {
                delay(STALE_MS)
                emit(null)
            }
        }.onStart { emit(null) }.retryWhen { e, _ ->
            // The Karoo service went away in this moment: read again a little later.
            LightLog.d("karoo speed: $e")
            delay(RETRY_MS)
            true
        }

        /** The Karoo names no device type: an enabled sensor with power and speed is taken as the trainer. */
        private fun trainer(karoo: KarooSystemService): Flow<Trainer?> = callbackFlow {
            val id = karoo.addConsumer<SavedDevices> { event ->
                trySend(event.devices.firstOrNull { it.enabled && it.name.isNotBlank() && isTrainer(it.supportedDataTypes) }?.let { Trainer(it.id, it.name) })
            }
            awaitClose { runCatching { karoo.removeConsumer(id) } }
        }.conflate().onStart { emit(null) }.retryWhen { e, _ ->
            // The Karoo service went away in this moment: read again a little later.
            LightLog.d("karoo sensors: $e")
            delay(RETRY_MS)
            true
        }

        fun isTrainer(types: Collection<String>): Boolean =
            (DataType.Type.SPEED in types || DataType.Source.SPEED in types) &&
                (DataType.Type.POWER in types || DataType.Source.POWER in types)

        /** The Karoo gives metres per second. */
        fun kmh10(metresPerSecond: Double?): Int? =
            metresPerSecond?.takeIf { it.isFinite() && it >= 0 }?.let { (it * 36).roundToInt() }
    }
}
