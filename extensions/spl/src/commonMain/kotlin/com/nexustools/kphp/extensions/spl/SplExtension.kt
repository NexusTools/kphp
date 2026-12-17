package com.nexustools.kphp.extensions.spl

import com.nexustools.knode.modules.fs.KNodeFs
import com.nexustools.kphp.abi.KphpAbiValue
import com.nexustools.kphp.abi.KphpExtensionDescriptor
import com.nexustools.kphp.abi.KphpExtensionProvider
import com.nexustools.kphp.abi.KphpExtensionRegistrar
import com.nexustools.kphp.runtime.PhpClassMeta
import com.nexustools.kphp.runtime.PhpConstantMeta
import com.nexustools.kphp.runtime.PhpContext
import com.nexustools.kphp.runtime.PhpEngine
import com.nexustools.kphp.runtime.PhpError
import com.nexustools.kphp.runtime.PhpExtension
import com.nexustools.kphp.runtime.PhpFunction
import com.nexustools.kphp.runtime.PhpIdentifiers
import com.nexustools.kphp.runtime.PhpInterfaceMeta
import com.nexustools.kphp.runtime.PhpLiteralCell
import com.nexustools.kphp.runtime.PhpMethodMeta
import com.nexustools.kphp.runtime.PhpReference
import com.nexustools.kphp.runtime.PhpValue
import com.nexustools.kphp.runtime.PhpVisibility

/**
 * PHP `spl` extension providing Standard PHP Library interfaces, data structures,
 * iterators, filesystem objects (`SplFileInfo`, `SplFileObject`, `DirectoryIterator`,
 * `FilesystemIterator`, `RecursiveDirectoryIterator`), class inspection helpers,
 * and `spl_autoload_*` class resolution.
 */
class SplExtension : PhpExtension(), KphpExtensionProvider {
    override val name: String = "spl"

    override val descriptor: KphpExtensionDescriptor = KphpExtensionDescriptor(
        name = "spl",
        version = PhpEngine.VERSION,
        description = "Standard PHP Library (SPL) extension"
    )

    companion object {
        private const val CTX_AUTOLOADERS_KEY = "__spl_autoloaders"
        private const val CTX_AUTOLOAD_EXTS_KEY = "__spl_autoload_extensions"
    }

    private lateinit var splFileInfoMeta: PhpClassMeta
    private lateinit var splFileObjectMeta: PhpClassMeta
    private lateinit var directoryIteratorMeta: PhpClassMeta
    private lateinit var filesystemIteratorMeta: PhpClassMeta
    private lateinit var recursiveDirIteratorMeta: PhpClassMeta

    override fun register(registrar: KphpExtensionRegistrar) {
        registrar.registerExtensionMetadata(descriptor)
        val engine = registrar.runtimeEngineHandle as? PhpEngine
        if (engine != null) {
            engine.registerExtension(this)
            return
        }
        val initEngine = PhpEngine()
        try {
            onInit(initEngine)
        } finally {
            initEngine.close()
        }
        for ((k, v) in constants) {
            when (v) {
                PhpValue.PhpNull -> registrar.registerConstantNull(k)
                is PhpValue.PhpBool -> registrar.registerConstantBool(k, v.value)
                is PhpValue.PhpInt -> registrar.registerConstantInt(k, v.value)
                is PhpValue.PhpFloat -> registrar.registerConstantFloat(k, v.value)
                is PhpValue.PhpString -> {
                    val b = v.asBytes()
                    if (b.any { it == 0.toByte() } || !KphpAbiValue.isValidUtf8(b)) registrar.registerConstantBytes(k, b)
                    else registrar.registerConstantString(k, v.asUtf8String())
                }
                else -> registrar.registerConstantString(k, v.toPhpString())
            }
        }
        var fallbackEngine: PhpEngine? = null
        var fallbackCtx: PhpContext? = null
        registrar.registerShutdownHook {
            fallbackCtx?.close()
            fallbackCtx = null
            fallbackEngine?.close()
            fallbackEngine = null
        }
        for ((_, fn) in functions) {
            registrar.registerFunction(fn.name, fn.astOptimizer) { callCtx, abiArgs ->
                val activeCtx = (callCtx.runtimeContextHandle as? PhpContext) ?: run {
                    val eng = fallbackEngine ?: PhpEngine().also {
                        it.registerExtension(this)
                        fallbackEngine = it
                    }
                    fallbackCtx ?: eng.createContext().also { fallbackCtx = it }
                }
                val refs = abiArgs.map { arg ->
                    val pv = when (arg) {
                        KphpAbiValue.Null -> PhpValue.PhpNull
                        is KphpAbiValue.Bool -> PhpValue.PhpBool.of(arg.value)
                        is KphpAbiValue.IntVal -> PhpValue.PhpInt(arg.value)
                        is KphpAbiValue.FloatVal -> PhpValue.PhpFloat(arg.value)
                        is KphpAbiValue.Str -> PhpValue.PhpString.fromString(arg.value)
                        is KphpAbiValue.Bytes -> PhpValue.PhpString.fromBytes(arg.value)
                    }
                    PhpLiteralCell(pv)
                }
                when (val res = fn.invoke(activeCtx, refs)) {
                    PhpValue.PhpNull -> KphpAbiValue.Null
                    is PhpValue.PhpBool -> KphpAbiValue.Bool(res.value)
                    is PhpValue.PhpInt -> KphpAbiValue.IntVal(res.value)
                    is PhpValue.PhpFloat -> KphpAbiValue.FloatVal(res.value)
                    is PhpValue.PhpString -> {
                        val b = res.asBytes()
                        if (b.any { it == 0.toByte() } || !KphpAbiValue.isValidUtf8(b)) KphpAbiValue.Bytes(b) else KphpAbiValue.Str(res.asUtf8String())
                    }
                    else -> KphpAbiValue.Str(res.toPhpString(activeCtx))
                }
            }
        }
    }

    override fun onInit(engine: PhpEngine) {
        val traversable = engine.interfaces["traversable"]
        val iterator = engine.interfaces["iterator"]
        val arrayAccess = engine.interfaces["arrayaccess"]
        val countable = engine.interfaces["countable"]
        val serializable = engine.interfaces["serializable"]
        val stringable = engine.interfaces["stringable"]

        val outerIterator = PhpInterfaceMeta("OuterIterator", listOfNotNull(iterator))
        val recursiveIterator = PhpInterfaceMeta("RecursiveIterator", listOfNotNull(iterator))
        val seekableIterator = PhpInterfaceMeta("SeekableIterator", listOfNotNull(iterator))
        val splObserver = PhpInterfaceMeta("SplObserver")
        val splSubject = PhpInterfaceMeta("SplSubject")

        registerInterface(outerIterator)
        registerInterface(recursiveIterator)
        registerInterface(seekableIterator)
        registerInterface(splObserver)
        registerInterface(splSubject)

        registerListClasses(iterator, arrayAccess, countable, serializable)
        registerHeapClasses(iterator, countable)
        registerObjectStorageClass(iterator, countable, arrayAccess, serializable)
        registerArrayAndFixedClasses(iterator, recursiveIterator, seekableIterator, arrayAccess, countable, serializable)
        registerOuterIteratorClasses(outerIterator, recursiveIterator, iterator)
        registerFileAndDirectoryClasses(seekableIterator, recursiveIterator, iterator, stringable)
        registerFunctions(engine)

        engine.registerClassResolver { ctx, className ->
            invokeAutoloaders(engine, ctx, className)
        }
    }

    private fun registerListClasses(
        iterator: PhpInterfaceMeta?,
        arrayAccess: PhpInterfaceMeta?,
        countable: PhpInterfaceMeta?,
        serializable: PhpInterfaceMeta?
    ) {
        val listIfaces = listOfNotNull(iterator, arrayAccess, countable, serializable)
        val doublyMeta = PhpClassMeta(
            name = "SplDoublyLinkedList",
            interfaces = listIfaces,
            ownConstants = linkedMapOf(
                "IT_MODE_LIFO" to PhpConstantMeta("IT_MODE_LIFO", PhpValue.PhpInt(SplListState.IT_MODE_LIFO.toLong())),
                "IT_MODE_FIFO" to PhpConstantMeta("IT_MODE_FIFO", PhpValue.PhpInt(SplListState.IT_MODE_FIFO.toLong())),
                "IT_MODE_DELETE" to PhpConstantMeta("IT_MODE_DELETE", PhpValue.PhpInt(SplListState.IT_MODE_DELETE.toLong())),
                "IT_MODE_KEEP" to PhpConstantMeta("IT_MODE_KEEP", PhpValue.PhpInt(SplListState.IT_MODE_KEEP.toLong()))
            ),
            ownMethods = linkedMapOf(
                "__construct" to PhpMethodMeta("__construct", PhpVisibility.PUBLIC) { _, self, _ ->
                    if (self != null && self.nativeData !is SplListState) {
                        self.nativeData = SplListState()
                    }
                    PhpValue.PhpNull
                },
                "setiteratormode" to PhpMethodMeta("setIteratorMode", PhpVisibility.PUBLIC) { _, self, args ->
                    val state = listState(self)
                    state.mode = args.getOrNull(0)?.get()?.toPhpInt()?.toInt() ?: 0
                    PhpValue.PhpNull
                },
                "getiteratormode" to PhpMethodMeta("getIteratorMode", PhpVisibility.PUBLIC) { _, self, _ ->
                    PhpValue.PhpInt(listState(self).mode.toLong())
                },
                "push" to PhpMethodMeta("push", PhpVisibility.PUBLIC) { _, self, args ->
                    listState(self).push(args.getOrNull(0)?.get() ?: PhpValue.PhpNull)
                    PhpValue.PhpNull
                },
                "pop" to PhpMethodMeta("pop", PhpVisibility.PUBLIC) { _, self, _ ->
                    listState(self).pop()
                },
                "shift" to PhpMethodMeta("shift", PhpVisibility.PUBLIC) { _, self, _ ->
                    listState(self).shift()
                },
                "unshift" to PhpMethodMeta("unshift", PhpVisibility.PUBLIC) { _, self, args ->
                    listState(self).unshift(args.getOrNull(0)?.get() ?: PhpValue.PhpNull)
                    PhpValue.PhpNull
                },
                "bottom" to PhpMethodMeta("bottom", PhpVisibility.PUBLIC) { _, self, _ ->
                    listState(self).bottom()
                },
                "top" to PhpMethodMeta("top", PhpVisibility.PUBLIC) { _, self, _ ->
                    listState(self).top()
                },
                "add" to PhpMethodMeta("add", PhpVisibility.PUBLIC) { _, self, args ->
                    val idx = args.getOrNull(0)?.get()?.toPhpInt()?.toInt() ?: 0
                    val value = args.getOrNull(1)?.get() ?: PhpValue.PhpNull
                    listState(self).add(idx, value)
                    PhpValue.PhpNull
                },
                "count" to PhpMethodMeta("count", PhpVisibility.PUBLIC) { _, self, _ ->
                    PhpValue.PhpInt(listState(self).items.size.toLong())
                },
                "isempty" to PhpMethodMeta("isEmpty", PhpVisibility.PUBLIC) { _, self, _ ->
                    PhpValue.PhpBool.of(listState(self).items.isEmpty())
                },
                "rewind" to PhpMethodMeta("rewind", PhpVisibility.PUBLIC) { _, self, _ ->
                    listState(self).rewind()
                    PhpValue.PhpNull
                },
                "valid" to PhpMethodMeta("valid", PhpVisibility.PUBLIC) { _, self, _ ->
                    PhpValue.PhpBool.of(listState(self).valid())
                },
                "current" to PhpMethodMeta("current", PhpVisibility.PUBLIC) { _, self, _ ->
                    listState(self).current()
                },
                "key" to PhpMethodMeta("key", PhpVisibility.PUBLIC) { _, self, _ ->
                    PhpValue.PhpInt(listState(self).key().toLong())
                },
                "next" to PhpMethodMeta("next", PhpVisibility.PUBLIC) { _, self, _ ->
                    listState(self).next()
                    PhpValue.PhpNull
                },
                "prev" to PhpMethodMeta("prev", PhpVisibility.PUBLIC) { _, self, _ ->
                    val state = listState(self)
                    if (state.isLifo()) state.cursor++ else state.cursor--
                    PhpValue.PhpNull
                },
                "offsetexists" to PhpMethodMeta("offsetExists", PhpVisibility.PUBLIC) { _, self, args ->
                    val idx = args.getOrNull(0)?.get()?.toPhpInt()?.toInt() ?: -1
                    PhpValue.PhpBool.of(idx in listState(self).items.indices)
                },
                "offsetget" to PhpMethodMeta("offsetGet", PhpVisibility.PUBLIC) { _, self, args ->
                    val idx = args.getOrNull(0)?.get()?.toPhpInt()?.toInt() ?: 0
                    listState(self).items.getOrElse(idx) { PhpValue.PhpNull }
                },
                "offsetset" to PhpMethodMeta("offsetSet", PhpVisibility.PUBLIC) { _, self, args ->
                    val state = listState(self)
                    val key = args.getOrNull(0)?.get()
                    val valItem = args.getOrNull(1)?.get() ?: PhpValue.PhpNull
                    if (key == null || key is PhpValue.PhpNull) {
                        state.push(valItem)
                    } else {
                        val idx = key.toPhpInt().toInt()
                        if (idx in state.items.indices) state.items[idx] = valItem
                        else throw IndexOutOfBoundsException("Offset invalid or out of range")
                    }
                    PhpValue.PhpNull
                },
                "offsetunset" to PhpMethodMeta("offsetUnset", PhpVisibility.PUBLIC) { _, self, args ->
                    val state = listState(self)
                    val idx = args.getOrNull(0)?.get()?.toPhpInt()?.toInt() ?: -1
                    if (idx in state.items.indices) state.items.removeAt(idx)
                    PhpValue.PhpNull
                }
            )
        )
        registerClass(doublyMeta)

        val stackMeta = PhpClassMeta(
            name = "SplStack",
            parentClass = doublyMeta,
            ownMethods = linkedMapOf(
                "__construct" to PhpMethodMeta("__construct", PhpVisibility.PUBLIC) { _, self, _ ->
                    if (self != null) self.nativeData = SplListState(SplListState.IT_MODE_LIFO or SplListState.IT_MODE_KEEP)
                    PhpValue.PhpNull
                }
            )
        )
        registerClass(stackMeta)

        val queueMeta = PhpClassMeta(
            name = "SplQueue",
            parentClass = doublyMeta,
            ownMethods = linkedMapOf(
                "__construct" to PhpMethodMeta("__construct", PhpVisibility.PUBLIC) { _, self, _ ->
                    if (self != null) self.nativeData = SplListState(SplListState.IT_MODE_FIFO or SplListState.IT_MODE_KEEP)
                    PhpValue.PhpNull
                },
                "enqueue" to PhpMethodMeta("enqueue", PhpVisibility.PUBLIC) { _, self, args ->
                    listState(self).push(args.getOrNull(0)?.get() ?: PhpValue.PhpNull)
                    PhpValue.PhpNull
                },
                "dequeue" to PhpMethodMeta("dequeue", PhpVisibility.PUBLIC) { _, self, _ ->
                    listState(self).shift()
                }
            )
        )
        registerClass(queueMeta)
    }

