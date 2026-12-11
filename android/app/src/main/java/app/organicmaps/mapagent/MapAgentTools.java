package app.organicmaps.mapagent;

import android.content.Context;
import android.net.Uri;
import androidx.annotation.MainThread;
import androidx.annotation.Nullable;
import app.organicmaps.R;
import app.organicmaps.sdk.bookmarks.data.BookmarkManager;
import app.organicmaps.sdk.bookmarks.data.GpxAttachmentImporter;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.function.Consumer;
import org.json.*;

/** Device-side tool dispatch. The host supplies a stable call ID and an attachment chosen in this session. */
public final class MapAgentTools
{
  private MapAgentTools() {}

  private static final Set<String> WAYPOINT_FIELDS = Set.of("kind", "note", "distance_m");
  public static JSONArray definitions(Context context) throws IOException, JSONException
  {
    try (BufferedReader reader = new BufferedReader(new InputStreamReader(
             context.getResources().openRawResource(R.raw.map_agent_tools), StandardCharsets.UTF_8)))
    {
      StringBuilder json = new StringBuilder();
      for (String line; (line = reader.readLine()) != null;)
        json.append(line);
      return new JSONArray(json.toString());
    }
  }
  public record Attachment(String id, Uri document)
  {
  }
  interface Writer
  {
    long add(String id, String signature, long track, boolean along, double meters, double lat, double lon,
             boolean water, String name, String note);
  }
  static JSONObject error(String code)
  {
    try
    {
      return new JSONObject().put("ok", false).put("error", code);
    }
    catch (JSONException e)
    {
      throw new AssertionError(e);
    }
  }
  static JSONObject receipt(String type, long id, String ref)
  {
    try
    {
      return new JSONObject().put("ok", true).put("type", type).put("id", Long.toString(id)).put("reference", ref);
    }
    catch (JSONException e)
    {
      throw new AssertionError(e);
    }
  }

  @MainThread
  public static void call(Context context, MapToolContext scope, String callId, String name, JSONObject args,
                          @Nullable Attachment attachment, Consumer<JSONObject> done)
  {
    call(context, scope, callId, name, args, attachment, null, done);
  }

  @MainThread
  static void call(Context context, MapToolContext scope, String callId, String name, JSONObject args,
                   @Nullable Attachment attachment, @Nullable MapGateway sessionGateway, Consumer<JSONObject> done)
  {
    try
    {
      switch (name)
      {
      case "prepare_local_track_batch":
        done.accept(args.length() == 1
                        ? LocalTrackBatch.prepare(BookmarkManager.INSTANCE,
                                                  sessionGateway != null ? sessionGateway : MapGateway.load(context),
                                                  args.optString("mode"))
                        : error("invalid_library_arguments"));
        return;
      case "prepare_track_sharing":
        TrackSharing.prepare(context, sessionGateway != null ? sessionGateway : MapGateway.load(context), scope, args,
                             attachment, done);
        return;
      case "import_library_track", "save_library_attachment":
        RemoteTrackLibrary.call(context, sessionGateway != null ? sessionGateway : MapGateway.load(context), name, args, attachment, done);
        return;
      case "get_map_context":
        if (args.length() != 0)
        {
          done.accept(error("invalid_arguments"));
          return;
        }
        JSONObject snapshot = scope.describe();
        if (attachment != null)
          snapshot.put("attachment_id", attachment.id());
        done.accept(new JSONObject().put("ok", true).put("context", snapshot));
        return;
      case "search_online_tracks":
        String query = args.optString("query");
        if (query.startsWith("notice:"))
        {
          // Updated gateways handle notice searches before dispatching phone tools.
          done.accept(error("trail_search_requires_gateway_update"));
          return;
        }
        if (NearbyHikes.MAP.equals(query) || NearbyHikes.GPS.equals(query))
        {
          if (args.length() != 1)
            done.accept(error("invalid_arguments"));
          else
            NearbyHikes.find(context, scope, NearbyHikes.GPS.equals(query), done);
          return;
        }
        OnlineTracks.call(context, name, args, done);
        return;
      case "import_online_track": OnlineTracks.call(context, name, args, done); return;
      case "get_track_offline_status":
        if (args.length() != 0)
          done.accept(error("invalid_arguments"));
        else
          inspectOffline(context, scope, done);
        return;
      case "search_tracks":
        if (args.length() == 1 && ("batch:upload".equals(args.opt("query")) || "batch:share".equals(args.opt("query"))))
          done.accept(LocalTrackBatch.prepare(BookmarkManager.INSTANCE,
                                              sessionGateway != null ? sessionGateway : MapGateway.load(context),
                                              args.getString("query").substring(6)));
        else if (args.length() == 1 && "offline:selected".equals(args.opt("query")))
          inspectOffline(context, scope, done);
        else
          TrackQueries.search(args, done);
        return;
      case "get_weather_forecast": TrackQueries.weather(context, scope, args, done); return;
      case "add_waypoint":
        done.accept(add(context, scope, callId, args, BookmarkManager::nativeAddWaypointOnce));
        return;
      case "import_track":
        if (args.length() != 1 || attachment == null || !attachment.id().equals(args.opt("attachment_id"))
            || !"content".equals(attachment.document().getScheme()))
        {
          done.accept(error("attachment_required"));
          return;
        }
        GpxAttachmentImporter.importDocument(
            context, attachment.document(),
            result
            -> done.accept(result.groupId() < 0 ? error("gpx_import_failed")
                                                : receipt("track_group", result.groupId(), result.digest())));
        return;
      default: done.accept(error("unknown_tool"));
      }
    }
    catch (JSONException e)
    {
      done.accept(error("invalid_arguments"));
    }
  }

