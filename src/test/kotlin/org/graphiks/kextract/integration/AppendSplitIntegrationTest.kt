package org.graphiks.kextract.integration

import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.graphiks.kextract.kotlin.KotlinGenerator
import org.graphiks.kextract.pipeline.KextractTool
import org.graphiks.kextract.pipeline.NameMangler
import java.nio.file.Files

class AppendSplitIntegrationTest : FreeSpec({
    fun generate(
        source: String,
        appendFunctions: Set<String> = emptySet(),
        appendVars: Set<String> = emptySet(),
    ): Map<String, String> {
        val tmp = Files.createTempFile("kextract_append_split_", ".h")
        return try {
            tmp.toFile().writeText(source)
            val parsed = KextractTool.parse(listOf(tmp.toString()))
            val mangled = NameMangler("Sample.h").scan(parsed)
            KotlinGenerator().generate(
                mangled, "Sample.h", "test",
                splitOutput = true,
                appendFunctions = appendFunctions,
                appendVars = appendVars,
            )
                .associate { it.getPath().toString() to it.contents }
        } finally {
            Files.deleteIfExists(tmp)
        }
    }

    fun golden(path: String): String =
        requireNotNull(object {}.javaClass.getResource("/append-split-golden/$path")).readText()

    fun normalizeGenerated(text: String): String =
        text.replace(Regex("[ \\t]+$", RegexOption.MULTILINE), "")
            .replace(Regex("\\n+$"), "\n")

    fun functions(start: Int, end: Int): String =
        (start until end).joinToString("\n") { "void f$it(void);" }

    "golden base output matches full paths and normalized bytes" {
        val source = "void f0(void);\nvoid f1(void);\nint global0;\nvoid f2(void);"
        generate(source).mapValues { normalizeGenerated(it.value) } shouldBe mapOf(
            "test/Sample_h.kt" to normalizeGenerated(golden("test/Sample_h.kt")),
            "test/functions/SampleFunctions.kt" to normalizeGenerated(golden("test/functions/SampleFunctions.kt")),
        )
    }

    "mid-sequence insertion moves the 300 boundary" {
        val baseline = generate(functions(0, 301))
        baseline.getValue("test/functions/SampleFunctions.kt") shouldContain "fun f299("
        baseline.getValue("test/functions/SampleFunctions_1.kt") shouldContain "fun f300("

        val inserted = functions(0, 150) + "\nvoid inserted(void);\n" + functions(150, 301)
        val shifted = generate(inserted)
        shifted.getValue("test/functions/SampleFunctions_1.kt") shouldContain "fun f299("
    }

    "append function preserves main files and supports reorder" {
        val baselineSource = functions(0, 301)
        val insertedSource = functions(0, 150) + "\nvoid inserted(void);\n" + functions(150, 301)
        val baseline = generate(baselineSource)
        val appended = generate(insertedSource, appendFunctions = setOf("inserted"))

        baseline.forEach { (path, contents) -> appended.getValue(path) shouldBe contents }
        (appended.keys - baseline.keys) shouldBe setOf("test/functions/SampleFunctionsAppend.kt")
        appended.getValue("test/functions/SampleFunctionsAppend.kt") shouldContain "fun inserted("

        val reordered = generate(baselineSource + "\nvoid inserted(void);", appendFunctions = setOf("inserted"))
        baseline.forEach { (path, contents) -> reordered.getValue(path) shouldBe contents }
    }

    "append var preserves main files and variable owner" {
        val baselineSource = functions(0, 300) + "\nint baselineGlobal;"
        val insertedSource = functions(0, 150) + "\nint insertedGlobal;\n" +
            functions(150, 300) + "\nint baselineGlobal;"
        val baseline = generate(baselineSource)
        baseline.getValue("test/functions/SampleFunctions_1.kt") shouldContain "var baselineGlobal:"

        val appended = generate(insertedSource, appendVars = setOf("insertedGlobal"))
        baseline.forEach { (path, contents) -> appended.getValue(path) shouldBe contents }
        (appended.keys - baseline.keys) shouldBe setOf("test/functions/SampleFunctionsAppend.kt")
        appended.getValue("test/functions/SampleFunctionsAppend.kt") shouldContain "var insertedGlobal:"
    }

    "append pool preserves global order and overflows after 300" {
        val names = (0 until 301).map { "appended$it" }
        val source = "void mainFunction(void);\n" + names.joinToString("\n") { "void $it(void);" }
        val files = generate(source, appendFunctions = names.toSet())

        files.keys shouldBe setOf(
            "test/Sample_h.kt",
            "test/functions/SampleFunctions.kt",
            "test/functions/SampleFunctionsAppend.kt",
            "test/functions/SampleFunctionsAppend_1.kt",
        )
        files.getValue("test/functions/SampleFunctions.kt") shouldContain "fun mainFunction("
        val emittedFirst = Regex("(?m)^fun (appended\\d+)\\(")
            .findAll(files.getValue("test/functions/SampleFunctionsAppend.kt"))
            .map { it.groupValues[1] }.toList()
        val emittedSecond = Regex("(?m)^fun (appended\\d+)\\(")
            .findAll(files.getValue("test/functions/SampleFunctionsAppend_1.kt"))
            .map { it.groupValues[1] }.toList()
        emittedFirst shouldBe names.subList(0, 300)
        emittedSecond shouldBe names.subList(300, 301)
    }

    "append pool ignores reversed sets and mixes functions and variables" {
        val declarations = listOf(
            "void appendedFunction0(void);",
            "int appendedGlobal0;",
            "void appendedFunction1(void);",
            "int appendedGlobal1;",
        )
        val files = generate(
            "void mainFunction(void);\n" + declarations.joinToString("\n"),
            appendFunctions = linkedSetOf("appendedFunction1", "appendedFunction0"),
            appendVars = linkedSetOf("appendedGlobal1", "appendedGlobal0"),
        )
        val appended = files.getValue("test/functions/SampleFunctionsAppend.kt")
        Regex("(?m)^(?:fun|var) (appended(?:Function|Global)\\d+)").findAll(appended)
            .map { it.groupValues[1] }.toList() shouldBe listOf(
                "appendedFunction0", "appendedGlobal0", "appendedFunction1", "appendedGlobal1",
            )
        files.getValue("test/functions/SampleFunctions.kt") shouldContain "fun mainFunction("
    }
})