    private fun registerHeapClasses(
        iterator: PhpInterfaceMeta?,
        countable: PhpInterfaceMeta?
    ) {
        val heapIfaces = listOfNotNull(iterator, countable)
        val splHeapMeta = PhpClassMeta(
            name = "SplHeap",
            isAbstract = true,
            interfaces = heapIfaces,
            ownMethods = linkedMapOf(
                "__construct" to PhpMethodMeta("__construct", PhpVisibility.PUBLIC, declaringClassName = "SplHeap") { _, self, _ ->
                    if (self != null && self.nativeData !is SplHeapState) {
                        self.nativeData = SplHeapState(SplHeapState.Kind.USER_HEAP)
                    }
                    PhpValue.PhpNull
                },
                "compare" to PhpMethodMeta(
                    "compare",
                    PhpVisibility.PROTECTED,
                    isAbstract = true,
                    declaringClassName = "SplHeap"
                ),
                "insert" to PhpMethodMeta("insert", PhpVisibility.PUBLIC, declaringClassName = "SplHeap") { ctx, self, args ->
                    heapState(self, SplHeapState.Kind.USER_HEAP).insert(ctx, self, args.getOrNull(0)?.get() ?: PhpValue.PhpNull)
                    PhpValue.PhpBool.TRUE
                },
                "extract" to PhpMethodMeta("extract", PhpVisibility.PUBLIC, declaringClassName = "SplHeap") { ctx, self, _ ->
                    heapState(self, SplHeapState.Kind.USER_HEAP).extract(ctx, self)
                },
                "top" to PhpMethodMeta("top", PhpVisibility.PUBLIC, declaringClassName = "SplHeap") { _, self, _ ->
                    heapState(self, SplHeapState.Kind.USER_HEAP).top()
                },
                "count" to PhpMethodMeta("count", PhpVisibility.PUBLIC, declaringClassName = "SplHeap") { _, self, _ ->
                    PhpValue.PhpInt(heapState(self, SplHeapState.Kind.USER_HEAP).count().toLong())
                },
                "isempty" to PhpMethodMeta("isEmpty", PhpVisibility.PUBLIC, declaringClassName = "SplHeap") { _, self, _ ->
                    PhpValue.PhpBool.of(heapState(self, SplHeapState.Kind.USER_HEAP).isEmpty())
                },
                "iscorrupted" to PhpMethodMeta("isCorrupted", PhpVisibility.PUBLIC, declaringClassName = "SplHeap") { _, self, _ ->
                    PhpValue.PhpBool.of(heapState(self, SplHeapState.Kind.USER_HEAP).isCorrupted)
                },
                "recoverfromcorruption" to PhpMethodMeta("recoverFromCorruption", PhpVisibility.PUBLIC, declaringClassName = "SplHeap") { _, self, _ ->
                    heapState(self, SplHeapState.Kind.USER_HEAP).recoverFromCorruption()
                    PhpValue.PhpBool.TRUE
                },
                "rewind" to PhpMethodMeta("rewind", PhpVisibility.PUBLIC, declaringClassName = "SplHeap") { _, _, _ -> PhpValue.PhpNull },
                "valid" to PhpMethodMeta("valid", PhpVisibility.PUBLIC, declaringClassName = "SplHeap") { _, self, _ ->
                    PhpValue.PhpBool.of(!heapState(self, SplHeapState.Kind.USER_HEAP).isEmpty())
                },
                "current" to PhpMethodMeta("current", PhpVisibility.PUBLIC, declaringClassName = "SplHeap") { _, self, _ ->
                    val h = heapState(self, SplHeapState.Kind.USER_HEAP)
                    if (h.isEmpty()) PhpValue.PhpNull else h.top()
                },
                "key" to PhpMethodMeta("key", PhpVisibility.PUBLIC, declaringClassName = "SplHeap") { _, self, _ ->
                    val h = heapState(self, SplHeapState.Kind.USER_HEAP)
                    PhpValue.PhpInt((h.count() - 1).coerceAtLeast(0).toLong())
                },
                "next" to PhpMethodMeta("next", PhpVisibility.PUBLIC, declaringClassName = "SplHeap") { ctx, self, _ ->
                    val h = heapState(self, SplHeapState.Kind.USER_HEAP)
                    if (!h.isEmpty()) h.extract(ctx, self)
                    PhpValue.PhpNull
                }
            )
        )
        registerClass(splHeapMeta)

        registerClass(
            PhpClassMeta(
                name = "SplMinHeap",
                parentClass = splHeapMeta,
                ownMethods = linkedMapOf(
                    "__construct" to PhpMethodMeta("__construct", PhpVisibility.PUBLIC, declaringClassName = "SplMinHeap") { _, self, _ ->
                        if (self != null) self.nativeData = SplHeapState(SplHeapState.Kind.MIN_HEAP)
                        PhpValue.PhpNull
                    },
                    "compare" to PhpMethodMeta("compare", PhpVisibility.PROTECTED, declaringClassName = "SplMinHeap") { ctx, _, args ->
                        val a = args.getOrNull(0)?.get() ?: PhpValue.PhpNull
                        val b = args.getOrNull(1)?.get() ?: PhpValue.PhpNull
                        PhpValue.PhpInt(compareGeneric(ctx, b, a).toLong())
                    }
                )
            )
        )

        registerClass(
            PhpClassMeta(
                name = "SplMaxHeap",
                parentClass = splHeapMeta,
                ownMethods = linkedMapOf(
                    "__construct" to PhpMethodMeta("__construct", PhpVisibility.PUBLIC, declaringClassName = "SplMaxHeap") { _, self, _ ->
                        if (self != null) self.nativeData = SplHeapState(SplHeapState.Kind.MAX_HEAP)
                        PhpValue.PhpNull
                    },
                    "compare" to PhpMethodMeta("compare", PhpVisibility.PROTECTED, declaringClassName = "SplMaxHeap") { ctx, _, args ->
                        val a = args.getOrNull(0)?.get() ?: PhpValue.PhpNull
                        val b = args.getOrNull(1)?.get() ?: PhpValue.PhpNull
                        PhpValue.PhpInt(compareGeneric(ctx, a, b).toLong())
                    }
                )
            )
        )

        registerClass(
            PhpClassMeta(
                name = "SplPriorityQueue",
                interfaces = heapIfaces,
                ownConstants = linkedMapOf(
                    "EXTR_DATA" to PhpConstantMeta("EXTR_DATA", PhpValue.PhpInt(SplHeapState.EXTR_DATA.toLong())),
                    "EXTR_PRIORITY" to PhpConstantMeta("EXTR_PRIORITY", PhpValue.PhpInt(SplHeapState.EXTR_PRIORITY.toLong())),
                    "EXTR_BOTH" to PhpConstantMeta("EXTR_BOTH", PhpValue.PhpInt(SplHeapState.EXTR_BOTH.toLong()))
                ),
                ownMethods = linkedMapOf(
                    "__construct" to PhpMethodMeta("__construct", PhpVisibility.PUBLIC, declaringClassName = "SplPriorityQueue") { _, self, _ ->
                        if (self != null && self.nativeData !is SplHeapState) {
                            self.nativeData = SplHeapState(SplHeapState.Kind.PRIORITY_QUEUE)
                        }
                        PhpValue.PhpNull
                    },
                    "compare" to PhpMethodMeta("compare", PhpVisibility.PUBLIC, declaringClassName = "SplPriorityQueue") { ctx, _, args ->
                        val a = args.getOrNull(0)?.get() ?: PhpValue.PhpNull
                        val b = args.getOrNull(1)?.get() ?: PhpValue.PhpNull
                        PhpValue.PhpInt(compareGeneric(ctx, a, b).toLong())
                    },
                    "insert" to PhpMethodMeta("insert", PhpVisibility.PUBLIC, declaringClassName = "SplPriorityQueue") { ctx, self, args ->
                        val value = args.getOrNull(0)?.get() ?: PhpValue.PhpNull
                        val priority = args.getOrNull(1)?.get() ?: PhpValue.PhpInt(0L)
                        heapState(self, SplHeapState.Kind.PRIORITY_QUEUE).insert(ctx, self, value, priority)
                        PhpValue.PhpBool.TRUE
                    },
                    "setextractflags" to PhpMethodMeta("setExtractFlags", PhpVisibility.PUBLIC, declaringClassName = "SplPriorityQueue") { _, self, args ->
                        val h = heapState(self, SplHeapState.Kind.PRIORITY_QUEUE)
                        h.extractFlags = args.getOrNull(0)?.get()?.toPhpInt()?.toInt() ?: SplHeapState.EXTR_DATA
                        PhpValue.PhpInt(h.extractFlags.toLong())
                    },
                    "getextractflags" to PhpMethodMeta("getExtractFlags", PhpVisibility.PUBLIC, declaringClassName = "SplPriorityQueue") { _, self, _ ->
                        PhpValue.PhpInt(heapState(self, SplHeapState.Kind.PRIORITY_QUEUE).extractFlags.toLong())
                    },
                    "extract" to PhpMethodMeta("extract", PhpVisibility.PUBLIC, declaringClassName = "SplPriorityQueue") { ctx, self, _ ->
                        heapState(self, SplHeapState.Kind.PRIORITY_QUEUE).extract(ctx, self)
                    },
                    "top" to PhpMethodMeta("top", PhpVisibility.PUBLIC, declaringClassName = "SplPriorityQueue") { _, self, _ ->
                        heapState(self, SplHeapState.Kind.PRIORITY_QUEUE).top()
                    },
                    "count" to PhpMethodMeta("count", PhpVisibility.PUBLIC, declaringClassName = "SplPriorityQueue") { _, self, _ ->
                        PhpValue.PhpInt(heapState(self, SplHeapState.Kind.PRIORITY_QUEUE).count().toLong())
                    },
                    "isempty" to PhpMethodMeta("isEmpty", PhpVisibility.PUBLIC, declaringClassName = "SplPriorityQueue") { _, self, _ ->
                        PhpValue.PhpBool.of(heapState(self, SplHeapState.Kind.PRIORITY_QUEUE).isEmpty())
                    },
                    "rewind" to PhpMethodMeta("rewind", PhpVisibility.PUBLIC, declaringClassName = "SplPriorityQueue") { _, _, _ -> PhpValue.PhpNull },
                    "valid" to PhpMethodMeta("valid", PhpVisibility.PUBLIC, declaringClassName = "SplPriorityQueue") { _, self, _ ->
                        PhpValue.PhpBool.of(!heapState(self, SplHeapState.Kind.PRIORITY_QUEUE).isEmpty())
                    },
                    "current" to PhpMethodMeta("current", PhpVisibility.PUBLIC, declaringClassName = "SplPriorityQueue") { _, self, _ ->
                        val h = heapState(self, SplHeapState.Kind.PRIORITY_QUEUE)
                        if (h.isEmpty()) PhpValue.PhpNull else h.top()
                    },
                    "key" to PhpMethodMeta("key", PhpVisibility.PUBLIC, declaringClassName = "SplPriorityQueue") { _, self, _ ->
                        val h = heapState(self, SplHeapState.Kind.PRIORITY_QUEUE)
                        PhpValue.PhpInt((h.count() - 1).coerceAtLeast(0).toLong())
                    },
                    "next" to PhpMethodMeta("next", PhpVisibility.PUBLIC, declaringClassName = "SplPriorityQueue") { ctx, self, _ ->
                        val h = heapState(self, SplHeapState.Kind.PRIORITY_QUEUE)
                        if (!h.isEmpty()) h.extract(ctx, self)
                        PhpValue.PhpNull
                    }
                )
            )
        )
    }

