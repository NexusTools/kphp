package com.nexustools.kphp.runtime

import com.nexustools.jitdynamo.spi.DynamoPolymorphicIC
import com.nexustools.jitdynamo.spi.DynamoRuntimeHooks
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.JestSuiteNode
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.jestSuite
import com.nexustools.kphp.optimizer.PhpCompileTimeValue
import com.nexustools.kphp.optimizer.PhpOptResult

@JestSuite
val coreModelTestSuite: JestSuiteNode = jestSuite("CoreModelSuite") {
    describe("PhpValue binary-safe strings and COW arrays") {
        it("preserves arbitrary binary bytes in PhpString") {
            val raw = byteArrayOf(0x00, 0x7F, 0x80.toByte(), 0xFF.toByte(), 0x41)
            val s = PhpValue.PhpString.fromBytes(raw)
            expect(s.byteLength).toBe(5)
            expect(s.getByte(0)).toBe(0)
            expect(s.getByte(2)).toBe(0x80)
            expect(s.getByte(3)).toBe(0xFF)
            expect(s.sliceBytes(1, 4).asBytes().toList()).toEqual(listOf(0x7F.toByte(), 0x80.toByte(), 0xFF.toByte()))
            expect(PhpValue.PhpString.fromString("0").isTruthy()).toBe(false)
            expect(PhpValue.PhpString.fromString("00").isTruthy()).toBe(true)
        }

        it("implements true Copy-On-Write for PhpArray on value assignment vs =& reference") {
            val engine = PhpEngine()
            val ctx = engine.createContext()
            val arrA = PhpValue.PhpArray()
            arrA[0L] = PhpValue.PhpInt(10L)
            arrA["name"] = PhpValue.PhpString.fromString("alpha")

            ctx.setVar("a", arrA)
            // Assign by value: $b = $a shares underlying storage
            ctx.setVar("b", ctx.getVar("a"))
            val aBefore = ctx.getVar("a") as PhpValue.PhpArray
            val bBefore = ctx.getVar("b") as PhpValue.PhpArray
            expect(aBefore.storageToken === bBefore.storageToken).toBe(true)
            expect(aBefore.isShared).toBe(true)

            // Mutate $b[0] = 99 via PhpArrayOffsetRef -> triggers COW split
            val bOffset = PhpArrayOffsetRef(ctx, ctx.getVarRef("b"), PhpValue.PhpInt(0L))
            bOffset.set(PhpValue.PhpInt(99L))

            val aAfter = ctx.getVar("a") as PhpValue.PhpArray
            val bAfter = ctx.getVar("b") as PhpValue.PhpArray
            expect(aAfter.storageToken === bAfter.storageToken).toBe(false)
            expect((aAfter[0L] as PhpValue.PhpInt).value).toBe(10L)
            expect((bAfter[0L] as PhpValue.PhpInt).value).toBe(99L)

            // Assign by reference: $c =& $a shares the same PhpVariableCell
            ctx.setVarRef("c", ctx.getVarRef("a"))
            PhpArrayOffsetRef(ctx, ctx.getVarRef("c"), PhpValue.PhpString.fromString("name"))
                .set(PhpValue.PhpString.fromString("mutated"))
            expect((ctx.getVar("a") as PhpValue.PhpArray)["name"]?.toPhpString()).toBe("mutated")
        }

        it("normalizes PHP array keys and preserves insertion order and auto-increment") {
            val arr = PhpValue.PhpArray()
            arr.append(PhpValue.PhpString.fromString("zero"))
            arr["5"] = PhpValue.PhpString.fromString("five")
            arr.append(PhpValue.PhpString.fromString("six"))
            arr["05"] = PhpValue.PhpString.fromString("leading-zero")

            expect(arr.size).toBe(4)
            expect(arr[0L]?.toPhpString()).toBe("zero")
            expect(arr[5L]?.toPhpString()).toBe("five")
            expect(arr[6L]?.toPhpString()).toBe("six")
            expect(arr["05"]?.toPhpString()).toBe("leading-zero")
        }
    }

    describe("PhpObject DynamoShapeObject + 4-way PIC + magic methods") {
        it("accelerates slot reads/writes via DynamoPolymorphicIC and handles dynamic transitions") {
            val engine = PhpEngine()
            val ctx = engine.createContext()
            val userCls = PhpClassMeta(
                name = "App\\User",
                ownProperties = linkedMapOf(
                    "id" to PhpPropertyMeta("id", PhpVisibility.PUBLIC, defaultValue = PhpValue.PhpInt(1L)),
                    "name" to PhpPropertyMeta("name", PhpVisibility.PUBLIC, defaultValue = PhpValue.PhpString.fromString("anon"))
                ),
                ownMethods = linkedMapOf(
                    "__get" to PhpMethodMeta("__get", PhpVisibility.PUBLIC) { _, _, args ->
                        PhpValue.PhpString.fromString("magic:${args[0].get().toPhpString()}")
                    },
                    "__tostring" to PhpMethodMeta("__toString", PhpVisibility.PUBLIC) { _, self, _ ->
                        PhpValue.PhpString.fromString("User(${self?.readPropertyRaw("name")?.toPhpString()})")
                    }
                )
            )
            val u1 = userCls.instantiate(ctx)
            val u2 = userCls.instantiate(ctx)
            expect(u1.dynamoShapeId).toBe(u2.dynamoShapeId)

            val ic = DynamoPolymorphicIC("name")
            val noopHooks = object : DynamoRuntimeHooks {
                override fun dynamicBinary(opcode: com.nexustools.jitdynamo.ir.DynamoOpcode, left: Any?, right: Any?): Any? = null
                override fun dynamicCompare(opcode: com.nexustools.jitdynamo.ir.DynamoOpcode, left: Any?, right: Any?): Any? = null
                override fun dynamicUnary(opcode: com.nexustools.jitdynamo.ir.DynamoOpcode, value: Any?): Any? = null
                override fun dynamicConcat(left: Any?, right: Any?): Any? = null
                override fun isTruthy(value: Any?): Boolean = false
                override fun typeOf(value: Any?): String = "object"
                override fun instanceOf(value: Any?, target: Any?, typeName: String?): Boolean = false
                override fun cast(value: Any?, targetType: com.nexustools.jitdynamo.ir.DynamoType): Any? = value
                override fun getProperty(target: Any?, name: String): Any? = null
                override fun setProperty(target: Any?, name: String, value: Any?) {}
                override fun deleteProperty(target: Any?, name: String): Boolean = false
                override fun getIndex(target: Any?, index: Any?): Any? = null
                override fun setIndex(target: Any?, index: Any?, value: Any?) {}
                override fun deleteIndex(target: Any?, index: Any?): Boolean = false
                override fun getStatic(ownerAndMember: String): Any? = null
                override fun setStatic(ownerAndMember: String, value: Any?) {}
                override fun callDirect(functionName: String, args: Array<Any?>): Any? = null
                override fun callMethod(receiver: Any?, methodName: String, args: Array<Any?>): Any? = null
                override fun callDynamic(callee: Any?, receiver: Any?, args: Array<Any?>): Any? = null
                override fun construct(callee: Any?, args: Array<Any?>): Any? = null
                override fun newObject(className: String?): Any = Unit
                override fun newArray(elements: Array<Any?>): Any = Unit
                override fun newInstance(className: String, args: Array<Any?>): Any = Unit
                override fun createClosure(function: com.nexustools.jitdynamo.ir.DynamoFunctionDecl, captures: Array<Any?>, executor: (Array<Any?>) -> Any?): Any = Unit
                override fun allocCell(initialValue: Any?): Any = PhpVariableCell(PhpValue.fromAny(initialValue))
                override fun loadCell(cell: Any?): Any? = (cell as? PhpReference)?.get()
                override fun storeCell(cell: Any?, value: Any?) { (cell as? PhpReference)?.set(PhpValue.fromAny(value)) }
                override fun loadEnv(name: String): Any? = null
                override fun storeEnv(name: String, value: Any?) {}
                override fun defineEnv(name: String, value: Any?) {}
                override fun wrapException(throwable: Throwable): Any? = throwable
                override fun toThrowable(value: Any?): Throwable = value as Throwable
                override fun matchesExceptionType(exceptionValue: Any?, catchTypeFqn: String?): Boolean = false
                override fun awaitValue(value: Any?): Any? = value
            }

            ic.setProperty(u1, PhpValue.PhpString.fromString("Alice"), noopHooks)
            expect((ic.getProperty(u1, noopHooks) as PhpValue.PhpString).asUtf8String()).toBe("Alice")
            expect(ic.state).toBe(DynamoPolymorphicIC.State.MONOMORPHIC)
            expect(ic.hitCount).toBe(1L)

            // Dynamic property transitions both u1 and u2 to the same shapeId
            ctx.setProperty(u1, "role", PhpValue.PhpString.fromString("admin"))
            ctx.setProperty(u2, "role", PhpValue.PhpString.fromString("member"))
            expect(u1.dynamoShapeId).toBe(u2.dynamoShapeId)
            expect(ctx.getProperty(u1, "missing").toPhpString()).toBe("magic:missing")
            expect(u1.toPhpString(ctx)).toBe("User(Alice)")
        }
    }

    describe("Identifiers, Traits, Enums, Generators, and Engine Compile Config") {
        it("encodes and decodes UTF-8 identifiers and registry names reversibly") {
            expect(PhpIdentifiers.normalizeRegistryName("\\App\\Http\\Controller")).toBe("app\$\$http\$\$controller")
            val original = "price€_λ"
            val encoded = PhpIdentifiers.encodeIdentifier(original)
            expect(encoded).toContain("$")
            expect(PhpIdentifiers.decodeIdentifier(encoded)).toBe(original)
        }

        it("composes traits with insteadof, as aliasing, visibility overrides, and collision checks") {
            val traitA = PhpTraitMeta(
                name = "TraitA",
                methods = mapOf(
                    "greet" to PhpMethodMeta("greet", PhpVisibility.PUBLIC) { _, _, _ -> PhpValue.PhpString.fromString("A") },
                    "secret" to PhpMethodMeta("secret", PhpVisibility.PRIVATE) { _, _, _ -> PhpValue.PhpString.fromString("secA") }
                )
            )
            val traitB = PhpTraitMeta(
                name = "TraitB",
                methods = mapOf(
                    "greet" to PhpMethodMeta("greet", PhpVisibility.PUBLIC) { _, _, _ -> PhpValue.PhpString.fromString("B") }
                )
            )
            val composed = PhpTraitComposer.compose(
                hostName = "HostClass",
                traits = listOf(traitA, traitB),
                adaptations = listOf(
                    PhpTraitAdaptation.InsteadOf("TraitB", "greet", listOf("TraitA")),
                    PhpTraitAdaptation.Alias("TraitA", "greet", alias = "greetA"),
                    PhpTraitAdaptation.Alias("TraitA", "secret", alias = null, newVisibility = PhpVisibility.PUBLIC)
                ),
                ownMethods = emptyMap(),
                ownProperties = emptyMap(),
                ownConstants = emptyMap()
            )
            expect(composed.methods["greet"]?.invoker?.invoke(PhpEngine().createContext(), null, emptyList())?.toPhpString()).toBe("B")
            expect(composed.methods["greeta"]?.invoker?.invoke(PhpEngine().createContext(), null, emptyList())?.toPhpString()).toBe("A")
            expect(composed.methods["secret"]?.visibility).toBe(PhpVisibility.PUBLIC)

            var collided = false
            try {
                PhpTraitComposer.compose(
                    hostName = "BrokenHost",
                    traits = listOf(traitA, traitB),
                    adaptations = emptyList(),
                    ownMethods = emptyMap(),
                    ownProperties = emptyMap(),
                    ownConstants = emptyMap()
                )
            } catch (_: PhpFatalError) {
                collided = true
            }
            expect(collided).toBe(true)
        }

        it("executes coroutine-backed PhpGenerator with yield, send, and getReturn") {
            val ctx = PhpEngine().createContext()
            val gen = PhpValue.PhpGenerator(ctx) {
                val r1 = yieldValue(PhpValue.PhpInt(10L))
                yieldValue(PhpValue.PhpInt(r1.toPhpInt() + 20L), PhpValue.PhpString.fromString("custom"))
                PhpValue.PhpString.fromString("done")
            }
            expect(gen.valid()).toBe(true)
            expect(gen.key().toPhpInt()).toBe(0L)
            expect(gen.current().toPhpInt()).toBe(10L)

            val second = gen.send(PhpValue.PhpInt(5L))
            expect(second.toPhpInt()).toBe(25L)
            expect(gen.key().toPhpString()).toBe("custom")

            gen.next()
            expect(gen.valid()).toBe(false)
            expect(gen.getReturn().toPhpString()).toBe("done")
        }

        it("exports PhpEngine constants and withAstOptimizer hooks to PhpEngineCompileConfig") {
            val engine = PhpEngine()
            engine.registerConstant("MY_FLAG", PhpValue.PhpInt(42L))
            engine.withAstOptimizer("custom_double") { _, args ->
                val v = (args.firstOrNull() as? PhpCompileTimeValue.IntVal)?.value ?: return@withAstOptimizer PhpOptResult.Leave
                PhpOptResult.Value(PhpCompileTimeValue.IntVal(v * 2L))
            }
            val cfg = engine.toCompileConfig()
            expect(cfg.constants["MY_FLAG"]).toEqual(PhpCompileTimeValue.IntVal(42L))
            expect(cfg.optFuns.containsKey("custom_double")).toBe(true)
            expect(cfg.optFuns.containsKey("strlen")).toBe(true)
        }
    }
}
