package dev.gymnow.ark;

import java.net.URI;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

public final class AppPolicy {
    private static final ZoneId SINGAPORE = ZoneId.of("Asia/Singapore");
    private static final DateTimeFormatter SLOT_TIME = DateTimeFormatter.ofPattern("h:mm a", Locale.US);
    private static final DateTimeFormatter SLOT_DATE_TIME = DateTimeFormatter.ofPattern("d MMM, h:mm a", Locale.US);

    private AppPolicy() {}
    public static boolean officialPage(String value) {
        try {
            URI uri = new URI(value);
            return "https".equals(uri.getScheme()) && "arkkies.com".equals(uri.getHost())
                && uri.getUserInfo() == null && (uri.getPort() == -1 || uri.getPort() == 443);
        } catch (Exception ignored) { return false; }
    }
    public static boolean officialNavigation(String value) {
        if (officialPage(value)) return true;
        try {
            URI uri = new URI(value);
            return "https".equals(uri.getScheme()) && "api.arkkies.com".equals(uri.getHost())
                && uri.getUserInfo() == null && (uri.getPort() == -1 || uri.getPort() == 443);
        } catch (Exception ignored) { return false; }
    }
    public static boolean validOutlet(String value) {
        return value != null && value.matches("[A-Z0-9]{6,16}");
    }
    public static String bookingStartUrl(String outlet) {
        return validOutlet(outlet) ? "https://arkkies.com/portal/outlet?outlet-id=" + outlet : null;
    }
    public static boolean validBookingId(String value) {
        return value != null && value.matches("[A-Za-z0-9_-]{1,160}");
    }
    public static String entryUrl(String bookingId) {
        if (!validBookingId(bookingId)) throw new IllegalArgumentException("Invalid booking reference");
        return "https://arkkies.com/entry?booking-id=" + bookingId;
    }
    public static String bookingEndLabel(long endsAt, long now) {
        if (endsAt <= now) return "";
        ZonedDateTime end = Instant.ofEpochMilli(endsAt).atZone(SINGAPORE);
        ZonedDateTime current = Instant.ofEpochMilli(now).atZone(SINGAPORE);
        DateTimeFormatter format = end.toLocalDate().equals(current.toLocalDate()) ? SLOT_TIME : SLOT_DATE_TIME;
        return "Booked until " + format.format(end) + " SGT";
    }
    public static boolean verifiedEntry(String value, String expected) {
        if (!officialPage(value) || !officialPage(expected)) return false;
        try {
            URI page = new URI(value), target = new URI(expected);
            return "/entry".equals(page.getPath()) && "/entry".equals(target.getPath())
                && target.getRawQuery() != null && target.getRawQuery().startsWith("booking-id=")
                && validBookingId(target.getRawQuery().substring("booking-id=".length()))
                && target.getRawQuery().equals(page.getRawQuery());
        } catch (Exception ignored) { return false; }
    }
}
