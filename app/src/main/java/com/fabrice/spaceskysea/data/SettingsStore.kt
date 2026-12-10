package com.fabrice.spaceskysea.data

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import kotlin.math.roundToInt

/**
 * Paramètres persistants de l'application.
 * - rayons avions / bateaux (km)
 * - fréquence de rafraîchissement avions (s)
 * - unité de vitesse
 * - couches activées
 * - clés API optionnelles (OpenSky OAuth2, AISstream) — stockées chiffrées
 * - suivi en arrière-plan (Foreground Service), désactivé par défaut
 * - fond de carte (OSM standard / OpenTopoMap)
 */
class SettingsStore(context: Context) {

    private val appContext = context.applicationContext
    private val prefs: SharedPreferences =
        appContext.getSharedPreferences("spaceskysea_settings", Context.MODE_PRIVATE)

    /**
     * Secrets dans un fichier chiffré par le Keystore Android : ni adb backup,
     * ni appareil rooté ne peuvent les lire en clair (rapport §4.1). Si le
     * Keystore est indisponible (rare : appareil sans clé matérielle utilisable),
     * on retombe sur les préférences historiques pour ne pas perdre les clés.
     */
    private val secretPrefs: SharedPreferences = runCatching {
        val masterKey = MasterKey.Builder(appContext)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        EncryptedSharedPreferences.create(
            appContext,
            "spaceskysea_secrets",
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
    }.getOrElse { prefs }

    init {
        migrerSecretsEnClair()
    }

    /** Recopie les clés écrites en clair par les versions précédentes, puis les efface. */
    private fun migrerSecretsEnClair() {
        if (secretPrefs === prefs) return
        val cles = listOf(CLE_CID, CLE_CSECRET, CLE_AIS_KEY).filter { prefs.contains(it) }
        if (cles.isEmpty()) return
        secretPrefs.edit().apply {
            cles.forEach { putString(it, prefs.getString(it, "").orEmpty()) }
        }.apply()
        prefs.edit().apply { cles.forEach { remove(it) } }.apply()
    }

    companion object {
        private const val CLE_CID = "opensky_cid"
        private const val CLE_CSECRET = "opensky_csecret"
        private const val CLE_AIS_KEY = "aisstream_key"

        const val RADIUS_AIRCRAFT_DEFAULT = 50
        const val RADIUS_VESSEL_DEFAULT = 25

        /** 25 s épuisait le quota anonyme OpenSky (400/j) en ~2 h 45 (rapport §2.7). */
        const val REFRESH_MS_DEFAULT = 60_000L
        const val MAX_RADIUS_KM = 200

        val AIRCRAFT_RADII = listOf(25, 50, 100, 200)
        val VESSEL_RADII = listOf(5, 10, 25, 50)
        val REFRESH_OPTIONS_SECONDS = listOf(10, 15, 25, 30, 60, 120)
        val SPEED_UNITS = listOf("kmh", "knots", "mph")

        private val REFRESH_MIN_MS = REFRESH_OPTIONS_SECONDS.first() * 1000L
        private val REFRESH_MAX_MS = REFRESH_OPTIONS_SECONDS.last() * 1000L
    }

    var aircraftRadiusKm: Int
        get() = prefs.getInt("aircraft_radius", RADIUS_AIRCRAFT_DEFAULT)
            .coerceIn(AIRCRAFT_RADII.first(), AIRCRAFT_RADII.last())
        set(v) = prefs.edit()
            .putInt("aircraft_radius", v.coerceIn(AIRCRAFT_RADII.first(), AIRCRAFT_RADII.last()))
            .apply()

    var vesselRadiusKm: Int
        get() = prefs.getInt("vessel_radius", RADIUS_VESSEL_DEFAULT)
            .coerceIn(VESSEL_RADII.first(), VESSEL_RADII.last())
        set(v) = prefs.edit()
            .putInt("vessel_radius", v.coerceIn(VESSEL_RADII.first(), VESSEL_RADII.last()))
            .apply()

    var refreshMs: Long
        get() = prefs.getLong("refresh_ms", REFRESH_MS_DEFAULT)
            .coerceIn(REFRESH_MIN_MS, REFRESH_MAX_MS)
        set(v) = prefs.edit()
            .putLong("refresh_ms", v.coerceIn(REFRESH_MIN_MS, REFRESH_MAX_MS))
            .apply()

    var speedUnit: String
        get() = prefs.getString("speed_unit", "kmh") ?: "kmh"
        set(v) = prefs.edit().putString("speed_unit", v).apply()

    var aircraftLayerEnabled: Boolean
        get() = prefs.getBoolean("layer_aircraft", true)
        set(v) = prefs.edit().putBoolean("layer_aircraft", v).apply()

    var vesselLayerEnabled: Boolean
        get() = prefs.getBoolean("layer_vessel", true)
        set(v) = prefs.edit().putBoolean("layer_vessel", v).apply()

    var openskyClientId: String
        get() = secretPrefs.getString(CLE_CID, "") ?: ""
        set(v) = secretPrefs.edit().putString(CLE_CID, v.trim()).apply()

    var openskyClientSecret: String
        get() = secretPrefs.getString(CLE_CSECRET, "") ?: ""
        set(v) = secretPrefs.edit().putString(CLE_CSECRET, v.trim()).apply()

    var aisstreamKey: String
        get() = secretPrefs.getString(CLE_AIS_KEY, "") ?: ""
        set(v) = secretPrefs.edit().putString(CLE_AIS_KEY, v.trim()).apply()

    var backgroundTrackingEnabled: Boolean
        get() = prefs.getBoolean("background_tracking", false)
        set(v) = prefs.edit().putBoolean("background_tracking", v).apply()

    val hasOpenSkyCredentials: Boolean
        get() = openskyClientId.isNotBlank() && openskyClientSecret.isNotBlank()

    val hasAisstreamKey: Boolean
        get() = aisstreamKey.isNotBlank()

    /** Convertit une vitesse (m/s) selon l'unité choisie. */
    fun formatSpeed(ms: Float): String {
        val value = when (speedUnit) {
            "knots" -> ms * 1.94384f
            "mph" -> ms * 2.23694f
            else -> ms * 3.6f
        }
        return value.roundToInt().toString()
    }

    /** Libellé court de l'unité de vitesse choisie. */
    val speedUnitLabel: String
        get() = when (speedUnit) {
            "knots" -> "nds"
            "mph" -> "mph"
            else -> "km/h"
        }
}
