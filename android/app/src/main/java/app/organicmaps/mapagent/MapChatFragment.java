package app.organicmaps.mapagent;

import android.content.Context;
import android.os.Bundle;
import android.text.InputType;
import android.view.*;
import android.widget.*;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.*;
import androidx.appcompat.app.AlertDialog;
import androidx.fragment.app.Fragment;
import androidx.lifecycle.ViewModelProvider;
import app.organicmaps.R;
import app.organicmaps.sdk.bookmarks.data.BookmarkManager;
import java.io.IOException;
import org.json.*;

public final class MapChatFragment extends Fragment
{
  private MapChatModel model;
  private MapToolContext scope;
  private final ActivityResultLauncher<String[]> picker =
      registerForActivityResult(new ActivityResultContracts.OpenDocument(), uri -> {
        if (uri != null)
          model.attach(uri);
      });

  public MapChatFragment()
  {
    super(R.layout.map_chat);
  }

  @Override
  public void onViewCreated(@NonNull View v, @Nullable Bundle saved)
  {
    scope = MapToolContext.restore(requireArguments());
    model = new ViewModelProvider(this).get(MapChatModel.class);
    model.bind(scope);
    ((TextView) v.findViewById(R.id.chat_context))
        .setText(scope.title() == null || scope.title().isEmpty() ? getString(R.string.agent_map_center)
                                                                  : scope.title());
    v.findViewById(R.id.chat_back).setOnClickListener(b -> requireActivity().finish());
    v.findViewById(R.id.chat_settings).setOnClickListener(b -> connection());
    v.findViewById(R.id.chat_local).setOnClickListener(b -> {
      MapAssistantSheet sheet = new MapAssistantSheet();
      sheet.setArguments(scope.bundle());
      sheet.show(getParentFragmentManager(), "local-tools");
    });
    Button attach = v.findViewById(R.id.chat_attach);
    attach.setOnClickListener(b -> picker.launch(new String[] {"*/*"}));
    model.attachment().observe(
        getViewLifecycleOwner(),
        uri -> attach.setText(uri == null || uri.isEmpty() ? R.string.agent_attach : R.string.agent_attached));
    TextView history = v.findViewById(R.id.chat_history);
    ScrollView scroll = v.findViewById(R.id.chat_scroll);
    model.transcript().observe(getViewLifecycleOwner(), s -> {
      history.setText(s);
      scroll.post(() -> scroll.fullScroll(View.FOCUS_DOWN));
    });
    EditText input = v.findViewById(R.id.chat_draft);
    if (saved == null && model.draft() != null)
      input.setText(model.draft());
    Button send = v.findViewById(R.id.chat_send);
    send.setOnClickListener(b -> {
      if (MapGateway.load(requireContext()) == null)
      {
        connection();
        return;
      }
      model.send(scope, input.getText().toString());
      if (model.busy())
        input.setText("");
    });
    TextView status = v.findViewById(R.id.chat_status);
    model.status().observe(getViewLifecycleOwner(), s -> {
      status.setText(s == 0 ? (MapGateway.load(requireContext()) == null ? getString(R.string.agent_setup_needed) : "")
                            : getString(s));
      attach.setEnabled(!model.pending());
      input.setEnabled(!model.pending());
      send.setEnabled(!model.busy());
      v.findViewById(R.id.chat_settings).setEnabled(!model.busy());
      send.setText(model.pending() && !model.busy() ? R.string.agent_retry : R.string.agent_send);
    });
    View show = v.findViewById(R.id.chat_show);
    model.receipt().observe(getViewLifecycleOwner(), text -> {
      show.setVisibility(text.isEmpty() ? View.GONE : View.VISIBLE);
      show.setOnClickListener(b -> {
        try
        {
          JSONObject r = new JSONObject(text);
          boolean group = r.getString("type").equals("track_group");
          String ref = r.getString("reference");
          long id = group ? BookmarkManager.nativeFindImportedGpx(ref) : BookmarkManager.nativeFindWaypointRequest(ref);
          if (id < 0)
          {
            status.setText(R.string.agent_missing);
            return;
          }
          if (group)
            BookmarkManager.INSTANCE.showBookmarkCategoryOnMap(id);
          else
            BookmarkManager.INSTANCE.showBookmarkOnMap(id);
          requireActivity().finish();
        }
        catch (JSONException e)
        {
          status.setText(R.string.agent_failed);
        }
      });
    });
    if (model.pending() && !model.busy())
      model.send(scope, "");
  }

  @Override
  public void onStop()
  {
    if (getView() != null && !model.pending())
      model.draft(((EditText) requireView().findViewById(R.id.chat_draft)).getText().toString());
    super.onStop();
  }

  private void connection()
  {
    Context ctx = requireContext();
    MapGateway old = MapGateway.load(ctx);
    LinearLayout fields = new LinearLayout(ctx);
    fields.setOrientation(LinearLayout.VERTICAL);
    int padding = (int) (20 * getResources().getDisplayMetrics().density);
    fields.setPadding(padding, 0, padding, 0);
    EditText url = new EditText(ctx);
    url.setSingleLine();
    url.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
    url.setHint(R.string.agent_endpoint);
    if (old != null)
      url.setText(old.endpoint());
    fields.addView(url);
    EditText token = new EditText(ctx);
    token.setSingleLine();
    token.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
    token.setSaveEnabled(false);
    token.setHint(old == null ? R.string.agent_token : R.string.agent_keep_token);
    fields.addView(token);
    AlertDialog dialog = new AlertDialog.Builder(ctx)
                             .setTitle(R.string.agent_connection)
                             .setView(fields)
                             .setNegativeButton(android.R.string.cancel, null)
                             .setPositiveButton(android.R.string.ok, null)
                             .create();
    dialog.setOnShowListener(d -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(b -> {
      String secret = token.getText().toString();
      try
      {
        if (old != null && secret.isEmpty() && old.endpoint().equals(url.getText().toString().trim()))
          secret = old.token();
        MapGateway gateway = MapGateway.from(url.getText().toString(), secret);
        gateway.save(ctx);
        if (!gateway.equals(old))
          model.newConnection();
        dialog.dismiss();
      }
      catch (IOException | JSONException e)
      {
        url.setError(getString(R.string.agent_invalid_connection));
      }
    }));
    dialog.show();
  }
}
