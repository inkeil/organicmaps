package app.organicmaps.mapagent;

import static org.junit.Assert.*;

import android.app.Application;
import app.organicmaps.sdk.bookmarks.data.ElevationInfo;
import org.json.*;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, application = Application.class)
public class TrackClimbsTest
{
  private static JSONObject describe(double[] d, int[] h, double... gaps) throws JSONException
  {
    ElevationInfo.Point[] p = new ElevationInfo.Point[d.length];
    for (int i = 0; i < d.length; i++)
      p[i] = new ElevationInfo.Point(d[i], h[i]);
    return TrackClimbs.describe(new ElevationInfo(p, 0, gaps), d[d.length - 1]);
  }

  @Test
  public void windowMayEndAtAVertexAndStartBetweenSamples() throws Exception
  {
    JSONObject r = describe(new double[] {0, 800, 1020, 1500, 2300}, new int[] {0, 8, 8, 104, 0});
    JSONObject km = r.getJSONObject("most_ascent_1000m");
    assertEquals(500, km.getDouble("start_m"), 1e-8);
    assertEquals(1500, km.getDouble("end_m"), 1e-8);
    assertEquals(99, km.getDouble("ascent_m"), 1e-8);
    assertEquals(1000, r.getJSONObject("most_ascent_500m").getDouble("start_m"), 1e-8);
    assertEquals(104, r.getJSONObject("largest_sustained_net_rise").getDouble("net_rise_m"), 1e-8);
  }

  @Test
  public void outAndBackUsesRecordedOrderAndPlansEveryLeg() throws Exception
  {
    JSONObject r = describe(new double[] {0, 500, 1000, 1500, 2000}, new int[] {10, 110, 210, 110, 10});
    JSONObject km = r.getJSONObject("most_ascent_1000m");
    assertEquals(0, km.getDouble("start_m"), 0);
    assertEquals(200, km.getDouble("ascent_m"), 0);
    JSONObject pace = r.getJSONObject("hiking_plan");
    JSONArray parts = pace.getJSONArray("stages");
    assertEquals(2, parts.length());
    assertEquals(35, parts.getJSONObject(0).getInt("moving_min"));
    assertEquals(200, parts.getJSONObject(1).getInt("descent_m"));
    assertEquals(0, parts.getJSONObject(1).getInt("ascent_m"));
    assertEquals(60, pace.getInt("moving_min"));
    assertEquals(10, pace.getInt("break_total_min"));
    assertEquals(70, parts.getJSONObject(1).getInt("arrival_min_from_start"));
  }

  @Test
  public void gapsHaveNoElevationGainAndAreNotBridgedByAWindow() throws Exception
  {
    JSONObject r = describe(new double[] {0, 600, 600, 1200}, new int[] {0, 30, 1000, 1060}, 600);
    JSONObject km = r.getJSONObject("most_ascent_1000m");
    assertEquals(600, km.getDouble("start_m"), 0);
    assertEquals(600, km.getDouble("length_m"), 0);
    assertEquals(60, km.getDouble("ascent_m"), 0);
    assertEquals(60, r.getJSONObject("largest_sustained_net_rise").getDouble("net_rise_m"), 0);
    JSONArray parts = r.getJSONObject("hiking_plan").getJSONArray("stages");
    assertEquals(30, parts.getJSONObject(0).getInt("ascent_m"));
    assertEquals(1, parts.getJSONObject(1).getInt("track_gaps"));
    assertEquals(60, parts.getJSONObject(1).getInt("ascent_m"));
    var sameHeight = describe(new double[] {0, 600, 600, 1200}, new int[] {0, 30, 30, 90}, 600);
    assertEquals(600, sameHeight.getJSONObject("most_ascent_1000m").getDouble("length_m"), 0);
  }

  @Test
  public void smallDipsAndMissingHeightsHaveExplicitMeanings() throws Exception
  {
    var r = describe(new double[] {0, 80, 160, 240, 320, 430}, new int[] {0, 20, 16, 40, 30, 48});
    var climb = r.getJSONObject("largest_sustained_net_rise");
    assertEquals(40, climb.getDouble("net_rise_m"), 0);
    assertEquals(44, climb.getDouble("ascent_m"), 0);
    assertEquals(62, r.getJSONObject("most_ascent_1000m").getDouble("ascent_m"), 0);
    assertEquals("no_ascent", describe(new double[] {0, 800}, new int[] {20, 0}).getString("status"));
    JSONObject missing = TrackClimbs.describe(null, 4000);
    assertEquals("missing_elevation", missing.getString("status"));
    assertFalse(missing.getJSONObject("hiking_plan").getBoolean("elevation_available"));
    assertFalse(missing.getJSONObject("hiking_plan").getJSONArray("stages").getJSONObject(0).has("ascent_m"));
    assertEquals("no_measurable_distance", describe(new double[] {0, 0}, new int[] {0, 10}).getString("status"));
  }

  @Test
  public void bothSnapshotsExposeAnalysisThroughTheExistingMapTool() throws Exception
  {
    var data = describe(new double[] {0, 700}, new int[] {0, 100});
    var context = new MapToolContext("track", "Ridge", 40, 116, 17, 700, -1, "old", data.toString());
    var restored = MapToolContext.restore(MapToolContext.restore(context.bundle()).snapshot()).describe();
    assertEquals(100, restored.getJSONObject("climb_analysis").getJSONObject("most_ascent_1000m").getDouble("ascent_m"),
                 0);
    assertTrue(restored.getJSONObject("hiking_plan").has("stages"));
    JSONObject old = context.snapshot();
    old.remove("climbs");
    assertEquals("reselect_track",
                 MapToolContext.restore(old).describe().getJSONObject("climb_analysis").getString("status"));
  }
  @Test
  public void unequalSpacingMatchesAllIntegralWindowStarts() throws Exception
  {
    var random = new java.util.Random(5131);
    for (int sample = 0; sample < 12; sample++)
    {
      double[] d = new double[15];
      int[] h = new int[d.length];
      for (int i = 1; i < d.length; i++)
      {
        d[i] = d[i - 1] + 60 + random.nextInt(160);
        h[i] = h[i - 1] + random.nextInt(100) - 40;
      }
      double[] cumulative = new double[(int) d[d.length - 1] + 1];
      int edge = 1;
      for (int m = 1; m < cumulative.length; m++)
      {
        while (m > d[edge])
          edge++;
        cumulative[m] = cumulative[m - 1] + Math.max(0, h[edge] - h[edge - 1]) / (d[edge] - d[edge - 1]);
      }
      JSONObject result = describe(d, h);
      for (int width : new int[] {500, 1000})
      {
        double bestGain = -1;
        int earliest = -1;
        for (int m = 0; m + width < cumulative.length; m++)
        {
          double gain = cumulative[m + width] - cumulative[m];
          if (gain > bestGain + 1e-7)
          {
            bestGain = gain;
            earliest = m;
          }
        }
        var actual = result.getJSONObject("most_ascent_" + width + "m");
        assertEquals(bestGain, actual.getDouble("ascent_m"), 1e-7);
        assertEquals(earliest, actual.getDouble("start_m"), 1e-7);
      }
    }
  }
}
