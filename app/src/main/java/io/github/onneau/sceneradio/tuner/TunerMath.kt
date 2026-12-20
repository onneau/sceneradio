package io.github.onneau.sceneradio.tuner

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * De virtuele tuner (Idee 46): elke zender krijgt een vaste frequentie op een FM-schaal en een DAB+-schaal, de wijzer klikt vast
 * op de dichtstbijzijnde zender en de naaldmeter slaat uit bij "signaalsterkte". Dit is een virtuele radio: de zenders blijven
 * internetstreams en de frequentie is alleen een manier om ze te vinden.
 *
 * Dit bestand rekent exact zoals dial.js in de webapps (zelfde hash, zelfde volgorde, zelfde schaal), dus dezelfde zender staat
 * in de app en in de webapp op dezelfde frequentie. Het bestand heeft geen Android-onderdelen.
 */
enum class TunerBand(val key: String, val slots: Int, val salt: String) {
    FM("fm", TunerMath.FM_SLOTS, "#fm"),
    DAB("dab", TunerMath.DAB_SLOTS, "#dab");

    companion object {
        fun fromKey(key: String?): TunerBand? = values().firstOrNull { it.key == key }
    }
}

/** Een zender op de schaal van een band. [x] is de plek als deel van de schaal (0 links, 1 rechts). */
data class TunerEntry(
    val id: Long,
    val key: String,
    val name: String,
    val slot: Int,
    val x: Double,
    val label: String,
    val sub: String,
    val unit: String
) {
    /** "98.10 MHz" (FM) of "11D · 222.064" (DAB+). */
    val display: String get() = if (unit.isNotEmpty()) "$label $unit" else "$label · $sub"
}

/** Een zender zoals de tuner hem nodig heeft. */
data class TunerStation(val id: Long, val name: String)

/** De zenders van één band, gesorteerd op plek. */
class TunerBandTable(val band: TunerBand, val entries: List<TunerEntry>) {
    private val byId: Map<Long, TunerEntry> = entries.associateBy { it.id }
    fun entryFor(id: Long?): TunerEntry? = if (id == null) null else byId[id]
}

class TunerTable(val fm: TunerBandTable, val dab: TunerBandTable) {
    fun forBand(band: TunerBand): TunerBandTable = if (band == TunerBand.DAB) dab else fm
}

object TunerMath {
    const val FM_FIRST_MHZ = 87.5
    const val FM_STEP_MHZ = 0.05
    const val FM_SLOTS = 411              // 87,50 .. 108,00
    const val DAB_PER_BLOCK = 12
    val DAB_BLOCKS: List<Pair<String, Double>> = listOf(
        "5A" to 174.928, "5B" to 176.640, "5C" to 178.352, "5D" to 180.064,
        "6A" to 181.936, "6B" to 183.648, "6C" to 185.360, "6D" to 187.072,
        "7A" to 188.928, "7B" to 190.640, "7C" to 192.352, "7D" to 194.064,
        "8A" to 195.936, "8B" to 197.648, "8C" to 199.360, "8D" to 201.072,
        "9A" to 202.928, "9B" to 204.640, "9C" to 206.352, "9D" to 208.064,
        "10A" to 209.936, "10B" to 211.648, "10C" to 213.360, "10D" to 215.072,
        "11A" to 216.928, "11B" to 218.640, "11C" to 220.352, "11D" to 222.064,
        "12A" to 223.936, "12B" to 225.648, "12C" to 227.360, "12D" to 229.072,
        "13A" to 230.784, "13B" to 232.496, "13C" to 234.208, "13D" to 235.776, "13E" to 237.488, "13F" to 239.200
    )
    val DAB_SLOTS = DAB_BLOCKS.size * DAB_PER_BLOCK   // 456

    /** Hoeveel graden de knop draait per plek op de schaal (de hele schaal is dus meerdere keren rond). */
    const val DEGREES_PER_SLOT = 3.6
    /** Op zoveel plekken van een zender (gemeten in plekken) neemt de naald nog een beetje signaal waar. */
    const val CAPTURE_SLOTS = 1.4
    /** Zoveel milliseconden na de laatste beweging van de knop schakelt de muziek om. */
    const val SETTLE_MS = 500L

    private const val NEEDLE_FLOOR = 0.05
    private const val NEEDLE_PEAK = 0.9

    /** FNV-1a (32 bits) over de UTF-8-bytes van de tekst, als getal van 0 tot 2^32. Gelijk aan hash32 in dial.js. */
    fun hash32(text: String): Long {
        var h = 0x811c9dc5L
        for (byte in text.toByteArray(Charsets.UTF_8)) {
            h = h xor (byte.toLong() and 0xFFL)
            h = (h * 0x01000193L) and 0xFFFFFFFFL
        }
        return h
    }

