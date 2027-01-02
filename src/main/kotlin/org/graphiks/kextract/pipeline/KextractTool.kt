package org.graphiks.kextract.pipeline

import com.github.ajalt.clikt.core.main
import org.graphiks.kextract.Declaration
import org.graphiks.kextract.Position
import org.graphiks.kextract.Type
import org.graphiks.kextract.callbacks.CallbackAnalyzer
import org.graphiks.kextract.callbacks.CallbackBindingsConfig
import org.graphiks.kextract.callbacks.CanonicalDeclarationIndex
import org.graphiks.kextract.callbacks.ValidatedCallbackBindings
import org.graphiks.kextract.cli.DllMap
import org.graphiks.kextract.kotlin.KotlinGenerator
import org.graphiks.kextract.kotlin.KotlinJvmNativeBundleIndex
import org.graphiks.kextract.kotlin.models.KotlinSourceFile
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintWriter
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * kextract tool — orchestrates parsing, filtering and code generation.
 * CLI parsing is handled by [KextractCommand] (Clikt).
 */
class KextractTool(private val logger: Logger) {

    companion object {
        val DEBUG: Boolean = System.getProperty("kextract.debug") == "true"
        private val isMacOSX: Boolean = System.getProperty("os.name") == "Mac OS X"

        private val SPECIAL_HEADERS = setOf(
            "stdarg.h", "stddef.h", "stdint.h", "stdbool.h", "stdalign.h",
            "stdnoreturn.h", "stdckdint.h", "stdatomic.h"
        )

        // Exit codes
        const val SUCCESS      = 0
        const val FAILURE      = 1
        const val OPTION_ERROR = 2
        const val INPUT_ERROR  = 3
        const val CLANG_ERROR  = 4
        const val FATAL_ERROR  = 5
        const val OUTPUT_ERROR = 6

        /**
         * Main entry point.
         * Preprocesses GNU-style concatenated options (-DFOO, -I/path) then delegates to Clikt.
         */
        @JvmStatic
        fun main(args: Array<String>) {
            val preprocessed = CommandLine.parse(expandGnuArgs(args.toList()))
            try {
                KextractCommand(Logger.DEFAULT).main(preprocessed)
            } catch (e: Throwable) {
                System.err.println("kextract.fatal: ${e.message}")
                e.printStackTrace(System.err)
                if (e.cause != null) {
                    System.err.println("kextract.fatal.cause: ${e.cause!!.message}")
                    e.cause!!.printStackTrace(System.err)
                }
                System.exit(1)
            }
        }

        /**
         * Parse headers directly — used by tests and programmatic callers.
         */
        @JvmStatic
        fun parse(headers: List<String>, vararg parserOptions: String): Declaration.Scoped {
            val source = headers.joinToString("\n") { header ->
                if (isSpecialHeaderName(header)) "#include $header" else "#include \"$header\""
            }
            return Parser(Logger.DEFAULT).parse("kextract\$tmp.h", source, parserOptions.toList())
        }

        /**
         * Expands GNU-style concatenated short options:
         *   -DFOO=1  →  ["-D", "FOO=1"]
         *   -I/path  →  ["-I", "/path"]
         * Other args pass through unchanged.
         */
        @JvmStatic
        fun expandGnuArgs(args: List<String>): List<String> = buildList {
            for (arg in args) {
                when {
                    arg.startsWith("-D") && arg.length > 2 -> { add("-D"); add(arg.substring(2)) }
                    arg.startsWith("-I") && arg.length > 2 -> { add("-I"); add(arg.substring(2)) }
                    else -> add(arg)
                }
            }
        }

        private fun isSpecialHeaderName(header: String): Boolean =
            (header.startsWith("<") && header.endsWith(">")) || header in SPECIAL_HEADERS
    }

    // ── Generation pipeline ───────────────────────────────────────────────────

