package com.example.campus_inspection

import androidx.compose.runtime.Composable

val mapAvailable = false

@Composable
fun TripMap(
    points: List<Point>, rows: List<Inspection>, position: Point?, history: Boolean, full: Boolean,
    open: (String) -> Unit, locate: () -> Unit, failure: () -> Unit
) {
    Sketch(points, rows, history)
}
