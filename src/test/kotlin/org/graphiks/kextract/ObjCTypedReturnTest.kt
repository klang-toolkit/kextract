package org.graphiks.kextract

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.annotation.EnabledIf
import io.kotest.core.annotation.MacCondition
import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.graphiks.kextract.kotlin.KotlinGenerator
import org.graphiks.kextract.kotlin.builders.KotlinToplevelBuilder
import org.graphiks.kextract.kotlin.builders.ObjCMemberKey
import org.graphiks.kextract.kotlin.builders.ObjCReturnSignature
import org.graphiks.kextract.kotlin.builders.ObjCReturnTyper
import org.graphiks.kextract.kotlin.builders.ObjCReturnTypingContext
import org.graphiks.kextract.kotlin.builders.ObjCReturnTypingPlanner
import org.graphiks.kextract.kotlin.builders.ObjCTypeLowerer
import org.graphiks.kextract.kotlin.models.KotlinSourceFile
import org.graphiks.kextract.pipeline.KextractTool
import org.graphiks.kextract.pipeline.NameMangler
import java.nio.file.Files

/**
 * Task 4 direct decision-matrix tests for the shared [ObjCReturnTyper], its immutable
 * [ObjCReturnTypingContext], the identity-based [ObjCMemberKey], override compatibility,
 * and the [ObjCReturnTypingPlanner] hierarchy fallback.
 *
 * All declaration inputs come from real libclang parses (KextractTool.parse); no mocks.
 * Generated-source compile cases and the split-output provisional/final consistency test
 * are explicitly deferred to Task 5 by the user's Task 4/Task 5 scope arbitration.
 */