    /**
     * Parse headers and generate Kotlin bindings according to [options].
     * Returns one of the [SUCCESS]/[FAILURE]/… exit codes.
     */
    fun runGeneration(headers: List<String>, options: Options): Int {
        val outputDir = Path.of(options.outputDir)
        try {
            outputDir.createDirectories()
        } catch (e: Exception) {
            logger.err("kextract.output.dir.create.failed", outputDir.toString(), e.message ?: "")
            return OUTPUT_ERROR
        }

        val appendRequested = options.appendFunctions.isNotEmpty() || options.appendVars.isNotEmpty()
        try {
            require(!appendRequested || options.splitOutput) { "--append-function/--append-var require splitOutput" }
            require(!appendRequested || !options.multiplatform) {
                "--append-function/--append-var are not supported for multiplatform generation"
            }
            require(!appendRequested || !options.useInitMethod) {
                "--append-function/--append-var are not supported with useInitMethod"
            }
        } catch (e: IllegalArgumentException) {
            logger.err("kextract.generation.failed", e.message ?: "")
            return FAILURE
        }
        val effectiveClangArgs = withBuiltinResourceDir(options.clangArgs)
        val referenceFiles: List<KotlinSourceFile>? = if (appendRequested) {
            val frameworkPaths = resolveFrameworkPaths(options.includeFrameworks)
            options.includeHelper.setFrameworkPaths(frameworkPaths)
            val diagnostics = ByteArrayOutputStream()
            val referenceLogger = Logger(
                PrintWriter(ByteArrayOutputStream(), true),
                PrintWriter(diagnostics, true),
            )
            val referenceDecl = parseOrLog(headers, effectiveClangArgs, referenceLogger)
            val files = if (referenceDecl == null) {
                emptyList()
            } else {
                try {
                    generate(
                        referenceDecl.withoutAppendMembers(options.appendFunctions, options.appendVars),
                        headers,
                        options,
                        includeHelper = options.includeHelper.copy(),
                        logger = referenceLogger,
                        appendFunctions = emptySet(),
                        appendVars = emptySet(),
                        referenceFiles = null,
                    )
                } catch (e: Exception) {
                    referenceLogger.err("kextract.generation.failed", e.message ?: "")
                    emptyList()
                }
            }
            if (referenceLogger.hasErrors() || referenceLogger.hasClangErrors()) {
                logger.err("kextract.append.reference", diagnostics.toString(Charsets.UTF_8))
                return FAILURE
            }
            files
        } else {
            null
        }

        // Only now parse the actual root with the user logger.
        val decl = parseOrLog(headers, effectiveClangArgs, logger) ?: return FAILURE

        if (DEBUG) {
            System.err.println("Parsed ${decl.members().size} top-level declarations:")
            decl.members().forEach { m -> System.err.println("  ${m.javaClass.simpleName} name=${m.name()}") }
        }

        if (hasObjCDeclarations(decl) && !isMacOSX) {
            logger.warn("kextract.objc.non.macos.warning")
        }

        if (!appendRequested) {
            options.includeHelper.setFrameworkPaths(resolveFrameworkPaths(options.includeFrameworks))
        }

        val results: List<KotlinSourceFile> = try {
            generate(decl, headers, options, referenceFiles = referenceFiles)
        } catch (e: Exception) {
            logger.err("kextract.generation.failed", e.message ?: "")
            if (DEBUG) e.printStackTrace()
            return FAILURE
        }

        if (results.isEmpty() && logger.hasErrors()) return FAILURE

        if (DEBUG) {
            System.err.println("${results.size} result files:")
            results.forEach { r -> System.err.println("  ${r.getPath()}") }
        }

        return writeKotlin(results, outputDir)
    }

    // public (not internal): kextract tests reference kmain types without a friend-path.
    fun parseForGeneration(
        headers: List<String>,
        clangArgs: List<String>,
        logger: Logger,
    ): Declaration.Scoped = Parser(logger)
        .parse("kextract\$tmp.h", generateTmpSource(headers), clangArgs)
        .withStaticConstDeclarations(headers)

    private fun parseOrLog(headers: List<String>, clangArgs: List<String>, logger: Logger): Declaration.Scoped? =
        try {
            parseForGeneration(headers, clangArgs, logger)
        } catch (e: Throwable) {
            logger.err("kextract.parse.failed", e.message ?: "")
            if (e.cause != null) logger.err("kextract.parse.cause", e.cause!!.message ?: "")
            if (DEBUG) e.printStackTrace()
            null
        }

