package com.nexustools.kphp.runtime.stdlib

import com.nexustools.knode.modules.crypto.KNodeCrypto
import com.nexustools.kphp.runtime.PhpEngine
import com.nexustools.kphp.runtime.PhpError
import com.nexustools.kphp.runtime.PhpFunction
import com.nexustools.kphp.runtime.PhpValue
import com.nexustools.kphp.runtime.PhpValueError
import kotlin.math.PI
import kotlin.math.E
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.asin
import kotlin.math.atan
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.cosh
import kotlin.math.exp
import kotlin.math.expm1
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.ln1p
import kotlin.math.log
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sinh
import kotlin.math.sqrt
import kotlin.math.tan
import kotlin.math.tanh
import kotlin.math.truncate

/**
 * Complete PHP 8.5 mathematical stdlib including all 4 PHP rounding modes, trigonometric,
 * logarithmic, radix conversion, `intdiv`/`fmod`/`fdiv`, and cryptographic `random_int`/`random_bytes`.
 */
object MathStdlib {
    const val PHP_ROUND_HALF_UP: Int = 1
    const val PHP_ROUND_HALF_DOWN: Int = 2
    const val PHP_ROUND_HALF_EVEN: Int = 3
    const val PHP_ROUND_HALF_ODD: Int = 4
    const val MT_RAND_MAX: Long = 2147483647L

