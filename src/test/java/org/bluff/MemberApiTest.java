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
    static final java.time.ZoneId EASTERN=java.time.ZoneId.of("America/New_York");
    static final java.time.Clock CLOCK=java.time.Clock.fixed(DATE.atStartOfDay(EASTERN).toInstant(),EASTERN);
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

    @Test void futureOnlyIsCountedButNeverPublished() throws Exception {
        row.put("event_at","2026-12-11T19:00:00-05:00");
        store.ingest("a",page(row),false);
        assertEquals(1,store.ingest("a",page(row),false).duplicates());
        var stats=store.status("a");
        assertEquals(1,stats.get("future_events").asInt());
        assertEquals(1,stats.get("future_only_keys").asInt());
        assertEquals(0,stats.get("golden").asInt());
        var mvc=api();
        mvc.perform(post("/v1/lookup").header("Authorization",TOKEN).contentType("application/json")
            .content("{\"id\":\"SYN-M-001\"}")).andExpect(status().isNotFound());
        for (String path:java.util.List.of("/v1/search","/v1/priority"))
            mvc.perform(post(path).header("Authorization",TOKEN).contentType("application/json")
                .content("{\"care_manager\":\"Example A\"}")).andExpect(jsonPath("$.total").value(0));
    }

    @Test void futureUpdateCannotChangeIdentityGapsOrBookingButBlocksOutreach() throws Exception {
        row.put("next_appointment_date","2026-12-15");
        store.ingest("a",page(row),false);
        var before=store.view("a").people().getFirst();
        var suspect=row.deepCopy().put("event_at","2026-12-12T00:00:00Z").put("phone","2025550109")
            .put("appointment_status","cancelled").put("care_manager","Other");
        suspect.putArray("open_gaps");
        ((ObjectNode)suspect.get("contact_prefs")).put("do_not_contact",true);
        store.ingest("a",page(suspect),false);
        var after=store.view("a").people().getFirst();
        for (String field:java.util.List.of("id","phone","care_manager","open_gaps","next_appointment_date","event_at"))
            assertEquals(before.get(field),after.get(field));
        assertTrue(after.at("/contact_prefs/do_not_contact").asBoolean());
        assertFalse(Store.eligible(after));
        assertEquals(0,store.status("a").get("future_only_keys").asInt());
    }

    @Test void futureAliasDoesNotPublishOrLoseSafetyWhenValidDataArrivesLate() throws Exception {
        other.put("deceased_date","2026-12-10");
        store.ingest("a",page(other).put("snapshot_date","2026-12-12"),false);
        assertTrue(store.view("a").people().isEmpty());
        row.put("event_at","2026-12-11T18:59:59-05:00");
        store.ingest("a",page(row),false);
        var person=store.view("a").people().getFirst();
        assertEquals(1,person.get("source_aliases").size());
        assertFalse(store.view("a").aliases().containsKey("SYN-M-002"));
        assertEquals("2026-12-10",person.get("deceased_date").asText());
        assertFalse(Store.eligible(person));
    }

    @Test void missingOrNullBookingSurvivesOutOfOrderAndRestart(@TempDir Path dir) throws Exception {
        var booked=row.deepCopy().put("event_at","2026-12-08T10:00:00Z").put("next_appointment_date","2026-12-15");
        var empty=row.deepCopy().put("event_at","2026-12-10T10:00:00Z").putNull("next_appointment_date");
        String file=dir.resolve("booking.sqlite").toString();
        try(var s=new Store(file,DATE)) {
            s.ingest("a",page(row,empty),false);
            s.ingest("a",page(booked),false);
            assertTrue(s.view("a").people().getFirst().get("deprioritised").asBoolean());
        }
        try(var s=new Store(file,DATE)) {
            var p=s.view("a").people().getFirst();
            assertEquals("2026-12-15",p.get("next_appointment_date").asText());
            assertTrue(Store.eligible(p));
        }
    }

    @Test void reschedulingAndCancellationUseEventTime() throws Exception {
        var booked=row.deepCopy().put("event_at","2026-12-08T00:00:00Z").put("next_appointment_date","2026-12-15");
        var moved=row.deepCopy().put("event_at","2026-12-09T00:00:00Z").put("appointment_status","rescheduled")
            .put("next_appointment_date","2026-12-26");
        store.ingest("a",page(moved,booked),false);
        var p=store.view("a").people().getFirst();
        assertEquals("2026-12-26",p.get("next_appointment_date").asText());
        assertFalse(p.get("deprioritised").asBoolean());
        var cancelled=row.deepCopy().put("event_at","2026-12-10T00:00:00Z").put("appointment_status","cancelled");
        store.ingest("a",page(row,cancelled),false);
        assertTrue(store.view("a").people().getFirst().get("next_appointment_date").isNull());
    }

    @Test void bookingTieAndIndependentSources() throws Exception {
        var cancelled=row.deepCopy().put("appointment_status","canceled");
        var booked=row.deepCopy().put("next_appointment_date","2026-12-11");
        store.ingest("a",page(cancelled,booked),false);
        assertTrue(store.view("a").people().getFirst().get("deprioritised").asBoolean());
        store.ingest("b",page(booked).put("source_id","ehr").put("snapshot_date","2026-12-09"),false);
        store.ingest("b",page(cancelled),false);
        assertTrue(store.view("b").people().getFirst().get("deprioritised").asBoolean());
        assertEquals(1,store.ingest("b",page(row.put("appointment_status","unknown")),false).rejected());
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
        return MockMvcBuilders.standaloneSetup(new MemberController(store,CLOCK)).addFilters(new AccessFilter(keys)).build();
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
        var invalid=ehr.deepCopy().put("deceased_date","invalid");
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

    @Test void managerConflictIsReviewableAndResolvesOnlyWithNewerEvidence() throws Exception {
        row.put("event_at","2026-12-10T12:00:00Z");
        other.put("event_at","2026-12-10T07:00:00-05:00").put("care_manager","Example B");
        store.ingest("a",page(other,row),false);
        store.ingest("b",page(row,other),false);
        for (String tenant:java.util.List.of("a","b")) {
            var p=store.view(tenant).people().getFirst();
            assertTrue(p.get("care_manager").isNull());
            assertEquals(2,p.get("care_manager_candidates").size());
            assertFalse(Store.eligible(p));
            assertEquals(1,store.status(tenant).get("care_manager_conflicts").asInt());
        }
        var mvc=api();
        for (String manager:java.util.List.of("Example A","Example B")) {
            mvc.perform(post("/v1/priority").header("Authorization",TOKEN).contentType("application/json")
                .content(JSON.createObjectNode().put("care_manager",manager).toString()))
                .andExpect(jsonPath("$.total").value(0));
        }
        mvc.perform(post("/v1/search").header("Authorization",TOKEN).contentType("application/json")
            .content("{\"care_manager_conflict\":true}")).andExpect(jsonPath("$.total").value(1));
        store.ingest("a",page(row.deepCopy().put("event_at","2026-12-10T12:00:00.000000001Z")),false);
        var resolved=store.view("a").people().getFirst();
        assertEquals("Example A",resolved.get("care_manager").asText());
        assertTrue(Store.eligible(resolved));
        assertFalse(resolved.get("care_manager_conflict").asBoolean());
    }

    @Test void submillisecondEventsAndContactsOrderByInstant() throws Exception {
        row.put("event_at","2026-12-11T00:00:00.000100Z")
            .put("last_contact_at","2026-12-10T00:00:00.123Z").put("last_contact_outcome","wrong_number");
        other.put("event_at","2026-12-10T19:00:00.000900-05:00").put("care_manager","Example B")
            .put("last_contact_at","2026-12-10T00:00:00.123000001Z").put("last_contact_outcome","reached");
        other.putArray("open_gaps");
        store.ingest("a",page(other,row),false);
        var p=store.view("a").people().getFirst();
        assertEquals("2026-12-11T00:00:00.000900Z",p.get("event_at").asText());
        assertEquals("reached",p.get("last_contact_outcome").asText());
        assertTrue(p.get("open_gaps").isEmpty());
        assertEquals("wrong_number",p.at("/reasons/0").asText());
        assertEquals(1,store.ingest("a",page(other.put("event_at","2026-12-11T00:00:00.000900000Z")),false).duplicates());
    }

    @Test void mixedPrecisionAppointmentsAndManagerFormatting() throws Exception {
        row.put("event_at","2026-12-10T12:00:00.111Z").put("next_appointment_date","2026-12-14");
        other.put("event_at","2026-12-10T12:00:00.111000Z").put("care_manager"," example a ");
        store.ingest("a",page(row,other),false);
        assertTrue(Store.eligible(store.view("a").people().getFirst()));
        store.ingest("a",page(other.put("event_at","2026-12-10T12:00:00.111000001Z")
            .put("appointment_status","cancelled")),false);
        assertFalse(store.view("a").people().getFirst().get("deprioritised").asBoolean());
    }

    @Test void auditIsTenantScopedAndReplaySafeAcrossRestart(@TempDir Path dir) throws Exception {
        String file=dir.resolve("audit.sqlite").toString();
        String id;
        try (var s=new Store(file,DATE)) {
            s.ingest("a",page(row),false);
            id=s.view("a").people().getFirst().get("id").asText();
            other.put("care_manager","Example B");
            s.ingest("a",page(other),false);
            s.ingest("a",page(row,other),false);
            assertEquals(2,s.history("a",id,50,0).get("data").size());
        }
        try (var s=new Store(file,DATE)) {
            var latest=s.history("a",id,1,0);
            assertTrue(latest.get("has_more").asBoolean());
            assertEquals("updated",latest.at("/data/0/action").asText());
            assertEquals(2,latest.at("/data/0/decision/latest_assignments").size());
            assertEquals("care_manager_conflict",latest.at("/data/0/decision/reasons/0").asText());
            assertEquals(2,s.history("a",id,50,0).get("data").size());
            assertTrue(s.history("b",id,50,0).get("data").isEmpty());
        }
    }

    @Test void auditShowsSafetyHoldsWithoutContactDetails() throws Exception {
        store.ingest("a",page(row),false);
        var id=store.view("a").people().getFirst().get("id").asText();
        var bad=row.deepCopy().put("deceased_date","bad");
        store.ingest("a",page(bad),false);
        store.ingest("a",page(bad),false);
        var mvc=api();
        String body=JSON.createObjectNode().put("id",id).toString();
        mvc.perform(post("/v1/audit").contentType("application/json").content(body)).andExpect(status().isUnauthorized());
        mvc.perform(post("/v1/audit").header("Authorization",TOKEN).contentType("application/json").content(body))
            .andExpect(jsonPath("$.data.length()").value(2))
            .andExpect(jsonPath("$.data[0].decision.reasons[0]").value("safety_review"))
            .andExpect(jsonPath("$.data[0].decision.phone").doesNotExist());
    }

    @Test void auditWriteFailureRollsBackIngestAndCachedView(@TempDir Path dir) throws Exception {
        String file=dir.resolve("fault.sqlite").toString();
        try(var s=new Store(file,DATE);
            var connection=java.sql.DriverManager.getConnection("jdbc:sqlite:"+file);
            var sql=connection.createStatement()) {
            s.ingest("a",page(row),false);
            sql.execute("CREATE TRIGGER audit_error BEFORE INSERT ON merge_audit BEGIN SELECT RAISE(ABORT,'test'); END");
            assertThrows(java.sql.SQLException.class,()->s.ingest("a",page(other),false));
            assertEquals(1,s.view("a").events());
            sql.execute("DROP TRIGGER audit_error");
            assertEquals(1,s.ingest("a",page(other),false).inserted());
        }
    }

    ObjectNode full(String batch,int number,int total,ObjectNode... rows){
        return page(rows).put("mode","full").put("import_id",batch).put("page",number).put("total_pages",total);
    }

    @Test void interruptedRefreshResumesAcrossRestartAndReplay(@TempDir Path dir)throws Exception {
        String file=dir.resolve("refresh.sqlite").toString();
        var second=other.deepCopy().put("phone","2025550199");
        var third=row.deepCopy().put("phone","2025550111").put("member_key","SYN-M-003");
        var last=full("batch",2,2,third);
        try(var s=new Store(file,DATE)){
            s.ingest("a",page(row,second,third).put("snapshot_date","2026-12-09"),false);
            assertEquals("pending",s.ingest("a",last,false).state());
            assertEquals(1,s.ingest("a",last,false).pages_received());
            assertEquals(0,s.status("a").get("missing_from_refresh").asInt());
        }
        try(var s=new Store(file,DATE)){
            assertEquals("complete",s.ingest("a",full("batch",1,2,row),false).state());
            assertEquals(1,s.status("a").get("missing_from_refresh").asInt());
            assertFalse(Store.eligible(s.view("a").aliases().get("SYN-M-002")));
            assertEquals(0,s.ingest("a",last,false).inserted());
            assertEquals("superseded",s.ingest("a",full("older",1,1,second).put("snapshot_date","2026-12-10"),false).state());
            assertEquals(1,s.status("a").get("missing_from_refresh").asInt());
            s.ingest("a",page(second.put("event_at","2026-12-11T01:00:00Z")),false);
            assertEquals(0,s.status("a").get("missing_from_refresh").asInt());
        }
    }

    @Test void blockedRefreshCannotReconcileButRetainsSafety()throws Exception {
        other.put("phone","2025550112");
        store.ingest("a",page(row,other),false);
        ((ObjectNode)row.get("contact_prefs")).put("do_not_contact",true);
        var dirty=full("bad",1,1,row,JSON.createObjectNode());
        assertEquals("blocked",store.ingest("a",dirty,false).state());
        assertEquals(0,store.status("a").get("missing_from_refresh").asInt());
        assertFalse(Store.eligible(store.view("a").aliases().get("SYN-M-001")));
        assertThrows(ImportLedger.Conflict.class,()->store.ingest("a",full("bad",1,1,other),false));
        assertEquals("conflict",store.imports("a",1,0).at("/data/0/state").asText());
        assertEquals(3,store.view("a").events());
        assertThrows(IllegalArgumentException.class,()->store.ingest("a",full("empty",1,1),false));
        assertThrows(IllegalArgumentException.class,()->store.ingest("a",full("claims",1,1,row),true));
    }

    @Test void refreshTrackingIsScopedAndTransactional()throws Exception {
        other.put("phone","2025550112");
        store.ingest("a",page(row).put("source_id","ehr"),false);
        store.ingest("b",page(row),false);
        var mvc=api();
        mvc.perform(post("/v1/ingest/members").header("Authorization",TOKEN).header("X-Refresh-Id","r1")
            .contentType("application/json").content(page(other).put("page",1).put("total_pages",1).toString()))
            .andExpect(status().isOk()).andExpect(jsonPath("$.state").value("complete"));
        assertEquals(0,store.status("a").get("missing_from_refresh").asInt());
        assertEquals(0,store.status("b").get("missing_from_refresh").asInt());
        mvc.perform(post("/v1/imports").header("Authorization",TOKEN).contentType("application/json")
            .content("{\"limit\":1}")).andExpect(jsonPath("$.data[0].import_id").value("r1"))
            .andExpect(jsonPath("$.data[0].inserted").value(1)).andExpect(jsonPath("$.has_more").value(true));
        assertEquals(1,store.imports("b",10,0).get("data").size());
        mvc.perform(post("/v1/imports").contentType("application/json").content("{}")).andExpect(status().isUnauthorized());
    }

    @Test void conflictingFullPageHoldsExistingAliasesEvenAfterRestart(@TempDir Path dir)throws Exception {
        var path=dir.resolve("conflict.sqlite").toString();
        try(var s=new Store(path,DATE)){
            s.ingest("a",full("run",1,1,row,other),false);
            assertTrue(Store.eligible(s.view("a").people().getFirst()));
            ((ObjectNode)row.get("contact_prefs")).put("do_not_contact",true);
            row.put("care_manager","Do not apply");
            for(int i=0;i<2;i++)
                assertThrows(ImportLedger.Conflict.class,()->s.ingest("a",full("run",1,1,row,other),false));
            assertEquals(1,s.status("a").get("quarantined").asInt());
            assertEquals(2,s.view("a").events());
        }
        try(var s=new Store(path,DATE)){
            var p=s.view("a").aliases().get("SYN-M-002");
            assertFalse(Store.eligible(p));
            assertEquals("Example A",p.get("care_manager").asText());
            assertTrue(p.get("safety_review").asBoolean());
        }
    }

    @Test void incompleteAndBlockedPagesCannotRestoreMembershipOrChangeGaps(@TempDir Path dir)throws Exception {
        String path=dir.resolve("staged.sqlite").toString();
        other.put("phone","2025550112");
        var update=row.deepCopy().put("care_manager","Unconfirmed");
        try(var s=new Store(path,DATE)){
            s.ingest("a",page(row).put("snapshot_date","2026-12-09"),false);
            s.ingest("a",full("old",1,1,other).put("snapshot_date","2026-12-10"),false);
            assertEquals("pending",s.ingest("a",full("new",1,2,update),false).state());
            assertEquals(1,s.status("a").get("missing_from_refresh").asInt());
        }
        try(var s=new Store(path,DATE)){
            assertEquals("blocked",s.ingest("a",full("new",2,2,JSON.createObjectNode()),false).state());
            var p=s.view("a").aliases().get("SYN-M-001");
            assertFalse(Store.eligible(p));
            assertEquals("Example A",p.get("care_manager").asText());
            // An independent incremental observation can confirm the same previously staged digest.
            assertEquals(1,s.ingest("a",page(update),false).duplicates());
            assertTrue(Store.eligible(s.view("a").aliases().get("SYN-M-001")));
        }
    }

    @Test void repeatedOrOverlappingPagesNeverAdvanceHead()throws Exception {
        other.put("phone","2025550112");
        var third=row.deepCopy().put("member_key","SYN-M-003").put("phone","2025550113");
        store.ingest("a",page(row),false);
        for(String batch:java.util.List.of("duplicate","overlap")){
            var first=full(batch,1,2,other,third);
            assertEquals("pending",store.ingest("a",first,false).state());
            assertEquals("pending",store.ingest("a",full(batch,1,2,third,other),false).state());
            var second=full(batch,2,2,third,batch.equals("duplicate")?other:row);
            assertEquals("duplicate_page",store.ingest("a",second,false).state());
            assertEquals("duplicate_page",store.ingest("a",first,false).state());
            assertEquals(1,store.view("a").people().size());
            assertEquals(0,store.status("a").get("missing_from_refresh").asInt());
        }
        assertEquals("blocked",store.ingest("a",full("within",1,1,other,other),false).state());
        assertEquals("complete",store.ingest("a",full("fixed",1,1,other,third),false).state());
        assertEquals(3,store.view("a").people().size());
        assertEquals(1,store.status("a").get("missing_from_refresh").asInt());
    }

    @Test void conflictingOutcomesAndVoicemailCannotClearWrongNumber()throws Exception {
        row.put("last_contact_outcome","wrong_number");
        other.put("last_contact_at","2026-11-30T19:00:00-05:00").put("last_contact_outcome","voicemail");
        store.ingest("a",page(row,other),false);
        store.ingest("b",page(other,row),false);
        for(String tenant:java.util.List.of("a","b")){
            var p=store.view(tenant).people().getFirst();
            assertEquals("wrong_number",p.get("last_contact_outcome").asText());
            assertFalse(Store.eligible(p));
        }
        other.put("last_contact_at","2026-12-05T12:00:00Z");
        store.ingest("a",page(other),false);
        assertFalse(Store.eligible(store.view("a").people().getFirst()));
        store.ingest("a",page(other.put("phone_verified_at","2026-12-01T00:00:00Z")),false);
        assertFalse(Store.eligible(store.view("a").people().getFirst()));
        store.ingest("a",page(other.put("phone_verified_at","2026-12-06T00:00:00Z")),false);
        assertTrue(Store.eligible(store.view("a").people().getFirst()));
        ((ObjectNode)row.get("contact_prefs")).put("do_not_contact",true);
        store.ingest("a",page(row),false);
        assertFalse(Store.eligible(store.view("a").people().getFirst()));
    }

    @Test void replayUpgradesLegacyFutureContactWithoutAddingEvents(@TempDir Path dir)throws Exception {
        String file=dir.resolve("legacy-phone.sqlite").toString();
        row.put("last_contact_at","2026-12-12T01:00:00Z");
        try(var s=new Store(file,DATE)){
            s.ingest("a",page(row),false);
            assertTrue(Store.eligible(s.view("a").people().getFirst()));
            row.put("last_contact_outcome","wrong_number");
            assertEquals(1,s.ingest("a",page(row),false).duplicates());
            assertFalse(Store.eligible(s.view("a").people().getFirst()));
        }
        try(var s=new Store(file,DATE)){
            assertEquals(1,s.view("a").events());
            assertFalse(Store.eligible(s.view("a").people().getFirst()));
        }
    }

    @Test void invalidAndFutureWrongNumbersRemainOnHold()throws Exception {
        for(String time:java.util.List.of("bad","2026-12-11T23:00:00-06:00","")){
            var r=row.deepCopy().put("last_contact_outcome","Wrong Number").put("last_contact_at",time);
            if(time.isEmpty())r.remove("last_contact_at");
            store.ingest("a",page(r),false);
            var p=store.view("a").people().getFirst();
            assertFalse(Store.eligible(p));
            assertEquals(365,p.get("staleness_days").asInt());
            assertTrue(p.get("last_contact_at").isNull());
        }
    }

    @Test void placeholderPhonesNeverLinkAliasesOrEnterPriority()throws Exception {
        for(String phone:java.util.List.of("0000000000","1111111111","1234567890","invalid2025550101","2222222222")){
            store.ingest(phone,page(row.put("phone",phone),other.put("phone",phone)),false);
            assertEquals(2,store.view(phone).people().size());
            assertEquals(0,store.status(phone).get("actionable").asInt());
        }
        store.ingest("valid",page(row.put("phone","+1 (202) 555-0101"),other.put("phone","2025550101")),false);
        assertEquals(1,store.status("valid").get("actionable").asInt());
    }

    @Test void snapshotInstantAndCompetingManagersRequireReview()throws Exception {
        var first=full("original",1,1,row).put("snapshot_at","2026-12-11T10:00:00-05:00");
        store.ingest("a",first,false);
        var second=full("competing",1,1,other.put("care_manager","Other")).put("snapshot_at","2026-12-11T15:00:00Z");
        assertEquals("cutoff_conflict",store.ingest("a",second,false).state());
        var p=store.view("a").people().getFirst();
        assertEquals("2026-12-11T15:00:00.000Z",p.get("event_at").asText());
        assertTrue(p.get("care_manager").isNull());
        assertTrue(p.get("care_manager_conflict").asBoolean());
        assertFalse(Store.eligible(p));
        store.ingest("b",second,false);
        store.ingest("b",first,false);
        assertEquals(p.deepCopy().without("id"),store.view("b").people().getFirst().deepCopy().without("id"));
    }

    @Test void pendingAliasCannotLeakIntoLookupOrBypassConsent()throws Exception {
        store.ingest("a",page(row),false);
        ((ObjectNode)other.get("contact_prefs")).put("do_not_contact",true);
        store.ingest("a",full("two",2,2,other).put("source_id","ehr"),false);
        var view=store.view("a");
        assertFalse(view.aliases().containsKey("SYN-M-002"));
        assertFalse(Store.eligible(view.aliases().get("SYN-M-001")));
        assertTrue(view.people().getFirst().at("/contact_prefs/do_not_contact").asBoolean());
        assertEquals(1,view.scoped().size());
        store.ingest("a",full("two",1,2,row).put("source_id","ehr"),false);
        assertEquals(3,store.view("a").scoped().size());
        assertFalse(Store.eligible(store.view("a").aliases().get("SYN-M-002")));
    }

    @Test void stagedSourceKeyCannotRouteToAnotherFeed()throws Exception {
        store.ingest("a",page(row),false);
        store.ingest("a",full("two",1,2,row.deepCopy().put("phone","2025550119"))
            .put("source_id","ehr"),false);
        assertTrue(store.view("a").ambiguous().contains("SYN-M-001"));
        assertNull(store.view("a").aliases().get("SYN-M-001"));
        assertNotNull(store.view("a").scoped().get(new Merge.Alias("veridian","SYN-M-001")));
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

    @Test void dailyRankingRefreshesWithoutChangingLegacyOrKeepingOldConsent() throws Exception {
        other.put("phone","2025550199").put("last_contact_at","2026-12-07T00:00:00Z")
            .withArray("open_gaps").add("COL-E");
        store.ingest("a",page(row,other),false);
        var controller=new MemberController(store,java.time.Clock.offset(CLOCK,java.time.Duration.ofDays(1)));
        var mvc=MockMvcBuilders.standaloneSetup(controller).addFilters(new AccessFilter(
            JSON.createObjectNode().put("a","a".repeat(32)).toString())).build();
        var req=post("/v1/today-20").header("Authorization",TOKEN).contentType("application/json")
            .content("{\"care_manager\":\"Example A\"}");
        mvc.perform(req).andExpect(jsonPath("$.as_of").value("2026-12-12"))
            .andExpect(jsonPath("$.data[0].today_score").value(49.5));
        // High risk × one gap × 11 days beats high risk × two gaps × 5 days.
        mvc.perform(req).andExpect(jsonPath("$.data[0].score").value(33))
            .andExpect(jsonPath("$.data[1].score").value(30))
            .andExpect(jsonPath("$.data[1].today_score").value(45.0));
        controller.yearEndBoost=false;
        mvc.perform(req).andExpect(jsonPath("$.data[0].today_score").value(33.0))
            .andExpect(jsonPath("$.data[1].today_score").value(30.0));
        controller.yearEndBoost=true;
        assertEquals(30,store.view("a").people().getFirst().get("score").asInt());
        ((ObjectNode)other.get("contact_prefs")).put("do_not_contact",true);
        store.ingest("a",page(other),false);
        mvc.perform(req).andExpect(jsonPath("$.total").value(1))
            .andExpect(jsonPath("$.data[0].today_score").value(49.5));
    }

    @Test void today20MultipliesOnlyNewScoresInFinal29Days() throws Exception {
        assertFalse(MemberController.yearEndWindow(LocalDate.parse("2026-12-01")));
        assertTrue(MemberController.yearEndWindow(LocalDate.parse("2026-12-02")));
        assertTrue(MemberController.yearEndWindow(LocalDate.parse("2028-12-31")));
        assertFalse(MemberController.yearEndWindow(LocalDate.parse("2027-01-01")));
        other.put("phone","2025550199").put("risk_level","Low").withArray("open_gaps").add("COL-E");
        store.ingest("a",page(row,other),false);
        var controller=new MemberController(store,CLOCK);
        var mvc=MockMvcBuilders.standaloneSetup(controller)
            .addFilters(new AccessFilter(JSON.createObjectNode().put("a","a".repeat(32)).toString())).build();
        var body="{\"care_manager\":\"Example A\"}";
        var original=post("/v1/priority").header("Authorization",TOKEN).contentType("application/json").content(body);
        var today=post("/v1/today-20").header("Authorization",TOKEN).contentType("application/json").content(body);
        var before=mvc.perform(original).andExpect(jsonPath("$.data[0].score").value(30))
            .andReturn().getResponse().getContentAsString();
        mvc.perform(today).andExpect(status().isOk()).andExpect(jsonPath("$.total").value(2))
            .andExpect(jsonPath("$.data[0].score").value(30)).andExpect(jsonPath("$.data[0].today_score").value(45.0))
            .andExpect(jsonPath("$.data[1].today_score").value(30.0));
        controller.yearEndBoost=false;
        mvc.perform(today).andExpect(jsonPath("$.data[0].today_score").value(30.0));
        assertEquals(before,mvc.perform(original).andReturn().getResponse().getContentAsString());
    }

    @Test void coverageSplitsEligibleMembersOnceAndSharesTheSameCap() throws Exception {
        var controller=new MemberController(store,CLOCK);
        var config="""
            {"a":{"away":"Away","first":"One","second":"Two","start":"2026-12-11","end":"2026-12-11"}}
            """;
        controller.configureCoverage(config);
        var mvc=MockMvcBuilders.standaloneSetup(controller).addFilters(new AccessFilter(
            JSON.createObjectNode().put("a","a".repeat(32)).toString())).build();
        for(int i=0;i<44;i++){
            var p=row.deepCopy().put("member_key","SYN-M-"+(200+i)).put("phone","20255501"+(10+i))
                .put("care_manager",i<6?"Away":i<25?"One":"Two").put("risk_level",i<6?"High":"Low");
            if(i==5)p.put("deceased_date","2026-12-01");
            store.ingest("a",page(p),false);
        }
        var ids=new java.util.HashSet<String>();
        int covered=0;
        for(String manager:java.util.List.of("One","Two","Away")){
            var output=mvc.perform(post("/v1/today-20").header("Authorization",TOKEN).contentType("application/json")
                .content(JSON.createObjectNode().put("care_manager",manager).toString()))
                .andExpect(jsonPath("$.total").value(manager.equals("Away")?0:20))
                .andReturn().getResponse().getContentAsByteArray();
            for(var p:JSON.readTree(output).get("data")){
                assertTrue(ids.add(p.get("id").asText()));
                if(p.get("care_manager").asText().equals("Away"))covered++;
            }
        }
        assertEquals(5,covered);
        var body=JSON.createObjectNode().put("care_manager","Away").toString();
        mvc.perform(post("/v1/priority").header("Authorization",TOKEN).contentType("application/json").content(body))
            .andExpect(jsonPath("$.total").value(5));
        controller.configureCoverage(config.replace("2026-12-11","2026-12-10"));
        mvc.perform(post("/v1/today-20").header("Authorization",TOKEN).contentType("application/json").content(body))
            .andExpect(jsonPath("$.total").value(5));
    }

    @Test void today20CapsAfterSafetyTenantManagerAndBookingRules() throws Exception {
        for(int i=0;i<26;i++){
            var p=row.deepCopy().put("member_key","SYN-M-"+(100+i)).put("phone","20255501"+(10+i));
            if(i<5)p.put("risk_level","Very High");
            if(i==0)p.put("deceased_date","2026-12-01");
            if(i==1)((ObjectNode)p.get("contact_prefs")).put("do_not_contact",true);
            if(i==2)p.put("next_appointment_date","2026-12-25");
            if(i==3)p.put("care_manager","Other");
            if(i==4)p.putArray("open_gaps");
            store.ingest("a",page(p),false);
        }
        var mvc=api();
        var body="{\"care_manager\":\" example A \"}";
        var route="/v1/today-20";
        mvc.perform(post(route).header("Authorization",TOKEN).contentType("application/json").content(body))
            .andExpect(jsonPath("$.data.length()").value(20))
            .andExpect(jsonPath("$.data[0].score").value(30))
            .andExpect(jsonPath("$.data[19].deprioritised").value(false));
        mvc.perform(post(route).header("Authorization","Bearer "+"b".repeat(32)).contentType("application/json").content(body))
            .andExpect(jsonPath("$.total").value(0));
        mvc.perform(post(route).contentType("application/json").content(body)).andExpect(status().isUnauthorized());
        mvc.perform(post(route).header("Authorization",TOKEN).contentType("application/json").content("{}"))
            .andExpect(status().is(422));
    }

    @Test void duplicateConsentOrTrailingDocumentRejectsWholeRequest() throws Exception {
        var body=page(row).toString();
        var mvc=api();
        for(String input:java.util.List.of(body+" {}",body.replace("\"do_not_contact\":false",
                "\"do_not_contact\":true,\"do_not_contact\":false"))){
            mvc.perform(post("/v1/ingest/members").header("Authorization",TOKEN)
                .contentType("application/json").content(input)).andExpect(status().is(422));
        }
        assertEquals(0,store.view("a").events());
    }

    @Test void reusedKeyCannotMixClinicalHistoriesOrResolveBySource() throws Exception {
        var different=row.deepCopy().put("last_name","Different").put("phone","2025550199");
        different.putArray("open_gaps").add("COL-E");
        row.put("deceased_date","2026-12-01");
        store.ingest("a",page(row,different),false);
        var v=store.view("a");
        assertEquals(2,v.people().size());
        assertTrue(v.people().stream().noneMatch(Store::eligible));
        assertTrue(v.scoped().isEmpty());
        for(var person:v.people()){
            assertEquals(person.get("last_name").asText().equals("Example"),person.hasNonNull("deceased_date"));
            assertSame(person,v.aliases().get(person.get("id").asText()));
        }
        for(String src:java.util.List.of("",",\"source_id\":\"veridian\""))
            api().perform(post("/v1/lookup").header("Authorization",TOKEN).contentType("application/json")
                .content("{\"id\":\"SYN-M-001\""+src+"}")).andExpect(status().isConflict());
    }

    @Test void rejectedNewAliasRestrictsCandidateAcrossRestartWithoutLinking(@TempDir Path dir)throws Exception {
        String file=dir.resolve("holds.sqlite").toString();
        try(var s=new Store(file,DATE)){
            s.ingest("a",full("first",1,1,row),false);
            ((ObjectNode)other.get("contact_prefs")).put("do_not_contact",true);
            assertThrows(ImportLedger.Conflict.class,()->s.ingest("a",full("first",1,1,other),false));
            s.ingest("b",page(other.deepCopy().put("risk_level","bad").put("source_id","ehr")),false);
            s.ingest("b",page(row),false);
            s.ingest("c",page(row),false);
            s.ingest("d",page(row),false);
            s.ingest("d",page(row.deepCopy().put("member_key","SYN-M-009")
                .put("deceased_date","2026-12-01").put("risk_level","bad")),false);
        }
        try(var s=new Store(file,DATE)){
            for(String t:java.util.List.of("a","b","d")){
                var p=s.view(t).people().getFirst();
                assertFalse(Store.eligible(p));
                assertTrue(p.path("safety_review").asBoolean());
                assertEquals(1,p.get("aliases").size());
            }
            assertTrue(Store.eligible(s.view("c").people().getFirst()));
        }
    }

    @Test void historicalRefreshAndReplacementKeyConvergeInEitherOrder()throws Exception {
        row.put("next_appointment_date","2026-12-15");
        ((ObjectNode)row.get("contact_prefs")).put("phone",false);
        var old=full("old",1,1,row).put("snapshot_date","2026-12-10");
        var latest=full("new",1,1,other);
        store.ingest("a",old,false);
        store.ingest("a",latest,false);
        store.ingest("b",latest,false);
        assertEquals("superseded",store.ingest("b",old,false).state());
        var p=store.view("a").people().getFirst();
        assertTrue(Store.eligible(p));
        assertTrue(p.get("deprioritised").asBoolean());
        assertEquals(p.deepCopy().without("id"),store.view("b").people().getFirst().deepCopy().without("id"));
        assertEquals(0,store.ingest("b",old,false).inserted());
    }

    @Test void competingRostersRequireAgreementUntilLaterCutoff()throws Exception {
        var first=full("first",1,1,row).put("snapshot_date","2026-12-10");
        var second=full("second",1,1,other.put("phone","2025550198")).put("snapshot_date","2026-12-10");
        store.ingest("a",first,false);
        store.ingest("a",second,false);
        assertEquals(2,store.status("a").get("missing_from_refresh").asInt());
        assertEquals("cutoff_conflict",store.ingest("a",first,false).state());
        store.ingest("a",full("later",1,1,row,other),false);
        assertEquals(2,store.status("a").get("actionable").asInt());
    }
}