    private fun resolveFrameworkPaths(names: List<String>): List<Path> {
        if (names.isEmpty()) return emptyList()
        return try {
            val proc = ProcessBuilder("xcrun", "--sdk", "macosx", "--show-sdk-path")
                .redirectErrorStream(true)
                .start()
            val sdk = proc.inputStream.bufferedReader().readText().trim()
            if (proc.waitFor() != 0) {
                logger.warn("kextract.framework.sdk.not.found")
                return emptyList()
            }
            names.map { name ->
                Path.of(sdk, "System/Library/Frameworks", "${name}.framework", "Headers")
            }
        } catch (e: Exception) {
            logger.warn("kextract.framework.sdk.error", e.message ?: "")
            emptyList()
        }
    }

    // ── Private helpers ───────────────────────────────────────────────────────

    private fun generate(
        decl: Declaration.Scoped,
        headers: List<String>,
        options: Options,
        includeHelper: IncludeHelper = options.includeHelper,
        logger: Logger = this.logger,
        appendFunctions: Set<String> = options.appendFunctions,
        appendVars: Set<String> = options.appendVars,
        referenceFiles: List<KotlinSourceFile>? = null,
    ): List<KotlinSourceFile> {
        val headerName = headers.first()
        require(options.multiplatform || options.callbackBindings == null) {
            "callbackBindings requires multiplatform generation"
        }
        require(options.multiplatform || options.jvmNativeResourcesDir == null) {
            "jvmNativeResourcesDir requires multiplatform generation"
        }
        require(options.multiplatform || options.jvmNativeLibraries.isEmpty()) {
            "jvmNativeLibraries requires multiplatform generation"
        }
        var d = decl
        d = IncludeFilter(includeHelper).scan(d)
        if (options.restrictToHeaderPaths) {
            val roots = headers.mapNotNull { header ->
                runCatching { Path.of(header).toAbsolutePath().normalize().parent }.getOrNull()
            }.distinct()
            d = SourcePathFilter(roots).scan(d)
        }
        d = DuplicateFilter(options.multiplatform).scan(d)
        d = UnsupportedFilter(
            logger,
            allowVariableWidthCallbackScalars = options.multiplatform,
            allowWChar = !options.multiplatform && options.win32Mode,
        ).scan(d)
        d = MissingDepChecker(logger).scan(d)
        if (logger.hasErrors()) return emptyList()

        val callbackBindings = if (options.multiplatform) {
            CallbackAnalyzer.validate(
                CanonicalDeclarationIndex(d),
                options.callbackBindings ?: CallbackBindingsConfig(),
                options.allowNonVoidCallbacks,
            )
        } else {
            ValidatedCallbackBindings.EMPTY
        }
        val transformed = NameMangler(headerName).scan(d)
        val jvmNativeLibraries = options.jvmNativeLibraries.ifEmpty { options.libraries }
        val jvmNativeBundleIndex = if (options.multiplatform && jvmNativeLibraries.isNotEmpty()) {
            KotlinJvmNativeBundleIndex.scan(
                options.jvmNativeResourcesDir?.let(Path::of)
                    ?: Path.of(options.outputDir).resolve("jvmMain/resources"),
                jvmNativeLibraries,
            )
        } else {
            KotlinJvmNativeBundleIndex(emptyList())
        }
        return KotlinGenerator().generateWithJvmNativeBundle(
            transformed, headerName, options.targetPackage,
            options.libraries, options.useSystemLoadLibrary,
            options.splitOutput, options.variadicArgs,
            options.win32Mode, options.dllMap,
            options.useInitMethod, options.multiplatform,
            callbackBindings,
            options.objcProtocolReceivers,
            options.objcTypedReturnProtocols,
            jvmNativeLibraries,
            jvmNativeBundleIndex,
            appendFunctions,
            appendVars,
            referenceFiles,
        )
    }

    private fun writeKotlin(results: List<KotlinSourceFile>, outputDir: Path): Int = try {
        for (result in results) {
            val outputPath = outputDir.resolve(result.getPath())
            outputPath.parent.createDirectories()
            outputPath.writeText(result.contents)
        }
        SUCCESS
    } catch (e: Exception) {
        System.err.println("Error writing Kotlin files: ${e.message}")
        OUTPUT_ERROR
    }

    private fun generateTmpSource(headers: List<String>): String =
        headers.joinToString("\n") { header ->
            if (isSpecialHeaderName(header)) "#include $header" else "#include \"$header\""
        }

