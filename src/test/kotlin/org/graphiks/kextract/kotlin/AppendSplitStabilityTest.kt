package org.graphiks.kextract.kotlin

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.graphiks.kextract.kotlin.models.KotlinSourceFile

class AppendSplitStabilityTest : FreeSpec({
    fun file(
        pathPackage: String = "test",
        className: String,
        contents: String = "// baseline\n",
        subDirectory: String = "",
        sourceRoot: String = "",
    ) = KotlinSourceFile(pathPackage, className, contents, subDirectory, sourceRoot)

    fun check(reference: List<KotlinSourceFile>, actual: List<KotlinSourceFile>) =
        checkAppendSplitStability(reference, actual, "Sample_h", "Sample", "test")

    val root = file(className = "Sample_h")
    val positional = file(className = "SampleFunctions", subDirectory = "functions")
    val types = file(className = "SampleTypes", subDirectory = "types")
    val append = file(className = "SampleFunctionsAppend", subDirectory = "functions")

    "stability guard rejects a missing reference file" {
        shouldThrow<IllegalArgumentException> {
            check(listOf(root, positional), listOf(root))
        }.message shouldContain "test/functions/SampleFunctions.kt"
    }

    "stability guard rejects duplicate paths" {
        shouldThrow<IllegalArgumentException> {
            check(listOf(root, root), listOf(root))
        }.message shouldContain "test/Sample_h.kt"
        shouldThrow<IllegalArgumentException> {
            check(listOf(root), listOf(root, root))
        }.message shouldContain "test/Sample_h.kt"
    }

    "stability guard rejects changed root and positional files" {
        shouldThrow<IllegalArgumentException> {
            check(listOf(root, positional), listOf(root.copy(contents = "// changed\n"), positional))
        }.message shouldContain "test/Sample_h.kt"
        shouldThrow<IllegalArgumentException> {
            check(listOf(root, positional), listOf(root, positional.copy(contents = "// changed\n")))
        }.message shouldContain "test/functions/SampleFunctions.kt"
    }

    "stability guard allows name keyed content changes" {
        val reference = listOf(root, positional, types)
        val actual = listOf(root, positional, types.copy(contents = "// changed\n"))
        check(reference, actual)
        actual.map { it.getPath().toString() } shouldBe reference.map { it.getPath().toString() }
    }

    "stability guard allows only canonical append files" {
        check(
            listOf(root, positional),
            listOf(root, positional, append, append.copy(className = "SampleFunctionsAppend_1")),
        )
        shouldThrow<IllegalArgumentException> {
            check(
                listOf(root, positional),
                listOf(root, positional, positional.copy(className = "SampleFunctions_1")),
            )
        }.message shouldContain "test/functions/SampleFunctions_1.kt"
    }

    "stability guard rejects wrong append package root and directory" {
        shouldThrow<IllegalArgumentException> {
            check(
                listOf(root, positional),
                listOf(
                    root, positional,
                    file(pathPackage = "other", className = "SampleFunctionsAppend", subDirectory = "functions"),
                ),
            )
        }.message shouldContain "other/functions/SampleFunctionsAppend.kt"
        shouldThrow<IllegalArgumentException> {
            check(
                listOf(root, positional),
                listOf(
                    root, positional,
                    file(
                        className = "SampleFunctionsAppend",
                        subDirectory = "functions",
                        sourceRoot = "jvmMain/kotlin",
                    ),
                ),
            )
        }.message shouldContain "jvmMain/kotlin/test/functions/SampleFunctionsAppend.kt"
        shouldThrow<IllegalArgumentException> {
            check(
                listOf(root, positional),
                listOf(
                    root, positional,
                    file(className = "SampleFunctionsAppend", subDirectory = "types"),
                ),
            )
        }.message shouldContain "test/types/SampleFunctionsAppend.kt"
    }

    "stability guard rejects malformed append names" {
        listOf(
            "SampleFunctionsAppend_0",
            "SampleFunctionsAppend_01",
            "SampleFunctionsAppend_x",
            "SampleFunctionsAppendExtra",
        ).forEach { name ->
            shouldThrow<IllegalArgumentException> {
                check(
                    listOf(root, positional),
                    listOf(root, positional, file(className = name, subDirectory = "functions")),
                )
            }.message shouldContain "test/functions/$name.kt"
        }
    }

    "stability guard rejects additional positional files" {
        listOf("SampleFunctions_1", "SampleFunctions_01").forEach { name ->
            shouldThrow<IllegalArgumentException> {
                check(
                    listOf(root, positional),
                    listOf(root, positional, positional.copy(className = name)),
                )
            }.message shouldContain "test/functions/$name.kt"
        }
    }
})
