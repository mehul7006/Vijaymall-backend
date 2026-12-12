// Keeps the desktop program of an extra PC on the main PC's version. The main PC offers the installer it was itself updated with; this program
// takes it only when it is signed with the shop software's own key (UpdateKey.cs, made from the public key by build-desktop.ps1).
using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.IO;
using System.Net;
using System.Security.Cryptography;
using System.Text;
using System.Web.Script.Serialization;

namespace VijaySuperMall
{
  class UpdateOffer
  {
    public string Version;
    public long Size;
    public string Sha256;
  }

  static class Updater
  {
    public static Version Own
    {
      get { return Three(System.Reflection.Assembly.GetExecutingAssembly().GetName().Version); }
    }

    static Version Three(Version v) { return new Version(v.Major, v.Minor, Math.Max(0, v.Build)); }

    // The version of the program file now on disk: newer than Own right after an update, while the old program is still running.
    public static Version OnDisk(string exe)
    {
      Version v;
      try { return Version.TryParse(FileVersionInfo.GetVersionInfo(exe).FileVersion, out v) ? Three(v) : Own; }
      catch { return Own; }
    }

    static Dictionary<string, object> Json(string text) { return new JavaScriptSerializer().Deserialize<Dictionary<string, object>>(text); }

    static string Get(string url)
    {
      HttpWebRequest r = (HttpWebRequest)WebRequest.Create(url);
      r.Timeout = 8000;
      r.Proxy = null;
      using (WebResponse resp = r.GetResponse())
      using (StreamReader s = new StreamReader(resp.GetResponseStream(), Encoding.UTF8)) return s.ReadToEnd();
    }

    public static Version ServerVersion(string serverUrl)
    {
      Version v;
      return Version.TryParse(Convert.ToString(Json(Get(serverUrl + "api/v1/public/version"))["version"]), out v) ? Three(v) : null;
    }

    // What the main PC offers, or null when it has no installer to give (it was set up by hand).
    public static UpdateOffer Offer(string serverUrl)
    {
      string text;
      try { text = Get(serverUrl + "api/v1/public/update"); }
      catch (WebException e)
      {
        HttpWebResponse resp = e.Response as HttpWebResponse;
        if (resp != null && resp.StatusCode == HttpStatusCode.NotFound) return null;
        throw;
      }
      return Read(text, UpdateKey.Xml);
    }

    // Checks the signature and reads the content; throws when it is not signed with the key.
    public static UpdateOffer Read(string text, string publicKeyXml)
    {
      Dictionary<string, object> signed = Json(text);
      byte[] payload = Convert.FromBase64String(Convert.ToString(signed["payload"]));
      using (RSACryptoServiceProvider rsa = new RSACryptoServiceProvider())
      {
        rsa.PersistKeyInCsp = false;
        rsa.FromXmlString(publicKeyXml);
        if (!rsa.VerifyData(payload, "SHA256", Convert.FromBase64String(Convert.ToString(signed["signature"]))))
          throw new InvalidDataException("The update is not signed by the maker of this program.");
      }
      Dictionary<string, object> p = Json(Encoding.UTF8.GetString(payload));
      UpdateOffer o = new UpdateOffer();
      o.Version = Convert.ToString(p["version"]);
      o.Size = Convert.ToInt64(p["size"]);
      o.Sha256 = Convert.ToString(p["sha256"]);
      return o;
    }

    // Downloads the installer, checks it and runs it (Windows asks for permission). Returns when it has finished; true = installed.
    public static bool Install(string serverUrl, UpdateOffer offer)
    {
      string dir = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "VijaySuperMall", "update");
      Directory.CreateDirectory(dir);
      string file = Path.Combine(dir, "VijaySuperMall-Setup.exe");
      HttpWebRequest r = (HttpWebRequest)WebRequest.Create(serverUrl + "api/v1/public/update/setup");
      r.Timeout = 30000;
      r.ReadWriteTimeout = 60000;
      r.Proxy = null;
      using (WebResponse resp = r.GetResponse())
      using (Stream s = resp.GetResponseStream())
      using (FileStream f = new FileStream(file, FileMode.Create, FileAccess.Write)) s.CopyTo(f);

      // the file stays open (readable only) from the check until the installer ends, so nobody can exchange it in between
      using (FileStream f = new FileStream(file, FileMode.Open, FileAccess.Read, FileShare.Read))
      {
        string hash;
        using (SHA256 sha = SHA256.Create()) hash = BitConverter.ToString(sha.ComputeHash(f)).Replace("-", "").ToLowerInvariant();
        if (f.Length != offer.Size || hash != offer.Sha256) throw new InvalidDataException("The downloaded installer is damaged or was changed.");
        ProcessStartInfo info = new ProcessStartInfo(file, "/SILENT /SUPPRESSMSGBOXES /NORESTART");
        info.UseShellExecute = true;
        info.Verb = "runas";
        using (Process p = Process.Start(info))
        {
          p.WaitForExit();
          return p.ExitCode == 0;
        }
      }
    }
  }
}
