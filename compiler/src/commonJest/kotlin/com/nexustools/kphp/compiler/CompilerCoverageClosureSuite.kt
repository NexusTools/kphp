package com.nexustools.kphp.compiler

import com.nexustools.jitdynamo.ir.DynamoBasicBlock
import com.nexustools.jitdynamo.ir.DynamoClassDecl
import com.nexustools.jitdynamo.ir.DynamoConstantPool
import com.nexustools.jitdynamo.ir.DynamoConstructorDecl
import com.nexustools.jitdynamo.ir.DynamoEnumDecl
import com.nexustools.jitdynamo.ir.DynamoEnumEntryDecl
import com.nexustools.jitdynamo.ir.DynamoFormatTemplateKind
import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoInstruction
import com.nexustools.jitdynamo.ir.DynamoIrBuilder
import com.nexustools.jitdynamo.ir.DynamoMethodDecl
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoNamespaceDecl
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoPrecompiledArtifactDescriptor
import com.nexustools.jitdynamo.ir.DynamoRegexDescriptor
import com.nexustools.jitdynamo.ir.DynamoRegexDialect
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.ir.DynamoVisibility
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationPassContext
import com.nexustools.jitdynamo.ir.opt.DynamoPureIntrinsicRegistry
import com.nexustools.jitdynamo.spi.DynamoException
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.jitdynamo.spi.DynamoShapeObject
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.JestSuiteNode
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.jestSuite
import com.nexustools.knode.model.KNodeFsRmOptions
import com.nexustools.knode.modules.fs.KNodeFs
import com.nexustools.knode.modules.os.KNodeOs
import com.nexustools.knode.modules.path.KNodePath
import com.nexustools.kphp.abi.KphpAbiCallContext
import com.nexustools.kphp.abi.KphpAbiFunctionEffectFlags
import com.nexustools.kphp.abi.KphpAbiValue
import com.nexustools.kphp.abi.KphpExtensionDescriptor
import com.nexustools.kphp.abi.KphpExtensionProvider
import com.nexustools.kphp.abi.KphpExtensionRegistrar
import com.nexustools.kphp.optimizer.PhpFileLoader
import com.nexustools.kphp.parser.PhpParser
import com.nexustools.kphp.parser.ast.PhpArrowFunctionExpr
import com.nexustools.kphp.parser.ast.PhpClassDecl
import com.nexustools.kphp.parser.ast.PhpClosureExpr
import com.nexustools.kphp.parser.ast.PhpExpressionStmt
import com.nexustools.kphp.parser.ast.PhpMethodDecl
import com.nexustools.kphp.runtime.PhpClassMeta
import com.nexustools.kphp.runtime.PhpConstantMeta
import com.nexustools.kphp.runtime.PhpEngine
import com.nexustools.kphp.runtime.PhpEnumMeta
import com.nexustools.kphp.runtime.PhpError
import com.nexustools.kphp.runtime.PhpException
import com.nexustools.kphp.runtime.PhpExitSignal
import com.nexustools.kphp.runtime.PhpFatalError
import com.nexustools.kphp.runtime.PhpFrameMetadata
import com.nexustools.kphp.runtime.PhpFunction
import com.nexustools.kphp.runtime.PhpInterfaceMeta
import com.nexustools.kphp.runtime.PhpLiteralCell
import com.nexustools.kphp.runtime.PhpMethodMeta
import com.nexustools.kphp.runtime.PhpParameterMeta
import com.nexustools.kphp.runtime.PhpPropertyMeta
import com.nexustools.kphp.runtime.PhpReference
import com.nexustools.kphp.runtime.PhpTraitMeta
import com.nexustools.kphp.runtime.PhpTypeError
import com.nexustools.kphp.runtime.PhpValue
import com.nexustools.kphp.runtime.PhpVariableCell
import com.nexustools.kphp.runtime.PhpVisibility

private class PlainCompiledObj

private class MagicNativeHost

private class TestCompiledShape(
    var x: Any? = null,
    var label: Any? = null
) : DynamoShapeObject {
    override val dynamoShapeId: Int = 101

    override fun resolveDynamoSlot(name: String): Int = when (name.removePrefix("$")) {
        "x" -> 0
        "label" -> 1
        else -> -1
    }

    override fun readDynamoSlot(slot: Int): Any? = when (slot) {
        0 -> x
        1 -> label
        else -> null
    }

    override fun writeDynamoSlot(slot: Int, value: Any?) {
        when (slot) {
            0 -> x = value
            1 -> label = value
        }
    }
}

