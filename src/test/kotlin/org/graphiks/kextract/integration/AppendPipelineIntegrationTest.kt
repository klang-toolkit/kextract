package org.graphiks.kextract.integration

import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.graphiks.kextract.Declaration
import org.graphiks.kextract.Position
import org.graphiks.kextract.Type
import org.graphiks.kextract.pipeline.DuplicateFilter
import org.graphiks.kextract.pipeline.IncludeFilter
import org.graphiks.kextract.pipeline.IncludeHelper
import org.graphiks.kextract.pipeline.KextractTool
import org.graphiks.kextract.pipeline.Logger
import org.graphiks.kextract.pipeline.MissingDepChecker
import org.graphiks.kextract.pipeline.NameMangler
import org.graphiks.kextract.pipeline.Options
import org.graphiks.kextract.pipeline.Parser
import org.graphiks.kextract.pipeline.UnsupportedFilter
import org.graphiks.kextract.pipeline.withoutAppendMembers
import java.io.ByteArrayOutputStream
import java.io.PrintWriter
import java.nio.file.Files
import java.nio.file.Path
import java.util.Collections
import java.util.IdentityHashMap

private data class PipelineResult(
    val exit: Int,
    val inputDir: Path,
    val outputDir: Path,
    val errors: String,
    val options: Options,
)

private fun <T> identitySet(): MutableSet<T> =
    Collections.newSetFromMap(IdentityHashMap<T, Boolean>())

private fun isSkip(declaration: Declaration): Boolean {
    val skipClass = Class.forName("org.graphiks.kextract.DeclarationImpl\$Skip")
    val instance = skipClass.getDeclaredField("INSTANCE").get(null)
    return skipClass.getDeclaredMethod("isPresent", Declaration::class.java)
        .invoke(instance, declaration) as Boolean
}

private fun javaNames(declaration: Declaration): List<String>? {
    val attribute = declaration.attributes().firstOrNull {
        it.javaClass.simpleName == "JavaName"
    } ?: return null
    @Suppress("UNCHECKED_CAST")
    return attribute.javaClass.getDeclaredMethod("getNames").invoke(attribute) as List<String>
}

private fun addJavaName(declaration: Declaration, names: List<String>) {
    val javaNameClass = Class.forName("org.graphiks.kextract.DeclarationImpl\$JavaName")
    val attribute = javaNameClass.getDeclaredConstructor(List::class.java)
        .newInstance(names) as Declaration.Attribute
    declaration.addAttribute(attribute)
}

private fun attributeValue(attribute: Declaration.Attribute, getter: String): Any? =
    attribute.javaClass.getDeclaredMethod(getter).invoke(attribute)

private class IdentityGraph(root: Declaration.Scoped) {
    val declarations: MutableSet<Declaration> = identitySet()
    val types: MutableSet<Type> = identitySet()
    val declaredTypes = mutableListOf<Type.Declared>()

    init {
        walkDeclaration(root)
    }

    private fun walkDeclaration(declaration: Declaration) {
        if (!declarations.add(declaration)) return
        when (declaration) {
            is Declaration.Scoped -> declaration.members().forEach(::walkDeclaration)
            is Declaration.Function -> {
                walkType(declaration.type())
                declaration.parameters().forEach(::walkDeclaration)
            }
            is Declaration.Variable -> walkType(declaration.type())
            is Declaration.Typedef -> walkType(declaration.type())
            is Declaration.Constant -> walkType(declaration.type())
            is Declaration.ObjCClass -> {
                declaration.methods().forEach(::walkDeclaration)
                declaration.properties().forEach(::walkDeclaration)
                declaration.ivars().forEach(::walkDeclaration)
            }
            is Declaration.ObjCProtocol -> {
                declaration.methods().forEach(::walkDeclaration)
                declaration.properties().forEach(::walkDeclaration)
            }
            is Declaration.ObjCCategory -> {
                declaration.methods().forEach(::walkDeclaration)
                declaration.properties().forEach(::walkDeclaration)
            }
            is Declaration.ObjCMethod -> {
                walkType(declaration.returnType())
                declaration.parameters().forEach(::walkDeclaration)
            }
            is Declaration.ObjCProperty -> walkType(declaration.type())
        }
        declaration.attributes().forEach { attribute ->
            when (attribute.javaClass.simpleName) {
                "ClangEnumType" -> walkType(attributeValue(attribute, "getType") as Type)
                "TypedefEnumScoped" -> walkDeclaration(
                    attributeValue(attribute, "getEnumScoped") as Declaration.Scoped,
                )
                "NestedDeclarations" -> {
                    val nested = attributeValue(attribute, "getNestedDeclarations") as List<*>
                    nested.forEach { walkDeclaration(it as Declaration.Scoped) }
                }
            }
        }
    }

