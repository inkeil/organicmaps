package app.organicmaps.weather;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

import android.app.Application;
import android.os.*;
import androidx.appcompat.app.AlertDialog;
import androidx.fragment.app.FragmentActivity;
import androidx.work.*;
import app.organicmaps.R;
import app.organicmaps.sdk.bookmarks.data.Track;
import app.organicmaps.sdk.downloader.*;
import app.organicmaps.sdk.util.ConnectionState;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import org.json.*;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.ArgumentCaptor;
import org.robolectric.*;
import org.robolectric.annotation.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, application = Application.class,
        shadows = {OfflineTrackDialogTest.Catalog.class, OfflineTrackDialogTest.Footprint.class})
public class OfflineTrackDialogTest
{
  @Implements(MapManager.class)
  public static class Catalog
  {
    static int status;
    @Implementation
    protected static boolean nativeHasSpaceToDownloadAmount(long bytes)
    {
      return true;
    }
    @Implementation
    protected static boolean nativeIsDownloadOn3gEnabled()
    {
      return false;
    }
    @Implementation
    protected static long nativeGetDownloadSize(String[] ids, boolean terrain)
    {
      return 20;
    }
    @Implementation
    protected static boolean nativeIsLeaf(String id)
    {
      return true;
    }
    @Implementation
    protected static int nativeGetStatus(String id)
    {
      return status;
    }
    @Implementation
    protected static String nativeGetName(String id)
    {
      return id;
    }
    @Implementation
    protected static long nativeGetRemainingDownloadSize(String[] ids, boolean terrain)
    {
      return status == CountryItem.STATUS_DONE ? 0 : 20;
    }
  }
  @Implements(Track.class)
  public static class Footprint
  {
    @Implementation
    protected static String[] nativeResolveOfflineMaps(double[] bounds)
    {
      return new String[] {"East", "West"};
    }
  }
  @Test
  public void reportChecksBothRegionsAndRealDiskCacheAndCollapsesRoundTrip() throws Exception
  {
    Application app = RuntimeEnvironment.getApplication();
    Track t = mock(Track.class);
    when(t.getOfflineBounds()).thenReturn(new double[] {0, 0, 1, 1});
    when(t.getTitle()).thenReturn("Ridge");
    when(t.getForecastPoints())
        .thenReturn(new double[] {40, 110, 120, 0, Double.NaN, Double.NaN, Double.NaN, Double.NaN, 40, 110, 120, 5000});
    Catalog.status = CountryItem.STATUS_FAILED;
    JSONObject missing = inspect(app, t);
    assertEquals(0, missing.getInt("maps_ready"));
    assertEquals(2, missing.getInt("map_failures"));
    assertEquals(1, missing.getInt("forecast_points"));
    assertFalse(missing.getBoolean("ready"));
    long now = System.currentTimeMillis();
    long day = LocalDate.now(ZoneOffset.UTC).atStartOfDay(ZoneOffset.UTC).toEpochSecond();
    var json = new JSONObject().put("timezone", "UTC");
    var times = new JSONArray().put(day);
    var vals = new JSONArray().put(1);
    var hourly = new JSONObject().put("time", times);
    for (String key :
         List.of("temperature_2m", "precipitation_probability", "wind_gusts_10m", "weather_code", "is_day"))
      hourly.put(key, vals);
    json.put("hourly", hourly)
        .put("daily", new JSONObject().put("time", times).put("sunrise", times).put("sunset", times));
    var store = new WeatherStore(app);
    var point = new Forecast.Point(40, 110, 120);
    store.save(point, json, now - WeatherStore.FRESH - 1000);
    Catalog.status = CountryItem.STATUS_DONE;
    var stale = inspect(app, t);
    assertEquals(1, stale.getInt("cached_forecasts"));
    assertEquals(0, stale.getInt("fresh_forecasts"));
    assertFalse(stale.getBoolean("ready"));
    store.save(point, json, now);
    assertTrue(inspect(app, t).getBoolean("ready"));
    try (var host = Robolectric.buildActivity(FragmentActivity.class))
    {
      host.get().setTheme(R.style.MwmTheme);
      var activity = host.setup().get();
      var fm = activity.getSupportFragmentManager();
      OfflineTrackDialog.open(fm, t, false);
      for (int i = 0; i < 100; i++)
      {
        Thread.sleep(20);
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        var fragment = (OfflineTrackDialog) fm.findFragmentByTag("offline-track");
        if (fragment != null
            && ((android.widget.TextView) fragment.requireDialog().findViewById(android.R.id.message))
                   .getText()
                   .toString()
                   .contains(activity.getString(R.string.pack_ready)))
        {
          assertFalse(((AlertDialog) fragment.requireDialog()).getButton(AlertDialog.BUTTON_POSITIVE).isEnabled());
          return;
        }
      }
      fail("Ready state was not shown");
    }
  }
  @Test
  public void preparingWithoutNetworkQueuesOnlyMissingMapsAndUniqueForecastPoints()
  {
    Application app = RuntimeEnvironment.getApplication();
    ConnectionState.INSTANCE.initialize(app);
    android.net.ConnectivityManager cm =
        (android.net.ConnectivityManager) app.getSystemService(android.content.Context.CONNECTIVITY_SERVICE);
    Shadows.shadowOf(cm).setActiveNetworkInfo(null);
    Catalog.status = CountryItem.STATUS_DOWNLOADABLE;
    var queue = mock(WorkManager.class);
    try (var wm = mockStatic(WorkManager.class); var host = Robolectric.buildActivity(FragmentActivity.class))
    {
      wm.when(() -> WorkManager.getInstance(any())).thenReturn(queue);
      host.get().setTheme(R.style.MwmTheme);
      var activity = host.setup().get();
      var args = new Bundle();
      args.putString("title", "Ridge");
      args.putBoolean("prepare", true);
      args.putStringArray("maps", new String[] {"East", "West"});
      args.putDoubleArray("samples", new double[] {40, 110, 100, 0, 40, 110, 100, 2000});
      var fragment = new OfflineTrackDialog();
      fragment.setArguments(args);
      fragment.showNow(activity.getSupportFragmentManager(), "offline-track");
      var job = ArgumentCaptor.forClass(OneTimeWorkRequest.class);
      verify(queue).enqueueUniqueWork(eq("offline-map/East"), eq(ExistingWorkPolicy.KEEP), job.capture());
      assertEquals(NetworkType.UNMETERED, job.getValue().getWorkSpec().constraints.getRequiredNetworkType());
      assertEquals("East", job.getValue().getWorkSpec().input.getString("region"));
      verify(queue).enqueueUniqueWork(eq("offline-map/West"), eq(ExistingWorkPolicy.KEEP),
                                      any(OneTimeWorkRequest.class));
      verify(queue).enqueueUniqueWork(startsWith("weather/"), eq(ExistingWorkPolicy.KEEP), job.capture());
      assertEquals(1, job.getValue().getWorkSpec().input.getStringArray("points").length);
    }
  }

  private JSONObject inspect(Application app, Track track) throws Exception
  {
    var out = new AtomicReference<JSONObject>();
    OfflineTrackDialog.inspect(app, track, out::set);
    for (int i = 0; i < 100 && out.get() == null; i++)
    {
      Thread.sleep(20);
      Shadows.shadowOf(Looper.getMainLooper()).idle();
    }
    assertNotNull(out.get());
    return out.get();
  }
}
