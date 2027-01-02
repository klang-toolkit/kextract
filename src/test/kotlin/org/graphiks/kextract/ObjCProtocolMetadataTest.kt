package org.graphiks.kextract

import io.kotest.core.annotation.EnabledIf
import io.kotest.core.annotation.MacCondition
import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import org.graphiks.kextract.clang.Cursor
import org.graphiks.kextract.clang.CursorKind
import org.graphiks.kextract.clang.Diagnostic
import org.graphiks.kextract.clang.LibClang
import org.graphiks.kextract.clang.TranslationUnit
import org.graphiks.kextract.clang.Type as ClangType
import org.graphiks.kextract.clang.TypeKind
import org.graphiks.kextract.clang.libclang.CXCursor_LinkageSpec
import org.graphiks.kextract.clang.libclang.CXCursor_Namespace
import org.graphiks.kextract.clang.libclang.CXCursor_ObjCInterfaceDecl
import org.graphiks.kextract.clang.libclang.CXCursor_ObjCProtocolDecl
import org.graphiks.kextract.clang.libclang.CXCursor_TranslationUnit
import org.graphiks.kextract.clang.libclang.CXCursor_UnexposedDecl
import org.graphiks.kextract.clang.libclang.CXTypeNullability_Invalid
import org.graphiks.kextract.clang.libclang.CXTypeNullability_NonNull
import org.graphiks.kextract.clang.libclang.CXTypeNullability_Nullable
import org.graphiks.kextract.clang.libclang.CXTypeNullability_NullableResult
import org.graphiks.kextract.pipeline.KextractTool
import java.io.File
import java.nio.file.Files

/**
 * Task 1 characterization: structured Objective-C protocol metadata over real libclang.
 *
 * Locked evidence rule (LLVM 22.1.6, see stage2-evidence/metadata-probes.md):
 * - Structured protocol refs are reported only on the ObjC object type layer (TypeKind.ObjCObject),
 *   reached via getPointeeType() from an ObjC object-pointer layer; pointer/sugar layers report 0.
 * - Attributed sugar unwraps via modifiedType(); namedType() does not unwrap typedef sugar
 *   (it returns the same typedef type), so typedef forms reach refs only through canonicalType(),
 *   which preserves outer pointer depth.
 * - Directness is the getPointeeType depth from the sugar-unwrapped object-pointer layer to the
 *   ref-bearing object layer: direct id<P> = depth 1, pointer-to-id<P> = depth >= 2 (excluded).
 * - Identity is the protocol cursor kind (ObjCProtocolDecl) and USR; spellings are diagnostic
 *   data only. Nullability is read on the original sugared type, never on the canonical layer.
 */

/** One structured protocol reference read through the [ClangType] facade. */
private data class RefInfo(val kind: CursorKind, val spelling: String, val usr: String)

/** One evidence layer around an original sugared type. */
private data class LayerInfo(
    val label: String,
    val kind: TypeKind,
    val spelling: String,
    val nullability: Int,
    val refCount: Int,
    val refs: List<RefInfo>,
    val declKind: CursorKind?,
)

/** Raw characterization of one ObjC method/property cursor and its type evidence layers. */
private data class MemberProbe(
    val cursorKind: CursorKind,
    val name: String,
    val layers: List<LayerInfo>,
    val pointeeChains: List<LayerInfo>,
) {
    fun original(): LayerInfo = layers.first()
    fun evidenceLayers(): List<LayerInfo> = layers + pointeeChains
    fun layer(label: String): LayerInfo =
        evidenceLayers().firstOrNull { it.label == label }
            ?: error("layer '$label' missing for probe '$name'")
    fun refBearingLayers(): List<LayerInfo> = evidenceLayers().filter { it.refCount > 0 }
    fun allRefs(): List<RefInfo> = evidenceLayers().flatMap { it.refs }
}

/** Methods and properties are collected separately: implicit property accessors share names. */
private data class ContainerProbe(
    val methods: Map<String, MemberProbe>,
    val properties: Map<String, MemberProbe>,
)

/** Result of a container search, including the raw match evidence. */
private data class ContainerSearch(val probe: ContainerProbe?, val matches: List<String>)

private data class DiagInfo(val severity: Int, val spelling: String)

private fun List<DiagInfo>.errors(): List<DiagInfo> =
    filter { it.severity >= Diagnostic.CXDiagnostic_Error }

private fun probeLayer(label: String, type: ClangType): LayerInfo {
    val count = type.objCProtocolRefCount()
    val refs = (0 until count).map { index ->
        val decl = type.objCProtocolDecl(index)
        RefInfo(decl.kind(), decl.spelling(), decl.USR())
    }
    return LayerInfo(
        label, type.kind(), type.spelling(), type.nullability0(), count, refs,
        type.getDeclarationCursor().kindOrNull(),
    )
}

/**
 * Pointer-depth evidence: follow getPointeeType() through Pointer and ObjCObjectPointer layers
 * (at most 4 hops) to record at which depth structured protocol refs appear, if anywhere.
 */
private fun pointeeChain(type: ClangType, prefix: String): List<LayerInfo> {
    val chain = mutableListOf<LayerInfo>()
    var current = type
    for (depth in 1..4) {
        val kind = current.kind()
        if (kind != TypeKind.Pointer && kind != TypeKind.ObjCObjectPointer) break
        val next = current.getPointeeType()
        if (next.isInvalid()) break
        chain.add(probeLayer("$prefix$depth", next))
        current = next
    }
    return chain
}

/**
 * Bounded structured walk over one sugared type: unwrap [TypeKind.Attributed] through
 * modifiedType() and [TypeKind.Typedef] through namedType(), at most 32 hops, with a cycle
 * guard; the attributed-stripped and canonical layers are recorded as evidence. A pointee
 * chain is recorded from every walk layer so the ref-bearing layer is always observed.
 */
