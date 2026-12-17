package com.example.campus_inspection

import android.content.Context
import androidx.datastore.preferences.core.*
import androidx.datastore.preferences.preferencesDataStore
import androidx.room.*
import kotlinx.coroutines.flow.Flow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

val Context.settings by preferencesDataStore("inspector")
val NAME = stringPreferencesKey("name")
val SERVER = stringPreferencesKey("server")
val MAP = booleanPreferencesKey("map_consent")
const val DEFAULT_SERVER = "http://10.0.2.2:8765"
fun uuid() = UUID.randomUUID().toString()
fun now() = System.currentTimeMillis()
fun Context.photo(id: String): File {
    require(UUID.fromString(id).toString() == id)
    return File(File(filesDir, "photos").apply { mkdirs() }, "$id.jpg")
}
val stages = listOf("正常", "待处理", "处理中", "待复查", "已关闭")
fun transition(from: String, to: String) = when(from) {
    "待处理", "待复查" -> to == "处理中" || (from == "待复查" && to == "已关闭")
    "处理中" -> to == "待复查"
    else -> false
}

@Entity
data class Device(@PrimaryKey val id: String, val room: String, val name: String, val address: String)

data class Event(val status: String, val actor: String, val note: String, val photos: List<String>, val time: Long = now()) {
    fun json() = JSONObject().put("status", status).put("actor", actor).put("note", note)
        .put("photos", JSONArray(photos)).put("time", time)
}

fun JSONArray.strings() = List(length()) { getString(it) }

// 一次异常巡检对应一个工单。时间线只追加，保留每轮维修与复查的照片。
@Entity
data class Inspection(
    @PrimaryKey val id: String = uuid(), val deviceId: String, val room: String, val deviceName: String,
    val address: String, val inspector: String, val note: String, val photos: String,
    val category: String, val severity: String, val description: String, val advice: String,
    val status: String, val history: String, val time: Long = now(), val version: Int = 1,
    val tripId: String? = null, val pointTime: Long? = null
) {
    fun pictures() = photos.split(',').filter(String::isNotBlank)
    fun events() = JSONArray(history).let { a -> List(a.length()) { i ->
        val e = a.getJSONObject(i)
        Event(e.getString("status"), e.getString("actor"), e.getString("note"),
            e.getJSONArray("photos").strings(), e.getLong("time"))
    } }
    fun allPhotos() = pictures() + events().flatMap { it.photos }
    fun json() = JSONObject().put("id", id).put("deviceId", deviceId).put("room", room)
        .put("deviceName", deviceName).put("address", address).put("inspector", inspector)
        .put("note", note).put("photos", JSONArray(pictures())).put("category", category)
        .put("severity", severity).put("description", description).put("advice", advice)
        .put("status", status).put("history", JSONArray(history)).put("time", time).put("version", version)
    companion object {
        fun read(j: JSONObject) = with(j) {
            Inspection(getString("id"), getString("deviceId"), getString("room"), getString("deviceName"),
                getString("address"), getString("inspector"), getString("note"),
                getJSONArray("photos").strings().joinToString(","), getString("category"),
                getString("severity"), getString("description"), getString("advice"), getString("status"),
                getJSONArray("history").toString(), getLong("time"), getInt("version"))
        }
    }
}

@Entity
data class Pending(@PrimaryKey val id: String, val operationId: String, val version: Int,
                   val payload: String, val conflict: String = "")
@Entity
data class CursorState(@PrimaryKey val server: String, val cursor: Long)
@Entity
data class Trip(@PrimaryKey val id: String, val inspector: String, val start: Long, val end: Long = 0,
                val distance: Double = 0.0, val duration: Long = 0)
@Entity(primaryKeys = ["tripId", "time"])
data class Point(val tripId: String, val time: Long, val lat: Double, val lon: Double, val accuracy: Float, val segment: Int)

@Dao
abstract class InspectionDao {
    @Query("SELECT DISTINCT room FROM Device ORDER BY room") abstract fun rooms(): Flow<List<String>>
    @Transaction @Query("SELECT * FROM CatalogEntry WHERE room=:room")
    abstract fun inventory(room: String): Flow<Inventory?>
    @Query("SELECT updatedAt FROM CatalogEntry WHERE room=:room") abstract suspend fun updated(room: String): Long?
    @Upsert abstract suspend fun mark(entry: CatalogEntry)
    @Query("DELETE FROM Device WHERE room=:room") abstract suspend fun clear(room: String)
    @Insert abstract suspend fun insert(rows: List<Device>)

