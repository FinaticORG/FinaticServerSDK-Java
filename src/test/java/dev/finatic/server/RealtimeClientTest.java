package dev.finatic.server;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class RealtimeClientTest {
  static final ObjectMapper JSON = new ObjectMapper();

  static class FakeSocket implements RealtimeClient.Socket {
    final String url;
    final RealtimeClient.SocketListener listener;
    final List<String> sent = new ArrayList<>();
    final List<String> auth = new ArrayList<>();
    int closedWith = -1;

    FakeSocket(String url, RealtimeClient.SocketListener listener) {
      this.url = url;
      this.listener = listener;
    }

    public void send(String text) {
      if ("auth".equals(parse(text).get("type").asText())) {
        auth.add(text);
      } else {
        sent.add(text);
      }
    }

    public void close(int code) { closedWith = code; }

    void frame(String json) { listener.onMessage(json); }

    List<String> types() {
      List<String> out = new ArrayList<>();
      for (String s : sent) {
        out.add(parse(s).get("type").asText());
      }
      return out;
    }
  }

  static JsonNode parse(String s) {
    try {
      return JSON.readTree(s);
    } catch (Exception e) {
      throw new RuntimeException(e);
    }
  }

  static class FakeTimers implements RealtimeClient.Timers {
    record Task(Duration delay, Runnable run, boolean repeat, boolean[] cancelled) {}

    final List<Task> tasks = new ArrayList<>();

    public RealtimeClient.Cancellable schedule(Duration delay, Runnable task) {
      Task t = new Task(delay, task, false, new boolean[1]);
      tasks.add(t);
      return () -> t.cancelled()[0] = true;
    }

    public RealtimeClient.Cancellable every(Duration interval, Runnable task) {
      Task t = new Task(interval, task, true, new boolean[1]);
      tasks.add(t);
      return () -> t.cancelled()[0] = true;
    }

    Task last(boolean repeat) {
      for (int i = tasks.size() - 1; i >= 0; i--) {
        if (tasks.get(i).repeat() == repeat && !tasks.get(i).cancelled()[0]) {
          return tasks.get(i);
        }
      }
      throw new AssertionError("no live task");
    }

    void fire(boolean repeat) { last(repeat).run().run(); }
  }

  final List<FakeSocket> sockets = new ArrayList<>();
  final FakeTimers timers = new FakeTimers();
  final List<RuntimeException> ticketFailures = new ArrayList<>();
  int tickets;
  final List<RealtimeClient.Status> statuses = new ArrayList<>();
  final List<RealtimeClient.RealtimeError> errors = new ArrayList<>();
  RealtimeClient client;
  long nowNanos;

  @BeforeEach
  void setUp() {
    client = new RealtimeClient(() -> {
      tickets++;
      if (!ticketFailures.isEmpty()) {
        throw ticketFailures.remove(0);
      }
      return new RealtimeClient.Ticket("tk" + tickets, "wss://rt.example/ws");
    }, (url, l) -> {
      FakeSocket s = new FakeSocket(url, l);
      sockets.add(s);
      return s;
    }, timers, Runnable::run, () -> 0.5, () -> nowNanos);
    client.onStatusChange((s, e) -> statuses.add(s));
    client.onError(errors::add);
  }

  FakeSocket socket() { return sockets.get(sockets.size() - 1); }

  static String event(int seq, String sub, String id) {
    return "{\"type\":\"event\",\"sequence\":" + seq + ",\"subscriptionId\":\"" + sub + "\",\"event\":{\"eventId\":\"" + id + "\",\"eventType\":\"account.updated\"}}";
  }

  @Test
  void connectsWithTicketSubscribesAndDelivers() {
    List<RealtimeClient.Message> got = new ArrayList<>();
    client.subscribe(List.of("account.updated"), List.of("a1"), got::add);
    assertEquals("wss://rt.example/ws", socket().url);
    assertEquals("tk1", parse(socket().auth.get(0)).get("ticket").asText());
    assertEquals(List.of(RealtimeClient.Status.CONNECTING), statuses);
    socket().frame("{\"type\":\"ready\",\"latestSequence\":7,\"heartbeatSeconds\":10}");
    assertEquals(RealtimeClient.Status.OPEN, client.status());
    JsonNode sub = parse(socket().sent.get(0));
    assertEquals("subscribe", sub.get("type").asText());
    assertEquals("s1", sub.get("subscriptionId").asText());
    assertEquals("account.updated", sub.get("eventTypes").get(0).asText());
    assertEquals("a1", sub.get("accountIds").get(0).asText());
    assertEquals(Duration.ofSeconds(10), timers.last(true).delay());
    socket().frame(event(8, "s1", "e1"));
    socket().frame(event(9, "s1", "e1"));
    socket().frame(event(10, "s1", "e2"));
    socket().frame(event(11, "s9", "e3"));
    assertEquals(2, got.size());
    assertEquals(8, got.get(0).sequence());
    assertEquals("e1", got.get(0).event().get("eventId"));
  }

  @Test
  void handlerExceptionsGoToOnError() {
    client.subscribe(m -> { throw new IllegalStateException("boom"); });
    socket().frame("{\"type\":\"ready\"}");
    socket().frame(event(1, "s1", "e1"));
    assertEquals(1, errors.size());
    assertEquals("handler_error", errors.get(0).getCode());
    assertEquals("s1", errors.get(0).getSubscriptionId());
  }

  @Test
  void reconnectResumesFromLastSequenceWithNewTicket() {
    client.subscribe(m -> { });
    socket().frame("{\"type\":\"ready\",\"latestSequence\":5}");
    socket().frame(event(6, "s1", "e1"));
    socket().listener.onClose(1006);
    assertEquals(RealtimeClient.Status.RECONNECTING, client.status());
    FakeTimers.Task t = timers.last(false);
    assertEquals(Duration.ofMillis(250), t.delay());
    t.run().run();
    assertEquals(2, sockets.size());
    assertEquals("wss://rt.example/ws", socket().url);
    assertEquals("tk2", parse(socket().auth.get(0)).get("ticket").asText());
    socket().frame("{\"type\":\"ready\",\"latestSequence\":9}");
    assertEquals(List.of("subscribe", "resume"), socket().types());
    assertEquals(6, parse(socket().sent.get(1)).get("fromSequence").asInt());
    assertEquals(RealtimeClient.Status.OPEN, client.status());
  }

  @Test
  void resumeGapIsReported() {
    List<RealtimeClient.ResumeGap> gaps = new ArrayList<>();
    client.onResumeGap(gaps::add);
    client.subscribe(m -> { });
    socket().frame("{\"type\":\"ready\"}");
    socket().frame("{\"type\":\"resume_gap\",\"fromSequence\":3,\"earliestSequence\":10,\"latestSequence\":20}");
    assertEquals(1, gaps.size());
    assertEquals("refresh_via_rest", gaps.get(0).action());
    assertEquals(20, gaps.get(0).latestSequence());
  }

  @Test
  void serverErrorFrameAndInvalidSubscriptionDropsIt() {
    client.subscribe(m -> { });
    client.subscribe(m -> { });
    socket().frame("{\"type\":\"ready\"}");
    socket().frame("{\"type\":\"error\",\"code\":\"invalid_subscription\",\"message\":\"bad\",\"requestId\":\"s2\"}");
    assertEquals("invalid_subscription", errors.get(0).getCode());
    assertEquals(List.of("subscribe", "subscribe", "unsubscribe"), socket().types());
  }

  @Test
  void fatalCloseCodes() {
    client.subscribe(m -> { });
    socket().frame("{\"type\":\"ready\"}");
    socket().listener.onClose(4403);
    assertEquals(RealtimeClient.Status.ERROR, client.status());
    assertEquals("4403", client.error().getCode());
    assertTrue(timers.tasks.stream().noneMatch(t -> !t.repeat() && !t.cancelled()[0]));
  }

  @Test
  void code1000Closes() {
    client.subscribe(m -> { });
    socket().frame("{\"type\":\"ready\"}");
    socket().listener.onClose(1000);
    assertEquals(RealtimeClient.Status.CLOSED, client.status());
  }

  @Test
  void code4401ReticketsImmediatelyOnce() {
    client.subscribe(m -> { });
    socket().frame("{\"type\":\"ready\"}");
    socket().listener.onClose(4401);
    assertEquals(Duration.ZERO, timers.last(false).delay());
    timers.fire(false);
    // still not ready: a second 4401 backs off
    socket().listener.onClose(4401);
    assertEquals(Duration.ofMillis(500), timers.last(false).delay());
  }

  @Test
  void ticketFailures() {
    ticketFailures.add(new FinaticApiException(401, "unauthorized", "no", null, null, null));
    client.subscribe(m -> { });
    assertEquals(RealtimeClient.Status.ERROR, client.status());
    assertEquals("401", client.error().getCode());
    assertTrue(sockets.isEmpty());

    // transient failure backs off and retries
    ticketFailures.add(new FinaticApiException(503, null, "down", null, null, null));
    client.subscribe(m -> { });
    assertEquals(RealtimeClient.Status.RECONNECTING, client.status());
    timers.fire(false);
    assertEquals(1, sockets.size());
  }

  @Test
  void missedPongsReconnect() {
    client.subscribe(m -> { });
    socket().frame("{\"type\":\"ready\",\"heartbeatSeconds\":30}");
    FakeSocket first = socket();
    Runnable ping = timers.last(true).run();
    ping.run();
    ping.run();
    assertEquals(List.of("subscribe", "ping", "ping"), first.types());
    ping.run();
    assertEquals(RealtimeClient.Status.RECONNECTING, client.status());
    assertEquals(1000, first.closedWith);
    // a pong resets the counter
    timers.fire(false);
    socket().frame("{\"type\":\"ready\"}");
    Runnable p2 = timers.last(true).run();
    p2.run();
    p2.run();
    socket().frame("{\"type\":\"pong\"}");
    p2.run();
    assertEquals(RealtimeClient.Status.OPEN, client.status());
  }

  @Test
  void unsubscribeLastClosesAndLateFramesAreIgnored() {
    RealtimeClient.Subscription a = client.subscribe(m -> { });
    RealtimeClient.Subscription b = client.subscribe(m -> { });
    socket().frame("{\"type\":\"ready\"}");
    FakeSocket s = socket();
    a.unsubscribe();
    assertEquals("unsubscribe", s.types().get(2));
    b.unsubscribe();
    assertEquals(RealtimeClient.Status.CLOSED, client.status());
    assertEquals(1000, s.closedWith);
    s.listener.onClose(1006);
    assertEquals(RealtimeClient.Status.CLOSED, client.status());
  }

  @Test
  void dedupeCapacityEvictsOldest() {
    List<RealtimeClient.Message> got = new ArrayList<>();
    client.subscribe(got::add);
    socket().frame("{\"type\":\"ready\"}");
    for (int i = 0; i < 1001; i++) {
      socket().frame(event(i + 1, "s1", "e" + i));
    }
    socket().frame(event(2000, "s1", "e0"));
    assertEquals(1002, got.size());
  }

  @Test
  void eventsWithoutAnEventIdAreNotDeduplicated() {
    List<RealtimeClient.Message> got = new ArrayList<>();
    client.subscribe(got::add);
    socket().frame("{\"type\":\"ready\"}");
    socket().frame(event(1, "s1", ""));
    socket().frame(event(2, "s1", ""));
    socket().frame("{\"type\":\"event\",\"sequence\":3,\"subscriptionId\":\"s1\",\"event\":{\"eventType\":\"account.updated\"}}");
    assertEquals(3, got.size());
  }

  @Test
  void resumeGapWithNothingBufferedHasNullEarliest() {
    List<RealtimeClient.ResumeGap> gaps = new ArrayList<>();
    client.onResumeGap(gaps::add);
    client.subscribe(m -> { });
    socket().frame("{\"type\":\"ready\"}");
    socket().frame("{\"type\":\"resume_gap\",\"fromSequence\":3,\"earliestSequence\":null,\"latestSequence\":20}");
    assertEquals(1, gaps.size());
    assertNull(gaps.get(0).earliestSequence());
    assertEquals(20, gaps.get(0).latestSequence());
  }

  @Test
  void malformedFramesAreIgnoredWhole() {
    List<RealtimeClient.Message> got = new ArrayList<>();
    List<RealtimeClient.ResumeGap> gaps = new ArrayList<>();
    client.onResumeGap(gaps::add);
    client.subscribe(got::add);
    socket().frame("{\"type\":\"ready\",\"latestSequence\":5}");
    socket().frame("not json");
    socket().frame("{\"type\":\"mystery\"}");
    socket().frame("{\"type\":\"event\",\"sequence\":-1,\"subscriptionId\":\"s1\",\"event\":{\"eventId\":\"a\"}}");
    socket().frame("{\"type\":\"event\",\"sequence\":true,\"subscriptionId\":\"s1\",\"event\":{\"eventId\":\"b\"}}");
    socket().frame("{\"type\":\"event\",\"sequence\":99,\"subscriptionId\":7,\"event\":{\"eventId\":\"c\"}}");
    socket().frame("{\"type\":\"event\",\"sequence\":99,\"subscriptionId\":\"s1\",\"event\":\"x\"}");
    socket().frame("{\"type\":\"resume_gap\",\"fromSequence\":1,\"earliestSequence\":\"2\",\"latestSequence\":50}");
    assertTrue(got.isEmpty());
    assertTrue(gaps.isEmpty());
    socket().listener.onClose(1006);
    timers.fire(false);
    socket().frame("{\"type\":\"ready\"}");
    // the position was never moved by a malformed frame
    assertEquals(5, parse(socket().sent.get(1)).get("fromSequence").asInt());
  }

  @Test
  void fractionalHeartbeatSeconds() {
    client.subscribe(m -> { });
    socket().frame("{\"type\":\"ready\",\"heartbeatSeconds\":0.25}");
    assertEquals(Duration.ofMillis(250), timers.last(true).delay());
  }

  @Test
  void burstIsPacedToTheReadyLimit() {
    for (int i = 0; i < 12; i++) {
      client.subscribe(m -> { });
    }
    socket().frame("{\"type\":\"ready\",\"latestSequence\":1,\"limits\":{\"maxMessagesPerSecond\":10}}");
    assertEquals(10, socket().sent.size());
    FakeTimers.Task wait = timers.last(false);
    assertEquals(Duration.ofMillis(1050), wait.delay());
    nowNanos += 1_050_000_000L;
    wait.run().run();
    // the rest goes out in order once the window moved
    assertEquals(12, socket().sent.size());
    assertEquals("s11", parse(socket().sent.get(10)).get("subscriptionId").asText());
    assertEquals("s12", parse(socket().sent.get(11)).get("subscriptionId").asText());
  }

  @Test
  void pacingHistoryIsPerSocket() {
    for (int i = 0; i < 10; i++) {
      client.subscribe(m -> { });
    }
    socket().frame("{\"type\":\"ready\"}");
    assertEquals(10, socket().sent.size());
    socket().listener.onClose(1006);
    timers.fire(false);
    socket().frame("{\"type\":\"ready\"}");
    // the new socket starts with an empty window: 10 subscribes at once, resume waits
    assertEquals(10, socket().sent.size());
    assertEquals(Duration.ofMillis(1050), timers.last(false).delay());
  }

  @Test
  void eventDecimalsStayExact() {
    List<RealtimeClient.Message> got = new ArrayList<>();
    client.subscribe(got::add);
    socket().frame("{\"type\":\"ready\"}");
    socket().frame("{\"type\":\"event\",\"sequence\":1,\"subscriptionId\":\"s1\",\"event\":{\"eventId\":\"e1\","
        + "\"quantity\":0.1234567890123456789012,\"count\":3}}");
    assertEquals(1, got.size());
    assertEquals(new java.math.BigDecimal("0.1234567890123456789012"), got.get(0).event().get("quantity"));
    assertEquals(3, ((Number) got.get(0).event().get("count")).intValue());
  }

  @Test
  void slowHandlerDoesNotHoldTheClientLock() throws Exception {
    java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newCachedThreadPool();
    try {
      FakeTimers t = new FakeTimers();
      List<FakeSocket> made = new ArrayList<>();
      RealtimeClient c = new RealtimeClient(() -> new RealtimeClient.Ticket("tk", "wss://rt.example/ws"),
          (url, l) -> {
            FakeSocket s = new FakeSocket(url, l);
            made.add(s);
            return s;
          }, t, pool, () -> 0.5, () -> 0L);
      java.util.concurrent.CountDownLatch inHandler = new java.util.concurrent.CountDownLatch(1);
      java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
      List<String> order = new java.util.concurrent.CopyOnWriteArrayList<>();
      c.subscribe(m -> {
        order.add((String) m.event().get("eventId"));
        inHandler.countDown();
        try {
          release.await();
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      });
      long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
      while (made.isEmpty() && System.nanoTime() < deadline) {
        Thread.sleep(5);
      }
      FakeSocket sock = made.get(0);
      sock.frame("{\"type\":\"ready\"}");
      sock.frame(event(1, "s1", "e1"));
      sock.frame(event(2, "s1", "e2"));
      assertTrue(inHandler.await(5, java.util.concurrent.TimeUnit.SECONDS));
      // the handler is parked; the client must still answer and close
      java.util.concurrent.Future<?> closing = pool.submit(c::close);
      closing.get(5, java.util.concurrent.TimeUnit.SECONDS);
      assertEquals(RealtimeClient.Status.CLOSED, c.status());
      release.countDown();
      long end = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
      while (order.size() < 2 && System.nanoTime() < end) {
        Thread.sleep(5);
      }
      assertEquals(List.of("e1", "e2"), order, "events are delivered in order, one at a time");
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  void persistentConnectFailuresAreReported() {
    for (int i = 0; i < RealtimeClient.SURFACE_AFTER_FAILURES; i++) {
      ticketFailures.add(new FinaticApiException(503, null, "down", null, null, null));
    }
    client.subscribe(m -> { });
    for (int i = 0; i < RealtimeClient.SURFACE_AFTER_FAILURES - 1; i++) {
      assertTrue(errors.isEmpty(), "quiet before the threshold");
      timers.fire(false);
    }
    assertEquals(1, errors.size());
    assertEquals("connect_failed", errors.get(0).getCode());
    assertEquals(RealtimeClient.Status.RECONNECTING, client.status());
  }
}
