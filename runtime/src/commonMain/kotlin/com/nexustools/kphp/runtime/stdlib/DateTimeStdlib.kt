package com.nexustools.kphp.runtime.stdlib

import com.nexustools.knode.loop.KNodeEventLoop
import com.nexustools.kphp.runtime.PhpClassMeta
import com.nexustools.kphp.runtime.PhpConstantMeta
import com.nexustools.kphp.runtime.PhpContext
import com.nexustools.kphp.runtime.PhpEngine
import com.nexustools.kphp.runtime.PhpException
import com.nexustools.kphp.runtime.PhpExitSignal
import com.nexustools.kphp.runtime.PhpFunction
import com.nexustools.kphp.runtime.PhpMethodMeta
import com.nexustools.kphp.runtime.PhpPropertyMeta
import com.nexustools.kphp.runtime.PhpProtocolNames
import com.nexustools.kphp.runtime.PhpValue
import com.nexustools.kphp.runtime.PhpVisibility
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.abs

/**
 * Pure-Kotlin PHP 8.5 DateTime stdlib (`DateTime`, `DateTimeImmutable`, `DateTimeZone`,
 * `DateInterval`, `time`, `microtime`, `date`, `gmdate`, `strtotime`, `mktime`, `gmmktime`,
 * `checkdate`, `date_create*`, `date_default_timezone_*`, `timezone_identifiers_list`).
 */
object DateTimeStdlib {
    const val DATE_ATOM: String = "Y-m-d\\TH:i:sP"
    const val DATE_COOKIE: String = "l, d-M-Y H:i:s T"
    const val DATE_ISO8601: String = "Y-m-d\\TH:i:sO"
    const val DATE_RFC822: String = "D, d M y H:i:s O"
    const val DATE_RFC2822: String = "D, d M Y H:i:s O"
    const val DATE_RFC3339: String = "Y-m-d\\TH:i:sP"
    const val DATE_W3C: String = "Y-m-d\\TH:i:sP"

    private data class CivilDateTime(
        var year: Int,
        var month: Int,
        var day: Int,
        var hour: Int,
        var minute: Int,
        var second: Int,
        var microsecond: Int = 0
    )

    private data class DateTimeData(
        var epochMicros: Long,
        var timezoneId: String
    )

    private data class DateIntervalData(
        var y: Int = 0,
        var m: Int = 0,
        var d: Int = 0,
        var h: Int = 0,
        var i: Int = 0,
        var s: Int = 0,
        var invert: Int = 0,
        var totalDays: Long = 0L
    )

    private val MONTH_NAMES = arrayOf(
        "January", "February", "March", "April", "May", "June",
        "July", "August", "September", "October", "November", "December"
    )
    private val MONTH_SHORT = arrayOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")
    private val DAY_NAMES = arrayOf("Sunday", "Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday")
    private val DAY_SHORT = arrayOf("Sun", "Mon", "Tue", "Wed", "Thu", "Fri", "Sat")

    private val TIMEZONE_OFFSETS_SEC: LinkedHashMap<String, Int> = linkedMapOf(
        "UTC" to 0,
        "GMT" to 0,
        "Etc/UTC" to 0,
        "Etc/GMT" to 0,
        "Europe/London" to 0,
        "Europe/Dublin" to 0,
        "Europe/Lisbon" to 0,
        "Europe/Paris" to 3600,
        "Europe/Berlin" to 3600,
        "Europe/Madrid" to 3600,
        "Europe/Rome" to 3600,
        "Europe/Amsterdam" to 3600,
        "Europe/Zurich" to 3600,
        "Europe/Stockholm" to 3600,
        "Europe/Athens" to 7200,
        "Europe/Helsinki" to 7200,
        "Europe/Moscow" to 10800,
        "Africa/Cairo" to 7200,
        "Africa/Johannesburg" to 7200,
        "Africa/Lagos" to 3600,
        "Africa/Nairobi" to 10800,
        "America/New_York" to -18000,
        "America/Toronto" to -18000,
        "America/Chicago" to -21600,
        "America/Mexico_City" to -21600,
        "America/Denver" to -25200,
        "America/Phoenix" to -25200,
        "America/Los_Angeles" to -28800,
        "America/Vancouver" to -28800,
        "America/Anchorage" to -32400,
        "America/Sao_Paulo" to -10800,
        "America/Argentina/Buenos_Aires" to -10800,
        "Pacific/Honolulu" to -36000,
        "Pacific/Auckland" to 43200,
        "Asia/Dubai" to 14400,
        "Asia/Kolkata" to 19800,
        "Asia/Calcutta" to 19800,
        "Asia/Bangkok" to 25200,
        "Asia/Singapore" to 28800,
        "Asia/Shanghai" to 28800,
        "Asia/Hong_Kong" to 28800,
        "Asia/Taipei" to 28800,
        "Asia/Seoul" to 32400,
        "Asia/Tokyo" to 32400,
        "Australia/Perth" to 28800,
        "Australia/Adelaide" to 34200,
        "Australia/Sydney" to 36000,
        "Australia/Melbourne" to 36000,
        "EST" to -18000,
        "CST" to -21600,
        "MST" to -25200,
        "PST" to -28800,
        "CET" to 3600,
        "EET" to 7200,
        "IST" to 19800,
        "JST" to 32400,
        "KST" to 32400
    )

