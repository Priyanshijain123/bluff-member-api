package org.bluff;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.net.InetSocketAddress;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;

class LoaderTest {
    @Test void lostResponseReusesOriginalPageAndPersistentFailureStopsAtFive(@TempDir Path dir)throws Exception {
        var page=dir.resolve("members_page_1.json");
        Files.writeString(page,"{\"page\":1}");
        Files.writeString(dir.resolve("recent_claims.json"),"{\"data\":[]}");
        var members=Collections.synchronizedList(new ArrayList<String>());
        var claims=new java.util.concurrent.atomic.AtomicInteger();
        var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/v1/ingest/members",exchange->{
            try(exchange){
                members.add(exchange.getRequestHeaders().getFirst("X-Refresh-Id")+":"+
                    new String(exchange.getRequestBody().readAllBytes()));
                if(members.size()==1){
                    Files.writeString(page,"{\"page\":2}");
                    return; // Simulate loss after the server received the original bytes.
                }
                exchange.getResponseHeaders().add("X-Import-State","complete");
                exchange.sendResponseHeaders(200,-1);
            }
        });
        server.createContext("/v1/ingest/claims",exchange->{
            try(exchange){
                exchange.getRequestBody().readAllBytes();
                claims.incrementAndGet();
                exchange.sendResponseHeaders(503,-1);
            }
        });
        server.start();
        try {
            var process=new ProcessBuilder(Path.of(System.getProperty("java.home"),"bin","java").toString(),
                "Load.java",dir.toString(),"--full","batch1").redirectErrorStream(true);
            process.environment().put("API_KEY","local-test");
            process.environment().put("API_URL","http://127.0.0.1:"+server.getAddress().getPort());
            var child=process.start();
            try {
                assertTrue(child.waitFor(40,TimeUnit.SECONDS));
                String out=new String(child.getInputStream().readAllBytes());
                assertNotEquals(0,child.exitValue());
                assertEquals(List.of("batch1:{\"page\":1}","batch1:{\"page\":1}"),members,out);
                assertEquals(5,claims.get(),out);
                assertTrue(out.contains("\"event\":\"retry_exhausted\""),out);
                assertTrue(out.contains("\"reason\":\"http_503\""),out);
                assertFalse(out.contains("local-test"));
            } finally {child.destroyForcibly();}
        } finally {server.stop(0);}
    }

    @Test void retriesTransientResponsesWithSameBytesButStopsOnValidation(@TempDir Path dir)throws Exception {
        var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        var requests=Collections.synchronizedList(new ArrayList<String>());
        int[] codes={429,503,200,422};
        server.createContext("/",exchange->{
            requests.add(new String(exchange.getRequestBody().readAllBytes()));
            if(requests.size()==1)exchange.getResponseHeaders().add("Retry-After","1");
            exchange.sendResponseHeaders(codes[Math.min(requests.size()-1,3)],-1);
            exchange.close();
        });
        server.start();
        try{
            Files.writeString(dir.resolve("members_page_1.json"),"{}");
            Files.writeString(dir.resolve("members_page_2.json"),"{\"data\":[]}");
            var process=new ProcessBuilder(Path.of(System.getProperty("java.home"),"bin","java").toString(),
                "Load.java",dir.toString()).redirectErrorStream(true);
            process.environment().put("API_KEY","local-test");
            process.environment().put("API_URL","http://127.0.0.1:"+server.getAddress().getPort());
            var child=process.start();
            try {
                assertTrue(child.waitFor(40,TimeUnit.SECONDS));
                String out=new String(child.getInputStream().readAllBytes());
                assertNotEquals(0,child.exitValue());
                assertTrue(out.contains("\"delay_ms\":1000"),out);
                assertEquals(List.of("{}","{}","{}","{\"data\":[]}"),requests,out);
                assertFalse(out.contains("local-test"));
            }finally{child.destroyForcibly();}
        }finally{server.stop(0);}
    }
}
