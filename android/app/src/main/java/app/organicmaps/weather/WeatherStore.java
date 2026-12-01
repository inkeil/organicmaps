package app.organicmaps.weather;

import android.content.Context;
import android.util.AtomicFile;
import java.io.*;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.HttpsURLConnection;
import org.json.*;

// Files are private, durable across launches and excluded from cloud backups.
final class WeatherStore
{
  static final int FORECAST_DAYS = 16;
  static final long FRESH = TimeUnit.HOURS.toMillis(2);
  private final File dir;

  WeatherStore(Context context)
  {
    dir = new File(context.getNoBackupFilesDir(), "open-meteo-v1");
  }

  Forecast read(Forecast.Point p)
  {
    synchronized (WeatherStore.class)
    {
      try
      {
        File f = new File(dir, p.key());
        if (!f.isFile())
          return null;
        JSONObject stored = new JSONObject(new String(new AtomicFile(f).readFully(), StandardCharsets.UTF_8));
        return new Forecast(stored.getJSONObject("forecast"), stored.getLong("fetched"),
                            stored.optInt("requestedDays", 7));
      }
      catch (IOException | JSONException | java.time.DateTimeException e)
      {
        return null;
      }
    }
  }

  void save(Forecast.Point p, JSONObject json, long fetched) throws IOException, JSONException
  {
    new Forecast(json, fetched, FORECAST_DAYS); // Validate before replacing the last usable forecast.
    byte[] data = new JSONObject()
                      .put("forecast", json)
                      .put("fetched", fetched)
                      .put("requestedDays", FORECAST_DAYS)
                      .toString()
                      .getBytes(StandardCharsets.UTF_8);
    synchronized (WeatherStore.class)
    {
      if (!dir.isDirectory() && !dir.mkdirs())
        throw new IOException("Weather directory unavailable");
      AtomicFile file = new AtomicFile(new File(dir, p.key()));
      FileOutputStream out = file.startWrite();
      try
      {
        out.write(data);
        file.finishWrite(out);
      }
      catch (IOException e)
      {
        file.failWrite(out);
        throw e;
      }
      File[] entries = dir.listFiles();
      if (entries != null && entries.length > 128)
      {
        Arrays.sort(entries, Comparator.comparingLong(File::lastModified));
        for (int i = 0; i < entries.length - 128; ++i)
          entries[i].delete();
      }
    }
  }

  static boolean isFresh(Forecast forecast)
  {
    return forecast != null && forecast.requestedDays == FORECAST_DAYS
 && System.currentTimeMillis() - forecast.fetched < FRESH;
  }

  void refresh(Collection<Forecast.Point> points) throws IOException, JSONException
  {
    Map<String, Forecast.Point> needed = new LinkedHashMap<>();
    for (Forecast.Point p : points)
    {
      Forecast old = read(p);
      if (!isFresh(old))
        needed.put(p.key(), p);
    }
    // Omitting elevation asks Open-Meteo to use its terrain model for that location.
    for (boolean known : new boolean[] {true, false})
    {
      List<Forecast.Point> group = new ArrayList<>();
      for (Forecast.Point p : needed.values())
        if (known == Double.isFinite(p.altitude()))
          group.add(p);
      for (int i = 0; i < group.size(); i += 16)
        fetch(group.subList(i, Math.min(i + 16, group.size())), known);
    }
  }

  private void fetch(List<Forecast.Point> points, boolean known) throws IOException, JSONException
  {
    List<String> lats = new ArrayList<>(), lons = new ArrayList<>(), heights = new ArrayList<>();
    for (Forecast.Point p : points)
    {
      lats.add(String.format(Locale.ROOT, "%.3f", p.lat()));
      lons.add(String.format(Locale.ROOT, "%.3f", p.lon()));
      if (known)
        heights.add(Long.toString(Math.round(p.altitude() / 10) * 10));
    }
    String url =
        "https://api.open-meteo.com/v1/forecast?latitude=" + String.join(",", lats)
        + "&longitude=" + String.join(",", lons) + (known ? "&elevation=" + String.join(",", heights) : "")
        + "&hourly=temperature_2m,precipitation_probability,wind_gusts_10m,weather_code,is_day"
        + "&daily=sunrise,sunset,weather_code,temperature_2m_min,temperature_2m_max,precipitation_probability_max"
        + "&timezone=auto&timeformat=unixtime&forecast_days=" + FORECAST_DAYS;
    HttpsURLConnection connection = (HttpsURLConnection) new URL(url).openConnection();
    connection.setConnectTimeout(10000);
    connection.setReadTimeout(15000);
    try
    {
      if (connection.getResponseCode() != 200)
        throw new IOException("Forecast HTTP " + connection.getResponseCode());
      try (BufferedReader reader =
               new BufferedReader(new InputStreamReader(connection.getInputStream(), StandardCharsets.UTF_8)))
      {
        StringBuilder text = new StringBuilder();
        for (String line; (line = reader.readLine()) != null;)
          text.append(line);
        Object parsed = new JSONTokener(text.toString()).nextValue();
        JSONArray list;
        if (parsed instanceof JSONObject)
          list = new JSONArray().put(parsed);
        else if (parsed instanceof JSONArray)
          list = (JSONArray) parsed;
        else
          throw new JSONException("Invalid forecast response");
        if (list.length() != points.size())
          throw new JSONException("Location count mismatch");
        long now = System.currentTimeMillis();
        for (int i = 0; i < points.size(); ++i)
          save(points.get(i), list.getJSONObject(i), now);
      }
    }
    finally
    {
      connection.disconnect();
    }
  }
}
