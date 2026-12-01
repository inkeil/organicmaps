package app.organicmaps.weather;

import static org.junit.Assert.*;

import android.app.Application;
import android.content.Context;
import androidx.test.core.app.ApplicationProvider;
import java.time.Instant;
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
  public void arrivalUsesLocalSunriseAcrossMidnightAndRespectsForecastWindow() throws Exception
  {
    Forecast forecast = new Forecast(response(), 0);
    long start = MIDNIGHT - 1800;
    assertEquals(start, Forecast.arrival(start, 0, 10, 10));
    long summit = Forecast.arrival(start, 120, 3, 4);
    assertEquals(MIDNIGHT + 3600, summit);
    assertEquals(MIDNIGHT - 64800, forecast.sunAt(start).rise());
    assertEquals(MIDNIGHT + 21600, forecast.sunAt(summit).rise());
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
    assertEquals(MIDNIGHT + 64800, f.sunAt(MIDNIGHT).set());
    assertNull(reopened.read(new Forecast.Point(40, 116, 1350)));
    assertThrows(JSONException.class, () -> reopened.save(p, new JSONObject(), saved + 1));
    assertEquals(saved, reopened.read(p).fetched);
  }
}
