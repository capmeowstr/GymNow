package dev.gymnow.ark;

import java.net.URI;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.regex.Pattern;

public final class AppPolicy {
    private static final ZoneId SINGAPORE = ZoneId.of("Asia/Singapore");
    private static final ZoneOffset SGT_OFFSET = ZoneOffset.ofHours(8);
    private static final DateTimeFormatter SLOT_TIME = DateTimeFormatter.ofPattern("h:mm a", Locale.US);
    private static final DateTimeFormatter SLOT_DATE_TIME = DateTimeFormatter.ofPattern("d MMM, h:mm a", Locale.US);

    private static final Pattern OUTLET_PATTERN = Pattern.compile("[A-Z0-9]{6,16}");
    private static final Pattern BOOKING_ID_PATTERN = Pattern.compile("[A-Za-z0-9_-]{1,160}");
    private static final Pattern NAIVE_SGT_PATTERN =
        Pattern.compile("\\d{4}-\\d\\d-\\d\\d[ T]\\d\\d:\\d\\d(?::\\d\\d(?:\\.\\d+)?)?");

    private AppPolicy() {}

    public static boolean officialPage(String value) {
        try {
            URI uri = new URI(value);
            return "https".equals(uri.getScheme()) && "arkkies.com".equals(uri.getHost())
                && uri.getUserInfo() == null && (uri.getPort() == -1 || uri.getPort() == 443);
        } catch (Exception ignored) { return false; }
    }

    public static boolean officialApiUrl(String value) {
        try {
            URI uri = new URI(value);
            return "https".equals(uri.getScheme()) && "api.arkkies.com".equals(uri.getHost())
                && uri.getUserInfo() == null && (uri.getPort() == -1 || uri.getPort() == 443);
        } catch (Exception ignored) { return false; }
    }

    public static boolean officialNavigation(String value) {
        return officialPage(value) || officialApiUrl(value);
    }

    public static boolean validOutlet(String value) {
        return value != null && OUTLET_PATTERN.matcher(value).matches();
    }

    public static String bookingStartUrl(String outlet) {
        return validOutlet(outlet) ? "https://arkkies.com/portal/outlet?outlet-id=" + outlet : null;
    }

    public static boolean validBookingId(String value) {
        return value != null && BOOKING_ID_PATTERN.matcher(value).matches();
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

    public static String remainingLabel(long endsAt, long now) {
        long diffMs = endsAt - now;
        if (diffMs <= 0) return "";
        long mins = (diffMs + 59_999L) / 60_000L;
        if (mins < 60) return mins + " min left";
        long hours = mins / 60;
        long rem = mins % 60;
        return rem == 0 ? (hours + " hr left") : (hours + "h " + rem + "m left");
    }

    public static String formatElapsedMs(long elapsedMs) {
        if (elapsedMs < 0) return "";
        if (elapsedMs < 1000) return elapsedMs + " ms";
        return String.format(Locale.US, "%.2fs", elapsedMs / 1000.0);
    }

    /** Parses Ark timestamps (ISO-8601 with zone/Z, or naive SGT 'YYYY-MM-DD[ T]HH:MM[:SS]'). Returns -1 if invalid. */
    public static long parseArkTimestamp(String value) {
        if (value == null) return -1L;
        String text = value.trim();
        if (text.isEmpty()) return -1L;
        if (NAIVE_SGT_PATTERN.matcher(text).matches()) {
            try {
                LocalDateTime ldt = LocalDateTime.parse(text.replace(' ', 'T'));
                return ldt.toInstant(SGT_OFFSET).toEpochMilli();
            } catch (Exception ignored) {
                return -1L;
            }
        }
        try {
            return OffsetDateTime.parse(text).toInstant().toEpochMilli();
        } catch (Exception ignored) {
            try {
                return Instant.parse(text).toEpochMilli();
            } catch (Exception ignored2) {
                return -1L;
            }
        }
    }

    public static boolean slotContains(String start, String end, long nowMs) {
        long a = parseArkTimestamp(start);
        long b = parseArkTimestamp(end);
        return a > 0 && b > 0 && a <= nowMs && nowMs < b;
    }

    public static String formatArkErrorCode(String code) {
        if (code == null || code.isEmpty()) return "";
        switch (code) {
            case "EC_EXCEEDED_CUSTOMER_BOOKING_QUOTA":
                return "You have reached your booking quota for today.";
            case "EC_EXCEEDED_BOOKING_SLOT_LIMIT":
                return "This time slot is full right now.";
            case "EC_INVALID_CORRESPONDING_ITEM_ID":
                return "Your selected gym pass is no longer valid for this slot.";
            case "EC_FAILED_TO_DEDUCT_USAGE_QUANTITY":
                return "Ark could not deduct a credit from your pass. Check your passes on arkkies.com.";
            case "EC_SUBSCRIPTION_IS_ALREADY_FROZEN":
                return "Your subscription is currently frozen on Ark.";
            case "EC_INSUFFICIENT_CREDITS_FOR_BOOKING":
                return "Not enough credits left on your pass to book.";
            case "EC_BOOKING_EXPIRED":
                return "This booking has expired.";
            case "EC_BOOKING_EXISTS_ON_BOOKING_SLOT":
                return "You already have a booking for this time slot.";
            case "EC_CREATE_DRAFT_INVOICE_DURING_MONTHLY_SYNCHRONISATION":
                return "Ark is running monthly maintenance (12am–9:30am on the 1st).";
            case "EC_DATE_OF_BIRTH_NOT_PROVIDED":
                return "Ark needs your date of birth in your profile. Open Ark Website to complete it.";
            case "EC_MINIMUM_AGE_NOT_MET":
                return "Ark requires parental consent for accounts under 18.";
            default:
                return "";
        }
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
