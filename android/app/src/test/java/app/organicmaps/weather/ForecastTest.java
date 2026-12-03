package app.organicmaps.weather;

import static org.junit.Assert.*;

import android.app.Application;
import android.content.Context;
import androidx.test.core.app.ApplicationProvider;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import org.json.*;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, application = Application.class, manifest = Config.NONE)
public class ForecastTest
{
  private static final long MIDNIGHT = Instant.parse("2026-12-01T16:00:00Z").getEpochSecond();

  private static JSONObject response() throws JSONException
  {
    JSONObject h = new JSONObject().put("time", new JSONArray().put(MIDNIGHT - 3600).put(MIDNIGHT));
    for (String key :
         List.of("temperature_2m", "precipitation_probability", "wind_gusts_10m", "weather_code", "is_day"))
      h.put(key, new JSONArray().put(0).put(JSONObject.NULL));
    JSONObject d = new JSONObject()
                       .put("time", new JSONArray().put(MIDNIGHT - 86400).put(MIDNIGHT))
                       .put("sunrise", new JSONArray().put(MIDNIGHT - 64800).put(MIDNIGHT + 21600))
                       .put("sunset", new JSONArray().put(MIDNIGHT - 21600).put(MIDNIGHT + 64800));
    return new JSONObject().put("hourly", h).put("daily", d).put("timezone", "Asia/Shanghai");
  }

  @Test
  public void assistantUsesLocalDateUnitsAndMissingData() throws Exception
  {
    Forecast data = new Forecast(response(), 0, 16);
    Forecast.Point point = new Forecast.Point(40, 116, Double.NaN);
    Instant now = Instant.ofEpochSecond(MIDNIGHT - 3600);
    JSONObject result = AgentForecast.describe(data, point, "2026-12-01", now);
    assertTrue(result.getBoolean("ok"));
    assertTrue(result.getBoolean("stale"));
    JSONObject day = result.getJSONArray("days").getJSONObject(0);
    assertEquals(0, day.getDouble("max_gust_kmh"), 0);
    assertTrue(day.getString("sunrise").endsWith("+08:00"));
    assertEquals(1, day.getJSONArray("hours").length());
    assertEquals("forecast_out_of_range", AgentForecast.describe(data, point, "2027-01-01", now).getString("error"));
    assertEquals("no_cached_forecast", AgentForecast.describe(null, point, "", now).getString("error"));
  }

  @Test
  public void weekendFollowsForecastTimezoneAndRetainsCacheAge() throws Exception
  {
    long saturday = Instant.parse("2026-12-04T16:00:00Z").getEpochSecond();
    JSONObject json = response();
    JSONArray days = new JSONArray().put(saturday).put(saturday + 86400).put(saturday + 172800);
    json.getJSONObject("daily").put("time", days).put("weather_code", new JSONArray("[0,3,0]"));
    json.getJSONObject("hourly").put("time", days);
    Forecast data = new Forecast(json, 0, 16);
    Forecast.Point point = new Forecast.Point(40, 116, 500);
    JSONObject result = AgentForecast.weekend(data, point, Instant.ofEpochSecond(saturday));
    assertTrue(result.getBoolean("stale"));
    assertEquals(2, result.getJSONArray("days").length());
    assertEquals("2026-12-05", result.getJSONArray("days").getJSONObject(0).getString("date"));
    result = AgentForecast.weekend(data, point, Instant.ofEpochSecond(saturday + 86400));
    assertEquals(1, result.getJSONArray("days").length());
    assertEquals("2026-12-06", result.getJSONArray("days").getJSONObject(0).getString("date"));
    assertEquals("no_cached_forecast", AgentForecast.weekend(null, point, Instant.now()).getString("error"));
  }

