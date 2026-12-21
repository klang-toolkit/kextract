package org.graphiks.kextract.kotlin

import org.graphiks.kextract.Declaration
import org.graphiks.kextract.DeclarationImpl.Skip
import org.graphiks.kextract.kotlin.models.KotlinSourceFile
import java.nio.file.Path

internal fun validateAppendDeclarations(
    scoped: Declaration.Scoped,
    appendFunctions: Set<String>,
    appendVars: Set<String>,
) {
    val emittedFunctions = scoped.members()
        .filterIsInstance<Declaration.Function>()
        .filterNot(Skip::isPresent)
        .map { it.name() }
        .toSet()
    val missingFunctions = appendFunctions - emittedFunctions
    require(missingFunctions.isEmpty()) {
        "--append-function matched no emitted top-level function: ${missingFunctions.sorted().joinToString()}"
    }
    val emittedVars = scoped.members()
        .filterIsInstance<Declaration.Variable>()
        .filterNot(Skip::isPresent)
        .map { it.name() }
        .toSet()
    val missingVars = appendVars - emittedVars
    require(missingVars.isEmpty()) {
        "--append-var matched no emitted top-level variable: ${missingVars.sorted().joinToString()}"
    }
}

// public (not internal): kextract tests reference kmain types without a friend-path.
fun checkAppendSplitStability(
    referenceFiles: List<KotlinSourceFile>,
    actualFiles: List<KotlinSourceFile>,
    headerClassName: String,
    headerBaseName: String,
    targetPackage: String,
) {
    val referenceByPath = indexByPath(referenceFiles, "reference")
    val actualByPath = indexByPath(actualFiles, "actual")
    val positionalSuffix = Regex("${Regex.escape(headerBaseName)}Functions_[1-9][0-9]*")
    val appendSuffix = Regex("${Regex.escape(headerBaseName)}FunctionsAppend_[1-9][0-9]*")

    for ((path, reference) in referenceByPath) {
        val actual = actualByPath[path]
            ?: throw IllegalArgumentException("append stability missing reference file: $path")
        val isRoot = reference.packageName == targetPackage &&
            reference.sourceRoot.isEmpty() && reference.subDirectory.isEmpty() &&
            reference.className == headerClassName
        val isPositional = reference.subDirectory == "functions" &&
            (reference.className == "${headerBaseName}Functions" || reference.className.matches(positionalSuffix))
        if ((isRoot || isPositional) && actual != reference) {
            throw IllegalArgumentException("append stability changed pinned file: $path")
        }
    }

    for ((path, actual) in actualByPath) {
        if (path in referenceByPath) continue
        val canonicalName = actual.className == "${headerBaseName}FunctionsAppend" ||
            actual.className.matches(appendSuffix)
        val expectedPath = Path.of(
            targetPackage.replace('.', '/'), "functions", "${actual.className}.kt",
        ).toString()
        require(
            actual.packageName == targetPackage && actual.sourceRoot.isEmpty() &&
                actual.subDirectory == "functions" && canonicalName && path == expectedPath,
        ) { "append stability unexpected file: $path" }
    }
}

private fun indexByPath(files: List<KotlinSourceFile>, role: String): Map<String, KotlinSourceFile> {
    val grouped = files.groupBy { it.getPath().toString() }
    for ((path, matches) in grouped) {
        require(matches.size == 1) { "append stability duplicate $role path: $path" }
    }
    return grouped.mapValues { it.value.single() }
}
