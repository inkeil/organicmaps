package app.organicmaps.mapagent;

import android.os.Bundle;
import androidx.annotation.Nullable;
import app.organicmaps.sdk.Framework;
import app.organicmaps.sdk.bookmarks.data.BookmarkManager;
import app.organicmaps.sdk.bookmarks.data.MapObject;
import app.organicmaps.sdk.bookmarks.data.Track;
import app.organicmaps.sdk.util.concurrency.ThreadPool;
import app.organicmaps.sdk.util.concurrency.UiThread;
import java.util.UUID;
import java.util.function.Consumer;
import org.json.*;

/** A selection captured when the user opens the sheet. Panning the map cannot retarget a later call. */
public record MapToolContext(String source, String title, double lat, double lon, long trackId, double length,
                             double selectedMeters, String process, @Nullable String climbs,
                             @Nullable String forecastDate, double altitude)
{
  private static final String PROCESS = UUID.randomUUID().toString();

  public MapToolContext(String source, String title, double lat, double lon, long trackId, double length,
                        double selectedMeters, String process)
  {
    this(source, title, lat, lon, trackId, length, selectedMeters, process, null);
  }

  MapToolContext(String source, String title, double lat, double lon, long trackId, double length,
                 double selectedMeters, String process, @Nullable String climbs)
  {
    this(source, title, lat, lon, trackId, length, selectedMeters, process, climbs, null, Double.NaN);
  }

  public static MapToolContext weather(String title, double lat, double lon, double altitude, java.time.LocalDate day)
  {
    return new MapToolContext("forecast_point", title, lat, lon, -1, 0, -1, PROCESS, null, day.toString(), altitude);
  }

  static MapToolContext capture(@Nullable MapObject object)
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

  public static void capture(@Nullable MapObject object, Consumer<MapToolContext> done)
  {
    MapToolContext scope = capture(object);
    if (!(object instanceof Track track))
    {
      done.accept(scope);
      return;
    }
    // Take a Java-owned profile before releasing the native map selection. Only the compact summary enters the Intent.
    var profile = track.getElevationInfo();
    ThreadPool.getWorker().execute(() -> {
      String summary;
      try
      {
        summary = TrackClimbs.describe(profile, scope.length).toString();
      }
      catch (JSONException e)
      {
        // Keep the original selection usable if the profile contains a non-finite measurement.
        summary = null;
      }
      MapToolContext enriched = new MapToolContext(scope.source, scope.title, scope.lat, scope.lon, scope.trackId,
                                                   scope.length, scope.selectedMeters, scope.process, summary);
      UiThread.run(() -> done.accept(enriched));
    });
  }

  boolean staleTrack()
  {
    return trackId != -1 && !PROCESS.equals(process);
  }

  JSONObject describe() throws JSONException
  {
    JSONObject result =
        new JSONObject().put("source", source).put("title", title).put("latitude", lat).put("longitude", lon);
    if (forecastDate != null)
      result.put("forecast_local_date", forecastDate);
    if (Double.isFinite(altitude))
      result.put("elevation_m", altitude);
    if (source.equals("track"))
    {
      result.put("length_m", length);
      if (trackId != -1 && !staleTrack())
        result.put("track_id", Long.toString(trackId));
      if (selectedMeters >= 0)
        result.put("selected_distance_m", selectedMeters);
      JSONObject analysis = climbs == null ? new JSONObject().put("status", "reselect_track") : new JSONObject(climbs);
      result.put("hiking_plan", analysis.remove("hiking_plan"));
      result.put("climb_analysis", analysis);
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
        .put("climbs", climbs)
        .put("forecast_date", forecastDate)
        .put("altitude", Double.isFinite(altitude) ? Double.valueOf(altitude) : null)
        .put("process", process);
  }

  static MapToolContext restore(JSONObject o) throws JSONException
  {
    return new MapToolContext(o.getString("source"), o.optString("title"), o.getDouble("lat"), o.getDouble("lon"),
                              o.getLong("track"), o.getDouble("length"), o.getDouble("distance"),
                              o.getString("process"), o.optString("climbs", null), o.optString("forecast_date", null),
                              o.optDouble("altitude", Double.NaN));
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
    b.putString("climbs", climbs);
    b.putString("forecast_date", forecastDate);
    b.putDouble("altitude", altitude);
    return b;
  }

  static MapToolContext restore(Bundle b)
  {
    return new MapToolContext(b.getString("source"), b.getString("title"), b.getDouble("lat"), b.getDouble("lon"),
                              b.getLong("track"), b.getDouble("length"), b.getDouble("distance"),
                              b.getString("process"), b.getString("climbs"), b.getString("forecast_date"),
                              b.getDouble("altitude", Double.NaN));
  }
}
