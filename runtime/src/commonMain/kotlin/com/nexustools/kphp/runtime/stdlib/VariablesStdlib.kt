package com.nexustools.kphp.runtime.stdlib

import com.nexustools.knode.buffer.KNodeBufferEncoding
import com.nexustools.knode.loop.KNodeEventLoop
import com.nexustools.knode.modules.crypto.KNodeCrypto
import com.nexustools.knode.runtime.KNodeProcess
import com.nexustools.kphp.optimizer.PhpCompileTimeValue
import com.nexustools.kphp.optimizer.PhpOptResult
import com.nexustools.kphp.runtime.PhpClassMeta
import com.nexustools.kphp.runtime.PhpContext
import com.nexustools.kphp.runtime.PhpEngine
import com.nexustools.kphp.runtime.PhpError
import com.nexustools.kphp.runtime.PhpExitSignal
import com.nexustools.kphp.runtime.PhpFunction
import com.nexustools.kphp.runtime.PhpIdentifiers
import com.nexustools.kphp.runtime.PhpLiteralCell
import com.nexustools.kphp.runtime.PhpProtocolNames
import com.nexustools.kphp.runtime.PhpReference
import com.nexustools.kphp.runtime.PhpTypeError
import com.nexustools.kphp.runtime.PhpValue
import com.nexustools.kphp.runtime.PhpVisibility
import kotlin.coroutines.cancellation.CancellationException

/**
 * PHP variable inspection, type conversion, scope extraction, and binary-safe
 * `serialize()` / `unserialize()` stdlib module.
 */
object VariablesStdlib {
    const val EXTR_OVERWRITE: Int = 0
    const val EXTR_SKIP: Int = 1
    const val EXTR_PREFIX_SAME: Int = 2
    const val EXTR_PREFIX_ALL: Int = 3
    const val EXTR_PREFIX_INVALID: Int = 4
    const val EXTR_PREFIX_IF_EXISTS: Int = 5
    const val EXTR_IF_EXISTS: Int = 6
    const val EXTR_REFS: Int = 256

