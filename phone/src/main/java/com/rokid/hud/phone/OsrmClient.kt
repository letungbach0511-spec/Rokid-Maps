package com.rokid.hud.phone

import com.rokid.hud.shared.protocol.Waypoint
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

data class NavigationStep(
    val instruction: String,
    val maneuver: String,
    val distance: Double,
    val duration: Double,
    val locationLat: Double,
    val locationLng: Double
)

data class RouteResult(
    val waypoints: List<Waypoint>,
    val steps: List<NavigationStep>,
    val totalDistance: Double,
    val totalDuration: Double
)

object OsrmClient {

    // Máy chủ chính: Valhalla OpenStreetMap chế độ xe máy phổ thông (0đ, không cần Key)
    private const val VALHALLA_URL = "https://valhalla1.openstreetmap.de/route"
    // Máy chủ dự phòng tự động: FOSSGIS OSM 2 bánh (kích hoạt khi máy chủ chính bận)
    private const val FALLBACK_TWO_WHEELER_URL = "https://routing.openstreetmap.de/routed-bike/route/v1/driving"
    private const val USER_AGENT = "RokidHudMaps-ShopeeFood/1.0"

    fun getRoute(fromLat: Double, fromLng: Double, toLat: Double, toLng: Double): RouteResult {
        return try {
            fetchFromUrl(buildValhallaScooterUrl(fromLat, fromLng, toLat, toLng))
        } catch (_: Exception) {
            val fallbackUrl = "$FALLBACK_TWO_WHEELER_URL/$fromLng,$fromLat;$toLng,$toLat?overview=full&geometries=geojson&steps=true"
            fetchFromUrl(fallbackUrl)
        }
    }

    private fun fetchFromUrl(urlString: String): RouteResult {
        val conn = URL(urlString).openConnection() as HttpURLConnection
        conn.setRequestProperty("User-Agent", USER_AGENT)
        conn.connectTimeout = 10000
        conn.readTimeout = 10000

        return try {
            val code = conn.responseCode
            if (code !in 200..299) {
                val err = conn.errorStream?.bufferedReader()?.readText().orEmpty()
                throw RuntimeException("HTTP $code: $err")
            }
            val body = conn.inputStream.bufferedReader().readText()
            parseRouteResponse(body)
        } finally {
            conn.disconnect()
        }
    }

    private fun buildValhallaScooterUrl(
        fromLat: Double,
        fromLng: Double,
        toLat: Double,
        toLng: Double
    ): String {
        val locations = JSONArray()
            .put(JSONObject().put("lat", fromLat).put("lon", fromLng).put("type", "break"))
            .put(JSONObject().put("lat", toLat).put("lon", toLng).put("type", "break"))

        val scooterOpts = JSONObject()
            .put("use_highways", 0.0) // Tuyệt đối né đường cao tốc
            .put("use_tolls", 0.0)    // Né trạm thu phí ô tô
            .put("use_primary", 0.8)  // Đi đường trục nội đô và hẻm thông
            .put("top_speed", 60)     // Tốc độ xe máy đô thị (km/h)

        val payload = JSONObject()
            .put("locations", locations)
            .put("costing", "motor_scooter")
            .put("costing_options", JSONObject().put("motor_scooter", scooterOpts))
            .put("directions_options", JSONObject().put("units", "kilometers"))
            .put("format", "osrm")
            .put("shape_format", "geojson")

        val encoded = URLEncoder.encode(payload.toString(), "UTF-8")
        return "$VALHALLA_URL?json=$encoded"
    }

    private fun parseRouteResponse(body: String): RouteResult {
        val json = JSONObject(body)
        val statusCode = json.optString("code", "")
        if (!statusCode.equals("Ok", ignoreCase = true)) {
            throw RuntimeException("Routing error: ${json.optString("message", statusCode)}")
        }

        val route = json.getJSONArray("routes").getJSONObject(0)
        val totalDistance = route.getDouble("distance")
        val totalDuration = route.getDouble("duration")

        val rawPoints = extractGeometryPoints(route)
        val waypoints = mutableListOf<Waypoint>()
        val stride = maxOf(1, rawPoints.size / 500)
        for (i in rawPoints.indices step stride) {
            waypoints.add(rawPoints[i])
        }
        if (waypoints.size > 1 && rawPoints.isNotEmpty()) {
            val lastWp = rawPoints.last()
            if (waypoints.last() != lastWp) waypoints.add(lastWp)
        }

        val steps = mutableListOf<NavigationStep>()
        val legs = route.getJSONArray("legs")
        for (li in 0 until legs.length()) {
            val legSteps = legs.getJSONObject(li).getJSONArray("steps")
            for (si in 0 until legSteps.length()) {
                val s = legSteps.getJSONObject(si)
                val m = s.getJSONObject("maneuver")
                val loc = m.getJSONArray("location")
                val type = m.optString("type", "continue")
                val modifier = m.optString("modifier", "")
                val name = s.optString("name", "")

                steps.add(NavigationStep(
                    instruction = buildInstruction(type, modifier, name),
                    maneuver = toManeuverKey(type, modifier),
                    distance = s.optDouble("distance", 0.0),
                    duration = s.optDouble("duration", 0.0),
                    locationLat = loc.getDouble(1),
                    locationLng = loc.getDouble(0)
                ))
            }
        }

        return RouteResult(waypoints, steps, totalDistance, totalDuration)
    }

