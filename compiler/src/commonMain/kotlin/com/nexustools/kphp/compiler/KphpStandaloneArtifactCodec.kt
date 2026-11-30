package com.nexustools.kphp.compiler

import com.nexustools.jitdynamo.ir.DynamoFormatTemplateDescriptor
import com.nexustools.jitdynamo.ir.DynamoFormatTemplateKind
import com.nexustools.jitdynamo.ir.DynamoPrecompiledArtifactDescriptor
import com.nexustools.jitdynamo.ir.DynamoRegexDescriptor
import com.nexustools.jitdynamo.ir.DynamoRegexDialect
import com.nexustools.kphp.runtime.PhpVisibility

/**
 * Self-contained string codec for [DynamoPrecompiledArtifactDescriptor],
 * [DynamoFormatTemplateDescriptor], [DynamoRegexDescriptor], and raw byte blobs so
 * standalone JAR bundles can materialize precompiled metadata and templates without
 * requiring an external `JvmHooksContext.ModuleContext` registration.
 */
object KphpStandaloneArtifactCodec {
    fun encodeBytesLatin1(bytes: ByteArray): String =
        CharArray(bytes.size) { idx -> (bytes[idx].toInt() and 0xFF).toChar() }.concatToString()

    fun decodeBytesLatin1(text: String): ByteArray =
        ByteArray(text.length) { idx -> text[idx].code.toByte() }

    fun encodeFormatTemplate(desc: DynamoFormatTemplateDescriptor): String {
        val w = Writer()
        w.str(desc.kind.name)
        w.str(desc.rawPattern)
        w.strList(desc.segments)
        return w.toString()
    }

    fun decodeFormatTemplate(encoded: String): DynamoFormatTemplateDescriptor {
        val r = Reader(encoded)
        val kind = DynamoFormatTemplateKind.valueOf(r.str())
        val rawPattern = r.str()
        val segments = r.strList()
        return DynamoFormatTemplateDescriptor(kind = kind, rawPattern = rawPattern, segments = segments)
    }

    fun encodeRegex(desc: DynamoRegexDescriptor): String {
        val w = Writer()
        w.str(desc.pattern)
        w.str(desc.flags)
        w.str(desc.dialect.name)
        w.int(desc.delimiter.code)
        w.int(desc.namedGroups.size)
        for ((k, v) in desc.namedGroups) {
            w.str(k)
            w.int(v)
        }
        return w.toString()
    }

    fun decodeRegex(encoded: String): DynamoRegexDescriptor {
        val r = Reader(encoded)
        val pattern = r.str()
        val flags = r.str()
        val dialect = DynamoRegexDialect.valueOf(r.str())
        val delimiter = r.int().toChar()
        val groupCount = r.int()
        val namedGroups = LinkedHashMap<String, Int>(groupCount)
        repeat(groupCount) {
            namedGroups[r.str()] = r.int()
        }
        return DynamoRegexDescriptor(
            pattern = pattern,
            flags = flags,
            dialect = dialect,
            delimiter = delimiter,
            namedGroups = namedGroups
        )
    }