    @Transaction open suspend fun cache(rooms: Map<String, List<Device>>, started: Long) {
        require(rooms.isNotEmpty())
        for ((room, rows) in rooms) {
            // 全量请求与手动查询可能交错返回，保留较晚发起的查询。
            if ((updated(room) ?: 0) > started) continue
            require(room.isNotBlank() && rows.all { it.room == room && it.id.isNotBlank() &&
                it.name.isNotBlank() && it.address.isNotBlank() })
            clear(room)
            insert(rows)
            mark(CatalogEntry(room, false, started))
        }
    }

    @Query("SELECT * FROM Inspection ORDER BY time DESC") abstract fun records(): Flow<List<Inspection>>
    @Query("SELECT * FROM Inspection WHERE id=:id") abstract fun observe(id: String): Flow<Inspection?>
    @Query("SELECT * FROM Inspection WHERE id=:id") abstract suspend fun record(id: String): Inspection?
    @Upsert abstract suspend fun put(record: Inspection)
    @Upsert abstract suspend fun enqueue(pending: Pending)
    @Query("SELECT * FROM Pending") abstract fun queue(): Flow<List<Pending>>
    @Query("SELECT * FROM Pending WHERE id=:id") abstract suspend fun pending(id: String): Pending?
    @Query("DELETE FROM Pending WHERE operationId=:operationId") abstract suspend fun ack(operationId: String)
    @Query("SELECT cursor FROM CursorState WHERE server=:server") abstract suspend fun cursor(server: String): Long?
    @Upsert abstract suspend fun advance(cursor: CursorState)

    // 本地版本可以连续增加，上传快照包含从创建以来的全部事件。
    @Transaction open suspend fun save(row: Inspection) {
        val old = record(row.id)
        check((old?.version ?: 0) + 1 == row.version && (old == null || transition(old.status, row.status))) {
            "记录已更新，请重新查看"
        }
        val previous = pending(row.id)
        check(previous == null || previous.conflict.isBlank()) { "请先处理同步冲突" }
        put(row)
        enqueue(Pending(row.id, uuid(), row.version, row.json().toString()))
    }

    @Transaction open suspend fun merge(remote: Inspection, accept: Boolean = false) {
        val old = record(remote.id)
        val op = pending(remote.id)
        val incoming = remote.copy(tripId = old?.tripId, pointTime = old?.pointTime)
        if (op != null) {
            if (accept || op.payload == remote.json().toString()) ack(op.operationId)
            else {
                if (remote.version < op.version && old != null && old.events().take(remote.events().size) == remote.events()) return
                if (op.conflict.isNotEmpty() && JSONObject(op.conflict).getInt("version") > remote.version) return
                enqueue(op.copy(conflict = remote.json().toString()))
                return
            }
        }
        if (accept || old == null || old.version <= remote.version) put(incoming)
    }
    @Query("SELECT * FROM Trip ORDER BY start DESC") abstract fun trips(): Flow<List<Trip>>
    @Query("SELECT * FROM Point WHERE tripId=:id ORDER BY time") abstract fun points(id: String): Flow<List<Point>>
    @Upsert abstract suspend fun putTrip(row: Trip)
    @Upsert abstract suspend fun putPoint(row: Point)
    @Insert(onConflict = OnConflictStrategy.IGNORE) abstract suspend fun createTrip(row: Trip)
    // 延迟到达的采点与暂停快照不能将已结束的行程改回进行中。
    @Query("UPDATE Trip SET duration = MAX(duration, :duration), distance = MAX(distance, :distance) WHERE id=:id AND end=0")
    abstract suspend fun updateProgress(id: String, duration: Long, distance: Double)

    @Transaction open suspend fun recordPoint(point: Point, snapshot: Trip) {
        putPoint(point)
        updateProgress(snapshot.id, snapshot.duration, snapshot.distance)
    }
}

@Database(entities = [Device::class, CatalogEntry::class, Inspection::class, Pending::class, CursorState::class, Trip::class, Point::class],
    version = 2, exportSchema = false)
abstract class InspectionDatabase : RoomDatabase() {
    abstract fun dao(): InspectionDao
    companion object {
        @Volatile private var instance: InspectionDatabase? = null
        fun get(context: Context) = instance ?: synchronized(this) {
            instance ?: Room.databaseBuilder(context.applicationContext, InspectionDatabase::class.java,
                "campus.db").addMigrations(catalogMigration).addCallback(catalogSeed).build().also { instance = it }
        }
    }
}
