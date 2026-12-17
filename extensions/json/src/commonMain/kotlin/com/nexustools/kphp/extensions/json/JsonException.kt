package com.nexustools.kphp.extensions.json

import com.nexustools.kphp.runtime.PhpException
import com.nexustools.kphp.runtime.PhpStackFrame
import com.nexustools.kphp.runtime.PhpThrowable

/**
 * PHP `JsonException` throwable raised by `json_encode` / `json_decode` / `json_validate`
 * when `JSON_THROW_ON_ERROR` is enabled.
 */
class JsonException(
    message: String = "",
    phpCode: Long = 0L,
    phpFile: String = "",
    phpLine: Int = 0,
    phpTrace: List<PhpStackFrame> = emptyList(),
    previous: PhpThrowable? = null
) : PhpException(message, phpCode, phpFile, phpLine, phpTrace, previous) {
    override val phpClassName: String
        get() = "JsonException"
}
