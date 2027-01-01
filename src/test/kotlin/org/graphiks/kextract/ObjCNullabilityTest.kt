package org.graphiks.kextract

import io.kotest.core.annotation.EnabledIf
import io.kotest.core.annotation.MacCondition
import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.maps.shouldContainKey
import io.kotest.matchers.shouldBe
import org.graphiks.kextract.pipeline.KextractTool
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
})
