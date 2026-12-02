package ru.krabikk.nntcschedule

import android.app.Notification
import android.app.NotificationManager
import android.content.pm.ApplicationInfo
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import ru.krabikk.nntcschedule.v3.GroupInfoEntity
import ru.krabikk.nntcschedule.v3.GroupLessonEntity
import ru.krabikk.nntcschedule.v3.GroupScheduleDatabase
import ru.krabikk.nntcschedule.v3.GroupSubgroupEntity

@RunWith(AndroidJUnit4::class)
class StablePdfSyncAndroidTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val database get() = ScheduleDatabase.getInstance(context)
    private val catalog get() = GroupScheduleDatabase.get(context).groupScheduleDao()
    private val group = "2РПУ-25-1"
    private val dates = listOf("2 декабря 2026 г.", "3 декабря 2026 г.")
    private val times = listOf("08:10–09:40", "10:00–11:30", "11:50–13:20")
    private val wrong = "подгруппа/Ивкова М.Н. УП.04"

    @Test
    fun manualAndScheduledSyncRepairRoomAndOnlyWorkerNotifies() = runBlocking {
        assumeTrue("Uses a dedicated debug emulator and the official PDF for 2–3 December",
            InstrumentationRegistry.getArguments().getString("runStableDecemberSync") == "true" &&
                context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0 &&
                Build.HARDWARE in setOf("ranchu", "goldfish"))
        val work = WorkManager.getInstance(context)
        val notifications = context.getSystemService(NotificationManager::class.java)
        val name = "schedule_auto_update"
        assertTrue(notifications.areNotificationsEnabled())
        NotificationHelper.createChannel(context)
        assertTrue(work.getWorkInfosForUniqueWorkFlow(name).first().none { !it.state.isFinished })

        SettingsRepository.completeStudentProfile(context, group)
        SettingsRepository.setThemeMode(context, SettingsRepository.ThemeMode.DARK)
        SettingsRepository.setCheckInterval(context, 45)
        SettingsRepository.setDayStripEnabled(context, false)

        seedOldCache()
        SettingsRepository.recordManualAttempt(context)
        val manualTime = SettingsRepository.scheduleCheckTimes(context).first().manual
        val manual = withContext(Dispatchers.IO) { ScheduleRepository.updateSchedule(context, database) }
        assertTrue(manual.toString(), manual !is ScheduleUpdateResult.Error)
        assertRepairedCache()
        assertTrue(notifications.activeNotifications.none { it.id == 2001 })

        seedOldCache()
        val previousSuccess = SettingsRepository.scheduleCheckTimes(context).first().success
        try {
            ScheduleWorkScheduler.schedule(context, 45)
            val periodic = withTimeout(60_000) {
                work.getWorkInfosForUniqueWorkFlow(name).first { rows -> rows.any { !it.state.isFinished } }
                    .single { !it.state.isFinished }
            }
            withTimeout(90_000) {
                SettingsRepository.scheduleCheckTimes(context).first { it.success != previousSuccess && it.success != null }
            }
            withTimeout(10_000) {
                while (notifications.activeNotifications.none { it.id == 2001 }) delay(100)
            }
            val message = notifications.activeNotifications.single { it.id == 2001 }.notification.extras
            assertEquals("Автопроверка расписания", message.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString())
            assertRepairedCache()
            assertEquals(manualTime, SettingsRepository.scheduleCheckTimes(context).first().manual)

            ScheduleWorkScheduler.schedule(context, 45)
            val updated = withTimeout(10_000) {
                work.getWorkInfosForUniqueWorkFlow(name).first { rows ->
                    rows.any { it.id == periodic.id && it.generation > periodic.generation }
                }.single { it.id == periodic.id }
            }
            assertEquals(periodic.id, updated.id)

            notifications.cancel(2001)
            val unchanged = OneTimeWorkRequestBuilder<ScheduleUpdateWorker>()
                .addTag(ScheduleWorkScheduler.PERIODIC_TAG).build()
            work.enqueue(unchanged)
            val result = withTimeout(90_000) {
                work.getWorkInfoByIdFlow(unchanged.id).first { it?.state?.isFinished == true }
            }
            assertEquals(WorkInfo.State.SUCCEEDED, result?.state)
            assertEquals("no_changes", result?.outputData?.getString("result"))
            assertTrue(notifications.activeNotifications.none { it.id == 2001 })

            assertEquals(group, SettingsRepository.getSelectedGroup(context).first())
            assertEquals(true, SettingsRepository.getProfileSetupCompleted(context).first())
            assertEquals(SettingsRepository.ThemeMode.DARK, SettingsRepository.getThemeMode(context).first())
            assertEquals(45L, SettingsRepository.getCheckInterval(context).first())
            assertFalse(SettingsRepository.getDayStripEnabled(context).first())
        } finally {
            work.cancelUniqueWork(name).result.get()
            notifications.cancel(2001)
        }
    }


    @Test
    fun novemberPdfRetainsTheCampusRoomInBothParsers() = runBlocking {
        assumeTrue(
            InstrumentationRegistry.getArguments().getString("runStableNovemberPdf") == "true" &&
                Build.HARDWARE in setOf("ranchu", "goldfish")
        )
        com.tom_roush.pdfbox.android.PDFBoxResourceLoader.init(context)
        val parsed = withContext(Dispatchers.IO) {
            PdfParser.parse(java.io.File(context.cacheDir, "task53-november.pdf").readBytes())
        }
        assertTrue(parsed.rowRules.isNotEmpty())
        val strict = ru.krabikk.nntcschedule.v3.ScheduleTableParser.parse(parsed.items, rowRules = parsed.rowRules)
        assertTrue(strict.error.orEmpty(), strict.isValid)
        val groups = ru.krabikk.nntcschedule.v3.GroupCatalog.analyze(parsed.items, parsed.rowRules)
        val target = groups.groups.single { it.name == group }
        for (days in listOf(strict.days, target.days)) {
            val lessons = days.single { it.date.startsWith("24 ноября") }.lessons.filter {
                it.teacher == "Булатова Т.М." && it.subject == "Информатика и вычислительная техника"
            }
            assertEquals(2, lessons.size)
            assertTrue(lessons.all { it.room == "1 корпус, 409" })
        }
    }

    private suspend fun seedOldCache() {
        val old = dates.flatMapIndexed { day, date ->
            times.mapIndexed { period, time ->
                ScheduleEntity(
                    date = date, weekday = if (day == 0) "СРЕДА" else "ЧЕТВЕРГ",
                    number = period + 1, time = time, room = "54",
                    subject = if (day == 1 && period < 2) wrong else "УП.04",
                    teacher = "Федурин В.И."
                )
            }
        }
        database.scheduleDao().replaceAll(old)
        catalog.replaceCatalog(
            listOf(GroupInfoEntity(group, "STRUCTURAL_OK", old.size, 0)),
            old.map {
                GroupLessonEntity(groupName = group, date = it.date, weekday = it.weekday,
                    number = it.number, time = it.time, subject = it.subject, room = it.room, teacher = it.teacher)
            },
            listOf(GroupSubgroupEntity(group, dates.last(), 1, 2, wrong, "41", "Ивкова М.Н."))
        )
    }

    private suspend fun assertRepairedCache() {
        val legacy = database.scheduleDao().getAll().groupBy { it.date }
        val groups = catalog.lessonsForGroup(group).groupBy { it.date }
        val expected = times.mapIndexed { index, time -> listOf(index + 1, time, "УП.04", "54", "Федурин В.И.") }
        for (date in dates) {
            assertEquals(expected, legacy.getValue(date).sortedBy { it.number }
                .map { listOf(it.number, it.time, it.subject, it.room, it.teacher) })
            assertEquals(expected, groups.getValue(date).sortedBy { it.number }
                .map { listOf(it.number, it.time, it.subject, it.room, it.teacher) })
        }
        val subgroups = catalog.observeSubgroups().first()
        assertFalse(subgroups.any { it.groupName == group && it.date in dates })
        val neighbor = subgroups.filter {
            it.groupName.equals("1МРП-26-3с", ignoreCase = true) && it.date == dates.last()
        }.groupBy { it.number }
        for (period in 1..3) {
            assertEquals(setOf("Казанцева С.Б.", "Ивкова М.Н."), neighbor.getValue(period).map { it.teacher }.toSet())
        }
    }
}
