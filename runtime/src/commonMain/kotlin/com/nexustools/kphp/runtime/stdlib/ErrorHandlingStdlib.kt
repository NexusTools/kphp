package com.nexustools.kphp.runtime.stdlib

import com.nexustools.kphp.runtime.PhpClassMeta
import com.nexustools.kphp.runtime.PhpContext
import com.nexustools.kphp.runtime.PhpEngine
import com.nexustools.kphp.runtime.PhpError
import com.nexustools.kphp.runtime.PhpFunction
import com.nexustools.kphp.runtime.PhpMethodMeta
import com.nexustools.kphp.runtime.PhpPropertyMeta
import com.nexustools.kphp.runtime.PhpProtocolNames
import com.nexustools.kphp.runtime.PhpStackFrame
import com.nexustools.kphp.runtime.PhpThrowable
import com.nexustools.kphp.runtime.PhpTraceSnapshot
import com.nexustools.kphp.runtime.PhpValue
import com.nexustools.kphp.runtime.PhpVisibility

/**
 * PHP error reporting, error/exception handler stacks, and `Throwable` / SPL exception classes.
 */
object ErrorHandlingStdlib {
    val functions: List<PhpFunction> = listOf(
        PhpFunction("set_error_handler") { ctx, args ->
            val handler = args.getOrNull(0)?.get() ?: PhpValue.PhpNull
            val levels = args.getOrNull(1)?.get()?.toPhpInt()?.toInt() ?: PhpError.E_ALL
            ctx.setErrorHandler(handler, levels)
        },
        PhpFunction("restore_error_handler") { ctx, _ ->
            PhpValue.PhpBool.of(ctx.restoreErrorHandler())
        },
        PhpFunction("set_exception_handler") { ctx, args ->
            val handler = args.getOrNull(0)?.get() ?: PhpValue.PhpNull
            ctx.setExceptionHandler(handler)
        },
        PhpFunction("restore_exception_handler") { ctx, _ ->
            PhpValue.PhpBool.of(ctx.restoreExceptionHandler())
        },
        PhpFunction("trigger_error") { ctx, args ->
            val message = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            val level = args.getOrNull(1)?.get()?.toPhpInt()?.toInt() ?: PhpError.E_USER_NOTICE
            PhpValue.PhpBool.of(ctx.triggerError(message, level))
        },
        PhpFunction("user_error") { ctx, args ->
            val message = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            val level = args.getOrNull(1)?.get()?.toPhpInt()?.toInt() ?: PhpError.E_USER_NOTICE
            PhpValue.PhpBool.of(ctx.triggerError(message, level))
        },
        PhpFunction("error_reporting") { ctx, args ->
            val previous = ctx.errorReportingLevel
            val levelArg = args.getOrNull(0)?.get()
            if (levelArg != null && levelArg !is PhpValue.PhpNull) {
                val next = levelArg.toPhpInt().toInt()
                ctx.errorReportingLevel = next
                ctx.ini.set("error_reporting", next.toString())
            }
            PhpValue.PhpInt(previous.toLong())
        },
        PhpFunction("error_get_last") { ctx, _ ->
            ctx.lastError ?: PhpValue.PhpNull
        },
        PhpFunction("error_clear_last") { ctx, _ ->
            ctx.lastError = null
            PhpValue.PhpNull
        }
    )

    fun register(engine: PhpEngine) {
        engine.registerFunctions(functions)
        registerExceptionHierarchy(engine)
    }

