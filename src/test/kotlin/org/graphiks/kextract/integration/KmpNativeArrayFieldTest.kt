package org.graphiks.kextract.integration

import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.graphiks.kextract.pipeline.KextractTool
import org.graphiks.kextract.pipeline.Logger
import org.graphiks.kextract.pipeline.Options
import java.nio.file.Files

/**
 * wgpu.h (wgpu-packer) regression tests: constructs webgpu.h never exercised.
 *
 * Fixed-size array members (float red[2], float transform[12]) are exposed read-only
 * by the Kotlin/Native cinterop, so assignment-based accessors do not compile; the
 * accessors must copy bytes through the embedded storage instead. Primitive pointer
 * out-params (size_t * count) must reinterpret to the cinterop's var type, which the
 * cinterop derives from the C pointee, not from the parameter name.
 */
class KmpNativeArrayFieldTest : FreeSpec({

    fun generate(header: String, sourceSet: String): String {
        val input = Files.createTempFile("kextract-array", ".h")
        val output = Files.createTempDirectory("kextract-array-out")
        return try {
            input.toFile().writeText(header)
            KextractTool(Logger()).runGeneration(
                listOf(input.toString()),
                Options(
                    targetPackage = "sample.bindings",
                    outputDir = output.toString(),
                    multiplatform = true,
                ),
            ) shouldBe KextractTool.SUCCESS
            val root = output.resolve(sourceSet)
            Files.walk(root).use { paths ->
                paths.filter { it.fileName.toString().endsWith(".kt") }
                    .map { it.toFile().readText() }
                    .toList()
                    .joinToString("\n")
            }
        } finally {
            input.toFile().delete()
            output.toFile().deleteRecursively()
        }
    }

    val header = """
        // Self-sufficient fixture: no system includes. Their resolution varies per
        // platform parse environment (Linux CI recovered size_t to int, Windows CI
        // failed the generation), while what is under test is the derivation logic.
        typedef unsigned long long WGPUFlags;
        typedef WGPUFlags WGPUBufferUsage;
        typedef struct Chromaticity {
            float red[2];
        } Chromaticity;
        typedef struct Pose {
            float transform[12];
        } Pose;
        void probePose(Pose * pose);
        void probeCount(WGPUFlags * count);
        void probeOffsets(unsigned int const * dynamicOffsets);
        typedef WGPUFlags SubmissionToken;
        void probeToken(SubmissionToken const * token);
    """.trimIndent()

    val constantHeader = """
        typedef unsigned long long WGPUFlags;
        typedef WGPUFlags WGPUBufferUsage;
        static const WGPUBufferUsage WGPUBufferUsage_MapRead = 1;
        static const WGPUBufferUsage WGPUNativeBufferUsage_BlasInput = 1ULL << 32;
    """.trimIndent()

    "fixed-size array members are byte-copied in ByReference accessors, not assigned" {
        val source = generate(header, "nativeMain")
        source shouldNotContain "struct.red = "
        // The cinterop view of a fixed array member is already a pointer: no .ptr hop.
        source shouldContain "struct.red.reinterpret<ByteVar>()"
    }

    "fixed-size array members are byte-copied in toCValue, not assigned" {
        val source = generate(header, "nativeMain")
        source shouldNotContain "this.red = "
        source shouldContain "this.red.reinterpret<ByteVar>()"
    }

    "primitive pointer out-params reinterpret to the cinterop var type" {
        val source = generate(header, "nativeMain")
        val probeLine = source.lineSequence().first { it.contains("webgpu.native.probeCount") }
        probeLine shouldContain "reinterpret<ULongVar>"
        // The derivation must come from the C pointee, not the parameter name:
        // a renamed uint32_t const * derives UIntVar, a typedef'd uint64_t const * derives ULongVar.
        val offsetsLine = source.lineSequence().first { it.contains("webgpu.native.probeOffsets") }
        offsetsLine shouldContain "reinterpret<UIntVar>"
        val tokenLine = source.lineSequence().first { it.contains("webgpu.native.probeToken") }
        tokenLine shouldContain "reinterpret<ULongVar>"
    }

    "JVM and Android actuals byte-copy fixed-size array members, not pointer round-trips" {
        val jvm = generate(header, "jvmMain")
        // Scoped to the Pose ByReference block: system structs pulled in by the
        // standard includes legitimately use pointer accessors.
        val jvmLines = jvm.lineSequence().toList()
        val poseStart = jvmLines.indexOfFirst { it.contains(": Pose {") }
        val poseBlock = jvmLines
            .slice(poseStart until jvmLines.indexOfFirst { it.contains("class ByValue") && jvmLines.indexOf(it) > poseStart })
            .joinToString("\n")
        poseBlock shouldNotContain "mem.readPointer(0uL)"
        poseBlock shouldNotContain "mem.writePointer(value, 0uL)"
        poseBlock shouldContain "get() = NativeAddress(handle.rawValue + 0L)"
        poseBlock shouldContain "mem.writeBytes(bytes, 0u, 0uL, 48uL)"
        val android = generate(header, "androidMain")
        android shouldContain "get() = NativeAddress(handle.rawValue + 0L)"
        android shouldContain "mem.writeBytes(bytes, 0u, 0uL, 48uL)"
    }

    "flattened array members advance the layout offsets per element" {
        val jvm = generate(header, "jvmMain")
        // transform[12] of float at offset 0: elements at 0, 4, ..., 44 — never twice the same.
        jvm shouldContain "StructField(\"transform\", JvmDowncallEngine.FieldKind.FLOAT32, 0L)"
        jvm shouldContain "StructField(\"transform\", JvmDowncallEngine.FieldKind.FLOAT32, 44L)"
    }

    "integer suffixes do not defeat constant folding, and out-of-prefix constants are kept" {
        val source = generate(constantHeader, "commonMain")
        // 1ULL << 32 folds despite the suffix, and a constant declared with the
        // WGPUBufferUsage type but namespaced beyond its prefix is not dropped.
        val blasLine = source.lineSequence().first { it.contains("WGPUNativeBufferUsage_BlasInput") }
        blasLine shouldContain "4294967296uL"
        val mapReadLine = source.lineSequence().first { it.contains("WGPUBufferUsage_MapRead") }
        mapReadLine shouldContain "1uL"
        // The prefix constants must be emitted exactly once: the external route
        // shares the type with the prefix group and must not re-emit it.
        source.lineSequence().count { it.contains("const val WGPUBufferUsage_MapRead") } shouldBe 1
    }
})
