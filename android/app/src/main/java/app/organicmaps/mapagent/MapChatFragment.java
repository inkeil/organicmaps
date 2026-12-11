package app.organicmaps.mapagent;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.*;
import android.widget.*;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.*;
import androidx.appcompat.app.AlertDialog;
import androidx.core.view.OneShotPreDrawListener;
import androidx.core.view.ViewCompat;
import androidx.fragment.app.Fragment;
import androidx.lifecycle.ViewModelProvider;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;
import app.organicmaps.MwmActivity;
import app.organicmaps.R;
import app.organicmaps.sdk.bookmarks.data.BookmarkManager;
import app.organicmaps.util.WindowInsetUtils;
import java.io.IOException;
import java.util.Locale;
import org.json.*;

public final class MapChatFragment extends Fragment
{
  private MapChatModel model;
  private MapToolContext scope;
  private EditText input;
  private ImageButton send;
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
    ViewCompat.setOnApplyWindowInsetsListener(
        v, WindowInsetUtils.PaddingInsetsListener.allSides(WindowInsetUtils.TYPE_SAFE_DRAWING));
    model = new ViewModelProvider(this).get(MapChatModel.class);
    model.bind(MapToolContext.restore(requireArguments()));
    if (saved == null && model.scope().forecastDate() != null && !model.pending() && !model.archiveOnly()
        && android.text.TextUtils.isEmpty(model.draft()))
      model.draft(getString(R.string.agent_prompt_forecast_date, model.scope().forecastDate()));
    input = v.findViewById(R.id.chat_draft);
    send = v.findViewById(R.id.chat_send);
    ChatMessagesAdapter adapter = new ChatMessagesAdapter(requireContext());
    RecyclerView history = v.findViewById(R.id.chat_history);
    history.setLayoutManager(new LinearLayoutManager(requireContext()));
    history.setItemAnimator(null);
    history.setAdapter(adapter);
    v.findViewById(R.id.chat_back).setOnClickListener(b -> requireActivity().finish());
    v.findViewById(R.id.chat_open_history)
        .setOnClickListener(b -> new ChatHistorySheet().show(getChildFragmentManager(), "chat-history"));
    getChildFragmentManager().setFragmentResultListener(ChatHistorySheet.RESULT, getViewLifecycleOwner(),
                                                        (key, data) -> {
                                                          if (!model.archiveOnly())
                                                            model.draft(input.getText().toString());
                                                          if (model.openHistory(data.getString("id", "")))
                                                          {
                                                            updateContext(v);
                                                            scrollToLatest(history);
                                                          }
                                                        });
    v.findViewById(R.id.chat_more).setOnClickListener(anchor -> {
      PopupMenu menu = new PopupMenu(requireContext(), anchor);
      if (!model.archiveOnly())
      {
        menu.getMenu().add(R.string.agent_browse_library).setOnMenuItemClickListener(item -> {
          submit(getString(R.string.agent_browse_library));
          return true;
        });
        if (!android.text.TextUtils.isEmpty(model.attachment().getValue()))
          menu.getMenu().add(R.string.agent_save_library).setOnMenuItemClickListener(item -> {
            submit(getString(R.string.agent_save_library));
            return true;
          });
      }
      if (!model.archiveOnly() && scope.trackId() >= 0)
        menu.getMenu().add(R.string.pack_open).setOnMenuItemClickListener(item -> {
          openPack(false);
          return true;
        });
      if (!model.archiveOnly())
        menu.getMenu().add(R.string.agent_local_tools).setOnMenuItemClickListener(item -> {
          MapAssistantSheet sheet = new MapAssistantSheet();
          sheet.setArguments(scope.bundle());
          sheet.show(getParentFragmentManager(), "local-tools");
          return true;
        });
      menu.getMenu()
          .add(R.string.agent_connection)
          .setEnabled(!model.archiveOnly())
          .setOnMenuItemClickListener(item -> {
            connection();
            return true;
          });
      menu.show();
    });
    View.OnClickListener attach = b -> picker.launch(new String[] {"*/*"});
    v.findViewById(R.id.chat_attach).setOnClickListener(attach);
    v.findViewById(R.id.chat_attached_chip).setOnClickListener(attach);
    model.attachment().observe(
        getViewLifecycleOwner(),
        uri
        -> v.findViewById(R.id.chat_attached_chip)
               .setVisibility(!model.archiveOnly() && uri != null && !uri.isEmpty() ? View.VISIBLE : View.GONE));
    model.transcript().observe(getViewLifecycleOwner(), rows -> {
      boolean follow = history.getScrollState() == RecyclerView.SCROLL_STATE_IDLE && !history.canScrollVertically(1);
      adapter.setMessages(rows);
      v.findViewById(R.id.chat_empty).setVisibility(rows.isEmpty() && !model.archiveOnly() ? View.VISIBLE : View.GONE);
      if (follow)
        scrollToLatest(history);
    });
    model.preview().observe(getViewLifecycleOwner(), text -> {
      boolean follow = history.getScrollState() == RecyclerView.SCROLL_STATE_IDLE && !history.canScrollVertically(1);
      adapter.setPartial(text);
      if (follow)
        scrollToLatest(history);
    });
    send.setOnClickListener(b -> submit(input.getText().toString()));
    input.addTextChangedListener(new TextWatcher() {
      public void beforeTextChanged(CharSequence text, int start, int count, int after) {}
      public void onTextChanged(CharSequence text, int start, int before, int count)
      {
        updateSend();
      }
      public void afterTextChanged(Editable text) {}
    });
    for (int id : new int[] {R.id.chat_prompt_weather, R.id.chat_prompt_tracks, R.id.chat_prompt_outdoors})
      v.findViewById(id).setOnClickListener(b -> submit(((TextView) b).getText().toString()));
    Button show = v.findViewById(R.id.chat_show);
    TextView status = v.findViewById(R.id.chat_status);
    model.status().observe(getViewLifecycleOwner(), id -> {
      int message = model.archiveOnly() ? R.string.agent_history_readonly : id;
      if (message == 0 && MapGateway.load(requireContext()) == null)
        message = R.string.agent_setup_needed;
      status.setText(message == 0 ? "" : getString(message));
      status.setVisibility(message == 0 ? View.GONE : View.VISIBLE);
      input.setEnabled(!model.pending());
      v.findViewById(R.id.chat_attach).setEnabled(!model.pending());
      v.findViewById(R.id.chat_attached_chip).setEnabled(!model.pending());
      v.findViewById(R.id.chat_more).setEnabled(!model.busy());
      v.findViewById(R.id.chat_open_history).setEnabled(!model.busy());
      show.setEnabled(!Boolean.TRUE.equals(show.getTag()) || (!model.busy() && !model.pending()));
      updateSend();
    });
    updateContext(v);
    model.receipt().observe(getViewLifecycleOwner(), text -> {
      show.setVisibility(text == null || text.isEmpty() || model.archiveOnly() ? View.GONE : View.VISIBLE);
      String type = "";
      boolean retryBatch = false;
      if (text != null && !text.isEmpty())
        try
        {
          JSONObject receipt = new JSONObject(text);
          type = receipt.optString("type");
          retryBatch = receipt.optBoolean("retry");
        }
        catch (JSONException ignored) { /* Older receipt. */ }
      boolean sharing = "track_sharing".equals(type);
      boolean batch = LocalTrackBatch.TYPE.equals(type);
      show.setTag(sharing || batch);
      show.setEnabled(!(sharing || batch) || (!model.busy() && !model.pending()));
      show.setText(retryBatch                      ? R.string.batch_retry
                   : batch                         ? R.string.batch_review
                   : sharing                       ? R.string.agent_review_sharing
                   : "offline_pack".equals(type) ? R.string.pack_open
                                                   : R.string.search_show_on_map);
      show.setOnClickListener(b -> {
        try
        {
          JSONObject r = new JSONObject(text);
          if (batch)
          {
            boolean share = r.getBoolean("shared");
            new AlertDialog.Builder(requireContext())
                .setTitle(
                    getString(share ? R.string.batch_share_title : R.string.batch_upload_title, r.getInt("count")))
                .setMessage(share ? R.string.batch_share_audience : R.string.batch_private_audience)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(share ? R.string.share : R.string.batch_upload,
                                   (dialog, which) -> model.applyBatch(text))
                .show();
            return;
          }
          if (sharing)
          {
            boolean publish = r.getBoolean("shared");
            new AlertDialog.Builder(requireContext())
                .setTitle(r.getString("name"))
                .setMessage(publish ? R.string.agent_share_audience : R.string.agent_unshare_audience)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(publish ? R.string.share : R.string.agent_unshare,
                                   (dialog, which) -> model.applySharing(text))
                .show();
            return;
          }
          if ("offline_pack".equals(r.optString("type")))
          {
            openPack(false);
            return;
          }
          boolean group = r.getString("type").equals("track_group");
          String ref = r.getString("reference");
          long id = group ? BookmarkManager.nativeFindImportedGpx(ref) : BookmarkManager.nativeFindWaypointRequest(ref);
          if (id < 0)
          {
            status.setVisibility(View.VISIBLE);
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
          status.setVisibility(View.VISIBLE);
          status.setText(R.string.agent_failed);
        }
      });
    });
    if (!model.archiveOnly() && model.pending() && !model.busy())
      model.send(scope, "");
  }

