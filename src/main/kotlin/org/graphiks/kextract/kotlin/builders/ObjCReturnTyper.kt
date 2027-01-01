package org.graphiks.kextract.kotlin.builders

import org.graphiks.kextract.Declaration

/*
 * Visibility note (applies to every type in this file): these types are public rather than
 * internal because kextract tests reference kmain types without a friend-path association
 * (see KextractTool.parseForGeneration for the same precedent). The Task 4 brief mandates
 * direct decision-matrix tests in src/test/kotlin, which is a separate compilation module.
 */

/**
 * Identity key for one Objective-C member redeclaration node.
 *
 * Deliberately uses `===` declaration identity: the base [DeclarationImpl.equals] is
 * name-based and therefore unsuitable for distinguishing redeclarations. The selector and
 * raw parameter list distinguish getters/methods and overloads; the key never contains a
 * typed return string, so [ObjCReturnTyper.lowerMethod] and [ObjCReturnTyper.lowerProperty]
 * can reconstruct it without an owner argument.
 */
class ObjCMemberKey(
    val declaration: Declaration,
    val selector: String,
    val parameterTypes: List<String>,
    val isClassMember: Boolean,
) {
    override fun equals(other: Any?): Boolean =
        other is ObjCMemberKey && declaration === other.declaration &&
            selector == other.selector && parameterTypes == other.parameterTypes &&
            isClassMember == other.isClassMember

    override fun hashCode(): Int {
        var result = 31 * System.identityHashCode(declaration) + selector.hashCode()
        result = 31 * result + parameterTypes.hashCode()
        result = 31 * result + isClassMember.hashCode()
        return result
    }
}

/**
 * Immutable typing context installed by the TOPLEVEL prescan before any member emission.
 *
 * [emittedProtocolNames] is the protocol catalogue minus generated class names;
 * [receiverProtocolNames] is emitted intersect the receiver options; [activeTypedProtocolNames]
 * is receivers intersect the requested typed options. [forcedRawMembers] is the planner's
 * connected-group fallback set. [initialized] is false only for [EMPTY].
 */
data class ObjCReturnTypingContext(
    val emittedProtocolNames: Set<String>,
    val receiverProtocolNames: Set<String>,
    val requestedTypedProtocolNames: Set<String>,
    val activeTypedProtocolNames: Set<String>,
    val forcedRawMembers: Set<ObjCMemberKey>,
    val initialized: Boolean,
) {
    companion object {
        val EMPTY = ObjCReturnTypingContext(
            emptySet(), emptySet(), emptySet(), emptySet(), emptySet(), initialized = false,
        )
    }
}

/**
 * The return-type decision for one member. [typedProtocol] and [nullability] are null exactly
 * for raw decisions; a typed decision carries the single protocol and the declaration's
 * original nullability so later emission can render the unspecified-nullability KDoc marker.
 */
data class ObjCReturnSignature(
    val kotlinType: String,
    val typedProtocol: String?,
    val nullability: Declaration.ObjCNullability?,
)

/**
 * Declaration-aware Objective-C return typer. Owns the single decision sequence for
 * direct single-protocol `id<P>` returns; every later builder task consumes this API.
 *
 * Decision sequence: base raw lowering → declaration-identity [ObjCMemberKey] checked
 * against [ObjCReturnTypingContext.forcedRawMembers] → direct structured metadata with
 * exactly one protocol → membership in the requested, receiver, active, and emitted
 * protocol sets (emitted membership excludes generated-class name collisions) → `P` only
 * for NON_NULL, `P?` for every other nullability → NULL reconstruction composed around
 * the base reconstruction exactly once. Every other case returns the base lowering
 * unchanged. Parameters and property setters never pass through this typer.
 */
