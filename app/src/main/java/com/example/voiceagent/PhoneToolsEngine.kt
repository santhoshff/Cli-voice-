package com.example.voiceagent

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.StatFs
import android.os.SystemClock
import android.provider.AlarmClock
import android.provider.CalendarContract
import android.provider.Settings
import android.text.format.DateFormat
import android.text.format.Formatter
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import java.math.BigDecimal
import java.math.RoundingMode
import java.text.Normalizer
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

data class PhoneCalculation(
    val equation: String,
    val value: BigDecimal,
    val exact: Boolean
) {
    fun formatted(): String {
        val plain = value.stripTrailingZeros().toPlainString()
        val sym = if (exact) "=" else "≈"
        return "$equation $sym $plain"
    }
}

sealed interface LocalToolResult {
    data class Answer(val title: String, val text: String, val spoken: String) : LocalToolResult
    data class Timer(val totalSeconds: Int, val label: String) : LocalToolResult
    data class AppOrSettings(val label: String, val intent: Intent, val packageHint: String? = null) : LocalToolResult
    data class MapSearch(val query: String) : LocalToolResult
    data class CalendarDate(val epochMillis: Long, val formattedDate: String) : LocalToolResult
    data class EmailDraftRequest(val prompt: String) : LocalToolResult
}

object PhoneToolsEngine {

    private val numberWords = mapOf(
        "zero" to "0", "one" to "1", "two" to "2", "three" to "3", "four" to "4",
        "five" to "5", "six" to "6", "seven" to "7", "eight" to "8", "nine" to "9",
        "ten" to "10", "eleven" to "11", "twelve" to "12", "thirteen" to "13",
        "fourteen" to "14", "fifteen" to "15", "sixteen" to "16", "seventeen" to "17",
        "eighteen" to "18", "nineteen" to "19", "twenty" to "20", "thirty" to "30",
        "forty" to "40", "fifty" to "50", "sixty" to "60", "seventy" to "70",
        "eighty" to "80", "ninety" to "90", "hundred" to "100"
    )

    private val numberShape = Regex("""(?:(?:0|[1-9][0-9]{0,9})(?:\.[0-9]{1,9})?|\.[0-9]{1,9})""")
    private val limit = BigDecimal.TEN.pow(15)

