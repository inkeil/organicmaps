package app.organicmaps.mapagent;

import androidx.fragment.app.Fragment;
import app.organicmaps.base.BaseMwmFragmentActivity;

public final class MapChatActivity extends BaseMwmFragmentActivity
{
  @Override
  protected Class<? extends Fragment> getFragmentClass()
  {
    return MapChatFragment.class;
  }
}
