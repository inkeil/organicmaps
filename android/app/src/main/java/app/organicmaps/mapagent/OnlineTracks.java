package app.organicmaps.mapagent;

import android.content.Context;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.Xml;
import androidx.core.content.FileProvider;
import app.organicmaps.BuildConfig;
import app.organicmaps.sdk.bookmarks.data.GpxAttachmentImporter;
import app.organicmaps.sdk.util.concurrency.ThreadPool;
import java.io.*;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.function.Consumer;
import javax.net.ssl.HttpsURLConnection;
import org.json.*;
import org.xmlpull.v1.XmlSerializer;

final class OnlineTracks
{
  static final String BASE = "https://hiking.waymarkedtrails.org/api/v1/";
  static final String CREDIT = "Waymarked Trails · © OpenStreetMap contributors (ODbL)";
  private static final int MAX_BYTES = 8 * 1024 * 1024;
  private OnlineTracks() {}

  static void call(Context ctx, String tool, JSONObject args, Consumer<JSONObject> done)
  {
    Context app = ctx.getApplicationContext();
    Handler main = new Handler(Looper.getMainLooper());
    ThreadPool.getStorage().execute(() -> {
      File file = null;
      try
      {
        if (tool.equals("search_online_tracks"))
        {
          if (args.length() != 1 || !(args.opt("query") instanceof String query) || query.trim().isEmpty()
              || query.length() > 120)
            throw new IllegalArgumentException();
          JSONArray raw = read(BASE + "list/search?limit=8&query=" + Uri.encode(query.trim())).getJSONArray("results");
          JSONArray tracks = new JSONArray();
          for (int i = 0; i < raw.length(); ++i)
          {
            JSONObject r = raw.getJSONObject(i);
            if (!"relation".equals(r.optString("type")))
              continue;
            String id = r.getString("id");
            JSONObject t = new JSONObject()
                               .put("relation_id", id)
                               .put("name", r.optString("name", r.optString("ref", id)))
                               .put("source_url", "https://hiking.waymarkedtrails.org/#route?id=" + id);
            if (r.has("itinerary"))
              t.put("itinerary", r.get("itinerary"));
            tracks.put(t);
          }
          JSONObject result = new JSONObject().put("ok", true).put("source", CREDIT).put("tracks", tracks);
          main.post(() -> done.accept(result));
          return;
        }
        if (args.length() != 1 || !(args.opt("relation_id") instanceof String id) || !id.matches("[1-9][0-9]{0,15}"))
          throw new IllegalArgumentException();
        JSONObject data = read(BASE + "details/relation/" + id);
        if (!"relation".equals(data.optString("type")) || !id.equals(data.getString("id")))
          throw new IOException();
        file = File.createTempFile("osm-" + id + "-", ".gpx", app.getCacheDir());
        try (FileOutputStream out = new FileOutputStream(file))
        {
          writeGpx(data, out);
        }
        File imported = file;
        Uri uri = FileProvider.getUriForFile(app, BuildConfig.FILE_PROVIDER_AUTHORITY, file);
        main.post(() -> GpxAttachmentImporter.importDocument(app, uri, r -> {
          imported.delete();
          done.accept(r.groupId() < 0 ? MapAgentTools.error("gpx_import_failed")
                                      : MapAgentTools.receipt("track_group", r.groupId(), r.digest()));
        }));
      }
      catch (IOException | JSONException | RuntimeException e)
      {
        if (file != null)
          file.delete();
        main.post(()
                      -> done.accept(MapAgentTools.error(
                          e instanceof IllegalArgumentException ? "invalid_arguments" : "online_track_unavailable")));
      }
    });
  }

  static JSONObject read(String url) throws IOException, JSONException
  {
    return read(url, 20000);
  }

  static JSONObject read(String url, int timeoutMs) throws IOException, JSONException
  {
    HttpsURLConnection c = (HttpsURLConnection) new URL(url).openConnection();
    try
    {
      c.setInstanceFollowRedirects(false);
      c.setConnectTimeout(Math.min(12000, timeoutMs));
      c.setReadTimeout(timeoutMs);
      c.setRequestProperty("User-Agent", "OrganicMaps-HikingAssistant/1");
      if (c.getResponseCode() != 200)
        throw new IOException("catalog_unavailable");
      try (InputStream in = c.getInputStream(); ByteArrayOutputStream out = new ByteArrayOutputStream())
      {
        byte[] chunk = new byte[8192];
        int n;
        while ((n = in.read(chunk)) != -1)
        {
          if (out.size() + n > MAX_BYTES)
            throw new IOException("route_too_large");
          out.write(chunk, 0, n);
        }
        return new JSONObject(out.toString("UTF-8"));
      }
    }
    finally
    {
      c.disconnect();
    }
  }

  static void writeGpx(JSONObject data, OutputStream out) throws IOException, JSONException
  {
    XmlSerializer xml = Xml.newSerializer();
    xml.setOutput(out, StandardCharsets.UTF_8.name());
    xml.startDocument("UTF-8", true);
    xml.startTag(null, "gpx").attribute(null, "version", "1.1").attribute(null, "creator", "Organic Maps");
    xml.startTag(null, "trk");
    xml.startTag(null, "name").text(data.optString("name", "OSM " + data.getString("id"))).endTag(null, "name");
    xml.startTag(null, "desc")
        .text(CREDIT + " · https://www.openstreetmap.org/relation/" + data.getString("id"))
        .endTag(null, "desc");
    if (segments(xml, data.getJSONObject("route"), 0) == 0)
      throw new IOException("empty_route");
    xml.endTag(null, "trk");
    xml.endTag(null, "gpx");
    xml.endDocument();
  }

  private static int segments(XmlSerializer xml, JSONObject node, int depth) throws IOException, JSONException
  {
    if (depth > 40)
      throw new IOException("nested_route");
    JSONObject geometry = node.optJSONObject("geometry");
    if (geometry != null && "LineString".equals(geometry.optString("type")))
    {
      JSONArray line = geometry.getJSONArray("coordinates");
      if (line.length() < 2)
        return 0;
      xml.startTag(null, "trkseg");
      for (int i = 0; i < line.length(); i++)
      {
        JSONArray xy = line.getJSONArray(i);
        double lon = Math.toDegrees(xy.getDouble(0) / 6378137.0);
        double lat = Math.toDegrees(Math.atan(Math.sinh(xy.getDouble(1) / 6378137.0)));
        if (!Double.isFinite(lat) || !Double.isFinite(lon) || Math.abs(lon) > 180.001)
          throw new IOException("invalid_geometry");
        xml.startTag(null, "trkpt")
            .attribute(null, "lat", Double.toString(lat))
            .attribute(null, "lon", Double.toString(Math.max(-180, Math.min(180, lon))))
            .endTag(null, "trkpt");
      }
      xml.endTag(null, "trkseg");
      return 1;
    }
    int count = 0;
    for (String key : new String[] {"main", "forward", "ways"})
    {
      JSONArray children = node.optJSONArray(key);
      if (children != null)
        for (int i = 0; i < children.length(); i++)
        {
          JSONObject sub = children.optJSONObject(i);
          if (sub != null)
            count += segments(xml, sub, depth + 1);
        }
    }
    return count;
  }
}