    fun normalizeFullWidth(raw: String): String {
        val sb = StringBuilder(raw.length)
        for (ch in raw) {
            when (ch) {
                in '０'..'９' -> sb.append(('0'.code + (ch.code - '０'.code)).toChar())
                '．' -> sb.append('.')
                '＋' -> sb.append('+')
                '－' -> sb.append('-')
                '＊' -> sb.append('*')
                '／' -> sb.append('/')
                '（' -> sb.append('(')
                '）' -> sb.append(')')
                '\u00A0' -> sb.append(' ')
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    private fun parseNumber(raw: String): BigDecimal? {
        val clean = raw.trim().lowercase(Locale.ROOT)
        if (clean.isEmpty()) return null
        val mapped = numberWords[clean] ?: clean
        if (!numberShape.matches(mapped)) return null
        return runCatching { mapped.toBigDecimal() }.getOrNull()
    }

    fun calculate(rawInput: String): PhoneCalculation? {
        val normalized = normalizeFullWidth(rawInput).trim()
            .trimEnd('?', '.', '!')
            .removePrefix("what is ")
            .removePrefix("whats ")
            .removePrefix("what's ")
            .removePrefix("calculate ")
            .trim()
        if (normalized.length !in 3..120 || normalized.any { it.isISOControl() }) return null

        // Percentage: "15% of 80" or "15 percent of 80"
        val pctMatch = Regex("""^([+-]?\d+(?:\.\d+)?)\s*(?:%|percent)\s+of\s+([+-]?\d+(?:\.\d+)?)$""", RegexOption.IGNORE_CASE)
            .find(normalized)
        if (pctMatch != null) {
            val rate = pctMatch.groupValues[1].toBigDecimalOrNull() ?: return null
            val base = pctMatch.groupValues[2].toBigDecimalOrNull() ?: return null
            val value = (rate * base).divide(BigDecimal(100), 10, RoundingMode.HALF_UP)
            val eq = "${rate.stripTrailingZeros().toPlainString()}% of ${base.stripTrailingZeros().toPlainString()}"
            return PhoneCalculation(eq, value, exact = (value * BigDecimal(100)).compareTo(rate * base) == 0)
        }

        // Convert English words to math symbols
        var expr = normalized
            .replace(" plus ", "+")
            .replace(" minus ", "-")
            .replace(" times ", "×")
            .replace(" multiplied by ", "×")
            .replace(" divided by ", "÷")
            .replace(" x ", "×")
            .replace("*", "×")
            .replace("/", "÷")
        if (expr.none { it in "+-×÷" }) return null
        if (Regex("""[+-]{2}""").containsMatchIn(expr)) return null

        val tokenRegex = Regex("""[()+×÷-]|[^()+×÷-]+""")
        val parts = tokenRegex.findAll(expr).map { it.value.trim() }.filter { it.isNotEmpty() }.toList()
        if (parts.size < 3) return null

        var idx = 0
        var ops = 0
        val eqBuilder = StringBuilder()

        data class Frac(val num: BigDecimal, val den: BigDecimal = BigDecimal.ONE) {
            fun op(operator: String, right: Frac): Frac? {
                val r = when (operator) {
                    "+" -> Frac(num * right.den + right.num * den, den * right.den)
                    "-" -> Frac(num * right.den - right.num * den, den * right.den)
                    "×" -> Frac(num * right.num, den * right.den)
                    "÷" -> Frac(num * right.den, den * right.num)
                    else -> return null
                }
                return r.takeIf { it.den.signum() != 0 && it.num.abs() < limit * it.den.abs() }
            }
        }

        fun readExpr(minPrec: Int, depth: Int): Frac? {
            if (depth > 4) return null
            val t = parts.getOrNull(idx++) ?: return null
            var left = if (t == "(") {
                eqBuilder.append("(")
                val inner = readExpr(1, depth + 1) ?: return null
                if (parts.getOrNull(idx++) != ")") return null
                eqBuilder.append(")")
                inner
            } else {
                val rawNum = if (t == "-" || t == "+") t + (parts.getOrNull(idx++) ?: return null) else t
                val bd = if (rawNum.startsWith("-")) {
                    parseNumber(rawNum.drop(1))?.negate()
                } else {
                    parseNumber(rawNum.removePrefix("+"))
                } ?: return null
                eqBuilder.append(bd.stripTrailingZeros().toPlainString())
                Frac(bd)
            }
            while (idx < parts.size) {
                val op = parts[idx]
                val prec = when (op) {
                    "+", "-" -> 1
                    "×", "÷" -> 2
                    else -> break
                }
                if (prec < minPrec) break
                idx++
                ops++
                if (ops > 20) return null
                eqBuilder.append(" $op ")
                val right = readExpr(prec + 1, depth + 1) ?: return null
                left = left.op(op, right) ?: return null
            }
            return left
        }

        val finalFrac = readExpr(1, 0) ?: return null
        if (idx != parts.size || ops == 0) return null
        val decimal = finalFrac.num.divide(finalFrac.den, 10, RoundingMode.HALF_UP)
        if (decimal.abs() >= limit) return null
        val exact = (decimal * finalFrac.den).compareTo(finalFrac.num) == 0
        return PhoneCalculation(eqBuilder.toString(), decimal, exact)
    }

    private enum class Dim { LENGTH, AREA, MASS, VOLUME, TEMP, SPEED, DURATION, STORAGE }
    private data class UnitDef(val dim: Dim, val label: String, val toBase: Double)

    private val unitMap: Map<String, UnitDef> = buildMap {
        fun putAll(def: UnitDef, vararg aliases: String) = aliases.forEach { put(it, def) }
        // Length (base: meter)
        putAll(UnitDef(Dim.LENGTH, "mm", 0.001), "mm", "millimeter", "millimeters", "millimetre", "millimetres")
        putAll(UnitDef(Dim.LENGTH, "cm", 0.01), "cm", "centimeter", "centimeters", "centimetre", "centimetres")
        putAll(UnitDef(Dim.LENGTH, "m", 1.0), "m", "meter", "meters", "metre", "metres")
        putAll(UnitDef(Dim.LENGTH, "km", 1000.0), "km", "kilometer", "kilometers", "kilometre", "kilometres")
        putAll(UnitDef(Dim.LENGTH, "in", 0.0254), "in", "inch", "inches")
        putAll(UnitDef(Dim.LENGTH, "ft", 0.3048), "ft", "foot", "feet")
        putAll(UnitDef(Dim.LENGTH, "yd", 0.9144), "yd", "yard", "yards")
        putAll(UnitDef(Dim.LENGTH, "mi", 1609.344), "mi", "mile", "miles")
        // Area (base: m2)
        putAll(UnitDef(Dim.AREA, "m²", 1.0), "m²", "m2", "sq m", "sqm", "square meter", "square meters")
        putAll(UnitDef(Dim.AREA, "sq ft", 0.09290304), "sq ft", "sqft", "ft²", "ft2", "square foot", "square feet")
        putAll(UnitDef(Dim.AREA, "acre", 4046.8564224), "acre", "acres")
        putAll(UnitDef(Dim.AREA, "hectares", 10000.0), "ha", "hectare", "hectares")
        // Mass (base: g)
        putAll(UnitDef(Dim.MASS, "mg", 0.001), "mg", "milligram", "milligrams")
        putAll(UnitDef(Dim.MASS, "g", 1.0), "g", "gram", "grams")
        putAll(UnitDef(Dim.MASS, "kg", 1000.0), "kg", "kilogram", "kilograms", "kilo", "kilos")
        putAll(UnitDef(Dim.MASS, "oz", 28.349523125), "oz", "ounce", "ounces")
        putAll(UnitDef(Dim.MASS, "lb", 453.59237), "lb", "lbs", "pound", "pounds")
        // Volume (base: ml)
        putAll(UnitDef(Dim.VOLUME, "ml", 1.0), "ml", "milliliter", "milliliters")
        putAll(UnitDef(Dim.VOLUME, "L", 1000.0), "l", "liter", "liters", "litre", "litres")
        putAll(UnitDef(Dim.VOLUME, "cup", 236.5882365), "cup", "cups")
        putAll(UnitDef(Dim.VOLUME, "pint", 473.176473), "pt", "pint", "pints")
        putAll(UnitDef(Dim.VOLUME, "US gal", 3785.411784), "gal", "gallon", "gallons", "us gallon", "us gallons")
        putAll(UnitDef(Dim.VOLUME, "imp gal", 4546.09), "imperial gallon", "imperial gallons")
        // Temperature (special)
        putAll(UnitDef(Dim.TEMP, "°C", 1.0), "c", "°c", "celsius", "centigrade")
        putAll(UnitDef(Dim.TEMP, "°F", 1.0), "f", "°f", "fahrenheit")
        putAll(UnitDef(Dim.TEMP, "K", 1.0), "k", "kelvin")
        // Speed (base: m/s)
        putAll(UnitDef(Dim.SPEED, "m/s", 1.0), "m/s", "mps")
        putAll(UnitDef(Dim.SPEED, "km/h", 1.0 / 3.6), "km/h", "kmh", "kph")
        putAll(UnitDef(Dim.SPEED, "mph", 0.44704), "mph")
        putAll(UnitDef(Dim.SPEED, "knots", 0.514444), "kt", "kts", "knot", "knots")
        // Duration (base: second)
        putAll(UnitDef(Dim.DURATION, "sec", 1.0), "s", "sec", "secs", "second", "seconds")
        putAll(UnitDef(Dim.DURATION, "min", 60.0), "min", "mins", "minute", "minutes")
        putAll(UnitDef(Dim.DURATION, "hr", 3600.0), "h", "hr", "hrs", "hour", "hours")
        putAll(UnitDef(Dim.DURATION, "days", 86400.0), "d", "day", "days")
        putAll(UnitDef(Dim.DURATION, "weeks", 604800.0), "wk", "wks", "week", "weeks")
        // Storage (base: byte; case-sensitive key handled carefully below)
        putAll(UnitDef(Dim.STORAGE, "B", 1.0), "bytes")
        putAll(UnitDef(Dim.STORAGE, "KB", 1e3), "kb", "kilobyte", "kilobytes")
        putAll(UnitDef(Dim.STORAGE, "MB", 1e6), "mb", "megabyte", "megabytes")
        putAll(UnitDef(Dim.STORAGE, "GB", 1e9), "gb", "gigabyte", "gigabytes")
        putAll(UnitDef(Dim.STORAGE, "TB", 1e12), "tb", "terabyte", "terabytes")
        putAll(UnitDef(Dim.STORAGE, "KiB", 1024.0), "kib")
        putAll(UnitDef(Dim.STORAGE, "MiB", 1048576.0), "mib")
        putAll(UnitDef(Dim.STORAGE, "GiB", 1073741824.0), "gib")
    }

    private fun lookupUnit(raw: String): UnitDef? {
        val trimmed = raw.trim()
        // Differentiate Mb (megabit) vs MB (megabyte)
        if (trimmed == "Mb") return UnitDef(Dim.STORAGE, "Mb", 125_000.0)
        if (trimmed == "Gb") return UnitDef(Dim.STORAGE, "Gb", 125_000_000.0)
        if (trimmed == "Kb") return UnitDef(Dim.STORAGE, "Kb", 125.0)
        return unitMap[trimmed.lowercase(Locale.ROOT)]
    }

    fun convertUnits(rawInput: String): String? {
        val clean = normalizeFullWidth(rawInput).trim()
            .trimEnd('?', '.', '!')
            .removePrefix("convert ")
            .trim()
        if (clean.length !in 4..100) return null

        // Compound height: "5 ft 8 in to cm"
        val heightMatch = Regex("""^(\d+(?:\.\d+)?)\s*(?:ft|feet)\s+(\d+(?:\.\d+)?)\s*(?:in|inches)\s+(?:to|in)\s+([a-zA-Z°²/ ]+)$""", RegexOption.IGNORE_CASE)
            .find(clean)
        if (heightMatch != null) {
            val feet = heightMatch.groupValues[1].toDoubleOrNull() ?: return null
            val inches = heightMatch.groupValues[2].toDoubleOrNull() ?: return null
            val target = lookupUnit(heightMatch.groupValues[3]) ?: return null
            if (target.dim != Dim.LENGTH) return null
            val meters = (feet * 12.0 + inches) * 0.0254
            val out = BigDecimal.valueOf(meters / target.toBase).setScale(4, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()
            return "$feet ft $inches in ≈ $out ${target.label}"
        }

        val m = Regex("""^([+-]?\d+(?:\.\d+)?)\s*([a-zA-Z°²/ ]+?)\s+(?:to|into|in)\s+([a-zA-Z°²/ ]+)$""", RegexOption.IGNORE_CASE)
            .find(clean) ?: return null
        val amount = m.groupValues[1].toDoubleOrNull() ?: return null
        val fromDef = lookupUnit(m.groupValues[2]) ?: return null
        val toDef = lookupUnit(m.groupValues[3]) ?: return null
        if (fromDef.dim != toDef.dim) return null

        val converted = if (fromDef.dim == Dim.TEMP) {
            val celsius = when (fromDef.label) {
                "°C" -> amount
                "°F" -> (amount - 32.0) * 5.0 / 9.0
                else -> amount - 273.15
            }
            when (toDef.label) {
                "°C" -> celsius
                "°F" -> celsius * 9.0 / 5.0 + 32.0
                else -> celsius + 273.15
            }
        } else {
            (amount * fromDef.toBase) / toDef.toBase
        }
        val rounded = BigDecimal.valueOf(converted).setScale(4, RoundingMode.HALF_UP).stripTrailingZeros()
        val exact = kotlin.math.abs(converted - rounded.toDouble()) < 1e-9
        val inputStr = BigDecimal.valueOf(amount).stripTrailingZeros().toPlainString()
        val sym = if (exact) "=" else "≈"
        return "$inputStr ${fromDef.label} $sym ${rounded.toPlainString()} ${toDef.label}"
    }

    private val cityZones = mapOf(
        "utc" to "UTC", "gmt" to "UTC",
        "london" to "Europe/London", "paris" to "Europe/Paris", "berlin" to "Europe/Berlin",
        "zurich" to "Europe/Zurich", "madrid" to "Europe/Madrid", "rome" to "Europe/Rome",
        "amsterdam" to "Europe/Amsterdam", "dublin" to "Europe/Dublin", "lisbon" to "Europe/Lisbon",
        "moscow" to "Europe/Moscow", "istanbul" to "Europe/Istanbul",
        "dubai" to "Asia/Dubai", "riyadh" to "Asia/Riyadh", "doha" to "Asia/Qatar",
        "mumbai" to "Asia/Kolkata", "delhi" to "Asia/Kolkata", "new delhi" to "Asia/Kolkata",
        "chennai" to "Asia/Kolkata", "bengaluru" to "Asia/Kolkata", "bangalore" to "Asia/Kolkata",
        "hyderabad" to "Asia/Kolkata", "kolkata" to "Asia/Kolkata", "india" to "Asia/Kolkata",
        "colombo" to "Asia/Colombo", "dhaka" to "Asia/Dhaka", "kathmandu" to "Asia/Kathmandu",
        "bangkok" to "Asia/Bangkok", "jakarta" to "Asia/Jakarta", "singapore" to "Asia/Singapore",
        "kuala lumpur" to "Asia/Kuala_Lumpur", "manila" to "Asia/Manila",
        "beijing" to "Asia/Shanghai", "shanghai" to "Asia/Shanghai", "shenzhen" to "Asia/Shanghai",
        "hong kong" to "Asia/Hong_Kong", "taipei" to "Asia/Taipei",
        "tokyo" to "Asia/Tokyo", "osaka" to "Asia/Tokyo", "seoul" to "Asia/Seoul",
        "sydney" to "Australia/Sydney", "melbourne" to "Australia/Melbourne", "auckland" to "Pacific/Auckland",
        "new york" to "America/New_York", "nyc" to "America/New_York", "boston" to "America/New_York",
        "miami" to "America/New_York", "atlanta" to "America/New_York", "toronto" to "America/Toronto",
        "chicago" to "America/Chicago", "dallas" to "America/Chicago", "mexico city" to "America/Mexico_City",
        "denver" to "America/Denver", "phoenix" to "America/Phoenix",
        "los angeles" to "America/Los_Angeles", "la" to "America/Los_Angeles",
        "san francisco" to "America/Los_Angeles", "seattle" to "America/Los_Angeles",
        "vancouver" to "America/Vancouver", "honolulu" to "Pacific/Honolulu",
        "sao paulo" to "America/Sao_Paulo", "buenos aires" to "America/Argentina/Buenos_Aires",
        "cairo" to "Africa/Cairo", "johannesburg" to "Africa/Johannesburg", "lagos" to "Africa/Lagos",
        "nairobi" to "Africa/Nairobi"
    )

    private fun resolveZone(raw: String): Pair<String, ZoneId>? {
        val clean = raw.trim().lowercase(Locale.ROOT)
        val mappedId = cityZones[clean] ?: raw.trim().takeIf { it.contains('/') }
        if (mappedId == null) return null
        val zone = runCatching { ZoneId.of(mappedId) }.getOrNull() ?: return null
        val pretty = clean.split(' ').joinToString(" ") { w -> w.replaceFirstChar { it.uppercase() } }
            .let { if (clean == "utc" || clean == "gmt" || clean == "nyc" || clean == "la") clean.uppercase() else it }
        return pretty to zone
    }

    fun worldClockAnswer(rawInput: String, now: Instant = Instant.now(), locale: Locale = Locale.getDefault()): String? {
        val clean = rawInput.trim().trimEnd('?', '.', '!')
        // 1) "What time is it in Tokyo" / "Time in America/Toronto" / "UTC time"
        val currentMatch = Regex(
            """^(?:what(?:'s|\s+is)?\s+(?:the\s+)?time(?:\s+is\s+it)?\s+in|time\s+in|current\s+time\s+in)\s+(.+)$""",
            RegexOption.IGNORE_CASE
        ).find(clean)
        if (currentMatch != null) {
            val (cityName, zone) = resolveZone(currentMatch.groupValues[1]) ?: return null
            val zdt = now.atZone(zone)
            val timeStr = zdt.format(DateTimeFormatter.ofPattern("HH:mm (EEE, MMM d)", locale))
            val offsetStr = zdt.offset.id.let { if (it == "Z") "UTC" else "UTC$it" }
            return "$cityName: $timeStr • $offsetStr"
        }
        if (clean.equals("utc time", ignoreCase = true)) {
            val zdt = now.atZone(ZoneId.of("UTC"))
            return "UTC: ${zdt.format(DateTimeFormatter.ofPattern("HH:mm (EEE, MMM d)", locale))}"
        }

        // 2) Meeting comparison: "9 am in Vancouver to Tokyo" or "2026-05-18 09:30 London to New York"
        val meetMatch = Regex(
            """^(?:(\d{4}-\d{2}-\d{2})\s+)?(\d{1,2})(?::(\d{2}))?\s*(am|pm)?\s+(?:in\s+)?(.+?)\s+(?:to|in)\s+(.+)$""",
            RegexOption.IGNORE_CASE
        ).find(clean)
        if (meetMatch != null) {
            val dateGroup = meetMatch.groupValues[1]
            var hour = meetMatch.groupValues[2].toIntOrNull() ?: return null
            val minute = meetMatch.groupValues[3].toIntOrNull() ?: 0
            val ampm = meetMatch.groupValues[4].lowercase(Locale.ROOT)
            val (fromName, fromZone) = resolveZone(meetMatch.groupValues[5]) ?: return null
            val (toName, toZone) = resolveZone(meetMatch.groupValues[6]) ?: return null
            if (minute !in 0..59) return null
            if (ampm == "pm" && hour in 1..11) hour += 12
            if (ampm == "am" && hour == 12) hour = 0
            if (hour !in 0..23) return null

            val date = if (dateGroup.isNotEmpty()) {
                runCatching { LocalDate.parse(dateGroup) }.getOrNull() ?: return null
            } else {
                now.atZone(fromZone).toLocalDate()
            }
            val srcZdt = ZonedDateTime.of(LocalDateTime.of(date, LocalTime.of(hour, minute)), fromZone)
            val dstZdt = srcZdt.withZoneSameInstant(toZone)
            val fmt = DateTimeFormatter.ofPattern("HH:mm (EEE, MMM d)", locale)
            return "$fromName ${srcZdt.format(fmt)} → $toName ${dstZdt.format(fmt)}"
        }
        return null
    }

    fun mathOrClockAnswer(rawInput: String): String? =
        convertUnits(rawInput)
            ?: calculate(rawInput)?.formatted()
            ?: worldClockAnswer(rawInput)

    fun parseTimerSeconds(rawInput: String): Int? {
        val clean = normalizeFullWidth(rawInput).trim().lowercase(Locale.ROOT).trimEnd('.', '!', '?')
        if (!clean.contains("timer") && !clean.contains("countdown") && !clean.contains("alarm")) return null
        if (clean.contains("half an hour") || clean.contains("half hour")) return 1800

        val match = Regex("""(\d+|one|two|three|four|five|six|seven|eight|nine|ten|fifteen|twenty|twenty[- ]five|thirty|forty[- ]five|sixty)\s*(seconds?|secs?|s|minutes?|mins?|m|hours?|hrs?|h)\b""")
            .find(clean) ?: return null
        val qtyStr = match.groupValues[1].replace("-", " ")
        val qty = when (qtyStr) {
            "twenty five" -> 25
            "forty five" -> 45
            else -> qtyStr.toIntOrNull() ?: numberWords[qtyStr]?.toIntOrNull()
        } ?: return null
        if (qty <= 0) return null
        val unit = match.groupValues[2]
        val sec = when {
            unit.startsWith("h") -> qty * 3600
            unit.startsWith("m") -> qty * 60
            else -> qty
        }
        return sec.takeIf { it in 1..86400 }
    }

    fun deviceStatusAnswer(context: Context, rawInput: String): String? {
        val q = rawInput.trim().trimEnd('?', '.', '!').lowercase(Locale.ROOT)
            .replace("’", "'").replace("what's ", "what is ")
        return when {
            q in setOf("battery", "battery level", "battery percentage", "what is my battery level", "how much battery is left", "how much battery do i have left") -> {
                val battery = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return null
                val level = battery.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                val scale = battery.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
                if (level < 0 || scale <= 0) return null
                val pct = ((level * 100L + scale / 2) / scale).toInt()
                "Battery is at $pct%."
            }
            q in setOf("charging status", "is my phone charging", "is it charging", "am i charging") -> {
                val battery = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return null
                when (battery.getIntExtra(BatteryManager.EXTRA_STATUS, -1)) {
                    BatteryManager.BATTERY_STATUS_CHARGING -> "Yes, your phone is charging."
                    BatteryManager.BATTERY_STATUS_FULL -> "Your battery is full."
                    else -> "No, your phone is not charging."
                }
            }
            q in setOf("free space", "free storage", "available storage", "how much storage is free", "how much space is left") -> {
                val avail = runCatching { StatFs(Environment.getDataDirectory().path).availableBytes }.getOrNull() ?: return null
                "Available internal storage: ${Formatter.formatFileSize(context, avail)}."
            }
            q in setOf("uptime", "phone uptime", "time since boot") -> {
                val sec = SystemClock.elapsedRealtime() / 1000
                val hrs = sec / 3600
                val mins = (sec % 3600) / 60
                "Phone uptime: ${hrs}h ${mins}m."
            }
            q in setOf("android version", "what is my android version", "what android version am i running") -> {
                "Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})."
            }
            q in setOf("time", "current time", "local time", "what time is it", "what time is it now") -> {
                "Current local time is ${DateFormat.getTimeFormat(context).format(java.util.Date())}."
            }
            q in setOf("date", "today's date", "what is today's date", "what date is it", "what day is it today") -> {
                val date = LocalDate.now().format(DateTimeFormatter.ofLocalizedDate(FormatStyle.FULL).withLocale(Locale.getDefault()))
                "Today is $date."
            }
            else -> null
        }
    }

    data class SystemDestination(val label: String, val keywords: List<String>, val action: String)

    val SYSTEM_DESTINATIONS = listOf(
        SystemDestination("Wi-Fi Settings", listOf("wifi", "wi-fi", "wireless network"), Settings.ACTION_WIFI_SETTINGS),
        SystemDestination("Network & Internet", listOf("network settings", "internet settings", "mobile data"), Settings.ACTION_WIRELESS_SETTINGS),
        SystemDestination("Bluetooth Settings", listOf("bluetooth"), Settings.ACTION_BLUETOOTH_SETTINGS),
        SystemDestination("Display Settings", listOf("display", "brightness", "screen settings"), Settings.ACTION_DISPLAY_SETTINGS),
        SystemDestination("Sound Settings", listOf("sound", "volume", "ringtone"), Settings.ACTION_SOUND_SETTINGS),
        SystemDestination("Battery Settings", listOf("battery settings", "battery saver", "power saving"), Settings.ACTION_BATTERY_SAVER_SETTINGS),
        SystemDestination("Storage Settings", listOf("storage settings", "storage usage"), Settings.ACTION_INTERNAL_STORAGE_SETTINGS),
        SystemDestination("Apps Settings", listOf("apps settings", "app settings", "manage apps", "application"), Settings.ACTION_APPLICATION_SETTINGS),
        SystemDestination("Accessibility Settings", listOf("accessibility"), Settings.ACTION_ACCESSIBILITY_SETTINGS),
        SystemDestination("Location Settings", listOf("location settings", "gps"), Settings.ACTION_LOCATION_SOURCE_SETTINGS),
        SystemDestination("Security Settings", listOf("security settings", "screen lock"), Settings.ACTION_SECURITY_SETTINGS),
        SystemDestination("Privacy Settings", listOf("privacy settings"), Settings.ACTION_PRIVACY_SETTINGS),
        SystemDestination("Date & Time Settings", listOf("date and time", "date settings", "time settings"), Settings.ACTION_DATE_SETTINGS),
        SystemDestination("Language Settings", listOf("language", "locale", "keyboard settings"), Settings.ACTION_LOCALE_SETTINGS),
        SystemDestination("Notifications Settings", listOf("notification settings", "notifications"), Settings.ACTION_ALL_APPS_NOTIFICATION_SETTINGS),
        SystemDestination("Alarms", listOf("alarms", "alarm", "my alarms"), AlarmClock.ACTION_SHOW_ALARMS),
        SystemDestination("All Settings", listOf("phone settings", "system settings", "open settings"), Settings.ACTION_SETTINGS)
    )

    fun wantsEmailDraft(text: String): Boolean =
        Regex("""^(?:please\s+)?(?:draft|write|compose)\s+(?:a\s+|an\s+|short\s+|warm\s+|quick\s+)*e?-?mail\b""", RegexOption.IGNORE_CASE)
            .containsMatchIn(text.trim())

    fun findSystemDestination(rawInput: String): SystemDestination? {
        val clean = rawInput.trim().lowercase(Locale.ROOT)
        val hasOpenVerb = clean.startsWith("open ") || clean.startsWith("go to ") ||
            clean.startsWith("show ") || clean.startsWith("pull up ") || clean.startsWith("take me to ")
        if (!hasOpenVerb && !clean.contains("settings") && !clean.contains("alarms")) return null
        // Exclude multi-step instructions so Agent Mode handles compound commands like "Open Settings and turn on X"
        if (clean.contains(" and ") && !clean.contains("date and time") && !clean.contains("network and internet")) {
            return null
        }
        return SYSTEM_DESTINATIONS.firstOrNull { dest ->
            dest.keywords.any { kw -> clean.contains(kw) }
        }
    }

    fun tryLocalTool(context: Context, rawInput: String): LocalToolResult? {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) return null

        // 1) Math / Unit conversion / World Clock (0ms)
        mathOrClockAnswer(trimmed)?.let { ans ->
            return LocalToolResult.Answer(
                title = "Instant Calculation",
                text = ans,
                spoken = ans
            )
        }

        // 2) Device status ("battery", "free storage", "time", "date")
        deviceStatusAnswer(context, trimmed)?.let { ans ->
            return LocalToolResult.Answer(
                title = "Device Info",
                text = ans,
                spoken = ans
            )
        }

        // 3) Timer ("Set a timer for 5 minutes")
        parseTimerSeconds(trimmed)?.let { sec ->
            return LocalToolResult.Timer(totalSeconds = sec, label = "Timer")
        }

        // 4) Email draft ("Draft an email asking Jo...")
        if (wantsEmailDraft(trimmed)) {
            return LocalToolResult.EmailDraftRequest(trimmed)
        }

        // 5) Map search ("Search maps for Tide Park")
        val mapMatch = Regex("""^(?:search\s+maps?\s+for|find\s+place|maps\s+search)\s+(.+)$""", RegexOption.IGNORE_CASE)
            .find(trimmed)
        if (mapMatch != null && !mapMatch.groupValues[1].contains(" then ", ignoreCase = true)) {
            val place = mapMatch.groupValues[1].trim()
            if (place.isNotEmpty()) return LocalToolResult.MapSearch(place)
        }

        // 6) Calendar date ("Open calendar on 2026-05-18")
        val calMatch = Regex("""^open\s+calendar(?:\s+on)?\s+(\d{4}-\d{2}-\d{2})$""", RegexOption.IGNORE_CASE)
            .find(trimmed)
        if (calMatch != null) {
            val d = runCatching { LocalDate.parse(calMatch.groupValues[1]) }.getOrNull()
            if (d != null) {
                val millis = d.atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
                return LocalToolResult.CalendarDate(millis, d.toString())
            }
        }

        // 7) System Settings destination (single destination)
        findSystemDestination(trimmed)?.let { dest ->
            val intent = Intent(dest.action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            return LocalToolResult.AppOrSettings(dest.label, intent)
        }

        // 8) Simple single-app launch ("Open Instagram") — only when single target (not multi-step like "Open Clock and go to Stopwatch")
        val openMatch = Regex("""^(?:please\s+)?open\s+(?:the\s+)?(.+?)(?:\s+app)?[.!?]*$""", RegexOption.IGNORE_CASE)
            .find(trimmed)
        if (openMatch != null) {
            val targetRaw = openMatch.groupValues[1].trim()
            val isMultiStep = targetRaw.contains(" and ", ignoreCase = true) ||
                targetRaw.contains(" then ", ignoreCase = true) ||
                targetRaw.contains("->", ignoreCase = true)
            if (!isMultiStep) {
                val app = resolveLauncherApp(context, targetRaw)
                if (app != null) {
                    val launch = context.packageManager.getLaunchIntentForPackage(app.packageName)
                        ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    if (launch != null) {
                        return LocalToolResult.AppOrSettings(app.label, launch, app.packageName)
                    }
                }
            }
        }

        return null
    }

    data class InstalledApp(val label: String, val packageName: String)

    @Volatile private var cachedApps: List<InstalledApp>? = null
    @Volatile private var cachedAppsAtMs: Long = 0L

    fun listInstalledApps(context: Context): List<InstalledApp> {
        val now = System.currentTimeMillis()
        cachedApps?.takeIf { now - cachedAppsAtMs < 30_000L }?.let { return it }
        val pm = context.packageManager
        val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val activities = runCatching { pm.queryIntentActivities(mainIntent, PackageManager.MATCH_ALL) }
            .getOrDefault(emptyList())
        return activities.mapNotNull { info ->
            val label = info.loadLabel(pm)?.toString()?.trim().orEmpty()
            val pkg = info.activityInfo?.packageName.orEmpty()
            if (label.isNotEmpty() && pkg.isNotEmpty() && pkg != context.packageName) {
                InstalledApp(label, pkg)
            } else null
        }.distinctBy { it.packageName }.sortedBy { it.label.lowercase(Locale.ROOT) }
            .also {
                cachedApps = it
                cachedAppsAtMs = now
            }
    }

    fun resolveLauncherApp(context: Context, query: String): InstalledApp? {
        val clean = normalizeSearchKey(query)
        if (clean.isEmpty()) return null
        val apps = listInstalledApps(context)
        return apps.firstOrNull { normalizeSearchKey(it.label) == clean }
            ?: apps.firstOrNull { normalizeSearchKey(it.label).contains(clean) }
            ?: apps.firstOrNull { normalizeSearchKey(it.packageName).contains(clean) }
    }

    private fun normalizeSearchKey(text: String): String =
        Normalizer.normalize(text, Normalizer.Form.NFKC).lowercase(Locale.ROOT).trim()

    fun launchSystemTimerIntent(context: Context, seconds: Int, label: String): Boolean {
        val intent = Intent(AlarmClock.ACTION_SET_TIMER)
            .putExtra(AlarmClock.EXTRA_LENGTH, seconds)
            .putExtra(AlarmClock.EXTRA_MESSAGE, label.ifBlank { "Luna Timer" })
            .putExtra(AlarmClock.EXTRA_SKIP_UI, false)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching {
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    fun launchMapSearchIntent(context: Context, query: String): Boolean {
        val uri = Uri.parse("geo:0,0?q=${Uri.encode(query)}")
        val intent = Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching { context.startActivity(intent); true }.getOrDefault(false)
    }

    fun launchCalendarDateIntent(context: Context, epochMillis: Long): Boolean {
        val uri = CalendarContract.CONTENT_URI.buildUpon().appendPath("time").appendPath(epochMillis.toString()).build()
        val intent = Intent(Intent.ACTION_VIEW).setData(uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching { context.startActivity(intent); true }.getOrDefault(false)
    }

    fun launchEmailIntent(context: Context, subject: String, body: String): Boolean {
        val intent = Intent(Intent.ACTION_SENDTO).apply {
            data = Uri.parse("mailto:")
            putExtra(Intent.EXTRA_SUBJECT, subject)
            putExtra(Intent.EXTRA_TEXT, body)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching { context.startActivity(intent); true }.getOrDefault(false)
    }
}

/**
 * Freedive-style PROCESS_TEXT popup ("Luna Math"): select math, unit conversions, or world-clock
 * text inside any Android app to get an instant local answer card without switching away.
 */
class LunaProcessTextActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val selected = intent?.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString().orEmpty().trim()
        val answer = PhoneToolsEngine.mathOrClockAnswer(selected)
            ?: PhoneToolsEngine.deviceStatusAnswer(this, selected)

        setContent {
            val clipboard = LocalClipboardManager.current
            MaterialTheme(colorScheme = darkColorScheme()) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(24.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Surface(
                        shape = RoundedCornerShape(24.dp),
                        color = Color(0xFF101522),
                        border = BorderStroke(1.dp, Color(0xFF22D3EE).copy(alpha = 0.4f)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(20.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Text(
                                text = "Luna Instant Answer",
                                style = MaterialTheme.typography.labelLarge,
                                color = Color(0xFF22D3EE),
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = selected.ifBlank { "No text selected" },
                                style = MaterialTheme.typography.bodySmall,
                                color = Color.White.copy(alpha = 0.65f)
                            )
                            Text(
                                text = answer ?: "Unsupported expression. Try arithmetic (18 × 4), percentages (15% of 80), units (5 miles to km), or world clock (9 am in NYC to Tokyo).",
                                style = MaterialTheme.typography.titleMedium,
                                color = Color.White,
                                fontWeight = FontWeight.Medium
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.End
                            ) {
                                if (answer != null) {
                                    TextButton(
                                        onClick = { clipboard.setText(AnnotatedString(answer)) }
                                    ) {
                                        Text("Copy", color = Color(0xFF22D3EE))
                                    }
                                }
                                Button(onClick = { finish() }) {
                                    Text("Close")
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
