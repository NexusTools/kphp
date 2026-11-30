package com.nexustools.kphp.runtime.stdlib

import com.nexustools.kphp.runtime.PhpAttributeMeta
import com.nexustools.kphp.runtime.PhpClassMeta
import com.nexustools.kphp.runtime.PhpConstantMeta
import com.nexustools.kphp.runtime.PhpContext
import com.nexustools.kphp.runtime.PhpEngine
import com.nexustools.kphp.runtime.PhpEnumMeta
import com.nexustools.kphp.runtime.PhpException
import com.nexustools.kphp.runtime.PhpFunction
import com.nexustools.kphp.runtime.PhpIdentifiers
import com.nexustools.kphp.runtime.PhpInterfaceMeta
import com.nexustools.kphp.runtime.PhpLiteralCell
import com.nexustools.kphp.runtime.PhpMethodMeta
import com.nexustools.kphp.runtime.PhpParameterMeta
import com.nexustools.kphp.runtime.PhpPropertyMeta
import com.nexustools.kphp.runtime.PhpProtocolNames
import com.nexustools.kphp.runtime.PhpValue
import com.nexustools.kphp.runtime.PhpVisibility

/**
 * Complete PHP 8.5 Reflection API (`Reflection`, `ReflectionClass`, `ReflectionMethod`,
 * `ReflectionProperty`, `ReflectionFunction`, `ReflectionParameter`, `ReflectionType`,
 * `ReflectionNamedType`, `ReflectionAttribute`, `ReflectionEnum`, `ReflectionEnumUnitCase`,
 * `ReflectionEnumBackedCase`).
 */
object ReflectionStdlib {
    const val IS_STATIC: Int = 1
    const val IS_PUBLIC: Int = 1
    const val IS_PROTECTED: Int = 2
    const val IS_PRIVATE: Int = 4
    const val IS_ABSTRACT: Int = 64
    const val IS_FINAL: Int = 32
    const val IS_READONLY: Int = 128

    private sealed interface ClassTarget {
        val name: String
        val attributes: List<PhpAttributeMeta>
        data class Class(val meta: PhpClassMeta) : ClassTarget {
            override val name: String get() = meta.name
            override val attributes: List<PhpAttributeMeta> get() = meta.attributes
        }
        data class Interface(val meta: PhpInterfaceMeta) : ClassTarget {
            override val name: String get() = meta.name
            override val attributes: List<PhpAttributeMeta> get() = meta.attributes
        }
        data class Enum(val meta: PhpEnumMeta) : ClassTarget {
            override val name: String get() = meta.name
            override val attributes: List<PhpAttributeMeta> get() = meta.attributes
        }
    }

    private data class MethodRefData(
        val ownerName: String,
        val methodMeta: PhpMethodMeta
    )

    private data class PropertyRefData(
        val ownerName: String,
        val propMeta: PhpPropertyMeta,
        var accessible: Boolean = false
    )

    private data class TypeData(
        val typeName: String,
        val allowsNull: Boolean,
        val isBuiltin: Boolean
    )

