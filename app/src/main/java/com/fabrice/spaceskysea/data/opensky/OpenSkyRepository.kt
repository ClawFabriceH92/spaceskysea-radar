package com.fabrice.spaceskysea.data.opensky

import com.fabrice.spaceskysea.data.Aircraft
import com.fabrice.spaceskysea.data.AirportTable
import com.fabrice.spaceskysea.data.GeoUtils
import com.fabrice.spaceskysea.data.SettingsStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.TimeUnit

sealed class OpenSkyResult {
    data class Success(val aircraft: List<Aircraft>) : OpenSkyResult()

    /** 429 — [retryAfterSec] vient du header X-Rate-Limit-Retry-After-Seconds. */
    data class QuotaExceeded(val retryAfterSec: Long?) : OpenSkyResult()
    data class Error(val message: String) : OpenSkyResult()
}

/** Mode d'authentification de la DERNIÈRE requête réellement envoyée. */
enum class OpenSkyAuthState {
    ANONYMOUS,       // pas de credentials configurés
    AUTHENTICATED,   // Bearer attaché
    FAILED,          // credentials configurés mais token refusé → requête anonyme !
}

/**
 * Repository OpenSky Network (REST).
 * - anonyme par défaut, OAuth2 Bearer si les credentials sont configurés
 * - HTTP 429 → QuotaExceeded (pop-up + repli)
 */
class OpenSkyRepository(private val settings: SettingsStore) {

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    private val json = Json { ignoreUnknownKeys = true }

    // Token OAuth2 en cache (Keycloak OpenSky)
    private var cachedToken: String? = null
    private var tokenExpiresAtMs: Long = 0L

    // Cooldown global sur l'API itinéraire (flights/aircraft) après un 429,
    // calé sur le header X-Rate-Limit-Retry-After-Seconds du serveur
    @Volatile
    private var flightRouteCooldownUntilMs: Long = 0L

    /** Instant jusqu'auquel l'API itinéraire est bloquée (0 = disponible). */
    val routeCooldownUntilMs: Long
        get() = flightRouteCooldownUntilMs

    // Nombre de requêtes restantes (header x-rate-limit-remaining OpenSky)
    @Volatile
    var lastRateLimitRemaining: Int? = null

    /** État d'authentification de la dernière requête (affiché dans l'UI). */
    @Volatile
    var lastAuthState: OpenSkyAuthState = OpenSkyAuthState.ANONYMOUS
        private set

    /** Header Authorization : Bearer si credentials OAuth2 configurés. */
    private fun authHeader(): String? {
        if (!settings.hasOpenSkyCredentials) return null
        val token = getToken() ?: return null
        return "Bearer $token"
    }

    /**
     * Purge le token en cache. À appeler dès que clientId/clientSecret
     * changent, sinon le test de connexion valide le token de l'ancien compte
     * et les requêtes continuent avec lui jusqu'à expiration (rapport §3.6).
     */
    @Synchronized
    fun invalidateToken() {
        cachedToken = null
        tokenExpiresAtMs = 0L
    }

    /** Obtient (ou rafraîchit) le token OAuth2 via Keycloak OpenSky. */
    @Synchronized
    private fun getToken(force: Boolean = false): String? {
        val now = System.currentTimeMillis()
        if (!force && !cachedToken.isNullOrBlank() && now < tokenExpiresAtMs - 60_000) return cachedToken
        return try {
            val form = FormBody.Builder()
                .add("grant_type", "client_credentials")
                .add("client_id", settings.openskyClientId)
                .add("client_secret", settings.openskyClientSecret)
                .build()
            val req = Request.Builder()
                .url("https://auth.opensky-network.org/auth/realms/opensky-network/protocol/openid-connect/token")
                .post(form)
                .build()
            client.newCall(req).execute().use { resp ->
                if (resp.code != 200) return null
                val body = resp.body?.string() ?: return null
                val obj = json.parseToJsonElement(body).jsonObject
                val token = obj["access_token"]?.jsonPrimitive?.contentOrNull ?: return null
                cachedToken = token
                tokenExpiresAtMs = now + (obj["expires_in"]?.jsonPrimitive?.longOrNull ?: 86400L) * 1000
                token
            }
        } catch (_: Exception) {
            null
        }
    }

    suspend fun fetchAircrafts(lat: Double, lon: Double, radiusKm: Double): OpenSkyResult {
        val bb = GeoUtils.boundingBox(lat, lon, radiusKm)
        return fetchBoundingBox(bb.latMin, bb.lonMin, bb.latMax, bb.lonMax)
    }

    /** Exécute une requête avec Bearer ; en cas de 401 (token expiré), refetch le token et retente une fois. */
    private suspend fun executeAuth(builder: Request.Builder): okhttp3.Response {
        val header = authHeader()
        // Sans ce suivi, un token refusé retombe SILENCIEUSEMENT en anonyme
        // (quota 400/jour) et l'utilisateur croit sa clé active.
        lastAuthState = when {
            header != null -> OpenSkyAuthState.AUTHENTICATED
            settings.hasOpenSkyCredentials -> OpenSkyAuthState.FAILED
            else -> OpenSkyAuthState.ANONYMOUS
        }
        header?.let { builder.header("Authorization", it) }
        var resp = client.newCall(builder.build()).execute()
        if (resp.code == 401 && settings.hasOpenSkyCredentials) {
            resp.close()
            cachedToken = null // token expiré/invalidé → force le refetch
            val retryAuth = authHeader()
            if (retryAuth != null) {
                builder.header("Authorization", retryAuth)
                resp = client.newCall(builder.build()).execute()
            }
            if (resp.code == 401 || resp.code == 403 || retryAuth == null) {
                lastAuthState = OpenSkyAuthState.FAILED
            }
        }
        return resp
    }