    val functions: List<PhpFunction> = listOf(
        PhpFunction("abs") { _, args ->
            val v = args.getOrNull(0)?.get() ?: PhpValue.PhpInt(0L)
            when (v) {
                is PhpValue.PhpInt -> if (v.value == Long.MIN_VALUE) PhpValue.PhpFloat(-(v.value.toDouble())) else PhpValue.PhpInt(abs(v.value))
                is PhpValue.PhpFloat -> PhpValue.PhpFloat(abs(v.value))
                is PhpValue.PhpString -> {
                    val d = v.parseLeadingDouble()
                    if (v.asUtf8String().contains('.')) PhpValue.PhpFloat(abs(d)) else PhpValue.PhpInt(abs(v.toPhpInt()))
                }
                else -> PhpValue.PhpInt(abs(v.toPhpInt()))
            }
        },
        PhpFunction("floor") { _, args ->
            PhpValue.PhpFloat(floor((args.getOrNull(0)?.get() ?: PhpValue.PhpInt(0L)).toPhpFloat()))
        },
        PhpFunction("ceil") { _, args ->
            PhpValue.PhpFloat(ceil((args.getOrNull(0)?.get() ?: PhpValue.PhpInt(0L)).toPhpFloat()))
        },
        PhpFunction("round") { _, args ->
            val num = (args.getOrNull(0)?.get() ?: PhpValue.PhpInt(0L)).toPhpFloat()
            val precision = args.getOrNull(1)?.get()?.toPhpInt()?.toInt() ?: 0
            val mode = args.getOrNull(2)?.get()?.toPhpInt()?.toInt() ?: PHP_ROUND_HALF_UP
            PhpValue.PhpFloat(roundPhp(num, precision, mode))
        },
        PhpFunction("min") { _, args ->
            val candidates = flattenVariadicValues(args.map { it.get() })
            if (candidates.isEmpty()) throw PhpValueError("min(): Argument #1 (\$value) must contain at least one element")
            var best = candidates[0]
            for (i in 1 until candidates.size) {
                if (candidates[i].phpCompare(best) < 0) best = candidates[i]
            }
            best
        },
        PhpFunction("max") { _, args ->
            val candidates = flattenVariadicValues(args.map { it.get() })
            if (candidates.isEmpty()) throw PhpValueError("max(): Argument #1 (\$value) must contain at least one element")
            var best = candidates[0]
            for (i in 1 until candidates.size) {
                if (candidates[i].phpCompare(best) > 0) best = candidates[i]
            }
            best
        },
        PhpFunction("pow") { ctx, args ->
            val base = args.getOrNull(0)?.get() ?: PhpValue.PhpInt(0L)
            val exp = args.getOrNull(1)?.get() ?: PhpValue.PhpInt(0L)
            ctx.pow(base, exp)
        },
        PhpFunction("sqrt") { _, args ->
            PhpValue.PhpFloat(sqrt((args.getOrNull(0)?.get() ?: PhpValue.PhpInt(0L)).toPhpFloat()))
        },
        PhpFunction("exp") { _, args ->
            PhpValue.PhpFloat(exp((args.getOrNull(0)?.get() ?: PhpValue.PhpInt(0L)).toPhpFloat()))
        },
        PhpFunction("expm1") { _, args ->
            PhpValue.PhpFloat(expm1((args.getOrNull(0)?.get() ?: PhpValue.PhpInt(0L)).toPhpFloat()))
        },
        PhpFunction("log") { _, args ->
            val num = (args.getOrNull(0)?.get() ?: PhpValue.PhpInt(0L)).toPhpFloat()
            val baseArg = args.getOrNull(1)?.get()
            val res = if (baseArg == null || baseArg is PhpValue.PhpNull) {
                ln(num)
            } else {
                val base = baseArg.toPhpFloat()
                if (base <= 0.0 || base == 1.0) throw PhpValueError("log(): Argument #2 (\$base) must be greater than 0 and not equal to 1")
                log(num, base)
            }
            PhpValue.PhpFloat(res)
        },
        PhpFunction("log10") { _, args ->
            PhpValue.PhpFloat(log10((args.getOrNull(0)?.get() ?: PhpValue.PhpInt(0L)).toPhpFloat()))
        },
        PhpFunction("log1p") { _, args ->
            PhpValue.PhpFloat(ln1p((args.getOrNull(0)?.get() ?: PhpValue.PhpInt(0L)).toPhpFloat()))
        },
        PhpFunction("hypot") { _, args ->
            val x = (args.getOrNull(0)?.get() ?: PhpValue.PhpInt(0L)).toPhpFloat()
            val y = (args.getOrNull(1)?.get() ?: PhpValue.PhpInt(0L)).toPhpFloat()
            PhpValue.PhpFloat(hypot(x, y))
        },
        PhpFunction("sin") { _, args ->
            PhpValue.PhpFloat(sin((args.getOrNull(0)?.get() ?: PhpValue.PhpInt(0L)).toPhpFloat()))
        },
        PhpFunction("cos") { _, args ->
            PhpValue.PhpFloat(cos((args.getOrNull(0)?.get() ?: PhpValue.PhpInt(0L)).toPhpFloat()))
        },
        PhpFunction("tan") { _, args ->
            PhpValue.PhpFloat(tan((args.getOrNull(0)?.get() ?: PhpValue.PhpInt(0L)).toPhpFloat()))
        },
        PhpFunction("asin") { _, args ->
            PhpValue.PhpFloat(asin((args.getOrNull(0)?.get() ?: PhpValue.PhpInt(0L)).toPhpFloat()))
        },
        PhpFunction("acos") { _, args ->
            PhpValue.PhpFloat(acos((args.getOrNull(0)?.get() ?: PhpValue.PhpInt(0L)).toPhpFloat()))
        },
        PhpFunction("atan") { _, args ->
            PhpValue.PhpFloat(atan((args.getOrNull(0)?.get() ?: PhpValue.PhpInt(0L)).toPhpFloat()))
        },
        PhpFunction("atan2") { _, args ->
            val y = (args.getOrNull(0)?.get() ?: PhpValue.PhpInt(0L)).toPhpFloat()
            val x = (args.getOrNull(1)?.get() ?: PhpValue.PhpInt(0L)).toPhpFloat()
            PhpValue.PhpFloat(atan2(y, x))
        },
        PhpFunction("sinh") { _, args ->
            PhpValue.PhpFloat(sinh((args.getOrNull(0)?.get() ?: PhpValue.PhpInt(0L)).toPhpFloat()))
        },
        PhpFunction("cosh") { _, args ->
            PhpValue.PhpFloat(cosh((args.getOrNull(0)?.get() ?: PhpValue.PhpInt(0L)).toPhpFloat()))
        },
        PhpFunction("tanh") { _, args ->
            PhpValue.PhpFloat(tanh((args.getOrNull(0)?.get() ?: PhpValue.PhpInt(0L)).toPhpFloat()))
        },
        PhpFunction("deg2rad") { _, args ->
            PhpValue.PhpFloat(((args.getOrNull(0)?.get() ?: PhpValue.PhpInt(0L)).toPhpFloat() * PI) / 180.0)
        },
        PhpFunction("rad2deg") { _, args ->
            PhpValue.PhpFloat(((args.getOrNull(0)?.get() ?: PhpValue.PhpInt(0L)).toPhpFloat() * 180.0) / PI)
        },
        PhpFunction("pi") { _, _ -> PhpValue.PhpFloat(PI) },
        PhpFunction("rand") { _, args ->
            randomRange(args.getOrNull(0)?.get(), args.getOrNull(1)?.get())
        },
        PhpFunction("mt_rand") { _, args ->
            randomRange(args.getOrNull(0)?.get(), args.getOrNull(1)?.get())
        },
        PhpFunction("srand") { _, _ -> PhpValue.PhpNull },
        PhpFunction("mt_srand") { _, _ -> PhpValue.PhpNull },
        PhpFunction("getrandmax") { _, _ -> PhpValue.PhpInt(MT_RAND_MAX) },
        PhpFunction("mt_getrandmax") { _, _ -> PhpValue.PhpInt(MT_RAND_MAX) },
        PhpFunction("random_int") { _, args ->
            val min = args.getOrNull(0)?.get()?.toPhpInt()
                ?: throw PhpValueError("random_int() expects 2 arguments")
            val max = args.getOrNull(1)?.get()?.toPhpInt()
                ?: throw PhpValueError("random_int() expects 2 arguments")
            if (min > max) {
                throw PhpValueError("random_int(): Argument #1 (\$min) must be less than or equal to argument #2 (\$max)")
            }
            if (min == max) return@PhpFunction PhpValue.PhpInt(min)
            val range = max.toULong() - min.toULong() + 1uL
            if (range <= Int.MAX_VALUE.toULong()) {
                PhpValue.PhpInt(min + KNodeCrypto.randomInt(0, range.toInt()).toLong())
            } else {
                val bytes = KNodeCrypto.randomBytes(8).toByteArray()
                var raw = 0uL
                for (b in bytes) raw = (raw shl 8) or (b.toUByte().toULong())
                val offset = if (range == 0uL) raw else raw % range
                PhpValue.PhpInt((min.toULong() + offset).toLong())
            }
        },
        PhpFunction("random_bytes") { _, args ->
            val length = args.getOrNull(0)?.get()?.toPhpInt()?.toInt() ?: 0
            if (length < 1) throw PhpValueError("random_bytes(): Argument #1 (\$length) must be greater than 0")
            PhpValue.PhpString.fromBytes(KNodeCrypto.randomBytes(length).toByteArray())
        },
        PhpFunction("base_convert") { ctx, args ->
            val numStr = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            val fromBase = args.getOrNull(1)?.get()?.toPhpInt()?.toInt() ?: 10
            val toBase = args.getOrNull(2)?.get()?.toPhpInt()?.toInt() ?: 10
            if (fromBase !in 2..36) throw PhpValueError("base_convert(): Argument #2 (\$from_base) must be between 2 and 36")
            if (toBase !in 2..36) throw PhpValueError("base_convert(): Argument #3 (\$to_base) must be between 2 and 36")
            val parsed = parseUnsignedRadix(numStr, fromBase)
            PhpValue.PhpString.fromString(parsed.toString(toBase))
        },
        PhpFunction("decbin") { _, args ->
            val n = args.getOrNull(0)?.get()?.toPhpInt() ?: 0L
            PhpValue.PhpString.fromString(n.toULong().toString(2))
        },
        PhpFunction("bindec") { ctx, args ->
            val s = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            PhpValue.PhpInt(parseUnsignedRadix(s, 2).toLong())
        },
        PhpFunction("dechex") { _, args ->
            val n = args.getOrNull(0)?.get()?.toPhpInt() ?: 0L
            PhpValue.PhpString.fromString(n.toULong().toString(16))
        },
        PhpFunction("hexdec") { ctx, args ->
            val s = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            PhpValue.PhpInt(parseUnsignedRadix(s, 16).toLong())
        },
        PhpFunction("decoct") { _, args ->
            val n = args.getOrNull(0)?.get()?.toPhpInt() ?: 0L
            PhpValue.PhpString.fromString(n.toULong().toString(8))
        },
        PhpFunction("octdec") { ctx, args ->
            val s = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            PhpValue.PhpInt(parseUnsignedRadix(s, 8).toLong())
        },
        PhpFunction("is_nan") { _, args ->
            PhpValue.PhpBool.of((args.getOrNull(0)?.get() ?: PhpValue.PhpInt(0L)).toPhpFloat().isNaN())
        },
        PhpFunction("is_finite") { _, args ->
            PhpValue.PhpBool.of((args.getOrNull(0)?.get() ?: PhpValue.PhpInt(0L)).toPhpFloat().isFinite())
        },
        PhpFunction("is_infinite") { _, args ->
            PhpValue.PhpBool.of((args.getOrNull(0)?.get() ?: PhpValue.PhpInt(0L)).toPhpFloat().isInfinite())
        },
        PhpFunction("intdiv") { _, args ->
            val dividend = args.getOrNull(0)?.get()?.toPhpInt() ?: 0L
            val divisor = args.getOrNull(1)?.get()?.toPhpInt() ?: 0L
            if (divisor == 0L) throw PhpError("Division by zero")
            if (dividend == Long.MIN_VALUE && divisor == -1L) throw PhpError("Division of PHP_INT_MIN by -1 is not an integer")
            PhpValue.PhpInt(dividend / divisor)
        },
        PhpFunction("fmod") { _, args ->
            val x = (args.getOrNull(0)?.get() ?: PhpValue.PhpInt(0L)).toPhpFloat()
            val y = (args.getOrNull(1)?.get() ?: PhpValue.PhpInt(0L)).toPhpFloat()
            PhpValue.PhpFloat(x % y)
        },
        PhpFunction("fdiv") { _, args ->
            val x = (args.getOrNull(0)?.get() ?: PhpValue.PhpInt(0L)).toPhpFloat()
            val y = (args.getOrNull(1)?.get() ?: PhpValue.PhpInt(0L)).toPhpFloat()
            PhpValue.PhpFloat(x / y)
        }
    )

