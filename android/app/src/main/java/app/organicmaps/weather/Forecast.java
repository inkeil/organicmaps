package app.organicmaps.weather;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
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
  record Day(LocalDate date, long rise, long set, double low, double high, double rain, double maxGust, int code,
             int firstHour, int endHour)
  {
  }

  final ZoneId zone;
  final Hour[] hours;
  final Day[] days;
  final int requestedDays;
  final long fetched;

  Forecast(JSONObject json, long fetched, int requestedDays) throws JSONException
  {
    this.requestedDays = requestedDays;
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
    days = new Day[dates.length()];
    for (int i = 0; i < days.length; ++i)
    {
      LocalDate date = localDate(dates.getLong(i));
      int first = lowerBound(date.atStartOfDay(zone).toEpochSecond());
      int end = lowerBound(date.plusDays(1).atStartOfDay(zone).toEpochSecond());
      // Older cached responses have only sunrise and sunset. Their hourly data still supports a daily range.
      double low = Double.POSITIVE_INFINITY, high = Double.NEGATIVE_INFINITY, rain = Double.NEGATIVE_INFINITY;
      double maxGust = Double.NaN;
      for (int j = first; j < end; ++j)
      {
        Hour hour = hours[j];
        if (Double.isFinite(hour.temperature()))
        {
          low = Math.min(low, hour.temperature());
          high = Math.max(high, hour.temperature());
        }
        if (Double.isFinite(hour.gust()) && (!Double.isFinite(maxGust) || hour.gust() > maxGust))
          maxGust = hour.gust();
        if (Double.isFinite(hour.rain()))
          rain = Math.max(rain, hour.rain());
      }
      JSONArray codes = d.optJSONArray("weather_code");
      days[i] = new Day(date, d.getJSONArray("sunrise").optLong(i, 0), d.getJSONArray("sunset").optLong(i, 0),
                        dailyNumber(d, "temperature_2m_min", i, low), dailyNumber(d, "temperature_2m_max", i, high),
                        dailyNumber(d, "precipitation_probability_max", i, rain), maxGust,
                        codes == null ? -1 : codes.optInt(i, -1), first, end);
    }
  }

  private static double dailyNumber(JSONObject daily, String key, int index, double fallback)
  {
    JSONArray values = daily.optJSONArray(key);
    return values == null ? (Double.isFinite(fallback) ? fallback : Double.NaN) : values.optDouble(index, Double.NaN);
  }

  private int lowerBound(long epoch)
  {
    int lo = 0, hi = hours.length;
    while (lo < hi)
    {
      int mid = (lo + hi) >>> 1;
      if (hours[mid].time() < epoch)
        lo = mid + 1;
      else
        hi = mid;
    }
    return lo;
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
    int i = lowerBound(epoch);
    if (i < hours.length && hours[i].time() == epoch)
      return i;
    --i;
    return i >= 0 && epoch < hours[i].time() + 3600 ? i : -1;
  }

  Day dayAt(long epoch)
  {
    LocalDate day = localDate(epoch);
    for (Day entry : days)
      if (entry.date().equals(day))
        return entry;
    return null;
  }

  List<Day> availableDays(long now)
  {
    LocalDate today = localDate(now);
    List<Day> result = new ArrayList<>();
    for (Day day : days)
    {
      if (day.date().isBefore(today))
        continue;
      boolean available =
          day.code() >= 0 || Double.isFinite(day.low()) || Double.isFinite(day.high()) || Double.isFinite(day.rain());
      for (int i = day.firstHour(); !available && i < day.endHour(); ++i)
      {
        Hour h = hours[i];
        available =
            h.code() >= 0 || Double.isFinite(h.temperature()) || Double.isFinite(h.rain()) || Double.isFinite(h.gust());
      }
      if (available)
        result.add(day);
    }
    return result;
  }

  static long arrival(long departure, int durationMinutes, double distance, double total)
  {
    return total > 0 ? departure + Math.round(60.0 * durationMinutes * Math.min(1, Math.max(0, distance / total)))
                     : departure;
  }
}
