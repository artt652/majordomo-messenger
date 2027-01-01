package com.majordomo.messenger

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Bluetooth sensors decoded without the page, for Report. The same formats and names of values as tmBleDecode() of the page has:
 * BTHome, ATC and pvvx, Xiaomi MiBeacon, Qingping, Mi Scale. A new format is added to both.
 */
object BleDecoder {
    /** [stamp] - scales: tells one weighing from another. */
    class Reading(val values: Map<String, Double>, val stamp: String? = null)

    val STATES = setOf("state", "switch", "opening", "battery_low", "charging", "co", "cold", "connected", "gas", "heat", "light", "lock", "leak", "motion", "moving", "presence", "plug", "problem", "running", "safety", "smoke", "sound", "tamper", "vibration")

    private class Type(val name: String, val size: Int, val factor: Double = 1.0, val signed: Boolean = false)

    private val types: Map<Int, Type> = HashMap<Int, Type>().apply {
        fun add(id: Int, name: String, size: Int, factor: Double = 1.0, signed: Boolean = false) { put(id, Type(name, size, factor, signed)) }
        add(0x00, "", 1); add(0x01, "battery", 1); add(0x02, "temperature", 2, 0.01, true); add(0x03, "humidity", 2, 0.01); add(0x04, "pressure", 3, 0.01)
        add(0x05, "illuminance", 3, 0.01); add(0x06, "weight", 2, 0.01); add(0x07, "weight_lb", 2, 0.01); add(0x08, "dewpoint", 2, 0.01, true); add(0x09, "count", 1)
        add(0x0A, "energy", 3, 0.001); add(0x0B, "power", 3, 0.01); add(0x0C, "voltage", 2, 0.001); add(0x0D, "pm25", 2); add(0x0E, "pm10", 2)
        listOf("state", "switch", "opening").forEachIndexed { n, name -> add(0x0F + n, name, 1) }
        add(0x12, "co2", 2); add(0x13, "tvoc", 2); add(0x14, "moisture", 2, 0.01)
        listOf("battery_low", "charging", "co", "cold", "connected", "opening", "opening", "gas", "heat", "light", "lock", "leak", "motion", "moving", "presence", "plug", "presence", "problem",
            "running", "safety", "smoke", "sound", "tamper", "vibration", "opening", "humidity", "moisture").forEachIndexed { n, name -> add(0x15 + n, name, 1) }
        add(0x3A, "button", 1); add(0x3C, "dimmer", 2); add(0x3D, "count", 2); add(0x3E, "count", 4); add(0x3F, "rotation", 2, 0.1, true); add(0x40, "distance_mm", 2); add(0x41, "distance", 2, 0.1)
        add(0x42, "duration", 3, 0.001); add(0x43, "current", 2, 0.001); add(0x44, "speed", 2, 0.01); add(0x45, "temperature", 2, 0.1, true); add(0x46, "uv", 1, 0.1); add(0x47, "volume", 2, 0.1)
        add(0x48, "volume_ml", 2); add(0x49, "flow", 2, 0.001); add(0x4A, "voltage", 2, 0.1); add(0x4B, "gas_volume", 3, 0.001); add(0x4C, "gas_volume", 4, 0.001); add(0x4D, "energy", 4, 0.001)
        add(0x4E, "volume", 4, 0.001); add(0x4F, "water", 4, 0.001); add(0x50, "", 4); add(0x51, "acceleration", 2, 0.001); add(0x52, "gyroscope", 2, 0.001)
    }

    private fun ByteArray.at(n: Int) = this[n].toInt() and 255
    private fun ByteArray.number(from: Int, size: Int, signed: Boolean = false): Double {
        var v = 0L
        for (i in size - 1 downTo 0) v = v * 256 + at(from + i)
        return (if (signed && at(from + size - 1) > 127) v - (1L shl 8 * size) else v).toDouble()
    }
    private fun ByteArray.real(from: Int): Double = ByteBuffer.wrap(this, from, 4).order(ByteOrder.LITTLE_ENDIAN).float.toDouble()
    private fun ByteArray.part(from: Int, to: Int = size) = copyOfRange(from, to)

    private fun open(key: String, nonce: ByteArray, aad: ByteArray, data: ByteArray, tag: ByteArray): ByteArray? =
        if (key.isEmpty()) null else Ble.decrypt(key, Ble.hex(nonce), Ble.hex(aad), Ble.hex(data), Ble.hex(tag)).takeIf { it.isNotEmpty() }?.let { Ble.bytes(it) }

