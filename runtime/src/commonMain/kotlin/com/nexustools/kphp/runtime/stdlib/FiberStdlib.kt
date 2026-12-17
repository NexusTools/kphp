package com.nexustools.kphp.runtime.stdlib

import com.nexustools.jitdynamo.spi.DynamoException
import com.nexustools.kphp.runtime.PhpClassMeta
import com.nexustools.kphp.runtime.PhpEngine
import com.nexustools.kphp.runtime.PhpError
import com.nexustools.kphp.runtime.PhpMethodMeta
import com.nexustools.kphp.runtime.PhpProtocolNames
import com.nexustools.kphp.runtime.PhpTypeError
import com.nexustools.kphp.runtime.PhpValue
import com.nexustools.kphp.runtime.PhpVisibility

/**
 * PHP 8.1+ coroutine-backed `Fiber` stdlib supporting genuine suspension and resumption
 * across call frames (`start`, `suspend`, `resume`, `throw`, `getReturn`, `getCurrent`,
 * `isStarted`, `isRunning`, `isSuspended`, `isTerminated`).
 */
object FiberStdlib {
    fun register(engine: PhpEngine) {
        val errorParent = engine.classes[PhpProtocolNames.ERROR]
        val fiberErrorMeta = PhpClassMeta(
            name = "FiberError",
            parentClass = errorParent,
            isFinal = true
        )
        engine.registerClass(fiberErrorMeta)

        val fiberMeta = PhpClassMeta(
            name = "Fiber",
            isFinal = true,
            ownMethods = linkedMapOf(
                "__construct" to PhpMethodMeta("__construct", PhpVisibility.PUBLIC, declaringClassName = "Fiber") { ctx, self, args ->
                    val cb = args.getOrNull(0)?.get() ?: PhpValue.PhpNull
                    if (!ctx.isCallable(cb)) {
                        throw PhpError("Fiber::__construct(): Argument #1 (\$callback) must be a valid callback")
                    }
                    self?.nativeData = PhpValue.PhpFiber(cb, ctx)
                    PhpValue.PhpNull
                },
                "start" to PhpMethodMeta("start", PhpVisibility.PUBLIC, declaringClassName = "Fiber") { _, self, args ->
                    val fiber = (self?.nativeData as? PhpValue.PhpFiber)
                        ?: throw PhpError("Uninitialized Fiber")
                    fiber.start(args)
                },
                "resume" to PhpMethodMeta("resume", PhpVisibility.PUBLIC, declaringClassName = "Fiber") { _, self, args ->
                    val fiber = (self?.nativeData as? PhpValue.PhpFiber)
                        ?: throw PhpError("Uninitialized Fiber")
                    fiber.resume(args.getOrNull(0)?.get() ?: PhpValue.PhpNull)
                },
                "throw" to PhpMethodMeta("throw", PhpVisibility.PUBLIC, declaringClassName = "Fiber") { _, self, args ->
                    val fiber = (self?.nativeData as? PhpValue.PhpFiber)
                        ?: throw PhpError("Uninitialized Fiber")
                    val exVal = args.getOrNull(0)?.get()
                    val throwable: Throwable = when (exVal) {
                        is PhpValue.PhpObject -> {
                            if (!exVal.classMeta.implementsInterfaceCanonical(PhpProtocolNames.THROWABLE)) {
                                throw PhpTypeError(
                                    "Fiber::throw(): Argument #1 (\$exception) must be of type Throwable, ${exVal.classMeta.originalName} given"
                                )
                            }
                            val native = exVal.nativeData
                            if (native is Throwable) {
                                native
                            } else {
                                DynamoException(exVal, exVal.readPropertyRaw("message")?.toPhpString() ?: "")
                            }
                        }
                        else -> throw PhpTypeError(
                            "Fiber::throw(): Argument #1 (\$exception) must be of type Throwable"
                        )
                    }
                    fiber.throwException(throwable)
                },
                "getreturn" to PhpMethodMeta("getReturn", PhpVisibility.PUBLIC, declaringClassName = "Fiber") { _, self, _ ->
                    val fiber = (self?.nativeData as? PhpValue.PhpFiber)
                        ?: throw PhpError("Uninitialized Fiber")
                    fiber.getReturn()
                },
                "isstarted" to PhpMethodMeta("isStarted", PhpVisibility.PUBLIC, declaringClassName = "Fiber") { _, self, _ ->
                    PhpValue.PhpBool.of((self?.nativeData as? PhpValue.PhpFiber)?.isStarted() == true)
                },
                "isrunning" to PhpMethodMeta("isRunning", PhpVisibility.PUBLIC, declaringClassName = "Fiber") { _, self, _ ->
                    PhpValue.PhpBool.of((self?.nativeData as? PhpValue.PhpFiber)?.isRunning() == true)
                },
                "issuspended" to PhpMethodMeta("isSuspended", PhpVisibility.PUBLIC, declaringClassName = "Fiber") { _, self, _ ->
                    PhpValue.PhpBool.of((self?.nativeData as? PhpValue.PhpFiber)?.isSuspended() == true)
                },
                "isterminated" to PhpMethodMeta("isTerminated", PhpVisibility.PUBLIC, declaringClassName = "Fiber") { _, self, _ ->
                    PhpValue.PhpBool.of((self?.nativeData as? PhpValue.PhpFiber)?.isTerminated() == true)
                },
                "getcurrent" to PhpMethodMeta("getCurrent", PhpVisibility.PUBLIC, isStatic = true, declaringClassName = "Fiber") { ctx, _, _ ->
                    ctx.currentFiber() ?: PhpValue.PhpNull
                }
            )
        )
        engine.registerClass(fiberMeta)
    }

    /**
     * Suspends the currently executing [PhpValue.PhpFiber] on [ctx], yielding [value] to the
     * caller of `Fiber::start()` / `Fiber::resume()` and returning the resumed input value.
     */
    suspend fun suspend(ctx: com.nexustools.kphp.runtime.PhpContext, value: PhpValue = PhpValue.PhpNull): PhpValue {
        val active = ctx.currentFiber()
            ?: throw PhpError("Cannot suspend outside of a Fiber")
        return active.suspendCurrent(value)
    }
}