    private fun walkType(type: Type) {
        if (!types.add(type)) return
        when (type) {
            is Type.Declared -> {
                declaredTypes += type
                walkDeclaration(type.tree())
            }
            is Type.Delegated -> walkType(type.type())
            is Type.Array -> walkType(type.elementType())
            is Type.Function -> {
                walkType(type.returnType())
                type.argumentTypes().forEach(::walkType)
            }
        }
    }
}

private fun fingerprint(root: Declaration.Scoped): List<List<Any?>> {
    fun visit(declaration: Declaration): List<List<Any?>> = buildList<List<Any?>> {
        add(
            listOf<Any?>(
                declaration.name(),
                isSkip(declaration),
                javaNames(declaration),
            ),
        )
        when (declaration) {
            is Declaration.Scoped -> declaration.members().forEach { addAll(visit(it)) }
            is Declaration.Function -> declaration.parameters().forEach { addAll(visit(it)) }
            is Declaration.ObjCClass -> {
                declaration.methods().forEach { addAll(visit(it)) }
                declaration.properties().forEach { addAll(visit(it)) }
                declaration.ivars().forEach { addAll(visit(it)) }
            }
            is Declaration.ObjCProtocol -> {
                declaration.methods().forEach { addAll(visit(it)) }
                declaration.properties().forEach { addAll(visit(it)) }
            }
            is Declaration.ObjCCategory -> {
                declaration.methods().forEach { addAll(visit(it)) }
                declaration.properties().forEach { addAll(visit(it)) }
            }
            is Declaration.ObjCMethod -> declaration.parameters().forEach { addAll(visit(it)) }
        }
        declaration.attributes().forEach { attribute ->
            when (attribute.javaClass.simpleName) {
                "TypedefEnumScoped" -> addAll(
                    visit(attributeValue(attribute, "getEnumScoped") as Declaration.Scoped),
                )
                "NestedDeclarations" -> {
                    val nested = attributeValue(attribute, "getNestedDeclarations") as List<*>
                    nested.forEach { addAll(visit(it as Declaration.Scoped)) }
                }
            }
        }
    }
    return root.members().flatMap(::visit)
}

