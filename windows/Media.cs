using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Globalization;
using System.IO;
using System.IO.Compression;
using System.Linq;
using System.Reflection;
using System.Text;
using System.Threading;
using System.Web.Script.Serialization;

public class Track {
    public int index, channels;
    public string codec_type, codec_name;
    public Dictionary<string,string> tags;
    public Dictionary<string,int> disposition;
    public bool Audio => codec_type == "audio";
    public string Glyph => Audio ? "M0,9 h3 v6 h-3 Z M5,4 h3 v16 h-3 Z M10,0 h3 v24 h-3 Z M15,6 h3 v12 h-3 Z M20,9 h3 v6 h-3 Z" :
        "F0 M0,0 H24 V18 H0 Z M2,2 H22 V16 H2 Z M4,8 H12 V10 H4 Z M14,8 H20 V10 H14 Z M4,12 H9 V14 H4 Z M11,12 H20 V14 H11 Z";
    string Tag(string key) => tags != null && tags.ContainsKey(key) ? tags[key] : "";
    bool Flag(string key) => disposition != null && disposition.ContainsKey(key) && disposition[key] == 1;
    // Matroska files mostly use the older codes, which Windows does not know. "chi" is Chinese.
    static readonly Dictionary<string,string> OldCodes = new Dictionary<string,string> {
        {"alb","sq"},{"arm","hy"},{"baq","eu"},{"bur","my"},{"chi","zh"},{"cze","cs"},{"dut","nl"},{"fre","fr"},
        {"geo","ka"},{"ger","de"},{"gre","el"},{"ice","is"},{"mac","mk"},{"mao","mi"},{"may","ms"},{"per","fa"},
        {"rum","ro"},{"slo","sk"},{"tib","bo"},{"wel","cy"}
    };
    public string LanguageCode => Tag("language");
    public string Language {
        get {
            var lang = LanguageCode;
            if (lang == "" || lang == "und") return "Unknown language";
            string code;
            if (!OldCodes.TryGetValue(lang, out code)) code = lang;
            // The file does not say which script, so neither does the name.
            if (code == "zh" || code == "zho") return "中文  Chinese";
            var match = CultureInfo.GetCultures(CultureTypes.NeutralCultures).FirstOrDefault(c =>
                c.Name == code || c.ThreeLetterISOLanguageName == code || c.TwoLetterISOLanguageName == code);
            if (match == null) return lang;
            return match.NativeName == match.EnglishName ? match.EnglishName : match.NativeName + "  " + match.EnglishName;
        }
    }
    public string Label => Tag("title") == "" ? Language : Tag("title");
    public string Detail => "Track " + (index+1) + "  ·  " + (codec_name ?? "unknown").ToUpperInvariant()
        + (Tag("title") == "" ? "" : "  ·  " + Language) + (channels > 0 ? "  ·  " + channels + " ch" : "")
        + (Flag("default") ? "  ·  Default" : "") + (Flag("forced") ? "  ·  Forced" : "");
    public string[] Formats(bool mp4) {
        if (Audio) return mp4 ? new[]{"m4a","mka"} : new[]{"mka"};
        switch (codec_name) {
            case "ass": case "ssa": return new[]{"srt",codec_name,"mks"};
            case "webvtt": return new[]{"srt","vtt","mks"};
            case "subrip": case "text": return new[]{"srt","mks"};
            case "mov_text": return new[]{"srt"};
            case "hdmv_pgs_subtitle": return new[]{"sup","mks"};
            default: return new[]{"mks"};
        }
    }
}

public class Movie {
    public Track[] streams;
    public Dictionary<string,string> format;
    public double Duration {
        get {
            double seconds;
            return format != null && format.ContainsKey("duration") &&
                double.TryParse(format["duration"], NumberStyles.Float, CultureInfo.InvariantCulture, out seconds) ? seconds : 0;
        }
    }
}

