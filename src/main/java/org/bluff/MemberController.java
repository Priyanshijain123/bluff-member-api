package org.bluff;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.time.LocalDate;
import java.time.Clock;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.*;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import static org.bluff.Events.*;

@RestController
public class MemberController {
    private final Store store;
    @org.springframework.beans.factory.annotation.Value("${TODAY20_YEAR_END_BOOST:true}")
    boolean yearEndBoost=true;
    @org.springframework.beans.factory.annotation.Value("${TODAY20_MULTI_GAP:false}")
    boolean multiGap;
    private final Clock clock;
    private record Coverage(String away,String first,String second,LocalDate start,LocalDate end,int firstPercent) {
        boolean active(LocalDate day) { return !day.isBefore(start) && !day.isAfter(end); }
        String caller(String goldenId) {
            long bucket=Long.parseLong(goldenId.substring("SYN-G-".length(),"SYN-G-".length()+8),16)%100;
            return bucket<firstPercent ? first : second;
        }
    }
    private Map<String,Coverage> coverage=Map.of();

    @org.springframework.beans.factory.annotation.Autowired
    void configureCoverage(@org.springframework.beans.factory.annotation.Value("${TODAY20_COVERAGE:}") String config)
            throws IOException {
        if(config.isBlank()) { coverage=Map.of(); return; }
        var tenants=JSON.readTree(config);
        check(tenants.isObject());
        var rules=new HashMap<String,Coverage>();
        tenants.fields().forEachRemaining(entry->{
            var rule=entry.getValue();
            String away=filter(rule,"away"),first=filter(rule,"first"),second=filter(rule,"second");
            int share=rule.path("first_percent").asInt(50);
            check(!rule.has("first_percent") || rule.get("first_percent").isInt() && share>0 && share<100);
            check(rule.size()==(rule.has("first_percent")?6:5) && !away.isBlank() && !first.isBlank() && !second.isBlank()
                && !away.equals(first) && !away.equals(second) && !first.equals(second));
            LocalDate start=LocalDate.parse(text(rule,"start")),end=LocalDate.parse(text(rule,"end"));
            check(!end.isBefore(start));
            rules.put(entry.getKey(),new Coverage(away,first,second,start,end,share));
        });
        coverage=Map.copyOf(rules);
    }
    @org.springframework.beans.factory.annotation.Autowired
    public MemberController(Store store) { this(store,Clock.system(ZoneId.of("America/New_York"))); }
    MemberController(Store store,Clock clock) { this.store=store; this.clock=clock; }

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
        if (source!=null && view.reused().contains(new Merge.Alias(source,id)) ||
            source==null && view.reused().stream().anyMatch(a -> a.member_key().equals(id)))
            return ResponseEntity.status(409).body(Map.of("error","identity_review_required"));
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

    static boolean yearEndWindow(LocalDate day) {
        return ChronoUnit.DAYS.between(day,LocalDate.of(day.getYear(),12,31))<30;
    }

    private double todayScore(ObjectNode p,boolean boost) {
        double base=p.get("score").asLong();
        if(!boost) return base;
        int gaps=p.get("open_gaps").size();
        return 1.5 * (multiGap ? base + (base/gaps)*(gaps-1) : base);
    }

    @PostMapping(value="/v1/today-20",consumes="application/json")
    public Object today20(@RequestAttribute String tenant,HttpServletRequest request) throws Exception {
        var body=body(request);
        String manager=filter(body,"care_manager");
        check(!manager.isEmpty() && body.size()==1);
        var day=LocalDate.now(clock);
        boolean boost=yearEndBoost && yearEndWindow(day);
        var rule=coverage.get(tenant);
        boolean active=rule!=null && rule.active(day);
        var panel=new ArrayList<ObjectNode>();
        for(var p:store.dailyView(tenant,day).people()){
            if(!Store.eligible(p) || !p.hasNonNull("care_manager")) continue;
            String owner=norm(p.get("care_manager").asText());
            String caller=active && rule.away().equals(owner) ? rule.caller(p.get("id").asText()) : owner;
            if(manager.equals(caller)) panel.add(p);
        }
        var order=Comparator.comparing((ObjectNode p)->p.get("deprioritised").asBoolean())
            .thenComparingDouble(p->-todayScore(p,boost))
            .thenComparing(p->p.get("id").asText());
        var data=panel.stream().sorted(order).limit(20)
            .map(p->p.deepCopy().put("today_score",todayScore(p,boost))).toList();
        return Map.of("as_of",day.toString(),"year_end_boost",boost,"multi_gap_bonus",boost && multiGap,
            "total",data.size(),"data",data);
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
