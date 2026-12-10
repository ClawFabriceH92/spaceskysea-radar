package com.fabrice.spaceskysea.data.opensky

import android.content.Context
import com.fabrice.spaceskysea.data.Aircraft
import com.fabrice.spaceskysea.data.GeoUtils
import com.fabrice.spaceskysea.data.SettingsStore
import com.fabrice.spaceskysea.data.UserPosition
import com.fabrice.spaceskysea.data.location.LocationRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Source UNIQUE du trafic aérien pour toute l'application.
 *
 * Avant, la Carte et les Jumelles interrogeaient chacune OpenSky de leur
 * côté : deux fois plus de requêtes, quota anonyme (400/jour) épuisé en
 * ~1 h 30. Ce singleton fait UNE requête par cycle et partage :
 * - la liste d'avions ([state]),
 * - la position GPS ([userPosition]),
 * - le repository (token OAuth + cooldown itinéraires communs).
 *
 * Gestion du quota :
 * - 429 → attend le délai exact demandé par le serveur
 *   (X-Rate-Limit-Retry-After-Seconds), exposé via [FeedState.blockedUntilMs]
 * - cadence dérivée de x-rate-limit-remaining : le quota du jour est réparti
 *   sur 24 h et l'intervalle ne descend jamais sous la préférence utilisateur
 */
class AircraftFeed private constructor(context: Context) {

    private val settings = SettingsStore(context)
    val repository = OpenSkyRepository(settings)
    val routes = com.fabrice.spaceskysea.data.routes.RouteProvider(repository)
    private val location = LocationRepository(context)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    data class FeedState(
        val aircraft: List<Aircraft> = emptyList(),
        val lastUpdateMs: Long = 0L,
        val loading: Boolean = false,
        val rateLimitRemaining: Int? = null,
        val blockedUntilMs: Long = 0L,   // 0 = pas bloqué par un 429
        val authFailed: Boolean = false, // credentials présents mais token refusé
    )

    private val _state = MutableStateFlow(FeedState())
    val state: StateFlow<FeedState> = _state.asStateFlow()

    // Base d'extrapolation : dernière liste reçue d'OpenSky + son horodatage.
    // Le dead reckoning est fait ICI, une seule fois, pour que la Carte et les
    // Jumelles voient le même avion à la même position (rapport §2.14).
    @Volatile
    private var baseAircraft: List<Aircraft> = emptyList()

    @Volatile
    private var baseTimeMs = 0L

    /**
     * Cache partagé des itinéraires (icao24 → départ/arrivée) : rempli par le
     * balayage de fond des Jumelles et par les fiches de la Carte — chaque
     * avion n'est interrogé qu'une fois pour toute l'app.
     */
    val routesCache = java.util.concurrent.ConcurrentHashMap<String, Pair<String, String>>()

    private val _userPosition = MutableStateFlow(
        UserPosition(48.85, 2.35, 0f, 0f, 0f, hasFix = false)
    )
    val userPosition: StateFlow<UserPosition> = _userPosition.asStateFlow()

    private val onLocation: (UserPosition) -> Unit = { _userPosition.value = it }

    init {
        location.start(onLocation)
        scope.launch {
            while (isActive) {
                // La permission a pu être accordée après le démarrage
                location.start(onLocation)
                // Une exception imprévue (réseau, parsing, préférence corrompue)
                // ne doit pas tuer la boucle : sinon le radar reste figé pour
                // de bon jusqu'au prochain lancement de l'application.
                val waitMs = try {
                    refreshOnce()
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    _state.value = _state.value.copy(loading = false)
                    settings.refreshMs
                }
                delay(waitMs.coerceAtLeast(MIN_INTERVAL_MS))
            }
        }
        // Avance chaque avion à 1 Hz entre deux réponses OpenSky (dead reckoning)
        scope.launch {
            while (isActive) {
                delay(EXTRAPOLATION_TICK_MS)
                publierExtrapolation()
            }
        }
    }

    /** À appeler quand la permission localisation vient d'être accordée. */
    fun retryLocationStart() {
        location.start(onLocation)
    }

