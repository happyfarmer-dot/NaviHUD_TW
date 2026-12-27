package tw.navihud.engine

import org.junit.Assert.assertEquals
import org.junit.Test

class OsmTrafficSignalIntersectionNameTest {

    @Test
    fun parseOverpassSignalsJson_buildsIntersectionNameFromParentWays() {
        val sampleJson = """
            {
              "elements": [
                { "type": "node", "id": 1001, "lat": 24.991, "lon": 121.312, "tags": { "highway": "traffic_signals" } },
                { "type": "node", "id": 1002, "lat": 24.992, "lon": 121.313, "tags": { "highway": "traffic_signals", "name": "文化新府路口" } },
                { "type": "way", "id": 2001, "nodes": [999, 1001, 1003], "tags": { "highway": "primary", "name": "中正路" } },
                { "type": "way", "id": 2002, "nodes": [888, 1001, 889], "tags": { "highway": "secondary", "name": "三民路一段" } }
              ]
            }
        """.trimIndent()

        val signals = OsmTrafficSignalClient.parseOverpassSignalsJson(sampleJson)
        assertEquals(2, signals.size)
        assertEquals("中正路×三民路一段口", signals[0].name)
        assertEquals("文化新府路口", signals[1].name)
    }
}
