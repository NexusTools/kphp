package com.nexustools.kphp.runtime

/**
 * Single PHP function or method call frame holding lazy local variable cells, `global` / `static`
 * variable bindings, call arguments for `func_get_args()`, and backtrace metadata.
 */
class PhpScope(
    val functionName: String = "{main}",
    val file: String = "",
    var line: Int = 0,
    val currentClass: PhpClassMeta? = null,
    val calledClass: PhpClassMeta? = null,
    val callType: String? = null,
    val targetObject: PhpValue.PhpObject? = null,
    rawArgs: List<PhpReference> = emptyList(),
    val argOffset: Int = 0
) {
    private var _vars: LinkedHashMap<String, PhpReference>? = null
    private var _globalBindings: HashSet<String>? = null
    private var _staticBindings: HashSet<String>? = null

    val vars: LinkedHashMap<String, PhpReference>
        get() = _vars ?: LinkedHashMap<String, PhpReference>(4).also { _vars = it }

    val globalBindings: HashSet<String>
        get() = _globalBindings ?: HashSet<String>(4).also { _globalBindings = it }

    val staticBindings: HashSet<String>
        get() = _staticBindings ?: HashSet<String>(4).also { _staticBindings = it }

    val callArgs: List<PhpReference> = if (rawArgs.isEmpty() || argOffset >= rawArgs.size) {
        emptyList()
    } else if (argOffset <= 0) {
        rawArgs
    } else {
        rawArgs.subList(argOffset, rawArgs.size)
    }

    internal fun getVarOrNull(name: String): PhpReference? = _vars?.get(name)

    internal fun removeVar(name: String) {
        _vars?.remove(name)
    }

    internal fun isGlobalBound(name: String): Boolean = _globalBindings?.contains(name) == true

    fun toStackFrame(): PhpStackFrame = PhpStackFrame(
        file = file,
        line = line,
        function = functionName,
        className = currentClass?.originalName,
        type = callType,
        args = if (callArgs.isEmpty()) emptyList() else callArgs.map { it.get() },
        targetObject = targetObject
    )
}