    /** Un cycle de rafraîchissement ; renvoie le délai avant le prochain. */
    private suspend fun refreshOnce(): Long {
        val pos = _userPosition.value
        _state.value = _state.value.copy(loading = true)
        val result = repository.fetchAircrafts(
            pos.latitude, pos.longitude, settings.aircraftRadiusKm.toDouble()
        )
        val now = System.currentTimeMillis()
        val authFailed = repository.lastAuthState == OpenSkyAuthState.FAILED
        return when (result) {
            is OpenSkyResult.Success -> {
                // La bbox OpenSky est un rectangle : un avion à 50 km au
                // nord-est est en réalité à 70 km. Elle reste le sur-ensemble
                // de la requête, mais l'UI n'annonce qu'un cercle (rapport §2.2).
                val rayonKm = settings.aircraftRadiusKm.toDouble()
                val dansLeRayon = result.aircraft.filter { ac ->
                    val lat = ac.latitude
                    val lon = ac.longitude
                    lat == null || lon == null ||
                        GeoUtils.distanceKm(pos.latitude, pos.longitude, lat, lon) <= rayonKm
                }
                _state.value = FeedState(
                    aircraft = dansLeRayon,
                    lastUpdateMs = now,
                    loading = false,
                    rateLimitRemaining = repository.lastRateLimitRemaining,
                    blockedUntilMs = 0L,
                    authFailed = authFailed,
                )
                baseAircraft = dansLeRayon
                baseTimeMs = now
                stretchedInterval()
            }
            is OpenSkyResult.QuotaExceeded -> {
                val waitMs = ((result.retryAfterSec ?: 60L) * 1000)
                    .coerceIn(30_000L, 24 * 3600_000L)
                _state.value = _state.value.copy(
                    loading = false,
                    rateLimitRemaining = repository.lastRateLimitRemaining,
                    blockedUntilMs = now + waitMs,
                    authFailed = authFailed,
                )
                waitMs
            }
            is OpenSkyResult.Error -> {
                _state.value = _state.value.copy(
                    loading = false,
                    rateLimitRemaining = repository.lastRateLimitRemaining,
                    authFailed = authFailed,
                )
                settings.refreshMs
            }
        }
    }

    /** Avance chaque avion en vol selon (vitesse, cap) depuis le dernier lot. */
    private fun publierExtrapolation() {
        val base = baseAircraft
        if (base.isEmpty() || baseTimeMs == 0L) return
        val dt = ((System.currentTimeMillis() - baseTimeMs) / 1000.0)
            .coerceIn(0.0, 120.0) // données trop vieilles : on fige
        if (dt <= 0.5) return
        val moved = base.map { ac ->
            val velocity = ac.velocityMs
            val heading = ac.heading
            val lat = ac.latitude
            val lon = ac.longitude
            if (ac.onGround || velocity == null || velocity < 1f || heading == null ||
                lat == null || lon == null
            ) {
                ac
            } else {
                val (newLat, newLon) = GeoUtils.offsetPosition(
                    lat, lon, heading.toDouble(), velocity * dt
                )
                ac.copy(latitude = newLat, longitude = newLon)
            }
        }
        _state.value = _state.value.copy(aircraft = moved)
    }

    /**
     * Cadence dérivée du quota restant : l'API renvoie x-rate-limit-remaining,
     * on le lisse sur la fenêtre journalière (400 req/jour anonyme → ~216 s).
     */
    private fun stretchedInterval(): Long {
        val remaining = repository.lastRateLimitRemaining ?: return settings.refreshMs
        if (remaining <= 0) return MAX_INTERVAL_MS
        val budgetMs = QUOTA_WINDOW_MS / remaining
        return budgetMs.coerceIn(settings.refreshMs, MAX_INTERVAL_MS)
    }

    companion object {
        /** Plancher absolu entre deux requêtes, quoi que dise la préférence. */
        private const val MIN_INTERVAL_MS = 5_000L

        /** Plafond quand le quota est presque épuisé. */
        private const val MAX_INTERVAL_MS = 15 * 60_000L

        /** Fenêtre du quota OpenSky : 86 400 000 ms / requêtes restantes. */
        private const val QUOTA_WINDOW_MS = 86_400_000L

        /** Cadence du dead reckoning affiché par la Carte et les Jumelles. */
        private const val EXTRAPOLATION_TICK_MS = 1_000L

        @Volatile
        private var instance: AircraftFeed? = null

        fun get(context: Context): AircraftFeed =
            instance ?: synchronized(this) {
                instance ?: AircraftFeed(context.applicationContext).also { instance = it }
            }
    }
}
