package ru.krabikk.nntcschedule.v3

import com.tom_roush.pdfbox.cos.COSFloat
import java.util.zip.GZIPInputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.krabikk.nntcschedule.PdfTextItem
import ru.krabikk.nntcschedule.PdfRowRule
import ru.krabikk.nntcschedule.ParsedDay
import ru.krabikk.nntcschedule.ScheduleCsvCodec
import ru.krabikk.nntcschedule.PdfRuleCollector
import ru.krabikk.nntcschedule.PdfRulePoint
import ru.krabikk.nntcschedule.ScheduleEntity
import ru.krabikk.nntcschedule.ScheduleRepository

class DecemberPdfGeometryTest {
    @Test fun strictParserKeepsTheThreePracticeLessonsOnBothDates() {
        val (items, rules) = readFixture()
        val result = ScheduleTableParser.parse(items, rowRules = rules)
        assertTrue(result.error.orEmpty(), result.isValid)
        assertPractice(result.days)
    }

    @Test fun cataloguePreservesTheNeighbouringGroupsOwnSubgroups() {
        val (items, rules) = readFixture()
        val report = GroupCatalog.analyze(items, rules)
        assertTrue(GroupCatalogImportPolicy.mayReplace(report.groups.size, report.lessonCount, report.cleanCount))
        val target = report.groups.single { it.name == ScheduleTableParser.TARGET_GROUP }
        assertPractice(target.days)
        val neighbour = report.groups.single { it.name.equals("1МРП-26-3с", ignoreCase = true) }
        val second = neighbour.days.single { it.date.startsWith("2 декабря") }
        val electrical = second.lessons.single { it.number == 3 }
        assertEquals("Казанцева С.Б.", electrical.teacher)
        assertEquals("29", electrical.room)
        val third = neighbour.days.single { it.date.startsWith("3 декабря") }
        val periods = third.lessons.filter { it.number in 1..3 }
        assertEquals(listOf(1, 2, 3), periods.map { it.number })
        periods.forEach { period ->
            val subgroups = GroupSubgroupParser.parse(period)
            assertEquals(period.toString(), setOf("Казанцева С.Б.", "Ивкова М.Н."), subgroups.map { it.teacher }.toSet())
        }
    }

    private fun assertPractice(days: List<ParsedDay>) {
        assertEquals(listOf("2 декабря 2026 г.", "3 декабря 2026 г."), days.map { it.date })
        days.forEach { day ->
            assertEquals(day.toString(), listOf(1, 2, 3), day.lessons.map { it.number })
            assertEquals(day.toString(), listOf("08:10–09:40", "10:00–11:30", "11:50–13:20"), day.lessons.map { it.time })
            assertTrue(day.toString(), day.lessons.all {
                it.subject == "УП.04" && it.room == "54" && it.teacher == "Федурин В.И."
            })
        }
    }

    @Test fun correctedLessonsSurviveTheCsvUsedBeforeReplacingTheLegacyCache() {
        val (items, rules) = readFixture()
        val group = ScheduleTableParser.TARGET_GROUP
        val old = ScheduleTableParser.parse(items).days
        val corrected = ScheduleTableParser.parse(items, rowRules = rules).days
        val persisted = ScheduleCsvCodec.decode(ScheduleCsvCodec.encode(corrected, group), group)
        fun cacheRows(days: List<ParsedDay>) = days.flatMap { day ->
            day.lessons.map {
                ScheduleEntity(date = day.date, weekday = day.weekday, number = it.number,
                    time = it.time, room = it.room, subject = it.subject, teacher = it.teacher)
            }
        }
        val fresh = cacheRows(persisted)
        assertFalse(ScheduleRepository.areSchedulesEqual(cacheRows(old), fresh))
        assertTrue(ScheduleRepository.areSchedulesEqual(fresh.map { it.copy(id = 1) }, fresh))
        assertPractice(persisted)
    }

    @Test fun collectorUsesOnlyStrokedHorizontalSegmentsInPageCoordinates() {
        val collector = PdfRuleCollector()
        collector.startPage(2, cropLeft = 0f, cropTop = 595.2756f)
        fun op(name: String, vararg args: Float) = collector.process(name, args.map(::COSFloat)) { x, y ->
            PdfRulePoint(x + 5.55f, y + 500f)
        }
        op("m", 0f, 20f); op("l", 30.6f, 20f); op("n")
        op("m", 0f, 12.1056f); op("l", 30.6f, 12.1056f)
        op("m", 1f, 12f); op("l", 1f, 32f); op("S")
        val rule = collector.rowRules.single()
        assertEquals(2, rule.page)
        assertEquals(5.55f, rule.left, .001f)
        assertEquals(36.15f, rule.right, .001f)
        assertEquals(83.17f, rule.y, .001f)
    }

    /** Glyph baselines and painted rules from the published 2–3 Dec PDF (SHA-256 22a81564…). */
    private fun readFixture(): Pair<List<PdfTextItem>, List<PdfRowRule>> {
        val glyphs = mutableListOf<PdfTextItem>()
        val rules = mutableListOf<PdfRowRule>()
        GZIPInputStream(checkNotNull(javaClass.getResourceAsStream("/nntc_2026_12_02_03_geometry.tsv.gz")))
            .bufferedReader(Charsets.UTF_8).useLines { lines ->
                for (line in lines) {
                    val fields = line.split('\t', limit = 6)
                    if (fields[0] == "R") {
                        rules += PdfRowRule(fields[1].toInt(), fields[2].toFloat(), fields[3].toFloat(), fields[4].toFloat())
                    } else {
                        glyphs += PdfTextItem(fields[0].toInt(), fields[1], fields[2].toFloat(), fields[3].toFloat(),
                            fields[4].toFloat(), fields[5].toFloat())
                    }
                }
            }
        return glyphs to rules
    }
}
