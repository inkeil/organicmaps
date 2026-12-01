package app.organicmaps.weather;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

import android.app.Application;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ListView;
import android.widget.TextView;
import androidx.appcompat.app.AlertDialog;
import androidx.fragment.app.FragmentActivity;
import androidx.lifecycle.ViewModelProvider;
import app.organicmaps.R;
import app.organicmaps.sdk.bookmarks.data.MapObject;
import app.organicmaps.sdk.bookmarks.data.Track;
import app.organicmaps.widget.placepage.PlacePageViewModel;
import java.time.*;
import org.json.*;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.MockedStatic;
import org.robolectric.*;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowDialog;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, application = Application.class)
public class WeatherFragmentTest
{
  private ActivityController<FragmentActivity> activity;
  private FragmentActivity host;
  private FrameLayout frame;

  @Before
  public void setup()
  {
    activity = Robolectric.buildActivity(FragmentActivity.class);
    activity.get().setTheme(R.style.MwmTheme);
    host = activity.setup().get();
    frame = new FrameLayout(host);
    frame.setId(View.generateViewId());
    host.setContentView(frame);
  }

  @After
  public void tearDown()
  {
    activity.pause().stop().destroy();
  }

  private JSONObject forecast() throws JSONException
  {
    long base = LocalDate.now(ZoneOffset.UTC).atStartOfDay(ZoneOffset.UTC).toEpochSecond();
    JSONArray times = new JSONArray(), samples = new JSONArray();
    JSONObject daily = new JSONObject();
    for (int day = 0; day < 16; ++day)
    {
      long midnight = base + day * 86400;
      daily.accumulate("time", midnight);
      daily.accumulate("sunrise", midnight + 6 * 3600 + day * 60);
      daily.accumulate("sunset", midnight + 18 * 3600);
      daily.accumulate("temperature_2m_min", day);
      daily.accumulate("temperature_2m_max", day + 10);
      daily.accumulate("precipitation_probability_max", day);
      daily.accumulate("weather_code", day == 15 ? 95 : 0);
      for (int hour = 0; hour < 24; ++hour)
      {
        times.put(midnight + hour * 3600);
        samples.put(day);
      }
    }
    JSONObject hourly = new JSONObject().put("time", times);
    for (String key :
         new String[] {"temperature_2m", "wind_gusts_10m", "precipitation_probability", "weather_code", "is_day"})
      hourly.put(key, samples);
    return new JSONObject().put("hourly", hourly).put("daily", daily).put("timezone", "UTC");
  }

  private void show(MapObject place)
  {
    new ViewModelProvider(host).get(PlacePageViewModel.class).setMapObject(place);
    host.getSupportFragmentManager().beginTransaction().add(frame.getId(), new WeatherFragment()).commitNow();
  }

  private void awaitText(String label) throws InterruptedException
  {
    for (int i = 0; i < 200 && find(frame, label) == null; ++i)
    {
      Thread.sleep(10);
      Shadows.shadowOf(Looper.getMainLooper()).idle();
    }
    assertNotNull(find(frame, label));
  }

  private void chooseLastDay(String label)
  {
    find(frame, label).performClick();
    AlertDialog picker = (AlertDialog) ShadowDialog.getLatestDialog();
    ListView list = picker.getListView();
    assertEquals(16, list.getCount());
    TextView last = (TextView) list.getAdapter().getView(15, null, list);
    assertTrue(last.getText().toString().contains(host.getString(R.string.weather_storm)));
    assertNotNull(last.getCompoundDrawablesRelative()[0]);
    list.performItemClick(last, 15, list.getItemIdAtPosition(15));
    assertFalse(picker.isShowing());
    assertNotNull(find(frame, host.getString(R.string.weather_sun, "06:15", "18:00")));
  }

  @Test
  public void pointOpensFromDiskWithHourlyWeatherAndLocalDaylight() throws Exception
  {
    new WeatherStore(host).save(new Forecast.Point(40, 116, Double.NaN), forecast(), System.currentTimeMillis());
    MapObject place = mock(MapObject.class);
    when(place.getLat()).thenReturn(40.0);
    when(place.getLon()).thenReturn(116.0);
    try (MockedStatic<WeatherRefreshWorker> background = mockStatic(WeatherRefreshWorker.class))
    {
      show(place);
      assertNull(find(frame, host.getString(R.string.weather_hourly)));
      Button toggle = (Button) find(frame, host.getString(R.string.weather_here));
      assertNotNull(toggle);
      toggle.performClick();
      awaitText(host.getString(R.string.weather_hourly));
      assertNotNull(find(frame, host.getString(R.string.weather_sun, "06:00", "18:00")));
      assertNotNull(find(frame, host.getString(R.string.weather_source)));
      chooseLastDay(host.getString(R.string.weather_days, 16));
      assertNotNull(find(frame, host.getString(R.string.weather_day_range, "15", "25", "15")));
      assertNotNull(find(frame, "00:00"));
      assertNotNull(find(frame, "23:00"));
      toggle.performClick();
      assertNull(find(frame, host.getString(R.string.weather_hourly)));
    }
  }

  @Test
  public void trackShowsCachedStartSummitAndFinish() throws Exception
  {
    Track track = mock(Track.class);
    when(track.getTrackId()).thenReturn(17L);
    when(track.getElevationActivePointDistance()).thenReturn(-1.0);
    double[] samples = {40, 116, 425, 0, 40.05, 116, 810, 5800, 40.06, 116.01, 575, 7500};
    WeatherStore store = new WeatherStore(host);
    for (int i = 0; i < samples.length; i += 4)
      store.save(new Forecast.Point(samples[i], samples[i + 1], samples[i + 2]), forecast(),
                 System.currentTimeMillis());
    when(track.getForecastPoints()).thenReturn(samples);
    try (var jobs = mockStatic(WeatherRefreshWorker.class))
    {
      show(track);
      find(frame, host.getString(R.string.weather_track)).performClick();
      awaitText(host.getString(R.string.weather_offline_points, 3, 3));
      chooseLastDay(host.getString(R.string.weather_start) + " · " + host.getString(R.string.weather_days, 16));
      for (int label : new int[] {R.string.weather_start, R.string.weather_peak, R.string.weather_finish})
        assertNotNull(find(frame, host.getString(label) + " · "));
      assertNotNull(find(frame, host.getString(R.string.weather_sun, "06:15", "18:00")));
    }
  }

  private TextView find(View v, String prefix)
  {
    if (v.getVisibility() != View.VISIBLE)
      return null;
    if (v instanceof TextView t && t.getText().toString().startsWith(prefix))
      return t;
    if (v instanceof ViewGroup group)
      for (int i = 0; i < group.getChildCount(); ++i)
      {
        TextView item = find(group.getChildAt(i), prefix);
        if (item != null)
          return item;
      }
    return null;
  }
}