    fun encodeArtifact(desc: DynamoPrecompiledArtifactDescriptor): String {
        val w = Writer()
        w.str(desc.kindTag)
        w.str(desc.key)
        when (desc.kindTag) {
            KphpArtifactKinds.PRECOMPILED_STRING -> Unit
            KphpArtifactKinds.TYPE_SPEC -> Unit
            KphpArtifactKinds.STRICT_VALUE_SET -> {
                @Suppress("UNCHECKED_CAST")
                val vals = (desc.payload["values"] as? List<Any?>).orEmpty()
                w.int(vals.size)
                for (v in vals) w.literal(v)
            }
            KphpArtifactKinds.ARRAY_KEY_SET -> {
                @Suppress("UNCHECKED_CAST")
                val intKeys = (desc.payload["intKeys"] as? List<Long>).orEmpty()
                @Suppress("UNCHECKED_CAST")
                val strKeys = (desc.payload["strKeys"] as? List<String>).orEmpty()
                w.int(intKeys.size)
                for (k in intKeys) w.long(k)
                w.strList(strKeys)
            }
            KphpArtifactKinds.CONST_ARRAY_TEMPLATE -> {
                val payload = desc.payload["entries"] as? KphpArtifactKinds.ConstArrayPayload
                    ?: KphpArtifactKinds.ConstArrayPayload(emptyList())
                w.constArrayPayload(payload)
            }
            KphpStructuredClassDesc.KIND_FUNCTION,
            KphpStructuredClassDesc.KIND_INTERFACE,
            KphpStructuredClassDesc.KIND_TRAIT,
            KphpStructuredClassDesc.KIND_CLASS,
            KphpStructuredClassDesc.KIND_ENUM -> {
                val structured = desc.payload[KphpStructuredClassDesc.PAYLOAD_KEY] as KphpStructuredClassDesc
                writeStructuredDesc(w, structured)
            }
            else -> throw UnsupportedOperationException("Standalone JAR artifact kind '${desc.kindTag}' is not serializable")
        }
        return w.toString()
    }

    fun decodeArtifact(encoded: String): DynamoPrecompiledArtifactDescriptor {
        val r = Reader(encoded)
        val kindTag = r.str()
        val key = r.str()
        return when (kindTag) {
            KphpArtifactKinds.PRECOMPILED_STRING -> KphpArtifactKinds.precompiledStringDescriptor(key)
            KphpArtifactKinds.TYPE_SPEC -> DynamoPrecompiledArtifactDescriptor(kindTag = kindTag, key = key)
            KphpArtifactKinds.STRICT_VALUE_SET -> {
                val count = r.int()
                val vals = ArrayList<Any?>(count)
                repeat(count) { vals.add(r.literal()) }
                KphpPrecompiledHashSet.descriptorForStrictValues(key, vals)
            }
            KphpArtifactKinds.ARRAY_KEY_SET -> {
                val intCount = r.int()
                val intKeys = ArrayList<Long>(intCount)
                repeat(intCount) { intKeys.add(r.long()) }
                val strKeys = r.strList()
                KphpPrecompiledHashSet.descriptorForArrayKeys(key, intKeys, strKeys)
            }
            KphpArtifactKinds.CONST_ARRAY_TEMPLATE -> {
                val payload = r.constArrayPayload()
                KphpArtifactKinds.constArrayTemplateDescriptor(key, payload.entries)
            }
            KphpStructuredClassDesc.KIND_FUNCTION,
            KphpStructuredClassDesc.KIND_INTERFACE,
            KphpStructuredClassDesc.KIND_TRAIT,
            KphpStructuredClassDesc.KIND_CLASS,
            KphpStructuredClassDesc.KIND_ENUM -> readStructuredDesc(r, kindTag).toArtifactDescriptor()
            else -> throw UnsupportedOperationException("Unsupported standalone JAR artifact kind '$kindTag'")
        }
    }

    private fun writeStructuredDesc(w: Writer, desc: KphpStructuredClassDesc) {
        when (desc) {
            is KphpStructuredClassDesc.FunctionMetaDesc -> {
                w.str(desc.phpName)
                w.str(desc.registryName)
                w.str(desc.compiledFnId)
                w.paramList(desc.params)
                w.str(desc.declFile)
                w.int(desc.declLine)
            }
            is KphpStructuredClassDesc.InterfaceMetaDesc -> {
                w.str(desc.name)
                w.strList(desc.parentInterfaces)
                w.constList(desc.constants)
            }
            is KphpStructuredClassDesc.TraitMetaDesc -> {
                w.str(desc.name)
                w.strList(desc.usedTraits)
                w.propList(desc.properties)
                w.methodList(desc.methods)
                w.constList(desc.constants)
                w.adaptList(desc.adaptations)
            }
            is KphpStructuredClassDesc.ClassMetaDesc -> {
                w.str(desc.name)
                w.optStr(desc.parentName)
                w.strList(desc.interfaces)
                w.strList(desc.traits)
                w.bool(desc.isAbstract)
                w.bool(desc.isFinal)
                w.bool(desc.isReadOnly)
                w.propList(desc.properties)
                w.methodList(desc.methods)
                w.constList(desc.constants)
                w.adaptList(desc.adaptations)
                w.attrList(desc.attributes)
            }
            is KphpStructuredClassDesc.EnumMetaDesc -> {
                w.str(desc.name)
                w.optStr(desc.backingType)
                w.strList(desc.interfaces)
                w.strList(desc.traits)
                w.int(desc.cases.size)
                for (c in desc.cases) {
                    w.str(c.name)
                    w.literal(c.backingLiteral)
                }
                w.methodList(desc.methods)
                w.constList(desc.constants)
                w.adaptList(desc.adaptations)
                w.attrList(desc.attributes)
            }
        }
    }

