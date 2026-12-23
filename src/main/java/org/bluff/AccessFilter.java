package org.bluff;

import jakarta.servlet.*;
import jakarta.servlet.http.*;
import java.io.IOException;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import static org.bluff.Events.*;

@Component
final class AccessFilter extends OncePerRequestFilter {
    private final Map<String,String> tenants=new HashMap<>();

    AccessFilter(@Value("${TENANT_KEYS}") String config) throws IOException {
        var keys=JSON.readTree(config);
        check(keys.isObject() && !keys.isEmpty());
        keys.fields().forEachRemaining(entry -> {
            String key=entry.getValue().asText();
            check(entry.getValue().isTextual() && key.length()>=32 && !entry.getKey().isBlank());
            check(tenants.putIfAbsent(hash(key),entry.getKey())==null);
        });
    }

    protected void doFilterInternal(HttpServletRequest req,HttpServletResponse res,FilterChain chain)
            throws ServletException,IOException {
        res.setHeader("Cache-Control","no-store");
        res.setHeader("X-Content-Type-Options","nosniff");
        try {
            if (req.getQueryString()!=null) { res.setStatus(400); return; }
            if (!Set.of("/health","/ready").contains(req.getRequestURI())) {
                String auth=req.getHeader("Authorization");
                String tenant=auth!=null && auth.startsWith("Bearer ") ? tenants.get(hash(auth.substring(7))) : null;
                if (tenant==null) {
                    res.setStatus(401);
                    res.setContentType("application/json");
                    res.getWriter().write("{\"error\":\"unauthorized\"}");
                    return;
                }
                req.setAttribute("tenant",tenant);
            }
            chain.doFilter(req,res);
        } finally {
            System.out.printf("{\"time\":\"%s\",\"event\":\"http\",\"status\":%d}%n", java.time.Instant.now(),res.getStatus());
        }
    }
}
