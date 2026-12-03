package app.organicmaps.mapagent;

import android.os.Bundle;
import android.view.*;
import android.widget.*;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.lifecycle.ViewModelProvider;
import app.organicmaps.R;
import app.organicmaps.sdk.bookmarks.data.BookmarkManager;
import com.google.android.material.bottomsheet.BottomSheetDialogFragment;
import java.text.NumberFormat;
import java.text.ParsePosition;
import java.util.Locale;
import org.json.*;

public final class MapAssistantSheet extends BottomSheetDialogFragment
{
  private MapToolContext scope;
  private MapToolViewModel model;
  private final ActivityResultLauncher<String[]> picker =
      registerForActivityResult(new ActivityResultContracts.OpenDocument(), uri -> {
        if (uri != null)
          model.attach(requireContext(), uri);
      });

  @Override
  public View onCreateView(@NonNull LayoutInflater inflater, ViewGroup container, Bundle saved)
  {
    return inflater.inflate(R.layout.map_assistant_sheet, container, false);
  }

  @Override
  public void onViewCreated(@NonNull View v, Bundle saved)
  {
    scope = MapToolContext.restore(requireArguments());
    model = new ViewModelProvider(this).get(MapToolViewModel.class);
    EditText distance = v.findViewById(R.id.agent_distance);
    distance.setVisibility(scope.trackId() == -1 ? View.GONE : View.VISIBLE);
    TextView header = v.findViewById(R.id.agent_context);
    MapAgentTools.call(requireContext(), scope, "", "get_map_context", new JSONObject(), null, r -> {
      JSONObject selected = r.optJSONObject("context");
      if (selected == null)
        return;
      String coords = String.format(Locale.getDefault(), "%.5f°, %.5f°", scope.lat(), scope.lon());
      String title = selected.optString("title", "");
      if (title.isEmpty())
        title =
            getString(scope.source().equals("map_center") ? R.string.agent_map_center : R.string.weather_title_point);
      header.setText(scope.source().equals("track")
                         ? getString(R.string.agent_track_summary, title, scope.length() / 1000) + "\n" + coords
                         : title + " · " + coords);
      JSONObject analysis = selected.optJSONObject("climb_analysis");
      JSONObject climb = analysis == null ? null : analysis.optJSONObject("most_ascent_1000m");
      if (climb != null && climb.optDouble("ascent_m") > 0)
        header.append("\n"
                      + getString(R.string.agent_local_climb, climb.optDouble("length_m"),
                                  climb.optDouble("start_m") / 1000, climb.optDouble("end_m") / 1000,
                                  climb.optDouble("ascent_m")));
      JSONObject plan = selected.optJSONObject("hiking_plan");
      if (plan != null)
      {
        if (!plan.optBoolean("elevation_available"))
          header.append("\n" + getString(R.string.agent_climb_missing));
        header.append(
            "\n" + getString(R.string.agent_local_pace, plan.optInt("moving_min"), plan.optInt("break_total_min")));
      }
    });
    v.findViewById(R.id.agent_import).setOnClickListener(b -> picker.launch(new String[] {"*/*"}));
    Button importAttached = v.findViewById(R.id.agent_import_attached);
    model.document().observe(getViewLifecycleOwner(),
                             document -> importAttached.setVisibility(document == null ? View.GONE : View.VISIBLE));
    model.attachmentName().observe(getViewLifecycleOwner(),
                                   name
                                   -> importAttached.setText(name == null || name.trim().isEmpty()
                                                                 ? getString(R.string.agent_import)
                                                                 : getString(R.string.agent_import_named, name)));
    importAttached.setOnClickListener(b -> model.importAttachment(requireContext().getApplicationContext(), scope));
    v.findViewById(R.id.agent_add).setOnClickListener(b -> {
      try
      {
        RadioGroup kind = v.findViewById(R.id.agent_kind);
        EditText note = v.findViewById(R.id.agent_note);
        JSONObject args = new JSONObject()
                              .put("kind", kind.getCheckedRadioButtonId() == R.id.agent_hazard ? "hazard" : "water")
                              .put("note", note.getText().toString().trim());
        String km = distance.getText().toString().trim();
        if (scope.trackId() != -1 && !km.isEmpty())
        {
          NumberFormat format = NumberFormat.getNumberInstance();
          format.setGroupingUsed(false);
          ParsePosition pos = new ParsePosition(0);
          Number parsed = format.parse(km, pos);
          if (parsed == null || pos.getIndex() != km.length() || !Double.isFinite(parsed.doubleValue() * 1000))
          {
            distance.setError(getString(R.string.agent_outside));
            return;
          }
          args.put("distance_m", parsed.doubleValue() * 1000);
        }
        model.add(requireContext(), scope, args);
      }
      catch (JSONException e)
      {
        throw new AssertionError(e);
      }
    });
    model.result().observe(getViewLifecycleOwner(), text -> render(v, text));
    model.resume(requireContext().getApplicationContext(), scope);
  }

  private void render(View v, String json)
  {
    TextView status = v.findViewById(R.id.agent_status);
    View show = v.findViewById(R.id.agent_show);
    v.findViewById(R.id.agent_import_attached).setEnabled(!model.importing());
    v.findViewById(R.id.agent_add).setEnabled(!model.importing());
    v.findViewById(R.id.agent_import).setEnabled(!model.importing());
    show.setVisibility(View.GONE);
    if (json.isEmpty())
    {
      status.setText(model.importing() ? getString(R.string.agent_importing) : "");
      return;
    }
    try
    {
      JSONObject result = new JSONObject(json);
      if (!result.optBoolean("ok"))
      {
        status.setText(switch (result.optString("error")) {
          case "outside_track" -> R.string.agent_outside;
          case "track_unavailable", "track_required" -> R.string.agent_reselect;
          case "bookmarks_loading" -> R.string.agent_loading;
          case "gpx_import_failed", "attachment_required" -> R.string.agent_invalid_gpx;
          default -> R.string.agent_failed;
        });
        return;
      }
      boolean group = result.getString("type").equals("track_group");
      status.setText(group ? R.string.agent_imported : R.string.agent_saved);
      String ref = result.getString("reference");
      show.setVisibility(View.VISIBLE);
      show.setOnClickListener(b -> {
        long id = group ? BookmarkManager.nativeFindImportedGpx(ref) : BookmarkManager.nativeFindWaypointRequest(ref);
        if (id < 0)
        {
          status.setText(R.string.agent_missing);
          show.setVisibility(View.GONE);
          return;
        }
        dismiss();
        if (group)
          BookmarkManager.INSTANCE.showBookmarkCategoryOnMap(id);
        else
          BookmarkManager.INSTANCE.showBookmarkOnMap(id);
        if (getActivity() instanceof MapChatActivity activity)
          activity.finish();
      });
    }
    catch (JSONException e)
    {
      status.setText(R.string.agent_failed);
    }
  }
}
