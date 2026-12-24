package org.bluff;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.text.Normalizer;
import java.time.*;
import java.time.format.DateTimeFormatterBuilder;
import java.util.*;

final class Events {
    static final ObjectMapper JSON = new ObjectMapper()
        .enable(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    static final Map<String,Integer> RISK = Map.of("Low",1,"Moderate",2,"High",3,"Very High",4);
    private static final Set<String> MEASURES = Set.of("COL-E","BCS-E","EED");

    static String hash(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    static String norm(String s) {
        return Normalizer.normalize(s.trim(), Normalizer.Form.NFC).toLowerCase(Locale.ROOT);
    }

    static final String DEFAULT_SOURCE="veridian";

    static String source(JsonNode input, String fallback) {
        String result=null;
        for (String field:List.of("source_id","source")) {
            if (!input.has(field)) continue;
            String value=norm(text(input,field));
            check(value.matches("[a-z0-9][a-z0-9_.-]{0,63}"));
            check(result==null || result.equals(value));
            result=value;
        }
        return result==null ? fallback : result;
    }

    static void check(boolean ok) {
        if (!ok) throw new IllegalArgumentException();
    }

    static boolean usablePhone(String digits) {
        return digits.matches("[2-9][0-9]{2}[2-9][0-9]{6}") &&
            !digits.chars().allMatch(c -> c==digits.charAt(0)) &&
            !digits.equals("9876543210");
    }

    static boolean wrongNumber(String outcome) {
        return outcome!=null && "wrong_number".equals(norm(outcome).replaceAll("[ -]+","_"));
    }

    static String text(JsonNode r, String field) {
        JsonNode x = r.path(field);
        check(x.isTextual() && !x.asText().isBlank() && x.asText().length() <= 150);
        return x.asText();
    }

    private static String instant(String value) {
        Instant time=OffsetDateTime.parse(value).toInstant();
        // Keep historical fingerprints for millisecond-aligned instants, including whole seconds.
        return time.getNano()%1_000_000==0 ? MILLIS.format(time) : time.toString();
    }
    private static final java.time.format.DateTimeFormatter MILLIS =
        new DateTimeFormatterBuilder().appendInstant(3).toFormatter();

    // Insertion order is part of the existing event fingerprint contract.
    static ObjectNode parse(JsonNode r, String snapshot, LocalDate today, boolean claim) {
        String key = text(r,"member_key");
        check(key.matches("SYN-M-[0-9]+"));
        ObjectNode out = JSON.createObjectNode().put("member_key",key);
        if (claim) {
            out.put("code",text(r,"code"));
            for (String f : List.of("service_date","received_date"))
                out.put(f,LocalDate.parse(text(r,f)).toString());
            return out;
        }
        out.put("first_name",text(r,"first_name")).put("last_name",text(r,"last_name"));
        int year = r.path("birth_year").asInt();
        check(r.path("birth_year").isInt() && year >= 1800 && year <= today.getYear());
        String raw=text(r,"phone").trim();
        String digits=raw.replaceAll("\\D","").replaceFirst("^1(?=\\d{10}$)","");
        boolean usable=raw.matches("\\+?[0-9(). -]+") && usablePhone(digits);
        out.put("birth_year",year).put("sex",text(r,"sex")).put("phone",usable?digits:"");
        for (String f : List.of("preferred_language","care_manager","risk_level"))
            out.put(f,text(r,f));
        check(RISK.containsKey(out.get("risk_level").asText()) && r.path("open_gaps").isArray());
        var gaps = new TreeSet<String>();
        for (var g : r.get("open_gaps")) {
            check(MEASURES.contains(g.asText()));
            gaps.add(g.asText());
        }
        out.set("open_gaps",JSON.valueToTree(gaps));
        var prefs = out.putObject("contact_prefs");
        for (String f : List.of("phone","sms","do_not_contact")) {
            var flag = r.path("contact_prefs").path(f);
            check(flag.isBoolean());
            prefs.put(f,flag.asBoolean());
        }
        check(r.has("deceased_date"));
        for (String f : List.of("deceased_date","next_appointment_date"))
            out.put(f,r.hasNonNull(f) ? LocalDate.parse(text(r,f)).toString() : null);
        // Missing or null means no update. Only an explicit cancellation clears a booking.
        if (r.hasNonNull("appointment_status")) {
            switch (norm(text(r,"appointment_status"))) {
                case "cancelled", "canceled" -> out.put("appointment_status","cancelled");
                case "scheduled", "booked", "rescheduled" -> check(r.hasNonNull("next_appointment_date"));
                default -> throw new IllegalArgumentException();
            }
        }
        String event = r.hasNonNull("event_at") ? instant(text(r,"event_at"))
                : LocalDate.parse(snapshot) + "T00:00:00.000Z";
        out.put("event_at",event);
        String contact = null, issue = null;
        if (r.hasNonNull("last_contact_at")) {
            try {
                contact = instant(r.get("last_contact_at").asText());
                if (day(contact).isAfter(today)) {
                    contact = null;
                    issue = "future_contact";
                }
            } catch (DateTimeException ex) { issue = "invalid_contact"; }
        }
        check(!r.hasNonNull("last_contact_outcome") || r.get("last_contact_outcome").isTextual());
        out.put("last_contact_at",contact)
           .put("last_contact_outcome",contact == null ? null : r.path("last_contact_outcome").asText(null))
           .put("issue",issue);
        if(contact==null && wrongNumber(r.path("last_contact_outcome").asText(null)))
            out.put("undated_wrong_number",true);
        if(r.hasNonNull("phone_verified_at")){
            String verified=instant(text(r,"phone_verified_at"));
            check(usable && !day(verified).isAfter(today) &&
                !Instant.parse(verified).isAfter(Instant.parse(event)));
            out.put("phone_verified_at",verified);
        }
        return out;
    }

    static LocalDate day(String instant) {
        return Instant.parse(instant).atOffset(ZoneOffset.UTC).toLocalDate();
    }
}
