package com.assistant.lalamoveauto.pembaca

object ServiceAndFleetClassifier {

    // Pencocokan per kata utuh (bukan substring) agar nama jalan/tempat tidak salah terbaca:
    // "Jl. Bakti" tidak lagi dianggap armada "bak", "Savana" bukan "van", "Cari" bukan "car".
    private val poolingRegex = boundaryRegex("pooling", "pool", "gabungan", "multi-order", "multi order")
    private val priorityRegex = boundaryRegex("prioritas", "priority", "ekspres", "express", "kilat")

    private val pickupRegex = boundaryRegex("pickup", "pick up", "pick-up", "bak", "engkel", "box")
    private val vanRegex = boundaryRegex("blind van", "gran max van", "grand max van", "van")
    private val mobilRegex = boundaryRegex("mobil", "car", "mpv", "sedan", "hatchback")
    private val motorRegex = boundaryRegex("sepeda motor", "motorcycle", "motor", "bike")

    private fun boundaryRegex(vararg words: String): Regex {
        val alternatives = words.joinToString("|") { Regex.escape(it) }
        return Regex("""(?<!\p{L})(?:$alternatives)(?!\p{L})""", RegexOption.IGNORE_CASE)
    }

    fun detectServiceTier(lowerFullText: String): DetectedServiceTier {
        return when {
            poolingRegex.containsMatchIn(lowerFullText) -> DetectedServiceTier.POOLING
            priorityRegex.containsMatchIn(lowerFullText) -> DetectedServiceTier.PRIORITY
            else -> DetectedServiceTier.REGULAR
        }
    }

    fun matchesServiceTier(detected: DetectedServiceTier, filter: ServiceTierFilter): Boolean {
        return when (filter) {
            ServiceTierFilter.ALL -> true
            ServiceTierFilter.PRIORITY -> detected == DetectedServiceTier.PRIORITY
            ServiceTierFilter.REGULAR -> detected == DetectedServiceTier.REGULAR
            ServiceTierFilter.POOLING -> detected == DetectedServiceTier.POOLING
        }
    }

    fun detectVehicleType(lowerFullText: String): DetectedVehicleType {
        return when {
            pickupRegex.containsMatchIn(lowerFullText) -> DetectedVehicleType.PICKUP
            vanRegex.containsMatchIn(lowerFullText) -> DetectedVehicleType.VAN
            mobilRegex.containsMatchIn(lowerFullText) -> DetectedVehicleType.MOBIL
            motorRegex.containsMatchIn(lowerFullText) -> DetectedVehicleType.MOTOR
            else -> DetectedVehicleType.UNKNOWN
        }
    }

    fun matchesVehicle(detected: DetectedVehicleType, filter: VehicleFilter): Boolean {
        if (filter == VehicleFilter.ALL) return true
        if (detected == DetectedVehicleType.UNKNOWN) return true
        return when (filter) {
            VehicleFilter.ALL -> true
            VehicleFilter.MOTOR -> detected == DetectedVehicleType.MOTOR
            VehicleFilter.MOBIL -> detected == DetectedVehicleType.MOBIL
            VehicleFilter.VAN -> detected == DetectedVehicleType.VAN
            VehicleFilter.PICKUP -> detected == DetectedVehicleType.PICKUP
        }
    }
}
