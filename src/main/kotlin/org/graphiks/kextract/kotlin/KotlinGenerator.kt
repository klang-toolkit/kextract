// src/main/kotlin/org/openjdk/kextract/kotlin/KotlinGenerator.kt
package org.graphiks.kextract.kotlin

import org.graphiks.kextract.Declaration
import org.graphiks.kextract.callbacks.ValidatedCallbackBindings
import org.graphiks.kextract.cli.DllMap
import org.graphiks.kextract.kotlin.builders.KotlinKmpAndroidBuilder
import org.graphiks.kextract.kotlin.builders.KotlinKmpCommonBuilder
import org.graphiks.kextract.kotlin.builders.KotlinKmpJvmBuilder
import org.graphiks.kextract.kotlin.builders.KotlinKmpNativeBuilder
import org.graphiks.kextract.kotlin.builders.KotlinJvmRecordLayoutPlan
import org.graphiks.kextract.kotlin.builders.KotlinToplevelBuilder
import org.graphiks.kextract.kotlin.abi.AndroidRecordLayoutPlan
import org.graphiks.kextract.kotlin.abi.KotlinKmpAbiIndex
import org.graphiks.kextract.kotlin.callbacks.KotlinCallbackModel
import org.graphiks.kextract.kotlin.callbacks.KotlinDirectFunctionBindingModel
import org.graphiks.kextract.kotlin.models.KotlinSourceFile
import org.graphiks.kextract.kotlin.objc.ObjCRuntimeTemplate
import org.graphiks.kextract.kotlin.objc.ObjCSubclassingTemplate
import org.graphiks.kextract.kotlin.utils.KotlinIdentifierAllocator
import org.graphiks.kextract.pipeline.Options

internal val GENERATED_CALLBACK_RESERVED_IDENTIFIERS = setOf(
    "Callback",
    "CallbackType",
    "CallbackPolicy",
    "CallbackRegistration",
    "PreparedCallbackRegistration",
    "CallbackExceptionHandler",
    "CallbackRuntime",
    "CallbackRuntimeApi",
    "CallbackReference",
    "UnsafeCallbackRearmApi",
    "NativeAddress",
    "MemoryAllocator",
    "CString",
    "ArrayHolder",
    "FunctionDescriptor",
    "MethodHandle",
    "MethodHandles",
    "Linker",
    "Arena",
    "MemorySegment",
    "ValueLayout",
    "JvmStatic",
    "CValue",
    "COpaquePointer",
    "COpaquePointerVar",
    "staticCFunction",
    "OptIn",
    "Suppress",
    "UnsupportedOperationException",
)

/**
 * Main entry point for Kotlin code generation.
 * This class is callable from Java (via KextractTool).
 */
class KotlinGenerator {
    /**
     * Generates Kotlin source files from a C/ObjC AST.
     *
     * When Objective-C declarations are present an additional `ObjCRuntime.kt`
     * helper file is automatically included in the result so callers can use
     * `ObjCRuntime.msgSend` / `ObjCRuntime.sel` / `ObjCRuntime.getClass`.
     *
     * @param scoped The root declaration (parsed from C/ObjC headers).
     * @param headerName The name of the header file (e.g., "mylib.h").
     * @param targetPackage The target package (e.g., "org.mylib").
     * @param libraries Libraries to load at runtime (used to generate lookup code).
     * @param useSystemLoadLibrary When true use System.loadLibrary instead of libraryLookup.
     * @return List of generated Kotlin source files.
     */
    fun generate(
        scoped: Declaration.Scoped,
        headerName: String,
        targetPackage: String,
        libraries: List<Options.Library> = emptyList(),
        useSystemLoadLibrary: Boolean = false,
        splitOutput: Boolean = false,
        variadicArgs: Map<String, Int> = emptyMap(),
        win32Mode: Boolean = false,
        dllMap: DllMap? = null,
        useInitMethod: Boolean = false,
        multiplatform: Boolean = false,
        callbackBindings: ValidatedCallbackBindings = ValidatedCallbackBindings.EMPTY,
        objcProtocolReceivers: Set<String> = emptySet(),
        objcTypedReturnProtocols: Set<String> = emptySet(),
        appendFunctions: Set<String> = emptySet(),
        appendVars: Set<String> = emptySet(),
        referenceFiles: List<KotlinSourceFile>? = null,
    ): List<KotlinSourceFile> = generateWithJvmNativeBundle(
        scoped,
        headerName,
        targetPackage,
        libraries,
        useSystemLoadLibrary,
        splitOutput,
        variadicArgs,
        win32Mode,
        dllMap,
        useInitMethod,
        multiplatform,
        callbackBindings,
        objcProtocolReceivers,
        objcTypedReturnProtocols,
        libraries,
        KotlinJvmNativeBundleIndex(emptyList()),
        appendFunctions,
        appendVars,
        referenceFiles,
    )

