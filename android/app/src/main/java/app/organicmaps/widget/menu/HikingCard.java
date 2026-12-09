package app.organicmaps.widget.menu;

import android.content.Context;
import android.location.Location;
import android.os.SystemClock;
import android.text.format.DateFormat;
import android.text.format.DateUtils;
import android.view.View;
import android.widget.TextView;
import androidx.annotation.Nullable;
import app.organicmaps.R;
import app.organicmaps.routing.HikingTime;
import app.organicmaps.sdk.Framework;
import app.organicmaps.sdk.routing.HikingProgress;
import app.organicmaps.sdk.util.StringUtils;
import app.organicmaps.util.Utils;
import java.util.Date;
import java.util.concurrent.TimeUnit;

/** Lives inside the navigation sheet: its existing handle, swipe and Back actions control the card. */
final class HikingCard
{
  private static final long FIX_LIFETIME_MS = 90_000;
  private final Context context;
  private final View standard, summary, details, chevron;
  private final TextView next, distance, stage, finish, sunset;
  private final Runnable expire = this::waitForFix;

  HikingCard(View sheet)
  {
    context = sheet.getContext();
    standard = sheet.findViewById(R.id.nav_standard_numbers);
    summary = sheet.findViewById(R.id.hike_summary);
    details = sheet.findViewById(R.id.hike_details);
    chevron = sheet.findViewById(R.id.hike_chevron);
    next = sheet.findViewById(R.id.hike_next);
    distance = sheet.findViewById(R.id.hike_distance);
    stage = sheet.findViewById(R.id.hike_stage);
    finish = sheet.findViewById(R.id.hike_finish);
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
    distance.setText("");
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
    next.setText(context.getString(R.string.hike_next, target));
    details.setVisibility(View.VISIBLE);
    long now = System.currentTimeMillis() / 1000;
    long nextEta = now + HikingTime.remainingSeconds(p.nextDistance, p.nextAscent, p.nextDescent);
    distance.setText(context.getString(R.string.hike_summary_metrics, formatDistance(p.nextDistance), clock(nextEta)));
    long endEta = now + HikingTime.remainingSeconds(p.finishDistance, p.finishAscent, p.finishDescent);
    int direction = switch (p.direction)
    {
      case FORWARD -> R.string.hike_forward;
      case REVERSE -> R.string.hike_reverse;
      case OUTBOUND -> R.string.hike_outbound;
      case RETURN -> R.string.hike_return;
    };
    String gain = p.nextAscent < 0
                    ? context.getString(R.string.hike_unknown_ascent)
                    : context.getString(R.string.hike_ascent, Framework.nativeFormatAltitude(p.nextAscent));
    String directionLabel = context.getString(direction);
    if (fix.hasSpeed())
    {
      var speed = StringUtils.nativeFormatSpeedAndUnits(fix.getSpeed());
      directionLabel = context.getString(R.string.hike_direction_speed, directionLabel, speed.first, speed.second);
    }
    stage.setText(context.getString(R.string.hike_stage, directionLabel, gain, clock(nextEta)));
    finish.setText(context.getString(p.finishAscent < 0 ? R.string.hike_finish_distance_only : R.string.hike_finish,
                                     formatDistance(p.finishDistance), clock(endEta)));
    long set = Framework.nativeGetSunsetTime(now, p.destinationLat, p.destinationLon);
    if (set <= 0)
      sunset.setText(R.string.hike_no_sunset);
    else
    {
      long difference = set - endEta;
      var span = Utils.formatDuration(context, (int) Math.min(Integer.MAX_VALUE, Math.abs(difference)),
                                      R.dimen.text_size_body_3);
      sunset.setText(context.getString(difference >= 0 ? R.string.hike_before_sunset : R.string.hike_after_sunset,
                                       clock(set), span));
    }
  }

  private String clock(long seconds)
  {
    long millis = seconds * 1000;
    Date date = new Date(millis);
    String time = DateFormat.getTimeFormat(context).format(date);
    return DateUtils.isToday(millis) ? time : DateFormat.getDateFormat(context).format(date) + " " + time;
  }

  private String formatDistance(double meters)
  {
    return StringUtils.nativeFormatDistance(meters).toString(context);
  }
}
