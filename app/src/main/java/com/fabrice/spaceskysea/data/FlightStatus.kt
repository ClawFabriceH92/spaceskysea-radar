package com.fabrice.spaceskysea.data

/**
 * Phase de vol dérivée des données ADS-B.
 *
 * Une seule règle pour toute l'application : avant, les Jumelles parlaient de
 * « Croisière » (seuils 600 m / ±2 m·s⁻¹) et l'onglet Vol de « En vol »
 * (seuil 50 m) pour le même avion (rapport §1.1, §3.7, §8.1). L'écran ne doit
 * jamais comparer un libellé pour décider d'un affichage.
 */
enum class FlightPhase {
    PARKED,     // stationnement, moteur coupé
    TAXIING,    // au sol, roulage
    TAKEOFF,    // décollage (basse altitude, montée)
    CLIMB,
    CRUISE,
    DESCENT,
    LANDING,    // approche/atterrissage (basse altitude, descente)
}

/** Règle unique : au sol < 3 m/s = stationnement, sinon roulage ; 600 m et ±2 m/s. */
fun phaseOf(ac: Aircraft): FlightPhase {
    val altitude = ac.altitudeMeters ?: 0f
    val verticalRate = ac.verticalRateMs ?: 0f
    val speed = ac.velocityMs ?: 0f
    return when {
        ac.onGround && speed < 3f -> FlightPhase.PARKED
        ac.onGround -> FlightPhase.TAXIING
        altitude < 600f && verticalRate > 2f -> FlightPhase.TAKEOFF
        altitude < 600f && verticalRate < -2f -> FlightPhase.LANDING
        verticalRate > 2f -> FlightPhase.CLIMB
        verticalRate < -2f -> FlightPhase.DESCENT
        else -> FlightPhase.CRUISE
    }
}

/** Libellé affiché d'une phase (seul endroit à modifier pour renommer). */
fun phaseLabel(phase: FlightPhase): String = when (phase) {
    FlightPhase.PARKED -> "Stationnement"
    FlightPhase.TAXIING -> "Au sol (roulage)"
    FlightPhase.TAKEOFF -> "Décollage"
    FlightPhase.CLIMB -> "Montée"
    FlightPhase.CRUISE -> "Croisière"
    FlightPhase.DESCENT -> "Descente"
    FlightPhase.LANDING -> "Atterrissage"
}

/** Statut lisible d'un avion. */
fun flightStatusOf(ac: Aircraft): String = phaseLabel(phaseOf(ac))
