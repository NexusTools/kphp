package com.nexustools.kphp.extensions.spl

import com.nexustools.knode.buffer.KNodeBuffer
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.JestSuiteNode
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.jestSuite
import com.nexustools.knode.model.KNodeFsMkdirOptions
import com.nexustools.knode.model.KNodeFsRmOptions
import com.nexustools.knode.modules.fs.KNodeFs
import com.nexustools.knode.modules.os.KNodeOs
import com.nexustools.knode.modules.path.KNodePath
import com.nexustools.kphp.abi.KphpAbiValue
import com.nexustools.kphp.abi.KphpInMemoryExtensionRegistrar
import com.nexustools.kphp.runtime.PhpClassMeta
import com.nexustools.kphp.runtime.PhpEngine
import com.nexustools.kphp.runtime.PhpFunction
import com.nexustools.kphp.runtime.PhpLiteralCell
import com.nexustools.kphp.runtime.PhpMethodMeta
import com.nexustools.kphp.runtime.PhpValue
import com.nexustools.kphp.runtime.PhpVisibility

@JestSuite
val splCoverageClosureSuite: JestSuiteNode = jestSuite("SplCoverageClosureSuite") {
    describe("SPL data structures, heaps, object storage, array containers, and error guards") {
        it("covers SplDoublyLinkedList modes/mutations, SplHeap/PriorityQueue, SplObjectStorage, SplFixedArray, and ArrayObject") {
            val engine = PhpEngine(extensions = listOf(SplExtension()))
            val ctx = engine.createContext()

            // SplDoublyLinkedList: push, pop, shift, unshift, bottom, top, add, prev, offset*, IT_MODE_DELETE
            val dll = ctx.createObject("SplDoublyLinkedList")
            expect(ctx.callMethod(dll, "isEmpty")).toBe(PhpValue.PhpBool.TRUE)
            var emptyPopThrew = false
            try {
                ctx.callMethod(dll, "pop")
            } catch (_: IllegalStateException) {
                emptyPopThrew = true
            }
            expect(emptyPopThrew).toBe(true)

            ctx.callMethod(dll, "push", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("b"))))
            ctx.callMethod(dll, "unshift", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("a"))))
            ctx.callMethod(dll, "add", listOf(PhpLiteralCell(PhpValue.PhpInt(2L)), PhpLiteralCell(PhpValue.PhpString.fromString("c"))))
            expect(ctx.callMethod(dll, "count").toPhpInt()).toBe(3L)
            expect(ctx.callMethod(dll, "bottom").toPhpString()).toBe("a")
            expect(ctx.callMethod(dll, "top").toPhpString()).toBe("c")
            expect(ctx.callMethod(dll, "offsetExists", listOf(PhpLiteralCell(PhpValue.PhpInt(1L))))).toBe(PhpValue.PhpBool.TRUE)
            expect(ctx.callMethod(dll, "offsetGet", listOf(PhpLiteralCell(PhpValue.PhpInt(1L)))).toPhpString()).toBe("b")
            ctx.callMethod(dll, "offsetSet", listOf(PhpLiteralCell(PhpValue.PhpInt(1L)), PhpLiteralCell(PhpValue.PhpString.fromString("B2"))))
            ctx.callMethod(dll, "rewind")
            ctx.callMethod(dll, "next")
            expect(ctx.callMethod(dll, "key").toPhpInt()).toBe(1L)
            ctx.callMethod(dll, "prev")
            expect(ctx.callMethod(dll, "current").toPhpString()).toBe("a")

            ctx.callMethod(dll, "setIteratorMode", listOf(PhpLiteralCell(PhpValue.PhpInt((SplListState.IT_MODE_FIFO or SplListState.IT_MODE_DELETE).toLong()))))
            expect(ctx.callMethod(dll, "getIteratorMode").toPhpInt()).toBe((SplListState.IT_MODE_FIFO or SplListState.IT_MODE_DELETE).toLong())
            val consumed = ctx.callFunction("iterator_to_array", listOf(PhpLiteralCell(dll), PhpLiteralCell(PhpValue.PhpBool.FALSE))) as PhpValue.PhpArray
            expect(consumed.size).toBe(3)
            expect(ctx.callMethod(dll, "isEmpty")).toBe(PhpValue.PhpBool.TRUE)

            ctx.callMethod(dll, "push", listOf(PhpLiteralCell(PhpValue.PhpInt(10L))))
            ctx.callMethod(dll, "push", listOf(PhpLiteralCell(PhpValue.PhpInt(20L))))
            ctx.callMethod(dll, "offsetUnset", listOf(PhpLiteralCell(PhpValue.PhpInt(0L))))
            expect(ctx.callMethod(dll, "shift").toPhpInt()).toBe(20L)

            // Custom SplHeap subclass + SplPriorityQueue EXTR_BOTH / EXTR_PRIORITY + iteration
            val customHeapMeta = PhpClassMeta(
                name = "CustomDescHeap",
                parentClass = engine.classes["splheap"],
                ownMethods = linkedMapOf(
                    "compare" to PhpMethodMeta("compare", PhpVisibility.PUBLIC, declaringClassName = "CustomDescHeap") { _, _, args ->
                        val a = args[0].get().toPhpInt()
                        val b = args[1].get().toPhpInt()
                        PhpValue.PhpInt(a.compareTo(b).toLong())
                    }
                )
            )
            engine.registerClass(customHeapMeta)
            val ch = ctx.createObject("CustomDescHeap")
            ctx.callMethod(ch, "insert", listOf(PhpLiteralCell(PhpValue.PhpInt(5L))))
            ctx.callMethod(ch, "insert", listOf(PhpLiteralCell(PhpValue.PhpInt(15L))))
            ctx.callMethod(ch, "insert", listOf(PhpLiteralCell(PhpValue.PhpInt(10L))))
            expect(ctx.callMethod(ch, "top").toPhpInt()).toBe(15L)
            expect(ctx.callMethod(ch, "isCorrupted")).toBe(PhpValue.PhpBool.FALSE)
            ctx.callMethod(ch, "recoverFromCorruption")
            expect((ctx.callFunction("iterator_to_array", listOf(PhpLiteralCell(ch), PhpLiteralCell(PhpValue.PhpBool.FALSE))) as PhpValue.PhpArray).values().map { it.toPhpInt() })
                .toEqual(listOf(15L, 10L, 5L))

            val pq = ctx.createObject("SplPriorityQueue")
            ctx.callMethod(pq, "setExtractFlags", listOf(PhpLiteralCell(PhpValue.PhpInt(SplHeapState.EXTR_BOTH.toLong()))))
            expect(ctx.callMethod(pq, "getExtractFlags").toPhpInt()).toBe(SplHeapState.EXTR_BOTH.toLong())
            ctx.callMethod(pq, "insert", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("task")), PhpLiteralCell(PhpValue.PhpInt(9L))))
            val pqBoth = ctx.callMethod(pq, "top") as PhpValue.PhpArray
            expect(pqBoth["data"]?.toPhpString()).toBe("task")
            expect(pqBoth["priority"]?.toPhpInt()).toBe(9L)
            ctx.callMethod(pq, "setExtractFlags", listOf(PhpLiteralCell(PhpValue.PhpInt(SplHeapState.EXTR_PRIORITY.toLong()))))
            expect(ctx.callMethod(pq, "extract").toPhpInt()).toBe(9L)

            // SplObjectStorage full set ops + iteration + info
            val s1 = ctx.createObject("SplObjectStorage")
            val s2 = ctx.createObject("SplObjectStorage")
            val oA = ctx.createObject("stdClass")
            val oB = ctx.createObject("stdClass")
            val oC = ctx.createObject("stdClass")
            ctx.callMethod(s1, "offsetSet", listOf(PhpLiteralCell(oA), PhpLiteralCell(PhpValue.PhpString.fromString("dA"))))
            ctx.callMethod(s1, "attach", listOf(PhpLiteralCell(oB), PhpLiteralCell(PhpValue.PhpString.fromString("dB"))))
            ctx.callMethod(s2, "attach", listOf(PhpLiteralCell(oB), PhpLiteralCell(PhpValue.PhpString.fromString("dB2"))))
            ctx.callMethod(s2, "attach", listOf(PhpLiteralCell(oC), PhpLiteralCell(PhpValue.PhpString.fromString("dC"))))
            expect(ctx.callMethod(s1, "getHash", listOf(PhpLiteralCell(oA))).toPhpString().length).toBe(32)

            ctx.callMethod(s1, "rewind")
            expect(ctx.callMethod(s1, "getInfo").toPhpString()).toBe("dA")
            ctx.callMethod(s1, "setInfo", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("dA2"))))
            expect(ctx.callMethod(s1, "getInfo").toPhpString()).toBe("dA2")
            expect(ctx.callMethod(s1, "key").toPhpInt()).toBe(0L)
            ctx.callMethod(s1, "next")
            expect(ctx.callMethod(s1, "current")).toBe(oB)

            ctx.callMethod(s1, "addAll", listOf(PhpLiteralCell(s2)))
            expect(ctx.callMethod(s1, "count").toPhpInt()).toBe(3L)
            ctx.callMethod(s1, "removeAllExcept", listOf(PhpLiteralCell(s2)))
            expect(ctx.callMethod(s1, "contains", listOf(PhpLiteralCell(oA)))).toBe(PhpValue.PhpBool.FALSE)
            ctx.callMethod(s1, "removeAll", listOf(PhpLiteralCell(s2)))
            expect(ctx.callMethod(s1, "count").toPhpInt()).toBe(0L)
            ctx.callMethod(s1, "attach", listOf(PhpLiteralCell(oA)))
            ctx.callMethod(s1, "detach", listOf(PhpLiteralCell(oA)))

            // SplFixedArray setSize, fromArray(saveIndexes=false), toArray, offsetUnset, out-of-bounds
            val fixed = ctx.callMethod(
                engine.classes["splfixedarray"]!!.instantiate(ctx),
                "fromArray",
                listOf(PhpLiteralCell(PhpValue.PhpArray.assocOf("x" to PhpValue.PhpInt(11L), "y" to PhpValue.PhpInt(22L))), PhpLiteralCell(PhpValue.PhpBool.FALSE))
            ) as PhpValue.PhpObject
            expect(ctx.callMethod(fixed, "getSize").toPhpInt()).toBe(2L)
            ctx.callMethod(fixed, "setSize", listOf(PhpLiteralCell(PhpValue.PhpInt(3L))))
            ctx.callMethod(fixed, "offsetSet", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("2")), PhpLiteralCell(PhpValue.PhpInt(33L))))
            ctx.callMethod(fixed, "offsetUnset", listOf(PhpLiteralCell(PhpValue.PhpInt(1L))))
            val fixedArr = ctx.callMethod(fixed, "toArray") as PhpValue.PhpArray
            expect(fixedArr[1L]).toBe(PhpValue.PhpNull)
            expect(fixedArr[2L]?.toPhpInt()).toBe(33L)
            var fixedOob = false
            try {
                ctx.callMethod(fixed, "offsetSet", listOf(PhpLiteralCell(PhpValue.PhpInt(99L)), PhpLiteralCell(PhpValue.PhpInt(1L))))
            } catch (_: IndexOutOfBoundsException) {
                fixedOob = true
            }
            expect(fixedOob).toBe(true)

            // ArrayObject & ArrayIterator: append, sort methods, seek, iteratorClass, exchangeArray
            val ao = ctx.createObject("ArrayObject", listOf(PhpLiteralCell(PhpValue.PhpArray.assocOf("b" to PhpValue.PhpString.fromString("img2"), "a" to PhpValue.PhpString.fromString("img10")))))
            ctx.callMethod(ao, "append", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("img1"))))
            ctx.callMethod(ao, "setFlags", listOf(PhpLiteralCell(PhpValue.PhpInt(SplArrayState.ARRAY_AS_PROPS.toLong()))))
            expect(ctx.callMethod(ao, "getFlags").toPhpInt()).toBe(SplArrayState.ARRAY_AS_PROPS.toLong())
            ctx.callMethod(ao, "natsort")
            expect((ctx.callMethod(ao, "getArrayCopy") as PhpValue.PhpArray).values().map { it.toPhpString() }).toEqual(listOf("img1", "img2", "img10"))
            ctx.callMethod(ao, "natcasesort")
            ctx.callMethod(ao, "asort")
            ctx.callMethod(ao, "ksort")
            ctx.callMethod(ao, "uasort", listOf(PhpLiteralCell(PhpValue.PhpClosure { _, a -> PhpValue.PhpInt(a[0].get().toPhpString().compareTo(a[1].get().toPhpString()).toLong()) })))
            ctx.callMethod(ao, "uksort", listOf(PhpLiteralCell(PhpValue.PhpClosure { _, a -> PhpValue.PhpInt(a[0].get().toPhpString().compareTo(a[1].get().toPhpString()).toLong()) })))
            ctx.callMethod(ao, "setIteratorClass", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("ArrayIterator"))))
            expect(ctx.callMethod(ao, "getIteratorClass").toPhpString()).toBe("ArrayIterator")
            val iter = ctx.callMethod(ao, "getIterator")
            ctx.callMethod(iter, "seek", listOf(PhpLiteralCell(PhpValue.PhpInt(1L))))
            expect(ctx.callMethod(iter, "valid")).toBe(PhpValue.PhpBool.TRUE)
            ctx.callMethod(ao, "exchangeArray", listOf(PhpLiteralCell(PhpValue.PhpArray.listOf(PhpValue.PhpInt(7L)))))
            expect(ctx.callMethod(ao, "count").toPhpInt()).toBe(1L)

            ctx.close()
            engine.close()
        }
    }

    describe("Outer iterators (RecursiveIteratorIterator, FilterIterator, RegexIterator), filesystem iterators, and SPL helpers") {
        it("covers RecursiveIteratorIterator modes/depth/CATCH_GET_CHILD, FilterIterator, RegexIterator modes, and autoload/iterator helpers") {
            val engine = PhpEngine(extensions = listOf(SplExtension()))
            val ctx = engine.createContext()

            val nested = PhpValue.PhpArray.assocOf(
                "root1" to PhpValue.PhpArray.listOf(PhpValue.PhpString.fromString("leafA"), PhpValue.PhpString.fromString("leafB")),
                "leafC" to PhpValue.PhpInt(3L)
            )
            val recIter = ctx.createObject("RecursiveArrayIterator", listOf(PhpLiteralCell(nested)))

            val selfFirst = ctx.createObject("RecursiveIteratorIterator", listOf(PhpLiteralCell(recIter), PhpLiteralCell(PhpValue.PhpInt(SplOuterIteratorState.SELF_FIRST.toLong()))))
            ctx.callMethod(selfFirst, "setMaxDepth", listOf(PhpLiteralCell(PhpValue.PhpInt(1L))))
            expect(ctx.callMethod(selfFirst, "getMaxDepth").toPhpInt()).toBe(1L)
            ctx.callMethod(selfFirst, "rewind")
            expect(ctx.callMethod(selfFirst, "getInnerIterator")).toBe(recIter)
            expect(ctx.callMethod(selfFirst, "getSubIterator")).toBeNotNull()
            expect(ctx.callMethod(selfFirst, "getDepth").toPhpInt()).toBe(0L)
            val selfFirstArr = ctx.callFunction("iterator_to_array", listOf(PhpLiteralCell(selfFirst), PhpLiteralCell(PhpValue.PhpBool.FALSE))) as PhpValue.PhpArray
            expect(selfFirstArr.size).toBe(4)

            val childFirst = ctx.createObject("RecursiveIteratorIterator", listOf(PhpLiteralCell(recIter), PhpLiteralCell(PhpValue.PhpInt(SplOuterIteratorState.CHILD_FIRST.toLong()))))
            val childFirstArr = ctx.callFunction("iterator_to_array", listOf(PhpLiteralCell(childFirst), PhpLiteralCell(PhpValue.PhpBool.FALSE))) as PhpValue.PhpArray
            expect(childFirstArr.size).toBe(4)

            // FilterIterator custom subclass
            val evenFilterMeta = PhpClassMeta(
                name = "EvenFilterIterator",
                parentClass = engine.classes["filteriterator"],
                ownMethods = linkedMapOf(
                    "accept" to PhpMethodMeta("accept", PhpVisibility.PUBLIC) { c, self, _ ->
                        val inner = c.callMethod(self!!, "getInnerIterator")
                        val v = c.callMethod(inner, "current").toPhpInt()
                        PhpValue.PhpBool.of(v % 2L == 0L)
                    }
                )
            )
            engine.registerClass(evenFilterMeta)
            val numIter = ctx.createObject("ArrayIterator", listOf(PhpLiteralCell(PhpValue.PhpArray.listOf(PhpValue.PhpInt(1L), PhpValue.PhpInt(2L), PhpValue.PhpInt(3L), PhpValue.PhpInt(4L)))))
            val evenIter = ctx.createObject("EvenFilterIterator", listOf(PhpLiteralCell(numIter)))
            expect(ctx.callFunction("iterator_count", listOf(PhpLiteralCell(evenIter))).toPhpInt()).toBe(2L)

            // RegexIterator across GET_MATCH, ALL_MATCHES, SPLIT, REPLACE, USE_KEY, INVERT_MATCH, and LRU cache (>256 patterns)
            val srcMap = PhpValue.PhpArray.assocOf(
                "item_1" to PhpValue.PhpString.fromString("id=10,id=20"),
                "other" to PhpValue.PhpString.fromString("skip")
            )
            val mapIter = ctx.createObject("ArrayIterator", listOf(PhpLiteralCell(srcMap)))

            val getMatch = ctx.createObject("RegexIterator", listOf(
                PhpLiteralCell(mapIter),
                PhpLiteralCell(PhpValue.PhpString.fromString("/id=(\\d+)/")),
                PhpLiteralCell(PhpValue.PhpInt(SplOuterIteratorState.REGEX_GET_MATCH.toLong()))
            ))
            expect(ctx.callMethod(getMatch, "getRegex").toPhpString()).toBe("/id=(\\d+)/")
            expect(ctx.callMethod(getMatch, "getMode").toPhpInt()).toBe(SplOuterIteratorState.REGEX_GET_MATCH.toLong())
            val gmRes = ctx.callFunction("iterator_to_array", listOf(PhpLiteralCell(getMatch))) as PhpValue.PhpArray
            expect((gmRes["item_1"] as PhpValue.PhpArray)[1L]?.toPhpString()).toBe("10")

            val allMatches = ctx.createObject("RegexIterator", listOf(
                PhpLiteralCell(mapIter),
                PhpLiteralCell(PhpValue.PhpString.fromString("(id=(\\d+))i")),
                PhpLiteralCell(PhpValue.PhpInt(SplOuterIteratorState.REGEX_ALL_MATCHES.toLong()))
            ))
            val amRes = ctx.callFunction("iterator_to_array", listOf(PhpLiteralCell(allMatches))) as PhpValue.PhpArray
            expect(((amRes["item_1"] as PhpValue.PhpArray)[1L] as PhpValue.PhpArray).size).toBe(2)

            val splitIter = ctx.createObject("RegexIterator", listOf(
                PhpLiteralCell(mapIter),
                PhpLiteralCell(PhpValue.PhpString.fromString("[,=]")),
                PhpLiteralCell(PhpValue.PhpInt(SplOuterIteratorState.REGEX_SPLIT.toLong())),
                PhpLiteralCell(PhpValue.PhpInt(SplOuterIteratorState.USE_KEY.toLong() or SplOuterIteratorState.INVERT_MATCH.toLong()))
            ))
            expect(ctx.callMethod(splitIter, "getFlags").toPhpInt()).toBe((SplOuterIteratorState.USE_KEY or SplOuterIteratorState.INVERT_MATCH).toLong())
            expect(ctx.callFunction("iterator_count", listOf(PhpLiteralCell(splitIter))).toPhpInt()).toBe(2L)

            val replaceIter = ctx.createObject("RegexIterator", listOf(
                PhpLiteralCell(mapIter),
                PhpLiteralCell(PhpValue.PhpString.fromString("/\\d+/")),
                PhpLiteralCell(PhpValue.PhpInt(SplOuterIteratorState.REGEX_REPLACE.toLong()))
            ))
            val repArr = ctx.callFunction("iterator_to_array", listOf(PhpLiteralCell(replaceIter))) as PhpValue.PhpArray
            expect(repArr["item_1"]?.toPhpString()).toBe("id=,id=")

            // Exercise LRU cache eviction (> 256 patterns)
            for (i in 0 until 260) {
                val r = ctx.createObject("RegexIterator", listOf(PhpLiteralCell(mapIter), PhpLiteralCell(PhpValue.PhpString.fromString("/p$i/"))))
                ctx.callMethod(r, "rewind")
            }

            // RecursiveRegexIterator
            val rri = ctx.createObject("RecursiveRegexIterator", listOf(
                PhpLiteralCell(recIter),
                PhpLiteralCell(PhpValue.PhpString.fromString("/^leaf/"))
            ))
            val riiRegex = ctx.createObject("RecursiveIteratorIterator", listOf(PhpLiteralCell(rri)))
            expect(ctx.callFunction("iterator_count", listOf(PhpLiteralCell(riiRegex))).toPhpInt() >= 2L).toBe(true)

            // iterator_apply + spl_classes + spl_autoload_* + class_uses
            var applied = 0L
            ctx.callFunction("iterator_apply", listOf(
                PhpLiteralCell(numIter),
                PhpLiteralCell(PhpValue.PhpClosure { _, a -> applied += a[1].get().toPhpInt(); PhpValue.PhpBool.TRUE }),
                PhpLiteralCell(PhpValue.PhpArray.listOf(PhpValue.PhpInt(2L)))
            ))
            expect(applied).toBe(8L)
            expect((ctx.callFunction("spl_classes") as PhpValue.PhpArray)["SplStack"]?.toPhpString()).toBe("SplStack")
            expect(ctx.callFunction("class_uses", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("SplStack")))) is PhpValue.PhpArray).toBe(true)

            val loaderCb = PhpValue.PhpClosure { _, _ -> PhpValue.PhpNull }
            ctx.callFunction("spl_autoload_register", listOf(PhpLiteralCell(loaderCb), PhpLiteralCell(PhpValue.PhpBool.TRUE), PhpLiteralCell(PhpValue.PhpBool.TRUE)))
            expect((ctx.callFunction("spl_autoload_functions") as PhpValue.PhpArray).size >= 1).toBe(true)
            expect(ctx.callFunction("spl_autoload_extensions", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(".php,.inc")))).toPhpString()).toBe(".php,.inc")
            ctx.callFunction("spl_autoload_call", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("Missing\\Cls"))))
            expect(ctx.callFunction("spl_autoload_unregister", listOf(PhpLiteralCell(loaderCb)))).toBe(PhpValue.PhpBool.TRUE)

            ctx.close()
            engine.close()
        }

        it("covers SplFileInfo, SplFileObject CSV/write/seek, DirectoryIterator, FilesystemIterator, and RecursiveDirectoryIterator") {
            val tempDir = KNodeFs.mkdtempSync(KNodePath.join(KNodeOs.tmpdir(), "kphp_spl_fs_"))
            val subDir = KNodePath.join(tempDir, "sub")
            val csvFile = KNodePath.join(tempDir, "data.csv")
            val writeFile = KNodePath.join(subDir, "notes.txt")
            try {
                KNodeFs.mkdirSync(subDir, KNodeFsMkdirOptions(recursive = true))
                KNodeFs.writeFileSync(csvFile, KNodeBuffer.from("a,\"b,c\"\n\nd,e\n"))
                KNodeFs.writeFileSync(writeFile, KNodeBuffer.from("hello"))

                val engine = PhpEngine(extensions = listOf(SplExtension()))
                val ctx = engine.createContext()

                // SplFileInfo metadata methods
                val info = ctx.createObject("SplFileInfo", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(csvFile))))
                expect(ctx.callMethod(info, "getFilename").toPhpString()).toBe("data.csv")
                expect(ctx.callMethod(info, "getBasename", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(".csv")))).toPhpString()).toBe("data")
                expect(ctx.callMethod(info, "getExtension").toPhpString()).toBe("csv")
                expect(ctx.callMethod(info, "getPath").toPhpString()).toBe(tempDir.replace('\\', '/'))
                expect(ctx.callMethod(info, "getRealPath").toPhpString().isNotEmpty()).toBe(true)
                expect(ctx.callMethod(info, "isFile")).toBe(PhpValue.PhpBool.TRUE)
                expect(ctx.callMethod(info, "isDir")).toBe(PhpValue.PhpBool.FALSE)
                expect(ctx.callMethod(info, "isLink")).toBe(PhpValue.PhpBool.FALSE)
                expect(ctx.callMethod(info, "getSize").toPhpInt() > 0L).toBe(true)
                expect(ctx.callMethod(info, "getMTime").toPhpInt() > 0L).toBe(true)
                expect(ctx.callMethod(info, "getATime").toPhpInt() >= 0L).toBe(true)
                expect(ctx.callMethod(info, "getCTime").toPhpInt() >= 0L).toBe(true)
                expect(ctx.callMethod(info, "getPerms").toPhpInt() >= 0L).toBe(true)
                expect(ctx.callMethod(info, "getType").toPhpString()).toBe("file")
                expect(ctx.callMethod(info, "isReadable")).toBe(PhpValue.PhpBool.TRUE)
                expect(ctx.callMethod(info, "isWritable")).toBe(PhpValue.PhpBool.TRUE)
                expect(ctx.callMethod(info, "__toString").toPhpString()).toBe(csvFile.replace('\\', '/'))

                // SplFileObject flags, CSV, fgets, fseek/ftell/eof, fwrite, line iteration
                val fo = ctx.callMethod(info, "openFile", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("r"))))
                ctx.callMethod(fo, "setCsvControl", listOf(
                    PhpLiteralCell(PhpValue.PhpString.fromString(",")),
                    PhpLiteralCell(PhpValue.PhpString.fromString("\"")),
                    PhpLiteralCell(PhpValue.PhpString.fromString("\\"))
                ))
                val csvRow = ctx.callMethod(fo, "fgetcsv") as PhpValue.PhpArray
                expect(csvRow[1L]?.toPhpString()).toBe("b,c")
                ctx.callMethod(fo, "fseek", listOf(PhpLiteralCell(PhpValue.PhpInt(0L)), PhpLiteralCell(PhpValue.PhpInt(0L))))
                expect(ctx.callMethod(fo, "ftell").toPhpInt()).toBe(0L)
                expect(ctx.callMethod(fo, "eof")).toBe(PhpValue.PhpBool.FALSE)
                ctx.callMethod(fo, "setFlags", listOf(PhpLiteralCell(PhpValue.PhpInt((SplFileInfoState.DROP_NEW_LINE or SplFileInfoState.SKIP_EMPTY).toLong()))))
                expect(ctx.callMethod(fo, "getFlags").toPhpInt()).toBe((SplFileInfoState.DROP_NEW_LINE or SplFileInfoState.SKIP_EMPTY).toLong())
                ctx.callMethod(fo, "rewind")
                expect(ctx.callMethod(fo, "valid")).toBe(PhpValue.PhpBool.TRUE)
                expect(ctx.callMethod(fo, "current").toPhpString()).toBe("a,\"b,c\"")
                ctx.callMethod(fo, "seek", listOf(PhpLiteralCell(PhpValue.PhpInt(1L))))
                expect(ctx.callMethod(fo, "current").toPhpString()).toBe("d,e")
                expect(ctx.callMethod(fo, "fgets").toPhpString()).toBe("a,\"b,c\"")

                val foWrite = ctx.createObject("SplFileObject", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(writeFile)), PhpLiteralCell(PhpValue.PhpString.fromString("a"))))
                expect(ctx.callMethod(foWrite, "fwrite", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("!")), PhpLiteralCell(PhpValue.PhpInt(1L)))).toPhpInt()).toBe(1L)
                expect(KNodeFs.readFileSync(writeFile).toString()).toBe("hello!")

                // DirectoryIterator, FilesystemIterator, RecursiveDirectoryIterator + RecursiveIteratorIterator
                val dirIt = ctx.createObject("DirectoryIterator", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(tempDir))))
                var sawDot = false
                ctx.callMethod(dirIt, "rewind")
                while (ctx.callMethod(dirIt, "valid").isTruthy()) {
                    if (ctx.callMethod(dirIt, "isDot").isTruthy()) sawDot = true
                    ctx.callMethod(dirIt, "next")
                }
                expect(sawDot).toBe(true)

                val fsIt = ctx.createObject("FilesystemIterator", listOf(
                    PhpLiteralCell(PhpValue.PhpString.fromString(tempDir)),
                    PhpLiteralCell(PhpValue.PhpInt((SplFileInfoState.KEY_AS_FILENAME or SplFileInfoState.CURRENT_AS_PATHNAME).toLong()))
                ))
                ctx.callMethod(fsIt, "rewind")
                expect(ctx.callMethod(fsIt, "valid")).toBe(PhpValue.PhpBool.TRUE)
                expect(ctx.callMethod(fsIt, "current").toPhpString().startsWith(tempDir.replace('\\', '/'))).toBe(true)

                val recDir = ctx.createObject("RecursiveDirectoryIterator", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(tempDir))))
                val recTree = ctx.createObject("RecursiveIteratorIterator", listOf(PhpLiteralCell(recDir)))
                val treeFiles = ctx.callFunction("iterator_to_array", listOf(PhpLiteralCell(recTree), PhpLiteralCell(PhpValue.PhpBool.FALSE))) as PhpValue.PhpArray
                expect(treeFiles.size >= 2).toBe(true)

                ctx.close()
                engine.close()
            } finally {
                KNodeFs.rmSync(tempDir, KNodeFsRmOptions(recursive = true, force = true))
            }
        }

        it("registers cleanly in KphpInMemoryExtensionRegistrar") {
            val reg = KphpInMemoryExtensionRegistrar()
            SplExtension().register(reg)
            expect(reg.invokeFunction("spl_autoload_extensions").asString()).toBe(".inc,.php")
            expect(reg.invokeFunction("spl_autoload_register", listOf(KphpAbiValue.Null, KphpAbiValue.Bool(false), KphpAbiValue.Bool(true)))).toEqual(KphpAbiValue.Bool(true))
            expect(reg.invokeFunction("spl_autoload_functions").asString().isNotEmpty()).toBe(true)
            expect(reg.invokeFunction("spl_autoload", listOf(KphpAbiValue.Str("Missing\\Thing"), KphpAbiValue.Null))).toBe(KphpAbiValue.Null)
            expect(reg.invokeFunction("iterator_to_array", listOf(KphpAbiValue.FloatVal(1.5))).asString()).toBe("Array")
            expect(reg.invokeFunction("spl_autoload_unregister", listOf(KphpAbiValue.Bytes("spl_autoload".encodeToByteArray())))).toEqual(KphpAbiValue.Bool(true))
            expect(reg.invokeFunction("class_parents", listOf(KphpAbiValue.IntVal(1L)))).toEqual(KphpAbiValue.Bool(false))
            reg.shutdown()
        }

        it("covers SplHeap/Min/Max/PriorityQueue, SplFixedArray/ArrayObject, Regex/Dir iterators, and SPL reflection error guards") {
            val tempDir = KNodeFs.mkdtempSync(KNodePath.join(KNodeOs.tmpdir(), "kphp_spl_cov2_"))
            val subDir = KNodePath.join(tempDir, "pkg")
            val autoloadFile = KNodePath.join(subDir, "widget.php")
            val csvFile = KNodePath.join(tempDir, "rows.csv")
            try {
                KNodeFs.mkdirSync(subDir, KNodeFsMkdirOptions(recursive = true))
                KNodeFs.writeFileSync(autoloadFile, KNodeBuffer.from("<?php\n"))
                KNodeFs.writeFileSync(csvFile, KNodeBuffer.from("c1,c2\nc3,c4\n"))

                val engine = PhpEngine(extensions = listOf(SplExtension()))
                var requiredCandidate: String? = null
                engine.registerFunction(PhpFunction("require_once") { c, a ->
                    requiredCandidate = a.getOrNull(0)?.get()?.toPhpString(c)
                    PhpValue.PhpBool.TRUE
                })
                val ctx = engine.createContext()

                // SplDoublyLinkedList: pop on non-empty, offsetSet(null, v), offsetSet(oob, v)
                val dll = ctx.createObject("SplDoublyLinkedList")
                ctx.callMethod(dll, "offsetSet", listOf(PhpLiteralCell(PhpValue.PhpNull), PhpLiteralCell(PhpValue.PhpString.fromString("v1"))))
                ctx.callMethod(dll, "push", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("v2"))))
                expect(ctx.callMethod(dll, "pop").toPhpString()).toBe("v2")
                var dllOob = false
                try {
                    ctx.callMethod(dll, "offsetSet", listOf(PhpLiteralCell(PhpValue.PhpInt(99L)), PhpLiteralCell(PhpValue.PhpInt(1L))))
                } catch (_: IndexOutOfBoundsException) {
                    dllOob = true
                }
                expect(dllOob).toBe(true)

                // SplMinHeap, SplMaxHeap, SplPriorityQueue iterator/inspection methods + compareGeneric
                val minHeap = ctx.createObject("SplMinHeap")
                ctx.callMethod(minHeap, "insert", listOf(PhpLiteralCell(PhpValue.PhpInt(20L))))
                ctx.callMethod(minHeap, "insert", listOf(PhpLiteralCell(PhpValue.PhpFloat(5.5))))
                ctx.callMethod(minHeap, "insert", listOf(PhpLiteralCell(PhpValue.PhpInt(10L))))
                expect(ctx.callMethod(minHeap, "count").toPhpInt()).toBe(3L)
                expect(ctx.callMethod(minHeap, "isEmpty")).toBe(PhpValue.PhpBool.FALSE)
                expect(ctx.callMethod(minHeap, "key").toPhpInt()).toBe(2L)
                expect(ctx.callMethod(minHeap, "top").toPhpFloat()).toBe(5.5)
                ctx.callMethod(minHeap, "next")
                expect(ctx.callMethod(minHeap, "current").toPhpInt()).toBe(10L)

                val maxHeap = ctx.createObject("SplMaxHeap")
                ctx.callMethod(maxHeap, "insert", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("apple"))))
                ctx.callMethod(maxHeap, "insert", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("zebra"))))
                expect(ctx.callMethod(maxHeap, "top").toPhpString()).toBe("zebra")

                val pq = ctx.createObject("SplPriorityQueue")
                expect(ctx.callMethod(pq, "compare", listOf(PhpLiteralCell(PhpValue.PhpInt(2L)), PhpLiteralCell(PhpValue.PhpInt(1L)))).toPhpInt() > 0L).toBe(true)
                expect(ctx.callMethod(pq, "isEmpty")).toBe(PhpValue.PhpBool.TRUE)
                expect(ctx.callMethod(pq, "current")).toBe(PhpValue.PhpNull)
                ctx.callMethod(pq, "insert", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("job")), PhpLiteralCell(PhpValue.PhpInt(5L))))
                expect(ctx.callMethod(pq, "count").toPhpInt()).toBe(1L)
                ctx.callMethod(pq, "rewind")
                expect(ctx.callMethod(pq, "valid")).toBe(PhpValue.PhpBool.TRUE)
                expect(ctx.callMethod(pq, "current").toPhpString()).toBe("job")
                expect(ctx.callMethod(pq, "key").toPhpInt()).toBe(0L)
                ctx.callMethod(pq, "next")
                expect(ctx.callMethod(pq, "isEmpty")).toBe(PhpValue.PhpBool.TRUE)

                // SplObjectStorage valid/offsetExists/offsetGet/offsetUnset + non-object guards
                val stg = ctx.createObject("SplObjectStorage")
                val o1 = ctx.createObject("stdClass")
                ctx.callMethod(stg, "attach", listOf(PhpLiteralCell(o1), PhpLiteralCell(PhpValue.PhpString.fromString("meta"))))
                ctx.callMethod(stg, "rewind")
                expect(ctx.callMethod(stg, "valid")).toBe(PhpValue.PhpBool.TRUE)
                expect(ctx.callMethod(stg, "current")).toBe(o1)
                expect(ctx.callMethod(stg, "offsetExists", listOf(PhpLiteralCell(o1)))).toBe(PhpValue.PhpBool.TRUE)
                expect(ctx.callMethod(stg, "offsetExists", listOf(PhpLiteralCell(PhpValue.PhpInt(1L))))).toBe(PhpValue.PhpBool.FALSE)
                expect(ctx.callMethod(stg, "offsetGet", listOf(PhpLiteralCell(o1))).toPhpString()).toBe("meta")
                expect(ctx.callMethod(stg, "offsetGet", listOf(PhpLiteralCell(PhpValue.PhpInt(1L))))).toBe(PhpValue.PhpNull)
                ctx.callMethod(stg, "offsetSet", listOf(PhpLiteralCell(PhpValue.PhpInt(1L)), PhpLiteralCell(PhpValue.PhpInt(2L))))
                ctx.callMethod(stg, "offsetUnset", listOf(PhpLiteralCell(PhpValue.PhpInt(1L))))
                ctx.callMethod(stg, "offsetUnset", listOf(PhpLiteralCell(o1)))
                expect(ctx.callMethod(stg, "count").toPhpInt()).toBe(0L)

                // SplFixedArray fromArray(saveIndexes=true) with string keys, ArrayObject from ArrayObject / scalar + offsetExists
                val fx = ctx.callMethod(
                    engine.classes["splfixedarray"]!!.instantiate(ctx),
                    "fromArray",
                    listOf(PhpLiteralCell(PhpValue.PhpArray.assocOf("0" to PhpValue.PhpString.fromString("z"), "2" to PhpValue.PhpString.fromString("t"))))
                ) as PhpValue.PhpObject
                expect(ctx.callMethod(fx, "getSize").toPhpInt()).toBe(3L)

                val ao1 = ctx.createObject("ArrayObject", listOf(PhpLiteralCell(PhpValue.PhpArray.assocOf("k" to PhpValue.PhpInt(1L)))))
                val aoFromObj = ctx.createObject("ArrayObject", listOf(PhpLiteralCell(ao1)))
                val aoFromInt = ctx.createObject("ArrayObject", listOf(PhpLiteralCell(PhpValue.PhpInt(42L))))
                expect(ctx.callMethod(aoFromObj, "offsetExists", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("k"))))).toBe(PhpValue.PhpBool.TRUE)
                expect(ctx.callMethod(aoFromInt, "count").toPhpInt()).toBe(0L)

                // RecursiveIteratorIterator::key, RegexIterator::accept, and invalid constructor arg exceptions
                val recArr = ctx.createObject("RecursiveArrayIterator", listOf(PhpLiteralCell(PhpValue.PhpArray.listOf(PhpValue.PhpString.fromString("x")))))
                val rii = ctx.createObject("RecursiveIteratorIterator", listOf(PhpLiteralCell(recArr)))
                ctx.callMethod(rii, "rewind")
                expect(ctx.callMethod(rii, "key").toPhpInt()).toBe(0L)

                val rx = ctx.createObject("RegexIterator", listOf(PhpLiteralCell(recArr), PhpLiteralCell(PhpValue.PhpString.fromString("/x/"))))
                ctx.callMethod(rx, "rewind")
                expect(ctx.callMethod(rx, "accept")).toBe(PhpValue.PhpBool.TRUE)

                for (badCls in listOf("RecursiveIteratorIterator", "RegexIterator", "RecursiveRegexIterator")) {
                    var threw = false
                    try {
                        ctx.createObject(badCls, listOf(PhpLiteralCell(PhpValue.PhpInt(1L))))
                    } catch (_: IllegalArgumentException) {
                        threw = true
                    }
                    expect(threw).toBe(true)
                }

                // SplFileInfo getPathname, SplFileObject fseek(SEEK_CUR/SEEK_END) + READ_CSV current/key, DirectoryIterator/FilesystemIterator/RecursiveDirectoryIterator
                val info = ctx.createObject("SplFileInfo", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(csvFile))))
                expect(ctx.callMethod(info, "getPathname").toPhpString()).toBe(csvFile.replace('\\', '/'))

                val fo = ctx.callMethod(info, "openFile", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("r"))))
                ctx.callMethod(fo, "fseek", listOf(PhpLiteralCell(PhpValue.PhpInt(2L)), PhpLiteralCell(PhpValue.PhpInt(1L))))
                expect(ctx.callMethod(fo, "ftell").toPhpInt()).toBe(2L)
                ctx.callMethod(fo, "fseek", listOf(PhpLiteralCell(PhpValue.PhpInt(-1L)), PhpLiteralCell(PhpValue.PhpInt(2L))))
                expect(ctx.callMethod(fo, "ftell").toPhpInt() > 0L).toBe(true)
                ctx.callMethod(fo, "fseek", listOf(PhpLiteralCell(PhpValue.PhpInt(0L)), PhpLiteralCell(PhpValue.PhpInt(0L))))
                ctx.callMethod(fo, "setFlags", listOf(PhpLiteralCell(PhpValue.PhpInt(SplFileInfoState.READ_CSV.toLong()))))
                ctx.callMethod(fo, "rewind")
                expect(ctx.callMethod(fo, "key").toPhpInt()).toBe(0L)
                expect((ctx.callMethod(fo, "current") as PhpValue.PhpArray)[0L]?.toPhpString()).toBe("c1")
                expect(ctx.callMethod(fo, "key").toPhpInt()).toBe(1L)

                val dirIt = ctx.createObject("DirectoryIterator", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(tempDir))))
                ctx.callMethod(dirIt, "rewind")
                expect(ctx.callMethod(dirIt, "current")).toBe(dirIt)
                expect(ctx.callMethod(dirIt, "key").toPhpInt()).toBe(0L)
                expect(ctx.callMethod(dirIt, "__toString").toPhpString().isNotEmpty()).toBe(true)
                ctx.callMethod(dirIt, "seek", listOf(PhpLiteralCell(PhpValue.PhpInt(1L))))
                expect(ctx.callMethod(dirIt, "key").toPhpInt()).toBe(1L)

                val fsIt = ctx.createObject("FilesystemIterator", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(tempDir))))
                ctx.callMethod(fsIt, "setFlags", listOf(PhpLiteralCell(PhpValue.PhpInt(SplFileInfoState.KEY_AS_FILENAME.toLong()))))
                expect(ctx.callMethod(fsIt, "getFlags").toPhpInt()).toBe(SplFileInfoState.KEY_AS_FILENAME.toLong())
                ctx.callMethod(fsIt, "rewind")
                expect(ctx.callMethod(fsIt, "key").toPhpString().replace('\\', '/').contains('/')).toBe(false)

                val recDir = ctx.createObject("RecursiveDirectoryIterator", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(tempDir))))
                ctx.callMethod(recDir, "rewind")
                while (ctx.callMethod(recDir, "valid").isTruthy()) {
                    if (ctx.callMethod(recDir, "hasChildren").isTruthy()) {
                        val sub = ctx.callMethod(recDir, "getChildren")
                        ctx.callMethod(sub, "rewind")
                        expect(ctx.callMethod(sub, "getSubPath").toPhpString()).toBe("pkg")
                        expect(ctx.callMethod(sub, "getSubPathname").toPhpString()).toContain("pkg/")
                        break
                    }
                    ctx.callMethod(recDir, "next")
                }

                // Uninitialized SplFileInfo guard
                val rawInfo = PhpValue.PhpObject(engine.classes["splfileinfo"]!!, ctx)
                var uninitInfoThrew = false
                try {
                    ctx.callMethod(rawInfo, "getPathname")
                } catch (_: IllegalStateException) {
                    uninitInfoThrew = true
                }
                expect(uninitInfoThrew).toBe(true)

                // spl_autoload, spl_autoload_register default/array callback, spl_object_id/hash errors, class_*, iterator_to_array
                val prevCwd = ctx.cwd
                ctx.cwd = tempDir
                try {
                    ctx.callFunction("spl_autoload", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("Pkg\\Widget")), PhpLiteralCell(PhpValue.PhpString.fromString(" ,.php"))))
                    expect(requiredCandidate?.replace('\\', '/')).toContain("pkg/widget.php")
                } finally {
                    ctx.cwd = prevCwd
                }

                ctx.callFunction("spl_autoload_register")
                val arrCb = PhpValue.PhpArray.listOf(ctx.createObject("stdClass"), PhpValue.PhpString.fromString("missing"))
                ctx.callFunction("spl_autoload_register", listOf(PhpLiteralCell(arrCb)))
                ctx.callFunction("spl_autoload_call", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("SplStack"))))
                expect(ctx.callFunction("spl_autoload_unregister", listOf(PhpLiteralCell(PhpValue.PhpClosure { _, _ -> PhpValue.PhpNull })))).toBe(PhpValue.PhpBool.FALSE)

                for (fn in listOf("spl_object_id", "spl_object_hash")) {
                    var threw = false
                    try {
                        ctx.callFunction(fn, listOf(PhpLiteralCell(PhpValue.PhpInt(1L))))
                    } catch (_: IllegalArgumentException) {
                        threw = true
                    }
                    expect(threw).toBe(true)
                }

                expect(ctx.callFunction("class_implements", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("NoSuch")), PhpLiteralCell(PhpValue.PhpBool.FALSE)))).toBe(PhpValue.PhpBool.FALSE)
                expect(ctx.callFunction("class_parents", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("NoSuch")), PhpLiteralCell(PhpValue.PhpBool.FALSE)))).toBe(PhpValue.PhpBool.FALSE)
                expect(ctx.callFunction("class_uses", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("NoSuch")), PhpLiteralCell(PhpValue.PhpBool.FALSE)))).toBe(PhpValue.PhpBool.FALSE)
                expect(ctx.callFunction("class_implements", listOf(PhpLiteralCell(PhpValue.PhpInt(5L))))).toBe(PhpValue.PhpBool.FALSE)

                val plainArr = PhpValue.PhpArray.assocOf("a" to PhpValue.PhpInt(1L), "b" to PhpValue.PhpInt(2L))
                expect((ctx.callFunction("iterator_to_array", listOf(PhpLiteralCell(plainArr), PhpLiteralCell(PhpValue.PhpBool.TRUE))) as PhpValue.PhpArray)["a"]?.toPhpInt()).toBe(1L)
                expect((ctx.callFunction("iterator_to_array", listOf(PhpLiteralCell(plainArr), PhpLiteralCell(PhpValue.PhpBool.FALSE))) as PhpValue.PhpArray)[0L]?.toPhpInt()).toBe(1L)
                expect((ctx.callFunction("iterator_to_array", listOf(PhpLiteralCell(ao1))) as PhpValue.PhpArray)["k"]?.toPhpInt()).toBe(1L)

                ctx.close()
                engine.close()
            } finally {
                KNodeFs.rmSync(tempDir, KNodeFsRmOptions(recursive = true, force = true))
            }
        }
    }
}
