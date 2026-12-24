package org.bluff;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.sql.*;
import java.time.*;
import java.util.*;
import static org.bluff.Events.*;

/** One receipt per execution, one immutable manifest entry per accepted full page. */
final class ImportLedger {
    static final class Conflict extends RuntimeException {}
    record Page(String mode,String source,String batch,String cutoff,int number,int total) {
        boolean full(){ return mode.equals("full"); }
        static Page parse(JsonNode p,boolean claims,LocalDate today) {
            String mode=p.path("mode").asText("incremental");
            check(!p.has("mode") || p.get("mode").isTextual());
            check(mode.equals("incremental") || mode.equals("full"));
            String source=Events.source(p,null);
            String batch=p.path("import_id").asText("");
            check(!p.has("import_id") || p.get("import_id").isTextual() && batch.matches("[A-Za-z0-9_-]{1,80}"));
            int n=p.path("page").asInt(1), total=p.path("total_pages").asInt(1);
            if(mode.equals("incremental")) return new Page(mode,source,batch,null,n,total);
            check(!claims && !batch.isEmpty() && p.path("page").isInt() && p.path("total_pages").isInt()
                    && n>=1 && total>=n && total<=100000 && p.path("data").isArray() && !p.get("data").isEmpty());
            try {
                LocalDate date=LocalDate.parse(p.path("snapshot_date").asText());
                Instant at=p.has("snapshot_at") ? OffsetDateTime.parse(p.get("snapshot_at").asText()).toInstant()
                    : date.atStartOfDay(ZoneOffset.UTC).toInstant();
                check(!date.isAfter(today) && at.atOffset(ZoneOffset.UTC).toLocalDate().equals(date));
                return new Page(mode,source==null?DEFAULT_SOURCE:source,batch,at.toString(),n,total);
            } catch(DateTimeException ex){ throw new IllegalArgumentException(); }
        }
    }
    record Progress(int pages,String state) {}
    private final Connection db;
    ImportLedger(Connection db) throws SQLException {
        this.db=db;
        try(var s=db.createStatement()){
            s.execute("""
                CREATE TABLE IF NOT EXISTS import_runs(
                  seq INTEGER PRIMARY KEY, tenant TEXT NOT NULL, receipt TEXT NOT NULL,
                  started TEXT, finished TEXT, kind TEXT, mode TEXT, source TEXT, batch TEXT,
                  page INTEGER, total INTEGER, received INTEGER, inserted INTEGER, duplicates INTEGER,
                  rejected INTEGER, state TEXT, cutoff TEXT, pages INTEGER)
                """);
            s.execute("CREATE INDEX IF NOT EXISTS runs_tenant ON import_runs(tenant,seq DESC)");
            s.execute("""
                CREATE TABLE IF NOT EXISTS incremental_evidence(
                  tenant TEXT, source TEXT, digest TEXT,
                  PRIMARY KEY(tenant,source,digest)) WITHOUT ROWID
                """);
            s.execute("""
                CREATE TABLE IF NOT EXISTS full_evidence(
                  tenant TEXT, source TEXT, digest TEXT, batch TEXT, promoted INTEGER NOT NULL DEFAULT 0,
                  PRIMARY KEY(tenant,source,digest,batch)) WITHOUT ROWID
                """);
            // Old databases did not retain provenance. Pin existing visible events so
            // replaying them in a pending refresh cannot hide a previous opt-out.
            s.execute("""
                INSERT OR IGNORE INTO full_evidence
                SELECT tenant,source_id,digest,'',1 FROM events e WHERE kind='member'
                AND NOT EXISTS (SELECT 1 FROM full_evidence f WHERE f.tenant=e.tenant
                    AND f.source=e.source_id AND f.digest=e.digest)
                AND NOT EXISTS (SELECT 1 FROM incremental_evidence i WHERE i.tenant=e.tenant
                    AND i.source=e.source_id AND i.digest=e.digest)
                """);
            s.execute("""
                CREATE TABLE IF NOT EXISTS refresh_pages(
                  tenant TEXT, source TEXT, batch TEXT, cutoff TEXT, page INTEGER, total INTEGER,
                  digest TEXT, keys_json TEXT, dirty INTEGER,
                  PRIMARY KEY(tenant,source,batch,page)) WITHOUT ROWID
                """);
            s.execute("""
                CREATE TABLE IF NOT EXISTS refresh_head(
                  tenant TEXT, source TEXT, batch TEXT, cutoff TEXT,
                  PRIMARY KEY(tenant,source)) WITHOUT ROWID
                """);
            // Upgrade databases where late complete batches were left staged.
            s.execute("""
                UPDATE full_evidence SET promoted=1 WHERE promoted=0 AND (tenant,source,batch) IN (
                  SELECT tenant,source,batch FROM refresh_pages GROUP BY tenant,source,batch
                  HAVING count(*)=max(total) AND max(dirty)=0)
                """);
        }
    }

