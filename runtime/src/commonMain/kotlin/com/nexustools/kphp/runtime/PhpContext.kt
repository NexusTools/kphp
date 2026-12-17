package com.nexustools.kphp.runtime

import com.nexustools.knode.modules.fs.KNodeFs
import com.nexustools.knode.runtime.KNodeProcess
import com.nexustools.kphp.runtime.stdlib.FileSystemStdlib
import kotlin.math.pow
import kotlin.math.truncate

/**
 * Isolated per-request PHP 8.5 execution context owning zero-copy [PhpOverlayMap] registries,
 * lazy superglobals & INI settings, parallel lightweight call-frame arrays for zero-allocation
 * dispatch and lazy stacktraces, output buffers, HTTP response state, error handlers,
 * [AutoCloseable] request scopes, and PHP operator / dispatch semantics.
 */
class PhpContext(
    val engine: PhpEngine,
    cwd: String = KNodeProcess.cwd(),
    val root: String = KNodeProcess.cwd(),
    env: Map<String, String> = KNodeProcess.env,
    superglobals: Superglobals? = null,
    errorReporting: Int = PhpError.E_ALL,
    iniOverrides: Map<String, String> = emptyMap(),
    hasServerResponseHandler: Boolean = false,
    private val stdoutSink: ((String) -> Unit)? = null,
    private val stderrSink: ((String) -> Unit)? = null,
    var fileExecutor: ((PhpContext, String) -> PhpValue)? = null,
    var codeExecutor: ((PhpContext, String, String) -> PhpValue)? = null
) : AutoCloseable {
    data class ErrorHandlerEntry(val handler: PhpValue, val levels: Int)

    var cwd: String = cwd
    val env: MutableMap<String, String> = PhpOverlayMap(env)
    val vars: LinkedHashMap<String, PhpReference> = LinkedHashMap()
    val constants: MutableMap<String, PhpValue> = PhpOverlayMap(engine.constants)
    val constantDefines: MutableMap<String, Boolean> = PhpOverlayMap(engine.defines)
    val constantOriginalNames: MutableMap<String, String> = PhpOverlayMap(engine.constantOriginalNames)
    val functions: MutableMap<String, PhpFunction> = PhpOverlayMap(engine.functions)
    val classes: MutableMap<String, PhpClassMeta> = PhpOverlayMap(engine.classes)
    val interfaces: MutableMap<String, PhpInterfaceMeta> = PhpOverlayMap(engine.interfaces)
    val traits: MutableMap<String, PhpTraitMeta> = PhpOverlayMap(engine.traits)
    val enums: MutableMap<String, PhpEnumMeta> = PhpOverlayMap(engine.enums)
    val staticVars: LinkedHashMap<String, PhpVariableCell> = LinkedHashMap()
    val internalVars: MutableMap<String, Any?> = PhpOverlayMap(engine.internalVars)

    private val superglobalsDelegate = lazy(LazyThreadSafetyMode.NONE) {
        superglobals ?: Superglobals(env = this.env)
    }
    val superglobals: Superglobals
        get() = superglobalsDelegate.value

    val outputBuffer: OutputBufferStack = OutputBufferStack()
    val response: PhpResponse = PhpResponse(hasServerResponseHandler = hasServerResponseHandler)

    private val iniDelegate = lazy(LazyThreadSafetyMode.NONE) {
        val mergedOverrides = if (engine.iniDefaults.isEmpty()) {
            iniOverrides
        } else if (iniOverrides.isEmpty()) {
            engine.iniDefaults
        } else {
            LinkedHashMap<String, String>(engine.iniDefaults.size + iniOverrides.size).apply {
                putAll(engine.iniDefaults)
                putAll(iniOverrides)
            }
        }
        PhpIniSettings(mergedOverrides).also { settings ->
            if (errorReporting != PhpError.E_ALL && !mergedOverrides.containsKey(PhpProtocolNames.ERROR_REPORTING)) {
                settings.setCanonical(PhpProtocolNames.ERROR_REPORTING, errorReporting.toString())
            }
        }
    }
    val ini: PhpIniSettings
        get() = iniDelegate.value

    val errorHandlerStack: MutableList<ErrorHandlerEntry> = mutableListOf()
    val exceptionHandlerStack: MutableList<PhpValue> = mutableListOf()
    var errorReportingLevel: Int = errorReporting
    var lastError: PhpValue.PhpArray? = null

    val includedFiles: LinkedHashSet<String> = LinkedHashSet()
    var currentFile: String = ""
    var currentDir: String = ""
    var currentLine: Int = 0
    var executionDepth: Int = 0
    var hasExited: Boolean = false
        private set
    var exitCode: Int = 0
        private set

    fun recordExit(signal: PhpExitSignal) {
        hasExited = true
        exitCode = signal.exitCode
    }

    // Pre-allocated parallel lightweight call-frame arrays (zero PhpScope allocation per call).
    var frameMeta: Array<PhpFrameMetadata?> = arrayOfNulls(64)
    var frameLines: IntArray = IntArray(64)
    var frameArgs: Array<Array<Any?>?> = arrayOfNulls(64)
    private var frameRawArgs: Array<List<PhpReference>?> = arrayOfNulls(64)
    var frameDepth: Int = 0

    private var frameFiles: Array<String?> = arrayOfNulls(64)
    private var frameCurrentClasses: Array<PhpClassMeta?> = arrayOfNulls(64)
    private var frameCalledClasses: Array<PhpClassMeta?> = arrayOfNulls(64)
    private var frameReceivers: Array<PhpValue.PhpObject?> = arrayOfNulls(64)
    private var frameScopes: Array<PhpScope?> = arrayOfNulls(64)
    private var frameIsScopePushed: BooleanArray = BooleanArray(64)

    val scopeStack: MutableList<PhpScope> = mutableListOf()
    val currentClassStack: MutableList<PhpClassMeta> = mutableListOf()
    val fiberStack: MutableList<PhpValue.PhpFiber> = mutableListOf()
    val shutdownFunctions: MutableList<Pair<PhpValue, List<PhpReference>>> = mutableListOf()
    val activeResources: LinkedHashMap<Int, PhpValue.PhpResource> = LinkedHashMap()
    val defaultStreamContextOptions: PhpValue.PhpArray = PhpValue.PhpArray()
    var phpInputBytes: ByteArray = ByteArray(0)
    var strtokSource: String? = null
    var strtokIndex: Int = 0

    private val cleanupTasks: MutableList<() -> Unit> = mutableListOf()
    private val requestScopes: MutableList<AutoCloseable> = mutableListOf()

    private var outBytes: ByteArray = ByteArray(1024)
    private var outLen: Int = 0
    private var cachedOutputText: String? = ""

    var outputText: String
        get() {
            var s = cachedOutputText
            if (s == null) {
                s = if (outLen == 0) "" else outBytes.decodeToString(0, outLen)
                cachedOutputText = s
            }
            return s
        }
        set(value) {
            outLen = 0
            cachedOutputText = value
            if (value.isNotEmpty()) {
                appendUtf8ToOutBytes(value)
            }
        }

    fun outputBytes(): ByteArray = if (outLen == 0) ByteArray(0) else outBytes.copyOf(outLen)

    val currentClass: PhpClassMeta?
        get() {
            val d = frameDepth
            if (d > 0) {
                var topIdx = d - 1
                val topCid = frameMeta[topIdx]?.canonicalId
                if ((topCid == "get_class" || topCid == "get_parent_class" || topCid == "get_called_class") && topIdx > 0) {
                    topIdx--
                }
                frameCurrentClasses[topIdx]?.let { return it }
                if (frameIsScopePushed[topIdx] && topIdx > 0) {
                    // Deopt scope frame inside a method inherits the active method frame's class.
                    val topName = frameMeta[topIdx]?.originalFunctionName
                    if (topName != null && topName == frameMeta[topIdx - 1]?.originalFunctionName) {
                        frameCurrentClasses[topIdx - 1]?.let { return it }
                    }
                }
                return null
            }
            return currentClassStack.lastOrNull() ?: scopeStack.lastOrNull()?.currentClass
        }

    val currentCalledClass: PhpClassMeta?
        get() {
            val d = frameDepth
            if (d > 0) {
                var topIdx = d - 1
                val topCid = frameMeta[topIdx]?.canonicalId
                if ((topCid == "get_called_class" || topCid == "get_class" || topCid == "get_parent_class") && topIdx > 0) {
                    topIdx--
                }
                frameCalledClasses[topIdx]?.let { return it }
                if (frameIsScopePushed[topIdx] && topIdx > 0) {
                    val topName = frameMeta[topIdx]?.originalFunctionName
                    if (topName != null && topName == frameMeta[topIdx - 1]?.originalFunctionName) {
                        frameCalledClasses[topIdx - 1]?.let { return it }
                    }
                }
                return frameCurrentClasses[topIdx]
            }
            return currentClassStack.lastOrNull() ?: scopeStack.lastOrNull()?.calledClass
        }

    val currentClassName: String
        get() = currentClass?.originalName ?: ""

    val currentParentClassName: String
        get() = currentClass?.parentClass?.originalName ?: ""

    init {
        if (superglobals != null && superglobals.hasArgv()) {
            val argvVal = superglobals.rawArgv()
            if (argvVal is PhpValue.PhpArray) {
                vars["argv"] = PhpVariableCell(argvVal)
                vars["argc"] = PhpVariableCell(PhpValue.PhpInt.of(argvVal.size))
            }
        }
    }

    // --- Value & Reference Helpers ---

    fun toLiteral(value: PhpValue): PhpReference = PhpLiteralCell(value)

    fun toVal(value: Any?): PhpValue = when (value) {
        null -> PhpValue.PhpNull
        is PhpValue -> value
        is PhpReference -> value.get()
        else -> PhpValue.fromAny(value)
    }

    fun str(value: PhpValue): String = value.toPhpString(this)

    fun isTruthy(value: PhpValue): Boolean = value.isTruthy()

    // --- Lightweight Frame & Scope Management ---

    fun pushLightweightFrame(
        meta: PhpFrameMetadata,
        line: Int = currentLine,
        args: Array<Any?>? = null,
        currentClass: PhpClassMeta? = null,
        calledClass: PhpClassMeta? = currentClass,
        targetObject: PhpValue.PhpObject? = null
    ) {
        val d = frameDepth
        if (d >= frameMeta.size) {
            growFrameArrays(d * 2)
        }
        frameMeta[d] = meta
        frameLines[d] = line
        frameArgs[d] = args
        frameRawArgs[d] = null
        frameFiles[d] = currentFile
        frameCurrentClasses[d] = currentClass
        frameCalledClasses[d] = calledClass
        frameReceivers[d] = targetObject
        frameScopes[d] = null
        frameIsScopePushed[d] = false
        frameDepth = d + 1
    }

    internal fun pushLightweightFrameDeferred(
        meta: PhpFrameMetadata,
        line: Int = currentLine,
        rawArgs: List<PhpReference>? = null,
        currentClass: PhpClassMeta? = null,
        calledClass: PhpClassMeta? = currentClass,
        targetObject: PhpValue.PhpObject? = null
    ) {
        val d = frameDepth
        if (d >= frameMeta.size) {
            growFrameArrays(d * 2)
        }
        frameMeta[d] = meta
        frameLines[d] = line
        frameArgs[d] = null
        frameRawArgs[d] = rawArgs
        frameFiles[d] = currentFile
        frameCurrentClasses[d] = currentClass
        frameCalledClasses[d] = calledClass
        frameReceivers[d] = targetObject
        frameScopes[d] = null
        frameIsScopePushed[d] = false
        frameDepth = d + 1
    }

    fun popLightweightFrame() {
        val d = frameDepth
        if (d <= 0) return
        val idx = d - 1
        frameMeta[idx] = null
        frameArgs[idx] = null
        frameRawArgs[idx] = null
        frameFiles[idx] = null
        frameCurrentClasses[idx] = null
        frameCalledClasses[idx] = null
        frameReceivers[idx] = null
        frameScopes[idx] = null
        frameIsScopePushed[idx] = false
        frameDepth = idx
    }

    private fun growFrameArrays(newCap: Int) {
        frameMeta = frameMeta.copyOf(newCap)
        frameLines = frameLines.copyOf(newCap)
        frameArgs = frameArgs.copyOf(newCap)
        frameRawArgs = frameRawArgs.copyOf(newCap)
        frameFiles = frameFiles.copyOf(newCap)
        frameCurrentClasses = frameCurrentClasses.copyOf(newCap)
        frameCalledClasses = frameCalledClasses.copyOf(newCap)
        frameReceivers = frameReceivers.copyOf(newCap)
        frameScopes = frameScopes.copyOf(newCap)
        frameIsScopePushed = frameIsScopePushed.copyOf(newCap)
    }

    fun pushScope(
        functionName: String = "{main}",
        file: String = currentFile,
        line: Int = currentLine,
        currentClass: PhpClassMeta? = null,
        calledClass: PhpClassMeta? = currentClass,
        callType: String? = null,
        targetObject: PhpValue.PhpObject? = null,
        args: List<PhpReference> = emptyList(),
        argOffset: Int = 0
    ): PhpScope {
        val scope = PhpScope(
            functionName = functionName,
            file = file,
            line = line,
            currentClass = currentClass,
            calledClass = calledClass,
            callType = callType,
            targetObject = targetObject,
            rawArgs = args,
            argOffset = argOffset
        )
        scopeStack.add(scope)
        if (currentClass != null) {
            currentClassStack.add(currentClass)
        }
        val d = frameDepth
        if (d >= frameMeta.size) {
            growFrameArrays(d * 2)
        }
        val clsName = currentClass?.originalClassName ?: ""
        val nsName = currentClass?.originalNamespace ?: ""
        frameMeta[d] = PhpFrameMetadata(
            canonicalId = if (clsName.isEmpty()) PhpIdentifiers.normalizeRegistryName(functionName)
            else "${currentClass?.registryName}::${PhpIdentifiers.toLowercaseAsciiIfNeeded(functionName)}",
            originalClassName = clsName,
            originalFunctionName = functionName,
            originalNamespace = nsName,
            filePath = file,
            callKind = callType ?: "->"
        )
        frameLines[d] = line
        frameArgs[d] = null
        frameRawArgs[d] = if (scope.callArgs.isEmpty()) null else scope.callArgs
        frameFiles[d] = file
        frameCurrentClasses[d] = currentClass
        frameCalledClasses[d] = calledClass
        frameReceivers[d] = targetObject
        frameScopes[d] = scope
        frameIsScopePushed[d] = true
        frameDepth = d + 1
        return scope
    }

    fun popScope() {
        if (scopeStack.isNotEmpty()) {
            val popped = scopeStack.removeAt(scopeStack.lastIndex)
            if (popped.currentClass != null && currentClassStack.isNotEmpty()) {
                currentClassStack.removeAt(currentClassStack.lastIndex)
            }
            while (frameDepth > 0) {
                val topIsTarget = frameScopes[frameDepth - 1] === popped
                popLightweightFrame()
                if (topIsTarget) break
            }
        }
    }

    fun currentScope(): PhpScope? {
        val d = frameDepth
        if (d > 0) {
            val idx = d - 1
            frameScopes[idx]?.let { return it }
            val rec = frameReceivers[idx]
            val curCls = frameCurrentClasses[idx]
            val calledCls = frameCalledClasses[idx]
            if (rec != null || curCls != null || calledCls != null) {
                val meta = frameMeta[idx]
                val lazyScope = PhpScope(
                    functionName = meta?.originalFunctionName ?: "{main}",
                    file = frameFiles[idx] ?: currentFile,
                    line = frameLines[idx],
                    currentClass = curCls,
                    calledClass = calledCls,
                    callType = meta?.callKind,
                    targetObject = rec
                )
                frameScopes[idx] = lazyScope
                return lazyScope
            }
            return null
        }
        return scopeStack.lastOrNull()
    }

    fun callerScope(): PhpScope? {
        val d = frameDepth
        if (d >= 2) {
            return frameScopes[d - 2]
        }
        return if (scopeStack.size >= 2) scopeStack[scopeStack.size - 2] else null
    }

    private fun frameArgsForSlot(slot: Int, fallbackScope: PhpScope?): List<PhpValue> {
        if (slot >= 0) {
            val scope = frameScopes[slot]
            if (scope != null && scope.callArgs.isNotEmpty()) {
                return scope.callArgs.map { it.get() }
            }
            frameRawArgs[slot]?.let { raw ->
                return if (raw.isEmpty()) emptyList() else raw.map { it.get() }
            }
            frameArgs[slot]?.let { arr ->
                return List(arr.size) { toVal(arr[it]) }
            }
        }
        return fallbackScope?.callArgs?.map { it.get() } ?: emptyList()
    }

    private fun frameArgCountForSlot(slot: Int, fallbackScope: PhpScope?): Int {
        if (slot >= 0) {
            val scope = frameScopes[slot]
            if (scope != null && scope.callArgs.isNotEmpty()) return scope.callArgs.size
            frameRawArgs[slot]?.let { return it.size }
            frameArgs[slot]?.let { return it.size }
        }
        return fallbackScope?.callArgs?.size ?: 0
    }

    private fun frameArgForSlot(slot: Int, index: Int, fallbackScope: PhpScope?): PhpValue? {
        if (slot >= 0) {
            val scope = frameScopes[slot]
            if (scope != null && scope.callArgs.isNotEmpty()) {
                return if (index in scope.callArgs.indices) scope.callArgs[index].get() else null
            }
            frameRawArgs[slot]?.let { raw ->
                return if (index in raw.indices) raw[index].get() else null
            }
            frameArgs[slot]?.let { arr ->
                return if (index in arr.indices) toVal(arr[index]) else null
            }
        }
        val args = fallbackScope?.callArgs ?: return null
        return if (index in args.indices) args[index].get() else null
    }

    fun getCurrentFunctionArgs(): List<PhpValue> {
        val d = frameDepth
        return frameArgsForSlot(if (d > 0) d - 1 else -1, scopeStack.lastOrNull())
    }

    fun getCurrentFunctionArgCount(): Int {
        val d = frameDepth
        return frameArgCountForSlot(if (d > 0) d - 1 else -1, scopeStack.lastOrNull())
    }

    fun getCurrentFunctionArg(index: Int): PhpValue? {
        val d = frameDepth
        return frameArgForSlot(if (d > 0) d - 1 else -1, index, scopeStack.lastOrNull())
    }

    fun getCallerFunctionArgs(): List<PhpValue> {
        val d = frameDepth
        return frameArgsForSlot(if (d >= 2) d - 2 else -1, callerScope())
    }

    fun getCallerFunctionArgCount(): Int {
        val d = frameDepth
        return frameArgCountForSlot(if (d >= 2) d - 2 else -1, callerScope())
    }

    fun getCallerFunctionArg(index: Int): PhpValue? {
        val d = frameDepth
        return frameArgForSlot(if (d >= 2) d - 2 else -1, index, callerScope())
    }

    private fun bindSuperglobalCell(name: String): PhpReference {
        val arr = when (name) {
            "_GET" -> superglobals.getArray
            "_POST" -> superglobals.postArray
            "_SERVER" -> superglobals.serverArray
            "_COOKIE" -> superglobals.cookieArray
            "_FILES" -> superglobals.filesArray
            "_ENV" -> superglobals.envArray
            "_REQUEST" -> superglobals.requestArray
            "_SESSION" -> superglobals.sessionArray
            else -> PhpValue.PhpArray()
        }
        return vars.getOrPut(name) { PhpVariableCell(arr) }
    }

    private fun ensureArgvBoundIfPresent() {
        if (!vars.containsKey("argv") && superglobals.hasArgv()) {
            val argvVal = superglobals.rawArgv()
            if (argvVal is PhpValue.PhpArray) {
                vars["argv"] = PhpVariableCell(argvVal)
                vars["argc"] = PhpVariableCell(PhpValue.PhpInt.of(argvVal.size))
            }
        }
    }

    fun hasCallerVar(name: String): Boolean {
        if (name == "GLOBALS") return true
        if (isSuperglobalName(name)) return true
        if (name == "argv" || name == "argc") ensureArgvBoundIfPresent()
        val caller = callerScope()
        if (caller != null && !caller.isGlobalBound(name)) {
            val cell = caller.getVarOrNull(name) ?: return false
            return cell.get() !is PhpValue.PhpNull
        }
        val cell = vars[name] ?: return false
        return cell.get() !is PhpValue.PhpNull
    }

    fun getCallerVar(name: String): PhpValue {
        if (name == "GLOBALS") return getGlobalsArray()
        if (isSuperglobalName(name)) return bindSuperglobalCell(name).get()
        if (name == "argv" || name == "argc") ensureArgvBoundIfPresent()
        val caller = callerScope()
        if (caller != null && !caller.isGlobalBound(name)) {
            return caller.getVarOrNull(name)?.get() ?: PhpValue.PhpNull
        }
        return vars[name]?.get() ?: PhpValue.PhpNull
    }

    fun setCallerVar(name: String, value: PhpValue): PhpValue {
        if (name == "_GET" && value is PhpValue.PhpArray) superglobals.getArray.replaceAllEntries(value.entriesList())
        if (isSuperglobalName(name)) {
            val cell = if (name == "GLOBALS") PhpVariableCell(getGlobalsArray()) else bindSuperglobalCell(name)
            return cell.set(value)
        }
        val caller = callerScope()
        val cell = if (caller != null && !caller.isGlobalBound(name)) {
            caller.vars.getOrPut(name) { PhpVariableCell(PhpValue.PhpNull) }
        } else {
            vars.getOrPut(name) { PhpVariableCell(PhpValue.PhpNull) }
        }
        return cell.set(value)
    }

    fun setCallerVarRef(name: String, ref: PhpReference) {
        val caller = callerScope()
        if (caller != null && !isSuperglobalName(name) && !caller.isGlobalBound(name)) {
            caller.vars[name] = ref
        } else {
            vars[name] = ref
        }
    }

    private fun isSuperglobalName(name: String): Boolean = when (name) {
        "_GET", "_POST", "_SERVER", "_COOKIE", "_FILES", "_ENV", "_REQUEST", "_SESSION", "GLOBALS" -> true
        else -> false
    }

    fun getGlobalsArray(): PhpValue.PhpArray {
        bindSuperglobalCell("_GET")
        bindSuperglobalCell("_POST")
        bindSuperglobalCell("_SERVER")
        bindSuperglobalCell("_COOKIE")
        bindSuperglobalCell("_FILES")
        bindSuperglobalCell("_ENV")
        bindSuperglobalCell("_REQUEST")
        bindSuperglobalCell("_SESSION")
        ensureArgvBoundIfPresent()
        val arr = PhpValue.PhpArray(vars.size)
        for ((k, cell) in vars) {
            if (k == "GLOBALS") continue
            arr.setRef(PhpValue.PhpArray.normalizeStringKey(k), cell)
        }
        return arr
    }

    private fun activeVarScope(): PhpScope? {
        val d = frameDepth
        if (d > 0) return frameScopes[d - 1]
        return scopeStack.lastOrNull()
    }

    fun getVarRef(name: String): PhpReference {
        if (isSuperglobalName(name)) {
            if (name == "GLOBALS") {
                return PhpVariableCell(getGlobalsArray())
            }
            return bindSuperglobalCell(name)
        }
        if (name == "argv" || name == "argc") ensureArgvBoundIfPresent()
        val top = activeVarScope()
        if (top != null && !top.isGlobalBound(name)) {
            return top.vars.getOrPut(name) { PhpVariableCell(PhpValue.PhpNull) }
        }
        return vars.getOrPut(name) { PhpVariableCell(PhpValue.PhpNull) }
    }

    fun getVar(name: String): PhpValue {
        if (name == "GLOBALS") return getGlobalsArray()
        if (isSuperglobalName(name)) return bindSuperglobalCell(name).get()
        if (name == "argv" || name == "argc") ensureArgvBoundIfPresent()
        val top = activeVarScope()
        if (top != null && !top.isGlobalBound(name)) {
            return top.getVarOrNull(name)?.get() ?: PhpValue.PhpNull
        }
        return vars[name]?.get() ?: PhpValue.PhpNull
    }

    fun hasVar(name: String): Boolean {
        if (name == "GLOBALS") return true
        if (isSuperglobalName(name)) return true
        if (name == "argv" || name == "argc") ensureArgvBoundIfPresent()
        val top = activeVarScope()
        if (top != null && !top.isGlobalBound(name)) {
            val cell = top.getVarOrNull(name) ?: return false
            return cell.get() !is PhpValue.PhpNull
        }
        val cell = vars[name] ?: return false
        return cell.get() !is PhpValue.PhpNull
    }

    fun setVar(name: String, value: PhpValue): PhpValue {
        if (name == "_GET" && value is PhpValue.PhpArray) superglobals.getArray.replaceAllEntries(value.entriesList())
        val cell = getVarRef(name)
        return cell.set(value)
    }

    fun setVarRef(name: String, ref: PhpReference) {
        val top = activeVarScope()
        if (top != null && !isSuperglobalName(name) && !top.isGlobalBound(name)) {
            top.vars[name] = ref
        } else {
            vars[name] = ref
        }
    }

    fun bindGlobal(name: String): PhpReference {
        val globalCell = if (isSuperglobalName(name)) bindSuperglobalCell(name) else vars.getOrPut(name) { PhpVariableCell(PhpValue.PhpNull) }
        val top = activeVarScope()
        if (top != null) {
            top.globalBindings.add(name)
            top.vars[name] = globalCell
        }
        return globalCell
    }

    fun unsetVar(name: String) {
        val top = activeVarScope()
        if (top != null && !isSuperglobalName(name) && !top.isGlobalBound(name)) {
            top.removeVar(name)
        } else {
            vars.remove(name)
        }
    }

    fun initStaticVar(scopeKey: String, name: String, initialValue: PhpValue): PhpVariableCell {
        val fullKey = "$scopeKey:$name"
        val cell = staticVars.getOrPut(fullKey) { PhpVariableCell(initialValue) }
        val top = activeVarScope()
        if (top != null) {
            top.staticBindings.add(fullKey)
            top.vars[name] = cell
        }
        return cell
    }

    fun bindArg(name: String, ref: PhpReference?, byReference: Boolean = false, defaultValue: PhpValue = PhpValue.PhpNull): PhpReference {
        val cell = if (byReference && ref != null) {
            ref
        } else {
            PhpVariableCell(ref?.get() ?: defaultValue)
        }
        val top = activeVarScope()
        if (top != null && !top.isGlobalBound(name)) {
            top.vars[name] = cell
        } else {
            vars[name] = cell
        }
        return cell
    }

    // --- Constants (PHP 8 Exact Case-Sensitive Short Name + Lowercase Namespace Prefix) ---

    fun getConstantCanonical(canonicalName: String): PhpValue? = constants[canonicalName]

    fun getConstant(name: String): PhpValue? =
        constants[PhpIdentifiers.normalizeConstantName(name)]

    fun hasConstantCanonical(canonicalName: String): Boolean {
        if (canonicalName.isEmpty()) return false
        return constants.containsKey(canonicalName) || constantDefines[canonicalName] == true
    }

    fun hasConstant(name: String): Boolean =
        hasConstantCanonical(PhpIdentifiers.normalizeConstantName(name))

    fun defineConstant(name: String, value: PhpValue): Boolean {
        val canonical = PhpIdentifiers.normalizeConstantName(name)
        if (canonical.isEmpty()) return false
        if (hasConstantCanonical(canonical)) {
            triggerError("Constant $canonical already defined", PhpError.E_WARNING)
            return false
        }
        constants[canonical] = value
        constantDefines[canonical] = true
        constantOriginalNames[canonical] = PhpIdentifiers.normalizeQualifiedName(name)
        return true
    }

    // --- PHP Operators (Allocation-Free Numeric Fast Paths) ---

    fun add(left: PhpValue, right: PhpValue): PhpValue {
        if (left is PhpValue.PhpInt && right is PhpValue.PhpInt) {
            return PhpValue.PhpInt.of(left.value + right.value)
        }
        if (left is PhpValue.PhpFloat && right is PhpValue.PhpFloat) {
            return PhpValue.PhpFloat(left.value + right.value)
        }
        if (left is PhpValue.PhpArray && right is PhpValue.PhpArray) {
            val result = left.copyDetached()
            right.forEachEntry { k, v ->
                if (!result.containsKey(k)) {
                    result[k] = v
                }
            }
            return result
        }
        if (left is PhpValue.PhpArray || right is PhpValue.PhpArray) {
            throw PhpTypeError("Unsupported operand types: ${getDebugType(left)} + ${getDebugType(right)}")
        }
        return withNumericOperands(left, right) { isFloat, li, ld, ri, rd ->
            if (isFloat) PhpValue.PhpFloat(ld + rd) else PhpValue.PhpInt.of(li + ri)
        }
    }

    fun subtract(left: PhpValue, right: PhpValue): PhpValue {
        if (left is PhpValue.PhpInt && right is PhpValue.PhpInt) {
            return PhpValue.PhpInt.of(left.value - right.value)
        }
        if (left is PhpValue.PhpFloat && right is PhpValue.PhpFloat) {
            return PhpValue.PhpFloat(left.value - right.value)
        }
        return withNumericOperands(left, right) { isFloat, li, ld, ri, rd ->
            if (isFloat) PhpValue.PhpFloat(ld - rd) else PhpValue.PhpInt.of(li - ri)
        }
    }

    fun multiply(left: PhpValue, right: PhpValue): PhpValue {
        if (left is PhpValue.PhpInt && right is PhpValue.PhpInt) {
            return PhpValue.PhpInt.of(left.value * right.value)
        }
        if (left is PhpValue.PhpFloat && right is PhpValue.PhpFloat) {
            return PhpValue.PhpFloat(left.value * right.value)
        }
        return withNumericOperands(left, right) { isFloat, li, ld, ri, rd ->
            if (isFloat) PhpValue.PhpFloat(ld * rd) else PhpValue.PhpInt.of(li * ri)
        }
    }

    fun divide(left: PhpValue, right: PhpValue): PhpValue {
        if (left is PhpValue.PhpInt && right is PhpValue.PhpInt) {
            val r = right.value
            if (r == 0L) throw PhpError("Division by zero", phpFile = currentFile, phpLine = currentLine)
            val l = left.value
            if (l % r == 0L) {
                if (l == Long.MIN_VALUE && r == -1L) {
                    return PhpValue.PhpFloat(l.toDouble() / r.toDouble())
                }
                return PhpValue.PhpInt.of(l / r)
            }
            return PhpValue.PhpFloat(l.toDouble() / r.toDouble())
        }
        return withNumericOperands(left, right) { isFloat, li, ld, ri, rd ->
            val rZero = if (isFloat && right !is PhpValue.PhpInt) rd == 0.0 else (right is PhpValue.PhpInt && ri == 0L) || rd == 0.0
            if (rZero) {
                throw PhpError("Division by zero", phpFile = currentFile, phpLine = currentLine)
            }
            if (!isFloat && li % ri == 0L) {
                if (li == Long.MIN_VALUE && ri == -1L) {
                    PhpValue.PhpFloat(li.toDouble() / ri.toDouble())
                } else {
                    PhpValue.PhpInt.of(li / ri)
                }
            } else {
                PhpValue.PhpFloat(ld / rd)
            }
        }
    }

    fun modulo(left: PhpValue, right: PhpValue): PhpValue {
        val r = right.toPhpInt()
        if (r == 0L) {
            throw PhpError("Modulo by zero", phpFile = currentFile, phpLine = currentLine)
        }
        val l = left.toPhpInt()
        if (l == Long.MIN_VALUE && r == -1L) return PhpValue.PhpInt.ZERO
        return PhpValue.PhpInt.of(l % r)
    }

    fun pow(left: PhpValue, right: PhpValue): PhpValue {
        if (left is PhpValue.PhpInt && right is PhpValue.PhpInt && right.value >= 0L) {
            val d = left.value.toDouble().pow(right.value.toDouble())
            if (d >= Long.MIN_VALUE.toDouble() && d <= Long.MAX_VALUE.toDouble() && truncate(d) == d) {
                return PhpValue.PhpInt.of(d.toLong())
            }
            return PhpValue.PhpFloat(d)
        }
        return withNumericOperands(left, right) { isFloat, li, ld, ri, rd ->
            if (!isFloat && ri >= 0L) {
                val d = li.toDouble().pow(ri.toDouble())
                if (d >= Long.MIN_VALUE.toDouble() && d <= Long.MAX_VALUE.toDouble() && truncate(d) == d) {
                    PhpValue.PhpInt.of(d.toLong())
                } else {
                    PhpValue.PhpFloat(d)
                }
            } else {
                PhpValue.PhpFloat(ld.pow(rd))
            }
        }
    }

    fun concat(left: PhpValue, right: PhpValue): PhpValue.PhpString {
        val lb = if (left is PhpValue.PhpString) left.rawBytesUnsafe() else left.toPhpString(this).encodeToByteArray()
        val rb = if (right is PhpValue.PhpString) right.rawBytesUnsafe() else right.toPhpString(this).encodeToByteArray()
        if (lb.isEmpty()) return if (right is PhpValue.PhpString) right else PhpValue.PhpString.fromPreencodedBytes(rb, precomputeMetadata = false)
        if (rb.isEmpty()) return if (left is PhpValue.PhpString) left else PhpValue.PhpString.fromPreencodedBytes(lb, precomputeMetadata = false)
        val combined = ByteArray(lb.size + rb.size)
        lb.copyInto(combined, 0)
        rb.copyInto(combined, lb.size)
        return PhpValue.PhpString.fromPreencodedBytes(combined, precomputeMetadata = false)
    }

    fun equals(left: PhpValue, right: PhpValue): Boolean = left.looseEquals(right)

    fun notEquals(left: PhpValue, right: PhpValue): Boolean = !left.looseEquals(right)

    fun identical(left: PhpValue, right: PhpValue): Boolean = left.strictEquals(right)

    fun notIdentical(left: PhpValue, right: PhpValue): Boolean = !left.strictEquals(right)

    fun spaceship(left: PhpValue, right: PhpValue): Int = left.phpCompare(right)

    fun lessThan(left: PhpValue, right: PhpValue): Boolean = left.phpCompare(right) < 0

    fun lessOrEqual(left: PhpValue, right: PhpValue): Boolean = left.phpCompare(right) <= 0

    fun greaterThan(left: PhpValue, right: PhpValue): Boolean = left.phpCompare(right) > 0

    fun greaterOrEqual(left: PhpValue, right: PhpValue): Boolean = left.phpCompare(right) >= 0

    fun isset(vararg getters: () -> PhpValue): Boolean {
        for (getter in getters) {
            val value = try {
                getter()
            } catch (_: PhpWarning) {
                return false
            } catch (_: PhpNotice) {
                return false
            }
            if (value is PhpValue.PhpNull) return false
        }
        return true
    }

    fun empty(getter: () -> PhpValue): Boolean {
        val value = try {
            getter()
        } catch (_: PhpWarning) {
            return true
        } catch (_: PhpNotice) {
            return true
        }
        return !value.isTruthy()
    }

    // --- Property & Method Dispatch ---

    fun getProperty(target: PhpValue, propName: String): PhpValue {
        val clean = if (propName.startsWith('$')) propName.substring(1) else propName
        if (target is PhpValue.PhpNull) {
            triggerError("Attempt to read property \"$clean\" on null", PhpError.E_WARNING)
            return PhpValue.PhpNull
        }
        if (target !is PhpValue.PhpObject) {
            triggerError("Attempt to read property \"$clean\" on ${getDebugType(target)}", PhpError.E_WARNING)
            return PhpValue.PhpNull
        }
        val meta = target.classMeta.properties[clean]
        if (meta?.getHook != null) {
            return meta.getHook.invoke(this, target)
        }
        val direct = target.readPropertyRaw(clean)
        if (direct != null) {
            return direct
        }
        if (target.classMeta.hasMagicGet && !target.isGettingProperty(clean)) {
            target.gettingProperties.add(clean)
            try {
                val __get = target.classMeta.getMethodCanonical(PhpProtocolNames.GET)
                if (__get?.invoker != null) {
                    return __get.invoker.invoke(this, target, listOf(PhpLiteralCell(PhpValue.PhpString.fromString(clean))))
                }
            } finally {
                target.gettingProperties.remove(clean)
            }
        }
        triggerError("Undefined property: ${target.classMeta.name}::\$$clean", PhpError.E_WARNING)
        return PhpValue.PhpNull
    }

    fun setProperty(target: PhpValue, propName: String, value: PhpValue): PhpValue {
        val clean = if (propName.startsWith('$')) propName.substring(1) else propName
        if (target is PhpValue.PhpNull) {
            triggerError("Attempt to assign property \"$clean\" on null", PhpError.E_WARNING)
            return value
        }
        if (target !is PhpValue.PhpObject) {
            triggerError("Attempt to assign property \"$clean\" on ${getDebugType(target)}", PhpError.E_WARNING)
            return value
        }
        val meta = target.classMeta.properties[clean]
        if (meta?.setHook != null) {
            meta.setHook.invoke(this, target, value)
            return value
        }
        if (target.hasProperty(clean) || meta != null) {
            target.writePropertyRaw(clean, value)
            return value
        }
        if (target.classMeta.hasMagicSet && !target.isSettingProperty(clean)) {
            target.settingProperties.add(clean)
            try {
                val __set = target.classMeta.getMethodCanonical(PhpProtocolNames.SET)
                if (__set?.invoker != null) {
                    __set.invoker.invoke(
                        this,
                        target,
                        listOf(
                            PhpLiteralCell(PhpValue.PhpString.fromString(clean)),
                            PhpLiteralCell(value)
                        )
                    )
                    return value
                }
            } finally {
                target.settingProperties.remove(clean)
            }
        }
        target.writePropertyRaw(clean, value)
        return value
    }

    fun issetProperty(target: PhpValue, propName: String): Boolean {
        val clean = if (propName.startsWith('$')) propName.substring(1) else propName
        if (target !is PhpValue.PhpObject) return false
        val direct = target.readPropertyRaw(clean)
        if (direct != null) return direct !is PhpValue.PhpNull
        if (target.classMeta.hasMagicIsset) {
            val m = target.classMeta.getMethodCanonical(PhpProtocolNames.ISSET)
            if (m?.invoker != null) {
                return m.invoker.invoke(this, target, listOf(PhpLiteralCell(PhpValue.PhpString.fromString(clean)))).isTruthy()
            }
        }
        return false
    }

    fun unsetProperty(target: PhpValue, propName: String) {
        val clean = if (propName.startsWith('$')) propName.substring(1) else propName
        if (target !is PhpValue.PhpObject) return
        if (target.hasProperty(clean)) {
            target.deletePropertyRaw(clean)
            return
        }
        if (target.classMeta.hasMagicUnset) {
            val m = target.classMeta.getMethodCanonical(PhpProtocolNames.UNSET)
            m?.invoker?.invoke(this, target, listOf(PhpLiteralCell(PhpValue.PhpString.fromString(clean))))
        }
    }

    fun getPropertyRef(target: PhpReference, propName: String): PhpReference {
        val obj = target.get()
        val clean = if (propName.startsWith('$')) propName.substring(1) else propName
        if (obj is PhpValue.PhpObject && (obj.hasProperty(clean) || obj.classMeta.properties.containsKey(clean))) {
            return obj.getOrCreatePropertyCell(clean)
        }
        return PhpPropertyRef(this, target, clean)
    }

    /**
     * Dispatches an instance method call using a pre-lowercased [canonicalMethodName]
     * and zero-allocation lightweight stack frames.
     */
    fun callMethodCanonical(
        receiver: PhpValue,
        canonicalMethodName: String,
        args: List<PhpReference> = emptyList(),
        originalMethodName: String = canonicalMethodName
    ): PhpValue {
        if (receiver is PhpValue.PhpFiber) {
            val fiberClass = classes[PhpProtocolNames.FIBER]
            val meta = fiberClass?.getMethodCanonical(canonicalMethodName)
            if (meta?.invoker != null) {
                val wrapper = PhpValue.PhpObject(fiberClass, this, receiver)
                return meta.invoker.invoke(this, wrapper, args)
            }
        }
        if (receiver is PhpValue.PhpEnumCase) {
            val enumMeta = receiver.enumMeta
            val methodMeta = enumMeta.getMethodCanonical(canonicalMethodName)
                ?: throw PhpFatalError("Call to undefined method ${enumMeta.name}::$originalMethodName()")
            val invoker = methodMeta.invoker
                ?: throw PhpFatalError("Cannot call abstract method ${enumMeta.name}::${methodMeta.name}()")
            val enumClassMeta = enumMeta.asClassMeta()
            val wrapper = PhpValue.PhpObject(enumClassMeta, this, receiver).apply {
                writePropertyRaw("name", PhpValue.PhpString.fromString(receiver.caseName))
                receiver.backingValue?.let { writePropertyRaw("value", it) }
            }
            pushLightweightFrameDeferred(
                meta = methodMeta.frameMetadata,
                line = currentLine,
                rawArgs = if (args.isEmpty()) null else args,
                currentClass = enumClassMeta,
                calledClass = enumClassMeta,
                targetObject = wrapper
            )
            return withActiveContext {
                try {
                    invoker.invoke(this, wrapper, args)
                } finally {
                    popLightweightFrame()
                }
            }
        }
        if (receiver !is PhpValue.PhpObject) {
            throw PhpFatalError("Call to a member function $originalMethodName() on ${getDebugType(receiver)}")
        }
        val methodMeta = receiver.classMeta.getMethodCanonical(canonicalMethodName)
        if (methodMeta?.invoker != null) {
            val declaringCls = if (methodMeta.declaringClassName.isNotEmpty() &&
                methodMeta.declaringClassName != receiver.classMeta.name
            ) {
                tryResolveClass(methodMeta.declaringClassName) ?: receiver.classMeta
            } else {
                receiver.classMeta
            }
            pushLightweightFrameDeferred(
                meta = methodMeta.frameMetadata,
                line = currentLine,
                rawArgs = if (args.isEmpty()) null else args,
                currentClass = declaringCls,
                calledClass = receiver.classMeta,
                targetObject = if (methodMeta.isStatic) null else receiver
            )
            return withActiveContext {
                try {
                    methodMeta.invoker.invoke(this, receiver, args)
                } finally {
                    popLightweightFrame()
                }
            }
        }
        if (receiver.classMeta.hasMagicCall) {
            val magic = receiver.classMeta.getMethodCanonical(PhpProtocolNames.CALL)
            if (magic?.invoker != null) {
                val argsArr = PhpValue.PhpArray(args.size)
                for (a in args) argsArr.append(a.get())
                pushLightweightFrameDeferred(
                    meta = magic.frameMetadata,
                    line = currentLine,
                    rawArgs = if (args.isEmpty()) null else args,
                    currentClass = receiver.classMeta,
                    calledClass = receiver.classMeta,
                    targetObject = receiver
                )
                return withActiveContext {
                    try {
                        magic.invoker.invoke(
                            this,
                            receiver,
                            listOf(PhpLiteralCell(PhpValue.PhpString.fromString(originalMethodName)), PhpLiteralCell(argsArr))
                        )
                    } finally {
                        popLightweightFrame()
                    }
                }
            }
        }
        throw PhpFatalError("Call to undefined method ${receiver.classMeta.name}::$originalMethodName()")
    }

    fun callMethod(receiver: PhpValue, methodName: String, args: List<PhpReference> = emptyList()): PhpValue {
        val lower = PhpIdentifiers.toLowercaseAsciiIfNeeded(methodName)
        return callMethodCanonical(receiver, lower, args, methodName)
    }

    /**
     * Dispatches a static method call using pre-canonicalized [canonicalClassName] and
     * [canonicalMethodName] with zero runtime case-folding.
     */
    fun callStaticMethodCanonical(
        canonicalClassName: String,
        canonicalMethodName: String,
        args: List<PhpReference> = emptyList(),
        originalClassName: String = canonicalClassName,
        originalMethodName: String = canonicalMethodName
    ): PhpValue {
        val enumMeta = enums[canonicalClassName]
        if (enumMeta != null) {
            when (canonicalMethodName) {
                PhpProtocolNames.CASES -> return enumMeta.casesArray()
                PhpProtocolNames.FROM -> return enumMeta.from(args.firstOrNull()?.get() ?: PhpValue.PhpNull)
                PhpProtocolNames.TRY_FROM -> return enumMeta.tryFrom(args.firstOrNull()?.get() ?: PhpValue.PhpNull) ?: PhpValue.PhpNull
                else -> {
                    val m = enumMeta.getMethodCanonical(canonicalMethodName)
                    if (m?.invoker != null) {
                        val enumCls = enumMeta.asClassMeta()
                        pushLightweightFrameDeferred(
                            meta = m.frameMetadata,
                            line = currentLine,
                            rawArgs = if (args.isEmpty()) null else args,
                            currentClass = enumCls,
                            calledClass = enumCls,
                            targetObject = null
                        )
                        return withActiveContext {
                            try {
                                m.invoker.invoke(this, null, args)
                            } finally {
                                popLightweightFrame()
                            }
                        }
                    }
                }
            }
            throw PhpFatalError("Call to undefined method ${enumMeta.name}::$originalMethodName()")
        }
        val cls = resolveClassCanonical(canonicalClassName, originalClassName)
        val methodMeta = cls.getMethodCanonical(canonicalMethodName)
        if (methodMeta?.invoker != null) {
            val declaringCls = if (methodMeta.declaringClassName.isNotEmpty() &&
                methodMeta.declaringClassName != cls.name
            ) {
                tryResolveClass(methodMeta.declaringClassName) ?: cls
            } else {
                cls
            }
            pushLightweightFrameDeferred(
                meta = methodMeta.frameMetadata,
                line = currentLine,
                rawArgs = if (args.isEmpty()) null else args,
                currentClass = declaringCls,
                calledClass = cls,
                targetObject = null
            )
            return withActiveContext {
                try {
                    methodMeta.invoker.invoke(this, null, args)
                } finally {
                    popLightweightFrame()
                }
            }
        }
        if (cls.hasMagicCallStatic) {
            val magic = cls.getMethodCanonical(PhpProtocolNames.CALL_STATIC)
            if (magic?.invoker != null) {
                val argsArr = PhpValue.PhpArray(args.size)
                for (a in args) argsArr.append(a.get())
                pushLightweightFrameDeferred(
                    meta = magic.frameMetadata,
                    line = currentLine,
                    rawArgs = if (args.isEmpty()) null else args,
                    currentClass = cls,
                    calledClass = cls,
                    targetObject = null
                )
                return withActiveContext {
                    try {
                        magic.invoker.invoke(
                            this,
                            null,
                            listOf(PhpLiteralCell(PhpValue.PhpString.fromString(originalMethodName)), PhpLiteralCell(argsArr))
                        )
                    } finally {
                        popLightweightFrame()
                    }
                }
            }
        }
        throw PhpFatalError("Call to undefined method ${cls.name}::$originalMethodName()")
    }

    fun callStaticMethod(classNameOrRef: String, methodName: String, args: List<PhpReference> = emptyList()): PhpValue {
        val norm = PhpIdentifiers.normalizeRegistryName(classNameOrRef)
        val lower = PhpIdentifiers.toLowercaseAsciiIfNeeded(methodName)
        return callStaticMethodCanonical(norm, lower, args, classNameOrRef, methodName)
    }

    /**
     * Calls a registered PHP/stdlib function using a pre-canonicalized lowercase [canonicalName].
     */
    fun callFunctionCanonical(
        canonicalName: String,
        args: List<PhpReference> = emptyList(),
        originalName: String = canonicalName
    ): PhpValue {
        val fn = functions[canonicalName]
            ?: throw PhpFatalError("Call to undefined function $originalName()")
        pushLightweightFrameDeferred(
            meta = fn.frameMetadata,
            line = currentLine,
            rawArgs = if (args.isEmpty()) null else args,
            currentClass = null,
            calledClass = null,
            targetObject = null
        )
        return withActiveContext {
            try {
                fn.invoke(this, args)
            } finally {
                popLightweightFrame()
            }
        }
    }

    fun callFunction(name: String, args: List<PhpReference> = emptyList()): PhpValue {
        val norm = PhpIdentifiers.normalizeRegistryName(name)
        return callFunctionCanonical(norm, args, name)
    }

    fun callCallable(callable: PhpValue, args: List<PhpReference> = emptyList()): PhpValue = when (callable) {
        is PhpValue.PhpClosure -> {
            pushLightweightFrameDeferred(
                meta = callable.frameMetadata(),
                line = currentLine,
                rawArgs = if (args.isEmpty()) null else args,
                currentClass = callable.boundScope,
                calledClass = callable.boundScope,
                targetObject = callable.boundThis
            )
            withActiveContext {
                try {
                    callable.invoke(this, args)
                } finally {
                    popLightweightFrame()
                }
            }
        }
        is PhpValue.PhpString -> {
            val str = callable.asUtf8String()
            val sep = str.indexOf("::")
            if (sep >= 0) {
                callStaticMethod(str.substring(0, sep), str.substring(sep + 2), args)
            } else {
                callFunction(str, args)
            }
        }
        is PhpValue.PhpArray -> {
            val target = callable[0L] ?: throw PhpTypeError("Invalid callable array")
            val methodVal = callable[1L] ?: throw PhpTypeError("Invalid callable array")
            val methodName = methodVal.toPhpString(this)
            when (target) {
                is PhpValue.PhpString -> callStaticMethod(target.asUtf8String(), methodName, args)
                is PhpValue.PhpObject,
                is PhpValue.PhpFiber -> callMethod(target, methodName, args)
                else -> throw PhpTypeError("Invalid callable target")
            }
        }
        is PhpValue.PhpObject -> {
            if (callable.classMeta.hasMagicInvoke) {
                callMethodCanonical(callable, PhpProtocolNames.INVOKE, args, "__invoke")
            } else {
                throw PhpTypeError("Object of type ${callable.classMeta.name} is not callable")
            }
        }
        else -> throw PhpTypeError("Value of type ${getDebugType(callable)} is not callable")
    }

    fun isCallable(value: PhpValue): Boolean = when (value) {
        is PhpValue.PhpClosure -> true
        is PhpValue.PhpString -> {
            val s = value.asUtf8String()
            val sep = s.indexOf("::")
            if (sep >= 0) {
                val cls = tryResolveClass(s.substring(0, sep))
                val m = PhpIdentifiers.toLowercaseAsciiIfNeeded(s.substring(sep + 2))
                cls != null && (cls.getMethodCanonical(m) != null || cls.hasMagicCallStatic)
            } else {
                val norm = PhpIdentifiers.normalizeRegistryName(s)
                functions.containsKey(norm)
            }
        }
        is PhpValue.PhpArray -> {
            if (value.size != 2) false
            else {
                val entries = value.values()
                val target = entries.getOrNull(0)
                val rawMethod = (entries.getOrNull(1) as? PhpValue.PhpString)?.asUtf8String()
                val method = rawMethod?.let { PhpIdentifiers.toLowercaseAsciiIfNeeded(it) }
                if (method == null) false
                else when (target) {
                    is PhpValue.PhpString -> {
                        val cls = tryResolveClass(target.asUtf8String())
                        cls != null && (cls.getMethodCanonical(method) != null || cls.hasMagicCallStatic)
                    }
                    is PhpValue.PhpObject -> target.classMeta.getMethodCanonical(method) != null || target.classMeta.hasMagicCall
                    else -> false
                }
            }
        }
        is PhpValue.PhpObject -> value.classMeta.hasMagicInvoke
        else -> false
    }

    fun tryResolveClassCanonical(canonicalName: String, originalName: String = canonicalName): PhpClassMeta? {
        classes[canonicalName]?.let { return it }
        return engine.resolveClassCanonical(canonicalName, this, originalName)
    }

    fun tryResolveClass(name: String): PhpClassMeta? {
        val norm = PhpIdentifiers.normalizeRegistryName(name)
        return tryResolveClassCanonical(norm, name)
    }

    fun resolveClassCanonical(canonicalName: String, originalName: String = canonicalName): PhpClassMeta {
        return tryResolveClassCanonical(canonicalName, originalName)
            ?: throw PhpFatalError("Class \"$originalName\" not found")
    }

    fun resolveClass(normOrName: String, originalName: String = normOrName): PhpClassMeta {
        return tryResolveClass(normOrName)
            ?: throw PhpFatalError("Class \"$originalName\" not found")
    }

    fun createObject(className: String, args: List<PhpReference> = emptyList()): PhpValue.PhpObject {
        val cls = resolveClass(className, className)
        return cls.instantiate(this, args)
    }

    fun getClassConstant(classOrObject: PhpValue, constName: String): PhpValue {
        if (classOrObject is PhpValue.PhpObject) {
            return classOrObject.classMeta.getConstant(constName)?.value
                ?: throw PhpFatalError("Undefined constant ${classOrObject.classMeta.name}::$constName")
        }
        if (classOrObject is PhpValue.PhpEnumCase) {
            return classOrObject.enumMeta.constants[constName]?.value
                ?: throw PhpFatalError("Undefined constant ${classOrObject.enumMeta.name}::$constName")
        }
        val className = classOrObject.toPhpString(this)
        val norm = PhpIdentifiers.normalizeRegistryName(className)
        enums[norm]?.let { enumMeta ->
            return enumMeta.constants[constName]?.value
                ?: throw PhpFatalError("Undefined constant ${enumMeta.name}::$constName")
        }
        interfaces[norm]?.let { iface ->
            return iface.getConstant(constName)?.value
                ?: throw PhpFatalError("Undefined constant ${iface.name}::$constName")
        }
        val cls = resolveClassCanonical(norm, className)
        return cls.getConstant(constName)?.value
            ?: throw PhpFatalError("Undefined constant ${cls.name}::$constName")
    }

    fun getStaticProperty(className: String, propName: String): PhpValue {
        val cls = resolveClass(className, className)
        val clean = if (propName.startsWith('$')) propName.substring(1) else propName
        val cell = cls.getStaticPropertyCell(clean)
            ?: throw PhpFatalError("Access to undeclared static property ${cls.name}::\$$clean")
        return cell.get()
    }

    fun setStaticProperty(className: String, propName: String, value: PhpValue): PhpValue {
        val cls = resolveClass(className, className)
        val clean = if (propName.startsWith('$')) propName.substring(1) else propName
        val cell = cls.getStaticPropertyCell(clean)
            ?: throw PhpFatalError("Access to undeclared static property ${cls.name}::\$$clean")
        return cell.set(value)
    }

    fun isInstanceOfCanonical(value: PhpValue, canonicalTargetName: String): Boolean = when (value) {
        is PhpValue.PhpObject -> value.classMeta.isSubclassOfCanonical(canonicalTargetName)
        is PhpValue.PhpEnumCase -> value.enumMeta.registryName == canonicalTargetName ||
            value.enumMeta.implementsInterfaceCanonical(canonicalTargetName)
        is PhpValue.PhpClosure -> canonicalTargetName == PhpProtocolNames.CLOSURE
        is PhpValue.PhpGenerator -> canonicalTargetName == PhpProtocolNames.GENERATOR ||
            canonicalTargetName == PhpProtocolNames.ITERATOR ||
            canonicalTargetName == PhpProtocolNames.TRAVERSABLE
        is PhpValue.PhpFiber -> canonicalTargetName == PhpProtocolNames.FIBER
        else -> false
    }

    fun isInstanceOf(value: PhpValue, targetName: String): Boolean =
        isInstanceOfCanonical(value, PhpIdentifiers.normalizeRegistryName(targetName))

    fun cloneObject(value: PhpValue): PhpValue = when (value) {
        is PhpValue.PhpObject -> value.cloneInstance(this)
        is PhpValue.PhpArray -> value.copyDetached()
        else -> throw PhpError("__clone method called on non-object")
    }

    // --- Error Handling & Lazy Stack Traces ---

    /**
     * Captures a lightweight slice of the active frame stack without formatting strings or
     * materializing [PhpStackFrame] objects until inspected.
     */
    fun snapshotTrace(options: Int = 1, limit: Int = 0, skipTop: Int = 0): PhpTraceSnapshot {
        val provideObject = (options and 1) != 0
        val ignoreArgs = (options and 2) != 0
        var startIdx = (frameDepth - 1 - skipTop).coerceAtLeast(-1)
        while (startIdx >= 0) {
            val cid = frameMeta[startIdx]?.canonicalId
            if (cid == PhpProtocolNames.DEBUG_BACKTRACE || cid == PhpProtocolNames.DEBUG_PRINT_BACKTRACE) {
                startIdx--
            } else {
                break
            }
        }
        if (startIdx < 0) return PhpTraceSnapshot.EMPTY

        val available = startIdx + 1
        val count = if (limit > 0 && limit < available) limit else available
        val outMeta = arrayOfNulls<PhpFrameMetadata>(count)
        val outLines = IntArray(count)
        val outFiles = arrayOfNulls<String>(count)
        val outArgs = if (ignoreArgs) null else arrayOfNulls<Array<Any?>>(count)
        val outReceivers = if (provideObject) arrayOfNulls<PhpValue.PhpObject>(count) else null

        var outIdx = 0
        var i = startIdx
        while (outIdx < count && i >= 0) {
            outMeta[outIdx] = frameMeta[i]
            outLines[outIdx] = frameLines[i]
            outFiles[outIdx] = frameFiles[i]
            if (outArgs != null) {
                outArgs[outIdx] = frameArgs[i] ?: frameRawArgs[i]?.let { packArgsForFrame(it) }
            }
            if (outReceivers != null) {
                outReceivers[outIdx] = frameReceivers[i]
            }
            outIdx++
            i--
        }
        return PhpTraceSnapshot(
            frameMeta = outMeta,
            frameLines = outLines,
            frameArgs = outArgs,
            frameReceivers = outReceivers,
            depth = count,
            frameFiles = outFiles
        )
    }

    fun getPhpBacktrace(options: Int = 1, limit: Int = 0): List<PhpStackFrame> =
        snapshotTrace(options, limit).materializeFrames()

    fun setErrorHandler(handler: PhpValue, levels: Int = PhpError.E_ALL): PhpValue {
        val prev = errorHandlerStack.lastOrNull()?.handler ?: PhpValue.PhpNull
        errorHandlerStack.add(ErrorHandlerEntry(handler, levels))
        return prev
    }

    fun restoreErrorHandler(): Boolean {
        if (errorHandlerStack.isNotEmpty()) {
            errorHandlerStack.removeAt(errorHandlerStack.lastIndex)
        }
        return true
    }

    fun setExceptionHandler(handler: PhpValue): PhpValue {
        val prev = exceptionHandlerStack.lastOrNull() ?: PhpValue.PhpNull
        exceptionHandlerStack.add(handler)
        return prev
    }

    fun restoreExceptionHandler(): Boolean {
        if (exceptionHandlerStack.isNotEmpty()) {
            exceptionHandlerStack.removeAt(exceptionHandlerStack.lastIndex)
        }
        return true
    }

    fun triggerError(
        message: String,
        level: Int = PhpError.E_USER_NOTICE,
        file: String = currentFile,
        line: Int = currentLine
    ): Boolean {
        lastError = PhpValue.PhpArray.assocOf(
            "type" to PhpValue.PhpInt.of(level),
            "message" to PhpValue.PhpString.fromString(message),
            "file" to PhpValue.PhpString.fromString(file),
            "line" to PhpValue.PhpInt.of(line)
        )
        if ((errorReportingLevel and level) == 0) {
            return false
        }
        val handlerEntry = errorHandlerStack.lastOrNull()
        if (handlerEntry != null && (handlerEntry.levels and level) != 0) {
            val res = callCallable(
                handlerEntry.handler,
                listOf(
                    PhpLiteralCell(PhpValue.PhpInt.of(level)),
                    PhpLiteralCell(PhpValue.PhpString.fromString(message)),
                    PhpLiteralCell(PhpValue.PhpString.fromString(file)),
                    PhpLiteralCell(PhpValue.PhpInt.of(line))
                )
            )
            if (!(res is PhpValue.PhpBool && !res.value)) {
                return true
            }
        }
        if (level == PhpError.E_ERROR || level == PhpError.E_USER_ERROR || level == PhpError.E_PARSE || level == PhpError.E_COMPILE_ERROR) {
            throw PhpFatalError(message, level.toLong(), file, line, getPhpBacktrace())
        }
        val label = when (level) {
            PhpError.E_WARNING, PhpError.E_USER_WARNING, PhpError.E_CORE_WARNING, PhpError.E_COMPILE_WARNING -> "Warning"
            PhpError.E_DEPRECATED, PhpError.E_USER_DEPRECATED -> "Deprecated"
            else -> "Notice"
        }
        if (ini.getCanonical(PhpProtocolNames.DISPLAY_ERRORS) != "0") {
            val loc = if (file.isNotEmpty()) " in $file on line $line" else ""
            echo("PHP $label:  $message$loc\n")
        }
        return true
    }

    // --- Output & Headers ---

    fun flushHeaders() {
        if (response.headersSent) return
        response.markHeadersSent(currentFile, currentLine)
        val callback = internalVars["onFlushHeaders"]
        @Suppress("UNCHECKED_CAST")
        if (callback is Function2<*, *, *>) {
            (callback as (Int, List<PhpResponse.HeaderEntry>) -> Unit).invoke(response.statusCode, response.headers.toList())
        }
    }

    fun echo(value: PhpValue) {
        if (value is PhpValue.PhpString) {
            echoPreencodedBytes(value.rawBytesUnsafe())
        } else {
            echo(value.toPhpString(this))
        }
    }

    fun echo(text: String) {
        if (outputBuffer.getLevel() > 0) {
            outputBuffer.write(text, this)
        } else {
            if (text.isNotEmpty()) {
                flushHeaders()
            }
            writeStdout(text)
        }
    }

    /**
     * Emits pre-encoded UTF-8 bytes directly without re-encoding on the request thread.
     */
    fun echoPreencodedBytes(bytes: ByteArray, fallbackText: String? = null) {
        if (bytes.isEmpty()) return
        if (outputBuffer.getLevel() > 0) {
            outputBuffer.writeBytes(bytes, this)
        } else {
            flushHeaders()
            writeStdoutBytes(bytes, fallbackText)
        }
    }

    fun writeStdout(text: String) {
        if (text.isNotEmpty()) {
            cachedOutputText = null
            appendUtf8ToOutBytes(text)
            stdoutSink?.invoke(text)
        }
    }

    fun writeStdoutBytes(bytes: ByteArray, fallbackText: String? = null) {
        if (bytes.isNotEmpty()) {
            cachedOutputText = null
            ensureOutCapacity(outLen + bytes.size)
            bytes.copyInto(outBytes, outLen)
            outLen += bytes.size
            stdoutSink?.let { sink -> sink.invoke(fallbackText ?: bytes.decodeToString()) }
        }
    }

    fun writeStderr(text: String) {
        if (text.isNotEmpty()) {
            stderrSink?.invoke(text)
        }
    }

    private fun appendUtf8ToOutBytes(text: String) {
        val len = text.length
        var asciiOnly = true
        for (i in 0 until len) {
            if (text[i].code >= 0x80) {
                asciiOnly = false
                break
            }
        }
        if (asciiOnly) {
            ensureOutCapacity(outLen + len)
            var pos = outLen
            for (i in 0 until len) {
                outBytes[pos++] = text[i].code.toByte()
            }
            outLen = pos
        } else {
            val encoded = text.encodeToByteArray()
            ensureOutCapacity(outLen + encoded.size)
            encoded.copyInto(outBytes, outLen)
            outLen += encoded.size
        }
    }

    private fun ensureOutCapacity(required: Int) {
        if (required <= outBytes.size) return
        outBytes = outBytes.copyOf(maxOf(required, outBytes.size * 2))
    }

    // --- Include / Require / Eval / Shutdown ---

    fun resolveFilePath(filepath: String): String =
        FileSystemStdlib.resolveLocalPath(this, filepath)

    private fun normalizeIncludedKey(resolvedPath: String): String =
        resolvedPath.replace('\\', '/').lowercase()

    fun include(filepath: String): PhpValue {
        val resolved = resolveFilePath(filepath)
        if (resolved.isEmpty()) {
            return PhpValue.PhpBool.FALSE
        }
        includedFiles.add(normalizeIncludedKey(resolved))
        if (!KNodeFs.existsSync(resolved)) {
            triggerError("include($filepath): Failed to open stream: No such file or directory", PhpError.E_WARNING)
            return PhpValue.PhpBool.FALSE
        }
        val executor = fileExecutor
            ?: throw PhpFatalError("No file executor configured to include '$resolved'")
        val prevFile = currentFile
        val prevDir = currentDir
        currentFile = resolved.replace('\\', '/')
        currentDir = FileSystemStdlib.pathDirname(resolved).replace('\\', '/')
        return withActiveContext {
            try {
                executor(this, resolved)
            } finally {
                currentFile = prevFile
                currentDir = prevDir
            }
        }
    }

    fun includeOnce(filepath: String): PhpValue {
        val resolved = resolveFilePath(filepath)
        if (resolved.isEmpty()) {
            return PhpValue.PhpBool.FALSE
        }
        if (includedFiles.contains(normalizeIncludedKey(resolved))) {
            return PhpValue.PhpBool.TRUE
        }
        return include(filepath)
    }

    fun require(filepath: String): PhpValue {
        val resolved = resolveFilePath(filepath)
        if (resolved.isEmpty() || !KNodeFs.existsSync(resolved)) {
            throw PhpFatalError("require($filepath): Failed opening required '$filepath'", phpFile = currentFile, phpLine = currentLine)
        }
        includedFiles.add(normalizeIncludedKey(resolved))
        val executor = fileExecutor
            ?: throw PhpFatalError("No file executor configured to require '$resolved'")
        executionDepth++
        val isTopLevel = executionDepth == 1
        val prevFile = currentFile
        val prevDir = currentDir
        currentFile = resolved.replace('\\', '/')
        currentDir = FileSystemStdlib.pathDirname(resolved).replace('\\', '/')
        return withActiveContext {
            try {
                executor(this, resolved)
            } finally {
                try {
                    currentFile = prevFile
                    currentDir = prevDir
                    if (isTopLevel) {
                        runShutdownFunctions()
                        outputBuffer.flushAll(this)
                    }
                } finally {
                    executionDepth--
                }
            }
        }
    }

    fun requireOnce(filepath: String): PhpValue {
        val resolved = resolveFilePath(filepath)
        if (resolved.isEmpty()) {
            throw PhpFatalError("require_once($filepath): Failed opening required '$filepath'", phpFile = currentFile, phpLine = currentLine)
        }
        if (includedFiles.contains(normalizeIncludedKey(resolved))) {
            return PhpValue.PhpBool.TRUE
        }
        return require(filepath)
    }

    fun eval(code: String, filepath: String = "eval"): PhpValue {
        val executor = codeExecutor
            ?: throw PhpFatalError("No code executor configured for eval()")
        val resolved = if (filepath != "eval") resolveFilePath(filepath) else ""
        executionDepth++
        val isTopLevel = executionDepth == 1
        val prevFile = currentFile
        val prevDir = currentDir
        if (resolved.isNotEmpty()) {
            currentFile = resolved.replace('\\', '/')
            currentDir = FileSystemStdlib.pathDirname(resolved).replace('\\', '/')
        }
        return withActiveContext {
            try {
                executor(this, code, filepath)
            } catch (exitSignal: PhpExitSignal) {
                recordExit(exitSignal)
                if (!isTopLevel) throw exitSignal
                exitSignal.status
            } finally {
                try {
                    currentFile = prevFile
                    currentDir = prevDir
                    if (isTopLevel) {
                        runShutdownFunctions()
                        outputBuffer.flushAll(this)
                    }
                } finally {
                    executionDepth--
                }
            }
        }
    }

    fun registerShutdownFunction(callback: PhpValue, args: List<PhpReference> = emptyList()) {
        shutdownFunctions.add(callback to args)
    }

    fun runShutdownFunctions() {
        if (shutdownFunctions.isEmpty()) return
        val pending = shutdownFunctions.toList()
        shutdownFunctions.clear()
        for ((cb, args) in pending) {
            try {
                callCallable(cb, args)
            } catch (_: PhpExitSignal) {
                break
            }
        }
    }

    fun pushActiveFiber(fiber: PhpValue.PhpFiber) {
        fiberStack.add(fiber)
    }

    fun popActiveFiber() {
        if (fiberStack.isNotEmpty()) {
            fiberStack.removeAt(fiberStack.lastIndex)
        }
    }

    fun currentFiber(): PhpValue.PhpFiber? = fiberStack.lastOrNull()

    fun registerCleanup(task: () -> Unit) {
        cleanupTasks.add(task)
    }

    fun registerRequestScope(scope: AutoCloseable) {
        if (scope !in requestScopes) {
            requestScopes.add(scope)
        }
    }

    fun unregisterRequestScope(scope: AutoCloseable) {
        requestScopes.remove(scope)
    }

    override fun close() {
        destroy()
    }

    fun destroy() {
        var firstError: Throwable? = null
        val tasks = cleanupTasks.toList()
        cleanupTasks.clear()
        for (task in tasks) {
            try {
                task()
            } catch (t: Throwable) {
                if (firstError == null) firstError = t else firstError.addSuppressed(t)
            }
        }
        val scopes = requestScopes.toList()
        requestScopes.clear()
        for (i in scopes.indices.reversed()) {
            try {
                scopes[i].close()
            } catch (t: Throwable) {
                if (firstError == null) firstError = t else firstError.addSuppressed(t)
            }
        }
        for (resource in activeResources.values.toList()) {
            try {
                if (resource.isOpen) resource.close()
            } catch (t: Throwable) {
                if (firstError == null) firstError = t else firstError.addSuppressed(t)
            }
        }
        activeResources.clear()
        engine.removeContext(this)
        vars.clear()
        scopeStack.clear()
        currentClassStack.clear()
        fiberStack.clear()
        includedFiles.clear()
        if (frameDepth > 0) {
            frameMeta.fill(null, 0, frameDepth)
            frameArgs.fill(null, 0, frameDepth)
            frameRawArgs.fill(null, 0, frameDepth)
            frameFiles.fill(null, 0, frameDepth)
            frameCurrentClasses.fill(null, 0, frameDepth)
            frameCalledClasses.fill(null, 0, frameDepth)
            frameReceivers.fill(null, 0, frameDepth)
            frameScopes.fill(null, 0, frameDepth)
            frameIsScopePushed.fill(false, 0, frameDepth)
            frameDepth = 0
        }
        outLen = 0
        cachedOutputText = ""
        if (firstError != null) throw firstError
    }

    fun getDebugType(value: PhpValue): String = when (value) {
        PhpValue.PhpNull -> "null"
        is PhpValue.PhpBool -> "bool"
        is PhpValue.PhpInt -> "int"
        is PhpValue.PhpFloat -> "float"
        is PhpValue.PhpString -> "string"
        is PhpValue.PhpArray -> "array"
        is PhpValue.PhpObject -> value.classMeta.originalName
        is PhpValue.PhpResource -> if (value.isOpen) "resource (${value.type})" else "resource (closed)"
        is PhpValue.PhpClosure -> "Closure"
        is PhpValue.PhpGenerator -> "Generator"
        is PhpValue.PhpFiber -> "Fiber"
        is PhpValue.PhpEnumCase -> value.enumMeta.originalName
    }

    // --- Internal Allocation-Free Helpers ---

    private inline fun <T> withActiveContext(block: () -> T): T {
        val prev = currentPhpContextOrNull()
        if (prev === this) return block()
        setCurrentPhpContext(this)
        return try {
            block()
        } finally {
            setCurrentPhpContext(prev)
        }
    }

    private fun packArgsForFrame(args: List<PhpReference>): Array<Any?>? {
        if (args.isEmpty()) return null
        return Array(args.size) { idx -> args[idx].get() }
    }

    private inline fun withNumericOperands(
        left: PhpValue,
        right: PhpValue,
        op: (isFloat: Boolean, lInt: Long, lDouble: Double, rInt: Long, rDouble: Double) -> PhpValue
    ): PhpValue {
        var isFloat = false
        var lInt = 0L
        var lDbl = 0.0
        when (left) {
            is PhpValue.PhpInt -> {
                lInt = left.value
                lDbl = left.value.toDouble()
            }
            is PhpValue.PhpFloat -> {
                isFloat = true
                lDbl = left.value
            }
            is PhpValue.PhpBool -> {
                lInt = if (left.value) 1L else 0L
                lDbl = if (left.value) 1.0 else 0.0
            }
            is PhpValue.PhpNull -> {
                lInt = 0L
                lDbl = 0.0
            }
            is PhpValue.PhpString -> {
                val asLong = if (left.isNumericPrefix) left.asUtf8String().trimStart().toLongOrNull() else null
                if (asLong != null) {
                    lInt = asLong
                    lDbl = asLong.toDouble()
                } else {
                    isFloat = true
                    lDbl = left.parseLeadingDouble()
                }
            }
            else -> {
                lInt = left.toPhpInt()
                lDbl = left.toPhpFloat()
            }
        }

        var rInt = 0L
        var rDbl = 0.0
        when (right) {
            is PhpValue.PhpInt -> {
                rInt = right.value
                rDbl = right.value.toDouble()
            }
            is PhpValue.PhpFloat -> {
                isFloat = true
                rDbl = right.value
            }
            is PhpValue.PhpBool -> {
                rInt = if (right.value) 1L else 0L
                rDbl = if (right.value) 1.0 else 0.0
            }
            is PhpValue.PhpNull -> {
                rInt = 0L
                rDbl = 0.0
            }
            is PhpValue.PhpString -> {
                val asLong = if (right.isNumericPrefix) right.asUtf8String().trimStart().toLongOrNull() else null
                if (asLong != null) {
                    rInt = asLong
                    rDbl = asLong.toDouble()
                } else {
                    isFloat = true
                    rDbl = right.parseLeadingDouble()
                }
            }
            else -> {
                rInt = right.toPhpInt()
                rDbl = right.toPhpFloat()
            }
        }

        return op(isFloat, lInt, lDbl, rInt, rDbl)
    }
}
