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
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.*
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.geometry.*
import androidx.compose.ui.semantics.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import java.text.SimpleDateFormat
import java.util.*

val Pine = Color(0xff006c60)
val Ink = Color(0xff152f30)
val Muted = Color(0xff617878)
val Paper = Color(0xfff3f7f6)
val Mint = Color(0xffdbf3ea)
val Line = Color(0xffdde8e5)
val Orange = Color(0xffab510e)
val Red = Color(0xffba3935)
val Blue = Color(0xff3965aa)
val Round = RoundedCornerShape(20.dp)
fun stamp(ms: Long, pattern: String = "MM月dd日 HH:mm") = SimpleDateFormat(pattern, Locale.CHINA).format(Date(ms))
fun tone(status: String) = when(status) {
    "高", "异常", "待处理" -> Red
    "中", "待复查" -> Orange
    "处理中" -> Blue
    else -> Pine
}

enum class Symbol(val svg: String) {
    HOME("M3 10L12 3L21 10V20Q21 21 20 21H15V14H9V21H4Q3 21 3 20Z"),
    TASK("M8 5H5V21H19V5H16M8 3H16V7H8ZM8 14L11 17L16 11"),
    LOG("M5 3H16L20 7V21H5ZM9 9H12M9 13H16M9 17H14"),
    MAP("M3 6L9 3L15 6L21 3V18L15 21L9 18L3 21ZM9 3V18M15 6V21"),
    NEXT("M9 5L16 12L9 19"), BACK("M15 5L8 12L15 19"), GO("M4 12H20M14 6L20 12L14 18"),
    SYNC("M20 10A8 8 0 0 0 6 7L4 10M4 5V10H9M4 14A8 8 0 0 0 18 17L20 14M20 19V14H15"),
    USER("M16 8A4 4 0 1 1 8 8A4 4 0 1 1 16 8M4 21C4 12 20 12 20 21"),
    PIN("M12 22Q4 14 4 10A8 8 0 0 1 20 10Q20 14 12 22ZM15 10A3 3 0 1 1 9 10A3 3 0 1 1 15 10"),
    ALERT("M11 4Q12 2 13 4L22 19Q23 21 21 21H3Q1 21 2 19ZM12 9V13M12 17V17.2"),
    SCREEN("M3 4H21V17H3ZM12 17V21M8 21H16"),
    CAMERA("M2 7H7L9 4H15L17 7H22V20H2ZM16 13A4 4 0 1 1 8 13A4 4 0 1 1 16 13"),
    PHOTO("M3 3H21V21H3ZM3 17L9 11L13 15L16 12L21 17M15 8H15.5"),
    SEARCH("M18 10.5A7.5 7.5 0 1 1 3 10.5A7.5 7.5 0 1 1 18 10.5M16 16L22 22"),
    CHECK("M4 12L10 18L20 6")
}

@Composable fun Glyph(icon: Symbol, tint: Color = Pine, sizeDp: Int = 22) {
    val path = remember(icon) { PathParser().parsePathString(icon.svg).toPath() }
    Canvas(Modifier.size(sizeDp.dp)) {
        scale(size.width/24f, size.height/24f, Offset.Zero) {
            drawPath(path, tint, style = Stroke(1.85f, cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
    }
}

@Composable fun Panel(modifier: Modifier = Modifier, click: (() -> Unit)? = null, content: @Composable ColumnScope.() -> Unit) {
    Column(modifier.fillMaxWidth().clip(Round).background(Color.White).then(
        if (click == null) Modifier else Modifier.clickable(onClick = click)
    ).padding(17.dp), verticalArrangement = Arrangement.spacedBy(11.dp), content = content)
}
@Composable fun Feed(body: LazyListScope.() -> Unit) {
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(18.dp, 8.dp, 18.dp, 32.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp), content = body)
}
@Composable fun Title(value: String, size: Int = 17, color: Color = Ink) {
    Text(value, color = color, fontWeight = FontWeight.Bold, fontSize = size.sp, lineHeight = (size+7).sp)
}
@Composable fun Caption(value: String, color: Color = Muted) {
    Text(value, fontSize = 13.sp, lineHeight = 20.sp, color = color)
}
@Composable fun Pill(value: String, color: Color = tone(value)) {
    Text(value, Modifier.background(color.copy(alpha=.09f), CircleShape).padding(10.dp, 5.dp),
        color, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, lineHeight = 16.sp)
}
@Composable fun Bar(title: String, back: (() -> Unit)? = null, end: @Composable () -> Unit = {}) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 10.dp).heightIn(min = 44.dp),
        verticalAlignment = Alignment.CenterVertically) {
        if (back != null) Box(Modifier.size(42.dp).clip(CircleShape).background(Color.White)
            .clickable(onClickLabel = "返回", onClick = back).semantics { contentDescription="返回" },
            contentAlignment = Alignment.Center) { Glyph(Symbol.BACK, Ink) }
        if (back != null) Spacer(Modifier.width(12.dp))
        Box(Modifier.weight(1f)) { Title(title, if (back == null) 25 else 20) }
        end()
    }
}
@Composable fun Action(text: String, enabled: Boolean = true, action: () -> Unit) {
    Button(onClick = action, enabled = enabled, shape = RoundedCornerShape(15.dp),
        modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) { Title(text, 16, Color.White) }
}
@Composable fun Field(label: String, value: String, lines: Int = 1, update: (String) -> Unit) {
    OutlinedTextField(value, { update(it.take(if (lines > 1) 1200 else 180)) }, Modifier.fillMaxWidth(),
        label = { Text(label) }, singleLine = lines == 1, minLines = lines, shape = RoundedCornerShape(14.dp),
        colors = OutlinedTextFieldDefaults.colors(unfocusedBorderColor = Color(0xffcddcd9)))
}
@Composable fun Choices(options: List<String>, value: String, change: (String) -> Unit) {
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(7.dp)) {
        options.forEach { s ->
            val selected = value == s
            Box(Modifier.clip(CircleShape).background(if(selected) Pine else Color(0xffe7efed))
                .clickable { change(s) }.padding(horizontal = 16.dp, vertical = 10.dp)) {
                Text(s, color = if (selected) Color.White else Ink, fontSize = 14.sp, fontWeight = FontWeight.Medium)
            }
        }
    }
}
@Composable fun Tile(icon: Symbol, color: Color = Pine) {
    Box(Modifier.size(43.dp).background(color.copy(alpha=.09f), RoundedCornerShape(14.dp)),
        contentAlignment = Alignment.Center) { Glyph(icon, color) }
}
@Composable fun Empty(label: String, detail: String, icon: Symbol = Symbol.LOG) {
    Panel { Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(13.dp)) {
        Tile(icon)
        Column { Title(label, 15); Caption(detail) }
    } }
}
@Composable fun Confirm(title: String, message: String, close: () -> Unit, accept: () -> Unit) {
    AlertDialog(onDismissRequest = close, title = { Title(title, 20) }, text = { Text(message) },
        confirmButton = { TextButton(onClick = accept) { Text("确认") } },
        dismissButton = { TextButton(onClick = close) { Text("取消") } })
}