    private fun registerObjectStorageClass(
        iterator: PhpInterfaceMeta?,
        countable: PhpInterfaceMeta?,
        arrayAccess: PhpInterfaceMeta?,
        serializable: PhpInterfaceMeta?
    ) {
        val ifaces = listOfNotNull(iterator, countable, arrayAccess, serializable)
        registerClass(
            PhpClassMeta(
                name = "SplObjectStorage",
                interfaces = ifaces,
                ownMethods = linkedMapOf(
                    "__construct" to PhpMethodMeta("__construct", PhpVisibility.PUBLIC) { _, self, _ ->
                        if (self != null && self.nativeData !is SplObjectStorageState) {
                            self.nativeData = SplObjectStorageState()
                        }
                        PhpValue.PhpNull
                    },
                    "attach" to PhpMethodMeta("attach", PhpVisibility.PUBLIC) { _, self, args ->
                        val obj = args.getOrNull(0)?.get() as? PhpValue.PhpObject ?: return@PhpMethodMeta PhpValue.PhpNull
                        val info = args.getOrNull(1)?.get() ?: PhpValue.PhpNull
                        objStorageState(self).attach(obj, info)
                        PhpValue.PhpNull
                    },
                    "detach" to PhpMethodMeta("detach", PhpVisibility.PUBLIC) { _, self, args ->
                        val obj = args.getOrNull(0)?.get() as? PhpValue.PhpObject ?: return@PhpMethodMeta PhpValue.PhpNull
                        objStorageState(self).detach(obj)
                        PhpValue.PhpNull
                    },
                    "contains" to PhpMethodMeta("contains", PhpVisibility.PUBLIC) { _, self, args ->
                        val obj = args.getOrNull(0)?.get() as? PhpValue.PhpObject ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                        PhpValue.PhpBool.of(objStorageState(self).contains(obj))
                    },
                    "getinfo" to PhpMethodMeta("getInfo", PhpVisibility.PUBLIC) { _, self, _ ->
                        objStorageState(self).getInfo()
                    },
                    "setinfo" to PhpMethodMeta("setInfo", PhpVisibility.PUBLIC) { _, self, args ->
                        objStorageState(self).setInfo(args.getOrNull(0)?.get() ?: PhpValue.PhpNull)
                        PhpValue.PhpNull
                    },
                    "gethash" to PhpMethodMeta("getHash", PhpVisibility.PUBLIC) { _, self, args ->
                        val obj = args.getOrNull(0)?.get() as? PhpValue.PhpObject ?: return@PhpMethodMeta PhpValue.PhpString.EMPTY
                        PhpValue.PhpString.fromString(objStorageState(self).getHash(obj))
                    },
                    "addall" to PhpMethodMeta("addAll", PhpVisibility.PUBLIC) { _, self, args ->
                        val other = (args.getOrNull(0)?.get() as? PhpValue.PhpObject)?.nativeData as? SplObjectStorageState
                        if (other != null) objStorageState(self).addAll(other)
                        PhpValue.PhpInt(objStorageState(self).count().toLong())
                    },
                    "removeall" to PhpMethodMeta("removeAll", PhpVisibility.PUBLIC) { _, self, args ->
                        val other = (args.getOrNull(0)?.get() as? PhpValue.PhpObject)?.nativeData as? SplObjectStorageState
                        val count = if (other != null) objStorageState(self).removeAll(other) else 0
                        PhpValue.PhpInt(count.toLong())
                    },
                    "removeallexcept" to PhpMethodMeta("removeAllExcept", PhpVisibility.PUBLIC) { _, self, args ->
                        val other = (args.getOrNull(0)?.get() as? PhpValue.PhpObject)?.nativeData as? SplObjectStorageState
                        val count = if (other != null) objStorageState(self).removeAllExcept(other) else 0
                        PhpValue.PhpInt(count.toLong())
                    },
                    "count" to PhpMethodMeta("count", PhpVisibility.PUBLIC) { _, self, _ ->
                        PhpValue.PhpInt(objStorageState(self).count().toLong())
                    },
                    "rewind" to PhpMethodMeta("rewind", PhpVisibility.PUBLIC) { _, self, _ ->
                        objStorageState(self).rewind()
                        PhpValue.PhpNull
                    },
                    "valid" to PhpMethodMeta("valid", PhpVisibility.PUBLIC) { _, self, _ ->
                        PhpValue.PhpBool.of(objStorageState(self).valid())
                    },
                    "current" to PhpMethodMeta("current", PhpVisibility.PUBLIC) { _, self, _ ->
                        objStorageState(self).current()
                    },
                    "key" to PhpMethodMeta("key", PhpVisibility.PUBLIC) { _, self, _ ->
                        PhpValue.PhpInt(objStorageState(self).key().toLong())
                    },
                    "next" to PhpMethodMeta("next", PhpVisibility.PUBLIC) { _, self, _ ->
                        objStorageState(self).next()
                        PhpValue.PhpNull
                    },
                    "offsetexists" to PhpMethodMeta("offsetExists", PhpVisibility.PUBLIC) { _, self, args ->
                        val obj = args.getOrNull(0)?.get() as? PhpValue.PhpObject ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                        PhpValue.PhpBool.of(objStorageState(self).contains(obj))
                    },
                    "offsetget" to PhpMethodMeta("offsetGet", PhpVisibility.PUBLIC) { _, self, args ->
                        val obj = args.getOrNull(0)?.get() as? PhpValue.PhpObject ?: return@PhpMethodMeta PhpValue.PhpNull
                        objStorageState(self).getData(obj) ?: PhpValue.PhpNull
                    },
                    "offsetset" to PhpMethodMeta("offsetSet", PhpVisibility.PUBLIC) { _, self, args ->
                        val obj = args.getOrNull(0)?.get() as? PhpValue.PhpObject ?: return@PhpMethodMeta PhpValue.PhpNull
                        val info = args.getOrNull(1)?.get() ?: PhpValue.PhpNull
                        objStorageState(self).attach(obj, info)
                        PhpValue.PhpNull
                    },
                    "offsetunset" to PhpMethodMeta("offsetUnset", PhpVisibility.PUBLIC) { _, self, args ->
                        val obj = args.getOrNull(0)?.get() as? PhpValue.PhpObject ?: return@PhpMethodMeta PhpValue.PhpNull
                        objStorageState(self).detach(obj)
                        PhpValue.PhpNull
                    }
                )
            )
        )
    }

