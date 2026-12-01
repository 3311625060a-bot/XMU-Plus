package cn.edu.xmu.plus.data

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.CancellationSignal
import androidx.compose.runtime.Immutable
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Geographic coordinate converter matching TronClass H5 mobile web (`module 72238`).
 * Android LocationManager returns WGS-84 coordinates, whereas TronClass China campus
 * geofences evaluate GCJ-02 coordinates.
 */
object GeoCoordinateConverter {
    private const val KRASOVSKY_A = 6378137.0
    private const val KRASOVSKY_EE = 0.006693421622965943

    fun isOutsideChina(lat: Double, lng: Double): Boolean {
        return lng < 72.004 || lng > 137.8347 || lat < 0.8293 || lat > 55.8271
    }

    fun wgs84ToGcj02(lat: Double, lng: Double): Pair<Double, Double> {
        if (isOutsideChina(lat, lng)) return lat to lng

        val x = lng - 105.0
        val y = lat - 35.0
        val dLat = transformLat(x, y)
        val dLng = transformLng(x, y)

        val radLat = lat / 180.0 * PI
        val sinLat = sin(radLat)
        val magic = 1.0 - KRASOVSKY_EE * sinLat * sinLat
        val sqrtMagic = sqrt(magic)

        val deltaLat = (dLat * 180.0) / ((KRASOVSKY_A * (1.0 - KRASOVSKY_EE)) / (magic * sqrtMagic) * PI)
        val deltaLng = (dLng * 180.0) / (KRASOVSKY_A / sqrtMagic * cos(radLat) * PI)

        return (lat + deltaLat) to (lng + deltaLng)
    }

    private fun transformLat(x: Double, y: Double): Double {
        var ret = -100.0 + 2.0 * x + 3.0 * y + 0.2 * y * y + 0.1 * x * y + 0.2 * sqrt(abs(x))
        ret += (20.0 * sin(6.0 * x * PI) + 20.0 * sin(2.0 * x * PI)) * 2.0 / 3.0
        ret += (20.0 * sin(y * PI) + 40.0 * sin(y / 3.0 * PI)) * 2.0 / 3.0
        ret += (160.0 * sin(y / 12.0 * PI) + 320.0 * sin(y * PI / 30.0)) * 2.0 / 3.0
        return ret
    }

    private fun transformLng(x: Double, y: Double): Double {
        var ret = 300.0 + x + 2.0 * y + 0.1 * x * x + 0.1 * x * y + 0.1 * sqrt(abs(x))
        ret += (20.0 * sin(6.0 * x * PI) + 20.0 * sin(2.0 * x * PI)) * 2.0 / 3.0
        ret += (20.0 * sin(x * PI) + 40.0 * sin(x / 3.0 * PI)) * 2.0 / 3.0
        ret += (150.0 * sin(x / 12.0 * PI) + 300.0 * sin(x / 30.0 * PI)) * 2.0 / 3.0
        return ret
    }
}

@Immutable
data class RadarPosition(
    val latitude: Double,
    val longitude: Double,
    val accuracy: Double? = null,
    val altitude: Double? = null,
    val altitudeAccuracy: Double? = null,
    val heading: Double? = null,
    val speed: Double? = null,
    val provider: String = "",
)

sealed interface LocationFetchResult {
    data class Success(val position: RadarPosition) : LocationFetchResult
    data object PermissionDenied : LocationFetchResult
    data object LocationDisabled : LocationFetchResult
    data class Error(val message: String) : LocationFetchResult
}

object RadarLocationHelper {
    private const val FRESH_CACHE_MAX_AGE_MS = 15_000L
    private const val FALLBACK_CACHE_MAX_AGE_MS = 180_000L
    private const val ACCEPTABLE_IMMEDIATE_ACCURACY_M = 65f
    private const val ACCURATE_NETWORK_THRESHOLD_M = 50f
    private const val COARSE_NETWORK_GRACE_MS = 2_000L

