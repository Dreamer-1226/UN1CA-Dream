// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 ssch71
package com.samsung.android.offline.languagemodel.rezoss;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Fits long summary inputs into the 384-token prompt of ss_llm_1b.
 *
 * Call transcripts easily exceed max_prompt_size, and Language Core 2.0.00.4
 * then answers "Input is too long" (1026). Called from OndevicePack.inference
 * right before the token-count check: for "summarize" requests it drops
 * repeated transcript lines (call recordings often carry every utterance twice,
 * once per side) and then removes lines from the middle, keeping the start and
 * the end of the conversation, until the prompt fits. Everything goes through
 * reflection so this builds without the app's classes.
 */
public final class PromptFit {
    private static final String IN = "[{<(Input)>}]\n";
    private static final String OUT = "\n\n[{<(Summary)>}]";
    private static final int MARGIN = 6;

    private PromptFit() {}

    public static void fit(Object pack, Object policy, Object request) {
        try {
            Object type = call(request, "getType");
            if (type == null || !"summarize".equals(type.toString())) return;
            String prompt = (String) call(policy, "getPrompt");
            if (prompt == null) return;
            int a = prompt.indexOf(IN), b = prompt.indexOf(OUT);
            if (a < 0 || b < a) return;
            Object engine = call(pack, "getModelEngine");
            Object params = call(pack, "getParameterManager");
            int max = Math.min(384, ((Number) call(params, "getMaxToken", type)).intValue()) - MARGIN;
            String head = prompt.substring(0, a + IN.length()), tail = prompt.substring(b);
            // AiCore hands over nicknames with JSON-escaped slashes ("M1 \/ ...")
            List<String> lines = dedupe(scrub(prompt.substring(a + IN.length(), b).replace("\\/", "/").split("\n")));
            String out = head + join(lines) + tail;
            int count = tokens(engine, out);
            for (int guard = 0; count > max && guard < 200; guard++) {
                if (lines.size() > 2) {
                    int per = Math.max(1, (count - (tokens(engine, head + tail))) / lines.size());
                    int drop = Math.min(lines.size() - 2, Math.max(1, (count - max + per - 1) / per));
                    int from = (lines.size() - drop) / 2;
                    List<String> next = new ArrayList<String>(lines.subList(0, from));
                    next.addAll(lines.subList(from + drop, lines.size()));
                    lines = next;
                } else {
                    String s = join(lines);
                    int cut = Math.max(1, s.length() * (count - max) / Math.max(1, count) + 4);
                    if (s.length() <= cut) { lines = new ArrayList<String>(); }
                    else { lines = new ArrayList<String>(); lines.add(s.substring(0, s.length() - cut)); }
                }
                out = head + join(lines) + tail;
                count = tokens(engine, out);
            }
            call(policy, "setPrompt", out);
        } catch (Throwable t) {
            // Leave the request untouched; the stock length check still applies.
        }
    }

    /**
     * Carrier/bank texts are mostly boilerplate the 1B model latches onto: links,
     * "[Web발신]" tags, pointer glyphs and a "<제목: ...>" header repeating the body.
     */
    static String[] scrub(String[] src) {
        List<String> out = new ArrayList<String>();
        for (String line : src) {
            boolean link = line.matches(".*https?://.*");
            String l = line.replaceAll("https?://\\S+", "")
                    .replaceAll("\\[(Web발신|국제발신|국외발신|웹발신)\\]", "")
                    .replaceAll("<제목:\\s*(.+?)>", "$1")
                    .trim().replaceAll("^([^:]{0,20}:\\s*)?[☞▶►→▷※·•\\-]+\\s*", "$1")
                    .trim();
            if (l.replaceAll("[\\p{Punct}\\s]", "").isEmpty()) continue;
            if (link && l.length() < 15) continue;          // "LTE 요금제 <link>"
            out.add(l);
        }
        // a "[데이터 추가충전]" header whose items were links only
        while (!out.isEmpty() && out.get(out.size() - 1).matches("\\[[^\\]]+\\]")) out.remove(out.size() - 1);
        return out.toArray(new String[0]);
    }

    static List<String> dedupe(String[] src) {
        List<String> kept = new ArrayList<String>();
        String prev = null;
        for (String line : src) {
            String n = norm(line);
            if (n.isEmpty()) continue;
            if (prev != null && (n.equals(prev) || similar(n, prev))) continue;
            kept.add(line.trim());
            prev = n;
        }
        return kept;
    }

