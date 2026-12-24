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
    private final MergeAudit audit;
    private final ImportLedger ledger;
    private final Map<String,View> cache = new HashMap<>();
    private record Daily(LocalDate date,View view) {}
    private final Map<String,Daily> daily = new HashMap<>();
    record View(List<ObjectNode> people, Map<String,ObjectNode> aliases, int events,
                Map<Merge.Alias,ObjectNode> scoped, Set<String> ambiguous, Set<Merge.Alias> reused, int futureEvents, int futureOnlyKeys) {}
    private record Input(String source,String payload,boolean wrongNumberHold) {}
    record IngestResult(int inserted, int duplicates, int rejected, List<Integer> indexes,
                        List<Integer> safety_review, List<Integer> unlinked_safety,
                        String receipt,String state,int pages_received) {}

    // Keep the original payload in the source export, never in logs or error responses.
    private record Rejection(String source,String digest, boolean safety, String holdKey,String candidate) {
        static Rejection from(String source,JsonNode row, boolean claims) {
            var prefs=row.path("contact_prefs");
            var dnc=prefs.path("do_not_contact");
            var phone=prefs.path("phone");
            boolean safety=!claims && (row.hasNonNull("deceased_date")
                || wrongNumber(row.path("last_contact_outcome").asText(null))
                || (prefs.has("do_not_contact") && (!dnc.isBoolean() || dnc.asBoolean()))
                || (prefs.has("phone") && (!phone.isBoolean() || !phone.asBoolean())));
            String key=row.path("member_key").asText();
            return new Rejection(source,hash(row.toString()),safety,
                safety && !source.isEmpty() && key.matches("SYN-M-[0-9]+") ? key : null, safety ? Merge.safetyMatch(row) : null);
        }
    }

    Store(String path, LocalDate today) throws SQLException {
        this.today=today;
        db=DriverManager.getConnection("jdbc:sqlite:"+path);
        try (Statement s=db.createStatement()) {
            s.execute("PRAGMA journal_mode=WAL");
            s.execute("""
                CREATE TABLE IF NOT EXISTS safety_candidates(
                  tenant TEXT,source TEXT,digest TEXT,match_hash TEXT NOT NULL,
                  PRIMARY KEY(tenant,source,digest)) WITHOUT ROWID
                """);
            s.execute("PRAGMA busy_timeout=3000");
            s.execute("CREATE TABLE IF NOT EXISTS imports(tenant TEXT PRIMARY KEY,last_ingest TEXT NOT NULL)");
            s.execute("""
                CREATE TABLE IF NOT EXISTS undated_phone_holds(
                  tenant TEXT,source TEXT,digest TEXT,
                  PRIMARY KEY(tenant,source,digest)) WITHOUT ROWID
                """);
        }
        migrateSources();
        ledger=new ImportLedger(db);
        audit=new MergeAudit(db);
        // Existing installations have event history, but no trustworthy past decision times.
        db.setAutoCommit(false);
        try (var s=db.createStatement()) {
            var tenants=new ArrayList<String>();
            try (var rs=s.executeQuery("SELECT DISTINCT tenant FROM events WHERE kind='member'")) {
                while (rs.next()) tenants.add(rs.getString(1));
            }
            String now=Instant.now().toString();
            for (var tenant:tenants) rebuild(tenant,now,true);
            db.commit();
        } catch (SQLException | RuntimeException ex) {
            db.rollback();
            throw ex;
        } finally { db.setAutoCommit(true); }
    }

    // Unlabelled exports and pre-migration rows share the legacy Veridian namespace.
    private void migrateSources() throws SQLException {
        db.setAutoCommit(false);
        try (var s=db.createStatement()) {
            for (String table:List.of("events","quarantine")) {
                boolean legacy;
                try (var rs=s.executeQuery("SELECT count(*),count(*) FILTER (WHERE name='source_id') FROM pragma_table_info('"+table+"')")) {
                    rs.next();
                    legacy=rs.getInt(1)>0 && rs.getInt(2)==0;
                }
                if (legacy) s.execute("ALTER TABLE "+table+" RENAME TO "+table+"_legacy");
                String extra=table.equals("events") ? "payload TEXT NOT NULL"
                    : "safety INTEGER NOT NULL,hold_key TEXT,first_seen TEXT NOT NULL";
                s.execute("CREATE TABLE IF NOT EXISTS "+table+"(tenant TEXT,source_id TEXT,kind TEXT,digest TEXT,"
                    +extra+",PRIMARY KEY(tenant,source_id,kind,digest)) WITHOUT ROWID");
                if (legacy) {
                    String cols=table.equals("events") ? "payload" : "safety,hold_key,first_seen";
                    s.execute("INSERT INTO "+table+" SELECT tenant,'veridian',kind,digest,"+cols+" FROM "+table+"_legacy");
                    s.execute("DROP TABLE "+table+"_legacy");
                }
            }
            db.commit();
        } catch (SQLException e) {
            db.rollback();
            throw e;
        } finally { db.setAutoCommit(true); }
    }

    synchronized boolean ready() throws SQLException {
        try (var s=db.createStatement()) { return s.execute("SELECT 1 FROM events LIMIT 1"); }
    }

    synchronized IngestResult ingest(String tenant, JsonNode page, boolean claims) throws SQLException {
        String receipt=UUID.randomUUID().toString(),started=Instant.now().toString();
        ImportLedger.Page manifest=null;
        try {
            manifest=ImportLedger.Page.parse(page,claims,today);
            return commitPage(tenant,page,claims,manifest,receipt,started);
        } catch (SQLException | RuntimeException ex) {
            if(ex instanceof ImportLedger.Conflict)throw ex; // conflict receipt committed with the holds
            String state=ex instanceof IllegalArgumentException?"invalid":"failed";
            if(manifest==null)manifest=new ImportLedger.Page("unknown",null,"",null,0,0);
            try {
                ledger.log(tenant,receipt,started,claims,manifest,page.path("data").size(),0,0,0,
                    new ImportLedger.Progress(0,state));
            } catch(SQLException unavailable){ex.addSuppressed(unavailable);}
            throw ex;
        }
    }

    synchronized ObjectNode imports(String tenant,int limit,int offset) throws SQLException {
        return ledger.list(tenant,limit,offset);
    }

    private IngestResult commitPage(String tenant,JsonNode page,boolean claims,ImportLedger.Page manifest,
                                    String receipt,String started) throws SQLException {
        var data=page.path("data");
        check(data.isArray() && data.size()<=1000);
        var invalid=new ArrayList<Integer>();
        var rejected=new ArrayList<Rejection>();
        var safety=new ArrayList<Integer>();
        var unlinked=new ArrayList<Integer>();
        var values=new ArrayList<Input>();
        var fingerprints=new ArrayList<String>();
        var keys=new TreeSet<String>();
        boolean suspect=false;
        String pageSource=manifest.source();
        for (int i=0;i<data.size();i++) {
            String sourceId="";
            try {
                String resolved=source(data.get(i),pageSource==null ? DEFAULT_SOURCE : pageSource);
                check(pageSource==null || pageSource.equals(resolved));
                sourceId=resolved;
                var input=data.get(i);
                if(manifest.full() && page.has("snapshot_at") && input.isObject() && !input.hasNonNull("event_at"))
                    input=((ObjectNode)input).deepCopy().put("event_at",manifest.cutoff());
                var parsed=parse(input,page.path("snapshot_date").asText(),today,claims);
                // Older fingerprints omitted outcomes with unusable times. Retain the warning
                // separately so replay upgrades safety without duplicating the original event.
                boolean undated=parsed.remove("undated_wrong_number")!=null;
                String payload=parsed.toString();
                values.add(new Input(sourceId,payload,undated));
                if(manifest.full()){
                    fingerprints.add(hash("valid:"+payload));
                    if(!keys.add(parsed.get("member_key").asText())) suspect=true;
                    if(day(parsed.get("event_at").asText()).isAfter(today) ||
                        !usablePhone(parsed.get("phone").asText())) suspect=true;
                }
            } catch (IllegalArgumentException | DateTimeException e) {
                var bad=Rejection.from(sourceId,data.get(i),claims);
                invalid.add(i);
                rejected.add(bad);
                if(manifest.full()) fingerprints.add(hash("invalid:"+bad.digest()));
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
        boolean conflict=false, evidenceChanged=false;
        ImportLedger.Progress progress;
        try (var put=db.prepareStatement("INSERT INTO events(tenant,kind,digest,payload,source_id) VALUES(?,?,?,?,?) ON CONFLICT DO NOTHING");
             var evidence=db.prepareStatement("INSERT INTO incremental_evidence VALUES(?,?,?) ON CONFLICT DO NOTHING");
             var hold=db.prepareStatement("INSERT OR IGNORE INTO undated_phone_holds VALUES(?,?,?)");
             var staged=db.prepareStatement("INSERT OR IGNORE INTO full_evidence(tenant,source,digest,batch) VALUES(?,?,?,?)");
             var candidate=db.prepareStatement("INSERT OR IGNORE INTO safety_candidates VALUES(?,?,?,?)");
             var quarantine=db.prepareStatement("INSERT INTO quarantine(tenant,kind,digest,safety,hold_key,first_seen,source_id) VALUES(?,?,?,?,?,?,?) ON CONFLICT DO NOTHING");
             var stamp=db.prepareStatement("INSERT OR REPLACE INTO imports VALUES(?,?)")) {
            try {
                progress=ledger.accept(tenant,manifest,fingerprints,keys,suspect || !invalid.isEmpty());
            } catch(ImportLedger.Conflict mismatch) {
                // No ordinary changes from a conflicting page. Keep any incoming safety evidence.
                conflict=true;
                progress=new ImportLedger.Progress(0,"conflict");
                values.clear();
                for(int i=0;i<data.size();i++){
                    if(invalid.contains(i))continue;
                    var bad=Rejection.from(manifest.source(),data.get(i),false);
                    if(bad.safety()){
                        rejected.add(bad);
                        safety.add(i);
                    }
                }
            }
            put.setString(1,tenant);
            put.setString(2,kind);
            for (var value:values) {
                String digest=hash(value.payload());
                put.setString(3,digest);
                put.setString(4,value.payload());
                put.setString(5,value.source());
                inserted+=put.executeUpdate();
                if(value.wrongNumberHold()){
                    hold.setString(1,tenant);
                    hold.setString(2,value.source());
                    hold.setString(3,digest);
                    evidenceChanged |= hold.executeUpdate()>0;
                }
                if(!claims && !manifest.full()){
                    evidence.setString(1,tenant);
                    evidence.setString(2,value.source());
                    evidence.setString(3,digest);
                    evidenceChanged |= evidence.executeUpdate()>0;
                } else if(manifest.full()){
                    staged.setString(1,tenant);
                    staged.setString(2,value.source());
                    staged.setString(3,digest);
                    staged.setString(4,manifest.batch());
                    staged.executeUpdate();
                }
            }
            // A clean historical batch supplies events even when it cannot replace the roster.
            if(Set.of("complete","superseded","cutoff_conflict").contains(progress.state())){
                try(var promote=db.prepareStatement("UPDATE full_evidence SET promoted=1 WHERE tenant=? AND source=? AND batch=? AND promoted=0")){
                    promote.setString(1,tenant);
                    promote.setString(2,manifest.source());
                    promote.setString(3,manifest.batch());
                    evidenceChanged |= promote.executeUpdate()>0;
                }
            }
            for (var bad:rejected) {
                quarantine.setString(1,tenant);
                quarantine.setString(2,kind);
                quarantine.setString(3,bad.digest());
                quarantine.setBoolean(4,bad.safety());
                quarantine.setString(5,bad.holdKey());
                quarantine.setString(6,now);
                quarantine.setString(7,bad.source());
                quarantine.executeUpdate();
                if(bad.candidate()!=null){
                    candidate.setString(1,tenant);
                    candidate.setString(2,bad.source());
                    candidate.setString(3,bad.digest());
                    candidate.setString(4,bad.candidate());
                    candidate.executeUpdate();
                }
            }
            if (!values.isEmpty()) {
                stamp.setString(1,tenant);
                stamp.setString(2,now);
                stamp.executeUpdate();
            }
            ledger.log(tenant,receipt,started,claims,manifest,data.size(),inserted,values.size()-inserted,
                conflict?data.size():invalid.size(),progress);
            View next=!claims && (inserted>0 || evidenceChanged || !safety.isEmpty() || Set.of("complete","cutoff_conflict").contains(progress.state()))
                ? rebuild(tenant,now,false) : null;
            db.commit();
            if (next!=null) {
                cache.put(tenant,next);
                daily.remove(tenant);
            }
        } catch (SQLException | RuntimeException e) {
            db.rollback();
            throw e;
        } finally { db.setAutoCommit(true); }
        if (!invalid.isEmpty() || conflict) {
            System.out.printf("{\"event\":\"ingest_rejections\",\"rejected\":%d,\"safety_review\":%d,\"unlinked_safety\":%d}%n",
                conflict?data.size():invalid.size(),safety.size(),unlinked.size());
        }
        if(conflict)throw new ImportLedger.Conflict();
        return new IngestResult(inserted,values.size()-inserted,invalid.size(),invalid,safety,unlinked,
            receipt,progress.state(),progress.pages());
    }

    synchronized ObjectNode history(String tenant,String id,int limit,int offset) throws Exception {
        return audit.history(tenant,id,limit,offset);
    }

    synchronized View view(String tenant) throws SQLException {
        if (cache.containsKey(tenant)) return cache.get(tenant);
        var v=rebuild(tenant,null,false);
        cache.put(tenant,v);
        return v;
    }

    synchronized View dailyView(String tenant,LocalDate date) throws SQLException {
        if(date.equals(today)) return view(tenant);
        var entry=daily.get(tenant);
        if(entry==null || !date.equals(entry.date())) {
            entry=new Daily(date,rebuild(tenant,null,false,date));
            daily.put(tenant,entry);
        }
        return entry.view();
    }

    private View rebuild(String tenant,String recordedAt,boolean baseline) throws SQLException {
        return rebuild(tenant,recordedAt,baseline,today);
    }

    private View rebuild(String tenant,String recordedAt,boolean baseline,LocalDate today) throws SQLException {
        var events=new ArrayList<Merge.Event>();
        var staged=new ArrayList<Merge.Event>();
        try (var s=db.prepareStatement("""
                SELECT source_id,digest,payload,
                EXISTS(SELECT 1 FROM incremental_evidence i WHERE i.tenant=e.tenant AND i.source=e.source_id AND i.digest=e.digest)
                OR EXISTS(SELECT 1 FROM full_evidence f WHERE f.tenant=e.tenant AND f.source=e.source_id
                    AND f.digest=e.digest AND f.promoted=1),
                EXISTS(SELECT 1 FROM undated_phone_holds h WHERE h.tenant=e.tenant AND h.source=e.source_id AND h.digest=e.digest)
                FROM events e WHERE tenant=? AND kind='member'
                """)) {
            s.setString(1,tenant);
            try (var rs=s.executeQuery()) {
                while (rs.next()) {
                    var payload=(ObjectNode)JSON.readTree(rs.getString(3));
                    if(rs.getBoolean(5))payload.put("undated_wrong_number",true);
                    (rs.getBoolean(4)?events:staged).add(new Merge.Event(rs.getString(1),rs.getString(2),payload));
                }
            }
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new SQLException("Unreadable event payload",e);
        }
        var projection=Merge.project(tenant,events,today,staged);
        var people=projection.people();
        var aliases=new HashMap<String,ObjectNode>();
        var scoped=new HashMap<Merge.Alias,ObjectNode>();
        var ambiguous=new HashSet<String>();
        var reused=new HashSet<Merge.Alias>();
        var candidates=new HashSet<String>();
        try(var query=db.prepareStatement("SELECT match_hash FROM safety_candidates WHERE tenant=?")){
            query.setString(1,tenant);
            try(var rs=query.executeQuery()){while(rs.next()) candidates.add(rs.getString(1));}
        }
        for (var p:people) {
            aliases.put(p.get("id").asText(),p);
            if(!candidates.isEmpty() && candidates.contains(Merge.safetyMatch(p))) safetyReview(p);
            for (var ref:p.get("source_aliases")) {
                String key=ref.get("member_key").asText();
                var sourceKey=new Merge.Alias(ref.get("source_id").asText(),key);
                if(scoped.putIfAbsent(sourceKey,p)!=null) reused.add(sourceKey);
                var previous=aliases.putIfAbsent(key,p);
                if (previous!=null && previous!=p) ambiguous.add(key);
            }
        }
        // Never route an excluded source key to a different feed's person by accident.
        for (var alias:projection.futureOnly()) {
            if (aliases.containsKey(alias.member_key())) ambiguous.add(alias.member_key());
        }
        for(var e:staged){
            String raw=e.key().member_key();
            if(!scoped.containsKey(e.key()) && aliases.containsKey(raw)) ambiguous.add(raw);
        }
        ambiguous.forEach(aliases::remove);
        reused.forEach(scoped::remove);
        // Check all source aliases, including keys that first appeared in a rejected row.
        try (var s=db.prepareStatement("SELECT DISTINCT source_id,hold_key FROM quarantine WHERE tenant=? AND hold_key IS NOT NULL")) {
            s.setString(1,tenant);
            try (var rs=s.executeQuery()) {
                while (rs.next()) {
                    var person=scoped.get(new Merge.Alias(rs.getString(1),rs.getString(2)));
                    if(person!=null) safetyReview(person);
                }
            }
        }
        ledger.reconcile(tenant,events,scoped,today);
        var view=new View(people,Map.copyOf(aliases),events.size()+staged.size(),Map.copyOf(scoped),Set.copyOf(ambiguous),Set.copyOf(reused),
            projection.futureEvents(),projection.futureOnly().size());
        if (recordedAt!=null) audit.record(tenant,projection,today,recordedAt,baseline);
        return view;
    }

    private static void safetyReview(ObjectNode person) {
        if(person.has("safety_review")) return;
        person.put("safety_review",true).put("can_contact",false);
        person.withArray("reasons").add("safety_review");
    }

    synchronized ObjectNode status(String tenant) throws Exception {
        var v=view(tenant);
        var out=JSON.createObjectNode().put("as_of",today.toString()).put("member_events",v.events())
            .put("future_events",v.futureEvents()).put("future_only_keys",v.futureOnlyKeys())
            .put("missing_from_refresh",v.people().stream().filter(p->p.has("missing_from_refresh")).count())
            .put("source_keys",v.scoped().size()+v.reused().size()).put("golden",v.people().size())
            .put("care_manager_conflicts",v.people().stream().filter(p -> p.get("care_manager_conflict").asBoolean()).count())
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

    LocalDate asOf() { return today; }

    static boolean eligible(ObjectNode p) {
        return p.get("can_contact").asBoolean() && !p.get("open_gaps").isEmpty();
    }
    public synchronized void close() throws SQLException { db.close(); }
}