  private void updateContext(View root)
  {
    scope = model.scope();
    View location = root.findViewById(R.id.chat_location);
    TextView heading = root.findViewById(R.id.chat_context);
    TextView coordinates = root.findViewById(R.id.chat_coordinates);
    boolean located = model.hasOriginalLocation();
    coordinates.setVisibility(located ? View.VISIBLE : View.GONE);
    root.findViewById(R.id.chat_location_arrow).setVisibility(located ? View.VISIBLE : View.GONE);
    if (located)
    {
      String name = scope.title();
      if (name == null || name.trim().isEmpty())
        name = getString(switch (scope.source()) {
          case "track" -> R.string.agent_track_point;
          case "map_center" -> R.string.agent_map_center;
          default -> R.string.weather_title_point;
        });
      String pointName = name;
      heading.setText(getString(R.string.agent_question_location, name));
      String position = String.format(Locale.ROOT, "%.5f°%s, %.5f°%s", Math.abs(scope.lat()),
                                      scope.lat() < 0 ? "S" : "N", Math.abs(scope.lon()), scope.lon() < 0 ? "W" : "E");
      coordinates.setText(scope.selectedMeters() < 0
                              ? position
                              : getString(R.string.agent_track_coordinates, position, scope.selectedMeters() / 1000));
      if (scope.forecastDate() != null)
        coordinates.append(" · " + scope.forecastDate());
      location.setOnClickListener(v -> {
        Uri pin = Uri.parse("om://map")
                      .buildUpon()
                      .appendQueryParameter("ll", scope.lat() + "," + scope.lon())
                      .appendQueryParameter("n", pointName)
                      .appendQueryParameter("z", "16")
                      .build();
        Intent map = new Intent(Intent.ACTION_VIEW, pin, requireContext(), MwmActivity.class)
                         .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        startActivity(map);
        requireActivity().finish();
      });
      location.setContentDescription(heading.getText() + ", " + coordinates.getText() + ", "
                                     + getString(R.string.search_show_on_map));
    }
    else
    {
      heading.setText(R.string.agent_location_missing);
      location.setOnClickListener(null);
      location.setContentDescription(null);
    }
    location.setClickable(located);
    ((TextView) root.findViewById(R.id.chat_prompt_weather))
        .setText(scope.source().equals("track") ? R.string.agent_prompt_track_weather : R.string.agent_prompt_weather);
    if (scope.forecastDate() != null)
      ((TextView) root.findViewById(R.id.chat_prompt_weather))
          .setText(getString(R.string.agent_prompt_forecast_date, scope.forecastDate()));
    ((TextView) root.findViewById(R.id.chat_prompt_tracks))
        .setText(scope.source().equals("track") ? R.string.agent_prompt_pace : R.string.agent_prompt_tracks);
    ((TextView) root.findViewById(R.id.chat_prompt_outdoors))
        .setText(scope.source().equals("track") ? R.string.agent_prompt_climb : R.string.agent_prompt_weekend);
    root.findViewById(R.id.chat_composer).setVisibility(model.archiveOnly() ? View.GONE : View.VISIBLE);
    input.setText(model.draft());
    input.setSelection(input.length());
    updateSend();
  }

