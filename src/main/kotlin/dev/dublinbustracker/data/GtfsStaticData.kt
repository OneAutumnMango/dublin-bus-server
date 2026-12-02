package dev.dublinbustracker.data

import dev.dublinbustracker.core.LatLon
import dev.dublinbustracker.core.Polyline
import dev.dublinbustracker.core.Route
import dev.dublinbustracker.core.Stop
import dev.dublinbustracker.core.Trip
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromStream
import java.io.InputStream
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap

@Serializable
private data class StopDto(val id: String, val code: String, val name: String, val lat: Double, val lon: Double)

@Serializable
private data class RouteDto(
    val id: String,
    val shortName: String,
    val longName: String = "",
    val agencyId: String = "",
    val type: Int = 3,
)

@Serializable
private data class TripDto(
    val routeId: String,
    val headsign: String = "",
    val directionId: String = "0",
    val shapeId: String = "",
    val serviceId: String = "",
)

/** Weekly pattern plus per-date exceptions, straight from GTFS calendar(_dates).txt. */
@Serializable
private data class ServiceDto(
    val weekdays: String = "0000000",
    val start: String = "",
    val end: String = "",
    val added: Set<String> = emptySet(),
    val removed: Set<String> = emptySet(),
)

@Serializable
private data class BundleDto(
    val version: Int = 1,
    val stops: List<StopDto> = emptyList(),
    val routes: List<RouteDto> = emptyList(),
    val trips: Map<String, TripDto> = emptyMap(),
    val shapes: Map<String, String> = emptyMap(),
    val routePatterns: Map<String, Map<String, List<String>>> = emptyMap(),
    val stopRoutes: Map<String, List<String>> = emptyMap(),
    val services: Map<String, ServiceDto> = emptyMap(),
    @Serializable(with = StopScheduleSerializer::class) val stopSchedule: Map<String, StopCalls> = emptyMap(),
)

/** Millions of scheduled calls share a few hundred thousand trip ids; one String per id, not one per call. */
internal object InternedString : KSerializer<String> {
    override val descriptor = PrimitiveSerialDescriptor("InternedString", PrimitiveKind.STRING)
    override fun serialize(encoder: Encoder, value: String) = encoder.encodeString(value)
    override fun deserialize(decoder: Decoder): String = decoder.decodeString().intern()
}

/**
 * A trip's scheduled time at a stop. GTFS allows seconds-since-midnight past 24h for a trip
 * that runs into the next calendar day but is still counted under the previous service day.
 */
@Serializable
data class ScheduledCall(
    // Short field names: this is by far the highest-cardinality part of the bundle.
    @SerialName("t") @Serializable(with = InternedString::class) val tripId: String,
    @SerialName("s") val arrivalSecondsSinceMidnight: Int,
)

/**
 * One stop's scheduled calls, held as two parallel arrays (~8 bytes a call) rather than one object
 * per call: there are millions of them. [ScheduledCall]s are made on read, so callers see a plain list.
 */
class StopCalls(private val tripIds: Array<String>, private val seconds: IntArray) : AbstractList<ScheduledCall>(), RandomAccess {
    override val size: Int get() = seconds.size
    override fun get(index: Int) = ScheduledCall(tripIds[index], seconds[index])

    // The bundle sorts calls by time; checked once rather than trusted, so a hand-made bundle just scans.
    private val sorted = (1 until seconds.size).none { seconds[it] < seconds[it - 1] }

    /** The calls with [fromSeconds] <= time <= [toSeconds]: a binary search when sorted, so a request pays for its window, not the whole day. */
    fun between(fromSeconds: Long, toSeconds: Long): List<ScheduledCall> {
        if (!sorted) return filter { it.arrivalSecondsSinceMidnight in fromSeconds..toSeconds }
        val lo = firstAtLeast(fromSeconds)
        val hi = firstAtLeast(toSeconds + 1)
        return if (lo >= hi) emptyList() else subList(lo, hi)
    }

