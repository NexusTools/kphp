package com.nexustools.kphp.runtime

/**
 * SPL `DomainException` thrown when a value does not adhere to a defined valid data domain.
 */
class DomainException(
    message: String = "",
    phpCode: Long = 0L,
    phpFile: String = "",
    phpLine: Int = 0,
    phpTrace: List<PhpStackFrame> = emptyList(),
    previous: PhpThrowable? = null
) : LogicException(message, phpCode, phpFile, phpLine, phpTrace, previous) {
    override val phpClassName: String
        get() = "DomainException"
}
