// Hand-written (not generated).
package dev.finatic.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.DoubleSupplier;
import java.util.function.LongSupplier;

/**
 * Realtime WebSocket client (beta): one shared socket per {@link FinaticServer} session. Get one
 * with {@link FinaticServer#realtime()}.
 *
 * <p>Opens on the first subscription and closes with the last. Realtime is rolling out and may not
 * be enabled on every environment yet: keep webhooks for your backend and REST for the first load
 * and for recovery after {@link #onResumeGap}.
 *
 * <p>Callbacks run on the client's threads: keep them short and do not block.
 */
public final class RealtimeClient implements AutoCloseable {
  /** Connection state; IDLE until the first subscription, ERROR after a close that is not retried. */
  public enum Status { IDLE, CONNECTING, OPEN, RECONNECTING, CLOSED, ERROR }

  /** A one-time WebSocket ticket (valid about 30 seconds). */
  public record Ticket(String ticket, String url) {
    /** The ticket is a credential: never print it (or the URL, which may carry it). */
    @Override
    public String toString() {
      return "Ticket[ticket=[redacted], url=[redacted]]";
    }
  }

  /** One delivered event and its place in the stream. {@code event} is the webhook body. */
  public record Message(long sequence, String subscriptionId, Map<String, Object> event) {}

  /**
   * Missed events could not be replayed: reload state through REST. {@code earliestSequence} is null
   * when the server holds no events.
   */
  public record ResumeGap(String action, long fromSequence, Long earliestSequence, long latestSequence) {}

  /** Handle returned by subscribe. */
  public interface Subscription {
    String id();

    void unsubscribe();
  }

  /** Failure reported by the realtime client (fatal close, server error frame, handler exception). */
  public static final class RealtimeError extends RuntimeException {
    private static final long serialVersionUID = 1L;
    private final String code;
    private final String subscriptionId;

    public RealtimeError(String message, String code, String subscriptionId) {
      super(message);
      this.code = code;
      this.subscriptionId = subscriptionId;
    }

    /** Server error code, close code or a local code such as handler_error; may be null. */
    public String getCode() { return code; }

    public String getSubscriptionId() { return subscriptionId; }
  }

  /** Fetches a fresh ticket; called on every connect. Throw {@link FinaticApiException} on failure. */
  @FunctionalInterface
  public interface TicketSource {
    Ticket get();
  }

  /** Receives frames of an open socket. */
  public interface SocketListener {
    void onMessage(String text);

    void onClose(int code);
  }

  /** The part of a WebSocket the client uses. */
  public interface Socket {
    void send(String text);

    void close(int code);
  }

  /** Opens a socket to a URL; must not block. */
  @FunctionalInterface
  public interface SocketFactory {
    Socket open(String url, SocketListener listener) throws Exception;
  }

  /** Cancels a scheduled task. */
  public interface Cancellable {
    void cancel();
  }

  /** Timer source; replaceable in tests. */
  public interface Timers {
    Cancellable schedule(Duration delay, Runnable task);

    Cancellable every(Duration interval, Runnable task);
  }

  public static final Duration PING_INTERVAL = Duration.ofSeconds(30);
  public static final int MAX_MISSED_PONGS = 2;
  public static final long BACKOFF_BASE_MS = 500;
  public static final long BACKOFF_MAX_MS = 30_000;
  static final int DEDUPE_CAPACITY = 1_000;
  /** Server limit on client frames per second when {@code ready} carries none. */
  static final int DEFAULT_MESSAGES_PER_SECOND = 10;
  /** Extra wait past one second before the oldest send of a full window is reused. */
  static final long PACING_MARGIN_MS = 50;
  static final Set<Integer> FATAL_TICKET_STATUSES = Set.of(400, 401, 403, 404, 422);
  /** Consecutive failed connection attempts after which {@code connect_failed} is reported (and again every so many). */
  static final int SURFACE_AFTER_FAILURES = 5;
  /** Decimals stay exact: event numbers with a fraction read as {@link java.math.BigDecimal}, never as binary double. */
  private static final ObjectMapper MAPPER = new ObjectMapper()
      .enable(com.fasterxml.jackson.databind.DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);