    private static String norm(String line) {
        int c = line.indexOf(" : ");
        String s = c >= 0 && c < 12 ? line.substring(c + 3) : line;
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (Character.isLetterOrDigit(ch)) b.append(Character.toLowerCase(ch));
        }
        return b.toString();
    }

    private static boolean similar(String x, String y) {
        if (x.length() < 4 || y.length() < 4) return false;
        Set<String> gx = grams(x), gy = grams(y);
        int inter = 0;
        for (String g : gx) if (gy.contains(g)) inter++;
        int union = gx.size() + gy.size() - inter;
        return union > 0 && inter * 10 >= union * 7;
    }

    private static Set<String> grams(String s) {
        Set<String> g = new HashSet<String>();
        for (int i = 0; i + 2 <= s.length(); i++) g.add(s.substring(i, i + 2));
        return g;
    }

    private static String join(List<String> lines) {
        StringBuilder b = new StringBuilder();
        for (String l : lines) { if (b.length() > 0) b.append('\n'); b.append(l); }
        return b.toString();
    }

    private static int tokens(Object engine, String s) throws Exception {
        return ((Number) call(engine, "getTokenCount", s)).intValue();
    }

    private static Object call(Object o, String name, Object... args) throws Exception {
        for (Method m : o.getClass().getMethods()) {
            if (!m.getName().equals(name) || m.getParameterTypes().length != args.length) continue;
            return m.invoke(o, args);
        }
        throw new NoSuchMethodException(name);
    }

    /**
     * Call Assistant and Voice Recorder only accept call summaries laid out as
     * "Keywords: a, b" and "Summary: ..." lines (otherwise "no keywords" /
     * summary failed). The summary LoRA writes that layout; when the model
     * still answers with plain text, rebuild the layout here. Called first in
     * PostProcessManager.runPostProcess; only prompts that ask for the two
     * keywords (summarization.call) are touched. A repeated answer is cut off.
     */
    public static String fixSummary(String out, Object request, Object policy) {
        try {
            if (out == null) return null;
            Object type = call(request, "getType");
            if (type != null && "reply_config".equals(type.toString())) {
                String json = replyJson(out, (String) call(policy, "getPrompt"));
                if (json != null) return json;
            }
            if (type == null || !"summarize".equals(type.toString())) return out;
            String prompt = (String) call(policy, "getPrompt");
            if (prompt == null) return out;
            String digest = takeDigest(prompt);
            if (digest != null) return digest;
            if (!isCallSummary(prompt)) return cleanNote(out, prompt);
            String t = out.trim();
            // a second "Keywords:" means the model started over; keep the first answer
            int k = t.indexOf("Keywords:"), again = k < 0 ? -1 : t.indexOf("Keywords:", k + 1);
            if (again > 0) t = t.substring(0, again).trim();
            if (t.contains("Keywords:") && t.contains("Summary:")) return t.replaceAll("\\n{2,}", "\n");
            String body = t.replace("Keywords:", "").replace("Summary:", "").trim();
            if (body.length() == 0) return out;
            List<String> kw = new ArrayList<String>();
            for (String w : body.split("[^\\p{L}\\p{N}]+")) {
                w = stripParticle(w);
                if (w.length() >= 2 && !kw.contains(w)) kw.add(w);
                if (kw.size() == 2) break;
            }
            if (kw.isEmpty()) return out;
            if (kw.size() == 1) kw.add(kw.get(0));
            return "Keywords: " + kw.get(0) + ", " + kw.get(1) + "\nSummary: " + body;
        } catch (Throwable e) {
            return out;
        }
    }

    /**
     * Notification and note summaries: the model sometimes starts a second
     * take after a blank line, or restates a sentence it already wrote. Keep
     * the first take and drop sentences that repeat an earlier one.
     */
    static String cleanNote(String out) { return cleanNote(out, ""); }

    static String cleanNote(String out, String prompt) {
        String t = stripInvented(out.replace("\\/", "/"), prompt).trim();
        if (t.isEmpty()) return out;
        t = t.split("\\n\\s*\\n")[0].trim();
        List<String> seen = new ArrayList<String>();
        StringBuilder b = new StringBuilder();
        for (String line : t.split("\n")) {
            StringBuilder l = new StringBuilder();
            for (String sentence : line.trim().split("(?<=[.?!。？！])\\s+")) {
                String n = norm(sentence);
                if (n.isEmpty()) continue;
                boolean dup = false;
                for (String o : seen) if (n.equals(o) || similar(n, o) || o.contains(n)) { dup = true; break; }
                if (dup) continue;
                seen.add(n);
                if (l.length() > 0) l.append(' ');
                l.append(sentence.trim());
            }
            if (l.length() == 0) continue;
            if (b.length() > 0) b.append('\n');
            b.append(l);
        }
        return b.length() > 0 ? b.toString() : t;
    }

    // Hashtags and emoji the model tacks on ("📱💻#KT데이터잔량") that the input never had.
    static String stripInvented(String out, String prompt) {
        String src = prompt == null ? "" : prompt;
        StringBuilder b = new StringBuilder();
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("#[^\\s#]+").matcher(out);
        int last = 0;
        while (m.find()) {
            b.append(out, last, m.start());
            if (src.contains(m.group())) b.append(m.group());
            last = m.end();
        }
        b.append(out.substring(last));
        String t = b.toString();
        StringBuilder e = new StringBuilder();
        for (int i = 0; i < t.length(); ) {
            int cp = t.codePointAt(i);
            int ty = Character.getType(cp);
            boolean emoji = cp >= 0x1F000 || ty == Character.OTHER_SYMBOL || cp == 0xFE0F || cp == 0x200D;
            if (!emoji || src.contains(new String(Character.toChars(cp)))) e.appendCodePoint(cp);
            i += Character.charCount(cp);
        }
        return e.toString().replaceAll("[ \\t]{2,}", " ").replaceAll("(?m)[ \\t]+$", "");
    }

    // The "2 keywords" part of each summarization.call task line
    // (lora/prompts_summary.json): only those answers use "Keywords:/Summary:".
    private static final String[] CALL_MARKERS = {"키워드 2개", "2 keywords", "2个关键词",
            "キーワードを2つ", "2 palabras clave", "2 mots-clés", "2 Schlüsselwörter",
            "2 parole chiave", "2 palavras-chave"};

    private static boolean isCallSummary(String prompt) {
        for (String m : CALL_MARKERS) if (prompt.contains(m)) return true;
        return false;
    }

    private static final String[] PARTICLES = {"에서", "으로", "은", "는", "이", "가",
            "을", "를", "에", "로", "과", "와", "의", "도"};

    private static String stripParticle(String w) {
        for (String p : PARTICLES)
            if (w.endsWith(p) && w.length() > p.length()) return w.substring(0, w.length() - p.length());
        return w;
    }

    /**
     * Screen-off notification summaries reach this Language Core as
     * "action_point_summary", which its Type enum does not know; run them as
     * a plain summarize request instead. Called first in JsonUtil.parseRequest.
     */
    // Ss_llm_1b summary languages; AiCore tags notification summaries with the
    // language detected from the notification text, so an English message on a
    // Korean phone would be summarized in English.
    private static final Set<String> SUMMARY_LANGS = new HashSet<>(java.util.Arrays.asList(
            "ko", "en", "zh", "ja", "es", "fr", "de", "it", "pt"));

    public static String fixRequest(String json) {
        if (json != null && json.indexOf(REPLY_TASK) >= 0) return replyRequest(json);
        if (json == null || json.indexOf("action_point_summary") < 0) return json;
        String out = json.replaceAll("(\"type\"\\s*:\\s*\")action_point_summary\"", "$1summarize\"");
        if (out.equals(json)) return json;
        String sys = java.util.Locale.getDefault().getLanguage();
        if (SUMMARY_LANGS.contains(sys)) {
            out = out.replaceAll("(\"lang\"\\s*:\\s*\")[^\"]*\"", "$1" + sys + "\"");
        }
        out = unwrapContent(out);
        android.util.Log.i("RezossPromptFit", "action_point_summary -> summarize (" + sys + "): " + json);
        return out;
    }

    /*
     * One UI 9 keyboard "AI reply" (aioskernelservice) sends type "generic" with an
     * English task asking for {"negative","neutral","positive"} JSON. Generic runs on
     * the summary LoRA with the language detected from that English task, so the
     * 1B model summarized the chat and the keyboard waited forever. Ask the stock
     * smart-reply path instead (reply_config, its LoRA, the chat's language) and
     * shape its candidates into the JSON the keyboard parses.
     */
    private static final String REPLY_TASK = "Suggest three different replies";
    private static final java.util.Map<String, String> REPLY_PENDING =
            new java.util.concurrent.ConcurrentHashMap<String, String>();

    static String replyRequest(String json) {
        try {
            int k = json.indexOf("\"content\"");
            if (k < 0) return json;
            int q = json.indexOf('"', json.indexOf(':', k + 9));
            int[] end = new int[1];
            String content = readString(json, q, end);
            int a = content.indexOf("[{<(Input)>}]"), b = content.indexOf("[{<(Reply)>}]");
            if (a < 0) return json;
            String input = content.substring(a + 13, b > a ? b : content.length());
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("\"speaker\"\\s*:\\s*\"([^\"]*)\"\\s*,\\s*\"text\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"")
                    .matcher(input);
            List<String> lines = new ArrayList<String>();
            while (m.find()) {
                String t = m.group(2).replace("\\\"", "\"").replace("\\n", " ").trim();
                if (t.isEmpty()) continue;
                lines.add(("sender".equals(m.group(1)) ? "Others: " : "Me: ") + t);
            }
            if (lines.isEmpty()) return json;
            while (lines.size() > 3) lines.remove(0);
            String conv = join(lines);
            String lang = "ko";
            java.util.regex.Matcher l = java.util.regex.Pattern.compile("\"lang\"\\s*:\\s*\"([a-z]{2})").matcher(json);
            if (l.find()) lang = l.group(1);
            if (REPLY_PENDING.size() > 16) REPLY_PENDING.clear();
            REPLY_PENDING.put(conv, lang);
            String app = "com.samsung.android.aioskernelservice";
            java.util.regex.Matcher r = java.util.regex.Pattern.compile("\"requestedApp\"\\s*:\\s*\"([^\"]+)\"").matcher(json);
            if (r.find()) app = r.group(1);
            String out = "{\"content\":" + quote(conv) + ",\"promptParam\":{\"target_language\":\"" + lang
                    + "\"},\"requestedApp\":\"" + app + "\",\"type\":\"reply_config\"}";
            android.util.Log.i("RezossPromptFit", "AI reply generic -> reply_config (" + lang + ", " + lines.size() + " lines)");
            return out;
        } catch (Throwable t) {
            return json;
        }
    }

    static String replyJson(String out, String prompt) {
        if (prompt == null) return null;
        String lang = null;
        for (java.util.Map.Entry<String, String> e : REPLY_PENDING.entrySet()) {
            if (prompt.contains(e.getKey())) { lang = e.getValue(); REPLY_PENDING.remove(e.getKey()); break; }
        }
        if (lang == null) return null;
        List<String> got = new ArrayList<String>();
        for (String l : stripInvented(out, prompt).split("\n")) {
            String t = l.replaceAll("^\\s*(\\d+[.)]|[-*•]|(Me|User|나)\\s*:)\\s*", "").replaceAll("^[\"']|[\"']$", "").trim();
            if (t.isEmpty() || t.length() > 60) continue;
            boolean dup = false;
            for (String g : got) if (similar(norm(g), norm(t)) || norm(g).equals(norm(t))) dup = true;
            if (!dup) got.add(t);
        }
        boolean ko = "ko".equals(lang);
        // fill missing slots with plain stock answers so the keyboard always has three chips
        String[] fb = ko ? new String[] {"지금은 좀 어려워요", "어떤 거요?", "좋아요!"}
                         : new String[] {"Sorry, I can't right now", "What do you mean?", "Sounds good!"};
        String pos = got.size() > 0 ? got.get(0) : fb[2];
        String neu = got.size() > 1 ? got.get(1) : fb[1];
        String neg = got.size() > 2 ? got.get(2) : fb[0];
        android.util.Log.i("RezossPromptFit", "AI reply candidates " + got.size() + " -> JSON");
        return "{\"negative\":" + quote(neg) + ",\"neutral\":" + quote(neu) + ",\"positive\":" + quote(pos) + "}";
    }

    // Lines that only say a sticker/photo was sent: nothing to summarize.
    private static final String[] PLACEHOLDERS = {"이모티콘을 보냈습니다.", "사진을 보냈습니다.",
            "동영상을 보냈습니다.", "파일을 보냈습니다.", "음성메시지를 보냈습니다.", "삭제된 메시지입니다."};

    /**
     * AiCore's action_point_summary "content" is itself JSON:
     * {"type":"group","conversation":"name: text\n..."}. Hand the model the
     * conversation lines instead of the escaped JSON, without sticker-only
     * lines (unless that is all there is).
     */
    static String unwrapContent(String json) {
        try {
            int k = json.indexOf("\"content\"");
            if (k < 0) return json;
            int q = json.indexOf('"', json.indexOf(':', k + 9));
            int[] end = new int[1];
            String content = readString(json, q, end);
            String c = content.trim();
            if (!c.startsWith("{")) return json;
            int ck = c.indexOf("\"conversation\"");
            if (ck < 0) return json;
            String conv = readString(c, c.indexOf('"', c.indexOf(':', ck + 14)), new int[1]);
            List<String> kept = new ArrayList<String>(), all = new ArrayList<String>();
            for (String line : conv.split("\n")) {
                String l = line.trim();
                if (l.isEmpty()) continue;
                all.add(l);
                boolean ph = false;
                for (String p : PLACEHOLDERS) if (l.endsWith(": " + p) || l.equals(p)) { ph = true; break; }
                if (!ph) kept.add(shortNick(l));
            }
            String text = join(kept.isEmpty() ? all : kept);
            List<String> named = new ArrayList<String>();
            for (String l : all) named.add(shortNick(l));
            String digest = groupDigest(named);
            if (digest != null) {
                // The model only gets a placeholder; fixSummary answers with the digest.
                String id = Long.toString(System.nanoTime(), 36);
                if (DIGESTS.size() > 32) DIGESTS.clear();
                DIGESTS.put(id, digest);
                text = DIGEST_MARK + id;
            }
            return json.substring(0, q) + quote(text) + json.substring(end[0]);
        } catch (Throwable t) {
            return json;
        }
    }

    // Group chats with three or more people: ss_llm_1b cannot keep track of
    // who said what there (it swaps speakers and invents topics), so they get
    // an extractive digest instead: each person's most substantial lines.
    private static final String DIGEST_MARK = "RZDIGEST:";
    private static final java.util.Map<String, String> DIGESTS =
            new java.util.concurrent.ConcurrentHashMap<String, String>();
    private static final int DIGEST_SPEAKERS = 4, DIGEST_LINES = 1, DIGEST_CHARS = 22;

    static String takeDigest(String prompt) {
        int m = prompt.indexOf(DIGEST_MARK);
        if (m < 0) return null;
        int e = m + DIGEST_MARK.length();
        while (e < prompt.length() && Character.isLetterOrDigit(prompt.charAt(e))) e++;
        return DIGESTS.remove(prompt.substring(m + DIGEST_MARK.length(), e));
    }

    private static boolean filler(String t) {
        String x = t.replaceAll("[ㄱ-ㅎㅏ-ㅣ.,!?~^ ]", "");
        if (x.length() < 2) return true;
        for (String p : PLACEHOLDERS) if (t.equals(p)) return true;
        return false;
    }

    static String groupDigest(List<String> lines) {
        List<String> names = new ArrayList<String>();
        java.util.Map<String, List<String>> said = new java.util.HashMap<String, List<String>>();
        java.util.Map<String, Integer> count = new java.util.HashMap<String, Integer>();
        String last = null;
        for (String l : lines) {
            int c = l.indexOf(": ");
            String who, t;
            if (c > 0 && c <= 40) { who = l.substring(0, c).trim(); t = l.substring(c + 2).trim(); }
            else if (last != null) { who = last; t = l.trim(); }      // continuation of a message
            else continue;
            last = who;
            if (!said.containsKey(who)) { names.add(who); said.put(who, new ArrayList<String>()); count.put(who, 0); }
            count.put(who, count.get(who) + 1);
            if (t.startsWith("샵검색: ")) t = t.substring(5).trim() + " 공유";
            if (!filler(t)) said.get(who).add(t);
        }
        if (names.size() < 3) return null;
        List<String> talkers = new ArrayList<String>();
        for (String n : names) if (!said.get(n).isEmpty()) talkers.add(n);
        if (talkers.isEmpty()) {
            return join3(names) + "이(가) 이모티콘과 웃음을 주고받았다.";
        }
        // the most active talkers, kept in order of appearance
        List<String> top = new ArrayList<String>(talkers);
        java.util.Collections.sort(top, (a, b) -> said.get(b).size() - said.get(a).size());
        top = top.subList(0, Math.min(DIGEST_SPEAKERS, top.size()));
        StringBuilder b = new StringBuilder();
        for (String n : talkers) {
            if (!top.contains(n)) continue;
            List<String> msgs = new ArrayList<String>(said.get(n));
            List<String> best = new ArrayList<String>(msgs);
            java.util.Collections.sort(best, (x, y) -> y.length() - x.length());
            best = best.subList(0, Math.min(DIGEST_LINES, best.size()));
            StringBuilder l = new StringBuilder(n).append(": ");
            boolean first = true;
            for (String m : msgs) {                                   // original order
                if (!best.contains(m)) continue;
                if (!first) l.append(", ");
                m = m.replaceAll("[.。]+$", "");
                if (m.length() > DIGEST_CHARS) {
                    int cut = m.lastIndexOf(' ', DIGEST_CHARS);       // end on a word
                    m = m.substring(0, cut > DIGEST_CHARS / 2 ? cut : DIGEST_CHARS).replaceAll("[,\\s]+$", "") + "…";
                }
                l.append(m);
                first = false;
            }
            if (b.length() > 0) b.append('\n');
            b.append(l);
        }
        int rest = names.size() - top.size();
        if (rest > 0) b.append('\n').append("외 ").append(rest).append("명 대화");
        return b.toString();
    }

    private static String join3(List<String> n) {
        if (n.size() <= 3) return String.join(", ", n);
        return String.join(", ", n.subList(0, 3)) + " 외 " + (n.size() - 3) + "명";
    }

    /**
     * KakaoTalk nicknames carry "name/device/role" tags ("우덕잉/RTX5070/M5아패프로",
     * "M1 / 아이폰16프로, 13프로") that the 1B model mixes into what was said.
     * Keep the name before the first slash and drop a trailing "(...)".
     */
    static String shortNick(String line) {
        int c = line.indexOf(": ");
        if (c <= 0 || c > 40) return line;
        String nick = line.substring(0, c), rest = line.substring(c);
        // "name/device/role", "방장 | AI, 전기차 전도사", "Window | 18Pro"
        int sl = -1;
        for (char sep : new char[] {'/', '|'}) {
            int i = nick.indexOf(sep);
            if (i > 0 && (sl < 0 || i < sl)) sl = i;
        }
        if (sl > 0) nick = nick.substring(0, sl);
        nick = nick.replaceAll("\\s*\\([^)]*\\)\\s*$", "").trim();
        return nick.isEmpty() ? line : nick + rest;
    }

    // Decode the JSON string literal starting at the quote s[q]; end[0] = index after it.
    private static String readString(String s, int q, int[] end) {
        StringBuilder b = new StringBuilder();
        int i = q + 1;
        for (; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch == '"') break;
            if (ch != '\\') { b.append(ch); continue; }
            char e = s.charAt(++i);
            switch (e) {
                case 'n': b.append('\n'); break;
                case 'r': b.append('\r'); break;
                case 't': b.append('\t'); break;
                case 'b': b.append('\b'); break;
                case 'f': b.append('\f'); break;
                case 'u': b.append((char) Integer.parseInt(s.substring(i + 1, i + 5), 16)); i += 4; break;
                default: b.append(e);
            }
        }
        end[0] = i + 1;
        return b.toString();
    }

    private static String quote(String s) {
        StringBuilder b = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            switch (ch) {
                case '"': b.append("\\\""); break;
                case '\\': b.append("\\\\"); break;
                case '\n': b.append("\\n"); break;
                case '\r': b.append("\\r"); break;
                case '\t': b.append("\\t"); break;
                default:
                    if (ch < 0x20) b.append(String.format("\\u%04x", (int) ch));
                    else b.append(ch);
            }
        }
        return b.append('"').toString();
    }
}
