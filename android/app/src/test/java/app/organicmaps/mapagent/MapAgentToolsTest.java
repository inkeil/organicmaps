package app.organicmaps.mapagent;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

import android.app.Application;
import android.content.Context;
import android.net.Uri;
import android.view.View;
import android.widget.EditText;
import android.widget.TextView;
import androidx.fragment.app.FragmentActivity;
import androidx.lifecycle.ViewModelProvider;
import app.organicmaps.R;
import app.organicmaps.sdk.bookmarks.data.MapObject;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.json.*;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, application = Application.class)
public class MapAgentToolsTest
{
  private final Context context = RuntimeEnvironment.getApplication();
  private final MapToolContext point = MapToolContext.capture(mock(MapObject.class));
  private final MapToolContext track = new MapToolContext("track", "Ridge", 40, 116, 17, 6200, 170, point.process());
  private final String callId = UUID.randomUUID().toString();

  private JSONObject call(MapToolContext scope, String name, JSONObject args, MapAgentTools.Attachment file)
  {
    AtomicReference<JSONObject> result = new AtomicReference<>();
    MapAgentTools.call(context, scope, callId, name, args, file, result::set);
    return result.get();
  }

  @Test
  public void localCacheCommandWorksOfflineAndDoesNotInterceptQuestionsOrNegations() throws Exception
  {
    assertTrue(MapChatFragment.isPackCommand("把这条线相关的离线资料都缓存好"));
    assertTrue(MapChatFragment.isPackCommand("帮我准备这条轨迹的离线资料。"));
    assertTrue(MapChatFragment.isPackCommand("Prepare offline data"));
    assertFalse(MapChatFragment.isPackCommand("不用缓存这条线的离线资料"));
    assertFalse(MapChatFragment.isPackCommand("如何缓存离线资料？"));
    assertEquals("reselect_saved_track",
                 call(point, "get_track_offline_status", new JSONObject(), null).getString("error"));
    assertEquals(
        "reselect_saved_track",
        call(point, "search_tracks", new JSONObject().put("query", "offline:selected"), null).getString("error"));
  }

  @Test
  public void capturedContextAndAttachmentMatchAdvertisedTools() throws Exception
  {
    var file = new MapAgentTools.Attachment("session-file", Uri.parse("content://test/ridge.gpx"));
    var restored = MapToolContext.restore(track.bundle());
    JSONObject selected = call(restored, "get_map_context", new JSONObject(), file).getJSONObject("context");
    assertEquals("17", selected.getString("track_id"));
    assertEquals("Ridge", selected.getString("title"));
    assertEquals(170, selected.getInt("selected_distance_m"));
    assertEquals(6200, selected.getInt("length_m"));
    assertEquals(file.id(), selected.getString("attachment_id"));
    Set<String> tools = new HashSet<>();
    JSONArray definitions = MapAgentTools.definitions(context);
    for (int i = 0; i < definitions.length(); ++i)
      tools.add(definitions.getJSONObject(i).getJSONObject("function").getString("name"));
    assertEquals(
        Set.of("get_map_context", "add_waypoint", "import_track", "search_tracks", "get_weather_forecast",
               "search_online_tracks", "import_online_track", "get_track_offline_status", "search_library_tracks",
               "save_library_attachment", "import_library_track", "prepare_track_sharing", "prepare_local_track_batch"),
        tools);
  }

  @Test
  public void waypointUsesLockedTrackAndKeepsFullId() throws Exception
  {
    JSONObject args = new JSONObject().put("kind", "water").put("distance_m", 5000).put("note", "Spring");
    var signatures = new HashSet<String>();
    MapAgentTools.Writer writer = (id, signature, trackId, along, meters, lat, lon, water, name, note) ->
    {
      assertEquals(callId, id);
      assertEquals(17, trackId);
      assertTrue(along && water);
      assertEquals(5000, meters, 0);
      assertEquals("Spring", note);
      signatures.add(signature);
      return 9007199254740993L;
    };
    for (int i = 0; i < 2; ++i)
    {
      JSONObject receipt = MapAgentTools.add(context, track, callId, args, writer);
      assertEquals("9007199254740993", receipt.getString("id"));
      assertEquals(callId, receipt.getString("reference"));
    }
    assertEquals(1, signatures.size());
  }

  @Test
  public void invalidRequestsDoNotWrite() throws Exception
  {
    MapAgentTools.Writer writer = (a, b, c, d, e, f, g, h, i, j) ->
    {
      throw new AssertionError();
    };
    JSONObject args = new JSONObject().put("kind", "hazard").put("distance_m", 7000);
    assertEquals("outside_track", MapAgentTools.add(context, track, callId, args, writer).getString("error"));
    assertEquals("track_required", MapAgentTools.add(context, point, callId, args, writer).getString("error"));
    var stale = new MapToolContext("track", "Ridge", 40, 116, 17, 6200, 170, "old-process");
    assertEquals("track_unavailable", MapAgentTools.add(context, stale, callId, args, writer).getString("error"));
    args.put("distance_m", "5000");
    assertEquals("invalid_arguments", MapAgentTools.add(context, track, callId, args, writer).getString("error"));
    args = new JSONObject().put("attachment_id", "other-file");
    assertEquals("attachment_required", call(point, "import_track", args, null).getString("error"));
    assertEquals("attachment_required", call(point, "import_track", args,
                                             new MapAgentTools.Attachment("selected", Uri.parse("content://test/file")))
                                            .getString("error"));
    assertEquals("attachment_required", call(point, "import_track", args,
                                             new MapAgentTools.Attachment("other-file", Uri.parse("file:///tmp/file")))
                                            .getString("error"));
  }

  @Test
  public void sheetChecksTrackDistanceAndShowsChosenAttachment()
  {
    var activity = Robolectric.buildActivity(FragmentActivity.class);
    activity.get().setTheme(R.style.MwmTheme);
    var host = activity.setup().get();
    var sheet = new MapAssistantSheet();
    sheet.setArguments(track.bundle());
    sheet.showNow(host.getSupportFragmentManager(), "assistant");
    View view = sheet.requireView();
    assertTrue(((TextView) view.findViewById(R.id.agent_context)).getText().toString().contains("Ridge"));
    ((EditText) view.findViewById(R.id.agent_distance)).setText("7");
    view.findViewById(R.id.agent_add).performClick();
    assertEquals(host.getString(R.string.agent_outside), ((TextView) view.findViewById(R.id.agent_status)).getText());
    assertEquals(View.GONE, view.findViewById(R.id.agent_import_attached).getVisibility());
    new ViewModelProvider(sheet).get(MapToolViewModel.class).attach(host, Uri.parse("content://test/ridge.gpx"));
    assertEquals(View.VISIBLE, view.findViewById(R.id.agent_import_attached).getVisibility());
    sheet.dismissNow();
    activity.pause().stop().destroy();
  }
}
