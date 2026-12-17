package com.example.campus_inspection

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.*
import java.net.ServerSocket
import java.net.InetAddress
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class DeviceCatalogTest {
    @get:Rule val ui = createComposeRule()
    private val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application

    @Test fun freshOfflineAndUnavailableBackend() {
        val db = Room.inMemoryDatabaseBuilder(app, InspectionDatabase::class.java).addCallback(catalogSeed).build()
        val vm = InspectionController(app, db.dao())
        var online = false
        try {
            ui.setContent {
                MaterialTheme {
                    Tasks(vm, emptyList(), "巡检员", {}) {
                        vm.search("http://127.0.0.1:1", online, true)
                    }
                }
            }
            for ((room, count) in mapOf("A203" to 4, "A204" to 3, "B301" to 3, "B302" to 2)) {
                ui.runOnIdle { vm.changeRoom(room) }
                ui.onNodeWithText("查询设备").performScrollTo().performClick()
                ui.waitUntil(5000) {
                    ui.onAllNodesWithText("$room  ·  $count 台设备").fetchSemanticsNodes().isNotEmpty()
                }
                ui.onNodeWithText("离线查询").assertExists()
                ui.onNodeWithText("预置设备").assertExists()
            }
            online = true
            ui.onNodeWithText("查询设备").performClick()
            ui.waitUntil(10000) { vm.query == QueryState.FAILED }
            ui.onNodeWithText("重新查询").assertExists()
            ui.onNodeWithText("B302  ·  2 台设备").assertExists()
            ui.runOnIdle { vm.changeRoom("未知"); vm.search("", true, false) }
            ui.onNodeWithText("未授权本地网络").assertExists()
            ui.onNodeWithText("本机没有该教室", substring = true).assertExists()
        } finally {
            ui.runOnIdle { vm.changeRoom("") }
            ui.waitForIdle()
            db.close()
        }
    }

    @Test fun downloadedRoomsRemainAvailableAndInvalidUpdatesRollBack() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(app, InspectionDatabase::class.java).addCallback(catalogSeed).build()
        try {
            val dao = db.dao()
            val fresh = Device("B302-01", "B302", "新照明设备", "讲台")
            val extra = Device("C101-01", "C101", "风扇", "前排")
            assertTrue(refreshDevices(dao) { mapOf("B302" to listOf(fresh), "C101" to listOf(extra)) })
            val stamp = dao.updated("B302")!!
            assertFalse(refreshDevices(dao) {
                mapOf("B302" to emptyList(), "C101" to listOf(extra, extra))
            })
            assertFalse(refreshDevices(dao) { error("断开连接") })
            dao.cache(mapOf("B302" to emptyList()), stamp - 1)
            assertEquals(stamp, dao.updated("B302"))
            assertEquals(listOf(fresh), dao.inventory("B302").first()!!.devices)
            assertEquals(listOf(extra), dao.inventory("C101").first()!!.devices)
            assertTrue("C101" in dao.rooms().first())
        } finally { db.close() }
    }

    private suspend fun withBackend(responses: Map<String, String?>, test: suspend (String) -> Unit) = coroutineScope {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 8000
            val response = async(Dispatchers.IO) {
                for ((path, json) in responses) server.accept().use { socket ->
                    socket.soTimeout = 5000
                    val input = socket.getInputStream().bufferedReader()
                    assertTrue(input.readLine().startsWith("GET $path "))
                    while (!input.readLine().isNullOrEmpty()) { }
                    val status = if (json == null) "404 Not Found" else "200 OK"
                    val body = json.orEmpty().toByteArray()
                    socket.getOutputStream().apply {
                        write("HTTP/1.1 $status\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray())
                        write(body)
                        flush()
                    }
                }
            }
            test("http://127.0.0.1:${server.localPort}")
            response.await()
        }
    }

    @Test fun legacyBackendUpdatesEveryPresetRoom() = runBlocking {
        val replies = linkedMapOf<String, String?>("/api/catalog" to null)
        for (room in presetRooms.keys) replies["/api/tasks?room=$room"] = """{"room":"$room","tasks":[]}"""
        withBackend(replies) { root ->
            val catalog = withContext(Dispatchers.IO) { CampusApi(root).catalog() }
            assertEquals(presetRooms.keys, catalog.keys)
            assertTrue(catalog.values.all { it.isEmpty() })
        }
    }

    @Test fun onlineCatalogThenOfflineLookup() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(app, InspectionDatabase::class.java).addCallback(catalogSeed).build()
        val vm = InspectionController(app, db.dao())
        try {
            val json = """{"rooms":{"A203":[],"B302":[{"id":"B302-01","deviceName":"更新后的设备","location":"教室"}]}}"""
            withBackend(mapOf("/api/catalog" to json)) { vm.updateCatalog(it) }
            vm.changeRoom("B302")
            vm.search("", false, true)
            assertEquals(QueryState.OFFLINE, vm.query)
            val inventory = db.dao().inventory(vm.room).first()!!
            assertNotNull(inventory.entry.updatedAt)
            assertEquals("更新后的设备", inventory.devices.single().name)
            assertTrue(db.dao().inventory("A203").first()!!.devices.isEmpty())
        } finally { db.close() }
    }

    private suspend fun InspectionDatabase.withTestDb(block: suspend (InspectionDatabase) -> Unit) {
        try { block(this) } finally { close() }
    }

    @Test fun migrateLegacyCacheAndKeepEmptyRoomsOnRestart() = runBlocking {
        val file = "catalog-test-${uuid()}.db"
        fun open() = Room.databaseBuilder(app, InspectionDatabase::class.java, file)
            .addMigrations(catalogMigration).addCallback(catalogSeed).build()
        val trip = Trip(uuid(), "迁移测试", 100, 200)
        val legacy = Device("A203-01", "A203", "原有设备", "旧地址")
        try {
            // 仅在独立的临时测试库构造旧版表结构。
            Room.databaseBuilder(app, InspectionDatabase::class.java, file).build().withTestDb { db ->
                db.dao().insert(listOf(legacy))
                db.dao().putTrip(trip)
                db.openHelper.writableDatabase.apply {
                    execSQL("DROP TABLE CatalogEntry")
                    version = 1
                }
            }
            open().withTestDb { db ->
                val dao = db.dao()
                val old = dao.inventory("A203").first()!!
                assertFalse(old.entry.preset)
                assertEquals(listOf(legacy), old.devices)
                assertEquals(trip, dao.trips().first().single())
                assertEquals(3, dao.inventory("A204").first()!!.devices.size)
                dao.cache(mapOf("A204" to emptyList()), 123)
            }
            open().withTestDb { db ->
                val empty = db.dao().inventory("A204").first()!!
                assertTrue(empty.devices.isEmpty())
                assertEquals(123L, empty.entry.updatedAt)
            }
        } finally { app.deleteDatabase(file) }
    }
}