    private fun bthome(b: ByteArray, old: Boolean = false): Map<String, Double> {
        val values = LinkedHashMap<String, Double>()
        var at = 0
        while (at < b.size) {
            val start = at + if (old) 2 else 1
            if (start >= b.size) break
            val id = if (old) b.at(at + 1) else b.at(at)
            val type = types[id]
            val size = if (old) (b.at(at) and 31) - 1 else type?.size ?: 0
            val kind = b.at(at) shr 5
            if (id == 0x53 || id == 0x54) { // a text or raw bytes: the length is next
                at = if (old) start + maxOf(size, 0) else start + 1 + b.at(start)
                continue
            }
            if (type == null || size !in 1..6 || start + size > b.size) break
            at = start + size
            // events have no value to tell
            if (type.name.isEmpty() || type.name == "button" || type.name == "dimmer") continue
            val v = (if (old && kind == 2 && size == 4) b.real(start) else b.number(start, size, if (old) kind == 1 else type.signed)) * type.factor
            var name = type.name
            var n = 2
            while (name in values) name = type.name + "#" + n++
            values[name] = v
        }
        return values
    }

    private fun xiaomi(id: Int, d: ByteArray): Map<String, Double> {
        val one = d.size == 1
        val two = d.size == 2
        val four = d.size == 4
        fun yes(on: Boolean) = if (on) 1.0 else 0.0
        fun of(good: Boolean, vararg pairs: () -> Pair<String, Double>) = if (good) pairs.associate { it() } else emptyMap()
        return when (id) {
            0x0003 -> mapOf("motion" to 1.0)
            0x000A, 0x100A, 0x4803, 0x4C03 -> of(d.isNotEmpty(), { "battery" to d.number(0, 1) })
            0x000F -> of(d.size == 3, { "motion" to 1.0 }, { "illuminance" to d.number(0, 3) })
            0x1004 -> of(two, { "temperature" to d.number(0, 2, true) / 10 })
            0x1005 -> of(two, { "switch" to d.number(0, 1) }, { "temperature" to d.number(1, 1) })
            0x1006 -> of(two, { "humidity" to d.number(0, 2) / 10 })
            0x1007 -> of(d.size == 3, { "illuminance" to d.number(0, 3) })
            0x1008 -> of(one, { "moisture" to d.number(0, 1) })
            0x1009 -> of(two, { "conductivity" to d.number(0, 2) })
            0x100D -> of(four, { "temperature" to d.number(0, 2, true) / 10 }, { "humidity" to d.number(2, 2) / 10 })
            0x1010 -> of(two, { "formaldehyde" to d.number(0, 2) / 100 })
            0x1012 -> of(one, { "switch" to d.number(0, 1) })
            0x1014, 0x4806 -> of(one, { "leak" to d.number(0, 1) })
            0x1015 -> of(one, { "smoke" to d.number(0, 1) })
            0x1017, 0x101B -> of(four, { "motion" to yes(d.number(0, 4) == 0.0) })
            0x1018 -> of(one, { "light" to d.number(0, 1) })
            0x1019 -> of(one && d.at(0) < 4, { "opening" to yes(d.at(0) != 1) })
            0x4801, 0x4C01 -> of(four, { "temperature" to d.real(0) })
            0x4802, 0x4C02 -> of(one, { "humidity" to d.number(0, 1) })
            0x4804 -> of(d.isNotEmpty() && d.at(0) in 1..2, { "opening" to yes(d.at(0) == 1) })
            0x4805 -> of(four, { "illuminance" to d.real(0) })
            0x4808, 0x4C08 -> of(four, { "humidity" to d.real(0) })
            0x4818 -> of(two, { "motion" to yes(d.number(0, 2) == 0.0) })
            0x4A01, 0x4E01 -> of(one, { "battery_low" to d.number(0, 1) })
            0x4A08 -> of(four, { "motion" to 1.0 }, { "illuminance" to d.real(0) })
            0x6E16 -> if (d.size != 9) emptyMap() else { // S400 scale
                val data = d.number(1, 4).toLong()
                val mass = data and 0x7FF
                val rate = data shr 11 and 0x7F
                val impedance = data shr 18
                val v = LinkedHashMap<String, Double>()
                if (mass > 0) v["weight"] = mass / 10.0
                if (rate in 1..126) v["heart_rate"] = rate + 50.0
                if (mass > 0 && impedance > 0) v["impedance"] = impedance / 10.0
                v
            }
            else -> emptyMap()
        }
    }

    private fun beacon(b: ByteArray, mac: ByteArray, key: String): Map<String, Double> {
        if (b.size < 5) return emptyMap()
        val control = b.number(0, 2).toInt()
        if (control and 0x80 != 0 || control and 0x40 == 0) return emptyMap() // mesh; nothing inside
        var at = 5
        if (control and 0x10 != 0) at += 6
        if (control and 0x20 != 0) { if (at >= b.size) return emptyMap(); at += if (b.at(at) and 0x20 != 0) 2 else 1 }
        if (at > b.size) return emptyMap()
        var data = b.part(at)
        if (control and 8 != 0) {
            if (control shr 12 < 4 || data.size < 10) return emptyMap()
            data = open(key, mac.reversedArray() + b.part(2, 5) + b.part(b.size - 7, b.size - 4), byteArrayOf(0x11), b.part(at, b.size - 7), b.part(b.size - 4)) ?: return emptyMap()
        }
        val values = LinkedHashMap<String, Double>()
        at = 0
        while (at + 3 <= data.size && at + 3 + data.at(at + 2) <= data.size) {
            values.putAll(xiaomi(data.number(at, 2).toInt(), data.part(at + 3, at + 3 + data.at(at + 2))))
            at += 3 + data.at(at + 2)
        }
        return values
    }

