package tz.lc200.carcomputer

/**
 * Map style (OpenMapTiles schema) in a clean, Google-Maps-like look.
 * Day: light greys, white roads, yellow highways. Night: deep blue-grey, low glare.
 * Everything comes from files on the phone: the map (PMTiles) and the label fonts (app assets).
 */
object MapStyle {
    private class C(
        val bg: String, val residential: String, val wood: String, val grass: String, val park: String,
        val water: String, val casing: String, val minor: String, val major: String,
        val highway: String, val highwayCasing: String, val unpaved: String, val rail: String,
        val building: String, val border: String, val label: String, val halo: String, val place: String,
    )

    private val DAY = C(
        bg = "#F1F3F4", residential = "#ECEDEF", wood = "#D7ECCB", grass = "#E3F1DA", park = "#C9E9C0",
        water = "#AADAFF", casing = "#D3D7DC", minor = "#FFFFFF", major = "#FFFFFF",
        highway = "#FCD679", highwayCasing = "#E2B649", unpaved = "#E6D7B8", rail = "#C3C7CD",
        building = "#E3E4E8", border = "#9AA0A6", label = "#3C4043", halo = "#FFFFFF", place = "#202124",
    )

    private val NIGHT = C(
        bg = "#1B2430", residential = "#1F2935", wood = "#1E2F29", grass = "#1F2D2A", park = "#1C3226",
        water = "#0E2A47", casing = "#11171F", minor = "#344150", major = "#465568",
        highway = "#8A7440", highwayCasing = "#4D4126", unpaved = "#4A4232", rail = "#2C3643",
        building = "#2A3442", border = "#5B6878", label = "#C7D0DB", halo = "#1B2430", place = "#E6ECF2",
    )

    private fun width(z10: Double, z14: Double, z18: Double) =
        """["interpolate",["exponential",1.5],["zoom"],10,$z10,14,$z14,18,$z18]"""

    private const val NAME = """["coalesce",["get","name"],["get","name:latin"]]"""