// 用矢量图形绘制教学楼、钟塔与林荫道，高度固定，插画在窄屏上向右收缩。
@Composable fun CampusArt(modifier: Modifier) {
    Canvas(modifier) {
        scale(size.width/210f, size.height/190f, Offset.Zero) {
            fun rect(x: Int,y: Int,w: Int,h: Int,c: Long) =
                drawRect(Color(c), Offset(x.toFloat(),y.toFloat()), Size(w.toFloat(),h.toFloat()))
            fun shape(c: Long, vararg coords: Int) {
                drawPath(Path().apply {
                    moveTo(coords[0].toFloat(),coords[1].toFloat())
                    for(i in 2 until coords.size step 2) lineTo(coords[i].toFloat(),coords[i+1].toFloat())
                    close()
                }, Color(c))
            }
            drawCircle(Color(0xffffe297), 31f, Offset(145f,53f))
            drawCircle(Color(0x25fffdd5), 42f, Offset(145f,53f))
            repeat(3) { i ->
                val x=41f+i*18f; val y=50f-i%2*10
                drawPath(Path().apply {moveTo(x,y);relativeLineTo(5f,3f);relativeLineTo(5f,-3f)},
                    Color(0xffb5eadd), style=Stroke(1.5f))
            }
            shape(0xff39998a,0,145,50,105,98,107,142,76,161,90,210,56,210,190,0,190)
            rect(55,103,151,57,0xfffcf0c9)
            rect(55,103,151,8,0xffdfa352)
            repeat(11) { i -> repeat(3) { j -> rect(61+i*13,115+j*14,7,9,0xff427c79) } }
            rect(101,66,43,95,0xfffff7df);rect(144,66,13,95,0xffedbc7f)
            shape(0xff194e50,94,69,123,43,151,69)
            shape(0xff346864,123,43,141,43,163,69,151,69)
            rect(98,68,61,4,0xffdb8649)
            drawCircle(Ink,13f,Offset(122f,89f));drawCircle(Color.White,11f,Offset(122f,89f))
            drawLine(Ink,Offset(122f,82f), Offset(122f,89f),2f);drawLine(Ink, Offset(122f,89f),Offset(129f,92f),2f)
            repeat(3) { i -> rect(109+i*11,109,5,18,0xff336764) }
            rect(111,140,23,20,0xff154749);drawCircle(Color(0xff154749),11.5f,Offset(122.5f,140f))
            rect(38,159,174,34,0xff6bb692)
            shape(0xffffedbe,108,159,138,159,180,190,71,190)
            for ((x,y) in listOf(63 to 134, 38 to 149, 183 to 128, 205 to 150, 11 to 164)) {
                drawOval(Color(0xff164e45),Offset(x-16f,y-34f),Size(34f,52f))
                drawOval(Color(0xff8ecc79),Offset(x-16f,y-34f),Size(26f,44f))
                rect(x-1,y-9,3,39,0xff103e37)
            }
            drawOval(Color(0xff045b51),Offset(-35f,169f), Size(143f,57f))
            drawOval(Color(0xff064a43),Offset(135f,166f),Size(121f,67f))
        }
    }
}
