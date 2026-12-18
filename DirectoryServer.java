import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;

/**
 * Reference directory server for bedrock-on-java friend worlds.
 *
 * Endpoints:
 *   GET    /health
 *   GET    /
 *   PUT    /hosts/{uuid}
 *   DELETE /hosts/{uuid}
 *   POST   /hosts/query
 *
 * Auth: headers X-MC-Username and X-MC-Server-Id (session challenge from the
 * mod via Minecraft joinServer), verified with Mojang hasJoined.
 * --dev-auth is only for local tests: accepts X-MC-Server-Id: dev:{uuid}
 * and allows probing private addresses.
 */
public final class DirectoryServer {
   private static final long TTL_MS = 90_000L;
   private static final long SESSION_REPLAY_MS = 120_000L;
   private static final int MAX_BODY = 32 * 1024;

   private final Map<UUID, Host> hosts = new ConcurrentHashMap<>();
   private final Map<String, Long> usedSessions = new ConcurrentHashMap<>();
   private final boolean devAuth;
   private final HttpClient http = HttpClient.newBuilder()
      .connectTimeout(Duration.ofSeconds(4))
      .followRedirects(HttpClient.Redirect.NORMAL)
      .build();

   private record Host(UUID hostId, String hostName, String worldName, String address, int port,
                       Set<UUID> friendIds, boolean reachable, long updatedAt) {
   }

   private DirectoryServer(boolean devAuth) {
      this.devAuth = devAuth;
   }

   public static void main(String[] args) throws Exception {
      int port = 8080;
      String envPort = System.getenv("PORT");
      if (envPort != null && !envPort.isBlank()) {
         port = Integer.parseInt(envPort.trim());
      }
      boolean dev = false;
      for (int i = 0; i < args.length; i++) {
         if ("--dev-auth".equals(args[i])) {
            dev = true;
         } else if ("--port".equals(args[i]) && i + 1 < args.length) {
            port = Integer.parseInt(args[++i]);
         }
      }
      DirectoryServer server = new DirectoryServer(dev);
      server.start(port);
   }

   private void start(int port) throws IOException {
      HttpServer server = HttpServer.create(new InetSocketAddress("0.0.0.0", port), 0);
      server.createContext("/", this::handle);
      server.setExecutor(Executors.newFixedThreadPool(8));
      server.start();
      System.out.println("Friend worlds directory listening on 0.0.0.0:" + port + (this.devAuth ? " (dev-auth)" : ""));
   }

   private void handle(HttpExchange exchange) throws IOException {
      try {
         String path = exchange.getRequestURI().getPath();
         String method = exchange.getRequestMethod();
         if ("/health".equals(path)) {
            if (!"GET".equals(method)) {
               send(exchange, 405, "{\"error\":\"method\"}");
               return;
            }
            send(exchange, 200, "{\"ok\":true}");
            return;
         }
         if ("/".equals(path)) {
            if (!"GET".equals(method)) {
               send(exchange, 405, "{\"error\":\"method\"}");
               return;
            }
            send(exchange, 200, "{\"ok\":true,\"service\":\"bedrock-friend-worlds-directory\"}");
            return;
         }
         if ("/hosts/query".equals(path)) {
            if (!"POST".equals(method)) {
               send(exchange, 405, "{\"error\":\"method\"}");
               return;
            }
            this.handleQuery(exchange);
            return;
         }
         if (path.startsWith("/hosts/")) {
            UUID id;
            try {
               id = UUID.fromString(path.substring("/hosts/".length()));
            } catch (IllegalArgumentException e) {
               send(exchange, 400, "{\"error\":\"bad uuid\"}");
               return;
            }
            if ("PUT".equals(method)) {
               this.handlePut(exchange, id);
            } else if ("DELETE".equals(method)) {
               this.handleDelete(exchange, id);
            } else {
               send(exchange, 405, "{\"error\":\"method\"}");
            }
            return;
         }
         send(exchange, 404, "{\"error\":\"not found\"}");
      } catch (PayloadTooLarge e) {
         send(exchange, 413, "{\"error\":\"body too large\"}");
      } catch (Throwable t) {
         System.out.println("Request failed: " + t);
         try {
            send(exchange, 500, "{\"error\":\"internal\"}");
         } catch (Throwable ignored) {
         }
      }
   }

