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
        assertEquals(p,store.view("b").people().getFirst());
        assertEquals(2,p.get("aliases").size());
        assertTrue(p.get("open_gaps").isEmpty());
        assertEquals("[\"opt_out\",\"deceased\"]",p.get("reasons").toString());
        assertFalse(p.get("can_contact").asBoolean());
    }

    @Test void tiedConflictingGaps() throws Exception {
        other.putArray("open_gaps");
        store.ingest("a",page(other,row),false);
        store.ingest("b",page(row,other),false);
        assertEquals(store.view("a").people(),store.view("b").people());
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

    @Test void atomicRejectionAndRestart(@TempDir Path dir) throws Exception {
        String file=dir.resolve("db.sqlite").toString();
        try(var s=new Store(file,DATE)) {
            assertThrows(Store.InvalidRows.class,()->s.ingest("a",page(row,JSON.createObjectNode()),false));
            assertEquals(0,s.view("a").events());
            s.ingest("a",page(row,other),false);
        }
        try(var s=new Store(file,DATE)) {
            assertEquals(0,s.ingest("a",page(other,row),false).get("inserted"));
            assertEquals(1,s.view("a").people().size());
        }
    }

    @Test void informationalClaims() throws Exception {
        var claim=JSON.createObjectNode().put("member_key","SYN-M-001").put("code","AWV")
            .put("service_date","2026-11-01").put("received_date","2026-11-02");
        store.ingest("a",page(row),false);
        assertEquals(1,store.ingest("a",page(claim,claim),true).get("inserted"));
        assertEquals(1,store.status("a").get("claims").asInt());
        assertEquals(1,store.view("a").people().getFirst().get("open_gaps").size());
    }

    @Test void restContract() throws Exception {
        String keys=JSON.createObjectNode().put("a","a".repeat(32)).put("b","b".repeat(32)).toString();
        MockMvc mvc=MockMvcBuilders.standaloneSetup(new MemberController(store)).addFilters(new AccessFilter(keys)).build();
        mvc.perform(get("/health")).andExpect(status().isOk());
        mvc.perform(get("/ready")).andExpect(status().isOk());
        mvc.perform(get("/status")).andExpect(status().isUnauthorized());
        mvc.perform(post("/v1/ingest/members").header("Authorization",TOKEN).contentType("application/json")
            .content(page(row,other).toString())).andExpect(jsonPath("$.inserted").value(2));
        mvc.perform(post("/v1/lookup").header("Authorization","Bearer "+"b".repeat(32)).contentType("application/json")
            .content("{\"id\":\"SYN-M-002\"}")).andExpect(status().isNotFound());
        mvc.perform(post("/v1/lookup").header("Authorization",TOKEN).contentType("application/json")
            .content("{\"id\":\"SYN-M-002\"}")).andExpect(jsonPath("$.id").value("SYN-M-001"));
        mvc.perform(post("/v1/priority").header("Authorization",TOKEN).contentType("application/json")
            .content("{}")).andExpect(status().is(422));
        mvc.perform(post("/v1/priority").header("Authorization",TOKEN).contentType("application/json")
            .content("{\"care_manager\":\"Example A\"}")).andExpect(jsonPath("$.total").value(1));
    }
}
