package org.graphiks.kextract.pipeline

import org.graphiks.kextract.Declaration

// public (not internal): kextract tests reference kmain types without a friend-path.
fun Declaration.Scoped.withoutAppendMembers(
    appendFunctions: Set<String>,
    appendVars: Set<String>,
): Declaration.Scoped {
    val retained = members().filterNot { member ->
        (member is Declaration.Function && member.name() in appendFunctions) ||
            (member is Declaration.Variable && member.name() in appendVars)
    }
    if (retained.size == members().size) return this
    return Declaration.toplevel(pos(), *retained.toTypedArray()).also { root ->
        attributes().forEach { root.addAttribute(it) }
    }
}
