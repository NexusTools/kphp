package com.nexustools.kphp.compiler

import com.nexustools.jitdynamo.ir.DynamoFormatTemplateDescriptor
import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoPrecompiledArtifactDescriptor
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.spi.DynamoCompiledFunction
import com.nexustools.jitdynamo.spi.DynamoCompiledModule
import com.nexustools.jitdynamo.spi.DynamoException
import com.nexustools.jitdynamo.spi.DynamoRuntimeHooks
import com.nexustools.jitdynamo.spi.DynamoShapeObject
import com.nexustools.kphp.runtime.PhpArrayOffsetRef
import com.nexustools.kphp.runtime.PhpAttributeMeta
import com.nexustools.kphp.runtime.PhpClassMeta
import com.nexustools.kphp.runtime.PhpConstantMeta
import com.nexustools.kphp.runtime.PhpContext
import com.nexustools.kphp.runtime.PhpEnumMeta
import com.nexustools.kphp.runtime.PhpError
import com.nexustools.kphp.runtime.PhpExitSignal
import com.nexustools.kphp.runtime.PhpFatalError
import com.nexustools.kphp.runtime.PhpFrameMetadata
import com.nexustools.kphp.runtime.PhpFunction
import com.nexustools.kphp.runtime.PhpIdentifiers
import com.nexustools.kphp.runtime.PhpInterfaceMeta
import com.nexustools.kphp.runtime.PhpLiteralCell
import com.nexustools.kphp.runtime.PhpMethodMeta
import com.nexustools.kphp.runtime.PhpParameterMeta
import com.nexustools.kphp.runtime.PhpPropertyMeta
import com.nexustools.kphp.runtime.PhpReference
import com.nexustools.kphp.runtime.PhpThrowable
import com.nexustools.kphp.runtime.PhpTraitAdaptation
import com.nexustools.kphp.runtime.PhpTraitMeta
import com.nexustools.kphp.runtime.PhpTypeError
import com.nexustools.kphp.runtime.PhpValue
import com.nexustools.kphp.runtime.PhpVariableCell
import com.nexustools.kphp.runtime.PhpVisibility
import kotlin.coroutines.cancellation.CancellationException
import kotlin.reflect.KClass

/**
 * Full [DynamoRuntimeHooks] implementation bridging Dynamo IR execution (Interpreter, JVM Bytecode,
 * and Native JIT) to [PhpContext], COW [PhpValue.PhpArray], direct PHP->JVM classes, [PhpValue.PhpObject]
 * shape slots, by-reference cells, PHP 8.5 dynamic operators, precompiled artifact pools, and
 * numeric-ID compiler intrinsics.
 */
