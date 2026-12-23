package org.bluff;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Path;
import java.time.LocalDate;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import static org.bluff.Events.JSON;

class MemberApiTest {
    static final LocalDate DATE=LocalDate.parse("2026-12-11");
    static final String TOKEN="Bearer "+"a".repeat(32);
    Store store;
    ObjectNode row,other;

    @BeforeEach void setup() throws Exception {
        store=new Store(":memory:",DATE);
        row=(ObjectNode)JSON.readTree("""
          {"member_key":"SYN-M-001","first_name":"Stan","last_name":"Example","sex":"M",
           "phone":"202-555-0101","birth_year":1970,"care_manager":"Example A","preferred_language":"en",
           "open_gaps":["EED"],"risk_level":"High","deceased_date":null,"last_contact_at":"2026-12-01T00:00:00Z",
           "contact_prefs":{"phone":true,"sms":false,"do_not_contact":false}}
          """);
        other=row.deepCopy().put("member_key","SYN-M-002").put("first_name","Stanley");
    }
    @AfterEach void close() throws Exception { store.close(); }

    ObjectNode page(ObjectNode... rows) {
        var page=JSON.createObjectNode().put("snapshot_date",DATE.toString());
        var data=page.putArray("data");
        for(var r:rows) data.add(r);
        return page;
    }

    @Test void lateSafetyWinsWhileNewerGapCloses() throws Exception {
        row.put("event_at","2026-12-09T20:00:00-05:00").put("deceased_date","2026-12-01");
        ((ObjectNode)row.get("contact_prefs")).put("do_not_contact",true);
        other.put("event_at","2026-12-10T01:01:00Z").putArray("open_gaps");
        store.ingest("a",page(other),false);
        store.ingest("a",page(row),false);
        store.ingest("b",page(row,other),false);
        var p=store.view("a").people().getFirst();
        var reverse=store.view("b").people().getFirst();
        assertNotEquals(p.get("id"),reverse.get("id"));
        assertEquals(p.deepCopy().without("id"),reverse.deepCopy().without("id"));
        assertEquals(2,p.get("aliases").size());
        assertTrue(p.get("open_gaps").isEmpty());
        assertEquals("[\"opt_out\",\"deceased\"]",p.get("reasons").toString());
        assertFalse(p.get("can_contact").asBoolean());
    }

    @Test void tiedConflictingGaps() throws Exception {
        other.putArray("open_gaps");
        store.ingest("a",page(other,row),false);
        store.ingest("b",page(row,other),false);
        assertEquals(store.view("a").people().getFirst().deepCopy().without("id"),
            store.view("b").people().getFirst().deepCopy().without("id"));
        assertFalse(store.view("a").people().getFirst().get("can_contact").asBoolean());
    }

    @Test void sharedHousehold() throws Exception {
        other.put("first_name","John");
        store.ingest("a",page(row,other),false);
        assertEquals(2,store.view("a").people().size());
        assertTrue(store.view("a").people().stream().noneMatch(Store::eligible));
    }

    @Test void priorityAndAppointmentBoundary() throws Exception {
        other.put("phone","2025550102").put("last_contact_at","2026-11-30T19:00:00-05:00");
        other.putArray("open_gaps").add("EED").add("COL-E");
        store.ingest("a",page(row,other.put("next_appointment_date","2026-12-25")),false);
        store.ingest("b",page(row,other.put("next_appointment_date","2026-12-26")),false);
        assertEquals(30,store.view("a").people().getFirst().get("score").asInt());
        assertEquals(60,store.view("b").people().getFirst().get("score").asInt());
    }

    @Test void futureContact() throws Exception {
        other.put("last_contact_at","2026-12-11T22:00:00-06:00");
        store.ingest("a",page(row,other),false);
        var p=store.view("a").people().getFirst();
        assertEquals(10,p.get("staleness_days").asInt());
        assertEquals("future_contact",p.get("warnings").get(0).asText());
    }