    /** [pmtilesPath] is the absolute path of tanzania.pmtiles, or null if it isn't loaded yet. */
    fun json(pmtilesPath: String?, night: Boolean): String {
        val c = if (night) NIGHT else DAY
        if (pmtilesPath == null) {
            return """{"version":8,"sources":{},"layers":[{"id":"bg","type":"background","paint":{"background-color":"${c.bg}"}}]}"""
        }
        val src = "openmaptiles"
        val roadMajor = """["match",["get","class"],["primary","secondary","tertiary"],true,false]"""
        val roadHighway = """["match",["get","class"],["motorway","trunk"],true,false]"""
        val roadMinor = """["all",["match",["get","class"],["minor","service"],true,false],["!=",["get","surface"],"unpaved"]]"""
        val roadUnpaved = """["any",["==",["get","class"],"track"],["all",["match",["get","class"],["minor","service","tertiary"],true,false],["==",["get","surface"],"unpaved"]]]"""

        return """
{
  "version": 8,
  "name": "LC200 ${if (night) "night" else "day"}",
  "glyphs": "asset://glyphs/{fontstack}/{range}.pbf",
  "sources": {
    "$src": {"type": "vector", "url": "pmtiles://file://$pmtilesPath", "attribution": "© OpenStreetMap contributors"}
  },
  "layers": [
    {"id":"background","type":"background","paint":{"background-color":"${c.bg}"}},
    {"id":"residential","type":"fill","source":"$src","source-layer":"landuse",
     "filter":["match",["get","class"],["residential","suburb","neighbourhood"],true,false],
     "paint":{"fill-color":"${c.residential}"}},
    {"id":"wood","type":"fill","source":"$src","source-layer":"landcover",
     "filter":["match",["get","class"],["wood","forest"],true,false],"paint":{"fill-color":"${c.wood}"}},
    {"id":"grass","type":"fill","source":"$src","source-layer":"landcover",
     "filter":["match",["get","class"],["grass","farmland","wetland"],true,false],"paint":{"fill-color":"${c.grass}","fill-opacity":0.7}},
    {"id":"park","type":"fill","source":"$src","source-layer":"park","paint":{"fill-color":"${c.park}","fill-opacity":0.8}},
    {"id":"water","type":"fill","source":"$src","source-layer":"water","paint":{"fill-color":"${c.water}"}},
    {"id":"waterway","type":"line","source":"$src","source-layer":"waterway","minzoom":8,
     "paint":{"line-color":"${c.water}","line-width":${width(0.6, 1.5, 4.0)}}},

    {"id":"road-unpaved","type":"line","source":"$src","source-layer":"transportation","minzoom":11,
     "filter":$roadUnpaved,
     "layout":{"line-cap":"round","line-join":"round"},
     "paint":{"line-color":"${c.unpaved}","line-width":${width(0.8, 2.5, 10.0)}}},

    {"id":"road-minor-casing","type":"line","source":"$src","source-layer":"transportation","minzoom":12,
     "filter":$roadMinor,"layout":{"line-cap":"round","line-join":"round"},
     "paint":{"line-color":"${c.casing}","line-width":${width(1.0, 4.0, 18.0)}}},
    {"id":"road-major-casing","type":"line","source":"$src","source-layer":"transportation","minzoom":7,
     "filter":$roadMajor,"layout":{"line-cap":"round","line-join":"round"},
     "paint":{"line-color":"${c.casing}","line-width":${width(2.0, 7.0, 30.0)}}},
    {"id":"road-highway-casing","type":"line","source":"$src","source-layer":"transportation","minzoom":5,
     "filter":$roadHighway,"layout":{"line-cap":"round","line-join":"round"},
     "paint":{"line-color":"${c.highwayCasing}","line-width":${width(2.6, 9.0, 36.0)}}},

    {"id":"road-minor","type":"line","source":"$src","source-layer":"transportation","minzoom":12,
     "filter":$roadMinor,"layout":{"line-cap":"round","line-join":"round"},
     "paint":{"line-color":"${c.minor}","line-width":${width(0.6, 2.8, 15.0)}}},
    {"id":"road-major","type":"line","source":"$src","source-layer":"transportation","minzoom":7,
     "filter":$roadMajor,"layout":{"line-cap":"round","line-join":"round"},
     "paint":{"line-color":"${c.major}","line-width":${width(1.3, 5.5, 26.0)}}},
    {"id":"road-highway","type":"line","source":"$src","source-layer":"transportation","minzoom":5,
     "filter":$roadHighway,"layout":{"line-cap":"round","line-join":"round"},
     "paint":{"line-color":"${c.highway}","line-width":${width(1.8, 7.0, 32.0)}}},
    {"id":"rail","type":"line","source":"$src","source-layer":"transportation","minzoom":10,
     "filter":["==",["get","class"],"rail"],
     "paint":{"line-color":"${c.rail}","line-width":${width(0.8, 1.5, 3.0)}}},

    {"id":"buildings-3d","type":"fill-extrusion","source":"$src","source-layer":"building","minzoom":15,
     "paint":{"fill-extrusion-color":"${c.building}",
              "fill-extrusion-height":["coalesce",["get","render_height"],4],
              "fill-extrusion-base":["coalesce",["get","render_min_height"],0],
              "fill-extrusion-opacity":0.75}},

    {"id":"border","type":"line","source":"$src","source-layer":"boundary",
     "filter":["<=",["get","admin_level"],2],
     "paint":{"line-color":"${c.border}","line-width":1.4,"line-dasharray":[3,2]}},

    {"id":"road-names","type":"symbol","source":"$src","source-layer":"transportation_name","minzoom":13,
     "layout":{"symbol-placement":"line","text-field":$NAME,"text-font":["NotoSans-Regular"],
               "text-size":["interpolate",["linear"],["zoom"],13,11,18,15],"text-max-angle":30},
     "paint":{"text-color":"${c.label}","text-halo-color":"${c.halo}","text-halo-width":1.6}},

    {"id":"villages","type":"symbol","source":"$src","source-layer":"place","minzoom":10,
     "filter":["match",["get","class"],["village","suburb","hamlet"],true,false],
     "layout":{"text-field":$NAME,"text-font":["NotoSans-Regular"],"text-size":13},
     "paint":{"text-color":"${c.place}","text-halo-color":"${c.halo}","text-halo-width":1.8}},
    {"id":"towns","type":"symbol","source":"$src","source-layer":"place","minzoom":5,
     "filter":["match",["get","class"],["city","town"],true,false],
     "layout":{"text-field":$NAME,"text-font":["NotoSans-Bold"],
               "text-size":["interpolate",["linear"],["zoom"],5,12,12,18]},
     "paint":{"text-color":"${c.place}","text-halo-color":"${c.halo}","text-halo-width":2}}
  ]
}
""".trimIndent()
    }
}
