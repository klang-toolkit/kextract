package org.graphiks.kextract.pipeline

import com.github.ajalt.clikt.core.main
import org.graphiks.kextract.Declaration
import org.graphiks.kextract.Position
import org.graphiks.kextract.kotlin.KotlinGenerator
import org.junit.jupiter.api.Assumptions
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.PrintWriter
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class CommandLineTest {
    @TempDir
    private lateinit var tempDir: Path

    @Test
    fun `test parse with no @files`() {
        val result = CommandLine.parse(listOf("-I", "/include", "-DDEBUG"))
        assertEquals(listOf("-I", "/include", "-DDEBUG"), result)
    }

    @Test
    fun `test parse with @file`() {
        val tempFile = tempDir.resolve("test.args")
        Files.write(tempFile, listOf("-I", "/include", "-DDEBUG"))
        
        val result = CommandLine.parse(listOf("@${tempFile}"))
        assertEquals(listOf("-I", "/include", "-DDEBUG"), result)
    }

    @Test
    fun `test parse with @@ escape`() {
        val result = CommandLine.parse(listOf("@@file"))
        assertEquals(listOf("@file"), result)
    }

    @Test
    fun `test parse with multiple @files`() {
        val file1 = tempDir.resolve("file1.args")
        val file2 = tempDir.resolve("file2.args")
        Files.write(file1, listOf("-I", "/include"))
        Files.write(file2, listOf("-DDEBUG"))
        
        val result = CommandLine.parse(listOf("@${file1}", "@${file2}"))
        assertEquals(listOf("-I", "/include", "-DDEBUG"), result)
    }

    @Test
    fun `test parse with non-existent file throws IOException`() {
        assertThrows(IOException::class.java) {
            CommandLine.parse(listOf("@/nonexistent/file.args"))
        }
    }

    @Test
    fun `test Tokenizer with simple tokens`() {
        val input = "token1 token2 token3"
        val tokenizer = CommandLine.Tokenizer(input.reader())
        
        val tokens = mutableListOf<String>()
        var token: String?
        while (tokenizer.nextToken().also { token = it } != null) {
            tokens.add(token!!)
        }
        
        assertEquals(listOf("token1", "token2", "token3"), tokens)
    }

    @Test
    fun `test Tokenizer with quoted strings`() {
        val input = "'token 1' \"token 2\" token3"
        val tokenizer = CommandLine.Tokenizer(input.reader())
        
        val tokens = mutableListOf<String>()
        var token: String?
        while (tokenizer.nextToken().also { token = it } != null) {
            tokens.add(token!!)
        }
        
        assertEquals(listOf("token 1", "token 2", "token3"), tokens)
    }

    @Test
    fun `test Tokenizer with escaped quotes`() {
        val input = "'token \\'with quote\\''"
        val tokenizer = CommandLine.Tokenizer(input.reader())
        
        val token = tokenizer.nextToken()
        assertNotNull(token)
        assertContains(token, "with quote")
    }

    @Test
    fun `test Tokenizer with backslashes`() {
        val input = "'token\\\\with\\\\backslashes'"
        val tokenizer = CommandLine.Tokenizer(input.reader())
        
        val token = tokenizer.nextToken()
        assertNotNull(token)
        assertEquals("token\\with\\backslashes", token)
    }

    @Test
    fun `test Tokenizer with escape sequences`() {
        val input = "'token\\nwith\\tescapes'"
        val tokenizer = CommandLine.Tokenizer(input.reader())
        
        val token = tokenizer.nextToken()
        assertNotNull(token)
        assertContains(token, "\n")
        assertContains(token, "\t")
    }

    @Test
    fun `test Tokenizer with comments`() {
        val input = "token1 # this is a comment\ntoken2"
        val tokenizer = CommandLine.Tokenizer(input.reader())
        
        val tokens = mutableListOf<String>()
        var token: String?
        while (tokenizer.nextToken().also { token = it } != null) {
            tokens.add(token!!)
        }
        
        assertEquals(listOf("token1", "token2"), tokens)
    }

    @Test
    fun `test parse with empty args`() {
        val result = CommandLine.parse(emptyList<String>())
        assertEquals(emptyList<String>(), result)
    }

    @Test
    fun `test parse with null envVariable`() {
        val result = CommandLine.parse(null, listOf("arg1", "arg2"))
        assertEquals(listOf("arg1", "arg2"), result)
    }

    @Test
    fun `test parse with empty envVariable`() {
        val result = CommandLine.parse("", listOf("arg1", "arg2"))
        assertEquals(listOf("arg1", "arg2"), result)
    }

    @Test
    fun `test UnmatchedQuoteException`() {
        val exception = CommandLine.UnmatchedQuoteException("TEST_VAR")
        assertContains(exception.message ?: "", "Unmatched quote")
        assertContains(exception.message ?: "", "TEST_VAR")
    }

    @Test
    fun `callback bindings option loads metadata and runs the generation pipeline`() {
        val header = tempDir.resolve("cli-callback.h").also {
            Files.writeString(
                it,
                """
                    typedef void (*CliCallback)(void * userdata);
                    void setCliCallback(CliCallback callback, void * userdata);
                """.trimIndent(),
            )
        }
        val bindings = tempDir.resolve("cli-callbacks.yml").also {
            Files.writeString(
                it,
                """
                    directFunctionBindings:
                      - function: function:setCliCallback
                        callbackParameter: callback
                        callbackType: typedef:CliCallback
                        routingUserdataParameter: userdata
                """.trimIndent(),
            )
        }
        val output = tempDir.resolve("generated")
        val logger = Logger(
            PrintWriter(ByteArrayOutputStream(), true),
            PrintWriter(ByteArrayOutputStream(), true),
        )

        KextractCommand(logger).main(
            listOf(
                "--multiplatform",
                "--callback-bindings", bindings.toString(),
                "--output", output.toString(),
                header.toString(),
            ),
        )

        Files.walk(output).use { files ->
            assertTrue(files.anyMatch { Files.isRegularFile(it) })
        }
    }

    @Test
    fun `callback bindings require multiplatform generation`() {
        val header = tempDir.resolve("cli-callback-gate.h").also {
            Files.writeString(it, "typedef void (*CliCallbackGate)(void);")
        }
        val bindings = tempDir.resolve("cli-callback-gate.yml").also {
            Files.writeString(it, "{}")
        }
        val output = tempDir.resolve("generated-without-multiplatform")
        val logger = Logger(
            PrintWriter(ByteArrayOutputStream(), true),
            PrintWriter(ByteArrayOutputStream(), true),
        )

        val failure = assertFailsWith<IllegalArgumentException> {
            KextractCommand(logger).main(
                listOf(
                    "--callback-bindings", bindings.toString(),
                    "--output", output.toString(),
                    header.toString(),
                ),
            )
        }

        assertEquals("--callback-bindings requires --multiplatform", failure.message)
    }

    @Test
    fun `JVM native library override is parsed independently from the platform library`() {
        val header = tempDir.resolve("cli-jvm.h").also {
            Files.writeString(it, "void cli_jvm_call(void);")
        }
        val output = tempDir.resolve("generated-jvm-override")
        val logger = Logger(
            PrintWriter(ByteArrayOutputStream(), true),
            PrintWriter(ByteArrayOutputStream(), true),
        )

        KextractCommand(logger).main(
            listOf(
                "--multiplatform",
                "--library", "platform_name",
                "--jvm-native-library", "jvm_name",
                "--output", output.toString(),
                header.toString(),
            ),
        )

        val jvm = output.resolve("jvmMain/kotlin/cli_jvm_hJvm.kt").toFile().readText()
        assertContains(jvm, "System.loadLibrary(\"jvm_name\")")
        assertFalse(jvm.contains("System.loadLibrary(\"platform_name\")"))
    }

    @Test
    fun `append options route repeated functions and vars with active includes`() {
        val header = tempDir.resolve("cli-append.h").also {
            Files.writeString(
                it,
                """
                    void visible(void);
                    void inserted(void);
                    void insertedSecond(void);
                    int insertedGlobal;
                    int insertedGlobalSecond;
                """.trimIndent(),
            )
        }
        val output = tempDir.resolve("generated-append")
        val logger = Logger(
            PrintWriter(ByteArrayOutputStream(), true),
            PrintWriter(ByteArrayOutputStream(), true),
        )

        KextractCommand(logger).main(
            listOf(
                "--split-output",
                "--target-package", "org.graphiks.kffi.objc",
                "--include-function", "visible",
                "--include-function", "inserted",
                "--include-function", "insertedSecond",
                "--include-var", "insertedGlobal",
                "--include-var", "insertedGlobalSecond",
                "--append-function", "insertedSecond",
                "--append-function", "inserted",
                "--append-var", "insertedGlobalSecond",
                "--append-var", "insertedGlobal",
                "--output", output.toString(),
                header.toString(),
            ),
        )

        val appendFile = output.resolve("org/graphiks/kffi/objc/functions/cli_appendFunctionsAppend.kt")
        assertTrue(Files.isRegularFile(appendFile), "expected append file $appendFile")
        val appendOrder = Regex("(?m)^(?:fun|var) (inserted[A-Za-z]*)")
            .findAll(Files.readString(appendFile))
            .map { it.groupValues[1] }
            .toList()
        assertEquals(
            listOf("inserted", "insertedSecond", "insertedGlobal", "insertedGlobalSecond"),
            appendOrder,
        )

        val mainContents = Files.readString(
            output.resolve("org/graphiks/kffi/objc/functions/cli_appendFunctions.kt")
        )
        assertContains(mainContents, "visible")
        listOf("inserted", "insertedSecond", "insertedGlobal", "insertedGlobalSecond").forEach { name ->
            assertFalse(mainContents.contains(name), "main file must not contain append name $name")
        }
    }

    @Test
    fun `objc typed return protocol option is repeatable and accepted`() {
        val header = tempDir.resolve("cli-typed-returns.h").also {
            Files.writeString(it, "void cli_typed_return_probe(void);")
        }
        val flagOnOutput = tempDir.resolve("generated-typed-returns-on")
        val flagOffOutput = tempDir.resolve("generated-typed-returns-off")

        // Both occurrences are accepted; unknown protocol names are no-ops at this stage.
        KextractCommand(
            Logger(PrintWriter(ByteArrayOutputStream(), true), PrintWriter(ByteArrayOutputStream(), true)),
        ).main(
            listOf(
                "--objc-typed-return-protocol", "KxA",
                "--objc-typed-return-protocol", "KxB",
                "--output", flagOnOutput.toString(),
                header.toString(),
            ),
        )
        KextractCommand(
            Logger(PrintWriter(ByteArrayOutputStream(), true), PrintWriter(ByteArrayOutputStream(), true)),
        ).main(
            listOf(
                "--output", flagOffOutput.toString(),
                header.toString(),
            ),
        )

        fun snapshot(root: Path): Map<String, String> {
            val result = mutableMapOf<String, String>()
            Files.walk(root).use { paths ->
                paths.filter { Files.isRegularFile(it) }.forEach { path ->
                    result[root.relativize(path).toString()] = Files.readString(path)
                }
            }
            return result
        }

        val flagOn = snapshot(flagOnOutput)
        val flagOff = snapshot(flagOffOutput)
        assertTrue(flagOn.isNotEmpty(), "expected generated output for the probe header")
        assertTrue(
            flagOn.values.any { it.contains("cli_typed_return_probe") },
            "expected the probe function in the generated output",
        )
        assertEquals(
            flagOff,
            flagOn,
            "unknown typed-return protocol names must be accepted no-ops (output identical to flag-off)",
        )
    }

    @Test
    fun `objc typed return protocol is rejected with multiplatform`() {
        val header = tempDir.resolve("cli-typed-returns-kmp.h").also {
            Files.writeString(it, "void cli_typed_return_kmp_probe(void);")
        }
        val output = tempDir.resolve("generated-typed-returns-kmp")
        val logger = Logger(
            PrintWriter(ByteArrayOutputStream(), true),
            PrintWriter(ByteArrayOutputStream(), true),
        )

        val failure = assertFailsWith<IllegalArgumentException> {
            KextractCommand(logger).main(
                listOf(
                    "--multiplatform",
                    "--objc-typed-return-protocol", "KxA",
                    "--output", output.toString(),
                    header.toString(),
                ),
            )
        }

        assertEquals("--objc-typed-return-protocol is not supported with --multiplatform", failure.message)
    }

    @Test
    fun `typed return protocols are rejected for multiplatform generation`() {
        val failure = assertFailsWith<IllegalArgumentException> {
            KotlinGenerator().generate(
                Declaration.toplevel(Position.NO_POSITION),
                "typed_returns_probe.h",
                "test",
                multiplatform = true,
                objcTypedReturnProtocols = setOf("KxA"),
            )
        }

        assertEquals("--objc-typed-return-protocol is not supported with --multiplatform", failure.message)
    }

    @Test
    fun `objc typed return protocols are repeatable and both protocols are actually typed end-to-end`() {
        // --objc only adds the Objective-C clang args on macOS (KextractCommand's own
        // isMacOSX gate), so this end-to-end ObjC invocation is macOS-only.
        Assumptions.assumeTrue(
            System.getProperty("os.name") == "Mac OS X",
            "Objective-C CLI generation requires macOS",
        )
        val header = tempDir.resolve("cli-typed-e2e.h").also {
            Files.writeString(
                it,
                """
                    @protocol KxProvider
                    - (long)value;
                    @end
                    @protocol KxOther
                    - (long)other;
                    @end
                    @protocol KxConsumer
                    - (id<KxProvider>)provider;
                    - (id<KxOther>)other;
                    @end
                    @interface KxCliHost <KxConsumer>
                    @end
                """.trimIndent(),
            )
        }
        val output = tempDir.resolve("generated-typed-e2e")
        val logger = Logger(
            PrintWriter(ByteArrayOutputStream(), true),
            PrintWriter(ByteArrayOutputStream(), true),
        )

        // Both repeated flags must take effect: this completes the CLI repeatability proof
        // deferred from Task 3 now that typed emission actually exists.
        KextractCommand(logger).main(
            listOf(
                "--objc",
                "--target-package", "test",
                "--objc-protocol-receiver", "KxProvider",
                "--objc-protocol-receiver", "KxOther",
                "--objc-typed-return-protocol", "KxProvider",
                "--objc-typed-return-protocol", "KxOther",
                "--output", output.toString(),
                header.toString(),
            ),
        )

        val generated = Files.walk(output).use { paths ->
            paths.filter { Files.isRegularFile(it) && it.toString().endsWith(".kt") }
                .sorted()
                .map { Files.readString(it) }
                .toList()
        }
        assertTrue(generated.isNotEmpty(), "expected generated output for the ObjC probe header")
        val all = generated.joinToString("\n")
        // Small failure messages: embedding the whole generated output in an assertion message
        // disturbs the following parse's libclang PCH save in the same worker (one-shot
        // TranslationUnitSaveException flake), so assert via contains() with a clue.
        // Both direct protocol returns are typed (unannotated id<P> maps to P?).
        assertTrue(all.contains("fun provider(): KxProvider?"), "KxProvider return typed via repeated flag")
        assertTrue(all.contains("fun other(): KxOther?"), "KxOther return typed via repeated flag")
        // The requirement extensions on the adopting class are typed as well.
        assertTrue(all.contains("fun KxCliHost.provider(): KxProvider?"), "KxCliHost requirement extension typed")
        assertTrue(all.contains("fun KxCliHost.other(): KxOther?"), "KxCliHost other requirement extension typed")
        // The conditional carrier and both per-protocol explicit unwraps are emitted.
        assertTrue(all.contains("internal interface ObjCTypedReturnReceiver {"), "conditional carrier emitted")
        assertTrue(all.contains("fun KxProvider.asMemorySegment(): MemorySegment ="), "KxProvider unwrap emitted")
        assertTrue(all.contains("fun KxOther.asMemorySegment(): MemorySegment ="), "KxOther unwrap emitted")
    }
}