    @Test void partialIngestAndRestart(@TempDir Path dir) throws Exception {
        String file=dir.resolve("db.sqlite").toString();
        try(var s=new Store(file,DATE)) {
            var result=s.ingest("a",page(row,JSON.createObjectNode()),false);
            assertEquals(1,result.inserted());
            assertEquals(1,result.rejected());
            assertEquals(1,s.view("a").events());
            s.ingest("a",page(row,other),false);
        }
        try(var s=new Store(file,DATE)) {
            assertEquals(0,s.ingest("a",page(other,row),false).inserted());
            assertEquals(1,s.status("a").get("quarantined").asInt());
            assertEquals(1,s.view("a").people().size());
        }
    }

    @Test void informationalClaims() throws Exception {
        var claim=JSON.createObjectNode().put("member_key","SYN-M-001").put("code","AWV")
            .put("service_date","2026-11-01").put("received_date","2026-11-02");
        store.ingest("a",page(row),false);
        assertEquals(1,store.ingest("a",page(claim,claim),true).inserted());
        assertEquals(1,store.status("a").get("claims").asInt());
        assertEquals(1,store.view("a").people().getFirst().get("open_gaps").size());
    }

    private MockMvc api() throws Exception {
        String keys=JSON.createObjectNode().put("a","a".repeat(32)).put("b","b".repeat(32)).toString();
        return MockMvcBuilders.standaloneSetup(new MemberController(store)).addFilters(new AccessFilter(keys)).build();
    }

    @Test void optOutAndDeathSurviveBadSiblingAndReplay() throws Exception {
        var mvc=api();
        other.put("phone","2025550123");
        store.ingest("a",page(row,other),false);
        assertEquals(2,store.status("a").get("actionable").asInt());
        ((ObjectNode)row.get("contact_prefs")).put("do_not_contact",true);
        other.put("deceased_date","2026-12-01");
        var payload=page(row,JSON.createObjectNode().put("birth_year","bad"),other);
        for (int pass=0;pass<2;pass++) {
            mvc.perform(post("/v1/ingest/members").header("Authorization",TOKEN).contentType("application/json")
                .content(payload.toString())).andExpect(status().is(207))
                .andExpect(jsonPath("$.inserted").value(pass==0?2:0))
                .andExpect(jsonPath("$.duplicates").value(pass==0?0:2))
                .andExpect(jsonPath("$.rejected").value(1)).andExpect(jsonPath("$.indexes[0]").value(1));
            mvc.perform(post("/v1/priority").header("Authorization",TOKEN).contentType("application/json")
                .content("{\"care_manager\":\"Example A\"}")).andExpect(jsonPath("$.total").value(0));
        }
        assertEquals(1,store.status("a").get("quarantined").asInt());
        assertTrue(store.view("a").aliases().get("SYN-M-001").at("/contact_prefs/do_not_contact").asBoolean());
        assertEquals("2026-12-01",store.view("a").aliases().get("SYN-M-002").get("deceased_date").asText());
    }

    @Test void rejectedSafetyEventHoldsAliasesAcrossRestart(@TempDir Path dir) throws Exception {
        String file=dir.resolve("safety.sqlite").toString();
        var bad=other.deepCopy().put("birth_year",0);
        ((ObjectNode)bad.get("contact_prefs")).put("do_not_contact",true);
        try(var s=new Store(file,DATE)) {
            s.ingest("a",page(row,other),false);
            assertTrue(Store.eligible(s.view("a").people().getFirst()));
            var result=s.ingest("a",page(bad),false);
            assertEquals(1,result.safety_review().size());
            assertFalse(Store.eligible(s.view("a").aliases().get("SYN-M-001")));
        }
        try(var s=new Store(file,DATE)) {
            s.ingest("b",page(row,other),false);
            assertTrue(Store.eligible(s.view("b").people().getFirst()));
            assertFalse(Store.eligible(s.view("a").people().getFirst()));
            assertEquals(0,s.status("b").get("quarantined").asInt());
        }
    }

