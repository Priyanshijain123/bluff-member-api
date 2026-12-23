package org.bluff;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.sql.*;
import java.time.*;
import java.util.*;
import static org.bluff.Events.*;

final class Store implements AutoCloseable {
    private final Connection db;
    private final LocalDate today;
    private final Map<String,View> cache = new HashMap<>();
    record View(List<ObjectNode> people, Map<String,ObjectNode> aliases, int events) {}
    record IngestResult(int inserted, int duplicates, int rejected, List<Integer> indexes,
                        List<Integer> safety_review, List<Integer> unlinked_safety) {}

    // Keep the original payload in the source export, never in logs or error responses.
    private record Rejection(String digest, boolean safety, String holdKey) {
        static Rejection from(JsonNode row, boolean claims) {
            var prefs=row.path("contact_prefs");
            var dnc=prefs.path("do_not_contact");
            var phone=prefs.path("phone");
            boolean safety=!claims && (row.hasNonNull("deceased_date")
                || (prefs.has("do_not_contact") && (!dnc.isBoolean() || dnc.asBoolean()))
                || (prefs.has("phone") && (!phone.isBoolean() || !phone.asBoolean())));
            String key=row.path("member_key").asText();
            return new Rejection(hash(row.toString()),safety,
                safety && key.matches("SYN-M-[0-9]+") ? key : null);
        }
    }

    Store(String path, LocalDate today) throws SQLException {
        this.today=today;
        db=DriverManager.getConnection("jdbc:sqlite:"+path);
        try (Statement s=db.createStatement()) {
            s.execute("PRAGMA journal_mode=WAL");
            s.execute("PRAGMA busy_timeout=3000");
            s.execute("CREATE TABLE IF NOT EXISTS events(tenant TEXT,kind TEXT,digest TEXT,payload TEXT NOT NULL,PRIMARY KEY(tenant,kind,digest)) WITHOUT ROWID");
            s.execute("CREATE TABLE IF NOT EXISTS imports(tenant TEXT PRIMARY KEY,last_ingest TEXT NOT NULL)");
            s.execute("""
                CREATE TABLE IF NOT EXISTS quarantine(
                  tenant TEXT, kind TEXT, digest TEXT, safety INTEGER NOT NULL,
                  hold_key TEXT, first_seen TEXT NOT NULL,
                  PRIMARY KEY(tenant,kind,digest)
                ) WITHOUT ROWID
                """);
        }
    }

    synchronized boolean ready() throws SQLException {
        try (var s=db.createStatement()) { return s.execute("SELECT 1 FROM events LIMIT 1"); }
    }

    synchronized IngestResult ingest(String tenant, JsonNode page, boolean claims) throws SQLException {
        var data=page.path("data");
        check(data.isArray() && data.size()<=1000);
        var invalid=new ArrayList<Integer>();
        var rejected=new ArrayList<Rejection>();
        var safety=new ArrayList<Integer>();
        var unlinked=new ArrayList<Integer>();
        var values=new ArrayList<String>();
        for (int i=0;i<data.size();i++) {
            try {
                values.add(parse(data.get(i),page.path("snapshot_date").asText(),today,claims).toString());
            } catch (IllegalArgumentException | DateTimeException e) {
                var bad=Rejection.from(data.get(i),claims);
                invalid.add(i);
                rejected.add(bad);
                if (bad.safety()) {
                    safety.add(i);
                    if (bad.holdKey()==null) unlinked.add(i);
                }
            }
        }
        String kind=claims?"claim":"member";
        String now=Instant.now().toString();
        db.setAutoCommit(false);
        int inserted=0;
        try (var put=db.prepareStatement("INSERT INTO events VALUES(?,?,?,?) ON CONFLICT DO NOTHING");
             var quarantine=db.prepareStatement("INSERT INTO quarantine VALUES(?,?,?,?,?,?) ON CONFLICT DO NOTHING");
             var stamp=db.prepareStatement("INSERT OR REPLACE INTO imports VALUES(?,?)")) {
            put.setString(1,tenant);
            put.setString(2,kind);
            for (var value:values) {
                put.setString(3,hash(value));
                put.setString(4,value);
                inserted+=put.executeUpdate();
            }
            for (var bad:rejected) {
                quarantine.setString(1,tenant);
                quarantine.setString(2,kind);
                quarantine.setString(3,bad.digest());
                quarantine.setBoolean(4,bad.safety());
                quarantine.setString(5,bad.holdKey());
                quarantine.setString(6,now);
                quarantine.executeUpdate();
            }
            if (!values.isEmpty()) {
                stamp.setString(1,tenant);
                stamp.setString(2,now);
                stamp.executeUpdate();
            }
            db.commit();
            if (inserted>0 || !safety.isEmpty()) cache.remove(tenant);
        } catch (SQLException | RuntimeException e) {
            db.rollback();
            throw e;
        } finally { db.setAutoCommit(true); }
        if (!invalid.isEmpty()) {
            System.out.printf("{\"event\":\"ingest_rejections\",\"rejected\":%d,\"safety_review\":%d,\"unlinked_safety\":%d}%n",
                invalid.size(),safety.size(),unlinked.size());
        }
        return new IngestResult(inserted,values.size()-inserted,invalid.size(),invalid,safety,unlinked);
    }

