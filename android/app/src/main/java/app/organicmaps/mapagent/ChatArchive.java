package app.organicmaps.mapagent;

import android.content.Context;
import android.util.AtomicFile;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.*;

final class ChatArchive
{
  record Message(boolean user, String text)
  {
  }
  record Entry(String id, String title, long time)
  {
  }

  private static final Pattern OLD_SPEAKER =
      Pattern.compile("(?:^|\\n\\n)(You|你|您|Map assistant|地图助手|地圖助手)\\n");

  static File directory(Context context)
  {
    return new File(context.getNoBackupFilesDir(), "map-conversations");
  }

  static String key(MapToolContext scope)
  {
    String key = scope.source() + "/"
               + (scope.trackId() >= 0 ? scope.process() + "/" + scope.trackId() : scope.lat() + "/" + scope.lon());
    if (scope.forecastDate() != null)
      key += "/" + scope.forecastDate() + "/" + scope.altitude();
    // Two selections on the same track may be kilometers apart, including on an out-and-back route.
    if (scope.source().equals("track"))
      key += "/" + scope.selectedMeters() + "/" + scope.lat() + "/" + scope.lon();
    return UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8)).toString();
  }

  static synchronized JSONObject read(AtomicFile file) throws IOException, JSONException
  {
    return new JSONObject(new String(file.readFully(), StandardCharsets.UTF_8));
  }

  // AtomicFile requires readers and writers to coordinate while a commit is in progress.
  static synchronized void write(AtomicFile file, JSONObject data) throws IOException
  {
    FileOutputStream out = file.startWrite();
    try
    {
      out.write(data.toString().getBytes(StandardCharsets.UTF_8));
      file.finishWrite(out);
    }
    catch (IOException e)
    {
      file.failWrite(out);
      throw e;
    }
  }

  static List<Message> messages(JSONObject data) throws JSONException
  {
    JSONArray rows = data.optJSONArray("messages");
    ArrayList<Message> result = new ArrayList<>();
    if (rows != null)
    {
      for (int i = 0; i < rows.length(); i++)
      {
        JSONObject row = rows.getJSONObject(i);
        result.add(new Message(row.getBoolean("user"), row.getString("text")));
      }
      return result;
    }
    // Older builds saved localized speaker headings and plain paragraphs in one string.
    String history = data.optString("history");
    Matcher headings = OLD_SPEAKER.matcher(history);
    int start = 0;
    boolean user = false;
    while (headings.find())
    {
      if (headings.start() > start)
        result.add(new Message(user, history.substring(start, headings.start())));
      String name = headings.group(1);
      user = name.equals("You") || name.equals("你") || name.equals("您");
      start = headings.end();
    }
    if (start < history.length())
      result.add(new Message(user, history.substring(start)));
    return result;
  }

  static JSONArray encode(List<Message> messages) throws JSONException
  {
    JSONArray rows = new JSONArray();
    for (Message msg : messages)
      rows.put(new JSONObject().put("user", msg.user()).put("text", msg.text()));
    return rows;
  }

  static List<Entry> entries(Context context)
  {
    ArrayList<Entry> entries = new ArrayList<>();
    File dir = directory(context);
    File[] files = dir.listFiles();
    if (files == null)
      return entries;
    HashSet<String> seen = new HashSet<>();
    for (File file : files)
    {
      String id = file.getName().replaceFirst("\\.bak$", "");
      try
      {
        if (!UUID.fromString(id).toString().equals(id) || !seen.add(id))
          continue;
        AtomicFile source = new AtomicFile(new File(dir, id));
        JSONObject data = read(source);
        List<Message> rows = messages(data);
        if (rows.isEmpty())
          continue;
        String title = rows.get(0).text();
        entries.add(new Entry(id, title, data.optLong("updated", source.getBaseFile().lastModified())));
      }
      catch (IllegalArgumentException | IOException | JSONException ignored)
      { /* Ignore unfinished writes or damaged entries without hiding other conversations. */
      }
    }
    entries.sort(Comparator.comparingLong(Entry::time).reversed());
    return entries;
  }
}