class AppendPipelineIntegrationTest : FreeSpec({

    fun runPipeline(
        source: String,
        headerName: String = "Sample.h",
        configure: (Options) -> Options = { it },
    ): PipelineResult {
        val inputDir = Files.createTempDirectory("kextract-append-pipeline-in")
        val outputDir = Files.createTempDirectory("kextract-append-pipeline-out")
        val header = inputDir.resolve(headerName)
        header.toFile().writeText(source)
        val errors = ByteArrayOutputStream()
        val logger = Logger(
            PrintWriter(ByteArrayOutputStream(), true),
            PrintWriter(errors, true),
        )
        val options = configure(
            Options(
                outputDir = outputDir.toString(),
                targetPackage = "test",
                splitOutput = true,
            ),
        )
        val exit = KextractTool(logger).runGeneration(listOf(header.toString()), options)
        return PipelineResult(exit, inputDir, outputDir, errors.toString(Charsets.UTF_8), options)
    }

    fun PipelineResult.cleanup() {
        inputDir.toFile().deleteRecursively()
        outputDir.toFile().deleteRecursively()
    }

    fun countOccurrences(text: String, needle: String): Int =
        text.split(needle).size - 1

    fun countKtFiles(outputDir: Path): Int =
        Files.walk(outputDir).use { paths ->
            paths.filter { it.toString().endsWith(".kt") }.count().toInt()
        }

    fun isAppendFile(path: Path): Boolean =
        path.toString().replace('\\', '/').endsWith("functions/SampleFunctionsAppend.kt")

    fun parseFresh(
        header: Path,
        clangArgs: List<String> = emptyList(),
        errors: ByteArrayOutputStream = ByteArrayOutputStream(),
    ): Pair<Declaration.Scoped, Logger> {
        val logger = Logger(
            PrintWriter(ByteArrayOutputStream(), true),
            PrintWriter(errors, true),
        )
        val root = KextractTool(logger).parseForGeneration(listOf(header.toString()), clangArgs, logger)
        return root to logger
    }

    "filtered append function names are errors" {
        val result = runPipeline("void visible(void);\nvoid hidden(void);") { options ->
            options.copy(appendFunctions = setOf("hidden")).also {
                it.includeHelper.addSymbol(IncludeHelper.IncludeKind.FUNCTION, "visible")
            }
        }
        try {
            // Positive control: the no-file assertion below must not be vacuous on Windows.
            isAppendFile(Path.of("C:\\temp\\functions\\SampleFunctionsAppend.kt")) shouldBe true
            result.exit shouldBe KextractTool.FAILURE
            result.errors shouldContain "hidden"
            Files.walk(result.outputDir).use { paths ->
                paths.filter(::isAppendFile).count() shouldBe 0
            }
        } finally {
            result.cleanup()
        }
    }

    "filtered append var names are errors" {
        val result = runPipeline("int visibleGlobal;\nint hiddenGlobal;") { options ->
            options.copy(appendVars = setOf("hiddenGlobal")).also {
                it.includeHelper.addSymbol(IncludeHelper.IncludeKind.VAR, "visibleGlobal")
            }
        }
        try {
            result.exit shouldBe KextractTool.FAILURE
            result.errors shouldContain "hiddenGlobal"
        } finally {
            result.cleanup()
        }
    }

    "runGeneration returns failure when reference errors produce no files" {
        val source = """
            typedef struct Hidden { int value; } Hidden;
            void visible(Hidden value);
            void hidden(void);
        """.trimIndent()
        val result = runPipeline(source) { options ->
            options.copy(appendFunctions = setOf("hidden")).also {
                it.includeHelper.addSymbol(IncludeHelper.IncludeKind.FUNCTION, "visible")
            }
        }
        try {
            result.exit shouldBe KextractTool.FAILURE
            result.errors shouldContain "Hidden"
            countKtFiles(result.outputDir) shouldBe 0
        } finally {
            result.cleanup()
        }
    }

    "reference failure prevents actual parsing and duplicates no diagnostics" {
        val inputDir = Files.createTempDirectory("kextract-append-pipeline-in")
        val outputDir = Files.createTempDirectory("kextract-append-pipeline-out")
        try {
            val header = inputDir.resolve("Sample.h")
            header.toFile().writeText("void visible(void")
            // Characterize the fixture first: it must exercise the Clang-only gate
            // (clang diagnostics with a Success return code), not a parse exception path.
            val characterizeErrors = ByteArrayOutputStream()
            val characterizeLogger = Logger(
                PrintWriter(ByteArrayOutputStream(), true),
                PrintWriter(characterizeErrors, true),
            )
            Parser(characterizeLogger).parse(
                "kextract\$tmp.h",
                "#include \"${header.toString()}\"",
                emptyList(),
            )
            characterizeLogger.hasClangErrors() shouldBe true
            characterizeLogger.hasErrors() shouldBe false
            val diagnostic = characterizeErrors.toString(Charsets.UTF_8)
                .lineSequence()
                .first { it.contains("error:") }
                .substringAfter("error: ")
            val errors = ByteArrayOutputStream()
            val logger = Logger(
                PrintWriter(ByteArrayOutputStream(), true),
                PrintWriter(errors, true),
            )
            val options = Options(
                outputDir = outputDir.toString(),
                targetPackage = "test",
                splitOutput = true,
                appendFunctions = setOf("visible"),
            )
            val exit = KextractTool(logger).runGeneration(listOf(header.toString()), options)
            val captured = errors.toString(Charsets.UTF_8)
            exit shouldBe KextractTool.FAILURE
            countOccurrences(captured, "Append reference") shouldBe 1
            countOccurrences(captured, diagnostic) shouldBe 1
        } finally {
            inputDir.toFile().deleteRecursively()
            outputDir.toFile().deleteRecursively()
        }
    }

    "actual include dump excludes reference pass declarations" {
        val inputDir = Files.createTempDirectory("kextract-append-pipeline-in")
        val outputDir = Files.createTempDirectory("kextract-append-pipeline-out")
        val dumpFile = Files.createTempFile("kextract-append-dump", ".txt")
        try {
            val header = inputDir.resolve("Sample.h")
            header.toFile().writeText("void visible(void);\nvoid inserted(void);")
            val errors = ByteArrayOutputStream()
            val logger = Logger(
                PrintWriter(ByteArrayOutputStream(), true),
                PrintWriter(errors, true),
            )
            val options = Options(
                outputDir = outputDir.toString(),
                targetPackage = "test",
                splitOutput = true,
                appendFunctions = setOf("inserted"),
            )
            options.includeHelper.addSymbol(IncludeHelper.IncludeKind.FUNCTION, "visible")
            options.includeHelper.addSymbol(IncludeHelper.IncludeKind.FUNCTION, "inserted")
            options.includeHelper.dumpIncludesFile = dumpFile.toString()
            val exit = KextractTool(logger).runGeneration(listOf(header.toString()), options)
            exit shouldBe KextractTool.SUCCESS
            options.includeHelper.dumpIncludes()
            val dump = dumpFile.toFile().readText()
            Regex("(?m)^--include-function visible\\s").findAll(dump).count() shouldBe 1
            Regex("(?m)^--include-function inserted\\s").findAll(dump).count() shouldBe 1
        } finally {
            inputDir.toFile().deleteRecursively()
            outputDir.toFile().deleteRecursively()
            Files.deleteIfExists(dumpFile)
        }
    }

    "include helper copy isolates dump state and preserves filters" {
        val frameworkDir = Files.createTempDirectory("kextract-append-framework")
        val headerDir = Files.createTempDirectory("kextract-append-headers")
        val dumpFile = Files.createTempFile("kextract-append-dump", ".txt")
        try {
            // headerDir is deliberately NOT under frameworkDir so framework matching
            // cannot accidentally include hidden.
            val header = headerDir.resolve("Sample.h")
            header.toFile().writeText("void visible(void);\nvoid hidden(void);")
            val original = IncludeHelper()
            original.addSymbol(IncludeHelper.IncludeKind.FUNCTION, "visible")
            original.dumpIncludesFile = dumpFile.toString()
            original.setFrameworkPaths(listOf(frameworkDir))
            val copy = original.copy()
            copy.dumpIncludesFile shouldBe null

            // The copy pass must not collect into the original's dump state.
            val (copyRoot, _) = parseFresh(header)
            IncludeFilter(copy).scan(copyRoot)
            original.dumpIncludes()
            dumpFile.toFile().readText() shouldBe ""

            // The original pass dumps only actual declarations.
            val (originalRoot, _) = parseFresh(header)
            IncludeFilter(original).scan(originalRoot)
            original.dumpIncludes()
            val dump = dumpFile.toFile().readText()
            Regex("(?m)^--include-function visible\\s").findAll(dump).count() shouldBe 1
            dump shouldNotContain "hidden"

            // Both helpers accept visible and reject hidden identically.
            val (probeRoot, _) = parseFresh(header)
            val probeFunctions = probeRoot.members().filterIsInstance<Declaration.Function>()
            val visible = probeFunctions.first { it.name() == "visible" }
            val hidden = probeFunctions.first { it.name() == "hidden" }
            original.isIncluded(visible) shouldBe true
            copy.isIncluded(visible) shouldBe true
            original.isIncluded(hidden) shouldBe false
            copy.isIncluded(hidden) shouldBe false
        } finally {
            frameworkDir.toFile().deleteRecursively()
            headerDir.toFile().deleteRecursively()
            Files.deleteIfExists(dumpFile)
        }
    }

    "fresh parse graphs keep declared types in their own pass" {
        val inputDir = Files.createTempDirectory("kextract-append-identity")
        try {
            val header = inputDir.resolve("Sample.h")
            header.toFile().writeText(
                """
                typedef struct Node { int value; struct Node *next; } Node;
                typedef enum SampleEnum { SampleEnumValue = 1 } SampleEnum;
                #define SampleEnumValue ((SampleEnum)1)
                #define SampleExternal ((SampleEnum)2)
                typedef int WGPUBool;
                static const WGPUBool WGPUTrue = 1;
                void inserted(Node *node);
                """.trimIndent(),
            )
            val (first, _) = parseFresh(header)
            val (second, _) = parseFresh(header)
            val firstGraph = IdentityGraph(first)
            val secondGraph = IdentityGraph(second)

            // Both roots contain the macro and static-const constants at top level.
            listOf(first, second).forEach { root ->
                val constantNames = root.members().filterIsInstance<Declaration.Constant>().map { it.name() }
                constantNames shouldContain "SampleExternal"
                constantNames shouldContain "WGPUTrue"
            }
            // Identical ordered declared-type names in both graphs.
            val firstNames = firstGraph.declaredTypes.map { it.tree().name() }
            val secondNames = secondGraph.declaredTypes.map { it.tree().name() }
            firstNames shouldBe secondNames
            firstNames shouldContain "Node"
            firstNames shouldContain "SampleEnum"
            // Every declared type's tree is contained by identity in its own graph.
            firstGraph.declaredTypes.forEach { type ->
                firstGraph.declarations.contains(type.tree()) shouldBe true
            }
            secondGraph.declaredTypes.forEach { type ->
                secondGraph.declarations.contains(type.tree()) shouldBe true
            }
            // No declaration or type identity is shared between the two graphs.
            firstGraph.declarations.forEach { secondGraph.declarations.contains(it) shouldBe false }
            firstGraph.types.forEach { secondGraph.types.contains(it) shouldBe false }
        } finally {
            inputDir.toFile().deleteRecursively()
        }
    }

    "reference root removal preserves attributes" {
        val pos = Position.NO_POSITION
        val inserted = Declaration.function(pos, "inserted", Type.function(false, Type.void_()))
        val kept = Declaration.globalVariable(pos, "keptGlobal", Type.primitive(Type.Primitive.Kind.Int))
        val root = Declaration.toplevel(pos, inserted, kept)
        addJavaName(root, listOf("RootName"))

        val cleaned = root.withoutAppendMembers(setOf("inserted"), emptySet())

        cleaned.members().filterIsInstance<Declaration.Function>().map { it.name() } shouldBe emptyList()
        val remainingVar = cleaned.members().filterIsInstance<Declaration.Variable>().single()
        remainingVar.name() shouldBe "keptGlobal"
        javaNames(cleaned) shouldBe listOf("RootName")
        // Remaining member identities are the original members; no declaration copy is allowed.
        (remainingVar === kept) shouldBe true
        cleaned.members().forEach { member ->
            root.members().any { it === member } shouldBe true
        }
    }

    "double parse determinism preserves names order skip and java names" {
        val inputDir = Files.createTempDirectory("kextract-append-determinism")
        try {
            val header = inputDir.resolve("Sample.h")
            header.toFile().writeText(
                """
                typedef struct Hidden { int value; } Hidden;
                void visible(Hidden value);
                void visible(Hidden value);
                long double unsupportedValue;
                """.trimIndent(),
            )

            fun runPass(): Pair<List<List<Any?>>, String> {
                val errors = ByteArrayOutputStream()
                val (root, logger) = parseFresh(header, errors = errors)
                val includeHelper = IncludeHelper()
                includeHelper.addSymbol(IncludeHelper.IncludeKind.FUNCTION, "visible")
                includeHelper.addSymbol(IncludeHelper.IncludeKind.VAR, "unsupportedValue")
                var d = IncludeFilter(includeHelper).scan(root)
                d = DuplicateFilter(false).scan(d)
                d = UnsupportedFilter(logger).scan(d)
                d = MissingDepChecker(logger).scan(d)
                d = NameMangler("Sample.h").scan(d)
                return fingerprint(d) to errors.toString(Charsets.UTF_8)
            }

            val (firstFingerprint, firstDiagnostics) = runPass()
            val (secondFingerprint, secondDiagnostics) = runPass()
            firstFingerprint shouldBe secondFingerprint
            firstDiagnostics shouldBe secondDiagnostics
        } finally {
            inputDir.toFile().deleteRecursively()
        }
    }

    "framework filter copies preserve independent skip state" {
        val frameworkDir = Files.createTempDirectory("kextract-append-framework")
        val outsideDir = Files.createTempDirectory("kextract-append-outside")
        val dumpFile = Files.createTempFile("kextract-append-dump", ".txt")
        try {
            val headersDir = Files.createDirectories(frameworkDir.resolve("Headers"))
            val header = headersDir.resolve("Sample.h")
            header.toFile().writeText("#include \"extra.h\"\nvoid visible(void);\nvoid hidden(void);")
            val extra = outsideDir.resolve("extra.h")
            extra.toFile().writeText("void external(void);")
            val clangArgs = listOf("-I", outsideDir.toString())

            val original = IncludeHelper()
            original.setFrameworkPaths(listOf(frameworkDir))
            original.dumpIncludesFile = dumpFile.toString()
            val copy = original.copy()
            copy.setFrameworkPaths(listOf(frameworkDir))

            // Copy pass first: it must neither collect nor write dump state.
            val (secondRoot, _) = parseFresh(header, clangArgs)
            val mangledSecond = NameMangler("Sample.h").scan(IncludeFilter(copy).scan(secondRoot))
            copy.dumpIncludesFile shouldBe null
            original.dumpIncludes()
            dumpFile.toFile().readText() shouldBe ""

            // Original pass dumps only its own declarations.
            val (firstRoot, _) = parseFresh(header, clangArgs)
            val mangledFirst = NameMangler("Sample.h").scan(IncludeFilter(original).scan(firstRoot))
            original.dumpIncludes()
            val dump = dumpFile.toFile().readText()
            Regex("(?m)^--include-function visible\\s").findAll(dump).count() shouldBe 1
            Regex("(?m)^--include-function hidden\\s").findAll(dump).count() shouldBe 1
            dump shouldNotContain "external"

            // Equivalent ordered fingerprints and no shared declaration identities.
            fingerprint(mangledFirst) shouldBe fingerprint(mangledSecond)
            val firstGraph = IdentityGraph(mangledFirst)
            val secondGraph = IdentityGraph(mangledSecond)
            firstGraph.declarations.forEach { secondGraph.declarations.contains(it) shouldBe false }
            firstGraph.types.forEach { secondGraph.types.contains(it) shouldBe false }
            // Skip state is exercised: external is outside the framework directory.
            fingerprint(mangledFirst).any { it[1] == true } shouldBe true
        } finally {
            frameworkDir.toFile().deleteRecursively()
            outsideDir.toFile().deleteRecursively()
            Files.deleteIfExists(dumpFile)
        }
    }

    "append and header path restriction share all header roots across passes" {
        val rootDir = Files.createTempDirectory("kextract-append-roots")
        val outputDir = Files.createTempDirectory("kextract-append-pipeline-out")
        try {
            // Three distinct parent directories: both the reference and the actual pass
            // must derive their SourcePathFilter roots from every input header, so the
            // second header stays visible and only the external header is dropped.
            val firstDir = Files.createDirectories(rootDir.resolve("first"))
            val secondDir = Files.createDirectories(rootDir.resolve("second"))
            val externalDir = Files.createDirectories(rootDir.resolve("external"))
            val externalHeader = externalDir.resolve("External.h")
            externalHeader.toFile().writeText("void externalHidden(void);\n")
            val firstHeader = firstDir.resolve("First.h")
            firstHeader.toFile().writeText(
                "#include \"../external/External.h\"\nvoid firstVisible(void);\n",
            )
            val secondHeader = secondDir.resolve("Second.h")
            secondHeader.toFile().writeText("void secondVisible(void);\nvoid secondAppend(void);\n")
            val errors = ByteArrayOutputStream()
            val logger = Logger(
                PrintWriter(ByteArrayOutputStream(), true),
                PrintWriter(errors, true),
            )
            val options = Options(
                outputDir = outputDir.toString(),
                targetPackage = "test",
                splitOutput = true,
                restrictToHeaderPaths = true,
                appendFunctions = setOf("secondAppend"),
            )
            val exit = KextractTool(logger).runGeneration(
                listOf(firstHeader.toString(), secondHeader.toString()),
                options,
            )
            exit shouldBe KextractTool.SUCCESS
            val generated = Files.walk(outputDir).use { paths ->
                paths.filter { it.toString().endsWith(".kt") }
                    .map { path -> path.fileName.toString() to path.toFile().readText() }
                    .toList()
            }
            val mainText = generated.filterNot { (name, _) -> name.contains("Append") }
                .joinToString("\n") { (_, contents) -> contents }
            val appendText = generated.filter { (name, _) -> name.contains("Append") }
                .joinToString("\n") { (_, contents) -> contents }
            mainText shouldContain "firstVisible"
            mainText shouldContain "secondVisible"
            appendText shouldContain "secondAppend"
            generated.forEach { (_, contents) -> contents shouldNotContain "externalHidden" }
        } finally {
            rootDir.toFile().deleteRecursively()
            outputDir.toFile().deleteRecursively()
        }
    }
})
