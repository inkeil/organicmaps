package app.organicmaps.routing;

/** The same default walking and rest assumptions are used for planning and live track estimates. */
public final class HikingTime
{
  public static final int FLAT_KMH = 4;
  public static final int UP_MIN_PER_100_M = 10;
  public static final int DOWN_MIN_PER_100_M = 5;
  public static final int WALK_INTERVAL_MIN = 50;
  public static final int REST_MIN = 10;

  private HikingTime() {}

  public static double movingMinutes(double meters, double up, double down)
  {
    return meters / 1000 * 60 / FLAT_KMH + Math.max(0, up) / 100 * UP_MIN_PER_100_M
  + Math.max(0, down) / 100 * DOWN_MIN_PER_100_M;
  }

  public static long breakCount(double movingMinutes)
  {
    return Math.max(0, (long) Math.ceil((movingMinutes - 1e-8) / WALK_INTERVAL_MIN) - 1);
  }

  public static long remainingSeconds(double meters, double up, double down)
  {
    double moving = movingMinutes(meters, up, down);
    return Math.round(60 * (moving + breakCount(moving) * REST_MIN));
  }
}
