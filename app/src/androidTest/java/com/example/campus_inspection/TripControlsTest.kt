package com.example.campus_inspection

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class TripControlsTest {
    @get:Rule val ui = createComposeRule()

    @Test fun singleTripAcrossScreens() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        val db = Room.inMemoryDatabaseBuilder(ctx, InspectionDatabase::class.java).build()
        val vm = InspectionController(ctx, db.dao())
        val tracker = vm.tracker
        tracker.permissionRequested = true
        val begin = { vm.beginTrip("测试") {} }
        fun tap(text: String) { ui.onNodeWithText(text).performClick() }
        try {
            ui.setContent {
                MaterialTheme {
                    if (vm.confirmEnd) FinishTripDialog(vm, emptyList())
                    Column {
                        when (vm.tab) {
                            0 -> Home(vm, "测试", emptyList(), 0, "本机", begin)
                            1 -> Tasks(vm, emptyList(), "测试", begin) {}
                            3 -> TripScreen(vm, emptyList(), false, emptyList(), begin) {}
                        }
                    }
                }
            }
            tap("开始巡检")
            ui.onNodeWithText("巡检进行中").assertIsDisplayed()
            val id = ui.runOnIdle { tracker.active!!.id }
            ui.runOnIdle { begin(); vm.tab = 0 }
            tap("返回巡检")
            tap("暂停巡检")
            val frozen = ui.runOnIdle { tracker.duration() }
            tap("查看地图  ›")
            ui.runOnIdle { assertEquals(frozen, tracker.duration()) }
            tap("继续巡检")
            ui.runOnIdle { assertEquals(id, tracker.active!!.id); assertFalse(tracker.paused) }
            tap("结束巡检")
            tap("取消")
            ui.runOnIdle { assertEquals(id, tracker.active!!.id); vm.openTasks() }
            tap("结束巡检")
            tap("确认结束")
            ui.waitUntil(10000) { vm.selectedTrip == id }
            ui.onNodeWithText("巡检总结").assertIsDisplayed()
            ui.runOnIdle { assertNull(tracker.active) }
            val saved = runBlocking { db.dao().trips().first().single() }
            assertEquals(id, saved.id)
            assertTrue(saved.end >= saved.start)
        } finally {
            ui.runOnIdle { tracker.detach() }
            db.close()
        }
    }
}
