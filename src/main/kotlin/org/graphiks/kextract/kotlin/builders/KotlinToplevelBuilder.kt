// src/main/kotlin/org/openjdk/kextract/kotlin/builders/KotlinToplevelBuilder.kt
package org.graphiks.kextract.kotlin.builders

import org.graphiks.kextract.Declaration
import org.graphiks.kextract.DeclarationImpl.Skip
import org.graphiks.kextract.getAttribute
import org.graphiks.kextract.cli.DllMap
import org.graphiks.kextract.kotlin.models.KotlinSourceFile
import org.graphiks.kextract.kotlin.utils.KotlinNameMangler
import org.graphiks.kextract.kotlin.utils.TypeMapper
import org.graphiks.kextract.pipeline.LayoutUtils
import org.graphiks.kextract.pipeline.Options
import java.util.IdentityHashMap

/**
 * Top-level builder for Kotlin files.
 * Coordinates generation of all declarations (structs, functions, ObjC classes, etc.).
 */
class KotlinToplevelBuilder(
    private val targetPackage: String,
    val className: String,
    private val headerName: String,
    private val libraries: List<Options.Library> = emptyList(),
    private val useSystemLoadLibrary: Boolean = false,
    private val splitOutput: Boolean = false,
    private val variadicArgs: Map<String, Int> = emptyMap(),
    private val win32Abi: Boolean = false,
    private val dllMap: DllMap? = null,
    private val useInitMethod: Boolean = false,
    private val objcProtocolReceivers: Set<String> = emptySet(),
    private val objcTypedReturnProtocols: Set<String> = emptySet(),
    private val appendFunctions: Set<String> = emptySet(),
    private val appendVars: Set<String> = emptySet(),
) : Declaration.Visitor<Unit> {
    private val slots = LinkedHashMap<String, SourceBuilder>()
    private val files = mutableListOf<KotlinSourceFile>()

    /** Accumulates initialization statements for the generated init() function. */
    val initSlot: SourceBuilder = SourceBuilder()

    /** Base name derived from header filename (e.g. "AppKit" from "AppKit_h"). */
    private val headerBaseName: String = className.removeSuffix("_h")

    private val headerBuilder get() = KotlinHeaderBuilder(mainSlot, this, variadicArgs)
    private val structBuilder get() = KotlinStructBuilder(mainSlot, this)
    private val typedefBuilder get() = KotlinTypedefBuilder(mainSlot, this)
    private val objcProtocolBuilder get() = KotlinObjCProtocolBuilder(
        mainSlot,
        this,
        _generatedClassNames,
        _objcProtocolCatalogue,
        objcProtocolReceivers,
    )
    // objcClassBuilder is recreated after the TOPLEVEL pre-scan populates generatedClassNames
    private var objcClassBuilder: KotlinObjCClassBuilder = KotlinObjCClassBuilder(mainSlot, this)

    /** Set after TOPLEVEL pre-scan for split-mode per-class builders. */
    private var _generatedClassNames: Set<String> = emptySet()

    /**
     * Maps each generated class name → superclass name (or null if root).
     * Built during the TOPLEVEL prescan.
     */
    private var _classHierarchy: ClassHierarchy = emptyMap()

    /** All non-skipped Objective-C classes discovered during the TOPLEVEL pre-scan. */
    private var _objcClassCatalogue: Map<String, Declaration.ObjCClass> = emptyMap()

    /** Direct member signatures keyed by dispatch kind, used to seed extension deduplication. */
    private var _classExtensionSignatureSeeds: Map<String, Set<String>> = emptyMap()

    /** All non-skipped Objective-C protocols discovered during the TOPLEVEL pre-scan. */
    private var _objcProtocolCatalogue: Map<String, Declaration.ObjCProtocol> = emptyMap()

    /** Class and category declarations in header order, used to replay inherited extensions. */
    private var _objcExtensionDeclarations: List<Declaration> = emptyList()

    private var _externalEnumConstants =
        IdentityHashMap<Declaration.Scoped, MutableList<Declaration.Constant>>()
    private var _topLevelEnumsByName: Map<String, List<Declaration.Scoped>> = emptyMap()
    private val _objcSurfaceEnums = IdentityHashMap<Declaration.Scoped, Boolean>()
    private val _objcSurfaceValueStructs = IdentityHashMap<Declaration.Scoped, Boolean>()
    private val _objcSurfacePointerStructs = IdentityHashMap<Declaration.Scoped, Boolean>()
    private val _objcSurfaceValueRecordKeys = mutableSetOf<String>()
    private val _objcSurfacePointerRecordKeys = mutableSetOf<String>()
    private val _objcSurfaceRecordRepresentatives = IdentityHashMap<Declaration.Scoped, Boolean>()
    private var _objcSurfacePointerTypedefNames: Set<String> = emptySet()
    private var _topLevelDeclarationNames: Set<String> = emptySet()

    /** Counter for round-robin split across multiple function files (avoids <clinit> > 64KB). */
    private var _functionBatch: Int = 0
    private var _functionCount: Int = 0
    private val FUNCTIONS_PER_BATCH = 300

    /** Append-pool counterparts of the main counters; shared by functions and variables. */
    private var _appendFunctionBatch: Int = 0
    private var _appendFunctionCount: Int = 0
    private var appendMode: Boolean = false

    /**
     * Mutable set of Kotlin signatures already emitted by category extension functions,
     * keyed by the extended class name.  Shared across all [KotlinObjCCategoryBuilder]
     * instances for the same class so that two categories with overlapping method names
     * do not produce "conflicting overloads".
     */
    private val _classExtensionSignatures: MutableMap<String, MutableSet<String>> = mutableMapOf()

    /** Callable-name allocators shared by protocol requirements and categories per receiver class. */
    private val _classExtensionCallableNames: MutableMap<String, KotlinCallableNameAllocator> = mutableMapOf()

    /**
     * Class methods and class properties emitted for protocol requirements/categories are
     * receiver-less Kotlin top-level declarations. They therefore share one file-level callable
     * namespace even though their Objective-C dispatch targets differ by concrete class.
     */
    private val _topLevelClassExtensionCallableNames = KotlinCallableNameAllocator()

    /** Required/category instance selectors contributed by generated ancestor wrappers. */
    private val _inheritedInstanceExtensionSignatures: MutableMap<String, Set<String>> = mutableMapOf()

    /** Inherited selectors that were deliberately re-emitted once on a child receiver. */
    private val _reEmittedInheritedInstanceExtensionSignatures: MutableMap<String, MutableSet<String>> = mutableMapOf()

    /** Set to true once we synthesise the NSObject root class. */
    private var _nsObjectGenerated: Boolean = false

    private fun getOrCreateSlot(key: String): SourceBuilder = slots.getOrPut(key) {
        val sb = SourceBuilder()
        // When splitting output into multiple compilation units, every file needs its own
        // package declaration and FFM imports.  The main slot gets these in the init block
        // below; sub-slots get them here.
        if (splitOutput && key != "_main") {
            if (targetPackage.isNotEmpty()) {
                sb.appendLine("package ${targetPackage}")
                sb.appendLine()
            }
            sb.appendLine("import java.lang.invoke.*")
            sb.appendLine("import java.lang.foreign.*")
            sb.appendLine("import java.lang.foreign.MemoryLayout.PathElement.*")
            sb.appendLine()
        }
        sb
    }
    private val mainSlot: SourceBuilder get() = getOrCreateSlot("_main")

    /** True if any ObjC declaration was encountered — triggers ObjCRuntime.kt emission. */
    var needsObjCRuntime: Boolean = false
        private set

    /** True when generated declarations require the platform-availability opt-in marker. */
    var needsPlatformAvailability: Boolean = false
        private set

    /** True when at least one typed-return protocol is active (requested + receiver + emitted). */
    var needsObjCTypedReturnSupport = false
        private set

    /**
     * The exact active typed-return protocol set (requested ∩ receiver ∩ actually emitted).
     * Empty whenever typed-return support is inactive. Emission reads this set to emit
     * per-protocol unwraps only for actually active protocols — never approximated from
     * requested flags or catalogue membership.
     */
    var activeObjCTypedReturnProtocolNames: Set<String> = emptySet()
        private set

    /**
     * The shared declaration-aware Objective-C return typer owned by this toplevel.
     *
     * Public (not internal) because kextract tests reference kmain types without a
     * friend-path association; split-mode builders read it dynamically and never cache it.
     */
    val objcReturnTyper: ObjCReturnTyper
        get() {
            check(_typingContextInitialized || objcTypedReturnProtocols.isEmpty()) {
                "Objective-C return typing context used before TOPLEVEL prescan"
            }
            return _objcReturnTyper
        }

    private var _objcReturnTyper = ObjCReturnTyper(ObjCTypeLowerer(this), ObjCReturnTypingContext.EMPTY)
    private var _typingContextInitialized = false

    /** True when a LOOKUP val was generated (libraries were provided). */
    val hasLookup: Boolean get() = libraries.isNotEmpty() || win32Abi

    /** True when generating Win32 bindings with per-DLL lookups. */
    val isWin32Mode: Boolean get() = win32Abi

    fun mapType(type: org.graphiks.kextract.Type): String = TypeMapper.map(type, win32Abi)

    fun layoutString(type: org.graphiks.kextract.Type): String = LayoutUtils.layoutString(type, win32Abi)

    fun layoutString(type: org.graphiks.kextract.Type, byteAlignment: Long): String =
        LayoutUtils.layoutString(type, byteAlignment, win32Abi)

    fun functionDescriptorString(type: org.graphiks.kextract.Type.Function, variadicCount: Int): String =
        LayoutUtils.functionDescriptorString(type, variadicCount, win32Abi)

    fun emitPlatformAvailability(builder: SourceBuilder, declaration: Declaration) {
        val availability = declaration.getAttribute<Declaration.PlatformAvailability>() ?: return
        for (entry in availability.entries) {
            needsPlatformAvailability = true
            val arguments = buildList {
                add("platform = ${entry.platform.asKotlinString()}")
                entry.introduced?.let { version -> addVersionArguments("introduced", version) }
                if (entry.deprecated != null || entry.deprecatedWithoutVersion) add("deprecated = true")
                entry.deprecated?.let { version -> addVersionArguments("deprecated", version) }
                entry.obsoleted?.let { version -> addVersionArguments("obsoleted", version) }
                if (entry.unavailable) add("unavailable = true")
                if (entry.message.isNotEmpty()) add("message = ${entry.message.asKotlinString()}")
            }
            builder.appendLine("@PlatformAvailability(${arguments.joinToString(", ")})")
        }
    }

    private fun MutableList<String>.addVersionArguments(
        prefix: String,
        version: Declaration.PlatformAvailability.Version,
    ) {
        add("${prefix}Major = ${version.major}")
        add("${prefix}Minor = ${version.minor}")
        add("${prefix}Subminor = ${version.subminor}")
    }

    internal fun String.asKotlinString(): String = buildString {
        append('"')
        for (character in this@asKotlinString) {
            append(
                when (character) {
                    '\\' -> "\\\\"
                    '"' -> "\\\""
                    '\n' -> "\\n"
                    '\r' -> "\\r"
                    '\t' -> "\\t"
                    else -> character
                },
            )
        }
        append('"')
    }

    /** True when generating an init() method instead of eager static initializers. */
    val isInitMethod: Boolean get() = useInitMethod

    init {
        // Package declaration
        if (targetPackage.isNotEmpty()) {
            mainSlot.appendLine("package ${targetPackage}")
            mainSlot.appendLine()
        }

        // Standard imports
        mainSlot.appendLine("import java.lang.invoke.*")
        mainSlot.appendLine("import java.lang.foreign.*")
        mainSlot.appendLine("import java.lang.foreign.MemoryLayout.PathElement.*")
        mainSlot.appendLine()

        // Helper constants for layouts
        mainSlot.appendLine("private object kextract_runtime {")
        mainSlot.indent()
        mainSlot.appendLine("val C_BOOL: ValueLayout = ValueLayout.JAVA_BOOLEAN")
        mainSlot.appendLine("val C_CHAR: ValueLayout = ValueLayout.JAVA_BYTE")
        mainSlot.appendLine("val C_SHORT: ValueLayout = ValueLayout.JAVA_SHORT")
        mainSlot.appendLine("val C_INT: ValueLayout = ValueLayout.JAVA_INT")
        mainSlot.appendLine("val C_LONG: ValueLayout = ValueLayout.${if (win32Abi) "JAVA_INT" else "JAVA_LONG"}")
        mainSlot.appendLine("val C_LONG_LONG: ValueLayout = ValueLayout.JAVA_LONG")
        if (win32Abi) mainSlot.appendLine("val C_WCHAR: ValueLayout = ValueLayout.JAVA_CHAR")
        mainSlot.appendLine("val C_FLOAT: ValueLayout = ValueLayout.JAVA_FLOAT")
        mainSlot.appendLine("val C_DOUBLE: ValueLayout = ValueLayout.JAVA_DOUBLE")
        mainSlot.appendLine("val C_POINTER: ValueLayout = ValueLayout.ADDRESS")
        mainSlot.unindent()
        mainSlot.appendLine("}")
        mainSlot.appendLine()

        // Symbol lookup — loads native libraries and exposes a single LOOKUP
        if (libraries.isNotEmpty()) {
            val visibility = if (splitOutput) "internal" else "private"
            mainSlot.appendLine("$visibility val LOOKUP: SymbolLookup = run {")
            mainSlot.indent()
            if (useSystemLoadLibrary) {
                for (lib in libraries) {
                    mainSlot.appendLine("System.loadLibrary(\"${lib.libSpec}\")")
                }
                mainSlot.appendLine("SymbolLookup.loaderLookup()")
            } else {
                mainSlot.appendLine("var lu: SymbolLookup = SymbolLookup.loaderLookup()")
                for (lib in libraries) {
                    val lookup = when (lib.specKind) {
                        Options.Library.SpecKind.PATH ->
                            "SymbolLookup.libraryLookup(\"${Options.Library.toQuotedName(lib)}\", Arena.global())"
                        Options.Library.SpecKind.NAME ->
                            "SymbolLookup.libraryLookup(\"${lib.libSpec}\", Arena.global())"
                    }
                    mainSlot.appendLine("lu = $lookup.or(lu)")
                }
                mainSlot.appendLine("lu")
            }
            mainSlot.unindent()
            mainSlot.appendLine("}")
            mainSlot.appendLine()
        }

        // Win32 mode: generate per-DLL lookups with cross-platform try/catch safety
        if (win32Abi && dllMap != null) {
            val dllNames = dllMap.dllMap.keys.toSortedSet()
            for (dllName in dllNames) {
                val varName = dllLookupVarName(dllName)
                if (useInitMethod) {
                    mainSlot.appendLine("private var $varName: SymbolLookup? = null")
                    initSlot.appendLine("$varName = try {")
                    initSlot.indent()
                    initSlot.appendLine("SymbolLookup.libraryLookup(\"$dllName\", Arena.global())")
                    initSlot.unindent()
                    initSlot.appendLine("} catch (ex: Throwable) {")
                    initSlot.indent()
                    initSlot.appendLine("null")
                    initSlot.unindent()
                    initSlot.appendLine("}")
                } else {
                    mainSlot.appendLine("private val $varName: SymbolLookup? = try {")
                    mainSlot.indent()
                    mainSlot.appendLine("SymbolLookup.libraryLookup(\"$dllName\", Arena.global())")
                    mainSlot.unindent()
                    mainSlot.appendLine("} catch (ex: Throwable) {")
                    mainSlot.indent()
                    mainSlot.appendLine("null")
                    mainSlot.unindent()
                    mainSlot.appendLine("}")
                }
            }
            mainSlot.appendLine()

            if (useInitMethod) {
                mainSlot.appendLine("@Volatile private var _initialized: Boolean = false")
                mainSlot.appendLine()
            }

            // Build symbol→DLL mapping for functions and non-function data symbols.
            val dllSymbols = linkedMapOf<String, MutableList<String>>()
            for ((dll, entry) in dllMap.dllMap) {
                val syms = dllSymbols.getOrPut(dll) { mutableListOf() }
                syms.addAll(entry.functions)
                syms.addAll(entry.constants)
            }

            mainSlot.appendLine("private fun _lookup(symbol: String): SymbolLookup {")
            mainSlot.indent()
            mainSlot.appendLine("return when (symbol) {")
            mainSlot.indent()
            for ((dll, syms) in dllSymbols) {
                if (syms.isEmpty()) continue
                val varName = dllLookupVarName(dll)
                mainSlot.appendLine("${syms.joinToString(", ") { "\"$it\"" }} -> $varName ?: SymbolLookup.loaderLookup()")
            }
            mainSlot.appendLine("else -> SymbolLookup.loaderLookup()")
            mainSlot.unindent()
            mainSlot.appendLine("}")
            mainSlot.unindent()
            mainSlot.appendLine("}")
            mainSlot.appendLine()
        }
    }

    override fun visitScoped(decl: Declaration.Scoped) {
        if (Skip.isPresent(decl)) return
        if (!shouldEmitObjCSurfaceRecord(decl)) return
        when (decl.kind()) {
            Declaration.Scoped.Kind.STRUCT -> {
                if (splitOutput) {
                    KotlinStructBuilder(getOrCreateSlot("types"), this).visitStruct(decl)
                } else {
                    structBuilder.visitStruct(decl)
                }
            }
            Declaration.Scoped.Kind.UNION  -> {
                if (splitOutput) {
                    KotlinStructBuilder(getOrCreateSlot("types"), this).visitUnion(decl)
                } else {
                    structBuilder.visitUnion(decl)
                }
            }
            Declaration.Scoped.Kind.ENUM   -> {
                // Only generate for named enums with constants.
                // Anonymous enums (name == "") appear only as typedef targets and are never
                // emitted here since the typedef path handles them via typealias.
                // For ObjC fixed-underlying-type enums (typedef enum : long { … } Foo),
                // clang creates a named ENUM scoped with the typedef name, and the redundant
                // typedef is filtered — so this is the only place we emit the enum class.
                if (decl.name().isNotEmpty()) {
                    val externalConstants = _externalEnumConstants[decl].orEmpty()
                    val target = if (splitOutput) {
                        val slotKey = if (KotlinEnumSupport.isOptionsStyle(decl)) "options" else "enums"
                        getOrCreateSlot(slotKey)
                    } else {
                        mainSlot
                    }
                    KotlinEnumBuilder(target, this, externalConstants).visitEnum(decl)
                }
            }
            else -> {
                // TOPLEVEL: pre-scan before generating code.
                if (decl.kind() == Declaration.Scoped.Kind.TOPLEVEL) {
                    _topLevelDeclarationNames = decl.members().map { javaName(it.name()) }.toSet()
                    // Mark constants from named ENUMs inside TOPLEVEL as Skip so they are not
                    // re-visited as standalone items. They will be emitted inside their enum.
                    decl.members()
                        .filterIsInstance<Declaration.Scoped>()
                        .filter { it.kind() == Declaration.Scoped.Kind.ENUM && it.name().isNotEmpty() && !Skip.isPresent(it) }
                        .forEach { enumScoped ->
                            enumScoped.members()
                                .filterIsInstance<Declaration.Constant>()
                                .forEach { constant ->
                                    Skip.with(constant)
                                }
                        }
                    collectExternalEnumConstants(decl)
                    markObjCSurfaceTypes(decl)
                    // Collect generated ObjCClass names so the class builder can emit superclass
                    // clauses only for classes that will actually be generated (GRA-79).
                    val generatedObjCClassNames = decl.members()
                        .filterIsInstance<Declaration.ObjCClass>()
                        .filter { !Skip.isPresent(it) }
                        .map { it.name() }
                        .toSet()
                    val modifiedClassNames = generatedObjCClassNames.toMutableSet()
                    // If a generated class references NSObject as superclass but NSObject is
                    // itself not being generated (it lives in the SDK but outside the
                    // --include-framework filter), synthesize it so that:
                    //   1. Subclasses can emit ": NSObject(ptr)" and "override val ptr"
                    //   2. Categories on NSObject (extension functions) can resolve "this.ptr"
                    val needsNSObject = generatedObjCClassNames.any { clsName ->
                        decl.members()
                            .filterIsInstance<Declaration.ObjCClass>()
                            .firstOrNull { it.name() == clsName && !Skip.isPresent(it) }
                            ?.superClass() == "NSObject"
                    }
                    if (needsNSObject && "NSObject" !in generatedObjCClassNames) {
                        modifiedClassNames.add("NSObject")
                    }
                    _generatedClassNames = modifiedClassNames

                    // Build class hierarchy and direct-member catalogues for override detection.
                    val hierarchy = mutableMapOf<String, String?>()
                    val extensionSigs = mutableMapOf<String, Set<String>>()
                    val objcClasses = decl.members()
                        .filterIsInstance<Declaration.ObjCClass>()
                        .filterNot(Skip::isPresent)
                    for (cls in objcClasses) {
                        hierarchy[cls.name()] = cls.superClass()
                        extensionSigs[cls.name()] = extractClassExtensionSignatures(cls)
                    }
                    _classHierarchy = hierarchy
                    _objcClassCatalogue = objcClasses.associateBy { it.name() }
                    _classExtensionSignatureSeeds = extensionSigs
                    _objcProtocolCatalogue = decl.members()
                        .filterIsInstance<Declaration.ObjCProtocol>()
                        .filterNot(Skip::isPresent)
                        .associateBy { it.name() }
                    _objcExtensionDeclarations = decl.members().filter { member ->
                        !Skip.isPresent(member) &&
                            (member is Declaration.ObjCClass || member is Declaration.ObjCCategory)
                    }
                    objcClassBuilder = KotlinObjCClassBuilder(
                        mainSlot, this, generatedObjCClassNames,
                        hierarchy, _objcClassCatalogue
                    )

                    // Shared typed-return context: computed only now that the catalogues and
                    // hierarchy are populated, and installed before any member emission or
                    // builder reserve/replay below. emitted = catalogue keys minus generated
                    // class names; receivers = emitted intersect receiver options;
                    // active = receivers intersect typed options.
                    //
                    // Gated on the opt-in flag: flag-off generation must stay byte- and
                    // error-identical, and the planner lowers every catalogued member, which
                    // could otherwise surface raw lowering errors earlier than emission's
                    // contextual wrappers (or fail on members emission never lowers).
                    if (objcTypedReturnProtocols.isNotEmpty()) {
                        val emittedProtocolNames = _objcProtocolCatalogue.keys - _generatedClassNames
                        val receiverProtocolNames = emittedProtocolNames intersect objcProtocolReceivers
                        val activeTypedProtocolNames = receiverProtocolNames intersect objcTypedReturnProtocols
                        val provisionalContext = ObjCReturnTypingContext(
                            emittedProtocolNames = emittedProtocolNames,
                            receiverProtocolNames = receiverProtocolNames,
                            requestedTypedProtocolNames = objcTypedReturnProtocols,
                            activeTypedProtocolNames = activeTypedProtocolNames,
                            forcedRawMembers = emptySet(),
                            initialized = true,
                        )
                        val provisionalTyper = ObjCReturnTyper(ObjCTypeLowerer(this), provisionalContext)
                        val forcedRawMembers = ObjCReturnTypingPlanner(
                            _classHierarchy,
                            _objcClassCatalogue,
                            _objcProtocolCatalogue,
                        ).forcedRawMembers(provisionalTyper)
                        _objcReturnTyper = ObjCReturnTyper(
                            ObjCTypeLowerer(this),
                            provisionalContext.copy(forcedRawMembers = forcedRawMembers),
                        )
                        _typingContextInitialized = true
                        needsObjCTypedReturnSupport = activeTypedProtocolNames.isNotEmpty()
                        activeObjCTypedReturnProtocolNames = activeTypedProtocolNames
                    }
                }
                // Process all members
                val deferred = if (decl.kind() == Declaration.Scoped.Kind.TOPLEVEL) {
                    mutableListOf<Declaration>()
                } else {
                    null
                }
                for (member in decl.members()) {
                    if (deferred != null && isAppendMember(member)) deferred.add(member) else member.accept(this)
                }
                // After all ObjC classes have been visited, synthesise NSObject if it was
                // added to _generatedClassNames during the prescan but never visited.
                if ("NSObject" in _generatedClassNames && !_nsObjectGenerated) {
                    generateNSObjectClass()
                }
                if (deferred != null) {
                    appendMode = true
                    try {
                        deferred.forEach { it.accept(this) }
                    } finally {
                        appendMode = false
                    }
                }
            }
        }

        // Only add file for TOPLEVEL scoped (not for nested structs/unions)
        if (decl.kind() == Declaration.Scoped.Kind.TOPLEVEL) {
            if (useInitMethod) {
                mainSlot.appendLine()
                mainSlot.appendLine("/**")
                mainSlot.appendLine(" * Initializes all Win32 bindings.")
                mainSlot.appendLine(" * Must be called before any binding function on Windows.")
                mainSlot.appendLine(" * Safe to call on non-Windows (no-op, all symbols stay null).")
                mainSlot.appendLine(" */")
                mainSlot.appendLine("@Synchronized")
                mainSlot.appendLine("fun init() {")
                mainSlot.indent()
                mainSlot.appendLine("if (_initialized) return")
                mainSlot.appendBlock(initSlot.toString().trimEnd())
                mainSlot.appendLine()
                mainSlot.appendLine("_initialized = true")
                mainSlot.unindent()
                mainSlot.appendLine("}")
                mainSlot.appendLine()
            }
            if (!splitOutput) {
                files.add(KotlinSourceFile(targetPackage, className, mainSlot.toString()))
            }
        }
    }

    private fun isAppendMember(declaration: Declaration): Boolean =
        (declaration is Declaration.Function && declaration.name() in appendFunctions) ||
            (declaration is Declaration.Variable && declaration.name() in appendVars)

    private fun functionSlotKey(): String {
        val batch = if (appendMode) _appendFunctionBatch else _functionBatch
        return when {
            appendMode && batch == 0 -> "functionsAppend"
            appendMode -> "functionsAppend_$batch"
            batch == 0 -> "functions"
            else -> "functions$batch"
        }
    }

    private fun advanceFunctionBatch() {
        if (appendMode) {
            _appendFunctionCount++
            if (_appendFunctionCount >= FUNCTIONS_PER_BATCH) {
                _appendFunctionCount = 0
                _appendFunctionBatch++
            }
        } else {
            _functionCount++
            if (_functionCount >= FUNCTIONS_PER_BATCH) {
                _functionCount = 0
                _functionBatch++
            }
        }
    }

    override fun visitFunction(decl: Declaration.Function) {
        if (Skip.isPresent(decl)) return
        if (splitOutput) {
            KotlinHeaderBuilder(getOrCreateSlot(functionSlotKey()), this, variadicArgs).visitFunction(decl)
            advanceFunctionBatch()
        } else {
            headerBuilder.visitFunction(decl)
        }
    }

    override fun visitVariable(decl: Declaration.Variable) {
        if (Skip.isPresent(decl)) return
        if (splitOutput) {
            KotlinHeaderBuilder(getOrCreateSlot(functionSlotKey()), this, variadicArgs).visitVariable(decl)
            advanceFunctionBatch()
        } else {
            headerBuilder.visitVariable(decl)
        }
    }

    override fun visitTypedef(decl: Declaration.Typedef) {
        if (Skip.isPresent(decl)) return
        val sb = if (splitOutput) getOrCreateSlot("types") else mainSlot
        KotlinTypedefBuilder(sb, this).visitTypedef(decl)
    }

    override fun visitConstant(decl: Declaration.Constant) {
        if (Skip.isPresent(decl)) return
        if (splitOutput) {
            KotlinHeaderBuilder(getOrCreateSlot("enums"), this, variadicArgs).visitConstant(decl)
        } else {
            headerBuilder.visitConstant(decl)
        }
    }

    override fun visitObjCClass(decl: Declaration.ObjCClass) {
        if (Skip.isPresent(decl)) return
        needsObjCRuntime = true
        val sharedSignatures = classExtensionSignatures(decl.name())
        val sharedCallableNames = classExtensionCallableNames(decl.name())
        if (splitOutput) {
            val sb = getOrCreateSlot("class.${decl.name()}")
            KotlinObjCClassBuilder(sb, this, _generatedClassNames, _classHierarchy, _objcClassCatalogue)
                .visitClass(decl)
            KotlinObjCProtocolRequirementBuilder(
                sb,
                this,
                _objcProtocolCatalogue,
                sharedSignatures,
                sharedCallableNames,
                _topLevelClassExtensionCallableNames,
            )
                .visitClassProtocols(decl)
        } else {
            objcClassBuilder.visitClass(decl)
            KotlinObjCProtocolRequirementBuilder(
                mainSlot,
                this,
                _objcProtocolCatalogue,
                sharedSignatures,
                sharedCallableNames,
                _topLevelClassExtensionCallableNames,
            )
                .visitClassProtocols(decl)
        }
    }

    private fun generateNSObjectClass() {
        if (!splitOutput) return
        _nsObjectGenerated = true
        val sb = getOrCreateSlot("class.NSObject")
        sb.appendLine("/**")
        sb.appendLine(" * Kotlin/JVM wrapper for root class NSObject.")
        sb.appendLine(" * Synthesised because it is referenced as a superclass by generated classes")
        sb.appendLine(" * but was not included in the framework filter set.")
        sb.appendLine(" */")
        sb.appendLine("open class NSObject(open val ptr: MemorySegment) {")
        sb.indent()
        sb.appendLine("companion object {")
        sb.indent()
        sb.appendLine("private val _class: MemorySegment by lazy { ObjCRuntime.getClass(\"NSObject\") }")
        sb.unindent()
        sb.appendLine("}")
        sb.appendLine()
        sb.unindent()
        sb.appendLine("}")
        sb.appendLine()
    }

    override fun visitObjCProtocol(decl: Declaration.ObjCProtocol) {
        if (Skip.isPresent(decl)) return
        needsObjCRuntime = true
        // Skip protocols whose name collides with a generated class (e.g. NSAccessibilityElement
        // exists as both @interface and @protocol) — the class takes precedence.
        if (decl.name() in _generatedClassNames) return
        if (splitOutput) {
            val sb = getOrCreateSlot("protocol.${decl.name()}")
            KotlinObjCProtocolBuilder(
                sb,
                this,
                _generatedClassNames,
                _objcProtocolCatalogue,
                objcProtocolReceivers,
            )
                .visitProtocol(decl)
        } else {
            objcProtocolBuilder.visitProtocol(decl)
        }
    }

    override fun visitObjCCategory(decl: Declaration.ObjCCategory) {
        if (Skip.isPresent(decl)) return
        needsObjCRuntime = true
        val sharedSignatures = classExtensionSignatures(decl.extendedClass())
        val sharedCallableNames = classExtensionCallableNames(decl.extendedClass())
        if (splitOutput) {
            val sb = getOrCreateSlot("class.${decl.extendedClass()}")
            KotlinObjCCategoryBuilder(
                sb,
                this,
                sharedSignatures,
                sharedCallableNames,
                _topLevelClassExtensionCallableNames,
            ).visitCategory(decl)
        } else {
            KotlinObjCCategoryBuilder(
                mainSlot,
                this,
                sharedSignatures,
                sharedCallableNames,
                _topLevelClassExtensionCallableNames,
            ).visitCategory(decl)
        }
    }

    /**
     * Returns the per-class signature set shared by direct members, protocol requirements,
     * and category extensions. Direct declarations seed the set before either extension kind.
     * Parent extension signatures are retained for normal deduplication. The emission builders
     * selectively replay one when a direct child member hides that inherited extension.
     */
    private fun classExtensionSignatures(className: String): MutableSet<String> =
        _classExtensionSignatures.getOrPut(className) {
            (
                visibleDirectInstanceSignatures(className) +
                    inheritedInstanceExtensionSignatures(className) +
                    (_classExtensionSignatureSeeds[className] ?: emptySet())
                ).toMutableSet()
        }

    private fun classExtensionCallableNames(className: String): KotlinCallableNameAllocator =
        _classExtensionCallableNames.getOrPut(className) {
            KotlinCallableNameAllocator().also { names ->
                // An extension competes in Kotlin lookup with all inherited/direct members on
                // this receiver, including generated NSString conveniences.
                objcClassBuilder.reserveVisibleInstanceCallables(className, names, className)
                reserveInheritedInstanceExtensions(className, names)
            }
        }

    /**
     * Replays every ancestor protocol/category instance extension with [className] as receiver.
     * The declaration catalogue makes this independent of the order in which the header visits
     * parent and child classes, while the existing builders retain the real allocation mechanics.
     */
    private fun reserveInheritedInstanceExtensions(
        className: String,
        names: KotlinCallableNameAllocator,
        signatures: MutableSet<String> = visibleDirectInstanceSignatures(className),
    ): MutableSet<String> {
        val ancestors = mutableListOf<String>()
        var current = _classHierarchy[className]
        while (current != null) {
            ancestors.add(current)
            current = _classHierarchy[current]
        }
        if (ancestors.isEmpty()) return signatures

        // Each ancestor's surface was allocated after its own parent surface. Replaying the
        // global header sequence would invert colliding ancestor extensions when declarations
        // are interleaved, so walk root → immediate parent and keep header order only locally.
        for (ancestor in ancestors.asReversed()) {
            for (declaration in _objcExtensionDeclarations) {
                when (declaration) {
                    is Declaration.ObjCClass -> if (declaration.name() == ancestor) {
                        KotlinObjCProtocolRequirementBuilder(
                            mainSlot,
                            this,
                            _objcProtocolCatalogue,
                            signatures,
                            names,
                        ).reserveInstanceCallables(declaration, className, signatures, names)
                    }
                    is Declaration.ObjCCategory -> if (declaration.extendedClass() == ancestor) {
                        KotlinObjCCategoryBuilder(mainSlot, this, signatures, names)
                            .reserveInstanceCallables(declaration, className, signatures, names)
                    }
                    else -> Unit
                }
            }
        }
        return signatures
    }

    private fun inheritedInstanceExtensionSignatures(className: String): Set<String> =
        _inheritedInstanceExtensionSignatures.getOrPut(className) {
            val signatures = visibleDirectInstanceSignatures(className)
            val directSignatures = signatures.toSet()
            reserveInheritedInstanceExtensions(className, KotlinCallableNameAllocator(), signatures)
            signatures - directSignatures
        }

    /**
     * An inherited extension remains suppressed unless a direct child callable changes the name
     * through which that raw selector is reachable on the child receiver.
     */
    internal fun claimHiddenInheritedInstanceExtension(
        className: String,
        selector: String,
        parameterTypes: List<String>,
    ): Boolean {
        val signature = objcMemberSignatureKey(false, selector)
        if (signature !in inheritedInstanceExtensionSignatures(className)) return false
        if (!inheritedInstanceExtensionSurfaceShadows(className, selector, parameterTypes)) return false
        return _reEmittedInheritedInstanceExtensionSignatures
            .getOrPut(className) { mutableSetOf() }
            .add(signature)
    }

    /**
     * Compares the callable selected for [selector] before and after the child's direct wrapper
     * surface is added. Both plans replay inherited protocol/category extensions, because an
     * extension's own suffix can itself be occupied by a child direct callable.
     */
    private fun inheritedInstanceExtensionSurfaceShadows(
        className: String,
        selector: String,
        parameterTypes: List<String>,
    ): Boolean = instanceExtensionSurfaceName(className, selector, parameterTypes, includeChildDirect = false) !=
        instanceExtensionSurfaceName(className, selector, parameterTypes, includeChildDirect = true)

    private fun instanceExtensionSurfaceName(
        className: String,
        selector: String,
        parameterTypes: List<String>,
        includeChildDirect: Boolean,
    ): String {
        val names = KotlinCallableNameAllocator()
        val signatures = if (includeChildDirect) {
            objcClassBuilder.reserveVisibleInstanceCallables(className, names, className)
            visibleDirectInstanceSignatures(className)
        } else {
            objcClassBuilder.reserveInheritedDirectInstanceCallables(className, names, className)
            inheritedDirectInstanceSignatures(className)
        }
        reserveInheritedInstanceExtensions(className, names, signatures)
        return names.allocate(
            selector,
            KotlinObjCClassBuilder.kotlinName(selector),
            parameterTypes,
            className,
        )
    }

    /** Direct instance selector reservations visible through [className], parent first. */
    private fun visibleDirectInstanceSignatures(className: String): MutableSet<String> {
        val signatures = linkedSetOf<String>()
        fun addClassAndParents(name: String) {
            _classHierarchy[name]?.let(::addClassAndParents)
            _classExtensionSignatureSeeds[name]
                ?.filterTo(signatures) { it.startsWith("instance:") }
        }
        addClassAndParents(className)
        return signatures
    }

    /** Direct instance selector reservations inherited by [className], without its own members. */
    private fun inheritedDirectInstanceSignatures(className: String): MutableSet<String> {
        val signatures = linkedSetOf<String>()
        fun addParents(name: String) {
            val parent = _classHierarchy[name] ?: return
            addParents(parent)
            _classExtensionSignatureSeeds[parent]
                ?.filterTo(signatures) { it.startsWith("instance:") }
        }
        addParents(className)
        return signatures
    }

    /**
     * Signature key for shared protocol/category deduplication.
     *
     * Objective-C selector arity is significant: `foo` and `foo:` map to Kotlin overloads and
     * must therefore remain distinct even though both emit with the Kotlin base name `foo`.
     */
    fun objcMemberSignatureKey(isClassMethod: Boolean, selector: String): String =
        "${if (isClassMethod) "class" else "instance"}:$selector"

    fun getFiles(): List<KotlinSourceFile> {
        if (splitOutput) {
            return slots.map { (key, sb) ->
                val (subdir, name) = slotToFile(key)
                KotlinSourceFile(targetPackage, name, sb.toString(), subdir)
            }
        }
        return files
    }

    private fun slotToFile(key: String): Pair<String, String> = when {
        key == "_main" -> "" to className
        key == "types" -> "types" to "${headerBaseName}Types"
        key == "enums" -> "enums" to "${headerBaseName}Enums"
        key == "options" -> "options" to "${headerBaseName}Options"
        key == "functions" -> "functions" to "${headerBaseName}Functions"
        key == "functionsAppend" -> "functions" to "${headerBaseName}FunctionsAppend"
        key.startsWith("functionsAppend_") -> "functions" to
            "${headerBaseName}FunctionsAppend_${key.removePrefix("functionsAppend_")}"
        key.startsWith("functions") -> "functions" to "${headerBaseName}Functions_${key.removePrefix("functions")}"
        key.startsWith("class.") -> "classes" to key.removePrefix("class.")
        key.startsWith("protocol.") -> "protocols" to key.removePrefix("protocol.")
        else -> "" to key.replace('.', '_')
    }

    private fun numericValue(value: Any): Long? = when (value) {
        is Long -> value
        is Int -> value.toLong()
        else -> null
    }

    private fun collectExternalEnumConstants(decl: Declaration.Scoped) {
        val enumIndex = linkedMapOf<String, MutableList<Declaration.Scoped>>()
        decl.members()
            .filterIsInstance<Declaration.Scoped>()
            .filter {
                it.kind() == Declaration.Scoped.Kind.ENUM &&
                    it.name().isNotEmpty()
            }
            .forEach { enumDecl ->
                val candidates = enumIndex.getOrPut(enumDecl.name()) { mutableListOf() }
                if (candidates.none { it === enumDecl }) candidates.add(enumDecl)
            }
        _topLevelEnumsByName = enumIndex

        val external = IdentityHashMap<Declaration.Scoped, MutableList<Declaration.Constant>>()
        for (constant in decl.members().filterIsInstance<Declaration.Constant>()) {
            if (Skip.isPresent(constant)) continue
            val value = numericValue(constant.value()) ?: continue
            val resolvedEnum = KotlinEnumSupport.resolveEnum(constant.type()) ?: continue
            val generatedEnum = resolveGeneratedEnum(resolvedEnum) ?: continue
            val exactDuplicate = generatedEnum.members()
                .filterIsInstance<Declaration.Constant>()
                .any {
                    it.name() == constant.name() && numericValue(it.value()) == value
                }
            if (exactDuplicate) {
                Skip.with(constant)
                continue
            }
            external.getOrPut(generatedEnum) { mutableListOf() }.add(constant)
        }
        _externalEnumConstants = external
    }

    fun generatedEnumKotlinName(enumDecl: Declaration.Scoped): String? =
        resolveGeneratedEnum(enumDecl)?.let { javaName(it.name()) }

    fun isObjCSurfaceEnum(enumDecl: Declaration.Scoped): Boolean =
        _objcSurfaceEnums.containsKey(enumDecl)

    fun isObjCSurfaceStruct(structDecl: Declaration.Scoped): Boolean =
        _objcSurfaceValueStructs.containsKey(structDecl) ||
            recordKey(structDecl)?.let(_objcSurfaceValueRecordKeys::contains) == true

    fun isObjCSurfacePointerStruct(structDecl: Declaration.Scoped): Boolean =
        _objcSurfacePointerStructs.containsKey(structDecl) ||
            recordKey(structDecl)?.let(_objcSurfacePointerRecordKeys::contains) == true

    internal fun hasObjCSurfacePointerTypedef(name: String): Boolean =
        name in _objcSurfacePointerTypedefNames

    internal fun typedCAdapterName(rawName: String): String {
        var candidate = "${rawName}Typed"
        while (candidate in _topLevelDeclarationNames) candidate += "Adapter"
        return candidate
    }

    internal fun resolveObjCEnum(type: org.graphiks.kextract.Type): Declaration.Scoped? {
        KotlinEnumSupport.resolveEnum(type)?.let { resolved ->
            resolveGeneratedEnum(resolved)?.let { return it }
        }
        var current = type
        while (current is org.graphiks.kextract.Type.Delegated &&
            current.kind() != org.graphiks.kextract.Type.Delegated.Kind.POINTER) {
            if (current.kind() == org.graphiks.kextract.Type.Delegated.Kind.TYPEDEF) {
                val candidates = _topLevelEnumsByName[current.name()].orEmpty()
                    .filterNot(Skip::isPresent)
                if (candidates.size == 1) return candidates.single()
            }
            current = current.type()
        }
        return null
    }

    internal fun hasGeneratedEnum(name: String): Boolean =
        _topLevelEnumsByName[name].orEmpty().count { !Skip.isPresent(it) } == 1

    private fun markObjCSurfaceTypes(toplevel: Declaration.Scoped) {
        fun markPointerStruct(struct: Declaration.Scoped) {
            _objcSurfacePointerStructs[struct] = true
            recordKey(struct)?.let(_objcSurfacePointerRecordKeys::add)
        }

        fun markValueStruct(struct: Declaration.Scoped) {
            if (_objcSurfaceValueStructs.put(struct, true) != null) return
            recordKey(struct)?.let(_objcSurfaceValueRecordKeys::add)
            markPointerStruct(struct)
            for (field in struct.members().filterIsInstance<Declaration.Variable>()) {
                TypeMapper.namedStruct(field.type())?.declaration?.let(::markValueStruct)
                TypeMapper.pointedStruct(field.type())?.declaration?.let(::markPointerStruct)
                resolveObjCEnum(field.type())?.let { _objcSurfaceEnums[it] = true }
            }
        }

        fun mark(type: org.graphiks.kextract.Type) {
            TypeMapper.namedStruct(type)?.declaration?.let(::markValueStruct)
            TypeMapper.pointedStruct(type)?.declaration?.let(::markPointerStruct)
            val generated = resolveObjCEnum(type) ?: return
            _objcSurfaceEnums[generated] = true
        }

        for (declaration in toplevel.members()) {
            if (Skip.isPresent(declaration)) continue
            when (declaration) {
                is Declaration.ObjCClass -> {
                    declaration.methods().forEach { method ->
                        mark(method.returnType())
                        method.parameters().forEach { mark(it.type()) }
                    }
                    declaration.properties().forEach { mark(it.type()) }
                }
                is Declaration.ObjCProtocol -> {
                    declaration.methods().forEach { method ->
                        mark(method.returnType())
                        method.parameters().forEach { mark(it.type()) }
                    }
                    declaration.properties().forEach { mark(it.type()) }
                }
                is Declaration.ObjCCategory -> {
                    declaration.methods().forEach { method ->
                        mark(method.returnType())
                        method.parameters().forEach { mark(it.type()) }
                    }
                    declaration.properties().forEach { mark(it.type()) }
                }
            }
        }

        fun markCValueUse(
            type: org.graphiks.kextract.Type,
            pointerStructs: IdentityHashMap<Declaration.Scoped, Boolean>,
        ) {
            val struct = TypeMapper.namedStruct(type)
            if (struct != null) {
                if (pointerStructs.containsKey(struct.declaration)) {
                    markValueStruct(struct.declaration)
                }
                return
            }
            when {
                type is org.graphiks.kextract.Type.Array ->
                    markCValueUse(type.elementType(), pointerStructs)
                type is org.graphiks.kextract.Type.Delegated &&
                    type.kind() != org.graphiks.kextract.Type.Delegated.Kind.POINTER ->
                    markCValueUse(type.type(), pointerStructs)
            }
        }

        // Resolve direct C consumers before legacy record fields so declaration order cannot
        // decide whether a field's record is already pointer-capable.
        do {
            val valueCount = _objcSurfaceValueStructs.size
            val pointerCount = _objcSurfacePointerStructs.size
            for (declaration in toplevel.members()) {
                if (Skip.isPresent(declaration)) continue
                when (declaration) {
                    is Declaration.Function -> {
                        markCValueUse(declaration.type().returnType(), _objcSurfacePointerStructs)
                        declaration.type().argumentTypes().forEach {
                            markCValueUse(it, _objcSurfacePointerStructs)
                        }
                    }
                    is Declaration.Variable ->
                        markCValueUse(declaration.type(), _objcSurfacePointerStructs)
                }
            }
        } while (
            valueCount != _objcSurfaceValueStructs.size ||
            pointerCount != _objcSurfacePointerStructs.size
        )

        // Keep the direct-consumer provenance stable. Pointer wrappers discovered while
        // materializing legacy layouts must not retroactively turn their owner non-legacy.
        val directPointerStructs =
            IdentityHashMap<Declaration.Scoped, Boolean>(_objcSurfacePointerStructs)
        do {
            val valueCount = _objcSurfaceValueStructs.size
            val pointerCount = _objcSurfacePointerStructs.size
            for (declaration in toplevel.members()) {
                if (Skip.isPresent(declaration)) continue
                if (declaration is Declaration.Scoped) {
                    val isLegacyRecord =
                        (declaration.kind() == Declaration.Scoped.Kind.STRUCT ||
                            declaration.kind() == Declaration.Scoped.Kind.UNION) &&
                            !directPointerStructs.containsKey(declaration)
                    if (isLegacyRecord) {
                        declaration.members()
                            .filterIsInstance<Declaration.Variable>()
                            .forEach {
                                markCValueUse(it.type(), _objcSurfacePointerStructs)
                            }
                    }
                }
            }
        } while (
            valueCount != _objcSurfaceValueStructs.size ||
            pointerCount != _objcSurfacePointerStructs.size
        )

        selectObjCSurfaceRecordRepresentatives(toplevel)

        _objcSurfacePointerTypedefNames = toplevel.members()
            .filterIsInstance<Declaration.Typedef>()
            .filterNot(Skip::isPresent)
            .mapNotNull { typedef ->
                TypeMapper.pointedStruct(typedef.type())
                    ?.takeIf { isObjCSurfacePointerStruct(it.declaration) }
                    ?.let { javaName(typedef.name()) }
            }
            .toSet()
    }

    private fun selectObjCSurfaceRecordRepresentatives(toplevel: Declaration.Scoped) {
        _objcSurfaceRecordRepresentatives.clear()
        for (key in _objcSurfacePointerRecordKeys) {
            val candidates = toplevel.members()
                .filterIsInstance<Declaration.Scoped>()
                .filterNot(Skip::isPresent)
                .filter { recordKey(it) == key }
            val exactUses = if (key in _objcSurfaceValueRecordKeys) {
                _objcSurfaceValueStructs
            } else {
                _objcSurfacePointerStructs
            }
            val representative = candidates.firstOrNull(exactUses::containsKey)
                ?: candidates.maxByOrNull { candidate ->
                    (if (candidate.members().isNotEmpty()) 1 else 0)
                }
            if (representative != null) {
                _objcSurfaceRecordRepresentatives[representative] = true
            }
        }
    }

    private fun shouldEmitObjCSurfaceRecord(record: Declaration.Scoped): Boolean {
        val key = recordKey(record) ?: return true
        return key !in _objcSurfacePointerRecordKeys ||
            _objcSurfaceRecordRepresentatives.containsKey(record)
    }

    private fun recordKey(record: Declaration.Scoped): String? =
        record.name().takeIf(String::isNotEmpty)?.let { "${record.kind()}:$it" }

    private fun resolveGeneratedEnum(enumDecl: Declaration.Scoped): Declaration.Scoped? {
        val candidates = _topLevelEnumsByName[enumDecl.name()].orEmpty()
        val exact = candidates.firstOrNull { it === enumDecl }
        if (exact != null) return if (Skip.isPresent(exact)) null else exact

        return candidates.filterNot(Skip::isPresent).singleOrNull()
    }

    fun javaName(name: String): String = KotlinNameMangler.mangle(name)

    fun lookupName(decl: Declaration): String = decl.name()

    /** Converts a DLL filename to a valid Kotlin identifier for the lookup variable. */
    private fun dllLookupVarName(dll: String): String =
        "_DLL_" + dll.uppercase().replace(Regex("[^A-Z0-9_]"), "_")

    /**
     * Extracts direct class members into dispatch-kind-aware keys for protocol/category
     * extension deduplication. Exact selector checks for Kotlin overrides are rebuilt from the
     * direct class catalogue by [KotlinObjCClassBuilder].
     */
    private fun extractClassExtensionSignatures(decl: Declaration.ObjCClass): Set<String> {
        val sigs = mutableSetOf<String>()
        for (method in decl.methods()) {
            sigs.add(objcMemberSignatureKey(method.isClassMethod(), method.selector()))
        }
        for (property in decl.properties()) {
            sigs.add(objcMemberSignatureKey(property.isClassProperty(), property.getterSelector()))
            if (!property.isReadOnly()) {
                sigs.add(objcMemberSignatureKey(property.isClassProperty(), property.setterSelector()))
            }
        }
        return sigs
    }
}