@EnabledIf(MacCondition::class)
class ObjCTypedReturnTest : FreeSpec({

    // ── Fixtures ──────────────────────────────────────────────────────────────

    val matrixFixture = """
        @protocol KxProvider
        - (long)value;
        @end
        @protocol KxOther
        - (long)other;
        @end
        @interface KxRoot
        @end
        @interface KxWidget : KxRoot
        @end
        @interface NSArray<ElementType> : KxRoot
        @end
        typedef id<KxProvider> KxProviderRef;
        typedef id<KxProvider> *KxProviderRefPtr;
        @protocol KxMatrix
        - (_Nonnull id<KxProvider>)nonnullDirect;
        - (_Nullable id<KxProvider>)nullableDirect;
        - (_Null_unspecified id<KxProvider>)unspecifiedDirect;
        - (id<KxProvider>)invalidDirect;
        - (id<KxProvider, KxOther>)ambiguous;
        - (id<KxProvider> *)indirect;
        - (KxWidget *)classPointer;
        - (NSArray<KxWidget *> *)lightweightGeneric;
        - (NSArray<id<KxProvider>> *)genericProtocolArg;
        - (KxProviderRef)typedefed;
        - (KxProviderRefPtr)typedefIndirect;
        - (_Nonnull id<KxProvider>)provideTo:(id<KxProvider>)target;
        - (void)takeProvider:(id<KxProvider>)provider;
        @property (readonly) _Nonnull id<KxProvider> nonnullProp;
        @property (readonly) _Nullable id<KxProvider> nullableProp;
        @property (readwrite) _Nonnull id<KxProvider> readwriteProp;
        @end
    """.trimIndent()

    val attributedFixture = """
        @protocol KxAttrProvider;
        typedef id<KxAttrProvider> KxPlainRef;
        typedef _Nullable id<KxAttrProvider> KxNullableRef;

        @protocol KxAttrProvider
        - (long)value;
        @end
        @protocol KxAttrMatrix
        - (KxNullableRef)attrInsideTypedef;
        - (_Nullable KxPlainRef)attrOutsideTypedef;
        @end
    """.trimIndent()

    val classChainFixture = """
        @protocol KxProvider
        - (long)value;
        @end
        @interface KxChainRoot
        @end
        @interface KxBase : KxChainRoot
        - (_Nullable id<KxProvider>)item;
        @end
        @interface KxMid : KxBase
        - (_Nonnull id<KxProvider>)item;
        @end
        @interface KxLeaf : KxMid
        - (_Nullable id<KxProvider>)item;
        @end
    """.trimIndent()

    val narrowingFixture = """
        @protocol KxProvider
        - (long)value;
        @end
        @interface KxNarrowRoot
        @end
        @interface KxNarrowBase : KxNarrowRoot
        - (_Nullable id<KxProvider>)item;
        @end
        @interface KxNarrowChild : KxNarrowBase
        - (_Nonnull id<KxProvider>)item;
        @end
    """.trimIndent()

    val protocolChainFixture = """
        @protocol KxProvider
        - (long)value;
        @end
        @protocol KxPBase
        - (_Nullable id<KxProvider>)item;
        @end
        @protocol KxPMid <KxPBase>
        - (_Nonnull id<KxProvider>)item;
        @end
        @protocol KxPLeaf <KxPMid>
        - (_Nullable id<KxProvider>)item;
        @end
    """.trimIndent()

    val typedRawMismatchFixture = """
        @protocol KxProvider
        - (long)value;
        @end
        @interface KxMismatchRoot
        @end
        @interface KxMismatchBase : KxMismatchRoot
        - (id<KxProvider>)item;
        @end
        @interface KxMismatchChild : KxMismatchBase
        - (id)item;
        @end
    """.trimIndent()

    val equalReturnsFixture = """
        @protocol KxProvider
        - (long)value;
        @end
        @interface KxEqualRoot
        @end
        @interface KxEqualBase : KxEqualRoot
        - (_Nonnull id<KxProvider>)item;
        @end
        @interface KxEqualChild : KxEqualBase
        - (_Nonnull id<KxProvider>)item;
        @end
    """.trimIndent()

    val differentParamsFixture = """
        @protocol KxProvider
        - (long)value;
        @end
        @interface KxParamRoot
        @end
        @interface KxParamBase : KxParamRoot
        - (_Nonnull id<KxProvider>)item:(int)value;
        @end
        @interface KxParamChild : KxParamBase
        - (_Nullable id<KxProvider>)item:(long)value;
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
        - (id<KxCollision>)form;
        @end
    """.trimIndent()

    val toplevelFixture = """
        @protocol KxProvider
        - (long)value;
        @end
        @protocol KxConsumer
        - (_Nonnull id<KxProvider>)provider;
        @end
    """.trimIndent()

    // ── Task 5 fixtures: emission wiring, replay, and co-parent diamonds ──────

    /** Co-parent diamond: incompatible typed/raw returns, common child does not redeclare. */
    val coParentDiamondFixture = """
        @protocol KxProvider
        - (long)value;
        @end
        @protocol KxDiamondLeft
        - (_Nonnull id<KxProvider>)item;
        @end
        @protocol KxDiamondRight
        - (id)item;
        @end
        @protocol KxDiamondChild <KxDiamondLeft, KxDiamondRight>
        @end
    """.trimIndent()

    /** Co-parent diamond with equal compatible declarations: must remain typed. */
    val coParentEqualFixture = """
        @protocol KxProvider
        - (long)value;
        @end
        @protocol KxEqualLeft
        - (_Nonnull id<KxProvider>)item;
        @end
        @protocol KxEqualRight
        - (_Nonnull id<KxProvider>)item;
        @end
        @protocol KxEqualChild <KxEqualLeft, KxEqualRight>
        @end
    """.trimIndent()

    /** Sibling nullability conflict: conservative whole-group raw fallback. */
    val coParentSiblingNullabilityFixture = """
        @protocol KxProvider
        - (long)value;
        @end
        @protocol KxSiblingNullable
        - (_Nullable id<KxProvider>)item;
        @end
        @protocol KxSiblingNonnull
        - (_Nonnull id<KxProvider>)item;
        @end
        @protocol KxSiblingChild <KxSiblingNullable, KxSiblingNonnull>
        @end
    """.trimIndent()

    /** Linear protocol chain with legal narrowing: not a co-parent conflict. */
    val coParentLinearNarrowingFixture = """
        @protocol KxProvider
        - (long)value;
        @end
        @protocol KxLinearBase
        - (_Nullable id<KxProvider>)item;
        @end
        @protocol KxLinearMid <KxLinearBase>
        - (_Nonnull id<KxProvider>)item;
        @end
        @protocol KxLinearLeaf <KxLinearMid>
        @end
    """.trimIndent()

    /** Implicit property accessors on a protocol and a class. */
    val implicitAccessorFixture = """
        @protocol KxProvider
        - (long)value;
        @end
        @protocol KxAccessorProtocol
        @property (readonly) _Nonnull id<KxProvider> provider;
        @end
        @interface KxAccessorHost
        @property (readonly) _Nullable id<KxProvider> provider;
        @end
    """.trimIndent()

    /** Class + protocol legal narrowing for generated-source signature assertions. */
    val typedGenerationFixture = """
        @protocol KxProvider
        - (long)value;
        @end
        @interface KxGenBase
        - (_Nullable id<KxProvider>)item;
        @end
        @interface KxGenChild : KxGenBase
        - (_Nonnull id<KxProvider>)item;
        @end
        @protocol KxGenProtoBase
        - (_Nullable id<KxProvider>)protoItem;
        @end
        @protocol KxGenProtoChild <KxGenProtoBase>
        - (_Nonnull id<KxProvider>)protoItem;
        @end
    """.trimIndent()

    /** Class invalid widening: the whole connected group must be forced raw. */
    val wideningGenerationFixture = """
        @protocol KxProvider
        - (long)value;
        @end
        @interface KxGenWBase
        - (_Nonnull id<KxProvider>)item;
        @end
        @interface KxGenWChild : KxGenWBase
        - (_Nullable id<KxProvider>)item;
        @end
        @protocol KxGenPWBase
        - (_Nonnull id<KxProvider>)protoItem;
        @end
        @protocol KxGenPWChild <KxGenPWBase>
        - (_Nullable id<KxProvider>)protoItem;
        @end
        @protocol KxGenControl
        - (_Nonnull id<KxProvider>)controlItem;
        @end
    """.trimIndent()

    /** UNSPECIFIED/INVALID/NON_NULL returns for the KDoc marker assertions. */
    val markerGenerationFixture = """
        @protocol KxProvider
        - (long)value;
        @end
        @interface KxMarkerHost
        - (_Null_unspecified id<KxProvider>)unspecifiedItem;
        - (id<KxProvider>)invalidItem;
        - (_Nonnull id<KxProvider>)nonnullItem;
        @end
    """.trimIndent()

    /** NSString convenience regression under the typed-return flag. */
    val nsStringTypedFixture = """
        @interface NSObject
        @end
        @interface NSString : NSObject
        @end
        @protocol KxProvider
        - (long)value;
        @end
        @interface KxNSStringTypedHost
        - (NSString *)greeting;
        - (_Nonnull id<KxProvider>)provider;
        @end
    """.trimIndent()

    /** Split-output final-context consistency fixture. */
    val splitGenerationFixture = """
        @protocol KxProvider
        - (long)value;
        @end
        @interface KxSplitBase
        - (_Nullable id<KxProvider>)item;
        @end
        @interface KxSplitChild : KxSplitBase
        - (_Nonnull id<KxProvider>)item;
        @end
        @interface KxSplitWBase
        - (_Nonnull id<KxProvider>)widened;
        @end
        @interface KxSplitWChild : KxSplitWBase
        - (_Nullable id<KxProvider>)widened;
        @end
        @protocol KxSplitProto
        - (_Nonnull id<KxProvider>)protoItem;
        @end
    """.trimIndent()

    /** Requirement + category returns (instance/class, method/property) for Task 6 wiring. */
    val requirementCategoryFixture = """
        @protocol KxProvider
        - (long)value;
        @end
        @protocol KxReqProto
        - (_Nonnull id<KxProvider>)requiredProvider;
        - (_Nullable id<KxProvider>)nullableProvider;
        - (_Null_unspecified id<KxProvider>)requiredUnspecified;
        - (id<KxProvider>)requiredInvalid;
        + (_Nonnull id<KxProvider>)requiredClassProvider;
        @property (readonly) _Nonnull id<KxProvider> requiredProperty;
        @property (readwrite) _Nullable id<KxProvider> readwriteProperty;
        @property (readonly, class) _Nonnull id<KxProvider> requiredClassProperty;
        @end
        @interface KxReqHost <KxReqProto>
        @end
        @interface KxCatHost
        @end
        @interface KxCatHost (KxTypedCategory)
        - (_Nonnull id<KxProvider>)categoryProvider;
        - (_Null_unspecified id<KxProvider>)categoryUnspecified;
        - (id<KxProvider>)categoryInvalid;
        + (_Nonnull id<KxProvider>)categoryClassProvider;
        @property (readonly) _Nullable id<KxProvider> categoryProperty;
        @property (readwrite) _Nonnull id<KxProvider> categoryReadwrite;
        @property (readonly, class) _Nullable id<KxProvider> categoryClassProperty;
        @end
    """.trimIndent()

    /** Readwrite class properties: typed class getter with a raw class setter (Task 7 N-2). */
    val classPropertyFixture = """
        @protocol KxProvider
        - (long)value;
        @end
        @protocol KxClassPropProto
        @property (readwrite, class) _Nonnull id<KxProvider> sharedProvider;
        @end
        @interface KxClassPropHost <KxClassPropProto>
        @end
        @interface KxClassPropCatHost
        @end
        @interface KxClassPropCatHost (KxClassPropCategory)
        @property (readwrite, class) _Nullable id<KxProvider> categorySharedProvider;
        @end
    """.trimIndent()

    // ── Parse helpers (real libclang, cached per fixture) ─────────────────────

    val modelCache = mutableMapOf<String, Declaration.Scoped>()

    fun parseModel(fixture: String): Declaration.Scoped {
        val tmp = Files.createTempFile("kextract_typed_return_", ".h")
        return try {
            tmp.toFile().writeText(fixture)
            KextractTool.parse(listOf(tmp.toString()), "-x", "objective-c")
        } finally {
            Files.deleteIfExists(tmp)
        }
    }

    fun model(key: String, fixture: String): Declaration.Scoped =
        modelCache.getOrPut(key) { parseModel(fixture) }

    fun protocol(parsed: Declaration.Scoped, name: String): Declaration.ObjCProtocol =
        parsed.members().filterIsInstance<Declaration.ObjCProtocol>().single { it.name() == name }

    fun objcClass(parsed: Declaration.Scoped, name: String): Declaration.ObjCClass =
        parsed.members().filterIsInstance<Declaration.ObjCClass>().single { it.name() == name }

    fun methodOf(container: List<Declaration.ObjCMethod>, selector: String): Declaration.ObjCMethod =
        container.single { it.selector() == selector }

    fun propertyOf(container: List<Declaration.ObjCProperty>, name: String): Declaration.ObjCProperty =
        container.single { it.name() == name }

    // ── Typer/context helpers ─────────────────────────────────────────────────

    fun newToplevel(
        receivers: Set<String> = emptySet(),
        typed: Set<String> = emptySet(),
    ): KotlinToplevelBuilder = KotlinToplevelBuilder(
        targetPackage = "test",
        className = "TypedReturns_h",
        headerName = "TypedReturns.h",
        objcProtocolReceivers = receivers,
        objcTypedReturnProtocols = typed,
    )

    /**
     * Builds the immutable context exactly the way the TOPLEVEL prescan does:
     * emitted = catalogue keys minus generated class names; receivers = emitted intersect
     * receiver options; active = receivers intersect typed options. Receiver and typed
     * protocol sets are supplied independently, per the brief.
     */
    fun contextFor(
        catalogueProtocols: Set<String>,
        generatedClassNames: Set<String> = emptySet(),
        receiverProtocols: Set<String> = emptySet(),
        typedProtocols: Set<String> = emptySet(),
        forcedRawMembers: Set<ObjCMemberKey> = emptySet(),
    ): ObjCReturnTypingContext {
        val emitted = catalogueProtocols - generatedClassNames
        val receivers = emitted intersect receiverProtocols
        val active = receivers intersect typedProtocols
        return ObjCReturnTypingContext(
            emittedProtocolNames = emitted,
            receiverProtocolNames = receivers,
            requestedTypedProtocolNames = typedProtocols,
            activeTypedProtocolNames = active,
            forcedRawMembers = forcedRawMembers,
            initialized = true,
        )
    }

    /** The common fully-active context for KxProvider. */
    fun activeProviderContext(
        forcedRawMembers: Set<ObjCMemberKey> = emptySet(),
    ): ObjCReturnTypingContext = contextFor(
        catalogueProtocols = setOf("KxProvider"),
        receiverProtocols = setOf("KxProvider"),
        typedProtocols = setOf("KxProvider"),
        forcedRawMembers = forcedRawMembers,
    )

    /**
     * Mirrors the real TOPLEVEL prescan for a parsed fixture: emitted = every catalogued
     * protocol minus generated class names; receivers/active intersect the supplied options.
     * Task 5 planner tests need the full emitted set because the co-parent walk is driven by
     * actually emitted descendants.
     */
    fun prescanContextFor(
        parsed: Declaration.Scoped,
        receiverProtocols: Set<String> = setOf("KxProvider"),
        typedProtocols: Set<String> = setOf("KxProvider"),
        generatedClassNames: Set<String> = emptySet(),
        forcedRawMembers: Set<ObjCMemberKey> = emptySet(),
    ): ObjCReturnTypingContext {
        val catalogueProtocols = parsed.members()
            .filterIsInstance<Declaration.ObjCProtocol>()
            .map { it.name() }
            .toSet()
        return contextFor(
            catalogueProtocols = catalogueProtocols,
            generatedClassNames = generatedClassNames,
            receiverProtocols = receiverProtocols,
            typedProtocols = typedProtocols,
            forcedRawMembers = forcedRawMembers,
        )
    }

    fun typerFor(
        context: ObjCReturnTypingContext,
        toplevel: KotlinToplevelBuilder = newToplevel(),
    ): ObjCReturnTyper = ObjCReturnTyper(ObjCTypeLowerer(toplevel), context)

    fun String.occurrenceCount(substring: String): Int = split(substring).size - 1

    /**
     * Full-source assertions whose failure messages stay small. Embedding the entire generated
     * file in an assertion message allocates enough to disturb the following parse's libclang
     * PCH save in the same test worker (observed as a one-shot TranslationUnitSaveException
     * immediately after the first large-message failure), so these assert via contains() with a
     * descriptive clue. Semantics are identical to shouldContain/shouldNotContain on [src].
     */
    fun expectContains(src: String, needle: String, clue: String) {
        withClue("$clue — expected to find: $needle") { src.contains(needle) shouldBe true }
    }

    fun expectAbsent(src: String, needle: String, clue: String) {
        withClue("$clue — expected NOT to find: $needle") { src.contains(needle) shouldBe false }
    }

    // ── Generation helpers (public pipeline, for no-op pins) ──────────────────

    fun generateAll(
        objcSource: String,
        receivers: Set<String> = emptySet(),
        typed: Set<String> = emptySet(),
        splitOutput: Boolean = false,
    ): List<KotlinSourceFile> {
        // Fixed header name so the generated file map keys are stable across calls.
        val dir = Files.createTempDirectory("kextract_typed_return_gen_")
        return try {
            val header = dir.resolve("TypedReturns.h")
            header.toFile().writeText(objcSource)
            val parsed = KextractTool.parse(listOf(header.toString()), "-x", "objective-c")
            val mangled = NameMangler("TypedReturns.h").scan(parsed)
            KotlinGenerator().generate(
                mangled,
                "TypedReturns.h",
                "test",
                splitOutput = splitOutput,
                objcProtocolReceivers = receivers,
                objcTypedReturnProtocols = typed,
            )
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    fun fileMap(files: List<KotlinSourceFile>): Map<String, String> =
        files.associate { it.getPath().toString() to it.contents }

    // ── Toplevel-driven helpers (prescan wiring) ──────────────────────────────

    data class DrivenToplevel(val toplevel: KotlinToplevelBuilder, val parsed: Declaration.Scoped)

    fun driveToplevel(
        fixture: String,
        receivers: Set<String>,
        typed: Set<String>,
    ): DrivenToplevel {
        val tmp = Files.createTempFile("kextract_typed_return_top_", ".h")
        try {
            tmp.toFile().writeText(fixture)
            val headerName = tmp.fileName.toString()
            val parsed = KextractTool.parse(listOf(tmp.toString()), "-x", "objective-c")
            val mangled = NameMangler(headerName).scan(parsed)
            val toplevel = newToplevel(receivers, typed)
            mangled.accept(toplevel)
            return DrivenToplevel(toplevel, mangled)
        } finally {
            Files.deleteIfExists(tmp)
        }
    }

    fun catalogues(
        parsed: Declaration.Scoped,
    ): Triple<Map<String, String?>, Map<String, Declaration.ObjCClass>, Map<String, Declaration.ObjCProtocol>> {
        val classes = parsed.members().filterIsInstance<Declaration.ObjCClass>().associateBy { it.name() }
        val protocols = parsed.members().filterIsInstance<Declaration.ObjCProtocol>().associateBy { it.name() }
        val hierarchy = classes.mapValues { (_, cls) -> cls.superClass() }
        return Triple(hierarchy, classes, protocols)
    }

    // ── Decision matrix ───────────────────────────────────────────────────────

    "decision matrix" - {
        val parsed = model("matrix", matrixFixture)
        val matrix = protocol(parsed, "KxMatrix")
        val methods = matrix.methods()
        val baseLowerer = ObjCTypeLowerer(newToplevel())

        "selected direct id<P>, receiver emitted, NON_NULL lowers to P" {
            val typer = typerFor(activeProviderContext())
            val method = methodOf(methods, "nonnullDirect")
            method.returnNullability() shouldBe Declaration.ObjCNullability.NON_NULL
            val lowering = typer.lowerMethod(method)
            lowering.kotlinType shouldBe "KxProvider"
            typer.signature(method) shouldBe ObjCReturnSignature(
                "KxProvider", "KxProvider", Declaration.ObjCNullability.NON_NULL,
            )
        }

        "selected direct id<P> with NULLABLE lowers to P?" {
            val typer = typerFor(activeProviderContext())
            val method = methodOf(methods, "nullableDirect")
            method.returnNullability() shouldBe Declaration.ObjCNullability.NULLABLE
            typer.lowerMethod(method).kotlinType shouldBe "KxProvider?"
            typer.signature(method) shouldBe ObjCReturnSignature(
                "KxProvider?", "KxProvider", Declaration.ObjCNullability.NULLABLE,
            )
        }

        "selected direct id<P> with UNSPECIFIED lowers to P? and keeps nullability for the KDoc marker" {
            val typer = typerFor(activeProviderContext())
            val method = methodOf(methods, "unspecifiedDirect")
            method.returnNullability() shouldBe Declaration.ObjCNullability.UNSPECIFIED
            typer.lowerMethod(method).kotlinType shouldBe "KxProvider?"
            // The signature carries UNSPECIFIED so later emission can add the
            // unspecified-nullability KDoc marker (emission itself is Task 5/6 scope).
            typer.signature(method) shouldBe ObjCReturnSignature(
                "KxProvider?", "KxProvider", Declaration.ObjCNullability.UNSPECIFIED,
            )
        }

        "selected direct id<P> with INVALID lowers to P? and keeps nullability for the KDoc marker" {
            val typer = typerFor(activeProviderContext())
            val method = methodOf(methods, "invalidDirect")
            method.returnNullability() shouldBe Declaration.ObjCNullability.INVALID
            typer.lowerMethod(method).kotlinType shouldBe "KxProvider?"
            typer.signature(method) shouldBe ObjCReturnSignature(
                "KxProvider?", "KxProvider", Declaration.ObjCNullability.INVALID,
            )
        }

        "typed flag without receiver flag stays raw MemorySegment" {
            val context = contextFor(
                catalogueProtocols = setOf("KxProvider"),
                typedProtocols = setOf("KxProvider"),
            )
            val typer = typerFor(context)
            val method = methodOf(methods, "nonnullDirect")
            typer.lowerMethod(method).kotlinType shouldBe "MemorySegment"
            typer.signature(method) shouldBe ObjCReturnSignature("MemorySegment", null, null)
        }

        "receiver flag without typed flag stays raw MemorySegment" {
            val context = contextFor(
                catalogueProtocols = setOf("KxProvider"),
                receiverProtocols = setOf("KxProvider"),
            )
            val typer = typerFor(context)
            val method = methodOf(methods, "nonnullDirect")
            typer.lowerMethod(method).kotlinType shouldBe "MemorySegment"
            typer.signature(method).typedProtocol shouldBe null
        }

        "protocol not emitted (Skip/filtered) stays raw MemorySegment" {
            // The protocol is requested and received but absent from the emitted catalogue.
            val context = contextFor(
                catalogueProtocols = emptySet(),
                receiverProtocols = setOf("KxProvider"),
                typedProtocols = setOf("KxProvider"),
            )
            context.emittedProtocolNames shouldBe emptySet()
            context.activeTypedProtocolNames shouldBe emptySet()
            val typer = typerFor(context)
            typer.lowerMethod(methodOf(methods, "nonnullDirect")).kotlinType shouldBe "MemorySegment"
        }

        "protocol name colliding with a generated class stays raw MemorySegment" {
            val context = contextFor(
                catalogueProtocols = setOf("KxCollision"),
                generatedClassNames = setOf("KxCollision"),
                receiverProtocols = setOf("KxCollision"),
                typedProtocols = setOf("KxCollision"),
            )
            context.emittedProtocolNames shouldBe emptySet()
            val typer = typerFor(context)
            val collisionParsed = model("collision", collisionFixture)
            val form = methodOf(protocol(collisionParsed, "KxCollisionUser").methods(), "form")
            typer.lowerMethod(form).kotlinType shouldBe "MemorySegment"
            typer.signature(form).typedProtocol shouldBe null
        }

        "multi-protocol id<P1,P2> stays raw MemorySegment" {
            val typer = typerFor(activeProviderContext())
            val method = methodOf(methods, "ambiguous")
            method.returnProtocolQualifiedType().protocolNames shouldBe listOf("KxProvider", "KxOther")
            typer.lowerMethod(method).kotlinType shouldBe "MemorySegment"
            typer.signature(method).typedProtocol shouldBe null
        }

        "indirect id<P> * stays raw MemorySegment" {
            val typer = typerFor(activeProviderContext())
            val method = methodOf(methods, "indirect")
            method.returnProtocolQualifiedType() shouldBe Declaration.ObjCProtocolQualifiedType.EMPTY
            typer.lowerMethod(method).kotlinType shouldBe "MemorySegment"
        }

        "class pointer stays raw MemorySegment" {
            val typer = typerFor(activeProviderContext())
            val method = methodOf(methods, "classPointer")
            method.returnProtocolQualifiedType() shouldBe Declaration.ObjCProtocolQualifiedType.EMPTY
            typer.lowerMethod(method).kotlinType shouldBe "MemorySegment"
        }

        "lightweight generic stays raw MemorySegment" {
            val typer = typerFor(activeProviderContext())
            val method = methodOf(methods, "lightweightGeneric")
            method.returnProtocolQualifiedType() shouldBe Declaration.ObjCProtocolQualifiedType.EMPTY
            typer.lowerMethod(method).kotlinType shouldBe "MemorySegment"
        }

        "lightweight generic with protocol argument stays raw MemorySegment" {
            val typer = typerFor(activeProviderContext())
            val method = methodOf(methods, "genericProtocolArg")
            method.returnProtocolQualifiedType() shouldBe Declaration.ObjCProtocolQualifiedType.EMPTY
            typer.lowerMethod(method).kotlinType shouldBe "MemorySegment"
        }

        "typedef form follows Task 2 structured metadata (typed when active)" {
            val typer = typerFor(activeProviderContext())
            val method = methodOf(methods, "typedefed")
            method.returnProtocolQualifiedType() shouldBe
                Declaration.ObjCProtocolQualifiedType(listOf("KxProvider"), isDirectId = true)
            typer.lowerMethod(method).kotlinType shouldBe "KxProvider?"
        }

        "unproven typedef-of-pointer form stays raw MemorySegment" {
            val typer = typerFor(activeProviderContext())
            val method = methodOf(methods, "typedefIndirect")
            method.returnProtocolQualifiedType() shouldBe Declaration.ObjCProtocolQualifiedType.EMPTY
            typer.lowerMethod(method).kotlinType shouldBe "MemorySegment"
        }

        "attributed typedef forms follow Task 2 structured metadata" {
            val attributedParsed = model("attributed", attributedFixture)
            val attrMatrix = protocol(attributedParsed, "KxAttrMatrix")
            val context = contextFor(
                catalogueProtocols = setOf("KxAttrProvider"),
                receiverProtocols = setOf("KxAttrProvider"),
                typedProtocols = setOf("KxAttrProvider"),
            )
            val typer = typerFor(context)
            val inside = methodOf(attrMatrix.methods(), "attrInsideTypedef")
            val outside = methodOf(attrMatrix.methods(), "attrOutsideTypedef")
            inside.returnProtocolQualifiedType() shouldBe
                Declaration.ObjCProtocolQualifiedType(listOf("KxAttrProvider"), isDirectId = true)
            outside.returnProtocolQualifiedType() shouldBe
                Declaration.ObjCProtocolQualifiedType(listOf("KxAttrProvider"), isDirectId = true)
            inside.returnNullability() shouldBe Declaration.ObjCNullability.NULLABLE
            outside.returnNullability() shouldBe Declaration.ObjCNullability.NULLABLE
            typer.lowerMethod(inside).kotlinType shouldBe "KxAttrProvider?"
            typer.lowerMethod(outside).kotlinType shouldBe "KxAttrProvider?"
        }

        "method parameter id<P> lowers raw and the typed descriptor retains argument lowering" {
            val toplevel = newToplevel()
            val typer = typerFor(activeProviderContext(), toplevel)
            val baseLowerer = ObjCTypeLowerer(toplevel)
            val method = methodOf(methods, "provideTo:")
            val parameter = method.parameters().single()
            // Parameters keep the existing raw lowering.
            baseLowerer.lower(parameter.type()).kotlinType shouldBe "MemorySegment"
            // The return is typed while the descriptor keeps the base carrier views.
            val typed = typer.lowerMethod(method)
            val base = baseLowerer.lower(method.returnType())
            typed.kotlinType shouldBe "KxProvider"
            typed.layout shouldBe base.layout
            typed.isVoid shouldBe base.isVoid
            typed.returnsStructByValue shouldBe base.returnsStructByValue
            typed.lowerArgument("target") shouldBe base.lowerArgument("target")
            // A void return with an id<P> parameter is untouched.
            val voidMethod = methodOf(methods, "takeProvider:")
            typer.lowerMethod(voidMethod).kotlinType shouldBe "Unit"
            baseLowerer.lower(voidMethod.parameters().single().type()).kotlinType shouldBe "MemorySegment"
        }

        "property getter follows the return rule while the setter path stays raw" {
            val toplevel = newToplevel()
            val typer = typerFor(activeProviderContext(), toplevel)
            val baseLowerer = ObjCTypeLowerer(toplevel)
            val nonnullProp = propertyOf(matrix.properties(), "nonnullProp")
            nonnullProp.typeNullability() shouldBe Declaration.ObjCNullability.NON_NULL
            val getter = typer.lowerProperty(nonnullProp)
            getter.kotlinType shouldBe "KxProvider"
            typer.signature(nonnullProp) shouldBe ObjCReturnSignature(
                "KxProvider", "KxProvider", Declaration.ObjCNullability.NON_NULL,
            )
            val nullableProp = propertyOf(matrix.properties(), "nullableProp")
            typer.lowerProperty(nullableProp).kotlinType shouldBe "KxProvider?"
            // The setter path uses the raw property-type lowering (Task 5/6 emission
            // routes setters through base typeLowerer.lower(property.type())).
            val readwriteProp = propertyOf(matrix.properties(), "readwriteProp")
            readwriteProp.setterSelector() shouldBe "setReadwriteProp:"
            baseLowerer.lower(readwriteProp.type()).kotlinType shouldBe "MemorySegment"
            // The typed getter descriptor never changes argument lowering, so even a
            // reused descriptor could not type a setter parameter.
            val typedGetter = typer.lowerProperty(readwriteProp)
            val baseGetter = baseLowerer.lower(readwriteProp.type())
            typedGetter.kotlinType shouldBe "KxProvider"
            typedGetter.lowerArgument("value") shouldBe baseGetter.lowerArgument("value")
        }

        "forced-raw identity key wins over an otherwise typable return" {
            val nonnullDirect = methodOf(methods, "nonnullDirect")
            val forcedKey = ObjCMemberKey(
                nonnullDirect, nonnullDirect.selector(), emptyList(), nonnullDirect.isClassMethod(),
            )
            val typer = typerFor(activeProviderContext(forcedRawMembers = setOf(forcedKey)))
            typer.lowerMethod(nonnullDirect).kotlinType shouldBe "MemorySegment"
            typer.signature(nonnullDirect) shouldBe ObjCReturnSignature("MemorySegment", null, null)
            // Identity is per declaration: a different method is unaffected.
            typer.lowerMethod(methodOf(methods, "nullableDirect")).kotlinType shouldBe "KxProvider?"
        }

        "signature derives from the same decision as the lowering" {
            val typer = typerFor(activeProviderContext())
            val selectors = listOf(
                "nonnullDirect", "nullableDirect", "unspecifiedDirect", "invalidDirect",
                "ambiguous", "indirect", "classPointer", "typedefed", "typedefIndirect",
            )
            selectors.forEach { selector ->
                val method = methodOf(methods, selector)
                typer.signature(method).kotlinType shouldBe typer.lowerMethod(method).kotlinType
            }
            matrix.properties().forEach { prop ->
                typer.signature(prop).kotlinType shouldBe typer.lowerProperty(prop).kotlinType
            }
            // Raw decisions carry no typed protocol; typed decisions carry the protocol.
            typer.signature(methodOf(methods, "ambiguous")).typedProtocol shouldBe null
            typer.signature(methodOf(methods, "nonnullDirect")).typedProtocol shouldBe "KxProvider"
        }
    }

    // ── Typed reconstruction composition ──────────────────────────────────────

    "typed reconstruction" - {
        val parsed = model("matrix", matrixFixture)
        val methods = protocol(parsed, "KxMatrix").methods()

        "NON_NULL wraps the base reconstruction exactly once with a contract throw" {
            val typer = typerFor(activeProviderContext())
            val lowering = typer.lowerMethod(methodOf(methods, "nonnullDirect"))
            val expression = lowering.invocation("ptr", "sel", "")
            // The native message is evaluated exactly once.
            expression.occurrenceCount("msgSend") shouldBe 1
            // The base descriptor's reconstruction is composed exactly once.
            expression.occurrenceCount("as MemorySegment") shouldBe 1
            expression shouldContain ".let { value -> if (value == MemorySegment.NULL) "
            expression shouldContain
                "throw IllegalStateException(\"Objective-C return nonnullDirect violated nonnull contract for KxProvider\")"
            expression shouldContain "else value.asKxProvider()"
            // Borrowed/non-retaining: no hidden ownership calls.
            expression shouldNotContain "retain"
            expression shouldNotContain "release"
            expression shouldNotContain "autorelease"
        }

        "NULLABLE wraps with a null branch and no throw" {
            val typer = typerFor(activeProviderContext())
            val expression = typer.lowerMethod(methodOf(methods, "nullableDirect")).invocation("ptr", "sel", "")
            expression.occurrenceCount("msgSend") shouldBe 1
            expression shouldContain "if (value == MemorySegment.NULL) null else value.asKxProvider()"
            expression shouldNotContain "throw"
        }

        "UNSPECIFIED and INVALID use the nullable shape" {
            val typer = typerFor(activeProviderContext())
            listOf("unspecifiedDirect", "invalidDirect").forEach { selector ->
                val expression = typer.lowerMethod(methodOf(methods, selector)).invocation("ptr", "sel", "")
                expression.occurrenceCount("msgSend") shouldBe 1
                expression shouldContain "if (value == MemorySegment.NULL) null else value.asKxProvider()"
                expression shouldNotContain "throw"
            }
        }

        "raw fallbacks keep the base invocation byte-identical" {
            val toplevel = newToplevel()
            val typer = typerFor(activeProviderContext(), toplevel)
            val baseLowerer = ObjCTypeLowerer(toplevel)
            listOf("ambiguous", "indirect", "classPointer", "lightweightGeneric", "typedefIndirect")
                .forEach { selector ->
                    val method = methodOf(methods, selector)
                    typer.lowerMethod(method).invocation("ptr", "sel", "") shouldBe
                        baseLowerer.lower(method.returnType()).invocation("ptr", "sel", "")
                }
        }

        "typed descriptor retains layout, carrier, and argument views" {
            val toplevel = newToplevel()
            val typer = typerFor(activeProviderContext(), toplevel)
            val baseLowerer = ObjCTypeLowerer(toplevel)
            val method = methodOf(methods, "nonnullDirect")
            val typed = typer.lowerMethod(method)
            val base = baseLowerer.lower(method.returnType())
            typed.layout shouldBe base.layout
            typed.isVoid shouldBe base.isVoid
            typed.returnsStructByValue shouldBe base.returnsStructByValue
            typed.lowerArgument("x") shouldBe base.lowerArgument("x")
            typed.kotlinType shouldBe "KxProvider"
            base.kotlinType shouldBe "MemorySegment"
        }
    }

    // ── Member key identity ───────────────────────────────────────────────────

    "member key identity" - {
        val parsed = model("matrix", matrixFixture)
        val methods = protocol(parsed, "KxMatrix").methods()
        val method = methodOf(methods, "nonnullDirect")

        "same declaration instance with same selector, parameters, and kind is equal" {
            val first = ObjCMemberKey(method, method.selector(), emptyList(), method.isClassMethod())
            val second = ObjCMemberKey(method, method.selector(), emptyList(), method.isClassMethod())
            (first == second) shouldBe true
            first.hashCode() shouldBe second.hashCode()
        }

        "distinct declaration instances with the same name are not equal (=== identity)" {
            // A fresh parse yields a different declaration instance with the same name.
            val freshParsed = parseModel(matrixFixture)
            val freshMethod = methodOf(protocol(freshParsed, "KxMatrix").methods(), "nonnullDirect")
            // The base Declaration equality is name-based, so the declarations compare equal...
            (method == freshMethod) shouldBe true
            (method === freshMethod) shouldBe false
            // ...but the member keys must not.
            val first = ObjCMemberKey(method, method.selector(), emptyList(), method.isClassMethod())
            val second = ObjCMemberKey(freshMethod, freshMethod.selector(), emptyList(), freshMethod.isClassMethod())
            (first == second) shouldBe false
        }

        "selector, parameter types, and class-member kind all participate" {
            val base = ObjCMemberKey(method, method.selector(), emptyList(), method.isClassMethod())
            (base == ObjCMemberKey(method, "otherSelector", emptyList(), method.isClassMethod())) shouldBe false
            (base == ObjCMemberKey(method, method.selector(), listOf("Long"), method.isClassMethod())) shouldBe false
            (base == ObjCMemberKey(method, method.selector(), emptyList(), !method.isClassMethod())) shouldBe false
        }
    }

    // ── Override compatibility ────────────────────────────────────────────────

    "override compatibility" - {
        val typer = typerFor(activeProviderContext())

        fun sig(
            kotlinType: String,
            protocol: String?,
            nullability: Declaration.ObjCNullability?,
        ) = ObjCReturnSignature(kotlinType, protocol, nullability)

        "two raw signatures are compatible when their raw Kotlin types agree" {
            typer.isOverrideCompatible(
                sig("MemorySegment", null, null), sig("MemorySegment", null, null),
            ) shouldBe true
            typer.isOverrideCompatible(
                sig("MemorySegment", null, null), sig("Int", null, null),
            ) shouldBe false
        }

        "same-protocol typed signatures accept equal returns and legal narrowing" {
            typer.isOverrideCompatible(
                sig("KxProvider", "KxProvider", Declaration.ObjCNullability.NON_NULL),
                sig("KxProvider", "KxProvider", Declaration.ObjCNullability.NON_NULL),
            ) shouldBe true
            // Child NON_NULL over parent NULLABLE/UNSPECIFIED/INVALID is legal narrowing.
            listOf(
                Declaration.ObjCNullability.NULLABLE,
                Declaration.ObjCNullability.UNSPECIFIED,
                Declaration.ObjCNullability.INVALID,
            ).forEach { parentNullability ->
                typer.isOverrideCompatible(
                    sig("KxProvider?", "KxProvider", parentNullability),
                    sig("KxProvider", "KxProvider", Declaration.ObjCNullability.NON_NULL),
                ) shouldBe true
            }
            // Equal effective nullable returns are compatible.
            typer.isOverrideCompatible(
                sig("KxProvider?", "KxProvider", Declaration.ObjCNullability.NULLABLE),
                sig("KxProvider?", "KxProvider", Declaration.ObjCNullability.UNSPECIFIED),
            ) shouldBe true
        }

        "child nullable over parent NON_NULL is incompatible widening" {
            listOf(
                Declaration.ObjCNullability.NULLABLE,
                Declaration.ObjCNullability.UNSPECIFIED,
                Declaration.ObjCNullability.INVALID,
            ).forEach { childNullability ->
                typer.isOverrideCompatible(
                    sig("KxProvider", "KxProvider", Declaration.ObjCNullability.NON_NULL),
                    sig("KxProvider?", "KxProvider", childNullability),
                ) shouldBe false
            }
        }

        "different protocols and typed/raw mismatches are incompatible" {
            typer.isOverrideCompatible(
                sig("KxProvider", "KxProvider", Declaration.ObjCNullability.NON_NULL),
                sig("KxOther", "KxOther", Declaration.ObjCNullability.NON_NULL),
            ) shouldBe false
            typer.isOverrideCompatible(
                sig("KxProvider", "KxProvider", Declaration.ObjCNullability.NON_NULL),
                sig("MemorySegment", null, null),
            ) shouldBe false
            typer.isOverrideCompatible(
                sig("MemorySegment", null, null),
                sig("KxProvider?", "KxProvider", Declaration.ObjCNullability.NULLABLE),
            ) shouldBe false
        }
    }

    // ── Hierarchy fallback planner ────────────────────────────────────────────

    "hierarchy fallback planner" - {
        "class chain widening forces the whole connected group raw" {
            val parsed = model("classChain", classChainFixture)
            val (hierarchy, classes, protocols) = catalogues(parsed)
            val provisionalContext = activeProviderContext()
            val provisionalTyper = typerFor(provisionalContext)
            val baseItem = methodOf(classes.getValue("KxBase").methods(), "item")
            val midItem = methodOf(classes.getValue("KxMid").methods(), "item")
            val leafItem = methodOf(classes.getValue("KxLeaf").methods(), "item")
            // Provisional candidates: P?, P, P? (narrowing then widening).
            provisionalTyper.lowerMethod(baseItem).kotlinType shouldBe "KxProvider?"
            provisionalTyper.lowerMethod(midItem).kotlinType shouldBe "KxProvider"
            provisionalTyper.lowerMethod(leafItem).kotlinType shouldBe "KxProvider?"
            val forced = ObjCReturnTypingPlanner(hierarchy, classes, protocols)
                .forcedRawMembers(provisionalTyper)
            // The Mid->Leaf widening is incompatible, so the entire connected
            // redeclaration group (Base, Mid, Leaf) is forced raw.
            forced.size shouldBe 3
            listOf(baseItem, midItem, leafItem).forEach { member ->
                forced.any { it.declaration === member } shouldBe true
            }
            val finalTyper = typerFor(provisionalContext.copy(forcedRawMembers = forced))
            listOf(baseItem, midItem, leafItem).forEach { member ->
                finalTyper.lowerMethod(member).kotlinType shouldBe "MemorySegment"
                finalTyper.signature(member).typedProtocol shouldBe null
            }
        }

        "legal narrowing stays typed with an empty forced set" {
            val parsed = model("narrowing", narrowingFixture)
            val (hierarchy, classes, protocols) = catalogues(parsed)
            val provisionalContext = activeProviderContext()
            val provisionalTyper = typerFor(provisionalContext)
            val baseItem = methodOf(classes.getValue("KxNarrowBase").methods(), "item")
            val childItem = methodOf(classes.getValue("KxNarrowChild").methods(), "item")
            val forced = ObjCReturnTypingPlanner(hierarchy, classes, protocols)
                .forcedRawMembers(provisionalTyper)
            forced shouldBe emptySet()
            val finalTyper = typerFor(provisionalContext.copy(forcedRawMembers = forced))
            finalTyper.lowerMethod(baseItem).kotlinType shouldBe "KxProvider?"
            finalTyper.lowerMethod(childItem).kotlinType shouldBe "KxProvider"
        }

        "protocol parent chain widening forces the connected group raw" {
            val parsed = model("protocolChain", protocolChainFixture)
            val (hierarchy, classes, protocols) = catalogues(parsed)
            val provisionalContext = activeProviderContext()
            val provisionalTyper = typerFor(provisionalContext)
            val baseItem = methodOf(protocols.getValue("KxPBase").methods(), "item")
            val midItem = methodOf(protocols.getValue("KxPMid").methods(), "item")
            val leafItem = methodOf(protocols.getValue("KxPLeaf").methods(), "item")
            val forced = ObjCReturnTypingPlanner(hierarchy, classes, protocols)
                .forcedRawMembers(provisionalTyper)
            forced.size shouldBe 3
            listOf(baseItem, midItem, leafItem).forEach { member ->
                forced.any { it.declaration === member } shouldBe true
            }
            val finalTyper = typerFor(provisionalContext.copy(forcedRawMembers = forced))
            listOf(baseItem, midItem, leafItem).forEach { member ->
                finalTyper.lowerMethod(member).kotlinType shouldBe "MemorySegment"
            }
        }

        "typed/raw redeclaration mismatch forces the group raw" {
            val parsed = model("typedRawMismatch", typedRawMismatchFixture)
            val (hierarchy, classes, protocols) = catalogues(parsed)
            val provisionalContext = activeProviderContext()
            val provisionalTyper = typerFor(provisionalContext)
            val baseItem = methodOf(classes.getValue("KxMismatchBase").methods(), "item")
            val childItem = methodOf(classes.getValue("KxMismatchChild").methods(), "item")
            // Parent is typable (unannotated id<P> -> INVALID -> P?); child is plain id (raw).
            provisionalTyper.lowerMethod(baseItem).kotlinType shouldBe "KxProvider?"
            provisionalTyper.lowerMethod(childItem).kotlinType shouldBe "MemorySegment"
            val forced = ObjCReturnTypingPlanner(hierarchy, classes, protocols)
                .forcedRawMembers(provisionalTyper)
            forced.size shouldBe 2
            listOf(baseItem, childItem).forEach { member ->
                forced.any { it.declaration === member } shouldBe true
            }
            val finalTyper = typerFor(provisionalContext.copy(forcedRawMembers = forced))
            finalTyper.lowerMethod(baseItem).kotlinType shouldBe "MemorySegment"
            finalTyper.lowerMethod(childItem).kotlinType shouldBe "MemorySegment"
        }

        "equal typed returns stay typed" {
            val parsed = model("equalReturns", equalReturnsFixture)
            val (hierarchy, classes, protocols) = catalogues(parsed)
            val provisionalContext = activeProviderContext()
            val provisionalTyper = typerFor(provisionalContext)
            val forced = ObjCReturnTypingPlanner(hierarchy, classes, protocols)
                .forcedRawMembers(provisionalTyper)
            forced shouldBe emptySet()
            val finalTyper = typerFor(provisionalContext.copy(forcedRawMembers = forced))
            finalTyper.lowerMethod(methodOf(classes.getValue("KxEqualBase").methods(), "item"))
                .kotlinType shouldBe "KxProvider"
            finalTyper.lowerMethod(methodOf(classes.getValue("KxEqualChild").methods(), "item"))
                .kotlinType shouldBe "KxProvider"
        }

        "same selector with different raw parameter types is not a redeclaration" {
            val parsed = model("differentParams", differentParamsFixture)
            val (hierarchy, classes, protocols) = catalogues(parsed)
            val provisionalContext = activeProviderContext()
            val provisionalTyper = typerFor(provisionalContext)
            val baseItem = methodOf(classes.getValue("KxParamBase").methods(), "item:")
            val childItem = methodOf(classes.getValue("KxParamChild").methods(), "item:")
            // The returns would be incompatible (P vs P?) if these were redeclarations...
            provisionalTyper.isOverrideCompatible(
                provisionalTyper.signature(baseItem), provisionalTyper.signature(childItem),
            ) shouldBe false
            // ...but the raw parameter lists differ (Int vs Long), so no edge exists.
            val forced = ObjCReturnTypingPlanner(hierarchy, classes, protocols)
                .forcedRawMembers(provisionalTyper)
            forced shouldBe emptySet()
        }

        "feature-off context forces nothing" {
            val parsed = model("classChain", classChainFixture)
            val (hierarchy, classes, protocols) = catalogues(parsed)
            val offTyper = typerFor(contextFor(emptySet()))
            val forced = ObjCReturnTypingPlanner(hierarchy, classes, protocols)
                .forcedRawMembers(offTyper)
            forced shouldBe emptySet()
        }
    }

    // ── Toplevel typing context wiring ────────────────────────────────────────

    "toplevel typing context" - {
        "access before the TOPLEVEL prescan fails when typed protocols are configured" {
            val toplevel = newToplevel(typed = setOf("KxProvider"))
            shouldThrow<IllegalStateException> { toplevel.objcReturnTyper }
                .message shouldBe "Objective-C return typing context used before TOPLEVEL prescan"
        }

        "access before the TOPLEVEL prescan is allowed when no typed protocols are configured" {
            val toplevel = newToplevel()
            toplevel.objcReturnTyper.lowerMethod(
                methodOf(protocol(model("matrix", matrixFixture), "KxMatrix").methods(), "nonnullDirect"),
            ).kotlinType shouldBe "MemorySegment"
            toplevel.needsObjCTypedReturnSupport shouldBe false
        }

        "prescan installs an active context for requested + receiver + emitted protocols" {
            val driven = driveToplevel(toplevelFixture, setOf("KxProvider"), setOf("KxProvider"))
            val consumer = protocol(driven.parsed, "KxConsumer")
            val provider = methodOf(consumer.methods(), "provider")
            driven.toplevel.objcReturnTyper.lowerMethod(provider).kotlinType shouldBe "KxProvider"
            driven.toplevel.objcReturnTyper.signature(provider) shouldBe ObjCReturnSignature(
                "KxProvider", "KxProvider", Declaration.ObjCNullability.NON_NULL,
            )
            driven.toplevel.needsObjCTypedReturnSupport shouldBe true
        }

        "prescan excludes class-name-colliding protocols from the emitted set" {
            val driven = driveToplevel(collisionFixture, setOf("KxCollision"), setOf("KxCollision"))
            val user = protocol(driven.parsed, "KxCollisionUser")
            val form = methodOf(user.methods(), "form")
            driven.toplevel.objcReturnTyper.lowerMethod(form).kotlinType shouldBe "MemorySegment"
            driven.toplevel.needsObjCTypedReturnSupport shouldBe false
        }

        "prescan leaves a typed flag without a receiver flag inactive" {
            val driven = driveToplevel(toplevelFixture, emptySet(), setOf("KxProvider"))
            val provider = methodOf(protocol(driven.parsed, "KxConsumer").methods(), "provider")
            driven.toplevel.objcReturnTyper.lowerMethod(provider).kotlinType shouldBe "MemorySegment"
            driven.toplevel.needsObjCTypedReturnSupport shouldBe false
        }

        "prescan installs the planner-forced group before any member emission" {
            val driven = driveToplevel(classChainFixture, setOf("KxProvider"), setOf("KxProvider"))
            listOf("KxBase", "KxMid", "KxLeaf").forEach { className ->
                val item = methodOf(objcClass(driven.parsed, className).methods(), "item")
                driven.toplevel.objcReturnTyper.lowerMethod(item).kotlinType shouldBe "MemorySegment"
            }
            driven.toplevel.needsObjCTypedReturnSupport shouldBe true
        }

        "prescan keeps legal narrowing typed" {
            val driven = driveToplevel(narrowingFixture, setOf("KxProvider"), setOf("KxProvider"))
            val baseItem = methodOf(objcClass(driven.parsed, "KxNarrowBase").methods(), "item")
            val childItem = methodOf(objcClass(driven.parsed, "KxNarrowChild").methods(), "item")
            driven.toplevel.objcReturnTyper.lowerMethod(baseItem).kotlinType shouldBe "KxProvider?"
            driven.toplevel.objcReturnTyper.lowerMethod(childItem).kotlinType shouldBe "KxProvider"
        }

        "prescan forces a co-parent diamond group raw before any member emission" {
            val driven = driveToplevel(coParentDiamondFixture, setOf("KxProvider"), setOf("KxProvider"))
            val leftItem = methodOf(protocol(driven.parsed, "KxDiamondLeft").methods(), "item")
            val rightItem = methodOf(protocol(driven.parsed, "KxDiamondRight").methods(), "item")
            // Without the Task 5 co-parent planner extension the left declaration stays
            // typed here and the generated child interface would not compile.
            driven.toplevel.objcReturnTyper.lowerMethod(leftItem).kotlinType shouldBe "MemorySegment"
            driven.toplevel.objcReturnTyper.lowerMethod(rightItem).kotlinType shouldBe "MemorySegment"
        }

        "prescan keeps equal co-parent declarations typed" {
            val driven = driveToplevel(coParentEqualFixture, setOf("KxProvider"), setOf("KxProvider"))
            val leftItem = methodOf(protocol(driven.parsed, "KxEqualLeft").methods(), "item")
            val rightItem = methodOf(protocol(driven.parsed, "KxEqualRight").methods(), "item")
            driven.toplevel.objcReturnTyper.lowerMethod(leftItem).kotlinType shouldBe "KxProvider"
            driven.toplevel.objcReturnTyper.lowerMethod(rightItem).kotlinType shouldBe "KxProvider"
        }
    }

    // ── Generation no-op pins (public pipeline) ──────────────────────────────

    "generation no-op pins" - {
        "an unrelated typed protocol name produces the same file map as the default empty set" {
            fileMap(generateAll(toplevelFixture, typed = setOf("KxUnrelated"))) shouldBe
                fileMap(generateAll(toplevelFixture))
        }

        "typed flag without receiver flag leaves generation unchanged" {
            fileMap(generateAll(toplevelFixture, typed = setOf("KxProvider"))) shouldBe
                fileMap(generateAll(toplevelFixture))
        }

        "receiver flag without typed flag keeps raw returns and ignores unrelated typed names" {
            val receiverOnly = fileMap(generateAll(toplevelFixture, receivers = setOf("KxProvider")))
            fileMap(
                generateAll(
                    toplevelFixture,
                    receivers = setOf("KxProvider"),
                    typed = setOf("KxUnrelated"),
                ),
            ) shouldBe receiverOnly
            // The consumer's return stays raw MemorySegment under receiver-only generation.
            receiverOnly.values.joinToString("\n") shouldContain "fun provider(): MemorySegment"
        }

        "flag-on generation keeps emission's contextual error for unlowerable members" {
            // Mirrors ObjCGeneratorIntegrationTest's "Unsupported protocol lowering identifies
            // its source protocol and selector", but with the typed-return flag on: the
            // prescan planner must not surface the raw lowering error earlier than emission's
            // contextual wrapper, nor fail on members emission never lowers.
            val unsupportedType = Type.primitive(Type.Primitive.Kind.WChar)
            val unsupportedMethod = Declaration.objcMethod(
                Position.NO_POSITION,
                "unsupported",
                "unsupported:",
                true,
                unsupportedType,
                "wchar_t",
                listOf(Declaration.parameter(Position.NO_POSITION, "value", unsupportedType)),
                false,
            )
            val protocol = Declaration.objcProtocol(
                Position.NO_POSITION,
                "KxUnsupportedProtocolRequirement",
                emptyList(),
                listOf(unsupportedMethod),
                emptyList(),
            )
            val host = Declaration.objcClass(
                Position.NO_POSITION,
                "KxUnsupportedProtocolHost",
                null,
                listOf(protocol.name()),
                emptyList(),
                emptyList(),
            )
            val failure = shouldThrow<IllegalStateException> {
                KotlinGenerator().generate(
                    Declaration.toplevel(Position.NO_POSITION, protocol, host),
                    "manual.h",
                    "test",
                    objcTypedReturnProtocols = setOf("KxUnsupportedProtocolRequirement"),
                )
            }
            failure.message.orEmpty() shouldContain protocol.name()
            failure.message.orEmpty() shouldContain unsupportedMethod.selector()
            failure.stackTrace.any {
                it.className == "org.graphiks.kextract.kotlin.builders.KotlinObjCProtocolRequirementBuilder"
            } shouldBe true
        }
    }

    // ── Co-parent planner extension (Task 5) ─────────────────────────────────

    "co-parent planner extension" - {
        "incompatible typed/raw co-parents sharing an emitted child force the whole group raw" {
            val parsed = model("coParentDiamond", coParentDiamondFixture)
            val (hierarchy, classes, protocols) = catalogues(parsed)
            val provisionalContext = prescanContextFor(parsed)
            val provisionalTyper = typerFor(provisionalContext)
            val leftItem = methodOf(protocols.getValue("KxDiamondLeft").methods(), "item")
            val rightItem = methodOf(protocols.getValue("KxDiamondRight").methods(), "item")
            // Provisional candidates: typed KxProvider vs raw MemorySegment.
            provisionalTyper.lowerMethod(leftItem).kotlinType shouldBe "KxProvider"
            provisionalTyper.lowerMethod(rightItem).kotlinType shouldBe "MemorySegment"
            val forced = ObjCReturnTypingPlanner(hierarchy, classes, protocols)
                .forcedRawMembers(provisionalTyper)
            // The common emitted child KxDiamondChild does not redeclare item, so only the
            // co-parent edge can connect the two declarations; the conflict forces both raw.
            forced.size shouldBe 2
            listOf(leftItem, rightItem).forEach { member ->
                forced.any { it.declaration === member } shouldBe true
            }
            val finalTyper = typerFor(provisionalContext.copy(forcedRawMembers = forced))
            listOf(leftItem, rightItem).forEach { member ->
                finalTyper.lowerMethod(member).kotlinType shouldBe "MemorySegment"
                finalTyper.signature(member).typedProtocol shouldBe null
            }
        }

        "equal compatible co-parent declarations stay typed with an empty forced set" {
            val parsed = model("coParentEqual", coParentEqualFixture)
            val (hierarchy, classes, protocols) = catalogues(parsed)
            val provisionalContext = prescanContextFor(parsed)
            val provisionalTyper = typerFor(provisionalContext)
            val forced = ObjCReturnTypingPlanner(hierarchy, classes, protocols)
                .forcedRawMembers(provisionalTyper)
            forced shouldBe emptySet()
            val finalTyper = typerFor(provisionalContext.copy(forcedRawMembers = forced))
            finalTyper.lowerMethod(methodOf(protocols.getValue("KxEqualLeft").methods(), "item"))
                .kotlinType shouldBe "KxProvider"
            finalTyper.lowerMethod(methodOf(protocols.getValue("KxEqualRight").methods(), "item"))
                .kotlinType shouldBe "KxProvider"
        }

        "sibling nullability conflicts conservatively force the whole group raw" {
            // No directional parent/child narrowing may be assumed between siblings: a
            // nullable and a nonnull co-parent declaration of the same selector clash in the
            // shared child interface, so the conservative behavior forces both raw.
            val parsed = model("coParentSiblingNullability", coParentSiblingNullabilityFixture)
            val (hierarchy, classes, protocols) = catalogues(parsed)
            val provisionalContext = prescanContextFor(parsed)
            val provisionalTyper = typerFor(provisionalContext)
            val nullableItem = methodOf(protocols.getValue("KxSiblingNullable").methods(), "item")
            val nonnullItem = methodOf(protocols.getValue("KxSiblingNonnull").methods(), "item")
            provisionalTyper.lowerMethod(nullableItem).kotlinType shouldBe "KxProvider?"
            provisionalTyper.lowerMethod(nonnullItem).kotlinType shouldBe "KxProvider"
            val forced = ObjCReturnTypingPlanner(hierarchy, classes, protocols)
                .forcedRawMembers(provisionalTyper)
            forced.size shouldBe 2
            listOf(nullableItem, nonnullItem).forEach { member ->
                forced.any { it.declaration === member } shouldBe true
            }
            val finalTyper = typerFor(provisionalContext.copy(forcedRawMembers = forced))
            listOf(nullableItem, nonnullItem).forEach { member ->
                finalTyper.lowerMethod(member).kotlinType shouldBe "MemorySegment"
            }
        }

        "linear protocol narrowing chains are not co-parent conflicts" {
            // KxLinearMid legally narrows KxLinearBase; KxLinearLeaf inherits without
            // redeclaring. The comparable ancestor pair must not be connected as co-parents.
            val parsed = model("coParentLinearNarrowing", coParentLinearNarrowingFixture)
            val (hierarchy, classes, protocols) = catalogues(parsed)
            val provisionalContext = prescanContextFor(parsed)
            val provisionalTyper = typerFor(provisionalContext)
            val forced = ObjCReturnTypingPlanner(hierarchy, classes, protocols)
                .forcedRawMembers(provisionalTyper)
            forced shouldBe emptySet()
            val finalTyper = typerFor(provisionalContext.copy(forcedRawMembers = forced))
            finalTyper.lowerMethod(methodOf(protocols.getValue("KxLinearBase").methods(), "item"))
                .kotlinType shouldBe "KxProvider?"
            finalTyper.lowerMethod(methodOf(protocols.getValue("KxLinearMid").methods(), "item"))
                .kotlinType shouldBe "KxProvider"
        }

        "co-parents without a common emitted descendant are not connected" {
            // Same diamond shape, but the common child collides with a generated class name
            // and is therefore not emitted: no shared Kotlin interface surface, no forcing.
            val parsed = model("coParentDiamond", coParentDiamondFixture)
            val (hierarchy, classes, protocols) = catalogues(parsed)
            val provisionalContext = prescanContextFor(
                parsed,
                generatedClassNames = setOf("KxDiamondChild"),
            )
            val provisionalTyper = typerFor(provisionalContext)
            val forced = ObjCReturnTypingPlanner(hierarchy, classes, protocols)
                .forcedRawMembers(provisionalTyper)
            forced shouldBe emptySet()
            val finalTyper = typerFor(provisionalContext.copy(forcedRawMembers = forced))
            finalTyper.lowerMethod(methodOf(protocols.getValue("KxDiamondLeft").methods(), "item"))
                .kotlinType shouldBe "KxProvider"
        }
    }

    // ── Implicit property accessors (Task 5) ─────────────────────────────────

    "implicit property accessors" - {
        val parsed = model("implicitAccessor", implicitAccessorFixture)
        val accessorProtocol = protocol(parsed, "KxAccessorProtocol")
        val providerProperty = propertyOf(accessorProtocol.properties(), "provider")
        val hostClass = objcClass(parsed, "KxAccessorHost")
        val hostProperty = propertyOf(hostClass.properties(), "provider")
        val typer = typerFor(activeProviderContext())

        "libclang exposes implicit accessor methods with property-identical metadata" {
            // Probed model shape: a property yields an implicit getter ObjCMethod in
            // methods() whose nullability and protocol-qualified metadata equal the property.
            val implicitGetter = accessorProtocol.methods()
                .single { it.selector() == providerProperty.getterSelector() }
            implicitGetter.returnNullability() shouldBe providerProperty.typeNullability()
            implicitGetter.returnProtocolQualifiedType() shouldBe providerProperty.typeProtocolQualifiedType()
            val hostImplicitGetter = hostClass.methods()
                .single { it.selector() == hostProperty.getterSelector() }
            hostImplicitGetter.returnNullability() shouldBe hostProperty.typeNullability()
            hostImplicitGetter.returnProtocolQualifiedType() shouldBe hostProperty.typeProtocolQualifiedType()
        }

        "protocol implicit getter method and property produce the same typed decision" {
            val implicitGetter = accessorProtocol.methods()
                .single { it.selector() == providerProperty.getterSelector() }
            typer.lowerMethod(implicitGetter).kotlinType shouldBe "KxProvider"
            typer.lowerMethod(implicitGetter).kotlinType shouldBe typer.lowerProperty(providerProperty).kotlinType
            typer.signature(implicitGetter) shouldBe typer.signature(providerProperty)
        }

        "class implicit getter method and property produce the same typed decision" {
            val implicitGetter = hostClass.methods()
                .single { it.selector() == hostProperty.getterSelector() }
            typer.lowerMethod(implicitGetter).kotlinType shouldBe "KxProvider?"
            typer.lowerMethod(implicitGetter).kotlinType shouldBe typer.lowerProperty(hostProperty).kotlinType
            typer.signature(implicitGetter) shouldBe typer.signature(hostProperty)
        }
    }

    // ── Generated-source signature wiring (Task 5) ───────────────────────────

    "generation signature wiring" - {
        "flag-on generation emits typed class returns with a covariant override for legal narrowing" {
            val src = generateAll(
                typedGenerationFixture,
                receivers = setOf("KxProvider"),
                typed = setOf("KxProvider"),
            ).joinToString("\n") { it.contents }
            src shouldContain "open fun item(): KxProvider?"
            src shouldContain "override fun item(): KxProvider"
            src shouldContain "fun protoItem(): KxProvider?"
            src shouldContain "override fun protoItem(): KxProvider"
            // The typed reconstruction wraps the single raw message send.
            src shouldContain "value.asKxProvider()"
        }

        "flag-on generation forces invalid widening groups raw in class and protocol output" {
            val src = generateAll(
                wideningGenerationFixture,
                receivers = setOf("KxProvider"),
                typed = setOf("KxProvider"),
            ).joinToString("\n") { it.contents }
            src shouldContain "open fun item(): MemorySegment"
            src shouldContain "override fun item(): MemorySegment"
            src shouldContain "fun protoItem(): MemorySegment"
            src shouldContain "override fun protoItem(): MemorySegment"
            src shouldNotContain "fun item(): KxProvider"
            src shouldNotContain "fun protoItem(): KxProvider"
            // Unrelated typed positive control (Task 5 review M1): this assertion makes the
            // test individually RED-discriminating — it fails whenever typed emission is not
            // wired, while the whole-group raw assertions above are retained.
            src shouldContain "fun controlItem(): KxProvider"
            src shouldNotContain "fun controlItem(): MemorySegment"
        }

        "flag-on generation renders the approved KDoc marker only on UNSPECIFIED/INVALID typed returns" {
            val src = generateAll(
                markerGenerationFixture,
                receivers = setOf("KxProvider"),
                typed = setOf("KxProvider"),
            ).joinToString("\n") { it.contents }
            src shouldContain
                "/** @return Typed return KxProvider? — original Objective-C nullability UNSPECIFIED; native NULL maps to null. */"
            src shouldContain
                "/** @return Typed return KxProvider? — original Objective-C nullability INVALID; native NULL maps to null. */"
            // The NON_NULL return is typed but must not carry the marker.
            src shouldContain "open fun nonnullItem(): KxProvider"
            src.split("original Objective-C nullability").size - 1 shouldBe 2
        }

        "flag-on generation keeps NSString AsString conveniences on the raw NSString return" {
            val src = generateAll(
                nsStringTypedFixture,
                receivers = setOf("KxProvider"),
                typed = setOf("KxProvider"),
            ).joinToString("\n") { it.contents }
            // Detection stays on the original raw NSString type; the typed flag must not
            // remove the existing convenience surface.
            src shouldContain "fun greeting(): MemorySegment"
            src shouldContain "fun greetingAsString(): String = ObjCRuntime.toJavaString(greeting())"
            // The id<KxProvider> return on the same class is typed.
            src shouldContain "open fun provider(): KxProvider"
        }

        "split flag-on generation observes one final typing context in every per-declaration file" {
            val files = generateAll(
                splitGenerationFixture,
                receivers = setOf("KxProvider"),
                typed = setOf("KxProvider"),
                splitOutput = true,
            )
            val byName = files.associateBy { it.className }
            // Legal narrowing stays typed in both split class files.
            byName.getValue("KxSplitBase").contents shouldContain "open fun item(): KxProvider?"
            byName.getValue("KxSplitChild").contents shouldContain "override fun item(): KxProvider"
            // The invalid widening group is forced raw in both split class files: every
            // per-declaration builder observes the same final (post-planner) context.
            byName.getValue("KxSplitWBase").contents shouldContain "open fun widened(): MemorySegment"
            byName.getValue("KxSplitWChild").contents shouldContain "override fun widened(): MemorySegment"
            byName.getValue("KxSplitWBase").contents shouldNotContain "fun widened(): KxProvider"
            byName.getValue("KxSplitWChild").contents shouldNotContain "fun widened(): KxProvider"
            // The unaffected protocol is typed in its own split file.
            byName.getValue("KxSplitProto").contents shouldContain "fun protoItem(): KxProvider"
        }
    }

    // ── Requirement/category emission wiring (Task 6) ────────────────────────

    "requirement and category emission wiring" - {
        "flag-on generation types requirement returns and keeps requirement setters raw" {
            val src = generateAll(
                requirementCategoryFixture,
                receivers = setOf("KxProvider"),
                typed = setOf("KxProvider"),
            ).joinToString("\n") { it.contents }
            // Requirement instance methods route through the shared typer.
            expectContains(src, "fun KxReqHost.requiredProvider(): KxProvider {", "requirement instance method typed NON_NULL")
            expectContains(src, "fun KxReqHost.nullableProvider(): KxProvider? {", "requirement instance method typed NULLABLE")
            // Requirement property getters route through the shared typer.
            expectContains(src, "fun KxReqHost.requiredProperty(): KxProvider {", "requirement property getter typed")
            expectContains(src, "fun KxReqHost.readwriteProperty(): KxProvider? {", "requirement readwrite getter typed")
            // Requirement class methods and class property getters route through the typer.
            expectContains(src, "fun KxReqHost_requiredClassProvider(): KxProvider {", "requirement class method typed")
            expectContains(src, "fun KxReqHost_requiredClassProperty(): KxProvider {", "requirement class property getter typed")
            // Requirement setters stay raw even when the getter is typed.
            expectContains(src, "fun KxReqHost.setReadwriteProperty(value: MemorySegment) {", "requirement setter stays raw")
            expectAbsent(src, "fun KxReqHost.requiredProvider(): MemorySegment", "no raw twin for requirement method")
            expectAbsent(src, "fun KxReqHost.requiredProperty(): MemorySegment", "no raw twin for requirement getter")
            expectAbsent(src, "fun KxReqHost_requiredClassProvider(): MemorySegment", "no raw twin for requirement class method")
            expectAbsent(src, "setReadwriteProperty(value: KxProvider", "setter parameter never typed")
        }

        "flag-on generation types category returns and keeps category setters raw" {
            val src = generateAll(
                requirementCategoryFixture,
                receivers = setOf("KxProvider"),
                typed = setOf("KxProvider"),
            ).joinToString("\n") { it.contents }
            // Category instance methods and implicit property accessors route through the typer.
            expectContains(src, "fun KxCatHost.categoryProvider(): KxProvider {", "category instance method typed")
            expectContains(src, "fun KxCatHost.categoryProperty(): KxProvider? {", "category property accessor typed")
            expectContains(src, "fun KxCatHost.categoryReadwrite(): KxProvider {", "category readwrite getter typed")
            // Category class methods and class property accessors route through the typer.
            expectContains(src, "fun KxCatHost_categoryClassProvider(): KxProvider {", "category class method typed")
            expectContains(src, "fun KxCatHost_categoryClassProperty(): KxProvider? {", "category class property accessor typed")
            // The category setter keeps its raw parameter type.
            expectContains(src, "fun KxCatHost.setCategoryReadwrite(categoryReadwrite: MemorySegment): Unit {", "category setter stays raw")
            expectAbsent(src, "fun KxCatHost.categoryProvider(): MemorySegment", "no raw twin for category method")
            expectAbsent(src, "fun KxCatHost.categoryProperty(): MemorySegment", "no raw twin for category getter")
            expectAbsent(src, "fun KxCatHost_categoryClassProvider(): MemorySegment", "no raw twin for category class method")
            expectAbsent(src, "setCategoryReadwrite(categoryReadwrite: KxProvider", "category setter parameter never typed")
        }

        "typed class-property getter keeps the class-property setter raw (Task 7 N-2)" {
            val src = generateAll(
                classPropertyFixture,
                receivers = setOf("KxProvider"),
                typed = setOf("KxProvider"),
            ).joinToString("\n") { it.contents }
            // Requirement class-property getter routes through the typer; the class setter stays raw.
            expectContains(src, "fun KxClassPropHost_sharedProvider(): KxProvider {", "requirement class-property getter typed NON_NULL")
            expectContains(src, "fun KxClassPropHost_setSharedProvider(value: MemorySegment) {", "requirement class-property setter stays raw")
            expectAbsent(src, "setSharedProvider(value: KxProvider", "requirement class setter parameter never typed")
            // Category class-property getter routes through the typer; the class setter stays raw.
            // The category builder emits class accessors in class-method style (parameter named
            // after the property, explicit Unit return), so the raw setter reads differently.
            expectContains(src, "fun KxClassPropCatHost_categorySharedProvider(): KxProvider? {", "category class-property getter typed NULLABLE")
            expectContains(src, "fun KxClassPropCatHost_setCategorySharedProvider(categorySharedProvider: MemorySegment)", "category class-property setter stays raw")
            expectAbsent(src, "setCategorySharedProvider(categorySharedProvider: KxProvider", "category class setter parameter never typed")
        }

        "UNSPECIFIED and INVALID markers render in requirement and category emission paths" {
            val src = generateAll(
                requirementCategoryFixture,
                receivers = setOf("KxProvider"),
                typed = setOf("KxProvider"),
            ).joinToString("\n") { it.contents }
            val unspecifiedMarker =
                "/** @return Typed return KxProvider? — original Objective-C nullability UNSPECIFIED; native NULL maps to null. */"
            val invalidMarker =
                "/** @return Typed return KxProvider? — original Objective-C nullability INVALID; native NULL maps to null. */"
            // Requirement method path: the marker immediately precedes the extension declaration.
            expectContains(src, "$unspecifiedMarker\nfun KxReqHost.requiredUnspecified(): KxProvider? {", "UNSPECIFIED marker on requirement path")
            expectContains(src, "$invalidMarker\nfun KxReqHost.requiredInvalid(): KxProvider? {", "INVALID marker on requirement path")
            // Category method path: the marker follows the generics KDoc and precedes the declaration.
            expectContains(src, "$unspecifiedMarker\nfun KxCatHost.categoryUnspecified(): KxProvider? {", "UNSPECIFIED marker on category path")
            expectContains(src, "$invalidMarker\nfun KxCatHost.categoryInvalid(): KxProvider? {", "INVALID marker on category path")
        }

        "typed requirement and category reconstructions evaluate the native message exactly once with no ownership calls" {
            val src = generateAll(
                requirementCategoryFixture,
                receivers = setOf("KxProvider"),
                typed = setOf("KxProvider"),
            ).joinToString("\n") { it.contents }
            fun bodyOf(declaration: String): String {
                val index = src.indexOf(declaration)
                // Keep failure messages small when the typed declaration is absent.
                if (index < 0) return "<declaration not found: $declaration>"
                return src.substring(index).substringBefore("\n}")
            }

            val nonnullBody = bodyOf("fun KxReqHost.requiredProvider(): KxProvider {")
            nonnullBody.split("msgSend").size - 1 shouldBe 1
            nonnullBody shouldContain
                "if (value == MemorySegment.NULL) throw IllegalStateException(\"Objective-C return requiredProvider violated nonnull contract for KxProvider\") else value.asKxProvider()"
            nonnullBody shouldNotContain "retain"
            nonnullBody shouldNotContain "release"
            nonnullBody shouldNotContain "autorelease"

            val nullableBody = bodyOf("fun KxReqHost.nullableProvider(): KxProvider? {")
            nullableBody.split("msgSend").size - 1 shouldBe 1
            nullableBody shouldContain "if (value == MemorySegment.NULL) null else value.asKxProvider()"
            nullableBody shouldNotContain "retain"
            nullableBody shouldNotContain "release"
            nullableBody shouldNotContain "autorelease"

            val categoryBody = bodyOf("fun KxCatHost.categoryProvider(): KxProvider {")
            categoryBody.split("msgSend").size - 1 shouldBe 1
            categoryBody shouldContain "value.asKxProvider()"
            categoryBody shouldNotContain "retain"
            categoryBody shouldNotContain "release"
            categoryBody shouldNotContain "autorelease"
        }

        "flag-off and typed-flag-without-receiver generation keep requirement and category returns raw" {
            val flagOff = fileMap(generateAll(requirementCategoryFixture))
            val typedWithoutReceiver = fileMap(
                generateAll(requirementCategoryFixture, typed = setOf("KxProvider")),
            )
            withClue("typed flag without receiver must be a byte-identical no-op") {
                (typedWithoutReceiver == flagOff) shouldBe true
            }
            val src = flagOff.values.joinToString("\n")
            expectContains(src, "fun KxReqHost.requiredProvider(): MemorySegment {", "flag-off requirement stays raw")
            expectContains(src, "fun KxCatHost.categoryProvider(): MemorySegment {", "flag-off category stays raw")
            expectAbsent(src, "ObjCTypedReturnReceiver", "no carrier when flag off")
            expectAbsent(src, "asMemorySegment", "no unwrap when flag off")
        }

        "split flag-on generation types requirement and category slots and emits the carrier once" {
            val files = generateAll(
                requirementCategoryFixture,
                receivers = setOf("KxProvider"),
                typed = setOf("KxProvider"),
                splitOutput = true,
            )
            val byName = files.associateBy { it.className }
            // Requirement extensions land in the adopting class slot with typed returns.
            val reqFile = byName.getValue("KxReqHost").contents
            expectContains(reqFile, "fun KxReqHost.requiredProvider(): KxProvider {", "split requirement slot typed")
            expectContains(reqFile, "fun KxReqHost.setReadwriteProperty(value: MemorySegment) {", "split requirement setter raw")
            // Category extensions land in the extended class slot with typed returns.
            val catFile = byName.getValue("KxCatHost").contents
            expectContains(catFile, "fun KxCatHost.categoryProvider(): KxProvider {", "split category slot typed")
            expectContains(catFile, "fun KxCatHost.setCategoryReadwrite(categoryReadwrite: MemorySegment): Unit {", "split category setter raw")
            // The protocol slot carries the receiver implementing the carrier and the unwrap.
            val providerFile = byName.getValue("KxProvider").contents
            expectContains(providerFile, "ObjCTypedReturnReceiver", "split protocol slot implements carrier")
            expectContains(providerFile, "fun KxProvider.asMemorySegment(): MemorySegment =", "split protocol slot emits unwrap")
            // The runtime carrier is emitted exactly once.
            val runtime = byName.getValue("ObjCRuntime").contents
            runtime.split("internal interface ObjCTypedReturnReceiver").size - 1 shouldBe 1
        }
    }

    // ── Conditional carrier and explicit unwrap (Task 6) ─────────────────────

    "typed return carrier and unwrap emission" - {
        "active typed support emits the carrier in ObjCRuntime and the unwrap next to the receiver wrapper" {
            val files = generateAll(
                requirementCategoryFixture,
                receivers = setOf("KxProvider"),
                typed = setOf("KxProvider"),
            )
            val runtime = files.first { it.className == "ObjCRuntime" }.contents
            expectContains(runtime, "internal interface ObjCTypedReturnReceiver {", "carrier interface emitted in ObjCRuntime")
            expectContains(runtime, "val objcTypedReturnPointer: MemorySegment", "carrier exposes the pointer")
            val src = files.joinToString("\n") { it.contents }
            // The generated pointer receiver implements the carrier and exposes its existing pointer.
            expectContains(src,
                "private class KxProviderPointerReceiver(private val ptr: MemorySegment) : KxProvider, ObjCTypedReturnReceiver {",
                "pointer receiver implements the carrier")
            expectContains(src, "override val objcTypedReturnPointer: MemorySegment get() = ptr", "receiver exposes its existing ptr")
            // The unwrap is emitted next to the existing borrowed wrapper, which is unchanged.
            expectContains(src, "fun MemorySegment.asKxProvider(): KxProvider = KxProviderPointerReceiver(this)", "borrowed wrapper unchanged")
            expectContains(src, "fun KxProvider.asMemorySegment(): MemorySegment =", "unwrap extension emitted")
            expectContains(src, "(this as? ObjCTypedReturnReceiver)?.objcTypedReturnPointer", "unwrap casts through the carrier")
            expectContains(src, "?: throw IllegalArgumentException(\"Object does not wrap a native KxProvider receiver\")", "unwrap rejects foreign implementations")
        }

        "receiver-only generation emits no carrier and no unwrap" {
            val files = generateAll(requirementCategoryFixture, receivers = setOf("KxProvider"))
            val runtime = files.first { it.className == "ObjCRuntime" }.contents
            expectAbsent(runtime, "ObjCTypedReturnReceiver", "no carrier for receiver-only generation")
            val src = files.joinToString("\n") { it.contents }
            expectAbsent(src, "asMemorySegment", "no unwrap for receiver-only generation")
            // The existing receiver bytes are unchanged when only the receiver flag is supplied.
            expectContains(src, "private class KxProviderPointerReceiver(private val ptr: MemorySegment) : KxProvider {", "receiver bytes unchanged")
        }

        "an unknown typed protocol name is a no-op for carrier and unwrap emission" {
            val receiverOnly = fileMap(generateAll(requirementCategoryFixture, receivers = setOf("KxProvider")))
            val unknownTyped = fileMap(
                generateAll(
                    requirementCategoryFixture,
                    receivers = setOf("KxProvider"),
                    typed = setOf("KxUnknown"),
                ),
            )
            withClue("unknown typed protocol name must be a byte-identical no-op") {
                (unknownTyped == receiverOnly) shouldBe true
            }
        }

        "the unwrap is emitted only for actually active protocols while every receiver implements the carrier" {
            val files = generateAll(
                requirementCategoryFixture,
                receivers = setOf("KxProvider", "KxReqProto"),
                typed = setOf("KxProvider"),
            )
            val src = files.joinToString("\n") { it.contents }
            expectContains(src, "fun KxProvider.asMemorySegment(): MemorySegment =", "unwrap emitted for the active protocol")
            expectAbsent(src, "fun KxReqProto.asMemorySegment()", "no unwrap for a receiver-only protocol")
            // Every generated pointer receiver implements the shared carrier when typed
            // support is active, so inherited adapters unwrap through any active parent.
            expectContains(src,
                "private class KxProviderPointerReceiver(private val ptr: MemorySegment) : KxProvider, ObjCTypedReturnReceiver {",
                "active protocol receiver implements the carrier")
            expectContains(src,
                "private class KxReqProtoPointerReceiver(private val ptr: MemorySegment) : KxReqProto, ObjCTypedReturnReceiver {",
                "receiver-only protocol receiver also implements the carrier")
        }
    }

    "toplevel active typed protocol set" - {
        "the exact active set is exposed for carrier and unwrap emission" {
            val driven = driveToplevel(
                toplevelFixture,
                receivers = setOf("KxProvider"),
                typed = setOf("KxProvider"),
            )
            driven.toplevel.needsObjCTypedReturnSupport shouldBe true
            driven.toplevel.activeObjCTypedReturnProtocolNames shouldBe setOf("KxProvider")
        }

        "flag-off generation leaves the active set empty" {
            val driven = driveToplevel(toplevelFixture, receivers = emptySet(), typed = emptySet())
            driven.toplevel.needsObjCTypedReturnSupport shouldBe false
            driven.toplevel.activeObjCTypedReturnProtocolNames shouldBe emptySet()
        }

        "receiver-only generation leaves the active set empty" {
            val driven = driveToplevel(toplevelFixture, receivers = setOf("KxProvider"), typed = emptySet())
            driven.toplevel.needsObjCTypedReturnSupport shouldBe false
            driven.toplevel.activeObjCTypedReturnProtocolNames shouldBe emptySet()
        }

        "an unknown typed name leaves the active set empty" {
            val driven = driveToplevel(toplevelFixture, receivers = setOf("KxProvider"), typed = setOf("KxUnknown"))
            driven.toplevel.needsObjCTypedReturnSupport shouldBe false
            driven.toplevel.activeObjCTypedReturnProtocolNames shouldBe emptySet()
        }

        "a class-name-colliding protocol is excluded from the active set" {
            val driven = driveToplevel(collisionFixture, receivers = setOf("KxCollision"), typed = setOf("KxCollision"))
            driven.toplevel.needsObjCTypedReturnSupport shouldBe false
            driven.toplevel.activeObjCTypedReturnProtocolNames shouldBe emptySet()
        }
    }

})