    fun register(engine: PhpEngine) {
        val ln2 = ln(2.0)
        val ln10 = ln(10.0)
        val sqrt2 = sqrt(2.0)
        engine.registerConstant("M_PI", PhpValue.PhpFloat(PI))
        engine.registerConstant("M_E", PhpValue.PhpFloat(E))
        engine.registerConstant("M_LOG2E", PhpValue.PhpFloat(1.0 / ln2))
        engine.registerConstant("M_LOG10E", PhpValue.PhpFloat(1.0 / ln10))
        engine.registerConstant("M_LN2", PhpValue.PhpFloat(ln2))
        engine.registerConstant("M_LN10", PhpValue.PhpFloat(ln10))
        engine.registerConstant("M_PI_2", PhpValue.PhpFloat(PI / 2.0))
        engine.registerConstant("M_PI_4", PhpValue.PhpFloat(PI / 4.0))
        engine.registerConstant("M_1_PI", PhpValue.PhpFloat(1.0 / PI))
        engine.registerConstant("M_2_PI", PhpValue.PhpFloat(2.0 / PI))
        engine.registerConstant("M_SQRTPI", PhpValue.PhpFloat(sqrt(PI)))
        engine.registerConstant("M_2_SQRTPI", PhpValue.PhpFloat(2.0 / sqrt(PI)))
        engine.registerConstant("M_SQRT2", PhpValue.PhpFloat(sqrt2))
        engine.registerConstant("M_SQRT3", PhpValue.PhpFloat(sqrt(3.0)))
        engine.registerConstant("M_SQRT1_2", PhpValue.PhpFloat(1.0 / sqrt2))
        engine.registerConstant("INF", PhpValue.PhpFloat(Double.POSITIVE_INFINITY))
        engine.registerConstant("NAN", PhpValue.PhpFloat(Double.NaN))
        engine.registerConstant("PHP_ROUND_HALF_UP", PhpValue.PhpInt(PHP_ROUND_HALF_UP.toLong()))
        engine.registerConstant("PHP_ROUND_HALF_DOWN", PhpValue.PhpInt(PHP_ROUND_HALF_DOWN.toLong()))
        engine.registerConstant("PHP_ROUND_HALF_EVEN", PhpValue.PhpInt(PHP_ROUND_HALF_EVEN.toLong()))
        engine.registerConstant("PHP_ROUND_HALF_ODD", PhpValue.PhpInt(PHP_ROUND_HALF_ODD.toLong()))
        engine.registerFunctions(functions)
    }

