using System.Security.Cryptography;
using System.Text.Json;
using Microsoft.AspNetCore.Http;
using Microsoft.Extensions.Logging.Abstractions;
using PhoneBox.Agent;
using Xunit;

/// <summary>
/// The phone app updating itself over the paired link (#1274): the agent hands an older Android app the APK of the
/// latest release, only once it matches the release's SHA256SUMS, and nothing else.
/// </summary>
public class AppApkOverLinkTests
{
    [Fact(DisplayName = "Only /api/app/apk is reachable from the phone, over Wi-Fi and USB")]
    public void ThePathIsOnTheAllowList()
    {
        Assert.True(Lan.AllowedOverLan(new PathString("/api/app/apk")));
        Assert.True(UsbLink.Allowed("GET", new PathString("/api/app/apk")));
        Assert.False(Lan.AllowedOverLan(new PathString("/api/app/apk/other")));
        Assert.False(Lan.AllowedOverLan(new PathString("/api/app")));
        // installing on a phone and applying updates stay on this computer
        Assert.False(Lan.AllowedOverLan(new PathString("/api/phone/install")));
        Assert.False(Lan.AllowedOverLan(new PathString("/api/update/apply")));
    }

    private static string Release(string ver, bool sums) => $$"""
        {
          "tag_name": "v{{ver}}",
          "html_url": "https://example.invalid/release",
          "assets": [
            { "name": "PhoneBox-{{ver}}.apk", "browser_download_url": "https://example.invalid/PhoneBox-{{ver}}.apk" }
            {{(sums ? $$""", { "name": "SHA256SUMS-{{ver}}.txt", "browser_download_url": "https://example.invalid/SHA256SUMS-{{ver}}.txt" }""" : "")}}
          ]
        }
        """;

    private static async Task<UpdateService> Service(string dir, string relJson, byte[] apk, string sums)
    {
        var cfgPath = Path.Combine(dir, "config.json");
        File.WriteAllText(cfgPath, JsonSerializer.Serialize(new { updates = new { auto = false } }));
        var cfg = new ConfigStore(cfgPath);
        var adb = new AdbReverse(cfg, NullLogger<AdbReverse>.Instance);
        var svc = new UpdateService(cfg, adb, new UpdateChecksumTests.NoopLifetime(), NullLogger<UpdateService>.Instance)
            { DownloadsDir = Path.Combine(dir, "dl") };
        typeof(UpdateService).GetField("_http", System.Reflection.BindingFlags.Instance | System.Reflection.BindingFlags.NonPublic)!
            .SetValue(svc, new HttpClient(new UpdateChecksumTests.FakeReleaseHandler(relJson, apk, sums)));
        await svc.CheckAsync();
        return svc;
    }

    [Fact]
    public async Task AnOlderAppGetsTheCheckedApkAndACurrentOneGetsNothing()
    {
        var dir = Path.Combine(Path.GetTempPath(), "pb-app-apk-" + Guid.NewGuid().ToString("N"));
        Directory.CreateDirectory(dir);
        try
        {
            var ver = AppPaths.Version;
            var apk = "apk-over-wifi"u8.ToArray();
            var sums = $"{Convert.ToHexStringLower(SHA256.HashData(apk))}  PhoneBox-{ver}.apk\n";
            var svc = await Service(dir, Release(ver, sums: true), apk, sums);

            var got = await svc.PhoneApkAsync("0.0.1");
            Assert.NotNull(got);
            Assert.Equal(ver, got.Value.Version);
            Assert.Equal(apk, File.ReadAllBytes(got.Value.Path));

            Assert.Null(await svc.PhoneApkAsync(ver));        // already current
            Assert.Null(await svc.PhoneApkAsync(""));         // no app version: not the Android app
            Assert.Null(await svc.PhoneApkAsync(null));
            Assert.Null(await svc.PhoneApkAsync(new string('9', 40)));
            Assert.Null(await svc.PhoneApkAsync("not a version"));
        }
        finally { try { Directory.Delete(dir, true); } catch { } }
    }

    [Fact]
    public async Task AnApkThatCannotBeCheckedIsNeverHandedOut()
    {
        var dir = Path.Combine(Path.GetTempPath(), "pb-app-apk-" + Guid.NewGuid().ToString("N"));
        Directory.CreateDirectory(dir);
        try
        {
            var ver = AppPaths.Version;
            var apk = "apk-over-wifi"u8.ToArray();

            // a release without SHA256SUMS: the USB update installs it with a warning, the phone gets nothing
            var noSums = await Service(Directory.CreateDirectory(Path.Combine(dir, "a")).FullName, Release(ver, sums: false), apk, "");
            Assert.Null(await noSums.PhoneApkAsync("0.0.1"));

            // a download that does not match the listed checksum is refused (and not kept)
            var wrong = $"{Convert.ToHexStringLower(SHA256.HashData("something else"u8.ToArray()))}  PhoneBox-{ver}.apk\n";
            var bad = await Service(Directory.CreateDirectory(Path.Combine(dir, "b")).FullName, Release(ver, sums: true), apk, wrong);
            await Assert.ThrowsAsync<InvalidOperationException>(() => bad.PhoneApkAsync("0.0.1"));
            Assert.False(File.Exists(Path.Combine(dir, "b", "dl", $"PhoneBox-{ver}.apk")));
        }
        finally { try { Directory.Delete(dir, true); } catch { } }
    }
}
