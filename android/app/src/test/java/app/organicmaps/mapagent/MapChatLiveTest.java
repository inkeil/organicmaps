package app.organicmaps.mapagent;

import static org.junit.Assert.*;

import android.app.Application;
import android.os.Looper;
import androidx.lifecycle.SavedStateHandle;
import app.organicmaps.R;
import app.organicmaps.sdk.Framework;
import app.organicmaps.sdk.bookmarks.data.BookmarkManager;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import org.json.*;
import org.junit.Assume;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.annotation.*;

/** Opt in with a private test gateway to exercise TLS, Codex, model inference and the actual Android read tools. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, application = Application.class)
public class MapChatLiveTest
{
  @Test
  public void roundTripPrivateGpxOnDisposableGateway() throws Exception
  {
    Assume.assumeTrue("1".equals(System.getenv("MAP_TEST_DISPOSABLE_TRACK_LIBRARY")));
    Application app = RuntimeEnvironment.getApplication();
    MapGateway gateway = MapGateway.from(System.getenv("MAP_TEST_ENDPOINT"), System.getenv("MAP_TEST_TOKEN"));
    String name = "Ridge-" + UUID.randomUUID();
    byte[] bytes = ("<gpx version='1.1' creator='test'><trk><name>" + name + "</name><trkseg>"
                   + "<trkpt lat='34' lon='108'><ele>1000</ele></trkpt>"
                   + "<trkpt lat='34.01' lon='108.01'><ele>1042</ele></trkpt></trkseg></trk></gpx>")
                       .getBytes(java.nio.charset.StandardCharsets.UTF_8);
    JSONObject first = RemoteTrackLibrary.upload(app, gateway, name + ".gpx", new java.io.ByteArrayInputStream(bytes));
    String id = first.getString("library_id");
    assertFalse(first.getBoolean("already_present"));
    assertTrue(RemoteTrackLibrary.upload(app, gateway, "copy.gpx", new java.io.ByteArrayInputStream(bytes))
                   .getBoolean("already_present"));
    var scope = new MapToolContext("map_center", "", 34, 108, -1, 0, -1, "test");
    var args = new JSONObject().put("source", "library").put("library_id", id).put("shared", true);
    AtomicReference<JSONObject> reply = new AtomicReference<>();
    TrackSharing.prepare(app, gateway, scope, args, null, reply::set);
    JSONObject review = awaitSharing(reply);
    assertEquals("awaiting_confirmation", review.getString("status"));
    assertEquals(name, review.getString("name"));
    var c = gateway.open("/v1/library/tracks/" + id + "/sharing", "GET");
    try
    {
      assertFalse(MapGateway.readJson(c, 8000).getBoolean("shared"));
    }
    finally
    {
      c.disconnect();
    }
    reply.set(null);
    TrackSharing.apply(app, gateway, scope, review, null, reply::set);
    assertTrue(awaitSharing(reply).getBoolean("shared"));
    assertFalse(TrackSharing.applyFile(app, gateway, name, new java.io.ByteArrayInputStream(bytes), false)
                    .getBoolean("shared"));
    assertTrue(
        TrackSharing.applyFile(app, gateway, name, new java.io.ByteArrayInputStream(bytes), true).getBoolean("shared"));
    var downloaded = RemoteTrackLibrary.download(app, gateway, id);
    assertEquals(name + ".gpx", downloaded.name());
    try
    {
      assertArrayEquals(bytes, java.nio.file.Files.readAllBytes(downloaded.file().toPath()));
    }
    finally
    {
      downloaded.file().delete();
    }
  }

  private static JSONObject awaitSharing(AtomicReference<JSONObject> result) throws Exception
  {
    long end = android.os.SystemClock.elapsedRealtime() + 30000;
    while (result.get() == null && android.os.SystemClock.elapsedRealtime() < end)
    {
      Thread.sleep(20);
      Shadows.shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(20));
    }
    assertNotNull(result.get());
    return result.get();
  }

  @Test
  public void pinnedWeatherGatewayReturnsBothPointsInOrder() throws Exception
  {
    String url = System.getenv("MAP_TEST_ENDPOINT"), token = System.getenv("MAP_TEST_TOKEN");
    Assume.assumeTrue(url != null && token != null);
    Application app = RuntimeEnvironment.getApplication();
    MapGateway.from(url, token).save(app);
    JSONArray points = new JSONArray()
        .put(new JSONObject().put("latitude", 34.26).put("longitude", 108.95).put("elevation", 420))
        .put(new JSONObject().put("latitude", 40.71).put("longitude", -74.01).put("elevation", 10));
    JSONArray forecasts = MapGateway.forecast(app, points).getJSONArray("forecasts");
    assertEquals(2, forecasts.length());
    assertEquals("Asia/Shanghai", forecasts.getJSONObject(0).getString("timezone"));
    assertEquals("America/New_York", forecasts.getJSONObject(1).getString("timezone"));
    for (int i = 0; i < forecasts.length(); ++i)
    {
      JSONObject daily = forecasts.getJSONObject(i).getJSONObject("daily");
      assertEquals(16, daily.getJSONArray("sunrise").length());
      assertEquals(16, daily.getJSONArray("sunset").length());
    }
  }

  @Test
  public void streamIntoOneReplyAndReopenFromLocalHistory() throws Exception
  {
    String url = System.getenv("MAP_TEST_ENDPOINT"), token = System.getenv("MAP_TEST_TOKEN");
    Assume.assumeTrue(url != null && token != null);
    Application app = RuntimeEnvironment.getApplication();
    MapGateway.from(url, token).save(app);
    var scope = new MapToolContext("map_center", "", 34, 108, -1, 0, -1, "test");
    var model = new MapChatModel(app, new SavedStateHandle());
    var parts = new ArrayList<String>();
    model.bind(scope);
    model.preview().observeForever(value -> {
      if (!value.isEmpty())
        parts.add(value);
    });
    model.send(scope, "用中文写一份约三百字的登山行前准备清单，不需要查询地图。");
    try
    {
      long end = System.currentTimeMillis() + 150000;
      while (model.busy() && System.currentTimeMillis() < end)
      {
        Thread.sleep(25);
        Shadows.shadowOf(Looper.getMainLooper()).idle();
      }
      assertFalse(model.pending());
      var transcript = model.transcript().getValue();
      assertEquals(2, transcript.size());
      assertFalse(transcript.get(1).user());
      assertTrue(
          "Expected in-progress text before completion",
          parts.stream().anyMatch(
              text -> text.length() < transcript.get(1).text().length() && transcript.get(1).text().startsWith(text)));
      assertEquals("", model.preview().getValue());
      var reopened = new MapChatModel(app, new SavedStateHandle());
      reopened.bind(new MapToolContext("map_center", "", 35, 110, -1, 0, -1, "test"));
      assertTrue(reopened.openHistory(ChatArchive.entries(app).get(0).id()));
      assertEquals(transcript, reopened.transcript().getValue());
      assertEquals(scope, reopened.scope());
    }
    finally
    {
      model.onCleared();
    }
  }

  @Implements(Framework.class)
  public static class TestFramework
  {
    @Implementation
    protected static String[] nativeGetBookmarksFilesExts()
    {
      return new String[] {".gpx"};
    }
  }

  @Implements(BookmarkManager.class)
  public static class EmptyLibrary
  {
    @Implementation
    protected static boolean nativeIsAsyncBookmarksLoadingInProgress()
    {
      return false;
    }
    @Implementation
    protected static long[] nativeNearbyTrackStarts(double lat, double lon, double radius)
    {
      return new long[0];
    }
  }

  @Implements(BookmarkManager.class)
  public static class SavedTrackFixture
  {
    static String name;
    static int exports;

    @Implementation
    protected static boolean nativeIsAsyncBookmarksLoadingInProgress()
    {
      return false;
    }
    @Implementation
    protected static boolean nativeHasTrack(long id)
    {
      return id == 17;
    }

    @Implementation
    protected app.organicmaps.sdk.bookmarks.data.Track nativeGetTrack(
        long id, Class<app.organicmaps.sdk.bookmarks.data.Track> trackClass)
    {
      var track = org.mockito.Mockito.mock(app.organicmaps.sdk.bookmarks.data.Track.class);
      org.mockito.Mockito.when(track.getName()).thenReturn(name);
      return track;
    }

    @Implementation
    protected static boolean nativeExportTrackGpx(long id, String path, BookmarkManager.TrackGpxCallback done)
        throws java.io.IOException
    {
      exports++;
      java.nio.file.Files.write(
          new java.io.File(path).toPath(),
          ("<gpx><trk><name>" + name
           + "</name><trkseg><trkpt lat='34' lon='109'/><trkpt lat='34.01' lon='109'/></trkseg></trk></gpx>")
              .getBytes(java.nio.charset.StandardCharsets.UTF_8));
      done.onExported(true);
      return true;
    }
  }

  @Test
  @Config(shadows = {TestFramework.class, SavedTrackFixture.class})
  public void askToShareSelectedTrackAndWaitForDeviceConfirmation() throws Exception
  {
    Assume.assumeTrue("1".equals(System.getenv("MAP_TEST_SHARING_CHAT")));
    Application app = RuntimeEnvironment.getApplication();
    var gateway = MapGateway.from(System.getenv("MAP_TEST_ENDPOINT"), System.getenv("MAP_TEST_TOKEN"));
    gateway.save(app);
    String name = "Test ridge " + UUID.randomUUID();
    SavedTrackFixture.name = name;
    SavedTrackFixture.exports = 0;
    String process =
        MapToolContext.capture(org.mockito.Mockito.mock(app.organicmaps.sdk.bookmarks.data.MapObject.class)).process();
    var scope = new MapToolContext("track", name, 34, 109, 17, 1100, 0, process);
    var model = new MapChatModel(app, new SavedStateHandle());
    try
    {
      model.bind(scope);
      model.send(scope, "把这条轨迹共享出去");
      waitForChat(model);
      assertFalse("Missing sharing proposal: " + model.transcript().getValue(), model.receipt().getValue().isEmpty());
      JSONObject review = new JSONObject(model.receipt().getValue());
      assertEquals("selected", review.getString("source"));
      assertEquals(name, review.getString("name"));
      assertEquals(0, SavedTrackFixture.exports);
      model.applySharing(review.toString());
      waitForChat(model);
      assertEquals(1, SavedTrackFixture.exports);
      assertEquals("", model.receipt().getValue());
      assertEquals(app.getString(R.string.agent_track_shared, name),
                   model.transcript().getValue().get(model.transcript().getValue().size() - 1).text());
    }
    finally
    {
      model.onCleared();
    }
  }

  private static void waitForChat(MapChatModel model) throws Exception
  {
    long end = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(160);
    while (model.busy() && System.nanoTime() < end)
    {
      Thread.sleep(30);
      Shadows.shadowOf(Looper.getMainLooper()).idle();
    }
    assertFalse(model.busy());
    assertFalse(model.pending());
  }

  @Test
  @Config(shadows = {TestFramework.class, EmptyLibrary.class})
  public void askForForecastThenSearchOnlineFromSameConversation() throws Exception
  {
    String url = System.getenv("MAP_TEST_ENDPOINT"), token = System.getenv("MAP_TEST_TOKEN");
    Assume.assumeTrue(url != null && token != null);
    var gateway = MapGateway.from(url, token);
    if (Boolean.parseBoolean(System.getenv("MAP_TEST_BUNDLED")))
    {
      var bundled = MapGateway.load(RuntimeEnvironment.getApplication());
      assertTrue("The bundled test profile must match the test gateway", gateway.equals(bundled));
      gateway = bundled;
    }
    String session = UUID.randomUUID().toString();
    var scope = new MapToolContext("selected_point", "黑森林", 48.06, 8.05, -1, 0, -1, "test");
    for (String[] sample : new String[][] {
             {"用工具查所选点最近一天的天气，仅回复摄氏温度和降雨概率。", "get_weather_forecast"},
             {"再从在线 Waymarked Trails 轨迹库搜索 Tuniberg-Westweg，返回第一条的名称。", "search_online_tracks"},
             {"这个地点附近，周末适合走哪条线？请结合路线和天气挑一条。", "search_online_tracks", NearbyHikes.MAP}})
    {
      JSONObject base = new JSONObject().put("session", session).put("request", UUID.randomUUID().toString());
      String message = MapChatModel.phoneQuestion(sample[0]);
      JSONObject event = gateway.post("turn", new JSONObject(base.toString()).put("message", message));
      Set<String> used = new HashSet<>();
      long end = System.currentTimeMillis() + 150000;
      while (event.has("calls") && System.currentTimeMillis() < end)
      {
        JSONArray calls = event.getJSONArray("calls");
        if (calls.length() == 0)
        {
          Thread.sleep(350);
          event = gateway.post("poll", base);
          continue;
        }
        JSONObject call = calls.getJSONObject(0);
        String name = call.getString("name");
        AtomicReference<JSONObject> result = new AtomicReference<>();
        MapAgentTools.call(RuntimeEnvironment.getApplication(), scope, call.getString("id"), name,
                           call.getJSONObject("arguments"), null, result::set);
        while (result.get() == null && System.currentTimeMillis() < end)
        {
          Thread.sleep(20);
          Shadows.shadowOf(Looper.getMainLooper()).idle();
        }
        assertNotNull(result.get());
        assertTrue("Tool failed: " + name + " " + result.get().optString("error"), result.get().optBoolean("ok"));
        if (name.equals("get_weather_forecast"))
          assertTrue(result.get().getJSONArray("days").length() > 0);
        if (name.equals("search_online_tracks"))
        {
          assertTrue(result.get().getJSONArray("tracks").length() > 0);
          if (sample.length > 2 && sample[2].equals(call.getJSONObject("arguments").optString("query")))
          {
            assertTrue(
                result.get().getJSONArray("tracks").getJSONObject(0).getJSONObject("weekend_weather").getBoolean("ok"));
            used.add(sample[2]);
          }
        }
        used.add(name);
        event = gateway.post(
            "result", new JSONObject(base.toString()).put("call", call.getString("id")).put("result", result.get()));
      }
      assertTrue("Model failed: " + event.optString("error"),
                 event.has("answer") && !event.getString("answer").isEmpty());
      assertTrue(used.contains(sample[1]));
      if (sample.length > 2)
        assertTrue("Expected nearby route evidence", used.contains(sample[2]));
      assertEquals(event.toString(),
                   gateway.post("turn", new JSONObject(base.toString()).put("message", message)).toString());
    }
  }
}