    fun hasFineLocationPermission(context: Context): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ACCESS_FINE_LOCATION,
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun hasLocationPermission(context: Context): Boolean {
        return hasFineLocationPermission(context) ||
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.ACCESS_COARSE_LOCATION,
            ) == PackageManager.PERMISSION_GRANTED
    }

    @SuppressLint("MissingPermission")
    suspend fun fetchCurrentPosition(
        context: Context,
        timeoutMs: Long = 10_000L,
    ): LocationFetchResult {
        if (!hasLocationPermission(context)) {
            return LocationFetchResult.PermissionDenied
        }

        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            ?: return LocationFetchResult.LocationDisabled
        if (!LocationManagerCompat.isLocationEnabled(lm)) {
            return LocationFetchResult.LocationDisabled
        }

        val hasFine = hasFineLocationPermission(context)
        val providers = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                isProviderAvailableAndEnabled(lm, LocationManager.FUSED_PROVIDER)
            ) {
                add(LocationManager.FUSED_PROVIDER)
            }
            if (hasFine && isProviderAvailableAndEnabled(lm, LocationManager.GPS_PROVIDER)) {
                add(LocationManager.GPS_PROVIDER)
            }
            if (isProviderAvailableAndEnabled(lm, LocationManager.NETWORK_PROVIDER)) {
                add(LocationManager.NETWORK_PROVIDER)
            }
        }
        if (providers.isEmpty()) {
            return LocationFetchResult.LocationDisabled
        }

        val nowMs = System.currentTimeMillis()
        val cachedLocations = providers.mapNotNull { provider ->
            runCatching { lm.getLastKnownLocation(provider) }.getOrNull()
                ?.takeIf { isValidLocation(it) }
        }

        val freshCached = cachedLocations
            .filter { nowMs - it.time <= FRESH_CACHE_MAX_AGE_MS && (!it.hasAccuracy() || it.accuracy <= ACCEPTABLE_IMMEDIATE_ACCURACY_M) }
            .minByOrNull { if (it.hasAccuracy()) it.accuracy else Float.MAX_VALUE }
        if (freshCached != null) {
            return LocationFetchResult.Success(toRadarPosition(freshCached))
        }

        val activeFix = raceActiveLocation(
            context = context,
            lm = lm,
            providers = providers,
            timeoutMs = timeoutMs,
        )
        if (activeFix != null) {
            return LocationFetchResult.Success(toRadarPosition(activeFix))
        }

        val staleFallback = cachedLocations
            .filter { System.currentTimeMillis() - it.time <= FALLBACK_CACHE_MAX_AGE_MS }
            .minByOrNull { if (it.hasAccuracy()) it.accuracy else Float.MAX_VALUE }
        if (staleFallback != null) {
            return LocationFetchResult.Success(toRadarPosition(staleFallback))
        }

        return LocationFetchResult.Error("定位超时，请确认定位信号良好或移至窗边后重试")
    }

    private fun isProviderAvailableAndEnabled(lm: LocationManager, provider: String): Boolean {
        return runCatching {
            LocationManagerCompat.hasProvider(lm, provider) && lm.isProviderEnabled(provider)
        }.getOrDefault(false)
    }

    private fun isValidLocation(loc: Location): Boolean {
        return (loc.latitude != 0.0 || loc.longitude != 0.0) &&
            !loc.latitude.isNaN() &&
            !loc.longitude.isNaN()
    }

    @SuppressLint("MissingPermission")
    private suspend fun raceActiveLocation(
        context: Context,
        lm: LocationManager,
        providers: List<String>,
        timeoutMs: Long,
    ): Location? {
        val channel = Channel<Pair<String, Location?>>(capacity = Channel.UNLIMITED)
        val signals = providers.map { CancellationSignal() }
        val mainExecutor = ContextCompat.getMainExecutor(context)

        try {
            providers.forEachIndexed { idx, provider ->
                val sig = signals[idx]
                runCatching {
                    LocationManagerCompat.getCurrentLocation(
                        lm,
                        provider,
                        sig,
                        mainExecutor,
                    ) { location ->
                        channel.trySend(provider to location)
                    }
                }.onFailure {
                    channel.trySend(provider to null)
                }
            }

            return withTimeoutOrNull(timeoutMs) {
                var responses = 0
                var fallbackNetworkLoc: Location? = null
                var networkGraceDeadlineMs = Long.MAX_VALUE

                while (responses < providers.size) {
                    val event: Pair<String, Location?>? = if (fallbackNetworkLoc != null) {
                        val remainingGrace = networkGraceDeadlineMs - System.currentTimeMillis()
                        if (remainingGrace <= 0L) {
                            return@withTimeoutOrNull fallbackNetworkLoc
                        }
                        withTimeoutOrNull(remainingGrace) {
                            channel.receive()
                        } ?: return@withTimeoutOrNull fallbackNetworkLoc
                    } else {
                        channel.receive()
                    }

                    responses++
                    val (provider, loc) = event ?: continue
                    if (loc == null || !isValidLocation(loc)) {
                        continue
                    }

                    val isAccurateOrPrimary = provider != LocationManager.NETWORK_PROVIDER ||
                        !loc.hasAccuracy() ||
                        loc.accuracy <= ACCURATE_NETWORK_THRESHOLD_M
                    if (isAccurateOrPrimary) {
                        return@withTimeoutOrNull loc
                    }

                    if (fallbackNetworkLoc == null ||
                        (fallbackNetworkLoc.hasAccuracy() && loc.accuracy < fallbackNetworkLoc.accuracy)
                    ) {
                        fallbackNetworkLoc = loc
                    }
                    if (networkGraceDeadlineMs == Long.MAX_VALUE) {
                        networkGraceDeadlineMs = System.currentTimeMillis() + COARSE_NETWORK_GRACE_MS
                    }
                }
                fallbackNetworkLoc
            }
        } finally {
            signals.forEach { sig -> runCatching { sig.cancel() } }
            channel.close()
        }
    }

    private fun toRadarPosition(loc: Location): RadarPosition {
        val (gcjLat, gcjLng) = GeoCoordinateConverter.wgs84ToGcj02(loc.latitude, loc.longitude)
        val verticalAcc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && loc.hasVerticalAccuracy()) {
            loc.verticalAccuracyMeters.toDouble()
        } else {
            null
        }
        return RadarPosition(
            latitude = gcjLat,
            longitude = gcjLng,
            accuracy = if (loc.hasAccuracy()) loc.accuracy.toDouble() else null,
            altitude = if (loc.hasAltitude()) loc.altitude else null,
            altitudeAccuracy = verticalAcc,
            heading = if (loc.hasBearing()) loc.bearing.toDouble() else null,
            speed = if (loc.hasSpeed()) loc.speed.toDouble() else null,
            provider = loc.provider.orEmpty(),
        )
    }
}
