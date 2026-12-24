package org.bluff;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.LocalDate;
import java.time.Instant;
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
        Instant time() { return Instant.parse(get("event_at")); }
        boolean pref(String k) { return data.path("contact_prefs").path(k).asBoolean(); }
        Block block() { return new Block(norm(get("last_name")),data.get("birth_year").asInt(),get("phone")); }
        Identity identity() {
            String name = norm(get("first_name"));
            return new Identity(NAMES.getOrDefault(name,name),get("sex"));
        }
    }

    record Projection(List<ObjectNode> people, int futureEvents, Set<Alias> futureOnly,
                      Map<String,ObjectNode> decisions) {}
    private record Match(Block block, Identity identity) {}

    private record ReviewGroup(Alias alias, Block block, Identity identity) {}

    // A rejected row may restrict a candidate, but never establish an alias or supply fields.
    static String safetyMatch(JsonNode row) {
        try {
            String raw=text(row,"phone").trim();
            String digits=raw.replaceAll("\\D","").replaceFirst("^1(?=\\d{10}$)","");
            if(!raw.matches("\\+?[0-9(). -]+") || !usablePhone(digits) || !row.path("birth_year").isInt()) return null;
            String name=norm(text(row,"first_name"));
            var block=new Block(norm(text(row,"last_name")),row.get("birth_year").asInt(),digits);
            var identity=new Identity(NAMES.getOrDefault(name,name),text(row,"sex"));
            return hash(JSON.valueToTree(new Match(block,identity)).toString());
        } catch(IllegalArgumentException ex) { return null; }
    }

    static Projection project(String tenant, List<Event> history, LocalDate today,List<Event> staged) {
        // Future events may impose safety holds, but cannot establish identity or supply clinical fields.
        var partition=history.stream().collect(Collectors.partitioningBy(e -> day(e.get("event_at")).isAfter(today)));
        var events=partition.get(false);
        var future=partition.get(true);
        var restrictions=new ArrayList<>(future);
        for(var e:staged){
            if(e.pref("do_not_contact") || !e.pref("phone") || e.get("deceased_date")!=null ||
                wrongNumber(e.get("last_contact_outcome")) || e.data().path("undated_wrong_number").asBoolean()){
                e.data().put("staged_safety",true);
                restrictions.add(e);
            }
        }
        var holdsByKey=restrictions.stream().collect(Collectors.groupingBy(Event::key));
        var holdsByMatch=restrictions.stream().collect(Collectors.groupingBy(e -> new Match(e.block(),e.identity())));
        var conflicts = new HashSet<Alias>();
        var byKey = events.stream().collect(Collectors.groupingBy(Event::key));
        var futureOnly=future.stream().map(Event::key).collect(Collectors.toSet());
        futureOnly.removeAll(byKey.keySet());
        var blocks = events.stream().collect(Collectors.groupingBy(Event::block));
        byKey.forEach((key,rows) -> {
            if (rows.stream().map(Event::block).distinct().count()>1 ||
                rows.stream().map(Event::identity).distinct().count()>1) conflicts.add(key);
        });
        blocks.forEach((block,rows) -> {
            if (!usablePhone(block.phone()) || rows.stream().map(Event::identity).distinct().count()>1 ||
                rows.stream().anyMatch(e -> conflicts.contains(e.key())))
                rows.forEach(e -> conflicts.add(e.key()));
        });
        // Preserve distinct source identities when a household match is ambiguous.
        Map<Object,List<Event>> groups = new HashMap<>();
        for (Event e : events) {
            Object group = conflicts.contains(e.key()) ? new ReviewGroup(e.key(),e.block(),e.identity()) : e.block();
            groups.computeIfAbsent(group,k -> new ArrayList<>()).add(e);
        }
        var result = new ArrayList<ObjectNode>();
        var decisions = new HashMap<String,ObjectNode>();
        groups.forEach((key,rows) -> {
            var holds=new HashSet<Event>();
            rows.stream().map(Event::key).distinct().forEach(alias ->
                holds.addAll(holdsByKey.getOrDefault(alias,List.of())));
            if (key instanceof Block block) {
                var match=new Match(block,rows.getFirst().identity());
                holds.addAll(holdsByMatch.getOrDefault(match,List.of()));
            }
            var person=golden(tenant,rows,today,key instanceof ReviewGroup,holds);
            result.add(person);
            decisions.put(person.get("id").asText(),MergeAudit.explain(person,rows,holds,key instanceof ReviewGroup));
        });
        result.sort(Comparator.comparing((ObjectNode p) -> p.get("deprioritised").asBoolean())
            .thenComparingLong(p -> -p.get("score").asLong()).thenComparing(p -> p.get("id").asText()));
        return new Projection(List.copyOf(result),future.size(),Set.copyOf(futureOnly),decisions);
    }

    private static ObjectNode golden(String tenant, List<Event> rows, LocalDate today, boolean review, Set<Event> holds) {
        rows.sort(Comparator.comparing(Event::time).reversed().thenComparing(Event::digest).thenComparing(Event::source));
        var aliases = rows.stream().map(Event::key).distinct()
            .sorted(Comparator.comparing(Alias::source_id).thenComparing(Alias::member_key)).toList();
        var ids = aliases.stream().map(Alias::member_key).distinct().sorted().toList();
        Event winner = rows.getFirst();
        var tied = rows.stream().filter(e -> e.time().equals(winner.time())).toList();
        Event contact = rows.stream().filter(e -> e.get("last_contact_at")!=null)
            .max(Comparator.comparing((Event e) -> Instant.parse(e.get("last_contact_at")))
                .thenComparing(e -> wrongNumber(e.get("last_contact_outcome")))).orElse(null);
        String death = rows.stream().map(e -> e.get("deceased_date")).filter(Objects::nonNull)
            .findFirst().orElseGet(() -> holds.stream().map(e -> e.get("deceased_date"))
                .filter(Objects::nonNull).min(String::compareTo).orElse(null));
        boolean dnc = rows.stream().anyMatch(e -> e.pref("do_not_contact"))
            || holds.stream().anyMatch(e -> e.pref("do_not_contact"));
        var reasons = new ArrayList<String>();
        if (dnc) reasons.add("opt_out");
        if (death!=null) reasons.add("deceased");
        if (review) reasons.add("identity_review");
        if (holds.stream().anyMatch(e -> !e.data().has("staged_safety"))) reasons.add("future_event");
        if (holds.stream().anyMatch(e -> e.data().has("staged_safety"))) reasons.add("pending_safety");
        var managers=new TreeMap<String,String>();
        for (Event e:tied) {
            String name=e.get("care_manager").trim();
            managers.putIfAbsent(norm(name),name);
        }
        boolean managerConflict=managers.size()>1;
        if (managerConflict) reasons.add("care_manager_conflict");
        if (tied.stream().map(e -> e.data().get("open_gaps")).distinct().count()>1) reasons.add("gap_conflict");
        if (!winner.pref("phone") || tied.stream().anyMatch(e -> !e.pref("phone"))) reasons.add("phone_disabled");
        if (rows.stream().anyMatch(e -> !usablePhone(e.get("phone")))) reasons.add("invalid_phone");
        if (unresolvedWrongNumber(rows,holds)) reasons.add("wrong_number");

        LocalDate appointment = nextAppointment(rows,today);
        long days = contact==null ? 365 : ChronoUnit.DAYS.between(day(contact.get("last_contact_at")),today);
        ObjectNode p = winner.data().deepCopy();
        p.remove("issue");
        p.remove("appointment_status");
        p.remove("undated_wrong_number");
        p.remove("phone_verified_at");
        // A newly linked alias must not rename an otherwise unchanged identity.
        var identity=review ? List.of(tenant,"review",winner.key(),winner.block(),winner.identity())
                            : List.of(tenant,"matched",winner.block(),winner.identity());
        String id="SYN-G-"+hash(JSON.valueToTree(identity).toString());
        p.put("id",id).put("source_id",winner.source()).put("deceased_date",death).put("can_contact",reasons.isEmpty());
        p.put("care_manager_conflict",managerConflict);
        if (managerConflict) {
            p.putNull("care_manager");
            p.set("care_manager_candidates",JSON.valueToTree(managers.values()));
        }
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

    private static boolean unresolvedWrongNumber(List<Event> rows,Set<Event> future) {
        // Suspect times cannot establish that a verification happened after the report.
        if(future.stream().anyMatch(e -> wrongNumber(e.get("last_contact_outcome")) ||
            e.data().path("undated_wrong_number").asBoolean()))return true;
        var verified=new HashMap<String,Instant>();
        for(var e:rows){
            if(e.data().path("undated_wrong_number").asBoolean())return true;
            if(e.get("phone_verified_at")!=null)
                verified.merge(e.get("phone"),Instant.parse(e.get("phone_verified_at")),
                    (a,b)->a.isAfter(b)?a:b);
        }
        for(var e:rows){
            if(!wrongNumber(e.get("last_contact_outcome")))continue;
            Instant proof=verified.get(e.get("phone"));
            if(proof==null || e.get("last_contact_at")==null ||
                !proof.isAfter(Instant.parse(e.get("last_contact_at"))))return true;
        }
        return false;
    }

    // Rows are newest first. Each feed reports its own single next appointment.
    // At equal times favour an active booking over a cancellation.
    private static LocalDate nextAppointment(List<Event> rows, LocalDate today) {
        var latest=new HashMap<String,Instant>();
        LocalDate next=null;
        for (Event e:rows) {
            String date=e.get("next_appointment_date");
            boolean cancelled="cancelled".equals(e.get("appointment_status"));
            if (!cancelled && date==null) continue;
            Instant time=latest.computeIfAbsent(e.source(),ignored -> e.time());
            if (!time.equals(e.time()) || cancelled) continue;
            LocalDate candidate=LocalDate.parse(date);
            if (!candidate.isBefore(today) && (next==null || candidate.isBefore(next))) next=candidate;
        }
        return next;
    }
}