    synchronized View view(String tenant) throws Exception {
        if (cache.containsKey(tenant)) return cache.get(tenant);
        var events=new ArrayList<Merge.Event>();
        try (var s=db.prepareStatement("SELECT digest,payload FROM events WHERE tenant=? AND kind='member'")) {
            s.setString(1,tenant);
            try (var rs=s.executeQuery()) {
                while (rs.next()) events.add(new Merge.Event(rs.getString(1),(ObjectNode)JSON.readTree(rs.getString(2))));
            }
        }
        var people=Merge.project(events,today);
        var aliases=new HashMap<String,ObjectNode>();
        for (var p:people) for (var id:p.get("aliases")) aliases.put(id.asText(),p);
        // Check all source aliases, including keys that first appeared in a rejected row.
        try (var s=db.prepareStatement("SELECT DISTINCT hold_key FROM quarantine WHERE tenant=? AND hold_key IS NOT NULL")) {
            s.setString(1,tenant);
            try (var rs=s.executeQuery()) {
                while (rs.next()) {
                    var person=aliases.get(rs.getString(1));
                    if (person!=null && !person.has("safety_review")) {
                        person.put("safety_review",true).put("can_contact",false);
                        person.withArray("reasons").add("safety_review");
                    }
                }
            }
        }
        var view=new View(people,Map.copyOf(aliases),events.size());
        cache.put(tenant,view);
        return view;
    }

    synchronized ObjectNode status(String tenant) throws Exception {
        var v=view(tenant);
        var out=JSON.createObjectNode().put("as_of",today.toString()).put("member_events",v.events())
            .put("source_keys",v.aliases().size()).put("golden",v.people().size())
            .put("suppressed",v.people().stream().filter(p -> !p.get("can_contact").asBoolean()).count())
            .put("actionable",v.people().stream().filter(Store::eligible).count());
        try (var s=db.prepareStatement("SELECT count(*),sum(safety),sum(safety AND hold_key IS NULL) FROM quarantine WHERE tenant=?")) {
            s.setString(1,tenant);
            try (var rs=s.executeQuery()) {
                rs.next();
                out.put("quarantined",rs.getInt(1)).put("safety_review",rs.getInt(2)).put("unlinked_safety",rs.getInt(3));
            }
        }
        try (var s=db.prepareStatement("SELECT count(*),(SELECT last_ingest FROM imports WHERE tenant=?) FROM events WHERE tenant=? AND kind='claim'")) {
            s.setString(1,tenant);
            s.setString(2,tenant);
            try (var rs=s.executeQuery()) {
                rs.next();
                return out.put("claims",rs.getInt(1)).put("last_ingest",rs.getString(2));
            }
        }
    }

    static boolean eligible(ObjectNode p) {
        return p.get("can_contact").asBoolean() && !p.get("open_gaps").isEmpty();
    }
    public synchronized void close() throws SQLException { db.close(); }
}
