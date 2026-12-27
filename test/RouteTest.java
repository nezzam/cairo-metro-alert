import com.ayman.cairometroalert.RouteLogic;
public class RouteTest {
    static void check(String from, String to) {
        RouteLogic.Route r = RouteLogic.findRoute(from, to);
        System.out.println(from + " -> " + to + ": stops=" + r.stops()
            + " transfers=" + r.transfers() + " fare=" + RouteLogic.fareEgp(r.stops()) + " EGP"
            + " time=" + RouteLogic.timeRangeMinutes(r.stops(), r.transfers())[0]
            + "-" + RouteLogic.timeRangeMinutes(r.stops(), r.transfers())[1] + " min");
        for (RouteLogic.Leg leg : r.legs)
            System.out.println("  Line " + leg.line + " direction " + leg.directionAr
                + ": " + leg.stations.get(0) + " .. " + leg.stations.get(leg.stations.size()-1)
                + " (" + leg.stops() + " stops)");
        System.out.println("  path: " + String.join(" > ", r.path));
    }
    public static void main(String[] a) {
        System.out.println("stations=" + RouteLogic.allStations().size());
        check("Ezbet El Nakhl", "Sadat");
        check("Nasser", "Cairo University");
        check("Adly Mansour", "Rod El Farag Corridor");
        check("Rod El Farag Corridor", "Cairo University");
        check("Helwan", "El Mounib");
        check("Ezbet El Nakhl", "New El Marg");
    }
}
