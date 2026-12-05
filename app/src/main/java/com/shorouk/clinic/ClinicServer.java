package com.shorouk.clinic;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.concurrent.*;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

/** سيرفر عيادة الشروق (نسخة جافا من server.py): بيشتغل جوه التطبيق على موبايل السكرتارية. */
@SuppressWarnings({"unchecked", "rawtypes"})
public class ClinicServer {
    public interface Assets { byte[] index() throws IOException; }
    public interface Listener { void onNotify(String title, String text); }
    private volatile Listener listener;
    public void setListener(Listener l) { listener = l; }

    private static final Set<String> MED = new HashSet<>(Arrays.asList("m", "dx", "rx", "nt"));
    private static final String JSON = "application/json; charset=utf-8";
    private final File dir, dataFile;
    private final int port;
    private final Assets assets;
    private final Object lock = new Object();
    private final Map<String, Object> S;
    private final Map<String, String> tokens = new ConcurrentHashMap<>();
    private final Map<String, long[]> fails = new ConcurrentHashMap<>();
    private final SecureRandom rnd = new SecureRandom();
    private ServerSocket ss;
    private ExecutorService pool;

    public ClinicServer(File dir, int port, Assets assets) {
        this.dir = dir; this.port = port; this.assets = assets;
        dir.mkdirs();
        dataFile = new File(dir, "data.json");
        Map<String, Object> s = null;
        if (dataFile.exists()) {
            try {
                Object o = Json.parse(new String(readAll(new FileInputStream(dataFile)), StandardCharsets.UTF_8));
                if (o instanceof Map) s = (Map<String, Object>) o;
            } catch (Exception e) {
                dataFile.renameTo(new File(dir, "data.json.corrupt"));
            }
        }
        if (s == null) s = new LinkedHashMap<>();
        if (!(s.get("ver") instanceof Number)) s.put("ver", 1L); else s.put("ver", ((Number) s.get("ver")).longValue());
        for (String k : new String[]{"p", "v", "s", "log", "n"}) if (!(s.get(k) instanceof List)) s.put(k, new ArrayList<>());
        if (!(s.get("acct") instanceof Map)) s.put("acct", new LinkedHashMap<>());
        S = s;
    }

    public void start() throws IOException {
        ss = new ServerSocket();
        ss.setReuseAddress(true);
        ss.bind(new InetSocketAddress(port));
        pool = Executors.newCachedThreadPool();
        Thread t = new Thread(() -> {
            while (!ss.isClosed()) {
                try {
                    final Socket sk = ss.accept();
                    pool.execute(() -> handle(sk));
                } catch (IOException e) {
                    if (ss.isClosed()) break;
                }
            }
        });
        t.setDaemon(true);
        t.start();
    }

    public void stop() {
        try { ss.close(); } catch (Exception e) { }
        if (pool != null) pool.shutdownNow();
    }

    // ---------- تخزين ----------
    private List<Map<String, Object>> L(String k) { return (List<Map<String, Object>>) S.get(k); }
    private Map<String, Object> acct() { return (Map<String, Object>) S.get("acct"); }
    private static Map<String, Object> find(List<Map<String, Object>> l, String id) {
        for (Map<String, Object> r : l) if (id.equals(r.get("id"))) return r;
        return null;
    }
    private void save() throws IOException {
        byte[] b = Json.stringify(S).getBytes(StandardCharsets.UTF_8);
        File tmp = new File(dir, "data.json.tmp");
        try (FileOutputStream o = new FileOutputStream(tmp)) { o.write(b); o.getFD().sync(); }
        Files.move(tmp.toPath(), dataFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
        File bd = new File(dir, "backups");
        bd.mkdirs();
        File bk = new File(bd, "data-" + new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date()) + ".json");
        if (!bk.exists()) Files.copy(dataFile.toPath(), bk.toPath());
    }
    static byte[] readAll(InputStream in) throws IOException {
        try { ByteArrayOutputStream o = new ByteArrayOutputStream(); byte[] b = new byte[8192]; int n;
            while ((n = in.read(b)) > 0) o.write(b, 0, n);
            return o.toByteArray(); } finally { in.close(); }
    }

