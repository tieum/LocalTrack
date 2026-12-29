package com.localtrack.app.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import com.localtrack.app.data.LocationPoint
import org.osmdroid.tileprovider.tilesource.TileSourceFactory
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.Polyline
import org.osmdroid.views.overlay.Marker

/**
 * OSMDroid map showing the track for a set of points: polyline + start/end markers,
 * auto-zoomed to fit. No API key needed (uses OpenStreetMap tiles).
 */
@Composable
fun TrackMap(points: List<LocationPoint>, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val lineColor = ContextCompat.getColor(context, android.R.color.holo_blue_dark)

    val mapView = remember {
        MapView(context).apply {
            setTileSource(TileSourceFactory.MAPNIK)
            setMultiTouchControls(true)
            isTilesScaledToDpi = true
            controller.setZoom(16.0)
        }
    }

    AndroidView(factory = { mapView }, modifier = modifier)

    LaunchedEffect(points, mapView) {
        mapView.overlays.clear()
        if (points.isEmpty()) return@LaunchedEffect

        val coords = points.map { GeoPoint(it.latitude, it.longitude) }

        val line = Polyline(mapView).apply {
            setPoints(coords)
            color = lineColor
            width = 10f
            outlinePaint.strokeCap = android.graphics.Paint.Cap.ROUND
        }
        mapView.overlays.add(line)

        // Start (green) and end (red) markers, if there's more than one point.
        // Explicit small dot icons instead of osmdroid's default pin, which renders
        // as a big blue-ish square at low resolution.
        if (coords.size > 1) {
            mapView.overlays.add(
                Marker(mapView).apply {
                    position = coords.first()
                    title = "Start"
                    icon = dotIcon(context, android.graphics.Color.argb(255, 46, 160, 67))
                    setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_BOTTOM)
                }
            )
            mapView.overlays.add(
                Marker(mapView).apply {
                    position = coords.last()
                    title = "End"
                    icon = dotIcon(context, android.graphics.Color.argb(255, 207, 34, 46))
                    setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_BOTTOM)
                }
            )
        }

        if (coords.size > 1) {
            val bounds = org.osmdroid.util.BoundingBox.fromGeoPoints(coords)
            mapView.zoomToBoundingBox(bounds, true, 300)
        } else {
            mapView.controller.setCenter(coords.first())
        }
        mapView.invalidate()
    }
}

/** Small round dot marker: coloured fill with a white outline, sized in dp. */
private fun dotIcon(context: android.content.Context, fillColor: Int): android.graphics.drawable.Drawable {
    val d = android.graphics.drawable.GradientDrawable()
    d.shape = android.graphics.drawable.GradientDrawable.OVAL
    d.setColor(fillColor)
    d.setStroke((2 * context.resources.displayMetrics.density).toInt(), android.graphics.Color.WHITE)
    val size = (18 * context.resources.displayMetrics.density).toInt()
    d.setSize(size, size)
    return d
}