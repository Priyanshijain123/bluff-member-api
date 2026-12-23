package org.bluff;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.sql.*;
import java.time.LocalDate;
import java.util.*;
import static org.bluff.Events.*;

/** Tenant-private decision revisions. Only aggregate counts go to application logs. */
final class MergeAudit {
    private final Connection db;

    MergeAudit(Connection db) throws SQLException {
        this.db=db;
        try (var s=db.createStatement()) {
            s.execute("""
                CREATE TABLE IF NOT EXISTS merge_audit(
                  seq INTEGER PRIMARY KEY, tenant TEXT NOT NULL, golden_id TEXT NOT NULL,
                  recorded_at TEXT NOT NULL, action TEXT NOT NULL, decision TEXT NOT NULL)
                """);
            s.execute("CREATE INDEX IF NOT EXISTS audit_history ON merge_audit(tenant,golden_id,seq DESC)");
        }
    }

    static ObjectNode explain(ObjectNode person,List<Merge.Event> rows,Set<Merge.Event> holds,boolean review) {
        var winner=rows.getFirst();
        var d=JSON.createObjectNode().put("rule_version",1)
            .put("identity_rule",review ? "identity_review" :
                person.get("source_aliases").size()>1 ? "demographic_match" : "single_alias")
            .put("selection_rule","latest_utc_then_digest_then_source")
            .put("winner_digest",winner.digest());
        for (String field:List.of("source_id","member_key","event_at","source_aliases","care_manager",
                "care_manager_conflict","care_manager_candidates","next_appointment_date","deprioritised"))
            if (person.has(field)) d.set(field,person.get(field));
        var candidates=d.putArray("latest_assignments");
        for (var e:rows) {
            if (!e.time().equals(winner.time())) break;
            candidates.addObject().put("source_id",e.source()).put("member_key",e.key().member_key())
                .put("care_manager",e.get("care_manager")).put("digest",e.digest());
        }
        var safety=d.putArray("safety_evidence");
        java.util.stream.Stream.concat(rows.stream(),holds.stream()
            .sorted(Comparator.comparing(Merge.Event::digest).thenComparing(Merge.Event::source)))
            .filter(e -> holds.contains(e) || e.pref("do_not_contact") || e.get("deceased_date")!=null ||
                wrongNumber(e.get("last_contact_outcome")) || e.data().path("undated_wrong_number").asBoolean()
                || e.get("phone_verified_at")!=null)
            .forEach(e -> safety.addObject().put("source_id",e.source()).put("digest",e.digest())
                .put("future",holds.contains(e) && !e.data().has("staged_safety")).put("opt_out",e.pref("do_not_contact"))
                .put("pending",e.data().has("staged_safety"))
                .put("wrong_number",wrongNumber(e.get("last_contact_outcome")) || e.data().path("undated_wrong_number").asBoolean())
                .put("phone_verified_at",e.get("phone_verified_at"))
                .put("death_reported",e.get("deceased_date")!=null));
        return d;
    }

    // Called inside the same transaction as the source events. Preserve retired IDs on regrouping.
    void record(String tenant, Merge.Projection projection, LocalDate today, String now, boolean baseline)
            throws SQLException {
        var previous=new HashMap<String,String>();
        try (var s=db.prepareStatement("""
                SELECT golden_id,decision FROM merge_audit WHERE seq IN
                  (SELECT max(seq) FROM merge_audit WHERE tenant=? GROUP BY golden_id)
                AND action<>'retired'
                """)) {
            s.setString(1,tenant);
            try (var rs=s.executeQuery()) {
                while(rs.next()) previous.put(rs.getString(1),rs.getString(2));
            }
        }
        try (var put=db.prepareStatement("""
                INSERT INTO merge_audit(tenant,golden_id,recorded_at,action,decision) VALUES(?,?,?,?,?)
                """)) {
            put.setString(1,tenant);
            put.setString(3,now);
            for (var p:projection.people()) {
                String id=p.get("id").asText();
                var d=projection.decisions().get(id);
                d.put("as_of",today.toString()).put("can_contact",p.get("can_contact").asBoolean());
                d.set("reasons",p.get("reasons"));
                if(p.has("missing_aliases"))d.set("missing_aliases",p.get("missing_aliases"));
                String value=d.toString(), old=previous.remove(id);
                if (value.equals(old)) continue;
                put.setString(2,id);
                put.setString(4,baseline ? "baseline" : old==null ? "created" : "updated");
                put.setString(5,value);
                put.addBatch();
            }
            for (var id:previous.keySet()) {
                put.setString(2,id);
                put.setString(4,"retired");
                put.setString(5,"{}");
                put.addBatch();
            }
            put.executeBatch();
        }
    }

    ObjectNode history(String tenant,String id,int limit,int offset) throws Exception {
        var result=JSON.createObjectNode();
        var entries=result.putArray("data");
        try (var s=db.prepareStatement("""
            SELECT recorded_at,action,decision FROM merge_audit
            WHERE tenant=? AND golden_id=? ORDER BY seq DESC LIMIT ? OFFSET ?
            """)) {
            s.setString(1,tenant);
            s.setString(2,id);
            s.setInt(3,limit+1);
            s.setInt(4,offset);
            try (var rs=s.executeQuery()) {
                while (rs.next()) {
                    if (entries.size()==limit) return result.put("has_more",true);
                    entries.addObject().put("recorded_at",rs.getString(1)).put("action",rs.getString(2))
                        .set("decision",JSON.readTree(rs.getString(3)));
                }
            }
        }
        return result.put("has_more",false);
    }
}
