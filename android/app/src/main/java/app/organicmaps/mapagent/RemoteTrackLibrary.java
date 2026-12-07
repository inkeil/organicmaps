package app.organicmaps.mapagent;

import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;
import androidx.annotation.Nullable;
import androidx.core.content.FileProvider;
import app.organicmaps.BuildConfig;
import app.organicmaps.sdk.bookmarks.data.GpxAttachmentImporter;
import app.organicmaps.sdk.util.concurrency.ThreadPool;
import app.organicmaps.sdk.util.concurrency.UiThread;
import java.io.*;
import java.net.HttpURLConnection;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;
import java.util.function.Consumer;
import org.json.*;

/** The model sees catalogue metadata and IDs. GPX bytes go directly between the phone and its paired gateway. */
final class RemoteTrackLibrary
{
  private static final int MAX_BYTES = 8 * 1024 * 1024;
  private static final String PATH = "/v1/library/tracks";

  private RemoteTrackLibrary() {}

  static void call(Context ctx, @Nullable MapGateway gateway, String tool, JSONObject args,
                   @Nullable MapAgentTools.Attachment attachment, Consumer<JSONObject> done)
  {
    Context app = ctx.getApplicationContext();
    if (gateway == null)
    {
      done.accept(MapAgentTools.error("gateway_not_configured"));
      return;
    }
    ThreadPool.getWorker().execute(() -> {
      JSONObject result;
      try
      {
        switch (tool)
        {
        case "save_library_attachment" -> result = upload(app, gateway, args, attachment);
        case "import_library_track" ->
        {
          Object id = args.opt("library_id");
          if (args.length() != 1 || !(id instanceof String hash) || !hash.matches("[a-f0-9]{64}"))
            throw new IllegalArgumentException();
          Download file = download(app, gateway, hash);
          UiThread.run(() -> importFile(app, file, done));
          return;
        }
        default -> throw new IllegalArgumentException();
        }
      }
      catch (IllegalArgumentException | JSONException e)
      {
        result = MapAgentTools.error("invalid_library_arguments");
      }
      catch (FileNotFoundException | SecurityException e)
      {
        result = MapAgentTools.error("attachment_unavailable");
      }
      catch (IOException e)
      {
        result = MapAgentTools.error(switch (String.valueOf(e.getMessage())) {
          case "HTTP 400" -> "invalid_gpx_track";
          case "HTTP 413", "gpx_too_large" -> "gpx_too_large";
          case "HTTP 404" -> "library_track_or_gateway_endpoint_not_found";
          default -> "track_library_unavailable";
        });
      }
      JSONObject response = result;
      UiThread.run(() -> done.accept(response));
    });
  }

  static String filename(Context app, Uri uri)
  {
    try (Cursor cursor =
             app.getContentResolver().query(uri, new String[] {OpenableColumns.DISPLAY_NAME}, null, null, null))
    {
      int column = cursor == null ? -1 : cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
      if (column >= 0 && cursor.moveToFirst() && !cursor.isNull(column))
      {
        String name = new File(cursor.getString(column)).getName();
        return name.substring(0, Math.min(180, name.length()));
      }
    }
    catch (UnsupportedOperationException ignored)
    { /* Some document providers only support opening the stream. */
    }
    return "";
  }

  private static JSONObject upload(Context app, MapGateway gateway, JSONObject args,
                                   @Nullable MapAgentTools.Attachment file) throws IOException, JSONException
  {
    if (args.length() != 1 || file == null || !file.id().equals(args.opt("attachment_id"))
        || !"content".equals(file.document().getScheme()))
      return MapAgentTools.error("attachment_required");
    try (InputStream input = app.getContentResolver().openInputStream(file.document()))
    {
      if (input == null)
        throw new FileNotFoundException();
      return upload(app, gateway, filename(app, file.document()), input);
    }
  }

  static JSONObject upload(Context app, MapGateway gateway, String name, InputStream input)
      throws IOException, JSONException
  {
    return upload(app, gateway, name, input, false);
  }