  private static final class Sub {
    final String id;
    final List<String> events;
    final List<String> accounts;
    final Consumer<Message> handler;

    Sub(String id, List<String> events, List<String> accounts, Consumer<Message> handler) {
      this.id = id;
      this.events = events;
      this.accounts = accounts;
      this.handler = handler;
    }
  }

  private final TicketSource tickets;
  private final SocketFactory sockets;
  private final Timers timers;
  private final Executor executor;
  private final DoubleSupplier random;
  private final LongSupplier nanoClock;

  private final Object lock = new Object();
  private final Map<String, Sub> subscriptions = new LinkedHashMap<>();
  private final List<BiConsumer<Status, RealtimeError>> statusListeners = new CopyOnWriteArrayList<>();
  private final List<Consumer<RealtimeError>> errorListeners = new CopyOnWriteArrayList<>();
  private final List<Consumer<ResumeGap>> gapListeners = new CopyOnWriteArrayList<>();
  private final Set<String> seen = new LinkedHashSet<>();
  private Status status = Status.IDLE;
  private RealtimeError lastError;
  private Socket socket;
  private boolean ready;
  private int generation;
  private int attempt;
  private int nextSubscriptionId = 1;
  private Long lastSequence;
  private int pendingPings;
  private Cancellable reconnectTimer;
  private Cancellable pingTimer;
  private int rateLimit = DEFAULT_MESSAGES_PER_SECOND;
  private final Deque<Long> sentAt = new ArrayDeque<>();
  private final Deque<String> outbox = new ArrayDeque<>();
  private Cancellable drainTimer;
  /** Handlers and listeners run here, in order, one at a time and never under {@link #lock}. */
  private final Deque<Runnable> deliveries = new ArrayDeque<>();
  private boolean delivering;

  /** A client using the JDK WebSocket. Prefer {@link FinaticServer#realtime()}. */
  public RealtimeClient(TicketSource tickets) {
    this(tickets, defaultSocketFactory(), new DefaultTimers(), Executors.newCachedThreadPool(daemon("finatic-realtime-ticket")),
        () -> ThreadLocalRandom.current().nextDouble());
  }

  RealtimeClient(TicketSource tickets, SocketFactory sockets, Timers timers, Executor executor, DoubleSupplier random) {
    this(tickets, sockets, timers, executor, random, System::nanoTime);
  }

  RealtimeClient(TicketSource tickets, SocketFactory sockets, Timers timers, Executor executor, DoubleSupplier random,
      LongSupplier nanoClock) {
    this.nanoClock = nanoClock;
    this.tickets = tickets;
    this.sockets = sockets;
    this.timers = timers;
    this.executor = executor;
    this.random = random;
  }

  /** Subscribes to every event of every granted account. */
  public Subscription subscribe(Consumer<Message> handler) {
    return subscribe(null, null, handler);
  }

  /**
   * Subscribes to events for the signed-in end user. {@code events} and {@code accounts} are
   * optional filters (null = all). Opens the socket if it is not open.
   */
  public Subscription subscribe(List<String> events, List<String> accounts, Consumer<Message> handler) {
    synchronized (lock) {
      String id = "s" + nextSubscriptionId++;
      Sub sub = new Sub(id, events, accounts, handler);
      subscriptions.put(id, sub);
      if (ready) {
        sendSubscribe(sub);
      } else if (status == Status.IDLE || status == Status.CLOSED || status == Status.ERROR) {
        connect();
      }
      return new Subscription() {
        @Override
        public String id() { return id; }

        @Override
        public void unsubscribe() { RealtimeClient.this.unsubscribe(id); }
      };
    }
  }

  /** Current connection state. */
  public Status status() {
    synchronized (lock) {
      return status;
    }
  }

  /** The error behind the ERROR status, if any. */
  public RealtimeError error() {
    synchronized (lock) {
      return lastError;
    }
  }

  /** Connection state changes (the error is set for ERROR). Returns a remover. */
  public Runnable onStatusChange(BiConsumer<Status, RealtimeError> listener) {
    statusListeners.add(listener);
    return () -> statusListeners.remove(listener);
  }

