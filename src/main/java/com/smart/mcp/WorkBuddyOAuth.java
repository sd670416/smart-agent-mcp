package com.smart.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.core.type.TypeReference;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.util.UriComponentsBuilder;

@RestController
@ConditionalOnProperty(name = {"workbuddy.oauth.enabled", "workbuddy.business-enabled"}, havingValue = "true")
final class WorkBuddyOAuth {
    private final WorkBuddyAuthorizationCodes codes = new WorkBuddyAuthorizationCodes(Clock.systemUTC());
    private final Map<String, String> clients = new ConcurrentHashMap<>();
    private final Map<String, Pending> pending = new ConcurrentHashMap<>();
    private final Map<String, Session> sessions = new ConcurrentHashMap<>();
    private final String issuer;
    private final String webOrigin;
    private final SmartAiChatClient upstream;
    private final ObjectMapper mapper;
    private final Path registrations;

    WorkBuddyOAuth(@Value("${workbuddy.oauth.issuer}") String issuer,
            @Value("${workbuddy.oauth.web-origin}") String webOrigin, SmartAiChatClient upstream,
            ObjectMapper mapper, @Value("${workbuddy.task-directory}") String directory) throws IOException {
        this.issuer = issuer.replaceFirst("/+$", "");
        this.webOrigin = webOrigin;
        this.upstream = upstream;
        this.mapper = mapper;
        Path oauthDirectory = Files.createDirectories(Path.of(directory).resolve("oauth"));
        this.registrations = oauthDirectory.resolve("clients.json");
        if (Files.exists(registrations)) {
            Map<String, String> saved = mapper.readValue(registrations.toFile(), new TypeReference<>() {});
            clients.putAll(saved);
        }
    }

    @GetMapping({"/.well-known/oauth-protected-resource/mcp", "/.well-known/oauth-protected-resource"})
    Map<String, Object> resource() {
        return Map.of("resource", issuer + "/mcp", "authorization_servers", new String[]{issuer});
    }

    @GetMapping({"/.well-known/oauth-authorization-server", "/.well-known/oauth-authorization-server/ai"})
    Map<String, Object> metadata() {
        return Map.of("issuer", issuer, "authorization_endpoint", issuer + "/oauth/authorize",
                "token_endpoint", issuer + "/oauth/token", "registration_endpoint", issuer + "/oauth/register",
                "response_types_supported", new String[]{"code"}, "grant_types_supported", new String[]{"authorization_code"},
                "token_endpoint_auth_methods_supported", new String[]{"none"},
                "code_challenge_methods_supported", new String[]{"S256"});
    }

    @PostMapping("/oauth/register")
    synchronized ResponseEntity<?> register(@RequestBody JsonNode metadata) throws IOException {
        JsonNode redirects = metadata.path("redirect_uris");
        if (!redirects.isArray() || redirects.size() != 1 || !redirects.get(0).isTextual()) {
            return error("invalid_redirect_uri");
        }
        String redirect = redirects.get(0).asText();
        try {
            URI uri = URI.create(redirect);
            if (!"workbuddy".equals(uri.getScheme()) || uri.getHost() == null || uri.getUserInfo() != null
                    || uri.getRawFragment() != null || uri.getRawQuery() != null || redirect.length() > 512) {
                return error("invalid_redirect_uri");
            }
        } catch (IllegalArgumentException malformed) {
            return error("invalid_redirect_uri");
        }
        if (clients.size() >= 4096) return ResponseEntity.status(429).build();
        String client = UUID.randomUUID().toString();
        Map<String, String> updated = new java.util.HashMap<>(clients);
        updated.put(client, redirect);
        Path temp = Files.createTempFile(registrations.getParent(), "clients-", ".tmp");
        try {
            mapper.writeValue(temp.toFile(), updated);
            Files.move(temp, registrations, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp);
        }
        clients.put(client, redirect);
        return ResponseEntity.status(201).body(Map.of("client_id", client, "redirect_uris", redirects,
                "token_endpoint_auth_method", "none", "grant_types", new String[]{"authorization_code"},
                "response_types", new String[]{"code"}));
    }

    @GetMapping("/oauth/authorize")
    synchronized ResponseEntity<?> authorize(@RequestParam("client_id") String client,
            @RequestParam("redirect_uri") String redirect, @RequestParam("response_type") String responseType,
            @RequestParam("state") String state, @RequestParam("code_challenge") String challenge,
            @RequestParam("code_challenge_method") String method) {
        String registeredRedirect = clients.get(client);
        if (registeredRedirect == null) {
            return ResponseEntity.badRequest().cacheControl(CacheControl.noStore()).body(Map.of(
                    "error", "invalid_client",
                    "error_description", "Register this MCP connection again in WorkBuddy."));
        }
        if (!redirect.equals(registeredRedirect) || !"code".equals(responseType) || !"S256".equals(method)
                || !challenge.matches("[A-Za-z0-9_-]{43}") || state.isBlank() || state.length() > 512) {
            return error("invalid_request");
        }
        Instant now = Instant.now();
        pending.values().removeIf(request -> !request.expires().isAfter(now));
        if (pending.size() >= 4096) return ResponseEntity.status(429).build();
        String id = UUID.randomUUID().toString();
        pending.put(id, new Pending(client, redirect, challenge, state, now.plusSeconds(300)));
        return ResponseEntity.status(302).cacheControl(CacheControl.noStore())
                .location(URI.create(webOrigin + "/#/workbuddy-authorize?request=" + id)).build();
    }

