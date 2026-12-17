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
import android.os.Bundle
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import android.app.Application
import android.content.Context
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.*
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.semantics.*
import androidx.datastore.preferences.core.*
import androidx.lifecycle.*
import androidx.work.WorkManager
import androidx.work.WorkInfo
import java.net.URI
import java.util.Calendar

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val controller = ViewModelProvider(this)[InspectionController::class.java]
        setContent {
            MaterialTheme(colorScheme = lightColorScheme(primary = Pine, background = Paper,
                surface = Color.White, onSurface = Ink, onBackground = Ink, outline = Muted,
                primaryContainer = Mint, surfaceContainerHigh = Color.White)) {
                CampusApp(controller)
            }
        }
    }
}

fun Context.tell(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
class InspectionController(app: Application, val dao: InspectionDao) : AndroidViewModel(app) {
    constructor(app: Application) : this(app, InspectionDatabase.get(app).dao())
    val tracker = TripRecorder(app, dao, viewModelScope)
    var tab by mutableIntStateOf(0)
    var fullMap by mutableStateOf(false)
    var selectedTrip by mutableStateOf<String?>(null)
    var confirmEnd by mutableStateOf(false)

    fun showRoute(id: String? = null) {
        selectedTrip = id
        fullMap = false
        tab = 3
    }

    fun openTasks() {
        selectedTrip = null
        fullMap = false
        tab = 1
    }

    fun beginTrip(name: String, requestFix: () -> Unit) {
        if (name.isBlank()) {
            config = true
            return
        }
        if (tracker.saving) return
        val starting = tracker.active == null
        val resuming = tracker.paused
        if (starting) tracker.start(name) else if (resuming) tracker.continueTrip()
        if (tab == 0) openTasks()
        if ((starting || resuming) && !tracker.hasPermission() && !tracker.permissionRequested) requestFix()
    }
    var filter by mutableStateOf("全部")
    var detail by mutableStateOf<String?>(null)
    var form by mutableStateOf<Device?>(null)
    var config by mutableStateOf(false)
    var room by mutableStateOf("A203")
    var query by mutableStateOf(QueryState.IDLE)
        private set
    val loading get() = query == QueryState.UPDATING
    private var request: Job? = null
    private var api: CampusApi? = null

    fun history(status: String) { filter = status; tab = 2 }
    fun cancel() {
        request?.cancel()
        val old = api
        api = null
        if (old != null) viewModelScope.launch(Dispatchers.IO) { old.cancel() }
        query = QueryState.CANCELLED
    }
    fun changeRoom(value: String) {
        if (loading) cancel()
        room = value.take(18)
        query = QueryState.IDLE
    }

    fun search(root: String, connected: Boolean, allowed: Boolean) {
        val key = room.trim().uppercase()
        if (loading || key.isBlank()) return
        room = key
        query = when {
            !connected -> QueryState.OFFLINE
            !allowed -> QueryState.NO_ACCESS
            else -> QueryState.UPDATING
        }
        if (!loading) return
        val client = CampusApi(root)
        api = client
        request = viewModelScope.launch {
            val success = refreshDevices(dao) { mapOf(key to client.tasks(key)) }
            ensureActive()
            api = null
            query = if (success) QueryState.ONLINE else QueryState.FAILED
        }
    }

    fun disconnected() {
        if (loading) cancel()
        if (query != QueryState.IDLE) query = QueryState.OFFLINE
    }

    suspend fun updateCatalog(root: String) {
        val selected = room
        val started = now()
        if (refreshDevices(dao, CampusApi(root)::catalog) && (dao.updated(selected) ?: 0) >= started &&
            room == selected &&
            query in listOf(QueryState.OFFLINE, QueryState.FAILED, QueryState.NO_ACCESS)) {
            query = QueryState.ONLINE
        }
    }
    override fun onCleared() { tracker.detach() }
}

@Composable fun CampusApp(vm: InspectionController) {
    val ctx = LocalContext.current
    val prefs by ctx.settings.data.collectAsState(initial = emptyPreferences())
    val name = prefs[NAME].orEmpty()
    val root = prefs[SERVER] ?: DEFAULT_SERVER
    val dao = vm.dao
    val records by remember { dao.records() }.collectAsState(emptyList())
    val queue by remember { dao.queue() }.collectAsState(emptyList())
    val jobs by remember { WorkManager.getInstance(ctx).getWorkInfosForUniqueWorkFlow(SYNC) }.collectAsState(emptyList())
    val sync = when {
        queue.any { it.conflict.isNotEmpty() } -> "有工单冲突，点击查看"
        jobs.any { it.state == WorkInfo.State.RUNNING } -> "正在同步"
        prefs[SYNC_ERROR] != null -> "同步失败，点击重试"
        queue.isNotEmpty() -> "等待联网同步"
        prefs[SYNC_TIME] != null -> "已同步 · " + stamp(prefs[SYNC_TIME]!!, "HH:mm")
        else -> "本机存储"
    }
    val lifecycle = (ctx as ComponentActivity).lifecycle
    DisposableEffect(lifecycle, name) {
        val observer = LifecycleEventObserver { _, e ->
            if (e == Lifecycle.Event.ON_START) {
                vm.tracker.resume()
                if (name.isNotBlank()) schedule(ctx)
            }
            if (e == Lifecycle.Event.ON_STOP) vm.tracker.detach()
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer); vm.tracker.detach() }
    }
    val tracker = vm.tracker
    val locationAccess = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        tracker.resume()
        if (!tracker.hasPermission() && tracker.active != null) {
            ctx.tell("本次巡检继续，未获授权时不记录位置")
        }
    }
    fun requestFix() {
        if (tracker.hasPermission()) tracker.resume()
        else {
            tracker.permissionRequested = true
            locationAccess.launch(arrayOf(android.Manifest.permission.ACCESS_COARSE_LOCATION,
                android.Manifest.permission.ACCESS_FINE_LOCATION))
        }
    }
    fun begin() = vm.beginTrip(name, ::requestFix)
    if (vm.confirmEnd) FinishTripDialog(vm, records)

    var refresh by remember { mutableIntStateOf(0) }
    LaunchedEffect(lifecycle, root, refresh) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            ctx.defaultNetworks().collectLatest { network ->
                if (network == null) vm.disconnected()
                else if (ctx.localAccess()) vm.updateCatalog(ctx.settings.data.first()[SERVER] ?: DEFAULT_SERVER)
            }
        }
    }
    var after by remember { mutableStateOf<(() -> Unit)?>(null) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        if (!it) ctx.tell("未授权本地网络，可继续使用本机数据")
        else refresh++
        after?.invoke()
        after = null
    }
    fun connect(block: () -> Unit) {
        if (ctx.hasNetwork() && !ctx.localAccess()) {
            after = block
            launcher.launch(LOCAL_PERMISSION)
        } else block()
    }
    fun back() {
        when {
            vm.config -> vm.config = false
            vm.detail != null -> vm.detail = null
            vm.form != null -> vm.form = null
            else -> vm.tab = 0
        }
    }
    val main = !vm.config && vm.detail == null && vm.form == null
    BackHandler(!main || vm.tab != 0) { back() }
    Scaffold(modifier = Modifier.imePadding(), bottomBar = {
        if (main && !(vm.tab == 3 && vm.fullMap)) NavigationBar(containerColor = Color.White, tonalElevation = 0.dp) {
            listOf("首页", "巡检", "记录", "轨迹").forEachIndexed { i, label ->
                val active = i == vm.tab
                NavigationBarItem(selected = active, onClick = {
                    if (i == 2) vm.filter = "全部"
                    if (i == 3) vm.showRoute() else vm.tab = i
                }, icon = { Glyph(Symbol.entries[i], if(active) Pine else Muted, 23) },
                    label = { Text(label, color = if(active) Pine else Muted, fontWeight = FontWeight.SemiBold) },
                    colors = NavigationBarItemDefaults.colors(indicatorColor = Mint))
            }
        }
    }) { pad ->
        Column(Modifier.fillMaxSize().padding(pad).widthIn(max = 720.dp)) {
            val id = vm.detail
            val device = vm.form
            when {
                vm.config -> Settings(name, root, sync, prefs[SYNC_ERROR], queue, vm) {
                    connect { schedule(ctx, true); refresh++ }
                }
                id != null -> key(id) { Detail(vm, id, name, queue.find { it.id == id }) }
                device != null -> key(device.id) { Form(vm, device, name) }
                vm.tab == 0 -> Home(vm, name, records, queue.size, sync, ::begin)
                vm.tab == 1 -> Tasks(vm, records, name, ::begin) { connect { vm.search(root, ctx.hasNetwork(), ctx.localAccess()) } }
                vm.tab == 2 -> History(vm, records, queue)
                else -> TripScreen(vm, records, prefs[MAP] == true, queue, ::begin, ::requestFix)
            }
        }
    }
}

