package app.organicmaps.mapagent;

import static org.junit.Assert.*;

import android.app.Application;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.text.Spanned;
import android.text.style.StrikethroughSpan;
import android.text.style.URLSpan;
import android.view.*;
import android.widget.*;
import app.organicmaps.R;
import io.noties.markwon.core.spans.*;
import io.noties.markwon.ext.tasklist.TaskListSpan;
import java.io.File;
import java.io.FileOutputStream;
import java.util.List;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.annotation.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, application = Application.class, qualifiers = "zh-rCN-w360dp-h780dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class ChatMarkdownTest
{
  private Context ctx;
  private ChatMessagesAdapter adapter;
  private ChatMessagesAdapter.Holder holder;
  private LinearLayout bubble;
  private static final String FENCE = "```";

  @Before
  public void setup()
  {
    ctx = new ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.MwmTheme);
    adapter = new ChatMessagesAdapter(ctx);
    holder = adapter.onCreateViewHolder(new FrameLayout(ctx), 0);
    bubble = holder.bubble;
  }

  private TextView render(String source)
  {
    adapter.setMessages(List.of(new ChatArchive.Message(false, source)));
    adapter.onBindViewHolder(holder, 0);
    return (TextView) bubble.getChildAt(0);
  }

  private static <T> T[] spans(TextView view, Class<T> type)
  {
    Spanned spanned = (Spanned) view.getText();
    return spanned.getSpans(0, spanned.length(), type);
  }

  private void layout()
  {
    View view = holder.itemView;
    view.measure(View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.EXACTLY),
                 View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
    view.layout(0, 0, view.getMeasuredWidth(), view.getMeasuredHeight());
  }

  @Test
  public void richTextPreservesChineseEmphasisAndVerbatimCode()
  {
    TextView body = render("## 装备\n\n**提示：**带水。<br>下一行\n\n- [x] 水壶\n- [ ] 帽子\n\n~~旧线~~\n\n1. 出发\n\n"
                           + "`**提示：**带水`\n\n" + FENCE + "xml\n<gpx>**保留**</gpx>\n" + FENCE);
    assertEquals(1, spans(body, HeadingSpan.class).length);
    assertEquals(1, spans(body, StrongEmphasisSpan.class).length);
    assertEquals(2, spans(body, TaskListSpan.class).length);
    assertEquals(1, spans(body, StrikethroughSpan.class).length);
    assertEquals(1, spans(body, OrderedListItemSpan.class).length);
    assertEquals(1, spans(body, CodeSpan.class).length);
    assertEquals(1, spans(body, CodeBlockSpan.class).length);
    assertTrue(body.getText().toString().contains("带水。\n下一行"));
    assertTrue(body.getText().toString().contains("<gpx>**保留**</gpx>"));
    assertTrue(body.getText().toString().contains("**提示：**带水"));
  }

  @Test
  public void structuredDataAndLinksUseTheirOwnFormats()
  {
    TextView body = render("{\"track_id\":12345678901234567890,\"note\":\"a,{b}\",\"points\":[1,2]}");
    assertTrue(body.getText().toString().contains("\n  \"track_id\": 12345678901234567890"));
    assertTrue(body.getText().toString().contains("\"a,{b}\""));
    assertEquals(1, spans(body, CodeBlockSpan.class).length);
    assertTrue(
        render("<gpx><trk><name>**原文**</name></trk></gpx>").getText().toString().contains("<name>**原文**</name>"));
    body = render("来源 [预报](https://open-meteo.com/) 和 https://example.org/path "
                  + "。\n\n![路线示意图](https://example.org/map.png)");
    assertEquals(3, spans(body, URLSpan.class).length);
    assertNotNull(body.getMovementMethod());
    assertTrue(body.getText().toString().contains("路线示意图"));
    assertNull(Shadows.shadowOf(RuntimeEnvironment.getApplication()).getNextStartedActivity());
    spans(body, URLSpan.class)[0].onClick(body);
    assertEquals("https",
                 Shadows.shadowOf(RuntimeEnvironment.getApplication()).getNextStartedActivity().getData().getScheme());
    body = render("[![路线图](https://example.org/thumb.png)](https://example.org/route)");
    assertEquals(1, spans(body, URLSpan.class).length);
    assertEquals("https://example.org/route", spans(body, URLSpan.class)[0].getURL());
  }

  @Test
  public void streamedAndArchivedTablesScrollWithoutMovingTheirSurroundingText() throws Exception
  {
    String start =
        FENCE + "markdown\n## 山脊线 · 周六\n\n| 地点 | 时刻 | 温度 | 降水概率 | 阵风 | 日落 |\n"
        + "| :--- | :---: | ---: | ---: | ---: | ---: |\n| 起点 | 08:00 | **5 °C** | 10% | 15 km/h | 17:30 |";
    adapter.setPartial(start);
    adapter.onBindViewHolder(holder, 0);
    assertEquals(2, bubble.getChildCount());
    ChatTableView scroll = (ChatTableView) bubble.getChildAt(1);
    TableLayout grid = (TableLayout) scroll.getChildAt(0);
    assertEquals(2, grid.getChildCount());
    String full = start + "\n| 最高点 | 14:00 | −2 °C | 35% | 42 km/h | 17:31 |\n\n> 山脊风大，注意保暖。\n" + FENCE;
    adapter.setPartial(full);
    adapter.onBindViewHolder(holder, 0);
    assertSame(scroll, bubble.getChildAt(1));
    assertEquals(3, grid.getChildCount());
    layout();
    assertTrue(grid.getWidth() > scroll.getWidth());
    TableRow row = (TableRow) grid.getChildAt(1);
    assertEquals(1, spans((TextView) row.getChildAt(2), StrongEmphasisSpan.class).length);
    assertTrue(((TextView) bubble.getChildAt(2)).getText().toString().contains("山脊风大"));

    adapter.setPartial("");
    render(full);
    assertEquals(3, bubble.getChildCount());
    assertEquals(3, grid.getChildCount());
    String dir = System.getenv("MAP_CHAT_SCREENSHOTS");
    if (dir != null)
    {
      layout();
      View v = holder.itemView;
      Bitmap image = Bitmap.createBitmap(v.getWidth(), v.getHeight(), Bitmap.Config.ARGB_8888);
      v.draw(new Canvas(image));
      try (var out = new FileOutputStream(new File(dir, "markdown-table.png")))
      {
        image.compress(Bitmap.CompressFormat.PNG, 100, out);
      }
    }
    adapter.setMessages(List.of(new ChatArchive.Message(true, "**按原样提问**")));
    adapter.onBindViewHolder(holder, 0);
    assertEquals(1, bubble.getChildCount());
    assertEquals("**按原样提问**", ((TextView) bubble.getChildAt(0)).getText().toString());
  }
}
