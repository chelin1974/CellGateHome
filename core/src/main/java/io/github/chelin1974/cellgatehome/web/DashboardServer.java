package io.github.chelin1974.cellgatehome.web;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.github.chelin1974.cellgatehome.web.DashboardModel.OpenResult;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The Gate Board dashboard: a small web page and JSON API served on the home network only.
 *
 * <pre>
 *   GET  /                          the page
 *   GET  /api/state                 the gates and their open/closed state
 *   GET  /api/activity              recent CellGate activity (openings, codes, pictures)
 *   GET  /api/cameras               the latest picture for each camera
 *   GET  /api/image?name=...        the bytes of one stored picture
 *   GET  /snapshot.jpg[?port=id]    the latest still as plain JPEG (for Homebridge/Scrypted)
 *   POST /api/gates/{id}/open       open a gate, with header X-Passcode
 *   POST /api/pictures              take a fresh picture, with header X-Passcode
 * </pre>
 *
 * <p>Opening a gate and taking a picture need the household passcode ({@code dashboardPasscode});
 * with none set the page is view-only. Five wrong passcodes from one address lock it out for five
 * minutes. The server answers only private, link-local and loopback addresses.
 */
public final class DashboardServer implements AutoCloseable {

  private static final Logger log = LoggerFactory.getLogger(DashboardServer.class);
  private static final ObjectMapper MAPPER = new ObjectMapper();
  private static final Pattern OPEN = Pattern.compile("^/api/gates/([A-Za-z0-9._:-]{1,128})/open$");

  static final int MAX_FAILURES = 5;
  static final Duration LOCKOUT = Duration.ofMinutes(5);
  static final int ACTIVITY_COUNT = 20;

  private final DashboardModel model;
  private final byte[] passcode;
  private final HttpServer server;
  private final ExecutorService executor;
  private final Map<String, Failures> failures = new ConcurrentHashMap<>();

  static final class Failures {
    int count;
    Instant lockedUntil = Instant.EPOCH;
  }

  /**
   * Why the bridge is unreachable from Apple Home, or null while it is reachable.
   *
   * <p>Supplied rather than queried directly so the dashboard does not need to know about
   * the bridge, and so {@code /healthz} answers with live state on every request.
   */
  private final Supplier<String> advertisementFailure;

  /** @param passcode null or blank for a view-only page. */
  public DashboardServer(final int port, final DashboardModel model, final String passcode) throws IOException {
    this(port, model, passcode, () -> null);
  }

  /**
   * @param passcode null or blank for a view-only page
   * @param advertisementFailure returns why HomeKit cannot reach the bridge, or null when
   *     it can; drives {@code /healthz}
   */
  public DashboardServer(
      final int port, final DashboardModel model, final String passcode, final Supplier<String> advertisementFailure)
      throws IOException {
    this.advertisementFailure =
        advertisementFailure == null ? () -> null : advertisementFailure;
    this.model = model;
    this.passcode = passcode == null || passcode.isBlank() ? null : passcode.getBytes(StandardCharsets.UTF_8);
    this.server = HttpServer.create(new InetSocketAddress(port), 0);
    this.executor = Executors.newFixedThreadPool(4, r -> {
      final var t = new Thread(r, "cellgate-home-web");
      t.setDaemon(true);
      return t;
    });
    server.setExecutor(executor);
    server.createContext("/", this::handle);
  }

  public void start() {
    server.start();
  }

  public int port() {
    return server.getAddress().getPort();
  }

  public boolean switchingEnabled() {
    return passcode != null;
  }