    private fun registerArrayAndFixedClasses(
        iterator: PhpInterfaceMeta?,
        recursiveIterator: PhpInterfaceMeta?,
        seekableIterator: PhpInterfaceMeta?,
        arrayAccess: PhpInterfaceMeta?,
        countable: PhpInterfaceMeta?,
        serializable: PhpInterfaceMeta?
    ) {
        val arrayIteratorMeta = PhpClassMeta(
            name = "ArrayIterator",
            interfaces = listOfNotNull(seekableIterator, arrayAccess, countable, serializable),
            ownConstants = linkedMapOf(
                "STD_PROP_LIST" to PhpConstantMeta("STD_PROP_LIST", PhpValue.PhpInt(SplArrayState.STD_PROP_LIST.toLong())),
                "ARRAY_AS_PROPS" to PhpConstantMeta("ARRAY_AS_PROPS", PhpValue.PhpInt(SplArrayState.ARRAY_AS_PROPS.toLong()))
            ),
            ownMethods = arrayContainerMethods(isFixed = false)
        )
        registerClass(arrayIteratorMeta)

        val recursiveArrayIteratorMeta = PhpClassMeta(
            name = "RecursiveArrayIterator",
            parentClass = arrayIteratorMeta,
            interfaces = listOfNotNull(recursiveIterator),
            ownMethods = linkedMapOf(
                "haschildren" to PhpMethodMeta("hasChildren", PhpVisibility.PUBLIC) { _, self, _ ->
                    val cur = arrayState(self).current()
                    PhpValue.PhpBool.of(cur is PhpValue.PhpArray || cur is PhpValue.PhpObject)
                },
                "getchildren" to PhpMethodMeta("getChildren", PhpVisibility.PUBLIC) { ctx, self, _ ->
                    val cur = arrayState(self).current()
                    ctx.createObject("recursivearrayiterator", listOf(PhpLiteralCell(cur)))
                }
            )
        )
        registerClass(recursiveArrayIteratorMeta)

        val iteratorAggregate = engineInterfaceOrNull(arrayIteratorMeta, "iteratoraggregate")
        val arrayObjectMethods = arrayContainerMethods(isFixed = false).apply {
            put("getiterator", PhpMethodMeta("getIterator", PhpVisibility.PUBLIC) { ctx, self, _ ->
                val state = arrayState(self)
                val targetCls = state.iteratorClass.ifEmpty { "arrayiterator" }
                ctx.createObject(targetCls, listOf(PhpLiteralCell(state.storage), PhpLiteralCell(PhpValue.PhpInt(state.flags.toLong()))))
            })
            put("setiteratorclass", PhpMethodMeta("setIteratorClass", PhpVisibility.PUBLIC) { ctx, self, args ->
                arrayState(self).iteratorClass = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
                PhpValue.PhpNull
            })
            put("getiteratorclass", PhpMethodMeta("getIteratorClass", PhpVisibility.PUBLIC) { _, self, _ ->
                PhpValue.PhpString.fromString(arrayState(self).iteratorClass)
            })
            put("exchangearray", PhpMethodMeta("exchangeArray", PhpVisibility.PUBLIC) { _, self, args ->
                val state = arrayState(self)
                val old = state.storage
                val input = args.getOrNull(0)?.get()
                state.storage = (input as? PhpValue.PhpArray)?.copyDetached() ?: PhpValue.PhpArray()
                state.rewind()
                old
            })
        }
        registerClass(
            PhpClassMeta(
                name = "ArrayObject",
                interfaces = listOfNotNull(iteratorAggregate, arrayAccess, countable, serializable),
                ownConstants = linkedMapOf(
                    "STD_PROP_LIST" to PhpConstantMeta("STD_PROP_LIST", PhpValue.PhpInt(SplArrayState.STD_PROP_LIST.toLong())),
                    "ARRAY_AS_PROPS" to PhpConstantMeta("ARRAY_AS_PROPS", PhpValue.PhpInt(SplArrayState.ARRAY_AS_PROPS.toLong()))
                ),
                ownMethods = arrayObjectMethods
            )
        )

        val fixedMethods = arrayContainerMethods(isFixed = true).apply {
            put("__construct", PhpMethodMeta("__construct", PhpVisibility.PUBLIC) { _, self, args ->
                val size = args.getOrNull(0)?.get()?.toPhpInt()?.toInt() ?: 0
                if (self != null) self.nativeData = SplArrayState(isFixedArray = true, fixedSize = size)
                PhpValue.PhpNull
            })
            put("getsize", PhpMethodMeta("getSize", PhpVisibility.PUBLIC) { _, self, _ ->
                PhpValue.PhpInt(arrayState(self, isFixed = true).fixedSize.toLong())
            })
            put("setsize", PhpMethodMeta("setSize", PhpVisibility.PUBLIC) { _, self, args ->
                val newSize = args.getOrNull(0)?.get()?.toPhpInt()?.toInt() ?: 0
                arrayState(self, isFixed = true).setFixedLength(newSize)
                PhpValue.PhpBool.TRUE
            })
            put("fromarray", PhpMethodMeta("fromArray", PhpVisibility.PUBLIC, isStatic = true) { ctx, _, args ->
                val arr = args.getOrNull(0)?.get() as? PhpValue.PhpArray ?: PhpValue.PhpArray()
                val saveIndexes = args.getOrNull(1)?.get()?.isTruthy() != false
                val obj = ctx.createObject("splfixedarray", listOf(PhpLiteralCell(PhpValue.PhpInt(arr.size.toLong()))))
                val state = arrayState(obj, isFixed = true)
                val next = PhpValue.PhpArray()
                if (saveIndexes) {
                    var maxIdx = -1
                    for (k in arr.keys()) {
                        val idx = when (k) {
                            is PhpValue.PhpArray.IntKey -> k.value.toInt()
                            is PhpValue.PhpArray.StrKey -> k.value.toIntOrNull() ?: 0
                        }
                        if (idx > maxIdx) maxIdx = idx
                        val valItem = arr.get(k) ?: PhpValue.PhpNull
                        next[idx.toLong()] = valItem
                    }
                    state.fixedSize = (maxIdx + 1).coerceAtLeast(arr.size)
                    for (i in 0 until state.fixedSize) {
                        if (!next.containsKey(PhpValue.PhpArray.IntKey(i.toLong()))) next[i.toLong()] = PhpValue.PhpNull
                    }
                } else {
                    var i = 0L
                    for (v in arr.values()) next[i++] = v
                    state.fixedSize = arr.size
                }
                state.storage = next
                state.rewind()
                obj
            })
            put("toarray", PhpMethodMeta("toArray", PhpVisibility.PUBLIC) { _, self, _ ->
                arrayState(self, isFixed = true).storage.copyDetached()
            })
        }
        registerClass(
            PhpClassMeta(
                name = "SplFixedArray",
                interfaces = listOfNotNull(iterator, arrayAccess, countable),
                ownMethods = fixedMethods
            )
        )
    }

    private fun engineInterfaceOrNull(meta: PhpClassMeta, canonicalName: String): PhpInterfaceMeta? =
        meta.interfaces.firstOrNull { it.registryName == canonicalName }

    private fun arrayContainerMethods(isFixed: Boolean): LinkedHashMap<String, PhpMethodMeta> = linkedMapOf(
        "__construct" to PhpMethodMeta("__construct", PhpVisibility.PUBLIC) { ctx, self, args ->
            val input = args.getOrNull(0)?.get()
            val flags = args.getOrNull(1)?.get()?.toPhpInt()?.toInt() ?: 0
            val iterClass = args.getOrNull(2)?.get()?.takeIf { it !is PhpValue.PhpNull }?.toPhpString(ctx) ?: "ArrayIterator"
            val storage = when (input) {
                is PhpValue.PhpArray -> input.copyDetached()
                is PhpValue.PhpObject -> {
                    val existing = input.nativeData as? SplArrayState
                    existing?.storage?.copyDetached() ?: PhpValue.PhpArray()
                }
                else -> PhpValue.PhpArray()
            }
            if (self != null) self.nativeData = SplArrayState(storage, flags, iterClass, isFixedArray = isFixed)
            PhpValue.PhpNull
        },
        "append" to PhpMethodMeta("append", PhpVisibility.PUBLIC) { _, self, args ->
            arrayState(self, isFixed).offsetSet(null, args.getOrNull(0)?.get() ?: PhpValue.PhpNull)
            PhpValue.PhpNull
        },
        "count" to PhpMethodMeta("count", PhpVisibility.PUBLIC) { _, self, _ ->
            PhpValue.PhpInt(arrayState(self, isFixed).count().toLong())
        },
        "getarraycopy" to PhpMethodMeta("getArrayCopy", PhpVisibility.PUBLIC) { _, self, _ ->
            arrayState(self, isFixed).storage.copyDetached()
        },
        "setflags" to PhpMethodMeta("setFlags", PhpVisibility.PUBLIC) { _, self, args ->
            arrayState(self, isFixed).flags = args.getOrNull(0)?.get()?.toPhpInt()?.toInt() ?: 0
            PhpValue.PhpNull
        },
        "getflags" to PhpMethodMeta("getFlags", PhpVisibility.PUBLIC) { _, self, _ ->
            PhpValue.PhpInt(arrayState(self, isFixed).flags.toLong())
        },
        "rewind" to PhpMethodMeta("rewind", PhpVisibility.PUBLIC) { _, self, _ ->
            arrayState(self, isFixed).rewind()
            PhpValue.PhpNull
        },
        "seek" to PhpMethodMeta("seek", PhpVisibility.PUBLIC) { _, self, args ->
            arrayState(self, isFixed).seek(args.getOrNull(0)?.get()?.toPhpInt()?.toInt() ?: 0)
            PhpValue.PhpNull
        },
        "valid" to PhpMethodMeta("valid", PhpVisibility.PUBLIC) { _, self, _ ->
            PhpValue.PhpBool.of(arrayState(self, isFixed).valid())
        },
        "current" to PhpMethodMeta("current", PhpVisibility.PUBLIC) { _, self, _ ->
            arrayState(self, isFixed).current()
        },
        "key" to PhpMethodMeta("key", PhpVisibility.PUBLIC) { _, self, _ ->
            arrayState(self, isFixed).key()
        },
        "next" to PhpMethodMeta("next", PhpVisibility.PUBLIC) { _, self, _ ->
            arrayState(self, isFixed).next()
            PhpValue.PhpNull
        },
        "offsetexists" to PhpMethodMeta("offsetExists", PhpVisibility.PUBLIC) { _, self, args ->
            PhpValue.PhpBool.of(arrayState(self, isFixed).offsetExists(args.getOrNull(0)?.get() ?: PhpValue.PhpNull))
        },
        "offsetget" to PhpMethodMeta("offsetGet", PhpVisibility.PUBLIC) { _, self, args ->
            arrayState(self, isFixed).offsetGet(args.getOrNull(0)?.get() ?: PhpValue.PhpNull)
        },
        "offsetset" to PhpMethodMeta("offsetSet", PhpVisibility.PUBLIC) { _, self, args ->
            arrayState(self, isFixed).offsetSet(args.getOrNull(0)?.get(), args.getOrNull(1)?.get() ?: PhpValue.PhpNull)
            PhpValue.PhpNull
        },
        "offsetunset" to PhpMethodMeta("offsetUnset", PhpVisibility.PUBLIC) { _, self, args ->
            arrayState(self, isFixed).offsetUnset(args.getOrNull(0)?.get() ?: PhpValue.PhpNull)
            PhpValue.PhpNull
        },
        "asort" to PhpMethodMeta("asort", PhpVisibility.PUBLIC) { ctx, self, _ ->
            arrayState(self, isFixed).asort(ctx)
            PhpValue.PhpBool.TRUE
        },
        "ksort" to PhpMethodMeta("ksort", PhpVisibility.PUBLIC) { _, self, _ ->
            arrayState(self, isFixed).ksort()
            PhpValue.PhpBool.TRUE
        },
        "natsort" to PhpMethodMeta("natsort", PhpVisibility.PUBLIC) { ctx, self, _ ->
            arrayState(self, isFixed).natsort(ctx, caseInsensitive = false)
            PhpValue.PhpBool.TRUE
        },
        "natcasesort" to PhpMethodMeta("natcasesort", PhpVisibility.PUBLIC) { ctx, self, _ ->
            arrayState(self, isFixed).natsort(ctx, caseInsensitive = true)
            PhpValue.PhpBool.TRUE
        },
        "uasort" to PhpMethodMeta("uasort", PhpVisibility.PUBLIC) { ctx, self, args ->
            val cb = args.getOrNull(0)?.get() ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
            arrayState(self, isFixed).uasort(ctx, cb)
            PhpValue.PhpBool.TRUE
        },
        "uksort" to PhpMethodMeta("uksort", PhpVisibility.PUBLIC) { ctx, self, args ->
            val cb = args.getOrNull(0)?.get() ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
            arrayState(self, isFixed).uksort(ctx, cb)
            PhpValue.PhpBool.TRUE
        }
    )