   private void handlePut(HttpExchange exchange, UUID hostId) throws IOException {
      UUID auth = this.authenticate(exchange);
      if (auth == null) {
         send(exchange, 401, "{\"error\":\"unauthorized\"}");
         return;
      }
      if (!hostId.equals(auth)) {
         send(exchange, 403, "{\"error\":\"forbidden\"}");
         return;
      }
      Map<?, ?> map;
      try {
         Object parsed = Json.parse(readBody(exchange));
         if (!(parsed instanceof Map<?, ?>)) {
            send(exchange, 400, "{\"error\":\"bad body\"}");
            return;
         }
         map = (Map<?, ?>)parsed;
      } catch (PayloadTooLarge e) {
         throw e;
      } catch (Throwable t) {
         send(exchange, 400, "{\"error\":\"bad json\"}");
         return;
      }
      String hostName = clean(str(map.get("hostName")), 100);
      String worldName = clean(str(map.get("worldName")), 100);
      String address = clean(str(map.get("address")), 100);
      int port = intValue(map.get("port"), -1);
      if (hostName.isEmpty()) {
         hostName = "Friend";
      }
      if (worldName.isEmpty()) {
         worldName = "LAN World";
      }
      if (address.isEmpty() || address.contains(" ") || port < 1 || port > 65535) {
         send(exchange, 400, "{\"error\":\"bad address\"}");
         return;
      }
      Set<UUID> friends = new HashSet<>();
      Object friendObj = map.get("friendIds");
      if (friendObj instanceof List<?> list) {
         if (list.size() > 2000) {
            send(exchange, 400, "{\"error\":\"too many friends\"}");
            return;
         }
         for (Object item : list) {
            if (!(item instanceof String s)) {
               send(exchange, 400, "{\"error\":\"bad friend id\"}");
               return;
            }
            try {
               friends.add(UUID.fromString(s));
            } catch (IllegalArgumentException e) {
               send(exchange, 400, "{\"error\":\"bad friend id\"}");
               return;
            }
         }
      }
      boolean reachable = this.probe(address, port);
      long now = System.currentTimeMillis();
      this.hosts.put(hostId, new Host(hostId, hostName, worldName, address, port, Set.copyOf(friends), reachable, now));
      this.cleanup(now);
      System.out.println("PUT " + hostId + " " + address + ":" + port + " reachable=" + reachable + " friends=" + friends.size());
      send(exchange, 200, "{\"reachable\":" + reachable + "}");
   }

   private void handleDelete(HttpExchange exchange, UUID hostId) throws IOException {
      UUID auth = this.authenticate(exchange);
      if (auth == null) {
         send(exchange, 401, "{\"error\":\"unauthorized\"}");
         return;
      }
      if (!hostId.equals(auth)) {
         send(exchange, 403, "{\"error\":\"forbidden\"}");
         return;
      }
      this.hosts.remove(hostId);
      System.out.println("DELETE " + hostId);
      exchange.sendResponseHeaders(204, -1);
      exchange.close();
   }

