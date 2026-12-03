package app.organicmaps.mapagent;

import android.content.Context;
import android.location.Location;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import app.organicmaps.MwmApplication;
import app.organicmaps.sdk.bookmarks.data.*;
import app.organicmaps.sdk.location.LocationUtils;
import app.organicmaps.sdk.util.concurrency.ThreadPool;
import app.organicmaps.weather.AgentForecast;
import java.io.IOException;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;
import org.json.*;

final class NearbyHikes
{
  static final String MAP = "nearby:selected", GPS = "nearby:gps";
  private static final int RADIUS_M = 30000;
  private static final double EARTH = 6378137.0;
  private NearbyHikes() {}

  static void find(Context context, MapToolContext scope, boolean gps, Consumer<JSONObject> done) throws JSONException
  {
    Context app = context.getApplicationContext();
    double lat = scope.lat(), lon = scope.lon();
    if (gps)
    {
      Location fix = LocationUtils.checkLocationPermission(app)
                       ? MwmApplication.from(app).getLocationHelper().getSavedLocation()
                       : null;
      long age = fix == null ? -1 : SystemClock.elapsedRealtimeNanos() - fix.getElapsedRealtimeNanos();
      if (age < 0 || age > TimeUnit.MINUTES.toNanos(15))
      {
        done.accept(MapAgentTools.error("recent_device_location_required"));
        return;
      }
      lat = fix.getLatitude();
      lon = fix.getLongitude();
    }
    BookmarkManager bm = BookmarkManager.INSTANCE;
    List<JSONObject> tracks = new ArrayList<>();
    boolean loading = bm.isAsyncBookmarksLoadingInProgress();
    if (!loading)
      for (long id : BookmarkManager.nativeNearbyTrackStarts(lat, lon, RADIUS_M))
      {
        Track track = bm.getTrack(id);
        double[] samples = track.getForecastPoints();
        if (samples.length < 12)
          continue;
        TrackStatistics stats = track.getTrackStatistics();
        JSONObject row = baseRoute(track.getName(), lat, lon, samples[0], samples[1], stats.getLength())
                             .put("source", "saved_on_phone")
                             .put("track_id", Long.toString(id));
        if (stats.hasElevationInfo())
        {
          row.put("ascent_m", stats.getAscent()).put("descent_m", stats.getDescent());
          if (Double.isFinite(samples[2]))
            row.put("start_elevation_m", samples[2]);
          if (Double.isFinite(samples[7]) && Double.isFinite(samples[6]))
            row.put("peak",
                    new JSONObject().put("lat", samples[4]).put("lon", samples[5]).put("elevation_m", samples[6]));
        }
        tracks.add(row);
      }
    final double originLat = lat, originLon = lon;
    ThreadPool.getStorage().execute(() -> {
      JSONObject result;
      try
      {
        String catalog = addOnline(originLat, originLon, tracks);
        AgentForecast.addWeekendWeather(app, tracks, Instant.now());
        result = new JSONObject()
                     .put("ok", true)
                     .put("origin", gps ? "device_location" : scope.source())
                     .put("radius_m", RADIUS_M)
                     .put("saved_status", loading ? "loading" : "ok")
                     .put("catalog_status", catalog)
                     .put("access_distance_basis",
                          "straight line to recorded start; access, driving times and closures unverified")
                     .put("tracks", new JSONArray(tracks));
      }
      catch (RuntimeException | JSONException e)
      {
        result = MapAgentTools.error("nearby_search_unavailable");
      }
      JSONObject response = result;
      new Handler(Looper.getMainLooper()).post(() -> done.accept(response));
    });
  }

  private static JSONObject baseRoute(String name, double lat, double lon, double startLat, double startLon,
                                      double length) throws JSONException
  {
    float[] distance = new float[1];
    Location.distanceBetween(lat, lon, startLat, startLon, distance);
    return new JSONObject()
        .put("name", name)
        .put("start_lat", startLat)
        .put("start_lon", startLon)
        .put("access_distance_m", Math.round(distance[0]))
        .put("length_m", length);
  }

  // Waymarked Trails takes Web Mercator meters. Split the search at the antimeridian.
  static List<String> boxes(double lat, double lon)
  {
    double angle = RADIUS_M / 6371000.0;
    double dy = Math.toDegrees(angle);
    double dx =
        Math.abs(lat) + dy >= 90 ? 180 : Math.toDegrees(Math.asin(Math.sin(angle) / Math.cos(Math.toRadians(lat))));
    double west = lon - dx, east = lon + dx;
    double south = northing(lat - dy), north = northing(lat + dy);
    if (dx == 180)
      return List.of(box(-180, south, 180, north));
    if (west < -180)
      return List.of(box(west + 360, south, 180, north), box(-180, south, east, north));
    if (east > 180)
      return List.of(box(west, south, 180, north), box(-180, south, east - 360, north));
    return List.of(box(west, south, east, north));
  }

