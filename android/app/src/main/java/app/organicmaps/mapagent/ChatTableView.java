package app.organicmaps.mapagent;

import android.content.Context;
import android.graphics.Typeface;
import android.view.*;
import android.widget.*;
import androidx.core.content.ContextCompat;
import androidx.core.view.ViewCompat;
import app.organicmaps.R;
import io.noties.markwon.Markwon;
import org.commonmark.ext.gfm.tables.TableBlock;
import org.commonmark.ext.gfm.tables.TableCell;
import org.commonmark.node.Document;
import org.commonmark.node.Node;

/** Give each column room to wrap on a phone, and keep horizontal scrolling local to the table. */
final class ChatTableView extends HorizontalScrollView
{
  private final TableLayout grid;

  ChatTableView(Context context)
  {
    super(context);
    setHorizontalScrollBarEnabled(true);
    setScrollbarFadingEnabled(false);
    grid = new TableLayout(context);
    addView(grid);
  }

  void bind(Markwon markdown, TableBlock table)
  {
    int rowIndex = 0;
    for (Node section = table.getFirstChild(); section != null; section = section.getNext())
    {
      for (Node cells = section.getFirstChild(); cells != null; cells = cells.getNext())
      {
        TableRow row = (TableRow) grid.getChildAt(rowIndex++);
        if (row == null)
        {
          row = new TableRow(getContext());
          grid.addView(row);
        }
        int column = 0;
        for (Node n = cells.getFirstChild(); n != null; n = n.getNext())
        {
          TableCell cell = (TableCell) n;
          TextView label = (TextView) row.getChildAt(column++);
          if (label == null)
          {
            label = (TextView) LayoutInflater.from(getContext()).inflate(R.layout.chat_message_text, row, false);
            label.setId(View.NO_ID);
            label.setTextSize(15);
            label.setMinWidth(dp(64));
            label.setMaxWidth(dp(176));
            label.setPadding(dp(8), dp(5), dp(8), dp(5));
            row.addView(label);
          }
          label.setTypeface(Typeface.DEFAULT, cell.isHeader() ? Typeface.BOLD : Typeface.NORMAL);
          ViewCompat.setAccessibilityHeading(label, cell.isHeader());
          int gravity = cell.getAlignment() == TableCell.Alignment.RIGHT  ? Gravity.RIGHT
                      : cell.getAlignment() == TableCell.Alignment.CENTER ? Gravity.CENTER_HORIZONTAL
                                                                          : Gravity.LEFT;
          label.setGravity(gravity | Gravity.TOP);
          Document content = new Document();
          while (cell.getFirstChild() != null)
            content.appendChild(cell.getFirstChild());
          markdown.setParsedMarkdown(label, markdown.render(content));
        }
        if (row.getChildCount() > column)
          row.removeViews(column, row.getChildCount() - column);
        row.setBackgroundColor(ContextCompat.getColor(getContext(), rowIndex == 1       ? R.color.chat_tint
                                                                    : rowIndex % 2 == 0 ? R.color.chat_surface
                                                                                        : R.color.chat_canvas));
      }
    }
    if (grid.getChildCount() > rowIndex)
      grid.removeViews(rowIndex, grid.getChildCount() - rowIndex);
  }

  private int dp(int value)
  {
    return Math.round(getResources().getDisplayMetrics().density * value);
  }
}
