package com.majordomo.messenger

/** Body composition by weight and impedance, the same as tmBleBody and tmBleScore of the page: the formulas of Mi Fit as they are known from
 *  github.com/lolouk44/xiaomi_mi_scale (MIT). A rough estimate for adults, not a medical measurement. */
object Body {
    private fun between(v: Double, a: Double, b: Double, x: Double, y: Double) = x + (y - x) * (v - a) / (b - a)

    private fun low(v: Double, norm: Double, gap: Double, most: Double, least: Double) =
        if (v >= norm) 0.0 else if (v <= norm - gap) most else between(v, norm - gap, norm, most, least)

    fun of(man: Boolean, age: Int, height: Int, kg: Double, ohm: Double?): Map<String, Double> {
        if (age !in 18..99 || height !in 90..220 || kg !in 10.0..200.0) return emptyMap()
        val cm = height.toDouble()
        val to = LinkedHashMap<String, Double>()
        val bmi = kg / (cm * cm / 10000)
        val bmr = (if (man) 877.8 + kg * 14.916 - cm * 0.726 - age * 8.976 else 864.6 + kg * 10.2036 - cm * 0.39336 - age * 6.204).coerceIn(500.0, 5000.0)
        to["bmi"] = bmi
        to["bmr"] = bmr
        if (ohm == null || ohm <= 0 || ohm >= 3000) return to
        val lean = cm * cm * 9.058 / 10000 + kg * 0.32 + 12.226 - ohm * 0.0068 - age * 0.0542
        val tall = if (cm > 160) 1.03 else 1.0
        val part = if (man) (if (kg < 61) 0.98 else 1.0) else if (kg > 60) 0.96 * tall else if (kg < 50) 1.02 * tall else 1.0
        val fat = ((1 - (lean - (if (man) 0.8 else if (age <= 49) 9.25 else 7.25)) * part / kg) * 100).coerceIn(5.0, 75.0)
        val wet = (100 - fat) * 0.7
        val water = (wet * (if (wet <= 50) 1.02 else 0.98)).coerceIn(35.0, 75.0)
        val dry = lean * 0.05158 - (if (man) 0.18016894 else 0.245691014)
        val bone = (dry + (if (dry > 2.2) 0.1 else -0.1)).coerceIn(0.5, 8.0)
        val muscle = (kg * (1 - fat / 100) - bone).coerceIn(10.0, 120.0)
        val protein = (muscle / kg * 100 - water).coerceIn(5.0, 32.0)
        val visceral = (if (man) { if (cm < kg * 1.6) kg * 305 / (cm * cm * 0.0826 - cm * 0.4 + 48) - 2.9 + age * 0.15 else kg * (0.765 - cm * 0.0015) - cm * 0.143 + age * 0.15 - 5 }
            else if (kg > cm * 0.5 - 13) kg * 500 / (cm * 1.45 + cm * cm * 0.1158 - 120) - 6 + age * 0.07 else kg * (0.691 - cm * 0.0048) - cm * 0.027 + age * 0.07 - age).coerceIn(1.0, 50.0)
        to["fat"] = fat
        to["body_water"] = water
        to["muscle"] = muscle
        to["bone"] = bone
        to["protein"] = protein
        to["visceral"] = visceral
        to["body_age"] = (if (man) 54.2267 - cm * 0.7471 + kg * 0.9161 + age * 0.4184 + ohm * 0.0517 else 83.2548 - cm * 1.1165 + kg * 1.5784 + age * 0.4615 + ohm * 0.0415).coerceIn(15.0, 80.0)

        // the score: what is taken off for everything out of the usual
        val years = if (age < 40) 0 else if (age < 60) 1 else 2
        val least = (if (man) listOf(11, 12, 14) else listOf(21, 22, 23))[years].toDouble()
        val most = (if (man) listOf(22, 23, 25) else listOf(35, 36, 37))[years].toDouble()
        val best = most - if (man) 3 else 2
        val size = (if (man) cm else cm + 10).let { if (it >= 170) 0 else if (it >= 160) 1 else 2 }
        val heavy = if (kg >= (if (man) 75 else 60)) 0 else if (kg >= (if (man) 60 else 45)) 1 else 2
        var off = 0.0
        if (bmi < 18.5) off += if (bmi <= 14) 30.0 else if (bmi < 15) between(bmi, 14.0, 15.0, 30.0, 15.0) else between(bmi, 15.0, 18.5, 15.0, 5.0)
        else if (fat >= most && bmi > 28) off += if (bmi >= 32) 10.0 else 5.0
        if (fat < least) off += between(maxOf(1.0, fat), 1.0, least, 10.0, 3.0)
        else if (fat >= best) off += if (fat >= most + 5) 20.0 else if (fat >= most) between(fat, most, most + 5, 10.0, 20.0) else between(fat, best, most, 3.0, 9.0)
        off += low(muscle, (if (man) listOf(49.4, 44.0, 38.5) else listOf(36.5, 32.9, 29.1))[size], 5.0, 10.0, 5.0)
        off += low(water, if (man) 55.0 else 45.0, 5.0, 10.0, 5.0)
        off += low(bone, (if (man) listOf(2.0, 1.9, 1.6) else listOf(1.8, 1.5, 1.3))[heavy], 0.3, 10.0, 5.0)
        if (visceral >= 10) off += if (visceral >= 15) 15.0 else between(visceral, 10.0, 15.0, 10.0, 15.0)
        off += low(bmr, kg * (if (man) (if (age < 30) 21.6 else if (age < 50) 20.07 else 19.35) else if (age < 30) 21.24 else if (age < 50) 19.53 else 18.63), 300.0, 6.0, 3.0)
        if (protein <= 17) off += if (protein < 10) 10.0 else if (protein <= 16) between(protein, 10.0, 16.0, 10.0, 5.0) else between(protein, 16.0, 17.0, 5.0, 3.0)
        to["body_score"] = (100 - off).coerceIn(0.0, 100.0)
        return to
    }

    /** As many digits as the page gives. */
    fun round(kind: String, v: Double): Double {
        val digits = when (kind) { "body_score", "visceral", "bmr", "body_age" -> 1; "impedance" -> 100; else -> 10 }
        return Math.round(v * digits).toDouble() / digits
    }
}
