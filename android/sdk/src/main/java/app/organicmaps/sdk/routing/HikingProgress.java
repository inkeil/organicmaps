package app.organicmaps.sdk.routing;

import androidx.annotation.Keep;

/** Matched pedestrian track progress. Distances are in metres, negative elevation totals mean unavailable. */
@Keep
public final class HikingProgress
{
  public enum Target
  {
    ENTRY,
    STOP,
    TURNAROUND,
    FINISH,
    GAP
  }
  public enum Direction
  {
    FORWARD,
    REVERSE,
    OUTBOUND,
    RETURN
  }

  public final Target target;
  public final Direction direction;
  public final int stopNumber;
  public final String name;
  public final double nextDistance, nextAscent, nextDescent, finishDistance, finishAscent, finishDescent;
  public final double destinationLat, destinationLon;

  // Called by JNI. Enum order matches HikingProgress in routing_manager.hpp.
  public HikingProgress(int target, int direction, int stopNumber, String name, double nextDistance, double nextAscent,
                        double nextDescent, double finishDistance, double finishAscent, double finishDescent,
                        double destinationLat, double destinationLon)
  {
    this.target = Target.values()[target];
    this.direction = Direction.values()[direction];
    this.stopNumber = stopNumber;
    this.name = name;
    this.nextDistance = nextDistance;
    this.nextAscent = nextAscent;
    this.nextDescent = nextDescent;
    this.finishDistance = finishDistance;
    this.finishAscent = finishAscent;
    this.finishDescent = finishDescent;
    this.destinationLat = destinationLat;
    this.destinationLon = destinationLon;
  }
}