    private fun roundPhp(value: Double, precision: Int, mode: Int): Double {
        if (!value.isFinite()) return value
        val factor = 10.0.pow(precision)
        val scaled = value * factor
        if (!scaled.isFinite()) return value
        val sign = if (scaled < 0.0) -1.0 else 1.0
        val absScaled = abs(scaled)
        val intPart = floor(absScaled)
        val frac = absScaled - intPart
        val eps = 1e-12
        val roundedAbs = when {
            frac > 0.5 + eps -> intPart + 1.0
            frac < 0.5 - eps -> intPart
            else -> when (mode) {
                PHP_ROUND_HALF_DOWN -> intPart
                PHP_ROUND_HALF_EVEN -> if (intPart.toLong() % 2L == 0L) intPart else intPart + 1.0
                PHP_ROUND_HALF_ODD -> if (intPart.toLong() % 2L != 0L) intPart else intPart + 1.0
                else -> intPart + 1.0 // PHP_ROUND_HALF_UP
            }
        }
        val result = (sign * roundedAbs) / factor
        return if (result == -0.0) 0.0 else result
    }

    private fun randomRange(minArg: PhpValue?, maxArg: PhpValue?): PhpValue.PhpInt {
        val min = minArg?.takeIf { it !is PhpValue.PhpNull }?.toPhpInt() ?: 0L
        val max = maxArg?.takeIf { it !is PhpValue.PhpNull }?.toPhpInt() ?: MT_RAND_MAX
        val low = minOf(min, max)
        val high = maxOf(min, max)
        if (low == high) return PhpValue.PhpInt(low)
        val span = high - low + 1L
        val offset = if (span <= Int.MAX_VALUE.toLong()) {
            KNodeCrypto.randomInt(0, span.toInt()).toLong()
        } else {
            val bytes = KNodeCrypto.randomBytes(8).toByteArray()
            var raw = 0uL
            for (b in bytes) raw = (raw shl 8) or b.toUByte().toULong()
            (raw % span.toULong()).toLong()
        }
        return PhpValue.PhpInt(low + offset)
    }

    private fun flattenVariadicValues(values: List<PhpValue>): List<PhpValue> {
        if (values.size == 1 && values[0] is PhpValue.PhpArray) {
            return (values[0] as PhpValue.PhpArray).values()
        }
        return values
    }

    private fun parseUnsignedRadix(raw: String, radix: Int): ULong {
        var acc = 0uL
        val r = radix.toULong()
        for (ch in raw) {
            val d = when (ch) {
                in '0'..'9' -> ch.code - '0'.code
                in 'a'..'z' -> ch.code - 'a'.code + 10
                in 'A'..'Z' -> ch.code - 'A'.code + 10
                else -> -1
            }
            if (d in 0 until radix) {
                acc = acc * r + d.toULong()
            }
        }
        return acc
    }
}
