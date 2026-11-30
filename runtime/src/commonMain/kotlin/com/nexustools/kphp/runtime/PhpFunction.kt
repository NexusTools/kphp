package com.nexustools.kphp.runtime

import com.nexustools.kphp.optimizer.PhpAstOptFun

/**
 * Registered PHP function descriptor pairing runtime execution with parameter metadata
 * and an optional compile-time [PhpAstOptFun] constant-folding hook.
 */
class PhpFunction(
    val name: String,
    val parameters: List<PhpParameterMeta> = emptyList(),
    val returnType: String? = null,
    val attributes: List<PhpAttributeMeta> = emptyList(),
    val astOptimizer: PhpAstOptFun? = null,
    val invoker: (PhpContext, List<PhpReference>) -> PhpValue
) {
    val registryName: String = PhpIdentifiers.normalizeRegistryName(name)
    val originalName: String = PhpIdentifiers.normalizeQualifiedName(name)
    val originalClassName: String = ""
    val originalNamespace: String = PhpIdentifiers.namespaceName(originalName)

    val reflectionMetadata: PhpReflectionMetadata by lazy(LazyThreadSafetyMode.NONE) {
        PhpReflectionMetadata(
            originalName = originalName,
            originalClassName = originalClassName,
            originalNamespace = originalNamespace,
            canonicalName = registryName
        )
    }

    val frameMetadata: PhpFrameMetadata = PhpFrameMetadata(
        canonicalId = registryName,
        originalClassName = "",
        originalFunctionName = PhpIdentifiers.shortName(originalName),
        originalNamespace = originalNamespace,
        callKind = ""
    )

    val numberOfParameters: Int
        get() = parameters.size

    val numberOfRequiredParameters: Int
        get() = parameters.count { !it.isOptional && !it.hasDefault && !it.isVariadic }

    operator fun invoke(ctx: PhpContext, args: List<PhpReference> = emptyList()): PhpValue =
        invoker(ctx, args)

    fun withAstOptimizer(optFun: PhpAstOptFun): PhpFunction =
        PhpFunction(name, parameters, returnType, attributes, optFun, invoker)
}
