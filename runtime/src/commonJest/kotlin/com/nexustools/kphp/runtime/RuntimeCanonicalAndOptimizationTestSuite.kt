package com.nexustools.kphp.runtime

import com.nexustools.jitdynamo.spi.DynamoCallable
import com.nexustools.jitdynamo.spi.DynamoForeignValue
import com.nexustools.jitdynamo.spi.DynamoPolymorphicIC
import com.nexustools.jitdynamo.spi.DynamoRuntimeHooks
import com.nexustools.jitdynamo.spi.DynamoShapeObject
import com.nexustools.jitdynamo.spi.DynamoValueAdapter
import com.nexustools.jitdynamo.spi.DynamoValueCodec
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.JestSuiteNode
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.jestSuite
import com.nexustools.kphp.optimizer.PhpCompileTimeValue

private class RecordingScope(val label: String, val log: MutableList<String>, val failOnClose: Boolean = false) : AutoCloseable {
    var closed: Boolean = false
        private set

    override fun close() {
        closed = true
        log.add(label)
        if (failOnClose) {
            throw IllegalStateException("boom:$label")
        }
    }
}

@JestSuite
val runtimeCanonicalAndOptimizationTestSuite: JestSuiteNode = jestSuite("RuntimeCanonicalAndOptimizationSuite") {
    describe("PhpIdentifiers, PHP 8 exact constants, and lowercase registry contracts") {
        it("normalizes PHP 8 constant names with lowercase namespace prefixes and exact short names") {
            expect(PhpIdentifiers.normalizeConstantName("MY_CONST")).toBe("MY_CONST")
            expect(PhpIdentifiers.normalizeConstantName("\\MY_CONST")).toBe("MY_CONST")
            expect(PhpIdentifiers.normalizeConstantName("my_const")).toBe("my_const")
            expect(PhpIdentifiers.normalizeConstantName("")).toBe("")
            expect(PhpIdentifiers.normalizeConstantName("Foo\\Bar\\MY_CONST")).toBe("foo\$\$bar\$\$MY_CONST")
            expect(PhpIdentifiers.normalizeConstantName("\\Foo\\Bar\\myConst")).toBe("foo\$\$bar\$\$myConst")
            expect(PhpIdentifiers.normalizeConstantName("Foo\$\$Bar\$\$MY_CONST")).toBe("foo\$\$bar\$\$MY_CONST")
            expect(PhpIdentifiers.normalizeConstantName("Foo\\Bar\$\$MixedConst")).toBe("foo\$\$bar\$\$MixedConst")

            expect(PhpIdentifiers.isCanonicalConstantKey("MY_CONST")).toBe(true)
            expect(PhpIdentifiers.isCanonicalConstantKey("foo\$\$bar\$\$MY_CONST")).toBe(true)
            expect(PhpIdentifiers.isCanonicalConstantKey("Foo\$\$bar\$\$MY_CONST")).toBe(false)
            expect(PhpIdentifiers.isCanonicalConstantKey("foo\\MY_CONST")).toBe(false)

            expect(PhpIdentifiers.isCanonicalLowercaseKey("app\$\$http\$\$ctrl")).toBe(true)
            expect(PhpIdentifiers.isCanonicalLowercaseKey("App\$\$ctrl")).toBe(false)
            expect(PhpIdentifiers.isCanonicalLowercaseKey("app\\ctrl")).toBe(false)
            expect(PhpIdentifiers.isCanonicalLowercaseKey("")).toBe(false)

            val alreadyLower = "already_canonical"
            expect(PhpIdentifiers.toLowercaseAsciiIfNeeded(alreadyLower) === alreadyLower).toBe(true)
            expect(PhpIdentifiers.toLowercaseAsciiIfNeeded("MixedCase")).toBe("mixedcase")
            expect(PhpIdentifiers.normalizeRegistryName(alreadyLower) === alreadyLower).toBe(true)
            expect(PhpIdentifiers.namespaceName("app\$\$sub\$\$Cls")).toBe("app\\sub")
            expect(PhpIdentifiers.shortName("app\$\$sub\$\$Cls")).toBe("Cls")
        }

        it("enforces single-insertion PHP 8 case-sensitive constants without lowercase fallback") {
            val engine = PhpEngine()
            engine.registerConstant("App\\Config\\API_KEY", PhpValue.PhpString.fromString("secret-upper"))
            engine.registerConstant("App\\Config\\api_key", PhpValue.PhpString.fromString("secret-lower"))
            engine.registerConstant("TOP_CONST", PhpValue.PhpInt.of(100))

            expect(engine.constants.containsKey("app\$\$config\$\$API_KEY")).toBe(true)
            expect(engine.constants.containsKey("app\$\$config\$\$api_key")).toBe(true)
            expect(engine.constants.containsKey("top_const")).toBe(false)
            expect(engine.defines.containsKey("top_const")).toBe(false)

            val ctx = engine.createContext()
            expect(ctx.getConstant("app\\config\\API_KEY")?.toPhpString()).toBe("secret-upper")
            expect(ctx.getConstant("APP\\CONFIG\\API_KEY")?.toPhpString()).toBe("secret-upper")
            expect(ctx.getConstant("App\\Config\\api_key")?.toPhpString()).toBe("secret-lower")
            expect(ctx.hasConstant("TOP_CONST")).toBe(true)
            expect(ctx.hasConstant("top_const")).toBe(false)
            expect(ctx.getConstant("top_const")).toBe(null)
            expect(ctx.getConstantCanonical("TOP_CONST")?.toPhpInt()).toBe(100L)

            expect(ctx.defineConstant("Ns\\Sub\\CaseConst", PhpValue.PhpInt.of(7))).toBe(true)
            expect(ctx.defineConstant("NS\\SUB\\CaseConst", PhpValue.PhpInt.of(8))).toBe(false)
            expect(ctx.defineConstant("Ns\\Sub\\caseconst", PhpValue.PhpInt.of(9))).toBe(true)
            expect(ctx.getConstant("ns\\sub\\CaseConst")?.toPhpInt()).toBe(7L)
            expect(ctx.getConstant("ns\\sub\\caseconst")?.toPhpInt()).toBe(9L)
        }

        it("preserves original casing in PhpReflectionMetadata and keeps defaultOptFuns in toCompileConfig") {
            val engine = PhpEngine()
            val ifaceBase = PhpInterfaceMeta("App\\Contracts\\BaseContract")
            val ifaceSub = PhpInterfaceMeta("App\\Contracts\\SubContract", parentInterfaces = listOf(ifaceBase))
            engine.registerInterface(ifaceBase)
            engine.registerInterface(ifaceSub)

            val traitMeta = PhpTraitMeta(
                name = "App\\Traits\\Auditable",
                methods = mapOf("auditLog" to PhpMethodMeta("auditLog", declaringClassName = "App\\Traits\\Auditable") { _, _, _ -> PhpValue.PhpNull })
            )
            engine.registerTrait(traitMeta)

            val parentCls = PhpClassMeta(
                name = "App\\Domain\\BaseEntity",
                interfaces = listOf(ifaceSub),
                ownMethods = mapOf("identify" to PhpMethodMeta("identify", declaringClassName = "App\\Domain\\BaseEntity") { _, _, _ -> PhpValue.PhpNull })
            )
            val childCls = PhpClassMeta(
                name = "App\\Domain\\OrderEntity",
                parentClass = parentCls,
                traits = listOf(traitMeta)
            )
            engine.registerClass(parentCls)
            engine.registerClass(childCls)

            expect(childCls.registryName).toBe("app\$\$domain\$\$orderentity")
            expect(childCls.originalName).toBe("App\\Domain\\OrderEntity")
            expect(childCls.originalClassName).toBe("OrderEntity")
            expect(childCls.originalNamespace).toBe("App\\Domain")
            expect(childCls.reflectionMetadata.originalName).toBe("App\\Domain\\OrderEntity")

            expect(childCls.isSubclassOfCanonical("app\$\$domain\$\$baseentity")).toBe(true)
            expect(childCls.isSubclassOfCanonical("app\$\$contracts\$\$basecontract")).toBe(true)
            expect(childCls.implementsInterfaceCanonical("app\$\$contracts\$\$basecontract")).toBe(true)
            expect(childCls.implementsInterfaceCanonical("app\$\$domain\$\$baseentity")).toBe(false)
            expect(ifaceSub.isSubinterfaceOfCanonical("app\$\$contracts\$\$basecontract")).toBe(true)

            val fn = PhpFunction("App\\Helpers\\formatCurrency") { _, _ -> PhpValue.PhpNull }
            engine.registerFunction(fn)
            expect(fn.registryName).toBe("app\$\$helpers\$\$formatcurrency")
            expect(fn.originalName).toBe("App\\Helpers\\formatCurrency")
            expect(fn.originalNamespace).toBe("App\\Helpers")
            expect(fn.reflectionMetadata.canonicalName).toBe("app\$\$helpers\$\$formatcurrency")

            val cMeta = PhpConstantMeta("App\\Config\\MAX_RETRY", PhpValue.PhpInt.of(3), declaringClassName = "App\\Config\\Settings")
            expect(cMeta.canonicalName).toBe("app\$\$config\$\$MAX_RETRY")
            expect(cMeta.originalClassName).toBe("App\\Config\\Settings")
            expect(cMeta.originalNamespace).toBe("App\\Config")

            val enumMeta = PhpEnumMeta("App\\Enums\\OrderState", backingType = "string", interfaces = listOf(ifaceBase))
            enumMeta.addCase("Open", PhpValue.PhpString.fromString("open"))
            engine.registerEnum(enumMeta)
            expect(enumMeta.implementsInterfaceCanonical(PhpProtocolNames.UNIT_ENUM)).toBe(true)
            expect(enumMeta.implementsInterfaceCanonical(PhpProtocolNames.BACKED_ENUM)).toBe(true)
            expect(enumMeta.implementsInterfaceCanonical("app\$\$contracts\$\$basecontract")).toBe(true)
            expect(enumMeta.asClassMeta() === enumMeta.asClassMeta()).toBe(true)
            enumMeta.addCase("Closed", PhpValue.PhpString.fromString("closed"))
            expect(enumMeta.asClassMeta().constants.containsKey("Closed")).toBe(true)

            engine.registerConstant("TOP_CONST", PhpValue.PhpInt.of(100))
            val cfg = engine.toCompileConfig()
            expect(cfg.optFuns.containsKey("strlen")).toBe(true)
            expect(cfg.optFuns.containsKey("count")).toBe(true)
            expect(cfg.optFuns.containsKey("array_keys")).toBe(true)
            expect(cfg.builtinTraits.contains("app\$\$traits\$\$auditable")).toBe(true)
            expect(cfg.builtinEnums.contains("app\$\$enums\$\$orderstate")).toBe(true)
            expect(cfg.constants["TOP_CONST"]).toEqual(PhpCompileTimeValue.IntVal(100L))
        }
    }

    describe("Zero-allocation lightweight stack frames, lazy trace materialization, and reflection functions") {
        it("tracks lightweight frames without PhpScope allocation and lazily formats cased traces") {
            val engine = PhpEngine()
            val ctx = engine.createContext()
            ctx.currentFile = "/app/src/OrderService.php"
            ctx.currentLine = 42

            val frameA = PhpFrameMetadata(
                canonicalId = "app\$\$service\$\$orderservice::process",
                originalClassName = "OrderService",
                originalFunctionName = "process",
                originalNamespace = "App\\Service",
                filePath = "/app/src/OrderService.php",
                callKind = "->"
            )
            val frameB = PhpFrameMetadata(
                canonicalId = "app\$\$service\$\$helper",
                originalClassName = "",
                originalFunctionName = "helper",
                originalNamespace = "App\\Service",
                filePath = "/app/src/helpers.php",
                callKind = ""
            )

            ctx.pushLightweightFrame(frameA, 42, arrayOf(PhpValue.PhpString.fromString("ord-1")))
            ctx.pushLightweightFrame(frameB, 99, arrayOf(PhpValue.PhpInt.of(7), PhpValue.PhpBool.TRUE))

            expect(ctx.frameDepth).toBe(2)
            expect(ctx.scopeStack.isEmpty()).toBe(true)
            expect(ctx.getCurrentFunctionArgCount()).toBe(2)
            expect(ctx.getCurrentFunctionArg(0)?.toPhpInt()).toBe(7L)
            expect(ctx.getCallerFunctionArgCount()).toBe(1)
            expect(ctx.getCallerFunctionArg(0)?.toPhpString()).toBe("ord-1")

            val snap = ctx.snapshotTrace(options = 1, limit = 0)
            expect(snap.isMaterialized).toBe(false)
            expect(snap.depth).toBe(2)

            val traceStr = snap.formatTraceAsString("RuntimeException", "Failed", "/app/src/helpers.php", 99)
            expect(snap.isMaterialized).toBe(true)
            expect(traceStr).toContain("App\\Service\\helper()")
            expect(traceStr).toContain("App\\Service\\OrderService->process()")

            val excObj = ctx.createObject("Exception", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("boom"))))
            val excSnap = excObj.nativeData as PhpTraceSnapshot
            expect(excSnap.isMaterialized).toBe(false)
            val excTraceArr = ctx.callMethod(excObj, "getTrace") as PhpValue.PhpArray
            expect(excSnap.isMaterialized).toBe(true)
            expect(excTraceArr.size).toBe(2)

            ctx.popLightweightFrame()
            ctx.popLightweightFrame()
            expect(ctx.frameDepth).toBe(0)
        }

        it("implements get_called_class, get_defined_functions, get_declared_*, and get_defined_constants with original casing") {
            val engine = PhpEngine()
            engine.registerConstant("App\\MyNs\\CaseSensitive", PhpValue.PhpString.fromString("ok"))
            val parentCls = PhpClassMeta(
                name = "App\\BaseModel",
                ownMethods = mapOf(
                    "who" to PhpMethodMeta("who", isStatic = true, declaringClassName = "App\\BaseModel") { ctx, _, _ ->
                        ctx.callFunction("get_called_class")
                    }
                )
            )
            val childCls = PhpClassMeta(name = "App\\UserModel", parentClass = parentCls)
            val iface = PhpInterfaceMeta("App\\Contracts\\Renderable")
            val traitMeta = PhpTraitMeta("App\\Traits\\Timestampable")
            engine.registerInterface(iface)
            engine.registerTrait(traitMeta)
            engine.registerClass(parentCls)
            engine.registerClass(childCls)

            val ctx = engine.createContext()
            ctx.functions["app\$\$customfn"] = PhpFunction("App\\customFn") { _, _ -> PhpValue.PhpNull }
            ctx.defineConstant("REQUEST_FLAG", PhpValue.PhpInt.of(12))

            expect(ctx.callStaticMethod("App\\UserModel", "who").toPhpString()).toBe("App\\UserModel")

            var threwOutside = false
            try {
                ctx.callFunction("get_called_class")
            } catch (_: PhpError) {
                threwOutside = true
            }
            expect(threwOutside).toBe(true)

            val defs = ctx.callFunction("get_defined_functions") as PhpValue.PhpArray
            val internalFns = (defs["internal"] as PhpValue.PhpArray).values().map { it.toPhpString() }
            val userFns = (defs["user"] as PhpValue.PhpArray).values().map { it.toPhpString() }
            expect(internalFns.contains("strlen")).toBe(true)
            expect(userFns.contains("App\\customFn")).toBe(true)

            val declClasses = (ctx.callFunction("get_declared_classes") as PhpValue.PhpArray).values().map { it.toPhpString() }
            expect(declClasses.contains("App\\UserModel")).toBe(true)
            val declIfaces = (ctx.callFunction("get_declared_interfaces") as PhpValue.PhpArray).values().map { it.toPhpString() }
            expect(declIfaces.contains("App\\Contracts\\Renderable")).toBe(true)
            val declTraits = (ctx.callFunction("get_declared_traits") as PhpValue.PhpArray).values().map { it.toPhpString() }
            expect(declTraits.contains("App\\Traits\\Timestampable")).toBe(true)

            val constsFlat = ctx.callFunction("get_defined_constants") as PhpValue.PhpArray
            expect(constsFlat["App\\MyNs\\CaseSensitive"]?.toPhpString()).toBe("ok")
            expect(constsFlat["REQUEST_FLAG"]?.toPhpInt()).toBe(12L)

            val constsCat = ctx.callFunction("get_defined_constants", listOf(PhpLiteralCell(PhpValue.PhpBool.TRUE))) as PhpValue.PhpArray
            val coreConsts = constsCat["Core"] as PhpValue.PhpArray
            val userConsts = constsCat["user"] as PhpValue.PhpArray
            expect(coreConsts["App\\MyNs\\CaseSensitive"]?.toPhpString()).toBe("ok")
            expect(userConsts["REQUEST_FLAG"]?.toPhpInt()).toBe(12L)
        }
    }

    describe("Precompiled strings, OutputBuffer, dual-mode PhpArray, PhpInt cache, PhpObject, and DynamoForeignValue") {
        it("precomputes PhpString metadata, rawBytesUnsafe, numeric guards, and OutputBuffer incremental byteLength") {
            val rawBytes = "  -42.5 ".encodeToByteArray()
            val preNum = PhpValue.PhpString.fromPreencodedBytes(rawBytes, "  -42.5 ", precomputeMetadata = true)
            expect(preNum.rawBytesUnsafe() === rawBytes).toBe(true)
            expect(preNum.isNumericPrefix).toBe(true)
            expect(preNum.parseStrictNumericDouble()).toBe(-42.5)
            expect(preNum.hashCode()).toBe(rawBytes.contentHashCode())

            val nonNum = PhpValue.PhpString.fromPreencodedBytes("hello".encodeToByteArray(), "hello", precomputeMetadata = true)
            expect(nonNum.isNumericPrefix).toBe(false)
            expect(nonNum.parseStrictNumericDouble()).toBe(null)
            expect(PhpValue.PhpString.fromString("123px").isNumericPrefix).toBe(true)
            expect(PhpValue.PhpString.fromString("123px").parseStrictNumericDouble()).toBe(null)

            val ctx = PhpEngine().createContext()
            ctx.callFunction("ob_start")
            ctx.echoPreencodedBytes("hello ".encodeToByteArray(), "hello ")
            ctx.echo("€") // 3 UTF-8 bytes
            expect(ctx.callFunction("ob_get_length").toPhpInt()).toBe(9L)
            val status = ctx.callFunction("ob_get_status") as PhpValue.PhpArray
            expect(status["buffer_used"]?.toPhpInt()).toBe(9L)
            expect(ctx.callFunction("ob_get_clean").toPhpString()).toBe("hello €")

            ctx.echoPreencodedBytes("direct-bytes".encodeToByteArray())
            expect(ctx.outputText).toBe("direct-bytes")
            expect(ctx.outputBytes().decodeToString()).toBe("direct-bytes")
        }

        it("supports dual-mode packed PhpArray, auto-promotion, COW templates, and PhpInt small cache") {
            expect(PhpValue.PhpInt.of(-256L) === PhpValue.PhpInt.of(-256)).toBe(true)
            expect(PhpValue.PhpInt.of(4096L) === PhpValue.PhpInt.of(4096)).toBe(true)
            expect(PhpValue.PhpInt.of(4097L) === PhpValue.PhpInt.of(4097L)).toBe(false)
            expect(PhpValue.PhpInt.of(-257L) === PhpValue.PhpInt.of(-257L)).toBe(false)

            val packed = PhpValue.PhpArray.listOf(PhpValue.PhpInt.of(10), PhpValue.PhpInt.of(20), PhpValue.PhpInt.of(30))
            expect(packed.isPackedMode).toBe(true)
            expect(packed.isList()).toBe(true)
            expect(packed.size).toBe(3)
            expect(packed.resetPointer()?.toPhpInt()).toBe(10L)
            expect(packed.nextPointer()?.toPhpInt()).toBe(20L)
            expect(packed.endPointer()?.toPhpInt()).toBe(30L)
            expect(packed.prevPointer()?.toPhpInt()).toBe(20L)

            val seen = mutableListOf<Long>()
            expect(packed.forEachPackedValue { _, v -> seen.add(v.toPhpInt()) }).toBe(true)
            expect(seen).toEqual(listOf(10L, 20L, 30L))

            expect(packed.popLast()?.toPhpInt()).toBe(30L)
            expect(packed.isPackedMode).toBe(true)
            expect(packed.shiftFirst()?.toPhpInt()).toBe(10L)
            expect(packed.unshiftAll(listOf(PhpValue.PhpInt.of(5)))).toBe(2)
            expect(packed[0]?.toPhpInt()).toBe(5L)
            expect(packed[1]?.toPhpInt()).toBe(20L)
            expect(packed.isPackedMode).toBe(true)

            val tmpl = PhpValue.PhpArray.fromTemplate(PhpValue.PhpInt.of(1), PhpValue.PhpInt.of(2))
            val copy = PhpValue.PhpArray.fromTemplate(tmpl)
            expect(copy.storageToken === tmpl.storageToken).toBe(true)
            copy.append(PhpValue.PhpInt.of(3))
            expect(tmpl.size).toBe(2)
            expect(copy.size).toBe(3)

            // Sparse key promotes packed -> map mode cleanly
            copy[10L] = PhpValue.PhpString.fromString("sparse")
            expect(copy.isPackedMode).toBe(false)
            expect(copy.isList()).toBe(false)
            expect(copy[10L]?.toPhpString()).toBe("sparse")

            // String key promotes packed -> map mode cleanly
            val promotedStr = PhpValue.PhpArray.listOf(PhpValue.PhpInt.of(1))
            promotedStr["name"] = PhpValue.PhpString.fromString("alice")
            expect(promotedStr.isPackedMode).toBe(false)
            expect(promotedStr["name"]?.toPhpString()).toBe("alice")
        }

        it("implements DynamoForeignValue views, hooked property IC bypass, and allocation-free arithmetic") {
            expect(DynamoValueCodec.toLong(PhpValue.PhpInt.of(42))).toBe(42L)
            expect(DynamoValueCodec.toDouble(PhpValue.PhpFloat(3.5))).toBe(3.5)
            expect(DynamoValueCodec.toBoolean(PhpValue.PhpBool.TRUE)).toBe(true)
            expect(DynamoValueCodec.asStringOrNull(PhpValue.PhpString.fromString("hi"))).toBe("hi")
            expect(PhpValue.PhpNull.unwrapPrimitiveOrNull()).toBe(null)
            expect(DynamoValueAdapter.toHostValue(PhpValue.PhpNull)).toBe(PhpValue.PhpNull)
            expect((DynamoValueAdapter.toHostValue(PhpValue.PhpArray.listOf(PhpValue.PhpInt.of(1), PhpValue.PhpInt.of(2))) as List<*>)).toEqual(listOf(1L, 2L))
            val mapHost = DynamoValueAdapter.toHostValue(PhpValue.PhpArray.assocOf("k" to PhpValue.PhpString.fromString("v"))) as Map<*, *>
            expect(mapHost["k"]).toBe("v")

            PhpEngine().use { closureEngine ->
                val closureCtx = closureEngine.createContext()
                val closure = PhpValue.PhpClosure(context = closureCtx) { _, args ->
                    PhpValue.PhpInt.of((args.firstOrNull()?.get()?.toPhpInt() ?: 0L) * 3L)
                }
                val callable: DynamoCallable = DynamoValueAdapter.toCallableOrNull(closure)!!
                expect((callable.call(null, 7L) as PhpValue.PhpInt).value).toBe(21L)
            }

            val cls = PhpClassMeta(
                name = "Account",
                ownProperties = linkedMapOf(
                    "raw" to PhpPropertyMeta("raw", defaultValue = PhpValue.PhpInt.of(10)),
                    "doubled" to PhpPropertyMeta(
                        name = "doubled",
                        getHook = { _, obj -> PhpValue.PhpInt.of((obj.readPropertyRaw("raw")?.toPhpInt() ?: 0L) * 2L) },
                        setHook = { _, obj, v -> obj.writePropertyRaw("raw", PhpValue.PhpInt.of(v.toPhpInt() / 2L)) }
                    )
                )
            )
            val ctx = PhpEngine().createContext()
            val a1 = cls.instantiate(ctx)
            val a2 = cls.instantiate(ctx)
            expect(a1.objectId < a2.objectId).toBe(true)
            expect(a1.hasHookedProperties).toBe(true)
            expect(a1.bypassesPropertyIc("doubled")).toBe(true)
            expect(a1.resolveDynamoSlot("doubled")).toBe(-1)
            expect(a1.resolveDynamoSlot("raw") >= 0).toBe(true)
            expect(ctx.getProperty(a1, "doubled").toPhpInt()).toBe(20L)
            ctx.setProperty(a1, "doubled", PhpValue.PhpInt.of(50))
            expect(ctx.getProperty(a1, "raw").toPhpInt()).toBe(25L)

            expect(ctx.add(PhpValue.PhpInt.of(2), PhpValue.PhpString.fromString("3")).toPhpInt()).toBe(5L)
            expect(ctx.divide(PhpValue.PhpInt.of(7), PhpValue.PhpInt.of(2)).toPhpFloat()).toBe(3.5)
            expect(ctx.pow(PhpValue.PhpInt.of(2), PhpValue.PhpInt.of(5)).toPhpInt()).toBe(32L)
        }
    }

    describe("PhpOverlayMap isolation and AutoCloseable engine/context lifecycle") {
        it("isolates PhpOverlayMap writes and tombstones without mutating base map") {
            val base = linkedMapOf("a" to 1, "b" to 2, "c" to 3)
            val overlay = PhpOverlayMap(base)

            expect(overlay.size).toBe(3)
            expect(overlay["a"]).toBe(1)
            expect(overlay.isUnmodifiedBaseKey("a")).toBe(true)

            overlay["b"] = 20
            overlay["d"] = 4
            expect(overlay.remove("a")).toBe(1)
            expect(overlay.size).toBe(3)
            expect(overlay.containsKey("a")).toBe(false)
            expect(overlay["b"]).toBe(20)
            expect(overlay["d"]).toBe(4)
            expect(overlay.localEntries()).toEqual(mapOf("b" to 20, "d" to 4))

            // Base map remains untouched
            expect(base).toEqual(linkedMapOf("a" to 1, "b" to 2, "c" to 3))

            // Re-inserting removed key restores it
            overlay["a"] = 99
            expect(overlay.containsKey("a")).toBe(true)
            expect(overlay.size).toBe(4)

            overlay.clear()
            expect(overlay.isEmpty()).toBe(true)
            expect(base.size).toBe(3)
        }

        it("isolates PhpContext overlays and closes AutoCloseable scopes and file invalidation listeners") {
            val closedLog = mutableListOf<String>()
            val invalidated = mutableListOf<String>()
            val engine = PhpEngine()
            engine.addFileInvalidationListener { paths -> invalidated.addAll(paths) }

            val s1 = RecordingScope("eng1", closedLog)
            val s1Replacement = RecordingScope("eng1_new", closedLog)
            engine.registerEngineScope("loader", s1)
            engine.registerEngineScope("loader", s1Replacement)
            expect(s1.closed).toBe(true)
            expect(s1Replacement.closed).toBe(false)

            val s2 = RecordingScope("eng2", closedLog)
            engine.registerEngineScope("cache", s2)
            expect(engine.evictEngineScope("cache")).toBe(true)
            expect(engine.evictEngineScope("missing")).toBe(false)
            expect(s2.closed).toBe(true)

            engine.invalidateFiles(listOf("/app/a.php", "/app/b.php"))
            expect(invalidated).toEqual(listOf("/app/a.php", "/app/b.php"))

            val ctx1 = engine.createContext()
            val ctx2 = engine.createContext()
            ctx1.defineConstant("REQ_ONLY", PhpValue.PhpInt.of(1))
            expect(ctx2.hasConstant("REQ_ONLY")).toBe(false)
            expect(engine.constants.containsKey("REQ_ONLY")).toBe(false)

            val reqScopeA = RecordingScope("reqA", closedLog)
            val reqScopeB = RecordingScope("reqB", closedLog)
            ctx1.registerRequestScope(reqScopeA)
            ctx1.registerRequestScope(reqScopeB)
            ctx1.close()
            expect(reqScopeA.closed).toBe(true)
            expect(reqScopeB.closed).toBe(true)
            expect(engine.contexts.contains(ctx1)).toBe(false)

            engine.close()
            expect(s1Replacement.closed).toBe(true)
            expect(engine.contexts.isEmpty()).toBe(true)
        }
    }
}
