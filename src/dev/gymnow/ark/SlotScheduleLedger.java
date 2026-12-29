package dev.gymnow.ark;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import dev.gymnow.ark.ArkApiClient.SlotInfo;

public final class SlotScheduleLedger {
    private static final long DAY = 86_400_000L;
    private final long cachedAtMs;
    private final List<Entry> slots = new ArrayList<>();

    private static final class Entry {
        final SlotInfo slot;
        final long startMs, endMs;

        Entry(SlotInfo slot, long startMs, long endMs) {
            this.slot = slot;
            this.startMs = startMs;
            this.endMs = endMs;
        }
    }

    private SlotScheduleLedger(long cachedAtMs) {
        this.cachedAtMs = cachedAtMs;
    }

    public static String key(String account, String outlet) {
        return account + "|" + outlet;
    }

    static boolean eligible(SlotInfo slot, String outlet) {
        return slot != null && outlet.equals(slot.outletId) && "gym-time".equals(slot.type)
            && slot.slotId != null && !slot.slotId.trim().isEmpty()
            && slot.requires != null && "gym-access".equals(slot.requires.trim());
    }

    public static String encode(String outlet, List<SlotInfo> slots, long nowMs) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("cachedAtMs", nowMs);
        List<Object> rows = new ArrayList<>();
        for (SlotInfo slot : slots) {
            if (!eligible(slot, outlet)) continue;
            long start = AppPolicy.parseArkTimestamp(slot.start);
            long end = AppPolicy.parseArkTimestamp(slot.end);
            if (start <= 0 || end <= start || end <= nowMs || start >= nowMs + 7 * DAY) continue;
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("slotId", slot.slotId);
            row.put("outletId", outlet);
            row.put("type", slot.type);
            row.put("requires", slot.requires);
            row.put("start", slot.start);
            row.put("end", slot.end);
            row.put("startMs", start);
            row.put("endMs", end);
            rows.add(row);
        }
        root.put("slots", rows);
        return MiniJson.stringify(root);
    }

    public static SlotScheduleLedger decode(String outlet, String raw) {
        if (raw == null) return new SlotScheduleLedger(0);
        try {
            Map<String, Object> root = MiniJson.parseObject(raw);
            SlotScheduleLedger ledger = new SlotScheduleLedger(((Number) root.get("cachedAtMs")).longValue());
            for (Object item : MiniJson.asArray(root.get("slots"))) {
                Map<String, Object> row = MiniJson.asObject(item);
                SlotInfo slot = new SlotInfo((String) row.get("slotId"), (String) row.get("outletId"),
                    (String) row.get("type"), (String) row.get("requires"),
                    (String) row.get("start"), (String) row.get("end"));
                if (eligible(slot, outlet)) {
                    ledger.slots.add(new Entry(slot, ((Number) row.get("startMs")).longValue(),
                        ((Number) row.get("endMs")).longValue()));
                }
            }
            return ledger;
        } catch (RuntimeException invalid) {
            return new SlotScheduleLedger(0);
        }
    }

    public SlotInfo current(long nowMs) {
        if (cachedAtMs <= 0 || nowMs < cachedAtMs || nowMs - cachedAtMs >= 7 * DAY) return null;
        SlotInfo match = null;
        for (Entry entry : slots) {
            if (nowMs < entry.startMs || nowMs >= entry.endMs) continue;
            if (match != null) return null;
            match = entry.slot;
        }
        return match;
    }

    public boolean needsRefresh(long nowMs) {
        if (cachedAtMs <= 0 || nowMs < cachedAtMs || nowMs - cachedAtMs > DAY) return true;
        for (Entry entry : slots) {
            if (entry.endMs >= nowMs + DAY) return false;
        }
        return true;
    }
}