class KphpDynamoRuntimeHooks(
    var context: PhpContext,
    var strictTypes: Boolean = false,
    val optimizationBundle: KphpOptimizationBundle? = null
) : DynamoRuntimeHooks {
    private var compiledModuleGeneration: Long = 0L

    var compiledModule: DynamoCompiledModule? = null
        set(value) {
            if (field !== value) {
                field = value
                compiledModuleGeneration++
                compiledFnCache.clear()
                compiledObjectClassCache.clear()
                compiledClassSimpleNames = emptySet()
                compiledClassQualifiedNames = emptySet()
                if (value != null) {
                    val classes = value.declaration.classes
                    if (classes.isNotEmpty()) {
                        val simple = HashSet<String>(classes.size * 2)
                        val qualified = HashSet<String>(classes.size * 2)
                        for (c in classes) {
                            simple.add(c.name)
                            qualified.add(c.qualifiedName)
                        }
                        compiledClassSimpleNames = simple
                        compiledClassQualifiedNames = qualified
                    }
                }
            }
        }

    private class IdentityRef(val target: Any) {
        override fun hashCode(): Int = target.hashCode()
        override fun equals(other: Any?): Boolean = other is IdentityRef && other.target === target
    }

    private val typeSpecPool = KphpTypeSpecPool()
    private val precompiledArtifactCache = HashMap<DynamoPrecompiledArtifactDescriptor, Any>()
    private val precompiledArtifactObjects = HashSet<Any>()
    private val precompiledArtifactMeta: PhpClassMeta by lazy { PhpClassMeta("__kphp_precompiled_artifact") }
    private val formatTemplateCache = HashMap<DynamoFormatTemplateDescriptor, KphpCompiledTemplateObject>()
    private val frameMetaCache = HashMap<String, PhpFrameMetadata>()
    private val compiledFnCache = HashMap<String, DynamoCompiledFunction>()
    private val compiledObjectClassCache = HashMap<KClass<*>, Boolean>()
    private var compiledClassSimpleNames: Set<String> = emptySet()
    private var compiledClassQualifiedNames: Set<String> = emptySet()
    private val dynamicHostProps = HashMap<IdentityRef, LinkedHashMap<String, PhpValue>>()
    private val compiledObjectWrappers = HashMap<IdentityRef, PhpValue.PhpObject>()
    private val syncingObjects = HashSet<IdentityRef>()
    private val silenceSavedLevels = mutableListOf<Int>()
    private val generatorStepHolders = LinkedHashMap<Int, GeneratorStepState>()
    private val pendingMetaRefreshers = mutableListOf<() -> Boolean>()
    private var nextGeneratorId = 1

    private class GeneratorStepState(
        val stepFnName: String,
        val stateArray: PhpValue.PhpArray
    ) {
        var yieldedKey: PhpValue? = null
        var yieldedValue: PhpValue = PhpValue.PhpNull
        var hasYielded: Boolean = false
        var isDone: Boolean = false
        var returnValue: PhpValue = PhpValue.PhpNull
    }

    override fun resolveFormatTemplate(descriptor: DynamoFormatTemplateDescriptor): Any =
        formatTemplateCache.getOrPut(descriptor) {
            KphpFormatTemplateParser.compileDescriptor(descriptor).also { recordMaterializedArtifact(it) }
        }

    override fun resolvePrecompiledArtifact(descriptor: DynamoPrecompiledArtifactDescriptor): Any {
        if (descriptor.kindTag == KphpArtifactKinds.CONST_ARRAY_TEMPLATE) {
            val baseTemplate = precompiledArtifactCache.getOrPut(descriptor) {
                val payload = descriptor.payload["entries"] as? KphpArtifactKinds.ConstArrayPayload
                    ?: KphpArtifactKinds.ConstArrayPayload(emptyList())
                KphpArtifactKinds.buildTemplatePhpArray(payload)
            } as PhpValue.PhpArray
            return PhpValue.PhpArray.fromTemplate(baseTemplate)
        }
        return precompiledArtifactCache.getOrPut(descriptor) {
            when (descriptor.kindTag) {
                KphpArtifactKinds.PRECOMPILED_STRING -> PhpValue.PhpString.fromPreencodedBytes(
                    bytes = descriptor.binaryPayload,
                    utf8String = descriptor.key,
                    precomputeMetadata = true
                )
                KphpArtifactKinds.TYPE_SPEC -> typeSpecPool.intern(descriptor.key)
                KphpArtifactKinds.STRICT_VALUE_SET,
                KphpArtifactKinds.ARRAY_KEY_SET -> KphpPrecompiledHashSet.materialize(descriptor)
                KphpStructuredClassDesc.KIND_FUNCTION,
                KphpStructuredClassDesc.KIND_INTERFACE,
                KphpStructuredClassDesc.KIND_TRAIT,
                KphpStructuredClassDesc.KIND_CLASS,
                KphpStructuredClassDesc.KIND_ENUM -> descriptor.payload[KphpStructuredClassDesc.PAYLOAD_KEY] ?: Unit
                else -> optimizationBundle?.artifactMaterializers
                    ?.get(descriptor.kindTag)
                    ?.materialize(descriptor, descriptor.payload)
                    ?: Unit
            }.also { recordMaterializedArtifact(it) }
        }
    }

    private fun recordMaterializedArtifact(value: Any) {
        if (value !is PhpValue &&
            value !is PhpReference &&
            value !is String &&
            value !is Boolean &&
            value !is Number &&
            value !is Char &&
            value !is ByteArray &&
            value !== Unit
        ) {
            precompiledArtifactObjects.add(value)
        }
    }

    override fun concatStrings(parts: Array<Any?>): Any {
        val sb = StringBuilder()
        for (p in parts) {
            when (p) {
                null, PhpValue.PhpNull -> Unit
                is Boolean -> if (p) sb.append('1')
                is Double -> sb.append(PhpValue.PhpFloat(p).toPhpString(context))
                is Float -> sb.append(PhpValue.PhpFloat(p.toDouble()).toPhpString(context))
                is String -> sb.append(p)
                is PhpValue.PhpString -> sb.append(p.asUtf8String())
                is PhpValue -> sb.append(p.toPhpString(context))
                is PhpReference -> sb.append(p.get().toPhpString(context))
                else -> sb.append(p.toString())
            }
        }
        return sb.toString()
    }

    fun toPhpValue(raw: Any?): PhpValue = when (raw) {
        null -> PhpValue.PhpNull
        is PhpValue -> raw
        is PhpReference -> raw.get()
        Unit -> PhpValue.PhpNull
        is String -> PhpValue.PhpString.fromString(raw)
        is PhpThrowable -> wrapPhpThrowableAsObject(raw)
        else -> {
            when {
                raw in precompiledArtifactObjects -> PhpValue.PhpObject(precompiledArtifactMeta, context, raw)
                isCompiledPhpObject(raw) -> wrapCompiledObjectAsPhpObject(raw)
                else -> PhpValue.fromAny(raw)
            }
        }
    }

    private fun isCompiledPhpObject(raw: Any): Boolean {
        if (raw is PhpValue || raw is PhpThrowable || raw is com.nexustools.jitdynamo.spi.DynamoForeignValue) {
            return false
        }
        if (raw is DynamoShapeObject) {
            return raw !in precompiledArtifactObjects
        }
        if (raw is Boolean || raw is Number || raw is Char || raw is String || raw is ByteArray ||
            raw is List<*> || raw is Map<*, *> || raw in precompiledArtifactObjects
        ) {
            return false
        }
        val cls = raw::class
        compiledObjectClassCache[cls]?.let { return it }
        val simpleName = cls.simpleName
        val qn = cls.qualifiedName
        val isCompiled = (simpleName != null && simpleName in compiledClassSimpleNames) ||
            (qn != null && (qn in compiledClassQualifiedNames || context.tryResolveClass(resolvePhpClassName(qn)) != null))
        compiledObjectClassCache[cls] = isCompiled
        return isCompiled
    }

    private fun resolveShapeSlot(shape: DynamoShapeObject, clean: String): Int {
        val direct = shape.resolveDynamoSlot(clean)
        if (direct >= 0) return direct
        return shape.resolveDynamoSlot("\$$clean")
    }

    private fun resolveCompiledClassMeta(raw: Any): PhpClassMeta {
        val qn = raw::class.qualifiedName
        if (qn != null) {
            val phpName = resolvePhpClassName(qn)
            context.tryResolveClass(phpName)?.let { return it }
        }
        val simpleName = raw::class.simpleName ?: "stdClass"
        return context.tryResolveClass(simpleName) ?: PhpClassMeta(simpleName)
    }

    private fun wrapCompiledObjectAsPhpObject(raw: Any): PhpValue.PhpObject {
        val key = IdentityRef(raw)
        val meta = resolveCompiledClassMeta(raw)
        val wrapper = compiledObjectWrappers.getOrPut(key) {
            PhpValue.PhpObject(meta, context, raw)
        }
        if (syncingObjects.add(key)) {
            try {
                if (raw is DynamoShapeObject) {
                    for ((propName, propMeta) in meta.properties) {
                        if (propMeta.isStatic) continue
                        val slot = resolveShapeSlot(raw, propName)
                        if (slot >= 0) {
                            val fieldVal = raw.readDynamoSlot(slot)
                            val synced = when {
                                fieldVal != null -> toPhpValue(fieldVal)
                                wrapper.hasProperty(propName) -> PhpValue.PhpNull
                                else -> propMeta.defaultValue
                            }
                            wrapper.writePropertyRaw(propName, synced)
                        }
                    }
                }
                dynamicHostProps[key]?.forEach { (dynName, dynVal) ->
                    wrapper.writePropertyRaw(dynName, dynVal)
                }
            } finally {
                syncingObjects.remove(key)
            }
        }
        return wrapper
    }

    fun toPhpRef(raw: Any?): PhpReference = when (raw) {
        is PhpReference -> raw
        else -> PhpLiteralCell(toPhpValue(raw))
    }

    override fun dynamicBinary(opcode: DynamoOpcode, left: Any?, right: Any?): Any? {
        val l = toPhpValue(left)
        val r = toPhpValue(right)
        return when (opcode) {
            DynamoOpcode.DYN_ADD -> context.add(l, r)
            DynamoOpcode.DYN_SUB -> context.subtract(l, r)
            DynamoOpcode.DYN_MUL -> context.multiply(l, r)
            DynamoOpcode.DYN_DIV -> context.divide(l, r)
            DynamoOpcode.DYN_MOD -> context.modulo(l, r)
            DynamoOpcode.DYN_POW -> context.pow(l, r)
            DynamoOpcode.DYN_CONCAT -> context.concat(l, r)
            DynamoOpcode.DYN_BIT_AND -> bitwiseBinary(l, r) { a, b -> a and b }
            DynamoOpcode.DYN_BIT_OR -> bitwiseBinary(l, r) { a, b -> a or b }
            DynamoOpcode.DYN_BIT_XOR -> bitwiseBinary(l, r) { a, b -> a xor b }
            DynamoOpcode.DYN_SHL -> {
                val shift = r.toPhpInt()
                if (shift < 0L) throw PhpError("Bit shift by negative number", phpFile = context.currentFile, phpLine = context.currentLine)
                val res = if (shift >= 64L) 0L else l.toPhpInt() shl shift.toInt()
                PhpValue.PhpInt(res)
            }
            DynamoOpcode.DYN_SHR -> {
                val shift = r.toPhpInt()
                if (shift < 0L) throw PhpError("Bit shift by negative number", phpFile = context.currentFile, phpLine = context.currentLine)
                val lv = l.toPhpInt()
                val res = if (shift >= 64L) (if (lv < 0L) -1L else 0L) else lv shr shift.toInt()
                PhpValue.PhpInt(res)
            }
            DynamoOpcode.DYN_USHR -> {
                val shift = r.toPhpInt()
                if (shift < 0L) throw PhpError("Bit shift by negative number", phpFile = context.currentFile, phpLine = context.currentLine)
                val res = if (shift >= 64L) 0L else l.toPhpInt() ushr shift.toInt()
                PhpValue.PhpInt(res)
            }
            else -> throw UnsupportedOperationException("Unsupported binary opcode in KPHP runtime: $opcode")
        }
    }

    private inline fun bitwiseBinary(
        left: PhpValue,
        right: PhpValue,
        op: (Long, Long) -> Long
    ): PhpValue {
        if (left is PhpValue.PhpString && right is PhpValue.PhpString) {
            val lb = left.asBytes()
            val rb = right.asBytes()
            val len = minOf(lb.size, rb.size)
            val out = ByteArray(len) { i ->
                op((lb[i].toInt() and 0xFF).toLong(), (rb[i].toInt() and 0xFF).toLong()).toByte()
            }
            return PhpValue.PhpString.fromBytes(out)
        }
        return PhpValue.PhpInt(op(left.toPhpInt(), right.toPhpInt()))
    }

    override fun dynamicCompare(opcode: DynamoOpcode, left: Any?, right: Any?): Any? {
        val l = toPhpValue(left)
        val r = toPhpValue(right)
        return when (opcode) {
            DynamoOpcode.DYN_EQ -> l.looseEquals(r)
            DynamoOpcode.DYN_NE -> !l.looseEquals(r)
            DynamoOpcode.DYN_STRICT_EQ -> l.strictEquals(r)
            DynamoOpcode.DYN_STRICT_NE -> !l.strictEquals(r)
            DynamoOpcode.DYN_LT -> l.phpCompare(r) < 0
            DynamoOpcode.DYN_LE -> l.phpCompare(r) <= 0
            DynamoOpcode.DYN_GT -> l.phpCompare(r) > 0
            DynamoOpcode.DYN_GE -> l.phpCompare(r) >= 0
            DynamoOpcode.DYN_SPACESHIP -> PhpValue.PhpInt(l.phpCompare(r).toLong())
            else -> throw UnsupportedOperationException("Unsupported compare opcode in KPHP runtime: $opcode")
        }
    }

    override fun dynamicUnary(opcode: DynamoOpcode, value: Any?): Any? {
        val v = toPhpValue(value)
        return when (opcode) {
            DynamoOpcode.DYN_NEG -> when (v) {
                is PhpValue.PhpInt -> if (v.value == Long.MIN_VALUE) PhpValue.PhpFloat(-(v.value.toDouble())) else PhpValue.PhpInt(-v.value)
                is PhpValue.PhpFloat -> PhpValue.PhpFloat(-v.value)
                is PhpValue.PhpString -> {
                    val s = v.asUtf8String().trim()
                    val asLong = s.toLongOrNull()
                    if (asLong != null) PhpValue.PhpInt(-asLong) else PhpValue.PhpFloat(-v.parseLeadingDouble())
                }
                else -> PhpValue.PhpInt(-v.toPhpInt())
            }
            DynamoOpcode.DYN_POS -> when (v) {
                is PhpValue.PhpInt, is PhpValue.PhpFloat -> v
                is PhpValue.PhpString -> {
                    val s = v.asUtf8String().trim()
                    val asLong = s.toLongOrNull()
                    if (asLong != null) PhpValue.PhpInt(asLong) else PhpValue.PhpFloat(v.parseLeadingDouble())
                }
                else -> PhpValue.PhpInt(v.toPhpInt())
            }
            DynamoOpcode.DYN_BIT_NOT -> when (v) {
                is PhpValue.PhpString -> {
                    val bytes = v.asBytes()
                    PhpValue.PhpString.fromBytes(ByteArray(bytes.size) { i -> (bytes[i].toInt() xor 0xFF).toByte() })
                }
                is PhpValue.PhpFloat -> PhpValue.PhpInt(v.value.toLong().inv())
                is PhpValue.PhpInt -> PhpValue.PhpInt(v.value.inv())
                else -> throw PhpTypeError("Cannot perform bitwise not on ${context.getDebugType(v)}")
            }
            DynamoOpcode.DYN_NOT -> !v.isTruthy()
            else -> throw UnsupportedOperationException("Unsupported unary opcode in KPHP runtime: $opcode")
        }
    }

    override fun dynamicConcat(left: Any?, right: Any?): Any? =
        context.concat(toPhpValue(left), toPhpValue(right)).asUtf8String()

    override fun isTruthy(value: Any?): Boolean = when (value) {
        null -> false
        is Boolean -> value
        is Long -> value != 0L
        is Int -> value != 0
        is Double -> value != 0.0
        is String -> value.isNotEmpty() && value != "0"
        is PhpValue -> value.isTruthy()
        else -> toPhpValue(value).isTruthy()
    }

    override fun typeOf(value: Any?): String = when {
        value == null -> "null"
        value is Boolean -> "bool"
        value is Int || value is Long || value is Short || value is Byte -> "int"
        value is Float || value is Double -> "float"
        value is String -> "string"
        value is PhpValue -> context.getDebugType(value)
        isCompiledPhpObject(value) -> value::class.simpleName ?: "object"
        else -> context.getDebugType(toPhpValue(value))
    }

    override fun instanceOf(value: Any?, target: Any?, typeName: String?): Boolean {
        if (value == null || value === PhpValue.PhpNull) return false
        val rawName = when {
            typeName != null -> typeName
            target is PhpValue.PhpObject -> target.classMeta.name
            target != null && target !is PhpValue && isCompiledPhpObject(target) -> target::class.simpleName ?: ""
            else -> KphpIntrinsicOp.rawString(target, context)
        }
        val resolved = resolveClassKeyword(rawName)
        val normTarget = PhpIdentifiers.normalizeRegistryName(resolved)
        if (value is PhpValue.PhpObject) {
            return context.isInstanceOf(value, resolved)
        }
        if (value is PhpThrowable) {
            return isThrowableInstanceOf(value.phpClassName, normTarget)
        }
        if (value !is PhpValue && isCompiledPhpObject(value)) {
            val actualClassName = value::class.simpleName ?: ""
            val actualNorm = PhpIdentifiers.normalizeRegistryName(actualClassName)
            val meta = resolveCompiledClassMeta(value)
            if (meta.registryName == normTarget || actualNorm == normTarget ||
                meta.isSubclassOf(normTarget) || meta.implementsInterface(normTarget)
            ) {
                return true
            }
            val mod = compiledModule?.declaration
            if (mod != null && isDeclaredHierarchyMatch(mod, meta.name, resolved)) {
                return true
            }
        }
        return context.isInstanceOf(toPhpValue(value), resolved)
    }

    private fun isDeclaredHierarchyMatch(
        mod: com.nexustools.jitdynamo.ir.DynamoModule,
        actualSimpleOrFqn: String,
        targetName: String
    ): Boolean {
        val targetSimple = targetName.substringAfterLast('.').substringAfterLast('\\')
        var cur = mod.classes.firstOrNull {
            it.name.equals(actualSimpleOrFqn, ignoreCase = true) ||
                it.qualifiedName.equals(actualSimpleOrFqn, ignoreCase = true)
        }
        val visited = HashSet<String>()
        while (cur != null && visited.add(cur.qualifiedName)) {
            if (cur.name.equals(targetSimple, ignoreCase = true) ||
                cur.qualifiedName.equals(targetName, ignoreCase = true)
            ) {
                return true
            }
            if (cur.interfaces.any { it.substringAfterLast('.').equals(targetSimple, ignoreCase = true) || it.equals(targetName, ignoreCase = true) }) {
                return true
            }
            val parent = cur.superClass ?: break
            cur = mod.classes.firstOrNull { it.qualifiedName == parent || it.name == parent.substringAfterLast('.') }
        }
        return false
    }

    override fun cast(value: Any?, targetType: DynamoType): Any? {
        val v = toPhpValue(value)
        return when (targetType) {
            DynamoType.Void -> Unit
            DynamoType.Bool -> v.toPhpBool()
            DynamoType.I32 -> v.toPhpInt().toInt()
            DynamoType.I64 -> v.toPhpInt()
            DynamoType.F64 -> v.toPhpFloat()
            DynamoType.Str -> v.toPhpString(context)
            is DynamoType.ArrayOf -> castToPhpArray(v)
            is DynamoType.Nullable -> if (v is PhpValue.PhpNull) null else cast(v, targetType.inner)
            else -> v
        }
    }

    override fun getProperty(target: Any?, name: String): Any? {
        if (target != null && target !is PhpValue) {
            val clean = name.removePrefix("$")
            var foundSlot = false
            if (target is DynamoShapeObject) {
                val slot = resolveShapeSlot(target, clean)
                if (slot >= 0) {
                    foundSlot = true
                    val raw = target.readDynamoSlot(slot)
                    if (raw != null) return toPhpValue(raw)
                }
            }
            val key = IdentityRef(target)
            dynamicHostProps[key]?.get(clean)?.let { return it }
            compiledObjectWrappers[key]?.readPropertyRaw(clean)?.let { return it }
            val meta = resolveCompiledClassMeta(target)
            if (!foundSlot) {
                meta.properties[clean]?.let { return it.defaultValue }
            }
            if (meta.hasMagicGet) {
                return context.getProperty(wrapCompiledObjectAsPhpObject(target), name)
            }
            return PhpValue.PhpNull
        }
        val phpTarget = toPhpValue(target)
        if (phpTarget is PhpValue.PhpEnumCase) {
            val clean = name.removePrefix("$")
            if (clean == "name") return PhpValue.PhpString.fromString(phpTarget.caseName)
            if (clean == "value" && phpTarget.backingValue != null) return phpTarget.backingValue!!
        }
        if (phpTarget is PhpValue.PhpObject) {
            val native = phpTarget.nativeData
            if (native is DynamoShapeObject && isCompiledPhpObject(native)) {
                val clean = name.removePrefix("$")
                val slot = resolveShapeSlot(native, clean)
                if (slot >= 0) {
                    val raw = native.readDynamoSlot(slot)
                    if (raw != null) return toPhpValue(raw)
                }
            }
        }
        return context.getProperty(phpTarget, name)
    }

    override fun setProperty(target: Any?, name: String, value: Any?) {
        val phpVal = toPhpValue(value)
        if (target != null && target !is PhpValue) {
            val clean = name.removePrefix("$")
            val key = IdentityRef(target)
            if (target is DynamoShapeObject) {
                val slot = resolveShapeSlot(target, clean)
                if (slot >= 0) {
                    target.writeDynamoSlot(slot, phpVal)
                    compiledObjectWrappers[key]?.writePropertyRaw(clean, phpVal)
                    return
                }
            }
            if (isCompiledPhpObject(target)) {
                val meta = resolveCompiledClassMeta(target)
                if (meta.hasMagicSet) {
                    context.setProperty(wrapCompiledObjectAsPhpObject(target), name, phpVal)
                    return
                }
                dynamicHostProps.getOrPut(key) { LinkedHashMap() }[clean] = phpVal
                compiledObjectWrappers[key]?.writePropertyRaw(clean, phpVal)
                return
            }
        }
        val phpTarget = toPhpValue(target)
        if (phpTarget is PhpValue.PhpObject) {
            val native = phpTarget.nativeData
            if (native != null && isCompiledPhpObject(native)) {
                val clean = name.removePrefix("$")
                val wroteSlot = if (native is DynamoShapeObject) {
                    val slot = resolveShapeSlot(native, clean)
                    if (slot >= 0) {
                        native.writeDynamoSlot(slot, phpVal)
                        true
                    } else {
                        false
                    }
                } else {
                    false
                }
                if (!wroteSlot) {
                    dynamicHostProps.getOrPut(IdentityRef(native)) { LinkedHashMap() }[clean] = phpVal
                }
            }
        }
        context.setProperty(phpTarget, name, phpVal)
    }

    override fun deleteProperty(target: Any?, name: String): Boolean {
        val clean = name.removePrefix("$")
        if (target != null && target !is PhpValue && isCompiledPhpObject(target)) {
            val key = IdentityRef(target)
            dynamicHostProps[key]?.remove(clean)
            compiledObjectWrappers[key]?.deletePropertyRaw(clean)
            return true
        }
        val obj = toPhpValue(target)
        context.unsetProperty(obj, name)
        return true
    }

    override fun getIndex(target: Any?, index: Any?): Any? {
        val container = toPhpValue(target)
        val key = toPhpValue(index)
        return when (container) {
            is PhpValue.PhpArray -> container.getByPhpKey(key) ?: PhpValue.PhpNull
            is PhpValue.PhpString -> {
                val idx = key.toPhpInt().toInt()
                if (idx < 0 || idx >= container.byteLength) PhpValue.PhpString.EMPTY
                else PhpValue.PhpString.fromBytes(byteArrayOf(container.getByte(idx).toByte()))
            }
            is PhpValue.PhpObject -> {
                if (container.classMeta.implementsInterface("ArrayAccess")) {
                    context.callMethod(container, "offsetGet", listOf(PhpLiteralCell(key)))
                } else {
                    throw PhpError("Cannot use object of type ${container.classMeta.name} as array")
                }
            }
            else -> PhpValue.PhpNull
        }
    }

    override fun setIndex(target: Any?, index: Any?, value: Any?) {
        val phpVal = toPhpValue(value)
        if (target is PhpReference) {
            val keyVal = if (index == null) null else toPhpValue(index)
            PhpArrayOffsetRef(context, target, keyVal).set(phpVal)
            return
        }
        val container = toPhpValue(target)
        when (container) {
            is PhpValue.PhpArray -> {
                if (index == null) {
                    container.append(phpVal)
                } else {
                    val normKey = PhpValue.PhpArray.normalizeKey(toPhpValue(index))
                        ?: throw PhpTypeError("Illegal offset type")
                    container[normKey] = phpVal
                }
            }
            is PhpValue.PhpObject -> {
                if (container.classMeta.implementsInterface("ArrayAccess")) {
                    val keyCell = PhpLiteralCell(if (index == null) PhpValue.PhpNull else toPhpValue(index))
                    context.callMethod(container, "offsetSet", listOf(keyCell, PhpLiteralCell(phpVal)))
                } else {
                    throw PhpError("Cannot use object of type ${container.classMeta.name} as array")
                }
            }
            else -> {
                context.triggerError("Cannot use a scalar value as an array", PhpError.E_WARNING)
            }
        }
    }

    override fun deleteIndex(target: Any?, index: Any?): Boolean {
        val key = toPhpValue(index)
        val container = toPhpValue(target)
        return when (container) {
            is PhpValue.PhpArray -> {
                val normKey = PhpValue.PhpArray.normalizeKey(key) ?: return false
                container.remove(normKey) != null
            }
            is PhpValue.PhpObject -> {
                if (container.classMeta.implementsInterface("ArrayAccess")) {
                    context.callMethod(container, "offsetUnset", listOf(PhpLiteralCell(key)))
                    true
                } else {
                    false
                }
            }
            else -> false
        }
    }

    override fun getStatic(ownerAndMember: String): Any? {
        val sep = ownerAndMember.indexOf("::")
        if (sep < 0) return context.getConstant(ownerAndMember) ?: PhpValue.PhpNull
        val rawClass = ownerAndMember.substring(0, sep)
        val member = ownerAndMember.substring(sep + 2)
        val resolvedClass = resolveClassKeyword(rawClass)
        if (member.startsWith("$")) {
            return context.getStaticProperty(resolvedClass, member.removePrefix("$"))
        }
        if (member.equals("class", ignoreCase = true)) {
            return PhpValue.PhpString.fromString(resolvedClass)
        }
        return context.getClassConstant(PhpValue.PhpString.fromString(resolvedClass), member)
    }

    override fun setStatic(ownerAndMember: String, value: Any?) {
        val sep = ownerAndMember.indexOf("::")
        if (sep < 0) return
        val rawClass = ownerAndMember.substring(0, sep)
        val member = ownerAndMember.substring(sep + 2).removePrefix("$")
        val resolvedClass = resolveClassKeyword(rawClass)
        context.setStaticProperty(resolvedClass, member, toPhpValue(value))
    }

    override fun callDirect(functionName: String, args: Array<Any?>): Any? {
        if (functionName == KphpIntrinsicOp.CODE_SYMBOL) {
            val opCode = KphpIntrinsicOp.rawInt(args.getOrNull(0)).toInt()
            val op = KphpIntrinsicOp.fromCode(opCode)
                ?: throw UnsupportedOperationException("Unknown KPHP compiler intrinsic code: $opCode")
            val opArgs = if (args.size <= 1) emptyArray<Any?>() else Array(args.size - 1) { idx -> args[idx + 1] }
            return invokeCompilerIntrinsicOp(op, opArgs)
        }
        KphpIntrinsicOp.fromSymbol(functionName)?.let { op ->
            return invokeCompilerIntrinsicOp(op, args)
        }
        val norm = PhpIdentifiers.normalizeRegistryName(functionName)
        val fnMeta = context.functions[norm] ?: context.engine.functions[norm]
        if (fnMeta != null) {
            val refs = ArrayList<PhpReference>(args.size)
            for (arg in args) refs.add(toPhpRef(arg))
            context.pushLightweightFrame(
                meta = fnMeta.frameMetadata,
                line = context.currentLine,
                args = args
            )
            return try {
                fnMeta.invoke(context, refs)
            } finally {
                context.popLightweightFrame()
            }
        }
        val compiledFn = compiledFnCache[functionName]
            ?: compiledModule?.let { mod ->
                (mod.getFunction(functionName) ?: mod.getFunction(norm))?.also { compiledFnCache[functionName] = it }
            }
        if (compiledFn != null) {
            return compiledFn.invoke(args, null)
        }
        throw PhpFatalError("Call to undefined function $functionName()")
    }

    override fun callMethod(receiver: Any?, methodName: String, args: Array<Any?>): Any? {
        if (receiver is PhpValue.PhpGenerator) {
            return invokeGeneratorMethod(receiver, methodName, args)
        }
        if (receiver != null && receiver !is PhpValue && isCompiledPhpObject(receiver)) {
            val module = compiledModule
            if (module != null) {
                val qn = receiver::class.qualifiedName
                val clsName = receiver::class.simpleName
                val cacheKey = "${qn ?: clsName.orEmpty()}#$methodName"
                val fn = compiledFnCache[cacheKey] ?: resolveCompiledClassMethod(module, qn, clsName, methodName)
                    ?.also { compiledFnCache[cacheKey] = it }
                if (fn != null) {
                    return fn.invoke(args, receiver)
                }
            }
        }
        if (receiver is PhpThrowable) {
            when (methodName.lowercase()) {
                "getmessage" -> return PhpValue.PhpString.fromString(receiver.getPhpMessage())
                "getcode" -> {
                    val overrideCode = when (receiver) {
                        is KphpPhpExceptionBase -> receiver.phpCodeOverride
                        is KphpRuntimeExceptionBase -> receiver.phpCodeOverride
                        is KphpLogicExceptionBase -> receiver.phpCodeOverride
                        is KphpPhpErrorBase -> receiver.phpCodeOverride
                        else -> null
                    }
                    return PhpValue.PhpInt(overrideCode?.let { KphpIntrinsicOp.rawInt(it) } ?: receiver.phpCode)
                }
                "getfile" -> return PhpValue.PhpString.fromString(receiver.phpFile)
                "getline" -> return PhpValue.PhpInt(receiver.phpLine.toLong())
                "__tostring" -> return PhpValue.PhpString.fromString("${receiver.phpClassName}: ${receiver.getPhpMessage()}")
            }
        }
        val recvVal = if (receiver is PhpValue) receiver else toPhpValue(receiver)
        val refs = ArrayList<PhpReference>(args.size)
        for (arg in args) refs.add(toPhpRef(arg))
        return context.callMethod(recvVal, methodName, refs)
    }

    override fun callDynamic(callee: Any?, receiver: Any?, args: Array<Any?>): Any? {
        if (callee is Function1<*, *>) {
            @Suppress("UNCHECKED_CAST")
            return (callee as (Array<Any?>) -> Any?).invoke(args)
        }
        if (receiver != null) {
            val methodName = toPhpValue(callee).toPhpString(context)
            return callMethod(receiver, methodName, args)
        }
        val refs = args.map { toPhpRef(it) }
        return context.callCallable(toPhpValue(callee), refs)
    }

    override fun construct(callee: Any?, args: Array<Any?>): Any? {
        val className = when (callee) {
            is PhpValue.PhpObject -> callee.classMeta.name
            else -> toPhpValue(callee).toPhpString(context)
        }
        return newInstance(className, args)
    }

    override fun newObject(className: String?): Any {
        if (className == null) {
            return PhpValue.PhpObject(context.resolveClass("stdClass"), context)
        }
        return context.createObject(resolveClassKeyword(className), emptyList())
    }

    override fun newArray(elements: Array<Any?>): Any {
        val arr = PhpValue.PhpArray(elements.size)
        for (elem in elements) {
            arr.append(toPhpValue(elem))
        }
        return arr
    }

    private fun resolveCompiledClassMethod(
        module: DynamoCompiledModule,
        qualifiedName: String?,
        simpleName: String?,
        methodName: String
    ): DynamoCompiledFunction? {
        val decl = module.declaration
        var curCls = decl.classes.firstOrNull { cls ->
            (qualifiedName != null && cls.qualifiedName == qualifiedName) ||
                (simpleName != null && cls.name == simpleName)
        }
        val visited = HashSet<String>()
        while (curCls != null && visited.add(curCls.qualifiedName)) {
            val mDecl = curCls.methods.firstOrNull { it.name.equals(methodName, ignoreCase = true) }
            if (mDecl != null) {
                module.getFunction(mDecl.function.id)?.let { return it }
            }
            val superName = curCls.superClass ?: break
            curCls = decl.classes.firstOrNull { it.qualifiedName == superName || it.name == superName.substringAfterLast('.') }
        }
        return null
    }

    private fun resolvePhpClassName(rawName: String): String {
        val direct = resolveClassKeyword(rawName)
        if (context.tryResolveClass(direct) != null) return direct
        val mod = compiledModule?.declaration
        val pkgPrefix = mod?.packageName?.takeIf { it.isNotEmpty() }?.let { "$it." }
        if (pkgPrefix != null && direct.startsWith(pkgPrefix)) {
            val rel = direct.removePrefix(pkgPrefix).replace('.', '\\')
            if (context.tryResolveClass(rel) != null) return rel
        }
        if (direct.startsWith("com.nexustools.kphp.generated.")) {
            val rel = direct.removePrefix("com.nexustools.kphp.generated.").replace('.', '\\')
            if (context.tryResolveClass(rel) != null) return rel
        }
        if (direct.contains('.')) {
            val tail = direct.substringAfterLast('.')
            if (context.tryResolveClass(tail) != null) return tail
        }
        return direct
    }

    override fun newInstance(className: String, args: Array<Any?>): Any {
        val resolved = resolvePhpClassName(className)
        val refs = args.map { toPhpRef(it) }
        return context.createObject(resolved, refs)
    }

    override fun createClosure(
        function: DynamoFunctionDecl,
        captures: Array<Any?>,
        executor: (Array<Any?>) -> Any?
    ): Any {
        val paramsMeta = function.params.mapIndexed { idx, p ->
            PhpParameterMeta(
                name = p.name,
                position = idx,
                byRef = p.isByRef,
                isVariadic = p.isVariadic
            )
        }
        val boundThis = context.currentScope()?.targetObject
        val boundScope = context.currentClass
            ?: function.frameDescriptor?.originalClassName?.takeIf { it.isNotEmpty() }?.let { context.tryResolveClass(it) }
        return PhpValue.PhpClosure(
            name = function.name,
            parameters = paramsMeta,
            boundThis = boundThis,
            boundScope = boundScope,
            invoker = { _, callRefs ->
                val callArgs = Array<Any?>(callRefs.size) { idx ->
                    val isByRef = paramsMeta.getOrNull(idx)?.byRef == true
                    if (isByRef) callRefs[idx] else callRefs[idx].get()
                }
                toPhpValue(executor(callArgs))
            }
        )
    }

    override fun allocCell(initialValue: Any?): Any {
        if (initialValue is PhpReference) return initialValue
        return PhpVariableCell(toPhpValue(initialValue))
    }

    override fun loadCell(cell: Any?): Any? = when (cell) {
        is PhpReference -> cell.get()
        null -> PhpValue.PhpNull
        else -> toPhpValue(cell)
    }

    override fun storeCell(cell: Any?, value: Any?) {
        val phpVal = toPhpValue(value)
        if (cell is PhpReference) {
            cell.set(phpVal)
        }
    }

    override fun loadEnv(name: String): Any? {
        if (name == "this") {
            return context.currentScope()?.targetObject ?: PhpValue.PhpNull
        }
        return context.getVar(name)
    }

    override fun storeEnv(name: String, value: Any?) {
        context.setVar(name, toPhpValue(value))
    }

    override fun defineEnv(name: String, value: Any?) {
        context.defineConstant(name, toPhpValue(value))
    }

    override fun wrapException(throwable: Throwable): Any? {
        if (throwable is PhpExitSignal) return throwable
        if (throwable is DynamoException) return throwable.payload
        val phpErr = throwable as? PhpThrowable ?: PhpThrowable.wrapHostThrowable(
            throwable,
            context.currentFile,
            context.currentLine,
            context.getPhpBacktrace()
        )
        return wrapPhpThrowableAsObject(phpErr)
    }

    override fun toThrowable(value: Any?): Throwable = when (value) {
        is Throwable -> value
        is PhpValue.PhpObject -> {
            if (!value.classMeta.implementsInterface("Throwable")) {
                PhpFatalError("Cannot throw objects that do not implement Throwable")
            } else {
                DynamoException(value)
            }
        }
        else -> PhpFatalError("Can only throw objects implementing Throwable")
    }

    override fun matchesExceptionType(exceptionValue: Any?, catchTypeFqn: String?): Boolean {
        if (exceptionValue is PhpExitSignal) return false
        if (catchTypeFqn == null || catchTypeFqn.isEmpty()) return true
        val spec = typeSpecPool.intern(catchTypeFqn)
        for (conjunction in spec.alternatives) {
            if (conjunction.size == 1 && conjunction[0].kind == KphpParsedTypeSpec.AtomKind.CLASS_OR_INTERFACE) {
                val atom = conjunction[0]
                if (instanceOf(exceptionValue, null, atom.rawClassName)) return true
            }
        }
        return false
    }

    override fun awaitValue(value: Any?): Any? = toPhpValue(value)

    // ---- Compiler Intrinsics ----

    private fun invokeCompilerIntrinsicOp(op: KphpIntrinsicOp, args: Array<Any?>): Any? = when (op) {
        KphpIntrinsicOp.CALL_INTRINSIC_OP -> {
            val innerCode = KphpIntrinsicOp.rawInt(args.getOrNull(0)).toInt()
            val innerOp = KphpIntrinsicOp.fromCode(innerCode)
                ?: throw UnsupportedOperationException("Unknown KPHP compiler intrinsic code: $innerCode")
            val rest = if (args.size <= 1) emptyArray<Any?>() else Array(args.size - 1) { i -> args[i + 1] }
            invokeCompilerIntrinsicOp(innerOp, rest)
        }
        KphpIntrinsicOp.ECHO -> {
            for (a in args) {
                when (a) {
                    is ByteArray -> context.echoPreencodedBytes(a)
                    is String -> context.echo(a)
                    else -> context.echo(toPhpValue(a))
                }
            }
            PhpValue.PhpNull
        }
        KphpIntrinsicOp.ECHO_BYTES -> {
            val raw = args.getOrNull(0)
            when (raw) {
                is ByteArray -> context.echoPreencodedBytes(raw, args.getOrNull(1) as? String)
                is String -> context.echo(raw)
                is PhpValue.PhpString -> context.echoPreencodedBytes(raw.rawBytesUnsafe())
                else -> context.echo(toPhpValue(raw))
            }
            PhpValue.PhpNull
        }
        KphpIntrinsicOp.PRINT -> {
            val a = args.getOrNull(0)
            when (a) {
                is String -> context.echo(a)
                is ByteArray -> context.echoPreencodedBytes(a)
                else -> context.echo(toPhpValue(a))
            }
            PhpValue.PhpInt(1L)
        }
        KphpIntrinsicOp.EXIT -> {
            val status = toPhpValue(args.getOrNull(0))
            if (status is PhpValue.PhpString && status.asUtf8String().toLongOrNull() == null) {
                context.echo(status.asUtf8String())
            }
            throw PhpExitSignal(status, context.currentFile, context.currentLine)
        }
        KphpIntrinsicOp.EVAL -> {
            val code = KphpIntrinsicOp.rawString(args.getOrNull(0), context)
            context.eval(code)
        }
        KphpIntrinsicOp.INCLUDE -> context.include(KphpIntrinsicOp.rawString(args.getOrNull(0), context))
        KphpIntrinsicOp.INCLUDE_ONCE -> context.includeOnce(KphpIntrinsicOp.rawString(args.getOrNull(0), context))
        KphpIntrinsicOp.REQUIRE -> context.require(KphpIntrinsicOp.rawString(args.getOrNull(0), context))
        KphpIntrinsicOp.REQUIRE_ONCE -> context.requireOnce(KphpIntrinsicOp.rawString(args.getOrNull(0), context))
        KphpIntrinsicOp.MARK_INCLUDED -> {
            val path = KphpIntrinsicOp.rawString(args.getOrNull(0), context)
            val key = path.replace('\\', '/').lowercase()
            val already = key in context.includedFiles
            if (!already) context.includedFiles.add(key)
            !already
        }
        KphpIntrinsicOp.ISSET_VAR -> {
            val varName = KphpIntrinsicOp.rawString(args.getOrNull(0), context)
            context.hasVar(varName)
        }
        KphpIntrinsicOp.ISSET_PROP -> {
            val target = args.getOrNull(0)
            val prop = KphpIntrinsicOp.rawString(args.getOrNull(1), context).removePrefix("$")
            if (target != null && target !is PhpValue && isCompiledPhpObject(target)) {
                var foundAndNonNull: Boolean? = null
                if (target is DynamoShapeObject) {
                    val slot = resolveShapeSlot(target, prop)
                    if (slot >= 0) {
                        val raw = target.readDynamoSlot(slot)
                        if (raw != null) foundAndNonNull = raw !== PhpValue.PhpNull
                    }
                }
                if (foundAndNonNull != null) {
                    foundAndNonNull
                } else {
                    val key = IdentityRef(target)
                    val dyn = dynamicHostProps[key]?.get(prop) ?: compiledObjectWrappers[key]?.readPropertyRaw(prop)
                    dyn != null && dyn !is PhpValue.PhpNull
                }
            } else {
                context.issetProperty(toPhpValue(target), prop)
            }
        }
        KphpIntrinsicOp.ISSET_IDX -> {
            val target = toPhpValue(args.getOrNull(0))
            val key = toPhpValue(args.getOrNull(1))
            when (target) {
                is PhpValue.PhpArray -> (target.getByPhpKey(key) ?: PhpValue.PhpNull) !is PhpValue.PhpNull
                is PhpValue.PhpString -> {
                    val idx = key.toPhpInt().toInt()
                    idx in 0 until target.byteLength
                }
                is PhpValue.PhpObject -> {
                    if (target.classMeta.implementsInterface("ArrayAccess")) {
                        context.callMethod(target, "offsetExists", listOf(PhpLiteralCell(key))).isTruthy()
                    } else false
                }
                else -> false
            }
        }
        KphpIntrinsicOp.ISSET_STATIC -> {
            val cls = resolveClassKeyword(KphpIntrinsicOp.rawString(args.getOrNull(0), context))
            val prop = KphpIntrinsicOp.rawString(args.getOrNull(1), context).removePrefix("$")
            val meta = context.tryResolveClass(cls)
            val cell = meta?.getStaticPropertyCell(prop)
            cell != null && cell.get() !is PhpValue.PhpNull
        }
        KphpIntrinsicOp.UNSET_VAR -> {
            context.unsetVar(KphpIntrinsicOp.rawString(args.getOrNull(0), context))
            PhpValue.PhpNull
        }
        KphpIntrinsicOp.CLONE -> context.cloneObject(toPhpValue(args.getOrNull(0)))
        KphpIntrinsicOp.CAST -> {
            val targetType = KphpIntrinsicOp.rawString(args.getOrNull(0), context).lowercase()
            val v = toPhpValue(args.getOrNull(1))
            when (targetType) {
                "int", "integer" -> PhpValue.PhpInt(v.toPhpInt())
                "bool", "boolean" -> PhpValue.PhpBool.of(v.isTruthy())
                "float", "double", "real" -> PhpValue.PhpFloat(v.toPhpFloat())
                "string" -> PhpValue.PhpString.fromString(v.toPhpString(context))
                "array" -> castToPhpArray(v)
                "object" -> castToPhpObject(v)
                "unset" -> PhpValue.PhpNull
                else -> v
            }
        }
        KphpIntrinsicOp.ARRAY_BUILD -> {
            val arr = PhpValue.PhpArray()
            var i = 0
            while (i + 2 < args.size) {
                val mode = KphpIntrinsicOp.rawInt(args[i]).toInt()
                val keyRaw = args[i + 1]
                val valRaw = args[i + 2]
                when (mode) {
                    0 -> arr.append(toPhpValue(valRaw))
                    1 -> {
                        val normKey = PhpValue.PhpArray.normalizeKey(toPhpValue(keyRaw))
                            ?: throw PhpTypeError("Illegal offset type")
                        arr[normKey] = toPhpValue(valRaw)
                    }
                    2 -> unpackIntoArray(arr, toPhpValue(valRaw))
                    3 -> arr.appendRef(toPhpRef(valRaw))
                    4 -> {
                        val normKey = PhpValue.PhpArray.normalizeKey(toPhpValue(keyRaw))
                            ?: throw PhpTypeError("Illegal offset type")
                        arr.setRef(normKey, toPhpRef(valRaw))
                    }
                }
                i += 3
            }
            arr
        }
        KphpIntrinsicOp.ARRAY_NEW -> PhpValue.PhpArray()
        KphpIntrinsicOp.ARRAY_APPEND -> {
            val target = args.getOrNull(0)
            val valPhp = toPhpValue(args.getOrNull(1))
            if (target is PhpReference) {
                PhpArrayOffsetRef(context, target, null).set(valPhp)
            } else if (target is PhpValue.PhpArray) {
                target.append(valPhp)
            }
            valPhp
        }
        KphpIntrinsicOp.ARRAY_ENSURE_KEY -> {
            val target = args.getOrNull(0)
            val key = args.getOrNull(1)?.let { toPhpValue(it) }
            if (target is PhpReference) {
                val cur = target.get()
                if (cur is PhpValue.PhpArray) {
                    if (key == null) cur.append(PhpValue.PhpArray())
                    else {
                        val nk = PhpValue.PhpArray.normalizeKey(key) ?: throw PhpTypeError("Illegal offset type")
                        val existing = cur[nk]
                        if (existing !is PhpValue.PhpArray) cur[nk] = PhpValue.PhpArray()
                        cur.getOrCreateRef(nk)
                    }
                } else {
                    val fresh = PhpValue.PhpArray()
                    target.set(fresh)
                    if (key == null) {
                        fresh.append(PhpValue.PhpArray())
                        fresh.getOrCreateRef(PhpValue.PhpArray.IntKey(0L))
                    } else {
                        val nk = PhpValue.PhpArray.normalizeKey(key) ?: throw PhpTypeError("Illegal offset type")
                        fresh[nk] = PhpValue.PhpArray()
                        fresh.getOrCreateRef(nk)
                    }
                }
            } else {
                PhpVariableCell(PhpValue.PhpArray())
            }
        }
        KphpIntrinsicOp.SHARE_VAL -> {
            val raw = args.getOrNull(0)
            if (raw is PhpValue.PhpArray) raw.share()
            else if (raw is PhpReference) {
                val inner = raw.get()
                if (inner is PhpValue.PhpArray) inner.share() else inner
            } else {
                raw
            }
        }
        KphpIntrinsicOp.ENSURE_ARRAY -> {
            val v = toPhpValue(args.getOrNull(0))
            when (v) {
                is PhpValue.PhpArray -> v
                PhpValue.PhpNull -> PhpValue.PhpArray()
                is PhpValue.PhpBool -> if (!v.value) PhpValue.PhpArray() else v
                is PhpValue.PhpString -> if (v.isEmpty()) PhpValue.PhpArray() else v
                else -> v
            }
        }
        KphpIntrinsicOp.STRICT_COERCE -> {
            val rawSpecOrParsed = args.getOrNull(0)
            val parsedSpec = rawSpecOrParsed as? KphpParsedTypeSpec
                ?: typeSpecPool.intern(KphpIntrinsicOp.rawString(rawSpecOrParsed, context))
            val paramName = KphpIntrinsicOp.rawString(args.getOrNull(1), context)
            val rawVal = toPhpValue(args.getOrNull(2))
            typeSpecPool.coerce(parsedSpec, rawVal, paramName, context, strictTypes)
        }
        KphpIntrinsicOp.GET_VAR_REF -> context.getVarRef(KphpIntrinsicOp.rawString(args.getOrNull(0), context))
        KphpIntrinsicOp.SET_VAR_REF -> {
            val varName = KphpIntrinsicOp.rawString(args.getOrNull(0), context)
            val ref = toPhpRef(args.getOrNull(1))
            context.setVarRef(varName, ref)
            ref.get()
        }
        KphpIntrinsicOp.PROP_REF -> {
            val rawTarget = args.getOrNull(0)
            val propName = KphpIntrinsicOp.rawString(args.getOrNull(1), context)
            val clean = propName.removePrefix("$")
            val containerRef = toPhpRef(rawTarget)
            val phpObj = containerRef.get() as? PhpValue.PhpObject
            val native = (rawTarget as? DynamoShapeObject) ?: (phpObj?.nativeData as? DynamoShapeObject)
            val slot = if (native != null && isCompiledPhpObject(native)) resolveShapeSlot(native, clean) else -1
            if (native != null && slot >= 0) {
                object : PhpReference() {
                    override fun get(): PhpValue = toPhpValue(this@KphpDynamoRuntimeHooks.getProperty(native, clean))
                    override fun set(value: PhpValue): PhpValue {
                        this@KphpDynamoRuntimeHooks.setProperty(native, clean, value)
                        return value
                    }
                    override fun unset() {
                        this@KphpDynamoRuntimeHooks.setProperty(native, clean, PhpValue.PhpNull)
                    }
                }
            } else {
                context.getPropertyRef(containerRef, propName)
            }
        }
        KphpIntrinsicOp.IDX_REF -> {
            val containerRef = toPhpRef(args.getOrNull(0))
            val keyVal = args.getOrNull(1)?.let { toPhpValue(it) }
            if (keyVal == null) {
                val cur = containerRef.get()
                if (cur is PhpValue.PhpArray) {
                    val key = PhpValue.PhpArray.IntKey(cur.nextIntKey)
                    cur.getOrCreateRef(key)
                } else {
                    PhpArrayOffsetRef(context, containerRef, null)
                }
            } else {
                val cur = containerRef.get()
                if (cur is PhpValue.PhpArray) {
                    val nk = PhpValue.PhpArray.normalizeKey(keyVal) ?: throw PhpTypeError("Illegal offset type")
                    cur.getOrCreateRef(nk)
                } else {
                    PhpArrayOffsetRef(context, containerRef, keyVal)
                }
            }
        }
        KphpIntrinsicOp.STATIC_PROP_REF -> {
            val clsName = resolveClassKeyword(KphpIntrinsicOp.rawString(args.getOrNull(0), context))
            val propName = KphpIntrinsicOp.rawString(args.getOrNull(1), context).removePrefix("$")
            val cls = context.resolveClass(clsName, clsName)
            cls.getStaticPropertyCell(propName)
                ?: throw PhpFatalError("Access to undeclared static property ${cls.name}::\$$propName")
        }
        KphpIntrinsicOp.ENSURE_CELL -> {
            val raw = args.getOrNull(0)
            if (raw is PhpReference) raw else PhpVariableCell(toPhpValue(raw))
        }
        KphpIntrinsicOp.BIND_GLOBAL -> context.bindGlobal(KphpIntrinsicOp.rawString(args.getOrNull(0), context))
        KphpIntrinsicOp.INIT_STATIC -> {
            val scopeKey = KphpIntrinsicOp.rawString(args.getOrNull(0), context)
            val varName = KphpIntrinsicOp.rawString(args.getOrNull(1), context)
            val defaultVal = toPhpValue(args.getOrNull(2))
            context.initStaticVar(scopeKey, varName, defaultVal)
        }
        KphpIntrinsicOp.GET_VAR_VAR -> context.getVar(KphpIntrinsicOp.rawString(args.getOrNull(0), context))
        KphpIntrinsicOp.SET_VAR_VAR -> context.setVar(
            KphpIntrinsicOp.rawString(args.getOrNull(0), context),
            toPhpValue(args.getOrNull(1))
        )
        KphpIntrinsicOp.ISSET_VAR_VAR -> context.hasVar(KphpIntrinsicOp.rawString(args.getOrNull(0), context))
        KphpIntrinsicOp.UNSET_VAR_VAR -> {
            context.unsetVar(KphpIntrinsicOp.rawString(args.getOrNull(0), context))
            PhpValue.PhpNull
        }
        KphpIntrinsicOp.ENTER_FRAME -> {
            val fnName = KphpIntrinsicOp.rawString(args.getOrNull(0), context)
            val callArgs = if (args.size > 1) args.drop(1).map { toPhpRef(it) } else emptyList()
            context.pushScope(functionName = fnName, args = callArgs)
            PhpValue.PhpNull
        }
        KphpIntrinsicOp.ENTER_LIGHTWEIGHT_FRAME -> {
            val fnName = KphpIntrinsicOp.rawString(args.getOrNull(0), context)
            val line = KphpIntrinsicOp.rawInt(args.getOrNull(1)).toInt()
            val meta = frameMetaCache.getOrPut(fnName) {
                PhpFrameMetadata(
                    canonicalId = fnName,
                    originalClassName = "",
                    originalFunctionName = fnName,
                    originalNamespace = "",
                    filePath = context.currentFile,
                    callKind = ""
                )
            }
            val callArgs = if (args.size > 2) Array(args.size - 2) { i -> args[i + 2] } else null
            context.pushLightweightFrame(meta = meta, line = line, args = callArgs)
            PhpValue.PhpNull
        }
        KphpIntrinsicOp.BIND_PARAM -> {
            val pName = KphpIntrinsicOp.rawString(args.getOrNull(0), context)
            val pRef = toPhpRef(args.getOrNull(1))
            val byRef = KphpIntrinsicOp.rawBool(args.getOrNull(2))
            context.bindArg(pName, pRef, byReference = byRef)
            PhpValue.PhpNull
        }
        KphpIntrinsicOp.EXIT_FRAME -> {
            context.popScope()
            PhpValue.PhpNull
        }
        KphpIntrinsicOp.EXIT_LIGHTWEIGHT_FRAME -> {
            context.popLightweightFrame()
            PhpValue.PhpNull
        }
        KphpIntrinsicOp.SCOPE_DEPTH -> {
            val packed = (context.scopeStack.size.toLong() shl 32) or (context.frameDepth.toLong() and 0xFFFFFFFFL)
            PhpValue.PhpInt(packed)
        }
        KphpIntrinsicOp.RESTORE_SCOPE_DEPTH -> {
            val packed = KphpIntrinsicOp.rawInt(args.getOrNull(0))
            val targetScopeDepth = (packed ushr 32).toInt().coerceAtLeast(0)
            val targetFrameDepth = (packed and 0xFFFFFFFFL).toInt().coerceAtLeast(0)
            while (context.scopeStack.size > targetScopeDepth) {
                context.popScope()
            }
            while (context.frameDepth > targetFrameDepth) {
                context.popLightweightFrame()
            }
            PhpValue.PhpNull
        }
        KphpIntrinsicOp.VARIADIC_PACK -> {
            val rawVal = toPhpValue(args.getOrNull(0))
            when (rawVal) {
                is PhpValue.PhpArray -> rawVal
                is PhpValue.PhpNull -> PhpValue.PhpArray()
                else -> PhpValue.PhpArray().apply { append(rawVal) }
            }
        }
        KphpIntrinsicOp.SILENT_GET_PROP -> {
            val phpTarget = toPhpValue(args.getOrNull(0))
            val prop = KphpIntrinsicOp.rawString(args.getOrNull(1), context)
            when (phpTarget) {
                is PhpValue.PhpEnumCase -> {
                    val clean = prop.removePrefix("$")
                    when {
                        clean == "name" -> PhpValue.PhpString.fromString(phpTarget.caseName)
                        clean == "value" && phpTarget.backingValue != null -> phpTarget.backingValue!!
                        else -> PhpValue.PhpNull
                    }
                }
                is PhpValue.PhpObject -> {
                    if (context.issetProperty(phpTarget, prop)) {
                        context.getProperty(phpTarget, prop)
                    } else {
                        PhpValue.PhpNull
                    }
                }
                else -> PhpValue.PhpNull
            }
        }
        KphpIntrinsicOp.SILENT_GET_IDX -> {
            val container = toPhpValue(args.getOrNull(0))
            val key = toPhpValue(args.getOrNull(1))
            when (container) {
                is PhpValue.PhpArray -> container.getByPhpKey(key) ?: PhpValue.PhpNull
                is PhpValue.PhpObject -> {
                    if (container.classMeta.implementsInterface("ArrayAccess") &&
                        context.callMethod(container, "offsetExists", listOf(PhpLiteralCell(key))).isTruthy()
                    ) {
                        context.callMethod(container, "offsetGet", listOf(PhpLiteralCell(key)))
                    } else {
                        PhpValue.PhpNull
                    }
                }
                else -> PhpValue.PhpNull
            }
        }
        KphpIntrinsicOp.SILENCE_ENTER -> {
            silenceSavedLevels.add(context.errorReportingLevel)
            context.errorReportingLevel = 0
            PhpValue.PhpNull
        }
        KphpIntrinsicOp.SILENCE_EXIT -> {
            if (silenceSavedLevels.isNotEmpty()) {
                context.errorReportingLevel = silenceSavedLevels.removeAt(silenceSavedLevels.lastIndex)
            }
            PhpValue.PhpNull
        }
        KphpIntrinsicOp.BACKTICK -> {
            val cmd = toPhpValue(args.getOrNull(0))
            context.callFunction("shell_exec", listOf(PhpLiteralCell(cmd)))
        }
        KphpIntrinsicOp.MATCH_ERROR -> {
            val subj = toPhpValue(args.getOrNull(0))
            val errMeta = context.tryResolveClass("Error")
            val msg = "Unhandled match case ${subj.toPhpString(context)}"
            if (errMeta != null) {
                val obj = errMeta.instantiate(context, listOf(PhpLiteralCell(PhpValue.PhpString.fromString(msg))))
                throw DynamoException(obj)
            }
            throw PhpFatalError(msg)
        }
        KphpIntrinsicOp.DEFINE_CONST -> {
            val constName = KphpIntrinsicOp.rawString(args.getOrNull(0), context)
            val constVal = toPhpValue(args.getOrNull(1))
            context.defineConstant(constName, constVal)
            PhpValue.PhpNull
        }
        KphpIntrinsicOp.CONST_FETCH -> {
            val rawName = KphpIntrinsicOp.rawString(args.getOrNull(0), context)
            val fallbackName = KphpIntrinsicOp.rawString(args.getOrNull(1), context)
            val found = context.getConstant(rawName)
                ?: (if (fallbackName.isNotEmpty()) context.getConstant(fallbackName) else null)
            found ?: throw PhpError("Undefined constant \"$rawName\"", phpFile = context.currentFile, phpLine = context.currentLine)
        }
        KphpIntrinsicOp.CLASS_CONST_FETCH -> {
            val target = args.getOrNull(0)
            val constName = KphpIntrinsicOp.rawString(args.getOrNull(1), context)
            if (constName.equals("class", ignoreCase = true)) {
                val clsName = when {
                    target is PhpValue.PhpObject -> target.classMeta.name
                    target != null && target !is PhpValue && isCompiledPhpObject(target) -> target::class.simpleName ?: ""
                    else -> resolveClassKeyword(KphpIntrinsicOp.rawString(target, context))
                }
                PhpValue.PhpString.fromString(clsName)
            } else {
                val resolvedTarget = if (target is String || target is PhpValue.PhpString) {
                    PhpValue.PhpString.fromString(resolveClassKeyword(KphpIntrinsicOp.rawString(target, context)))
                } else {
                    toPhpValue(target)
                }
                context.getClassConstant(resolvedTarget, constName)
            }
        }
        KphpIntrinsicOp.STATIC_CALL -> {
            val clsName = resolveClassKeyword(KphpIntrinsicOp.rawString(args.getOrNull(0), context))
            val methodName = KphpIntrinsicOp.rawString(args.getOrNull(1), context)
            val callArgs = if (args.size > 2) args.drop(2).map { toPhpRef(it) } else emptyList()
            context.callStaticMethod(clsName, methodName, callArgs)
        }
        KphpIntrinsicOp.NULLSAFE_PROP -> {
            val target = args.getOrNull(0)
            if (target == null || target === PhpValue.PhpNull) PhpValue.PhpNull
            else getProperty(target, KphpIntrinsicOp.rawString(args.getOrNull(1), context))
        }
        KphpIntrinsicOp.NULLSAFE_CALL -> {
            val target = args.getOrNull(0)
            if (target == null || target === PhpValue.PhpNull) PhpValue.PhpNull
            else {
                val methodName = KphpIntrinsicOp.rawString(args.getOrNull(1), context)
                val callArgs = if (args.size > 2) Array(args.size - 2) { i -> args[i + 2] } else emptyArray()
                callMethod(target, methodName, callArgs)
            }
        }
        KphpIntrinsicOp.CALL_NAMED -> invokeNamedOrUnpackedCall(args)
        KphpIntrinsicOp.FIRST_CLASS_CALLABLE -> {
            val kind = KphpIntrinsicOp.rawInt(args.getOrNull(0)).toInt()
            val a = args.getOrNull(1)
            val b = args.getOrNull(2)
            PhpValue.PhpClosure(name = "first_class_callable") { _, callRefs ->
                when (kind) {
                    0 -> context.callFunction(KphpIntrinsicOp.rawString(a, context), callRefs)
                    1 -> context.callMethod(toPhpValue(a), KphpIntrinsicOp.rawString(b, context), callRefs)
                    2 -> context.callStaticMethod(
                        resolveClassKeyword(KphpIntrinsicOp.rawString(a, context)),
                        KphpIntrinsicOp.rawString(b, context),
                        callRefs
                    )
                    else -> context.callCallable(toPhpValue(a), callRefs)
                }
            }
        }
        KphpIntrinsicOp.PIPE_CALL -> {
            val leftVal = toPhpValue(args.getOrNull(0))
            val rightVal = toPhpValue(args.getOrNull(1))
            context.callCallable(rightVal, listOf(PhpLiteralCell(leftVal)))
        }
        KphpIntrinsicOp.FOREACH_ENTRIES -> wrapForeachEntries(collectForeachEntries(toPhpValue(args.getOrNull(0)), byRef = KphpIntrinsicOp.rawBool(args.getOrNull(1))))
        KphpIntrinsicOp.FOREACH_SIZE -> unwrapForeachEntries(args.getOrNull(0))?.size?.toLong() ?: 0L
        KphpIntrinsicOp.FOREACH_KEY -> {
            val list = unwrapForeachEntries(args.getOrNull(0)) ?: return PhpValue.PhpNull
            val idx = KphpIntrinsicOp.rawInt(args.getOrNull(1)).toInt()
            list.getOrNull(idx)?.first ?: PhpValue.PhpNull
        }
        KphpIntrinsicOp.FOREACH_VAL -> {
            val list = unwrapForeachEntries(args.getOrNull(0)) ?: return PhpValue.PhpNull
            val idx = KphpIntrinsicOp.rawInt(args.getOrNull(1)).toInt()
            list.getOrNull(idx)?.second ?: PhpValue.PhpNull
        }
        KphpIntrinsicOp.MAKE_GENERATOR -> {
            val stepFnName = KphpIntrinsicOp.rawString(args.getOrNull(0), context)
            val stateArr = args.getOrNull(1) as? PhpValue.PhpArray ?: PhpValue.PhpArray()
            createCompiledGenerator(stepFnName, stateArr)
        }
        KphpIntrinsicOp.GEN_YIELD -> {
            val genId = KphpIntrinsicOp.rawInt(args.getOrNull(0)).toInt()
            val keyRaw = args.getOrNull(1)
            val valPhp = toPhpValue(args.getOrNull(2))
            val state = generatorStepHolders[genId]
            if (state != null) {
                state.yieldedKey = if (keyRaw == null || keyRaw is PhpValue.PhpNull) null else toPhpValue(keyRaw)
                state.yieldedValue = valPhp
                state.hasYielded = true
            }
            PhpValue.PhpNull
        }
        KphpIntrinsicOp.GEN_DONE -> {
            val genId = KphpIntrinsicOp.rawInt(args.getOrNull(0)).toInt()
            val retVal = toPhpValue(args.getOrNull(1))
            val state = generatorStepHolders[genId]
            if (state != null) {
                state.isDone = true
                state.hasYielded = false
                state.returnValue = retVal
            }
            retVal
        }
        KphpIntrinsicOp.GEN_YIELD_FROM_ENTRIES -> {
            val rawIterable = toPhpValue(args.getOrNull(0))
            @Suppress("UNCHECKED_CAST")
            val pairs = collectForeachEntries(rawIterable, byRef = false) as List<Pair<PhpValue, Any?>>
            val out = PhpValue.PhpArray(pairs.size)
            for ((k, v) in pairs) {
                val entry = PhpValue.PhpArray(2)
                entry[0L] = k
                entry[1L] = toPhpValue(v)
                out.append(entry)
            }
            out
        }
        KphpIntrinsicOp.REGISTER_FN -> registerLegacyFnDescriptor(args)
        KphpIntrinsicOp.REGISTER_FN_DESC -> registerStructuredMetaDesc(args.getOrNull(0))
        KphpIntrinsicOp.REGISTER_INTERFACE -> registerInterfaceFromDescriptor(args)
        KphpIntrinsicOp.REGISTER_TRAIT -> registerTraitFromDescriptor(args)
        KphpIntrinsicOp.REGISTER_CLASS -> registerClassFromDescriptor(args)
        KphpIntrinsicOp.REGISTER_ENUM -> registerEnumFromDescriptor(args)
        KphpIntrinsicOp.REGISTER_META_DESC -> registerStructuredMetaDesc(args.getOrNull(0))
        KphpIntrinsicOp.NEW_INSTANCE -> {
            val clsName = KphpIntrinsicOp.rawString(args.getOrNull(0), context)
            val ctorArgs = if (args.size > 1) Array(args.size - 1) { i -> args[i + 1] } else emptyArray()
            newInstance(clsName, ctorArgs)
        }
        KphpIntrinsicOp.NEW_ANON_CLASS -> {
            val clsName = KphpIntrinsicOp.rawString(args.getOrNull(0), context)
            val ctorArgs = if (args.size > 1) args.drop(1).map { toPhpRef(it) } else emptyList()
            context.createObject(clsName, ctorArgs)
        }
        KphpIntrinsicOp.DECLARE_STRICT -> {
            strictTypes = KphpIntrinsicOp.rawBool(args.getOrNull(0))
            PhpValue.PhpNull
        }
        KphpIntrinsicOp.CURRENT_THIS -> context.currentScope()?.targetObject ?: PhpValue.PhpNull
        KphpIntrinsicOp.RESOLVE_FILE -> {
            val raw = KphpIntrinsicOp.rawString(args.getOrNull(0), context)
            PhpValue.PhpString.fromString(context.resolveFilePath(raw))
        }
        KphpIntrinsicOp.FORMAT_EVAL -> {
            val tpl = args.getOrNull(0) as? KphpCompiledTemplateObject
                ?: throw PhpFatalError("Expected compiled format template")
            val fmtArgs = if (args.size > 1) args.drop(1).map { toPhpValue(it) } else emptyList()
            PhpValue.PhpString.fromString(KphpFormatTemplateParser.evalSprintf(tpl, fmtArgs, context))
        }
        KphpIntrinsicOp.FORMAT_PRINTF -> {
            val tpl = args.getOrNull(0) as? KphpCompiledTemplateObject
                ?: throw PhpFatalError("Expected compiled format template")
            val fmtArgs = if (args.size > 1) args.drop(1).map { toPhpValue(it) } else emptyList()
            val formatted = KphpFormatTemplateParser.evalSprintf(tpl, fmtArgs, context)
            context.echo(formatted)
            PhpValue.PhpInt(formatted.encodeToByteArray().size.toLong())
        }
        KphpIntrinsicOp.FORMAT_DATE -> {
            val tpl = args.getOrNull(0) as? KphpCompiledTemplateObject
                ?: throw PhpFatalError("Expected compiled date template")
            val isGmt = KphpIntrinsicOp.rawBool(args.getOrNull(1))
            val tsArg = args.getOrNull(2)?.let { if (it === PhpValue.PhpNull) null else KphpIntrinsicOp.rawInt(it) }
            PhpValue.PhpString.fromString(KphpFormatTemplateParser.evalDate(tpl, tsArg, isGmt, context))
        }
        KphpIntrinsicOp.FORMAT_PACK -> {
            val tpl = args.getOrNull(0) as? KphpCompiledTemplateObject
                ?: throw PhpFatalError("Expected compiled pack template")
            val packArgs = if (args.size > 1) args.drop(1).map { toPhpValue(it) } else emptyList()
            PhpValue.PhpString.fromPreencodedBytes(KphpFormatTemplateParser.evalPack(tpl, packArgs, context))
        }
        KphpIntrinsicOp.HASH_SET_CONTAINS -> {
            val setObj = args.getOrNull(0) as? KphpPrecompiledHashSet ?: return PhpValue.PhpBool.FALSE
            val needle = toPhpValue(args.getOrNull(1))
            val hit = if (setObj.isKeySet) setObj.containsArrayKey(needle) else setObj.containsStrictValue(needle)
            PhpValue.PhpBool.of(hit)
        }
        KphpIntrinsicOp.JAR_DECODE_BYTES -> {
            val encoded = KphpIntrinsicOp.rawString(args.getOrNull(0), context)
            KphpStandaloneArtifactCodec.decodeBytesLatin1(encoded)
        }
        KphpIntrinsicOp.JAR_ARTIFACT -> {
            val encoded = KphpIntrinsicOp.rawString(args.getOrNull(0), context)
            val descriptor = KphpStandaloneArtifactCodec.decodeArtifact(encoded)
            resolvePrecompiledArtifact(descriptor)
        }
        KphpIntrinsicOp.JAR_FORMAT_TEMPLATE -> {
            val encoded = KphpIntrinsicOp.rawString(args.getOrNull(0), context)
            val descriptor = KphpStandaloneArtifactCodec.decodeFormatTemplate(encoded)
            resolveFormatTemplate(descriptor)
        }
        KphpIntrinsicOp.JAR_REGEX -> {
            val encoded = KphpIntrinsicOp.rawString(args.getOrNull(0), context)
            val descriptor = KphpStandaloneArtifactCodec.decodeRegex(encoded)
            resolvePrecompiledRegex(descriptor)
        }
    }

    private fun registerLegacyFnDescriptor(args: Array<Any?>): Any? {
        val phpName = KphpIntrinsicOp.rawString(args.getOrNull(0), context)
        val compiledFnId = KphpIntrinsicOp.rawString(args.getOrNull(1), context)
        val byRefFlags = KphpIntrinsicOp.rawString(args.getOrNull(2), context)
        val paramNamesCsv = args.getOrNull(3)?.let { if (it === PhpValue.PhpNull) "" else KphpIntrinsicOp.rawString(it, context) } ?: ""
        val variadicFlags = args.getOrNull(4)?.let { if (it === PhpValue.PhpNull) "" else KphpIntrinsicOp.rawString(it, context) } ?: ""
        val byRefList = if (byRefFlags.isEmpty()) emptyList() else byRefFlags.split(',')
        val nameList = if (paramNamesCsv.isEmpty()) emptyList() else paramNamesCsv.split(',')
        val variadicList = if (variadicFlags.isEmpty()) emptyList() else variadicFlags.split(',')
        val paramCount = maxOf(byRefList.size, nameList.size, variadicList.size)
        val params = (0 until paramCount).map { idx ->
            val pName = nameList.getOrNull(idx)?.takeIf { it.isNotEmpty() } ?: "p$idx"
            PhpParameterMeta(
                name = pName,
                position = idx,
                byRef = byRefList.getOrNull(idx) == "1",
                isVariadic = variadicList.getOrNull(idx) == "1"
            )
        }
        val norm = PhpIdentifiers.normalizeRegistryName(phpName)
        context.functions[norm] = buildCachedPhpFunction(phpName, compiledFnId, params)
        return PhpValue.PhpNull
    }

    private fun invokeNamedOrUnpackedCall(args: Array<Any?>): Any? {
        val kind = toPhpValue(args.getOrNull(0)).toPhpInt().toInt()
        val targetA = args.getOrNull(1)
        val targetB = args.getOrNull(2)
        val expandedRefs = ArrayList<PhpReference>()
        val namedMap = LinkedHashMap<String, PhpReference>()
        var i = 3
        while (i + 2 < args.size) {
            val argName = (args[i] as? String)?.takeIf { it.isNotEmpty() }
            val isUnpack = toPhpValue(args[i + 1]).isTruthy()
            val valRaw = args[i + 2]
            if (isUnpack) {
                val arr = toPhpValue(valRaw)
                if (arr is PhpValue.PhpArray) {
                    for ((k, v) in arr.entriesList()) {
                        when (k) {
                            is PhpValue.PhpArray.IntKey -> expandedRefs.add(arr.getOrCreateRef(k))
                            is PhpValue.PhpArray.StrKey -> namedMap[k.value] = PhpLiteralCell(v)
                        }
                    }
                }
            } else if (argName != null) {
                namedMap[argName] = toPhpRef(valRaw)
            } else {
                expandedRefs.add(toPhpRef(valRaw))
            }
            i += 3
        }

        val orderedRefs: List<PhpReference> = if (namedMap.isEmpty()) {
            expandedRefs
        } else {
            val paramNames = resolveTargetParamNames(kind, targetA, targetB)
            if (paramNames.isEmpty()) {
                expandedRefs + namedMap.values
            } else {
                val highestNamedIdx = namedMap.keys.maxOfOrNull { paramNames.indexOf(it) } ?: -1
                val baseSize = maxOf(expandedRefs.size, highestNamedIdx + 1)
                val out = ArrayList<PhpReference>(maxOf(baseSize, expandedRefs.size + namedMap.size))
                out.addAll(expandedRefs)
                for (pIdx in out.size until baseSize) {
                    out.add(PhpLiteralCell(PhpValue.PhpNull))
                }
                for ((n, ref) in namedMap) {
                    val idx = paramNames.indexOf(n)
                    if (idx >= 0) {
                        out[idx] = ref
                    } else {
                        out.add(ref)
                    }
                }
                out
            }
        }

        return when (kind) {
            0 -> context.callFunction(toPhpValue(targetA).toPhpString(context), orderedRefs)
            1 -> context.callMethod(toPhpValue(targetA), toPhpValue(targetB).toPhpString(context), orderedRefs)
            2 -> context.callStaticMethod(
                resolveClassKeyword(toPhpValue(targetA).toPhpString(context)),
                toPhpValue(targetB).toPhpString(context),
                orderedRefs
            )
            3 -> context.createObject(resolveClassKeyword(toPhpValue(targetA).toPhpString(context)), orderedRefs)
            else -> context.callCallable(toPhpValue(targetA), orderedRefs)
        }
    }

    private fun resolveCompiledFnCached(fnId: String): DynamoCompiledFunction? {
        compiledFnCache[fnId]?.let { return it }
        val mod = compiledModule ?: return null
        val resolved = mod.getFunction(fnId) ?: return null
        compiledFnCache[fnId] = resolved
        return resolved
    }

    private fun buildCachedPhpFunction(
        phpName: String,
        compiledFnId: String,
        params: List<PhpParameterMeta>,
        declFile: String = "",
        declLine: Int = 0
    ): PhpFunction {
        val variadicIdx = params.indexOfFirst { it.isVariadic }
        val hasAnyByRef = params.any { it.byRef }
        var cachedGen = -1L
        var cachedFn: DynamoCompiledFunction? = null
        val meta = PhpFunction(
            name = phpName,
            parameters = params
        ) { _, callRefs ->
            val gen = compiledModuleGeneration
            val fn = if (cachedFn != null && cachedGen == gen) {
                cachedFn
            } else {
                resolveCompiledFnCached(compiledFnId)?.also {
                    cachedFn = it
                    cachedGen = gen
                }
            } ?: throw PhpFatalError("Compiled function '$compiledFnId' missing for $phpName()")
            val rawArgs = packCallArgsFast(callRefs, params, variadicIdx, hasAnyByRef, prependReceiver = false, receiver = null)
            toPhpValue(fn.invoke(rawArgs, null))
        }
        return meta
    }

    private fun buildCachedPhpMethod(
        ownerName: String,
        mName: String,
        compiledFnId: String,
        vis: PhpVisibility,
        isStatic: Boolean,
        isAbstract: Boolean,
        isFinal: Boolean,
        params: List<PhpParameterMeta>,
        declFile: String = "",
        declLine: Int = 0
    ): PhpMethodMeta {
        val variadicIdx = params.indexOfFirst { it.isVariadic }
        val hasAnyByRef = params.any { it.byRef }
        var cachedGen = -1L
        var cachedFn: DynamoCompiledFunction? = null
        val invoker: ((PhpContext, PhpValue.PhpObject?, List<PhpReference>) -> PhpValue)? = if (isAbstract) {
            null
        } else {
            { _, receiver, callRefs ->
                val gen = compiledModuleGeneration
                val fn = if (cachedFn != null && cachedGen == gen) {
                    cachedFn
                } else {
                    resolveCompiledFnCached(compiledFnId)?.also {
                        cachedFn = it
                        cachedGen = gen
                    }
                } ?: throw PhpFatalError("Missing compiled method '$compiledFnId' on $ownerName::$mName()")
                val finalArgs = packCallArgsFast(
                    callRefs = callRefs,
                    params = params,
                    variadicIdx = variadicIdx,
                    hasAnyByRef = hasAnyByRef,
                    prependReceiver = !isStatic,
                    receiver = receiver
                )
                toPhpValue(fn.invoke(finalArgs, null))
            }
        }
        return PhpMethodMeta(
            name = mName,
            visibility = vis,
            isStatic = isStatic,
            isAbstract = isAbstract,
            isFinal = isFinal,
            parameters = params,
            declaringClassName = ownerName,
            invoker = invoker
        )
    }

    private fun packCallArgsFast(
        callRefs: List<PhpReference>,
        params: List<PhpParameterMeta>,
        variadicIdx: Int,
        hasAnyByRef: Boolean,
        prependReceiver: Boolean,
        receiver: Any?
    ): Array<Any?> {
        val offset = if (prependReceiver) 1 else 0
        if (variadicIdx < 0) {
            val out = arrayOfNulls<Any?>(offset + callRefs.size)
            if (prependReceiver) out[0] = receiver
            if (!hasAnyByRef) {
                for (i in callRefs.indices) out[offset + i] = callRefs[i].get()
            } else {
                for (i in callRefs.indices) {
                    val isByRef = i < params.size && params[i].byRef
                    out[offset + i] = if (isByRef) callRefs[i] else callRefs[i].get()
                }
            }
            return out
        }
        val fixedCount = variadicIdx
        val isVarByRef = params[variadicIdx].byRef
        val packed = PhpValue.PhpArray((callRefs.size - fixedCount).coerceAtLeast(0))
        for (i in fixedCount until callRefs.size) {
            if (isVarByRef) packed.appendRef(callRefs[i]) else packed.append(callRefs[i].get())
        }
        val out = arrayOfNulls<Any?>(offset + fixedCount + 1)
        if (prependReceiver) out[0] = receiver
        for (idx in 0 until fixedCount) {
            out[offset + idx] = if (idx < callRefs.size) {
                if (params[idx].byRef) callRefs[idx] else callRefs[idx].get()
            } else {
                PhpValue.PhpNull
            }
        }
        out[offset + fixedCount] = packed
        return out
    }

    private fun registerStructuredMetaDesc(raw: Any?): Any? {
        val desc = raw as? KphpStructuredClassDesc
            ?: throw PhpFatalError("Expected precompiled structured metadata descriptor, got $raw")
        if (!applyStructuredMetaDesc(desc)) {
            if (!applyStructuredMetaDesc(desc)) {
                pendingMetaRefreshers.add { applyStructuredMetaDesc(desc) }
            }
        }
        flushPendingMetaRefreshers()
        return PhpValue.PhpNull
    }

    private fun flushPendingMetaRefreshers() {
        if (pendingMetaRefreshers.isEmpty()) return
        var progressed = true
        while (progressed && pendingMetaRefreshers.isNotEmpty()) {
            progressed = false
            val it = pendingMetaRefreshers.iterator()
            while (it.hasNext()) {
                if (it.next().invoke()) {
                    it.remove()
                    progressed = true
                }
            }
        }
    }

    private fun evalDescDefault(literal: Any?, initFnId: String?, ownerName: String? = null): Pair<PhpValue, Boolean> {
        if (initFnId == null) return materializeDescValue(literal) to true
        val fn = resolveCompiledFnCached(initFnId) ?: return PhpValue.PhpNull to false
        val ownerMeta = ownerName?.let { context.tryResolveClass(it) }
        return try {
            if (ownerMeta != null) {
                context.pushScope(functionName = initFnId, currentClass = ownerMeta, calledClass = ownerMeta)
            }
            try {
                toPhpValue(fn.invoke(emptyArray(), null)) to true
            } finally {
                if (ownerMeta != null) context.popScope()
            }
        } catch (t: Throwable) {
            if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
            PhpValue.PhpNull to false
        }
    }

    private fun applyStructuredMetaDesc(desc: KphpStructuredClassDesc): Boolean {
        var allResolved = true
        when (desc) {
            is KphpStructuredClassDesc.FunctionMetaDesc -> {
                val params = desc.params.map { p ->
                    val (defVal, ok) = evalDescDefault(p.defaultLiteral, p.defaultInitFnId)
                    if (!ok) allResolved = false
                    p.toPhpParameterMeta(defVal)
                }
                context.functions[desc.registryName] = buildCachedPhpFunction(
                    phpName = desc.phpName,
                    compiledFnId = desc.compiledFnId,
                    params = params,
                    declFile = desc.declFile,
                    declLine = desc.declLine
                )
            }
            is KphpStructuredClassDesc.InterfaceMetaDesc -> {
                val extendsList = desc.parentInterfaces.mapNotNull {
                    context.interfaces[PhpIdentifiers.normalizeRegistryName(it)]
                }
                val (constants, ok) = buildDescConstants(desc.name, desc.constants)
                if (!ok) allResolved = false
                val meta = PhpInterfaceMeta(
                    name = desc.name,
                    parentInterfaces = extendsList,
                    constants = constants
                )
                context.interfaces[meta.registryName] = meta
            }
            is KphpStructuredClassDesc.TraitMetaDesc -> {
                val usedTraits = desc.usedTraits.mapNotNull {
                    context.traits[PhpIdentifiers.normalizeRegistryName(it)]
                }
                val (props, propsOk) = buildDescProperties(desc.name, desc.properties)
                val (methods, methodsOk) = buildDescMethods(desc.name, desc.methods)
                val (consts, constsOk) = buildDescConstants(desc.name, desc.constants)
                if (!propsOk || !methodsOk || !constsOk) allResolved = false
                val adaptations = buildDescAdaptations(desc.adaptations)
                val meta = PhpTraitMeta(
                    name = desc.name,
                    usedTraits = usedTraits,
                    adaptations = adaptations,
                    constants = consts,
                    properties = props,
                    methods = methods
                )
                context.traits[meta.registryName] = meta
            }
            is KphpStructuredClassDesc.ClassMetaDesc -> {
                val parentMeta = desc.parentName?.let { context.tryResolveClass(it) }
                val implList = desc.interfaces.mapNotNull {
                    context.interfaces[PhpIdentifiers.normalizeRegistryName(it)]
                }
                val traitsList = desc.traits.mapNotNull {
                    context.traits[PhpIdentifiers.normalizeRegistryName(it)]
                }
                val (consts, constsOk) = buildDescConstants(desc.name, desc.constants)
                val (props, propsOk) = buildDescProperties(desc.name, desc.properties)
                val (methods, methodsOk) = buildDescMethods(desc.name, desc.methods)
                if (!constsOk || !propsOk || !methodsOk) allResolved = false
                val adaptations = buildDescAdaptations(desc.adaptations)
                val attrs = desc.attributes.map { buildDescAttribute(it) }
                val meta = PhpClassMeta(
                    name = desc.name,
                    parentClass = parentMeta,
                    interfaces = implList,
                    traits = traitsList,
                    traitAdaptations = adaptations,
                    ownConstants = consts,
                    ownProperties = props,
                    ownMethods = methods,
                    attributes = attrs,
                    isAbstract = desc.isAbstract,
                    isFinal = desc.isFinal,
                    isReadOnly = desc.isReadOnly
                )
                context.classes[meta.registryName] = meta
            }
            is KphpStructuredClassDesc.EnumMetaDesc -> {
                val implList = desc.interfaces.mapNotNull {
                    context.interfaces[PhpIdentifiers.normalizeRegistryName(it)]
                }
                val traitsList = desc.traits.mapNotNull {
                    context.traits[PhpIdentifiers.normalizeRegistryName(it)]
                }
                val (consts, constsOk) = buildDescConstants(desc.name, desc.constants)
                val (methods, methodsOk) = buildDescMethods(desc.name, desc.methods)
                if (!constsOk || !methodsOk) allResolved = false
                val adaptations = buildDescAdaptations(desc.adaptations)
                val attrs = desc.attributes.map { buildDescAttribute(it) }
                val meta = PhpEnumMeta(
                    name = desc.name,
                    backingType = desc.backingType,
                    interfaces = implList,
                    traits = traitsList,
                    traitAdaptations = adaptations,
                    constants = consts,
                    methods = methods,
                    attributes = attrs
                )
                for (c in desc.cases) {
                    val bv = c.backingLiteral?.let { materializeDescValue(it) }
                    meta.addCase(c.name, bv)
                }
                context.enums[meta.registryName] = meta
            }
        }
        return allResolved
    }

    private fun materializeDescValue(raw: Any?): PhpValue = when (raw) {
        null -> PhpValue.PhpNull
        is KphpArtifactKinds.ConstArrayPayload -> PhpValue.PhpArray.fromTemplate(KphpArtifactKinds.buildTemplatePhpArray(raw))
        else -> toPhpValue(raw)
    }

    private fun buildDescProperties(
        ownerName: String,
        descs: List<KphpStructuredClassDesc.PropertyDesc>
    ): Pair<Map<String, PhpPropertyMeta>, Boolean> {
        if (descs.isEmpty()) return emptyMap<String, PhpPropertyMeta>() to true
        var allResolved = true
        val out = LinkedHashMap<String, PhpPropertyMeta>(descs.size)
        for (pd in descs) {
            val (defVal, ok) = evalDescDefault(pd.defaultLiteral, pd.defaultInitFnId, ownerName)
            if (!ok) allResolved = false
            val getHook: ((PhpContext, PhpValue.PhpObject) -> PhpValue)? = pd.getHookFnId?.let { id ->
                var cachedGen = -1L
                var cached: DynamoCompiledFunction? = null
                { ctx, obj ->
                    val gen = compiledModuleGeneration
                    val fn = if (cached != null && cachedGen == gen) {
                        cached
                    } else {
                        resolveCompiledFnCached(id)?.also {
                            cached = it
                            cachedGen = gen
                        }
                    } ?: throw PhpFatalError("Missing compiled property get hook '$id'")
                    ctx.pushScope(functionName = "\$${pd.name}::get", currentClass = obj.classMeta, targetObject = obj)
                    try {
                        toPhpValue(fn.invoke(arrayOf<Any?>(obj), null))
                    } finally {
                        ctx.popScope()
                    }
                }
            }
            val setHook: ((PhpContext, PhpValue.PhpObject, PhpValue) -> Unit)? = pd.setHookFnId?.let { id ->
                var cachedGen = -1L
                var cached: DynamoCompiledFunction? = null
                { ctx, obj, v ->
                    val gen = compiledModuleGeneration
                    val fn = if (cached != null && cachedGen == gen) {
                        cached
                    } else {
                        resolveCompiledFnCached(id)?.also {
                            cached = it
                            cachedGen = gen
                        }
                    } ?: throw PhpFatalError("Missing compiled property set hook '$id'")
                    ctx.pushScope(functionName = "\$${pd.name}::set", currentClass = obj.classMeta, targetObject = obj)
                    try {
                        fn.invoke(arrayOf<Any?>(obj, v), null)
                    } finally {
                        ctx.popScope()
                    }
                }
            }
            out[pd.name] = PhpPropertyMeta(
                name = pd.name,
                visibility = pd.visibility,
                isStatic = pd.isStatic,
                isReadOnly = pd.isReadOnly,
                defaultValue = defVal,
                declaringClassName = ownerName,
                getHook = getHook,
                setHook = setHook
            )
        }
        return out to allResolved
    }

    private fun buildDescMethods(
        ownerName: String,
        descs: List<KphpStructuredClassDesc.MethodDesc>
    ): Pair<Map<String, PhpMethodMeta>, Boolean> {
        if (descs.isEmpty()) return emptyMap<String, PhpMethodMeta>() to true
        var allResolved = true
        val out = LinkedHashMap<String, PhpMethodMeta>(descs.size)
        for (md in descs) {
            val params = md.params.map { p ->
                val (defVal, ok) = evalDescDefault(p.defaultLiteral, p.defaultInitFnId, ownerName)
                if (!ok) allResolved = false
                p.toPhpParameterMeta(defVal)
            }
            out[md.canonicalLowerName] = buildCachedPhpMethod(
                ownerName = ownerName,
                mName = md.name,
                compiledFnId = md.compiledFnId,
                vis = md.visibility,
                isStatic = md.isStatic,
                isAbstract = md.isAbstract,
                isFinal = md.isFinal,
                params = params,
                declFile = md.declFile,
                declLine = md.declLine
            )
        }
        return out to allResolved
    }

    private fun buildDescConstants(
        ownerName: String,
        descs: List<KphpStructuredClassDesc.ConstDesc>
    ): Pair<Map<String, PhpConstantMeta>, Boolean> {
        if (descs.isEmpty()) return emptyMap<String, PhpConstantMeta>() to true
        var allResolved = true
        val out = LinkedHashMap<String, PhpConstantMeta>(descs.size)
        for (cd in descs) {
            val (defVal, ok) = evalDescDefault(cd.literalValue, cd.defaultInitFnId, ownerName)
            if (!ok) allResolved = false
            out[cd.name] = PhpConstantMeta(
                name = cd.name,
                value = defVal,
                visibility = cd.visibility,
                isFinal = cd.isFinal,
                declaringClassName = ownerName
            )
        }
        return out to allResolved
    }

    private fun buildDescAdaptations(descs: List<KphpStructuredClassDesc.TraitAdaptDesc>): List<PhpTraitAdaptation> {
        if (descs.isEmpty()) return emptyList()
        return descs.map { ad ->
            when (ad) {
                is KphpStructuredClassDesc.TraitAdaptDesc.InsteadOf ->
                    PhpTraitAdaptation.InsteadOf(ad.traitName, ad.methodName, ad.excludedTraits)
                is KphpStructuredClassDesc.TraitAdaptDesc.Alias ->
                    PhpTraitAdaptation.Alias(ad.traitName, ad.methodName, ad.alias, ad.newVisibility)
            }
        }
    }

    private fun buildDescAttribute(ad: KphpStructuredClassDesc.AttributeDesc): PhpAttributeMeta {
        val argsArr = PhpValue.PhpArray(ad.rawArgs.size)
        for (a in ad.rawArgs) argsArr.append(materializeDescValue(a))
        return PhpAttributeMeta(name = ad.name, arguments = argsArr)
    }

    private fun packCallArgsWithVariadic(
        callRefs: List<PhpReference>,
        params: List<PhpParameterMeta>,
        variadicIdx: Int
    ): Array<Any?> = packCallArgsFast(
        callRefs = callRefs,
        params = params,
        variadicIdx = variadicIdx,
        hasAnyByRef = params.any { it.byRef },
        prependReceiver = false,
        receiver = null
    )

    private fun resolveTargetParamNames(kind: Int, targetA: Any?, targetB: Any?): List<String> = when (kind) {
        0 -> {
            val norm = PhpIdentifiers.normalizeRegistryName(toPhpValue(targetA).toPhpString(context))
            (context.functions[norm] ?: context.engine.functions[norm])?.parameters?.map { it.name }.orEmpty()
        }
        1 -> {
            val recv = toPhpValue(targetA) as? PhpValue.PhpObject
            recv?.classMeta?.getMethod(toPhpValue(targetB).toPhpString(context).lowercase())?.parameters?.map { it.name }.orEmpty()
        }
        2, 3 -> {
            val clsName = resolveClassKeyword(toPhpValue(targetA).toPhpString(context))
            val cls = context.tryResolveClass(clsName)
            val mName = if (kind == 3) "__construct" else toPhpValue(targetB).toPhpString(context).lowercase()
            cls?.getMethod(mName)?.parameters?.map { it.name }.orEmpty()
        }
        else -> emptyList()
    }

    private fun createCompiledGenerator(stepFnName: String, stateArr: PhpValue.PhpArray): PhpValue.PhpGenerator {
        val genId = nextGeneratorId++
        val state = GeneratorStepState(stepFnName, stateArr)
        return PhpValue.PhpGenerator(context) {
            var sent: PhpValue = PhpValue.PhpNull
            var pendingError: Any? = null
            try {
                while (true) {
                    state.hasYielded = false
                    val stepFn = resolveCompiledFnCached(state.stepFnName)
                        ?: throw PhpFatalError("Missing compiled generator step '${state.stepFnName}'")
                    generatorStepHolders[genId] = state
                    try {
                        stepFn.invoke(
                            arrayOf(
                                PhpValue.PhpInt(genId.toLong()),
                                state.stateArray,
                                sent,
                                pendingError
                            ),
                            null
                        )
                    } finally {
                        generatorStepHolders.remove(genId)
                    }
                    pendingError = null
                    if (state.isDone || !state.hasYielded) {
                        break
                    }
                    try {
                        sent = yieldValue(state.yieldedValue, state.yieldedKey)
                    } catch (thrown: Throwable) {
                        if (thrown is CancellationException || thrown is Error || thrown is PhpExitSignal) throw thrown
                        pendingError = wrapException(thrown)
                    }
                }
                state.returnValue
            } finally {
                generatorStepHolders.remove(genId)
            }
        }
    }

    private fun invokeGeneratorMethod(gen: PhpValue.PhpGenerator, methodName: String, args: Array<Any?>): PhpValue {
        return when (methodName.lowercase()) {
            "valid" -> PhpValue.PhpBool.of(gen.valid())
            "current" -> gen.current()
            "key" -> gen.key()
            "next" -> {
                gen.next()
                PhpValue.PhpNull
            }
            "rewind" -> {
                gen.rewind()
                PhpValue.PhpNull
            }
            "send" -> gen.send(toPhpValue(args.getOrNull(0)))
            "throw" -> gen.throwException(toThrowable(args.getOrNull(0)))
            "getreturn" -> gen.getReturn()
            else -> throw PhpFatalError("Call to undefined method Generator::$methodName()")
        }
    }

    private fun wrapForeachEntries(entries: List<Pair<PhpValue, Any?>>): PhpValue.PhpObject =
        PhpValue.PhpObject(foreachEntriesMeta, context).apply { nativeData = entries }

    @Suppress("UNCHECKED_CAST")
    private fun unwrapForeachEntries(raw: Any?): List<Pair<PhpValue, Any?>>? = when (raw) {
        is PhpValue.PhpObject -> raw.nativeData as? List<Pair<PhpValue, Any?>>
        is List<*> -> raw as? List<Pair<PhpValue, Any?>>
        else -> null
    }

    private fun collectForeachEntries(iterable: PhpValue, byRef: Boolean): List<Pair<PhpValue, Any?>> {
        val out = mutableListOf<Pair<PhpValue, Any?>>()
        when (iterable) {
            is PhpValue.PhpArray -> {
                if (byRef) {
                    for ((k, _) in iterable.entriesList()) {
                        out.add(PhpValue.PhpArray.keyToPhpValue(k) to iterable.getOrCreateRef(k))
                    }
                } else {
                    for ((k, v) in iterable.entriesList()) {
                        out.add(PhpValue.PhpArray.keyToPhpValue(k) to v)
                    }
                }
            }
            is PhpValue.PhpGenerator -> {
                iterable.rewind()
                while (iterable.valid()) {
                    out.add(iterable.key() to iterable.current())
                    iterable.next()
                }
            }
            is PhpValue.PhpObject -> {
                var iterObj: PhpValue.PhpObject? = iterable
                if (iterable.classMeta.implementsInterface("IteratorAggregate") &&
                    !iterable.classMeta.implementsInterface("Iterator")
                ) {
                    iterObj = context.callMethod(iterable, "getIterator", emptyList()) as? PhpValue.PhpObject
                }
                if (iterObj != null && iterObj.classMeta.implementsInterface("Iterator")) {
                    context.callMethod(iterObj, "rewind", emptyList())
                    while (context.callMethod(iterObj, "valid", emptyList()).isTruthy()) {
                        val k = context.callMethod(iterObj, "key", emptyList())
                        val v = context.callMethod(iterObj, "current", emptyList())
                        out.add(k to v)
                        context.callMethod(iterObj, "next", emptyList())
                    }
                } else {
                    for ((propName, propVal) in iterable.publicPropertyEntries()) {
                        out.add(PhpValue.PhpString.fromString(propName) to propVal)
                    }
                }
            }
            else -> {
                context.triggerError("foreach() argument must be of type array|object, ${context.getDebugType(iterable)} given", PhpError.E_WARNING)
            }
        }
        return out
    }

    private fun unpackIntoArray(target: PhpValue.PhpArray, source: PhpValue) {
        when (source) {
            is PhpValue.PhpArray -> {
                for ((k, v) in source.entriesList()) {
                    when (k) {
                        is PhpValue.PhpArray.IntKey -> target.append(v)
                        is PhpValue.PhpArray.StrKey -> target[k] = v
                    }
                }
            }
            is PhpValue.PhpGenerator -> {
                source.rewind()
                while (source.valid()) {
                    target.append(source.current())
                    source.next()
                }
            }
            is PhpValue.PhpObject -> {
                @Suppress("UNCHECKED_CAST")
                val entries = collectForeachEntries(source, byRef = false) as List<Pair<PhpValue, Any?>>
                for ((k, v) in entries) {
                    if (k is PhpValue.PhpString) {
                        target[k.asUtf8String()] = toPhpValue(v)
                    } else {
                        target.append(toPhpValue(v))
                    }
                }
            }
            else -> throw PhpTypeError("Only arrays and Traversables can be unpacked")
        }
    }

    private fun registerInterfaceFromDescriptor(args: Array<Any?>): Any? {
        // [name, extendsCsv, constPairsArr, methodNamesArr]
        val name = toPhpValue(args.getOrNull(0)).toPhpString(context)
        val extendsList = toPhpValue(args.getOrNull(1)).toPhpString(context)
            .split(',').filter { it.isNotBlank() }
            .mapNotNull { context.interfaces[PhpIdentifiers.normalizeRegistryName(it)] }
        val constArr = args.getOrNull(2) as? PhpValue.PhpArray
        val constants = LinkedHashMap<String, PhpConstantMeta>()
        if (constArr != null) {
            for ((k, v) in constArr.entriesList()) {
                constants[k.toString()] = PhpConstantMeta(k.toString(), v, declaringClassName = name)
            }
        }
        val meta = PhpInterfaceMeta(
            name = name,
            parentInterfaces = extendsList,
            constants = constants
        )
        context.interfaces[meta.registryName] = meta
        return PhpValue.PhpNull
    }

    private fun registerTraitFromDescriptor(args: Array<Any?>): Any? {
        // [name, usedTraitsCsv, propsArr, methodsSpecArr, constsArr, adaptationsArr]
        val name = toPhpValue(args.getOrNull(0)).toPhpString(context)
        val usedTraits = parseTraitList(toPhpValue(args.getOrNull(1)).toPhpString(context))
        val props = parseProperties(name, args.getOrNull(2) as? PhpValue.PhpArray)
        val methods = parseMethods(name, args.getOrNull(3) as? PhpValue.PhpArray)
        val consts = parseConstants(name, args.getOrNull(4) as? PhpValue.PhpArray)
        val adaptations = parseTraitAdaptations(args.getOrNull(5) as? PhpValue.PhpArray)
        val meta = PhpTraitMeta(
            name = name,
            usedTraits = usedTraits,
            adaptations = adaptations,
            constants = consts,
            properties = props,
            methods = methods
        )
        context.traits[meta.registryName] = meta
        return PhpValue.PhpNull
    }

    private fun registerClassFromDescriptor(args: Array<Any?>): Any? {
        // [name, parentNameOrNull, implementsCsv, traitsCsv, flagsMask, propsArr, methodsArr, constsArr, adaptationsArr, attrsArr]
        val name = toPhpValue(args.getOrNull(0)).toPhpString(context)
        val parentName = toPhpValue(args.getOrNull(1)).let { if (it is PhpValue.PhpNull) null else it.toPhpString(context).ifBlank { null } }
        val parentMeta = parentName?.let { context.tryResolveClass(it) }
        val implementsList = toPhpValue(args.getOrNull(2)).toPhpString(context)
            .split(',').filter { it.isNotBlank() }
            .mapNotNull { context.interfaces[PhpIdentifiers.normalizeRegistryName(it)] }
        val traitsList = parseTraitList(toPhpValue(args.getOrNull(3)).toPhpString(context))
        val flags = toPhpValue(args.getOrNull(4)).toPhpInt().toInt()
        val isAbstract = (flags and 1) != 0
        val isFinal = (flags and 2) != 0
        val isReadOnly = (flags and 4) != 0
        val props = parseProperties(name, args.getOrNull(5) as? PhpValue.PhpArray)
        val methods = parseMethods(name, args.getOrNull(6) as? PhpValue.PhpArray)
        val consts = parseConstants(name, args.getOrNull(7) as? PhpValue.PhpArray)
        val adaptations = parseTraitAdaptations(args.getOrNull(8) as? PhpValue.PhpArray)
        val attrs = parseAttributes(args.getOrNull(9) as? PhpValue.PhpArray)

        val meta = PhpClassMeta(
            name = name,
            parentClass = parentMeta,
            interfaces = implementsList,
            traits = traitsList,
            traitAdaptations = adaptations,
            ownConstants = consts,
            ownProperties = props,
            ownMethods = methods,
            attributes = attrs,
            isAbstract = isAbstract,
            isFinal = isFinal,
            isReadOnly = isReadOnly
        )
        context.classes[meta.registryName] = meta
        return PhpValue.PhpNull
    }

    private fun registerEnumFromDescriptor(args: Array<Any?>): Any? {
        // [name, backingTypeOrNull, implementsCsv, traitsCsv, casesArr, methodsArr, constsArr, adaptationsArr, attrsArr]
        val name = toPhpValue(args.getOrNull(0)).toPhpString(context)
        val backingType = toPhpValue(args.getOrNull(1)).let { if (it is PhpValue.PhpNull) null else it.toPhpString(context).ifBlank { null } }
        val implementsList = toPhpValue(args.getOrNull(2)).toPhpString(context)
            .split(',').filter { it.isNotBlank() }
            .mapNotNull { context.interfaces[PhpIdentifiers.normalizeRegistryName(it)] }
        val traitsList = parseTraitList(toPhpValue(args.getOrNull(3)).toPhpString(context))
        val casesArr = args.getOrNull(4) as? PhpValue.PhpArray
        val methods = parseMethods(name, args.getOrNull(5) as? PhpValue.PhpArray)
        val consts = parseConstants(name, args.getOrNull(6) as? PhpValue.PhpArray)
        val adaptations = parseTraitAdaptations(args.getOrNull(7) as? PhpValue.PhpArray)
        val attrs = parseAttributes(args.getOrNull(8) as? PhpValue.PhpArray)

        val meta = PhpEnumMeta(
            name = name,
            backingType = backingType,
            interfaces = implementsList,
            traits = traitsList,
            traitAdaptations = adaptations,
            constants = consts,
            methods = methods,
            attributes = attrs
        )
        if (casesArr != null) {
            for ((_, rawEntry) in casesArr.entriesList()) {
                val entryArr = rawEntry as? PhpValue.PhpArray ?: continue
                val cName = entryArr[0L]?.toPhpString(context) ?: continue
                val backingVal = entryArr[1L]?.let { if (it is PhpValue.PhpNull) null else it }
                meta.addCase(cName, backingVal)
            }
        }
        context.enums[meta.registryName] = meta
        return PhpValue.PhpNull
    }

    private fun parseTraitList(csv: String): List<PhpTraitMeta> =
        csv.split(',').filter { it.isNotBlank() }
            .mapNotNull { context.traits[PhpIdentifiers.normalizeRegistryName(it)] }

    private fun parseProperties(ownerName: String, arr: PhpValue.PhpArray?): Map<String, PhpPropertyMeta> {
        if (arr == null) return emptyMap()
        val out = LinkedHashMap<String, PhpPropertyMeta>()
        for ((_, raw) in arr.entriesList()) {
            val row = raw as? PhpValue.PhpArray ?: continue
            val pName = row[0L]?.toPhpString(context) ?: continue
            val vis = parseVisibility(row[1L]?.toPhpString(context) ?: "public")
            val isStatic = row[2L]?.isTruthy() == true
            val isReadOnly = row[3L]?.isTruthy() == true
            val defVal = row[4L] ?: PhpValue.PhpNull
            val getFnId = row[5L]?.let { if (it is PhpValue.PhpNull) null else it.toPhpString(context).ifBlank { null } }
            val setFnId = row[6L]?.let { if (it is PhpValue.PhpNull) null else it.toPhpString(context).ifBlank { null } }
            val getHook: ((PhpContext, PhpValue.PhpObject) -> PhpValue)? = getFnId?.let { id ->
                { ctx, obj ->
                    val fn = resolveCompiledFnCached(id)
                        ?: throw PhpFatalError("Missing compiled property get hook '$id'")
                    ctx.pushScope(functionName = "\$$pName::get", currentClass = obj.classMeta, targetObject = obj)
                    try {
                        toPhpValue(fn.invoke(arrayOf<Any?>(obj), null))
                    } finally {
                        ctx.popScope()
                    }
                }
            }
            val setHook: ((PhpContext, PhpValue.PhpObject, PhpValue) -> Unit)? = setFnId?.let { id ->
                { ctx, obj, v ->
                    val fn = resolveCompiledFnCached(id)
                        ?: throw PhpFatalError("Missing compiled property set hook '$id'")
                    ctx.pushScope(functionName = "\$$pName::set", currentClass = obj.classMeta, targetObject = obj)
                    try {
                        fn.invoke(arrayOf<Any?>(obj, v), null)
                    } finally {
                        ctx.popScope()
                    }
                }
            }
            out[pName] = PhpPropertyMeta(
                name = pName,
                visibility = vis,
                isStatic = isStatic,
                isReadOnly = isReadOnly,
                defaultValue = defVal,
                declaringClassName = ownerName,
                getHook = getHook,
                setHook = setHook
            )
        }
        return out
    }

    private fun parseMethods(ownerName: String, arr: PhpValue.PhpArray?): Map<String, PhpMethodMeta> {
        if (arr == null) return emptyMap()
        val out = LinkedHashMap<String, PhpMethodMeta>()
        for ((_, raw) in arr.entriesList()) {
            val row = raw as? PhpValue.PhpArray ?: continue
            val mName = row[0L]?.toPhpString(context) ?: continue
            val compiledFnId = row[1L]?.toPhpString(context) ?: continue
            val vis = parseVisibility(row[2L]?.toPhpString(context) ?: "public")
            val isStatic = row[3L]?.isTruthy() == true
            val isAbstract = row[4L]?.isTruthy() == true
            val isFinal = row[5L]?.isTruthy() == true
            val byRefFlags = row[6L]?.toPhpString(context) ?: ""
            val paramNamesRaw = row[7L]?.toPhpString(context) ?: ""
            val typeHintsRaw = row[8L]?.toPhpString(context) ?: ""
            val hasDefaultsRaw = row[9L]?.toPhpString(context) ?: ""
            val defaultsArr = row[10L] as? PhpValue.PhpArray
            val variadicRaw = row[11L]?.toPhpString(context) ?: ""
            val paramNames = if (paramNamesRaw.isEmpty()) emptyList() else paramNamesRaw.split(',')
            val byRefList = if (byRefFlags.isEmpty()) emptyList() else byRefFlags.split(',')
            val typeList = if (typeHintsRaw.isEmpty()) emptyList() else typeHintsRaw.split(',')
            val hasDefaultList = if (hasDefaultsRaw.isEmpty()) emptyList() else hasDefaultsRaw.split(',')
            val variadicList = if (variadicRaw.isEmpty()) emptyList() else variadicRaw.split(',')
            val params = paramNames.mapIndexed { idx, pName ->
                val rawType = typeList.getOrNull(idx)?.trim().orEmpty()
                val allowsNull = rawType.isEmpty() || rawType.startsWith("?") ||
                    rawType.equals("mixed", ignoreCase = true) || rawType.lowercase().contains("null")
                val hasDef = hasDefaultList.getOrNull(idx) == "1"
                val isVar = variadicList.getOrNull(idx) == "1"
                val defVal = if (hasDef) defaultsArr?.get(idx.toLong()) ?: PhpValue.PhpNull else PhpValue.PhpNull
                PhpParameterMeta(
                    name = pName,
                    position = idx,
                    isOptional = hasDef || isVar,
                    hasDefault = hasDef,
                    defaultValue = defVal,
                    type = rawType.ifEmpty { null },
                    allowsNull = allowsNull,
                    byRef = byRefList.getOrNull(idx) == "1",
                    isVariadic = isVar
                )
            }
            out[mName.lowercase()] = buildCachedPhpMethod(
                ownerName = ownerName,
                mName = mName,
                compiledFnId = compiledFnId,
                vis = vis,
                isStatic = isStatic,
                isAbstract = isAbstract,
                isFinal = isFinal,
                params = params
            )
        }
        return out
    }

    private fun parseConstants(ownerName: String, arr: PhpValue.PhpArray?): Map<String, PhpConstantMeta> {
        if (arr == null) return emptyMap()
        val out = LinkedHashMap<String, PhpConstantMeta>()
        for ((_, raw) in arr.entriesList()) {
            val row = raw as? PhpValue.PhpArray ?: continue
            val cName = row[0L]?.toPhpString(context) ?: continue
            val cVal = row[1L] ?: PhpValue.PhpNull
            val vis = parseVisibility(row[2L]?.toPhpString(context) ?: "public")
            val isFinal = row[3L]?.isTruthy() == true
            out[cName] = PhpConstantMeta(
                name = cName,
                value = cVal,
                visibility = vis,
                isFinal = isFinal,
                declaringClassName = ownerName
            )
        }
        return out
    }

    private fun parseTraitAdaptations(arr: PhpValue.PhpArray?): List<PhpTraitAdaptation> {
        if (arr == null) return emptyList()
        val out = mutableListOf<PhpTraitAdaptation>()
        for ((_, raw) in arr.entriesList()) {
            val row = raw as? PhpValue.PhpArray ?: continue
            val kind = row[0L]?.toPhpString(context) ?: continue
            val traitName = row[1L]?.let { if (it is PhpValue.PhpNull) null else it.toPhpString(context).ifBlank { null } }
            val methodName = row[2L]?.toPhpString(context) ?: continue
            if (kind == "insteadof") {
                val excluded = (row[3L]?.toPhpString(context) ?: "").split(',').filter { it.isNotBlank() }
                out.add(PhpTraitAdaptation.InsteadOf(traitName, methodName, excluded))
            } else if (kind == "as") {
                val alias = row[3L]?.let { if (it is PhpValue.PhpNull) null else it.toPhpString(context).ifBlank { null } }
                val vis = row[4L]?.let { if (it is PhpValue.PhpNull) null else parseVisibility(it.toPhpString(context)) }
                out.add(PhpTraitAdaptation.Alias(traitName, methodName, alias, vis))
            }
        }
        return out
    }

    private fun parseAttributes(arr: PhpValue.PhpArray?): List<PhpAttributeMeta> {
        if (arr == null) return emptyList()
        val out = mutableListOf<PhpAttributeMeta>()
        for ((_, raw) in arr.entriesList()) {
            val row = raw as? PhpValue.PhpArray ?: continue
            val aName = row[0L]?.toPhpString(context) ?: continue
            val argsArr = (row[1L] as? PhpValue.PhpArray) ?: PhpValue.PhpArray()
            out.add(PhpAttributeMeta(name = aName, arguments = argsArr))
        }
        return out
    }

    private fun parseVisibility(raw: String): PhpVisibility = when (raw.lowercase()) {
        "private" -> PhpVisibility.PRIVATE
        "protected" -> PhpVisibility.PROTECTED
        else -> PhpVisibility.PUBLIC
    }

    private fun resolveClassKeyword(rawName: String): String {
        val clean = rawName.trim().removePrefix("\\")
        return when (clean.lowercase()) {
            "self" -> context.currentClass?.name ?: clean
            "static" -> context.currentScope()?.calledClass?.name ?: context.currentClass?.name ?: clean
            "parent" -> context.currentClass?.parentClass?.name ?: clean
            else -> clean
        }
    }

    private fun castToPhpArray(v: PhpValue): PhpValue.PhpArray = when (v) {
        is PhpValue.PhpArray -> v
        PhpValue.PhpNull -> PhpValue.PhpArray()
        is PhpValue.PhpObject -> PhpValue.PhpArray().apply {
            for ((k, pv) in v.allSlotEntries()) {
                val meta = v.classMeta.properties[k]
                val mangled = when (meta?.visibility) {
                    PhpVisibility.PROTECTED -> "\u0000*\u0000$k"
                    PhpVisibility.PRIVATE -> "\u0000${meta.declaringClassName.ifEmpty { v.classMeta.name }}\u0000$k"
                    else -> k
                }
                set(mangled, pv)
            }
        }
        else -> PhpValue.PhpArray.listOf(v)
    }

    private fun castToPhpObject(v: PhpValue): PhpValue.PhpObject {
        if (v is PhpValue.PhpObject) return v
        val std = context.resolveClass("stdClass")
        val obj = PhpValue.PhpObject(std, context)
        when (v) {
            PhpValue.PhpNull -> Unit
            is PhpValue.PhpArray -> {
                for ((k, elem) in v.entriesList()) {
                    obj.writePropertyRaw(k.toString(), elem)
                }
            }
            else -> obj.writePropertyRaw("scalar", v)
        }
        return obj
    }

    fun wrapPhpThrowableAsObject(err: PhpThrowable): PhpValue.PhpObject {
        val resolvedName = when {
            err is PhpError && (err.message?.contains("Division by zero") == true || err.message?.contains("Modulo by zero") == true) -> "DivisionByZeroError"
            err.phpClassName == "PhpError" -> "Error"
            err.phpClassName == "PhpFatalError" -> "FatalError"
            err.phpClassName == "PhpParseError" -> "ParseError"
            err.phpClassName == "PhpTypeError" -> "TypeError"
            err.phpClassName == "PhpValueError" -> "ValueError"
            else -> err.phpClassName
        }
        val cls = context.tryResolveClass(resolvedName) ?: context.resolveClass("Exception")
        val obj = PhpValue.PhpObject(cls, context, err.phpTrace.ifEmpty { context.getPhpBacktrace() })
        obj.writePropertyRaw("message", PhpValue.PhpString.fromString(err.getPhpMessage()))
        obj.writePropertyRaw("code", PhpValue.PhpInt(err.phpCode))
        obj.writePropertyRaw("file", PhpValue.PhpString.fromString(err.phpFile))
        obj.writePropertyRaw("line", PhpValue.PhpInt(err.phpLine.toLong()))
        err.previous?.let { prev -> obj.writePropertyRaw("previous", wrapPhpThrowableAsObject(prev)) }
        return obj
    }

    private fun isThrowableInstanceOf(actualClassName: String, targetNorm: String): Boolean {
        val normActual = PhpIdentifiers.normalizeRegistryName(actualClassName)
        if (normActual == targetNorm) return true
        val cls = context.tryResolveClass(actualClassName) ?: return targetNorm == "throwable"
        return cls.isSubclassOf(targetNorm) || cls.implementsInterface(targetNorm)
    }

    private fun coercePhpType(value: PhpValue, typeSpec: String, paramName: String): PhpValue =
        typeSpecPool.coerce(typeSpecPool.intern(typeSpec), value, paramName, context, strictTypes)

    private val foreachEntriesMeta = PhpClassMeta("__kphp_foreach_entries")
}