    Progress accept(String tenant,Page p,List<String> fingerprints,Set<String> keys,boolean dirty)
            throws SQLException {
        if(!p.full()) return new Progress(1,dirty?"rejected_rows":"committed");
        String digest=hash(String.join("",fingerprints.stream().sorted().toList()));
        boolean overlap=false;
        try(var read=db.prepareStatement("""
                SELECT cutoff,total,page,digest,keys_json FROM refresh_pages WHERE tenant=? AND source=? AND batch=?
                """)){
            read.setString(1,tenant);read.setString(2,p.source());read.setString(3,p.batch());
            try(var rs=read.executeQuery()){
                while(rs.next()){
                    if(!rs.getString(1).equals(p.cutoff()) || rs.getInt(2)!=p.total() ||
                        rs.getInt(3)==p.number() && !rs.getString(4).equals(digest)) throw new Conflict();
                    if(rs.getInt(3)!=p.number() && !overlap){
                        if(rs.getString(4).equals(digest)) overlap=true;
                        for(var key:JSON.readTree(rs.getString(5))) if(keys.contains(key.asText())) overlap=true;
                    }
                }
            }catch(com.fasterxml.jackson.core.JsonProcessingException ex){throw new SQLException("Unreadable manifest",ex);}
        }
        try(var put=db.prepareStatement("INSERT INTO refresh_pages VALUES(?,?,?,?,?,?,?,?,?) ON CONFLICT DO NOTHING")){
            put.setString(1,tenant);put.setString(2,p.source());put.setString(3,p.batch());
            put.setString(4,p.cutoff());put.setInt(5,p.number());put.setInt(6,p.total());
            put.setString(7,digest);put.setString(8,JSON.valueToTree(keys).toString());put.setInt(9,overlap?2:dirty?1:0);
            put.executeUpdate();
        }
        int count;
        try(var s=db.prepareStatement("SELECT count(*),max(dirty) FROM refresh_pages WHERE tenant=? AND source=? AND batch=?")){
            s.setString(1,tenant);s.setString(2,p.source());s.setString(3,p.batch());
            try(var rs=s.executeQuery()){
                rs.next();count=rs.getInt(1);
                if(rs.getInt(2)==2 || overlap) return new Progress(count,"duplicate_page");
                if(rs.getInt(2)>0) return new Progress(count,"blocked");
                if(count<p.total()) return new Progress(count,"pending");
            }
        }
        try(var s=db.prepareStatement("SELECT batch,cutoff FROM refresh_head WHERE tenant=? AND source=?")){
            s.setString(1,tenant);s.setString(2,p.source());
            try(var rs=s.executeQuery()){
                if(rs.next()){
                    int cmp=Instant.parse(p.cutoff()).compareTo(Instant.parse(rs.getString(2)));
                    if(cmp<0) return new Progress(count,"superseded");
                    if(cmp==0){
                        try(var q=db.prepareStatement("""
                            SELECT count(*) FROM (SELECT batch FROM refresh_pages
                            WHERE tenant=? AND source=? AND cutoff=? GROUP BY batch
                            HAVING count(*)=max(total) AND max(dirty)=0)
                            """)){
                            q.setString(1,tenant);q.setString(2,p.source());q.setString(3,p.cutoff());
                            try(var n=q.executeQuery()){
                                n.next();
                                return new Progress(count,n.getInt(1)>1?"cutoff_conflict":"complete");
                            }
                        }
                    }
                }
            }
        }
        try(var s=db.prepareStatement("INSERT OR REPLACE INTO refresh_head VALUES(?,?,?,?)")){
            s.setString(1,tenant);s.setString(2,p.source());s.setString(3,p.batch());s.setString(4,p.cutoff());
            s.executeUpdate();
        }
        return new Progress(count,"complete");
    }

