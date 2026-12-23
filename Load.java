import java.io.IOException;
import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;

/** java Load.java <export-directory-or-file> [--full batch-id] [--replay] */
public class Load {
    static final int MAX_ATTEMPTS=5;
    static final Set<Integer> TRANSIENT=Set.of(408,425,429,500,502,503,504);

    static long delay(int attempt,String header) throws IOException {
        long jitter=ThreadLocalRandom.current().nextLong(250L << attempt,500L << attempt);
        if(header==null)return jitter;
        long seconds;
        try {
            seconds=Long.parseLong(header.trim());
        } catch(NumberFormatException ex) {
            try {
                Instant date=ZonedDateTime.parse(header,DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
                seconds=Duration.between(Instant.now(),date).getSeconds()+1;
            } catch(DateTimeException badDate){return jitter;}
        }
        if(seconds>120)throw new IOException("Retry-After exceeds automatic wait budget. Resume later.");
        return Math.max(jitter,Math.max(0,seconds)*1000);
    }

    // Five total attempts per page. A lost response may follow a successful commit,
    // so every attempt reuses the same buffered request and refresh identifier.
    static HttpResponse<Void> sendWithRetry(HttpClient client,HttpRequest request)throws InterruptedException,IOException {
        for(int attempt=0;attempt<MAX_ATTEMPTS;attempt++){
            String retryAfter=null;
            String reason;
            try {
                var response=client.send(request,HttpResponse.BodyHandlers.discarding());
                int status=response.statusCode();
                if(!TRANSIENT.contains(status))return response;
                reason="http_"+status;
                retryAfter=response.headers().firstValue("Retry-After").orElse(null);
            } catch(javax.net.ssl.SSLHandshakeException e){
                throw new IOException("TLS handshake failed");
            } catch(IOException e){
                reason=e instanceof HttpTimeoutException ? "timeout" : "transport";
            }
            if(attempt+1==MAX_ATTEMPTS){
                System.err.printf("{\"event\":\"retry_exhausted\",\"reason\":\"%s\",\"attempts\":%d}%n",reason,MAX_ATTEMPTS);
                throw new IOException("Retry limit reached. Resume with the same inputs.");
            }
            long wait=delay(attempt,retryAfter);
            System.err.printf("{\"event\":\"retry\",\"reason\":\"%s\",\"attempt\":%d,\"delay_ms\":%d}%n",reason,attempt+2,wait);
            Thread.sleep(wait);
        }
        throw new IllegalStateException();
    }

    public static void main(String[] args)throws Exception {
        var base=URI.create(System.getenv().getOrDefault("API_URL","http://127.0.0.1:8080"));
        String key=System.getenv("API_KEY"),batch=null;
        if(args.length==0 || key==null || !("https".equals(base.getScheme()) ||
                ("http".equals(base.getScheme()) && "127.0.0.1".equals(base.getHost()))))
            throw new IllegalArgumentException("Supply export path, API_KEY and trusted API_URL");
        boolean replay=false;
        for(int i=1;i<args.length;i++){
            if(args[i].equals("--replay"))replay=true;
            else if(args[i].equals("--full") && ++i<args.length && args[i].matches("[A-Za-z0-9_-]{1,80}"))batch=args[i];
            else throw new IllegalArgumentException("Use [--full batch-id] [--replay]");
        }
        var path=Path.of(args[0]);
        var files=new ArrayList<Path>();
        if(Files.isDirectory(path)){
            try(var paths=Files.list(path)){
                paths.filter(f->f.getFileName().toString().matches("members_page_[0-9]+\\.json")).sorted().forEach(files::add);
            }
            var claims=path.resolve("recent_claims.json");
            if(Files.isRegularFile(claims))files.add(claims);
        }else files.add(path);
        if(files.isEmpty())throw new IOException("No export pages found");
        boolean rejected=false,pending=false;
        try(var client=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()){
            for(int i=0;i<(replay?2:1);i++){
                for(var file:i==0?files:files.reversed()){
                    String route=file.getFileName().toString().equals("recent_claims.json")?"claims":"members";
                    if(Files.size(file)>2097152)throw new IOException("Page exceeds 2 MiB");
                    var builder=HttpRequest.newBuilder(base.resolve("/v1/ingest/"+route))
                        .header("Authorization","Bearer "+key).header("Content-Type","application/json")
                        .timeout(Duration.ofSeconds(60));
                    if(batch!=null && route.equals("members"))builder.header("X-Refresh-Id",batch);
                    // Capture bytes once so retries cannot pick up a modified file.
                    var response=sendWithRetry(client,builder.POST(HttpRequest.BodyPublishers.ofByteArray(Files.readAllBytes(file))).build());
                    int status=response.statusCode();
                    if(route.equals("members") && batch!=null){
                        String state=response.headers().firstValue("X-Import-State").orElse("");
                        pending=state.equals("pending");
                        if(!pending && !state.equals("complete"))rejected=true;
                    }
                    System.out.printf("{\"event\":\"import\",\"kind\":\"%s\",\"status\":%d}%n",route,status);
                    if(status==207 || status==422 || status==409)rejected=true;
                    else if(status!=200)throw new IOException("Import failed, HTTP "+status);
                }
            }
        }
        if(rejected)throw new IllegalStateException("Review import history and safety alerts before outreach");
        if(pending)throw new IllegalStateException("Full refresh incomplete. Resume missing pages with the same import ID");
    }
}