class ObjCReturnTyper(
    private val baseLowerer: ObjCTypeLowerer,
    private val context: ObjCReturnTypingContext,
) {
    fun lowerMethod(method: Declaration.ObjCMethod): ObjCTypeLowering = decideMethod(method).lowering

    fun lowerProperty(property: Declaration.ObjCProperty): ObjCTypeLowering =
        decideProperty(property).lowering

    fun signature(method: Declaration.ObjCMethod): ObjCReturnSignature = decideMethod(method).signature

    fun signature(property: Declaration.ObjCProperty): ObjCReturnSignature =
        decideProperty(property).signature

    /**
     * Override compatibility between two candidate signatures. Two raw signatures are
     * compatible when their raw Kotlin types agree. Two typed signatures must name the
     * same protocol and have compatible nullability: a child NON_NULL may override a
     * parent whose effective type is nullable (NULLABLE, UNSPECIFIED, or INVALID), while
     * a child nullable return over a parent NON_NULL (widening) is incompatible. Any
     * typed/raw mismatch is incompatible.
     */
    fun isOverrideCompatible(parent: ObjCReturnSignature, child: ObjCReturnSignature): Boolean {
        val parentProtocol = parent.typedProtocol
        val childProtocol = child.typedProtocol
        if (parentProtocol == null && childProtocol == null) {
            return parent.kotlinType == child.kotlinType
        }
        if (parentProtocol == null || childProtocol == null) return false
        if (parentProtocol != childProtocol) return false
        val parentNonNull = parent.nullability == Declaration.ObjCNullability.NON_NULL
        val childNonNull = child.nullability == Declaration.ObjCNullability.NON_NULL
        return !parentNonNull || childNonNull
    }

    /** Rebuilds the declaration-identity key for a method (selector + raw parameter types). */
    internal fun keyOf(method: Declaration.ObjCMethod): ObjCMemberKey = ObjCMemberKey(
        method,
        method.selector(),
        method.parameters().map { baseLowerer.lower(it.type()).kotlinType },
        method.isClassMethod(),
    )

    /** Rebuilds the declaration-identity key for a property getter (getter selector, no parameters). */
    internal fun keyOf(property: Declaration.ObjCProperty): ObjCMemberKey = ObjCMemberKey(
        property,
        property.getterSelector(),
        emptyList(),
        property.isClassProperty(),
    )

    private data class Decision(val lowering: ObjCTypeLowering, val signature: ObjCReturnSignature)

    private fun decideMethod(method: Declaration.ObjCMethod): Decision = decide(
        base = baseLowerer.lower(method.returnType()),
        key = keyOf(method),
        metadata = method.returnProtocolQualifiedType(),
        nullability = method.returnNullability(),
        selector = method.selector(),
    )

    private fun decideProperty(property: Declaration.ObjCProperty): Decision = decide(
        base = baseLowerer.lower(property.type()),
        key = keyOf(property),
        metadata = property.typeProtocolQualifiedType(),
        nullability = property.typeNullability(),
        selector = property.getterSelector(),
    )

    private fun decide(
        base: ObjCTypeLowering,
        key: ObjCMemberKey,
        metadata: Declaration.ObjCProtocolQualifiedType,
        nullability: Declaration.ObjCNullability,
        selector: String,
    ): Decision {
        val rawSignature = ObjCReturnSignature(base.kotlinType, typedProtocol = null, nullability = null)
        if (key in context.forcedRawMembers) return Decision(base, rawSignature)
        if (!metadata.isDirectId || metadata.protocolNames.size != 1) return Decision(base, rawSignature)
        val protocol = metadata.protocolNames.single()
        if (protocol !in context.requestedTypedProtocolNames) return Decision(base, rawSignature)
        if (protocol !in context.receiverProtocolNames) return Decision(base, rawSignature)
        if (protocol !in context.activeTypedProtocolNames) return Decision(base, rawSignature)
        if (protocol !in context.emittedProtocolNames) return Decision(base, rawSignature)
        val nonNull = nullability == Declaration.ObjCNullability.NON_NULL
        val kotlinType = if (nonNull) protocol else "$protocol?"
        val signature = ObjCReturnSignature(kotlinType, protocol, nullability)
        val lowering = base.withReturnType(kotlinType) { rawValue ->
            // Compose the base reconstruction exactly once so the native message is
            // evaluated a single time; the wrapper only adds the NULL policy and the
            // borrowed adapter call (no retain/release/autorelease).
            typedReconstruction(base.reconstruct(rawValue), selector, protocol, nonNull)
        }
        return Decision(lowering, signature)
    }

    private fun typedReconstruction(
        rawSegment: String,
        selector: String,
        protocol: String,
        nonNull: Boolean,
    ): String {
        val adapter = "value.as${protocol}()"
        return if (nonNull) {
            val message = baseLowerer.kotlinStringLiteral(
                "Objective-C return $selector violated nonnull contract for $protocol",
            )
            "($rawSegment).let { value -> " +
                "if (value == MemorySegment.NULL) throw IllegalStateException($message) " +
                "else $adapter }"
        } else {
            "($rawSegment).let { value -> " +
                "if (value == MemorySegment.NULL) null else $adapter }"
        }
    }
}

/**
 * Hierarchy fallback planner. Before emission, walks class superclass edges and protocol
 * parent edges; for each same-selector/same-raw-parameter redeclaration it compares the
 * candidate signatures from the provisional typer. Incompatible pairs connect their nodes,
 * and the entire connected component is marked in [forcedRawMembers], so a final context
 * containing that set makes every member of a conflicting group lower raw. Legal narrowing
 * (child NON_NULL over a nullable parent) stays typed.
 */