    val functions: List<PhpFunction> = listOf(
        PhpFunction("serialize") { ctx, args ->
            serializeValue(ctx, args.getOrNull(0)?.get() ?: PhpValue.PhpNull)
        },
        PhpFunction("unserialize") { ctx, args ->
            val data = args.getOrNull(0)?.get() ?: PhpValue.PhpNull
            val options = args.getOrNull(1)?.get() as? PhpValue.PhpArray
            unserializeValue(ctx, data, options)
        },
        PhpFunction("var_dump") { ctx, args ->
            for (arg in args) {
                ctx.echo(formatVarDump(ctx, arg.get(), 0))
            }
            PhpValue.PhpNull
        },
        PhpFunction("debug_zval_dump") { ctx, args ->
            for (arg in args) {
                ctx.echo(formatVarDump(ctx, arg.get(), 0, showRefcount = true))
            }
            PhpValue.PhpNull
        },
        PhpFunction("print_r") { ctx, args ->
            val value = args.getOrNull(0)?.get() ?: PhpValue.PhpNull
            val returnOutput = args.getOrNull(1)?.get()?.isTruthy() == true
            val formatted = formatPrintR(ctx, value, 0)
            if (returnOutput) {
                PhpValue.PhpString.fromString(formatted)
            } else {
                ctx.echo(formatted)
                PhpValue.PhpBool.TRUE
            }
        },
        PhpFunction("var_export") { ctx, args ->
            val value = args.getOrNull(0)?.get() ?: PhpValue.PhpNull
            val returnOutput = args.getOrNull(1)?.get()?.isTruthy() == true
            val formatted = formatVarExport(ctx, value, 0)
            if (returnOutput) {
                PhpValue.PhpString.fromString(formatted)
            } else {
                ctx.echo(formatted)
                PhpValue.PhpNull
            }
        },
        PhpFunction("is_array", astOptimizer = { _, args ->
            val arg = args.firstOrNull() ?: return@PhpFunction PhpOptResult.Leave
            PhpOptResult.Value(PhpCompileTimeValue.BoolVal(arg is PhpCompileTimeValue.ArrayVal))
        }) { _, args ->
            PhpValue.PhpBool.of(args.getOrNull(0)?.get() is PhpValue.PhpArray)
        },
        PhpFunction("is_bool", astOptimizer = { _, args ->
            val arg = args.firstOrNull() ?: return@PhpFunction PhpOptResult.Leave
            PhpOptResult.Value(PhpCompileTimeValue.BoolVal(arg is PhpCompileTimeValue.BoolVal))
        }) { _, args ->
            PhpValue.PhpBool.of(args.getOrNull(0)?.get() is PhpValue.PhpBool)
        },
        PhpFunction("is_float", astOptimizer = { _, args ->
            val arg = args.firstOrNull() ?: return@PhpFunction PhpOptResult.Leave
            PhpOptResult.Value(PhpCompileTimeValue.BoolVal(arg is PhpCompileTimeValue.FloatVal))
        }) { _, args ->
            PhpValue.PhpBool.of(args.getOrNull(0)?.get() is PhpValue.PhpFloat)
        },
        PhpFunction("is_double") { _, args ->
            PhpValue.PhpBool.of(args.getOrNull(0)?.get() is PhpValue.PhpFloat)
        },
        PhpFunction("is_int", astOptimizer = { _, args ->
            val arg = args.firstOrNull() ?: return@PhpFunction PhpOptResult.Leave
            PhpOptResult.Value(PhpCompileTimeValue.BoolVal(arg is PhpCompileTimeValue.IntVal))
        }) { _, args ->
            PhpValue.PhpBool.of(args.getOrNull(0)?.get() is PhpValue.PhpInt)
        },
        PhpFunction("is_integer") { _, args ->
            PhpValue.PhpBool.of(args.getOrNull(0)?.get() is PhpValue.PhpInt)
        },
        PhpFunction("is_long") { _, args ->
            PhpValue.PhpBool.of(args.getOrNull(0)?.get() is PhpValue.PhpInt)
        },
        PhpFunction("is_null", astOptimizer = { _, args ->
            val arg = args.firstOrNull() ?: return@PhpFunction PhpOptResult.Leave
            PhpOptResult.Value(PhpCompileTimeValue.BoolVal(arg is PhpCompileTimeValue.NullVal))
        }) { _, args ->
            PhpValue.PhpBool.of(args.getOrNull(0)?.get() is PhpValue.PhpNull)
        },
        PhpFunction("is_numeric", astOptimizer = { _, args ->
            val arg = args.firstOrNull() ?: return@PhpFunction PhpOptResult.Leave
            val isNum = when (arg) {
                is PhpCompileTimeValue.IntVal -> true
                is PhpCompileTimeValue.FloatVal -> !arg.value.isNaN()
                is PhpCompileTimeValue.StrVal -> PhpValue.parseStrictNumeric(arg.value) != null
                else -> false
            }
            PhpOptResult.Value(PhpCompileTimeValue.BoolVal(isNum))
        }) { _, args ->
            val v = args.getOrNull(0)?.get() ?: PhpValue.PhpNull
            val res = when (v) {
                is PhpValue.PhpInt -> true
                is PhpValue.PhpFloat -> !v.value.isNaN()
                is PhpValue.PhpString -> v.isNumericStrict()
                else -> false
            }
            PhpValue.PhpBool.of(res)
        },
        PhpFunction("is_object") { _, args ->
            val v = args.getOrNull(0)?.get() ?: PhpValue.PhpNull
            PhpValue.PhpBool.of(
                v is PhpValue.PhpObject ||
                    v is PhpValue.PhpClosure ||
                    v is PhpValue.PhpGenerator ||
                    v is PhpValue.PhpFiber ||
                    v is PhpValue.PhpEnumCase
            )
        },
        PhpFunction("is_scalar", astOptimizer = { _, args ->
            val arg = args.firstOrNull() ?: return@PhpFunction PhpOptResult.Leave
            val scalar = arg is PhpCompileTimeValue.BoolVal ||
                arg is PhpCompileTimeValue.IntVal ||
                arg is PhpCompileTimeValue.FloatVal ||
                arg is PhpCompileTimeValue.StrVal
            PhpOptResult.Value(PhpCompileTimeValue.BoolVal(scalar))
        }) { _, args ->
            val v = args.getOrNull(0)?.get() ?: PhpValue.PhpNull
            PhpValue.PhpBool.of(v is PhpValue.PhpBool || v is PhpValue.PhpInt || v is PhpValue.PhpFloat || v is PhpValue.PhpString)
        },
        PhpFunction("is_string", astOptimizer = { _, args ->
            val arg = args.firstOrNull() ?: return@PhpFunction PhpOptResult.Leave
            PhpOptResult.Value(PhpCompileTimeValue.BoolVal(arg is PhpCompileTimeValue.StrVal))
        }) { _, args ->
            PhpValue.PhpBool.of(args.getOrNull(0)?.get() is PhpValue.PhpString)
        },
        PhpFunction("is_iterable") { _, args ->
            val v = args.getOrNull(0)?.get() ?: PhpValue.PhpNull
            val iterable = v is PhpValue.PhpArray ||
                v is PhpValue.PhpGenerator ||
                (v is PhpValue.PhpObject && v.classMeta.implementsInterfaceCanonical(PhpProtocolNames.TRAVERSABLE))
            PhpValue.PhpBool.of(iterable)
        },
        PhpFunction("is_countable") { _, args ->
            val v = args.getOrNull(0)?.get() ?: PhpValue.PhpNull
            val countable = v is PhpValue.PhpArray ||
                (v is PhpValue.PhpObject && v.classMeta.implementsInterfaceCanonical(PhpProtocolNames.COUNTABLE))
            PhpValue.PhpBool.of(countable)
        },
        PhpFunction("is_resource") { _, args ->
            val v = args.getOrNull(0)?.get() ?: PhpValue.PhpNull
            PhpValue.PhpBool.of(v is PhpValue.PhpResource && v.isOpen)
        },
        PhpFunction("gettype") { _, args ->
            val v = args.getOrNull(0)?.get() ?: PhpValue.PhpNull
            val t = when (v) {
                PhpValue.PhpNull -> "NULL"
                is PhpValue.PhpBool -> "boolean"
                is PhpValue.PhpInt -> "integer"
                is PhpValue.PhpFloat -> "double"
                is PhpValue.PhpString -> "string"
                is PhpValue.PhpArray -> "array"
                is PhpValue.PhpResource -> if (v.isOpen) "resource" else "resource (closed)"
                is PhpValue.PhpObject,
                is PhpValue.PhpClosure,
                is PhpValue.PhpGenerator,
                is PhpValue.PhpFiber,
                is PhpValue.PhpEnumCase -> "object"
            }
            PhpValue.PhpString.fromString(t)
        },
        PhpFunction("get_debug_type") { ctx, args ->
            val v = args.getOrNull(0)?.get() ?: PhpValue.PhpNull
            PhpValue.PhpString.fromString(ctx.getDebugType(v))
        },
        PhpFunction("settype") { ctx, args ->
            val ref = args.getOrNull(0) ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val typeStr = (args.getOrNull(1)?.get() ?: PhpValue.PhpNull).toPhpString(ctx).lowercase()
            val v = ref.get()
            val converted = when (typeStr) {
                "boolean", "bool" -> PhpValue.PhpBool.of(v.isTruthy())
                "integer", "int" -> PhpValue.PhpInt(v.toPhpInt())
                "float", "double" -> PhpValue.PhpFloat(v.toPhpFloat())
                "string" -> PhpValue.PhpString.fromBytes(v.toPhpBytes())
                "array" -> when (v) {
                    is PhpValue.PhpArray -> v
                    PhpValue.PhpNull -> PhpValue.PhpArray()
                    is PhpValue.PhpObject -> PhpValue.PhpArray().apply {
                        for ((k, pv) in v.allSlotEntries()) set(k, pv)
                    }
                    else -> PhpValue.PhpArray.listOf(v)
                }
                "null" -> PhpValue.PhpNull
                else -> return@PhpFunction PhpValue.PhpBool.FALSE
            }
            ref.set(converted)
            PhpValue.PhpBool.TRUE
        },
        PhpFunction("get_class") { ctx, args ->
            val v = args.getOrNull(0)?.get()
            if (v == null || v is PhpValue.PhpNull) {
                val cur = ctx.currentClass?.originalName
                if (cur != null) PhpValue.PhpString.fromString(cur) else PhpValue.PhpBool.FALSE
            } else {
                val name = when (v) {
                    is PhpValue.PhpObject -> v.classMeta.originalName
                    is PhpValue.PhpClosure -> "Closure"
                    is PhpValue.PhpGenerator -> "Generator"
                    is PhpValue.PhpFiber -> "Fiber"
                    is PhpValue.PhpEnumCase -> v.enumMeta.originalName
                    else -> throw PhpTypeError("get_class(): Argument #1 (\$object) must be of type object, ${ctx.getDebugType(v)} given")
                }
                PhpValue.PhpString.fromString(name)
            }
        },
        PhpFunction("get_called_class") { ctx, _ ->
            val called = ctx.currentCalledClass ?: ctx.currentClass
                ?: throw PhpError("get_called_class() must be called from within a class", phpFile = ctx.currentFile, phpLine = ctx.currentLine)
            PhpValue.PhpString.fromString(called.originalName)
        },
        PhpFunction("get_parent_class") { ctx, args ->
            val arg = args.getOrNull(0)?.get()
            val cls = when (arg) {
                null, PhpValue.PhpNull -> ctx.currentClass
                is PhpValue.PhpObject -> arg.classMeta
                is PhpValue.PhpString -> ctx.tryResolveClass(arg.asUtf8String())
                else -> null
            }
            val parent = cls?.parentClass
            if (parent != null) PhpValue.PhpString.fromString(parent.originalName) else PhpValue.PhpBool.FALSE
        },
        PhpFunction("is_a") { ctx, args ->
            val objOrClass = args.getOrNull(0)?.get() ?: PhpValue.PhpNull
            val className = (args.getOrNull(1)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            val allowString = args.getOrNull(2)?.get()?.isTruthy() == true
            val result = when {
                objOrClass is PhpValue.PhpObject -> ctx.isInstanceOf(objOrClass, className)
                objOrClass is PhpValue.PhpEnumCase -> ctx.isInstanceOf(objOrClass, className)
                allowString && objOrClass is PhpValue.PhpString -> {
                    val cls = ctx.tryResolveClass(objOrClass.asUtf8String())
                    cls != null && cls.isSubclassOf(className)
                }
                else -> false
            }
            PhpValue.PhpBool.of(result)
        },
        PhpFunction("is_subclass_of") { ctx, args ->
            val objOrClass = args.getOrNull(0)?.get() ?: PhpValue.PhpNull
            val className = (args.getOrNull(1)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            val allowString = args.getOrNull(2)?.get()?.isTruthy() ?: true
            val targetNorm = PhpIdentifiers.normalizeRegistryName(className)
            val cls = when {
                objOrClass is PhpValue.PhpObject -> objOrClass.classMeta
                allowString && objOrClass is PhpValue.PhpString -> ctx.tryResolveClass(objOrClass.asUtf8String())
                else -> null
            }
            if (cls == null) {
                PhpValue.PhpBool.FALSE
            } else {
                val parentMatch = cls.parentClass?.isSubclassOfCanonical(targetNorm) == true
                val ifaceMatch = cls.implementsInterfaceCanonical(targetNorm)
                PhpValue.PhpBool.of(parentMatch || ifaceMatch)
            }
        },
        PhpFunction("get_object_vars") { ctx, args ->
            val v = args.getOrNull(0)?.get() ?: PhpValue.PhpNull
            if (v !is PhpValue.PhpObject) {
                throw PhpTypeError("get_object_vars(): Argument #1 (\$object) must be of type object, ${ctx.getDebugType(v)} given")
            }
            val result = PhpValue.PhpArray()
            for ((k, propVal) in v.publicPropertyEntries()) {
                result[k] = propVal
            }
            result
        },
        PhpFunction("get_class_methods") { ctx, args ->
            val arg = args.getOrNull(0)?.get() ?: PhpValue.PhpNull
            val cls = when (arg) {
                is PhpValue.PhpObject -> arg.classMeta
                is PhpValue.PhpString -> ctx.tryResolveClass(arg.asUtf8String())
                else -> null
            } ?: return@PhpFunction PhpValue.PhpNull
            val result = PhpValue.PhpArray()
            for (m in cls.methods.values) {
                if (m.visibility == PhpVisibility.PUBLIC || ctx.currentClass?.registryName == cls.registryName) {
                    result.append(PhpValue.PhpString.fromString(m.name))
                }
            }
            result
        },
        PhpFunction("get_class_vars") { ctx, args ->
            val className = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            val cls = ctx.tryResolveClass(className) ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val result = PhpValue.PhpArray()
            for (p in cls.properties.values) {
                if (p.visibility == PhpVisibility.PUBLIC) {
                    val v = if (p.isStatic) cls.staticProperties[p.name]?.get() ?: p.defaultValue else p.defaultValue
                    result[p.name] = v
                }
            }
            result
        },
        PhpFunction("uniqid") { ctx, args ->
            val prefix = args.getOrNull(0)?.get()?.toPhpString(ctx) ?: ""
            val moreEntropy = args.getOrNull(1)?.get()?.isTruthy() == true
            val nowMs = KNodeEventLoop.default.hook.currentTimeMillis()
            val sec = nowMs / 1000L
            val usec = (nowMs % 1000L) * 1000L + (KNodeCrypto.randomInt(0, 999))
            val secHex = sec.toString(16).padStart(8, '0')
            val usecHex = usec.toString(16).padStart(5, '0')
            val suffix = if (moreEntropy) {
                val rnd = KNodeCrypto.randomInt(10000000, 99999999)
                ".$rnd"
            } else {
                ""
            }
            PhpValue.PhpString.fromString("$prefix$secHex$usecHex$suffix")
        },
        PhpFunction("intval") { _, args ->
            val v = args.getOrNull(0)?.get() ?: PhpValue.PhpNull
            val base = args.getOrNull(1)?.get()?.toPhpInt()?.toInt() ?: 10
            val res = if (v is PhpValue.PhpString) {
                PhpValue.parseLeadingPhpInt(v.asUtf8String(), base)
            } else {
                v.toPhpInt()
            }
            PhpValue.PhpInt(res)
        },
        PhpFunction("floatval") { _, args ->
            PhpValue.PhpFloat((args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpFloat())
        },
        PhpFunction("doubleval") { _, args ->
            PhpValue.PhpFloat((args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpFloat())
        },
        PhpFunction("strval") { ctx, args ->
            val v = args.getOrNull(0)?.get() ?: PhpValue.PhpNull
            if (v is PhpValue.PhpString) v else PhpValue.PhpString.fromString(v.toPhpString(ctx))
        },
        PhpFunction("boolval") { _, args ->
            PhpValue.PhpBool.of((args.getOrNull(0)?.get() ?: PhpValue.PhpNull).isTruthy())
        },
        PhpFunction("getenv") { ctx, args ->
            val arg = args.getOrNull(0)?.get()
            if (arg == null || arg is PhpValue.PhpNull) {
                val arr = PhpValue.PhpArray()
                for ((k, v) in ctx.env) arr[k] = PhpValue.PhpString.fromString(v)
                for ((k, v) in KNodeProcess.env) {
                    if (!arr.containsKey(PhpValue.PhpArray.StrKey(k))) {
                        arr[k] = PhpValue.PhpString.fromString(v)
                    }
                }
                arr
            } else {
                val name = arg.toPhpString(ctx)
                val found = ctx.env[name] ?: KNodeProcess.env[name]
                if (found != null) PhpValue.PhpString.fromString(found) else PhpValue.PhpBool.FALSE
            }
        },
        PhpFunction("putenv") { ctx, args ->
            val setting = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            val eq = setting.indexOf('=')
            if (eq > 0) {
                val key = setting.substring(0, eq)
                val valStr = setting.substring(eq + 1)
                ctx.env[key] = valStr
                ctx.superglobals.envArray[key] = PhpValue.PhpString.fromString(valStr)
                PhpValue.PhpBool.TRUE
            } else if (setting.isNotEmpty()) {
                ctx.env.remove(setting)
                ctx.superglobals.envArray.remove(PhpValue.PhpArray.StrKey(setting))
                PhpValue.PhpBool.TRUE
            } else {
                PhpValue.PhpBool.FALSE
            }
        },
        PhpFunction("compact") { ctx, args ->
            val result = PhpValue.PhpArray()
            fun collect(v: PhpValue) {
                when (v) {
                    is PhpValue.PhpString -> {
                        val name = v.asUtf8String()
                        if (ctx.hasCallerVar(name)) {
                            result[name] = ctx.getCallerVar(name)
                        }
                    }
                    is PhpValue.PhpArray -> {
                        for (elem in v.values()) collect(elem)
                    }
                    else -> Unit
                }
            }
            for (arg in args) collect(arg.get())
            result
        },
        PhpFunction("extract") { ctx, args ->
            val array = args.getOrNull(0)?.get() as? PhpValue.PhpArray ?: return@PhpFunction PhpValue.PhpInt(0L)
            val flags = args.getOrNull(1)?.get()?.toPhpInt()?.toInt() ?: EXTR_OVERWRITE
            val prefix = args.getOrNull(2)?.get()?.toPhpString(ctx) ?: ""
            val useRefs = (flags and EXTR_REFS) != 0
            val mode = flags and 0xFF
            var count = 0
            for ((k, v) in array.entriesList()) {
                val rawKey = k.toString()
                val validIdent = isValidPhpVarName(rawKey)
                val exists = ctx.hasCallerVar(rawKey)
                val targetName: String? = when (mode) {
                    EXTR_SKIP -> if (exists || !validIdent) null else rawKey
                    EXTR_PREFIX_SAME -> if (!validIdent) null else if (exists) "${prefix}_$rawKey" else rawKey
                    EXTR_PREFIX_ALL -> if (prefix.isEmpty()) (if (validIdent) rawKey else null) else "${prefix}_$rawKey"
                    EXTR_PREFIX_INVALID -> if (!validIdent) "${prefix}_$rawKey" else rawKey
                    EXTR_IF_EXISTS -> if (exists && validIdent) rawKey else null
                    EXTR_PREFIX_IF_EXISTS -> if (exists && validIdent) "${prefix}_$rawKey" else null
                    else -> if (validIdent) rawKey else null
                }
                if (targetName != null && isValidPhpVarName(targetName)) {
                    if (useRefs) {
                        ctx.setCallerVarRef(targetName, array.getOrCreateRef(k))
                    } else {
                        ctx.setCallerVar(targetName, v)
                    }
                    count++
                }
            }
            PhpValue.PhpInt(count.toLong())
        }
    )

    fun register(engine: PhpEngine) {
        engine.registerConstant("EXTR_OVERWRITE", PhpValue.PhpInt(EXTR_OVERWRITE.toLong()))
        engine.registerConstant("EXTR_SKIP", PhpValue.PhpInt(EXTR_SKIP.toLong()))
        engine.registerConstant("EXTR_PREFIX_SAME", PhpValue.PhpInt(EXTR_PREFIX_SAME.toLong()))
        engine.registerConstant("EXTR_PREFIX_ALL", PhpValue.PhpInt(EXTR_PREFIX_ALL.toLong()))
        engine.registerConstant("EXTR_PREFIX_INVALID", PhpValue.PhpInt(EXTR_PREFIX_INVALID.toLong()))
        engine.registerConstant("EXTR_PREFIX_IF_EXISTS", PhpValue.PhpInt(EXTR_PREFIX_IF_EXISTS.toLong()))
        engine.registerConstant("EXTR_IF_EXISTS", PhpValue.PhpInt(EXTR_IF_EXISTS.toLong()))
        engine.registerConstant("EXTR_REFS", PhpValue.PhpInt(EXTR_REFS.toLong()))
        engine.registerFunctions(functions)
    }

    // --- Pure-Kotlin Binary-Safe PHP Serialize ---

    fun serializeValue(ctx: PhpContext?, value: PhpValue): PhpValue.PhpString {
        val out = ByteArrayBuilder()
        val objectIds = HashMap<Int, Int>()
        var nextId = 1

        fun writeRaw(text: String) {
            out.append(text.encodeToByteArray())
        }

        fun writeBytesString(bytes: ByteArray) {
            writeRaw("s:")
            writeRaw(bytes.size.toString())
            writeRaw(":\"")
            out.append(bytes)
            writeRaw("\";")
        }

        fun writeKey(key: PhpValue.PhpArray.Key) {
            when (key) {
                is PhpValue.PhpArray.IntKey -> {
                    writeRaw("i:")
                    writeRaw(key.value.toString())
                    writeRaw(";")
                }
                is PhpValue.PhpArray.StrKey -> {
                    writeBytesString(key.value.encodeToByteArray())
                }
            }
        }

        fun writeValue(v: PhpValue) {
            when (v) {
                PhpValue.PhpNull -> {
                    nextId++
                    writeRaw("N;")
                }
                is PhpValue.PhpBool -> {
                    nextId++
                    writeRaw(if (v.value) "b:1;" else "b:0;")
                }
                is PhpValue.PhpInt -> {
                    nextId++
                    writeRaw("i:")
                    writeRaw(v.value.toString())
                    writeRaw(";")
                }
                is PhpValue.PhpFloat -> {
                    nextId++
                    writeRaw("d:")
                    writeRaw(
                        when {
                            v.value.isNaN() -> "NAN"
                            v.value == Double.POSITIVE_INFINITY -> "INF"
                            v.value == Double.NEGATIVE_INFINITY -> "-INF"
                            else -> PhpValue.formatPhpFloat(v.value)
                        }
                    )
                    writeRaw(";")
                }
                is PhpValue.PhpString -> {
                    nextId++
                    writeBytesString(v.unsafeBytes())
                }
                is PhpValue.PhpArray -> {
                    nextId++
                    val entries = v.entriesList()
                    writeRaw("a:")
                    writeRaw(entries.size.toString())
                    writeRaw(":{")
                    for ((k, elem) in entries) {
                        writeKey(k)
                        writeValue(elem)
                    }
                    writeRaw("}")
                }
                is PhpValue.PhpEnumCase -> {
                    nextId++
                    val spec = "${v.enumMeta.name}:${v.caseName}".encodeToByteArray()
                    writeRaw("E:")
                    writeRaw(spec.size.toString())
                    writeRaw(":\"")
                    out.append(spec)
                    writeRaw("\";")
                }
                is PhpValue.PhpObject -> {
                    val existingId = objectIds[v.objectId]
                    if (existingId != null) {
                        nextId++
                        writeRaw("r:")
                        writeRaw(existingId.toString())
                        writeRaw(";")
                        return
                    }
                    objectIds[v.objectId] = nextId++
                    val classBytes = v.classMeta.name.encodeToByteArray()

                    if (ctx != null && v.classMeta.hasMagicSerialize) {
                        val serMethod = v.classMeta.getMethodCanonical(PhpProtocolNames.SERIALIZE)
                        val data = serMethod?.invoker?.invoke(ctx, v, emptyList()) as? PhpValue.PhpArray
                            ?: throw PhpTypeError("${v.classMeta.name}::__serialize() must return an array")
                        val entries = data.entriesList()
                        writeRaw("O:")
                        writeRaw(classBytes.size.toString())
                        writeRaw(":\"")
                        out.append(classBytes)
                        writeRaw("\":")
                        writeRaw(entries.size.toString())
                        writeRaw(":{")
                        for ((k, elem) in entries) {
                            writeKey(k)
                            writeValue(elem)
                        }
                        writeRaw("}")
                        return
                    }

                    if (ctx != null && v.classMeta.implementsInterfaceCanonical(PhpProtocolNames.SERIALIZABLE)) {
                        val customSer = v.classMeta.getMethodCanonical("serialize")
                        if (customSer?.invoker != null) {
                            val res = customSer.invoker.invoke(ctx, v, emptyList())
                            if (res !is PhpValue.PhpNull) {
                                val payloadBytes = res.toPhpBytes()
                                writeRaw("C:")
                                writeRaw(classBytes.size.toString())
                                writeRaw(":\"")
                                out.append(classBytes)
                                writeRaw("\":")
                                writeRaw(payloadBytes.size.toString())
                                writeRaw(":{")
                                out.append(payloadBytes)
                                writeRaw("}")
                                return
                            }
                        }
                    }

                    val propEntries: List<Pair<ByteArray, PhpValue>> = if (ctx != null && v.classMeta.hasMagicSleep) {
                        val sleepRes = v.classMeta.getMethodCanonical(PhpProtocolNames.SLEEP)?.invoker?.invoke(ctx, v, emptyList())
                            as? PhpValue.PhpArray ?: PhpValue.PhpArray()
                        sleepRes.values().map { nameVal ->
                            val propName = nameVal.toPhpString(ctx)
                            val mangled = manglePropertyName(v.classMeta, propName)
                            val propVal = v.readPropertyRaw(propName) ?: PhpValue.PhpNull
                            mangled to propVal
                        }
                    } else {
                        v.allSlotEntries().map { (propName, propVal) ->
                            manglePropertyName(v.classMeta, propName) to propVal
                        }
                    }

                    writeRaw("O:")
                    writeRaw(classBytes.size.toString())
                    writeRaw(":\"")
                    out.append(classBytes)
                    writeRaw("\":")
                    writeRaw(propEntries.size.toString())
                    writeRaw(":{")
                    for ((mangledKey, propVal) in propEntries) {
                        writeBytesString(mangledKey)
                        writeValue(propVal)
                    }
                    writeRaw("}")
                }
                is PhpValue.PhpClosure -> throw PhpTypeError("Serialization of 'Closure' is not allowed")
                is PhpValue.PhpGenerator -> throw PhpTypeError("Serialization of 'Generator' is not allowed")
                is PhpValue.PhpFiber -> throw PhpTypeError("Serialization of 'Fiber' is not allowed")
                is PhpValue.PhpResource -> {
                    nextId++
                    writeRaw("i:0;")
                }
            }
        }

        writeValue(value)
        return PhpValue.PhpString.fromBytes(out.toByteArray())
    }

    private fun manglePropertyName(cls: PhpClassMeta, propName: String): ByteArray {
        val meta = cls.properties[propName] ?: return propName.encodeToByteArray()
        return when (meta.visibility) {
            PhpVisibility.PUBLIC -> propName.encodeToByteArray()
            PhpVisibility.PROTECTED -> byteArrayOf(0, '*'.code.toByte(), 0) + propName.encodeToByteArray()
            PhpVisibility.PRIVATE -> {
                val owner = meta.declaringClassName.ifEmpty { cls.name }.encodeToByteArray()
                byteArrayOf(0) + owner + byteArrayOf(0) + propName.encodeToByteArray()
            }
        }
    }

    // --- Pure-Kotlin Binary-Safe PHP Unserialize ---

    fun unserializeValue(ctx: PhpContext?, data: PhpValue, options: PhpValue.PhpArray? = null): PhpValue {
        val bytes = when (data) {
            is PhpValue.PhpString -> data.unsafeBytes()
            else -> data.toPhpString().encodeToByteArray()
        }
        if (bytes.isEmpty()) return PhpValue.PhpBool.FALSE
        val allowedClassesOpt = options?.get("allowed_classes")
        val allowedClasses: Set<String>? = when (allowedClassesOpt) {
            is PhpValue.PhpBool -> if (allowedClassesOpt.value) null else emptySet()
            is PhpValue.PhpArray -> allowedClassesOpt.values().mapTo(HashSet()) {
                PhpIdentifiers.normalizeRegistryName(it.toPhpString())
            }
            else -> null
        }
        val iniMaxDepth = ctx?.ini?.getCanonical("unserialize_max_depth")?.toIntOrNull() ?: 4096
        val maxDepth = options?.get("max_depth")?.takeIf { it !is PhpValue.PhpNull }?.toPhpInt()?.toInt() ?: iniMaxDepth
        val reader = UnserializeReader(ctx, bytes, allowedClasses, maxDepth)
        return try {
            reader.readValue()
        } catch (t: Throwable) {
            if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
            ctx?.triggerError("unserialize(): Error at offset ${reader.pos} of ${bytes.size} bytes", PhpError.E_WARNING)
            PhpValue.PhpBool.FALSE
        }
    }

    private class UnserializeReader(
        private val ctx: PhpContext?,
        private val bytes: ByteArray,
        private val allowedClasses: Set<String>?,
        private val maxDepth: Int
    ) {
        var pos: Int = 0
        private var depth: Int = 0
        private val refs: MutableList<PhpValue> = mutableListOf(PhpValue.PhpNull) // 1-indexed

        private inline fun <T> enterNested(block: () -> T): T {
            depth++
            if (maxDepth > 0 && depth > maxDepth) {
                throw IllegalArgumentException("Maximum unserialize depth of $maxDepth exceeded")
            }
            return try {
                block()
            } finally {
                depth--
            }
        }

        fun readValue(): PhpValue {
            if (pos >= bytes.size) throw IllegalArgumentException("Unexpected end of input")
            val tag = bytes[pos++].toInt().toChar()
            return when (tag) {
                'N' -> {
                    expectChar(';')
                    val v = PhpValue.PhpNull
                    refs.add(v)
                    v
                }
                'b' -> {
                    expectChar(':')
                    val bit = readUntil(';')
                    val v = PhpValue.PhpBool.of(bit == "1")
                    refs.add(v)
                    v
                }
                'i' -> {
                    expectChar(':')
                    val numStr = readUntil(';')
                    val v = PhpValue.PhpInt(numStr.toLong())
                    refs.add(v)
                    v
                }
                'd' -> {
                    expectChar(':')
                    val numStr = readUntil(';')
                    val d = when (numStr) {
                        "NAN" -> Double.NaN
                        "INF" -> Double.POSITIVE_INFINITY
                        "-INF" -> Double.NEGATIVE_INFINITY
                        else -> numStr.toDouble()
                    }
                    val v = PhpValue.PhpFloat(d)
                    refs.add(v)
                    v
                }
                's' -> {
                    val strBytes = readLengthPrefixedBytes()
                    expectChar(';')
                    val v = PhpValue.PhpString.fromBytes(strBytes)
                    refs.add(v)
                    v
                }
                'a' -> {
                    expectChar(':')
                    val count = readUntil(':').toInt()
                    expectChar('{')
                    val remaining = bytes.size - pos
                    if (count < 0 || count > remaining / 4) {
                        throw IllegalArgumentException("Array element count $count exceeds remaining payload $remaining")
                    }
                    val arr = PhpValue.PhpArray(minOf(count, 4096))
                    refs.add(arr)
                    enterNested {
                        repeat(count) {
                            val keyVal = readKey()
                            val elemVal = readValue()
                            val key = PhpValue.PhpArray.normalizeKey(keyVal)
                                ?: PhpValue.PhpArray.StrKey(keyVal.toPhpString())
                            arr[key] = elemVal
                        }
                    }
                    expectChar('}')
                    arr
                }
                'O' -> {
                    val classBytes = readLengthPrefixedBytes()
                    val className = classBytes.decodeToString()
                    expectChar(':')
                    val propCount = readUntil(':').toInt()
                    expectChar('{')
                    val remaining = bytes.size - pos
                    if (propCount < 0 || propCount > remaining / 4) {
                        throw IllegalArgumentException("Object property count $propCount exceeds remaining payload $remaining")
                    }

                    val allowed = isClassAllowed(className)
                    val resolvedCls = if (allowed) resolveTargetClass(className) else resolveIncompleteClass()
                    val obj = PhpValue.PhpObject(resolvedCls, ctx)
                    if (!allowed) {
                        obj.writePropertyRaw("__PHP_Incomplete_Class_Name", PhpValue.PhpString.fromString(className))
                    }
                    refs.add(obj)

                    val rawAssoc = PhpValue.PhpArray(minOf(propCount, 4096))
                    enterNested {
                        repeat(propCount) {
                            val rawKey = readKey()
                            val rawVal = readValue()
                            val keyStr = when (rawKey) {
                                is PhpValue.PhpString -> rawKey.asUtf8String()
                                else -> rawKey.toPhpString()
                            }
                            val k = PhpValue.PhpArray.normalizeKey(rawKey)
                                ?: PhpValue.PhpArray.StrKey(keyStr)
                            rawAssoc[k] = rawVal

                            val cleanProp = demanglePropertyName(rawKey)
                            obj.writePropertyRaw(cleanProp, rawVal)
                        }
                    }
                    expectChar('}')

                    if (allowed && ctx != null && resolvedCls.hasMagicUnserialize) {
                        resolvedCls.getMethodCanonical(PhpProtocolNames.UNSERIALIZE)?.invoker?.invoke(
                            ctx,
                            obj,
                            listOf(PhpLiteralCell(rawAssoc))
                        )
                    } else if (allowed && ctx != null && resolvedCls.hasMagicWakeup) {
                        resolvedCls.getMethodCanonical(PhpProtocolNames.WAKEUP)?.invoker?.invoke(ctx, obj, emptyList())
                    }
                    obj
                }
                'C' -> {
                    val classBytes = readLengthPrefixedBytes()
                    val className = classBytes.decodeToString()
                    expectChar(':')
                    val dataLen = readUntil(':').toInt()
                    expectChar('{')
                    if (dataLen < 0 || dataLen > bytes.size - pos) {
                        throw IllegalArgumentException("Truncated C: payload")
                    }
                    val payload = bytes.copyOfRange(pos, pos + dataLen)
                    pos += dataLen
                    expectChar('}')

                    val allowed = isClassAllowed(className)
                    val resolvedCls = if (allowed) resolveTargetClass(className) else resolveIncompleteClass()
                    val obj = PhpValue.PhpObject(resolvedCls, ctx)
                    if (!allowed) {
                        obj.writePropertyRaw("__PHP_Incomplete_Class_Name", PhpValue.PhpString.fromString(className))
                    }
                    refs.add(obj)
                    if (allowed && ctx != null && resolvedCls.implementsInterfaceCanonical(PhpProtocolNames.SERIALIZABLE)) {
                        resolvedCls.getMethodCanonical("unserialize")?.invoker?.invoke(
                            ctx,
                            obj,
                            listOf(PhpLiteralCell(PhpValue.PhpString.fromBytes(payload)))
                        )
                    }
                    obj
                }
                'E' -> {
                    val specBytes = readLengthPrefixedBytes()
                    expectChar(';')
                    val spec = specBytes.decodeToString()
                    val sep = spec.lastIndexOf(':')
                    if (sep <= 0) throw IllegalArgumentException("Invalid enum spec '$spec'")
                    val enumName = spec.substring(0, sep)
                    val caseName = spec.substring(sep + 1)
                    if (!isClassAllowed(enumName)) {
                        val obj = PhpValue.PhpObject(resolveIncompleteClass(), ctx)
                        obj.writePropertyRaw("__PHP_Incomplete_Class_Name", PhpValue.PhpString.fromString(enumName))
                        refs.add(obj)
                        obj
                    } else {
                        val enumMeta = ctx?.enums?.get(PhpIdentifiers.normalizeRegistryName(enumName))
                            ?: throw IllegalArgumentException("Enum $enumName not found")
                        val enumCase = enumMeta.getCase(caseName)
                            ?: throw IllegalArgumentException("Enum case $enumName::$caseName not found")
                        refs.add(enumCase)
                        enumCase
                    }
                }
                'r', 'R' -> {
                    expectChar(':')
                    val refId = readUntil(';').toInt()
                    val target = refs.getOrNull(refId)
                        ?: throw IllegalArgumentException("Invalid backreference id $refId")
                    refs.add(target)
                    target
                }
                else -> throw IllegalArgumentException("Unknown serialize tag '$tag'")
            }
        }

        private fun readKey(): PhpValue {
            val tag = bytes[pos].toInt().toChar()
            return when (tag) {
                'i' -> {
                    pos++
                    expectChar(':')
                    PhpValue.PhpInt(readUntil(';').toLong())
                }
                's' -> {
                    pos++
                    val raw = readLengthPrefixedBytes()
                    expectChar(';')
                    PhpValue.PhpString.fromBytes(raw)
                }
                else -> throw IllegalArgumentException("Invalid array/object key tag '$tag'")
            }
        }

        private fun readLengthPrefixedBytes(): ByteArray {
            expectChar(':')
            val len = readUntil(':').toInt()
            if (len < 0 || len > bytes.size - pos - 2) {
                throw IllegalArgumentException("Invalid string length $len")
            }
            expectChar('"')
            val out = bytes.copyOfRange(pos, pos + len)
            pos += len
            expectChar('"')
            return out
        }

        private fun readUntil(delimiter: Char): String {
            val start = pos
            while (pos < bytes.size && bytes[pos].toInt().toChar() != delimiter) {
                pos++
            }
            if (pos >= bytes.size) throw IllegalArgumentException("Missing delimiter '$delimiter'")
            val result = bytes.decodeToString(startIndex = start, endIndex = pos)
            pos++
            return result
        }

        private fun expectChar(expected: Char) {
            if (pos >= bytes.size || bytes[pos].toInt().toChar() != expected) {
                val got = if (pos < bytes.size) bytes[pos].toInt().toChar().toString() else "EOF"
                throw IllegalArgumentException("Expected '$expected', got '$got' at $pos")
            }
            pos++
        }

        private fun isClassAllowed(className: String): Boolean {
            if (allowedClasses == null) return true
            return PhpIdentifiers.normalizeRegistryName(className) in allowedClasses
        }

        private fun resolveIncompleteClass(): PhpClassMeta =
            ctx?.classes?.get("__php_incomplete_class") ?: PhpClassMeta("__PHP_Incomplete_Class")

        private fun resolveTargetClass(className: String): PhpClassMeta {
            return ctx?.tryResolveClass(className) ?: PhpClassMeta(className)
        }

        private fun demanglePropertyName(keyVal: PhpValue): String {
            if (keyVal !is PhpValue.PhpString) return keyVal.toPhpString()
            val bytes = keyVal.unsafeBytes()
            if (bytes.isNotEmpty() && bytes[0].toInt() == 0) {
                for (i in 1 until bytes.size) {
                    if (bytes[i].toInt() == 0) {
                        return bytes.decodeToString(startIndex = i + 1, endIndex = bytes.size)
                    }
                }
            }
            return keyVal.asUtf8String()
        }
    }

    private class ByteArrayBuilder {
        private var buf = ByteArray(128)
        private var len = 0

        fun append(data: ByteArray) {
            if (data.isEmpty()) return
            if (len + data.size > buf.size) {
                buf = buf.copyOf(maxOf(buf.size * 2, len + data.size))
            }
            data.copyInto(buf, len)
            len += data.size
        }

        fun toByteArray(): ByteArray = buf.copyOf(len)
    }

    // --- Formatting Helpers ---

    private fun formatVarDump(ctx: PhpContext, value: PhpValue, indent: Int, showRefcount: Boolean = false): String {
        val pad = "  ".repeat(indent)
        val refSuffix = if (showRefcount) " refcount(1)" else ""
        return when (value) {
            PhpValue.PhpNull -> "${pad}NULL\n"
            is PhpValue.PhpBool -> "${pad}bool(${value.value})$refSuffix\n"
            is PhpValue.PhpInt -> "${pad}int(${value.value})$refSuffix\n"
            is PhpValue.PhpFloat -> "${pad}float(${PhpValue.formatPhpFloat(value.value)})$refSuffix\n"
            is PhpValue.PhpString -> "${pad}string(${value.byteLength}) \"${value.asUtf8String()}\"$refSuffix\n"
            is PhpValue.PhpArray -> buildString {
                append(pad).append("array(").append(value.size).append(")").append(refSuffix).append(" {\n")
                for ((k, v) in value.entriesList()) {
                    append(pad).append("  [")
                    when (k) {
                        is PhpValue.PhpArray.IntKey -> append(k.value)
                        is PhpValue.PhpArray.StrKey -> append('"').append(k.value).append('"')
                    }
                    append("]=>\n")
                    append(formatVarDump(ctx, v, indent + 1, showRefcount))
                }
                append(pad).append("}\n")
            }
            is PhpValue.PhpObject -> buildString {
                val entries = value.allSlotEntries()
                append(pad).append("object(").append(value.classMeta.name).append(")#")
                    .append(value.objectId).append(" (").append(entries.size).append(")").append(refSuffix).append(" {\n")
                for ((k, v) in entries) {
                    append(pad).append("  [\"").append(k).append("\"]=>\n")
                    append(formatVarDump(ctx, v, indent + 1, showRefcount))
                }
                append(pad).append("}\n")
            }
            is PhpValue.PhpEnumCase -> "${pad}enum(${value.enumMeta.name}::${value.caseName})\n"
            is PhpValue.PhpResource -> "${pad}resource(${value.id}) of type (${value.type})\n"
            is PhpValue.PhpClosure -> "${pad}object(Closure)#0 (0) {\n$pad}\n"
            is PhpValue.PhpGenerator -> "${pad}object(Generator)#0 (0) {\n$pad}\n"
            is PhpValue.PhpFiber -> "${pad}object(Fiber)#0 (0) {\n$pad}\n"
        }
    }

    private fun formatPrintR(ctx: PhpContext, value: PhpValue, indent: Int): String {
        val pad = "    ".repeat(indent)
        return when (value) {
            PhpValue.PhpNull -> ""
            is PhpValue.PhpBool -> if (value.value) "1" else ""
            is PhpValue.PhpInt -> value.value.toString()
            is PhpValue.PhpFloat -> PhpValue.formatPhpFloat(value.value)
            is PhpValue.PhpString -> value.asUtf8String()
            is PhpValue.PhpArray -> buildString {
                append("Array\n").append(pad).append("(\n")
                for ((k, v) in value.entriesList()) {
                    append(pad).append("    [").append(k.toString()).append("] => ")
                    append(formatPrintR(ctx, v, indent + 2)).append('\n')
                }
                append(pad).append(")\n")
            }
            is PhpValue.PhpObject -> buildString {
                append(value.classMeta.name).append(" Object\n").append(pad).append("(\n")
                for ((k, v) in value.allSlotEntries()) {
                    append(pad).append("    [").append(k).append("] => ")
                    append(formatPrintR(ctx, v, indent + 2)).append('\n')
                }
                append(pad).append(")\n")
            }
            else -> value.toPhpString(ctx)
        }
    }

    private fun formatVarExport(ctx: PhpContext, value: PhpValue, indent: Int): String {
        if (indent > 32) return "'...'"
        val pad = "  ".repeat(indent)
        val innerPad = "  ".repeat(indent + 1)
        return when (value) {
            PhpValue.PhpNull -> "NULL"
            is PhpValue.PhpBool -> if (value.value) "true" else "false"
            is PhpValue.PhpInt -> value.value.toString()
            is PhpValue.PhpFloat -> PhpValue.formatPhpFloat(value.value)
            is PhpValue.PhpString -> "'" + value.asUtf8String().replace("\\", "\\\\").replace("'", "\\'") + "'"
            is PhpValue.PhpArray -> buildString {
                append("array (\n")
                for ((k, v) in value.entriesList()) {
                    val keyRepr = when (k) {
                        is PhpValue.PhpArray.IntKey -> k.value.toString()
                        is PhpValue.PhpArray.StrKey -> "'" + k.value.replace("\\", "\\\\").replace("'", "\\'") + "'"
                    }
                    append(innerPad).append(keyRepr).append(" => ").append(formatVarExport(ctx, v, indent + 1)).append(",\n")
                }
                append(pad).append(")")
            }
            is PhpValue.PhpObject -> buildString {
                append("\\").append(value.classMeta.name).append("::__set_state(array(\n")
                for ((k, v) in value.allSlotEntries()) {
                    append(innerPad).append("'").append(k).append("' => ").append(formatVarExport(ctx, v, indent + 1)).append(",\n")
                }
                append(pad).append("))")
            }
            is PhpValue.PhpEnumCase -> "\\${value.enumMeta.name}::${value.caseName}"
            else -> "NULL"
        }
    }

    private fun isValidPhpVarName(name: String): Boolean {
        if (name.isEmpty()) return false
        val first = name[0]
        if (!((first in 'a'..'z') || (first in 'A'..'Z') || first == '_' || first.code >= 0x80)) {
            return false
        }
        for (i in 1 until name.length) {
            val c = name[i]
            if (!((c in 'a'..'z') || (c in 'A'..'Z') || (c in '0'..'9') || c == '_' || c.code >= 0x80)) {
                return false
            }
        }
        return true
    }
}