@Composable private fun Settings(name: String, root: String, sync: String, error: String?, queue: List<Pending>,
                                 vm: InspectionController, retry: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var user by rememberSaveable(name) { mutableStateOf(name) }
    var server by rememberSaveable(root) { mutableStateOf(root) }
    Bar("巡检设置", { vm.config = false })
    Feed {
        item { Panel {
            Title("巡检员")
            Field("姓名", user) { user = it.take(20) }
            Caption("新记录会使用这个姓名，已保存的记录保持不变。")
        } }
        item { Panel {
            Title("数据同步")
            Field("服务地址", server) { server = it }
            Caption("模拟器使用 10.0.2.2，真机填写电脑的局域网地址。仅连接可信的课程服务器。")
            Action("保存设置", user.isNotBlank()) {
                val url = server.trim().trimEnd('/')
                val uri = runCatching { URI(url) }.getOrNull()
                if (uri?.host == null || uri.scheme !in listOf("http","https") || uri.userInfo != null ||
                    !uri.path.isNullOrBlank() || uri.query != null || uri.fragment != null) ctx.tell("请填写完整的 http 或 https 服务地址")
                else scope.launch {
                    ctx.settings.edit { it[NAME] = user.trim(); it[SERVER] = url; it.remove(SYNC_ERROR) }
                    if (root != url) vm.changeRoom(vm.room)
                    vm.config = false
                    retry()
                    ctx.tell("设置已保存")
                }
            }
        } }
        item { Panel {
            Title(sync, 16)
            Caption("还有 ${queue.size} 条本地变更等待上传")
            error?.let { Caption(it, Red) }
            OutlinedButton(onClick = retry) { Text("立即同步") }
            queue.filter { it.conflict.isNotBlank() }.forEach { op ->
                TextButton(onClick = { vm.config = false; vm.detail = op.id }) { Text("处理工单冲突 · ${op.id.take(8)}") }
            }
        } }
    }
}

