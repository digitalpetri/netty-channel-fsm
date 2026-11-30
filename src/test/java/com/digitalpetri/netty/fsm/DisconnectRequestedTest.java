/*
 * Copyright (c) 2026 Kevin Herron
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package com.digitalpetri.netty.fsm;

import static com.digitalpetri.netty.fsm.FsmTestSupport.stepConfig;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.digitalpetri.fsm.FsmContext;
import io.netty.channel.Channel;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * A Disconnect waits for a pending connect attempt to end, and the FSM tells the attempts of
 * {@link DisconnectAwareChannelActions}, so an attempt that can stay pending indefinitely, like
 * Milo's reverse connect, can end itself.
 */
class DisconnectRequestedTest {

  private final QueuedExecutor executor = new QueuedExecutor();
  private final ManualScheduler scheduler = new ManualScheduler();
  private final EmbeddedChannel channel = new EmbeddedChannel();

  private final List<Attempt> attempts = new CopyOnWriteArrayList<>();

  // Runs inside connect(), after the attempt is recorded and before it subscribes to its signal.
  private volatile Runnable inConnect = () -> {};

  private final DisconnectAwareChannelActions actions = new DisconnectAwareChannelActions() {
    @Override
    public CompletableFuture<Channel> connect(FsmContext<State, Event> ctx) {
      throw new UnsupportedOperationException("the FSM calls connect(ctx, disconnectRequested)");
    }

    @Override
    public CompletableFuture<Channel> connect(
        FsmContext<State, Event> ctx,
        CompletionStage<Void> disconnectRequested
    ) {

      var attempt = new Attempt(disconnectRequested);
      attempts.add(attempt);

      inConnect.run();

      // thenRunAsync, so the count only grows if the stage completes normally.
      attempt.requestedWhenSubscribed = isDone(disconnectRequested);
      disconnectRequested.thenRunAsync(attempt.signals::incrementAndGet, executor);

      return attempt.future;
    }

    @Override
    public CompletableFuture<Void> disconnect(FsmContext<State, Event> ctx, Channel channel) {
      channel.close();
      return CompletableFuture.completedFuture(null);
    }
  };

  @AfterEach
  void releaseChannel() {
    channel.finishAndReleaseAll();
  }

  // Nothing else tells the attempt that a Disconnect is waiting behind it. Without the signal, a
  // reverse connect attempt that no server dials in to never ends, and the Disconnect stays
  // shelved for good.
  @Test
  @DisplayName("A Disconnect while CONNECTING signals the attempt once and ends NOT_CONNECTED")
  void disconnectWhileConnectingSignalsAttempt() {
    disconnectWhileAttemptPendingSignalsAttempt(State.NotConnected, State.Connecting, false);
  }

  @Test
  @DisplayName("A Disconnect while RECONNECTING from IDLE signals the attempt once")
  void disconnectWhileReconnectingSignalsAttempt() {
    disconnectWhileAttemptPendingSignalsAttempt(State.Idle, State.Reconnecting, true);
  }

  // The connect action runs as an executor task, so a Disconnect can be evaluated after the
  // attempt is scheduled and before connect() is called. The attempt must see it at the call.
  @Test
  @DisplayName("A Disconnect before connect() is called is seen at the call")
  void disconnectBeforeConnectIsCalledIsSeenAtTheCall() {
    ChannelFsm fsm = newFsm(executor, actions, State.NotConnected, false);

    fsm.connect();
    final CompletableFuture<Void> disconnected = fsm.disconnect();

    // Evaluate Connect, which schedules the connect action, then Disconnect, then the action.
    executor.runFirst();
    assertEquals(State.Connecting, fsm.getState());
    executor.runLast();
    assertEquals(List.of(), attempts);
    executor.drain();

    Attempt attempt = attempts.get(0);
    assertTrue(attempt.requestedAtCall);

    attempt.future.completeExceptionally(new Exception("aborted"));
    executor.drain();

    assertSignalled(attempt);
    assertTrue(disconnected.isDone());
    assertEquals(State.NotConnected, fsm.getState());
  }

  // A Disconnect can be evaluated while connect() is still running, before the attempt has
  // subscribed to its signal. The attempt must still see it, as an already complete signal.
  @Test
  @DisplayName("A Disconnect while connect() runs is seen when the attempt subscribes")
  void disconnectWhileConnectRunsIsSeenWhenAttemptSubscribes() throws Exception {
    var entered = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    inConnect = () -> {
      entered.countDown();
      await(release);
    };

    ChannelFsm fsm = newFsm(executor, actions, State.NotConnected, false);

    fsm.connect();
    executor.runFirst();
    assertEquals(State.Connecting, fsm.getState());

    var connecting = new Thread(executor::runFirst);
    connecting.start();

    final CompletableFuture<Void> disconnected;
    try {
      await(entered);

      disconnected = fsm.disconnect();
      executor.runFirst();
    } finally {
      release.countDown();
      connecting.join(TimeUnit.SECONDS.toMillis(10));
    }
    assertFalse(connecting.isAlive());

    Attempt attempt = attempts.get(0);
    assertFalse(attempt.requestedAtCall);
    assertTrue(attempt.requestedWhenSubscribed);

    executor.drain();
    attempt.future.completeExceptionally(new Exception("aborted"));
    executor.drain();

    assertSignalled(attempt);
    assertTrue(disconnected.isDone());
    assertEquals(State.NotConnected, fsm.getState());
  }

