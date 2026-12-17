package com.nexustools.kphp.runtime

import com.nexustools.jitdynamo.spi.DynamoCallable
import com.nexustools.jitdynamo.spi.DynamoForeignValue
import com.nexustools.knode.exception.KNodeException
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.JestSuiteNode
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.jestSuite
import com.nexustools.knode.model.KNodeFsRmOptions
import com.nexustools.knode.modules.fs.KNodeFs
import com.nexustools.knode.modules.os.KNodeOs
import com.nexustools.knode.modules.path.KNodePath
import com.nexustools.knode.promise.KNodePromise
import com.nexustools.kphp.optimizer.PhpCompileTimeValue
import com.nexustools.kphp.optimizer.PhpOptResult

@JestSuite
val runtimeCoreCoverageClosureSuite: JestSuiteNode = jestSuite("RuntimeCoreCoverageClosureSuite") {
    describe("PhpValue scalar, string, COW template array, cursor, object, closure, generator, fiber, and foreign conversions") {
        it("covers PhpString numeric parsing, slicing, preencoded bytes, and binary comparisons") {
            val s = PhpValue.PhpString.fromPreencodedBytes("  -12.5e1".encodeToByteArray(), precomputeMetadata = false)
            expect(s.isEmpty()).toBe(false)
            expect(s.isNumericStrict()).toBe(true)
            expect(s.parseStrictNumericDouble()).toBe(-125.0)
            expect(s.parseLeadingDouble()).toBe(-125.0)
            expect(s.parseLeadingLong()).toBe(-125L)
            expect(s.asBinaryString()).toBe("  -12.5e1")
            expect(s.unwrapPrimitiveOrNull()).toBe("  -12.5e1")
            expect(s.asForeignString()).toBe("  -12.5e1")
            expect(s.asForeignBytes().decodeToString()).toBe("  -12.5e1")
            expect(s.sliceBytes(2, 2).isEmpty()).toBe(true)
            expect(s.sliceBytes(0, s.byteLength) === s).toBe(true)

            val bin = PhpValue.PhpString.fromBinaryString("\u0000\u00FF")
            expect(bin.byteLength).toBe(2)
            expect(bin.getByte(0)).toBe(0)
            expect(bin.getByte(1)).toBe(255)
            expect(PhpValue.PhpString.fromBinaryString("").isEmpty()).toBe(true)
            expect(PhpValue.PhpString.fromPreencodedBytes(ByteArray(0)).isEmpty()).toBe(true)

            val badNum = PhpValue.PhpString.fromString(" +abc")
            expect(badNum.isNumericStrict()).toBe(false)
            expect(badNum.parseLeadingDouble()).toBe(0.0)
            expect(badNum.parseLeadingLong()).toBe(0L)
            expect(PhpValue.PhpString.fromString(" .5").isNumericStrict()).toBe(true)
            expect(PhpValue.PhpString.fromString("1e").isNumericStrict()).toBe(false)
            expect(PhpValue.PhpString.fromString("1e").parseLeadingDouble()).toBe(1.0)
            expect(PhpValue.PhpString.fromString("   ").isNumericPrefix).toBe(false)
            expect(PhpValue.PhpString.fromString(" +").isNumericPrefix).toBe(false)
            expect(PhpValue.PhpString.fromString("12.3xyz").parseLeadingDouble()).toBe(12.3)

            expect(PhpValue.parseLeadingPhpInt("0x1f", 0)).toBe(31L)
            expect(PhpValue.parseLeadingPhpInt("0b1010", 0)).toBe(10L)
            expect(PhpValue.parseLeadingPhpInt("0o17", 0)).toBe(15L)
            expect(PhpValue.parseLeadingPhpInt("077", 0)).toBe(63L)
            expect(PhpValue.parseLeadingPhpInt("-0x10", 16)).toBe(-16L)
            expect(PhpValue.parseLeadingPhpInt("+42", 0)).toBe(42L)
            expect(PhpValue.parseLeadingPhpInt("", 10)).toBe(0L)
            expect(PhpValue.parseLeadingPhpInt("xyz", 10)).toBe(0L)
            expect(PhpValue.parseLeadingPhpInt("10", 99)).toBe(0L)
            expect(PhpValue.parseLeadingPhpInt("1Z", 36)).toBe(71L)

            expect(PhpValue.formatPhpFloat(Double.NaN)).toBe("NAN")
            expect(PhpValue.formatPhpFloat(Double.POSITIVE_INFINITY)).toBe("INF")
            expect(PhpValue.formatPhpFloat(Double.NEGATIVE_INFINITY)).toBe("-INF")
            expect(PhpValue.formatPhpFloat(0.0)).toBe("0")
            expect(PhpValue.PhpFloat(2.5).unwrapPrimitiveOrNull()).toBe(2.5)
            expect(PhpValue.PhpFloat(2.5).asForeignDouble()).toBe(2.5)
            expect(PhpValue.PhpBool.TRUE.unwrapPrimitiveOrNull()).toBe(true)
            expect(PhpValue.PhpBool.TRUE.asForeignBool()).toBe(true)
            expect(PhpValue.PhpInt.of(5000).unwrapPrimitiveOrNull()).toBe(5000L)
            expect(PhpValue.PhpInt.of(5000).asForeignLong()).toBe(5000L)
            expect(PhpValue.PhpNull.toString()).toBe("null")
            expect(PhpValue.PhpNull.foreignLanguageTag).toBe("php")
        }

        it("covers PhpArray template COW, map-mode O(1) cursor, sparse promotion, refCells, and foreign views") {
            val tmpl = PhpValue.PhpArray.fromTemplate(
                PhpValue.PhpInt.of(10),
                PhpValue.PhpArray.listOf(PhpValue.PhpInt.of(20))
            )
            expect(tmpl.isShared).toBe(true)
            val h1 = PhpValue.PhpArray.fromTemplate(tmpl)
            val h2 = tmpl.share()
            expect(h1.storageToken === h2.storageToken).toBe(true)
            h1.pointerIndex = 1
            expect((h1.currentEntry()?.second as? PhpValue.PhpArray)?.get(0)?.toPhpInt()).toBe(20L)
            expect(h2.pointerIndex).toBe(0)

            // Mutate h2 in packed mode -> splits from template
            h2[0] = PhpValue.PhpInt.of(99)
            expect(h2[0]?.toPhpInt()).toBe(99L)
            expect(h1[0]?.toPhpInt()).toBe(10L)

            // Map-mode template + O(1) cursor navigation (current/next/prev/reset/end)
            val mapTmpl = PhpValue.PhpArray()
            mapTmpl["a"] = PhpValue.PhpInt.of(1)
            mapTmpl["b"] = PhpValue.PhpInt.of(2)
            mapTmpl[5L] = PhpValue.PhpInt.of(3)
            mapTmpl.asTemplate()
            mapTmpl.asTemplate() // idempotent
            val m1 = mapTmpl.share()
            val m2 = mapTmpl.share()
            expect(m1.isList()).toBe(false)
            expect(m1.resetPointer()?.toPhpInt()).toBe(1L)
            expect(m1.nextPointer()?.toPhpInt()).toBe(2L)
            expect(m1.nextPointer()?.toPhpInt()).toBe(3L)
            expect(m1.nextPointer()).toBeNull()
            expect(m1.prevPointer()?.toPhpInt()).toBe(3L)
            expect(m1.endPointer()?.toPhpInt()).toBe(3L)
            expect(m1.prevPointer()?.toPhpInt()).toBe(2L)

            // Mutating m2 in map mode splits without affecting m1
            m2["c"] = PhpValue.PhpInt.of(4)
            expect(m2.size).toBe(4)
            expect(m1.size).toBe(3)

            // Empty array cursor checks
            val emptyArr = PhpValue.PhpArray()
            expect(emptyArr.endPointer()).toBeNull()
            expect(emptyArr.nextPointer()).toBeNull()
            expect(emptyArr.prevPointer()).toBeNull()
            expect(emptyArr.popLast()).toBeNull()
            expect(emptyArr.shiftFirst()).toBeNull()

            // Packed & map ref cells, getOrCreateRef, setRef, appendRef, getOrPutNestedArray, appendNestedArray
            val packedRefArr = PhpValue.PhpArray.listOf(PhpValue.PhpInt.of(1), PhpValue.PhpInt.of(2))
            val r0 = packedRefArr.getOrCreateRef(PhpValue.PhpArray.IntKey(0L))
            r0.set(PhpValue.PhpInt.of(11))
            expect(packedRefArr[0]?.toPhpInt()).toBe(11L)
            val externalCell = PhpVariableCell(PhpValue.PhpInt.of(33))
            packedRefArr.setRef(PhpValue.PhpArray.IntKey(2L), externalCell)
            expect(packedRefArr[2]?.toPhpInt()).toBe(33L)
            val appCell = PhpVariableCell(PhpValue.PhpInt.of(44))
            packedRefArr.appendRef(appCell)
            expect(packedRefArr[3]?.toPhpInt()).toBe(44L)
            appCell.set(PhpValue.PhpInt.of(45))
            expect(packedRefArr[3]?.toPhpInt()).toBe(45L)

            var packedSum = 0L
            expect(packedRefArr.forEachPackedValue { _, v -> packedSum += v.toPhpInt() }).toBe(true)
            expect(packedSum).toBe(11L + 2L + 33L + 45L)

            val nestedPacked = packedRefArr.getOrPutNestedArray(PhpValue.PhpArray.IntKey(4L))
            nestedPacked.append(PhpValue.PhpString.fromString("inner"))
            val nestedFromRef = packedRefArr.getOrPutNestedArray(PhpValue.PhpArray.IntKey(0L))
            expect(nestedFromRef.size).toBe(0)
            expect(packedRefArr.appendNestedArray().size).toBe(0)

            // Promote to map via sparse key, test shiftFirst/unshiftAll/popLast/remove/clear/replaceAllEntries
            val sparse = PhpValue.PhpArray.listOf(PhpValue.PhpString.fromString("p0"), PhpValue.PhpString.fromString("p1"))
            expect(sparse.shiftFirst()?.toPhpString()).toBe("p0")
            expect(sparse.unshiftAll(listOf(PhpValue.PhpString.fromString("u0")))).toBe(2)
            expect(sparse.popLast()?.toPhpString()).toBe("p1")

            sparse["k"] = PhpValue.PhpInt.of(7)
            sparse[10L] = PhpValue.PhpInt.of(8)
            expect(sparse.forEachPackedValue { _, _ -> }).toBe(false)
            val sparseRef = sparse.getOrCreateRef(PhpValue.PhpArray.StrKey("k"))
            sparseRef.set(PhpValue.PhpInt.of(70))
            val missingMapRef = sparse.getOrCreateRef(PhpValue.PhpArray.IntKey(12L))
            missingMapRef.set(PhpValue.PhpInt.of(120))
            expect(sparse.nextIntKey).toBe(13L)
            expect(sparse.shiftFirst()?.toPhpString()).toBe("u0")
            expect(sparse.unshiftAll(listOf(PhpValue.PhpString.fromString("head")))).toBe(4)
            expect(sparse.popLast()?.toPhpInt()).toBe(120L)
            expect(sparse.remove(PhpValue.PhpArray.StrKey("k"))?.toPhpInt()).toBe(70L)
            expect(sparse.remove(PhpValue.PhpArray.StrKey("absent"))).toBeNull()
            val det = sparse.copyDetached()
            expect(det == sparse).toBe(true)
            expect(det.hashCode() == sparse.hashCode()).toBe(true)
            expect(sparse.toString()).toBe("Array")

            val mapNested = sparse.getOrPutNestedArray(PhpValue.PhpArray.StrKey("sub"))
            mapNested["x"] = PhpValue.PhpInt.of(1)
            expect(sparse.getOrPutNestedArray(PhpValue.PhpArray.StrKey("sub"))["x"]?.toPhpInt()).toBe(1L)

            // replaceAllEntries sequential vs map vs empty
            val rep = PhpValue.PhpArray()
            rep.replaceAllEntries(listOf(PhpValue.PhpArray.IntKey(0) to PhpValue.PhpInt.of(5), PhpValue.PhpArray.IntKey(1) to PhpValue.PhpInt.of(6)))
            expect(rep.isPackedMode).toBe(true)
            rep.replaceAllEntries(listOf(PhpValue.PhpArray.IntKey(0) to PhpValue.PhpInt.of(5)), preserveNextIntKey = true)
            expect(rep.isPackedMode).toBe(false)
            rep.replaceAllEntries(emptyList())
            expect(rep.size).toBe(0)
            rep.clear()

            // Foreign views
            val listArr = PhpValue.PhpArray.listOf(PhpValue.PhpInt.of(1), PhpValue.PhpString.fromString("two"), PhpValue.PhpBool.TRUE, PhpValue.PhpFloat(1.5), PhpValue.PhpNull)
            val fl = listArr.asForeignList()!!
            expect(fl.size).toBe(5)
            expect(fl[0]).toBe(1L)
            expect(fl[1]).toBe("two")
            expect(fl[2]).toBe(true)
            expect(fl[3]).toBe(1.5)
            expect(fl[4]).toBeNull()
            val oob = try { fl[99]; false } catch (_: IndexOutOfBoundsException) { true }
            expect(oob).toBe(true)
            val fm = listArr.asForeignMap()
            expect(fm.containsKey("0")).toBe(true)
            expect(fm["1"]).toBe("two")
            expect(fm["99"]).toBeNull()
            expect(fm.entries.size).toBe(5)

            // normalizeKey edge cases
            expect(PhpValue.PhpArray.normalizeKey(PhpValue.PhpFloat(Double.NaN))).toEqual(PhpValue.PhpArray.IntKey(0L))
            expect(PhpValue.PhpArray.normalizeKey(PhpValue.PhpFloat(3.9))).toEqual(PhpValue.PhpArray.IntKey(3L))
            expect(PhpValue.PhpArray.normalizeKey(PhpValue.PhpBool.FALSE)).toEqual(PhpValue.PhpArray.IntKey(0L))
            expect(PhpValue.PhpArray.normalizeKey(PhpValue.PhpNull)).toEqual(PhpValue.PhpArray.StrKey(""))
            expect(PhpValue.PhpArray.normalizeKey(PhpValue.PhpResource(7, "stream", null))).toEqual(PhpValue.PhpArray.IntKey(7L))
            expect(PhpValue.PhpArray.normalizeKey(PhpValue.PhpArray())).toBeNull()
            expect(PhpValue.PhpArray.normalizeStringKey("-0")).toEqual(PhpValue.PhpArray.StrKey("-0"))
            expect(PhpValue.PhpArray.normalizeStringKey("+5")).toEqual(PhpValue.PhpArray.StrKey("+5"))
            expect(PhpValue.PhpArray.normalizeStringKey("")).toEqual(PhpValue.PhpArray.StrKey(""))
            expect(PhpValue.PhpArray.fromPacked(emptyArray(), 0).size).toBe(0)
        }

        it("covers PhpObject slots/IC/clone, PhpResource, PhpClosure, PhpGenerator, PhpFiber, PhpEnumCase, and comparison/fromAny") {
            val engine = PhpEngine()
            val ctx = engine.createContext()
            val hookedProp = PhpPropertyMeta("hooked", PhpVisibility.PUBLIC, defaultValue = PhpValue.PhpInt.of(1), getHook = { _, _ -> PhpValue.PhpInt.of(99) })
            val privProp = PhpPropertyMeta("secret", PhpVisibility.PRIVATE, defaultValue = PhpValue.PhpString.fromString("hidden"))
            val cls = PhpClassMeta(
                name = "App\\Box",
                ownProperties = linkedMapOf(
                    "hooked" to hookedProp,
                    "secret" to privProp,
                    "pub" to PhpPropertyMeta("pub", PhpVisibility.PUBLIC, defaultValue = PhpValue.PhpArray.listOf(PhpValue.PhpInt.of(1)))
                ),
                ownMethods = linkedMapOf(
                    "__invoke" to PhpMethodMeta("__invoke", PhpVisibility.PUBLIC) { _, _, args ->
                        PhpValue.PhpInt.of((args.firstOrNull()?.get()?.toPhpInt() ?: 0L) + 1L)
                    },
                    "__clone" to PhpMethodMeta("__clone", PhpVisibility.PUBLIC) { _, self, _ ->
                        self?.writePropertyRaw("cloned", PhpValue.PhpBool.TRUE)
                        PhpValue.PhpNull
                    }
                )
            )
            val obj = cls.instantiate(ctx)
            expect(obj.hasHookedProperties).toBe(true)
            expect(obj.bypassesPropertyIc("hooked")).toBe(true)
            expect(obj.resolveDynamoSlot("hooked")).toBe(-1)
            expect(obj.readDynamoSlot(-1)).toBeNull()
            expect(obj.readDynamoSlot(99)).toBeNull()
            val badSlot = try { obj.writeDynamoSlot(99, 1); false } catch (_: PhpFatalError) { true }
            expect(badSlot).toBe(true)

            val pubSlot = obj.resolveDynamoSlot("pub")
            obj.writeDynamoSlot(pubSlot, listOf(2, 3))
            expect((obj.readDynamoSlot(pubSlot) as PhpValue.PhpArray)[0]?.toPhpInt()).toBe(2L)
            obj.writePropertyRaw("dyn", "hello".let { PhpValue.PhpString.fromString(it) })
            expect(obj.currentShape.slotName(0)).toBe("hooked")
            expect(obj.currentShape.slotName(999)).toBeNull()
            expect(obj.publicPropertyEntries().any { it.first == "secret" }).toBe(false)
            expect(obj.publicPropertyEntries().any { it.first == "dyn" }).toBe(true)
            expect(obj.asForeignShapeObject() === obj).toBe(true)
            val invCallable = obj.asForeignCallable()!!
            expect((invCallable.call(ctx, 41) as PhpValue).toPhpInt()).toBe(42L)
            val refCell = obj.getOrCreatePropertyCell("newRef")
            refCell.set(PhpValue.PhpInt.of(77))
            obj.writePropertyRaw("newRef", PhpValue.PhpInt.of(88))
            expect(obj.readPropertyRaw("newRef")?.toPhpInt()).toBe(88L)
            val cloned = obj.cloneInstance(ctx)
            expect(cloned.readPropertyRaw("cloned")?.isTruthy()).toBe(true)
            expect(cloned.deletePropertyRaw("dyn")).toBe(true)
            expect(cloned.deletePropertyRaw("nonexistent")).toBe(false)
            expect(obj.toString().startsWith("Object(App\\Box)#")).toBe(true)

            var closedRes = false
            val res = PhpValue.PhpResource(PhpValue.PhpResource.nextId(), "mem", "payload") { closedRes = true }
            expect(res.toString()).toBe("Resource id #${res.id} (mem)")
            res.close()
            expect(closedRes).toBe(true)
            expect(res.isTruthy()).toBe(true)
            expect(res.toPhpInt()).toBe(res.id.toLong())
            expect(res.toPhpFloat()).toBe(res.id.toDouble())
            expect(res.toPhpString()).toBe("Resource id #${res.id}")

            val closure = PhpValue.PhpClosure(name = "App\\fn", boundThis = obj, boundScope = cls) { _, args ->
                PhpValue.PhpInt.of(args.size.toLong())
            }
            expect(closure.frameMetadata().callKind).toBe("->")
            expect(closure.asForeignCallable() === closure).toBe(true)
            expect((closure.call(ctx, 1, 2) as PhpValue).toPhpInt()).toBe(2L)
            val rebound = closure.bindTo(null, cls)
            expect(rebound.frameMetadata().callKind).toBe("::")
            expect(closure.toString()).toBe("Closure(App\\fn)")
            expect(PhpValue.PhpClosure { _, _ -> PhpValue.PhpNull }.toString()).toBe("Closure")

            // Generator: yieldFrom, send, throwException, getReturn, rewind error
            val gen = PhpValue.PhpGenerator(ctx) {
                yieldFrom(listOf(PhpValue.PhpString.fromString("a") to PhpValue.PhpInt.of(10)))
                val sent = yieldValue(PhpValue.PhpInt.of(20))
                try {
                    yieldValue(sent)
                } catch (e: PhpException) {
                    yieldValue(PhpValue.PhpString.fromString("caught:${e.getPhpMessage()}"))
                }
                PhpValue.PhpString.fromString("done")
            }
            expect(gen.toString()).toBe("Generator")
            gen.rewind()
            expect(gen.valid()).toBe(true)
            expect(gen.key().toPhpString()).toBe("a")
            expect(gen.current().toPhpInt()).toBe(10L)
            expect(gen.send(PhpValue.PhpNull).toPhpInt()).toBe(20L)
            expect(gen.send(PhpValue.PhpInt.of(30)).toPhpInt()).toBe(30L)
            val rewindErr = try { gen.rewind(); false } catch (_: PhpException) { true }
            expect(rewindErr).toBe(true)
            val notReturnedErr = try { gen.getReturn(); false } catch (_: PhpException) { true }
            expect(notReturnedErr).toBe(true)
            expect(gen.throwException(PhpException("boom")).toPhpString()).toBe("caught:boom")
            gen.next()
            expect(gen.valid()).toBe(false)
            expect(gen.getReturn().toPhpString()).toBe("done")

            // Fiber: start, suspend, resume, throwException, getReturn, error states
            val fiber = PhpValue.PhpFiber(ctx) { startArgs ->
                val v1 = ctx.currentFiber()!!.suspendCurrent(PhpValue.PhpString.fromString("yield1:${startArgs.firstOrNull()?.get()?.toPhpString()}"))
                try {
                    ctx.currentFiber()!!.suspendCurrent(v1)
                } catch (e: PhpException) {
                    PhpValue.PhpString.fromString("recovered:${e.getPhpMessage()}")
                }
            }
            expect(fiber.toString()).toBe("Fiber")
            expect(fiber.isStarted()).toBe(false)
            val untermErr = try { fiber.getReturn(); false } catch (_: PhpError) { true }
            expect(untermErr).toBe(true)
            val notSuspErr = try { fiber.resume(); false } catch (_: PhpError) { true }
            expect(notSuspErr).toBe(true)
            val notSuspThrowErr = try { fiber.throwException(PhpException("x")); false } catch (_: PhpError) { true }
            expect(notSuspThrowErr).toBe(true)

            expect(fiber.start(listOf(PhpLiteralCell(PhpValue.PhpString.fromString("go")))).toPhpString()).toBe("yield1:go")
            expect(fiber.isStarted()).toBe(true)
            expect(fiber.isSuspended()).toBe(true)
            expect(fiber.isRunning()).toBe(false)
            val doubleStart = try { fiber.start(); false } catch (_: PhpError) { true }
            expect(doubleStart).toBe(true)
            expect(fiber.resume(PhpValue.PhpString.fromString("resumed")).toPhpString()).toBe("resumed")
            fiber.throwException(PhpException("err"))
            expect(fiber.isTerminated()).toBe(true)
            expect(fiber.getReturn().toPhpString()).toBe("recovered:err")

            val enumMeta = PhpEnumMeta("App\\Role", backingType = "string")
            val admin = enumMeta.addCase("ADMIN", PhpValue.PhpString.fromString("admin"))
            expect(admin.isBacked).toBe(true)
            expect(admin.asForeignString()).toBe("ADMIN")
            expect(admin.asForeignLong()).toBeNull()
            expect(admin.asForeignDouble()).toBeNull()
            expect(admin.toString()).toBe("App\\Role::ADMIN")
            expect(admin.hashCode() != 0).toBe(true)

            // looseEquals / strictEquals / phpCompare / fromAny / fromForeignValue
            val o2 = cls.instantiate(ctx)
            expect(obj.looseEquals(o2)).toBe(false)
            expect(obj.looseEquals(obj)).toBe(true)
            expect(PhpValue.PhpNull.looseEquals(PhpValue.PhpString.EMPTY)).toBe(true)
            expect(PhpValue.PhpString.EMPTY.looseEquals(PhpValue.PhpNull)).toBe(true)
            expect(PhpValue.PhpInt.of(5).looseEquals(PhpValue.PhpString.fromString("5"))).toBe(true)
            expect(PhpValue.PhpString.fromString("5").looseEquals(PhpValue.PhpInt.of(5))).toBe(true)
            expect(PhpValue.PhpArray.listOf(PhpValue.PhpInt.of(1)).looseEquals(PhpValue.PhpArray.listOf(PhpValue.PhpString.fromString("1")))).toBe(true)
            expect(PhpValue.PhpInt.of(5).phpCompare(PhpValue.PhpString.fromString("abc")) != 0).toBe(true)
            expect(PhpValue.PhpString.fromString("abc").phpCompare(PhpValue.PhpInt.of(5)) != 0).toBe(true)
            expect(PhpValue.PhpFloat(Double.NaN).phpCompare(PhpValue.PhpInt.of(1))).toBe(1)
            expect(PhpValue.PhpNull.phpCompare(PhpValue.PhpInt.of(1))).toBe(-1)
            expect(PhpValue.PhpInt.of(1).phpCompare(PhpValue.PhpNull)).toBe(1)
            expect(PhpValue.PhpArray.listOf(PhpValue.PhpInt.of(1)).phpCompare(PhpValue.PhpArray.listOf(PhpValue.PhpInt.of(2)))).toBe(-1)

            open class StubForeignValue : DynamoForeignValue {
                override val foreignLanguageTag: String = "js"
                override fun unwrapPrimitiveOrNull(): Any? = null
                override fun asForeignBool(): Boolean? = null
                override fun asForeignLong(): Long? = null
                override fun asForeignDouble(): Double? = null
                override fun asForeignString(): String? = null
            }
            val foreignListVal = object : StubForeignValue() {
                override fun asForeignList(): List<Any?> = listOf(1, "a")
            }
            val foreignMapVal = object : StubForeignValue() {
                override fun asForeignMap(): Map<String, Any?> = mapOf("k" to 2)
            }
            val foreignCallVal = object : StubForeignValue() {
                override fun asForeignCallable(): DynamoCallable = object : DynamoCallable {
                    override fun call(receiver: Any?, vararg args: Any?): Any? = 77L
                }
            }
            val foreignBytesVal = object : StubForeignValue() {
                override fun asForeignBytes(): ByteArray = byteArrayOf(65, 66)
            }
            val foreignLongVal = object : StubForeignValue() {
                override fun asForeignLong(): Long = 123L
            }
            val foreignDoubleVal = object : StubForeignValue() {
                override fun asForeignDouble(): Double = 4.5
            }
            val foreignBoolVal = object : StubForeignValue() {
                override fun asForeignBool(): Boolean = true
            }
            val foreignStrVal = object : StubForeignValue() {
                override fun asForeignString(): String = "hi"
            }
            expect((PhpValue.fromAny(foreignListVal) as PhpValue.PhpArray).size).toBe(2)
            expect((PhpValue.fromAny(foreignMapVal) as PhpValue.PhpArray)["k"]?.toPhpInt()).toBe(2L)
            expect(ctx.callCallable(PhpValue.fromAny(foreignCallVal)).toPhpInt()).toBe(77L)
            expect(PhpValue.fromAny(foreignBytesVal).toPhpString()).toBe("AB")
            expect(PhpValue.fromAny(foreignLongVal).toPhpInt()).toBe(123L)
            expect(PhpValue.fromAny(foreignDoubleVal).toPhpFloat()).toBe(4.5)
            expect(PhpValue.fromAny(foreignBoolVal).isTruthy()).toBe(true)
            expect(PhpValue.fromAny(foreignStrVal).toPhpString()).toBe("hi")
            expect(PhpValue.fromAny(byteArrayOf(67)).toPhpString()).toBe("C")
            expect(PhpValue.fromAny(1.5f).toPhpFloat()).toBe(1.5)
            expect(PhpValue.fromAny('Z').toPhpString()).toBe("Z")
            expect(PhpValue.fromAny(3.toByte()).toPhpInt()).toBe(3L)
            expect(PhpValue.fromAny(4.toShort()).toPhpInt()).toBe(4L)
            expect(PhpValue.fromAny(mapOf(1 to "x")) is PhpValue.PhpArray).toBe(true)
        }
    }

    describe("PhpContext frames, scopes, operators, properties, method/callable dispatch, include/eval/shutdown, and cleanup") {
        it("covers deep frames (>64), lazy frameRawArgs materialization, caller vars, globals, static vars, and operators") {
            val engine = PhpEngine()
            val stdoutLog = mutableListOf<String>()
            val stderrLog = mutableListOf<String>()
            val sg = Superglobals(
                server = mapOf("argv" to PhpValue.PhpArray.listOf(PhpValue.PhpString.fromString("script.php"), PhpValue.PhpString.fromString("--v"))),
                cookie = mapOf("c1" to "hello+world%21%ZZ")
            )
            val ctx = engine.createContext(
                superglobals = sg,
                errorReporting = PhpError.E_ALL and PhpError.E_NOTICE.inv(),
                iniOverrides = mapOf("custom_ini" to "val1"),
                stdoutSink = { stdoutLog.add(it) },
                stderrSink = { stderrLog.add(it) }
            )
            expect(ctx.vars["argc"]?.get()?.toPhpInt()).toBe(2L)
            expect(sg.cookieArray["c1"]?.toPhpString()).toBe("hello world!%ZZ")
            expect(ctx.ini.get("custom_ini")).toBe("val1")
            ctx.ini.set("custom_ini", "val2")
            expect(ctx.ini.restore("custom_ini")).toBe(true)
            expect(ctx.ini.get("custom_ini")).toBe("val1")
            expect(ctx.ini.restore("missing_ini")).toBe(false)
            expect(ctx.ini.getDefault("custom_ini")).toBe("val1")
            expect(ctx.ini.snapshot()["custom_ini"]).toBe("val1")

            // Push 70 lightweight frames to trigger growFrameArrays(d * 2)
            val meta = PhpFrameMetadata("test\$\$fn", originalFunctionName = "fn", filePath = "a.php")
            for (i in 0 until 70) {
                ctx.pushLightweightFrameDeferred(meta, line = i + 1, rawArgs = listOf(PhpLiteralCell(PhpValue.PhpInt.of(i.toLong()))))
            }
            expect(ctx.frameDepth).toBe(70)
            expect(ctx.getCurrentFunctionArgCount()).toBe(1)
            expect(ctx.getCurrentFunctionArg(0)?.toPhpInt()).toBe(69L)
            expect(ctx.getCurrentFunctionArgs().size).toBe(1)
            expect(ctx.getCallerFunctionArgCount()).toBe(1)
            expect(ctx.getCallerFunctionArg(0)?.toPhpInt()).toBe(68L)
            expect(ctx.getCallerFunctionArgs().size).toBe(1)

            // Snapshot trace materializes frameRawArgs lazily
            val snap = ctx.snapshotTrace(options = 1, limit = 3)
            expect(snap.isMaterialized).toBe(false)
            val arr = snap.toPhpArray()
            expect(arr.size).toBe(3)
            expect((arr[0] as PhpValue.PhpArray)["args"]?.let { (it as PhpValue.PhpArray)[0]?.toPhpInt() }).toBe(69L)
            expect(snap.formatTraceAsString("Exception", "trace", "a.php", 70).contains("fn()")).toBe(true)

            for (i in 0 until 70) ctx.popLightweightFrame()
            expect(ctx.frameDepth).toBe(0)

            // Scopes, caller vars, bindGlobal, initStaticVar, bindArg, unsetVar, GLOBALS
            val outer = ctx.pushScope("outer", "f.php", 10, args = listOf(PhpLiteralCell(PhpValue.PhpInt.of(5)), PhpLiteralCell(PhpValue.PhpInt.of(6))), argOffset = 1)
            expect(outer.callArgs.size).toBe(1)
            expect(outer.toStackFrame().args.first().toPhpInt()).toBe(6L)
            ctx.setVar("localOnly", PhpValue.PhpString.fromString("v"))
            expect(ctx.hasVar("localOnly")).toBe(true)
            ctx.bindGlobal("gVar").set(PhpValue.PhpInt.of(123))
            ctx.initStaticVar("outer", "counter", PhpValue.PhpInt.ONE)

            val inner = ctx.pushScope("inner", "f.php", 20)
            expect(ctx.hasCallerVar("localOnly")).toBe(true)
            expect(ctx.getCallerVar("localOnly").toPhpString()).toBe("v")
            ctx.setCallerVar("localOnly", PhpValue.PhpString.fromString("v2"))
            expect(ctx.getCallerVar("localOnly").toPhpString()).toBe("v2")
            val byRefCell = PhpVariableCell(PhpValue.PhpInt.of(9))
            ctx.setCallerVarRef("refVar", byRefCell)
            expect(ctx.getCallerVar("refVar").toPhpInt()).toBe(9L)
            ctx.bindArg("p", PhpLiteralCell(PhpValue.PhpInt.of(77)), byReference = false)
            expect(ctx.getVar("p").toPhpInt()).toBe(77L)
            ctx.unsetVar("p")
            expect(ctx.hasVar("p")).toBe(false)
            expect(ctx.getGlobalsArray()["gVar"]?.toPhpInt()).toBe(123L)
            ctx.popScope()
            ctx.popScope()

            // Constants & operators
            expect(ctx.defineConstant("App\\MY_CONST", PhpValue.PhpInt.of(42))).toBe(true)
            expect(ctx.defineConstant("App\\MY_CONST", PhpValue.PhpInt.of(43))).toBe(false)
            expect(ctx.defineConstant("", PhpValue.PhpInt.ZERO)).toBe(false)
            expect(ctx.getConstant("App\\MY_CONST")?.toPhpInt()).toBe(42L)
            expect(ctx.hasConstant("App\\MY_CONST")).toBe(true)

            expect(ctx.add(PhpValue.PhpFloat(1.5), PhpValue.PhpFloat(2.5)).toPhpFloat()).toBe(4.0)
            expect((ctx.add(PhpValue.PhpArray.listOf(PhpValue.PhpInt.of(1)), PhpValue.PhpArray.assocOf("a" to PhpValue.PhpInt.of(2))) as PhpValue.PhpArray).size).toBe(2)
            val badAdd = try { ctx.add(PhpValue.PhpArray(), PhpValue.PhpInt.ONE); false } catch (_: PhpTypeError) { true }
            expect(badAdd).toBe(true)
            expect(ctx.subtract(PhpValue.PhpFloat(5.0), PhpValue.PhpInt.of(2)).toPhpFloat()).toBe(3.0)
            expect(ctx.multiply(PhpValue.PhpString.fromString("3"), PhpValue.PhpInt.of(4)).toPhpInt()).toBe(12L)
            expect(ctx.divide(PhpValue.PhpInt.of(Long.MIN_VALUE), PhpValue.PhpInt.of(-1L)) is PhpValue.PhpFloat).toBe(true)
            expect(ctx.divide(PhpValue.PhpInt.of(5), PhpValue.PhpInt.of(2)).toPhpFloat()).toBe(2.5)
            val divZero = try { ctx.divide(PhpValue.PhpInt.ONE, PhpValue.PhpInt.ZERO); false } catch (_: PhpError) { true }
            expect(divZero).toBe(true)
            val modZero = try { ctx.modulo(PhpValue.PhpInt.ONE, PhpValue.PhpInt.ZERO); false } catch (_: PhpError) { true }
            expect(modZero).toBe(true)
            expect(ctx.modulo(PhpValue.PhpInt.of(Long.MIN_VALUE), PhpValue.PhpInt.of(-1L)).toPhpInt()).toBe(0L)
            expect(ctx.pow(PhpValue.PhpInt.of(2), PhpValue.PhpInt.of(3)).toPhpInt()).toBe(8L)
            expect(ctx.pow(PhpValue.PhpInt.of(2), PhpValue.PhpInt.of(-1)).toPhpFloat()).toBe(0.5)
            expect(ctx.concat(PhpValue.PhpString.EMPTY, PhpValue.PhpInt.of(9)).toPhpString()).toBe("9")
            expect(ctx.concat(PhpValue.PhpInt.of(9), PhpValue.PhpString.EMPTY).toPhpString()).toBe("9")
            expect(ctx.notEquals(PhpValue.PhpInt.ONE, PhpValue.PhpInt.ZERO)).toBe(true)
            expect(ctx.identical(PhpValue.PhpInt.ONE, PhpValue.PhpInt.ONE)).toBe(true)
            expect(ctx.notIdentical(PhpValue.PhpInt.ONE, PhpValue.PhpString.fromString("1"))).toBe(true)
            expect(ctx.spaceship(PhpValue.PhpInt.ONE, PhpValue.PhpInt.of(2))).toBe(-1)
            expect(ctx.lessThan(PhpValue.PhpInt.ONE, PhpValue.PhpInt.of(2))).toBe(true)
            expect(ctx.lessOrEqual(PhpValue.PhpInt.ONE, PhpValue.PhpInt.ONE)).toBe(true)
            expect(ctx.greaterThan(PhpValue.PhpInt.of(2), PhpValue.PhpInt.ONE)).toBe(true)
            expect(ctx.greaterOrEqual(PhpValue.PhpInt.of(2), PhpValue.PhpInt.of(2))).toBe(true)
            expect(ctx.isset({ throw PhpWarning("w") })).toBe(false)
            expect(ctx.empty({ throw PhpNotice("n") })).toBe(true)

            // Output & stderr (use fresh context whose headers have not been flushed by earlier warnings)
            var flushedStatus = 0
            engine.createContext(stdoutSink = { stdoutLog.add(it) }, stderrSink = { stderrLog.add(it) }).use { hdrCtx ->
                hdrCtx.internalVars["onFlushHeaders"] = { code: Int, _: List<PhpResponse.HeaderEntry> -> flushedStatus = code }
                hdrCtx.echoPreencodedBytes("hi".encodeToByteArray())
                expect(flushedStatus).toBe(200)
                hdrCtx.writeStderr("err-line")
                expect(stderrLog).toEqual(listOf("err-line"))
                expect(hdrCtx.outputBytes().decodeToString()).toBe("hi")
                hdrCtx.outputText = "reset"
                expect(hdrCtx.outputText).toBe("reset")
            }
            expect(ctx.getDebugType(PhpValue.PhpNull)).toBe("null")
            expect(ctx.getDebugType(PhpValue.PhpClosure { _, _ -> PhpValue.PhpNull })).toBe("Closure")
            ctx.close()
        }

        it("covers callCallable/isCallable, property hooks/magic, enum/static dispatch, include/require/eval unwind, and shutdown") {
            val tempDir = KNodeFs.mkdtempSync(KNodePath.join(KNodeOs.tmpdir(), "kphp_core_"))
            try {
                val phpFile = KNodePath.join(tempDir, "inc.php")
                KNodeFs.writeTextFileSync(phpFile, "<?php return 123;")

                val engine = PhpEngine()
                val cls = PhpClassMeta(
                    name = "App\\Svc",
                    ownConstants = linkedMapOf("VER" to PhpConstantMeta("VER", PhpValue.PhpInt.of(7))),
                    ownProperties = linkedMapOf(
                        "count" to PhpPropertyMeta("count", PhpVisibility.PUBLIC, isStatic = true, defaultValue = PhpValue.PhpInt.of(10)),
                        "val" to PhpPropertyMeta("val", PhpVisibility.PUBLIC, defaultValue = PhpValue.PhpInt.of(5))
                    ),
                    ownMethods = linkedMapOf(
                        "__call" to PhpMethodMeta("__call", PhpVisibility.PUBLIC) { _, _, args ->
                            PhpValue.PhpString.fromString("dyn:${args[0].get().toPhpString()}")
                        },
                        "__callstatic" to PhpMethodMeta("__callStatic", PhpVisibility.PUBLIC, isStatic = true) { _, _, args ->
                            PhpValue.PhpString.fromString("stat:${args[0].get().toPhpString()}")
                        },
                        "__isset" to PhpMethodMeta("__isset", PhpVisibility.PUBLIC) { _, _, _ -> PhpValue.PhpBool.TRUE },
                        "__unset" to PhpMethodMeta("__unset", PhpVisibility.PUBLIC) { _, self, args ->
                            self?.writePropertyRaw("unsetCalled", args[0].get())
                            PhpValue.PhpNull
                        },
                        "ping" to PhpMethodMeta("ping", PhpVisibility.PUBLIC, isStatic = true) { _, _, _ ->
                            PhpValue.PhpString.fromString("pong")
                        }
                    )
                )
                engine.registerClass(cls)
                val enumMeta = PhpEnumMeta(
                    name = "App\\Color",
                    backingType = "string",
                    constants = linkedMapOf("DESC" to PhpConstantMeta("DESC", PhpValue.PhpString.fromString("rgb"))),
                    methods = linkedMapOf(
                        "label" to PhpMethodMeta("label", PhpVisibility.PUBLIC) { _, self, _ ->
                            self?.readPropertyRaw("name") ?: PhpValue.PhpString.EMPTY
                        },
                        "allCount" to PhpMethodMeta("allCount", PhpVisibility.PUBLIC, isStatic = true) { _, _, _ ->
                            PhpValue.PhpInt.of(1L)
                        }
                    )
                )
                val red = enumMeta.addCase("RED", PhpValue.PhpString.fromString("red"))
                engine.registerEnum(enumMeta)

                val ctx = engine.createContext(cwd = tempDir)
                ctx.fileExecutor = { _, _ -> PhpValue.PhpInt.of(123) }
                ctx.codeExecutor = { c, code, _ ->
                    if (code == "throw") throw PhpException("eval-boom")
                    if (code == "exit") throw PhpExitSignal(PhpValue.PhpInt.of(9))
                    c.echo("eval-ok")
                    PhpValue.PhpInt.of(55)
                }

                val inst = ctx.createObject("App\\Svc")
                expect(ctx.callCallable(PhpValue.PhpString.fromString("App\\Svc::ping")).toPhpString()).toBe("pong")
                expect(ctx.callCallable(PhpValue.PhpString.fromString("App\\Svc::missingStatic")).toPhpString()).toBe("stat:missingStatic")
                expect(ctx.callCallable(PhpValue.PhpArray.listOf(PhpValue.PhpString.fromString("App\\Svc"), PhpValue.PhpString.fromString("ping"))).toPhpString()).toBe("pong")
                expect(ctx.callCallable(PhpValue.PhpArray.listOf(inst, PhpValue.PhpString.fromString("dynCall"))).toPhpString()).toBe("dyn:dynCall")
                expect(ctx.isCallable(PhpValue.PhpString.fromString("App\\Svc::ping"))).toBe(true)
                expect(ctx.isCallable(PhpValue.PhpString.fromString("strlen"))).toBe(true)
                expect(ctx.isCallable(PhpValue.PhpArray.listOf(PhpValue.PhpString.fromString("App\\Svc"), PhpValue.PhpString.fromString("ping")))).toBe(true)
                expect(ctx.isCallable(PhpValue.PhpArray.listOf(inst, PhpValue.PhpString.fromString("any")))).toBe(true)
                expect(ctx.isCallable(PhpValue.PhpInt.ONE)).toBe(false)

                expect(ctx.getClassConstant(inst, "VER").toPhpInt()).toBe(7L)
                expect(ctx.getClassConstant(red, "DESC").toPhpString()).toBe("rgb")
                expect(ctx.getClassConstant(PhpValue.PhpString.fromString("App\\Color"), "DESC").toPhpString()).toBe("rgb")
                expect(ctx.getStaticProperty("App\\Svc", "\$count").toPhpInt()).toBe(10L)
                ctx.setStaticProperty("App\\Svc", "count", PhpValue.PhpInt.of(20))
                expect(ctx.getStaticProperty("App\\Svc", "count").toPhpInt()).toBe(20L)

                expect(ctx.callMethod(red, "label").toPhpString()).toBe("RED")
                expect(ctx.callStaticMethod("App\\Color", "allCount").toPhpInt()).toBe(1L)
                expect((ctx.callStaticMethod("App\\Color", "cases") as PhpValue.PhpArray).size).toBe(1)
                expect(ctx.callStaticMethod("App\\Color", "from", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("red"))))).toBe(red)
                expect(ctx.callStaticMethod("App\\Color", "tryFrom", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("none"))))).toBe(PhpValue.PhpNull)

                expect(ctx.isInstanceOf(red, "BackedEnum")).toBe(true)
                expect(ctx.isInstanceOf(PhpValue.PhpClosure { _, _ -> PhpValue.PhpNull }, "Closure")).toBe(true)
                expect(ctx.isInstanceOf(PhpValue.PhpGenerator(ctx) { PhpValue.PhpNull }, "Traversable")).toBe(true)
                expect(ctx.isInstanceOf(PhpValue.PhpFiber(ctx) { PhpValue.PhpNull }, "Fiber")).toBe(true)
                expect((ctx.cloneObject(PhpValue.PhpArray.listOf(PhpValue.PhpInt.ONE)) as PhpValue.PhpArray).size).toBe(1)
                expect(ctx.issetProperty(inst, "magicMissing")).toBe(true)
                ctx.unsetProperty(inst, "magicMissing")
                expect(inst.readPropertyRaw("unsetCalled")?.toPhpString()).toBe("magicMissing")
                val propRef = ctx.getPropertyRef(PhpLiteralCell(inst), "val")
                propRef.set(PhpValue.PhpInt.of(99))
                expect(ctx.getProperty(inst, "val").toPhpInt()).toBe(99L)

                // include / includeOnce / require / requireOnce / eval + executionDepth unwind on throw
                expect(ctx.include("inc.php").toPhpInt()).toBe(123L)
                expect(ctx.includeOnce("inc.php").isTruthy()).toBe(true)
                expect(ctx.include("missing.php").isTruthy()).toBe(false)
                expect(ctx.require("inc.php").toPhpInt()).toBe(123L)
                expect(ctx.requireOnce("inc.php").isTruthy()).toBe(true)
                expect(ctx.eval("ok").toPhpInt()).toBe(55L)
                expect(ctx.eval("exit").toPhpInt()).toBe(9L)
                val evalThrew = try { ctx.eval("throw"); false } catch (_: PhpException) { true }
                expect(evalThrew).toBe(true)
                expect(ctx.executionDepth).toBe(0)

                // Shutdown hooks and request scope cleanup
                var scopeClosed = false
                val reqScope = AutoCloseable { scopeClosed = true }
                ctx.registerRequestScope(reqScope)
                ctx.unregisterRequestScope(reqScope)
                ctx.registerRequestScope(reqScope)
                var shutdownRan = false
                ctx.registerShutdownFunction(PhpValue.PhpClosure { _, _ ->
                    shutdownRan = true
                    PhpValue.PhpNull
                })
                ctx.runShutdownFunctions()
                expect(shutdownRan).toBe(true)
                ctx.close()
                expect(scopeClosed).toBe(true)
            } finally {
                KNodeFs.rmSync(tempDir, KNodeFsRmOptions(recursive = true, force = true))
            }
        }
    }

    describe("PhpEngine configVersion, shutdown hooks, scopes, invalidation listeners, compileConfig, and close") {
        it("increments configVersion, invokes shutdown hooks LIFO, resolves classes, and aggregates close errors") {
            val hookOrder = mutableListOf<String>()
            var scopeClosed = 0
            val ext = object : PhpExtension() {
                override val name: String = "TestExt"
                override val version: String = "1.2.3"
                override fun onInit(engine: PhpEngine) {
                    registerConstant("TEST_EXT_C", PhpValue.PhpInt.of(1))
                }
                override fun onClose(engine: PhpEngine) {
                    hookOrder.add("ext")
                }
            }
            val engine = PhpEngine(
                extensions = listOf(ext),
                extraConstants = mapOf("EXTRA_C" to PhpValue.PhpArray.listOf(PhpValue.PhpInt.of(9))),
                extraFunctions = mapOf("extra_fn" to PhpFunction("extra_fn") { _, _ -> PhpValue.PhpNull }),
                extraClasses = mapOf("ExtraCls" to PhpClassMeta("ExtraCls"))
            )
            val v0 = engine.configVersion
            engine.registerConstants(mapOf("C1" to PhpValue.PhpInt.ONE, "C2" to PhpValue.PhpInt.ZERO))
            engine.registerFunctions(listOf(PhpFunction("fn_a") { _, _ -> PhpValue.PhpNull }))
            engine.withAstOptimizer("fn_a") { _, _ -> PhpOptResult.Value(PhpCompileTimeValue.IntVal(1)) }
            engine.withAstOptimizer("fn_new") { _, _ -> PhpOptResult.Value(PhpCompileTimeValue.IntVal(2)) }
            engine.registerClasses(listOf(PhpClassMeta("Ns\\SubCls")))
            engine.registerTrait(PhpTraitMeta("Ns\\MyTrait"))
            engine.registerEnum(PhpEnumMeta("Ns\\MyEnum"))
            engine.registerIniDefault("my_default", "abc")
            expect(engine.configVersion > v0).toBe(true)

            val s1 = AutoCloseable { scopeClosed++; hookOrder.add("scope1") }
            val s2 = AutoCloseable { scopeClosed++; hookOrder.add("scope2") }
            engine.registerEngineScope("k1", s1)
            engine.registerEngineScope("k1", s2) // closes s1
            expect(engine.getEngineScope("k1") === s2).toBe(true)
            expect(engine.evictEngineScope("k1")).toBe(true)
            expect(engine.evictEngineScope("missing")).toBe(false)
            expect(scopeClosed).toBe(2)

            val changed = mutableListOf<String>()
            val listener: (Collection<String>) -> Unit = { changed.addAll(it) }
            engine.addFileInvalidationListener(listener)
            engine.invalidateFiles(listOf("/a.php"))
            engine.removeFileInvalidationListener(listener)
            engine.invalidateFiles(listOf("/b.php"))
            expect(changed).toEqual(listOf("/a.php"))

            engine.registerClassResolver { ctx, orig ->
                if (orig == "LazyCls") {
                    ctx.classes["lazycls"] = PhpClassMeta("LazyCls")
                }
            }
            val ctx = engine.createContext()
            expect(engine.resolveClass("SubCls", ctx)?.name).toBe("Ns\\SubCls")
            expect(engine.resolveClass("LazyCls", ctx)?.name).toBe("LazyCls")
            expect(engine.resolveClass("MissingCls", ctx)).toBeNull()

            expect(engine.getConfigurationSha1().length).toBe(40)
            val cc = engine.toCompileConfig()
            expect(cc.builtinClasses.contains("extracls")).toBe(true)
            expect(cc.builtinTraits.contains("ns\$\$mytrait")).toBe(true)
            expect(cc.builtinEnums.contains("ns\$\$myenum")).toBe(true)

            val cancelHandle = engine.registerShutdownHook { hookOrder.add("canceled") }
            cancelHandle.close()
            engine.registerShutdownHook { hookOrder.add("hook1") }
            engine.registerShutdownHook { hookOrder.add("hook2") }
            engine.close()
            expect(hookOrder).toEqual(listOf("scope1", "scope2", "ext", "hook2", "hook1"))
        }
    }

    describe("PhpResponse, OutputBufferStack/Stdlib, PhpTraitComposer, PhpArrayOffsetRef, ErrorHandlingStdlib, Exceptions, and KphpAsyncBridge") {
        it("rejects CR/LF/NUL in PhpResponse headers/cookies and formats HTTP dates and cookies") {
            val resp = PhpResponse(hasServerResponseHandler = true)
            resp.setHeader("Location", "/next")
            expect(resp.statusCode).toBe(302)
            resp.setHeader("X-Multi", "1", replace = false)
            resp.setHeader("X-Multi", "2", replace = false)
            expect(resp.getHeader("X-Multi")).toBe("2")
            resp.removeHeader("X-Multi")
            expect(resp.getHeader("X-Multi")).toBeNull()
            resp.removeHeader(null)
            expect(resp.headers.isEmpty()).toBe(true)

            resp.setCookie("raw_c", "v 1", expires = 1_700_000_000L, path = "/", domain = "example.com", secure = true, httponly = true, raw = false, samesite = "Lax")
            val cookieHeader = resp.getHeader("Set-Cookie") ?: ""
            expect(cookieHeader.contains("raw_c=v%201")).toBe(true)
            expect(cookieHeader.contains("; expires=")).toBe(true)
            expect(cookieHeader.contains("; path=/")).toBe(true)
            expect(cookieHeader.contains("; domain=example.com")).toBe(true)
            expect(cookieHeader.contains("; secure")).toBe(true)
            expect(cookieHeader.contains("; HttpOnly")).toBe(true)
            expect(cookieHeader.contains("; SameSite=Lax")).toBe(true)
            expect(PhpResponse.formatHttpDate(-86400L).contains("1969")).toBe(true)

            val headerCrRejected = try { resp.setHeader("X-Bad\r\n", "v"); false } catch (_: PhpValueError) { true }
            val headerNulRejected = try { resp.setHeader("X-Ok", "v\u0000"); false } catch (_: PhpValueError) { true }
            val cookieLfRejected = try { resp.setCookie("c", "v\n"); false } catch (_: PhpValueError) { true }
            expect(headerCrRejected).toBe(true)
            expect(headerNulRejected).toBe(true)
            expect(cookieLfRejected).toBe(true)

            resp.markHeadersSent("a.php", 12)
            resp.setHeader("After", "nope")
            resp.removeHeader("Set-Cookie")
            resp.setCookie("after", "nope")
            expect(resp.getHeader("After")).toBeNull()
        }

        it("covers OutputBufferStack and OutputBufferStdlib chunking, flush, clean, status, and callbacks") {
            val ctx = PhpEngine().createContext()
            expect(ctx.callFunction("ob_get_contents").isTruthy()).toBe(false)
            expect(ctx.callFunction("ob_get_length").isTruthy()).toBe(false)
            expect(ctx.callFunction("ob_get_flush").isTruthy()).toBe(false)
            expect(ctx.callFunction("ob_flush").isTruthy()).toBe(false)
            expect(ctx.callFunction("ob_end_flush").isTruthy()).toBe(false)
            expect(ctx.callFunction("ob_end_clean").isTruthy()).toBe(false)
            expect(ctx.callFunction("ob_clean").isTruthy()).toBe(false)
            expect((ctx.callFunction("ob_get_status") as PhpValue.PhpArray).size).toBe(0)

            val filter = PhpValue.PhpClosure(name = "upper") { _, args ->
                PhpValue.PhpString.fromString(args[0].get().toPhpString().uppercase())
            }
            ctx.callFunction("ob_start", listOf(PhpLiteralCell(filter), PhpLiteralCell(PhpValue.PhpInt.of(4L))))
            ctx.echo("ab")
            expect(ctx.callFunction("ob_get_contents").toPhpString()).toBe("ab")
            expect(ctx.callFunction("ob_get_length").toPhpInt()).toBe(2L)
            ctx.echo("cd") // triggers chunkSize=4 flush to stdout
            expect(ctx.outputText).toBe("ABCD")

            ctx.echo("ef")
            expect(ctx.callFunction("ob_clean").isTruthy()).toBe(true)
            expect(ctx.callFunction("ob_get_length").toPhpInt()).toBe(0L)
            ctx.echo("gh")
            expect(ctx.callFunction("ob_flush").isTruthy()).toBe(true)
            expect(ctx.outputText).toBe("ABCDGH")
            ctx.echo("ij")
            expect(ctx.callFunction("ob_get_flush").toPhpString()).toBe("IJ")
            expect(ctx.outputText).toBe("ABCDGHIJ")

            ctx.callFunction("ob_start")
            ctx.echo("drop")
            expect(ctx.callFunction("ob_end_clean").isTruthy()).toBe(true)

            ctx.callFunction("ob_start")
            ctx.echo("keep")
            expect((ctx.callFunction("ob_list_handlers") as PhpValue.PhpArray).size).toBe(1)
            expect((ctx.callFunction("ob_get_status", listOf(PhpLiteralCell(PhpValue.PhpBool.TRUE))) as PhpValue.PhpArray).size).toBe(1)
            ctx.callFunction("ob_end_flush")
            ctx.callFunction("ob_implicit_flush", listOf(PhpLiteralCell(PhpValue.PhpBool.TRUE)))
            ctx.callFunction("flush")
            expect(ctx.outputBuffer.implicitFlush).toBe(true)
        }

        it("covers PhpTraitComposer insteadof, as alias/visibility, nested traits, and collision/circular errors") {
            val tBase = PhpTraitMeta(
                name = "App\\TBase",
                methods = mapOf("greet" to PhpMethodMeta("greet", PhpVisibility.PUBLIC) { _, _, _ -> PhpValue.PhpString.fromString("base") })
            )
            val tA = PhpTraitMeta(
                name = "App\\TA",
                usedTraits = listOf(tBase),
                constants = mapOf("K" to PhpConstantMeta("K", PhpValue.PhpInt.ONE, declaringClassName = "App\\TA")),
                properties = mapOf("p" to PhpPropertyMeta("p", PhpVisibility.PUBLIC, defaultValue = PhpValue.PhpInt.ONE, declaringClassName = "App\\TA")),
                methods = mapOf("dup" to PhpMethodMeta("dup", PhpVisibility.PUBLIC) { _, _, _ -> PhpValue.PhpString.fromString("A") })
            )
            val tB = PhpTraitMeta(
                name = "App\\TB",
                methods = mapOf("dup" to PhpMethodMeta("dup", PhpVisibility.PUBLIC) { _, _, _ -> PhpValue.PhpString.fromString("B") })
            )
            val composed = PhpTraitComposer.compose(
                hostName = "Host",
                traits = listOf(tA, tB),
                adaptations = listOf(
                    PhpTraitAdaptation.InsteadOf("App\\TA", "dup", listOf("App\\TB")),
                    PhpTraitAdaptation.Alias("App\\TB", "dup", alias = "dupB", newVisibility = PhpVisibility.PROTECTED)
                ),
                ownMethods = emptyMap(),
                ownProperties = emptyMap(),
                ownConstants = emptyMap()
            )
            expect(composed.methods.containsKey("greet")).toBe(true)
            expect(composed.methods["dupb"]?.visibility).toBe(PhpVisibility.PROTECTED)

            val collision = try {
                PhpTraitComposer.compose("Host", listOf(tA, tB), emptyList(), emptyMap(), emptyMap(), emptyMap())
                false
            } catch (_: PhpFatalError) { true }
            expect(collision).toBe(true)

            val circ = PhpTraitMeta("Circ", usedTraits = emptyList())
            val circVisited = mutableSetOf(circ.registryName)
            val circErr = try { PhpTraitComposer.flattenTrait(circ, circVisited); false } catch (_: PhpFatalError) { true }
            expect(circErr).toBe(true)

            val badProp = PhpTraitMeta("BadProp", properties = mapOf("p" to PhpPropertyMeta("p", PhpVisibility.PRIVATE, defaultValue = PhpValue.PhpInt.of(9), declaringClassName = "BadProp")))
            val propErr = try {
                PhpTraitComposer.compose("Host", listOf(tA, badProp), emptyList(), emptyMap(), emptyMap(), emptyMap())
                false
            } catch (_: PhpFatalError) { true }
            expect(propErr).toBe(true)

            val badConst = PhpTraitMeta("BadConst", constants = mapOf("K" to PhpConstantMeta("K", PhpValue.PhpInt.of(9), declaringClassName = "BadConst")))
            val constErr = try {
                PhpTraitComposer.compose("Host", listOf(tA, badConst), emptyList(), emptyMap(), emptyMap(), emptyMap())
                false
            } catch (_: PhpFatalError) { true }
            expect(constErr).toBe(true)
        }

        it("covers PhpArrayOffsetRef, ErrorHandlingStdlib, all PHP exception classes, PhpIdentifiers, and KphpAsyncBridge") {
            val engine = PhpEngine()
            val ctx = engine.createContext()

            // PhpArrayOffsetRef on string, bool, null, ArrayAccess
            val strCell = PhpVariableCell(PhpValue.PhpString.fromString("ab"))
            val strOff = PhpArrayOffsetRef(ctx, strCell, PhpValue.PhpInt.of(4))
            strOff.set(PhpValue.PhpString.fromString("Z"))
            expect(strCell.get().toPhpString()).toBe("ab  Z")
            expect(PhpArrayOffsetRef(ctx, strCell, PhpValue.PhpInt.of(4)).get().toPhpString()).toBe("Z")
            expect(PhpArrayOffsetRef(ctx, strCell, PhpValue.PhpInt.of(99)).get().toPhpString()).toBe("")
            val strAppendErr = try { PhpArrayOffsetRef(ctx, strCell, null).set(PhpValue.PhpString.fromString("x")); false } catch (_: PhpError) { true }
            expect(strAppendErr).toBe(true)

            val aaCls = PhpClassMeta(
                name = "MyAA",
                interfaces = listOf(engine.interfaces[PhpProtocolNames.ARRAY_ACCESS]!!),
                ownMethods = mapOf(
                    "offsetexists" to PhpMethodMeta("offsetExists", PhpVisibility.PUBLIC) { _, _, _ -> PhpValue.PhpBool.TRUE },
                    "offsetget" to PhpMethodMeta("offsetGet", PhpVisibility.PUBLIC) { _, _, args -> args[0].get() },
                    "offsetset" to PhpMethodMeta("offsetSet", PhpVisibility.PUBLIC) { _, self, args ->
                        self?.writePropertyRaw("last", args[1].get())
                        PhpValue.PhpNull
                    },
                    "offsetunset" to PhpMethodMeta("offsetUnset", PhpVisibility.PUBLIC) { _, self, _ ->
                        self?.writePropertyRaw("unsetDone", PhpValue.PhpBool.TRUE)
                        PhpValue.PhpNull
                    }
                )
            )
            val aaObj = aaCls.instantiate(ctx)
            val aaRef = PhpArrayOffsetRef(ctx, PhpLiteralCell(aaObj), PhpValue.PhpString.fromString("k"))
            expect(aaRef.isset()).toBe(true)
            expect(aaRef.get().toPhpString()).toBe("k")
            aaRef.set(PhpValue.PhpInt.of(5))
            expect(aaObj.readPropertyRaw("last")?.toPhpInt()).toBe(5L)
            aaRef.unset()
            expect(aaObj.readPropertyRaw("unsetDone")?.isTruthy()).toBe(true)

            // ErrorHandlingStdlib
            ctx.callFunction("set_exception_handler", listOf(PhpLiteralCell(PhpValue.PhpClosure { _, _ -> PhpValue.PhpNull })))
            ctx.callFunction("restore_exception_handler")
            ctx.callFunction("user_error", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("uerr"))))
            expect((ctx.callFunction("error_get_last") as PhpValue.PhpArray)["message"]?.toPhpString()).toBe("uerr")
            ctx.callFunction("error_clear_last")
            expect(ctx.callFunction("error_get_last")).toBe(PhpValue.PhpNull)
            val prevRep = ctx.callFunction("error_reporting", listOf(PhpLiteralCell(PhpValue.PhpInt.of(PhpError.E_WARNING.toLong())))).toPhpInt()
            expect(prevRep).toBe(PhpError.E_ALL.toLong())

            val phpErrEx = ctx.createObject(
                "ErrorException",
                listOf(
                    PhpLiteralCell(PhpValue.PhpString.fromString("bad")),
                    PhpLiteralCell(PhpValue.PhpInt.of(12)),
                    PhpLiteralCell(PhpValue.PhpInt.of(PhpError.E_USER_WARNING.toLong())),
                    PhpLiteralCell(PhpValue.PhpString.fromString("x.php")),
                    PhpLiteralCell(PhpValue.PhpInt.of(42))
                )
            )
            expect(ctx.callMethod(phpErrEx, "getMessage").toPhpString()).toBe("bad")
            expect(ctx.callMethod(phpErrEx, "getCode").toPhpInt()).toBe(12L)
            expect(ctx.callMethod(phpErrEx, "getSeverity").toPhpInt()).toBe(PhpError.E_USER_WARNING.toLong())
            expect(ctx.callMethod(phpErrEx, "getFile").toPhpString()).toBe("x.php")
            expect(ctx.callMethod(phpErrEx, "getLine").toPhpInt()).toBe(42L)
            expect(ctx.callMethod(phpErrEx, "getPrevious")).toBe(PhpValue.PhpNull)
            expect(ctx.callMethod(phpErrEx, "getTrace") is PhpValue.PhpArray).toBe(true)
            expect(ctx.callMethod(phpErrEx, "getTraceAsString").toPhpString().contains("ErrorException: bad")).toBe(true)
            expect(phpErrEx.toPhpString(ctx).contains("ErrorException: bad")).toBe(true)

            // Kotlin exception classes + PhpThrowable + PhpExitSignal
            val exList: List<PhpThrowable> = listOf(
                PhpWarning("w"),
                PhpError("e"),
                PhpFatalError("f"),
                PhpNotice("n"),
                PhpParseError("p"),
                PhpTypeError("t"),
                PhpValueError("v"),
                ErrorException("ee"),
                InvalidArgumentException("ia"),
                BadFunctionCallException("bfc"),
                BadMethodCallException("bmc"),
                DomainException("d"),
                LengthException("l"),
                LogicException("lg"),
                OutOfBoundsException("oob"),
                OutOfRangeException("oor"),
                OverflowException("ov"),
                RangeException("r"),
                UnderflowException("uf"),
                UnexpectedValueException("uv"),
                RuntimeException("rt"),
                PhpException("ex"),
                PhpExitSignal(PhpValue.PhpBool.FALSE)
            )
            for (ex in exList) {
                expect(ex.phpClassName.isNotEmpty()).toBe(true)
                expect(ex.toString().contains(ex.phpClassName)).toBe(true)
                expect(ex.toPhpTraceArray().size).toBe(0)
            }
            expect(PhpExitSignal(PhpValue.PhpString.fromString("12")).exitCode).toBe(12)
            expect(PhpExitSignal(PhpValue.PhpNull).exitCode).toBe(0)
            val wrapped = PhpThrowable.wrapHostThrowable(IllegalStateException("wrapped"))
            expect(wrapped is PhpFatalError).toBe(true)
            expect(wrapped.phpClassName).toBe("Error")

            // PhpIdentifiers
            expect(PhpIdentifiers.normalizeConstantName("\\FOO")).toBe("FOO")
            expect(PhpIdentifiers.normalizeConstantName("\\\\")).toBe("")
            expect(PhpIdentifiers.normalizeConstantName("ns\$\$BAR")).toBe("ns\$\$BAR")
            expect(PhpIdentifiers.encodeMethodName("run", isStatic = true)).toBe("static\$run")
            expect(PhpIdentifiers.decodeMethodName("static\$run")).toBe("run")
            expect(PhpIdentifiers.encodePropertyName("\$foo")).toBe("\$foo")
            expect(PhpIdentifiers.decodePropertyName("\$foo")).toBe("foo")
            expect(PhpIdentifiers.isEncodedMethodKey("\$24")).toBe(true)
            expect(PhpIdentifiers.encodeIdentifier("a😀b").startsWith("a\$")).toBe(true)

            // KphpAsyncBridge: resolve, reject, timeout
            val resolved = KphpAsyncBridge.awaitPromise(KNodePromise<String> { resolve, _ -> resolve("ok") })
            expect(resolved).toBe("ok")
            val rejected = try {
                KphpAsyncBridge.awaitPromise(KNodePromise<String> { _, reject -> reject(IllegalArgumentException("bad-promise")) })
                false
            } catch (e: IllegalArgumentException) {
                e.message == "bad-promise"
            }
            expect(rejected).toBe(true)
            val timedOut = try {
                KphpAsyncBridge.awaitPromise(KNodePromise<String> { _, _ -> }, timeoutMs = 10L)
                false
            } catch (e: KNodeException) {
                e.code == "ETIMEDOUT"
            }
            expect(timedOut).toBe(true)
        }
    }

    describe("PhpContext remaining dispatch, frame growth, scope, operator, output, include/eval, and lifecycle branches") {
        it("covers argv binding, deopt scope currentClass/CalledClass, frame growth >64, arg slots, and superglobal/caller var paths") {
            val engine = PhpEngine()
            val baseCls = PhpClassMeta("App\\BaseCtx")
            val subCls = PhpClassMeta("App\\SubCtx", parentClass = baseCls)
            engine.registerClasses(listOf(baseCls, subCls))

            val sg = Superglobals(server = mapOf("argv" to PhpValue.PhpArray.listOf(PhpValue.PhpString.fromString("script.php"), PhpValue.PhpString.fromString("--flag"))))
            val stdoutLog = mutableListOf<String>()
            val stderrLog = mutableListOf<String>()
            val ctx = PhpContext(
                engine = engine,
                superglobals = sg,
                errorReporting = PhpError.E_ALL,
                stdoutSink = { stdoutLog.add(it) },
                stderrSink = { stderrLog.add(it) }
            )

            expect(ctx.getVar("argc").toPhpInt()).toBe(2L)
            expect((ctx.getVar("argv") as PhpValue.PhpArray).size).toBe(2)

            // Unbound argv ensured lazily on fresh context with superglobals set later? Test fresh context default ctor too
            val defaultCtx = PhpContext(engine)
            expect(defaultCtx.toVal(PhpLiteralCell(PhpValue.PhpInt.of(7))).toPhpInt()).toBe(7L)
            expect(defaultCtx.toVal(9L).toPhpInt()).toBe(9L)
            expect(defaultCtx.toLiteral(PhpValue.PhpInt.of(3)).get().toPhpInt()).toBe(3L)
            expect(defaultCtx.str(PhpValue.PhpInt.of(42))).toBe("42")
            expect(defaultCtx.isTruthy(PhpValue.PhpInt.ONE)).toBe(true)
            defaultCtx.vars.remove("argv")
            ctx.vars.remove("argv")
            expect(ctx.hasVar("argv")).toBe(true)
            ctx.vars.remove("argv")
            expect(ctx.getVar("argv") is PhpValue.PhpArray).toBe(true)
            ctx.vars.remove("argv")
            expect(ctx.hasCallerVar("argv")).toBe(true)
            ctx.vars.remove("argv")
            expect(ctx.getCallerVar("argv") is PhpValue.PhpArray).toBe(true)

            // Grow lightweight frame arrays past 64 via both pushLightweightFrame and pushLightweightFrameDeferred
            val meta = PhpFrameMetadata("app\\fn", originalClassName = "SubCtx", originalFunctionName = "work", originalNamespace = "App", callKind = "->")
            val helperMeta = PhpFrameMetadata("get_class", originalFunctionName = "get_class")
            for (i in 0 until 70) {
                if (i % 2 == 0) {
                    ctx.pushLightweightFrame(meta, line = i + 1, args = arrayOf(i.toLong()), currentClass = baseCls, calledClass = subCls)
                } else {
                    ctx.pushLightweightFrameDeferred(meta, line = i + 1, rawArgs = listOf(PhpLiteralCell(PhpValue.PhpInt.of(i))), currentClass = baseCls, calledClass = subCls)
                }
            }
            expect(ctx.frameDepth).toBe(70)
            expect(ctx.getCurrentFunctionArgs().first().toPhpInt()).toBe(69L)
            expect(ctx.getCurrentFunctionArgCount()).toBe(1)
            expect(ctx.getCurrentFunctionArg(0)?.toPhpInt()).toBe(69L)
            expect(ctx.getCurrentFunctionArg(99)).toBeNull()
            expect(ctx.getCallerFunctionArgs().first().toPhpInt()).toBe(68L)
            expect(ctx.getCallerFunctionArgCount()).toBe(1)
            expect(ctx.getCallerFunctionArg(0)?.toPhpInt()).toBe(68L)
            expect(ctx.getCallerFunctionArg(99)).toBeNull()

            // Deopt scope frame inside method + get_class frame skip
            ctx.pushLightweightFrame(meta, line = 10, args = arrayOf("x"), currentClass = subCls, calledClass = subCls)
            ctx.pushScope("work", args = listOf(PhpLiteralCell(PhpValue.PhpString.fromString("scoped"))))
            ctx.pushLightweightFrame(helperMeta, line = 11)
            expect(ctx.currentClass?.name).toBe("App\\SubCtx")
            expect(ctx.currentCalledClass?.name).toBe("App\\SubCtx")
            expect(ctx.currentClassName).toBe("App\\SubCtx")
            expect(ctx.currentParentClassName).toBe("App\\BaseCtx")
            ctx.popLightweightFrame()
            ctx.popScope()
            ctx.popLightweightFrame()

            // Scope fallback for frameArgsForSlot / frameArgCountForSlot / frameArgForSlot
            while (ctx.frameDepth > 0) ctx.popLightweightFrame()
            ctx.pushScope("outer", args = listOf(PhpLiteralCell(PhpValue.PhpInt.of(10)), PhpLiteralCell(PhpValue.PhpInt.of(20))))
            ctx.pushScope("inner", args = listOf(PhpLiteralCell(PhpValue.PhpInt.of(30))))
            expect(ctx.getCurrentFunctionArgs().size).toBe(1)
            expect(ctx.getCurrentFunctionArgCount()).toBe(1)
            expect(ctx.getCurrentFunctionArg(0)?.toPhpInt()).toBe(30L)
            expect(ctx.getCallerFunctionArgs().size).toBe(2)
            expect(ctx.getCallerFunctionArgCount()).toBe(2)
            expect(ctx.getCallerFunctionArg(0)?.toPhpInt()).toBe(10L)
            expect(ctx.getCallerFunctionArg(5)).toBeNull()

            // Var/callerVar/superglobal/GLOBALS/bindArg
            expect(ctx.getVarRef("GLOBALS").get() is PhpValue.PhpArray).toBe(true)
            val extRef = PhpVariableCell(PhpValue.PhpInt.of(111))
            ctx.setVarRef("localRef", extRef)
            expect(ctx.getVar("localRef").toPhpInt()).toBe(111L)
            ctx.setCallerVar("GLOBALS", PhpValue.PhpNull)
            ctx.setCallerVar("_GET", PhpValue.PhpArray.assocOf("q" to PhpValue.PhpString.fromString("1")))
            expect(ctx.superglobals.getArray["q"]?.toPhpString()).toBe("1")
            ctx.setCallerVar("globalOnly", PhpValue.PhpInt.of(55))
            ctx.setCallerVarRef("callerRef", PhpVariableCell(PhpValue.PhpInt.of(88)))
            expect(ctx.getCallerVar("callerRef").toPhpInt()).toBe(88L)
            ctx.popScope()
            ctx.popScope()

            // Top-level bindArg (both byRef and byVal)
            val byRefSource = PhpVariableCell(PhpValue.PhpInt.of(5))
            ctx.bindArg("topRef", byRefSource, byReference = true)
            byRefSource.set(PhpValue.PhpInt.of(6))
            expect(ctx.getVar("topRef").toPhpInt()).toBe(6L)
            ctx.bindArg("topVal", null, byReference = false, defaultValue = PhpValue.PhpInt.of(9))
            expect(ctx.getVar("topVal").toPhpInt()).toBe(9L)

            // Output: non-ASCII UTF-8, >1024 capacity growth, echoPreencodedBytes, writeStderr
            val nonAscii = "héllo 🚀 " + "a".repeat(1200)
            ctx.echo(nonAscii)
            ctx.echo(PhpValue.PhpString.fromString("π"))
            ctx.writeStderr("err-msg")
            expect(ctx.outputText.contains("héllo 🚀")).toBe(true)
            expect(ctx.outputText.endsWith("π")).toBe(true)
            expect(stdoutLog.isNotEmpty()).toBe(true)
            expect(stderrLog).toEqual(listOf("err-msg"))
        }

        it("covers PhpContext arithmetic edge cases, comparisons, isset/empty, properties, callables, enums, include/require/eval, and destroy errors") {
            val engine = PhpEngine()
            val iface = PhpInterfaceMeta("App\\CtxIface", constants = mapOf("IC" to PhpConstantMeta("IC", PhpValue.PhpInt.of(4))))
            val enumMeta = PhpEnumMeta("App\\CtxEnum", backingType = "string").apply {
                addCase("ONE", PhpValue.PhpString.fromString("one"))
                constants["EC"] = PhpConstantMeta("EC", PhpValue.PhpInt.of(8))
                methods["abs_m"] = PhpMethodMeta("abs_m", isAbstract = true)
            }
            val cls = PhpClassMeta(
                name = "App\\CtxCls",
                ownConstants = mapOf("CC" to PhpConstantMeta("CC", PhpValue.PhpInt.of(12))),
                ownProperties = mapOf(
                    "pub" to PhpPropertyMeta("pub", PhpVisibility.PUBLIC, defaultValue = PhpValue.PhpInt.of(1)),
                    "st" to PhpPropertyMeta("st", PhpVisibility.PUBLIC, isStatic = true, defaultValue = PhpValue.PhpInt.of(2))
                ),
                ownMethods = mapOf(
                    "__set" to PhpMethodMeta("__set", PhpVisibility.PUBLIC) { _, self, args ->
                        self?.writePropertyRaw("dyn_" + args[0].get().toPhpString(), args[1].get())
                        PhpValue.PhpNull
                    },
                    "__call" to PhpMethodMeta("__call", PhpVisibility.PUBLIC) { _, _, args ->
                        args[0].get()
                    }
                )
            )
            val callableCls = PhpClassMeta(
                name = "App\\CallableCls",
                ownMethods = mapOf("__invoke" to PhpMethodMeta("__invoke", PhpVisibility.PUBLIC) { _, _, args -> args[0].get() })
            )
            engine.registerInterface(iface)
            engine.registerEnum(enumMeta)
            engine.registerClasses(listOf(cls, callableCls))
            val ctx = engine.createContext()

            // Arithmetic & comparisons
            expect(ctx.subtract(PhpValue.PhpFloat(5.5), PhpValue.PhpFloat(2.0)).toPhpFloat()).toBe(3.5)
            expect(ctx.divide(PhpValue.PhpString.fromString("6"), PhpValue.PhpInt.of(2)).toPhpInt()).toBe(3L)
            expect(ctx.divide(PhpValue.PhpInt.of(Long.MIN_VALUE), PhpValue.PhpFloat(-1.0)) is PhpValue.PhpFloat).toBe(true)
            expect(ctx.divide(PhpValue.PhpString.fromString("7"), PhpValue.PhpInt.of(2)).toPhpFloat()).toBe(3.5)
            val divZero = try { ctx.divide(PhpValue.PhpFloat(1.0), PhpValue.PhpInt.ZERO); false } catch (_: PhpError) { true }
            expect(divZero).toBe(true)
            expect(ctx.pow(PhpValue.PhpInt.of(10), PhpValue.PhpInt.of(30)) is PhpValue.PhpFloat).toBe(true)
            expect(ctx.pow(PhpValue.PhpString.fromString("2"), PhpValue.PhpInt.of(4)).toPhpInt()).toBe(16L)
            expect(ctx.pow(PhpValue.PhpString.fromString("2"), PhpValue.PhpInt.of(70)) is PhpValue.PhpFloat).toBe(true)
            expect(ctx.pow(PhpValue.PhpBool.TRUE, PhpValue.PhpNull).toPhpInt()).toBe(1L)
            expect(ctx.add(PhpValue.PhpString.fromString("abc"), PhpValue.PhpBool.FALSE).toPhpFloat()).toBe(0.0)
            val arrStrErr1 = try { ctx.add(PhpValue.PhpArray.listOf(PhpValue.PhpInt.of(1)), PhpValue.PhpString.fromString("2.5")); false } catch (_: PhpTypeError) { true }
            expect(arrStrErr1).toBe(true)
            val arrStrErr2 = try { ctx.add(PhpValue.PhpString.fromString("1.5"), PhpValue.PhpArray.listOf(PhpValue.PhpInt.of(1))); false } catch (_: PhpTypeError) { true }
            expect(arrStrErr2).toBe(true)
            expect(ctx.equals(PhpValue.PhpInt.of(1), PhpValue.PhpString.fromString("1"))).toBe(true)
            expect(ctx.notEquals(PhpValue.PhpInt.of(1), PhpValue.PhpInt.of(2))).toBe(true)
            expect(ctx.identical(PhpValue.PhpInt.of(1), PhpValue.PhpInt.of(1))).toBe(true)
            expect(ctx.notIdentical(PhpValue.PhpInt.of(1), PhpValue.PhpString.fromString("1"))).toBe(true)
            expect(ctx.spaceship(PhpValue.PhpInt.of(1), PhpValue.PhpInt.of(2))).toBe(-1)
            expect(ctx.lessThan(PhpValue.PhpInt.of(1), PhpValue.PhpInt.of(2))).toBe(true)
            expect(ctx.lessOrEqual(PhpValue.PhpInt.of(2), PhpValue.PhpInt.of(2))).toBe(true)
            expect(ctx.greaterThan(PhpValue.PhpInt.of(3), PhpValue.PhpInt.of(2))).toBe(true)
            expect(ctx.greaterOrEqual(PhpValue.PhpInt.of(3), PhpValue.PhpInt.of(3))).toBe(true)

            // isset / empty catching PhpWarning and PhpNotice
            expect(ctx.isset({ throw PhpWarning("w") })).toBe(false)
            expect(ctx.isset({ throw PhpNotice("n") })).toBe(false)
            expect(ctx.isset({ PhpValue.PhpNull })).toBe(false)
            expect(ctx.isset({ PhpValue.PhpInt.ONE })).toBe(true)
            expect(ctx.empty({ throw PhpWarning("w") })).toBe(true)
            expect(ctx.empty({ throw PhpNotice("n") })).toBe(true)
            expect(ctx.empty({ PhpValue.PhpInt.ZERO })).toBe(true)

            // Property read/write/isset/unset/ref errors and magic hooks
            expect(ctx.getProperty(PhpValue.PhpNull, "x")).toBe(PhpValue.PhpNull)
            expect(ctx.getProperty(PhpValue.PhpInt.ONE, "x")).toBe(PhpValue.PhpNull)
            val obj = ctx.createObject("App\\CtxCls")
            expect(ctx.getProperty(obj, "missing")).toBe(PhpValue.PhpNull)
            ctx.setProperty(PhpValue.PhpNull, "x", PhpValue.PhpInt.ONE)
            ctx.setProperty(PhpValue.PhpInt.ONE, "x", PhpValue.PhpInt.ONE)
            ctx.setProperty(obj, "dynProp", PhpValue.PhpInt.of(9))
            expect(obj.readPropertyRaw("dyn_dynProp")?.toPhpInt()).toBe(9L)
            expect(ctx.issetProperty(obj, "nope")).toBe(false)
            ctx.unsetProperty(obj, "pub")
            expect(ctx.issetProperty(obj, "pub")).toBe(false)
            expect(obj.readPropertyRaw("pub")).toBeNull()
            val dynPropRef = ctx.getPropertyRef(PhpLiteralCell(obj), "freshRef")
            dynPropRef.set(PhpValue.PhpInt.of(44))
            expect(obj.readPropertyRaw("dyn_freshRef")?.toPhpInt()).toBe(44L)

            // Method, static method, function, callable, class/const/staticProp, instanceOf, clone error paths
            val fiber = PhpValue.PhpFiber(ctx) { _ -> PhpValue.PhpNull }
            expect(ctx.callMethod(fiber, "isStarted")).toBe(PhpValue.PhpBool.FALSE)
            val enumCase = enumMeta.getCase("ONE")!!
            expect(try { ctx.callMethod(enumCase, "nope"); false } catch (_: PhpFatalError) { true }).toBe(true)
            expect(try { ctx.callMethod(enumCase, "abs_m"); false } catch (_: PhpFatalError) { true }).toBe(true)
            expect(try { ctx.callMethod(PhpValue.PhpInt.ONE, "nope"); false } catch (_: PhpFatalError) { true }).toBe(true)
            expect(ctx.callMethod(obj, "noSuchMethod").toPhpString()).toBe("noSuchMethod")
            expect(try { ctx.callMethod(ctx.createObject("stdClass"), "noSuchMethod"); false } catch (_: PhpFatalError) { true }).toBe(true)
            expect(try { ctx.callStaticMethod("App\\CtxEnum", "noMethod"); false } catch (_: PhpFatalError) { true }).toBe(true)
            expect(try { ctx.callStaticMethod("App\\CtxCls", "noMethod"); false } catch (_: PhpFatalError) { true }).toBe(true)
            expect(try { ctx.callFunction("no_such_fn"); false } catch (_: PhpFatalError) { true }).toBe(true)
            expect(try { ctx.callCallable(PhpValue.PhpArray.listOf(PhpValue.PhpInt.ONE, PhpValue.PhpString.fromString("m"))); false } catch (_: PhpTypeError) { true }).toBe(true)
            expect(try { ctx.callCallable(obj); false } catch (_: PhpTypeError) { true }).toBe(true)
            expect(try { ctx.callCallable(PhpValue.PhpInt.ONE); false } catch (_: PhpTypeError) { true }).toBe(true)
            expect(ctx.callCallable(ctx.createObject("App\\CallableCls"), listOf(PhpLiteralCell(PhpValue.PhpInt.of(5)))).toPhpInt()).toBe(5L)

            expect(ctx.isCallable(PhpValue.PhpArray.listOf(obj, PhpValue.PhpString.fromString("any")))).toBe(true)
            expect(ctx.isCallable(PhpValue.PhpArray.listOf(PhpValue.PhpInt.ONE, PhpValue.PhpString.fromString("any")))).toBe(false)
            expect(try { ctx.resolveClass("App\\Missing"); false } catch (_: PhpFatalError) { true }).toBe(true)
            expect(try { ctx.resolveClassCanonical("app\$\$missing", "App\\Missing"); false } catch (_: PhpFatalError) { true }).toBe(true)

            expect(ctx.getClassConstant(obj, "CC").toPhpInt()).toBe(12L)
            expect(try { ctx.getClassConstant(obj, "MISS"); false } catch (_: PhpFatalError) { true }).toBe(true)
            expect(ctx.getClassConstant(enumCase, "EC").toPhpInt()).toBe(8L)
            expect(try { ctx.getClassConstant(enumCase, "MISS"); false } catch (_: PhpFatalError) { true }).toBe(true)
            expect(try { ctx.getClassConstant(PhpValue.PhpString.fromString("App\\CtxEnum"), "MISS"); false } catch (_: PhpFatalError) { true }).toBe(true)
            expect(ctx.getClassConstant(PhpValue.PhpString.fromString("App\\CtxIface"), "IC").toPhpInt()).toBe(4L)
            expect(try { ctx.getClassConstant(PhpValue.PhpString.fromString("App\\CtxIface"), "MISS"); false } catch (_: PhpFatalError) { true }).toBe(true)
            expect(try { ctx.getClassConstant(PhpValue.PhpString.fromString("App\\CtxCls"), "MISS"); false } catch (_: PhpFatalError) { true }).toBe(true)

            expect(try { ctx.getStaticProperty("App\\CtxCls", "nope"); false } catch (_: PhpFatalError) { true }).toBe(true)
            expect(try { ctx.setStaticProperty("App\\CtxCls", "nope", PhpValue.PhpInt.ONE); false } catch (_: PhpFatalError) { true }).toBe(true)

            expect(ctx.isInstanceOf(fiber, "Fiber")).toBe(true)
            expect(ctx.isInstanceOf(PhpValue.PhpInt.ONE, "stdClass")).toBe(false)
            expect(try { ctx.cloneObject(PhpValue.PhpInt.ONE); false } catch (_: PhpError) { true }).toBe(true)

            expect(ctx.getDebugType(PhpValue.PhpGenerator(ctx) { PhpValue.PhpNull })).toBe("Generator")
            expect(ctx.getDebugType(fiber)).toBe("Fiber")
            expect(ctx.getDebugType(enumCase)).toBe("App\\CtxEnum")

            // triggerError levels
            ctx.triggerError("notice msg")
            ctx.triggerError("dep msg", PhpError.E_DEPRECATED)
            expect(try { ctx.triggerError("fatal msg", PhpError.E_USER_ERROR); false } catch (_: PhpFatalError) { true }).toBe(true)

            // include / includeOnce / require / requireOnce / eval / shutdown / destroy error aggregation
            expect(ctx.include("")).toBe(PhpValue.PhpBool.FALSE)
            expect(ctx.includeOnce("")).toBe(PhpValue.PhpBool.FALSE)
            expect(try { ctx.require("does_not_exist.php"); false } catch (_: PhpFatalError) { true }).toBe(true)
            expect(try { ctx.requireOnce(""); false } catch (_: PhpFatalError) { true }).toBe(true)
            expect(try { ctx.eval("1"); false } catch (_: PhpFatalError) { true }).toBe(true)

            val tmpDir = KNodeFs.mkdtempSync(KNodePath.join(KNodeOs.tmpdir(), "kphp_ctx_"))
            val tmpFile = KNodePath.join(tmpDir, "inc.php")
            KNodeFs.writeTextFileSync(tmpFile, "<?php return 1;")
            try {
                expect(try { ctx.include(tmpFile); false } catch (_: PhpFatalError) { true }).toBe(true)
                expect(try { ctx.require(tmpFile); false } catch (_: PhpFatalError) { true }).toBe(true)
                ctx.includedFiles.clear()
                ctx.fileExecutor = { c, _ ->
                    c.echo("ran")
                    PhpValue.PhpInt.of(77)
                }
                expect(ctx.includeOnce(tmpFile).toPhpInt()).toBe(77L)
                expect(ctx.includeOnce(tmpFile)).toBe(PhpValue.PhpBool.TRUE)
                ctx.includedFiles.clear()
                expect(ctx.requireOnce(tmpFile).toPhpInt()).toBe(77L)
                expect(ctx.requireOnce(tmpFile)).toBe(PhpValue.PhpBool.TRUE)

                ctx.codeExecutor = { c, code, _ ->
                    if (code == "exit-nested") {
                        c.eval("throw-exit")
                    } else if (code == "throw-exit") {
                        throw PhpExitSignal(PhpValue.PhpInt.of(3))
                    } else {
                        PhpValue.PhpString.fromString(c.currentFile)
                    }
                }
                expect(ctx.eval("ok", tmpFile).toPhpString().endsWith(".php")).toBe(true)
                expect(ctx.eval("exit-nested").toPhpInt()).toBe(3L)
            } finally {
                KNodeFs.rmSync(tmpDir, KNodeFsRmOptions(recursive = true, force = true))
            }

            ctx.registerShutdownFunction(PhpValue.PhpClosure { _, _ -> throw PhpExitSignal(PhpValue.PhpInt.ZERO) })
            ctx.registerShutdownFunction(PhpValue.PhpClosure { _, _ -> throw IllegalStateException("unreachable") })
            ctx.runShutdownFunctions()

            // Request scopes, cleanup errors, open resource close error, frameDepth > 0 on close()
            val scopeOk = object : AutoCloseable { override fun close() = Unit }
            ctx.registerRequestScope(scopeOk)
            ctx.registerRequestScope(scopeOk)
            ctx.unregisterRequestScope(scopeOk)
            ctx.registerRequestScope(object : AutoCloseable { override fun close() = throw IllegalStateException("scope-fail") })
            ctx.registerCleanup { throw IllegalStateException("cleanup-fail") }
            val failingRes = PhpValue.PhpResource(999, "bad", null, closeHandler = { throw IllegalStateException("res-fail") })
            ctx.activeResources[999] = failingRes
            ctx.pushLightweightFrame(PhpFrameMetadata("f", originalFunctionName = "f"))
            val closeErr = try {
                ctx.close()
                null
            } catch (t: IllegalStateException) { t }
            expect(closeErr != null).toBe(true)
            expect(closeErr!!.suppressedExceptions.size >= 2).toBe(true)
        }
    }

    describe("PhpValue remaining edge cases: arrays, objects, closures, generators, fibers, enums, comparisons, and conversions") {
        it("covers PhpBool/Int/Float toString, PhpArray map refCells, nested arrays, fromPacked, keysAsPhpValues, unshiftAll, and normalizeKey") {
            expect(PhpValue.PhpBool.TRUE.toString()).toBe("true")
            expect(PhpValue.PhpBool.FALSE.toString()).toBe("false")
            expect(PhpValue.PhpInt.of(12).toString()).toBe("12")
            expect(PhpValue.PhpFloat(3.5).toString()).toBe("3.5")

            val emptyPacked = PhpValue.PhpArray.fromPacked(emptyArray(), 0)
            expect(emptyPacked.keysAsPhpValues().isEmpty()).toBe(true)
            expect(emptyPacked.unshiftAll(emptyList())).toBe(0)
            val packedFromArr = PhpValue.PhpArray.fromPacked(arrayOf(PhpValue.PhpArray.listOf(PhpValue.PhpInt.of(1)), PhpValue.PhpInt.of(2)), 2)
            expect(packedFromArr.size).toBe(2)
            expect(packedFromArr.currentRefCount).toBe(1)
            packedFromArr.nextIntKey = 5L
            expect(packedFromArr.nextIntKey).toBe(5L)

            val mapArr = PhpValue.PhpArray()
            mapArr["k1"] = PhpValue.PhpInt.of(1)
            mapArr[5L] = PhpValue.PhpInt.of(2)
            expect(mapArr.isList()).toBe(false)
            val seqMap = PhpValue.PhpArray()
            seqMap[1L] = PhpValue.PhpInt.of(10)
            seqMap.remove(PhpValue.PhpArray.IntKey(1L))
            seqMap[0L] = PhpValue.PhpInt.of(20)
            expect(seqMap.isList()).toBe(true)

            // Map-mode refCell updates via set(Key, val), set(Long, val), setRef(Key, ref), appendRef, getOrPutNestedArray
            val cellA = PhpVariableCell(PhpValue.PhpInt.of(1))
            val cellB = PhpVariableCell(PhpValue.PhpInt.of(2))
            mapArr.setRef(PhpValue.PhpArray.StrKey("k1"), cellA)
            mapArr[PhpValue.PhpArray.StrKey("k1")] = PhpValue.PhpInt.of(10)
            expect(cellA.get().toPhpInt()).toBe(10L)
            mapArr.setRef(PhpValue.PhpArray.IntKey(5L), cellB)
            mapArr[5L] = PhpValue.PhpInt.of(20)
            expect(cellB.get().toPhpInt()).toBe(20L)
            mapArr.setRef(PhpValue.PhpArray.IntKey(10L), PhpVariableCell(PhpValue.PhpInt.of(30)))
            expect(mapArr.nextIntKey).toBe(11L)
            mapArr.appendRef(PhpVariableCell(PhpValue.PhpInt.of(40)))
            expect(mapArr[11L]?.toPhpInt()).toBe(40L)

            val cellNest = PhpVariableCell(PhpValue.PhpInt.of(0))
            mapArr.setRef(PhpValue.PhpArray.StrKey("nestCell"), cellNest)
            val createdNest = mapArr.getOrPutNestedArray(PhpValue.PhpArray.StrKey("nestCell"))
            createdNest.append(PhpValue.PhpInt.of(99))
            expect((cellNest.get() as PhpValue.PhpArray)[0]?.toPhpInt()).toBe(99L)
            mapArr.getOrPutNestedArray(PhpValue.PhpArray.IntKey(25L))
            expect(mapArr.nextIntKey).toBe(26L)

            val packedNest = PhpValue.PhpArray.listOf(PhpValue.PhpInt.of(1))
            packedNest.getOrPutNestedArray(PhpValue.PhpArray.IntKey(0L)).append(PhpValue.PhpInt.of(2))
            expect((packedNest[0] as PhpValue.PhpArray)[0]?.toPhpInt()).toBe(2L)

            // Pointer clamping on remove, keysAsPhpValues in map mode, replaceAllEntries branches, asForeignMap.size
            mapArr.pointerIndex = mapArr.size - 1
            mapArr.remove(PhpValue.PhpArray.IntKey(25L))
            expect(mapArr.pointerIndex <= mapArr.size).toBe(true)
            expect(mapArr.keysAsPhpValues().isNotEmpty()).toBe(true)
            expect(mapArr.asForeignMap().size).toBe(mapArr.size)

            val repArr = PhpValue.PhpArray.listOf(PhpValue.PhpInt.of(1), PhpValue.PhpInt.of(2))
            repArr.nextIntKey = 50L
            repArr.replaceAllEntries(listOf(PhpValue.PhpArray.IntKey(1L) to PhpValue.PhpInt.of(9)), preserveNextIntKey = true)
            expect(repArr.nextIntKey).toBe(50L)
            repArr.replaceAllEntries(listOf(PhpValue.PhpArray.IntKey(99L) to PhpValue.PhpInt.of(8)), preserveNextIntKey = true)
            expect(repArr.nextIntKey).toBe(100L)
            repArr.replaceAllEntries(listOf(PhpValue.PhpArray.IntKey(0L) to PhpValue.PhpInt.of(7)), preserveNextIntKey = false)
            expect(repArr.size).toBe(1)

            // normalizeKey returns null for non-scalar types
            val engine = PhpEngine()
            val ctx = engine.createContext()
            val obj = ctx.createObject("stdClass")
            val closure = PhpValue.PhpClosure { _, _ -> PhpValue.PhpNull }
            val gen = PhpValue.PhpGenerator(ctx) { PhpValue.PhpNull }
            val fiber = PhpValue.PhpFiber(ctx) { _ -> PhpValue.PhpNull }
            val enumMeta = PhpEnumMeta("App\\ValEnum", backingType = "int").apply { addCase("A", PhpValue.PhpInt.of(7)) }
            val enumCase = enumMeta.getCase("A")!!
            expect(PhpValue.PhpArray.normalizeKey(emptyPacked)).toBeNull()
            expect(PhpValue.PhpArray.normalizeKey(obj)).toBeNull()
            expect(PhpValue.PhpArray.normalizeKey(closure)).toBeNull()
            expect(PhpValue.PhpArray.normalizeKey(gen)).toBeNull()
            expect(PhpValue.PhpArray.normalizeKey(fiber)).toBeNull()
            expect(PhpValue.PhpArray.normalizeKey(enumCase)).toBeNull()

            // PhpObject slots, callable, closure invoke/call/bindTo
            val invCls = PhpClassMeta(
                name = "App\\Inv",
                ownProperties = mapOf("r" to PhpPropertyMeta("r", PhpVisibility.PUBLIC)),
                ownMethods = mapOf("__invoke" to PhpMethodMeta("__invoke", PhpVisibility.PUBLIC) { _, _, args -> args.getOrNull(0)?.get() ?: PhpValue.PhpInt.of(42) })
            )
            engine.registerClass(invCls)
            val invObj = ctx.createObject("App\\Inv")
            val rCell = invObj.getOrCreatePropertyCell("r")
            invObj.writeDynamoSlot(invObj.resolveDynamoSlot("r"), 88L)
            expect(rCell.get().toPhpInt()).toBe(88L)
            expect((invObj.asForeignCallable()!!.call(null) as PhpValue).toPhpInt()).toBe(42L)
            expect((invObj.asForeignCallable()!!.call(ctx, 13L) as PhpValue).toPhpInt()).toBe(13L)

            expect(closure.invoke(ctx, emptyList())).toBe(PhpValue.PhpNull)
            expect(closure.asForeignCallable() === closure).toBe(true)
            expect(try { closure.call(null); false } catch (_: IllegalStateException) { true }).toBe(true)
            expect(closure.call(ctx)).toBe(PhpValue.PhpNull)
            val bound = closure.bindTo(invObj, invCls)
            expect(bound.boundThis === invObj).toBe(true)
            expect(bound.call(null)).toBe(PhpValue.PhpNull)

            // PhpGenerator yieldFrom, explicit int key, failure rethrow, toString
            val genEx = PhpValue.PhpGenerator(ctx) {
                yieldValue(PhpValue.PhpString.fromString("v1"), PhpValue.PhpInt.of(5))
                yieldFrom(listOf(PhpValue.PhpInt.of(6) to PhpValue.PhpString.fromString("v2")))
                throw IllegalStateException("gen-boom")
            }
            expect(genEx.toString()).toBe("Generator")
            expect(genEx.valid()).toBe(true)
            expect(genEx.key().toPhpInt()).toBe(5L)
            expect(genEx.current().toPhpString()).toBe("v1")
            genEx.next()
            expect(genEx.key().toPhpInt()).toBe(6L)
            expect(try { genEx.next(); false } catch (_: IllegalStateException) { true }).toBe(true)

            // PhpFiber callback, error paths, suspendCurrent outside running fiber
            val cbFiber = PhpValue.PhpFiber(PhpValue.PhpClosure { _, args -> args[0].get() }, ctx)
            expect(cbFiber.start(listOf(PhpLiteralCell(PhpValue.PhpInt.of(1))))).toBe(PhpValue.PhpNull)
            expect(cbFiber.getReturn().toPhpInt()).toBe(1L)
            val errFiber = PhpValue.PhpFiber(ctx) { _ -> throw IllegalStateException("fib-boom") }
            expect(try { errFiber.start(); false } catch (_: IllegalStateException) { true }).toBe(true)
            lateinit var resErrFiber: PhpValue.PhpFiber
            resErrFiber = PhpValue.PhpFiber(ctx) { _ ->
                resErrFiber.suspendCurrent(PhpValue.PhpInt.of(1))
                throw IllegalStateException("fib-resume-boom")
            }
            resErrFiber.start()
            expect(try { resErrFiber.resume(); false } catch (_: IllegalStateException) { true }).toBe(true)
            lateinit var thrErrFiber: PhpValue.PhpFiber
            thrErrFiber = PhpValue.PhpFiber(ctx) { _ ->
                thrErrFiber.suspendCurrent(PhpValue.PhpInt.of(1))
                PhpValue.PhpNull
            }
            thrErrFiber.start()
            expect(try { thrErrFiber.throwException(IllegalStateException("fib-thr-boom")); false } catch (_: IllegalStateException) { true }).toBe(true)
            expect(try { resErrFiber.resume(); false } catch (_: PhpError) { true }).toBe(true)
            expect(try { resErrFiber.throwException(PhpException("x")); false } catch (_: PhpError) { true }).toBe(true)

            // PhpEnumCase foreign & equality helpers
            expect(enumCase.asForeignString()).toBe("A")
            expect(enumCase.asForeignLong()).toBe(7L)
            expect(enumCase.asForeignDouble()).toBeNull()
            expect(enumCase.hashCode() != 0).toBe(true)
            expect(enumCase.toString()).toBe("App\\ValEnum::A")

            // PhpValue conversions, strictEquals, looseEquals, phpCompare, fromAny, digitValue
            val types = listOf(obj, closure, gen, fiber, enumCase)
            for (v in types) {
                expect(v.isTruthy()).toBe(true)
                expect(v.toPhpInt()).toBe(1L)
                expect(v.toPhpFloat()).toBe(1.0)
                expect(v.toPhpString().isNotEmpty()).toBe(true)
                expect(v.toPhpBytes().isNotEmpty()).toBe(true)
            }
            expect(obj.toPhpString(ctx).contains("stdClass")).toBe(true)

            val pa1 = PhpValue.PhpArray.listOf(PhpValue.PhpInt.of(1), PhpValue.PhpInt.of(2))
            val pa2 = PhpValue.PhpArray.listOf(PhpValue.PhpInt.of(1), PhpValue.PhpInt.of(3))
            expect(pa1.strictEquals(pa2)).toBe(false)
            expect(pa1.looseEquals(pa2)).toBe(false)
            val ma1 = PhpValue.PhpArray.assocOf("a" to PhpValue.PhpInt.of(1), "b" to PhpValue.PhpInt.of(2))
            val ma2 = PhpValue.PhpArray.assocOf("a" to PhpValue.PhpInt.of(1), "b" to PhpValue.PhpInt.of(3))
            val ma3 = PhpValue.PhpArray.assocOf("a" to PhpValue.PhpInt.of(1), "c" to PhpValue.PhpInt.of(2))
            expect(ma1.strictEquals(ma2)).toBe(false)
            expect(ma1.strictEquals(ma1.copyDetached())).toBe(true)
            expect(ma1.phpCompare(ma3)).toBe(1)

            val o1 = ctx.createObject("stdClass").apply { writePropertyRaw("x", PhpValue.PhpInt.of(1)) }
            val o2 = ctx.createObject("stdClass").apply { writePropertyRaw("x", PhpValue.PhpInt.of(2)) }
            val o3 = ctx.createObject("stdClass").apply { writePropertyRaw("y", PhpValue.PhpInt.of(1)) }
            expect(o1.looseEquals(o2)).toBe(false)
            expect(o1.looseEquals(o3)).toBe(false)
            expect(o1.looseEquals(o1.cloneInstance(ctx))).toBe(true)
            expect(closure.looseEquals(PhpValue.PhpClosure { _, _ -> PhpValue.PhpNull })).toBe(false)

            expect(PhpValue.PhpBool.TRUE.looseEquals(PhpValue.PhpInt.ONE)).toBe(true)
            expect(PhpValue.PhpInt.of(2).looseEquals(PhpValue.PhpFloat(2.0))).toBe(true)
            expect(PhpValue.PhpBool.TRUE.phpCompare(PhpValue.PhpBool.FALSE)).toBe(1)
            expect(PhpValue.PhpFloat(1.0).phpCompare(PhpValue.PhpFloat(2.0))).toBe(-1)
            expect(closure.phpCompare(fiber) != 0).toBe(true)

            val mapFromAny = PhpValue.fromAny(mapOf("k" to 1, Pair(1, 2) to "pair")) as PhpValue.PhpArray
            expect(mapFromAny["k"]?.toPhpInt()).toBe(1L)
            val customForeign = object : DynamoForeignValue {
                override val foreignLanguageTag: String = "custom"
                override fun unwrapPrimitiveOrNull(): Any? = null
                override fun asForeignBool(): Boolean? = null
                override fun asForeignLong(): Long? = null
                override fun asForeignDouble(): Double? = null
                override fun asForeignString(): String? = null
                override fun toString(): String = "foreignStr"
            }
            expect(PhpValue.fromAny(customForeign).toPhpString()).toBe("foreignStr")
            expect(PhpValue.parseLeadingPhpInt("1!", 10)).toBe(1L)
            expect(PhpValue.PhpString.fromString("ab").phpCompare(PhpValue.PhpString.fromString("ab"))).toBe(0)
        }
    }
}