   private void handleQuery(HttpExchange exchange) throws IOException {
      UUID auth = this.authenticate(exchange);
      if (auth == null) {
         send(exchange, 401, "{\"error\":\"unauthorized\"}");
         return;
      }
      Set<UUID> requesterFriends = new HashSet<>();
      try {
         Object parsed = Json.parse(readBody(exchange));
         if (parsed instanceof Map<?, ?> map && map.get("friendIds") instanceof List<?> list) {
            if (list.size() > 2000) {
               send(exchange, 400, "{\"error\":\"too many friends\"}");
               return;
            }
            for (Object item : list) {
               if (item instanceof String s) {
                  try {
                     requesterFriends.add(UUID.fromString(s));
                  } catch (IllegalArgumentException ignored) {
                  }
               }
            }
         }
      } catch (PayloadTooLarge e) {
         throw e;
      } catch (Throwable t) {
         send(exchange, 400, "{\"error\":\"bad json\"}");
         return;
      }
      long now = System.currentTimeMillis();
      this.cleanup(now);
      StringBuilder out = new StringBuilder("[");
      boolean first = true;
      for (Host host : this.hosts.values()) {
         if (now - host.updatedAt() > TTL_MS || !host.reachable()) {
            continue;
         }
         if (!host.friendIds().contains(auth) || !requesterFriends.contains(host.hostId())) {
            continue;
         }
         if (!first) {
            out.append(',');
         }
         first = false;
         out.append("{\"hostId\":\"").append(host.hostId()).append("\",\"hostName\":\"")
            .append(Json.escape(host.hostName())).append("\",\"worldName\":\"")
            .append(Json.escape(host.worldName())).append("\",\"address\":\"")
            .append(Json.escape(host.address())).append("\",\"port\":")
            .append(host.port()).append(",\"reachable\":true}");
      }
      out.append(']');
      send(exchange, 200, out.toString());
   }

   private synchronized UUID authenticate(HttpExchange exchange) {
      String username = exchange.getRequestHeaders().getFirst("X-MC-Username");
      String serverId = exchange.getRequestHeaders().getFirst("X-MC-Server-Id");
      if (username == null || serverId == null || username.isBlank() || serverId.isBlank()) {
         return null;
      }
      username = username.trim();
      serverId = serverId.trim();
      if (username.length() > 32 || serverId.length() > 64) {
         return null;
      }
      if (this.devAuth && serverId.startsWith("dev:")) {
         try {
            return UUID.fromString(serverId.substring(4).trim());
         } catch (IllegalArgumentException e) {
            return null;
         }
      }
      long now = System.currentTimeMillis();
      Long used = this.usedSessions.get(serverId);
      if (used != null && used > now) {
         return null;
      }
      UUID id = this.verifyMojang(username, serverId);
      if (id == null) {
         return null;
      }
      this.usedSessions.put(serverId, now + SESSION_REPLAY_MS);
      return id;
   }

   private UUID verifyMojang(String username, String serverId) {
      try {
         String url = "https://sessionserver.mojang.com/session/minecraft/hasJoined?username="
            + URLEncoder.encode(username, StandardCharsets.UTF_8)
            + "&serverId=" + URLEncoder.encode(serverId, StandardCharsets.UTF_8);
         HttpRequest request = HttpRequest.newBuilder(URI.create(url))
            .timeout(Duration.ofSeconds(4))
            .GET()
            .build();
         HttpResponse<String> response = this.http.send(request, HttpResponse.BodyHandlers.ofString());
         if (response.statusCode() != 200) {
            return null;
         }
         Object parsed = Json.parse(response.body());
         if (!(parsed instanceof Map<?, ?> map)) {
            return null;
         }
         String id = str(map.get("id"));
         String name = str(map.get("name"));
         if (id == null || name == null || !name.equalsIgnoreCase(username)) {
            return null;
         }
         String hex = id.replace("-", "");
         if (hex.length() != 32 || !hex.matches("[0-9a-fA-F]{32}")) {
            return null;
         }
         return new UUID(Long.parseUnsignedLong(hex.substring(0, 16), 16),
            Long.parseUnsignedLong(hex.substring(16), 16));
      } catch (Throwable t) {
         return null;
      }
   }