    @CrossOrigin(origins = "${workbuddy.oauth.web-origin}", allowedHeaders = {"Authorization", "Tenant-Id", "Identity-Id"})
    @RequestMapping(value = "/oauth/consent", method = {RequestMethod.GET, RequestMethod.POST})
    ResponseEntity<?> consent(jakarta.servlet.http.HttpServletRequest request,
            @RequestParam(value = "request", required = false) String id) {
        boolean preview = "GET".equals(request.getMethod());
        String origin = request.getHeader("Origin");
        if (!webOrigin.equals(origin) && !(preview && origin == null)) {
            return ResponseEntity.status(403).build();
        }
        var response = ResponseEntity.ok().cacheControl(CacheControl.noStore());
        Pending grant = id == null ? null : pending.get(id);
        if (grant == null || !grant.expires().isAfter(Instant.now())) return response.body(Map.of("error", "expired_request"));
        String bearer = request.getHeader("Authorization");
        String tenant = request.getHeader("Tenant-Id");
        String identity = request.getHeader("Identity-Id");
        if (bearer == null || !bearer.startsWith("Bearer ") || tenant == null || identity == null) {
            return response.body(Map.of("error", "login_required"));
        }
        var credential = new WorkBuddyToolsConfiguration.Credential(bearer.substring(7), tenant, identity);
        JsonNode account;
        try {
            account = upstream.authorizationIdentity(credential);
        } catch (RestClientResponseException rejected) {
            return response.body(Map.of("error", rejected.getStatusCode().value() == 401 ? "login_required" : "access_denied"));
        }
        if (account == null) throw new ResponseStatusException(HttpStatus.BAD_GATEWAY);
        if (preview) return response.body(account);
        Instant now = Instant.now();
        sessions.values().removeIf(session -> !session.expires().isAfter(now));
        if (sessions.size() >= 4096 || !grant.expires().isAfter(now) || !pending.remove(id, grant)) {
            return response.body(Map.of("error", "expired_request"));
        }
        String session = UUID.randomUUID().toString();
        String code = codes.issue(grant.client(), grant.redirect(), grant.challenge(), session);
        sessions.put(session, new Session(credential, now.plusSeconds(120), false));
        String callbackQuery = UriComponentsBuilder.newInstance()
                .queryParam("code", "{code}").queryParam("state", "{state}").encode()
                .buildAndExpand(code, grant.state()).toUriString();
        return response.body(Map.of("callback", grant.redirect() + callbackQuery));
    }

    @PostMapping(value = "/oauth/token", consumes = MediaType.APPLICATION_FORM_URLENCODED_VALUE)
    ResponseEntity<?> token(@RequestParam("grant_type") String type, @RequestParam("client_id") String client,
            @RequestParam("redirect_uri") String redirect, @RequestParam("code") String code,
            @RequestParam("code_verifier") String verifier) {
        if (!"authorization_code".equals(type)) return error("unsupported_grant_type");
        String session = codes.redeem(code, client, redirect, verifier).orElse(null);
        Session approved = session == null ? null : sessions.remove(session);
        if (approved == null || !approved.expires().isAfter(Instant.now())) return error("invalid_grant");
        String token = UUID.randomUUID().toString();
        sessions.put(token, new Session(approved.credential(), Instant.now().plusSeconds(900), true));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(Map.of("access_token", token, "token_type", "Bearer", "expires_in", 900));
    }

    WorkBuddyToolsConfiguration.Credential credential(String authorization) {
        if (authorization == null || !authorization.startsWith("Bearer ")) return null;
        Session session = sessions.get(authorization.substring(7));
        return session != null && session.active() && session.expires().isAfter(Instant.now()) ? session.credential() : null;
    }

    String challenge() {
        return "Bearer resource_metadata=\"" + issuer + "/.well-known/oauth-protected-resource/mcp\"";
    }

    private ResponseEntity<?> error(String error) {
        return ResponseEntity.badRequest().cacheControl(CacheControl.noStore()).body(Map.of("error", error));
    }

    private record Pending(String client, String redirect, String challenge, String state, Instant expires) {}
    private record Session(WorkBuddyToolsConfiguration.Credential credential, Instant expires, boolean active) {}
}
