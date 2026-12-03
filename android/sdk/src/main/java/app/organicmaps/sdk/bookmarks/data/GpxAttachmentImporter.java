package app.organicmaps.sdk.bookmarks.data;

import android.content.ContentResolver;
import android.content.Context;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import androidx.annotation.MainThread;
import app.organicmaps.sdk.util.concurrency.ThreadPool;
import java.io.*;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;
import java.util.UUID;
import java.util.function.Consumer;

/** Imports a user-granted document and acknowledges the group after the core has loaded its tracks. */
public final class GpxAttachmentImporter
{
  public record Result(long groupId, String digest)
  {
  }
  private static final Handler MAIN = new Handler(Looper.getMainLooper());

  private GpxAttachmentImporter() {}

  @MainThread
  public static void importDocument(Context context, Uri document, Consumer<Result> done)
  {
    Context app = context.getApplicationContext();
    ThreadPool.getStorage().execute(() -> {
      File dir = new File(app.getCacheDir(), "agent-gpx-" + UUID.randomUUID());
      File staged = null;
      try
      {
        ContentResolver resolver = app.getContentResolver();
        String name = BookmarkManager.getBookmarksFilenameFromUri(resolver, document);
        if (name == null || !name.toLowerCase(Locale.ROOT).endsWith(".gpx") || !dir.mkdir())
          throw new IOException("Cannot stage GPX");
        staged = new File(dir, name);
        MessageDigest hash = MessageDigest.getInstance("SHA-256");
        try (InputStream input = resolver.openInputStream(document))
        {
          if (input == null)
            throw new IOException("Document unavailable");
          try (DigestInputStream in = new DigestInputStream(input, hash);
               OutputStream out = new FileOutputStream(staged))
          {
            byte[] buf = new byte[32768];
            for (int n; (n = in.read(buf)) != -1;)
              out.write(buf, 0, n);
          }
        }
        StringBuilder hex = new StringBuilder(64);
        for (byte b : hash.digest())
          hex.append(String.format(Locale.ROOT, "%02x", b));
        File source = staged;
        MAIN.post(() -> load(source, hex.toString(), done));
      }
      catch (IOException | RuntimeException e)
      {
        if (staged != null)
          staged.delete();
        dir.delete();
        MAIN.post(() -> done.accept(new Result(-1, "")));
      }
      catch (NoSuchAlgorithmException e)
      {
        throw new AssertionError(e);
      }
    });
  }

  private static void load(File staged, String digest, Consumer<Result> done)
  {
    BookmarkManager manager = BookmarkManager.INSTANCE;
    // Several imports can be queued together. A generic "file loaded" is not this document's receipt.
    manager.addLoadingListener(new BookmarkManager.BookmarksLoadingListener() {
      private Boolean loaded;
      @Override
      public void onBookmarksFileResult(String path, boolean success)
      {
        if (staged.getAbsolutePath().equals(path))
          loaded = success;
      }
      @Override
      public void onBookmarksLoadingFinished()
      {
        if (loaded == null)
          return;
        long groupId = loaded ? BookmarkManager.nativeFindImportedGpx(digest) : -1;
        loaded = null;
        MAIN.post(() -> {
          manager.removeLoadingListener(this);
          staged.getParentFile().delete();
          done.accept(new Result(groupId, digest));
        });
      }
    });
    BookmarkManager.nativeImportAgentGpx(staged.getAbsolutePath(), digest);
  }
}
