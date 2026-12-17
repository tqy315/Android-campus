package com.example.campus_inspection

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.os.Bundle
import android.view.MotionEvent
import android.view.ViewConfiguration
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.*
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.amap.api.maps.*
import com.amap.api.maps.model.*
import kotlinx.coroutines.delay
import kotlin.math.abs

val mapAvailable = true

// 同一条行程内复用地图覆盖物，仅在换行程时重建。
private class RouteLayer(private val map: AMap, context: Context) {
    private val converter = CoordinateConverter(context).from(CoordinateConverter.CoordType.GPS)
    private val density = context.resources.displayMetrics.density
    private val coords = mutableListOf<LatLng>()
    private val byTime = mutableMapOf<Long, LatLng>()
    private val inspectionPins = mutableMapOf<String, Marker>()
    private var part = mutableListOf<LatLng>()
    private var segment: Int? = null
    private var line: Polyline? = null
    private var start: Marker? = null
    private var end: Marker? = null
    private var dot: Marker? = null
    private var accuracy: Circle? = null
    private var cameraTarget: LatLng? = null

    private fun convert(p: Point): LatLng =
        converter.coord(LatLng(p.lat, p.lon)).convert() ?: LatLng(p.lat, p.lon)

    private fun dotIcon(): BitmapDescriptor {
        val side = (16 * density).toInt()
        val image = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        val c = side / 2f
        Canvas(image).apply {
            paint.color = android.graphics.Color.WHITE
            drawCircle(c, c, c, paint)
            paint.color = 0xff1677ed.toInt()
            drawCircle(c, c, c * .72f, paint)
        }
        return BitmapDescriptorFactory.fromBitmap(image)
    }

    fun showPosition(p: Point?, follow: Boolean, recenter: Boolean = false) {
        if (p == null) {
            dot?.remove()
            accuracy?.remove()
            dot = null
            accuracy = null
            cameraTarget = null
            return
        }
        val here = convert(p)
        if (dot == null) {
            dot = map.addMarker(MarkerOptions().position(here).icon(dotIcon()).anchor(.5f, .5f).zIndex(12f))
            accuracy = map.addCircle(CircleOptions().center(here).radius(p.accuracy.toDouble())
                .strokeColor(0x701677ed).strokeWidth(density).fillColor(0x251677ed))
        } else {
            dot?.position = here
            accuracy?.center = here
            accuracy?.radius = p.accuracy.toDouble()
        }
        if (follow && (cameraTarget != here || recenter)) {
            val zoom = when {
                !CoordinateConverter.isAMapDataAvailable(p.lat, p.lon) -> 12f
                p.accuracy <= 8 -> 19.5f
                p.accuracy <= 20 -> 18f
                else -> 17f
            }
            val update = if (cameraTarget == null || recenter) CameraUpdateFactory.newLatLngZoom(here, zoom)
                else CameraUpdateFactory.changeLatLng(here)
            map.animateCamera(update, 550L, null)
            cameraTarget = here
        }
    }

    fun render(points: List<Point>, rows: List<Inspection>, history: Boolean) {
        if (points.isEmpty()) return
        fun pin(at: LatLng, hue: Float, label: String) = map.addMarker(
            MarkerOptions().position(at).title(label).icon(BitmapDescriptorFactory.defaultMarker(hue)))
        for (i in coords.size until points.size) {
            val p = points[i]
            val xy = convert(p)
            coords.add(xy)
            byTime[p.time] = xy
            if (segment != p.segment) {
                part = mutableListOf()
                line = null
                segment = p.segment
            }
            part.add(xy)
            if (part.size >= 2 && (i == points.lastIndex || points[i + 1].segment != segment)) {
                if (line == null) line = map.addPolyline(PolylineOptions().addAll(part)
                    .width(density * 4f).color(0xff008779.toInt()))
                else line?.points = part.toList()
            }
        }
        if (start == null) start = pin(coords.first(), 120f, "起点")
        if (history && end == null && coords.size > 1) end = pin(coords.last(), 0f, "终点")
        rows.forEach { r ->
            val xy = byTime[r.pointTime] ?: return@forEach
            if (r.id !in inspectionPins) {
                val m = pin(xy, if (r.status == "正常") 95f else 30f, r.deviceName)
                m.setObject(r.id)
                inspectionPins[r.id] = m
            }
        }
    }