    /** Requête OpenSky sur une bounding box explicite (utilisé aussi par le suivi de vol). */
    suspend fun fetchBoundingBox(
        latMin: Double, lonMin: Double, latMax: Double, lonMax: Double
    ): OpenSkyResult = withContext(Dispatchers.IO) {
        val url = "https://opensky-network.org/api/states/all" +
            "?lamin=$latMin&lomin=$lonMin&lamax=$latMax&lomax=$lonMax"
        val builder = Request.Builder().url(url).header("User-Agent", "SpaceSkySeaRadar/1.0")
        // executeAuth() fait un appel réseau bloquant : hors ligne (mode avion,
        // DNS mort, TLS refusé) il lève une IOException. Elle doit être
        // rattrapée ICI, sinon elle remonte dans la coroutine du feed et ferme
        // l'application au premier décrochage réseau.
        try {
            val response = executeAuth(builder)
            response.header("x-rate-limit-remaining")?.toIntOrNull()?.let { lastRateLimitRemaining = it }
            try {
                when (response.code) {
                    200 -> {
                        val body = response.body?.string() ?: return@withContext OpenSkyResult.Error("Réponse vide")
                        // Filet de sécurité : même corrigé, un parseur ne doit jamais
                        // pouvoir fermer l'application depuis une réponse serveur.
                        try {
                            OpenSkyResult.Success(OpenSkyParser.parseStates(body))
                        } catch (t: Throwable) {
                            OpenSkyResult.Error("Réponse OpenSky illisible : ${t.javaClass.simpleName}")
                        }
                    }
                    429 -> OpenSkyResult.QuotaExceeded(
                        response.header("x-rate-limit-retry-after-seconds")?.toLongOrNull()
                    )
                    else -> OpenSkyResult.Error("Erreur HTTP ${response.code}")
                }
            } finally {
                response.close()
            }
        } catch (e: IOException) {
            OpenSkyResult.Error(e.message ?: "Erreur réseau")
        } catch (e: Exception) {
            // Filet supplémentaire : IllegalArgumentException d'OkHttp (URL),
            // SecurityException, etc. — aucun de ces cas ne doit tuer l'app.
            OpenSkyResult.Error("Erreur réseau : ${e.javaClass.simpleName}")
        }
    }

    /** Vérifie que les credentials OpenSky fonctionnent : token + 1 requête de test.
     *  Retourne null si OK, sinon un message d'erreur. */
    suspend fun testCredentials(): String? = withContext(Dispatchers.IO) {
        if (!settings.hasOpenSkyCredentials) {
            return@withContext "Credentials manquants (importez credentials.json)"
        }
        // force = true : le test doit refléter les identifiants saisis, pas le
        // token encore valide d'un autre compte (rapport §3.6).
        val token = getToken(force = true)
        if (token == null) {
            return@withContext "❌ Token refusé : clientId/clientSecret invalides"
        }
        try {
            val req = Request.Builder()
                .url("https://opensky-network.org/api/states/all?lamin=48&lomin=2&lamax=49&lomax=3")
                .header("User-Agent", "SpaceSkySeaRadar/1.0")
                .header("Authorization", "Bearer $token")
                .build()
            client.newCall(req).execute().use { resp ->
                when (resp.code) {
                    200 -> null
                    401, 403 -> "❌ Token refusé par l'API (code ${resp.code})"
                    else -> "❌ Erreur HTTP ${resp.code}"
                }
            }
        } catch (e: Exception) {
            "❌ Erreur réseau : ${e.message}"
        }
    }

    /** Route d'un vol : [origine, destination] prêtes à afficher (« CDG Paris »).
     *  Utilise /api/flights/aircraft ; OpenSky renvoie des codes OACI 4 lettres
     *  (LFPG…) convertis via [AirportTable]. Fenêtre de 12 h pour couvrir les
     *  long-courriers en vol. */
    suspend fun fetchFlightRoute(icao24: String): Pair<String, String>? = withContext(Dispatchers.IO) {
        // Cooldown après un 429 : retourne le marqueur LIMIT sans requête
        if (System.currentTimeMillis() < flightRouteCooldownUntilMs) {
            return@withContext "LIMIT" to "LIMIT"
        }
        try {
            val now = System.currentTimeMillis() / 1000
            val begin = now - 12 * 3600
            val url = "https://opensky-network.org/api/flights/aircraft" +
                "?icao24=$icao24&begin=$begin&end=$now"
            val builder = Request.Builder().url(url).header("User-Agent", "SpaceSkySeaRadar/1.0")
            val resp = executeAuth(builder)
            try {
                when (resp.code) {
                    200 -> {
                        val body = resp.body?.string() ?: return@withContext null
                        // Un avion EN VOL a souvent l'arrivée encore inconnue :
                        // on affiche le départ dès qu'il est connu, "?" sinon.
                        val route = OpenSkyParser.parseFlightRoute(body)
                            ?: return@withContext null
                        (route.first?.let(AirportTable::display) ?: "?") to
                            (route.second?.let(AirportTable::display) ?: "?")
                    }
                    429 -> {
                        // Le serveur indique le temps exact d'attente (X-Rate-Limit-Retry-After-Seconds)
                        val retryAfter = resp.header("x-rate-limit-retry-after-seconds")?.toLongOrNull() ?: 600L
                        flightRouteCooldownUntilMs = System.currentTimeMillis() +
                            (retryAfter * 1000).coerceAtMost(24 * 3600_000L)
                        return@withContext "LIMIT" to "LIMIT" // marqueur : quota/rate limit
                    }
                    else -> null
                }
            } finally {
                resp.close()
            }
        } catch (_: Exception) {
            null
        }
    }

}