  @Test
  public void arrivalUsesLocalSunriseAcrossMidnightAndRespectsForecastWindow() throws Exception
  {
    Forecast forecast = new Forecast(response(), 0, 7);
    long start = MIDNIGHT - 1800;
    assertEquals(start, Forecast.arrival(start, 0, 10, 10));
    long summit = Forecast.arrival(start, 120, 3, 4);
    assertEquals(MIDNIGHT + 3600, summit);
    assertEquals(MIDNIGHT - 64800, forecast.dayAt(start).rise());
    assertEquals(MIDNIGHT + 21600, forecast.dayAt(summit).rise());
    assertEquals(0, forecast.indexAt(start));
    assertEquals(1, forecast.indexAt(MIDNIGHT));
    assertEquals(-1, forecast.indexAt(summit));
    assertEquals(-1, forecast.indexAt(MIDNIGHT - 3601));
    assertTrue(Double.isNaN(forecast.hours[1].rain()));
    assertEquals(-1, forecast.hours[1].code());
  }

  @Test
  public void reopenedStoreRetainsSunAndUnexpiredHoursWithoutNetwork() throws Exception
  {
    Context context = ApplicationProvider.getApplicationContext();
    WeatherStore store = new WeatherStore(context);
    Forecast.Point p = new Forecast.Point(40, 116, 850);
    long saved = System.currentTimeMillis();
    store.save(p, response(), saved);
    WeatherStore reopened = new WeatherStore(context);
    reopened.refresh(List.of(p)); // Fresh disk entries must work without a network request.
    Forecast f = reopened.read(p);
    assertNotNull(f);
    assertEquals(saved, f.fetched);
    assertEquals(MIDNIGHT + 64800, f.dayAt(MIDNIGHT).set());
    assertNull(reopened.read(new Forecast.Point(40, 116, 1350)));
    assertThrows(JSONException.class, () -> reopened.save(p, new JSONObject(), saved + 1));
    assertEquals(saved, reopened.read(p).fetched);
  }
  @Test
  public void hourlyBoundsFollowTheLocalDayAcrossDst() throws Exception
  {
    LocalDate date = LocalDate.of(2026, 11, 1);
    ZoneId zone = ZoneId.of("America/New_York");
    long start = date.atStartOfDay(zone).toEpochSecond();
    JSONObject json = response().put("timezone", zone.getId());
    JSONArray times = new JSONArray();
    for (int i = -1; i <= 25; ++i)
      times.put(start + i * 3600);
    json.getJSONObject("hourly").put("time", times);
    json.getJSONObject("daily")
        .put("time", new JSONArray().put(start).put(start + 25 * 3600))
        .put("temperature_2m_max", new JSONArray().put(8).put(JSONObject.NULL));
    Forecast f = new Forecast(json, 0, 16);
    assertEquals(1, f.days[0].firstHour());
    assertEquals(25, f.days[0].endHour() - f.days[0].firstHour());
    assertEquals(List.of(f.days[0]), f.availableDays(start));
    assertTrue(f.availableDays(start + 25 * 3600).isEmpty());
  }

  @Test
  public void legacyCacheCanBeBrowsedWhileWaitingForTheLongerForecast() throws Exception
  {
    Context context = ApplicationProvider.getApplicationContext();
    WeatherStore store = new WeatherStore(context);
    Forecast.Point point = new Forecast.Point(45, 116, 200);
    long now = System.currentTimeMillis();
    store.save(point, response(), now);
    File file = new File(new File(context.getNoBackupFilesDir(), "open-meteo-v1"), point.key());
    JSONObject legacy = new JSONObject().put("forecast", response()).put("fetched", now);
    Files.write(file.toPath(), legacy.toString().getBytes(StandardCharsets.UTF_8));
    Forecast cached = store.read(point);
    assertNotNull(cached);
    assertFalse(WeatherStore.isFresh(cached));
    assertEquals(List.of(cached.days[0]), cached.availableDays(MIDNIGHT - 3600));
    assertEquals(0.0, cached.days[0].low(), 0);
    assertTrue(Double.isNaN(cached.days[1].high()));
    store.save(point, response(), now);
    assertTrue(WeatherStore.isFresh(store.read(point)));
  }
}
