package app.organicmaps.mapagent;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import app.organicmaps.sdk.bookmarks.data.*;
import app.organicmaps.weather.AgentForecast;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.function.Consumer;
import org.json.*;

final class TrackQueries
{
  private TrackQueries() {}

  static void weather(Context app, MapToolContext scope, JSONObject args, Consumer<JSONObject> done)
      throws JSONException
  {
    if (!validStrings(args, Set.of("point", "date", "track_id")))
    {
      done.accept(MapAgentTools.error("invalid_arguments"));
      return;
    }
    String location = args.optString("point", args.has("track_id") ? "start" : "selected");
    String date = args.optString("date", "");
    try
    {
      if (!date.isEmpty())
        LocalDate.parse(date);
    }
    catch (DateTimeParseException e)
    {
      done.accept(MapAgentTools.error("invalid_date"));
      return;
    }
    if (location.equals("selected") && !args.has("track_id"))
    {
      AgentForecast.read(app, scope.lat(), scope.lon(), scope.altitude(), date, done);
      return;
    }
    int index = switch (location)
    {
      case "start" -> 0;
      case "peak" -> 4;
      case "end" -> 8;
      default -> -1;
    };
    if (index < 0)
    {
      done.accept(MapAgentTools.error("invalid_arguments"));
      return;
    }
    long id = scope.trackId();
    if (args.has("track_id"))
    {
      try
      {
        id = Long.parseLong(args.getString("track_id"));
      }
      catch (NumberFormatException e)
      {
        done.accept(MapAgentTools.error("invalid_arguments"));
        return;
      }
    }
    else if (scope.staleTrack())
      id = -1;
    BookmarkManager bm = BookmarkManager.INSTANCE;
    if (id < 0 || bm.isAsyncBookmarksLoadingInProgress() || !bm.hasTrack(id))
    {
      done.accept(MapAgentTools.error("track_unavailable"));
      return;
    }
    double[] samples = bm.getTrack(id).getForecastPoints();
    if (samples.length <= index + 3 || !Double.isFinite(samples[index + 3]))
    {
      done.accept(MapAgentTools.error("track_point_unavailable"));
      return;
    }
    AgentForecast.read(app, samples[index], samples[index + 1], samples[index + 2], date, done);
  }

  private static boolean validStrings(JSONObject args, Set<String> keys)
  {
    for (Iterator<String> it = args.keys(); it.hasNext();)
    {
      String key = it.next();
      if (!keys.contains(key) || !(args.opt(key) instanceof String))
        return false;
    }
    return true;
  }

  static void search(JSONObject args, Consumer<JSONObject> done)
  {
    String query = args.optString("query", "");
    double offset = args.optDouble("offset", 0);
    if (query.length() > 120 || (args.has("query") && !(args.opt("query") instanceof String))
        || (args.has("offset") && !(args.opt("offset") instanceof Number)) || !Double.isFinite(offset) || offset < 0
        || offset != Math.floor(offset) || offset > Integer.MAX_VALUE
        || args.length() != (args.has("query") ? 1 : 0) + (args.has("offset") ? 1 : 0))
    {
      done.accept(MapAgentTools.error("invalid_arguments"));
      return;
    }
    BookmarkManager bm = BookmarkManager.INSTANCE;
    if (bm.isAsyncBookmarksLoadingInProgress())
    {
      done.accept(MapAgentTools.error("bookmarks_loading"));
      return;
    }
    List<BookmarkCategory> groups = new ArrayList<>(bm.getCategories());
    String needle = query.trim().toLowerCase(Locale.ROOT);
    int generation = bm.getLoadingGeneration();
    Handler handler = new Handler(Looper.getMainLooper());
    // Yield between batches so large collections don't block gestures or drawing.
    handler.post(new Runnable() {
      final JSONArray tracks = new JSONArray();
      int groupIndex = 0, index = 0, matches = 0;
      long[] ids = new long[0];
      String groupName = "";
      public void run()
      {
        try
        {
          if (bm.isAsyncBookmarksLoadingInProgress() || bm.getLoadingGeneration() != generation)
          {
            done.accept(MapAgentTools.error("bookmarks_loading"));
            return;
          }
          for (int budget = 0; budget < 32; budget++)
          {
            if (index == ids.length)
            {
              if (groupIndex == groups.size())
              {
                done.accept(new JSONObject().put("ok", true).put("tracks", tracks));
                return;
              }
              BookmarkCategory group = groups.get(groupIndex++);
              if (bm.getCategories().stream().noneMatch(g -> g.getId() == group.getId()))
                continue;
              ids = group.getTrackIds();
              index = 0;
              groupName = group.getName();
              continue;
            }
            long id = ids[index++];
            if (!bm.hasTrack(id))
              continue;
            Track track = bm.getTrack(id);
            if (!track.getName().toLowerCase(Locale.ROOT).contains(needle)
                && !groupName.toLowerCase(Locale.ROOT).contains(needle))
              continue;
            if (matches++ < (int) offset)
              continue;
            if (tracks.length() == 12)
            {
              done.accept(new JSONObject().put("ok", true).put("tracks", tracks).put("next_offset", (int) offset + 12));
              return;
            }
            TrackStatistics stats = track.getTrackStatistics();
            JSONObject entry = new JSONObject()
                                   .put("track_id", Long.toString(id))
                                   .put("name", track.getName())
                                   .put("collection", groupName)
                                   .put("length_m", stats.getLength());
            if (stats.hasElevationInfo())
              entry.put("ascent_m", stats.getAscent())
                  .put("descent_m", stats.getDescent())
                  .put("highest_m", stats.getMaxElevation());
            tracks.put(entry);
          }
          handler.post(this);
        }
        catch (JSONException e)
        {
          done.accept(MapAgentTools.error("track_unavailable"));
        }
      }
    });
  }
}