    /**
     * De sleutel van een zender: de naam in kleine letters met streepjes, zoals het zender-id in de webapp (slugify). Staat dezelfde
     * naam vaker in de lijst, dan krijgen de volgende een -2, -3, ... erachter.
     */
    fun keyOf(name: String): String {
        val normalized = java.text.Normalizer.normalize(name, java.text.Normalizer.Form.NFKD)
        val ascii = StringBuilder()
        for (c in normalized) if (c.code < 128) ascii.append(c)
        val slug = ascii.toString().lowercase(java.util.Locale.ROOT).replace(Regex("[^a-z0-9]+"), "-").trim('-')
        return slug.ifEmpty { "station" }
    }

    /**
     * Verdeelt sleutels over de plekken van een band, vast per zender: de plek volgt uit de hash van de sleutel plus de zout van de
     * band. De volgorde is hash, dan sleutel (niet de lijstvolgorde), en een bezette plek schuift door naar de volgende vrije.
     * Zijn er meer zenders dan plekken, dan delen de laatste een plek.
     */
    fun assignSlots(keys: Collection<String>, slotCount: Int, salt: String): Map<String, Int> {
        val unique = keys.distinct().map { it to hash32(it + salt) }
            .sortedWith(compareBy<Pair<String, Long>> { it.second }.thenBy { it.first })
        val taken = BooleanArray(slotCount)
        var free = slotCount
        val slots = LinkedHashMap<String, Int>()
        for ((key, hash) in unique) {
            var slot = (hash % slotCount).toInt()
            if (free > 0) {
                while (taken[slot]) slot = (slot + 1) % slotCount
                taken[slot] = true
                free--
            }
            slots[key] = slot
        }
        return slots
    }

    /** De plek als deel van de schaal, 0 (links) tot 1 (rechts). */
    fun fraction(band: TunerBand, slot: Int): Double = slot.toDouble() / (band.slots - 1)

    /** (label, sub, unit): FM "98.10", "MHz", "MHz"; DAB+ "11D", "222.064", "". */
    fun describeSlot(band: TunerBand, slot: Int): Triple<String, String, String> {
        if (band == TunerBand.DAB) {
            val (label, mhz) = DAB_BLOCKS[(slot / DAB_PER_BLOCK).coerceIn(0, DAB_BLOCKS.size - 1)]
            return Triple(label, String.format(java.util.Locale.ROOT, "%.3f", mhz), "")
        }
        val mhz = round((FM_FIRST_MHZ + slot * FM_STEP_MHZ) * 100.0) / 100.0
        return Triple(String.format(java.util.Locale.ROOT, "%.2f", mhz), "MHz", "MHz")
    }

    /** De tabel van beide banden voor een lijst zenders, in de volgorde van de lijst (die telt alleen voor dubbele namen). */
    fun buildTable(stations: List<TunerStation>): TunerTable {
        val seen = HashMap<String, Int>()
        val keyed = stations.map { st ->
            val base = keyOf(st.name)
            val n = (seen[base] ?: 0) + 1
            seen[base] = n
            st to (if (n == 1) base else "$base-$n")
        }
        fun table(band: TunerBand): TunerBandTable {
            val slots = assignSlots(keyed.map { it.second }, band.slots, band.salt)
            val entries = keyed.map { (st, key) ->
                val slot = slots.getValue(key)
                val (label, sub, unit) = describeSlot(band, slot)
                TunerEntry(st.id, key, st.name, slot, fraction(band, slot), label, sub, unit)
            }.sortedWith(compareBy<TunerEntry> { it.slot }.thenBy { it.key })
            return TunerBandTable(band, entries)
        }
        return TunerTable(table(TunerBand.FM), table(TunerBand.DAB))
    }