    fun overview() {
        if (coords.isEmpty()) return
        val update = if (coords.any { it != coords.first() }) {
            val bounds = LatLngBounds.builder()
            coords.forEach { bounds.include(it) }
            CameraUpdateFactory.newLatLngBounds(bounds.build(), (58 * density).toInt())
        } else CameraUpdateFactory.newLatLngZoom(coords.first(), 18f)
        map.animateCamera(update)
    }
}

@Composable
fun TripMap(
    points: List<Point>, rows: List<Inspection>, position: Point?, history: Boolean, full: Boolean,
    open: (String) -> Unit, locate: () -> Unit, failure: () -> Unit
) {
    val ctx = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val view = remember {
        runCatching {
            MapsInitializer.updatePrivacyShow(ctx, true, true)
            MapsInitializer.updatePrivacyAgree(ctx, true)
            TextureMapView(ctx).apply { onCreate(Bundle()) }
        }.getOrNull()
    }
    if (view == null) {
        LaunchedEffect(Unit) { failure() }
        return
    }
    var loaded by remember { mutableStateOf(false) }
    var follow by rememberSaveable(full, history) { mutableStateOf(!history) }
    var fitted by remember { mutableStateOf(false) }
    val layer = remember(view) { RouteLayer(view.map, ctx) }
    val onOpen by rememberUpdatedState(open)
    DisposableEffect(view, lifecycle) {
        val map = view.map
        map.uiSettings.isZoomControlsEnabled = true
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> view.onResume()
                Lifecycle.Event.ON_PAUSE -> view.onPause()
                else -> Unit
            }
        }
        val slop = ViewConfiguration.get(ctx).scaledTouchSlop
        var x = 0f
        var y = 0f
        map.setOnMapTouchListener { e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    x = e.x
                    y = e.y
                    view.parent?.requestDisallowInterceptTouchEvent(true)
                }
                MotionEvent.ACTION_MOVE -> if (follow && (abs(e.x - x) > slop || abs(e.y - y) > slop)) {
                    follow = false
                    map.stopAnimation()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> view.parent?.requestDisallowInterceptTouchEvent(false)
            }
        }
        map.setOnMapLoadedListener { loaded = true }
        map.setOnMarkerClickListener {
            val id = it.getObject() as? String
            if (id != null) onOpen(id)
            id != null
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            view.onPause()
            view.onDestroy()
        }
    }
    LaunchedEffect(loaded) {
        if (!loaded) { delay(15000); if (!loaded) failure() }
    }
    LaunchedEffect(points, rows, loaded) {
        if (!loaded || points.isEmpty()) return@LaunchedEffect
        try {
            layer.render(points, rows, history)
            if (!fitted && (history || position == null)) layer.overview()
            fitted = true
        } catch (_: Exception) { failure() }
    }
    LaunchedEffect(position, loaded) {
        if (loaded && !history) {
            try { layer.showPosition(position, follow) } catch (_: Exception) { failure() }
        }
    }
    Box(Modifier.fillMaxSize()) {
        AndroidView({ view }, Modifier.fillMaxSize())
        if (position != null && !history && !CoordinateConverter.isAMapDataAvailable(position.lat, position.lon)) {
            Surface(Modifier.align(Alignment.TopStart).padding(10.dp), shape = CircleShape, color = Color.White) {
                Box(Modifier.padding(10.dp)) { Caption("当前位置可能缺少底图数据") }
            }
        }
        // 右下角留给高德缩放控件，左侧按钮避开地图标识。
        Column(Modifier.align(Alignment.BottomStart).padding(start = 10.dp, bottom = 36.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (points.isNotEmpty()) MapButton("全览") {
                follow = false
                layer.overview()
            }
            if (!history) MapButton(if (follow && position != null) "跟随中" else "定位") {
                follow = true
                if (position == null) locate() else layer.showPosition(position, true, true)
            }
        }
        if (!loaded) Surface(Modifier.align(Alignment.Center), shape = CircleShape, color = Color.White) {
            Box(Modifier.padding(14.dp)) { Caption("正在加载地图") }
        }
    }
}

@Composable
private fun MapButton(label: String, action: () -> Unit) {
    Surface(shape = CircleShape, color = Color.White, shadowElevation = 3.dp) {
        TextButton(onClick = action) { Text(label) }
    }
}
