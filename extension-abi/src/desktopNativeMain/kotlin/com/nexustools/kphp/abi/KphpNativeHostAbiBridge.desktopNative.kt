package com.nexustools.kphp.abi

import com.nexustools.knode.runtime.KNodePlatformLock
import com.nexustools.kphp.abi.cinterop.KPHP_CVAL_BOOL
import com.nexustools.kphp.abi.cinterop.KPHP_CVAL_FLOAT
import com.nexustools.kphp.abi.cinterop.KPHP_CVAL_INT
import com.nexustools.kphp.abi.cinterop.KPHP_CVAL_NULL
import com.nexustools.kphp.abi.cinterop.KPHP_CVAL_STRING
import com.nexustools.kphp.abi.cinterop.KPHP_EXTENSION_ABI_VERSION
import com.nexustools.kphp.abi.cinterop.KphpCNativeFn
import com.nexustools.kphp.abi.cinterop.KphpCValue
import com.nexustools.kphp.abi.cinterop.KphpExtensionInitFn
import com.nexustools.kphp.abi.cinterop.KphpExtensionShutdownFn
import com.nexustools.kphp.abi.cinterop.KphpHostAbiTable
import kotlinx.cinterop.Arena
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CFunction
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.CValue
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.StableRef
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.asStableRef
import kotlinx.cinterop.cValue
import kotlinx.cinterop.cstr
import kotlinx.cinterop.get
import kotlinx.cinterop.invoke
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.set
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.toKString
import kotlinx.cinterop.useContents
import kotlin.coroutines.cancellation.CancellationException
import kotlin.experimental.ExperimentalNativeApi

@OptIn(ExperimentalNativeApi::class)
@CName("kphp_ext_abi_version")
fun kphpExtAbiVersion(): Int = KphpExtensionAbiVersion.ABI_VERSION

@OptIn(ExperimentalForeignApi::class)
private class NativeCallAllocationContext(
    val arena: Arena,
    val callContext: KphpAbiCallContext
)

@OptIn(ExperimentalForeignApi::class)
private class NativeRegisteredFunctionBox(
    val fn: KphpCNativeFn,
    val userData: COpaquePointer?
)

@OptIn(ExperimentalForeignApi::class)
private fun readCStringBytes(ptr: CPointer<ByteVar>): ByteArray {
    var len = 0
    while (ptr[len] != 0.toByte()) len++
    if (len == 0) return ByteArray(0)
    return ByteArray(len) { idx -> ptr[idx] }
}

@OptIn(ExperimentalForeignApi::class)
private fun cStringToKotlin(ptr: CPointer<ByteVar>?, len: Int): String {
    if (ptr == null || len == 0) return ""
    if (len < 0) return ptr.toKString()
    val bytes = ByteArray(len) { idx -> ptr[idx] }
    return bytes.decodeToString()
}