    private fun registerOuterIteratorClasses(
        outerIterator: PhpInterfaceMeta,
        recursiveIterator: PhpInterfaceMeta,
        iterator: PhpInterfaceMeta?
    ) {
        registerClass(
            PhpClassMeta(
                name = "RecursiveIteratorIterator",
                interfaces = listOfNotNull(outerIterator, iterator),
                ownConstants = linkedMapOf(
                    "LEAVES_ONLY" to PhpConstantMeta("LEAVES_ONLY", PhpValue.PhpInt(SplOuterIteratorState.LEAVES_ONLY.toLong())),
                    "SELF_FIRST" to PhpConstantMeta("SELF_FIRST", PhpValue.PhpInt(SplOuterIteratorState.SELF_FIRST.toLong())),
                    "CHILD_FIRST" to PhpConstantMeta("CHILD_FIRST", PhpValue.PhpInt(SplOuterIteratorState.CHILD_FIRST.toLong())),
                    "CATCH_GET_CHILD" to PhpConstantMeta("CATCH_GET_CHILD", PhpValue.PhpInt(SplOuterIteratorState.CATCH_GET_CHILD.toLong()))
                ),
                ownMethods = linkedMapOf(
                    "__construct" to PhpMethodMeta("__construct", PhpVisibility.PUBLIC) { _, self, args ->
                        val inner = args.getOrNull(0)?.get() as? PhpValue.PhpObject
                            ?: throw IllegalArgumentException("RecursiveIteratorIterator::__construct(): Argument #1 must be a Traversable")
                        val mode = args.getOrNull(1)?.get()?.toPhpInt()?.toInt() ?: SplOuterIteratorState.LEAVES_ONLY
                        val flags = args.getOrNull(2)?.get()?.toPhpInt()?.toInt() ?: 0
                        if (self != null) {
                            self.nativeData = SplOuterIteratorState(
                                kind = SplOuterIteratorState.Kind.RECURSIVE_ITERATOR_ITERATOR,
                                innerIterator = inner,
                                mode = mode,
                                flags = flags
                            )
                        }
                        PhpValue.PhpNull
                    },
                    "getinneriterator" to PhpMethodMeta("getInnerIterator", PhpVisibility.PUBLIC) { _, self, _ ->
                        outerState(self).innerIterator
                    },
                    "getsubiterator" to PhpMethodMeta("getSubIterator", PhpVisibility.PUBLIC) { _, self, args ->
                        val level = args.getOrNull(0)?.get()?.takeIf { it !is PhpValue.PhpNull }?.toPhpInt()?.toInt()
                        outerState(self).getSubIterator(level) ?: PhpValue.PhpNull
                    },
                    "getdepth" to PhpMethodMeta("getDepth", PhpVisibility.PUBLIC) { _, self, _ ->
                        PhpValue.PhpInt(outerState(self).getDepth().toLong())
                    },
                    "setmaxdepth" to PhpMethodMeta("setMaxDepth", PhpVisibility.PUBLIC) { _, self, args ->
                        outerState(self).maxDepth = args.getOrNull(0)?.get()?.toPhpInt()?.toInt() ?: -1
                        PhpValue.PhpNull
                    },
                    "getmaxdepth" to PhpMethodMeta("getMaxDepth", PhpVisibility.PUBLIC) { _, self, _ ->
                        val d = outerState(self).maxDepth
                        if (d < 0) PhpValue.PhpBool.FALSE else PhpValue.PhpInt(d.toLong())
                    },
                    "rewind" to PhpMethodMeta("rewind", PhpVisibility.PUBLIC) { ctx, self, _ ->
                        if (self != null) outerState(self).rewind(ctx, self)
                        PhpValue.PhpNull
                    },
                    "valid" to PhpMethodMeta("valid", PhpVisibility.PUBLIC) { _, self, _ ->
                        PhpValue.PhpBool.of(outerState(self).valid())
                    },
                    "current" to PhpMethodMeta("current", PhpVisibility.PUBLIC) { _, self, _ ->
                        outerState(self).current()
                    },
                    "key" to PhpMethodMeta("key", PhpVisibility.PUBLIC) { _, self, _ ->
                        outerState(self).key()
                    },
                    "next" to PhpMethodMeta("next", PhpVisibility.PUBLIC) { ctx, self, _ ->
                        if (self != null) outerState(self).next(ctx, self)
                        PhpValue.PhpNull
                    }
                )
            )
        )

        val filterIteratorMeta = PhpClassMeta(
            name = "FilterIterator",
            isAbstract = true,
            interfaces = listOf(outerIterator),
            ownMethods = linkedMapOf(
                "__construct" to PhpMethodMeta("__construct", PhpVisibility.PUBLIC) { _, self, args ->
                    val inner = args.getOrNull(0)?.get() as? PhpValue.PhpObject
                        ?: throw IllegalArgumentException("FilterIterator::__construct(): Argument #1 must implement Iterator")
                    if (self != null) {
                        self.nativeData = SplOuterIteratorState(
                            kind = SplOuterIteratorState.Kind.FILTER_ITERATOR,
                            innerIterator = inner
                        )
                    }
                    PhpValue.PhpNull
                },
                "accept" to PhpMethodMeta("accept", PhpVisibility.PUBLIC, isAbstract = true),
                "getinneriterator" to PhpMethodMeta("getInnerIterator", PhpVisibility.PUBLIC) { _, self, _ ->
                    outerState(self).innerIterator
                },
                "rewind" to PhpMethodMeta("rewind", PhpVisibility.PUBLIC) { ctx, self, _ ->
                    if (self != null) outerState(self).rewind(ctx, self)
                    PhpValue.PhpNull
                },
                "valid" to PhpMethodMeta("valid", PhpVisibility.PUBLIC) { _, self, _ ->
                    PhpValue.PhpBool.of(outerState(self).valid())
                },
                "current" to PhpMethodMeta("current", PhpVisibility.PUBLIC) { _, self, _ ->
                    outerState(self).current()
                },
                "key" to PhpMethodMeta("key", PhpVisibility.PUBLIC) { _, self, _ ->
                    outerState(self).key()
                },
                "next" to PhpMethodMeta("next", PhpVisibility.PUBLIC) { ctx, self, _ ->
                    if (self != null) outerState(self).next(ctx, self)
                    PhpValue.PhpNull
                }
            )
        )
        registerClass(filterIteratorMeta)

        fun initRegexState(
            ctx: PhpContext,
            self: PhpValue.PhpObject?,
            args: List<PhpReference>,
            allowRecursiveChildren: Boolean
        ): PhpValue {
            val inner = args.getOrNull(0)?.get() as? PhpValue.PhpObject
                ?: throw IllegalArgumentException(
                    if (allowRecursiveChildren) "RecursiveRegexIterator::__construct(): Argument #1 must implement RecursiveIterator"
                    else "RegexIterator::__construct(): Argument #1 must implement Iterator"
                )
            val pattern = (args.getOrNull(1)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            val mode = args.getOrNull(2)?.get()?.toPhpInt()?.toInt() ?: SplOuterIteratorState.REGEX_MATCH
            val flags = args.getOrNull(3)?.get()?.toPhpInt()?.toInt() ?: 0
            val pregFlags = args.getOrNull(4)?.get()?.toPhpInt()?.toInt() ?: 0
            if (self != null) {
                self.nativeData = SplOuterIteratorState(
                    kind = SplOuterIteratorState.Kind.REGEX_ITERATOR,
                    innerIterator = inner,
                    regexPattern = pattern,
                    regexMode = mode,
                    regexFlags = flags,
                    pregFlags = pregFlags,
                    allowRecursiveChildren = allowRecursiveChildren
                )
            }
            return PhpValue.PhpNull
        }

        val regexMeta = PhpClassMeta(
            name = "RegexIterator",
            parentClass = filterIteratorMeta,
            ownConstants = linkedMapOf(
                "MATCH" to PhpConstantMeta("MATCH", PhpValue.PhpInt(SplOuterIteratorState.REGEX_MATCH.toLong())),
                "GET_MATCH" to PhpConstantMeta("GET_MATCH", PhpValue.PhpInt(SplOuterIteratorState.REGEX_GET_MATCH.toLong())),
                "ALL_MATCHES" to PhpConstantMeta("ALL_MATCHES", PhpValue.PhpInt(SplOuterIteratorState.REGEX_ALL_MATCHES.toLong())),
                "SPLIT" to PhpConstantMeta("SPLIT", PhpValue.PhpInt(SplOuterIteratorState.REGEX_SPLIT.toLong())),
                "REPLACE" to PhpConstantMeta("REPLACE", PhpValue.PhpInt(SplOuterIteratorState.REGEX_REPLACE.toLong())),
                "USE_KEY" to PhpConstantMeta("USE_KEY", PhpValue.PhpInt(SplOuterIteratorState.USE_KEY.toLong())),
                "INVERT_MATCH" to PhpConstantMeta("INVERT_MATCH", PhpValue.PhpInt(SplOuterIteratorState.INVERT_MATCH.toLong()))
            ),
            ownMethods = linkedMapOf(
                "__construct" to PhpMethodMeta("__construct", PhpVisibility.PUBLIC) { ctx, self, args ->
                    initRegexState(ctx, self, args, allowRecursiveChildren = false)
                },
                "getregex" to PhpMethodMeta("getRegex", PhpVisibility.PUBLIC) { _, self, _ ->
                    PhpValue.PhpString.fromString(outerState(self).regexPattern)
                },
                "getmode" to PhpMethodMeta("getMode", PhpVisibility.PUBLIC) { _, self, _ ->
                    PhpValue.PhpInt(outerState(self).regexMode.toLong())
                },
                "getflags" to PhpMethodMeta("getFlags", PhpVisibility.PUBLIC) { _, self, _ ->
                    PhpValue.PhpInt(outerState(self).regexFlags.toLong())
                },
                "accept" to PhpMethodMeta("accept", PhpVisibility.PUBLIC) { _, self, _ ->
                    PhpValue.PhpBool.of(outerState(self).valid())
                }
            )
        )
        registerClass(regexMeta)

        registerClass(
            PhpClassMeta(
                name = "RecursiveRegexIterator",
                parentClass = regexMeta,
                interfaces = listOf(recursiveIterator),
                ownMethods = linkedMapOf(
                    "__construct" to PhpMethodMeta("__construct", PhpVisibility.PUBLIC) { ctx, self, args ->
                        initRegexState(ctx, self, args, allowRecursiveChildren = true)
                    },
                    "haschildren" to PhpMethodMeta("hasChildren", PhpVisibility.PUBLIC) { ctx, self, _ ->
                        ctx.callMethod(outerState(self).innerIterator, "haschildren")
                    },
                    "getchildren" to PhpMethodMeta("getChildren", PhpVisibility.PUBLIC) { ctx, self, _ ->
                        val st = outerState(self)
                        val child = ctx.callMethod(st.innerIterator, "getchildren")
                        ctx.createObject(
                            "recursiveregexiterator",
                            listOf(
                                PhpLiteralCell(child),
                                PhpLiteralCell(PhpValue.PhpString.fromString(st.regexPattern)),
                                PhpLiteralCell(PhpValue.PhpInt(st.regexMode.toLong())),
                                PhpLiteralCell(PhpValue.PhpInt(st.regexFlags.toLong())),
                                PhpLiteralCell(PhpValue.PhpInt(st.pregFlags.toLong()))
                            )
                        )
                    }
                )
            )
        )
    }

    private fun registerFileAndDirectoryClasses(
        seekableIterator: PhpInterfaceMeta,
        recursiveIterator: PhpInterfaceMeta,
        iterator: PhpInterfaceMeta?,
        stringable: PhpInterfaceMeta?
    ) {
        splFileInfoMeta = PhpClassMeta(
            name = "SplFileInfo",
            interfaces = listOfNotNull(stringable),
            ownMethods = linkedMapOf(
                "__construct" to PhpMethodMeta("__construct", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val raw = (args.getOrNull(0)?.get() ?: PhpValue.PhpString.EMPTY).toPhpString(ctx)
                    if (self != null && self.nativeData !is SplFileInfoState) {
                        self.nativeData = SplFileInfoState(SplFileInfoState.Kind.FILE_INFO, raw)
                    }
                    PhpValue.PhpNull
                },
                "getpathname" to PhpMethodMeta("getPathname", PhpVisibility.PUBLIC) { _, self, _ ->
                    val s = fileState(self)
                    val path = if (s.kind == SplFileInfoState.Kind.FILE_INFO || s.kind == SplFileInfoState.Kind.FILE_OBJECT) {
                        s.pathname
                    } else {
                        s.currentEntryPath().ifEmpty { s.pathname }
                    }
                    PhpValue.PhpString.fromString(path)
                },
                "getfilename" to PhpMethodMeta("getFilename", PhpVisibility.PUBLIC) { _, self, _ ->
                    val s = fileState(self)
                    val name = s.currentEntryName() ?: s.getFilename()
                    PhpValue.PhpString.fromString(name)
                },
                "getbasename" to PhpMethodMeta("getBasename", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val suffix = args.getOrNull(0)?.get()?.takeIf { it !is PhpValue.PhpNull }?.toPhpString(ctx) ?: ""
                    val s = fileState(self)
                    val target = s.currentEntryPath().ifEmpty { s.pathname }
                    PhpValue.PhpString.fromString(SplFileInfoState(SplFileInfoState.Kind.FILE_INFO, target).getBasename(suffix))
                },
                "getextension" to PhpMethodMeta("getExtension", PhpVisibility.PUBLIC) { _, self, _ ->
                    val s = fileState(self)
                    val target = s.currentEntryPath().ifEmpty { s.pathname }
                    PhpValue.PhpString.fromString(SplFileInfoState(SplFileInfoState.Kind.FILE_INFO, target).getExtension())
                },
                "getpath" to PhpMethodMeta("getPath", PhpVisibility.PUBLIC) { _, self, _ ->
                    PhpValue.PhpString.fromString(fileState(self).getPath())
                },
                "getrealpath" to PhpMethodMeta("getRealPath", PhpVisibility.PUBLIC) { ctx, self, _ ->
                    val s = fileState(self)
                    val target = s.currentEntryPath().ifEmpty { s.pathname }
                    val rp = SplFileInfoState(SplFileInfoState.Kind.FILE_INFO, target).getRealPath(ctx)
                    if (rp != null) PhpValue.PhpString.fromString(rp) else PhpValue.PhpBool.FALSE
                },
                "isfile" to PhpMethodMeta("isFile", PhpVisibility.PUBLIC) { ctx, self, _ ->
                    val st = activeEntryInfo(self).stat(ctx)
                    PhpValue.PhpBool.of(st?.isFile == true)
                },
                "isdir" to PhpMethodMeta("isDir", PhpVisibility.PUBLIC) { ctx, self, _ ->
                    val st = activeEntryInfo(self).stat(ctx)
                    PhpValue.PhpBool.of(st?.isDirectory == true)
                },
                "islink" to PhpMethodMeta("isLink", PhpVisibility.PUBLIC) { ctx, self, _ ->
                    val st = activeEntryInfo(self).lstat(ctx)
                    PhpValue.PhpBool.of(st?.isSymbolicLink == true)
                },
                "getsize" to PhpMethodMeta("getSize", PhpVisibility.PUBLIC) { ctx, self, _ ->
                    val st = activeEntryInfo(self).stat(ctx)
                    PhpValue.PhpInt(st?.size ?: 0L)
                },
                "getmtime" to PhpMethodMeta("getMTime", PhpVisibility.PUBLIC) { ctx, self, _ ->
                    val st = activeEntryInfo(self).stat(ctx)
                    PhpValue.PhpInt(((st?.mtimeMs ?: 0.0) / 1000.0).toLong())
                },
                "getatime" to PhpMethodMeta("getATime", PhpVisibility.PUBLIC) { ctx, self, _ ->
                    val st = activeEntryInfo(self).stat(ctx)
                    PhpValue.PhpInt(((st?.atimeMs ?: 0.0) / 1000.0).toLong())
                },
                "getctime" to PhpMethodMeta("getCTime", PhpVisibility.PUBLIC) { ctx, self, _ ->
                    val st = activeEntryInfo(self).stat(ctx)
                    PhpValue.PhpInt(((st?.ctimeMs ?: 0.0) / 1000.0).toLong())
                },
                "getperms" to PhpMethodMeta("getPerms", PhpVisibility.PUBLIC) { ctx, self, _ ->
                    val st = activeEntryInfo(self).stat(ctx)
                    PhpValue.PhpInt(st?.mode?.toLong() ?: 0L)
                },
                "gettype" to PhpMethodMeta("getType", PhpVisibility.PUBLIC) { ctx, self, _ ->
                    val st = activeEntryInfo(self).lstat(ctx)
                    val t = when {
                        st == null -> "unknown"
                        st.isSymbolicLink -> "link"
                        st.isDirectory -> "dir"
                        st.isFile -> "file"
                        else -> "unknown"
                    }
                    PhpValue.PhpString.fromString(t)
                },
                "isreadable" to PhpMethodMeta("isReadable", PhpVisibility.PUBLIC) { ctx, self, _ ->
                    PhpValue.PhpBool.of(KNodeFs.existsSync(activeEntryInfo(self).resolvedPath(ctx)))
                },
                "iswritable" to PhpMethodMeta("isWritable", PhpVisibility.PUBLIC) { ctx, self, _ ->
                    PhpValue.PhpBool.of(KNodeFs.existsSync(activeEntryInfo(self).resolvedPath(ctx)))
                },
                "openfile" to PhpMethodMeta("openFile", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val mode = args.getOrNull(0)?.get()?.toPhpString(ctx) ?: "r"
                    val target = activeEntryInfo(self).pathname
                    ctx.createObject(
                        "splfileobject",
                        listOf(PhpLiteralCell(PhpValue.PhpString.fromString(target)), PhpLiteralCell(PhpValue.PhpString.fromString(mode)))
                    )
                },
                "__tostring" to PhpMethodMeta("__toString", PhpVisibility.PUBLIC) { _, self, _ ->
                    val s = fileState(self)
                    PhpValue.PhpString.fromString(s.currentEntryPath().ifEmpty { s.pathname })
                }
            )
        )
        registerClass(splFileInfoMeta)

        splFileObjectMeta = PhpClassMeta(
            name = "SplFileObject",
            parentClass = splFileInfoMeta,
            interfaces = listOfNotNull(seekableIterator, recursiveIterator),
            ownConstants = linkedMapOf(
                "DROP_NEW_LINE" to PhpConstantMeta("DROP_NEW_LINE", PhpValue.PhpInt(SplFileInfoState.DROP_NEW_LINE.toLong())),
                "READ_AHEAD" to PhpConstantMeta("READ_AHEAD", PhpValue.PhpInt(SplFileInfoState.READ_AHEAD.toLong())),
                "SKIP_EMPTY" to PhpConstantMeta("SKIP_EMPTY", PhpValue.PhpInt(SplFileInfoState.SKIP_EMPTY.toLong())),
                "READ_CSV" to PhpConstantMeta("READ_CSV", PhpValue.PhpInt(SplFileInfoState.READ_CSV.toLong()))
            ),
            ownMethods = linkedMapOf(
                "__construct" to PhpMethodMeta("__construct", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val raw = (args.getOrNull(0)?.get() ?: PhpValue.PhpString.EMPTY).toPhpString(ctx)
                    val mode = args.getOrNull(1)?.get()?.toPhpString(ctx) ?: "r"
                    val st = SplFileInfoState(SplFileInfoState.Kind.FILE_OBJECT, raw, openMode = mode)
                    st.ensureFileLoaded(ctx)
                    if (self != null) self.nativeData = st
                    PhpValue.PhpNull
                },
                "setflags" to PhpMethodMeta("setFlags", PhpVisibility.PUBLIC) { _, self, args ->
                    val s = fileState(self)
                    s.flags = args.getOrNull(0)?.get()?.toPhpInt()?.toInt() ?: 0
                    s.fileLoaded = false
                    PhpValue.PhpNull
                },
                "getflags" to PhpMethodMeta("getFlags", PhpVisibility.PUBLIC) { _, self, _ ->
                    PhpValue.PhpInt(fileState(self).flags.toLong())
                },
                "fgets" to PhpMethodMeta("fgets", PhpVisibility.PUBLIC) { ctx, self, _ ->
                    val line = fileState(self).readNextLineFromCursor(ctx)
                    if (line != null) PhpValue.PhpString.fromString(line) else PhpValue.PhpBool.FALSE
                },
                "fgetcsv" to PhpMethodMeta("fgetcsv", PhpVisibility.PUBLIC) { ctx, self, _ ->
                    val row = fileState(self).readCsvRow(ctx) ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    PhpValue.PhpArray().apply {
                        for (cell in row) append(PhpValue.PhpString.fromString(cell))
                    }
                },
                "setcsvcontrol" to PhpMethodMeta("setCsvControl", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val s = fileState(self)
                    args.getOrNull(0)?.get()?.toPhpString(ctx)?.firstOrNull()?.let { s.csvDelimiter = it }
                    args.getOrNull(1)?.get()?.toPhpString(ctx)?.firstOrNull()?.let { s.csvEnclosure = it }
                    args.getOrNull(2)?.get()?.toPhpString(ctx)?.firstOrNull()?.let { s.csvEscape = it }
                    PhpValue.PhpNull
                },
                "fwrite" to PhpMethodMeta("fwrite", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val bytes = (args.getOrNull(0)?.get() ?: PhpValue.PhpString.EMPTY).toPhpString(ctx).encodeToByteArray()
                    val limit = args.getOrNull(1)?.get()?.takeIf { it !is PhpValue.PhpNull }?.toPhpInt()?.toInt()
                    val slice = if (limit != null && limit in 0 until bytes.size) bytes.copyOf(limit) else bytes
                    PhpValue.PhpInt(fileState(self).writeBytes(ctx, slice).toLong())
                },
                "ftell" to PhpMethodMeta("ftell", PhpVisibility.PUBLIC) { ctx, self, _ ->
                    val s = fileState(self)
                    s.ensureFileLoaded(ctx)
                    PhpValue.PhpInt(s.fileCursor.toLong())
                },
                "fseek" to PhpMethodMeta("fseek", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val s = fileState(self)
                    s.ensureFileLoaded(ctx)
                    val offset = args.getOrNull(0)?.get()?.toPhpInt()?.toInt() ?: 0
                    val whence = args.getOrNull(1)?.get()?.toPhpInt()?.toInt() ?: 0
                    val target = when (whence) {
                        1 -> s.fileCursor + offset
                        2 -> s.fileBytes.size + offset
                        else -> offset
                    }.coerceIn(0, s.fileBytes.size)
                    s.fileCursor = target
                    PhpValue.PhpInt(0L)
                },
                "eof" to PhpMethodMeta("eof", PhpVisibility.PUBLIC) { ctx, self, _ ->
                    val s = fileState(self)
                    s.ensureFileLoaded(ctx)
                    PhpValue.PhpBool.of(s.fileCursor >= s.fileBytes.size)
                },
                "rewind" to PhpMethodMeta("rewind", PhpVisibility.PUBLIC) { ctx, self, _ ->
                    fileState(self).rewindFile(ctx)
                    PhpValue.PhpNull
                },
                "valid" to PhpMethodMeta("valid", PhpVisibility.PUBLIC) { ctx, self, _ ->
                    PhpValue.PhpBool.of(fileState(self).validFileLine(ctx))
                },
                "current" to PhpMethodMeta("current", PhpVisibility.PUBLIC) { ctx, self, _ ->
                    val s = fileState(self)
                    if ((s.flags and SplFileInfoState.READ_CSV) != 0) {
                        val row = s.readCsvRow(ctx) ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                        PhpValue.PhpArray().apply { for (c in row) append(PhpValue.PhpString.fromString(c)) }
                    } else {
                        PhpValue.PhpString.fromString(s.currentFileLine(ctx))
                    }
                },
                "key" to PhpMethodMeta("key", PhpVisibility.PUBLIC) { _, self, _ ->
                    PhpValue.PhpInt(fileState(self).fileLineNumber.toLong())
                },
                "next" to PhpMethodMeta("next", PhpVisibility.PUBLIC) { ctx, self, _ ->
                    fileState(self).nextFileLine(ctx)
                    PhpValue.PhpNull
                },
                "seek" to PhpMethodMeta("seek", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val s = fileState(self)
                    s.ensureFileLoaded(ctx)
                    val line = args.getOrNull(0)?.get()?.toPhpInt()?.toInt() ?: 0
                    s.fileLineNumber = line.coerceAtLeast(0)
                    PhpValue.PhpNull
                },
                "haschildren" to PhpMethodMeta("hasChildren", PhpVisibility.PUBLIC) { _, _, _ -> PhpValue.PhpBool.FALSE },
                "getchildren" to PhpMethodMeta("getChildren", PhpVisibility.PUBLIC) { _, _, _ -> PhpValue.PhpNull }
            )
        )
        registerClass(splFileObjectMeta)

        directoryIteratorMeta = PhpClassMeta(
            name = "DirectoryIterator",
            parentClass = splFileInfoMeta,
            interfaces = listOfNotNull(seekableIterator, iterator),
            ownMethods = linkedMapOf(
                "__construct" to PhpMethodMeta("__construct", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val raw = (args.getOrNull(0)?.get() ?: PhpValue.PhpString.EMPTY).toPhpString(ctx)
                    val st = SplFileInfoState(SplFileInfoState.Kind.DIRECTORY_ITERATOR, raw, flags = 0)
                    st.loadDirectoryEntries(ctx)
                    if (self != null) self.nativeData = st
                    PhpValue.PhpNull
                },
                "isdot" to PhpMethodMeta("isDot", PhpVisibility.PUBLIC) { _, self, _ ->
                    val name = fileState(self).currentEntryName()
                    PhpValue.PhpBool.of(name == "." || name == "..")
                },
                "rewind" to PhpMethodMeta("rewind", PhpVisibility.PUBLIC) { ctx, self, _ ->
                    val s = fileState(self)
                    s.loadDirectoryEntries(ctx)
                    PhpValue.PhpNull
                },
                "valid" to PhpMethodMeta("valid", PhpVisibility.PUBLIC) { _, self, _ ->
                    val s = fileState(self)
                    PhpValue.PhpBool.of(s.dirCursor in s.dirEntries.indices)
                },
                "current" to PhpMethodMeta("current", PhpVisibility.PUBLIC) { _, self, _ ->
                    self ?: PhpValue.PhpNull
                },
                "key" to PhpMethodMeta("key", PhpVisibility.PUBLIC) { _, self, _ ->
                    PhpValue.PhpInt(fileState(self).dirCursor.toLong())
                },
                "next" to PhpMethodMeta("next", PhpVisibility.PUBLIC) { _, self, _ ->
                    fileState(self).dirCursor++
                    PhpValue.PhpNull
                },
                "seek" to PhpMethodMeta("seek", PhpVisibility.PUBLIC) { _, self, args ->
                    val s = fileState(self)
                    s.dirCursor = args.getOrNull(0)?.get()?.toPhpInt()?.toInt() ?: 0
                    PhpValue.PhpNull
                },
                "__tostring" to PhpMethodMeta("__toString", PhpVisibility.PUBLIC) { _, self, _ ->
                    PhpValue.PhpString.fromString(fileState(self).currentEntryName() ?: "")
                }
            )
        )
        registerClass(directoryIteratorMeta)

        filesystemIteratorMeta = PhpClassMeta(
            name = "FilesystemIterator",
            parentClass = directoryIteratorMeta,
            ownConstants = linkedMapOf(
                "CURRENT_AS_PATHNAME" to PhpConstantMeta("CURRENT_AS_PATHNAME", PhpValue.PhpInt(SplFileInfoState.CURRENT_AS_PATHNAME.toLong())),
                "CURRENT_AS_FILEINFO" to PhpConstantMeta("CURRENT_AS_FILEINFO", PhpValue.PhpInt(SplFileInfoState.CURRENT_AS_FILEINFO.toLong())),
                "CURRENT_AS_SELF" to PhpConstantMeta("CURRENT_AS_SELF", PhpValue.PhpInt(SplFileInfoState.CURRENT_AS_SELF.toLong())),
                "KEY_AS_PATHNAME" to PhpConstantMeta("KEY_AS_PATHNAME", PhpValue.PhpInt(SplFileInfoState.KEY_AS_PATHNAME.toLong())),
                "KEY_AS_FILENAME" to PhpConstantMeta("KEY_AS_FILENAME", PhpValue.PhpInt(SplFileInfoState.KEY_AS_FILENAME.toLong())),
                "FOLLOW_SYMLINKS" to PhpConstantMeta("FOLLOW_SYMLINKS", PhpValue.PhpInt(SplFileInfoState.FOLLOW_SYMLINKS.toLong())),
                "SKIP_DOTS" to PhpConstantMeta("SKIP_DOTS", PhpValue.PhpInt(SplFileInfoState.SKIP_DOTS.toLong())),
                "UNIX_PATHS" to PhpConstantMeta("UNIX_PATHS", PhpValue.PhpInt(SplFileInfoState.UNIX_PATHS.toLong()))
            ),
            ownMethods = linkedMapOf(
                "__construct" to PhpMethodMeta("__construct", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val raw = (args.getOrNull(0)?.get() ?: PhpValue.PhpString.EMPTY).toPhpString(ctx)
                    val flags = args.getOrNull(1)?.get()?.toPhpInt()?.toInt()
                        ?: (SplFileInfoState.KEY_AS_PATHNAME or SplFileInfoState.CURRENT_AS_FILEINFO or SplFileInfoState.SKIP_DOTS)
                    val st = SplFileInfoState(SplFileInfoState.Kind.FILESYSTEM_ITERATOR, raw, flags = flags or SplFileInfoState.SKIP_DOTS)
                    st.loadDirectoryEntries(ctx)
                    if (self != null) self.nativeData = st
                    PhpValue.PhpNull
                },
                "setflags" to PhpMethodMeta("setFlags", PhpVisibility.PUBLIC) { _, self, args ->
                    fileState(self).flags = args.getOrNull(0)?.get()?.toPhpInt()?.toInt() ?: 0
                    PhpValue.PhpNull
                },
                "getflags" to PhpMethodMeta("getFlags", PhpVisibility.PUBLIC) { _, self, _ ->
                    PhpValue.PhpInt(fileState(self).flags.toLong())
                },
                "current" to PhpMethodMeta("current", PhpVisibility.PUBLIC) { ctx, self, _ ->
                    val s = fileState(self)
                    val path = s.currentEntryPath()
                    when {
                        (s.flags and SplFileInfoState.CURRENT_AS_PATHNAME) != 0 -> PhpValue.PhpString.fromString(path)
                        (s.flags and SplFileInfoState.CURRENT_AS_SELF) != 0 -> self ?: PhpValue.PhpNull
                        else -> ctx.createObject("splfileinfo", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(path))))
                    }
                },
                "key" to PhpMethodMeta("key", PhpVisibility.PUBLIC) { _, self, _ ->
                    val s = fileState(self)
                    val keyStr = if ((s.flags and SplFileInfoState.KEY_AS_FILENAME) != 0) {
                        s.currentEntryName() ?: ""
                    } else {
                        s.currentEntryPath()
                    }
                    PhpValue.PhpString.fromString(keyStr)
                }
            )
        )
        registerClass(filesystemIteratorMeta)

