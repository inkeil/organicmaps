package app.organicmaps.mapagent;

import android.content.Context;
import android.os.Bundle;
import android.view.*;
import android.widget.ArrayAdapter;
import android.widget.ListView;
import android.widget.TextView;
import androidx.annotation.*;
import app.organicmaps.R;
import com.google.android.material.bottomsheet.BottomSheetDialogFragment;
import java.text.DateFormat;
import java.util.Date;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class ChatHistorySheet extends BottomSheetDialogFragment
{
  static final String RESULT = "chatHistorySelection";
  private final ExecutorService reader = Executors.newSingleThreadExecutor();

  @Override
  public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup parent, @Nullable Bundle saved)
  {
    return inflater.inflate(R.layout.map_chat_archive, parent, false);
  }

  @Override
  public void onViewCreated(@NonNull View root, @Nullable Bundle saved)
  {
    Context app = requireContext().getApplicationContext();
    ListView list = root.findViewById(R.id.chat_threads);
    reader.execute(() -> {
      List<ChatArchive.Entry> entries = ChatArchive.entries(app);
      root.post(() -> {
        if (getView() != root)
          return;
        root.findViewById(R.id.chat_history_empty).setVisibility(entries.isEmpty() ? View.VISIBLE : View.GONE);
        list.setAdapter(new ArrayAdapter<>(requireContext(), R.layout.item_map_chat_thread, entries) {
          private final DateFormat date = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT);
          @NonNull
          @Override
          public View getView(int position, @Nullable View recycled, @NonNull ViewGroup parent)
          {
            View row = recycled != null
                         ? recycled
                         : LayoutInflater.from(getContext()).inflate(R.layout.item_map_chat_thread, parent, false);
            ChatArchive.Entry item = getItem(position);
            ((TextView) row.findViewById(R.id.chat_thread_question)).setText(item.title());
            ((TextView) row.findViewById(R.id.chat_thread_date)).setText(date.format(new Date(item.time())));
            return row;
          }
        });
        list.setOnItemClickListener((parent, item, position, id) -> {
          Bundle result = new Bundle();
          result.putString("id", entries.get(position).id());
          getParentFragmentManager().setFragmentResult(RESULT, result);
          dismiss();
        });
      });
    });
  }

  @Override
  public void onDestroy()
  {
    reader.shutdownNow();
    super.onDestroy();
  }
}
