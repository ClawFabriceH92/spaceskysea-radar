package com.fabrice.spaceskysea.data.flight

import com.fabrice.spaceskysea.data.AirlineTable
import com.fabrice.spaceskysea.data.GeoUtils
import com.fabrice.spaceskysea.data.TrackedFlight
import com.fabrice.spaceskysea.data.opensky.OpenSkyRepository
import com.fabrice.spaceskysea.data.opensky.OpenSkyResult
import kotlinx.coroutines.delay

/** Résultat d'une recherche de vol : une cause par message affiché. */
sealed class FlightLookupResult {
    data class Found(val flight: TrackedFlight, val radiusKm: Double) : FlightLookupResult()

    /** Rien trouvé dans le rayon réellement balayé (pas forcément « numéro faux »). */
    data class NotFound(val radiusKm: Double) : FlightLookupResult()
    data object UnknownAirline : FlightLookupResult()
    data class QuotaExceeded(val retryAfterSec: Long?) : FlightLookupResult()
    data class Error(val message: String) : FlightLookupResult()
}

/**
 * Suivi d'un vol nommé (« Air France AF1234 »).
 * Résolution compagnie → callsign ICAO, puis recherche OpenSky par bounding
 * box élargie autour de la position donnée (défaut : Paris). Le rayon part du
 * réglage utilisateur et double à chaque tentative (rapport §2.3).
 * Utilise le repository partagé (même token OAuth, même quota).
 */
class FlightRepository(private val opensky: OpenSkyRepository) {

    suspend fun resolveFlight(
        company: String,
        number: String,
        centerLat: Double = 48.85,
        centerLon: Double = 2.35,
        radiusKm: Double = 50.0,
    ): FlightLookupResult {
        val callsign = AirlineTable.resolveCallsign("$company $number")
            ?: return FlightLookupResult.UnknownAirline

        // Le serveur ne rend que la zone demandée : on part du rayon configuré
        // et on double jusqu'à MAX_SEARCH_RADIUS_KM, au lieu des ±2/3/5/8°
        // fixes qui ignoraient le réglage et promettaient 800 km à tort.
        var radius = radiusKm.coerceIn(MIN_SEARCH_RADIUS_KM, MAX_SEARCH_RADIUS_KM)
        repeat(MAX_ATTEMPTS) {
            val bb = GeoUtils.boundingBox(centerLat, centerLon, radius)
            when (val result = opensky.fetchBoundingBox(bb.latMin, bb.lonMin, bb.latMax, bb.lonMax)) {
                is OpenSkyResult.Success -> {
                    val match = result.aircraft.firstOrNull { it.callsign == callsign }
                    if (match != null) {
                        return FlightLookupResult.Found(
                            flight = TrackedFlight(
                                callsign = match.callsign,
                                icao24 = match.icao24,
                                latitude = match.latitude,
                                longitude = match.longitude,
                                altitudeMeters = match.altitudeMeters,
                                velocityMs = match.velocityMs,
                                heading = match.heading,
                                // Même règle que les Jumelles/Carte (seuils 600 m, ±2 m/s)
                                status = com.fabrice.spaceskysea.data.flightStatusOf(match),
                                originAirport = null,
                                destinationAirport = null,
                                etaMinutes = null,
                            ),
                            radiusKm = radius,
                        )
                    }
                }
                is OpenSkyResult.QuotaExceeded -> return FlightLookupResult.QuotaExceeded(result.retryAfterSec)
                is OpenSkyResult.Error -> return FlightLookupResult.Error(result.message)
            }
            if (radius >= MAX_SEARCH_RADIUS_KM) return FlightLookupResult.NotFound(radius)
            radius = (radius * 2).coerceAtMost(MAX_SEARCH_RADIUS_KM)
            delay(500)
        }
        return FlightLookupResult.NotFound(radius)
    }

    companion object {
        private const val MIN_SEARCH_RADIUS_KM = 25.0
        private const val MAX_SEARCH_RADIUS_KM = 800.0
        private const val MAX_ATTEMPTS = 4
    }
}
