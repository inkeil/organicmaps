package app.organicmaps.weather;

import android.content.Context;
import android.graphics.drawable.ColorDrawable;
import android.text.format.DateFormat;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.*;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.core.content.ContextCompat;
import androidx.core.os.ConfigurationCompat;
import androidx.core.view.ViewCompat;
import app.organicmaps.R;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import java.text.NumberFormat;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.function.Consumer;

final class WeatherDayPicker extends ArrayAdapter<Forecast.Day>
{
  private final LocalDate today, selected;
  private final DateTimeFormatter date, clock;
  private final NumberFormat number;
  private final int ink, surface;

  private WeatherDayPicker(Context context, List<Forecast.Day> days, ZoneId zone, LocalDate today, LocalDate selected)
  {
    super(context, R.layout.weather_day_row, days);
    this.today = today;
    this.selected = selected;
    Locale locale = ConfigurationCompat.getLocales(context.getResources().getConfiguration()).get(0);
    date = DateTimeFormatter.ofPattern(DateFormat.getBestDateTimePattern(locale, "MMMdEEE"), locale);
    clock = DateTimeFormatter.ofPattern("HH:mm", locale).withZone(zone);
    number = NumberFormat.getNumberInstance(locale);
    number.setMaximumFractionDigits(1);
    ink = ContextCompat.getColor(context, R.color.weather_ink);
    surface = ContextCompat.getColor(context, R.color.weather_surface);
  }

  static @Nullable AlertDialog show(Context context, Forecast forecast, long displayedTime, String place,
                                    Consumer<LocalDate> onDay)
  {
    long now = Instant.now().getEpochSecond();
    List<Forecast.Day> days = forecast.availableDays(now);
    if (days.isEmpty())
      return null;
    LocalDate selected = forecast.localDate(displayedTime);
    WeatherDayPicker rows = new WeatherDayPicker(context, days, forecast.zone, forecast.localDate(now), selected);
    int checked = -1;
    for (int i = 0; i < days.size(); i++)
      if (days.get(i).date().equals(selected))
        checked = i;
    View header = LayoutInflater.from(context).inflate(R.layout.weather_day_heading, null, false);
    String title = context.getString(R.string.weather_days, days.size());
    TextView heading = header.findViewById(R.id.weather_days_title);
    heading.setText(title);
    ViewCompat.setAccessibilityHeading(heading, true);
    ((TextView) header.findViewById(R.id.weather_days_place)).setText(place);
    TextView cached = header.findViewById(R.id.weather_days_cached);
    if (!WeatherStore.isFresh(forecast))
    {
      cached.setText(
          context.getString(R.string.weather_updated, WeatherFragment.stamp(forecast.fetched / 1000, forecast.zone)));
      cached.setVisibility(View.VISIBLE);
    }
    AlertDialog dialog = new MaterialAlertDialogBuilder(context, R.style.MwmTheme_AlertDialog)
                             .setCustomTitle(header)
                             .setSingleChoiceItems(rows, checked,
                                                   (d, index) -> {
                                                     d.dismiss();
                                                     onDay.accept(days.get(index).date());
                                                   })
                             .create();
    header.findViewById(R.id.weather_days_close).setOnClickListener(v -> dialog.dismiss());
    dialog.show();
    // A definite width lets the date and temperature columns align across differently sized list rows.
    var resources = context.getResources();
    int width =
        Math.round(Math.min(560, resources.getConfiguration().screenWidthDp) * resources.getDisplayMetrics().density);
    dialog.getWindow().setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT);
    ListView list = dialog.getListView();
    int padding = Math.round(8 * context.getResources().getDisplayMetrics().density);
    list.setPadding(padding, 0, padding, padding);
    list.setDivider(new ColorDrawable(ContextCompat.getColor(context, R.color.weather_rule)));
    list.setDividerHeight(Math.max(1, Math.round(context.getResources().getDisplayMetrics().density)));
    ViewCompat.setAccessibilityPaneTitle(list, title);
    if (checked >= 0)
      list.setSelection(checked);
    return dialog;
  }

  @NonNull
  @Override
  public View getView(int position, @Nullable View view, @NonNull ViewGroup parent)
  {
    Context context = getContext();
    if (view == null)
      view = LayoutInflater.from(context).inflate(R.layout.weather_day_row, parent, false);
    Forecast.Day day = getItem(position);
    boolean checked = day.date().equals(selected);
    view.setActivated(checked);
    view.setBackgroundResource(checked ? R.drawable.weather_card_bg : android.R.color.transparent);
    view.findViewById(R.id.weather_day_checked).setVisibility(checked ? View.VISIBLE : View.GONE);
    ((ImageView) view.findViewById(R.id.weather_day_symbol))
        .setImageDrawable(new WeatherSymbol(day.code(), true, ink, surface));

    ((TextView) view.findViewById(R.id.weather_day_date)).setText(date.format(day.date()));
    String condition = context.getString(WeatherSymbol.label(day.code()));
    if (day.date().equals(today))
      condition = context.getString(R.string.weather_day_today) + " · " + condition;
    else if (day.date().equals(today.plusDays(1)))
      condition = context.getString(R.string.weather_day_tomorrow) + " · " + condition;
    ((TextView) view.findViewById(R.id.weather_day_condition)).setText(condition);

    TextView temperatures = view.findViewById(R.id.weather_day_temperatures);
    String range = "";
    if (Double.isFinite(day.low()) && Double.isFinite(day.high()))
      range = number.format(day.low()) + "–" + number.format(day.high()) + " °C";
    else if (Double.isFinite(day.low()))
      range = context.getString(R.string.weather_daily_low, number.format(day.low()));
    else if (Double.isFinite(day.high()))
      range = context.getString(R.string.weather_daily_high, number.format(day.high()));
    temperatures.setText(range);
    temperatures.setVisibility(range.isEmpty() ? View.GONE : View.VISIBLE);
    TextView sunset = view.findViewById(R.id.weather_day_sunset);
    sunset.setVisibility(day.set() > 0 ? View.VISIBLE : View.GONE);
    if (day.set() > 0)
      sunset.setText(context.getString(R.string.weather_sunset_label) + " "
                     + clock.format(Instant.ofEpochSecond(day.set())));
    boolean rain = Double.isFinite(day.rain()), gust = Double.isFinite(day.maxGust());
    TextView rainView = view.findViewById(R.id.weather_day_rain);
    rainView.setVisibility(rain ? View.VISIBLE : View.GONE);
    if (rain)
      rainView.setText(context.getString(R.string.weather_daily_rain, number.format(day.rain())));
    TextView gustView = view.findViewById(R.id.weather_day_gust);
    gustView.setVisibility(gust ? View.VISIBLE : View.GONE);
    if (gust)
      gustView.setText(context.getString(R.string.weather_daily_gust, number.format(day.maxGust())));
    view.findViewById(R.id.weather_day_details).setVisibility(rain || gust ? View.VISIBLE : View.GONE);
    return view;
  }
}
