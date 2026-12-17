package com.example.campus_inspection

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.*
import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.location.*
import android.os.*
import android.provider.Settings
import androidx.core.net.toUri
import androidx.compose.foundation.lazy.items
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.datastore.preferences.core.edit
import kotlin.math.*

class TripRecorder(private val context: Context, private val dao: InspectionDao, private val scope: CoroutineScope) : LocationListener {
    private val gps = context.getSystemService(LocationManager::class.java)
    var active by mutableStateOf<Trip?>(null)
        private set
    var hint by mutableStateOf("等待 GPS 定位")
        private set
    var paused by mutableStateOf(false)
        private set
    var position by mutableStateOf<Point?>(null)
        private set
    var permissionRequested = false
    private var preview = false
    private var listening = false
    private var running = false
    private var since = 0L
    private var segment = 0
    private var last: Point? = null
    private var lastFixNanos = 0L
    private var timer: Job? = null

    fun hasPermission() = context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) ==
        android.content.pm.PackageManager.PERMISSION_GRANTED
    fun duration() = (active?.duration ?: 0L) + if (running) SystemClock.elapsedRealtime() - since else 0L
    fun recentTime() = last?.takeIf {
        running && it.segment == segment && now() - it.time in 0..30_000 && it.accuracy <= 30
    }?.time

    private fun awaitFix() {
        timer?.cancel()
        timer = scope.launch {
            delay(20_000)
            if (!listening) return@launch
            hint = "GPS 定位超时，请移至开阔处"
            if (running) segment++
            position = null
        }
    }

    fun setPreview(visible: Boolean) {
        preview = visible
        if (active != null) return
        if (visible) resume() else detach()
    }

    fun start(name: String) {
        if (active != null || name.isBlank()) return
        last = null
        paused = false
        val trip = Trip(uuid(), name.trim(), now())
        active = trip
        scope.launch { dao.createTrip(trip) }
        resume()
    }

    fun pause() {
        if (active == null || paused || saving) return
        paused = true
        detach()
        hint = "已暂停计时和定位"
    }

    fun continueTrip() {
        if (active == null || !paused || saving) return
        paused = false
        resume()
    }

    // 行程计时独立于 GPS 可用性，未授权时也能在室内完成巡检。
    @SuppressLint("MissingPermission")
    fun resume() {
        if (saving || paused || (active == null && !preview)) return
        if (active != null && !running) {
            since = SystemClock.elapsedRealtime()
            segment++
            running = true
        }
        if (!hasPermission()) {
            unsubscribe()
            position = null
            hint = if (active == null) "允许精确位置后可查看当前位置" else "未授权定位，巡检记录仍会保存"
            return
        }
        try {
            if (!gps.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                hint = "系统定位已关闭，请打开定位设置"
                position = null
            }
            if (!listening) {
                val enabled = gps.isProviderEnabled(LocationManager.GPS_PROVIDER)
                position = null
                if (enabled) {
                    hint = "正在获取 GPS 位置"
                    // 缓存只供地图预览，绝不作为行程起点写入数据库。
                    gps.getLastKnownLocation(LocationManager.GPS_PROVIDER)?.let { p ->
                        val age = SystemClock.elapsedRealtimeNanos() - p.elapsedRealtimeNanos
                        if (usableFix(age, p.accuracy, 60)) {
                            position = Point("", p.time, p.latitude, p.longitude, p.accuracy, 0)
                            hint = "最近位置 · 正在更新"
                        }
                    }
                }
                gps.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, this, Looper.getMainLooper())
                listening = true
                if (enabled) awaitFix()
            }
        } catch (_: Exception) {
            unsubscribe()
            position = null
            hint = "定位不可用，请检查精确位置权限和 GPS"
        }
    }

    private fun unsubscribe() {
        timer?.cancel()
        if (listening) gps.removeUpdates(this)
        listening = false
    }

    fun detach() {
        unsubscribe()
        if (running) {
            val snapshot = active?.copy(duration = duration())
            active = snapshot
            running = false
            if (snapshot != null) scope.launch { dao.updateProgress(snapshot.id, snapshot.duration, snapshot.distance) }
        }
    }

    var saving by mutableStateOf(false)
        private set

    fun stop(onSaved: (String) -> Unit) {
        if (active == null || saving) return
        saving = true
        detach()
        val saved = checkNotNull(active).copy(end = now())
        scope.launch {
            try {
                dao.putTrip(saved)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                paused = true
                hint = "行程未保存，请重试"
                context.tell(hint)
                return@launch
            } finally {
                saving = false
            }
            active = null
            last = null
            paused = false
            position = null
            hint = "行程已保存"
            onSaved(saved.id)
        }
    }

    override fun onProviderDisabled(provider: String) {
        timer?.cancel()
        hint = "系统定位已关闭，请打开定位设置"
        position = null
        segment++
    }

    override fun onProviderEnabled(provider: String) {
        hint = "正在获取 GPS 位置"
        awaitFix()
    }

    @Deprecated("兼容旧设备")
    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}

    override fun onLocationChanged(p: Location) {
        if (!listening || p.elapsedRealtimeNanos <= lastFixNanos) return
        val age = SystemClock.elapsedRealtimeNanos() - p.elapsedRealtimeNanos
        if (!usableFix(age, p.accuracy, 15)) {
            hint = "信号较弱，等待更精确的位置"
            return
        }
        lastFixNanos = p.elapsedRealtimeNanos
        val previous = position
        if (previous != null) {
            val dt = p.time - previous.time
            if (dt < 0 || (dt in 0..15_000 && distance(previous, p) > max(35f, dt * 0.012f))) return
            if (running && dt > 20_000) segment++
        }
        awaitFix()
        hint = "GPS 精度约 ${p.accuracy.roundToInt()} 米"
        position = Point("", p.time, p.latitude, p.longitude, p.accuracy, segment)
        val trip = active ?: return
        if (!running || p.elapsedRealtimeNanos / 1_000_000 < since) return
        val a = last
        var delta = 0f
        if (a != null && a.segment == segment) {
            if (p.time <= a.time) return
            delta = distance(a, p)
            if (delta < minMove(a.accuracy, p.accuracy)) return
        }
        val sample = Point(trip.id, p.time, p.latitude, p.longitude, p.accuracy, segment)
        last = sample
        val updated = trip.copy(distance = trip.distance + delta)
        active = updated
        val snapshot = updated.copy(duration = duration())
        scope.launch { dao.recordPoint(sample, snapshot) }
    }

    private fun distance(a: Point, b: Location): Float {
        val result = FloatArray(1)
        Location.distanceBetween(a.lat, a.lon, b.latitude, b.longitude, result)
        return result[0]
    }
}

