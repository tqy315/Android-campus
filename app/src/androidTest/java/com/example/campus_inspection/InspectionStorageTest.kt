package com.example.campus_inspection

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test

class InspectionStorageTest {
    @Test fun tripSurvivesMissingGpsAndLateUpdates() = runBlocking {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(ctx, InspectionDatabase::class.java).build()
        try {
            val dao = db.dao()
            val trip = Trip(uuid(), "巡检员", 1000)
            dao.createTrip(trip)
            val record = Inspection(deviceId="D1", room="A203", deviceName="电脑", address="讲台",
                inspector=trip.inspector, note="", photos="", category="", severity="", description="",
                advice="", status="正常", history="[]", tripId=trip.id)
            dao.save(record)
            dao.save(record.copy(id=uuid(), time=record.time+100, status="待处理", category="其他"))
            val saved = trip.copy(end=6000, duration=3000)
            dao.putTrip(saved)
            dao.updateProgress(trip.id, 9000, 42.0)
            dao.createTrip(trip)
            assertEquals(saved, dao.trips().first().single())
            assertTrue(dao.points(trip.id).first().isEmpty())
            val rows = dao.records().first().filter { it.tripId == trip.id }
            assertEquals(2, rows.size)
            assertEquals(VisitCounts(1, 1, 0, 1), visitCounts(rows))
        } finally { db.close() }
    }

    @Test fun offlineChangesAndConflict() = runBlocking {
        val ctx=InstrumentationRegistry.getInstrumentation().targetContext
        val db=Room.inMemoryDatabaseBuilder(ctx,InspectionDatabase::class.java).build()
        try {
            val dao=db.dao()
            val history=JSONArray().put(Event("待处理","测试","异常",emptyList()).json())
            val first=Inspection(deviceId="D1",room="A203",deviceName="测试设备",address="一楼",
                inspector="测试",note="",photos="",category="其他",severity="低",description="故障",
                advice="",status="待处理",history=history.toString())
            dao.save(first)
            val old=dao.queue().first().single()
            val second=first.copy(version=2,status="处理中",history=history.put(
                Event("处理中","维修员","已接手",emptyList()).json()).toString())
            dao.save(second)
            dao.ack(old.operationId)
            assertEquals(2,dao.queue().first().single().version)
            dao.merge(first)
            assertEquals("",dao.pending(first.id)?.conflict)
            val other=second.copy(history=second.history.replace("维修员","另一位维修员"))
            dao.merge(other)
            assertTrue(dao.pending(first.id)!!.conflict.isNotBlank())
            assertEquals(second,dao.record(first.id))
            dao.merge(other,true)
            assertNull(dao.pending(first.id))
            assertEquals(other,dao.record(first.id))
        } finally {db.close()}
    }
}