  /** Server error frames (invalid_subscription, rate_limited, ...) and handler exceptions. */
  public Runnable onError(Consumer<RealtimeError> listener) {
    errorListeners.add(listener);
    return () -> errorListeners.remove(listener);
  }

  /** Missed events could not be replayed: reload accounts, balances, positions and orders through REST. */
  public Runnable onResumeGap(Consumer<ResumeGap> listener) {
    gapListeners.add(listener);
    return () -> gapListeners.remove(listener);
  }

  /** Drops every subscription and closes the socket. */
  @Override
  public void close() {
    synchronized (lock) {
      subscriptions.clear();
      closeAll();
    }
  }

  private void unsubscribe(String id) {
    synchronized (lock) {
      if (subscriptions.remove(id) == null) {
        return;
      }
      if (subscriptions.isEmpty()) {
        closeAll();
      } else if (ready) {
        send(Map.of("type", "unsubscribe", "subscriptionId", id));
      }
    }
  }

  private void closeAll() {
    teardown();
    attempt = 0;
    lastSequence = null;
    seen.clear();
    setStatus(Status.CLOSED, null);
  }

  private void teardown() {
    generation++;
    ready = false;
    if (reconnectTimer != null) {
      reconnectTimer.cancel();
      reconnectTimer = null;
    }
    stopPing();
    stopDrain();
    Socket old = socket;
    socket = null;
    if (old != null) {
      try {
        old.close(1000);
      } catch (RuntimeException ignored) {
        // already closed
      }
    }
  }

  /**
   * Queues user code (event handlers, listeners) to run on the executor in arrival order, outside the
   * client lock, so a slow or blocking handler cannot stall pings, subscribe, close or reads.
   */
  private void deliver(Runnable task) {
    synchronized (lock) {
      deliveries.add(task);
      if (delivering) {
        return;
      }
      delivering = true;
    }
    executor.execute(this::drainDeliveries);
  }

  private void drainDeliveries() {
    while (true) {
      Runnable next;
      synchronized (lock) {
        next = deliveries.poll();
        if (next == null) {
          delivering = false;
          return;
        }
      }
      try {
        next.run();
      } catch (RuntimeException ignored) {
        // a listener's failure must not stop later deliveries
      }
    }
  }

  private void setStatus(Status next, RealtimeError error) {
    lastError = error;
    if (next == status && error == null) {
      return;
    }
    status = next;
    for (BiConsumer<Status, RealtimeError> l : statusListeners) {
      deliver(() -> l.accept(next, error));
    }
  }

  private void connect() {
    int gen = ++generation;
    setStatus(attempt == 0 ? Status.CONNECTING : Status.RECONNECTING, null);
    executor.execute(() -> {
      Ticket ticket;
      try {
        ticket = tickets.get();
      } catch (RuntimeException e) {
        synchronized (lock) {
          if (gen == generation) {
            handleTicketFailure(e);
          }
        }
        return;
      }
      synchronized (lock) {
        if (gen != generation) {
          return;
        }
        String url = ticket.url() + (ticket.url().contains("?") ? "&" : "?") + "ticket="
            + percentEncode(ticket.ticket());
        try {
          socket = sockets.open(url, new SocketListener() {
            @Override
            public void onMessage(String text) {
              synchronized (lock) {
                if (gen == generation) {
                  handleMessage(text);
                }
              }
            }

            @Override
            public void onClose(int code) {
              synchronized (lock) {
                if (gen == generation) {
                  socket = null;
                  handleClose(code);
                }
              }
            }
          });
        } catch (Exception e) {
          fail(new RealtimeError(e.getMessage() == null ? "WebSocket open failed" : e.getMessage(), null, null));
        }
      }
    });
  }

  private void handleTicketFailure(RuntimeException e) {
    int code = e instanceof FinaticApiException ? ((FinaticApiException) e).getStatusCode() : 0;
    if (FATAL_TICKET_STATUSES.contains(code)) {
      fail(new RealtimeError(e.getMessage() == null ? "Realtime ticket request failed" : e.getMessage(),
          String.valueOf(code), null));
    } else {
      scheduleReconnect(false);
    }
  }

