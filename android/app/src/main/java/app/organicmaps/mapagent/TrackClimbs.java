package app.organicmaps.mapagent;

import androidx.annotation.Nullable;
import app.organicmaps.sdk.bookmarks.data.ElevationInfo;
import java.util.Arrays;
import java.util.TreeSet;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Compare ascents along the same smoothed, distance-indexed profile shown on the phone. */
final class TrackClimbs
{
  private final double[] distance;
  private final int[] height;
  private final double[] ascent;
  private int size;
  private double longestLine;
  private static final int DESCENT_BREAK_M = 10;
  private static final int FLAT_KMH = 4;
  private static final int UP_MIN_PER_100_M = 10;
  private static final int DOWN_MIN_PER_100_M = 5;
  private static final int WALK_INTERVAL_MIN = 50;
  private static final int REST_MIN = 10;

  private TrackClimbs(ElevationInfo profile)
  {
    var points = profile.getPoints();
    distance = new double[points.size()];
    height = new int[points.size()];
    ascent = new double[points.size()];
    double lineStart = 0;
    for (var point : points)
    {
      double d = point.getDistance();
      int h = point.getAltitude();
      // The last and first vertices on the two sides of a GPX break have the same chart distance.
      if (size > 0 && d == distance[size - 1] && h == height[size - 1]
          && Arrays.binarySearch(profile.getSegmentDistances(), d) < 0)
        continue;
      if (size == 0 || d <= distance[size - 1])
        lineStart = d;
      else
        ascent[size] = ascent[size - 1] + Math.max(0, h - height[size - 1]);
      distance[size] = d;
      height[size++] = h;
      longestLine = Math.max(longestLine, d - lineStart);
    }
  }

  private record Segment(double start, double end, double startAltitude, double endAltitude, double gain)
  {
    JSONObject json() throws JSONException
    {
      double rise = endAltitude - startAltitude;
      return new JSONObject()
          .put("start_m", start)
          .put("end_m", end)
          .put("length_m", end - start)
          .put("start_elevation_m", startAltitude)
          .put("end_elevation_m", endAltitude)
          .put("ascent_m", gain)
          .put("net_rise_m", rise)
          .put("mean_grade_pct", rise * 100 / (end - start));
    }
  }

  static JSONObject describe(@Nullable ElevationInfo profile, double length) throws JSONException
  {
    if (profile == null)
      return new JSONObject().put("status", "missing_elevation").put("hiking_plan", plan(null, length, null));
    TrackClimbs track = new TrackClimbs(profile);
    if (track.longestLine <= 0)
      return new JSONObject().put("status", "no_measurable_distance");
    Segment sustained = null, kilometer = null, half = null;
    for (int from = 0, end; from < track.size; from = end + 1)
    {
      end = from;
      while (end + 1 < track.size && track.distance[end + 1] > track.distance[end])
        end++;
      sustained = track.sustained(from, end, sustained);
      kilometer = track.window(from, end, Math.min(1000, track.longestLine), kilometer);
      half = track.window(from, end, Math.min(500, track.longestLine), half);
    }
    JSONObject result = new JSONObject().put("hiking_plan", plan(track, track.distance[track.size - 1], kilometer));
    if (sustained == null)
      return result.put("status", "no_ascent");
    return result.put("status", "ok")
        .put("direction", "recorded_order")
        .put("most_ascent_1000m", kilometer.json())
        .put("most_ascent_500m", half.json())
        .put("largest_sustained_net_rise", sustained.json())
        .put("sustained_descent_break_m", DESCENT_BREAK_M);
  }

