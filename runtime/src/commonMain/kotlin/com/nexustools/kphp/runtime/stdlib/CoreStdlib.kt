package com.nexustools.kphp.runtime.stdlib

import com.nexustools.kphp.optimizer.PhpCompileTimeValue
import com.nexustools.kphp.optimizer.PhpOptResult
import com.nexustools.kphp.runtime.PhpContext
import com.nexustools.kphp.runtime.PhpEngine
import com.nexustools.kphp.runtime.PhpError
import com.nexustools.kphp.runtime.PhpExitSignal
import com.nexustools.kphp.runtime.PhpFatalError
import com.nexustools.kphp.runtime.PhpFunction
import com.nexustools.kphp.runtime.PhpIdentifiers
import com.nexustools.kphp.runtime.PhpLiteralCell
import com.nexustools.kphp.runtime.PhpOverlayMap
import com.nexustools.kphp.runtime.PhpProtocolNames
import com.nexustools.kphp.runtime.PhpReference
import com.nexustools.kphp.runtime.PhpValue
import com.nexustools.kphp.runtime.PhpValueError

/**
 * Core PHP language & runtime stdlib (`exit`, `die`, `call_user_func*`, `func_get_arg*`,
 * `define`/`defined`, `extension_loaded`, `phpversion`, `class_exists`, `filter_var`,
 * `ini_get`/`ini_set`, `register_shutdown_function`, `error_log`, `debug_backtrace`, `assert`).
 */
object CoreStdlib {
    const val DEBUG_BACKTRACE_PROVIDE_OBJECT: Int = 1
    const val DEBUG_BACKTRACE_IGNORE_ARGS: Int = 2

    const val FILTER_VALIDATE_INT: Int = 257
    const val FILTER_VALIDATE_BOOLEAN: Int = 258
    const val FILTER_VALIDATE_BOOL: Int = 258
    const val FILTER_VALIDATE_FLOAT: Int = 259
    const val FILTER_VALIDATE_URL: Int = 273
    const val FILTER_VALIDATE_EMAIL: Int = 274
    const val FILTER_VALIDATE_IP: Int = 275
    const val FILTER_DEFAULT: Int = 516
    const val FILTER_UNSAFE_RAW: Int = 516
    const val FILTER_SANITIZE_STRING: Int = 513
    const val FILTER_SANITIZE_ENCODED: Int = 514
    const val FILTER_SANITIZE_SPECIAL_CHARS: Int = 515
    const val FILTER_SANITIZE_EMAIL: Int = 517
    const val FILTER_SANITIZE_URL: Int = 518
    const val FILTER_SANITIZE_NUMBER_INT: Int = 519
    const val FILTER_SANITIZE_NUMBER_FLOAT: Int = 520
    const val FILTER_FLAG_IPV4: Int = 1048576
    const val FILTER_FLAG_IPV6: Int = 2097152
    const val FILTER_FLAG_NO_PRIV_RANGE: Int = 8388608
    const val FILTER_FLAG_NO_RES_RANGE: Int = 4194304

