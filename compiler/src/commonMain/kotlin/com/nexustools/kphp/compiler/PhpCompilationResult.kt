package com.nexustools.kphp.compiler

import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.spi.DynamoCompiledModule
import com.nexustools.jitdynamo.spi.DynamoException
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.kphp.optimizer.PhpNoopReason
import com.nexustools.kphp.optimizer.PhpOptimizationReport
import com.nexustools.kphp.runtime.PhpContext
import com.nexustools.kphp.runtime.PhpError
import com.nexustools.kphp.runtime.PhpExitSignal
import com.nexustools.kphp.runtime.PhpIdentifiers
import com.nexustools.kphp.runtime.PhpLiteralCell
import com.nexustools.kphp.runtime.PhpThrowable
import com.nexustools.kphp.runtime.PhpValue

/**
 * Executable result of compiling a PHP script or whole-program linked unit via [KphpCompiler].
 */
class PhpCompilationResult(
    val module: DynamoModule,
    val compiledModule: DynamoCompiledModule,
    val hooks: KphpDynamoRuntimeHooks?,
    val isNoop: Boolean = false,
    val noopUnit: PhpSharedNoopUnit? = null,
    val optimizationReport: PhpOptimizationReport? = null,
    val entryFilePath: String = "<inline>",
    val options: KphpCompilerOptions = KphpCompilerOptions(),
    private val dynamicFileExecutor: ((PhpContext, String) -> PhpValue)? = null,
    private val dynamicCodeExecutor: ((PhpContext, String, String) -> PhpValue)? = null,
    private val onClose: (() -> Unit)? = null
) : AutoCloseable {
    val tier: DynamoExecutionTier
        get() = compiledModule.tier

    val noopReason: PhpNoopReason?
        get() = noopUnit?.reason

    fun execute(ctx: PhpContext): PhpValue {
        if (isNoop && noopUnit != null) {
            return noopUnit.execute(ctx)
        }

        applyExtensionIniDefaults(ctx)
        if (ctx.fileExecutor == null && dynamicFileExecutor != null) {
            ctx.fileExecutor = dynamicFileExecutor
        }
        if (ctx.codeExecutor == null && dynamicCodeExecutor != null) {
            ctx.codeExecutor = dynamicCodeExecutor
        }

        val activeHooks = hooks
        val prevHooksCtx = activeHooks?.context
        val prevCompiled = activeHooks?.compiledModule
        if (activeHooks != null) {
            activeHooks.context = ctx
            activeHooks.compiledModule = compiledModule
        }

        val prevFile = ctx.currentFile
        val prevDir = ctx.currentDir
        if (entryFilePath.isNotEmpty() && !entryFilePath.startsWith("<")) {
            val normalized = entryFilePath.replace('\\', '/')
            if (ctx.currentFile.isEmpty()) {
                ctx.currentFile = normalized
                ctx.currentDir = dirname(normalized)
            }
            ctx.includedFiles.add(normalized)
        }

        ctx.executionDepth++
        val isTopLevel = ctx.executionDepth == 1
        val savedScopeDepth = ctx.scopeStack.size
        val savedFrameDepth = ctx.frameDepth
        return try {
            val raw = compiledModule.executeTopLevelInit()
            activeHooks?.toPhpValue(raw) ?: PhpValue.fromAny(raw)
        } catch (exitSignal: PhpExitSignal) {
            ctx.recordExit(exitSignal)
            if (!isTopLevel) throw exitSignal
            exitSignal.status
        } catch (de: DynamoException) {
            handleRuntimeException(ctx, de, isTopLevel)
        } catch (t: PhpThrowable) {
            handlePhpThrowable(ctx, t, isTopLevel)
        } finally {
            while (ctx.scopeStack.size > savedScopeDepth) {
                ctx.popScope()
            }
            while (ctx.frameDepth > savedFrameDepth) {
                ctx.popLightweightFrame()
            }
            ctx.currentFile = prevFile
            ctx.currentDir = prevDir
            if (isTopLevel) {
                ctx.runShutdownFunctions()
                ctx.outputBuffer.flushAll(ctx)
            }
            ctx.executionDepth--
            if (activeHooks != null) {
                if (prevHooksCtx != null) activeHooks.context = prevHooksCtx
                activeHooks.compiledModule = prevCompiled
            }
        }
    }

    fun invokeFunction(ctx: PhpContext, name: String, vararg args: PhpValue): PhpValue {
        if (isNoop) return PhpValue.PhpNull
        val activeHooks = hooks
        val prevHooksCtx = activeHooks?.context
        val prevCompiled = activeHooks?.compiledModule
        if (activeHooks != null) {
            activeHooks.context = ctx
            activeHooks.compiledModule = compiledModule
        }
        return try {
            val fn = compiledModule.getFunction(name)
            if (fn != null) {
                val raw = compiledModule.invokeFunction(name, args.map { it as Any? }.toTypedArray(), null)
                activeHooks?.toPhpValue(raw) ?: PhpValue.fromAny(raw)
            } else {
                val norm = PhpIdentifiers.normalizeRegistryName(name)
                val phpFn = ctx.functions[norm] ?: ctx.engine.functions[norm]
                    ?: throw PhpError("Call to undefined function $name()", phpFile = ctx.currentFile, phpLine = ctx.currentLine)
                phpFn.invoke(ctx, args.map { PhpLiteralCell(it) })
            }
        } catch (de: DynamoException) {
            val payload = de.payload
            when {
                payload is PhpExitSignal -> {
                    ctx.recordExit(payload)
                    payload.status
                }
                payload is PhpThrowable -> throw payload
                payload is PhpValue.PhpObject -> {
                    val msgProp = ctx.getProperty(payload, "message").toPhpString(ctx)
                    val resolved = if (msgProp.isNotBlank()) msgProp else "${payload.classMeta.name}: ${de.message ?: "Uncaught PHP exception"}"
                    throw PhpError(resolved, phpFile = ctx.currentFile, phpLine = ctx.currentLine)
                }
                de.cause is PhpThrowable -> throw (de.cause as PhpThrowable)
                else -> throw PhpError(de.message ?: "Dynamo call error", phpFile = ctx.currentFile, phpLine = ctx.currentLine)
            }
        } finally {
            if (activeHooks != null) {
                if (prevHooksCtx != null) activeHooks.context = prevHooksCtx
                activeHooks.compiledModule = prevCompiled
            }
        }
    }

    override fun close() {
        val closeable = compiledModule as? AutoCloseable
        closeable?.close()
        onClose?.invoke()
    }

    private fun applyExtensionIniDefaults(ctx: PhpContext) {
        val rawDefaults = ctx.engine.internalVars["ext_ini_defaults"] as? Map<*, *> ?: return
        for ((k, v) in rawDefaults) {
            val key = k as? String ?: continue
            val value = v as? String ?: continue
            if (ctx.ini.get(key) == null) {
                ctx.ini.set(key, value)
            }
        }
    }

    private fun handleRuntimeException(ctx: PhpContext, de: DynamoException, isTopLevel: Boolean): PhpValue {
        val payload = de.payload
        if (payload is PhpExitSignal) {
            ctx.recordExit(payload)
            if (!isTopLevel) throw payload
            return payload.status
        }
        if (payload is PhpThrowable) return handlePhpThrowable(ctx, payload, isTopLevel)
        if (payload is PhpValue.PhpObject) {
            if (isTopLevel && ctx.exceptionHandlerStack.isNotEmpty()) {
                val handler = ctx.exceptionHandlerStack.last()
                ctx.callCallable(handler, listOf(PhpLiteralCell(payload)))
                return PhpValue.PhpNull
            }
            val msgProp = ctx.getProperty(payload, "message").toPhpString(ctx)
            val resolved = if (msgProp.isNotBlank()) msgProp else "${payload.classMeta.name}: ${de.message ?: "Uncaught PHP exception"}"
            throw PhpError(resolved, phpFile = ctx.currentFile, phpLine = ctx.currentLine)
        }
        val cause = de.cause
        if (cause is PhpExitSignal) {
            ctx.recordExit(cause)
            if (!isTopLevel) throw cause
            return cause.status
        }
        if (cause is PhpThrowable) return handlePhpThrowable(ctx, cause, isTopLevel)
        throw PhpError(de.message ?: "Dynamo runtime failure", phpFile = ctx.currentFile, phpLine = ctx.currentLine)
    }

    private fun handlePhpThrowable(ctx: PhpContext, t: PhpThrowable, isTopLevel: Boolean): PhpValue {
        if (isTopLevel && ctx.exceptionHandlerStack.isNotEmpty()) {
            val handler = ctx.exceptionHandlerStack.last()
            val wrapped = (hooks ?: KphpDynamoRuntimeHooks(ctx)).wrapPhpThrowableAsObject(t)
            ctx.callCallable(handler, listOf(PhpLiteralCell(wrapped)))
            return PhpValue.PhpNull
        }
        throw t
    }

    private fun dirname(normalizedPath: String): String {
        val idx = normalizedPath.lastIndexOf('/')
        return if (idx > 0) normalizedPath.substring(0, idx) else "."
    }
}
