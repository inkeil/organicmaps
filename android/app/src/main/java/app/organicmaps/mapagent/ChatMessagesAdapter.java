package app.organicmaps.mapagent;

import android.content.Context;
import android.view.*;
import android.widget.FrameLayout;
import android.widget.TextView;
import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;
import app.organicmaps.R;
import io.noties.markwon.Markwon;
import java.util.List;

final class ChatMessagesAdapter extends RecyclerView.Adapter<ChatMessagesAdapter.Holder>
{
  private final Markwon markdown;
  private List<ChatArchive.Message> rows = List.of();
  private String partial = "";

  ChatMessagesAdapter(Context context)
  {
    markdown = Markwon.create(context);
  }

  void setMessages(List<ChatArchive.Message> messages)
  {
    int old = rows.size();
    boolean appended = messages.size() == old + 1 && messages.subList(0, old).equals(rows);
    rows = messages;
    if (appended)
      notifyItemInserted(old);
    else
      notifyDataSetChanged();
  }

  void setPartial(String text)
  {
    if (partial.equals(text))
      return;
    boolean hadPreview = !partial.isEmpty();
    partial = text;
    if (text.isEmpty())
      notifyItemRemoved(rows.size());
    else if (hadPreview)
      notifyItemChanged(rows.size());
    else
      notifyItemInserted(rows.size());
  }

  @Override
  public int getItemCount()
  {
    return rows.size() + (partial.isEmpty() ? 0 : 1);
  }

  static final class Holder extends RecyclerView.ViewHolder
  {
    final TextView body;
    Holder(View view)
    {
      super(view);
      body = view.findViewById(R.id.chat_message_body);
    }
  }

  @NonNull
  @Override
  public Holder onCreateViewHolder(@NonNull ViewGroup parent, int type)
  {
    return new Holder(LayoutInflater.from(parent.getContext()).inflate(R.layout.item_map_chat_message, parent, false));
  }

  @Override
  public void onBindViewHolder(@NonNull Holder h, int index)
  {
    ChatArchive.Message msg = index == rows.size() ? new ChatArchive.Message(false, partial) : rows.get(index);
    FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) h.body.getLayoutParams();
    int inset = Math.round(24 * h.body.getResources().getDisplayMetrics().density);
    lp.gravity = msg.user() ? Gravity.END : Gravity.START;
    lp.setMarginStart(msg.user() ? inset : 0);
    lp.setMarginEnd(msg.user() ? 0 : inset);
    h.body.setLayoutParams(lp);
    h.body.setBackgroundResource(msg.user() ? R.drawable.chat_question : R.drawable.chat_reply);
    h.body.setText(msg.user() ? msg.text() : markdown.toMarkdown(msg.text()));
  }
}