    private fun readStructuredDesc(r: Reader, kindTag: String): KphpStructuredClassDesc = when (kindTag) {
        KphpStructuredClassDesc.KIND_FUNCTION -> KphpStructuredClassDesc.FunctionMetaDesc(
            phpName = r.str(),
            registryName = r.str(),
            compiledFnId = r.str(),
            params = r.paramList(),
            declFile = r.str(),
            declLine = r.int()
        )
        KphpStructuredClassDesc.KIND_INTERFACE -> KphpStructuredClassDesc.InterfaceMetaDesc(
            name = r.str(),
            parentInterfaces = r.strList(),
            constants = r.constList()
        )
        KphpStructuredClassDesc.KIND_TRAIT -> KphpStructuredClassDesc.TraitMetaDesc(
            name = r.str(),
            usedTraits = r.strList(),
            properties = r.propList(),
            methods = r.methodList(),
            constants = r.constList(),
            adaptations = r.adaptList()
        )
        KphpStructuredClassDesc.KIND_CLASS -> KphpStructuredClassDesc.ClassMetaDesc(
            name = r.str(),
            parentName = r.optStr(),
            interfaces = r.strList(),
            traits = r.strList(),
            isAbstract = r.bool(),
            isFinal = r.bool(),
            isReadOnly = r.bool(),
            properties = r.propList(),
            methods = r.methodList(),
            constants = r.constList(),
            adaptations = r.adaptList(),
            attributes = r.attrList()
        )
        KphpStructuredClassDesc.KIND_ENUM -> KphpStructuredClassDesc.EnumMetaDesc(
            name = r.str(),
            backingType = r.optStr(),
            interfaces = r.strList(),
            traits = r.strList(),
            cases = List(r.int()) { KphpStructuredClassDesc.EnumCaseDesc(r.str(), r.literal()) },
            methods = r.methodList(),
            constants = r.constList(),
            adaptations = r.adaptList(),
            attributes = r.attrList()
        )
        else -> throw IllegalStateException("Unexpected structured desc kind '$kindTag'")
    }

    private class Writer {
        private val sb = StringBuilder()

        fun str(s: String) {
            sb.append(s.length).append(':').append(s)
        }

        fun optStr(s: String?) {
            if (s == null) sb.append('N') else {
                sb.append('S')
                str(s)
            }
        }

        fun int(v: Int) {
            str(v.toString())
        }

        fun long(v: Long) {
            str(v.toString())
        }

        fun bool(v: Boolean) {
            sb.append(if (v) '1' else '0')
        }

        fun strList(list: List<String>) {
            int(list.size)
            for (s in list) str(s)
        }

        fun literal(v: Any?) {
            when (v) {
                null -> sb.append('n')
                is Boolean -> { sb.append('b'); bool(v) }
                is Long -> { sb.append('l'); long(v) }
                is Int -> { sb.append('l'); long(v.toLong()) }
                is Double -> { sb.append('d'); long(v.toRawBits()) }
                is String -> { sb.append('s'); str(v) }
                is KphpArtifactKinds.ConstArrayPayload -> {
                    sb.append('a')
                    constArrayPayload(v)
                }
                else -> { sb.append('s'); str(v.toString()) }
            }
        }