  // Bound the number of stages sent to the assistant and isolate the main one-kilometer climb.
  private static JSONObject plan(@Nullable TrackClimbs track, double length, @Nullable Segment climb)
      throws JSONException
  {
    if (!(length > 0) || !Double.isFinite(length))
      return null;
    var cuts = new TreeSet<Double>();
    cuts.add(0d);
    cuts.add(length);
    boolean hasClimb = climb != null && climb.gain > 0;
    if (hasClimb)
    {
      cuts.add(climb.start);
      cuts.add(climb.end);
    }
    double step = Math.max(2000, Math.ceil(length / 6 / 500) * 500);
    for (double cut = step; cut < length - 250; cut += step)
      if (!hasClimb
          || (Math.abs(climb.start - cut) > 250 && Math.abs(climb.end - cut) > 250
              && !(cut > climb.start && cut < climb.end)))
        cuts.add(cut);
    Double[] boundaries = cuts.toArray(new Double[0]);
    int n = boundaries.length - 1;
    double[] up = new double[n], down = new double[n];
    int[] gaps = new int[n];
    int stage = 0;
    if (track != null)
    {
      for (int i = 1; i < track.size; i++)
      {
        double start = track.distance[i - 1], end = track.distance[i];
        while (stage + 1 < n && start >= boundaries[stage + 1])
          stage++;
        if (end == start)
        {
          gaps[stage]++;
          continue;
        }
        double slope = (track.height[i] - track.height[i - 1]) / (end - start);
        double cursor = start;
        while (cursor < end)
        {
          double stop = Math.min(end, boundaries[stage + 1]);
          double delta = (stop - cursor) * slope;
          up[stage] += Math.max(0, delta);
          down[stage] += Math.max(0, -delta);
          cursor = stop;
          if (cursor < end)
            stage++;
        }
      }
    }
    JSONArray stages = new JSONArray();
    double moving = 0;
    long pauses = 0;
    for (int i = 0; i < n; i++)
    {
      double km = (boundaries[i + 1] - boundaries[i]) / 1000;
      // Additional uphill and downhill minutes, on top of the time for horizontal distance.
      double minutes = km * 60 / FLAT_KMH + up[i] / 100 * UP_MIN_PER_100_M + down[i] / 100 * DOWN_MIN_PER_100_M;
      moving += minutes;
      pauses = Math.max(0, (long) Math.ceil((moving - 1e-8) / WALK_INTERVAL_MIN) - 1);
      var part = new JSONObject()
                     .put("start_m", boundaries[i])
                     .put("end_m", boundaries[i + 1])
                     .put("moving_min", Math.round(minutes))
                     .put("arrival_min_from_start", Math.round(moving + pauses * REST_MIN));
      if (track != null)
        part.put("ascent_m", Math.round(up[i])).put("descent_m", Math.round(down[i])).put("track_gaps", gaps[i]);
      stages.put(part);
    }
    return new JSONObject()
        .put("activity", "hiking")
        .put("elevation_available", track != null)
        .put("assumptions", new JSONObject()
                                .put("flat_km_h", FLAT_KMH)
                                .put("extra_min_per_100m_up", UP_MIN_PER_100_M)
                                .put("extra_min_per_100m_down", DOWN_MIN_PER_100_M)
                                .put("break_after_moving_min", WALK_INTERVAL_MIN)
                                .put("break_min", REST_MIN))
        .put("moving_min", Math.round(moving))
        .put("break_total_min", pauses * REST_MIN)
        .put("elapsed_min", Math.round(moving + pauses * REST_MIN))
        .put("stages", stages);
  }

  private Segment sustained(int from, int end, Segment best)
  {
    int valley = from, peak = from;
    for (int i = from + 1; i <= end; i++)
    {
      if (height[i] < height[valley] || height[peak] - height[i] >= DESCENT_BREAK_M)
        valley = peak = i;
      else if (height[i] > height[peak])
      {
        peak = i;
        double rise = height[peak] - height[valley];
        if (best == null || rise > best.endAltitude - best.startAltitude)
          best = new Segment(distance[valley], distance[peak], height[valley], height[peak],
                             ascent[peak] - ascent[valley]);
      }
    }
    return best;
  }

  private Segment window(int from, int end, double width, Segment best)
  {
    if (distance[end] - distance[from] < width)
      return best;
    // The gain is piecewise linear in the window start. Its maximum touches a profile vertex at either end.
    // Both interpolation cursors move only forward, including for irregularly spaced samples.
    int right = from, left = from;
    for (int i = from; i <= end; i++)
    {
      if (distance[end] - distance[i] >= width)
      {
        double finish = Math.min(distance[end], distance[i] + width);
        while (right + 1 < end && distance[right + 1] < finish)
          right++;
        best = compare(i, right, finish, true, best);
      }
      if (distance[i] - distance[from] >= width)
      {
        double start = Math.max(distance[from], distance[i] - width);
        while (left + 1 < end && distance[left + 1] < start)
          left++;
        best = compare(i, left, start, false, best);
      }
    }
    return best;
  }

  private Segment compare(int vertex, int edge, double interpolated, boolean startsAtVertex, Segment best)
  {
    double t = (interpolated - distance[edge]) / (distance[edge + 1] - distance[edge]);
    double prefix = ascent[edge] + t * (ascent[edge + 1] - ascent[edge]);
    double gain = startsAtVertex ? prefix - ascent[vertex] : ascent[vertex] - prefix;
    double start = startsAtVertex ? distance[vertex] : interpolated;
    // Equal-gain windows on a steady slope should consistently select the earliest one.
    if (best != null && (gain < best.gain - 1e-7 || (Math.abs(gain - best.gain) <= 1e-7 && start >= best.start)))
      return best;
    double altitude = height[edge] + t * (height[edge + 1] - height[edge]);
    return startsAtVertex ? new Segment(start, interpolated, height[vertex], altitude, gain)
                          : new Segment(start, distance[vertex], altitude, height[vertex], gain);
  }
}