    internal fun generateWithJvmNativeBundle(
        scoped: Declaration.Scoped,
        headerName: String,
        targetPackage: String,
        libraries: List<Options.Library> = emptyList(),
        useSystemLoadLibrary: Boolean = false,
        splitOutput: Boolean = false,
        variadicArgs: Map<String, Int> = emptyMap(),
        win32Mode: Boolean = false,
        dllMap: DllMap? = null,
        useInitMethod: Boolean = false,
        multiplatform: Boolean = false,
        callbackBindings: ValidatedCallbackBindings = ValidatedCallbackBindings.EMPTY,
        objcProtocolReceivers: Set<String> = emptySet(),
        objcTypedReturnProtocols: Set<String> = emptySet(),
        jvmNativeLibraries: List<Options.Library>,
        jvmNativeBundleIndex: KotlinJvmNativeBundleIndex,
        appendFunctions: Set<String> = emptySet(),
        appendVars: Set<String> = emptySet(),
        referenceFiles: List<KotlinSourceFile>? = null,
    ): List<KotlinSourceFile> {
        require(objcTypedReturnProtocols.isEmpty() || !multiplatform) {
            "--objc-typed-return-protocol is not supported with --multiplatform"
        }
        val appendRequested = appendFunctions.isNotEmpty() || appendVars.isNotEmpty()
        require(!appendRequested || splitOutput) { "--append-function/--append-var require splitOutput" }
        require(!appendRequested || !multiplatform) {
            "--append-function/--append-var are not supported for multiplatform generation"
        }
        require(!appendRequested || !useInitMethod) {
            "--append-function/--append-var are not supported with useInitMethod"
        }
        require(appendRequested || referenceFiles == null) { "referenceFiles require append options" }
        require(!appendRequested || referenceFiles != null) { "append options require referenceFiles" }
        if (appendRequested) validateAppendDeclarations(scoped, appendFunctions, appendVars)

        val className = sanitizeClassName(headerName)
        if (multiplatform) {
            val namePlan = KotlinKmpNamePlan.create(scoped, callbackBindings)
            val abiIndex = KotlinKmpAbiIndex.create(scoped)
            val jvmRecordLayouts = KotlinJvmRecordLayoutPlan.create(scoped)
            val androidRecordLayouts = AndroidRecordLayoutPlan.create(scoped)
            val callbackNames = KotlinIdentifierAllocator(namePlan.topLevelNames + namePlan.renderedRuntimeNames)
            val callbackModels = callbackBindings.callbacks.map { callback ->
                KotlinCallbackModel.from(callback, callbackNames)
            }
            val callbackModelsByCanonicalId = callbackModels.associateBy(KotlinCallbackModel::canonicalId)
            val directBindingModels = callbackBindings.directFunctionBindings.map { binding ->
                KotlinDirectFunctionBindingModel(
                    binding = binding,
                    preflightName = callbackNames.allocate(
                        "${binding.function.name()}CallbackBindingPreflight",
                        "callbackBindingPreflight",
                    ),
                )
            }
            return generateKmp(
                scoped,
                targetPackage,
                className,
                androidLibraryName(libraries, className),
                callbackModels,
                callbackModelsByCanonicalId,
                directBindingModels,
                callbackBindings,
                namePlan,
                jvmRecordLayouts,
                androidRecordLayouts,
                abiIndex,
                jvmNativeLibraries,
                jvmNativeBundleIndex,
                callbackNames,
            )
        }

        val toplevel = KotlinToplevelBuilder(
            targetPackage, className, headerName, libraries, useSystemLoadLibrary, splitOutput, variadicArgs,
            win32Mode, dllMap, useInitMethod, objcProtocolReceivers,
            objcTypedReturnProtocols,
            appendFunctions,
            appendVars,
        )
        scoped.accept(toplevel)
        val files = toplevel.getFiles().toMutableList().apply {
            if (toplevel.needsPlatformAvailability) add(PlatformAvailabilityTemplate.generate(targetPackage))
            if (toplevel.needsObjCRuntime) {
                // The typed-return carrier is conditional: default false keeps the exact legacy
                // ObjCRuntime.kt bytes; only an active typed protocol set adds it.
                add(ObjCRuntimeTemplate.generate(targetPackage, toplevel.needsObjCTypedReturnSupport))
                add(ObjCSubclassingTemplate.generate(targetPackage))
            }
        }
        val actualFiles = if (toplevel.needsPlatformAvailability) {
            files.map { it.withPlatformAvailabilityOptIn(targetPackage) }
        } else {
            files
        }
        if (appendRequested) {
            checkAppendSplitStability(
                referenceFiles!!, actualFiles, className, className.removeSuffix("_h"), targetPackage,
            )
        }
        return actualFiles
    }