  static JSONObject upload(Context app, MapGateway gateway, String name, InputStream input, boolean share)
      throws IOException, JSONException
  {
    // A content provider need not know its file length. Stage it before sending so an oversized or interrupted
    // attachment cannot be committed as a shorter GPX on the server.
    File staged = File.createTempFile("library-upload-", ".gpx", app.getCacheDir());
    try
    {
      try (OutputStream out = new FileOutputStream(staged))
      {
        copy(input, out);
      }
      String path = share ? "/v1/library/shared-tracks" : PATH;
      HttpURLConnection c = gateway.open(path + "?filename=" + Uri.encode(name), "POST");
      try
      {
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "application/gpx+xml");
        c.setFixedLengthStreamingMode((int) staged.length());
        try (InputStream file = new FileInputStream(staged); OutputStream out = c.getOutputStream())
        {
          copy(file, out);
        }
        return MapGateway.readJson(c, 8000);
      }
      finally
      {
        c.disconnect();
      }
    }
    finally
    {
      staged.delete();
    }
  }

  record Download(File file, String name)
  {
  }

  static Download download(Context app, MapGateway gateway, String hash) throws IOException
  {
    HttpURLConnection c = gateway.open(PATH + "/" + hash, "GET");
    try
    {
      MapGateway.checkStatus(c);
      File file = File.createTempFile("library-", ".gpx", app.getCacheDir());
      try
      {
        try (InputStream in = c.getInputStream(); OutputStream out = new FileOutputStream(file))
        {
          if (!hash.equals(checksum(in, out)))
            throw new IOException("gpx_checksum_mismatch");
        }
        String header = c.getHeaderField("Content-Disposition");
        String prefix = "attachment; filename*=UTF-8''";
        String name = header != null && header.startsWith(prefix) ? Uri.decode(header.substring(prefix.length())) : "";
        name = name.replace('/', '_').replace('\\', '_').replaceAll("[\\p{Cntrl}]", "_").trim();
        if (name.codePointCount(0, name.length()) > 62)
          name = name.substring(0, name.offsetByCodePoints(0, 58)) + ".gpx";
        if (name.isEmpty() || name.equals(".gpx") || !name.toLowerCase(Locale.ROOT).endsWith(".gpx"))
          name = "track-" + hash.substring(0, 8) + ".gpx";
        return new Download(file, name);
      }
      catch (IOException | RuntimeException e)
      {
        file.delete();
        throw e;
      }
    }
    finally
    {
      c.disconnect();
    }
  }

  static String checksum(InputStream input, @Nullable OutputStream output) throws IOException
  {
    try
    {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      copy(new DigestInputStream(input, digest), output);
      StringBuilder hash = new StringBuilder(64);
      for (byte b : digest.digest())
        hash.append(String.format(Locale.ROOT, "%02x", b & 255));
      return hash.toString();
    }
    catch (NoSuchAlgorithmException e)
    {
      throw new AssertionError(e);
    }
  }

  private static void copy(InputStream in, @Nullable OutputStream out) throws IOException
  {
    byte[] buffer = new byte[32768];
    int size = 0;
    for (int n; (n = in.read(buffer)) != -1;)
    {
      size += n;
      if (size > MAX_BYTES)
        throw new IOException("gpx_too_large");
      if (out != null)
        out.write(buffer, 0, n);
    }
  }

  private static void importFile(Context app, Download download, Consumer<JSONObject> done)
  {
    File file = download.file();
    try
    {
      Uri uri = FileProvider.getUriForFile(app, BuildConfig.FILE_PROVIDER_AUTHORITY, file, download.name());
      GpxAttachmentImporter.importDocument(app, uri, r -> {
        file.delete();
        done.accept(r.groupId() < 0 ? MapAgentTools.error("gpx_import_failed")
                                    : MapAgentTools.receipt("track_group", r.groupId(), r.digest()));
      });
    }
    catch (RuntimeException e)
    {
      file.delete();
      done.accept(MapAgentTools.error("gpx_import_failed"));
    }
  }
}
