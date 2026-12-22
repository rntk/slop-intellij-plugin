package dev.insight.review.atoms

import com.google.gson.JsonParser
import dev.insight.codereview.CodeFile
import dev.insight.review.ReviewAtoms
import dev.insight.review.ReviewDiskCache
import dev.insight.review.ReviewSource
import dev.insight.review.Summary
import dev.insight.review.SummarySegment
import dev.insight.review.SummarySource.Rows
import dev.insight.review.reviewFingerprint
import dev.insight.testing.runBlockingWithTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AtomSummaryCacheTest {
    @get:Rule
    val temp = TemporaryFolder()

    private fun cache(mode: String = "code") = AtomSummaryCache(ReviewDiskCache(temp.root.toPath()), mode)

    @Test fun `reopens a partial source plan and its citations while a changed file misses`() =
        runBlockingWithTimeout {
            val source = CodeFile("main.kt", "/src/main.kt", "fun first() = 1\n\nfun second() = 2\n")
            val empty = CodeFile("empty.kt", "/src/empty.kt", "\n")
            val declarations = listOf(AtomDeclaration("first", "function", 1..1), AtomDeclaration("second", "function", 3..3))
            val units = sourceUnits(source.path, source.text, declarations)
            val summary = Summary(listOf(SummarySegment("Returns one.", listOf(Rows(1, 1)))))
            val partial = FileAtoms(units, mapOf(units.first().id to summary))
            cache().save(listOf(source, empty), mapOf(source.path to partial, empty.path to FileAtoms.EMPTY))

            val view = ReviewAtoms()
            val disk = cache()
            assertTrue(disk.restoreInto(view, listOf(empty)) { true })
            assertTrue(disk.restoreInto(view, listOf(source)) { true })
            val reopened = view.shownFor(listOf(source, empty))!!
            assertTrue(view.covers(listOf(source, empty)))
            assertEquals(units, reopened.units)
            assertEquals(listOf(units.last()), reopened.missing())
            assertEquals(summary, reopened.summary(units.first().id))
            assertEquals(
                "fun first() = 1",
                reopened
                    .unit(units.first().id)!!
                    .atoms
                    .single()
                    .text,
            )

            val edited = CodeFile(source.path, source.absolutePath, source.text.replace("= 2", "= 3"))
            assertFalse(view.covers(listOf(edited)))
            assertTrue(cache().restore(listOf(edited)).isEmpty())
            assertTrue(cache("diff").restore(listOf(source)).isEmpty())
        }

    @Test fun `saving over a complete file keeps it on a partial save and replaces it on a complete one`() =
        runBlockingWithTimeout {
            val source = CodeFile("a.txt", "/src/a.txt", "one\ntwo")
            val units = sourceUnits(source.path, source.text, null)
            val first = FileAtoms(units, mapOf(units.single().id to Summary.plain("First summary.")))
            val second = FileAtoms(units, mapOf(units.single().id to Summary.plain("Second summary.")))
            val disk = cache()

            suspend fun saveThenReopen(update: FileAtoms): FileAtoms {
                disk.save(listOf(source), mapOf(source.path to update))
                return cache().restore(listOf(source)).getValue(source.path)
            }
            saveThenReopen(first)
            // An interrupted regeneration saves its plan before any summary.
            val afterPartial = saveThenReopen(FileAtoms(units))
            assertTrue(afterPartial.complete)
            assertEquals(first.summary(units.single().id), afterPartial.summary(units.single().id))
            val afterComplete = saveThenReopen(second)
            assertTrue(afterComplete.complete)
            assertEquals(second.summary(units.single().id), afterComplete.summary(units.single().id))
        }

    @Test fun `partial saves with matching units combine disjoint and overlapping summaries`() =
        runBlockingWithTimeout {
            val source =
                CodeFile(
                    "main.kt",
                    "/src/main.kt",
                    "fun one() = 1\n\nfun two() = 2\n\nfun three() = 3\n",
                )
            val declarations =
                listOf(
                    AtomDeclaration("one", "function", 1..1),
                    AtomDeclaration("two", "function", 3..3),
                    AtomDeclaration("three", "function", 5..5),
                )
            val units = sourceUnits(source.path, source.text, declarations)
            val (u1, u2, u3) = units
            val s1Old = Summary(listOf(SummarySegment("One old.", listOf(Rows(1, 1)))))
            val s1New = Summary(listOf(SummarySegment("One new.", listOf(Rows(1, 1)))))
            val s2 = Summary(listOf(SummarySegment("Two.", listOf(Rows(3, 3)))))
            val s3 = Summary(listOf(SummarySegment("Three.", listOf(Rows(5, 5)))))

            val disk = cache()
            disk.save(listOf(source), mapOf(source.path to FileAtoms(units, mapOf(u1.id to s1Old, u2.id to s2))))
            disk.save(listOf(source), mapOf(source.path to FileAtoms(units, mapOf(u1.id to s1New, u3.id to s3))))

            val reopened = cache().restore(listOf(source)).getValue(source.path)
            assertTrue(reopened.complete)
            assertEquals(s1New, reopened.summary(u1.id))
            assertEquals(s2, reopened.summary(u2.id))
            assertEquals(s3, reopened.summary(u3.id))
        }

    @Test fun `a partial save with another merge plan and fewer summaries keeps the richer one`() =
        runBlockingWithTimeout {
            val source =
                CodeFile(
                    "main.kt",
                    "/src/main.kt",
                    "fun one() = 1\n\nfun two() = 2\n\nfun three() = 3\n",
                )
            val atoms =
                sourceAtoms(
                    listOf(
                        AtomSourceFile(
                            source.path,
                            source.text,
                            listOf(
                                AtomDeclaration("one", "function", 1..1),
                                AtomDeclaration("two", "function", 3..3),
                                AtomDeclaration("three", "function", 5..5),
                            ),
                        ),
                    ),
                )
            val threeUnits = atoms.map { AtomUnit.of(listOf(it)) }
            val twoUnits = listOf(AtomUnit.of(atoms.take(2)), AtomUnit.of(atoms.drop(2)))
            val s1 = Summary(listOf(SummarySegment("One.", listOf(Rows(1, 1)))))
            val s2 = Summary(listOf(SummarySegment("Two.", listOf(Rows(3, 3)))))
            val mergedS1 = Summary(listOf(SummarySegment("One and two.", listOf(Rows(1, 1)))))
            val mergedS2 = Summary(listOf(SummarySegment("Three.", listOf(Rows(5, 5)))))

            val disk = cache()
            disk.save(
                listOf(source),
                mapOf(source.path to FileAtoms(threeUnits, mapOf(threeUnits[0].id to s1, threeUnits[1].id to s2))),
            )
            disk.save(
                listOf(source),
                mapOf(source.path to FileAtoms(twoUnits, mapOf(twoUnits[0].id to mergedS1))),
            )
            val afterFewer = cache().restore(listOf(source)).getValue(source.path)
            assertEquals(threeUnits, afterFewer.units)
            assertEquals(2, afterFewer.count)
        }

    @Test fun `a partial save with another merge plan and as many summaries replaces it`() =
        runBlockingWithTimeout {
            val disk = cache()
            val fourSource =
                CodeFile(
                    "four.kt",
                    "/src/four.kt",
                    "fun a() = 1\n\nfun b() = 2\n\nfun c() = 3\n\nfun d() = 4\n",
                )
            val fourAtoms =
                sourceAtoms(
                    listOf(
                        AtomSourceFile(
                            fourSource.path,
                            fourSource.text,
                            listOf(
                                AtomDeclaration("a", "function", 1..1),
                                AtomDeclaration("b", "function", 3..3),
                                AtomDeclaration("c", "function", 5..5),
                                AtomDeclaration("d", "function", 7..7),
                            ),
                        ),
                    ),
                )
            val splitFour = fourAtoms.map { AtomUnit.of(listOf(it)) }
            val mergedThree = listOf(AtomUnit.of(fourAtoms.take(2)), AtomUnit.of(listOf(fourAtoms[2])), AtomUnit.of(listOf(fourAtoms[3])))
            disk.save(
                listOf(fourSource),
                mapOf(
                    fourSource.path to
                        FileAtoms(
                            splitFour,
                            mapOf(
                                splitFour[0].id to Summary(listOf(SummarySegment("A.", listOf(Rows(1, 1))))),
                                splitFour[1].id to Summary(listOf(SummarySegment("B.", listOf(Rows(3, 3))))),
                            ),
                        ),
                ),
            )
            val tieOne = Summary(listOf(SummarySegment("AB.", listOf(Rows(1, 1)))))
            val tieTwo = Summary(listOf(SummarySegment("C.", listOf(Rows(5, 5)))))
            disk.save(
                listOf(fourSource),
                mapOf(
                    fourSource.path to
                        FileAtoms(
                            mergedThree,
                            mapOf(mergedThree[0].id to tieOne, mergedThree[1].id to tieTwo),
                        ),
                ),
            )
            val afterTie = cache().restore(listOf(fourSource)).getValue(fourSource.path)
            assertEquals(mergedThree, afterTie.units)
            assertEquals(tieOne, afterTie.summary(mergedThree[0].id))
            assertEquals(tieTwo, afterTie.summary(mergedThree[1].id))
        }

    @Test fun `restoreInto ignores stale results when current becomes false or target updates mid-restore`() =
        runBlockingWithTimeout {
            val source = CodeFile("a.txt", "/src/a.txt", "one\ntwo")
            val units = sourceUnits(source.path, source.text, null)
            val cached = FileAtoms(units, mapOf(units.single().id to Summary.plain("Cached.")))
            cache().save(listOf(source), mapOf(source.path to cached))

            val staleView = ReviewAtoms()
            assertFalse(cache().restoreInto(staleView, listOf(source)) { false })
            assertNull(staleView.summaries)

            val racedView = ReviewAtoms()
            val newer = FileAtoms(units, mapOf(units.single().id to Summary.plain("Newer live run.")))
            val restored =
                cache().restoreInto(racedView, listOf(source)) {
                    // Simulate a live run saving a summary for this file while restore() was reading from disk.
                    racedView.save(AtomSummaries(mapOf(source.path to newer)), mapOf(source.path to source.fingerprint))
                    true
                }
            assertFalse(restored)
            assertEquals("Newer live run.", racedView.summaries!!.summary(units.single().id)?.text)
        }

    @Test fun `decode rejects malformed or mismatched entries and drops only invalid unit citations`() =
        runBlockingWithTimeout {
            val source = CodeFile("main.kt", "/src/main.kt", "fun first() = 1\n\nfun second() = 2\n")
            val declarations = listOf(AtomDeclaration("first", "function", 1..1), AtomDeclaration("second", "function", 3..3))
            val units = sourceUnits(source.path, source.text, declarations)
            val validSummary = Summary(listOf(SummarySegment("Valid.", listOf(Rows(1, 1)))))
            val badCitationSummary = Summary(listOf(SummarySegment("Out of unit.", listOf(Rows(99, 99)))))

            val diskCache = ReviewDiskCache(temp.root.toPath())
            val atomsCache = AtomSummaryCache(diskCache, "code")
            val slot = "atoms:code"
            val entryKey = reviewFingerprint("atoms-3", source.path, source.fingerprint)

            // 1. Out-of-range summary citation drops only that unit's summary, keeping valid siblings and unit structure.
            atomsCache.save(
                listOf(source),
                mapOf(source.path to FileAtoms(units, mapOf(units[0].id to validSummary, units[1].id to badCitationSummary))),
            )
            val withDroppedCitation = AtomSummaryCache(diskCache, "code").restore(listOf(source)).getValue(source.path)
            assertEquals(units, withDroppedCitation.units)
            assertEquals(validSummary, withDroppedCitation.summary(units[0].id))
            assertNull(withDroppedCitation.summary(units[1].id))

            // 2. Null evidenceText rejects non-empty cached units.
            val nullEvidenceSource =
                object : ReviewSource {
                    override val path: String = source.path
                    override val absolutePath: String = source.absolutePath
                    override val fingerprint: String = source.fingerprint
                    override val facts: List<String> = emptyList()
                }
            assertTrue(AtomSummaryCache(diskCache, "code").restore(listOf(nullEvidenceSource)).isEmpty())

            suspend fun writeRaw(raw: String) {
                diskCache.preload(slot)
                diskCache.results(slot, save = true) { results ->
                    results.getValue(ReviewDiskCache.ATOMS)[entryKey] = raw
                }
            }

            val baseValidJson = diskCache.results(slot) { it.getValue(ReviewDiskCache.ATOMS).getValue(entryKey) }!!

            fun mutateValidJson(mutate: (com.google.gson.JsonObject) -> Unit): String {
                val obj = JsonParser.parseString(baseValidJson).asJsonObject
                mutate(obj)
                return obj.toString()
            }

            val invalidPayloads =
                listOf(
                    "{not-json",
                    mutateValidJson { obj ->
                        obj
                            .getAsJsonArray("units")[0]
                            .asJsonObject
                            .getAsJsonArray("atoms")
                            .remove(0)
                    },
                    mutateValidJson { obj ->
                        obj
                            .getAsJsonArray("units")[0]
                            .asJsonObject
                            .getAsJsonArray("atoms")[0]
                            .asJsonObject
                            .addProperty("first", 0)
                    },
                    mutateValidJson { obj ->
                        obj
                            .getAsJsonArray("units")[0]
                            .asJsonObject
                            .getAsJsonArray("atoms")[0]
                            .asJsonObject
                            .addProperty("first", 3)
                    },
                    mutateValidJson { obj ->
                        obj
                            .getAsJsonArray("units")[0]
                            .asJsonObject
                            .getAsJsonArray("atoms")[0]
                            .asJsonObject
                            .addProperty("last", 99)
                    },
                    mutateValidJson { obj ->
                        val secondId =
                            obj
                                .getAsJsonArray("units")[0]
                                .asJsonObject
                                .getAsJsonArray("atoms")[0]
                                .asJsonObject["id"]
                                .asString
                        obj
                            .getAsJsonArray("units")[1]
                            .asJsonObject
                            .getAsJsonArray("atoms")[0]
                            .asJsonObject
                            .addProperty("id", secondId)
                    },
                    mutateValidJson { obj ->
                        obj
                            .getAsJsonArray("units")[0]
                            .asJsonObject
                            .getAsJsonArray("atoms")[0]
                            .asJsonObject
                            .addProperty("kind", "HUNK")
                    },
                )

            for (payload in invalidPayloads) {
                writeRaw(payload)
                assertTrue(
                    "Expected decode rejection for payload: $payload",
                    AtomSummaryCache(diskCache, "code").restore(listOf(source)).isEmpty(),
                )
            }

            // Sanity check: restoring the untouched valid JSON works again.
            writeRaw(baseValidJson)
            assertEquals(1, AtomSummaryCache(diskCache, "code").restore(listOf(source)).size)
        }
}
