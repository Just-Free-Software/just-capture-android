package fyi.justfreesoftware.justcapture.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Place
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.google.android.gms.maps.CameraUpdateFactory
import com.google.android.gms.maps.model.BitmapDescriptorFactory
import com.google.android.gms.maps.model.LatLng
import com.google.android.gms.maps.model.LatLngBounds
import com.google.maps.android.compose.ComposeMapColorScheme
import com.google.maps.android.compose.GoogleMap
import com.google.maps.android.compose.MapUiSettings
import com.google.maps.android.compose.Marker
import com.google.maps.android.compose.Polyline
import com.google.maps.android.compose.rememberCameraPositionState
import com.google.maps.android.compose.rememberUpdatedMarkerState
import fyi.justfreesoftware.justcapture.BuildConfig
import fyi.justfreesoftware.justcapture.model.SessionLocationInfo
import fyi.justfreesoftware.justcapture.ui.theme.AppColors
import fyi.justfreesoftware.justcapture.ui.theme.card

/**
 * Where a session was recorded: when and where it started, a map of the
 * route, and the position saved at the end of each clip. Each position opens
 * in a maps app. The map is left out when the build has no Maps key.
 */
@Composable
fun SessionLocationCard(info: SessionLocationInfo) {
    // Long recordings have hundreds of points; show the first few until asked.
    var showsAllPoints by remember { mutableStateOf(false) }
    val visiblePoints = if (showsAllPoints) info.points else info.points.take(COLLAPSED_POINT_COUNT)

    Column(modifier = Modifier.card(14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(
                Icons.Filled.Place,
                contentDescription = null,
                tint = AppColors.accent,
                modifier = Modifier.size(18.dp)
            )
            Text("Location", color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
        }
        if (info.startingAddress != null || info.started != null) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                info.startingAddress?.let {
                    Text(it, color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                }
                info.started?.let { Text("Started $it", color = AppColors.secondaryText, fontSize = 12.sp) }
            }
        }
        val route = remember(info) {
            info.points.mapNotNull { point ->
                val latitude = point.latitude ?: return@mapNotNull null
                val longitude = point.longitude ?: return@mapNotNull null
                LatLng(latitude, longitude)
            }
        }
        if (route.isNotEmpty() && BuildConfig.MAPS_API_KEY.isNotBlank()) {
            RouteMap(route)
        }
        visiblePoints.forEach { LocationPointRow(it) }
        if (info.points.size > COLLAPSED_POINT_COUNT) {
            TextButton(onClick = { showsAllPoints = !showsAllPoints }, contentPadding = PaddingValues(0.dp)) {
                Text(
                    if (showsAllPoints) "Show Fewer" else "Show All ${info.points.size} Locations",
                    color = AppColors.accent,
                    fontWeight = FontWeight.SemiBold
                )
            }
        }
    }
}

private const val COLLAPSED_POINT_COUNT = 5

/** The route as a line, with a pin where it started and one at the latest point. */
@Composable
private fun RouteMap(route: List<LatLng>) {
    val cameraState = rememberCameraPositionState()
    val first = route.first()
    val last = route.last()
    GoogleMap(
        modifier = Modifier
            .fillMaxWidth()
            .height(180.dp)
            .clip(RoundedCornerShape(12.dp)),
        cameraPositionState = cameraState,
        contentDescription = "Map of the recording's route",
        uiSettings = MapUiSettings(zoomControlsEnabled = false, mapToolbarEnabled = false),
        mapColorScheme = ComposeMapColorScheme.DARK,
        // Bounds can only be applied once the map has a size.
        onMapLoaded = {
            val update = if (route.size == 1) {
                CameraUpdateFactory.newLatLngZoom(first, 15f)
            } else {
                val bounds = LatLngBounds.builder().apply { route.forEach(::include) }.build()
                CameraUpdateFactory.newLatLngBounds(bounds, 80)
            }
            cameraState.move(update)
        }
    ) {
        if (route.size > 1) {
            Polyline(points = route, color = AppColors.accent, width = 10f)
        }
        Marker(
            state = rememberUpdatedMarkerState(position = first),
            title = "Start",
            icon = BitmapDescriptorFactory.defaultMarker(hue(AppColors.success))
        )
        if (route.size > 1) {
            Marker(
                state = rememberUpdatedMarkerState(position = last),
                title = "Latest",
                icon = BitmapDescriptorFactory.defaultMarker(hue(AppColors.record))
            )
        }
    }
}

/** The hue (0–360) of a theme color, for tinting a default map pin. */
private fun hue(color: Color): Float {
    val hsv = FloatArray(3)
    android.graphics.Color.colorToHSV(color.toArgb(), hsv)
    return hsv[0]
}

/** One saved position. Opens in a maps app when it has coordinates. */
@Composable
private fun LocationPointRow(point: SessionLocationInfo.Point) {
    val uriHandler = LocalUriHandler.current
    val mapUrl = point.mapUrl
    // The date is in the card's header; a row only needs the time.
    val time = point.time.substringAfterLast(" at ")
    val detail = if (mapUrl == null) {
        "$time · no location available"
    } else {
        listOfNotNull(time, "last known position".takeIf { point.isLastKnown }, point.accuracy).joinToString(" · ")
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = mapUrl != null, onClickLabel = "Open in Maps") {
                mapUrl?.let { runCatching { uriHandler.openUri(it) } }
            },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(point.label, color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Medium)
            Text(detail, color = if (mapUrl != null) AppColors.secondaryText else AppColors.warning, fontSize = 12.sp)
        }
        if (mapUrl != null) {
            Icon(
                Icons.AutoMirrored.Filled.OpenInNew,
                contentDescription = null,
                tint = AppColors.accent,
                modifier = Modifier.size(18.dp)
            )
        }
    }
}
