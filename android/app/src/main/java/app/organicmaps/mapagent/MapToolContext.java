package app.organicmaps.mapagent;

import android.os.Bundle;
import androidx.annotation.Nullable;
import app.organicmaps.sdk.Framework;
import app.organicmaps.sdk.bookmarks.data.BookmarkManager;
import app.organicmaps.sdk.bookmarks.data.MapObject;
import app.organicmaps.sdk.bookmarks.data.Track;
import java.util.UUID;
import org.json.*;

/** A selection captured when the user opens the sheet. Panning the map cannot retarget a later call. */
public record MapToolContext(String source, String title, double lat, double lon, long trackId, double length,
                             double selectedMeters, String process)
{
  private static final String PROCESS = UUID.randomUUID().toString();

  public static MapToolContext capture(@Nullable MapObject object)
  {
    if (object == null)
    {
      double[] center = Framework.nativeGetScreenRectCenter();
      return new MapToolContext("map_center", Framework.nativeGetAddress(center[0], center[1]), center[0], center[1],
                                -1, 0, -1, PROCESS);
    }
    if (object instanceof Track t)
    {
      double[] anchor = BookmarkManager.nativeGetTrackAnchor(t.getTrackId());
      boolean selected = anchor != null && anchor[1] >= 0;
      // A relation uses a single temporary native ID shared by successive selections.
      return new MapToolContext("track", t.getTitle(), selected ? anchor[2] : t.getLat(),
                                selected ? anchor[3] : t.getLon(),
                                t.isRelationTrack() || anchor == null ? -1 : t.getTrackId(),
                                anchor == null ? 0 : anchor[0], selected ? anchor[1] : -1, PROCESS);
    }
    String name = object.getTitle();
    if (name == null || name.trim().isEmpty())
      name = object.getAddress();
    return new MapToolContext("selected_point", name, object.getLat(), object.getLon(), -1, 0, -1, PROCESS);
  }

  boolean staleTrack()
  {
    return trackId != -1 && !PROCESS.equals(process);
  }

  JSONObject describe() throws JSONException
  {
    JSONObject result =
        new JSONObject().put("source", source).put("title", title).put("latitude", lat).put("longitude", lon);
    if (source.equals("track"))
    {
      result.put("length_m", length);
      if (trackId != -1 && !staleTrack())
        result.put("track_id", Long.toString(trackId));
      if (selectedMeters >= 0)
        result.put("selected_distance_m", selectedMeters);
    }
    return result;
  }

  JSONObject snapshot() throws JSONException
  {
    return new JSONObject()
        .put("source", source)
        .put("title", title)
        .put("lat", lat)
        .put("lon", lon)
        .put("track", trackId)
        .put("length", length)
        .put("distance", selectedMeters)
        .put("process", process);
  }

  static MapToolContext restore(JSONObject o) throws JSONException
  {
    return new MapToolContext(o.getString("source"), o.optString("title"), o.getDouble("lat"), o.getDouble("lon"),
                              o.getLong("track"), o.getDouble("length"), o.getDouble("distance"),
                              o.getString("process"));
  }

  public Bundle bundle()
  {
    Bundle b = new Bundle();
    b.putString("source", source);
    b.putString("title", title);
    b.putDouble("lat", lat);
    b.putDouble("lon", lon);
    b.putLong("track", trackId);
    b.putDouble("length", length);
    b.putDouble("distance", selectedMeters);
    b.putString("process", process);
    return b;
  }

  static MapToolContext restore(Bundle b)
  {
    return new MapToolContext(b.getString("source"), b.getString("title"), b.getDouble("lat"), b.getDouble("lon"),
                              b.getLong("track"), b.getDouble("length"), b.getDouble("distance"),
                              b.getString("process"));
  }
}
