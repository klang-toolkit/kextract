package org.graphiks.kextract.kotlin.builders

import org.graphiks.kextract.Declaration
import org.graphiks.kextract.DeclarationImpl.Skip
import org.graphiks.kextract.Type
import org.graphiks.kextract.kotlin.builders.KotlinObjCClassBuilder.Companion.kotlinName

/**
 * Generates a Kotlin interface wrapper for an Objective-C @protocol declaration.
 *
 * @required methods → abstract fun in the interface.
 * @optional methods → fun with a default body that throws [UnsupportedOperationException].
 * Objective-C class methods and class properties are omitted: concrete wrapper top-level
 * functions provide their static dispatch API without making the interface uncompilable.
 *
 * Example output for `@protocol NSCopying`:
 * ```kotlin
 * interface NSCopying {
 *     fun copyWithZone(zone: MemorySegment): MemorySegment
 *
 *     // @optional
 *     fun description(): MemorySegment =
 *         throw UnsupportedOperationException("Optional ObjC method 'description' not implemented")
 * }
 * ```
 */
class KotlinObjCProtocolBuilder(
    private val builder: SourceBuilder,
    private val toplevel: KotlinToplevelBuilder,
    /** Set of class names that are generated in this run — used to filter out protocol
     *  parents that are actually classes (e.g. NSAccessibilityElement). */
    private val generatedClassNames: Set<String> = emptySet(),
    /** All non-skipped protocols discovered during the TOPLEVEL pre-scan. */
    private val protocolCatalogue: Map<String, Declaration.ObjCProtocol> = emptyMap(),
    /** Protocols selected for a generated pointer-backed receiver adapter. */
    private val receiverProtocols: Set<String> = emptySet(),
) {
    private val typeLowerer = ObjCTypeLowerer(toplevel)

    private data class InheritedCallable(
        val selector: String,
        val parameterTypes: List<String>,
        /** The shared typer signature so override checks never compare recomputed strings. */
        val returnSignature: ObjCReturnSignature,
    )

    fun visitProtocol(decl: Declaration.ObjCProtocol) {
        if (Skip.isPresent(decl)) return

        val protoName = decl.name()

        // KDoc header
        builder.appendLine("/**")
        builder.appendLine(" * Kotlin/JVM interface for Objective-C protocol: $protoName")
        if (decl.protocols().isNotEmpty())
            builder.appendLine(" * Inherits protocols: ${decl.protocols().joinToString()}")
        builder.appendLine(" */")

        // Interface declaration with super-protocols as Kotlin supertypes.
        // Filter out:
        //   - NSObject (it is a class, not a protocol, in the generated Kotlin)
        //   - NSObjectProtocol (implicit for all ObjC objects)
        //   - Any name that is also a generated class (e.g. NSAccessibilityElement)
        val superProtos = kotlinSuperProtocols(decl)
        val superExpr = if (superProtos.isEmpty()) "" else " : ${superProtos.joinToString(", ")}" 
        toplevel.emitPlatformAvailability(builder, decl)
        builder.appendLine("interface $protoName$superExpr {")
        builder.indent()
        // A builder instance emits several protocol interfaces in non-split output. Exact
        // selector deduplication belongs to one protocol interface, not the whole header:
        // two distinct protocols may each require the same selector.
        val emitted = mutableSetOf<String>()
        val callableNames = KotlinCallableNameAllocator()
        val inheritedCallables = reserveInheritedCallables(decl, callableNames)

        for (method in decl.methods()) {
            if (method.isClassMethod()) continue
            val sig = toplevel.objcMemberSignatureKey(false, method.selector())
            if (sig in emitted) continue
            emitted.add(sig)
            emitMethod(protoName, method, callableNames, inheritedCallables)
        }

        for (prop in decl.properties()) {
            if (prop.isClassProperty()) continue
            val getterSig = toplevel.objcMemberSignatureKey(false, prop.getterSelector())
            val setterSig = if (prop.isReadOnly()) null else
                toplevel.objcMemberSignatureKey(false, prop.setterSelector())
            val emitGetter = getterSig !in emitted
            val emitSetter = setterSig != null && setterSig !in emitted
            if (!emitGetter && !emitSetter) continue
            if (emitGetter) emitted.add(getterSig)
            if (emitSetter) emitted.add(requireNotNull(setterSig))
            emitProperty(protoName, prop, emitGetter, emitSetter, callableNames, inheritedCallables)
        }

        builder.unindent()
        builder.appendLine("}")
        builder.appendLine()

        if (protoName in receiverProtocols) emitPointerReceiver(decl)
    }

    /**
     * Emits the narrow adapter needed when an Objective-C callback hands a generated router an
     * untyped `NSObject`, while the public binding exposes a protocol interface.  The adapter is
     * selected explicitly because emitting one for every framework protocol would enlarge the
     * generated API substantially without a callback use case.
     *
     * Protocols with inherited parents are accepted: the adapter implements the full inherited
     * surface with names allocated in the same parent-first order as the interface side, so a
     * child's re-declaration of an inherited member overrides it with the child's declaration.
     */
    private fun emitPointerReceiver(decl: Declaration.ObjCProtocol) {
        val protocolName = decl.name()
        val callableNames = KotlinCallableNameAllocator()
        // Collected parents-first, mirroring the reserveInheritedCallables replay so every
        // inherited override receives the exact name the parent interface declared.
        val members = transitiveReceiverMembers(decl, callableNames)
        val receiverClassName = "${protocolName}PointerReceiver"
        // When typed-return support is active, every generated pointer receiver implements the
        // shared carrier so `P.asMemorySegment()` can unwrap it — including inherited adapters
        // unwrapped through an active parent protocol. Read dynamically from the toplevel: the
        // prescan has already installed the final typing context before any protocol emission.
        val carrierClause = if (toplevel.needsObjCTypedReturnSupport) ", ObjCTypedReturnReceiver" else ""
        builder.appendLine("/**")
        builder.appendLine(" * Generated adapter for a borrowed Objective-C receiver conforming to [$protocolName].")
        builder.appendLine(" * The caller owns the native pointer lifetime and must not retain this adapter past it.")
        builder.appendLine(" */")
        builder.appendLine("private class $receiverClassName(private val ptr: MemorySegment) : $protocolName$carrierClause {")
        builder.indent()
        if (toplevel.needsObjCTypedReturnSupport) {
            builder.appendLine("override val objcTypedReturnPointer: MemorySegment get() = ptr")
            builder.appendLine()
        }

        val emitted = mutableSetOf<Pair<String, List<String>>>()
        for (member in members) {
            if (!emitted.add(member.kotlinName to member.parameterTypes)) continue
            val method = member.method
            if (method != null) {
                emitPointerReceiverMethod(member.protocolName, method, member.kotlinName)
                continue
            }
            val property = requireNotNull(member.property)
            if (member.isSetter) {
                emitPointerReceiverSetter(member.protocolName, property, member.kotlinName)
            } else {
                emitPointerReceiverGetter(member.protocolName, property, member.kotlinName)
            }
        }
        builder.unindent()
        builder.appendLine("}")
        builder.appendLine()
        builder.appendLine("/** Wraps this borrowed native receiver as [$protocolName] without retaining it. */")
        builder.appendLine("fun MemorySegment.as$protocolName(): $protocolName = $receiverClassName(this)")
        builder.appendLine()
        // Explicit unwrap for actually active protocols only, using the exact active set exposed
        // by the toplevel prescan — never approximated from requested flags or catalogue
        // membership. No carrier and no unwrap exist when that set is empty.
        if (protocolName in toplevel.activeObjCTypedReturnProtocolNames) {
            val message = with(toplevel) { "Object does not wrap a native $protocolName receiver".asKotlinString() }
            builder.appendLine("/**")
            builder.appendLine(" * Unwraps the borrowed native pointer behind this [$protocolName].")
            builder.appendLine(" * Does not transfer ownership: the caller keeps the native lifetime rules.")
            builder.appendLine(" * Foreign implementations that do not wrap a native receiver are rejected.")
            builder.appendLine(" */")
            builder.appendLine("fun $protocolName.asMemorySegment(): MemorySegment =")
            builder.indent()
            builder.appendLine("(this as? ObjCTypedReturnReceiver)?.objcTypedReturnPointer")
            builder.indent()
            builder.appendLine("?: throw IllegalArgumentException($message)")
            builder.unindent()
            builder.unindent()
            builder.appendLine()
        }
    }

    /**
     * A single accessor collected for a pointer-backed receiver, with the protocol that declares
     * it and its receiver-local Kotlin name. The declaring protocol drives the type lowering so
     * inherited members lower exactly as their declaring interface does.
     */
    private data class ReceiverMember(
        val protocolName: String,
        val selector: String,
        val parameterTypes: List<String>,
        val kotlinName: String,
        val method: Declaration.ObjCMethod?,
        val property: Declaration.ObjCProperty?,
        val isSetter: Boolean,
    )

    /**
     * Collects the full instance member surface a receiver of [decl] must implement: the
     * protocol's own members plus every inherited protocol ancestor's members. The traversal
     * replays [reserveInheritedCallables] exactly — visited protocols depth-first, parents
     * before their children, per-protocol signature dedup — allocating every name in that
     * order, so the receiver's names match the interface-side allocations.
     *
     * A child's re-declaration replaces the collected inherited entry when it has the same
     * selector and parameter types (same allocated name, child declaration wins), while a
     * type-differing re-declaration is a distinct Kotlin overload and is collected alongside.
     */
    private fun transitiveReceiverMembers(
        decl: Declaration.ObjCProtocol,
        callableNames: KotlinCallableNameAllocator,
    ): List<ReceiverMember> {
        val collected = mutableListOf<ReceiverMember>()
        val visited = mutableSetOf<String>()

        fun upsert(member: ReceiverMember) {
            val index = collected.indexOfFirst {
                it.selector == member.selector && it.parameterTypes == member.parameterTypes
            }
            if (index >= 0) collected[index] = member else collected += member
        }

        fun collectProtocol(protocolName: String) {
            if (!visited.add(protocolName)) return
            val protocol = protocolCatalogue[protocolName]
                ?: throw IllegalStateException(
                    "Objective-C protocol receiver needs protocol parent '$protocolName', " +
                        "but it is not in the protocol catalogue",
                )
            if (Skip.isPresent(protocol)) return

            for (parentName in kotlinSuperProtocols(protocol)) collectProtocol(parentName)

            val emitted = mutableSetOf<String>()
            for (method in protocol.methods()) {
                if (method.isClassMethod()) continue
                val selector = method.selector()
                if (!emitted.add(toplevel.objcMemberSignatureKey(false, selector))) continue
                val parameterTypes = method.parameters().map {
                    lower(protocol.name(), selector, it.type()).kotlinType
                }
                val kotlinName = callableNames.allocate(selector, kotlinName(selector), parameterTypes)
                upsert(ReceiverMember(protocol.name(), selector, parameterTypes, kotlinName, method, null, false))
            }

            for (property in protocol.properties()) {
                if (property.isClassProperty()) continue
                val getter = property.getterSelector()
                if (emitted.add(toplevel.objcMemberSignatureKey(false, getter))) {
                    // Task 5 review N1: the unused getterType local was removed. The getter's
                    // return typing is enforced at emission (emitPointerReceiverGetter routes
                    // through the shared typer); name allocation here uses no parameter types,
                    // and the setter below stays on the raw lowering.
                    val getterName = callableNames.allocate(getter, kotlinName(getter), emptyList())
                    upsert(ReceiverMember(protocol.name(), getter, emptyList(), getterName, null, property, false))
                }
                if (!property.isReadOnly()) {
                    val setter = property.setterSelector()
                    if (emitted.add(toplevel.objcMemberSignatureKey(false, setter))) {
                        val setterType = lower(protocol.name(), setter, property.type()).kotlinType
                        val setterName = callableNames.allocate(
                            setter,
                            kotlinName(setter.removeSuffix(":")),
                            listOf(setterType),
                        )
                        upsert(ReceiverMember(protocol.name(), setter, listOf(setterType), setterName, null, property, true))
                    }
                }
            }
        }

        collectProtocol(decl.name())
        return collected
    }

    private fun emitPointerReceiverMethod(
        protocolName: String,
        method: Declaration.ObjCMethod,
        functionName: String,
    ) {
        val selector = method.selector()
        val parameters = method.parameters()
        // The receiver override return routes through the same typer as the interface
        // descriptor, so the two can never drift apart (no raw MemorySegment twin).
        val returnLowering = lowerMethodReturn(protocolName, method)
        val returnSignature = methodReturnSignature(protocolName, method)
        val parameterList = parameters.mapIndexed { index, parameter ->
            val name = KotlinObjCClassBuilder.escapeIdentifier(parameter.name().ifEmpty { "arg$index" })
            "$name: ${lower(protocolName, selector, parameter.type()).kotlinType}"
        }.joinToString(", ")
        val arguments = parameters.mapIndexed { index, parameter ->
            val name = KotlinObjCClassBuilder.escapeIdentifier(parameter.name().ifEmpty { "arg$index" })
            lower(protocolName, selector, parameter.type()).lowerArgument(name)
        }.joinToString(", ")
        val argumentsExpression = if (arguments.isEmpty()) "" else ", $arguments"
        val returnDeclaration = ": ${returnLowering.kotlinType}"

        returnSignature.nullabilityMarkerKDoc()?.let { builder.appendLine(it) }
        toplevel.emitPlatformAvailability(builder, method)
        builder.appendLine("override fun $functionName($parameterList)$returnDeclaration {")
        builder.indent()
        builder.appendLine("val sel = ObjCRuntime.sel(\"$selector\")")
        val invocation = returnLowering.invocation("ptr", "sel", argumentsExpression)
        builder.appendLine(if (returnLowering.isVoid) invocation else "return $invocation")
        builder.unindent()
        builder.appendLine("}")
        builder.appendLine()
    }

    private fun emitPointerReceiverGetter(
        protocolName: String,
        property: Declaration.ObjCProperty,
        getterName: String,
    ) {
        val getterSelector = property.getterSelector()
        // Same typer as the interface descriptor; the setter below stays raw.
        val propertyLowering = lowerPropertyReturn(protocolName, property)
        val returnSignature = propertyReturnSignature(protocolName, property)
        returnSignature.nullabilityMarkerKDoc()?.let { builder.appendLine(it) }
        toplevel.emitPlatformAvailability(builder, property)
        builder.appendLine("override fun $getterName(): ${propertyLowering.kotlinType} {")
        builder.indent()
        builder.appendLine("val sel = ObjCRuntime.sel(\"$getterSelector\")")
        val invocation = propertyLowering.invocation("ptr", "sel", "")
        builder.appendLine(if (propertyLowering.isVoid) invocation else "return $invocation")
        builder.unindent()
        builder.appendLine("}")
        builder.appendLine()
    }

    private fun emitPointerReceiverSetter(
        protocolName: String,
        property: Declaration.ObjCProperty,
        setterName: String,
    ) {
        val setterSelector = property.setterSelector()
        val propertyLowering = lower(protocolName, setterSelector, property.type())
        toplevel.emitPlatformAvailability(builder, property)
        builder.appendLine("override fun $setterName(value: ${propertyLowering.kotlinType}): Unit {")
        builder.indent()
        builder.appendLine("val sel = ObjCRuntime.sel(\"$setterSelector\")")
        val argument = propertyLowering.lowerArgument("value")
        builder.appendLine("ObjCRuntime.msgSend(null, ptr, sel, $argument)")
        builder.unindent()
        builder.appendLine("}")
        builder.appendLine()
    }

    /**
     * Reserves callables inherited from parent protocols in the child's local interface scope.
     *
     * Protocol interfaces must remain isolated from unrelated protocols, but a child interface
     * has the Kotlin members of all of its protocol ancestors in scope. Replaying each ancestor
     * in parent-first declaration order gives a child-local allocator exactly the same names its
     * inherited members received, including collision suffixes, regardless of header ordering.
     */
    private fun reserveInheritedCallables(
        decl: Declaration.ObjCProtocol,
        callableNames: KotlinCallableNameAllocator,
    ): Set<InheritedCallable> {
        val visited = mutableSetOf<String>()
        val inheritedCallables = mutableSetOf<InheritedCallable>()

        fun reserveProtocol(protocolName: String) {
            if (!visited.add(protocolName)) return
            val protocol = protocolCatalogue[protocolName] ?: return
            if (Skip.isPresent(protocol)) return

            for (parentName in kotlinSuperProtocols(protocol)) reserveProtocol(parentName)

            val emitted = mutableSetOf<String>()
            for (method in protocol.methods()) {
                if (method.isClassMethod()) continue
                val signature = toplevel.objcMemberSignatureKey(false, method.selector())
                if (!emitted.add(signature)) continue
                val parameterTypes = method.parameters().map { lower(protocol.name(), method.selector(), it.type()).kotlinType }
                callableNames.allocate(
                    method.selector(),
                    kotlinName(method.selector()),
                    parameterTypes,
                )
                inheritedCallables.add(
                    InheritedCallable(
                        method.selector(),
                        parameterTypes,
                        methodReturnSignature(protocol.name(), method),
                    ),
                )
            }

            for (property in protocol.properties()) {
                if (property.isClassProperty()) continue
                val getter = property.getterSelector()
                val getterSignature = toplevel.objcMemberSignatureKey(false, getter)
                if (emitted.add(getterSignature)) {
                    callableNames.allocate(getter, kotlinName(getter), emptyList())
                    inheritedCallables.add(
                        InheritedCallable(getter, emptyList(), propertyReturnSignature(protocol.name(), property)),
                    )
                }

                if (!property.isReadOnly()) {
                    val setter = property.setterSelector()
                    val setterSignature = toplevel.objcMemberSignatureKey(false, setter)
                    if (emitted.add(setterSignature)) {
                        // Setter reservation stays on the raw property-type lowering.
                        val rawSetterType = lower(protocol.name(), setter, property.type()).kotlinType
                        callableNames.allocate(
                            setter,
                            kotlinName(setter.removeSuffix(":")),
                            listOf(rawSetterType),
                        )
                        inheritedCallables.add(
                            InheritedCallable(
                                setter,
                                listOf(rawSetterType),
                                ObjCReturnSignature("Unit", null, null),
                            ),
                        )
                    }
                }
            }
        }

        for (parentName in kotlinSuperProtocols(decl)) reserveProtocol(parentName)
        return inheritedCallables
    }

    /**
     * Parent protocols that actually become Kotlin supertypes for [decl]. The same filter must
     * govern both the emitted `: Parent` clause and inherited callable reservations: a filtered
     * Objective-C parent has no Kotlin member that a child declaration can override.
     */
    private fun kotlinSuperProtocols(decl: Declaration.ObjCProtocol): List<String> =
        decl.protocols().filter(::isKotlinSuperProtocol)

    private fun isKotlinSuperProtocol(protocolName: String): Boolean =
        protocolName !in generatedClassNames &&
            protocolName != "NSObject" &&
            !protocolName.endsWith("NSObjectProtocol")

    private fun emitMethod(
        protocolName: String,
        method: Declaration.ObjCMethod,
        callableNames: KotlinCallableNameAllocator,
        inheritedCallables: Set<InheritedCallable>,
    ) {
        val selector = method.selector()
        val params   = method.parameters()
        // Returns route through the shared typer (implicit property accessor methods
        // included); every parameter stays on the raw lowering below.
        val retKotlin = lowerMethodReturn(protocolName, method).kotlinType
        val returnSignature = methodReturnSignature(protocolName, method)
        val retSpelling = method.returnTypeSpelling()

        val paramList = params.mapIndexed { i, p ->
            val pName = KotlinObjCClassBuilder.escapeIdentifier(p.name().ifEmpty { "arg$i" })
            val pType = lower(protocolName, selector, p.type()).kotlinType
            "$pName: $pType"
        }.joinToString(", ")
        val parameterTypes = params.map { lower(protocolName, selector, it.type()).kotlinType }
        val fnName = callableNames.allocate(
            selector,
            kotlinName(selector),
            parameterTypes,
        )
        val overrideModifier = inheritedOverrideModifier(
            inheritedCallables, selector, parameterTypes, returnSignature,
        )

        // Always emit explicit return type, even for Unit: Kotlin infers Nothing from
        // "throw UnsupportedOperationException(...)" when the : Unit is omitted.
        val retDecl = ": $retKotlin"

        // Emit a KDoc comment when the original ObjC return type carries generic information
        // (e.g. "NSArray<NSString *> *") that is erased to MemorySegment in the Kotlin binding.
        if (retSpelling.contains('<')) {
            builder.appendLine("/** @return $retSpelling */")
        }
        // Approved marker for typed returns whose original nullability is UNSPECIFIED/INVALID.
        returnSignature.nullabilityMarkerKDoc()?.let { builder.appendLine(it) }
        toplevel.emitPlatformAvailability(builder, method)
        if (method.isOptional()) {
            // Default implementation: throw UnsupportedOperationException
            builder.appendLine("// @optional")
            builder.appendLine("${overrideModifier}fun $fnName($paramList)$retDecl =")
            builder.indent()
            builder.appendLine("throw UnsupportedOperationException(\"Optional ObjC method '$selector' not implemented\")")
            builder.unindent()
        } else {
            // @required → abstract
            builder.appendLine("${overrideModifier}fun $fnName($paramList)$retDecl")
        }
        builder.appendLine()
    }

    private fun emitProperty(
        protocolName: String,
        prop: Declaration.ObjCProperty,
        emitGetter: Boolean,
        emitSetter: Boolean,
        callableNames: KotlinCallableNameAllocator,
        inheritedCallables: Set<InheritedCallable>,
    ) {
        val propName  = prop.name()
        // The getter routes through the shared typer; the setter stays on the raw lowering.
        val retKotlin = lowerPropertyReturn(protocolName, prop).kotlinType
        val returnSignature = propertyReturnSignature(protocolName, prop)
        val getter    = prop.getterSelector()
        val propTypeSpelling = prop.typeSpelling()

        builder.appendLine("// @property $propName")
        // Emit a KDoc comment when the original ObjC property type carries generic information
        // (e.g. "NSArray<NSString *> *") that is erased to MemorySegment in the Kotlin binding.
        if (propTypeSpelling.contains('<')) {
            builder.appendLine("/** @return $propTypeSpelling */")
        }
        // Standalone protocol interfaces model instance-property accessors as abstract Kotlin
        // overloads. Class-property accessors are exposed by concrete wrapper functions.
        if (emitGetter) {
            returnSignature.nullabilityMarkerKDoc()?.let { builder.appendLine(it) }
            val getterName = callableNames.allocate(getter, kotlinName(getter), emptyList())
            val getterModifier = inheritedOverrideModifier(
                inheritedCallables, getter, emptyList(), returnSignature,
            )
            toplevel.emitPlatformAvailability(builder, prop)
            builder.appendLine("${getterModifier}fun $getterName(): $retKotlin")
        }

        if (emitSetter) {
            val setter    = prop.setterSelector()
            // Setters always stay raw, even when the getter is typed.
            val paramType = lower(protocolName, setter, prop.type()).kotlinType
            val setterName = callableNames.allocate(
                setter,
                kotlinName(setter.removeSuffix(":")),
                listOf(paramType),
            )
            val setterModifier = inheritedOverrideModifier(
                inheritedCallables, setter, listOf(paramType), ObjCReturnSignature("Unit", null, null),
            )
            toplevel.emitPlatformAvailability(builder, prop)
            builder.appendLine("${setterModifier}fun $setterName(value: $paramType)")
        }
        builder.appendLine()
    }

    /** Adds source diagnostics to errors from the generic Objective-C type lowering. */
    private fun lower(protocolName: String, selector: String, type: Type): ObjCTypeLowering = try {
        typeLowerer.lower(type)
    } catch (cause: Exception) {
        throw IllegalStateException(
            "Unsupported Objective-C protocol member $protocolName selector '$selector'",
            cause,
        )
    }

    /**
     * Routes a method return (implicit property accessor methods included) through the
     * shared typer, preserving this builder's contextual error surface.
     */
    private fun lowerMethodReturn(protocolName: String, method: Declaration.ObjCMethod): ObjCTypeLowering = try {
        toplevel.objcReturnTyper.lowerMethod(method)
    } catch (cause: Exception) {
        throw IllegalStateException(
            "Unsupported Objective-C protocol member $protocolName selector '${method.selector()}'",
            cause,
        )
    }

    /**
     * Routes a property getter return through the shared typer, preserving this builder's
     * contextual error surface. Setters never use this path; they stay on raw [lower].
     */
    private fun lowerPropertyReturn(protocolName: String, property: Declaration.ObjCProperty): ObjCTypeLowering = try {
        toplevel.objcReturnTyper.lowerProperty(property)
    } catch (cause: Exception) {
        throw IllegalStateException(
            "Unsupported Objective-C protocol member $protocolName selector '${property.getterSelector()}'",
            cause,
        )
    }

    /** Shared-typer return signature for a method, with the contextual error surface. */
    private fun methodReturnSignature(protocolName: String, method: Declaration.ObjCMethod): ObjCReturnSignature = try {
        toplevel.objcReturnTyper.signature(method)
    } catch (cause: Exception) {
        throw IllegalStateException(
            "Unsupported Objective-C protocol member $protocolName selector '${method.selector()}'",
            cause,
        )
    }

    /** Shared-typer return signature for a property getter, with the contextual error surface. */
    private fun propertyReturnSignature(protocolName: String, property: Declaration.ObjCProperty): ObjCReturnSignature = try {
        toplevel.objcReturnTyper.signature(property)
    } catch (cause: Exception) {
        throw IllegalStateException(
            "Unsupported Objective-C protocol member $protocolName selector '${property.getterSelector()}'",
            cause,
        )
    }

    /**
     * Computes the `override` modifier from the shared signatures: an inherited callable
     * overrides when its signature is compatible with the child declaration's signature per
     * [ObjCReturnTyper.isOverrideCompatible] (legal typed narrowing included).
     */
    private fun inheritedOverrideModifier(
        inheritedCallables: Set<InheritedCallable>,
        selector: String,
        parameterTypes: List<String>,
        returnSignature: ObjCReturnSignature,
    ): String = if (inheritedCallables.any { inherited ->
            inherited.selector == selector &&
                inherited.parameterTypes == parameterTypes &&
                toplevel.objcReturnTyper.isOverrideCompatible(inherited.returnSignature, returnSignature)
        }
    ) {
        "override "
    } else {
        ""
    }
}