@OptIn(ExperimentalForeignApi::class)
private fun cBytesToAbiValue(ptr: CPointer<ByteVar>?, len: Int): KphpAbiValue {
    if (ptr == null || len == 0) return KphpAbiValue.Str("")
    val bytes = if (len < 0) {
        readCStringBytes(ptr)
    } else {
        ByteArray(len) { idx -> ptr[idx] }
    }
    if (bytes.isEmpty()) return KphpAbiValue.Str("")
    return if (bytes.any { it == 0.toByte() } || !KphpAbiValue.isValidUtf8(bytes)) {
        KphpAbiValue.Bytes(bytes)
    } else {
        KphpAbiValue.Str(bytes.decodeToString())
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun hostRegConstNull(registrarPtr: COpaquePointer?, namePtr: CPointer<ByteVar>?): Int {
    val reg = registrarPtr?.asStableRef<KphpExtensionRegistrar>()?.get() ?: return -1
    val name = namePtr?.toKString() ?: return -1
    reg.registerConstantNull(name)
    return 0
}

@OptIn(ExperimentalForeignApi::class)
private fun hostRegConstBool(registrarPtr: COpaquePointer?, namePtr: CPointer<ByteVar>?, value: Int): Int {
    val reg = registrarPtr?.asStableRef<KphpExtensionRegistrar>()?.get() ?: return -1
    val name = namePtr?.toKString() ?: return -1
    reg.registerConstantBool(name, value != 0)
    return 0
}

@OptIn(ExperimentalForeignApi::class)
private fun hostRegConstInt(registrarPtr: COpaquePointer?, namePtr: CPointer<ByteVar>?, value: Long): Int {
    val reg = registrarPtr?.asStableRef<KphpExtensionRegistrar>()?.get() ?: return -1
    val name = namePtr?.toKString() ?: return -1
    reg.registerConstantInt(name, value)
    return 0
}

@OptIn(ExperimentalForeignApi::class)
private fun hostRegConstFloat(registrarPtr: COpaquePointer?, namePtr: CPointer<ByteVar>?, value: Double): Int {
    val reg = registrarPtr?.asStableRef<KphpExtensionRegistrar>()?.get() ?: return -1
    val name = namePtr?.toKString() ?: return -1
    reg.registerConstantFloat(name, value)
    return 0
}

@OptIn(ExperimentalForeignApi::class)
private fun hostRegConstString(
    registrarPtr: COpaquePointer?,
    namePtr: CPointer<ByteVar>?,
    valuePtr: CPointer<ByteVar>?,
    len: Int
): Int {
    val reg = registrarPtr?.asStableRef<KphpExtensionRegistrar>()?.get() ?: return -1
    val name = namePtr?.toKString() ?: return -1
    when (val abiVal = cBytesToAbiValue(valuePtr, len)) {
        is KphpAbiValue.Bytes -> reg.registerConstantBytes(name, abiVal.value)
        else -> reg.registerConstantString(name, abiVal.asString())
    }
    return 0
}

@OptIn(ExperimentalForeignApi::class)
private fun hostRegFunction(
    registrarPtr: COpaquePointer?,
    namePtr: CPointer<ByteVar>?,
    fnPtr: KphpCNativeFn?,
    userData: COpaquePointer?
): Int = registerNativeCFunction(registrarPtr, namePtr, fnPtr, userData, KphpAbiFunctionEffectFlags.NONE)

@OptIn(ExperimentalForeignApi::class)
private fun hostRegFunctionWithEffects(
    registrarPtr: COpaquePointer?,
    namePtr: CPointer<ByteVar>?,
    fnPtr: KphpCNativeFn?,
    userData: COpaquePointer?,
    effectFlags: Int
): Int = registerNativeCFunction(registrarPtr, namePtr, fnPtr, userData, effectFlags)

@OptIn(ExperimentalForeignApi::class)
private fun hostRegOptimizationDescriptor(
    registrarPtr: COpaquePointer?,
    kindTagPtr: CPointer<ByteVar>?,
    keyPtr: CPointer<ByteVar>?,
    payloadPtr: CPointer<ByteVar>?,
    payloadLen: Int
): Int {
    val reg = registrarPtr?.asStableRef<KphpExtensionRegistrar>()?.get() ?: return -1
    val kindTag = kindTagPtr?.toKString() ?: return -1
    val key = keyPtr?.toKString() ?: return -1
    val bytes = if (payloadPtr != null && payloadLen > 0) {
        ByteArray(payloadLen) { idx -> payloadPtr[idx] }
    } else if (payloadPtr != null && payloadLen < 0) {
        payloadPtr.toKString().encodeToByteArray()
    } else {
        ByteArray(0)
    }
    reg.registerOptimizationDescriptor(kindTag, key, bytes)
    return 0
}

@OptIn(ExperimentalForeignApi::class)
private fun registerNativeCFunction(
    registrarPtr: COpaquePointer?,
    namePtr: CPointer<ByteVar>?,
    fnPtr: KphpCNativeFn?,
    userData: COpaquePointer?,
    effectFlags: Int
): Int {
    val reg = registrarPtr?.asStableRef<KphpExtensionRegistrar>()?.get() ?: return -1
    val name = namePtr?.toKString() ?: return -1
    val fn = fnPtr ?: return -1
    val box = NativeRegisteredFunctionBox(fn, userData)
    val handler: (KphpAbiCallContext, List<KphpAbiValue>) -> KphpAbiValue = { callCtx, args ->
        val arena = Arena()
        val allocCtx = NativeCallAllocationContext(arena, callCtx)
        val ctxRef = StableRef.create(allocCtx)
        try {
            val argvPtr = if (args.isEmpty()) {
                null
            } else {
                arena.allocArray<KphpCValue>(args.size) { index ->
                    when (val arg = args[index]) {
                        KphpAbiValue.Null -> {
                            tag = KPHP_CVAL_NULL.toInt()
                            bool_val = 0
                            int_val = 0L
                            float_val = 0.0
                            str_val = null
                            str_len = 0
                        }
                        is KphpAbiValue.Bool -> {
                            tag = KPHP_CVAL_BOOL.toInt()
                            bool_val = if (arg.value) 1 else 0
                            int_val = 0L
                            float_val = 0.0
                            str_val = null
                            str_len = 0
                        }
                        is KphpAbiValue.IntVal -> {
                            tag = KPHP_CVAL_INT.toInt()
                            bool_val = 0
                            int_val = arg.value
                            float_val = 0.0
                            str_val = null
                            str_len = 0
                        }
                        is KphpAbiValue.FloatVal -> {
                            tag = KPHP_CVAL_FLOAT.toInt()
                            bool_val = 0
                            int_val = 0L
                            float_val = arg.value
                            str_val = null
                            str_len = 0
                        }
                        is KphpAbiValue.Str -> {
                            val bytes = arg.value.encodeToByteArray()
                            val nativeBuf = arena.allocArray<ByteVar>(bytes.size + 1)
                            for (i in bytes.indices) nativeBuf[i] = bytes[i]
                            nativeBuf[bytes.size] = 0
                            tag = KPHP_CVAL_STRING.toInt()
                            bool_val = 0
                            int_val = 0L
                            float_val = 0.0
                            str_val = nativeBuf
                            str_len = bytes.size
                        }
                        is KphpAbiValue.Bytes -> {
                            val bytes = arg.value
                            val nativeBuf = arena.allocArray<ByteVar>(bytes.size + 1)
                            for (i in bytes.indices) nativeBuf[i] = bytes[i]
                            nativeBuf[bytes.size] = 0
                            tag = KPHP_CVAL_STRING.toInt()
                            bool_val = 0
                            int_val = 0L
                            float_val = 0.0
                            str_val = nativeBuf
                            str_len = bytes.size
                        }
                    }
                }
            }
            val retCVal = box.fn.invoke(box.userData, args.size, argvPtr, ctxRef.asCPointer())
            retCVal.useContents {
                when (tag) {
                    KPHP_CVAL_NULL.toInt() -> KphpAbiValue.Null
                    KPHP_CVAL_BOOL.toInt() -> KphpAbiValue.Bool(bool_val != 0)
                    KPHP_CVAL_INT.toInt() -> KphpAbiValue.IntVal(int_val)
                    KPHP_CVAL_FLOAT.toInt() -> KphpAbiValue.FloatVal(float_val)
                    KPHP_CVAL_STRING.toInt() -> cBytesToAbiValue(str_val, str_len)
                    else -> KphpAbiValue.Null
                }
            }
        } finally {
            ctxRef.dispose()
            arena.clear()
        }
    }
    if (effectFlags != KphpAbiFunctionEffectFlags.NONE) {
        reg.registerFunctionWithEffects(name, effectFlags, astOptimizer = null, handler = handler)
    } else {
        reg.registerFunction(name, astOptimizer = null, handler = handler)
    }
    return 0
}

@OptIn(ExperimentalForeignApi::class)
private fun hostRegIniDefault(
    registrarPtr: COpaquePointer?,
    keyPtr: CPointer<ByteVar>?,
    valPtr: CPointer<ByteVar>?
): Int {
    val reg = registrarPtr?.asStableRef<KphpExtensionRegistrar>()?.get() ?: return -1
    val key = keyPtr?.toKString() ?: return -1
    val value = valPtr?.toKString() ?: ""
    reg.registerIniDefault(key, value)
    return 0
}

@OptIn(ExperimentalForeignApi::class)
private fun hostLogMessage(registrarPtr: COpaquePointer?, level: Int, msgPtr: CPointer<ByteVar>?) {
    val reg = registrarPtr?.asStableRef<KphpExtensionRegistrar>()?.get() ?: return
    val msg = msgPtr?.toKString() ?: ""
    reg.logMessage(level, msg)
}

@OptIn(ExperimentalForeignApi::class)
private fun hostSetLastError(registrarPtr: COpaquePointer?, msgPtr: CPointer<ByteVar>?) {
    val reg = registrarPtr?.asStableRef<KphpExtensionRegistrar>()?.get() ?: return
    val msg = msgPtr?.toKString() ?: ""
    reg.setLastError(msg)
}

@OptIn(ExperimentalForeignApi::class)
private fun hostAllocReturnString(
    hostContextPtr: COpaquePointer?,
    valuePtr: CPointer<ByteVar>?,
    len: Int
): CValue<KphpCValue> {
    val ctx = hostContextPtr?.asStableRef<NativeCallAllocationContext>()?.get()
        ?: return cValue {
            tag = KPHP_CVAL_NULL.toInt()
            bool_val = 0
            int_val = 0L
            float_val = 0.0
            str_val = null
            str_len = 0
        }
    if (valuePtr == null) {
        val emptyBuf = ctx.arena.allocArray<ByteVar>(1)
        emptyBuf[0] = 0
        return cValue {
            tag = KPHP_CVAL_STRING.toInt()
            bool_val = 0
            int_val = 0L
            float_val = 0.0
            str_val = emptyBuf
            str_len = 0
        }
    }
    val bytes = if (len >= 0) {
        ByteArray(len) { idx -> valuePtr[idx] }
    } else {
        readCStringBytes(valuePtr)
    }
    val buf = ctx.arena.allocArray<ByteVar>(bytes.size + 1)
    for (i in bytes.indices) buf[i] = bytes[i]
    buf[bytes.size] = 0
    return cValue {
        tag = KPHP_CVAL_STRING.toInt()
        bool_val = 0
        int_val = 0L
        float_val = 0.0
        str_val = buf
        str_len = bytes.size
    }
}

@OptIn(ExperimentalForeignApi::class)
private class CopiedHostAbiTable(
    val abiVersion: Int,
    val hostRegistrar: COpaquePointer?,
    val registerConstantNull: CPointer<CFunction<(COpaquePointer?, CPointer<ByteVar>?) -> Int>>?,
    val registerConstantBool: CPointer<CFunction<(COpaquePointer?, CPointer<ByteVar>?, Int) -> Int>>?,
    val registerConstantInt: CPointer<CFunction<(COpaquePointer?, CPointer<ByteVar>?, Long) -> Int>>?,
    val registerConstantFloat: CPointer<CFunction<(COpaquePointer?, CPointer<ByteVar>?, Double) -> Int>>?,
    val registerConstantString: CPointer<CFunction<(COpaquePointer?, CPointer<ByteVar>?, CPointer<ByteVar>?, Int) -> Int>>?,
    val registerFunction: CPointer<CFunction<(COpaquePointer?, CPointer<ByteVar>?, KphpCNativeFn?, COpaquePointer?) -> Int>>?,
    val registerIniDefault: CPointer<CFunction<(COpaquePointer?, CPointer<ByteVar>?, CPointer<ByteVar>?) -> Int>>?,
    val logMessage: CPointer<CFunction<(COpaquePointer?, Int, CPointer<ByteVar>?) -> Unit>>?,
    val setLastError: CPointer<CFunction<(COpaquePointer?, CPointer<ByteVar>?) -> Unit>>?,
    val allocReturnString: CPointer<CFunction<(COpaquePointer?, CPointer<ByteVar>?, Int) -> CValue<KphpCValue>>>?,
    val registerFunctionWithEffects: CPointer<CFunction<(COpaquePointer?, CPointer<ByteVar>?, KphpCNativeFn?, COpaquePointer?, Int) -> Int>>?,
    val registerOptimizationDescriptor: CPointer<CFunction<(COpaquePointer?, CPointer<ByteVar>?, CPointer<ByteVar>?, CPointer<ByteVar>?, Int) -> Int>>?
) {
    companion object {
        fun from(table: KphpHostAbiTable): CopiedHostAbiTable = CopiedHostAbiTable(
            abiVersion = table.abi_version,
            hostRegistrar = table.host_registrar,
            registerConstantNull = table.register_constant_null,
            registerConstantBool = table.register_constant_bool,
            registerConstantInt = table.register_constant_int,
            registerConstantFloat = table.register_constant_float,
            registerConstantString = table.register_constant_string,
            registerFunction = table.register_function,
            registerIniDefault = table.register_ini_default,
            logMessage = table.log_message,
            setLastError = table.set_last_error,
            allocReturnString = table.alloc_return_string,
            registerFunctionWithEffects = table.register_function_with_effects,
            registerOptimizationDescriptor = table.register_optimization_descriptor
        )
    }
}

@OptIn(ExperimentalForeignApi::class)
private class HostTableBackedRegistrar(
    private val abiTable: CopiedHostAbiTable
) : KphpExtensionRegistrar {
    private val descriptors = LinkedHashMap<String, KphpExtensionDescriptor>()
    private val shutdownHooks = mutableListOf<() -> Unit>()
    private var lastErr: String? = null

    override val registeredDescriptors: Map<String, KphpExtensionDescriptor>
        get() = descriptors.toMap()

    override val lastError: String?
        get() = lastErr

    override fun registerExtensionMetadata(descriptor: KphpExtensionDescriptor) {
        KphpExtensionAbiVersion.requireCompatible(descriptor.name, descriptor.abiVersion)
        descriptors[descriptor.name.lowercase()] = descriptor
    }

    override fun registerConstantNull(name: String) {
        val fn = abiTable.registerConstantNull ?: return
        memScoped { fn.invoke(abiTable.hostRegistrar, name.cstr.ptr) }
    }

    override fun registerConstantBool(name: String, value: Boolean) {
        val fn = abiTable.registerConstantBool ?: return
        memScoped { fn.invoke(abiTable.hostRegistrar, name.cstr.ptr, if (value) 1 else 0) }
    }

    override fun registerConstantInt(name: String, value: Long) {
        val fn = abiTable.registerConstantInt ?: return
        memScoped { fn.invoke(abiTable.hostRegistrar, name.cstr.ptr, value) }
    }

    override fun registerConstantFloat(name: String, value: Double) {
        val fn = abiTable.registerConstantFloat ?: return
        memScoped { fn.invoke(abiTable.hostRegistrar, name.cstr.ptr, value) }
    }

    override fun registerConstantString(name: String, value: String) {
        val bytes = value.encodeToByteArray()
        registerConstantBytes(name, bytes)
    }

    override fun registerConstantBytes(name: String, value: ByteArray) {
        val fn = abiTable.registerConstantString ?: return
        memScoped {
            val buf = allocArray<ByteVar>(value.size + 1)
            for (i in value.indices) buf[i] = value[i]
            buf[value.size] = 0
            fn.invoke(abiTable.hostRegistrar, name.cstr.ptr, buf, value.size)
        }
    }

    override fun registerFunction(
        name: String,
        astOptimizer: com.nexustools.kphp.optimizer.PhpAstOptFun?,
        handler: (KphpAbiCallContext, List<KphpAbiValue>) -> KphpAbiValue
    ) {
        registerFunctionWithEffects(name, KphpAbiFunctionEffectFlags.NONE, astOptimizer, handler)
    }

    override fun registerFunctionWithEffects(
        name: String,
        effectFlags: Int,
        astOptimizer: com.nexustools.kphp.optimizer.PhpAstOptFun?,
        handler: (KphpAbiCallContext, List<KphpAbiValue>) -> KphpAbiValue
    ) {
        val v2Fn = if (abiTable.abiVersion >= KphpExtensionAbiVersion.ABI_VERSION) {
            abiTable.registerFunctionWithEffects
        } else {
            null
        }
        val v1Fn = abiTable.registerFunction
        if (v2Fn == null && v1Fn == null) return
        val handlerBox = StableRef.create(FunctionInvocationEnvelope(abiTable, handler))
        val cTrampoline: KphpCNativeFn = staticCFunction(::invokeKotlinFunctionFromC)
        memScoped {
            if (v2Fn != null) {
                v2Fn.invoke(abiTable.hostRegistrar, name.cstr.ptr, cTrampoline, handlerBox.asCPointer(), effectFlags)
            } else {
                v1Fn!!.invoke(abiTable.hostRegistrar, name.cstr.ptr, cTrampoline, handlerBox.asCPointer())
            }
        }
        shutdownHooks.add { handlerBox.dispose() }
    }

    override fun registerOptimizationDescriptor(
        kindTag: String,
        key: String,
        payload: ByteArray
    ) {
        if (abiTable.abiVersion < KphpExtensionAbiVersion.ABI_VERSION) return
        val fn = abiTable.registerOptimizationDescriptor ?: return
        memScoped {
            val buf = allocArray<ByteVar>(payload.size + 1)
            for (i in payload.indices) buf[i] = payload[i]
            buf[payload.size] = 0
            fn.invoke(abiTable.hostRegistrar, kindTag.cstr.ptr, key.cstr.ptr, buf, payload.size)
        }
    }

    override fun registerIniDefault(key: String, value: String) {
        val fn = abiTable.registerIniDefault ?: return
        memScoped { fn.invoke(abiTable.hostRegistrar, key.cstr.ptr, value.cstr.ptr) }
    }

    override fun logMessage(level: Int, message: String) {
        val fn = abiTable.logMessage ?: return
        memScoped { fn.invoke(abiTable.hostRegistrar, level, message.cstr.ptr) }
    }

    override fun setLastError(message: String) {
        lastErr = message
        val fn = abiTable.setLastError ?: return
        memScoped { fn.invoke(abiTable.hostRegistrar, message.cstr.ptr) }
    }

    override fun registerShutdownHook(hook: () -> Unit) {
        shutdownHooks.add(hook)
    }

    fun runShutdownHooks() {
        for (hook in shutdownHooks.asReversed()) {
            hook()
        }
        shutdownHooks.clear()
    }
}

@OptIn(ExperimentalForeignApi::class)
private class FunctionInvocationEnvelope(
    val abiTable: CopiedHostAbiTable,
    val handler: (KphpAbiCallContext, List<KphpAbiValue>) -> KphpAbiValue
)

@OptIn(ExperimentalForeignApi::class)
private fun invokeKotlinFunctionFromC(
    userData: COpaquePointer?,
    argc: Int,
    argv: CPointer<KphpCValue>?,
    hostContext: COpaquePointer?
): CValue<KphpCValue> {
    val envelope = userData?.asStableRef<FunctionInvocationEnvelope>()?.get()
        ?: return cValue {
            tag = KPHP_CVAL_NULL.toInt()
            bool_val = 0
            int_val = 0L
            float_val = 0.0
            str_val = null
            str_len = 0
        }
    val args = ArrayList<KphpAbiValue>(argc.coerceAtLeast(0))
    if (argv != null && argc > 0) {
        for (i in 0 until argc) {
            val item = argv[i]
            args.add(
                when (item.tag) {
                    KPHP_CVAL_NULL.toInt() -> KphpAbiValue.Null
                    KPHP_CVAL_BOOL.toInt() -> KphpAbiValue.Bool(item.bool_val != 0)
                    KPHP_CVAL_INT.toInt() -> KphpAbiValue.IntVal(item.int_val)
                    KPHP_CVAL_FLOAT.toInt() -> KphpAbiValue.FloatVal(item.float_val)
                    KPHP_CVAL_STRING.toInt() -> cBytesToAbiValue(item.str_val, item.str_len)
                    else -> KphpAbiValue.Null
                }
            )
        }
    }
    var localLastError: String? = null
    val abiCallCtx = object : KphpAbiCallContext {
        override val lastError: String?
            get() = localLastError

        override fun log(level: Int, message: String) {
            val logFn = envelope.abiTable.logMessage ?: return
            memScoped { logFn.invoke(envelope.abiTable.hostRegistrar, level, message.cstr.ptr) }
        }

        override fun setLastError(message: String) {
            localLastError = message
            val errFn = envelope.abiTable.setLastError ?: return
            memScoped { errFn.invoke(envelope.abiTable.hostRegistrar, message.cstr.ptr) }
        }
    }
    val result = envelope.handler(abiCallCtx, args)
    return when (result) {
        KphpAbiValue.Null -> cValue {
            tag = KPHP_CVAL_NULL.toInt()
            bool_val = 0
            int_val = 0L
            float_val = 0.0
            str_val = null
            str_len = 0
        }
        is KphpAbiValue.Bool -> cValue {
            tag = KPHP_CVAL_BOOL.toInt()
            bool_val = if (result.value) 1 else 0
            int_val = 0L
            float_val = 0.0
            str_val = null
            str_len = 0
        }
        is KphpAbiValue.IntVal -> cValue {
            tag = KPHP_CVAL_INT.toInt()
            bool_val = 0
            int_val = result.value
            float_val = 0.0
            str_val = null
            str_len = 0
        }
        is KphpAbiValue.FloatVal -> cValue {
            tag = KPHP_CVAL_FLOAT.toInt()
            bool_val = 0
            int_val = 0L
            float_val = result.value
            str_val = null
            str_len = 0
        }
        is KphpAbiValue.Str -> {
            val bytes = result.value.encodeToByteArray()
            val allocFn = envelope.abiTable.allocReturnString
            if (allocFn != null && hostContext != null) {
                memScoped {
                    val tmp = allocArray<ByteVar>(bytes.size + 1)
                    for (i in bytes.indices) tmp[i] = bytes[i]
                    tmp[bytes.size] = 0
                    allocFn.invoke(hostContext, tmp, bytes.size)
                }
            } else {
                cValue {
                    tag = KPHP_CVAL_NULL.toInt()
                    bool_val = 0
                    int_val = 0L
                    float_val = 0.0
                    str_val = null
                    str_len = 0
                }
            }
        }
        is KphpAbiValue.Bytes -> {
            val bytes = result.value
            val allocFn = envelope.abiTable.allocReturnString
            if (allocFn != null && hostContext != null) {
                memScoped {
                    val tmp = allocArray<ByteVar>(bytes.size + 1)
                    for (i in bytes.indices) tmp[i] = bytes[i]
                    tmp[bytes.size] = 0
                    allocFn.invoke(hostContext, tmp, bytes.size)
                }
            } else {
                cValue {
                    tag = KPHP_CVAL_NULL.toInt()
                    bool_val = 0
                    int_val = 0L
                    float_val = 0.0
                    str_val = null
                    str_len = 0
                }
            }
        }
    }
}

/**
 * Desktop-Native C-ABI bridge backed by `kphp_c_abi` (`kphp_extension_abi.h`).
 */
@OptIn(ExperimentalForeignApi::class)
actual object KphpNativeHostAbiBridge {
    private val registrarLock = KNodePlatformLock()
    private val exportedProviderRegistrars = LinkedHashMap<String, HostTableBackedRegistrar>()

    actual fun isNativeHostAbiSupported(): Boolean = true

    actual fun abiVersion(): Int = KPHP_EXTENSION_ABI_VERSION

    fun invokeNativeExtensionInit(
        extensionName: String,
        sourcePath: String,
        abiVersionSymbol: COpaquePointer?,
        initSymbol: COpaquePointer,
        shutdownSymbol: COpaquePointer?,
        registrar: KphpExtensionRegistrar,
        onLibraryClose: () -> Unit
    ): KphpLoadedExtension {
        var negotiatedVersion = KPHP_EXTENSION_ABI_VERSION
        if (abiVersionSymbol != null) {
            val versionFn: CPointer<CFunction<() -> Int>> = abiVersionSymbol.reinterpret()
            val reportedVersion = versionFn.invoke()
            KphpExtensionAbiVersion.requireCompatible(extensionName, reportedVersion)
            negotiatedVersion = reportedVersion
        }

        val arena = Arena()
        val regRef = StableRef.create(registrar)
        val table = arena.alloc<KphpHostAbiTable>()
        table.abi_version = negotiatedVersion
        table.host_registrar = regRef.asCPointer()
        table.register_constant_null = staticCFunction(::hostRegConstNull)
        table.register_constant_bool = staticCFunction(::hostRegConstBool)
        table.register_constant_int = staticCFunction(::hostRegConstInt)
        table.register_constant_float = staticCFunction(::hostRegConstFloat)
        table.register_constant_string = staticCFunction(::hostRegConstString)
        table.register_function = staticCFunction(::hostRegFunction)
        table.register_ini_default = staticCFunction(::hostRegIniDefault)
        table.log_message = staticCFunction(::hostLogMessage)
        table.set_last_error = staticCFunction(::hostSetLastError)
        table.alloc_return_string = staticCFunction(::hostAllocReturnString)
        table.register_function_with_effects = staticCFunction(::hostRegFunctionWithEffects)
        table.register_optimization_descriptor = staticCFunction(::hostRegOptimizationDescriptor)

        val initFn: KphpExtensionInitFn = initSymbol.reinterpret()
        val rc = initFn.invoke(table.ptr)
        if (rc != 0) {
            val errMsg = registrar.lastError
            regRef.dispose()
            arena.clear()
            onLibraryClose()
            throw KphpExtensionLoadException(
                "Native extension '$extensionName' initialization failed with code $rc" +
                    (if (errMsg != null) ": $errMsg" else "")
            )
        }

        val descriptor = registrar.registeredDescriptors[extensionName.lowercase()]
            ?: KphpExtensionDescriptor(name = extensionName)

        return KphpLoadedExtension(
            descriptor = descriptor,
            source = sourcePath
        ) {
            try {
                if (shutdownSymbol != null) {
                    val shutdownFn: KphpExtensionShutdownFn = shutdownSymbol.reinterpret()
                    shutdownFn.invoke()
                }
            } finally {
                regRef.dispose()
                arena.clear()
                onLibraryClose()
            }
        }
    }

    fun initProviderWithHostTable(abiPtr: COpaquePointer?, provider: KphpExtensionProvider): Int {
        if (abiPtr == null) return -1
        val copiedTable = CopiedHostAbiTable.from(abiPtr.reinterpret<KphpHostAbiTable>().pointed)
        if (!KphpExtensionAbiVersion.isCompatible(copiedTable.abiVersion)) {
            val errFn = copiedTable.setLastError
            if (errFn != null) {
                memScoped {
                    errFn.invoke(
                        copiedTable.hostRegistrar,
                        "ABI mismatch: expected ${KPHP_EXTENSION_ABI_VERSION}, got ${copiedTable.abiVersion}".cstr.ptr
                    )
                }
            }
            return -2
        }
        val hostRegistrar = HostTableBackedRegistrar(copiedTable)
        val key = provider.descriptor.name.lowercase()
        registrarLock.withLock {
            exportedProviderRegistrars[key] = hostRegistrar
        }
        return try {
            provider.register(hostRegistrar)
            0
        } catch (t: Throwable) {
            if (t is CancellationException || t is Error) throw t
            hostRegistrar.setLastError(t.message ?: "Extension registration failed")
            -3
        }
    }

    fun shutdownProvider(name: String) {
        val removed = registrarLock.withLock {
            exportedProviderRegistrars.remove(name.lowercase())
        }
        removed?.runShutdownHooks()
    }
}
