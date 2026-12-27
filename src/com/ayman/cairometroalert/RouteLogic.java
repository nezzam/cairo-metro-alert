package com.ayman.cairometroalert;

import java.util.*;

/** Pure route logic (no Android deps) so it can be unit-tested on the JVM.
 *  All data is embedded in Stations.java: fully offline. */
public final class RouteLogic {
    public static final class Station {
        public final String en, ar; public final double lat, lon;
        Station(String en, String ar, double lat, double lon) {
            this.en = en; this.ar = ar; this.lat = lat; this.lon = lon;
        }
        public boolean hasCoords() { return !Double.isNaN(lat); }
    }

    public static final class Leg {
        public final int line;               // 1, 2 or 3
        public final String directionAr;     // terminal station (Arabic)
        public final List<String> stations;  // English keys, incl. both ends
        Leg(int line, String dir, List<String> st) { this.line = line; directionAr = dir; stations = st; }
        public int stops() { return stations.size() - 1; }
    }

    public static final class Route {
        public final List<String> path;      // English keys, start..destination
        public final List<Leg> legs;
        Route(List<String> p, List<Leg> l) { path = p; legs = l; }
        public int stops() { return path.size() - 1; }
        public int transfers() { return legs.size() - 1; }
        /** Transfer station English keys (end of every leg except the last). */
        public List<String> transferStations() {
            List<String> out = new ArrayList<>();
            for (int i = 0; i < legs.size() - 1; i++)
                out.add(legs.get(i).stations.get(legs.get(i).stations.size() - 1));
            return out;
        }
    }

    private static final Map<String, Station> BY_EN = new LinkedHashMap<>();
    private static final Map<String, List<String[]>> ADJ = new HashMap<>(); // en -> [neighbor, service]
    static {
        for (Object[] row : Stations.DATA) {
            Station s = new Station((String) row[0], (String) row[1],
                    ((Number) row[2]).doubleValue(), ((Number) row[3]).doubleValue());
            BY_EN.put(s.en, s);
        }
        addEdges(Stations.LINE1, "1");
        addEdges(Stations.LINE2, "2");
        addEdges(Stations.LINE3_TRUNK, "3");
        // Branches include Kit Kat as first element for edge building.
        addEdges(concat("Kit Kat", Stations.LINE3_ROD), "3R");
        addEdges(concat("Kit Kat", Stations.LINE3_UNI), "3U");
    }
    private static String[] concat(String first, String[] rest) {
        String[] out = new String[rest.length + 1]; out[0] = first;
        System.arraycopy(rest, 0, out, 1, rest.length); return out;
    }
    private static void addEdges(String[] seq, String service) {
        for (int i = 0; i + 1 < seq.length; i++) {
            ADJ.computeIfAbsent(seq[i], k -> new ArrayList<>()).add(new String[]{seq[i + 1], service});
            ADJ.computeIfAbsent(seq[i + 1], k -> new ArrayList<>()).add(new String[]{seq[i], service});
        }
    }

    public static Collection<Station> allStations() { return BY_EN.values(); }
    public static Station station(String en) { return BY_EN.get(en); }
    public static String ar(String en) { Station s = BY_EN.get(en); return s == null ? en : s.ar; }

    public static List<Integer> linesOf(String en) {
        List<Integer> out = new ArrayList<>();
        if (contains(Stations.LINE1, en)) out.add(1);
        if (contains(Stations.LINE2, en)) out.add(2);
        if (contains(Stations.LINE3_TRUNK, en) || contains(Stations.LINE3_ROD, en)
                || contains(Stations.LINE3_UNI, en)) out.add(3);
        return out;
    }
    private static boolean contains(String[] a, String v) {
        for (String s : a) if (s.equals(v)) return true; return false;
    }

    /** BFS shortest path (fewest stops). Returns null if unknown/same handled by caller. */
    public static Route findRoute(String startEn, String destEn) {
        if (!BY_EN.containsKey(startEn) || !BY_EN.containsKey(destEn)) return null;
        Map<String, String> prev = new HashMap<>();
        Map<String, String> prevService = new HashMap<>();
        ArrayDeque<String> q = new ArrayDeque<>();
        q.add(startEn); prev.put(startEn, null);
        while (!q.isEmpty()) {
            String cur = q.poll();
            if (cur.equals(destEn)) break;
            for (String[] e : ADJ.getOrDefault(cur, Collections.emptyList())) {
                if (!prev.containsKey(e[0])) {
                    prev.put(e[0], cur); prevService.put(e[0], e[1]); q.add(e[0]);
                }
            }
        }
        if (!prev.containsKey(destEn)) return null;
        List<String> path = new ArrayList<>();
        List<String> services = new ArrayList<>(); // service of edge into path[i], services[0]=null
        for (String cur = destEn; cur != null; cur = prev.get(cur)) {
            path.add(cur); services.add(prevService.get(cur));
        }
        Collections.reverse(path); Collections.reverse(services);
        return new Route(path, buildLegs(path, services));
    }