  private void handle(final HttpExchange exchange) throws IOException {
    try (exchange) {
      final var remote = exchange.getRemoteAddress().getAddress();
      final var path = exchange.getRequestURI().getPath();
      final var method = exchange.getRequestMethod();

      // Answered before the home-network check, deliberately. This is a supervisor's
      // liveness endpoint, and a probe that got a 403 would fail forever and restart the
      // container in a loop - a worse outcome than disclosing a status word, which is all
      // this returns. Kubernetes probes arrive from the node, whose address is usually
      // RFC1918 and would pass the check anyway, but a cluster on CGNAT space (100.64/10)
      // would not, and that trap is not worth leaving in place.
      if (method.equals("GET") && path.equals("/healthz")) {
        healthz(exchange);
        return;
      }

      if (!isLocal(remote)) {
        send(exchange, 403, Map.of("error", "This dashboard only answers devices on the home network."));
        return;
      }

      if (method.equals("GET") && (path.equals("/") || path.equals("/index.html"))) {
        page(exchange);
      } else if (method.equals("GET") && path.equals("/api/state")) {
        send(exchange, 200, model.state(switchingEnabled()));
      } else if (method.equals("GET") && path.equals("/api/activity")) {
        proxy(exchange, () -> Map.of("entries", model.activity(ACTIVITY_COUNT)));
      } else if (method.equals("GET") && path.equals("/api/cameras")) {
        proxy(exchange, () -> Map.of("cameras", model.cameras()));
      } else if (method.equals("GET") && path.equals("/api/image")) {
        image(exchange);
      } else if (method.equals("GET") && path.equals("/snapshot.jpg")) {
        snapshot(exchange);
      } else if (method.equals("POST") && path.equals("/api/pictures")) {
        takePicture(exchange, remote);
      } else {
        final var open = OPEN.matcher(path);
        if (open.matches() && method.equals("POST")) {
          open(exchange, open.group(1), remote);
        } else {
          send(exchange, 404, Map.of("error", "Not found"));
        }
      }
    } catch (RuntimeException e) {
      log.warn("dashboard request failed: {}", e.getMessage());
    }
  }

  private void page(final HttpExchange exchange) throws IOException {
    try (var in = getClass().getResourceAsStream("/dashboard/index.html")) {
      if (in == null) {
        send(exchange, 500, Map.of("error", "The dashboard page is missing from the jar."));
        return;
      }
      final var bytes = in.readAllBytes();
      exchange.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
      exchange.getResponseHeaders().set("Cache-Control", "no-store");
      exchange.sendResponseHeaders(200, bytes.length);
      try (var out = exchange.getResponseBody()) {
        out.write(bytes);
      }
    }
  }

  /** Runs a CellGate-backed read and sends it as JSON, or an error if CellGate is unreachable. */
  private void proxy(final HttpExchange exchange, final java.util.function.Supplier<Object> body) throws IOException {
    try {
      send(exchange, 200, body.get());
    } catch (RuntimeException e) {
      send(exchange, 502, Map.of("error", "CellGate didn't answer: " + e.getMessage()));
    }
  }

  private void image(final HttpExchange exchange) throws IOException {
    final var query = exchange.getRequestURI().getRawQuery();
    final String name = query == null ? null : paramValue(query, "name");
    if (name == null || name.isBlank()) {
      send(exchange, 400, Map.of("error", "Pass ?name=<attachment>."));
      return;
    }
    Optional<byte[]> bytes;
    try {
      bytes = model.image(name);
    } catch (RuntimeException e) {
      send(exchange, 502, Map.of("error", "CellGate didn't answer: " + e.getMessage()));
      return;
    }
    if (bytes.isEmpty()) {
      send(exchange, 404, Map.of("error", "No such image."));
      return;
    }
    exchange.getResponseHeaders().set("Content-Type", "image/jpeg");
    exchange.getResponseHeaders().set("Cache-Control", "max-age=86400");
    exchange.sendResponseHeaders(200, bytes.get().length);
    try (var out = exchange.getResponseBody()) {
      out.write(bytes.get());
    }
  }

  /** The latest camera still as a plain JPEG, for Homebridge/Scrypted to poll. No passcode: a
   *  read, LAN-only like the other image routes, so camera-ffmpeg can fetch it without headers. */
  private void snapshot(final HttpExchange exchange) throws IOException {
    final var query = exchange.getRequestURI().getRawQuery();
    final String portText = query == null ? null : paramValue(query, "port");
    Long portId = null;
    if (portText != null && !portText.isBlank()) {
      try {
        portId = Long.parseLong(portText.trim());
      } catch (NumberFormatException ignore) {
        // fall through to the first camera
      }
    }
    Optional<byte[]> bytes;
    try {
      bytes = model.latestSnapshot(portId);
    } catch (RuntimeException e) {
      send(exchange, 502, Map.of("error", "CellGate didn't answer: " + e.getMessage()));
      return;
    }
    if (bytes.isEmpty()) {
      send(exchange, 404, Map.of("error", "No snapshot available yet."));
      return;
    }
    exchange.getResponseHeaders().set("Content-Type", "image/jpeg");
    exchange.getResponseHeaders().set("Cache-Control", "no-store");
    exchange.sendResponseHeaders(200, bytes.get().length);
    try (var out = exchange.getResponseBody()) {
      out.write(bytes.get());
    }
  }