  private void updateSend()
  {
    boolean retry = model.pending() && !model.busy();
    send.setImageResource(retry ? R.drawable.ic_chat_retry : R.drawable.ic_chat_send);
    send.setContentDescription(getString(retry ? R.string.agent_retry : R.string.agent_send));
    send.setEnabled(!model.busy() && (retry || !input.getText().toString().trim().isEmpty()));
  }

  private void scrollToLatest(RecyclerView list)
  {
    LinearLayoutManager layout = (LinearLayoutManager) list.getLayoutManager();
    int last = layout.getItemCount() - 1;
    if (last < 0)
      return;
    if (layout.findViewByPosition(last) == null)
      list.scrollToPosition(last);
    OneShotPreDrawListener.add(list, () -> {
      View row = layout.findViewByPosition(last);
      if (row != null && list.getScrollState() == RecyclerView.SCROLL_STATE_IDLE)
        list.scrollBy(0, Math.max(0, layout.getDecoratedBottom(row) + list.getPaddingBottom() - list.getHeight()));
    });
  }

  static boolean isPackCommand(String text)
  {
    String command = text.trim().toLowerCase(Locale.ROOT).replaceAll("[\\s，,。！!.]+", "");
    return command.matches("(?:请|請)?(?:帮我|幫我)?(?:把|将|將)?(?:这条|這條|当前|當前)?(?:轨迹|軌跡|线路|線路|路线|路線|线|線)?"
        + "(?:相关|相關)?的?(?:离线|離線)(?:资料|資料|数据|數據)(?:都|全部|全)?(?:缓存|快取|緩存|下载|下載|准备|準備)好?")
        || command.matches("(?:请|請)?(?:帮我|幫我)?(?:缓存|快取|緩存|下载|下載|准备|準備)(?:好)?(?:这条|這條)?(?:轨迹|軌跡|路线|路線|线|線)?的?(?:离线|離線)(?:资料|資料|数据|數據)")
        || command.equals("prepareofflinedata") || command.equals("cachethistrackoffline");
  }

  private boolean openPack(boolean start)
  {
    var track = MapAgentTools.selectedTrack(scope);
    if (track == null)
    {
      Toast.makeText(requireContext(), R.string.agent_reselect, Toast.LENGTH_LONG).show();
      return false;
    }
    app.organicmaps.weather.OfflineTrackDialog.open(getParentFragmentManager(), track, start);
    return true;
  }

  private void submit(String question)
  {
    if (!model.pending() && !model.archiveOnly() && isPackCommand(question))
    {
      boolean opened = openPack(true);
      model.offlineMessage(question, opened ? R.string.pack_chat_started : R.string.agent_reselect);
      input.setText("");
      return;
    }
    if (MapGateway.load(requireContext()) == null)
    {
      if (!question.equals(input.getText().toString()))
        input.setText(question);
      connection();
      return;
    }
    if (model.send(scope, question))
    {
      input.setText("");
      scrollToLatest(requireView().findViewById(R.id.chat_history));
    }
  }

  @Override
  public void onStop()
  {
    if (getView() != null && !model.archiveOnly())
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
