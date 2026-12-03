package app.organicmaps.help;

import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mockStatic;

import android.app.Application;
import android.view.View;
import androidx.fragment.app.FragmentActivity;
import app.organicmaps.R;
import app.organicmaps.sdk.Framework;
import java.util.Date;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, application = Application.class)
public class HelpFragmentTest
{
  @Test
  @Config(qualifiers = "port")
  public void portraitHelpLinks()
  {
    checkHelpLinks();
  }

  @Test
  @Config(qualifiers = "land")
  public void landscapeHelpLinks()
  {
    checkHelpLinks();
  }

  private void checkHelpLinks()
  {
    try (var framework = mockStatic(Framework.class); var activity = Robolectric.buildActivity(FragmentActivity.class))
    {
      framework.when(Framework::getDataVersion).thenReturn(new Date(0));
      var host = activity.get();
      host.setTheme(R.style.MwmTheme);
      activity.setup();
      var fragment = new HelpFragment();
      host.getSupportFragmentManager().beginTransaction().add(android.R.id.content, fragment).commitNow();
      View view = fragment.requireView();
      for (int id : new int[] {R.id.faq, R.id.report, R.id.github, R.id.openstreetmap, R.id.copyright})
        assertTrue(view.findViewById(id).hasOnClickListeners());
      for (String name : new String[] {"donate", "support_us", "telegram", "instagram", "facebook", "twitter", "matrix",
                                       "mastodon"})
      {
        int id = host.getResources().getIdentifier(name, "id", host.getPackageName());
        assertNull(name, view.findViewById(id));
      }
    }
  }
}