  private void open(final HttpExchange exchange, final String gateId, final InetAddress remote) throws IOException {
    if (!authorize(exchange, remote)) {
      return;
    }
    final var result = model.open(gateId);
    switch (result) {
      case OK -> {
        log.info("dashboard: opened gate {}", gateId);
        send(exchange, 200, Map.of("ok", true));
      }
      case NOT_FOUND -> send(exchange, 404, Map.of("error", "No such gate."));
      case FAILED -> send(exchange, 502, Map.of("error", "CellGate did not take the command."));
    }
  }

  private void takePicture(final HttpExchange exchange, final InetAddress remote) throws IOException {
    if (!authorize(exchange, remote)) {
      return;
    }
    try {
      model.takePictures();
      send(exchange, 200, Map.of("ok", true));
    } catch (RuntimeException e) {
      send(exchange, 502, Map.of("error", "CellGate did not take the command: " + e.getMessage()));
    }
  }

  /** Checks switching is on, the device isn't locked out, and the passcode matches. */
  private boolean authorize(final HttpExchange exchange, final InetAddress remote) throws IOException {
    if (passcode == null) {
      send(exchange, 403, Map.of("error",
          "Opening the gate from the dashboard is off. Set dashboardPasscode in cellgate.config.json."));
      return false;
    }
    final var key = remote.getHostAddress();
    final var f = failures.computeIfAbsent(key, k -> new Failures());
    synchronized (f) {
      if (Instant.now().isBefore(f.lockedUntil)) {
        send(exchange, 429, Map.of("error", "Too many wrong passcodes. Try again in a few minutes."));
        return false;
      }
    }
    final var given = exchange.getRequestHeaders().getFirst("X-Passcode");
    final var ok = given != null
        && MessageDigest.isEqual(given.getBytes(StandardCharsets.UTF_8), passcode);
    if (!ok) {
      synchronized (f) {
        if (++f.count >= MAX_FAILURES) {
          f.lockedUntil = Instant.now().plus(LOCKOUT);
          f.count = 0;
        }
      }
      send(exchange, 401, Map.of("error", "Wrong passcode."));
      return false;
    }
    synchronized (f) {
      f.count = 0;
    }
    return true;
  }

  /** Private IPv4, IPv6 unique-local, link-local and loopback. */
  public static boolean isLocal(final InetAddress address) {
    if (address == null) {
      return false;
    }
    if (address.isLoopbackAddress() || address.isLinkLocalAddress() || address.isSiteLocalAddress()) {
      return true;
    }
    if (address instanceof Inet6Address) {
      return (address.getAddress()[0] & 0xfe) == 0xfc; // fc00::/7
    }
    return false;
  }

  public static String paramValue(final String query, final String key) {
    for (final var pair : query.split("&")) {
      final var eq = pair.indexOf('=');
      final String k = eq < 0 ? pair : pair.substring(0, eq);
      if (k.equals(key)) {
        final String v = eq < 0 ? "" : pair.substring(eq + 1);
        return java.net.URLDecoder.decode(v, StandardCharsets.UTF_8);
      }
    }
    return null;
  }

  /**
   * Liveness, for a supervisor rather than a person.
   *
   * <p>503 once the mDNS responder has died. The bridge is still serving this very page at
   * that point, which is exactly the trap: without an endpoint that tells the truth, a
   * liveness probe would keep passing forever while nothing in Apple Home could reach the
   * bridge. JmDNS does not recover, so a restart is the only fix and a failing probe is
   * how the supervisor learns to perform one.
   */
  private void healthz(final HttpExchange exchange) throws IOException {
    final var failure = advertisementFailure.get();
    if (failure == null) {
      send(exchange, 200, Map.of("status", "ok", "discoverable", true));
    } else {
      send(exchange, 503, Map.of("status", "unhealthy", "discoverable", false, "error", failure));
    }
  }

  private static void send(final HttpExchange exchange, final int status, final Object body) throws IOException {
    final var bytes = MAPPER.writeValueAsBytes(body);
    exchange.getResponseHeaders().set("Content-Type", "application/json");
    exchange.getResponseHeaders().set("Cache-Control", "no-store");
    exchange.sendResponseHeaders(status, bytes.length);
    try (var out = exchange.getResponseBody()) {
      out.write(bytes);
    }
  }

  @Override
  public void close() {
    server.stop(0);
    executor.shutdownNow();
  }
}