    val functions: List<PhpFunction> = listOf(
        PhpFunction("time") { _, _ ->
            PhpValue.PhpInt(currentEpochMillis() / 1000L)
        },
        PhpFunction("microtime") { _, args ->
            val asFloat = args.getOrNull(0)?.get()?.isTruthy() == true
            val nowMs = currentEpochMillis()
            val sec = nowMs / 1000L
            val frac = (nowMs % 1000L) / 1000.0
            if (asFloat) {
                PhpValue.PhpFloat(sec.toDouble() + frac)
            } else {
                val fracStr = "0.${((nowMs % 1000L) * 100000L).toString().padStart(8, '0')}"
                PhpValue.PhpString.fromString("$fracStr $sec")
            }
        },
        PhpFunction("checkdate") { _, args ->
            val month = args.getOrNull(0)?.get()?.toPhpInt()?.toInt() ?: 0
            val day = args.getOrNull(1)?.get()?.toPhpInt()?.toInt() ?: 0
            val year = args.getOrNull(2)?.get()?.toPhpInt()?.toInt() ?: 0
            PhpValue.PhpBool.of(isValidDate(year, month, day))
        },
        PhpFunction("date") { ctx, args ->
            val format = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            val tsArg = args.getOrNull(1)?.get()
            val epochSec = tsArg?.takeIf { it !is PhpValue.PhpNull }?.toPhpInt() ?: (currentEpochMillis() / 1000L)
            val tz = ctx.ini.get("date.timezone") ?: "UTC"
            PhpValue.PhpString.fromString(formatTimestamp(format, epochSec * 1_000_000L, tz))
        },
        PhpFunction("gmdate") { ctx, args ->
            val format = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            val tsArg = args.getOrNull(1)?.get()
            val epochSec = tsArg?.takeIf { it !is PhpValue.PhpNull }?.toPhpInt() ?: (currentEpochMillis() / 1000L)
            PhpValue.PhpString.fromString(formatTimestamp(format, epochSec * 1_000_000L, "UTC"))
        },
        PhpFunction("mktime") { ctx, args ->
            val tz = ctx.ini.get("date.timezone") ?: "UTC"
            val offsetSec = resolveTimezoneOffsetSeconds(tz)
            val nowCivil = epochSecondsToCivil((currentEpochMillis() / 1000L) + offsetSec)
            val hour = args.getOrNull(0)?.get()?.takeIf { it !is PhpValue.PhpNull }?.toPhpInt()?.toInt() ?: nowCivil.hour
            val minute = args.getOrNull(1)?.get()?.takeIf { it !is PhpValue.PhpNull }?.toPhpInt()?.toInt() ?: nowCivil.minute
            val second = args.getOrNull(2)?.get()?.takeIf { it !is PhpValue.PhpNull }?.toPhpInt()?.toInt() ?: nowCivil.second
            val month = args.getOrNull(3)?.get()?.takeIf { it !is PhpValue.PhpNull }?.toPhpInt()?.toInt() ?: nowCivil.month
            val day = args.getOrNull(4)?.get()?.takeIf { it !is PhpValue.PhpNull }?.toPhpInt()?.toInt() ?: nowCivil.day
            val year = args.getOrNull(5)?.get()?.takeIf { it !is PhpValue.PhpNull }?.toPhpInt()?.toInt() ?: nowCivil.year
            val normalizedYear = normalizeTwoDigitYear(year)
            PhpValue.PhpInt(civilToEpochSeconds(normalizedYear, month, day, hour, minute, second) - offsetSec)
        },
        PhpFunction("gmmktime") { _, args ->
            val nowCivil = epochSecondsToCivil(currentEpochMillis() / 1000L)
            val hour = args.getOrNull(0)?.get()?.takeIf { it !is PhpValue.PhpNull }?.toPhpInt()?.toInt() ?: nowCivil.hour
            val minute = args.getOrNull(1)?.get()?.takeIf { it !is PhpValue.PhpNull }?.toPhpInt()?.toInt() ?: nowCivil.minute
            val second = args.getOrNull(2)?.get()?.takeIf { it !is PhpValue.PhpNull }?.toPhpInt()?.toInt() ?: nowCivil.second
            val month = args.getOrNull(3)?.get()?.takeIf { it !is PhpValue.PhpNull }?.toPhpInt()?.toInt() ?: nowCivil.month
            val day = args.getOrNull(4)?.get()?.takeIf { it !is PhpValue.PhpNull }?.toPhpInt()?.toInt() ?: nowCivil.day
            val year = args.getOrNull(5)?.get()?.takeIf { it !is PhpValue.PhpNull }?.toPhpInt()?.toInt() ?: nowCivil.year
            val normalizedYear = normalizeTwoDigitYear(year)
            PhpValue.PhpInt(civilToEpochSeconds(normalizedYear, month, day, hour, minute, second))
        },
        PhpFunction("strtotime") { ctx, args ->
            val datetime = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            val baseArg = args.getOrNull(1)?.get()
            val baseSec = baseArg?.takeIf { it !is PhpValue.PhpNull }?.toPhpInt() ?: (currentEpochMillis() / 1000L)
            val tz = ctx.ini.get("date.timezone") ?: "UTC"
            val parsed = parseDateTimeString(datetime, baseSec * 1_000_000L, tz)
            if (parsed != null) PhpValue.PhpInt(floorDiv(parsed, 1_000_000L)) else PhpValue.PhpBool.FALSE
        },
        PhpFunction("getdate") { ctx, args ->
            val tsArg = args.getOrNull(0)?.get()
            val epochSec = tsArg?.takeIf { it !is PhpValue.PhpNull }?.toPhpInt() ?: (currentEpochMillis() / 1000L)
            val tz = ctx.ini.get("date.timezone") ?: "UTC"
            val offsetSec = resolveTimezoneOffsetSeconds(tz)
            val c = epochSecondsToCivil(epochSec + offsetSec)
            val dow = dayOfWeekSunday0(c.year, c.month, c.day)
            val yday = dayOfYear0(c.year, c.month, c.day)
            PhpValue.PhpArray().apply {
                set("seconds", PhpValue.PhpInt(c.second.toLong()))
                set("minutes", PhpValue.PhpInt(c.minute.toLong()))
                set("hours", PhpValue.PhpInt(c.hour.toLong()))
                set("mday", PhpValue.PhpInt(c.day.toLong()))
                set("wday", PhpValue.PhpInt(dow.toLong()))
                set("mon", PhpValue.PhpInt(c.month.toLong()))
                set("year", PhpValue.PhpInt(c.year.toLong()))
                set("yday", PhpValue.PhpInt(yday.toLong()))
                set("weekday", PhpValue.PhpString.fromString(DAY_NAMES[dow]))
                set("month", PhpValue.PhpString.fromString(MONTH_NAMES[c.month - 1]))
                set(0L, PhpValue.PhpInt(epochSec))
            }
        },
        PhpFunction("localtime") { ctx, args ->
            val tsArg = args.getOrNull(0)?.get()
            val epochSec = tsArg?.takeIf { it !is PhpValue.PhpNull }?.toPhpInt() ?: (currentEpochMillis() / 1000L)
            val assoc = args.getOrNull(1)?.get()?.isTruthy() == true
            val tz = ctx.ini.get("date.timezone") ?: "UTC"
            val offsetSec = resolveTimezoneOffsetSeconds(tz)
            val c = epochSecondsToCivil(epochSec + offsetSec)
            val dow = dayOfWeekSunday0(c.year, c.month, c.day)
            val yday = dayOfYear0(c.year, c.month, c.day)
            if (assoc) {
                PhpValue.PhpArray.assocOf(
                    "tm_sec" to PhpValue.PhpInt(c.second.toLong()),
                    "tm_min" to PhpValue.PhpInt(c.minute.toLong()),
                    "tm_hour" to PhpValue.PhpInt(c.hour.toLong()),
                    "tm_mday" to PhpValue.PhpInt(c.day.toLong()),
                    "tm_mon" to PhpValue.PhpInt((c.month - 1).toLong()),
                    "tm_year" to PhpValue.PhpInt((c.year - 1900).toLong()),
                    "tm_wday" to PhpValue.PhpInt(dow.toLong()),
                    "tm_yday" to PhpValue.PhpInt(yday.toLong()),
                    "tm_isdst" to PhpValue.PhpInt(0L)
                )
            } else {
                PhpValue.PhpArray.listOf(
                    PhpValue.PhpInt(c.second.toLong()),
                    PhpValue.PhpInt(c.minute.toLong()),
                    PhpValue.PhpInt(c.hour.toLong()),
                    PhpValue.PhpInt(c.day.toLong()),
                    PhpValue.PhpInt((c.month - 1).toLong()),
                    PhpValue.PhpInt((c.year - 1900).toLong()),
                    PhpValue.PhpInt(dow.toLong()),
                    PhpValue.PhpInt(yday.toLong()),
                    PhpValue.PhpInt(0L)
                )
            }
        },
        PhpFunction("date_default_timezone_get") { ctx, _ ->
            PhpValue.PhpString.fromString(ctx.ini.get("date.timezone") ?: "UTC")
        },
        PhpFunction("date_default_timezone_set") { ctx, args ->
            val tz = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            if (!isKnownTimezone(tz)) return@PhpFunction PhpValue.PhpBool.FALSE
            ctx.ini.set("date.timezone", tz)
            PhpValue.PhpBool.TRUE
        },
        PhpFunction("timezone_identifiers_list") { _, args ->
            val group = args.getOrNull(0)?.get()?.toPhpInt()?.toInt() ?: 2047
            val arr = PhpValue.PhpArray()
            for (tz in TIMEZONE_OFFSETS_SEC.keys) {
                if (tz.contains('/') || tz == "UTC") {
                    if (matchesTimezoneGroup(tz, group)) {
                        arr.append(PhpValue.PhpString.fromString(tz))
                    }
                }
            }
            arr
        },
        PhpFunction("date_create") { ctx, args ->
            val dtStr = args.getOrNull(0)?.get()?.takeIf { it !is PhpValue.PhpNull }?.toPhpString(ctx) ?: "now"
            val tzObj = args.getOrNull(1)?.get()
            try {
                createDateTimeObject(ctx, "DateTime", dtStr, tzObj)
            } catch (t: Throwable) {
                if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
                PhpValue.PhpBool.FALSE
            }
        },
        PhpFunction("date_create_immutable") { ctx, args ->
            val dtStr = args.getOrNull(0)?.get()?.takeIf { it !is PhpValue.PhpNull }?.toPhpString(ctx) ?: "now"
            val tzObj = args.getOrNull(1)?.get()
            try {
                createDateTimeObject(ctx, "DateTimeImmutable", dtStr, tzObj)
            } catch (t: Throwable) {
                if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
                PhpValue.PhpBool.FALSE
            }
        },
        PhpFunction("date_create_from_format") { ctx, args ->
            val fmt = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            val dtStr = (args.getOrNull(1)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            val tzObj = args.getOrNull(2)?.get()
            createFromFormatImpl(ctx, "DateTime", fmt, dtStr, tzObj)
        },
        PhpFunction("date_create_immutable_from_format") { ctx, args ->
            val fmt = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            val dtStr = (args.getOrNull(1)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            val tzObj = args.getOrNull(2)?.get()
            createFromFormatImpl(ctx, "DateTimeImmutable", fmt, dtStr, tzObj)
        },
        PhpFunction("date_format") { ctx, args ->
            val obj = args.getOrNull(0)?.get() as? PhpValue.PhpObject ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val fmt = (args.getOrNull(1)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            ctx.callMethod(obj, "format", listOf(com.nexustools.kphp.runtime.PhpLiteralCell(PhpValue.PhpString.fromString(fmt))))
        },
        PhpFunction("date_modify") { ctx, args ->
            val obj = args.getOrNull(0)?.get() as? PhpValue.PhpObject ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val mod = (args.getOrNull(1)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            ctx.callMethod(obj, "modify", listOf(com.nexustools.kphp.runtime.PhpLiteralCell(PhpValue.PhpString.fromString(mod))))
        },
        PhpFunction("date_timestamp_get") { ctx, args ->
            val obj = args.getOrNull(0)?.get() as? PhpValue.PhpObject ?: return@PhpFunction PhpValue.PhpBool.FALSE
            ctx.callMethod(obj, "getTimestamp", emptyList())
        },
        PhpFunction("date_timestamp_set") { ctx, args ->
            val obj = args.getOrNull(0)?.get() as? PhpValue.PhpObject ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val ts = args.getOrNull(1)?.get()?.toPhpInt() ?: 0L
            ctx.callMethod(obj, "setTimestamp", listOf(com.nexustools.kphp.runtime.PhpLiteralCell(PhpValue.PhpInt(ts))))
        },
        PhpFunction("date_diff") { ctx, args ->
            val obj1 = args.getOrNull(0)?.get() as? PhpValue.PhpObject ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val obj2 = args.getOrNull(1)?.get() as? PhpValue.PhpObject ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val absFlag = args.getOrNull(2)?.get()?.isTruthy() == true
            ctx.callMethod(obj1, "diff", listOf(com.nexustools.kphp.runtime.PhpLiteralCell(obj2), com.nexustools.kphp.runtime.PhpLiteralCell(PhpValue.PhpBool.of(absFlag))))
        }
    )

    fun register(engine: PhpEngine) {
        engine.registerConstant("DATE_ATOM", PhpValue.PhpString.fromString(DATE_ATOM))
        engine.registerConstant("DATE_COOKIE", PhpValue.PhpString.fromString(DATE_COOKIE))
        engine.registerConstant("DATE_ISO8601", PhpValue.PhpString.fromString(DATE_ISO8601))
        engine.registerConstant("DATE_RFC822", PhpValue.PhpString.fromString(DATE_RFC822))
        engine.registerConstant("DATE_RFC2822", PhpValue.PhpString.fromString(DATE_RFC2822))
        engine.registerConstant("DATE_RFC3339", PhpValue.PhpString.fromString(DATE_RFC3339))
        engine.registerConstant("DATE_W3C", PhpValue.PhpString.fromString(DATE_W3C))
        engine.registerFunctions(functions)
        registerClasses(engine)
    }

    private fun registerClasses(engine: PhpEngine) {
        val dtInterface = engine.interfaces[PhpProtocolNames.DATE_TIME_INTERFACE]

        val tzMeta = PhpClassMeta(
            name = "DateTimeZone",
            ownConstants = linkedMapOf(
                "AFRICA" to PhpConstantMeta("AFRICA", PhpValue.PhpInt(1L), declaringClassName = "DateTimeZone"),
                "AMERICA" to PhpConstantMeta("AMERICA", PhpValue.PhpInt(2L), declaringClassName = "DateTimeZone"),
                "ANTARCTICA" to PhpConstantMeta("ANTARCTICA", PhpValue.PhpInt(4L), declaringClassName = "DateTimeZone"),
                "ARCTIC" to PhpConstantMeta("ARCTIC", PhpValue.PhpInt(8L), declaringClassName = "DateTimeZone"),
                "ASIA" to PhpConstantMeta("ASIA", PhpValue.PhpInt(16L), declaringClassName = "DateTimeZone"),
                "ATLANTIC" to PhpConstantMeta("ATLANTIC", PhpValue.PhpInt(32L), declaringClassName = "DateTimeZone"),
                "AUSTRALIA" to PhpConstantMeta("AUSTRALIA", PhpValue.PhpInt(64L), declaringClassName = "DateTimeZone"),
                "EUROPE" to PhpConstantMeta("EUROPE", PhpValue.PhpInt(128L), declaringClassName = "DateTimeZone"),
                "INDIAN" to PhpConstantMeta("INDIAN", PhpValue.PhpInt(256L), declaringClassName = "DateTimeZone"),
                "PACIFIC" to PhpConstantMeta("PACIFIC", PhpValue.PhpInt(512L), declaringClassName = "DateTimeZone"),
                "UTC" to PhpConstantMeta("UTC", PhpValue.PhpInt(1024L), declaringClassName = "DateTimeZone"),
                "ALL" to PhpConstantMeta("ALL", PhpValue.PhpInt(2047L), declaringClassName = "DateTimeZone"),
                "ALL_WITH_BC" to PhpConstantMeta("ALL_WITH_BC", PhpValue.PhpInt(4095L), declaringClassName = "DateTimeZone"),
                "PER_COUNTRY" to PhpConstantMeta("PER_COUNTRY", PhpValue.PhpInt(4096L), declaringClassName = "DateTimeZone")
            ),
            ownMethods = linkedMapOf(
                "__construct" to PhpMethodMeta("__construct", PhpVisibility.PUBLIC, declaringClassName = "DateTimeZone") { ctx, self, args ->
                    val tz = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
                    if (!isKnownTimezone(tz)) {
                        throw PhpException("DateTimeZone::__construct(): Unknown or bad timezone ($tz)")
                    }
                    self?.nativeData = tz
                    PhpValue.PhpNull
                },
                "getname" to PhpMethodMeta("getName", PhpVisibility.PUBLIC, declaringClassName = "DateTimeZone") { _, self, _ ->
                    PhpValue.PhpString.fromString((self?.nativeData as? String) ?: "UTC")
                },
                "getoffset" to PhpMethodMeta("getOffset", PhpVisibility.PUBLIC, declaringClassName = "DateTimeZone") { _, self, _ ->
                    val tz = (self?.nativeData as? String) ?: "UTC"
                    PhpValue.PhpInt(resolveTimezoneOffsetSeconds(tz).toLong())
                }
            )
        )

        val intervalMeta = PhpClassMeta(
            name = "DateInterval",
            ownProperties = linkedMapOf(
                "y" to PhpPropertyMeta("y", defaultValue = PhpValue.PhpInt(0L), declaringClassName = "DateInterval"),
                "m" to PhpPropertyMeta("m", defaultValue = PhpValue.PhpInt(0L), declaringClassName = "DateInterval"),
                "d" to PhpPropertyMeta("d", defaultValue = PhpValue.PhpInt(0L), declaringClassName = "DateInterval"),
                "h" to PhpPropertyMeta("h", defaultValue = PhpValue.PhpInt(0L), declaringClassName = "DateInterval"),
                "i" to PhpPropertyMeta("i", defaultValue = PhpValue.PhpInt(0L), declaringClassName = "DateInterval"),
                "s" to PhpPropertyMeta("s", defaultValue = PhpValue.PhpInt(0L), declaringClassName = "DateInterval"),
                "invert" to PhpPropertyMeta("invert", defaultValue = PhpValue.PhpInt(0L), declaringClassName = "DateInterval"),
                "days" to PhpPropertyMeta("days", defaultValue = PhpValue.PhpBool.FALSE, declaringClassName = "DateInterval")
            ),
            ownMethods = linkedMapOf(
                "__construct" to PhpMethodMeta("__construct", PhpVisibility.PUBLIC, declaringClassName = "DateInterval") { ctx, self, args ->
                    val spec = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
                    val parsed = parseIsoInterval(spec)
                        ?: throw PhpException("DateInterval::__construct(): Unknown or bad format ($spec)")
                    if (self != null) syncIntervalObject(self, parsed)
                    PhpValue.PhpNull
                },
                "format" to PhpMethodMeta("format", PhpVisibility.PUBLIC, declaringClassName = "DateInterval") { ctx, self, args ->
                    val fmt = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
                    val data = (self?.nativeData as? DateIntervalData) ?: DateIntervalData()
                    PhpValue.PhpString.fromString(formatInterval(fmt, data))
                }
            )
        )

        fun buildDateTimeClass(className: String, immutable: Boolean): PhpClassMeta {
            return PhpClassMeta(
                name = className,
                interfaces = listOfNotNull(dtInterface),
                ownConstants = linkedMapOf(
                    "ATOM" to PhpConstantMeta("ATOM", PhpValue.PhpString.fromString(DATE_ATOM), declaringClassName = className),
                    "RFC2822" to PhpConstantMeta("RFC2822", PhpValue.PhpString.fromString(DATE_RFC2822), declaringClassName = className),
                    "ISO8601" to PhpConstantMeta("ISO8601", PhpValue.PhpString.fromString(DATE_ISO8601), declaringClassName = className)
                ),
                ownMethods = linkedMapOf(
                    "__construct" to PhpMethodMeta("__construct", PhpVisibility.PUBLIC, declaringClassName = className) { ctx, self, args ->
                        val dtStr = args.getOrNull(0)?.get()?.takeIf { it !is PhpValue.PhpNull }?.toPhpString(ctx) ?: "now"
                        val tzObj = args.getOrNull(1)?.get()
                        val tzName = extractTzName(ctx, tzObj)
                        val micros = parseDateTimeString(dtStr, currentEpochMillis() * 1000L, tzName)
                            ?: throw PhpException("DateTime::__construct(): Failed to parse time string ($dtStr)")
                        self?.nativeData = DateTimeData(micros, tzName)
                        PhpValue.PhpNull
                    },
                    "format" to PhpMethodMeta("format", PhpVisibility.PUBLIC, declaringClassName = className) { ctx, self, args ->
                        val fmt = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
                        val data = (self?.nativeData as? DateTimeData) ?: DateTimeData(currentEpochMillis() * 1000L, "UTC")
                        PhpValue.PhpString.fromString(formatTimestamp(fmt, data.epochMicros, data.timezoneId))
                    },
                    "modify" to PhpMethodMeta("modify", PhpVisibility.PUBLIC, declaringClassName = className) { ctx, self, args ->
                        val mod = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
                        val data = (self?.nativeData as? DateTimeData) ?: DateTimeData(currentEpochMillis() * 1000L, "UTC")
                        val updated = parseDateTimeString(mod, data.epochMicros, data.timezoneId)
                            ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                        if (immutable) {
                            createDateTimeFromData(ctx, className, updated, data.timezoneId)
                        } else {
                            data.epochMicros = updated
                            self ?: PhpValue.PhpNull
                        }
                    },
                    "add" to PhpMethodMeta("add", PhpVisibility.PUBLIC, declaringClassName = className) { ctx, self, args ->
                        val intervalObj = args.getOrNull(0)?.get() as? PhpValue.PhpObject
                        val interval = (intervalObj?.nativeData as? DateIntervalData) ?: DateIntervalData()
                        val data = (self?.nativeData as? DateTimeData) ?: DateTimeData(currentEpochMillis() * 1000L, "UTC")
                        val nextMicros = applyInterval(data.epochMicros, data.timezoneId, interval, subtract = false)
                        if (immutable) {
                            createDateTimeFromData(ctx, className, nextMicros, data.timezoneId)
                        } else {
                            data.epochMicros = nextMicros
                            self ?: PhpValue.PhpNull
                        }
                    },
                    "sub" to PhpMethodMeta("sub", PhpVisibility.PUBLIC, declaringClassName = className) { ctx, self, args ->
                        val intervalObj = args.getOrNull(0)?.get() as? PhpValue.PhpObject
                        val interval = (intervalObj?.nativeData as? DateIntervalData) ?: DateIntervalData()
                        val data = (self?.nativeData as? DateTimeData) ?: DateTimeData(currentEpochMillis() * 1000L, "UTC")
                        val nextMicros = applyInterval(data.epochMicros, data.timezoneId, interval, subtract = true)
                        if (immutable) {
                            createDateTimeFromData(ctx, className, nextMicros, data.timezoneId)
                        } else {
                            data.epochMicros = nextMicros
                            self ?: PhpValue.PhpNull
                        }
                    },
                    "settimezone" to PhpMethodMeta("setTimezone", PhpVisibility.PUBLIC, declaringClassName = className) { ctx, self, args ->
                        val tzName = extractTzName(ctx, args.getOrNull(0)?.get())
                        val data = (self?.nativeData as? DateTimeData) ?: DateTimeData(currentEpochMillis() * 1000L, "UTC")
                        if (immutable) {
                            createDateTimeFromData(ctx, className, data.epochMicros, tzName)
                        } else {
                            data.timezoneId = tzName
                            self ?: PhpValue.PhpNull
                        }
                    },
                    "gettimezone" to PhpMethodMeta("getTimezone", PhpVisibility.PUBLIC, declaringClassName = className) { ctx, self, _ ->
                        val data = (self?.nativeData as? DateTimeData) ?: DateTimeData(currentEpochMillis() * 1000L, "UTC")
                        val obj = PhpValue.PhpObject(tzMeta, ctx)
                        obj.nativeData = data.timezoneId
                        obj
                    },
                    "gettimestamp" to PhpMethodMeta("getTimestamp", PhpVisibility.PUBLIC, declaringClassName = className) { _, self, _ ->
                        val data = (self?.nativeData as? DateTimeData) ?: DateTimeData(currentEpochMillis() * 1000L, "UTC")
                        PhpValue.PhpInt(floorDiv(data.epochMicros, 1_000_000L))
                    },
                    "settimestamp" to PhpMethodMeta("setTimestamp", PhpVisibility.PUBLIC, declaringClassName = className) { ctx, self, args ->
                        val ts = args.getOrNull(0)?.get()?.toPhpInt() ?: 0L
                        val data = (self?.nativeData as? DateTimeData) ?: DateTimeData(0L, "UTC")
                        if (immutable) {
                            createDateTimeFromData(ctx, className, ts * 1_000_000L, data.timezoneId)
                        } else {
                            data.epochMicros = ts * 1_000_000L
                            self ?: PhpValue.PhpNull
                        }
                    },
                    "getoffset" to PhpMethodMeta("getOffset", PhpVisibility.PUBLIC, declaringClassName = className) { _, self, _ ->
                        val data = (self?.nativeData as? DateTimeData) ?: DateTimeData(currentEpochMillis() * 1000L, "UTC")
                        PhpValue.PhpInt(resolveTimezoneOffsetSeconds(data.timezoneId).toLong())
                    },
                    "diff" to PhpMethodMeta("diff", PhpVisibility.PUBLIC, declaringClassName = className) { ctx, self, args ->
                        val targetObj = args.getOrNull(0)?.get() as? PhpValue.PhpObject
                        val absolute = args.getOrNull(1)?.get()?.isTruthy() == true
                        val d1 = (self?.nativeData as? DateTimeData) ?: DateTimeData(currentEpochMillis() * 1000L, "UTC")
                        val d2 = (targetObj?.nativeData as? DateTimeData) ?: DateTimeData(currentEpochMillis() * 1000L, "UTC")
                        val intervalData = computeDiff(d1, d2, absolute)
                        val intervalObj = PhpValue.PhpObject(intervalMeta, ctx)
                        syncIntervalObject(intervalObj, intervalData)
                        intervalObj
                    },
                    "createfromformat" to PhpMethodMeta("createFromFormat", PhpVisibility.PUBLIC, isStatic = true, declaringClassName = className) { ctx, _, args ->
                        val fmt = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
                        val dtStr = (args.getOrNull(1)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
                        val tzObj = args.getOrNull(2)?.get()
                        createFromFormatImpl(ctx, className, fmt, dtStr, tzObj)
                    }
                ).apply {
                    if (immutable) {
                        put("createfrommutable", PhpMethodMeta("createFromMutable", PhpVisibility.PUBLIC, isStatic = true, declaringClassName = className) { ctx, _, args ->
                            val src = args.getOrNull(0)?.get() as? PhpValue.PhpObject
                            val data = (src?.nativeData as? DateTimeData) ?: DateTimeData(currentEpochMillis() * 1000L, "UTC")
                            createDateTimeFromData(ctx, className, data.epochMicros, data.timezoneId)
                        })
                    }
                }
            )
        }

        engine.registerClass(tzMeta)
        engine.registerClass(intervalMeta)
        engine.registerClass(buildDateTimeClass("DateTime", immutable = false))
        engine.registerClass(buildDateTimeClass("DateTimeImmutable", immutable = true))
    }

    private fun currentEpochMillis(): Long = KNodeEventLoop.default.hook.currentTimeMillis()

    private fun extractTzName(ctx: PhpContext, tzVal: PhpValue?): String = when {
        tzVal is PhpValue.PhpObject && tzVal.nativeData is String -> tzVal.nativeData as String
        tzVal != null && tzVal !is PhpValue.PhpNull -> tzVal.toPhpString(ctx)
        else -> ctx.ini.get("date.timezone") ?: "UTC"
    }

    private fun createDateTimeObject(ctx: PhpContext, className: String, dtStr: String, tzVal: PhpValue?): PhpValue.PhpObject {
        val tzName = extractTzName(ctx, tzVal)
        val micros = parseDateTimeString(dtStr, currentEpochMillis() * 1000L, tzName)
            ?: throw PhpException("Failed to parse time string ($dtStr)")
        return createDateTimeFromData(ctx, className, micros, tzName)
    }

    private fun createDateTimeFromData(ctx: PhpContext, className: String, epochMicros: Long, tzName: String): PhpValue.PhpObject {
        val cls = ctx.resolveClass(className)
        val obj = PhpValue.PhpObject(cls, ctx)
        obj.nativeData = DateTimeData(epochMicros, tzName)
        return obj
    }

    private fun createFromFormatImpl(ctx: PhpContext, className: String, format: String, input: String, tzVal: PhpValue?): PhpValue {
        val tzName = extractTzName(ctx, tzVal)
        val parsed = parseByFormat(format, input, tzName)
            ?: parseDateTimeString(input, currentEpochMillis() * 1000L, tzName)
            ?: return PhpValue.PhpBool.FALSE
        return createDateTimeFromData(ctx, className, parsed, tzName)
    }

    private fun isKnownTimezone(tz: String): Boolean {
        if (TIMEZONE_OFFSETS_SEC.containsKey(tz)) return true
        return parseOffsetString(tz) != null
    }

    private fun resolveTimezoneOffsetSeconds(tz: String): Int {
        TIMEZONE_OFFSETS_SEC[tz]?.let { return it }
        return parseOffsetString(tz) ?: 0
    }

    private val TZ_OFFSET_REGEX = Regex("^([+-])(\\d{2}):?(\\d{2})$")
    private val ISO_DATETIME_REGEX = Regex(
        "^(\\d{4})-(\\d{1,2})-(\\d{1,2})(?:[T ](\\d{1,2}):(\\d{2})(?::(\\d{2})(?:\\.(\\d+))?)?)?(Z|[+-]\\d{2}:?\\d{2}|\\s+[A-Za-z/_]+)?$",
        RegexOption.IGNORE_CASE
    )
    private val SLASH_DATETIME_REGEX = Regex("^(\\d{1,4})/(\\d{1,2})/(\\d{1,4})(?:\\s+(\\d{1,2}):(\\d{2})(?::(\\d{2}))?)?$")
    private val RFC_DATETIME_REGEX = Regex(
        "^(?:[A-Za-z]+,\\s*)?(\\d{1,2})\\s+([A-Za-z]+)\\s+(\\d{2,4})(?:\\s+(\\d{1,2}):(\\d{2})(?::(\\d{2}))?)?(?:\\s+(Z|GMT|UTC|[+-]\\d{2}:?\\d{2}))?$",
        RegexOption.IGNORE_CASE
    )
    private val RELATIVE_TOKEN_REGEX = Regex(
        "(?:(next|last|previous|this)\\s+(monday|tuesday|wednesday|thursday|friday|saturday|sunday|day|week|month|year)\\b)|(?:([+-]?\\d+)\\s*(years|year|months|month|weeks|week|days|day|hours|hour|minutes|minute|mins|min|seconds|second|secs|sec)\\b)",
        RegexOption.IGNORE_CASE
    )
    private val ISO_INTERVAL_REGEX = Regex("^P(?:(\\d+)Y)?(?:(\\d+)M)?(?:(\\d+)W)?(?:(\\d+)D)?(?:T(?:(\\d+)H)?(?:(\\d+)M)?(?:(\\d+)S)?)?$")

    private fun parseOffsetString(tz: String): Int? {
        if (tz == "Z" || tz.equals("UTC", ignoreCase = true) || tz.equals("GMT", ignoreCase = true)) return 0
        val m = TZ_OFFSET_REGEX.matchEntire(tz.trim()) ?: return null
        val sign = if (m.groupValues[1] == "-") -1 else 1
        val hours = m.groupValues[2].toInt()
        val mins = m.groupValues[3].toInt()
        if (hours > 23 || mins > 59) return null
        return sign * (hours * 3600 + mins * 60)
    }

    private fun matchesTimezoneGroup(tz: String, group: Int): Boolean {
        if ((group and 2047) == 2047) return true
        return when {
            tz.startsWith("Africa/") -> (group and 1) != 0
            tz.startsWith("America/") -> (group and 2) != 0
            tz.startsWith("Antarctica/") -> (group and 4) != 0
            tz.startsWith("Arctic/") -> (group and 8) != 0
            tz.startsWith("Asia/") -> (group and 16) != 0
            tz.startsWith("Atlantic/") -> (group and 32) != 0
            tz.startsWith("Australia/") -> (group and 64) != 0
            tz.startsWith("Europe/") -> (group and 128) != 0
            tz.startsWith("Indian/") -> (group and 256) != 0
            tz.startsWith("Pacific/") -> (group and 512) != 0
            tz == "UTC" || tz.startsWith("Etc/") -> (group and 1024) != 0
            else -> true
        }
    }

    // --- Calendar & Format Math ---

    private fun isLeapYear(year: Int): Boolean =
        (year % 4 == 0 && year % 100 != 0) || (year % 400 == 0)

    private fun daysInMonth(year: Int, month: Int): Int = when (month) {
        1, 3, 5, 7, 8, 10, 12 -> 31
        4, 6, 9, 11 -> 30
        2 -> if (isLeapYear(year)) 29 else 28
        else -> 30
    }

    private fun isValidDate(year: Int, month: Int, day: Int): Boolean =
        year in 1..32767 && month in 1..12 && day in 1..daysInMonth(year, month)

    private fun civilToDaysSinceEpoch(year: Int, month: Int, day: Int): Long {
        val y = year.toLong() - (if (month <= 2) 1L else 0L)
        val era = if (y >= 0L) y / 400L else (y - 399L) / 400L
        val yoe = y - era * 400L
        val doy = (153L * (month + (if (month > 2) -3 else 9)) + 2L) / 5L + day - 1L
        val doe = yoe * 365L + yoe / 4L - yoe / 100L + doy
        return era * 146097L + doe - 719468L
    }

    private fun daysSinceEpochToCivil(days: Long): Triple<Int, Int, Int> {
        val z = days + 719468L
        val era = if (z >= 0L) z / 146097L else (z - 146096L) / 146097L
        val doe = z - era * 146097L
        val yoe = (doe - doe / 1460L + doe / 36524L - doe / 146096L) / 365L
        val y = yoe + era * 400L
        val doy = doe - (365L * yoe + yoe / 4L - yoe / 100L)
        val mp = (5L * doy + 2L) / 153L
        val d = (doy - (153L * mp + 2L) / 5L + 1L).toInt()
        val m = (mp + (if (mp < 10L) 3L else -9L)).toInt()
        val year = (y + if (m <= 2) 1L else 0L).toInt()
        return Triple(year, m, d)
    }

    private fun epochSecondsToCivil(epochSeconds: Long): CivilDateTime {
        val days = floorDiv(epochSeconds, 86400L)
        val rem = (epochSeconds - days * 86400L).toInt()
        val hour = rem / 3600
        val minute = (rem % 3600) / 60
        val second = rem % 60
        val (y, m, d) = daysSinceEpochToCivil(days)
        return CivilDateTime(y, m, d, hour, minute, second)
    }

    private fun civilToEpochSeconds(yearRaw: Int, monthRaw: Int, dayRaw: Int, hour: Int, minute: Int, second: Int): Long {
        // Normalize out-of-range months like PHP mktime()
        var y = yearRaw
        var m = monthRaw
        while (m > 12) { m -= 12; y++ }
        while (m < 1) { m += 12; y-- }
        val baseDays = civilToDaysSinceEpoch(y, m, 1) + (dayRaw - 1).toLong()
        return baseDays * 86400L + hour * 3600L + minute * 60L + second
    }

    private fun dayOfWeekSunday0(year: Int, month: Int, day: Int): Int {
        val days = civilToDaysSinceEpoch(year, month, day)
        return (((days + 4L) % 7L + 7L) % 7L).toInt()
    }

    private fun dayOfYear0(year: Int, month: Int, day: Int): Int {
        var total = day - 1
        for (m in 1 until month) total += daysInMonth(year, m)
        return total
    }

    private fun isoWeekNumber(year: Int, month: Int, day: Int): Int {
        val yday = dayOfYear0(year, month, day)
        val dowSun0 = dayOfWeekSunday0(year, month, day)
        val dowMon1 = if (dowSun0 == 0) 7 else dowSun0
        val week = (yday - dowMon1 + 10) / 7
        return when {
            week < 1 -> isoWeeksInYear(year - 1)
            week > isoWeeksInYear(year) -> 1
            else -> week
        }
    }

    private fun isoWeeksInYear(year: Int): Int {
        val jan1 = dayOfWeekSunday0(year, 1, 1)
        val dec31 = dayOfWeekSunday0(year, 12, 31)
        return if (jan1 == 4 || dec31 == 4) 53 else 52
    }

    private fun formatTimestamp(format: String, epochMicros: Long, timezoneId: String): String {
        val offsetSec = resolveTimezoneOffsetSeconds(timezoneId)
        val epochSec = floorDiv(epochMicros, 1_000_000L)
        val micro = (epochMicros - epochSec * 1_000_000L).toInt()
        val c = epochSecondsToCivil(epochSec + offsetSec)
        val dow = dayOfWeekSunday0(c.year, c.month, c.day)
        val isoDow = if (dow == 0) 7 else dow
        val offsetSign = if (offsetSec >= 0) '+' else '-'
        val absOff = abs(offsetSec)
        val offH = (absOff / 3600).toString().padStart(2, '0')
        val offM = ((absOff % 3600) / 60).toString().padStart(2, '0')

        val out = StringBuilder(format.length * 2)
        var i = 0
        while (i < format.length) {
            val ch = format[i]
            if (ch == '\\' && i + 1 < format.length) {
                out.append(format[i + 1])
                i += 2
                continue
            }
            when (ch) {
                'Y' -> out.append(c.year.toString().padStart(4, '0'))
                'y' -> out.append((abs(c.year) % 100).toString().padStart(2, '0'))
                'm' -> out.append(c.month.toString().padStart(2, '0'))
                'n' -> out.append(c.month)
                'F' -> out.append(MONTH_NAMES[c.month - 1])
                'M' -> out.append(MONTH_SHORT[c.month - 1])
                'd' -> out.append(c.day.toString().padStart(2, '0'))
                'j' -> out.append(c.day)
                'D' -> out.append(DAY_SHORT[dow])
                'l' -> out.append(DAY_NAMES[dow])
                'N' -> out.append(isoDow)
                'w' -> out.append(dow)
                'z' -> out.append(dayOfYear0(c.year, c.month, c.day))
                'W' -> out.append(isoWeekNumber(c.year, c.month, c.day).toString().padStart(2, '0'))
                't' -> out.append(daysInMonth(c.year, c.month))
                'L' -> out.append(if (isLeapYear(c.year)) '1' else '0')
                'S' -> out.append(ordinalSuffix(c.day))
                'H' -> out.append(c.hour.toString().padStart(2, '0'))
                'G' -> out.append(c.hour)
                'h' -> out.append((if (c.hour % 12 == 0) 12 else c.hour % 12).toString().padStart(2, '0'))
                'g' -> out.append(if (c.hour % 12 == 0) 12 else c.hour % 12)
                'i' -> out.append(c.minute.toString().padStart(2, '0'))
                's' -> out.append(c.second.toString().padStart(2, '0'))
                'a' -> out.append(if (c.hour < 12) "am" else "pm")
                'A' -> out.append(if (c.hour < 12) "AM" else "PM")
                'u' -> out.append(micro.toString().padStart(6, '0'))
                'v' -> out.append((micro / 1000).toString().padStart(3, '0'))
                'O' -> out.append(offsetSign).append(offH).append(offM)
                'P' -> out.append(offsetSign).append(offH).append(':').append(offM)
                'T' -> out.append(if (timezoneId == "UTC" || timezoneId == "GMT") timezoneId else "$offsetSign$offH:$offM")
                'Z' -> out.append(offsetSec)
                'U' -> out.append(epochSec)
                'c' -> out.append(formatTimestamp("Y-m-d\\TH:i:sP", epochMicros, timezoneId))
                'r' -> out.append(formatTimestamp("D, d M Y H:i:s O", epochMicros, timezoneId))
                else -> out.append(ch)
            }
            i++
        }
        return out.toString()
    }

    private fun ordinalSuffix(day: Int): String = when {
        day in 11..13 -> "th"
        day % 10 == 1 -> "st"
        day % 10 == 2 -> "nd"
        day % 10 == 3 -> "rd"
        else -> "th"
    }

    private fun parseDateTimeString(rawInput: String, baseEpochMicros: Long, defaultTz: String): Long? {
        val input = rawInput.trim()
        if (input.isEmpty()) return baseEpochMicros
        val lower = input.lowercase()

        if (lower == "now") return currentEpochMillis() * 1000L
        if (input.startsWith("@")) {
            val sec = input.substring(1).toLongOrNull() ?: return null
            return sec * 1_000_000L
        }

        val defaultOffsetSec = resolveTimezoneOffsetSeconds(defaultTz)
        val baseSec = floorDiv(baseEpochMicros, 1_000_000L)
        val baseCivil = epochSecondsToCivil(baseSec + defaultOffsetSec)

        if (lower == "today" || lower == "midnight") {
            return (civilToEpochSeconds(baseCivil.year, baseCivil.month, baseCivil.day, 0, 0, 0) - defaultOffsetSec) * 1_000_000L
        }
        if (lower == "tomorrow") {
            return (civilToEpochSeconds(baseCivil.year, baseCivil.month, baseCivil.day + 1, 0, 0, 0) - defaultOffsetSec) * 1_000_000L
        }
        if (lower == "yesterday") {
            return (civilToEpochSeconds(baseCivil.year, baseCivil.month, baseCivil.day - 1, 0, 0, 0) - defaultOffsetSec) * 1_000_000L
        }

        // ISO-8601 / SQL datetime: YYYY-MM-DD([T ]HH:MM(:SS(.ffffff)?)?)?(Z|[+-]HH:MM)?
        ISO_DATETIME_REGEX.matchEntire(input)?.let { m ->
            val y = m.groupValues[1].toInt()
            val mon = m.groupValues[2].toInt()
            val d = m.groupValues[3].toInt()
            val h = m.groupValues[4].toIntOrNull() ?: 0
            val min = m.groupValues[5].toIntOrNull() ?: 0
            val s = m.groupValues[6].toIntOrNull() ?: 0
            val frac = m.groupValues[7].take(6).padEnd(6, '0').toIntOrNull() ?: 0
            val tzPart = m.groupValues[8].trim()
            val offSec = if (tzPart.isNotEmpty()) resolveTimezoneOffsetSeconds(tzPart) else defaultOffsetSec
            val sec = civilToEpochSeconds(y, mon, d, h, min, s) - offSec
            return sec * 1_000_000L + frac
        }

        // Slash / US format: YYYY/MM/DD or MM/DD/YYYY
        SLASH_DATETIME_REGEX.matchEntire(input)?.let { m ->
            val p1 = m.groupValues[1].toInt()
            val p2 = m.groupValues[2].toInt()
            val p3 = m.groupValues[3].toInt()
            val (y, mon, d) = if (m.groupValues[1].length == 4) Triple(p1, p2, p3) else Triple(p3, p1, p2)
            val h = m.groupValues[4].toIntOrNull() ?: 0
            val min = m.groupValues[5].toIntOrNull() ?: 0
            val s = m.groupValues[6].toIntOrNull() ?: 0
            return (civilToEpochSeconds(y, mon, d, h, min, s) - defaultOffsetSec) * 1_000_000L
        }

        // Named month format: "15 Aug 2005 15:52:01 +0000" or "Mon, 15 Aug 2005 15:52:01 +0000"
        RFC_DATETIME_REGEX.matchEntire(input)?.let { m ->
            val d = m.groupValues[1].toInt()
            val mon = parseMonthName(m.groupValues[2]) ?: return null
            val y = normalizeTwoDigitYear(m.groupValues[3].toInt())
            val h = m.groupValues[4].toIntOrNull() ?: 0
            val min = m.groupValues[5].toIntOrNull() ?: 0
            val s = m.groupValues[6].toIntOrNull() ?: 0
            val tzPart = m.groupValues[7].trim()
            val offSec = if (tzPart.isNotEmpty()) resolveTimezoneOffsetSeconds(tzPart) else defaultOffsetSec
            return (civilToEpochSeconds(y, mon, d, h, min, s) - offSec) * 1_000_000L
        }

        // Relative expressions: e.g. "+1 day", "-2 weeks", "+3 months +4 hours", "next Monday", "last Friday"
        var working = baseCivil.copy()
        var matchedAny = false
        var consumedEnd = 0
        for (match in RELATIVE_TOKEN_REGEX.findAll(input)) {
            val between = input.substring(consumedEnd, match.range.first).trim()
            if (between.isNotEmpty()) break
            matchedAny = true
            consumedEnd = match.range.last + 1
            if (match.groupValues[1].isNotEmpty()) {
                val dir = match.groupValues[1].lowercase()
                val target = match.groupValues[2].lowercase()
                val targetDow = DAY_NAMES.indexOfFirst { it.lowercase() == target }
                if (targetDow >= 0) {
                    val curDow = dayOfWeekSunday0(working.year, working.month, working.day)
                    var delta = when (dir) {
                        "last", "previous" -> -((curDow - targetDow + 7) % 7).let { if (it == 0) 7 else it }
                        else -> ((targetDow - curDow + 7) % 7).let { if (it == 0 && dir == "next") 7 else it }
                    }
                    val nextSec = civilToEpochSeconds(working.year, working.month, working.day + delta, 0, 0, 0)
                    working = epochSecondsToCivil(nextSec)
                } else {
                    val sign = if (dir == "last" || dir == "previous") -1 else if (dir == "next") 1 else 0
                    applyRelativeUnit(working, sign, target)
                }
            } else {
                val amount = match.groupValues[3].toInt()
                val unit = match.groupValues[4].lowercase()
                applyRelativeUnit(working, amount, unit)
            }
        }
        if (matchedAny && input.substring(consumedEnd).isBlank()) {
            val sec = civilToEpochSeconds(working.year, working.month, working.day, working.hour, working.minute, working.second) - defaultOffsetSec
            return sec * 1_000_000L
        }

        return null
    }

    private fun applyRelativeUnit(c: CivilDateTime, amount: Int, unit: String) {
        when {
            unit.startsWith("year") -> {
                c.year += amount
                c.day = minOf(c.day, daysInMonth(c.year, c.month))
            }
            unit.startsWith("month") -> {
                var totalMonths = (c.year * 12 + (c.month - 1)) + amount
                c.year = floorDiv(totalMonths.toLong(), 12L).toInt()
                c.month = (totalMonths - c.year * 12) + 1
                c.day = minOf(c.day, daysInMonth(c.year, c.month))
            }
            unit.startsWith("week") -> c.day += amount * 7
            unit.startsWith("day") -> c.day += amount
            unit.startsWith("hour") -> c.hour += amount
            unit.startsWith("min") -> c.minute += amount
            unit.startsWith("sec") -> c.second += amount
        }
        val normalized = epochSecondsToCivil(civilToEpochSeconds(c.year, c.month, c.day, c.hour, c.minute, c.second))
        c.year = normalized.year
        c.month = normalized.month
        c.day = normalized.day
        c.hour = normalized.hour
        c.minute = normalized.minute
        c.second = normalized.second
    }

    private fun parseByFormat(format: String, input: String, timezoneId: String): Long? {
        var year = 1970
        var month = 1
        var day = 1
        var hour = 0
        var minute = 0
        var second = 0
        var fi = 0
        var ii = 0
        fun readDigits(maxDigits: Int): Int? {
            val start = ii
            while (ii < input.length && (ii - start) < maxDigits && input[ii] in '0'..'9') ii++
            return if (ii > start) input.substring(start, ii).toInt() else null
        }
        while (fi < format.length) {
            val fch = format[fi++]
            when (fch) {
                '\\' -> if (fi < format.length) {
                    val lit = format[fi++]
                    if (ii >= input.length || input[ii] != lit) return null
                    ii++
                }
                'Y' -> year = readDigits(4) ?: return null
                'y' -> year = normalizeTwoDigitYear(readDigits(2) ?: return null)
                'm', 'n' -> month = readDigits(2) ?: return null
                'd', 'j' -> day = readDigits(2) ?: return null
                'H', 'G', 'h', 'g' -> hour = readDigits(2) ?: return null
                'i' -> minute = readDigits(2) ?: return null
                's' -> second = readDigits(2) ?: return null
                ' ' -> while (ii < input.length && input[ii].isWhitespace()) ii++
                else -> {
                    if (ii >= input.length || input[ii] != fch) return null
                    ii++
                }
            }
        }
        val offSec = resolveTimezoneOffsetSeconds(timezoneId)
        return (civilToEpochSeconds(year, month, day, hour, minute, second) - offSec) * 1_000_000L
    }

    private fun parseMonthName(raw: String): Int? {
        val lower = raw.lowercase()
        val idxFull = MONTH_NAMES.indexOfFirst { it.lowercase() == lower }
        if (idxFull >= 0) return idxFull + 1
        val idxShort = MONTH_SHORT.indexOfFirst { it.lowercase() == lower }
        return if (idxShort >= 0) idxShort + 1 else null
    }

    private fun normalizeTwoDigitYear(y: Int): Int =
        if (y in 0..69) 2000 + y else if (y in 70..99) 1900 + y else y

    private fun parseIsoInterval(spec: String): DateIntervalData? {
        val m = ISO_INTERVAL_REGEX.matchEntire(spec.trim()) ?: return null
        val y = m.groupValues[1].toIntOrNull() ?: 0
        val mon = m.groupValues[2].toIntOrNull() ?: 0
        val w = m.groupValues[3].toIntOrNull() ?: 0
        val d = (m.groupValues[4].toIntOrNull() ?: 0) + w * 7
        val h = m.groupValues[5].toIntOrNull() ?: 0
        val min = m.groupValues[6].toIntOrNull() ?: 0
        val s = m.groupValues[7].toIntOrNull() ?: 0
        return DateIntervalData(y = y, m = mon, d = d, h = h, i = min, s = s)
    }

    private fun applyInterval(epochMicros: Long, timezoneId: String, iv: DateIntervalData, subtract: Boolean): Long {
        val sign = if ((iv.invert == 1) xor subtract) -1 else 1
        val offSec = resolveTimezoneOffsetSeconds(timezoneId)
        val sec = floorDiv(epochMicros, 1_000_000L)
        val remMicros = epochMicros - sec * 1_000_000L
        val c = epochSecondsToCivil(sec + offSec)
        if (iv.y != 0) applyRelativeUnit(c, sign * iv.y, "years")
        if (iv.m != 0) applyRelativeUnit(c, sign * iv.m, "months")
        if (iv.d != 0) applyRelativeUnit(c, sign * iv.d, "days")
        if (iv.h != 0) applyRelativeUnit(c, sign * iv.h, "hours")
        if (iv.i != 0) applyRelativeUnit(c, sign * iv.i, "minutes")
        if (iv.s != 0) applyRelativeUnit(c, sign * iv.s, "seconds")
        val nextSec = civilToEpochSeconds(c.year, c.month, c.day, c.hour, c.minute, c.second) - offSec
        return nextSec * 1_000_000L + remMicros
    }

    private fun computeDiff(d1: DateTimeData, d2: DateTimeData, absolute: Boolean): DateIntervalData {
        val invert = if (!absolute && d2.epochMicros < d1.epochMicros) 1 else 0
        val startMicros = minOf(d1.epochMicros, d2.epochMicros)
        val endMicros = maxOf(d1.epochMicros, d2.epochMicros)
        val diffSec = (endMicros - startMicros) / 1_000_000L
        val totalDays = diffSec / 86400L

        val sCiv = epochSecondsToCivil(floorDiv(startMicros, 1_000_000L) + resolveTimezoneOffsetSeconds(d1.timezoneId))
        val eCiv = epochSecondsToCivil(floorDiv(endMicros, 1_000_000L) + resolveTimezoneOffsetSeconds(d2.timezoneId))

        var years = eCiv.year - sCiv.year
        var months = eCiv.month - sCiv.month
        var days = eCiv.day - sCiv.day
        var hours = eCiv.hour - sCiv.hour
        var mins = eCiv.minute - sCiv.minute
        var secs = eCiv.second - sCiv.second

        if (secs < 0) { secs += 60; mins-- }
        if (mins < 0) { mins += 60; hours-- }
        if (hours < 0) { hours += 24; days-- }
        if (days < 0) {
            val prevMonth = if (eCiv.month == 1) 12 else eCiv.month - 1
            val prevYear = if (eCiv.month == 1) eCiv.year - 1 else eCiv.year
            days += daysInMonth(prevYear, prevMonth)
            months--
        }
        if (months < 0) { months += 12; years-- }

        return DateIntervalData(years, months, days, hours, mins, secs, invert, totalDays)
    }

    private fun syncIntervalObject(obj: PhpValue.PhpObject, data: DateIntervalData) {
        obj.nativeData = data
        obj.writePropertyRaw("y", PhpValue.PhpInt(data.y.toLong()))
        obj.writePropertyRaw("m", PhpValue.PhpInt(data.m.toLong()))
        obj.writePropertyRaw("d", PhpValue.PhpInt(data.d.toLong()))
        obj.writePropertyRaw("h", PhpValue.PhpInt(data.h.toLong()))
        obj.writePropertyRaw("i", PhpValue.PhpInt(data.i.toLong()))
        obj.writePropertyRaw("s", PhpValue.PhpInt(data.s.toLong()))
        obj.writePropertyRaw("invert", PhpValue.PhpInt(data.invert.toLong()))
        obj.writePropertyRaw("days", PhpValue.PhpInt(data.totalDays))
    }

    private fun formatInterval(fmt: String, d: DateIntervalData): String {
        val out = StringBuilder(fmt.length)
        var i = 0
        while (i < fmt.length) {
            if (fmt[i] == '%' && i + 1 < fmt.length) {
                when (fmt[i + 1]) {
                    'Y' -> out.append(d.y.toString().padStart(2, '0'))
                    'y' -> out.append(d.y)
                    'M' -> out.append(d.m.toString().padStart(2, '0'))
                    'm' -> out.append(d.m)
                    'D' -> out.append(d.d.toString().padStart(2, '0'))
                    'd' -> out.append(d.d)
                    'a' -> out.append(d.totalDays)
                    'H' -> out.append(d.h.toString().padStart(2, '0'))
                    'h' -> out.append(d.h)
                    'I' -> out.append(d.i.toString().padStart(2, '0'))
                    'i' -> out.append(d.i)
                    'S' -> out.append(d.s.toString().padStart(2, '0'))
                    's' -> out.append(d.s)
                    'R' -> out.append(if (d.invert == 1) '-' else '+')
                    'r' -> if (d.invert == 1) out.append('-')
                    '%' -> out.append('%')
                    else -> out.append('%').append(fmt[i + 1])
                }
                i += 2
            } else {
                out.append(fmt[i++])
            }
        }
        return out.toString()
    }

    private fun floorDiv(a: Long, b: Long): Long {
        val q = a / b
        return if ((a xor b) < 0 && q * b != a) q - 1 else q
    }
}
