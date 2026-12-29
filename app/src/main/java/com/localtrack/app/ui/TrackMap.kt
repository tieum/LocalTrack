package com.localtrack.app.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import com.localtrack.app.data.LocationPoint
import org.osmdroid.tileprovider.tilesource.TileSourceFactory
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.Marker

/**
 * OSMDroid map showing the last known position as a single red dot, centered.
 * No API key needed (uses OpenStreetMap tiles). Historical tracks are not kept.
 */
@Composable
fun TrackMap(point: LocationPoint?, modifier: Modifier = Modifier) {
    val context = LocalContext.current

    val mapView = remember {
        MapView(context).apply {
            setTileSource(TileSourceFactory.MAPNIK)
            setMultiTouchControls(true)
            isTilesScaledToDpi = true
            controller.setZoom(16.0)
        }
    }

    AndroidView(factory = { mapView }, modifier = modifier)

    LaunchedEffect(point, mapView) {
        mapView.overlays.clear()
        if (point != null) {
            val pos = GeoPoint(point.latitude, point.longitude)
            // Explicit small dot icon instead of osmdroid's default pin, which renders
            // as a big blue-ish square at low resolution.
            mapView.overlays.add(
                Marker(mapView).apply {
                    position = pos
                    title = "Last known position"
                    icon = dotIcon(context, android.graphics.Color.argb(255, 207, 34, 46))
                    setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_BOTTOM)
                }
            )
            mapView.controller.setCenter(pos)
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