import java.net.URI;
import java.net.http.*;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

/** Run with java Load.java /path/to/exports. Requires API_KEY. */
public class Load {
    public static void main(String[] args) throws Exception {
        var base=URI.create(System.getenv().getOrDefault("API_URL","http://127.0.0.1:8080"));
        String key=System.getenv("API_KEY");
        if (args.length!=1 || key==null || !("https".equals(base.getScheme()) ||
            ("http".equals(base.getScheme()) && "127.0.0.1".equals(base.getHost()))))
            throw new IllegalArgumentException("Supply export directory, API_KEY and trusted API_URL");
        var files=List.of("members_page_1","members_page_2","members_page_3","recent_claims");
        boolean rejected=false;
        try (var client=HttpClient.newHttpClient()) {
            for (var pass:List.of(files,files.reversed())) {
                for (var file:pass) {
                    String route=file.equals("recent_claims") ? "claims" : "members";
                    var request=HttpRequest.newBuilder(base.resolve("/v1/ingest/"+route))
                        .header("Authorization","Bearer "+key).header("Content-Type","application/json")
                        .timeout(Duration.ofSeconds(60))
                        .POST(HttpRequest.BodyPublishers.ofFile(Path.of(args[0],file+".json"))).build();
                    var response=client.send(request,HttpResponse.BodyHandlers.ofString());
                    if (response.statusCode()==207 || response.statusCode()==422) rejected=true;
                    else if (response.statusCode()!=200) throw new IllegalStateException(file+" HTTP "+response.statusCode());
                    System.out.println(file+" "+response.body());
                }
            }
        }
        if (rejected) throw new IllegalStateException("Review rejected row indexes and safety alerts before outreach");
    }
}
