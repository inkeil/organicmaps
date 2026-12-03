package app.organicmaps.weather;

import android.app.DatePickerDialog;
import android.app.TimePickerDialog;
import android.content.*;
import android.graphics.Typeface;
import android.location.Location;
import android.net.ConnectivityManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.text.SpannableString;
import android.text.method.LinkMovementMethod;
import android.text.style.URLSpan;
import android.view.*;
import android.widget.*;
import androidx.appcompat.app.AlertDialog;
import androidx.core.content.ContextCompat;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.fragment.app.*;
import app.organicmaps.R;
import app.organicmaps.mapagent.MapChatActivity;
import app.organicmaps.mapagent.MapToolContext;
import app.organicmaps.sdk.Framework;
import app.organicmaps.sdk.bookmarks.data.*;
import app.organicmaps.sdk.util.NetworkPolicy;
import app.organicmaps.util.WindowInsetUtils;
import app.organicmaps.widget.StackedButtonDialogFragment;
import com.google.android.material.bottomsheet.BottomSheetBehavior;
import java.io.IOException;
import java.text.NumberFormat;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;
import org.json.JSONException;

public final class WeatherFragment extends Fragment
{
  private final Handler handler = new Handler(Looper.getMainLooper());
  private final List<Forecast.Stop> stops = new ArrayList<>();
  private final List<Forecast.Point> offlinePoints = new ArrayList<>();
  private final Map<String, Forecast> data = new HashMap<>();
  private View root;
  private LinearLayout panel;
  private TextView heading;
  private Button retarget;
  private AlertDialog dayPicker;
  private boolean reopenDayPicker;
  private ForecastMarkers markers;
  private WeatherStore store;
  private ExecutorService io;
  private Future<?> task;
  private boolean track, relation, roundTrip, mapCenter, watchTrack, loading, unavailable, policyPending, firstOpen;
  private String title;
  private int selectedLabel;
  private long departure;
  private int minutes, generation, ink, surface;
  private double length;
  private final Runnable reload = () -> load(false);
  private final BroadcastReceiver connectivity = new BroadcastReceiver() {
    @Override
    public void onReceive(Context context, Intent intent)
    {
      if (!policyPending && !isInitialStickyBroadcast())
      {
        handler.removeCallbacks(reload);
        handler.postDelayed(reload, 700);
      }
    }
  };

  private static final NetworkPolicy.DialogPresenter NETWORK = new NetworkPolicy.DialogPresenter() {
    public void showDialogIfNeeded(FragmentManager fm, NetworkPolicy.NetworkPolicyListener listener,
                                   NetworkPolicy policy, boolean isToday)
    {
      StackedButtonDialogFragment.showDialogIfNeeded(fm, listener, policy, isToday);
    }

    public void showDialog(FragmentManager fm, NetworkPolicy.NetworkPolicyListener listener)
    {
      StackedButtonDialogFragment.showDialog(fm, listener);
    }
  };

  public static WeatherFragment atMapCenter()
  {
    double[] center = Framework.nativeGetScreenRectCenter();
    Bundle args = new Bundle();
    args.putBoolean("mapCenter", true);
    args.putDoubleArray("point", center);
    args.putString("title", Framework.nativeGetAddress(center[0], center[1]));
    return create(args);
  }

  public static WeatherFragment forPlace(MapObject object)
  {
    Bundle args = new Bundle();
    args.putString("title", object.getTitle());
    if (object instanceof Track selected)
    {
      // Capture a small snapshot before closing the place page releases the native track selection.
      double[] samples = offlineSamples(selected);
      ElevationInfo profile = samples.length >= 12 ? selected.getElevationInfo() : null;
      args.putDoubleArray("samples", samples);
      args.putBoolean("relation", selected.isRelationTrack());
      double distance = profile == null ? -1 : selected.getElevationActivePointDistance();
      if (distance >= 0 && distance <= samples[11])
      {
        double[] xy = selected.getElevationActivePointCoordinates();
        args.putDoubleArray("cursor", new double[] {xy[0], xy[1], altitudeAt(profile, distance), distance});
      }
    }
    else
      args.putDoubleArray("point", new double[] {object.getLat(), object.getLon()});
    return create(args);
  }

  private static WeatherFragment create(Bundle args)
  {
    WeatherFragment fragment = new WeatherFragment();
    fragment.setArguments(args);
    return fragment;
  }

