package app.organicmaps.mapagent;
import static org.junit.Assert.*;

import android.app.Application;
import app.organicmaps.sdk.util.concurrency.ThreadPool;
import android.content.ContextWrapper;
import android.content.res.AssetManager;
import androidx.lifecycle.SavedStateHandle;
import java.io.*;
import java.nio.charset.StandardCharsets;
import javax.xml.parsers.DocumentBuilderFactory;
import org.json.*;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, application = Application.class)
public class MapChatTest
{
  private static final String TOKEN = "test-only-test-only-test-only-test-only";

  @Test
  public void newInstallUsesBundledProfileAndKeepsManualOverride() throws Exception
  {
    var assets = org.mockito.Mockito.mock(AssetManager.class);
    var ctx = new ContextWrapper(RuntimeEnvironment.getApplication()) {
      @Override
      public AssetManager getAssets()
      {
        return assets;
      }
    };
    String path = "map-assistant/phone-connection";
    var pinned = MapGateway.from("https://example.org:18443#sha256=" + "01".repeat(32), TOKEN);
    org.mockito.Mockito.when(assets.open(path))
        .thenReturn(new ByteArrayInputStream((pinned.endpoint() + "\n" + TOKEN + "\n").getBytes(StandardCharsets.UTF_8)))
        .thenThrow(new FileNotFoundException(path));
    assertEquals(pinned, MapGateway.load(ctx));
    assertNull(MapGateway.load(ctx));
    var manual = MapGateway.from("https://other.example.org", TOKEN);
    manual.save(ctx);
    assertEquals(manual, MapGateway.load(ctx));
    org.mockito.Mockito.verify(assets, org.mockito.Mockito.times(2)).open(path);
  }

  @Test
  public void gatewayRequiresHttpsAndBindsPinToSettings() throws Exception
  {
    var good = MapGateway.from("https://example.org:8443#sha256="
                                   + "01".repeat(32),
                               TOKEN);
    good.save(RuntimeEnvironment.getApplication());
    assertEquals(good, MapGateway.load(RuntimeEnvironment.getApplication()));
    for (String url : new String[] {"http://example.org", "https://user@example.org", "https://example.org#untrusted",
                                    "https://example.org?token=x"})
      assertThrows(IOException.class, () -> MapGateway.from(url, TOKEN));
    assertThrows(IOException.class, () -> MapGateway.from("https://example.org", "short"));
  }

  @Test
  public void savedNoticeKeepsOriginalCheckTimeAndTrack() throws Exception
  {
    Application app = RuntimeEnvironment.getApplication();
    JSONObject notice = new JSONObject().put("checked_at", "2026-12-04T00:00:00Z").put("place", "North entrance");
    TrackNotice.save(app, "ridge", notice, "Reopening notice and its source");
    TrackNotice.save(app, "ridge", new JSONObject(notice.toString()).put("checked_at", "2026-12-03T00:00:00Z"), "Old");
    ThreadPool.getStorage().submit(() -> {}).get();
    assertEquals("Reopening notice and its source", TrackNotice.read(app, "ridge").getString("answer"));
    assertEquals(notice.getString("checked_at"), TrackNotice.read(app, "ridge").getString("checked_at"));
    assertNull(TrackNotice.read(app, "other"));
  }

  @Test
  public void draftsStayWithTheirMapSelection() throws Exception
  {
    Application app = RuntimeEnvironment.getApplication();
    MapGateway.from("https://example.org", TOKEN).save(app);
    var point = new MapToolContext("selected_point", "Hill", 40, 116, -1, 0, -1, "p");
    var m = new MapChatModel(app, new SavedStateHandle());
    m.bind(point);
    m.draft("Weekend?");
    var reopened = new MapChatModel(app, new SavedStateHandle());
    reopened.bind(point);
    assertEquals("Weekend?", reopened.draft());
    MapGateway.from("https://second.example.org", TOKEN).save(app);
    var moved = new MapChatModel(app, new SavedStateHandle());
    moved.bind(point);
    assertNull(moved.draft());
  }

  @Test
  public void onlineImportPreservesNameAttributionAndSeparateWays() throws Exception
  {
    var way = new JSONObject("{\"geometry\":{\"type\":\"LineString\",\"coordinates\":[[0,0],[111319.49,111325.14]]}}");
    var data = new JSONObject()
                   .put("id", 55)
                   .put("name", "Route <A>")
                   .put("route", new JSONObject().put("main", new JSONArray().put(new JSONObject().put(
                                                                  "ways", new JSONArray().put(way).put(way)))));
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    OnlineTracks.writeGpx(data, out);
    var doc =
        DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(new ByteArrayInputStream(out.toByteArray()));
    assertEquals("Route <A>", doc.getElementsByTagName("name").item(0).getTextContent());
    assertTrue(doc.getElementsByTagName("desc").item(0).getTextContent().contains("OpenStreetMap"));
    assertEquals(2, doc.getElementsByTagName("trkseg").getLength());
    var p = (org.w3c.dom.Element) doc.getElementsByTagName("trkpt").item(1);
    assertEquals(1, Double.parseDouble(p.getAttribute("lat")), 0.0001);
    assertEquals(1, Double.parseDouble(p.getAttribute("lon")), 0.0001);
  }
}