    val functions: List<PhpFunction> = listOf(
        PhpFunction("exit") { ctx, args ->
            handleExit(ctx, args.getOrNull(0)?.get() ?: PhpValue.PhpInt(0L))
        },
        PhpFunction("die") { ctx, args ->
            handleExit(ctx, args.getOrNull(0)?.get() ?: PhpValue.PhpInt(0L))
        },
        PhpFunction("call_user_func") { ctx, args ->
            val callback = args.getOrNull(0)?.get() ?: PhpValue.PhpNull
            val callArgs = if (args.size > 1) args.subList(1, args.size) else emptyList()
            ctx.callCallable(callback, callArgs)
        },
        PhpFunction("call_user_func_array") { ctx, args ->
            val callback = args.getOrNull(0)?.get() ?: PhpValue.PhpNull
            val rawArr = args.getOrNull(1)?.get()
            val callArgs = when (rawArr) {
                is PhpValue.PhpArray -> rawArr.entriesList().map { (k, _) -> rawArr.getOrCreateRef(k) }
                else -> emptyList()
            }
            ctx.callCallable(callback, callArgs)
        },
        PhpFunction("func_get_args") { ctx, _ ->
            val arr = PhpValue.PhpArray()
            for (arg in ctx.getCallerFunctionArgs()) arr.append(arg)
            arr
        },
        PhpFunction("func_get_arg") { ctx, args ->
            val index = args.getOrNull(0)?.get()?.toPhpInt()?.toInt() ?: 0
            if (index < 0) {
                throw PhpValueError("func_get_arg(): Argument #1 (\$position) must be greater than or equal to 0")
            }
            ctx.getCallerFunctionArg(index) ?: run {
                ctx.triggerError("func_get_arg(): Argument #$index not passed to function", PhpError.E_WARNING)
                PhpValue.PhpBool.FALSE
            }
        },
        PhpFunction("func_num_args") { ctx, _ ->
            PhpValue.PhpInt(ctx.getCallerFunctionArgCount().toLong())
        },
        PhpFunction("define") { ctx, args ->
            val name = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            val value = args.getOrNull(1)?.get() ?: PhpValue.PhpNull
            PhpValue.PhpBool.of(ctx.defineConstant(name, value))
        },
        PhpFunction("defined", astOptimizer = { optCtx, args ->
            val name = (args.firstOrNull() as? PhpCompileTimeValue.StrVal)?.value ?: return@PhpFunction PhpOptResult.Leave
            val known = optCtx.isDefined(name) ?: return@PhpFunction PhpOptResult.Leave
            PhpOptResult.Value(PhpCompileTimeValue.BoolVal(known))
        }) { ctx, args ->
            val name = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            PhpValue.PhpBool.of(ctx.hasConstant(name))
        },
        PhpFunction("constant") { ctx, args ->
            val name = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            val sep = name.indexOf("::")
            if (sep >= 0) {
                val clsName = name.substring(0, sep)
                val constName = name.substring(sep + 2)
                ctx.getClassConstant(PhpValue.PhpString.fromString(clsName), constName)
            } else {
                ctx.getConstant(name) ?: run {
                    ctx.triggerError("Undefined constant \"$name\"", PhpError.E_WARNING)
                    PhpValue.PhpNull
                }
            }
        },
        PhpFunction("extension_loaded", astOptimizer = { optCtx, args ->
            val name = (args.firstOrNull() as? PhpCompileTimeValue.StrVal)?.value ?: return@PhpFunction PhpOptResult.Leave
            PhpOptResult.Value(PhpCompileTimeValue.BoolVal(optCtx.isExtensionLoaded(name)))
        }) { ctx, args ->
            val name = PhpIdentifiers.toLowercaseAsciiIfNeeded((args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx))
            val loaded = name in BUILTIN_EXTENSIONS || ctx.engine.extensions.containsKey(name)
            PhpValue.PhpBool.of(loaded)
        },
        PhpFunction("get_loaded_extensions") { ctx, _ ->
            val arr = PhpValue.PhpArray()
            for (ext in BUILTIN_EXTENSIONS) arr.append(PhpValue.PhpString.fromString(ext))
            for (ext in ctx.engine.extensions.keys) {
                if (ext !in BUILTIN_EXTENSIONS) arr.append(PhpValue.PhpString.fromString(ext))
            }
            arr
        },
        PhpFunction("phpversion") { ctx, args ->
            val ext = args.getOrNull(0)?.get()
            if (ext == null || ext is PhpValue.PhpNull) {
                PhpValue.PhpString.fromString(PhpEngine.VERSION)
            } else {
                val extName = PhpIdentifiers.toLowercaseAsciiIfNeeded(ext.toPhpString(ctx))
                val loaded = ctx.engine.extensions[extName]
                when {
                    loaded != null -> PhpValue.PhpString.fromString(loaded.version)
                    extName in BUILTIN_EXTENSIONS -> PhpValue.PhpString.fromString(PhpEngine.VERSION)
                    else -> PhpValue.PhpBool.FALSE
                }
            }
        },
        PhpFunction("function_exists", astOptimizer = { optCtx, args ->
            val name = (args.firstOrNull() as? PhpCompileTimeValue.StrVal)?.value ?: return@PhpFunction PhpOptResult.Leave
            val known = optCtx.isFunctionDefined(name) ?: return@PhpFunction PhpOptResult.Leave
            PhpOptResult.Value(PhpCompileTimeValue.BoolVal(known))
        }) { ctx, args ->
            val name = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            val norm = PhpIdentifiers.normalizeRegistryName(name)
            PhpValue.PhpBool.of(ctx.functions.containsKey(norm))
        },
        PhpFunction("class_exists", astOptimizer = { optCtx, args ->
            val name = (args.firstOrNull() as? PhpCompileTimeValue.StrVal)?.value ?: return@PhpFunction PhpOptResult.Leave
            val known = optCtx.isClassDefined(name) ?: return@PhpFunction PhpOptResult.Leave
            PhpOptResult.Value(PhpCompileTimeValue.BoolVal(known))
        }) { ctx, args ->
            val name = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            val autoload = args.getOrNull(1)?.get()?.isTruthy() ?: true
            val norm = PhpIdentifiers.normalizeRegistryName(name)
            val exists = when {
                ctx.classes.containsKey(norm) -> true
                ctx.enums.containsKey(norm) -> true
                autoload -> ctx.tryResolveClassCanonical(norm, name) != null
                else -> false
            }
            PhpValue.PhpBool.of(exists)
        },
        PhpFunction("interface_exists", astOptimizer = { optCtx, args ->
            val name = (args.firstOrNull() as? PhpCompileTimeValue.StrVal)?.value ?: return@PhpFunction PhpOptResult.Leave
            val known = optCtx.isInterfaceDefined(name) ?: return@PhpFunction PhpOptResult.Leave
            PhpOptResult.Value(PhpCompileTimeValue.BoolVal(known))
        }) { ctx, args ->
            val name = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            val autoload = args.getOrNull(1)?.get()?.isTruthy() ?: true
            val norm = PhpIdentifiers.normalizeRegistryName(name)
            var exists = ctx.interfaces.containsKey(norm)
            if (!exists && autoload) {
                ctx.engine.resolveClassCanonical(norm, ctx, name)
                exists = ctx.interfaces.containsKey(norm)
            }
            PhpValue.PhpBool.of(exists)
        },
        PhpFunction("trait_exists") { ctx, args ->
            val name = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            val autoload = args.getOrNull(1)?.get()?.isTruthy() ?: true
            val norm = PhpIdentifiers.normalizeRegistryName(name)
            var exists = ctx.traits.containsKey(norm)
            if (!exists && autoload) {
                ctx.engine.resolveClassCanonical(norm, ctx, name)
                exists = ctx.traits.containsKey(norm)
            }
            PhpValue.PhpBool.of(exists)
        },
        PhpFunction("method_exists") { ctx, args ->
            val objOrClass = args.getOrNull(0)?.get() ?: PhpValue.PhpNull
            val method = PhpIdentifiers.toLowercaseAsciiIfNeeded((args.getOrNull(1)?.get() ?: PhpValue.PhpNull).toPhpString(ctx))
            if (method.isEmpty()) return@PhpFunction PhpValue.PhpBool.FALSE
            val cls = when (objOrClass) {
                is PhpValue.PhpObject -> objOrClass.classMeta
                is PhpValue.PhpString -> ctx.tryResolveClass(objOrClass.asUtf8String())
                is PhpValue.PhpFiber -> ctx.tryResolveClassCanonical(PhpProtocolNames.FIBER, "Fiber")
                else -> null
            }
            PhpValue.PhpBool.of(cls?.getMethodCanonical(method) != null)
        },
        PhpFunction("property_exists") { ctx, args ->
            val objOrClass = args.getOrNull(0)?.get() ?: PhpValue.PhpNull
            val prop = (args.getOrNull(1)?.get() ?: PhpValue.PhpNull).toPhpString(ctx).removePrefix("$")
            if (prop.isEmpty()) return@PhpFunction PhpValue.PhpBool.FALSE
            val exists = when (objOrClass) {
                is PhpValue.PhpObject -> objOrClass.hasProperty(prop) || objOrClass.classMeta.properties.containsKey(prop)
                is PhpValue.PhpString -> ctx.tryResolveClass(objOrClass.asUtf8String())?.properties?.containsKey(prop) == true
                else -> false
            }
            PhpValue.PhpBool.of(exists)
        },
        PhpFunction("class_alias") { ctx, args ->
            val original = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            val alias = (args.getOrNull(1)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            val autoload = args.getOrNull(2)?.get()?.isTruthy() ?: true
            val origNorm = PhpIdentifiers.normalizeRegistryName(original)
            val aliasNorm = PhpIdentifiers.normalizeRegistryName(alias)
            if (origNorm.isEmpty() || aliasNorm.isEmpty()) return@PhpFunction PhpValue.PhpBool.FALSE
            val cls = if (autoload) ctx.tryResolveClassCanonical(origNorm, original) else ctx.classes[origNorm]
            if (cls != null) {
                ctx.classes[aliasNorm] = cls
                PhpValue.PhpBool.TRUE
            } else {
                val iface = ctx.interfaces[origNorm]
                if (iface != null) {
                    ctx.interfaces[aliasNorm] = iface
                    PhpValue.PhpBool.TRUE
                } else {
                    ctx.triggerError("Class \"$original\" not found", PhpError.E_WARNING)
                    PhpValue.PhpBool.FALSE
                }
            }
        },
        PhpFunction("get_defined_functions") { ctx, _ ->
            val internal = PhpValue.PhpArray(ctx.engine.functions.size)
            val user = PhpValue.PhpArray()
            val overlay = ctx.functions as? PhpOverlayMap<String, PhpFunction>
            for ((k, fn) in ctx.engine.functions) {
                if (overlay != null && overlay.localEntries().containsKey(k)) continue
                internal.append(PhpValue.PhpString.fromString(fn.originalName))
            }
            if (overlay != null) {
                for ((_, fn) in overlay.localEntries()) {
                    user.append(PhpValue.PhpString.fromString(fn.originalName))
                }
            }
            PhpValue.PhpArray.assocOf(
                "internal" to internal,
                "user" to user
            )
        },
        PhpFunction("get_declared_classes") { ctx, _ ->
            val arr = PhpValue.PhpArray(ctx.classes.size + ctx.enums.size)
            for (cls in ctx.classes.values) {
                arr.append(PhpValue.PhpString.fromString(cls.originalName))
            }
            for (enumMeta in ctx.enums.values) {
                arr.append(PhpValue.PhpString.fromString(enumMeta.originalName))
            }
            arr
        },
        PhpFunction("get_declared_interfaces") { ctx, _ ->
            val arr = PhpValue.PhpArray(ctx.interfaces.size)
            for (iface in ctx.interfaces.values) {
                arr.append(PhpValue.PhpString.fromString(iface.originalName))
            }
            arr
        },
        PhpFunction("get_declared_traits") { ctx, _ ->
            val arr = PhpValue.PhpArray(ctx.traits.size)
            for (trait in ctx.traits.values) {
                arr.append(PhpValue.PhpString.fromString(trait.originalName))
            }
            arr
        },
        PhpFunction("get_defined_constants") { ctx, args ->
            val categorize = args.getOrNull(0)?.get()?.isTruthy() == true
            if (!categorize) {
                val arr = PhpValue.PhpArray(ctx.constants.size)
                for ((k, v) in ctx.constants) {
                    val display = ctx.constantOriginalNames[k] ?: k
                    arr[display] = v
                }
                arr
            } else {
                val core = PhpValue.PhpArray(ctx.engine.constants.size)
                val user = PhpValue.PhpArray()
                val overlay = ctx.constants as? PhpOverlayMap<String, PhpValue>
                for ((k, v) in ctx.engine.constants) {
                    if (overlay != null && overlay.localEntries().containsKey(k)) continue
                    val display = ctx.engine.constantOriginalNames[k] ?: k
                    core[display] = v
                }
                if (overlay != null) {
                    for ((k, v) in overlay.localEntries()) {
                        val display = ctx.constantOriginalNames[k] ?: k
                        user[display] = v
                    }
                }
                val result = PhpValue.PhpArray(2)
                result["Core"] = core
                if (user.isNotEmpty()) {
                    result["user"] = user
                }
                result
            }
        },
        PhpFunction("filter_var") { ctx, args ->
            val value = args.getOrNull(0)?.get() ?: PhpValue.PhpNull
            val filter = args.getOrNull(1)?.get()?.toPhpInt()?.toInt() ?: FILTER_DEFAULT
            val options = args.getOrNull(2)?.get() ?: PhpValue.PhpNull
            applyFilterVar(ctx, value, filter, options)
        },
        PhpFunction("is_callable") { ctx, args ->
            val candidate = args.getOrNull(0)?.get() ?: PhpValue.PhpNull
            PhpValue.PhpBool.of(ctx.isCallable(candidate))
        },
        PhpFunction("ini_get") { ctx, args ->
            val option = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            val v = ctx.ini.get(option)
            if (v != null) PhpValue.PhpString.fromString(v) else PhpValue.PhpBool.FALSE
        },
        PhpFunction("ini_set") { ctx, args ->
            val option = PhpIdentifiers.toLowercaseAsciiIfNeeded((args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx))
            val value = (args.getOrNull(1)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            val prev = ctx.ini.setCanonical(option, value)
            if (option == PhpProtocolNames.ERROR_REPORTING) {
                value.toIntOrNull()?.let { ctx.errorReportingLevel = it }
            }
            if (prev != null) PhpValue.PhpString.fromString(prev) else PhpValue.PhpBool.FALSE
        },
        PhpFunction("ini_restore") { ctx, args ->
            val option = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            ctx.ini.restore(option)
            PhpValue.PhpNull
        },
        PhpFunction("ini_get_all") { ctx, _ ->
            val arr = PhpValue.PhpArray()
            for ((k, v) in ctx.ini.snapshot()) {
                arr[k] = PhpValue.PhpArray.assocOf(
                    "global_value" to PhpValue.PhpString.fromString(ctx.ini.getDefault(k) ?: v),
                    "local_value" to PhpValue.PhpString.fromString(v),
                    "access" to PhpValue.PhpInt(7L)
                )
            }
            arr
        },
        PhpFunction("register_shutdown_function") { ctx, args ->
            val callback = args.getOrNull(0)?.get() ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val extra = if (args.size > 1) args.subList(1, args.size) else emptyList()
            ctx.registerShutdownFunction(callback, extra)
            PhpValue.PhpBool.TRUE
        },
        PhpFunction("register_tick_function") { _, _ -> PhpValue.PhpBool.TRUE },
        PhpFunction("unregister_tick_function") { _, _ -> PhpValue.PhpBool.TRUE },
        PhpFunction("error_log") { ctx, args ->
            val message = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            ctx.writeStderr("[PHP ERROR LOG] $message\n")
            PhpValue.PhpBool.TRUE
        },
        PhpFunction("assert") { ctx, args ->
            val assertion = args.getOrNull(0)?.get() ?: PhpValue.PhpNull
            if (assertion.isTruthy()) {
                PhpValue.PhpBool.TRUE
            } else {
                val desc = args.getOrNull(1)?.get()
                when (desc) {
                    is PhpValue.PhpObject -> {
                        val msg = desc.readPropertyRaw("message")?.toPhpString(ctx) ?: "Assertion failed"
                        throw PhpFatalError(msg)
                    }
                    null, PhpValue.PhpNull -> throw PhpFatalError("assert(): Assertion failed")
                    else -> throw PhpFatalError("assert(): ${desc.toPhpString(ctx)}")
                }
            }
        },
        PhpFunction("debug_backtrace") { ctx, args ->
            val options = args.getOrNull(0)?.get()?.toPhpInt()?.toInt() ?: DEBUG_BACKTRACE_PROVIDE_OBJECT
            val limit = args.getOrNull(1)?.get()?.toPhpInt()?.toInt() ?: 0
            ctx.snapshotTrace(options, limit).toPhpArray()
        },
        PhpFunction("debug_print_backtrace") { ctx, args ->
            val options = args.getOrNull(0)?.get()?.toPhpInt()?.toInt() ?: 0
            val limit = args.getOrNull(1)?.get()?.toPhpInt()?.toInt() ?: 0
            val frames = ctx.getPhpBacktrace(options, limit)
            val sb = StringBuilder()
            frames.forEachIndexed { idx, frame ->
                sb.append(frame.formatLine(idx)).append('\n')
            }
            ctx.echo(sb.toString())
            PhpValue.PhpNull
        }
    )

    fun register(engine: PhpEngine) {
        engine.registerConstant("DEBUG_BACKTRACE_PROVIDE_OBJECT", PhpValue.PhpInt(DEBUG_BACKTRACE_PROVIDE_OBJECT.toLong()))
        engine.registerConstant("DEBUG_BACKTRACE_IGNORE_ARGS", PhpValue.PhpInt(DEBUG_BACKTRACE_IGNORE_ARGS.toLong()))
        engine.registerConstant("FILTER_VALIDATE_INT", PhpValue.PhpInt(FILTER_VALIDATE_INT.toLong()))
        engine.registerConstant("FILTER_VALIDATE_BOOLEAN", PhpValue.PhpInt(FILTER_VALIDATE_BOOLEAN.toLong()))
        engine.registerConstant("FILTER_VALIDATE_BOOL", PhpValue.PhpInt(FILTER_VALIDATE_BOOL.toLong()))
        engine.registerConstant("FILTER_VALIDATE_FLOAT", PhpValue.PhpInt(FILTER_VALIDATE_FLOAT.toLong()))
        engine.registerConstant("FILTER_VALIDATE_URL", PhpValue.PhpInt(FILTER_VALIDATE_URL.toLong()))
        engine.registerConstant("FILTER_VALIDATE_EMAIL", PhpValue.PhpInt(FILTER_VALIDATE_EMAIL.toLong()))
        engine.registerConstant("FILTER_VALIDATE_IP", PhpValue.PhpInt(FILTER_VALIDATE_IP.toLong()))
        engine.registerConstant("FILTER_DEFAULT", PhpValue.PhpInt(FILTER_DEFAULT.toLong()))
        engine.registerConstant("FILTER_UNSAFE_RAW", PhpValue.PhpInt(FILTER_UNSAFE_RAW.toLong()))
        engine.registerConstant("FILTER_SANITIZE_STRING", PhpValue.PhpInt(FILTER_SANITIZE_STRING.toLong()))
        engine.registerConstant("FILTER_SANITIZE_ENCODED", PhpValue.PhpInt(FILTER_SANITIZE_ENCODED.toLong()))
        engine.registerConstant("FILTER_SANITIZE_SPECIAL_CHARS", PhpValue.PhpInt(FILTER_SANITIZE_SPECIAL_CHARS.toLong()))
        engine.registerConstant("FILTER_SANITIZE_EMAIL", PhpValue.PhpInt(FILTER_SANITIZE_EMAIL.toLong()))
        engine.registerConstant("FILTER_SANITIZE_URL", PhpValue.PhpInt(FILTER_SANITIZE_URL.toLong()))
        engine.registerConstant("FILTER_SANITIZE_NUMBER_INT", PhpValue.PhpInt(FILTER_SANITIZE_NUMBER_INT.toLong()))
        engine.registerConstant("FILTER_SANITIZE_NUMBER_FLOAT", PhpValue.PhpInt(FILTER_SANITIZE_NUMBER_FLOAT.toLong()))
        engine.registerConstant("FILTER_FLAG_IPV4", PhpValue.PhpInt(FILTER_FLAG_IPV4.toLong()))
        engine.registerConstant("FILTER_FLAG_IPV6", PhpValue.PhpInt(FILTER_FLAG_IPV6.toLong()))
        engine.registerConstant("FILTER_FLAG_NO_PRIV_RANGE", PhpValue.PhpInt(FILTER_FLAG_NO_PRIV_RANGE.toLong()))
        engine.registerConstant("FILTER_FLAG_NO_RES_RANGE", PhpValue.PhpInt(FILTER_FLAG_NO_RES_RANGE.toLong()))
        engine.registerFunctions(functions)
    }

    private fun handleExit(ctx: PhpContext, status: PhpValue): Nothing {
        if (status is PhpValue.PhpString && status.asUtf8String().toLongOrNull() == null) {
            ctx.echo(status.asUtf8String())
        }
        throw PhpExitSignal(status, ctx.currentFile, ctx.currentLine)
    }

    internal fun framesToPhpArray(frames: List<com.nexustools.kphp.runtime.PhpStackFrame>): PhpValue.PhpArray {
        val arr = PhpValue.PhpArray()
        for (frame in frames) {
            val entry = PhpValue.PhpArray()
            entry["file"] = PhpValue.PhpString.fromString(frame.file)
            entry["line"] = PhpValue.PhpInt(frame.line.toLong())
            entry["function"] = PhpValue.PhpString.fromString(frame.function)
            if (frame.className != null) entry["class"] = PhpValue.PhpString.fromString(frame.className)
            if (frame.type != null) entry["type"] = PhpValue.PhpString.fromString(frame.type)
            if (frame.targetObject != null) entry["object"] = frame.targetObject
            if (frame.args.isNotEmpty()) {
                val argsArr = PhpValue.PhpArray()
                for (a in frame.args) argsArr.append(a)
                entry["args"] = argsArr
            }
            arr.append(entry)
        }
        return arr
    }

    private fun applyFilterVar(ctx: PhpContext, value: PhpValue, filter: Int, options: PhpValue): PhpValue {
        if (value is PhpValue.PhpNull || value is PhpValue.PhpArray || value is PhpValue.PhpObject) {
            return if (filter == FILTER_VALIDATE_BOOLEAN) PhpValue.PhpBool.FALSE else PhpValue.PhpBool.FALSE
        }
        val flags = when (options) {
            is PhpValue.PhpInt -> options.value.toInt()
            is PhpValue.PhpArray -> options["flags"]?.toPhpInt()?.toInt() ?: 0
            else -> 0
        }
        val str = value.toPhpString(ctx)
        return when (filter) {
            FILTER_VALIDATE_INT -> {
                val parsed = str.trim().toLongOrNull()
                if (parsed != null) PhpValue.PhpInt(parsed) else PhpValue.PhpBool.FALSE
            }
            FILTER_VALIDATE_FLOAT -> {
                val parsed = str.trim().toDoubleOrNull()
                if (parsed != null && parsed.isFinite()) PhpValue.PhpFloat(parsed) else PhpValue.PhpBool.FALSE
            }
            FILTER_VALIDATE_BOOLEAN -> {
                when (str.trim().lowercase()) {
                    "1", "true", "on", "yes" -> PhpValue.PhpBool.TRUE
                    "0", "false", "off", "no", "" -> PhpValue.PhpBool.FALSE
                    else -> PhpValue.PhpBool.FALSE
                }
            }
            FILTER_VALIDATE_EMAIL -> {
                if (EMAIL_REGEX.matches(str)) PhpValue.PhpString.fromString(str) else PhpValue.PhpBool.FALSE
            }
            FILTER_VALIDATE_URL -> {
                if (isValidUrl(str)) PhpValue.PhpString.fromString(str) else PhpValue.PhpBool.FALSE
            }
            FILTER_VALIDATE_IP -> {
                val onlyV4 = (flags and FILTER_FLAG_IPV4) != 0
                val onlyV6 = (flags and FILTER_FLAG_IPV6) != 0
                val isV4 = isValidIpv4(str)
                val isV6 = !isV4 && isValidIpv6(str)
                val ok = when {
                    onlyV4 && !onlyV6 -> isV4
                    onlyV6 && !onlyV4 -> isV6
                    else -> isV4 || isV6
                }
                if (ok) PhpValue.PhpString.fromString(str) else PhpValue.PhpBool.FALSE
            }
            FILTER_SANITIZE_EMAIL -> {
                val cleaned = str.filter { it.isLetterOrDigit() || it in "!#$%&'*+-=?^_`{|}~@.[]" }
                PhpValue.PhpString.fromString(cleaned)
            }
            FILTER_SANITIZE_NUMBER_INT -> {
                val cleaned = str.filter { it in '0'..'9' || it == '+' || it == '-' }
                PhpValue.PhpString.fromString(cleaned)
            }
            FILTER_SANITIZE_NUMBER_FLOAT -> {
                val cleaned = str.filter { it in '0'..'9' || it == '+' || it == '-' || it == '.' || it == 'e' || it == 'E' }
                PhpValue.PhpString.fromString(cleaned)
            }
            FILTER_SANITIZE_SPECIAL_CHARS -> {
                val encoded = buildString(str.length) {
                    for (ch in str) {
                        when (ch) {
                            '<' -> append("&#60;")
                            '>' -> append("&#62;")
                            '&' -> append("&#38;")
                            '"' -> append("&#34;")
                            '\'' -> append("&#39;")
                            else -> append(ch)
                        }
                    }
                }
                PhpValue.PhpString.fromString(encoded)
            }
            FILTER_SANITIZE_ENCODED -> PhpValue.PhpString.fromString(com.nexustools.kphp.runtime.PhpResponse.encodeUrlComponent(str))
            FILTER_SANITIZE_URL -> {
                val cleaned = str.filter { ch ->
                    ch.code in 0x21..0x7E && ch !in "<>\"{}|\\^`"
                }
                PhpValue.PhpString.fromString(cleaned)
            }
            else -> PhpValue.PhpString.fromString(str)
        }
    }

    private fun isValidUrl(url: String): Boolean {
        val schemeIdx = url.indexOf("://")
        if (schemeIdx <= 0) return false
        val scheme = url.substring(0, schemeIdx)
        if (!scheme[0].isLetter() || !scheme.all { it.isLetterOrDigit() || it == '+' || it == '-' || it == '.' }) {
            return false
        }
        val rest = url.substring(schemeIdx + 3)
        return rest.isNotEmpty() && !rest.any { it.isWhitespace() }
    }

    private fun isValidIpv4(ip: String): Boolean {
        val parts = ip.split('.')
        if (parts.size != 4) return false
        return parts.all { part ->
            if (part.isEmpty() || (part.length > 1 && part[0] == '0')) return@all false
            val n = part.toIntOrNull() ?: return@all false
            n in 0..255
        }
    }

    private fun isValidIpv6(ip: String): Boolean {
        if (!ip.contains(':')) return false
        val doubleColonCount = ip.windowed(2).count { it == "::" }
        if (doubleColonCount > 1) return false
        val parts = ip.split("::")
        if (parts.size > 2) return false
        val left = if (parts[0].isEmpty()) emptyList() else parts[0].split(':')
        val right = if (parts.size == 2 && parts[1].isNotEmpty()) parts[1].split(':') else emptyList()
        val total = left.size + right.size
        if (doubleColonCount == 0 && total != 8) return false
        if (doubleColonCount == 1 && total >= 8) return false
        return (left + right).all { seg ->
            seg.length in 1..4 && seg.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
        }
    }

    private val EMAIL_REGEX = Regex("^[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}$")
    private val BUILTIN_EXTENSIONS = listOf("core", "standard", "date", "reflection", "spl")
}