    private fun Declaration.Scoped.withStaticConstDeclarations(headers: List<String>): Declaration.Scoped {
        val existingConstants = members().filterIsInstance<Declaration.Constant>().map { it.name() }.toSet()
        val constants = headers
            .filterNot { isSpecialHeaderName(it) }
            .flatMap { scanStaticConstDeclarations(Path.of(it), mutableSetOf()) }
            .filterNot { it.name() in existingConstants }

        if (constants.isEmpty()) return this

        return Declaration.toplevel(pos(), *(members() + constants).toTypedArray())
    }

    private fun scanStaticConstDeclarations(path: Path, seen: MutableSet<Path>): List<Declaration.Constant> {
        val normalized = path.toAbsolutePath().normalize()
        if (!seen.add(normalized) || !normalized.exists()) return emptyList()

        val source = normalized.readText()
        val localIncludes = Regex("""#include\s+"([^"]+)"""")
            .findAll(source)
            .map { normalized.parent.resolve(it.groupValues[1]).normalize() }
            .toList()

        val constants = Regex("""static\s+const\s+(WGPU\w+)\s+(WGPU\w+)\s*=\s*([^;]+);""")
            .findAll(source)
            .mapNotNull { match ->
                val typeName = match.groupValues[1]
                val constantName = match.groupValues[2]
                val value = evaluateIntegerExpression(match.groupValues[3]) ?: return@mapNotNull null
                Declaration.constant(
                    Position(normalized, 1, 1),
                    constantName,
                    value,
                    Type.typedef(typeName, Type.primitive(Type.Primitive.Kind.LongLong))
                )
            }
            .toList()

        return constants + localIncludes.flatMap { scanStaticConstDeclarations(it, seen) }
    }

    private fun evaluateIntegerExpression(expression: String): Long? {
        val cleaned = expression
            .replace(Regex("""/\*.*?\*/"""), "")
            // Suffixes attachés au littéral (1ULL, 0x8u) : collés aux chiffres, ils
            // échappent au strip par frontière de mot et faisaient abandonner le repli.
            .replace(Regex("""(?<=\d)[UuLl]+\b"""), "")
            .replace(Regex("""\b[UuLl]+\b"""), "")
            .trim()

        return cleaned
            .split('|')
            .map { it.trim().removeSurrounding("(", ")").trim() }
            .fold(0L) { acc, part ->
                val value = evaluateIntegerTerm(part) ?: return null
                acc or value
            }
    }

    private fun evaluateIntegerTerm(term: String): Long? {
        val shift = Regex("""^1\s*<<\s*(\d+)$""").matchEntire(term)
        if (shift != null) return 1L shl shift.groupValues[1].toInt()

        return when {
            term.startsWith("0x", ignoreCase = true) -> term.removePrefix("0x").removePrefix("0X").toULongOrNull(16)?.toLong()
            else -> term.toLongOrNull()
        }
    }

    private fun hasObjCDeclarations(decl: Declaration.Scoped): Boolean =
        decl.members().any { it is Declaration.ObjCClass || it is Declaration.ObjCProtocol || it is Declaration.ObjCCategory }

    /**
     * Prepends `-I <kextract-conf>` to [args] so clang can find its built-in headers
     * (stdarg.h, stddef.h, etc.) from the kextract distribution, even when combined
     * with `-isysroot` (where `-resource-dir` would be overridden by the SDK).
     *
     * Detection: locates `org.graphiks.kextract.jar` on the classpath → navigates
     * to its parent (lib/) → sibling `conf/kextract/` has the builtin headers.
     *
     * Skipped if the conf dir cannot be found (e.g. running from source without building).
     */
    private fun withBuiltinResourceDir(args: List<String>): List<String> {
        val confDir = detectBuiltinDir() ?: return args
        return listOf("-I", confDir) + args
    }

    private fun detectBuiltinDir(): String? {
        val cp = System.getProperty("java.class.path") ?: return null
        val jar = cp.split(File.pathSeparator)
            .map(::File)
            .firstOrNull { it.name.startsWith("org.graphiks.kextract") && it.name.endsWith(".jar") }
            ?: return null
        val confDir = jar.parentFile?.parentFile?.resolve("conf/kextract")
        return if (confDir?.isDirectory == true) confDir.absolutePath else null
    }
}
