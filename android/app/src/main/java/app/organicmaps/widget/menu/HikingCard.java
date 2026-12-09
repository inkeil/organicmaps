package app.organicmaps.widget.menu;

import android.content.Context;
import android.location.Location;
import android.os.SystemClock;
import android.text.format.DateFormat;
import android.view.View;
import android.widget.TextView;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;
import app.organicmaps.R;
import app.organicmaps.routing.HikingTime;
import app.organicmaps.sdk.Framework;
import app.organicmaps.sdk.routing.HikingProgress;
import app.organicmaps.sdk.util.StringUtils;
import app.organicmaps.util.Utils;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Date;
import java.util.concurrent.TimeUnit;

/** Lives inside the navigation sheet: its existing handle, swipe and Back actions control the card. */
final class HikingCard
{
  private static final long FIX_LIFETIME_MS = 90_000;
  private final Context context;
  private final View standard, summary, metrics, details, chevron;
  private final TextView next, distance, nextArrival, stage, gain, speed, finish, finishArrival, sunset;
  private final Runnable expire = this::waitForFix;

  HikingCard(View sheet)
  {
    context = sheet.getContext();
    standard = sheet.findViewById(R.id.nav_standard_numbers);
    summary = sheet.findViewById(R.id.hike_summary);
    metrics = sheet.findViewById(R.id.hike_next_metrics);
    details = sheet.findViewById(R.id.hike_details);
    chevron = sheet.findViewById(R.id.hike_chevron);
    next = sheet.findViewById(R.id.hike_next);
    distance = sheet.findViewById(R.id.hike_distance);
    nextArrival = sheet.findViewById(R.id.hike_next_eta);
    stage = sheet.findViewById(R.id.hike_stage);
    gain = sheet.findViewById(R.id.hike_gain);
    speed = sheet.findViewById(R.id.hike_speed);
    finish = sheet.findViewById(R.id.hike_finish);
    finishArrival = sheet.findViewById(R.id.hike_finish_eta);
    sunset = sheet.findViewById(R.id.hike_sunset);
  }

  void setExpanded(boolean expanded)
  {
    chevron.setRotation(expanded ? 180 : 0);
  }

  void hide()
  {
    summary.removeCallbacks(expire);
    standard.setVisibility(View.VISIBLE);
    summary.setVisibility(View.GONE);
    details.setVisibility(View.GONE);
  }

  private void waitForFix()
  {
    next.setText(R.string.hike_wait);
    metrics.setVisibility(View.GONE);
    stage.setVisibility(View.GONE);
    details.setVisibility(View.GONE);
  }

  void update(@Nullable HikingProgress p, @Nullable Location fix)
  {
    summary.removeCallbacks(expire);
    standard.setVisibility(View.GONE);
    summary.setVisibility(View.VISIBLE);
    if (p == null || fix == null)
    {
      waitForFix();
      return;
    }
    long remaining = FIX_LIFETIME_MS
                   - TimeUnit.NANOSECONDS.toMillis(SystemClock.elapsedRealtimeNanos() - fix.getElapsedRealtimeNanos());
    if (remaining <= 0)
    {
      waitForFix();
      return;
    }
    summary.postDelayed(expire, Math.min(remaining, FIX_LIFETIME_MS));
    String target = switch (p.target)
    {
      case ENTRY -> context.getString(R.string.hike_entry);
      case STOP -> p.name.trim().isEmpty() ? context.getString(R.string.hike_stop, p.stopNumber) : p.name;
      case TURNAROUND -> context.getString(R.string.hike_turnaround);
      case FINISH -> context.getString(R.string.navigate_track_finish);
      case GAP -> context.getString(R.string.navigate_track_section_finish);
    };
    next.setText(target);
    metrics.setVisibility(View.VISIBLE);
    stage.setVisibility(View.VISIBLE);
    details.setVisibility(View.VISIBLE);
    long now = System.currentTimeMillis() / 1000;
    LocalDate today = Instant.ofEpochSecond(now).atZone(ZoneId.systemDefault()).toLocalDate();
    long nextEta = now + HikingTime.remainingSeconds(p.nextDistance, p.nextAscent, p.nextDescent);
    distance.setText(formatDistance(p.nextDistance));
    nextArrival.setText(context.getString(R.string.hike_eta, clock(nextEta, today)));
    long endEta = now + HikingTime.remainingSeconds(p.finishDistance, p.finishAscent, p.finishDescent);
    int direction = switch (p.direction)
    {
      case FORWARD -> R.string.hike_forward;
      case REVERSE -> R.string.hike_reverse;
      case OUTBOUND -> R.string.hike_outbound;
      case RETURN -> R.string.hike_return;
    };
    gain.setText(p.nextAscent < 0 ? context.getString(R.string.hike_unknown_ascent)
                                  : Framework.nativeFormatAltitude(p.nextAscent));
    stage.setText(context.getString(R.string.hike_leg_next, context.getString(direction)));
    speed.setVisibility(fix.hasSpeed() ? View.VISIBLE : View.GONE);
    if (fix.hasSpeed())
    {
      var formatted = StringUtils.nativeFormatSpeedAndUnits(fix.getSpeed());
      speed.setText(context.getString(R.string.hike_current_speed, formatted.first, formatted.second));
    }
    finish.setText(formatDistance(p.finishDistance));
    finishArrival.setText(context.getString(p.finishAscent < 0 ? R.string.hike_eta_distance_only : R.string.hike_eta,
                                            clock(endEta, today)));
    long set = Framework.nativeGetSunsetTime(now, p.destinationLat, p.destinationLon);
    if (set <= 0)
    {
      sunset.setTextColor(ContextCompat.getColor(context, R.color.weather_muted));
      sunset.setText(R.string.hike_no_sunset);
    }
    else
    {
      long difference = set - endEta;
      sunset.setTextColor(
          ContextCompat.getColor(context, difference >= 0 ? R.color.weather_ink : R.color.hike_twilight));
      var span = Utils.formatDuration(context, (int) Math.min(Integer.MAX_VALUE, Math.abs(difference)),
                                      R.dimen.text_size_body_3);
      sunset.setText(context.getString(difference >= 0 ? R.string.hike_before_sunset : R.string.hike_after_sunset,
                                       clock(set, today), span));
    }
  }

  private String clock(long seconds, LocalDate today)
  {
    Instant instant = Instant.ofEpochSecond(seconds);
    LocalDate day = instant.atZone(ZoneId.systemDefault()).toLocalDate();
    Date date = Date.from(instant);
    String time = DateFormat.getTimeFormat(context).format(date);
    if (day.equals(today))
      return time;
    if (day.equals(today.plusDays(1)))
      return context.getString(R.string.weather_day_tomorrow) + " " + time;
    return DateFormat.getDateFormat(context).format(date) + " " + time;
  }

  private String formatDistance(double meters)
  {
    return StringUtils.nativeFormatDistance(meters).toString(context);
  }
}
