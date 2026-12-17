package com.example.campus_inspection

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.map
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.lazy.items
import org.json.JSONArray

@Composable fun Tasks(vm: InspectionController, rows: List<Inspection>, name: String, begin: () -> Unit, search: () -> Unit) {
    var filter by rememberSaveable(vm.room) { mutableStateOf("全部") }
    val rooms by remember(vm.dao) { vm.dao.rooms() }.collectAsState(emptyList())
    val queried = vm.query != QueryState.IDLE
    val snapshot = if (queried) key(vm.room) {
        remember { vm.dao.inventory(vm.room).map { Result.success(it) } }.collectAsState(null).value
    } else null
    val inventory = snapshot?.getOrNull()
    val results = inventory?.devices.orEmpty().sortedBy { it.id }
    val retry = vm.query == QueryState.FAILED || vm.query == QueryState.NO_ACCESS
    val done = rows.filter { stamp(it.time,"yyyyMMdd") == stamp(now(),"yyyyMMdd") }.map { it.deviceId }.toSet()
    val visible = results.filter { filter=="全部" || (filter=="已巡检") == (it.id in done) }
    Bar("设备巡检") { TextButton(onClick = { vm.config=true }) { Text(name.ifEmpty { "设置姓名" }) } }
    Feed {
        item { TripPanel(vm, rows, begin) }
        item { Panel {
            Title("选择教室")
            Choices((presetRooms.keys + rooms).toList(), vm.room, vm::changeRoom)
            Field("教室编号", vm.room, update = vm::changeRoom)
            if (vm.loading) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                OutlinedButton(onClick = vm::cancel) { Text("取消查询") }
            } else Action(if (retry) "重新查询" else "查询设备", vm.room.isNotBlank(), search)
            if (snapshot != null) QueryStatus(vm.query, inventory)
            else if (queried) Caption("正在读取本机清单…")
        } }
        if(results.isNotEmpty()) item {
            Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
                Title("${vm.room}  ·  ${results.size} 台设备")
                Choices(listOf("全部","待巡检","已巡检"),filter) { filter = it }
                if(visible.isEmpty()) Caption("没有符合条件的设备")
            }
        }
        items(visible, key = { it.id }) { device ->
            Panel(click = { if(name.isBlank()) vm.config=true else vm.form=device }) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Tile(Symbol.SCREEN)
                    Column(Modifier.weight(1f)) { Title(device.name,16); Caption(device.id) }
                    if(device.id in done) Pill("已巡检") else Pill("待巡检",Blue)
                    Glyph(Symbol.NEXT,Muted,16)
                }
            }
        }
    }
}

@Composable private fun QueryStatus(state: QueryState, inventory: Inventory?) {
    val entry = inventory?.entry
    val (label, color) = when (state) {
        QueryState.OFFLINE -> "离线查询" to Blue
        QueryState.NO_ACCESS -> "未授权本地网络" to Orange
        QueryState.UPDATING -> "正在联网更新" to Blue
        QueryState.ONLINE -> "已联网更新" to Pine
        QueryState.FAILED -> "联网更新失败" to Orange
        QueryState.CANCELLED -> "已取消更新" to Muted
        QueryState.IDLE -> return
    }
    val source = when {
        entry == null && state == QueryState.UPDATING -> "正在获取设备清单"
        entry == null -> "本机没有该教室的清单，请核对编号或联网查询"
        entry.preset -> "预置设备"
        entry.updatedAt == null -> "本机缓存"
        else -> "更新于 " + stamp(entry.updatedAt, "MM-dd HH:mm")
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
        Pill(label, color)
        Caption(source)
    }
    if (inventory != null && inventory.devices.isEmpty()) Caption("该教室暂无设备")
}

@Composable fun Form(vm: InspectionController, d: Device, name: String) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var address by rememberSaveable { mutableStateOf(d.address) }
    var note by rememberSaveable { mutableStateOf("") }
    var result by rememberSaveable { mutableStateOf("正常") }
    var type by rememberSaveable { mutableStateOf("无法启动") }
    var level by rememberSaveable { mutableStateOf("中") }
    var desc by rememberSaveable { mutableStateOf("") }
    var advice by rememberSaveable { mutableStateOf("") }
    var photos by rememberSaveable { mutableStateOf<List<String>>(arrayListOf()) }
    var confirm by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    val abnormal = result!="正常"
    fun leave() {
        if (!busy) {
            if(photos.isNotEmpty() || note.isNotEmpty() || desc.isNotEmpty() || abnormal || address!=d.address) confirm=true
            else vm.form=null
        }
    }
    BackHandler { leave() }
    if(confirm) Confirm("放弃本次填写？","未保存的内容和现场照片将被移除。",{ confirm=false }) {
        photos.forEach { ctx.photo(it).delete() }; vm.form=null
    }
    Bar("现场巡检", ::leave)
    Column(Modifier.verticalScroll(rememberScrollState()).padding(18.dp,6.dp,18.dp,32.dp),verticalArrangement=Arrangement.spacedBy(12.dp)) {
        Panel {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                Tile(Symbol.SCREEN)
                Column { Title(d.name,19); Caption("${d.id}   ·   $name   ·   ${stamp(now(),"HH:mm")}") }
            }
            Field("巡检地址",address) { address=it }
            Field("巡检备注",note,2) { note=it }
        }
        Panel {
            Title("巡检结果")
            Choices(listOf("正常","发现异常"),result) { result=it }
            if(abnormal) {
                Caption("异常类型")
                Choices(listOf("无法启动","画面异常","声音异常","网络故障","外观损坏","其他"),type) { type=it }
                Caption("严重程度")
                Choices(listOf("低","中","高"),level) { level=it }
                Field("异常描述（必填）",desc,2) { desc=it }
                Field("建议处理方式",advice) { advice=it }
            }
        }
        Panel { PhotoEditor(photos,"现场照片") { photos=it } }
        if(vm.tracker.active!=null) Caption(if (vm.tracker.paused) "巡检已暂停，本条记录关联当前行程，不附带位置" else "本次记录将关联当前巡检行程", Pine)
        Action(if(abnormal) "保存并创建工单" else "保存巡检记录",
            !busy && name.isNotBlank() && address.isNotBlank() && (!abnormal || desc.isNotBlank())) {
            busy=true
            scope.launch {
                val state=if(abnormal) "待处理" else "正常"
                val history=JSONArray()
                if(abnormal) history.put(Event(state,name,"发现异常",emptyList()).json())
                val row=Inspection(deviceId=d.id,room=d.room,deviceName=d.name,address=address.trim(),
                    inspector=name,note=note.trim(),photos=photos.joinToString(","),
                    category=if(abnormal) type else "",severity=if(abnormal) level else "",
                    description=if(abnormal) desc.trim() else "",advice=if(abnormal) advice.trim() else "",
                    status=state,history=history.toString(),tripId=vm.tracker.active?.id,pointTime=vm.tracker.recentTime())
                try {
                    vm.dao.save(row)
                    schedule(ctx)
                    vm.form=null
                    vm.detail=row.id
                    ctx.tell("已保存到本机")
                } catch(e:Exception) { ctx.tell("保存失败，请重试") }
                finally { busy=false }
            }
        }
    }
}
