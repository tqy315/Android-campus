package com.example.campus_inspection

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

internal fun tripTime(ms: Long): String {
    val sec = ms / 1000
    return "%02d:%02d:%02d".format(sec / 3600, sec / 60 % 60, sec % 60)
}

internal fun meters(trip: Trip) = "${trip.distance.roundToInt()} 米"

internal data class VisitCounts(val rooms: Int, val devices: Int, val normal: Int, val issues: Int)

internal fun visitCounts(rows: List<Inspection>): VisitCounts {
    // 重复检查同一台设备时，设备只计一次，工单与记录则逐条保留。
    val latest = rows.groupBy { it.deviceId }.values.map { checks -> checks.maxBy { it.time } }
    return VisitCounts(rows.distinctBy { it.room }.size, latest.size,
        latest.count { it.status == "正常" }, rows.count { it.status != "正常" })
}

@Composable
fun tripElapsed(tracker: TripRecorder): Long {
    val trip = tracker.active ?: return 0L
    val elapsed by produceState(tracker.duration(), trip.id, tracker.paused, tracker.saving) {
        while (true) {
            value = tracker.duration()
            if (tracker.paused || tracker.saving) break
            delay(1000)
        }
    }
    return elapsed
}

@Composable
fun TripControls(vm: InspectionController, begin: () -> Unit) {
    val tracker = vm.tracker
    when {
        tracker.active == null -> Action("开始巡检", action = begin)
        else -> Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Box(Modifier.weight(1f)) {
                Action(if (tracker.paused) "继续巡检" else "暂停巡检", !tracker.saving) {
                    if (tracker.paused) begin() else tracker.pause()
                }
            }
            OutlinedButton(onClick = { vm.confirmEnd = true }, enabled = !tracker.saving,
                shape = RoundedCornerShape(15.dp), modifier = Modifier.weight(1f).heightIn(min = 52.dp)) {
                Title("结束巡检", 16, Ink)
            }
        }
    }
}

@Composable
fun TripPanel(vm: InspectionController, records: List<Inspection>, begin: () -> Unit) {
    val tracker = vm.tracker
    val active = tracker.active
    if (active == null) {
        Row(Modifier.fillMaxWidth().background(Mint, Round).padding(15.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Glyph(Symbol.MAP)
            Column(Modifier.weight(1f)) {
                Title("尚未开始巡检", 16)
                Caption("开始后自动记录路线")
            }
            Button(onClick = begin, contentPadding = PaddingValues(horizontal = 15.dp)) { Text("开始巡检") }
        }
        return
    }
    val paused = tracker.paused
    val color = if (paused) Orange else Pine
    val counts = visitCounts(records.filter { it.tripId == active.id })
    Column(Modifier.fillMaxWidth().background(if (paused) Color(0xffffeed8) else Mint, Round)
        .padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(9.dp).background(color, CircleShape))
            Spacer(Modifier.width(8.dp))
            Box(Modifier.weight(1f)) { Title(if (paused) "巡检已暂停" else "巡检进行中", 17, color) }
            TextButton(onClick = { vm.showRoute() }) { Text("查看地图  ›") }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceAround) {
            listOf(tripTime(tripElapsed(tracker)) to "巡检时长", meters(active) to "行走距离",
                "${counts.devices} 台" to "已巡检").forEach { (number, label) ->
                Column(horizontalAlignment = Alignment.CenterHorizontally) { Title(number, 17); Caption(label) }
            }
        }
        Caption(tracker.hint, color)
        TripControls(vm, begin)
    }
}

@Composable
fun FinishTripDialog(vm: InspectionController, records: List<Inspection>) {
    val tracker = vm.tracker
    val trip = tracker.active ?: return
    val counts = visitCounts(records.filter { it.tripId == trip.id })
    fun dismiss() { if (!tracker.saving) vm.confirmEnd = false }
    AlertDialog(onDismissRequest = ::dismiss, containerColor = Color.White,
        title = { Title("确认结束巡检？", 21) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                listOf("巡检时长" to tripTime(tripElapsed(tracker)), "行走距离" to meters(trip),
                    "已巡检设备" to "${counts.devices} 台", "新增异常工单" to "${counts.issues} 条").forEach { (k, v) ->
                    Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween) { Text(k); Title(v, 15) }
                }
                HorizontalDivider(color = Line)
                Caption("确认后将保存行程和巡检记录，打开本次巡检总结。")
            }
        },
        dismissButton = { TextButton(onClick = ::dismiss, enabled = !tracker.saving) { Text("取消") } },
        confirmButton = {
            Button(enabled = !tracker.saving, onClick = {
                tracker.stop { id ->
                    vm.confirmEnd = false
                    vm.showRoute(id)
                }
            }) { Text(if (tracker.saving) "保存中…" else "确认结束") }
        })
}

@Composable
fun VisitSummary(trip: Trip, rows: List<Inspection>, queue: List<Pending>) {
    val counts = visitCounts(rows)
    val pending = queue.filter { op -> rows.any { it.id == op.id } }
    val conflicts = pending.count { it.conflict.isNotBlank() }
    Panel {
        Title("本次巡检 · ${counts.devices} 台设备")
        val finish = if (trip.end == 0L) "未结束" else stamp(trip.end, "M月d日 HH:mm")
        Caption("${stamp(trip.start, "M月d日 HH:mm")}  —  $finish")
        Text("${counts.rooms} 间教室   ·   ${counts.issues} 条异常工单")
        Caption("按最新巡检结果统计    正常 ${counts.normal} 台    异常 ${counts.devices - counts.normal} 台")
        when {
            rows.isEmpty() -> Caption("行程保存在本机，暂无设备记录")
            conflicts > 0 -> Pill("${conflicts} 条记录存在同步冲突", Red)
            pending.isNotEmpty() -> Pill("${pending.size} 条待同步", Orange)
            else -> Pill("全部 ${rows.size} 条记录已同步", Pine)
        }
    }
}