  // A Disconnect can be evaluated after the attempt's future has completed and before its
  // result is. It still completes that attempt's signal, which then concerns an attempt that has
  // ended, and no other attempt's. Attempts that end without a Disconnect behind them, including
  // one started by the reconnect timer, are never signalled.
  @Test
  @DisplayName("A Disconnect after the attempt's result signals that attempt only")
  void disconnectAfterTheResultSignalsThatAttemptOnly() throws Exception {
    ChannelFsm fsm = newFsm(executor, actions, State.NotConnected, false);

    fsm.connect();
    executor.drain();
    attempts.get(0).future.completeExceptionally(new Exception("failed"));
    executor.drain();
    assertEquals(State.ReconnectWait, fsm.getState());

    scheduler.runPending();
    executor.drain();
    assertEquals(State.Reconnecting, fsm.getState());
    assertEquals(2, attempts.size());

    final CompletableFuture<Void> disconnected = fsm.disconnect();
    attempts.get(1).future.completeExceptionally(new Exception("failed"));
    final CompletableFuture<Channel> connected = fsm.connect();
    executor.drain();

    // The Disconnect was evaluated in RECONNECTING, ahead of attempt B's result, then replayed
    // in RECONNECT_WAIT. The Connect after it started attempt C.
    assertTrue(disconnected.isDone());
    assertEquals(State.Connecting, fsm.getState());
    assertEquals(3, attempts.size());

    attempts.get(2).future.complete(channel);
    executor.drain();
    assertSame(channel, connected.get(1, TimeUnit.SECONDS));

    assertUnsignalled(attempts.get(0));
    assertSignalled(attempts.get(1));
    assertUnsignalled(attempts.get(2));
  }

  // A Disconnect replayed after its attempt ended can be followed by a Connect that starts a new
  // attempt, and by a Disconnect shelved behind that one. Each attempt has a signal of its own,
  // completed at most once, and only by a Disconnect shelved behind that attempt.
  @Test
  @DisplayName("Each attempt's signal completes only for a Disconnect shelved behind it")
  void eachAttemptsSignalCompletesOnlyForItsOwnDisconnect() {
    ChannelFsm fsm = newFsm(executor, actions, State.NotConnected, false);

    fsm.connect();
    executor.drain();

    final CompletableFuture<Void> disconnected1 = fsm.disconnect();
    final CompletableFuture<Channel> connected2 = fsm.connect();
    final CompletableFuture<Void> disconnected2 = fsm.disconnect();
    executor.drain();

    assertEquals(1, attempts.size());
    attempts.get(0).future.completeExceptionally(new Exception("aborted"));
    executor.drain();

    // Disconnect 1 ended attempt A, and Connect 2 started attempt B, behind which Disconnect 2
    // is shelved.
    assertTrue(disconnected1.isDone());
    assertEquals(State.Connecting, fsm.getState());
    assertEquals(2, attempts.size());

    attempts.get(1).future.completeExceptionally(new Exception("aborted"));
    executor.drain();

    Attempt a = attempts.get(0);
    Attempt b = attempts.get(1);
    assertFalse(a.requestedAtCall);
    assertFalse(b.requestedAtCall, "B was signalled by A's Disconnect");
    assertSignalled(a);
    assertSignalled(b);

    assertTrue(connected2.isCompletedExceptionally());
    assertTrue(disconnected2.isDone());
    assertEquals(State.NotConnected, fsm.getState());
  }

  // ChannelActions that worked with 1.0.4 must still get connect(ctx). A dynamic proxy, like
  // one a framework generates, handles every method of the interface, including defaults, so
  // calling a new method on it throws instead.
  @Test
  @DisplayName("A ChannelActions proxy that handles connect(ctx) alone gets connect(ctx)")
  void channelActionsProxyGetsConnectWithContext() {
    var connects = new CopyOnWriteArrayList<CompletableFuture<Channel>>();
    var calls = new CopyOnWriteArrayList<String>();

    var proxy = (ChannelActions) Proxy.newProxyInstance(
        ChannelActions.class.getClassLoader(),
        new Class<?>[] {ChannelActions.class},
        (p, method, args) -> {
          calls.add(method.getName() + "/" + args.length);
          if (method.getName().equals("connect") && args.length == 1) {
            var future = new CompletableFuture<Channel>();
            connects.add(future);
            return future;
          }
          throw new UnsupportedOperationException(method.toString());
        }
    );

    ChannelFsm fsm = newFsm(executor, proxy, State.NotConnected, false);

    fsm.connect();
    executor.drain();

    assertEquals(List.of("connect/1"), calls);
    assertEquals(State.Connecting, fsm.getState());

    connects.get(0).complete(channel);
    executor.drain();
    assertEquals(State.Connected, fsm.getState());
  }