    @Test void rejectedDeathBeforeFirstValidMemberAndMissingKey() throws Exception {
        var bad=row.deepCopy().put("deceased_date","invalid");
        var unknown=bad.deepCopy().put("member_key","unknown");
        api().perform(post("/v1/ingest/members").header("Authorization",TOKEN).contentType("application/json")
            .content(page(bad,unknown).toString())).andExpect(status().is(422))
            .andExpect(jsonPath("$.safety_review.length()").value(2))
            .andExpect(jsonPath("$.unlinked_safety[0]").value(1));
        assertTrue(store.status("a").get("last_ingest").isNull());
        store.ingest("a",page(row),false);
        assertFalse(Store.eligible(store.view("a").people().getFirst()));
    }

    @Test void quarantineWriteFailureRollsBackValidRows(@TempDir Path dir) throws Exception {
        String file=dir.resolve("rollback.sqlite").toString();
        try(var s=new Store(file,DATE);
            var connection=java.sql.DriverManager.getConnection("jdbc:sqlite:"+file);
            var sql=connection.createStatement()) {
            sql.execute("CREATE TRIGGER reject_insert BEFORE INSERT ON quarantine BEGIN SELECT RAISE(ABORT,'test'); END");
            assertThrows(java.sql.SQLException.class,()->s.ingest("a",page(row,JSON.createObjectNode()),false));
            assertEquals(0,s.status("a").get("member_events").asInt());
            assertTrue(s.status("a").get("last_ingest").isNull());
            assertEquals(1,s.ingest("a",page(row),false).inserted());
        }
    }

    @Test void differentPeopleSharingAKeyNeedQualifiedLookup() throws Exception {
        var ehr=row.deepCopy().put("source","EHR").put("last_name","Different").put("phone","2025550199");
        ((ObjectNode)row.get("contact_prefs")).put("do_not_contact",true);
        var mvc=api();
        var input=page(row,ehr);
        mvc.perform(post("/v1/ingest/members").header("Authorization",TOKEN).contentType("application/json")
            .content(input.toString())).andExpect(jsonPath("$.inserted").value(2));
        assertEquals(2,store.status("a").get("golden").asInt());
        assertEquals(2,store.status("a").get("source_keys").asInt());
        assertEquals(1,store.status("a").get("actionable").asInt());
        assertEquals(2,store.ingest("a",page(ehr,row),false).duplicates());
        mvc.perform(post("/v1/lookup").header("Authorization",TOKEN).contentType("application/json")
            .content("{\"id\":\"SYN-M-001\"}")).andExpect(status().isConflict())
            .andExpect(jsonPath("$.error").value("source_id_required"));
        mvc.perform(post("/v1/lookup").header("Authorization",TOKEN).contentType("application/json")
            .content("{\"id\":\"SYN-M-001\",\"source_id\":\"ehr\"}")).andExpect(status().isOk())
            .andExpect(jsonPath("$.last_name").value("Different")).andExpect(jsonPath("$.can_contact").value(true));
        var ids=new java.util.HashSet<String>();
        for (var person:store.view("a").people()) {
            String id=person.get("id").asText();
            assertTrue(ids.add(id));
            mvc.perform(post("/v1/lookup").header("Authorization",TOKEN).contentType("application/json")
                .content(JSON.createObjectNode().put("id",id).toString()))
                .andExpect(jsonPath("$.source_id").value(person.get("source_id").asText()));
        }
    }

    @Test void sameIdentityAcrossSourcesKeepsIdAndAllAliases() throws Exception {
        store.ingest("a",page(other),false);
        String id=store.view("a").people().getFirst().get("id").asText();
        assertEquals(1,store.ingest("a",page(other).put("source_id","ehr"),false).inserted());
        assertEquals(1,store.ingest("a",page(other).put("source_id","EHR"),false).duplicates());
        ((ObjectNode)row.get("contact_prefs")).put("do_not_contact",true);
        store.ingest("a",page(row).put("source_id","ehr"),false);
        assertEquals(1,store.view("a").people().size());
        var person=store.view("a").aliases().get(id);
        assertEquals(3,person.get("source_aliases").size());
        assertFalse(Store.eligible(person));
        assertTrue(store.view("a").ambiguous().isEmpty());
    }

