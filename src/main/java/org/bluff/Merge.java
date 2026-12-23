package org.bluff;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.stream.Collectors;
import static org.bluff.Events.*;

final class Merge {
    private static final Map<String,String> NAMES = Map.of("stan","stanley","pat","patricia","walt","walter");
    record Block(String surname, int year, String phone) {}
    record Identity(String first, String sex) {}
    record Alias(String source_id, String member_key) {}
    record Event(String source, String digest, ObjectNode data) {
        String get(String k) { return data.path(k).asText(null); }
        Alias key() { return new Alias(source,get("member_key")); }
        String time() { return get("event_at"); }
        boolean pref(String k) { return data.path("contact_prefs").path(k).asBoolean(); }
        Block block() { return new Block(norm(get("last_name")),data.get("birth_year").asInt(),get("phone")); }
        Identity identity() {
            String name = norm(get("first_name"));
            return new Identity(NAMES.getOrDefault(name,name),get("sex"));
        }
    }

    static List<ObjectNode> project(String tenant, List<Event> events, LocalDate today) {
        var conflicts = new HashSet<Alias>();
        var byKey = events.stream().collect(Collectors.groupingBy(Event::key));
        var blocks = events.stream().collect(Collectors.groupingBy(Event::block));
        byKey.forEach((key,rows) -> {
            if (rows.stream().map(Event::block).distinct().count()>1 ||
                rows.stream().map(Event::identity).distinct().count()>1) conflicts.add(key);
        });
        blocks.forEach((block,rows) -> {
            if (block.phone().length()!=10 || rows.stream().map(Event::identity).distinct().count()>1 ||
                rows.stream().anyMatch(e -> conflicts.contains(e.key())))
                rows.forEach(e -> conflicts.add(e.key()));
        });
        // Preserve distinct source identities when a household match is ambiguous.
        Map<Object,List<Event>> groups = new HashMap<>();
        for (Event e : events) {
            Object group = conflicts.contains(e.key()) ? e.key() : e.block();
            groups.computeIfAbsent(group,k -> new ArrayList<>()).add(e);
        }
        var result = new ArrayList<ObjectNode>();
        groups.forEach((key,rows) -> result.add(golden(tenant,rows,today,key instanceof Alias)));
        result.sort(Comparator.comparing((ObjectNode p) -> p.get("deprioritised").asBoolean())
            .thenComparingLong(p -> -p.get("score").asLong()).thenComparing(p -> p.get("id").asText()));
        return List.copyOf(result);
    }

    private static ObjectNode golden(String tenant, List<Event> rows, LocalDate today, boolean review) {
        rows.sort(Comparator.comparing(Event::time).reversed().thenComparing(Event::digest).thenComparing(Event::source));
        var aliases = rows.stream().map(Event::key).distinct()
            .sorted(Comparator.comparing(Alias::source_id).thenComparing(Alias::member_key)).toList();
        var ids = aliases.stream().map(Alias::member_key).distinct().sorted().toList();
        var valid = rows.stream().filter(e -> !day(e.time()).isAfter(today)).toList();
        Event winner = valid.isEmpty() ? rows.getFirst() : valid.getFirst();
        var tied = valid.stream().filter(e -> e.time().equals(winner.time())).toList();
        Event contact = valid.stream().filter(e -> e.get("last_contact_at")!=null)
            .max(Comparator.comparing(e -> e.get("last_contact_at"))).orElse(null);
        String death = rows.stream().map(e -> e.get("deceased_date")).filter(Objects::nonNull)
            .findFirst().orElse(null);
        boolean dnc = rows.stream().anyMatch(e -> e.pref("do_not_contact"));
        var reasons = new ArrayList<String>();
        if (dnc) reasons.add("opt_out");
        if (death!=null) reasons.add("deceased");
        if (review) reasons.add("identity_review");
        if (valid.size()!=rows.size()) reasons.add("future_event");
        if (tied.stream().map(e -> e.data().get("open_gaps")).distinct().count()>1) reasons.add("gap_conflict");
        if (!winner.pref("phone") || tied.stream().anyMatch(e -> !e.pref("phone"))) reasons.add("phone_disabled");
        if (contact!=null && "wrong_number".equals(contact.get("last_contact_outcome"))) reasons.add("wrong_number");

        LocalDate appointment = tied.stream().map(e -> e.get("next_appointment_date"))
            .filter(Objects::nonNull).map(LocalDate::parse).filter(d -> !d.isBefore(today))
            .min(LocalDate::compareTo).orElse(null);
        long days = contact==null ? 365 : ChronoUnit.DAYS.between(day(contact.get("last_contact_at")),today);
        ObjectNode p = winner.data().deepCopy();
        p.remove("issue");
        // A newly linked alias must not rename an otherwise unchanged identity.
        var identity=review ? List.of(tenant,"review",winner.key())
                            : List.of(tenant,"matched",winner.block(),winner.identity());
        String id="SYN-G-"+hash(JSON.valueToTree(identity).toString());
        p.put("id",id).put("source_id",winner.source()).put("deceased_date",death).put("can_contact",reasons.isEmpty());
        ((ObjectNode)p.get("contact_prefs")).put("do_not_contact",dnc);
        p.set("aliases",JSON.valueToTree(ids));
        p.set("source_aliases",JSON.valueToTree(aliases));
        p.set("reasons",JSON.valueToTree(reasons));
        p.set("warnings",JSON.valueToTree(rows.stream().map(e -> e.get("issue"))
            .filter(Objects::nonNull).distinct().sorted().toList()));
        for (String field : List.of("last_contact_at","last_contact_outcome"))
            p.put(field,contact==null ? null : contact.get(field));
        p.put("next_appointment_date",appointment==null ? null : appointment.toString());
        p.put("deprioritised",appointment!=null && !appointment.isAfter(today.plusDays(14)));
        p.put("staleness_days",days).put("score",days*RISK.get(winner.get("risk_level"))*p.get("open_gaps").size());
        return p;
    }
}
