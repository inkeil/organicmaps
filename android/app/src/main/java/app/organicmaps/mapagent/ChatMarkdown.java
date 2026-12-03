package app.organicmaps.mapagent;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.text.method.ArrowKeyMovementMethod;
import android.text.method.LinkMovementMethod;
import android.text.util.Linkify;
import android.util.JsonReader;
import android.util.JsonToken;
import android.view.*;
import android.widget.*;
import androidx.annotation.NonNull;
import androidx.core.content.ContextCompat;
import app.organicmaps.MwmActivity;
import app.organicmaps.R;
import app.organicmaps.util.Utils;
import io.noties.markwon.*;
import io.noties.markwon.ext.strikethrough.StrikethroughPlugin;
import io.noties.markwon.ext.tables.TablePlugin;
import io.noties.markwon.ext.tasklist.TaskListPlugin;
import io.noties.markwon.html.HtmlPlugin;
import io.noties.markwon.linkify.LinkifyPlugin;
import io.noties.markwon.movement.MovementMethodPlugin;
import java.io.*;
import java.util.regex.*;
import org.commonmark.ext.gfm.tables.TableBlock;
import org.commonmark.node.*;

final class ChatMarkdown
{
  private final Markwon markdown;
  private static final Pattern MAP_XML =
      Pattern.compile("^(?:<\\?xml\\s|<(?:gpx|kml|osm)(?:\\s|/?>))", Pattern.CASE_INSENSITIVE);
  private static final Pattern CJK_BOLD = Pattern.compile("\\*\\*([^*\n]*?[\\p{P}&&[^*]])\\*\\*(?=[\\u3400-\\u9fff])");

  ChatMarkdown(Context context)
  {
    int accent = ContextCompat.getColor(context, R.color.chat_accent);
    markdown =
        Markwon.builder(context)
            .usePlugin(StrikethroughPlugin.create())
            .usePlugin(TaskListPlugin.create(accent, accent, ContextCompat.getColor(context, R.color.chat_surface)))
            .usePlugin(TablePlugin.create(context))
            .usePlugin(HtmlPlugin.create())
            .usePlugin(LinkifyPlugin.create(Linkify.WEB_URLS, true))
            .usePlugin(SoftBreakAddsNewLinePlugin.create())
            .usePlugin(MovementMethodPlugin.create(LinkMovementMethod.getInstance()))
            .usePlugin(new AbstractMarkwonPlugin() {
              @Override
              public void configureConfiguration(@NonNull MarkwonConfiguration.Builder builder)
              {
                builder.linkResolver((view, link) -> {
                  Uri uri = Uri.parse(link).normalizeScheme();
                  String scheme = uri.getScheme();
                  if ("geo".equals(scheme) || ("om".equals(scheme) && "map".equals(uri.getHost())))
                  {
                    Intent map = new Intent(Intent.ACTION_VIEW, uri, view.getContext(), MwmActivity.class)
                                     .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                    view.getContext().startActivity(map);
                  }
                  else if ((("https".equals(scheme) || "http".equals(scheme)) && uri.getHost() != null)
                           || "mailto".equals(scheme))
                    Utils.openUri(view.getContext(), uri, R.string.browser_not_available);
                });
              }
            })
            .build();
  }

  private Node document(String source)
  {
    String trimmed = source.trim();
    boolean json = isJsonDocument(trimmed);
    if (MAP_XML.matcher(trimmed).find() || json)
    {
      FencedCodeBlock code = new FencedCodeBlock();
      code.setLiteral(json ? formatJson(trimmed) : source);
      Document doc = new Document();
      doc.appendChild(code);
      return doc;
    }
    Node doc = markdown.parse(source);
    // Models sometimes wrap the entire answer in a Markdown example fence.
    if (doc.getFirstChild() instanceof FencedCodeBlock fence && fence.getNext() == null
        && ("markdown".equalsIgnoreCase(fence.getInfo()) || "md".equalsIgnoreCase(fence.getInfo())))
    {
      source = fence.getLiteral();
      doc = markdown.parse(source);
    }
    boolean fixBold = source.contains("**") && !source.contains("\\*");
    doc.accept(new AbstractVisitor() {
      @Override
      public void visit(Text node)
      {
        if (!fixBold)
          return;
        // CommonMark leaves **气温：**白天 unparsed because a punctuation mark touches the closing delimiter.
        String literal = node.getLiteral();
        Matcher m = CJK_BOLD.matcher(literal);
        int end = 0;
        while (m.find())
        {
          if (m.start() > end)
            node.insertBefore(new Text(literal.substring(end, m.start())));
          StrongEmphasis strong = new StrongEmphasis("**");
          strong.appendChild(new Text(m.group(1)));
          node.insertBefore(strong);
          end = m.end();
        }
        if (end > 0)
          node.setLiteral(literal.substring(end));
      }

      @Override
      public void visit(Image image)
      {
        // An image inside a link should keep the original link destination.
        if (image.getFirstChild() == null)
          image.appendChild(new Text(image.getDestination()));
        if (image.getParent() instanceof Link)
        {
          while (image.getFirstChild() != null)
            image.insertBefore(image.getFirstChild());
        }
        else
        {
          Link link = new Link(image.getDestination(), image.getTitle());
          while (image.getFirstChild() != null)
            link.appendChild(image.getFirstChild());
          image.insertBefore(link);
        }
        image.unlink();
      }
    });
    return doc;
  }

