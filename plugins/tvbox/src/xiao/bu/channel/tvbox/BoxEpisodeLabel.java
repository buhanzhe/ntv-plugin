package xiao.bu.channel.tvbox;

import java.util.Locale;
import java.util.regex.*;

/** Display-only file metadata. The original episode name and playback identifier remain untouched. */
final class BoxEpisodeLabel {
    private static final Pattern EXT=Pattern.compile("(?i)\\.(mp4|mkv|m4v|ts|mov|flv|avi|m2ts|mp3|flac|m4a|aac|wav)$");
    private static final Pattern SIZE=Pattern.compile("(?i)^\\s*[\\[【]\\s*(\\d+(?:\\.\\d+)?\\s*(?:[KMGT]i?B))\\s*[\\]】]\\s*");
    private static final Pattern EPISODE_NUMBER = Pattern.compile("第\\s*([0-9]{1,4})\\s*[集话話]|^\\s*([0-9]{1,4})\\s*$");
    final String title,facts;
    private BoxEpisodeLabel(String title,String facts){this.title=title;this.facts=facts;}
    static boolean file(String name){return EXT.matcher(name.trim()).find()||name.codePointCount(0,name.length())>28;}

    static String episodeNumber(String name, int fallback) {
        Matcher episode = EPISODE_NUMBER.matcher(name);
        if (!episode.find()) return fallback > 0 ? "第 " + fallback + " 集" : "";
        String digits = episode.group(1) != null ? episode.group(1) : episode.group(2);
        return "第 " + Integer.parseInt(digits) + " 集";
    }

    static String ordinal(int position) {
        int number = position + 1;
        return number < 10 ? "0" + number : Integer.toString(number);
    }

    static BoxEpisodeLabel of(String raw){
        String name=raw.trim(),facts="";Matcher size=SIZE.matcher(name);
        if(size.find()){facts=size.group(1);name=name.substring(size.end());}
        Matcher extension=EXT.matcher(name);
        if(extension.find()){facts+=(facts.isEmpty()?"":" · ")+extension.group(1).toUpperCase(Locale.US);name=name.substring(0,extension.start());}
        return new BoxEpisodeLabel(name.isEmpty()?raw:name,facts);
    }
}