    void reconcile(String tenant,List<Merge.Event> events,Map<Merge.Alias,ObjectNode> scoped,LocalDate today)
            throws SQLException {
        var cutoffs=new HashMap<String,Instant>();
        // Every clean roster at the latest cutoff must confirm the person for that source.
        record Member(String source,String id) {}
        var rosters=new HashMap<String,Set<String>>();
        var confirmed=new HashMap<Member,Set<String>>();
        var incrementalMembers=new HashSet<Member>();
        try(var s=db.prepareStatement("""
            WITH clean AS (
              SELECT p.tenant,p.source,p.batch,p.cutoff FROM refresh_pages p
              JOIN refresh_head h USING(tenant,source,cutoff) WHERE p.tenant=?
              GROUP BY p.tenant,p.source,p.batch,p.cutoff
              HAVING count(*)=max(p.total) AND max(p.dirty)=0)
            SELECT source,cutoff,keys_json,batch FROM clean
            JOIN refresh_pages USING(tenant,source,batch,cutoff)
            """)){
            s.setString(1,tenant);
            try(var rs=s.executeQuery()){
                while(rs.next()){
                    String source=rs.getString(1);
                    cutoffs.put(source,Instant.parse(rs.getString(2)));
                    String batch=rs.getString(4);
                    rosters.computeIfAbsent(source,x->new HashSet<>()).add(batch);
                    for(var k:JSON.readTree(rs.getString(3))){
                        var person=scoped.get(new Merge.Alias(source,k.asText()));
                        if(person!=null) confirmed.computeIfAbsent(new Member(source,person.get("id").asText()),
                            x->new HashSet<>()).add(batch);
                    }
                }
            }catch(com.fasterxml.jackson.core.JsonProcessingException e){throw new SQLException("Unreadable manifest",e);}
        }
        if(cutoffs.isEmpty())return;
        // Full pages can change safety immediately, but only the completed manifest
        // or independently received incremental evidence can restore membership.
        record Evidence(String source,String digest){}
        var incremental=new HashSet<Evidence>();
        try(var s=db.prepareStatement("SELECT source,digest FROM incremental_evidence WHERE tenant=?")){
            s.setString(1,tenant);
            try(var rs=s.executeQuery()){
                while(rs.next())incremental.add(new Evidence(rs.getString(1),rs.getString(2)));
            }
        }
        for(var e:events){
            var cutoff=cutoffs.get(e.source());
            if(cutoff!=null && e.time().isAfter(cutoff) && !day(e.get("event_at")).isAfter(today)
                && incremental.contains(new Evidence(e.source(),e.digest())) && scoped.containsKey(e.key()))
                incrementalMembers.add(new Member(e.source(),scoped.get(e.key()).get("id").asText()));
        }
        for(var entry:scoped.entrySet()){
            String source=entry.getKey().source_id();
            var member=new Member(source,entry.getValue().get("id").asText());
            if(!cutoffs.containsKey(source) || incrementalMembers.contains(member) ||
                confirmed.getOrDefault(member,Set.of()).containsAll(rosters.get(source))) continue;
            var p=entry.getValue();
            if(!p.has("missing_from_refresh")){
                p.put("missing_from_refresh",true).put("can_contact",false);
                p.withArray("reasons").add("missing_from_refresh");
            }
            p.withArray("missing_aliases").add(JSON.valueToTree(entry.getKey()));
        }
    }

    void log(String tenant,String receipt,String started,boolean claims,Page p,int count,int inserted,
             int duplicates,int rejected,Progress progress) throws SQLException {
        try(var s=db.prepareStatement("INSERT INTO import_runs VALUES(NULL,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)")){
            s.setString(1,tenant);s.setString(2,receipt);s.setString(3,started);s.setString(4,Instant.now().toString());
            s.setString(5,claims?"claim":"member");s.setString(6,p.mode());s.setString(7,p.source());
            s.setString(8,p.batch());s.setInt(9,p.number());s.setInt(10,p.total());s.setInt(11,count);
            s.setInt(12,inserted);s.setInt(13,duplicates);s.setInt(14,rejected);s.setString(15,progress.state());
            s.setString(16,p.cutoff());s.setInt(17,progress.pages());s.executeUpdate();
        }
    }

    ObjectNode list(String tenant,int limit,int offset)throws SQLException {
        var result=JSON.createObjectNode();
        var rows=result.putArray("data");
        try(var s=db.prepareStatement("""
            SELECT receipt,started,finished,kind,mode,source AS source_id,batch AS import_id,
              page,total AS total_pages,received,inserted,duplicates,rejected,state,cutoff,pages AS pages_received
            FROM import_runs WHERE tenant=? ORDER BY seq DESC LIMIT ? OFFSET ?
            """)){
            s.setString(1,tenant);s.setInt(2,limit+1);s.setInt(3,offset);
            try(var rs=s.executeQuery()){
                var meta=rs.getMetaData();
                while(rs.next()){
                    if(rows.size()==limit)return result.put("has_more",true);
                    var item=rows.addObject();
                    for(int i=1;i<=meta.getColumnCount();i++) item.set(meta.getColumnLabel(i),JSON.valueToTree(rs.getObject(i)));
                }
            }
        }
        return result.put("has_more",false);
    }
}