class Media : IDisposable {
    readonly string folder = Path.Combine(Path.GetTempPath(),"MKVTracks-"+Guid.NewGuid().ToString("N"));
    public static Stream Resource(string name) => Assembly.GetExecutingAssembly().GetManifestResourceStream(name);
    public void Prepare() {
        DeleteLeftovers();
        Directory.CreateDirectory(folder);
        using (var zip = new ZipArchive(Resource("media.zip"),ZipArchiveMode.Read))
            foreach (string name in new[]{"ffmpeg.exe","ffprobe.exe","LICENSE"})
                using (var src = zip.GetEntry(name).Open())
                using (var dest = new FileStream(Path.Combine(folder,name),FileMode.CreateNew))
                    src.CopyTo(dest);
    }
    // A crash or power cut leaves 220 MB of tools behind. Recent folders may belong to another open window.
    static void DeleteLeftovers() {
        try {
            foreach (var old in new DirectoryInfo(Path.GetTempPath()).GetDirectories("MKVTracks-*"))
                if (old.CreationTimeUtc < DateTime.UtcNow.AddDays(-3))
                    try { old.Delete(true); } catch (IOException) {} catch (UnauthorizedAccessException) {}
        } catch (IOException) {} catch (UnauthorizedAccessException) {}
    }
    public void Dispose() {
        try { if (Directory.Exists(folder)) Directory.Delete(folder,true); }
        catch (IOException) {} catch (UnauthorizedAccessException) {}
    }
    static string Input(string path) {
        string demux = Path.GetExtension(path).ToLowerInvariant() == ".mp4" ? "mov" : "matroska";
        return " -protocol_whitelist file -f "+demux+" -i \""+Path.GetFullPath(path)+"\"";
    }
    string Run(string tool,string args,CancellationToken token, Action<string> line=null) {
        token.ThrowIfCancellationRequested();
        var info = new ProcessStartInfo(Path.Combine(folder,tool+".exe"),"-v error "+args) {
            UseShellExecute=false, CreateNoWindow=true, WorkingDirectory=folder,
            RedirectStandardOutput=true, RedirectStandardError=true,
            StandardOutputEncoding=Encoding.UTF8, StandardErrorEncoding=Encoding.UTF8
        };
        using (var p = Process.Start(info))
        using (token.Register(()=>Kill(p))) {
            var errors = p.StandardError.ReadToEndAsync();
            var result = new StringBuilder();
            try {
                string row;
                while ((row=p.StandardOutput.ReadLine()) != null)
                    if (line==null) result.AppendLine(row); else line(row);
            } catch {
                // Without this the tool would run on and keep its unfinished file open.
                Kill(p);
                throw;
            }
            p.WaitForExit();
            token.ThrowIfCancellationRequested();
            if (p.ExitCode!=0) throw new IOException(string.IsNullOrWhiteSpace(errors.Result) ? "Unable to process this track." :
                errors.Result.Substring(0, Math.Min(900,errors.Result.Length)));
            return result.ToString();
        }
    }
    static void Kill(Process p) {
        try { p.Kill(); } catch (InvalidOperationException) {} catch (System.ComponentModel.Win32Exception) {}
    }
    public Movie Scan(string file,CancellationToken token) {
        string json=Run("ffprobe","-of json -show_entries format=duration:stream=index,codec_type,codec_name,channels:stream_tags=title,language:stream_disposition=default,forced"+Input(file),token);
        var movie = new JavaScriptSerializer().Deserialize<Movie>(json);
        movie.streams = (movie.streams ?? new Track[0]).Where(t=>t.Audio || t.codec_type=="subtitle").ToArray();
        return movie;
    }
    public void Export(string file,Track track,double duration,string output,CancellationToken token,Action<int> report) {
        if (string.Equals(Path.GetFullPath(file),Path.GetFullPath(output),StringComparison.OrdinalIgnoreCase))
            throw new IOException("Choose a different destination from the original video.");
        string ext=Path.GetExtension(output).ToLowerInvariant().TrimStart('.');
        if (!track.Formats(Path.GetExtension(file).ToLowerInvariant()==".mp4").Contains(ext))
            throw new IOException("Choose a listed output format.");
        string codec = ext=="srt" && track.codec_name!="subrip" ? "srt" : "copy";
        string mux = ext=="mks" || ext=="mka" ? "matroska" : ext=="m4a" ? "ipod" : ext=="ssa" ? "ass" : ext=="vtt" ? "webvtt" : ext;
        // -map_metadata -1 also drops the language, which players need to pick a track.
        string language = track.LanguageCode.Length > 0 && track.LanguageCode.Length < 12 &&
            track.LanguageCode.All(c=>c<128 && (char.IsLetterOrDigit(c) || c=='-')) ? " -metadata:s:0 language="+track.LanguageCode : "";
        var temp=Path.Combine(Path.GetDirectoryName(output),".mkvtracks-"+Guid.NewGuid().ToString("N")+"."+ext);
        try {
            int last=-1;
            Run("ffmpeg","-nostdin -n -xerror -progress pipe:1"+Input(file)+" -map 0:"+track.index+
                " -map_chapters -1 -map_metadata -1"+language+" -c "+codec+" -f "+mux+" \""+temp+"\"",token,row=>{
                long us;
                if (duration>0 && row.StartsWith("out_time_us=") && long.TryParse(row.Substring(12),out us)) {
                    int n=(int)Math.Max(0,Math.Min(99,us/10000.0/duration));
                    if(n>last) report(last=n);
                }
            });
            token.ThrowIfCancellationRequested();
            if (new FileInfo(temp).Length==0) throw new IOException("This track produced no data.");
            if (File.Exists(output)) File.Replace(temp,output,null); else File.Move(temp,output);
            report(100);
        } finally { if(File.Exists(temp)) File.Delete(temp); }
    }
}
