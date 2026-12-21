package dev.finatic.server;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.lang.reflect.Proxy;
import java.net.http.WebSocket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;

/**
 * Deterministic regression for the flaky RealtimeSimulatorTest "resume-gap" scenario: the close frame
 * overtook a frame that was still waiting behind the previous send, so the server never saw the resume.
 */
class SocketOrderingTest {
  private final List<String> calls = Collections.synchronizedList(new ArrayList<>());
  private final List<CompletableFuture<WebSocket>> pending = new ArrayList<>();

  private WebSocket fake() {
    return (WebSocket) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {WebSocket.class},
        (proxy, method, args) -> {
          switch (method.getName()) {
            case "sendText" -> {
              calls.add("text:" + args[0]);
              CompletableFuture<WebSocket> done = new CompletableFuture<>();
              pending.add(done);
              return done;
            }
            case "sendClose" -> {
              calls.add("close:" + args[0]);
              return CompletableFuture.completedFuture((WebSocket) proxy);
            }
            default -> throw new UnsupportedOperationException(method.getName());
          }
        });
  }

  @Test
  void closeWaitsForTheFramesSentBeforeIt() {
    WebSocket ws = fake();
    RealtimeClient.Socket socket = RealtimeClient.ordered(CompletableFuture.completedFuture(ws));
    socket.send("subscribe");
    socket.send("resume");
    socket.close(1000);
    // the first send is still in flight: nothing else may have gone out
    assertEquals(List.of("text:subscribe"), calls);
    pending.get(0).complete(ws);
    assertEquals(List.of("text:subscribe", "text:resume"), calls);
    pending.get(1).complete(ws);
    assertEquals(List.of("text:subscribe", "text:resume", "close:1000"), calls);
  }

  @Test
  void aFailedSendDoesNotSkipTheCloseOrLaterFrames() {
    WebSocket ws = fake();
    RealtimeClient.Socket socket = RealtimeClient.ordered(CompletableFuture.completedFuture(ws));
    socket.send("a");
    socket.close(1000);
    pending.get(0).completeExceptionally(new IllegalStateException("closed"));
    assertEquals(List.of("text:a", "close:1000"), calls);
  }
}
