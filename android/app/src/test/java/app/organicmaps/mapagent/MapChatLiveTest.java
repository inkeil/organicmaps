package app.organicmaps.mapagent;

import static org.junit.Assert.*;

import android.app.Application;
import android.os.Looper;
import androidx.lifecycle.SavedStateHandle;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import org.json.*;
import org.junit.Assume;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.annotation.Config;

/** Opt in with a private test gateway to exercise TLS, Codex, model inference and the actual Android read tools. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, application = Application.class)
public class MapChatLiveTest
{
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

  @Test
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
    var scope = new MapToolContext("selected_point", "香山", 39.99, 116.19, -1, 0, -1, "test");
    for (String[] sample : new String[][] {
             {"用工具查所选点最近一天的天气，仅回复摄氏温度和降雨概率。", "get_weather_forecast"},
             {"再从在线 Waymarked Trails 轨迹库搜索 Tuniberg-Westweg，返回第一条的名称。", "search_online_tracks"}})
    {
      JSONObject base = new JSONObject().put("session", session).put("request", UUID.randomUUID().toString());
      JSONObject event = gateway.post("turn", new JSONObject(base.toString()).put("message", sample[0]));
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
          assertTrue(result.get().getJSONArray("tracks").length() > 0);
        used.add(name);
        event = gateway.post(
            "result", new JSONObject(base.toString()).put("call", call.getString("id")).put("result", result.get()));
      }
      assertTrue("Model failed: " + event.optString("error"),
                 event.has("answer") && !event.getString("answer").isEmpty());
      assertTrue(used.contains(sample[1]));
      assertEquals(event.toString(),
                   gateway.post("turn", new JSONObject(base.toString()).put("message", sample[0])).toString());
    }
  }
}
