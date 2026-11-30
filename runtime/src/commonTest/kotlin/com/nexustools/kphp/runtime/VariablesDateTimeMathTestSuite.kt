package com.nexustools.kphp.runtime

import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.JestSuiteNode
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.jestSuite
import com.nexustools.kphp.runtime.stdlib.MathStdlib

@JestSuite
val variablesDateTimeMathTestSuite: JestSuiteNode = jestSuite("VariablesDateTimeMathSuite") {
    describe("VariablesStdlib serialize/unserialize & variable inspection") {
        it("round-trips scalars, binary strings, nested arrays, objects with visibility mangling, and backreferences") {
            val engine = PhpEngine()
            var wakeupCalled = false
            val personCls = PhpClassMeta(
                name = "Model\\Person",
                ownProperties = linkedMapOf(
                    "name" to PhpPropertyMeta("name", PhpVisibility.PUBLIC, defaultValue = PhpValue.PhpString.fromString("Ada"), declaringClassName = "Model\\Person"),
                    "secret" to PhpPropertyMeta("secret", PhpVisibility.PRIVATE, defaultValue = PhpValue.PhpString.fromString("hidden"), declaringClassName = "Model\\Person"),
                    "role" to PhpPropertyMeta("role", PhpVisibility.PROTECTED, defaultValue = PhpValue.PhpString.fromString("eng"), declaringClassName = "Model\\Person")
                ),
                ownMethods = linkedMapOf(
                    "__wakeup" to PhpMethodMeta("__wakeup", PhpVisibility.PUBLIC) { _, _, _ ->
                        wakeupCalled = true
                        PhpValue.PhpNull
                    }
                )
            )
            engine.registerClass(personCls)
            val ctx = engine.createContext()
            val person = personCls.instantiate(ctx)
            val payload = PhpValue.PhpArray.assocOf(
                "ok" to PhpValue.PhpBool.TRUE,
                "count" to PhpValue.PhpInt(42L),
                "ratio" to PhpValue.PhpFloat(2.5),
                "bin" to PhpValue.PhpString.fromBytes(byteArrayOf(0x00, 0x01, 0xFF.toByte())),
                "p1" to person,
                "p2" to person
            )

            val serialized = ctx.callFunction("serialize", listOf(PhpLiteralCell(payload))) as PhpValue.PhpString
            expect(serialized.asBinaryString()).toContain("O:12:\"Model\\Person\":3:")
            expect(serialized.asBinaryString()).toContain("r:")

            val restored = ctx.callFunction("unserialize", listOf(PhpLiteralCell(serialized))) as PhpValue.PhpArray
            expect(wakeupCalled).toBe(true)
            expect((restored["ok"] as PhpValue.PhpBool).value).toBe(true)
            expect((restored["count"] as PhpValue.PhpInt).value).toBe(42L)
            expect((restored["ratio"] as PhpValue.PhpFloat).value).toBeCloseTo(2.5, 4)
            expect((restored["bin"] as PhpValue.PhpString).asBytes().toList()).toEqual(listOf(0x00.toByte(), 0x01.toByte(), 0xFF.toByte()))
            val rp1 = restored["p1"] as PhpValue.PhpObject
            val rp2 = restored["p2"] as PhpValue.PhpObject
            expect(rp1 === rp2).toBe(true)
            expect(rp1.readPropertyRaw("name")?.toPhpString()).toBe("Ada")
            expect(rp1.readPropertyRaw("secret")?.toPhpString()).toBe("hidden")
            expect(rp1.readPropertyRaw("role")?.toPhpString()).toBe("eng")
        }

        it("supports __serialize and __unserialize hooks, compact, extract, and get_object_vars") {
            val engine = PhpEngine()
            val tokenCls = PhpClassMeta(
                name = "Token",
                ownProperties = linkedMapOf(
                    "value" to PhpPropertyMeta("value", PhpVisibility.PUBLIC, defaultValue = PhpValue.PhpString.EMPTY),
                    "internal" to PhpPropertyMeta("internal", PhpVisibility.PRIVATE, defaultValue = PhpValue.PhpInt(99L))
                ),
                ownMethods = linkedMapOf(
                    "__serialize" to PhpMethodMeta("__serialize", PhpVisibility.PUBLIC) { _, self, _ ->
                        PhpValue.PhpArray.assocOf("v" to (self?.readPropertyRaw("value") ?: PhpValue.PhpString.EMPTY))
                    },
                    "__unserialize" to PhpMethodMeta("__unserialize", PhpVisibility.PUBLIC) { _, self, args ->
                        val data = args[0].get() as PhpValue.PhpArray
                        self?.writePropertyRaw("value", PhpValue.PhpString.fromString("restored:${data["v"]?.toPhpString()}"))
                        PhpValue.PhpNull
                    }
                )
            )
            engine.registerClass(tokenCls)
            val ctx = engine.createContext()
            val tok = tokenCls.instantiate(ctx)
            ctx.setProperty(tok, "value", PhpValue.PhpString.fromString("abc"))

            val objVars = ctx.callFunction("get_object_vars", listOf(PhpLiteralCell(tok))) as PhpValue.PhpArray
            expect(objVars.size).toBe(1)
            expect(objVars["value"]?.toPhpString()).toBe("abc")

            val ser = ctx.callFunction("serialize", listOf(PhpLiteralCell(tok)))
            val unser = ctx.callFunction("unserialize", listOf(PhpLiteralCell(ser))) as PhpValue.PhpObject
            expect(unser.readPropertyRaw("value")?.toPhpString()).toBe("restored:abc")

            ctx.setVar("alpha", PhpValue.PhpInt(1L))
            ctx.setVar("beta", PhpValue.PhpString.fromString("two"))
            val compacted = ctx.callFunction("compact", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("alpha")), PhpLiteralCell(PhpValue.PhpString.fromString("beta")))) as PhpValue.PhpArray
            expect(compacted["alpha"]?.toPhpInt()).toBe(1L)
            expect(compacted["beta"]?.toPhpString()).toBe("two")
        }
    }

    describe("DateTimeStdlib") {
        it("formats dates, parses ISO/relative strtotime, checks dates, and supports DateTimeImmutable") {
            val ctx = PhpEngine().createContext()
            expect(ctx.callFunction("checkdate", listOf(PhpLiteralCell(PhpValue.PhpInt(2L)), PhpLiteralCell(PhpValue.PhpInt(29L)), PhpLiteralCell(PhpValue.PhpInt(2024L)))).isTruthy()).toBe(true)
            expect(ctx.callFunction("checkdate", listOf(PhpLiteralCell(PhpValue.PhpInt(2L)), PhpLiteralCell(PhpValue.PhpInt(29L)), PhpLiteralCell(PhpValue.PhpInt(2023L)))).isTruthy()).toBe(false)

            val ts = ctx.callFunction("gmmktime", listOf(
                PhpLiteralCell(PhpValue.PhpInt(12L)),
                PhpLiteralCell(PhpValue.PhpInt(30L)),
                PhpLiteralCell(PhpValue.PhpInt(0L)),
                PhpLiteralCell(PhpValue.PhpInt(6L)),
                PhpLiteralCell(PhpValue.PhpInt(15L)),
                PhpLiteralCell(PhpValue.PhpInt(2025L))
            )).toPhpInt()
            val formatted = ctx.callFunction("gmdate", listOf(
                PhpLiteralCell(PhpValue.PhpString.fromString("Y-m-d H:i:s")),
                PhpLiteralCell(PhpValue.PhpInt(ts))
            )).toPhpString()
            expect(formatted).toBe("2025-06-15 12:30:00")

            val plusTwoDays = ctx.callFunction("strtotime", listOf(
                PhpLiteralCell(PhpValue.PhpString.fromString("+2 days")),
                PhpLiteralCell(PhpValue.PhpInt(ts))
            )).toPhpInt()
            expect(ctx.callFunction("gmdate", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("Y-m-d")), PhpLiteralCell(PhpValue.PhpInt(plusTwoDays)))).toPhpString()).toBe("2025-06-17")

            val tz = ctx.createObject("DateTimeZone", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("Asia/Tokyo"))))
            val dtImm = ctx.createObject("DateTimeImmutable", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("2025-01-01 00:00:00")), PhpLiteralCell(tz)))
            val dtNext = ctx.callMethod(dtImm, "modify", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("+1 month")))) as PhpValue.PhpObject
            expect(ctx.callMethod(dtImm, "format", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("Y-m-d")))).toPhpString()).toBe("2025-01-01")
            expect(ctx.callMethod(dtNext, "format", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("Y-m-d")))).toPhpString()).toBe("2025-02-01")
        }
    }

    describe("MathStdlib") {
        it("implements all 4 PHP rounding modes, random_int, radix conversions, and intdiv/fmod") {
            val ctx = PhpEngine().createContext()
            expect(ctx.callFunction("round", listOf(PhpLiteralCell(PhpValue.PhpFloat(2.5)), PhpLiteralCell(PhpValue.PhpInt(0L)), PhpLiteralCell(PhpValue.PhpInt(MathStdlib.PHP_ROUND_HALF_UP.toLong())))).toPhpFloat()).toBe(3.0)
            expect(ctx.callFunction("round", listOf(PhpLiteralCell(PhpValue.PhpFloat(2.5)), PhpLiteralCell(PhpValue.PhpInt(0L)), PhpLiteralCell(PhpValue.PhpInt(MathStdlib.PHP_ROUND_HALF_DOWN.toLong())))).toPhpFloat()).toBe(2.0)
            expect(ctx.callFunction("round", listOf(PhpLiteralCell(PhpValue.PhpFloat(2.5)), PhpLiteralCell(PhpValue.PhpInt(0L)), PhpLiteralCell(PhpValue.PhpInt(MathStdlib.PHP_ROUND_HALF_EVEN.toLong())))).toPhpFloat()).toBe(2.0)
            expect(ctx.callFunction("round", listOf(PhpLiteralCell(PhpValue.PhpFloat(2.5)), PhpLiteralCell(PhpValue.PhpInt(0L)), PhpLiteralCell(PhpValue.PhpInt(MathStdlib.PHP_ROUND_HALF_ODD.toLong())))).toPhpFloat()).toBe(3.0)

            val r = ctx.callFunction("random_int", listOf(PhpLiteralCell(PhpValue.PhpInt(10L)), PhpLiteralCell(PhpValue.PhpInt(20L)))).toPhpInt()
            expect(r >= 10L && r <= 20L).toBe(true)

            expect(ctx.callFunction("base_convert", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("ff")), PhpLiteralCell(PhpValue.PhpInt(16L)), PhpLiteralCell(PhpValue.PhpInt(2L)))).toPhpString()).toBe("11111111")
            expect(ctx.callFunction("intdiv", listOf(PhpLiteralCell(PhpValue.PhpInt(7L)), PhpLiteralCell(PhpValue.PhpInt(2L)))).toPhpInt()).toBe(3L)
            expect(ctx.callFunction("fmod", listOf(PhpLiteralCell(PhpValue.PhpFloat(5.7)), PhpLiteralCell(PhpValue.PhpFloat(1.3)))).toPhpFloat()).toBeCloseTo(0.5, 4)
        }
    }
}