        fun constArrayPayload(payload: KphpArtifactKinds.ConstArrayPayload) {
            int(payload.entries.size)
            for (e in payload.entries) {
                when {
                    e.intKey != null -> { sb.append('I'); long(e.intKey) }
                    e.strKey != null -> { sb.append('K'); str(e.strKey) }
                    else -> sb.append('A')
                }
                literal(e.value)
            }
        }

        fun paramList(params: List<KphpStructuredClassDesc.ParamDesc>) {
            int(params.size)
            for (p in params) {
                str(p.name)
                int(p.position)
                bool(p.byRef)
                bool(p.isVariadic)
                bool(p.hasDefault)
                literal(p.defaultLiteral)
                optStr(p.typeSpec?.rawSpec)
                optStr(p.defaultInitFnId)
            }
        }

        fun propList(props: List<KphpStructuredClassDesc.PropertyDesc>) {
            int(props.size)
            for (p in props) {
                str(p.name)
                int(p.visibility.ordinal)
                bool(p.isStatic)
                bool(p.isReadOnly)
                literal(p.defaultLiteral)
                optStr(p.getHookFnId)
                optStr(p.setHookFnId)
                optStr(p.defaultInitFnId)
            }
        }

        fun methodList(methods: List<KphpStructuredClassDesc.MethodDesc>) {
            int(methods.size)
            for (m in methods) {
                str(m.name)
                str(m.canonicalLowerName)
                str(m.compiledFnId)
                int(m.visibility.ordinal)
                bool(m.isStatic)
                bool(m.isAbstract)
                bool(m.isFinal)
                paramList(m.params)
                str(m.declFile)
                int(m.declLine)
            }
        }

        fun constList(consts: List<KphpStructuredClassDesc.ConstDesc>) {
            int(consts.size)
            for (c in consts) {
                str(c.name)
                literal(c.literalValue)
                int(c.visibility.ordinal)
                bool(c.isFinal)
                optStr(c.defaultInitFnId)
            }
        }

        fun adaptList(adapts: List<KphpStructuredClassDesc.TraitAdaptDesc>) {
            int(adapts.size)
            for (a in adapts) {
                when (a) {
                    is KphpStructuredClassDesc.TraitAdaptDesc.InsteadOf -> {
                        sb.append('I')
                        optStr(a.traitName)
                        str(a.methodName)
                        strList(a.excludedTraits)
                    }
                    is KphpStructuredClassDesc.TraitAdaptDesc.Alias -> {
                        sb.append('A')
                        optStr(a.traitName)
                        str(a.methodName)
                        optStr(a.alias)
                        if (a.newVisibility == null) sb.append('N') else {
                            sb.append('V')
                            int(a.newVisibility.ordinal)
                        }
                    }
                }
            }
        }

        fun attrList(attrs: List<KphpStructuredClassDesc.AttributeDesc>) {
            int(attrs.size)
            for (a in attrs) {
                str(a.name)
                int(a.rawArgs.size)
                for (arg in a.rawArgs) literal(arg)
            }
        }

        override fun toString(): String = sb.toString()
    }

    private class Reader(private val input: String) {
        private var pos = 0

        fun str(): String {
            val colon = input.indexOf(':', pos)
            if (colon < 0) throw IllegalArgumentException("Corrupt encoded artifact at $pos")
            val len = input.substring(pos, colon).toInt()
            val start = colon + 1
            pos = start + len
            return input.substring(start, pos)
        }

        fun optStr(): String? = when (input[pos++]) {
            'N' -> null
            'S' -> str()
            else -> throw IllegalArgumentException("Corrupt optional string marker at $pos")
        }

        fun int(): Int = str().toInt()

        fun long(): Long = str().toLong()

        fun bool(): Boolean = input[pos++] == '1'

        fun strList(): List<String> = List(int()) { str() }

