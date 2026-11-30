package com.nexustools.kphp.runtime

/**
 * Lvalue reference to a PHP array element (`$arr[$key]` or `$arr[]`), triggering Copy-On-Write
 * auto-vivification when mutating shared arrays or null/empty containers.
 */
class PhpArrayOffsetRef(
    private val ctx: PhpContext,
    private val containerRef: PhpReference,
    private val key: PhpValue? = null
) : PhpReference() {
    override fun get(): PhpValue {
        val current = containerRef.get()
        if (current is PhpValue.PhpArray) {
            if (key == null) return PhpValue.PhpNull
            return current.getByPhpKey(key) ?: PhpValue.PhpNull
        }
        if (current is PhpValue.PhpString && key != null) {
            val idx = key.toPhpInt().toInt()
            if (idx < 0 || idx >= current.byteLength) return PhpValue.PhpString.EMPTY
            return PhpValue.PhpString.fromBytes(byteArrayOf(current.getByte(idx).toByte()))
        }
        if (current is PhpValue.PhpObject && key != null && current.classMeta.implementsInterfaceCanonical(PhpProtocolNames.ARRAY_ACCESS)) {
            return ctx.callMethodCanonical(current, PhpProtocolNames.OFFSET_GET, listOf(PhpLiteralCell(key)))
        }
        return PhpValue.PhpNull
    }

    override fun set(value: PhpValue): PhpValue {
        val current = containerRef.get()
        if (current is PhpValue.PhpObject && current.classMeta.implementsInterfaceCanonical(PhpProtocolNames.ARRAY_ACCESS)) {
            val keyArg = PhpLiteralCell(key ?: PhpValue.PhpNull)
            ctx.callMethodCanonical(current, PhpProtocolNames.OFFSET_SET, listOf(keyArg, PhpLiteralCell(value)))
            return value
        }
        var autoVivified = false
        val array = when (current) {
            is PhpValue.PhpArray -> current
            is PhpValue.PhpNull,
            is PhpValue.PhpBool -> {
                if (current is PhpValue.PhpBool && current.value) {
                    ctx.triggerError("Cannot use a scalar value as an array", PhpError.E_WARNING)
                    return value
                }
                autoVivified = true
                PhpValue.PhpArray()
            }
            is PhpValue.PhpString -> {
                if (current.isEmpty()) {
                    autoVivified = true
                    PhpValue.PhpArray()
                } else {
                    if (key == null) {
                        throw PhpError("[] operator not supported for strings")
                    }
                    val idx = key.toPhpInt().toInt()
                    val bytes = current.asBytes()
                    if (idx >= 0) {
                        val replacement = value.toPhpBytes().firstOrNull() ?: 0
                        val expanded = if (idx >= bytes.size) {
                            ByteArray(idx + 1) { pos -> if (pos < bytes.size) bytes[pos] else ' '.code.toByte() }
                        } else {
                            bytes
                        }
                        expanded[idx] = replacement
                        containerRef.set(PhpValue.PhpString.fromBytes(expanded))
                    }
                    return value
                }
            }
            else -> {
                ctx.triggerError("Cannot use a scalar value as an array", PhpError.E_WARNING)
                return value
            }
        }
        if (key == null) {
            array.append(value)
        } else {
            val normKey = PhpValue.PhpArray.normalizeKey(key)
                ?: throw PhpTypeError("Illegal offset type")
            array[normKey] = value
        }
        if (autoVivified) {
            containerRef.set(array)
        }
        return value
    }

    override fun isset(): Boolean {
        val current = containerRef.get()
        if (current is PhpValue.PhpArray && key != null) {
            val v = current.getByPhpKey(key) ?: return false
            return v !is PhpValue.PhpNull
        }
        if (current is PhpValue.PhpObject && key != null && current.classMeta.implementsInterfaceCanonical(PhpProtocolNames.ARRAY_ACCESS)) {
            return ctx.callMethodCanonical(current, PhpProtocolNames.OFFSET_EXISTS, listOf(PhpLiteralCell(key))).isTruthy()
        }
        return false
    }

    override fun unset() {
        val current = containerRef.get()
        if (current is PhpValue.PhpArray && key != null) {
            val normKey = PhpValue.PhpArray.normalizeKey(key) ?: return
            current.remove(normKey)
        } else if (current is PhpValue.PhpObject && key != null && current.classMeta.implementsInterfaceCanonical(PhpProtocolNames.ARRAY_ACCESS)) {
            ctx.callMethodCanonical(current, PhpProtocolNames.OFFSET_UNSET, listOf(PhpLiteralCell(key)))
        }
    }
}