    @Test void rejectedSafetyAndClaimFingerprintsAreSourceScoped(@TempDir Path dir) throws Exception {
        String file=dir.resolve("scoped.sqlite").toString();
        var ehr=row.deepCopy().put("last_name","Other").put("phone","2025550199");
        var invalid=row.deepCopy().put("deceased_date","invalid");
        var claim=JSON.createObjectNode().put("member_key","SYN-M-001").put("code","AWV")
            .put("service_date","2026-11-01").put("received_date","2026-11-02");
        try(var s=new Store(file,DATE)) {
            s.ingest("a",page(row),false);
            s.ingest("a",page(ehr,invalid).put("source_id","ehr"),false);
            s.ingest("a",page(claim),true);
            s.ingest("a",page(claim).put("source_id","ehr"),true);
        }
        try(var s=new Store(file,DATE)) {
            assertEquals(2,s.status("a").get("claims").asInt());
            var scoped=s.view("a").scoped();
            assertTrue(Store.eligible(scoped.get(new Merge.Alias("veridian","SYN-M-001"))));
            assertFalse(Store.eligible(scoped.get(new Merge.Alias("ehr","SYN-M-001"))));
            var bad=s.ingest("a",page(invalid.put("source_id","unknown")).put("source_id","ehr"),false);
            assertEquals(1,bad.unlinked_safety().size());
        }
    }

    @Test void legacyDatabaseMigratesWithoutLosingHoldsOrCountingReplay(@TempDir Path dir) throws Exception {
        String file=dir.resolve("legacy.sqlite").toString();
        try(var db=java.sql.DriverManager.getConnection("jdbc:sqlite:"+file); var sql=db.createStatement()) {
            sql.execute("CREATE TABLE events(tenant TEXT,kind TEXT,digest TEXT,payload TEXT,PRIMARY KEY(tenant,kind,digest))");
            sql.execute("CREATE TABLE quarantine(tenant TEXT,kind TEXT,digest TEXT,safety INTEGER,hold_key TEXT,first_seen TEXT,PRIMARY KEY(tenant,kind,digest))");
            sql.execute("INSERT INTO quarantine VALUES('a','member','digest',1,'SYN-M-001','2026-12-11')");
            try(var put=db.prepareStatement("INSERT INTO events VALUES('a','member',?,?)")) {
                String data=Events.parse(row,DATE.toString(),DATE,false).toString();
                put.setString(1,Events.hash(data));
                put.setString(2,data);
                put.executeUpdate();
            }
        }
        try(var s=new Store(file,DATE)) {
            assertEquals(1,s.ingest("a",page(row).put("source_id","veridian"),false).duplicates());
            assertFalse(Store.eligible(s.view("a").aliases().get("SYN-M-001")));
        }
    }

    @Test void restContract() throws Exception {
        MockMvc mvc=api();
        mvc.perform(get("/health")).andExpect(status().isOk());
        mvc.perform(get("/ready")).andExpect(status().isOk());
        mvc.perform(get("/status")).andExpect(status().isUnauthorized());
        mvc.perform(post("/v1/ingest/members").header("Authorization",TOKEN).contentType("application/json")
            .content(page(row,other).toString())).andExpect(jsonPath("$.inserted").value(2));
        mvc.perform(post("/v1/lookup").header("Authorization","Bearer "+"b".repeat(32)).contentType("application/json")
            .content("{\"id\":\"SYN-M-002\"}")).andExpect(status().isNotFound());
        mvc.perform(post("/v1/lookup").header("Authorization",TOKEN).contentType("application/json")
            .content("{\"id\":\"SYN-M-002\"}")).andExpect(jsonPath("$.id").value(store.view("a").aliases().get("SYN-M-001").get("id").asText()));
        mvc.perform(post("/v1/priority").header("Authorization",TOKEN).contentType("application/json")
            .content("{}")).andExpect(status().is(422));
        mvc.perform(post("/v1/priority").header("Authorization",TOKEN).contentType("application/json")
            .content("{\"care_manager\":\"Example A\"}")).andExpect(jsonPath("$.total").value(1));
    }
}