        fun literal(): Any? = when (input[pos++]) {
            'n' -> null
            'b' -> bool()
            'l' -> long()
            'd' -> Double.fromBits(long())
            's' -> str()
            'a' -> constArrayPayload()
            else -> throw IllegalArgumentException("Corrupt literal marker at $pos")
        }

        fun constArrayPayload(): KphpArtifactKinds.ConstArrayPayload {
            val size = int()
            val entries = ArrayList<KphpArtifactKinds.ConstArrayEntry>(size)
            repeat(size) {
                val intKey: Long?
                val strKey: String?
                when (input[pos++]) {
                    'I' -> { intKey = long(); strKey = null }
                    'K' -> { intKey = null; strKey = str() }
                    'A' -> { intKey = null; strKey = null }
                    else -> throw IllegalArgumentException("Corrupt array key marker at $pos")
                }
                entries.add(KphpArtifactKinds.ConstArrayEntry(intKey = intKey, strKey = strKey, value = literal()))
            }
            return KphpArtifactKinds.ConstArrayPayload(entries)
        }

        fun paramList(): List<KphpStructuredClassDesc.ParamDesc> = List(int()) {
            val name = str()
            val position = int()
            val byRef = bool()
            val isVariadic = bool()
            val hasDefault = bool()
            val defLit = literal()
            val typeSpec = optStr()?.let { KphpParsedTypeSpec.parse(it) }
            val defInit = optStr()
            KphpStructuredClassDesc.ParamDesc(
                name = name,
                position = position,
                byRef = byRef,
                isVariadic = isVariadic,
                hasDefault = hasDefault,
                defaultLiteral = defLit,
                typeSpec = typeSpec,
                defaultInitFnId = defInit
            )
        }

        fun propList(): List<KphpStructuredClassDesc.PropertyDesc> = List(int()) {
            KphpStructuredClassDesc.PropertyDesc(
                name = str(),
                visibility = PhpVisibility.entries[int()],
                isStatic = bool(),
                isReadOnly = bool(),
                defaultLiteral = literal(),
                getHookFnId = optStr(),
                setHookFnId = optStr(),
                defaultInitFnId = optStr()
            )
        }

        fun methodList(): List<KphpStructuredClassDesc.MethodDesc> = List(int()) {
            KphpStructuredClassDesc.MethodDesc(
                name = str(),
                canonicalLowerName = str(),
                compiledFnId = str(),
                visibility = PhpVisibility.entries[int()],
                isStatic = bool(),
                isAbstract = bool(),
                isFinal = bool(),
                params = paramList(),
                declFile = str(),
                declLine = int()
            )
        }

        fun constList(): List<KphpStructuredClassDesc.ConstDesc> = List(int()) {
            KphpStructuredClassDesc.ConstDesc(
                name = str(),
                literalValue = literal(),
                visibility = PhpVisibility.entries[int()],
                isFinal = bool(),
                defaultInitFnId = optStr()
            )
        }

        fun adaptList(): List<KphpStructuredClassDesc.TraitAdaptDesc> = List(int()) {
            when (input[pos++]) {
                'I' -> KphpStructuredClassDesc.TraitAdaptDesc.InsteadOf(optStr(), str(), strList())
                'A' -> KphpStructuredClassDesc.TraitAdaptDesc.Alias(
                    traitName = optStr(),
                    methodName = str(),
                    alias = optStr(),
                    newVisibility = when (input[pos++]) {
                        'N' -> null
                        'V' -> PhpVisibility.entries[int()]
                        else -> throw IllegalArgumentException("Corrupt visibility marker at $pos")
                    }
                )
                else -> throw IllegalArgumentException("Corrupt adapt marker at $pos")
            }
        }

        fun attrList(): List<KphpStructuredClassDesc.AttributeDesc> = List(int()) {
            KphpStructuredClassDesc.AttributeDesc(
                name = str(),
                rawArgs = List(int()) { literal() }
            )
        }
    }
}