    fun register(engine: PhpEngine) {
        val reflectionMeta = PhpClassMeta(
            name = "Reflection",
            ownMethods = linkedMapOf(
                "getmodifiernames" to PhpMethodMeta("getModifierNames", PhpVisibility.PUBLIC, isStatic = true, declaringClassName = "Reflection") { _, _, args ->
                    val mod = args.getOrNull(0)?.get()?.toPhpInt()?.toInt() ?: 0
                    val out = PhpValue.PhpArray()
                    if ((mod and IS_FINAL) != 0) out.append(PhpValue.PhpString.fromString("final"))
                    if ((mod and IS_ABSTRACT) != 0) out.append(PhpValue.PhpString.fromString("abstract"))
                    if ((mod and IS_PUBLIC) != 0) out.append(PhpValue.PhpString.fromString("public"))
                    if ((mod and IS_PROTECTED) != 0) out.append(PhpValue.PhpString.fromString("protected"))
                    if ((mod and IS_PRIVATE) != 0) out.append(PhpValue.PhpString.fromString("private"))
                    if ((mod and IS_READONLY) != 0) out.append(PhpValue.PhpString.fromString("readonly"))
                    out
                }
            )
        )

        val reflTypeMeta = PhpClassMeta(
            name = "ReflectionType",
            ownMethods = linkedMapOf(
                "allowsnull" to PhpMethodMeta("allowsNull", PhpVisibility.PUBLIC, declaringClassName = "ReflectionType") { _, self, _ ->
                    val data = self?.nativeData as? TypeData
                    PhpValue.PhpBool.of(data?.allowsNull ?: true)
                },
                "__tostring" to PhpMethodMeta("__toString", PhpVisibility.PUBLIC, declaringClassName = "ReflectionType") { _, self, _ ->
                    val data = self?.nativeData as? TypeData
                    val name = data?.typeName ?: "mixed"
                    val formatted = if (data != null && data.allowsNull && name != "mixed" && !name.startsWith("?")) "?$name" else name
                    PhpValue.PhpString.fromString(formatted)
                }
            )
        )

        val reflNamedTypeMeta = PhpClassMeta(
            name = "ReflectionNamedType",
            parentClass = reflTypeMeta,
            ownMethods = linkedMapOf(
                "getname" to PhpMethodMeta("getName", PhpVisibility.PUBLIC, declaringClassName = "ReflectionNamedType") { _, self, _ ->
                    val data = self?.nativeData as? TypeData
                    PhpValue.PhpString.fromString(data?.typeName ?: "mixed")
                },
                "isbuiltin" to PhpMethodMeta("isBuiltin", PhpVisibility.PUBLIC, declaringClassName = "ReflectionNamedType") { _, self, _ ->
                    val data = self?.nativeData as? TypeData
                    PhpValue.PhpBool.of(data?.isBuiltin ?: true)
                }
            )
        )

        val reflAttributeMeta = PhpClassMeta(
            name = "ReflectionAttribute",
            ownMethods = linkedMapOf(
                "getname" to PhpMethodMeta("getName", PhpVisibility.PUBLIC, declaringClassName = "ReflectionAttribute") { _, self, _ ->
                    val meta = self?.nativeData as? PhpAttributeMeta
                    PhpValue.PhpString.fromString(meta?.name ?: "")
                },
                "getarguments" to PhpMethodMeta("getArguments", PhpVisibility.PUBLIC, declaringClassName = "ReflectionAttribute") { _, self, _ ->
                    val meta = self?.nativeData as? PhpAttributeMeta
                    meta?.arguments?.copyDetached() ?: PhpValue.PhpArray()
                },
                "newinstance" to PhpMethodMeta("newInstance", PhpVisibility.PUBLIC, declaringClassName = "ReflectionAttribute") { ctx, self, _ ->
                    val meta = self?.nativeData as? PhpAttributeMeta
                        ?: throw PhpException("Uninitialized ReflectionAttribute")
                    val callArgs = meta.arguments.values().map { PhpLiteralCell(it) }
                    ctx.createObject(meta.name, callArgs)
                }
            )
        )

        val reflParamMeta = PhpClassMeta(
            name = "ReflectionParameter",
            ownProperties = linkedMapOf(
                "name" to PhpPropertyMeta("name", PhpVisibility.PUBLIC, defaultValue = PhpValue.PhpString.EMPTY, declaringClassName = "ReflectionParameter")
            ),
            ownMethods = linkedMapOf(
                "__construct" to PhpMethodMeta("__construct", PhpVisibility.PUBLIC, declaringClassName = "ReflectionParameter") { ctx, self, args ->
                    val fnOrArr = args.getOrNull(0)?.get() ?: PhpValue.PhpNull
                    val paramKey = args.getOrNull(1)?.get() ?: PhpValue.PhpInt(0L)
                    val params = resolveCallableParameters(ctx, fnOrArr)
                    val meta = when (paramKey) {
                        is PhpValue.PhpInt -> params.getOrNull(paramKey.value.toInt())
                        else -> {
                            val pname = paramKey.toPhpString(ctx)
                            params.firstOrNull { it.name == pname }
                        }
                    } ?: throw PhpException("Parameter does not exist")
                    if (self != null) {
                        self.nativeData = meta
                        self.writePropertyRaw("name", PhpValue.PhpString.fromString(meta.name))
                    }
                    PhpValue.PhpNull
                },
                "getname" to PhpMethodMeta("getName", PhpVisibility.PUBLIC, declaringClassName = "ReflectionParameter") { _, self, _ ->
                    val meta = self?.nativeData as? PhpParameterMeta
                    PhpValue.PhpString.fromString(meta?.name ?: "")
                },
                "getposition" to PhpMethodMeta("getPosition", PhpVisibility.PUBLIC, declaringClassName = "ReflectionParameter") { _, self, _ ->
                    val meta = self?.nativeData as? PhpParameterMeta
                    PhpValue.PhpInt((meta?.position ?: 0).toLong())
                },
                "isoptional" to PhpMethodMeta("isOptional", PhpVisibility.PUBLIC, declaringClassName = "ReflectionParameter") { _, self, _ ->
                    val meta = self?.nativeData as? PhpParameterMeta
                    PhpValue.PhpBool.of(meta?.isOptional == true || meta?.hasDefault == true || meta?.isVariadic == true)
                },
                "isdefaultvalueavailable" to PhpMethodMeta("isDefaultValueAvailable", PhpVisibility.PUBLIC, declaringClassName = "ReflectionParameter") { _, self, _ ->
                    val meta = self?.nativeData as? PhpParameterMeta
                    PhpValue.PhpBool.of(meta?.hasDefault == true)
                },
                "getdefaultvalue" to PhpMethodMeta("getDefaultValue", PhpVisibility.PUBLIC, declaringClassName = "ReflectionParameter") { _, self, _ ->
                    val meta = self?.nativeData as? PhpParameterMeta
                    if (meta == null || !meta.hasDefault) throw PhpException("Parameter does not have a default value")
                    meta.defaultValue
                },
                "ispassedbyreference" to PhpMethodMeta("isPassedByReference", PhpVisibility.PUBLIC, declaringClassName = "ReflectionParameter") { _, self, _ ->
                    val meta = self?.nativeData as? PhpParameterMeta
                    PhpValue.PhpBool.of(meta?.byRef == true)
                },
                "isvariadic" to PhpMethodMeta("isVariadic", PhpVisibility.PUBLIC, declaringClassName = "ReflectionParameter") { _, self, _ ->
                    val meta = self?.nativeData as? PhpParameterMeta
                    PhpValue.PhpBool.of(meta?.isVariadic == true)
                },
                "allowsnull" to PhpMethodMeta("allowsNull", PhpVisibility.PUBLIC, declaringClassName = "ReflectionParameter") { _, self, _ ->
                    val meta = self?.nativeData as? PhpParameterMeta
                    PhpValue.PhpBool.of(meta?.allowsNull ?: true)
                },
                "hastype" to PhpMethodMeta("hasType", PhpVisibility.PUBLIC, declaringClassName = "ReflectionParameter") { _, self, _ ->
                    val meta = self?.nativeData as? PhpParameterMeta
                    PhpValue.PhpBool.of(!meta?.type.isNullOrEmpty())
                },
                "gettype" to PhpMethodMeta("getType", PhpVisibility.PUBLIC, declaringClassName = "ReflectionParameter") { ctx, self, _ ->
                    val meta = self?.nativeData as? PhpParameterMeta
                    val typeName = meta?.type ?: return@PhpMethodMeta PhpValue.PhpNull
                    createNamedTypeObject(ctx, reflNamedTypeMeta, typeName, meta.allowsNull)
                },
                "getattributes" to PhpMethodMeta("getAttributes", PhpVisibility.PUBLIC, declaringClassName = "ReflectionParameter") { ctx, self, args ->
                    val meta = self?.nativeData as? PhpParameterMeta
                    filterAttributesToArray(ctx, reflAttributeMeta, meta?.attributes ?: emptyList(), args.getOrNull(0)?.get())
                }
            )
        )

        val reflPropertyMeta = PhpClassMeta(
            name = "ReflectionProperty",
            ownProperties = linkedMapOf(
                "name" to PhpPropertyMeta("name", PhpVisibility.PUBLIC, defaultValue = PhpValue.PhpString.EMPTY, declaringClassName = "ReflectionProperty"),
                "class" to PhpPropertyMeta("class", PhpVisibility.PUBLIC, defaultValue = PhpValue.PhpString.EMPTY, declaringClassName = "ReflectionProperty")
            ),
            ownMethods = linkedMapOf(
                "__construct" to PhpMethodMeta("__construct", PhpVisibility.PUBLIC, declaringClassName = "ReflectionProperty") { ctx, self, args ->
                    val classOrObj = args.getOrNull(0)?.get() ?: PhpValue.PhpNull
                    val propName = (args.getOrNull(1)?.get() ?: PhpValue.PhpNull).toPhpString(ctx).removePrefix("$")
                    val target = resolveClassTarget(ctx, classOrObj) as? ClassTarget.Class
                        ?: throw PhpException("Class does not exist")
                    val meta = target.meta.getProperty(propName)
                        ?: throw PhpException("Property ${target.name}::\$$propName does not exist")
                    if (self != null) {
                        self.nativeData = PropertyRefData(target.name, meta)
                        self.writePropertyRaw("name", PhpValue.PhpString.fromString(meta.name))
                        self.writePropertyRaw("class", PhpValue.PhpString.fromString(target.name))
                    }
                    PhpValue.PhpNull
                },
                "getname" to PhpMethodMeta("getName", PhpVisibility.PUBLIC, declaringClassName = "ReflectionProperty") { _, self, _ ->
                    val data = self?.nativeData as? PropertyRefData
                    PhpValue.PhpString.fromString(data?.propMeta?.name ?: "")
                },
                "getdeclaringclass" to PhpMethodMeta("getDeclaringClass", PhpVisibility.PUBLIC, declaringClassName = "ReflectionProperty") { ctx, self, _ ->
                    val data = self?.nativeData as? PropertyRefData ?: return@PhpMethodMeta PhpValue.PhpNull
                    val decl = data.propMeta.declaringClassName.ifEmpty { data.ownerName }
                    ctx.createObject("ReflectionClass", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(decl))))
                },
                "ispublic" to PhpMethodMeta("isPublic", PhpVisibility.PUBLIC, declaringClassName = "ReflectionProperty") { _, self, _ ->
                    val data = self?.nativeData as? PropertyRefData
                    PhpValue.PhpBool.of(data?.propMeta?.visibility == PhpVisibility.PUBLIC)
                },
                "isprotected" to PhpMethodMeta("isProtected", PhpVisibility.PUBLIC, declaringClassName = "ReflectionProperty") { _, self, _ ->
                    val data = self?.nativeData as? PropertyRefData
                    PhpValue.PhpBool.of(data?.propMeta?.visibility == PhpVisibility.PROTECTED)
                },
                "isprivate" to PhpMethodMeta("isPrivate", PhpVisibility.PUBLIC, declaringClassName = "ReflectionProperty") { _, self, _ ->
                    val data = self?.nativeData as? PropertyRefData
                    PhpValue.PhpBool.of(data?.propMeta?.visibility == PhpVisibility.PRIVATE)
                },
                "isstatic" to PhpMethodMeta("isStatic", PhpVisibility.PUBLIC, declaringClassName = "ReflectionProperty") { _, self, _ ->
                    val data = self?.nativeData as? PropertyRefData
                    PhpValue.PhpBool.of(data?.propMeta?.isStatic == true)
                },
                "isreadonly" to PhpMethodMeta("isReadOnly", PhpVisibility.PUBLIC, declaringClassName = "ReflectionProperty") { _, self, _ ->
                    val data = self?.nativeData as? PropertyRefData
                    PhpValue.PhpBool.of(data?.propMeta?.isReadOnly == true)
                },
                "hastype" to PhpMethodMeta("hasType", PhpVisibility.PUBLIC, declaringClassName = "ReflectionProperty") { _, self, _ ->
                    val data = self?.nativeData as? PropertyRefData
                    PhpValue.PhpBool.of(!data?.propMeta?.type.isNullOrEmpty())
                },
                "gettype" to PhpMethodMeta("getType", PhpVisibility.PUBLIC, declaringClassName = "ReflectionProperty") { ctx, self, _ ->
                    val data = self?.nativeData as? PropertyRefData
                    val t = data?.propMeta?.type ?: return@PhpMethodMeta PhpValue.PhpNull
                    createNamedTypeObject(ctx, reflNamedTypeMeta, t, allowsNull = true)
                },
                "hasdefaultvalue" to PhpMethodMeta("hasDefaultValue", PhpVisibility.PUBLIC, declaringClassName = "ReflectionProperty") { _, self, _ ->
                    val data = self?.nativeData as? PropertyRefData
                    PhpValue.PhpBool.of(data?.propMeta?.hasDefault == true)
                },
                "getdefaultvalue" to PhpMethodMeta("getDefaultValue", PhpVisibility.PUBLIC, declaringClassName = "ReflectionProperty") { _, self, _ ->
                    val data = self?.nativeData as? PropertyRefData
                    data?.propMeta?.defaultValue ?: PhpValue.PhpNull
                },
                "setaccessible" to PhpMethodMeta("setAccessible", PhpVisibility.PUBLIC, declaringClassName = "ReflectionProperty") { _, self, args ->
                    (self?.nativeData as? PropertyRefData)?.accessible = args.getOrNull(0)?.get()?.isTruthy() ?: true
                    PhpValue.PhpNull
                },
                "getvalue" to PhpMethodMeta("getValue", PhpVisibility.PUBLIC, declaringClassName = "ReflectionProperty") { ctx, self, args ->
                    val data = self?.nativeData as? PropertyRefData ?: return@PhpMethodMeta PhpValue.PhpNull
                    if (data.propMeta.isStatic) {
                        ctx.getStaticProperty(data.ownerName, data.propMeta.name)
                    } else {
                        val obj = args.getOrNull(0)?.get() as? PhpValue.PhpObject ?: return@PhpMethodMeta PhpValue.PhpNull
                        obj.readPropertyRaw(data.propMeta.name) ?: data.propMeta.defaultValue
                    }
                },
                "setvalue" to PhpMethodMeta("setValue", PhpVisibility.PUBLIC, declaringClassName = "ReflectionProperty") { ctx, self, args ->
                    val data = self?.nativeData as? PropertyRefData ?: return@PhpMethodMeta PhpValue.PhpNull
                    if (data.propMeta.isStatic) {
                        val v = if (args.size >= 2) args[1].get() else args.getOrNull(0)?.get() ?: PhpValue.PhpNull
                        ctx.setStaticProperty(data.ownerName, data.propMeta.name, v)
                    } else {
                        val obj = args.getOrNull(0)?.get() as? PhpValue.PhpObject ?: return@PhpMethodMeta PhpValue.PhpNull
                        val v = args.getOrNull(1)?.get() ?: PhpValue.PhpNull
                        obj.writePropertyRaw(data.propMeta.name, v)
                    }
                    PhpValue.PhpNull
                },
                "getattributes" to PhpMethodMeta("getAttributes", PhpVisibility.PUBLIC, declaringClassName = "ReflectionProperty") { ctx, self, args ->
                    val data = self?.nativeData as? PropertyRefData
                    filterAttributesToArray(ctx, reflAttributeMeta, data?.propMeta?.attributes ?: emptyList(), args.getOrNull(0)?.get())
                }
            )
        )

        val reflMethodMeta = PhpClassMeta(
            name = "ReflectionMethod",
            ownProperties = linkedMapOf(
                "name" to PhpPropertyMeta("name", PhpVisibility.PUBLIC, defaultValue = PhpValue.PhpString.EMPTY, declaringClassName = "ReflectionMethod"),
                "class" to PhpPropertyMeta("class", PhpVisibility.PUBLIC, defaultValue = PhpValue.PhpString.EMPTY, declaringClassName = "ReflectionMethod")
            ),
            ownMethods = linkedMapOf(
                "__construct" to PhpMethodMeta("__construct", PhpVisibility.PUBLIC, declaringClassName = "ReflectionMethod") { ctx, self, args ->
                    val arg0 = args.getOrNull(0)?.get() ?: PhpValue.PhpNull
                    val arg1 = args.getOrNull(1)?.get()
                    val (ownerObjOrName, methodName) = if (arg1 == null || arg1 is PhpValue.PhpNull) {
                        val s = arg0.toPhpString(ctx)
                        val sep = s.indexOf("::")
                        if (sep < 0) throw PhpException("Invalid method specification '$s'")
                        PhpValue.PhpString.fromString(s.substring(0, sep)) to s.substring(sep + 2)
                    } else {
                        arg0 to arg1.toPhpString(ctx)
                    }
                    val target = resolveClassTarget(ctx, ownerObjOrName)
                        ?: throw PhpException("Class does not exist")
                    val methodMeta = when (target) {
                        is ClassTarget.Class -> target.meta.getMethod(methodName)
                        is ClassTarget.Interface -> target.meta.getMethod(methodName)
                        is ClassTarget.Enum -> target.meta.methods[methodName.lowercase()]
                    } ?: throw PhpException("Method ${target.name}::$methodName() does not exist")
                    if (self != null) {
                        self.nativeData = MethodRefData(target.name, methodMeta)
                        self.writePropertyRaw("name", PhpValue.PhpString.fromString(methodMeta.name))
                        self.writePropertyRaw("class", PhpValue.PhpString.fromString(target.name))
                    }
                    PhpValue.PhpNull
                },
                "getname" to PhpMethodMeta("getName", PhpVisibility.PUBLIC, declaringClassName = "ReflectionMethod") { _, self, _ ->
                    PhpValue.PhpString.fromString((self?.nativeData as? MethodRefData)?.methodMeta?.name ?: "")
                },
                "getdeclaringclass" to PhpMethodMeta("getDeclaringClass", PhpVisibility.PUBLIC, declaringClassName = "ReflectionMethod") { ctx, self, _ ->
                    val data = self?.nativeData as? MethodRefData ?: return@PhpMethodMeta PhpValue.PhpNull
                    val decl = data.methodMeta.declaringClassName.ifEmpty { data.ownerName }
                    ctx.createObject("ReflectionClass", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(decl))))
                },
                "ispublic" to PhpMethodMeta("isPublic", PhpVisibility.PUBLIC, declaringClassName = "ReflectionMethod") { _, self, _ ->
                    PhpValue.PhpBool.of((self?.nativeData as? MethodRefData)?.methodMeta?.visibility == PhpVisibility.PUBLIC)
                },
                "isprotected" to PhpMethodMeta("isProtected", PhpVisibility.PUBLIC, declaringClassName = "ReflectionMethod") { _, self, _ ->
                    PhpValue.PhpBool.of((self?.nativeData as? MethodRefData)?.methodMeta?.visibility == PhpVisibility.PROTECTED)
                },
                "isprivate" to PhpMethodMeta("isPrivate", PhpVisibility.PUBLIC, declaringClassName = "ReflectionMethod") { _, self, _ ->
                    PhpValue.PhpBool.of((self?.nativeData as? MethodRefData)?.methodMeta?.visibility == PhpVisibility.PRIVATE)
                },
                "isstatic" to PhpMethodMeta("isStatic", PhpVisibility.PUBLIC, declaringClassName = "ReflectionMethod") { _, self, _ ->
                    PhpValue.PhpBool.of((self?.nativeData as? MethodRefData)?.methodMeta?.isStatic == true)
                },
                "isabstract" to PhpMethodMeta("isAbstract", PhpVisibility.PUBLIC, declaringClassName = "ReflectionMethod") { _, self, _ ->
                    PhpValue.PhpBool.of((self?.nativeData as? MethodRefData)?.methodMeta?.isAbstract == true)
                },
                "isfinal" to PhpMethodMeta("isFinal", PhpVisibility.PUBLIC, declaringClassName = "ReflectionMethod") { _, self, _ ->
                    PhpValue.PhpBool.of((self?.nativeData as? MethodRefData)?.methodMeta?.isFinal == true)
                },
                "isconstructor" to PhpMethodMeta("isConstructor", PhpVisibility.PUBLIC, declaringClassName = "ReflectionMethod") { _, self, _ ->
                    PhpValue.PhpBool.of((self?.nativeData as? MethodRefData)?.methodMeta?.name.equals("__construct", ignoreCase = true))
                },
                "isdestructor" to PhpMethodMeta("isDestructor", PhpVisibility.PUBLIC, declaringClassName = "ReflectionMethod") { _, self, _ ->
                    PhpValue.PhpBool.of((self?.nativeData as? MethodRefData)?.methodMeta?.name.equals("__destruct", ignoreCase = true))
                },
                "getnumberofparameters" to PhpMethodMeta("getNumberOfParameters", PhpVisibility.PUBLIC, declaringClassName = "ReflectionMethod") { _, self, _ ->
                    PhpValue.PhpInt(((self?.nativeData as? MethodRefData)?.methodMeta?.numberOfParameters ?: 0).toLong())
                },
                "getnumberofrequiredparameters" to PhpMethodMeta("getNumberOfRequiredParameters", PhpVisibility.PUBLIC, declaringClassName = "ReflectionMethod") { _, self, _ ->
                    PhpValue.PhpInt(((self?.nativeData as? MethodRefData)?.methodMeta?.numberOfRequiredParameters ?: 0).toLong())
                },
                "getparameters" to PhpMethodMeta("getParameters", PhpVisibility.PUBLIC, declaringClassName = "ReflectionMethod") { ctx, self, _ ->
                    val params = (self?.nativeData as? MethodRefData)?.methodMeta?.parameters ?: emptyList()
                    parametersToArray(ctx, reflParamMeta, params)
                },
                "hasreturntype" to PhpMethodMeta("hasReturnType", PhpVisibility.PUBLIC, declaringClassName = "ReflectionMethod") { _, self, _ ->
                    PhpValue.PhpBool.of(!(self?.nativeData as? MethodRefData)?.methodMeta?.returnType.isNullOrEmpty())
                },
                "getreturntype" to PhpMethodMeta("getReturnType", PhpVisibility.PUBLIC, declaringClassName = "ReflectionMethod") { ctx, self, _ ->
                    val meta = (self?.nativeData as? MethodRefData)?.methodMeta ?: return@PhpMethodMeta PhpValue.PhpNull
                    val rt = meta.returnType ?: return@PhpMethodMeta PhpValue.PhpNull
                    createNamedTypeObject(ctx, reflNamedTypeMeta, rt, meta.returnAllowsNull)
                },
                "setaccessible" to PhpMethodMeta("setAccessible", PhpVisibility.PUBLIC, declaringClassName = "ReflectionMethod") { _, _, _ ->
                    PhpValue.PhpNull
                },
                "invoke" to PhpMethodMeta("invoke", PhpVisibility.PUBLIC, declaringClassName = "ReflectionMethod") { ctx, self, args ->
                    val data = self?.nativeData as? MethodRefData ?: return@PhpMethodMeta PhpValue.PhpNull
                    val receiver = args.getOrNull(0)?.get()
                    val callArgs = if (args.size > 1) args.subList(1, args.size) else emptyList()
                    invokeMethodMeta(ctx, data, receiver, callArgs)
                },
                "invokeargs" to PhpMethodMeta("invokeArgs", PhpVisibility.PUBLIC, declaringClassName = "ReflectionMethod") { ctx, self, args ->
                    val data = self?.nativeData as? MethodRefData ?: return@PhpMethodMeta PhpValue.PhpNull
                    val receiver = args.getOrNull(0)?.get()
                    val arr = args.getOrNull(1)?.get() as? PhpValue.PhpArray
                    val callArgs = arr?.values()?.map { PhpLiteralCell(it) } ?: emptyList()
                    invokeMethodMeta(ctx, data, receiver, callArgs)
                },
                "getattributes" to PhpMethodMeta("getAttributes", PhpVisibility.PUBLIC, declaringClassName = "ReflectionMethod") { ctx, self, args ->
                    val meta = (self?.nativeData as? MethodRefData)?.methodMeta
                    filterAttributesToArray(ctx, reflAttributeMeta, meta?.attributes ?: emptyList(), args.getOrNull(0)?.get())
                }
            )
        )

        val reflFunctionMeta = PhpClassMeta(
            name = "ReflectionFunction",
            ownProperties = linkedMapOf(
                "name" to PhpPropertyMeta("name", PhpVisibility.PUBLIC, defaultValue = PhpValue.PhpString.EMPTY, declaringClassName = "ReflectionFunction")
            ),
            ownMethods = linkedMapOf(
                "__construct" to PhpMethodMeta("__construct", PhpVisibility.PUBLIC, declaringClassName = "ReflectionFunction") { ctx, self, args ->
                    val target = args.getOrNull(0)?.get() ?: PhpValue.PhpNull
                    when (target) {
                        is PhpValue.PhpClosure -> {
                            self?.nativeData = target
                            self?.writePropertyRaw("name", PhpValue.PhpString.fromString(target.name ?: "{closure}"))
                        }
                        else -> {
                            val fnName = target.toPhpString(ctx)
                            val norm = PhpIdentifiers.normalizeRegistryName(fnName)
                            val fn = ctx.functions[norm] ?: ctx.engine.functions[norm]
                                ?: throw PhpException("Function $fnName() does not exist")
                            self?.nativeData = fn
                            self?.writePropertyRaw("name", PhpValue.PhpString.fromString(fn.name))
                        }
                    }
                    PhpValue.PhpNull
                },
                "getname" to PhpMethodMeta("getName", PhpVisibility.PUBLIC, declaringClassName = "ReflectionFunction") { _, self, _ ->
                    when (val d = self?.nativeData) {
                        is PhpFunction -> PhpValue.PhpString.fromString(d.name)
                        is PhpValue.PhpClosure -> PhpValue.PhpString.fromString(d.name ?: "{closure}")
                        else -> PhpValue.PhpString.EMPTY
                    }
                },
                "getshortname" to PhpMethodMeta("getShortName", PhpVisibility.PUBLIC, declaringClassName = "ReflectionFunction") { _, self, _ ->
                    val name = when (val d = self?.nativeData) {
                        is PhpFunction -> d.name
                        is PhpValue.PhpClosure -> d.name ?: "{closure}"
                        else -> ""
                    }
                    PhpValue.PhpString.fromString(PhpIdentifiers.shortName(name))
                },
                "getnamespacename" to PhpMethodMeta("getNamespaceName", PhpVisibility.PUBLIC, declaringClassName = "ReflectionFunction") { _, self, _ ->
                    val name = when (val d = self?.nativeData) {
                        is PhpFunction -> d.name
                        is PhpValue.PhpClosure -> d.name ?: ""
                        else -> ""
                    }
                    PhpValue.PhpString.fromString(PhpIdentifiers.namespaceName(name))
                },
                "innamespace" to PhpMethodMeta("inNamespace", PhpVisibility.PUBLIC, declaringClassName = "ReflectionFunction") { _, self, _ ->
                    val name = when (val d = self?.nativeData) {
                        is PhpFunction -> d.name
                        is PhpValue.PhpClosure -> d.name ?: ""
                        else -> ""
                    }
                    PhpValue.PhpBool.of(PhpIdentifiers.namespaceName(name).isNotEmpty())
                },
                "isclosure" to PhpMethodMeta("isClosure", PhpVisibility.PUBLIC, declaringClassName = "ReflectionFunction") { _, self, _ ->
                    PhpValue.PhpBool.of(self?.nativeData is PhpValue.PhpClosure)
                },
                "getnumberofparameters" to PhpMethodMeta("getNumberOfParameters", PhpVisibility.PUBLIC, declaringClassName = "ReflectionFunction") { _, self, _ ->
                    val count = when (val d = self?.nativeData) {
                        is PhpFunction -> d.numberOfParameters
                        is PhpValue.PhpClosure -> d.parameters.size
                        else -> 0
                    }
                    PhpValue.PhpInt(count.toLong())
                },
                "getnumberofrequiredparameters" to PhpMethodMeta("getNumberOfRequiredParameters", PhpVisibility.PUBLIC, declaringClassName = "ReflectionFunction") { _, self, _ ->
                    val count = when (val d = self?.nativeData) {
                        is PhpFunction -> d.numberOfRequiredParameters
                        is PhpValue.PhpClosure -> d.parameters.count { !it.isOptional && !it.hasDefault && !it.isVariadic }
                        else -> 0
                    }
                    PhpValue.PhpInt(count.toLong())
                },
                "getparameters" to PhpMethodMeta("getParameters", PhpVisibility.PUBLIC, declaringClassName = "ReflectionFunction") { ctx, self, _ ->
                    val params = when (val d = self?.nativeData) {
                        is PhpFunction -> d.parameters
                        is PhpValue.PhpClosure -> d.parameters
                        else -> emptyList()
                    }
                    parametersToArray(ctx, reflParamMeta, params)
                },
                "hasreturntype" to PhpMethodMeta("hasReturnType", PhpVisibility.PUBLIC, declaringClassName = "ReflectionFunction") { _, self, _ ->
                    val rt = when (val d = self?.nativeData) {
                        is PhpFunction -> d.returnType
                        is PhpValue.PhpClosure -> d.returnType
                        else -> null
                    }
                    PhpValue.PhpBool.of(!rt.isNullOrEmpty())
                },
                "getreturntype" to PhpMethodMeta("getReturnType", PhpVisibility.PUBLIC, declaringClassName = "ReflectionFunction") { ctx, self, _ ->
                    val rt = when (val d = self?.nativeData) {
                        is PhpFunction -> d.returnType
                        is PhpValue.PhpClosure -> d.returnType
                        else -> null
                    } ?: return@PhpMethodMeta PhpValue.PhpNull
                    createNamedTypeObject(ctx, reflNamedTypeMeta, rt, allowsNull = true)
                },
                "invoke" to PhpMethodMeta("invoke", PhpVisibility.PUBLIC, declaringClassName = "ReflectionFunction") { ctx, self, args ->
                    when (val d = self?.nativeData) {
                        is PhpFunction -> ctx.callFunction(d.name, args)
                        is PhpValue.PhpClosure -> ctx.callCallable(d, args)
                        else -> PhpValue.PhpNull
                    }
                },
                "invokeargs" to PhpMethodMeta("invokeArgs", PhpVisibility.PUBLIC, declaringClassName = "ReflectionFunction") { ctx, self, args ->
                    val arr = args.getOrNull(0)?.get() as? PhpValue.PhpArray
                    val callArgs = arr?.values()?.map { PhpLiteralCell(it) } ?: emptyList()
                    when (val d = self?.nativeData) {
                        is PhpFunction -> ctx.callFunction(d.name, callArgs)
                        is PhpValue.PhpClosure -> ctx.callCallable(d, callArgs)
                        else -> PhpValue.PhpNull
                    }
                },
                "getattributes" to PhpMethodMeta("getAttributes", PhpVisibility.PUBLIC, declaringClassName = "ReflectionFunction") { ctx, self, args ->
                    val attrs = (self?.nativeData as? PhpFunction)?.attributes ?: emptyList()
                    filterAttributesToArray(ctx, reflAttributeMeta, attrs, args.getOrNull(0)?.get())
                }
            )
        )

        val reflClassMeta = PhpClassMeta(
            name = "ReflectionClass",
            ownProperties = linkedMapOf(
                "name" to PhpPropertyMeta("name", PhpVisibility.PUBLIC, defaultValue = PhpValue.PhpString.EMPTY, declaringClassName = "ReflectionClass")
            ),
            ownMethods = linkedMapOf(
                "__construct" to PhpMethodMeta("__construct", PhpVisibility.PUBLIC, declaringClassName = "ReflectionClass") { ctx, self, args ->
                    val arg = args.getOrNull(0)?.get() ?: PhpValue.PhpNull
                    val target = resolveClassTarget(ctx, arg)
                        ?: throw PhpException("Class \"${arg.toPhpString(ctx)}\" does not exist")
                    if (self != null) {
                        self.nativeData = target
                        self.writePropertyRaw("name", PhpValue.PhpString.fromString(target.name))
                    }
                    PhpValue.PhpNull
                },
                "getname" to PhpMethodMeta("getName", PhpVisibility.PUBLIC, declaringClassName = "ReflectionClass") { _, self, _ ->
                    PhpValue.PhpString.fromString((self?.nativeData as? ClassTarget)?.name ?: "")
                },
                "getshortname" to PhpMethodMeta("getShortName", PhpVisibility.PUBLIC, declaringClassName = "ReflectionClass") { _, self, _ ->
                    PhpValue.PhpString.fromString(PhpIdentifiers.shortName((self?.nativeData as? ClassTarget)?.name ?: ""))
                },
                "getnamespacename" to PhpMethodMeta("getNamespaceName", PhpVisibility.PUBLIC, declaringClassName = "ReflectionClass") { _, self, _ ->
                    PhpValue.PhpString.fromString(PhpIdentifiers.namespaceName((self?.nativeData as? ClassTarget)?.name ?: ""))
                },
                "innamespace" to PhpMethodMeta("inNamespace", PhpVisibility.PUBLIC, declaringClassName = "ReflectionClass") { _, self, _ ->
                    PhpValue.PhpBool.of(PhpIdentifiers.namespaceName((self?.nativeData as? ClassTarget)?.name ?: "").isNotEmpty())
                },
                "getparentclass" to PhpMethodMeta("getParentClass", PhpVisibility.PUBLIC, declaringClassName = "ReflectionClass") { ctx, self, _ ->
                    val cls = (self?.nativeData as? ClassTarget.Class)?.meta ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    val parent = cls.parentClass ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    ctx.createObject("ReflectionClass", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(parent.name))))
                },
                "getinterfaces" to PhpMethodMeta("getInterfaces", PhpVisibility.PUBLIC, declaringClassName = "ReflectionClass") { ctx, self, _ ->
                    val ifaces = when (val t = self?.nativeData as? ClassTarget) {
                        is ClassTarget.Class -> t.meta.interfaces
                        is ClassTarget.Interface -> t.meta.parentInterfaces
                        is ClassTarget.Enum -> t.meta.interfaces
                        null -> emptyList()
                    }
                    val out = PhpValue.PhpArray()
                    for (iface in ifaces) {
                        out[iface.name] = ctx.createObject("ReflectionClass", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(iface.name))))
                    }
                    out
                },
                "getinterfacenames" to PhpMethodMeta("getInterfaceNames", PhpVisibility.PUBLIC, declaringClassName = "ReflectionClass") { _, self, _ ->
                    val ifaces = when (val t = self?.nativeData as? ClassTarget) {
                        is ClassTarget.Class -> t.meta.interfaces
                        is ClassTarget.Interface -> t.meta.parentInterfaces
                        is ClassTarget.Enum -> t.meta.interfaces
                        null -> emptyList()
                    }
                    PhpValue.PhpArray().apply {
                        for (iface in ifaces) append(PhpValue.PhpString.fromString(iface.name))
                    }
                },
                "implementsinterface" to PhpMethodMeta("implementsInterface", PhpVisibility.PUBLIC, declaringClassName = "ReflectionClass") { ctx, self, args ->
                    val ifaceNorm = PhpIdentifiers.normalizeRegistryName((args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx))
                    val ok = when (val t = self?.nativeData as? ClassTarget) {
                        is ClassTarget.Class -> t.meta.implementsInterfaceCanonical(ifaceNorm)
                        is ClassTarget.Interface -> t.meta.isSubinterfaceOfCanonical(ifaceNorm)
                        is ClassTarget.Enum -> t.meta.implementsInterfaceCanonical(ifaceNorm)
                        null -> false
                    }
                    PhpValue.PhpBool.of(ok)
                },
                "isinterface" to PhpMethodMeta("isInterface", PhpVisibility.PUBLIC, declaringClassName = "ReflectionClass") { _, self, _ ->
                    PhpValue.PhpBool.of(self?.nativeData is ClassTarget.Interface)
                },
                "isabstract" to PhpMethodMeta("isAbstract", PhpVisibility.PUBLIC, declaringClassName = "ReflectionClass") { _, self, _ ->
                    val t = self?.nativeData as? ClassTarget
                    PhpValue.PhpBool.of(t is ClassTarget.Interface || (t is ClassTarget.Class && t.meta.isAbstract))
                },
                "isfinal" to PhpMethodMeta("isFinal", PhpVisibility.PUBLIC, declaringClassName = "ReflectionClass") { _, self, _ ->
                    val t = self?.nativeData as? ClassTarget
                    PhpValue.PhpBool.of(t is ClassTarget.Enum || (t is ClassTarget.Class && t.meta.isFinal))
                },
                "isreadonly" to PhpMethodMeta("isReadOnly", PhpVisibility.PUBLIC, declaringClassName = "ReflectionClass") { _, self, _ ->
                    val t = self?.nativeData as? ClassTarget
                    PhpValue.PhpBool.of(t is ClassTarget.Class && t.meta.isReadOnly)
                },
                "isenum" to PhpMethodMeta("isEnum", PhpVisibility.PUBLIC, declaringClassName = "ReflectionClass") { _, self, _ ->
                    PhpValue.PhpBool.of(self?.nativeData is ClassTarget.Enum)
                },
                "isinstantiable" to PhpMethodMeta("isInstantiable", PhpVisibility.PUBLIC, declaringClassName = "ReflectionClass") { _, self, _ ->
                    val t = self?.nativeData as? ClassTarget
                    PhpValue.PhpBool.of(t is ClassTarget.Class && !t.meta.isAbstract)
                },
                "issubclassof" to PhpMethodMeta("isSubclassOf", PhpVisibility.PUBLIC, declaringClassName = "ReflectionClass") { ctx, self, args ->
                    val targetNorm = PhpIdentifiers.normalizeRegistryName((args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx))
                    val ok = when (val t = self?.nativeData as? ClassTarget) {
                        is ClassTarget.Class -> t.meta.registryName != targetNorm && t.meta.isSubclassOfCanonical(targetNorm)
                        is ClassTarget.Interface -> t.meta.registryName != targetNorm && t.meta.isSubinterfaceOfCanonical(targetNorm)
                        is ClassTarget.Enum -> t.meta.implementsInterfaceCanonical(targetNorm)
                        null -> false
                    }
                    PhpValue.PhpBool.of(ok)
                },
                "hasmethod" to PhpMethodMeta("hasMethod", PhpVisibility.PUBLIC, declaringClassName = "ReflectionClass") { ctx, self, args ->
                    val mName = PhpIdentifiers.toLowercaseAsciiIfNeeded((args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx))
                    val has = when (val t = self?.nativeData as? ClassTarget) {
                        is ClassTarget.Class -> t.meta.getMethodCanonical(mName) != null
                        is ClassTarget.Interface -> t.meta.hasMethodCanonical(mName)
                        is ClassTarget.Enum -> t.meta.getMethodCanonical(mName) != null
                        null -> false
                    }
                    PhpValue.PhpBool.of(has)
                },
                "getmethod" to PhpMethodMeta("getMethod", PhpVisibility.PUBLIC, declaringClassName = "ReflectionClass") { ctx, self, args ->
                    val mName = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
                    val mCanon = PhpIdentifiers.toLowercaseAsciiIfNeeded(mName)
                    val t = self?.nativeData as? ClassTarget ?: throw PhpException("Uninitialized ReflectionClass")
                    val m = when (t) {
                        is ClassTarget.Class -> t.meta.getMethodCanonical(mCanon)
                        is ClassTarget.Interface -> t.meta.getMethodCanonical(mCanon)
                        is ClassTarget.Enum -> t.meta.getMethodCanonical(mCanon)
                    } ?: throw PhpException("Method ${t.name}::$mName() does not exist")
                    createMethodObject(ctx, reflMethodMeta, t.name, m)
                },
                "getmethods" to PhpMethodMeta("getMethods", PhpVisibility.PUBLIC, declaringClassName = "ReflectionClass") { ctx, self, _ ->
                    val t = self?.nativeData as? ClassTarget ?: return@PhpMethodMeta PhpValue.PhpArray()
                    val methods = when (t) {
                        is ClassTarget.Class -> t.meta.methods.values
                        is ClassTarget.Interface -> t.meta.methods.values
                        is ClassTarget.Enum -> t.meta.methods.values
                    }
                    val out = PhpValue.PhpArray()
                    for (m in methods) out.append(createMethodObject(ctx, reflMethodMeta, t.name, m))
                    out
                },
                "hasproperty" to PhpMethodMeta("hasProperty", PhpVisibility.PUBLIC, declaringClassName = "ReflectionClass") { ctx, self, args ->
                    val pName = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx).removePrefix("$")
                    val cls = (self?.nativeData as? ClassTarget.Class)?.meta
                    PhpValue.PhpBool.of(cls?.getProperty(pName) != null)
                },
                "getproperty" to PhpMethodMeta("getProperty", PhpVisibility.PUBLIC, declaringClassName = "ReflectionClass") { ctx, self, args ->
                    val pName = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx).removePrefix("$")
                    val cls = (self?.nativeData as? ClassTarget.Class)?.meta
                        ?: throw PhpException("Property \$$pName does not exist")
                    val p = cls.getProperty(pName) ?: throw PhpException("Property ${cls.name}::\$$pName does not exist")
                    createPropertyObject(ctx, reflPropertyMeta, cls.name, p)
                },
                "getproperties" to PhpMethodMeta("getProperties", PhpVisibility.PUBLIC, declaringClassName = "ReflectionClass") { ctx, self, _ ->
                    val cls = (self?.nativeData as? ClassTarget.Class)?.meta ?: return@PhpMethodMeta PhpValue.PhpArray()
                    val out = PhpValue.PhpArray()
                    for (p in cls.properties.values) out.append(createPropertyObject(ctx, reflPropertyMeta, cls.name, p))
                    out
                },
                "hasconstant" to PhpMethodMeta("hasConstant", PhpVisibility.PUBLIC, declaringClassName = "ReflectionClass") { ctx, self, args ->
                    val cName = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
                    val has = when (val t = self?.nativeData as? ClassTarget) {
                        is ClassTarget.Class -> t.meta.constants.containsKey(cName)
                        is ClassTarget.Interface -> t.meta.constants.containsKey(cName)
                        is ClassTarget.Enum -> t.meta.constants.containsKey(cName)
                        null -> false
                    }
                    PhpValue.PhpBool.of(has)
                },
                "getconstant" to PhpMethodMeta("getConstant", PhpVisibility.PUBLIC, declaringClassName = "ReflectionClass") { ctx, self, args ->
                    val cName = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
                    val c = when (val t = self?.nativeData as? ClassTarget) {
                        is ClassTarget.Class -> t.meta.constants[cName]?.value
                        is ClassTarget.Interface -> t.meta.constants[cName]?.value
                        is ClassTarget.Enum -> t.meta.constants[cName]?.value
                        null -> null
                    }
                    c ?: PhpValue.PhpBool.FALSE
                },
                "getconstants" to PhpMethodMeta("getConstants", PhpVisibility.PUBLIC, declaringClassName = "ReflectionClass") { _, self, _ ->
                    val map = when (val t = self?.nativeData as? ClassTarget) {
                        is ClassTarget.Class -> t.meta.constants
                        is ClassTarget.Interface -> t.meta.constants
                        is ClassTarget.Enum -> t.meta.constants
                        null -> emptyMap()
                    }
                    val out = PhpValue.PhpArray()
                    for ((k, meta) in map) out[k] = meta.value
                    out
                },
                "getattributes" to PhpMethodMeta("getAttributes", PhpVisibility.PUBLIC, declaringClassName = "ReflectionClass") { ctx, self, args ->
                    val attrs = (self?.nativeData as? ClassTarget)?.attributes ?: emptyList()
                    filterAttributesToArray(ctx, reflAttributeMeta, attrs, args.getOrNull(0)?.get())
                },
                "newinstance" to PhpMethodMeta("newInstance", PhpVisibility.PUBLIC, declaringClassName = "ReflectionClass") { ctx, self, args ->
                    val cls = (self?.nativeData as? ClassTarget.Class)?.meta
                        ?: throw PhpException("Cannot instantiate non-class target")
                    cls.instantiate(ctx, args)
                },
                "newinstanceargs" to PhpMethodMeta("newInstanceArgs", PhpVisibility.PUBLIC, declaringClassName = "ReflectionClass") { ctx, self, args ->
                    val cls = (self?.nativeData as? ClassTarget.Class)?.meta
                        ?: throw PhpException("Cannot instantiate non-class target")
                    val arr = args.getOrNull(0)?.get() as? PhpValue.PhpArray
                    val callArgs = arr?.values()?.map { PhpLiteralCell(it) } ?: emptyList()
                    cls.instantiate(ctx, callArgs)
                },
                "newinstancewithoutconstructor" to PhpMethodMeta("newInstanceWithoutConstructor", PhpVisibility.PUBLIC, declaringClassName = "ReflectionClass") { ctx, self, _ ->
                    val cls = (self?.nativeData as? ClassTarget.Class)?.meta
                        ?: throw PhpException("Cannot instantiate non-class target")
                    cls.instantiateWithoutConstructor(ctx)
                }
            )
        )

        val reflEnumUnitCaseMeta = PhpClassMeta(
            name = "ReflectionEnumUnitCase",
            ownProperties = linkedMapOf(
                "name" to PhpPropertyMeta("name", PhpVisibility.PUBLIC, defaultValue = PhpValue.PhpString.EMPTY, declaringClassName = "ReflectionEnumUnitCase")
            ),
            ownMethods = linkedMapOf(
                "__construct" to PhpMethodMeta("__construct", PhpVisibility.PUBLIC, declaringClassName = "ReflectionEnumUnitCase") { ctx, self, args ->
                    val enumName = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
                    val caseName = (args.getOrNull(1)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
                    val enumMeta = ctx.enums[PhpIdentifiers.normalizeRegistryName(enumName)]
                        ?: throw PhpException("Enum \"$enumName\" does not exist")
                    val caseVal = enumMeta.getCase(caseName) ?: throw PhpException("Case $enumName::$caseName does not exist")
                    self?.nativeData = caseVal
                    self?.writePropertyRaw("name", PhpValue.PhpString.fromString(caseName))
                    PhpValue.PhpNull
                },
                "getname" to PhpMethodMeta("getName", PhpVisibility.PUBLIC, declaringClassName = "ReflectionEnumUnitCase") { _, self, _ ->
                    val c = self?.nativeData as? PhpValue.PhpEnumCase
                    PhpValue.PhpString.fromString(c?.caseName ?: "")
                },
                "getvalue" to PhpMethodMeta("getValue", PhpVisibility.PUBLIC, declaringClassName = "ReflectionEnumUnitCase") { _, self, _ ->
                    (self?.nativeData as? PhpValue.PhpEnumCase) ?: PhpValue.PhpNull
                },
                "getenum" to PhpMethodMeta("getEnum", PhpVisibility.PUBLIC, declaringClassName = "ReflectionEnumUnitCase") { ctx, self, _ ->
                    val c = self?.nativeData as? PhpValue.PhpEnumCase ?: return@PhpMethodMeta PhpValue.PhpNull
                    ctx.createObject("ReflectionEnum", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(c.enumMeta.name))))
                }
            )
        )

        val reflEnumBackedCaseMeta = PhpClassMeta(
            name = "ReflectionEnumBackedCase",
            parentClass = reflEnumUnitCaseMeta,
            ownMethods = linkedMapOf(
                "getbackingvalue" to PhpMethodMeta("getBackingValue", PhpVisibility.PUBLIC, declaringClassName = "ReflectionEnumBackedCase") { _, self, _ ->
                    val c = self?.nativeData as? PhpValue.PhpEnumCase
                    c?.backingValue ?: PhpValue.PhpNull
                }
            )
        )

        val reflEnumMeta = PhpClassMeta(
            name = "ReflectionEnum",
            parentClass = reflClassMeta,
            ownMethods = linkedMapOf(
                "__construct" to PhpMethodMeta("__construct", PhpVisibility.PUBLIC, declaringClassName = "ReflectionEnum") { ctx, self, args ->
                    val arg = args.getOrNull(0)?.get() ?: PhpValue.PhpNull
                    val name = if (arg is PhpValue.PhpEnumCase) arg.enumMeta.name else arg.toPhpString(ctx)
                    val enumMeta = ctx.enums[PhpIdentifiers.normalizeRegistryName(name)]
                        ?: throw PhpException("Enum \"$name\" does not exist")
                    self?.nativeData = ClassTarget.Enum(enumMeta)
                    self?.writePropertyRaw("name", PhpValue.PhpString.fromString(enumMeta.name))
                    PhpValue.PhpNull
                },
                "isbacked" to PhpMethodMeta("isBacked", PhpVisibility.PUBLIC, declaringClassName = "ReflectionEnum") { _, self, _ ->
                    val e = (self?.nativeData as? ClassTarget.Enum)?.meta
                    PhpValue.PhpBool.of(e?.isBacked == true)
                },
                "getbackingtype" to PhpMethodMeta("getBackingType", PhpVisibility.PUBLIC, declaringClassName = "ReflectionEnum") { ctx, self, _ ->
                    val e = (self?.nativeData as? ClassTarget.Enum)?.meta
                    val bt = e?.backingType ?: return@PhpMethodMeta PhpValue.PhpNull
                    createNamedTypeObject(ctx, reflNamedTypeMeta, bt, allowsNull = false)
                },
                "hascase" to PhpMethodMeta("hasCase", PhpVisibility.PUBLIC, declaringClassName = "ReflectionEnum") { ctx, self, args ->
                    val cName = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
                    val e = (self?.nativeData as? ClassTarget.Enum)?.meta
                    PhpValue.PhpBool.of(e?.cases?.containsKey(cName) == true)
                },
                "getcase" to PhpMethodMeta("getCase", PhpVisibility.PUBLIC, declaringClassName = "ReflectionEnum") { ctx, self, args ->
                    val cName = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
                    val e = (self?.nativeData as? ClassTarget.Enum)?.meta ?: throw PhpException("Uninitialized ReflectionEnum")
                    val c = e.getCase(cName) ?: throw PhpException("Case ${e.name}::$cName does not exist")
                    val caseCls = if (c.isBacked) reflEnumBackedCaseMeta else reflEnumUnitCaseMeta
                    PhpValue.PhpObject(caseCls, ctx, c).apply {
                        writePropertyRaw("name", PhpValue.PhpString.fromString(c.caseName))
                    }
                },
                "getcases" to PhpMethodMeta("getCases", PhpVisibility.PUBLIC, declaringClassName = "ReflectionEnum") { ctx, self, _ ->
                    val e = (self?.nativeData as? ClassTarget.Enum)?.meta ?: return@PhpMethodMeta PhpValue.PhpArray()
                    val out = PhpValue.PhpArray()
                    for (c in e.casesList()) {
                        val caseCls = if (c.isBacked) reflEnumBackedCaseMeta else reflEnumUnitCaseMeta
                        val obj = PhpValue.PhpObject(caseCls, ctx, c).apply {
                            writePropertyRaw("name", PhpValue.PhpString.fromString(c.caseName))
                        }
                        out.append(obj)
                    }
                    out
                }
            )
        )

        listOf(
            reflectionMeta,
            reflTypeMeta,
            reflNamedTypeMeta,
            reflAttributeMeta,
            reflParamMeta,
            reflPropertyMeta,
            reflMethodMeta,
            reflFunctionMeta,
            reflClassMeta,
            reflEnumUnitCaseMeta,
            reflEnumBackedCaseMeta,
            reflEnumMeta
        ).forEach(engine::registerClass)
    }

    private fun resolveClassTarget(ctx: PhpContext, target: PhpValue): ClassTarget? = when (target) {
        is PhpValue.PhpObject -> ClassTarget.Class(target.classMeta)
        is PhpValue.PhpEnumCase -> ClassTarget.Enum(target.enumMeta)
        is PhpValue.PhpFiber -> ctx.tryResolveClassCanonical(PhpProtocolNames.FIBER, "Fiber")?.let { ClassTarget.Class(it) }
        else -> {
            val name = target.toPhpString(ctx)
            val norm = PhpIdentifiers.normalizeRegistryName(name)
            ctx.enums[norm]?.let { return ClassTarget.Enum(it) }
            ctx.interfaces[norm]?.let { return ClassTarget.Interface(it) }
            ctx.tryResolveClassCanonical(norm, name)?.let { return ClassTarget.Class(it) }
            null
        }
    }

    private fun resolveCallableParameters(ctx: PhpContext, target: PhpValue): List<PhpParameterMeta> = when (target) {
        is PhpValue.PhpClosure -> target.parameters
        is PhpValue.PhpString -> {
            val s = target.asUtf8String()
            val sep = s.indexOf("::")
            if (sep >= 0) {
                ctx.tryResolveClass(s.substring(0, sep))?.getMethod(s.substring(sep + 2))?.parameters ?: emptyList()
            } else {
                val norm = PhpIdentifiers.normalizeRegistryName(s)
                (ctx.functions[norm] ?: ctx.engine.functions[norm])?.parameters ?: emptyList()
            }
        }
        is PhpValue.PhpArray -> {
            val objOrCls = target[0L] ?: PhpValue.PhpNull
            val methodName = target[1L]?.toPhpString(ctx) ?: ""
            val t = resolveClassTarget(ctx, objOrCls)
            when (t) {
                is ClassTarget.Class -> t.meta.getMethod(methodName)?.parameters ?: emptyList()
                is ClassTarget.Interface -> t.meta.getMethod(methodName)?.parameters ?: emptyList()
                is ClassTarget.Enum -> t.meta.methods[methodName.lowercase()]?.parameters ?: emptyList()
                null -> emptyList()
            }
        }
        else -> emptyList()
    }

    private fun parametersToArray(ctx: PhpContext, paramMetaCls: PhpClassMeta, params: List<PhpParameterMeta>): PhpValue.PhpArray {
        val out = PhpValue.PhpArray(params.size)
        for (p in params) {
            val obj = PhpValue.PhpObject(paramMetaCls, ctx, p)
            obj.writePropertyRaw("name", PhpValue.PhpString.fromString(p.name))
            out.append(obj)
        }
        return out
    }

    private fun createMethodObject(ctx: PhpContext, methodMetaCls: PhpClassMeta, ownerName: String, meta: PhpMethodMeta): PhpValue.PhpObject {
        val obj = PhpValue.PhpObject(methodMetaCls, ctx, MethodRefData(ownerName, meta))
        obj.writePropertyRaw("name", PhpValue.PhpString.fromString(meta.name))
        obj.writePropertyRaw("class", PhpValue.PhpString.fromString(ownerName))
        return obj
    }

    private fun createPropertyObject(ctx: PhpContext, propMetaCls: PhpClassMeta, ownerName: String, meta: PhpPropertyMeta): PhpValue.PhpObject {
        val obj = PhpValue.PhpObject(propMetaCls, ctx, PropertyRefData(ownerName, meta))
        obj.writePropertyRaw("name", PhpValue.PhpString.fromString(meta.name))
        obj.writePropertyRaw("class", PhpValue.PhpString.fromString(ownerName))
        return obj
    }

    private fun createNamedTypeObject(ctx: PhpContext, namedTypeCls: PhpClassMeta, rawType: String, allowsNull: Boolean): PhpValue.PhpObject {
        val nullable = allowsNull || rawType.startsWith("?")
        val clean = rawType.removePrefix("?")
        val builtin = clean.lowercase() in BUILTIN_TYPES
        return PhpValue.PhpObject(namedTypeCls, ctx, TypeData(clean, nullable, builtin))
    }

    private fun filterAttributesToArray(
        ctx: PhpContext,
        attrMetaCls: PhpClassMeta,
        attrs: List<PhpAttributeMeta>,
        filterNameArg: PhpValue?
    ): PhpValue.PhpArray {
        val filterNorm = filterNameArg?.takeIf { it !is PhpValue.PhpNull }?.toPhpString(ctx)?.let {
            PhpIdentifiers.normalizeRegistryName(it)
        }
        val out = PhpValue.PhpArray()
        for (attr in attrs) {
            if (filterNorm == null || PhpIdentifiers.normalizeRegistryName(attr.name) == filterNorm) {
                out.append(PhpValue.PhpObject(attrMetaCls, ctx, attr))
            }
        }
        return out
    }

    private fun invokeMethodMeta(
        ctx: PhpContext,
        data: MethodRefData,
        receiver: PhpValue?,
        args: List<com.nexustools.kphp.runtime.PhpReference>
    ): PhpValue {
        if (data.methodMeta.isStatic || receiver == null || receiver is PhpValue.PhpNull) {
            return ctx.callStaticMethod(data.ownerName, data.methodMeta.name, args)
        }
        return ctx.callMethod(receiver, data.methodMeta.name, args)
    }

    private val BUILTIN_TYPES = setOf(
        "int", "float", "string", "bool", "array", "object", "callable",
        "iterable", "mixed", "void", "never", "null", "false", "true", "self", "static", "parent"
    )
}