  private void handleClose(int code) {
    ready = false;
    stopPing();
    if (code == 4400 || code == 4403) {
      fail(new RealtimeError(code == 4403 ? "No granted account left; run Finatic Connect again"
          : "Realtime connection closed for a malformed message", String.valueOf(code), null));
    } else if (code == 1000) {
      setStatus(Status.CLOSED, null);
    } else {
      // 4401/4410 get a new ticket at once; everything else (including 4429) backs off.
      scheduleReconnect((code == 4401 || code == 4410) && attempt == 0);
    }
  }

  private void fail(RealtimeError error) {
    teardown();
    attempt = 0;
    setStatus(Status.ERROR, error);
  }

  private void scheduleReconnect(boolean immediate) {
    teardown();
    long ceiling = Math.min(BACKOFF_MAX_MS, BACKOFF_BASE_MS << Math.min(attempt, 10));
    long delay = immediate ? 0 : (long) (random.getAsDouble() * ceiling);
    attempt++;
    if (attempt % SURFACE_AFTER_FAILURES == 0) {
      // Retrying forever in silence hides a dead network, a wrong URL or a blocked host.
      emitError(new RealtimeError("Realtime connection failed " + attempt + " times in a row; still retrying",
          "connect_failed", null));
    }
    setStatus(Status.RECONNECTING, null);
    reconnectTimer = timers.schedule(Duration.ofMillis(delay), () -> {
      synchronized (lock) {
        reconnectTimer = null;
        connect();
      }
    });
  }

  private void handleMessage(String text) {
    JsonNode frame;
    try {
      frame = MAPPER.readTree(text);
    } catch (Exception e) {
      return;
    }
    if (frame == null || !frame.isObject()) {
      return;
    }
    switch (frame.path("type").asText("")) {
      case "ready" -> handleReady(frame);
      case "event" -> {
        if (isSequence(frame.get("sequence")) && frame.path("subscriptionId").isTextual() && frame.path("event").isObject()) {
          handleEvent(frame);
        }
      }
      case "pong" -> pendingPings = 0;
      case "resume_gap" -> {
        JsonNode earliest = frame.get("earliestSequence");
        if (isSequence(frame.get("fromSequence")) && isSequence(frame.get("latestSequence"))
            && (earliest == null || earliest.isNull() || isSequence(earliest))) {
          handleResumeGap(frame);
        }
      }
      case "error" -> handleServerError(frame);
      default -> { }
    }
  }

  /** An integer >= 0 (booleans, strings and fractions do not count). */
  private static boolean isSequence(JsonNode n) {
    return n != null && n.isIntegralNumber() && n.canConvertToLong() && n.asLong() >= 0;
  }

  private void handleReady(JsonNode frame) {
    ready = true;
    attempt = 0;
    JsonNode limit = frame.path("limits").path("maxMessagesPerSecond");
    rateLimit = limit.isIntegralNumber() && limit.asInt() > 0 ? limit.asInt() : DEFAULT_MESSAGES_PER_SECOND;
    for (Sub sub : new ArrayList<>(subscriptions.values())) {
      sendSubscribe(sub);
    }
    if (lastSequence == null) {
      lastSequence = frame.path("latestSequence").isNumber() ? frame.get("latestSequence").asLong() : 0L;
    } else {
      send(Map.of("type", "resume", "fromSequence", lastSequence));
    }
    JsonNode seconds = frame.path("heartbeatSeconds");
    long heartbeat = seconds.isNumber() && seconds.asDouble() > 0
        ? Math.max(1L, Math.round(seconds.asDouble() * 1000)) : PING_INTERVAL.toMillis();
    startPing(Duration.ofMillis(heartbeat));
    setStatus(Status.OPEN, null);
  }

  @SuppressWarnings("unchecked")
  private void handleEvent(JsonNode frame) {
    long sequence = frame.path("sequence").asLong();
    Sub sub = subscriptions.get(frame.path("subscriptionId").asText(""));
    lastSequence = Math.max(lastSequence == null ? 0L : lastSequence, sequence);
    JsonNode eventNode = frame.path("event");
    if (sub == null || !eventNode.isObject() || isDuplicate(sub.id, eventNode.path("eventId").asText(""))) {
      return;
    }
    Message message = new Message(sequence, sub.id, MAPPER.convertValue(eventNode, Map.class));
    deliver(() -> {
      try {
        sub.handler.accept(message);
      } catch (RuntimeException e) {
        emitError(new RealtimeError(e.getMessage() == null ? "Realtime handler threw" : e.getMessage(),
            "handler_error", sub.id));
      }
    });
  }

