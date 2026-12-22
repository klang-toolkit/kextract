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
        #include <stddef.h>
        #include <stdint.h>
        typedef struct Chromaticity {
            float red[2];
        } Chromaticity;
        typedef struct Pose {
            float transform[12];
        } Pose;
        void probePose(Pose * pose);
        void probeCount(size_t * count);
        void probeOffsets(uint32_t const * dynamicOffsets);
        typedef uint64_t SubmissionToken;
        void probeToken(SubmissionToken const * token);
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
})