    private fun extractGeometryPoints(route: JSONObject): List<Waypoint> {
        val geomObj = route.optJSONObject("geometry")
        if (geomObj != null) {
            val coords = geomObj.getJSONArray("coordinates")
            val list = ArrayList<Waypoint>(coords.length())
            for (i in 0 until coords.length()) {
                val c = coords.getJSONArray(i)
                list.add(Waypoint(latitude = c.getDouble(1), longitude = c.getDouble(0)))
            }
            return list
        }
        val encoded = route.optString("geometry", "")
        return if (encoded.isNotBlank()) decodePolyline(encoded, 1e6) else emptyList()
    }

    private fun decodePolyline(encoded: String, precision: Double): List<Waypoint> {
        val poly = mutableListOf<Waypoint>()
        var index = 0
        var lat = 0
        var lng = 0
        while (index < encoded.length) {
            var shift = 0
            var result = 0
            var b: Int
            do {
                b = encoded[index++].code - 63
                result = result or ((b and 0x1f) shl shift)
                shift += 5
            } while (b >= 0x20 && index < encoded.length)
            val dlat = if ((result and 1) != 0) (result shr 1).inv() else (result shr 1)
            lat += dlat

            shift = 0
            result = 0
            do {
                if (index >= encoded.length) break
                b = encoded[index++].code - 63
                result = result or ((b and 0x1f) shl shift)
                shift += 5
            } while (b >= 0x20 && index < encoded.length)
            val dlng = if ((result and 1) != 0) (result shr 1).inv() else (result shr 1)
            lng += dlng

            poly.add(Waypoint(latitude = lat / precision, longitude = lng / precision))
        }
        return poly
    }

    private fun buildInstruction(type: String, modifier: String, name: String): String {
        val street = if (name.isBlank()) "" else " vào $name"
        return when (type) {
            "depart" -> if (name.isBlank()) "Bắt đầu di chuyển" else "Đi theo $name"
            "arrive" -> "Đã đến điểm giao"
            "turn" -> "${modifierLabel(modifier)}$street"
            "new name" -> "Đi tiếp$street"
            "merge" -> "Nhập làn$street"
            "on ramp" -> "Lên đường dẫn$street"
            "off ramp" -> "Rẽ ra lối thoát$street"
            "fork" -> "${modifierLabel(modifier)} ở ngã ba$street"
            "end of road" -> "${modifierLabel(modifier)} cuối đường$street"
            "continue" -> "Đi thẳng$street"
            "roundabout", "rotary" -> "Vào vòng xuyến, rẽ ra$street"
            "roundabout turn" -> "${modifierLabel(modifier)} tại vòng xuyến$street"
            "notification" -> name.ifBlank { "Đi tiếp" }
            else -> "Đi tiếp$street"
        }
    }

    private fun modifierLabel(modifier: String): String = when (modifier) {
        "left" -> "Rẽ trái"
        "right" -> "Rẽ phải"
        "straight" -> "Đi thẳng"
        "slight left" -> "Chếch trái"
        "slight right" -> "Chếch phải"
        "sharp left" -> "Quẹo gắt bên trái"
        "sharp right" -> "Quẹo gắt bên phải"
        "uturn" -> "Quay đầu"
        else -> "Đi tiếp"
    }

    private fun toManeuverKey(type: String, modifier: String): String = when {
        type == "arrive" -> "arrive"
        type == "depart" -> "depart"
        type == "roundabout" || type == "rotary" -> modifier.ifBlank { "straight" }
        modifier.isNotBlank() -> modifier
        else -> "straight"
    }
}