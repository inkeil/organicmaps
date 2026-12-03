package app.organicmaps.mapagent;

import static org.junit.Assert.*;

import android.app.Application;
import app.organicmaps.weather.AgentForecast;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import org.json.*;
import org.junit.*;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, application = Application.class)
public class NearbyHikesTest
{
  @Test
  public void areaSearchConvertsMercatorAndFiltersByRecordedStart() throws Exception
  {
    String id = "6854599";
    var point = new JSONArray("[894000,6111000]");
    var geom = new JSONObject().put("type", "LineString").put("coordinates", new JSONArray().put(point).put(point));
    var segment = new JSONObject().put("ways", new JSONArray().put(new JSONObject().put("geometry", geom)));
    var route = new JSONObject().put("length", 9415).put("main", new JSONArray().put(segment));
    var detail = new JSONObject().put("id", id).put("type", "relation").put("name", "Loop").put("route", route);
    var row = NearbyHikes.fromDetail(detail, id, 48.06, 8.05);
    assertNotNull(row);
    assertEquals(id, row.getString("relation_id"));
    assertEquals(9415, row.getInt("length_m"));
    assertEquals(8.031, row.getDouble("start_lon"), 0.002);
    assertTrue(row.getInt("access_distance_m") > 500);
    assertNull(NearbyHikes.fromDetail(detail, id, 49.06, 8.05));
    assertNull(NearbyHikes.fromDetail(detail, "100", 48.06, 8.05));
    assertEquals(1, NearbyHikes.boxes(48.06, 8.05).size());
    assertEquals(2, NearbyHikes.boxes(5, 179.99).size());
    for (String box : NearbyHikes.boxes(5, -179.99))
    {
      String[] bounds = box.split(",");
      assertTrue(Double.parseDouble(bounds[0]) < Double.parseDouble(bounds[2]));
      assertTrue(Double.parseDouble(bounds[1]) < Double.parseDouble(bounds[3]));
    }
  }

  @Test
  public void unavailableDeviceFixDoesNotUseMapCenter() throws Exception
  {
    var scope = new MapToolContext("map_center", "", 40, 116, -1, 0, -1, "test");
    var response = new AtomicReference<JSONObject>();
    MapAgentTools.call(RuntimeEnvironment.getApplication(), scope, "test", "search_online_tracks",
                       new JSONObject().put("query", NearbyHikes.GPS), null, response::set);
    assertEquals("recent_device_location_required", response.get().getString("error"));
  }

  @Test
  public void weatherConversationKeepsItsOwnDateAndAltitude() throws Exception
  {
    var day = LocalDate.of(2026, 12, 6);
    var scope = MapToolContext.weather("Summit", 40, 116, 1700, day);
    assertEquals(scope, MapToolContext.restore(scope.bundle()));
    assertEquals(scope, MapToolContext.restore(scope.snapshot()));
    assertEquals(1700, scope.describe().getInt("elevation_m"));
    assertEquals(day.toString(), scope.describe().getString("forecast_local_date"));
    assertNotEquals(ChatArchive.key(scope),
                    ChatArchive.key(MapToolContext.weather("Summit", 40, 116, 1700, day.plusDays(1))));
  }

  @Test
  public void liveNearbyCatalogReturnsImportableRoutesAndWeekendWeather() throws Exception
  {
    Assume.assumeTrue(Boolean.parseBoolean(System.getenv("MAP_NEARBY_LIVE")));
    List<JSONObject> rows = new ArrayList<>();
    assertNotEquals("unavailable", NearbyHikes.addOnline(48.06, 8.05, rows));
    assertFalse(rows.isEmpty());
    AgentForecast.addWeekendWeather(RuntimeEnvironment.getApplication(), rows, Instant.now());
    for (var row : rows)
    {
      assertTrue(row.getInt("access_distance_m") <= 30000);
      assertTrue(row.getString("source_url").endsWith(row.getString("relation_id")));
      assertTrue(row.getJSONObject("weekend_weather").toString(),
                 row.getJSONObject("weekend_weather").getBoolean("ok"));
    }
  }
}