    // ---------- أدوات ----------
    static String phoneNorm(String x) {
        StringBuilder sb = new StringBuilder();
        for (char c : x.toCharArray()) {
            if (c >= '\u0660' && c <= '\u0669') sb.append((char) ('0' + c - '\u0660'));
            else if (c >= '0' && c <= '9') sb.append(c);
        }
        String d = sb.toString();
        if (d.startsWith("0020")) d = d.substring(4);
        else if (d.startsWith("20") && d.length() >= 12) d = d.substring(2);
        if (d.length() == 10 && d.charAt(0) == '1') d = "0" + d;
        return d;
    }
    static String hex(byte[] b) { StringBuilder s = new StringBuilder(); for (byte x : b) s.append(String.format("%02x", x)); return s.toString(); }
    static byte[] unhex(String s) { byte[] o = new byte[s.length() / 2]; for (int i = 0; i < o.length; i++) o[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16); return o; }
    private String randHex(int n) { byte[] b = new byte[n]; rnd.nextBytes(b); return hex(b); }
    static String pinHash(String pin, String saltHex) throws GeneralSecurityException {
        SecretKeyFactory f = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256");
        return hex(f.generateSecret(new PBEKeySpec(pin.toCharArray(), unhex(saltHex), 100000, 256)).getEncoded());
    }
    private boolean pinOk(String pin, Map<String, Object> a) {
        try { return MessageDigest.isEqual(pinHash(pin, (String) a.get("salt")).getBytes(), ((String) a.get("hash")).getBytes()); }
        catch (Exception e) { return false; }
    }
    private Map<String, Object> makeAcct(String pin) throws GeneralSecurityException {
        String salt = randHex(16);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("salt", salt); m.put("hash", pinHash(pin, salt));
        return m;
    }
    public static List<String> ips() {
        TreeSet<String> o = new TreeSet<>();
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                String n = ni.getName();
                if (!ni.isUp() || ni.isLoopback() || n.startsWith("rmnet") || n.startsWith("ccmni") || n.startsWith("tun") || n.startsWith("dummy") || n.startsWith("v4-")) continue;
                for (InetAddress a : Collections.list(ni.getInetAddresses()))
                    if (a instanceof Inet4Address && !a.isLoopbackAddress()) o.add(a.getHostAddress());
            }
        } catch (Exception e) { }
        return new ArrayList<>(o);
    }
    private String nameOfVisit(String vid) {
        Map<String, Object> v = find(L("v"), vid);
        if (v == null) return "";
        Map<String, Object> p = find(L("p"), String.valueOf(v.get("pid")));
        return p == null ? "" : String.valueOf(p.get("name"));
    }
    private void addNote(String id, String type, String text) {
        L("n").add(obj("id", id, "t", System.currentTimeMillis(), "type", type, "text", text));
        List<Map<String, Object>> l = L("n");
        if (l.size() > 100) S.put("n", new ArrayList<>(l.subList(l.size() - 100, l.size())));
        Listener ls = listener;
        if (ls != null) { try { ls.onNotify("عيادة الشروق", text); } catch (Exception e) { } }
    }
    private List<Object> tail(String k, int n) {
        List<Map<String, Object>> l = L(k);
        return new ArrayList<Object>(l.subList(Math.max(0, l.size() - n), l.size()));
    }
    private static Map<String, Object> obj(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return m;
    }

    // ---------- HTTP ----------
    private static String line(InputStream in) throws IOException {
        StringBuilder sb = new StringBuilder();
        int c;
        while ((c = in.read()) >= 0) {
            if (c == '\n') break;
            if (c != '\r') sb.append((char) c);
            if (sb.length() > 8192) throw new IOException("line too long");
        }
        return (c < 0 && sb.length() == 0) ? null : sb.toString();
    }
    private void send(OutputStream out, int code, byte[] body, String ct) throws IOException {
        String reason = code == 200 ? "OK" : code == 204 ? "No Content" : code == 400 ? "Bad Request" : code == 401 ? "Unauthorized" : code == 403 ? "Forbidden" : code == 404 ? "Not Found" : code == 429 ? "Too Many Requests" : "Error";
        String head = "HTTP/1.1 " + code + " " + reason + "\r\nContent-Type: " + ct + "\r\nContent-Length: " + body.length
                + "\r\nCache-Control: no-store\r\nAccess-Control-Allow-Origin: *\r\nAccess-Control-Allow-Headers: Content-Type, X-Token"
                + "\r\nAccess-Control-Allow-Methods: GET, POST, OPTIONS\r\nAccess-Control-Allow-Private-Network: true\r\nConnection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.ISO_8859_1));
        out.write(body);
        out.flush();
    }
    private void sendJ(OutputStream out, int code, Object o) throws IOException {
        send(out, code, Json.stringify(o).getBytes(StandardCharsets.UTF_8), JSON);
    }

    private void handle(Socket sock) {
        try {
            sock.setSoTimeout(20000);
            InputStream in = new BufferedInputStream(sock.getInputStream());
            OutputStream out = sock.getOutputStream();
            String rl = line(in);
            if (rl == null || rl.isEmpty()) return;
            String[] pt = rl.split(" ");
            if (pt.length < 2) return;
            Map<String, String> h = new HashMap<>();
            String ln;
            while ((ln = line(in)) != null && !ln.isEmpty()) {
                int c = ln.indexOf(':');
                if (c > 0) h.put(ln.substring(0, c).trim().toLowerCase(Locale.ROOT), ln.substring(c + 1).trim());
            }
            int len = 0;
            try { len = Integer.parseInt(h.containsKey("content-length") ? h.get("content-length") : "0"); } catch (Exception e) { }
            if (len < 0 || len > 2000000) { sendJ(out, 400, obj("error", "bad request")); return; }
            byte[] body = new byte[len];
            int got = 0;
            while (got < len) { int r = in.read(body, got, len - got); if (r < 0) break; got += r; }
            route(out, pt[0], pt[1], h, body, sock.getInetAddress().isLoopbackAddress(), sock.getInetAddress().getHostAddress());
        } catch (Exception e) {
            // اتصال اتقطع: عادي
        } finally {
            try { sock.close(); } catch (IOException e) { }
        }
    }

    private void route(OutputStream out, String m, String target, Map<String, String> h, byte[] body, boolean local, String ip) throws Exception {
        String path = target, query = "";
        int q = target.indexOf('?');
        if (q >= 0) { path = target.substring(0, q); query = target.substring(q + 1); }
        if (m.equals("OPTIONS")) { send(out, 204, new byte[0], JSON); return; }
        String tk = h.get("x-token");
        String role = tk == null ? null : tokens.get(tk);
        if (m.equals("GET")) {
            if (path.equals("/") || path.equals("/index.html")) {
                try { send(out, 200, assets.index(), "text/html; charset=utf-8"); }
                catch (IOException e) { sendJ(out, 404, obj("error", "index.html missing")); }
            } else if (path.equals("/api/info")) {
                synchronized (lock) { sendJ(out, 200, obj("ips", ips(), "port", (long) port, "setup", !acct().isEmpty())); }
            } else if (path.equals("/api/data")) {
                if (role == null) { sendJ(out, 401, obj("error", "login")); return; }
                long v = -1;
                for (String kv : query.split("&")) if (kv.startsWith("ver=")) { try { v = Long.parseLong(kv.substring(4)); } catch (Exception e) { } }
                synchronized (lock) {
                    long cur = (Long) S.get("ver");
                    if (v == cur) sendJ(out, 200, obj("same", true, "ver", cur));
                    else sendJ(out, 200, obj("ver", cur, "p", S.get("p"), "v", S.get("v"), "s", S.get("s"), "n", tail("n", 30)));
                }
            } else if (path.equals("/api/log")) {
                if (!"doc".equals(role)) { sendJ(out, 401, obj("error", "doctor only")); return; }
                synchronized (lock) {
                    List<Map<String, Object>> l = L("log");
                    List<Object> r = new ArrayList<>(l.subList(Math.max(0, l.size() - 200), l.size()));
                    Collections.reverse(r);
                    sendJ(out, 200, r);
                }
            } else sendJ(out, 404, obj());
            return;
        }
        if (!m.equals("POST")) { sendJ(out, 404, obj()); return; }
        Object parsed;
        try { String t = new String(body, StandardCharsets.UTF_8); parsed = t.trim().isEmpty() ? new LinkedHashMap<String, Object>() : Json.parse(t); }
        catch (Exception e) { sendJ(out, 400, obj("error", "bad request")); return; }
        if (!(parsed instanceof Map)) { sendJ(out, 400, obj("error", "bad request")); return; }
        Map<String, Object> d = (Map<String, Object>) parsed;
        synchronized (lock) {
            if (path.equals("/api/setup")) {
                if (!local) { sendJ(out, 403, obj("error", "الإعداد من موبايل السكرتارية بس")); return; }
                String sec = String.valueOf(d.getOrDefault("secretary", ""));
                if (sec.length() < 4 || sec.length() > 16) { sendJ(out, 400, obj("error", "short")); return; }
                if (!acct().isEmpty()) {
                    Map<String, Object> doc = (Map<String, Object>) acct().get("doctor");
                    if (!pinOk(String.valueOf(d.getOrDefault("current", "")), doc)) { sendJ(out, 403, obj("error", "wrong")); return; }
                    acct().put("secretary", makeAcct(sec));
                } else {
                    String dp = String.valueOf(d.getOrDefault("doctor", ""));
                    if (dp.length() < 4 || dp.length() > 16) { sendJ(out, 400, obj("error", "short")); return; }
                    Map<String, Object> da = makeAcct(dp);
                    da.put("esalt", randHex(16));
                    acct().put("doctor", da);
                    acct().put("secretary", makeAcct(sec));
                }
                tokens.values().removeIf(r -> r.equals("sec"));
                save();
                sendJ(out, 200, obj("ok", true));
            } else if (path.equals("/api/login")) {
                long[] f = fails.get(ip);
                if (f != null && System.currentTimeMillis() < f[1]) { sendJ(out, 429, obj("error", "locked")); return; }
                String rn = String.valueOf(d.get("role"));
                String role2 = rn.equals("doctor") ? "doc" : rn.equals("secretary") ? "sec" : null;
                Map<String, Object> a = (Map<String, Object>) acct().get(rn);
                if (role2 == null || a == null || !pinOk(String.valueOf(d.getOrDefault("pin", "")), a)) {
                    long cnt = (f == null ? 0 : f[0]) + 1;
                    fails.put(ip, cnt >= 5 ? new long[]{0, System.currentTimeMillis() + 30000} : new long[]{cnt, 0});
                    sendJ(out, 401, obj("error", "wrong"));
                    return;
                }
                fails.remove(ip);
                String t = randHex(16);
                tokens.put(t, role2);
                Object es = a.get("esalt");
                sendJ(out, 200, obj("token", t, "esalt", es == null ? "" : es));
            } else if (path.equals("/api/ops")) {
                if (role == null) { sendJ(out, 401, obj("error", "login")); return; }
                if (!(d.get("ops") instanceof List)) { sendJ(out, 400, obj("error", "bad")); return; }
                sendJ(out, 200, applyOps(role, (List<Object>) d.get("ops")));
            } else sendJ(out, 404, obj());
        }
    }

    private Map<String, Object> applyOps(String role, List<Object> ops) throws IOException {
        Map<String, Object> remap = new LinkedHashMap<>();
        List<Object> res = new ArrayList<>();
        for (Object oo : ops) {
            if (!(oo instanceof Map)) { res.add("bad"); continue; }
            Map o = (Map) oo;
            Object k = o.get("k"), r0 = o.get("rec");
            if (!("p".equals(k) || "v".equals(k) || "s".equals(k) || "n".equals(k)) || !(r0 instanceof Map) || !(((Map) r0).get("id") instanceof String)) { res.add("bad"); continue; }
            String kk = (String) k;
            Map<String, Object> rec = new LinkedHashMap<>((Map<String, Object>) r0);
            if (kk.equals("n")) {
                if (!"doc".equals(role)) { res.add("denied"); continue; }
                String vid = rec.get("vid") instanceof String ? (String) rec.get("vid") : "";
                String nm = nameOfVisit(vid);
                String text = (rec.get("msg") instanceof String && !((String) rec.get("msg")).isEmpty()) ? (String) rec.get("msg")
                        : "الدكتور بيستدعيك" + (nm.isEmpty() ? "" : " بخصوص: " + nm);
                addNote((String) rec.get("id"), "call", text);
                res.add("ok");
                continue;
            }
            if (kk.equals("s") && !"doc".equals(role)) { res.add("denied"); continue; }
            if (kk.equals("v") && !"doc".equals(role)) {
                boolean bad = false;
                for (String f : MED) if (rec.containsKey(f)) bad = true;
                if (bad) { res.add("denied"); continue; }
            }
            rec.remove("u");
            if (kk.equals("v") && rec.get("time") != null && !String.valueOf(rec.get("time")).matches("([01][0-9]|2[0-3]):[0-5][0-9]")) { res.add("bad"); continue; }
            if (kk.equals("p") && rec.get("age") != null && !(rec.get("age") instanceof Number && ((Number) rec.get("age")).doubleValue() >= 0 && ((Number) rec.get("age")).doubleValue() <= 150)) { res.add("bad"); continue; }
            if (kk.equals("s") && "sched".equals(rec.get("id")) && rec.get("gap") != null && !(rec.get("gap") instanceof Number && ((Number) rec.get("gap")).doubleValue() >= 1 && ((Number) rec.get("gap")).doubleValue() <= 240)) { res.add("bad"); continue; }
            String id = (String) rec.get("id");
            if (kk.equals("v") && rec.get("pid") instanceof String && remap.containsKey(rec.get("pid"))) rec.put("pid", remap.get(rec.get("pid")));
            if (kk.equals("p")) {
                if (rec.get("phone") != null && phoneNorm(String.valueOf(rec.get("phone"))).length() > 13) { res.add("bad"); continue; }
                if (rec.get("addr") != null && String.valueOf(rec.get("addr")).length() > 200) { res.add("bad"); continue; }
                if (rec.containsKey("phone")) rec.put("nph", phoneNorm(String.valueOf(rec.get("phone"))));
                if (find(L("p"), id) == null) {
                    Map<String, Object> dup = null;
                    for (Map<String, Object> r : L("p")) {
                        Object n = r.get("nph");
                        if (n != null && !"".equals(n) && n.equals(rec.get("nph"))) { dup = r; break; }
                    }
                    if (dup != null) { remap.put(id, dup.get("id")); res.add("dup"); continue; }
                }
            }
            long now = System.currentTimeMillis();
            rec.put("u", now);
            Map<String, Object> ex = find(L(kk), id);
            String op;
            List<Object> ch = new ArrayList<>();
            Map<String, Object> old = new LinkedHashMap<>(), nw = new LinkedHashMap<>();
            if (ex != null) {
                for (Map.Entry<String, Object> e : rec.entrySet()) {
                    String f = e.getKey();
                    if (f.equals("u")) continue;
                    if (!Objects.equals(ex.get(f), e.getValue())) {
                        ch.add(f);
                        if (!MED.contains(f)) { old.put(f, ex.get(f)); nw.put(f, e.getValue()); }
                    }
                }
                ex.putAll(rec);
                op = "edit";
            } else {
                L(kk).add(rec);
                for (String f : rec.keySet()) if (!f.equals("u")) { ch.add(f); if (!MED.contains(f)) nw.put(f, rec.get(f)); }
                op = "create";
            }
            Object nflag = o.get("n");
            if ("doc".equals(role) && kk.equals("v") && ch.contains("st") && ("enter".equals(nflag) || "done".equals(nflag))) {
                String nm = nameOfVisit(id);
                addNote(randHex(6), (String) nflag, "enter".equals(nflag) ? "الدكتور بدأ الكشف مع: " + nm : "الدكتور خلّص كشف: " + nm + " — ادخّل المريض التالي");
            }
            if (!ch.isEmpty()) L("log").add(obj("t", now, "by", role, "k", kk, "id", id, "op", op, "f", ch, "old", old, "new", nw));
            res.add("ok");
        }
        List<Map<String, Object>> lg = L("log");
        if (lg.size() > 3000) S.put("log", new ArrayList<>(lg.subList(lg.size() - 3000, lg.size())));
        S.put("ver", (Long) S.get("ver") + 1);
        save();
        return obj("ver", S.get("ver"), "res", res, "remap", remap);
    }

    // ---------- JSON صغير ----------
    static final class Json {
        private final String s; private int i;
        private Json(String s) { this.s = s; }
        static Object parse(String s) { Json j = new Json(s); Object v = j.value(); j.ws(); if (j.i != s.length()) throw new RuntimeException("trailing"); return v; }
        private void ws() { while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++; }
        private Object value() {
            ws();
            char c = s.charAt(i);
            if (c == '{') return obj();
            if (c == '[') return arr();
            if (c == '"') return str();
            if (s.startsWith("true", i)) { i += 4; return Boolean.TRUE; }
            if (s.startsWith("false", i)) { i += 5; return Boolean.FALSE; }
            if (s.startsWith("null", i)) { i += 4; return null; }
            return num();
        }
        private Map<String, Object> obj() {
            Map<String, Object> m = new LinkedHashMap<>();
            i++; ws();
            if (s.charAt(i) == '}') { i++; return m; }
            while (true) {
                ws(); String k = str(); ws();
                if (s.charAt(i++) != ':') throw new RuntimeException("colon");
                m.put(k, value()); ws();
                char c = s.charAt(i++);
                if (c == '}') break;
                if (c != ',') throw new RuntimeException("comma");
            }
            return m;
        }
        private List<Object> arr() {
            List<Object> l = new ArrayList<>();
            i++; ws();
            if (s.charAt(i) == ']') { i++; return l; }
            while (true) {
                l.add(value()); ws();
                char c = s.charAt(i++);
                if (c == ']') break;
                if (c != ',') throw new RuntimeException("comma");
            }
            return l;
        }
        private String str() {
            if (s.charAt(i++) != '"') throw new RuntimeException("quote");
            StringBuilder b = new StringBuilder();
            while (true) {
                char c = s.charAt(i++);
                if (c == '"') break;
                if (c == '\\') {
                    char e = s.charAt(i++);
                    switch (e) {
                        case 'n': b.append('\n'); break; case 't': b.append('\t'); break; case 'r': b.append('\r'); break;
                        case 'b': b.append('\b'); break; case 'f': b.append('\f'); break;
                        case 'u': b.append((char) Integer.parseInt(s.substring(i, i + 4), 16)); i += 4; break;
                        default: b.append(e);
                    }
                } else b.append(c);
            }
            return b.toString();
        }
        private Object num() {
            int st = i;
            while (i < s.length() && "+-0123456789.eE".indexOf(s.charAt(i)) >= 0) i++;
            String t = s.substring(st, i);
            if (t.isEmpty()) throw new RuntimeException("value");
            if (t.indexOf('.') >= 0 || t.indexOf('e') >= 0 || t.indexOf('E') >= 0) return Double.parseDouble(t);
            return Long.parseLong(t);
        }
        static String stringify(Object o) { StringBuilder b = new StringBuilder(); w(b, o); return b.toString(); }
        private static void w(StringBuilder b, Object o) {
            if (o == null) b.append("null");
            else if (o instanceof String) q(b, (String) o);
            else if (o instanceof Boolean) b.append(o);
            else if (o instanceof Double || o instanceof Float) {
                double d = ((Number) o).doubleValue();
                if (d == Math.rint(d) && Math.abs(d) < 1e15) b.append((long) d); else b.append(d);
            } else if (o instanceof Number) b.append(((Number) o).longValue());
            else if (o instanceof Map) {
                b.append('{'); boolean f = true;
                for (Object e : ((Map) o).entrySet()) { if (!f) b.append(','); f = false; q(b, String.valueOf(((Map.Entry) e).getKey())); b.append(':'); w(b, ((Map.Entry) e).getValue()); }
                b.append('}');
            } else if (o instanceof Collection) {
                b.append('['); boolean f = true;
                for (Object e : (Collection) o) { if (!f) b.append(','); f = false; w(b, e); }
                b.append(']');
            } else q(b, String.valueOf(o));
        }
        private static void q(StringBuilder b, String s) {
            b.append('"');
            for (int k = 0; k < s.length(); k++) {
                char c = s.charAt(k);
                if (c == '"') b.append("\\\""); else if (c == '\\') b.append("\\\\");
                else if (c == '\n') b.append("\\n"); else if (c == '\r') b.append("\\r"); else if (c == '\t') b.append("\\t");
                else if (c < 0x20) b.append(String.format("\\u%04x", (int) c)); else b.append(c);
            }
            b.append('"');
        }
    }

    // للتجربة على الكمبيوتر فقط
    public static void main(String[] a) throws Exception {
        final File idx = new File(a[1]);
        new ClinicServer(new File(a[0]), Integer.parseInt(a[2]), () -> readAll(new FileInputStream(idx))).start();
        Thread.currentThread().join();
    }
}