  static app.organicmaps.sdk.bookmarks.data.Track selectedTrack(MapToolContext scope)
  {
    if (scope.trackId() < 0 || scope.staleTrack())
      return null;
    var bm = BookmarkManager.INSTANCE;
    if (bm.isAsyncBookmarksLoadingInProgress() || !bm.hasTrack(scope.trackId()))
      return null;
    return bm.getTrack(scope.trackId());
  }

  private static void inspectOffline(Context context, MapToolContext scope, Consumer<JSONObject> done)
  {
    var track = selectedTrack(scope);
    if (track == null)
      done.accept(error("reselect_saved_track"));
    else
      app.organicmaps.weather.OfflineTrackDialog.inspect(context.getApplicationContext(), track, done);
  }

  static JSONObject add(Context context, MapToolContext scope, String callId, JSONObject args, Writer writer)
      throws JSONException
  {
    try
    {
      if (!UUID.fromString(callId).toString().equals(callId))
        return error("invalid_call_id");
    }
    catch (IllegalArgumentException | NullPointerException e)
    {
      return error("invalid_call_id");
    }
    for (Iterator<String> it = args.keys(); it.hasNext();)
      if (!WAYPOINT_FIELDS.contains(it.next()))
        return error("invalid_arguments");
    boolean water = "water".equals(args.opt("kind"));
    if (!water && !"hazard".equals(args.opt("kind")))
      return error("invalid_arguments");
    Object noteValue = args.opt("note");
    if (args.has("note") && !(noteValue instanceof String))
      return error("invalid_arguments");
    String note = noteValue == null ? "" : (String) noteValue;
    if (note.length() > 2000)
      return error("invalid_arguments");
    boolean along = args.has("distance_m");
    double meters = 0;
    if (scope.staleTrack())
      return error("track_unavailable");
    if (along)
    {
      if (scope.trackId() == -1)
        return error("track_required");
      if (!(args.opt("distance_m") instanceof Number number))
        return error("invalid_arguments");
      meters = number.doubleValue();
      if (!Double.isFinite(meters) || meters < 0 || meters > scope.length())
        return error("outside_track");
    }
    String input = new JSONArray()
                       .put(Long.toString(scope.trackId()))
                       .put(scope.lat())
                       .put(scope.lon())
                       .put(along)
                       .put(meters)
                       .put(water)
                       .put(note)
                       .toString();
    String signature = UUID.nameUUIDFromBytes(input.getBytes(StandardCharsets.UTF_8)).toString();
    long result = writer.add(callId, signature, scope.trackId(), along, meters, scope.lat(), scope.lon(), water,
                             context.getString(water ? R.string.agent_water : R.string.agent_hazard), note);
    if (result >= 0)
      return receipt("waypoint", result, callId);
    return error(switch ((int)result) {
      case -2 -> "track_unavailable";
      case -3 -> "outside_track";
      case -4 -> "conflicting_request";
      case -5 -> "bookmarks_loading";
      default -> "invalid_arguments";
    });
  }
}
