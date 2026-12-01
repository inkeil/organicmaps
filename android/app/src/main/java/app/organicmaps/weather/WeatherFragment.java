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
import android.util.TypedValue;
import android.view.*;
import android.widget.*;
import androidx.appcompat.app.AlertDialog;
import androidx.core.content.ContextCompat;
import androidx.fragment.app.*;
import androidx.lifecycle.ViewModelProvider;
import app.organicmaps.R;
import app.organicmaps.sdk.bookmarks.data.*;
import app.organicmaps.sdk.util.NetworkPolicy;
import app.organicmaps.widget.StackedButtonDialogFragment;
import app.organicmaps.widget.placepage.PlacePageViewModel;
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
  private Forecast.Point place;
  private final Map<String, Forecast> data = new HashMap<>();
  private LinearLayout root, panel;
  private Button toggle;
  private ForecastMarkers markers;
  private WeatherStore store;
  private ExecutorService io;
  private Future<?> task;
  private Track track;
  private ElevationInfo profile;
  private Forecast.Stop cursor;
  private String selection = "";
  private boolean open, loading, unavailable, policyPending;
  private long departure;
  private int minutes, generation, ink, surface;
  private double length;
  private final Runnable loadAfterDrag = () -> load(false);
  private final BroadcastReceiver connectivity = new BroadcastReceiver() {
    @Override
    public void onReceive(Context context, Intent intent)
    {
      if (open && !policyPending && !isInitialStickyBroadcast())
      {
        handler.removeCallbacks(loadAfterDrag);
        handler.postDelayed(loadAfterDrag, 700);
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

  @Override
  public View onCreateView(LayoutInflater inflater, ViewGroup container, Bundle saved)
  {
    Context ctx = requireContext();
    store = new WeatherStore(ctx);
    io = Executors.newSingleThreadExecutor();
    root = column();
    root.setPadding(dp(16), 0, dp(16), dp(4));
    toggle = button("", () -> {
      open = !open;
      if (open)
      {
        prepareStops();
        load(true);
      }
      else
        cancelLoad();
      render();
    });
    root.addView(toggle);
    panel = column();
    root.addView(panel);
    markers = new ForecastMarkers(requireActivity().findViewById(R.id.forecast_map_markers));
    ink = color(android.R.attr.textColorPrimary);
    surface = color(R.attr.ppBackground);
    if (saved != null)
    {
      selection = saved.getString("selection", "");
      open = saved.getBoolean("open");
      departure = saved.getLong("departure");
      minutes = saved.getInt("minutes");
    }
    return root;
  }

  @Override
  public void onViewCreated(View view, Bundle state)
  {
    new ViewModelProvider(requireActivity())
        .get(PlacePageViewModel.class)
        .getMapObject()
        .observe(getViewLifecycleOwner(), this::select);
    getParentFragmentManager().setFragmentResultListener("track-weather-cursor", getViewLifecycleOwner(), (key, b) -> {
      if (!open || track == null || track.getTrackId() != b.getLong("id"))
        return;
      double[] xy = b.getDoubleArray("coordinates");
      if (xy == null || xy.length != 2)
        return;
      updateCursor(xy, b.getDouble("distance"));
      if (open && !policyPending)
      {
        handler.removeCallbacks(loadAfterDrag);
        handler.postDelayed(loadAfterDrag, 700);
      }
    });
  }

  private void select(MapObject object)
  {
    if (object == null || object.isTrackRecording())
    {
      cancelLoad();
      open = false;
      stops.clear();
      track = null;
      place = null;
      root.setVisibility(View.GONE);
      markers.clear();
      return;
    }
    Track next = object instanceof Track ? (Track) object : null;
    String key = next == null ? object.getLat() + "," + object.getLon() : next.getTrackId() + "/" + next.getTitle();
    boolean changed = !key.equals(selection);
    if (!changed && place != null && next == track)
      return;
    cancelLoad();
    if (changed)
    {
      open = false;
      minutes = 0;
      departure = 0;
    }
    selection = key;
    track = next;
    profile = null;
    cursor = null;
    stops.clear();
    data.clear();
    unavailable = false;
    offlinePoints.clear();
    place = new Forecast.Point(object.getLat(), object.getLon(), Double.NaN);
    root.setVisibility(View.VISIBLE);
    if (open)
    {
      prepareStops();
      load(false);
    }
    render();
  }

  private void prepareStops()
  {
    if (!stops.isEmpty())
    {
      if (track != null && profile != null)
        updateCursor(track.getElevationActivePointCoordinates(), track.getElevationActivePointDistance());
      return;
    }
    if (track == null)
    {
      stops.add(new Forecast.Stop(R.string.weather_title_point, place, 0));
      offlinePoints.add(place);
      return;
    }
    double[] samples = track.getForecastPoints();
    if (samples.length < 12)
      return;
    profile = track.getElevationInfo();
    length = samples[11];
    int[] labels = {R.string.weather_start, R.string.weather_peak, R.string.weather_finish};
    for (int n = 0; n < samples.length; n += 4)
    {
      if (!Double.isFinite(samples[n + 3]))
        continue;
      double altitude = n < 12 ? samples[n + 2] : altitudeAt(samples[n + 3]);
      Forecast.Point p = new Forecast.Point(samples[n], samples[n + 1], altitude);
      offlinePoints.add(p);
      if (n < 12)
        stops.add(new Forecast.Stop(labels[n / 4], p, samples[n + 3]));
    }
    double distance = track.getElevationActivePointDistance();
    if (distance >= 0 && profile != null)
      updateCursor(track.getElevationActivePointCoordinates(), distance);
  }

  private void updateCursor(double[] xy, double distance)
  {
    if (!Double.isFinite(distance) || distance < 0 || distance > length)
    {
      cursor = null;
      return;
    }
    cursor =
        new Forecast.Stop(R.string.weather_cursor, new Forecast.Point(xy[0], xy[1], altitudeAt(distance)), distance);
  }

  private double altitudeAt(double distance)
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
    if (open && !stops.isEmpty())
      load(false);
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
    handler.removeCallbacks(loadAfterDrag);
    if (task != null)
      task.cancel(true);
  }

  @Override
  public void onSaveInstanceState(Bundle b)
  {
    super.onSaveInstanceState(b);
    b.putString("selection", selection);
    b.putBoolean("open", open);
    b.putLong("departure", departure);
    b.putInt("minutes", minutes);
  }

  @Override
  public void onDestroyView()
  {
    cancelLoad();
    io.shutdownNow();
    markers.clear();
    stops.clear();
    data.clear();
    place = null;
    root = null;
    super.onDestroyView();
  }

  private List<Forecast.Stop> displayed()
  {
    List<Forecast.Stop> result = new ArrayList<>(stops);
    if (cursor != null)
      result.add(cursor);
    return result;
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
    if (!open || stops.isEmpty() || root == null)
      return;
    cancelLoad();
    handler.postDelayed(loadAfterDrag, WeatherStore.FRESH);
    final int request = generation;
    if (track != null && departure == 0)
      departure = Instant.now().getEpochSecond();
    loading = true;
    unavailable = false;
    List<Forecast.Point> primary = new ArrayList<>(offlinePoints);
    List<Forecast.Point> points = new ArrayList<>(primary);
    if (cursor != null)
      points.add(cursor.point());
    Context app = requireContext().getApplicationContext();
    render();
    task = io.submit(() -> {
      Map<String, Forecast> cached = read(points);
      handler.post(() -> {
        if (generation != request || root == null)
          return;
        data.clear();
        data.putAll(cached);
        boolean fresh = points.stream().allMatch(p -> WeatherStore.isFresh(data.get(p.key())));
        if (explicit && fresh)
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
            if (explicit)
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
            Map<String, Forecast> loaded = read(points);
            final boolean error = failed;
            handler.post(() -> {
              if (generation != request || root == null)
                return;
              data.clear();
              data.putAll(loaded);
              loading = false;
              unavailable = error;
              render();
              if (explicit)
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
    toggle.setText(getString(track == null ? R.string.weather_here : R.string.weather_track) + (open ? "  ▴" : "  ▾"));
    panel.removeAllViews();
    markers.clear();
    panel.setVisibility(open ? View.VISIBLE : View.GONE);
    if (!open || stops.isEmpty())
      return;
    ZoneId zone = zone();
    long now = Instant.now().getEpochSecond();
    Forecast start = data.get(stops.get(0).point().key());
    if (track == null && start != null && departure != 0 && !start.localDate(departure).isAfter(start.localDate(now)))
      departure = 0;
    long viewTime = departure == 0 ? now : departure;
    if (start != null)
      addDayPicker(panel, start, viewTime, track != null, day -> {
        departure = track == null && day.equals(start.localDate(now)) ? 0 : onDate(viewTime, day, start.zone);
        render();
      });
    if (track != null)
    {
      panel.addView(
          button(getString(minutes == 0 ? R.string.weather_time : R.string.weather_depart, stamp(departure, zone)),
                 this::pickDate));
      if (!track.isRelationTrack())
        panel.addView(button(
            minutes == 0 ? getString(R.string.weather_same) : getString(R.string.weather_duration, durationText()),
            this::pickDuration));
    }
    if (track != null && (!loading || !data.isEmpty()))
    {
      long total = offlinePoints.stream().map(Forecast.Point::key).distinct().count();
      long saved = offlinePoints.stream().map(Forecast.Point::key).distinct().filter(data::containsKey).count();
      panel.addView(text(getString(R.string.weather_offline_points, saved, total), 14, false));
    }
    if (loading)
      panel.addView(text(getString(R.string.weather_loading), 14, false));
    if (unavailable)
    {
      panel.addView(text(getString(data.isEmpty() ? R.string.weather_no_cache : R.string.weather_cached), 14, false));
      panel.addView(button(getString(R.string.downloader_retry), () -> load(true)));
    }
    List<ForecastMarkers.Marker> pins = new ArrayList<>();
    for (Forecast.Stop stop : displayed())
    {
      long time = track == null ? viewTime : Forecast.arrival(departure, minutes, stop.distance(), length);
      Forecast forecast = data.get(stop.point().key());
      String name = getString(stop.label());
      String reference = "";
      if (forecast == null && stop == cursor)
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
      if (forecast == null)
      {
        if (!loading && track != null)
          panel.addView(text(name + " · " + getString(R.string.weather_unknown), 15, false));
        continue;
      }
      int i = forecast.indexAt(time);
      String when = stamp(time, forecast.zone);
      if (track != null && minutes > 0)
        when = getString(R.string.weather_eta, when);
      panel.addView(text((track == null ? "" : name + " · ") + when, 16, true));
      if (!reference.isEmpty())
        panel.addView(text(reference, 14, false));
      Forecast.Day day = forecast.dayAt(time);
      if (track == null && day != null)
        panel.addView(text(daySummary(day), 15, false));
      if (i < 0)
      {
        panel.addView(text(getString(R.string.weather_outside), 14, false));
        if (track == null && day != null)
        {
          panel.addView(text(daylight(forecast, time), 14, false));
          addHourly(panel, forecast, day);
        }
        continue;
      }
      Forecast.Hour hour = forecast.hours[i];
      Forecast shown = forecast;
      String note = reference;
      Runnable details = () -> showDetails(stop, shown, time, note);
      View line = hourLine(hour);
      if (track != null)
        line.setOnClickListener(v -> details.run());
      panel.addView(line);
      panel.addView(text(daylight(forecast, time), 14, false));
      panel.addView(
          text(getString(R.string.weather_updated, stamp(forecast.fetched / 1000, forecast.zone)), 12, false));
      if (track == null && day != null)
        addHourly(panel, forecast, day);
      pins.add(new ForecastMarkers.Marker(stop.point(), new WeatherSymbol(hour, ink, surface),
                                          name + " · " + summary(hour), details));
    }
    markers.show(pins, surface);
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

  private void showDetails(Forecast.Stop stop, Forecast f, long time, String reference)
  {
    LinearLayout box = column();
    box.setPadding(dp(16), dp(8), dp(16), dp(8));
    fillDetails(box, f, time, time, reference);
    ScrollView scroll = new ScrollView(requireContext());
    scroll.addView(box);
    new AlertDialog.Builder(requireContext())
        .setTitle(stop.label())
        .setView(scroll)
        .setPositiveButton(android.R.string.ok, null)
        .show();
  }

  private void fillDetails(LinearLayout box, Forecast f, long arrival, long time, String reference)
  {
    box.removeAllViews();
    addDayPicker(box, f, time, false, day -> fillDetails(box, f, arrival, onDate(time, day, f.zone), reference));
    boolean atArrival = track != null && minutes > 0 && time == arrival;
    box.addView(
        text(getString(atArrival ? R.string.weather_eta : R.string.weather_time, stamp(time, f.zone)), 15, true));
    if (!reference.isEmpty())
      box.addView(text(reference, 14, false));
    Forecast.Day day = f.dayAt(time);
    if (day == null)
      return;
    box.addView(text(daySummary(day), 15, false));
    int index = f.indexAt(time);
    if (index >= 0)
      box.addView(hourLine(f.hours[index]));
    box.addView(text(daylight(f, time), 14, false));
    addHourly(box, f, day);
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

  private void addDayPicker(LinearLayout parent, Forecast f, long time, boolean trackStart,
                            Consumer<LocalDate> selectDay)
  {
    List<Forecast.Day> days = f.availableDays(Instant.now().getEpochSecond());
    if (days.isEmpty())
      return;
    String title = getString(R.string.weather_days, days.size());
    if (trackStart)
      title = getString(R.string.weather_start) + " · " + title;
    final String heading = title;
    parent.addView(button(heading + "  ▾", () -> {
      DateTimeFormatter format = DateTimeFormatter.ofPattern("EEE MM-dd", Locale.getDefault());
      String[] labels = new String[days.size()];
      int selected = -1;
      for (int i = 0; i < days.size(); ++i)
      {
        Forecast.Day day = days.get(i);
        String condition = day.code() < 0 ? "" : " · " + getString(WeatherSymbol.label(day.code()));
        labels[i] = format.format(day.date()) + condition + "\n" + daySummary(day);
        if (day.date().equals(f.localDate(time)))
          selected = i;
      }
      ArrayAdapter<String> adapter =
          new ArrayAdapter<>(requireContext(), android.R.layout.select_dialog_singlechoice, labels) {
            @Override
            public View getView(int position, View convertView, ViewGroup group)
            {
              TextView row = (TextView) super.getView(position, convertView, group);
              row.setSingleLine(false);
              WeatherSymbol symbol = new WeatherSymbol(days.get(position).code(), true, ink, surface);
              symbol.setBounds(0, 0, dp(30), dp(30));
              row.setCompoundDrawablesRelative(symbol, null, null, null);
              row.setCompoundDrawablePadding(dp(8));
              return row;
            }
          };
      new AlertDialog.Builder(requireContext())
          .setTitle(heading)
          .setSingleChoiceItems(adapter, selected,
                                (dialog, index) -> {
                                  dialog.dismiss();
                                  selectDay.accept(days.get(index).date());
                                })
          .setNegativeButton(android.R.string.cancel, null)
          .show();
    }));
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
    LinearLayout hours = new LinearLayout(requireContext());
    for (int i = from; i < day.endHour(); ++i)
    {
      Forecast.Hour h = f.hours[i];
      LinearLayout cell = column();
      cell.setGravity(Gravity.CENTER);
      cell.setPadding(dp(8), 0, dp(8), 0);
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
      hours.addView(cell);
    }
    scroll.addView(hours);
    parent.addView(scroll);
  }

  private LinearLayout hourLine(Forecast.Hour h)
  {
    LinearLayout row = new LinearLayout(requireContext());
    row.setGravity(Gravity.CENTER_VERTICAL);
    row.addView(icon(h), dp(32), dp(32));
    row.addView(text(summary(h), 15, false));
    return row;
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

  private static String stamp(long epoch, ZoneId zone)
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
  private int color(int attr)
  {
    TypedValue v = new TypedValue();
    requireContext().getTheme().resolveAttribute(attr, v, true);
    return v.resourceId != 0 ? ContextCompat.getColorStateList(requireContext(), v.resourceId).getDefaultColor()
                             : v.data;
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
    b.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
    b.setOnClickListener(v -> action.run());
    return b;
  }
}