  @Override
  public View onCreateView(LayoutInflater inflater, ViewGroup container, Bundle saved)
  {
    Bundle args = requireArguments();
    store = new WeatherStore(requireContext());
    io = Executors.newSingleThreadExecutor();
    root = inflater.inflate(R.layout.weather_sheet, container, false);
    panel = root.findViewById(R.id.weather_content);
    heading = root.findViewById(R.id.weather_heading);
    retarget = root.findViewById(R.id.weather_retarget);
    retarget.setOnClickListener(v -> {
      double[] xy = Framework.nativeGetScreenRectCenter();
      title = Framework.nativeGetAddress(xy[0], xy[1]);
      setPlace(xy);
      departure = 0;
      retarget.setVisibility(View.GONE);
      load(true);
    });
    root.findViewById(R.id.weather_close).setOnClickListener(v -> close());
    markers = new ForecastMarkers(requireActivity().findViewById(R.id.forecast_map_markers), this::onViewportChanged);
    ink = ContextCompat.getColor(requireContext(), R.color.weather_ink);
    surface = ContextCompat.getColor(requireContext(), R.color.weather_surface);
    View sheet = root.findViewById(R.id.weather_sheet);
    BottomSheetBehavior<View> behavior = BottomSheetBehavior.from(sheet);
    behavior.setGestureInsetBottomIgnored(true);
    root.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
      if (b - t != ob - ot)
        updatePeek(behavior, sheet);
    });
    behavior.addBottomSheetCallback(new BottomSheetBehavior.BottomSheetCallback() {
      @Override
      public void onStateChanged(View v, int state)
      {
        if (state == BottomSheetBehavior.STATE_HIDDEN)
          close();
      }
      @Override
      public void onSlide(View v, float offset)
      {}
    });
    ViewCompat.setOnApplyWindowInsetsListener(root, (v, insets) -> {
      Insets safe = insets.getInsets(WindowInsetUtils.TYPE_SAFE_DRAWING);
      // Extend the sheet surface behind the system bar. Only its content needs the bottom inset.
      v.setPadding(0, safe.top, 0, 0);
      sheet.setPadding(safe.left, 0, safe.right, safe.bottom);
      View navigation = v.findViewById(R.id.weather_navigation_surface);
      ViewGroup.LayoutParams params = navigation.getLayoutParams();
      if (params.height != safe.bottom)
      {
        params.height = safe.bottom;
        navigation.setLayoutParams(params);
      }
      updatePeek(behavior, sheet);
      return insets;
    });
    title = saved == null ? args.getString("title") : saved.getString("title");
    mapCenter = args.getBoolean("mapCenter");
    track = args.containsKey("samples");
    relation = args.getBoolean("relation");
    firstOpen = saved == null;
    if (saved != null)
    {
      reopenDayPicker = saved.getBoolean("dayPickerOpen");
      selectedLabel = saved.getInt("selected");
      watchTrack = saved.getBoolean("watchTrack");
      departure = saved.getLong("departure");
      minutes = saved.getInt("minutes");
    }
    if (track)
      prepareTrack(args.getDoubleArray("samples"), args.getDoubleArray("cursor"));
    else
      setPlace((saved != null && saved.containsKey("point") ? saved : args).getDoubleArray("point"));
    if (track && departure == 0)
      departure = Instant.now().getEpochSecond();
    render();
    if (firstOpen && track && !stops.isEmpty())
      centerOn(selectedStop());
    return root;
  }

  private void updatePeek(BottomSheetBehavior<View> behavior, View sheet)
  {
    int available = root.getHeight() - root.getPaddingTop() - sheet.getPaddingBottom();
    if (available > 0)
      behavior.setPeekHeight(Math.min(dp(292), available / 2) + sheet.getPaddingBottom());
  }

  private void close()
  {
    FragmentManager fm = getParentFragmentManager();
    if (!fm.isStateSaved() && !isRemoving())
      fm.beginTransaction().remove(this).commit();
  }

  private void setPlace(double[] xy)
  {
    Forecast.Point point = new Forecast.Point(xy[0], xy[1], Double.NaN);
    stops.clear();
    stops.add(new Forecast.Stop(R.string.weather_title_point, point, 0));
    offlinePoints.clear();
    offlinePoints.add(point);
    data.clear();
  }

  private void onViewportChanged()
  {
    if (!mapCenter || stops.isEmpty())
      return;
    double[] xy = Framework.nativeGetScreenRectCenter();
    Forecast.Point p = stops.get(0).point();
    float[] distance = new float[1];
    Location.distanceBetween(p.lat(), p.lon(), xy[0], xy[1], distance);
    retarget.setVisibility(distance[0] >= 100 ? View.VISIBLE : View.GONE);
  }

  private void centerOn(Forecast.Stop stop)
  {
    if (requireActivity().findViewById(R.id.forecast_map_markers) != null)
      Framework.nativeSetViewportCenter(stop.point().lat(), stop.point().lon(), Framework.nativeGetDrawScale());
  }

  private void prepareTrack(double[] samples, double[] cursor)
  {
    stops.clear();
    offlinePoints.clear();
    if (samples.length < 12)
      return;
    length = samples[11];
    float[] endpointDistance = new float[1];
    Location.distanceBetween(samples[0], samples[1], samples[8], samples[9], endpointDistance);
    roundTrip = endpointDistance[0] <= 30;
    int[] labels = {R.string.weather_start, R.string.weather_peak, R.string.weather_finish};
    for (int i = 0; i + 3 < samples.length; i += 4)
    {
      if (!Double.isFinite(samples[i + 3]))
        continue;
      Forecast.Point p = new Forecast.Point(samples[i], samples[i + 1], samples[i + 2]);
      offlinePoints.add(p);
      if (i < 12)
        stops.add(new Forecast.Stop(labels[i / 4], p, samples[i + 3]));
    }
    if (cursor != null)
      stops.add(
          new Forecast.Stop(R.string.weather_cursor, new Forecast.Point(cursor[0], cursor[1], cursor[2]), cursor[3]));
  }

  static double[] offlineSamples(Track track)
  {
    double[] samples = track.getForecastPoints();
    if (samples.length > 12)
    {
      var profile = track.getElevationInfo();
      for (int i = 12; i + 3 < samples.length; i += 4)
        samples[i + 2] = altitudeAt(profile, samples[i + 3]);
    }
    return samples;
  }

  private static double altitudeAt(ElevationInfo profile, double distance)
  {
    double altitude = Double.NaN;
    if (profile != null)
    {
      List<ElevationInfo.Point> points = profile.getPoints();
      int lo = 0, hi = points.size();
      while (lo < hi)
      {
        int mid = (lo + hi) >>> 1;
        if (points.get(mid).getDistance() < distance)
          lo = mid + 1;
        else
          hi = mid;
      }
      if (lo < points.size())
      {
        ElevationInfo.Point b = points.get(lo);
        ElevationInfo.Point a = points.get(Math.max(0, lo - 1));
        double span = b.getDistance() - a.getDistance();
        altitude = span > 0
                     ? a.getAltitude() + (b.getAltitude() - a.getAltitude()) * (distance - a.getDistance()) / span
                     : b.getAltitude();
      }
    }
    return altitude;
  }

  @Override
  public void onStart()
  {
    super.onStart();
    ContextCompat.registerReceiver(requireContext(), connectivity,
                                   new IntentFilter(ConnectivityManager.CONNECTIVITY_ACTION),
                                   ContextCompat.RECEIVER_NOT_EXPORTED);
    load(firstOpen);
    firstOpen = false;
  }

  @Override
  public void onStop()
  {
    requireContext().unregisterReceiver(connectivity);
    cancelLoad();
    markers.clear();
    super.onStop();
  }

  private void cancelLoad()
  {
    ++generation;
    loading = false;
    policyPending = false;
    handler.removeCallbacks(reload);
    if (task != null)
      task.cancel(true);
  }

  @Override
  public void onSaveInstanceState(Bundle b)
  {
    super.onSaveInstanceState(b);
    b.putString("title", title);
    b.putInt("selected", selectedLabel);
    b.putBoolean("watchTrack", watchTrack);
    b.putBoolean("dayPickerOpen", reopenDayPicker || dayPicker != null && dayPicker.isShowing());
    if (!track && !stops.isEmpty())
    {
      Forecast.Point p = stops.get(0).point();
      b.putDoubleArray("point", new double[] {p.lat(), p.lon()});
    }
    b.putLong("departure", departure);
    b.putInt("minutes", minutes);
  }

  @Override
  public void onDestroyView()
  {
    cancelLoad();
    if (dayPicker != null)
    {
      dayPicker.dismiss();
      dayPicker = null;
    }
    io.shutdownNow();
    markers.clear();
    if (mapCenter)
      setMapWeatherIcon(null);
    stops.clear();
    data.clear();
    root = null;
    super.onDestroyView();
  }

  private List<Forecast.Stop> displayed()
  {
    // Arrival-time forecasts can differ even at identical coordinates.
    if (!roundTrip || minutes > 0)
      return stops;
    List<Forecast.Stop> result = new ArrayList<>();
    for (Forecast.Stop stop : stops)
    {
      if (stop.label() == R.string.weather_start)
        result.add(new Forecast.Stop(R.string.weather_round_trip, stop.point(), stop.distance()));
      else if (stop.label() != R.string.weather_finish)
        result.add(stop);
    }
    return result;
  }

  private Forecast.Stop selectedStop()
  {
    List<Forecast.Stop> choices = displayed();
    for (Forecast.Stop stop : choices)
      if (stop.label() == selectedLabel)
        return stop;
    return choices.get(0);
  }

  private Map<String, Forecast> read(List<Forecast.Point> points)
  {
    Map<String, Forecast> found = new HashMap<>();
    for (Forecast.Point p : points)
      if (!found.containsKey(p.key()))
      {
        Forecast forecast = store.read(p);
        if (forecast != null)
          found.put(p.key(), forecast);
      }
    return found;
  }

  private void load(boolean explicit)
  {
    if (stops.isEmpty() || root == null)
      return;
    cancelLoad();
    handler.postDelayed(reload, WeatherStore.FRESH);
    final int request = generation;

    loading = true;
    unavailable = false;
    Forecast.Point selected = selectedStop().point();
    List<Forecast.Point> primary = watchTrack ? new ArrayList<>(offlinePoints) : List.of(selected);
    List<Forecast.Point> points = new ArrayList<>(primary);
    if (!points.contains(selected))
      points.add(selected);
    List<Forecast.Point> diskPoints = new ArrayList<>(offlinePoints);
    if (!diskPoints.contains(selected))
      diskPoints.add(selected);
    Context app = requireContext().getApplicationContext();
    render();
    task = io.submit(() -> {
      Map<String, Forecast> cached = read(diskPoints);
      handler.post(() -> {
        if (generation != request || root == null)
          return;
        data.clear();
        data.putAll(cached);
        boolean fresh = points.stream().allMatch(p -> WeatherStore.isFresh(data.get(p.key())));
        if (explicit && fresh && !watchTrack)
          WeatherRefreshWorker.schedule(app, primary, System.currentTimeMillis() + WeatherRefreshWorker.WATCH,
                                        WeatherStore.FRESH);
        if (fresh)
        {
          loading = false;
          render();
          return;
        }
        render();
        policyPending = true;
        NetworkPolicy.NetworkPolicyListener onPolicy = policy ->
        {
          if (generation != request || root == null)
            return;
          policyPending = false;
          if (!policy.canUseNetwork())
          {
            if (explicit && !watchTrack)
              WeatherRefreshWorker.schedule(app, primary, System.currentTimeMillis() + WeatherRefreshWorker.WATCH, 0);
            loading = false;
            unavailable = true;
            render();
            return;
          }
          task = io.submit(() -> {
            boolean failed = false;
            try
            {
              store.refresh(points);
            }
            catch (IOException | JSONException | DateTimeException e)
            {
              failed = true;
            }
            Map<String, Forecast> loaded = read(diskPoints);
            final boolean error = failed;
            handler.post(() -> {
              if (generation != request || root == null)
                return;
              data.clear();
              data.putAll(loaded);
              loading = false;
              unavailable = error;
              render();
              if (explicit && !watchTrack)
                WeatherRefreshWorker.schedule(app, primary, System.currentTimeMillis() + WeatherRefreshWorker.WATCH,
                                              error ? 0 : WeatherStore.FRESH);
            });
          });
        };
        if (explicit)
          NetworkPolicy.checkNetworkPolicy(NETWORK, getParentFragmentManager(), onPolicy, true);
        else
          onPolicy.onResult(new NetworkPolicy(NetworkPolicy.getCurrentNetworkUsageStatus()));
      });
    });
  }

  private void render()
  {
    if (root == null)
      return;
    panel.removeAllViews();
    String context = getString(track       ? R.string.weather_track
                               : mapCenter ? R.string.weather_map_center
                                           : R.string.weather_here);
    heading.setText(context);
    TextView place = root.findViewById(R.id.weather_place);
    if (stops.isEmpty())
    {
      place.setVisibility(View.GONE);
      panel.addView(text(getString(R.string.weather_unknown), 15, false));
      return;
    }
    Forecast.Stop stop = selectedStop();
    String location = title;
    if (location == null || location.trim().isEmpty())
      location = String.format(Locale.getDefault(), "%.4f°, %.4f°", stop.point().lat(), stop.point().lon());
    place.setVisibility(View.VISIBLE);
    place.setText(location);
    if (track)
      addStopPicker(stop);
    ZoneId zone = zone();
    long now = Instant.now().getEpochSecond();
    Forecast start = data.get(stops.get(0).point().key());
    if (!track && start != null && departure != 0 && !start.localDate(departure).isAfter(start.localDate(now)))
      departure = 0;
    long viewTime = departure == 0 ? now : departure;
    if (loading && data.get(stop.point().key()) == null)
      panel.addView(text(getString(R.string.weather_loading), 14, false));
    if (unavailable)
    {
      panel.addView(
          text(getString(data.containsKey(stop.point().key()) ? R.string.weather_cached : R.string.weather_no_cache),
               14, false));
      panel.addView(button(getString(R.string.downloader_retry), () -> load(true)));
    }
    Forecast shown = renderStop(stop, viewTime);
    Forecast calendar = start == null ? shown : start;
    if (calendar != null)
      addDayPicker(panel, calendar, viewTime, track ? (start == null ? stop.label() : R.string.weather_start) : 0,
                   location, day -> {
                     departure = !track && day.equals(calendar.localDate(Instant.now().getEpochSecond()))
                                   ? 0
                                   : onDate(viewTime, day, calendar.zone);
                     render();
                   });
    long stopTime = track ? Forecast.arrival(departure, minutes, stop.distance(), length) : viewTime;
    Forecast.Day selectedDay = shown == null ? null : shown.dayAt(stopTime);
    if (selectedDay != null)
    {
      String pointName = track ? location + " · " + getString(stop.label()) : location;
      Button ask = button(getString(R.string.weather_ask_day), () -> {
        var p = stop.point();
        var scope = MapToolContext.weather(pointName, p.lat(), p.lon(), p.altitude(), selectedDay.date());
        startActivity(new Intent(requireContext(), MapChatActivity.class).putExtras(scope.bundle()));
      });
      ask.setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_map_chat, 0, 0, 0);
      ask.setCompoundDrawablePadding(dp(8));
      androidx.core.widget.TextViewCompat.setCompoundDrawableTintList(
          ask, android.content.res.ColorStateList.valueOf(ask.getCurrentTextColor()));
      panel.addView(ask);
    }
    if (track)
    {
      panel.addView(
          button(getString(minutes == 0 ? R.string.weather_time : R.string.weather_depart, stamp(departure, zone)),
                 this::pickDate));
      if (!relation)
        panel.addView(button(
            minutes == 0 ? getString(R.string.weather_same) : getString(R.string.weather_duration, durationText()),
            this::pickDuration));
      panel.addView(button(getString(R.string.weather_cache_track), () -> {
        watchTrack = true;
        // Queue the trip before starting I/O so dismissing the sheet cannot cancel the offline request.
        WeatherRefreshWorker.schedule(requireContext().getApplicationContext(), offlinePoints,
                                      System.currentTimeMillis() + WeatherRefreshWorker.WATCH,
                                      TimeUnit.MINUTES.toMillis(1));
        load(true);
      }));
      long total = offlinePoints.stream().map(Forecast.Point::key).distinct().count();
      long saved = offlinePoints.stream()
                       .map(Forecast.Point::key)
                       .distinct()
                       .map(data::get)
                       .filter(f -> f != null && f.indexAt(now) >= 0)
                       .count();
      panel.addView(text(getString(R.string.weather_offline_points, saved, total), 14, false));
    }
    if (shown != null)
    {
      if (selectedDay != null)
        addHourly(panel, shown, selectedDay);
      panel.addView(text(getString(R.string.weather_updated, stamp(shown.fetched / 1000, shown.zone)), 13, false));
    }
    addSource();
  }

  private void addStopPicker(Forecast.Stop selected)
  {
    HorizontalScrollView scroll = new HorizontalScrollView(requireContext());
    RadioGroup group = new RadioGroup(requireContext());
    group.setOrientation(LinearLayout.HORIZONTAL);
    for (Forecast.Stop stop : displayed())
    {
      RadioButton b = new RadioButton(requireContext());
      b.setText(stop.label());
      b.setChecked(stop.equals(selected));
      b.setOnClickListener(v -> {
        selectedLabel = stop.label();
        centerOn(stop);
        BottomSheetBehavior.from(root.findViewById(R.id.weather_sheet)).setState(BottomSheetBehavior.STATE_COLLAPSED);
        load(true);
      });
      group.addView(b);
    }
    scroll.addView(group);
    panel.addView(scroll);
    scroll.post(() -> {
      View checked = group.findViewById(group.getCheckedRadioButtonId());
      if (checked != null)
        scroll.scrollTo(checked.getLeft() - (scroll.getWidth() - checked.getWidth()) / 2, 0);
    });
  }

  private Forecast renderStop(Forecast.Stop stop, long viewTime)
  {
    long time = !track ? viewTime : Forecast.arrival(departure, minutes, stop.distance(), length);
    Forecast forecast = data.get(stop.point().key());
    String name = getString(stop.label());
    String reference = "";
    if (forecast == null && stop.label() == R.string.weather_cursor)
    {
      // Never substitute a distant valley for a summit just because its forecast is cached.
      float nearest = 3000.0f;
      float[] meters = new float[1];
      for (Forecast.Point candidate : offlinePoints)
      {
        Forecast f = data.get(candidate.key());
        if (f == null || f.indexAt(time) < 0
            || Double.isFinite(stop.point().altitude())
                   && (!Double.isFinite(candidate.altitude())
                       || Math.abs(candidate.altitude() - stop.point().altitude()) > 120))
          continue;
        Location.distanceBetween(candidate.lat(), candidate.lon(), stop.point().lat(), stop.point().lon(), meters);
        if (meters[0] < nearest)
        {
          nearest = meters[0];
          forecast = f;
        }
      }
      if (forecast != null)
        reference = getString(R.string.weather_nearby, number(nearest / 1000.0));
    }
    int index = forecast == null ? -1 : forecast.indexAt(time);
    Forecast.Hour hour = index < 0 ? null : forecast.hours[index];
    markers.show(stop.point(),
                 new WeatherSymbol(hour == null ? -1 : hour.code(), hour == null || hour.daylight(), ink, surface),
                 name, surface);
    if (mapCenter)
      setMapWeatherIcon(departure == 0 ? hour : null);
    if (forecast == null)
      return null;
    if (!reference.isEmpty())
      panel.addView(text(reference, 14, false));
    if (hour == null)
    {
      panel.addView(text(getString(R.string.weather_outside), 15, true));
      panel.addView(text(daylight(forecast, time), 14, false));
    }
    else
      addOverview(hour, forecast, time);
    return forecast;
  }

  private void setMapWeatherIcon(Forecast.Hour hour)
  {
    ImageView button = requireActivity().findViewById(R.id.weather_button);
    if (button == null)
      return;
    if (hour == null)
      button.setImageResource(R.drawable.ic_weather);
    else
      button.setImageDrawable(new WeatherSymbol(hour, ink, surface));
  }

  private void addOverview(Forecast.Hour hour, Forecast forecast, long time)
  {
    View card = getLayoutInflater().inflate(R.layout.weather_overview, panel, false);
    ((ImageView) card.findViewById(R.id.weather_overview_symbol))
        .setImageDrawable(new WeatherSymbol(hour, ink, surface));
    ((TextView) card.findViewById(R.id.weather_temperature)).setText(number(hour.temperature()) + " °C");
    ((TextView) card.findViewById(R.id.weather_condition)).setText(WeatherSymbol.label(hour.code()));
    TextView range = card.findViewById(R.id.weather_range);
    Forecast.Day day = forecast.dayAt(time);
    if (day != null)
      range.setText(daySummary(day));
    else
      range.setVisibility(View.GONE);
    GridLayout metrics = card.findViewById(R.id.weather_metrics);
    var config = getResources().getConfiguration();
    metrics.setColumnCount(config.screenWidthDp >= 350 && config.fontScale <= 1.15f ? 4 : 2);
    addMetric(metrics, R.string.weather_rain_probability, number(hour.rain()) + "%");
    addMetric(metrics, R.string.weather_wind_gust, number(hour.gust()) + " km/h");
    addMetric(metrics, R.string.weather_sunrise_label, clock(day == null ? 0 : day.rise(), forecast.zone));
    addMetric(metrics, R.string.weather_sunset_label, clock(day == null ? 0 : day.set(), forecast.zone));
    String when = stamp(time, forecast.zone);
    ((TextView) card.findViewById(R.id.weather_valid_time))
        .setText(getString(track && minutes > 0 ? R.string.weather_eta : R.string.weather_time, when));
    panel.addView(card);
  }

  private void addMetric(GridLayout grid, int label, String value)
  {
    LinearLayout cell = column();
    cell.addView(text(getString(label), 13, false));
    cell.addView(text(value, 15, true));
    GridLayout.LayoutParams params = new GridLayout.LayoutParams();
    params.width = 0;
    params.columnSpec = GridLayout.spec(GridLayout.UNDEFINED, GridLayout.FILL, 1f);
    grid.addView(cell, params);
  }

  private void addSource()
  {
    TextView source = text("", 13, false);
    SpannableString link = new SpannableString(getString(R.string.weather_source));
    link.setSpan(new URLSpan("https://open-meteo.com/"), 0, link.length(), 0);
    source.setText(link);
    source.setMovementMethod(LinkMovementMethod.getInstance());
    panel.addView(source);
  }

  private ZoneId zone()
  {
    Forecast start = stops.isEmpty() ? null : data.get(stops.get(0).point().key());
    return start == null ? ZoneId.systemDefault() : start.zone;
  }

  private static long onDate(long time, LocalDate day, ZoneId zone)
  {
    LocalTime wallTime = Instant.ofEpochSecond(time).atZone(zone).toLocalTime();
    return day.atTime(wallTime).atZone(zone).toEpochSecond();
  }

  private String daySummary(Forecast.Day day)
  {
    return getString(R.string.weather_day_range, number(day.low()), number(day.high()), number(day.rain()));
  }

  private void addDayPicker(LinearLayout parent, Forecast forecast, long time, int stopLabel, String location,
                            Consumer<LocalDate> selectDay)
  {
    int count = forecast.availableDays(Instant.now().getEpochSecond()).size();
    if (count == 0)
      return;
    String title = getString(R.string.weather_days, count);
    String place = stopLabel == 0 ? location : location + " · " + getString(stopLabel);
    Runnable open = () ->
    {
      if (dayPicker == null || !dayPicker.isShowing())
        dayPicker = WeatherDayPicker.show(requireContext(), forecast, time, place, selectDay);
    };
    Button pick = button(stopLabel == 0 ? title : getString(stopLabel) + " · " + title, open);
    if (reopenDayPicker)
    {
      reopenDayPicker = false;
      open.run();
    }
    pick.setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, R.drawable.ic_chevron_right_thin, 0);
    androidx.core.widget.TextViewCompat.setCompoundDrawableTintList(
        pick, android.content.res.ColorStateList.valueOf(pick.getCurrentTextColor()));
    parent.addView(pick);
  }

  private String daylight(Forecast f, long time)
  {
    Forecast.Day sun = f.dayAt(time);
    return getString(R.string.weather_sun, clock(sun == null ? 0 : sun.rise(), f.zone),
                     clock(sun == null ? 0 : sun.set(), f.zone));
  }

  private void addHourly(LinearLayout parent, Forecast f, Forecast.Day day)
  {
    int current = f.indexAt(Instant.now().getEpochSecond());
    int from = Math.max(day.firstHour(), current);
    if (from >= day.endHour())
      return;
    parent.addView(text(getString(R.string.weather_hourly), 15, true));
    HorizontalScrollView scroll = new HorizontalScrollView(requireContext());
    scroll.setHorizontalScrollBarEnabled(false);
    LinearLayout hours = new LinearLayout(requireContext());
    for (int i = from; i < day.endHour(); ++i)
    {
      Forecast.Hour h = f.hours[i];
      LinearLayout cell = column();
      cell.setGravity(Gravity.CENTER);
      cell.setPadding(dp(6), dp(4), dp(6), dp(4));
      cell.setBackgroundResource(R.drawable.weather_card_bg);
      cell.addView(text(clock(h.time(), f.zone), 14, false));
      cell.addView(icon(h), dp(28), dp(28));
      cell.addView(text(number(h.temperature()) + "°", 16, true));
      cell.addView(text(number(h.rain()) + "%", 13, false));
      cell.setContentDescription(stamp(h.time(), f.zone) + " · " + summary(h));
      cell.setOnClickListener(v
                              -> new AlertDialog.Builder(requireContext())
                                     .setTitle(stamp(h.time(), f.zone))
                                     .setMessage(summary(h) + "\n" + daylight(f, h.time()))
                                     .setPositiveButton(android.R.string.ok, null)
                                     .show());
      LinearLayout.LayoutParams slot =
          new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
      slot.setMarginEnd(dp(6));
      hours.addView(cell, slot);
    }
    scroll.addView(hours);
    parent.addView(scroll);
  }

  private String summary(Forecast.Hour h)
  {
    return getString(R.string.weather_summary, getString(WeatherSymbol.label(h.code())), number(h.temperature()),
                     number(h.rain()), number(h.gust()));
  }

  private ImageView icon(Forecast.Hour h)
  {
    ImageView v = new ImageView(requireContext());
    v.setImageDrawable(new WeatherSymbol(h, ink, surface));
    return v;
  }

  private void pickDate()
  {
    ZoneId tz = zone();
    ZonedDateTime current = Instant.ofEpochSecond(departure).atZone(tz);
    DatePickerDialog picker = new DatePickerDialog(
        requireContext(),
        (view, y, m, d)
            -> new TimePickerDialog(requireContext(),
                                    (v, h, min)
                                        -> {
                                      departure = LocalDateTime.of(y, m + 1, d, h, min).atZone(tz).toEpochSecond();
                                      render();
                                    },
                                    current.getHour(), current.getMinute(), true)
                   .show(),
        current.getYear(), current.getMonthValue() - 1, current.getDayOfMonth());
    Forecast f = data.get(stops.get(0).point().key());
    List<Forecast.Day> days = f == null ? List.of() : f.availableDays(Instant.now().getEpochSecond());
    if (!days.isEmpty())
    {
      ZoneId device = ZoneId.systemDefault();
      picker.getDatePicker().setMinDate(days.get(0).date().atStartOfDay(device).toInstant().toEpochMilli());
      picker.getDatePicker().setMaxDate(
          days.get(days.size() - 1).date().plusDays(1).atStartOfDay(device).toInstant().toEpochMilli() - 1);
    }
    picker.show();
  }

  private String durationText()
  {
    NumberFormat f = NumberFormat.getNumberInstance();
    f.setMaximumFractionDigits(2);
    f.setGroupingUsed(false);
    return f.format(minutes / 60.0);
  }

  private void pickDuration()
  {
    EditText field = new EditText(requireContext());
    field.setSingleLine();
    field.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
    field.setText(durationText());
    field.selectAll();
    AlertDialog dialog = new AlertDialog.Builder(requireContext())
                             .setTitle(R.string.weather_duration_hint)
                             .setView(field)
                             .setPositiveButton(android.R.string.ok, null)
                             .setNegativeButton(android.R.string.cancel, null)
                             .create();
    dialog.setOnShowListener(v -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(unused -> {
      String value = field.getText().toString().trim();
      try
      {
        java.text.ParsePosition pos = new java.text.ParsePosition(0);
        Number parsed = NumberFormat.getNumberInstance().parse(value, pos);
        if (parsed == null || pos.getIndex() != value.length())
          throw new NumberFormatException();
        double hours = parsed.doubleValue();
        if (!Double.isFinite(hours) || hours < 0 || hours > WeatherStore.FORECAST_DAYS * 24)
          throw new NumberFormatException();
        minutes = (int) Math.round(hours * 60);
        dialog.dismiss();
        render();
      }
      catch (NumberFormatException e)
      {
        field.setError(getString(R.string.weather_duration_error, WeatherStore.FORECAST_DAYS * 24));
      }
    }));
    dialog.show();
  }

  private static String clock(long epoch, ZoneId zone)
  {
    return epoch == 0 ? "—" : DateTimeFormatter.ofPattern("HH:mm").withZone(zone).format(Instant.ofEpochSecond(epoch));
  }

  static String stamp(long epoch, ZoneId zone)
  {
    return DateTimeFormatter.ofPattern("MM-dd HH:mm z", Locale.getDefault())
        .withZone(zone)
        .format(Instant.ofEpochSecond(epoch));
  }

  private static String number(double n)
  {
    if (!Double.isFinite(n))
      return "—";
    NumberFormat f = NumberFormat.getNumberInstance();
    f.setMaximumFractionDigits(1);
    return f.format(n);
  }

  private int dp(int n)
  {
    return Math.round(n * getResources().getDisplayMetrics().density);
  }
  private LinearLayout column()
  {
    LinearLayout v = new LinearLayout(requireContext());
    v.setOrientation(LinearLayout.VERTICAL);
    return v;
  }
  private TextView text(String s, int size, boolean bold)
  {
    TextView v = new TextView(requireContext());
    v.setText(s);
    v.setTextSize(size);
    v.setTextColor(ContextCompat.getColor(requireContext(), bold ? R.color.weather_ink : R.color.weather_muted));
    v.setPadding(dp(4), dp(3), dp(4), dp(3));
    if (bold)
      v.setTypeface(v.getTypeface(), Typeface.BOLD);
    return v;
  }
  private Button button(String s, Runnable action)
  {
    Button b = new Button(requireContext(), null, android.R.attr.borderlessButtonStyle);
    b.setAllCaps(false);
    b.setText(s);
    b.setTextSize(16);
    b.setTextColor(ContextCompat.getColor(requireContext(), R.color.weather_accent));
    b.setMinHeight(dp(48));
    b.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
    b.setOnClickListener(v -> action.run());
    return b;
  }
}