internal fun usableFix(ageNanos: Long, accuracy: Float, maxSeconds: Long) =
    ageNanos in 0L..(maxSeconds * 1_000_000_000L) && accuracy > 0 && accuracy <= 50

internal fun minMove(oldAccuracy: Float, newAccuracy: Float) =
    ((oldAccuracy + newAccuracy) / 4f).coerceIn(3f, 12f)

@Composable
fun TripScreen(vm: InspectionController, records: List<Inspection>, consent: Boolean, queue: List<Pending>, begin: () -> Unit, requestFix: () -> Unit) {
    val ctx = LocalContext.current
    val tracker = vm.tracker
    val dao = vm.dao
    val trips by remember { dao.trips() }.collectAsState(emptyList())
    val history = vm.selectedTrip
    var sketch by rememberSaveable { mutableStateOf(false) }
    val useMap = mapAvailable && consent && !sketch
    var ask by remember { mutableStateOf(false) }
    val active = tracker.active
    val trip = if (history == null) active else trips.find { it.id == history }
    val scope = rememberCoroutineScope()
    val id = trip?.id.orEmpty()
    val rows = records.filter { it.tripId == id }
    val points by key(id) { remember(id) { dao.points(id) }.collectAsState(emptyList()) }
    val full = vm.fullMap
    val list = key(history) { androidx.compose.foundation.lazy.rememberLazyListState() }
    val live = history == null
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle

    DisposableEffect(live, lifecycle) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            when (event) {
                androidx.lifecycle.Lifecycle.Event.ON_RESUME -> tracker.setPreview(live)
                androidx.lifecycle.Lifecycle.Event.ON_STOP -> tracker.setPreview(false)
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer); tracker.setPreview(false) }
    }
    LaunchedEffect(live) {
        if (live && !tracker.hasPermission() && !tracker.permissionRequested) requestFix()
    }

    val millis = tripElapsed(tracker)
    fun selectTrip(value: String?) {
        vm.selectedTrip = value
    }
    if (!full) Bar(if (live) "巡检轨迹" else "巡检总结", if (!live) ({ selectTrip(null) }) else null) {
        if (live) TextButton(onClick = {
            val intent = if (tracker.hasPermission()) Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)
            else Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:${ctx.packageName}".toUri())
            ctx.startActivity(intent)
        }) { Text("定位设置") }
    }
    androidx.activity.compose.BackHandler(full || !live) {
        if (full) vm.fullMap = false else selectTrip(null)
    }
    if (ask) Confirm("启用高德地图", "请先阅读高德地图隐私政策。启用后地图 SDK 将按政策处理设备及网络信息。取消后仍可使用示意图。", { ask = false }) {
        ask = false
        scope.launch { ctx.settings.edit { it[MAP] = true }; sketch = false }
    }
    val status = if (live) tracker.hint else trip?.let { "${it.inspector} · ${stamp(it.start)}" } ?: "正在读取路线"
    val actions: @Composable () -> Unit = {
        if (live) TripControls(vm, begin)
    }
    val stats: @Composable () -> Unit = {
        TripStats(trip?.distance ?: 0.0, if (live && active != null) millis else trip?.duration ?: 0L, points.size)
    }
    val mapContent: @Composable BoxScope.() -> Unit = {
        if (!live && points.isEmpty()) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Glyph(Symbol.MAP, sizeDp = 32)
                Spacer(Modifier.height(8.dp))
                Title("暂无有效轨迹", 16)
                Caption("本次巡检的设备记录已保留")
            }
        } else if (useMap) key(id) {
            TripMap(points, rows, if (live) tracker.position else null, !live, full,
                open = { vm.fullMap = false; vm.detail = it },
                locate = requestFix,
                failure = { sketch = true; ctx.tell("地图暂不可用，已切换到示意图") })
        } else Sketch(points, rows, !live)
        if (live || points.isNotEmpty()) Surface(Modifier.align(Alignment.TopEnd).padding(10.dp), shape = CircleShape, color = Color.White, shadowElevation = 3.dp) {
            TextButton(onClick = { vm.fullMap = !full }) { Text(if (full) "退出全屏" else "全屏") }
        }
    }
    if (full) {
        Column(Modifier.fillMaxSize()) {
            Box(Modifier.fillMaxWidth().weight(1f).background(Mint), contentAlignment = Alignment.Center, content = mapContent)
            Column(Modifier.background(Color.White).padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Caption(status, Pine)
                stats()
                actions()
            }
        }
        return
    }
    androidx.compose.foundation.lazy.LazyColumn(
        state = list, modifier = Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp, 4.dp, 16.dp, 32.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Column(Modifier.fillMaxWidth().clip(Round).background(Color.White)) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp).heightIn(min = 48.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f)) { Caption(status, Pine) }
                    if (mapAvailable && (live || points.isNotEmpty())) TextButton(onClick = {
                        if (useMap) sketch = true else if (consent) sketch = false else ask = true
                    }) { Text(if (useMap) "查看示意" else "高德地图") }
                }
                if (mapAvailable && !consent) TextButton(onClick = {
                    ctx.startActivity(Intent(Intent.ACTION_VIEW, "https://lbs.amap.com/pages/privacy/".toUri()))
                }) { Text("高德地图隐私政策") }
                Box(Modifier.fillMaxWidth().height(if (!live && points.isEmpty()) 130.dp else 330.dp).background(Mint),
                    contentAlignment = Alignment.Center, content = mapContent)
                Box(Modifier.padding(vertical = 15.dp)) { stats() }
            }
        }
        if (live) item { actions() }
        if (trip != null) {
            item { VisitSummary(trip, rows, queue) }
            items(rows, key = { "record-" + it.id }) { row ->
                RecordCard(row, queue.find { it.id == row.id }) { vm.detail = row.id }
            }
        }
        if (!live) {
            item { Action("返回巡检页") { vm.openTasks() } }
            return@LazyColumn
        }
        item { Title("历史行程") }
        val saved = trips.filter { it.id != active?.id }
        if (saved.isEmpty()) item { Empty("还没有行程", "保存后可在这里回看路线与相关记录。", Symbol.MAP) }
        items(saved, key = { it.id }) { row ->
            Panel(click = { selectTrip(row.id) }) {
                Title(stamp(row.start) + "    " + row.inspector, 16)
                Caption("${row.distance.toInt()} 米  ·  ${row.duration / 1000} 秒  ·  " + if (row.end == 0L) "上次中断" else "查看路线 ›")
            }
        }
    }
}