    /** De index van de zender het dichtst bij de wijzer (0 tot 1), of -1 zonder zenders. Bij gelijke afstand de lagere frequentie. */
    fun nearestIndex(entries: List<TunerEntry>, p: Double): Int {
        if (entries.isEmpty()) return -1
        var lo = 0
        var hi = entries.size - 1
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (entries[mid].x < p) lo = mid + 1 else hi = mid
        }
        if (lo > 0 && abs(entries[lo - 1].x - p) <= abs(entries[lo].x - p)) return lo - 1
        return lo
    }

    /** De volgende (+1) of vorige (-1) zender vanaf index [index]; aan het einde gaat het rond. */
    fun seekIndex(count: Int, index: Int, direction: Int): Int {
        if (count <= 0) return -1
        if (index < 0) return if (direction > 0) 0 else count - 1
        return (index + (if (direction > 0) 1 else -1) + count) % count
    }

    /**
     * Zoeken vanaf de wijzer [x]: staat de wijzer op een zender, dan de volgende of vorige in de lijst; staat hij ertussen, dan de
     * eerste zender in die richting. Aan het einde van de schaal gaat het rond.
     */
    fun seekFrom(entries: List<TunerEntry>, x: Double, direction: Int): Int {
        if (entries.isEmpty()) return -1
        val near = nearestIndex(entries, x)
        if (abs(entries[near].x - x) < 1e-6) return seekIndex(entries.size, near, direction)
        if (direction > 0) {
            val i = entries.indexOfFirst { it.x > x }
            return if (i < 0) 0 else i
        }
        for (i in entries.indices.reversed()) if (entries[i].x < x) return i
        return entries.size - 1
    }

    /** De wijzer na een draai aan de knop (in graden, rechtsom is positief), binnen de schaal. */
    fun turnKnob(p: Double, degrees: Double, band: TunerBand): Double =
        (p + degrees / (DEGREES_PER_SLOT * (band.slots - 1))).coerceIn(0.0, 1.0)

    /** Hoeveel graden de knop draait als de wijzer van de ene naar de andere plek loopt. */
    fun knobDegrees(from: Double, to: Double, band: TunerBand): Double = (to - from) * (band.slots - 1) * DEGREES_PER_SLOT

    /** Hoe goed de wijzer op een zender staat: 1 precies erop, daarna snel minder (afstand in plekken). */
    fun tuneQuality(p: Double, entryX: Double, band: TunerBand): Double {
        val slots = abs(p - entryX) * (band.slots - 1)
        val r = slots / CAPTURE_SLOTS
        return exp(-(r * r))
    }

    /** Hoe de toestand van de stream de naald beïnvloedt. */
    enum class StreamState(val factor: Double) { PLAYING(1.0), LOADING(0.4), PAUSED(0.85), ERROR(0.05), IDLE(0.35) }

    /** Waar de naald naartoe wil (0 tot 1): afstemming x toestand van de stream. De toestand telt alleen als de wijzer op de zender staat die speelt. */
    fun needleTarget(quality: Double, state: StreamState, onCurrent: Boolean = true): Double {
        val q = quality.coerceIn(0.0, 1.0)
        val factor = if (onCurrent) state.factor else 1.0
        return NEEDLE_FLOOR + (NEEDLE_PEAK - NEEDLE_FLOOR) * q * factor
    }

    /** Een lichte trilling bij een goed signaal, zodat de naald leeft (deterministisch, tijd in seconden). */
    fun needleJitter(t: Double, target: Double): Double {
        val strength = max(0.0, target - 0.4) * 0.03
        return (sin(t * 7.3) + sin(t * 12.9 + 1.7) * 0.6) * strength
    }

    /** Een waarde zacht naar het doel laten lopen (voor de wijzer); [rate] in 1/seconde. */
    fun approach(current: Double, target: Double, dt: Double, rate: Double = 14.0): Double {
        val k = 1.0 - exp(-max(0.0, dt) * rate)
        val next = current + (target - current) * k
        return if (abs(target - next) < 0.00005) target else next
    }

    /** Korte naam voor het vlaggetje op de schaal (hooguit 3 tekens). Gelijk aan shortName in dial.js. */
    fun shortName(name: String): String {
        val clean = name.replace(Regex("[^\\p{L}\\p{N} ]"), " ").trim()
        val words = clean.split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (words.isEmpty()) return "?"
        val numberIndex = words.indexOfFirst { it[0].isDigit() }
        if (numberIndex >= 0) {
            val token = words[numberIndex]
            if (token.any { it.isLetter() } || token.length >= 3) return token.take(3).uppercase(java.util.Locale.ROOT)
            val letters = words.filterIndexed { i, w -> i != numberIndex && w[0].isLetter() }
                .map { it[0] }.joinToString("").take(3 - token.length)
            return (letters + token).uppercase(java.util.Locale.ROOT)
        }
        if (words.size == 1) return words[0].take(3).uppercase(java.util.Locale.ROOT)
        return words.take(3).map { it[0] }.joinToString("").uppercase(java.util.Locale.ROOT)
    }
}

/** Een veer met een klein beetje doorschieten: de naald slaat uit en veert terug als een echte. */
class TunerNeedle {
    var value = 0.0
        private set
    private var velocity = 0.0

    fun step(dt: Double, target: Double): Double {
        val stiffness = 90.0
        val damping = 2.0 * sqrt(stiffness) * 0.62
        var left = min(0.2, max(0.0, dt))
        while (left > 0.0) {
            val h = min(0.01, left)
            velocity += (stiffness * (target - value) - damping * velocity) * h
            value += velocity * h
            left -= h
        }
        value = value.coerceIn(0.0, 1.0)
        return value
    }
}
