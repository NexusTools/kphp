package com.nexustools.kphp.runtime.stdlib

import com.nexustools.kphp.runtime.OutputBufferStack
import com.nexustools.kphp.runtime.PhpEngine
import com.nexustools.kphp.runtime.PhpFunction
import com.nexustools.kphp.runtime.PhpValue

/**
 * PHP output buffering stdlib (`ob_start`, `ob_get_clean`, `ob_get_contents`, `ob_get_length`,
 * `ob_get_flush`, `ob_flush`, `ob_end_flush`, `ob_end_clean`, `ob_clean`, `ob_get_level`,
 * `ob_list_handlers`, `ob_get_status`, `ob_implicit_flush`, `flush`).
 */
object OutputBufferStdlib {
    val functions: List<PhpFunction> = listOf(
        PhpFunction("flush") { ctx, _ ->
            ctx.flushHeaders()
            PhpValue.PhpNull
        },
        PhpFunction("ob_start") { ctx, args ->
            val callback = args.getOrNull(0)?.get()
            val chunkSize = args.getOrNull(1)?.get()?.toPhpInt()?.toInt() ?: 0
            PhpValue.PhpBool.of(ctx.outputBuffer.start(callback = callback, chunkSize = chunkSize))
        },
        PhpFunction("ob_get_clean") { ctx, _ ->
            val res = ctx.outputBuffer.getClean(ctx)
            if (res != null) PhpValue.PhpString.fromString(res) else PhpValue.PhpBool.FALSE
        },
        PhpFunction("ob_get_contents") { ctx, _ ->
            val res = ctx.outputBuffer.getContents()
            if (res != null) PhpValue.PhpString.fromString(res) else PhpValue.PhpBool.FALSE
        },
        PhpFunction("ob_get_length") { ctx, _ ->
            val len = ctx.outputBuffer.getLength()
            if (len != null) PhpValue.PhpInt(len.toLong()) else PhpValue.PhpBool.FALSE
        },
        PhpFunction("ob_get_flush") { ctx, _ ->
            val res = ctx.outputBuffer.getFlush(ctx)
            if (res != null) PhpValue.PhpString.fromString(res) else PhpValue.PhpBool.FALSE
        },
        PhpFunction("ob_flush") { ctx, _ ->
            PhpValue.PhpBool.of(ctx.outputBuffer.flush(ctx))
        },
        PhpFunction("ob_end_flush") { ctx, _ ->
            PhpValue.PhpBool.of(ctx.outputBuffer.endFlush(ctx))
        },
        PhpFunction("ob_end_clean") { ctx, _ ->
            PhpValue.PhpBool.of(ctx.outputBuffer.endClean(ctx))
        },
        PhpFunction("ob_clean") { ctx, _ ->
            PhpValue.PhpBool.of(ctx.outputBuffer.clean(ctx))
        },
        PhpFunction("ob_get_level") { ctx, _ ->
            PhpValue.PhpInt(ctx.outputBuffer.getLevel().toLong())
        },
        PhpFunction("ob_list_handlers") { ctx, _ ->
            val arr = PhpValue.PhpArray()
            for (h in ctx.outputBuffer.listHandlers()) {
                arr.append(PhpValue.PhpString.fromString(h))
            }
            arr
        },
        PhpFunction("ob_get_status") { ctx, args ->
            val fullStatus = args.getOrNull(0)?.get()?.isTruthy() == true
            ctx.outputBuffer.getStatus(fullStatus)
        },
        PhpFunction("ob_implicit_flush") { ctx, args ->
            val enable = args.getOrNull(0)?.get()?.isTruthy() ?: true
            ctx.outputBuffer.implicitFlush = enable
            PhpValue.PhpNull
        }
    )

    fun register(engine: PhpEngine) {
        engine.registerConstant("PHP_OUTPUT_HANDLER_START", PhpValue.PhpInt(OutputBufferStack.PHP_OUTPUT_HANDLER_START.toLong()))
        engine.registerConstant("PHP_OUTPUT_HANDLER_WRITE", PhpValue.PhpInt(OutputBufferStack.PHP_OUTPUT_HANDLER_WRITE.toLong()))
        engine.registerConstant("PHP_OUTPUT_HANDLER_FLUSH", PhpValue.PhpInt(OutputBufferStack.PHP_OUTPUT_HANDLER_FLUSH.toLong()))
        engine.registerConstant("PHP_OUTPUT_HANDLER_CLEAN", PhpValue.PhpInt(OutputBufferStack.PHP_OUTPUT_HANDLER_CLEAN.toLong()))
        engine.registerConstant("PHP_OUTPUT_HANDLER_FINAL", PhpValue.PhpInt(OutputBufferStack.PHP_OUTPUT_HANDLER_FINAL.toLong()))
        engine.registerFunctions(functions)
    }
}