    private fun generateKmp(
        scoped: Declaration.Scoped,
        targetPackage: String,
        className: String,
        androidLibraryName: String,
        callbackModels: List<KotlinCallbackModel>,
        callbackModelsByCanonicalId: Map<String, KotlinCallbackModel>,
        directBindingModels: List<KotlinDirectFunctionBindingModel>,
        callbackBindings: ValidatedCallbackBindings,
        namePlan: KotlinKmpNamePlan,
        jvmRecordLayouts: KotlinJvmRecordLayoutPlan,
        androidRecordLayouts: AndroidRecordLayoutPlan,
        abiIndex: KotlinKmpAbiIndex,
        jvmNativeLibraries: List<Options.Library>,
        jvmNativeBundleIndex: KotlinJvmNativeBundleIndex,
        privateNames: KotlinIdentifierAllocator,
    ): List<KotlinSourceFile> {
        val commonBuilder = KotlinKmpCommonBuilder(
            targetPackage,
            className,
            callbackModels,
            callbackModelsByCanonicalId,
            directBindingModels,
            callbackBindings,
            namePlan,
            abiIndex,
        ).also { scoped.accept(it) }
        val files = buildList {
            addAll(commonBuilder.getFiles())
            if (commonBuilder.needsPlatformAvailability) {
                add(PlatformAvailabilityTemplate.generate(targetPackage, sourceRoot = "commonMain/kotlin"))
            }
            KotlinKmpJvmBuilder(
                targetPackage,
                className,
                callbackModels,
                directBindingModels,
                namePlan,
                jvmRecordLayouts,
                abiIndex,
                jvmNativeLibraries,
                jvmNativeBundleIndex,
                privateNames,
            ).also { scoped.accept(it); addAll(it.getFiles()) }
            KotlinKmpAndroidBuilder(
                targetPackage,
                className,
                androidLibraryName,
                callbackModels,
                directBindingModels,
                namePlan,
                androidRecordLayouts,
                abiIndex,
            ).also { scoped.accept(it); addAll(it.getFiles()) }
            KotlinKmpNativeBuilder(
                targetPackage,
                className,
                callbackModels,
                directBindingModels,
                namePlan,
                abiIndex,
            ).also { scoped.accept(it); addAll(it.getFiles()) }
        }
        return if (commonBuilder.needsPlatformAvailability) {
            files.map { it.withPlatformAvailabilityOptIn(targetPackage) }
        } else {
            files
        }
    }

    /**
     * Generated declarations call one another (for example NSString convenience
     * overloads call their raw counterparts).  They must therefore opt in within
     * the generated implementation while retaining the marker on their public
     * declarations for consumers.
     */
    private fun KotlinSourceFile.withPlatformAvailabilityOptIn(targetPackage: String): KotlinSourceFile {
        if (className == "PlatformAvailability") return this
        val marker = if (targetPackage.isEmpty()) {
            "PlatformAvailability"
        } else {
            "$targetPackage.PlatformAvailability"
        }
        return copy(contents = "@file:OptIn($marker::class)\n\n$contents")
    }

    private fun sanitizeClassName(name: String): String =
        name.substringAfterLast('/')
            .substringAfterLast('\\')
            .replace(Regex("[^a-zA-Z0-9_]"), "_")
            .replace(Regex("^\\d+"), "_")

    private fun androidLibraryName(libraries: List<Options.Library>, className: String): String =
        when (libraries.size) {
            0 -> className.removeSuffix("_h")
            1 -> libraries.single().libSpec
            else -> error(
                "Android/JNA KMP generation requires zero or one library; found ${libraries.size}",
            )
        }
}
