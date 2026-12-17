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
import org.json.JSONObject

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

@Composable fun RecordCard(r:Inspection, op:Pending?, open:()->Unit) {
    Panel(click=open) {
        Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(11.dp)) {
            Tile(if(r.status=="正常") Symbol.CHECK else Symbol.ALERT,tone(r.status))
            Column(Modifier.weight(1f)) {
                Title(r.deviceName,16)
                Caption("${r.room}  ·  ${r.inspector}  ·  ${stamp(r.time,"HH:mm")}")
            }
            Pill(r.status)
        }
        Caption(listOfNotNull(r.category.takeIf{it.isNotEmpty()}?.let { "$it · ${r.severity}危" },
            "${r.pictures().size} 张照片",if(op==null) null else if(op.conflict.isNotBlank()) "同步冲突" else "待同步").joinToString("    "))
    }
}

@Composable fun History(vm:InspectionController, records:List<Inspection>, queue:List<Pending>) {
    var search by rememberSaveable { mutableStateOf("") }
    var severity by rememberSaveable { mutableStateOf("全部等级") }
    val selected=vm.filter
    val visible=records.filter { r ->
        val today=stamp(now(),"yyyyMMdd")==stamp(r.time,"yyyyMMdd")
        val state=when(selected) {
            "全部" -> true
            "异常" -> r.status!="正常"
            "今日异常" -> today && r.status!="正常"
            "今日正常" -> today && r.status=="正常"
            else -> r.status==selected
        }
        state && (severity=="全部等级" || severity==r.severity) &&
            (r.deviceName+r.room+r.deviceId+r.address).contains(search.trim(),true)
    }
    Bar("巡检记录") { Pill("${visible.size} 条") }
    Feed {
        item { Field("搜索设备、教室或编号",search) { search=it } }
        item { Choices(listOf("全部","正常","异常")+stages.drop(1)+listOf("今日正常","今日异常"),selected) {
            vm.filter=it;severity="全部等级"
        } }
        if(selected !in listOf("全部","正常","今日正常")) item {
            Choices(listOf("全部等级","低","中","高"),severity) {severity=it}
        }
        if(visible.isEmpty()) item { Empty("没有符合条件的记录","试试切换筛选条件，或完成一次巡检。") }
        visible.groupBy { stamp(it.time,"yyyy年M月d日") }.forEach { (day, entries) ->
            item { Caption("$day   ·   ${entries.size} 条") }
            items(entries,key={it.id}) { r -> RecordCard(r,queue.find { it.id==r.id }) { vm.detail=r.id } }
        }
    }
}

@Composable fun Detail(vm:InspectionController,id:String,name:String,op:Pending?) {
    val row by remember(id) { vm.dao.observe(id) }.collectAsState(null)
    val ctx=LocalContext.current
    val scope=rememberCoroutineScope()
    val r=row ?: return
    var editing by rememberSaveable { mutableStateOf(false) }
    var ask by remember { mutableStateOf(false) }
    Bar(if(r.status=="正常") "巡检详情" else "工单详情",{vm.detail=null}) { Pill(r.status) }
    Feed {
        item { Panel {
            Title(r.deviceName,21)
            Caption("${r.deviceId}   ·   ${r.inspector}   ·   ${stamp(r.time)}")
            Text(r.address)
            Text(r.note.ifBlank { "未填写备注" })
            Photos(r.pictures())
            if(op==null) Caption("已同步到服务器",Pine)
            else if(op.conflict.isEmpty()) TextButton(onClick={schedule(ctx,true)}) { Text("本地已保存 · 点击重试同步") }
        } }
        if(op!=null && op.conflict.isNotEmpty()) item {
            val other=Inspection.read(JSONObject(op.conflict))
            Panel {
                Title("其他设备更新了这张工单",16,Red)
                Caption("服务器状态 · ${other.status}，本机变更已保留，等待确认。")
                other.events().lastOrNull()?.let { Text("${it.actor} · ${it.note}"); Photos(it.photos) }
                OutlinedButton(onClick={ask=true}) { Text("采用服务器版本") }
                if(ask) Confirm("替换本地版本？","将放弃本机未同步的修改，随后可以重新处理工单。",{ask=false}) {
                    ask=false
                    scope.launch { vm.dao.merge(other,true); schedule(ctx,true) }
                }
            }
        }
        if(r.status!="正常") {
            item { Panel {
                Row(verticalAlignment=Alignment.CenterVertically, horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                    Title(r.category); Pill("严重度 · ${r.severity}",tone(r.severity))
                }
                Text(r.description)
                if(r.advice.isNotBlank()) Caption("建议 · ${r.advice}")
            } }
            if(r.status!="已关闭" && op?.conflict.isNullOrEmpty()) item {
                Action(when(r.status) { "待处理" -> "开始处理"; "处理中" -> "提交维修结果"; else -> "复查工单" }) { editing=true }
            }
            item { Title("处理时间线") }
            items(r.events().reversed()) { e -> Panel {
                Row(verticalAlignment=Alignment.CenterVertically, horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                    Pill(e.status); Caption("${e.actor} · ${stamp(e.time)}")
                }
                Text(e.note); Photos(e.photos)
            } }
        }
    }
    if(editing) UpdateSheet(vm,r,name) { editing=false }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable private fun UpdateSheet(vm:InspectionController,r:Inspection,name:String,close:()->Unit) {
    val ctx=LocalContext.current
    val scope=rememberCoroutineScope()
    var actor by rememberSaveable { mutableStateOf(name) }
    var note by rememberSaveable { mutableStateOf("") }
    var photos by rememberSaveable { mutableStateOf<List<String>>(arrayListOf()) }
    var review by rememberSaveable { mutableStateOf("复查通过") }
    var busy by remember { mutableStateOf(false) }
    val repair=r.status=="处理中"
    val check=r.status=="待复查"
    val next=if(repair) "待复查" else if(check && review=="复查通过") "已关闭" else "处理中"
    ModalBottomSheet(onDismissRequest={ if(!busy){ photos.forEach {ctx.photo(it).delete()};close()} },
        sheetState=rememberModalBottomSheetState(skipPartiallyExpanded=true)) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(20.dp).imePadding(),
            verticalArrangement=Arrangement.spacedBy(13.dp)) {
            Title(if(check) "复查工单" else if(repair) "维修结果" else "接手工单",21)
            Field(if(check) "复查人员" else "维修人员",actor) { actor=it.take(20) }
            if(check) Choices(listOf("复查通过","退回维修"),review) { review=it }
            if(repair || check) Field(if(check) "复查意见" else "维修说明",note,2) {note=it}
            if(repair) PhotoEditor(photos,"维修照片") {photos=it}
            Action("确认 · $next", !busy && actor.isNotBlank() && (!(repair||check) || note.isNotBlank())) {
                busy=true
                scope.launch {
                    val text=if(check) "$review · $note" else note.ifBlank { "开始维修" }
                    val event=Event(next,actor.trim(),text,photos)
                    try {
                        vm.dao.save(r.copy(status=next,version=r.version+1,
                            history=JSONArray(r.history).put(event.json()).toString()))
                        schedule(ctx);close()
                    } catch(e:Exception) {ctx.tell("记录已变更，请刷新后再试")}
                    finally {busy=false}
                }
            }
        }
    }
}