        recursiveDirIteratorMeta = PhpClassMeta(
            name = "RecursiveDirectoryIterator",
            parentClass = filesystemIteratorMeta,
            interfaces = listOf(recursiveIterator),
            ownMethods = linkedMapOf(
                "__construct" to PhpMethodMeta("__construct", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val raw = (args.getOrNull(0)?.get() ?: PhpValue.PhpString.EMPTY).toPhpString(ctx)
                    val flags = args.getOrNull(1)?.get()?.toPhpInt()?.toInt()
                        ?: (SplFileInfoState.KEY_AS_PATHNAME or SplFileInfoState.CURRENT_AS_FILEINFO)
                    val st = SplFileInfoState(
                        kind = SplFileInfoState.Kind.RECURSIVE_DIRECTORY_ITERATOR,
                        rawPath = raw,
                        flags = flags or SplFileInfoState.SKIP_DOTS,
                        rootBasePath = raw
                    )
                    st.loadDirectoryEntries(ctx)
                    if (self != null) self.nativeData = st
                    PhpValue.PhpNull
                },
                "haschildren" to PhpMethodMeta("hasChildren", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val s = fileState(self)
                    val name = s.currentEntryName() ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    if (name == "." || name == "..") return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    val st = activeEntryInfo(self).lstat(ctx) ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    val allowLinks = args.getOrNull(0)?.get()?.isTruthy() == true || (s.flags and SplFileInfoState.FOLLOW_SYMLINKS) != 0
                    if (st.isSymbolicLink && !allowLinks) return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    PhpValue.PhpBool.of(st.isDirectory)
                },
                "getchildren" to PhpMethodMeta("getChildren", PhpVisibility.PUBLIC) { ctx, self, _ ->
                    val s = fileState(self)
                    val childPath = s.currentEntryPath()
                    val child = ctx.createObject(
                        "recursivedirectoryiterator",
                        listOf(PhpLiteralCell(PhpValue.PhpString.fromString(childPath)), PhpLiteralCell(PhpValue.PhpInt(s.flags.toLong())))
                    )
                    val root = s.rootBasePath.ifEmpty { s.pathname }
                    val childState = SplFileInfoState(
                        kind = SplFileInfoState.Kind.RECURSIVE_DIRECTORY_ITERATOR,
                        rawPath = childPath,
                        flags = s.flags,
                        rootBasePath = root
                    )
                    childState.loadDirectoryEntries(ctx)
                    child.nativeData = childState
                    child
                },
                "getsubpath" to PhpMethodMeta("getSubPath", PhpVisibility.PUBLIC) { _, self, _ ->
                    PhpValue.PhpString.fromString(fileState(self).getSubPath())
                },
                "getsubpathname" to PhpMethodMeta("getSubPathname", PhpVisibility.PUBLIC) { _, self, _ ->
                    PhpValue.PhpString.fromString(fileState(self).getSubPathname())
                }
            )
        )
        registerClass(recursiveDirIteratorMeta)
    }

    private fun registerFunctions(engine: PhpEngine) {
        registerFunction("spl_autoload_register", PhpFunction("spl_autoload_register") { ctx, args ->
                val callback = args.getOrNull(0)?.get()
                val prepend = args.getOrNull(2)?.get()?.isTruthy() == true
                val list = autoloaders(ctx)
                val target = if (callback == null || callback is PhpValue.PhpNull) {
                    PhpValue.PhpString.fromString("spl_autoload")
                } else {
                    callback
                }
                if (prepend) list.add(0, target) else list.add(target)
                PhpValue.PhpBool.TRUE
            }
        )

        registerFunction("spl_autoload_unregister", PhpFunction("spl_autoload_unregister") { ctx, args ->
                val callback = args.getOrNull(0)?.get() ?: return@PhpFunction PhpValue.PhpBool.FALSE
                val list = autoloaders(ctx)
                val key = callbackKey(ctx, callback)
                val idx = list.indexOfFirst { callbackKey(ctx, it) == key }
                if (idx >= 0) {
                    list.removeAt(idx)
                    PhpValue.PhpBool.TRUE
                } else {
                    PhpValue.PhpBool.FALSE
                }
            }
        )

        registerFunction("spl_autoload_functions", PhpFunction("spl_autoload_functions") { ctx, _ ->
                PhpValue.PhpArray().apply {
                    for (cb in autoloaders(ctx)) append(cb)
                }
            }
        )

        registerFunction("spl_autoload_call", PhpFunction("spl_autoload_call") { ctx, args ->
                val className = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
                invokeAutoloaders(engine, ctx, className)
                PhpValue.PhpNull
            }
        )

        registerFunction("spl_autoload_extensions", PhpFunction("spl_autoload_extensions") { ctx, args ->
                val arg = args.getOrNull(0)?.get()
                if (arg != null && arg !is PhpValue.PhpNull) {
                    ctx.internalVars[CTX_AUTOLOAD_EXTS_KEY] = arg.toPhpString(ctx)
                }
                val cur = ctx.internalVars[CTX_AUTOLOAD_EXTS_KEY] as? String ?: ".inc,.php"
                PhpValue.PhpString.fromString(cur)
            }
        )

        registerFunction("spl_autoload", PhpFunction("spl_autoload") { ctx, args ->
                val className = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
                val exts = (args.getOrNull(1)?.get()?.takeIf { it !is PhpValue.PhpNull }?.toPhpString(ctx)
                    ?: (ctx.internalVars[CTX_AUTOLOAD_EXTS_KEY] as? String ?: ".inc,.php"))
                    .split(',')
                val rel = className.lowercase().replace('\\', '/')
                for (ext in exts) {
                    val trimmed = ext.trim()
                    if (trimmed.isEmpty()) continue
                    val candidate = ctx.resolveFilePath("$rel$trimmed")
                    if (KNodeFs.existsSync(candidate)) {
                        ctx.callFunction("require_once", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(candidate))))
                        break
                    }
                }
                PhpValue.PhpNull
            }
        )

        registerFunction("spl_object_id", PhpFunction("spl_object_id") { _, args ->
                val obj = args.getOrNull(0)?.get() as? PhpValue.PhpObject
                    ?: throw IllegalArgumentException("spl_object_id(): Argument #1 (\$object) must be of type object")
                PhpValue.PhpInt(obj.objectId.toLong())
            }
        )

        registerFunction("spl_object_hash", PhpFunction("spl_object_hash") { _, args ->
                val obj = args.getOrNull(0)?.get() as? PhpValue.PhpObject
                    ?: throw IllegalArgumentException("spl_object_hash(): Argument #1 (\$object) must be of type object")
                val hex = obj.objectId.toString(16).padStart(16, '0')
                PhpValue.PhpString.fromString("00000000$hex" + "00000000")
            }
        )

        registerFunction("spl_classes", PhpFunction("spl_classes") { _, _ ->
                PhpValue.PhpArray().apply {
                    for (cls in engine.classes.values) {
                        set(cls.name, PhpValue.PhpString.fromString(cls.name))
                    }
                }
            }
        )

        registerFunction("class_implements", PhpFunction("class_implements") { ctx, args ->
                val meta = resolveMetaForInspection(engine, ctx, args.getOrNull(0)?.get(), args.getOrNull(1)?.get()?.isTruthy() != false)
                    ?: return@PhpFunction PhpValue.PhpBool.FALSE
                val seen = LinkedHashMap<String, String>()
                fun collectIface(iface: PhpInterfaceMeta) {
                    seen[iface.name] = iface.name
                    for (p in iface.parentInterfaces) collectIface(p)
                }
                var cur: PhpClassMeta? = meta
                while (cur != null) {
                    for (i in cur.interfaces) collectIface(i)
                    cur = cur.parentClass
                }
                PhpValue.PhpArray().apply {
                    for (name in seen.keys) set(name, PhpValue.PhpString.fromString(name))
                }
            }
        )

        registerFunction("class_parents", PhpFunction("class_parents") { ctx, args ->
                val meta = resolveMetaForInspection(engine, ctx, args.getOrNull(0)?.get(), args.getOrNull(1)?.get()?.isTruthy() != false)
                    ?: return@PhpFunction PhpValue.PhpBool.FALSE
                val out = PhpValue.PhpArray()
                var cur = meta.parentClass
                while (cur != null) {
                    out[cur.name] = PhpValue.PhpString.fromString(cur.name)
                    cur = cur.parentClass
                }
                out
            }
        )

        registerFunction("class_uses", PhpFunction("class_uses") { ctx, args ->
                val meta = resolveMetaForInspection(engine, ctx, args.getOrNull(0)?.get(), args.getOrNull(1)?.get()?.isTruthy() != false)
                    ?: return@PhpFunction PhpValue.PhpBool.FALSE
                PhpValue.PhpArray().apply {
                    for (tr in meta.traits) set(tr.name, PhpValue.PhpString.fromString(tr.name))
                }
            }
        )

        registerFunction("iterator_to_array", PhpFunction("iterator_to_array") { ctx, args ->
                val target = args.getOrNull(0)?.get() ?: return@PhpFunction PhpValue.PhpArray()
                val preserveKeys = args.getOrNull(1)?.get()?.isTruthy() != false
                val out = PhpValue.PhpArray()
                if (target is PhpValue.PhpArray) {
                    for ((k, v) in target.entriesList()) {
                        if (preserveKeys) {
                            out[k] = v
                        } else {
                            out.append(v)
                        }
                    }
                    return@PhpFunction out
                }
                val iterObj = resolveIteratorObject(ctx, target) ?: return@PhpFunction out
                ctx.callMethod(iterObj, "rewind")
                while (ctx.callMethod(iterObj, "valid").isTruthy()) {
                    val value = ctx.callMethod(iterObj, "current")
                    if (preserveKeys) {
                        val key = ctx.callMethod(iterObj, "key")
                        when (key) {
                            is PhpValue.PhpInt -> out[key.value] = value
                            else -> out[key.toPhpString(ctx)] = value
                        }
                    } else {
                        out.append(value)
                    }
                    ctx.callMethod(iterObj, "next")
                }
                out
            }
        )

        registerFunction("iterator_count", PhpFunction("iterator_count") { ctx, args ->
                val target = args.getOrNull(0)?.get() ?: return@PhpFunction PhpValue.PhpInt(0L)
                if (target is PhpValue.PhpArray) return@PhpFunction PhpValue.PhpInt(target.size.toLong())
                val iterObj = resolveIteratorObject(ctx, target) ?: return@PhpFunction PhpValue.PhpInt(0L)
                var count = 0L
                ctx.callMethod(iterObj, "rewind")
                while (ctx.callMethod(iterObj, "valid").isTruthy()) {
                    count++
                    ctx.callMethod(iterObj, "next")
                }
                PhpValue.PhpInt(count)
            }
        )

        registerFunction("iterator_apply", PhpFunction("iterator_apply") { ctx, args ->
                val target = args.getOrNull(0)?.get() ?: return@PhpFunction PhpValue.PhpInt(0L)
                val cb = args.getOrNull(1)?.get() ?: return@PhpFunction PhpValue.PhpInt(0L)
                val extraArgs = args.getOrNull(2)?.get() as? PhpValue.PhpArray
                val iterObj = resolveIteratorObject(ctx, target) ?: return@PhpFunction PhpValue.PhpInt(0L)
                var count = 0L
                ctx.callMethod(iterObj, "rewind")
                while (ctx.callMethod(iterObj, "valid").isTruthy()) {
                    count++
                    val callArgs = mutableListOf<PhpReference>(PhpLiteralCell(iterObj))
                    if (extraArgs != null) {
                        for (v in extraArgs.values()) callArgs.add(PhpLiteralCell(v))
                    }
                    val res = ctx.callCallable(cb, callArgs)
                    if (!res.isTruthy()) break
                    ctx.callMethod(iterObj, "next")
                }
                PhpValue.PhpInt(count)
            }
        )
    }

    @Suppress("UNCHECKED_CAST")
    private fun autoloaders(ctx: PhpContext): MutableList<PhpValue> {
        val existing = ctx.internalVars[CTX_AUTOLOADERS_KEY] as? MutableList<PhpValue>
        if (existing != null) return existing
        val created = mutableListOf<PhpValue>()
        ctx.internalVars[CTX_AUTOLOADERS_KEY] = created
        return created
    }

    private fun invokeAutoloaders(engine: PhpEngine, ctx: PhpContext, className: String) {
        val loaders = autoloaders(ctx).toList()
        val norm = PhpIdentifiers.normalizeRegistryName(className)
        for (loader in loaders) {
            if (ctx.classes.containsKey(norm) || ctx.interfaces.containsKey(norm)) {
                return
            }
            ctx.callCallable(loader, listOf(PhpLiteralCell(PhpValue.PhpString.fromString(className))))
            if (!ctx.classes.containsKey(norm)) {
                engine.classes[norm]?.let { ctx.classes[norm] = it }
            }
        }
    }

    private fun callbackKey(ctx: PhpContext, value: PhpValue): String = when (value) {
        is PhpValue.PhpObject -> "obj#${value.objectId}"
        is PhpValue.PhpClosure -> "closure#${value.hashCode()}"
        is PhpValue.PhpArray -> value.values().joinToString("::") { callbackKey(ctx, it) }
        else -> value.toPhpString(ctx).lowercase()
    }

    private fun resolveMetaForInspection(engine: PhpEngine, ctx: PhpContext, target: PhpValue?, autoload: Boolean): PhpClassMeta? {
        return when (target) {
            is PhpValue.PhpObject -> target.classMeta
            is PhpValue.PhpString -> {
                val name = target.asUtf8String().trimStart('\\')
                val norm = PhpIdentifiers.normalizeRegistryName(name)
                if (autoload) ctx.tryResolveClass(name) else (ctx.classes[norm] ?: engine.classes[norm])
            }
            else -> null
        }
    }

    private fun resolveIteratorObject(ctx: PhpContext, target: PhpValue): PhpValue.PhpObject? {
        val obj = target as? PhpValue.PhpObject ?: return null
        return if (obj.classMeta.implementsInterface("iterator")) {
            obj
        } else if (obj.classMeta.implementsInterface("iteratoraggregate")) {
            ctx.callMethod(obj, "getiterator") as? PhpValue.PhpObject
        } else {
            obj
        }
    }

    private fun listState(self: PhpValue.PhpObject?): SplListState {
        val obj = self ?: throw IllegalStateException("SPL list method called without object")
        val existing = obj.nativeData as? SplListState
        if (existing != null) return existing
        return SplListState().also { obj.nativeData = it }
    }

    private fun heapState(self: PhpValue.PhpObject?, defaultKind: SplHeapState.Kind): SplHeapState {
        val obj = self ?: throw IllegalStateException("SPL heap method called without object")
        val existing = obj.nativeData as? SplHeapState
        if (existing != null) return existing
        return SplHeapState(defaultKind).also { obj.nativeData = it }
    }

    private fun objStorageState(self: PhpValue.PhpObject?): SplObjectStorageState {
        val obj = self ?: throw IllegalStateException("SplObjectStorage method called without object")
        val existing = obj.nativeData as? SplObjectStorageState
        if (existing != null) return existing
        return SplObjectStorageState().also { obj.nativeData = it }
    }

    private fun arrayState(self: PhpValue.PhpObject?, isFixed: Boolean = false): SplArrayState {
        val obj = self ?: throw IllegalStateException("SPL array method called without object")
        val existing = obj.nativeData as? SplArrayState
        if (existing != null) return existing
        return SplArrayState(isFixedArray = isFixed).also { obj.nativeData = it }
    }

    private fun outerState(self: PhpValue.PhpObject?): SplOuterIteratorState {
        val obj = self ?: throw IllegalStateException("SPL outer iterator method called without object")
        return obj.nativeData as? SplOuterIteratorState
            ?: throw IllegalStateException("OuterIterator not initialized")
    }

    private fun fileState(self: PhpValue.PhpObject?): SplFileInfoState {
        val obj = self ?: throw IllegalStateException("SplFileInfo method called without object")
        return obj.nativeData as? SplFileInfoState
            ?: throw IllegalStateException("SplFileInfo not initialized")
    }

    private fun activeEntryInfo(self: PhpValue.PhpObject?): SplFileInfoState {
        val s = fileState(self)
        val entryPath = s.currentEntryPath()
        return if (entryPath.isEmpty()) s else SplFileInfoState(SplFileInfoState.Kind.FILE_INFO, entryPath)
    }

    private fun compareGeneric(ctx: PhpContext, a: PhpValue, b: PhpValue): Int {
        return if ((a is PhpValue.PhpInt || a is PhpValue.PhpFloat) && (b is PhpValue.PhpInt || b is PhpValue.PhpFloat)) {
            a.toPhpFloat().compareTo(b.toPhpFloat())
        } else {
            a.toPhpString(ctx).compareTo(b.toPhpString(ctx))
        }
    }
}