  /** At-least-once delivery: skip an event already handled for this subscription. */
  private boolean isDuplicate(String subscriptionId, String eventId) {
    if (eventId.isEmpty()) {
      // No id to compare: deliver it rather than drop every later id-less event.
      return false;
    }
    String key = subscriptionId + ":" + eventId;
    if (!seen.add(key)) {
      return true;
    }
    if (seen.size() > DEDUPE_CAPACITY) {
      seen.remove(seen.iterator().next());
    }
    return false;
  }

  private void handleResumeGap(JsonNode frame) {
    ResumeGap gap = new ResumeGap("refresh_via_rest", frame.path("fromSequence").asLong(),
        frame.path("earliestSequence").isIntegralNumber() ? frame.get("earliestSequence").asLong() : null,
        frame.path("latestSequence").asLong());
    // The app reloads state now; later resumes start from the live position.
    lastSequence = Math.max(lastSequence == null ? 0L : lastSequence, gap.latestSequence());
    for (Consumer<ResumeGap> l : gapListeners) {
      deliver(() -> l.accept(gap));
    }
  }

  private void handleServerError(JsonNode frame) {
    String code = frame.path("code").asText("null");
    String requestId = frame.path("requestId").isTextual() ? frame.get("requestId").asText() : null;
    boolean rejected = requestId != null && subscriptions.containsKey(requestId);
    emitError(new RealtimeError(frame.path("message").asText(code), code, requestId));
    if (rejected && "invalid_subscription".equals(code)) {
      // It would be rejected again on every reconnect.
      unsubscribe(requestId);
    }
  }

  private void emitError(RealtimeError error) {
    for (Consumer<RealtimeError> l : errorListeners) {
      deliver(() -> l.accept(error));
    }
  }

