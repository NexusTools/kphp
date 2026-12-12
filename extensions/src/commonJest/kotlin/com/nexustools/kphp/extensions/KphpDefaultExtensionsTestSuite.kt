package com.nexustools.kphp.extensions

import com.nexustools.jitdynamo.ir.DynamoPrecompiledArtifactDescriptor
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.JestSuiteNode
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.jestSuite
import com.nexustools.kphp.abi.KphpAbiFunctionEffectFlags
import com.nexustools.kphp.abi.KphpAbiValue
import com.nexustools.kphp.abi.KphpExtensionLoader
import com.nexustools.kphp.abi.KphpLowercaseContractValidator
import com.nexustools.kphp.extensions.hash.HashAlgoPlan
import com.nexustools.kphp.extensions.hash.HashIrOptimizationPass
import com.nexustools.kphp.extensions.json.JsonCodecPlan
import com.nexustools.kphp.extensions.json.JsonIrOptimizationPass
import com.nexustools.kphp.extensions.pcre.PcreIrOptimizationPass
import com.nexustools.kphp.extensions.pcre.PcrePattern
import com.nexustools.kphp.runtime.PhpEngine
import com.nexustools.kphp.runtime.PhpLiteralCell
import com.nexustools.kphp.runtime.PhpValue

@JestSuite
val kphpDefaultExtensionsTestSuite: JestSuiteNode = jestSuite("KphpDefaultExtensionsSuite") {
    describe("KphpDefaultExtensions umbrella registration and optimization SPI") {
        it("registers all 12 default modular extensions onto PhpEngine and excludes nodejs") {
            val engine = PhpEngine()
            val registrar = KphpDefaultExtensions.registerAll(engine)

            val expected = setOf(
                "curl", "gd", "hash", "json", "mbstring", "mysqli",
                "openssl", "pcre", "pdo", "session", "spl", "xml"
            )
            expect(engine.extensions.keys).toEqual(expected)
            expect(registrar.registeredDescriptors.keys).toEqual(expected)
            expect(engine.extensions.containsKey("nodejs")).toBe(false)

            val compileConfig = engine.toCompileConfig()
            for (ext in expected) {
                expect(compileConfig.loadedExtensions.contains(ext)).toBe(true)
            }
            expect(compileConfig.loadedExtensions.contains("nodejs")).toBe(false)
        }

        it("supports bundled provider registration & selective discovery") {
            KphpExtensionLoader.clearBundledProviders()
            KphpDefaultExtensions.registerBundled()
            val bundled = KphpExtensionLoader.getBundledProviders().map { it.descriptor.name }.toSet()
            expect(bundled.size).toBe(12)
            expect(bundled.contains("nodejs")).toBe(false)

            val filteredEngine = PhpEngine()
            KphpDefaultExtensions.registerAll(filteredEngine, only = setOf("json", "pcre", "xml"))
            expect(filteredEngine.extensions.keys).toEqual(setOf("json", "pcre", "xml"))
        }

        it("populates optimization registrar with Pcre/Json/Hash IR passes, materializers, and pure evaluators") {
            val optRegistrar = KphpDefaultExtensions.createOptimizationRegistrar()
            KphpLowercaseContractValidator.assertOptimizationRegistrarValid(optRegistrar)

            val passIds = optRegistrar.irPasses.map { it.id }.toSet()
            expect(passIds.contains(PcreIrOptimizationPass.PASS_ID)).toBe(true)
            expect(passIds.contains(JsonIrOptimizationPass.PASS_ID)).toBe(true)
            expect(passIds.contains(HashIrOptimizationPass.PASS_ID)).toBe(true)

            val pcreObj = optRegistrar.materializeArtifact(
                DynamoPrecompiledArtifactDescriptor("kphp.pcre.pattern", "/^abc$/i")
            )
            expect(pcreObj is PcrePattern).toBe(true)

            val jsonObj = optRegistrar.materializeArtifact(
                DynamoPrecompiledArtifactDescriptor(
                    "kphp.json.plan",
                    "json_decode:0:512:true",
                    payload = mapOf("operation" to "json_decode", "flags" to 0, "maxDepth" to 512, "associative" to true)
                )
            )
            expect(jsonObj is JsonCodecPlan).toBe(true)
            expect((jsonObj as JsonCodecPlan).associative).toBe(true)

            val hashObj = optRegistrar.materializeArtifact(
                DynamoPrecompiledArtifactDescriptor("kphp.hash.algo", "SHA-256")
            )
            expect(hashObj is HashAlgoPlan).toBe(true)
            expect((hashObj as HashAlgoPlan).normalizedAlgo).toBe("sha256")
        }
    }

    describe("Section 2.1 lowercase contract audit across all 12 extensions") {
        it("enforces strictly pre-lowercased keys for functions, classes, interfaces, methods, and INI defaults across all 12 extensions") {
            val engine = PhpEngine()
            val registrar = KphpDefaultExtensions.registerAll(engine)

            expect(engine.extensions.size).toBe(12)
            for ((extKey, ext) in engine.extensions) {
                KphpLowercaseContractValidator.validateFunctionKey(extKey, "extension.name")
                for (fnKey in ext.functions.keys) {
                    KphpLowercaseContractValidator.validateFunctionKey(fnKey, "$extKey.functions")
                }
                for ((clsKey, clsMeta) in ext.classes) {
                    KphpLowercaseContractValidator.validateClassKey(clsKey, "$extKey.classes")
                    for (methodKey in clsMeta.methods.keys) {
                        KphpLowercaseContractValidator.validateMethodKey(methodKey, "$extKey.class(${clsMeta.name}).methods")
                    }
                }
                for ((ifaceKey, ifaceMeta) in ext.interfaces) {
                    KphpLowercaseContractValidator.validateInterfaceKey(ifaceKey, "$extKey.interfaces")
                    for (methodKey in ifaceMeta.methods.keys) {
                        KphpLowercaseContractValidator.validateMethodKey(methodKey, "$extKey.interface(${ifaceMeta.name}).methods")
                    }
                }
                for (constKey in ext.constants.keys) {
                    KphpLowercaseContractValidator.validateConstantKey(constKey, "$extKey.constants")
                }
            }

            for (fnKey in engine.functions.keys) {
                KphpLowercaseContractValidator.validateFunctionKey(fnKey, "engine.functions")
            }
            for ((clsKey, clsMeta) in engine.classes) {
                KphpLowercaseContractValidator.validateClassKey(clsKey, "engine.classes")
                for (methodKey in clsMeta.methods.keys) {
                    KphpLowercaseContractValidator.validateMethodKey(methodKey, "engine.class(${clsMeta.name}).methods")
                }
            }
            for ((ifaceKey, ifaceMeta) in engine.interfaces) {
                KphpLowercaseContractValidator.validateInterfaceKey(ifaceKey, "engine.interfaces")
                for (methodKey in ifaceMeta.methods.keys) {
                    KphpLowercaseContractValidator.validateMethodKey(methodKey, "engine.interface(${ifaceMeta.name}).methods")
                }
            }
            for (iniKey in registrar.iniDefaults.keys) {
                KphpLowercaseContractValidator.validateIniKey(iniKey, "registrar.iniDefaults")
            }
            KphpLowercaseContractValidator.assertOptimizationRegistrarValid(registrar.optimizationRegistrar)
        }

        it("bridges UTF-8 strings and arbitrary binary bytes in PhpEngineExtensionRegistrar without redundant re-encoding") {
            val engine = PhpEngine()
            val registrar = PhpEngineExtensionRegistrar(engine)

            var observedUtf8: KphpAbiValue? = null
            var observedBinary: KphpAbiValue? = null
            registrar.registerFunctionWithEffects(
                name = "test_probe_bytes",
                effectFlags = KphpAbiFunctionEffectFlags.PURE or KphpAbiFunctionEffectFlags.NO_THROW
            ) { _, args ->
                observedUtf8 = args.getOrNull(0)
                observedBinary = args.getOrNull(1)
                args.getOrNull(1) ?: KphpAbiValue.Null
            }
            registrar.registerIniDefault("Custom.Mode", "strict")
            expect(registrar.iniDefaults["custom.mode"]).toBe("strict")

            val ctx = engine.createContext()
            val res = ctx.callFunction(
                "test_probe_bytes",
                listOf(
                    PhpLiteralCell(PhpValue.PhpString.fromString("café 🚀")),
                    PhpLiteralCell(PhpValue.PhpString.fromBytes(byteArrayOf(0xFF.toByte(), 0x80.toByte(), 0x00, 0x41)))
                )
            )
            expect(observedUtf8).toEqual(KphpAbiValue.Str("café 🚀"))
            expect(observedBinary is KphpAbiValue.Bytes).toBe(true)
            expect((res as PhpValue.PhpString).asBytes().contentEquals(byteArrayOf(0xFF.toByte(), 0x80.toByte(), 0x00, 0x41))).toBe(true)

            registrar.registerOptimizationDescriptor("custom.desc", "k1", byteArrayOf(7, 8))
            expect(registrar.optimizationDescriptors.size).toBe(1)
        }
    }
}