    private fun registerExceptionHierarchy(engine: PhpEngine) {
        val throwableIface = engine.interfaces[PhpProtocolNames.THROWABLE]

        fun buildThrowableClass(
            name: String,
            parent: PhpClassMeta?,
            isErrorException: Boolean = false
        ): PhpClassMeta {
            val props = linkedMapOf(
                "message" to PhpPropertyMeta("message", PhpVisibility.PROTECTED, defaultValue = PhpValue.PhpString.EMPTY, declaringClassName = name),
                "code" to PhpPropertyMeta("code", PhpVisibility.PROTECTED, defaultValue = PhpValue.PhpInt.ZERO, declaringClassName = name),
                "file" to PhpPropertyMeta("file", PhpVisibility.PROTECTED, defaultValue = PhpValue.PhpString.EMPTY, declaringClassName = name),
                "line" to PhpPropertyMeta("line", PhpVisibility.PROTECTED, defaultValue = PhpValue.PhpInt.ZERO, declaringClassName = name),
                "previous" to PhpPropertyMeta("previous", PhpVisibility.PRIVATE, defaultValue = PhpValue.PhpNull, declaringClassName = name)
            )
            if (isErrorException) {
                props["severity"] = PhpPropertyMeta("severity", PhpVisibility.PROTECTED, defaultValue = PhpValue.PhpInt.ONE, declaringClassName = name)
            }

            val methods = linkedMapOf(
                PhpProtocolNames.CONSTRUCT to PhpMethodMeta("__construct", PhpVisibility.PUBLIC, declaringClassName = name) { ctx, self, args ->
                    val obj = self ?: return@PhpMethodMeta PhpValue.PhpNull
                    val msg = args.getOrNull(0)?.get()?.toPhpString(ctx) ?: ""
                    val code: Long
                    val prev: PhpValue
                    if (isErrorException) {
                        code = args.getOrNull(1)?.get()?.toPhpInt() ?: 0L
                        val severity = args.getOrNull(2)?.get()?.toPhpInt() ?: PhpError.E_ERROR.toLong()
                        val file = args.getOrNull(3)?.get()?.toPhpString(ctx) ?: ctx.currentFile
                        val line = args.getOrNull(4)?.get()?.toPhpInt() ?: ctx.currentLine.toLong()
                        prev = args.getOrNull(5)?.get() ?: PhpValue.PhpNull
                        obj.writePropertyRaw("severity", PhpValue.PhpInt.of(severity))
                        obj.writePropertyRaw("file", PhpValue.PhpString.fromString(file))
                        obj.writePropertyRaw("line", PhpValue.PhpInt.of(line))
                    } else {
                        code = args.getOrNull(1)?.get()?.toPhpInt() ?: 0L
                        prev = args.getOrNull(2)?.get() ?: PhpValue.PhpNull
                        obj.writePropertyRaw("file", PhpValue.PhpString.fromString(ctx.currentFile))
                        obj.writePropertyRaw("line", PhpValue.PhpInt.of(ctx.currentLine))
                    }
                    obj.writePropertyRaw("message", PhpValue.PhpString.fromString(msg))
                    obj.writePropertyRaw("code", PhpValue.PhpInt.of(code))
                    obj.writePropertyRaw("previous", prev)
                    obj.nativeData = ctx.snapshotTrace(skipTop = 1)
                    PhpValue.PhpNull
                },
                "getmessage" to PhpMethodMeta("getMessage", PhpVisibility.PUBLIC, declaringClassName = name) { _, self, _ ->
                    self?.readPropertyRaw("message") ?: PhpValue.PhpString.EMPTY
                },
                "getcode" to PhpMethodMeta("getCode", PhpVisibility.PUBLIC, declaringClassName = name) { _, self, _ ->
                    self?.readPropertyRaw("code") ?: PhpValue.PhpInt.ZERO
                },
                "getfile" to PhpMethodMeta("getFile", PhpVisibility.PUBLIC, declaringClassName = name) { _, self, _ ->
                    self?.readPropertyRaw("file") ?: PhpValue.PhpString.EMPTY
                },
                "getline" to PhpMethodMeta("getLine", PhpVisibility.PUBLIC, declaringClassName = name) { _, self, _ ->
                    self?.readPropertyRaw("line") ?: PhpValue.PhpInt.ZERO
                },
                "getprevious" to PhpMethodMeta("getPrevious", PhpVisibility.PUBLIC, declaringClassName = name) { _, self, _ ->
                    self?.readPropertyRaw("previous") ?: PhpValue.PhpNull
                },
                "gettrace" to PhpMethodMeta("getTrace", PhpVisibility.PUBLIC, declaringClassName = name) { _, self, _ ->
                    when (val nd = self?.nativeData) {
                        is PhpTraceSnapshot -> nd.toPhpArray()
                        is List<*> -> {
                            @Suppress("UNCHECKED_CAST")
                            CoreStdlib.framesToPhpArray(nd as List<PhpStackFrame>)
                        }
                        else -> PhpValue.PhpArray()
                    }
                },
                "gettraceasstring" to PhpMethodMeta("getTraceAsString", PhpVisibility.PUBLIC, declaringClassName = name) { ctx, self, _ ->
                    val msg = self?.readPropertyRaw("message")?.toPhpString(ctx) ?: ""
                    val file = self?.readPropertyRaw("file")?.toPhpString(ctx) ?: ""
                    val line = self?.readPropertyRaw("line")?.toPhpInt()?.toInt() ?: 0
                    val str = when (val nd = self?.nativeData) {
                        is PhpTraceSnapshot -> nd.formatTraceAsString(name, msg, file, line)
                        is List<*> -> {
                            @Suppress("UNCHECKED_CAST")
                            PhpThrowable.virtualizeStack(name, msg, file, line, nd as List<PhpStackFrame>)
                        }
                        else -> PhpThrowable.virtualizeStack(name, msg, file, line, emptyList())
                    }
                    PhpValue.PhpString.fromString(str)
                },
                PhpProtocolNames.TO_STRING to PhpMethodMeta("__toString", PhpVisibility.PUBLIC, declaringClassName = name) { ctx, self, _ ->
                    val msg = self?.readPropertyRaw("message")?.toPhpString(ctx) ?: ""
                    val file = self?.readPropertyRaw("file")?.toPhpString(ctx) ?: ""
                    val line = self?.readPropertyRaw("line")?.toPhpInt()?.toInt() ?: 0
                    val str = when (val nd = self?.nativeData) {
                        is PhpTraceSnapshot -> nd.formatTraceAsString(name, msg, file, line)
                        is List<*> -> {
                            @Suppress("UNCHECKED_CAST")
                            PhpThrowable.virtualizeStack(name, msg, file, line, nd as List<PhpStackFrame>)
                        }
                        else -> PhpThrowable.virtualizeStack(name, msg, file, line, emptyList())
                    }
                    PhpValue.PhpString.fromString(str)
                }
            )
            if (isErrorException) {
                methods["getseverity"] = PhpMethodMeta("getSeverity", PhpVisibility.PUBLIC, declaringClassName = name) { _, self, _ ->
                    self?.readPropertyRaw("severity") ?: PhpValue.PhpInt.ONE
                }
            }

            return PhpClassMeta(
                name = name,
                parentClass = parent,
                interfaces = if (parent == null && throwableIface != null) listOf(throwableIface) else emptyList(),
                ownProperties = props,
                ownMethods = methods
            ).also { engine.registerClass(it) }
        }

        val errorBase = buildThrowableClass("Error", null)
        buildThrowableClass("TypeError", errorBase)
        buildThrowableClass("ValueError", errorBase)
        buildThrowableClass("ParseError", errorBase)
        buildThrowableClass("ArithmeticError", errorBase)
        buildThrowableClass("DivisionByZeroError", engine.classes[PhpProtocolNames.ARITHMETIC_ERROR])
        buildThrowableClass("AssertionError", errorBase)
        buildThrowableClass("FatalError", errorBase)

        val exceptionBase = buildThrowableClass("Exception", null)
        buildThrowableClass("ErrorException", exceptionBase, isErrorException = true)

        val logicException = buildThrowableClass("LogicException", exceptionBase)
        val badFunc = buildThrowableClass("BadFunctionCallException", logicException)
        buildThrowableClass("BadMethodCallException", badFunc)
        buildThrowableClass("DomainException", logicException)
        buildThrowableClass("InvalidArgumentException", logicException)
        buildThrowableClass("LengthException", logicException)
        buildThrowableClass("OutOfRangeException", logicException)

        val runtimeException = buildThrowableClass("RuntimeException", exceptionBase)
        buildThrowableClass("OutOfBoundsException", runtimeException)
        buildThrowableClass("OverflowException", runtimeException)
        buildThrowableClass("RangeException", runtimeException)
        buildThrowableClass("UnderflowException", runtimeException)
        buildThrowableClass("UnexpectedValueException", runtimeException)
    }
}