class ObjCReturnTypingPlanner(
    private val classHierarchy: Map<String, String?>,
    private val classCatalogue: Map<String, Declaration.ObjCClass>,
    private val protocolCatalogue: Map<String, Declaration.ObjCProtocol>,
) {
    private data class MemberNode(val key: ObjCMemberKey, val signature: ObjCReturnSignature)

    private data class Edge(val ancestor: MemberNode, val descendant: MemberNode)

    fun forcedRawMembers(provisionalTyper: ObjCReturnTyper): Set<ObjCMemberKey> {
        val classMembers = classCatalogue.mapValues { (_, cls) ->
            memberNodes(cls.methods(), cls.properties(), provisionalTyper)
        }
        val protocolMembers = protocolCatalogue.mapValues { (_, protocol) ->
            memberNodes(protocol.methods(), protocol.properties(), provisionalTyper)
        }
        val edges = mutableListOf<Edge>()

        // Class superclass edges, walked transitively with a cycle guard.
        for ((className, nodes) in classMembers) {
            val visited = mutableSetOf(className)
            var ancestorName = classHierarchy[className]
            while (ancestorName != null && visited.add(ancestorName)) {
                classMembers[ancestorName]?.let { ancestorNodes ->
                    connect(ancestorNodes, nodes, edges)
                }
                ancestorName = classHierarchy[ancestorName]
            }
        }

        // Protocol parent edges, walked transitively with a cycle guard.
        for ((protocolName, nodes) in protocolMembers) {
            val visited = mutableSetOf(protocolName)
            val queue = ArrayDeque(protocolCatalogue[protocolName]?.protocols().orEmpty())
            while (queue.isNotEmpty()) {
                val parentName = queue.removeFirst()
                if (!visited.add(parentName)) continue
                protocolMembers[parentName]?.let { parentNodes ->
                    connect(parentNodes, nodes, edges)
                }
                queue.addAll(protocolCatalogue[parentName]?.protocols().orEmpty())
            }
        }

        if (edges.isEmpty()) return emptySet()

        // Union-find over redeclaration edges; a component is forced raw when any of its
        // edges is incompatible, because overriding members must agree on the final surface.
        val parent = mutableMapOf<ObjCMemberKey, ObjCMemberKey>()
        fun find(key: ObjCMemberKey): ObjCMemberKey {
            val current = parent[key] ?: return key
            val root = find(current)
            parent[key] = root
            return root
        }
        for (edge in edges) {
            val ancestorRoot = find(edge.ancestor.key)
            val descendantRoot = find(edge.descendant.key)
            if (ancestorRoot != descendantRoot) parent[descendantRoot] = ancestorRoot
        }
        val forcedRoots = mutableSetOf<ObjCMemberKey>()
        for (edge in edges) {
            if (!provisionalTyper.isOverrideCompatible(edge.ancestor.signature, edge.descendant.signature)) {
                forcedRoots.add(find(edge.ancestor.key))
            }
        }
        if (forcedRoots.isEmpty()) return emptySet()
        return (classMembers.values + protocolMembers.values)
            .flatten()
            .filter { find(it.key) in forcedRoots }
            .map { it.key }
            .toSet()
    }

    private fun memberNodes(
        methods: List<Declaration.ObjCMethod>,
        properties: List<Declaration.ObjCProperty>,
        typer: ObjCReturnTyper,
    ): List<MemberNode> {
        val nodes = mutableListOf<MemberNode>()
        fun addTolerating(node: () -> MemberNode) {
            try {
                nodes.add(node())
            } catch (_: Exception) {
                // Best-effort pre-pass: a member whose raw lowering fails is never typable,
                // and emission owns the contextual error for it (protocol/category builders
                // wrap lowering failures with protocol/selector context). Skipping the member
                // keeps the planner from surfacing raw lowering errors earlier than emission,
                // or from failing on members emission never lowers (e.g. class-name-colliding
                // protocols or unadopted protocol class methods).
            }
        }
        methods.forEach { method ->
            addTolerating { MemberNode(typer.keyOf(method), typer.signature(method)) }
        }
        properties.forEach { property ->
            addTolerating { MemberNode(typer.keyOf(property), typer.signature(property)) }
        }
        return nodes
    }

    /**
     * Connects every same-selector/same-raw-parameter pair between an ancestor owner's
     * members and a descendant owner's members. The redeclaration signature is the member
     * key minus declaration identity: selector, raw parameter types, and class-member kind.
     */
    private fun connect(
        ancestorNodes: List<MemberNode>,
        descendantNodes: List<MemberNode>,
        edges: MutableList<Edge>,
    ) {
        val descendantsBySignature = descendantNodes.groupBy {
            Triple(it.key.selector, it.key.parameterTypes, it.key.isClassMember)
        }
        for (ancestor in ancestorNodes) {
            val signature = Triple(ancestor.key.selector, ancestor.key.parameterTypes, ancestor.key.isClassMember)
            descendantsBySignature[signature].orEmpty().forEach { descendant ->
                edges.add(Edge(ancestor, descendant))
            }
        }
    }
}
