package com.nexustools.kphp.runtime

import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.JestSuiteNode
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.jestSuite

private class OverlayTestEntry<K, V>(
    override val key: K,
    override var value: V
) : MutableMap.MutableEntry<K, V> {
    override fun setValue(newValue: V): V {
        val prev = value
        value = newValue
        return prev
    }
}

@JestSuite
val runtimeWave3CoverageTestSuite: JestSuiteNode = jestSuite("RuntimeWave3CoverageTestSuite") {
    describe("PhpOverlayMap entrySet, iterator removal, and cleared-base edge branches") {
        it("supports EntrySet add, OverlayEntry setValue, OverlayIterator remove, and error checks") {
            val base = linkedMapOf("a" to 1, "b" to 2)
            val map = PhpOverlayMap(base)

            expect(map.remove("missing")).toBeNull()
            expect(map.isUnmodifiedBaseKey("missing")).toBe(false)

            val entryIter = map.entries.iterator()
            var threwEarlyRemove = false
            try {
                entryIter.remove()
            } catch (_: IllegalStateException) {
                threwEarlyRemove = true
            }
            expect(threwEarlyRemove).toBe(true)

            val first = entryIter.next()
            expect(first.key).toBe("a")
            expect(first.setValue(10)).toBe(1)
            expect(map["a"]).toBe(10)
            expect(map.isUnmodifiedBaseKey("a")).toBe(false)

            val second = entryIter.next()
            expect(second.key).toBe("b")
            entryIter.remove()
            expect(map.containsKey("b")).toBe(false)
            expect(map.isUnmodifiedBaseKey("b")).toBe(false)

            val entries = map.entries
            expect(entries.add(OverlayTestEntry("c", 30))).toBe(true)
            expect(entries.add(OverlayTestEntry("c", 30))).toBe(false)
            expect(entries.size).toBe(2)

            entries.clear()
            expect(map.isEmpty()).toBe(true)
            expect(map.isUnmodifiedBaseKey("a")).toBe(false)
            expect(map["a"]).toBeNull()
            expect(map.remove("a")).toBeNull()

            map["fresh"] = 99
            expect(map.size).toBe(1)
            expect(map.entries.first().key).toBe("fresh")
            expect(base).toEqual(linkedMapOf("a" to 1, "b" to 2))
        }
    }

    describe("PhpFrameMetadata and PhpTraceSnapshot edge cases") {
        it("avoids double namespace prefixing and formats static, instance, and free callables") {
            val prefixed = PhpFrameMetadata(
                canonicalId = "app\$\$ctrl::run",
                originalClassName = "App\\Ctrl",
                originalFunctionName = "run",
                originalNamespace = "App",
                callKind = "::"
            )
            expect(prefixed.displayClassName()).toBe("App\\Ctrl")
            expect(prefixed.displayFunctionName()).toBe("run")
            expect(prefixed.formatCallableName()).toBe("App\\Ctrl::run")

            val freePrefixed = PhpFrameMetadata(
                canonicalId = "app\$\$helper",
                originalClassName = "",
                originalFunctionName = "App\\helper",
                originalNamespace = "App",
                callKind = ""
            )
            expect(freePrefixed.displayClassName()).toBe("")
            expect(freePrefixed.displayFunctionName()).toBe("App\\helper")
            expect(freePrefixed.formatCallableName()).toBe("App\\helper")

            val freeNoNs = PhpFrameMetadata(
                canonicalId = "main",
                originalFunctionName = "mainFn"
            )
            expect(freeNoNs.formatCallableName()).toBe("mainFn")
        }

        it("materializes PhpTraceSnapshot.EMPTY, frameFiles overrides, PhpReference args, and receiver objects") {
            val emptySnap = PhpTraceSnapshot.EMPTY
            expect(emptySnap.isEmpty()).toBe(true)
            expect(emptySnap.materializeFrames().isEmpty()).toBe(true)
            expect(emptySnap.materializeFrames() === emptySnap.materializeFrames()).toBe(true)
            expect(emptySnap.toPhpArray().size).toBe(0)

            val engine = PhpEngine()
            val ctx = engine.createContext()
            val obj = ctx.createObject("stdClass")
            val refCell = PhpVariableCell(PhpValue.PhpString.fromString("by-ref"))

            val meta = PhpFrameMetadata(
                canonicalId = "app\$\$svc::call",
                originalClassName = "Svc",
                originalFunctionName = "call",
                originalNamespace = "App",
                filePath = "/default/Svc.php",
                callKind = "->"
            )
            val snap = PhpTraceSnapshot(
                frameMeta = arrayOf(meta, null),
                frameLines = intArrayOf(12, 55),
                frameArgs = arrayOf(arrayOf(refCell, 42L), emptyArray()),
                frameReceivers = arrayOf(obj, null),
                depth = 2,
                frameFiles = arrayOf("/override/Call.php", null)
            )
            expect(snap.isEmpty()).toBe(false)
            expect(snap.isMaterialized).toBe(false)

            val arr = snap.toPhpArray()
            expect(snap.isMaterialized).toBe(true)
            expect(arr.size).toBe(2)

            val f0 = arr[0L] as PhpValue.PhpArray
            expect(f0["file"]?.toPhpString()).toBe("/override/Call.php")
            expect(f0["line"]?.toPhpInt()).toBe(12L)
            expect(f0["class"]?.toPhpString()).toBe("App\\Svc")
            expect(f0["type"]?.toPhpString()).toBe("->")
            expect(f0["object"] === obj).toBe(true)
            val f0Args = f0["args"] as PhpValue.PhpArray
            expect(f0Args[0L]?.toPhpString()).toBe("by-ref")
            expect(f0Args[1L]?.toPhpInt()).toBe(42L)

            val f1 = arr[1L] as PhpValue.PhpArray
            expect(f1["function"]?.toPhpString()).toBe("{main}")
            expect(f1["file"]?.toPhpString()).toBe("")

            val formatted = snap.formatTraceAsString("Exception", "err", "/entry.php", 5)
            expect(formatted).toContain("Exception: err")
            expect(formatted).toContain("App\\Svc->call")
            engine.close()
        }
    }
}
