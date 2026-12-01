package app.organicmaps.weather;

import android.content.Context;
import android.net.ConnectivityManager;
import androidx.annotation.NonNull;
import androidx.work.*;
import app.organicmaps.MwmApplication;
import app.organicmaps.sdk.util.NetworkPolicy;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.TimeUnit;
import org.json.JSONException;

/** Keep recently opened trip forecasts ready throughout the forecast period, including while the map is closed. */
public final class WeatherRefreshWorker extends Worker
{
  static final long WATCH = TimeUnit.DAYS.toMillis(WeatherStore.FORECAST_DAYS);
  public WeatherRefreshWorker(@NonNull Context context, @NonNull WorkerParameters params)
  {
    super(context, params);
  }

  static void schedule(Context context, List<Forecast.Point> points, long until, long delay)
  {
    long now = System.currentTimeMillis();
    if (points.isEmpty() || now + delay >= until)
      return;
    String[] keys = points.stream().map(Forecast.Point::key).distinct().sorted().toArray(String[] ::new);
    Data data = new Data.Builder().putStringArray("points", keys).putLong("until", until).build();
    Constraints constraints = new Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build();
    OneTimeWorkRequest job = new OneTimeWorkRequest.Builder(WeatherRefreshWorker.class)
                                 .setConstraints(constraints)
                                 .setInputData(data)
                                 .setInitialDelay(delay, TimeUnit.MILLISECONDS)
                                 .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 10, TimeUnit.MINUTES)
                                 .build();
    String name = "weather/" + String.join(";", keys) + "/" + ((now + delay) / WeatherStore.FRESH);
    WorkManager.getInstance(context).enqueueUniqueWork(name, ExistingWorkPolicy.KEEP, job);
  }

  @NonNull
  @Override
  public Result doWork()
  {
    Context context = getApplicationContext();
    long until = getInputData().getLong("until", 0);
    if (System.currentTimeMillis() >= until)
      return Result.success();
    // Before native settings are initialized, only allow unmetered connections.
    if (MwmApplication.from(context).getOrganicMaps().arePlatformAndCoreInitialized())
    {
      if (!NetworkPolicy.getCurrentNetworkUsageStatus())
        return Result.retry();
    }
    else
    {
      ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
      if (cm == null || cm.isActiveNetworkMetered())
        return Result.retry();
    }
    List<Forecast.Point> points = new ArrayList<>();
    String[] keys = getInputData().getStringArray("points");
    if (keys == null)
      return Result.failure();
    for (String key : keys)
    {
      String[] fields = key.split("_");
      points.add(new Forecast.Point(Integer.parseInt(fields[0]) / 1000.0, Integer.parseInt(fields[1]) / 1000.0,
                                    fields[2].equals("auto") ? Double.NaN : Double.parseDouble(fields[2])));
    }
    try
    {
      new WeatherStore(context).refresh(points);
      schedule(context, points, until, WeatherStore.FRESH);
      return Result.success();
    }
    catch (IOException | JSONException | java.time.DateTimeException e)
    {
      return Result.retry();
    }
  }
}