    private fun firstAtLeast(target: Long): Int {
        var lo = 0
        var hi = seconds.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (seconds[mid] < target) lo = mid + 1 else hi = mid
        }
        return lo
    }

    /** Positions of each trip's calls, for [GtfsStaticData.scheduledCallsForTripAtStop]. */
    internal fun positionsByTrip(): Map<String, IntArray> =
        indices.groupBy { tripIds[it] }.mapValues { it.value.toIntArray() }
}

/** Decodes each stop's list and compacts it straight away, so only one stop's objects exist at a time. */
internal object StopCallsSerializer : KSerializer<StopCalls> {
    private val list = ListSerializer(ScheduledCall.serializer())
    override val descriptor = list.descriptor
    override fun serialize(encoder: Encoder, value: StopCalls) = list.serialize(encoder, value)
    override fun deserialize(decoder: Decoder): StopCalls {
        val calls = list.deserialize(decoder)
        return StopCalls(Array(calls.size) { calls[it].tripId }, IntArray(calls.size) { calls[it].arrivalSecondsSinceMidnight })
    }
}

internal object StopScheduleSerializer : KSerializer<Map<String, StopCalls>> by MapSerializer(String.serializer(), StopCallsSerializer)

private val GTFS_DATE_FORMAT: DateTimeFormatter = DateTimeFormatter.BASIC_ISO_DATE

/**
 * In-memory index over the filtered static GTFS bundle. Built once at startup and never
 * mutated, so request-path lookups are cheap.
 */
