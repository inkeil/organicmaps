package app.organicmaps.mapagent;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

import android.app.Application;
import android.os.Looper;
import androidx.lifecycle.SavedStateHandle;
import app.organicmaps.sdk.bookmarks.data.BookmarkCategory;
import app.organicmaps.sdk.bookmarks.data.BookmarkManager;
import app.organicmaps.sdk.bookmarks.data.Track;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.ssl.HttpsURLConnection;
import org.json.*;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.annotation.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, application = Application.class,
        shadows = {LocalTrackBatchTest.SavedTracks.class, MapChatLiveTest.TestFramework.class})
public class LocalTrackBatchTest
{
  @Implements(BookmarkManager.class)
  public static class SavedTracks
  {
    static long[] first, second;
    static int generation;
    static final List<Long> exported = new ArrayList<>();

    @Implementation
    protected List<BookmarkCategory> getCategories()
    {
      var a = mock(BookmarkCategory.class);
      var b = mock(BookmarkCategory.class);
      when(a.getTrackIds()).thenReturn(first);
      when(b.getTrackIds()).thenReturn(second);
      return List.of(a, b);
    }
    @Implementation
    protected boolean isAsyncBookmarksLoadingInProgress()
    {
      return false;
    }
    @Implementation
    protected int getLoadingGeneration()
    {
      return generation;
    }
    @Implementation
    protected boolean hasTrack(long id)
    {
      return true;
    }
    @Implementation
    protected Track getTrack(long id)
    {
      var track = mock(Track.class);
      when(track.getName()).thenReturn("Track " + id);
      return track;
    }
    @Implementation
    protected static boolean nativeExportTrackGpx(long id, String path, BookmarkManager.TrackGpxCallback cb)
        throws Exception
    {
      exported.add(id);
      Files.writeString(new File(path).toPath(), "<gpx><trk><name>Track " + id + "</name></trk></gpx>");
      cb.onExported(true);
      return true;
    }
  }

  @Test
  public void recognizesBatchScopeAndDistinguishesVisibility()
  {
    for (String q : List.of("把我本地所有轨迹都上传到轨迹库", "请帮我上传所有本地轨迹", "把我的轨迹都备份到轨迹库",
                            "把我本地所有估计都分享或者上传到轨迹库"))
      assertEquals(q, "upload", LocalTrackBatch.command(q));
    for (String q :
         List.of("分享我的所有轨迹", "把我本地所有轨迹都分享", "把全部轨迹共享到轨迹库", "把我本地的所有轨迹分享出去"))
      assertEquals(q, "share", LocalTrackBatch.command(q));
    for (String q : List.of("我能分享所有轨迹吗", "不要分享所有轨迹", "分享这条轨迹", "把本地所有轨迹分享给朋友",
                            "只上传秦岭这个收藏夹的轨迹", "保存所有轨迹"))
      assertNull(q, LocalTrackBatch.command(q));
  }

  @Test
  public void confirmationUsesOriginalSetAndRetriesOnlyFailedUploads() throws Exception
  {
    exercise(false);
  }

  @Test
  public void confirmedShareUsesSharedEndpointAndSurvivesReopeningChat() throws Exception
  {
    exercise(true);
  }

