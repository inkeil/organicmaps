package app.organicmaps.mapagent;

import android.content.Context;
import android.util.AtomicFile;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import javax.net.ssl.*;
import org.json.*;

public record MapGateway(String endpoint, String token)
{
  static MapGateway from(String endpoint, String token) throws IOException
  {
    try
    {
      URI uri = new URI(endpoint.trim()).normalize();
      if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null || uri.getUserInfo() != null
          || uri.getQuery() != null
          || (uri.getFragment() != null && !uri.getFragment().matches("sha256=[0-9a-fA-F]{64}"))
          || !token.trim().matches("[!-~]{32,512}"))
        throw new IOException("invalid_settings");
      return new MapGateway(uri.toString().replaceAll("/+$", ""), token.trim());
    }
    catch (URISyntaxException e)
    {
      throw new IOException("invalid_settings", e);
    }
  }

  String identity()
  {
    return java.util.UUID.nameUUIDFromBytes((endpoint + "\n" + token).getBytes(StandardCharsets.UTF_8)).toString();
  }

  static File file(Context ctx)
  {
    return new File(ctx.getNoBackupFilesDir(), "map-gateway.json");
  }

  static MapGateway load(Context ctx)
  {
    try
    {
      JSONObject o = new JSONObject(new String(new AtomicFile(file(ctx)).readFully(), StandardCharsets.UTF_8));
      return from(o.getString("endpoint"), o.getString("token"));
    }
    catch (FileNotFoundException e)
    {
      return bundledProfile(ctx);
    }
    catch (IOException | JSONException e)
    {
      return null;
    }
  }

  private static MapGateway bundledProfile(Context ctx)
  {
    try (BufferedReader reader = new BufferedReader(
             new InputStreamReader(ctx.getAssets().open("map-assistant/phone-connection"), StandardCharsets.UTF_8)))
    {
      String address = reader.readLine();
      String token = reader.readLine();
      if (address == null || token == null || reader.readLine() != null)
        return null;
      return from(address, token);
    }
    catch (IOException e)
    {
      return null;
    }
  }

  void save(Context ctx) throws IOException, JSONException
  {
    AtomicFile file = new AtomicFile(file(ctx));
    FileOutputStream stream = file.startWrite();
    try
    {
      stream.write(
          new JSONObject().put("endpoint", endpoint).put("token", token).toString().getBytes(StandardCharsets.UTF_8));
      file.finishWrite(stream);
    }
    catch (IOException e)
    {
      file.failWrite(stream);
      throw e;
    }
  }

  JSONObject post(String action, JSONObject body) throws IOException, JSONException
  {
    return postPath("/v1/map/" + action, body, 256000);
  }

  // An unpaired, standalone installation can still use the public weather service.
  public static JSONObject forecast(Context context, JSONArray points) throws IOException, JSONException
  {
    MapGateway gateway = load(context);
    if (gateway == null)
    {
      if (file(context).exists())
        throw new IOException("invalid_settings");
      return null;
    }
    return gateway.postPath("/v1/weather/forecast", new JSONObject().put("points", points), 2 * 1024 * 1024);
  }

  private JSONObject postPath(String path, JSONObject body, int maxLength) throws IOException, JSONException
  {
    HttpsURLConnection c = open(path, "POST");
    try
    {
      c.setDoOutput(true);
      c.setRequestProperty("Content-Type", "application/json");
      try (OutputStream os = c.getOutputStream())
      {
        os.write(body.toString().getBytes(StandardCharsets.UTF_8));
      }
      return readJson(c, maxLength);
    }
    finally
    {
      c.disconnect();
    }
  }

  HttpsURLConnection open(String path, String method) throws IOException
  {
    if (!path.startsWith("/v1/"))
      throw new IllegalArgumentException("Invalid gateway path");
    int fragment = endpoint.indexOf('#');
    String address = fragment < 0 ? endpoint : endpoint.substring(0, fragment);
    HttpsURLConnection c = (HttpsURLConnection) new URL(address.replaceAll("/+$", "") + path).openConnection();
    if (fragment >= 0)
      c.setSSLSocketFactory(pinnedSocketFactory(endpoint.substring(fragment + 8)));
    c.setInstanceFollowRedirects(false);
    c.setConnectTimeout(12000);
    c.setReadTimeout(45000);
    c.setRequestMethod(method);
    c.setRequestProperty("Authorization", "Bearer " + token);
    return c;
  }

  static void checkStatus(HttpURLConnection c) throws IOException
  {
    int status = c.getResponseCode();
    if (status != 200)
      throw new IOException("HTTP " + status);
  }

  static JSONObject readJson(HttpURLConnection c, int maxLength) throws IOException, JSONException
  {
    checkStatus(c);
    try (Reader reader = new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8))
    {
      StringBuilder result = new StringBuilder();
      char[] buffer = new char[8192];
      for (int length; (length = reader.read(buffer)) != -1;)
      {
        if (result.length() + length > maxLength)
          throw new IOException("response_too_large");
        result.append(buffer, 0, length);
      }
      return new JSONObject(result.toString());
    }
  }

  private static SSLSocketFactory pinnedSocketFactory(String pin) throws IOException
  {
    try
    {
      byte[] expected = new byte[32];
      for (int i = 0; i < expected.length; i++)
        expected[i] = (byte) Integer.parseInt(pin.substring(i * 2, i * 2 + 2), 16);
      X509TrustManager trust = new X509TrustManager() {
        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException
        {
          if (chain == null || chain.length == 0)
            throw new CertificateException("Missing certificate");
          chain[0].checkValidity();
          try
          {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(chain[0].getEncoded());
            if (!MessageDigest.isEqual(expected, digest))
              throw new CertificateException("Certificate fingerprint changed");
          }
          catch (java.security.NoSuchAlgorithmException e)
          {
            throw new CertificateException(e);
          }
        }
        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException
        {
          throw new CertificateException("Client certificates unsupported");
        }
        @Override
        public X509Certificate[] getAcceptedIssuers()
        {
          return new X509Certificate[0];
        }
      };
      SSLContext tls = SSLContext.getInstance("TLS");
      tls.init(null, new TrustManager[] {trust}, null);
      return tls.getSocketFactory();
    }
    catch (GeneralSecurityException e)
    {
      throw new IOException("TLS configuration", e);
    }
  }
}
