package org.bluff;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.time.LocalDate;
import java.util.*;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import static org.bluff.Events.*;

@RestController
public class MemberController {
    private final Store store;
    @org.springframework.beans.factory.annotation.Value("${TODAY20_BOOST:true}")
    boolean boostEnabled=true;
    public MemberController(Store store) { this.store=store; }

    @GetMapping("/health")
    public Object health() { return Map.of("healthy",true); }

    @GetMapping("/ready")
    public Object ready() throws Exception { return Map.of("ready",store.ready()); }

    @GetMapping("/status")
    public Object status(@RequestAttribute String tenant) throws Exception { return store.status(tenant); }

    @GetMapping(value="/metrics",produces="text/plain")
    public String metrics(@RequestAttribute String tenant) throws Exception {
        var out=new StringBuilder();
        store.status(tenant).fields().forEachRemaining(e -> {
            if (e.getValue().isNumber()) out.append("bluff_").append(e.getKey()).append(" ").append(e.getValue()).append("\n");
        });
        return out.toString();
    }

    private static class TooLarge extends RuntimeException {}
    private static JsonNode body(HttpServletRequest request) {
        try {
            int max=2*1024*1024;
            byte[] bytes=request.getInputStream().readNBytes(max+1);
            if (bytes.length>max) throw new TooLarge();
            var b=JSON.readTree(bytes);
            check(b!=null && b.isObject());
            return b;
        } catch (IOException e) { throw new IllegalArgumentException(); }
    }

    @PostMapping(value="/v1/ingest/{kind:members|claims}",consumes="application/json")
    public Object ingest(@RequestAttribute String tenant,@PathVariable String kind,HttpServletRequest request)
            throws Exception {
        var page=body(request);
        String batch=request.getHeader("X-Refresh-Id");
        if(batch!=null){
            check(!page.has("mode") && !page.has("import_id"));
            ((ObjectNode)page).put("mode","full").put("import_id",batch);
        }
        var result=store.ingest(tenant,page,kind.equals("claims"));
        int status=result.rejected()==0 ? 200 : (result.inserted()+result.duplicates()>0 ? 207 : 422);
        if(status==200 && Set.of("blocked","cutoff_conflict","duplicate_page").contains(result.state())) status=207;
        return ResponseEntity.status(status).header("X-Import-State",result.state()).body(result);
    }

    @PostMapping(value="/v1/imports",consumes="application/json")
    public Object imports(@RequestAttribute String tenant,HttpServletRequest request) throws Exception {
        var b=body(request);
        for(String key:List.of("limit","offset")) check(!b.has(key)||b.get(key).isInt());
        int limit=b.path("limit").asInt(50),offset=b.path("offset").asInt(0);
        check(limit>=1 && limit<=100 && offset>=0);
        return store.imports(tenant,limit,offset);
    }

    @PostMapping(value="/v1/lookup",consumes="application/json")
    public ResponseEntity<?> lookup(@RequestAttribute String tenant,HttpServletRequest request) throws Exception {
        var b=body(request);
        String id=b.path("id").asText();
        String source=source(b,null);
        var view=store.view(tenant);
        if (source==null && view.ambiguous().contains(id))
            return ResponseEntity.status(409).body(Map.of("error","source_id_required"));
        var p=source==null ? view.aliases().get(id) : view.scoped().get(new Merge.Alias(source,id));
        return p==null ? ResponseEntity.status(404).body(Map.of("error","missing")) : ResponseEntity.ok(p);
    }

    @PostMapping(value="/v1/audit",consumes="application/json")
    public Object history(@RequestAttribute String tenant,HttpServletRequest request) throws Exception {
        var b=body(request);
        String id=b.path("id").asText();
        check(id.matches("SYN-G-[0-9a-f]{64}"));
        for (String k:List.of("limit","offset")) check(!b.has(k)||b.get(k).isInt());
        int limit=b.path("limit").asInt(50),offset=b.path("offset").asInt(0);
        check(limit>=1 && limit<=100 && offset>=0);
        return store.history(tenant,id,limit,offset);
    }

