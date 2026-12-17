package com.nexustools.kphp.extensions

import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.JestSuiteNode
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.jestSuite
import com.nexustools.kphp.abi.KphpAbiFunctionEffectFlags
import com.nexustools.kphp.abi.KphpAbiValue
import com.nexustools.kphp.abi.KphpExtensionDescriptor
import com.nexustools.kphp.abi.KphpExtensionLoader
import com.nexustools.kphp.abi.KphpLoadedExtension
import com.nexustools.kphp.optimizer.PhpOptResult
import com.nexustools.kphp.runtime.PhpEngine
import com.nexustools.kphp.runtime.PhpError
import com.nexustools.kphp.runtime.PhpLiteralCell
import com.nexustools.kphp.runtime.PhpValue

@JestSuite
val kphpDefaultExtensionsCoverageClosureSuite: JestSuiteNode = jestSuite("KphpDefaultExtensionsCoverageClosureSuite") {
    describe("KphpDefaultExtensions discovery and selective optimization registration") {
        it("discovers and registers providers with exclusions and selective optimizations") {
            KphpExtensionLoader.clearBundledProviders()
            val engine = PhpEngine()
            KphpDefaultExtensions.discoverAndRegister(engine, exclude = setOf("mysqli", "pdo"))
            expect(engine.extensions.containsKey("json")).toBe(true)
            expect(engine.extensions.containsKey("mysqli")).toBe(false)
            expect(engine.extensions.containsKey("pdo")).toBe(false)
            engine.close()

            val optOnly = KphpDefaultExtensions.createOptimizationRegistrar(
                exclude = setOf("hash"),
                only = setOf("json", "hash")
            )
            expect(optOnly.irPasses.size).toBe(1)
            KphpExtensionLoader.clearBundledProviders()
        }
    }

    describe("PhpEngineExtensionRegistrar constants, ABI marshalling, INI, diagnostics, and shutdown hooks") {
        it("registers all constant kinds, INI defaults, functions with effects/logging, and invokes shutdown hooks on engine.close()") {
            val engine = PhpEngine()
            val registrar = PhpEngineExtensionRegistrar(engine)
            expect(registrar.runtimeEngineHandle).toBe(engine)
            expect(registrar.lastError).toBeNull()

            registrar.registerExtensionMetadata(KphpExtensionDescriptor("custom_abi"))
            registrar.registerConstantNull("CUST_NULL")
            registrar.registerConstantBool("CUST_BOOL", true)
            registrar.registerConstantInt("CUST_INT", 77L)
            registrar.registerConstantFloat("CUST_FLOAT", 1.25)
            registrar.registerConstantString("CUST_STR", "abc")
            registrar.registerConstantBytes("CUST_BYTES", byteArrayOf(0x00, 0x01, 0x7F))
            registrar.registerIniDefault("Custom.Mode", "strict")
            registrar.registerOptimizationDescriptor("custom.plan", "k1", byteArrayOf(9, 8))
            registrar.logMessage(1, "init-log")
            registrar.setLastError("init-err")

            expect(registrar.lastError).toBe("init-err")
            expect(registrar.iniDefaults["custom.mode"]).toBe("strict")
            expect(registrar.optimizationDescriptors.size).toBe(1)
            expect(engine.internalVars["last_log_level"]).toBe(1)
            expect(engine.internalVars["last_log_message"]).toBe("init-log")
            expect(engine.internalVars["last_abi_error"]).toBe("init-err")

            registrar.registerFunction("EchoAbi") { ctx, args ->
                expect(ctx.runtimeContextHandle).toBeNotNull()
                ctx.log(0, "notice-msg")
                ctx.log(2, "warn-msg")
                ctx.log(3, "err-msg")
                ctx.setLastError("call-err")
                expect(ctx.lastError).toBe("call-err")
                val v = args.firstOrNull() ?: KphpAbiValue.Null
                when (v) {
                    KphpAbiValue.Null -> KphpAbiValue.Null
                    is KphpAbiValue.Bool -> KphpAbiValue.Bool(!v.value)
                    is KphpAbiValue.IntVal -> KphpAbiValue.IntVal(v.value + 1L)
                    is KphpAbiValue.FloatVal -> KphpAbiValue.FloatVal(v.value + 0.5)
                    is KphpAbiValue.Str -> KphpAbiValue.Str("s:${v.value}")
                    is KphpAbiValue.Bytes -> KphpAbiValue.Bytes(v.value + byteArrayOf(0x2A))
                }
            }
            registrar.registerFunctionWithEffects(
                name = "MyNs\\PureAbi",
                effectFlags = KphpAbiFunctionEffectFlags.PURE,
                astOptimizer = { _, _ -> PhpOptResult.Leave }
            ) { _, _ -> KphpAbiValue.IntVal(5L) }

            val ctx = engine.createContext()
            val errors = mutableListOf<Pair<Int, String>>()
            ctx.setErrorHandler(
                PhpValue.PhpClosure { _, callArgs ->
                    errors.add(callArgs[0].get().toPhpInt().toInt() to callArgs[1].get().toPhpString())
                    PhpValue.PhpBool.TRUE
                }
            )

            expect(ctx.getConstant("CUST_NULL")).toEqual(PhpValue.PhpNull)
            expect(ctx.getConstant("CUST_BOOL")).toEqual(PhpValue.PhpBool.TRUE)
            expect(ctx.getConstant("CUST_INT")).toEqual(PhpValue.PhpInt(77L))
            expect(ctx.getConstant("CUST_FLOAT")).toEqual(PhpValue.PhpFloat(1.25))
            expect(ctx.getConstant("CUST_STR")?.toPhpString()).toBe("abc")
            expect((ctx.getConstant("CUST_BYTES") as PhpValue.PhpString).asBytes().toList()).toEqual(listOf(0.toByte(), 1.toByte(), 127.toByte()))

            expect(ctx.callFunction("echoabi", listOf(PhpLiteralCell(PhpValue.PhpNull)))).toEqual(PhpValue.PhpNull)
            expect(ctx.callFunction("echoabi", listOf(PhpLiteralCell(PhpValue.PhpBool.TRUE)))).toEqual(PhpValue.PhpBool.FALSE)
            expect(ctx.callFunction("echoabi", listOf(PhpLiteralCell(PhpValue.PhpInt(10L))))).toEqual(PhpValue.PhpInt(11L))
            expect(ctx.callFunction("echoabi", listOf(PhpLiteralCell(PhpValue.PhpFloat(1.5))))).toEqual(PhpValue.PhpFloat(2.0))
            expect(ctx.callFunction("echoabi", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("hi")))).toPhpString()).toBe("s:hi")
            val invalidUtf8 = byteArrayOf(0xFF.toByte(), 0x00, 0x41)
            val bytesOut = ctx.callFunction("echoabi", listOf(PhpLiteralCell(PhpValue.PhpString.fromBytes(invalidUtf8)))) as PhpValue.PhpString
            expect(bytesOut.asBytes().size).toBe(4)
            expect(ctx.callFunction("echoabi", listOf(PhpLiteralCell(PhpValue.PhpArray.listOf(PhpValue.PhpInt(1L))))).toPhpString()).toBe("s:Array")

            expect(errors.any { it.first == PhpError.E_NOTICE && it.second == "notice-msg" }).toBe(true)
            expect(errors.any { it.first == PhpError.E_WARNING && it.second == "warn-msg" }).toBe(true)
            expect(errors.any { it.first == PhpError.E_USER_ERROR && it.second == "err-msg" }).toBe(true)

            expect(ctx.callFunction("myns\$\$pureabi").toPhpInt()).toBe(5L)

            val shutdownOrder = mutableListOf<Int>()
            registrar.registerShutdownHook { shutdownOrder.add(1) }
            registrar.registerShutdownHook { shutdownOrder.add(2) }
            var extUnloaded = false
            val loadedExt = KphpLoadedExtension(KphpExtensionDescriptor("custom_abi"), "mem") {
                extUnloaded = true
            }
            registrar.registerLoadedExtension(loadedExt)

            ctx.close()
            engine.close()

            expect(shutdownOrder).toEqual(listOf(2, 1))
            expect(extUnloaded).toBe(true)
        }
    }
}