private fun probeMember(cursorKind: CursorKind, name: String, type: ClangType): MemberProbe {
    val walkTypes = mutableListOf<Pair<String, ClangType>>()
    walkTypes.add("original" to type)
    walkTypes.add("withoutAttributed" to type.withoutAttributedTypes())
    var current = type
    var hops = 0
    while (hops < 32) {
        val next = when (current.kind()) {
            TypeKind.Attributed -> current.modifiedType()
            TypeKind.Typedef -> current.namedType()
            else -> null
        } ?: break
        hops++
        walkTypes.add("hop$hops" to next)
        if (next.isInvalid()) break
        if (next.kind() == current.kind() && next.spelling() == current.spelling()) break
        current = next
    }
    walkTypes.add("canonical" to type.canonicalType())
    val layers = walkTypes.map { (label, layerType) -> probeLayer(label, layerType) }
    val chains = walkTypes.flatMap { (label, layerType) -> pointeeChain(layerType, "$label.pointee") }
    return MemberProbe(cursorKind, name, layers, chains)
}

private fun readMembers(container: Cursor): ContainerProbe {
    val methods = mutableMapOf<String, MemberProbe>()
    val properties = mutableMapOf<String, MemberProbe>()
    container.forEach { child ->
        when (child.kindOrNull()) {
            CursorKind.ObjCInstanceMethodDecl, CursorKind.ObjCClassMethodDecl -> {
                // Method returns must use resultType(); cursor.type() is Invalid for ObjC methods.
                methods.putIfAbsent(
                    child.spelling(),
                    probeMember(child.kind(), child.spelling(), child.resultType()),
                )
            }
            CursorKind.ObjCPropertyDecl -> {
                properties[child.spelling()] =
                    probeMember(child.kind(), child.spelling(), child.type())
            }
            else -> {}
        }
    }
    return ContainerProbe(methods, properties)
}

/**
 * Locates a top-level ObjC container and reads its method/property probes. Definition cursors
 * are preferred over forward declarations; every match is recorded as evidence.
 */
private fun findMembers(
    tu: TranslationUnit,
    containerKind: CursorKind,
    containerName: String,
): ContainerSearch {
    var definition: ContainerProbe? = null
    var fallback: ContainerProbe? = null
    val matches = mutableListOf<String>()
    // CursorKind is a partial enum, so transparent containers are compared as raw kind ints.
    val transparent = setOf(
        CXCursor_TranslationUnit(), CXCursor_UnexposedDecl(),
        CXCursor_Namespace(), CXCursor_LinkageSpec(),
    )
    fun visit(cursor: Cursor) {
        if (definition != null) return
        if (cursor.kind0() == containerKind.value && cursor.spelling() == containerName) {
            val isDefinition = cursor.isDefinition()
            matches.add("kind0=${cursor.kind0()} isDefinition=$isDefinition")
            val probe = readMembers(cursor)
            if (isDefinition) definition = probe else if (fallback == null) fallback = probe
            return
        }
        if (cursor.kind0() in transparent) cursor.forEach { visit(it) }
    }
    visit(tu.getCursor())
    return ContainerSearch(definition ?: fallback, matches)
}

private fun parseRaw(source: String, block: (TranslationUnit) -> Unit): List<DiagInfo> {
    val diagnostics = mutableListOf<DiagInfo>()
    LibClang.createIndex(false).use { index ->
        index.parse("kextract_protocol_metadata_probe.h", source, { d ->
            diagnostics.add(DiagInfo(d.severity(), d.spelling()))
            d.close()
        }, false, "-x", "objective-c").use { tu -> block(tu) }
    }
    return diagnostics
}

/**
 * Parses a real framework header through an ASCII `#include` wrapper, mirroring
 * KextractTool.parse; passing multi-byte header text as unsaved content would truncate it
 * (CXUnsavedFile.Length is set from the UTF-16 length in Index.parse).
 */
private fun parseMetalRaw(headerPath: String, sdk: String, block: (TranslationUnit) -> Unit): List<DiagInfo> {
    val diagnostics = mutableListOf<DiagInfo>()
    LibClang.createIndex(false).use { index ->
        index.parse("kextract_metadata_probe.h", "#include \"$headerPath\"", { d ->
            diagnostics.add(DiagInfo(d.severity(), d.spelling()))
            d.close()
        }, false,
            "-x", "objective-c",
            "-I", clangBuiltinIncludeDir(),
            "-F$sdk/System/Library/Frameworks",
            "-isysroot", sdk,
        ).use { tu -> block(tu) }
    }
    return diagnostics
}

private fun macosSdkPath(): String {
    val process = ProcessBuilder("xcrun", "--sdk", "macosx", "--show-sdk-path")
        .redirectErrorStream(true)
        .start()
    val output = process.inputStream.bufferedReader().use { it.readText().trim() }
    check(process.waitFor() == 0) { "xcrun failed to locate the macOS SDK: $output" }
    return output
}

private fun clangBuiltinIncludeDir(): String {
    val libraryDirs = System.getProperty("java.library.path").orEmpty()
        .split(File.pathSeparator)
        .map(::File)
    val llvmLibraryDir = libraryDirs.firstOrNull { dir ->
        dir.parentFile?.let { home -> File(home, "bin/clang").isFile } == true
    }
    if (llvmLibraryDir != null) {
        val llvmHome = llvmLibraryDir.parentFile
            ?: error("LLVM home not found from ${llvmLibraryDir.absolutePath}")
        val clang = File(llvmHome, "bin/clang")
        val process = ProcessBuilder(clang.absolutePath, "-print-resource-dir")
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.bufferedReader().use { it.readText().trim() }
        check(process.waitFor() == 0) { "clang -print-resource-dir failed: $output" }
        val include = File(output, "include")
        check(File(include, "stdarg.h").isFile) { "stdarg.h not found in $include" }
        return include.absolutePath
    }
    for (dir in libraryDirs) {
        val clangRoot = dir.parentFile?.let { home -> File(home, "lib/clang") } ?: continue
        val include = clangRoot.listFiles()?.toList().orEmpty()
            .filter { it.isDirectory }
            .sortedBy { it.name }
            .map { File(it, "include") }
            .firstOrNull { File(it, "stdarg.h").isFile }
        if (include != null) return include.absolutePath
    }
    error(
        "LLVM builtin include directory not found in " +
            libraryDirs.joinToString(File.pathSeparator) { it.absolutePath },
    )
}

