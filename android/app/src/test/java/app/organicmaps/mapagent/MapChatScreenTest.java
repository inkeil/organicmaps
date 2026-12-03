package app.organicmaps.mapagent;

import static org.junit.Assert.*;

import android.app.Application;
import android.content.Context;
import android.graphics.*;
import android.text.Spanned;
import android.view.*;
import android.widget.*;
import androidx.fragment.app.FragmentActivity;
import androidx.recyclerview.widget.RecyclerView;
import app.organicmaps.R;
import io.noties.markwon.core.spans.StrongEmphasisSpan;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.UUID;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.annotation.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, application = Application.class, qualifiers = "zh-rCN-w360dp-h780dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class MapChatScreenTest
{
  private static void measure(View view, int width, int height)
  {
    view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                 View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY));
    view.layout(0, 0, width, height);
  }

  private static void snapshot(View view, String name) throws Exception
  {
    String directory = System.getenv("MAP_CHAT_SCREENSHOTS");
    if (directory == null)
      return;
    Bitmap bitmap = Bitmap.createBitmap(view.getWidth(), view.getHeight(), Bitmap.Config.ARGB_8888);
    view.draw(new Canvas(bitmap));
    try (OutputStream out = new FileOutputStream(new File(directory, name + ".png")))
    {
      bitmap.compress(Bitmap.CompressFormat.PNG, 100, out);
    }
  }

  @Test
  public void conversationUsesReadableMessageRowsAndVisibleHistory() throws Exception
  {
    try (var host = Robolectric.buildActivity(FragmentActivity.class))
    {
      host.get().setTheme(R.style.MwmTheme);
      var activity = host.setup().get();
      var scope = new MapToolContext("selected_point", "香山公园北门", 39.99462, 116.19914, -1, 0, -1, "test");
      var gateway = MapGateway.from("https://example.org", "test-only-test-only-test-only-test-only");
      gateway.save(activity);
      File dir = ChatArchive.directory(activity);
      assertTrue(dir.isDirectory() || dir.mkdirs());
      JSONObject old = new JSONObject()
                           .put("session", UUID.randomUUID().toString())
                           .put("gatewayIdentity", gateway.identity())
                           .put("history", "你\n今天会下雨吗？\n\n地图助手\n今天预计不会下雨。\n\n- "
                                               + "**气温**：3–12°C\n- **降雨概率**：0%\n- **日落**：17:37");
      Files.write(new File(dir, ChatArchive.key(scope)).toPath(), old.toString().getBytes(StandardCharsets.UTF_8));
      MapChatFragment chat = new MapChatFragment();
      chat.setArguments(scope.bundle());
      activity.getSupportFragmentManager().beginTransaction().add(android.R.id.content, chat).commitNow();
      View root = chat.requireView();
      measure(root, 720, 1480);
      Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
      measure(root, 720, 1480);
      RecyclerView list = root.findViewById(R.id.chat_history);
      assertEquals(2, list.getAdapter().getItemCount());
      TextView answer = list.findViewHolderForAdapterPosition(1).itemView.findViewById(R.id.chat_message_body);
      assertFalse(answer.getText().toString().contains("**"));
      assertTrue(answer.getText() instanceof Spanned);
      assertEquals(3, ((Spanned) answer.getText()).getSpans(0, answer.length(), StrongEmphasisSpan.class).length);
      assertTrue(answer.getTextSize() >= 16 * root.getResources().getDisplayMetrics().scaledDensity);
      assertTrue(list.getChildCount() > 0);
      assertEquals(View.VISIBLE, root.findViewById(R.id.chat_open_history).getVisibility());
      assertEquals(View.GONE, root.findViewById(R.id.chat_empty).getVisibility());
      assertFalse(root.findViewById(R.id.chat_send).isEnabled());
      assertTrue(((TextView) root.findViewById(R.id.chat_context)).getText().toString().contains(scope.title()));
      assertEquals("39.99462°N, 116.19914°E",
                   ((TextView) root.findViewById(R.id.chat_coordinates)).getText().toString());
      snapshot(root, "conversation");
      root.findViewById(R.id.chat_open_history).performClick();
      chat.getChildFragmentManager().executePendingTransactions();
      var sheet = (ChatHistorySheet) chat.getChildFragmentManager().findFragmentByTag("chat-history");
      assertNotNull(sheet);
      sheet.dismissNow();
      root.findViewById(R.id.chat_location).performClick();
      var map = Shadows.shadowOf(activity).getNextStartedActivity();
      assertEquals(app.organicmaps.MwmActivity.class.getName(), map.getComponent().getClassName());
      assertEquals("39.99462,116.19914", map.getData().getQueryParameter("ll"));
      assertEquals(scope.title(), map.getData().getQueryParameter("n"));
    }
  }

  @Test
  @Config(sdk = 33, qualifiers = "zh-rCN-w640dp-h360dp-land-night-xhdpi")
  public void darkLandscapeLeavesRoomForConversationAndComposer()
  {
    Context ctx = new ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.MwmTheme);
    View root = LayoutInflater.from(ctx).inflate(R.layout.map_chat, null);
    measure(root, 1280, 640);
    TextView draft = root.findViewById(R.id.chat_draft);
    View header = root.findViewById(R.id.chat_open_history);
    View history = root.findViewById(R.id.chat_history);
    assertTrue(ctx.getResources().getColor(R.color.chat_ink, ctx.getTheme())
               != ctx.getResources().getColor(R.color.chat_surface, ctx.getTheme()));
    assertTrue(history.getHeight() > header.getHeight());
    assertTrue(draft.getWidth() > 300);
    assertTrue(header.getRight() <= root.getWidth());
  }

  @Test
  public void pointShowsTwoLabeledActionsImmediatelyBelowTheTitle() throws Exception
  {
    try (var host = Robolectric.buildActivity(FragmentActivity.class))
    {
      host.get().setTheme(R.style.MwmTheme);
      var ctx = host.setup().get();
      var preview = (LinearLayout) ctx.getLayoutInflater().inflate(R.layout.place_page_preview, null);
      ((TextView) preview.findViewById(R.id.tv__title)).setText("华山北峰");
      ((TextView) preview.findViewById(R.id.tv__subtitle)).setText("山峰 · 1,614 米");
      for (int id : new int[] {R.id.tv__secondary_title, R.id.tv__address, R.id.direction_frame,
                               R.id.osm_description_container, R.id.category_container, R.id.ll__place_route_ref})
        preview.findViewById(id).setVisibility(View.GONE);
      android.util.TypedValue surface = new android.util.TypedValue();
      ctx.getTheme().resolveAttribute(R.attr.ppBackground, surface, true);
      if (surface.resourceId != 0)
        preview.setBackgroundResource(surface.resourceId);
      else
        preview.setBackgroundColor(surface.data);
      ctx.setContentView(preview);
      Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
      preview.measure(View.MeasureSpec.makeMeasureSpec(640, View.MeasureSpec.EXACTLY),
                      View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
      preview.layout(0, 0, 640, preview.getMeasuredHeight());
      View row = preview.findViewById(R.id.place_page_outdoor_actions);
      View title = (View) preview.findViewById(R.id.title_container).getParent();
      assertEquals(preview.indexOfChild(title) + 1, preview.indexOfChild(row));
      assertTrue(row.getTop() >= title.getBottom());
      var weather = (com.google.android.material.button.MaterialButton) row.findViewById(R.id.place_page_weather);
      var ask = (com.google.android.material.button.MaterialButton) row.findViewById(R.id.place_page_assistant);
      assertEquals(ctx.getString(R.string.weather_here), weather.getText());
      assertEquals(ctx.getString(R.string.agent_ask_place), ask.getText());
      for (var button : new com.google.android.material.button.MaterialButton[] {weather, ask})
      {
        assertTrue(button.isClickable());
        assertNotNull(button.getIcon());
        assertNotNull(button.getCompoundDrawablesRelative()[0]);
        assertTrue(button.getHeight() >= 48 * ctx.getResources().getDisplayMetrics().density);
        assertEquals(1, button.getLineCount());
      }
      assertTrue(ask.getLeft() > weather.getRight());
      snapshot(preview, "outdoor-actions");
    }
  }

  @Test
  public void chatIsFirstInPortraitMapToolbar() throws Exception
  {
    checkMapToolbar();
  }

  @Test
  @Config(sdk = 33, qualifiers = "zh-rCN-w640dp-h360dp-land-night-xhdpi")
  public void chatIsFirstInLandscapeMapToolbar() throws Exception
  {
    checkMapToolbar();
  }

  private void checkMapToolbar() throws Exception
  {
    Context ctx = new ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.MwmTheme);
    LayoutInflater inflater = LayoutInflater.from(ctx);
    View bottom = inflater.inflate(R.layout.map_buttons_bottom, null);
    int width = Math.round(300 * ctx.getResources().getDisplayMetrics().density);
    bottom.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                   View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
    bottom.layout(0, 0, width, bottom.getMeasuredHeight());
    Button chat = bottom.findViewById(R.id.map_chat_button);
    assertEquals(ctx.getString(R.string.agent_chat_button), chat.getText());
    assertEquals(ctx.getString(R.string.agent_title), chat.getContentDescription());
    assertTrue(chat.isClickable());
    assertNotNull(chat.getCompoundDrawablesRelative()[1]);
    assertTrue(chat.getWidth() >= ctx.getResources().getDimensionPixelSize(R.dimen.map_button_size));
    assertTrue(chat.getHeight() >= ctx.getResources().getDimensionPixelSize(R.dimen.map_button_size));
    View search = bottom.findViewById(R.id.btn_search);
    View bookmarks = bottom.findViewById(R.id.btn_bookmarks);
    View menu = bottom.findViewById(R.id.menu_button);
    assertTrue(chat.getRight() <= search.getLeft());
    assertTrue(search.getRight() <= bookmarks.getLeft());
    assertTrue(bookmarks.getRight() <= menu.getLeft());
    assertNull(inflater.inflate(R.layout.map_buttons_layers, null).findViewById(R.id.map_chat_button));
    snapshot(bottom, "chat-toolbar-" + ctx.getResources().getConfiguration().orientation);
  }

  @Test
  public void mapWeatherButtonKeepsItsConditionColors() throws Exception
  {
    Context ctx = new ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.MwmTheme);
    View map = LayoutInflater.from(ctx).inflate(R.layout.map_buttons_layers, null);
    measure(map, 600, 260);
    var weather = (ImageView) map.findViewById(R.id.weather_button);
    assertNull(weather.getImageTintList());
    var icon = weather.getDrawable();
    var bitmap = Bitmap.createBitmap(80, 80, Bitmap.Config.ARGB_8888);
    Rect bounds = icon.copyBounds();
    icon.setBounds(0, 0, 80, 80);
    icon.draw(new Canvas(bitmap));
    boolean blue = false, gold = false;
    for (int y = 0; y < 80; y++)
      for (int x = 0; x < 80; x++)
      {
        int c = bitmap.getPixel(x, y);
        if (Color.alpha(c) > 240)
        {
          blue |= Color.blue(c) - Color.red(c) > 24;
          gold |= Color.red(c) - Color.blue(c) > 80;
        }
      }
    icon.setBounds(bounds);
    assertTrue(blue && gold);
    snapshot(map, "map-controls");
  }
}