@JestSuite
val compilerCoverageClosureSuite: JestSuiteNode = jestSuite("CompilerCoverageClosureSuite") {
    describe("KphpDynamoRuntimeHooks DynamoShapeObject, magic hooks, hotReload generation invalidation, and dynamic operators") {
        it("reads/writes/issets DynamoShapeObject slots, falls through dynamic properties, triggers __get/__set, and invalidates on hotReload") {
            val engine = PhpEngine()
            engine.createContext().use { ctx ->
                val hooks = KphpDynamoRuntimeHooks(ctx)

                val plainMeta = PhpClassMeta(
                    name = "TestCompiledShape",
                    ownProperties = mapOf(
                        "x" to PhpPropertyMeta("x", PhpVisibility.PUBLIC, defaultValue = PhpValue.PhpInt(5L)),
                        "label" to PhpPropertyMeta("label", PhpVisibility.PUBLIC, defaultValue = PhpValue.PhpString.fromString("init")),
                        "extraDefault" to PhpPropertyMeta("extraDefault", PhpVisibility.PUBLIC, defaultValue = PhpValue.PhpInt(77L))
                    )
                )
                ctx.classes[plainMeta.registryName] = plainMeta

                val shape = TestCompiledShape(x = PhpValue.PhpInt(42L), label = null)
                expect(hooks.getProperty(shape, "x")).toEqual(PhpValue.PhpInt(42L))
                expect(hooks.getProperty(shape, "extraDefault")).toEqual(PhpValue.PhpInt(77L))
                expect(hooks.getProperty(shape, "missing")).toBe(PhpValue.PhpNull)

                // Write to shape slot + dynamic fallthrough property + sync wrapper
                hooks.setProperty(shape, "\$label", "updated")
                expect((shape.label as PhpValue.PhpString).asUtf8String()).toBe("updated")
                hooks.setProperty(shape, "dynProp", 99L)
                expect(hooks.getProperty(shape, "dynProp")).toEqual(PhpValue.PhpInt(99L))

                expect(hooks.callDirect("__kphp_isset_prop", arrayOf(shape, "x"))).toBe(true)
                expect(hooks.callDirect("__kphp_isset_prop", arrayOf(shape, "dynProp"))).toBe(true)
                expect(hooks.callDirect("__kphp_isset_prop", arrayOf(shape, "absent"))).toBe(false)

                val wrapped = hooks.toPhpValue(shape) as PhpValue.PhpObject
                expect(wrapped.readPropertyRaw("x")).toEqual(PhpValue.PhpInt(42L))
                expect(wrapped.readPropertyRaw("dynProp")).toEqual(PhpValue.PhpInt(99L))
                expect(hooks.getProperty(wrapped, "x")).toEqual(PhpValue.PhpInt(42L))
                hooks.setProperty(wrapped, "x", 84L)
                expect(shape.x).toEqual(PhpValue.PhpInt(84L))
                hooks.setProperty(wrapped, "dynProp2", "d2")

                expect(hooks.deleteProperty(shape, "dynProp")).toBe(true)
                expect(hooks.getProperty(shape, "dynProp")).toBe(PhpValue.PhpNull)

                // Magic __get / __set hooks on compiled object without slot
                val magicBag = LinkedHashMap<String, PhpValue>()
                val magicMeta = PhpClassMeta(
                    name = "MagicCompiledShape",
                    ownMethods = mapOf(
                        "__get" to PhpMethodMeta(
                            name = "__get",
                            visibility = PhpVisibility.PUBLIC,
                            invoker = { c, _, args ->
                                val k = args[0].get().toPhpString(c)
                                magicBag[k] ?: PhpValue.PhpString.fromString("magic:$k")
                            }
                        ),
                        "__set" to PhpMethodMeta(
                            name = "__set",
                            visibility = PhpVisibility.PUBLIC,
                            invoker = { c, _, args ->
                                val k = args[0].get().toPhpString(c)
                                magicBag[k] = args[1].get()
                                PhpValue.PhpNull
                            }
                        )
                    )
                )
                ctx.classes[magicMeta.registryName] = magicMeta
                val magicObj = ctx.createObject("MagicCompiledShape", emptyList())
                expect((hooks.getProperty(magicObj, "ghost") as PhpValue).toPhpString(ctx)).toBe("magic:ghost")
                hooks.setProperty(magicObj, "ghost", "real")
                expect((hooks.getProperty(magicObj, "ghost") as PhpValue).toPhpString(ctx)).toBe("real")

                // Hot-reload generation invalidation when compiledModule is swapped
                val compiler = KphpCompiler(engine = engine)
                val res1 = compiler.compileSource(
                    "<?php\nfunction hot_fn(): int { return 10; }\n",
                    filePath = "/app/hot1.php",
                    overrideOptions = KphpCompilerOptions(enableNoopBypass = false)
                )
                val res2 = compiler.compileSource(
                    "<?php\nfunction hot_fn(): int { return 20; }\n",
                    filePath = "/app/hot2.php",
                    overrideOptions = KphpCompilerOptions(enableNoopBypass = false)
                )
                try {
                    hooks.compiledModule = res1.compiledModule
                    res1.execute(ctx)
                    expect(ctx.callFunction("hot_fn", emptyList())).toEqual(PhpValue.PhpInt(10L))

                    hooks.compiledModule = res2.compiledModule
                    res2.execute(ctx)
                    expect(ctx.callFunction("hot_fn", emptyList())).toEqual(PhpValue.PhpInt(20L))
                    hooks.compiledModule = null
                } finally {
                    res1.close()
                    res2.close()
                }
            }
            engine.close()
        }

        it("covers all dynamicBinary, dynamicCompare, dynamicUnary, cast, typeOf, instanceOf, index/static, and throwable hooks") {
            val engine = PhpEngine()
            engine.createContext().use { ctx ->
                val hooks = KphpDynamoRuntimeHooks(ctx)

                // dynamicBinary
                expect(hooks.dynamicBinary(DynamoOpcode.DYN_ADD, 2L, 3L)).toEqual(PhpValue.PhpInt(5L))
                expect(hooks.dynamicBinary(DynamoOpcode.DYN_SUB, 9L, 4L)).toEqual(PhpValue.PhpInt(5L))
                expect(hooks.dynamicBinary(DynamoOpcode.DYN_MUL, 3L, 4L)).toEqual(PhpValue.PhpInt(12L))
                expect(hooks.dynamicBinary(DynamoOpcode.DYN_DIV, 9L, 3L)).toEqual(PhpValue.PhpInt(3L))
                expect(hooks.dynamicBinary(DynamoOpcode.DYN_MOD, 10L, 3L)).toEqual(PhpValue.PhpInt(1L))
                expect(hooks.dynamicBinary(DynamoOpcode.DYN_POW, 2L, 5L)).toEqual(PhpValue.PhpInt(32L))
                expect(hooks.dynamicBinary(DynamoOpcode.DYN_CONCAT, "a", "b").toString()).toBe("ab")
                expect(hooks.dynamicBinary(DynamoOpcode.DYN_BIT_AND, 6L, 3L)).toEqual(PhpValue.PhpInt(2L))
                expect(hooks.dynamicBinary(DynamoOpcode.DYN_BIT_OR, 4L, 1L)).toEqual(PhpValue.PhpInt(5L))
                expect(hooks.dynamicBinary(DynamoOpcode.DYN_BIT_XOR, 6L, 3L)).toEqual(PhpValue.PhpInt(5L))
                expect((hooks.dynamicBinary(DynamoOpcode.DYN_BIT_XOR, "AB", "!!") as PhpValue.PhpString).asUtf8String()).toBe("`c")
                expect(hooks.dynamicBinary(DynamoOpcode.DYN_SHL, 1L, 4L)).toEqual(PhpValue.PhpInt(16L))
                expect(hooks.dynamicBinary(DynamoOpcode.DYN_SHL, 1L, 64L)).toEqual(PhpValue.PhpInt(0L))
                expect(hooks.dynamicBinary(DynamoOpcode.DYN_SHR, 16L, 2L)).toEqual(PhpValue.PhpInt(4L))
                expect(hooks.dynamicBinary(DynamoOpcode.DYN_SHR, -8L, 64L)).toEqual(PhpValue.PhpInt(-1L))
                expect(hooks.dynamicBinary(DynamoOpcode.DYN_USHR, -1L, 63L)).toEqual(PhpValue.PhpInt(1L))
                expect(hooks.dynamicBinary(DynamoOpcode.DYN_USHR, 1L, 64L)).toEqual(PhpValue.PhpInt(0L))

                var negShiftErr = false
                try {
                    hooks.dynamicBinary(DynamoOpcode.DYN_SHL, 1L, -1L)
                } catch (_: PhpError) {
                    negShiftErr = true
                }
                expect(negShiftErr).toBe(true)

                // dynamicCompare
                expect(hooks.dynamicCompare(DynamoOpcode.DYN_EQ, 5L, "5")).toBe(true)
                expect(hooks.dynamicCompare(DynamoOpcode.DYN_NE, 5L, "6")).toBe(true)
                expect(hooks.dynamicCompare(DynamoOpcode.DYN_STRICT_EQ, 5L, 5L)).toBe(true)
                expect(hooks.dynamicCompare(DynamoOpcode.DYN_STRICT_NE, 5L, "5")).toBe(true)
                expect(hooks.dynamicCompare(DynamoOpcode.DYN_LT, 1L, 2L)).toBe(true)
                expect(hooks.dynamicCompare(DynamoOpcode.DYN_LE, 2L, 2L)).toBe(true)
                expect(hooks.dynamicCompare(DynamoOpcode.DYN_GT, 3L, 2L)).toBe(true)
                expect(hooks.dynamicCompare(DynamoOpcode.DYN_GE, 3L, 3L)).toBe(true)
                expect(hooks.dynamicCompare(DynamoOpcode.DYN_SPACESHIP, 1L, 2L)).toEqual(PhpValue.PhpInt(-1L))

                // dynamicUnary & dynamicConcat & concatStrings
                expect(hooks.dynamicUnary(DynamoOpcode.DYN_NEG, 7L)).toEqual(PhpValue.PhpInt(-7L))
                expect(hooks.dynamicUnary(DynamoOpcode.DYN_NEG, Long.MIN_VALUE) is PhpValue.PhpFloat).toBe(true)
                expect(hooks.dynamicUnary(DynamoOpcode.DYN_NEG, 1.5)).toEqual(PhpValue.PhpFloat(-1.5))
                expect(hooks.dynamicUnary(DynamoOpcode.DYN_NEG, "12")).toEqual(PhpValue.PhpInt(-12L))
                expect(hooks.dynamicUnary(DynamoOpcode.DYN_NEG, "2.5")).toEqual(PhpValue.PhpFloat(-2.5))
                expect(hooks.dynamicUnary(DynamoOpcode.DYN_POS, "42")).toEqual(PhpValue.PhpInt(42L))
                expect(hooks.dynamicUnary(DynamoOpcode.DYN_POS, "3.5")).toEqual(PhpValue.PhpFloat(3.5))
                expect(hooks.dynamicUnary(DynamoOpcode.DYN_POS, true)).toEqual(PhpValue.PhpInt(1L))
                expect(hooks.dynamicUnary(DynamoOpcode.DYN_BIT_NOT, 0L)).toEqual(PhpValue.PhpInt(-1L))
                expect(hooks.dynamicUnary(DynamoOpcode.DYN_BIT_NOT, 1.9)).toEqual(PhpValue.PhpInt(-2L))
                expect((hooks.dynamicUnary(DynamoOpcode.DYN_BIT_NOT, "\u0000") as PhpValue.PhpString).asBytes()[0].toInt()).toBe(-1)
                expect(hooks.dynamicUnary(DynamoOpcode.DYN_NOT, false)).toBe(true)
                expect(hooks.dynamicConcat("foo", 123)).toBe("foo123")
                expect(hooks.concatStrings(arrayOf(null, "a", PhpValue.PhpInt(2L), PhpVariableCell(PhpValue.PhpInt(3L))))).toBe("a23")

                // isTruthy, typeOf, cast
                expect(hooks.isTruthy(PhpValue.PhpInt(1L))).toBe(true)
                expect(hooks.isTruthy(TestCompiledShape())).toBe(true)
                expect(hooks.typeOf(null)).toBe("null")
                expect(hooks.typeOf(true)).toBe("bool")
                expect(hooks.typeOf(1)).toBe("int")
                expect(hooks.typeOf(1.5)).toBe("float")
                expect(hooks.typeOf("hi")).toBe("string")
                expect(hooks.typeOf(PhpValue.PhpArray())).toBe("array")
                expect(hooks.typeOf(TestCompiledShape())).toBe("TestCompiledShape")

                expect(hooks.cast(1, DynamoType.Void)).toBe(Unit)
                expect(hooks.cast(1, DynamoType.Bool)).toBe(true)
                expect(hooks.cast("7", DynamoType.I32)).toBe(7)
                expect(hooks.cast("8", DynamoType.I64)).toBe(8L)
                expect(hooks.cast("2.5", DynamoType.F64)).toBe(2.5)
                expect(hooks.cast(9, DynamoType.Str)).toBe("9")
                expect(hooks.cast("x", DynamoType.ArrayOf(DynamoType.Dynamic)) is PhpValue.PhpArray).toBe(true)
                expect(hooks.cast(null, DynamoType.Nullable(DynamoType.I64))).toBeNull()
                expect(hooks.cast(3L, DynamoType.Nullable(DynamoType.I64))).toBe(3L)

                // Index ops, static ops, cells, env, callDynamic, construct, newObject
                val arr = PhpValue.PhpArray()
                hooks.setIndex(arr, null, "first")
                hooks.setIndex(arr, "k", "second")
                expect(hooks.getIndex(arr, "k").toString()).toBe("second")
                expect(hooks.getIndex("abc", 1)).toEqual(PhpValue.PhpString.fromString("b"))
                expect(hooks.getIndex("abc", 99)).toBe(PhpValue.PhpString.EMPTY)
                expect(hooks.deleteIndex(arr, "k")).toBe(true)
                expect(hooks.deleteIndex(42L, 0)).toBe(false)

                val boxMeta = PhpClassMeta(
                    name = "StaticBox",
                    ownConstants = mapOf("VER" to com.nexustools.kphp.runtime.PhpConstantMeta("VER", PhpValue.PhpInt(9L))),
                    ownProperties = mapOf("count" to PhpPropertyMeta("count", PhpVisibility.PUBLIC, isStatic = true, defaultValue = PhpValue.PhpInt(1L))),
                    ownMethods = mapOf(
                        "ping" to PhpMethodMeta("ping", PhpVisibility.PUBLIC, invoker = { _, _, _ -> PhpValue.PhpString.fromString("pong") })
                    )
                )
                ctx.classes[boxMeta.registryName] = boxMeta
                expect(hooks.getStatic("StaticBox::VER")).toEqual(PhpValue.PhpInt(9L))
                expect(hooks.getStatic("StaticBox::class").toString()).toBe("StaticBox")
                hooks.setStatic("StaticBox::\$count", 55L)
                expect(hooks.getStatic("StaticBox::\$count")).toEqual(PhpValue.PhpInt(55L))
                val boxInst = ctx.createObject("StaticBox", emptyList())
                expect(hooks.callMethod(boxInst, "ping", emptyArray()).toString()).toBe("pong")
                var undefFnThrown = false
                try {
                    hooks.callDirect("missing_global_fn", emptyArray())
                } catch (_: PhpFatalError) {
                    undefFnThrown = true
                }
                expect(undefFnThrown).toBe(true)
            }
            engine.close()
        }

        it("exercises callDirect/callMethod/callDynamic/construct/newObject/throwables/KphpIntrinsicOp/KphpExceptionBases") {
            val engine = PhpEngine()
            engine.createContext().use { ctx ->
                val hooks = KphpDynamoRuntimeHooks(ctx)

                // Exception bases
                val exBase = KphpPhpExceptionBase().apply { phpMessageOverride = "ex-msg"; phpCodeOverride = 11L }
                expect(exBase.message).toBe("ex-msg")
                expect(exBase.phpClassName).toBe("Exception")
                val rtBase = KphpRuntimeExceptionBase().apply { phpMessageOverride = PhpValue.PhpString.fromString("rt-msg"); phpCodeOverride = 22L }
                expect(rtBase.message).toBe("rt-msg")
                expect(rtBase.phpClassName).toBe("RuntimeException")
                val lgBase = KphpLogicExceptionBase().apply { phpMessageOverride = PhpValue.PhpInt(33L); phpCodeOverride = 33L }
                expect(lgBase.message).toBe("33")
                expect(lgBase.phpClassName).toBe("LogicException")
                val errBase = KphpPhpErrorBase().apply { phpMessageOverride = 44; phpCodeOverride = 44L }
                expect(errBase.message).toBe("44")
                expect(errBase.phpClassName).toBe("Error")

                // callMethod on PhpThrowable
                expect(hooks.callMethod(exBase, "getMessage", emptyArray()).toString()).toBe("ex-msg")
                expect(hooks.callMethod(exBase, "getCode", emptyArray())).toEqual(PhpValue.PhpInt(11L))
                expect(hooks.callMethod(rtBase, "getCode", emptyArray())).toEqual(PhpValue.PhpInt(22L))
                expect(hooks.callMethod(lgBase, "getCode", emptyArray())).toEqual(PhpValue.PhpInt(33L))
                expect(hooks.callMethod(errBase, "getCode", emptyArray())).toEqual(PhpValue.PhpInt(44L))
                expect(hooks.callMethod(exBase, "getFile", emptyArray()) is PhpValue.PhpString).toBe(true)
                expect(hooks.callMethod(exBase, "getLine", emptyArray()) is PhpValue.PhpInt).toBe(true)
                expect(hooks.callMethod(exBase, "__toString", emptyArray()).toString()).toContain("Exception: ex-msg")

                // wrapException, toThrowable, matchesExceptionType, instanceOf on PhpThrowable
                val wrapped = hooks.wrapException(RuntimeException("host-boom")) as PhpValue.PhpObject
                expect(wrapped.readPropertyRaw("message")!!.toPhpString(ctx)).toBe("host-boom")
                expect(hooks.matchesExceptionType(exBase, "Exception")).toBe(true)
                expect(hooks.matchesExceptionType(PhpExitSignal(PhpValue.PhpInt(0L)), "Exception")).toBe(false)
                expect(hooks.instanceOf(exBase, null, "Exception")).toBe(true)
                expect(hooks.toThrowable(wrapped) is DynamoException).toBe(true)

                // callDynamic lambda & method, construct, newObject, loadCell/loadEnv/defineEnv/awaitValue
                val lambda: (Array<Any?>) -> Any? = { args -> "lam:${args[0]}" }
                expect(hooks.callDynamic(lambda, null, arrayOf("ok"))).toBe("lam:ok")
                val obj = hooks.newObject(null) as PhpValue.PhpObject
                expect(obj.classMeta.name).toBe("stdClass")
                val obj2 = hooks.construct(obj, emptyArray()) as PhpValue.PhpObject
                expect(obj2.classMeta.name).toBe("stdClass")
                expect(hooks.loadCell(null)).toBe(PhpValue.PhpNull)
                expect(hooks.loadCell(123L)).toEqual(PhpValue.PhpInt(123L))
                hooks.defineEnv("MY_ENV_CONST", "val")
                expect(hooks.getStatic("MY_ENV_CONST").toString()).toBe("val")
                expect(hooks.loadEnv("this")).toBe(PhpValue.PhpNull)
                expect(hooks.awaitValue(5L)).toEqual(PhpValue.PhpInt(5L))

                // KphpIntrinsicOp direct dispatch & helpers
                expect(KphpIntrinsicOp.fromCode(-1)).toBeNull()
                expect(KphpIntrinsicOp.rawString(PhpVariableCell(PhpValue.PhpInt(9L)), ctx)).toBe("9")
                expect(KphpIntrinsicOp.rawBool(PhpVariableCell(PhpValue.PhpBool.TRUE))).toBe(true)
                expect(KphpIntrinsicOp.rawBool(1)).toBe(true)
                expect(KphpIntrinsicOp.rawBool(null)).toBe(false)
                expect(KphpIntrinsicOp.rawBool("x")).toBe(true)
                expect(KphpIntrinsicOp.rawInt(true)).toBe(1L)
                expect(KphpIntrinsicOp.rawInt(PhpValue.PhpInt(4L))).toBe(4L)
                expect(KphpIntrinsicOp.rawInt(PhpVariableCell(PhpValue.PhpInt(6L)))).toBe(6L)
                expect(KphpIntrinsicOp.rawInt("bad")).toBe(0L)

                expect(hooks.callDirect(KphpIntrinsicOp.CALL_INTRINSIC_OP.symbol, arrayOf(KphpIntrinsicOp.PRINT.code, "printed!"))).toEqual(PhpValue.PhpInt(1L))
                expect(ctx.outputText).toBe("printed!")

                val castArr = hooks.callDirect(KphpIntrinsicOp.CAST.symbol, arrayOf("array", obj)) as PhpValue.PhpArray
                expect(castArr.isEmpty()).toBe(true)
                val castObj = hooks.callDirect(KphpIntrinsicOp.CAST.symbol, arrayOf("object", "scalar-x")) as PhpValue.PhpObject
                expect(castObj.readPropertyRaw("scalar")!!.toPhpString(ctx)).toBe("scalar-x")
                expect(hooks.callDirect(KphpIntrinsicOp.CAST.symbol, arrayOf("unset", 1L))).toBe(PhpValue.PhpNull)
                expect(hooks.callDirect(KphpIntrinsicOp.VARIADIC_PACK.symbol, arrayOf(null)) is PhpValue.PhpArray).toBe(true)
                expect(hooks.callDirect(KphpIntrinsicOp.VARIADIC_PACK.symbol, arrayOf(7L)) is PhpValue.PhpArray).toBe(true)
                expect(hooks.callDirect(KphpIntrinsicOp.ENSURE_ARRAY.symbol, arrayOf(false)) is PhpValue.PhpArray).toBe(true)
                expect(hooks.callDirect(KphpIntrinsicOp.ENSURE_ARRAY.symbol, arrayOf("")) is PhpValue.PhpArray).toBe(true)
                expect(hooks.callDirect(KphpIntrinsicOp.RESOLVE_FILE.symbol, arrayOf("demo.php")) is PhpValue.PhpString).toBe(true)

                // Unknown intrinsic throws
                var badOp = false
                try {
                    hooks.callDirect(KphpIntrinsicOp.CODE_SYMBOL, arrayOf(99999))
                } catch (_: UnsupportedOperationException) {
                    badOp = true
                }
                expect(badOp).toBe(true)
            }
            engine.close()
        }
    }

    describe("PhpToDynamoIrLowerer comprehensive PHP 8.5 feature lowering & deopt/generator unwind") {
        it("compiles and runs enums, interfaces, abstract/final/readonly classes, property hooks, traits, anonymous classes, match, nullsafe, named/spread args, generators, goto, and operators") {
            val php = """
                <?php
                declare(strict_types=1);
                namespace Demo\Sub;

                #[Attribute]
                class TagAttr {
                    public function __construct(public string ${'$'}tag) {}
                }

                interface Printable {
                    public const KIND = 'print';
                    public function show(): string;
                }

                interface ExtraPrintable extends Printable {}

                enum Suit: string implements ExtraPrintable {
                    case Hearts = 'H';
                    case Spades = 'S';
                    public function show(): string {
                        return ${'$'}this->name . ':' . ${'$'}this->value;
                    }
                }

                enum UnitChoice {
                    case Alpha;
                    case Beta;
                }

                trait HelperA {
                    public string ${'$'}traitProp = 'tp';
                    public function shared(): string { return 'A'; }
                    public function onlyA(): string { return __TRAIT__; }
                }

                trait HelperB {
                    public function shared(): string { return 'B'; }
                }

                abstract class BaseBox implements Printable {
                    public const BASE_TAG = 'base';
                    public static int ${'$'}counter = 10;
                    public static function lateName(): string {
                        return static::class;
                    }
                    abstract public function value(): int;
                    public function show(): string { return self::BASE_TAG; }
                }

                final class ConcreteBox extends BaseBox implements ExtraPrintable {
                    use HelperA, HelperB {
                        HelperB::shared insteadof HelperA;
                        HelperA::shared as sharedA;
                    }
                    public int ${'$'}backed = 1;
                    public int ${'$'}doubled {
                        get => ${'$'}this->backed * 2;
                        set(int ${'$'}v) { ${'$'}this->backed = (int)(${'$'}v / 2); }
                    }
                    public function __construct(public readonly int ${'$'}id, int ${'$'}seed = 3) {
                        ${'$'}this->backed = ${'$'}seed;
                    }
                    public function value(): int { return ${'$'}this->id + ${'$'}this->backed; }
                    public function show(): string {
                        return ${'$'}this->shared() . ${'$'}this->sharedA() . ':' . self::lateName() . ':' . parent::BASE_TAG;
                    }
                    public function sumArgs(int ${'$'}a, int ${'$'}b = 2, int ...${'$'}rest): int {
                        ${'$'}total = ${'$'}a + ${'$'}b;
                        foreach (${'$'}rest as ${'$'}r) { ${'$'}total += ${'$'}r; }
                        return ${'$'}total;
                    }
                }

                class Bag implements \ArrayAccess {
                    private array ${'$'}data = [];
                    public function offsetExists(mixed ${'$'}offset): bool { return isset(${'$'}this->data[${'$'}offset]); }
                    public function offsetGet(mixed ${'$'}offset): mixed { return ${'$'}this->data[${'$'}offset] ?? null; }
                    public function offsetSet(mixed ${'$'}offset, mixed ${'$'}value): void {
                        if (${'$'}offset === null) { ${'$'}this->data[] = ${'$'}value; }
                        else { ${'$'}this->data[${'$'}offset] = ${'$'}value; }
                    }
                    public function offsetUnset(mixed ${'$'}offset): void { unset(${'$'}this->data[${'$'}offset]); }
                }

                function denseSwitch(int ${'$'}k): string {
                    switch (${'$'}k) {
                        case 1: return 'one';
                        case 2: return 'two';
                        case 3: return 'three';
                        default: return 'other';
                    }
                }

                function multiBreak(): int {
                    ${'$'}out = 0;
                    for (${'$'}i = 0; ${'$'}i < 3; ${'$'}i++) {
                        for (${'$'}j = 0; ${'$'}j < 3; ${'$'}j++) {
                            if (${'$'}i === 1 && ${'$'}j === 1) {
                                ${'$'}out = 42;
                                break 2;
                            }
                        }
                    }
                    return ${'$'}out;
                }

                function opsAndGoto(int ${'$'}x, float ${'$'}y): string {
                    ${'$'}a = 10;
                    ${'$'}a += 5; ${'$'}a -= 2; ${'$'}a *= 2; ${'$'}a /= 2; ${'$'}a %= 10; ${'$'}a **= 2;
                    ${'$'}a &= 15; ${'$'}a |= 2; ${'$'}a ^= 1; ${'$'}a <<= 1; ${'$'}a >>= 1;
                    ${'$'}s = 'hi'; ${'$'}s .= '!';
                    ${'$'}c = null; ${'$'}c ??= 'def';
                    ${'$'}cmp = (1 <=> 2);
                    ${'$'}logic = ((true xor false) && (true and true) || (false or true));
                    ${'$'}f = ${'$'}y + 1.5 - 0.5 * 2.0;
                    ${'$'}u = +${'$'}x + (-1) + (~0);
                    ${'$'}arr = [1, 2];
                    ${'$'}spread = [0, ...${'$'}arr, 3];
                    list(${'$'}p0, , ${'$'}p2) = ${'$'}spread;
                    ${'$'}bag = new Bag();
                    ${'$'}bag['k'] = 99;
                    ${'$'}hasBag = isset(${'$'}bag['k']);
                    unset(${'$'}bag['k']);
                    ${'$'}hasAfter = isset(${'$'}bag['k']);
                    ${'$'}packBytes = pack('CC', 65, 66);
                    ${'$'}dateStr = gmdate('Y', 0);
                    goto skip_mid;
                    ${'$'}s = 'bad';
                    skip_mid:
                    return "${'$'}s|${'$'}c|${'$'}cmp|" . (${'$'}logic ? '1' : '0') . "|${'$'}p0:${'$'}p2|${'$'}hasBag:${'$'}hasAfter|${'$'}packBytes|${'$'}dateStr|${'$'}a|${'$'}u";
                }

                ${'$'}box = new ConcreteBox(id: 5, seed: 4);
                ${'$'}box->doubled = 20;
                ${'$'}anon = new class(3) {
                    public function __construct(public int ${'$'}v) {}
                    public function get(): int { return ${'$'}this->v * 10; }
                };
                ${'$'}addOne = ${'$'}box->sumArgs(...);
                ${'$'}nullBox = null;
                ${'$'}nsCall = ${'$'}nullBox?->value() ?? ${'$'}box?->value();
                ${'$'}emptyCheck = empty(${'$'}missingVar);
                ${'$'}cloned = clone ${'$'}box;
                ${'$'}casted = (int)'12' + (int)((bool)1) + (int)((float)'2.0');
                ${'$'}fc = strlen(...);
                ${'$'}pipeOut = '  hi  ' |> ${'$'}fc;

                echo Suit::Hearts->show(), '|', UnitChoice::Alpha->name, '|',
                     ${'$'}box->shared(), ${'$'}box->sharedA(), '|', ${'$'}box->show(), '|', ${'$'}box->backed, '|',
                     ${'$'}anon->get(), '|', ${'$'}nsCall, '|', denseSwitch(2), '|',
                     multiBreak(), '|', ${'$'}addOne(1, 2, 3), '|', ${'$'}pipeOut, '|',
                     opsAndGoto(2, 1.0), '|', (__LINE__ > 0 ? 'L' : 'X'), '|', __NAMESPACE__;
            """.trimIndent()

            val engine = PhpEngine()
            val compiler = KphpCompiler(engine = engine)
            val result = compiler.compileSource(
                php,
                filePath = "/app/mega.php",
                overrideOptions = KphpCompilerOptions(enableNoopBypass = false)
            )
            try {
                engine.createContext().use { ctx ->
                    result.execute(ctx)
                    val out = ctx.outputText
                    expect(out).toContain("Hearts:H|Alpha|BA|BA:")
                    expect(out).toContain(":base|10|30|15|two|42|6|6|")
                    expect(out).toContain("hi!|def|-1|1|0:2|1:|AB|1970|")
                    expect(out).toContain("|L|Demo\\Sub")
                }
            } finally {
                result.close()
                engine.close()
            }
        }

        it("restores frameDepth and scopeStack on deoptRequired exception unwind and handles generator send/throw/unwind") {
            val php = """
                <?php
                function deoptBoom(): int {
                    ${'$'}dyn = 'x';
                    ${'$'}${'$'}dyn = 42;
                    throw new RuntimeException('deopt-err');
                }

                function interactiveGen(): Generator {
                    try {
                        ${'$'}v = yield 'first' => 10;
                        yield 'second' => (${'$'}v ?? 0) + 1;
                    } catch (RuntimeException ${'$'}e) {
                        yield 'caught' => ${'$'}e->getMessage();
                    }
                    return 'done';
                }

                ${'$'}caughtDeopt = '';
                try {
                    deoptBoom();
                } catch (RuntimeException ${'$'}e) {
                    ${'$'}caughtDeopt = ${'$'}e->getMessage();
                }

                ${'$'}g = interactiveGen();
                ${'$'}k1 = ${'$'}g->key();
                ${'$'}v1 = ${'$'}g->current();
                ${'$'}v2 = ${'$'}g->send(20);
                ${'$'}v3 = ${'$'}g->throw(new RuntimeException('gen-err'));
                ${'$'}g->next();
                ${'$'}ret = ${'$'}g->getReturn();

                echo "${'$'}caughtDeopt|${'$'}k1=${'$'}v1|${'$'}v2|${'$'}v3|${'$'}ret";
            """.trimIndent()

            val engine = PhpEngine()
            val compiler = KphpCompiler(engine = engine)
            val result = compiler.compileSource(php, filePath = "/app/unwind.php")
            try {
                engine.createContext().use { ctx ->
                    result.execute(ctx)
                    expect(ctx.frameDepth).toBe(0)
                    expect(ctx.scopeStack.size).toBe(0)
                    expect(ctx.outputText).toBe("deopt-err|first=10|21|gen-err|done")
                }
            } finally {
                result.close()
                engine.close()
            }
        }

        it("covers PhpScopeUsageAnalyzer for methods, closures, arrow functions, globals, statics, and deopt builtins") {
            val program = PhpParser(
                """
                <?php
                class ScopedCls {
                    public function m(int &${'$'}byRef, int ${'$'}d = 1): void {
                        global ${'$'}${'$'}dynGlobal;
                        static ${'$'}s = 10;
                        extract(['a' => 1]);
                        compact('a');
                        func_get_args();
                        ${'$'}obj->${'$'}prop = 1;
                        ${'$'}obj?->${'$'}prop;
                        self::${'$'}${'$'}sp;
                        self::${'$'}c;
                        throw new Exception('x');
                    }
                }
                ${'$'}cl = function (int &${'$'}p, int ${'$'}d = 2) use (&${'$'}cap, ${'$'}_POST) {
                    return ${'$'}p + ${'$'}cap;
                };
                ${'$'}ar = fn(int &${'$'}p, int ${'$'}d = 3) => ${'$'}p + ${'$'}_GET['k'];
                declare(strict_types=1) {
                    ${'$'}z = 1;
                }
                __halt_compiler();
                """.trimIndent(),
                "/app/scope_all.php"
            ).parse()

            val analyzer = PhpScopeUsageAnalyzer()
            val cls = program.statements[0] as PhpClassDecl
            val method = cls.members[0] as PhpMethodDecl
            val mRep = analyzer.analyzeMethod(method)
            expect(mRep.byRefParameters.contains("byRef")).toBe(true)
            expect(mRep.deoptRequired).toBe(true)
            expect(mRep.usesExtract).toBe(true)
            expect(mRep.usesCompact).toBe(true)
            expect(mRep.usesFuncGetArgs).toBe(true)
            expect(mRep.staticVars.contains("s")).toBe(true)

            val clExpr = (program.statements[1] as PhpExpressionStmt).expression.let {
                (it as com.nexustools.kphp.parser.ast.PhpAssignExpr).value as PhpClosureExpr
            }
            val clRep = analyzer.analyzeClosure(clExpr)
            expect(clRep.byRefParameters.contains("p")).toBe(true)
            expect(clRep.capturedByRef.contains("cap")).toBe(true)

            val arExpr = (program.statements[2] as PhpExpressionStmt).expression.let {
                (it as com.nexustools.kphp.parser.ast.PhpAssignExpr).value as PhpArrowFunctionExpr
            }
            val arRep = analyzer.analyzeArrowFunction(arExpr)
            expect(arRep.byRefParameters.contains("p")).toBe(true)
            expect(arRep.superglobalsUsed.contains("_GET")).toBe(true)

            val stmtRep = analyzer.analyzeStatements(program.statements.drop(3))
            expect(stmtRep.locals.contains("z")).toBe(true)
        }
    }

    describe("Codec, Caches, TypeSpecPool, FormatTemplateParser, StrictCoerceFoldPass, and ExtensionRegistrar") {
        it("round-trips all KphpStandaloneArtifactCodec descriptor variants and throws on unsupported kinds") {
            val regexDesc = DynamoRegexDescriptor(
                pattern = "(?<word>\\w+)",
                flags = "i",
                dialect = DynamoRegexDialect.PCRE,
                delimiter = '#',
                namedGroups = mapOf("word" to 1)
            )
            expect(KphpStandaloneArtifactCodec.decodeRegex(KphpStandaloneArtifactCodec.encodeRegex(regexDesc))).toEqual(regexDesc)

            val strictSetDesc = KphpPrecompiledHashSet.descriptorForStrictValues("s1", listOf(null, true, 7L, 2.5, "abc"))
            expect(KphpStandaloneArtifactCodec.decodeArtifact(KphpStandaloneArtifactCodec.encodeArtifact(strictSetDesc)).kindTag)
                .toBe(KphpArtifactKinds.STRICT_VALUE_SET)

            val keySetDesc = KphpPrecompiledHashSet.descriptorForArrayKeys("k1", listOf(1L, 2L), listOf("a", "b"))
            expect(KphpStandaloneArtifactCodec.decodeArtifact(KphpStandaloneArtifactCodec.encodeArtifact(keySetDesc)).kindTag)
                .toBe(KphpArtifactKinds.ARRAY_KEY_SET)

            val constArrDesc = KphpArtifactKinds.constArrayTemplateDescriptor(
                "ca1",
                listOf(
                    KphpArtifactKinds.ConstArrayEntry(intKey = 10L, value = "ten"),
                    KphpArtifactKinds.ConstArrayEntry(strKey = "nested", value = KphpArtifactKinds.ConstArrayPayload(listOf(KphpArtifactKinds.ConstArrayEntry(value = 1L)))),
                    KphpArtifactKinds.ConstArrayEntry(value = null)
                )
            )
            expect(KphpStandaloneArtifactCodec.decodeArtifact(KphpStandaloneArtifactCodec.encodeArtifact(constArrDesc)).kindTag)
                .toBe(KphpArtifactKinds.CONST_ARRAY_TEMPLATE)

            val fnDesc = KphpStructuredClassDesc.FunctionMetaDesc(
                phpName = "f",
                registryName = "f",
                compiledFnId = "fn_f",
                params = listOf(
                    KphpStructuredClassDesc.ParamDesc("x", 0, byRef = true, isVariadic = false, hasDefault = true, defaultLiteral = 1L, typeSpec = KphpParsedTypeSpec.parse("int"), defaultInitFnId = "def_x")
                ),
                declFile = "a.php",
                declLine = 3
            ).toArtifactDescriptor()
            expect(KphpStandaloneArtifactCodec.decodeArtifact(KphpStandaloneArtifactCodec.encodeArtifact(fnDesc))).toEqual(fnDesc)

            val ifaceDesc = KphpStructuredClassDesc.InterfaceMetaDesc(
                name = "Iface",
                parentInterfaces = listOf("BaseIface"),
                constants = listOf(KphpStructuredClassDesc.ConstDesc("C", "v", PhpVisibility.PUBLIC, isFinal = true))
            ).toArtifactDescriptor()
            expect(KphpStandaloneArtifactCodec.decodeArtifact(KphpStandaloneArtifactCodec.encodeArtifact(ifaceDesc))).toEqual(ifaceDesc)

            val traitDesc = KphpStructuredClassDesc.TraitMetaDesc(
                name = "Tr",
                usedTraits = listOf("OtherTr"),
                properties = listOf(KphpStructuredClassDesc.PropertyDesc("p", PhpVisibility.PROTECTED, isStatic = true, isReadOnly = true, defaultLiteral = 2.5, getHookFnId = "g", setHookFnId = "s")),
                methods = listOf(KphpStructuredClassDesc.MethodDesc("m", "m", "fn_m", PhpVisibility.PRIVATE, isStatic = false, isAbstract = false, isFinal = true)),
                constants = listOf(KphpStructuredClassDesc.ConstDesc("K", true)),
                adaptations = listOf(
                    KphpStructuredClassDesc.TraitAdaptDesc.InsteadOf("Tr", "m", listOf("Other")),
                    KphpStructuredClassDesc.TraitAdaptDesc.Alias("Tr", "m", "m2", PhpVisibility.PUBLIC),
                    KphpStructuredClassDesc.TraitAdaptDesc.Alias(null, "m", null, null)
                )
            ).toArtifactDescriptor()
            expect(KphpStandaloneArtifactCodec.decodeArtifact(KphpStandaloneArtifactCodec.encodeArtifact(traitDesc))).toEqual(traitDesc)

            val enumDesc = KphpStructuredClassDesc.EnumMetaDesc(
                name = "En",
                backingType = "string",
                interfaces = listOf("Iface"),
                traits = listOf("Tr"),
                cases = listOf(KphpStructuredClassDesc.EnumCaseDesc("A", "a")),
                methods = emptyList(),
                constants = emptyList(),
                adaptations = emptyList(),
                attributes = listOf(KphpStructuredClassDesc.AttributeDesc("Attr", listOf("arg1")))
            ).toArtifactDescriptor()
            expect(KphpStandaloneArtifactCodec.decodeArtifact(KphpStandaloneArtifactCodec.encodeArtifact(enumDesc))).toEqual(enumDesc)

            val preStr = KphpArtifactKinds.precompiledStringDescriptor("hello")
            expect(KphpStandaloneArtifactCodec.decodeArtifact(KphpStandaloneArtifactCodec.encodeArtifact(preStr)).key).toBe("hello")

            val typeSpecDesc = KphpTypeSpecPool().toArtifactDescriptor("?int")
            expect(KphpStandaloneArtifactCodec.decodeArtifact(KphpStandaloneArtifactCodec.encodeArtifact(typeSpecDesc)).key).toBe("?int")

            var unsupported = false
            try {
                KphpStandaloneArtifactCodec.encodeArtifact(DynamoPrecompiledArtifactDescriptor("unknown.kind", "k"))
            } catch (_: UnsupportedOperationException) {
                unsupported = true
            }
            expect(unsupported).toBe(true)
        }

        it("covers KphpTypeSpecPool, KphpParsedTypeSpec, KphpFormatTemplateParser, KphpStrictCoerceFoldPass, and KphpEngineExtensionRegistrar") {
            val engine = PhpEngine()
            val registrar = KphpEngineExtensionRegistrar(engine)
            var shutdownCalled = false
            registrar.registerProvider(object : KphpExtensionProvider {
                override val descriptor = KphpExtensionDescriptor("cov_ext", "1.0.0")
                override fun register(registrar: KphpExtensionRegistrar) {
                    registrar.registerConstantNull("COV_NULL")
                    registrar.registerConstantBool("COV_BOOL", true)
                    registrar.registerConstantInt("COV_INT", 42L)
                    registrar.registerConstantFloat("COV_FLOAT", 3.5)
                    registrar.registerConstantString("COV_STR", "hello")
                    registrar.registerConstantBytes("COV_BYTES", byteArrayOf(1, 2))
                    registrar.registerFunctionWithEffects(
                        "cov_fn",
                        KphpAbiFunctionEffectFlags.PURE or KphpAbiFunctionEffectFlags.NO_THROW
                    ) { callCtx, args ->
                        callCtx.log(1, "cov_log")
                        callCtx.setLastError("cov_err")
                        expect(callCtx.lastError).toBe("cov_err")
                        KphpAbiValue.Str("got:" + args.firstOrNull()?.asString().orEmpty())
                    }
                    registrar.registerOptimizationDescriptor("cov.kind", "k", byteArrayOf(9))
                    registrar.registerIniDefault("cov.setting", "on")
                    registrar.registerShutdownHook { shutdownCalled = true }
                }
            })
            expect(registrar.iniDefaults["cov.setting"]).toBe("on")
            expect(registrar.optimizationDescriptors.size).toBe(1)
            expect(KphpEngineExtensionRegistrar.fromAbiValue(KphpAbiValue.Null)).toBe(PhpValue.PhpNull)
            expect(KphpEngineExtensionRegistrar.fromAbiValue(KphpAbiValue.Bool(true))).toBe(PhpValue.PhpBool.TRUE)
            expect(KphpEngineExtensionRegistrar.fromAbiValue(KphpAbiValue.IntVal(5L))).toEqual(PhpValue.PhpInt(5L))
            expect(KphpEngineExtensionRegistrar.fromAbiValue(KphpAbiValue.FloatVal(2.0))).toEqual(PhpValue.PhpFloat(2.0))
            expect(KphpEngineExtensionRegistrar.fromAbiValue(KphpAbiValue.Bytes(byteArrayOf(65))) is PhpValue.PhpString).toBe(true)

            engine.createContext().use { ctx ->
                expect(ctx.callFunction("cov_fn", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("ok")))).toPhpString(ctx)).toBe("got:ok")
                expect(registrar.lastError).toBe("cov_err")

                val pool = KphpTypeSpecPool()
                expect(pool.coerce(pool.intern("mixed"), PhpValue.PhpNull, "p", ctx, strictTypes = true)).toBe(PhpValue.PhpNull)
                expect(pool.coerce(pool.intern("?int"), PhpValue.PhpNull, "p", ctx, strictTypes = true)).toBe(PhpValue.PhpNull)
                expect(pool.coerce(pool.intern("float"), PhpValue.PhpInt(3L), "p", ctx, strictTypes = true)).toEqual(PhpValue.PhpInt(3L))
                expect(pool.coerce(pool.intern("true"), PhpValue.PhpBool.TRUE, "p", ctx, strictTypes = true)).toBe(PhpValue.PhpBool.TRUE)
                expect(pool.coerce(pool.intern("false"), PhpValue.PhpBool.FALSE, "p", ctx, strictTypes = true)).toBe(PhpValue.PhpBool.FALSE)
                expect(pool.coerce(pool.intern("callable"), PhpValue.PhpString.fromString("strlen"), "p", ctx, strictTypes = true) is PhpValue.PhpString).toBe(true)
                expect(pool.coerce(pool.intern("iterable"), PhpValue.PhpArray(), "p", ctx, strictTypes = true) is PhpValue.PhpArray).toBe(true)
                expect(pool.coerce(pool.intern("int"), PhpValue.PhpString.fromString("17"), "p", ctx, strictTypes = false)).toEqual(PhpValue.PhpInt(17L))
                expect(pool.coerce(pool.intern("float"), PhpValue.PhpString.fromString("2.5"), "p", ctx, strictTypes = false)).toEqual(PhpValue.PhpFloat(2.5))
                expect(pool.coerce(pool.intern("bool"), PhpValue.PhpInt(1L), "p", ctx, strictTypes = false)).toBe(PhpValue.PhpBool.TRUE)
                expect(pool.coerce(pool.intern("string"), PhpValue.PhpInt(9L), "p", ctx, strictTypes = false)).toEqual(PhpValue.PhpString.fromString("9"))

                var typeErr = false
                try {
                    pool.coerce(pool.intern("never"), PhpValue.PhpInt(1L), "p", ctx, strictTypes = true)
                } catch (_: PhpTypeError) {
                    typeErr = true
                }
                expect(typeErr).toBe(true)

                // KphpFormatTemplateParser sprintf positional + sequential variants
                val posFmt = KphpFormatTemplateParser.compileDescriptor(
                    KphpFormatTemplateParser.buildDescriptor(
                        DynamoFormatTemplateKind.SPRINTF,
                        "%%|%2\$+05d|%1\$-4s"
                    )
                )
                val posFormatted = KphpFormatTemplateParser.evalSprintf(
                    posFmt,
                    listOf(
                        PhpValue.PhpString.fromString("ab"),
                        PhpValue.PhpInt(7L)
                    ),
                    ctx
                )
                expect(posFormatted).toBe("%|+0007|ab  ")

                val fmt = KphpFormatTemplateParser.compileDescriptor(
                    KphpFormatTemplateParser.buildDescriptor(
                        DynamoFormatTemplateKind.SPRINTF,
                        "%.2s|%u|%x|%X|%o|%b|%c|%+.2f|%.0f"
                    )
                )
                val formatted = KphpFormatTemplateParser.evalSprintf(
                    fmt,
                    listOf(
                        PhpValue.PhpString.fromString("hello"),
                        PhpValue.PhpInt(255L),
                        PhpValue.PhpInt(255L),
                        PhpValue.PhpInt(255L),
                        PhpValue.PhpInt(8L),
                        PhpValue.PhpInt(5L),
                        PhpValue.PhpInt(65L),
                        PhpValue.PhpFloat(1.25),
                        PhpValue.PhpFloat(-2.6)
                    ),
                    ctx
                )
                expect(formatted).toBe("he|255|ff|FF|10|101|A|+1.25|-3")
            }

            registrar.shutdownAll()
            expect(shutdownCalled).toBe(true)

            // KphpStrictCoerceFoldPass directly over MOVE + enums + classes + namespaces
            val fnId = "fold_test_fn"
            val specDesc = KphpTypeSpecPool().toArtifactDescriptor("int")
            val b = DynamoIrBuilder(id = fnId, name = fnId, params = emptyList(), returnType = DynamoType.Dynamic)
            b.createBlock("entry")
            val rOp = b.allocReg(DynamoType.I64).also { b.constI64(it, KphpIntrinsicOp.STRICT_COERCE.code.toLong()) }
            val rSpec = b.allocReg(DynamoType.Dynamic).also { b.loadPrecompiledObject(it, specDesc) }
            val rSpecMv = b.allocReg(DynamoType.Dynamic).also { b.move(it, rSpec) }
            val rParam = b.allocReg(DynamoType.Str).also { b.constStr(it, "x") }
            val rVal = b.allocReg(DynamoType.I64).also { b.constI64(it, 123L) }
            val rValMv = b.allocReg(DynamoType.Dynamic).also { b.move(it, rVal) }
            val rOut = b.allocReg(DynamoType.Dynamic)
            b.callDirect(rOut, KphpIntrinsicOp.CODE_SYMBOL, intArrayOf(rOp, rSpecMv, rParam, rValMv))
            b.ret(rOut)
            val fnDecl = b.build()
            val mod = DynamoModule(
                name = "FoldMod",
                packageName = "com.fold",
                topLevelInit = fnDecl,
                classes = listOf(DynamoClassDecl("C", "com.fold", methods = listOf(DynamoMethodDecl(name = "m", function = fnDecl)))),
                enums = listOf(DynamoEnumDecl("E", "com.fold", entries = listOf(DynamoEnumEntryDecl("A")), methods = listOf(DynamoMethodDecl(name = "m", function = fnDecl)))),
                namespaces = listOf(DynamoNamespaceDecl("ns", functions = listOf(fnDecl)))
            )
            val folded = KphpStrictCoerceFoldPass().optimize(
                mod,
                DynamoOptimizationPassContext(mod, DynamoOptimizationLevel.O3, DynamoPureIntrinsicRegistry.DEFAULT)
            )
            expect(folded.topLevelInit!!.blocks[0].instructions.any { it.opcode == DynamoOpcode.MOVE && it.dst == rOut }).toBe(true)
            engine.close()
        }

        it("covers PhpDynamicUnitCache, PhpPerFileIrCache, PhpWholeProgramCache, and PhpCompilationResult.invokeFunction/exception handlers") {
            val tmpDir = KNodeFs.mkdtempSync(KNodePath.join(KNodeOs.tmpdir(), "kphp-comp-cache-"))
            try {
                val incPath = KNodePath.join(tmpDir, "dyn.php")
                KNodeFs.writeTextFileSync(incPath, "<?php\nfunction dyn_v(): int { return 1; }\n")

                val engine = PhpEngine()
                val compiler = KphpCompiler(engine = engine)
                val unitCache = PhpDynamicUnitCache()

                val u1 = unitCache.getOrCompile(incPath, "sig1", null) { p, src ->
                    compiler.compileSource(src, p, overrideOptions = KphpCompilerOptions(enableNoopBypass = false))
                }
                expect(unitCache.size).toBe(1)
                val uHit = unitCache.getOrCompile(incPath, "sig1", null) { p, src ->
                    compiler.compileSource(src, p, overrideOptions = KphpCompilerOptions(enableNoopBypass = false))
                }
                expect(uHit === u1).toBe(true)

                // Custom loader update invalidates & closes old unit
                val memFiles = linkedMapOf(PhpFileLoader.canonicalizePath(incPath) to "<?php\nfunction dyn_v(): int { return 2; }\n")
                val memLoader = PhpFileLoader { p -> memFiles[PhpFileLoader.canonicalizePath(p)] }
                val u2 = unitCache.getOrCompile(incPath, "sig2", memLoader) { p, src ->
                    compiler.compileSource(src, p, overrideOptions = KphpCompilerOptions(enableNoopBypass = false))
                }
                expect(u2 !== u1).toBe(true)
                expect(unitCache.invalidateFiles(listOf(incPath))).toBe(1)
                unitCache.close()

                // PhpWholeProgramCache eviction listener & missing probe invalidation
                val wpFiles = linkedMapOf(
                    "/wp/main.php" to "<?php\n@include __DIR__ . '/opt.php';\necho 'wp';\n"
                )
                val wpLoader = PhpFileLoader { p -> wpFiles[PhpFileLoader.canonicalizePath(p)] }
                val evictedSets = mutableListOf<Collection<String>>()
                compiler.wholeProgramCache.addEvictionListener { evictedSets.add(it) }
                val wpRes = compiler.compileFile("/wp/main.php", fileLoader = wpLoader)
                val cacheKey = "/wp/main.php|pkg=com.nexustools.kphp.generated|mod=PhpScript|noop=true"
                val snap = compiler.wholeProgramCache.getEntrySnapshot(cacheKey)
                expect(snap != null).toBe(true)
                expect(compiler.perFileCache.cachedPaths().contains("/wp/main.php")).toBe(true)

                // Adding previously missing probe invalidates wholeProgramCache on next getIfValid
                wpFiles["/wp/opt.php"] = "<?php\nconst OPT = 1;\n"
                expect(compiler.wholeProgramCache.getIfValid(cacheKey, snap!!.configSignature, wpLoader)).toBeNull()
                expect(compiler.wholeProgramCache.evictions >= 1).toBe(true)
                expect(compiler.wholeProgramCache.invalidateFiles(emptyList())).toBe(0)
                compiler.perFileCache.invalidateFiles(listOf("/wp/main.php"))
                compiler.perFileCache.clear()
                wpRes.close()

                // PhpCompilationResult.invokeFunction + exception handler
                val fnRes = compiler.compileSource(
                    """
                    <?php
                    set_exception_handler(function (${'$'}e) {
                        echo 'handled:' . ${'$'}e->getMessage();
                    });
                    function addTwo(int ${'$'}a, int ${'$'}b): int { return ${'$'}a + ${'$'}b; }
                    throw new RuntimeException('top-ex');
                    """.trimIndent(),
                    filePath = "/app/invoke_fn.php"
                )
                engine.registerFunction(PhpFunction("rt_only") { _, _ -> PhpValue.PhpString.fromString("rt-ok") })
                engine.createContext().use { ctx ->
                    fnRes.execute(ctx)
                    expect(ctx.outputText).toBe("handled:top-ex")
                    expect(fnRes.invokeFunction(ctx, "addTwo", PhpValue.PhpInt(3L), PhpValue.PhpInt(4L))).toEqual(PhpValue.PhpInt(7L))
                    expect(fnRes.invokeFunction(ctx, "rt_only")).toEqual(PhpValue.PhpString.fromString("rt-ok"))

                    var undefThrown = false
                    try {
                        fnRes.invokeFunction(ctx, "no_such_fn")
                    } catch (_: PhpError) {
                        undefThrown = true
                    }
                    expect(undefThrown).toBe(true)
                }
                fnRes.close()
                engine.close()
            } finally {
                KNodeFs.rmSync(tmpDir, KNodeFsRmOptions(recursive = true, force = true))
            }
        }
    }

    describe("KphpDynamoRuntimeHooks legacy descriptors, non-shape compiled hosts, intrinsics, and error paths") {
        it("registers legacy functions, interfaces, traits, classes, enums, hooks, and structured meta refreshers") {
            fun phpArr(vararg items: PhpValue): PhpValue.PhpArray = PhpValue.PhpArray(items.size).apply {
                for (item in items) append(item)
            }

            fun phpStr(s: String): PhpValue.PhpString = PhpValue.PhpString.fromString(s)

            val engine = PhpEngine()
            val helperCompiler = KphpCompiler(
                engine = engine,
                options = KphpCompilerOptions(
                    tier = DynamoExecutionTier.INTERPRETER,
                    enableNoopBypass = false,
                    treeShakeDeadSymbols = false
                )
            )
            val helperRes = helperCompiler.compileSource(
                """
                <?php
                function leg_fn(${'$'}a, &${'$'}b, ...${'$'}rest) {
                    ${'$'}b = ${'$'}a + 1;
                    return count(${'$'}rest);
                }
                function leg_method(${'$'}self, ${'$'}x = 5) {
                    return ${'$'}x * 2;
                }
                function leg_byref_method(${'$'}self, &${'$'}r) {
                    ${'$'}r = 88;
                    return 1;
                }
                function prop_get_hook(${'$'}obj) {
                    return ${'$'}obj->backed + 100;
                }
                function prop_set_hook(${'$'}obj, ${'$'}v) {
                    ${'$'}obj->backed = ${'$'}v;
                }
                function def_init_ok() {
                    return 88;
                }
                function def_init_boom() {
                    throw new RuntimeException('def-boom');
                }
                """.trimIndent(),
                filePath = "/app/legacy_helpers.php"
            )
            val laterRes = helperCompiler.compileSource(
                """
                <?php
                function def_init_later() {
                    return 123;
                }
                """.trimIndent(),
                filePath = "/app/later_helpers.php"
            )

            try {
                engine.createContext().use { ctx ->
                    ctx.fileExecutor = { _, p ->
                        if (p.endsWith("inc1.php")) PhpValue.PhpInt.of(101) else PhpValue.PhpInt.of(202)
                    }
                    val hooks = KphpDynamoRuntimeHooks(ctx)
                    hooks.compiledModule = helperRes.compiledModule

                    // REGISTER_FN + call with by-ref & variadic + missing fnId error
                    hooks.callDirect(
                        KphpIntrinsicOp.REGISTER_FN.symbol,
                        arrayOf("my_leg_fn", "leg_fn", "0,1,0", "a,b,rest", "0,0,1")
                    )
                    val outCell = PhpVariableCell(PhpValue.PhpInt(0L))
                    val legCount = ctx.callFunction(
                        "my_leg_fn",
                        listOf(
                            PhpLiteralCell(PhpValue.PhpInt(10L)),
                            outCell,
                            PhpLiteralCell(PhpValue.PhpInt(1L)),
                            PhpLiteralCell(PhpValue.PhpInt(2L))
                        )
                    )
                    expect(legCount).toEqual(PhpValue.PhpInt(2L))
                    expect(outCell.get()).toEqual(PhpValue.PhpInt(11L))

                    hooks.callDirect(KphpIntrinsicOp.REGISTER_FN.symbol, arrayOf("broken_leg_fn", "no_such_id", "", "", ""))
                    var missingLegFn = false
                    try {
                        ctx.callFunction("broken_leg_fn", emptyList())
                    } catch (_: PhpFatalError) {
                        missingLegFn = true
                    }
                    expect(missingLegFn).toBe(true)

                    // REGISTER_INTERFACE
                    val ifaceConsts = PhpValue.PhpArray().apply { set("CI", PhpValue.PhpInt(7L)) }
                    hooks.callDirect(KphpIntrinsicOp.REGISTER_INTERFACE.symbol, arrayOf("LegBaseIface", "", ifaceConsts))
                    hooks.callDirect(KphpIntrinsicOp.REGISTER_INTERFACE.symbol, arrayOf("LegChildIface", "LegBaseIface", PhpValue.PhpArray()))
                    expect(ctx.interfaces.containsKey("legchildiface")).toBe(true)

                    // REGISTER_TRAIT
                    val traitProps = phpArr(
                        phpArr(phpStr("tp"), phpStr("protected"), PhpValue.PhpBool.FALSE, PhpValue.PhpBool.FALSE, phpStr("tdef"), PhpValue.PhpNull, PhpValue.PhpNull)
                    )
                    val traitMethods = phpArr(
                        phpArr(
                            phpStr("tm"), phpStr("leg_method"), phpStr("public"),
                            PhpValue.PhpBool.FALSE, PhpValue.PhpBool.FALSE, PhpValue.PhpBool.FALSE,
                            phpStr("0"), phpStr("x"), phpStr("?int"), phpStr("1"), phpArr(PhpValue.PhpInt(5L)), phpStr("0")
                        )
                    )
                    val traitConsts = phpArr(phpArr(phpStr("TC"), PhpValue.PhpInt(3L), phpStr("public"), PhpValue.PhpBool.TRUE))
                    val traitAdapts = phpArr(
                        phpArr(phpStr("insteadof"), phpStr("LegTraitA"), phpStr("tm"), phpStr("OtherTrait")),
                        phpArr(phpStr("as"), phpStr("LegTraitA"), phpStr("tm"), phpStr("tmAlias"), phpStr("protected")),
                        phpArr(phpStr("as"), PhpValue.PhpNull, phpStr("tm"), PhpValue.PhpNull, PhpValue.PhpNull)
                    )
                    hooks.callDirect(
                        KphpIntrinsicOp.REGISTER_TRAIT.symbol,
                        arrayOf("LegTraitA", "", traitProps, traitMethods, traitConsts, traitAdapts)
                    )
                    hooks.callDirect(
                        KphpIntrinsicOp.REGISTER_TRAIT.symbol,
                        arrayOf("LegTraitB", "LegTraitA", PhpValue.PhpArray(), PhpValue.PhpArray(), PhpValue.PhpArray(), PhpValue.PhpArray())
                    )
                    expect(ctx.traits.containsKey("legtraitb")).toBe(true)

                    // REGISTER_CLASS with properties (incl. hooks & visibilities), methods (incl. byRef without variadic), constants, adaptations, attributes
                    val clsProps = phpArr(
                        phpArr(phpStr("backed"), phpStr("public"), PhpValue.PhpBool.FALSE, PhpValue.PhpBool.FALSE, PhpValue.PhpInt(5L), PhpValue.PhpNull, PhpValue.PhpNull),
                        phpArr(phpStr("protP"), phpStr("protected"), PhpValue.PhpBool.FALSE, PhpValue.PhpBool.FALSE, phpStr("pv"), PhpValue.PhpNull, PhpValue.PhpNull),
                        phpArr(phpStr("privP"), phpStr("private"), PhpValue.PhpBool.FALSE, PhpValue.PhpBool.FALSE, phpStr("prv"), PhpValue.PhpNull, PhpValue.PhpNull),
                        phpArr(phpStr("hooked"), phpStr("public"), PhpValue.PhpBool.FALSE, PhpValue.PhpBool.FALSE, PhpValue.PhpNull, phpStr("prop_get_hook"), phpStr("prop_set_hook")),
                        phpArr(phpStr("badHook"), phpStr("public"), PhpValue.PhpBool.FALSE, PhpValue.PhpBool.FALSE, PhpValue.PhpNull, phpStr("missing_get_hook"), phpStr("missing_set_hook")),
                        phpArr(phpStr("roStatic"), phpStr("public"), PhpValue.PhpBool.TRUE, PhpValue.PhpBool.TRUE, PhpValue.PhpInt(9L), PhpValue.PhpNull, PhpValue.PhpNull)
                    )
                    val clsMethods = phpArr(
                        phpArr(
                            phpStr("legMethod"), phpStr("leg_method"), phpStr("public"),
                            PhpValue.PhpBool.FALSE, PhpValue.PhpBool.FALSE, PhpValue.PhpBool.TRUE,
                            phpStr("0"), phpStr("x"), phpStr("int|null"), phpStr("1"), phpArr(PhpValue.PhpInt(5L)), phpStr("0")
                        ),
                        phpArr(
                            phpStr("legByRef"), phpStr("leg_byref_method"), phpStr("public"),
                            PhpValue.PhpBool.FALSE, PhpValue.PhpBool.FALSE, PhpValue.PhpBool.FALSE,
                            phpStr("1"), phpStr("r"), phpStr("mixed"), phpStr("0"), PhpValue.PhpNull, phpStr("0")
                        ),
                        phpArr(
                            phpStr("missingM"), phpStr("no_such_method_id"), phpStr("public"),
                            PhpValue.PhpBool.FALSE, PhpValue.PhpBool.FALSE, PhpValue.PhpBool.FALSE,
                            phpStr(""), phpStr(""), phpStr(""), phpStr(""), PhpValue.PhpNull, phpStr("")
                        )
                    )
                    val clsConsts = phpArr(phpArr(phpStr("K_CLS"), phpStr("cv"), phpStr("protected"), PhpValue.PhpBool.FALSE))
                    val clsAttrs = phpArr(phpArr(phpStr("LegAttr"), phpArr(phpStr("a1"))))
                    hooks.callDirect(
                        KphpIntrinsicOp.REGISTER_CLASS.symbol,
                        arrayOf("LegClass", PhpValue.PhpNull, "LegChildIface", "LegTraitA", 0L, clsProps, clsMethods, clsConsts, PhpValue.PhpArray(), clsAttrs)
                    )
                    hooks.callDirect(
                        KphpIntrinsicOp.REGISTER_CLASS.symbol,
                        arrayOf("LegFlagsClass", "LegClass", "", "", 7L, PhpValue.PhpArray(), PhpValue.PhpArray(), PhpValue.PhpArray(), PhpValue.PhpArray(), PhpValue.PhpArray())
                    )
                    val legFlagsMeta = ctx.tryResolveClass("LegFlagsClass")!!
                    expect(legFlagsMeta.isAbstract).toBe(true)
                    expect(legFlagsMeta.isFinal).toBe(true)
                    expect(legFlagsMeta.isReadOnly).toBe(true)

                    val legObj = ctx.createObject("LegClass", emptyList())
                    ctx.setProperty(legObj, "hooked", PhpValue.PhpInt(25L))
                    expect(ctx.getProperty(legObj, "hooked")).toEqual(PhpValue.PhpInt(125L))
                    expect(ctx.callMethod(legObj, "legMethod", listOf(PhpLiteralCell(PhpValue.PhpInt(6L))))).toEqual(PhpValue.PhpInt(12L))
                    val byRefArg = PhpVariableCell(PhpValue.PhpInt(0L))
                    expect(ctx.callMethod(legObj, "legByRef", listOf(byRefArg))).toEqual(PhpValue.PhpInt(1L))
                    expect(byRefArg.get()).toEqual(PhpValue.PhpInt(88L))

                    // Cast PhpObject with public/protected/private properties to array (name mangling)
                    val arrCast = hooks.callDirect(KphpIntrinsicOp.CAST.symbol, arrayOf("array", legObj)) as PhpValue.PhpArray
                    expect(arrCast.getByPhpKey(phpStr("backed"))).toEqual(PhpValue.PhpInt(25L))
                    expect(arrCast.getByPhpKey(phpStr("\u0000*\u0000protP"))).toEqual(phpStr("pv"))
                    expect(arrCast.getByPhpKey(phpStr("\u0000LegClass\u0000privP"))).toEqual(phpStr("prv"))

                    var missingHookGet = false
                    try {
                        ctx.getProperty(legObj, "badHook")
                    } catch (_: PhpFatalError) {
                        missingHookGet = true
                    }
                    expect(missingHookGet).toBe(true)

                    var missingHookSet = false
                    try {
                        ctx.setProperty(legObj, "badHook", PhpValue.PhpInt(1L))
                    } catch (_: PhpFatalError) {
                        missingHookSet = true
                    }
                    expect(missingHookSet).toBe(true)

                    var missingMethodErr = false
                    try {
                        ctx.callMethod(legObj, "missingM", emptyList())
                    } catch (_: PhpFatalError) {
                        missingMethodErr = true
                    }
                    expect(missingMethodErr).toBe(true)

                    // REGISTER_ENUM
                    val enumCases = phpArr(phpArr(phpStr("Red"), phpStr("R")), phpArr(phpStr("Blue"), phpStr("B")))
                    hooks.callDirect(
                        KphpIntrinsicOp.REGISTER_ENUM.symbol,
                        arrayOf("LegEnum", "string", "LegChildIface", "LegTraitA", enumCases, PhpValue.PhpArray(), clsConsts, PhpValue.PhpArray(), clsAttrs)
                    )
                    expect(ctx.enums.containsKey("legenum")).toBe(true)

                    // Structured meta descriptors: non-desc error, pending refreshers, throwing defaultInitFnId, TraitMetaDesc usedTraits, hook cache hit & missing hook
                    var badMetaErr = false
                    try {
                        hooks.callDirect(KphpIntrinsicOp.REGISTER_META_DESC.symbol, arrayOf("not-a-desc"))
                    } catch (_: PhpFatalError) {
                        badMetaErr = true
                    }
                    expect(badMetaErr).toBe(true)

                    val structTraitDesc = KphpStructuredClassDesc.TraitMetaDesc(
                        name = "StructTrait",
                        usedTraits = listOf("LegTraitA"),
                        properties = emptyList(),
                        methods = emptyList(),
                        constants = emptyList(),
                        adaptations = emptyList()
                    )
                    hooks.callDirect(KphpIntrinsicOp.REGISTER_META_DESC.symbol, arrayOf(structTraitDesc))
                    expect(ctx.traits.containsKey("structtrait")).toBe(true)

                    val pendingClassDesc = KphpStructuredClassDesc.ClassMetaDesc(
                        name = "PendingInitClass",
                        parentName = null,
                        interfaces = emptyList(),
                        traits = emptyList(),
                        isAbstract = false,
                        isFinal = false,
                        isReadOnly = false,
                        properties = listOf(
                            KphpStructuredClassDesc.PropertyDesc("backed", PhpVisibility.PUBLIC, defaultLiteral = 0L),
                            KphpStructuredClassDesc.PropertyDesc("later", PhpVisibility.PUBLIC, defaultInitFnId = "def_init_later"),
                            KphpStructuredClassDesc.PropertyDesc("boom", PhpVisibility.PUBLIC, defaultInitFnId = "def_init_boom"),
                            KphpStructuredClassDesc.PropertyDesc("hooked", PhpVisibility.PUBLIC, getHookFnId = "prop_get_hook", setHookFnId = "prop_set_hook"),
                            KphpStructuredClassDesc.PropertyDesc("badHook", PhpVisibility.PUBLIC, getHookFnId = "no_get", setHookFnId = "no_set")
                        ),
                        methods = emptyList(),
                        constants = emptyList(),
                        adaptations = emptyList(),
                        attributes = emptyList()
                    )
                    hooks.callDirect(KphpIntrinsicOp.REGISTER_META_DESC.symbol, arrayOf(pendingClassDesc))
                    // Now make def_init_later available and trigger flushPendingMetaRefreshers
                    hooks.compiledModule = laterRes.compiledModule
                    val triggerDesc = KphpStructuredClassDesc.InterfaceMetaDesc("FlushTriggerIface", emptyList(), emptyList())
                    hooks.callDirect(KphpIntrinsicOp.REGISTER_META_DESC.symbol, arrayOf(triggerDesc))
                    val pendingMeta = ctx.tryResolveClass("PendingInitClass")!!
                    expect(pendingMeta.properties["later"]?.defaultValue).toEqual(PhpValue.PhpInt(123L))

                    // Restore helperRes so prop_get_hook / prop_set_hook resolve, then call twice to hit cached hook branch
                    hooks.compiledModule = helperRes.compiledModule
                    val pObj = ctx.createObject("PendingInitClass", emptyList())
                    ctx.setProperty(pObj, "hooked", PhpValue.PhpInt(10L))
                    ctx.setProperty(pObj, "hooked", PhpValue.PhpInt(15L))
                    expect(ctx.getProperty(pObj, "hooked")).toEqual(PhpValue.PhpInt(115L))
                    expect(ctx.getProperty(pObj, "hooked")).toEqual(PhpValue.PhpInt(115L))

                    var badStructSet = false
                    try {
                        ctx.setProperty(pObj, "badHook", PhpValue.PhpInt(1L))
                    } catch (_: PhpFatalError) {
                        badStructSet = true
                    }
                    expect(badStructSet).toBe(true)
                }
            } finally {
                helperRes.close()
                laterRes.close()
                engine.close()
            }
        }

        it("covers non-shape compiled objects, instanceOf hierarchy, callDirect/callMethod, magic hosts, and throwables") {
            val engine = PhpEngine()
            val compiler = KphpCompiler(
                engine = engine,
                options = KphpCompilerOptions(
                    tier = DynamoExecutionTier.INTERPRETER,
                    enableNoopBypass = false,
                    treeShakeDeadSymbols = false
                )
            )
            val res = compiler.compileSource(
                """
                <?php
                interface CovParentIface {}
                class CovBase implements CovParentIface {
                    public const BASE_C = 'bc';
                    public function baseM(): int { return 7; }
                }
                class PlainCompiledObj extends CovBase {
                    public function ownM(): int { return 9; }
                }
                class MagicNativeHost {}
                function directCompiledOnly(int ${'$'}a): int { return ${'$'}a + 1; }
                """.trimIndent(),
                filePath = "/app/nonshape_host.php"
            )
            try {
                engine.createContext().use { ctx ->
                    ctx.fileExecutor = { _, p ->
                        if (p.endsWith("inc1.php")) PhpValue.PhpInt.of(101) else PhpValue.PhpInt.of(202)
                    }
                    val hooks = KphpDynamoRuntimeHooks(ctx)
                    hooks.compiledModule = res.compiledModule

                    // Direct compiled function call without ctx.functions registration
                    expect(hooks.callDirect("directCompiledOnly", arrayOf(41L))).toEqual(PhpValue.PhpInt(42L))

                    // List / arbitrary object conversions & typeOf
                    expect(hooks.toPhpValue(listOf(1, 2)) is PhpValue.PhpArray).toBe(true)
                    expect(hooks.typeOf(listOf(1, 2))).toBe("array")

                    // Non-shape compiled object instanceOf + isDeclaredHierarchyMatch BEFORE res.execute(ctx)
                    val plain = PlainCompiledObj()
                    expect(hooks.instanceOf(plain, plain, null)).toBe(true)
                    expect(hooks.instanceOf(plain, null, "CovParentIface")).toBe(true)
                    expect(hooks.instanceOf(plain, null, "CovBase")).toBe(true)
                    expect(hooks.instanceOf(plain, null, "NonExistentClass")).toBe(false)
                    expect(hooks.instanceOf("not-obj", "CovBase", null)).toBe(false)

                    // Dynamic properties & wrapper syncing on non-shape compiled object
                    hooks.setProperty(plain, "dynProp", 11L)
                    val wrappedPlain = hooks.toPhpValue(plain) as PhpValue.PhpObject
                    hooks.setProperty(wrappedPlain, "dynProp2", 22L)
                    expect(hooks.getProperty(plain, "dynProp")).toEqual(PhpValue.PhpInt(11L))
                    expect(hooks.getProperty(wrappedPlain, "dynProp2")).toEqual(PhpValue.PhpInt(22L))

                    // callMethod -> resolveCompiledClassMethod (own + inherited superclass)
                    expect(hooks.callMethod(plain, "ownM", emptyArray())).toEqual(9L)
                    expect(hooks.callMethod(plain, "baseM", emptyArray())).toEqual(7L)

                    // CLASS_CONST_FETCH with non-shape compiled object
                    expect(hooks.callDirect(KphpIntrinsicOp.CLASS_CONST_FETCH.symbol, arrayOf(plain, "class")).toString()).toBe("PlainCompiledObj")

                    // Execute module so classes exist in ctx.classes too
                    res.execute(ctx)
                    expect(hooks.instanceOf(plain, null, "CovBase")).toBe(true)
                    val phpCovObj = hooks.newObject("CovBase") as PhpValue.PhpObject
                    expect(hooks.instanceOf(phpCovObj, phpCovObj, null)).toBe(true)
                    expect(hooks.construct("CovBase", emptyArray()) is PhpValue.PhpObject).toBe(true)
                    expect(hooks.newInstance("com.nexustools.kphp.generated.CovBase", emptyArray()) is PhpValue.PhpObject).toBe(true)
                    expect(hooks.callDynamic("baseM", phpCovObj, emptyArray())).toEqual(PhpValue.PhpInt(7L))
                    expect(hooks.callDirect(KphpIntrinsicOp.CLASS_CONST_FETCH.symbol, arrayOf(phpCovObj, "BASE_C")).toString()).toBe("bc")

                    // Magic __get / __set on non-shape compiled host
                    val magicNativeMeta = PhpClassMeta(
                        name = "MagicNativeHost",
                        ownMethods = mapOf(
                            "__get" to PhpMethodMeta("__get", PhpVisibility.PUBLIC, invoker = { c, _, args ->
                                PhpValue.PhpString.fromString("nat-get:" + args[0].get().toPhpString(c))
                            }),
                            "__set" to PhpMethodMeta("__set", PhpVisibility.PUBLIC, invoker = { _, obj, args ->
                                obj?.writePropertyRaw("lastSet", args[1].get())
                                PhpValue.PhpNull
                            })
                        )
                    )
                    ctx.classes[magicNativeMeta.registryName] = magicNativeMeta
                    val host = MagicNativeHost()
                    expect(hooks.getProperty(host, "ghost").toString()).toBe("nat-get:ghost")
                    hooks.setProperty(host, "ghost", "written")
                    val hostWrapper = hooks.toPhpValue(host) as PhpValue.PhpObject
                    expect(hostWrapper.readPropertyRaw("lastSet")!!.toPhpString(ctx)).toBe("written")

                    // Shape slot reset to null after initial wrap (covers wrapper.hasProperty branch)
                    val shapeMeta = PhpClassMeta(
                        name = "TestCompiledShape",
                        ownProperties = mapOf(
                            "x" to PhpPropertyMeta("x", PhpVisibility.PUBLIC, defaultValue = PhpValue.PhpInt(5L))
                        )
                    )
                    ctx.classes[shapeMeta.registryName] = shapeMeta
                    val shape = TestCompiledShape(x = PhpValue.PhpInt(9L))
                    val w1 = hooks.toPhpValue(shape) as PhpValue.PhpObject
                    expect(w1.readPropertyRaw("x")).toEqual(PhpValue.PhpInt(9L))
                    shape.x = null
                    val w2 = hooks.toPhpValue(shape) as PhpValue.PhpObject
                    expect(w2.readPropertyRaw("x")).toBe(PhpValue.PhpNull)

                    // Throwable branches: raw PhpError, non-Throwable toThrowable, union/unknown matchesExceptionType
                    val rawErr = PhpError("raw-err")
                    expect(hooks.callMethod(rawErr, "getCode", emptyArray())).toEqual(PhpValue.PhpInt(0L))
                    expect(hooks.instanceOf(rawErr, null, "Throwable")).toBe(true)
                    expect(hooks.toThrowable(hooks.newObject(null)) is PhpFatalError).toBe(true)
                    expect(hooks.toThrowable(123) is PhpFatalError).toBe(true)
                    expect(hooks.matchesExceptionType(rawErr, "NoSuchException|AlsoMissing")).toBe(false)
                }
            } finally {
                res.close()
                engine.close()
            }
        }

        it("covers intrinsics, error branches, CALL_NAMED, foreach/unpack variants, and generator errors") {
            val tmpDir = KNodeFs.mkdtempSync(KNodePath.join(KNodeOs.tmpdir(), "kphp-hooks-inc-"))
            val incFile1 = KNodePath.join(tmpDir, "inc1.php")
            val incFile2 = KNodePath.join(tmpDir, "inc2.php")
            KNodeFs.writeTextFileSync(incFile1, "<?php\nreturn 101;\n")
            KNodeFs.writeTextFileSync(incFile2, "<?php\nreturn 202;\n")

            val engine = PhpEngine()
            try {
                engine.registerFunction(PhpFunction("shell_exec") { c, args ->
                    PhpValue.PhpString.fromString("sh:" + (args.firstOrNull()?.get()?.toPhpString(c) ?: ""))
                })
                engine.registerFunction(PhpFunction("named_target") { c, args ->
                    val a = args.getOrNull(0)?.get()?.toPhpString(c) ?: ""
                    val b = args.getOrNull(1)?.get()?.toPhpString(c) ?: ""
                    val d = args.getOrNull(2)?.get()?.toPhpString(c) ?: ""
                    PhpValue.PhpString.fromString("$a|$b|$d")
                })

                engine.createContext().use { ctx ->
                    ctx.fileExecutor = { _, p ->
                        if (p.endsWith("inc1.php")) PhpValue.PhpInt.of(101) else PhpValue.PhpInt.of(202)
                    }
                    val hooks = KphpDynamoRuntimeHooks(ctx)

                    // Artifact edge cases: empty CONST_ARRAY_TEMPLATE & ARRAY_KEY_SET
                    val emptyArrDesc = DynamoPrecompiledArtifactDescriptor(KphpArtifactKinds.CONST_ARRAY_TEMPLATE, "empty_arr")
                    expect((hooks.resolvePrecompiledArtifact(emptyArrDesc) as PhpValue.PhpArray).isEmpty()).toBe(true)
                    val keySetDesc = KphpPrecompiledHashSet.descriptorForArrayKeys("ks", listOf(1L), listOf("a"))
                    val keySetObj = hooks.resolvePrecompiledArtifact(keySetDesc)
                    expect(hooks.callDirect(KphpIntrinsicOp.HASH_SET_CONTAINS.symbol, arrayOf(keySetObj, "a"))).toBe(PhpValue.PhpBool.TRUE)
                    expect(hooks.callDirect(KphpIntrinsicOp.HASH_SET_CONTAINS.symbol, arrayOf("not-a-set", "a"))).toBe(PhpValue.PhpBool.FALSE)

                    // Unsupported opcodes & dynamicUnary / cast / index error branches
                    var binErr = false
                    try { hooks.dynamicBinary(DynamoOpcode.NOP, 1L, 2L) } catch (_: UnsupportedOperationException) { binErr = true }
                    expect(binErr).toBe(true)

                    var cmpErr = false
                    try { hooks.dynamicCompare(DynamoOpcode.NOP, 1L, 2L) } catch (_: UnsupportedOperationException) { cmpErr = true }
                    expect(cmpErr).toBe(true)

                    expect(hooks.dynamicUnary(DynamoOpcode.DYN_NEG, PhpValue.PhpBool.TRUE)).toEqual(PhpValue.PhpInt(-1L))
                    var bitNotErr = false
                    try { hooks.dynamicUnary(DynamoOpcode.DYN_BIT_NOT, PhpValue.PhpArray()) } catch (_: PhpTypeError) { bitNotErr = true }
                    expect(bitNotErr).toBe(true)

                    var unaryErr = false
                    try { hooks.dynamicUnary(DynamoOpcode.NOP, 1L) } catch (_: UnsupportedOperationException) { unaryErr = true }
                    expect(unaryErr).toBe(true)

                    expect(hooks.cast(PhpValue.PhpInt(7L), DynamoType.Dynamic)).toEqual(PhpValue.PhpInt(7L))

                    // ArrayAccess & non-ArrayAccess getIndex/setIndex/deleteIndex + illegal offset
                    val aaIface = PhpInterfaceMeta("ArrayAccess")
                    ctx.interfaces[aaIface.registryName] = aaIface
                    val aaStore = LinkedHashMap<String, PhpValue>()
                    val aaMeta = PhpClassMeta(
                        name = "CovArrayBox",
                        interfaces = listOf(aaIface),
                        ownMethods = mapOf(
                            "offsetexists" to PhpMethodMeta("offsetExists", PhpVisibility.PUBLIC, invoker = { c, _, a ->
                                PhpValue.PhpBool.of(aaStore.containsKey(a[0].get().toPhpString(c)))
                            }),
                            "offsetget" to PhpMethodMeta("offsetGet", PhpVisibility.PUBLIC, invoker = { c, _, a ->
                                aaStore[a[0].get().toPhpString(c)] ?: PhpValue.PhpNull
                            }),
                            "offsetset" to PhpMethodMeta("offsetSet", PhpVisibility.PUBLIC, invoker = { c, _, a ->
                                aaStore[a[0].get().toPhpString(c)] = a[1].get()
                                PhpValue.PhpNull
                            }),
                            "offsetunset" to PhpMethodMeta("offsetUnset", PhpVisibility.PUBLIC, invoker = { c, _, a ->
                                aaStore.remove(a[0].get().toPhpString(c))
                                PhpValue.PhpNull
                            })
                        )
                    )
                    ctx.classes[aaMeta.registryName] = aaMeta
                    val aaObj = ctx.createObject("CovArrayBox", emptyList())
                    hooks.setIndex(aaObj, "k1", 77L)
                    expect(hooks.getIndex(aaObj, "k1")).toEqual(PhpValue.PhpInt(77L))
                    expect(hooks.callDirect(KphpIntrinsicOp.ISSET_IDX.symbol, arrayOf(aaObj, "k1"))).toBe(true)
                    expect(hooks.callDirect(KphpIntrinsicOp.SILENT_GET_IDX.symbol, arrayOf(aaObj, "k1"))).toEqual(PhpValue.PhpInt(77L))
                    expect(hooks.callDirect(KphpIntrinsicOp.SILENT_GET_IDX.symbol, arrayOf(aaObj, "missing"))).toBe(PhpValue.PhpNull)
                    expect(hooks.deleteIndex(aaObj, "k1")).toBe(true)

                    val plainObj = hooks.newObject(null) as PhpValue.PhpObject
                    plainObj.writePropertyRaw("pubA", PhpValue.PhpInt(5L))
                    expect(hooks.getIndex(42L, 0)).toBe(PhpValue.PhpNull)
                    expect(hooks.deleteIndex(plainObj, "x")).toBe(false)
                    expect(hooks.callDirect(KphpIntrinsicOp.ISSET_IDX.symbol, arrayOf(plainObj, "x"))).toBe(false)
                    expect(hooks.callDirect(KphpIntrinsicOp.ISSET_IDX.symbol, arrayOf(42L, 0))).toBe(false)
                    expect(hooks.callDirect(KphpIntrinsicOp.ISSET_IDX.symbol, arrayOf("ab", 1))).toBe(true)
                    expect(hooks.callDirect(KphpIntrinsicOp.ISSET_IDX.symbol, arrayOf("ab", 9))).toBe(false)
                    expect(hooks.callDirect(KphpIntrinsicOp.SILENT_GET_IDX.symbol, arrayOf(plainObj, "x"))).toBe(PhpValue.PhpNull)
                    expect(hooks.callDirect(KphpIntrinsicOp.SILENT_GET_IDX.symbol, arrayOf(42L, 0))).toBe(PhpValue.PhpNull)

                    var nonAaGetErr = false
                    try { hooks.getIndex(plainObj, "x") } catch (_: PhpError) { nonAaGetErr = true }
                    expect(nonAaGetErr).toBe(true)

                    var nonAaSetErr = false
                    try { hooks.setIndex(plainObj, "x", 1L) } catch (_: PhpError) { nonAaSetErr = true }
                    expect(nonAaSetErr).toBe(true)

                    var illegalKeyErr = false
                    try { hooks.setIndex(PhpValue.PhpArray(), PhpValue.PhpArray(), 1L) } catch (_: PhpTypeError) { illegalKeyErr = true }
                    expect(illegalKeyErr).toBe(true)

                    // ECHO_BYTES, PRINT, EXIT(non-numeric string), INCLUDE/REQUIRE/MARK_INCLUDED
                    hooks.callDirect(KphpIntrinsicOp.ECHO_BYTES.symbol, arrayOf("eb1|"))
                    hooks.callDirect(KphpIntrinsicOp.ECHO_BYTES.symbol, arrayOf(PhpValue.PhpString.fromString("eb2|")))
                    hooks.callDirect(KphpIntrinsicOp.ECHO_BYTES.symbol, arrayOf(33L))
                    hooks.callDirect(KphpIntrinsicOp.PRINT.symbol, arrayOf("p1|".encodeToByteArray()))
                    hooks.callDirect(KphpIntrinsicOp.PRINT.symbol, arrayOf(44L))
                    var exitSignal: PhpExitSignal? = null
                    try {
                        hooks.callDirect(KphpIntrinsicOp.EXIT.symbol, arrayOf("bye"))
                    } catch (e: PhpExitSignal) {
                        exitSignal = e
                    }
                    expect(exitSignal != null).toBe(true)
                    expect(ctx.outputText).toBe("eb1|eb2|33p1|44bye")

                    expect(hooks.callDirect(KphpIntrinsicOp.INCLUDE.symbol, arrayOf(incFile1))).toEqual(PhpValue.PhpInt(101L))
                    expect(hooks.callDirect(KphpIntrinsicOp.INCLUDE_ONCE.symbol, arrayOf(incFile1))).toBe(PhpValue.PhpBool.TRUE)
                    expect(hooks.callDirect(KphpIntrinsicOp.REQUIRE.symbol, arrayOf(incFile2))).toEqual(PhpValue.PhpInt(202L))
                    expect(hooks.callDirect(KphpIntrinsicOp.REQUIRE_ONCE.symbol, arrayOf(incFile2))).toBe(PhpValue.PhpBool.TRUE)
                    expect(hooks.callDirect(KphpIntrinsicOp.MARK_INCLUDED.symbol, arrayOf("/app/mark_once.php"))).toBe(true)
                    expect(hooks.callDirect(KphpIntrinsicOp.MARK_INCLUDED.symbol, arrayOf("/app/mark_once.php"))).toBe(false)

                    // CAST variants, ARRAY_BUILD ref & illegal offset, ARRAY_APPEND, ARRAY_ENSURE_KEY, SHARE_VAL, STRICT_COERCE, SET_VAR_REF, IDX_REF, STATIC_PROP_REF
                    expect(hooks.callDirect(KphpIntrinsicOp.CAST.symbol, arrayOf("boolean", 1L))).toBe(PhpValue.PhpBool.TRUE)
                    expect(hooks.callDirect(KphpIntrinsicOp.CAST.symbol, arrayOf("double", "2.5"))).toEqual(PhpValue.PhpFloat(2.5))
                    expect(hooks.callDirect(KphpIntrinsicOp.CAST.symbol, arrayOf("string", 9L))).toEqual(PhpValue.PhpString.fromString("9"))
                    expect(hooks.callDirect(KphpIntrinsicOp.CAST.symbol, arrayOf("unknown", 9L))).toEqual(PhpValue.PhpInt(9L))

                    val refElem = PhpVariableCell(PhpValue.PhpInt(77L))
                    val builtArr = hooks.callDirect(
                        KphpIntrinsicOp.ARRAY_BUILD.symbol,
                        arrayOf(3L, null, refElem, 4L, "rk", refElem)
                    ) as PhpValue.PhpArray
                    expect(builtArr.getByPhpKey(PhpValue.PhpInt(0L))).toEqual(PhpValue.PhpInt(77L))
                    expect(builtArr.getByPhpKey(PhpValue.PhpString.fromString("rk"))).toEqual(PhpValue.PhpInt(77L))

                    var illegalBuild1 = false
                    try { hooks.callDirect(KphpIntrinsicOp.ARRAY_BUILD.symbol, arrayOf(1L, PhpValue.PhpArray(), 1L)) } catch (_: PhpTypeError) { illegalBuild1 = true }
                    expect(illegalBuild1).toBe(true)
                    var illegalBuild4 = false
                    try { hooks.callDirect(KphpIntrinsicOp.ARRAY_BUILD.symbol, arrayOf(4L, PhpValue.PhpArray(), 1L)) } catch (_: PhpTypeError) { illegalBuild4 = true }
                    expect(illegalBuild4).toBe(true)

                    val arrCell = PhpVariableCell(PhpValue.PhpArray())
                    hooks.callDirect(KphpIntrinsicOp.ARRAY_APPEND.symbol, arrayOf(arrCell, "v1"))
                    val rawArr = PhpValue.PhpArray()
                    hooks.callDirect(KphpIntrinsicOp.ARRAY_APPEND.symbol, arrayOf(rawArr, "v2"))
                    expect((arrCell.get() as PhpValue.PhpArray).getByPhpKey(PhpValue.PhpInt(0L)).toString()).toBe("v1")
                    expect(rawArr.getByPhpKey(PhpValue.PhpInt(0L)).toString()).toBe("v2")

                    hooks.callDirect(KphpIntrinsicOp.ARRAY_ENSURE_KEY.symbol, arrayOf(arrCell, null))
                    hooks.callDirect(KphpIntrinsicOp.ARRAY_ENSURE_KEY.symbol, arrayOf(arrCell, "nested"))
                    val scalarCell = PhpVariableCell(PhpValue.PhpNull)
                    hooks.callDirect(KphpIntrinsicOp.ARRAY_ENSURE_KEY.symbol, arrayOf(scalarCell, null))
                    val scalarCell2 = PhpVariableCell(PhpValue.PhpNull)
                    hooks.callDirect(KphpIntrinsicOp.ARRAY_ENSURE_KEY.symbol, arrayOf(scalarCell2, "sub"))
                    expect(hooks.callDirect(KphpIntrinsicOp.ARRAY_ENSURE_KEY.symbol, arrayOf(123L, "x")) is PhpReference).toBe(true)

                    expect(hooks.callDirect(KphpIntrinsicOp.SHARE_VAL.symbol, arrayOf(arrCell)) is PhpValue.PhpArray).toBe(true)
                    expect(hooks.callDirect(KphpIntrinsicOp.SHARE_VAL.symbol, arrayOf(refElem))).toEqual(PhpValue.PhpInt(77L))
                    expect(hooks.callDirect(KphpIntrinsicOp.STRICT_COERCE.symbol, arrayOf("int", "p", "12"))).toEqual(PhpValue.PhpInt(12L))

                    hooks.callDirect(KphpIntrinsicOp.SET_VAR_REF.symbol, arrayOf("refVar", refElem))
                    expect(hooks.callDirect(KphpIntrinsicOp.GET_VAR_VAR.symbol, arrayOf("refVar"))).toEqual(PhpValue.PhpInt(77L))
                    expect(hooks.callDirect(KphpIntrinsicOp.ISSET_VAR_VAR.symbol, arrayOf("refVar"))).toBe(true)
                    hooks.callDirect(KphpIntrinsicOp.UNSET_VAR_VAR.symbol, arrayOf("refVar"))
                    expect(hooks.callDirect(KphpIntrinsicOp.ISSET_VAR_VAR.symbol, arrayOf("refVar"))).toBe(false)

                    val nonArrRef = PhpVariableCell(PhpValue.PhpNull)
                    expect(hooks.callDirect(KphpIntrinsicOp.IDX_REF.symbol, arrayOf(nonArrRef, null)) is PhpReference).toBe(true)
                    expect(hooks.callDirect(KphpIntrinsicOp.IDX_REF.symbol, arrayOf(nonArrRef, "k")) is PhpReference).toBe(true)

                    val statMeta = PhpClassMeta(
                        name = "CovStatMeta",
                        ownProperties = mapOf("s" to PhpPropertyMeta("s", PhpVisibility.PUBLIC, isStatic = true, defaultValue = PhpValue.PhpInt(9L)))
                    )
                    ctx.classes[statMeta.registryName] = statMeta
                    expect(hooks.callDirect(KphpIntrinsicOp.ISSET_STATIC.symbol, arrayOf("CovStatMeta", "s"))).toBe(true)
                    expect((hooks.callDirect(KphpIntrinsicOp.STATIC_PROP_REF.symbol, arrayOf("CovStatMeta", "s")) as PhpReference).get()).toEqual(PhpValue.PhpInt(9L))
                    var missingStaticRef = false
                    try { hooks.callDirect(KphpIntrinsicOp.STATIC_PROP_REF.symbol, arrayOf("CovStatMeta", "missing")) } catch (_: PhpFatalError) { missingStaticRef = true }
                    expect(missingStaticRef).toBe(true)

                    // BIND_PARAM, SCOPE_DEPTH, RESTORE_SCOPE_DEPTH
                    val depthBefore = hooks.callDirect(KphpIntrinsicOp.SCOPE_DEPTH.symbol, emptyArray())
                    ctx.pushScope(functionName = "tmp_scope")
                    ctx.pushLightweightFrame(PhpFrameMetadata("tmp_lw", originalFunctionName = "tmp_lw"), 1, null)
                    hooks.callDirect(KphpIntrinsicOp.BIND_PARAM.symbol, arrayOf("bp", PhpLiteralCell(PhpValue.PhpInt(5L)), false))
                    hooks.callDirect(KphpIntrinsicOp.RESTORE_SCOPE_DEPTH.symbol, arrayOf(depthBefore))
                    expect(ctx.scopeStack.size).toBe(0)
                    expect(ctx.frameDepth).toBe(0)

                    // SILENT_GET_PROP on PhpEnumCase & PhpObject, CONST_FETCH fallback, NULLSAFE_PROP, FIRST_CLASS_CALLABLE(3), BACKTICK, MATCH_ERROR
                    val enumMeta = PhpEnumMeta("CovSilEnum", backingType = "string")
                    val enumCase = PhpValue.PhpEnumCase(enumMeta, "CaseA", PhpValue.PhpString.fromString("valA"))
                    expect(hooks.callDirect(KphpIntrinsicOp.SILENT_GET_PROP.symbol, arrayOf(enumCase, "name")).toString()).toBe("CaseA")
                    expect(hooks.callDirect(KphpIntrinsicOp.SILENT_GET_PROP.symbol, arrayOf(enumCase, "value")).toString()).toBe("valA")
                    expect(hooks.callDirect(KphpIntrinsicOp.SILENT_GET_PROP.symbol, arrayOf(enumCase, "other"))).toBe(PhpValue.PhpNull)
                    expect(hooks.callDirect(KphpIntrinsicOp.SILENT_GET_PROP.symbol, arrayOf(plainObj, "pubA"))).toEqual(PhpValue.PhpInt(5L))
                    expect(hooks.callDirect(KphpIntrinsicOp.SILENT_GET_PROP.symbol, arrayOf(plainObj, "missing"))).toBe(PhpValue.PhpNull)

                    ctx.defineConstant("FALLBACK_C", PhpValue.PhpString.fromString("fb-ok"))
                    expect(hooks.callDirect(KphpIntrinsicOp.CONST_FETCH.symbol, arrayOf("NO_SUCH_C", "FALLBACK_C")).toString()).toBe("fb-ok")
                    expect(hooks.callDirect(KphpIntrinsicOp.NULLSAFE_PROP.symbol, arrayOf(plainObj, "pubA"))).toEqual(PhpValue.PhpInt(5L))
                    expect(hooks.callDirect(KphpIntrinsicOp.BACKTICK.symbol, arrayOf("uname")).toString()).toBe("sh:uname")

                    val fccClosure = hooks.callDirect(
                        KphpIntrinsicOp.FIRST_CLASS_CALLABLE.symbol,
                        arrayOf(3L, PhpValue.PhpString.fromString("strlen"), null)
                    ) as PhpValue.PhpClosure
                    expect(ctx.callCallable(fccClosure, listOf(PhpLiteralCell(PhpValue.PhpString.fromString("abcd"))))).toEqual(PhpValue.PhpInt(4L))

                    // FORMAT_* error paths & FORMAT_PRINTF happy path
                    val tpl = KphpFormatTemplateParser.compileDescriptor(
                        KphpFormatTemplateParser.buildDescriptor(com.nexustools.jitdynamo.ir.DynamoFormatTemplateKind.SPRINTF, "fmt:%d")
                    )
                    expect(hooks.callDirect(KphpIntrinsicOp.FORMAT_PRINTF.symbol, arrayOf(tpl, 42L))).toEqual(PhpValue.PhpInt(6L))
                    for (op in listOf(KphpIntrinsicOp.FORMAT_EVAL, KphpIntrinsicOp.FORMAT_PRINTF, KphpIntrinsicOp.FORMAT_DATE, KphpIntrinsicOp.FORMAT_PACK)) {
                        var fmtErr = false
                        try { hooks.callDirect(op.symbol, arrayOf("bad-tpl")) } catch (_: PhpFatalError) { fmtErr = true }
                        expect(fmtErr).toBe(true)
                    }

                    // CALL_NAMED variants (unpack with string key, unknown param, kind 1/2/3/4)
                    val namedMeta = PhpClassMeta(
                        name = "NamedHost",
                        ownMethods = mapOf(
                            "__construct" to PhpMethodMeta(
                                "__construct",
                                PhpVisibility.PUBLIC,
                                parameters = listOf(PhpParameterMeta("x", 0), PhpParameterMeta("y", 1)),
                                invoker = { _, obj, args ->
                                    obj?.writePropertyRaw("sum", PhpValue.PhpInt(args[0].get().toPhpInt() + args[1].get().toPhpInt()))
                                    PhpValue.PhpNull
                                }
                            ),
                            "join" to PhpMethodMeta(
                                "join",
                                PhpVisibility.PUBLIC,
                                parameters = listOf(PhpParameterMeta("a", 0), PhpParameterMeta("b", 1)),
                                invoker = { c, _, args ->
                                    PhpValue.PhpString.fromString(args[0].get().toPhpString(c) + ":" + args[1].get().toPhpString(c))
                                }
                            ),
                            "st" to PhpMethodMeta(
                                "st",
                                PhpVisibility.PUBLIC,
                                isStatic = true,
                                parameters = listOf(PhpParameterMeta("k", 0)),
                                invoker = { c, _, args -> PhpValue.PhpString.fromString("st:" + args[0].get().toPhpString(c)) }
                            )
                        )
                    )
                    ctx.classes[namedMeta.registryName] = namedMeta
                    val unpackAssoc = PhpValue.PhpArray().apply {
                        append(PhpValue.PhpString.fromString("p0"))
                        set("extra", PhpValue.PhpString.fromString("ex"))
                    }
                    expect(hooks.callDirect(KphpIntrinsicOp.CALL_NAMED.symbol, arrayOf(0L, "named_target", null, "", true, unpackAssoc)).toString()).toBe("p0|ex|")
                    expect(hooks.callDirect(KphpIntrinsicOp.CALL_NAMED.symbol, arrayOf(0L, "named_target", null, "unknown", false, "u")).toString()).toBe("u||")
                    val namedObj = hooks.callDirect(KphpIntrinsicOp.CALL_NAMED.symbol, arrayOf(3L, "NamedHost", null, "y", false, 30L, "x", false, 12L)) as PhpValue.PhpObject
                    expect(namedObj.readPropertyRaw("sum")).toEqual(PhpValue.PhpInt(42L))
                    expect(hooks.callDirect(KphpIntrinsicOp.CALL_NAMED.symbol, arrayOf(1L, namedObj, "join", "b", false, "B", "a", false, "A", "extra_unknown", false, "U")).toString()).toBe("A:B")
                    expect(hooks.callDirect(KphpIntrinsicOp.CALL_NAMED.symbol, arrayOf(2L, "NamedHost", "st", "k", false, "K")).toString()).toBe("st:K")
                    expect(hooks.callDirect(KphpIntrinsicOp.CALL_NAMED.symbol, arrayOf(4L, fccClosure, null, "s", false, "hello"))).toEqual(PhpValue.PhpInt(5L))

                    // Generator error paths & invokeGeneratorMethod rewind/unknown
                    val badGen = hooks.callDirect(KphpIntrinsicOp.MAKE_GENERATOR.symbol, arrayOf("missing_step_fn", PhpValue.PhpArray())) as PhpValue.PhpGenerator
                    var badGenErr = false
                    try { hooks.callMethod(badGen, "rewind", emptyArray()) } catch (_: PhpFatalError) { badGenErr = true }
                    expect(badGenErr).toBe(true)
                    var badGenMethod = false
                    try { hooks.callMethod(badGen, "noSuchMethod", emptyArray()) } catch (_: PhpFatalError) { badGenMethod = true }
                    expect(badGenMethod).toBe(true)

                    // FOREACH_ENTRIES (byRef, Generator, IteratorAggregate, plain object, scalar warning) & unpackIntoArray
                    val arrForRef = PhpValue.PhpArray().apply { append(PhpValue.PhpInt(1L)); append(PhpValue.PhpInt(2L)) }
                    val refEntries = hooks.callDirect(KphpIntrinsicOp.FOREACH_ENTRIES.symbol, arrayOf(arrForRef, true))
                    expect(hooks.callDirect(KphpIntrinsicOp.FOREACH_SIZE.symbol, arrayOf(refEntries))).toEqual(2L)

                    val iterIface = PhpInterfaceMeta("Iterator")
                    val iterAggIface = PhpInterfaceMeta("IteratorAggregate")
                    ctx.interfaces[iterIface.registryName] = iterIface
                    ctx.interfaces[iterAggIface.registryName] = iterAggIface
                    var iterIdx = 0
                    val iterMeta = PhpClassMeta(
                        name = "CovIter",
                        interfaces = listOf(iterIface),
                        ownMethods = mapOf(
                            "rewind" to PhpMethodMeta("rewind", PhpVisibility.PUBLIC, invoker = { _, _, _ -> iterIdx = 0; PhpValue.PhpNull }),
                            "valid" to PhpMethodMeta("valid", PhpVisibility.PUBLIC, invoker = { _, _, _ -> PhpValue.PhpBool.of(iterIdx < 2) }),
                            "key" to PhpMethodMeta("key", PhpVisibility.PUBLIC, invoker = { _, _, _ -> PhpValue.PhpString.fromString("k$iterIdx") }),
                            "current" to PhpMethodMeta("current", PhpVisibility.PUBLIC, invoker = { _, _, _ -> PhpValue.PhpInt((iterIdx + 10).toLong()) }),
                            "next" to PhpMethodMeta("next", PhpVisibility.PUBLIC, invoker = { _, _, _ -> iterIdx++; PhpValue.PhpNull })
                        )
                    )
                    ctx.classes[iterMeta.registryName] = iterMeta
                    val iterAggMeta = PhpClassMeta(
                        name = "CovIterAgg",
                        interfaces = listOf(iterAggIface),
                        ownMethods = mapOf(
                            "getiterator" to PhpMethodMeta("getIterator", PhpVisibility.PUBLIC, invoker = { c, _, _ ->
                                c.createObject("CovIter", emptyList())
                            })
                        )
                    )
                    ctx.classes[iterAggMeta.registryName] = iterAggMeta
                    val iterAggObj = ctx.createObject("CovIterAgg", emptyList())
                    val sampleGen = PhpValue.PhpGenerator(ctx) {
                        yieldValue(PhpValue.PhpInt(55L), PhpValue.PhpString.fromString("gk"))
                    }
                    val scalarFe = hooks.callDirect(KphpIntrinsicOp.FOREACH_ENTRIES.symbol, arrayOf(99L, false))
                    expect(hooks.callDirect(KphpIntrinsicOp.FOREACH_SIZE.symbol, arrayOf(scalarFe))).toEqual(0L)
                    val unpacked = hooks.callDirect(
                        KphpIntrinsicOp.ARRAY_BUILD.symbol,
                        arrayOf(2L, null, sampleGen, 2L, null, iterAggObj, 2L, null, plainObj)
                    ) as PhpValue.PhpArray
                    expect(unpacked.getByPhpKey(PhpValue.PhpString.fromString("k0"))).toEqual(PhpValue.PhpInt(10L))
                    expect(unpacked.getByPhpKey(PhpValue.PhpString.fromString("pubA"))).toEqual(PhpValue.PhpInt(5L))

                    var unpackScalarErr = false
                    try { hooks.callDirect(KphpIntrinsicOp.ARRAY_BUILD.symbol, arrayOf(2L, null, 123L)) } catch (_: PhpTypeError) { unpackScalarErr = true }
                    expect(unpackScalarErr).toBe(true)

                    // MATCH_ERROR without Error class -> PhpFatalError
                    val savedErrorCls = ctx.classes.remove("error")
                    try {
                        var matchFatal = false
                        try { hooks.callDirect(KphpIntrinsicOp.MATCH_ERROR.symbol, arrayOf("x")) } catch (_: PhpFatalError) { matchFatal = true }
                        expect(matchFatal).toBe(true)
                    } finally {
                        if (savedErrorCls != null) ctx.classes["error"] = savedErrorCls
                    }
                }
            } finally {
                engine.close()
                KNodeFs.rmSync(tmpDir, KNodeFsRmOptions(recursive = true, force = true))
            }
        }
    }

    describe("PhpToDynamoIrLowerer linked units, unoptimized typed ops, and remaining PHP 8.5 constructs") {
        it("lowers linked helper units, unoptimized typed I64/F64/switchTable/xor ops, and lowerProgram defaults") {
            val files = mapOf(
                "/app/link_entry.php" to """
                    <?php
                    ${'$'}a = include __DIR__ . '/helper_expr.php';
                    ${'$'}b = require_once __DIR__ . '/helper_once.php';
                    ${'$'}c = require_once __DIR__ . '/helper_once.php';
                    echo "${'$'}a|${'$'}b|" . (${'$'}c ? '1' : '0');
                """.trimIndent(),
                "/app/helper_expr.php" to """
                    <?php
                    ${'$'}x = 10;
                    return ${'$'}x + 5;
                """.trimIndent(),
                "/app/helper_once.php" to """
                    <?php
                    ${'$'}y = 20;
                    return ${'$'}y + 2;
                """.trimIndent()
            )
            val engine = PhpEngine()
            val compiler = KphpCompiler(
                engine = engine,
                options = KphpCompilerOptions(
                    optimizeStage2 = true,
                    enableNoopBypass = false,
                    allowInterpreterFallback = false
                )
            )
            val linkedRes = compiler.compileFile("/app/link_entry.php", fileLoader = PhpFileLoader.inMemory(files))
            try {
                engine.createContext().use { ctx ->
                    linkedRes.execute(ctx)
                    expect(ctx.outputText).toBe("15|22|1")
                }
            } finally {
                linkedRes.close()
            }

            // Unoptimized lowering to hit typed I64/F64 binary ops, switchTable, xor, empty for-cond, and strictTypesDefault
            val unoptCompiler = KphpCompiler(
                engine = engine,
                options = KphpCompilerOptions(
                    optimizeStage1 = false,
                    optimizeStage2 = false,
                    enableNoopBypass = false,
                    strictTypesDefault = true,
                    allowInterpreterFallback = false
                )
            )
            val unoptRes = unoptCompiler.compileSource(
                """
                <?php
                ${'$'}iRes = (10 == 10) && (10 != 20) && (10 < 20) && (10 <= 10) && (20 > 10) && (20 >= 20);
                ${'$'}iBits = (6 & 3) + (4 | 1) + (6 ^ 3) + (1 << 4) + (16 >> 2);
                ${'$'}fRes = (1.5 == 1.5) && (1.5 != 2.5) && (1.5 < 2.5) && (1.5 <= 1.5) && (2.5 > 1.5) && (2.5 >= 2.5);
                ${'$'}fMath = (1.5 + 2.5) + (5.5 - 1.5) + (2.0 * 3.5);
                ${'$'}xRes = (true xor false) ? 1 : 0;
                switch (7 & 3) {
                    case 1: ${'$'}sw = 'a'; break;
                    case 3: ${'$'}sw = 'c'; break;
                    default: ${'$'}sw = 'd'; break;
                }
                ${'$'}cnt = 0;
                for (${'$'}i = 0; ; ${'$'}i++) {
                    if (${'$'}i >= 2) break;
                    ${'$'}cnt++;
                }
                echo (${'$'}iRes ? '1' : '0') . "|${'$'}iBits|" . (${'$'}fRes ? '1' : '0') . "|${'$'}fMath|${'$'}xRes|${'$'}sw|${'$'}cnt";
                """.trimIndent(),
                filePath = "/app/unopt_typed.php"
            )
            try {
                engine.createContext().use { ctx ->
                    unoptRes.execute(ctx)
                    expect(ctx.outputText).toBe("1|32|1|15|1|c|2")
                }
            } finally {
                unoptRes.close()
            }

            // Direct lowerProgram default params
            val rawMod = PhpToDynamoIrLowerer().lowerProgram(PhpParser("<?php\necho 'ok';\n", "/app/raw_default.php").parse())
            expect(rawMod.name).toBe("PhpScript")
            engine.close()
        }

        it("lowers inline HTML, non-hoisted decls, use aliases, labels, globals/statics, deopt, generators, refs, destructuring, fast builtins, and __halt_compiler") {
            val engine = PhpEngine()
            engine.registerFunction(PhpFunction("shell_exec") { c, args ->
                PhpValue.PhpString.fromString("cmd:" + (args.firstOrNull()?.get()?.toPhpString(c) ?: ""))
            })

            val php = """
                <?php
                namespace CovPkg\Sub {
                    function subFn(): string { return 'sub'; }
                }
                namespace CovApp {
                    use CovPkg\Sub as S;

                    interface IA {}
                    interface IB {}
                    class BothI implements IA, IB {}

                    trait InnerT {
                        public const TC = 9;
                        public function innerM(): string { return __TRAIT__; }
                    }
                    trait OuterT {
                        use InnerT;
                    }
                    #[\Attribute]
                    class CovAttr { public function __construct(public string ${'$'}v) {} }

                    #[CovAttr('e')]
                    enum TraitEnum: string {
                        use OuterT;
                        public const EC = 'ec';
                        case Alpha = 'a';
                    }

                    class SimpleBase {
                        public static int ${'$'}sp = 10;
                        public function __construct(public int ${'$'}x = 5) {}
                        public function dynM(int ${'$'}a = 1, int ${'$'}b = 2): int { return ${'$'}this->x + ${'$'}a + ${'$'}b; }
                        public static function stM(int ${'$'}a = 1, int ${'$'}b = 2): int { return ${'$'}a * 10 + ${'$'}b; }
                        public function genItems(int ${'$'}start = 1): Generator {
                            ${'$'}arr = [10, 20];
                            foreach (${'$'}arr as ${'$'}v) {
                                yield ${'$'}this->x + ${'$'}start + ${'$'}v;
                            }
                            return 99;
                        }
                    }

                    class SimpleChild extends SimpleBase {
                        use OuterT;
                        public int ${'$'}pub = 3;
                        public function magicDump(): string {
                            return __FILE__ . '|' . __DIR__ . '|' . __CLASS__ . '|' . __FUNCTION__ . '|' . __METHOD__;
                        }
                    }

                    function takeBoth(IA&IB ${'$'}obj): int { return 1; }
                    function varArgsFn(int ${'$'}a = 4, int ...${'$'}rest): int {
                        ${'$'}sum = ${'$'}a;
                        foreach (${'$'}rest as ${'$'}r) { ${'$'}sum += ${'$'}r; }
                        return ${'$'}sum;
                    }
                    function dynBinFn(${'$'}a, ${'$'}b): string {
                        ${'$'}p = ${'$'}a ** ${'$'}b;
                        ${'$'}ba = ${'$'}a & ${'$'}b;
                        ${'$'}bo = ${'$'}a | ${'$'}b;
                        ${'$'}bx = ${'$'}a ^ ${'$'}b;
                        ${'$'}sl = ${'$'}a << 1;
                        ${'$'}sr = ${'$'}a >> 1;
                        ${'$'}le = (${'$'}a <= ${'$'}b) ? 1 : 0;
                        ${'$'}gt = (${'$'}a > ${'$'}b) ? 1 : 0;
                        ${'$'}ge = (${'$'}a >= ${'$'}b) ? 1 : 0;
                        ${'$'}sp = (${'$'}a <=> ${'$'}b);
                        ${'$'}sc = ${'$'}a . '';
                        return "${'$'}p|${'$'}ba|${'$'}bo|${'$'}bx|${'$'}sl|${'$'}sr|${'$'}le|${'$'}gt|${'$'}ge|${'$'}sp|${'$'}sc";
                    }
                    function cellParamFn(int ${'$'}p): int {
                        ${'$'}r =& ${'$'}p;
                        ${'$'}r = 50;
                        ${'$'}cap = 6;
                        ${'$'}cl = function () use (${'$'}cap): int {
                            ${'$'}rc =& ${'$'}cap;
                            ${'$'}rc = 8;
                            return ${'$'}cap;
                        };
                        ${'$'}tmp = 12;
                        unset(${'$'}tmp);
                        return ${'$'}p + ${'$'}cl() + (${'$'}tmp ?? 0);
                    }
                    function fastBuiltinFn(${'$'}needle, ${'$'}k): string {
                        ${'$'}h1 = in_array(${'$'}needle, [1, 'a', true], true) ? '1' : '0';
                        ${'$'}h2 = array_key_exists(${'$'}k, [0 => 'x', 5 => 'y', 'k' => 'z', 'w']) ? '1' : '0';
                        return "${'$'}h1:${'$'}h2";
                    }

                    ${'$'}dynGlob = 100;
                    function deoptAll(int ${'$'}x, int ${'$'}y = 2): int {
                        static ${'$'}ds = 10;
                        ${'$'}ds++;
                        ${'$'}vn = 'dynGlob';
                        global ${'$'}${'$'}vn;
                        ${'$'}k = 'x';
                        ${'$'}dCl = function (int ${'$'}p) use (&${'$'}ds, ${'$'}k): int {
                            ${'$'}n = 'p';
                            return ${'$'}${'$'}n + ${'$'}ds;
                        };
                        return ${'$'}dCl(${'$'}${'$'}k) + ${'$'}y + ${'$'}dynGlob;
                    }

                    // Conditional non-hoisted declarations (runtime condition keeps them inside block)
                    if (!isset(${'$'}_GET['__never_set'])) {
                        function condFn(): int { return 7; }
                        interface CondIface { public function c(): int; }
                        trait CondTrait { public function tc(): int { return 2; } }
                        class CondCls implements CondIface { use CondTrait; public function c(): int { return 8; } }
                        enum CondEnum { case One; }
                    }
                    if (false) {
                        function condFnDead(): int { return 99; }
                    }

                    static ${'$'}topStatic = 5;
                    ${'$'}topStatic++;
                    ${'$'}fall = 1;
                    fall_lbl:
                    ${'$'}fall += 2;

                    ${'$'}finLog = '';
                    for (${'$'}i = 0; ${'$'}i < 3; ${'$'}i++) {
                        try {
                            if (${'$'}i === 1) { break; }
                            if (${'$'}i === 0) { continue; }
                        } finally {
                            ${'$'}finLog .= ${'$'}i;
                        }
                    }

                    ${'$'}child = new SimpleChild();
                    ${'$'}pName = 'pub';
                    ${'$'}child->${'$'}pName = 44;
                    ${'$'}dynVal = ${'$'}child->${'$'}pName;
                    ${'$'}nsDyn = ${'$'}child?->${'$'}pName;
                    ${'$'}hasDyn = isset(${'$'}child->${'$'}pName, ${'$'}child->pub);
                    ${'$'}sp = 'sp';
                    ${'$'}spName = 'sp';
                    ${'$'}hasStatic = isset(SimpleBase::${'$'}sp, SimpleBase::${'$'}${'$'}spName);
                    SimpleBase::${'$'}sp = 20;
                    SimpleBase::${'$'}${'$'}spName = 21;
                    ${'$'}spRead = SimpleBase::${'$'}sp + SimpleBase::${'$'}${'$'}spName;
                    ${'$'}clsVar = SimpleChild::class;
                    ${'$'}dynInstOf = (${'$'}child instanceof ${'$'}clsVar) ? '1' : '0';
                    ${'$'}cConstName = 'TC';
                    ${'$'}dynConst = ${'$'}clsVar::{${'$'}cConstName};

                    // Dynamic callable, first-class callable, nullsafe dynamic call, named dynamic calls
                    ${'$'}mName = 'dynM';
                    ${'$'}stName = 'stM';
                    ${'$'}fccDyn = (${'$'}child->${'$'}mName(...));
                    ${'$'}dynCallRes = ${'$'}child->${'$'}mName() . '|' . (${'$'}child?->${'$'}mName(2, 3) ?? 0) . '|' .
                        ${'$'}child->${'$'}mName(b: 9, a: 1) . '|' . SimpleBase::${'$'}stName(b: 4, a: 3) . '|' .
                        (new ${'$'}clsVar(x: 8))->x . '|' . ${'$'}fccDyn(1, 1);

                    // Pipe with arrow function + variable-variable + backtick
                    ${'$'}pipeClos = 4 |> (fn(${'$'}v) => ${'$'}v + 3);
                    ${'$'}vvName = 'dynVar';
                    ${'$'}${'$'}vvName = 'vv-ok';
                    ${'$'}vvRead = ${'$'}${'$'}vvName;
                    ${'$'}vvIsset = isset(${'$'}${'$'}vvName) ? '1' : '0';
                    unset(${'$'}${'$'}vvName);
                    ${'$'}bt = `uname`;

                    // By-ref assignments & nested/by-ref destructuring
                    ${'$'}localA = 1;
                    ${'$'}localB =& ${'$'}localA;
                    ${'$'}localB = 9;
                    ${'$'}arrRef = [10, 20];
                    ${'$'}arrRef[] = 30;
                    ${'$'}arrRef[0] =& ${'$'}localA;
                    ${'$'}arrRef[] =& ${'$'}localA;
                    ${'$'}child->pub =& ${'$'}localA;
                    SimpleBase::${'$'}sp =& ${'$'}localA;
                    ${'$'}localA = 15;
                    [[${'$'}d1, ${'$'}d2], ${'$'}d3] = [[1, 2], 3];
                    [&${'$'}r1, ${'$'}r2] = ${'$'}arrRef;
                    ${'$'}r1 = 77;
                    ${'$'}feSum = 0;
                    foreach ([[4, 5]] as [${'$'}f1, ${'$'}f2]) { ${'$'}feSum += ${'$'}f1 + ${'$'}f2; }

                    // Generator with captures & default param + method generator
                    ${'$'}gCap = 5;
                    ${'$'}gFn = function (int ${'$'}p = 2) use (&${'$'}gCap): Generator {
                        ${'$'}gCap += ${'$'}p;
                        yield ${'$'}gCap;
                    };
                    ${'$'}gOut = [];
                    foreach (${'$'}gFn() as ${'$'}gv) { ${'$'}gOut[] = ${'$'}gv; }
                    foreach (${'$'}child->genItems() as ${'$'}mgv) { ${'$'}gOut[] = ${'$'}mgv; }

                    // PhpThrowExpr & unmatched match Error
                    ${'$'}throwMsg = '';
                    try {
                        ${'$'}z = null ?? throw new \RuntimeException('expr-throw');
                    } catch (\RuntimeException ${'$'}e) {
                        ${'$'}throwMsg = ${'$'}e->getMessage();
                    }
                    ${'$'}matchErr = '';
                    try {
                        ${'$'}bad = match (99) { 1 => 'one' };
                    } catch (\Error ${'$'}e) {
                        ${'$'}matchErr = 'match-err';
                    }

                    echo S\subFn(), '|', condFn(), '|', (new CondCls())->c(), '|', TraitEnum::Alpha->value, '|',
                         takeBoth(new BothI()), '|', varArgsFn(), ':', varArgsFn(1, 2, 3), '|',
                         dynBinFn(4, 2), '|', cellParamFn(1), '|', fastBuiltinFn('a', 5), '|',
                         deoptAll(3), '|', ${'$'}topStatic, '|', ${'$'}fall, '|', ${'$'}finLog, '|',
                         ${'$'}dynVal, ':', ${'$'}nsDyn, ':', (${'$'}hasDyn ? '1' : '0'), '|', ${'$'}spRead, '|',
                         ${'$'}dynInstOf, '|', ${'$'}dynConst, '|', ${'$'}dynCallRes, '|', ${'$'}pipeClos, '|',
                         ${'$'}vvRead, ':', ${'$'}vvIsset, '|', ${'$'}bt, '|', ${'$'}arrRef[0], ':', ${'$'}localA, '|',
                         ${'$'}d1, ':', ${'$'}d2, ':', ${'$'}d3, ':', ${'$'}feSum, '|', implode(',', ${'$'}gOut), '|',
                         ${'$'}throwMsg, '|', ${'$'}matchErr, '|', (strlen(${'$'}child->magicDump()) > 0 ? 'M' : 'X');
                }
            """.trimIndent()

            val compiler = KphpCompiler(
                engine = engine,
                options = KphpCompilerOptions(
                    optimizeStage1 = false,
                    optimizeStage2 = false,
                    enableNoopBypass = false,
                    allowInterpreterFallback = false
                )
            )
            val res = compiler.compileSource(php, filePath = "/app/mega_lowerer.php")
            val haltRes = compiler.compileSource(
                """
                HTML_HEAD<?php
                echo '|OK';
                __halt_compiler();
                echo '|UNREACHABLE';
                """.trimIndent(),
                filePath = "/app/html_halt.php"
            )
            try {
                engine.createContext().use { ctx ->
                    res.execute(ctx)
                    val out = ctx.outputText
                    expect(out).toContain("sub|7|8|a|1|4:6|16|0|6|6|8|2|0|1|1|1|4|58|1:1|116|6|3|01|")
                    expect(out).toContain("44:44:1|42|1|9|8|10|15|34|8|7|7|vv-ok:1|cmd:uname|77:15|1:2:3:9|7,16,26|expr-throw|match-err|M")
                }
                engine.createContext().use { ctx ->
                    haltRes.execute(ctx)
                    expect(ctx.outputText).toBe("HTML_HEAD|OK")
                }
            } finally {
                haltRes.close()
                res.close()
                engine.close()
            }
        }
    }
}