private fun MemberProbe.dump(): String = buildString {
    appendLine("probe '$name' (cursorKind=$cursorKind)")
    for (layer in evidenceLayers()) {
        appendLine(
            "  layer ${layer.label}: kind=${layer.kind} spelling='${layer.spelling}'" +
                " nullability=${layer.nullability} refCount=${layer.refCount} declKind=${layer.declKind}"
        )
        for (ref in layer.refs) {
            appendLine("    ref: kind=${ref.kind} spelling='${ref.spelling}' usr='${ref.usr}'")
        }
    }
}

@EnabledIf(MacCondition::class)
class ObjCProtocolMetadataTest : FreeSpec({

    val mainFixture = """
        @protocol KxProvider;
        @protocol KxOther;
        typedef id<KxProvider> KxProviderRef;
        typedef KxProviderRef KxProviderRefChain;

        @protocol KxProvider
        - (long)value;
        @end
        @protocol KxOther
        - (long)other;
        @end
        @protocol KxMetadata
        - (id<KxProvider>)direct;
        - (id <KxProvider>)spaced;
        - (_Nullable id<KxProvider>)nullableDirect;
        - (id<KxProvider, KxOther>)ambiguous;
        - (id<KxProvider> *)indirect;
        - (KxProviderRef)typedefed;
        - (KxProviderRefChain)typedefChain;
        @property (readonly) id<KxProvider> propertyDirect;
        @property (readonly) id<KxProvider> *propertyIndirect;
        @end
    """.trimIndent()

    val attributedFixture = """
        @protocol KxAttrProvider;
        typedef id<KxAttrProvider> KxPlainRef;
        typedef _Nullable id<KxAttrProvider> KxNullableRef;

        @protocol KxAttrProvider
        - (long)value;
        @end
        @protocol KxAttrMetadata
        - (KxNullableRef)attrInsideTypedef;
        - (_Nullable KxPlainRef)attrOutsideTypedef;
        @end
    """.trimIndent()

    val genericsFixture = """
        @protocol KxProvider
        - (long)value;
        @end
        @interface KxRoot
        @end
        @interface NSString : KxRoot
        @end
        @interface NSArray<ElementType> : KxRoot
        @end
        @protocol KxGenerics
        - (NSString *)plainClass;
        - (NSArray<NSString *> *)genericClass;
        - (NSArray<id<KxProvider>> *)genericProtocolArg;
        @end
    """.trimIndent()

    val collisionFixture = """
        @protocol KxCollision
        - (long)protocolValue;
        @end
        @interface KxCollision
        - (long)classValue;
        @end
        @protocol KxCollisionUser
        - (id<KxCollision>)protocolForm;
        - (KxCollision *)classForm;
        @end
    """.trimIndent()

    val redeclFixture = """
        @protocol KxProvider;
        @protocol KxOther;
        @protocol KxProvider
        - (long)value;
        @end
        @protocol KxOther
        - (long)other;
        @end
        @protocol KxRedeclParent
        - (_Nullable id<KxProvider>)item;
        - (id<KxProvider>)shared;
        @end
        @protocol KxRedeclChild <KxRedeclParent>
        - (id<KxProvider>)item;
        @end
        @protocol KxRedeclOtherChild <KxRedeclParent>
        - (id<KxProvider, KxOther>)shared;
        @end
    """.trimIndent()

    val unprovenTypedefFixture = """
        @protocol KxProvider
        - (long)value;
        @end
        typedef id<KxProvider> *KxProviderRefPtr;
        @protocol KxUnprovenTypedef
        - (KxProviderRefPtr)typedefIndirect;
        @end
    """.trimIndent()

    fun probesFor(
        fixture: String,
        container: String,
        kind: CursorKind = CursorKind.ObjCProtocolDecl,
    ): ContainerProbe {
        var search: ContainerSearch? = null
        val diagnostics = parseRaw(fixture) { tu -> search = findMembers(tu, kind, container) }
        if (diagnostics.isNotEmpty()) println("diagnostics for $container: $diagnostics")
        diagnostics.errors() shouldBe emptyList()
        val found = search ?: error("no search result for $container")
        if (found.matches.isNotEmpty()) println("findMembers($container) matches: ${found.matches}")
        return found.probe ?: error("container $container not found")
    }

    var mainCache: ContainerProbe? = null
    fun mainProbes(): ContainerProbe {
        mainCache?.let { return it }
        return probesFor(mainFixture, "KxMetadata").also { mainCache = it }
    }

    // ── Task 2 model-level capture controls (KextractTool.parse) ────────────

    val modelCache = mutableMapOf<String, Declaration.Scoped>()

    fun parseModel(fixture: String): Declaration.Scoped {
        val tmp = Files.createTempFile("kextract_protocol_metadata_model_", ".h")
        return try {
            tmp.toFile().writeText(fixture)
            KextractTool.parse(listOf(tmp.toString()), "-x", "objective-c")
        } finally {
            Files.deleteIfExists(tmp)
        }
    }

    fun modelParsed(key: String, fixture: String): Declaration.Scoped =
        modelCache.getOrPut(key) { parseModel(fixture) }

    fun modelProtocol(key: String, fixture: String, name: String): Declaration.ObjCProtocol =
        modelParsed(key, fixture).members().filterIsInstance<Declaration.ObjCProtocol>()
            .single { it.name() == name }

    val metalModelCache = mutableMapOf<String, Declaration.ObjCProtocol>()

    /** Model-level real-Metal control, mirroring ObjCNullabilityTest.metalProtocol. */
    fun metalProtocolModel(header: String, name: String): Declaration.ObjCProtocol {
        val key = "$header:$name"
        metalModelCache[key]?.let { return it }
        val sdk = macosSdkPath()
        val protocol = KextractTool.parse(
            listOf("$sdk/System/Library/Frameworks/Metal.framework/Headers/$header"),
            "-x", "objective-c",
            "-I", clangBuiltinIncludeDir(),
            "-F$sdk/System/Library/Frameworks",
            "-isysroot", sdk,
        ).members().filterIsInstance<Declaration.ObjCProtocol>()
            .single { it.name() == name }
        metalModelCache[key] = protocol
        return protocol
    }

    "clang builtin include resolution" - {
        "uses packaged headers when bin/clang is absent" {
            val previous = System.getProperty("java.library.path")
            val root = Files.createTempDirectory("kextract_trimmed_llvm_").toFile()
            try {
                val libraryDir = File(root, "lib").apply { mkdirs() }
                val includeDir = File(root, "lib/clang/22/include").apply { mkdirs() }
                File(includeDir, "stdarg.h").writeText("/* packaged test header */")
                System.setProperty("java.library.path", libraryDir.absolutePath)

                clangBuiltinIncludeDir() shouldBe includeDir.absolutePath
            } finally {
                if (previous == null) System.clearProperty("java.library.path")
                else System.setProperty("java.library.path", previous)
                root.deleteRecursively()
            }
        }
    }

    "T1 direct id<P> forms across raw/attributed/canonical layers" - {
        "direct and spaced forms expose structured ObjCProtocolDecl refs at the object pointee layer" {
            val probes = mainProbes()
            val selected = listOf("direct", "spaced").map { probes.methods.getValue(it) }
            selected.forEach { println(it.dump()) }
            for (probe in selected) {
                probe.cursorKind shouldBe CursorKind.ObjCInstanceMethodDecl
                // Refs are not reported on the object-pointer layer itself...
                probe.layers.forEach { it.refCount shouldBe 0 }
                // ...they live on the ObjC object type reached by one getPointeeType hop.
                val bearing = probe.refBearingLayers()
                bearing.isNotEmpty() shouldBe true
                bearing.forEach { it.kind shouldBe TypeKind.ObjCObject }
                bearing.forEach { it.label.endsWith(".pointee1") shouldBe true }
                probe.allRefs().map { it.kind }.distinct() shouldBe listOf(CursorKind.ObjCProtocolDecl)
                probe.allRefs().map { it.spelling }.distinct() shouldBe listOf("KxProvider")
                probe.allRefs().map { it.usr }.distinct().single().isEmpty() shouldBe false
                probe.original().nullability shouldBe CXTypeNullability_Invalid()
            }
        }

        "nullable form reads nullability on the original sugared type" {
            val probe = mainProbes().methods.getValue("nullableDirect")
            println(probe.dump())
            probe.original().kind shouldBe TypeKind.Attributed
            probe.original().nullability shouldBe CXTypeNullability_Nullable()
            // Attributed sugar unwraps through modifiedType() to the object-pointer layer.
            probe.layer("hop1").kind shouldBe TypeKind.ObjCObjectPointer
            val bearing = probe.refBearingLayers()
            bearing.isNotEmpty() shouldBe true
            bearing.forEach { it.kind shouldBe TypeKind.ObjCObject }
            bearing.forEach { it.label.endsWith(".pointee1") shouldBe true }
            probe.allRefs().map { it.kind }.distinct() shouldBe listOf(CursorKind.ObjCProtocolDecl)
            probe.allRefs().map { it.spelling }.distinct() shouldBe listOf("KxProvider")
        }
    }

    "T2 multi-protocol id<P1,P2> ref count, order and ambiguity detection" {
        val probe = mainProbes().methods.getValue("ambiguous")
        println(probe.dump())
        val bearing = probe.refBearingLayers()
        bearing.isNotEmpty() shouldBe true
        bearing.forEach { it.kind shouldBe TypeKind.ObjCObject }
        val first = bearing.first()
        first.refCount shouldBe 2
        first.refs.map { it.spelling } shouldContainExactly listOf("KxProvider", "KxOther")
        first.refs.map { it.kind } shouldContainExactly
            listOf(CursorKind.ObjCProtocolDecl, CursorKind.ObjCProtocolDecl)
        first.refs.map { it.usr }.distinct().size shouldBe 2
        // Ambiguity decision: more than one structured ref -> unsupported for single-protocol typing.
        probe.allRefs().map { it.kind }.distinct() shouldBe listOf(CursorKind.ObjCProtocolDecl)
    }

    "T3 typedef id<P> Ref sugar preserves refs through the canonical fallback" {
        val probe = mainProbes().methods.getValue("typedefed")
        println(probe.dump())
        probe.original().kind shouldBe TypeKind.Typedef
        // namedType() does not unwrap typedef sugar on this libclang: the walk cycles and stops.
        probe.layers.map { it.label } shouldBe listOf("original", "withoutAttributed", "hop1", "canonical")
        probe.layer("hop1").kind shouldBe TypeKind.Typedef
        // The canonical layer unwraps the typedef and preserves directness (object pointer).
        probe.layer("canonical").kind shouldBe TypeKind.ObjCObjectPointer
        val bearing = probe.refBearingLayers()
        bearing.map { it.label } shouldBe listOf("canonical.pointee1")
        bearing.single().kind shouldBe TypeKind.ObjCObject
        bearing.single().refCount shouldBe 1
        probe.allRefs().map { it.kind }.distinct() shouldBe listOf(CursorKind.ObjCProtocolDecl)
        probe.allRefs().map { it.spelling }.distinct() shouldBe listOf("KxProvider")
    }

    "T4 two-level typedef chain collapses to the same canonical object pointer" {
        val probe = mainProbes().methods.getValue("typedefChain")
        println(probe.dump())
        probe.original().kind shouldBe TypeKind.Typedef
        probe.layers.map { it.label } shouldBe listOf("original", "withoutAttributed", "hop1", "canonical")
        probe.layer("canonical").kind shouldBe TypeKind.ObjCObjectPointer
        val bearing = probe.refBearingLayers()
        bearing.map { it.label } shouldBe listOf("canonical.pointee1")
        bearing.single().refCount shouldBe 1
        probe.allRefs().map { it.kind }.distinct() shouldBe listOf(CursorKind.ObjCProtocolDecl)
        probe.allRefs().map { it.spelling }.distinct() shouldBe listOf("KxProvider")
    }

    "T5 attributed/typedef unwrap ordering" - {
        "attribute outside the typedef unwraps attributed first, then needs the canonical fallback" {
            val probe = probesFor(attributedFixture, "KxAttrMetadata").methods.getValue("attrOutsideTypedef")
            println(probe.dump())
            probe.original().kind shouldBe TypeKind.Attributed
            probe.original().nullability shouldBe CXTypeNullability_Nullable()
            probe.layer("hop1").kind shouldBe TypeKind.Typedef
            probe.layer("canonical").kind shouldBe TypeKind.ObjCObjectPointer
            val bearing = probe.refBearingLayers()
            bearing.map { it.label } shouldBe listOf("canonical.pointee1")
            probe.allRefs().map { it.kind }.distinct() shouldBe listOf(CursorKind.ObjCProtocolDecl)
            probe.allRefs().map { it.spelling }.distinct() shouldBe listOf("KxAttrProvider")
        }

        "attribute inside the typedef keeps nullability on the original typedef layer" {
            val probe = probesFor(attributedFixture, "KxAttrMetadata").methods.getValue("attrInsideTypedef")
            println(probe.dump())
            probe.original().kind shouldBe TypeKind.Typedef
            probe.original().nullability shouldBe CXTypeNullability_Nullable()
            // Canonicalization drops nullability; it must never be read from the canonical layer.
            probe.layer("canonical").nullability shouldBe CXTypeNullability_Invalid()
            val bearing = probe.refBearingLayers()
            bearing.map { it.label } shouldBe listOf("canonical.pointee1")
            probe.allRefs().map { it.kind }.distinct() shouldBe listOf(CursorKind.ObjCProtocolDecl)
            probe.allRefs().map { it.spelling }.distinct() shouldBe listOf("KxAttrProvider")
        }
    }

    "T6 class and lightweight-generic forms never acquire protocol refs" {
        val probes = probesFor(genericsFixture, "KxGenerics")
        val selected = listOf("plainClass", "genericClass", "genericProtocolArg")
            .map { probes.methods.getValue(it) }
        selected.forEach { println(it.dump()) }
        for (probe in selected) {
            probe.evidenceLayers().forEach { layer -> layer.refCount shouldBe 0 }
            probe.allRefs().isEmpty() shouldBe true
        }
        // Class controls resolve to interface declarations, never protocol refs.
        probes.methods.getValue("plainClass").layer("original.pointee1").declKind shouldBe
            CursorKind.ObjCInterfaceDecl
    }

    "T7 protocol/class name collision keeps structured cursor identity" {
        var protocolSearch: ContainerSearch? = null
        var interfaceSearch: ContainerSearch? = null
        var userSearch: ContainerSearch? = null
        val diagnostics = parseRaw(collisionFixture) { tu ->
            protocolSearch = findMembers(tu, CursorKind.ObjCProtocolDecl, "KxCollision")
            interfaceSearch = findMembers(tu, CursorKind.ObjCInterfaceDecl, "KxCollision")
            userSearch = findMembers(tu, CursorKind.ObjCProtocolDecl, "KxCollisionUser")
        }
        diagnostics.errors() shouldBe emptyList()
        val pm = protocolSearch ?: error("no protocol search result")
        val im = interfaceSearch ?: error("no interface search result")
        val um = userSearch ?: error("no user search result")
        println("T7 protocol matches: ${pm.matches}")
        println("T7 interface matches: ${im.matches}")
        val pmProbe = pm.probe ?: error("protocol KxCollision not found")
        val imProbe = im.probe ?: error("interface KxCollision not found")
        val umProbe = um.probe ?: error("protocol KxCollisionUser not found")
        // The colliding name resolves to distinct structured cursor kinds.
        pm.matches.any { it.startsWith("kind0=${CXCursor_ObjCProtocolDecl()} ") } shouldBe true
        im.matches.any { it.startsWith("kind0=${CXCursor_ObjCInterfaceDecl()} ") } shouldBe true
        pmProbe.methods.containsKey("protocolValue") shouldBe true
        imProbe.methods.containsKey("classValue") shouldBe true
        val protocolForm = umProbe.methods.getValue("protocolForm")
        val classForm = umProbe.methods.getValue("classForm")
        println(protocolForm.dump())
        println(classForm.dump())
        protocolForm.refBearingLayers().isNotEmpty() shouldBe true
        protocolForm.allRefs().map { it.kind }.distinct() shouldBe listOf(CursorKind.ObjCProtocolDecl)
        protocolForm.allRefs().map { it.spelling }.distinct() shouldBe listOf("KxCollision")
        // The class control resolves to an ObjCInterfaceDecl cursor and zero protocol refs.
        classForm.evidenceLayers().forEach { it.refCount shouldBe 0 }
        classForm.allRefs().isEmpty() shouldBe true
        classForm.layer("original.pointee1").declKind shouldBe CursorKind.ObjCInterfaceDecl
    }

    "T8 property id<P> versus id<P> * share the capture path" {
        val probes = mainProbes()
        val direct = probes.properties.getValue("propertyDirect")
        val indirect = probes.properties.getValue("propertyIndirect")
        println(direct.dump())
        println(indirect.dump())
        direct.cursorKind shouldBe CursorKind.ObjCPropertyDecl
        indirect.cursorKind shouldBe CursorKind.ObjCPropertyDecl
        // Same layer mechanics as the method path: refs at the object pointee (depth 1).
        direct.refBearingLayers().isNotEmpty() shouldBe true
        direct.refBearingLayers().forEach { it.label.endsWith(".pointee1") shouldBe true }
        direct.allRefs().map { it.kind }.distinct() shouldBe listOf(CursorKind.ObjCProtocolDecl)
        direct.allRefs().map { it.spelling }.distinct() shouldBe listOf("KxProvider")
        // Implicit property accessor methods exist and share the same capture path.
        probes.methods.containsKey("propertyDirect") shouldBe true
        // Indirect property: the outer C pointer keeps every walk layer raw; refs appear at depth 2.
        indirect.original().kind shouldBe TypeKind.Pointer
        indirect.layers.forEach { it.refCount shouldBe 0 }
        val bearing = indirect.refBearingLayers()
        bearing.isNotEmpty() shouldBe true
        bearing.forEach { it.label.endsWith(".pointee2") shouldBe true }
    }

    "T9 method returning id<P> * keeps the outer pointer raw" {
        val probe = mainProbes().methods.getValue("indirect")
        println(probe.dump())
        probe.cursorKind shouldBe CursorKind.ObjCInstanceMethodDecl
        probe.original().kind shouldBe TypeKind.Pointer
        probe.layers.forEach { it.refCount shouldBe 0 }
        // Refs exist only behind two pointer hops, so the directness rule excludes this form.
        val bearing = probe.refBearingLayers()
        bearing.isNotEmpty() shouldBe true
        bearing.forEach { it.label.endsWith(".pointee2") shouldBe true }
        bearing.forEach { it.kind shouldBe TypeKind.ObjCObject }
        probe.allRefs().map { it.kind }.distinct() shouldBe listOf(CursorKind.ObjCProtocolDecl)
        probe.allRefs().map { it.spelling }.distinct() shouldBe listOf("KxProvider")
    }

    "T10 parent/child redeclarations expose metadata to the override planner" {
        var parent: ContainerSearch? = null
        var child: ContainerSearch? = null
        var otherChild: ContainerSearch? = null
        val diagnostics = parseRaw(redeclFixture) { tu ->
            parent = findMembers(tu, CursorKind.ObjCProtocolDecl, "KxRedeclParent")
            child = findMembers(tu, CursorKind.ObjCProtocolDecl, "KxRedeclChild")
            otherChild = findMembers(tu, CursorKind.ObjCProtocolDecl, "KxRedeclOtherChild")
        }
        if (diagnostics.isNotEmpty()) println("redecl diagnostics: $diagnostics")
        diagnostics.errors() shouldBe emptyList()
        val p = parent?.probe ?: error("KxRedeclParent not found")
        val c = child?.probe ?: error("KxRedeclChild not found")
        val oc = otherChild?.probe ?: error("KxRedeclOtherChild not found")
        val parentItem = p.methods.getValue("item")
        val childItem = c.methods.getValue("item")
        val parentShared = p.methods.getValue("shared")
        val childShared = oc.methods.getValue("shared")
        listOf(parentItem, childItem, parentShared, childShared).forEach { println(it.dump()) }
        parentItem.original().kind shouldBe TypeKind.Attributed
        parentItem.original().nullability shouldBe CXTypeNullability_Nullable()
        parentItem.allRefs().map { it.kind }.distinct() shouldBe listOf(CursorKind.ObjCProtocolDecl)
        parentItem.allRefs().map { it.spelling }.distinct() shouldBe listOf("KxProvider")
        childItem.original().nullability shouldBe CXTypeNullability_Invalid()
        childItem.allRefs().map { it.kind }.distinct() shouldBe listOf(CursorKind.ObjCProtocolDecl)
        childItem.allRefs().map { it.spelling }.distinct() shouldBe listOf("KxProvider")
        parentShared.refBearingLayers().first().refCount shouldBe 1
        childShared.refBearingLayers().first().refCount shouldBe 2
        childShared.refBearingLayers().first().refs.map { it.spelling } shouldContainExactly
            listOf("KxProvider", "KxOther")
    }

    "T11 first call to each facade wrapper resolves the runtime symbol" {
        val fixture = """
            @protocol KxProvider
            - (long)value;
            @end
            typedef id<KxProvider> KxProviderRef;
            @protocol KxSymbols
            - (id<KxProvider>)direct;
            - (KxProviderRef)typedefed;
            @end
        """.trimIndent()
        var refCount = -1
        var refKind: CursorKind? = null
        var refSpelling: String? = null
        var namedInvalid: Boolean? = null
        var namedKind: TypeKind? = null
        val diagnostics = parseRaw(fixture) { tu ->
            fun visit(cursor: Cursor) {
                if (cursor.kindOrNull() == CursorKind.ObjCInstanceMethodDecl) {
                    if (cursor.spelling() == "direct") {
                        val type = cursor.resultType()
                        // Wrapper calls must not throw: a missing lazy findOrThrow symbol fails here.
                        val objectType = type.getPointeeType()
                        refCount = objectType.objCProtocolRefCount()
                        val decl = objectType.objCProtocolDecl(0)
                        refKind = decl.kind()
                        refSpelling = decl.spelling()
                    }
                    if (cursor.spelling() == "typedefed") {
                        val named = cursor.resultType().namedType()
                        namedInvalid = named.isInvalid()
                        namedKind = named.kind()
                    }
                }
                cursor.forEach { visit(it) }
            }
            visit(tu.getCursor())
        }
        diagnostics.errors() shouldBe emptyList()
        println("T11 refCount=$refCount refKind=$refKind refSpelling=$refSpelling namedKind=$namedKind namedInvalid=$namedInvalid")
        refCount shouldBe 1
        refKind shouldBe CursorKind.ObjCProtocolDecl
        refSpelling shouldBe "KxProvider"
        namedInvalid shouldBe false
        // Observed: namedType() returns the same typedef type (no unwrap) on this libclang.
        namedKind shouldBe TypeKind.Typedef
    }

    "model-level control via KextractTool.parse keeps original-type nullability reads" {
        val tmp = Files.createTempFile("kextract_protocol_metadata_", ".h")
        try {
            tmp.toFile().writeText(mainFixture)
            val parsed = KextractTool.parse(listOf(tmp.toString()), "-x", "objective-c")
            val protocol = parsed.members().filterIsInstance<Declaration.ObjCProtocol>()
                .single { it.name() == "KxMetadata" }
            val methods = protocol.methods().associateBy { it.selector() }
            val properties = protocol.properties().associateBy { it.name() }
            methods.getValue("direct").returnNullability() shouldBe Declaration.ObjCNullability.INVALID
            methods.getValue("nullableDirect").returnNullability() shouldBe
                Declaration.ObjCNullability.NULLABLE
            properties.getValue("propertyDirect").typeNullability() shouldBe
                Declaration.ObjCNullability.INVALID
        } finally {
            Files.deleteIfExists(tmp)
        }
    }

    "real Metal metadata controls (raw clang)" - {
        val metalCache = mutableMapOf<String, ContainerProbe>()
        fun metalProbes(header: String, protocol: String): ContainerProbe {
            val key = "$header:$protocol"
            metalCache[key]?.let { return it }
            val sdk = macosSdkPath()
            val path = "$sdk/System/Library/Frameworks/Metal.framework/Headers/$header"
            var search: ContainerSearch? = null
            val diagnostics = parseMetalRaw(path, sdk) { tu ->
                search = findMembers(tu, CursorKind.ObjCProtocolDecl, protocol)
            }
            if (diagnostics.isNotEmpty()) println("Metal $header diagnostics: $diagnostics")
            diagnostics.errors() shouldBe emptyList()
            val found = search ?: error("no search result for $protocol")
            if (found.matches.isNotEmpty()) println("findMembers($protocol) matches: ${found.matches}")
            val result = found.probe ?: error("protocol $protocol not found in $header")
            metalCache[key] = result
            return result
        }

        "-[MTLLibrary newFunctionWithName:] -> protocols=[MTLFunction], nullability=NULLABLE" {
            val method = metalProbes("MTLLibrary.h", "MTLLibrary").methods.getValue("newFunctionWithName:")
            println(method.dump())
            method.cursorKind shouldBe CursorKind.ObjCInstanceMethodDecl
            method.original().kind shouldBe TypeKind.Attributed
            (method.original().nullability in
                setOf(CXTypeNullability_Nullable(), CXTypeNullability_NullableResult())) shouldBe true
            val bearing = method.refBearingLayers()
            bearing.isNotEmpty() shouldBe true
            bearing.forEach { it.kind shouldBe TypeKind.ObjCObject }
            bearing.forEach { it.label.endsWith(".pointee1") shouldBe true }
            method.allRefs().map { it.kind }.distinct() shouldBe listOf(CursorKind.ObjCProtocolDecl)
            method.allRefs().map { it.spelling }.distinct() shouldBe listOf("MTLFunction")
            method.allRefs().map { it.usr }.distinct().single().isEmpty() shouldBe false
        }

        "-[MTLDevice newCommandQueue] -> protocols=[MTLCommandQueue], nullability=NULLABLE" {
            val method = metalProbes("MTLDevice.h", "MTLDevice").methods.getValue("newCommandQueue")
            println(method.dump())
            method.cursorKind shouldBe CursorKind.ObjCInstanceMethodDecl
            method.original().kind shouldBe TypeKind.Attributed
            (method.original().nullability in
                setOf(CXTypeNullability_Nullable(), CXTypeNullability_NullableResult())) shouldBe true
            val bearing = method.refBearingLayers()
            bearing.isNotEmpty() shouldBe true
            bearing.forEach { it.kind shouldBe TypeKind.ObjCObject }
            bearing.forEach { it.label.endsWith(".pointee1") shouldBe true }
            method.allRefs().map { it.kind }.distinct() shouldBe listOf(CursorKind.ObjCProtocolDecl)
            method.allRefs().map { it.spelling }.distinct() shouldBe listOf("MTLCommandQueue")
        }

        "MTLLibrary.device property -> protocols=[MTLDevice], nullability=NON_NULL" {
            val property = metalProbes("MTLLibrary.h", "MTLLibrary").properties.getValue("device")
            println(property.dump())
            property.cursorKind shouldBe CursorKind.ObjCPropertyDecl
            property.original().kind shouldBe TypeKind.Attributed
            property.original().nullability shouldBe CXTypeNullability_NonNull()
            property.refBearingLayers().isNotEmpty() shouldBe true
            property.allRefs().map { it.kind }.distinct() shouldBe listOf(CursorKind.ObjCProtocolDecl)
            property.allRefs().map { it.spelling }.distinct() shouldBe listOf("MTLDevice")
        }
    }

    "Task 2 model-level protocol-qualified return metadata" - {
        "direct method and property returns expose exactly one protocol name with isDirectId" {
            val protocol = modelProtocol("main", mainFixture, "KxMetadata")
            val methods = protocol.methods().associateBy { it.selector() }
            val properties = protocol.properties().associateBy { it.name() }
            val expected =
                Declaration.ObjCProtocolQualifiedType(listOf("KxProvider"), isDirectId = true)
            methods.getValue("direct").returnProtocolQualifiedType() shouldBe expected
            methods.getValue("spaced").returnProtocolQualifiedType() shouldBe expected
            methods.getValue("nullableDirect").returnProtocolQualifiedType() shouldBe expected
            properties.getValue("propertyDirect").typeProtocolQualifiedType() shouldBe expected
            // Existing nullability values remain unchanged.
            methods.getValue("direct").returnNullability() shouldBe Declaration.ObjCNullability.INVALID
            methods.getValue("nullableDirect").returnNullability() shouldBe
                Declaration.ObjCNullability.NULLABLE
            properties.getValue("propertyDirect").typeNullability() shouldBe
                Declaration.ObjCNullability.INVALID
        }

        "multi-protocol returns expose both names in stable order with isDirectId" {
            val protocol = modelProtocol("main", mainFixture, "KxMetadata")
            val methods = protocol.methods().associateBy { it.selector() }
            // Stable written order; count > 1 stays available for ambiguity rejection.
            methods.getValue("ambiguous").returnProtocolQualifiedType() shouldBe
                Declaration.ObjCProtocolQualifiedType(
                    listOf("KxProvider", "KxOther"), isDirectId = true,
                )
        }

        "typedef and typedef-chain returns capture refs through the single canonical fallback" {
            val protocol = modelProtocol("main", mainFixture, "KxMetadata")
            val methods = protocol.methods().associateBy { it.selector() }
            val expected =
                Declaration.ObjCProtocolQualifiedType(listOf("KxProvider"), isDirectId = true)
            methods.getValue("typedefed").returnProtocolQualifiedType() shouldBe expected
            methods.getValue("typedefChain").returnProtocolQualifiedType() shouldBe expected
        }

        "attributed typedef forms capture refs and keep original-type nullability" {
            val protocol = modelProtocol("attributed", attributedFixture, "KxAttrMetadata")
            val methods = protocol.methods().associateBy { it.selector() }
            val expected =
                Declaration.ObjCProtocolQualifiedType(listOf("KxAttrProvider"), isDirectId = true)
            methods.getValue("attrInsideTypedef").returnProtocolQualifiedType() shouldBe expected
            methods.getValue("attrOutsideTypedef").returnProtocolQualifiedType() shouldBe expected
            // Nullability is still read on the original sugared type, never the canonical layer.
            methods.getValue("attrInsideTypedef").returnNullability() shouldBe
                Declaration.ObjCNullability.NULLABLE
            methods.getValue("attrOutsideTypedef").returnNullability() shouldBe
                Declaration.ObjCNullability.NULLABLE
        }

        "indirect method and property returns expose exactly EMPTY" {
            val protocol = modelProtocol("main", mainFixture, "KxMetadata")
            val methods = protocol.methods().associateBy { it.selector() }
            val properties = protocol.properties().associateBy { it.name() }
            methods.getValue("indirect").returnProtocolQualifiedType() shouldBe
                Declaration.ObjCProtocolQualifiedType.EMPTY
            properties.getValue("propertyIndirect").typeProtocolQualifiedType() shouldBe
                Declaration.ObjCProtocolQualifiedType.EMPTY
        }

        "unproven typedef-of-pointer form exposes exactly EMPTY" {
            val protocol =
                modelProtocol("unprovenTypedef", unprovenTypedefFixture, "KxUnprovenTypedef")
            val methods = protocol.methods().associateBy { it.selector() }
            methods.getValue("typedefIndirect").returnProtocolQualifiedType() shouldBe
                Declaration.ObjCProtocolQualifiedType.EMPTY
        }

        "class and lightweight-generic forms expose exactly EMPTY" {
            val protocol = modelProtocol("generics", genericsFixture, "KxGenerics")
            val methods = protocol.methods().associateBy { it.selector() }
            listOf("plainClass", "genericClass", "genericProtocolArg").forEach { selector ->
                methods.getValue(selector).returnProtocolQualifiedType() shouldBe
                    Declaration.ObjCProtocolQualifiedType.EMPTY
            }
        }

        "protocol/class name collision keeps structured identity at model level" {
            val protocol = modelProtocol("collision", collisionFixture, "KxCollisionUser")
            val methods = protocol.methods().associateBy { it.selector() }
            methods.getValue("protocolForm").returnProtocolQualifiedType() shouldBe
                Declaration.ObjCProtocolQualifiedType(listOf("KxCollision"), isDirectId = true)
            methods.getValue("classForm").returnProtocolQualifiedType() shouldBe
                Declaration.ObjCProtocolQualifiedType.EMPTY
        }

        "parent/child redeclarations expose per-declaration protocol metadata" {
            val parsed = modelParsed("redecl", redeclFixture)
            fun protocol(name: String): Declaration.ObjCProtocol =
                parsed.members().filterIsInstance<Declaration.ObjCProtocol>()
                    .single { it.name() == name }
            val parentMethods = protocol("KxRedeclParent").methods().associateBy { it.selector() }
            val childMethods = protocol("KxRedeclChild").methods().associateBy { it.selector() }
            val otherChildMethods =
                protocol("KxRedeclOtherChild").methods().associateBy { it.selector() }
            val provider =
                Declaration.ObjCProtocolQualifiedType(listOf("KxProvider"), isDirectId = true)
            parentMethods.getValue("item").returnProtocolQualifiedType() shouldBe provider
            childMethods.getValue("item").returnProtocolQualifiedType() shouldBe provider
            parentMethods.getValue("shared").returnProtocolQualifiedType() shouldBe provider
            otherChildMethods.getValue("shared").returnProtocolQualifiedType() shouldBe
                Declaration.ObjCProtocolQualifiedType(
                    listOf("KxProvider", "KxOther"), isDirectId = true,
                )
            // Nullability stays per-declaration and unchanged.
            parentMethods.getValue("item").returnNullability() shouldBe
                Declaration.ObjCNullability.NULLABLE
            childMethods.getValue("item").returnNullability() shouldBe
                Declaration.ObjCNullability.INVALID
        }

        "real Metal controls expose protocol-qualified metadata at model level" - {
            "-[MTLLibrary newFunctionWithName:] -> [MTLFunction] direct, nullability unchanged" {
                val method = metalProtocolModel("MTLLibrary.h", "MTLLibrary")
                    .methods().single { it.selector() == "newFunctionWithName:" }
                method.returnProtocolQualifiedType() shouldBe
                    Declaration.ObjCProtocolQualifiedType(listOf("MTLFunction"), isDirectId = true)
                method.returnNullability() shouldBe Declaration.ObjCNullability.NULLABLE
            }

            "-[MTLDevice newCommandQueue] -> [MTLCommandQueue] direct, nullability unchanged" {
                val method = metalProtocolModel("MTLDevice.h", "MTLDevice")
                    .methods().single { it.selector() == "newCommandQueue" }
                method.returnProtocolQualifiedType() shouldBe
                    Declaration.ObjCProtocolQualifiedType(
                        listOf("MTLCommandQueue"), isDirectId = true,
                    )
                method.returnNullability() shouldBe Declaration.ObjCNullability.NULLABLE
            }

            "MTLLibrary.device property -> [MTLDevice] direct, nullability unchanged" {
                val property = metalProtocolModel("MTLLibrary.h", "MTLLibrary")
                    .properties().single { it.name() == "device" }
                property.typeProtocolQualifiedType() shouldBe
                    Declaration.ObjCProtocolQualifiedType(listOf("MTLDevice"), isDirectId = true)
                property.typeNullability() shouldBe Declaration.ObjCNullability.NON_NULL
            }
        }
    }
})