  private static String box(double west, double south, double east, double north)
  {
    return String.format(Locale.ROOT, "%.2f,%.2f,%.2f,%.2f", EARTH * Math.toRadians(west), south,
                         EARTH * Math.toRadians(east), north);
  }

  private static double northing(double lat)
  {
    double radians = Math.toRadians(Math.max(-85.05112878, Math.min(85.05112878, lat)));
    return EARTH * Math.log(Math.tan(Math.PI / 4 + radians / 2));
  }

  static String addOnline(double lat, double lon, List<JSONObject> tracks)
  {
    Map<String, JSONObject> found = new LinkedHashMap<>();
    boolean failed = false;
    for (String bbox : boxes(lat, lon))
      try
      {
        JSONArray listed =
            OnlineTracks.read(OnlineTracks.BASE + "list/by_area?limit=48&bbox=" + bbox, 8000).getJSONArray("results");
        for (int i = 0; i < listed.length(); i++)
        {
          JSONObject r = listed.getJSONObject(i);
          String id = r.optString("id");
          if ("relation".equals(r.optString("type")) && id.matches("[1-9][0-9]{0,15}"))
            found.put(id, r);
        }
      }
      catch (IOException | JSONException e)
      {
        failed = true;
      }
    if (found.isEmpty())
      return failed ? "unavailable" : "ok";
    // Area results include long-distance networks crossing the viewport. Inspect local routes first, then check their
    // starts.
    List<JSONObject> shortlist = new ArrayList<>(found.values());
    shortlist.sort(Comparator.comparingInt(r -> switch (r.optString("group")) {
      case "LOC", "NDS" -> 0;
      case "REG" -> 1;
      default -> 2;}));
    List<Callable<JSONObject>> jobs = new ArrayList<>();
    for (JSONObject r : shortlist.subList(0, Math.min(8, shortlist.size())))
      jobs.add(() -> {
        String id = r.getString("id");
        return fromDetail(OnlineTracks.read(OnlineTracks.BASE + "details/relation/" + id, 8000), id, lat, lon);
      });
    ExecutorService pool = Executors.newFixedThreadPool(3);
    List<JSONObject> nearby = new ArrayList<>();
    try
    {
      for (Future<JSONObject> request : pool.invokeAll(jobs, 28, TimeUnit.SECONDS))
        try
        {
          JSONObject row = request.get();
          if (row != null)
            nearby.add(row);
        }
        catch (ExecutionException | CancellationException e)
        {
          failed = true;
        }
    }
    catch (InterruptedException e)
    {
      Thread.currentThread().interrupt();
      failed = true;
    }
    finally
    {
      pool.shutdownNow();
    }
    nearby.sort(Comparator.comparingDouble(r -> r.optDouble("access_distance_m")));
    tracks.addAll(nearby.subList(0, Math.min(4, nearby.size())));
    return failed ? "partial" : "ok";
  }

  static JSONObject fromDetail(JSONObject data, String id, double lat, double lon) throws JSONException
  {
    if (!"relation".equals(data.optString("type")) || !id.equals(data.optString("id")))
      return null;
    JSONObject route = data.getJSONObject("route");
    JSONArray point = firstPoint(route, 0);
    double length = route.optDouble("length");
    if (point == null || !Double.isFinite(length) || length <= 0)
      return null;
    double startLat = Math.toDegrees(Math.atan(Math.sinh(point.getDouble(1) / EARTH)));
    double startLon = Math.toDegrees(point.getDouble(0) / EARTH);
    if (!Double.isFinite(startLat) || !Double.isFinite(startLon) || Math.abs(startLon) > 180)
      return null;
    JSONObject row =
        baseRoute(data.optString("name", data.optString("ref", "OSM " + id)), lat, lon, startLat, startLon, length);
    if (row.getDouble("access_distance_m") > RADIUS_M)
      return null;
    return row.put("relation_id", id)
        .put("source", OnlineTracks.CREDIT)
        .put("source_url", "https://hiking.waymarkedtrails.org/#route?id=" + id);
  }

  private static JSONArray firstPoint(JSONObject node, int depth)
  {
    if (depth > 40)
      return null;
    JSONObject geom = node.optJSONObject("geometry");
    if (geom != null && "LineString".equals(geom.optString("type")))
    {
      JSONArray line = geom.optJSONArray("coordinates");
      if (line != null && line.length() >= 2)
        return line.optJSONArray(0);
    }
    for (String key : new String[] {"main", "forward", "ways"})
    {
      JSONArray children = node.optJSONArray(key);
      if (children == null)
        continue;
      for (int i = 0; i < children.length(); i++)
      {
        JSONObject n = children.optJSONObject(i);
        JSONArray p = n == null ? null : firstPoint(n, depth + 1);
        if (p != null)
          return p;
      }
    }
    return null;
  }
}