    private static boolean isBranch(String svc) { return "3R".equals(svc) || "3U".equals(svc); }
    private static int lineOf(String svc) { return svc.charAt(0) - '0'; }

    private static List<Leg> buildLegs(List<String> path, List<String> services) {
        List<Leg> legs = new ArrayList<>();
        if (path.size() < 2) return legs;
        int legStart = 0;
        String legService = services.get(1);
        for (int i = 2; i < path.size(); i++) {
            String svc = services.get(i);
            boolean change;
            if (lineOf(svc) != lineOf(legService)) change = true;
            else if (isBranch(svc) && isBranch(legService) && !svc.equals(legService)) change = true;
            else change = false; // trunk<->branch on line 3: same train may continue
            if (change) {
                legs.add(makeLeg(path, legStart, i - 1, legService, svc));
                legStart = i - 1; legService = svc;
            } else if (isBranch(svc)) {
                legService = svc;
            }
        }
        legs.add(makeLeg(path, legStart, path.size() - 1, legService, null));
        return legs;
    }

    private static Leg makeLeg(List<String> path, int from, int to, String service, String nextService) {
        List<String> st = new ArrayList<>(path.subList(from, to + 1));
        String dir = directionTerminal(st, service, nextService);
        return new Leg(lineOf(service), dir, st);
    }

    /** Terminal station Arabic name for the direction of travel on this leg. */
    private static String directionTerminal(List<String> legStations, String service, String nextService) {
        String[][] seqs;
        switch (service) {
            case "1": seqs = new String[][]{Stations.LINE1}; break;
            case "2": seqs = new String[][]{Stations.LINE2}; break;
            case "3R": seqs = new String[][]{concatSeq(Stations.LINE3_TRUNK, Stations.LINE3_ROD)}; break;
            case "3U": seqs = new String[][]{concatSeq(Stations.LINE3_TRUNK, Stations.LINE3_UNI)}; break;
            default: // trunk: direction depends on which branch follows, if any
                if ("3R".equals(nextService))
                    seqs = new String[][]{concatSeq(Stations.LINE3_TRUNK, Stations.LINE3_ROD)};
                else if ("3U".equals(nextService))
                    seqs = new String[][]{concatSeq(Stations.LINE3_TRUNK, Stations.LINE3_UNI)};
                else seqs = new String[][]{Stations.LINE3_TRUNK};
        }
        String[] seq = seqs[0];
        int a = indexOf(seq, legStations.get(0));
        int b = indexOf(seq, legStations.get(legStations.size() - 1));
        if (a < 0 || b < 0) return ar(legStations.get(legStations.size() - 1));
        return ar(b >= a ? seq[seq.length - 1] : seq[0]);
    }
    private static String[] concatSeq(String[] a, String[] b) {
        String[] out = new String[a.length + b.length];
        System.arraycopy(a, 0, out, 0, a.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }
    private static int indexOf(String[] a, String v) {
        for (int i = 0; i < a.length; i++) if (a[i].equals(v)) return i; return -1;
    }

    /** Fare in EGP by stops ridden (bands in force since 27 Mar 2026, checked Dec 2026). */
    public static int fareEgp(int stops) {
        if (stops <= 0) return 0;
        if (stops <= 9) return 10;
        if (stops <= 16) return 12;
        if (stops <= 23) return 15;
        return 20;
    }

    /** Estimated minutes range: 2.0-2.5 min per stop + ~5 min per transfer. */
    public static int[] timeRangeMinutes(int stops, int transfers) {
        int lo = (int) Math.round(stops * 2.0 + transfers * 5);
        int hi = (int) Math.round(stops * 2.5 + transfers * 5);
        if (hi <= lo) hi = lo + 5;
        return new int[]{lo, hi};
    }
}