   private boolean probe(String address, int port) {
      try {
         InetAddress inet = InetAddress.getByName(address);
         if (!this.devAuth && !isPublicAddress(inet)) {
            return false;
         }
         try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(inet, port), 2000);
            return true;
         }
      } catch (Throwable t) {
         return false;
      }
   }

   private static boolean isPublicAddress(InetAddress address) {
      if (address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isLinkLocalAddress()
         || address.isSiteLocalAddress() || address.isMulticastAddress()) {
         return false;
      }
      byte[] b = address.getAddress();
      if (b.length == 16 && (b[0] & 0xfe) == 0xfc) {
         return false;
      }
      if (b.length == 4) {
         int b0 = b[0] & 0xff;
         int b1 = b[1] & 0xff;
         if (b0 == 0 || b0 == 127 || b0 == 10) {
            return false;
         }
         if (b0 == 100 && b1 >= 64 && b1 <= 127) {
            return false;
         }
         if (b0 == 169 && b1 == 254) {
            return false;
         }
         if (b0 == 172 && b1 >= 16 && b1 <= 31) {
            return false;
         }
         if (b0 == 192 && b1 == 168) {
            return false;
         }
         if (b0 == 192 && b1 == 0 && (b[2] & 0xff) == 0) {
            return false;
         }
      }
      return true;
   }

   private void cleanup(long now) {
      this.usedSessions.entrySet().removeIf(e -> e.getValue() <= now);
      if (this.hosts.size() > 256) {
         this.hosts.entrySet().removeIf(e -> now - e.getValue().updatedAt() > 300_000L);
      }
   }

   private static String readBody(HttpExchange exchange) throws IOException {
      try (InputStream in = exchange.getRequestBody()) {
         ByteArrayOutputStream out = new ByteArrayOutputStream();
         byte[] buffer = new byte[4096];
         int total = 0;
         int n;
         while ((n = in.read(buffer)) > 0) {
            total += n;
            if (total > MAX_BODY) {
               throw new PayloadTooLarge();
            }
            out.write(buffer, 0, n);
         }
         return out.toString(StandardCharsets.UTF_8);
      }
   }

   private static void send(HttpExchange exchange, int status, String json) throws IOException {
      byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
      exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
      exchange.sendResponseHeaders(status, status == 204 ? -1 : bytes.length);
      if (status != 204) {
         try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
         }
      }
      exchange.close();
   }

   private static String str(Object value) {
      return value instanceof String s ? s : "";
   }

   private static String clean(String value, int max) {
      if (value == null) {
         return "";
      }
      String out = value.replaceAll("[\\p{Cntrl}]", "").trim();
      return out.length() > max ? out.substring(0, max) : out;
   }

   private static int intValue(Object value, int fallback) {
      if (value instanceof Number n) {
         return n.intValue();
      }
      if (value instanceof String s) {
         try {
            return Integer.parseInt(s.trim());
         } catch (NumberFormatException ignored) {
         }
      }
      return fallback;
   }

   private static final class PayloadTooLarge extends IOException {
   }

   /** Tiny JSON parser/string escaper so this reference server has zero dependencies. */
   private static final class Json {
      private final String s;
      private int i;

      private Json(String s) {
         this.s = s;
      }

      static Object parse(String text) {
         Json p = new Json(text);
         p.ws();
         Object value = p.value();
         p.ws();
         if (p.i != p.s.length()) {
            throw new IllegalArgumentException("trailing data");
         }
         return value;
      }

      static String escape(String value) {
         if (value == null) {
            return "";
         }
         StringBuilder out = new StringBuilder(value.length() + 4);
         for (int k = 0; k < value.length(); k++) {
            char c = value.charAt(k);
            switch (c) {
               case '"' -> out.append("\\\"");
               case '\\' -> out.append("\\\\");
               case '\n' -> out.append("\\n");
               case '\r' -> out.append("\\r");
               case '\t' -> out.append("\\t");
               default -> {
                  if (c < 0x20) {
                     out.append(String.format("\\u%04x", (int)c));
                  } else {
                     out.append(c);
                  }
               }
            }
         }
         return out.toString();
      }

      private void ws() {
         while (this.i < this.s.length()) {
            char c = this.s.charAt(this.i);
            if (c != ' ' && c != '\n' && c != '\r' && c != '\t') {
               break;
            }
            this.i++;
         }
      }

      private Object value() {
         this.ws();
         if (this.i >= this.s.length()) {
            throw new IllegalArgumentException("unexpected end");
         }
         char c = this.s.charAt(this.i);
         if (c == '{') {
            return object();
         }
         if (c == '[') {
            return array();
         }
         if (c == '"') {
            return string();
         }
         if (c == 't' && this.s.startsWith("true", this.i)) {
            this.i += 4;
            return Boolean.TRUE;
         }
         if (c == 'f' && this.s.startsWith("false", this.i)) {
            this.i += 5;
            return Boolean.FALSE;
         }
         if (c == 'n' && this.s.startsWith("null", this.i)) {
            this.i += 4;
            return null;
         }
         return number();
      }

      private Map<String, Object> object() {
         Map<String, Object> map = new HashMap<>();
         this.i++;
         this.ws();
         if (this.i < this.s.length() && this.s.charAt(this.i) == '}') {
            this.i++;
            return map;
         }
         while (true) {
            this.ws();
            if (this.i >= this.s.length() || this.s.charAt(this.i) != '"') {
               throw new IllegalArgumentException("expected key");
            }
            String key = string();
            this.ws();
            if (this.i >= this.s.length() || this.s.charAt(this.i) != ':') {
               throw new IllegalArgumentException("expected colon");
            }
            this.i++;
            map.put(key, value());
            this.ws();
            if (this.i >= this.s.length()) {
               throw new IllegalArgumentException("unexpected end");
            }
            char c = this.s.charAt(this.i++);
            if (c == '}') {
               return map;
            }
            if (c != ',') {
               throw new IllegalArgumentException("expected comma");
            }
         }
      }

      private List<Object> array() {
         List<Object> list = new ArrayList<>();
         this.i++;
         this.ws();
         if (this.i < this.s.length() && this.s.charAt(this.i) == ']') {
            this.i++;
            return list;
         }
         while (true) {
            list.add(value());
            this.ws();
            if (this.i >= this.s.length()) {
               throw new IllegalArgumentException("unexpected end");
            }
            char c = this.s.charAt(this.i++);
            if (c == ']') {
               return list;
            }
            if (c != ',') {
               throw new IllegalArgumentException("expected comma");
            }
         }
      }

      private String string() {
         StringBuilder out = new StringBuilder();
         this.i++;
         while (this.i < this.s.length()) {
            char c = this.s.charAt(this.i++);
            if (c == '"') {
               return out.toString();
            }
            if (c != '\\') {
               out.append(c);
               continue;
            }
            if (this.i >= this.s.length()) {
               throw new IllegalArgumentException("bad escape");
            }
            char e = this.s.charAt(this.i++);
            switch (e) {
               case '"' -> out.append('"');
               case '\\' -> out.append('\\');
               case '/' -> out.append('/');
               case 'b' -> out.append('\b');
               case 'f' -> out.append('\f');
               case 'n' -> out.append('\n');
               case 'r' -> out.append('\r');
               case 't' -> out.append('\t');
               case 'u' -> {
                  if (this.i + 4 > this.s.length()) {
                     throw new IllegalArgumentException("bad unicode escape");
                  }
                  out.append((char)Integer.parseInt(this.s.substring(this.i, this.i + 4), 16));
                  this.i += 4;
               }
               default -> throw new IllegalArgumentException("bad escape");
            }
         }
         throw new IllegalArgumentException("unterminated string");
      }

      private Number number() {
         int start = this.i;
         while (this.i < this.s.length()) {
            char c = this.s.charAt(this.i);
            if ((c >= '0' && c <= '9') || c == '-' || c == '+' || c == '.' || c == 'e' || c == 'E') {
               this.i++;
            } else {
               break;
            }
         }
         if (start == this.i) {
            throw new IllegalArgumentException("bad value");
         }
         String text = this.s.substring(start, this.i);
         return text.contains(".") || text.contains("e") || text.contains("E")
            ? Double.valueOf(text) : Long.valueOf(text);
      }
   }
}