  private void sendSubscribe(Sub sub) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("type", "subscribe");
    m.put("requestId", sub.id);
    m.put("subscriptionId", sub.id);
    if (sub.events != null) {
      m.put("eventTypes", sub.events);
    }
    if (sub.accounts != null) {
      m.put("accountIds", sub.accounts);
    }
    send(m);
  }

  /**
   * Every client frame goes through one in-order queue and is sent at once when the last
   * {@code rateLimit} sends are more than a second (plus a margin) old, else it waits: the server
   * drops frames past {@code maxMessagesPerSecond}. The history belongs to the socket.
   */
  private void send(Map<String, Object> message) {
    if (socket == null) {
      return;
    }
    String text;
    try {
      text = MAPPER.writeValueAsString(message);
    } catch (Exception e) {
      return;
    }
    outbox.add(text);
    drain();
  }

  private void drain() {
    if (drainTimer != null) {
      return;
    }
    while (!outbox.isEmpty() && socket != null) {
      long wait = windowWaitMs();
      if (wait > 0) {
        int gen = generation;
        drainTimer = timers.schedule(Duration.ofMillis(wait), () -> {
          synchronized (lock) {
            if (gen == generation) {
              drainTimer = null;
              drain();
            }
          }
        });
        return;
      }
      sentAt.addLast(nanoClock.getAsLong());
      while (sentAt.size() > rateLimit) {
        sentAt.removeFirst();
      }
      try {
        socket.send(outbox.poll());
      } catch (RuntimeException ignored) {
        // a failed send surfaces as a close
      }
    }
  }

  private long windowWaitMs() {
    if (sentAt.size() < rateLimit) {
      return 0;
    }
    long elapsedMs = (nanoClock.getAsLong() - sentAt.peekFirst()) / 1_000_000;
    long wait = 1_000 + PACING_MARGIN_MS - elapsedMs;
    return Math.max(wait, 0);
  }

  private void stopDrain() {
    if (drainTimer != null) {
      drainTimer.cancel();
      drainTimer = null;
    }
    outbox.clear();
    sentAt.clear();
  }

  /** Percent-encodes every byte outside the RFC 3986 unreserved set. */
  static String percentEncode(String value) {
    StringBuilder out = new StringBuilder();
    for (byte b : value.getBytes(StandardCharsets.UTF_8)) {
      int c = b & 0xFF;
      if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
          || c == '-' || c == '.' || c == '_' || c == '~') {
        out.append((char) c);
      } else {
        out.append('%').append(Character.toUpperCase(Character.forDigit(c >> 4, 16)))
            .append(Character.toUpperCase(Character.forDigit(c & 0xF, 16)));
      }
    }
    return out.toString();
  }

  private void startPing(Duration interval) {
    stopPing();
    pendingPings = 0;
    pingTimer = timers.every(interval, () -> {
      synchronized (lock) {
        if (pingTimer == null) {
          return;
        }
        if (pendingPings >= MAX_MISSED_PONGS) {
          scheduleReconnect(false);
          return;
        }
        pendingPings++;
        send(Map.of("type", "ping"));
      }
    });
  }

  private void stopPing() {
    if (pingTimer != null) {
      pingTimer.cancel();
      pingTimer = null;
    }
  }

  private static java.util.concurrent.ThreadFactory daemon(String name) {
    return r -> {
      Thread t = new Thread(r, name);
      t.setDaemon(true);
      return t;
    };
  }

  private static final class DefaultTimers implements Timers {
    private final ScheduledExecutorService pool = Executors.newScheduledThreadPool(1, daemon("finatic-realtime-timer"));

    @Override
    public Cancellable schedule(Duration delay, Runnable task) {
      ScheduledFuture<?> f = pool.schedule(task, delay.toMillis(), TimeUnit.MILLISECONDS);
      return () -> f.cancel(false);
    }

    @Override
    public Cancellable every(Duration interval, Runnable task) {
      ScheduledFuture<?> f = pool.scheduleWithFixedDelay(task, interval.toMillis(), interval.toMillis(), TimeUnit.MILLISECONDS);
      return () -> f.cancel(false);
    }
  }

  /** The JDK java.net.http.WebSocket. Opens asynchronously; sends queue until the handshake completes. */
  /** One HTTP client for every realtime socket, so reconnects do not each leave a client (and its threads) behind. */
  private static final class SocketHttp {
    static final HttpClient CLIENT = HttpClient.newHttpClient();
  }

  private static SocketFactory defaultSocketFactory() {
    return (url, listener) -> {
      CompletableFuture<WebSocket> ws = SocketHttp.CLIENT.newWebSocketBuilder()
          .buildAsync(URI.create(url), new WebSocket.Listener() {
            private final StringBuilder partial = new StringBuilder();

            @Override
            public void onOpen(WebSocket webSocket) {
              webSocket.request(1);
            }

            @Override
            public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
              partial.append(data);
              if (last) {
                String text = partial.toString();
                partial.setLength(0);
                listener.onMessage(text);
              }
              webSocket.request(1);
              return null;
            }

            @Override
            public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
              listener.onClose(statusCode);
              return null;
            }

            @Override
            public void onError(WebSocket webSocket, Throwable error) {
              listener.onClose(1006);
            }
          });
      ws.exceptionally(e -> {
        listener.onClose(1006);
        return null;
      });
      return ordered(ws);
    };
  }

  /**
   * Sends and the close frame go out in call order. A close issued right after a send (an
   * unsubscribe just after {@code ready} closes the socket) used to overtake the frame still queued
   * behind the previous send, so the frame was lost or the send failed on a closing socket.
   */
  static Socket ordered(CompletableFuture<WebSocket> ws) {
    return new Socket() {
      private CompletableFuture<?> tail = ws;

      @Override
      public synchronized void send(String text) {
        // Each frame waits for the previous one, but a failed send does not skip every later frame.
        tail = tail.handle((x, e) -> null).thenCompose(x -> ws.join().sendText(text, true));
      }

      @Override
      public synchronized void close(int code) {
        tail = tail.handle((x, e) -> null).thenCompose(x -> ws.join().sendClose(code, ""));
      }
    };
  }
}
