package com.example.campus_inspection

import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.room.*
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged

val presetRooms = linkedMapOf(
    "A203" to listOf("激光投影仪", "多媒体主机", "无线话筒", "空调"),
    "A204" to listOf("网络交换机", "实验台电源", "温湿度传感器"),
    "B301" to listOf("智慧黑板", "讲台控制器", "音响"),
    "B302" to listOf("门窗传感器", "照明设备")
)

// 保留空清单的更新时间，区分「服务器确认无设备」和「从未缓存」。
@Entity
data class CatalogEntry(@PrimaryKey val room: String, val preset: Boolean, val updatedAt: Long?)

data class Inventory(
    @Embedded val entry: CatalogEntry,
    @Relation(parentColumn = "room", entityColumn = "room") val devices: List<Device>
)

private fun seedCatalog(db: SupportSQLiteDatabase) {
    db.execSQL("INSERT INTO CatalogEntry(room,preset,updatedAt) SELECT DISTINCT room,0,NULL FROM Device")
    for ((room, names) in presetRooms) {
        if (db.query("SELECT 1 FROM CatalogEntry WHERE room=?", arrayOf(room)).use { it.moveToFirst() }) continue
        db.execSQL("INSERT INTO CatalogEntry(room,preset,updatedAt) VALUES(?,1,NULL)", arrayOf(room))
        names.forEachIndexed { index, name ->
            val number = (index + 1).toString().padStart(2, '0')
            db.execSQL("INSERT INTO Device(id,room,name,address) VALUES(?,?,?,?)",
                arrayOf("$room-$number", room, name, "$room 教室 · $number 号设备"))
        }
    }
}

val catalogSeed = object : RoomDatabase.Callback() {
    override fun onCreate(db: SupportSQLiteDatabase) = seedCatalog(db)
}

val catalogMigration = object : Migration(1, 2) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("CREATE TABLE CatalogEntry (room TEXT NOT NULL PRIMARY KEY, preset INTEGER NOT NULL, updatedAt INTEGER)")
        seedCatalog(db)
    }
}

const val LOCAL_PERMISSION = "android.permission.ACCESS_LOCAL_NETWORK"
fun Context.localAccess() = Build.VERSION.SDK_INT < 37 ||
    ContextCompat.checkSelfPermission(this, LOCAL_PERMISSION) == PackageManager.PERMISSION_GRANTED

// 校内 Wi-Fi 可能只能访问局域网，不能用公网连通性判断后端是否可达。
fun Context.hasNetwork() = getSystemService(ConnectivityManager::class.java)?.activeNetwork != null

fun Context.defaultNetworks() = callbackFlow {
    val manager = getSystemService(ConnectivityManager::class.java) ?: return@callbackFlow
    val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) { trySend(network) }
        override fun onLost(network: Network) { trySend(manager.activeNetwork) }
    }
    manager.registerDefaultNetworkCallback(callback)
    trySend(manager.activeNetwork)
    awaitClose { manager.unregisterNetworkCallback(callback) }
}.distinctUntilChanged()

enum class QueryState { IDLE, OFFLINE, NO_ACCESS, UPDATING, ONLINE, FAILED, CANCELLED }

suspend fun refreshDevices(dao: InspectionDao, fetch: () -> Map<String, List<Device>>): Boolean {
    val started = now()
    return try {
        val rooms = withContext(Dispatchers.IO) { fetch() }
        currentCoroutineContext().ensureActive()
        dao.cache(rooms, started)
        true
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        // 请求失败或清单不合法时，继续使用上一次完整的本机数据。
        false
    }
}
