package app.organicmaps.mapagent;

import android.graphics.Color;
import androidx.activity.SystemBarStyle;
import androidx.annotation.NonNull;
import androidx.fragment.app.Fragment;
import app.organicmaps.base.BaseMwmFragmentActivity;

public final class MapChatActivity extends BaseMwmFragmentActivity
{
  @NonNull
  @Override
  protected SystemBarStyle getStatusBarStyle()
  {
    return SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT);
  }

  @Override
  protected Class<? extends Fragment> getFragmentClass()
  {
    return MapChatFragment.class;
  }
}