class GtfsStaticData private constructor(
    private val stops: List<Stop>,
    private val routes: List<Route>,
    private val trips: Map<String, Trip>,
    private val shapes: Map<String, String>,
    private val routePatterns: Map<String, Map<String, List<String>>>,
    private val stopRoutes: Map<String, List<String>>,
    private val services: Map<String, ServiceDto>,
    private val stopSchedule: Map<String, StopCalls>,
) {
    private val stopsById: Map<String, Stop> = stops.associateBy { it.id }
    private val stopsByCode: Map<String, Stop> = stops.associateBy { it.code }
    private val routesById: Map<String, Route> = routes.associateBy { it.id }
    private val routesByShortNameIndex: Map<String, List<Route>> = routes.groupBy { it.shortName.lowercase() }
    private val shapeIdsByRoute: Map<String, List<Trip>> = trips.values
        .filter { it.shapeId.isNotEmpty() }
        .groupBy { it.routeId }
    private val decodedShapes = HashMap<String, List<LatLon>>()
    private val callsByTripAtStop = ConcurrentHashMap<String, Map<String, IntArray>>()

    fun allStops(): List<Stop> = stops

    fun allRoutes(): List<Route> = routes

    fun stopById(stopId: String): Stop? = stopsById[stopId]

    /** Stop numbers printed at the roadside are the GTFS stop_code, so accept either form. */
    fun stopByIdOrCode(idOrCode: String): Stop? = stopsById[idOrCode] ?: stopsByCode[idOrCode]

    /** A bus number like "15" can map to several route variants, so this returns all of them. */
    fun routesByShortName(shortName: String): List<Route> = routesByShortNameIndex[shortName.lowercase()].orEmpty()

    fun resolveRoutes(idOrShortName: String): List<Route> =
        routesById[idOrShortName]?.let { listOf(it) } ?: routesByShortName(idOrShortName)

    fun trip(tripId: String): Trip? = trips[tripId]

    fun routeShortName(routeId: String): String = routesById[routeId]?.shortName ?: routeId

    fun routeMode(routeId: String): String? = routesById[routeId]?.mode

    fun routesServingStop(stopId: String): List<String> = stopRoutes[stopId].orEmpty()

    /** Ordered stop ids for a route, keyed by direction id. */
    fun patternsForRoute(routeId: String): Map<String, List<String>> = routePatterns[routeId].orEmpty()

    fun encodedShape(shapeId: String): String? = shapes[shapeId]

    fun shapePoints(shapeId: String): List<LatLon> {
        val encoded = shapes[shapeId] ?: return emptyList()
        return synchronized(decodedShapes) { decodedShapes.getOrPut(shapeId) { Polyline.decode(encoded) } }
    }

    /** The most detailed shape belonging to a route, optionally restricted to one direction. */
    fun shapeIdForRoute(routeId: String, directionId: String? = null): String? =
        shapeIdsByRoute[routeId]
            ?.asSequence()
            ?.filter { directionId == null || it.directionId == directionId }
            ?.maxByOrNull { shapes[it.shapeId]?.length ?: 0 }
            ?.shapeId

    /** A trip's scheduled calls at this stop, sorted by time, for the "not live yet" fallback. */
    fun scheduledCallsForStop(stopId: String): List<ScheduledCall> = stopSchedule[stopId] ?: emptyList()

    /** A stop's scheduled calls whose time of day is within [fromSeconds]..[toSeconds] (inclusive), still sorted by time. */
    fun scheduledCallsBetween(stopId: String, fromSeconds: Long, toSeconds: Long): List<ScheduledCall> =
        stopSchedule[stopId]?.between(fromSeconds, toSeconds) ?: emptyList()

    /** The same calls, grouped by trip id; built per stop on first use so a trip's lookup isn't a scan of the whole stop. */
    fun scheduledCallsForTripAtStop(stopId: String, tripId: String): List<ScheduledCall> {
        val calls = stopSchedule[stopId] ?: return emptyList()
        val positions = callsByTripAtStop.getOrPut(stopId) { calls.positionsByTrip() }[tripId] ?: return emptyList()
        return positions.map { calls[it] }
    }

    /**
     * Whether [serviceId]'s calendar runs on [date]: a per-date exception in calendar_dates.txt
     * always wins, otherwise it's the weekly pattern from calendar.txt within its date range.
     */
    fun isServiceActive(serviceId: String, date: LocalDate): Boolean {
        val service = services[serviceId] ?: return false
        val dateKey = GTFS_DATE_FORMAT.format(date)
        if (dateKey in service.removed) return false
        if (dateKey in service.added) return true
        if (service.start.isNotEmpty() && dateKey < service.start) return false
        if (service.end.isNotEmpty() && dateKey > service.end) return false
        val mondayIndexed = date.dayOfWeek.value - 1
        return service.weekdays.getOrNull(mondayIndexed) == '1'
    }

    fun stats(): Map<String, Int> = mapOf(
        "stops" to stops.size,
        "routes" to routes.size,
        "trips" to trips.size,
        "shapes" to shapes.size,
        "routePatterns" to routePatterns.size,
        "services" to services.size,
        "scheduledCalls" to stopSchedule.values.sumOf { it.size },
    )

    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        fun parse(jsonText: String): GtfsStaticData = build(json.decodeFromString<BundleDto>(jsonText))

        /** Streams the bundle instead of holding the whole (hundreds of MB) text in memory first. */
        @OptIn(ExperimentalSerializationApi::class)
        fun parse(stream: InputStream): GtfsStaticData = build(json.decodeFromStream<BundleDto>(stream))

        private fun build(dto: BundleDto): GtfsStaticData {
            return GtfsStaticData(
                stops = dto.stops.map { Stop(it.id, it.code, it.name, it.lat, it.lon) },
                routes = dto.routes.map { Route(it.id, it.shortName, it.longName, it.agencyId, it.type) },
                trips = dto.trips.mapValues { (id, t) ->
                    Trip(id, t.routeId, t.headsign, t.directionId, t.shapeId, t.serviceId)
                },
                shapes = dto.shapes,
                routePatterns = dto.routePatterns,
                stopRoutes = dto.stopRoutes,
                services = dto.services,
                stopSchedule = dto.stopSchedule,
            )
        }
    }
}
