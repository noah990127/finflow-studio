package com.finflow.studio.teamops;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.regex.Pattern;

import static com.finflow.studio.teamops.TeamDevices.hash;

/** A pasted invitation is a search hint. Never follow it or use it as a device command.
 * The browser normally sends only digests. API callers can also submit a raw invitation. */
record TeamMeetingReference(String link,String identifier) {
    private static final Pattern URL=Pattern.compile("(?i)(?:https?|welink|cloudlink)://[^\\s\\p{Z}<>「」《》“”\"'()（）【】,，。；！、？\\p{sc=Han}]+");
    private static final Pattern TOKEN=Pattern.compile("〔会议链接(?:/([a-f0-9]{64})(?:/([a-f0-9]{64}))?)?〕");
    private static final Pattern ID=Pattern.compile("(?i)(?:[?&#](?:meeting_?(?:id|no|number|code)|conf(?:erence)?_?(?:id|no)|series_?id|meetingnum|meetingnumber|meetingcode|accesscode|joincode)=|/(?:meeting|join|j|conf|meetings)/)([^?&#/]+)");
    private static final Pattern NUMBER=Pattern.compile("(?:会议号(?:码)?|会议ID|会议编号|会议码|入会码)\\s*[:：]?\\s*([0-9]{5,24})(?!\\d)",Pattern.CASE_INSENSITIVE);

    private static final Pattern CONTEXT=Pattern.compile("(?i)会议|[例周月晨早晚站日场次]会|会后|纪要|开完会|入会|周期会|welink|cloudlink|[?&#](?:meeting|conf|series)|/(?:meeting|join|j|conf|meetings)/");

    private static String token(String url) {
        var ids=new HashSet<String>();
        var matcher=ID.matcher(url.substring(url.indexOf("://")+3));
        while (matcher.find()) {
            try {
                String id=URLDecoder.decode(matcher.group(1),StandardCharsets.UTF_8);
                if (id.matches("[A-Za-z0-9_.:@-]{1,128}") && !id.matches("(?i)join|meeting|detail|index|open"))
                    ids.add(hash("SERIES\n"+id));
            } catch (IllegalArgumentException malformed) { /* exact link match only */ }
        }
        return "〔会议链接/"+hash("JOIN\n"+url)+(ids.size()==1?"/"+ids.iterator().next():"")+"〕";
    }

    static String protect(String text) {
        if (!CONTEXT.matcher(text).find()) return text;
        return NUMBER.matcher(URL.matcher(text).replaceAll(m->token(m.group())))
                .replaceAll(m->"〔会议链接/"+hash("NUMBER\n"+m.group(1))+"/"+hash("SERIES\n"+m.group(1))+"〕");
    }

    static String redact(String text) {
        return TOKEN.matcher(protect(text)).replaceAll("会议链接");
    }

    static TeamMeetingReference read(String text) {
        var m=TOKEN.matcher(text);
        if (!m.find()) return null;
        return new TeamMeetingReference(m.group(1),m.group(2));
    }

    static String subject(String text) {
        return TOKEN.matcher(text).replaceAll("会议链接")
                .replaceAll("[（(]会议链接[）)]","会议链接");
    }

    boolean matches(TeamDeviceBindings.Listed item) {
        return link!=null && link.equals(item.joinHash()) || identifier!=null &&
                (identifier.equals(hash("SERIES\n"+item.id())) ||
                        item.seriesId()!=null && identifier.equals(hash("SERIES\n"+item.seriesId())));
    }
}