  private void exercise(boolean share) throws Exception
  {
    Application app = RuntimeEnvironment.getApplication();
    var scope = new MapToolContext("map_center", "hill", 34, 109, -1, 0, -1, "test");
    var gateway = mock(MapGateway.class);
    when(gateway.identity()).thenReturn("phone");
    SavedTracks.first = new long[] {1, 2};
    SavedTracks.second = new long[] {2, 3};
    SavedTracks.exported.clear();
    AtomicInteger calls = new AtomicInteger();
    try (var stub = mockStatic(MapGateway.class, CALLS_REAL_METHODS))
    {
      stub.when(() -> MapGateway.load(app)).thenReturn(gateway);
      when(gateway.open(anyString(), eq("POST"))).thenAnswer(invocation -> {
        String path = invocation.getArgument(0);
        assertTrue(path,
                   path.startsWith(share ? "/v1/library/shared-tracks?filename=" : "/v1/library/tracks?filename="));
        var c = mock(HttpsURLConnection.class);
        var out = new ByteArrayOutputStream();
        when(c.getOutputStream()).thenReturn(out);
        int i = calls.incrementAndGet();
        when(c.getResponseCode()).thenAnswer(a -> {
          assertTrue(out.toString(StandardCharsets.UTF_8).contains("<gpx>"));
          return i == 2 ? 413 : 200;
        });
        String json = "{\"ok\":true,\"already_present\":" + (i == 1) + (share ? ",\"shared\":true" : "") + "}";
        when(c.getInputStream()).thenReturn(new ByteArrayInputStream(json.getBytes(StandardCharsets.UTF_8)));
        return c;
      });
      var model = new MapChatModel(app, new SavedStateHandle());
      model.bind(scope);
      assertTrue(model.send(scope, share ? "把本地所有轨迹都分享" : "把所有轨迹上传到轨迹库"));
      assertEquals(0, calls.get());
      String receipt = model.receipt().getValue();
      assertFalse(receipt.contains(LocalTrackBatch.IDS));
      assertEquals(3, new JSONObject(receipt).getInt("count"));
      SavedTracks.second = new long[] {2, 3, 4}; // Added after the review.
      var resumed = new MapChatModel(app, new SavedStateHandle());
      resumed.bind(scope);
      resumed.applyBatch(receipt);
      resumed.applyBatch(receipt); // Duplicate tap.
      drain(resumed);
      assertEquals(List.of(1L, 2L, 3L), SavedTracks.exported);
      String retry = resumed.receipt().getValue();
      assertEquals(1, new JSONObject(retry).getInt("count"));
      var rows = resumed.transcript().getValue();
      assertTrue(rows.get(rows.size() - 1).text().contains("Track 2"));
      resumed.applyBatch(retry);
      drain(resumed);
      assertEquals(List.of(1L, 2L, 3L, 2L), SavedTracks.exported);
      assertEquals("", resumed.receipt().getValue());
    }
  }

  private static void drain(MapChatModel model) throws Exception
  {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12);
    while (model.busy() && System.nanoTime() < deadline)
    {
      Shadows.shadowOf(Looper.getMainLooper()).idle();
      Thread.sleep(10);
    }
    assertFalse(model.busy());
  }

  @Test
  public void missingEndpointPausesTheQueueAndKeepsUnsentTracksForRetry() throws Exception
  {
    SavedTracks.first = new long[] {1, 2, 3};
    SavedTracks.second = new long[0];
    var bm = BookmarkManager.INSTANCE;
    var plan = LocalTrackBatch.prepare(bm, MapGateway.from("https://example.org", "a".repeat(64)), "share");
    var calls = new ArrayList<Long>();
    var reply = new java.util.concurrent.atomic.AtomicReference<LocalTrackBatch.Result>();
    LocalTrackBatch.run(bm, plan, LocalTrackBatch.takeIds(plan),
                        ()
                            -> true,
                        i
                        -> {},
                        (id, name, cb)
                            -> {
                          calls.add(id);
                          cb.accept(MapAgentTools.error("own_track_or_sharing_endpoint_not_found"));
                        },
                        reply::set);
    Shadows.shadowOf(Looper.getMainLooper()).idle();
    assertEquals(List.of(1L), calls);
    assertEquals("[1,2,3]", reply.get().failed().toString());
    assertEquals(app.organicmaps.R.string.batch_endpoint_missing, reply.get().status());
  }

  @Test
  public void gatewayAliasPreparesWithoutSelectionAndReloadInvalidatesSnapshot() throws Exception
  {
    SavedTracks.first = new long[0];
    SavedTracks.second = new long[0];
    var bm = BookmarkManager.INSTANCE;
    var gw = MapGateway.from("https://example.org", "a".repeat(64));
    assertEquals("no_saved_tracks", LocalTrackBatch.prepare(bm, gw, "upload").getString("error"));
    SavedTracks.first = new long[30];
    for (int i = 0; i < 30; i++)
      SavedTracks.first[i] = i + 1;
    var scope = new MapToolContext("map_center", "", 34, 109, -1, 0, -1, "test");
    var result = new java.util.concurrent.atomic.AtomicReference<JSONObject>();
    MapAgentTools.call(RuntimeEnvironment.getApplication(), scope, "id", "search_tracks",
                       new JSONObject().put("query", "batch:upload"), null, gw, result::set);
    var proposal = result.get();
    assertEquals(30, proposal.getInt("count"));
    var ids = LocalTrackBatch.takeIds(proposal);
    ++SavedTracks.generation;
    LocalTrackBatch.run(
        bm, proposal, ids,
        ()
            -> true,
        i -> fail(), (id, n, cb) -> fail(), r -> assertEquals(app.organicmaps.R.string.batch_reload, r.status()));
    Shadows.shadowOf(Looper.getMainLooper()).idle();
  }
}