    private static String filter(JsonNode b,String name) {
        check(!b.has(name) || b.get(name).isTextual());
        String value=b.path(name).asText("");
        check(value.length()<=150);
        return norm(value);
    }

    private static boolean matches(ObjectNode p,String term) {
        if (term.isEmpty()) return true;
        var s=new StringJoiner(" ");
        for (String k:List.of("first_name","last_name","phone","id")) s.add(p.get(k).asText());
        for (var id:p.get("aliases")) s.add(id.asText());
        return norm(s.toString()).contains(term);
    }

    static boolean yearEnd(LocalDate date) {
        return date.lengthOfYear()-date.getDayOfYear()<30;
    }

    private static long todayScore(ObjectNode p,boolean boost) {
        long base=p.get("score").asLong();
        int gaps=p.get("open_gaps").size();
        // One extra unit per additional gap rewards calls that can close several gaps.
        return boost ? base + (base/gaps)*(gaps-1) : base;
    }

    @PostMapping(value="/v1/today20",consumes="application/json")
    public Object today20(@RequestAttribute String tenant,HttpServletRequest request) throws Exception {
        var b=body(request);
        String manager=filter(b,"care_manager");
        check(!manager.isEmpty() && b.size()==1);
        var date=store.asOf();
        boolean boost=boostEnabled && yearEnd(date);
        var order=Comparator.comparing((ObjectNode p) -> p.get("deprioritised").asBoolean())
            .thenComparingLong(p -> -todayScore(p,boost))
            .thenComparing(p -> p.get("id").asText());
        var data=store.view(tenant).people().stream()
            .filter(Store::eligible)
            .filter(p -> p.hasNonNull("care_manager") && manager.equals(norm(p.get("care_manager").asText())))
            .sorted(order).limit(20)
            .map(p -> p.deepCopy().put("today_score",todayScore(p,boost))).toList();
        return Map.of("as_of",date.toString(),"boost_active",boost,"total",data.size(),"data",data);
    }

    @PostMapping(value="/v1/{mode:search|priority}",consumes="application/json")
    public Object search(@RequestAttribute String tenant,@PathVariable String mode,HttpServletRequest request)
            throws Exception {
        var b=body(request);
        boolean priority=mode.equals("priority");
        String manager=filter(b,"care_manager"),term=filter(b,"q");
        check(!priority || !manager.isEmpty());
        check(!b.has("care_manager_conflict") || b.get("care_manager_conflict").isBoolean());
        for (String k:List.of("limit","offset")) check(!b.has(k)||b.get(k).isInt());
        int limit=b.path("limit").asInt(50),offset=b.path("offset").asInt(0);
        check(limit>=1 && limit<=100 && offset>=0);
        var result=new ArrayList<ObjectNode>();
        int total=0;
        for (var p:store.view(tenant).people()) {
            if (priority && !Store.eligible(p)) continue;
            if (b.has("care_manager_conflict") && !b.get("care_manager_conflict").equals(p.get("care_manager_conflict"))) continue;
            if (!manager.isEmpty() && (!p.hasNonNull("care_manager") || !norm(p.get("care_manager").asText()).equals(manager))) continue;
            if (matches(p,term) && total++>=offset && result.size()<limit) result.add(p);
        }
        return Map.of("total",total,"data",result);
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<?> failure(Exception e) {
        if (e instanceof ImportLedger.Conflict) return ResponseEntity.status(409).body(Map.of("error","refresh_page_conflict"));
        if (e instanceof TooLarge) return ResponseEntity.status(413).body(Map.of("error","page_too_large"));
        if (e instanceof IllegalArgumentException) return ResponseEntity.status(422).body(Map.of("error","invalid_request"));
        return ResponseEntity.status(503).body(Map.of("error","unavailable"));
    }
}