@Composable fun TripStats(distance:Double,ms:Long,size:Int) {
    Row(Modifier.fillMaxWidth(),Arrangement.SpaceEvenly) {
        val sec=ms/1000
        listOf("行走距离" to "${distance.roundToInt()} m","用时" to "%02d:%02d:%02d".format(sec/3600,sec/60%60,sec%60),"轨迹点" to "$size").forEach {
            Column(horizontalAlignment=Alignment.CenterHorizontally) {Title(it.second,17);Caption(it.first)}
        }
    }
}

@Composable fun Sketch(points:List<Point>,rows:List<Inspection>,history:Boolean) {
    Canvas(Modifier.fillMaxSize()) {
        val step=24.dp.toPx()
        for(i in 0..(size.width/step).toInt()) drawLine(Line,Offset(i*step,0f),Offset(i*step,size.height),2f)
        for(i in 0..(size.height/step).toInt()) drawLine(Line,Offset(0f,i*step),Offset(size.width,i*step),2f)
        if(points.isEmpty()) return@Canvas
        val x=points.minOf{it.lon};val y=points.minOf{it.lat}
        val ratio=cos(Math.toRadians(points.first().lat))
        val dx=(points.maxOf{it.lon}-x)*ratio;val dy=points.maxOf{it.lat}-y
        val scale=.8*min(size.width/max(dx,1e-6),size.height/max(dy,1e-6))
        val positions=points.map {center+Offset((((it.lon-x)*ratio-dx/2)*scale).toFloat(),((dy/2-it.lat+y)*scale).toFloat())}
        for(i in 1 until points.size) if(points[i-1].segment==points[i].segment)
            drawLine(Pine,positions[i-1],positions[i],4.dp.toPx(),StrokeCap.Round)
        fun pin(i:Int,c:Color) {drawCircle(Color.White,8.dp.toPx(),positions[i]);drawCircle(c,6.dp.toPx(),positions[i])}
        pin(0,Pine)
        if(points.size>1) pin(points.lastIndex,if(history) Red else Blue)
        rows.forEach {r->val i=points.indexOfFirst {it.time==r.pointTime};if(i>=0) pin(i,if(r.status=="正常") Pine else Red)}
    }
    if(points.isEmpty()) Column(horizontalAlignment=Alignment.CenterHorizontally) {
        Glyph(Symbol.PIN,Pine,38);Spacer(Modifier.height(10.dp));Caption("开始记录后显示路线",Pine)
    }
}
