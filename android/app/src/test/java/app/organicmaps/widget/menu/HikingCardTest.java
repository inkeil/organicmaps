package app.organicmaps.widget.menu;

import static org.junit.Assert.*;

import android.app.Application;
import android.location.Location;
import android.os.SystemClock;
import android.util.Pair;
import android.view.ContextThemeWrapper;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.TextView;
import androidx.appcompat.app.AppCompatActivity;
import androidx.coordinatorlayout.widget.CoordinatorLayout;
import app.organicmaps.R;
import app.organicmaps.routing.HikingTime;
import app.organicmaps.sdk.Framework;
import app.organicmaps.sdk.routing.HikingProgress;
import app.organicmaps.sdk.util.Distance;
import app.organicmaps.sdk.util.StringUtils;
import com.google.android.material.bottomsheet.BottomSheetBehavior;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.Mockito;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, application = Application.class, qualifiers = "en",
        shadows = {HikingCardTest.LocalSun.class, HikingCardTest.Units.class})
public class HikingCardTest
{
  @Implements(Framework.class)
  public static class LocalSun
  {
    static long offset;
    @Implementation
    protected static long nativeGetSunsetTime(long now, double lat, double lon)
    {
      return offset == 0 ? -1 : now + offset;
    }
    @Implementation
    protected static String nativeFormatAltitude(double m)
    {
      return Math.round(m) + " m";
    }
  }

  @Implements(StringUtils.class)
  public static class Units
  {
    @Implementation
    protected static Distance nativeFormatDistance(double m)
    {
      return new Distance(m, String.valueOf(Math.round(m)), (byte) 0);
    }

    @Implementation
    protected static Pair<String, String> nativeFormatSpeedAndUnits(double mps)
    {
      return Pair.create("4", "km/h");
    }
  }

  @Test
  public void sheetShowsNamedStopSunsetAndRestoresNormalNavigation()
  {
    var context = new ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.MwmTheme);
    View root = LayoutInflater.from(context).inflate(R.layout.layout_nav_bottom, null);
    var card = new HikingCard(root);
    Location fix = new Location("gps");
    fix.setSpeed(1.1f);
    fix.setElapsedRealtimeNanos(SystemClock.elapsedRealtimeNanos());
    var p = new HikingProgress(1, 3, 2, "Pass", 500, 70, 0, 4000, 250, 180, 34, 109);
    LocalSun.offset = 3600;
    card.update(p, fix);
    assertEquals("Next · Pass", ((TextView) root.findViewById(R.id.hike_next)).getText().toString());
    assertTrue(((TextView) root.findViewById(R.id.hike_stage)).getText().toString().contains("Return leg"));
    assertTrue(((TextView) root.findViewById(R.id.hike_stage)).getText().toString().contains("4 km/h"));
    assertTrue(((TextView) root.findViewById(R.id.hike_sunset)).getText().toString().contains("after sunset"));
    assertEquals(View.GONE, root.findViewById(R.id.nav_standard_numbers).getVisibility());
    LocalSun.offset = 12 * 3600;
    card.update(p, fix);
    assertTrue(((TextView) root.findViewById(R.id.hike_sunset)).getText().toString().contains("before sunset"));
    LocalSun.offset = 0;
    card.update(p, fix);
    assertEquals(context.getString(R.string.hike_no_sunset),
                 ((TextView) root.findViewById(R.id.hike_sunset)).getText());
    fix.setElapsedRealtimeNanos(SystemClock.elapsedRealtimeNanos() - java.util.concurrent.TimeUnit.MINUTES.toNanos(2));
    card.update(p, fix);
    assertEquals(context.getString(R.string.hike_wait), ((TextView) root.findViewById(R.id.hike_next)).getText());
    card.update(p, null);
    assertEquals(View.GONE, root.findViewById(R.id.hike_details).getVisibility());
    assertEquals("", ((TextView) root.findViewById(R.id.hike_distance)).getText().toString());
    card.setExpanded(true);
    assertEquals(180f, root.findViewById(R.id.hike_chevron).getRotation(), 0f);
    card.hide();
    assertEquals(View.VISIBLE, root.findViewById(R.id.nav_standard_numbers).getVisibility());
    assertEquals(View.GONE, root.findViewById(R.id.hike_summary).getVisibility());
  }

  @Test
  public void tappingTheVisibleSummaryOpensAndCollapsesTheNavigationSheet()
  {
    try (var host = Robolectric.buildActivity(AppCompatActivity.class))
    {
      var activity = host.get();
      activity.setTheme(R.style.MwmTheme);
      host.setup();
      var coordinator = new CoordinatorLayout(activity);
      activity.setContentView(coordinator);
      var scrim = new View(activity);
      scrim.setId(R.id.nav_bottom_sheet_background);
      coordinator.addView(scrim);
      var sheet = new FrameLayout(activity);
      sheet.setId(R.id.nav_bottom_sheet);
      var lp = new CoordinatorLayout.LayoutParams(-1, -2);
      lp.setBehavior(new BottomSheetBehavior<>());
      coordinator.addView(sheet, lp);
      View bottom = LayoutInflater.from(activity).inflate(R.layout.layout_nav_bottom, sheet, false);
      sheet.addView(bottom);
      var menu = new NavMenu(activity, Mockito.mock(NavMenu.NavMenuListener.class), () -> {});
      // No GPS fix yet: the summary is already the same tappable header used while walking.
      menu.updateHiking(true, false);
      View header = bottom.findViewById(R.id.line_frame);
      assertTrue(header.performClick());
      assertEquals(BottomSheetBehavior.STATE_EXPANDED, menu.getBottomSheetState());
      assertTrue(header.performClick());
      assertEquals(BottomSheetBehavior.STATE_COLLAPSED, menu.getBottomSheetState());
    }
  }

  @Test
  public void walkingEstimateAccountsForClimbAndRestButDoesNotAddARestAtArrival()
  {
    assertEquals(3000, HikingTime.remainingSeconds(2000, 200, 0));
    assertEquals(4200, HikingTime.remainingSeconds(4000, -1, -1));
    assertEquals(0, HikingTime.remainingSeconds(0, 0, 0));
  }
}
