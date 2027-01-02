package org.graphiks.kextract

import io.kotest.core.annotation.EnabledIf
import io.kotest.core.annotation.MacCondition
import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.maps.shouldContainKey
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.graphiks.kextract.kotlin.KotlinGenerator
import org.graphiks.kextract.pipeline.KextractTool
import org.graphiks.kextract.pipeline.NameMangler
import java.io.File
import java.nio.file.Files

@EnabledIf(MacCondition::class)
class ObjCNullabilityTest : FreeSpec({
    fun parse(source: String): List<Declaration> {
        val tmp = Files.createTempFile("kextract_nullability_", ".h")
        return try {
            tmp.toFile().writeText(source)
            KextractTool.parse(listOf(tmp.toString()), "-x", "objective-c").members()
        } finally {
            Files.deleteIfExists(tmp)
        }
    }

    fun generate(source: String): String {
        val tmp = Files.createTempFile("kextract_nullability_", ".h")
        return try {
            tmp.toFile().writeText(source)
            val headerName = tmp.fileName.toString()
            val parsed = KextractTool.parse(listOf(tmp.toString()), "-x", "objective-c")
            val mangled = NameMangler(headerName).scan(parsed)
            KotlinGenerator().generate(mangled, headerName, "test")
                .joinToString("\n") { it.contents }
        } finally {
            Files.deleteIfExists(tmp)
        }
    }

    fun macosSdkPath(): String {
        val process = ProcessBuilder("xcrun", "--sdk", "macosx", "--show-sdk-path")
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.bufferedReader().use { it.readText().trim() }
        check(process.waitFor() == 0) { "xcrun failed to locate the macOS SDK: $output" }
        return output
    }

    fun clangBuiltinIncludeDir(): String {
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

    fun metalProtocol(header: String, name: String): Declaration.ObjCProtocol {
        val sdk = macosSdkPath()
        return KextractTool.parse(
            listOf("$sdk/System/Library/Frameworks/Metal.framework/Headers/$header"),
            "-x", "objective-c",
            "-I", clangBuiltinIncludeDir(),
            "-F$sdk/System/Library/Frameworks",
            "-isysroot", sdk,
        ).members().filterIsInstance<Declaration.ObjCProtocol>()
            .single { it.name() == name }
    }

    "Parser: explicit ownership attributes" - {
        "ns_returns attributes are captured" {
            val protocol = parse(
                """
                @protocol KxOwnership
                - (id)retainedValue __attribute__((ns_returns_retained));
                - (id)notRetainedValue __attribute__((ns_returns_not_retained));
                - (id)autoreleasedValue __attribute__((ns_returns_autoreleased));
                @end
                """.trimIndent(),
            ).filterIsInstance<Declaration.ObjCProtocol>()
                .single { it.name() == "KxOwnership" }
            val methods = protocol.methods().associateBy { it.selector() }

            methods.getValue("retainedValue")
                .getAttribute<Declaration.ClangAttributes>()!!
                .attributes shouldContainKey "NSReturnsRetained"
            methods.getValue("notRetainedValue")
                .getAttribute<Declaration.ClangAttributes>()!!
                .attributes shouldContainKey "NSReturnsNotRetained"
            methods.getValue("autoreleasedValue")
                .getAttribute<Declaration.ClangAttributes>()!!
                .attributes shouldContainKey "NSReturnsAutoreleased"
        }
    }

    "Parser: Objective-C nullability" - {
        "explicit nullability declarations" {
            val protocol = parse(
                """
                @protocol KxNullability
                - (_Nullable id)nullableValue;
                - (_Nonnull id)nonnullValue;
                - (_Null_unspecified id)unspecifiedValue;
                @property (readonly) _Nullable id nullableProperty;
                @property (readonly) _Nonnull id nonnullProperty;
                @property (readonly) _Null_unspecified id unspecifiedProperty;
                @end
                """.trimIndent(),
            ).filterIsInstance<Declaration.ObjCProtocol>()
                .single { it.name() == "KxNullability" }
            val methods = protocol.methods().associateBy { it.selector() }
            val properties = protocol.properties().associateBy { it.name() }

            methods.getValue("nullableValue").returnNullability() shouldBe
                Declaration.ObjCNullability.NULLABLE
            methods.getValue("nonnullValue").returnNullability() shouldBe
                Declaration.ObjCNullability.NON_NULL
            methods.getValue("unspecifiedValue").returnNullability() shouldBe
                Declaration.ObjCNullability.UNSPECIFIED
            properties.getValue("nullableProperty").typeNullability() shouldBe
                Declaration.ObjCNullability.NULLABLE
            properties.getValue("nonnullProperty").typeNullability() shouldBe
                Declaration.ObjCNullability.NON_NULL
            properties.getValue("unspecifiedProperty").typeNullability() shouldBe
                Declaration.ObjCNullability.UNSPECIFIED
        }

        "unannotated declarations retain the raw invalid characterization" {
            val protocol = parse(
                """
                @protocol KxUnannotatedNullability
                - (id)unannotatedValue;
                @property (readonly) id unannotatedProperty;
                @end
                """.trimIndent(),
            ).filterIsInstance<Declaration.ObjCProtocol>()
                .single { it.name() == "KxUnannotatedNullability" }

            protocol.methods().single { it.selector() == "unannotatedValue" }
                .returnNullability() shouldBe Declaration.ObjCNullability.INVALID
            protocol.properties().single { it.name() == "unannotatedProperty" }
                .typeNullability() shouldBe Declaration.ObjCNullability.INVALID
        }

        "assume_nonnull region" {
            val protocol = parse(
                """
                _Pragma("clang assume_nonnull begin")
                @protocol KxAuditedNullability
                - (id)auditedValue;
                @property (readonly) id auditedProperty;
                @end
                _Pragma("clang assume_nonnull end")
                """.trimIndent(),
            ).filterIsInstance<Declaration.ObjCProtocol>()
                .single { it.name() == "KxAuditedNullability" }

            protocol.methods().single { it.selector() == "auditedValue" }
                .returnNullability() shouldBe Declaration.ObjCNullability.NON_NULL
            protocol.properties().single { it.name() == "auditedProperty" }
                .typeNullability() shouldBe Declaration.ObjCNullability.NON_NULL
        }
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

    "Parser: real Metal nullability" - {
        "newFunctionWithName is nullable" {
            val method = metalProtocol("MTLLibrary.h", "MTLLibrary")
                .methods().single { it.selector() == "newFunctionWithName:" }
            println("SPIKE newFunctionWithName=${method.returnNullability()}")
            method.returnNullability() shouldBe Declaration.ObjCNullability.NULLABLE
        }

        "newCommandQueue is nullable" {
            val method = metalProtocol("MTLDevice.h", "MTLDevice")
                .methods().single { it.selector() == "newCommandQueue" }
            println("SPIKE newCommandQueue=${method.returnNullability()}")
            method.returnNullability() shouldBe Declaration.ObjCNullability.NULLABLE
        }

        "device is the nonnull control" {
            val property = metalProtocol("MTLLibrary.h", "MTLLibrary")
                .properties().single { it.name() == "device" }
            println("SPIKE device=${property.typeNullability()}")
            property.typeNullability() shouldBe Declaration.ObjCNullability.NON_NULL
        }
    }

    "Parser: attributed type mapping" - {
        val source = """
            @interface NSObject
            @end
            @interface NSString : NSObject
            @end
            @interface KxAttributedMapping
            - (_Nullable id)nullableId;
            - (NSString * _Nullable)greeting;
            - (void)setTitle:(NSString * _Nonnull)title;
            @property (readonly) NSString * _Nullable label;
            @end
        """.trimIndent()

        "annotated declarations keep mappings and spellings" {
            val declaration = parse(source)
                .filterIsInstance<Declaration.ObjCClass>()
                .single { it.name() == "KxAttributedMapping" }
            val methods = declaration.methods().associateBy { it.selector() }
            val properties = declaration.properties().associateBy { it.name() }

            methods.getValue("nullableId").returnType().isErroneous() shouldBe false
            methods.getValue("nullableId").returnTypeSpelling() shouldBe "id"
            methods.getValue("greeting").returnType().isErroneous() shouldBe false
            methods.getValue("greeting").returnTypeSpelling() shouldBe "NSString *"
            methods.getValue("setTitle:").parameters().single().type().isErroneous() shouldBe false
            properties.getValue("label").type().isErroneous() shouldBe false
            properties.getValue("label").typeSpelling() shouldBe "NSString *"
        }

        "annotated NSString declarations keep convenience overloads" {
            val src = generate(source)
            src shouldContain "fun greeting(): MemorySegment"
            src shouldContain "fun greetingAsString(): String = ObjCRuntime.toJavaString(greeting())"
            src shouldContain "fun setTitle(title: String)"
            src shouldContain "ObjCRuntime.newNSString(Arena.global(), title)"
            src shouldContain "fun labelAsString(): String = ObjCRuntime.toJavaString(label())"
        }
    }
})
