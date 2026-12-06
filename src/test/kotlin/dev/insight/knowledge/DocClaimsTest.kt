package dev.insight.knowledge

import org.junit.Assert.assertEquals
import org.junit.Test

class DocClaimsTest {
    @Test fun `tracks prose and entry point line ranges through Markdown block boundaries`() {
        val markdown =
            """
            # Import
            The importer validates
            inputs before saving. It keeps their order.

            <!-- Only readers should see
            this statement in source. -->
            | Example | Value |
            | ------- | ----- |
            ~~~kotlin
            save()
            ~~~
            ---
            Entry points for further exploration:

            1. [Import](../src/Importer.kt) validates input.
               It stores accepted records.
            2. [Read](../src/Reader.kt) opens the data.

            ## Reports
            > Reports show failed imports.
            """.trimIndent()

        assertEquals(
            listOf(
                DocClaim("The importer validates inputs before saving.", "Import", 2, 3),
                DocClaim("It keeps their order.", "Import", 3, 3),
                DocClaim(
                    "[Import](../src/Importer.kt) validates input. It stores accepted records.",
                    "Import",
                    15,
                    16,
                    DocClaimKind.ENTRY_POINT,
                ),
                DocClaim("[Read](../src/Reader.kt) opens the data.", "Import", 17, 17, DocClaimKind.ENTRY_POINT),
                DocClaim("Reports show failed imports.", "Reports", 20, 20),
            ),
            parseDocClaims(markdown),
        )
    }

    @Test fun `splits sentences without breaking abbreviations code spans or link destinations`() {
        assertEquals(
            listOf(
                "See Dr. Rivera and use `check. Retry`.",
                "Read [the spec](docs/example(v2). File.md).",
                "Then retry!",
            ),
            splitSentences("See Dr. Rivera and use `check. Retry`. Read [the spec](docs/example(v2). File.md). Then retry!"),
        )
    }
}