    /** Flags, a model, an address, then records: a type, a length, a value. */
    private fun qingping(b: ByteArray): Map<String, Double> {
        val values = LinkedHashMap<String, Double>()
        var at = 8
        while (at + 2 <= b.size) {
            val size = b.at(at + 1)
            val d = at + 2
            if (d + size > b.size) break
            when (b.at(at) to size) {
                0x01 to 4 -> { values["temperature"] = b.number(d, 2, true) / 10; values["humidity"] = b.number(d + 2, 2) / 10 }
                0x02 to 1 -> values["battery"] = b.number(d, 1)
                0x07 to 2 -> values["pressure"] = b.number(d, 2) / 10
                0x12 to 4 -> { values["pm25"] = b.number(d, 2); values["pm10"] = b.number(d + 2, 2) }
                0x13 to 2 -> values["co2"] = b.number(d, 2)
            }
            at = d + size
        }
        return values
    }

    private fun one(uuid: String, b: ByteArray, mac: ByteArray, key: String): Reading? {
        fun values(vararg pairs: Pair<String, Double>) = Reading(mapOf(*pairs))
        return when {
            uuid == "181a" && b.size == 15 -> values("temperature" to b.number(6, 2, true) / 100, "humidity" to b.number(8, 2) / 100, "voltage" to b.number(10, 2) / 1000, "battery" to b.number(12, 1))
            uuid == "181a" && b.size == 13 -> values("temperature" to (b[6].toInt() * 256 + b.at(7)) / 10.0, "humidity" to b.number(8, 1), "battery" to b.number(9, 1), "voltage" to (b.at(10) * 256 + b.at(11)) / 1000.0)
            uuid == "181a" && (b.size == 11 || b.size == 8) -> open(key, mac.reversedArray() + byteArrayOf((b.size + 3).toByte(), 0x16, 0x1a, 0x18, b[0]), byteArrayOf(0x11), b.part(1, b.size - 4), b.part(b.size - 4))?.let {
                if (it.size == 6) values("temperature" to it.number(0, 2, true) / 100, "humidity" to it.number(2, 2) / 100, "battery" to it.number(4, 1))
                else values("temperature" to it.at(0) / 2.0 - 40, "humidity" to it.at(1) / 2.0, "battery" to (it.at(2) and 127).toDouble())
            }
            // the weight is told only when it has settled
            uuid == "181d" && b.size == 10 -> if (b.at(0) shr 5 and 1 == 0) null else Reading(
                if (b.at(0) and 1 != 0) mapOf("weight_lb" to b.number(1, 2) / 100) else mapOf("weight" to b.number(1, 2) / 200), Ble.hex(b.part(3)))
            uuid == "181b" && b.size == 13 -> if (b.at(1) shr 5 and 1 == 0) null else Reading(
                (if (b.at(0) == 3) mapOf("weight_lb" to b.number(11, 2) / 100) else mapOf("weight" to b.number(11, 2) / 200)) + (if (b.at(1) and 2 != 0) mapOf("impedance" to b.number(9, 2)) else emptyMap()), Ble.hex(b.part(2, 9)))
            uuid == "fcd2" && b.size > 1 && b.at(0) shr 5 == 2 -> if (b.at(0) and 1 == 0) Reading(bthome(b.part(1))) else if (b.size <= 9) null else
                open(key, mac + byteArrayOf(0xd2.toByte(), 0xfc.toByte(), b[0]) + b.part(b.size - 8, b.size - 4), ByteArray(0), b.part(1, b.size - 8), b.part(b.size - 4))?.let { Reading(bthome(it)) }
            uuid == "181c" -> Reading(bthome(b, true))
            uuid == "181e" && b.size > 10 -> open(key, mac + byteArrayOf(0x1e, 0x18) + b.part(b.size - 8, b.size - 4), byteArrayOf(0x11), b.part(0, b.size - 8), b.part(b.size - 4))?.let { Reading(bthome(it, true)) }
            uuid == "fe95" -> Reading(beacon(b, mac, key))
            uuid == "fdcd" -> Reading(qingping(b))
            else -> null
        }?.takeIf { it.values.isNotEmpty() }
    }

    /** [data] - "uuid" to hex; null - nothing to tell: not a known sensor, a wrong key, an empty packet. */
    fun decode(mac: String, data: Map<String, String>, key: String): Reading? {
        var found: Reading? = null
        data.forEach { (uuid, hex) -> try { one(uuid, Ble.bytes(hex), Ble.bytes(mac.replace(":", "")), key)?.let { found = it } } catch (_: Exception) { } }
        return found
    }
}
