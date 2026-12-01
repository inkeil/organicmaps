package app.organicmaps.weather;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Locale;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

final class Forecast
{
  record Point(double lat, double lon, double altitude)
  {
    // Nearby chart samples share the same forecast grid cell and elevation band.
    String key()
    {
      return String.format(Locale.ROOT, "%d_%d_%s", Math.round(lat * 1000), Math.round(lon * 1000),
                           Double.isNaN(altitude) ? "auto" : Long.toString(Math.round(altitude / 10) * 10));
    }
  }
  record Stop(int label, Point point, double distance)
  {
  }
  record Hour(long time, double temperature, double rain, double gust, int code, boolean daylight)
  {
  }
  record Sun(LocalDate date, long rise, long set)
  {
  }

  final ZoneId zone;
  final Hour[] hours;
  final Sun[] days;
  final long fetched;

  Forecast(JSONObject json, long fetched) throws JSONException
  {
    this.fetched = fetched;
    zone = ZoneId.of(json.getString("timezone"));
    JSONObject h = json.getJSONObject("hourly");
    JSONArray times = h.getJSONArray("time");
    hours = new Hour[times.length()];
    if (hours.length == 0)
      throw new JSONException("Empty hourly forecast");
    for (int i = 0; i < hours.length; ++i)
    {
      long time = times.getLong(i);
      if (i > 0 && time <= hours[i - 1].time())
        throw new JSONException("Unordered forecast");
      hours[i] = new Hour(time, number(h, "temperature_2m", i), number(h, "precipitation_probability", i),
                          number(h, "wind_gusts_10m", i), h.getJSONArray("weather_code").optInt(i, -1),
                          h.getJSONArray("is_day").optInt(i, 1) == 1);
    }
    JSONObject d = json.getJSONObject("daily");
    JSONArray dates = d.getJSONArray("time");
    days = new Sun[dates.length()];
    for (int i = 0; i < days.length; ++i)
      days[i] = new Sun(localDate(dates.getLong(i)), d.getJSONArray("sunrise").optLong(i, 0),
                        d.getJSONArray("sunset").optLong(i, 0));
  }

  private static double number(JSONObject obj, String key, int i) throws JSONException
  {
    return obj.getJSONArray(key).optDouble(i, Double.NaN);
  }

  LocalDate localDate(long epoch)
  {
    return Instant.ofEpochSecond(epoch).atZone(zone).toLocalDate();
  }

  int indexAt(long epoch)
  {
    int lo = 0, hi = hours.length;
    while (lo < hi)
    {
      int mid = (lo + hi) >>> 1;
      if (hours[mid].time() <= epoch)
        lo = mid + 1;
      else
        hi = mid;
    }
    int i = lo - 1;
    return i >= 0 && epoch < hours[i].time() + 3600 ? i : -1;
  }

  Sun sunAt(long epoch)
  {
    LocalDate day = localDate(epoch);
    for (Sun sun : days)
      if (sun.date().equals(day))
        return sun;
    return null;
  }

  static long arrival(long departure, int durationMinutes, double distance, double total)
  {
    return total > 0 ? departure + Math.round(60.0 * durationMinutes * Math.min(1, Math.max(0, distance / total)))
                     : departure;
  }
}
