package com.nexustools.kphp.extensions.spl

import com.nexustools.knode.buffer.KNodeBuffer
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.JestSuiteNode
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.jestSuite
import com.nexustools.knode.model.KNodeFsMkdirOptions
import com.nexustools.knode.modules.crypto.KNodeCrypto
import com.nexustools.knode.modules.fs.KNodeFs
import com.nexustools.knode.modules.os.KNodeOs
import com.nexustools.knode.modules.path.KNodePath
import com.nexustools.kphp.runtime.PhpClassMeta
import com.nexustools.kphp.runtime.PhpEngine
import com.nexustools.kphp.runtime.PhpLiteralCell
import com.nexustools.kphp.runtime.PhpValue

@JestSuite
val splExtensionTestSuite: JestSuiteNode = jestSuite("SplExtensionSuite") {
    describe("SPL data structures, iterators, autoloading, and filesystem iterators") {
        it("supports SplStack, SplQueue, SplMinHeap, SplMaxHeap, SplPriorityQueue, SplFixedArray, and SplObjectStorage") {
            val engine = PhpEngine(extensions = listOf(SplExtension()))
            val ctx = engine.createContext()

            val stack = ctx.createObject("SplStack")
            ctx.callMethod(stack, "push", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("a"))))
            ctx.callMethod(stack, "push", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("b"))))
            val stackArr = ctx.callFunction("iterator_to_array", listOf(PhpLiteralCell(stack), PhpLiteralCell(PhpValue.PhpBool.FALSE))) as PhpValue.PhpArray
            expect(stackArr.values().map { it.toPhpString() }).toEqual(listOf("b", "a"))

            val queue = ctx.createObject("SplQueue")
            ctx.callMethod(queue, "enqueue", listOf(PhpLiteralCell(PhpValue.PhpInt(1L))))
            ctx.callMethod(queue, "enqueue", listOf(PhpLiteralCell(PhpValue.PhpInt(2L))))
            expect(ctx.callMethod(queue, "dequeue").toPhpInt()).toBe(1L)
            expect(ctx.callMethod(queue, "dequeue").toPhpInt()).toBe(2L)

            val minHeap = ctx.createObject("SplMinHeap")
            listOf(30L, 10L, 20L).forEach { v ->
                ctx.callMethod(minHeap, "insert", listOf(PhpLiteralCell(PhpValue.PhpInt(v))))
            }
            expect(ctx.callMethod(minHeap, "extract").toPhpInt()).toBe(10L)
            expect(ctx.callMethod(minHeap, "extract").toPhpInt()).toBe(20L)
            expect(ctx.callMethod(minHeap, "extract").toPhpInt()).toBe(30L)

            val maxHeap = ctx.createObject("SplMaxHeap")
            listOf(10L, 30L, 20L).forEach { v ->
                ctx.callMethod(maxHeap, "insert", listOf(PhpLiteralCell(PhpValue.PhpInt(v))))
            }
            expect(ctx.callMethod(maxHeap, "extract").toPhpInt()).toBe(30L)
            expect(ctx.callMethod(maxHeap, "extract").toPhpInt()).toBe(20L)

            val pq = ctx.createObject("SplPriorityQueue")
            ctx.callMethod(pq, "insert", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("low")), PhpLiteralCell(PhpValue.PhpInt(1L))))
            ctx.callMethod(pq, "insert", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("high")), PhpLiteralCell(PhpValue.PhpInt(10L))))
            expect(ctx.callMethod(pq, "extract").toPhpString()).toBe("high")

            val fixed = ctx.callMethod(
                engine.classes["splfixedarray"]!!.instantiate(ctx),
                "fromArray",
                listOf(PhpLiteralCell(PhpValue.PhpArray.listOf(PhpValue.PhpInt(7L), PhpValue.PhpInt(9L))))
            ) as PhpValue.PhpObject
            expect(ctx.callMethod(fixed, "getSize").toPhpInt()).toBe(2L)
            expect(ctx.callMethod(fixed, "offsetGet", listOf(PhpLiteralCell(PhpValue.PhpInt(1L)))).toPhpInt()).toBe(9L)

            val storage = ctx.createObject("SplObjectStorage")
            val obj1 = ctx.createObject("stdClass")
            val obj2 = ctx.createObject("stdClass")
            ctx.callMethod(storage, "attach", listOf(PhpLiteralCell(obj1), PhpLiteralCell(PhpValue.PhpString.fromString("meta1"))))
            expect(ctx.callMethod(storage, "contains", listOf(PhpLiteralCell(obj1))).isTruthy()).toBe(true)
            expect(ctx.callMethod(storage, "contains", listOf(PhpLiteralCell(obj2))).isTruthy()).toBe(false)
            expect(ctx.callMethod(storage, "offsetGet", listOf(PhpLiteralCell(obj1))).toPhpString()).toBe("meta1")
            expect(ctx.callFunction("spl_object_id", listOf(PhpLiteralCell(obj1))).toPhpInt()).toBe(obj1.objectId.toLong())
            expect(ctx.callFunction("spl_object_hash", listOf(PhpLiteralCell(obj1))).toPhpString().length).toBe(32)
        }

        it("supports ArrayObject, RecursiveIteratorIterator, RegexIterator, spl_autoload_register, and reflection helpers") {
            val engine = PhpEngine(extensions = listOf(SplExtension()))
            val ctx = engine.createContext()

            val nested = PhpValue.PhpArray.assocOf(
                "a" to PhpValue.PhpInt(1L),
                "b" to PhpValue.PhpArray.listOf(PhpValue.PhpInt(2L), PhpValue.PhpInt(3L))
            )
            val recArr = ctx.createObject("RecursiveArrayIterator", listOf(PhpLiteralCell(nested)))
            val rii = ctx.createObject("RecursiveIteratorIterator", listOf(PhpLiteralCell(recArr)))
            val leaves = ctx.callFunction("iterator_to_array", listOf(PhpLiteralCell(rii), PhpLiteralCell(PhpValue.PhpBool.FALSE))) as PhpValue.PhpArray
            expect(leaves.values().map { it.toPhpInt() }).toEqual(listOf(1L, 2L, 3L))

            val words = PhpValue.PhpArray.listOf(
                PhpValue.PhpString.fromString("alpha"),
                PhpValue.PhpString.fromString("beta"),
                PhpValue.PhpString.fromString("apricot")
            )
            val arrIter = ctx.createObject("ArrayIterator", listOf(PhpLiteralCell(words)))
            val regexIter = ctx.createObject("RegexIterator", listOf(PhpLiteralCell(arrIter), PhpLiteralCell(PhpValue.PhpString.fromString("/^a/"))))
            val filtered = ctx.callFunction("iterator_to_array", listOf(PhpLiteralCell(regexIter), PhpLiteralCell(PhpValue.PhpBool.FALSE))) as PhpValue.PhpArray
            expect(filtered.values().map { it.toPhpString() }).toEqual(listOf("alpha", "apricot"))

            val resolvedNames = mutableListOf<String>()
            val loader = PhpValue.PhpClosure { callCtx, args ->
                val clsName = args.getOrNull(0)?.get()?.toPhpString() ?: ""
                resolvedNames.add(clsName)
                if (clsName == "Lazy\\Widget") {
                    val meta = PhpClassMeta("Lazy\\Widget")
                    callCtx.classes[meta.registryName] = meta
                }
                PhpValue.PhpNull
            }
            expect(ctx.callFunction("spl_autoload_register", listOf(PhpLiteralCell(loader))).isTruthy()).toBe(true)
            val widgetMeta = ctx.tryResolveClass("Lazy\\Widget")
            expect(widgetMeta?.name).toBe("Lazy\\Widget")
            expect(resolvedNames).toEqual(listOf("Lazy\\Widget"))

            val parents = ctx.callFunction("class_parents", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("SplStack")))) as PhpValue.PhpArray
            expect(parents["SplDoublyLinkedList"] != null).toBe(true)
            val ifaces = ctx.callFunction("class_implements", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("SplStack")))) as PhpValue.PhpArray
            expect(ifaces["Iterator"] != null).toBe(true)
            expect(ifaces["Countable"] != null).toBe(true)
        }

        it("supports SplFileInfo, SplFileObject, DirectoryIterator, and RecursiveDirectoryIterator on real temp directories") {
            val engine = PhpEngine(extensions = listOf(SplExtension()))
            val ctx = engine.createContext()

            val suffix = KNodeCrypto.randomBytes(6).toString(com.nexustools.knode.buffer.KNodeBufferEncoding.HEX)
            val tmpRoot = KNodePath.join(KNodeOs.tmpdir(), "kphp_spl_test_$suffix")
            val subDir = KNodePath.join(tmpRoot, "sub")
            KNodeFs.mkdirSync(subDir, KNodeFsMkdirOptions(recursive = true))
            val fileA = KNodePath.join(tmpRoot, "root.txt")
            val fileB = KNodePath.join(subDir, "leaf.txt")
            KNodeFs.writeFileSync(fileA, KNodeBuffer.wrap("line1\nline2\n".encodeToByteArray()), 0b110100100)
            KNodeFs.writeFileSync(fileB, KNodeBuffer.wrap("nested".encodeToByteArray()), 0b110100100)

            try {
                val info = ctx.createObject("SplFileInfo", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(fileA))))
                expect(ctx.callMethod(info, "getFilename").toPhpString()).toBe("root.txt")
                expect(ctx.callMethod(info, "getExtension").toPhpString()).toBe("txt")
                expect(ctx.callMethod(info, "isFile").isTruthy()).toBe(true)
                expect(ctx.callMethod(info, "getSize").toPhpInt()).toBe(12L)

                val fileObj = ctx.callMethod(info, "openFile", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("r")))) as PhpValue.PhpObject
                ctx.callMethod(fileObj, "setFlags", listOf(PhpLiteralCell(PhpValue.PhpInt(SplFileInfoState.DROP_NEW_LINE.toLong()))))
                val lines = ctx.callFunction("iterator_to_array", listOf(PhpLiteralCell(fileObj), PhpLiteralCell(PhpValue.PhpBool.FALSE))) as PhpValue.PhpArray
                expect(lines.values().map { it.toPhpString() }).toEqual(listOf("line1", "line2"))

                val rdi = ctx.createObject("RecursiveDirectoryIterator", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(tmpRoot))))
                val rii = ctx.createObject("RecursiveIteratorIterator", listOf(PhpLiteralCell(rdi)))
                val walked = ctx.callFunction("iterator_to_array", listOf(PhpLiteralCell(rii), PhpLiteralCell(PhpValue.PhpBool.FALSE))) as PhpValue.PhpArray
                val filenames = walked.values().map {
                    ctx.callMethod(it, "getFilename").toPhpString()
                }.sorted()
                expect(filenames).toEqual(listOf("leaf.txt", "root.txt"))
            } finally {
                try { KNodeFs.unlinkSync(fileB) } catch (_: Throwable) {}
                try { KNodeFs.unlinkSync(fileA) } catch (_: Throwable) {}
                try { KNodeFs.rmdirSync(subDir) } catch (_: Throwable) {}
                try { KNodeFs.rmdirSync(tmpRoot) } catch (_: Throwable) {}
            }
        }
    }
}
