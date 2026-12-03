package app.organicmaps.weather;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

import android.app.Application;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ListView;
import android.widget.RadioButton;
import android.widget.TextView;
import androidx.appcompat.app.AlertDialog;
import androidx.fragment.app.Fragment;
import androidx.fragment.app.FragmentActivity;
import app.organicmaps.R;
import app.organicmaps.sdk.Framework;
import app.organicmaps.sdk.bookmarks.data.MapObject;
import app.organicmaps.sdk.bookmarks.data.Track;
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
    host.getSupportFragmentManager().beginTransaction().add(frame.getId(), WeatherFragment.forPlace(place)).commitNow();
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
    assertTrue(list.isItemChecked(0));
    View first = list.getAdapter().getView(0, null, list);
    assertEquals(View.VISIBLE, first.findViewById(R.id.weather_day_checked).getVisibility());
    View last = list.getAdapter().getView(15, first, list);
    assertEquals(View.GONE, last.findViewById(R.id.weather_day_checked).getVisibility());
    assertNotNull(find(last, host.getString(R.string.weather_storm)));
    assertNotNull(((android.widget.ImageView) last.findViewById(R.id.weather_day_symbol)).getDrawable());
    assertTrue(((TextView) last.findViewById(R.id.weather_day_gust))
                   .getText()
                   .toString()
                   .contains(host.getString(R.string.weather_daily_gust, "15")));
    list.performItemClick(last, 15, list.getItemIdAtPosition(15));
    assertFalse(picker.isShowing());
    assertDaylight("06:15", "18:00");
    find(frame, label).performClick();
    AlertDialog reopened = (AlertDialog) ShadowDialog.getLatestDialog();
    assertTrue(reopened.getListView().isItemChecked(15));
    reopened.findViewById(R.id.weather_days_close).performClick();
    assertFalse(reopened.isShowing());
  }

  private void assertAsksAboutLastDay(double lat, double lon, double altitude)
  {
    find(frame, host.getString(R.string.weather_ask_day)).performClick();
    var intent = Shadows.shadowOf(host).getNextStartedActivity();
    assertEquals(app.organicmaps.mapagent.MapChatActivity.class.getName(), intent.getComponent().getClassName());
    assertEquals("forecast_point", intent.getStringExtra("source"));
    assertEquals(LocalDate.now(ZoneOffset.UTC).plusDays(15).toString(), intent.getStringExtra("forecast_date"));
    assertEquals(lat, intent.getDoubleExtra("lat", 0), 0);
    assertEquals(lon, intent.getDoubleExtra("lon", 0), 0);
    assertEquals(altitude, intent.getDoubleExtra("altitude", 0), 0);
    assertFalse(intent.getStringExtra("title").isEmpty());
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
      awaitText(host.getString(R.string.weather_hourly));
      assertDaylight("06:00", "18:00");
      assertNotNull(find(frame, host.getString(R.string.weather_source)));
      chooseLastDay(host.getString(R.string.weather_days, 16));
      assertNotNull(find(frame, host.getString(R.string.weather_day_range, "15", "25", "15")));
      assertNotNull(find(frame, "00:00"));
      assertNotNull(find(frame, "23:00"));
      assertAsksAboutLastDay(40, 116, Double.NaN);
      frame.findViewById(R.id.weather_close).performClick();
      host.getSupportFragmentManager().executePendingTransactions();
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
      assertNotNull(find(frame, host.getString(R.string.weather_track)));
      awaitText(host.getString(R.string.weather_offline_points, 3, 3));
      chooseLastDay(host.getString(R.string.weather_start) + " · " + host.getString(R.string.weather_days, 16));
      for (int label : new int[] {R.string.weather_start, R.string.weather_peak, R.string.weather_finish})
        assertNotNull(find(frame, host.getString(label)));
      find(frame, host.getString(R.string.weather_peak)).performClick();
      assertTrue(((RadioButton) find(frame, host.getString(R.string.weather_peak))).isChecked());
      find(frame, host.getString(R.string.weather_cache_track)).performClick();
      awaitText(host.getString(R.string.weather_hourly));
      jobs.verify(
          ()
              -> WeatherRefreshWorker.schedule(any(), argThat(points -> points.size() == 3), anyLong(), anyLong()),
          atLeastOnce());
      assertDaylight("06:15", "18:00");
      assertAsksAboutLastDay(40.05, 116, 810);
    }
  }

  @org.robolectric.annotation.Implements(Framework.class)
  public static class MapFramework
  {
    static double[] center;
    static Framework.MapPointsListener listener;
    @org.robolectric.annotation.Implementation
    protected static double[] nativeGetScreenRectCenter()
    {
      return center;
    }
    @org.robolectric.annotation.Implementation
    protected static String nativeGetAddress(double lat, double lon)
    {
      return lat == 40 ? "Valley" : "Summit";
    }
    @org.robolectric.annotation.Implementation
    protected static void nativeWatchMapPoints(double[] points, Framework.MapPointsListener callback)
    {
      listener = callback;
    }
  }

  @Test
  @Config(shadows = MapFramework.class)
  public void mapCenterStaysAtOpenedLocationUntilExplicitlyRetargeted() throws Exception
  {
    WeatherStore store = new WeatherStore(host);
    store.save(new Forecast.Point(40, 116, Double.NaN), forecast(), System.currentTimeMillis());
    store.save(new Forecast.Point(41, 117, Double.NaN), forecast(), System.currentTimeMillis());
    FrameLayout markers = new FrameLayout(host);
    markers.setId(R.id.forecast_map_markers);
    frame.addView(markers);
    try (var jobs = mockStatic(WeatherRefreshWorker.class))
    {
      MapFramework.center = new double[] {40, 116};
      host.getSupportFragmentManager().beginTransaction().add(frame.getId(), WeatherFragment.atMapCenter()).commitNow();
      awaitText(host.getString(R.string.weather_hourly));
      assertEquals(1, markers.getChildCount());
      MapFramework.center = new double[] {41, 117};
      MapFramework.listener.onPositions(new double[] {0.1, 0.2});
      assertTrue(((TextView) frame.findViewById(R.id.weather_place)).getText().toString().contains("Valley"));
      View retarget = frame.findViewById(R.id.weather_retarget);
      assertEquals(View.VISIBLE, retarget.getVisibility());
      retarget.performClick();
      awaitText(host.getString(R.string.weather_hourly));
      assertTrue(((TextView) frame.findViewById(R.id.weather_place)).getText().toString().contains("Summit"));
      assertEquals(View.GONE, retarget.getVisibility());
      var fm = host.getSupportFragmentManager();
      Fragment old = fm.findFragmentById(frame.getId());
      var state = fm.saveFragmentInstanceState(old);
      WeatherFragment restored = new WeatherFragment();
      restored.setArguments(old.requireArguments());
      restored.setInitialSavedState(state);
      fm.beginTransaction().replace(frame.getId(), restored).commitNow();
      awaitText(host.getString(R.string.weather_hourly));
      assertTrue(((TextView) frame.findViewById(R.id.weather_place)).getText().toString().contains("Summit"));
      assertEquals(1, markers.getChildCount());
      frame.findViewById(R.id.weather_close).performClick();
      host.getSupportFragmentManager().executePendingTransactions();
      assertEquals(0, markers.getChildCount());
    }
  }

  @Test
  public void returningToStartSharesOneWeatherChoice() throws Exception
  {
    Track track = mock(Track.class);
    when(track.getForecastPoints())
        .thenReturn(new double[] {40, 116, 100, 0, 40.1, 116, 650, 8000, 40.00004, 116, 100, 16000});
    when(track.getElevationActivePointDistance()).thenReturn(-1.0);
    new WeatherStore(host).save(new Forecast.Point(40, 116, 100), forecast(), System.currentTimeMillis());
    try (var jobs = mockStatic(WeatherRefreshWorker.class))
    {
      show(track);
      awaitText(host.getString(R.string.weather_hourly));
      assertTrue(((RadioButton) find(frame, host.getString(R.string.weather_round_trip))).isChecked());
      assertNull(find(frame, host.getString(R.string.weather_finish)));
      assertNotNull(find(frame, host.getString(R.string.weather_peak)));
    }
  }

  private void assertDaylight(String rise, String set)
  {
    ViewGroup metrics = frame.findViewById(R.id.weather_metrics);
    TextView sunriseLabel = find(metrics, host.getString(R.string.weather_sunrise_label));
    TextView sunsetLabel = find(metrics, host.getString(R.string.weather_sunset_label));
    assertNotNull(find((ViewGroup) sunriseLabel.getParent(), rise));
    assertNotNull(find((ViewGroup) sunsetLabel.getParent(), set));
  }

  @Test
  @Config(qualifiers = "zh-rCN-w360dp-h780dp-xhdpi")
  @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
  public void weatherSurfaceCoversNavigationInsetAndKeepsItsFiguresAboveIt() throws Exception
  {
    var json = new JSONObject(forecast().toString());
    JSONObject hourly = json.getJSONObject("hourly");
    for (String key :
         new String[] {"temperature_2m", "wind_gusts_10m", "precipitation_probability", "weather_code", "is_day"})
    {
      JSONArray values = hourly.getJSONArray(key);
      for (int i = 0; i < 24; ++i)
        values.put(i, switch(key) {
          case "temperature_2m" -> 14.3;
          case "wind_gusts_10m" -> 27;
          case "is_day" -> 1;
          default -> 0;
        });
    }
    json.getJSONObject("daily").getJSONArray("temperature_2m_min").put(0, 4);
    json.getJSONObject("daily").getJSONArray("temperature_2m_max").put(0, 15.7);
    new WeatherStore(host).save(new Forecast.Point(34.2641, 108.9564, Double.NaN), json, System.currentTimeMillis());
    MapObject place = mock(MapObject.class);
    when(place.getTitle()).thenReturn("西安");
    when(place.getLat()).thenReturn(34.2641);
    when(place.getLon()).thenReturn(108.9564);
    try (var jobs = mockStatic(WeatherRefreshWorker.class))
    {
      show(place);
      awaitText(host.getString(R.string.weather_hourly));
      View sheet = frame.findViewById(R.id.weather_sheet);
      View root = (View) sheet.getParent();
      int width = 720, height = 1480, nav = 48;
      var insets = new androidx.core.view.WindowInsetsCompat.Builder()
                       .setInsets(androidx.core.view.WindowInsetsCompat.Type.navigationBars(),
                                  androidx.core.graphics.Insets.of(0, 0, 0, nav))
                       .build();
      for (int i = 0; i < 2; ++i)
      {
        androidx.core.view.ViewCompat.dispatchApplyWindowInsets(root, insets);
        root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                     View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY));
        root.layout(0, 0, width, height);
      }
      assertEquals(0, root.getPaddingBottom());
      assertEquals(nav, sheet.getPaddingBottom());
      View navigation = root.findViewById(R.id.weather_navigation_surface);
      assertEquals(height - nav, navigation.getTop());
      assertEquals(height, navigation.getBottom());
      assertTrue(sheet.getBottom() >= root.getHeight());
      assertEquals("14.3 °C", ((TextView) root.findViewById(R.id.weather_temperature)).getText().toString());
      var image = android.graphics.Bitmap.createBitmap(width, height, android.graphics.Bitmap.Config.ARGB_8888);
      root.draw(new android.graphics.Canvas(image));
      assertEquals(host.getColor(R.color.weather_surface), image.getPixel(width - 1, height - 1));
      String dir = System.getenv("MAP_CHAT_SCREENSHOTS");
      if (dir != null)
        try (var out = new java.io.FileOutputStream(new java.io.File(dir, "weather.png")))
        {
          android.graphics.Bitmap crop =
              android.graphics.Bitmap.createBitmap(image, 0, sheet.getTop(), width, height - sheet.getTop());
          crop.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out);
        }
    }
  }

  @Test
  @Config(qualifiers = "zh-rCN-w360dp-h780dp-xhdpi")
  @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
  public void dailyDialogShowsComparableRowsAndMissingValues() throws Exception
  {
    JSONObject fixture = forecast();
    JSONObject d = fixture.getJSONObject("daily"), hours = fixture.getJSONObject("hourly");
    int[] codes = {2, 0, 3, 61, 95, 3, 0};
    for (int i = 0; i < codes.length; i++)
    {
      d.getJSONArray("weather_code").put(i, codes[i]);
      d.getJSONArray("temperature_2m_min").put(i, 4 - i);
      d.getJSONArray("temperature_2m_max").put(i, 16 - i);
      d.getJSONArray("precipitation_probability_max").put(i, i * 13);
      for (int h = i * 24; h < (i + 1) * 24; h++)
        hours.getJSONArray("wind_gusts_10m").put(h, h % 24 == 18 ? 18 + i * 3 : 9);
    }
    int missing = 15;
    d.getJSONArray("sunset").put(missing, 0);
    d.getJSONArray("temperature_2m_max").put(missing, JSONObject.NULL);
    d.getJSONArray("precipitation_probability_max").put(missing, JSONObject.NULL);
    for (int i = missing * 24; i < (missing + 1) * 24; i++)
      hours.getJSONArray("wind_gusts_10m").put(i, JSONObject.NULL);

    Forecast f = new Forecast(fixture, System.currentTimeMillis(), 16);
    long now = Instant.now().getEpochSecond();
    java.util.concurrent.atomic.AtomicReference<LocalDate> selection =
        new java.util.concurrent.atomic.AtomicReference<>();
    AlertDialog dialog = WeatherDayPicker.show(host, f, now, "华山 · 北峰", selection::set);
    assertNotNull(dialog);
    ListView list = dialog.getListView();
    assertEquals("华山 · 北峰", ((TextView) dialog.findViewById(R.id.weather_days_place)).getText().toString());
    View row = list.getAdapter().getView(0, null, list);
    assertNotNull(find(row, host.getString(R.string.weather_day_today)));
    assertTrue(((TextView) row.findViewById(R.id.weather_day_gust))
                   .getText()
                   .toString()
                   .contains(host.getString(R.string.weather_daily_gust, "18")));
    row = list.getAdapter().getView(1, row, list);
    assertNotNull(find(row, host.getString(R.string.weather_day_tomorrow)));
    row = list.getAdapter().getView(missing, row, list);
    assertNotNull(find(row, host.getString(R.string.weather_daily_low, "15")));
    assertEquals(View.GONE, row.findViewById(R.id.weather_day_details).getVisibility());

    Shadows.shadowOf(Looper.getMainLooper()).idle();
    assertEquals(list.getWidth() - list.getPaddingLeft() - list.getPaddingRight(), list.getChildAt(0).getWidth());
    String dir = System.getenv("MAP_CHAT_SCREENSHOTS");
    if (dir != null)
    {
      View decor = dialog.getWindow().getDecorView();
      var image = android.graphics.Bitmap.createBitmap(decor.getWidth(), decor.getHeight(),
                                                       android.graphics.Bitmap.Config.ARGB_8888);
      decor.draw(new android.graphics.Canvas(image));
      try (var out = new java.io.FileOutputStream(new java.io.File(dir, "daily-picker.png")))
      {
        image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out);
      }
    }
    list.performItemClick(row, missing, list.getItemIdAtPosition(missing));
    assertEquals(f.days[missing].date(), selection.get());
  }

  @Test
  @Config(qualifiers = "zh-rCN-w320dp-h600dp-night-xhdpi")
  public void narrowPickerSupportsLargeTypeAndShowsCacheTime() throws Exception
  {
    var config = new android.content.res.Configuration(host.getResources().getConfiguration());
    config.fontScale = 1.6f;
    var context = new android.view.ContextThemeWrapper(host, R.style.MwmTheme);
    context.applyOverrideConfiguration(config);
    long now = System.currentTimeMillis();
    Forecast f = new Forecast(forecast(), now - 2 * WeatherStore.FRESH, 16);
    AlertDialog picker = WeatherDayPicker.show(context, f, now / 1000, "华山", d -> {});
    assertNotNull(picker);
    assertEquals(View.VISIBLE, picker.findViewById(R.id.weather_days_cached).getVisibility());
    Shadows.shadowOf(Looper.getMainLooper()).idle();
    View row = picker.getListView().getChildAt(0);
    TextView date = row.findViewById(R.id.weather_day_date);
    TextView temperature = row.findViewById(R.id.weather_day_temperatures);
    assertTrue(date.getWidth() > 0 && temperature.getWidth() > 0);
    assertTrue(((TextView) row.findViewById(R.id.weather_day_gust)).getLineCount() > 0);
    picker.dismiss();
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