  // strict-machine stops evaluating events when the executor rejects its next poll. A signal
  // that ran a task of its own would take the last free slot of a bounded executor from that
  // poll, where 1.0.4 needed no task, and leave the FSM in CONNECTING for good.
  @Test
  @DisplayName("ChannelActions that aren't disconnect aware need no extra executor task")
  void channelActionsNeedNoExtraExecutorTask() {
    var bounded = new BoundedExecutor();
    bounded.captureFailures();
    var recording = new RecordingChannelActions();
    ChannelFsm fsm = newFsm(bounded, recording, State.NotConnected, false);

    fsm.connect();
    bounded.drain();
    assertEquals(State.Connecting, fsm.getState());

    final CompletableFuture<Void> disconnected = fsm.disconnect();
    final CompletableFuture<Channel> channel = fsm.getChannel();

    // Room for one task while the Disconnect is evaluated: the poll that evaluates getChannel().
    bounded.capacity = 1;
    bounded.runFirst();
    bounded.capacity = Integer.MAX_VALUE;
    bounded.drain();

    recording.lastConnect().completeExceptionally(new Exception("failed"));
    bounded.drain();

    assertEquals(State.NotConnected, fsm.getState());
    assertEquals(List.of(), bounded.failures());
    assertTrue(disconnected.isDone());
    assertTrue(channel.isCompletedExceptionally());
  }

  private void disconnectWhileAttemptPendingSignalsAttempt(
      State initial,
      State attempting,
      boolean lazy
  ) {

    ChannelFsm fsm = newFsm(executor, actions, initial, lazy);

    fsm.connect();
    executor.drain();
    assertEquals(attempting, fsm.getState());

    Attempt attempt = attempts.get(0);
    assertUnsignalled(attempt);

    final CompletableFuture<Void> disconnected = fsm.disconnect();
    executor.drain();

    assertSignalled(attempt);
    assertFalse(disconnected.isDone(), "the Disconnect waits for the attempt to end");
    assertEquals(attempting, fsm.getState());

    // The attempt ends when it's ready to, e.g. once its socket has closed.
    attempt.future.completeExceptionally(new Exception("aborted"));
    executor.drain();

    assertSignalled(attempt);
    assertTrue(disconnected.isDone());
    assertFalse(disconnected.isCompletedExceptionally());
    assertEquals(State.NotConnected, fsm.getState());
    assertEquals(1, attempts.size());
  }

  private ChannelFsm newFsm(
      QueuedExecutor executor,
      ChannelActions actions,
      State initial,
      boolean lazy
  ) {

    ChannelFsmConfig config = stepConfig(executor, scheduler, actions)
        .setLazy(lazy)
        .build();

    return new ChannelFsmFactory(config).newChannelFsm(initial);
  }

  /**
   * Assert that {@code attempt}'s signal completed normally, and that the attempt saw it once.
   */
  private static void assertSignalled(Attempt attempt) {
    CompletableFuture<Void> signal = attempt.disconnectRequested.toCompletableFuture();

    assertTrue(signal.isDone(), "signalled");
    assertFalse(signal.isCompletedExceptionally(), "signal completed exceptionally");
    assertNull(signal.join());
    assertEquals(1, attempt.signals.get(), "signals seen");
  }

  private static void assertUnsignalled(Attempt attempt) {
    assertFalse(isDone(attempt.disconnectRequested), "signalled");
    assertEquals(0, attempt.signals.get(), "signals seen");
  }

  private static boolean isDone(CompletionStage<?> stage) {
    return stage.toCompletableFuture().isDone();
  }

  /**
   * Wait for {@code latch}. The timeout only keeps a broken test from hanging.
   */
  private static void await(CountDownLatch latch) {
    try {
      if (!latch.await(10, TimeUnit.SECONDS)) {
        throw new IllegalStateException("timed out");
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }

  private static final class Attempt {

    final CompletableFuture<Channel> future = new CompletableFuture<>();
    final CompletionStage<Void> disconnectRequested;
    final AtomicInteger signals = new AtomicInteger();

    /** Whether the signal was complete when connect() was called. */
    final boolean requestedAtCall;

    /** Whether the signal was complete when the attempt subscribed to it. */
    volatile boolean requestedWhenSubscribed;

    Attempt(CompletionStage<Void> disconnectRequested) {
      this.disconnectRequested = disconnectRequested;
      this.requestedAtCall = isDone(disconnectRequested);
    }
  }

  /** A {@link QueuedExecutor} that rejects tasks once it holds {@code capacity} of them. */
  private static final class BoundedExecutor extends QueuedExecutor {

    volatile int capacity = Integer.MAX_VALUE;

    @Override
    public synchronized void execute(Runnable command) {
      if (size() >= capacity) {
        throw new RejectedExecutionException("executor is full");
      }
      super.execute(command);
    }
  }

}