  private static boolean isJsonDocument(String text)
  {
    if (!(text.startsWith("{") && text.endsWith("}")) && !(text.startsWith("[") && text.endsWith("]")))
      return false;
    try (JsonReader reader = new JsonReader(new StringReader(text)))
    {
      reader.skipValue();
      return reader.peek() == JsonToken.END_DOCUMENT;
    }
    catch (IOException | IllegalStateException e)
    {
      return false;
    }
  }

  // Insert whitespace only: route coordinates, number precision and escaped JSON strings must survive display.
  private static String formatJson(String json)
  {
    if (json.indexOf('\n') >= 0)
      return json;
    StringBuilder out = new StringBuilder(json.length());
    boolean quoted = false;
    int depth = 0;
    char previous = 0;
    for (int i = 0; i < json.length(); i++)
    {
      char c = json.charAt(i);
      if (quoted)
      {
        out.append(c);
        if (c == '\\')
          out.append(json.charAt(++i));
        else if (c == '"')
          quoted = false;
        continue;
      }
      if (Character.isWhitespace(c))
        continue;
      boolean close = c == '}' || c == ']';
      boolean afterOpen = previous == '{' || previous == '[';
      if (close)
        depth--;
      if ((afterOpen && !close) || (close && !afterOpen) || previous == ',')
      {
        out.append('\n');
        for (int n = 0; n < Math.min(depth, 12); n++)
          out.append("  ");
      }
      out.append(c);
      if (c == ':')
        out.append(' ');
      if (c == '{' || c == '[')
        depth++;
      quoted = c == '"';
      previous = c;
    }
    return out.toString();
  }

  void bind(LinearLayout bubble, ChatArchive.Message msg)
  {
    int used = 0;
    if (msg.user())
    {
      TextView body = textAt(bubble, used++);
      body.setMovementMethod(ArrowKeyMovementMethod.getInstance());
      body.setText(msg.text());
    }
    else
    {
      Node doc = document(msg.text());
      Document prose = new Document();
      for (Node n = doc.getFirstChild(), next; n != null; n = next)
      {
        next = n.getNext();
        if (n instanceof TableBlock table)
        {
          if (prose.getFirstChild() != null)
          {
            markdown.setParsedMarkdown(textAt(bubble, used++), markdown.render(prose));
            prose = new Document();
          }
          tableAt(bubble, used++).bind(markdown, table);
        }
        else
          prose.appendChild(n);
      }
      if (prose.getFirstChild() != null || used == 0)
      {
        var rendered = markdown.render(prose);
        TextView body = textAt(bubble, used++);
        if (used == 1 && rendered.length() == 0)
          body.setText(msg.text());
        else
          markdown.setParsedMarkdown(body, rendered);
      }
    }
    if (bubble.getChildCount() > used)
      bubble.removeViews(used, bubble.getChildCount() - used);
  }

  private static TextView textAt(LinearLayout bubble, int i)
  {
    if (bubble.getChildAt(i) instanceof TextView body)
      return body;
    if (i < bubble.getChildCount())
      bubble.removeViewAt(i);
    TextView body =
        (TextView) LayoutInflater.from(bubble.getContext()).inflate(R.layout.chat_message_text, bubble, false);
    if (i != 0)
      body.setId(View.NO_ID);
    bubble.addView(body, i);
    return body;
  }

  private static ChatTableView tableAt(LinearLayout bubble, int i)
  {
    if (bubble.getChildAt(i) instanceof ChatTableView table)
      return table;
    if (i < bubble.getChildCount())
      bubble.removeViewAt(i);
    ChatTableView table = new ChatTableView(bubble.getContext());
    var params =
        new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    int gutter = Math.round(4 * bubble.getResources().getDisplayMetrics().density);
    params.setMargins(0, gutter, 0, gutter);
    bubble.addView(table, i, params);
    return table;
  }
}