@Composable internal fun Home(vm: InspectionController, name: String, records: List<Inspection>, count: Int, sync: String, begin: () -> Unit) {
    val today = records.filter { stamp(it.time,"yyyyMMdd") == stamp(now(),"yyyyMMdd") }
    val pending = records.count { it.status == "待处理" }
    val review = records.count { it.status == "待复查" }
    val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
    val greeting = if (hour < 12) "上午好" else if (hour < 18) "下午好" else "晚上好"
    Bar("校园巡检") {
        Row(Modifier.clip(CircleShape).background(Color.White).clickable { vm.config = true }.padding(11.dp,9.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            Glyph(Symbol.USER, Pine, 18)
            Caption(if(name.isEmpty()) "设置姓名" else name.take(6), Pine)
        }
    }
    Feed {
        item {
            Box(Modifier.fillMaxWidth().clip(Round).background(Brush.linearGradient(listOf(Color(0xff004b45),Color(0xff158a76))))) {
                CampusArt(Modifier.align(Alignment.BottomEnd).fillMaxWidth(.53f).height(182.dp))
                Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    val trip = vm.tracker.active
                    val label = when {
                        name.isBlank() -> "设置巡检员"
                        trip == null -> "开始巡检"
                        vm.tracker.paused -> "继续巡检"
                        else -> "返回巡检"
                    }
                    if (trip == null) {
                        Caption(stamp(now(), "M月d日   EEEE"), Color(0xffc9eee0))
                        Title(if (name.isEmpty()) "欢迎使用巡检" else "$greeting，${name.take(4)}", 21, Color.White)
                        Caption("今日已巡检 ${today.map { it.deviceId }.distinct().size} 台设备", Color.White)
                    } else {
                        val checked = records.filter { it.tripId == trip.id }.distinctBy { it.deviceId }.size
                        Caption(if (vm.tracker.paused) "Ⅱ  巡检已暂停" else "●  巡检进行中", Color(0xffd6f7a8))
                        Title("已巡检 $checked 台设备", 21, Color.White)
                        Caption("${tripTime(tripElapsed(vm.tracker))}   ·   ${meters(trip)}", Color.White)
                    }
                    Spacer(Modifier.height(10.dp))
                    Row(Modifier.clip(CircleShape).background(Color(0xffd6f7a8)).clickable {
                        begin()
                    }.padding(16.dp,12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Title(label, 15); Glyph(Symbol.GO, Ink, 18)
                    }
                }
            }
        }
        item { Panel {
            Row(Modifier.fillMaxWidth()) {
                listOf("今日正常" to today.count { it.status == "正常" }, "今日异常" to today.count { it.status != "正常" },
                    "待复查" to review).forEachIndexed { i, (label, num) ->
                    Column(Modifier.weight(1f).clickable { vm.history(listOf("今日正常","今日异常","待复查")[i]) },
                        horizontalAlignment = Alignment.CenterHorizontally) {
                        Title(num.toString(), 25, listOf(Pine, Red, Orange)[i]); Caption(label)
                    }
                }
            }
            HorizontalDivider(color = Line)
            Row(Modifier.fillMaxWidth().clickable { vm.config = true }, verticalAlignment = Alignment.CenterVertically) {
                Glyph(Symbol.SYNC, Pine, 17); Spacer(Modifier.width(7.dp))
                Box(Modifier.weight(1f)) { Caption(sync) }
                Caption("待上传 $count"); Glyph(Symbol.NEXT, Muted, 15)
            }
        } }
        item { Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Panel(Modifier.weight(1f), { vm.history("异常") }) {
                Tile(Symbol.ALERT, Orange); Title("异常工单"); Caption("$pending 条待处理")
            }
            Panel(Modifier.weight(1f), { vm.showRoute() }) {
                Tile(Symbol.MAP, Pine); Title("巡检轨迹"); Caption(if (vm.tracker.active != null) "查看当前行程" else "记录与回看")
            }
        } }
        item { Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
            Title("最近巡检", 18); TextButton(onClick = { vm.history("全部") }) { Text("查看全部 ›") }
        } }
        if (records.isEmpty()) item { Empty("暂无巡检记录", "完成第一次巡检后，在这里查看详情。") }
        records.take(4).forEach { r -> item { RecordCard(r, null) { vm.detail = r.id } } }
    }
}
