package app.organicmaps.weather;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import app.organicmaps.sdk.util.concurrency.ThreadPool;
import java.io.IOException;
import java.time.*;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import org.json.*;

/** Shares the map forecast grid, cache and refresh policy with the weather sheet. */
public final class AgentForecast
{
  private AgentForecast() {}

  public static void read(Context context, double lat, double lon, double altitude, String date,
                          Consumer<JSONObject> done)
  {
    WeatherStore store = new WeatherStore(context.getApplicationContext());
    Forecast.Point point = new Forecast.Point(lat, lon, altitude);
    ThreadPool.getStorage().execute(() -> {
      JSONObject result;
      try
      {
        try
        {
          store.refresh(List.of(point));
        }
        catch (IOException | JSONException ignored)
        { /* Try saved forecast. */
        }
        result = describe(store.read(point), point, date, Instant.now());
      }
      catch (JSONException | DateTimeException e)
      {
        result = error("invalid_forecast");
      }
      JSONObject response = result;
      new Handler(Looper.getMainLooper()).post(() -> done.accept(response));
    });
  }

  /**
   * Called from the storage executor. Batch route starts and known summits, then use any cached response on failure.
   */
  public static void addWeekendWeather(Context app, List<JSONObject> routes, Instant now) throws JSONException
  {
    WeatherStore store = new WeatherStore(app);
    List<Forecast.Point> points = new ArrayList<>();
    List<JSONObject> sites = new ArrayList<>();
    for (JSONObject route : routes)
    {
      points.add(new Forecast.Point(route.getDouble("start_lat"), route.getDouble("start_lon"),
                                    route.optDouble("start_elevation_m")));
      sites.add(route);
      JSONObject peak = route.optJSONObject("peak");
      if (peak != null)
      {
        points.add(new Forecast.Point(peak.getDouble("lat"), peak.getDouble("lon"), peak.getDouble("elevation_m")));
        sites.add(peak);
      }
    }
    try
    {
      store.refresh(points);
    }
    catch (IOException | JSONException ignored)
    { /* Route evidence remains available when the forecast provider is unreachable. */
    }
    for (int i = 0; i < points.size(); i++)
    {
      Forecast.Point point = points.get(i);
      sites.get(i).put("weekend_weather", weekend(store.read(point), point, now));
    }
  }

  static JSONObject weekend(Forecast forecast, Forecast.Point point, Instant now) throws JSONException
  {
    JSONObject result = describe(forecast, point, "", now);
    if (!result.optBoolean("ok"))
      return result;
    LocalDate today = forecast.localDate(now.getEpochSecond());
    LocalDate first =
        today.getDayOfWeek() == DayOfWeek.SUNDAY ? today : today.with(TemporalAdjusters.nextOrSame(DayOfWeek.SATURDAY));
    LocalDate last = first.with(TemporalAdjusters.nextOrSame(DayOfWeek.SUNDAY));
    JSONArray days = result.getJSONArray("days"), weekend = new JSONArray();
    for (int i = 0; i < days.length(); i++)
    {
      JSONObject entry = days.getJSONObject(i);
      LocalDate date = LocalDate.parse(entry.getString("date"));
      if (!date.isBefore(first) && !date.isAfter(last))
        weekend.put(entry);
    }
    return weekend.length() == 0 ? error("weekend_out_of_forecast_range") : result.put("days", weekend);
  }

  private static JSONObject error(String code)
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

  static JSONObject describe(Forecast f, Forecast.Point point, String date, Instant now) throws JSONException
  {
    if (f == null)
      return error("no_cached_forecast");
    LocalDate wanted = date.isEmpty() ? null : LocalDate.parse(date);
    JSONArray days = new JSONArray();
    for (Forecast.Day day : f.availableDays(now.getEpochSecond()))
    {
      if (wanted != null && !day.date().equals(wanted))
        continue;
      JSONObject d = new JSONObject().put("date", day.date().toString());
      number(d, "min_c", day.low());
      number(d, "max_c", day.high());
      number(d, "rain_probability_pct", day.rain());
      if (day.code() >= 0)
        d.put("wmo_code", day.code());
      if (day.rise() > 0)
        d.put("sunrise", Instant.ofEpochSecond(day.rise()).atZone(f.zone).toOffsetDateTime().toString());
      if (day.set() > 0)
        d.put("sunset", Instant.ofEpochSecond(day.set()).atZone(f.zone).toOffsetDateTime().toString());
      number(d, "max_gust_kmh", day.maxGust());
      JSONArray hours = new JSONArray();
      for (int i = day.firstHour(); wanted != null && i < day.endHour(); ++i)
      {
        Forecast.Hour h = f.hours[i];
        JSONObject sample =
            new JSONObject().put("time", Instant.ofEpochSecond(h.time()).atZone(f.zone).toOffsetDateTime().toString());
        number(sample, "temperature_c", h.temperature());
        number(sample, "rain_probability_pct", h.rain());
        number(sample, "gust_kmh", h.gust());
        if (h.code() >= 0)
          sample.put("wmo_code", h.code());
        hours.put(sample);
      }
      if (wanted != null)
        d.put("hours", hours);
      days.put(d);
    }
    if (days.length() == 0)
      return error("forecast_out_of_range");
    return new JSONObject()
        .put("ok", true)
        .put("source", "Open-Meteo")
        .put("timezone", f.zone.getId())
        .put("latitude", point.lat())
        .put("longitude", point.lon())
        .put("fetched_at", Instant.ofEpochMilli(f.fetched).toString())
        .put("stale", !WeatherStore.isFresh(f))
        .put("days", days);
  }

  private static void number(JSONObject o, String name, double value) throws JSONException
  {
    if (Double.isFinite(value))
      o.put(name, value);
  }
}
