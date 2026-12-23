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
    static class InvalidRows extends RuntimeException {
        final List<Integer> indexes;
        InvalidRows(List<Integer> indexes) { this.indexes=indexes; }
    }

    Store(String path, LocalDate today) throws SQLException {
        this.today=today;
        db=DriverManager.getConnection("jdbc:sqlite:"+path);
        try (Statement s=db.createStatement()) {
            s.execute("PRAGMA journal_mode=WAL");
            s.execute("PRAGMA busy_timeout=3000");
            s.execute("CREATE TABLE IF NOT EXISTS events(tenant TEXT,kind TEXT,digest TEXT,payload TEXT NOT NULL,PRIMARY KEY(tenant,kind,digest)) WITHOUT ROWID");
            s.execute("CREATE TABLE IF NOT EXISTS imports(tenant TEXT PRIMARY KEY,last_ingest TEXT NOT NULL)");
        }
    }

    synchronized boolean ready() throws SQLException {
        try (var s=db.createStatement()) { return s.execute("SELECT 1 FROM events LIMIT 1"); }
    }

    synchronized Map<String,Integer> ingest(String tenant, JsonNode page, boolean claims) throws SQLException {
        var data=page.path("data");
        check(data.isArray() && data.size()<=1000);
        var invalid=new ArrayList<Integer>();
        var values=new ArrayList<String>();
        for (int i=0;i<data.size();i++) {
            try {
                values.add(parse(data.get(i),page.path("snapshot_date").asText(),today,claims).toString());
            } catch (IllegalArgumentException | DateTimeException e) { invalid.add(i); }
        }
        if (!invalid.isEmpty()) throw new InvalidRows(invalid);
        db.setAutoCommit(false);
        int inserted=0;
        try (var put=db.prepareStatement("INSERT INTO events VALUES(?,?,?,?) ON CONFLICT DO NOTHING");
             var stamp=db.prepareStatement("INSERT OR REPLACE INTO imports VALUES(?,?)")) {
            put.setString(1,tenant);
            put.setString(2,claims?"claim":"member");
            for (var value:values) {
                put.setString(3,hash(value));
                put.setString(4,value);
                inserted+=put.executeUpdate();
            }
            stamp.setString(1,tenant);
            stamp.setString(2,Instant.now().toString());
            stamp.executeUpdate();
            db.commit();
            if (inserted>0) cache.remove(tenant);
        } catch (SQLException | RuntimeException e) {
            db.rollback();
            throw e;
        } finally { db.setAutoCommit(true); }
        return Map.of("inserted",inserted,"duplicates",data.size()-inserted);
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
